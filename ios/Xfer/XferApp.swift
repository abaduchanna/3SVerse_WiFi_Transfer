// 3SVerse WiFi Transfer for iPhone / iPad.
// Talks to the same PC app (pc/) as the Android build over plain HTTP on the
// local WiFi: PUT /file to send, /outbox/list + /outbox/file to receive.
import SwiftUI
import PhotosUI
import UniformTypeIdentifiers
import CryptoKit

@main
struct XferApp: App {
    var body: some Scene {
        WindowGroup { ContentView() }
    }
}

// 3SVerse teal (light) / cyan (dark), the same tokens as the Android app.
let brand = Color(UIColor { t in
    t.userInterfaceStyle == .dark
        ? UIColor(red: 110 / 255, green: 231 / 255, blue: 239 / 255, alpha: 1)
        : UIColor(red: 14 / 255, green: 124 / 255, blue: 140 / 255, alpha: 1)
})

// MARK: - Networking model

struct OutFile: Decodable { let name: String; let size: Int64 }
struct OutList: Decodable { let files: [OutFile]? }

final class UploadMeter: NSObject, URLSessionTaskDelegate {
    let onSent: (Int64) -> Void
    init(_ f: @escaping (Int64) -> Void) { onSent = f }
    func urlSession(_ session: URLSession, task: URLSessionTask, didSendBodyData bytesSent: Int64,
                    totalBytesSent: Int64, totalBytesExpectedToSend: Int64) {
        onSent(bytesSent)
    }
}

@MainActor
final class Model: ObservableObject {
    @Published var host: String = UserDefaults.standard.string(forKey: "pcHost") ?? "" {
        didSet { UserDefaults.standard.set(host, forKey: "pcHost") }
    }
    @Published var status = "Not connected"
    @Published var connected = false
    @Published var outbox = 0
    @Published var busy = false
    @Published var fraction: Double = 0
    @Published var detail = ""

    private var total: Int64 = 0
    private var done: Int64 = 0
    private var started = Date()
    private var label = ""

    nonisolated static let session: URLSession = {
        let c = URLSessionConfiguration.default
        c.timeoutIntervalForRequest = 60
        c.httpMaximumConnectionsPerHost = 8
        return URLSession(configuration: c)
    }()

    /// PC 1.8.0+ checks each file against its SHA-256.
    private var pcSha = false
    var base: String { "http://\(host.trimmingCharacters(in: .whitespaces)):8765" }

    // MARK: connect / discover

    func connect() async {
        let h = host.trimmingCharacters(in: .whitespaces)
        guard !h.isEmpty, let u = URL(string: base + "/hello") else {
            connected = false; status = "Enter the PC's IP or tap Find PC"; return
        }
        var r = URLRequest(url: u)
        r.timeoutInterval = 4
        guard let (d, _) = try? await Model.session.data(for: r),
              let j = try? JSONSerialization.jsonObject(with: d) as? [String: Any],
              j["ok"] as? Bool == true else {
            connected = false; status = "PC not reachable at \(h)"; return
        }
        connected = true
        pcSha = (j["caps"] as? [String])?.contains("sha256") == true
        outbox = j["outbox"] as? Int ?? 0
        let band = j["band"] as? String ?? ""
        status = "Connected · PC v\(j["version"] as? String ?? "?")" + (band.isEmpty ? "" : " · PC on \(band)")
    }

    nonisolated static func probe(_ ip: String) async -> Bool {
        guard let u = URL(string: "http://\(ip):8765/hello") else { return false }
        var r = URLRequest(url: u)
        r.timeoutInterval = 1.5
        guard let (d, _) = try? await session.data(for: r) else { return false }
        return String(decoding: d, as: UTF8.self).contains("\"ok\":true")
    }

    func findPC() async {
        guard let me = localIPv4() else { status = "Join a WiFi network first"; return }
        let prefix = me.split(separator: ".").prefix(3).joined(separator: ".")
        status = "Searching \(prefix).x …"
        busy = true
        let found: String? = await withTaskGroup(of: String?.self) { g in
            for i in 1...254 {
                let ip = "\(prefix).\(i)"
                if ip == me { continue }
                g.addTask { await Model.probe(ip) ? ip : nil }
            }
            for await r in g {
                if let r = r { g.cancelAll(); return r }
            }
            return nil
        }
        busy = false
        if let found = found {
            host = found
            await connect()
        } else {
            status = "No PC found. Start the PC app on the same WiFi."
        }
    }

