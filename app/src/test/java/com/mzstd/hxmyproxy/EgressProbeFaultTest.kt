package com.mzstd.hxmyproxy

import android.net.Network
import com.mzstd.hxmyproxy.core.network.EgressHealth
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import java.net.*
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import javax.net.SocketFactory

/** 实际defaultProbe与健康状态机，只有传输边界替换为可控的本地TCP/端口故障。 */
class EgressProbeFaultTest {
    private class FaultNetwork(private val destinationPort: Int) : SocketFactory() {
        @Volatile var httpsAvailable = false
        var ipv6Only = false
        var beforeConnect: (InetSocketAddress) -> Unit = {}
        val targets = CopyOnWriteArrayList<InetSocketAddress>()
        val sockets = CopyOnWriteArrayList<Socket>()
        suspend fun awaitDiagnostics(expected: Int) = withTimeout(2000) {
            while (targets.size < expected || sockets.any { !it.isClosed }) delay(5)
            assertEquals(expected, targets.size)
        }
        override fun createSocket(): Socket = object : Socket() {
            override fun connect(endpoint: SocketAddress, timeout: Int) {
                val address = endpoint as InetSocketAddress
                targets += address
                beforeConnect(address)
                if (address.port == 443 && (!httpsAvailable || (ipv6Only && address.address !is Inet6Address))) throw SocketTimeoutException("controlled 443 blackhole")
                check(address.port == 53 || address.port == 443)
                super.connect(InetSocketAddress("127.0.0.1", destinationPort), timeout)
            }
        }.also { sockets += it }
        override fun createSocket(h: String, p: Int): Socket = error("not used")
        override fun createSocket(h: String, p: Int, l: InetAddress, lp: Int): Socket = error("not used")
        override fun createSocket(h: InetAddress, p: Int): Socket = error("not used")
        override fun createSocket(h: InetAddress, p: Int, l: InetAddress, lp: Int): Socket = error("not used")
    }

    @Test(timeout = 10000) fun recoveredBusinessAndItsRequestDoNotWaitForSlowDiagnosticTargets() = runBlocking {
        ServerSocket(0, 16, InetAddress.getByName("127.0.0.1")).use { server ->
            val transport = FaultNetwork(server.localPort)
            val net = mockk<Network> { every { networkHandle } returns 79L; every { socketFactory } returns transport }
            var now = 1000L
            val health = EgressHealth(nowMs = { now })
            health.confirmOrSideline(net)
            assertTrue(health.isSidelined(net))
            now += EgressHealth.RECHECK_MS
            val prior = transport.sockets.size
            val slowEntered = CountDownLatch(1)
            val releaseSlow = CountDownLatch(1)
            transport.httpsAvailable = true
            transport.beforeConnect = { addr ->
                if (addr.address is Inet6Address) {
                    slowEntered.countDown()
                    check(releaseSlow.await(4, TimeUnit.SECONDS))
                    throw SocketTimeoutException("slow diagnostic")
                }
            }
            val recheck = async(Dispatchers.Default) { health.confirmOrSideline(net) }
            try {
                assertTrue(slowEntered.await(2, TimeUnit.SECONDS))
                server.soTimeout = 1500
                server.accept().close() // An independent real TCP peer accepted a successful probe.
                val started = System.nanoTime()
                val returned = withTimeoutOrNull(450) { recheck.await(); true } == true
                val usable = !health.isSidelined(net)
                println("earlyReturn=$returned usableWithTailPending=$usable waitAfterAcceptMs=${(System.nanoTime()-started)/1_000_000}")
                assertTrue("the requesting connection should proceed on positive evidence", returned)
                assertTrue("a healthy egress should be available to other requests", usable)
            } finally {
                releaseSlow.countDown()
                recheck.await()
                transport.awaitDiagnostics(prior + EgressHealth.PROBE_TARGETS.size)
            }
        }
    }

