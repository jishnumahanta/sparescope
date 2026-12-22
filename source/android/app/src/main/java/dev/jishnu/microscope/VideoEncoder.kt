package dev.jishnu.microscope

import android.graphics.Rect
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import androidx.camera.core.ImageProxy
import java.nio.ByteBuffer
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/**
 * Hardware H.264 for the optional "smooth video" stream. Called from the analysis thread.
 * Output is Annex B with the parameter sets in front of every keyframe, the same as the iPhone app.
 */
class VideoEncoder(private val out: (data: ByteArray, key: Boolean, w: Int, h: Int, timeMs: Long) -> Unit) {
    private var codec: MediaCodec? = null
    private var thread: HandlerThread? = null
    private var inputs = LinkedBlockingQueue<Int>()
    private var w = 0; private var h = 0; private var fps = 0; private var bitrate = 0
    @Volatile private var failed = false
    private val layout = YuvJpeg(); private var chroma = ByteArray(0)
    private var row = ByteArray(0); private var u = ByteArray(0); private var v = ByteArray(0)

    fun stop() {
        val c = codec; codec = null
        try { c?.stop() } catch (_: Exception) {}
        try { c?.release() } catch (_: Exception) {}
        thread?.quitSafely(); thread = null
        w = 0; h = 0; fps = 0; bitrate = 0; failed = false
    }

