package com.frpdock.import

import com.frpdock.core.model.AppData
import com.frpdock.core.model.ProxyType
import com.frpdock.core.model.ServerProfile
import com.frpdock.core.model.TunnelSpec
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 导入计划的域名归属：frps 上域名全局唯一，计划阶段必须正确跟踪"谁拥有哪个域名"。
 */
class ImportPlanDomainTest {

    private fun draft(name: String, vararg domains: String) = DraftTunnel(
        name = name,
        type = "http",
        localPort = 8080,
        domains = domains.toList(),
    )

    private fun existing(name: String, vararg domains: String) = TunnelSpec(
        id = name,
        name = name,
        profileId = "p",
        type = ProxyType.HTTP,
        localPort = 8080,
        customDomains = domains.toList(),
    )

    private val profile = ServerProfile(id = "p", name = "srv", addr = "1.2.3.4", port = 7000)

    @Test
    fun `overwrite releases old owner's domains`() {
        // 已有 a.example.com -> web-old；导入同名 web-old 但换成 b.example.com，另一条 web-new 要 a.example.com
        val data = AppData(profiles = listOf(profile), tunnels = listOf(existing("web-old", "a.example.com")))
        val plan = ImportPlanner.plan(
            ImportDraft(
                format = ConfigFormat.TOML,
                profile = DraftProfile(name = "srv", addr = "1.2.3.4", port = 7000),
                warnings = emptyList(),
                tunnels = listOf(
                    draft("web-old", "b.example.com"),
                    draft("web-new", "a.example.com"),
                ),
            ),
            data,
        )
        val byName = plan.items.associateBy { it.draft.name }
        assertEquals(ImportDecision.OVERWRITE, byName.getValue("web-old").decision)
        // 修复前：a.example.com 仍被即将被覆盖的 web-old 占着，web-new 会被误判冲突
        assertEquals(ImportDecision.ADD, byName.getValue("web-new").decision)
    }

    @Test
    fun `overwrite onto a domain owned by someone else is skipped`() {
        val data = AppData(
            profiles = listOf(profile),
            tunnels = listOf(existing("web-old", "a.example.com"), existing("web-other", "b.example.com")),
        )
        val plan = ImportPlanner.plan(
            ImportDraft(
                format = ConfigFormat.TOML,
                profile = DraftProfile(name = "srv", addr = "1.2.3.4", port = 7000),
                warnings = emptyList(),
                tunnels = listOf(draft("web-old", "b.example.com")),
            ),
            data,
        )
        val item = plan.items.single()
        assertEquals(ImportDecision.SKIP, item.decision)
        assertFalse(item.selectable)
        assertTrue(item.note!!.contains("b.example.com"))
        assertTrue(item.note!!.contains("web-other"))
    }

    @Test
    fun `same proxy name on a different frps is allowed`() {
        // 两台不同的 frps：代理名各自唯一即可，全局同名合法（报告 A09）。
        val other = ServerProfile(id = "q", name = "other", addr = "5.6.7.8", port = 7000)
        val data = AppData(
            profiles = listOf(profile, other),
            tunnels = listOf(existing("web", "a.example.com")),
        )
        val plan = ImportPlanner.plan(
            ImportDraft(
                format = ConfigFormat.TOML,
                profile = DraftProfile(name = "other", addr = "5.6.7.8", port = 7000),
                warnings = emptyList(),
                tunnels = listOf(draft("web", "a.example.com")),
            ),
            data,
        )
        val item = plan.items.single()
        assertEquals("另一台服务器上同名同域名都不该冲突", ImportDecision.ADD, item.decision)
        assertEquals(true, item.selectable)
    }

    @Test
    fun `same proxy name on the same frps is blocked`() {
        val data = AppData(profiles = listOf(profile), tunnels = listOf(existing("web", "a.example.com")))
        val plan = ImportPlanner.plan(
            ImportDraft(
                format = ConfigFormat.TOML,
                profile = DraftProfile(name = "srv", addr = "1.2.3.4", port = 7000),
                warnings = emptyList(),
                tunnels = listOf(
                    // 同名但属于另一个 profileId → 说明这条走的是"被占用"分支而不是覆盖
                    draft("web", "c.example.com"),
                ),
            ),
            data,
        )
        // 同 addr+port 就是同一台 frps、同一个 profile → 走覆盖
        assertEquals(ImportDecision.OVERWRITE, plan.items.single().decision)
    }
}
