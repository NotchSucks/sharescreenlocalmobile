package com.sharescreen.local

import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit

/** Distributes hardware-encoded H.264 frames to every connected viewer. */
class VideoHub(private val requestKeyFrame: () -> Unit) {
    class Frame(val sample: ByteArray, val keyFrame: Boolean, val ptsUs: Long)

    class Viewer {
        val queue = ArrayBlockingQueue<Frame>(60)
        /** A viewer can only start (or recover) at a key frame. */
        @Volatile var needKeyFrame = true
        fun poll(timeoutMs: Long): Frame? = queue.poll(timeoutMs, TimeUnit.MILLISECONDS)
    }

    private val lock = Object()
    private val viewers = CopyOnWriteArrayList<Viewer>()

    /** Changes whenever the encoder restarts (e.g. rotation); viewers then reconnect. */
    @Volatile var generation = 0
        private set
    @Volatile var config: AvcConfig? = null
        private set
    @Volatile var closed = false
        private set

    fun setConfig(cfg: AvcConfig) = synchronized(lock) {
        config = cfg
        lock.notifyAll()
    }

    /** Called before the encoder is replaced. */
    fun reset() = synchronized(lock) {
        config = null
        generation++
        for (v in viewers) v.queue.clear()
        lock.notifyAll()
    }

    /** Called when a viewer wants video, so an on-demand encoder can start. */
    @Volatile var onDemand: (() -> Unit)? = null

    fun awaitConfig(timeoutMs: Long): AvcConfig? = synchronized(lock) {
        onDemand?.invoke()
        val deadline = System.currentTimeMillis() + timeoutMs
        while (config == null && !closed) {
            val left = deadline - System.currentTimeMillis()
            if (left <= 0) break
            lock.wait(left)
        }
        config
    }

    fun register(): Viewer {
        val v = Viewer()
        viewers.add(v)
        requestKeyFrame()
        return v
    }

    fun unregister(v: Viewer) { viewers.remove(v) }

    private val drops = java.util.concurrent.atomic.AtomicInteger(0)

    /** Frames waiting for the slowest viewer. */
    fun maxBacklog(): Int = viewers.maxOfOrNull { it.queue.size } ?: 0
    fun viewerCount(): Int = viewers.size
    /** Number of times a viewer fell too far behind since the last call. */
    fun takeDrops(): Int = drops.getAndSet(0)

    /** False when frames are already counted elsewhere (WebRTC mode). */
    @Volatile var countsFps = true

    fun publish(frame: Frame) {
        if (countsFps) ShareState.onFrameSent(frame.sample.size) else ShareState.onBytesSent(frame.sample.size)
        for (v in viewers) {
            if (v.needKeyFrame && !frame.keyFrame) continue
            if (!v.queue.offer(frame)) {
                // This viewer can't keep up (slow Wi-Fi): drop its backlog and restart it
                // from the next key frame instead of letting the delay grow.
                v.queue.clear()
                v.needKeyFrame = true
                drops.incrementAndGet()
                requestKeyFrame()
            }
        }
    }

    fun close() = synchronized(lock) {
        closed = true
        lock.notifyAll()
    }
}
