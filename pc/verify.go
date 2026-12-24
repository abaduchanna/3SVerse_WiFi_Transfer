package main

// SHA-256 verification. A file only gets its final name after the PC has the
// same SHA-256 as the phone's copy. Three paths:
//
//   PUT  /file?path&sha=tail         small file; the last 32 body bytes are the hash
//   PUT  /chunk?path&off&total&u     range of a big file, kept as .part ...
//   POST /finish?path&total&u&sha256 ... until this checks it (poll while "hashing")
//   GET  /outbox/sum?name            hash of a queued file, for the phone to compare
//
// Apps older than 1.8.0 send none of these parameters and work as before.

import (
	"bytes"
	"crypto/sha256"
	"encoding/hex"
	"fmt"
	"io"
	"net/http"
	"os"
	"path/filepath"
	"sort"
	"sync"
	"time"
)

type span struct{ Off, Len int64 }

// upload is one big file on its way in. Chunk writers hold mu for reading, so
// finish (which holds it for writing) never renames under an open handle.
type upload struct {
	mu    sync.RWMutex
	id    string
	total int64

	gotMu sync.Mutex
	got   map[int64]int64

	hashing bool   // guarded by Server.upMu
	result  string // "", "ok", "mismatch" or an error text; guarded by Server.upMu
}

// missing returns the byte ranges that have not arrived. It merges ranges
// instead of adding lengths, so overlapping or repeated ones cannot hide a gap.
func (u *upload) missing() []span {
	u.gotMu.Lock()
	have := make([]span, 0, len(u.got))
	for o, l := range u.got {
		have = append(have, span{o, l})
	}
	u.gotMu.Unlock()
	sort.Slice(have, func(i, j int) bool { return have[i].Off < have[j].Off })
	gaps := []span{}
	var at int64
	for _, s := range have {
		if s.Off > at {
			gaps = append(gaps, span{at, s.Off - at})
		}
		if end := s.Off + s.Len; end > at {
			at = end
		}
	}
	if at < u.total {
		gaps = append(gaps, span{at, u.total - at})
	}
	return gaps
}

// uploadFor returns the running upload for rel. A new id starts over; an id
// that already finished returns nil, so a late duplicate range is ignored.
func (sv *Server) uploadFor(rel, id string, total int64) *upload {
	sv.upMu.Lock()
	defer sv.upMu.Unlock()
	if _, over := sv.finished[id]; over {
		return nil
	}
	u := sv.uploads[rel]
	if u != nil && u.id == id && u.total == total {
		return u
	}
	if u != nil {
		sv.finished[u.id] = false // replaced: its stragglers are dropped
	}
	u = &upload{id: id, total: total, got: map[int64]int64{}}
	sv.uploads[rel] = u
	return u
}

func (sv *Server) isCurrent(rel string, u *upload) bool {
	sv.upMu.Lock()
	defer sv.upMu.Unlock()
	return sv.uploads[rel] == u
}

// storeVerifiedChunk writes one range of an upload that will be checked by
// /finish. It never renames.
func (sv *Server) storeVerifiedChunk(r *http.Request, rel, id string, off, total int64) error {
	u := sv.uploadFor(rel, id, total)
	if u == nil {
		io.Copy(io.Discard, r.Body)
		return nil
	}
	u.mu.RLock()
	defer u.mu.RUnlock()
	if !sv.isCurrent(rel, u) {
		io.Copy(io.Discard, r.Body)
		return nil
	}
	tmp := filepath.Join(sv.root, filepath.FromSlash(rel)) + ".part"
	n, err := writeRange(r, tmp, off, total, sv.st.addWireBytes)
	if err == nil && n != r.ContentLength {
		err = fmt.Errorf("short range: %d of %d", n, r.ContentLength)
	}
	if err != nil {
		return err
	}
	u.gotMu.Lock()
	u.got[off] = n
	u.gotMu.Unlock()
	return nil
}

