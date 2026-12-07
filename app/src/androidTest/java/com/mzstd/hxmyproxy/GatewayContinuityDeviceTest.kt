package com.mzstd.hxmyproxy

import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Build
import android.os.SystemClock
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import com.mzstd.hxmyproxy.core.model.ConnectionLimits
import com.mzstd.hxmyproxy.core.model.ProxySettings
import com.mzstd.hxmyproxy.core.network.SystemDnsLookup
import com.mzstd.hxmyproxy.core.proxy.*
import com.mzstd.hxmyproxy.core.security.AllowAllAccessController
import com.mzstd.hxmyproxy.core.security.EgressGuard
import com.mzstd.hxmyproxy.core.security.NoAuthAuthenticator
import com.mzstd.hxmyproxy.service.ProxyForegroundService
import com.mzstd.hxmyproxy.testsupport.VerificationEntryPoint
import dagger.hilt.android.EntryPointAccessors
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.DataInputStream
import java.io.EOFException
import java.io.File
import java.net.*
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit

/** Real sockets in the explicitly selected, read-only Android Studio emulator. */
class GatewayContinuityDeviceTest {
    private val ins = InstrumentationRegistry.getInstrumentation()
    private val ctx = ins.targetContext
    private val loop = InetAddress.getByName("127.0.0.1")
    private fun owned() = assumeTrue(Build.HARDWARE == "ranchu" && InstrumentationRegistry.getArguments().getString("ownedGateway") == "true")
    private fun await(label: String, f: () -> Boolean) {
        val end = SystemClock.elapsedRealtime() + 10_000
        while (!f() && SystemClock.elapsedRealtime() < end) Thread.sleep(20)
        assertTrue(label, f())
    }
    private fun head(s: Socket): String = buildString {
        val input = s.getInputStream()
        while (!endsWith("\r\n\r\n")) { val b = input.read(); if (b < 0) throw EOFException(); append(b.toChar()); check(length < 16384) }
    }
    private fun request(s: Socket, data: String) { s.getOutputStream().write(data.toByteArray(Charsets.US_ASCII)) }
    private fun open(ip: InetAddress, port: Int) = Socket().apply { soTimeout = 3000; connect(InetSocketAddress(ip, port), 2000) }
    private fun connect(s: Socket, name: String, port: Int) {
        request(s, "CONNECT $name:$port HTTP/1.1\r\nHost: $name:$port\r\n\r\n"); assertTrue(head(s).startsWith("HTTP/1.1 200 "))
    }
    private fun socks(s: Socket, name: String, port: Int) {
        val input = DataInputStream(s.getInputStream()); val out = s.getOutputStream()
        out.write(byteArrayOf(5,1,0)); assertEquals(0x0500, input.readUnsignedShort())
        val domain = name.toByteArray(Charsets.US_ASCII)
        out.write(byteArrayOf(5,1,0,3,domain.size.toByte()) + domain + byteArrayOf((port ushr 8).toByte(),port.toByte()))
        val response = ByteArray(10); input.readFully(response); assertEquals(0, response[1].toInt())
    }
    private fun echo(client: Socket, peer: Socket, value: Int) {
        client.getOutputStream().write(value); assertEquals(value, peer.getInputStream().read())
        peer.getOutputStream().write(value + 1); assertEquals(value + 1,client.getInputStream().read())
    }

