package com.frpdock.data

import android.content.Context
import android.util.Log
import com.frpdock.core.AdminApiCompat
import com.frpdock.core.ConfigRenderer
import com.frpdock.core.cert.CertStore
import com.frpdock.core.model.ProxyType
import com.frpdock.core.FrpcAdminClient
import com.frpdock.core.RuntimeState
import com.frpdock.core.model.AppData
import com.frpdock.core.model.ServerProfile
import com.frpdock.core.model.TunnelSpec
import com.frpdock.service.TunnelService
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import java.io.File
import java.util.UUID

/**
 * 配置的唯一写入口。
 *
 * UI 只跟这里打交道：改完先落盘（AppStore），再渲染（ConfigRenderer），最后通知 frpc
 * reload。三步的顺序不能反：先 reload 会读到旧配置，先渲染而落盘失败会让内存与磁盘不一致。
 *
 * 多服务器：每台一份配置、一个工作目录、一个 frpc 进程（它们的生命周期在 TunnelService）。
 */
object TunnelRepository {

    private const val TAG = "FrpDock/Repo"
    private const val ADMIN_BASE_PORT = 7400
    /** frpc webServer 的用户名固定，口令每台不同。 */
    const val ADMIN_USER = "frpdock"
    /** 端口池上限：7400..7431。再多就没有回环端口可分了。 */
    private const val MAX_PROFILES_FOR_ADMIN_PORT = 31

    private val _state = MutableStateFlow(AppData())
    val state: StateFlow<AppData> = _state.asStateFlow()

    private const val DEFAULT_PROFILE_ID = "default"

    @Volatile
    private var filesDir: File? = null

    @Volatile
    private var appContext: Context? = null

    /**
     * 唯一的写事务入口：「读 state → 算新值 → 落盘 → 渲染」整段串行执行。
     *
     * 实现在 [TransactionGate]，是纯 Kotlin、可被 JVM 单测真并发压测的。
     * 旧实现每条写路径各自 `_state.value` 读一次再 persist，两个 UI 协程并发时
     * 后一次会拿旧快照覆盖前一次（典型：连点两个开关，只有一个生效）。
     */
    private val gate = TransactionGate<AppData>(
        read = { _state.value },
        commit = { data -> commitLocked(data) },
    )

    fun init(context: Context) {
        appContext = context.applicationContext
        filesDir = context.filesDir
        AppStore.init(context)
    }

    /**
     * 给缺 `adminPassword` / `adminPort` 的服务器补值（实现见 [AdminPortPlanner]）。
     *
     * `adminPort` 一旦分配就**不再变**——它是 frpc 进程的监听端口，跟着列表顺序漂移会让
     * 「已运行的 frpc」与「App 去轮询的端口」错位（界面上就是状态永远连不上）。
     */
    private fun assignMissing(profiles: List<ServerProfile>): List<ServerProfile> =
        AdminPortPlanner.assign(profiles) { RuntimeState.log(it, error = true) }

    /** 首次启动时给一个空 profile，免得用户面对空白页不知道怎么下手。 */
    private fun seed(data: AppData): AppData {
        val profiles = data.profiles.ifEmpty {
            listOf(ServerProfile(id = DEFAULT_PROFILE_ID, name = "我的 frps", addr = "", token = ""))
        }
        val active = data.activeProfileId?.takeIf { id -> profiles.any { it.id == id } }
            ?: profiles.first().id
        // 老版本配置里没有 adminPassword / adminPort，这里补齐；下次 persist 时随配置一起落盘。
        return data.copy(profiles = assignMissing(profiles), activeProfileId = active)
    }

