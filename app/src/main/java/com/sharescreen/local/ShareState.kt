package com.sharescreen.local

import java.util.concurrent.atomic.AtomicInteger

/** Process-wide state shared between the service, the web server and the UI. */
object ShareState {
    @Volatile var running = false
    @Volatile var paused = false
    @Volatile var audioActive = false
    @Volatile var port = 8080
    @Volatile var lastError: String? = null
    val viewers = AtomicInteger(0)
}
