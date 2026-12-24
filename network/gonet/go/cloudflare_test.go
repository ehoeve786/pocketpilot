package ppnet

import (
	"context"
	"encoding/json"
	"errors"
	"io"
	"net/http"
	"net/http/httptest"
	"strings"
	"testing"
)

func TestCloudflareTXTAndA(t *testing.T) {
	var calls []string
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.Header.Get("Authorization") != "Bearer tok" {
			w.WriteHeader(http.StatusForbidden)
			io.WriteString(w, `{"success":false,"errors":[{"message":"Invalid API Token"}]}`)
			return
		}
		body, _ := io.ReadAll(r.Body)
		calls = append(calls, r.Method+" "+r.URL.RequestURI()+" "+string(body))
		switch {
		case r.URL.Path == "/zones" && r.URL.Query().Get("name") == "hoeve.ca":
			io.WriteString(w, `{"success":true,"result":[{"id":"z1"}]}`)
		case r.URL.Path == "/zones":
			io.WriteString(w, `{"success":true,"result":[]}`)
		case r.Method == http.MethodGet && r.URL.Path == "/zones/z1/dns_records":
			io.WriteString(w, `{"success":true,"result":[{"id":"a1","type":"A","name":"phone.hoeve.ca","content":"1.2.3.4","ttl":60}]}`)
		case r.Method == http.MethodPost:
			io.WriteString(w, `{"success":true,"result":{"id":"r1"}}`)
		default:
			io.WriteString(w, `{"success":true,"result":null}`)
		}
	}))
	defer srv.Close()

	cf := newCloudflare(srv.URL, "tok")
	zone, rec, err := cf.addTXT(context.Background(), "_acme-challenge.phone.hoeve.ca", "v")
	if err != nil || zone != "z1" || rec != "r1" {
		t.Fatalf("addTXT = %s %s %v", zone, rec, err)
	}
	if err := cf.setA(context.Background(), "phone.hoeve.ca", "203.0.113.9"); err != nil {
		t.Fatal(err)
	}
	last := calls[len(calls)-1]
	if !strings.HasPrefix(last, "PUT /zones/z1/dns_records/a1 ") {
		t.Fatalf("last call = %s", last)
	}
	var a cfRecord
	_ = json.Unmarshal([]byte(last[strings.Index(last, "{"):]), &a)
	if a.Content != "203.0.113.9" || a.Proxied == nil || *a.Proxied {
		t.Errorf("A record = %+v", a)
	}
	// The zone and the address just set are remembered: the same address again makes no call, a new one skips the zone lookup.
	before := len(calls)
	if err := cf.setA(context.Background(), "phone.hoeve.ca", "203.0.113.9"); err != nil || len(calls) != before {
		t.Fatalf("repeat setA: err %v, calls %v", err, calls[before:])
	}
	if err := cf.setA(context.Background(), "phone.hoeve.ca", "203.0.113.10"); err != nil {
		t.Fatal(err)
	}
	for _, c := range calls[before:] {
		if strings.HasPrefix(c, "GET /zones?") {
			t.Errorf("zone looked up again: %s", c)
		}
	}

	bad := newCloudflare(srv.URL, "wrong")
	if _, _, err := bad.addTXT(context.Background(), "x.hoeve.ca", "v"); err == nil || !strings.Contains(err.Error(), "Invalid API Token") {
		t.Errorf("bad token error = %v", err)
	}
}

func TestSetALeavesTunnelRecordAlone(t *testing.T) {
	for name, record := range map[string]string{
		"tunnel":  `{"id":"c1","type":"CNAME","name":"phone.hoeve.ca","content":"x.cfargotunnel.com","ttl":1,"proxied":true}`,
		"proxied": `{"id":"a1","type":"A","name":"phone.hoeve.ca","content":"1.2.3.4","ttl":1,"proxied":true}`,
	} {
		var writes int
		srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
			switch {
			case r.URL.Path == "/zones" && r.URL.Query().Get("name") == "hoeve.ca":
				io.WriteString(w, `{"success":true,"result":[{"id":"z1"}]}`)
			case r.URL.Path == "/zones":
				io.WriteString(w, `{"success":true,"result":[]}`)
			case r.Method == http.MethodGet:
				io.WriteString(w, `{"success":true,"result":[`+record+`]}`)
			default:
				writes++
				io.WriteString(w, `{"success":true,"result":null}`)
			}
		}))
		cf := newCloudflare(srv.URL, "tok")
		if err := cf.setA(context.Background(), "phone.hoeve.ca", "203.0.113.9"); !errors.Is(err, errDomainProxied) || writes != 0 {
			t.Errorf("%s: err = %v, writes = %d", name, err, writes)
		}
		srv.Close()
	}
}

