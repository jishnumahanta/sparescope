package dev.jishnu.microscope.server

import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.util.Base64
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

/**
 * Small HTTP + WebSocket + MJPEG server with no dependencies.
 *
 *   GET /             viewer page
 *   GET /stream.mjpg  MJPEG stream (VLC, OBS, any <img>)
 *   GET /snapshot.jpg newest frame
 *   GET /api/state    state as JSON
 *   GET /photos/NAME  full-resolution photo saved by "capture"
 *   GET /ws           WebSocket: binary frames = 16-byte header + JPEG, text = JSON
 *
 * Binary frame header (big-endian): int32 seq, int64 capture time (ms since epoch,
 * phone clock), uint16 width, uint16 height.
 */
class MicroscopeServer(
    private val hub: FrameHub,
    private val backend: MicroscopeBackend,
    private val log: (String) -> Unit = {},
) {
    @Volatile private var serverSocket: ServerSocket? = null
    private val pool = Executors.newCachedThreadPool { r -> Thread(r, "mscope-http").apply { isDaemon = true } }
    private val wsClients = CopyOnWriteArrayList<WsClient>()
    @Volatile var port: Int = 0
        private set

    val clientCount: Int get() = hub.viewers.get()

    fun start(port: Int = 8080) {
        val ss = ServerSocket()
        ss.reuseAddress = true
        // Keep the address stable: only move on when another app really holds the port.
        for (p in listOf(port, port + 1, port + 2, 0)) {
            try { ss.bind(InetSocketAddress(p)); break } catch (e: IOException) { if (p == 0) throw e }
        }
        hub.videoReady = { wsClients.any { it.wantsVideo && it.hasRoom() } }
        hub.linkMs = { wsClients.maxOfOrNull { it.linkMs() } ?: 0.0 }
        hub.publishVideo = { data, key, w, h, t -> val f = hub.videoFrame(data, w, h, t); for (c in wsClients) if (c.wantsVideo) c.offerVideo(f, key) }
        serverSocket = ss
        this.port = ss.localPort
        log("listening on ${this.port}")
        Thread({
            while (!ss.isClosed) {
                try {
                    val s = ss.accept()
                    s.tcpNoDelay = true
                    pool.execute { handle(s) }
                } catch (e: IOException) {
                    if (!ss.isClosed) log("accept: $e")
                }
            }
        }, "mscope-accept").apply { isDaemon = true }.start()
    }

    fun stop() {
        try { serverSocket?.close() } catch (_: IOException) {}
        serverSocket = null
        for (c in wsClients) c.close()
        wsClients.clear()
        hub.wakeAll()
    }

    /** Push the current state to every WebSocket client. */
    fun broadcastState() {
        if (wsClients.isEmpty()) return
        // Callers include the main thread, where Android forbids network use. One update waiting is enough.
        if (!statePending.compareAndSet(false, true)) return
        try {
            stateExec.execute {
                statePending.set(false)
                try {
                    val text = Json.stringify(backend.state())
                    for (c in wsClients) c.sendText(text)
                } catch (e: Exception) { log("state: $e") }
            }
        } catch (_: java.util.concurrent.RejectedExecutionException) {}
    }
    private val stateExec = Executors.newSingleThreadExecutor { r -> Thread(r, "mscope-state").apply { isDaemon = true } }
    private val statePending = java.util.concurrent.atomic.AtomicBoolean(false)

    // ---------------------------------------------------------------- HTTP

    private class Request(val method: String, val path: String, val query: String, val headers: Map<String, String>)

    private fun readRequest(input: InputStream): Request? {
        val buf = ByteArrayOutputStream()
        var last4 = 0
        while (true) {
            val b = input.read()
            if (b < 0) return null
            buf.write(b)
            last4 = (last4 shl 8) or b
            if (last4 == 0x0D0A0D0A) break
            if (buf.size() > 16384) return null
        }
        val lines = buf.toString("ISO-8859-1").split("\r\n")
        val parts = lines[0].split(" ")
        if (parts.size < 2) return null
        val headers = HashMap<String, String>()
        for (l in lines.drop(1)) {
            val idx = l.indexOf(':')
            if (idx > 0) headers[l.substring(0, idx).trim().lowercase()] = l.substring(idx + 1).trim()
        }
        val target = parts[1]
        val q = target.indexOf('?')
        val path = if (q >= 0) target.substring(0, q) else target
        val query = if (q >= 0) target.substring(q + 1) else ""
        return Request(parts[0].uppercase(), path, query, headers)
    }

    private fun handle(s: Socket) {
        try {
            // A tablet that fell asleep never says goodbye. Viewers ping every 2 s, so silence means gone.
            s.soTimeout = 30_000
            val input = BufferedInputStream(s.getInputStream())
            val out = s.getOutputStream()
            val req = readRequest(input) ?: run { s.close(); return }
            if (req.method == "OPTIONS") {
                sendResponse(out, 204, "text/plain", ByteArray(0)); s.close(); return
            }
            when {
                req.path == "/ws" && req.headers["upgrade"]?.lowercase() == "websocket" -> {
                    serveWebSocket(s, input, out, req); return
                }
                req.path == "/" || req.path == "/index.html" ->
                    sendResponse(out, 200, "text/html; charset=utf-8", backend.viewerHtml())
                req.path == "/stream.mjpg" -> { serveMjpeg(s, out); return }
                req.path == "/snapshot.jpg" -> {
                    hub.want()
                    val last = hub.latest
                    val f = if (last != null && System.currentTimeMillis() - last.timeMs < 3000) last else hub.awaitNewer(last?.seq ?: 0, 6000)
                    if (f == null) sendResponse(out, 503, "text/plain", "no frame yet".toByteArray())
                    else sendResponse(out, 200, "image/jpeg", f.jpeg)
                }
                req.path == "/api/state" ->
                    sendResponse(out, 200, "application/json", Json.stringify(backend.state()).toByteArray())
                req.path.startsWith("/photos/") -> {
                    val name = req.path.removePrefix("/photos/")
                    val data = if (name.matches(Regex("[A-Za-z0-9_.-]+"))) backend.photo(name) else null
                    if (data == null) sendResponse(out, 404, "text/plain", "not found".toByteArray())
                    else sendResponse(out, 200, "image/jpeg", data, mapOf("Content-Disposition" to "attachment; filename=\"$name\""))
                }
                req.path == "/favicon.ico" -> sendResponse(out, 204, "image/x-icon", ByteArray(0))
                else -> sendResponse(out, 404, "text/plain", "not found".toByteArray())
            }
            out.flush()
            s.close()
        } catch (e: IOException) {
            try { s.close() } catch (_: IOException) {}
        } catch (e: Exception) {
            log("handler: $e")
            try { s.close() } catch (_: IOException) {}
        }
    }

    private fun sendResponse(out: OutputStream, code: Int, type: String, body: ByteArray, extra: Map<String, String> = emptyMap()) {
        val reason = when (code) { 200 -> "OK"; 204 -> "No Content"; 404 -> "Not Found"; 503 -> "Service Unavailable"; else -> "Status" }
        val sb = StringBuilder()
        sb.append("HTTP/1.1 $code $reason\r\n")
        sb.append("Content-Type: $type\r\n")
        sb.append("Content-Length: ${body.size}\r\n")
        sb.append("Cache-Control: no-store\r\n")
        sb.append("Access-Control-Allow-Origin: *\r\n")
        sb.append("Access-Control-Allow-Headers: *\r\n")
        // Lets a viewer saved to the computer (a file:// page) reach the phone in Chrome.
        sb.append("Access-Control-Allow-Private-Network: true\r\n")
        sb.append("Connection: close\r\n")
        for ((k, v) in extra) sb.append("$k: $v\r\n")
        sb.append("\r\n")
        out.write(sb.toString().toByteArray(Charsets.ISO_8859_1))
        out.write(body)
    }

    private fun serveMjpeg(s: Socket, out: OutputStream) {
        val boundary = "mscopeframe"
        out.write(("HTTP/1.1 200 OK\r\nContent-Type: multipart/x-mixed-replace; boundary=$boundary\r\n" +
            "Cache-Control: no-store\r\nAccess-Control-Allow-Origin: *\r\nConnection: close\r\n\r\n").toByteArray())
        hub.viewers.incrementAndGet(); hub.want()
        try {
            var lastSeq = hub.latest?.seq ?: 0L
            while (serverSocket != null && !s.isClosed) {
                val f = hub.awaitNewer(lastSeq, 2000) ?: continue
                lastSeq = f.seq
                out.write("--$boundary\r\nContent-Type: image/jpeg\r\nContent-Length: ${f.jpeg.size}\r\n\r\n".toByteArray())
                out.write(f.jpeg)
                out.write("\r\n".toByteArray())
                out.flush()
            }
        } catch (_: IOException) {
        } finally {
            hub.viewers.decrementAndGet(); hub.wantedAt = System.currentTimeMillis()
            try { s.close() } catch (_: IOException) {}
        }
    }

    // ------------------------------------------------------------ WebSocket

    private fun serveWebSocket(s: Socket, input: InputStream, out: OutputStream, req: Request) {
        val key = req.headers["sec-websocket-key"] ?: run { s.close(); return }
        val accept = Base64.getEncoder().encodeToString(
            MessageDigest.getInstance("SHA-1").digest((key + "258EAFA5-E914-47DA-95CA-C5AB0DC85B11").toByteArray()))
        out.write(("HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\nConnection: Upgrade\r\n" +
            "Sec-WebSocket-Accept: $accept\r\n\r\n").toByteArray())
        out.flush()
        val client = WsClient(s, out)
        wsClients.add(client)
        hub.viewers.incrementAndGet(); hub.want()
        log("ws client connected (${wsClients.size})")
        val sender = Thread({ client.frameLoop() }, "mscope-ws-send").apply { isDaemon = true }
        sender.start()
        try {
            client.sendText(Json.stringify(backend.state()))
            client.readLoop(input)
        } catch (_: IOException) {
        } finally {
            client.close()
            client.setVideo(false, 4)
            wsClients.remove(client)
            hub.viewers.decrementAndGet(); hub.wantedAt = System.currentTimeMillis()
            log("ws client gone (${wsClients.size})")
        }
    }

    private inner class WsClient(private val socket: Socket, private val out: OutputStream) {
        @Volatile var open = true
        /** Frames sent but not yet acknowledged by the viewer. Limits latency to ~2 frames. */
        private val inflight = AtomicInteger(0)

        // H.264: every frame builds on the one before, so they queue in order and are never dropped singly.
        @Volatile var wantsVideo = false
        private val videoQueue = java.util.concurrent.LinkedBlockingQueue<Frame>()
        private var synced = false          // false until a keyframe goes out; guarded by ackLock
        private var room = 4                // frames allowed on the way: small for live viewing, large for recorders
        private val sentAt = java.util.ArrayDeque<Long>()   // guarded by ackLock
        private var ackMs = 0.0

        fun setVideo(on: Boolean, newRoom: Int) = synchronized(ackLock) {
            if (on != wantsVideo) hub.videoViewers.addAndGet(if (on) 1 else -1)
            wantsVideo = on; room = newRoom.coerceIn(4, 60); synced = false
            videoQueue.clear(); sentAt.clear(); inflight.set(0); ackMs = 0.0
            if (on) hub.needKey.set(true)
            ackLock.notifyAll()
        }
        fun hasRoom() = synchronized(ackLock) { inflight.get() < room || (sentAt.peekFirst()?.let { System.nanoTime() - it > 5_000_000_000 } ?: false) }
        fun linkMs() = synchronized(ackLock) { maxOf(ackMs, sentAt.peekFirst()?.let { (System.nanoTime() - it) / 1e6 } ?: 0.0) }
        fun offerVideo(f: Frame, key: Boolean) = synchronized(ackLock) {
            if (inflight.get() >= room + 2) {
                if (System.nanoTime() - (sentAt.peekFirst() ?: 0L) > 5_000_000_000) { sentAt.clear(); inflight.set(0) }
                synced = false; return@synchronized
            }
            if (!synced && !key) { hub.needKey.set(true); return@synchronized }
            synced = true
            inflight.incrementAndGet(); sentAt.addLast(System.nanoTime()); videoQueue.add(f)
        }
        private val ackLock = Object()
        private val writeLock = Any()
        private val maxInflight = 2

        fun close() {
            open = false
            synchronized(ackLock) { ackLock.notifyAll() }
            try { socket.close() } catch (_: IOException) {}
        }

        /** Safe from any thread: Android forbids network use on the main one, where most replies come from. */
        fun sendText(text: String) {
            try { stateExec.execute { send(0x1, text.toByteArray(Charsets.UTF_8)) } } catch (_: java.util.concurrent.RejectedExecutionException) {}
        }

        private fun send(opcode: Int, payload: ByteArray, header: ByteArray? = null) {
            if (!open) return
            val len = payload.size + (header?.size ?: 0)
            val h = ByteArrayOutputStream(10)
            h.write(0x80 or opcode)
            when {
                len < 126 -> h.write(len)
                len < 65536 -> { h.write(126); h.write(len shr 8); h.write(len and 0xFF) }
                else -> { h.write(127); h.write(ByteBuffer.allocate(8).putLong(len.toLong()).array()) }
            }
            try {
                synchronized(writeLock) {
                    out.write(h.toByteArray())
                    if (header != null) out.write(header)
                    out.write(payload)
                    out.flush()
                }
            } catch (e: IOException) {
                close()
            }
        }

        fun frameLoop() {
            var lastSeq = 0L
            while (open) {
                if (wantsVideo) {
                    videoQueue.poll(300, java.util.concurrent.TimeUnit.MILLISECONDS)?.let { sendFrame(it) }
                    continue
                }
                synchronized(ackLock) {
                    while (open && !wantsVideo && inflight.get() >= maxInflight) ackLock.wait(1000).also {
                        // A lost ack must not freeze the stream forever.
                        if (inflight.get() >= maxInflight) { inflight.decrementAndGet(); sentAt.pollFirst() }
                    }
                }
                if (!open) break
                if (wantsVideo) continue
                val f = hub.awaitNewer(lastSeq, 500) ?: continue
                lastSeq = f.seq
                synchronized(ackLock) { inflight.incrementAndGet(); sentAt.addLast(System.nanoTime()) }
                sendFrame(f)
            }
        }

        private fun sendFrame(f: Frame) {
                val header = ByteBuffer.allocate(16)
                    .putInt(f.seq.toInt()).putLong(f.timeMs)
                    .putShort(f.width.toShort()).putShort(f.height.toShort()).array()
                send(0x2, f.jpeg, header)
        }

        fun readLoop(input: InputStream) {
            val message = ByteArrayOutputStream()
            var messageOpcode = 0
            while (open) {
                val b0 = input.read(); if (b0 < 0) return
                val b1 = input.read(); if (b1 < 0) return
                val fin = (b0 and 0x80) != 0
                val opcode = b0 and 0x0F
                val masked = (b1 and 0x80) != 0
                var len = (b1 and 0x7F).toLong()
                if (len == 126L) { val e = readFully(input, 2); len = (((e[0].toInt() and 0xFF) shl 8) or (e[1].toInt() and 0xFF)).toLong() }
                else if (len == 127L) len = ByteBuffer.wrap(readFully(input, 8)).long
                if (len > 1_000_000) return // viewers only send small JSON
                val mask = if (masked) readFully(input, 4) else null
                val payload = readFully(input, len.toInt())
                if (mask != null) for (i in payload.indices) payload[i] = (payload[i].toInt() xor mask[i % 4].toInt()).toByte()
                when (opcode) {
                    0x8 -> { send(0x8, ByteArray(0)); return }
                    0x9 -> send(0xA, payload)
                    0xA -> {}
                    0x0, 0x1, 0x2 -> {
                        if (opcode != 0) { message.reset(); messageOpcode = opcode }
                        message.write(payload)
                        if (fin) {
                            if (messageOpcode == 0x1) onText(message.toString("UTF-8"))
                            message.reset()
                        }
                    }
                }
            }
        }

        private fun readFully(input: InputStream, n: Int): ByteArray {
            val b = ByteArray(n); var off = 0
            while (off < n) { val r = input.read(b, off, n - off); if (r < 0) throw SocketException("eof"); off += r }
            return b
        }

        private fun onText(text: String) {
            val msg = try { Json.parseObject(text) } catch (e: Exception) { log("bad json: $text"); return }
            when (msg["t"]) {
                "ack" -> synchronized(ackLock) {
                    if (inflight.get() > 0) inflight.decrementAndGet()
                    sentAt.pollFirst()?.let { val ms = (System.nanoTime() - it) / 1e6; ackMs = if (ackMs == 0.0) ms else ackMs * 0.8 + ms * 0.2 }
                    ackLock.notifyAll()
                }
                "codec" -> setVideo(msg["c"] == "h264", msg["room"].asDouble(4.0).toInt())
                "key" -> { if (!msg["soft"].asBool()) synchronized(ackLock) { synced = false }; hub.needKey.set(true) }
                "ping" -> sendText(Json.stringify(mapOf("t" to "pong", "id" to msg["id"], "time" to System.currentTimeMillis())))
                "set" -> {
                    val k = msg["k"]?.toString() ?: return
                    try { backend.set(k, msg["v"]) } catch (e: Exception) {
                        sendText(Json.stringify(mapOf("t" to "error", "msg" to "set $k: ${e.message}")))
                    }
                    broadcastState()
                }
                "cmd" -> try {
                    backend.command(msg) { reply -> sendText(Json.stringify(reply)) }
                } catch (e: Exception) {
                    sendText(Json.stringify(mapOf("t" to "error", "msg" to "${msg["c"]}: ${e.message}")))
                }
                "hello" -> sendText(Json.stringify(backend.state()))
            }
        }
    }
}
