package com.frpdock.core

import android.util.Log
import java.net.HttpURLConnection
import java.net.URL

/**
 * frpc admin API 的最小 HTTP 客户端。
 *
 * 刻意用 `HttpURLConnection` 而不引 OkHttp：这条链路只访问 127.0.0.1，
 * 需求就是「发个 GET、读个 body、超时要短」，多一个依赖不划算
 * （见 docs/design/06-build-test-release.md 的依赖策略）。
 *
 * 所有方法都是阻塞的，调用方负责放到 IO 线程。
 */
class FrpcAdminClient(
    private val port: Int = DEFAULT_PORT,
    private val user: String? = null,
    private val password: String? = null,
    private val timeoutMs: Int = 2000,
) {

    data class Response(val code: Int, val body: String)

    /**
     * 一次探测的结果。
     *
     * 存在的理由：轮询原本先 isAlive() 再 status()，同一个 /api/status 每轮打两次
     * （实测 2 台服务器每秒 8 次请求）。合起来之后每台每轮只打一次。
     */
    data class Probe(
        val reachable: Boolean,
        val code: Int,
        val proxies: List<AdminApiCompat.ProxyStatus>,
    )

    /** `GET /api/status` → 代理列表；任何失败都返回空表，绝不抛。 */
    fun status(): List<AdminApiCompat.ProxyStatus> {
        val r = get("/api/status") ?: return emptyList()
        return if (r.code == 200) AdminApiCompat.parseStatus(r.body) else emptyList()
    }

    /**
     * `GET /api/reload`。
     *
     * 实测要点：**只接受 GET**（POST → 405）；成功 = 200 + 空 body；
     * 失败 = 400 + `{"Code":400,"Msg":"..."}`。
     */
    fun reload(): AdminApiCompat.ReloadResult {
        val r = get("/api/reload") ?: return AdminApiCompat.ReloadResult.Failure(
            message = "admin api unreachable on 127.0.0.1:$port",
            httpCode = -1,
        )
        return AdminApiCompat.parseReload(r.code, r.body)
    }

    /** 一次 GET 同时回答"admin 在不在"和"代理什么状态"。 */
    fun probe(): Probe {
        val r = get("/api/status") ?: return Probe(false, -1, emptyList())
        val list = if (r.code == 200) AdminApiCompat.parseStatus(r.body) else emptyList()
        // 401 也算"admin 在"：配了 webServer 口令时会这样，属于配置问题不是不可达。
        return Probe(r.code == 200 || r.code == 401, r.code, list)
    }

    /** 连通性探测：能拿到 200 或 401 都说明 admin 服务在。 */
    fun isAlive(): Boolean {
        val r = get("/api/status") ?: return false
        return r.code == 200 || r.code == 401
    }

    private fun get(path: String): Response? {
        var conn: HttpURLConnection? = null
        return try {
            conn = (URL("http://127.0.0.1:$port$path").openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = timeoutMs
                readTimeout = timeoutMs
                instanceFollowRedirects = false
                if (user != null && password != null) {
                    val token = java.util.Base64.getEncoder()
                        .encodeToString("$user:$password".toByteArray())
                    setRequestProperty("Authorization", "Basic $token")
                }
            }
            val code = conn.responseCode
            // 400/401/404 的 body 在 errorStream 里
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            // 上限 1 MiB：正常 /api/status 几 KB；无上限时一个异常的 admin 端口能把内存吃光。
            val body = stream?.bufferedReader()?.use { r ->
                val sb = StringBuilder()
                val buf = CharArray(8192)
                while (true) {
                    val n = r.read(buf)
                    if (n < 0) break
                    if (sb.length + n > MAX_BODY) throw java.io.IOException("admin 响应超过 1 MiB，已截断")
                    sb.append(buf, 0, n)
                }
                sb.toString()
            }.orEmpty()
            Response(code, body)
        } catch (t: Throwable) {
            // 失败原因必须能看见：曾经因为明文 HTTP 被系统策略拦掉，
            // 异常被静默吞成 "admin 不可达"，UI 只能显示"重连中"，
            // 排查绕了一圈才发现是 networkSecurityConfig 的问题。
            Log.w(TAG, "GET $path failed: ${t.javaClass.simpleName}: ${t.message}")
            null
        } finally {
            conn?.disconnect()
        }
    }

    companion object {
        private const val TAG = "FrpDock/admin"
        private const val MAX_BODY = 1 shl 20
        const val DEFAULT_PORT = 7400
    }
}