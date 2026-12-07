package com.mzstd.hxmyproxy

import android.os.Build
import androidx.test.platform.app.InstrumentationRegistry
import com.mzstd.hxmyproxy.core.log.FileLog
import com.mzstd.hxmyproxy.core.model.ConnectionLimits
import com.mzstd.hxmyproxy.core.network.SystemDnsLookup
import com.mzstd.hxmyproxy.core.proxy.*
import com.mzstd.hxmyproxy.core.security.*
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import java.io.DataInputStream
import java.io.File
import java.io.IOException
import java.net.*
import java.nio.ByteBuffer
import java.nio.channels.ServerSocketChannel
import java.nio.channels.SocketChannel
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.ConcurrentHashMap
import org.json.JSONObject
import org.json.JSONArray

class RuntimeIssueDeviceTest {
    private fun owned() = check(Build.HARDWARE == "ranchu" &&
        InstrumentationRegistry.getArguments().getString("ownedRuntimeIssues") == "true")
    private val loop = InetAddress.getByName("127.0.0.1")
    private suspend fun request(server: HttpProxyServer, host: String): Pair<String, String> = withContext(Dispatchers.IO) {
        val port = withTimeout(4000) { while (server.boundPort.value == null) delay(10); server.boundPort.value!! }
        Socket(loop, port).use { s ->
            s.soTimeout = 4000
            s.getOutputStream().write("CONNECT $host:443 HTTP/1.1\r\nHost: $host:443\r\n\r\n".toByteArray())
            val input = DataInputStream(s.getInputStream())
            val header = buildString { while (!endsWith("\r\n\r\n")) { append(input.readUnsignedByte().toChar()); check(length < 32768) } }
            val size = Regex("(?i)content-length: (\\d+)").find(header)!!.groupValues[1].toInt()
            val body = ByteArray(size); input.readFully(body)
            header to String(body)
        }
    }
    private fun server(c: OutboundConnector, registry: ConnectionRegistry) = HttpProxyServer(
        Dispatchers.IO, AllowAllAccessController, registry, c, RelayEngine(), { NoAuthAuthenticator },
        { ConnectionLimits() }, Dispatchers.IO)

    @Test fun privateDnsResponseRetains403AndGivesTheCorrectExplanation() = runBlocking {
        owned()
        val fresh = AtomicInteger()
        val c = OutboundConnector(DefaultEgressGuard(true), systemDns = object : SystemDnsLookup {
            override suspend fun resolve(network: android.net.Network?, host: String) = listOf(InetAddress.getByName("10.0.0.1"))
            override suspend fun resolveFresh(network: android.net.Network?, host: String): List<InetAddress> {
                assertNull(network); fresh.incrementAndGet(); return listOf(InetAddress.getByName("10.0.0.1"))
            }
        }).apply { backupDnsEnabled = false }
        val registry = ConnectionRegistry(16, 16); val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val server = server(c, registry); server.start(scope, 0)
        try {
            val (header, body) = request(server, "public.example")
            assertTrue(header.startsWith("HTTP/1.1 403")); assertTrue(body.contains("dns-local-address"))
            assertTrue(header.contains("X-Hxmyproxy-Error: dns-local-address\r\n"))
            assertFalse(body.contains("enable Allow local network targets")); assertEquals(1, fresh.get())
            val (_, local) = request(server, "10.0.0.1")
            assertTrue(local.contains("local-network-disabled")); assertEquals(1, fresh.get())
        } finally { server.stop(); scope.cancel(); c.cancelPendingDns() }
    }

    @Test fun realHttpEntryReports503ForDnsCapacityAndReleasesAllSlots() = runBlocking {
        owned()
        val entered = AtomicInteger(); val ready = CompletableDeferred<Unit>()
        val c = OutboundConnector(DefaultEgressGuard(), systemDns = SystemDnsLookup { _, _ ->
            if (entered.incrementAndGet() == 12) ready.complete(Unit)
            awaitCancellation()
        }).apply { backupDnsEnabled = false }
        val registry = ConnectionRegistry(16, 16); val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val server = server(c, registry); server.start(scope, 0)
        val jobs = List(12) { i -> async { runCatching { c.connect("held-$i.example", 443) } } }
        try {
            withTimeout(3000) { ready.await() }
            val (header, body) = request(server, "overflow.example")
            assertTrue(header, header.startsWith("HTTP/1.1 503")); assertTrue(body, body.contains("dns-busy"))
            assertTrue(header.contains("X-Hxmyproxy-Error: dns-busy\r\n"))
            assertEquals(12, entered.get())
        } finally {
            jobs.forEach { it.cancel() }; jobs.joinAll(); server.stop(); scope.cancel(); c.cancelPendingDns()
        }
        assertEquals(0, c.dnsStats().inflight)
    }

