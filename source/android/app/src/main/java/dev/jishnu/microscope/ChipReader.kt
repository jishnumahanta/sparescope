package dev.jishnu.microscope

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.graphics.RectF
import com.google.android.gms.tasks.Tasks
import com.google.mlkit.vision.barcode.BarcodeScanning
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.latin.TextRecognizerOptions

/** Reads chip markings, labels and barcodes on the phone, offline. Same rules and answer as the iPhone app. */
object ChipReader {
    class Item(val text: String, val kind: String, val confidence: Double, val box: RectF)   // box: 0..1 in the region

    private val reader by lazy { TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS) }
    private val codes by lazy { BarcodeScanning.getClient() }

    /** Blocks; call it from a background thread. x, y, w, h are 0..1 of the picture. */
    fun read(jpeg: ByteArray, x: Double, y: Double, w: Double, h: Double): List<Item> {
        val full = BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size) ?: return emptyList()
        val cx = (x * full.width).toInt().coerceIn(0, full.width - 9); val cy = (y * full.height).toInt().coerceIn(0, full.height - 9)
        val cw = (w * full.width).toInt().coerceIn(8, full.width - cx); val ch = (h * full.height).toInt().coerceIn(8, full.height - cy)
        val found = ArrayList<Item>()
        // The model handles any angle by itself but misses small print, so a big view is also read in enlarged, overlapping parts.
        val parts = arrayListOf(RectF(0f, 0f, 1f, 1f))
        if (cw > 700) for (r in 0..1) for (c in 0..2) parts.add(RectF(c * 0.3f, r * 0.45f, c * 0.3f + 0.4f, r * 0.45f + 0.55f))
        for (part in parts) {
            val px = cx + (part.left * cw).toInt(); val py = cy + (part.top * ch).toInt()
            val pw = (part.width() * cw).toInt().coerceAtMost(full.width - px); val ph = (part.height() * ch).toInt().coerceAtMost(full.height - py)
            val scale = (2200f / maxOf(pw, ph)).coerceIn(1f, 4f)
            val bmp = Bitmap.createBitmap(full, px, py, pw, ph, Matrix().apply { postScale(scale, scale) }, true)
            for (block in Tasks.await(reader.process(InputImage.fromBitmap(bmp, 0))).textBlocks) for (line in block.lines) {
                val b = line.boundingBox ?: continue
                found.add(Item(line.text.trim(), "text", line.confidence.toDouble(),
                    RectF((px - cx + b.left / scale) / cw, (py - cy + b.top / scale) / ch, (px - cx + b.right / scale) / cw, (py - cy + b.bottom / scale) / ch)))
            }
        }
        val bmp = Bitmap.createBitmap(full, cx, cy, cw, ch); val bw = cw.toFloat(); val bh = ch.toFloat()
        // The same spot read more than once: keep the most convincing reading.
        fun score(i: Item) = i.confidence * minOf(12, i.text.count { it.isLetterOrDigit() })
        android.util.Log.d(CameraBackend.TAG, "read raw: " + found.joinToString { "${it.text}(${"%.2f".format(it.confidence)})" })
        val keep = ArrayList<Item>()
        for (i in found.filter { it.confidence >= 0.4 && score(it) >= 0.9 }.sortedByDescending(::score)) {
            val clash = keep.any { k ->
                val o = RectF(k.box)
                o.intersect(i.box) && o.width() * o.height() > 0.3f * minOf(k.box.width() * k.box.height(), i.box.width() * i.box.height())
            }
            if (!clash) keep.add(i)
        }
        for (c in Tasks.await(codes.process(InputImage.fromBitmap(bmp, 0)))) {
            val v = c.rawValue ?: continue; val b = c.boundingBox ?: continue
            keep.add(Item(v, "code", 1.0, RectF(b.left / bw, b.top / bh, b.right / bw, b.bottom / bh)))
        }
        return keep.sortedWith(compareBy({ it.box.top }, { it.box.left }))
    }
}
