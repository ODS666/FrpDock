package com.frpdock.core

import com.frpdock.core.model.AppData
import com.frpdock.core.model.ServerProfile
import com.frpdock.core.toml.TomlLiteral
import com.frpdock.import.ConfigFormat
import com.frpdock.import.ConfigImporter
import com.frpdock.import.ImportDecision
import com.frpdock.import.ImportDraft
import com.frpdock.import.ImportPlanner
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 未知键的往返：导入 → 存库 → 渲染 → 再解析，值必须还在。
 *
 * 这条链以前是断的（`TunnelSpec` 根本没有 extras 字段），表现在用户身上就是：
 * 在第三方 frps 面板上配好的 `metadatas` / `healthCheck` 之类，导入一次就永久消失，
 * 而且没有任何提示。所以验收方式定为「重新解析后值相等」，不是「文本包含」。
 */
class ExtrasRoundTripTest {

    private val profile = ServerProfile(id = "p", name = "srv", addr = "1.2.3.4", port = 7000)

    /** 一份带未知顶层键 + 未知代理键的配置。 */
    private val source = """
        serverAddr = "1.2.3.4"
        serverPort = 7000
        user = "alice"
        natHoleStunServer = "stun.example.com:3478"
        udpPacketSize = 1400

        [auth]
        method = "token"
        token = "tkn"

        [transport]
        tcpMux = true

        [[proxies]]
        name = "web"
        type = "http"
        localPort = 8080
        customDomains = ["a.example.com"]
        healthCheck.type = "http"
        healthCheck.path = "/healthz"
    """.trimIndent()

    private fun specFrom(text: String, fmt: ConfigFormat) =
        ImportPlanner.pendingOf(
            ImportPlanner.plan(
                ConfigImporter.parse(text, fmt, profileName = "srv"),
                AppData(profiles = listOf(profile), tunnels = emptyList()),
            ),
            selected = setOf("web"),
        ).single().spec

    @Test
    fun `unknown top level and proxy keys survive import`() {
        val spec = specFrom(source, ConfigFormat.TOML)
        // 代理层：known 集合里没有 healthCheck 的子键，必须落进 extras
        assertTrue("代理 extras 丢了：${spec.extras}", spec.extras.containsKey("healthCheck"))
        // extras 里存的是 TOML 字面量，不是 Kotlin 的 toString
        assertFalse("extras 写成了 Kotlin 对象字符串", spec.extras.getValue("healthCheck").contains("TomlValue"))
        assertTrue(spec.extras.getValue("healthCheck").startsWith("{"))
    }

    @Test
    fun `rendered proxy keeps unknown keys inside its own table`() {
        val spec = specFrom(source, ConfigFormat.TOML)
        val out = ConfigRenderer.renderTunnel(spec)!!
        val reimported = ConfigImporter.parse(out, ConfigFormat.TOML, profileName = "srv")
        val again = reimported.tunnels.single()
        // 关键断言：重新解析后 extras 相等——位置写错了（落到子表里）这里就挂了
        assertEquals(spec.extras, again.extras)
        assertEquals("web", again.name)
        assertEquals(8080, again.localPort)
    }

    @Test
    fun `extras never shadow keys the renderer owns`() {
        // 手工塞一个和已知键同名的 extras（老版本数据、或用户改过 json）
        val spec = com.frpdock.core.model.TunnelSpec(
            id = "t",
            name = "web",
            profileId = "p",
            type = com.frpdock.core.model.ProxyType.HTTP,
            localPort = 8080,
            customDomains = listOf("a.example.com"),
            extras = mapOf("type" to "\"tcp\"", "localPort" to "9999", "healthCheck" to "{ type = \"http\" }"),
        )
        val out = ConfigRenderer.renderTunnel(spec)!!
        // 同名键只出现一次，且用的是渲染器算出来的值
        assertEquals(1, Regex("(?m)^type = ").findAll(out).count())
        assertEquals(1, Regex("(?m)^localPort = ").findAll(out).count())
        assertTrue(out.contains("localPort = 8080"))
        assertTrue(out.contains("healthCheck"))
    }

