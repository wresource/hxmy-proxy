package com.mzstd.hxmyproxy

import android.net.Network
import com.mzstd.hxmyproxy.core.network.SystemDnsLookup
import com.mzstd.hxmyproxy.core.network.UnderlyingNetworkProvider
import com.mzstd.hxmyproxy.core.proxy.OutboundConnector
import com.mzstd.hxmyproxy.core.proxy.DnsQuerySlots
import com.mzstd.hxmyproxy.core.proxy.ProxyError
import com.mzstd.hxmyproxy.core.proxy.ProxyException
import com.mzstd.hxmyproxy.core.security.EgressGuard
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import java.net.InetAddress
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

class DnsBurstAdmissionTest {
    private val answer = InetAddress.getByName("192.0.2.90")
    private val guard = object : EgressGuard { override fun isAllowed(addr: InetAddress) = addr == answer }
    private suspend fun resolve(c: OutboundConnector, host: String) =
        invokeSuspend(c, "resolve", host, null, null)

    @Test(timeout = 8000) fun raisingCapacityWakesWaitingLookupAndLoweringKeepsActiveAnswersAndCache() = runBlocking {
        val entering = kotlinx.coroutines.channels.Channel<String>(12)
        val gates = ConcurrentHashMap<String, CompletableDeferred<Unit>>()
        val c = testConnector(guard, systemDns = SystemDnsLookup { _, host ->
            val gate = CompletableDeferred<Unit>()
            check(gates.putIfAbsent(host, gate) == null)
            entering.send(host)
            gate.await()
            listOf(answer)
        }).apply { backupDnsEnabled = false; setMaxConcurrentDnsQueries(1) }
        fun query(host: String) = async { resolve(c, host) }
        try {
            val first = query("one.example")
            assertEquals("one.example", entering.receive())
            val second = query("two.example")
            val third = query("three.example")
            withTimeout(1000) { while (c.dnsStats().waitingForSlot != 2) yield() }
            c.setMaxConcurrentDnsQueries(3)
            assertEquals(setOf("two.example", "three.example"), setOf(entering.receive(), entering.receive()))
            c.setMaxConcurrentDnsQueries(1)
            assertEquals(3, c.dnsStats().inflight)
            val fourth = query("four.example")
            withTimeout(1000) { while (c.dnsStats().waitingForSlot == 0) yield() }
            for ((host, work) in listOf("one.example" to first, "two.example" to second)) {
                gates.getValue(host).complete(Unit)
                assertEquals(listOf(answer), work.await())
                assertFalse(gates.containsKey("four.example"))
            }
            gates.getValue("three.example").complete(Unit)
            assertEquals(listOf(answer), third.await())
            assertEquals("four.example", entering.receive())
            gates.getValue("four.example").complete(Unit)
            assertEquals(listOf(answer), fourth.await())
            c.setMaxConcurrentDnsQueries(24)
            assertEquals(listOf(answer), resolve(c, "one.example"))
            assertEquals(4, gates.size)
            assertEquals(1L, c.dnsStats().cacheHits)
            assertEquals(0, c.dnsStats().inflight)
        } finally { c.cancelPendingDns() }
    }

    @Test fun cancelledGrantGoesToTheNextWaiterDuringResize() = kotlinx.coroutines.test.runTest {
        val slots = DnsQuerySlots()
        slots.setLimit(Int.MIN_VALUE)
        assertEquals(1, slots.configuredLimit)
        assertTrue(slots.tryAcquire())
        val first = launch(start = CoroutineStart.UNDISPATCHED) { slots.acquire(); slots.release() }
        val next = async(start = CoroutineStart.UNDISPATCHED) {
            slots.acquire()
            try { slots.inUse } finally { slots.release() }
        }
        slots.setLimit(2)
        first.cancel() // The grant has been reserved but not yet delivered by the dispatcher.
        assertEquals(2, next.await())
        first.join()
        slots.release()
        slots.setLimit(Int.MAX_VALUE)
        assertEquals(64, slots.configuredLimit)
        repeat(64) { assertTrue(slots.tryAcquire()) }
        assertFalse(slots.tryAcquire())
        repeat(64) { slots.release() }
        assertEquals(0, slots.inUse)
    }

