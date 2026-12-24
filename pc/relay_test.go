package main

import (
	"bufio"
	"bytes"
	"crypto/rand"
	"crypto/sha1"
	"crypto/sha256"
	"encoding/base64"
	"encoding/binary"
	"encoding/hex"
	"encoding/json"
	"fmt"
	"io"
	"net/http"
	"net/http/httptest"
	"net/url"
	"os"
	"path/filepath"
	"strings"
	"sync"
	"testing"
	"time"
)

// stubRelay does what relay/src/index.js does, in Go.
type stubRelay struct {
	mu      sync.Mutex
	pc      *wsConn
	room    string
	bodies  map[string][]byte
	answers map[string]chan []byte
	n       int
}

func (s *stubRelay) ServeHTTP(w http.ResponseWriter, r *http.Request) {
	p := strings.Split(r.URL.Path, "/") // "", v1, room, kind, id
	switch p[3] {
	case "ws":
		sum := sha1.Sum([]byte(r.Header.Get("Sec-WebSocket-Key") + "258EAFA5-E914-47DA-95CA-C5AB0DC85B11"))
		conn, rw, _ := w.(http.Hijacker).Hijack()
		fmt.Fprintf(rw, "HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\nConnection: Upgrade\r\nSec-WebSocket-Accept: %s\r\n\r\n", base64.StdEncoding.EncodeToString(sum[:]))
		rw.Flush()
		s.mu.Lock()
		s.pc, s.room = &wsConn{conn: conn, br: rw.Reader}, p[2]
		s.mu.Unlock()
		s.readPC(rw.Reader)
	case "body":
		s.mu.Lock()
		b := s.bodies[p[4]]
		s.mu.Unlock()
		w.Write(b)
	case "rpc":
		b, _ := io.ReadAll(r.Body)
		s.mu.Lock()
		if s.pc == nil || s.room != p[2] {
			s.mu.Unlock()
			w.WriteHeader(503)
			return
		}
		s.n++
		id := fmt.Sprintf("%036d", s.n)
		c := make(chan []byte, 1)
		s.bodies[id], s.answers[id] = b, c
		s.pc.conn.Write(append([]byte{0x81, 36}, id...))
		s.mu.Unlock()
		select {
		case out := <-c:
			w.Write(out)
		case <-time.After(700 * time.Millisecond):
			w.WriteHeader(504)
		}
	}
}

func (s *stubRelay) readPC(br *bufio.Reader) {
	for {
		var h [2]byte
		if _, err := io.ReadFull(br, h[:]); err != nil {
			return
		}
		n := uint64(h[1] & 127)
		if n == 126 {
			e := make([]byte, 2)
			io.ReadFull(br, e)
			n = uint64(binary.BigEndian.Uint16(e))
		} else if n == 127 {
			e := make([]byte, 8)
			io.ReadFull(br, e)
			n = binary.BigEndian.Uint64(e)
		}
		p := make([]byte, 4+n)
		io.ReadFull(br, p)
		for i := range p[4:] {
			p[4+i] ^= p[i&3]
		}
		if h[0]&15 == 2 {
			s.mu.Lock()
			c := s.answers[string(p[4:40])]
			s.mu.Unlock()
			c <- p[40:]
		}
	}
}

type fakePhone struct{ base, code string }

func (f fakePhone) call(method, target string, body []byte, at time.Time) (int, map[string]interface{}) {
	room, gcm := laneKeys(f.code)
	head, _ := json.Marshal(map[string]interface{}{"m": method, "p": target, "t": at.UnixMilli()})
	plain := binary.BigEndian.AppendUint32(nil, uint32(len(head)))
	plain = append(append(plain, head...), body...)
	res, err := http.Post(f.base+"/v1/"+room+"/rpc", "application/octet-stream", bytes.NewReader(seal(gcm, plain)))
	if err != nil {
		return 0, nil
	}
	defer res.Body.Close()
	box, _ := io.ReadAll(res.Body)
	if res.StatusCode != 200 {
		return res.StatusCode, nil
	}
	out, err := open(gcm, box)
	if err != nil {
		return -1, nil
	}
	m := map[string]interface{}{}
	json.Unmarshal(out[2:], &m)
	return int(binary.BigEndian.Uint16(out)), m
}

func lanUp(t *testing.T, base, method, target string, body []byte) (int, map[string]interface{}) {
	t.Helper()
	r, _ := http.NewRequest(method, base+target, bytes.NewReader(body))
	res, err := http.DefaultClient.Do(r)
	if err != nil {
		t.Fatal(err)
	}
	defer res.Body.Close()
	m := map[string]interface{}{}
	json.NewDecoder(res.Body).Decode(&m)
	return res.StatusCode, m
}

