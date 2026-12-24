// 3SVerse WiFi Transfer - PC side (single static exe, no installer).
//
// Run it: the firewall rules are added automatically (one UAC prompt the
// first time) and the dashboard opens in a real app window (WebView2;
// -browser falls back to an Edge/Chrome app window). The phone app on the
// same WiFi auto-finds this PC (UDP broadcast).
//
// Two-way transfer:
//
//      Phone -> PC: the phone streams a picked folder here (PUT /file).
//      PC -> Phone: drop files on the dashboard into the outbox; the phone
//      app pulls them (GET /outbox/file) into its Downloads folder.
//
// Endpoints used by the phone app:
//
//      GET  /hello            -> {"ok":true,"app":...,"free":<bytes>,"outbox":N,"outboxBytes":B}
//      GET  /manifest         -> {"ok":true,"files":{"rel/path":size,...}}  (resume)
//      PUT  /file?path=<rel>  -> streams body to <save>/<rel> (atomic .part rename)
//      PUT  /chunk?path=<rel>&off=<o>&total=<t> -> one byte range of a big file;
//                                the phone sends several ranges in parallel and
//                                the file is renamed once every range landed
//      GET  /outbox/file + Range -> one byte range (parallel PC -> phone)
//      POST /done             -> summary
//      GET  /outbox/list      -> {"ok":true,"files":[{"name":...,"size":...},..]}
//      GET  /outbox/file?name=<rel> -> streams one outbox file (removed after)
//      POST /outbox/done      -> {"names":[...]} ack (files removed)
//
// Endpoints used by the dashboard:
//
//      POST /outbox?name=<rel> -> queue a file for the phone
//      POST /outbox/clear      -> empty the outbox
package main

import (
        "encoding/json"
        "fmt"
        "io"
        "net"
        "net/http"
        "os"
        "os/signal"
        "path/filepath"
        "regexp"
        "strings"
        "sync"
        "syscall"
        "time"
)

const (
        port      = 8765
        discPort  = 8766
        discMagic = "3SVERSE-XFER"
        version   = "1.8.0"
)

var driveRe = regexp.MustCompile(`^[A-Za-z]:`)

var reserved = map[string]bool{
        "CON": true, "PRN": true, "AUX": true, "NUL": true,
        "COM1": true, "COM2": true, "COM3": true, "COM4": true, "COM5": true,
        "COM6": true, "COM7": true, "COM8": true, "COM9": true,
        "LPT1": true, "LPT2": true, "LPT3": true, "LPT4": true, "LPT5": true,
        "LPT6": true, "LPT7": true, "LPT8": true, "LPT9": true,
}

// sanitizeRel validates + cleans a relative path from the phone.
func sanitizeRel(rel string) (string, error) {
        if rel == "" {
                return "", fmt.Errorf("empty path")
        }
        raw := strings.ReplaceAll(rel, "\\", "/")
        if strings.HasPrefix(raw, "/") || strings.HasPrefix(raw, "~") || driveRe.MatchString(raw) {
                return "", fmt.Errorf("absolute path forbidden")
        }
        raw = strings.Trim(raw, "/")
        if raw == "" {
                return "", fmt.Errorf("empty path")
        }
        var parts []string
        for _, seg := range strings.Split(raw, "/") {
                if seg == "" || seg == "." || seg == ".." {
                        return "", fmt.Errorf("bad path segment")
                }
                for _, ch := range []string{"<", ">", ":", "\"", "|", "?", "*"} {
                        seg = strings.ReplaceAll(seg, ch, "_")
                }
                stem := strings.ToUpper(strings.Split(seg, ".")[0])
                if reserved[stem] {
                        seg = "_" + seg
                }
                seg = strings.TrimRight(seg, " .")
                if seg == "" {
                        seg = "_"
                }
                parts = append(parts, seg)
        }
        return filepath.Join(parts...), nil
}

func lanIP() string {
        conn, err := net.Dial("udp", "8.8.8.8:80")
        if err != nil {
                return "127.0.0.1"
        }
        defer conn.Close()
        return conn.LocalAddr().(*net.UDPAddr).IP.String()
}

// ---------------------------------------------------------------- stats

