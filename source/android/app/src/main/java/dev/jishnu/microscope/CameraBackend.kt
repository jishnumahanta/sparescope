package dev.jishnu.microscope

import android.annotation.SuppressLint
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CameraMetadata
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.TotalCaptureResult
import android.os.BatteryManager
import android.os.Build
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.util.Log
import android.util.Size
import androidx.camera.camera2.interop.Camera2CameraControl
import androidx.camera.camera2.interop.Camera2CameraInfo
import androidx.camera.camera2.interop.Camera2Interop
import androidx.camera.camera2.interop.CaptureRequestOptions
import androidx.camera.camera2.interop.ExperimentalCamera2Interop
import androidx.camera.core.Camera
import androidx.camera.core.CameraInfo
import androidx.camera.core.CameraSelector
import androidx.camera.core.FocusMeteringAction
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageCapture
import androidx.camera.core.ImageCaptureException
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.core.SurfaceOrientedMeteringPointFactory
import androidx.camera.core.resolutionselector.AspectRatioStrategy
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.core.content.ContextCompat
import androidx.lifecycle.LifecycleOwner
import dev.jishnu.microscope.server.FrameHub
import dev.jishnu.microscope.server.Json
import dev.jishnu.microscope.server.MicroscopeBackend
import dev.jishnu.microscope.server.asBool
import dev.jishnu.microscope.server.asDouble
import dev.jishnu.microscope.server.asStr
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import kotlin.math.hypot
import kotlin.math.roundToInt

/**
 * CameraX side of the microscope: binds Preview + ImageAnalysis (stream) +
 * ImageCapture (full-res stills), and applies Camera2 manual controls through
 * Camera2Interop (manual focus distance, ISO/shutter, AWB, noise reduction,
 * sharpening, OIS).
 */
