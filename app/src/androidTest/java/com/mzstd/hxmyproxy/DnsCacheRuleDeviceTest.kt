package com.mzstd.hxmyproxy

import android.os.Build
import androidx.test.platform.app.InstrumentationRegistry
import com.mzstd.hxmyproxy.core.model.ConnectionLimits
import com.mzstd.hxmyproxy.core.network.SystemDnsLookup
import com.mzstd.hxmyproxy.core.proxy.*
import com.mzstd.hxmyproxy.core.rules.*
import com.mzstd.hxmyproxy.core.security.*
import kotlinx.coroutines.*
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.DataInputStream
import java.io.File
import java.net.*
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.intrinsics.suspendCoroutineUninterceptedOrReturn

/** Real Android proxy/client sockets. DNS is a controlled lookup, never an Internet request. */
class DnsCacheRuleDeviceTest {
    private val loop = InetAddress.getByName("127.0.0.1")
    private fun owned() = check(Build.HARDWARE == "ranchu" &&
        InstrumentationRegistry.getArguments().getString("ownedDnsCache") == "true")

    private inner class Fixture(delayDns: Long = 0, withPhysicalNetwork: Boolean = false, nio: Boolean = false,
                               onLookup: suspend (String) -> Unit = {}) {
        val queries = ConcurrentHashMap<String, AtomicInteger>()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val rules = RuleEngine()
        private val provider = if (withPhysicalNetwork) com.mzstd.hxmyproxy.core.network.UnderlyingNetworkProvider(
            InstrumentationRegistry.getInstrumentation().targetContext).apply { start() } else null
        private val reactor = if (nio) NioRelayReactor(1).also { it.start() } else null
        val c = OutboundConnector(object : EgressGuard { override fun isAllowed(addr: InetAddress) = true },
            underlyingNetworkProvider = provider,
            systemDns = SystemDnsLookup { _, host ->
                queries.computeIfAbsent(host) { AtomicInteger() }.incrementAndGet()
                onLookup(host)
                if (delayDns > 0) delay(delayDns)
                listOf(loop)
            }).apply { backupDnsEnabled = false }
        val registry = ConnectionRegistry(32, 32)
        val proxy = HttpProxyServer(Dispatchers.IO, AllowAllAccessController, registry, c, RelayEngine(),
            { NoAuthAuthenticator }, { ConnectionLimits() }, Dispatchers.IO, ruleEngine = rules, nioReactor = reactor, useNioRelay = nio)
        val socks = Socks5ProxyServer(Dispatchers.IO, AllowAllAccessController, registry, c, RelayEngine(),
            { NoAuthAuthenticator }, { ConnectionLimits() }, Dispatchers.IO, ruleEngine = rules, nioReactor = reactor, useNioRelay = nio)
        val origin = ServerSocket(0, 32, loop)
        private val peers = ConcurrentHashMap.newKeySet<Socket>()
        init {
            proxy.start(scope, 0, loop)
            socks.start(scope, 0, loop)
            scope.launch {
                while (isActive) {
                    val peer = try { origin.accept() } catch (_: Exception) { break }
                    peers.add(peer)
                    launch {
                        runCatching {
                            val buf = ByteArray(4096)
                            while (true) {
                                val n = peer.getInputStream().read(buf)
                                if (n < 0) break
                                peer.getOutputStream().write(buf, 0, n)
                            }
                        }
                    }.invokeOnCompletion { peers.remove(peer); runCatching { peer.close() } }
                }
            }
        }
        suspend fun connect(host: String, viaSocks: Boolean = false): Pair<Socket, Int> = withContext(Dispatchers.IO) {
            val server = if (viaSocks) socks else proxy
            val port = withTimeout(4000) { while (server.boundPort.value == null) delay(5); server.boundPort.value!! }
            val client = Socket(loop, port)
            try {
                client.soTimeout = 5000
                if (viaSocks) {
                    val input = DataInputStream(client.getInputStream())
                    val output = client.getOutputStream()
                    output.write(byteArrayOf(5, 1, 0)); assertEquals(0x0500, input.readUnsignedShort())
                    val name = host.toByteArray(Charsets.US_ASCII)
                    output.write(byteArrayOf(5, 1, 0, 3, name.size.toByte()) + name +
                        byteArrayOf((origin.localPort ushr 8).toByte(), origin.localPort.toByte()))
                    val reply = ByteArray(10); input.readFully(reply)
                    return@withContext client to reply[1].toInt()
                }
                client.getOutputStream().write("CONNECT $host:${origin.localPort} HTTP/1.1\r\nHost: $host\r\n\r\n".toByteArray())
                val input = DataInputStream(client.getInputStream())
                val head = buildString {
                    while (!endsWith("\r\n\r\n")) { append(input.readUnsignedByte().toChar()); check(length < 32768) }
                }
                client to head.substringAfter(' ').substringBefore(' ').toInt()
            } catch (e: Throwable) { client.close(); throw e }
        }
        @Suppress("UNCHECKED_CAST")
        suspend fun lookup(host: String): List<InetAddress> = suspendCoroutineUninterceptedOrReturn { cont ->
            c.javaClass.declaredMethods.single { it.name == "resolve" }.apply { isAccessible = true }
                .invoke(c, host, null, null, cont)
        }
        suspend fun shutdown() {
            proxy.stop(); socks.stop(); origin.close(); scope.cancel(); reactor?.stop()
            peers.toList().forEach { runCatching { it.close() } }; c.cancelPendingDns(); provider?.stop()
            withContext(NonCancellable) { withTimeout(4000) { scope.coroutineContext[Job]!!.join(); while (registry.activeGlobal != 0) delay(5) } }
        }
        fun count(host: String) = queries[host]?.get() ?: 0
    }