    suspend fun refresh() {
        val data = try {
            AppStore.load()
        } catch (t: Throwable) {
            RuntimeState.log("读取配置失败：${t.message}", error = true)
            Log.e(TAG, "load failed", t)
            // 读失败时保留内存里的现状，而不是用空配置覆盖——否则后续任何一次 persist 都会把用户数据抹掉。
            _state.value
        }
        val seeded = seed(data)
        _state.value = seeded
        // token 从 secrets.enc 装回来的结果要如实告诉用户：装不回来只有一种原因——
        // 系统密钥被重置（恢复出厂/换机/升级清 key），此时必须重填，而不是拿空 token 去登录
        // 然后报"认证失败"，让人以为服务器挂了。只在启动时提示一次，不每轮刷。
        val noToken = seeded.profiles.filter { it.token.isBlank() }
        if (noToken.isNotEmpty()) {
            RuntimeState.log(
                "这些服务器没有可用的 token，需要重新填写：" +
                    noToken.joinToString("、") { it.name } +
                    "（通常是系统密钥被重置，token 无法解密）",
                error = true,
            )
        }
        // seed 补了 admin 口令/端口（老配置没有这些字段）：立即落盘，保证磁盘上的真源与内存一致。
        if (seeded.profiles != data.profiles) persist(seeded)
    }

    fun workDir(): File = File(requireNotNull(filesDir), "frpc")

    /**
     * 每台服务器一个独立工作目录：`files/frpc/<profileId>/`。
     *
     * 多台服务器是同时跑的（每台一个 frpc 进程），而 frpc 的 `includes` 是按目录 glob 的，
     * 共用目录必然把 A 的片段喂给 B。分开之后这类串台在物理上就不可能发生。
     */
    fun frpcDir(profileId: String): File = File(workDir(), profileId)

    fun proxiesDirOf(profileId: String): File = File(frpcDir(profileId), ConfigRenderer.PROXY_DIR)

    /**
     * 每台服务器一个 admin 端口，**取自持久化的 `profile.adminPort`**。
     *
     * 为什么不再现算：旧实现是 `7400 + profiles.indexOfFirst{...}`，而 `upsertProfile` 用
     * `filterNot{...} + profile` 把刚编辑的那台挪到列表末尾 → 序号变化 → 已跑的 frpc 还听着
     * 旧端口，App 却去新端口轮询，用户看到的是「隧道其实通着，但状态一直连不上」。
     */
    fun adminPortFor(profileId: String): Int {
        val p = _state.value.profiles.firstOrNull { it.id == profileId } ?: return ADMIN_BASE_PORT
        return p.adminPort.takeIf { it > 0 } ?: ADMIN_BASE_PORT
    }

    // ---- 服务器 ----

    suspend fun upsertProfile(profile: ServerProfile) = mutate { data ->
        val existing = data.profiles.firstOrNull { it.id == profile.id }
        val merged = profile.copy(
            adminPassword = profile.adminPassword.ifEmpty { existing?.adminPassword.orEmpty() },
            adminPort = profile.adminPort.takeIf { it > 0 } ?: existing?.adminPort ?: 0,
        )
        val list = assignMissing(data.profiles.filterNot { it.id == merged.id } + merged)
        data.copy(profiles = list)
    }

    suspend fun setActiveProfile(id: String) = mutate { data ->
        if (data.profiles.none { it.id == id }) null
        else if (data.activeProfileId == id) data
        else data.copy(activeProfileId = id)
    }

    /** 新建一台服务器。地址先留空，等用户填。 */
    suspend fun createProfile(name: String = "新服务器"): String {
        val id = UUID.randomUUID().toString()
        mutate { data ->
            val profile = assignMissing(
                data.profiles + ServerProfile(id = id, name = name, addr = "", token = "")
            )
            data.copy(profiles = profile, activeProfileId = id)
        }
        return id
    }

    suspend fun deleteProfile(id: String) = mutate { data ->
        if (data.profiles.size <= 1) {
            RuntimeState.log("至少保留一台服务器", error = true)
            null
        } else {
            val profiles = data.profiles.filterNot { it.id == id }
            val active = data.activeProfileId?.takeIf { aid -> profiles.any { it.id == aid } }
                ?: profiles.first().id
            data.copy(
                profiles = profiles,
                tunnels = data.tunnels.filterNot { it.profileId == id },
                activeProfileId = active,
            )
        }
    }

    // ---- 隧道 ----

