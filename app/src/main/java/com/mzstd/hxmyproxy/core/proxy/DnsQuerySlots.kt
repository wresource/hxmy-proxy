package com.mzstd.hxmyproxy.core.proxy

import com.mzstd.hxmyproxy.core.model.ProxySettings
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first

/** A single limit across all outstanding system lookups, including during a live resize. */
internal class DnsQuerySlots {
    private val lock = Any()
    private var limit = ProxySettings.DEFAULT_DNS_CONCURRENCY
    private var active = 0
    private val waiting = LinkedHashSet<CompletableDeferred<Unit>>()
    private val progress = MutableStateFlow(0L)

    val configuredLimit get() = synchronized(lock) { limit }
    val inUse get() = synchronized(lock) { active }
    val availablePermits get() = synchronized(lock) { (limit - active).coerceAtLeast(0) }
    val revision get() = progress.value

    fun setLimit(value: Int) = synchronized(lock) {
        val next = value.coerceIn(ProxySettings.DNS_CONCURRENCY_RANGE)
        if (next == limit) return@synchronized
        val grew = next > limit
        limit = next
        if (grew && active < limit) offerAvailable()
    }

    fun tryAcquire(): Boolean = synchronized(lock) {
        if (active >= limit) return false
        active++
        true
    }

    suspend fun awaitProgress(after: Long) { progress.first { it != after } }

    suspend fun acquire() {
        val turn = synchronized(lock) {
            if (active < limit) {
                active++
                return
            }
            CompletableDeferred<Unit>().also { waiting.add(it) }
        }
        try {
            turn.await()
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            synchronized(lock) {
                // A grant is counted before the waiter resumes. Undo it if cancellation
                // wins delivery. A waiter still in the FIFO never owned a slot.
                if (!waiting.remove(turn)) release()
            }
            throw cancelled
        }
    }

    fun release() = synchronized(lock) {
        check(active > 0)
        active--
        if (active < limit) offerAvailable()
    }

    /** Caller holds lock. Reserve each slot for its oldest waiter before notifying others. */
    private fun offerAvailable() {
        while (active < limit && waiting.isNotEmpty()) {
            val next = waiting.first()
            waiting.remove(next)
            active++
            next.complete(Unit)
        }
        progress.value++
    }
}
