package dev.jishnu.microscope

import android.graphics.ImageFormat
import android.graphics.Rect
import android.graphics.YuvImage
import androidx.camera.core.ImageProxy
import java.io.ByteArrayOutputStream

/**
 * Turns CameraX YUV_420_888 frames into JPEG, optionally cropped to a window of
 * the full frame (the "sensor crop" zoom: real pixels, no upscaling).
 * Buffers are reused between frames to keep the garbage collector quiet.
 */
class YuvJpeg {
    private var nv21: ByteArray? = null
    private val out = ByteArrayOutputStream(1 shl 20)

    /** Copies the frame, so the camera can have its buffer back before the slow part. */
    fun load(img: ImageProxy) { toNv21(img); w = img.width; h = img.height }
    private var w = 0
    private var h = 0
    fun compress(crop: Rect, quality: Int): ByteArray {
        out.reset()
        YuvImage(nv21, ImageFormat.NV21, w, h, null).compressToJpeg(crop, quality, out)
        return out.toByteArray()
    }

    private fun toNv21(img: ImageProxy): ByteArray {
        val w = img.width
        val h = img.height
        val ySize = w * h
        val size = ySize + ySize / 2
        val buf = nv21?.takeIf { it.size == size } ?: ByteArray(size).also { nv21 = it }

        val yPlane = img.planes[0]
        val uPlane = img.planes[1]
        val vPlane = img.planes[2]

        // Y plane
        val yBuf = yPlane.buffer.duplicate()
        val yRow = yPlane.rowStride
        if (yRow == w) {
            yBuf.position(0); yBuf.get(buf, 0, ySize)
        } else {
            for (r in 0 until h) { yBuf.position(r * yRow); yBuf.get(buf, r * w, w) }
        }

        // Chroma: NV21 wants V,U,V,U... Many Qualcomm devices already store it that way.
        val uBuf = uPlane.buffer.duplicate()
        val vBuf = vPlane.buffer.duplicate()
        if (isNv21Layout(uPlane, vPlane, w, h)) {
            vBuf.position(0)
            val n = minOf(vBuf.remaining(), ySize / 2)
            vBuf.get(buf, ySize, n)
            if (n < ySize / 2) buf[size - 1] = uBuf.get(uBuf.limit() - 1)
        } else {
            val cw = w / 2; val ch = h / 2
            val uRow = uPlane.rowStride; val uPx = uPlane.pixelStride
            val vRow = vPlane.rowStride; val vPx = vPlane.pixelStride
            var o = ySize
            for (r in 0 until ch) {
                val ur = r * uRow; val vr = r * vRow
                for (c in 0 until cw) {
                    buf[o++] = vBuf.get(vr + c * vPx)
                    buf[o++] = uBuf.get(ur + c * uPx)
                }
            }
        }
        return buf
    }

    /** True when the V plane buffer is the interleaved VUVU... block that NV21 needs. */
    fun isNv21Layout(u: ImageProxy.PlaneProxy, v: ImageProxy.PlaneProxy, w: Int, h: Int): Boolean {
        if (u.pixelStride != 2 || v.pixelStride != 2 || u.rowStride != w || v.rowStride != w) return false
        val ub = u.buffer.duplicate(); val vb = v.buffer.duplicate()
        val chromaBytes = w * h / 2
        if (vb.remaining() < chromaBytes - 1) return false
        // If V[1..] equals U[0..], the planes alias the same VUVU memory. A few hundred spots settle it;
        // comparing all of it took longer than everything else put together.
        val step = maxOf(1, (chromaBytes - 2) / 400) or 1
        var k = 0
        while (k + 1 < vb.limit() && k < ub.limit()) { if (vb.get(k + 1) != ub.get(k)) return false; k += step }
        return true
    }

    companion object {
        /** Crop window for crop factor [crop] centred at (cx, cy), clamped and aligned for NV21. */
        fun cropRect(w: Int, h: Int, crop: Double, cx: Double, cy: Double): Rect {
            val c = crop.coerceIn(1.0, 40.0)
            if (c <= 1.0) return Rect(0, 0, w, h)
            val cw = ((w / c).toInt() and 0x7FFFFFFE).coerceIn(16, w)
            val ch = ((h / c).toInt() and 0x7FFFFFFE).coerceIn(16, h)
            val x = ((cx * w - cw / 2.0).toInt().coerceIn(0, w - cw)) and 0x7FFFFFFE
            val y = ((cy * h - ch / 2.0).toInt().coerceIn(0, h - ch)) and 0x7FFFFFFE
            return Rect(x, y, x + cw, y + ch)
        }
    }
}