    suspend fun upsertTunnel(tunnel: TunnelSpec): Boolean = upsertTunnels(listOf(tunnel))

    /**
     * 批量 upsert：**一次落盘、一次渲染**。
     *
     * 导入三十条隧道时逐条 upsertTunnel 会触发三十次 save + 三十次 renderAll
     * （renderAll 每次都要 deleteRecursively 整个 proxies.d 再重写），手机上肉眼可见地卡。
     * 这里先整体校验代理名唯一，再一次性写。
     *
     * @return true 表示全部写入；false 表示有重名被整体拒绝（不做部分写入）。
     */
    suspend fun upsertTunnels(tunnels: List<TunnelSpec>): Boolean {
        var conflict = false
        val changed = mutate { data ->
            val incomingIds = tunnels.map { it.id }.toSet()
            // 查重键是 (服务器, 代理名)：代理名只要求在同一台 frps 上唯一，
            // 两台不同服务器的隧道同名是合法的（旧实现按纯名字全局查重，会误拒）。
            val incomingProfiles = tunnels.map { it.profileId }.toSet()
            val reserved = data.tunnels
                .filterNot { it.id in incomingIds }
                .filter { it.profileId in incomingProfiles }
                .map { it.profileId to it.name }
                .toMutableSet()
            for (t in tunnels) {
                if (!reserved.add(t.profileId to t.name)) {
                    RuntimeState.log("代理名「${t.name}」在同一台服务器上重复，本次未保存", error = true)
                    conflict = true
                    return@mutate null
                }
            }
            val existingById = data.tunnels.associateBy { it.id }
            val fixed = tunnels.map { t ->
                val ex = existingById[t.id]
                when {
                    // 打开 TLS 终结但还没分配端口时，自动挑一个空闲的。
                    t.tlsTerminate && t.tlsPort == null ->
                        t.copy(tlsPort = allocateTlsPort(data.tunnels + tunnels))
                    else -> t
                }
            }
            data.copy(tunnels = data.tunnels.filterNot { it.id in incomingIds } + fixed)
        }
        return !conflict && changed
    }

    /** TLS 终结器的本地端口池：20001 起，跳过已被占用的。 */
    fun allocateTlsPort(existing: List<TunnelSpec> = _state.value.tunnels): Int {
        val used = existing.mapNotNull { it.tlsPort }.toMutableSet()
        var p = 20001
        while (p in used) p++
        return p
    }

    /** frpc 需要证书文件的绝对路径；这里把证书库里的条目解密落到 run/certs。 */
    fun certRunDir(): File = File(workDir(), "run/certs")

    /**
     * 哪几条隧道在用这张证书。
     *
     * 删除证书前必须问这个：删掉之后引用它的隧道不会报错，只会
     * 「TLS 终结器起不来 / https2http 插件读不到 crtPath」，
     * 在界面上表现为一条永远不亮的隧道——用户很难把两件事联系起来。
     */
    fun tunnelsUsingCert(certId: String): List<TunnelSpec> =
        _state.value.tunnels.filter { it.certId == certId }

    suspend fun deleteTunnel(id: String) = mutate { data ->
        if (data.tunnels.none { it.id == id }) null
        else data.copy(tunnels = data.tunnels.filterNot { it.id == id })
    }

    suspend fun setEnabled(id: String, enabled: Boolean) = mutate { data ->
        if (data.tunnels.none { it.id == id }) null
        else data.copy(
            tunnels = data.tunnels.map { if (it.id == id) it.copy(enabled = enabled) else it }
        )
    }

    /**
     * 开关一条隧道，并**立刻让 frpc 重读配置**。
     *
     * 这是最容易漏的一步：只改内存与磁盘时，frps 上那个端口仍然开着（实测关了开关后
     * 公网端口继续可用 56 秒，直到手动 reload 才消失）。所以开关路径必须自己 reload，
     * 不能指望别处。
     *
     * @return true = 配置已保存且 frpc 已接受；false = 保存或 reload 失败（调用方要把
     *         「没生效」告诉用户，而不是让开关停在成功态）。
     */
    suspend fun setEnabledAndApply(id: String, enabled: Boolean): Boolean {
        val profileId = _state.value.tunnels.firstOrNull { it.id == id }?.profileId
        if (!setEnabled(id, enabled)) return false
        val ok = reloadProfile(profileId)
        if (!ok) {
            // reload 被拒 = 配置没生效。把开关退回原状态，否则界面显示"已关"，而 frps 上端口
            // 还开着——用户以为关掉了。退回后由调用方提示失败原因。
            setEnabled(id, !enabled)
        }
        return ok
    }

