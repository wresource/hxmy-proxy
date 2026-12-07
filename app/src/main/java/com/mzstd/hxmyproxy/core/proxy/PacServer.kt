package com.mzstd.hxmyproxy.core.proxy

import com.mzstd.hxmyproxy.core.model.ProxyProtocol
import com.mzstd.hxmyproxy.core.security.AccessController
import kotlinx.coroutines.CoroutineDispatcher
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.net.URLDecoder
import java.nio.channels.SocketChannel

/**
 * 极简 HTTP 服务，承载三条路由：
 * - `GET /proxy.pac` — PAC（MIME `application/x-ns-proxy-autoconfig`），内容由 [pacForLocalAddress] 动态生成。
 * - `GET /`、`/setup` — 扫码配置落地页（按 User-Agent 分发各端引导，见 [SetupPageGenerator]）。
 * - `GET /hxmy.mobileconfig?ssid=…` — Apple 配置描述文件（为指定 Wi-Fi 设自动代理）。
 *
 * 落地页/描述文件里引用的回链「基址」直接取**本次连接的本机地址**（扫码设备正是连到它），
 * 故多接口下也总是给出可达地址；无需额外注入 base provider。
 */
class PacServer internal constructor(
    ioDispatcher: CoroutineDispatcher,
    accessController: AccessController,
    registry: ConnectionRegistry,
    /** HTTP 代理端口提供者：HTTP 启用时返回端口、否则 null。非 null → iPhone 描述文件用 Manual HTTP（免 PAC，最稳）。 */
    private val httpProxyPort: () -> Int?,
    private val pacForLocalAddress: (String?) -> String?,
) : TcpProxyServerBase(ProxyProtocol.PAC, ioDispatcher, accessController, registry) {

    constructor(ioDispatcher: CoroutineDispatcher, accessController: AccessController, registry: ConnectionRegistry,
                httpProxyPort: () -> Int? = { null }, pacProvider: () -> String) :
        this(ioDispatcher, accessController, registry, httpProxyPort, { _: String? -> pacProvider() })

    override suspend fun handle(channel: SocketChannel, tracker: TrafficAccounting.ConnTracker?) {
        val client = channel.socket()   // 握手期阻塞流（channel 为 blocking 模式）
        client.soTimeout = ProxyTuning.HANDSHAKE_TIMEOUT_MS
        val input = client.getInputStream().buffered()
        val output = client.getOutputStream()

        val requestLine = try { readAsciiLine(input) }
        catch (_: HttpMetadataLimitException) { writeResponse(output,414,"URI Too Long",null,null);return } ?: return
        // 读请求头：丢弃其余，留 User-Agent（按平台分发）与 Accept-Language（落地页/描述文件双语）。
        var userAgent = ""
        var acceptLanguage = ""
        val budget = HttpHeaderBudget()
        try { while (true) {
            val l = readAsciiLine(input) ?: break
            if (l.isEmpty()) break
            budget.observe(l)
            if (l.length >= 11 && l.regionMatches(0, "User-Agent:", 0, 11, ignoreCase = true)) {
                userAgent = l.substring(11).trim()
            }
            if (l.length >= 16 && l.regionMatches(0, "Accept-Language:", 0, 16, ignoreCase = true)) {
                acceptLanguage = l.substring(16).trim()
            }
        } } catch (_: HttpMetadataLimitException) { writeResponse(output,431,"Request Header Fields Too Large",null,null);return }
        // 语言跟扫码设备的浏览器走（可能是英文电脑），与手机 app 语言无关。
        val zh = SetupPageGenerator.isZh(acceptLanguage)

        val parts = requestLine.split(' ')
        val method = parts.getOrNull(0) ?: ""
        val rawTarget = parts.getOrNull(1) ?: "/"
        val path = rawTarget.substringBefore('?')
        val query = rawTarget.substringAfter('?', "")

        if (!method.equals("GET", ignoreCase = true)) {
            writeResponse(output, 405, "Method Not Allowed", null, null); return
        }

        // 本机为这次连接对外的地址（扫码设备连的就是它）→ 拼回链基址。
        val local = client.localSocketAddress as? InetSocketAddress
        val ip = local?.address?.hostAddress
        // IPv6 进 URL 要方括号（RFC 3986 §3.2.2），否则 http://fd00::1:8899 解析不了。
        val urlHost = ip?.let { if (it.contains(':')) "[${it.substringBefore('%')}]" else it }
        val base = if (local != null && urlHost != null) "http://$urlHost:${local.port}" else null
        // HTTP 启用 → 给 iPhone 用 Manual HTTP 描述文件（host=本机IP、port=httpPort），免 PAC 拉取最稳。
        val manualHttp = httpProxyPort()?.let { port -> ip?.let { it to port } }

        when (path) {
            "/proxy.pac" -> {
                val script = pacForLocalAddress(ip)
                if (script == null) {
                    writeResponse(output, 503, "Service Unavailable", "text/plain; charset=utf-8",
                        "Proxy listeners are not ready".toByteArray(), cacheControl = "no-store")
                    return
                }
                val body = script.toByteArray(Charsets.UTF_8)
                // 给 PAC 明确缓存语义：iOS 对无 Cache-Control 的 PAC 可能在每个网络事件反复 fetch，
                // 放大「某次 fetch 撞上不可达就超时」的概率；max-age 让其缓存一小段，降低撞窗口频率。
                writeResponse(
                    output, 200, "OK", "application/x-ns-proxy-autoconfig", body,
                    cacheControl = "max-age=300",
                )
            }
            "/", "/setup" -> {
                if (base == null) { writeNoBase(output, zh); return }
                val html = SetupPageGenerator.html(base, userAgent, manualProxy = manualHttp != null, zh = zh)
                    .toByteArray(Charsets.UTF_8)
                writeResponse(output, 200, "OK", "text/html; charset=utf-8", html)
            }
            "/hxmy.mobileconfig" -> {
                if (base == null) { writeNoBase(output, zh); return }
                val ssid = parseSsid(query)
                val cfg = SetupPageGenerator.mobileconfig(base, ssid, manualHttp, zh = zh).toByteArray(Charsets.UTF_8)
                writeResponse(
                    output, 200, "OK", "application/x-apple-aspen-config", cfg,
                    disposition = "attachment; filename=\"hxmy.mobileconfig\"",
                )
            }
            else -> writeResponse(output, 404, "Not Found", null, null)
        }
    }

    /** 从查询串解析 `ssid`（URL 解码）；缺省空串。 */
    private fun parseSsid(query: String): String {
        if (query.isEmpty()) return ""
        for (kv in query.split('&')) {
            val i = kv.indexOf('=')
            if (i > 0 && kv.substring(0, i) == "ssid") {
                return try { URLDecoder.decode(kv.substring(i + 1), "UTF-8") } catch (e: Exception) { "" }
            }
        }
        return ""
    }

    private fun writeNoBase(output: OutputStream, zh: Boolean) {
        val msg = (
            if (zh) "请先在 hxmy proxy 里选择接口并启动共享。"
            else "Please select an interface and start sharing in hxmy proxy first."
            ).toByteArray(Charsets.UTF_8)
        writeResponse(output, 503, "Service Unavailable", "text/plain; charset=utf-8", msg)
    }

    private fun writeResponse(
        output: OutputStream,
        code: Int,
        reason: String,
        contentType: String?,
        body: ByteArray?,
        disposition: String? = null,
        cacheControl: String? = null,
    ) {
        val sb = StringBuilder()
        sb.append("HTTP/1.1 ").append(code).append(' ').append(reason).append("\r\n")
        if (contentType != null) sb.append("Content-Type: ").append(contentType).append("\r\n")
        if (disposition != null) sb.append("Content-Disposition: ").append(disposition).append("\r\n")
        if (cacheControl != null) sb.append("Cache-Control: ").append(cacheControl).append("\r\n")
        sb.append("Content-Length: ").append(body?.size ?: 0).append("\r\n")
        sb.append("Connection: close\r\n\r\n")
        output.write(sb.toString().toByteArray(Charsets.ISO_8859_1))
        if (body != null) output.write(body)
        output.flush()
    }
}
