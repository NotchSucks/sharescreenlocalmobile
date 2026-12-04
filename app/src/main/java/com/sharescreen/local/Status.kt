package com.sharescreen.local

import android.content.Context
import android.content.Intent
import android.os.SystemClock

/**
 * The sharing service runs in its own process (":share"), so a crash in the video engine
 * can't take the app screen down with it. The service reports its state to the screen
 * with a private broadcast about once a second; [UiState] keeps the latest report.
 */
object Status {
    const val ACTION = "com.sharescreen.local.STATUS"

    /** Service side: send the current [ShareState]. */
    fun send(context: Context) {
        val i = Intent(ACTION).setPackage(context.packageName)
            .putExtra("running", ShareState.running)
            .putExtra("paused", ShareState.paused)
            .putExtra("viewers", ShareState.viewers.get())
            .putExtra("fps", ShareState.currentFps())
            .putExtra("kbps", ShareState.currentKbps())
            .putExtra("limited", ShareState.bitrateLimited)
            .putExtra("audio", ShareState.audioActive)
            .putExtra("error", ShareState.lastError)
            .putExtra("selfTest", when (ShareState.selfTestOk) { null -> -1; true -> 1; false -> 0 })
            .putExtra("selfTestDetail", ShareState.selfTestDetail)
            .putExtra("port", ShareState.port)
            .putExtra("mode", ShareState.mode)
        try { context.sendBroadcast(i) } catch (_: Exception) {}
    }
}

/** Screen side: the sharing service's last reported state. */
object UiState {
    @Volatile var running = false
    @Volatile var paused = false
    @Volatile var viewers = 0
    @Volatile var fps = 0
    @Volatile var kbps = 0
    @Volatile var limited = false
    @Volatile var audio = false
    @Volatile var error: String? = null
    @Volatile var selfTestOk: Boolean? = null
    @Volatile var selfTestDetail: String? = null
    @Volatile var port = 8080
    @Volatile var mode = ""
    /** When the last report arrived (elapsedRealtime), 0 if never. */
    @Volatile var receivedAt = 0L

    fun update(i: Intent) {
        running = i.getBooleanExtra("running", false)
        paused = i.getBooleanExtra("paused", false)
        viewers = i.getIntExtra("viewers", 0)
        fps = i.getIntExtra("fps", 0)
        kbps = i.getIntExtra("kbps", 0)
        limited = i.getBooleanExtra("limited", false)
        audio = i.getBooleanExtra("audio", false)
        error = i.getStringExtra("error")
        selfTestOk = when (i.getIntExtra("selfTest", -1)) { 1 -> true; 0 -> false; else -> null }
        selfTestDetail = i.getStringExtra("selfTestDetail")
        port = i.getIntExtra("port", 8080)
        mode = i.getStringExtra("mode") ?: ""
        receivedAt = SystemClock.elapsedRealtime()
    }
}