    /** Shared resolution through the actual HTTP/SOCKS -> connector -> NIO -> origin paths. */
    @Test fun shortDnsBurstServesBothEntriesAndPreservesWarmCacheAndExistingTunnel() = runBlocking {
        owned()
        val start = CompletableDeferred<Unit>()
        val calls = ConcurrentHashMap<String, AtomicInteger>()
        val active = AtomicInteger()
        val peak = AtomicInteger()
        val c = OutboundConnector(object : EgressGuard { override fun isAllowed(addr: InetAddress) = addr == loop },
            systemDns = SystemDnsLookup { _, host ->
                calls.computeIfAbsent(host) { AtomicInteger() }.incrementAndGet()
                peak.accumulateAndGet(active.incrementAndGet(), ::maxOf)
                try { delay(225); listOf(loop) } finally { active.decrementAndGet() }
            }).apply { backupDnsEnabled = false }
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val reactor = NioRelayReactor(2).also { it.start() }
        val registry = ConnectionRegistry(96, 96)
        val http = HttpProxyServer(Dispatchers.IO, AllowAllAccessController, registry, c, RelayEngine(),
            { NoAuthAuthenticator }, { ConnectionLimits() }, Dispatchers.IO, nioReactor = reactor, useNioRelay = true)
        val socks = Socks5ProxyServer(Dispatchers.IO, AllowAllAccessController, registry, c, RelayEngine(),
            { NoAuthAuthenticator }, { ConnectionLimits() }, Dispatchers.IO, nioReactor = reactor, useNioRelay = true)
        val rows = JSONArray()
        try {
            http.start(scope, 0, loop); socks.start(scope, 0, loop)
            withTimeout(3000) { while (http.boundPort.value == null || socks.boundPort.value == null) delay(5) }
            ServerSocket(0, 96, loop).use { origin ->
                scope.launch {
                    while (isActive) {
                        val peer = try { origin.accept() } catch (_: SocketException) { break }
                        launch {
                            peer.use {
                                it.soTimeout = 5000
                                try { it.getInputStream().copyTo(it.getOutputStream(), 512) } catch (_: IOException) { }
                            }
                        }
                    }
                }
                fun open(host: String, viaSocks: Boolean): Socket {
                    val port = if (viaSocks) socks.boundPort.value!! else http.boundPort.value!!
                    val s = Socket(loop, port)
                    try {
                        s.soTimeout = 4000
                        val input = DataInputStream(s.getInputStream())
                        val out = s.getOutputStream()
                        if (viaSocks) {
                            out.write(byteArrayOf(5, 1, 0)); check(input.readUnsignedShort() == 0x0500)
                            val name = host.toByteArray(Charsets.US_ASCII)
                            out.write(byteArrayOf(5, 1, 0, 3, name.size.toByte()) + name +
                                byteArrayOf((origin.localPort ushr 8).toByte(), origin.localPort.toByte()))
                            val reply = ByteArray(10); input.readFully(reply); check(reply[1].toInt() == 0)
                        } else {
                            out.write("CONNECT $host:${origin.localPort} HTTP/1.1\r\nHost: fixture\r\n\r\n".toByteArray())
                            val head = StringBuilder()
                            while (!head.endsWith("\r\n\r\n")) {
                                head.append(input.readUnsignedByte().toChar());check(head.length < 4096)
                            }
                            check(head.startsWith("HTTP/1.1 200"))
                        }
                        return s
                    } catch (e: Throwable) { s.close(); throw e }
                }
                fun echo(s: Socket, value: Int) {
                    s.getOutputStream().write(value); assertEquals(value, s.getInputStream().read())
                }
                open("held.example", false).use { existing ->
                    echo(existing, 88)
                    for (warm in listOf(false, true)) {
                        val ready = AtomicInteger()
                        val gate = if (!warm) start else CompletableDeferred<Unit>()
                        val work = List(44) { i -> async(Dispatchers.IO) {
                            ready.incrementAndGet();gate.await()
                            val began = System.nanoTime()
                            val result = runCatching { open("burst-$i.example", i % 2 == 1).use { echo(it, i) } }
                            JSONObject().put("socks", i % 2 == 1).put("ok", result.isSuccess)
                                .put("ms",(System.nanoTime() - began) / 1_000_000)
                                .put("error",result.exceptionOrNull()?.javaClass?.simpleName)
                        } }
                        withTimeout(2000) { while (ready.get() != 44) delay(2) }
                        gate.complete(Unit)
                        if (!warm) withTimeout(2500) { while (c.dnsStats().waitingForSlot == 0) delay(2) }
                        echo(existing, if (warm) 93 else 91)
                        val outcomes = work.awaitAll()
                        rows.put(JSONObject().put("warm", warm).put("connections", JSONArray(outcomes)))
                    }
                }
            }
        } finally {
            http.stop();socks.stop();scope.cancel();reactor.stop();c.cancelPendingDns()
            withTimeout(5000) { scope.coroutineContext[Job]!!.join() }
        }
        val stats = c.dnsStats()
        val report = JSONObject().put("batches", rows).put("uniqueLookups", calls.size)
            .put("lookupCount", calls.values.sumOf { it.get() }).put("peak", peak.get())
            .put("admittedAfterWait",stats.admittedAfterWait).put("endInflight",stats.inflight)
            .put("endWaiting",stats.waitingForSlot)
        File(InstrumentationRegistry.getInstrumentation().targetContext.filesDir,"dns-burst-results.json").writeText(report.toString())
        assertEquals(2, rows.length())
        for (batch in 0 until rows.length()) {
            val conns = rows.getJSONObject(batch).getJSONArray("connections")
            assertEquals(44, (0 until conns.length()).count { conns.getJSONObject(it).getBoolean("ok") })
        }
        assertEquals(45, calls.size)
        assertTrue(calls.values.all { it.get()==1 })
        assertEquals(12, peak.get())
        assertTrue(stats.admittedAfterWait>0)
        assertEquals(0,stats.inflight)
        assertEquals(0,stats.waitingForSlot)
    }

