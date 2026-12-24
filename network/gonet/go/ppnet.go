// Package ppnet runs PocketPilot's embedded Tailscale node (tsnet) and forwards HTTPS requests that
// reach it, from the tailnet or through Funnel, to the app's loopback-only remote MCP port.
//
// It is built into an AAR with gomobile, so its exported API sticks to types gomobile can bind:
// strings, ints, bools and errors. Status is returned as JSON for the Kotlin side to parse.
package ppnet

import (
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"net"
	"net/http"
	"os"
	"path/filepath"
	"runtime/debug"
	"strings"
	"sync"
	"sync/atomic"
	"time"

	"tailscale.com/ipn"
	"tailscale.com/tsnet"
)

// Node is one embedded Tailscale node. Create it with NewNode; all methods are safe to call from any
// thread.
type Node struct {
	stateDir   string
	hostname   string
	targetPort int

	mu        sync.Mutex
	publicMu  sync.Mutex // serializes SetPublic, so a call made while another opens Funnel cannot be overtaken by it
	srv       *tsnet.Server
	listener  net.Listener
	httpSrv   *http.Server
	public    bool
	lastError string
	logs      *ring
	// lastRequest is the Unix time in seconds of the last served MCP request through the node (see logRequests), or 0.
	lastRequest atomic.Int64
}

// NewNode prepares a node that keeps its state in stateDir, asks for hostname on the tailnet and
// forwards to 127.0.0.1:targetPort. Nothing starts until Start.
func NewNode(stateDir, hostname string, targetPort int) *Node {
	return &Node{stateDir: stateDir, hostname: hostname, targetPort: targetPort, logs: newRing(500)}
}

// Start brings the node up in the background. authKey may be empty, in which case Status reports a
// login URL for the owner to open. Calling Start on a running node does nothing.
func (n *Node) Start(authKey string) error {
	n.mu.Lock()
	defer n.mu.Unlock()
	if n.srv != nil {
		return nil
	}
	registerInterfaceGetter()
	n.recordCrashes()
	n.setDirsLocked()
	n.lastError = ""
	n.srv = &tsnet.Server{
		Dir:      n.stateDir,
		Hostname: n.hostname,
		AuthKey:  authKey,
		Logf:     n.logs.logf,
		UserLogf: n.logs.logf,
	}
	if err := n.srv.Start(); err != nil {
		n.srv = nil
		n.lastError = err.Error()
		return err
	}
	go n.serveWhenRunning(n.srv)
	return nil
}

// CrashFile and LogFile, in the state directory, hold the Go runtime's report of a fatal error and
// the node's log lines from the run that hit it. The app reads them after a restart.
const (
	CrashFile = "crash.txt"
	LogFile   = "node.log"
)

// recordCrashes points the Go runtime's fatal-error output, and a copy of the log, at the state
// directory, replacing what an earlier run left there.
func (n *Node) recordCrashes() {
	if err := os.MkdirAll(n.stateDir, 0o700); err != nil {
		return
	}
	n.logs.writeTo(filepath.Join(n.stateDir, LogFile))
	f, err := os.OpenFile(filepath.Join(n.stateDir, CrashFile), os.O_CREATE|os.O_WRONLY|os.O_TRUNC, 0o600)
	if err != nil {
		return
	}
	defer f.Close()
	_ = debug.SetCrashOutput(f, debug.CrashOptions{})
}

// setDirsLocked gives Tailscale writable directories. An Android app has no $HOME, cache directory
// or writable temp directory, and Tailscale's log setup panics when it finds none of them.
func (n *Node) setDirsLocked() {
	dirs := map[string]string{
		"TS_LOGS_DIR":    "logs",
		"HOME":           "home",
		"XDG_CACHE_HOME": "cache",
		"TMPDIR":         "tmp",
	}
	for env, sub := range dirs {
		if os.Getenv(env) != "" {
			continue
		}
		dir := filepath.Join(n.stateDir, sub)
		if os.MkdirAll(dir, 0o700) == nil {
			_ = os.Setenv(env, dir)
		}
	}
}

