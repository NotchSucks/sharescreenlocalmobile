package com.sharescreen.local

import android.Manifest
import android.app.Activity
import android.app.ActivityManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.IntentFilter
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Color
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.View
import android.view.WindowInsets
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.ImageView
import android.widget.Spinner
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.QRCodeWriter

class MainActivity : Activity() {

    private companion object {
        const val REQ_CAPTURE = 1
        const val REQ_PERMS = 2

        val ENGINES = listOf(
            2 to "Fastest: WebRTC (recommended)",
            1 to "Fast: MP4 video stream",
            0 to "Compatible: JPEG (very old browsers)",
        )
        val ENGINE_IDS = mapOf(2 to "webrtc", 1 to "h264", 0 to "jpeg")
        val RESOLUTIONS = listOf(100 to "Full (sharpest)", 75 to "High (recommended)", 60 to "Medium", 45 to "Low", 33 to "Very low (slow Wi-Fi)")
        val QUALITIES = listOf(90 to "Best", 80 to "High", 70 to "Normal (recommended)", 55 to "Low", 40 to "Lowest")
        val FPS = listOf(
            120 to "120 fps (120 Hz phones, recent models)",
            90 to "90 fps",
            60 to "60 fps (smooth, recommended)",
            30 to "30 fps (saves battery)",
            20 to "20 fps",
            15 to "15 fps",
            10 to "10 fps",
            5 to "5 fps (slides, documents)",
        )
    }

    private lateinit var prefs: Prefs
    private lateinit var status: TextView
    private lateinit var statusDetail: TextView
    private lateinit var startStop: Button
    private lateinit var pause: Button
    private lateinit var addresses: TextView
    private lateinit var qr: ImageView
    private lateinit var resolution: Spinner
    private lateinit var quality: Spinner
    private lateinit var fps: Spinner
    private lateinit var engine: Spinner
    private lateinit var pin: EditText
    private lateinit var port: EditText
    private lateinit var audio: Switch
    private lateinit var settingsLocked: TextView
    private lateinit var selfTest: TextView

    private val handler = Handler(Looper.getMainLooper())
    private var lastQrUrl: String? = null
    private var shownError: String? = null
    /** Errors found on this side (e.g. the sharing process crashed). */
    private var localError: String? = null
    /** When Start was requested and no report has come from the service yet (elapsedRealtime), else 0. */
    private var startingSince = 0L
    private var resumed = false

    // While not sharing, a small web server answers on the sharing address, so the QR code
    // works at any time: viewers see "Waiting for the phone" and the picture starts by itself.
    private var idleServer: HttpServer? = null
    private var idlePort = 0
    private var idleRetryAt = 0L