    @Test fun clientAndDestinationFamiliesAreIndependentOnBothTcpEntries() = runBlocking {
        owned()
        val v6 = InetAddress.getByName("::1")
        val access = com.mzstd.hxmyproxy.core.security.SubnetAccessController().apply { update(setOf(loop, v6)) }
        val connector = OutboundConnector(object : EgressGuard {
            override fun isAllowed(addr: InetAddress) = addr.isLoopbackAddress
        }, systemDns = SystemDnsLookup { _, _ -> error("numeric targets require no resolver") })
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val reactor = NioRelayReactor(1).also { it.start() }
        val servers = listOf(
            HttpProxyServer(Dispatchers.IO, access, ConnectionRegistry(), connector, RelayEngine(),
                { NoAuthAuthenticator }, { ConnectionLimits() }, Dispatchers.IO, nioReactor = reactor, useNioRelay = true),
            Socks5ProxyServer(Dispatchers.IO, access, ConnectionRegistry(), connector, RelayEngine(),
                { NoAuthAuthenticator }, { ConnectionLimits() }, Dispatchers.IO, nioReactor = reactor, useNioRelay = true),
        )
        val results = org.json.JSONArray()
        try {
            for (server in servers) {
                server.start(scope, 0) // Same wildcard bind as the production listeners.
                await("dual-stack listener") { server.boundPort.value != null }
                for (clientIp in listOf(loop, v6)) for (target in listOf(loop, v6)) {
                    ServerSocket(0, 2, target).use { origin ->
                        origin.soTimeout = 3000
                        open(clientIp, requireNotNull(server.boundPort.value)).use { client ->
                            if (server is HttpProxyServer) {
                                connect(client, if (target is Inet6Address) "[::1]" else "127.0.0.1", origin.localPort)
                            } else {
                                val input = DataInputStream(client.getInputStream())
                                val out = client.getOutputStream()
                                out.write(byteArrayOf(5, 1, 0))
                                assertEquals(0x0500, input.readUnsignedShort())
                                val kind: Byte = if (target is Inet6Address) 4 else 1
                                out.write(byteArrayOf(5, 1, 0, kind) + target.address +
                                    byteArrayOf((origin.localPort ushr 8).toByte(), origin.localPort.toByte()))
                                val reply = ByteArray(10)
                                input.readFully(reply)
                                assertEquals(0, reply[1].toInt())
                            }
                            origin.accept().use { peer ->
                                peer.soTimeout = 3000
                                assertEquals(target, peer.localAddress)
                                echo(client, peer, 51)
                            }
                            results.put(JSONObject().put("protocol", if (server is HttpProxyServer) "HTTP" else "SOCKS5")
                                .put("client", client.localAddress.hostAddress).put("target", target.hostAddress))
                        }
                    }
                }
            }
            assertEquals(8, results.length())
            File(ctx.filesDir, "gateway-families.json").writeText(results.toString())
        } finally { servers.forEach { it.stop() }; scope.cancel(); reactor.stop(); connector.cancelPendingDns() }
    }