// serveWhenRunning waits until the node is logged in, then opens the HTTPS listener.
func (n *Node) serveWhenRunning(srv *tsnet.Server) {
	if _, err := srv.Up(context.Background()); err != nil {
		n.setError(fmt.Sprintf("Tailscale did not come up: %v", err))
		return
	}
	n.mu.Lock()
	defer n.mu.Unlock()
	if n.srv != srv {
		return
	}
	if err := n.listenLocked(); err != nil {
		n.lastError = err.Error()
	}
}

// SetPublic turns Funnel on or off. With Funnel on, the node accepts connections from the public
// internet as well as the tailnet on port 443; with it off, only tailnet devices can connect.
func (n *Node) SetPublic(on bool) error {
	n.publicMu.Lock()
	defer n.publicMu.Unlock()
	n.mu.Lock()
	n.public = on
	srv := n.srv
	if srv == nil || n.httpSrv == nil {
		// Applied when the node comes up.
		n.mu.Unlock()
		return nil
	}
	n.closeListenerLocked()
	n.mu.Unlock()

	// Opening the listener asks Tailscale for Funnel, so it runs without the lock; status and other calls stay responsive.
	ln, fallback, err := openListener(srv, on)

	n.mu.Lock()
	defer n.mu.Unlock()
	if n.srv != srv {
		// The node stopped while the listener was opening.
		closeIfOpen(ln)
		closeIfOpen(fallback)
		return nil
	}
	err = n.serveOpened(ln, fallback, err, on)
	if err != nil {
		n.lastError = err.Error()
	}
	return err
}

// Stop shuts the node down but keeps its login, so the next Start reconnects without signing in.
func (n *Node) Stop() {
	n.mu.Lock()
	defer n.mu.Unlock()
	n.closeListenerLocked()
	if n.srv != nil {
		_ = n.srv.Close()
		n.srv = nil
	}
}

// Logout signs the node out of the tailnet and stops it; the next Start needs a new login.
func (n *Node) Logout() error {
	n.mu.Lock()
	srv := n.srv
	n.mu.Unlock()
	if srv != nil {
		if lc, err := srv.LocalClient(); err == nil {
			ctx, cancel := context.WithTimeout(context.Background(), 10*time.Second)
			defer cancel()
			_ = lc.Logout(ctx)
		}
	}
	n.Stop()
	return nil
}

// status is what Status returns, as JSON.
type status struct {
	// Running is true while the node is started (whatever its backend state).
	Running bool `json:"running"`
	// BackendState is Tailscale's own: NoState, NeedsLogin, NeedsMachineAuth, Starting, Running, Stopped.
	BackendState string `json:"backendState"`
	AuthURL      string `json:"authUrl,omitempty"`
	// DNSName is the node's MagicDNS name without the trailing dot, e.g. pocketpilot.tail1234.ts.net.
	DNSName string   `json:"dnsName,omitempty"`
	IPs     []string `json:"ips,omitempty"`
	// Serving is true while the HTTPS listener is open.
	Serving bool `json:"serving"`
	Public  bool `json:"public"`
	// FunnelProblem names the tailnet setting Funnel still needs, or is empty when Funnel is allowed.
	FunnelProblem string `json:"funnelProblem,omitempty"`
	Error         string `json:"error,omitempty"`
	// LastRequestUnix is when the last served MCP request came through the node, in Unix seconds, or 0.
	LastRequestUnix int64 `json:"lastRequestUnix"`
}

// Status reports the node's state as JSON.
func (n *Node) Status() string {
	n.mu.Lock()
	srv := n.srv
	st := status{Running: srv != nil, Serving: n.httpSrv != nil, Public: n.public, Error: n.lastError, LastRequestUnix: n.lastRequest.Load()}
	n.mu.Unlock()
	if srv != nil {
		if lc, err := srv.LocalClient(); err == nil {
			ctx, cancel := context.WithTimeout(context.Background(), 3*time.Second)
			defer cancel()
			if s, err := lc.StatusWithoutPeers(ctx); err == nil {
				st.BackendState = s.BackendState
				st.AuthURL = s.AuthURL
				if s.Self != nil {
					st.DNSName = strings.TrimSuffix(s.Self.DNSName, ".")
					if err := ipn.CheckFunnelAccess(443, s.Self); err != nil {
						st.FunnelProblem = err.Error()
					}
				}
				if len(s.CertDomains) == 0 && s.BackendState == ipn.Running.String() {
					st.FunnelProblem = "HTTPS certificates are off for this tailnet. Turn them on under DNS in the Tailscale admin console."
				}
				for _, ip := range s.TailscaleIPs {
					st.IPs = append(st.IPs, ip.String())
				}
			}
		}
	}
	b, _ := json.Marshal(st)
	return string(b)
}

