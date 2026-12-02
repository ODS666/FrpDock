package com.frpdock.core.cert

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 「一次选 .crt + .key」的合并逻辑回归。
 *
 * 这段逻辑出错的表现是：选了两个文件，导入却报"没有私钥"或"证书和私钥不匹配"，
 * 用户完全看不出问题在哪。所以单独锁死排序与拼接行为。
 */
class CertMergeTest {

    private val crt = """
        -----BEGIN CERTIFICATE-----
        MIIBcrt
        -----END CERTIFICATE-----
    """.trimIndent().toByteArray(Charsets.ISO_8859_1)

    private val key = """
        -----BEGIN PRIVATE KEY-----
        MIIBkey
        -----END PRIVATE KEY-----
    """.trimIndent().toByteArray(Charsets.ISO_8859_1)

    @Test
    fun `选反了顺序也能拼成私钥在前`() {
        // 用户先点了 .crt 再点 .key（文件管理器按名称排序时很常见）
        val merged = CertMerge.merge(listOf("a.crt" to crt, "a.key" to key))
        assertNotNull(merged)
        val text = String(merged!!.second, Charsets.ISO_8859_1)
        val keyAt = text.indexOf("BEGIN PRIVATE KEY")
        val crtAt = text.indexOf("BEGIN CERTIFICATE")
        assertTrue("私钥必须在证书之前: $text", keyAt in 0 until crtAt)
        assertTrue(merged.first.contains("2 个文件"))
    }

    @Test
    fun `单个 PEM 合并文件原样通过`() {
        val merged = CertMerge.merge(listOf("bundle.pem" to crt))
        assertEquals("bundle.pem", merged!!.first)
        assertEquals(crt.size, merged.second.size)
    }

    @Test
    fun `单个二进制 p12 直接放行`() {
        val p12 = byteArrayOf(0x30, 0x82.toByte(), 0x01, 0x02)
        val merged = CertMerge.merge(listOf("cert.p12" to p12))
        assertEquals("cert.p12", merged!!.first)
    }

    @Test
    fun `多个二进制无法合并时返回 null 而不是随便挑一个`() {
        val a = byteArrayOf(0x30, 0x01)
        val b = byteArrayOf(0x30, 0x02)
        assertNull(CertMerge.merge(listOf("a.p12" to a, "b.p12" to b)))
    }

    @Test
    fun `PEM 与二进制混选时忽略二进制`() {
        val p12 = byteArrayOf(0x30, 0x82.toByte())
        val merged = CertMerge.merge(listOf("cert.p12" to p12, "a.crt" to crt, "a.key" to key))
        val text = String(merged!!.second, Charsets.ISO_8859_1)
        assertTrue(text.contains("BEGIN PRIVATE KEY"))
        assertTrue(text.contains("BEGIN CERTIFICATE"))
        assertTrue("不应该把二进制塞进来", !text.contains("\u0000"))
    }
}
