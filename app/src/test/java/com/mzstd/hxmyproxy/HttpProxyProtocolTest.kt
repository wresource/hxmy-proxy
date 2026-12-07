package com.mzstd.hxmyproxy

import com.mzstd.hxmyproxy.core.model.ConnectionLimits
import com.mzstd.hxmyproxy.core.log.FileLog
import com.mzstd.hxmyproxy.core.proxy.ConnectionRegistry
import com.mzstd.hxmyproxy.core.proxy.HttpProxyServer
import com.mzstd.hxmyproxy.core.proxy.OutboundConnector
import com.mzstd.hxmyproxy.core.proxy.ProxyException
import com.mzstd.hxmyproxy.core.proxy.ProxyError
import com.mzstd.hxmyproxy.core.proxy.ProxyServer
import com.mzstd.hxmyproxy.core.proxy.RelayEngine
import com.mzstd.hxmyproxy.core.rules.RuleEngine
import com.mzstd.hxmyproxy.core.rules.RuleMatcher
import com.mzstd.hxmyproxy.core.security.AllowAllAccessController
import com.mzstd.hxmyproxy.core.security.Authenticator
import com.mzstd.hxmyproxy.core.security.EgressGuard
import com.mzstd.hxmyproxy.core.security.NoAuthAuthenticator
import com.mzstd.hxmyproxy.core.security.SingleCredentialAuthenticator
import kotlinx.coroutines.CoroutineScope
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetAddress
import java.net.Socket
import java.util.Base64

/**
 * HTTP 代理的**错误路径与协议边界**：畸形请求行、CONNECT 目标非法、认证失败的各种形态、
 * 上游不可达、规则拦截，以及转发时的头改写。
 *
 * 这些路径共同的用户可感知失效形态是：浏览器一直转圈（代理挂住不回）或整条连接被莫名重置，
 * 而不是收到一个能解释原因的状态码。所以每个用例都断言「回了哪个码 + 连接怎么收场」。
 */
class HttpProxyProtocolTest {

    private val res = Resources()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val allowAll = object : EgressGuard { override fun isAllowed(addr: InetAddress) = true }

    @After fun tearDown() {
        res.close()
        scope.cancel()
    }

    // ---- CONNECT / 请求行边界 ----

    @Test(timeout = 15000) fun connectForwardsCoalescedPayloadExactlyOnceBeforeEofOnBothRelays() {
        val origin = res.keep(ProxyTestKit.startEcho())
        val payload = ByteArray(12_289) { (it % 251).toByte() }
        val headers = "CONNECT 127.0.0.1:${origin.localPort} HTTP/1.1\r\nHost: test\r\n\r\n".toByteArray()
        for (nio in listOf(false, true)) {
            connect(proxy(connector = testConnector(allowAll), useNio = nio)).use { socket ->
                socket.getOutputStream().write(headers + payload)
                socket.shutdownOutput()
                assertEquals(200, ProxyTestKit.readHead(socket.getInputStream()).status)
                assertArrayEquals(payload, socket.getInputStream().readBytes())
            }
        }
    }

    @Test(timeout=15000) fun clientAllDirectOverridesHostRulesForHttpAndConnectAndRestoresThem() {
        val engine=RuleEngine().apply { update(RuleEngine.Snapshot(userReject=RuleMatcher().apply { add("blocked.example") })) }
        val server=proxy(rules=engine,connector=testConnector(allowAll))
        val requests=listOf("CONNECT blocked.example:443 HTTP/1.1\r\nHost: blocked.example:443\r\n\r\n",
            "GET http://blocked.example/ HTTP/1.1\r\nHost: blocked.example\r\nConnection: close\r\n\r\n")
        for(request in requests)assertEquals(403,exchange(server,request).status)
        engine.updateDirectClients(setOf("127.0.0.1"))
        for(request in requests)assertEquals(503,exchange(server,request).status)
        engine.updateDirectClients(emptySet())
        for(request in requests)assertEquals(403,exchange(server,request).status)
    }