// handleFinish answers with state "ok", "missing" (plus ranges), "hashing"
// (ask again), or "mismatch" (send the file again).
func (sv *Server) handleFinish(w http.ResponseWriter, r *http.Request) {
	io.Copy(io.Discard, r.Body)
	q := r.URL.Query()
	rel, err := sanitizeRel(q.Get("path"))
	var total int64
	if err == nil {
		_, err = fmt.Sscan(q.Get("total"), &total)
	}
	want, herr := hex.DecodeString(q.Get("sha256"))
	id := q.Get("u")
	if err != nil || herr != nil || len(want) != sha256.Size || id == "" || total <= 0 {
		sv.writeJSONCode(w, http.StatusBadRequest, map[string]interface{}{"ok": false, "error": "bad finish request"})
		return
	}
	state := func(s string, extra map[string]interface{}) {
		m := map[string]interface{}{"ok": true, "state": s}
		for k, v := range extra {
			m[k] = v
		}
		sv.writeJSON(w, m)
	}

	sv.upMu.Lock()
	if kept, over := sv.finished[id]; over {
		sv.upMu.Unlock()
		if !kept {
			sv.writeJSONCode(w, http.StatusConflict, map[string]interface{}{"ok": false, "error": "another transfer sent a file with the same name"})
			return
		}
		state("ok", nil) // the answer to an earlier finish was lost on the way
		return
	}
	u := sv.uploads[rel]
	if u == nil || u.id != id || u.total != total {
		sv.upMu.Unlock()
		state("missing", map[string]interface{}{"ranges": []span{{0, total}}})
		return
	}
	if u.hashing {
		sv.upMu.Unlock()
		state("hashing", nil)
		return
	}
	if res := u.result; res != "" {
		u.result = ""
		sv.upMu.Unlock()
		if res == "mismatch" {
			state(res, nil)
		} else {
			sv.writeJSONCode(w, http.StatusInternalServerError, map[string]interface{}{"ok": false, "error": res})
		}
		return
	}
	sv.upMu.Unlock()

	if gaps := u.missing(); len(gaps) > 0 {
		state("missing", map[string]interface{}{"ranges": gaps})
		return
	}
	sv.upMu.Lock()
	if u.hashing || u.result != "" || sv.uploads[rel] != u {
		sv.upMu.Unlock()
		state("hashing", nil)
		return
	}
	u.hashing = true
	sv.upMu.Unlock()

	done := make(chan string, 1)
	go func() { done <- sv.checkAndRename(rel, u, want) }()
	select {
	case res := <-done:
		sv.upMu.Lock()
		u.result = "" // delivered right here
		sv.upMu.Unlock()
		if res == "ok" || res == "mismatch" {
			state(res, nil)
		} else {
			sv.writeJSONCode(w, http.StatusInternalServerError, map[string]interface{}{"ok": false, "error": res})
		}
	case <-time.After(2 * time.Second):
		state("hashing", nil)
	}
}

func (sv *Server) checkAndRename(rel string, u *upload, want []byte) string {
	u.mu.Lock()
	defer u.mu.Unlock()
	final := filepath.Join(sv.root, filepath.FromSlash(rel))
	tmp := final + ".part"
	res := "ok"
	sum, err := hashFile(tmp)
	switch {
	case err != nil:
		res = err.Error()
	case !bytes.Equal(sum, want):
		res = "mismatch"
	default:
		if err := os.Rename(tmp, final); err != nil {
			res = err.Error()
		}
	}
	sv.upMu.Lock()
	u.hashing = false
	u.result = res
	if res == "ok" {
		sv.finished[u.id] = true
		delete(sv.uploads, rel)
	} else if res == "mismatch" {
		// Nothing tells us which range is wrong, so the whole file comes again.
		u.gotMu.Lock()
		u.got = map[int64]int64{}
		u.gotMu.Unlock()
		fmt.Printf("  [!] %s did not match its SHA-256 - asking the phone to send it again\n", rel)
	}
	sv.upMu.Unlock()
	if res == "ok" {
		sv.fileArrived(rel, u.total, true)
	}
	return res
}

