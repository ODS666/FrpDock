package com.frpdock.core

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

/**
 * frpc admin API 的宽容解析器。
 *
 * 为什么"宽容"：frpc 0.61 与 0.72 的 `/api/status` 形状不同，将来还会变。
 * 与其按版本号硬编码，不如**按结构识别**——只要能从响应里挖出代理条目就认。
 *
 * 已实测的真实形状（0.72.0，`.bootstrap/live/api-shapes.json`）：
 * ```
 * { "https": [ {"name":"demo-https","type":"https","status":"running","err":"",
 *               "local_addr":"","plugin":"https2http","remote_addr":"demo.local:8443"} ],
 *   "tcp":   [ {...} ] }
 * ```
 * 即：**顶层是以 proxy 类型为 key 的对象**，不是 `{"proxies":[...]}`。
 * 因此解析策略是"遍历顶层 key，值若是数组且元素带 name 字段，就当成分组"。
 * 这样即便将来改成 `{"proxies":[...]}` 也能work（数组元素同样带 name）。
 */
object AdminApiCompat {

    private val json = Json { ignoreUnknownKeys = true; isLenient = true }

    /** 单个代理的运行状态。字段名对齐 frpc 的 snake_case。 */
    data class ProxyStatus(
        val name: String,
        val type: String,
        val status: String,
        val err: String,
        val localAddr: String,
        val plugin: String,
        val remoteAddr: String,
    ) {
        val isRunning: Boolean get() = status.equals("running", ignoreCase = true)
        val hasError: Boolean get() = err.isNotBlank()
    }

    /**
     * 解析 `/api/status` 的响应体。
     *
     * 容错点：
     * - 顶层不是对象 → 返回空表（不抛异常，调用方按"未知"处理）；
     * - 某个 key 的值不是数组 → 跳过；
     * - 数组元素不是对象或缺 `name` → 跳过；
     * - 任何字段缺失 → 用空串，不因一个字段让整条代理消失。
     */
    fun parseStatus(body: String): List<ProxyStatus> {
        val root = runCatching { json.parseToJsonElement(body) }.getOrNull() as? JsonObject
            ?: return emptyList()

        val out = mutableListOf<ProxyStatus>()
        for ((fallbackType, value) in root) {
            val arr = value as? JsonArray ?: continue
            for (el in arr) {
                val obj = el as? JsonObject ?: continue
                val name = obj.str("name")
                if (name.isEmpty()) continue
                out += ProxyStatus(
                    name = name,
                    // type 字段优先；缺失时用分组 key 兜底（新版本可能只给分组不给字段）
                    type = obj.str("type").ifEmpty { fallbackType },
                    status = obj.str("status"),
                    err = obj.str("err"),
                    localAddr = obj.str("local_addr").ifEmpty { obj.str("localAddr") },
                    plugin = obj.str("plugin"),
                    remoteAddr = obj.str("remote_addr").ifEmpty { obj.str("remoteAddr") },
                )
            }
        }
        return out
    }

    /**
     * 解析 `/api/reload` 的结果。
     *
     * 实测（0.72）：成功 = 200 + **空 body**；失败 = 400 + `{"Code":400,"Msg":"..."}`。
     * 注意 `POST` 会 405，调用方必须用 GET。
     */
    fun parseReload(httpCode: Int, body: String): ReloadResult {
        if (httpCode == 200 && body.isBlank()) return ReloadResult.Success
        val msg = runCatching {
            (json.parseToJsonElement(body) as? JsonObject)?.str("Msg")
        }.getOrNull().orEmpty()
        return ReloadResult.Failure(
            message = msg.ifEmpty { body.trim().ifEmpty { "reload failed (HTTP $httpCode)" } },
            httpCode = httpCode,
        )
    }

    sealed interface ReloadResult {
        data object Success : ReloadResult
        data class Failure(val message: String, val httpCode: Int) : ReloadResult
    }

    private fun JsonObject.str(key: String): String =
        (this[key] as? JsonPrimitive)?.contentOrNull.orEmpty()

    /** 把任意 JsonElement 转成紧凑字符串，仅用于诊断日志。 */
    fun debug(e: JsonElement): String = e.toString()
}