    @Test(timeout = 20000) fun appleDirectMissingWifiIs503AndRemovingRuleAllowsProxyRoute() = runBlocking {
        val net = mockk<android.net.Network>(relaxed = true)
        every { net.networkHandle } returns 535981641741L
        every { net.getAllByName(any()) } returns arrayOf(InetAddress.getByName("127.0.0.1"))
        every { net.socketFactory } returns javax.net.SocketFactory.getDefault()
        val provider = mockk<com.mzstd.hxmyproxy.core.network.UnderlyingNetworkProvider>()
        every { provider.current() } returns null
        coEvery { provider.awaitInitialNetwork(any()) } returns Unit
        every { provider.directEgressChoice() } returns com.mzstd.hxmyproxy.core.model.DirectEgressChoice.WIFI
        every { provider.availablePhysicalTransports() } returns listOf(com.mzstd.hxmyproxy.core.model.DirectEgressChoice.CELLULAR)
        every { provider.egressSelection() } returns com.mzstd.hxmyproxy.core.network.UnderlyingNetworkProvider.EgressSelection(
            com.mzstd.hxmyproxy.core.model.EgressNetworkChoice.VPN, net)
        val engine = RuleEngine().apply { update(RuleEngine.Snapshot(userDirect = RuleMatcher().apply { add("apple.com") })) }
        val connector = testConnector(allowAll, underlyingNetworkProvider = provider)
        val upstream = res.keep(ProxyTestKit.startEcho())
        val server = proxy(rules = engine, connector = connector)
        val target = "www.apple.com:${upstream.localPort}"
        assertEquals(com.mzstd.hxmyproxy.core.rules.RuleAction.DIRECT, engine.decide("www.apple.com"))
        val denied = exchange(server, "CONNECT $target HTTP/1.1\r\nHost: $target\r\n\r\n")
        assertEquals(503, denied.status)
        assertEquals(null, denied.value("Retry-After")) // no invented recovery deadline
        io.mockk.verify(exactly = 0) { provider.egressSelection() }
        engine.update(RuleEngine.Snapshot())
        assertEquals(com.mzstd.hxmyproxy.core.rules.RuleAction.PROXY, engine.decide("www.apple.com"))
        Socket("127.0.0.1", ProxyTestKit.awaitPort(server)).use { socket ->
            socket.soTimeout = 5000
            socket.getOutputStream().write("CONNECT $target HTTP/1.1\r\nHost: $target\r\n\r\n".toByteArray())
            socket.getOutputStream().flush()
            assertEquals(200, ProxyTestKit.readHead(socket.getInputStream()).status)
            socket.getOutputStream().write("apple-test".toByteArray()); socket.getOutputStream().flush()
            assertEquals("apple-test", String(socket.getInputStream().readNBytes(10)))
        }
        io.mockk.verify(atLeast = 1) { provider.egressSelection() }
        assertEquals(0x03, ProxyError.DirectEgressUnavailable.socksReply)
        assertEquals(0x02, ProxyError.AccessDenied.socksReply)
    }

    /** 请求行不足三段（如只有 "GET /"）：必须回 400，而不是数组越界崩掉整条连接。 */
    @Test(timeout = 20000) fun `请求行少于三段应回400`() {
        val head = exchange(proxy(), "GET /\r\n\r\n")
        assertEquals(400, head.status)
    }

    /** 首个请求就是空行（有些扫描器/半开连接会这样）：回 400 并收场，不能当成合法请求继续读。 */
    @Test(timeout = 20000) fun `首请求为空行应回400`() {
        val head = exchange(proxy(), "\r\n")
        assertEquals(400, head.status)
    }

    /** CONNECT 端口是必填的（RFC 7231 authority-form）；缺端口不能猜 443，应回 400。 */
    @Test(timeout = 20000) fun `CONNECT缺端口应回400`() {
        val head = exchange(proxy(), "CONNECT example.com HTTP/1.1\r\nHost: example.com\r\n\r\n")
        assertEquals(400, head.status)
    }

    /** 端口越界（>65535）同样是非法 authority，回 400；若不校验会在建连处抛异常、客户端只看到连接断。 */
    @Test(timeout = 20000) fun `CONNECT端口越界应回400`() {
        val head = exchange(proxy(), "CONNECT example.com:70000 HTTP/1.1\r\nHost: x\r\n\r\n")
        assertEquals(400, head.status)
    }

    /** 代理必须收到 absolute-form；客户端误把代理当源站（origin-form）时回 400 而非空转。 */
    @Test(timeout = 20000) fun `普通请求用origin-form应回400`() {
        val head = exchange(proxy(), "GET /index.html HTTP/1.1\r\nHost: example.com\r\n\r\n")
        assertEquals(400, head.status)
    }

    /** URI 语法非法（未闭合的 IPv6 方括号）会让 URI() 抛异常——必须被吃掉转成 400，不能冒泡。 */
    @Test(timeout = 20000) fun `绝对URI语法非法应回400`() {
        val head = exchange(proxy(), "GET http://[bad/ HTTP/1.1\r\nHost: x\r\n\r\n")
        assertEquals(400, head.status)
    }

    // ---- 认证 ----

