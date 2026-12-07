package com.mzstd.hxmyproxy.data.repository

import android.content.Context
import com.mzstd.hxmyproxy.core.log.Ev
import com.mzstd.hxmyproxy.core.network.LinkProbe
import com.mzstd.hxmyproxy.core.log.FileLog
import com.mzstd.hxmyproxy.core.log.LogCat
import com.mzstd.hxmyproxy.core.model.ProxyEntry
import com.mzstd.hxmyproxy.core.model.ProxyProtocol
import com.mzstd.hxmyproxy.core.model.ProxySettings
import com.mzstd.hxmyproxy.core.model.ShareInterface
import com.mzstd.hxmyproxy.core.model.ShareState
import com.mzstd.hxmyproxy.core.rules.RuleApplySession
import com.mzstd.hxmyproxy.core.rules.RuleApplicationState
import com.mzstd.hxmyproxy.core.rules.RuleApplyPhase
import com.mzstd.hxmyproxy.core.rules.RuleBuildResult
import com.mzstd.hxmyproxy.core.rules.RuleCounts
import com.mzstd.hxmyproxy.core.model.visibleUnderIpv6Pref
import com.mzstd.hxmyproxy.core.network.ConnectivityObserver
import com.mzstd.hxmyproxy.core.network.InterfaceScanner
import com.mzstd.hxmyproxy.core.network.Subnets
import com.mzstd.hxmyproxy.core.network.LocalNetworkPermissionManager
import com.mzstd.hxmyproxy.core.proxy.ConnectionRegistry
import com.mzstd.hxmyproxy.core.proxy.FdBudget
import com.mzstd.hxmyproxy.core.proxy.HttpProxyServer
import com.mzstd.hxmyproxy.core.proxy.NioRelayReactor
import com.mzstd.hxmyproxy.core.proxy.ConnectUdpSession
import com.mzstd.hxmyproxy.core.proxy.OutboundConnector
import com.mzstd.hxmyproxy.core.proxy.PacGenerator
import com.mzstd.hxmyproxy.core.proxy.PacServer
import com.mzstd.hxmyproxy.core.proxy.ProxyServer
import com.mzstd.hxmyproxy.core.proxy.RelayEngine
import com.mzstd.hxmyproxy.core.proxy.Socks5ProxyServer
import com.mzstd.hxmyproxy.core.proxy.TrafficAccounting
import com.mzstd.hxmyproxy.core.security.DefaultEgressGuard
import com.mzstd.hxmyproxy.core.security.SingleCredentialAuthenticator
import com.mzstd.hxmyproxy.core.security.SubnetAccessController
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withContext
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import com.mzstd.hxmyproxy.service.RecentClients
import dagger.hilt.android.qualifiers.ApplicationContext
import java.net.InetAddress
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.ThreadFactory
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import javax.inject.Inject
import javax.inject.Singleton

private const val TAG = "hxmyproxy"

/** accept 握手线程池固定大小：握手是短工，建连(suspend)与 relay 期间 handle 均挂起不占线程，无需随连接数放大。 */
private const val ACCEPT_THREADS = 64

/** 启用 NIO 非阻塞 relay（少量 selector 线程替代每隧道 2 阻塞线程）。过渡 flag，后续可提为设置项；
 *  false 回退旧阻塞 RelayEngine；connectChannel 反射 fd 不可用时也会单连接自动回退阻塞。 */
private const val USE_NIO_RELAY = true
/** NIO relay selector 线程数上限：超过对吞吐无益（瓶颈在出口带宽/RTT，非 selector）。实际按 CPU 核数取，封顶于此。 */
private const val NIO_RELAY_WORKERS_MAX = 4

/**
 * 代理引擎（单例）：持有 accept/relay 有界线程池、三台 server、连接计数、mDNS 与连通性，
 * 由前台服务以其 Scope 启停；对外暴露 [state]（[ShareState]）。
 */
