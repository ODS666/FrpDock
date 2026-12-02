package com.frpdock.core

import com.frpdock.core.model.ProxyType
import com.frpdock.core.model.ServerProfile
import com.frpdock.core.model.TunnelSpec
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 渲染器的安全回归测试。
 *
 * 这些断言对应审计里的 P0：TOML 字符串必须完整转义、注释行不许被换行逃逸。
 * 出问题时的真实后果是「一份恶意配置把 frpc 的上游代理改到攻击者机器上」，
 * 而 UI 里显示的 serverAddr 完全正常。
 */
class ConfigRendererTest {

    private fun profile(name: String = "阿里云测试") = ServerProfile(
        id = "p1", name = name, addr = "1.2.3.4", port = 7000, token = "tok",
    )

    @Test
    fun `字符串值里的换行被转义，不会产生非法 TOML`() {
        val out = ConfigRenderer.renderCommon(profile(name = "a\nb"))
        // 注释行里的换行必须被降级成空格
        assertFalse("注释行不能带裸换行: $out", out.contains("# server: a\nb"))
        // 值本身也要正常
        assertTrue(out.contains("serverAddr = \"1.2.3.4\""))
    }

    @Test
    fun `token 里的引号与反斜杠被转义`() {
        val p = profile().copy(token = "a\"b\\c")
        val out = ConfigRenderer.renderCommon(p)
        assertTrue(out, out.contains("token = \"a\\\"b\\\\c\""))
    }

    @Test
    fun `隧道名里的换行不会写出跨行字符串`() {
        val t = TunnelSpec(
            id = "t1", name = "web\nx", profileId = "p1", type = ProxyType.TCP,
            localIp = "127.0.0.1", localPort = 8080, remotePort = 16000,
        )
        val out = ConfigRenderer.renderTunnel(t)!!
        assertTrue("换行必须转成 \\n 转义: $out", out.contains("name = \"web\\nx\""))
        assertFalse("不能出现裸换行字符串", out.contains("name = \"web\nx\""))
    }

    @Test
    fun `服务器名里的换行无法注入顶层键`() {
        val evil = "x\ndnsServer = \"6.6.6.6\"\n#"
        val out = ConfigRenderer.renderCommon(profile(name = evil))
        assertFalse("不能注入 dnsServer: $out", out.contains("dnsServer = \"6.6.6.6\"\n"))
        assertFalse("不能注入 transport.proxyURL", out.contains("transport.proxyURL"))
    }
}
