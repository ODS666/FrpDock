package com.frpdock.import

import com.frpdock.core.ConfigRenderer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 真实第三方 frps 配置的往返测试。
 *
 * 样本取自用户实际在用的两份（ChmlFrp 的 bj.2.frp.one 与 frp-box.com）。
 * 这两个字段组合曾经是本 App 连不上的直接原因：
 * - `user` 没被读也没被写 → 服务器回 "invalid configuration in upstream client…" 或按 IP 封禁
 * - `transport.tls.disableCustomTLSFirstByte` / 代理级 `transport.useEncryption` 被静默丢弃
 */
class ThirdPartyConfigTest {

    private val frpBox = """
        user = "s-00bb41jqcw680j"
        auth.token = "jqcwtkyi47sj11fu5onnvr3splai680j"
        serverAddr = "frp-box.com"
        serverPort = 8088

        [transport]
        tls.enable = false
        tls.disableCustomTLSFirstByte = false

        [[proxies]]
        name = "uyz"
        type = "tcp"
        localIP = "127.0.0.1"
        localPort = 8090
        remotePort = 40680

        [proxies.transport]
        useEncryption = false
        useCompression = false
    """.trimIndent()

    @Test
    fun `导入第三方配置时 user 不丢，并且落在顶层键位置`() {
        val draft = ConfigImporter.parseAuto(frpBox, "frp-box")
        assertEquals("s-00bb41jqcw680j", draft.profile.user)
        assertEquals(false, draft.profile.tls)
        assertEquals(false, draft.profile.disableCustomTLSFirstByte)

        val plan = ImportPlanner.plan(draft, com.frpdock.core.model.AppData(), "frp-box")
        val common = ConfigRenderer.renderCommon(plan.profile, adminPort = 7400)

        assertTrue(common, common.contains("user = \"s-00bb41jqcw680j\""))
        // 顶层键必须出现在 [auth] 之前，否则 TOML 会把它算进上一张表
        assertTrue(common.indexOf("user =") < common.indexOf("[auth]"))
        assertTrue(common.contains("enable = false"))
        assertTrue(common.contains("disableCustomTLSFirstByte = false"))
    }

    @Test
    fun `代理级 useEncryption 与 useCompression 会被渲染出来`() {
        val draft = ConfigImporter.parseAuto(frpBox, "frp-box")
        val t = draft.tunnels.single()
        assertEquals(false, t.useEncryption)
        assertEquals(false, t.useCompression)

        val plan = ImportPlanner.plan(draft, com.frpdock.core.model.AppData(), "frp-box")
        val spec = plan.items.single().let { item ->
            // 复用 plan 的映射结果：apply 之前先手工构造等价 TunnelSpec 不便，
            // 这里直接调渲染器验证格式。
            com.frpdock.core.model.TunnelSpec(
                id = "t1", name = item.draft.name, profileId = "p1",
                type = com.frpdock.core.model.ProxyType.TCP,
                localIp = "127.0.0.1", localPort = 8090, remotePort = 40680,
                useEncryption = item.draft.useEncryption,
                useCompression = item.draft.useCompression,
            )
        }
        val body = ConfigRenderer.renderTunnel(spec)!!
        assertTrue(body, body.contains("[proxies.transport]"))
        assertTrue(body, body.contains("useEncryption = false"))
        assertTrue(body, body.contains("useCompression = false"))
        // transport 表必须挂在这条代理自己的字段之后
        assertTrue(body.indexOf("remotePort = 40680") < body.indexOf("[proxies.transport]"))
    }

    @Test
    fun `没有 transport 段时不会多写空表`() {
        val spec = com.frpdock.core.model.TunnelSpec(
            id = "t2", name = "plain", profileId = "p1",
            type = com.frpdock.core.model.ProxyType.TCP,
            localIp = "127.0.0.1", localPort = 22, remotePort = 16022,
        )
        val body = ConfigRenderer.renderTunnel(spec)!!
        assertFalse(body, body.contains("[proxies.transport]"))
    }
}
