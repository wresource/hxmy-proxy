package com.mzstd.hxmyproxy.core.proxy

import com.mzstd.hxmyproxy.core.rules.RuleAction
import com.mzstd.hxmyproxy.core.rules.RuleDecision
import com.mzstd.hxmyproxy.core.rules.RuleEngine
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import java.io.Closeable
import java.io.OutputStream
import java.net.Socket

/** Owns one parsed TCP request, including one exchange on an HTTP keep-alive connection. */
internal class TcpRuleExchange(
    private val host: String, private val client: Socket, private val owner: Job, private val trace: RequestTrace,
) {
    private var open = true
    private var upstream: Closeable? = null

    @Synchronized
    fun attach(socket: Closeable) {
        if (!open) {
            socket.closeQuietly()
            throw CancellationException(RequestTrace.RULE_CHANGED)
        }
        upstream = socket
    }

    fun retire(next: RuleAction) {
        val peer = synchronized(this) {
            if (!open) return
            open = false
            upstream
        }
        runCatching { trace.ruleChanged(host, next) }
        owner.cancel(CancellationException(RequestTrace.RULE_CHANGED))
        client.closeQuietly()
        peer?.closeQuietly()
    }

    @Synchronized
    fun finish() { open = false; upstream = null }
}

internal suspend inline fun <T> tcpRequestBoundary(
    engine: RuleEngine?, client: Socket, trace: RequestTrace, host: String, output: OutputStream,
    onFailure: (OutputStream?, Throwable) -> T,
    block: (OutputStream, RuleDecision?, TcpRuleExchange?) -> T,
): T {
    return requestBoundary(trace, host, output, onFailure) { response ->
        if (engine == null) return block(response, null, null)
        val exchange = TcpRuleExchange(host, client, checkNotNull(currentCoroutineContext()[Job]), trace)
        val route = engine.openTcpRoute(host, client.inetAddress, exchange::retire)
        try { block(response, route.decision, exchange) }
        finally {
            exchange.finish()
            engine.endTcpRoute(route)
        }
    }
}
