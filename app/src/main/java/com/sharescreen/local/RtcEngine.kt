package com.sharescreen.local

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.projection.MediaProjection
import android.opengl.GLES20
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.view.Surface
import org.webrtc.CapturerObserver
import org.webrtc.DefaultVideoDecoderFactory
import org.webrtc.DefaultVideoEncoderFactory
import org.webrtc.EglBase
import org.webrtc.GlRectDrawer
import org.webrtc.JavaI420Buffer
import org.webrtc.MediaConstraints
import org.webrtc.PeerConnection
import org.webrtc.PeerConnectionFactory
import org.webrtc.RtpParameters
import org.webrtc.SdpObserver
import org.webrtc.SessionDescription
import org.webrtc.SurfaceTextureHelper
import org.webrtc.VideoFrame
import org.webrtc.VideoFrameDrawer
import org.webrtc.VideoSink
import org.webrtc.VideoSource
import org.webrtc.VideoTrack
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * WebRTC engine: the lowest-delay way to get video into a browser from a plain http:// page.
 *
 *  screen -> VirtualDisplay -> SurfaceTexture (GPU) -> WebRTC hardware H.264 encoder
 *         -> RTP over UDP (retransmits only what's lost, built-in congestion control)
 *         -> browser's real-time video pipeline (minimal jitter buffer)
 *
 * The same GPU frames can also feed [MseBridge], an extra encoder for viewers whose browser
 * can't do WebRTC; it only runs while such viewers are connected.
 */
class RtcEngine(
    private val context: Context,
    private val projection: MediaProjection,
    private val videoHub: VideoHub,
    private val maxFps: Int,
    private val targetBitrate: Int,
    private val mseBitrate: (Int, Int) -> Int,
) {
    companion object {
        private var initialized = false
        const val MAX_PEERS = 6

        /** Loads the native library once. Throws if WebRTC can't run on this device. */
        @Synchronized
        fun ensureInitialized(context: Context) {
            if (initialized) return
            PeerConnectionFactory.initialize(
                PeerConnectionFactory.InitializationOptions.builder(context.applicationContext)
                    .createInitializationOptions()
            )
            initialized = true
        }
    }

    private val eglBase: EglBase = EglBase.create()
    private val factory: PeerConnectionFactory
    private val textureHelper: SurfaceTextureHelper
    private val source: VideoSource
    private val track: VideoTrack
    private var virtualDisplay: VirtualDisplay? = null
    private var surface: Surface? = null
    private val peers = ConcurrentHashMap<Int, Peer>()
    private val nextPeerId = AtomicInteger(1)
    @Volatile private var stopped = false
    @Volatile var capW = 0; private set
    @Volatile var capH = 0; private set
    private var dpi = 160
    private val bridge = MseBridge()

    @Volatile private var lastFrameAtMs = 0L
    @Volatile private var forcing = false
    @Volatile private var pausedFrame: VideoFrame.I420Buffer? = null
    private val timerThread = HandlerThread("rtc-timer").apply { start() }
    private val timer = Handler(timerThread.looper)

    init {
        val options = PeerConnectionFactory.Options().apply {
            // Never use mobile data, VPNs or loopback for media.
            networkIgnoreMask = PeerConnectionFactory.Options.ADAPTER_TYPE_CELLULAR or
                PeerConnectionFactory.Options.ADAPTER_TYPE_VPN or
                PeerConnectionFactory.Options.ADAPTER_TYPE_LOOPBACK
        }
        Diag.step("rtc: factory")
        factory = PeerConnectionFactory.builder()
            .setOptions(options)
            .setVideoEncoderFactory(DefaultVideoEncoderFactory(eglBase.eglBaseContext, true, true))
            .setVideoDecoderFactory(DefaultVideoDecoderFactory(eglBase.eglBaseContext))
            .createPeerConnectionFactory()
        Diag.step("rtc: texture helper")
        textureHelper = SurfaceTextureHelper.create("screen-capture", eglBase.eglBaseContext)
            ?: throw IllegalStateException("SurfaceTextureHelper unavailable")
        Diag.step("rtc: video source")
        // isScreencast = false: keep the frame rate up (lower resolution first if needed).
        source = factory.createVideoSource(false)
        track = factory.createVideoTrack("screen", source)
        track.setEnabled(true)
        videoHub.onDemand = { bridge.wanted = true }
    }

    // ------------------------------------------------------------------ capture

    private val sink = VideoSink { frame -> onFrame(frame) }

    fun start(width: Int, height: Int, densityDpi: Int): Boolean {
        dpi = densityDpi
        capW = width; capH = height
        source.adaptOutputFormat(width, height, maxFps)
        val ok = CountDownLatch(1)
        var success = false
        textureHelper.handler.post {
            try {
                textureHelper.setTextureSize(width, height)
                val s = Surface(textureHelper.surfaceTexture)
                surface = s
                Diag.step("rtc: virtual display")
                virtualDisplay = projection.createVirtualDisplay(
                    "ShareScreenLocal", width, height, densityDpi,
                    DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, s, null, null
                )
                Diag.step("rtc: capturer started")
                source.capturerObserver.onCapturerStarted(true)
                textureHelper.startListening(sink)
                success = true
            } catch (e: Exception) {
                Diag.step("rtc: start failed: $e")
            }
            ok.countDown()
        }
        ok.await(3, TimeUnit.SECONDS)
        if (success) scheduleTick()
        return success
    }

    /** New capture size (rotation, or Android 14+ app-window sharing). */
    fun resize(width: Int, height: Int) {
        if (stopped || (width == capW && height == capH)) return
        capW = width; capH = height
        source.adaptOutputFormat(width, height, maxFps)
        textureHelper.handler.post {
            try {
                textureHelper.setTextureSize(width, height)
                val vd = virtualDisplay ?: return@post
                vd.resize(width, height, dpi)
                // Re-attaching the surface makes the new size take effect.
                val old = surface
                val s = Surface(textureHelper.surfaceTexture)
                surface = s
                vd.surface = s
                old?.release()
            } catch (_: Exception) {
            }
        }
    }

    @Volatile private var firstFrameLogged = false

    private fun onFrame(frame: VideoFrame) {
        try { onFrameUnsafe(frame) } catch (t: Throwable) { Diag.step("rtc: frame error: $t") }
    }

    private fun onFrameUnsafe(frame: VideoFrame) {
        if (stopped) return
        if (!firstFrameLogged) { firstFrameLogged = true; Diag.step("rtc: first frame ${frame.rotatedWidth}x${frame.rotatedHeight}") }
        val forced = forcing
        forcing = false
        lastFrameAtMs = SystemClock.elapsedRealtime()
        if (ShareState.paused) return
        if (!forced) ShareState.onFrameSent()
        source.capturerObserver.onFrameCaptured(frame)
        bridge.offer(frame)
    }

    /**
     * Every 100 ms: if the screen hasn't changed for a while, re-send the last frame so new
     * viewers get a picture right away and the encoder can sharpen a still image. While
     * paused, send the "paused" picture instead.
     */
    private fun scheduleTick() {
        timer.postDelayed({
            if (stopped) return@postDelayed
            if (ShareState.paused) {
                sendPausedFrame()
            } else if (SystemClock.elapsedRealtime() - lastFrameAtMs > 250) {
                textureHelper.handler.post {
                    if (!stopped) { forcing = true; try { textureHelper.forceFrame() } catch (_: Exception) {} }
                }
            }
            scheduleTick()
        }, if (ShareState.paused) 400L else 100L)
    }

    private fun sendPausedFrame() {
        val w = capW.coerceAtLeast(2) and 1.inv()
        val h = capH.coerceAtLeast(2) and 1.inv()
        var buf = pausedFrame
        if (buf == null || buf.width != w || buf.height != h) {
            buf?.release()
            buf = makePausedBuffer(w, h)
            pausedFrame = buf
        }
        val b: VideoFrame.I420Buffer = buf
        textureHelper.handler.post {
            if (stopped) return@post
            b.retain()
            val frame = VideoFrame(b, 0, System.nanoTime())
            source.capturerObserver.onFrameCaptured(frame)
            bridge.offer(frame)
            frame.release()
        }
    }

    private fun makePausedBuffer(w: Int, h: Int): JavaI420Buffer {
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val c = Canvas(bmp)
        c.drawColor(Color.rgb(16, 18, 22))
        val p = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE; textAlign = Paint.Align.CENTER; textSize = minOf(w, h) / 12f
        }
        c.drawText("Sharing paused", w / 2f, h / 2f, p)
        p.textSize = minOf(w, h) / 22f
        p.color = Color.rgb(160, 166, 176)
        c.drawText("The picture will come back soon", w / 2f, h / 2f + p.textSize * 2f, p)
        val px = IntArray(w * h)
        bmp.getPixels(px, 0, w, 0, 0, w, h)
        bmp.recycle()
        val buf = JavaI420Buffer.allocate(w, h)
        val y = buf.dataY; val u = buf.dataU; val v = buf.dataV
        for (row in 0 until h) for (col in 0 until w) {
            val c0 = px[row * w + col]
            val r = (c0 shr 16) and 0xFF; val g = (c0 shr 8) and 0xFF; val bl = c0 and 0xFF
            y.put(row * buf.strideY + col, (((66 * r + 129 * g + 25 * bl + 128) shr 8) + 16).toByte())
            if (row % 2 == 0 && col % 2 == 0) {
                val i = (row / 2) * buf.strideU + col / 2
                u.put(i, (((-38 * r - 74 * g + 112 * bl + 128) shr 8) + 128).toByte())
                v.put((row / 2) * buf.strideV + col / 2, (((112 * r - 94 * g - 18 * bl + 128) shr 8) + 128).toByte())
            }
        }
        return buf
    }

    // ------------------------------------------------------------------ peers

    private inner class Peer(val id: Int) : PeerConnection.Observer {
        lateinit var pc: PeerConnection
        val gathered = CountDownLatch(1)
        @Volatile var counted = false
        @Volatile var closed = false
        var lastBytes = 0L

        override fun onIceGatheringChange(state: PeerConnection.IceGatheringState) {
            if (state == PeerConnection.IceGatheringState.COMPLETE) gathered.countDown()
        }

        // Called from WebRTC's native threads: an exception escaping here would abort the
        // whole process, so catch everything.
        override fun onConnectionChange(state: PeerConnection.PeerConnectionState) {
            try { connectionChanged(state) } catch (_: Throwable) {}
        }

        private fun connectionChanged(state: PeerConnection.PeerConnectionState) {
            Diag.step("rtc: viewer $id $state")
            when (state) {
                PeerConnection.PeerConnectionState.CONNECTED -> {
                    if (!counted) { counted = true; ShareState.viewers.incrementAndGet() }
                }
                PeerConnection.PeerConnectionState.FAILED,
                PeerConnection.PeerConnectionState.CLOSED -> timer.post { closePeer(this) }
                PeerConnection.PeerConnectionState.DISCONNECTED -> timer.postDelayed({
                    val state = withPc(this) { it.connectionState() }
                    if (state != null && state != PeerConnection.PeerConnectionState.CONNECTED) closePeer(this)
                }, 4000)
                else -> {}
            }
        }

        override fun onSignalingChange(state: PeerConnection.SignalingState) {}
        override fun onIceConnectionChange(state: PeerConnection.IceConnectionState) {}
        override fun onIceConnectionReceivingChange(receiving: Boolean) {}
        override fun onIceCandidate(candidate: org.webrtc.IceCandidate) {}
        override fun onIceCandidatesRemoved(candidates: Array<out org.webrtc.IceCandidate>) {}
        override fun onAddStream(stream: org.webrtc.MediaStream) {}
        override fun onRemoveStream(stream: org.webrtc.MediaStream) {}
        override fun onDataChannel(channel: org.webrtc.DataChannel) {}
        override fun onRenegotiationNeeded() {}
    }

    /**
     * Never call from a WebRTC callback (dispose() there deadlocks). Using a PeerConnection
     * after dispose() crashes in native code, so every use goes through [withPc], which
     * shares this lock.
     */
    private fun closePeer(peer: Peer) {
        synchronized(peer) {
            if (peer.closed) return
            peer.closed = true
            peers.remove(peer.id)
            if (peer.counted) ShareState.viewers.decrementAndGet()
            try { peer.pc.dispose() } catch (_: Throwable) {}
        }
    }

    private inline fun <T> withPc(peer: Peer, block: (PeerConnection) -> T): T? =
        synchronized(peer) { if (peer.closed) null else try { block(peer.pc) } catch (_: Throwable) { null } }

    private open class SdpAdapter : SdpObserver {
        val done = CountDownLatch(1)
        @Volatile var desc: SessionDescription? = null
        @Volatile var error: String? = null
        override fun onCreateSuccess(sdp: SessionDescription) { desc = sdp; done.countDown() }
        override fun onSetSuccess() { done.countDown() }
        override fun onCreateFailure(err: String?) { error = err ?: "create failed"; done.countDown() }
        override fun onSetFailure(err: String?) { error = err ?: "set failed"; done.countDown() }
        fun await(): Boolean = done.await(5, TimeUnit.SECONDS) && error == null
    }

    /**
     * Viewers' offers are answered under the read lock; [stop] takes the write lock before
     * disposing the factory, so nothing touches WebRTC objects after they're freed.
     */
    private val lifeLock = java.util.concurrent.locks.ReentrantReadWriteLock()

    /** Takes the browser's offer and returns our answer (with all our ICE candidates), or null. */
    fun answer(offerSdp: String): String? {
        val lock = lifeLock.readLock()
        if (!lock.tryLock()) return null
        try {
            return answerLocked(offerSdp)
        } catch (t: Throwable) {
            Diag.step("rtc: answer failed: $t")
            return null
        } finally {
            lock.unlock()
        }
    }

    private fun answerLocked(offerSdp: String): String? {
        if (stopped) return null
        if (peers.size >= MAX_PEERS) return null
        val config = PeerConnection.RTCConfiguration(emptyList()).apply {
            sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN
            bundlePolicy = PeerConnection.BundlePolicy.MAXBUNDLE
            rtcpMuxPolicy = PeerConnection.RtcpMuxPolicy.REQUIRE
            tcpCandidatePolicy = PeerConnection.TcpCandidatePolicy.DISABLED
            continualGatheringPolicy = PeerConnection.ContinualGatheringPolicy.GATHER_ONCE
            keyType = PeerConnection.KeyType.ECDSA
            enableDscp = true // Wi-Fi priority queues
            disableIPv6OnWifi = true
        }
        val peer = Peer(nextPeerId.getAndIncrement())
        Diag.step("rtc: viewer ${peer.id} offer")
        val pc = factory.createPeerConnection(config, peer) ?: return null
        peer.pc = pc
        peers[peer.id] = peer
        try {
            val setRemote = SdpAdapter()
            pc.setRemoteDescription(setRemote, SessionDescription(SessionDescription.Type.OFFER, tuneOffer(offerSdp)))
            if (!setRemote.await()) { closePeer(peer); return null }

            val sender = pc.addTrack(track, listOf("screen"))
            try {
                val params = sender.parameters
                params.degradationPreference = RtpParameters.DegradationPreference.MAINTAIN_FRAMERATE
                for (e in params.encodings) {
                    e.maxBitrateBps = targetBitrate
                    e.maxFramerate = maxFps
                    e.networkPriority = 3 // high
                }
                sender.setParameters(params)
            } catch (_: Exception) {
            }
            // Start near the target instead of ramping up from ~300 kbps (blurry first seconds).
            try { pc.setBitrate(1_000_000, minOf(targetBitrate, 8_000_000), targetBitrate) } catch (_: Exception) {}

            val create = SdpAdapter()
            pc.createAnswer(create, MediaConstraints())
            if (!create.await()) { closePeer(peer); return null }
            val setLocal = SdpAdapter()
            pc.setLocalDescription(setLocal, create.desc)
            if (!setLocal.await()) { closePeer(peer); return null }
            peer.gathered.await(2, TimeUnit.SECONDS)
            // Close peers that never connect.
            timer.postDelayed({
                val state = withPc(peer) { it.connectionState() }
                if (state != null && state != PeerConnection.PeerConnectionState.CONNECTED) closePeer(peer)
            }, 15000)
            val sdp = withPc(peer) { it.localDescription?.description }
            Diag.step("rtc: viewer ${peer.id} answered: ${sdp != null}")
            return sdp
        } catch (_: Exception) {
            closePeer(peer)
            return null
        }
    }

    /** Asks the sender side to start at a good bitrate (x-google-* hints on H.264/VP8). */
    private fun tuneOffer(sdp: String): String {
        val startKbps = minOf(targetBitrate, 8_000_000) / 1000
        val maxKbps = targetBitrate / 1000
        val hint = "x-google-start-bitrate=$startKbps;x-google-min-bitrate=1000;x-google-max-bitrate=$maxKbps"
        val payloads = Regex("a=rtpmap:(\\d+) (H264|VP8)/").findAll(sdp).map { it.groupValues[1] }.toSet()
        val lines = sdp.split("\r\n").toMutableList()
        val withFmtp = mutableSetOf<String>()
        for (i in lines.indices) {
            val m = Regex("^a=fmtp:(\\d+) (.*)$").find(lines[i]) ?: continue
            val pt = m.groupValues[1]
            if (pt in payloads) { lines[i] = "a=fmtp:$pt ${m.groupValues[2]};$hint"; withFmtp += pt }
        }
        // VP8 usually has no fmtp line: add one right after its rtpmap.
        var i = 0
        while (i < lines.size) {
            val m = Regex("^a=rtpmap:(\\d+) (H264|VP8)/").find(lines[i])
            if (m != null && m.groupValues[1] !in withFmtp) {
                lines.add(i + 1, "a=fmtp:${m.groupValues[1]} $hint")
                withFmtp += m.groupValues[1]
                i++
            }
            i++
        }
        return lines.joinToString("\r\n")
    }

    fun peerCount() = peers.size

    /** Sum of video bytes sent to all WebRTC viewers per second, measured from stats. */
    fun pollStats(onKbps: (Int) -> Unit) {
        val list = peers.values.toList()
        if (list.isEmpty()) { onKbps(0); return }
        val total = AtomicInteger(0)
        val left = AtomicInteger(list.size)
        for (p in list) {
            val asked = withPc(p) { pc ->
                pc.getStats { report ->
                    // WebRTC thread: nothing may throw out of here.
                    try {
                        var bytes = 0L
                        for (s in report.statsMap.values) {
                            if (s.type == "outbound-rtp" && s.members["kind"] == "video") {
                                bytes += (s.members["bytesSent"] as? Number)?.toLong() ?: 0L
                            }
                        }
                        val delta = if (p.lastBytes in 1..bytes) bytes - p.lastBytes else 0L
                        p.lastBytes = bytes
                        total.addAndGet((delta * 8 / 1000).toInt())
                        if (left.decrementAndGet() == 0) onKbps(total.get())
                    } catch (_: Throwable) {
                    }
                }
                true
            }
            if (asked == null && left.decrementAndGet() == 0) onKbps(total.get())
        }
    }

    // ------------------------------------------------------------------ MSE fallback bridge

    /**
     * Draws the captured GPU frames into a separate hardware H.264 encoder for /video
     * viewers (browsers without working WebRTC). Runs on its own thread with its own EGL
     * context sharing textures with the capture; idle when nobody uses it.
     */
    private inner class MseBridge {
        @Volatile var wanted = false
        private val thread = HandlerThread("mse-bridge").apply { start() }
        private val handler = Handler(thread.looper)
        private var egl: EglBase? = null
        private var encoder: H264Encoder? = null
        private val drawer = GlRectDrawer()
        private val frameDrawer = VideoFrameDrawer()
        @Volatile private var busy = false
        private var idleSinceMs = 0L

        fun offer(frame: VideoFrame) {
            if (!wanted || busy || stopped) return
            busy = true
            frame.retain()
            handler.post {
                try { draw(frame) } catch (_: Exception) {} finally {
                    frame.release()
                    busy = false
                }
            }
        }

        private fun draw(frame: VideoFrame) {
            val now = SystemClock.elapsedRealtime()
            if (videoHub.viewerCount() == 0) {
                if (idleSinceMs == 0L) idleSinceMs = now
                if (now - idleSinceMs > 10_000 && encoder != null) { releaseEncoder(); wanted = false; return }
            } else {
                idleSinceMs = 0L
            }
            val (w, h) = H264Encoder.fitSize(frame.rotatedWidth, frame.rotatedHeight)
            var enc = encoder
            if (enc == null || enc.width != w || enc.height != h) {
                releaseEncoder()
                videoHub.reset()
                enc = H264Encoder.create(w, h, maxFps, mseBitrate(w, h), videoHub) ?: return
                encoder = enc
                val e = EglBase.create(eglBase.eglBaseContext, EglBase.CONFIG_RECORDABLE)
                e.createSurface(enc.surface)
                egl = e
            }
            val e = egl ?: return
            e.makeCurrent()
            GLES20.glViewport(0, 0, w, h)
            GLES20.glClearColor(0f, 0f, 0f, 1f)
            GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
            frameDrawer.drawFrame(frame, drawer, null, 0, 0, w, h)
            e.swapBuffers(frame.timestampNs)
        }

        fun requestKeyFrame() { encoder?.requestKeyFrame() }

        private fun releaseEncoder() {
            try { egl?.release() } catch (_: Exception) {}
            egl = null
            encoder?.release()
            encoder = null
        }

        fun release() {
            handler.post {
                releaseEncoder()
                try { frameDrawer.release() } catch (_: Exception) {}
                try { drawer.release() } catch (_: Exception) {}
                thread.quitSafely()
            }
        }
    }

    fun requestMseKeyFrame() = bridge.requestKeyFrame()

    // ------------------------------------------------------------------ teardown

    fun stop() {
        if (stopped) return
        stopped = true
        lifeLock.writeLock().lock() // wait for offers being answered right now
        timer.removeCallbacksAndMessages(null)
        for (p in peers.values.toList()) closePeer(p)
        val done = CountDownLatch(1)
        textureHelper.handler.post {
            try { textureHelper.stopListening() } catch (_: Exception) {}
            try { virtualDisplay?.release() } catch (_: Exception) {}
            virtualDisplay = null
            try { surface?.release() } catch (_: Exception) {}
            try { source.capturerObserver.onCapturerStopped() } catch (_: Exception) {}
            done.countDown()
        }
        done.await(2, TimeUnit.SECONDS)
        bridge.release()
        try { track.dispose() } catch (_: Exception) {}
        try { source.dispose() } catch (_: Exception) {}
        try { textureHelper.dispose() } catch (_: Exception) {}
        try { factory.dispose() } catch (_: Exception) {}
        try { pausedFrame?.release() } catch (_: Exception) {}
        timerThread.quitSafely()
        try { eglBase.release() } catch (_: Exception) {}
    }
}
