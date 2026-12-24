package ppnet

import (
	"crypto/ed25519"
	"crypto/rand"
	"crypto/rsa"
	"encoding/base64"
	"encoding/binary"
	"errors"
	"net"
	"strings"
	"sync"
	"testing"
	"time"

	"golang.org/x/crypto/ssh"
)

// testServer runs an SSH server on 127.0.0.1 that accepts clientKey or the password "secret", answers each exec
// with "ran: <command>" on stdout, "warn" on stderr and exit status 3, and sleeps for the command "sleep".
func testServer(t *testing.T, clientKey ssh.PublicKey, extraHostKeys ...ssh.Signer) (port int, hostKey ssh.Signer) {
	t.Helper()
	_, hostPriv, _ := ed25519.GenerateKey(rand.Reader)
	hostKey, _ = ssh.NewSignerFromKey(hostPriv)
	config := &ssh.ServerConfig{
		PublicKeyCallback: func(_ ssh.ConnMetadata, key ssh.PublicKey) (*ssh.Permissions, error) {
			if clientKey != nil && string(key.Marshal()) == string(clientKey.Marshal()) {
				return nil, nil
			}
			return nil, errUnauthorized
		},
		PasswordCallback: func(_ ssh.ConnMetadata, password []byte) (*ssh.Permissions, error) {
			if string(password) == "secret" {
				return nil, nil
			}
			return nil, errUnauthorized
		},
	}
	config.AddHostKey(hostKey)
	for _, k := range extraHostKeys {
		config.AddHostKey(k)
	}
	listener, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { listener.Close() })
	go func() {
		for {
			conn, err := listener.Accept()
			if err != nil {
				return
			}
			go serveConn(conn, config)
		}
	}()
	return listener.Addr().(*net.TCPAddr).Port, hostKey
}

var errUnauthorized = errors.New("not allowed")

func serveConn(conn net.Conn, config *ssh.ServerConfig) {
	_, chans, reqs, err := ssh.NewServerConn(conn, config)
	if err != nil {
		return
	}
	go ssh.DiscardRequests(reqs)
	for newChannel := range chans {
		channel, requests, err := newChannel.Accept()
		if err != nil {
			continue
		}
		go func() {
			defer channel.Close()
			for req := range requests {
				if req.Type != "exec" {
					req.Reply(false, nil)
					continue
				}
				length := binary.BigEndian.Uint32(req.Payload[:4])
				command := string(req.Payload[4 : 4+length])
				req.Reply(true, nil)
				if command == "sleep" {
					time.Sleep(3 * time.Second)
				}
				if command == "drop" {
					channel.Write([]byte("rebooting"))
					conn.Close()
					return
				}
				channel.Write([]byte("ran: " + command))
				channel.Stderr().Write([]byte("warn"))
				status := make([]byte, 4)
				binary.BigEndian.PutUint32(status, 3)
				channel.SendRequest("exit-status", false, status)
				return
			}
		}()
	}
}

func TestSshExecWithAGeneratedKey(t *testing.T) {
	private, err := SshGenerateKey()
	if err != nil {
		t.Fatal(err)
	}
	line, err := SshPublicKey(private)
	if err != nil || !strings.HasPrefix(line, "ssh-ed25519 ") || !strings.HasSuffix(line, " pocketpilot") {
		t.Fatalf("public key line %q, %v", line, err)
	}
	clientKey, _, _, _, err := ssh.ParseAuthorizedKey([]byte(line))
	if err != nil {
		t.Fatal(err)
	}
	port, hostKey := testServer(t, clientKey)

	result, err := SshExec("127.0.0.1", port, "comma", private, "", "", "uptime", 5000, nil)
	if err != nil {
		t.Fatal(err)
	}
	if result.ExitCode != 3 || result.Stdout != "ran: uptime" || result.Stderr != "warn" || result.TimedOut {
		t.Fatalf("unexpected result %+v", result)
	}
	if !strings.HasPrefix(result.HostKey, hostKey.PublicKey().Type()+" ") {
		t.Fatalf("host key %q", result.HostKey)
	}

	// The pinned key lets the next call through.
	if _, err := SshExec("127.0.0.1", port, "comma", private, "", result.HostKey, "uptime", 5000, nil); err != nil {
		t.Fatal(err)
	}
}

