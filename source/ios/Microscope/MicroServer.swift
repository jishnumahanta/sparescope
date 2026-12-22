import Foundation
import Network
import CryptoKit

/// Same wire protocol as the Android app (see android/.../server/MicroscopeServer.kt), so
/// one browser viewer works with both phones.
///
///   GET /             viewer page
///   GET /stream.mjpg  MJPEG stream (VLC, OBS, any <img>)
///   GET /snapshot.jpg newest frame
///   GET /api/state    state as JSON
///   GET /photos/NAME  full-resolution photo saved by "capture"
///   GET /ws           WebSocket: binary = 16-byte header + JPEG, text = JSON
///
/// Binary frame header (big-endian): Int32 seq, Int64 capture time (ms since 1970), UInt16 w, UInt16 h.
protocol MicroscopeBackend: AnyObject {
    func state() -> [String: Any]
    func set(_ key: String, _ value: Any?) throws
    func command(_ msg: [String: Any], reply: @escaping ([String: Any]) -> Void) throws
    func viewerHTML() -> Data
    func photo(named: String) -> Data?
}

struct Frame {
    let seq: Int64
    let jpeg: Data
    let width: Int
    let height: Int
    let timeMs: Int64
}

final class MicroServer {
    private let queue = DispatchQueue(label: "mscope.server")
    private var listener: NWListener?
    private var clients: [ObjectIdentifier: Client] = [:]
    private(set) var latest: Frame?
    private var nextSeq: Int64 = 1
    weak var backend: MicroscopeBackend?
    private(set) var port: UInt16 = 0
    var onPortReady: ((UInt16) -> Void)?
    /// Called about once a second (server queue) with the slowest viewer's frame-to-ack time in ms.
    var onLinkReport: ((Double) -> Void)?
    private var lastLinkReport = Date()

    /// Clients that want live frames. Read from the camera queue to skip encoding when nobody watches.
    private let viewerLock = NSLock()
    private var _viewers = 0
    var viewers: Int { viewerLock.lock(); defer { viewerLock.unlock() }; return _viewers }
    fileprivate func addViewer(_ d: Int) { viewerLock.lock(); _viewers += d; viewerLock.unlock() }

    // Optional H.264 stream. A viewer asks for it with {"t":"codec","c":"h264"}; the rest keep getting JPEG.
    private var _videoViewers = 0, _videoReady = false, _needKey = false
    var videoViewers: Int { viewerLock.lock(); defer { viewerLock.unlock() }; return _videoViewers }
    /// False while every video viewer is still busy with earlier frames. The camera then skips
    /// the frame before encoding it, because an encoded frame can't be dropped later.
    var videoReady: Bool { viewerLock.lock(); defer { viewerLock.unlock() }; return _videoReady }
    func takeKeyRequest() -> Bool { viewerLock.lock(); defer { viewerLock.unlock() }; let k = _needKey; _needKey = false; return k }
    fileprivate func requestKey() { viewerLock.lock(); _needKey = true; viewerLock.unlock() }
    var onVideoViewersChanged: (() -> Void)?
    fileprivate func refreshVideo() {
        let v = clients.values.filter { $0.wantsVideo && !$0.isClosed }
        let ready = v.contains { $0.videoHasRoom }
        viewerLock.lock(); let changed = _videoViewers != v.count; _videoViewers = v.count; _videoReady = ready; viewerLock.unlock()
        if changed { onVideoViewersChanged?() }
    }
    func publishVideo(_ data: Data, key: Bool, width: Int, height: Int, timeMs: Int64) {
        queue.async {
            let f = Frame(seq: self.nextSeq, jpeg: data, width: width, height: height, timeMs: timeMs)
            self.nextSeq += 1
            for c in self.clients.values where c.wantsVideo { c.sendVideo(f, key: key) }
            self.refreshVideo(); self.reportLink()
        }
    }
    private func reportLink() {
        guard Date().timeIntervalSince(lastLinkReport) >= 1 else { return }
        lastLinkReport = Date()
        if let worst = clients.values.compactMap({ $0.linkMs }).max() { onLinkReport?(worst) }
    }

    func start(port wanted: UInt16 = 8080) {
        queue.async { self.wantedPort = wanted; self.listen(on: wanted) }
    }

    private var wantedPort: UInt16 = 8080
    private var failures = 0