    suspend fun undo(): Boolean {
        val data = AppStore.undoLastSave() ?: return false
        // 走 persist 而不是直接改内存：它负责重新渲染并在公共参数变化时重启 frpc，
        // 直接赋值会让磁盘上的配置与运行中的 frpc 不一致。
        persist(data)
        // 撤销多半是"把刚删掉的隧道找回来"或"把刚改的端口改回去"——这两件事只改代理层，
        // 上面那次 persist 不会重启进程，必须显式 reload，否则运行中的 frpc 还是旧的一套
        // （界面已经回到撤销后的状态，等于又造出一个"看到的 ≠ 跑着的"）。
        reloadRunning()
        return true
    }

    /**
     * 用一份备份整份替换当前配置（恢复备份）。
     *
     * 与 [undo] 的区别：撤销是"回到上一次保存前"，这里是"换成另一台手机/另一天的配置"，
     * 所以不仅要落盘，还要 reload——否则运行中的 frpc 仍是旧的代理集合，
     * 界面显示新配置、公网跑旧配置。
     */
    suspend fun restoreBackup(data: AppData): Boolean {
        if (!AppStore.isWritable(data)) return false
        persist(data)
        reloadRunning()
        return true
    }

    fun newTunnel(profileId: String): TunnelSpec = TunnelSpec(
        id = UUID.randomUUID().toString(),
        name = "tunnel-${(1000..9999).random()}",
        profileId = profileId,
    )

    // ---- 持久化 + 渲染 ----

    /**
     * 唯一的写事务入口：整段「读 state → 算新值 → 落盘 → 渲染」串行执行。
     *
     * @param block 返回 null 表示「放弃本次修改」（校验失败/无此对象），此时不落盘不渲染。
     */
    /** 唯一的写事务入口，实现见 [gate]。 */
    private suspend fun mutate(block: (AppData) -> AppData?): Boolean = gate.run(block)

    private suspend fun persist(data: AppData) = gate.commitDirect(data)

    private suspend fun commitLocked(data: AppData) {
        val before = commonKey(_state.value)
        AppStore.save(data)
        _state.value = data
        renderAll()
        // 公共参数（serverAddr/token/tls/tcpMux/admin 端口）frpc 不支持热改——reload 只重读代理。
        // 所以主配置一变、且有进程在跑，就必须换进程，否则界面显示的和实际连的不是一个。
        // 但只换「真的变了」那几台：以前是全量重启，改 A 的 token 会让 B 上的隧道也断一次。
        val after = commonKey(data)
        val changed = LinkedHashSet<String>()
        for ((id, text) in after) if (before[id] != text) changed += id
        // 被删掉的服务器也要换进程：它的 frpc 还活着，不重启就变成一个"界面上没有、
        // 但仍在对外提供服务"的进程。
        for (id in before.keys - after.keys) changed += id
        if (changed.isNotEmpty() && TunnelService.frpcRunning) {
            val ctx = appContext
            if (ctx != null) {
                TunnelService.restartProfiles(ctx, changed, reason = "config_changed")
            }
        }
    }

    /** 每台服务器的公共配置文本，按 profileId 索引。端口必须用真实分配值。 */
    private fun commonKey(data: AppData): Map<String, String> =
        data.profiles.associate { p ->
            // 必须带上真实的 admin 端口：漏传时这里按默认 7400 渲染，改过端口的服务器
            // 就被误判成「公共参数没变」，于是不会重启，frpc 继续监听旧端口。
            val port = p.adminPort.takeIf { it > 0 } ?: ADMIN_BASE_PORT
            p.id to ConfigRenderer.renderCommon(p, adminPort = port)
        }