    @Test(timeout = 10000) fun cancellationBeforeTheFirstSuccessCannotRestoreAnIsolatedNetwork() = runBlocking {
        ServerSocket(0, 32, InetAddress.getByName("127.0.0.1")).use { server ->
            val transport = FaultNetwork(server.localPort)
            val net = mockk<Network> { every { networkHandle } returns 80L; every { socketFactory } returns transport }
            var now = 1000L
            val health = EgressHealth(nowMs = { now })
            health.confirmOrSideline(net)
            now += EgressHealth.RECHECK_MS
            val began = CountDownLatch(1)
            val release = CountDownLatch(1)
            transport.httpsAvailable = true
            transport.beforeConnect = {
                began.countDown()
                check(release.await(3, TimeUnit.SECONDS))
            }
            val recheck = async(Dispatchers.Default) { health.confirmOrSideline(net) }
            try {
                assertTrue(began.await(2, TimeUnit.SECONDS))
                recheck.cancelAndJoin()
                assertTrue(health.isSidelined(net))
                release.countDown()
                withTimeout(2000) { while (transport.sockets.any { !it.isClosed }) delay(5) }
                assertTrue("late success from the retired round", health.isSidelined(net))
                assertTrue(health.needsRecheck(net))
                health.confirmOrSideline(net)
                assertFalse(health.isSidelined(net))
            } finally {
                release.countDown(); recheck.cancelAndJoin(); health.cancelProbes()
            }
        }
    }

    @Test(timeout = 10000) fun stopClosesDiagnosticSocketsEvenWhenTheNativeConnectHasNotReturned() = runBlocking {
        val transport = FaultNetwork(0)
        val net = mockk<Network> { every { networkHandle } returns 81L; every { socketFactory } returns transport }
        val health = EgressHealth(nowMs = { 1000L })
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        transport.beforeConnect = {
            started.countDown()
            check(release.await(3, TimeUnit.SECONDS))
        }
        val request = async(Dispatchers.Default) { health.confirmOrSideline(net) }
        try {
            assertTrue(started.await(2, TimeUnit.SECONDS))
            val pending = transport.sockets.toList()
            assertTrue(pending.isNotEmpty())
            health.cancelProbes()
            assertTrue("OFF must close the actual registered FDs promptly", pending.all { it.isClosed })
            withTimeout(1000) { request.await() }
            assertFalse(health.isSidelined(net))
        } finally {
            release.countDown(); request.cancelAndJoin()
            withTimeout(2000) { while (transport.sockets.any { !it.isClosed }) delay(5) }
        }
    }

    @Test fun openDnsPortDoesNotHideBrokenHttpsAndRecoveryRequiresSuccessfulHttpsProbe() = runBlocking {
        ServerSocket(0, 50, InetAddress.getByName("127.0.0.1")).use { server ->
            val transport = FaultNetwork(server.localPort)
            val net = mockk<Network> {
                every { networkHandle } returns 77L
                every { socketFactory } returns transport
            }
            // 正向对照：相同传输明确允许53，但此结果不应影响业务443的健康判定。
            transport.createSocket().use { it.connect(InetSocketAddress("203.0.113.1", 53), 1000); assertTrue(it.isConnected) }
            var now = 1000L
            val health = EgressHealth(nowMs = { now })
            repeat(3) { assertFalse(health.recordFailure(net, "host$it.example")) }
            assertTrue(health.recordFailure(net, "fourth.example"))
            health.confirmOrSideline(net)
            assertTrue(health.isSidelined(net))
            assertEquals(listOf(53) + List(EgressHealth.PROBE_TARGETS.size) { 443 }, transport.targets.map { it.port })
            assertTrue(transport.sockets.all { it.isClosed })
            transport.httpsAvailable = true
            now += EgressHealth.RECHECK_MS
            assertTrue(health.needsRecheck(net))
            health.confirmOrSideline(net)
            assertFalse(health.isSidelined(net))
            transport.awaitDiagnostics(1 + 2 * EgressHealth.PROBE_TARGETS.size)
            assertEquals(EgressHealth.PROBE_TARGETS.map { InetAddress.getByName(it.first) }.toSet(),
                transport.targets.filter { it.port == 443 }.map { it.address }.toSet())
            assertTrue(transport.sockets.all { it.isClosed })
        }
    }
    @Test fun ipv4ProbeFailuresCannotSidelineReachableIpv6() = runBlocking {
        ServerSocket(0, 50, InetAddress.getByName("127.0.0.1")).use { server ->
            val transport = FaultNetwork(server.localPort).apply { httpsAvailable = true; ipv6Only = true }
            val net = mockk<Network> {
                every { networkHandle } returns 78L
                every { socketFactory } returns transport
            }
            val health = EgressHealth(nowMs = { 1000L })
            health.confirmOrSideline(net)
            assertFalse(health.isSidelined(net))
            transport.awaitDiagnostics(EgressHealth.PROBE_TARGETS.size)
            assertEquals(7, transport.targets.size)
            assertEquals(2, transport.targets.count { it.address is Inet6Address })
            assertTrue(transport.sockets.all { it.isClosed })
        }
    }

}
