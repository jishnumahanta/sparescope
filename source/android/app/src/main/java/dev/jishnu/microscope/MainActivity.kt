package dev.jishnu.microscope

import android.Manifest
import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import android.net.ConnectivityManager
import android.net.Uri
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.Button
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.view.PreviewView
import androidx.core.content.ContextCompat
import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.QRCodeWriter
import dev.jishnu.microscope.server.FrameHub
import dev.jishnu.microscope.server.MicroscopeServer
import dev.jishnu.microscope.server.asDouble
import java.net.Inet4Address
import java.net.NetworkInterface

/**
 * Phone side UI. Kept small on purpose: the phone sits on a stand and is driven
 * from the browser viewer. The screen shows the preview, the address to open,
 * a QR code for it, and a few controls for when you're at the phone.
 */
class MainActivity : ComponentActivity() {
    private val hub = FrameHub()
    private lateinit var backend: CameraBackend
    private lateinit var server: MicroscopeServer
    private lateinit var previewView: PreviewView
    private lateinit var infoText: TextView
    private lateinit var statsText: TextView
    private lateinit var qrView: ImageView
    private lateinit var gridView: GridOverlay
    private lateinit var darkCover: View
    private lateinit var focusBar: SeekBar
    private lateinit var afButton: Button
    private lateinit var autoButton: Button
    private var wifiLock: WifiManager.WifiLock? = null
    private var nsd: NsdManager? = null
    private var nsdListener: NsdManager.RegistrationListener? = null
    private val main = Handler(Looper.getMainLooper())
    private var started = false

