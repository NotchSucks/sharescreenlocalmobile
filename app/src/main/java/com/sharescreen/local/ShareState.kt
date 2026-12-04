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

    /** Measured fps, or 0 when nothing changed on screen recently. */
    fun currentFps(): Int =
        if (android.os.SystemClock.elapsedRealtime() - lastFrameAtMs > 1500) 0 else fps
    /** Result of the service checking that its own web server answers on the local addresses. */
    @Volatile var selfTestOk: Boolean? = null
    @Volatile var selfTestDetail: String? = null
    @Volatile var lastError: String? = null
    val viewers = AtomicInteger(0)
}
