package com.mzstd.hxmyproxy

import android.net.Network
import com.mzstd.hxmyproxy.core.network.SystemDnsLookup
import com.mzstd.hxmyproxy.core.network.UnderlyingNetworkProvider
import com.mzstd.hxmyproxy.core.proxy.OutboundConnector
import com.mzstd.hxmyproxy.core.proxy.ProxyTuning
import com.mzstd.hxmyproxy.core.security.EgressGuard
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketAddress
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import javax.net.SocketFactory

/** A smaller instance of the production fixed pool makes queue saturation deterministic. */
class TcpDialQueueTest {
    private val loop = ProxyTestKit.loopback
    private val addresses = listOf(loop, InetAddress.getByName("127.0.0.2"), InetAddress.getByName("127.0.0.3"))
    private val allowLoopback = object : EgressGuard {
        override fun isAllowed(addr: InetAddress) = addr.isLoopbackAddress
    }
    private fun pool() = ThreadPoolExecutor(1, 1, 1, TimeUnit.MINUTES, LinkedBlockingQueue())
    private suspend fun until(condition: () -> Boolean) =
        withTimeout(3000) { while (!condition()) delay(5) }

    @Test(timeout = 10000) fun aQueuedFirstCandidateDoesNotFanOutAndCancellationRemovesItsWork() = runBlocking {
        val executor = pool()
        val busy = CountDownLatch(1)
        executor.asCoroutineDispatcher().use { dispatcher ->
            val connector = OutboundConnector(allowLoopback, connectDispatcher = dispatcher)
            executor.execute { busy.await(8, TimeUnit.SECONDS) }
            val request = launch(Dispatchers.Default) { connector.connectAnyChannel(addresses, 443, null).close() }
            try {
                until { executor.queue.isNotEmpty() }
                delay(2L * ProxyTuning.HE_ATTEMPT_DELAY_MS + 80)
                val queued = executor.queue.size
                request.cancel()
                val promptlyCancelled = withTimeoutOrNull(400) { request.join(); true } == true
                val left = executor.queue.size
                println("queuedBeforeStart=$queued cancelledWithoutWorker=$promptlyCancelled remainingQueued=$left")
                assertEquals(1, queued)
                assertTrue(promptlyCancelled)
                assertEquals(0, left)
            } finally {
                busy.countDown()
                request.cancelAndJoin()
                connector.cancelPendingDns()
            }
        }
    }

    @Test(timeout = 12000) fun establishedDirectSocketIsDeliveredWhileItsAlternateIsStillInTheWorkerQueue() = runBlocking {
        val executor = pool()
        val firstStarted = CountDownLatch(1)
        val letConnect = CountDownLatch(1)
        val freeWorker = CountDownLatch(1)
        val opens = AtomicInteger()
        val factory = mockk<SocketFactory>()
        every { factory.createSocket() } answers {
            opens.incrementAndGet()
            object : Socket() {
                override fun connect(endpoint: SocketAddress, timeout: Int) {
                    firstStarted.countDown()
                    check(letConnect.await(5, TimeUnit.SECONDS))
                    super.connect(endpoint, timeout)
                }
            }
        }
        val network = mockk<Network>(relaxed = true) {
            every { networkHandle } returns 21L
            every { socketFactory } returns factory
        }
        val provider = mockk<UnderlyingNetworkProvider>(relaxed = true) { every { current() } returns network }
        executor.asCoroutineDispatcher().use { dispatcher ->
            val connector = testConnector(allowLoopback, connectDispatcher = dispatcher, underlyingNetworkProvider = provider,
                systemDns = SystemDnsLookup { _, _ -> addresses.take(2) }).apply { backupDnsEnabled = false }
            ServerSocket(0, 4, loop).use { server ->
                server.soTimeout = 2000
                val request = async(Dispatchers.Default) { connector.connect("queue.example", server.localPort, bypassVpn = true) }
                try {
                    assertTrue(firstStarted.await(3, TimeUnit.SECONDS))
                    executor.execute { freeWorker.await(7, TimeUnit.SECONDS) }
                    until { executor.queue.size == 2 } // unrelated work, then the alternate
                    letConnect.countDown()
                    server.accept().use { peer ->
                        peer.soTimeout = 1000
                        val start = System.nanoTime()
                        val ready = withTimeoutOrNull(530) { request.await() }
                        val waited = (System.nanoTime() - start) / 1_000_000
                        freeWorker.countDown()
                        request.await().use { socket ->
                            socket.getOutputStream().write(73)
                            assertEquals(73, peer.getInputStream().read())
                        }
                        println("deliveredBeforeQueueDrained=${ready != null} waitAfterAcceptMs=$waited socketsCreated=${opens.get()}")
                        assertNotNull("a healthy connection must not wait for unrelated work", ready)
                        assertEquals("a retired alternate must not open a socket", 1, opens.get())
                    }
                } finally {
                    letConnect.countDown(); freeWorker.countDown()
                    request.cancelAndJoin()
                    connector.cancelPendingDns()
                }
            }
        }
    }

    @Test(timeout = 10000) fun cancellingWhileNetworkSocketFactoryIsBusyClosesItsLateSocketWithoutDialing() = runBlocking {
        val executor = pool()
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        val closed = CountDownLatch(1)
        val connects = AtomicInteger()
        val factory = mockk<SocketFactory>()
        every { factory.createSocket() } answers {
            started.countDown()
            check(release.await(5, TimeUnit.SECONDS))
            object : Socket() {
                override fun connect(endpoint: SocketAddress, timeout: Int) {
                    connects.incrementAndGet()
                }
                override fun close() { super.close(); closed.countDown() }
            }
        }
        val network = mockk<Network>(relaxed = true) {
            every { networkHandle } returns 23L
            every { socketFactory } returns factory
        }
        executor.asCoroutineDispatcher().use { dispatcher ->
            val connector = OutboundConnector(allowLoopback, connectDispatcher = dispatcher)
            val request = launch(Dispatchers.Default) { connector.connectAny(addresses, 443, network).close() }
            try {
                assertTrue(started.await(3, TimeUnit.SECONDS))
                withTimeout(1000) { request.cancelAndJoin() }
                assertEquals("native factory still occupies its worker", 1, executor.activeCount)
                release.countDown()
                assertTrue("late socket reclaimed", closed.await(2, TimeUnit.SECONDS))
                assertEquals(0, connects.get())
            } finally { release.countDown(); request.cancelAndJoin(); connector.cancelPendingDns() }
        }
    }
}