func setup(t *testing.T) (*Server, string, fakePhone) {
	t.Helper()
	cfg := t.TempDir()
	t.Setenv("AppData", cfg)
	t.Setenv("XDG_CONFIG_HOME", cfg)
	t.Setenv("HOME", cfg)
	testRelay = &stubRelay{bodies: map[string][]byte{}, answers: map[string]chan []byte{}}
	relay := httptest.NewServer(testRelay)
	old := relayBase
	relayBase = relay.URL
	sv := NewServer(t.TempDir())
	lan := httptest.NewServer(sv)
	if err := sv.lane.set(true, false); err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { sv.lane.set(false, false); lan.Close(); relay.CloseClientConnections(); relayBase = old })
	for i := 0; sv.lane.snapshot()["state"] != "ready"; i++ {
		if i > 200 {
			t.Fatal("lane not ready", sv.lane.snapshot())
		}
		time.Sleep(10 * time.Millisecond)
	}
	return sv, lan.URL, fakePhone{relay.URL, sv.lane.code}
}

func finish(t *testing.T, base, q string) map[string]interface{} {
	t.Helper()
	for i := 0; i < 300; i++ {
		if _, m := lanUp(t, base, "POST", "/finish?"+q, nil); m["state"] != "hashing" {
			return m
		}
		time.Sleep(10 * time.Millisecond)
	}
	t.Fatal("still hashing")
	return nil
}

func TestBothLanesMakeOneVerifiedFile(t *testing.T) {
	sv, lan, phone := setup(t)
	data := make([]byte, 5<<20+123)
	rand.Read(data)
	sum := sha256.Sum256(data)
	const part = 1 << 20
	q := func(off int) string {
		return fmt.Sprintf("/chunk?path=%s&off=%d&total=%d&u=abc", url.QueryEscape("Camera/film 1.mp4"), off, len(data))
	}
	var wg sync.WaitGroup
	for off := 0; off < len(data); off += part {
		if off == 2*part {
			continue // lost on the way
		}
		b := data[off:min(off+part, len(data))]
		if off == 3*part {
			b = append([]byte{}, b...)
			b[7] ^= 1 // damaged on the way
		}
		wg.Add(1)
		go func() {
			defer wg.Done()
			var code int
			if off/part%2 == 0 {
				code, _ = lanUp(t, lan, "PUT", q(off), b)
			} else {
				code, _ = phone.call("PUT", q(off), b, time.Now())
			}
			if code != 200 {
				t.Errorf("chunk %d: %d", off, code)
			}
		}()
	}
	wg.Wait()
	fq := fmt.Sprintf("path=%s&total=%d&u=abc&sha256=%s", url.QueryEscape("Camera/film 1.mp4"), len(data), hex.EncodeToString(sum[:]))
	m := finish(t, lan, fq)
	if m["state"] != "missing" {
		t.Fatal("lost range not reported", m)
	}
	first := m["ranges"].([]interface{})[0].(map[string]interface{})
	if int(first["Off"].(float64)) != 2*part || int(first["Len"].(float64)) != part {
		t.Fatal("wrong range", first)
	}
	lanUp(t, lan, "PUT", q(2*part), data[2*part:3*part])
	if m = finish(t, lan, fq); m["state"] != "mismatch" {
		t.Fatal("damaged file accepted", m)
	}
	final := filepath.Join(sv.root, "Camera", "film 1.mp4")
	if _, err := os.Stat(final); err == nil {
		t.Fatal("damaged file was given its real name")
	}
	for off := 0; off < len(data); off += part {
		phone.call("PUT", q(off), data[off:min(off+part, len(data))], time.Now())
	}
	if m = finish(t, lan, fq); m["state"] != "ok" {
		t.Fatal(m)
	}
	phone.call("PUT", q(0), make([]byte, part), time.Now()) // late duplicate
	got, _ := os.ReadFile(final)
	if !bytes.Equal(got, data) {
		t.Fatal("file differs")
	}
	if m = finish(t, lan, fq); m["state"] != "ok" {
		t.Fatal("repeated finish", m)
	}
}

