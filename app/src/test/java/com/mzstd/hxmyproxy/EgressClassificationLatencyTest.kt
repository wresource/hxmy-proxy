package com.mzstd.hxmyproxy

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import com.mzstd.hxmyproxy.core.network.EgressClassifier
import com.mzstd.hxmyproxy.core.network.UnderlyingNetworkProvider
import com.mzstd.hxmyproxy.core.proxy.OutboundConnector
import com.mzstd.hxmyproxy.core.security.EgressGuard
import com.mzstd.hxmyproxy.core.stats.EgressKind
import io.mockk.*
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.CancellationException
import org.junit.Assert.*
import org.junit.Test
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.atomic.AtomicInteger
import javax.net.SocketFactory

class EgressClassificationLatencyTest {
    @Test(timeout = 10000) fun activePhysicalCallbackClassifiesEverySocketWithoutAnotherBinderCall() {
        val cm = mockk<ConnectivityManager>(relaxed = true)
        val callbacks = mutableListOf<ConnectivityManager.NetworkCallback>()
        val queries = AtomicInteger()
        val caps = mockk<NetworkCapabilities>(relaxed = true) {
            every { hasTransport(NetworkCapabilities.TRANSPORT_WIFI) } returns true
        }
        every { cm.getNetworkCapabilities(any()) } answers { queries.incrementAndGet(); caps }
        val context = mockk<Context>(relaxed = true) {
            every { getSystemService(ConnectivityManager::class.java) } returns cm
            every { getSystemService(android.telephony.TelephonyManager::class.java) } returns null
        }
        val wifi = mockk<Network> { every { networkHandle } returns 435L }
        val vpn = mockk<Network> { every { networkHandle } returns 436L }
        every { cm.registerNetworkCallback(any<NetworkRequest>(), any<ConnectivityManager.NetworkCallback>()) } answers {
            callbacks.add(secondArg()); Unit
        }
        mockkConstructor(NetworkRequest.Builder::class)
        try {
            val builder = mockk<NetworkRequest.Builder>(relaxed = true)
            every { anyConstructed<NetworkRequest.Builder>().addCapability(any()) } returns builder
            every { builder.addCapability(any()) } returns builder
            every { builder.removeCapability(any()) } returns builder
            every { builder.addTransportType(any()) } returns builder
            val provider = UnderlyingNetworkProvider(context)
            provider.start()
            try {
                callbacks[0].onAvailable(wifi)
                val classifier = EgressClassifier(context, provider)
                repeat(64) { assertEquals(EgressKind.WIFI, classifier.classify(wifi)) }
                println("knownPhysicalConnections=64 capabilitiesQueries=${queries.get()}")
                assertEquals(0, queries.get())
                callbacks[3].onAvailable(vpn)
                assertEquals(EgressKind.VPN, classifier.classify(vpn))
                every { cm.activeNetwork } returns vpn
                assertEquals(EgressKind.VPN, classifier.classify(null))
                assertEquals(EgressKind.VPN, classifier.classify(null))
                verify(exactly = 1) { cm.activeNetwork }
                assertEquals(0, queries.get())
                callbacks[0].onLost(wifi)
                assertEquals(EgressKind.WIFI, classifier.classify(wifi)) // unknown handle uses platform dispatch
                assertEquals(1, queries.get())
                assertEquals(EgressKind.VPN, classifier.classify(vpn))
            } finally { provider.stop() }
        } finally { unmockkConstructor(NetworkRequest.Builder::class) }
    }

    @Test(timeout = 8000) fun unavailableAccountingDoesNotLoseAnEstablishedDirectSocket() = runBlocking {
        val loop = ProxyTestKit.loopback
        val network = mockk<Network> {
            every { networkHandle } returns 437L
            every { socketFactory } returns SocketFactory.getDefault()
            every { bindSocket(any<Socket>()) } returns Unit
        }
        val provider = mockk<UnderlyingNetworkProvider>(relaxed = true) { every { current() } returns network }
        val classifier = mockk<(Network?) -> EgressKind>()
        every { classifier.invoke(network) } throws SecurityException("controlled missing accounting metadata")
        val c = OutboundConnector(object : EgressGuard { override fun isAllowed(addr: InetAddress) = addr == loop },
            underlyingNetworkProvider = provider, egressClassifier = classifier)
        try {
            ServerSocket(0, 4, loop).use { server ->
                server.soTimeout = 1500
                var kind: EgressKind? = null
                c.connect(loop.hostAddress!!, server.localPort, true, onEgress = { kind = it }).use { client ->
                    server.accept().use { peer ->
                        peer.soTimeout = 1500; client.getOutputStream().write(57)
                        assertEquals(57, peer.getInputStream().read())
                    }
                }
                assertEquals(EgressKind.OTHER, kind)
                every { classifier.invoke(network) } throws CancellationException("cancel during socket handoff")
                assertTrue(runCatching {
                    c.connectChannel(loop.hostAddress!!, server.localPort, true, onEgress = {})
                }.exceptionOrNull() is CancellationException)
                server.accept().use { peer ->
                    peer.soTimeout = 500
                    assertEquals("cancelled handoff closes the connected channel", -1, peer.getInputStream().read())
                }
            }
        } finally { c.cancelPendingDns() }
    }
}
