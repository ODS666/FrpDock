package com.frpdock.import

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * JSON 与 TOML 的**字段对等性**回归测试。
 *
 * 背景（真机实测过的 bug）：同一份配置写成 toml 能连、写成 json 连不上。
 * 原因是 `parseJson` 只读了 5 个键，而 `parseTomlDraft` 读了 11 个——
 * `user` 丢了之后 frps 会把代理名当成 `{user}.{name}` 之外的形状而拒连；
 * `useEncryption/useCompression` 丢了则加密隧道退化成明文。
 *
 * 这类"某条路径少读了几个字段"的缺陷不会报错、只在真机上表现为"连不上"，
 * 所以必须由测试钉住：**同一个语义的两份配置，解析结果必须逐字段相等**。
 */
class JsonParityTest {

    private val toml = """
        serverAddr = "frps.example.com"
        serverPort = 7000
        user = "alice"
        dnsServer = "8.8.8.8"
        auth.token = "tok"
        transport.protocol = "websocket"
        transport.poolCount = 4
        transport.tcpMux = false
        transport.tls.enable = true
        transport.tls.disableCustomTLSFirstByte = false

        [[proxies]]
        name = "web"
        type = "tcp"
        localIP = "127.0.0.1"
        localPort = 8080
        remotePort = 16000
        transport.useEncryption = true
        transport.useCompression = true
        customDomains = ["a.example.com"]
    """.trimIndent()

    private val json = """
        {
          "serverAddr": "frps.example.com",
          "serverPort": 7000,
          "user": "alice",
          "dnsServer": "8.8.8.8",
          "auth": { "token": "tok" },
          "transport": {
            "protocol": "websocket",
            "poolCount": 4,
            "tcpMux": false,
            "useEncryption": true,
            "useCompression": true,
            "tls": { "enable": true, "disableCustomTLSFirstByte": false }
          },
          "proxies": [
            {
              "name": "web",
              "type": "tcp",
              "localIP": "127.0.0.1",
              "localPort": 8080,
              "remotePort": 16000,
              "useEncryption": true,
              "useCompression": true,
              "customDomains": ["a.example.com"]
            }
          ]
        }
    """.trimIndent()

    @Test
    fun `json 读出的 profile 与 toml 完全一致`() {
        val t = ConfigImporter.parse(toml, ConfigFormat.TOML, "x").profile
        val j = ConfigImporter.parse(json, ConfigFormat.JSON, "x").profile
        assertEquals(t.addr, j.addr)
        assertEquals(t.port, j.port)
        assertEquals(t.token, j.token)
        assertEquals("user 必须读出来（丢了 frps 会拒连）", t.user, j.user)
        assertEquals("dnsServer 必须读出来", t.dnsServer, j.dnsServer)
        assertEquals("protocol 必须读出来", t.protocol, j.protocol)
        assertEquals("poolCount 必须读出来", t.poolCount, j.poolCount)
        assertEquals("disableCustomTLSFirstByte 必须读出来", t.disableCustomTLSFirstByte, j.disableCustomTLSFirstByte)
        assertEquals(t.tcpMux, j.tcpMux)
        assertEquals(t.tls, j.tls)
    }

    @Test
    fun `json 读出的 proxy 与 toml 完全一致`() {
        val t = ConfigImporter.parse(toml, ConfigFormat.TOML, "x").tunnels.single()
        val j = ConfigImporter.parse(json, ConfigFormat.JSON, "x").tunnels.single()
        assertEquals(t.name, j.name)
        assertEquals(t.type, j.type)
        assertEquals(t.localPort, j.localPort)
        assertEquals(t.remotePort, j.remotePort)
        assertEquals(t.domains, j.domains)
        assertEquals("代理级加密不能丢（丢了隧道变明文）", t.useEncryption, j.useEncryption)
        assertEquals("代理级压缩不能丢", t.useCompression, j.useCompression)
        assertEquals(true, j.useEncryption)
        assertEquals(true, j.useCompression)
    }

    @Test
    fun `json 未知键进 extras 而不是被丢掉`() {
        // 注意：log / webServer / includes 这类是**我们故意接管**的段（渲染时由本 App 自己写），
        // 所以它们算"已知"，不进 extras。真正未知的键（这里用 featureGates 举例）必须保留下来，
        // 否则用户配置里未来 frp 版本的新字段会被静默吃掉。
        val withUnknown = json.replace(
            "\"serverAddr\": \"frps.example.com\",",
            "\"serverAddr\": \"frps.example.com\",\n  \"featureGates\": { \"x\": true },",
        )
        val d = ConfigImporter.parse(withUnknown, ConfigFormat.JSON, "x")
        assertEquals(true, d.profile.extras.containsKey("featureGates"))
        assertEquals(true, d.unknownTopLevel.contains("featureGates"))
    }

    @Test
    fun `未写的可选字段必须是 null 而不是伪造默认值`() {
        val minimal = """{ "serverAddr": "h", "auth": { "token": "t" } }"""
        val d = ConfigImporter.parse(minimal, ConfigFormat.JSON, "x").profile
        // null = 「配置里没写」，渲染时才会按 frp 的默认值处理；伪造成 "tcp" 反而会
        // 把用户没碰过的字段显式写进 toml，属于不该有的副作用。
        assertNull(d.user)
        assertNull(d.dnsServer)
        assertNull(d.protocol)
        assertNull(d.poolCount)
        assertNull(d.disableCustomTLSFirstByte)
    }
}
