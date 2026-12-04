package com.sharescreen.local

import android.content.Context

/** User settings, stored in SharedPreferences. */
class Prefs(context: Context) {
    // The screen and the sharing service run in separate processes: re-read changes.
    @Suppress("DEPRECATION")
    private val sp = context.getSharedPreferences("settings", Context.MODE_MULTI_PROCESS)

    var scalePercent: Int
        get() = sp.getInt("scale", 75)
        set(v) = sp.edit().putInt("scale", v).apply()

    var jpegQuality: Int
        get() = sp.getInt("quality", 70)
        set(v) = sp.edit().putInt("quality", v).apply()

    var maxFps: Int
        get() = sp.getInt("fps", 60)
        set(v) = sp.edit().putInt("fps", v).apply()

    var pin: String
        get() = sp.getString("pin", "") ?: ""
        set(v) = sp.edit().putString("pin", v).apply()

    var port: Int
        get() = sp.getInt("port", 8080)
        set(v) = sp.edit().putInt("port", v).apply()

    /** "webrtc" (lowest delay), "h264" (MP4 stream) or "jpeg" (compatible mode for old browsers). */
    var engine: String
        get() = sp.getString("engine2", "webrtc") ?: "webrtc"
        set(v) = sp.edit().putString("engine2", v).apply()

    var audio: Boolean
        get() = sp.getBoolean("audio", false)
        set(v) = sp.edit().putBoolean("audio", v).apply()
}
