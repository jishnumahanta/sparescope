import dev.jishnu.microscope.server.*
import java.awt.*
import java.awt.geom.*
import java.awt.image.BufferedImage
import java.awt.image.ConvolveOp
import java.awt.image.Kernel
import java.io.ByteArrayOutputStream
import java.io.File
import javax.imageio.IIOImage
import javax.imageio.ImageIO
import javax.imageio.ImageWriteParam
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.random.Random

/**
 * Fake phone. Board is drawn once; the left half is "tall" (sharpest at focus 0.40)
 * and the right half is flat (sharpest at 0.70), so focus peaking and focus
 * stacking can be tested for real.
 */
object Board {
    const val W = 2400; const val H = 1350
    val levels: List<BufferedImage>
    init {
        val base = draw()
        val list = ArrayList<BufferedImage>()
        var cur = base
        list.add(cur)
        repeat(7) { cur = blur(cur); list.add(cur) }
        levels = list
    }
    private fun blur(src: BufferedImage): BufferedImage {
        val k = 1f / 25f
        val op = ConvolveOp(Kernel(5, 5, FloatArray(25) { k }), ConvolveOp.EDGE_NO_OP, null)
        val out = BufferedImage(src.width, src.height, BufferedImage.TYPE_INT_RGB)
        return op.filter(src, out)
    }
    private fun draw(): BufferedImage {
        val img = BufferedImage(W, H, BufferedImage.TYPE_INT_RGB)
        val g = img.createGraphics()
        g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
        g.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON)
        g.color = Color(18, 92, 52); g.fillRect(0, 0, W, H)
        val rnd = Random(7)
        // traces
        g.stroke = BasicStroke(9f, BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND)
        g.color = Color(40, 130, 70)
        repeat(70) {
            val x = rnd.nextInt(W); val y = rnd.nextInt(H)
            val p = Path2D.Float(); p.moveTo(x.toFloat(), y.toFloat())
            val dx = rnd.nextInt(-400, 400); p.lineTo((x + dx).toFloat(), y.toFloat()); p.lineTo((x + dx + 120).toFloat(), (y + 120).toFloat())
            g.draw(p)
        }
        // vias
        repeat(160) {
            val x = rnd.nextInt(W); val y = rnd.nextInt(H)
            g.color = Color(200, 170, 90); g.fillOval(x - 12, y - 12, 24, 24)
            g.color = Color(10, 30, 20); g.fillOval(x - 5, y - 5, 10, 10)
        }
        // ICs
        fun chip(x: Int, y: Int, w: Int, h: Int, pins: Int, label: String) {
            g.color = Color(190, 190, 195)
            for (i in 0 until pins) {
                val px = x + 20 + i * (w - 40) / (pins - 1)
                g.fillRect(px - 7, y - 30, 14, 34); g.fillRect(px - 7, y + h - 4, 14, 34)
            }
            g.color = Color(28, 28, 30); g.fillRoundRect(x, y, w, h, 10, 10)
            g.color = Color(150, 150, 150); g.fillOval(x + 14, y + 14, 18, 18)
            g.color = Color(175, 175, 175); g.font = Font(Font.MONOSPACED, Font.BOLD, 34)
            label.split("\n").forEachIndexed { i, l -> g.drawString(l, x + 40, y + h / 2 - 10 + i * 40) }
        }
        chip(180, 260, 640, 300, 16, "STM32F103\nC8T6  2347")
        chip(1350, 280, 500, 240, 10, "CH340G\nWCH 23")
        chip(1500, 850, 380, 200, 8, "AMS1117\n3.3 D2")
        // SMD resistors / caps with silkscreen
        g.font = Font(Font.SANS_SERIF, Font.BOLD, 26)
        repeat(28) { i ->
            val x = 160 + (i % 14) * 150; val y = 800 + (i / 14) * 210
            g.color = Color(230, 230, 230); g.drawString((if (i % 2 == 0) "R" else "C") + (i + 1), x, y - 18)
            g.color = Color(205, 205, 205); g.fillRect(x, y, 22, 50); g.fillRect(x + 78, y, 22, 50)
            g.color = if (i % 2 == 0) Color(20, 20, 20) else Color(150, 110, 70); g.fillRect(x + 20, y + 4, 60, 42)
            if (i % 2 == 0) { g.color = Color.WHITE; g.font = Font(Font.MONOSPACED, Font.PLAIN, 22); g.drawString("103", x + 28, y + 33); g.font = Font(Font.SANS_SERIF, Font.BOLD, 26) }
        }
        // ruler for calibration: 1 mm ticks = 40 px
        g.color = Color(235, 225, 200); g.fillRect(0, H - 110, W, 110)
        g.color = Color.BLACK; g.stroke = BasicStroke(3f)
        for (mm in 0..(W / 40)) {
            val x = mm * 40; val len = if (mm % 10 == 0) 60 else if (mm % 5 == 0) 42 else 26
            g.drawLine(x, H - 110, x, H - 110 + len)
            if (mm % 10 == 0) { g.font = Font(Font.SANS_SERIF, Font.PLAIN, 24); g.drawString("${mm / 10}", x + 4, H - 20) }
        }
        g.dispose()
        return img
    }
}