    // MARK: progress

    private func begin(_ bytes: Int64, _ what: String) {
        total = max(bytes, 1); done = 0; started = Date(); label = what
        fraction = 0; busy = true; detail = "\(what)…"
    }

    func add(_ n: Int64) {
        done += n
        fraction = min(1, Double(done) / Double(total))
        let secs = max(Date().timeIntervalSince(started), 0.1)
        let speed = Double(done) / secs
        let left = speed > 0 ? Double(max(total - done, 0)) / speed : 0
        detail = "\(label) · \(fmt(done)) / \(fmt(total)) · \(fmt(Int64(speed)))/s · ETA \(eta(left))"
    }

    private func finish(_ msg: String) {
        busy = false; fraction = 1; detail = msg
    }

    nonisolated static func sha256(_ file: URL) -> SHA256.Digest? {
        guard let h = try? FileHandle(forReadingFrom: file) else { return nil }
        defer { try? h.close() }
        var sum = SHA256()
        while true {
            let more: Bool? = autoreleasepool {
                do {
                    guard let d = try h.read(upToCount: 1 << 20), !d.isEmpty else { return false }
                    sum.update(data: d)
                    return true
                } catch { return nil }
            }
            guard let more else { return nil }
            if !more { return sum.finalize() }
        }
    }

    /// `file` is our own temporary copy, so the hash can be added to its end.
    nonisolated static func appendSHA(_ file: URL) -> Bool {
        guard let sum = sha256(file), let h = try? FileHandle(forWritingTo: file) else { return false }
        defer { try? h.close() }
        do {
            try h.seekToEnd()
            try h.write(contentsOf: Data(sum))
            return true
        } catch { return false }
    }

    // MARK: send (phone → PC)

    nonisolated static func put(base: String, file: URL, sha: Bool, meter: @escaping (Int64) -> Void) async -> Bool {
        let rel = "iPhone/" + file.lastPathComponent
        guard let q = rel.addingPercentEncoding(withAllowedCharacters: .alphanumerics),
              let u = URL(string: "\(base)/file?path=\(q)" + (sha ? "&sha=tail" : "")) else { return false }
        if sha && !appendSHA(file) { return false }
        var r = URLRequest(url: u)
        r.httpMethod = "PUT"
        r.setValue("application/octet-stream", forHTTPHeaderField: "Content-Type")
        for attempt in 1...3 {
            if let (_, resp) = try? await session.upload(for: r, fromFile: file, delegate: UploadMeter(meter)),
               (resp as? HTTPURLResponse)?.statusCode == 200 {
                return true
            }
            try? await Task.sleep(nanoseconds: UInt64(attempt) * 800_000_000)
        }
        return false
    }

    func send(_ files: [URL]) async {
        guard !files.isEmpty else { return }
        if !connected { await connect() }
        guard connected else { return }
        let sizes = files.map { Int64((try? $0.resourceValues(forKeys: [.fileSizeKey]))?.fileSize ?? 0) }
        let totalBytes = sizes.reduce(0, +)
        begin(totalBytes, "Sending \(files.count) file(s)")
        await postJSON("/plan", ["files": files.count, "bytes": totalBytes])

        let b = base, sha = pcSha
        let meter: (Int64) -> Void = { [weak self] n in Task { @MainActor in self?.add(n) } }
        var ok = 0, failed = 0, next = 0
        await withTaskGroup(of: Bool.self) { g in
            while next < min(4, files.count) {
                let f = files[next]; next += 1
                g.addTask { await Model.put(base: b, file: f, sha: sha, meter: meter) }
            }
            while let r = await g.next() {
                if r { ok += 1 } else { failed += 1 }
                if next < files.count {
                    let f = files[next]; next += 1
                    g.addTask { await Model.put(base: b, file: f, sha: sha, meter: meter) }
                }
            }
        }
        await postJSON("/done", [:])
        for f in files { try? FileManager.default.removeItem(at: f.deletingLastPathComponent()) }
        finish("Sent \(ok) file(s)" + (failed > 0 ? ", \(failed) failed" : "") + " → PC Downloads/3SVerse WiFi Transfer/iPhone")
    }

    /// Files from the Files app: copy out of the security scope first.
    func sendImported(_ urls: [URL]) async {
        var local: [URL] = []
        for u in urls {
            let scoped = u.startAccessingSecurityScopedResource()
            defer { if scoped { u.stopAccessingSecurityScopedResource() } }
            if let dst = try? copyToTemp(u) { local.append(dst) }
        }
        await send(local)
    }