    /// Keep the address stable: iOS closes the listener whenever it suspends the app, and the port can
    /// look busy for a moment after a restart. Retry the same port for about 20 s before using another.
    private func retryListen() {
        listener?.stateUpdateHandler = nil; listener?.cancel(); listener = nil
        port = 0; failures += 1
        let n = failures
        queue.asyncAfter(deadline: .now() + 0.5) {
            guard self.listener == nil, self.failures == n else { return }
            self.listen(on: n <= 40 ? self.wantedPort : n % 2 == 0 ? self.wantedPort : self.wantedPort + UInt16(1 + (n / 2) % 5))
        }
    }

    /// Call when the app comes back to the front: listens again if iOS closed the port meanwhile.
    func resume() {
        queue.async {
            if let l = self.listener, case .ready = l.state { return }
            self.failures = 0; self.retryListen()
        }
    }

    private func listen(on p: UInt16) {
        do {
            // TCP_NODELAY: don't let small acks/state messages wait for Nagle's timer.
            let tcp = NWProtocolTCP.Options()
            tcp.noDelay = true
            let params = NWParameters(tls: nil, tcp: tcp)
            params.allowLocalEndpointReuse = true
            let l = try NWListener(using: params, on: NWEndpoint.Port(rawValue: p) ?? .any)
            // Advertising on Bonjour also makes iOS ask for Local Network permission,
            // which incoming connections from the LAN need.
            l.service = NWListener.Service(name: "Microscope", type: "_http._tcp")
            l.stateUpdateHandler = { [weak self] st in
                guard let self else { return }
                switch st {
                case .ready:
                    self.failures = 0
                    self.port = l.port?.rawValue ?? p
                    let port = self.port
                    DispatchQueue.main.async { self.onPortReady?(port) }
                case .failed, .waiting:
                    if self.listener === l { self.retryListen() }
                default: break
                }
            }
            l.newConnectionHandler = { [weak self] conn in self?.accept(conn) }
            listener = l
            l.start(queue: queue)
        } catch {
            retryListen()
        }
    }

    func stop() {
        queue.async {
            self.listener?.cancel(); self.listener = nil
            for c in self.clients.values { c.close() }
            self.clients.removeAll()
        }
    }

    /// Called from the camera queue with a freshly encoded frame.
    func publish(jpeg: Data, width: Int, height: Int, timeMs: Int64) {
        queue.async {
            self.latest = Frame(seq: self.nextSeq, jpeg: jpeg, width: width, height: height, timeMs: timeMs)
            self.nextSeq += 1
            for c in self.clients.values { c.pump() }
            self.refreshVideo(); self.reportLink()
        }
    }

    func broadcastState() {
        queue.async {
            guard let b = self.backend, self.clients.values.contains(where: { $0.mode == .websocket }) else { return }
            let text = Self.json(b.state())
            for c in self.clients.values where c.mode == .websocket { c.sendText(text) }
        }
    }

    fileprivate func remove(_ c: Client) {
        queue.async { self.clients.removeValue(forKey: ObjectIdentifier(c)); self.refreshVideo() }
    }

    private func accept(_ conn: NWConnection) {
        let c = Client(conn: conn, server: self)
        clients[ObjectIdentifier(c)] = c
        conn.stateUpdateHandler = { [weak c] st in
            switch st {
            case .failed, .cancelled: c?.close()
            default: break
            }
        }
        conn.start(queue: queue)
        c.receiveRequest()
    }

    static func json(_ obj: Any) -> String {
        guard JSONSerialization.isValidJSONObject(obj),
              let d = try? JSONSerialization.data(withJSONObject: obj, options: []) else { return "{}" }
        return String(decoding: d, as: UTF8.self)
    }

    // MARK: - Client

