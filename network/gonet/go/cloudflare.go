package ppnet

import (
	"bytes"
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net/http"
	"net/url"
	"strings"
	"sync"
)

const cloudflareAPI = "https://api.cloudflare.com/client/v4"

// cloudflare is the little of Cloudflare's DNS API that certificates and the relay need, called
// with an API token limited to editing DNS.
//
// It remembers, in memory only, the zone of each name and the address setA last wrote, so the relay's periodic check
// makes no API call while its address stays the same. A record the owner changes by hand is therefore put back only
// once the address changes or the app restarts.
type cloudflare struct {
	base  string
	token string

	mu      sync.Mutex
	zones   map[string]string // name -> zone id
	pointed map[string]string // name -> address setA last left in its A record
}

func newCloudflare(base, token string) *cloudflare {
	return &cloudflare{base: base, token: token, zones: map[string]string{}, pointed: map[string]string{}}
}

type cfRecord struct {
	ID      string `json:"id,omitempty"`
	Type    string `json:"type"`
	Name    string `json:"name"`
	Content string `json:"content"`
	TTL     int    `json:"ttl"`
	Proxied *bool  `json:"proxied,omitempty"`
}

// addTXT creates a TXT record and returns its zone and record IDs, for delete.
func (c *cloudflare) addTXT(ctx context.Context, name, value string) (zoneID, recordID string, err error) {
	zoneID, err = c.zoneFor(ctx, name)
	if err != nil {
		return "", "", err
	}
	var rec cfRecord
	err = c.call(ctx, http.MethodPost, "/zones/"+zoneID+"/dns_records", cfRecord{Type: "TXT", Name: name, Content: value, TTL: 60}, &rec)
	return zoneID, rec.ID, err
}

func (c *cloudflare) delete(ctx context.Context, zoneID, recordID string) error {
	return c.call(ctx, http.MethodDelete, "/zones/"+zoneID+"/dns_records/"+recordID, nil, nil)
}

// errDomainProxied means the domain already goes through Cloudflare, by its proxy or a Cloudflare
// Tunnel, so its DNS record is the owner's to manage and is left alone.
var errDomainProxied = errors.New("the domain goes through Cloudflare's proxy or a Cloudflare Tunnel, so its DNS record is left as it is")

// setA points name at ip, replacing an existing A record for it unless it already holds ip. A proxied record or a CNAME, such
// as a Cloudflare Tunnel's, is never replaced: it gives errDomainProxied.
func (c *cloudflare) setA(ctx context.Context, name, ip string) error {
	c.mu.Lock()
	done := c.pointed[name] == ip
	c.mu.Unlock()
	if done {
		return nil
	}
	if err := c.writeA(ctx, name, ip); err != nil {
		if !errors.Is(err, errDomainProxied) {
			// The zone may have moved or the record changed: look both up again next time.
			c.mu.Lock()
			delete(c.zones, name)
			delete(c.pointed, name)
			c.mu.Unlock()
		}
		return err
	}
	c.mu.Lock()
	c.pointed[name] = ip
	c.mu.Unlock()
	return nil
}

func (c *cloudflare) writeA(ctx context.Context, name, ip string) error {
	zoneID, err := c.zoneFor(ctx, name)
	if err != nil {
		return err
	}
	var existing []cfRecord
	if err := c.call(ctx, http.MethodGet, "/zones/"+zoneID+"/dns_records?name="+url.QueryEscape(name), nil, &existing); err != nil {
		return err
	}
	var current *cfRecord
	var others []string // further A records for the name; left alone they would keep sending visitors to an old address
	for i, r := range existing {
		if r.Type == "CNAME" || (r.Proxied != nil && *r.Proxied) {
			return errDomainProxied
		}
		if r.Type == "A" {
			if current == nil {
				current = &existing[i]
			} else {
				others = append(others, r.ID)
			}
		}
	}
	off := false
	rec := cfRecord{Type: "A", Name: name, Content: ip, TTL: 60, Proxied: &off}
	if current == nil {
		return c.call(ctx, http.MethodPost, "/zones/"+zoneID+"/dns_records", rec, nil)
	}
	// The relay is checked every few minutes and its address rarely changes: a record that already holds it (and is not
	// proxied, checked above) is not written again.
	if current.Content != ip {
		if err := c.call(ctx, http.MethodPut, "/zones/"+zoneID+"/dns_records/"+current.ID, rec, nil); err != nil {
			return err
		}
	}
	for _, id := range others {
		if err := c.call(ctx, http.MethodDelete, "/zones/"+zoneID+"/dns_records/"+id, nil, nil); err != nil {
			return err
		}
	}
	return nil
}

// zoneFor finds the zone holding name by trying its parent domains, longest first.
func (c *cloudflare) zoneFor(ctx context.Context, name string) (string, error) {
	c.mu.Lock()
	id, ok := c.zones[name]
	c.mu.Unlock()
	if ok {
		return id, nil
	}
	labels := strings.Split(strings.TrimSuffix(name, "."), ".")
	for i := 0; i < len(labels)-1; i++ {
		candidate := strings.Join(labels[i:], ".")
		var zones []struct {
			ID string `json:"id"`
		}
		if err := c.call(ctx, http.MethodGet, "/zones?name="+url.QueryEscape(candidate), nil, &zones); err != nil {
			return "", err
		}
		if len(zones) > 0 {
			c.mu.Lock()
			c.zones[name] = zones[0].ID
			c.mu.Unlock()
			return zones[0].ID, nil
		}
	}
	return "", fmt.Errorf("no Cloudflare zone for %s is visible to this token", name)
}

func (c *cloudflare) call(ctx context.Context, method, path string, body, result any) error {
	var reader io.Reader
	if body != nil {
		b, err := json.Marshal(body)
		if err != nil {
			return err
		}
		reader = bytes.NewReader(b)
	}
	req, err := http.NewRequestWithContext(ctx, method, c.base+path, reader)
	if err != nil {
		return err
	}
	req.Header.Set("Authorization", "Bearer "+c.token)
	req.Header.Set("Content-Type", "application/json")
	resp, err := http.DefaultClient.Do(req)
	if err != nil {
		return err
	}
	defer resp.Body.Close()
	var envelope struct {
		Success bool            `json:"success"`
		Result  json.RawMessage `json:"result"`
		Errors  []struct {
			Message string `json:"message"`
		} `json:"errors"`
	}
	if err := json.NewDecoder(io.LimitReader(resp.Body, 1<<20)).Decode(&envelope); err != nil {
		return fmt.Errorf("cloudflare answered %s", resp.Status)
	}
	if !envelope.Success {
		var msgs []string
		for _, e := range envelope.Errors {
			msgs = append(msgs, e.Message)
		}
		if len(msgs) == 0 {
			return fmt.Errorf("cloudflare answered %s", resp.Status)
		}
		return errors.New("cloudflare: " + strings.Join(msgs, "; "))
	}
	if result != nil && len(envelope.Result) > 0 {
		return json.Unmarshal(envelope.Result, result)
	}
	return nil
}