func TestSshExecRefusesAChangedHostKey(t *testing.T) {
	private, _ := SshGenerateKey()
	line, _ := SshPublicKey(private)
	clientKey, _, _, _, _ := ssh.ParseAuthorizedKey([]byte(line))
	port, _ := testServer(t, clientKey)
	result, err := SshExec("127.0.0.1", port, "comma", private, "", "ssh-ed25519 AAAAother", "uptime", 5000, nil)
	if err != nil || result.Kind != SshKindHostKeyChanged || !strings.Contains(result.Error, "key changed") {
		t.Fatalf("expected a changed-key result, got %+v, %v", result, err)
	}
}

func TestSshExecWithAPassword(t *testing.T) {
	port, _ := testServer(t, nil)
	result, err := SshExec("127.0.0.1", port, "pi", "", "secret", "", "ls", 5000, nil)
	if err != nil || result.Stdout != "ran: ls" {
		t.Fatalf("result %+v, %v", result, err)
	}
	if refused, err := SshExec("127.0.0.1", port, "pi", "", "wrong", "", "ls", 5000, nil); err != nil || refused.Kind != SshKindAuth {
		t.Fatalf("a wrong password gave %+v, %v", refused, err)
	}
}

func TestSshExecTimesOut(t *testing.T) {
	port, _ := testServer(t, nil)
	started := time.Now()
	result, err := SshExec("127.0.0.1", port, "pi", "", "secret", "", "sleep", 1000, nil)
	if err != nil {
		t.Fatal(err)
	}
	if !result.TimedOut || result.ExitCode != -1 || time.Since(started) > 2500*time.Millisecond {
		t.Fatalf("result %+v after %s", result, time.Since(started))
	}
}

func TestSshExecNeedsAWayToSignIn(t *testing.T) {
	if _, err := SshExec("127.0.0.1", 22, "pi", "", "", "", "ls", 1000, nil); err == nil {
		t.Fatal("expected an error without a key or password")
	}
}

type recordingSink struct {
	mu     sync.Mutex
	stdout strings.Builder
	stderr strings.Builder
}

func (r *recordingSink) Output(stderr bool, text string) {
	r.mu.Lock()
	defer r.mu.Unlock()
	if stderr {
		r.stderr.WriteString(text)
	} else {
		r.stdout.WriteString(text)
	}
}

func TestSshExecStreamsOutputToTheSink(t *testing.T) {
	port, _ := testServer(t, nil)
	sink := &recordingSink{}
	result, err := SshExec("127.0.0.1", port, "pi", "", "secret", "", "ls", 5000, sink)
	if err != nil {
		t.Fatal(err)
	}
	if sink.stdout.String() != "ran: ls" || sink.stderr.String() != "warn" || result.Stdout != "ran: ls" {
		t.Fatalf("sink %q / %q, result %+v", sink.stdout.String(), sink.stderr.String(), result)
	}
}

func TestSshExecKeepsOutputWhenTheConnectionDrops(t *testing.T) {
	port, _ := testServer(t, nil)
	result, err := SshExec("127.0.0.1", port, "pi", "", "secret", "", "drop", 5000, nil)
	if err != nil {
		t.Fatal(err)
	}
	if !result.Closed || result.ExitCode != -1 || result.Stdout != "rebooting" {
		t.Fatalf("result %+v", result)
	}
}

func pinned(key ssh.PublicKey) string {
	return key.Type() + " " + base64.StdEncoding.EncodeToString(key.Marshal())
}