    /** 认证开启时**普通 HTTP 转发**也要挡（此前只有 CONNECT 有回归测试）：407 且带 Proxy-Authenticate。 */
    @Test(timeout = 20000) fun `启用认证时普通HTTP请求应回407并带认证挑战`() {
        val head = exchange(
            proxy(auth = SingleCredentialAuthenticator("u", "p", enabled = true)),
            "GET http://example.com/ HTTP/1.1\r\nHost: example.com\r\n\r\n",
        )
        assertEquals("response=" + head.statusLine + " headers=" + head.headers, 407, head.status)
        assertTrue("407 必须带挑战头，否则客户端不会弹出/重发凭据", head.value("Proxy-Authenticate")!!.startsWith("Basic"))
    }

    /** 只支持 Basic：Bearer 之类的方案不得被当作已认证放行。 */
    @Test(timeout = 20000) fun `Proxy-Authorization非Basic方案应回407`() {
        val head = exchange(
            proxy(auth = SingleCredentialAuthenticator("u", "p", enabled = true)),
            "CONNECT example.com:443 HTTP/1.1\r\nProxy-Authorization: Bearer tok\r\n\r\n",
        )
        assertEquals("response=" + head.statusLine + " headers=" + head.headers, 407, head.status)
    }

    /** base64 损坏会让解码抛异常：必须转成 407，而不是把异常抛穿导致连接被重置。 */
    @Test(timeout = 20000) fun `Basic凭据base64损坏应回407`() {
        val head = exchange(
            proxy(auth = SingleCredentialAuthenticator("u", "p", enabled = true)),
            "CONNECT example.com:443 HTTP/1.1\r\nProxy-Authorization: Basic !!!not-base64!!!\r\n\r\n",
        )
        assertEquals("response=" + head.statusLine + " headers=" + head.headers, 407, head.status)
    }

    /** 解出来没有冒号 → 无法切分用户名/密码，必须拒（否则可能把整串当用户名、空密码放行）。 */
    @Test(timeout = 20000) fun `Basic凭据缺冒号应回407`() {
        val raw = Base64.getEncoder().encodeToString("useronly".toByteArray())
        val head = exchange(
            proxy(auth = SingleCredentialAuthenticator("u", "p", enabled = true)),
            "CONNECT example.com:443 HTTP/1.1\r\nProxy-Authorization: Basic $raw\r\n\r\n",
        )
        assertEquals("response=" + head.statusLine + " headers=" + head.headers, 407, head.status)
    }

    /** 密码错误 → 407（不是 403/200）：客户端据此重新提示输入密码。 */
    @Test(timeout = 20000) fun `Basic凭据错误应回407`() {
        val head = exchange(
            proxy(auth = SingleCredentialAuthenticator("u", "p", enabled = true)),
            "CONNECT example.com:443 HTTP/1.1\r\nProxy-Authorization: ${basic("u", "WRONG")}\r\n\r\n",
        )
        assertEquals("response=" + head.statusLine + " headers=" + head.headers, 407, head.status)
    }

    /** 凭据正确 → 隧道真的能通（守护 Basic 解码这一段：解错了会表现成「密码明明对却一直 407」）。 */
    @Test(timeout = 20000) fun `Basic凭据正确应放行CONNECT并可收发`() {
        val echo = res.keep(ProxyTestKit.startEcho())
        val server = proxy(auth = SingleCredentialAuthenticator("u", "p", enabled = true))
        val sock = connect(server)
        val head = ProxyTestKit.sendAndReadHead(
            sock,
            "CONNECT 127.0.0.1:${echo.localPort} HTTP/1.1\r\n" +
                "Proxy-Authorization: ${basic("u", "p")}\r\n\r\n",
        )
        assertEquals(200, head.status)
        ProxyTestKit.write(sock, "ping")
        assertEquals("ping", String(ProxyTestKit.readN(sock.getInputStream(), 4)))
    }

    // ---- 上游失败 ----

    /** 上游拒连（端口无人监听）：CONNECT 必须回 502，客户端才知道是上游的问题而非代理挂了。 */
    @Test(timeout = 20000) fun `上游拒绝连接时CONNECT应回502`() {
        val head = exchange(proxy(), "CONNECT 127.0.0.1:${ProxyTestKit.deadPort()} HTTP/1.1\r\nHost: x\r\n\r\n")
        assertEquals(502, head.status)
    }

    /** 同上，普通转发路径独立实现了一遍错误映射，也必须回 502（曾各写各的容易漏）。 */
    @Test(timeout = 20000) fun `上游拒绝连接时普通转发应回502`() {
        val head = exchange(
            proxy(),
            "GET http://127.0.0.1:${ProxyTestKit.deadPort()}/ HTTP/1.1\r\nHost: x\r\nConnection: close\r\n\r\n",
        )
        assertEquals(502, head.status)
    }