// fileArrived books a finished file.
func (sv *Server) fileArrived(rel string, n int64, verified bool) {
	sv.st.mu.Lock()
	sv.st.manifest[filepath.ToSlash(rel)] = n
	sv.st.filesDone++
	sv.st.bytesDone += n
	if verified {
		sv.st.verified++
	}
	f, b := sv.st.filesDone, sv.st.bytesDone
	sv.st.mu.Unlock()
	sv.logFile(rel, n, f, b)
}

func hashFile(path string) ([]byte, error) {
	f, err := os.Open(path)
	if err != nil {
		return nil, err
	}
	defer f.Close()
	h := sha256.New()
	bufp := copyBufPool.Get().(*[]byte)
	defer copyBufPool.Put(bufp)
	if _, err := io.CopyBuffer(h, f, *bufp); err != nil {
		return nil, err
	}
	return h.Sum(nil), nil
}

// receiveWithTail stores a body whose last 32 bytes are the SHA-256 of the rest.
func receiveWithTail(r *http.Request, dst string, onChunk func(int)) (int64, error) {
	size := r.ContentLength - sha256.Size
	if size < 0 {
		return 0, fmt.Errorf("body too short for a SHA-256")
	}
	if err := os.MkdirAll(filepath.Dir(dst), 0o755); err != nil {
		return 0, err
	}
	f, err := os.Create(dst)
	if err != nil {
		return 0, err
	}
	bufp := copyBufPool.Get().(*[]byte)
	defer copyBufPool.Put(bufp)
	h := sha256.New()
	src := io.TeeReader(io.LimitReader(r.Body, size), io.MultiWriter(h, progressWriter(onChunk)))
	n, err := io.CopyBuffer(f, src, *bufp)
	if cerr := f.Close(); err == nil {
		err = cerr
	}
	if err != nil {
		return n, err
	}
	if n != size {
		return n, fmt.Errorf("short file: %d of %d", n, size)
	}
	tail := make([]byte, sha256.Size)
	if _, err := io.ReadFull(r.Body, tail); err != nil {
		return n, err
	}
	if !bytes.Equal(tail, h.Sum(nil)) {
		return n, errMismatch
	}
	return n, nil
}

var errMismatch = fmt.Errorf("sha256 mismatch")

type sumEntry struct {
	size  int64
	mod   time.Time
	sum   string
	ready bool
}

// handleOutboxSum hashes a queued file in the background; the phone asks again
// while the state is "hashing".
func (sv *Server) handleOutboxSum(w http.ResponseWriter, r *http.Request) {
	rel, err := sanitizeRel(r.URL.Query().Get("name"))
	if err != nil {
		sv.writeJSONCode(w, http.StatusBadRequest, map[string]interface{}{"ok": false, "error": err.Error()})
		return
	}
	path := filepath.Join(sv.outbox, filepath.FromSlash(rel))
	fi, err := os.Stat(path)
	if err != nil {
		sv.writeJSONCode(w, http.StatusNotFound, map[string]interface{}{"ok": false, "error": "not in the outbox"})
		return
	}
	sv.upMu.Lock()
	e := sv.sums[rel]
	if e == nil || e.size != fi.Size() || !e.mod.Equal(fi.ModTime()) {
		e = &sumEntry{size: fi.Size(), mod: fi.ModTime()}
		sv.sums[rel] = e
		go func() {
			sum, err := hashFile(path)
			sv.upMu.Lock()
			defer sv.upMu.Unlock()
			if err != nil {
				delete(sv.sums, rel)
				return
			}
			e.sum, e.ready = hex.EncodeToString(sum), true
		}()
	}
	sv.upMu.Unlock()
	for i := 0; i < 20; i++ {
		sv.upMu.Lock()
		ready, sum := e.ready, e.sum
		sv.upMu.Unlock()
		if ready {
			sv.writeJSON(w, map[string]interface{}{"ok": true, "state": "ok", "sha256": sum, "size": fi.Size()})
			return
		}
		time.Sleep(100 * time.Millisecond)
	}
	sv.writeJSON(w, map[string]interface{}{"ok": true, "state": "hashing"})
}