    private fun start(nw: Int, nh: Int, nfps: Int, rate: Int) {
        stop()
        val queue = LinkedBlockingQueue<Int>().also { inputs = it }
        val f = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, nw, nh).apply {
            setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible)
            setInteger(MediaFormat.KEY_BIT_RATE, rate)
            setInteger(MediaFormat.KEY_FRAME_RATE, nfps)
            // Keyframes are big and TCP loses nothing, so only send one when a viewer needs it.
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 3600)
            setInteger(MediaFormat.KEY_PRIORITY, 0)
            setInteger(MediaFormat.KEY_LATENCY, 1)
            // Camera frames are full range BT.601.
            setInteger(MediaFormat.KEY_COLOR_RANGE, MediaFormat.COLOR_RANGE_FULL)
            setInteger(MediaFormat.KEY_COLOR_STANDARD, MediaFormat.COLOR_STANDARD_BT601_NTSC)
            setInteger(MediaFormat.KEY_COLOR_TRANSFER, MediaFormat.COLOR_TRANSFER_SDR_VIDEO)
            if (Build.VERSION.SDK_INT >= 29) setInteger(MediaFormat.KEY_MAX_B_FRAMES, 0)
        }
        val c = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
        val t = HandlerThread("mscope-h264").apply { start() }
        var config = ByteArray(0)
        c.setCallback(object : MediaCodec.Callback() {
            override fun onInputBufferAvailable(mc: MediaCodec, i: Int) { queue.add(i) }
            override fun onOutputBufferAvailable(mc: MediaCodec, i: Int, info: MediaCodec.BufferInfo) {
                try {
                    val b = mc.getOutputBuffer(i) ?: return
                    b.position(info.offset); b.limit(info.offset + info.size)
                    val data = ByteArray(info.size); b.get(data)
                    mc.releaseOutputBuffer(i, false)
                    if (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0) { config = data; return }
                    if (data.isEmpty()) return
                    val key = info.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME != 0
                    val hasSps = data.size > 4 && (data[4].toInt() and 31) == 7
                    out(if (key && !hasSps) config + data else data, key, nw, nh, info.presentationTimeUs / 1000)
                } catch (e: IllegalStateException) { Log.w(CameraBackend.TAG, "h264 output: $e") }
            }
            override fun onError(mc: MediaCodec, e: MediaCodec.CodecException) { Log.w(CameraBackend.TAG, "h264: $e"); failed = true }
            override fun onOutputFormatChanged(mc: MediaCodec, format: MediaFormat) {}
        }, Handler(t.looper))
        c.configure(f, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        c.start()
        codec = c; thread = t; w = nw; h = nh; fps = nfps; bitrate = rate
    }

    /** False when the encoder could not take the frame. */
    fun encode(img: ImageProxy, crop: Rect, timeMs: Long, rate: Int, nfps: Int, key: Boolean): Boolean {
        val cw = crop.width() and -2; val ch = crop.height() and -2
        if (codec == null || failed || cw != w || ch != h || nfps != fps) start(cw, ch, nfps, rate)
        val c = codec ?: return false
        if (rate != bitrate) { bitrate = rate; c.setParameters(Bundle().apply { putInt(MediaCodec.PARAMETER_KEY_VIDEO_BITRATE, rate) }) }
        if (key) c.setParameters(Bundle().apply { putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0) })
        val i = inputs.poll(60, TimeUnit.MILLISECONDS) ?: return false
        val dst = c.getInputImage(i)
        if (dst == null) { c.queueInputBuffer(i, 0, 0, 0, 0); return false }
        if (row.size < img.width * 2) { row = ByteArray(img.width * 2); u = ByteArray(img.width * 2); v = ByteArray(img.width * 2) }
        // Brightness: in one go when the rows line up, else row by row.
        val sy = img.planes[0].buffer.duplicate(); val dy = dst.planes[0].buffer; val ss = img.planes[0].rowStride; val ds = dst.planes[0].rowStride
        if (ss == ds && cw == img.width) { sy.position(crop.top * ss); sy.limit(minOf(sy.capacity(), (crop.top + ch) * ss)); dy.position(0); dy.put(sy) }
        else for (r in 0 until ch) { sy.position((crop.top + r) * ss + crop.left); sy.get(row, 0, cw); dy.position(r * ds); dy.put(row, 0, cw) }
        // Colour: both sides keep U and V interleaved on nearly every phone, in either order.
        val su = img.planes[1]; val sv = img.planes[2]; val du = dst.planes[1]; val dv = dst.planes[2]
        val subuf = su.buffer.duplicate(); val svbuf = sv.buffer.duplicate()
        val us = su.pixelStride; val vs = sv.pixelStride; val half = cw / 2
        val together = du.pixelStride == 2 && dv.pixelStride == 2
        val uFirst = du.buffer.capacity() >= dv.buffer.capacity()
        val first = (if (uFirst) du else dv).buffer; val second = (if (uFirst) dv else du).buffer
        if (together && uFirst && cw == img.width && du.rowStride == cw && layout.isNv21Layout(su, sv, img.width, img.height)) {
            // The usual case: the camera gives VUVU, the encoder wants UVUV. One read, one swap, one write.
            val n = cw * ch / 2
            if (chroma.size < n) chroma = ByteArray(n)
            svbuf.position(crop.top / 2 * cw); val got = minOf(n, svbuf.remaining()); svbuf.get(chroma, 0, got)
            if (got < n) chroma[n - 1] = subuf.get(subuf.limit() - 1)
            val a = chroma
            var k = 0
            while (k < n) { val t = a[k]; a[k] = a[k + 1]; a[k + 1] = t; k += 2 }
            first.position(0); first.put(a, 0, minOf(n, first.limit()))
            if (first.limit() < n) second.put(second.limit() - 1, a[n - 1])
        } else for (r in 0 until ch / 2) {
            readRow(subuf, (crop.top / 2 + r) * su.rowStride + crop.left / 2 * us, (half - 1) * us + 1, u)
            readRow(svbuf, (crop.top / 2 + r) * sv.rowStride + crop.left / 2 * vs, (half - 1) * vs + 1, v)
            if (together) {
                // Write the interleaved row once, through whichever plane starts first.
                val a = if (uFirst) u else v; val b = if (uFirst) v else u; val sa = if (uFirst) us else vs; val sb = if (uFirst) vs else us
                var k = 0; var x = 0; var y = 0
                while (k < cw) { row[k] = a[x]; row[k + 1] = b[y]; k += 2; x += sa; y += sb }
                val at = r * du.rowStride
                first.position(at); first.put(row, 0, minOf(cw, first.limit() - at))
                if (at + cw - 2 < second.limit()) second.put(at + cw - 2, row[cw - 1])
            } else {
                for (k in 0 until half) { du.buffer.put(r * du.rowStride + k * du.pixelStride, u[k * us]); dv.buffer.put(r * dv.rowStride + k * dv.pixelStride, v[k * vs]) }
            }
        }
        c.queueInputBuffer(i, 0, cw * ch * 3 / 2, timeMs * 1000, 0)
        return true
    }

    private fun readRow(b: ByteBuffer, at: Int, n: Int, to: ByteArray) { b.position(at); b.get(to, 0, minOf(n, b.limit() - at)) }
}
