package com.frpdock.core

import android.content.Context
import android.util.Log
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.File
import java.io.FileOutputStream

/**
 * 保活相关的可调参数。
 *
 * 为什么要做成"用户可调"而不是写死常量：不同 ROM 的省电策略差别极大——
 * 小米的"神隐模式"、华为的"应用启动管理"、OPPO/vivo 的后台冻结，效果完全不同。
 * 同一套 6 次重试 / 30 秒退避在 A 手机上刚好，在 B 手机上可能一次都重试不到。
 * 所以把真正的旋钮交给用户，并在 UI 上写清楚每个旋钮在对抗什么。
 */
@Serializable
data class KeepAliveSettings(
    /** 前台服务（常驻通知）。关掉后进程几乎必被回收，只留给调试用。 */
    val foregroundService: Boolean = true,
    /** 意外退出（非用户停止）自动重启。 */
    val restartOnExit: Boolean = true,
    /** 连续失败多少次后放弃，转为"失败"状态让用户看见。 */
    val maxRestarts: Int = 6,
    /** 退避上限（秒）：1、2、4、8…一直到这个值封顶。 */
    val backoffCapSeconds: Int = 30,
    /** 状态轮询间隔（毫秒）：越小 UI 越跟手，越费电。 */
    val pollIntervalMs: Int = 2000,
    /** 从最近任务划掉后自检并尝试复活。 */
    val reviveAfterTaskRemoved: Boolean = true,
    /** 运行期间持有 PARTIAL_WAKE_LOCK：锁屏后 CPU 不休眠，代价是耗电。 */
    val holdWakeLock: Boolean = false,
)

/**
 * 设置的落盘与内存镜像。
 *
 * 用独立的小 JSON 文件（`files/config/settings.json`），不和 tunnels.json 混在一起：
 * 配置文件是用户资产（需要备份/撤销），设置是本机偏好，丢了重建就行。
 */
object AppSettings {

    private const val TAG = "FrpDock/settings"
    private const val FILE_NAME = "settings.json"

    private val json = Json {
        prettyPrint = true
        encodeDefaults = true
        ignoreUnknownKeys = true
    }

    private val _state = MutableStateFlow(KeepAliveSettings())
    val state: StateFlow<KeepAliveSettings> = _state

    @Volatile
    private var file: File? = null

    fun init(context: Context) {
        val dir = File(context.filesDir, "config").apply { mkdirs() }
        val f = File(dir, FILE_NAME)
        file = f
        _state.value = runCatching {
            if (f.exists()) json.decodeFromString(KeepAliveSettings.serializer(), f.readText())
            else KeepAliveSettings()
        }.getOrElse {
            // 设置文件坏了不算事故：用默认值继续，并把它挪开留证据。
            Log.w(TAG, "读取设置失败，回退默认值：${it.javaClass.simpleName}: ${it.message}")
            runCatching { f.renameTo(File(dir, "$FILE_NAME.broken")) }
            KeepAliveSettings()
        }
    }

    val current: KeepAliveSettings get() = _state.value

    /** 写盘 + 更新内存镜像。失败只记日志，不打断 UI。 */
    fun update(transform: (KeepAliveSettings) -> KeepAliveSettings) {
        val next = transform(_state.value).let {
            // 兜底钳制：UI 是滑杆，但代码路径也可能直接调用，别让 0 或负数把服务搞死。
            it.copy(
                maxRestarts = it.maxRestarts.coerceIn(0, 30),
                backoffCapSeconds = it.backoffCapSeconds.coerceIn(5, 300),
                pollIntervalMs = it.pollIntervalMs.coerceIn(500, 30_000),
            )
        }
        _state.value = next
        val f = file ?: return
        runCatching {
            val tmp = File(f.parentFile, "$FILE_NAME.tmp")
            FileOutputStream(tmp).use { out ->
                out.write(json.encodeToString(KeepAliveSettings.serializer(), next).toByteArray())
                out.flush()
                out.fd.sync()
            }
            if (!tmp.renameTo(f)) {
                f.writeText(json.encodeToString(KeepAliveSettings.serializer(), next))
                tmp.delete()
            }
        }.onFailure { Log.w(TAG, "保存设置失败：${it.message}") }
    }

    fun resetDefaults() {
        update { KeepAliveSettings() }
    }
}