    private val askCamera = registerForActivityResult(ActivityResultContracts.RequestPermission()) { ok ->
        if (ok) startEverything() else infoText.text = "Camera permission is needed. Allow it in Settings › Apps › SpareScope."
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        buildUi()
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) startEverything()
        else askCamera.launch(Manifest.permission.CAMERA)
    }

    private fun startEverything() {
        if (started) return
        started = true
        restartAfterCrash()
        backend = CameraBackend(this, this, previewView, hub)
        server = MicroscopeServer(hub, backend) { android.util.Log.i(CameraBackend.TAG, it) }
        backend.onChanged = { server.broadcastState(); main.post { syncControls() } }
        backend.onStats = { statsText.text = it }
        hub.onWanted = { main.post { backend.wake() } }
        server.start(8080)
        backend.start()
        acquireWifiLock()
        registerNsd(server.port)
        showAddress()
        // Live exposure/focus readouts and phone temperature for the viewer, once a second.
        main.post(object : Runnable {
            override fun run() {
                try {
                    backend.tick(); server.broadcastState(); showAddressIfChanged()
                    if (backend.resting) statsText.text = "Resting to stay cool. Opens by itself when someone looks."
                    // The same bright picture for hours burns into an OLED screen, so go black when nobody touches it.
                    if (darkCover.visibility != View.VISIBLE && System.currentTimeMillis() - touchedAt > DARK_AFTER_MS) setDark(true)
                } catch (e: Exception) { android.util.Log.w(CameraBackend.TAG, "tick: $e") }
                main.postDelayed(this, 1000)
            }
        })
    }

    override fun onResume() {
        super.onResume()
        touchedAt = System.currentTimeMillis()
        if (started) { backend.inFront = true; backend.reapply() }
        if (::autoButton.isInitialized) autoButton.text = if (Settings.canDrawOverlays(this)) "Auto-start: on" else "Auto-start: off"
    }

    /** For testing over USB: adb shell am start -n dev.jishnu.microscope/.MainActivity --ez rest true */
    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        if (started && intent.getBooleanExtra("rest", false)) main.postDelayed({ backend.rest() }, 500)
    }

    override fun onPause() { super.onPause(); if (started) backend.inFront = false }

    private var touchedAt = System.currentTimeMillis()
    override fun dispatchTouchEvent(ev: android.view.MotionEvent): Boolean {
        touchedAt = System.currentTimeMillis()
        if (started && backend.resting) hub.want()
        return super.dispatchTouchEvent(ev)
    }

    override fun onDestroy() {
        super.onDestroy()
        main.removeCallbacksAndMessages(null)
        if (started) {
            server.stop(); backend.stop()
            try { nsdListener?.let { nsd?.unregisterService(it) } } catch (_: Exception) {}
            wifiLock?.let { if (it.isHeld) it.release() }
        }
    }

    /** On a stand nobody is there to reopen the app, so after a crash it opens again (needs the auto-start permission). */
    private fun restartAfterCrash() {
        val before = Thread.getDefaultUncaughtExceptionHandler()
        val opened = System.currentTimeMillis()
        val app = applicationContext
        Thread.setDefaultUncaughtExceptionHandler { t, e ->
            try {
                if (Settings.canDrawOverlays(app) && System.currentTimeMillis() - opened > 20_000) {     // never loop on a crash at start
                    val open = PendingIntent.getActivity(app, 1, Intent(app, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK),
                        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_CANCEL_CURRENT)
                    (app.getSystemService(Context.ALARM_SERVICE) as AlarmManager).set(AlarmManager.RTC_WAKEUP, System.currentTimeMillis() + 2000, open)
                }
            } catch (_: Throwable) {}
            before?.uncaughtException(t, e)
        }
    }

    // ------------------------------------------------------------------ UI
    private fun dp(v: Int) = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), resources.displayMetrics).toInt()

    private fun buildUi() {
        val root = FrameLayout(this).apply { setBackgroundColor(Color.BLACK) }
        previewView = PreviewView(this).apply {
            scaleType = PreviewView.ScaleType.FIT_CENTER
            implementationMode = PreviewView.ImplementationMode.COMPATIBLE
        }
        root.addView(previewView, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        gridView = GridOverlay(this).apply { visibility = View.GONE }
        root.addView(gridView, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))

        val info = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(0x99000000.toInt()); setPadding(dp(10), dp(6), dp(10), dp(6))
        }
        infoText = TextView(this).apply { setTextColor(Color.WHITE); textSize = 15f; typeface = Typeface.DEFAULT_BOLD; text = "Starting…" }
        statsText = TextView(this).apply { setTextColor(0xFFB0BEC5.toInt()); textSize = 12f }
        info.addView(infoText); info.addView(statsText)
        root.addView(info, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP or Gravity.START))

        qrView = ImageView(this).apply { setBackgroundColor(Color.WHITE); setPadding(dp(6), dp(6), dp(6), dp(6)) }
        root.addView(qrView, FrameLayout.LayoutParams(dp(150), dp(150), Gravity.TOP or Gravity.END).apply { setMargins(0, dp(8), dp(8), 0) })
        qrView.setOnClickListener { qrView.visibility = View.GONE }

        // Bottom controls
        val bar = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; setBackgroundColor(0x99000000.toInt()); gravity = Gravity.CENTER_VERTICAL }
        fun btn(label: String, onClick: (Button) -> Unit) = Button(this).apply {
            text = label; isAllCaps = false; textSize = 13f; setOnClickListener { onClick(this) }
        }.also { bar.addView(it) }
        afButton = btn("AF") { toggleFocusMode() }
        btn("−") { stepFocus(-0.005) }
        focusBar = SeekBar(this).apply {
            max = 1000
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar, p: Int, fromUser: Boolean) {
                    if (fromUser && started) { backend.set("focusMode", "manual"); backend.set("focus", p / 1000.0) }
                }
                override fun onStartTrackingTouch(sb: SeekBar) {}
                override fun onStopTrackingTouch(sb: SeekBar) {}
            })
        }
        bar.addView(focusBar, LinearLayout.LayoutParams(dp(220), ViewGroup.LayoutParams.WRAP_CONTENT))
        btn("+") { stepFocus(0.005) }
        btn("AF lock") { if (started) backend.focusAt(0.5, 0.5, true) { m -> main.post { statsText.text = m["msg"]?.toString() ?: "" } } }
        btn("Torch") { if (started) backend.set("torch", !(backend.settings["torch"] as? Boolean ?: false)) }
        btn("Lens") { cycleLens() }
        btn("Grid") { gridView.visibility = if (gridView.visibility == View.VISIBLE) View.GONE else View.VISIBLE }
        btn("Mirror") { previewView.scaleX = -previewView.scaleX }
        btn("Photo") { if (started) backend.capture { m -> main.post { statsText.text = if (m["t"] == "photo") "Saved ${m["name"]} to Pictures/Microscope" else m["msg"].toString() } } }
        btn("QR") { qrView.visibility = if (qrView.visibility == View.VISIBLE) View.GONE else View.VISIBLE }
        btn("Dark") { setDark(true) }
        autoButton = btn("Auto-start") {
            // Android asks for "Display over other apps" before an app may open itself after a restart.
            try { startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName"))) } catch (e: Exception) { statsText.text = "Open Settings > Apps > Microscope > Display over other apps" }
        }
        val scroll = HorizontalScrollView(this).apply { addView(bar) }
        root.addView(scroll, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM))

        // "Stand mode": black screen at minimum brightness while streaming, to cut heat and battery.
        darkCover = View(this).apply { setBackgroundColor(Color.BLACK); visibility = View.GONE; setOnClickListener { touchedAt = System.currentTimeMillis(); setDark(false) } }
        root.addView(darkCover, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        setContentView(root)
    }

    private fun setDark(on: Boolean) {
        darkCover.visibility = if (on) View.VISIBLE else View.GONE
        window.attributes = window.attributes.apply { screenBrightness = if (on) 0.01f else WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE }
    }

    private fun toggleFocusMode() {
        if (!started) return
        backend.set("focusMode", if (backend.settings["focusMode"] == "manual") "auto" else "manual")
    }

    private fun stepFocus(d: Double) {
        if (!started) return
        val f = (backend.settings["focus"].asDouble(0.5) + d).coerceIn(0.0, 1.0)
        backend.set("focusMode", "manual"); backend.set("focus", f)
    }

    private fun cycleLens() {
        if (!started || backend.cameras.isEmpty()) return
        val ids = backend.cameras.map { it.id }
        val i = ids.indexOf(backend.settings["camera"]?.toString())
        backend.set("camera", ids[(i + 1) % ids.size])
        main.postDelayed({ statsText.text = backend.cameraName() }, 400)
    }

    private fun syncControls() {
        if (!started) return
        val manual = backend.settings["focusMode"] == "manual"
        afButton.text = if (manual) "MF" else "AF"
        focusBar.progress = (backend.settings["focus"].asDouble(0.5) * 1000).toInt()
    }

    // ------------------------------------------------------------- network
    private var shownAddress = ""
    private companion object { const val DARK_AFTER_MS = 120_000L }
    private fun showAddressIfChanged() { if (addresses().joinToString() != shownAddress) showAddress() }

    private fun showAddress() {
        val ips = addresses()
        if (shownAddress.isNotEmpty() && ips.isNotEmpty()) registerNsd(server.port)     // announce the new address
        shownAddress = ips.joinToString()
        if (ips.isEmpty()) {
            infoText.text = "No Wi-Fi address. Join the same Wi-Fi as your computer (or turn on this phone's hotspot)."
            qrView.setImageBitmap(null); return
        }
        val urls = ips.map { "http://$it:${server.port}/" }
        infoText.text = "Open in a browser:  " + urls.joinToString("   ")
        qrView.setImageBitmap(qr(urls.first()))
    }

    /** IPv4 addresses on Wi-Fi and hotspot interfaces (site-local only). */
    private fun addresses(): List<String> {
        val out = ArrayList<String>()
        try {
            for (ni in NetworkInterface.getNetworkInterfaces()) {
                if (!ni.isUp || ni.isLoopback) continue
                if (ni.name.startsWith("rmnet") || ni.name.startsWith("ccmni") || ni.name.startsWith("dummy")) continue // mobile data
                for (a in ni.inetAddresses) if (a is Inet4Address && a.isSiteLocalAddress) out.add(a.hostAddress ?: continue)
            }
        } catch (_: Exception) {}
        if (out.isEmpty()) {
            // Fall back to the active network's addresses.
            val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
            cm.getLinkProperties(cm.activeNetwork)?.linkAddresses?.forEach { la ->
                val a = la.address; if (a is Inet4Address) a.hostAddress?.let { out.add(it) }
            }
        }
        return out.distinct()
    }

    private fun qr(text: String): Bitmap {
        val m = QRCodeWriter().encode(text, BarcodeFormat.QR_CODE, 300, 300, mapOf(EncodeHintType.MARGIN to 1))
        val bmp = Bitmap.createBitmap(m.width, m.height, Bitmap.Config.RGB_565)
        for (y in 0 until m.height) for (x in 0 until m.width) bmp.setPixel(x, y, if (m[x, y]) Color.BLACK else Color.WHITE)
        return bmp
    }

    private fun acquireWifiLock() {
        // Without this, Wi-Fi power saving adds latency spikes of 100+ ms to the stream.
        val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
        val mode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) WifiManager.WIFI_MODE_FULL_LOW_LATENCY
            else @Suppress("DEPRECATION") WifiManager.WIFI_MODE_FULL_HIGH_PERF
        wifiLock = wm.createWifiLock(mode, "microscope").apply { setReferenceCounted(false); acquire() }
    }

    private fun registerNsd(port: Int) {
        try { nsdListener?.let { nsd?.unregisterService(it) } } catch (_: Exception) {}
        nsdListener = null
        // Lets "dns-sd -B _http._tcp" (Mac) or any Bonjour browser find the phone.
        val info = NsdServiceInfo().apply {
            serviceName = "Microscope ${Build.MODEL}"; serviceType = "_http._tcp"; setPort(port)
        }
        val l = object : NsdManager.RegistrationListener {
            override fun onServiceRegistered(i: NsdServiceInfo) {}
            override fun onRegistrationFailed(i: NsdServiceInfo, e: Int) {}
            override fun onServiceUnregistered(i: NsdServiceInfo) {}
            override fun onUnregistrationFailed(i: NsdServiceInfo, e: Int) {}
        }
        try {
            nsd = getSystemService(Context.NSD_SERVICE) as NsdManager
            nsd?.registerService(info, NsdManager.PROTOCOL_DNS_SD, l); nsdListener = l
        } catch (_: Exception) {}
    }
}

/** Thin 10×10 grid with a centre cross, drawn over the phone preview. */
class GridOverlay(ctx: Context) : View(ctx) {
    private val p = Paint().apply { color = 0x66FFFFFF; strokeWidth = 2f }
    private val c = Paint().apply { color = 0xCC00FFC8.toInt(); strokeWidth = 3f }
    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat(); val h = height.toFloat()
        for (i in 1 until 10) { canvas.drawLine(w * i / 10, 0f, w * i / 10, h, p); canvas.drawLine(0f, h * i / 10, w, h * i / 10, p) }
        canvas.drawLine(w / 2 - 40, h / 2, w / 2 + 40, h / 2, c); canvas.drawLine(w / 2, h / 2 - 40, w / 2, h / 2 + 40, c)
    }
}
