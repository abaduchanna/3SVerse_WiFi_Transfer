package main

// relay.go - the optional Internet lane. The PC keeps one WebSocket to the
// relay; the phone's requests arrive through it encrypted with a key made from
// the 16-character code on the dashboard, so the relay cannot read them.
//
//	request  body  = nonce(12) + AES-256-GCM( len(4) + JSON{m,p,t} + body )
//	response frame = id(36) + nonce(12) + AES-256-GCM( status(2) + body )
//
// The request id is not part of what is signed; a replayed chunk only writes
// the same bytes to the same place, and t limits how old a request may be.

import (
	"bufio"
	"bytes"
	"context"
	"crypto/aes"
	"crypto/cipher"
	"crypto/rand"
	"crypto/sha256"
	"crypto/tls"
	"encoding/base64"
	"encoding/binary"
	"encoding/hex"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net"
	"net/http"
	"net/url"
	"os"
	"path/filepath"
	"strings"
	"sync"
	"time"
)

const (
	codeAlphabet = "ABCDEFGHJKMNPQRSTVWXYZ23456789"
	relayMaxBody = 20 << 20
	relayMaxAge  = 10 * time.Minute
)

var relayBase = "https://3sverse-transfer-relay.abaduchanna.workers.dev"

type internetLane struct {
	sv     *Server
	client *http.Client

	mu     sync.Mutex
	code   string
	on     bool
	state  string // off, connecting, ready, error
	detail string
	bytes  int64
	stop   context.CancelFunc
}

func newCode() string {
	out := make([]byte, 0, 16)
	b := make([]byte, 1)
	for len(out) < 16 {
		if _, err := rand.Read(b); err != nil {
			panic(err)
		}
		if int(b[0]) < 256-256%len(codeAlphabet) {
			out = append(out, codeAlphabet[int(b[0])%len(codeAlphabet)])
		}
	}
	return string(out)
}

// laneKeys turns the code into the public room name and the secret key.
func laneKeys(code string) (string, cipher.AEAD) {
	room := sha256.Sum256([]byte("3sverse-room:" + code))
	key := sha256.Sum256([]byte("3sverse-key:" + code))
	block, _ := aes.NewCipher(key[:])
	gcm, _ := cipher.NewGCM(block)
	return hex.EncodeToString(room[:]), gcm
}

func seal(gcm cipher.AEAD, plain []byte) []byte {
	nonce := make([]byte, gcm.NonceSize())
	if _, err := rand.Read(nonce); err != nil {
		panic(err)
	}
	return gcm.Seal(nonce, nonce, plain, nil)
}

func open(gcm cipher.AEAD, box []byte) ([]byte, error) {
	if len(box) < gcm.NonceSize()+gcm.Overhead() {
		return nil, errors.New("short message")
	}
	return gcm.Open(nil, box[:gcm.NonceSize()], box[gcm.NonceSize():], nil)
}

func newLane(sv *Server) *internetLane {
	l := &internetLane{sv: sv, client: &http.Client{Timeout: 10 * time.Minute}, state: "off"}
	if b, err := os.ReadFile(l.file()); err == nil && len(strings.TrimSpace(string(b))) == 16 {
		l.code = strings.TrimSpace(string(b))
	}
	return l
}

func (l *internetLane) file() string {
	dir, err := os.UserConfigDir()
	if err != nil {
		dir = l.sv.root
	}
	return filepath.Join(dir, "3SVerse WiFi Transfer", "internet-code.txt")
}

// set switches the lane on or off. fresh makes a new code, which cuts off
// every phone that knows the old one.
func (l *internetLane) set(on, fresh bool) error {
	l.mu.Lock()
	defer l.mu.Unlock()
	if l.stop != nil {
		l.stop()
		l.stop = nil
	}
	if l.code == "" || fresh {
		code := newCode()
		if err := os.MkdirAll(filepath.Dir(l.file()), 0o700); err != nil {
			return err
		}
		if err := os.WriteFile(l.file(), []byte(code), 0o600); err != nil {
			return err
		}
		l.code = code
	}
	l.on, l.state, l.detail = on, "off", ""
	if on {
		ctx, stop := context.WithCancel(context.Background())
		l.stop, l.state = stop, "connecting"
		go l.run(ctx, l.code)
	}
	return nil
}

func (l *internetLane) setState(ctx context.Context, state, detail string) {
	l.mu.Lock()
	defer l.mu.Unlock()
	if ctx.Err() == nil {
		l.state, l.detail = state, detail
	}
}

func (l *internetLane) snapshot() map[string]interface{} {
	l.mu.Lock()
	defer l.mu.Unlock()
	code := ""
	if l.on {
		code = l.code[:4] + "-" + l.code[4:8] + "-" + l.code[8:12] + "-" + l.code[12:]
	}
	return map[string]interface{}{"on": l.on, "state": l.state, "detail": l.detail, "bytes": l.bytes, "code": code}
}