    fileprivate final class Client {
        enum Mode { case http, websocket, mjpeg }
        let conn: NWConnection
        unowned let server: MicroServer
        var mode: Mode = .http
        private var buffer = Data()
        private var closed = false
        var isClosed: Bool { closed }
        private(set) var wantsVideo = false
        private var videoSynced = false          // false until a keyframe goes out
        /// Frames allowed on the way. Small for live viewing (less delay), large for recorders (no gaps).
        private var room = 4
        var videoHasRoom: Bool { inflight < room || Date().timeIntervalSince(lastSendTime) > 5 }

        func sendVideo(_ f: Frame, key: Bool) {
            guard !closed else { return }
            if inflight >= room + 2 {
                if Date().timeIntervalSince(lastSendTime) > 5 { sentAt.removeAll() }
                videoSynced = false; return      // missed a frame: needs a keyframe to continue
            }
            if !videoSynced && !key { server.requestKey(); return }
            videoSynced = true
            lastSendTime = Date(); sentAt.append(Date())
            conn.send(content: Client.wsFrame(opcode: 0x2, payload: Client.header(f) + f.jpeg), completion: .contentProcessed { [weak self] e in
                if e != nil { self?.close() }
            })
        }

        static func header(_ f: Frame) -> Data {
            var hdr = Data(capacity: 16)
            var seq = Int32(truncatingIfNeeded: f.seq).bigEndian, t = f.timeMs.bigEndian
            var w = UInt16(clamping: f.width).bigEndian, h = UInt16(clamping: f.height).bigEndian
            withUnsafeBytes(of: &seq) { hdr.append(contentsOf: $0) }
            withUnsafeBytes(of: &t) { hdr.append(contentsOf: $0) }
            withUnsafeBytes(of: &w) { hdr.append(contentsOf: $0) }
            withUnsafeBytes(of: &h) { hdr.append(contentsOf: $0) }
            return hdr
        }
        private var sending = false
        private var inflight: Int { sentAt.count }
        private var sentAt: [Date] = []          // send time of each unacknowledged frame, oldest first
        private var ackMs = 0.0                  // smoothed frame-to-ack time
        /// How long frames take to arrive and be shown. Counts a frame that is still stuck.
        var linkMs: Double? {
            guard mode == .websocket, ackMs > 0 || !sentAt.isEmpty else { return nil }
            return max(ackMs, (sentAt.first.map { Date().timeIntervalSince($0) } ?? 0) * 1000)
        }
        private var lastSeq: Int64 = 0
        private var lastSendTime = Date()
        private var fragments = Data()
        private var fragmentOpcode: UInt8 = 0

        init(conn: NWConnection, server: MicroServer) { self.conn = conn; self.server = server }

        func close() {
            if closed { return }
            closed = true
            if mode != .http { server.addViewer(-1) }
            conn.cancel()
            server.remove(self)
        }

        // MARK: HTTP
        func receiveRequest() {
            conn.receive(minimumIncompleteLength: 1, maximumLength: 16384) { [weak self] data, _, done, err in
                guard let self, !self.closed else { return }
                if let data { self.buffer.append(data) }
                if let r = self.buffer.range(of: Data("\r\n\r\n".utf8)) {
                    let head = String(decoding: self.buffer[..<r.lowerBound], as: UTF8.self)
                    self.buffer.removeSubrange(..<r.upperBound)
                    self.handle(head)
                } else if err != nil || done || self.buffer.count > 16384 {
                    self.close()
                } else {
                    self.receiveRequest()
                }
            }
        }

        private func handle(_ head: String) {
            let lines = head.components(separatedBy: "\r\n")
            let parts = lines.first?.split(separator: " ").map(String.init) ?? []
            guard parts.count >= 2 else { close(); return }
            var headers: [String: String] = [:]
            for l in lines.dropFirst() {
                if let i = l.firstIndex(of: ":") {
                    headers[l[..<i].trimmingCharacters(in: .whitespaces).lowercased()] = l[l.index(after: i)...].trimmingCharacters(in: .whitespaces)
                }
            }
            let method = parts[0].uppercased()
            let path = String(parts[1].split(separator: "?", maxSplits: 1).first ?? "/")
            if method == "OPTIONS" { respond(204, "text/plain", Data()); return }

            switch path {
            case "/ws" where headers["upgrade"]?.lowercased() == "websocket":
                upgrade(key: headers["sec-websocket-key"] ?? "")
            case "/", "/index.html":
                respond(200, "text/html; charset=utf-8", server.backend?.viewerHTML() ?? Data("viewer missing".utf8))
            case "/stream.mjpg":
                startMjpeg()
            case "/snapshot.jpg":
                if let f = server.latest { respond(200, "image/jpeg", f.jpeg) } else { respond(503, "text/plain", Data("no frame yet".utf8)) }
            case "/api/state":
                respond(200, "application/json", Data(MicroServer.json(server.backend?.state() ?? [:]).utf8))
            default:
                if path.hasPrefix("/photos/") {
                    let name = String(path.dropFirst("/photos/".count))
                    let ok = name.range(of: "^[A-Za-z0-9_.-]+$", options: .regularExpression) != nil
                    if ok, let d = server.backend?.photo(named: name) {
                        respond(200, "image/jpeg", d, extra: ["Content-Disposition": "attachment; filename=\"\(name)\""])
                    } else { respond(404, "text/plain", Data("not found".utf8)) }
                } else {
                    respond(404, "text/plain", Data("not found".utf8))
                }
            }
        }

        private func respond(_ code: Int, _ type: String, _ body: Data, extra: [String: String] = [:]) {
            let reason = [200: "OK", 204: "No Content", 404: "Not Found", 503: "Service Unavailable"][code] ?? "Status"
            var h = "HTTP/1.1 \(code) \(reason)\r\nContent-Type: \(type)\r\nContent-Length: \(body.count)\r\n" +
                "Cache-Control: no-store\r\nAccess-Control-Allow-Origin: *\r\nAccess-Control-Allow-Headers: *\r\n" +
                "Access-Control-Allow-Private-Network: true\r\nConnection: close\r\n"
            for (k, v) in extra { h += "\(k): \(v)\r\n" }
            h += "\r\n"
            var out = Data(h.utf8); out.append(body)
            conn.send(content: out, completion: .contentProcessed { [weak self] _ in self?.close() })
        }

        // MARK: MJPEG
        private func startMjpeg() {
            mode = .mjpeg
            server.addViewer(1)
            let h = "HTTP/1.1 200 OK\r\nContent-Type: multipart/x-mixed-replace; boundary=mscopeframe\r\n" +
                "Cache-Control: no-store\r\nAccess-Control-Allow-Origin: *\r\nConnection: close\r\n\r\n"
            sending = true
            conn.send(content: Data(h.utf8), completion: .contentProcessed { [weak self] e in
                guard let self else { return }
                self.sending = false
                if e != nil { self.close() } else { self.pump() }
            })
            watchForClose()
        }

        /// Reads (and ignores) anything the peer sends, just to notice when it goes away.
        private func watchForClose() {
            conn.receive(minimumIncompleteLength: 1, maximumLength: 4096) { [weak self] _, _, done, err in
                guard let self, !self.closed else { return }
                if done || err != nil { self.close() } else { self.watchForClose() }
            }
        }

        // MARK: frames
        /// Sends the newest frame if this client is ready for one. Runs on the server queue.
        func pump() {
            guard !closed, !sending, !wantsVideo, mode != .http, let f = server.latest, f.seq > lastSeq else { return }
            if mode == .websocket {
                // At most 2 unacknowledged frames (1 on a slow link), so the picture never lags
                // behind. TCP doesn't lose acks, so only give up on one after a long silence:
                // sending more into a stalled link just makes the delay worse.
                let limit = ackMs > 150 ? 1 : 2
                if inflight >= limit {
                    if Date().timeIntervalSince(lastSendTime) < 5 { return }
                    sentAt.removeAll()
                }
            }
            lastSeq = f.seq
            lastSendTime = Date()
            var payload: Data
            if mode == .websocket {
                var hdr = Data(capacity: 16)
                var seq = Int32(truncatingIfNeeded: f.seq).bigEndian
                var t = f.timeMs.bigEndian
                var w = UInt16(clamping: f.width).bigEndian
                var hh = UInt16(clamping: f.height).bigEndian
                withUnsafeBytes(of: &seq) { hdr.append(contentsOf: $0) }
                withUnsafeBytes(of: &t) { hdr.append(contentsOf: $0) }
                withUnsafeBytes(of: &w) { hdr.append(contentsOf: $0) }
                withUnsafeBytes(of: &hh) { hdr.append(contentsOf: $0) }
                hdr.append(f.jpeg)
                payload = Client.wsFrame(opcode: 0x2, payload: hdr)
                sentAt.append(Date())
            } else {
                payload = Data("--mscopeframe\r\nContent-Type: image/jpeg\r\nContent-Length: \(f.jpeg.count)\r\n\r\n".utf8)
                payload.append(f.jpeg)
                payload.append(Data("\r\n".utf8))
            }
            sending = true
            conn.send(content: payload, completion: .contentProcessed { [weak self] e in
                guard let self else { return }
                self.sending = false
                if e != nil { self.close() } else { self.pump() }
            })
        }

        // MARK: WebSocket
        private func upgrade(key: String) {
            let digest = Insecure.SHA1.hash(data: Data((key + "258EAFA5-E914-47DA-95CA-C5AB0DC85B11").utf8))
            let accept = Data(digest).base64EncodedString()
            let h = "HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\nConnection: Upgrade\r\nSec-WebSocket-Accept: \(accept)\r\n\r\n"
            mode = .websocket
            server.addViewer(1)
            conn.send(content: Data(h.utf8), completion: .contentProcessed { _ in })
            if let b = server.backend { sendText(MicroServer.json(b.state())) }
            parseFrames()
            receiveWs()
        }

        static func wsFrame(opcode: UInt8, payload: Data) -> Data {
            var d = Data([0x80 | opcode])
            let n = payload.count
            if n < 126 { d.append(UInt8(n)) }
            else if n < 65536 { d.append(126); d.append(UInt8(n >> 8)); d.append(UInt8(n & 0xFF)) }
            else { d.append(127); for i in (0..<8).reversed() { d.append(UInt8((UInt64(n) >> (UInt64(i) * 8)) & 0xFF)) } }
            d.append(payload)
            return d
        }

        func sendText(_ s: String) {
            guard !closed, mode == .websocket else { return }
            conn.send(content: Client.wsFrame(opcode: 0x1, payload: Data(s.utf8)), completion: .contentProcessed { _ in })
        }

        private func receiveWs() {
            conn.receive(minimumIncompleteLength: 1, maximumLength: 65536) { [weak self] data, _, done, err in
                guard let self, !self.closed else { return }
                if let data { self.buffer.append(data); self.parseFrames() }
                if done || err != nil { self.close() } else if !self.closed { self.receiveWs() }
            }
        }

        private func parseFrames() {
            while true {
                let b = [UInt8](buffer.prefix(14))
                guard b.count >= 2 else { return }
                let fin = b[0] & 0x80 != 0
                let opcode = b[0] & 0x0F
                let masked = b[1] & 0x80 != 0
                var len = Int(b[1] & 0x7F)
                var off = 2
                if len == 126 { guard b.count >= 4 else { return }; len = Int(b[2]) << 8 | Int(b[3]); off = 4 }
                else if len == 127 {
                    guard b.count >= 10 else { return }
                    var l: UInt64 = 0; for i in 2..<10 { l = l << 8 | UInt64(b[i]) }
                    guard l < 1_000_000 else { close(); return }
                    len = Int(l); off = 10
                }
                let maskOff = off
                if masked { off += 4 }
                guard buffer.count >= off + len else { return }
                let start = buffer.startIndex
                var payload = Data(buffer[(start + off)..<(start + off + len)])
                if masked {
                    let mask = [UInt8](buffer[(start + maskOff)..<(start + maskOff + 4)])
                    payload = Data(payload.enumerated().map { $0.element ^ mask[$0.offset % 4] })
                }
                buffer.removeSubrange(start..<(start + off + len))
                switch opcode {
                case 0x8: conn.send(content: Client.wsFrame(opcode: 0x8, payload: Data()), completion: .contentProcessed { [weak self] _ in self?.close() }); return
                case 0x9: conn.send(content: Client.wsFrame(opcode: 0xA, payload: payload), completion: .contentProcessed { _ in })
                case 0x0, 0x1, 0x2:
                    if opcode != 0 { fragments = Data(); fragmentOpcode = opcode }
                    fragments.append(payload)
                    if fin {
                        if fragmentOpcode == 0x1 { onText(String(decoding: fragments, as: UTF8.self)) }
                        fragments = Data()
                    }
                default: break
                }
            }
        }

        private func onText(_ text: String) {
            guard let obj = try? JSONSerialization.jsonObject(with: Data(text.utf8)) as? [String: Any] else { return }
            switch obj["t"] as? String {
            case "ack":
                if !sentAt.isEmpty {
                    let ms = Date().timeIntervalSince(sentAt.removeFirst()) * 1000
                    ackMs = ackMs == 0 ? ms : ackMs * 0.8 + ms * 0.2
                }
                pump()
                if wantsVideo { server.refreshVideo() }
            case "codec":
                wantsVideo = (obj["c"] as? String) == "h264"
                room = max(4, min(60, (obj["room"] as? NSNumber)?.intValue ?? 4))
                videoSynced = false; sentAt.removeAll(); ackMs = 0
                server.requestKey(); server.refreshVideo()
            case "key":
                if (obj["soft"] as? Bool) != true { videoSynced = false }
                server.requestKey()
            case "ping":
                let ms = Int64(Date().timeIntervalSince1970 * 1000)
                sendText(MicroServer.json(["t": "pong", "id": obj["id"] ?? NSNull(), "time": ms] as [String: Any]))
            case "set":
                guard let k = obj["k"] as? String, let b = server.backend else { return }
                do { try b.set(k, obj["v"]) } catch { sendText(MicroServer.json(["t": "error", "msg": "set \(k): \(error.localizedDescription)"])) }
                server.broadcastState()
            case "cmd":
                guard let b = server.backend else { return }
                do {
                    try b.command(obj) { [weak self] reply in
                        guard let self else { return }
                        self.server.queue.async { self.sendText(MicroServer.json(reply)) }
                    }
                } catch { sendText(MicroServer.json(["t": "error", "msg": "\(obj["c"] ?? ""): \(error.localizedDescription)"])) }
            case "hello":
                if let b = server.backend { sendText(MicroServer.json(b.state())) }
            default: break
            }
        }
    }
}

struct MicroscopeError: LocalizedError {
    let message: String
    init(_ m: String) { message = m }
    var errorDescription: String? { message }
}