    /**
     * **失败响应必须带说明正文**，且要说清是谁、什么目标、什么原因。
     *
     * 此前所有错误响应都是 `Content-Length: 0`，客户端只拿到一个裸状态码。
     * 0807 现场 claude cli 报的就是 "no body"，再由它自己的错误处理猜成认证问题、
     * 提示重新登录——而真实原因是出口不通。链路上还可能有别的中间层，
     * 所以正文里点名 "hxmy proxy" 才能回答「这个 502 是谁返回的」。
     */
    @Test(timeout = 20000) fun `建连失败的502必须带说明正文`() {
        val port = ProxyTestKit.deadPort()
        val sock = connect(proxy())
        ProxyTestKit.write(sock, "CONNECT 127.0.0.1:$port HTTP/1.1\r\nHost: x\r\n\r\n")
        val text = sock.getInputStream().readBytes().toString(Charsets.UTF_8)
        assertTrue("应回 502：$text", text.startsWith("HTTP/1.1 502"))
        assertTrue("正文要点名是哪一跳返回的：$text", text.contains("hxmy proxy"))
        assertTrue("正文要带目标地址：$text", text.contains("127.0.0.1:$port"))
        assertTrue("正文要带失败原因：$text", text.contains("cause:"))
        sock.close()
    }

    /**
     * **一次失败只能落一行 `req.failed`**。
     *
     * 0814 实测 750 行 `req.failed` 只对应 **432 次**失败——318 个 id 落了两行，
     * 直接数行数会把失败量高估 74%。成因是「抛出点 `.also{}` 记一次 + catch 再记一次」，
     * 而 `OutboundConnector` 在 STRICT 分支还会自己再记一次（第三个所有者）。
     * 现在阶段名随 [ProxyException.stage] 走、由 server 层统一落盘。
     *
     * 这条测试锁的是**所有者唯一**这条纪律本身，不是某一处写法。
     */
    @Test(timeout = 20000) fun `一次建连失败只能落一行reqfailed`() {
        val dir = java.nio.file.Files.createTempDirectory("failed-once").toFile()
        FileLog.enabled = true
        FileLog.init(dir)
        try {
            val head = exchange(
                proxy(),
                "GET http://127.0.0.1:${ProxyTestKit.deadPort()}/ HTTP/1.1\r\nHost: x\r\nConnection: close\r\n\r\n",
            )
            assertEquals(502, head.status)
            val lines = FileLog.snapshot().lines().filter { it.contains("evt=req.failed") }
            assertEquals("同一次失败落了多行：\n${lines.joinToString("\n")}", 1, lines.size)
        } finally {
            FileLog.clear()
            dir.deleteRecursively()
        }
    }

    /**
     * **IP 字面量目标不得进入解析器**。
     *
     * 0814 实测 `host=2403:300:1366::2:4` 花了 **4924ms**「解析」一个已经是地址的字符串
     * （同一字面量十分钟后命中缓存只要 0-3ms，说明那 4.9 秒全是派发排队 + netd 往返）。
     * 用户侧表现为某些客户端首次连接卡 5 秒后报错。
     *
     * 断言 `req.dns` 落的是 `src=literal`：这既证明短路生效，也让日志能把
     * 「字面量」与「真解析」分开统计——否则它们会混在 sys-egress 的耗时分布里污染分位数。
     */
    @Test(timeout = 20000) fun `IP字面量目标不得走解析器`() {
        val dir = java.nio.file.Files.createTempDirectory("literal-dns").toFile()
        FileLog.enabled = true
        FileLog.init(dir)
        try {
            // 连一个必然拒绝的本地端口：只关心 DNS 阶段怎么记，不关心建连结果。
            exchange(proxy(), "CONNECT 127.0.0.1:${ProxyTestKit.deadPort()} HTTP/1.1\r\nHost: x\r\n\r\n")
            val dns = FileLog.snapshot().lines().firstOrNull { it.contains("evt=req.dns") }
                ?: throw AssertionError("字面量目标也应落一行 req.dns（用于与真解析区分）")
            assertTrue("字面量必须标 src=literal，否则会混进真解析的耗时分布：$dns",
                dns.contains("src=literal"))
        } finally {
            FileLog.clear()
            dir.deleteRecursively()
        }
    }

