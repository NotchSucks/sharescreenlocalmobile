package com.sharescreen.local

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioPlaybackCaptureConfiguration
import android.media.AudioRecord
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import android.util.DisplayMetrics
import android.view.Display
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Foreground service that captures the screen with MediaProjection, encodes frames
 * as JPEG and serves them (plus optional audio) over the local network.
 */
class ScreenShareService : Service() {

    companion object {
        const val ACTION_START = "com.sharescreen.local.START"
        const val ACTION_STOP = "com.sharescreen.local.STOP"
        const val ACTION_PAUSE = "com.sharescreen.local.PAUSE"
        const val ACTION_RESUME = "com.sharescreen.local.RESUME"
        const val EXTRA_RESULT_CODE = "resultCode"
        const val EXTRA_RESULT_DATA = "resultData"

        private const val CHANNEL_ID = "sharing"
        private const val NOTIFICATION_ID = 1
        private const val SAMPLE_RATE = 48000
        private const val CHANNELS = 2
    }

    private lateinit var prefs: Prefs
    private val mainHandler = Handler(Looper.getMainLooper())

    private var projection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var imageReader: ImageReader? = null
    private var captureThread: HandlerThread? = null
    private var captureHandler: Handler? = null
    private var encoderThreads: List<Thread> = emptyList()
    private var audioThread: Thread? = null
    private var server: HttpServer? = null
    private var frameHub: FrameHub? = null
    private var audioHub: AudioHub? = null
    private var videoHub: VideoHub? = null
    @Volatile private var h264: H264Encoder? = null
    @Volatile private var rtc: RtcEngine? = null
    private var wifiLock: WifiManager.WifiLock? = null

    // Capture size (already scaled) and the full-resolution size it was derived from.
    private var capW = 0
    private var capH = 0
    private var dpi = 160