    /**
     * 把所有服务器渲染到各自的目录。返回 profileId -> 启用的隧道数量。
     *
     * 停用的隧道写成 `.toml.disabled`：glob 只匹配 `*.toml`，
     * 所以留个后缀既能被忽略，又能让人在文件管理器里看见「它还在」。
     */
    /** 渲染与落库互斥：renderAll 会替换整个 proxies.d，与 persist() 并发执行会留下半截 TOML
     *  或把整目录清空（frpc reload 后零代理）。 */
    private val ioLock = Any()

    fun renderAll(): Map<String, Int> = synchronized(ioLock) { renderAllLocked() }

    private fun renderAllLocked(): Map<String, Int> {
        val data = _state.value
        val out = LinkedHashMap<String, Int>()
        val runDir = certRunDir().apply { mkdirs() }
        // run/certs 里是解密后的明文私钥：只保留仍被某条启用 HTTPS 隧道引用的，其余立刻删（审计：证书删了/隧道停了明文还在）
        val referenced = data.tunnels.filter { it.enabled && it.type == ProxyType.HTTPS }
            .mapNotNull { it.certId?.takeIf { c -> c.isNotBlank() } }.toSet()
        runDir.listFiles()?.forEach { f -> if (f.isFile && f.name.substringBeforeLast('.', "") !in referenced) f.delete() }

        // 旧版本把配置直接写在 files/frpc/ 下；升级后清掉，免得 frpc 在某些路径下读到两份
        File(workDir(), ConfigRenderer.MAIN_CONFIG).delete()
        File(workDir(), "proxies.d").deleteRecursively()

        for (profile in data.profiles) {
            val mine = data.tunnels.filter { it.profileId == profile.id }
            val dir = frpcDir(profile.id).apply { mkdirs() }

            // 方案 A（https2http 插件）需要证书落成文件；先解出来再用。
            val certPaths = HashMap<String, Pair<String, String>>()
            for (t in mine.filter { it.enabled }) {
                val cid = t.certId?.takeIf { it.isNotBlank() } ?: continue
                if (t.type != ProxyType.HTTPS) continue
                if (certPaths.containsKey(cid)) continue
                CertStore.materialize(cid, runDir)?.let { (crt, key) ->
                    certPaths[cid] = crt.absolutePath to key.absolutePath
                } ?: RuntimeState.log("证书 $cid 打不开，隧道「${t.name}」会被跳过", error = true)
            }

            if (profile.addr.isBlank()) {
                Log.w(TAG, "服务器 ${profile.id} 没填地址，跳过渲染")
                // 地址被清空的服务器也要清掉它遗留的片段，否则旧的 proxies.d 一直留着，
                // frpc 一旦被重新拉起就读到"幽灵隧道"。
                clearProxyDir(profile.id)
                continue
            }
            File(dir, ConfigRenderer.MAIN_CONFIG).writeText(
                ConfigRenderer.renderCommon(profile, adminPort = adminPortFor(profile.id))
            )

            var written = 0
            // 先把这一台要写的文件全部在内存里算好（内容与文件名），再一次性替换目录。
            val files = LinkedHashMap<String, String>()
            for (t in mine) {
                val body = ConfigRenderer.renderTunnel(t) { id -> certPaths[id] }
                val name = ConfigRenderer.proxyFileName(t)
                if (body == null) {
                    // 停用/被跳过：留一个 .disabled 占位（glob 不匹配），让人看得见它还在。
                    files["$name.disabled"] = "# 已停用或被跳过：${t.name}\n"
                    continue
                }
                files[name] = body
                written++
            }
            replaceProxyDir(profile.id, files)
            out[profile.id] = written
        }

        // 已被删除的服务器，它留下的目录也清掉。
        workDir().listFiles()?.forEach { f ->
            if (f.isDirectory && f.name != "run" && data.profiles.none { it.id == f.name }) {
                runCatching { f.deleteRecursively() }
            }
        }

        Log.i(TAG, "rendered ${out.values.sum()} proxy file(s) across ${out.size} server(s)")
        return out
    }

