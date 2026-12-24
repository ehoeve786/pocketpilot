package ppnet

import (
	"context"
	"crypto/tls"
	"fmt"
	"io"
	"net"
	"net/http"
	"net/http/httputil"
	"net/url"
	"sync"
	"sync/atomic"
	"time"

	"tailscale.com/ipn"
)

// newProxyServer serves HTTP that has already been decrypted by its listener, forwarding every
// request to the app's loopback-only remote MCP port, 127.0.0.1:targetPort. Each request adds a line
// to logs and, when onRequest is not nil, calls it.
func newProxyServer(targetPort int, logs *ring, onRequest func()) *http.Server {
	target := &url.URL{Scheme: "http", Host: fmt.Sprintf("127.0.0.1:%d", targetPort)}
	proxy := &httputil.ReverseProxy{
		Rewrite: func(r *httputil.ProxyRequest) {
			r.SetURL(target)
			// Keep the public host name: the app checks it and builds OAuth URLs from it.
			r.Out.Host = r.In.Host
			r.SetXForwarded()
			// A Funnel connection comes from Tailscale's relay; the app counts its limits by the client behind it.
			// Rewrite has already dropped any X-Forwarded-For the client sent.
			if src, _ := r.In.Context().Value(sourceKey{}).(string); src != "" {
				r.Out.Header.Set("X-Forwarded-For", src)
			}
		},
		// Stream MCP's server-sent events without buffering.
		FlushInterval: -1,
		ErrorHandler: func(w http.ResponseWriter, _ *http.Request, err error) {
			http.Error(w, "PocketPilot's server is not running on the phone", http.StatusBadGateway)
		},
	}
	return &http.Server{
		Handler:           logRequests(logs, onRequest, proxy),
		ReadHeaderTimeout: 30 * time.Second,
		// MCP and OAuth requests carry a bearer token and little else. Go's default of 1 MB lets a client that has
		// not signed in make the phone read and log that much per request.
		MaxHeaderBytes: maxHeaderBytes,
		// Bounds idle keep-alive connections, so a client that stops sending does not hold one open forever. An open
		// event stream that is still being read is not cut by this.
		IdleTimeout: 10 * time.Minute,
		// TLS is already terminated by the listener.
		TLSNextProto: map[string]func(*http.Server, *tls.Conn, http.Handler){},
		// limitConns worked out the source when it accepted the connection; a listener without it has none stored.
		ConnContext: func(ctx context.Context, c net.Conn) context.Context {
			var src string
			if lc := limitedOf(c); lc != nil {
				src = lc.source
			} else {
				src, _ = connSource(c)
			}
			return context.WithValue(ctx, sourceKey{}, src)
		},
	}
}

// sourceKey holds, in a request's context, the address of the client its connection came from.
type sourceKey struct{}

// limitedOf is the limitedConn c is or wraps in TLS, or nil.
func limitedOf(c net.Conn) *limitedConn {
	for {
		switch v := c.(type) {
		case *limitedConn:
			return v
		case *tls.Conn:
			c = v.NetConn()
		default:
			return nil
		}
	}
}

// connSource is the address of the client c came from and whether it came through Funnel, whose relay is the
// connection's own remote address.
func connSource(c net.Conn) (addr string, funnel bool) {
	for {
		switch v := c.(type) {
		case *tls.Conn:
			c = v.NetConn()
		case *ipn.FunnelConn:
			return v.Src.Addr().String(), true
		default:
			host, _, err := net.SplitHostPort(c.RemoteAddr().String())
			if err != nil {
				return c.RemoteAddr().String(), false
			}
			return host, false
		}
	}
}

// logRequests adds a line per request to the log (method, path, status, time taken), so the owner
// can copy it when a client such as claude.ai cannot connect. Tokens and bodies are not logged.
//
// onRequest is called once for a request to the MCP endpoint that the app answered without an error status, which
// it does only for a valid token. Other requests do not count, a refused one such as a scanner's without a token, or
// any to the sign-in pages and their metadata, which answer anyone: Funnel's auto-off would otherwise never come due
// on a public name.
//
// A request body must keep arriving: each read waits at most bodyIdleTimeout, so a client that trickles a body
// cannot hold a connection for long. Once the body is read the wait ends, so a long answer is not cut.
//
// A request, an event stream included, ends after maxRequestTime. A client that vanished therefore cannot hold a stream
// open for good; a client that still needs the stream reconnects.
func logRequests(logs *ring, onRequest func(), next http.Handler) http.Handler {
	return http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		start := time.Now()
		ctx, cancel := context.WithTimeout(r.Context(), maxRequestTime)
		defer cancel()
		counted := onRequest
		if r.URL.Path != mcpPath {
			counted = nil
		}
		if r.Body != nil && r.Body != http.NoBody {
			r.Body = &idleBody{ReadCloser: r.Body, rc: http.NewResponseController(w)}
		}
		rec := &statusRecorder{ResponseWriter: w, status: http.StatusOK, onAnswered: counted}
		next.ServeHTTP(rec, r.WithContext(ctx))
		logs.logf("ppnet: %s %s %s -> %d in %v (%s)", r.Method, r.Host, r.URL.Path, rec.status,
			time.Since(start).Round(time.Millisecond), r.UserAgent())
	})
}

// maxRequestTime is how long one request may run. A variable so a test can shorten it.
var maxRequestTime = 30 * time.Minute