    // Latest captured picture, shared between the capture and encoder threads.
    private val bitmapLock = Object()
    private var latestBitmap: Bitmap? = null
    private var tightBuffer: ByteBuffer? = null
    @Volatile private var dirty = false
    private var captureSeq = 0L // guarded by bitmapLock
    private val paceLock = Object()
    private var nextSlotNs = 0L // guarded by paceLock
    @Volatile private var stopping = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        prefs = Prefs(this)
        createChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START -> handleStart(intent)
            ACTION_STOP -> stopSharing()
            ACTION_PAUSE -> setPaused(true)
            ACTION_RESUME -> setPaused(false)
            else -> if (!ShareState.running) stopSelf()
        }
        return START_NOT_STICKY
    }

    private fun handleStart(intent: Intent) {
        if (ShareState.running) return
        stopping = false
        ShareState.lastError = null
        Diag.clearSteps()
        Diag.step("start: ${Updater.installedVersionName(this)}, Android ${Build.VERSION.RELEASE}, ${Build.MANUFACTURER} ${Build.MODEL}")
        val resultCode = intent.getIntExtra(EXTRA_RESULT_CODE, Activity.RESULT_CANCELED)
        val data: Intent? = if (Build.VERSION.SDK_INT >= 33) {
            intent.getParcelableExtra(EXTRA_RESULT_DATA, Intent::class.java)
        } else {
            @Suppress("DEPRECATION") intent.getParcelableExtra<Intent>(EXTRA_RESULT_DATA)
        }
        val wantAudio = prefs.audio && Build.VERSION.SDK_INT >= 29 &&
            checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

        // Android 14+: the foreground service must be running before getMediaProjection().
        try {
            val notification = buildNotification()
            if (Build.VERSION.SDK_INT >= 29) {
                var type = ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
                if (wantAudio && Build.VERSION.SDK_INT >= 30) type = type or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
                startForeground(NOTIFICATION_ID, notification, type)
            } else {
                startForeground(NOTIFICATION_ID, notification)
            }
        } catch (e: Exception) {
            fail("Could not start sharing: ${e.message}")
            return
        }

        if (resultCode != Activity.RESULT_OK || data == null) {
            fail("Screen capture permission was not granted.")
            return
        }

        val mpm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        val mp = try {
            mpm.getMediaProjection(resultCode, data)
        } catch (e: Exception) {
            null
        }
        if (mp == null) {
            fail("Could not start screen capture. Please try again.")
            return
        }
        projection = mp
        Diag.step("projection ok")

        val frames = FrameHub().also { frameHub = it }
        val audio = if (wantAudio) AudioHub().also { audioHub = it } else null
        ShareState.port = prefs.port
        ShareState.paused = false
        ShareState.viewers.set(0)

        // Web server first, so a busy port is reported before we start capturing.
        val html = try {
            assets.open("index.html").use { it.readBytes() }
        } catch (e: Exception) {
            "<h1>Viewer page missing</h1>".toByteArray()
        }
        // Engines, best first: WebRTC (+ MP4 fallback for other browsers), then MP4-only
        // hardware H.264, then JPEG. Each falls back to the next if this phone can't do it.
        val fps = prefs.maxFps.coerceIn(1, 120)
        val (fullW0, fullH0) = realDisplaySize()
        var engine = prefs.engine
        Diag.step("engine: $engine, ${fullW0}x$fullH0, ${prefs.scalePercent}%, $fps fps")
        if (engine == "webrtc") {
            try {
                Diag.step("rtc: init")
                RtcEngine.ensureInitialized(this)
                Diag.step("rtc: create engine")
                val hub = VideoHub { rtc?.requestMseKeyFrame() }
                hub.countsFps = false // fps is counted at capture in this mode
                val (sw, sh) = scaled(fullW0, fullH0)
                val target = H264Encoder.bitrateFor(sw, sh, fps, prefs.jpegQuality)
                rtc = RtcEngine(this, mp, hub, fps, target) { w, h -> H264Encoder.bitrateFor(w, h, fps, prefs.jpegQuality) }
                videoHub = hub
                capW = sw; capH = sh
                Diag.step("rtc: engine ready")
            } catch (t: Throwable) {
                Diag.step("rtc: failed: $t")
                rtc = null
                engine = "h264"
            }
        }
        if (engine == "h264") {
            val hub = VideoHub { h264?.requestKeyFrame() }
            val (ew, eh) = encoderSize(fullW0, fullH0)
            val enc = H264Encoder.create(ew, eh, fps, H264Encoder.bitrateFor(ew, eh, fps, prefs.jpegQuality), hub)
            if (enc != null) {
                h264 = enc
                videoHub = hub
                capW = ew; capH = eh
            } else {
                ShareState.lastError = "Fast video isn't available on this phone, so compatible (JPEG) mode is used."
            }
        }
        ShareState.mode = when { rtc != null -> "webrtc"; h264 != null -> "h264"; else -> "jpeg" }
        val rtcEngine = rtc
        val srv = HttpServer(
            prefs.port, prefs.pin, html, frames, audio, SAMPLE_RATE, CHANNELS, videoHub, fps,
            if (rtcEngine != null) { offer -> rtcEngine.answer(offer) } else null
        )
        try {
            srv.start()
        } catch (e: Exception) {
            mp.stop()
            projection = null
            fail("Port ${prefs.port} is busy. Pick another port in Settings.")
            return
        }
        server = srv
        ShareState.running = true
        Diag.step("server on port ${prefs.port}, mode ${ShareState.mode}")
        startSelfTest(prefs.port)
        startStatusReports()

        acquireWifiLock()

        val ct = HandlerThread("capture").also { it.start() }
        captureThread = ct
        val handler = Handler(ct.looper)
        captureHandler = handler

        mp.registerCallback(object : MediaProjection.Callback() {
            override fun onStop() {
                mainHandler.post { stopSharing() }
            }

            override fun onCapturedContentResize(width: Int, height: Int) {
                // Android 14+: called at start and whenever the captured area changes size
                // (rotation, or the shared app's window changes when sharing one app).
                handler.post { resizeCapture(width, height) }
            }
        }, handler)

        handler.post { startCapture(fullW0, fullH0) }
        when {
            rtc != null -> startRtcStats()
            h264 != null -> { startRateControl(); startEncoderWatchdog() }
            else -> startEncoder()
        }
        if (audio != null) startAudio(mp, audio)
        updateNotification()
        Status.send(this)
    }

    /** Tells the app screen (another process) how sharing is going, once a second. */
    private fun startStatusReports() {
        Thread({
            while (!stopping) {
                Status.send(this)
                try { Thread.sleep(1000) } catch (_: InterruptedException) { return@Thread }
            }
        }, "status").start()
    }

    // ---------------------------------------------------------------- capture

    private fun realDisplaySize(): Pair<Int, Int> {
        val dm = getSystemService(Context.DISPLAY_SERVICE) as DisplayManager
        val display = dm.getDisplay(Display.DEFAULT_DISPLAY)
        val metrics = DisplayMetrics()
        @Suppress("DEPRECATION")
        display.getRealMetrics(metrics)
        dpi = metrics.densityDpi
        return metrics.widthPixels to metrics.heightPixels
    }

    private fun scaled(fullW: Int, fullH: Int): Pair<Int, Int> {
        val scale = prefs.scalePercent.coerceIn(20, 100) / 100f
        var w = (fullW * scale).toInt()
        var h = (fullH * scale).toInt()
        // Keep the larger side reasonable to protect slow phones and networks.
        val maxSide = 1920
        if (maxOf(w, h) > maxSide) {
            val f = maxSide.toFloat() / maxOf(w, h)
            w = (w * f).toInt(); h = (h * f).toInt()
        }
        w = maxOf(2, w and 1.inv())
        h = maxOf(2, h and 1.inv())
        return w to h
    }

    /** Runs on the capture thread. */
    private fun startCapture(fullW: Int, fullH: Int) {
        val mp = projection ?: return
        val engine = rtc
        if (engine != null) {
            Diag.step("rtc: start capture ${capW}x$capH")
            if (!engine.start(capW, capH, dpi)) {
                Diag.step("rtc: capture failed")
                mainHandler.post { fail("Screen capture failed. Try the Fast (MP4) engine in Settings.") }
            } else {
                Diag.step("sharing started")
            }
            return
        }
        val enc = h264
        if (enc != null) {
            virtualDisplay = try {
                mp.createVirtualDisplay(
                    "ShareScreenLocal", enc.width, enc.height, dpi,
                    DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                    enc.surface, null, captureHandler
                ).also { Diag.step("sharing started") }
            } catch (e: Exception) {
                mainHandler.post { fail("Screen capture failed: ${e.message}") }
                null
            }
            return
        }
        val (w, h) = scaled(fullW, fullH)
        capW = w; capH = h
        val reader = newReader(w, h)
        imageReader = reader
        virtualDisplay = try {
            mp.createVirtualDisplay(
                "ShareScreenLocal", w, h, dpi,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                reader.surface, null, captureHandler
            )
        } catch (e: Exception) {
            mainHandler.post { fail("Screen capture failed: ${e.message}") }
            null
        }
    }

    private fun encoderSize(fullW: Int, fullH: Int): Pair<Int, Int> {
        val (w, h) = scaled(fullW, fullH)
        return H264Encoder.fitSize(w, h)
    }

    /**
     * Runs on the capture thread. Replaces the H.264 encoder (new size, or after a pause).
     * Viewers' streams end and their pages reconnect automatically within a moment.
     */
    private fun restartH264(w: Int, h: Int, startAt: Int = h264?.candidateIndex ?: 0) {
        val vd = virtualDisplay ?: return
        val hub = videoHub ?: return
        val old = h264 ?: return
        val fps = prefs.maxFps.coerceIn(1, 120)
        hub.reset()
        val enc = H264Encoder.create(w, h, fps, H264Encoder.bitrateFor(w, h, fps, prefs.jpegQuality), hub, startAt) ?: return
        try {
            vd.resize(w, h, dpi)
            vd.surface = enc.surface
        } catch (_: Exception) {
        }
        h264 = enc
        capW = w; capH = h
        old.release()
    }

    /** Runs on the capture thread. */
    private fun resizeCapture(fullW: Int, fullH: Int) {
        val vd = virtualDisplay
        if (vd == null && rtc == null) return
        if (fullW <= 0 || fullH <= 0) return
        val engine = rtc
        if (engine != null) {
            val (w, h) = scaled(fullW, fullH)
            capW = w; capH = h
            engine.resize(w, h)
            return
        }
        if (vd == null) return
        if (h264 != null) {
            val (ew, eh) = encoderSize(fullW, fullH)
            if (ew != capW || eh != capH) restartH264(ew, eh)
            return
        }
        val (w, h) = scaled(fullW, fullH)
        if (w == capW && h == capH) return
        capW = w; capH = h
        val old = imageReader
        val reader = newReader(w, h)
        imageReader = reader
        try {
            vd.resize(w, h, dpi)
            vd.surface = reader.surface
        } catch (_: Exception) {
        }
        try { old?.setOnImageAvailableListener(null, null); old?.close() } catch (_: Exception) {}
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        // Before Android 14 we follow screen rotation ourselves.
        if (Build.VERSION.SDK_INT < 34 && ShareState.running) {
            val (w, h) = realDisplaySize()
            captureHandler?.post { resizeCapture(w, h) }
        }
    }

    @SuppressLint("WrongConstant")
    private fun newReader(w: Int, h: Int): ImageReader {
        val reader = ImageReader.newInstance(w, h, PixelFormat.RGBA_8888, 3)
        reader.setOnImageAvailableListener({ r -> onImage(r) }, captureHandler)
        return reader
    }

    /** Copies the newest image into [latestBitmap]; the encoder thread does the rest. */
    private fun onImage(reader: ImageReader) {
        val image = try { reader.acquireLatestImage() } catch (_: Exception) { null } ?: return
        try {
            if (ShareState.paused || stopping) return
            val w = image.width
            val h = image.height
            val plane = image.planes[0]
            val pixelStride = plane.pixelStride
            val rowStride = plane.rowStride
            val src = plane.buffer
            synchronized(bitmapLock) {
                var bmp = latestBitmap
                if (bmp == null || bmp.width != w || bmp.height != h) {
                    bmp?.recycle()
                    bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
                    latestBitmap = bmp
                }
                val tightRow = w * 4
                if (pixelStride == 4 && rowStride == tightRow) {
                    src.rewind()
                    bmp!!.copyPixelsFromBuffer(src)
                } else {
                    var tight = tightBuffer
                    if (tight == null || tight.capacity() != tightRow * h) {
                        tight = ByteBuffer.allocateDirect(tightRow * h).order(ByteOrder.nativeOrder())
                        tightBuffer = tight
                    }
                    tight!!.clear()
                    if (pixelStride == 4) {
                        for (row in 0 until h) {
                            src.limit(row * rowStride + tightRow)
                            src.position(row * rowStride)
                            tight.put(src)
                        }
                        src.clear()
                    } else {
                        for (row in 0 until h) for (col in 0 until w) {
                            val base = row * rowStride + col * pixelStride
                            tight.put(src.get(base)); tight.put(src.get(base + 1))
                            tight.put(src.get(base + 2)); tight.put(src.get(base + 3))
                        }
                    }
                    tight.flip()
                    bmp!!.copyPixelsFromBuffer(tight)
                }
                dirty = true
                bitmapLock.notifyAll()
            }
        } catch (_: Exception) {
        } finally {
            image.close()
        }
    }

    /**
     * Encodes frames to JPEG. At high frame rates one thread can't keep up (a JPEG
     * takes several ms), so several workers encode different frames in parallel.
     * A shared clock spaces them out so together they stay within the fps limit, and
     * a sequence number makes sure an older frame never replaces a newer one.
     */
    private fun startEncoder() {
        val fps = prefs.maxFps.coerceIn(1, 120)
        val cores = Runtime.getRuntime().availableProcessors()
        val workers = when {
            fps >= 120 -> minOf(4, maxOf(1, cores - 2))
            fps >= 60 -> minOf(3, maxOf(1, cores - 2))
            fps >= 30 -> 2
            else -> 1
        }
        val intervalNs = 1_000_000_000L / fps
        val threads = mutableListOf<Thread>()
        repeat(workers) { index ->
            val t = Thread({
                val out = ByteArrayOutputStream(256 * 1024)
                var own: Bitmap? = null
                while (!stopping) {
                    // 1) Wait for our time slot.
                    val slot: Long
                    synchronized(paceLock) {
                        val now = System.nanoTime()
                        slot = maxOf(now, nextSlotNs)
                        nextSlotNs = slot + intervalNs
                    }
                    val waitNs = slot - System.nanoTime()
                    if (waitNs > 0) {
                        try { Thread.sleep(waitNs / 1_000_000, (waitNs % 1_000_000).toInt()) } catch (_: InterruptedException) { break }
                    }
                    // 2) Take a copy of the newest screen picture.
                    var seq = 0L
                    synchronized(bitmapLock) {
                        while (!dirty && !stopping) {
                            try { bitmapLock.wait(1000) } catch (_: InterruptedException) { return@Thread }
                        }
                        if (stopping) return@Thread
                        dirty = false
                        val src = latestBitmap
                        if (src != null && !ShareState.paused) {
                            if (workers == 1) {
                                own = src // single worker: encode in place, no copy needed
                            } else {
                                var b = own
                                if (b == null || b.width != src.width || b.height != src.height) {
                                    b?.recycle()
                                    b = Bitmap.createBitmap(src.width, src.height, Bitmap.Config.ARGB_8888)
                                    own = b
                                }
                                Canvas(b!!).drawBitmap(src, 0f, 0f, null)
                            }
                            seq = ++captureSeq
                        }
                        if (workers == 1 && seq != 0L) {
                            out.reset()
                            own!!.compress(Bitmap.CompressFormat.JPEG, prefs.jpegQuality.coerceIn(20, 95), out)
                        }
                    }
                    if (seq == 0L) continue
                    // 3) Encode (outside the lock when using several workers) and publish.
                    if (workers > 1) {
                        out.reset()
                        own!!.compress(Bitmap.CompressFormat.JPEG, prefs.jpegQuality.coerceIn(20, 95), out)
                    }
                    if (!ShareState.paused) frameHub?.publishIfNewer(seq, out.toByteArray())
                }
                if (workers > 1) own?.recycle()
            }, "jpeg-encoder-$index")
            t.priority = Thread.NORM_PRIORITY + 1
            threads += t
        }
        encoderThreads = threads
        threads.forEach { it.start() }
    }

    private fun pausedFrame(): ByteArray {
        val w = if (capW > 0) capW else 720
        val h = if (capH > 0) capH else 1280
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val c = Canvas(bmp)
        c.drawColor(Color.rgb(16, 18, 22))
        val p = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            textAlign = Paint.Align.CENTER
            textSize = minOf(w, h) / 12f
        }
        c.drawText("Sharing paused", w / 2f, h / 2f, p)
        p.textSize = minOf(w, h) / 22f
        p.color = Color.rgb(160, 166, 176)
        c.drawText("The picture will come back soon", w / 2f, h / 2f + p.textSize * 2f, p)
        val out = ByteArrayOutputStream()
        bmp.compress(Bitmap.CompressFormat.JPEG, 80, out)
        bmp.recycle()
        return out.toByteArray()
    }

    private fun setPaused(paused: Boolean) {
        if (!ShareState.running) return
        ShareState.paused = paused
        Status.send(this)
        if (rtc != null) {
            // The WebRTC engine sends its own "paused" picture while ShareState.paused is set.
            updateNotification()
            return
        }
        if (h264 != null) {
            captureHandler?.post { setPausedH264(paused) }
            updateNotification()
            return
        }
        if (paused) {
            val frame = pausedFrame()
            frameHub?.publishIfNewer(synchronized(bitmapLock) { ++captureSeq }, frame)
            // A frame that was being encoded when we paused could slip out after this
            // one, so send the paused picture once more shortly after.
            mainHandler.postDelayed({
                if (ShareState.running && ShareState.paused) frameHub?.publishIfNewer(synchronized(bitmapLock) { ++captureSeq }, frame)
            }, 400)
        } else {
            // Re-send the current screen right away.
            synchronized(bitmapLock) { dirty = latestBitmap != null; bitmapLock.notifyAll() }
        }
        updateNotification()
    }

    /** WebRTC mode: measure the data rate sent to viewers once a second. */
    private fun startRtcStats() {
        Thread({
            while (!stopping) {
                try { Thread.sleep(1000) } catch (_: InterruptedException) { return@Thread }
                rtc?.pollStats { kbps -> ShareState.rtcKbps = kbps }
            }
        }, "rtc-stats").start()
    }

    /**
     * Some phones' encoders accept the settings but never produce a frame. If nothing comes
     * out within a few seconds, switch to the next encoder on the phone.
     */
    private fun startEncoderWatchdog() {
        captureHandler?.postDelayed(object : Runnable {
            var tries = 0
            override fun run() {
                val enc = h264 ?: return
                if (stopping || ShareState.paused) return
                if (enc.outputFrames > 0) return
                tries++
                if (tries > 4) {
                    ShareState.lastError = "The video encoder isn't working on this phone. Choose the Compatible engine in Settings."
                    return
                }
                restartH264(enc.width, enc.height, enc.candidateIndex + 1)
                captureHandler?.postDelayed(this, 3000)
            }
        }, 3000)
    }

    /**
     * Adapts the encoder bitrate to the network: if a viewer's queue backs up or a viewer
     * had to skip ahead, the bitrate drops quickly; when everyone keeps up it climbs back
     * slowly to the target from the settings. Keeps the picture smooth on busy Wi-Fi.
     */
    private fun startRateControl() {
        Thread({
            var calm = 0
            while (!stopping) {
                try { Thread.sleep(500) } catch (_: InterruptedException) { return@Thread }
                val enc = h264 ?: continue
                val hub = videoHub ?: continue
                if (ShareState.paused || hub.viewerCount() == 0) { hub.takeDrops(); calm = 0; continue }
                val fps = prefs.maxFps.coerceIn(1, 120)
                val drops = hub.takeDrops()
                val backlog = hub.maxBacklog()
                val target = enc.targetBitrate
                val floor = maxOf(800_000, target / 6)
                if (drops > 0 || backlog > maxOf(4, fps / 6)) {
                    enc.setBitrate(maxOf(floor, (enc.currentBitrate * 0.7).toInt()))
                    calm = 0
                } else if (backlog <= 2) {
                    calm++
                    if (calm >= 4 && enc.currentBitrate < target) { // ~2 s of smooth sending
                        enc.setBitrate(minOf(target, (enc.currentBitrate * 1.15).toInt() + 100_000))
                        calm = 2
                    }
                } else {
                    calm = 0
                }
                ShareState.bitrateLimited = enc.currentBitrate < target
            }
        }, "rate-control").start()
    }

    /**
     * H.264 pause: disconnect the screen from the encoder and draw a "paused" picture
     * into it instead. Resume starts a fresh encoder connected to the screen again.
     */
    private fun setPausedH264(paused: Boolean) {
        val vd = virtualDisplay ?: return
        val enc = h264 ?: return
        if (paused) {
            try { vd.surface = null } catch (_: Exception) {}
            drawPausedH264(enc)
        } else {
            restartH264(enc.width, enc.height)
        }
    }

    private fun drawPausedH264(enc: H264Encoder) {
        if (!ShareState.running || !ShareState.paused || h264 !== enc) return
        try {
            val c = if (Build.VERSION.SDK_INT >= 23) enc.surface.lockHardwareCanvas() else enc.surface.lockCanvas(null)
            val w = enc.width.toFloat(); val h = enc.height.toFloat()
            c.drawColor(Color.rgb(16, 18, 22))
            val p = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.WHITE; textAlign = Paint.Align.CENTER; textSize = minOf(w, h) / 12f
            }
            c.drawText("Sharing paused", w / 2f, h / 2f, p)
            p.textSize = minOf(w, h) / 22f
            p.color = Color.rgb(160, 166, 176)
            c.drawText("The picture will come back soon", w / 2f, h / 2f + p.textSize * 2f, p)
            enc.surface.unlockCanvasAndPost(c)
        } catch (_: Exception) {
        }
        // Redraw now and then so viewers who join during the pause get a picture too.
        captureHandler?.postDelayed({ drawPausedH264(enc) }, 1000)
    }

    // ---------------------------------------------------------------- audio

    @SuppressLint("MissingPermission")
    private fun startAudio(mp: MediaProjection, hub: AudioHub) {
        if (Build.VERSION.SDK_INT < 29) return
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) return
        val record = try {
            val config = AudioPlaybackCaptureConfiguration.Builder(mp)
                .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
                .addMatchingUsage(AudioAttributes.USAGE_GAME)
                .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
                .build()
            val format = AudioFormat.Builder()
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .setSampleRate(SAMPLE_RATE)
                .setChannelMask(AudioFormat.CHANNEL_IN_STEREO)
                .build()
            val minBuf = AudioRecord.getMinBufferSize(SAMPLE_RATE, AudioFormat.CHANNEL_IN_STEREO, AudioFormat.ENCODING_PCM_16BIT)
            AudioRecord.Builder()
                .setAudioFormat(format)
                .setBufferSizeInBytes(maxOf(minBuf * 2, SAMPLE_RATE * CHANNELS * 2 / 5))
                .setAudioPlaybackCaptureConfig(config)
                .build()
        } catch (e: Exception) {
            ShareState.lastError = "Sound could not be shared on this phone."
            return
        }
        if (record.state != AudioRecord.STATE_INITIALIZED) {
            record.release()
            ShareState.lastError = "Sound could not be shared on this phone."
            return
        }
        val t = Thread({
            try {
                record.startRecording()
                ShareState.audioActive = true
                val chunk = ByteArray(SAMPLE_RATE / 50 * CHANNELS * 2) // 20 ms
                while (!stopping) {
                    val n = record.read(chunk, 0, chunk.size)
                    if (n < 0) break
                    if (n > 0 && !ShareState.paused) hub.publish(chunk.copyOf(n))
                }
            } catch (_: Exception) {
            } finally {
                ShareState.audioActive = false
                try { record.stop() } catch (_: Exception) {}
                record.release()
            }
        }, "audio-capture")
        t.priority = Thread.MAX_PRIORITY
        audioThread = t
        t.start()
    }

    // ---------------------------------------------------------------- self-test

    /**
     * Every few seconds, connect to our own server through each local address, the same
     * way a viewer would. This tells the user whether a problem is on this phone or in
     * the network (e.g. a router that blocks devices from reaching each other).
     */
    private fun startSelfTest(port: Int) {
        ShareState.selfTestOk = null
        ShareState.selfTestDetail = null
        Thread({
            while (!stopping) {
                val addrs = NetUtil.localAddresses()
                if (addrs.isEmpty()) {
                    ShareState.selfTestOk = null
                    ShareState.selfTestDetail = null
                } else {
                    val failed = addrs.filter { !probe(it.ip, port) }
                    ShareState.selfTestOk = failed.isEmpty()
                    ShareState.selfTestDetail = failed.joinToString(", ") { "${it.ip}:$port" }
                }
                var waited = 0
                while (!stopping && waited < 8000) {
                    try { Thread.sleep(250) } catch (_: InterruptedException) { return@Thread }
                    waited += 250
                }
            }
        }, "self-test").start()
    }

    private fun probe(ip: String, port: Int): Boolean = try {
        java.net.Socket().use { s ->
            s.connect(java.net.InetSocketAddress(ip, port), 2000)
            s.soTimeout = 3000
            s.getOutputStream().write("GET /info HTTP/1.1\r\nHost: $ip\r\nConnection: close\r\n\r\n".toByteArray())
            s.getOutputStream().flush()
            val head = ByteArray(12)
            var n = 0
            val input = s.getInputStream()
            while (n < head.size) {
                val r = input.read(head, n, head.size - n)
                if (r < 0) break
                n += r
            }
            String(head, 0, n, Charsets.ISO_8859_1).startsWith("HTTP/1.1 200")
        }
    } catch (_: Exception) {
        false
    }

    // ---------------------------------------------------------------- lifecycle

    private fun acquireWifiLock() {
        try {
            val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
            @Suppress("DEPRECATION")
            val mode = if (Build.VERSION.SDK_INT >= 29) WifiManager.WIFI_MODE_FULL_LOW_LATENCY else WifiManager.WIFI_MODE_FULL_HIGH_PERF
            wifiLock = wm.createWifiLock(mode, "ShareScreenLocal").also {
                it.setReferenceCounted(false)
                it.acquire()
            }
        } catch (_: Exception) {
        }
    }

    private fun fail(message: String) {
        ShareState.lastError = message
        stopSharing()
    }

    private fun stopSharing() {
        if (!stopping || ShareState.running) Diag.step("stopped")
        stopping = true
        ShareState.running = false
        ShareState.paused = false
        ShareState.audioActive = false
        ShareState.selfTestOk = null
        ShareState.selfTestDetail = null
        synchronized(bitmapLock) { bitmapLock.notifyAll() }
        server?.stop(); server = null
        frameHub?.close(); frameHub = null
        audioHub?.close(); audioHub = null
        encoderThreads.forEach { it.interrupt() }; encoderThreads = emptyList()
        audioThread = null // exits on its own once `stopping` is set
        videoHub?.close(); videoHub = null
        val engine = rtc
        rtc = null
        if (engine != null) Thread({ try { engine.stop() } catch (_: Exception) {} }, "rtc-stop").start()
        ShareState.rtcKbps = 0
        val enc = h264
        h264 = null
        val handler = captureHandler
        val vd = virtualDisplay
        val reader = imageReader
        virtualDisplay = null; imageReader = null
        val mp = projection
        projection = null
        if (handler != null) {
            handler.post {
                try { vd?.release() } catch (_: Exception) {}
                enc?.release()
                try { reader?.setOnImageAvailableListener(null, null); reader?.close() } catch (_: Exception) {}
                synchronized(bitmapLock) { latestBitmap?.recycle(); latestBitmap = null }
                captureThread?.quitSafely()
            }
        } else {
            try { vd?.release() } catch (_: Exception) {}
            enc?.release()
        }
        try { mp?.stop() } catch (_: Exception) {}
        try { wifiLock?.release() } catch (_: Exception) {}
        wifiLock = null
        ShareState.viewers.set(0)
        stopForeground(STOP_FOREGROUND_REMOVE)
        Status.send(this)
        stopSelf()
    }

    override fun onDestroy() {
        if (ShareState.running) stopSharing()
        super.onDestroy()
    }

    // ---------------------------------------------------------------- notification

    private fun createChannel() {
        if (Build.VERSION.SDK_INT >= 26) {
            val nm = getSystemService(NotificationManager::class.java)
            val ch = NotificationChannel(CHANNEL_ID, "Screen sharing", NotificationManager.IMPORTANCE_LOW)
            ch.description = "Shown while your screen is being shared"
            ch.setShowBadge(false)
            nm.createNotificationChannel(ch)
        }
    }

    private fun servicePending(action: String, code: Int): PendingIntent =
        PendingIntent.getService(
            this, code, Intent(this, ScreenShareService::class.java).setAction(action),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

    private fun buildNotification(): Notification {
        val open = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val addr = NetUtil.localAddresses().firstOrNull()
        val url = if (addr != null) "http://${addr.ip}:${prefs.port}" else "Connect to Wi-Fi or turn on hotspot"
        val builder = if (Build.VERSION.SDK_INT >= 26) Notification.Builder(this, CHANNEL_ID)
        else @Suppress("DEPRECATION") Notification.Builder(this)
        val paused = ShareState.paused
        builder.setSmallIcon(R.drawable.ic_stat_share)
            .setContentTitle(if (paused) "Screen sharing paused" else "Sharing your screen")
            .setContentText(url)
            .setContentIntent(open)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setCategory(Notification.CATEGORY_SERVICE)
        @Suppress("DEPRECATION")
        builder.addAction(
            Notification.Action.Builder(
                null,
                if (paused) "Resume" else "Pause",
                servicePending(if (paused) ACTION_RESUME else ACTION_PAUSE, 1)
            ).build()
        )
        @Suppress("DEPRECATION")
        builder.addAction(Notification.Action.Builder(null, "Stop", servicePending(ACTION_STOP, 2)).build())
        if (Build.VERSION.SDK_INT >= 31) {
            builder.setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE)
        }
        return builder.build()
    }

    private fun updateNotification() {
        if (!ShareState.running) return
        try {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            nm.notify(NOTIFICATION_ID, buildNotification())
        } catch (_: Exception) {
        }
    }
}