    private suspend fun echo(client: Socket, text: String) = withContext(Dispatchers.IO) {
        val bytes = text.toByteArray(); client.getOutputStream().write(bytes)
        val got = ByteArray(bytes.size); DataInputStream(client.getInputStream()).readFully(got); assertArrayEquals(bytes, got)
    }

    private fun assertRetired(client: Socket) {
        client.soTimeout = 1500
        try { assertEquals("old upstream is still usable", -1, client.getInputStream().read()) }
        catch (reset: SocketException) { /* EOF or a reset both require a new connection. */ }
    }

    @Test fun ruleClosureIsRecordedWithTransferredBytesAndKeepsTheOriginalAction() = runBlocking {
        owned()
        val store = RequestActivity.store
        val wasEnabled = store.snapshotState().enabled
        store.setEnabled(true)
        val f = Fixture(nio = true)
        try {
            val host = "route-history.example"
            f.connect(host).first.use { old ->
                echo(old, "keep-the-byte-count")
                f.rules.update(RuleEngine.Snapshot(userReject = RuleMatcher().apply { add(host) }))
                assertRetired(old)
            }
            val ended = withTimeout(2000) {
                var row: RequestActivityRecord?
                do { delay(10); row = store.snapshot().firstOrNull { it.host == host && it.stage == "rule-changed" } } while (row == null)
                row
            }
            assertEquals("PROXY", ended.action)
            assertEquals(RequestOutcome.RELAYED, ended.outcome)
            assertTrue(requireNotNull(ended.uploadBytes) > 0 && requireNotNull(ended.downloadBytes) > 0)
            assertEquals(R.string.ui_rule_connection_ended, com.mzstd.hxmyproxy.ui.monitor.requestExplanation(ended))
        } finally { f.shutdown(); store.setEnabled(wasEnabled) }
    }

    @Test fun publicationDuringDnsCancelsTheOldLookupWithoutDialingOrLeakingSlots() = runBlocking {
        owned()
        val started = CompletableDeferred<Unit>()
        val cancelled = CompletableDeferred<Unit>()
        val f = Fixture(onLookup = { host ->
            if (host == "pending.example") {
                started.complete(Unit)
                try { awaitCancellation() } finally { cancelled.complete(Unit) }
            }
        })
        try {
            val pending = async { runCatching { f.connect("pending.example") }.getOrNull() }
            withTimeout(2000) { started.await() }
            f.rules.update(RuleEngine.Snapshot(userReject = RuleMatcher().apply { add("pending.example") }))
            withTimeout(1500) { cancelled.await() }
            assertNull(pending.await())
            f.connect("pending.example").also { assertEquals(403, it.second); it.first.close() }
            f.connect("unrelated.example").also { assertEquals(200, it.second); it.first.use { c -> echo(c, "alive") } }
            assertEquals(0, f.c.dnsStats().inflight)
        } finally { f.shutdown() }
    }

    @Test fun inProgressPlainHttpPostClosesBothSocketsWithoutReplayingItsBody() = runBlocking {
        owned()
        val f = Fixture()
        try {
            withTimeout(2000) { while (f.proxy.boundPort.value == null) delay(5) }
            ServerSocket(0, 4, loop).use { origin ->
                origin.soTimeout = 1500
                Socket(loop, requireNotNull(f.proxy.boundPort.value)).use { client ->
                    client.soTimeout = 1500
                    val request = "POST http://upload.example:${origin.localPort}/ HTTP/1.1\r\n" +
                        "Host: upload.example\r\nContent-Length: 3\r\n\r\nabc"
                    client.getOutputStream().write(request.toByteArray())
                    origin.accept().use { peer ->
                        peer.soTimeout = 1500
                        val input = DataInputStream(peer.getInputStream())
                        val headers = StringBuilder()
                        while (!headers.endsWith("\r\n\r\n")) { headers.append(input.readUnsignedByte().toChar()); check(headers.length < 4096) }
                        val body = ByteArray(3); input.readFully(body); assertEquals("abc", body.decodeToString())
                        peer.getOutputStream().write("HTTP/1.1 200 OK\r\nContent-Length: 1000\r\n\r\npartial".toByteArray())
                        val part = StringBuilder()
                        while (!part.endsWith("partial")) {
                            val next = client.getInputStream().read(); check(next >= 0 && part.length < 4096); part.append(next.toChar())
                        }
                        f.rules.update(RuleEngine.Snapshot(userDirect = RuleMatcher().apply { add("upload.example") }))
                        assertRetired(client)
                        assertRetired(peer)
                    }
                    origin.soTimeout = 200
                    try { origin.accept().use { fail("proxy replayed POST") } } catch (_: SocketTimeoutException) { }
                }
            }
        } finally { f.shutdown() }
    }

