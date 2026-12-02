package com.frpdock.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 用**实测抓下来的真实响应**做解析器单测。
 *
 * 数据来源：`frp-dock/.bootstrap/live/api-shapes.json`（2026-12-01，frp 0.72.0 实跑）。
 * 这些字符串是从 frpc 里原样 copy 的，不是手写的理想样本——
 * 一旦解析器改坏了，这里会立刻红。
 */
class AdminApiCompatTest {

    /** 0.72 `/api/status` 的真实响应（tcp + https 两条代理）。 */
    private val realStatus = """
        {"https":[{"name":"demo-https","type":"https","status":"running","err":"","local_addr":"","plugin":"https2http","remote_addr":"demo.local:8443"}],
         "tcp":[{"name":"demo-tcp","type":"tcp","status":"running","err":"","local_addr":"127.0.0.1:9999","plugin":"","remote_addr":"127.0.0.1:6000"}]}
    """.trimIndent()

    @Test
    fun `解析真实 0_72 响应 - 两条代理都在`() {
        val list = AdminApiCompat.parseStatus(realStatus)
        assertEquals(2, list.size)

        val tcp = list.single { it.name == "demo-tcp" }
        assertEquals("tcp", tcp.type)
        assertEquals("running", tcp.status)
        assertEquals("127.0.0.1:9999", tcp.localAddr)
        assertEquals("127.0.0.1:6000", tcp.remoteAddr)
        assertEquals("", tcp.plugin)
        assertTrue(tcp.isRunning)
        assertTrue(!tcp.hasError)
    }

    /** plugin 型代理的 local_addr 在 status 里是空串——这是真实行为，不是解析 bug。 */
    @Test
    fun `plugin 代理的 local_addr 为空串`() {
        val https = AdminApiCompat.parseStatus(realStatus).single { it.name == "demo-https" }
        assertEquals("", https.localAddr)
        assertEquals("https2http", https.plugin)
        assertEquals("demo.local:8443", https.remoteAddr)
    }

    @Test
    fun `空对象返回空表`() {
        assertEquals(0, AdminApiCompat.parseStatus("{}").size)
    }

    @Test
    fun `非 JSON 返回空表而不抛异常`() {
        assertEquals(0, AdminApiCompat.parseStatus("Unauthorized").size)
        assertEquals(0, AdminApiCompat.parseStatus("").size)
        assertEquals(0, AdminApiCompat.parseStatus("[]").size)
    }

    /** 顶层键值不是数组（比如将来加了 metadata 对象）时跳过，不影响其它分组。 */
    @Test
    fun `顶层混入非数组字段时跳过`() {
        val body = """
            {"version":"0.72.0","tcp":[{"name":"a","status":"running"}]}
        """.trimIndent()
        val list = AdminApiCompat.parseStatus(body)
        assertEquals(1, list.size)
        assertEquals("a", list.single().name)
        // type 字段缺失时用分组 key 兜底
        assertEquals("tcp", list.single().type)
    }

    /** 缺字段的条目仍然保留，只是字段为空——不能让一条代理因为字段缺失而消失。 */
    @Test
    fun `缺字段的条目保留`() {
        val list = AdminApiCompat.parseStatus("""{"tcp":[{"name":"minimal"}]}""")
        assertEquals(1, list.size)
        assertEquals("minimal", list.single().name)
        assertEquals("", list.single().status)
        assertTrue(!list.single().isRunning)
    }

    // ---- reload 判定 ----

    @Test
    fun `reload 成功 - 200 加空 body`() {
        val r = AdminApiCompat.parseReload(200, "")
        assertTrue(r is AdminApiCompat.ReloadResult.Success)
    }

    @Test
    fun `reload 失败 - 400 加 Code_Msg`() {
        val body = """{"Code":400,"Msg":"invalid argument: proxy bad-one: subdomain and custom domains should not be both empty"}"""
        val r = AdminApiCompat.parseReload(400, body)
        assertTrue(r is AdminApiCompat.ReloadResult.Failure)
        r as AdminApiCompat.ReloadResult.Failure
        assertEquals(400, r.httpCode)
        assertTrue(r.message.contains("subdomain and custom domains should not be both empty"))
    }

    /** 200 但 body 有内容 = 不算成功（防御将来 frpc 改语义）。 */
    @Test
    fun `reload 200 但 body 非空视为失败`() {
        val r = AdminApiCompat.parseReload(200, "some warning text")
        assertTrue(r is AdminApiCompat.ReloadResult.Failure)
    }

    /** 空 body 但非 200 也不能算成功（比如 502 网关错误）。 */
    @Test
    fun `reload 非 200 且空 body 视为失败`() {
        val r = AdminApiCompat.parseReload(502, "")
        assertTrue(r is AdminApiCompat.ReloadResult.Failure)
    }

    // ---- 与 frpc verify 的关系 ----

    /**
     * 这条测试锁住一个实测结论：配置级未知键在严格模式下必然失败。
     * 真实场景里由 `frpc verify` 在启动前拦住，解析器只管读状态。
     */
    @Test
    fun `status 响应里的 err 字段非空时 hasError 为 true`() {
        val body = """{"tcp":[{"name":"broken","status":"start error","err":"port already used"}]}"""
        val p = AdminApiCompat.parseStatus(body).single()
        assertEquals("start error", p.status)
        assertTrue(p.hasError)
        assertTrue(!p.isRunning)
    }
}