package com.frpdock.import

import com.frpdock.core.model.AppData
import com.frpdock.core.model.ProxyType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 半合法配置的导入行为（审计 A08）。
 *
 * 现实里的 frpc.toml 经常是「8 条能跑 + 1 条 stcp + 1 条忘了写 remotePort」。
 * 期望行为是三件事同时成立：
 *  1. 坏的那几条被跳过，并且告诉用户为什么（不是静默丢弃）；
 *  2. 好的那几条照常入库（不是整份拒绝）；
 *  3. 全部是坏的时候，结果是一条「导入 0 条」而不是抛异常。
 *
 * 这里刻意走**真实 TOML 文本 → 解析 → 计划 → 选条**的整条链，而不是手搓 DraftTunnel：
 * 校验（`issues`）由解析器负责，手搓草稿会绕过它，测出来的"通过"是假的
 * （第一版这么写，`remotePort = null` 的条目被判成 ADD —— 因为没人给它算 issues）。
 */
class PartialImportTest {

    private fun toml(proxies: String) = """
        serverAddr = "1.2.3.4"
        serverPort = 7000
        auth.method = "token"
        auth.token = "t"

        $proxies
    """.trimIndent()

    @Test
    fun `good entries import while bad ones are skipped with a reason`() {
        val draft = ImportPlanner.let {
            ConfigImporter.parse(
                toml(
                    """
                    [[proxies]]
                    name = "ok"
                    type = "tcp"
                    localIP = "127.0.0.1"
                    localPort = 8080
                    remotePort = 6000

                    [[proxies]]
                    name = "stcp-one"
                    type = "stcp"
                    localIP = "127.0.0.1"
                    localPort = 8081

                    [[proxies]]
                    name = "no-remote"
                    type = "tcp"
                    localIP = "127.0.0.1"
                    localPort = 8082

                    [[proxies]]
                    name = "no-local"
                    type = "tcp"
                    localIP = "127.0.0.1"
                    remotePort = 6003
                    """.trimIndent(),
                ),
                ConfigFormat.TOML,
            )
        }
        val plan = ImportPlanner.plan(draft, AppData())
        val byName = plan.items.associateBy { it.draft.name }

        assertEquals(ImportDecision.ADD, byName.getValue("ok").decision)

        for (name in listOf("stcp-one", "no-remote", "no-local")) {
            val item = byName.getValue(name)
            assertEquals("$name 应被跳过", ImportDecision.SKIP, item.decision)
            assertTrue("$name 应不可勾选", !item.selectable)
            assertTrue("$name 必须给出原因", item.note.orEmpty().isNotBlank())
        }
        // 原因要能指导用户改配置，而不只是"失败"
        assertTrue(byName.getValue("stcp-one").note.orEmpty().contains("stcp"))
        assertTrue(byName.getValue("no-remote").note.orEmpty().contains("remotePort"))
        assertTrue(byName.getValue("no-local").note.orEmpty().contains("本地端口"))

        // 只把可勾选的交给写库层：3 条坏项一条都不能进
        val pending = ImportPlanner.pendingOf(plan, selected = plan.items.map { it.draft.name }.toSet())
        assertEquals(listOf("ok"), pending.map { it.spec.name })
        assertEquals(ProxyType.TCP, pending.single().spec.type)
        assertEquals(6000, pending.single().spec.remotePort)
        assertEquals(plan.profile.id, pending.single().spec.profileId)
    }

    @Test
    fun `an all-bad config yields no writes instead of failing`() {
        val draft = ConfigImporter.parse(
            toml(
                """
                [[proxies]]
                name = "stcp-one"
                type = "stcp"
                localIP = "127.0.0.1"
                localPort = 8081

                [[proxies]]
                name = "no-remote"
                type = "tcp"
                localIP = "127.0.0.1"
                localPort = 8082
                """.trimIndent(),
            ),
            ConfigFormat.TOML,
        )
        val plan = ImportPlanner.plan(draft, AppData())

        assertTrue(plan.items.all { it.decision == ImportDecision.SKIP })
        assertTrue(ImportPlanner.pendingOf(plan, selected = plan.items.map { it.draft.name }.toSet()).isEmpty())
    }

    @Test
    fun `entries the user unticks are not written even when valid`() {
        val draft = ConfigImporter.parse(
            toml(
                """
                [[proxies]]
                name = "a"
                type = "tcp"
                localIP = "127.0.0.1"
                localPort = 8080
                remotePort = 6000

                [[proxies]]
                name = "b"
                type = "tcp"
                localIP = "127.0.0.1"
                localPort = 8081
                remotePort = 6001
                """.trimIndent(),
            ),
            ConfigFormat.TOML,
        )
        val plan = ImportPlanner.plan(draft, AppData())

        val pending = ImportPlanner.pendingOf(plan, selected = setOf("b"))

        assertEquals(listOf("b"), pending.map { it.spec.name })
    }
}
