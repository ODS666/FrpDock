package com.frpdock.import

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 导入管线测试。样本取自本机真实跑过的配置（`.bootstrap/live/frpc.toml`）
 * 与 frp 官方文档里的 ini 写法，覆盖三种格式 + 嗅探 + 不支持类型的告警。
 */
class ConfigImporterTest {

    private val tomlSample = """
        serverAddr = "127.0.0.1"
        serverPort = 7000
        loginFailExit = false
        auth.method = "token"
        auth.token = "test-token-123"
        webServer.addr = "127.0.0.1"
        webServer.port = 7400
        log.level = "info"

        [[proxies]]
        name = "demo-tcp"
        type = "tcp"
        localIP = "127.0.0.1"
        localPort = 9999
        remotePort = 6000

        [[proxies]]
        name = "demo-https"
        type = "https"
        customDomains = ["demo.local"]
        [proxies.plugin]
        type = "https2http"
        localAddr = "127.0.0.1:8081"
        crtPath = "./certs/demo.crt"
        keyPath = "./certs/demo.key"
    """.trimIndent()

    private val iniSample = """
        [common]
        server_addr = 47.93.54.76
        server_port = 7000
        token = ini-token
        tls_enable = true

        [web]
        type = http
        local_port = 8080
        custom_domains = a.example.com,b.example.com

        [ssh]
        type = tcp
        local_ip = 127.0.0.1
        local_port = 22
        remote_port = 6000
    """.trimIndent()

    private val jsonSample = """
        {
          "serverAddr": "1.2.3.4",
          "serverPort": 7000,
          "auth": { "method": "token", "token": "json-token" },
          "proxies": [
            { "name": "j-tcp", "type": "tcp", "localPort": 8080, "remotePort": 6000 }
          ]
        }
    """.trimIndent()

    // ---- 嗅探 ------------------------------------------------------------

    @Test
    fun `嗅探 toml`() {
        val s = ConfigImporter.sniff(tomlSample)
        assertEquals(ConfigFormat.TOML, s.format)
        assertTrue("toml 应该明显胜出：${s.scores}", !s.ambiguous)
    }

    @Test
    fun `嗅探 ini`() {
        val s = ConfigImporter.sniff(iniSample)
        assertEquals(ConfigFormat.INI, s.format)
    }

    @Test
    fun `嗅探 json`() {
        val s = ConfigImporter.sniff(jsonSample)
        assertEquals(ConfigFormat.JSON, s.format)
    }

    @Test
    fun `认不出的文本返回 null 而不是瞎猜`() {
        val s = ConfigImporter.sniff("hello world\n这不是配置")
        assertNull(s.format)
    }

    // ---- toml ------------------------------------------------------------

    @Test
    fun `toml 解析出服务器与两条隧道`() {
        val d = ConfigImporter.parse(tomlSample, ConfigFormat.TOML, "阿里云")
        assertEquals("阿里云", d.profile.name)
        assertEquals("127.0.0.1", d.profile.addr)
        assertEquals(7000, d.profile.port)
        assertEquals("test-token-123", d.profile.token)
        assertTrue(d.profile.tls)   // 没写 transport.tls.enable → 默认启用
        assertTrue(d.profile.tcpMux)

        assertEquals(2, d.tunnels.size)
        val tcp = d.tunnels[0]
        assertEquals("demo-tcp", tcp.name)
        assertEquals("tcp", tcp.type)
        assertEquals(9999, tcp.localPort)
        assertEquals(6000, tcp.remotePort)
        assertTrue("tcp 不应有 issue：${tcp.issues}", tcp.issues.isEmpty())

        val https = d.tunnels[1]
        assertEquals("https", https.type)
        assertEquals(listOf("demo.local"), https.domains)
        assertEquals("./certs/demo.crt", https.crtPath)
        assertEquals("./certs/demo.key", https.keyPath)
        // 插件模式的端口从 plugin.localAddr 反推
        assertEquals(8081, https.localPort)
        assertTrue("https 不应有 issue：${https.issues}", https.issues.isEmpty())
    }

    @Test
    fun `toml 未知顶层键被保留`() {
        // 真实样本里全是已知键，所以额外塞一个未来版本的键来验证"不丢未知键"。
        // 必须塞在最前面：TOML 里在 [[proxies]] 之后写的键会落进那个 proxy，
        // 而不是顶层（这个坑本身就是解析器要正确处理的地方）。
        val text = "someFutureOption = \"x\"\n" + tomlSample
        val d = ConfigImporter.parse(text, ConfigFormat.TOML)
        assertTrue(
            "未知键应进入 extras：${d.unknownTopLevel}",
            d.unknownTopLevel.contains("someFutureOption"),
        )
        // 已知键不该被误报成未知
        assertTrue(!d.unknownTopLevel.contains("loginFailExit"))
        assertTrue(!d.unknownTopLevel.contains("auth"))
        assertTrue(!d.unknownTopLevel.contains("webServer"))
    }