    // MARK: receive (PC → phone)

    /// The PC hashes a queued file in the background, so ask until it is ready.
    nonisolated static func pcSum(base: String, q: String) async -> String? {
        guard let u = URL(string: "\(base)/outbox/sum?name=\(q)") else { return nil }
        var noAnswer = 0
        while noAnswer < 5 {
            if let (d, _) = try? await session.data(from: u),
               let j = try? JSONSerialization.jsonObject(with: d) as? [String: Any],
               j["ok"] as? Bool == true {
                if let sum = j["sha256"] as? String { return sum }
            } else {
                noAnswer += 1
            }
            try? await Task.sleep(nanoseconds: 400_000_000)
        }
        return nil
    }

    nonisolated static func get(base: String, name: String, sha: Bool, into docs: URL) async -> Bool {
        guard let q = name.addingPercentEncoding(withAllowedCharacters: .alphanumerics),
              let u = URL(string: "\(base)/outbox/file?name=\(q)") else { return false }
        var r = URLRequest(url: u)
        // With a Range the PC keeps the file until /outbox/done.
        if sha { r.setValue("bytes=0-", forHTTPHeaderField: "Range") }
        guard let (tmp, resp) = try? await session.download(for: r),
              let code = (resp as? HTTPURLResponse)?.statusCode, code == 200 || code == 206 else { return false }
        if sha {
            guard let mine = sha256(tmp), let theirs = await pcSum(base: base, q: q),
                  mine.map({ String(format: "%02x", $0) }).joined() == theirs else {
                try? FileManager.default.removeItem(at: tmp)
                return false
            }
        }
        let fm = FileManager.default
        let dest = docs.appendingPathComponent(name)
        try? fm.createDirectory(at: dest.deletingLastPathComponent(), withIntermediateDirectories: true)
        try? fm.removeItem(at: dest)
        return (try? fm.moveItem(at: tmp, to: dest)) != nil
    }

    func receive() async {
        if !connected { await connect() }
        guard connected else { return }
        guard let u = URL(string: base + "/outbox/list"),
              let (d, _) = try? await Model.session.data(from: u),
              let files = (try? JSONDecoder().decode(OutList.self, from: d))?.files,
              !files.isEmpty else {
            status = "Nothing queued on the PC. Add files in the PC dashboard first."
            return
        }
        begin(files.reduce(0) { $0 + $1.size }, "Receiving \(files.count) file(s)")
        let docs = FileManager.default.urls(for: .documentDirectory, in: .userDomainMask)[0]
        let b = base, sha = pcSha
        var got: [String] = [], next = 0
        await withTaskGroup(of: (OutFile, Bool).self) { g in
            while next < min(3, files.count) {
                let f = files[next]; next += 1
                g.addTask { (f, await Model.get(base: b, name: f.name, sha: sha, into: docs)) }
            }
            while let r = await g.next() {
                let (f, ok) = r
                if ok { got.append(f.name); add(f.size) }
                if next < files.count {
                    let f2 = files[next]; next += 1
                    g.addTask { (f2, await Model.get(base: b, name: f2.name, sha: sha, into: docs)) }
                }
            }
        }
        if !got.isEmpty { await postJSON("/outbox/done", ["names": got]) }
        outbox = max(0, outbox - got.count)
        finish("Received \(got.count) of \(files.count) → Files app › On My iPhone › Xfer")
    }

    // MARK: helpers

    private func postJSON(_ path: String, _ body: [String: Any]) async {
        guard let u = URL(string: base + path),
              let data = try? JSONSerialization.data(withJSONObject: body) else { return }
        var r = URLRequest(url: u)
        r.httpMethod = "POST"
        r.setValue("application/json", forHTTPHeaderField: "Content-Type")
        r.httpBody = data
        _ = try? await Model.session.data(for: r)
    }
}

func copyToTemp(_ src: URL) throws -> URL {
    let dir = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
    try FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
    let dst = dir.appendingPathComponent(src.lastPathComponent)
    try FileManager.default.copyItem(at: src, to: dst)
    return dst
}

func fmt(_ b: Int64) -> String {
    ByteCountFormatter.string(fromByteCount: b, countStyle: .file)
}