// bodyIdleTimeout is how long a request body may pause between reads. A variable so a test can shorten it.
var bodyIdleTimeout = 30 * time.Second

// mcpPath is the app's MCP endpoint, the only path whose answers count as use.
const mcpPath = "/mcp"

// idleBody sets the connection's read deadline before a request body is read, moves it on each time data arrives and
// clears it once the body ends.
type idleBody struct {
	io.ReadCloser
	rc    *http.ResponseController
	armed atomic.Bool
	done  atomic.Bool
}

func (b *idleBody) Read(p []byte) (int, error) {
	// The deadline is set before the first read and moved on only when data arrived, not on every read.
	if b.armed.CompareAndSwap(false, true) {
		b.extend()
	}
	n, err := b.ReadCloser.Read(p)
	if err != nil {
		b.finish()
	} else if n > 0 {
		b.extend()
	}
	return n, err
}

func (b *idleBody) extend() {
	if !b.done.Load() {
		_ = b.rc.SetReadDeadline(time.Now().Add(bodyIdleTimeout))
	}
}

func (b *idleBody) Close() error {
	b.finish()
	return b.ReadCloser.Close()
}

// finish clears the deadline, so the server's own wait for the client to go away does not end the answer.
func (b *idleBody) finish() {
	if b.done.CompareAndSwap(false, true) {
		_ = b.rc.SetReadDeadline(time.Time{})
	}
}

// maxHeaderBytes bounds a request's line and headers.
const maxHeaderBytes = 32 << 10

// maxConnections bounds the connections one listener serves at a time. A handful of AI clients need a few each; the
// rest of the internet, when Funnel is on, cannot hold more than this many open.
const maxConnections = 64

// maxConnectionsPerSource bounds the connections one client address holds, so one client cannot take every slot.
const maxConnectionsPerSource = 16

// maxFunnelConnections bounds the connections from the internet through Funnel, so the owner's tailnet devices still
// find a slot while strangers hold the rest.
const maxFunnelConnections = 48

type statusRecorder struct {
	http.ResponseWriter
	status int
	// onAnswered is called when the first status is written and is not an error. It runs then, not when the
	// request ends, so a long event stream counts from its start.
	onAnswered func()
	wrote      bool
}

func (r *statusRecorder) WriteHeader(code int) {
	// 1xx statuses are interim: the real one follows.
	if !r.wrote && code >= 200 {
		r.wrote = true
		r.status = code
		if code < 400 && r.onAnswered != nil {
			r.onAnswered()
		}
	}
	r.ResponseWriter.WriteHeader(code)
}

func (r *statusRecorder) Write(b []byte) (int, error) {
	if !r.wrote {
		r.WriteHeader(http.StatusOK)
	}
	return r.ResponseWriter.Write(b)
}

// Unwrap lets http.ResponseController reach Flush, which streaming MCP responses need.
func (r *statusRecorder) Unwrap() http.ResponseWriter { return r.ResponseWriter }

// limitConns bounds how many connections accepted from ln are open at once; Accept waits while that many are. A
// connection over maxSource from one address, or over maxFunnel through Funnel, is closed.
func limitConns(ln net.Listener, max, maxSource, maxFunnel int) net.Listener {
	return &limitedListener{
		Listener:  ln,
		slots:     make(chan struct{}, max),
		closed:    make(chan struct{}),
		perSource: map[string]int{},
		maxSource: maxSource,
		maxFunnel: maxFunnel,
	}
}

type limitedListener struct {
	net.Listener
	slots     chan struct{}
	closed    chan struct{}
	closeOnce sync.Once

	mu                   sync.Mutex
	perSource            map[string]int
	funnel               int
	maxSource, maxFunnel int
}

func (l *limitedListener) Accept() (net.Conn, error) {
	for {
		select {
		case l.slots <- struct{}{}:
		case <-l.closed:
			return nil, net.ErrClosed
		}
		conn, err := l.Listener.Accept()
		if err != nil {
			<-l.slots
			return nil, err
		}
		src, funnel := connSource(conn)
		if !l.admit(src, funnel) {
			<-l.slots
			_ = conn.Close()
			continue
		}
		return &limitedConn{Conn: conn, source: src, funnel: funnel, release: func() {
			l.leave(src, funnel)
			<-l.slots
		}}, nil
	}
}

func (l *limitedListener) admit(src string, funnel bool) bool {
	l.mu.Lock()
	defer l.mu.Unlock()
	if l.perSource[src] >= l.maxSource || (funnel && l.funnel >= l.maxFunnel) {
		return false
	}
	l.perSource[src]++
	if funnel {
		l.funnel++
	}
	return true
}

func (l *limitedListener) leave(src string, funnel bool) {
	l.mu.Lock()
	defer l.mu.Unlock()
	l.perSource[src]--
	if l.perSource[src] == 0 {
		delete(l.perSource, src)
	}
	if funnel {
		l.funnel--
	}
}

func (l *limitedListener) Close() error {
	l.closeOnce.Do(func() { close(l.closed) })
	return l.Listener.Close()
}

type limitedConn struct {
	net.Conn
	source    string
	funnel    bool
	release   func()
	closeOnce sync.Once
}

func (c *limitedConn) Close() error {
	c.closeOnce.Do(c.release)
	return c.Conn.Close()
}