type Stats struct {
        mu        sync.Mutex
        manifest  map[string]int64
        filesDone int64
        bytesDone int64
        verified  int64 // files whose SHA-256 matched the phone's copy
        speed     float64
        wireBytes int64
        lastT     time.Time
        lastWire  int64
        // parts: rel -> (offset -> length) of byte ranges fully written for an
        // in-progress chunked upload. A set, not a sum, so a retried range that
        // the server already stored is never counted twice.
        parts    map[string]map[int64]int64
        lastLogT time.Time
        // plan: what the phone announced for the running transfer (POST
        // /plan) - drives the dashboard progress bar + ETA.
        planFiles     int64
        planBytes     int64
        planWireStart int64
        planFileStart int64
        planAt        time.Time
}

func NewStats(root string) *Stats {
        s := &Stats{manifest: map[string]int64{}, parts: map[string]map[int64]int64{}, lastT: time.Now()}
        filepath.Walk(root, func(path string, info os.FileInfo, err error) error {
                if err != nil {
                        return nil
                }
                if info.IsDir() && (info.Name() == ".outbox" || info.Name() == ".part") {
                        return filepath.SkipDir // outbox is not phone->PC storage
                }
                if info.IsDir() || strings.HasSuffix(path, ".part") {
                        return nil
                }
                rel, rerr := filepath.Rel(root, path)
                if rerr == nil {
                        s.manifest[filepath.ToSlash(rel)] = info.Size()
                }
                return nil
        })
        return s
}

func (s *Stats) tick() {
        s.mu.Lock()
        defer s.mu.Unlock()
        dt := time.Since(s.lastT).Seconds()
        if dt >= 1 {
                instant := float64(s.wireBytes-s.lastWire) / dt
                if instant < 0 {
                        instant = 0
                }
                if instant == 0 {
                        s.speed = 0
                } else if s.speed <= 0 {
                        s.speed = instant
                } else {
                        s.speed = s.speed*0.65 + instant*0.35
                }
                s.lastT = time.Now()
                s.lastWire = s.wireBytes
        }
}

// addWireBytes records bytes while they arrive, not only after a whole file
// is flushed and renamed. This keeps the dashboard speed live for large files.
func (s *Stats) addWireBytes(n int) {
        s.mu.Lock()
        s.wireBytes += int64(n)
        s.mu.Unlock()
}

func human(b int64) string {
        const KB = 1024
        const MB = KB * 1024
        const GB = MB * 1024
        const TB = GB * 1024
        switch {
        case b >= TB:
                return fmt.Sprintf("%.2f TB", float64(b)/TB)
        case b >= GB:
                return fmt.Sprintf("%.2f GB", float64(b)/GB)
        case b >= MB:
                return fmt.Sprintf("%.1f MB", float64(b)/MB)
        case b >= KB:
                return fmt.Sprintf("%.1f KB", float64(b)/KB)
        default:
                return fmt.Sprintf("%d B", b)
        }
}

// ---------------------------------------------------------------- server

type Server struct {
        root     string
        outbox   string
        st       *Stats
        sentName string // last outbox file served, for the console log

        upMu     sync.Mutex // guards the three below (verify.go)
        uploads  map[string]*upload
        finished map[string]bool // true = kept, false = replaced by another upload
        id       string          // lets a phone see that WiFi and the code reach the same PC
        sums     map[string]*sumEntry

        lane *internetLane // optional Internet lane (relay.go)
}

func NewServer(root string) *Server {
        sv := &Server{
                root:     root,
                outbox:   filepath.Join(root, ".outbox"),
                st:       NewStats(root),
                uploads:  map[string]*upload{},
                finished: map[string]bool{},
                id:       newCode(),
                sums:     map[string]*sumEntry{},
        }
        sv.lane = newLane(sv)
        return sv
}

// outboxStats returns the number of files waiting for the phone.
func (sv *Server) outboxStats() (int, int64) {
        files, _ := sv.outboxList()
        var total int64
        for _, f := range files {
                total += f.Size
        }
        return len(files), total
}

type OutboxFile struct {
        Name string `json:"name"`
        Size int64  `json:"size"`
}

