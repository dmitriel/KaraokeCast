package com.karaokecast.audio

/**
 * Bounded FIFO of float samples shared between two audio threads. A full ring drops its oldest
 * samples, so a slow consumer never makes latency grow.
 */
class FloatRing(private val capacity: Int) {
    private val buf = FloatArray(capacity)
    private var r = 0
    private var w = 0
    private var size = 0
    private var closed = false
    private val lock = Object()

    fun write(src: FloatArray, n: Int) = synchronized(lock) {
        for (i in 0 until n) {
            if (size == capacity) { r = (r + 1) % capacity; size-- }
            buf[w] = src[i]
            w = (w + 1) % capacity
            size++
        }
        lock.notifyAll()
    }

    fun available(): Int = synchronized(lock) { size }

    /** Drops the oldest samples so at most [keep] remain. */
    fun trimTo(keep: Int) = synchronized(lock) {
        if (size > keep) {
            val d = size - keep
            r = (r + d) % capacity
            size = keep
        }
    }

    /** Reads up to [n] samples, waiting at most [timeoutMs] for that many. Returns how many were read. */
    fun read(dst: FloatArray, n: Int, timeoutMs: Long): Int = synchronized(lock) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (size < n && !closed) {
            val left = deadline - System.currentTimeMillis()
            if (left <= 0) break
            lock.wait(left)
        }
        val m = minOf(n, size)
        for (i in 0 until m) {
            dst[i] = buf[r]
            r = (r + 1) % capacity
        }
        size -= m
        m
    }

    fun close() = synchronized(lock) { closed = true; lock.notifyAll() }
}