    @Test fun liveHttpAndSocksSurviveChangesToTheOtherListener() {
        owned(); val entry = EntryPointAccessors.fromApplication(ctx.applicationContext, VerificationEntryPoint::class.java)
        val repo = entry.repository(); val settings = entry.settings(); val original = runBlocking { settings.settings.first() }
        val cm = ctx.getSystemService(ConnectivityManager::class.java)
        val net = cm.allNetworks.first { cm.getNetworkCapabilities(it)?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == false }
        val link = requireNotNull(cm.getLinkProperties(net)); val ip = link.linkAddresses.map { it.address }.filterIsInstance<Inet4Address>().first()
        val ports = List(4) { ServerSocket(0, 8, ip) }.let { ss -> try { ss.map { it.localPort } } finally { ss.forEach { it.close() } } }
        val (http, socks, pac, moved) = ports
        fun change(f: (ProxySettings) -> ProxySettings) = runBlocking { settings.update(f) }
        fun get(port: Int, path: String): String = open(ip,port).use { s -> request(s,"GET $path HTTP/1.1\r\nHost: phone\r\n\r\n"); assertTrue(head(s).startsWith("HTTP/1.1 200")); s.getInputStream().reader().readText() }
        runBlocking { settings.setOnboardingCompleted(true) }
        ActivityScenario.launch(MainActivity::class.java).use {
            ProxyForegroundService.stop(ctx); await("stopped") { !repo.isRunning() }
            try {
                change { ProxySettings(httpPort=http,socksPort=socks,pacPort=pac,selectedInterfaceIds=setOf("${link.interfaceName}/${ip.hostAddress}"),blockPrivateLanEgress=false,backupDnsEnabled=false) }
                ProxyForegroundService.start(ctx); await("listeners ready") { repo.state.value.diagnostics.let { it.httpPortUp && it.socksPortUp && it.pacPortUp } }
                ServerSocket(0,8,ip).use { origin ->
                    origin.soTimeout=3000
                    open(ip,http).use { a -> connect(a,ip.hostAddress!!,origin.localPort); origin.accept().use { pa ->
                        pa.soTimeout=3000; echo(a,pa,10)
                        val originalSession=JSONObject(get(http,"/__hxmyproxy/capabilities")).getString("session_id")
                        File(ctx.filesDir, "gateway-both.pac").writeText(get(pac, "/proxy.pac"))
                        open(ip,socks).use { old -> socks(old,ip.hostAddress!!,origin.localPort); origin.accept().use { ps ->
                            ps.soTimeout=3000; echo(old,ps,20); change { it.copy(socksEnabled=false) }
                            await("SOCKS disabled, HTTP ready") { repo.state.value.let { !it.diagnostics.socksEnabled && it.diagnostics.httpPortUp } }
                            echo(a,pa,30)
                            assertTrue("disabled TCP closed", runCatching { old.getInputStream().read()==-1 }.getOrElse { it is SocketException })
                            assertTrue(runCatching { open(ip,socks).use { } }.exceptionOrNull() is ConnectException)
                            val caps=JSONObject(get(http,"/__hxmyproxy/capabilities")); assertTrue(caps.isNull("socks5"));assertEquals(originalSession,caps.getString("session_id"))
                            val script=get(pac,"/proxy.pac"); File(ctx.filesDir, "gateway-http-only.pac").writeText(script);assertTrue(script.contains("PROXY ${ip.hostAddress}:$http"));assertFalse(script.contains("SOCKS5 ${ip.hostAddress}:$socks"))
                            open(ip,http).use { fresh -> connect(fresh,ip.hostAddress!!,origin.localPort); origin.accept().use { p -> p.soTimeout=3000;echo(fresh,p,40) } }
                        } }
                        ServerSocket(socks, 4, ip).use {
                            change { it.copy(socksEnabled = true) }
                            await("unavailable SOCKS is reported") { com.mzstd.hxmyproxy.core.model.ProxyProtocol.SOCKS5 in repo.state.value.portBindErrors }
                            assertFalse(get(pac, "/proxy.pac").contains("SOCKS5 ${ip.hostAddress}:$socks"))
                            echo(a, pa, 45)
                        }
                        // Changing a different listener retries the failed bind, retaining the live HTTP listener.
                        change { it.copy(pacEnabled = false) }
                        await("recovered SOCKS") { repo.state.value.diagnostics.socksPortUp }
                        echo(a,pa,50)
                        open(ip,socks).use { keep -> socks(keep,ip.hostAddress!!,origin.localPort);origin.accept().use { pkeep ->
                            pkeep.soTimeout=3000;echo(keep,pkeep,60);change { it.copy(httpPort=moved,pacEnabled=false) }
                            await("HTTP moved") { runCatching { JSONObject(get(moved,"/__hxmyproxy/capabilities")).getJSONObject("socks5").getInt("port")==socks }.getOrDefault(false) }
                            echo(keep,pkeep,70);assertTrue(runCatching { open(ip,http).use { } }.exceptionOrNull() is ConnectException)
                        } }
                    } }
                }
            } finally { ProxyForegroundService.stop(ctx);await("cleanup") { !repo.isRunning() };change { original } }
        }
    }