func (sv *Server) outboxList() ([]OutboxFile, error) {
        var files []OutboxFile
        err := filepath.Walk(sv.outbox, func(path string, info os.FileInfo, err error) error {
                if err != nil || info.IsDir() {
                        return nil
                }
                rel, rerr := filepath.Rel(sv.outbox, path)
                if rerr != nil {
                        return nil
                }
                files = append(files, OutboxFile{Name: filepath.ToSlash(rel), Size: info.Size()})
                return nil
        })
        if files == nil {
                files = []OutboxFile{}
        }
        return files, err
}

func (sv *Server) outboxRemove(names []string) int {
        removed := 0
        for _, n := range names {
                rel, err := sanitizeRel(n)
                if err != nil {
                        continue
                }
                if os.Remove(filepath.Join(sv.outbox, filepath.FromSlash(rel))) == nil {
                        removed++
                }
        }
        return removed
}

func (sv *Server) outboxClear() {
        _ = os.RemoveAll(sv.outbox)
        _ = os.MkdirAll(sv.outbox, 0o755)
}

func (sv *Server) writeJSON(w http.ResponseWriter, obj interface{}) {
        sv.writeJSONCode(w, http.StatusOK, obj)
}

func (sv *Server) writeJSONCode(w http.ResponseWriter, code int, obj interface{}) {
        body, _ := json.Marshal(obj)
        w.Header().Set("Content-Type", "application/json")
        w.Header().Set("Content-Length", fmt.Sprint(len(body)))
        w.WriteHeader(code)
        w.Write(body)
}

// ownHost refuses names a website could point at this PC (DNS rebinding).
// Phones use the IP address; a plain computer name or name.local also works.
func ownHost(host string) bool {
        if h, _, err := net.SplitHostPort(host); err == nil {
                host = h
        }
        host = strings.ToLower(strings.Trim(host, "[]"))
        return net.ParseIP(host) != nil || !strings.Contains(host, ".") || strings.HasSuffix(host, ".local")
}

