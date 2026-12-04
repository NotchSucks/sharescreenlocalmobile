package com.sharescreen.local

import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit

/** Fans out raw PCM chunks to every connected audio listener. */
class AudioHub {
    class Listener {
        // ~0.6 s of 20 ms chunks; if a listener falls behind we drop its backlog.
        val queue = ArrayBlockingQueue<ByteArray>(30)
        fun poll(timeoutMs: Long): ByteArray? = queue.poll(timeoutMs, TimeUnit.MILLISECONDS)
    }

    private val listeners = CopyOnWriteArrayList<Listener>()
    @Volatile var closed = false
        private set

    fun register(): Listener = Listener().also { listeners.add(it) }
    fun unregister(l: Listener) { listeners.remove(l) }

    fun publish(chunk: ByteArray) {
        for (l in listeners) {
            if (!l.queue.offer(chunk)) {
                l.queue.clear()
                l.queue.offer(chunk)
            }
        }
    }

    fun close() { closed = true }
}