    private fun pair(): Pair<SocketChannel, SocketChannel> = ServerSocketChannel.open().use { ss ->
        ss.bind(InetSocketAddress(loop, 0)); SocketChannel.open(ss.localAddress) to ss.accept()
    }
    private suspend fun flow(nio: Boolean): Long = coroutineScope {
        val (client, c) = pair(); val (server, u) = pair()
        val reactor = NioRelayReactor(1, 100).apply { start() }
        val host = if (nio) "nio-progress.example" else "blocking-progress.example"
        val trace = RequestTrace.open("HTTP", client.socket().localPort)
        if (nio) { c.configureBlocking(false); u.configureBlocking(false) }
        val relay = launch(Dispatchers.IO) {
            if (nio) reactor.relay(c, u, 8192, 1500, host, trace) { _, _ -> }
            else RelayEngine().relay(c.socket(), u.socket(), 8192, 1500, Dispatchers.IO, host = host, trace = trace)
        }
        val writer = launch(Dispatchers.IO) {
            val initial = ByteBuffer.wrap(ByteArray(512 * 1024) { (it % 251).toByte() })
            while (initial.hasRemaining()) server.write(initial)
            repeat(128) { delay(250); server.write(ByteBuffer.wrap(byteArrayOf(7))) }
            server.shutdownOutput()
        }
        try {
            val received = withContext(Dispatchers.IO) {
                client.socket().soTimeout = 5000
                val expected = ByteArray(512 * 1024) { (it % 251).toByte() } + ByteArray(128) { 7 }
                val actual = ByteArray(expected.size); DataInputStream(client.socket().getInputStream()).readFully(actual)
                assertArrayEquals(expected, actual); expected.size.toLong()
            }
            writer.join(); client.shutdownOutput(); withTimeout(4000) { relay.join() }
            received
        } finally {
            listOf(client, c, server, u).forEach { runCatching { it.close() } }
            writer.cancelAndJoin(); relay.cancelAndJoin(); reactor.stop()
        }
    }

    @Test fun activeProgressIsRecordedWithoutBreakingOneWayTrafficOrHalfClose() = runBlocking {
        owned(); val previous = FileLog.enabled; FileLog.enabled = true
        try {
            val results = withTimeout(45000) { listOf(async { flow(true) }, async { flow(false) }).awaitAll() }
            assertEquals(listOf(524416L, 524416L), results)
            val log = FileLog.snapshot()
            for (host in listOf("nio-progress.example", "blocking-progress.example")) {
                val rows = log.lineSequence().filter { "evt=req.progress " in it && "host=$host " in it }.toList()
                assertEquals("one bounded sample in a 32-second flow: $host", 1, rows.size)
                assertTrue(rows.single().contains("windowMs=")); assertTrue(rows.single().contains("upstreamReadAgoMs="))
            }
            File(InstrumentationRegistry.getInstrumentation().targetContext.filesDir, "runtime-313-native-progress.txt")
                .writeText(log.lineSequence().filter { "-progress.example" in it }.joinToString("\n"))
        } finally { FileLog.enabled = previous }
    }
}
