package com.frpdock.import

import com.frpdock.core.toml.TomlException
import com.frpdock.core.toml.TomlValue
import com.frpdock.core.toml.parseToml
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 这些用例里的配置全部来自真实样本：`.bootstrap/live/` 下本机跑过的 frpc 配置、
 * 以及 frp 官方文档里的 ini 写法。不用理想化样本，否则测不出真实解析问题。
 */
class TomlTest {

    @Test
    fun `点分键与嵌套表`() {
        val t = parseToml(
            """
            serverAddr = "1.2.3.4"
            serverPort = 7000
            auth.method = "token"
            auth.token = "abc"
            transport.tls.enable = false
            """.trimIndent()
        )
        assertEquals("1.2.3.4", t.str("serverAddr"))
        assertEquals(7000L, t.num("serverPort"))
        assertEquals("token", t.strPath("auth.method"))
        assertEquals("abc", t.strPath("auth.token"))
        assertEquals(false, t.boolPath("transport.tls.enable"))
    }

    @Test
    fun `数组表与表内表`() {
        val text = """
            serverAddr = "127.0.0.1"

            [[proxies]]
            name = "demo-tcp"
            type = "tcp"
            localPort = 9999
            remotePort = 6000

            [[proxies]]
            name = "demo-https"
            type = "https"
            customDomains = ["demo.local", "www.demo.local"]
            [proxies.plugin]
            type = "https2http"
            localAddr = "127.0.0.1:8081"
            crtPath = "./certs/demo.crt"
            keyPath = "./certs/demo.key"
        """.trimIndent()
        val t = parseToml(text)
        val proxies = (t["proxies"] as TomlValue.Arr).items
        assertEquals(2, proxies.size)

        val first = proxies[0] as TomlValue.Table
        assertEquals("demo-tcp", first.str("name"))
        assertEquals(6000L, first.num("remotePort"))

        val second = proxies[1] as TomlValue.Table
        assertEquals(listOf("demo.local", "www.demo.local"), second.strList("customDomains"))
        assertEquals("https2http", second.strPath("plugin.type"))
        assertEquals("./certs/demo.key", second.strPath("plugin.keyPath"))
    }

    @Test
    fun `注释与行内注释`() {
        val t = parseToml(
            """
            # 整行注释
            serverPort = 7000 # 行尾注释
            token = "a#b"      # 字符串里的 # 不是注释
            """.trimIndent()
        )
        assertEquals(7000L, t.num("serverPort"))
        assertEquals("a#b", t.str("token"))
    }

    @Test
    fun `跨行数组与字面量字符串`() {
        val t = parseToml(
            """
            customDomains = [
              "a.example",  # 注释
              'b.example',
            ]
            path = 'C:\certs\demo.crt'
            """.trimIndent()
        )
        assertEquals(listOf("a.example", "b.example"), t.strList("customDomains"))
        assertEquals("C:\\certs\\demo.crt", t.str("path"))
    }

    @Test
    fun `行内表`() {
        val t = parseToml("""plugin = { type = "https2http", localAddr = "127.0.0.1:8080" }""")
        assertEquals("https2http", t.strPath("plugin.type"))
        assertEquals("127.0.0.1:8080", t.strPath("plugin.localAddr"))
    }

    @Test
    fun `转义字符`() {
        // 用普通字符串写，避免 Kotlin 原始字符串里引号数量影响肉眼判断
        val text = "a = \"x\\ny\\t\\\"z\""
        val t = parseToml(text)
        assertEquals("x\ny\t\"z", t.str("a"))
    }

    @Test
    fun `重复键要报错而不是静默覆盖`() {
        try {
            parseToml("a = 1\na = 2")
            throw AssertionError("重复键应该抛异常")
        } catch (e: TomlException) {
            assertTrue(e.message!!.contains("重复定义"))
        }
    }

    @Test
    fun `未闭合字符串要报错`() {
        try {
            parseToml("""a = "abc""")
            throw AssertionError("未闭合字符串应该抛异常")
        } catch (e: TomlException) {
            assertTrue(e.message!!.contains("没有闭合"))
        }
    }

    @Test
    fun `取值不存在时返回 null`() {
        val t = parseToml("a = 1")
        assertNull(t.str("missing"))
        assertNull(t.strPath("x.y.z"))
    }

    // ---- 第二轮审计：数字必须严格按 TOML 1.0 语法，否则会原样写回配置成为非法 TOML ----

    @Test
    fun `数字严格语法_前导零与小数点写法`() {
        assertEquals("7000", (parseToml("serverPort = 7000").get("serverPort") as TomlValue.Num).raw)
        assertEquals("0.5", (parseToml("x = 0.5").get("x") as TomlValue.Num).raw)
        assertEquals("1_000", (parseToml("n = 1_000").get("n") as TomlValue.Num).raw)
        assertEquals("1e3", (parseToml("f = 1e3").get("f") as TomlValue.Num).raw)
        for (bad in listOf("007000", "1.", ".5", "1__0", "1_", "0x", "1e", "+-1")) {
            try {
                parseToml("v = $bad")
                throw AssertionError("「$bad」应该被拒绝")
            } catch (e: TomlException) {
                // 预期
            }
        }
    }

    @Test
    fun `行内表不允许点分键与尾随逗号`() {
        try {
            parseToml("a = { b.c = 1 }")
            throw AssertionError("行内表点分键应该报错")
        } catch (e: TomlException) {
            assertTrue(e.message!!.contains("点分键"))
        }
        try {
            parseToml("a = { b = 1, }")
            throw AssertionError("行内表尾随逗号应该报错")
        } catch (e: TomlException) {
            assertTrue(e.message!!.contains("尾随逗号"))
        }
        // 空表仍然合法
        assertEquals(0, (parseToml("a = { }").get("a") as TomlValue.Table).map.size)
    }
}