    /**
     * **HEAD 的错误响应不得带正文**（RFC 9110 §9.3.2）。
     *
     * 这条守的是上一条改动引入的风险：给错误响应加正文时，若不按方法区分，
     * HEAD 会拿到「有 Content-Length 且真的有正文」的响应，而 HEAD 的客户端
     * 只读头就去读下一个响应——多出来的字节会被当成下一个响应的开头，
     * 在 keep-alive 连接上表现为**此后所有响应整体错位**。
     */
    @Test(timeout = 20000) fun `HEAD的错误响应不得带正文`() {
        val head = exchange(
            proxy(),
            "HEAD http://127.0.0.1:${ProxyTestKit.deadPort()}/ HTTP/1.1\r\nHost: x\r\nConnection: close\r\n\r\n",
        )
        assertEquals(502, head.status)
        assertEquals("HEAD 响应的 Content-Length 必须是 0", 0, head.contentLength)
    }


    /**
     * **建连抛 IOException 时也必须回一个干净的状态码**，不能直接把连接关掉。
     *
     * 此前 CONNECT 的阻塞路径只接 `ProxyException`；`IOException`（反射取 fd 失败、
     * 底层 socket 异常等）会一路冒泡到 accept 循环，那里只记日志然后 closeQuietly ——
     * 客户端拿到的是**半截握手**，没有任何状态码。
     *
     * 0806 实证：上游中间层代理侧记为 `OSError('proxy closed during CONNECT')`，
     * 而我方日志里既无 504 也无任何失败记录（这条路径不写响应也不落盘）。
     * 对方只能把它归为传输层错误，无法计入「上游是否健康」的判定，
     * 信息量远低于一个明确的 502。
     *
     * 用一个必定抛 IOException 的 connector 复现：改动前客户端读到 EOF（status=-1），
     * 改动后应读到 502。
     */
    @Test(timeout = 20000) fun `建连抛IOException时CONNECT应回502而不是直接断开`() {
        val boom = mockk<OutboundConnector>()
        coEvery {
            boom.connect(any<String>(), any(), any(), any(), any())
        } throws java.io.IOException("SocketChannel fd 反射不可用")
        val head = exchange(
            proxy(connector = boom),
            "CONNECT example.invalid:443 HTTP/1.1\r\nHost: x\r\n\r\n",
        )
        assertEquals("必须回状态码而不是关连接（-1 表示读到 EOF）", 502, head.status)
    }

    // ---- 摘网:503 + Retry-After ----

    /**
     * **摘网回 503 且带 `Retry-After`,目标不可达回 502 且不带。**
     *
     * 这两条必须能互相区分,否则「我们自己主动拒的」和「那个站点真挂了」在一份日志里
     * 就是同一件事 —— 0817 排查换网断线时正是被这个混用绕了一圈。
     *
     * 别误解这条测试的目的:0818 实测过一轮,CONNECT 路径上 Chrome 统一成
     * ERR_TUNNEL_CONNECTION_FAILED、CFNetwork 统一成 310、OkHttp/Cronet/mihomo/sing-box
     * 一视同仁 —— **换状态码不会改变任何主流客户端的行为**。锁住它是为了我们自己的
     * 可诊断性,以及少数真的做了区分的上游。
     */
    @Test(timeout = 20000) fun `摘网应回503并带RetryAfter`() {
        val down = mockk<OutboundConnector>()
        coEvery {
            down.connect(any<String>(), any(), any(), any(), any())
        } throws ProxyException(ProxyError.EgressSidelined, "egress-down", retryAfterSeconds = 30)
        val head = exchange(
            proxy(connector = down),
            "CONNECT example.invalid:443 HTTP/1.1\r\nHost: x\r\n\r\n",
        )
        assertEquals(503, head.status)
        assertTrue("状态行要配对的 reason: ${head.statusLine}", head.statusLine.contains("Service Unavailable"))
        assertEquals("30", head.value("Retry-After"))
    }

    @Test(timeout = 20000) fun `真实连接器的两条STRICT路径保留503和RetryAfter`() = runBlocking {
        for (nio in listOf(false, true)) {
            val net = mockk<android.net.Network>()
            every { net.networkHandle } returns 801L
            val provider = mockk<com.mzstd.hxmyproxy.core.network.UnderlyingNetworkProvider>()
            every { provider.egressSelection() } returns com.mzstd.hxmyproxy.core.network.UnderlyingNetworkProvider.EgressSelection(
                com.mzstd.hxmyproxy.core.model.EgressNetworkChoice.VPN, net,
            )
            every { provider.sincePhysChangeSec() } returns 0
            every { provider.vpnAgeSec() } returns 0
            var now = 1_000_000L
            var probes = 0
            val health = com.mzstd.hxmyproxy.core.network.EgressHealth(probe = { probes++; false }, nowMs = { now })
            health.confirmOrSideline(net)
            now += 15_000
            val connector = testConnector(allowAll, underlyingNetworkProvider = provider, egressHealth = health)
            val server = proxy(connector = connector, useNio = nio)
            repeat(4) { i ->
                val head = exchange(server, "CONNECT target$i.invalid:443 HTTP/1.1\r\nHost: target$i.invalid\r\n\r\n")
                assertEquals(503, head.status)
                assertEquals("30", head.value("Retry-After"))
            }
            assertEquals("主动短路不能又触发一次探测", 1, probes)
        }
    }

