package com.sharescreen.local

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.os.Build
import android.os.Bundle
import android.view.Surface

/**
 * Hardware H.264 encoder. The screen is drawn straight into [surface] by the virtual
 * display (GPU to video chip, no CPU copies), and encoded frames go to the [VideoHub].
 */
class H264Encoder private constructor(
    private val codec: MediaCodec,
    val surface: Surface,
    val width: Int,
    val height: Int,
    private val hub: VideoHub,
) {
    @Volatile private var running = true
    /** Bitrate chosen from the settings; the rate controller may lower it temporarily. */
    var targetBitrate = 0
        private set
    @Volatile var currentBitrate = 0
        private set
    /** Which entry of [candidates] this is, so a watchdog can try the next one. */
    var candidateIndex = 0
        private set
    /** Encoded frames produced so far (a watchdog checks the encoder really works). */
    @Volatile var outputFrames = 0L
        private set
    private var sps: ByteArray? = null
    private var pps: ByteArray? = null
    private var configured = false
    private val thread = Thread({ drain() }, "h264-drain").apply { priority = Thread.MAX_PRIORITY }

    companion object {
        private const val MIME = MediaFormat.MIMETYPE_VIDEO_AVC

        /** Size the encoder accepts: multiples of 16, shrunk until the encoder supports it. */
        fun fitSize(w0: Int, h0: Int): Pair<Int, Int> {
            var w = maxOf(16, w0 and 15.inv())
            var h = maxOf(16, h0 and 15.inv())
            try {
                val probe = MediaCodec.createEncoderByType(MIME)
                val caps = probe.codecInfo.getCapabilitiesForType(MIME).videoCapabilities
                probe.release()
                var tries = 0
                while (!caps.isSizeSupported(w, h) && tries < 30) {
                    w = maxOf(16, (w * 0.9f).toInt() and 15.inv())
                    h = maxOf(16, (h * 0.9f).toInt() and 15.inv())
                    tries++
                }
            } catch (_: Exception) {
            }
            return w to h
        }

        /** Bitrate for a size, frame rate and the user's quality setting (40..95). */
        fun bitrateFor(w: Int, h: Int, fps: Int, quality: Int): Int {
            val bitsPerPixel = 0.03 + (quality.coerceIn(40, 95) - 40) / 55.0 * 0.12 // 0.03 .. 0.15
            val effectiveFps = minOf(fps, 60) + maxOf(0, fps - 60) / 2 // high fps frames are cheaper
            val bps = (w.toLong() * h * effectiveFps * bitsPerPixel).toLong()
            return bps.coerceIn(1_500_000L, 30_000_000L).toInt()
        }

        /**
         * H.264 encoders on this phone, hardware first. Some vendor encoders fail on certain
         * settings, so we can move on to the next one (scrcpy issue #7098).
         */
        fun candidates(): List<String> = try {
            val list = android.media.MediaCodecList(android.media.MediaCodecList.REGULAR_CODECS).codecInfos
                .filter { it.isEncoder && it.supportedTypes.any { t -> t.equals(MIME, ignoreCase = true) } }
            fun isSoftware(i: MediaCodecInfo): Boolean =
                if (Build.VERSION.SDK_INT >= 29) i.isSoftwareOnly
                else i.name.startsWith("OMX.google.") || i.name.startsWith("c2.android.")
            list.sortedBy { if (isSoftware(it)) 1 else 0 }.map { it.name }
        } catch (_: Exception) {
            emptyList()
        }

        /**
         * Creates an encoder, trying [startAt]-th candidate onwards; each with the low-latency
         * options first and then the bare essentials. [attempt] reports which one worked.
         */
        fun create(w: Int, h: Int, fps: Int, bitrate: Int, hub: VideoHub, startAt: Int = 0): H264Encoder? {
            val names = candidates()
            val attempts = ArrayList<Pair<String?, Boolean>>()
            if (names.isEmpty()) { attempts += null to true; attempts += null to false }
            for (n in names.drop(startAt)) { attempts += n to true; attempts += n to false }
            for ((index, a) in attempts.withIndex()) {
                val (name, extras) = a
                var codec: MediaCodec? = null
                try {
                    codec = if (name != null) MediaCodec.createByCodecName(name) else MediaCodec.createEncoderByType(MIME)
                    codec.configure(format(w, h, fps, bitrate, extras), null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                    val surface = codec.createInputSurface()
                    codec.start()
                    return H264Encoder(codec, surface, w, h, hub).also {
                        it.targetBitrate = bitrate
                        it.currentBitrate = bitrate
                        it.candidateIndex = startAt + index / 2
                        it.thread.start()
                    }
                } catch (_: Exception) {
                    try { codec?.release() } catch (_: Exception) {}
                }
            }
            return null
        }

        private fun format(w: Int, h: Int, fps: Int, bitrate: Int, extras: Boolean): MediaFormat {
            val f = MediaFormat.createVideoFormat(MIME, w, h)
            f.setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
            f.setInteger(MediaFormat.KEY_BIT_RATE, bitrate)
            f.setInteger(MediaFormat.KEY_FRAME_RATE, fps)
            f.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 10) // new viewers ask for a key frame anyway
            // When the screen doesn't change, re-send the last frame now and then so the
            // newest picture always reaches viewers promptly.
            f.setLong(MediaFormat.KEY_REPEAT_PREVIOUS_FRAME_AFTER, 100_000L)
            if (extras) {
                f.setInteger(MediaFormat.KEY_BITRATE_MODE, MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR)
                f.setInteger(MediaFormat.KEY_PRIORITY, 0) // real time
                // Tell the encoder how fast frames come so it runs its clocks high enough.
                f.setInteger(MediaFormat.KEY_OPERATING_RATE, fps)
                if (Build.VERSION.SDK_INT >= 26) f.setInteger(MediaFormat.KEY_LATENCY, 1)
                if (Build.VERSION.SDK_INT >= 29) {
                    f.setInteger(MediaFormat.KEY_MAX_B_FRAMES, 0) // B-frames add delay
                    f.setFloat(MediaFormat.KEY_MAX_FPS_TO_ENCODER, fps.toFloat())
                }
            }
            return f
        }
    }

    fun setBitrate(bps: Int) {
        if (!running || bps == currentBitrate) return
        try {
            codec.setParameters(Bundle().apply { putInt(MediaCodec.PARAMETER_KEY_VIDEO_BITRATE, bps) })
            currentBitrate = bps
        } catch (_: Exception) {
        }
    }

    fun requestKeyFrame() {
        if (!running) return
        try {
            codec.setParameters(Bundle().apply { putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0) })
        } catch (_: Exception) {
        }
    }

    private fun takeParameterSets(nals: List<ByteArray>) {
        for (n in nals) {
            when (Mp4.nalType(n)) {
                7 -> sps = n
                8 -> pps = n
            }
        }
        val s = sps
        val p = pps
        if (!configured && s != null && p != null && s.size >= 4) {
            configured = true
            hub.setConfig(AvcConfig(s, p, width, height))
        }
    }

    private fun drain() {
        val info = MediaCodec.BufferInfo()
        while (running) {
            val index = try {
                codec.dequeueOutputBuffer(info, 100_000)
            } catch (_: Exception) {
                break
            }
            if (index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                try {
                    val f = codec.outputFormat
                    val nals = ArrayList<ByteArray>()
                    for (key in listOf("csd-0", "csd-1")) {
                        val b = f.getByteBuffer(key) ?: continue
                        val arr = ByteArray(b.remaining()); b.get(arr)
                        nals.addAll(Mp4.splitNals(arr))
                    }
                    takeParameterSets(nals)
                } catch (_: Exception) {
                }
            } else if (index >= 0) {
                try {
                    val buf = codec.getOutputBuffer(index)
                    if (buf != null && info.size > 0) {
                        buf.position(info.offset)
                        buf.limit(info.offset + info.size)
                        val data = ByteArray(info.size)
                        buf.get(data)
                        val nals = Mp4.splitNals(data)
                        if (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0) {
                            takeParameterSets(nals)
                        } else {
                            if (!configured) takeParameterSets(nals)
                            val key = (info.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0 ||
                                nals.any { Mp4.nalType(it) == 5 }
                            val sample = Mp4.toSample(nals)
                            if (sample.isNotEmpty() && configured) {
                                outputFrames++
                                hub.publish(VideoHub.Frame(sample, key, info.presentationTimeUs))
                            }
                        }
                    }
                    codec.releaseOutputBuffer(index, false)
                } catch (_: Exception) {
                    if (!running) break
                }
            }
        }
    }

    fun release() {
        running = false
        try { thread.join(500) } catch (_: InterruptedException) {}
        try { codec.stop() } catch (_: Exception) {}
        try { codec.release() } catch (_: Exception) {}
        try { surface.release() } catch (_: Exception) {}
    }
}