    @Test
    fun `toml https 缺证书要给出 issue`() {
        val text = """
            serverAddr = "1.2.3.4"
            [[proxies]]
            name = "bad-https"
            type = "https"
            localPort = 8443
            customDomains = ["x.example"]
        """.trimIndent()
        val d = ConfigImporter.parse(text, ConfigFormat.TOML)
        val t = d.tunnels.single()
        assertTrue(t.issues.any { it.contains("证书") || it.contains("插件") })
    }

    @Test
    fun `toml 不支持的代理类型要标出来`() {
        val text = """
            serverAddr = "1.2.3.4"
            [[proxies]]
            name = "p2p"
            type = "stcp"
            localPort = 22
        """.trimIndent()
        val t = ConfigImporter.parse(text, ConfigFormat.TOML).tunnels.single()
        assertTrue("stcp 应判为不支持", !t.supported)
        assertTrue(t.issues.any { it.contains("stcp") })
    }

    @Test
    fun `toml 没有 proxies 时给出警告而不是崩`() {
        val d = ConfigImporter.parse("""serverAddr = "1.2.3.4"""", ConfigFormat.TOML)
        assertTrue(d.tunnels.isEmpty())
        assertTrue(d.warnings.any { it.contains("proxies") })
    }

    // ---- ini -------------------------------------------------------------

    @Test
    fun `ini 解析出 common 与两条代理`() {
        val d = ConfigImporter.parse(iniSample, ConfigFormat.INI, "旧服务器")
        assertEquals("47.93.54.76", d.profile.addr)
        assertEquals(7000, d.profile.port)
        assertEquals("ini-token", d.profile.token)
        assertTrue(d.warnings.any { it.contains("弃用") })

        assertEquals(2, d.tunnels.size)
        val web = d.tunnels.first { it.name == "web" }
        assertEquals("http", web.type)
        assertEquals(8080, web.localPort)
        assertEquals(listOf("a.example.com", "b.example.com"), web.domains)

        val ssh = d.tunnels.first { it.name == "ssh" }
        assertEquals(6000, ssh.remotePort)
        assertTrue(ssh.issues.isEmpty())
    }

    @Test
    fun `ini 没有 common 时警告`() {
        val d = ConfigImporter.parse("[ssh]\ntype = tcp\nlocal_port = 22\nremote_port = 6000", ConfigFormat.INI)
        assertTrue(d.warnings.any { it.contains("common") })
    }

    @Test
    fun `ini 行格式错误要报出行号`() {
        try {
            ConfigImporter.parse("[common]\n这不是键值", ConfigFormat.INI)
            throw AssertionError("应该抛异常")
        } catch (e: ImportException) {
            assertTrue(e.message!!.contains("第 2 行"))
        }
    }

    // ---- json ------------------------------------------------------------

    @Test
    fun `json 解析`() {
        val d = ConfigImporter.parse(jsonSample, ConfigFormat.JSON)
        assertEquals("1.2.3.4", d.profile.addr)
        assertEquals("json-token", d.profile.token)
        val t = d.tunnels.single()
        assertEquals("j-tcp", t.name)
        assertEquals(8080, t.localPort)
        assertEquals(6000, t.remotePort)
    }

    @Test
    fun `json 顶层不是对象要报错`() {
        try {
            ConfigImporter.parse("[1,2,3]", ConfigFormat.JSON)
            throw AssertionError("应该抛异常")
        } catch (e: ImportException) {
            assertTrue(e.message!!.contains("顶层"))
        }
    }

    // ---- 自动识别 --------------------------------------------------------

    @Test
    fun `parseAuto 能自己认格式`() {
        assertEquals("test-token-123", ConfigImporter.parseAuto(tomlSample).profile.token)
        assertEquals("ini-token", ConfigImporter.parseAuto(iniSample).profile.token)
        assertEquals("json-token", ConfigImporter.parseAuto(jsonSample).profile.token)
    }

    @Test
    fun `不可识别文本抛明确异常`() {
        try {
            ConfigImporter.parseAuto("随便一段话")
            throw AssertionError("应该抛异常")
        } catch (e: ImportException) {
            assertTrue(e.message!!.contains("认不出"))
        }
    }
}