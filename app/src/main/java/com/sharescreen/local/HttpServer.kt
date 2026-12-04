package com.sharescreen.local

import android.os.Build
import java.io.BufferedOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URLDecoder
import java.security.MessageDigest
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

/**
 * A tiny HTTP server for the local network.
 *
 *  /          viewer web page
 *  /info      JSON status (also used to check the PIN)
 *  /video     live H.264 in fragmented MP4 (hardware encoded; played with MediaSource)
 *  /stream    MJPEG video (multipart/x-mixed-replace), works in any browser <img>
 *  /audio     raw 16-bit little-endian PCM, read by the page with fetch()
 *  /snapshot.jpg  latest frame
 */
class HttpServer(
    private val port: Int,
    private val pin: String,
    private val indexHtml: ByteArray,
    private val frames: FrameHub,
    private val audio: AudioHub?,
    private val audioSampleRate: Int,
    private val audioChannels: Int,
    private val video: VideoHub? = null,
    private val maxFps: Int = 60,
    /** WebRTC signaling: browser offer SDP in, our answer SDP out (null = unavailable). */
    private val rtcAnswer: ((String) -> String?)? = null,
) {
    private var serverSocket: ServerSocket? = null
    private val pool: ExecutorService = Executors.newCachedThreadPool()
    private val connections = AtomicInteger(0)
    private val openSockets = java.util.Collections.newSetFromMap(java.util.concurrent.ConcurrentHashMap<Socket, Boolean>())
    @Volatile private var running = false

    @Throws(IOException::class)
    fun start() {
        val ss = ServerSocket()
        ss.reuseAddress = true
        ss.bind(InetSocketAddress(port), 50)
        serverSocket = ss
        running = true
        Thread({ acceptLoop(ss) }, "http-accept").start()
    }

    fun stop() {
        running = false
        try { serverSocket?.close() } catch (_: IOException) {}
        for (s in openSockets) try { s.close() } catch (_: IOException) {}
        pool.shutdownNow()
    }

    private fun acceptLoop(ss: ServerSocket) {
        while (running) {
            val socket = try { ss.accept() } catch (_: IOException) { break }
            if (connections.get() >= MAX_CONNECTIONS) {
                try { socket.close() } catch (_: IOException) {}
                continue
            }
            connections.incrementAndGet()
            openSockets.add(socket)
            try {
                pool.execute {
                    try {
                        handle(socket)
                    } catch (_: Exception) {
                    } finally {
                        openSockets.remove(socket)
                        connections.decrementAndGet()
                        try { socket.close() } catch (_: IOException) {}
                    }
                }
            } catch (_: Exception) {
                openSockets.remove(socket)
                connections.decrementAndGet()
                try { socket.close() } catch (_: IOException) {}
            }
        }
    }

    private class Request(
        val method: String,
        val path: String,
        val query: Map<String, String>,
        val contentLength: Int,
    )

    private fun readRequest(input: InputStream): Request? {
        // Read the request head (up to the blank line), max 16 KiB.
        val buf = java.io.ByteArrayOutputStream()
        var state = 0
        while (true) {
            val b = input.read()
            if (b < 0) return null
            buf.write(b)
            if (buf.size() > 16 * 1024) return null
            // 0 = in a line, 1 = saw \r, 2 = at line start, 3 = \r at line start, 4 = done
            state = when (b) {
                '\r'.code -> if (state == 2) 3 else 1
                '\n'.code -> if (state == 2 || state == 3) 4 else 2 // tolerates bare \n
                else -> 0
            }
            if (state == 4) break
        }
        val head = buf.toString("ISO-8859-1")
        val firstLine = head.lineSequence().firstOrNull()?.trim() ?: return null
        val parts = firstLine.split(" ")
        if (parts.size < 2) return null
        val target = parts[1]
        val qIdx = target.indexOf('?')
        val path = if (qIdx >= 0) target.substring(0, qIdx) else target
        val query = mutableMapOf<String, String>()
        if (qIdx >= 0) {
            for (pair in target.substring(qIdx + 1).split("&")) {
                if (pair.isEmpty()) continue
                val eq = pair.indexOf('=')
                try {
                    if (eq >= 0) {
                        query[URLDecoder.decode(pair.substring(0, eq), "UTF-8")] =
                            URLDecoder.decode(pair.substring(eq + 1), "UTF-8")
                    } else {
                        query[URLDecoder.decode(pair, "UTF-8")] = ""
                    }
                } catch (_: Exception) {
                }
            }
        }
        val length = Regex("(?im)^content-length:\\s*(\\d+)").find(head)?.groupValues?.get(1)?.toIntOrNull() ?: 0
        return Request(parts[0].uppercase(), path, query, length)
    }

    private fun pinOk(req: Request): Boolean {
        if (pin.isEmpty()) return true
        val given = req.query["pin"] ?: return false
        return MessageDigest.isEqual(given.toByteArray(), pin.toByteArray())
    }

    private fun handle(socket: Socket) {
        socket.soTimeout = 15_000
        socket.tcpNoDelay = true
        val input = socket.getInputStream()
        val out = BufferedOutputStream(socket.getOutputStream(), 64 * 1024)
        val req = readRequest(input) ?: return
        if (req.method == "POST" && req.path == "/rtc") {
            handleRtc(req, input, out)
            return
        }
        if (req.method != "GET" && req.method != "HEAD") {
            sendSimple(out, 405, "Method Not Allowed", "text/plain", "Method not allowed".toByteArray())
            return
        }
        when (req.path) {
            "/", "/index.html" -> sendSimple(out, 200, "OK", "text/html; charset=utf-8", indexHtml, head = req.method == "HEAD")
            "/info" -> {
                val ok = pinOk(req)
                if (!ok && pin.isNotEmpty() && req.query.containsKey("pin")) Thread.sleep(400) // slow down guessing
                val json = buildString {
                    append("{")
                    append("\"pinRequired\":").append(pin.isNotEmpty()).append(',')
                    append("\"pinOk\":").append(ok).append(',')
                    append("\"running\":").append(ShareState.running).append(',')
                    append("\"paused\":").append(ShareState.paused).append(',')
                    append("\"audio\":").append(ok && audio != null && ShareState.audioActive).append(',')
                    append("\"viewers\":").append(ShareState.viewers.get()).append(',')
                    append("\"fps\":").append(ShareState.currentFps()).append(',')
                    append("\"kbps\":").append(ShareState.currentKbps()).append(',')
                    val mode = when { rtcAnswer != null -> "webrtc"; video != null -> "h264"; else -> "jpeg" }
                    append("\"mode\":\"").append(mode).append("\",")
                    append("\"mse\":").append(video != null).append(',')
                    append("\"device\":\"").append(jsonEscape(Build.MODEL ?: "Android")).append("\"")
                    append("}")
                }
                sendSimple(out, 200, "OK", "application/json", json.toByteArray())
            }
            "/stream" -> {
                if (!pinOk(req)) { Thread.sleep(400); sendSimple(out, 403, "Forbidden", "text/plain", "Wrong PIN".toByteArray()); return }
                socket.soTimeout = 0
                tuneForMedia(socket, TOS_VIDEO)
                streamMjpeg(out)
            }
            "/video" -> {
                if (!pinOk(req)) { Thread.sleep(400); sendSimple(out, 403, "Forbidden", "text/plain", "Wrong PIN".toByteArray()); return }
                val hub = video
                if (hub == null) { sendSimple(out, 404, "Not Found", "text/plain", "Video mode is JPEG".toByteArray()); return }
                socket.soTimeout = 0
                tuneForMedia(socket, TOS_VIDEO)
                streamVideo(out, hub)
            }
            "/audio" -> {
                if (!pinOk(req)) { Thread.sleep(400); sendSimple(out, 403, "Forbidden", "text/plain", "Wrong PIN".toByteArray()); return }
                val hub = audio
                if (hub == null || !ShareState.audioActive) {
                    sendSimple(out, 404, "Not Found", "text/plain", "Audio is off".toByteArray()); return
                }
                socket.soTimeout = 0
                tuneForMedia(socket, TOS_AUDIO)
                streamAudio(out, hub)
            }
            "/snapshot.jpg" -> {
                if (!pinOk(req)) { sendSimple(out, 403, "Forbidden", "text/plain", "Wrong PIN".toByteArray()); return }
                val f = frames.latest()
                if (f == null) sendSimple(out, 503, "Service Unavailable", "text/plain", "No frame yet".toByteArray())
                else sendSimple(out, 200, "OK", "image/jpeg", f)
            }
            "/favicon.ico" -> sendSimple(out, 204, "No Content", "text/plain", ByteArray(0))
            else -> sendSimple(out, 404, "Not Found", "text/plain", "Not found".toByteArray())
        }
    }

    private fun sendSimple(out: OutputStream, code: Int, msg: String, type: String, body: ByteArray, head: Boolean = false) {
        val header = "HTTP/1.1 $code $msg\r\n" +
            "Content-Type: $type\r\n" +
            "Content-Length: ${body.size}\r\n" +
            "Cache-Control: no-store\r\n" +
            "X-Content-Type-Options: nosniff\r\n" +
            "Connection: close\r\n\r\n"
        out.write(header.toByteArray(Charsets.ISO_8859_1))
        if (!head) out.write(body)
        out.flush()
    }

    private fun streamMjpeg(out: OutputStream) {
        val header = "HTTP/1.1 200 OK\r\n" +
            "Content-Type: multipart/x-mixed-replace; boundary=$BOUNDARY\r\n" +
            "Cache-Control: no-store, no-cache, must-revalidate\r\n" +
            "Pragma: no-cache\r\n" +
            "X-Content-Type-Options: nosniff\r\n" +
            "Connection: close\r\n\r\n" +
            "--$BOUNDARY\r\n"
        out.write(header.toByteArray(Charsets.ISO_8859_1))
        out.flush()
        ShareState.viewers.incrementAndGet()
        try {
            var lastSeq = -1L
            while (running) {
                // Re-send the current frame every 2 s even if nothing changed, so new
                // viewers and idle connections always have a picture.
                val (seq, frame) = frames.await(lastSeq, 2000) ?: break
                lastSeq = seq
                if (frame == null) continue
                // Each part is followed immediately by the next boundary so browsers
                // render the frame right away instead of waiting for the next one.
                out.write(("Content-Type: image/jpeg\r\nContent-Length: ${frame.size}\r\n\r\n").toByteArray(Charsets.ISO_8859_1))
                out.write(frame)
                out.write("\r\n--$BOUNDARY\r\n".toByteArray(Charsets.ISO_8859_1))
                out.flush()
            }
        } finally {
            ShareState.viewers.decrementAndGet()
        }
    }

    private fun handleRtc(req: Request, input: InputStream, out: OutputStream) {
        if (!pinOk(req)) { Thread.sleep(400); sendSimple(out, 403, "Forbidden", "text/plain", "Wrong PIN".toByteArray()); return }
        val answerFn = rtcAnswer
        if (answerFn == null) { sendSimple(out, 404, "Not Found", "text/plain", "WebRTC is off".toByteArray()); return }
        if (req.contentLength <= 0 || req.contentLength > 256 * 1024) {
            sendSimple(out, 400, "Bad Request", "text/plain", "Bad offer".toByteArray()); return
        }
        val body = ByteArray(req.contentLength)
        var n = 0
        while (n < body.size) {
            val r = input.read(body, n, body.size - n)
            if (r < 0) break
            n += r
        }
        if (n < body.size) return
        val answer = try { answerFn(String(body, Charsets.UTF_8)) } catch (_: Exception) { null }
        if (answer == null) {
            sendSimple(out, 503, "Service Unavailable", "text/plain", "Too many viewers or WebRTC unavailable".toByteArray())
        } else {
            sendSimple(out, 200, "OK", "application/sdp", answer.toByteArray(Charsets.UTF_8))
        }
    }

    private fun streamVideo(out: OutputStream, hub: VideoHub) {
        val cfg = hub.awaitConfig(5000)
        if (cfg == null) {
            sendSimple(out, 503, "Service Unavailable", "text/plain", "Video is starting".toByteArray())
            return
        }
        val generation = hub.generation
        val header = "HTTP/1.1 200 OK\r\n" +
            "Content-Type: video/mp4\r\n" +
            "Cache-Control: no-store\r\n" +
            "X-Content-Type-Options: nosniff\r\n" +
            "X-Codecs: ${cfg.codecString}\r\n" +
            "X-Width: ${cfg.width}\r\n" +
            "X-Height: ${cfg.height}\r\n" +
            "Connection: close\r\n\r\n"
        out.write(header.toByteArray(Charsets.ISO_8859_1))
        out.write(Mp4.initSegment(cfg))
        out.flush()
        val viewer = hub.register()
        ShareState.viewers.incrementAndGet()
        // Frames are laid end to end on the timeline. Each lasts as long as the gap to the
        // previous frame, but never longer than one frame at the max fps: when the screen
        // is idle the player just waits for the next frame, so delay never builds up.
        val maxDur = Mp4.TIMESCALE / maxFps.coerceIn(1, 240)
        val minDur = Mp4.TIMESCALE / 480
        var seq = 1
        var base = 0L
        var lastPts = -1L
        try {
            while (running && !hub.closed && hub.generation == generation) {
                val f = viewer.poll(500) ?: continue
                if (viewer.needKeyFrame) {
                    if (!f.keyFrame) continue
                    viewer.needKeyFrame = false
                }
                val dur = if (lastPts < 0) maxDur
                else ((f.ptsUs - lastPts) * Mp4.TIMESCALE / 1_000_000L).toInt().coerceIn(minDur, maxDur)
                lastPts = f.ptsUs
                out.write(Mp4.fragmentHeader(seq++, base, dur, f.keyFrame, f.sample.size))
                out.write(f.sample)
                out.flush()
                base += dur
            }
        } finally {
            hub.unregister(viewer)
            ShareState.viewers.decrementAndGet()
        }
    }

    private fun streamAudio(out: OutputStream, hub: AudioHub) {
        val header = "HTTP/1.1 200 OK\r\n" +
            "Content-Type: application/octet-stream\r\n" +
            "Cache-Control: no-store\r\n" +
            "X-Content-Type-Options: nosniff\r\n" +
            "X-Sample-Rate: $audioSampleRate\r\n" +
            "X-Channels: $audioChannels\r\n" +
            "Access-Control-Expose-Headers: X-Sample-Rate, X-Channels\r\n" +
            "Connection: close\r\n\r\n"
        out.write(header.toByteArray(Charsets.ISO_8859_1))
        out.flush()
        val listener = hub.register()
        val silence = ByteArray(audioSampleRate / 50 * audioChannels * 2) // 20 ms
        try {
            while (running && !hub.closed) {
                val chunk = listener.poll(1000)
                // Send a bit of silence when nothing plays, which also detects closed sockets.
                out.write(chunk ?: silence)
                out.flush()
            }
        } finally {
            hub.unregister(listener)
        }
    }

    /**
     * Marks packets so Wi-Fi routers put them in their video/voice priority queues (WMM),
     * and keeps the kernel send buffer small so a congested link shows up in our own queue
     * (where we can drop frames and lower the bitrate) instead of as growing delay.
     */
    private fun tuneForMedia(socket: Socket, tos: Int) {
        try { socket.trafficClass = tos } catch (_: Exception) {}
        try { socket.sendBufferSize = 256 * 1024 } catch (_: Exception) {}
    }

    private fun jsonEscape(s: String) = s.replace("\\", "\\\\").replace("\"", "\\\"")

    companion object {
        private const val BOUNDARY = "sslframe"
        private const val MAX_CONNECTIONS = 64
        private const val TOS_VIDEO = 0xA0 // DSCP CS5 -> WMM video
        private const val TOS_AUDIO = 0xB8 // DSCP EF  -> WMM voice
    }
}