    @Test fun httpDatagramsSurviveSocksToggleAndNativeAssociationIsReleased() {
        owned()
        val fixturePort = InstrumentationRegistry.getArguments().getString("ownedUdpPeerPort")?.toIntOrNull()
        assumeTrue("requires the runner's host-loopback echo peer", fixturePort != null && fixturePort in 1..65535)
        val targetPort = requireNotNull(fixturePort)
        val gateway = InetAddress.getByName("10.0.2.2")
        val entry = EntryPointAccessors.fromApplication(ctx.applicationContext, VerificationEntryPoint::class.java)
        val repo = entry.repository()
        val settings = entry.settings()
        val original = runBlocking { settings.settings.first() }
        val cm = ctx.getSystemService(ConnectivityManager::class.java)
        val net = cm.allNetworks.first { cm.getNetworkCapabilities(it)?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == false }
        val link = requireNotNull(cm.getLinkProperties(net))
        val ip = link.linkAddresses.map { it.address }.filterIsInstance<Inet4Address>().first()
        val ports = List(2) { ServerSocket(0, 8, ip) }.let { ss -> try { ss.map { it.localPort } } finally { ss.forEach { it.close() } } }
        val (http, socks) = ports
        fun change(f: (ProxySettings) -> ProxySettings) = runBlocking { settings.update(f) }
        fun stop() { ProxyForegroundService.stop(ctx); await("sharing stopped") { !repo.isRunning() } }
        fun capabilities() = open(ip, http).use { socket ->
            request(socket, "GET /__hxmyproxy/capabilities HTTP/1.1\r\nHost: phone\r\n\r\n")
            assertTrue(head(socket).startsWith("HTTP/1.1 200")); JSONObject(socket.getInputStream().reader().readText())
        }
        runBlocking { settings.setOnboardingCompleted(true) }
        ActivityScenario.launch(MainActivity::class.java).use {
            stop()
            try {
                change { ProxySettings(httpPort = http, socksPort = socks, pacEnabled = false,
                    selectedInterfaceIds = setOf("${link.interfaceName}/${ip.hostAddress}"), blockPrivateLanEgress = false, backupDnsEnabled = false) }
                ProxyForegroundService.start(ctx)
                await("both listeners ready") { repo.state.value.diagnostics.let { it.httpPortUp && it.socksPortUp } }
                val id = capabilities().getString("session_id")
                open(ip,http).use { h1 ->
                        request(h1, "GET /.well-known/masque/udp/${gateway.hostAddress}/$targetPort/ HTTP/1.1\r\n" +
                            "Host: phone\r\nConnection: Upgrade\r\nUpgrade: connect-udp\r\nCapsule-Protocol: ?1\r\nX-HxmyProxy-Session: $id\r\n\r\n")
                        val responseHead = head(h1)
                        assertTrue(responseHead, responseHead.startsWith("HTTP/1.1 101"))
                        fun datagram(value: Int) {
                            h1.getOutputStream().write(byteArrayOf(0,2,0,value.toByte()))
                            val response=ByteArray(4); DataInputStream(h1.getInputStream()).readFully(response)
                            assertArrayEquals(byteArrayOf(0,2,0,(value+1).toByte()),response)
                        }
                        datagram(10)
                        open(ip,socks).use { association ->
                            val input = DataInputStream(association.getInputStream())
                            association.getOutputStream().write(byteArrayOf(5,1,0)); assertEquals(0x0500,input.readUnsignedShort())
                            association.getOutputStream().write(byteArrayOf(5,3,0,1,0,0,0,0,0,0))
                            assertEquals(0x0500,input.readUnsignedShort());input.readUnsignedByte();assertEquals(1,input.readUnsignedByte())
                            val address=ByteArray(4);input.readFully(address);val udpPort=input.readUnsignedShort()
                            val header=byteArrayOf(0,0,0,1)+gateway.address+byteArrayOf((targetPort ushr 8).toByte(),targetPort.toByte())
                            DatagramSocket(0,ip).use { sender ->
                                sender.soTimeout=3500;val packet=header+byteArrayOf(42)
                                sender.send(DatagramPacket(packet,packet.size,InetAddress.getByAddress(address),udpPort))
                                val reply=DatagramPacket(ByteArray(32),32);sender.receive(reply);assertEquals(43,reply.data[reply.length-1].toInt())
                            }
                            change { it.copy(socksEnabled=false) }
                            await("SOCKS removed from capabilities") { capabilities().isNull("socks5") }
                            assertTrue("UDP association revoked", runCatching { input.read()==-1 }.getOrElse { it is SocketException })
                            datagram(20)
                            change { it.copy(socksEnabled=true) }
                            await("SOCKS published again") { capabilities().optJSONObject("socks5")?.optBoolean("udp_associate") == true }
                            assertEquals(id, capabilities().getString("session_id")); datagram(30)
                        }
                }
            } finally { stop();change { original } }
        }
    }