    /**
     * **`Retry-After` 绝不能是 0。**
     *
     * 0818 实测:OkHttp 是唯一会读这个头的 HTTP 栈,判据恰恰是 `== 0`,
     * 反应是立即无退避重试 —— 在「整张网不通」的当口发 0,等于把自己的故障
     * 放大成一轮重试风暴。复检窗口末尾剩余时间趋近 0,正是最容易踩到的时刻。
     */
    @Test(timeout = 20000) fun `RetryAfter 即使上游给0也必须至少为1`() {
        val down = mockk<OutboundConnector>()
        coEvery {
            down.connect(any<String>(), any(), any(), any(), any())
        } throws ProxyException(ProxyError.EgressSidelined, "egress-down", retryAfterSeconds = 0)
        val head = exchange(
            proxy(connector = down),
            "CONNECT example.invalid:443 HTTP/1.1\r\nHost: x\r\n\r\n",
        )
        assertEquals(503, head.status)
        assertEquals("发 0 会让 OkHttp 立即无退避重试", "1", head.value("Retry-After"))
    }

    /** 目标不可达是另一回事:502,且**不得**凭空造一个 Retry-After —— 我们并不知道它什么时候好。 */
    @Test(timeout = 20000) fun `目标不可达回502且不带RetryAfter`() {
        val down = mockk<OutboundConnector>()
        coEvery {
            down.connect(any<String>(), any(), any(), any(), any())
        } throws ProxyException(ProxyError.RemoteUnreachable, "connect")
        val head = exchange(
            proxy(connector = down),
            "CONNECT example.invalid:443 HTTP/1.1\r\nHost: x\r\n\r\n",
        )
        assertEquals(502, head.status)
        assertFalse("不知道何时恢复就不该发 Retry-After", head.has("Retry-After"))
    }

    // ---- 规则拦截 ----

    /**
     * 拦截响应带上 `X-Proxy-Rule`，说明是被哪一类规则拦的。
     *
     * 上游中间层代理反馈：排查「某站打不开」时只有一个裸 403，无从判断来源，
     * 成本是「反复二分测试」。带上来源后可以一眼区分内置广告表 / 用户规则 / per-host 覆盖。
     * 只在拒绝响应上出现 —— CONNECT 一旦回 200 就进盲隧道，之后没有插入点。
     */
    @Test(timeout = 20000) fun `规则拦截的403应说明命中来源`() {
        val head = exchange(
            proxy(rules = rejecting("blocked.example")),
            "CONNECT blocked.example:443 HTTP/1.1\r\nHost: x\r\n\r\n",
        )
        assertEquals(403, head.status)
        val rule = head.value("X-Proxy-Rule")
        assertTrue("403 应带 X-Proxy-Rule，实际头：${head.headers}", rule != null)
        assertTrue("应说明来源类别，实际：$rule", rule!!.contains("user_block"))
        assertTrue("应带上被拦的 host，实际：$rule", rule.contains("blocked.example"))
    }

    /**
     * **响应拆分（header injection）的现状确认**：host 来自客户端请求，被拼进了响应头。
     *
     * 诚实说明这条测的是什么：`%0d%0a` 是 URL 编码，而 `parseHostPort` 不做 URL 解码，
     * 所以 host 里是字面的 `%0d%0a`；而**真正的 CR/LF 根本进不到这里** ——
     * HTTP 请求行以 CRLF 分隔，解析器切行时就挡住了。
     * 也就是说，**挡住注入的是协议层，不是 writeStatus 里的 CR/LF 过滤**
     * （实测：去掉那个过滤，本测试依然通过）。
     *
     * 保留这条测试是为了锁住「host 原样进响应头不会产生额外头」这个现状——
     * 将来若有人改动 target 解析（比如加 URL 解码），它会立刻变红。
     * writeStatus 里的过滤则作为纵深防御保留：零成本，且不依赖上游解析的假设。
     */
    @Test(timeout = 20000) fun `host中的编码换行不得产生额外响应头`() {
        val evil = "evil.example%0d%0aX-Injected:%20yes"
        val head = exchange(
            proxy(rules = rejecting("evil.example")),
            "CONNECT $evil:443 HTTP/1.1\r\nHost: x\r\n\r\n",
        )
        assertTrue("绝不能出现被注入的头，实际：${head.headers}", !head.has("X-Injected"))
    }