    @Test fun activeProxyAndDirectTunnelsRetireOnlyWhenTheirEffectiveActionChanges() = runBlocking {
        owned()
        val host = "paper.example"
        for (viaSocks in listOf(false, true)) for (nio in listOf(false, true)) {
            val f = Fixture(withPhysicalNetwork = true, nio = nio)
            suspend fun open(name: String): Socket = f.connect(name, viaSocks).let { (socket, status) ->
                assertEquals(if (viaSocks) 0 else 200, status); socket
            }
            try {
                val direct = RuleMatcher().apply { add(host) }
                open("unchanged.example").use { unrelated ->
                    open(host).use { old ->
                        echo(old, "proxy")
                        f.rules.update(RuleEngine.Snapshot(userDirect = direct))
                        assertRetired(old)
                    }
                    echo(unrelated, "shared-address-stays-on-proxy")
                    open(host).use { current ->
                        echo(current, "direct")
                        assertEquals("DIRECT must get its own DNS result", 2, f.count(host))
                        f.rules.update(RuleEngine.Snapshot(ovrDirect = direct))
                        echo(current, "same-action-different-source")
                        f.rules.update(RuleEngine.Snapshot())
                        assertRetired(current)
                    }
                    open(host).use { echo(it, "proxy-again") }
                    echo(unrelated, "still-open")
                }
            } finally { f.shutdown() }
        }
    }

    @Test fun cachedAddressNeverOverridesNewRulesAndEvictionKeepsExistingTunnelAlive() = runBlocking {
        owned(); val f = Fixture(); var live: Socket? = null; var unaffected: Socket? = null
        try {
            val first = f.connect("warm.example"); assertEquals(200, first.second); live = first.first
            echo(first.first, "before")
            f.connect("warm.example").also { assertEquals(200, it.second); it.first.close() }
            assertEquals(1, f.count("warm.example"))
            val other = f.connect("other.example").first; unaffected = other
            f.rules.update(RuleEngine.Snapshot(userReject = RuleMatcher().apply { add("warm.example") }))
            f.connect("warm.example").also { assertEquals(403, it.second); it.first.close() }
            assertEquals("REJECT precedes DNS even with a cached answer", 1, f.count("warm.example"))
            // A shared IP cannot be reverse-mapped to the blocked domain.
            f.connect("other.example").also { assertEquals(200, it.second); it.first.close() }
            f.connect("127.0.0.1").also { assertEquals(200, it.second); it.first.close() }
            assertRetired(first.first)
            echo(other, "same-ip-other-name")
            f.rules.update(RuleEngine.Snapshot())
            repeat(512) { f.lookup("fill-$it.example"); assertTrue(f.c.dnsStats().cached <= 512) }
            assertEquals(512, f.c.dnsStats().cached)
            echo(other, "after-eviction")
            f.connect("warm.example").also { assertEquals(200, it.second); it.first.close() }
            assertEquals(2, f.count("warm.example"))
            f.c.clearDnsCache()
            f.connect("warm.example").also { assertEquals(200, it.second); it.first.close() }
            assertEquals(3, f.count("warm.example"))
            File(InstrumentationRegistry.getInstrumentation().targetContext.filesDir, "dns-cache-rule-native.json")
                .writeText(JSONObject().put("passed", true).put("cacheCeiling", 512).put("blockedNewRequest", 403)
                    .put("sameIpOtherDomainAllowed", true).put("oldTargetClosed", true).put("unaffectedTunnelSurvived", true)
                    .put("warmQueriesAfterNetworkReset", 3).toString(2))
        } finally { live?.close(); unaffected?.close(); f.shutdown() }
    }

    @Test fun concurrentProxyClientsShareLookupAndWarmCache() = runBlocking {
        owned(); val f = Fixture(delayDns = 100)
        try {
            withTimeout(12000) {
                List(8) { async { f.connect("shared.example").also { assertEquals(200, it.second); echo(it.first, "client"); it.first.close() } } }.awaitAll()
            }
            assertEquals(1, f.count("shared.example")); assertEquals(1, f.c.dnsStats().cached)
            assertEquals(0, f.c.dnsStats().inflight)
            File(InstrumentationRegistry.getInstrumentation().targetContext.filesDir, "dns-cache-clients-native.json")
                .writeText(JSONObject().put("passed", true).put("clients", 8).put("systemLookupCalls", 1).put("cacheEntries", 1).toString(2))
        } finally { f.shutdown() }
    }
}