func (l *internetLane) run(ctx context.Context, code string) {
	wait := time.Second
	for ctx.Err() == nil {
		started := time.Now()
		err := l.session(ctx, code)
		if ctx.Err() != nil {
			return
		}
		if time.Since(started) > time.Minute {
			wait = time.Second
		}
		l.setState(ctx, "error", fmt.Sprintf("Relay connection lost (%v). Trying again.", err))
		select {
		case <-ctx.Done():
		case <-time.After(wait):
		}
		if wait *= 2; wait > 30*time.Second {
			wait = 30 * time.Second
		}
	}
}

func (l *internetLane) session(ctx context.Context, code string) error {
	room, gcm := laneKeys(code)
	ws, err := dialWS(ctx, relayBase+"/v1/"+room+"/ws")
	if err != nil {
		return err
	}
	defer ws.conn.Close()
	done := make(chan struct{})
	defer close(done)
	go func() {
		t := time.NewTicker(25 * time.Second)
		defer t.Stop()
		for {
			select {
			case <-ctx.Done():
				ws.conn.Close()
				return
			case <-done:
				return
			case <-t.C:
				if ws.write(1, []byte("ping")) != nil {
					ws.conn.Close()
					return
				}
			}
		}
	}()
	l.setState(ctx, "ready", "")
	slots := make(chan struct{}, 6)
	for {
		op, msg, err := ws.read()
		if err != nil {
			return err
		}
		if op != 1 || len(msg) != 36 {
			continue
		}
		slots <- struct{}{}
		go func(id string) {
			defer func() { <-slots }()
			if out := l.answer(ctx, room, id, gcm); out != nil {
				ws.write(2, append([]byte(id), out...))
			}
		}(string(msg))
	}
}

// answer fetches one waiting request and runs it against the normal server.
// Anything that does not decrypt is dropped without a reply.
func (l *internetLane) answer(ctx context.Context, room, id string, gcm cipher.AEAD) []byte {
	req, err := http.NewRequestWithContext(ctx, "GET", relayBase+"/v1/"+room+"/body/"+url.PathEscape(id), nil)
	if err != nil {
		return nil
	}
	res, err := l.client.Do(req)
	if err != nil {
		return nil
	}
	defer res.Body.Close()
	if res.StatusCode != 200 {
		return nil
	}
	box, err := io.ReadAll(io.LimitReader(res.Body, relayMaxBody+1))
	if err != nil || len(box) > relayMaxBody {
		return nil
	}
	plain, err := open(gcm, box)
	if err != nil || len(plain) < 4 {
		return nil
	}
	n := int(binary.BigEndian.Uint32(plain))
	if n < 0 || n > len(plain)-4 {
		return nil
	}
	var head struct {
		M, P string
		T    int64
	}
	if json.Unmarshal(plain[4:4+n], &head) != nil {
		return nil
	}
	status, out := l.serve(head.M, head.P, head.T, plain[4+n:])
	l.mu.Lock()
	l.bytes += int64(len(box))
	l.mu.Unlock()
	reply := make([]byte, 2, 2+len(out))
	binary.BigEndian.PutUint16(reply, uint16(status))
	return seal(gcm, append(reply, out...))
}

// serve allows only what an upload needs. The dashboard, the outbox and the
// folder controls are never reachable from the Internet.
func (l *internetLane) serve(method, target string, sent int64, body []byte) (int, []byte) {
	if age := time.Since(time.UnixMilli(sent)); age > relayMaxAge || age < -relayMaxAge {
		return 408, []byte(`{"ok":false,"error":"phone and PC clocks differ by more than 10 minutes"}`)
	}
	u, err := url.ParseRequestURI(target)
	if err != nil || u.Host != "" {
		return 400, nil
	}
	switch method + " " + u.Path {
	case "GET /hello", "GET /manifest", "POST /plan", "PUT /file", "PUT /chunk", "POST /finish", "POST /done":
	default:
		return 403, []byte(`{"ok":false,"error":"not available over the Internet"}`)
	}
	r, err := http.NewRequest(method, target, bytes.NewReader(body))
	if err != nil {
		return 400, nil
	}
	r.RequestURI, r.RemoteAddr = target, "internet"
	w := &memoryWriter{head: http.Header{}, code: 200}
	l.sv.ServeHTTP(w, r)
	return w.code, w.buf.Bytes()
}

type memoryWriter struct {
	head http.Header
	buf  bytes.Buffer
	code int
}

func (w *memoryWriter) Header() http.Header         { return w.head }
func (w *memoryWriter) WriteHeader(c int)           { w.code = c }
func (w *memoryWriter) Write(b []byte) (int, error) { return w.buf.Write(b) }

