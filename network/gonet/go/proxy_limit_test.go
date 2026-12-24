package ppnet

import (
	"bufio"
	"crypto/tls"
	"fmt"
	"io"
	"net"
	"net/http"
	"net/http/httptest"
	"net/netip"
	"strconv"
	"strings"
	"sync/atomic"
	"testing"
	"time"

	"tailscale.com/ipn"
)

func TestRequestsEndAfterTheLimit(t *testing.T) {
	old := maxRequestTime
	maxRequestTime = 50 * time.Millisecond
	defer func() { maxRequestTime = old }()
	handler := logRequests(newRing(10), nil, http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		<-r.Context().Done()
	}))
	done := make(chan struct{})
	go func() {
		handler.ServeHTTP(httptest.NewRecorder(), httptest.NewRequest(http.MethodGet, "/", nil))
		close(done)
	}()
	select {
	case <-done:
	case <-time.After(5 * time.Second):
		t.Fatal("a request outlived the limit")
	}
}

func TestOnlyAnsweredRequestsCount(t *testing.T) {
	counted := 0
	status := http.StatusUnauthorized
	handler := logRequests(newRing(10), func() { counted++ }, http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		w.WriteHeader(status)
	}))
	handler.ServeHTTP(httptest.NewRecorder(), httptest.NewRequest(http.MethodGet, "/mcp", nil))
	if counted != 0 {
		t.Fatal("a refused request counted as use")
	}
	status = http.StatusOK
	handler.ServeHTTP(httptest.NewRecorder(), httptest.NewRequest(http.MethodGet, "/mcp", nil))
	if counted != 1 {
		t.Fatalf("an answered request counted %d times", counted)
	}
	// The sign-in pages and their metadata answer anyone, so they are not use.
	for _, path := range []string{"/.well-known/oauth-protected-resource", "/authorize", "/register"} {
		handler.ServeHTTP(httptest.NewRecorder(), httptest.NewRequest(http.MethodGet, path, nil))
	}
	if counted != 1 {
		t.Fatalf("requests outside the MCP endpoint counted: %d", counted)
	}
}

func TestLogLinesAreBoundedAndStayOneLine(t *testing.T) {
	logs := newRing(10)
	handler := logRequests(logs, nil, http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {}))
	req := httptest.NewRequest(http.MethodGet, "/", nil)
	// As the server decodes it: a path of %0a holds a line break.
	req.URL.Path = "/" + strings.Repeat("a", 100_000) + "\nppnet: forged"
	handler.ServeHTTP(httptest.NewRecorder(), req)
	got := logs.String()
	if len(got) > maxLineBytes+64 {
		t.Fatalf("a log line of %d bytes was kept", len(got))
	}
	if strings.Contains(got, "\n") {
		t.Fatal("a request added a line of its own to the log")
	}
}

func TestConnectionsAreLimited(t *testing.T) {
	inner, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	ln := limitConns(inner, 1, maxConnectionsPerSource, maxFunnelConnections)
	defer ln.Close()
	accepted := make(chan net.Conn, 2)
	go func() {
		for {
			conn, err := ln.Accept()
			if err != nil {
				return
			}
			accepted <- conn
		}
	}()
	for i := 0; i < 2; i++ {
		c, err := net.Dial("tcp", inner.Addr().String())
		if err != nil {
			t.Fatal(err)
		}
		defer c.Close()
	}
	first := <-accepted
	select {
	case <-accepted:
		t.Fatal("a second connection was served while the first was open")
	case <-time.After(200 * time.Millisecond):
	}
	first.Close()
	select {
	case c := <-accepted:
		c.Close()
	case <-time.After(5 * time.Second):
		t.Fatal("the waiting connection was not served after the first closed")
	}
}

// funnelListener hands out its connections as Funnel's relay does, from src.
type funnelListener struct {
	net.Listener
	src netip.AddrPort
}

func (l funnelListener) Accept() (net.Conn, error) {
	c, err := l.Listener.Accept()
	if err != nil {
		return nil, err
	}
	return &ipn.FunnelConn{Conn: c, Src: l.src}, nil
}

func listenLocal(t *testing.T) net.Listener {
	t.Helper()
	ln, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { ln.Close() })
	return ln
}

// closedByServer reports whether the server closed c without a word.
func closedByServer(c net.Conn) bool {
	_ = c.SetReadDeadline(time.Now().Add(2 * time.Second))
	_, err := c.Read(make([]byte, 1))
	return err == io.EOF
}

