package com.mzstd.hxmyproxy

import android.content.Intent
import android.os.Build
import android.os.PowerManager
import android.util.Log
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.mzstd.hxmyproxy.core.log.ProcessDiagnostics
import com.mzstd.hxmyproxy.core.model.*
import com.mzstd.hxmyproxy.core.network.UnderlyingNetworkProvider
import com.mzstd.hxmyproxy.core.proxy.*
import com.mzstd.hxmyproxy.core.security.*
import com.mzstd.hxmyproxy.core.stats.EgressKind
import com.mzstd.hxmyproxy.core.network.InterfaceScanner
import com.mzstd.hxmyproxy.data.repository.ProxyServerRepository
import com.mzstd.hxmyproxy.service.ProxyForegroundService
import com.mzstd.hxmyproxy.testsupport.ControlledVpnService
import com.mzstd.hxmyproxy.testsupport.VerificationEntryPoint
import dagger.hilt.android.EntryPointAccessors
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.io.InputStream
import java.io.DataInputStream
import java.net.InetAddress
import java.net.Socket
import java.net.ServerSocket
import java.net.InetSocketAddress
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.security.KeyStore
import java.security.MessageDigest
import java.security.cert.CertificateFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket
import javax.net.ssl.TrustManagerFactory
import kotlin.coroutines.CoroutineContext