// localPage reports whether a request comes from the dashboard on this PC.
// The code must not be readable by other devices on the WiFi or by websites.
func localPage(r *http.Request) bool {
	ip, _, err := net.SplitHostPort(r.RemoteAddr)
	if err != nil || net.ParseIP(ip) == nil || !net.ParseIP(ip).IsLoopback() {
		return false
	}
	host := r.Host
	if h, _, err := net.SplitHostPort(host); err == nil {
		host = h
	}
	if host != "localhost" && host != "127.0.0.1" && host != "::1" && host != "[::1]" {
		return false
	}
	o := r.Header.Get("Origin")
	return o == "" || o == "http://"+r.Host
}

func (sv *Server) handleInternet(w http.ResponseWriter, r *http.Request) {
	if !localPage(r) {
		http.Error(w, "open the dashboard on the PC itself", http.StatusForbidden)
		return
	}
	if r.Method == "POST" {
		q := r.URL.Query()
		if err := sv.lane.set(q.Get("on") == "1", q.Get("new") == "1"); err != nil {
			http.Error(w, err.Error(), http.StatusInternalServerError)
			return
		}
	}
	sv.writeJSON(w, sv.lane.snapshot())
}

// ---- the small part of RFC 6455 a client needs

type wsConn struct {
	conn net.Conn
	br   *bufio.Reader
	mu   sync.Mutex
}

func dialWS(ctx context.Context, address string) (*wsConn, error) {
	u, err := url.Parse(address)
	if err != nil {
		return nil, err
	}
	ctx, cancel := context.WithTimeout(ctx, 20*time.Second)
	defer cancel()
	port := u.Port()
	var conn net.Conn
	if u.Scheme == "https" {
		if port == "" {
			port = "443"
		}
		d := tls.Dialer{Config: &tls.Config{ServerName: u.Hostname(), NextProtos: []string{"http/1.1"}}}
		conn, err = d.DialContext(ctx, "tcp", net.JoinHostPort(u.Hostname(), port))
	} else {
		if port == "" {
			port = "80"
		}
		conn, err = (&net.Dialer{}).DialContext(ctx, "tcp", net.JoinHostPort(u.Hostname(), port))
	}
	if err != nil {
		return nil, err
	}
	conn.SetDeadline(time.Now().Add(20 * time.Second))
	key := make([]byte, 16)
	rand.Read(key)
	fmt.Fprintf(conn, "GET %s HTTP/1.1\r\nHost: %s\r\nUpgrade: websocket\r\nConnection: Upgrade\r\nSec-WebSocket-Version: 13\r\nSec-WebSocket-Key: %s\r\n\r\n",
		u.RequestURI(), u.Host, base64.StdEncoding.EncodeToString(key))
	br := bufio.NewReader(conn)
	res, err := http.ReadResponse(br, nil)
	if err != nil {
		conn.Close()
		return nil, err
	}
	if res.StatusCode != 101 {
		conn.Close()
		return nil, fmt.Errorf("relay answered %d", res.StatusCode)
	}
	conn.SetDeadline(time.Time{})
	return &wsConn{conn: conn, br: br}, nil
}

func (c *wsConn) write(op byte, p []byte) error {
	h := []byte{0x80 | op}
	switch n := len(p); {
	case n < 126:
		h = append(h, 0x80|byte(n))
	case n < 1<<16:
		h = append(h, 0x80|126, byte(n>>8), byte(n))
	default:
		h = append(h, 0x80|127)
		h = binary.BigEndian.AppendUint64(h, uint64(n))
	}
	mask := make([]byte, 4)
	rand.Read(mask)
	h = append(h, mask...)
	body := make([]byte, len(p))
	for i := range p {
		body[i] = p[i] ^ mask[i&3]
	}
	c.mu.Lock()
	defer c.mu.Unlock()
	c.conn.SetWriteDeadline(time.Now().Add(time.Minute))
	_, err := c.conn.Write(append(h, body...))
	return err
}

// read returns the next text or binary message. The relay only sends short,
// unfragmented ones. No message for 70 s means the pings are not answered.
func (c *wsConn) read() (byte, []byte, error) {
	for {
		c.conn.SetReadDeadline(time.Now().Add(70 * time.Second))
		var h [2]byte
		if _, err := io.ReadFull(c.br, h[:]); err != nil {
			return 0, nil, err
		}
		op, n := h[0]&15, int(h[1]&127)
		if h[1]&0x80 != 0 || n == 127 {
			return 0, nil, errors.New("unexpected frame")
		}
		if n == 126 {
			var e [2]byte
			if _, err := io.ReadFull(c.br, e[:]); err != nil {
				return 0, nil, err
			}
			n = int(binary.BigEndian.Uint16(e[:]))
		}
		p := make([]byte, n)
		if _, err := io.ReadFull(c.br, p); err != nil {
			return 0, nil, err
		}
		switch op {
		case 8:
			return 0, nil, errors.New("relay closed the connection")
		case 9:
			if err := c.write(10, p); err != nil {
				return 0, nil, err
			}
		case 1, 2:
			return op, p, nil
		}
	}
}