    @Test
    fun `extras are written before the first sub table`() {
        val spec = com.frpdock.core.model.TunnelSpec(
            id = "t",
            name = "web",
            profileId = "p",
            type = com.frpdock.core.model.ProxyType.TCP,
            localPort = 8080,
            remotePort = 18080,
            useEncryption = true,
            extras = mapOf("healthCheck" to "{ type = \"tcp\" }"),
        )
        val out = ConfigRenderer.renderTunnel(spec)!!
        val extrasAt = out.indexOf("healthCheck")
        val transportAt = out.indexOf("[proxies.transport")
        assertTrue("extras 必须在 [proxies.transport] 之前", extrasAt in 0 until transportAt)
    }

    @Test
    fun `common config extras are written before auth table`() {
        val p = profile.copy(extras = mapOf("natHoleStunServer" to "\"stun.example.com:3478\"", "udpPacketSize" to "1400"))
        val out = ConfigRenderer.renderCommon(p, adminPort = 7400)
        val extrasAt = out.indexOf("natHoleStunServer")
        val authAt = out.indexOf("[auth]")
        assertTrue("顶层 extras 必须在 [auth] 之前", extrasAt in 0 until authAt)
        // renderCommon 自己写的键不能被 extras 覆盖成两份
        assertEquals(1, Regex("(?m)^udpPacketSize = ").findAll(out).count())
        assertEquals(1, Regex("(?m)^serverAddr = ").findAll(out).count())
    }

    @Test
    fun `plain text values from ini and json keep their type`() {
        // INI / JSON 没有类型信息：数字必须还是数字，否则 frpc 解码直接起不来
        assertEquals("1400", TomlLiteral.fromText("1400"))
        assertEquals("true", TomlLiteral.fromText("true"))
        assertEquals("\"1.2.3.4:3478\"", TomlLiteral.fromText("1.2.3.4:3478"))
        // 前导零/带空格的行不是数字
        assertEquals("\"007\"", TomlLiteral.fromText("007"))
        assertEquals("\"\"", TomlLiteral.fromText(""))
    }

    @Test
    fun `json import keeps extras with toml literal values`() {
        val text = """
            {
              "serverAddr": "1.2.3.4",
              "serverPort": 7000,
              "natHoleStunServer": "stun.example.com:3478",
              "auth": { "method": "token", "token": "tkn" },
              "proxies": [
                { "name": "web", "type": "http", "localPort": 8080,
                  "customDomains": ["a.example.com"],
                  "healthCheck": { "type": "http", "path": "/healthz" } }
              ]
            }
        """.trimIndent()
        val spec = specFrom(text, ConfigFormat.JSON)
        assertTrue("代理 extras 丢了：${spec.extras}", spec.extras.containsKey("healthCheck"))
        val out = ConfigRenderer.renderTunnel(spec)!!
        assertTrue(out.contains("healthCheck"))
        // 渲染出来的东西必须能被自己的 TOML 解析器读回去
        ConfigImporter.parse(out, ConfigFormat.TOML, profileName = "srv")
    }

    @Test
    fun `overwrite keeps old extras when the new config has none`() {
        val existing = com.frpdock.core.model.TunnelSpec(
            id = "t",
            name = "web",
            profileId = "p",
            type = com.frpdock.core.model.ProxyType.HTTP,
            localPort = 8080,
            extras = mapOf("healthCheck" to "{ type = \"http\" }"),
        )
        // 新导入的这份没有 extras：覆盖时保留旧的（用户只是想改端口，不该顺手抹掉 healthCheck）
        val draft = ImportDraft(
            format = ConfigFormat.TOML,
            profile = com.frpdock.import.DraftProfile(name = "srv", addr = "1.2.3.4", port = 7000),
            warnings = emptyList(),
            tunnels = listOf(
                com.frpdock.import.DraftTunnel(
                    name = "web", type = "http", localPort = 9090,
                    domains = listOf("a.example.com"),
                ),
            ),
        )
        val plan = ImportPlanner.plan(draft, AppData(profiles = listOf(profile), tunnels = listOf(existing)))
        val item = plan.items.single()
        assertEquals(ImportDecision.OVERWRITE, item.decision)
        val spec = ImportPlanner.pendingOf(plan, setOf("web")).single().spec
        assertEquals(9090, spec.localPort)
        assertEquals(mapOf("healthCheck" to "{ type = \"http\" }"), spec.extras)
    }
}