/** 真实VpnService/TUN/Network及HTTP/NIO，本地受控TCP对端；不代表外部VPN或无线射频。 */
@RunWith(AndroidJUnit4::class)
class VpnLifecycleInstrumentedTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private fun shell(command: String): String =
        instrumentation.uiAutomation.executeShellCommand(command).use {
            android.os.ParcelFileDescriptor.AutoCloseInputStream(it).bufferedReader().use { reader -> reader.readText() }
        }
    private fun await(label: String, timeoutMs: Long = 15000, check: () -> Boolean) {
        val end = android.os.SystemClock.elapsedRealtime() + timeoutMs
        while (!check() && android.os.SystemClock.elapsedRealtime() < end) Thread.sleep(25)
        assertTrue("$label; fixtureFailure=${ControlledVpnService.lastFailure}", check())
    }

    private inner class Gateway : AutoCloseable {
        val provider = UnderlyingNetworkProvider(context)
        val registry = ConnectionRegistry(64, 64)
        val bound = AtomicLong()
        val blocking = AtomicBoolean()
        private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        private val reactor = NioRelayReactor(workerCount = 2).also { it.start() }
        val connector = OutboundConnector(DefaultEgressGuard(), underlyingNetworkProvider = provider,
            egressClassifier = { bound.set(it?.networkHandle ?: 0); EgressKind.VPN })
        private val relayDispatcher = object : CoroutineDispatcher() {
            override fun dispatch(context: CoroutineContext, block: Runnable) {
                blocking.set(true); Dispatchers.IO.dispatch(context, block)
            }
        }
        private fun makeServer() = HttpProxyServer(Dispatchers.IO, AllowAllAccessController, registry,
            connector, RelayEngine(), { NoAuthAuthenticator }, { ConnectionLimits() }, relayDispatcher,
            accounting = TrafficAccounting(), nioReactor = reactor, useNioRelay = true)
        private var server = makeServer()
        val httpPort get() = requireNotNull(server.boundPort.value)
        private var socks: Socks5ProxyServer? = null
        fun startSocks(): Int {
            val listener = Socks5ProxyServer(Dispatchers.IO, AllowAllAccessController, registry, connector, RelayEngine(),
                { NoAuthAuthenticator }, { ConnectionLimits() }, relayDispatcher,
                accounting = TrafficAccounting(), nioReactor = reactor, useNioRelay = true)
            socks = listener
            listener.start(scope, 0, InetAddress.getByName("127.0.0.1"))
            await("SOCKS listener") { listener.boundPort.value != null }
            return requireNotNull(listener.boundPort.value)
        }
        init {
            provider.start(); provider.setEgressChoice(EgressNetworkChoice.VPN)
            server.start(scope, 0)
            await("proxy listener") { server.boundPort.value != null }
        }
        fun client(): Socket = Socket("127.0.0.1", server.boundPort.value!!).apply { soTimeout = 5000; tcpNoDelay = true }
        fun connect(host: String = "203.0.113.7"): Socket {
            val socket = client()
            try {
                socket.getOutputStream().write("CONNECT $host:443 HTTP/1.1\r\nHost: test\r\n\r\n".toByteArray())
                val input = socket.getInputStream()
                assertTrue("CONNECT expected 200", line(input).contains(" 200 "))
                while (line(input).isNotEmpty()) { }
                assertEquals(provider.egressNetwork()!!.networkHandle, bound.get())
                return socket
            } catch (error: Throwable) { socket.close(); throw error }
        }
        fun echo(socket: Socket, seed: Int) {
            val payload = ByteArray(128) { ((it + seed) and 127).toByte() }
            socket.getOutputStream().write(payload); socket.getOutputStream().flush()
            val received = ByteArray(payload.size)
            var at = 0
            while (at < received.size) {
                val count = socket.getInputStream().read(received, at, received.size - at)
                check(count > 0) { "VPN echo ended early" }; at += count
            }
            assertArrayEquals(payload, received)
        }
        fun roundTrip(seed: Int = 0) { connect().use { echo(it, seed) } }
        fun restartListener() {
            server.stop(); registry.reset()
            server = makeServer().also { it.start(scope, 0) }
            await("new listener") { server.boundPort.value != null }
        }
        override fun close() {
            server.stop(); socks?.stop(); reactor.stop(); scope.cancel(); provider.stop()
            runBlocking { withTimeout(5000) { scope.coroutineContext[Job]!!.join() } }
        }
    }

    private fun line(input: InputStream): String {
        val out = StringBuilder()
        while (true) {
            val next = input.read()
            check(next >= 0) { "unexpected EOF in HTTP header" }
            if (next == 10) return out.toString()
            if (next != 13) out.append(next.toChar())
            check(out.length < 16384)
        }
    }
    private fun startVpn(replyDelayMs: Int = 0, dropFirstSyn: Boolean = false, framePort: Int = 0) {
        context.startForegroundService(Intent(context, ControlledVpnService::class.java)
            .putExtra(ControlledVpnService.EXTRA_REPLY_DELAY_MS, replyDelayMs)
            .putExtra(ControlledVpnService.EXTRA_DROP_FIRST_SYN, dropFirstSyn)
            .putExtra(ControlledVpnService.EXTRA_FRAME_LINK, framePort))
        await("VPN established") { ControlledVpnService.active }
    }
    private fun stopVpn() {
        context.startService(Intent(context, ControlledVpnService::class.java).setAction(ControlledVpnService.ACTION_STOP))
        await("VPN stopped") { !ControlledVpnService.active }
    }
    private fun <T> withVpn(replyDelayMs: Int = 0, dropFirstSyn: Boolean = false, framePort: Int = 0, block: (Gateway) -> T): T {
        check(Build.HARDWARE == "ranchu") { "This test must only run on an owned emulator" }
        shell("input keyevent 224")
        shell("svc wifi enable")
        shell("cmd wifi connect-network AndroidWifi open")
        shell("appops set ${context.packageName} ACTIVATE_VPN allow")
        ActivityScenario.launch(MainActivity::class.java).use {
            var failure: Throwable? = null
            try {
                startVpn(replyDelayMs, dropFirstSyn, framePort)
                Gateway().use { gateway ->
                    await("VPN callback") { gateway.provider.status().vpn }
                    return block(gateway)
                }
            } catch (error: Throwable) {
                failure = error
                throw error
            } finally {
                try {
                    stopVpn()
                    shell("input keyevent 224")
                    shell("svc wifi enable")
                    shell("appops set ${context.packageName} ACTIVATE_VPN default")
                } catch (cleanup: Throwable) {
                    if (failure != null) failure.addSuppressed(cleanup) else throw cleanup
                }
            }
        }
    }

    @Test fun packetLevelIngressAndEgressTls() {
        val args = InstrumentationRegistry.getArguments()
        val framePort = args.getString("framePort")?.toIntOrNull()
        org.junit.Assume.assumeTrue(framePort != null && framePort in 1..65535 && Build.HARDWARE == "ranchu")
        val cert = File(context.filesDir, "controlled-origin.der").inputStream().use {
            CertificateFactory.getInstance("X.509").generateCertificate(it)
        }
        val ks = KeyStore.getInstance(KeyStore.getDefaultType()).apply { load(null); setCertificateEntry("fixture", cert) }
        val trust = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()).apply { init(ks) }
        val rows = org.json.JSONArray()
        withVpn(framePort = requireNotNull(framePort)) { gateway ->
            val net = requireNotNull(gateway.provider.egressNetwork())
            val socksPort = gateway.startSocks()
            File(context.filesDir, "packet-listeners.json").writeText(org.json.JSONObject()
                .put("http", gateway.httpPort).put("socks", socksPort).toString())
            val control = File(context.filesDir, "packet-link-ready")
            await("host data links", 25000) { control.exists() }
            for (scenario in listOf("local20", "local180", "wan180", "wan-syn-loss", "local-syn-loss", "local-data-loss")) {
                for (round in 0 until 4) {
                    val modes = if (round % 2 == 0) listOf("native", "http", "socks") else listOf("socks", "http", "native")
                    for (mode in modes) {
                        val modeIndex = listOf("native", "http", "socks").indexOf(mode)
                        val scenarioIndex = listOf("local20", "local180", "wan180", "wan-syn-loss", "local-syn-loss", "local-data-loss").indexOf(scenario)
                        val port = 20000 + scenarioIndex * 1000 + round * 10 + modeIndex
                        val row = org.json.JSONObject().put("scenario", scenario).put("mode", mode).put("round", round)
                            .put("port", port).put("networkHandle", net.networkHandle)
                        val tlsContext = SSLContext.getInstance("TLS").apply { init(null, trust.trustManagers, null) }
                        val start = System.nanoTime()
                        fun ms() = (System.nanoTime() - start) / 1_000_000.0
                        try {
                            net.socketFactory.createSocket().use { raw ->
                                raw.soTimeout = 6000
                                raw.tcpNoDelay = true
                                raw.connect(InetSocketAddress(if (mode == "native") "203.0.113.7" else "192.0.2.10", port),
                                    if (mode == "native") ProxyTuning.CONNECT_TIMEOUT_MS else 6000)
                                row.put("firstTcpMs", ms())
                                when (mode) {
                                    "http" -> {
                                        val header = "CONNECT 203.0.113.7:$port HTTP/1.1\r\nHost: 203.0.113.7:$port\r\n\r\n"
                                        raw.getOutputStream().write(header.toByteArray())
                                        check(line(raw.getInputStream()).contains(" 200 "))
                                        while (line(raw.getInputStream()).isNotEmpty()) { }
                                    }
                                    "socks" -> {
                                        val input = DataInputStream(raw.getInputStream())
                                        raw.getOutputStream().write(byteArrayOf(5, 1, 0))
                                        check(input.readUnsignedShort() == 0x0500)
                                        raw.getOutputStream().write(byteArrayOf(5, 1, 0, 1, 203.toByte(), 0, 113, 7, (port ushr 8).toByte(), port.toByte()))
                                        val reply = ByteArray(10); input.readFully(reply)
                                        check(reply[1].toInt() == 0)
                                    }
                                }
                                row.put("tunnelReadyMs", ms())
                                (tlsContext.socketFactory.createSocket(raw, "fixture.test", port, true) as SSLSocket).use { tls ->
                                    tls.enabledProtocols = arrayOf("TLSv1.3")
                                    tls.sslParameters = tls.sslParameters.apply { endpointIdentificationAlgorithm = "HTTPS" }
                                    tls.startHandshake()
                                    row.put("tlsMs", ms()).put("tls", tls.session.protocol)
                                    val input = DataInputStream(tls.inputStream)
                                    val warm = org.json.JSONArray()
                                    repeat(3) { step ->
                                        val nonce = "$port-$step"
                                        val t = System.nanoTime()
                                        tls.outputStream.write("GET /part/$nonce HTTP/1.1\r\nHost: fixture.test\r\nConnection: keep-alive\r\n\r\n".toByteArray())
                                        check(line(input).startsWith("HTTP/1.1 200 "))
                                        var length = -1
                                        while (true) {
                                            val header = line(input); if (header.isEmpty()) break
                                            if (header.startsWith("Content-Length:", true)) length = header.substringAfter(':').trim().toInt()
                                        }
                                        check(length == 64)
                                        val body = ByteArray(length); input.readFully(body)
                                        val hash = MessageDigest.getInstance("SHA-256").digest(nonce.toByteArray())
                                        check(body.contentEquals(hash + hash))
                                        if (step == 0) row.put("coldReadyMs", ms()) else warm.put((System.nanoTime() - t) / 1_000_000.0)
                                    }
                                    row.put("warmMs", warm)
                                }
                            }
                        } catch (e: Exception) { row.put("error", "${e.javaClass.simpleName}: ${e.message}").put("elapsedMs", ms()) }
                        rows.put(row)
                        File(context.filesDir, "packet-web-results.json").writeText(rows.toString())
                    }
                }
            }
            assertNull(ControlledVpnService.lastFailure)
            assertEquals(72, rows.length())
            assertEquals("failed TLS or byte comparisons", 0, (0 until rows.length()).count { rows.getJSONObject(it).has("error") })
        }
    }

    /** A real kernel SYN (and, under loss, its retransmission) crosses the same selected
     * Network in both arms. A loopback proxy entrance isolates the Android app's own cost. */
    @Test fun packetLevelColdAndWarmTcpOnHealthyAndLossyEgress() {
        org.junit.Assume.assumeTrue(InstrumentationRegistry.getArguments().getString("ownedPacketTiming") == "true")
        val rows = org.json.JSONArray()
        for ((rttMs, loss) in listOf(20 to false, 180 to false, 180 to true)) {
            withVpn(rttMs, loss) { gateway ->
                val net = requireNotNull(gateway.provider.egressNetwork())
                // A distinct destination per pair keeps route history balanced across arms.
                for (pair in 0 until 4) {
                    val host = "203.0.113.${30 + pair}"
                    val modes = if (pair % 2 == 0) listOf("native", "http") else listOf("http", "native")
                    for (mode in modes) {
                        val oldSyn = ControlledVpnService.synPackets.get()
                        val oldDrop = ControlledVpnService.droppedSynPackets.get()
                        val start = System.nanoTime()
                        val socket = if (mode == "http") gateway.connect(host) else net.socketFactory.createSocket().apply {
                            tcpNoDelay = true
                            try { connect(InetSocketAddress(host, 443), ProxyTuning.CONNECT_TIMEOUT_MS) }
                            catch (e: Throwable) { close(); throw e }
                        }
                        socket.use {
                            it.soTimeout = 5000
                            val ready = System.nanoTime()
                            gateway.echo(it, pair)
                            val cold = System.nanoTime()
                            val warm = org.json.JSONArray()
                            repeat(3) { index ->
                                val before = System.nanoTime()
                                gateway.echo(it, 80 + index)
                                warm.put((System.nanoTime() - before) / 1_000_000.0)
                            }
                            val syns = ControlledVpnService.synPackets.get() - oldSyn
                            val drops = ControlledVpnService.droppedSynPackets.get() - oldDrop
                            assertEquals(if (loss) 1L else 0L, drops)
                            assertTrue("a kernel retransmission must follow a dropped SYN", syns >= if (loss) 2L else 1L)
                            assertNull(ControlledVpnService.lastFailure)
                            rows.put(org.json.JSONObject().put("rttMs", rttMs).put("dropFirstSyn", loss)
                                .put("mode", mode).put("pair", pair).put("networkHandle", net.networkHandle)
                                .put("handshakeMs", (ready - start) / 1_000_000.0).put("coldEchoMs", (cold - start) / 1_000_000.0)
                                .put("warmEchoMs", warm).put("synReceived", syns).put("synDropped", drops))
                        }
                    }
                }
            }
        }
        val file = File(context.filesDir, "packet-egress-timing.json")
        file.writeText(rows.toString(2))
        assertEquals(24, rows.length())
    }

    /** 使用实际前台服务/Repository/准入/规则/转发，恢复隔离模拟器原设置。 */
    private fun <T> productionProxy(block: (ProxyServerRepository, () -> Socket) -> T): T {
        val services = EntryPointAccessors.fromApplication(context.applicationContext, VerificationEntryPoint::class.java)
        val repository = services.repository()
        val settings = services.settings()
        val original = runBlocking { settings.settings.first() }
        fun stopped() {
            ProxyForegroundService.stop(context)
            await("production service stopped") {
                !repository.isRunning() &&
                    context.getSystemService(android.app.ActivityManager::class.java)
                        .getRunningServices(100).none { it.service.className == ProxyForegroundService::class.java.name }
            }
        }
        stopped()
        val iface = InterfaceScanner().scan(emptySet()).first { it.address is java.net.Inet4Address }
        val port = ServerSocket(0).use { it.localPort }
        try {
            runBlocking {
                settings.update {
                    ProxySettings(httpEnabled = true, httpPort = port, socksEnabled = false, pacEnabled = false,
                        selectedInterfaceIds = setOf(iface.id), egressChoice = EgressNetworkChoice.VPN,
                        egressFallback = EgressFallback.STRICT, ruleEngineEnabled = true)
                }
            }
            ProxyForegroundService.start(context)
            await("production proxy ready", 30000) {
                repository.state.value.let { it.running && it.diagnostics.httpPortUp && !it.admissionEmpty }
            }
            return block(repository) {
                val socket = Socket(iface.address, port).apply { soTimeout = 5000; tcpNoDelay = true }
                try {
                    socket.getOutputStream().write("CONNECT 203.0.113.7:443 HTTP/1.1\r\nHost: test\r\n\r\n".toByteArray())
                    val input = socket.getInputStream()
                    val status = line(input)
                    assertTrue("production CONNECT: $status", status.contains(" 200 "))
                    while (line(input).isNotEmpty()) { }
                    socket
                } catch (error: Throwable) { socket.close(); throw error }
            }
        } finally {
            stopped()
            runBlocking { settings.update { original } }
        }
    }

    @Test fun vpnDisconnectRecoveryWifiLossAndListenerRestartPreserveRouting() = withVpn { gateway ->
        gateway.roundTrip()
        assertTrue(ControlledVpnService.echoedBytes.get() >= 128)
        val initialNet = gateway.provider.egressNetwork()!!.networkHandle
        stopVpn()
        await("VPN disappearance") { !gateway.provider.status().vpn }
        gateway.client().use { socket ->
            socket.getOutputStream().write("CONNECT 203.0.113.7:443 HTTP/1.1\r\nHost: test\r\n\r\n".toByteArray())
            val response = line(socket.getInputStream())
            // 所选PROXY出口缺失的既有契约是RemoteUnreachable/502；DIRECT缺网才是503。
            assertTrue("STRICT must reject missing selected VPN, got $response", response.contains(" 502 "))
            assertEquals("failed request must not bind a physical fallback", initialNet, gateway.bound.get())
        }
        startVpn()
        await("replacement VPN") {
            gateway.provider.egressNetwork()?.networkHandle?.let { it != initialNet } == true
        }
        gateway.roundTrip(1)
        await("initial Wi-Fi") { gateway.provider.status().wifi }
        shell("svc wifi disable")
        await("Wi-Fi lost") { !gateway.provider.status().wifi }
        gateway.provider.setDirectEgressChoice(DirectEgressChoice.WIFI)
        val failure = runBlocking { runCatching {
            gateway.connector.connect("203.0.113.7", 443, bypassVpn = true).close()
        }.exceptionOrNull() }
        assertTrue(failure is ProxyException)
        assertEquals(ProxyError.DirectEgressUnavailable, (failure as ProxyException).error)
        gateway.roundTrip(2)
        shell("svc wifi enable")
        shell("cmd wifi connect-network AndroidWifi open")
        await("Wi-Fi recovered", 30000) { gateway.provider.status().wifi }
        repeat(8) { n ->
            val old = gateway.connect()
            gateway.echo(old, n)
            gateway.restartListener()
            gateway.roundTrip(n + 10)
            old.close()
        }
        await("all leases released") { gateway.registry.activeGlobal == 0 }
        assertFalse("Must exercise actual NIO path", gateway.blocking.get())
        Log.i("RobustVpn", "lifecycle PASS oldNet=$initialNet newNet=${gateway.provider.egressNetwork()?.networkHandle} packets=${ControlledVpnService.packets.get()}")
        Unit
    }

    @Test fun screenOffEnduranceKeepsTunnelAndProcessAlive() = withVpn { gateway ->
        val seconds = InstrumentationRegistry.getArguments().getString("enduranceSeconds", "30").toLong()
        require(seconds in 10..1800)
        val pid = android.os.Process.myPid()
        val sid = ProcessDiagnostics.current?.id
        productionProxy { repository, connect ->
            connect().use { gateway.echo(it, 0) }
            val baseFds = File("/proc/self/fd").list()!!.size
            val start = android.os.SystemClock.elapsedRealtime()
            var rounds = 0
            var nextReport = start
            connect().use { persistent ->
                shell("input keyevent 223")
                await("screen off") { !context.getSystemService(PowerManager::class.java).isInteractive }
                while (android.os.SystemClock.elapsedRealtime() - start < seconds * 1000) {
                    gateway.echo(persistent, rounds)
                    if (rounds % 20 == 0) connect().use { gateway.echo(it, rounds) }
                    assertEquals(pid, android.os.Process.myPid())
                    assertEquals(sid, ProcessDiagnostics.current?.id)
                    rounds++
                    val now = android.os.SystemClock.elapsedRealtime()
                    if (now >= nextReport) {
                        Log.i("RobustVpn", "endurance elapsedMs=${now-start} rounds=$rounds fd=${File("/proc/self/fd").list()!!.size} active=${repository.state.value.activeConnections} running=${repository.isRunning()}")
                        nextReport = now + 60000
                    }
                    Thread.sleep(250)
                }
            }
            await("endurance connections released") { repository.state.value.activeConnections == 0 }
            assertTrue(repository.isRunning())
            assertTrue(repository.state.value.totalBytes >= rounds * 256L)
            val finalFds = File("/proc/self/fd").list()!!.size
            assertTrue("FDs grew beyond fixed runtime allowance: $baseFds -> $finalFds", finalFds <= baseFds + 24)
            Log.i("RobustVpn", "endurance PASS seconds=$seconds rounds=$rounds pid=$pid sid=$sid fd=$baseFds->$finalFds")
        }
        Unit
    }
}
