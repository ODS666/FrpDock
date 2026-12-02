package com.frpdock.data

import com.frpdock.core.model.ServerProfile
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * admin 端口分配的回归测试。
 *
 * 这些用例对应的是真机上出现过的两个现象：
 * 1. 「隧道其实通着，但状态一直连不上」——端口随列表顺序漂移，frpc 与 App 说的不是同一个。
 * 2. 「改个 token 就要重启 frpc」——公共参数比较漏掉了 admin 端口，改端口被当成没变。
 */
class AdminPortPlannerTest {

    private fun p(id: String, port: Int = 0, pwd: String = "") =
        ServerProfile(id = id, name = id, addr = "h", token = "t", adminPort = port, adminPassword = pwd)

    @Test
    fun `按最低空闲端口补齐，且互不重复`() {
        val out = AdminPortPlanner.assign(
            listOf(p("a"), p("b"), p("c")),
            generatePassword = { "pw" },
        )
        assertEquals(listOf(7400, 7401, 7402), out.map { it.adminPort })
        assertTrue(out.all { it.adminPassword == "pw" })
    }

    @Test
    fun `已分配的端口不因列表顺序变化而漂移`() {
        // 关键场景：把 b 挪到末尾（等价于 upsertProfile 的 filterNot + 末尾追加）。
        val initial = AdminPortPlanner.assign(listOf(p("a"), p("b"), p("c")), { "pw" })
        val afterReorder = AdminPortPlanner.assign(
            listOf(initial[0], initial[2], initial[1]), { "pw" },
        )
        val byId = afterReorder.associateBy { it.id }
        assertEquals(7400, byId.getValue("a").adminPort)
        assertEquals(7401, byId.getValue("b").adminPort)
        assertEquals(7402, byId.getValue("c").adminPort)
    }

    @Test
    fun `删除中间一台后，其余端口不动，新加的复用空出来的端口`() {
        val initial = AdminPortPlanner.assign(listOf(p("a"), p("b"), p("c")), { "pw" })
        val remaining = initial.filterNot { it.id == "b" }
        val out = AdminPortPlanner.assign(remaining + p("d"), { "pw" })
        val byId = out.associateBy { it.id }
        assertEquals(7400, byId.getValue("a").adminPort)
        assertEquals(7402, byId.getValue("c").adminPort)
        // b 让出来的 7401 是当前最低空闲，给新加的 d。
        assertEquals(7401, byId.getValue("d").adminPort)
    }

    @Test
    fun `已有口令不被覆盖`() {
        val out = AdminPortPlanner.assign(listOf(p("a", pwd = "keep-me")), { "new-pw" })
        assertEquals("keep-me", out.single().adminPassword)
    }

    @Test
    fun `端口池用尽时退回基准端口并告知`() {
        val many = (0 until AdminPortPlanner.MAX_PROFILES + 2).map { p("s$it") }
        val logs = mutableListOf<String>()
        val out = AdminPortPlanner.assign(many, { "pw" }, logs::add)
        assertEquals(many.size, out.size)
        assertTrue("应当提示端口池已满", logs.isNotEmpty())
        // 超出容量的那台退回基准端口（不可能是 0）。
        assertTrue(out.all { it.adminPort > 0 })
    }

    @Test
    fun `随机口令长度与字符集符合预期`() {
        val a = AdminPortPlanner.randomPassword()
        val b = AdminPortPlanner.randomPassword()
        assertEquals(32, a.length)          // 24 字节 base64url 无 padding
        assertTrue(a != b)
        assertTrue(a.all { it.isLetterOrDigit() || it == '-' || it == '_' })
    }
}
