package com.frpdock.import

import com.frpdock.core.ConfigRenderer
import com.frpdock.core.RuntimeState
import com.frpdock.core.model.AppData
import com.frpdock.core.model.ProxyType
import com.frpdock.core.model.ServerProfile
import com.frpdock.core.model.TunnelSpec
import com.frpdock.data.TunnelRepository
import java.util.UUID

/**
 * 把 [ImportDraft] 落成「这次导入会改成什么样」的计划，再执行。
 *
 * 为什么分成计划与执行两步：导入是不可撤销的高风险操作（用户可能一口气贴 30 条），
 * 必须先让他看见每一条的去向（新增/覆盖/跳过）再动手。这也是设计稿 §6.3 的要求：
 * 「保存」与「生效」是两个失败面，UI 必须区分。
 */
enum class ImportDecision { ADD, OVERWRITE, SKIP }

data class PlannedTunnel(
    val draft: DraftTunnel,
    val decision: ImportDecision,
    /** 覆盖时指向已有隧道，用于沿用 id（否则会变成"删一条加一条"）。 */
    val existing: TunnelSpec? = null,
    /** 冲突或类型不支持时为 false，且 decision 已被强制改成 SKIP。 */
    val selectable: Boolean = true,
    val note: String? = null,
)

data class ImportPlan(
    val profile: ServerProfile,
    val profileIsNew: Boolean,
    val items: List<PlannedTunnel>,
    val warnings: List<String>,
) {
    val applicable: List<PlannedTunnel> get() = items.filter { it.decision != ImportDecision.SKIP }
    val addCount: Int get() = items.count { it.decision == ImportDecision.ADD }
    val overwriteCount: Int get() = items.count { it.decision == ImportDecision.OVERWRITE }
    val skipCount: Int get() = items.count { it.decision == ImportDecision.SKIP }
}

data class ImportResult(
    val profileName: String,
    val added: Int,
    val overwritten: Int,
    val skipped: Int,
    val failures: List<String>,
) {
    val ok: Boolean get() = failures.isEmpty()
    fun summary(): String = buildString {
        append("已导入到「$profileName」：新增 $added")
        if (overwritten > 0) append("，覆盖 $overwritten")
        if (skipped > 0) append("，跳过 $skipped")
        if (failures.isNotEmpty()) append("；${failures.size} 条失败")
    }
}

object ImportPlanner {