class MockBackend(private val hub: FrameHub) : MicroscopeBackend {
    val s = linkedMapOf<String, Any?>(
        "camera" to "0", "res" to "1080", "q" to 80, "fps" to 15,
        "focusMode" to "auto", "focus" to 0.55, "aeMode" to "auto", "ev" to 0, "aeLock" to false,
        "iso" to 100, "shutterUs" to 10000, "awb" to "auto", "torch" to false, "zoom" to 1.0,
        "crop" to 1, "cx" to 0.5, "cy" to 0.5, "nr" to "off", "edge" to "off", "ois" to false,
    )
    val photos = LinkedHashMap<String, ByteArray>()
    @Volatile var streamW = 0; @Volatile var streamH = 0; @Volatile var cropRect = listOf(0.0, 0.0, 1.0, 1.0)
    lateinit var server: MicroscopeServer

    override fun state(): Map<String, Any?> = mapOf(
        "t" to "state", "app" to "microscope", "ver" to 1, "platform" to "mock", "device" to "Desktop mock",
        "cameras" to listOf(
            mapOf("id" to "0", "name" to "Mock main (manual)", "manualFocus" to true, "manualExposure" to true, "focusCalibrated" to true, "minFocusDiopters" to 10.0),
            mapOf("id" to "1", "name" to "Mock fixed-focus", "manualFocus" to false, "manualExposure" to false),
        ),
        "caps" to mapOf(
            "res" to listOf("720", "1080", "max"), "iso" to listOf(50, 3200), "shutterUs" to listOf(100, 500000),
            "ev" to listOf(-12, 12), "evStep" to 1.0 / 6, "zoom" to listOf(1.0, 4.0), "torch" to true,
            "awb" to listOf("auto", "lock", "daylight", "incandescent"), "nr" to listOf("off", "fast", "hq"),
            "edge" to listOf("off", "fast", "hq"), "ois" to true,
        ),
        "settings" to HashMap(s),
        "stream" to mapOf("w" to streamW, "h" to streamH, "rot" to 0,
            "crop" to mapOf("x" to cropRect[0], "y" to cropRect[1], "w" to cropRect[2], "h" to cropRect[3])),
        "phone" to mapOf("battery" to 87, "tempC" to 34.5, "charging" to true),
        "live" to mapOf("iso" to 200, "shutterUs" to 16666, "focus" to (s["focus"] as Number).toDouble()),
    )

    override fun set(key: String, value: Any?) {
        require(key in s) { "unknown setting" }
        s[key] = value
    }

    override fun command(msg: Map<String, Any?>, reply: (Map<String, Any?>) -> Unit) {
        when (msg["c"]) {
            "capture" -> {
                val img = render(Board.W, Board.H, full = true)
                val name = "IMG_mock_${System.currentTimeMillis()}.jpg"
                photos[name] = jpeg(img, 92)
                reply(mapOf("t" to "photo", "name" to name, "url" to "/photos/$name", "w" to img.width, "h" to img.height))
            }
            "af", "afLock" -> {
                // pretend autofocus: pick the flat area's best focus
                Thread {
                    Thread.sleep(300); s["focus"] = 0.70
                    if (msg["c"] == "afLock") s["focusMode"] = "manual"
                    server.broadcastState()
                }.start()
            }
            else -> throw IllegalArgumentException("unknown command")
        }
    }

    override fun viewerHtml(): ByteArray = File(System.getProperty("viewer", "../../viewer/index.html")).readBytes()
    override fun photo(name: String): ByteArray? = photos[name]

