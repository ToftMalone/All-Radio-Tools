package com.allnetworktools.util

import java.io.Closeable
import java.net.HttpURLConnection
import java.net.SocketTimeoutException
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * A time limit for a whole exchange with a device of the network. A read timeout alone is not one: a device that sends
 * a byte a second never lets it fire. [readAtMost] stops reading at it, and when it passes every connection [track]ed
 * is closed, which ends a read blocked on it (interrupting the thread does not).
 */
class Deadline private constructor(val at: Long) {
    private val open = ArrayList<Closeable>()
    private var expired = false

    private fun <T : Closeable> add(c: T): T {
        val late = synchronized(open) { if (!expired) open += c; expired }
        if (late) runCatching { c.close() }
        return c
    }

    private fun expire() {
        val all = synchronized(open) { expired = true; open.toList().also { open.clear() } }
        all.forEach { runCatching { it.close() } }
    }

    companion object {
        private val current = ThreadLocal<Deadline?>()
        private val timer = Executors.newSingleThreadScheduledExecutor { r -> Thread(r, "deadline").apply { isDaemon = true } }

        /** Runs [block] on this thread with at most [ms] milliseconds; inside another deadline, the sooner of the two. */
        fun <T> run(ms: Long, block: () -> T): T {
            val outer = current.get()
            val d = Deadline(minOf(System.currentTimeMillis() + ms, outer?.at ?: Long.MAX_VALUE))
            val f = timer.schedule({ d.expire() }, (d.at - System.currentTimeMillis()).coerceAtLeast(0), TimeUnit.MILLISECONDS)
            current.set(d)
            try {
                return block()
            } finally {
                f.cancel(false)
                current.set(outer)
            }
        }

        /** When the current exchange must be over; Long.MAX_VALUE outside any. */
        fun at(): Long = current.get()?.at ?: Long.MAX_VALUE

        /** Closes [c] when the current deadline passes (right away if it already has); nothing outside any. */
        fun <T : Closeable> track(c: T): T = current.get()?.add(c) ?: c

        /**
         * Connects [c] (set up beforehand) within the current deadline: it is disconnected when the deadline passes,
         * while connecting or reading. Disconnecting before it connects would do nothing, hence the second [track].
         */
        fun connect(c: HttpURLConnection): HttpURLConnection {
            if (System.currentTimeMillis() >= at()) throw SocketTimeoutException("deadline passed")
            val close = Closeable { c.disconnect() }
            track(close)
            c.connect()
            track(close)
            return c
        }
    }
}
