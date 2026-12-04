package com.sharescreen.local

import android.app.ActivityManager
import android.app.ApplicationExitInfo
import android.content.Context
import android.os.Build
import java.io.File

/**
 * Crash diagnostics without a computer:
 *  - [step] writes a short "last steps" log while sharing starts, so a crash report shows
 *    where it stopped, even for crashes in native code (WebRTC) that Java can't catch.
 *  - [collectExitReport] reads Android's own record of how the app last died (Android 11+),
 *    including native crash backtraces.
 */
object Diag {
    private const val STEPS = "steps.txt"
    private const val SEEN = "diag"
    private var appContext: Context? = null

    fun init(context: Context) { appContext = context.applicationContext }

    @Synchronized
    fun clearSteps() {
        val c = appContext ?: return
        try { File(c.filesDir, STEPS).writeText("") } catch (_: Exception) {}
    }

    /** Appends one line; written immediately so it survives a crash a moment later. */
    @Synchronized
    fun step(text: String) {
        val c = appContext ?: return
        try {
            val f = File(c.filesDir, STEPS)
            if (f.length() > 16_000) f.writeText("")
            f.appendText("${System.currentTimeMillis() % 100000}: $text\n")
        } catch (_: Exception) {
        }
    }

    fun steps(context: Context): String = try { File(context.filesDir, STEPS).readText() } catch (_: Exception) { "" }

    /** True if the last sharing session used WebRTC and didn't end normally. */
    fun lastRunWasUnfinishedWebRtc(context: Context): Boolean {
        val s = steps(context)
        return s.contains("engine: webrtc") && !s.contains("stopped")
    }

    class ExitReport(val text: String, val processName: String, val crash: Boolean)

    /**
     * Report for a crash Android recorded since we last looked (Android 11+), or null.
     * Covers native crashes and freezes, which the Java crash handler can't see.
     */
    fun collectExitReport(context: Context): ExitReport? {
        if (Build.VERSION.SDK_INT < 30) return null
        return try {
            val am = context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
            val prefs = context.getSharedPreferences(SEEN, Context.MODE_PRIVATE)
            val lastSeen = prefs.getLong("lastExit", 0L)
            val exits = am.getHistoricalProcessExitReasons(context.packageName, 0, 5)
            if (exits.isEmpty()) return null
            prefs.edit().putLong("lastExit", maxOf(lastSeen, exits.maxOf { it.timestamp })).apply()
            val crashReasons = setOf(
                ApplicationExitInfo.REASON_CRASH, ApplicationExitInfo.REASON_CRASH_NATIVE,
                ApplicationExitInfo.REASON_ANR, ApplicationExitInfo.REASON_LOW_MEMORY,
                ApplicationExitInfo.REASON_INITIALIZATION_FAILURE,
            )
            val info = exits.firstOrNull { it.timestamp > lastSeen && it.reason in crashReasons } ?: return null
            val reason = when (info.reason) {
                ApplicationExitInfo.REASON_CRASH -> "Java crash"
                ApplicationExitInfo.REASON_CRASH_NATIVE -> "Native crash"
                ApplicationExitInfo.REASON_ANR -> "App froze (ANR)"
                ApplicationExitInfo.REASON_LOW_MEMORY -> "Killed: low memory"
                ApplicationExitInfo.REASON_INITIALIZATION_FAILURE -> "Start-up failure"
                else -> return null // normal exits, user swipes, updates: not crashes
            }
            val sb = StringBuilder()
            sb.append("$reason in ${info.processName} (${info.description ?: "no description"})\n")
            sb.append("Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT}), ${Build.MANUFACTURER} ${Build.MODEL}\n")
            sb.append("Version ${Updater.installedVersionName(context)}\n")
            if (info.reason == ApplicationExitInfo.REASON_CRASH_NATIVE || info.reason == ApplicationExitInfo.REASON_ANR) {
                val trace = try { info.traceInputStream?.use { it.readBytes() } } catch (_: Exception) { null }
                if (trace != null) sb.append("\nTrace:\n").append(readableText(trace, 6000)).append('\n')
            }
            ExitReport(sb.toString(), info.processName ?: "", true)
        } catch (_: Exception) {
            null
        }
    }

    /** Native crash traces are binary (protobuf); keep the readable parts (function names, libs). */
    private fun readableText(bytes: ByteArray, max: Int): String {
        val out = StringBuilder()
        val cur = StringBuilder()
        for (b in bytes) {
            val c = b.toInt() and 0xFF
            if (c in 32..126) cur.append(c.toChar()) else {
                if (cur.length >= 6) out.append(cur).append('\n')
                cur.setLength(0)
            }
            if (out.length > max) break
        }
        if (cur.length >= 6) out.append(cur)
        return out.toString().take(max)
    }
}