    /**
     * 生成导入计划。
     *
     * 冲突规则按 frps 的真实语义来（设计稿 §6.2 修正）：代理名与域名在
     * **整个 frps 上唯一**，不是"每个 profile 内唯一"，所以判定要跨 profile。
     */
    fun plan(draft: ImportDraft, data: AppData, profileName: String = ""): ImportPlan {
        val addr = draft.profile.addr?.trim().orEmpty()
        if (addr.isEmpty()) throw ImportException("这份配置里没有服务器地址（serverAddr / server_addr）")

        val warnings = draft.warnings.toMutableList()

        val existingProfile = data.profiles.firstOrNull { it.addr == addr && it.port == draft.profile.port }
        // 已有服务器时必须真的合并：旧代码复用了整个旧对象，却仍然提示"token 会更新"，
        // 于是 frps 换 token 的用户按提示导入后依旧用旧 token 认证失败，排查方向被完全带偏。
        val profile = existingProfile?.copy(
            token = draft.profile.token?.takeIf { it.isNotBlank() } ?: existingProfile.token,
            useTls = draft.profile.tls,
            tcpMux = draft.profile.tcpMux,
            user = draft.profile.user?.takeIf { it.isNotBlank() } ?: existingProfile.user,
            dnsServer = draft.profile.dnsServer?.takeIf { it.isNotBlank() } ?: existingProfile.dnsServer,
            protocol = draft.profile.protocol?.takeIf { it.isNotBlank() } ?: existingProfile.protocol,
            poolCount = draft.profile.poolCount ?: existingProfile.poolCount,
            disableCustomTLSFirstByte = draft.profile.disableCustomTLSFirstByte
                ?: existingProfile.disableCustomTLSFirstByte,
            // 本次导入没带未知键时保留服务器上原有的，避免「再导入一份别的配置」把旧 extras 清空。
            extras = if (draft.profile.extras.isEmpty()) existingProfile.extras else draft.profile.extras,
        ) ?: ServerProfile(
            id = UUID.randomUUID().toString(),
            name = profileName.ifBlank { draft.profile.name.ifBlank { addr } },
            addr = addr,
            port = draft.profile.port,
            token = draft.profile.token.orEmpty(),
            useTls = draft.profile.tls,
            tcpMux = draft.profile.tcpMux,
            user = draft.profile.user.orEmpty(),
            dnsServer = draft.profile.dnsServer.orEmpty(),
            protocol = draft.profile.protocol?.takeIf { it.isNotBlank() } ?: "tcp",
            poolCount = draft.profile.poolCount ?: 0,
            disableCustomTLSFirstByte = draft.profile.disableCustomTLSFirstByte,
            extras = draft.profile.extras,
        )
        if (existingProfile != null && !draft.profile.token.isNullOrBlank() &&
            draft.profile.token != existingProfile.token
        ) {
            warnings += "服务器已存在，token 会更新为本次配置里的值"
        }
        if (draft.unknownTopLevel.isNotEmpty()) {
            warnings += "有 ${draft.unknownTopLevel.size} 个键本 App 不识别，会原样保留并写回配置：" +
                draft.unknownTopLevel.take(5).joinToString("、") +
                if (draft.unknownTopLevel.size > 5) " 等" else ""
        }

        // 唯一性是**按 frps 实例**算的：代理名与域名只要求在同一台 frps 上唯一，
        // 两台不同服务器的隧道完全可以同名（旧实现拿全局表查重，会把合法导入判成冲突，
        // 而且运行层的 upsertTunnels 也按全局查重 → 两边一起错）。
        val sameServerProfileIds = data.profiles
            .filter { it.addr == addr && it.port == draft.profile.port }
            .map { it.id }
            .toSet() + profile.id

        // 域名占用表：域名 → 占用它的隧道名（只统计同一台 frps 上的）
        val domainOwner = mutableMapOf<String, String>()
        data.tunnels.filter { it.profileId in sameServerProfileIds }
            .forEach { t -> t.customDomains.forEach { d -> domainOwner[d.lowercase()] = t.name } }

        val items = draft.tunnels.map { d ->
            val sameName = data.tunnels
                .firstOrNull { it.name == d.name && it.profileId in sameServerProfileIds }

            when {
                !d.supported -> PlannedTunnel(
                    draft = d,
                    decision = ImportDecision.SKIP,
                    selectable = false,
                    note = "类型 ${d.type} 暂不支持",
                )

                d.issues.isNotEmpty() -> PlannedTunnel(
                    draft = d,
                    decision = ImportDecision.SKIP,
                    selectable = false,
                    note = d.issues.first(),
                )

                // 本 App 自己的监听端口不能当隧道目标：把 127.0.0.1:7400 发布出去
                // 等于把无鉴权的 frpc admin API 挂到公网（可读全部代理、可 /api/reload）。
                isReservedLocalPort(d.localPort) -> PlannedTunnel(
                    draft = d,
                    decision = ImportDecision.SKIP,
                    selectable = false,
                    note = "本地端口 ${d.localPort} 是 FrpDock 自己占用的（frpc 管理口 7400+ / TLS 终结器 20001+），不能作为穿透目标",
                )

                sameName != null && sameName.profileId == profile.id -> {
                    // 覆盖：旧隧道放弃自己的域名，新草稿的域名登记到它名下（否则后续条目会被一个即将消失的名字挡住）
                    sameName.customDomains.forEach { dom -> if (domainOwner[dom.lowercase()] == sameName.name) domainOwner.remove(dom.lowercase()) }
                    val clash = d.domains.firstOrNull { domain -> domain.lowercase() in domainOwner && domainOwner[domain.lowercase()] != d.name }
                    if (clash != null) PlannedTunnel(
                        draft = d,
                        decision = ImportDecision.SKIP,
                        selectable = false,
                        note = "域名 $clash 已被「${domainOwner[clash.lowercase()]}」占用",
                    ) else {
                        d.domains.forEach { domainOwner[it.lowercase()] = d.name }
                        PlannedTunnel(
                            draft = d,
                            decision = ImportDecision.OVERWRITE,
                            existing = sameName,
                            note = "同名隧道已存在，将覆盖它的设置",
                        )
                    }
                }

                sameName != null -> PlannedTunnel(
                    draft = d,
                    decision = ImportDecision.SKIP,
                    selectable = false,
                    note = "名字被同一台 frps 上的另一份配置「${sameName.name}」占用（同一台服务器要求全局唯一）",
                )

                else -> {
                    val clash = d.domains.firstOrNull { domain ->
                        domain.lowercase() in domainOwner && domainOwner[domain.lowercase()] != d.name
                    }
                    if (clash != null) {
                        PlannedTunnel(
                            draft = d,
                            decision = ImportDecision.SKIP,
                            selectable = false,
                            note = "域名 $clash 已被「${domainOwner[clash.lowercase()]}」占用",
                        )
                    } else {
                        d.domains.forEach { domainOwner[it.lowercase()] = d.name }
                        PlannedTunnel(draft = d, decision = ImportDecision.ADD)
                    }
                }
            }
        }

        return ImportPlan(
            profile = profile,
            profileIsNew = existingProfile == null,
            items = items,
            warnings = warnings,
        )
    }