func TestSshExecAsksForThePinnedKeyType(t *testing.T) {
	rsaPriv, err := rsa.GenerateKey(rand.Reader, 2048)
	if err != nil {
		t.Fatal(err)
	}
	rsaKey, _ := ssh.NewSignerFromKey(rsaPriv)
	port, edKey := testServer(t, nil, rsaKey)
	for _, key := range []ssh.PublicKey{edKey.PublicKey(), rsaKey.PublicKey()} {
		result, err := SshExec("127.0.0.1", port, "pi", "", "secret", pinned(key), "ls", 5000, nil)
		if err != nil {
			t.Fatalf("pinned %s: %v", key.Type(), err)
		}
		if result.HostKey != pinned(key) {
			t.Fatalf("pinned %s, the server showed %s", key.Type(), result.HostKey)
		}
	}
	// A server that no longer has a key of the pinned type has changed its key.
	changed, err := SshExec("127.0.0.1", port, "pi", "", "secret", "ecdsa-sha2-nistp256 AAAAother", "ls", 5000, nil)
	if err != nil || changed.Kind != SshKindHostKeyChanged || !strings.Contains(changed.Error, "key changed") {
		t.Fatalf("expected a changed-key result, got %+v, %v", changed, err)
	}
}

func TestSshExecMarksUnreachableServers(t *testing.T) {
	// Nothing listens: the dial fails.
	closed, _ := net.Listen("tcp", "127.0.0.1:0")
	closedPort := closed.Addr().(*net.TCPAddr).Port
	closed.Close()
	// Something accepts but never speaks SSH: the deadline passes in the handshake.
	silent, _ := net.Listen("tcp", "127.0.0.1:0")
	defer silent.Close()
	go func() {
		for {
			c, err := silent.Accept()
			if err != nil {
				return
			}
			defer c.Close()
		}
	}()
	for _, port := range []int{closedPort, silent.Addr().(*net.TCPAddr).Port} {
		result, err := SshExec("127.0.0.1", port, "pi", "", "secret", "", "ls", 1000, nil)
		if err != nil || result.Kind != SshKindUnreachable || !strings.HasPrefix(result.Error, "could not reach ") {
			t.Fatalf("port %d: %+v, %v", port, result, err)
		}
	}
	// A refused sign-in is not a failed dial: other addresses would refuse it too.
	port, _ := testServer(t, nil)
	refused, err := SshExec("127.0.0.1", port, "pi", "", "wrong", "", "ls", 5000, nil)
	if err != nil || refused.Kind != SshKindAuth || !strings.HasPrefix(refused.Error, "could not sign in") {
		t.Fatalf("a refused sign-in gave %+v, %v", refused, err)
	}
}

func TestSshExecGivesUpOnASilentServerAtTheHandshakeDeadline(t *testing.T) {
	saved := sshHandshakeTimeout
	sshHandshakeTimeout = 300 * time.Millisecond
	defer func() { sshHandshakeTimeout = saved }()
	silent, _ := net.Listen("tcp", "127.0.0.1:0")
	defer silent.Close()
	go func() {
		for {
			c, err := silent.Accept()
			if err != nil {
				return
			}
			defer c.Close()
		}
	}()
	start := time.Now()
	// The command may take a minute, but a server that never speaks SSH is given up on at the handshake deadline.
	result, err := SshExec("127.0.0.1", silent.Addr().(*net.TCPAddr).Port, "pi", "", "secret", "", "ls", 60_000, nil)
	if err != nil || result.Kind != SshKindUnreachable {
		t.Fatalf("%+v, %v", result, err)
	}
	if elapsed := time.Since(start); elapsed > 5*time.Second {
		t.Fatalf("took %s, not the handshake deadline", elapsed)
	}
	// A server that answers still runs a command longer than the handshake deadline.
	port, _ := testServer(t, nil)
	ran, err := SshExec("127.0.0.1", port, "pi", "", "secret", "", "sleep", 60_000, nil)
	if err != nil || ran.Kind != "" || ran.TimedOut {
		t.Fatalf("a slow command gave %+v, %v", ran, err)
	}
}
