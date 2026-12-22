package dev.jishnu.microscope.server

import java.util.concurrent.atomic.AtomicInteger

/** One encoded JPEG frame, in sensor-native orientation (normally landscape). */
class Frame(val seq: Long, val jpeg: ByteArray, val width: Int, val height: Int, val timeMs: Long)

/**
 * Holds only the newest frame. Producers publish; every client waits for a frame
 * newer than the one it last sent, so slow clients skip frames instead of queueing
 * them (that queueing is what makes naive streams lag seconds behind).
 */
class FrameHub {
    private val lock = Object()
    @Volatile var latest: Frame? = null
        private set
    private var nextSeq = 1L

    /** Number of connected clients that want live frames (WebSocket + MJPEG). */
    val viewers = AtomicInteger(0)

    fun publish(jpeg: ByteArray, width: Int, height: Int, timeMs: Long = System.currentTimeMillis()): Frame {
        synchronized(lock) {
            val f = Frame(nextSeq++, jpeg, width, height, timeMs)
            latest = f
            lock.notifyAll()
            return f
        }
    }

    /** When somebody last looked. The camera rests a while after that, and wakes through [onWanted]. */
    @Volatile var wantedAt = System.currentTimeMillis()
    @Volatile var onWanted: () -> Unit = {}
    fun want() { wantedAt = System.currentTimeMillis(); onWanted() }

    // Optional H.264 stream. Viewers that asked for it are counted here; the server fills in the rest.
    val videoViewers = AtomicInteger(0)
    val needKey = java.util.concurrent.atomic.AtomicBoolean(false)
    /** False while every video viewer is still busy: skip the frame before encoding, it can't be dropped later. */
    @Volatile var videoReady: () -> Boolean = { false }
    @Volatile var publishVideo: (ByteArray, Boolean, Int, Int, Long) -> Unit = { _, _, _, _, _ -> }
    /** Slowest viewer's time from sending a frame to its acknowledgement, in ms (0 = unknown). */
    @Volatile var linkMs: () -> Double = { 0.0 }
    private val videoSeq = java.util.concurrent.atomic.AtomicLong(1)
    fun videoFrame(data: ByteArray, w: Int, h: Int, timeMs: Long) = Frame(videoSeq.getAndIncrement(), data, w, h, timeMs)

    /** Blocks until a frame with seq > [afterSeq] exists, or returns null on timeout. */
    fun awaitNewer(afterSeq: Long, timeoutMs: Long): Frame? {
        synchronized(lock) {
            val end = System.currentTimeMillis() + timeoutMs
            while (true) {
                val f = latest
                if (f != null && f.seq > afterSeq) return f
                val left = end - System.currentTimeMillis()
                if (left <= 0) return null
                lock.wait(left)
            }
        }
    }

    /** Wakes every waiting client (used on shutdown). */
    fun wakeAll() = synchronized(lock) { lock.notifyAll() }
}