// Logs returns the node's recent log lines, newest last, for the Doctor screen.
func (n *Node) Logs() string { return n.logs.keyFirst() }

func (n *Node) setError(msg string) {
	n.mu.Lock()
	n.lastError = msg
	n.mu.Unlock()
}

// openListener opens :443 on srv, through Funnel when public. When Funnel is refused, a tailnet listener is returned
// as fallback so the node stays reachable on the tailnet. It does network I/O, so callers must not hold n.mu.
func openListener(srv *tsnet.Server, public bool) (ln, fallback net.Listener, err error) {
	if !public {
		ln, err = srv.ListenTLS("tcp", ":443")
		return ln, nil, err
	}
	ln, err = srv.ListenFunnel("tcp", ":443")
	if err != nil {
		fallback, _ = srv.ListenTLS("tcp", ":443")
	}
	return ln, fallback, err
}

// listenLocked opens :443 on the node, through Funnel when public, and serves the proxy on it.
func (n *Node) listenLocked() error {
	ln, fallback, err := openListener(n.srv, n.public)
	return n.serveOpened(ln, fallback, err, n.public)
}

// serveOpened serves the listener openListener returned and records the outcome. Callers hold n.mu.
func (n *Node) serveOpened(ln, fallback net.Listener, err error, public bool) error {
	if err != nil {
		if public {
			// Funnel is not up, so the node is not public now; the owner turns it on again once Funnel works.
			n.public = false
			if fallback != nil {
				n.serveLocked(fallback)
			}
		}
		return err
	}
	n.serveLocked(ln)
	n.lastError = ""
	go n.warmCert(n.srv)
	return nil
}

func closeIfOpen(ln net.Listener) {
	if ln != nil {
		_ = ln.Close()
	}
}

// warmCert fetches the node's HTTPS certificate now. Otherwise the first visitor waits while it is
// issued, which can take longer than a client such as claude.ai waits for a reply.
func (n *Node) warmCert(srv *tsnet.Server) {
	lc, err := srv.LocalClient()
	if err != nil {
		return
	}
	ctx, cancel := context.WithTimeout(context.Background(), 2*time.Minute)
	defer cancel()
	st, err := lc.StatusWithoutPeers(ctx)
	if err != nil || len(st.CertDomains) == 0 {
		return
	}
	if _, _, err := lc.CertPair(ctx, st.CertDomains[0]); err != nil {
		n.logs.logf("ppnet: certificate for %s not ready: %v", st.CertDomains[0], err)
		return
	}
	n.logs.logf("ppnet: certificate for %s ready", st.CertDomains[0])
}

func (n *Node) serveLocked(ln net.Listener) {
	httpSrv := newProxyServer(n.targetPort, n.logs, func() { n.lastRequest.Store(time.Now().Unix()) })
	n.listener = ln
	n.httpSrv = httpSrv
	go func() {
		if err := httpSrv.Serve(limitConns(ln, maxConnections, maxConnectionsPerSource, maxFunnelConnections)); err != nil && !errors.Is(err, http.ErrServerClosed) && !errors.Is(err, net.ErrClosed) {
			n.setError(fmt.Sprintf("HTTPS listener stopped: %v", err))
		}
	}()
}

func (n *Node) closeListenerLocked() {
	if n.httpSrv != nil {
		_ = n.httpSrv.Close()
		n.httpSrv = nil
	}
	if n.listener != nil {
		_ = n.listener.Close()
		n.listener = nil
	}
}