    /** 规则判 REJECT：回 403 且**不建上游连接**（广告拦截的整个价值就在于不发出这次请求）。 */
    @Test(timeout = 20000) fun `规则判REJECT时CONNECT应回403`() {
        val head = exchange(
            proxy(rules = rejecting("blocked.example")),
            "CONNECT blocked.example:443 HTTP/1.1\r\nHost: blocked.example\r\n\r\n",
        )
        assertEquals(403, head.status)
    }

    @Test(timeout = 20000) fun `规则判REJECT时普通HTTP应回403`() {
        val head = exchange(
            proxy(rules = rejecting("blocked.example")),
            "GET http://blocked.example/ad.js HTTP/1.1\r\nHost: blocked.example\r\nConnection: close\r\n\r\n",
        )
        assertEquals(403, head.status)
    }

    /**
     * IPv6 字面量的**明文 HTTP** 也必须能命中规则。
     *
     * 曾经不能：`URI.getHost()` 对 IPv6 返回带方括号的 `[2001:db8::1]`，而规则表两条路都不剥括号
     * （域名走后缀树、IP 走 `InetAddresses.isNumericAddress`），于是它谁也匹配不上、
     * **一律落到默认 PROXY** —— 用户对这类目标设的拦截/直连规则全部静默失效。
     * CONNECT 与 SOCKS5 走的是各自剥过括号的路径，只有这一条会踩。
     *
     * 判别力说明：JVM 里 android.jar 是 stub，`looksLikeIpOrCidr` 恒 false，
     * 规则与 host 双双走域名表；设备上则双双走 IP 表。两边路径不同但结论一致，
     * 而**是否剥括号**这个被测点在两边都成立。
     */
    @Test(timeout = 20000) fun `IPv6字面量的明文HTTP应能命中规则`() {
        val head = exchange(
            proxy(rules = rejecting("2001:db8::1")),
            "GET http://[2001:db8::1]/ad.js HTTP/1.1\r\nHost: [2001:db8::1]\r\nConnection: close\r\n\r\n",
        )
        assertEquals(403, head.status)
    }

    /** 未命中规则的域名不受影响（守护「拦截表不误伤」——只测拦到会漏掉过度拦截的回归）。 */
    @Test(timeout = 20000) fun `未命中拦截规则的目标应正常转发`() {
        val origin = res.keep(RecordingOrigin())
        val server = proxy(rules = rejecting("blocked.example"))
        val head = exchange(
            server,
            "GET http://127.0.0.1:${origin.port}/ok HTTP/1.1\r\nHost: 127.0.0.1:${origin.port}\r\nConnection: close\r\n\r\n",
        )
        assertEquals(200, head.status)
        assertNotNull("上游应真的收到了请求", origin.nextRequest())
    }

    // ---- 转发时的头改写 ----

    /**
     * 转给上游的必须是 origin-form（带 query）、保留 Host、剥掉 Proxy-* 与逐跳头、强制 Connection: close。
     * 写错的表现：源站看到 absolute-form 而返回 400，或代理凭据被泄漏给上游站点。
     */
    @Test(timeout = 20000) fun `转发到上游应改写为origin-form并剥离代理专用头`() {
        val origin = res.keep(RecordingOrigin())
        val head = exchange(
            proxy(),
            "GET http://127.0.0.1:${origin.port}/a/b?x=1&y=2 HTTP/1.1\r\n" +
                "Host: 127.0.0.1:${origin.port}\r\n" +
                "Proxy-Connection: keep-alive\r\n" +
                "Proxy-Authorization: ${basic("u", "p")}\r\n" +
                "X-Keep: 1\r\n" +
                "Connection: close\r\n\r\n",
        )
        assertEquals(200, head.status)
        val req = origin.nextRequest() ?: throw AssertionError("上游没收到请求")
        assertEquals("GET /a/b?x=1&y=2 HTTP/1.1", req.line)
        assertEquals("127.0.0.1:${origin.port}", req.value("Host"))
        assertFalse("Proxy-Authorization 泄漏给源站 = 把代理密码送出去了", req.has("Proxy-Authorization"))
        assertFalse("Proxy-Connection 属逐跳头，不应转发", req.has("Proxy-Connection"))
        assertTrue("非逐跳头必须原样透传", req.has("X-Keep"))
        assertEquals("对上游强制 close 以获得干净的响应定界", "close", req.value("Connection"))
    }