func (sv *Server) ServeHTTP(w http.ResponseWriter, r *http.Request) {
        if !ownHost(r.Host) {
                http.Error(w, "unknown host name", http.StatusForbidden)
                return
        }
        switch {
        case r.URL.Path == "/" && r.Method == "GET":
                sv.serveGUI(w, r)

        case r.URL.Path == "/favicon.ico":
                serveBytes(w, "image/x-icon", faviconICO)

        case r.URL.Path == "/assets/logo.png":
                serveBytes(w, "image/png", logoPNG)

        case r.URL.Path == "/assets/spiral.webp":
                serveBytes(w, "image/webp", spiralWEBP)

        case r.URL.Path == "/assets/orb.webp":
                serveBytes(w, "image/webp", orbWEBP)

        case r.URL.Path == "/stats" && r.Method == "GET":
                sv.serveStats(w, r)

        case r.URL.Path == "/internet" && (r.Method == "GET" || r.Method == "POST"):

                sv.handleInternet(w, r)


        case r.URL.Path == "/open-folder" && r.Method == "POST":
                sv.openFolder(w, r)

        case r.URL.Path == "/hello" && r.Method == "GET":
                var free uint64 = 0
                if us, err := diskUsage(sv.root); err == nil {
                        free = us.Free
                }
                oc, ob := sv.outboxStats()
                sv.writeJSON(w, map[string]interface{}{
                        "ok": true, "app": "3SVerse WiFi Transfer", "version": version, "id": sv.id,
                        "free": free, "outbox": oc, "outboxBytes": ob,
                        "caps": []string{"chunk", "range", "sha256", "internet"},
                        "band": wifiBand(),
                })

        case r.URL.Path == "/manifest" && r.Method == "GET":
                sv.st.mu.Lock()
                files := make(map[string]int64, len(sv.st.manifest))
                for k, v := range sv.st.manifest {
                        files[k] = v
                }
                sv.st.mu.Unlock()
                sv.writeJSON(w, map[string]interface{}{"ok": true, "files": files})

        case r.URL.Path == "/file" && r.Method == "PUT":
                sv.handleFile(w, r)

        case r.URL.Path == "/plan" && r.Method == "POST":
                var body struct {
                        Files int64 `json:"files"`
                        Bytes int64 `json:"bytes"`
                }
                if err := json.NewDecoder(io.LimitReader(r.Body, 1<<16)).Decode(&body); err == nil {
                        sv.st.mu.Lock()
                        sv.st.planFiles, sv.st.planBytes = body.Files, body.Bytes
                        sv.st.planWireStart, sv.st.planFileStart = sv.st.wireBytes, sv.st.filesDone
                        sv.st.planAt = time.Now()
                        sv.st.mu.Unlock()
                }
                r.Body.Close()
                sv.writeJSON(w, map[string]interface{}{"ok": true})

        case r.URL.Path == "/finish" && r.Method == "POST":
                sv.handleFinish(w, r)

        case r.URL.Path == "/outbox/sum" && r.Method == "GET":
                sv.handleOutboxSum(w, r)

        case r.URL.Path == "/chunk" && r.Method == "PUT":
                sv.handleChunk(w, r)

        case r.URL.Path == "/outbox" && r.Method == "POST":
                sv.handleOutboxPut(w, r)

        case r.URL.Path == "/outbox/list" && r.Method == "GET":
                files, _ := sv.outboxList()
                sv.writeJSON(w, map[string]interface{}{"ok": true, "files": files})

        case r.URL.Path == "/outbox/file" && r.Method == "GET":
                sv.handleOutboxGet(w, r)

        case r.URL.Path == "/outbox/done" && r.Method == "POST":
                var body struct {
                        Names []string `json:"names"`
                }
                if err := json.NewDecoder(io.LimitReader(r.Body, 1<<20)).Decode(&body); err == nil {
                        if n := sv.outboxRemove(body.Names); n > 0 {
                                fmt.Printf("  [phone] received %d file(s) from the PC outbox\n", n)
                        }
                }
                r.Body.Close()
                sv.writeJSON(w, map[string]interface{}{"ok": true})

        case r.URL.Path == "/outbox/clear" && r.Method == "POST":
                sv.outboxClear()
                sv.writeJSON(w, map[string]interface{}{"ok": true})

        case r.URL.Path == "/done" && r.Method == "POST":
                io.Copy(io.Discard, r.Body)
                r.Body.Close()
                sv.st.mu.Lock()
                f, b := sv.st.filesDone, sv.st.bytesDone
                sv.st.mu.Unlock()
                sv.writeJSON(w, map[string]interface{}{"ok": true, "files": f, "bytes": b})

        default:
                sv.writeJSON(w, map[string]interface{}{"ok": false, "error": "unknown route"})
        }
}

// handleOutboxPut queues a file (raw body) for the phone. Called by the
// dashboard with ?name=<relative/name>.
func (sv *Server) handleOutboxPut(w http.ResponseWriter, r *http.Request) {
        rel, err := sanitizeRel(r.URL.Query().Get("name"))
        if err != nil {
                sv.writeJSONCode(w, http.StatusBadRequest, map[string]interface{}{"ok": false, "error": err.Error()})
                return
        }
        dst := filepath.Join(sv.outbox, filepath.FromSlash(rel))
        n, err := streamToFile(r, dst, nil)
        if err != nil {
                os.Remove(dst + ".part")
                sv.writeJSONCode(w, http.StatusInternalServerError, map[string]interface{}{"ok": false, "error": err.Error()})
                return
        }
        oc, _ := sv.outboxStats()
        fmt.Printf("  [outbox] %s  (%s)   waiting for the phone: %d file(s)\n", rel, human(n), oc)
        sv.writeJSON(w, map[string]interface{}{"ok": true, "size": n, "queued": oc})
}

