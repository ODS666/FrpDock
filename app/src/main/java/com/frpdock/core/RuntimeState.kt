package com.frpdock.core

import android.util.Log
import com.frpdock.core.model.Phase
import com.frpdock.core.model.ProxyStatus
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * 运行时状态的唯一出口。
 *
 * 多服务器同时跑之后，「阶段/代理列表/错误」都是**每台 frps 一套**，
 * 所以这里按 profileId 分桶。只放在内存里：进程被杀之后「上次是否在线」没有意义，
 * 真正的判据永远是「现在这一台的 frpc 是否活着 + 它的 admin API 怎么说」。
 */
object RuntimeState {

    /** 一台服务器（= 一个 frpc 进程）的运行时快照。 */
    data class ServerRuntime(
        val phase: Phase = Phase.STOPPED,
        val proxies: List<ProxyStatus> = emptyList(),
        val lastError: String? = null,
        /** frpc 是否已经成功登录过 frps（frps 不登录就一个代理都不会注册，admin 里是空表）。 */
        val loggedIn: Boolean = false,
        /** 登录失败/连不上服务器时，frpc 自己给出的原因（如 token 错误、connection refused）。 */
        val loginError: String? = null,
    )

    private val _servers = MutableStateFlow<Map<String, ServerRuntime>>(emptyMap())
    val servers: StateFlow<Map<String, ServerRuntime>> = _servers.asStateFlow()

    /**
     * 用 CAS 更新，而不是 read-modify-write。
     *
     * 这个 map 会被三类线程同时写：轮询协程、每台 frpc 的 stdout 线程、每台 frpc 的 waiter 线程。
     * 旧写法 `_servers.value = _servers.value + (id to block(old))` 在两次读之间被别人插入更新就会丢失，
     * 表现为 UI 长期停在旧状态（我们之前排查过的显示重连中但实际已登录就有这个成分）。
     */
    private fun update(profileId: String, block: (ServerRuntime) -> ServerRuntime) {
        _servers.update { cur ->
            val old = cur[profileId] ?: ServerRuntime()
            cur + (profileId to block(old))
        }
    }

    fun runtimeOf(profileId: String?): ServerRuntime =
        if (profileId == null) ServerRuntime() else (_servers.value[profileId] ?: ServerRuntime())

    fun setPhase(profileId: String, p: Phase) = update(profileId) { it.copy(phase = p) }

    fun setProxies(profileId: String, list: List<ProxyStatus>) =
        update(profileId) { it.copy(proxies = list) }

    fun setError(profileId: String, message: String?) =
        update(profileId) { it.copy(lastError = message) }

    fun setLogin(profileId: String, loggedIn: Boolean, error: String?) =
        update(profileId) { it.copy(loggedIn = loggedIn, loginError = error) }

    fun resetProfile(profileId: String) {
        _servers.update { it + (profileId to ServerRuntime()) }
    }

    /** 整体清空（服务销毁时）。 */
    fun resetAll() {
        _servers.value = emptyMap()
    }

    /** 按 proxy 名查某台服务器下的状态。 */
    fun statusOf(profileId: String, name: String): ProxyStatus? =
        runtimeOf(profileId).proxies.firstOrNull { it.name == name }

    private const val MAX_LOG = 300

    private val _logs = MutableStateFlow<List<LogLine>>(emptyList())
    val logs: StateFlow<List<LogLine>> = _logs.asStateFlow()

    data class LogLine(val time: String, val text: String, val error: Boolean = false)

    fun log(text: String, error: Boolean = false) {
        val time = java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.US).format(java.util.Date())
        // 脱敏必须在**入口**做：日志还会进 logcat，而 logcat 会被 bugreport/截屏带走，
        // 事后擦不掉。只打码值、保留键，排障时仍能看出是哪一项出了问题。
        val body = Redact.redact(text).trimEnd()
        // 同时打到 logcat：真机排查时 adb logcat 比翻 App 内日志快得多。
        if (error) Log.w("FrpDock/app", body) else Log.i("FrpDock/app", body)
        _logs.update { (it + LogLine(time, body, error)).takeLast(MAX_LOG) }
    }

    fun clearLogs() {
        _logs.value = emptyList()
    }
}