func TestSetALeavesAnUpToDateRecordAlone(t *testing.T) {
	var writes []string
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		switch {
		case r.URL.Path == "/zones" && r.URL.Query().Get("name") == "hoeve.ca":
			io.WriteString(w, `{"success":true,"result":[{"id":"z1"}]}`)
		case r.URL.Path == "/zones":
			io.WriteString(w, `{"success":true,"result":[]}`)
		case r.Method == http.MethodGet:
			io.WriteString(w, `{"success":true,"result":[`+
				`{"id":"a1","type":"A","name":"phone.hoeve.ca","content":"203.0.113.9","ttl":60,"proxied":false},`+
				`{"id":"a2","type":"A","name":"phone.hoeve.ca","content":"1.2.3.4","ttl":60,"proxied":false}]}`)
		default:
			writes = append(writes, r.Method+" "+r.URL.Path)
			io.WriteString(w, `{"success":true,"result":null}`)
		}
	}))
	defer srv.Close()
	cf := newCloudflare(srv.URL, "tok")
	if err := cf.setA(context.Background(), "phone.hoeve.ca", "203.0.113.9"); err != nil {
		t.Fatal(err)
	}
	// The record holding the address stays; only the stale extra one goes.
	if len(writes) != 1 || writes[0] != "DELETE /zones/z1/dns_records/a2" {
		t.Fatalf("writes = %v", writes)
	}
}

func TestZoneNotVisible(t *testing.T) {
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		io.WriteString(w, `{"success":true,"result":[]}`)
	}))
	defer srv.Close()
	cf := newCloudflare(srv.URL, "tok")
	if _, err := cf.zoneFor(context.Background(), "phone.example.org"); err == nil {
		t.Error("found a zone")
	}
}

func TestSetAForgetsTheZoneAfterAnAPIError(t *testing.T) {
	var zoneLookups int
	failRecords := true
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		switch {
		case r.URL.Path == "/zones" && r.URL.Query().Get("name") == "hoeve.ca":
			zoneLookups++
			io.WriteString(w, `{"success":true,"result":[{"id":"z1"}]}`)
		case r.URL.Path == "/zones":
			io.WriteString(w, `{"success":true,"result":[]}`)
		case r.Method == http.MethodGet && failRecords:
			w.WriteHeader(http.StatusNotFound)
			io.WriteString(w, `{"success":false,"errors":[{"message":"Zone not found"}]}`)
		case r.Method == http.MethodGet:
			io.WriteString(w, `{"success":true,"result":[]}`)
		default:
			io.WriteString(w, `{"success":true,"result":{"id":"r1"}}`)
		}
	}))
	defer srv.Close()
	cf := newCloudflare(srv.URL, "tok")
	cf.pointed["phone.hoeve.ca"] = "198.51.100.1"
	if err := cf.setA(context.Background(), "phone.hoeve.ca", "203.0.113.9"); err == nil {
		t.Fatal("the failed record lookup was not reported")
	}
	if _, ok := cf.zones["phone.hoeve.ca"]; ok {
		t.Error("the zone stayed cached after the error")
	}
	if _, ok := cf.pointed["phone.hoeve.ca"]; ok {
		t.Error("the last address stayed cached after the error")
	}
	failRecords = false
	if err := cf.setA(context.Background(), "phone.hoeve.ca", "203.0.113.9"); err != nil {
		t.Fatal(err)
	}
	if zoneLookups != 2 {
		t.Errorf("zone looked up %d times, want 2", zoneLookups)
	}
}
