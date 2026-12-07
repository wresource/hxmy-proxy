package com.mzstd.hxmyproxy

import com.mzstd.hxmyproxy.core.proxy.PushTunnelBudget
import com.mzstd.hxmyproxy.core.proxy.RelayIdleClock
import org.junit.Assert.*
import org.junit.Test
import java.net.InetAddress

class PushTunnelPolicyTest {
    @Test fun onlyKnownPushOriginsAndPortsQualify() {
        for (host in listOf("mtalk.google.com", "MTALK4.GOOGLE.COM.", "alt8-mtalk.google.com")) {
            for (port in listOf(5228, 5229, 5230, 443)) assertTrue(PushTunnelBudget.supports(host, port))
        }
        for (host in listOf(null, "mail.google.com", "example.com", "mtalk.google.com.example", "192.0.2.1")) {
            assertFalse(PushTunnelBudget.supports(host, 5228))
        }
        assertFalse(PushTunnelBudget.supports("mtalk.google.com", 25))
    }

    @Test fun extraLifetimeIsBoundedAcrossClientsAndReleasedOnce() {
        val policy=PushTunnelBudget(); val clients=(1..5).map { InetAddress.getByName("192.0.2.$it") }
        val leases=clients.take(4).flatMap { peer -> List(2) { requireNotNull(policy.acquire(peer)) } }
        assertNull(policy.acquire(clients.first())); assertNull(policy.acquire(clients.last()))
        leases.first().close(); leases.first().close()
        val newLease=requireNotNull(policy.acquire(clients.last())); assertNull(policy.acquire(clients.first()))
        newLease.close(); leases.forEach { it.close() }
        policy.acquire(clients.first())!!.close()
    }

    @Test fun longerIdleRequiresBothDirectionsAndNoBlockedWriteOrHalfClose() {
        val clock=RelayIdleClock(120_000, 1_800_000)
        assertEquals(120_000L,clock.snapshot().limitMs)
        clock.progress(0);assertEquals(120_000L,clock.snapshot().limitMs)
        clock.progress(2);assertEquals(1_800_000L,clock.snapshot().limitMs)
        clock.beginWrite();assertEquals(120_000L,clock.snapshot().limitMs)
        clock.endWrite();assertEquals(1_800_000L,clock.snapshot().limitMs)
        clock.halfClosed();assertEquals(120_000L,clock.snapshot().limitMs)
    }
}
