package com.mzstd.hxmyproxy.core.model

/**
 * 用户设置（DataStore 持久化的单一来源）。
 *
 * 安全默认（D5）：认证默认关闭（附未认证警告）；反 SSRF 出口护栏默认开启，
 * 局域网目标默认由客户端直连；允许手机代为访问内网需明确开启。
 * 旧版本的默认允许不作为新开关的主动授权；显式开启后才允许代理局域网目标。
 */
data class ProxySettings(
    val httpEnabled: Boolean = true,
    val socksEnabled: Boolean = true,
    val pacEnabled: Boolean = true,
    val httpPort: Int = 8080,
    val socksPort: Int = 1080,
    val pacPort: Int = 8899,
    val selectedInterfaceIds: Set<String> = emptySet(),
    /**
     * 界面是否展示 IPv6 接口与入口（默认关）。**纯展示开关**：关掉只是不显示，
     * 隐藏的 v6 网段照样进准入、v6 客户端照样能连（见 [com.mzstd.hxmyproxy.core.model.visibleUnderIpv6Pref]）。
     * 默认关的理由是 v6 地址长、难记难抄，而绝大多数场景 v4 入口就够用。
     */
    val showIpv6: Boolean = false,
    /** 出站出口网络：AUTO 跟随系统默认（含 VPN）；否则把 PROXY 出站绑到选定 transport 的网络。 */
    val egressChoice: EgressNetworkChoice = EgressNetworkChoice.AUTO,
    /** 直连(DIRECT)出口。AUTO=以太网/USB→WiFi→蜂窝→fail-closed；其余手动指定。独立于 [egressChoice]。 */
    val directEgressChoice: DirectEgressChoice = DirectEgressChoice.AUTO,
    /** Source IPs whose received requests use the phone's physical DIRECT egress, ahead of domain rules. */
    val directClientIps: Set<String> = emptySet(),
    /**
     * 物理出口优先级(AUTO 挑网 + 降级挑替代路线都按它)。默认与旧硬编码顺序一致,
     * 所以升级上来的用户行为不变。存取都过 [normalizeEgressPriority]。
     */
    val egressPriority: List<DirectEgressChoice> = PHYSICAL_EGRESS_ORDER_DEFAULT,
    /** 是否已确认「蜂窝出口产生移动流量」——首次选蜂窝出口弹确认后置 true，不再打扰。 */
    val cellularEgressConfirmed: Boolean = false,
    /** 备用 DNS（DoH）：系统解析双路全败后经 8.8.8.8/1.1.1.1 的 DoH 端点兜底重试（IP 直连 443）。 */
    val backupDnsEnabled: Boolean = true,
    /** 备用 DNS(DoH)走哪张网。默认跟随「直连出口」——见 [DohEgressChoice] 的说明。 */
    val dohEgressChoice: DohEgressChoice = DohEgressChoice.FOLLOW_DIRECT,
    /** 指定出口连不通时：断开(STRICT，默认) 还是 降级默认路由(DEGRADE)。见 [EgressFallback]。 */
    val egressFallback: EgressFallback = EgressFallback.STRICT,
    val authEnabled: Boolean = false,
    /** 反 SSRF：默认禁止私网出口；用户明确允许后置 false（loopback/链路本地始终禁）。 */
    val blockPrivateLanEgress: Boolean = true,
    val preset: PerformancePreset = PerformancePreset.BALANCED,
    val limits: ConnectionLimits = PerformancePreset.BALANCED.toLimits(),
    val keepPushConnections: Boolean = true,
    val language: AppLanguage = AppLanguage.SYSTEM,
    /** 外观：跟随系统/浅色/深色。 */
    val themeMode: ThemeMode = ThemeMode.SYSTEM,
    /** 被隐藏的顶层 tab（route 集合，仅监控/规则可隐藏；主页/设置在 UI 层强制保留）。 */
    val hiddenTabs: Set<String> = emptySet(),
    // —— 规则分流（Phase 2）——
    /** 规则分流总开关（默认关：保持「全部走代理」的现有行为，用户在规则页主动开启）。 */
    val ruleEngineEnabled: Boolean = false,
    /** 已启用的内置规则组 ID（见 core/rules）；广告组默认不在内（OISD small 默认关）。 */
    val enabledRuleGroups: Set<String> = emptySet(),
    /** IP/域名白名单整体开关；关掉则整组临时失效（域名走默认 PROXY），列表数据保留。 */
    val userDirectEnabled: Boolean = true,
    /** 快速拦截名单整体开关（对称白名单 [userDirectEnabled]）；关掉则 userReject 整组临时失效。 */
    val userRejectEnabled: Boolean = true,
    /** 用户自定义直连白名单（域名后缀；优先级最高，防误杀）。规则页第一模块的快速白名单。 */
    val userDirectRules: List<RuleEntry> = emptyList(),
    /** 用户自定义快速拦截名单（域名/IP/CIDR）；进 userReject 表，优先级次于白名单、高于内置。带启用状态。 */
    val userRejectRules: List<RuleEntry> = emptyList(),
    /** 被切成「拦截」动作的内置 app/服务组 id（规则页两行式：位于拦截行的内置组）。 */
    val rejectedGroups: Set<String> = emptySet(),
    /** 用户自建命名规则集（规则集管理界面创建/编辑）。 */
    val userRuleSets: List<com.mzstd.hxmyproxy.core.rules.UserRuleSet> = emptyList(),
    /** 内置集的用户覆盖版（groupId → 域名列表）；有覆盖则装载用它、不读 assets。可「恢复默认」删除。 */
    val ruleSetOverrides: Map<String, List<String>> = emptyMap(),
    /** per-host 三态覆盖（host → 动作）；最高优先级，误拦救济/手动指定。支持泛域名/IP/CIDR。 */
    val hostOverrides: Map<String, com.mzstd.hxmyproxy.core.rules.RuleAction> = emptyMap(),
    /** Paused overrides remain editable/exportable but never enter the runtime matcher. */
    val disabledHostOverrides: Map<String, com.mzstd.hxmyproxy.core.rules.RuleAction> = emptyMap(),
    /** 自定义规则订阅 URL。 */
    val ruleSubscriptionUrls: Set<String> = emptySet(),
    /**
     * 诊断日志总开关（默认开）。开启时记录运行事件到本地滚动文件（约 10MB 上限，仅本机、不上云），
     * 供「监控 → 错误日志」查看与导出排障；关闭后不再写盘，已有日志保留。
     */
    val logEnabled: Boolean = true,
    val maxConcurrentDnsQueries: Int = DEFAULT_DNS_CONCURRENCY,
) {
    companion object {
        const val DEFAULT_DNS_CONCURRENCY = 12
        val DNS_CONCURRENCY_RANGE = 1..64
    }
}
