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
    private const val MAX_PROFILES_FOR_ADMIN_PORT = 31

    private val _state = MutableStateFlow(AppData())
    val state: StateFlow<AppData> = _state.asStateFlow()

    private const val DEFAULT_PROFILE_ID = "default"

    @Volatile
    private var filesDir: File? = null

    @Volatile
    private var appContext: Context? = null

    fun init(context: Context) {
        appContext = context.applicationContext
        filesDir = context.filesDir
        AppStore.init(context)
    }

    /** 首次启动时给一个空 profile，免得用户面对空白页不知道怎么下手。 */
    private fun seed(data: AppData): AppData {
        val profiles = data.profiles.ifEmpty {
            listOf(ServerProfile(id = DEFAULT_PROFILE_ID, name = "我的 frps", addr = "", token = ""))
        }
        val active = data.activeProfileId?.takeIf { id -> profiles.any { it.id == id } }
            ?: profiles.first().id
        // 老版本配置里没有 adminPassword，这里补上；下次 persist 时随配置一起落盘。
        val withPw = profiles.map { it.withAdminPassword() }
        return data.copy(profiles = withPw, activeProfileId = active)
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
        // seed 补了 admin 口令（老配置没有这个字段）：立即落盘，保证磁盘上的真源与内存一致。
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
     * 每台服务器一个 admin 端口：7400 + 序号。
     *
     * 端口在 frpc 启动时固定；用户重排服务器后，已运行的 frpc 仍监听旧端口，直到下次重启。
     * 超过 31 台时退回 7400 并打日志（可能与其他服务器冲突）。
     */
    fun adminPortFor(profileId: String): Int {
        val idx = _state.value.profiles.indexOfFirst { it.id == profileId }.let { if (it < 0) 0 else it }
        if (idx > MAX_PROFILES_FOR_ADMIN_PORT) {
            RuntimeState.log("admin 端口超出范围（profile=${profileId.take(8)}），退回 $ADMIN_BASE_PORT，可能与其他服务器冲突")
            return ADMIN_BASE_PORT
        }
        return ADMIN_BASE_PORT + idx
    }

    /** upsert 时补齐 admin 口令（只在为空时生成，不改已有值）。 */
    private fun ServerProfile.withAdminPassword(): ServerProfile =
        if (adminPassword.isNotEmpty()) this else copy(adminPassword = generateAdminPassword())

    /** 24 字节随机数 → 32 字符 base64url。回环上任何 App 都能连 admin 端口，口令必须不可猜。 */
    private fun generateAdminPassword(): String {
        val b = ByteArray(24)
        java.security.SecureRandom().nextBytes(b)
        return java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(b)
    }

    // ---- 服务器 ----

    suspend fun upsertProfile(profile: ServerProfile) {
        val data = _state.value
        val list = data.profiles.filterNot { it.id == profile.id } + profile.withAdminPassword()
        persist(data.copy(profiles = list))
    }

    suspend fun setActiveProfile(id: String) {
        val data = _state.value
        if (data.profiles.none { it.id == id }) return
        persist(data.copy(activeProfileId = id))
    }

    /** 新建一台服务器。地址先留空，等用户填。 */
    suspend fun createProfile(name: String = "新服务器"): String {
        val data = _state.value
        val id = UUID.randomUUID().toString()
        val profile = ServerProfile(id = id, name = name, addr = "", token = "")
        persist(data.copy(profiles = data.profiles + profile, activeProfileId = id))
        return id
    }

    suspend fun deleteProfile(id: String) {
        val data = _state.value
        if (data.profiles.size <= 1) {
            RuntimeState.log("至少保留一台服务器", error = true)
            return
        }
        val profiles = data.profiles.filterNot { it.id == id }
        val active = data.activeProfileId?.takeIf { aid -> profiles.any { it.id == aid } }
            ?: profiles.first().id
        persist(
            data.copy(
                profiles = profiles,
                tunnels = data.tunnels.filterNot { it.profileId == id },
                activeProfileId = active,
            )
        )
    }

    // ---- 隧道 ----

    suspend fun upsertTunnel(tunnel: TunnelSpec): Boolean {
        val data = _state.value
        if (data.tunnels.any { it.id != tunnel.id && it.name == tunnel.name }) {
            RuntimeState.log("代理名「${tunnel.name}」已被另一条隧道占用（frps 要求全局唯一）", error = true)
            return false
        }
        // 打开 TLS 终结但还没分配端口时，自动挑一个空闲的。
        val fixed = if (tunnel.tlsTerminate && tunnel.tlsPort == null) {
            tunnel.copy(tlsPort = allocateTlsPort(data.tunnels))
        } else tunnel
        val list = data.tunnels.filterNot { it.id == fixed.id } + fixed
        persist(data.copy(tunnels = list))
        return true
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

    suspend fun deleteTunnel(id: String) {
        val data = _state.value
        persist(data.copy(tunnels = data.tunnels.filterNot { it.id == id }))
    }

    suspend fun setEnabled(id: String, enabled: Boolean) {
        val data = _state.value
        val list = data.tunnels.map { if (it.id == id) it.copy(enabled = enabled) else it }
        persist(data.copy(tunnels = list))
    }

    suspend fun undo(): Boolean {
        val data = AppStore.undoLastSave() ?: return false
        // 走 persist 而不是直接改内存：它负责重新渲染并在公共参数变化时重启 frpc，
        // 直接赋值会让磁盘上的配置与运行中的 frpc 不一致。
        persist(data)
        return true
    }

    fun newTunnel(profileId: String): TunnelSpec = TunnelSpec(
        id = UUID.randomUUID().toString(),
        name = "tunnel-${(1000..9999).random()}",
        profileId = profileId,
    )

    // ---- 持久化 + 渲染 ----

    private suspend fun persist(data: AppData) {
        val before = commonTextOf(_state.value)
        AppStore.save(data)
        _state.value = data
        renderAll()
        // 公共参数（serverAddr/token/tls/tcpMux）frpc 不支持热改——reload 只重读代理。
        // 所以主配置一变、且有进程在跑，就必须换进程，否则界面显示的和实际连的不是一个。
        if (before != commonTextOf(data) && TunnelService.frpcRunning) {
            val ctx = appContext
            if (ctx != null) {
                RuntimeState.log("服务器参数变化，重启 frpc 进程")
                TunnelService.restart(ctx, reason = "config_changed")
            }
        }
    }

    private fun commonTextOf(data: AppData): String =
        data.profiles.sortedBy { it.id }.joinToString("\u0000") { ConfigRenderer.renderCommon(it) }

    /**
     * 把所有服务器渲染到各自的目录。返回 profileId -> 启用的隧道数量。
     *
     * 停用的隧道写成 `.toml.disabled`：glob 只匹配 `*.toml`，
     * 所以留个后缀既能被忽略，又能让人在文件管理器里看见「它还在」。
     */
    /** 渲染与落库互斥：renderAll 会 deleteRecursively(proxies.d) 再逐条写，
     *  与 persist() 并发执行会留下半截 TOML 或把整目录清空（frpc reload 后零代理）。 */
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
            val proxies = proxiesDirOf(profile.id).apply { mkdirs() }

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
                continue
            }
            File(dir, ConfigRenderer.MAIN_CONFIG).writeText(
                ConfigRenderer.renderCommon(profile, adminPort = adminPortFor(profile.id))
            )

            var written = 0
            val keep = mutableSetOf<String>()
            for (t in mine) {
                val body = ConfigRenderer.renderTunnel(t) { id -> certPaths[id] }
                val name = ConfigRenderer.proxyFileName(t)
                val enabledFile = File(proxies, name)
                val disabledFile = File(proxies, "$name.disabled")

                if (body == null) {
                    enabledFile.delete()
                    disabledFile.writeText("# 已停用或被跳过：${t.name}\n")
                    keep += disabledFile.name
                    continue
                }

                enabledFile.writeText(body)
                disabledFile.delete()
                keep += name
                written++
            }

            // 清掉已经不存在的隧道留下的残片。
            proxies.listFiles()?.forEach { f ->
                if (f.name !in keep && (f.name.endsWith(".toml") || f.name.endsWith(".toml.disabled"))) {
                    f.delete()
                }
            }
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

    /** 让所有运行中的 frpc 重读配置（每台一个 admin 端口）。 */
    suspend fun reloadRunning(): Boolean = withContext(Dispatchers.IO) {
        var any = false
        for (p in _state.value.profiles) {
            val client = FrpcAdminClient(port = adminPortFor(p.id), user = ADMIN_USER, password = p.adminPassword.ifEmpty { null })
            if (!client.isAlive()) continue
            when (val r = client.reload()) {
                is AdminApiCompat.ReloadResult.Success -> any = true
                is AdminApiCompat.ReloadResult.Failure ->
                    RuntimeState.log("reload 失败（${p.name}）：${r.message}", error = true)
            }
        }
        any
    }
}