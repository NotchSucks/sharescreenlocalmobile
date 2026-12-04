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

    fun publish(jpeg: ByteArray) = synchronized(lock) {
        frame = jpeg
        seq++
        lock.notifyAll()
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