// handleOutboxGet streams one outbox file to the phone and removes it when
// the transfer completes cleanly.
func (sv *Server) handleOutboxGet(w http.ResponseWriter, r *http.Request) {
        rel, err := sanitizeRel(r.URL.Query().Get("name"))
        if err != nil {
                sv.writeJSONCode(w, http.StatusBadRequest, map[string]interface{}{"ok": false, "error": err.Error()})
                return
        }
        path := filepath.Join(sv.outbox, filepath.FromSlash(rel))
        f, err := os.Open(path)
        if err != nil {
                sv.writeJSONCode(w, http.StatusNotFound, map[string]interface{}{"ok": false, "error": "not in the outbox"})
                return
        }
        defer f.Close()
        fi, err := f.Stat()
        if err == nil && r.Header.Get("Range") != "" {
                // parallel ranged pull: the phone acks with /outbox/done once
                // every range is saved, so nothing is removed here.
                w.Header().Set("Content-Type", "application/octet-stream")
                http.ServeContent(w, r, filepath.Base(path), fi.ModTime(), f)
                return
        }
        if err != nil {
                sv.writeJSONCode(w, http.StatusInternalServerError, map[string]interface{}{"ok": false, "error": err.Error()})
                return
        }
        w.Header().Set("Content-Type", "application/octet-stream")
        w.Header().Set("Content-Length", fmt.Sprint(fi.Size()))
        w.Header().Set("Content-Disposition", `attachment; filename="`+filepath.Base(path)+`"`)
        buf := make([]byte, 1<<20)
        _, cpErr := io.CopyBuffer(w, f, buf)
        if cpErr == nil {
                f.Close()
                if os.Remove(path) == nil {
                        sv.sentName = rel
                        fmt.Printf("  [phone] got %s  (%s)\n", rel, human(fi.Size()))
                }
        }
}

func (sv *Server) handleFile(w http.ResponseWriter, r *http.Request) {
        relQ := r.URL.Query().Get("path")
        rel, err := sanitizeRel(relQ)
        if err != nil {
                sv.writeJSONCode(w, http.StatusBadRequest, map[string]interface{}{"ok": false, "error": err.Error()})
                return
        }
        final := filepath.Join(sv.root, filepath.FromSlash(rel))
        tmp := final + ".part"

        verified := r.URL.Query().Get("sha") == "tail"
        store := streamToFile
        if verified {
                store = receiveWithTail
        }
        n, err := store(r, tmp, sv.st.addWireBytes)
        if err == nil {
                err = os.Rename(tmp, final)
        }
        if err != nil {
                os.Remove(tmp)
                sv.writeJSONCode(w, http.StatusInternalServerError, map[string]interface{}{"ok": false, "error": err.Error()})
                return
        }
        sv.fileArrived(rel, n, verified)
        sv.writeJSON(w, map[string]interface{}{"ok": true, "size": n, "verified": verified})
}

// logFile prints big files always and small ones at most ~4x a second:
// thousands of console writes per minute were measurably slowing the
// receive loop on Windows (conhost output is synchronous).
func (sv *Server) logFile(rel string, n, files, bytes int64) {
        sv.st.mu.Lock()
        quiet := n < 8<<20 && time.Since(sv.st.lastLogT) < 250*time.Millisecond
        if !quiet {
                sv.st.lastLogT = time.Now()
        }
        sv.st.mu.Unlock()
        if !quiet {
                fmt.Printf("  [+] %s  (%s)   total: %d files / %s\n", rel, human(n), files, human(bytes))
        }
}