func TestConnectionsPerSourceAndThroughFunnelAreLimited(t *testing.T) {
	for _, funnel := range []bool{false, true} {
		inner := listenLocal(t)
		var base net.Listener = inner
		if funnel {
			base = funnelListener{Listener: inner, src: netip.MustParseAddrPort("198.51.100.7:4444")}
		}
		ln := limitConns(base, 10, 1, 1).(*limitedListener)
		go func() {
			for {
				if _, err := ln.Accept(); err != nil {
					return
				}
			}
		}()
		first, _ := net.Dial("tcp", inner.Addr().String())
		defer first.Close()
		time.Sleep(100 * time.Millisecond)
		second, _ := net.Dial("tcp", inner.Addr().String())
		defer second.Close()
		if !closedByServer(second) {
			t.Fatalf("funnel %v: a second connection from one source was kept", funnel)
		}
		ln.Close()
	}

	// Through Funnel, the cap counts every client together; others are counted by address.
	ln := limitConns(listenLocal(t), 10, maxConnectionsPerSource, 1).(*limitedListener)
	if !ln.admit("198.51.100.1", true) || ln.admit("198.51.100.2", true) || !ln.admit("100.64.0.2", false) {
		t.Fatal("the Funnel cap does not hold")
	}
	ln.leave("198.51.100.1", true)
	if !ln.admit("198.51.100.2", true) {
		t.Fatal("a closed Funnel connection did not free its place")
	}
}

func TestConnSourceSeesThroughTLSAndFunnel(t *testing.T) {
	a, b := net.Pipe()
	defer a.Close()
	defer b.Close()
	fc := &ipn.FunnelConn{Conn: a, Src: netip.MustParseAddrPort("[2001:db8::7]:4444")}
	if src, funnel := connSource(tls.Server(fc, &tls.Config{})); src != "2001:db8::7" || !funnel {
		t.Fatalf("source %q funnel %v", src, funnel)
	}
}

func TestFunnelClientIsForwarded(t *testing.T) {
	var got atomic.Value
	backend := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		got.Store(r.Header.Get("X-Forwarded-For"))
	}))
	defer backend.Close()
	port, _ := strconv.Atoi(backend.URL[strings.LastIndex(backend.URL, ":")+1:])
	inner := listenLocal(t)
	srv := newProxyServer(port, newRing(10), nil)
	go srv.Serve(limitConns(funnelListener{Listener: inner, src: netip.MustParseAddrPort("198.51.100.7:4444")}, 4, maxConnectionsPerSource, maxFunnelConnections))
	defer srv.Close()
	c, err := net.Dial("tcp", inner.Addr().String())
	if err != nil {
		t.Fatal(err)
	}
	defer c.Close()
	fmt.Fprintf(c, "GET /mcp HTTP/1.1\r\nHost: x\r\nX-Forwarded-For: 10.9.9.9\r\nConnection: close\r\n\r\n")
	if _, err := http.ReadResponse(bufio.NewReader(c), nil); err != nil {
		t.Fatal(err)
	}
	if v, _ := got.Load().(string); v != "198.51.100.7" {
		t.Fatalf("X-Forwarded-For = %q", v)
	}
}

func TestATricklingBodyIsCutAndAFinishedOneIsNot(t *testing.T) {
	old := bodyIdleTimeout
	bodyIdleTimeout = 100 * time.Millisecond
	defer func() { bodyIdleTimeout = old }()
	readErr := make(chan error, 1)
	srv := httptest.NewServer(logRequests(newRing(10), nil, http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		_, err := io.ReadAll(r.Body)
		if err != nil {
			readErr <- err
			return
		}
		// The body is in: a slow answer, as a long MCP call gives, is not cut.
		w.WriteHeader(http.StatusOK)
		_ = http.NewResponseController(w).Flush()
		time.Sleep(3 * bodyIdleTimeout)
		io.WriteString(w, "done")
	})))
	defer srv.Close()
	addr := strings.TrimPrefix(srv.URL, "http://")

	c, err := net.Dial("tcp", addr)
	if err != nil {
		t.Fatal(err)
	}
	defer c.Close()
	fmt.Fprintf(c, "POST /mcp HTTP/1.1\r\nHost: x\r\nContent-Length: 100\r\n\r\nonly ten b")
	select {
	case err := <-readErr:
		if err == nil {
			t.Fatal("no error")
		}
	case <-time.After(5 * time.Second):
		t.Fatal("a stalled body was waited on")
	}

	resp, err := http.Post(srv.URL+"/mcp", "application/json", strings.NewReader(`{"jsonrpc":"2.0"}`))
	if err != nil {
		t.Fatal(err)
	}
	defer resp.Body.Close()
	body, err := io.ReadAll(resp.Body)
	if err != nil || string(body) != "done" {
		t.Fatalf("answer %q, %v", body, err)
	}
}

func TestTheTunnelListenerHasNoCapPerSource(t *testing.T) {
	ln := limitTunnelConns(listenLocal(t)).(*limitedListener)
	// Through the relay every client is one source, so it may hold more than one address's share.
	for i := 0; i <= maxConnectionsPerSource; i++ {
		if !ln.admit("10.64.0.1", false) {
			t.Fatalf("connection %d from the relay was refused", i+1)
		}
	}
}
