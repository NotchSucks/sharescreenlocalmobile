package com.sharescreen.local

/**
 * Holds the most recent JPEG frame. Each viewer waits for a newer frame than the
 * one it last sent, so slow viewers simply skip frames instead of falling behind.
 */
class FrameHub {
    private val lock = Object()
    private var frame: ByteArray? = null
    private var seq = 0L
    private var closed = false

    private var lastSourceSeq = 0L
    private var countWindowStart = System.nanoTime()
    private var countInWindow = 0

    fun publish(jpeg: ByteArray) = synchronized(lock) {
        frame = jpeg
        seq++
        countFrame()
        lock.notifyAll()
    }

    /** Publishes only if [sourceSeq] is newer than the last published frame (parallel encoders). */
    fun publishIfNewer(sourceSeq: Long, jpeg: ByteArray) = synchronized(lock) {
        if (sourceSeq <= lastSourceSeq) return@synchronized
        lastSourceSeq = sourceSeq
        frame = jpeg
        seq++
        countFrame()
        lock.notifyAll()
    }

    /** Measures the real number of frames sent per second, shown in the app and viewer. */
    private fun countFrame() {
        countInWindow++
        ShareState.lastFrameAtMs = android.os.SystemClock.elapsedRealtime()
        val now = System.nanoTime()
        val elapsed = now - countWindowStart
        if (elapsed >= 1_000_000_000L) {
            ShareState.fps = (countInWindow * 1_000_000_000L / elapsed).toInt()
            countInWindow = 0
            countWindowStart = now
        }
    }

    fun latest(): ByteArray? = synchronized(lock) { frame }

    /**
     * Waits up to [timeoutMs] for a frame newer than [lastSeq]. Returns the current
     * sequence number and frame (which may be unchanged on timeout), or null when closed.
     */
    fun await(lastSeq: Long, timeoutMs: Long): Pair<Long, ByteArray?>? = synchronized(lock) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (!closed && seq == lastSeq) {
            val remaining = deadline - System.currentTimeMillis()
            if (remaining <= 0) break
            lock.wait(remaining)
        }
        if (closed) null else seq to frame
    }

    fun close() = synchronized(lock) {
        closed = true
        lock.notifyAll()
    }
}
