package com.sharescreen.local

import java.util.concurrent.atomic.AtomicInteger

/** Process-wide state shared between the service, the web server and the UI. */
object ShareState {
    @Volatile var running = false
    @Volatile var paused = false
    @Volatile var audioActive = false
    @Volatile var port = 8080
    /** Frames actually sent per second (measured). */
    @Volatile var fps = 0
    @Volatile var lastFrameAtMs = 0L

    private var countWindowStart = System.nanoTime()
    private var countInWindow = 0

    /** Called for every frame sent; measures the real frames per second. */
    @Synchronized
    fun onFrameSent() {
        countInWindow++
        lastFrameAtMs = android.os.SystemClock.elapsedRealtime()
        val now = System.nanoTime()
        val elapsed = now - countWindowStart
        if (elapsed >= 1_000_000_000L) {
            fps = (countInWindow * 1_000_000_000L / elapsed).toInt()
            countInWindow = 0
            countWindowStart = now
        }
    }

    /** Measured fps, or 0 when nothing changed on screen recently. */
    fun currentFps(): Int =
        if (android.os.SystemClock.elapsedRealtime() - lastFrameAtMs > 1500) 0 else fps
    /** Result of the service checking that its own web server answers on the local addresses. */
    @Volatile var selfTestOk: Boolean? = null
    @Volatile var selfTestDetail: String? = null
    /** "h264" (hardware video) or "jpeg" (compatible mode). */
    @Volatile var mode = "jpeg"
    @Volatile var lastError: String? = null
    val viewers = AtomicInteger(0)
}
