package com.frpdock.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 日志脱敏：只打码值，保留键；不该误杀普通数字与路径。 */
class RedactTest {

    @Test
    fun `masks token in toml style assignment`() {
        val line = """login to server with token = "abcdef123456""""
        val out = Redact.redact(line)
        assertFalse(out.contains("abcdef123456"))
        assertEquals("""login to server with token = "***"""", out)
    }

    @Test
    fun `masks token in json style pair`() {
        val line = """{"auth":{"token":"s-00bb41jqcw680j"},"serverAddr":"frp-box.com"}"""
        val out = Redact.redact(line)
        assertFalse(out.contains("s-00bb41jqcw680j"))
        assertTrue(out.contains("frp-box.com"))
        assertTrue(out.contains(""""token":"***""""))
    }

    @Test
    fun `masks dotted key such as auth token`() {
        val out = Redact.redact("auth.token=deadbeef auth.method=token")
        // 值被打码，但 method 的值不是敏感键，保留
        assertFalse(out.contains("deadbeef"))
        assertTrue(out.contains("auth.method=token"))
    }

    @Test
    fun `masks admin password but keeps account name`() {
        val out = Redact.redact("webServer user=frpdock password=IcoOf8Wn9CaOcDJ4dtU0Wuugl3ua19ko")
        assertFalse(out.contains("IcoOf8Wn9CaOcDJ4dtU0Wuugl3ua19ko"))
        assertTrue(out.contains("user=frpdock"))
    }

    @Test
    fun `masks basic authorization header`() {
        val out = Redact.redact("Authorization: Basic ZnJwZG9jazpJY29PZjhXbg==")
        assertEquals("Authorization: Basic ***", out)
    }

    @Test
    fun `masks pem private key block entirely`() {
        val pem = """
            -----BEGIN RSA PRIVATE KEY-----
            MIIEowIBAAKCAQEA1234567890
            abcdefghijklmnop
            -----END RSA PRIVATE KEY-----
        """.trimIndent()
        val out = Redact.redact("导入失败：$pem 尾部")
        assertFalse(out.contains("MIIEowIBAAKCAQEA"))
        assertTrue(out.contains(Redact.KEY_BLOCK))
        assertTrue(out.contains("导入失败："))
    }

    @Test
    fun `masks sensitive url query values`() {
        val out = Redact.redact("GET https://x/y?token=abc123&name=probe&password=pw")
        assertFalse(out.contains("abc123"))
        assertFalse(out.contains("=pw"))
        assertTrue(out.contains("name=probe"))
        assertTrue(out.contains("token=***"))
    }

    @Test
    fun `does not touch ordinary numbers ports and hashes`() {
        val line = "隧道「uyz」127.0.0.1:8090 → frp-box.com:40680 sha256=b92f35651f25c45a"
        assertEquals(line, Redact.redact(line))
    }

    @Test
    fun `keeps already masked values stable`() {
        val once = Redact.redact("""token = "abc"""")
        assertEquals(once, Redact.redact(once))
    }

    @Test
    fun `handles empty and null`() {
        assertEquals("", Redact.redact(""))
        assertEquals(null, Redact.redactOrNull(null))
    }
}