@OptIn(ExperimentalCamera2Interop::class)
@SuppressLint("UnsafeOptInUsageError")
class CameraBackend(
    private val ctx: Context,
    private val owner: LifecycleOwner,
    private val previewView: PreviewView,
    private val hub: FrameHub,
) : MicroscopeBackend {

    /** One selectable camera: a logical camera, or a physical lens behind it. */
    data class Cam(
        val id: String,             // "0" or "0/2" (logical/physical)
        val logicalId: String,
        val physicalId: String?,
        val name: String,
        val minFocusDiopters: Float,
        val focusCalibrated: Boolean,
        val manualFocus: Boolean,
        val manualExposure: Boolean,
        val chars: CameraCharacteristics,
        val equivMm: Double,
    )

    private val main = Handler(Looper.getMainLooper())
    private val prefs = ctx.getSharedPreferences("microscope", Context.MODE_PRIVATE)
    private val analysisExec = Executors.newSingleThreadExecutor { r -> Thread(r, "mscope-analysis") }
    private val captureExec = Executors.newSingleThreadExecutor()
    // One JPEG takes about 70 ms at 1080p on a 2018 phone, so three are made side by side.
    private val encoders = java.util.concurrent.ArrayBlockingQueue<YuvJpeg>(3).apply { repeat(3) { add(YuvJpeg()) } }
    private val jpegExec = Executors.newFixedThreadPool(3) { r -> Thread(r, "mscope-jpeg") }
    private val publishLock = Any()
    private var lastPublished = 0L

    /** Copies the frame and compresses it in the background. False when all encoders are busy. */
    private fun publishJpeg(img: ImageProxy, crop: android.graphics.Rect, quality: Int, timeMs: Long): Boolean {
        val e = encoders.poll() ?: return false
        try { e.load(img) } catch (x: Exception) { encoders.add(e); throw x }
        jpegExec.execute {
            try {
                val jpeg = e.compress(crop, quality)
                synchronized(publishLock) {     // they can finish out of order; never go back in time
                    if (timeMs > lastPublished || timeMs < lastPublished - 5000) { lastPublished = timeMs; hub.publish(jpeg, crop.width(), crop.height(), timeMs) }
                }
            } catch (x: Exception) { Log.w(TAG, "jpeg: $x") } finally { encoders.add(e) }
        }
        return true
    }
    private var lastSideJpeg = 0L
    private val video = VideoEncoder { d, key, w, h, t -> hub.publishVideo(d, key, w, h, t) }
    private var videoFailed = 0

    /** Quality in use. With autoQ on it drops below the chosen "q" when the Wi-Fi can't keep up. */
    @Volatile private var qNow = 65.0
    private var goodSeconds = 0
    private var lastQChange = 0L
    private var lastLinkCheck = 0L

    /** Lowers quality quickly when frames take too long to arrive, raises it slowly. Same rules as the iPhone app. */
    private fun adaptQuality(now: Long) {
        if (now - lastLinkCheck < 1000) return
        lastLinkCheck = now
        val chosen = s("q").asDouble(65.0)
        val ms = hub.linkMs()
        if (!s("autoQ").asBool() || ms <= 0) { qNow = if (s("autoQ").asBool()) minOf(qNow, chosen) else chosen; return }
        val isVideo = hub.videoViewers.get() > 0
        if (ms > (if (isVideo) 350 else 130)) {
            goodSeconds = 0
            if (now - lastQChange >= 2000) { qNow = minOf(qNow, maxOf(minOf(if (isVideo) 50.0 else 30.0, chosen), qNow - (if (ms > 300) 20 else 10))); lastQChange = now }
        } else if (ms < (if (isVideo) 200 else 80)) {
            if (++goodSeconds >= (if (isVideo) 2 else 8)) { goodSeconds = 0; qNow = minOf(chosen, qNow + 5) }
        } else goodSeconds = 0
    }

    private var provider: ProcessCameraProvider? = null
    private var camera: Camera? = null
    private var imageAnalysis: ImageAnalysis? = null
    private var imageCapture: ImageCapture? = null
    var cameras: List<Cam> = emptyList(); private set

    /** Called after settings or the camera change, so the server can push state. */
    var onChanged: () -> Unit = {}
    /** Called on the main thread with stream fps, for the on-phone status line. */
    var onStats: (String) -> Unit = {}

    // ------------------------------------------------------------ settings
    val settings: MutableMap<String, Any?> = ConcurrentHashMap<String, Any?>().apply {
        putAll(mapOf(
            "camera" to "", "res" to "1080", "q" to 65, "fps" to 24,
            "focusMode" to "auto", "focus" to 0.5,
            "aeMode" to "auto", "ev" to 0, "aeLock" to false, "iso" to 100, "shutterUs" to 10000,
            "awb" to "auto", "torch" to false, "zoom" to 1.0, "fixedFps" to true, "autoQ" to true,
            "crop" to 1, "cx" to 0.5, "cy" to 0.5,
            "wbR" to 0.0, "wbB" to 0.0, "wbM" to "", "nr" to (if (NR_OFF_BREAKS_FOCUS) "fast" else "off"), "edge" to "off", "ois" to false,
        ))
        prefs.getString("settings", null)?.let { saved ->
            try { for ((k, v) in Json.parseObject(saved)) if (containsKey(k) && v != null) put(k, v) } catch (_: Exception) {}
        }
        if (NR_OFF_BREAKS_FOCUS && get("nr") == "off") put("nr", "fast")
    }
    private fun save() = prefs.edit().putString("settings", Json.stringify(HashMap(settings))).apply()
    private fun s(k: String) = settings[k]

    // Live values from the capture results (for the viewer's readout and "AF then lock").
    @Volatile private var liveIso = 0
    @Volatile private var liveExposureNs = 0L
    @Volatile private var liveFocusDiopters = 0f
    @Volatile private var liveGains: android.hardware.camera2.params.RggbChannelVector? = null
    @Volatile private var liveMatrix: android.hardware.camera2.params.ColorSpaceTransform? = null
    @Volatile private var streamW = 0
    @Volatile private var streamH = 0
    @Volatile private var cropNorm = doubleArrayOf(0.0, 0.0, 1.0, 1.0)
    @Volatile private var rotation = 0
    @Volatile private var measuredFps = 0.0
    private var lastEncode = 0L
    private var fpsCount = 0
    private var fpsT0 = System.currentTimeMillis()

    private val photos = object : LinkedHashMap<String, ByteArray>() {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, ByteArray>?) = size > 6
    }

    // --------------------------------------------------------------- setup
    fun start() {
        qNow = s("q").asDouble(65.0)
        val f = ProcessCameraProvider.getInstance(ctx)
        f.addListener({
            provider = f.get()
            cameras = enumerateCameras()
            val wanted = s("camera").asStr()
            if (cameras.none { it.id == wanted }) settings["camera"] = defaultCameraId()
            bind()
        }, ContextCompat.getMainExecutor(ctx))
    }

    fun stop() {
        provider?.unbindAll()
        analysisExec.execute { video.stop() }
        analysisExec.shutdown()
        jpegExec.shutdown()
        captureExec.shutdown()
    }

    private fun enumerateCameras(): List<Cam> {
        val mgr = ctx.getSystemService(Context.CAMERA_SERVICE) as CameraManager
        val list = ArrayList<Cam>()
        val p = provider ?: return list
        for (info in p.availableCameraInfos) {
            val logicalId = try { Camera2CameraInfo.from(info).cameraId } catch (e: Exception) { continue }
            val chars = mgr.getCameraCharacteristics(logicalId)
            val facing = chars.get(CameraCharacteristics.LENS_FACING)
            if (facing == CameraCharacteristics.LENS_FACING_FRONT) continue // a stand looks down with the back cameras
            list.add(describe(logicalId, null, chars))
            // Physical lenses behind a logical multi-camera (e.g. the ultrawide).
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                val caps = chars.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES) ?: intArrayOf()
                if (caps.contains(CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_LOGICAL_MULTI_CAMERA)) {
                    for (phys in chars.physicalCameraIds) {
                        try { list.add(describe(logicalId, phys, mgr.getCameraCharacteristics(phys))) } catch (_: Exception) {}
                    }
                }
            }
        }
        // Mark the closest-focusing lens; on a stand that is usually the one you want.
        val best = list.filter { it.manualFocus }.maxByOrNull { it.minFocusDiopters }
        return list.map { if (it == best && list.size > 1) it.copy(name = it.name + " · closest focus") else it }
    }

    private fun describe(logicalId: String, physId: String?, chars: CameraCharacteristics): Cam {
        val minD = chars.get(CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE) ?: 0f
        val calib = chars.get(CameraCharacteristics.LENS_INFO_FOCUS_DISTANCE_CALIBRATION) ?: 0
        val caps = chars.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES) ?: intArrayOf()
        val manualSensor = caps.contains(CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_MANUAL_SENSOR)
        val focal = chars.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)?.firstOrNull() ?: 0f
        val phys = chars.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE)
        val equiv = if (phys != null && focal > 0) focal * 43.27 / hypot(phys.width.toDouble(), phys.height.toDouble()) else 0.0
        val pixels = chars.get(CameraCharacteristics.SENSOR_INFO_PIXEL_ARRAY_SIZE)
        val mp = if (pixels != null) (pixels.width.toLong() * pixels.height / 1e6).roundToInt() else 0
        val calibrated = calib != CameraMetadata.LENS_INFO_FOCUS_DISTANCE_CALIBRATION_UNCALIBRATED
        val parts = ArrayList<String>()
        parts.add(if (physId == null) (if (logicalId == "0") "Main camera" else "Camera $logicalId") else "Lens $physId (via $logicalId)")
        if (equiv > 0) parts.add("${equiv.roundToInt()}mm")
        if (mp > 0) parts.add("${mp}MP")
        if (minD > 0) parts.add(if (calibrated) "focus from ${(100 / minD).roundToInt()} cm" else "manual focus")
        else parts.add("fixed focus")
        return Cam(
            id = if (physId == null) logicalId else "$logicalId/$physId",
            logicalId = logicalId, physicalId = physId, name = parts.joinToString(" · "),
            minFocusDiopters = minD, focusCalibrated = calibrated,
            manualFocus = minD > 0,
            manualExposure = manualSensor, chars = chars, equivMm = equiv,
        )
    }

    private fun defaultCameraId(): String {
        // Main back camera (logical id "0" on nearly every phone); it focuses close and has the best sensor.
        return cameras.firstOrNull { it.physicalId == null }?.id ?: cameras.firstOrNull()?.id ?: "0"
    }

    // ------------------------------------------------- resting and recovering
    /** True while the camera is off because nobody is watching. A phone on a stand would otherwise cook all day. */
    @Volatile var resting = false; private set
    @Volatile private var lastFrameAt = System.currentTimeMillis()
    /** Set by the activity: Android stops the camera of an app that isn't in front. */
    @Volatile var inFront = false
        set(v) { field = v; lastFrameAt = System.currentTimeMillis() }
    /** Frame rate limit while the phone is hot; 60 means no limit. */
    @Volatile private var coolFps = 60.0

    fun wake() {
        if (!resting) return
        resting = false; lastFrameAt = System.currentTimeMillis()
        bind()
    }

    fun rest() {
        if (resting) return
        resting = true
        analysisExec.execute { video.stop() }
        provider?.unbindAll(); camera = null
        onChanged()
    }

    /** What was going on the last time frames stopped; part of the state, so it can be read without a cable. */
    @Volatile private var stall = ""
    private var lastRestartAt = 0L
    @Volatile private var lastResultAt = 0L
    private fun describeStall(now: Long): String {
        val stacks = Thread.getAllStackTraces().filter { (t, _) -> t.name.startsWith("mscope") || t.name.startsWith("CameraX") }
            .map { (t, st) -> t.name + "/" + t.state + ": " + st.take(6).joinToString(" < ") { it.className.substringAfterLast('.') + "." + it.methodName + ":" + it.lineNumber } }
        return "at ${java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.US).format(now)}, camera results ${now - lastResultAt} ms ago, video viewers ${hub.videoViewers.get()}/${hub.viewers.get()}, focusing $focusing\n" + stacks.joinToString("\n")
    }

    /** Once a second, on the main thread. */
    fun tick() {
        if (provider == null) return
        val now = System.currentTimeMillis()
        val temp = (phoneStatus()["tempC"] as? Double) ?: 0.0
        coolFps = when { temp >= 46 -> 8.0; temp >= 43 -> 15.0; temp < 41.5 -> 60.0; else -> coolFps }
        if (!resting && hub.viewers.get() == 0 && now - hub.wantedAt > REST_AFTER_MS) {
            rest()
        } else if (!resting && inFront && now - lastFrameAt > 4_000 && now - lastRestartAt > 9_000) {
            // The camera went quiet (another app took it, or the driver hung): start it again.
            stall = describeStall(now)
            Log.w(TAG, "no frames for 4 s, restarting the camera. $stall")
            lastRestartAt = now
            provider?.unbindAll(); camera = null
            main.postDelayed({ if (!resting && camera == null) bind() }, 700)   // a moment to close properly
        }
    }

    private fun currentCam(): Cam? = cameras.firstOrNull { it.id == s("camera") }

    // -------------------------------------------------------------- binding
    private fun bind() {
        if (resting) return
        val p = provider ?: return
        val cam = currentCam() ?: return
        p.unbindAll()
        camera = null

        val selector = CameraSelector.Builder().addCameraFilter { infos ->
            infos.filter { Camera2CameraInfo.from(it).cameraId == cam.logicalId }
        }.build()

        val captureCallback = object : CameraCaptureSession.CaptureCallback() {
            override fun onCaptureCompleted(session: CameraCaptureSession, request: CaptureRequest, result: TotalCaptureResult) {
                lastResultAt = System.currentTimeMillis()
                result.get(CaptureResult.SENSOR_SENSITIVITY)?.let { liveIso = it }
                result.get(CaptureResult.SENSOR_EXPOSURE_TIME)?.let { liveExposureNs = it }
                result.get(CaptureResult.COLOR_CORRECTION_GAINS)?.let { liveGains = it }
                result.get(CaptureResult.COLOR_CORRECTION_TRANSFORM)?.let { liveMatrix = it }
                result.get(CaptureResult.LENS_FOCUS_DISTANCE)?.let { liveFocusDiopters = it; if (focusing) result.get(CaptureResult.SENSOR_TIMESTAMP)?.let { t -> lensAt[t] = it } }
            }
        }

        val previewB = Preview.Builder()
        val analysisB = ImageAnalysis.Builder()
            .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
            .setOutputImageFormat(ImageAnalysis.OUTPUT_IMAGE_FORMAT_YUV_420_888)
            .setResolutionSelector(resolutionFor(s("res").asStr()))
        val captureB = ImageCapture.Builder()
            .setCaptureMode(ImageCapture.CAPTURE_MODE_MAXIMIZE_QUALITY)
            .setJpegQuality(95)
            .setResolutionSelector(ResolutionSelector.Builder()
                .setAspectRatioStrategy(AspectRatioStrategy.RATIO_4_3_FALLBACK_AUTO_STRATEGY)
                .setResolutionStrategy(ResolutionStrategy.HIGHEST_AVAILABLE_STRATEGY).build())
        Camera2Interop.Extender(analysisB).setSessionCaptureCallback(captureCallback)
        if (cam.physicalId != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            Camera2Interop.Extender(previewB).setPhysicalCameraId(cam.physicalId)
            Camera2Interop.Extender(analysisB).setPhysicalCameraId(cam.physicalId)
            Camera2Interop.Extender(captureB).setPhysicalCameraId(cam.physicalId)
        }
        val preview = previewB.build().also { it.setSurfaceProvider(previewView.surfaceProvider) }
        val analysis = analysisB.build().also { it.setAnalyzer(analysisExec, ::analyze) }
        val capture = captureB.build()
        imageAnalysis = analysis
        imageCapture = capture

        camera = try {
            p.bindToLifecycle(owner, selector, preview, analysis, capture)
        } catch (e: Exception) {
            Log.w(TAG, "3 use cases failed on ${cam.id}, retrying without stills: $e")
            // Some lenses can't run three streams; streaming matters more than stills.
            imageCapture = null
            try { p.bindToLifecycle(owner, selector, preview, analysis) } catch (e2: Exception) {
                Log.e(TAG, "bind failed: $e2"); null
            }
        }
        if (camera == null && cam.physicalId != null) {
            // This phone won't stream that lens on its own: go back to its logical camera.
            Log.w(TAG, "lens ${cam.id} can't stream; using camera ${cam.logicalId}")
            settings["camera"] = cam.logicalId
            save()
            bind()
            return
        }
        applyAll()
        onChanged()
    }

    private fun resolutionFor(res: String): ResolutionSelector {
        val b = ResolutionSelector.Builder()
        if (res == "max") {
            b.setAspectRatioStrategy(AspectRatioStrategy.RATIO_4_3_FALLBACK_AUTO_STRATEGY)
            b.setResolutionStrategy(ResolutionStrategy.HIGHEST_AVAILABLE_STRATEGY)
            // Large YUV streams are often hidden unless high-resolution output is allowed.
            b.setAllowedResolutionMode(ResolutionSelector.PREFER_HIGHER_RESOLUTION_OVER_CAPTURE_RATE)
        } else {
            val h = res.toIntOrNull() ?: 1080
            val size = if (h == 480) Size(640, 480) else Size(h * 16 / 9, h)
            b.setAspectRatioStrategy(if (h == 480) AspectRatioStrategy.RATIO_4_3_FALLBACK_AUTO_STRATEGY else AspectRatioStrategy.RATIO_16_9_FALLBACK_AUTO_STRATEGY)
            b.setResolutionStrategy(ResolutionStrategy(size, ResolutionStrategy.FALLBACK_RULE_CLOSEST_HIGHER_THEN_LOWER))
        }
        return b.build()
    }

    // ------------------------------------------------------------- streaming
    private fun analyze(img: ImageProxy) {
        try {
            val now = System.currentTimeMillis()
            lastFrameAt = now
            watchFocus(img, now)
            val fpsCap = minOf(s("fps").asDouble(24.0).coerceIn(1.0, 60.0), coolFps)
            // Without viewers, encode one frame a second so /snapshot.jpg stays fresh.
            val interval = if (hub.viewers.get() > 0) 1000.0 / fpsCap else 1000.0
            if (now - lastEncode < interval - 3) return
            adaptQuality(now)
            val isVideo = hub.videoViewers.get() > 0 && videoFailed < 3
            if (!isVideo && hub.videoViewers.get() == 0) { video.stop(); videoFailed = 0 }
            if (isVideo && !hub.videoReady()) return     // link busy: skip before encoding
            // Step by whole intervals so a 30 fps camera and a 24 fps limit average out right.
            lastEncode = if (now - lastEncode > 2 * interval) now else lastEncode + interval.toLong()
            rotation = img.imageInfo.rotationDegrees
            val dz = ownZoom(); val part = s("crop").asDouble(1.0).coerceIn(1.0, 8.0)
            val crop = YuvJpeg.cropRect(img.width, img.height, part * dz, 0.5 + (s("cx").asDouble(0.5) - 0.5) / dz, 0.5 + (s("cy").asDouble(0.5) - 0.5) / dz)
            // Whole blocks only, which every video encoder takes; also keeps it from restarting at each step of a zoom.
            if (dz > 1) { crop.right = crop.left + (crop.width() and -32).coerceAtLeast(32); crop.bottom = crop.top + (crop.height() and -16).coerceAtLeast(16) }
            // Where the sent picture lies in the zoomed view. The app's own share of the zoom isn't a crop to the viewer.
            cropNorm = if (part <= 1) doubleArrayOf(0.0, 0.0, 1.0, 1.0) else doubleArrayOf((crop.left.toDouble() / img.width - 0.5) * dz + 0.5, (crop.top.toDouble() / img.height - 0.5) * dz + 0.5,
                crop.width() * dz / img.width, crop.height() * dz / img.height)
            fullW = img.width
            streamW = crop.width(); streamH = crop.height()
            // Time of exposure, on the wall clock the viewer compares against.
            val age = (android.os.SystemClock.elapsedRealtimeNanos() - img.imageInfo.timestamp) / 1_000_000
            val frameTime = if (age in 0..2000) now - age else now
            if (isVideo) {
                val rate = (12_000_000 * qNow / 65 * Math.pow(streamW * streamH / 2_073_600.0, 0.75)).toInt().coerceAtLeast(1_000_000)
                try {
                    video.encode(img, crop, frameTime, rate, fpsCap.toInt(), hub.needKey.getAndSet(false))
                } catch (e: Exception) { Log.w(TAG, "h264: $e"); videoFailed++; video.stop(); hub.needKey.set(true) }
                // Other viewers and /snapshot.jpg still need JPEGs; make a few on the side.
                val gap = if (hub.viewers.get() > hub.videoViewers.get()) 80 else 1000
                if (now - lastSideJpeg >= gap && publishJpeg(img, crop, 65, frameTime)) lastSideJpeg = now
            } else if (!publishJpeg(img, crop, (qNow.toInt() + if (dz > 1.5) 20 else 0).coerceIn(25, 95), frameTime)) return   // a small picture that gets enlarged: spend a little more on it
            fpsCount++
            if (now - fpsT0 >= 1000) {
                measuredFps = fpsCount * 1000.0 / (now - fpsT0); fpsCount = 0; fpsT0 = now
                val stats = "${streamW}×${streamH} · ${"%.0f".format(measuredFps)} fps · ${hub.viewers.get()} viewer(s)"
                main.post { onStats(stats) }
            }
        } catch (e: Exception) {
            Log.w(TAG, "analyze: $e")
        } finally {
            img.close()
        }
    }

    // ------------------------------------------------------------------ zoom
    // Above about 5x the OnePlus 6T's camera stops within seconds and stays stuck for half a minute (measured: 7.2x froze
    // every time, 2.4x and 4.3x never). Past one sensor dot per picture dot the camera only enlarges anyway, so there the
    // app cuts out the middle of the picture itself: the same detail, less to send, and no freeze.
    @Volatile private var fullW = 0
    private fun cameraZoom(): Double {
        val z = s("zoom").asDouble(1.0)
        if (!HIGH_ZOOM_FREEZES) return z
        val sensor = currentCam()?.chars?.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE)?.width() ?: return minOf(z, 2.0)
        val w = imageAnalysis?.resolutionInfo?.resolution?.let { maxOf(it.width, it.height) } ?: 1920
        return minOf(z, (sensor.toDouble() / w).coerceIn(1.0, 4.0))
    }
    /** The part of the zoom the app does. 1 = none. */
    private fun ownZoom() = (s("zoom").asDouble(1.0) / cameraZoom()).coerceAtLeast(1.0)

    // -------------------------------------------------------------- controls
    private fun applyAll() {
        val cam = camera ?: return
        val c = currentCam() ?: return
        cam.cameraControl.enableTorch(s("torch").asBool())
        val zr = cam.cameraInfo.zoomState.value
        val z = cameraZoom().toFloat()
        if (zr != null) cam.cameraControl.setZoomRatio(z.coerceIn(zr.minZoomRatio, zr.maxZoomRatio))
        val evRange = cam.cameraInfo.exposureState.exposureCompensationRange
        if (cam.cameraInfo.exposureState.isExposureCompensationSupported)
            cam.cameraControl.setExposureCompensationIndex(s("ev").asDouble(0.0).toInt().coerceIn(evRange.lower, evRange.upper))
        applyRequestOptions(cam, c)
    }

    /** [applied] runs once the camera has produced a frame with these settings. */
    private fun applyRequestOptions(cam: Camera, c: Cam, applied: (() -> Unit)? = null) {
        val b = CaptureRequestOptions.Builder()
        val ch = c.chars
        // Focus: AF off + fixed lens distance. Diopters: 0 = infinity, min = closest.
        if (s("focusMode") == "manual" && c.manualFocus) {
            b.setCaptureRequestOption(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_OFF)
            b.setCaptureRequestOption(CaptureRequest.LENS_FOCUS_DISTANCE, (s("focus").asDouble(0.5) * c.minFocusDiopters).toFloat())
        } else if (c.manualFocus) held?.let {
            b.setCaptureRequestOption(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_OFF)
            b.setCaptureRequestOption(CaptureRequest.LENS_FOCUS_DISTANCE, (it * c.minFocusDiopters).toFloat())
        }
        // Exposure
        if (s("aeMode") == "manual" && c.manualExposure) {
            val isoR = ch.get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE)
            val expR = ch.get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE)
            var iso = s("iso").asDouble(100.0).toInt()
            var expNs = (s("shutterUs").asDouble(10000.0) * 1000).toLong()
            if (isoR != null) iso = iso.coerceIn(isoR.lower, isoR.upper)
            if (expR != null) expNs = expNs.coerceIn(expR.lower, expR.upper)
            b.setCaptureRequestOption(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_OFF)
            b.setCaptureRequestOption(CaptureRequest.SENSOR_SENSITIVITY, iso)
            b.setCaptureRequestOption(CaptureRequest.SENSOR_EXPOSURE_TIME, expNs)
            b.setCaptureRequestOption(CaptureRequest.SENSOR_FRAME_DURATION, maxOf(expNs, 33_333_333L))
        } else if (s("aeLock").asBool()) {
            b.setCaptureRequestOption(CaptureRequest.CONTROL_AE_LOCK, true)
        }
        // Steady frame rate: stops auto exposure from slowing the camera down in dim light.
        val target = s("fps").asDouble(24.0).toInt()
        fpsRange(ch, target, s("fixedFps").asBool())?.let { b.setCaptureRequestOption(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, it) }
        // White balance
        when (s("awb").asStr("auto")) {
            "lock" -> b.setCaptureRequestOption(CaptureRequest.CONTROL_AWB_LOCK, true)
            "custom" -> customWhite()?.let { (gains, matrix) ->
                b.setCaptureRequestOption(CaptureRequest.CONTROL_AWB_MODE, CaptureRequest.CONTROL_AWB_MODE_OFF)
                b.setCaptureRequestOption(CaptureRequest.COLOR_CORRECTION_MODE, CaptureRequest.COLOR_CORRECTION_MODE_TRANSFORM_MATRIX)
                b.setCaptureRequestOption(CaptureRequest.COLOR_CORRECTION_GAINS, gains)
                b.setCaptureRequestOption(CaptureRequest.COLOR_CORRECTION_TRANSFORM, matrix)
            }
            "daylight" -> b.setCaptureRequestOption(CaptureRequest.CONTROL_AWB_MODE, CaptureRequest.CONTROL_AWB_MODE_DAYLIGHT)
            "cloudy" -> b.setCaptureRequestOption(CaptureRequest.CONTROL_AWB_MODE, CaptureRequest.CONTROL_AWB_MODE_CLOUDY_DAYLIGHT)
            "shade" -> b.setCaptureRequestOption(CaptureRequest.CONTROL_AWB_MODE, CaptureRequest.CONTROL_AWB_MODE_SHADE)
            "incandescent" -> b.setCaptureRequestOption(CaptureRequest.CONTROL_AWB_MODE, CaptureRequest.CONTROL_AWB_MODE_INCANDESCENT)
            "fluorescent" -> b.setCaptureRequestOption(CaptureRequest.CONTROL_AWB_MODE, CaptureRequest.CONTROL_AWB_MODE_FLUORESCENT)
        }
        // ISP: noise reduction, sharpening, stabilisation
        modeValue(s("nr").asStr(), NR_MODES)?.let { m ->
            if ((ch.get(CameraCharacteristics.NOISE_REDUCTION_AVAILABLE_NOISE_REDUCTION_MODES) ?: intArrayOf()).contains(m))
                b.setCaptureRequestOption(CaptureRequest.NOISE_REDUCTION_MODE, m)
        }
        modeValue(s("edge").asStr(), EDGE_MODES)?.let { m ->
            if ((ch.get(CameraCharacteristics.EDGE_AVAILABLE_EDGE_MODES) ?: intArrayOf()).contains(m))
                b.setCaptureRequestOption(CaptureRequest.EDGE_MODE, m)
        }
        if (hasOis(ch)) b.setCaptureRequestOption(CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE,
            if (s("ois").asBool()) CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE_ON else CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE_OFF)
        b.setCaptureRequestOption(CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE, CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_OFF)
        val f = Camera2CameraControl.from(cam.cameraControl).setCaptureRequestOptions(b.build())
        if (applied != null) f.addListener({ applied() }, { it.run() })
    }

    /** The camera's own range nearest above the wanted rate; steady ones have the highest lower end. */
    private fun fpsRange(ch: CameraCharacteristics, fps: Int, steady: Boolean): android.util.Range<Int>? {
        val all = (ch.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES) ?: return null).toList()
        val top = all.filter { it.upper >= fps }.minOfOrNull { it.upper } ?: all.maxOf { it.upper }
        val fit = all.filter { it.upper == top }
        return if (steady) fit.maxByOrNull { it.lower } else fit.minByOrNull { it.lower }
    }

    // ------------------------------------------------------- "Pick white"
    /** Red and blue strength against green, with the colour matrix the camera was using, as picked by the owner. */
    private fun customWhite(): Pair<android.hardware.camera2.params.RggbChannelVector, android.hardware.camera2.params.ColorSpaceTransform>? {
        val r = s("wbR").asDouble(0.0).toFloat(); val b = s("wbB").asDouble(0.0).toFloat()
        val m = s("wbM").asStr().split(",").mapNotNull { it.toIntOrNull() }
        if (r <= 0 || b <= 0 || m.size != 18) return null
        val up = 1f / minOf(1f, r, b)       // cameras don't accept a gain below 1
        return android.hardware.camera2.params.RggbChannelVector((r * up).coerceAtMost(8f), up, up, (b * up).coerceAtMost(8f)) to
            android.hardware.camera2.params.ColorSpaceTransform(m.toIntArray())
    }

    /** Makes the spot at (x, y) of the picture grey, by looking and correcting a few times. */
    private fun pickWhite(x: Double, y: Double, reply: (Map<String, Any?>) -> Unit) {
        val gains = liveGains; val matrix = liveMatrix
        if (gains == null || matrix == null) { reply(mapOf("t" to "error", "msg" to "this camera doesn't report its colours")); return }
        val m = IntArray(18); matrix.copyElements(m, 0)
        settings["wbM"] = m.joinToString(",")
        var r = (gains.red / gains.greenEven).toDouble(); var b = (gains.blue / gains.greenEven).toDouble()
        for (round in 0 until 5) {
            val c = spotColour(x, y) ?: break
            if (round == 0 && (c.max() > 0.96 || c.max() < 0.02)) {
                reply(mapOf("t" to "error", "msg" to "That spot is too ${if (c.max() > 0.96) "bright" else "dark"}. Pick a grey or white area that isn't glowing.")); return
            }
            val fr = c[1] / maxOf(c[0], 0.004); val fb = c[1] / maxOf(c[2], 0.004)
            if (Math.abs(fr - 1) < 0.02 && Math.abs(fb - 1) < 0.02) break
            // Colours are mixed after the gains, so go most of the way and look again.
            r = (r * Math.pow(fr.coerceIn(0.4, 2.5), 0.8)).coerceIn(0.3, 6.0); b = (b * Math.pow(fb.coerceIn(0.4, 2.5), 0.8)).coerceIn(0.3, 6.0)
            settings["wbR"] = r; settings["wbB"] = b; settings["awb"] = "custom"
            main.post { applyAll() }
            Thread.sleep(700)
        }
        save(); main.post { onChanged() }
        reply(mapOf("t" to "info", "msg" to "Colours set from that spot. To undo: White balance > Auto."))
    }

    /** Average of a small patch of the newest frame, as linear light 0..1. */
    private fun spotColour(x: Double, y: Double): DoubleArray? {
        val f = hub.latest ?: return null
        val bmp = android.graphics.BitmapFactory.decodeByteArray(f.jpeg, 0, f.jpeg.size) ?: return null
        val n = maxOf(6, bmp.width / 80); val px = (x * bmp.width).toInt(); val py = (y * bmp.height).toInt()
        val sum = DoubleArray(3); var k = 0
        for (j in py - n / 2 until py + n / 2) for (i in px - n / 2 until px + n / 2) if (i in 0 until bmp.width && j in 0 until bmp.height) {
            val c = bmp.getPixel(i, j)
            for (q in 0..2) sum[q] += Math.pow(((c shr (16 - 8 * q)) and 255) / 255.0, 2.2)
            k++
        }
        return if (k == 0) null else DoubleArray(3) { sum[it] / k }
    }

    private fun hasOis(ch: CameraCharacteristics) =
        (ch.get(CameraCharacteristics.LENS_INFO_AVAILABLE_OPTICAL_STABILIZATION) ?: intArrayOf())
            .contains(CameraMetadata.LENS_OPTICAL_STABILIZATION_MODE_ON)

    private fun modeValue(name: String, table: Map<String, Int>) = table[name]

    // ---------------------------------------------------- MicroscopeBackend
    override fun set(key: String, value: Any?) {
        require(settings.containsKey(key)) { "unknown setting '$key'" }
        val v: Any = when (key) {
            "camera", "res", "focusMode", "aeMode", "awb", "nr", "edge", "wbM" -> value.asStr()
            "torch", "aeLock", "ois", "fixedFps", "autoQ" -> value.asBool()
            "q", "fps", "ev", "iso", "shutterUs", "crop" -> value.asDouble().roundToInt()
            else -> value.asDouble()
        }
        require(!(key == "nr" && v == "off" && NR_OFF_BREAKS_FOCUS)) { "turning denoise off breaks autofocus on this phone" }
        settings[key] = v
        if (focusing && (key == "focus" || (key == "focusMode" && v == "manual"))) handsOn = true
        save()
        main.post {
            when (key) {
                "camera", "res" -> { if (key == "camera") held = null; bind() }
                // Pressing Auto means "focus now", starting from wherever the lens is.
                "focusMode" -> { if (v == "auto") { focusX = 0.5; focusY = 0.5; if (held == null) held = s("focus").asDouble(0.5); sweep(false) {} } else { held = null; applyAll() } }
                "crop", "cx", "cy" -> {}            // read per frame
                "q", "autoQ" -> qNow = s("q").asDouble(65.0)
                else -> applyAll()
            }
            onChanged()
        }
    }

    override fun command(msg: Map<String, Any?>, reply: (Map<String, Any?>) -> Unit) {
        when (msg["c"]) {
            "capture" -> main.post { capture(reply) }
            "white" -> captureExec.execute { try { pickWhite(msg["x"].asDouble(0.5), msg["y"].asDouble(0.5), reply) } catch (e: Exception) { reply(mapOf("t" to "error", "msg" to "white: ${e.message}")) } }
            "read" -> {
                val jpeg = hub.latest?.jpeg ?: throw IllegalStateException("no picture yet")
                val x = msg["x"].asDouble(0.0); val y = msg["y"].asDouble(0.0); val w = msg["w"].asDouble(1.0); val h = msg["h"].asDouble(1.0)
                captureExec.execute {
                    try {
                        reply(mapOf("t" to "read", "items" to ChipReader.read(jpeg, x, y, w, h).map {
                            mapOf("text" to it.text, "kind" to it.kind, "conf" to it.confidence, "x" to x + it.box.left * w, "y" to y + it.box.top * h,
                                "w" to it.box.width() * w, "h" to it.box.height() * h)
                        }))
                    } catch (e: Exception) { reply(mapOf("t" to "error", "msg" to "reading: ${e.message}")) }
                }
            }
            "af" -> main.post { focusAt(msg["x"].asDouble(0.5), msg["y"].asDouble(0.5), lockAfter = false, reply) }
            "afLock" -> main.post { focusAt(msg["x"].asDouble(0.5), msg["y"].asDouble(0.5), lockAfter = true, reply) }
            else -> throw IllegalArgumentException("unknown command")
        }
    }

    // ------------------------------------------------------------- focus
    // The 6T's own autofocus found a board 16 cm away one time in six. This one moves the lens through its
    // range, measures how crisp the picture really is at each stop, and goes back to the best.
    private val focusExec = Executors.newSingleThreadExecutor { r -> Thread(r, "mscope-focus") }
    /** Lens position (0..1) held by our autofocus while the mode is "auto"; null = the phone's own autofocus. */
    @Volatile private var held: Double? = null
    @Volatile private var focusing = false
    /** Set when the user moves the focus by hand during a sweep; the sweep then stops and changes nothing. */
    @Volatile private var handsOn = false
    @Volatile private var focusX = 0.5
    @Volatile private var focusY = 0.5
    // Filled while the lens sweeps: crispness and true lens position of each frame, by the frame's timestamp.
    private val crispAt = ConcurrentHashMap<Long, Double>()
    private val lensAt = ConcurrentHashMap<Long, Float>()
    private var lastCrispAt = 0L
    // Watching for a changed scene, analysis thread only.
    @Volatile private var crispWhenFocused = 0.0
    private val recent = java.util.ArrayDeque<Double>()
    private var lastSweepAt = 0L

    /** Edge strength around the focus point, relative to brightness, ignoring detail finer than the lens can show. */
    private fun measureCrisp(img: ImageProxy): Double {
        val b = img.planes[0].buffer; val stride = img.planes[0].rowStride; val w = img.width; val h = img.height
        val native = (currentCam()?.chars?.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE)?.width() ?: w).toDouble() / w
        val d = (2 * maxOf(1.0, cameraZoom() / native)).roundToInt().coerceIn(2, 16); val dz = ownZoom()
        val bw = (w * 0.4 / dz).toInt(); val bh = (h * 0.4 / dz).toInt()
        val x0 = (((0.5 + (focusX - 0.5) / dz) * w).toInt() - bw / 2).coerceIn(d, w - bw - d - 1); val y0 = (((0.5 + (focusY - 0.5) / dz) * h).toInt() - bh / 2).coerceIn(d, h - bh - d - 1)
        var sum = 0.0; var light = 0L; var n = 0
        val step = maxOf(1, bw / 250)
        var y = y0
        while (y < y0 + bh) {
            var x = x0; val row = y * stride
            while (x < x0 + bw) {
                val gx = (b.get(row + x + d).toInt() and 255) - (b.get(row + x - d).toInt() and 255)
                val gy = (b.get(row + d * stride + x).toInt() and 255) - (b.get(row - d * stride + x).toInt() and 255)
                sum += gx * gx + gy * gy; light += b.get(row + x).toInt() and 255; n++
                x += step
            }
            y += step
        }
        val mean = maxOf(8.0, light.toDouble() / maxOf(1, n))
        return sum / maxOf(1, n) / (mean * mean) * 1000
    }

    /** Called for every camera frame. */
    private fun watchFocus(img: ImageProxy, now: Long) {
        if (focusing) { crispAt[img.imageInfo.timestamp] = measureCrisp(img); return }
        if (s("focusMode") != "auto" || now - lastCrispAt < 400 || (currentCam()?.minFocusDiopters ?: 0f) <= 0f) return
        lastCrispAt = now
        val c = measureCrisp(img)
        recent.addLast(c); if (recent.size > 4) recent.removeFirst()
        if (recent.size < 4) return
        // Refocus only when the picture has changed and settled again, so hands and an iron passing by don't start a hunt.
        val calm = recent.max() < recent.min() * 1.15
        val changed = held == null || c < crispWhenFocused * 0.6 || c > crispWhenFocused * 1.8
        if (calm && changed && now - lastSweepAt > 5000) { focusX = 0.5; focusY = 0.5; sweep(false) {} }
    }

    /**
     * Moves the lens and waits until the camera has done it. Never send a second move before that:
     * a stream of moves without waiting hung the 6T's camera for half a minute.
     */
    private fun lensTo(f: Double) {
        if (handsOn) throw InterruptedException("focus was changed by hand")
        held = f
        val done = java.util.concurrent.CountDownLatch(1)
        main.post { val cam = camera; val c = currentCam(); if (cam != null && c != null) applyRequestOptions(cam, c) { done.countDown() } }
        if (!done.await(1500, java.util.concurrent.TimeUnit.MILLISECONDS)) throw IllegalStateException("the camera is not answering")
    }

    /** Moves the lens in steps from [from] to [to], measuring on the way. Returns (position, crispness) pairs in order. */
    private fun pass(from: Double, to: Double, step: Double): List<Pair<Double, Double>> {
        val a = from.coerceIn(0.0, 1.0); val b = to.coerceIn(0.0, 1.0)
        lensTo(a); Thread.sleep(200)        // get there, and let frames taken on the way drain out
        crispAt.clear(); lensAt.clear()
        val n = Math.ceil((b - a) / step).toInt()
        for (i in 0..n) lensTo(a + (b - a) * i / maxOf(1, n))
        Thread.sleep(200)
        val min = (currentCam()?.minFocusDiopters ?: 1f).toDouble()
        return crispAt.mapNotNull { (t, c) -> lensAt[t]?.let { it / min to c } }.sortedBy { it.first }
    }

    private class Climb(val at: Double, val crisp: Double, val sure: Boolean)

    /**
     * The careful way, for a lens that sticks. The 6T's lens can stay where it is on small or downward moves while the
     * camera reports the new position, so this goes by the picture alone: swing the lens end to end to free it, step
     * upwards past the peak, then do it again and stop on the peak.
     */
    private fun climb(): Climb? {
        fun crispNow(ms: Long): Double { Thread.sleep(ms); crispAt.clear(); Thread.sleep(75); return crispAt.values.toList().ifEmpty { listOf(0.0) }.average() }
        fun free() { lensTo(1.0); Thread.sleep(350); lensTo(0.0); Thread.sleep(400) }
        var top = 0.0; var floor = Double.MAX_VALUE; var topAt = 0.0
        free()
        var p = 0.0
        while (p <= 1.0) {
            lensTo(p); val c = crispNow(20)
            if (c > top) { top = c; topAt = p }
            if (c > 0) floor = minOf(floor, c)
            if (top > floor * 3 && c < top * 0.3 && p > topAt + 0.04) break       // well past a clear peak
            p += 0.02
        }
        if (top < floor * 2) return null        // nothing stands out: too little detail here to focus on
        var at = topAt; var c = 0.0
        for (attempt in 0 until 4) {
            free()
            // Wide, because the same number can put the lens in a different place each time. Bigger steps jump over the peak.
            var best = 0.0; p = maxOf(0.0, topAt - 0.12); val end = minOf(1.0, topAt + 0.12)
            while (p <= end) {
                lensTo(p); at = p; c = crispNow(60)
                if (c > best) best = c
                if (c >= top * 0.92 || (best > top * 0.6 && c < best * 0.75)) break       // on the peak, or just past it
                p += 0.01
            }
            c = crispNow(250)
            if (c >= top * 0.8) break
            top = maxOf(best, top * 0.85)       // the first pass may have caught one lucky frame
        }
        Log.i(TAG, "climb: %.3f crisp %.2f of %.2f, floor %.2f".format(at, c, top, floor))
        return Climb(at, c, c > top * 0.7)
    }

    /** Finds the sharpest lens position. [lock] keeps it there for good; otherwise it is kept until the scene changes. */
    private fun sweep(lock: Boolean, done: (String) -> Unit) {
        if (focusing) { done("Already focusing"); return }
        focusing = true; handsOn = false
        focusExec.execute {
            try {
                val t0 = System.currentTimeMillis()
                fun covered(p: List<Pair<Double, Double>>, span: Double) = p.size > 6 && p.last().first - p.first().first > span * 0.6
                /** A pass where the lens really moved; some requests get lost when the phone is busy, so go slower the second time. */
                fun solid(a: Double, b: Double, step: Double): List<Pair<Double, Double>> {
                    var r = pass(a, b, step)
                    if (!covered(r, minOf(1.0, b) - maxOf(0.0, a))) r = pass(a, b, step / 2)
                    return r
                }
                /** Balance point of everything near the top: steadier than the single best frame. */
                fun peak(p: List<Pair<Double, Double>>): Double {
                    val top = p.maxOf { it.second }; val cut = p.minOf { it.second }.let { it + (top - it) * 0.7 }
                    // Only the hump the top belongs to: averaging two humps would land in the blur between them.
                    val i = p.indexOfFirst { it.second == top }
                    val near = p.subList(0, i).takeLastWhile { it.second >= cut } + p.subList(i, p.size).takeWhile { it.second >= cut }
                    return near.sumOf { it.first * (it.second - cut + 1e-9) } / near.sumOf { it.second - cut + 1e-9 }
                }
                /** Goes there and says how crisp it really is. */
                fun settle(f: Double): Double {
                    lensTo(f); Thread.sleep(300); crispAt.clear(); Thread.sleep(170)
                    return crispAt.values.toList().ifEmpty { listOf(0.0) }.average()
                }
                // Near the last position first. Believe it only when it is a whole hump, blurry on both sides, and the
                // picture stays that crisp after stopping there. Anything else may be a stuck lens: do it the careful way.
                var f = held ?: s("focus").asDouble(0.5); var c = 0.0; var sure = false
                held?.let { h ->
                    val near = solid(h - 0.08, h + 0.08, 0.016)
                    val top = near.maxOfOrNull { it.second } ?: 0.0
                    if (near.size > 4 && near.first().second < top * 0.5 && near.last().second < top * 0.5) {
                        f = peak(near); c = settle(f); sure = c > top * 0.8
                    }
                }
                if (!sure) {
                    val g = climb()
                    if (g != null) { f = g.at; c = g.crisp; sure = g.sure } else c = settle(f)
                }
                if (crispAt.isEmpty()) throw IllegalStateException("the camera gave no pictures")
                if (handsOn) throw InterruptedException("focus was changed by hand")
                crispWhenFocused = c
                settings["focus"] = f
                if (lock) settings["focusMode"] = "manual"
                save(); main.post { applyAll(); onChanged() }
                Log.i(TAG, "focused at %.3f in %d ms".format(f, System.currentTimeMillis() - t0))
                done(if (sure) (if (lock) "Focused and locked" else "Focused") else "Not sure of the focus: there is little detail at that spot")
            } catch (e: InterruptedException) {
                held = null; main.post { applyAll() }; done("Stopped: focus was changed by hand")
            } catch (e: Exception) {
                Log.w(TAG, "focus: $e"); held = null; main.post { applyAll() }; done("Focusing failed: ${e.message}")
            } finally { recent.clear(); lastSweepAt = System.currentTimeMillis(); focusing = false }
        }
    }

    /** Focus at a point. x,y are 0..1 in the full (uncropped) frame. */
    fun focusAt(x: Double, y: Double, lockAfter: Boolean, reply: (Map<String, Any?>) -> Unit) {
        val c = currentCam() ?: return
        if (camera == null || c.minFocusDiopters <= 0) { reply(mapOf("t" to "info", "msg" to "This lens has a fixed focus")); return }
        if (s("focusMode") == "manual") { held = s("focus").asDouble(0.5); settings["focusMode"] = "auto" }
        focusX = x.coerceIn(0.0, 1.0); focusY = y.coerceIn(0.0, 1.0)
        reply(mapOf("t" to "info", "msg" to "Focusing…"))
        sweep(lockAfter) { reply(mapOf("t" to "info", "msg" to it)) }
    }

    fun capture(reply: (Map<String, Any?>) -> Unit) {
        val ic = imageCapture ?: run { reply(mapOf("t" to "error", "msg" to "This lens cannot take stills while streaming")); return }
        ic.takePicture(captureExec, object : ImageCapture.OnImageCapturedCallback() {
            override fun onCaptureSuccess(image: ImageProxy) {
                try {
                    val buf = image.planes[0].buffer
                    var bytes = ByteArray(buf.remaining()); buf.get(bytes)
                    var pw = image.width; var ph = image.height; val dz = ownZoom()
                    if (dz > 1.01) {        // same framing as on the screen
                        val r = YuvJpeg.cropRect(pw, ph, dz, 0.5, 0.5)
                        @Suppress("DEPRECATION") val part = android.graphics.BitmapRegionDecoder.newInstance(bytes, 0, bytes.size, false)?.decodeRegion(r, null)
                        if (part != null) { val o = java.io.ByteArrayOutputStream(); part.compress(android.graphics.Bitmap.CompressFormat.JPEG, 95, o); bytes = o.toByteArray(); pw = part.width; ph = part.height; part.recycle() }
                    }
                    val name = "MICRO_" + java.text.SimpleDateFormat("yyyyMMdd_HHmmss", java.util.Locale.US).format(java.util.Date()) + ".jpg"
                    synchronized(photos) { photos[name] = bytes }
                    saveToGallery(name, bytes, image.imageInfo.rotationDegrees)
                    reply(mapOf("t" to "photo", "name" to name, "url" to "/photos/$name", "w" to pw, "h" to ph))
                } catch (e: Exception) {
                    reply(mapOf("t" to "error", "msg" to "photo: ${e.message}"))
                } finally { image.close() }
            }
            override fun onError(exception: ImageCaptureException) {
                reply(mapOf("t" to "error", "msg" to "photo failed: ${exception.message}"))
            }
        })
    }

    private fun saveToGallery(name: String, bytes: ByteArray, rotation: Int) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val values = ContentValues().apply {
                put(MediaStore.Images.Media.DISPLAY_NAME, name)
                put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
                put(MediaStore.Images.Media.RELATIVE_PATH, Environment.DIRECTORY_PICTURES + "/Microscope")
                put(MediaStore.Images.Media.ORIENTATION, rotation)
            }
            val uri = ctx.contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values) ?: return
            ctx.contentResolver.openOutputStream(uri)?.use { it.write(bytes) }
        } else {
            val dir = File(ctx.getExternalFilesDir(Environment.DIRECTORY_PICTURES), "Microscope").apply { mkdirs() }
            File(dir, name).writeBytes(bytes)
        }
    }

    override fun photo(name: String): ByteArray? = synchronized(photos) { photos[name] }

    /** Changes whenever the viewer page does, so an open page knows to reload after an app update. */
    private val pageBuild: String by lazy {
        java.security.MessageDigest.getInstance("SHA-256").digest(viewerHtml()).take(6).joinToString("") { "%02x".format(it) }
    }

    override fun viewerHtml(): ByteArray = ctx.assets.open("index.html").use { it.readBytes() }

    override fun state(): Map<String, Any?> {
        val cam = camera
        val c = currentCam()
        val ch = c?.chars
        val caps = LinkedHashMap<String, Any?>()
        caps["res"] = listOf("480", "720", "1080", "1440", "2160", "max")
        if (ch != null) {
            ch.get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE)?.let { caps["iso"] = listOf(it.lower, it.upper) }
            ch.get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE)?.let {
                caps["shutterUs"] = listOf(maxOf(1L, it.lower / 1000), minOf(it.upper / 1000, 500_000L))
            }
            caps["fixedFps"] = true; caps["autoQ"] = true; caps["h264"] = true; caps["read"] = true
            caps["maxFps"] = (ch.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES)?.maxOf { it.upper } ?: 30).coerceIn(15, 60)
            ch.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE)?.let { if (streamW > 0) caps["zoomNative"] = maxOf(1.0, it.width().toDouble() / maxOf(1, fullW)) }
            caps["torch"] = ch.get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
            caps["nr"] = namesFor(ch.get(CameraCharacteristics.NOISE_REDUCTION_AVAILABLE_NOISE_REDUCTION_MODES), NR_MODES).filter { it != "off" || !NR_OFF_BREAKS_FOCUS }
            caps["edge"] = namesFor(ch.get(CameraCharacteristics.EDGE_AVAILABLE_EDGE_MODES), EDGE_MODES)
            caps["ois"] = hasOis(ch)
            val awb = mutableListOf("auto", "lock")
            val modes = ch.get(CameraCharacteristics.CONTROL_AWB_AVAILABLE_MODES) ?: intArrayOf()
            for ((n, m) in listOf("daylight" to CameraMetadata.CONTROL_AWB_MODE_DAYLIGHT, "cloudy" to CameraMetadata.CONTROL_AWB_MODE_CLOUDY_DAYLIGHT,
                    "shade" to CameraMetadata.CONTROL_AWB_MODE_SHADE, "incandescent" to CameraMetadata.CONTROL_AWB_MODE_INCANDESCENT,
                    "fluorescent" to CameraMetadata.CONTROL_AWB_MODE_FLUORESCENT)) if (modes.contains(m)) awb.add(n)
            caps["white"] = c.manualExposure && modes.contains(CameraMetadata.CONTROL_AWB_MODE_OFF)
            if (s("wbM").asStr().isNotEmpty() && s("wbR").asDouble(0.0) > 0) awb.add("custom")
            caps["awb"] = awb
        }
        if (cam != null) {
            val es = cam.cameraInfo.exposureState
            caps["ev"] = listOf(es.exposureCompensationRange.lower, es.exposureCompensationRange.upper)
            caps["evStep"] = es.exposureCompensationStep.toDouble()
            cam.cameraInfo.zoomState.value?.let { caps["zoom"] = listOf(it.minZoomRatio.toDouble(), it.maxZoomRatio.toDouble()) }
        }
        val cn = cropNorm
        return mapOf(
            "t" to "state", "app" to "microscope", "ver" to 1, "platform" to "android",
            "device" to "${Build.MANUFACTURER} ${Build.MODEL}".trim(),
            "deviceName" to when (Build.MODEL) { "ONEPLUS A6010", "ONEPLUS A6013" -> "OnePlus 6T"; "A065" -> "Nothing Phone 2"; else -> "${Build.MANUFACTURER} ${Build.MODEL}".trim() },
            "page" to pageBuild,
            "resting" to resting,
            "stall" to stall,
            "link" to mapOf("q" to qNow.toInt()),
            "cameras" to cameras.map {
                mapOf("id" to it.id, "name" to it.name, "manualFocus" to it.manualFocus, "manualExposure" to it.manualExposure,
                    "minFocusDiopters" to it.minFocusDiopters.toDouble(), "focusCalibrated" to it.focusCalibrated, "equivMm" to it.equivMm)
            },
            "caps" to caps,
            "settings" to HashMap(settings),
            "stream" to mapOf("fullW" to fullW, "w" to streamW, "h" to streamH, "rot" to rotation, "fps" to measuredFps,
                "crop" to mapOf("x" to cn[0], "y" to cn[1], "w" to cn[2], "h" to cn[3])),
            "live" to mapOf("iso" to liveIso, "shutterUs" to liveExposureNs / 1000.0,
                "focus" to if (c != null && c.minFocusDiopters > 0) (liveFocusDiopters / c.minFocusDiopters).toDouble() else null),
            "phone" to phoneStatus(),
        )
    }

    private fun phoneStatus(): Map<String, Any?> {
        val i = ctx.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val level = i?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
        val scale = i?.getIntExtra(BatteryManager.EXTRA_SCALE, 100) ?: 100
        val temp = i?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, 0) ?: 0
        val plugged = (i?.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) ?: 0) != 0
        return mapOf("battery" to if (level >= 0) level * 100 / scale else null, "tempC" to temp / 10.0, "charging" to plugged, "cooling" to (coolFps < 60))
    }

    private fun namesFor(avail: IntArray?, table: Map<String, Int>): List<String> =
        table.filter { (avail ?: intArrayOf()).contains(it.value) }.keys.toList()

    /** Applies the current settings again (e.g. after the activity resumes). */
    fun reapply() = main.post { applyAll() }

    fun cameraName(): String = currentCam()?.name ?: ""

    companion object {
        const val TAG = "Microscope"
        const val REST_AFTER_MS = 90_000L
        /** OnePlus 6 and 6T (measured on a 6T, Android 11): with noise reduction off, autofocus never runs and the picture can warp. */
        val NR_OFF_BREAKS_FOCUS = Build.MODEL.startsWith("ONEPLUS A60")
        /** See [cameraZoom]. */
        val HIGH_ZOOM_FREEZES = NR_OFF_BREAKS_FOCUS
        val NR_MODES = linkedMapOf("off" to CameraMetadata.NOISE_REDUCTION_MODE_OFF, "fast" to CameraMetadata.NOISE_REDUCTION_MODE_FAST,
            "hq" to CameraMetadata.NOISE_REDUCTION_MODE_HIGH_QUALITY, "minimal" to CameraMetadata.NOISE_REDUCTION_MODE_MINIMAL)
        val EDGE_MODES = linkedMapOf("off" to CameraMetadata.EDGE_MODE_OFF, "fast" to CameraMetadata.EDGE_MODE_FAST,
            "hq" to CameraMetadata.EDGE_MODE_HIGH_QUALITY)
    }
}