    @Test fun queuedDialDoesNotFanOutAndAnExistingTunnelStillTransfersOnBothEntrances() = runBlocking {
        owned()
        val addresses = listOf(loop, InetAddress.getByName("127.0.0.2"), InetAddress.getByName("127.0.0.3"))
        val executor = ThreadPoolExecutor(1, 1, 10, TimeUnit.SECONDS, LinkedBlockingQueue())
        executor.asCoroutineDispatcher().use { dispatcher ->
            val connector = OutboundConnector(object : EgressGuard {
                override fun isAllowed(addr: InetAddress) = addr.isLoopbackAddress
            }, connectDispatcher = dispatcher, systemDns = SystemDnsLookup { _, _ -> addresses })
                .apply { backupDnsEnabled = false }
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            val reactor = NioRelayReactor(1, 100).also { it.start() }
            val servers = listOf(
                HttpProxyServer(Dispatchers.IO, AllowAllAccessController, ConnectionRegistry(), connector, RelayEngine(),
                    { NoAuthAuthenticator }, { ConnectionLimits() }, Dispatchers.IO, nioReactor = reactor, useNioRelay = true),
                Socks5ProxyServer(Dispatchers.IO, AllowAllAccessController, ConnectionRegistry(), connector, RelayEngine(),
                    { NoAuthAuthenticator }, { ConnectionLimits() }, Dispatchers.IO, nioReactor = reactor, useNioRelay = true),
            )
            try {
                ServerSocket(0, 8, loop).use { origin ->
                    origin.soTimeout = 3000
                    for (server in servers) {
                        server.start(scope, 0, loop)
                        await("listener") { server.boundPort.value != null }
                        val port = requireNotNull(server.boundPort.value)
                        fun handshake(client: Socket, name: String) {
                            if (server is HttpProxyServer) connect(client, name, origin.localPort)
                            else socks(client, name, origin.localPort)
                        }
                        open(loop, port).use { existing ->
                            handshake(existing, "existing.example")
                            origin.accept().use { peer ->
                                peer.soTimeout = 3000
                                val release = CountDownLatch(1)
                                executor.execute { release.await(8, TimeUnit.SECONDS) }
                                try {
                                    open(loop, port).use { next ->
                                        val newTunnel = async(Dispatchers.IO) { handshake(next, "next.example") }
                                        try {
                                            await("dial queued") { executor.queue.isNotEmpty() }
                                            delay(2L * ProxyTuning.HE_ATTEMPT_DELAY_MS + 100)
                                            assertEquals(1, executor.queue.size)
                                            echo(existing, peer, 41)
                                            release.countDown()
                                            newTunnel.await()
                                            origin.accept().use { second -> second.soTimeout = 3000; echo(next, second, 51) }
                                        } finally { release.countDown(); newTunnel.cancelAndJoin() }
                                    }
                                } finally { release.countDown() }
                            }
                        }
                        server.stop()
                    }
                }
            } finally { servers.forEach { it.stop() }; scope.cancel(); reactor.stop(); connector.cancelPendingDns() }
        }
    }

