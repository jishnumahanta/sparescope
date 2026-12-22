package dev.jishnu.microscope.server

/**
 * What the server needs from the camera side. The Android app implements it with
 * CameraX; the desktop mock in tools/ implements it with a static test image.
 */
interface MicroscopeBackend {
    /** Full state object: {"t":"state", device, caps, settings, ...}. */
    fun state(): Map<String, Any?>

    /** Apply one setting, e.g. ("focus", 0.42). Called from a server thread. */
    fun set(key: String, value: Any?)

    /**
     * Run a command such as {"t":"cmd","c":"capture"}. [reply] sends a JSON
     * object back to the client that asked (it may be called later, from any thread).
     */
    fun command(msg: Map<String, Any?>, reply: (Map<String, Any?>) -> Unit)

    /** The browser viewer page (viewer/index.html). */
    fun viewerHtml(): ByteArray

    /** A full-resolution photo saved by "capture", by file name, or null. */
    fun photo(name: String): ByteArray?
}
