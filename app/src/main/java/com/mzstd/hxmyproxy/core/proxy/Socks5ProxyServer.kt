package com.mzstd.hxmyproxy.core.proxy

import com.mzstd.hxmyproxy.core.model.ConnectionLimits
import com.mzstd.hxmyproxy.core.model.ProxyProtocol
import com.mzstd.hxmyproxy.core.rules.RuleAction
import com.mzstd.hxmyproxy.core.rules.RuleEngine
import com.mzstd.hxmyproxy.core.security.AccessController
import com.mzstd.hxmyproxy.core.security.Authenticator
import com.mzstd.hxmyproxy.core.security.decodeCredentialUtf8
import android.util.Log
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.Job
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.Socket
import java.nio.channels.SocketChannel

/**
 * SOCKS5 代理（RFC1928 + RFC1929）：CONNECT、有界UDP ASSOCIATE及可路由接口上的BIND。
 *
 * 流程：greeting(方法协商) → [可选]用户名/密码子协商 → request(CONNECT) →
 * 经 [OutboundConnector] 连上游（走默认网=VPN）→ 回复 → [RelayEngine] 双向转发。
 */
class Socks5ProxyServer(
    acceptDispatcher: CoroutineDispatcher,
    accessController: AccessController,
    registry: ConnectionRegistry,
    private val connector: OutboundConnector,
    private val relay: RelayEngine,
    private val authProvider: () -> Authenticator,
    private val limitsProvider: () -> ConnectionLimits,
    /** relay 搬字节的受限派发器（与 acceptDispatcher 建连派发器分离）。 */
    private val relayDispatcher: CoroutineDispatcher,
    accounting: TrafficAccounting? = null,
    /** 规则引擎（可空，默认 null=不判定）；判为 REJECT 的目标直接拒绝（SOCKS reply 0x02）。 */
    private val ruleEngine: RuleEngine? = null,
    /** 非阻塞 relay 反应堆；为 null 或 [useNioRelay]=false 时走旧阻塞 [relay]。 */
    private val nioReactor: NioRelayReactor? = null,
    private val useNioRelay: Boolean = false,
    private val udpSession: ConnectUdpSession? = null,
    private val udpIngressFactory: SocksUdpIngressFactory? = null,
    bindFactory: TcpBindListenerFactory? = null,
    bindWaitMillis: Long = 30_000,
    dnsMessages:DnsMessageQuery? = null,
    echoMessages:EchoMessageQuery? = null,
    proxyLocalTargets: (() -> Boolean)? = null,
    private val keepPushConnections: () -> Boolean = { true },
) : TcpProxyServerBase(ProxyProtocol.SOCKS5, acceptDispatcher, accessController, registry, accounting) {
    private val udpAccess = accessController
    private val udpRegistry = registry
    private val udpAccounting = accounting
    private val bindHandler = if (udpSession != null && bindFactory != null)
        SocksBindHandler(connector,bindFactory,udpSession,ruleEngine,relay,relayDispatcher,limitsProvider,bindWaitMillis) else null
    private val httpControl=if(dnsMessages!=null||echoMessages!=null||proxyLocalTargets!=null)HttpProxyServer(acceptDispatcher,accessController,registry,connector,relay,
        authProvider,limitsProvider,relayDispatcher,accounting,ruleEngine=ruleEngine,udpSession=udpSession,
        socksCapabilities={capabilities()},dnsMessages=dnsMessages,echoMessages=echoMessages,proxyLocalTargets=proxyLocalTargets) else null

    fun capabilities(): Socks5Capabilities? = boundPort.value?.takeIf { it in 1..65535 }?.let {
        Socks5Capabilities(it,udpIngressFactory != null && udpSession?.isActive == true && udpSession.socksReactor?.isRunning == true,
            bindHandler != null && udpSession?.isActive == true)
    }

    override suspend fun handle(channel: SocketChannel, tracker: TrafficAccounting.ConnTracker?) {
        val client = channel.socket()   // 握手期阻塞流（channel 为 blocking 模式）
        client.soTimeout = ProxyTuning.HANDSHAKE_TIMEOUT_MS
        val input = client.getInputStream()
        val output = client.getOutputStream()
        val auth = authProvider()
        val authorizationEpoch = udpSession?.currentEpoch

        // 1) greeting: VER NMETHODS METHODS...
        val first=input.read()
        if((first=='G'.code||first=='P'.code)&&httpControl!=null){httpControl.handleControl(channel,tracker,first);return}
        if (first != 0x05) return
        val nMethods = input.read()
        if (nMethods <= 0) return
        val methods = ByteArray(nMethods)
        readFully(input, methods)
        val offersNoAuth = methods.any { (it.toInt() and 0xFF) == 0x00 }
        val offersUserPass = methods.any { (it.toInt() and 0xFF) == 0x02 }

        // 2) 方法选择 + [可选] RFC1929 子协商
        if (auth.enabled) {
            if (!offersUserPass) { output.write(byteArrayOf(0x05, 0xFF.toByte())); output.flush(); return }
            output.write(byteArrayOf(0x05, 0x02)); output.flush()
            if (!subnegotiateUserPass(input, output, auth)) return
        } else {
            if (!offersNoAuth) { output.write(byteArrayOf(0x05, 0xFF.toByte())); output.flush(); return }
            output.write(byteArrayOf(0x05, 0x00)); output.flush()
        }

        // 3) request: VER CMD RSV ATYP DST.ADDR DST.PORT
        if (input.read() != 0x05) return
        val cmd = input.read()
        val reserved = input.read()
        val atyp = input.read()
        var host: String? = null
        var addr: InetAddress? = null
        when (atyp) {
            0x01 -> { val b = ByteArray(4); readFully(input, b); addr = InetAddress.getByAddress(b) }
            0x04 -> { val b = ByteArray(16); readFully(input, b); addr = InetAddress.getByAddress(b) }
            0x03 -> { val len = input.read(); if (len <= 0) return; val b = ByteArray(len); readFully(input, b); host = String(b, Charsets.US_ASCII) }
            else -> { reply(output, 0x08); return }   // address type not supported
        }
        val portHi = input.read(); val portLo = input.read()
        if (portHi < 0 || portLo < 0) return
        val port = ((portHi and 0xFF) shl 8) or (portLo and 0xFF)

        if (cmd == 0x03) {
            if (reserved != 0) { reply(output, 0x01); return }
            handleUdp(channel, output, addr, port, authorizationEpoch)
            return
        }
        if (cmd == 0x02) {
            if (reserved != 0) { reply(output,0x01); return }
            val bind = bindHandler ?: run { reply(output,0x07); return }
            bind.handle(channel,output,host ?: addr?.hostAddress,port,authorizationEpoch,tracker)
            return
        }
        if (cmd != 0x01) { reply(output, 0x07); return }

        Log.i("hxmyproxy", "SOCKS5 -> ${host ?: addr?.hostAddress}:$port")
        val ruleHost = host ?: requireNotNull(addr?.hostAddress)
        val trace = RequestTrace.open("SOCKS5", channel.socket().port)
        return tcpRequestBoundary(ruleEngine, client, trace, ruleHost, output, onFailure = { writable, error ->
            if (writable != null) reply(writable, (error as? ProxyException)?.error?.socksReply ?: 1)
        }) { output, decision, route ->
            decision?.let {
                logDecision("SOCKS5", ruleHost, it)
                trace.rule(ruleHost, it.action, it.src)
            }
            val action = decision?.action
            Log.i("hxmyproxy", "RULE SOCKS5 $ruleHost -> ${action ?: RuleAction.PROXY}")
            tracker?.bindHost(ruleHost, direct = action == RuleAction.DIRECT)
            if (action == RuleAction.REJECT) {
                tracker?.recordBlocked(ruleHost)
                reply(output, 0x02); return
            }
            val bypass = action == RuleAction.DIRECT
            val limits = limitsProvider()
            val onBytes: (Long, Long) -> Unit = if (tracker != null) tracker::add else { _, _ -> }
            // 实际出口由建连层回填（含降级后的真实网络），历史流量统计据此分类累加。
            val onEgress = tracker?.let { it::bindEgress }

            // 优先 NIO 非阻塞 relay（flag 开 + reactor 可用）。connectChannel 抛 IOException（反射 fd 不可用）→ 回退阻塞。
            val connectDeadline = ConnectDeadline()
            if (useNioRelay && nioReactor != null) {
                // **失败必须落盘**：此前这条路径一次 trace.failed 都不调，0814 日志里 500 个
                // SOCKS5 请求只有 evt=req.rule、之后什么都没有——排障时它和「请求压根没到手机」同形。
                // 写法上刻意不抄 HttpProxyServer 那个 `.also{}`：这里的 `?: throw` 就在 try 内、
                // 必被下面的 catch 接住，加 .also 会立刻产出同样的双写。
                var timedOut = false
                val upstreamCh = try {
                    // 建连阶段硬上限（不含之后的 relay）；超时折成 RemoteTimeout 走既有错误路径，
                    // 由代理先于客户端放弃并回明确的 SOCKS 错误码。见 ProxyTuning.CONNECT_PHASE_TIMEOUT_MS。
                    acquireUpstream(connectDeadline.remainingMs()) {
                        if (addr != null) connector.connectChannel(addr, port, bypassVpn = bypass, onEgress = onEgress, trace = trace)
                        else connector.connectChannel(host!!, port, bypassVpn = bypass, onEgress = onEgress, trace = trace)
                    } ?: run { timedOut = true; throw ProxyException(ProxyError.RemoteTimeout) }
                } catch (e: ProxyException) {
                    trace.failed(ruleHost, e.stage ?: if (timedOut) "connect-phase-timeout" else "connect", e.error)
                    reply(output, e.error.socksReply); return
                } catch (e: IOException) {
                    // NIO 绑定失败已在 connector 节流记录，此处保留同一出口的 socketFactory 回退。
                    null
                }
                if (upstreamCh != null) {
                    upstreamCh.use {
                        route?.attach(upstreamCh)
                        reply(output, 0x00)
                        channel.configureBlocking(false)            // 切非阻塞交给 reactor（握手已完成）
                        upstreamCh.configureBlocking(false)
                        val baseIdle = limits.idleTimeoutSeconds * 1000
                        relay.withTunnelIdle(ruleHost, port, client.inetAddress, baseIdle, keepPushConnections()) { quietIdle ->
                            nioReactor.relay(channel, upstreamCh, limits.relayBufferBytes, baseIdle, quietIdle,
                                ruleHost, trace, onBytes)
                        }
                    }
                    return
                }
            }

            // 阻塞 relay（flag 关 / NIO 反射回退）：channel 仍 blocking，用 channel.socket() 走旧引擎。
            var timedOutBlocking = false
            val upstream = try {
                acquireUpstream(connectDeadline.remainingMs()) {
                    if (addr != null) connector.connect(addr, port, bypassVpn = bypass, onEgress = onEgress, trace = trace)
                    else connector.connect(host!!, port, bypassVpn = bypass, onEgress = onEgress, trace = trace)
                } ?: run { timedOutBlocking = true; throw ProxyException(ProxyError.RemoteTimeout) }
            } catch (e: ProxyException) {
                trace.failed(
                    ruleHost,
                    e.stage ?: if (timedOutBlocking) "connect-phase-timeout" else "connect",
                    e.error,
                )
                reply(output, e.error.socksReply); return
            } catch (e: IOException) {
                trace.failed(ruleHost, "connect-io", e.javaClass.simpleName)
                reply(output, ProxyError.RemoteUnreachable.socksReply); return
            }
            upstream.use {
                route?.attach(upstream)
                reply(output, 0x00)
                client.soTimeout = 0
                val baseIdle = limits.idleTimeoutSeconds * 1000
                relay.withTunnelIdle(ruleHost, port, client.inetAddress, baseIdle, keepPushConnections()) { quietIdle ->
                    relay.relay(client, upstream, limits.relayBufferBytes, baseIdle, relayDispatcher, onBytes,
                        host = ruleHost, trace = trace, quietIdleMillis = quietIdle)
                }
            }
        }
    }

    private suspend fun handleUdp(client: SocketChannel, output: OutputStream, requestedAddress: InetAddress?, sourcePort: Int,
                                  authorizationEpoch: Long?) {
        val session = udpSession
        val reactor = session?.socksReactor
        val factory = udpIngressFactory
        if (session == null || reactor == null || factory == null) { reply(output, 0x07); return }
        if (!reactor.isRunning || !session.isActive) { reply(output, 0x01); return }
        // The TCP peer is authoritative. Client hints never authorize a different sender.
        val peer = client.socket().inetAddress
        if (requestedAddress != null && !requestedAddress.isAnyLocalAddress && requestedAddress != peer) { reply(output, 0x02); return }
        val owner = currentCoroutineContext()[Job]
        val lease = session.acquire(authorizationEpoch) { reason -> owner?.cancel(CancellationException("UDP $reason")); client.closeQuietly() }
        if (lease == null) { reply(output, 0x01); return }
        lease.use {
            val ingress = try { factory.open(client.socket().localAddress) }
            catch (failure: IOException) {
                currentCoroutineContext().ensureActive()
                RequestTrace.open("SOCKS5", client.socket().port).failed(peer.hostAddress ?: "?", "udp-ingress-unavailable", failure.javaClass.simpleName)
                reply(output, 0x03); return
            }
            ingress.use {
                currentCoroutineContext().ensureActive()
                if (!lease.isCurrent) return
                val bound = ingress.channel.localAddress as java.net.InetSocketAddress
                output.write(SocksUdpCodec.boundReply(bound)); output.flush()
                reactor.relay(client, ingress, session, lease, sourcePort, connector, ruleEngine, udpRegistry,
                    udpAccounting, udpAccess, limitsProvider().idleTimeoutSeconds * 1000L)
            }
        }
    }

    /** RFC1929：VER(0x01) ULEN UNAME PLEN PASSWD → VER(0x01) STATUS。 */
    private fun subnegotiateUserPass(input: InputStream, output: OutputStream, auth: Authenticator): Boolean {
        if (input.read() != 0x01) return false
        val ulen = input.read(); if (ulen < 0) return false
        val u = ByteArray(ulen); readFully(input, u)
        val plen = input.read(); if (plen < 0) return false
        val p = ByteArray(plen); readFully(input, p)
        val username = decodeCredentialUtf8(u)
        val password = decodeCredentialUtf8(p)
        val ok = username != null && password != null && auth.verify(username,password)
        output.write(byteArrayOf(0x01, (if (ok) 0 else 1).toByte()))
        output.flush()
        return ok
    }

    /** 回复：VER REP RSV ATYP=IPv4 BND.ADDR=0.0.0.0 BND.PORT=0。 */
    private fun reply(output: OutputStream, rep: Int) {
        output.write(byteArrayOf(0x05, rep.toByte(), 0x00, 0x01, 0, 0, 0, 0, 0, 0))
        output.flush()
    }
}

/** Actual listener state, not a promise of Internet reachability through a carrier/VPN NAT. */
data class Socks5Capabilities(val port: Int, val udpAssociate: Boolean, val bind: Boolean)
