package com.mzstd.hxmyproxy.core.proxy

import java.io.Closeable
import java.net.InetAddress
import java.util.concurrent.atomic.AtomicBoolean

/** Extra quiet time for a few named, established push tunnels. A full budget gives the
 * connection its ordinary timeout. Never reserve a slot before a successful upstream dial. */
internal class PushTunnelBudget {
    private val peers = mutableMapOf<InetAddress, Int>()
    private var total = 0

    @Synchronized fun acquire(peer: InetAddress): Closeable? {
        val count = peers[peer] ?: 0
        if (count >= 2 || total >= 8) return null
        peers[peer] = count + 1
        total++
        val closed = AtomicBoolean()
        return Closeable { if (closed.compareAndSet(false, true)) release(peer) }
    }

    @Synchronized private fun release(peer: InetAddress) {
        val count = peers.getValue(peer)
        if (count == 1) peers.remove(peer) else peers[peer] = count - 1
        total--
    }

    companion object {
        const val QUIET_MS = 30 * 60 * 1000
        private val names = buildSet {
            add("mtalk.google.com"); add("mtalk4.google.com")
            for (n in 1..8) add("alt$n-mtalk.google.com")
        }
        fun supports(host: String?, port: Int) = (port in 5228..5230 || port == 443) &&
            host?.removeSuffix(".")?.lowercase(java.util.Locale.ROOT) in names
    }
}
