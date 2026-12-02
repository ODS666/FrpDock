package com.frpdock.core

import com.frpdock.core.model.Phase
import com.frpdock.core.model.ProxyStatus
import com.frpdock.core.model.ProxyType
import com.frpdock.core.model.ServerProfile
import com.frpdock.core.model.TunnelSpec
import org.junit.Assert.assertEquals
import org.junit.Test

class NotifSummaryTest {

    private fun profile(id: String) = ServerProfile(id = id, name = id, addr = "$id.example.com")

    private fun tunnel(id: String, profileId: String, enabled: Boolean = true) =
        TunnelSpec(
            id = id,
            name = id,
            profileId = profileId,
            type = ProxyType.TCP,
            localPort = 8080,
            remotePort = 18080,
            enabled = enabled,
        )

    private fun proxy(name: String, ok: Boolean) = ProxyStatus(
        name = name,
        type = "tcp",
        status = if (ok) "running" else "start error",
        err = if (ok) "" else "port already used",
        remoteAddr = "1.2.3.4:18080",
    )

    @Test
    fun `没有服务器时说还没配置`() {
        val c = NotifSummary.counts(emptyList(), emptyList(), { Phase.STOPPED }, { emptyList() })
        assertEquals("还没有配置服务器", NotifSummary.line(c))
    }

    @Test
    fun `全在线时只说几条在线`() {
        val profiles = listOf(profile("a"))
        val tunnels = listOf(tunnel("t1", "a"), tunnel("t2", "a"))
        val c = NotifSummary.counts(
            profiles, tunnels,
            { Phase.ONLINE },
            { listOf(proxy("t1", true), proxy("t2", true)) },
        )
        assertEquals(2, c.tunnelsOnline)
        assertEquals("1 台服务器 · 2 条隧道在线", NotifSummary.line(c))
    }

    @Test
    fun `只有一部分在线时报比例与故障数`() {
        val profiles = listOf(profile("a"))
        val tunnels = listOf(tunnel("t1", "a"), tunnel("t2", "a"), tunnel("t3", "a"))
        val c = NotifSummary.counts(
            profiles, tunnels,
            { Phase.STARTING },
            { listOf(proxy("t1", true), proxy("t2", false)) },
        )
        assertEquals("0/1 台服务器已连接 · 1/3 条隧道在线 · 1 条有问题", NotifSummary.line(c))
    }

    @Test
    fun `已停用隧道的残留代理行不计入故障`() {
        // frpc 可能还没来得及摘掉已停用隧道的代理；把它算成"有问题"会天天误报。
        val profiles = listOf(profile("a"))
        val tunnels = listOf(tunnel("t1", "a"), tunnel("t2", "a", enabled = false))
        val c = NotifSummary.counts(
            profiles, tunnels,
            { Phase.ONLINE },
            { listOf(proxy("t1", true), proxy("t2", false)) },
        )
        assertEquals(0, c.tunnelsFailing)
        assertEquals("1 台服务器 · 1 条隧道在线", NotifSummary.line(c))
    }

    @Test
    fun `一条都没启用时不谎报在线`() {
        val profiles = listOf(profile("a"), profile("b"))
        val tunnels = listOf(tunnel("t1", "a", enabled = false))
        val c = NotifSummary.counts(profiles, tunnels, { Phase.STOPPED }, { emptyList() })
        assertEquals("2 台服务器 · 0 条隧道启用", NotifSummary.line(c))
    }
}