    /**
     * 执行导入。**一次落盘、一次渲染**。
     *
     * 旧实现逐条 `upsertTunnel`：导入 30 条就触发 30 次 `AppStore.save`（每次写文件 +
     * 双备份）与 30 次 `renderAll`（每次递归删 proxies.d 再重写），中端机上肉眼可见地卡，
     * 而且中途失败会留下"导入了一半"的状态。现在先把要写的一条批处理成一个列表，
     * 交给 `upsertTunnels` 一次写完——它内部会整体查重，重名则整体拒绝、不做部分写入。
     *
     * 不在这里 reload：调用方（导入页）在拿到结果后统一 reload 一次。
     */
    suspend fun apply(plan: ImportPlan, selected: Set<String>): ImportResult {
        val failures = mutableListOf<String>()

        // profile：已存在就更新 token/TLS（用户可能刚换了 token）
        val current = plan.profile
        TunnelRepository.upsertProfile(current)
        if (plan.profileIsNew) TunnelRepository.setActiveProfile(current.id)

        var overwritten = 0
        val selectedItems = pendingOf(plan, selected)
        val skipped = plan.items.size - selectedItems.size
        val pending = selectedItems.map { it.spec }
        val kinds = selectedItems.map { it.decision }

        var added = 0
        if (pending.isNotEmpty()) {
            if (TunnelRepository.upsertTunnels(pending)) {
                kinds.forEach { k -> if (k == ImportDecision.OVERWRITE) overwritten++ else added++ }
            } else {
                // 批量被整体拒绝（典型：代理名与现有条目重名）。逐条重试一次，把真正失败
                // 的那几条挑出来告诉用户，其余照常导入——比"全部失败"更有用。
                pending.forEachIndexed { i, spec ->
                    val ok = TunnelRepository.upsertTunnel(spec)
                    if (!ok) {
                        failures += "${spec.name}：${RuntimeState.runtimeOf(current.id).lastError ?: "保存失败"}"
                    } else if (kinds[i] == ImportDecision.OVERWRITE) {
                        overwritten++
                    } else {
                        added++
                    }
                }
            }
        }

        val result = ImportResult(current.name, added, overwritten, skipped, failures)
        RuntimeState.log(result.summary(), error = failures.isNotEmpty())
        return result
    }

    /**
     * 保留端口段：frpc 的 admin API（7400 起，每台服务器一个）与本地 TLS 终结器（20001 起）。
     * 这些端口上跑的是**本 App 自己的**、且没有鉴权的服务。
     */
    private fun isReservedLocalPort(port: Int?): Boolean {
        val x = port ?: return false
        return x in ConfigRenderer.ADMIN_PORT..(ConfigRenderer.ADMIN_PORT + 31) ||
            x in 20001..20100
    }

    /** 会真正写进库的一条（草稿 + 它的决策）。 */
    internal data class SelectedTunnel(val spec: TunnelSpec, val decision: ImportDecision)

    /**
     * 从计划里挑出「这次真会写库」的条目。
     *
     * 抽成纯函数是为了能断言：一份半合法的配置里，坏的那几条被跳过、好的那几条照常入库。
     * 这条链最容易被"一刀切"式改动破坏（比如某次重构让每条 SKIP 都抛异常，
     * 结果用户导 20 条有 1 条类型不支持就整份失败）。
     */
    internal fun pendingOf(plan: ImportPlan, selected: Set<String>): List<SelectedTunnel> =
        plan.items
            .filter { it.decision != ImportDecision.SKIP && it.draft.name in selected }
            .map { SelectedTunnel(toSpec(it, profileId = plan.profile.id), it.decision) }

    private fun toSpec(item: PlannedTunnel, profileId: String): TunnelSpec {
        val d = item.draft
        return TunnelSpec(
            id = item.existing?.id ?: UUID.randomUUID().toString(),
            name = d.name,
            profileId = profileId,
            type = when (d.type) {
                "udp" -> ProxyType.UDP
                "http" -> ProxyType.HTTP
                "https" -> ProxyType.HTTPS
                else -> ProxyType.TCP
            },
            localIp = d.localIp,
            localPort = d.localPort ?: 0,
            remotePort = d.remotePort,
            customDomains = d.domains,
            subdomain = d.subdomain,
            crtPath = d.crtPath,
            keyPath = d.keyPath,
            useEncryption = d.useEncryption,
            useCompression = d.useCompression,
            // 覆盖导入时保留用户手工停用的状态：否则一次同名导入就会把
            // 用户特意关掉的隧道重新发布到公网。
            enabled = item.existing?.enabled ?: true,
            // 覆盖导入时保留 TLS 终结设置：这些是用户在编辑页手工配的，导入草稿里没有
            // 对应字段，不保留就会被静默清空（表现为"改天重新导入一次，HTTPS 就不通了"）。
            tlsTerminate = item.existing?.tlsTerminate ?: false,
            tlsPort = item.existing?.tlsPort,
            certId = item.existing?.certId,
            // 导入时本 App 不认识的代理级键（plugin / metadatas / healthCheck …）原样带走，
            // 渲染时按 TOML 字面量写回去。覆盖导入时若新配置没带 extras，保留旧值：
            // 用户往往只是改个端口，不该顺手把别处配的 healthCheck 抹掉。
            extras = if (d.extras.isEmpty()) item.existing?.extras.orEmpty() else d.extras,
        )
    }
}