    private val statusReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            UiState.update(intent)
            startingSince = 0L
            refresh()
        }
    }

    private val ticker = object : Runnable {
        override fun run() {
            refresh()
            handler.postDelayed(this, 1000)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        prefs = Prefs(this)

        status = findViewById(R.id.status)
        statusDetail = findViewById(R.id.statusDetail)
        startStop = findViewById(R.id.startStop)
        pause = findViewById(R.id.pause)
        addresses = findViewById(R.id.addresses)
        qr = findViewById(R.id.qr)
        resolution = findViewById(R.id.resolution)
        quality = findViewById(R.id.quality)
        fps = findViewById(R.id.fps)
        engine = findViewById(R.id.engine)
        pin = findViewById(R.id.pin)
        port = findViewById(R.id.port)
        audio = findViewById(R.id.audio)
        settingsLocked = findViewById(R.id.settingsLocked)
        selfTest = findViewById(R.id.selfTest)
        collectCrashOnLaunch()
        showCrashReport()
        setupUpdates()
        handleInstallStatus(intent)

        applyInsets()

        setupSpinner(engine, ENGINES, ENGINE_IDS.entries.firstOrNull { it.value == prefs.engine }?.key ?: 2) {
            prefs.engine = ENGINE_IDS[it] ?: "webrtc"
        }
        setupSpinner(resolution, RESOLUTIONS, prefs.scalePercent) { prefs.scalePercent = it }
        setupSpinner(quality, QUALITIES, prefs.jpegQuality) { prefs.jpegQuality = it }
        setupSpinner(fps, FPS, prefs.maxFps) { picked ->
            if (picked >= 90 && picked != prefs.maxFps) {
                Toast.makeText(
                    this,
                    "90-120 fps needs a recent phone and good Wi-Fi; lower the resolution if it can't keep up. " +
                        "The app shows the real fps while sharing.",
                    Toast.LENGTH_LONG
                ).show()
            }
            prefs.maxFps = picked
        }
        pin.setText(prefs.pin)
        port.setText(prefs.port.toString())
        audio.isChecked = prefs.audio
        if (Build.VERSION.SDK_INT < 29) {
            audio.isChecked = false
            audio.isEnabled = false
            audio.text = "Share sound (needs Android 10 or newer)"
        }
        audio.setOnCheckedChangeListener { _, checked -> prefs.audio = checked }

        startStop.setOnClickListener {
            if (UiState.running) {
                startService(Intent(this, ScreenShareService::class.java).setAction(ScreenShareService.ACTION_STOP))
            } else {
                beginSharing()
            }
            handler.postDelayed({ refresh() }, 300)
        }
        pause.setOnClickListener {
            val action = if (UiState.paused) ScreenShareService.ACTION_RESUME else ScreenShareService.ACTION_PAUSE
            startService(Intent(this, ScreenShareService::class.java).setAction(action))
            handler.postDelayed({ refresh() }, 200)
        }
    }

    // ---------------------------------------------------------------- updates

    private var latest: Updater.Release? = null
    @Volatile private var updating = false

    private fun setupUpdates() {
        val versionLine = findViewById<TextView>(R.id.versionLine)
        versionLine.text = "Version ${Updater.installedVersionName(this)} · Check for updates"
        versionLine.setOnClickListener { checkForUpdates(manual = true) }
        findViewById<Button>(R.id.updateButton).setOnClickListener { startUpdate() }
        checkForUpdates(manual = false)
    }

    private fun checkForUpdates(manual: Boolean) {
        val versionLine = findViewById<TextView>(R.id.versionLine)
        if (manual) versionLine.text = "Checking for updates…"
        Thread {
            val rel = Updater.fetchLatest()
            runOnUiThread {
                if (isFinishing) return@runOnUiThread
                val current = Updater.installedVersionCode(this)
                versionLine.text = "Version ${Updater.installedVersionName(this)} · Check for updates"
                when {
                    rel == null -> if (manual) Toast.makeText(this, "Couldn't check for updates. Updates need an internet connection.", Toast.LENGTH_LONG).show()
                    rel.versionCode > current -> showUpdate(rel)
                    manual -> Toast.makeText(this, "You have the newest version.", Toast.LENGTH_SHORT).show()
                }
            }
        }.start()
    }

    private fun showUpdate(rel: Updater.Release) {
        latest = rel
        findViewById<View>(R.id.updateCard).visibility = View.VISIBLE
        findViewById<TextView>(R.id.updateTitle).text = "Update available: ${rel.tag}"
        findViewById<TextView>(R.id.updateText).text =
            "You have ${Updater.installedVersionName(this)}. The download uses the internet " +
                "(about ${maxOf(1, (rel.sizeBytes + 500_000) / 1_000_000)} MB)."
    }

    private fun startUpdate() {
        val rel = latest ?: return
        if (updating) return
        if (UiState.running) {
            Toast.makeText(this, "Stop sharing first, then update.", Toast.LENGTH_LONG).show()
            return
        }
        if (Build.VERSION.SDK_INT >= 26 && !packageManager.canRequestPackageInstalls()) {
            Toast.makeText(this, "Allow ShareScreen Local to install updates, then come back and tap Update now.", Toast.LENGTH_LONG).show()
            try {
                startActivity(
                    Intent(android.provider.Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, android.net.Uri.parse("package:$packageName"))
                )
            } catch (_: Exception) {
            }
            return
        }
        updating = true
        val button = findViewById<Button>(R.id.updateButton)
        button.isEnabled = false
        button.text = "Downloading…"
        Thread {
            try {
                val apk = Updater.download(this, rel) { pct -> runOnUiThread { button.text = "Downloading… $pct%" } }
                runOnUiThread { button.text = "Installing…" }
                Updater.install(this, apk)
            } catch (e: Exception) {
                runOnUiThread {
                    updating = false
                    button.isEnabled = true
                    button.text = "Update now"
                    Toast.makeText(this, "Update failed: ${e.message}", Toast.LENGTH_LONG).show()
                }
            }
        }.start()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleInstallStatus(intent)
    }

    private fun handleInstallStatus(intent: Intent?) {
        if (intent?.action != Updater.ACTION_INSTALL_STATUS) return
        val status = intent.getIntExtra(android.content.pm.PackageInstaller.EXTRA_STATUS, Int.MIN_VALUE)
        val button = findViewById<Button>(R.id.updateButton)
        when (status) {
            android.content.pm.PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                val confirm: Intent? = if (Build.VERSION.SDK_INT >= 33) {
                    intent.getParcelableExtra(Intent.EXTRA_INTENT, Intent::class.java)
                } else {
                    @Suppress("DEPRECATION") intent.getParcelableExtra<Intent>(Intent.EXTRA_INTENT)
                }
                if (confirm != null) {
                    try { startActivity(confirm.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) } catch (_: Exception) {}
                }
            }
            android.content.pm.PackageInstaller.STATUS_SUCCESS -> {
                updating = false
                Toast.makeText(this, "Updated!", Toast.LENGTH_SHORT).show()
            }
            else -> {
                updating = false
                button.isEnabled = true
                button.text = "Update now"
                val msg = intent.getStringExtra(android.content.pm.PackageInstaller.EXTRA_STATUS_MESSAGE) ?: ""
                val conflict = status == android.content.pm.PackageInstaller.STATUS_FAILURE_CONFLICT ||
                    msg.contains("signature", ignoreCase = true) || msg.contains("conflict", ignoreCase = true)
                val text = if (conflict) {
                    "This update can't replace the installed app (different signature). Uninstall the app once, then install the new version from the release page."
                } else if (status == android.content.pm.PackageInstaller.STATUS_FAILURE_ABORTED) {
                    "Update cancelled."
                } else {
                    "Update failed. $msg"
                }
                Toast.makeText(this, text, Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun showCrashReport() {
        val file = java.io.File(filesDir, App.CRASH_FILE)
        if (!file.exists()) return
        val report = try { file.readText() } catch (_: Exception) { return }
        val card = findViewById<View>(R.id.crashCard)
        findViewById<TextView>(R.id.crashText).text = report
        val title = report.lineSequence().firstOrNull()?.takeIf { it.startsWith("!") }?.drop(1)
        findViewById<TextView>(R.id.crashTitle).text = title ?: "The app crashed last time"
        card.visibility = View.VISIBLE
        findViewById<Button>(R.id.crashCopy).setOnClickListener {
            val cm = getSystemService(Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
            cm.setPrimaryClip(android.content.ClipData.newPlainText("ShareScreen Local crash report", report))
            Toast.makeText(this, "Crash report copied. Paste it in a message.", Toast.LENGTH_LONG).show()
        }
        findViewById<Button>(R.id.crashDismiss).setOnClickListener {
            file.delete()
            card.visibility = View.GONE
        }
    }

    /** Adds [text] to the saved crash report (keeps any Java crash the other process wrote). */
    private fun saveCrashReport(headline: String, text: String) {
        val file = java.io.File(filesDir, App.CRASH_FILE)
        val existing = try { if (file.exists()) file.readText() else "" } catch (_: Exception) { "" }
        try {
            file.writeText("!$headline\n$text" + if (existing.isNotBlank()) "\n\n----\n$existing" else "")
        } catch (_: Exception) {
        }
    }

    /**
     * After the app was closed by a crash (native crashes included, Android 11+), save the
     * report, and if WebRTC was in use, switch to the MP4 engine so the next try works.
     */
    private fun collectCrashOnLaunch() {
        val serviceUp = shareServiceRunning()
        val report = Diag.collectExitReport(this)
        val unfinishedRtc = !serviceUp && Diag.lastRunWasUnfinishedWebRtc(this)
        if (report == null && !unfinishedRtc) return
        val steps = Diag.steps(this)
        val switched = unfinishedRtc && switchAwayFromWebRtc()
        if (unfinishedRtc) Diag.step("stopped (crash handled)")
        val headline = if (switched) "WebRTC crashed: switched to the MP4 engine" else "The app crashed last time"
        saveCrashReport(
            headline,
            (if (switched) "The WebRTC engine crashed on this phone, so the app now uses the Fast (MP4) engine. You can switch back in Settings.\n\n" else "") +
                (report?.text ?: "") + "\nLast steps:\n" + steps
        )
    }

    /** Sets the engine to MP4 if it was WebRTC; true if it changed. */
    private fun switchAwayFromWebRtc(): Boolean {
        if (prefs.engine != "webrtc") return false
        prefs.engine = "h264"
        if (::engine.isInitialized) engine.setSelection(ENGINES.indexOfFirst { it.first == 1 })
        return true
    }

    @Suppress("DEPRECATION")
    private fun shareServiceRunning(): Boolean = try {
        val am = getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        am.getRunningServices(50).any { it.service.className == ScreenShareService::class.java.name && it.foreground }
    } catch (_: Exception) {
        false
    }

    /** The sharing process ended without stopping normally (crash, or killed by Android). */
    private fun onShareDied() {
        val steps = Diag.steps(this)
        if (steps.contains("stopped")) {
            // It stopped normally; we only missed its last report.
            UiState.running = false
            startingSince = 0L
            return
        }
        UiState.running = false
        UiState.receivedAt = 0L
        startingSince = 0L
        val wasRtc = steps.contains("engine: webrtc")
        val switched = wasRtc && switchAwayFromWebRtc()
        Diag.step("stopped (crash handled)")
        val msg = if (switched) {
            "The WebRTC engine crashed on this phone, so the app switched to the Fast (MP4) engine. Tap Start sharing to try again."
        } else {
            "Sharing stopped unexpectedly. Tap Start sharing to try again; if it keeps happening, pick another engine in Settings."
        }
        localError = msg
        // Give Android a moment to record how the process ended, then save the report.
        handler.postDelayed({
            val report = Diag.collectExitReport(this)
            saveCrashReport(
                if (switched) "WebRTC crashed: switched to the MP4 engine" else "Sharing crashed",
                msg + "\n\n" + (report?.text ?: "") + "\nLast steps:\n" + steps
            )
            showCrashReport()
        }, 1500)
        refresh()
    }

    /** Called every second: notices when the sharing process is gone without saying so. */
    private fun checkShareHealth() {
        val now = SystemClock.elapsedRealtime()
        if (startingSince > 0L) {
            if (now - startingSince > 6000 && !shareServiceRunning()) onShareDied()
            else if (now - startingSince > 30000) startingSince = 0L
            return
        }
        if (UiState.running && now - UiState.receivedAt > 3500 && !shareServiceRunning()) onShareDied()
    }

    // ---------------------------------------------------------------- idle server

    private fun updateIdleServer() {
        val want = resumed && !UiState.running && startingSince == 0L
        val p = prefs.port
        if (!want || (idleServer != null && idlePort != p)) stopIdleServer()
        if (!want || idleServer != null) return
        val now = SystemClock.elapsedRealtime()
        if (now < idleRetryAt) return
        try {
            val html = assets.open("index.html").use { it.readBytes() }
            val srv = HttpServer(p, prefs.pin, html, FrameHub(), null, 48000, 2)
            srv.start()
            idleServer = srv
            idlePort = p
        } catch (_: Exception) {
            idleRetryAt = now + 2000 // the sharing service may still hold the port for a moment
        }
    }

    private fun stopIdleServer() {
        idleServer?.stop()
        idleServer = null
    }

    private fun applyInsets() {
        if (Build.VERSION.SDK_INT >= 30) {
            window.setDecorFitsSystemWindows(false)
            val root = findViewById<View>(R.id.root)
            root.setOnApplyWindowInsetsListener { v, insets ->
                val bars = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
                val ime = insets.getInsets(WindowInsets.Type.ime())
                v.setPadding(bars.left, bars.top, bars.right, maxOf(bars.bottom, ime.bottom))
                insets
            }
        }
    }

    private fun setupSpinner(spinner: Spinner, options: List<Pair<Int, String>>, current: Int, onPick: (Int) -> Unit) {
        val adapter = ArrayAdapter(this, android.R.layout.simple_spinner_item, options.map { it.second })
        adapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
        spinner.adapter = adapter
        val idx = options.indexOfFirst { it.first == current }.let { if (it < 0) options.size / 2 else it }
        spinner.setSelection(idx)
        spinner.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                onPick(options[position].first)
            }
            override fun onNothingSelected(parent: AdapterView<*>?) {}
        }
    }

    override fun onResume() {
        super.onResume()
        resumed = true
        val filter = IntentFilter(Status.ACTION)
        if (Build.VERSION.SDK_INT >= 33) registerReceiver(statusReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
        else @Suppress("UnspecifiedRegisterReceiverFlag") registerReceiver(statusReceiver, filter)
        // Reports may have been missed while in the background: check the service directly.
        if (UiState.running && !shareServiceRunning()) onShareDied()
        if (!UiState.running && startingSince == 0L && shareServiceRunning()) UiState.running = true
        handler.post(ticker)
    }

    override fun onPause() {
        super.onPause()
        resumed = false
        try { unregisterReceiver(statusReceiver) } catch (_: Exception) {}
        handler.removeCallbacks(ticker)
        saveTextSettings()
        stopIdleServer()
    }

    private fun saveTextSettings(): Boolean {
        val p = port.text.toString().trim().toIntOrNull()
        if (p == null || p < 1024 || p > 65535) {
            port.error = "Use a number from 1024 to 65535"
            return false
        }
        prefs.port = p
        val pinText = pin.text.toString().trim()
        if (pinText.isNotEmpty() && pinText.length < 4) {
            pin.error = "Use at least 4 digits, or leave empty"
            return false
        }
        prefs.pin = pinText
        return true
    }

    // ---------------------------------------------------------------- start flow

    private fun beginSharing() {
        if (!saveTextSettings()) return
        localError = null
        UiState.error = null
        shownError = null
        val needed = mutableListOf<String>()
        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) needed += Manifest.permission.POST_NOTIFICATIONS
        if (prefs.audio && Build.VERSION.SDK_INT >= 29 &&
            checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED
        ) needed += Manifest.permission.RECORD_AUDIO
        if (needed.isNotEmpty()) {
            requestPermissions(needed.toTypedArray(), REQ_PERMS)
        } else {
            askForCapture()
        }
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode != REQ_PERMS) return
        val audioIdx = permissions.indexOf(Manifest.permission.RECORD_AUDIO)
        if (audioIdx >= 0 && grantResults.getOrNull(audioIdx) != PackageManager.PERMISSION_GRANTED) {
            Toast.makeText(this, "Sound won't be shared (microphone permission is needed to capture app sound).", Toast.LENGTH_LONG).show()
        }
        // Sharing works without these permissions, so continue either way.
        askForCapture()
    }

    private fun askForCapture() {
        val mpm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        try {
            @Suppress("DEPRECATION")
            startActivityForResult(mpm.createScreenCaptureIntent(), REQ_CAPTURE)
        } catch (e: Exception) {
            Toast.makeText(this, "Screen capture is not available on this device.", Toast.LENGTH_LONG).show()
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        @Suppress("DEPRECATION")
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != REQ_CAPTURE) return
        if (resultCode != RESULT_OK || data == null) {
            Toast.makeText(this, "Sharing cancelled.", Toast.LENGTH_SHORT).show()
            return
        }
        // Hand the port over to the sharing service.
        startingSince = SystemClock.elapsedRealtime()
        stopIdleServer()
        UiState.error = null
        localError = null
        val intent = Intent(this, ScreenShareService::class.java)
            .setAction(ScreenShareService.ACTION_START)
            .putExtra(ScreenShareService.EXTRA_RESULT_CODE, resultCode)
            .putExtra(ScreenShareService.EXTRA_RESULT_DATA, data)
        try {
            if (Build.VERSION.SDK_INT >= 26) startForegroundService(intent) else startService(intent)
        } catch (e: Exception) {
            startingSince = 0L
            Toast.makeText(this, "Could not start sharing: ${e.message}", Toast.LENGTH_LONG).show()
        }
        handler.postDelayed({ refresh() }, 500)
    }

    // ---------------------------------------------------------------- UI refresh

    private fun refresh() {
        checkShareHealth()
        updateIdleServer()
        val running = UiState.running
        val starting = !running && startingSince > 0L
        val paused = UiState.paused
        val viewers = UiState.viewers
        val portNum = when {
            running -> UiState.port
            idleServer != null -> idlePort
            else -> port.text.toString().toIntOrNull() ?: prefs.port
        }

        if (running) {
            status.text = if (paused) "Paused" else "Sharing"
            status.setTextColor(if (paused) getColor(R.color.muted) else getColor(R.color.live))
            val v = when (viewers) { 0 -> "No one is watching yet"; 1 -> "1 viewer watching"; else -> "$viewers viewers watching" }
            val f = UiState.fps
            val parts = mutableListOf(v)
            if (!paused) parts += if (f > 0) "$f fps" else "screen still"
            val kbps = UiState.kbps
            if (!paused && kbps > 0) parts += String.format("%.1f Mbps", kbps / 1000.0)
            if (UiState.limited) parts += "busy Wi-Fi: quality lowered"
            if (UiState.audio) parts += "sound on"
            when (UiState.mode) {
                "webrtc" -> parts += "WebRTC"
                "h264" -> parts += "MP4"
                "jpeg" -> parts += "JPEG"
            }
            statusDetail.text = parts.joinToString(" · ")
            startStop.text = "Stop sharing"
            startStop.setBackgroundResource(R.drawable.btn_danger)
            pause.visibility = View.VISIBLE
            pause.text = if (paused) "Resume" else "Pause (hide screen)"
        } else if (starting) {
            status.text = "Starting…"
            status.setTextColor(getColor(R.color.text))
            statusDetail.text = "Getting the screen ready."
            startStop.text = "Start sharing"
            startStop.setBackgroundResource(R.drawable.btn_primary)
            pause.visibility = View.GONE
        } else {
            status.text = "Not sharing"
            status.setTextColor(getColor(R.color.text))
            statusDetail.text = "Tap Start sharing to begin."
            startStop.text = "Start sharing"
            startStop.setBackgroundResource(R.drawable.btn_primary)
            pause.visibility = View.GONE
        }

        val err = localError ?: UiState.error
        if (err != null && !running) {
            statusDetail.text = err
        }
        if (err != null && err != shownError) {
            shownError = err
            Toast.makeText(this, err, Toast.LENGTH_LONG).show()
        }

        val enabled = !running && !starting
        for (v in listOf(engine, resolution, quality, fps, pin, port)) v.isEnabled = enabled
        audio.isEnabled = enabled && Build.VERSION.SDK_INT >= 29
        settingsLocked.visibility = if (running) View.VISIBLE else View.GONE

        val addrs = NetUtil.localAddresses()
        if (addrs.isEmpty()) {
            addresses.text = "Not connected.\nJoin a Wi-Fi network or turn on Hotspot."
            addresses.setTextColor(getColor(R.color.danger))
            setQr(null)
        } else {
            addresses.setTextColor(getColor(R.color.accent))
            val list = addrs.joinToString("\n") { "${it.label}:\nhttp://${it.ip}:$portNum" }
            addresses.text = if (running) list
            else "$list\n\nViewers can open this now: the picture appears by itself when you tap Start sharing."
            setQr("http://${addrs.first().ip}:$portNum")
        }

        val ok = UiState.selfTestOk
        if (!running || ok == null) {
            selfTest.visibility = View.GONE
        } else {
            selfTest.visibility = View.VISIBLE
            if (ok) {
                selfTest.setTextColor(getColor(R.color.live))
                selfTest.text = "✓ Self-test passed: the sharing server answers on this phone.\n" +
                    "If a viewer still can't connect: check they're on the same Wi-Fi (not mobile data or a guest network), " +
                    "type the address exactly with http:// and the :$portNum part, and turn off any VPN. " +
                    "Some routers block phones from reaching each other; if so, use this phone's hotspot instead."
            } else {
                selfTest.setTextColor(getColor(R.color.danger))
                selfTest.text = "✗ Self-test failed: the server doesn't answer at ${UiState.selfTestDetail}. " +
                    "Stop and start sharing again, or pick another port in Settings."
            }
        }
    }

    private fun setQr(url: String?) {
        if (url == lastQrUrl) return
        lastQrUrl = url
        if (url == null) {
            qr.setImageDrawable(null)
            qr.visibility = View.GONE
            return
        }
        try {
            val size = 512
            val matrix = QRCodeWriter().encode(url, BarcodeFormat.QR_CODE, size, size, mapOf(EncodeHintType.MARGIN to 1))
            val pixels = IntArray(size * size)
            for (y in 0 until size) for (x in 0 until size) {
                pixels[y * size + x] = if (matrix[x, y]) Color.BLACK else Color.WHITE
            }
            val bmp = Bitmap.createBitmap(pixels, size, size, Bitmap.Config.ARGB_8888)
            qr.setImageBitmap(bmp)
            qr.visibility = View.VISIBLE
        } catch (_: Exception) {
            qr.visibility = View.GONE
        }
    }
}