    @Test fun bufferedConnectKeepsEarlyBinaryDataAndHalfCloseOnBothRelays() {
        owned()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val connector = OutboundConnector(object : EgressGuard {
            override fun isAllowed(addr: InetAddress) = addr == loop
        }).apply { backupDnsEnabled = false }
        val reactor = NioRelayReactor(1, 100).also { it.start() }
        val payload = ByteArray(12289) { (it % 251).toByte() }
        try {
            ServerSocket(0, 4, loop).use { origin ->
                origin.soTimeout = 3000
                for (nio in listOf(false, true)) {
                    val proxy = HttpProxyServer(Dispatchers.IO, AllowAllAccessController, ConnectionRegistry(),
                        connector, RelayEngine(), { NoAuthAuthenticator }, { ConnectionLimits() }, Dispatchers.IO,
                        nioReactor = reactor, useNioRelay = nio)
                    try {
                        proxy.start(scope, 0, loop)
                        await("loopback HTTP listener") { proxy.boundPort.value != null }
                        open(loop, requireNotNull(proxy.boundPort.value)).use { client ->
                            val target = "127.0.0.1:${origin.localPort}"
                            val headers = "CONNECT $target HTTP/1.1\r\nHost: $target\r\n\r\n".toByteArray()
                            client.getOutputStream().write(headers + payload)
                            client.shutdownOutput()
                            assertTrue(head(client).startsWith("HTTP/1.1 200 "))
                            origin.accept().use { peer ->
                                peer.soTimeout = 3000
                                assertArrayEquals(payload, peer.getInputStream().readBytes())
                                peer.getOutputStream().write(payload)
                                peer.shutdownOutput()
                                assertArrayEquals(payload, client.getInputStream().readBytes())
                            }
                        }
                    } finally { proxy.stop() }
                }
            }
        } finally { scope.cancel(); reactor.stop(); connector.cancelPendingDns() }
    }

    /** Same clean browser process and TLS origin in each mode. The first DNS address has
     * no listener; the second is the fixture. The host runner owns all browser profiles. */
    @Test fun isolatedBrowserComparison() {
        owned()
        val args = InstrumentationRegistry.getArguments()
        assumeTrue(args.getString("ownedBrowser") == "true")
        val cacheComparison = args.getString("ownedCacheComparison") == "true"
        val resolverCalls = java.util.concurrent.ConcurrentHashMap<String, Int>()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val c = OutboundConnector(object : EgressGuard { override fun isAllowed(addr: InetAddress) = addr.isLoopbackAddress },
            systemDns = SystemDnsLookup { _, name ->
                if (cacheComparison) {
                    check(name.matches(Regex("p[0-9]+\\.mail\\.fixture\\.test")))
                    resolverCalls.merge(name, 1, Int::plus)
                    listOf(loop)
                } else {
                    check(name == "mail.fixture.test")
                    listOf(InetAddress.getByName("127.0.0.2"), loop)
                }
            })
            .apply { backupDnsEnabled = false }
        val r = NioRelayReactor(1, 100).also { it.start() }; val reg = ConnectionRegistry(); val engine = RelayEngine()
        val http = HttpProxyServer(Dispatchers.IO, AllowAllAccessController, reg, c,engine, { NoAuthAuthenticator },
            { ConnectionLimits() }, Dispatchers.IO, nioReactor=r,useNioRelay=true)
        val socks = Socks5ProxyServer(Dispatchers.IO, AllowAllAccessController, reg, c,engine, { NoAuthAuthenticator },
            { ConnectionLimits() }, Dispatchers.IO, nioReactor=r,useNioRelay=true)
        try {
            http.start(scope,0,loop);socks.start(scope,0,loop)
            await("loopback listeners") { http.boundPort.value != null && socks.boundPort.value != null }
            File(ctx.filesDir,"browser-ports.json").writeText(JSONObject().put("http",http.boundPort.value).put("socks",socks.boundPort.value).toString())
            for (i in 0 until 1200) {
                if (File(ctx.filesDir,"browser-finished").exists()) return
                Thread.sleep(100)
            }
            fail("browser fixture deadline")
        } finally {
            listOf(http,socks).forEach { it.stop() };scope.cancel();r.stop();c.cancelPendingDns()
            if (cacheComparison) File(ctx.filesDir, "browser-dns-counts.json").writeText(JSONObject(resolverCalls.toMap()).toString())
        }
    }