// handleChunk writes one byte range of a large file. Ranges of the same file
// arrive in parallel on separate connections; each opens its own handle and
// writes at its offset into <rel>.part (pre-sized to the total). The upload
// that completes the last missing range renames the file into place.
func (sv *Server) handleChunk(w http.ResponseWriter, r *http.Request) {
        q := r.URL.Query()
        rel, err := sanitizeRel(q.Get("path"))
        var off, total int64
        if err == nil {
                _, err = fmt.Sscan(q.Get("off"), &off)
        }
        if err == nil {
                _, err = fmt.Sscan(q.Get("total"), &total)
        }
        if err == nil && (off < 0 || total <= 0 || off >= total || r.ContentLength <= 0 || off+r.ContentLength > total) {
                err = fmt.Errorf("bad range")
        }
        if err != nil {
                sv.writeJSONCode(w, http.StatusBadRequest, map[string]interface{}{"ok": false, "error": err.Error()})
                return
        }
        if id := q.Get("u"); id != "" { // 1.8.0+: /finish checks and renames
                if err := sv.storeVerifiedChunk(r, rel, id, off, total); err != nil {
                        sv.writeJSONCode(w, http.StatusInternalServerError, map[string]interface{}{"ok": false, "error": err.Error()})
                        return
                }
                sv.writeJSON(w, map[string]interface{}{"ok": true})
                return
        }
        final := filepath.Join(sv.root, filepath.FromSlash(rel))
        tmp := final + ".part"
        n, err := writeRange(r, tmp, off, total, sv.st.addWireBytes)
        if err == nil && n != r.ContentLength {
                err = fmt.Errorf("short range: %d of %d", n, r.ContentLength)
        }
        if err != nil {
                sv.writeJSONCode(w, http.StatusInternalServerError, map[string]interface{}{"ok": false, "error": err.Error()})
                return
        }
        sv.st.mu.Lock()
        got := sv.st.parts[rel]
        if got == nil {
                got = map[int64]int64{}
                sv.st.parts[rel] = got
        }
        got[off] = n
        var have int64
        for _, l := range got {
                have += l
        }
        complete := have >= total
        if complete {
                delete(sv.st.parts, rel)
        }
        sv.st.mu.Unlock()
        if complete {
                if err := os.Rename(tmp, final); err != nil {
                        sv.writeJSONCode(w, http.StatusInternalServerError, map[string]interface{}{"ok": false, "error": err.Error()})
                        return
                }
                sv.fileArrived(rel, total, false)
        }
        sv.writeJSON(w, map[string]interface{}{"ok": true, "complete": complete})
}

func writeRange(r *http.Request, dst string, off, total int64, onChunk func(int)) (int64, error) {
        if err := os.MkdirAll(filepath.Dir(dst), 0o755); err != nil {
                return 0, err
        }
        f, err := os.OpenFile(dst, os.O_RDWR|os.O_CREATE, 0o644)
        if err != nil {
                return 0, err
        }
        defer f.Close()
        if fi, err := f.Stat(); err == nil && fi.Size() != total {
                f.Truncate(total) // pre-size once: no fragmentation, no gaps
        }
        bufp := copyBufPool.Get().(*[]byte)
        defer copyBufPool.Put(bufp)
        progress := io.TeeReader(r.Body, progressWriter(onChunk))
        return io.CopyBuffer(io.NewOffsetWriter(f, off), progress, *bufp)
}

var copyBufPool = sync.Pool{New: func() interface{} {
        b := make([]byte, 2<<20)
        return &b
}}

func streamToFile(r *http.Request, dst string, onChunk func(int)) (int64, error) {
        if err := os.MkdirAll(filepath.Dir(dst), 0o755); err != nil {
                return 0, err
        }
        f, err := os.Create(dst)
        if err != nil {
                return 0, err
        }
        defer f.Close()
        bufp := copyBufPool.Get().(*[]byte)
        defer copyBufPool.Put(bufp)
        progress := io.TeeReader(r.Body, progressWriter(onChunk))
        return io.CopyBuffer(f, progress, *bufp)
}

type progressWriter func(int)

func (w progressWriter) Write(p []byte) (int, error) {
        if w != nil {
                w(len(p))
        }
        return len(p), nil
}

// diskUsage returns free space via platform-specific helpers (disk_unix.go /
// disk_windows.go).
func diskUsage(path string) (usageStatus, error) {
        return freeSpace(path)
}

func broadcastLoop(sv *Server) {
        ip := lanIP()
        host, _ := os.Hostname()
        addr := &net.UDPAddr{IP: net.IPv4bcast, Port: discPort}
        conn, err := net.DialUDP("udp", nil, addr)
        if err != nil {
                fmt.Println("broadcast error:", err)
                return
        }
        defer conn.Close()
        for {
                oc, _ := sv.outboxStats()
                payload := []byte(fmt.Sprintf("%s|%s|%d|%s|%d", discMagic, ip, port, host, oc))
                conn.Write(payload)
                time.Sleep(2 * time.Second)
        }
}