@Singleton
class ProxyServerRepository @Inject constructor(
    @ApplicationContext private val appContext: Context,
    private val settingsRepository: SettingsRepository,
    private val connectivityObserver: ConnectivityObserver,
    private val interfaceScanner: InterfaceScanner,
    private val localNetworkPermissionManager: LocalNetworkPermissionManager,
    private val permissionProbe: com.mzstd.hxmyproxy.core.network.PermissionProbe,
    private val egressGuard: DefaultEgressGuard,
    private val authenticator: SingleCredentialAuthenticator,
    private val accessController: SubnetAccessController,
    private val signalProvider: com.mzstd.hxmyproxy.core.network.SignalProvider,
    private val endpointHistoryRepository: EndpointHistoryRepository,
    private val credentialStore: CredentialStore,
    private val ruleEngine: com.mzstd.hxmyproxy.core.rules.RuleEngine,
    private val ruleRepository: RuleRepository,
    private val underlyingNetworkProvider: com.mzstd.hxmyproxy.core.network.UnderlyingNetworkProvider,
    private val egressClassifier: com.mzstd.hxmyproxy.core.network.EgressClassifier,
    private val trafficHistory: com.mzstd.hxmyproxy.core.stats.TrafficHistoryStore,
) {
    // 活跃连接数变化时即时推送到 UI（不必等 1s ticker）。
    private val registry = ConnectionRegistry(onChange = { active ->
        _state.update { it.copy(activeConnections = active) }
    })
    private val totalUp = AtomicLong(0)
    private val totalDown = AtomicLong(0)
    // 共享流量计量：RelayEngine（CONNECT/SOCKS）与 HttpProxyServer（普通 HTTP keep-alive 转发）共用。
    private val trafficSink: (Long, Long) -> Unit = { up, down ->
        if (up > 0) totalUp.addAndGet(up)
        if (down > 0) totalDown.addAndGet(down)
    }
    private val relay = RelayEngine(trafficSink)
    /** FD 预算：按系统 rlimit 反推安全的最大连接数（纯计算 + 一次文件读，见 [FdBudget]）。 */
    private val fdBudget = FdBudget()
    private val connector = OutboundConnector(
        egressGuard,
        underlyingNetworkProvider = underlyingNetworkProvider,
        egressClassifier = egressClassifier::classify,
    )
    // 按 IP/域名的流量记账（喂监控页会话/域名列表）；add 内部同时把增量喂全局 totalUp/Down，
    // 以及跨会话的历史统计（按出口分类、落盘，不随会话边界清零）。
    private val accounting = TrafficAccounting(
        globalSink = trafficSink,
        historySink = trafficHistory::record,
    )
    /** 规则重建请求（CONFLATED：只保留最新设置）。串行 worker 消费，杜绝快速开关导致多个 rebuild 乱序覆盖、状态残留。 */
    private val lifecycleLock = Any()

    @Volatile private var currentSettings = ProxySettings()
    @Volatile private var running = false
    @Volatile private var servers: List<ProxyServer> = emptyList()
    @Volatile private var engineScope: CoroutineScope? = null
    // 本次会话的子 scope：所有会话内协程（监听/收集器/ticker）都挂这里，stop() 一次性取消，避免停后残留重启。
    @Volatile private var sessionScope: CoroutineScope? = null
    @Volatile private var ruleSession: RuleApplySession? = null
    @Volatile private var serverObservers: Job? = null
    // accept 握手 / relay 搬字节各自的有界线程池：硬限阻塞线程数，杜绝用户把连接数/并行度「拉满」时
    // limitedParallelism 弹性视图导致的线程爆炸 → native OOM。会话级，停止或手动全量重置时关闭。
    @Volatile private var acceptExecutor: ExecutorService? = null
    @Volatile private var relayExecutor: ExecutorService? = null
    /** NIO 非阻塞 relay 反应堆（会话级：startServers 创建+start、stopServers stop）。 */
    @Volatile private var nioReactor: NioRelayReactor? = null
    @Volatile private var udpSession: ConnectUdpSession? = null
    @Volatile private var dnsMessages: com.mzstd.hxmyproxy.core.proxy.DnsMessageQuery? = null
    @Volatile private var echoMessages: com.mzstd.hxmyproxy.core.proxy.EchoMessageQuery? = null
    @Volatile private var udpIngress: com.mzstd.hxmyproxy.core.proxy.SocksUdpIngressFactory? = null
    private var listenerPorts: Map<ProxyProtocol, Int> = emptyMap()
    private var acceptDispatcher: CoroutineDispatcher? = null
    private var relayDispatcher: CoroutineDispatcher? = null
    @Volatile private var lastRecordedEntryKey: String = ""
    // 上次实际生效的准入网段(hostAddress 集)。①换网瞬间 scan 空时保留旧准入不清空;②evict 只在准入真变化时跑。
    @Volatile private var lastAdmitKey: Set<String> = emptySet()
    /** 上次 refresh 的接口扫描快照（只在变化时落盘，避免刷屏淹没关键事件）。 */
    @Volatile private var lastScanKey: String = ""
    /** 上次接口扫描是否为空。为空时 [lastAdmitKey] 是被保留的旧值（见 refresh 的保护分支），
     *  此时它不代表当前真实存在的本机地址——自探据此把 LAN 腿记为「无法判定」而非失败。 */
    @Volatile private var lastScanEmpty = false
    /** 「扫不到接口」的落盘边沿态（只在进出时各记一条，持续期间零噪音）。 */
    @Volatile private var scanEmptyLogged = false
    /** 最近见过的客户端地址（在线时更新,**跨会话持久化**到 [RecentClients]）：手动刷新与路径保活的
     *  探测目标——最需要被探的客户端恰恰是「这个会话还没连上来的那台」（7-27 教训）。 */
    @Volatile private var lastSeenClients: List<InetAddress> = emptyList()
    /** 入口接口的子网定向广播地址（refresh 更新）：存在通告的目标。 */
    @Volatile private var broadcastTargets: List<InetAddress> = emptyList()
    /** 入口接口的 (子网, 前缀) 快照（refresh 更新）：recent 客户端只有落在当前某入口子网内
     *  才参与探测与失联判定——换网后旧网段 IP 既不该探（单播会经默认路由外泄）也不该告警。 */
    @Volatile private var entrySubnets: List<Pair<ByteArray, Int>> = emptyList()
    /** 失联解除的出向迟滞：连续这么多轮无失联嫌疑才解除（与进入的 3 连败对称,压抖动振荡）。 */
    @Volatile private var clearStreak = 0
    /** 自愈突发单飞标志（突发最坏时长可超过冷却,必须防重叠）。 */
    @Volatile private var healing = false
    /** 本次告警期内已执行的自愈轮数（上限 HEAL_MAX_ROUNDS——治不好的(如客户端关机)不再空转）。 */
    @Volatile private var healRounds = 0
    /** 真实客户端（非自探）最近一次有流量的时刻；失联判据之一。 */
    @Volatile private var lastRealInboundAt = 0L
    /** 离线 recent 客户端的连续探测失败计数（路径保活探测,与 LinkProbe 在线统计分开）。 */
    private val offlineFail = HashMap<String, Int>()
    /** 上次自愈突发时刻（冷却用）。 */
    @Volatile private var lastHealAt = 0L
    /** 本会话是否已落过 beacon 首发日志。 */
    @Volatile private var beaconLogged = false
    /** 最近一次配对自探结果 "loop/lan"（ok/fail/-）；心跳带上，UI 不展示。 */
    @Volatile private var lastSelfProbe: String = "-"
    /** 上次落盘过的自探状态（只记变化：正常运行期零噪音）。 */
    @Volatile private var lastSelfProbeLogged: String? = null
    /** 心跳序号（会话内），每 HEARTBEAT_KEY_EVERY 条镜像一条进 key.log。 */
    private var heartbeatN = 0L
    /** 本次共享会话的开始时刻；心跳带上它，日志里能一眼看出计量是从哪一刻起算的。 */
    @Volatile private var sessionStartedAt = 0L

    private val _state = MutableStateFlow(ShareState())
    val state: StateFlow<ShareState> = _state.asStateFlow()

    /** 手动刷新服务的进行/结果状态（见 [manualReset]）。 */
    private val _resetState = MutableStateFlow(ManualResetPhase.IDLE)
    val resetState: StateFlow<ManualResetPhase> = _resetState.asStateFlow()

    fun isRunning(): Boolean = running

    /** 以服务 Scope 启动（幂等）。读取设置快照 → 建调度器/服务器 → 扫接口 → 起监听 → 订阅网络/设置变化。 */
    suspend fun start(scope: CoroutineScope) {
        val session = synchronized(lifecycleLock) {
            if (running || sessionScope != null) return
            CoroutineScope(scope.coroutineContext + SupervisorJob(scope.coroutineContext[Job])).also {
                sessionScope = it
                engineScope = it
                _state.update { st -> st.copy(starting = true, startupFailed = false,
                    ruleApplication = RuleApplicationState(phase = RuleApplyPhase.APPLYING,
                        appliedVersion = ruleEngine.version.value, counts = RuleCounts.of(ruleEngine.snapshot))) }
            }
        }
        try {
            withContext(session.coroutineContext) { startSession(session) }
        } catch (e: CancellationException) {
            synchronized(lifecycleLock) { if (sessionScope === session) stop() }
            throw e
        } catch (e: Exception) {
            Ev.e(LogCat.SVC, "start.failed", e)
            synchronized(lifecycleLock) {
                if (sessionScope === session) {
                    stop(preserveStartupFailure = true)
                    _state.update { it.copy(startupFailed = true) }
                }
            }
        }
    }

    private suspend fun startSession(session: CoroutineScope) {
        val rememberedClients = RecentClients.load(appContext).keys
            .mapNotNull { runCatching { InetAddress.getByName(it) }.getOrNull() }
        val s = settingsRepository.settings.first()
        val credentials = credentialStore.credentials.first()
        synchronized(lifecycleLock) {
            if (sessionScope !== session || !session.isActive) throw CancellationException("Stopped during preparation")
            resetSessionCounters()
            lastSeenClients = rememberedClients
            currentSettings = s
            applyTunables(s)
            authenticator.updateCredentials(credentials.username,credentials.password)
            connectivityObserver.start()
            underlyingNetworkProvider.start()
        }
        // Initial failure must never open listeners, even if a previous session left a good snapshot.
        val ready = withContext(Dispatchers.IO) {
            ruleRepository.rebuildResult(s, { sessionScope === session && session.isActive }) { commit ->
                synchronized(lifecycleLock) {
                    if (sessionScope !== session || !session.isActive) false else { commit(); true }
                }
            }
        }
        when (ready) {
            RuleBuildResult.Superseded -> throw CancellationException("Rule preparation superseded")
            is RuleBuildResult.Failed -> {
                synchronized(lifecycleLock) {
                    if (sessionScope === session && session.isActive) publishRuleApplication(RuleApplicationState(
                        phase = RuleApplyPhase.FAILED, appliedVersion = ready.previousVersion,
                        counts = ready.previousCounts, failure = ready.reason, failureDetail = ready.detail,
                        stoppedForFailure = true))
                }
                error("Initial rule snapshot could not be loaded: ${ready.reason}")
            }
            is RuleBuildResult.Ready -> Unit
        }
        underlyingNetworkProvider.awaitInitialNetwork(false)
        currentCoroutineContext().ensureActive()
        synchronized(lifecycleLock) {
            if (sessionScope !== session || !session.isActive) throw CancellationException("Stopped before listening")
            ruleSession = RuleApplySession(session, lifecycleLock,
                { sessionScope === session && session.isActive }, s, ready,
                build = ruleRepository::rebuildResult,
                onState = ::publishRuleApplication,
                onUnsafeFailure = {
                    // No old rules to protect traffic: save intent, close all listeners/relays,
                    // and require an explicit start/retry. Cancelling this session cancels retries.
                    com.mzstd.hxmyproxy.service.ServiceState.setWasSharing(appContext, false)
                    stop(preserveStartupFailure = true)
                })
            running = true
            trafficHistory.noteSessionStart()
            _state.update { it.copy(starting = false) }
            startServers(session, s)
            refresh()
        }
        session.launch {
            connectivityObserver.networkChanges.collect {
                // 换网后旧网络下解析的 IP 可能不可达：清自建 DNS 缓存，让新请求立刻走新网络解析。
                synchronized(lifecycleLock) {
                    if (sessionScope !== session || !running) return@collect
                    udpSession?.invalidate("network-changed")
                    connector.clearDnsCache()
                    refresh()
                }
            }
        }
        session.launch {
            connectivityObserver.vpnState.collect { vpn ->
                _state.update { it.copy(vpn = vpn, diagnostics = it.diagnostics.copy(vpnDetected = vpn.detected)) }
            }
        }
        session.launch(Dispatchers.IO) {
            settingsRepository.settings.collect { ns ->
                synchronized(lifecycleLock) {
                    if (sessionScope !== session || !session.isActive) return@collect
                    currentSettings = ns
                    applyTunables(ns)
                    if (running) reconcileListeners(session, ns)
                    refresh()
                }
                // Equality may read disk collections; never compare rule inputs under the lifecycle lock.
                val rules = ruleSession
                if (sessionScope === session && session.isActive) rules?.submit(ns)
            }
        }
        // 凭据变更即时推入认证器（与 server 生命周期解耦，无需重启）。
        session.launch {
            credentialStore.credentials.collect { c ->
                synchronized(lifecycleLock) {
                    if (sessionScope !== session || !session.isActive) return@collect
                    val changed = authenticator.enabled && (authenticator.username != c.username || authenticator.password != c.password)
                    val datagrams = udpSession
                    if (changed && datagrams != null) datagrams.changePolicy("credentials-changed") {
                        authenticator.updateCredentials(c.username,c.password)
                    } else authenticator.updateCredentials(c.username,c.password)
                }
            }
        }
        // 实时速率 + 活跃连接（约 1s 窗口）
        session.launch {
            var lastUp = 0L
            var lastDown = 0L
            var tick = 0L
            while (isActive) {
                delay(1000)
                tick++
                val up = totalUp.get()
                val down = totalDown.get()
                val upRate = (up - lastUp).coerceAtLeast(0)
                val downRate = (down - lastDown).coerceAtLeast(0)
                lastUp = up
                lastDown = down
                val sig = signalProvider.current()
                // 历史流量：把热路径累加器的增量收进当前小时/天桶（内部 30s 才真正落一次盘）。
                trafficHistory.tick()
                accounting.ageOut(ACCOUNTING_AGE_OUT_MS)
                val snap = accounting.snapshot()
                // 段①（客户端→本机）链路时延：每 LINK_PROBE_TICKS 秒探一次在线客户端。
                // 独立协程跑，绝不阻塞这个 1s 速率 ticker；没有客户端就不探（省电、不对着空气发包）。
                val online = snap.clients.map { it.clientIp }
                if (online.isNotEmpty()) {
                    // 在线的排前、历史保留（跨会话探测目标）；30s 一次落盘。
                    lastSeenClients = (online + lastSeenClients).distinct().take(RECENT_MAX)
                    snap.clients.maxOfOrNull { it.lastSeenAtEpochMs }?.let {
                        if (it > lastRealInboundAt) lastRealInboundAt = it
                    }
                    if (tick % RECENT_PERSIST_TICKS == 0L) {
                        RecentClients.record(appContext, online.mapNotNull { it.hostAddress })
                    }
                }
                if (tick % LINK_PROBE_TICKS == 0L && online.isNotEmpty()) {
                    session.launch(Dispatchers.IO) { runCatching { LinkProbe.sample(online) } }
                }
                // 存在通告（15s）：向各入口子网发定向广播——手机主动发出的帧持续刷新路由器
                // 转发层对「手机在哪个口」的认知,把换频段/重关联后转发表不收敛的坏窗口压到秒级
                //（7-27 故障机制:发往手机的帧被送往旧口黑洞,而手机出向帧会让沿路的表重新学习）。
                if (tick % BEACON_TICKS == 0L) {
                    session.launch(Dispatchers.IO) { runCatching { sendPresenceBeacon() } }
                }
                // 路径保活探测（30s）：疑似目标 = 「曾连过但当前离线」+「在线但流量已静默超阈」
                //（后者是黑洞主场景:有活跃隧道时被黑洞,accounting 里仍算"在线",若只看离线集,
                //  要等 idle 超时+ageOut 共 6 分钟以上才开始探——review 抓的检测盲区）。
                // 只探当前入口子网内的目标(换网后的旧网段 IP 不探不判,单播也不会经默认路由外泄),
                // 且排除本机自身地址(自用代理场景本机 IP 也在 recent 里,探自己永远通,零信息)。
                if (tick % KEEPPATH_TICKS == 0L) {
                    val nowMs = System.currentTimeMillis()
                    val selfIps = lastAdmitKey
                    val staleOnline = snap.clients
                        .filter { nowMs - it.lastSeenAtEpochMs > OUTAGE_INBOUND_SILENCE_MS }
                        .map { it.clientIp }
                    val suspects = (lastSeenClients.filter { it !in online } + staleOnline)
                        .distinct()
                        .filter { inEntrySubnet(it) && it.hostAddress !in selfIps }
                    if (suspects.isNotEmpty()) {
                        session.launch(Dispatchers.IO) { runCatching { keepPathProbe(suspects) } }
                    } else if (_state.value.unreachableClients.isNotEmpty()) {
                        clearOutage("no-suspects")
                    }
                }
                // 恢复检测（秒级）：真实入站一出现立即解除失联态（探测通道要等下轮,这里更快）。
                if (_state.value.unreachableClients.isNotEmpty() &&
                    System.currentTimeMillis() - lastRealInboundAt < 5_000
                ) {
                    clearOutage("inbound")
                }
                // 配对自探（30s）：127.0.0.1 与本机 LAN IP 各连一次本机监听端口，状态变化才落盘。
                if (tick % SELF_PROBE_TICKS == 0L) {
                    session.launch(Dispatchers.IO) { runCatching { selfProbe() } }
                }
                // PERF 心跳（60s）：静默期也有一句话现状。放在 ticker 协程里直接调（本就在 IO 上）。
                if (underlyingNetworkProvider.current() != null) {
                    com.mzstd.hxmyproxy.core.proxy.DirectEgressFailures.clearNoEgress()
                }
                if (tick % HEARTBEAT_TICKS == 0L) heartbeat(snap.clients.size, sig)
                _state.update {
                    it.copy(
                        activeConnections = registry.activeGlobal,
                        uploadRateBps = upRate,
                        downloadRateBps = downRate,
                        totalBytes = up + down,
                        signalLevel = sig.level,
                        signalDbm = sig.dbm,
                        linkStats = LinkProbe.stats() ?: com.mzstd.hxmyproxy.core.model.LinkStats(),
                        clients = snap.clients,
                        topDomains = snap.topDomains,
                        blockedTotal = snap.blockedTotal,
                        topBlockedDomains = snap.topBlocked,
                        directEgressUnavailable = com.mzstd.hxmyproxy.core.proxy.DirectEgressFailures.noEgressState() != null,
                        // 直连持续不通的域名（fail-closed 的失败对用户静默，必须让它在 UI 上现形）
                        directFailures = com.mzstd.hxmyproxy.core.proxy.DirectEgressFailures.snapshot()
                            .map {
                                com.mzstd.hxmyproxy.core.model.DirectFailure(it.host, it.fails, it.lastError)
                            },
                    )
                }
            }
        }
        // lockdown 探活：绑底层网络连不通但 VPN 能连 → 疑似系统「阻止无 VPN 连接」拦了出口分流。
        session.launch(Dispatchers.IO) {
            delay(3000)
            if (running && underlyingNetworkProvider.current() != null) {
                val realOk = probeEgress(bypass = true)
                _state.update { it.copy(lockdownSuspected = !realOk && probeEgress(bypass = false)) }
            }
        }
        // 热点(AP)/USB 网络共享这类**共享出去的接口**,出现时不走网络回调:它们的 Network 没有
        // NET_CAPABILITY_INTERNET（真机实测 ncm0 是 `Transports: USB` + `LOCAL_NETWORK`，不是上网网络），
        // ConnectivityManager 不会把它当默认网络变化上报 → 只能周期重扫捕捉。
        //
        // 【1.22.1 修复】原条件是「仅走蜂窝上网时才扫」，其假设是「有 WiFi 入口时接口变化都由回调驱动」——
        // 这对共享类接口**不成立**（同一段注释上一行就写着它们不走回调）。而 USB/热点可以在**任何**上行
        // 模式下开启:WiFi 上网 + 插 USB 时该分支永不执行，接口永远进不了列表，用户以为勾了 USB 却没生效，
        // 表现为「USB 那台设备不走 VPN」（真机实测:手动刷新后 ncm0 立刻出现）。
        //
        // 改为始终扫，但把成本压到最低:每轮只做一次接口枚举拼 key，**只有 key 变化才走完整 refresh**。
        // 当初「每分钟 20 次空转」的开销不在扫描本身，而在 refresh 里的权限/信号 binder 查询与 state 重建——
        // 把重活挪到「确实变了」之后，既恢复了发现能力，又不回退当时的性能修复。
        session.launch {
            var lastIfaceKey = ""
            while (isActive) {
                delay(HOTSPOT_RESCAN_MS)
                val key = runCatching {
                    interfaceScanner.scan(currentSettings.selectedInterfaceIds)
                        .joinToString(",") { "${it.name}:${it.address.hostAddress}" }
                }.getOrNull() ?: continue
                if (key != lastIfaceKey) {
                    lastIfaceKey = key
                    refresh()
                }
            }
        }
        _state.update { it.copy(running = true) }
    }

    /**
     * 一次「共享」= 一个计量周期 —— 这是该口径在代码里**唯一**的语义边界（用户拍板 2026-07-29）。
     *
     * 开始与停止两端都调用它：停止时清零让 UI 立刻回到 0，开始时清零保证新会话从头计。
     * 收敛成一个函数而非在 start/stop 里各散落几行 `set(0)`，是因为散着写漏一处就会表现为
     * 「重开共享后流量把上一次的接着算」，而这种错只有用户能发现、日志里看不出来。
     * 自动恢复（开机 / app 更新）走的是新进程，天然从这里重新开始，同样算新的一次共享。
     *
     * 新增任何"本次会话累计"性质的计量项，都必须加到这里。
     *
     * 反过来，**跨会话**的历史流量统计（[trafficHistory]）绝不能进这里——它按天落盘、不受启停影响，
     * 清了就再也找不回来。两个数字口径不同是有意的，UI 上分别标注了周期。
     */
    private fun resetSessionCounters() {
        com.mzstd.hxmyproxy.core.proxy.RequestActivity.store.reset()
        totalUp.set(0)
        totalDown.set(0)
        registry.reset()
        accounting.reset()
        LinkProbe.reset()          // 上次会话的链路样本不带到这次
        com.mzstd.hxmyproxy.core.proxy.RelayStallStats.reset()   // 背压窗口同理
        com.mzstd.hxmyproxy.core.proxy.DirectEgressFailures.reset()   // 直连失败计数同理
        sessionStartedAt = System.currentTimeMillis()
        heartbeatN = 0
    }

    /** 探活：经底层网络（bypass=true）或默认网络（含 VPN）连国内可达的 223.5.5.5:53。 */
    private suspend fun probeEgress(bypass: Boolean): Boolean = runCatching {
        connector.connect("223.5.5.5", 53, bypassVpn = bypass).use { true }
    }.getOrDefault(false)

    /**
     * 「手动刷新服务」（用户明确要的手动操作，不做自动）。三段：
     * ① app 层全量重置——清 DNS 缓存、重启监听（含全新 NIO reactor）、清连接计数、
     *   重注册网络回调、重申请出口网络句柄、重算准入；
     * ② 主动向最近见过的客户端发探测包（ICMP/TCP-RST）——手机主动出站的每个单播帧都携带
     *   sender IP+MAC，有机会刷新客户端与 AP 侧的 ARP/转发表项，不用飞行模式就打通；
     * ③ 探测全失败 → [ManualResetPhase.DONE_LINK_DEAD]，UI 提示陈旧状态在系统 WiFi 层
     *   （app 无权开关 WiFi，Android 10 起 setWifiEnabled 已失效）并引导拉起系统网络面板。
     */
    fun manualReset() {
        val session = sessionScope ?: return
        if (!running || !_resetState.compareAndSet(ManualResetPhase.IDLE, ManualResetPhase.RUNNING)) return
        session.launch(Dispatchers.IO) {
            val result = runCatching {
                Ev.k(LogCat.SVC, "manual.reset", "by" to "user")
                // 段①：全量重置 app 层。
                synchronized(lifecycleLock) {
                    if (!running || sessionScope !== session || !session.isActive) return@launch
                    connector.cancelPendingDns()
                    connector.clearDnsCache() // preserve manual reset's existing health reset
                    stopServers()
                    registry.reset()
                    connectivityObserver.stop()
                    connectivityObserver.start()
                    underlyingNetworkProvider.pause()
                    underlyingNetworkProvider.start()
                    startServers(session, currentSettings)
                    refresh()
                }
                // 段②：主动探测最近客户端（每个目标最多 3 发；发包本身就是目的——刷沿路表项）。
                // 排除本机自身地址（自用代理时本机 IP 也在 recent 里,探自己必通 → DONE_OK 假阳性
                // 会掩盖真客户端的黑洞,review 抓的）;只探当前入口子网内的目标。
                val selfIps = lastAdmitKey
                val targets = lastSeenClients.filter { inEntrySubnet(it) && it.hostAddress !in selfIps }
                if (targets.isEmpty()) return@runCatching ManualResetPhase.DONE_NO_CLIENT
                val reachable = targets.any { addr ->
                    (1..MANUAL_PROBE_ATTEMPTS).any { LinkProbe.probe(addr) != null }
                }
                if (reachable) ManualResetPhase.DONE_OK else ManualResetPhase.DONE_LINK_DEAD
            }.getOrElse { ManualResetPhase.DONE_LINK_DEAD }
            Ev.k(LogCat.SVC, "manual.reset.done", "result" to result, "targets" to lastSeenClients.size)
            synchronized(lifecycleLock) { if (sessionScope === session) _resetState.value = result }
        }
    }

    /** UI 消费完结果提示后回位（RUNNING 期间不允许清，防止把进行中的状态吞掉）。 */
    fun ackManualReset() {
        if (_resetState.value != ManualResetPhase.RUNNING) _resetState.value = ManualResetPhase.IDLE
    }

    /**
     * 配对自探：分别经 loopback（127.0.0.1）与本机 LAN IP 连一次本机监听端口。
     * 判读：loop=ok + lan=fail ⇒ 内核对 LAN IP 的入站路径被拦；双 ok 而客户端仍连不上
     * ⇒ SYN 根本没到手机（app 无罪的铁证——7-26 排障里「SYN 没到」与「accept 了」同形的盲区，
     * 这一对探针把它从外面切开）。注意 LAN 自探同样走内核本机路径、不经无线，所以它**不能**
     * 证明无线层可达——它的价值恰恰是把「app/内核」与「无线/对端」两个世界分开。
     * 只在状态变化时落 key.log（正常运行零噪音）；最近结果随心跳可见。
     *
     * **LAN 腿在「本轮扫不到接口」时必须记 `-` 而不是 `fail`**：
     * [lastAdmitKey] 在扫描为空时会被 refresh 的保护分支**原样保留**（那是为了不让瞬态空集
     * fail-closed 拒掉在连的客户端，见 refresh 里的说明），于是自探会拿着一个当前并不存在的
     * 地址去连、必然失败。8-01 真机日志里 12 次 `ok/ok->ok/fail` **每一次**前面都紧跟一条
     * `scan=` 为空的 refresh（间隔最短 4 秒）——也就是说那些告警全部是这个成因，
     * 而不是上面写的「内核入站被拦」。把「无法判定」误报成「拦截」比不报更糟：
     * 它会把排查引向内核与防火墙，而真正该看的是接口为什么扫不到。
     */
    private fun selfProbe() {
        val port = servers.firstNotNullOfOrNull { it.boundPort.value } ?: return
        val lan = if (lastScanEmpty) null else lastAdmitKey.firstOrNull()
        val loopOk = tcpSelfProbe("127.0.0.1", port)
        val lanOk = lan?.let { tcpSelfProbe(it, port) }
        val state = (if (loopOk) "ok" else "fail") + "/" + (lanOk?.let { if (it) "ok" else "fail" } ?: "-")
        lastSelfProbe = state
        if (state != lastSelfProbeLogged) {
            Ev.kw(LogCat.CONN, "selfprobe", "state" to "${lastSelfProbeLogged ?: "-"}->$state", "port" to port)
            lastSelfProbeLogged = state
        }
    }

    /**
     * 先 bind 拿本地源端口并登记到 [SelfProbeMarks]，再 connect——accept 侧凭源端口识别探针，
     * 不误伤真实的本机自用连接。注意 127 腿会被准入拒（loopback 不放行），但 connect 的三次握手
     * 在内核 backlog 层就已完成并成功返回，探测语义（端口活着、内核可达）不受影响。
     */
    private fun tcpSelfProbe(host: String, port: Int): Boolean = runCatching {
        java.net.Socket().use { s ->
            s.bind(java.net.InetSocketAddress(0))
            com.mzstd.hxmyproxy.core.proxy.SelfProbeMarks.mark(s.localPort)
            s.connect(java.net.InetSocketAddress(host, port), SELF_PROBE_TIMEOUT_MS)
            true
        }
    }.getOrDefault(false)

    /** 向各入口子网的定向广播地址发一个小 UDP 包（端口 9=discard，谁收到都静默丢弃）。
     *  发包本身就是全部目的：广播帧会被 AP/路由器泛洪到所有口,沿路每张转发表都因此刷新
     *  「手机 MAC 在哪」——等价于无 root 的存在通告。失败静默（离网瞬间等）。 */
    private fun sendPresenceBeacon() {
        val targets = broadcastTargets
        if (targets.isEmpty()) return
        var sent = 0
        java.net.DatagramSocket().use { s ->
            s.broadcast = true
            targets.forEach { b ->
                runCatching {
                    s.send(java.net.DatagramPacket(BEACON_PAYLOAD, BEACON_PAYLOAD.size, b, BEACON_PORT))
                    sent++
                }
            }
        }
        // 会话内首次落一条（可观测纪律：beacon 若因异常静默失效,不能无痕）。
        if (!beaconLogged) {
            beaconLogged = true
            Ev.i(
                LogCat.NET, "beacon.first", "sent" to sent, "of" to targets.size,
                "to" to targets.joinToString("|") { it.hostAddress ?: "?" },
            )
        }
    }

    /** 对离线的 recent 客户端逐个探测：成功清零失败计数,失败累加;达阈值集合交给失联判定。 */
    private suspend fun keepPathProbe(offline: List<InetAddress>) {
        val unreachable = mutableListOf<String>()
        offline.forEach { addr ->
            val ok = LinkProbe.probe(addr) != null
            val key = addr.hostAddress ?: return@forEach
            synchronized(offlineFail) {
                if (ok) offlineFail.remove(key)
                else {
                    val n = (offlineFail[key] ?: 0) + 1
                    offlineFail[key] = n
                    if (n >= OUTAGE_FAILS) unreachable.add(key)
                }
            }
        }
        evaluateOutage(unreachable)
    }

    /**
     * 失联判定：曾有客户端 + 该客户端连续探测不可达 + 无真实入站已超阈 + 自探正常（app 层活着）。
     * 成立 → 状态入 [ShareState.unreachableClients]（常驻通知随之切换告警文案）+ 自愈突发；
     * 不再成立 → 解除。边沿各落一条 key.log。注：客户端正常关机/睡眠也符合此特征,
     * 通知文案措辞为「可能失联」并只在常驻通知上变化,不新弹通知。
     */
    private fun evaluateOutage(unreachable: List<String>) {
        // sawInbound 门：**本会话见过真实入站**才有资格判失联——7-27 型故障的本质是「正连着的
        // 客户端突然黑洞」;会话从头就没人连过(如开机自动恢复后无人在用)不是失联,是没人来,
        // 不然启动 90s 后必然误报(review 抓的 high)。保活探测与 beacon 不受此门影响,照常发。
        val sawInbound = lastRealInboundAt != 0L
        val noInbound = System.currentTimeMillis() - lastRealInboundAt > OUTAGE_INBOUND_SILENCE_MS
        val appAlive = lastSelfProbe.startsWith("ok")
        val outage = unreachable.isNotEmpty() && sawInbound && noInbound && appAlive
        val prev = _state.value.unreachableClients
        when {
            outage && prev.isEmpty() -> {
                clearStreak = 0
                Ev.kw(
                    LogCat.CONN, "client.unreachable",
                    "clients" to unreachable.joinToString("|"),
                    "inboundSilenceSec" to (System.currentTimeMillis() - lastRealInboundAt) / 1000,
                )
                _state.update { it.copy(unreachableClients = unreachable) }
                maybeHealBurst(unreachable)   // 仅进入边沿触发;持续态不再反复突发(review 抓的 high)
            }
            outage -> {
                clearStreak = 0
                if (unreachable != prev) _state.update { it.copy(unreachableClients = unreachable) }
            }
            prev.isNotEmpty() -> {
                // 出向迟滞：连续 CLEAR_STREAK 轮无嫌疑才解除——与进入的 3 连败对称。
                // 半收敛链路(探测时通时断,恰是本特性的目标场景)下否则会 2 分钟一个周期振荡,
                // 通知闪烁 + key.log 被成对的边沿事件刷屏。真实入站路径(ticker 秒级)不迟滞。
                if (++clearStreak >= CLEAR_STREAK) clearOutage("probe-ok")
            }
        }
    }

    private fun clearOutage(why: String) {
        if (_state.value.unreachableClients.isEmpty()) return
        Ev.k(LogCat.CONN, "client.reachable", "why" to why)
        // 不再清 offlineFail 全表：各 key 的清零由「该 IP 探测成功」与 stop() 负责——
        // 全清会把其他仍在累计的客户端计数一并归零,推迟它们的首报。
        healRounds = 0
        clearStreak = 0
        _state.update { it.copy(unreachableClients = emptyList()) }
    }

    /** 自愈突发：对失联客户端密集发单播（每个 [HEAL_BURST_PROBES] 发）——高频强刷「手机↔该客户端」
     *  这对路径的转发状态。三重限流（review 抓的失控点）：单飞防重叠（突发最坏时长可超冷却）、
     *  冷却从**结束**起算、告警期内最多 [HEAL_MAX_ROUNDS] 轮（治不好的如关机客户端不再整夜空转）。
     *  仅首轮进 key.log，后续轮进主环。 */
    private fun maybeHealBurst(targets: List<String>) {
        if (healing || healRounds >= HEAL_MAX_ROUNDS ||
            System.currentTimeMillis() - lastHealAt < HEAL_COOLDOWN_MS
        ) {
            return
        }
        healing = true
        healRounds++
        val round = healRounds
        engineScope?.launch(Dispatchers.IO) {
            try {
                if (round == 1) Ev.k(LogCat.CONN, "path.heal", "targets" to targets.joinToString("|"))
                else Ev.i(LogCat.CONN, "path.heal", "round" to round, "targets" to targets.joinToString("|"))
                val results = targets.map { ip ->
                    val addr = runCatching { InetAddress.getByName(ip) }.getOrNull() ?: return@map "$ip:-"
                    var okCount = 0
                    var sent = 0
                    for (i in 0 until HEAL_BURST_PROBES) {
                        if (LinkProbe.probe(addr) != null) okCount++
                        sent++
                        // **有响应就早退**：突发的前提是「路径不通、需要强刷转发表」，可 8-01 真机日志
                        // 显示 158 轮突发里 97% 都有响应（典型 3~5/10）—— 那不是路径不通，是**丢包**
                        // （客户端与手机连同一 AP 时穿越弱链路 4 次，p=0.85 时 p⁴≈0.52，正好对上）。
                        // 对着一条本来就通、只是丢包的路径再密集发 7 个包，除了耗电没有任何作用。
                        // 前 [HEAL_EARLY_EXIT_AFTER] 发里只要有一发通就停；全不通才跑满。
                        if (sent >= HEAL_EARLY_EXIT_AFTER && okCount > 0) break
                        if (sent < HEAL_BURST_PROBES) delay(HEAL_BURST_GAP_MS)
                    }
                    // 分母打**实际发出数**而非常量：这样日志能区分「早退(路径通、丢包)」与
                    // 「跑满(真不通)」，否则两者在 x/10 的形状上完全同形。
                    "$ip:$okCount/$sent"
                }
                val line = results.joinToString(",")
                if (round == 1) Ev.k(LogCat.CONN, "path.heal.done", "result" to line)
                else Ev.i(LogCat.CONN, "path.heal.done", "round" to round, "result" to line)
            } finally {
                healing = false
                lastHealAt = System.currentTimeMillis()
            }
        } ?: run { healing = false }
    }

    /** 该地址是否落在当前某个入口子网内（几何计算见 [Subnets]，此处只提供当前快照）。 */
    private fun inEntrySubnet(addr: InetAddress): Boolean = Subnets.inSubnets(addr, entrySubnets)

    /**
     * PERF 心跳：60s 一条进主环、每 [HEARTBEAT_KEY_EVERY] 条镜像进 key.log，随后 flush。
     * 7-26 排障的核心教训：正常流量不落盘 ⇒ 「故障起止时刻」在导出日志里不可定位，
     * 所有以静默段为锚的推论全部作废。心跳给每分钟一个确定的存活断面。
     * 纪律：localAllow 打**实际生效**的 lastAdmitKey，不打本轮算出的值。
     */
    private fun heartbeat(clients: Int, sig: com.mzstd.hxmyproxy.core.network.SignalInfo) {
        heartbeatN++
        // 背压统计：本窗口结束隧道的完整存活期聚合，非活跃隧道实时值。无隧道结束则为 null，
        // 此时整组字段省略，不打 0% 噪音。
        val stall = com.mzstd.hxmyproxy.core.proxy.RelayStallStats.snapshotAndReset()
        val dns = connector.dnsStats()
        // 显式类型参数:字段数已到几十个、值类型混杂(String/Int/Long/枚举/null),
        // 交给推断会在加字段时随机崩掉,报错还指向整个 arrayOf 而不是新加的那一行。
        val kv = arrayOf<Pair<String, Any?>>(
            "ports" to servers.mapNotNull { s -> s.boundPort.value?.let { "${s.protocol}:$it" } }
                .joinToString(",").ifEmpty { "none" },
            "conn" to registry.activeGlobal,
            "accept" to servers.sumOf { it.acceptCount },
            // accept 的另外两个口径。**三者不互斥、不能相加**:自探的 127 腿既算 probe
            // 又会被准入拒(设计内),所以 rej 排除了自探。
            // 读法:accept − probe − rej = 真正进入业务处理的连接数。该差值停在 0 而 accept
            // 仍在涨 ⇒「代理开着但什么都连不上」——0814 有两段这样的窗口(4h46m + 3h13m),
            // 当时 req.rule=0 / reject.notAdmitted=0 / accept 在涨,三个数互相矛盾且无法判读。
            "probe" to servers.sumOf { it.probeCount },
            "rej" to servers.sumOf { it.rejectedCount },
            // 进程打开的 fd 数。**减 1 是因为列目录本身要占一个**。
            // 取不到时落 fd=err 而不是省略 —— fd 耗尽恰恰是这个读取最可能失败的时刻,
            // 「读不到」本身就是信号,省略会让它和「没启用」同形。
            // 这是 registry 之外的独立锚:空窗期泄漏的 fd 不占 registry 名额,conn= 对它没有证明力。
            "fd" to (java.io.File("/proc/self/fd").list()?.size?.minus(1)?.toString() ?: "err"),
            // 节流表现状:keys 接近上限说明高基数 key 在挤占,dropSup 是**因淘汰而没能被
            // suppressed=N 报出去的条数** —— 它非 0 就意味着「日志里的次数」已经偏小。
            "thr" to com.mzstd.hxmyproxy.core.log.Ev.throttleStats().let { (keys, evict, dropped) ->
                if (evict > 0L) "$keys/e$evict/d$dropped" else "$keys"
            },
            // **设置**推送次数/其中出口选择真正变化的次数。
            //
            // ⚠️ 它**不是**「出口重新评估了几次」——我一度这样读，然后据此报了个不存在的 bug。
            // 出口的实际选择在 UnderlyingNetworkProvider:它自己给各 transport 注册了
            // NetworkCallback，current()/egressNetwork() 每次调用都按最新句柄实时算，
            // 根本不经过 applyTunables。所以这个数很小是**正常的**(只有启动 + 用户改设置时才涨)。
            // 想看「出口现在是哪张网」请看上面的 physNet= / egressNet=，那才是实时值。
            "cfgPush" to "${egressEvalTotal.get()}/${egressChangeTotal.get()}",
            // 本次会话累计字节 + 会话已运行秒数：用户报「流量数字不对」时，这两个字段能直接
            // 从日志判定是「没在涨」还是「没在会话边界断回 0」，不必再靠 UI 截图比对。
            "total" to (totalUp.get() + totalDown.get()),
            "sessionSec" to (if (sessionStartedAt == 0L) -1 else (System.currentTimeMillis() - sessionStartedAt) / 1000),
            "clients" to clients,
            "localAllow" to lastAdmitKey.joinToString("|").ifEmpty { "<empty>" },
            // 出口配置态 + VPN 在线态:决定「流量到底从哪出去」的两个变量,此前都不在心跳里。
            // 排障时「用户选了什么出口」「VPN 在不在」是最先要问的两件事,不该靠反推。
            "egress" to currentSettings.egressChoice,
            "direct" to currentSettings.directEgressChoice,
            // **上面两个打的是「用户选了什么」，下面两个才是「实际拿到了什么」。**
            // 0814 实证:08-12 `egress[wifi] lost` 之后 9h10m 里 682 条心跳全报
            // `egress=VPN direct=WIFI vpn=on`，而同期物理网句柄其实是 null、
            // 96 次 DIRECT 正在以 AccessDenied 秒失败 —— 心跳在最需要它的 9 小时里给的是反的答案。
            // 两者不一致本身就是信号，所以并排打而不是替换。
            "physNet" to (underlyingNetworkProvider?.current()?.networkHandle?.toString() ?: "none"),
            "egressNet" to (underlyingNetworkProvider?.egressNetwork()?.networkHandle?.toString() ?: "none"),
            // **陈旧度**:距上次底层链路变化多少秒 / 当前出口句柄已存活多少秒。
            // 0815 现场的形态是 physNet 在 27 分钟里换了四次，而 VPN 句柄一次没变 ——
            // 这两个数并排看就是「底层刚换过(sincePhys 小)、出口句柄却很老(vpnAge 大)」，
            // 那正是「句柄存在但不通」的时刻。单看任何一个都看不出来。
            "sincePhys" to (underlyingNetworkProvider?.sincePhysChangeSec() ?: -1),
            "vpnAge" to (underlyingNetworkProvider?.vpnAgeSec() ?: -1),
            // DIRECT 全局不可用态（无物理出口）——per-host 账本回答不了「是不是所有直连都废了」。
            "noEgress" to com.mzstd.hxmyproxy.core.proxy.DirectEgressFailures.noEgressState()
                ?.let { (since, n) -> "${(System.currentTimeMillis() - since) / 1000}s/$n" },
            "vpn" to (if (_state.value.vpn.detected) (if (_state.value.vpn.validated) "on" else "on/unvalidated") else "off"),
            "rssi" to sig.dbm,
            "link" to (LinkProbe.stats()?.let { "${it.p50Ms}/${it.p95Ms}" } ?: "-"),
            // 丢包率单列：link= 那个 p50/p95 只统计**成功**样本，全丢时它反而是「-」或很漂亮的数字。
            // 8-01 日志的教训——时延看着健康，实际每 10 发只回 3~5 发。
            "loss" to (LinkProbe.stats()?.takeIf { it.lossSamples > 0 }?.let { "${it.lossPct}%" }),
            "probe" to lastSelfProbe,
            // 「慢，卡在哪一段」：stallIn=写客户端写不动(入口段)，stallOut=写上游写不动(出口段)，
            // 均为本窗口结束隧道的**全存活期时长加权**占比；maxStall 是单条隧道的最高占比（均值会被大量短连接稀释，
            // 极值不会）；relayN 是本窗口结束的隧道数，用于判断样本量。
            "stallIn" to stall?.let { "${it.inPct}%" },
            "stallOut" to stall?.let { "${it.outPct}%" },
            "maxStall" to stall?.let { "${it.maxPct}%" },
            "relayN" to stall?.tunnels,
            "stallScope" to stall?.let { "closed-lifetime" },
            // DNS 侧健康度。**只在出过问题时才打**：rej/to 平时恒为 0，常打就是噪音，
            // 而一旦非零就说明解析在排队或超时——0804 那次「CONNECT 都收下了、上游一条没建、
            // CPU 0%」的卡死，当时心跳里没有任何字段能指认它，只能靠黑盒测量猜外因。
            // fly=当前在途解析数，cache=缓存条目数（后者恒为 0 曾经就是「缓存是死代码」的信号）。
            "dns" to dns.let { d ->
                if (d.rejected > 0L || d.timedOut > 0L || d.waitingForSlot > 0 || d.admittedAfterWait > 0L) {
                    "rej:${d.rejected},to:${d.timedOut},fly:${d.inflight},cache:${d.cached},waiting:${d.waitingForSlot},admittedAfterWait:${d.admittedAfterWait},limit:${d.limit}"
                } else null
            },
            // Capacity pressure must be distinguishable from network/policy invalidation.
            "dnsCache" to dns.let { d ->
                if (d.cacheHits + d.cacheMisses > 0)
                    "size:${d.cached},hit:${d.cacheHits},miss:${d.cacheMisses},expired:${d.cacheExpired},evicted:${d.cacheEvicted}"
                else null
            },
            // 成功解析的耗时分布（0806 补）。此前只记失败，于是「DNS_STEP_TIMEOUT_MS 该定多少」
            // 无从判断——0806 日志里 102 次等满 1500ms，而救援中位只要 510ms，
            // 但没有成功样本就不知道调短会不会误伤。hedge= 是对冲抢答生效的次数。
            "dnsok" to dns.let { d ->
                if (d.okCount > 0L) {
                    "n:${d.okCount},avg:${d.okAvgMs},p50:${d.okP50Ms},p90:${d.okP90Ms},max:${d.okMaxMs}" +
                        (if (d.rescueUses > 0L) ",rescue:${d.rescueUses}" else "") +
                        // 旧阻塞 DNS 池已移除，不再输出它的 q: 排队指标。
                        // dohTimeout 表示按预算主动取消，与旧版“超时后还继续等”的超预算计数不同。
                        (if (d.dohCalls > 0L) ",doh:${d.dohCalls},dohTimeout:${d.dohTimeouts}" else "")
                } else null
            },
        )
        if (heartbeatN % HEARTBEAT_KEY_EVERY == 0L) Ev.k(LogCat.PERF, "hb", *kv) else Ev.i(LogCat.PERF, "hb", *kv)
        FileLog.flush()
        // 同一节拍把状态摘要交给系统保管：进程被 SIGKILL 时，本地日志的最后几行随缓冲区蒸发，
        // 而这份摘要会与系统记的死因一起活下来（见 ExitReason）。只有开关态与计数，无任何 PII。
        com.mzstd.hxmyproxy.core.log.ExitReason.updateStateSummary(
            appContext,
            sharing = running,
            clients = clients,
            conns = registry.activeGlobal,
            acceptTotal = servers.sumOf { it.acceptCount },
            uptimeSec = if (sessionStartedAt == 0L) -1 else (System.currentTimeMillis() - sessionStartedAt) / 1000,
        )
    }

    fun stop(preserveStartupFailure: Boolean = false) = synchronized(lifecycleLock) {
        val failed = preserveStartupFailure && _state.value.startupFailed
        // Preserve only an explicit rule-safety stop. An unrelated service destruction while
        // old rules are still active must not be relabelled as a safety stop and clear restart intent.
        val rules = _state.value.ruleApplication.takeIf {
            preserveStartupFailure && it.phase == RuleApplyPhase.FAILED && it.stoppedForFailure
        }?.copy(retryScheduled = false) ?: RuleApplicationState()
        ruleSession?.close()
        ruleSession = null
        running = false
        connector.cancelPendingDns()
        stopServers()
        connectivityObserver.stop()
        underlyingNetworkProvider.pause()   // 撤销出口保活但保留监听：停止态出口卡仍显示在线状态
        // 取消本会话全部协程（收集器/ticker）：杜绝停止后 settings 收集器又把监听重启起来。
        sessionScope?.cancel()
        sessionScope = null
        engineScope = null
        // 历史统计先收干净再落盘：resetSessionCounters 只清会话计量，历史是跨会话的，一个字节都不能丢。
        trafficHistory.flush()
        resetSessionCounters()   // 会话结束：计量归零，UI 立刻回到 0
        lastRecordedEntryKey = ""
        // 不在 stop 落盘 recent：lastSeenClients 含从盘上恢复的历史 IP,整体 record 会把它们的
        // 时间戳全部刷新——7 天 TTL 被每次启停无限续命,僵尸 IP 永生(review 抓的)。ticker 已每
        // 30s 落盘真正在线的集合,最多丢 30s 窗口,可接受。
        lastSeenClients = emptyList()
        broadcastTargets = emptyList()
        entrySubnets = emptyList()
        lastRealInboundAt = 0L
        lastHealAt = 0L
        beaconLogged = false
        healing = false
        healRounds = 0
        clearStreak = 0
        synchronized(offlineFail) { offlineFail.clear() }
        _resetState.value = ManualResetPhase.IDLE
        // 会话边界必须清（曾漏清）：残留的 lastAdmitKey 会让新会话首次 refresh 在「接口扫描恰好为空」时
        // 跳过准入更新（保护分支判据正是 lastAdmitKey.isEmpty()），准入停在上个会话的旧值。
        lastAdmitKey = emptySet()
        lastScanKey = ""
        lastScanEmpty = false
        scanEmptyLogged = false
        lastSelfProbe = "-"
        lastSelfProbeLogged = null   // 下个会话第一次自探必落一条基线（"-->ok/ok"）
        _state.value = ShareState(startupFailed = failed, ruleApplication = rules)
    }

    /** Running-only retry. A stopped service is restarted only through the normal explicit start flow. */
    fun retryRules() { ruleSession?.retry() }

    private fun publishRuleApplication(value: RuleApplicationState) {
        _state.update { it.copy(ruleApplication = value) }
        Ev.k(LogCat.RULE, "rules.applyState", "phase" to value.phase, "request" to value.requestId,
            "appliedVersion" to value.appliedVersion, "rules" to value.counts.total,
            "reject" to value.counts.reject, "direct" to value.counts.direct,
            "userDirect" to value.counts.userDirect, "userReject" to value.counts.userReject,
            "attempt" to value.attempt, "retry" to value.retryScheduled,
            "stopped" to value.stoppedForFailure, "reason" to value.failure)
    }

    /** 只启动用户开启的协议监听（关掉的不占端口）。 */
    private fun startServers(scope: CoroutineScope, s: ProxySettings) {
        // 两个有界线程池分工，解除"建连排在搬字节后面"的队头阻塞；同时对阻塞线程数设真实硬上限：
        //  - acceptDispatcher：每连接 handle（握手/读头/明文 keep-alive 转发）。固定 ACCEPT_THREADS——
        //    握手是短工，建连(suspend connect)与 relay 期间 handle 均挂起不占线程，故不随 maxGlobal 放大。
        //  - relayDispatcher：relay 双向搬字节。每连接双向各占 1 槽 → 容量 2×relayParallelism（≤128，硬顶）。
        //    用 newFixedThreadPool 而非 Dispatchers.IO.limitedParallelism(N)：后者是弹性视图、不受
        //    io.parallelism 钳制，「拉满」时会把底层池弹到上千线程 → native OOM 崩溃（见 HxmyProxyApp 注释）。
        check(acceptExecutor == null && relayExecutor == null) { "Listener runtime already active" }
        val accExec = Executors.newFixedThreadPool(ACCEPT_THREADS, daemonFactory("hxmy-accept"))
        val relExec = Executors.newFixedThreadPool(2 * s.limits.relayParallelism, daemonFactory("hxmy-relay"))
        acceptExecutor = accExec
        relayExecutor = relExec
        acceptDispatcher = accExec.asCoroutineDispatcher()
        relayDispatcher = relExec.asCoroutineDispatcher()
        // NIO 非阻塞 relay 反应堆（会话级）：flag 开则创建并 start，CONNECT/SOCKS 隧道走它；否则 null（回退阻塞 relay）。
        // selector 数按 CPU 核数自动拉满（NIO 的并行维度），封顶 NIO_RELAY_WORKERS_MAX。
        val nioWorkers = Runtime.getRuntime().availableProcessors().coerceIn(2, NIO_RELAY_WORKERS_MAX)
        val reactor = if (USE_NIO_RELAY) NioRelayReactor(workerCount = nioWorkers).also { it.start() } else null
        nioReactor = reactor
        reconcileListeners(scope, s)
    }

    private fun configuredPorts(s: ProxySettings) = buildMap {
        if (s.httpEnabled) put(ProxyProtocol.HTTP, s.httpPort)
        if (s.socksEnabled) put(ProxyProtocol.SOCKS5, s.socksPort)
        if (s.pacEnabled) put(ProxyProtocol.PAC, s.pacPort)
    }

    /** Called under lifecycleLock. Unaffected listeners retain their sockets, quotas and workers. */
    private fun reconcileListeners(scope: CoroutineScope, s: ProxySettings) {
        val desired = configuredPorts(s)
        if (desired == listenerPorts) return
        val retained = servers.filter { server ->
            // A previously conflicting port may have just been freed by the other switch.
            val keep = desired[server.protocol] == listenerPorts[server.protocol] && server.bindError.value == null
            if (!keep) server.stop()
            keep
        }.toMutableList()
        servers = retained.toList()
        if (ProxyProtocol.SOCKS5 !in desired) {
            udpIngress?.close()
            udpIngress = null
            udpSession?.disableSocks()
        }
        val businessEnabled = s.httpEnabled || s.socksEnabled
        if (!businessEnabled) closeDatagramServices()
        else if (udpSession == null) {
            udpSession = ConnectUdpSession()
            dnsMessages = com.mzstd.hxmyproxy.core.proxy.AndroidDnsMessageQuery()
            echoMessages = com.mzstd.hxmyproxy.core.proxy.AndroidEchoMessageQuery()
        }
        if (s.socksEnabled && udpIngress == null) {
            udpSession!!.enableSocks()
            udpIngress = com.mzstd.hxmyproxy.core.proxy.AndroidSocksUdpIngressFactory(appContext)
        }
        val accept = checkNotNull(acceptDispatcher)
        val transfer = checkNotNull(relayDispatcher)
        for ((protocol, port) in desired) {
            if (retained.any { it.protocol == protocol }) continue
            val server = when (protocol) {
                ProxyProtocol.HTTP -> HttpProxyServer(accept, accessController, registry, connector, relay,
                    { authenticator }, { currentSettings.limits }, transfer, accounting, trafficSink, ruleEngine,
                    nioReactor, USE_NIO_RELAY, udpSession,
                    socksCapabilities = { (servers.find { it.protocol == ProxyProtocol.SOCKS5 } as? Socks5ProxyServer)?.capabilities() },
                    dnsMessages = dnsMessages, echoMessages = echoMessages, proxyLocalTargets = { !egressGuard.blockPrivateLan },
                    keepPushConnections = { currentSettings.keepPushConnections })
                ProxyProtocol.SOCKS5 -> Socks5ProxyServer(accept, accessController, registry, connector, relay,
                    { authenticator }, { currentSettings.limits }, transfer, accounting, ruleEngine, nioReactor,
                    USE_NIO_RELAY, udpSession, udpIngress, com.mzstd.hxmyproxy.core.proxy.AndroidTcpBindListenerFactory(appContext),
                    dnsMessages = dnsMessages, echoMessages = echoMessages, proxyLocalTargets = { !egressGuard.blockPrivateLan },
                    keepPushConnections = { currentSettings.keepPushConnections })
                ProxyProtocol.PAC -> PacServer(accept, accessController, registry,
                    httpProxyPort = { servers.firstOrNull { it.protocol == ProxyProtocol.HTTP }?.boundPort?.value },
                    pacForLocalAddress = ::generatePac)
            }
            retained += server
            servers = retained.toList()
            server.start(scope, port)
        }
        servers = retained.sortedBy { it.protocol.ordinal }
        listenerPorts = desired
        serverObservers?.cancel()
        serverObservers = scope.launch {
            servers.forEach { server ->
                launch { server.bindError.collect { recomputeServerStatus() } }
                launch { server.boundPort.collect { recomputeServerStatus() } }
            }
        }
    }

    private fun closeDatagramServices() {
        udpSession?.close()
        udpSession = null
        dnsMessages?.close()
        dnsMessages = null
        echoMessages?.close()
        echoMessages = null
        udpIngress?.close()
        udpIngress = null
    }

    private fun stopServers() {
        closeDatagramServices()
        serverObservers?.cancel()
        serverObservers = null
        servers.forEach { it.stop() }
        servers = emptyList()
        listenerPorts = emptyMap()
        nioReactor?.stop()
        nioReactor = null
        acceptExecutor?.shutdownNow()
        relayExecutor?.shutdownNow()
        acceptExecutor = null
        relayExecutor = null
        acceptDispatcher = null
        relayDispatcher = null
        _state.update { it.copy(portBindErrors = emptySet()) }
    }

    /** 守护线程工厂：daemon 不阻止进程退出；命名便于在 trace/线程转储中识别 accept/relay 池。 */
    private fun daemonFactory(name: String): ThreadFactory {
        val counter = AtomicInteger(0)
        return ThreadFactory { r ->
            Thread(
                { com.mzstd.hxmyproxy.core.proxy.bumpToForegroundPriority(); r.run() },
                "$name-${counter.incrementAndGet()}",
            ).apply { isDaemon = true }
        }
    }

    /** 汇总各 server 的 bind 状态（端口是否起来 / bind 失败的协议）到 state，供诊断与设置页提示。 */
    private fun recomputeServerStatus() = synchronized(lifecycleLock) {
        if (!running) return@synchronized
        val actual = servers.associate { it.protocol to it.boundPort.value }
        val errors = servers.filter { it.bindError.value != null }.mapTo(mutableSetOf()) { it.protocol }
        _state.update { state -> state.copy(portBindErrors = errors,
            diagnostics = state.diagnostics.copy(
                httpPortUp = actual[ProxyProtocol.HTTP] != null, httpBoundPort = actual[ProxyProtocol.HTTP],
                socksPortUp = actual[ProxyProtocol.SOCKS5] != null, socksBoundPort = actual[ProxyProtocol.SOCKS5],
                pacPortUp = actual[ProxyProtocol.PAC] != null, pacBoundPort = actual[ProxyProtocol.PAC])) }
    }

    /** 停止态也扫描接口，便于用户先选接口再启动（运行态由 [refresh] 维护，故此处直接返回）。 */
    suspend fun refreshInterfaces() {
        if (running || _state.value.starting) return
        val s = settingsRepository.settings.first()
        currentSettings = s
        val interfaces = interfaceScanner.scan(s.selectedInterfaceIds)
        underlyingNetworkProvider.start()   // 停止态也监听（幂等，不拉起蜂窝）：出口卡显示各网络在线状态
        val perm = localNetworkPermissionManager.isGranted()
        val sig = signalProvider.current()
        _state.update {
            it.copy(
                interfaces = interfaces,
                egressStatus = underlyingNetworkProvider.status(),
                localNetworkPermissionGranted = perm,
                // 未运行时也写入各协议启用态,否则诊断 enabled 停留默认 true → 关闭的协议被误报红叉(审查发现)。
                diagnostics = it.diagnostics.copy(
                    localNetworkPermissionGranted = perm,
                    httpEnabled = s.httpEnabled,
                    socksEnabled = s.socksEnabled,
                    pacEnabled = s.pacEnabled,
                    notificationPermissionGranted = permissionProbe.notificationsEnabled(),
                    batteryOptimizationIgnored = permissionProbe.batteryUnrestricted(),
                ),
                signalLevel = sig.level,
                signalDbm = sig.dbm,
            )
        }
    }

    private data class DnsRouteConfig(
        val proxy: com.mzstd.hxmyproxy.core.model.EgressNetworkChoice,
        val direct: com.mzstd.hxmyproxy.core.model.DirectEgressChoice,
        val doh: com.mzstd.hxmyproxy.core.model.DohEgressChoice,
        val priority: List<com.mzstd.hxmyproxy.core.model.DirectEgressChoice>,
        val backup: Boolean,
    )
    private var lastDnsRoute: DnsRouteConfig? = null
    private data class DatagramPolicy(val dns: DnsRouteConfig, val fallback: com.mzstd.hxmyproxy.core.model.EgressFallback,
        val blockPrivate: Boolean, val authentication: Boolean)
    private var lastDatagramPolicy: DatagramPolicy? = null
    private fun applyTunables(s: ProxySettings) {
        val routeChanges = ruleEngine.updateDirectClients(s.directClientIps)
        if (routeChanges.isNotEmpty()) {
            servers.forEach { it.disconnectClients(routeChanges) }
            Ev.k(LogCat.EGRESS, "client.routesApplied", "direct" to s.directClientIps.size, "changed" to routeChanges.size)
        }
        _state.update { it.copy(directClientIps = s.directClientIps) }
        val dnsRoute = DnsRouteConfig(s.egressChoice, s.directEgressChoice, s.dohEgressChoice, s.egressPriority.toList(), s.backupDnsEnabled)
        val udpPolicy = DatagramPolicy(dnsRoute, s.egressFallback, s.blockPrivateLanEgress, s.authEnabled)
        val changed = lastDatagramPolicy != null && lastDatagramPolicy != udpPolicy
        val apply = { applyTunableValues(s,dnsRoute); lastDatagramPolicy = udpPolicy }
        val datagrams = udpSession
        if (changed && datagrams != null) datagrams.changePolicy("egress-policy-changed",apply) else apply()
    }

    private fun applyTunableValues(s: ProxySettings, dnsRoute: DnsRouteConfig) {
        if (lastDnsRoute != null && lastDnsRoute != dnsRoute) connector.invalidateDnsPolicy()
        lastDnsRoute = dnsRoute
        // 按系统 FD 预算反推安全上限：用户拉满 maxGlobal 时,2×FD/连接可能逼近 rlimit → EMFILE。
        val fdCap = fdBudget.safeMaxGlobal(if (s.httpEnabled || s.socksEnabled) ConnectUdpSession.EXTRA_FD_RESERVE else 0)
        val effectiveMax = s.limits.maxGlobalConnections.coerceAtMost(fdCap)
        if (effectiveMax < s.limits.maxGlobalConnections) {
            FileLog.w(TAG, "maxGlobal=${s.limits.maxGlobalConnections} exceeds FD safety cap $fdCap" +
                " (~${FdBudget.PER_CONN} FD per conn, rlimit=${fdBudget.rlimit}), clamped to $effectiveMax")
        }
        registry.maxGlobal = effectiveMax
        registry.maxPerClient = s.limits.maxPerClientConnections.coerceAtMost(effectiveMax)
        accounting.maxDomains = s.limits.maxTrackedDomains
        egressGuard.blockPrivateLan = s.blockPrivateLanEgress
        authenticator.enabled = s.authEnabled
        connector.backupDnsEnabled = s.backupDnsEnabled
        connector.setMaxConcurrentDnsQueries(s.maxConcurrentDnsQueries)
        connector.egressFallback = s.egressFallback
        // 出口选择的**变更**落盘（只记变化，`x=旧->新`）。此前它完全不落盘,属于「配置态不可见」——
        // 比事件缺失更隐蔽:事件没了至少能感觉到日志断档,配置态没了连该问什么都不知道。
        // 7-30 排查 mac 客户端时,判断「出口不是 Auto」全靠反推代码分支(只有非 AUTO 才会走 catch 里的
        // `degrading to default` 那一支),绕了一大圈;有这两行就是直接读出来的事。
        // 埋在 applyTunables 而不是 UI 点击处:这里才是**实际生效**的时刻,UI 点了但设置没推下来的情况
        // 不该产生日志(同 refresh 只打生效值不打算出值的纪律)。
        // **重新评估过但结论不变**也要可数。0814 那 9h10m 里 egress.choice 一条都没有,
        // 而当时站点网卡已经消失、DIRECT 正在秒失败 —— 但分不清是「系统压根没通知我们」
        // 还是「通知了、重新评估后结论没变所以没落日志」。这两者的修法完全不同
        // (加主动重扫 vs 修评估逻辑),而只看日志永远分不开。
        // 用计数器而不是日志行:评估可能很频繁,落行会刷屏、加节流又丢精确计数,
        // 而「到底评估了多少次」恰恰是要回答的问题。
        egressEvalTotal.incrementAndGet()
        Ev.delta("egress", lastEgressChoice, s.egressChoice)?.let {
            Ev.k(LogCat.EGRESS, "egress.choice", it)
            egressChangeTotal.incrementAndGet()
        }
        Ev.delta("directEgress", lastDirectEgressChoice, s.directEgressChoice)?.let {
            Ev.k(LogCat.EGRESS, "egress.choice", it)
            egressChangeTotal.incrementAndGet()
        }
        lastEgressChoice = s.egressChoice
        lastDirectEgressChoice = s.directEgressChoice
        underlyingNetworkProvider.setEgressChoice(s.egressChoice)
        underlyingNetworkProvider.setEgressPriority(s.egressPriority)
        underlyingNetworkProvider.setDirectEgressChoice(s.directEgressChoice)
        underlyingNetworkProvider.setDohEgressChoice(s.dohEgressChoice)
    }

    /** 出口选择被重新评估的次数 / 其中真正发生变化的次数。见 applyTunables 内注释。 */
    private val egressEvalTotal = java.util.concurrent.atomic.AtomicLong()
    private val egressChangeTotal = java.util.concurrent.atomic.AtomicLong()

    /** 上次生效的出口选择,用于只记变化（初始 null → 首次 applyTunables 会落一条基线）。 */
    @Volatile private var lastEgressChoice: com.mzstd.hxmyproxy.core.model.EgressNetworkChoice? = null
    @Volatile private var lastDirectEgressChoice: com.mzstd.hxmyproxy.core.model.DirectEgressChoice? = null

    private fun refresh() {
        val s = currentSettings
        val interfaces = interfaceScanner.scan(s.selectedInterfaceIds)
        // 回退规则:用户**选过**接口(selectedIds 非空)但一个都没匹配上(selected 空)→ 说明选的接口因换网/换热点
        // 消失了,回退到「全部可共享接口」,让新出现的热点自动成为入口 + 准入放行,无需重启共享(换 WiFi→热点这类
        // **换接口类型**场景旧选中 wlan0 对不上新接口 ap0)。若用户压根没选(selectedIds 空),尊重「没选=没入口」不回退。
        val effective = com.mzstd.hxmyproxy.core.model.effectiveShareInterfaces(interfaces, s.selectedInterfaceIds)
        val admitKey = effective.mapNotNull { it.address.hostAddress }.toSet()
        // 存在通告的目标：各入口子网的定向广播地址。入口即客户端所在的网段——通告发给谁听不重要,
        // 广播帧被泛洪的过程本身就在刷新沿路转发表。
        broadcastTargets = effective.mapNotNull { Subnets.subnetBroadcast(it.address, it.prefixLength) }
        // 网络号用字节数组而非 Int：IPv6 是 128 位，Int 装不下（见 Subnets 类注释）。
        // 这里直接存接口地址本身，前缀比较在 Subnets.matchesPrefix 里做。
        entrySubnets = effective.mapNotNull { i -> i.address.address?.let { it to i.prefixLength } }
        // 带接口名与类型：7-26 排障时 scan 里冒出过一个只有 IP 的 10.168.249.89，是什么接口至今无解
        //（当时 scanKey 只拼 IP）。名字+类型是判定「陌生接口从哪来」的最起码信息。
        val scanKey = interfaces.joinToString(",") {
            "${it.name}(${it.type}):${it.address.hostAddress ?: "?"}" + if (it.isSelected) "*" else ""
        }
        val prevAllow = lastAdmitKey
        // 记下「本轮扫不到任何接口」——自探的 LAN 腿据此不再拿被保留的旧地址去连（见 selfProbe）。
        lastScanEmpty = interfaces.isEmpty()
        // 【换网中断修复】scan 返回空(换网/换热点瞬间网卡短暂无接口)且曾有准入 → **保留上次 admit,不清空**，
        // 否则瞬态空集 fail-closed 会把正在连的老客户端(如 192.168.50.65)拒掉,等新接口稳定后正常更新即可。
        // 「没选=全拒」不受影响:那种情况 interfaces 非空(扫得到接口只是没选)→ 照常走下面更新为空。
        if (interfaces.isNotEmpty() || lastAdmitKey.isEmpty()) {
            // 【长连接卡顿/直连慢修复】evict 只在准入集**真的变化**时才跑。原来每次 refresh 都 evict,叠加每 3 秒
            // 回调风暴 → 每 3 秒清扫一遍在途连接,大文件长连接(如 arxiv PDF 下载)被反复打断 → 又慢又卡。
            val admitChanged = admitKey != lastAdmitKey
            accessController.update(effective.map { it.address }.toSet())
            lastAdmitKey = admitKey
            if (admitChanged) servers.forEach { it.evictNotAdmitted(accessController::admit) }
        }
        // **只在变化时落盘**：此前每次 refresh 无条件记一行，一次导出里 108 条一模一样的 refresh
        // 把关键事件淹没（教训 7）；且只记快照不记「旧->新」，导致 selIds 的 4/5 变化被读反（教训 5）。
        // 字段名 admit= 也改为 localAllow=：它是「允许连入的本机监听地址」，不是「允许的来源网段」——
        // SubnetAccessController.admit 只看 local、remote 形参从未被引用，旧名把排查方向带偏过（教训 6）。
        // 日志必须打**实际生效**的 lastAdmitKey，不打本轮算出的 admitKey——保护分支未进入时两者不同，
        // 打算出值会造出假的 <empty:fail-closed>（7-26 的 14:47:25 那条曾把根因判断带偏）。
        // kept=true 显式标出「本次扫描为空、保留上次准入」，与真清空在日志里可区分。
        if (scanKey != lastScanKey || lastAdmitKey != prevAllow) {
            Ev.k(
                LogCat.IFACE, "refresh",
                "scan" to scanKey,
                "selIds" to s.selectedInterfaceIds.size,
                "localAllow" to lastAdmitKey.joinToString("|").ifEmpty { "<empty:fail-closed>" },
                "prevAllow" to (if (lastAdmitKey != prevAllow) prevAllow.joinToString("|").ifEmpty { "<empty>" } else null),
                "kept" to (if (admitKey != lastAdmitKey) true else null),
                "srcCheck" to "none",
            )
        }
        lastScanKey = scanKey
        // 「一个接口都扫不到」的进出边沿单独记一条。8-01 真机日志里它出现 12 次、每次持续
        // 7~42 分钟（中位数约 12 分），而此前只能从 `scan=` 后面那截空白反推——太隐蔽，
        // 以至于它引发的 12 次自探 lan=fail 被误读成了「内核入站被拦」。
        // 准入本身有保护分支兜着（保留上次 admit，不会 fail-closed 拒掉在连的客户端），
        // 所以这不是故障告警，而是一条「这段时间系统没报告任何可共享接口」的事实记录。
        if (interfaces.isEmpty() != scanEmptyLogged) {
            scanEmptyLogged = interfaces.isEmpty()
            Ev.kw(
                LogCat.IFACE, "iface.scanEmpty",
                "state" to (if (interfaces.isEmpty()) "enter" else "exit"),
                "keptAllow" to lastAdmitKey.joinToString("|").ifEmpty { "<empty>" },
            )
        }
        val entries = computeEntries(effective, s)
        // 走蜂窝上网且没有任何可共享入口(没开热点)→ 引导用户开个人热点。放 refresh 里算,随网络变化即时更新。
        val needsHotspotHint = entries.isEmpty() && connectivityObserver.uplinkIsCellular()
        // 记录入口到历史（运行中、入口非空、且与上次不同才写——覆盖启动后选接口/IP 变化，避免重复写盘）
        if (running && entries.isNotEmpty()) {
            val entryKey = entries.joinToString("|") { "${it.protocol}:${it.host}:${it.port}" }
            if (entryKey != lastRecordedEntryKey) {
                lastRecordedEntryKey = entryKey
                val now = System.currentTimeMillis()
                engineScope?.launch {
                    endpointHistoryRepository.record(
                        entries.map { com.mzstd.hxmyproxy.core.model.HistoryEndpoint(it.protocol, it.host, it.port, now) },
                    )
                }
            }
        }
        val perm = localNetworkPermissionManager.isGranted()
        val sig = signalProvider.current()
        val actualPorts = servers.associate { it.protocol to it.boundPort.value }
        _state.update { st ->
            st.copy(
                running = running,
                sessionStartedAtMs = if (running) sessionStartedAt else 0,
                localNetworkPermissionGranted = perm,
                interfaces = interfaces,
                recommendedEntries = entries,
                admissionEmpty = effective.isEmpty(),
                needsHotspotHint = needsHotspotHint,
                egressStatus = underlyingNetworkProvider.status(),
                signalLevel = sig.level,
                signalDbm = sig.dbm,
                diagnostics = st.diagnostics.copy(
                    localNetworkPermissionGranted = perm,
                    httpPortUp = actualPorts[ProxyProtocol.HTTP] != null,
                    socksPortUp = actualPorts[ProxyProtocol.SOCKS5] != null,
                    pacPortUp = actualPorts[ProxyProtocol.PAC] != null,
                    httpBoundPort = actualPorts[ProxyProtocol.HTTP],
                    socksBoundPort = actualPorts[ProxyProtocol.SOCKS5],
                    pacBoundPort = actualPorts[ProxyProtocol.PAC],
                    httpEnabled = s.httpEnabled,
                    socksEnabled = s.socksEnabled,
                    pacEnabled = s.pacEnabled,
                    notificationPermissionGranted = permissionProbe.notificationsEnabled(),
                    batteryOptimizationIgnored = permissionProbe.batteryUnrestricted(),
                ),
            )
        }
    }

    private fun computeEntries(selected: List<ShareInterface>, s: ProxySettings): List<ProxyEntry> {
        val list = ArrayList<ProxyEntry>()
        // v4 接口排在前面。首条 entry 是 primary——它进通知栏、二维码和「复制」按钮，
        // 而排序此前只由接口扫描顺序决定：同一张网卡的 v6 地址恰好排在 v4 前面，
        // 于是主位给了那串最难抄的地址。开「显示 IPv6」是要**看见**它，不是要优先用它。
        // sortedBy 稳定，同族内的原有顺序不变。
        for (iface in selected.sortedBy { it.isIpv6 }) {
            val ip = iface.address.hostAddress ?: continue
            // 展示顺序 HTTP > SOCKS5 > PAC(HTTP 最通用、客户端配置最简单)。priority 与顺序一致(HTTP 最高),
            // 作为唯一优先级来源,避免与通知/主页硬编码的「HTTP 优先」相矛盾(旧值 SOCKS5 最高是反的)。
            if (s.httpEnabled) list.add(ProxyEntry(ip, s.httpPort, ProxyProtocol.HTTP, iface.id, priority = 30))
            if (s.socksEnabled) list.add(ProxyEntry(ip, s.socksPort, ProxyProtocol.SOCKS5, iface.id, priority = 20))
            if (s.pacEnabled) list.add(ProxyEntry(ip, s.pacPort, ProxyProtocol.PAC, iface.id, priority = 10))
        }
        // 「显示 IPv6」默认关：v6 入口不出现在入口卡/通知/二维码/复制/PAC 正文里。
        // **过滤只在这一层**——`effective` 原样喂给准入(entrySubnets/accessController)，
        // 所以隐藏的 v6 网段照样放行，v6 客户端连进来能用，只是界面上不再显示那串难抄的地址。
        return visibleUnderIpv6Pref(list, s.showIpv6) { it.isIpv6 }
    }

    /** 动态 PAC（委托 [PacGenerator]）。 */
    private fun generatePac(localAddress: String?): String? = synchronized(lifecycleLock) {
        val live = servers.associate { it.protocol to it.boundPort.value }
        val configured = _state.value.recommendedEntries
        val available = configured.filter { live[it.protocol] == it.port }
        if (available.none { it.protocol != ProxyProtocol.PAC } && (currentSettings.httpEnabled || currentSettings.socksEnabled)) {
            // Avoid caching a DIRECT-only script (or advertising a port owned by another process).
            null
        } else PacGenerator.generate(available, !egressGuard.blockPrivateLan, localAddress)
    }

    private companion object {
        const val TOP_DOMAINS = 20
        const val ACCOUNTING_AGE_OUT_MS = 5 * 60 * 1000L
        /** 热点接口出现无网络回调,周期重扫捕捉的间隔(秒级足够快、又不至于耗电)。 */
        const val HOTSPOT_RESCAN_MS = 3000L
        /** 段① 链路探测间隔（以 1s ticker 计数）：10 秒一次，仅在有在线客户端时执行。 */
        const val LINK_PROBE_TICKS = 10L
        /** 配对自探间隔（1s ticker 计数）：127.0.0.1 与本机 LAN IP 各连一次本机监听端口。 */
        const val SELF_PROBE_TICKS = 30L
        /** PERF 心跳间隔（1s ticker 计数）。 */
        const val HEARTBEAT_TICKS = 60L
        /** 每几次心跳镜像一条进 key.log（60s×10=10 分钟一条，不挤占 256KB 关键环）。 */
        const val HEARTBEAT_KEY_EVERY = 10L
        /** 自探 TCP connect 超时。本机连本机走内核 loopback 路径，1.5s 足够宽裕。 */
        const val SELF_PROBE_TIMEOUT_MS = 1500
        /** 手动刷新段② 对每个目标客户端的最大探测次数。 */
        const val MANUAL_PROBE_ATTEMPTS = 3
        /** 存在通告间隔（1s ticker 计数）。 */
        const val BEACON_TICKS = 15L
        /** 存在通告端口：UDP discard——谁收到都静默丢弃,零副作用;发出去本身就是全部目的。 */
        const val BEACON_PORT = 9
        val BEACON_PAYLOAD: ByteArray = "hxmy".toByteArray()
        /** 路径保活探测间隔（1s ticker 计数,对离线 recent 客户端）。 */
        const val KEEPPATH_TICKS = 30L
        /** 连续探测失败这么多次（×30s ≈ 90s）→ 判定失联。 */
        const val OUTAGE_FAILS = 3
        /** 无真实入站超过此时长才允许判失联（有流量=没失联）。 */
        const val OUTAGE_INBOUND_SILENCE_MS = 90_000L
        /** 自愈突发冷却（从上一轮**结束**起算）/ 每目标发包数 / 包间隔 / 单次告警期内最大轮数。
         *  冷却必须大于「进 90s + 出迟滞 60s」的最短振荡周期,否则半收敛链路上每个振荡都撞上突发。 */
        const val HEAL_COOLDOWN_MS = 240_000L
        const val HEAL_BURST_PROBES = 10
        /** 突发早退门槛：前几发里只要有响应就停（路径本来就通，见 maybeHealBurst 的说明）。 */
        const val HEAL_EARLY_EXIT_AFTER = 3
        const val HEAL_BURST_GAP_MS = 500L
        const val HEAL_MAX_ROUNDS = 3
        /** 失联解除需要连续这么多轮（×30s）无嫌疑（出向迟滞,与进入 3 连败对称）。 */
        const val CLEAR_STREAK = 2
        /** recent 客户端内存上限与落盘间隔（1s ticker 计数）。 */
        const val RECENT_MAX = 8
        const val RECENT_PERSIST_TICKS = 30L
    }
}

/** 「手动刷新服务」的状态机：IDLE → RUNNING → DONE_*（UI 提示后 ack 回 IDLE）。 */
enum class ManualResetPhase {
    IDLE, RUNNING,
    /** 重置完成，且至少一个最近客户端探测有响应。 */
    DONE_OK,
    /** 重置完成，但本会话还没见过任何客户端（无从探测）。 */
    DONE_NO_CLIENT,
    /** 重置完成，全部最近客户端探测无响应——陈旧状态大概率在系统 WiFi 层，引导用户开面板。 */
    DONE_LINK_DEAD,
}
