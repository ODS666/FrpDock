package com.frpdock.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.util.Log
import com.frpdock.MainActivity
import com.frpdock.R
import com.frpdock.core.FrpcLog
import com.frpdock.core.AppSettings
import com.frpdock.core.FrpcAdminClient
import com.frpdock.core.FrpcProcess
import com.frpdock.core.TlsTerminator
import com.frpdock.core.model.ProxyType
import com.frpdock.core.RuntimeState
import com.frpdock.core.model.Phase
import com.frpdock.core.model.ProxyStatus
import com.frpdock.core.model.ServerProfile
import com.frpdock.core.cert.CertStore
import com.frpdock.data.TunnelRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.File

/**
 * 常驻前台服务：**每台服务器一个 frpc 子进程**，全部挂在同一个 FGS 下。
 *
 * 设计稿 D3 的「隔离模式」：
 * - 每台服务器：独立工作目录 `files/frpc/<profileId>/`、独立 admin 端口 7400+i、独立退避；
 * - 一台登录失败 / 反复退出，不影响其它台；
 * - 前台服务仍然只有一个（通知、FGS 类型、保活都只有一份）。
 *
 * 明确不做：流量统计（frpc 没有这个端点，见设计稿 §7.5）。
 */
class TunnelService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var pollJob: Job? = null
    private val pollLock = Any()
    private val terminatorLock = Any()

    @Volatile
    private var userStopped = false

    /** 一台服务器 = 一个进程槽。 */
    private class Slot {
        // 这些字段在 frpc-stdout / frpc-waiter / IO 协程 / 主线程之间读写，必须 volatile；
        // 复合操作（++ / 比较后赋值）在 synchronized(slots) 内完成。
        @Volatile var process: FrpcProcess? = null
        @Volatile var attempt = 0
        @Volatile var replacing = false

        /** 连续登录失败次数：到阈值就退一步，避免每 5 秒去撞一次墙。 */
        @Volatile var loginFailures = 0

        /** 暂停到期时间（elapsedRealtime）。未到期前 startMissing 不会拉起这台。 */
        @Volatile var pausedUntil = 0L

        /** 暂停后的恢复协程；再次暂停时取消旧的，避免多条恢复协程同时竞争。 */
        @Volatile var resumeJob: kotlinx.coroutines.Job? = null
    }

    private val slots = HashMap<String, Slot>()


    private fun slotOf(profileId: String): Slot = synchronized(slots) {
        slots.getOrPut(profileId) { Slot() }
    }

    override fun onCreate() {
        super.onCreate()
        createChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val reason = intent?.getStringExtra(EXTRA_REASON) ?: "unspecified"
        Log.i(TAG, "onStartCommand reason=$reason startId=$startId")

        // 用 startForegroundService 起的服务必须在 5 秒内调 startForeground，否则系统直接杀
        // （ForegroundServiceDidNotStartInTimeException）。设置里的「常驻通知」只决定通知是否
        // 一直显示，不能决定是否进前台——进前台是运行前提。
        val wantNotice = AppSettings.current.foregroundService
        if (wantNotice) {
            startForegroundCompat(buildNotification())
        } else {
            // 先进前台满足系统要求，再把通知从状态栏摘掉（服务仍是前台服务）。
            startForegroundCompat(buildNotification())
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                stopForeground(STOP_FOREGROUND_DETACH)
            } else {
                @Suppress("DEPRECATION")
                stopForeground(false)
            }
        }
        userStopped = false
        frpcRunning = true

        if (intent?.getBooleanExtra(EXTRA_RESTART, false) == true) {
            scope.launch { restartAll(reason) }
        } else {
            scope.launch { startMissing(reason) }
        }
        ensurePolling()
        return START_STICKY
    }

    /** 只拉起「有隧道但还没进程」的服务器。 */
    private suspend fun startMissing(reason: String) = startLock.withLock {
        // 上一个服务实例可能还在后台停它的 frpc（teardown 最多 3 秒）。此时 reap 会和它抢同一进程，
        // 或者把本实例刚 fork 的进程当孤儿。等它结束。
        var waited = 0
        while (tearingDown && waited < 5000) { delay(100); waited += 100 }
        if (tearingDown) Log.w(TAG, "上一个服务实例的 teardown 超过 5s 未结束，继续启动（$reason）")

        // 幂等：每台"该起"的服务器要么已有活进程，要么处于暂停，就什么都不做。
        // FAILED 不算"已停下"：用户点「启动」就是要重试。之前每次 onStartCommand（拖设置滑杆、
        // 点通知）都 reap 一遍活进程 → 所有隧道闪断一次；现在 reap 只在本实例没有任何活进程时才做。
        // 不加这一段，App 启动（app_launch）与系统重投递（BOOT_COMPLETED）也会在同一秒各进一次，
        // 第二次把第一次刚起的进程当孤儿清掉再重起，日志里就是一对 "退出 code=143"。
        // 内存里的数据可能还是空的（服务由 BOOT/MY_PACKAGE_REPLACED 拉起时，UI 还没跑过 refresh）。
        // 不先读盘，下面的幂等判断会对着空列表返回 true，于是什么都不启动。
        TunnelRepository.refresh()
        val now0 = android.os.SystemClock.elapsedRealtime()
        val allSettled = TunnelRepository.state.value.profiles
            .filter { p -> p.addr.isNotBlank() && TunnelRepository.state.value.tunnelsOf(p.id).any { it.enabled } }
            .all { p ->
                val st = slotOf(p.id)
                st.process?.isAlive == true || st.pausedUntil > now0
            }
        if (allSettled) {
            Log.i(TAG, "所有服务器都已在运行或已停下，跳过重复启动（$reason）")
            return@withLock
        }

        // 升级安装/被系统回收后，老进程 fork 的 frpc 会被 init 收养继续跑，
        // 新进程再起 frpc 就撞 "bind: address already in use" 然后退出 1 —— 看起来像"起不来"。
        // 这些孤儿都是本 App uid 的子进程。只在"本实例手里没有任何活进程"时才清：
        // 有活进程时 reap 会按 comm 把它们一起杀掉（判据是 comm==libfrpc.so && 同 uid）。
        val anyAlive = synchronized(slots) { slots.values.any { it.process?.isAlive == true } }
        if (!anyAlive) reapOrphanFrpc()

        TunnelRepository.refresh()
        val counts = TunnelRepository.renderAll()
        val data = TunnelRepository.state.value
        startTerminators()

        var started = 0
        for (p in data.profiles) {
            if (p.addr.isBlank()) continue
            if ((counts[p.id] ?: 0) == 0) continue
            val s = slotOf(p.id)
            val now = android.os.SystemClock.elapsedRealtime()
            if (s.pausedUntil > now) {
                RuntimeState.log("「${p.name}」暂停中，还剩 ${(s.pausedUntil - now) / 1000} 秒（$reason）")
                continue
            }
            if (s.process?.isAlive == true) continue
            startProfile(p, reason)
            started++
        }
        if (started == 0) {
            RuntimeState.log("没有需要启动的服务器（$reason）")
        }
    }

    /** 全部换进程：公共参数改了必须走这条，reload 改不了。 */
    private suspend fun restartAll(reason: String) {
        stopTerminators()
        synchronized(slots) {
            for ((id, s) in slots) {
                s.replacing = true
                runCatching { s.process?.stop() }
                s.process = null
                s.attempt = 0
                RuntimeState.setProxies(id, emptyList())
            }
        }
        startMissing(reason)
        synchronized(slots) { slots.values.forEach { it.replacing = false } }
    }

    /** 所有启动路径（startMissing 之外的 auto_restart / resume_after_pause）都必须走这里：
     *  持 startLock 串行，并在锁内再查一遍 isAlive 与 pausedUntil，防止与 restartAll 交错起出两个进程抢 admin 端口。 */
    private suspend fun startProfileLocked(profile: ServerProfile, reason: String) = startLock.withLock {
        if (userStopped) return@withLock
        val st = slotOf(profile.id)
        val now = android.os.SystemClock.elapsedRealtime()
        if (st.process?.isAlive == true) return@withLock
        if (st.pausedUntil > now) return@withLock
        startProfile(profile, reason)
    }

    private suspend fun startProfile(profile: ServerProfile, reason: String) {
        val pid = profile.id
        val s = slotOf(pid)
        RuntimeState.setPhase(pid, Phase.STARTING)
        RuntimeState.setError(pid, null)

        val binary = FrpcProcess.resolveBinary(this)
        if (binary == null) {
            RuntimeState.setPhase(pid, Phase.FAILED)
            RuntimeState.setError(pid, "找不到 libfrpc.so：APK 里没内置 frpc 二进制")
            RuntimeState.log("找不到 libfrpc.so，无法启动", error = true)
            return
        }

        val workDir = TunnelRepository.frpcDir(pid)
        val mainConfig = File(workDir, "frpc.toml")
        if (!mainConfig.exists()) {
            RuntimeState.setPhase(pid, Phase.FAILED)
            RuntimeState.setError(pid, "配置未生成")
            return
        }

        RuntimeState.log("启动 frpc → ${profile.addr}:${profile.port}（reason=$reason）")

        // 离线预检：先确认渲染出的 TOML 能被 frpc 接受，再真正跑。
        val v = FrpcProcess.verify(binary, workDir)
        if (!v.ok) {
            RuntimeState.log("verify 失败（${profile.addr}）：${v.message.take(200)}", error = true)
            RuntimeState.setPhase(pid, Phase.FAILED)
            RuntimeState.setError(pid, v.message.ifBlank { "配置校验失败" })
            return
        }

        val proc = FrpcProcess(binary = binary, workDir = workDir)
        s.process = proc
        proc.start(
            onLine = { line ->
                // frpc 把每次 admin API 轮询也打在 stdout 里（每 2 秒两条），
                // 日志页会被这些行淹掉，真正有用的登录/代理信息反而看不见。
                // 只对 logcat 保留，界面上过滤。
                val plain = plainFrpcLine(line)
                Log.i(TAG_PROC, plain)
                if (!isNoiseLine(plain, pid)) RuntimeState.log(plain, error = isErrorLine(plain))
                // frpc 把登录结果只打在 stdout 里（admin API 的 /api/status 在未登录时是空表，
                // 看不出"连不上服务器"和"还没开始建代理"的区别）。这里顺手解析出来，
                // 否则界面上只能干等，永远停在「启动中」。
                when {
                    plain.contains("login to server success") -> {
                        // 登录成功 = 这一次启动是健康的，重启额度还给它。
                        // 之前只在 restartAll 里清零，于是同一台被 force-stop 两次就把 6 次额度耗光，
                        // 日志里出现莫名的「连续退出，停止重试」。
                        synchronized(slots) {
                            val sl = slotOf(pid)
                            sl.loginFailures = 0
                            sl.attempt = 0
                            sl.pausedUntil = 0L
                        }
                        RuntimeState.setLogin(pid, true, null)
                    }

                    plain.contains("connection banned") -> {
                        // 第三方 frps（ChmlFrp / frp-box）会按 IP 封禁，而且**每次失败的尝试都会
                        // 把封禁窗口重新计时**。frpc 自己每 5 秒重试，越撞越久 —— 实测从 6 分钟涨回去。
                        onLoginFailure(pid, plain, banSeconds = banRemainingSeconds(plain))
                    }

                    plain.contains("connect to server error") ->
                        onLoginFailure(pid, "连不上服务器：" + plain.substringAfter("connect to server error").trimStart(':', ' '), null)

                    plain.contains("login to server failed") ->
                        onLoginFailure(pid, "登录被拒：" + plain.substringAfter("login to server failed").trimStart(':', ' '), null)
                }
            },
            onExit = { code ->
                val cur = slotOf(pid)
                val isCurrent = synchronized(slots) {
                    if (cur.process !== proc) false else { cur.process = null; true }
                }
                if (!isCurrent) {
                    Log.i(TAG, "stale frpc exited profile=$pid code=$code (ignored)")
                    return@start
                }
                Log.w(TAG, "frpc exited profile=$pid code=$code")
                RuntimeState.setProxies(pid, emptyList())
                val paused = cur.pausedUntil > android.os.SystemClock.elapsedRealtime()
                if (userStopped) {
                    RuntimeState.setPhase(pid, Phase.STOPPED)
                } else if (cur.replacing || paused) {
                    // 换进程期间 / 暂停中：什么都不做，等 restartAll 或恢复协程重新起。
                } else {
                    scheduleRestart(pid, code)
                }
            },
        )
    }

    /** 进程意外退出后按 1/2/4/8…退避重启，每台独立计数；次数与上限来自设置页。 */
    /**
     * 串行化"启动 frpc"。
     *
     * 不加锁的后果（实测过）：onStartCommand 被连叫两次（App 启动 + 系统重投递 BOOT_COMPLETED），
     * 两条协程都看到 slot.process == null，于是同一台服务器起了两个 frpc，抢同一个 admin 端口：
     * 一个绑定成功、另一个输出 "bind: address already in use" 后退出 1。
     * 而 slot.process 指向的是后者（死的那个），于是界面永远显示"连续退出"，同时另一个 frpc 在后台活着。
     */
    private val startLock = kotlinx.coroutines.sync.Mutex()

    private fun scheduleRestart(profileId: String, code: Int) {
        val s = slotOf(profileId)
        val cfg = AppSettings.current
        if (!cfg.restartOnExit) {
            RuntimeState.setPhase(profileId, Phase.FAILED)
            RuntimeState.setError(profileId, "frpc 退出（$code），自动重启已关闭")
            RuntimeState.log("frpc 退出（code=$code）；设置里关了自动重启，保持停止", error = true)
            return
        }
        // 额度判断与自增必须原子：登录成功（stdout 线程）会把它清零，分开做会把清零覆盖掉。
        val attemptNow = synchronized(slots) {
            val cur = s.attempt
            if (cur >= cfg.maxRestarts) {
                RuntimeState.setPhase(profileId, Phase.FAILED)
                RuntimeState.setError(profileId, "连续退出（最后一次 $code），已停止重试")
                RuntimeState.log("frpc 连续退出，停止重试（$profileId）", error = true)
                -1
            } else {
                s.attempt = cur + 1
                cur
            }
        }
        if (attemptNow < 0) return
        val waitMs = (1000L shl attemptNow.coerceAtMost(4))
            .coerceAtMost(cfg.backoffCapSeconds * 1000L)
        RuntimeState.setPhase(profileId, Phase.RECONNECTING)
        RuntimeState.log("frpc 退出（code=$code），${waitMs / 1000}s 后重启（第 ${attemptNow + 1} 次）")
        scope.launch {
            delay(waitMs)
            if (userStopped) return@launch
            val prof = TunnelRepository.state.value.profiles.firstOrNull { it.id == profileId }
            if (prof != null) startProfileLocked(prof, "auto_restart")
        }
    }

    // ---- 本地 TLS 终结器（设计稿 §9 方案 B 的 TCP 变体）----

    private val terminators = java.util.concurrent.ConcurrentHashMap<String, TlsTerminator>()

    /**
     * 给「TCP/UDP 隧道 + 勾了 TLS 终结」的条目各起一个终结器（**所有服务器都算**）：
     * 公网 -> frps -> frpc -> 127.0.0.1:tlsPort（本进程，TLS）-> 明文 h1 -> localIp:localPort。
     */
    private fun startTerminators() {
        // 并发保护：onStartCommand 可能被连续叫两次（app 启动 + 系统重投递的
        // BOOT_COMPLETED），两条 startMissing 会同时进来抢同一个端口 ——
        // 实测第二个 bind 报 EADDRINUSE，日志里出现"无法监听"的假故障。
        synchronized(terminatorLock) {
        val data = TunnelRepository.state.value
        val wanted = data.tunnels.filter {
            it.enabled && it.tlsTerminate &&
                it.type != ProxyType.HTTPS && it.certId != null &&
                it.tlsPort != null && it.localPort > 0
        }
        for (t in wanted) {
            val port = t.tlsPort ?: continue
            if (terminators.containsKey(t.id)) continue
            val term = TlsTerminator(
                tag = TAG,
                listenPort = port,
                upstreamIp = t.localIp,
                upstreamPort = t.localPort,
                certId = t.certId!!,
                onLog = { line -> RuntimeState.log(line) },
            )
            if (term.start()) {
                terminators[t.id] = term
                RuntimeState.log("TLS 终结器就绪：127.0.0.1:$port → ${t.localIp}:${t.localPort}")
            } else {
                RuntimeState.log("隧道「${t.name}」的 TLS 终结器没起来：${term.lastError}", error = true)
            }
        }
        // 已经不需要的（停用 / 删除）关掉。
        // ConcurrentHashMap 的迭代器是弱一致的，不会抛 ConcurrentModificationException，
        // 这正是它取代 HashMap 的原因：onDestroy 在别的线程同时 clear() 时旧代码会崩。
        val alive = wanted.map { it.id }.toSet()
        for (id in terminators.keys.toList()) {
            if (id !in alive) {
                terminators.remove(id)?.let { runCatching { it.close() } }
            }
        }
        }
    }

    /**
     * 收掉上一轮 App 进程留下的 frpc 孤儿进程。
     *
     * 判据：/proc/<pid>/comm == "libfrpc.so" 且 uid 与自己相同（native 可执行文件在 APK 目录里，
     * 进程名就是文件名）。不按 cmdline 匹配 —— 那里是完整绝对路径，升级后路径会变。
     */
    private suspend fun reapOrphanFrpc() {
        val myUid = android.os.Process.myUid()
        // 本实例持有的活进程绝不碰（调用方已保证此时通常为空，这里是双保险）。
        val mine = synchronized(slots) {
            slots.values.mapNotNull { runCatching { it.process?.pid() }.getOrNull() }.toSet()
        }
        val victims = ArrayList<Int>()
        java.io.File("/proc").listFiles()?.forEach { dir ->
            val pid = dir.name.toIntOrNull() ?: return@forEach
            if (pid == android.os.Process.myPid() || pid in mine) return@forEach
            val comm = runCatching { java.io.File(dir, "comm").readText().trim() }.getOrNull()
            if (comm != "libfrpc.so") return@forEach
            val uidLine = runCatching {
                java.io.File(dir, "status").readLines().firstOrNull { it.startsWith("Uid:") }
            }.getOrNull()
            val uid = uidLine?.split("\t", " ")?.filter { it.isNotBlank() }?.getOrNull(1)?.toIntOrNull()
            if (uid == myUid) victims += pid
        }
        if (victims.isEmpty()) return
        victims.forEach { pid -> runCatching { android.os.Process.sendSignal(pid, 15) } }
        delay(400)
        val left = victims.filter { java.io.File("/proc/" + it).exists() }
        left.forEach { pid -> runCatching { android.os.Process.sendSignal(pid, 9) } }
        RuntimeState.log("清理残留 frpc 进程 " + victims.size + " 个（其中强杀 " + left.size + " 个）")
    }
    private fun stopTerminators() {
        for (id in terminators.keys.toList()) {
            terminators.remove(id)?.let { runCatching { it.close() } }
        }
    }

    private fun ensurePolling() {
        // 必须原子：onStartCommand 可能被连续调用多次（系统重投递 + 通知点击），
        // 非原子的 "检查再启动" 会留下两条轮询循环 —— 实测每轮请求数翻倍。
        synchronized(pollLock) {
            if (pollJob?.isActive == true) return
            pollJob = scope.launch { pollLoop() }
        }
    }

    private suspend fun pollLoop() {
        Log.i(TAG, "poll loop started")
        while (true) {
            try {
                pollOnce()
            } catch (c: kotlinx.coroutines.CancellationException) {
                throw c
            } catch (t: Throwable) {
                // 轮询自己不能死：以前一轮里任何异常都会静默终止整条 loop，
                // 表现是"界面永远停在旧状态"，没有任何日志能看出为什么。
                Log.w(TAG, "poll 轮次出错: ${t.javaClass.simpleName}: ${t.message}")
            }
            runCatching { syncWakeLock() }
            delay(AppSettings.current.pollIntervalMs.toLong())
        }
    }

    private suspend fun pollOnce() {
        for (p in TunnelRepository.state.value.profiles) {
                    val s = synchronized(slots) { slots[p.id] } ?: continue
                    val alive = s.process?.isAlive == true
                    if (!alive) continue
                    // frpc webServer 配了 Basic 口令（每台服务器随机生成），这里必须带上，否则 401。
                    val client = FrpcAdminClient(
                        port = TunnelRepository.adminPortFor(p.id),
                        user = TunnelRepository.ADMIN_USER,
                        password = p.adminPassword.ifEmpty { null },
                    )
                    val probe = client.probe()
                    if (probe.reachable) {
                        val list = probe.proxies.map {
                            ProxyStatus(
                                name = it.name,
                                type = it.type,
                                status = it.status,
                                err = it.err,
                                remoteAddr = it.remoteAddr,
                            )
                        }
                        RuntimeState.setProxies(p.id, list)
                        val rt = RuntimeState.runtimeOf(p.id)
                        val enabled = TunnelRepository.state.value.tunnels
                            .count { it.profileId == p.id && it.enabled }
                        val cfgError = rt.loginError
                        val badAuth = cfgError != null &&
                            (cfgError.contains("token") || cfgError.contains("认证") || cfgError.contains("不存在"))
                        val phase = when {
                            // 这台服务器下一条启用的隧道都没有：不是"启动中"，是"没事可做"。
                            enabled == 0 -> Phase.STOPPED
                            // 一个代理都没注册 = 还没登录成功；admin 通不代表连上了 frps。
                            list.isEmpty() && badAuth -> Phase.FAILED
                            list.isEmpty() -> Phase.RECONNECTING
                            list.any { it.ok } -> Phase.ONLINE
                            list.any { it.err.isNotBlank() } -> Phase.FAILED
                            else -> Phase.STARTING
                        }
                        RuntimeState.setPhase(p.id, phase)
                        if (enabled == 0) {
                            RuntimeState.setError(p.id, "这台服务器下没有启用的隧道")
                        } else if (list.isEmpty()) {
                            RuntimeState.setError(p.id, cfgError?.let { "连不上服务器：" + it } ?: "正在连接服务器…")
                        } else if (list.any { it.ok }) {
                            RuntimeState.setError(p.id, null)
                        } else {
                            val bad = list.firstOrNull { it.err.isNotBlank() }
                            RuntimeState.setError(p.id, bad?.let { it.name + ": " + it.err })
                        }
                    } else {
                        // 进程在但 admin 不通：大概率还在握手 / frps 连不上。
                        RuntimeState.setPhase(p.id, Phase.RECONNECTING)
                        RuntimeState.setProxies(p.id, emptyList())
                    }
                }
        }

    @Volatile
    private var wakeLock: android.os.PowerManager.WakeLock? = null

    /** 锁屏保活的"重手段"：持有 PARTIAL_WAKE_LOCK，代价是耗电明显上升。 */
    private fun syncWakeLock() {
        val want = AppSettings.current.holdWakeLock && anyAlive()
        val pm = getSystemService(POWER_SERVICE) as android.os.PowerManager
        if (want && wakeLock == null) {
            wakeLock = pm.newWakeLock(android.os.PowerManager.PARTIAL_WAKE_LOCK, "FrpDock::tunnel").also {
                it.setReferenceCounted(false)
                it.acquire()
                Log.i(TAG, "wakelock 已持有")
            }
        } else if (!want && wakeLock != null) {
            runCatching { wakeLock?.release() }
            wakeLock = null
            Log.i(TAG, "wakelock 已释放")
        }
    }

    private fun anyAlive(): Boolean = synchronized(slots) { slots.values.any { it.process?.isAlive == true } }

    override fun onTaskRemoved(rootIntent: Intent?) {
        if (!AppSettings.current.reviveAfterTaskRemoved) {
            Log.i(TAG, "onTaskRemoved：设置里关了「划掉后自检」，跳过")
            return
        }
        // 保活 L2：划掉最近任务后自检并重启。整段 try/catch 是硬要求——
        // 这里抛异常会被系统记成崩溃。
        try {
            if (!anyAlive()) {
                TunnelService.start(this, reason = "task_removed")
            }
        } catch (t: Throwable) {
            Log.e(TAG, "onTaskRemoved failed", t)
        }
        super.onTaskRemoved(rootIntent)
    }

    override fun onDestroy() {
        runCatching { wakeLock?.release(); wakeLock = null }
        userStopped = true
        // 主线程上只"摘引用 + 发信号"，绝不做 waitFor：
        // FrpcProcess.stop() 内部有 waitFor(3s)，N 台服务器就是 3N 秒 → 必 ANR。
        val stopping: List<FrpcProcess>
        tearingDown = true
        synchronized(slots) {
            stopping = slots.values.mapNotNull { it.process }
            slots.values.forEach { it.process = null }
            slots.clear()
        }
        frpcRunning = false
        pollJob?.cancel()
        // 先取消协程（迟到的 auto_restart/resume 不再启动），再清状态，否则清完又被迟到的协程写脏。
        scope.cancel()
        RuntimeState.resetAll()
        // 关闭动作丢到后台线程，onDestroy 立刻返回。期间 tearingDown=true，
        // 新服务实例的 startMissing 会等它结束，不会和这里抢同一进程或误杀刚 fork 的进程。
        Thread({
            try {
                stopping.forEach { runCatching { it.stop() } }
                runCatching { stopTerminators() }
                // 服务停了就没有 frpc 在读证书：把 run/certs 里的明文私钥全部擦掉
                runCatching { CertStore.scrubRunCerts(TunnelRepository.certRunDir()) }
            } finally {
                tearingDown = false
            }
        }, "svc-teardown").apply { isDaemon = true }.start()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    // ---- 通知 ----

    private fun createChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val mgr = getSystemService(NotificationManager::class.java) ?: return
        val channel = NotificationChannel(
            CHANNEL_ID,
            getString(R.string.notif_channel_service),
            NotificationManager.IMPORTANCE_LOW,
        ).apply {
            description = getString(R.string.notif_channel_service_desc)
            setShowBadge(false)
        }
        mgr.createNotificationChannel(channel)
    }

    private fun buildNotification(): Notification {
        val open = PendingIntent.getActivity(
            this, 0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(this, CHANNEL_ID)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this)
        }
        return builder
            .setContentTitle(getString(R.string.notif_title_running))
            .setSmallIcon(android.R.drawable.stat_sys_upload)
            .setContentIntent(open)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .build()
    }

    private fun startForegroundCompat(notification: Notification) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            // API 34+ 必须显式声明类型，否则 MissingForegroundServiceTypeException。
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE,
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    /**
     * 哪些 frpc 输出不进 App 日志页。
     *
     * 原则：日志页是给人排障的，不是 frpc stdout 的镜像（镜像已经在 logcat 里）。
     * - admin API 轮询（每 2 秒 4 行）：我们自己发的，没有信息量；
     * - `[D] debug` 行：frpc 默认 info 级别不会出，留着防以后改级别刷屏；
     * - 同一条本地连接失败每 20 秒重复一次：外部有人在扫这个端口，frpc 每次都记一条，
     *   第一次记下来就够了，后面只记计数。
     */
    /** 每个 profile 上一次放行「本地连接被拒」的时间（elapsedRealtime）；按 profile 隔离，互不影响。 */
    private val lastLocalRefusedAt = java.util.concurrent.ConcurrentHashMap<String, Long>()

    /** 去掉颜色控制符与 frpc 自带时间戳（见 [FrpcLog]）——日志页与解析都用这个结果。 */
    private fun plainFrpcLine(raw: String): String = FrpcLog.plain(raw)

    /**
     * 日志噪音过滤：admin API 轮询行、frpc 调试行、以及每 60 秒重打一次的「本地连接被拒」。
     * 最后那种只按 LOCAL_REFUSED_INTERVAL 放行一条 —— 日志页折叠只管展示，这里少进内存才能真正留住线索。
     */
    private fun isNoiseLine(line: String, profileId: String): Boolean {
        if (line.contains("[/api/status]") || line.contains("http response [/api/")) return true
        if (line.contains("[D]")) return true
        if (line.contains("connect to local service") && line.contains("connection refused")) {
            val now = android.os.SystemClock.elapsedRealtime()
            val last = lastLocalRefusedAt[profileId] ?: 0L
            if (now - last < LOCAL_REFUSED_INTERVAL) return true
            lastLocalRefusedAt[profileId] = now
        }
        return false
    }

    private fun isErrorLine(line: String): Boolean = line.contains("[E]") || line.contains("[W]")

    /**
     * 解析 frpc 的封禁提示，返回剩余秒数。
     *
     * 形如：`connection banned, dimension [ip] ip [1.2.3.4] user [] remaining [3m16s]`，
     * 服务器也可能给 `[29m33s]` 或 `[1h2m]`，所以三个单位都要认。
     */
    private fun banRemainingSeconds(plain: String): Long? {
        val m = Regex("""remaining \[(?:(\d+)h)?(?:(\d+)m)?(?:(\d+)s)?\]""").find(plain) ?: return null
        val h = m.groupValues[1].toLongOrNull() ?: 0L
        val mi = m.groupValues[2].toLongOrNull() ?: 0L
        val se = m.groupValues[3].toLongOrNull() ?: 0L
        val total = h * 3600 + mi * 60 + se
        return total.takeIf { it > 0 }
    }

    /**
     * 一次登录失败的统一处理。
     *
     * - 服务器说被封锁：按它给的剩余时间暂停（外加 20 秒余量），期间完全不去连；
     * - 其它失败（token 错、DNS 挂、端口不通）：连续 3 次后暂停 60 秒再试。
     *
     * 为什么要主动停手：frpc 的重连间隔是 5 秒，而第三方 frps 对失败登录是累计惩罚的。
     * 不管它，界面会永远红着，而且封禁时间会越撞越长（实测从 6 分钟涨回去过）。
     */
    private fun onLoginFailure(pid: String, message: String, banSeconds: Long?) {
        val s = slotOf(pid)
        s.loginFailures += 1
        RuntimeState.setLogin(pid, false, message)

        val pause = when {
            banSeconds != null -> banSeconds + 20
            s.loginFailures >= 3 -> 60L
            else -> 0L
        }
        if (pause <= 0) return

        val reason = if (banSeconds != null) {
            "服务器按 IP 封禁，剩余 " + formatDuration(banSeconds) + "，已暂停重试（避免越撞越久）"
        } else {
            "连续 " + s.loginFailures + " 次登录失败，60 秒后重试：" + message
        }
        pauseSlot(pid, pause, reason)
    }

    private fun formatDuration(seconds: Long): String {
        val m = seconds / 60
        val sec = seconds % 60
        return if (m > 0) m.toString() + " 分 " + sec + " 秒" else sec.toString() + " 秒"
    }

    /** 停掉这一台的 frpc，并安排到点自动恢复。 */
    private fun pauseSlot(pid: String, seconds: Long, reason: String) {
        val s = slotOf(pid)
        val deadline = android.os.SystemClock.elapsedRealtime() + seconds * 1000
        // 运行在 frpc-stdout 线程：这里绝不能 waitFor。摘引用 + 置 replacing（让 onExit 不走
        // scheduleRestart，否则 1 秒后 auto_restart 就把封禁窗口撞回去），stop 丢到 IO。
        val pr: FrpcProcess? = synchronized(slots) {
            s.pausedUntil = deadline
            s.loginFailures = 0
            s.replacing = true
            val old = s.process
            s.process = null
            old
        }
        s.resumeJob?.cancel()
        RuntimeState.setProxies(pid, emptyList())
        RuntimeState.setPhase(pid, Phase.FAILED)
        RuntimeState.setError(pid, reason)
        Log.w(TAG, "profile=" + pid + " 暂停 " + seconds + "s：" + reason)
        scope.launch(Dispatchers.IO) {
            runCatching { pr?.stop() }
            synchronized(slots) { if (s.pausedUntil == deadline) s.replacing = false }
        }
        s.resumeJob = scope.launch {
            delay(seconds * 1000 + 500)
            if (userStopped) return@launch
            // deadline 变了说明期间又被续期，让新的那条协程负责。
            if (s.pausedUntil != deadline) return@launch
            Log.i(TAG, "profile=" + pid + " 暂停结束，重新连接")
            val prof = TunnelRepository.state.value.profiles.firstOrNull { it.id == pid } ?: return@launch
            startProfileLocked(prof, "resume_after_pause")
        }
    }

    companion object {
        /** 上一个服务实例的 teardown 是否还在停 frpc。为 true 时新实例的 startMissing 必须等。 */
        @Volatile private var tearingDown = false

        private const val TAG = "FrpDock/Service"
        /** 「本地连接被拒」日志的放行间隔：frpc 每 60 秒重打一次，我们 5 分钟才留一条进日志页。 */
    private const val LOCAL_REFUSED_INTERVAL = 5 * 60_000L
    private const val TAG_PROC = "FrpDock/frpc"
        private const val CHANNEL_ID = "tunnel_service"
        private const val NOTIFICATION_ID = 1001
        private const val EXTRA_REASON = "reason"
        private const val EXTRA_RESTART = "restart"
        private const val POLL_INTERVAL = 2000L
        private const val MAX_RESTARTS = 6

        /** 是否有 frpc 在跑。Repository 用它判断"改主配置后要不要换进程"。 */
        @Volatile
        var frpcRunning: Boolean = false
            private set

        /** 换进程：公共参数（serverAddr/token/tls/tcpMux）变了必须走这条。 */
        fun restart(context: Context, reason: String) {
            val intent = Intent(context, TunnelService::class.java)
                .putExtra(EXTRA_REASON, reason)
                .putExtra(EXTRA_RESTART, true)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }

        fun start(context: Context, reason: String) {
            val intent = Intent(context, TunnelService::class.java)
                .putExtra(EXTRA_REASON, reason)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, TunnelService::class.java))
        }
    }
}