    /** 客户端没给 Host（HTTP/1.0 风格）时，代理要据目标补齐，否则源站按虚拟主机会返回错站点/400。 */
    @Test(timeout = 20000) fun `客户端缺Host头时应据目标补齐`() {
        val origin = res.keep(RecordingOrigin())
        val head = exchange(
            proxy(),
            "GET http://127.0.0.1:${origin.port}/ HTTP/1.1\r\nConnection: close\r\n\r\n",
        )
        assertEquals(200, head.status)
        val req = origin.nextRequest() ?: throw AssertionError("上游没收到请求")
        assertEquals("127.0.0.1:${origin.port}", req.value("Host"))
    }

    /**
     * 上游响应里的逐跳头必须被剥掉、由代理写自己的 Connection——否则上游的
     * `Connection: keep-alive` 会和代理的决定打架，客户端可能永远等一个不会再来的响应。
     */
    @Test(timeout = 20000) fun `上游响应的逐跳头应被剥离且Connection由代理决定`() {
        val origin = res.keep(
            RecordingOrigin(
                extraHeaders = listOf(
                    "Connection" to "keep-alive",
                    "Keep-Alive" to "timeout=5",
                    "X-Origin" to "yes",
                ),
            ),
        )
        val head = exchange(
            proxy(),
            "GET http://127.0.0.1:${origin.port}/ HTTP/1.1\r\nHost: h\r\nConnection: close\r\n\r\n",
        )
        assertEquals(200, head.status)
        assertEquals("Connection 只能有一份（代理自己的那份）", 1, head.count("Connection"))
        assertEquals("close", head.value("Connection"))
        assertFalse("Keep-Alive 属逐跳头，不应透给客户端", head.has("Keep-Alive"))
        assertEquals("非逐跳头必须原样回给客户端", "yes", head.value("X-Origin"))
    }

    @Test(timeout = 20000) fun oversizedUpstreamMetadataReturns502BeforeAnyOriginResponse() {
        val origin=res.keep(RecordingOrigin(extraHeaders=listOf("X-Large" to "x".repeat(70*1024))))
        val head=exchange(proxy(),"GET http://127.0.0.1:${origin.port}/ HTTP/1.1\r\nHost: test\r\nConnection: close\r\n\r\n")
        assertEquals(502,head.status)
    }

    /** keep-alive 复用连接上的第二个请求同样要走完整校验：畸形请求行照样回 400 而不是被静默丢弃。 */
    @Test(timeout = 20000) fun `keep-alive连接上的第二个请求畸形应回400`() {
        val origin = res.keep(RecordingOrigin())
        val sock = connect(proxy())
        val first = ProxyTestKit.sendAndReadHead(
            sock,
            "GET http://127.0.0.1:${origin.port}/1 HTTP/1.1\r\nHost: 127.0.0.1:${origin.port}\r\n\r\n",
        )
        assertEquals(200, first.status)
        ProxyTestKit.readBody(sock.getInputStream(), first)   // 排空响应体，才轮到下一个请求
        assertEquals("keep-alive", first.value("Connection"))

        val second = ProxyTestKit.sendAndReadHead(sock, "BAD\r\n\r\n")
        assertEquals(400, second.status)
    }

    // ---- 辅助 ----

    private fun proxy(
        auth: Authenticator = NoAuthAuthenticator,
        rules: RuleEngine? = null,
        connector: OutboundConnector = testConnector(allowAll),
        useNio: Boolean = false,
    ): ProxyServer {
        val reactor = if (useNio) com.mzstd.hxmyproxy.core.proxy.NioRelayReactor(workerCount = 1).also {
            it.start()
            res.onClose { it.stop() }
        } else null
        val server = HttpProxyServer(
            Dispatchers.IO, AllowAllAccessController, ConnectionRegistry(),
            connector, RelayEngine(), { auth }, { ConnectionLimits() },
            Dispatchers.IO, ruleEngine = rules,
            nioReactor = reactor, useNioRelay = useNio,
        )
        server.start(scope, 0, ProxyTestKit.loopback)
        res.onClose { server.stop() }
        return server
    }

    private fun rejecting(host: String): RuleEngine = RuleEngine().apply {
        update(RuleEngine.Snapshot(userReject = RuleMatcher().apply { add(host) }))
    }

    private fun connect(server: ProxyServer): Socket =
        res.keep(ProxyTestKit.client(ProxyTestKit.awaitPort(server)))

    private fun exchange(server: ProxyServer, request: String): HttpHead =
        ProxyTestKit.sendAndReadHead(connect(server), request)

    private fun basic(user: String, pass: String): String =
        "Basic " + Base64.getEncoder().encodeToString("$user:$pass".toByteArray())
}