func TestInternetLaneLimits(t *testing.T) {
	sv, lan, phone := setup(t)
	if c, m := phone.call("GET", "/hello", nil, time.Now()); c != 200 || m["version"] != version {
		t.Fatal(c, m)
	}
	for _, p := range []string{"GET /", "GET /stats", "GET /outbox/list", "GET /outbox/file?name=x", "POST /open-folder", "POST /internet?on=0", "GET /internet", "POST /outbox/clear"} {
		f := strings.Fields(p)
		if c, _ := phone.call(f[0], f[1], nil, time.Now()); c != 403 {
			t.Errorf("%s answered %d", p, c)
		}
	}
	if c, _ := phone.call("PUT", "/file?path=..%2F..%2Fevil.txt", []byte("x"), time.Now()); c == 200 {
		if _, err := os.Stat(filepath.Join(filepath.Dir(filepath.Dir(sv.root)), "evil.txt")); err == nil {
			t.Fatal("escaped the folder")
		}
	}
	if c, _ := phone.call("GET", "/hello", nil, time.Now().Add(-time.Hour)); c != 408 {
		t.Fatal("old request answered", c)
	}
	if c, _ := (fakePhone{phone.base, newCode()}).call("GET", "/hello", nil, time.Now()); c != 503 {
		t.Fatal("wrong code reached a PC", c)
	}
	// right room, wrong key: no answer at all
	room, _ := laneKeys(phone.code)
	_, bad := laneKeys(newCode())
	res, _ := http.Post(phone.base+"/v1/"+room+"/rpc", "", bytes.NewReader(seal(bad, make([]byte, 64))))
	if res.StatusCode != 504 {
		t.Fatal("wrong key answered", res.StatusCode)
	}
	old := phone.code
	if err := sv.lane.set(true, true); err != nil || sv.lane.code == old {
		t.Fatal("no new code", err)
	}
	for host, want := range map[string]int{"": 200, "192.168.1.5:8765": 403, "evil.example": 403} {
		r, _ := http.NewRequest("GET", lan+"/internet", nil)
		if host != "" {
			r.Host = host
		}
		res, _ := http.DefaultClient.Do(r)
		if res.StatusCode != want {
			t.Errorf("host %q: %d", host, res.StatusCode)
		}
	}
	r, _ := http.NewRequest("POST", lan+"/internet?on=1", nil)
	r.Header.Set("Origin", "https://evil.example")
	if res, _ := http.DefaultClient.Do(r); res.StatusCode != 403 {
		t.Fatal("other website could switch the lane", res.StatusCode)
	}
}

func TestLaneReconnects(t *testing.T) {
	sv, _, phone := setup(t)
	relay := sv.lane
	// drop the socket from the relay side
	resp := make(chan bool, 1)
	go func() {
		for i := 0; i < 400; i++ {
			if c, _ := phone.call("GET", "/hello", nil, time.Now()); c == 200 && i > 0 {
				resp <- true
				return
			}
			if i == 0 {
				relay.client.CloseIdleConnections()
				killSocket()
			}
			time.Sleep(10 * time.Millisecond)
		}
		resp <- false
	}()
	if !<-resp {
		t.Fatal("no reconnect")
	}
}

func killSocket() {
	testRelay.mu.Lock()
	defer testRelay.mu.Unlock()
	testRelay.pc.conn.Close()
	testRelay.pc = nil
}

var testRelay *stubRelay

func TestOldPhoneStillWorks(t *testing.T) {
	sv, lan, _ := setup(t)
	if c, _ := lanUp(t, lan, "PUT", "/file?path=old.txt", []byte("hello")); c != 200 {
		t.Fatal(c)
	}
	if b, _ := os.ReadFile(filepath.Join(sv.root, "old.txt")); string(b) != "hello" {
		t.Fatal("old upload", string(b))
	}
	body := []byte("small file")
	sum := sha256.Sum256(body)
	if c, _ := lanUp(t, lan, "PUT", "/file?path=new.txt&sha=tail", append(append([]byte{}, body...), sum[:]...)); c != 200 {
		t.Fatal(c)
	}
	sum[0] ^= 1
	if c, _ := lanUp(t, lan, "PUT", "/file?path=bad.txt&sha=tail", append(append([]byte{}, body...), sum[:]...)); c == 200 {
		t.Fatal("bad hash accepted")
	}
	if _, err := os.Stat(filepath.Join(sv.root, "bad.txt")); err == nil {
		t.Fatal("bad file kept")
	}
}

func TestOwnHost(t *testing.T) {
	for host, want := range map[string]bool{
		"192.168.1.5:8765": true, "[::1]:8765": true, "localhost:8765": true, "MY-PC:8765": true, "my-pc.local": true,
		"evil.example.com:8765": false, "192.168.1.5.evil.com": false,
	} {
		if ownHost(host) != want {
			t.Errorf("%s: want %v", host, want)
		}
	}
}

func TestReplacedUploadIsNotCalledFinished(t *testing.T) {
	sv := NewServer(t.TempDir())
	do := func(method, target, body string) *httptest.ResponseRecorder {
		r := httptest.NewRequest(method, "http://127.0.0.1"+target, strings.NewReader(body))
		w := httptest.NewRecorder()
		sv.ServeHTTP(w, r)
		return w
	}
	do("PUT", "/chunk?path=a.bin&off=0&total=4&u=one", "abcd")
	do("PUT", "/chunk?path=a.bin&off=0&total=4&u=two", "wxyz")
	sum := func(s string) string { h := sha256.Sum256([]byte(s)); return hex.EncodeToString(h[:]) }
	if w := do("POST", "/finish?path=a.bin&total=4&u=one&sha256="+sum("abcd"), ""); w.Code != 409 {
		t.Fatal("replaced upload:", w.Code, w.Body)
	}
	if w := do("POST", "/finish?path=a.bin&total=4&u=two&sha256="+sum("wxyz"), ""); !strings.Contains(w.Body.String(), `"ok"`) || w.Code != 200 {
		t.Fatal("second upload:", w.Code, w.Body)
	}
	if b, _ := os.ReadFile(filepath.Join(sv.root, "a.bin")); string(b) != "wxyz" {
		t.Fatalf("kept %q", b)
	}
}