    @Test fun pushPreferenceRoundTripsAndRespectsLegacyCustomTimeouts() {
        owned()
        val settings = EntryPointAccessors.fromApplication(ctx.applicationContext, VerificationEntryPoint::class.java).settings()
        runBlocking {
            val original = settings.exportJson()
            try {
                settings.update { it.copy(keepPushConnections = false) }
                val disabled = settings.exportJson()
                settings.update { it.copy(keepPushConnections = true) }
                settings.importJson(disabled)
                assertFalse(settings.settings.first().keepPushConnections)
                for ((preset, expected) in listOf("CUSTOM" to false, "BALANCED" to true)) {
                    val legacy = JSONObject(disabled)
                    legacy.getJSONObject("settings").apply {
                        remove("keep_push_connections")
                        getJSONObject("preset").put("v", preset)
                    }
                    settings.importJson(legacy.toString())
                    assertEquals(expected, settings.settings.first().keepPushConnections)
                }
            } finally { settings.importJson(original) }
        }
    }

    @Test fun pushDeliversAfter125SecondsWhileOrdinaryHttpsIsReclaimed() = runBlocking {
        owned(); val target="mtalk.google.com"; val results=JSONObject()
        val origins = listOf(5228,443).associateWith { port -> ServerSocket(port,8,loop).apply { soTimeout=5000 } }
        val scope=CoroutineScope(SupervisorJob()+Dispatchers.IO); val held=mutableListOf<Socket>();val servers=mutableListOf<ProxyServer>()
        val reactor=NioRelayReactor(1,60).also { it.start() }
        val connector=OutboundConnector(object:EgressGuard { override fun isAllowed(addr:InetAddress)=addr==loop },systemDns=SystemDnsLookup { _,_ -> listOf(loop) }).apply { backupDnsEnabled=false }
        try {
            val pairs=mutableListOf<Triple<String,Socket,Socket>>()
            for(nio in listOf(true,false)) for(isSocks in listOf(true,false)) {
                val registry=ConnectionRegistry();val engine=RelayEngine()
                val server=if(isSocks) Socks5ProxyServer(Dispatchers.IO,AllowAllAccessController,registry,connector,engine,{NoAuthAuthenticator},{ConnectionLimits()},Dispatchers.IO,nioReactor=reactor,useNioRelay=nio)
                    else HttpProxyServer(Dispatchers.IO,AllowAllAccessController,registry,connector,engine,{NoAuthAuthenticator},{ConnectionLimits()},Dispatchers.IO,nioReactor=reactor,useNioRelay=nio)
                servers+=server;server.start(scope,0,loop);await("listener") { server.boundPort.value!=null }
                for(port in listOf(5228,443)) {
                    val host=if(port==5228)target else "ordinary.example"
                    val client=open(loop,server.boundPort.value!!).also { held+=it };if(isSocks)socks(client,host,port) else connect(client,host,port)
                    val peer=origins.getValue(port).accept().also { held+=it;it.soTimeout=3000 };echo(client,peer,1)
                    pairs+=Triple("${if(isSocks) "socks" else "http"}-${if(nio) "nio" else "blocking"}-$port",client,peer)
                }
            }
            val start=SystemClock.elapsedRealtime();delay(125_000)
            for((key,client,peer) in pairs) {
                val delivered=runCatching { peer.getOutputStream().write(77); client.getInputStream().read()==77 }.getOrDefault(false)
                results.put(key,delivered)
            }
            results.put("silenceMs", SystemClock.elapsedRealtime()-start)
            File(ctx.filesDir,"push-quiet-results.json").writeText(results.toString(2))
            for((key) in pairs) assertEquals("$key $results",key.endsWith("-5228"),results.getBoolean(key))
        } finally { held.forEach { it.close() };servers.forEach { it.stop() };scope.cancel();reactor.stop();connector.cancelPendingDns();origins.values.forEach { it.close() } }
    }
}