func main() {
        home, _ := os.UserHomeDir()
        saveDir := filepath.Join(home, "Downloads", "3SVerse WiFi Transfer")
        if len(os.Args) > 2 && os.Args[1] == "-dir" {
                saveDir = os.Args[2]
        }
        if err := os.MkdirAll(saveDir, 0o755); err != nil {
                fmt.Println("Cannot create save folder:", err)
                os.Exit(1)
        }

        sv := NewServer(saveDir)
        if err := os.MkdirAll(sv.outbox, 0o755); err != nil {
                fmt.Println("Cannot create outbox folder:", err)
                os.Exit(1)
        }
        // band switch BEFORE reading the IP: a new network can mean a new lease
        if !hasArg("-no-band") {
                preferFiveGHz()
        }
        ip := lanIP()
        dash := fmt.Sprintf("http://127.0.0.1:%d/", port)
        fmt.Println("==================================================")
        fmt.Println("  3SVerse WiFi Transfer  v" + version)
        fmt.Println("==================================================")
        fmt.Println("  Phone sends to  :  " + ip + ":" + fmt.Sprint(port))
        fmt.Println("  Save folder     :  " + saveDir)
        if b := wifiBand(); b != "" {
                fmt.Println("  WiFi band       :  " + b)
        }
        fmt.Println("  (to change save folder:  3SVerse-WiFi-Transfer-PC.exe -dir D:\\MyFolder)")
        fmt.Println("--------------------------------------------------")
        ensureFirewall()
        fmt.Println("--------------------------------------------------")
        fmt.Println("  Waiting for the phone app on the same WiFi...")
        fmt.Println("")

        srv := &http.Server{
                Addr:              fmt.Sprintf("0.0.0.0:%d", port),
                Handler:           sv,
                ReadHeaderTimeout: 15 * time.Second,
        }

        go broadcastLoop(sv)
        // Studio-branded dashboard opens automatically (skip with -no-open;
        // force the old browser-tab behaviour with -browser).
        noOpen, forceBrowser := false, false
        for _, a := range os.Args {
                if a == "-no-open" {
                        noOpen = true
                }
                if a == "-browser" {
                        forceBrowser = true
                }
        }
        if !noOpen {
                go func() {
                        time.Sleep(700 * time.Millisecond)
                        if forceBrowser {
                                openBrowser(dash)
                                return
                        }
                        if !openAppWindow(dash) {
                                fmt.Println("\nNative window unavailable - opening the")
                                fmt.Println("  dashboard in your browser instead.")
                                fmt.Println("  (Tip: run with -browser to skip the native window.)")
                                openBrowser(dash) // Edge/Chrome app-mode window, then default browser
                                return
                        }
                        // openAppWindow only returns once the user closed the window.
                        fmt.Println("\nApp window closed - shutting down...")
                        srv.Close()
                        os.Exit(0)
                }()
        }
        go func() {
                t := time.NewTicker(1 * time.Second)
                for range t.C {
                        sv.st.tick()
                }
        }()

        sig := make(chan os.Signal, 1)
        signal.Notify(sig, os.Interrupt, syscall.SIGTERM)
        go func() {
                <-sig
                fmt.Println("\nShutting down...")
                srv.Close()
                os.Exit(0)
        }()

        ln, lerr := net.Listen("tcp", srv.Addr)
        if lerr != nil {
                fmt.Println("Server error:", lerr)
                os.Exit(1)
        }
        if err := srv.Serve(bigBufListener{ln.(*net.TCPListener)}); err != nil && err != http.ErrServerClosed {
                fmt.Println("Server error:", err)
                os.Exit(1)
        }
}

// bigBufListener gives every accepted connection 4 MB socket buffers so a
// WiFi link with bursty latency keeps the TCP window full (Windows default
// receive buffers cap a single stream well below 5 GHz WiFi speed).
type bigBufListener struct{ *net.TCPListener }

func (l bigBufListener) Accept() (net.Conn, error) {
        c, err := l.AcceptTCP()
        if err != nil {
                return nil, err
        }
        c.SetReadBuffer(4 << 20)
        c.SetWriteBuffer(4 << 20)
        c.SetKeepAlive(true)
        return c, nil
}

func hasArg(a string) bool {
        for _, x := range os.Args[1:] {
                if x == a {
                        return true
                }
        }
        return false
}