    fun render(outW: Int, outH: Int, full: Boolean = false): BufferedImage {
        val f = (s["focus"] as Number).toDouble()
        val manual = s["focusMode"] == "manual"
        val effF = if (manual) f else 0.70 + 0.01 * kotlin.math.sin(System.nanoTime() / 4e8) // AF hunts a little
        val crop = if (full) 1.0 else (s["crop"] as Number).toDouble().coerceIn(1.0, 4.0)
        val zoom = (s["zoom"] as Number).toDouble().coerceIn(1.0, 4.0)
        val tot = crop * zoom
        val cw = 1.0 / tot; val ch = 1.0 / tot
        val cx = ((s["cx"] as Number).toDouble()).coerceIn(cw / 2, 1 - cw / 2)
        val cy = ((s["cy"] as Number).toDouble()).coerceIn(ch / 2, 1 - ch / 2)
        if (!full) { val c = 1.0 / crop; cropRect = listOf((cx - c / 2).coerceIn(0.0, 1 - c), (cy - c / 2).coerceIn(0.0, 1 - c), c, c) }
        fun level(best: Double) = (abs(effF - best) * 14).roundToInt().coerceIn(0, Board.levels.size - 1)
        val left = Board.levels[level(0.40)]; val right = Board.levels[level(0.70)]
        val out = BufferedImage(outW, outH, BufferedImage.TYPE_INT_RGB)
        val g = out.createGraphics()
        g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR)
        val sx = ((cx - cw / 2) * Board.W).toInt(); val sy = ((cy - ch / 2) * Board.H).toInt()
        val sw = (cw * Board.W).toInt(); val sh = (ch * Board.H).toInt()
        val split = Board.W / 2
        // left (tall) half
        if (sx < split) {
            val ex = minOf(split, sx + sw)
            val dx2 = ((ex - sx).toDouble() / sw * outW).toInt()
            g.drawImage(left, 0, 0, dx2, outH, sx, sy, ex, sy + sh, null)
        }
        if (sx + sw > split) {
            val bx = maxOf(split, sx)
            val dx1 = ((bx - sx).toDouble() / sw * outW).toInt()
            g.drawImage(right, dx1, 0, outW, outH, bx, sy, sx + sw, sy + sh, null)
        }
        g.dispose()
        // exposure: ev and torch scale brightness
        val gain = Math.pow(2.0, (s["ev"] as Number).toDouble() / 6) * (if (s["torch"] == true) 1.3 else 1.0)
        if (abs(gain - 1) > 0.01) {
            val px = IntArray(outW * outH); out.getRGB(0, 0, outW, outH, px, 0, outW)
            for (i in px.indices) { val p = px[i]
                val r = (((p shr 16) and 255) * gain).toInt().coerceAtMost(255); val gg = (((p shr 8) and 255) * gain).toInt().coerceAtMost(255); val b = ((p and 255) * gain).toInt().coerceAtMost(255)
                px[i] = (r shl 16) or (gg shl 8) or b }
            out.setRGB(0, 0, outW, outH, px, 0, outW)
        }
        // sensor noise
        val rnd = Random(System.nanoTime())
        for (i in 0 until outW * outH / 40) { val x = rnd.nextInt(outW); val y = rnd.nextInt(outH); val p = out.getRGB(x, y); val d = rnd.nextInt(-18, 18)
            val r = (((p shr 16) and 255) + d).coerceIn(0, 255); val gg = (((p shr 8) and 255) + d).coerceIn(0, 255); val b = ((p and 255) + d).coerceIn(0, 255)
            out.setRGB(x, y, (r shl 16) or (gg shl 8) or b) }
        return out
    }

    fun jpeg(img: BufferedImage, q: Int): ByteArray {
        val w = ImageIO.getImageWritersByFormatName("jpeg").next()
        val p = w.defaultWriteParam; p.compressionMode = ImageWriteParam.MODE_EXPLICIT; p.compressionQuality = q / 100f
        val bos = ByteArrayOutputStream()
        ImageIO.createImageOutputStream(bos).use { ios -> w.output = ios; w.write(null, IIOImage(img, null, null), p) }
        w.dispose(); return bos.toByteArray()
    }

    fun loop() {
        while (true) {
            val t0 = System.currentTimeMillis()
            val (w, h) = when (s["res"]) { "720" -> 1280 to 720; "max" -> 2400 to 1350; else -> 1920 to 1080 }
            if (hub.viewers.get() > 0 || hub.latest == null) {
                val img = render(w, h)
                streamW = w; streamH = h
                hub.publish(jpeg(img, (s["q"] as Number).toInt()), w, h, t0)
            }
            val fps = (s["fps"] as Number).toInt().coerceIn(1, 30)
            val sleep = 1000 / fps - (System.currentTimeMillis() - t0)
            if (sleep > 0) Thread.sleep(sleep)
        }
    }
}

fun main(args: Array<String>) {
    val port = args.firstOrNull()?.toIntOrNull() ?: 8080
    System.setProperty("java.awt.headless", "true")
    val hub = FrameHub()
    val backend = MockBackend(hub)
    val server = MicroscopeServer(hub, backend) { println("[server] $it") }
    backend.server = server
    server.start(port)
    println("Mock microscope phone: open http://localhost:${server.port}/  (MJPEG: /stream.mjpg)")
    // periodic state push, like the phone does for live exposure/focus readouts
    Thread { while (true) { Thread.sleep(1000); server.broadcastState() } }.apply { isDaemon = true }.start()
    backend.loop()
}