    /**
     * 原子替换一台服务器的片段目录：新内容先写进 `proxies.d.new`，写完再换名。
     *
     * 直接 deleteRecursively + 逐个 writeText 有个窗口期：frpc 恰好在这时 reload 会读到
     * 半个目录（只剩前两条），表现为「reload 之后只剩部分代理」。换名是同一文件系统内的
     * 原子操作（ext4/f2fs 上是 rename(2)），frpc 要么看到旧目录要么看到新目录。
     */
    private fun replaceProxyDir(profileId: String, files: Map<String, String>) {
        val base = frpcDir(profileId).apply { mkdirs() }
        val staging = File(base, "${ConfigRenderer.PROXY_DIR}.new")
        val target = File(base, ConfigRenderer.PROXY_DIR)
        val old = File(base, "${ConfigRenderer.PROXY_DIR}.old")
        staging.deleteRecursively().also { staging.mkdirs() }
        files.forEach { (name, body) -> File(staging, name).writeText(body) }
        old.deleteRecursively()
        if (target.exists()) target.renameTo(old)
        if (!staging.renameTo(target)) {
            // 换名失败（极少见：目录被占/权限）：退回直接写，宁可有窗口期也不能没有配置。
            Log.w(TAG, "片段目录换名失败，回退为直接写入（profile=${profileId.take(8)}）")
            target.deleteRecursively()
            target.mkdirs()
            files.forEach { (name, body) -> File(target, name).writeText(body) }
        }
        old.deleteRecursively()
    }

    private fun clearProxyDir(profileId: String) {
        runCatching { File(frpcDir(profileId), ConfigRenderer.PROXY_DIR).deleteRecursively() }
        runCatching { File(frpcDir(profileId), "${ConfigRenderer.PROXY_DIR}.new").deleteRecursively() }
        runCatching { File(frpcDir(profileId), "${ConfigRenderer.PROXY_DIR}.old").deleteRecursively() }
    }

    /** 让所有运行中的 frpc 重读配置（每台一个 admin 端口）。 */
    suspend fun reloadRunning(): Boolean = withContext(Dispatchers.IO) {
        reloadProfiles(_state.value.profiles)
    }

    /**
     * 只让某一台服务器 reload。开关隧道属于「只动这一台」，没必要去碰别的服务器
     * （别的 frpc 若正忙，reloadRunning 会等它们的超时，开关看起来就"卡"）。
     */
    suspend fun reloadProfile(profileId: String?): Boolean = withContext(Dispatchers.IO) {
        val target = _state.value.profiles.filter { profileId == null || it.id == profileId }
        reloadProfiles(target)
    }

    private fun reloadProfiles(profiles: List<ServerProfile>): Boolean {
        var ok = true
        var touched = 0
        for (p in profiles) {
            val client = FrpcAdminClient(
                port = p.adminPort.takeIf { it > 0 } ?: ADMIN_BASE_PORT,
                user = ADMIN_USER,
                password = p.adminPassword.ifEmpty { null },
            )
            // 这台没在跑（没端口、或进程没起）：不需要 reload，也不算失败。
            if (!client.isAlive()) continue
            touched++
            when (val r = client.reload()) {
                is AdminApiCompat.ReloadResult.Success -> Unit
                is AdminApiCompat.ReloadResult.Failure -> {
                    ok = false
                    RuntimeState.log("reload 失败（${p.name}）：${r.message}", error = true)
                }
            }
        }
        if (touched == 0) Log.i(TAG, "reload: 没有运行中的 frpc，跳过")
        // reload 只让 frpc 重读代理片段；TLS 终结器（本进程里的 TlsTerminator）不在 frpc 里，
        // 改本地端口 / 换证书时它必须自己重建。不进这一步就是「片段指向新端口、终结器仍听旧端口」。
        if (touched > 0) appContext?.let { TunnelService.reconcileTerminators(it) }
        return ok
    }
}