func eta(_ s: Double) -> String {
    let t = Int(s)
    if t >= 3600 { return "\(t / 3600)h \(t % 3600 / 60)m" }
    if t >= 60 { return "\(t / 60)m \(t % 60)s" }
    return "\(t)s"
}

func localIPv4() -> String? {
    var addrs: UnsafeMutablePointer<ifaddrs>?
    guard getifaddrs(&addrs) == 0, let first = addrs else { return nil }
    defer { freeifaddrs(addrs) }
    for p in sequence(first: first, next: { $0.pointee.ifa_next }) {
        let i = p.pointee
        guard let sa = i.ifa_addr, sa.pointee.sa_family == UInt8(AF_INET),
              String(cString: i.ifa_name) == "en0" else { continue }
        var buf = [CChar](repeating: 0, count: Int(NI_MAXHOST))
        if getnameinfo(sa, socklen_t(sa.pointee.sa_len), &buf, socklen_t(buf.count), nil, 0, NI_NUMERICHOST) == 0 {
            return String(cString: buf)
        }
    }
    return nil
}

// Photos/videos arrive as files copied into our temp folder.
struct PickedFile: Transferable {
    let url: URL
    static var transferRepresentation: some TransferRepresentation {
        FileRepresentation(importedContentType: .item) { rec in
            PickedFile(url: try copyToTemp(rec.file))
        }
    }
}

// MARK: - UI (iOS grouped inset list, system typography)

struct ContentView: View {
    @StateObject private var m = Model()
    @State private var photoItems: [PhotosPickerItem] = []
    @State private var importing = false

    var body: some View {
        NavigationStack {
            List {
                Section {
                    HStack {
                        TextField("PC IP, e.g. 192.168.1.5", text: $m.host)
                            .keyboardType(.decimalPad)
                            .textInputAutocapitalization(.never)
                            .autocorrectionDisabled()
                        Button("Connect") { Task { await m.connect() } }
                            .buttonStyle(.borderless)
                    }
                    Button {
                        Task { await m.findPC() }
                    } label: {
                        Label("Find PC on this WiFi", systemImage: "magnifyingglass")
                    }
                } header: {
                    Text("PC")
                } footer: {
                    HStack(spacing: 6) {
                        Circle().fill(m.connected ? Color.green : Color.secondary).frame(width: 7, height: 7)
                        Text(m.status)
                    }
                }

                Section {
                    PhotosPicker(selection: $photoItems, matching: .any(of: [.images, .videos])) {
                        Label("Photos & Videos", systemImage: "photo.on.rectangle")
                    }
                    Button {
                        importing = true
                    } label: {
                        Label("Files", systemImage: "folder")
                    }
                } header: {
                    Text("Send to PC")
                } footer: {
                    Text("Files land in Downloads/3SVerse WiFi Transfer/iPhone on the PC. Use 5 GHz WiFi for full speed.")
                }

                Section {
                    Button {
                        Task { await m.receive() }
                    } label: {
                        Label(m.outbox > 0 ? "Receive from PC (\(m.outbox))" : "Receive from PC",
                              systemImage: "square.and.arrow.down")
                    }
                } header: {
                    Text("PC → iPhone")
                } footer: {
                    Text("Received files appear in the Files app › On My iPhone › Xfer.")
                }
                .disabled(m.busy)

                if m.busy || m.fraction > 0 {
                    Section("Progress") {
                        ProgressView(value: m.fraction)
                            .tint(brand)
                            .animation(.easeOut(duration: 0.3), value: m.fraction)
                        Text(m.detail)
                            .font(.footnote)
                            .foregroundStyle(.secondary)
                            .monospacedDigit()
                    }
                }
            }
            .listStyle(.insetGrouped)
            .navigationTitle("WiFi Transfer")
            .refreshable { await m.connect() }
        }
        .tint(brand)
        .onChange(of: photoItems) { items in
            guard !items.isEmpty else { return }
            Task {
                var urls: [URL] = []
                for it in items {
                    if let f = try? await it.loadTransferable(type: PickedFile.self) { urls.append(f.url) }
                }
                photoItems = []
                await m.send(urls)
            }
        }
        .fileImporter(isPresented: $importing, allowedContentTypes: [.item], allowsMultipleSelection: true) { result in
            if case .success(let urls) = result { Task { await m.sendImported(urls) } }
        }
        .task {
            if m.host.isEmpty { await m.findPC() } else { await m.connect() }
        }
    }
}