    @Test(timeout = 9000) fun shortBurstAtTwelveActiveQueriesCanUseThePermitsThatBecomeFree() = runBlocking {
        val active = AtomicInteger()
        val peak = AtomicInteger()
        val calls = ConcurrentHashMap.newKeySet<String>()
        val c = testConnector(guard, systemDns = SystemDnsLookup { net, host ->
            check(net == null && calls.add(host))
            peak.accumulateAndGet(active.incrementAndGet(), ::maxOf)
            try { delay(225); listOf(answer) } finally { active.decrementAndGet() }
        }).apply { backupDnsEnabled = false }
        val go = CompletableDeferred<Unit>()
        try {
            val work = List(44) { i -> async(Dispatchers.Default) {
                go.await()
                runCatching { resolve(c, "burst-$i.example") }
            } }
            val start = System.nanoTime()
            go.complete(Unit)
            val results = work.awaitAll()
            val successes = results.count { it.getOrNull() == listOf(answer) }
            val busy = results.count { (it.exceptionOrNull() as? ProxyException)?.error === ProxyError.DnsBusy }
            println("burst=44 successes=$successes busy=$busy resolverCalls=${calls.size} peak=${peak.get()} elapsedMs=${(System.nanoTime()-start)/1_000_000}")
            assertEquals(44, successes)
            assertEquals(44, calls.size)
            assertEquals(12, peak.get())
            assertEquals(0, c.dnsStats().inflight)
        } finally { c.cancelPendingDns() }
    }

    @Test(timeout = 9000) fun queueBehindMovingPrimariesDoesNotSpeculativelyQueryOtherNetworks() = runBlocking {
        val vpn = mockk<Network> { every { networkHandle } returns 17L }
        val wifi = mockk<Network> { every { networkHandle } returns 18L }
        val other = AtomicInteger()
        val starts = AtomicInteger()
        val peak = AtomicInteger()
        val active = AtomicInteger()
        val c = testConnector(guard,
            underlyingNetworkProvider = mockk<UnderlyingNetworkProvider>(relaxed = true) { every { current() } returns wifi },
            systemDns = SystemDnsLookup { n, _ ->
                if (n != vpn) { other.incrementAndGet(); emptyList() }
                else {
                    starts.incrementAndGet()
                    peak.accumulateAndGet(active.incrementAndGet(), ::maxOf)
                    try { delay(150); listOf(answer) } finally { active.decrementAndGet() }
                }
            }).apply { backupDnsEnabled = false }
        try {
            val results = List(44) { i -> async(Dispatchers.Default) {
                invokeSuspend(c, "resolve", "strict-$i.example", vpn, null)
            } }.awaitAll()
            assertTrue(results.all { it == listOf(answer) })
            assertEquals(44, starts.get())
            assertEquals(0, other.get())
            assertEquals(12, peak.get())
            assertTrue(c.dnsStats().admittedAfterWait > 0)
        } finally { c.cancelPendingDns() }
    }

    @Test(timeout = 8000) fun queuedSameNameSharesAdmissionAndCancellationLeavesNoPermitOrLookup() = runBlocking {
        val release = CompletableDeferred<Unit>()
        val full = CompletableDeferred<Unit>()
        val calls = ConcurrentHashMap<String, AtomicInteger>()
        val active = AtomicInteger()
        val c = testConnector(guard, systemDns = SystemDnsLookup { _, name ->
            calls.computeIfAbsent(name) { AtomicInteger() }.incrementAndGet()
            if (active.incrementAndGet() == 12) full.complete(Unit)
            try { if (name.startsWith("hold-")) release.await(); listOf(answer) } finally { active.decrementAndGet() }
        }).apply { backupDnsEnabled = false }
        val holders = List(12) { i -> async(Dispatchers.Default) { resolve(c, "hold-$i.example") } }
        try {
            full.await()
            val abandoned = async(Dispatchers.Default) { resolve(c, "cancelled.example") }
            val shared = List(6) { async(Dispatchers.Default) { resolve(c, "shared.example") } }
            withTimeout(1200) { while (c.dnsStats().waitingForSlot != 2 || c.dnsStats().cacheMisses < 19) delay(2) }
            abandoned.cancelAndJoin()
            shared.first().cancelAndJoin()
            release.complete(Unit)
            assertTrue(shared.drop(1).awaitAll().all { it == listOf(answer) })
            holders.awaitAll()
            assertEquals(null, calls["cancelled.example"])
            assertEquals(1, calls["shared.example"]?.get())
            assertEquals(0, c.dnsStats().inflight)
            assertEquals(0, c.dnsStats().waitingForSlot)
        } finally { release.complete(Unit); c.cancelPendingDns() }
    }
}
