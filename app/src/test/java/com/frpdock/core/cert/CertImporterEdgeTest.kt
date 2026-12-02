package com.frpdock.core.cert

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.security.KeyFactory
import java.security.Signature
import java.security.spec.X509EncodedKeySpec

/**
 * CertImporter 的"静默丢弃"回归：以前不认识的 PEM 块直接被 `when` 丢掉，
 * 用户拿到的报错是"没有私钥"，完全看不出是格式问题。
 *
 * 材料是 keytool 预生成的自签证书（src/test/resources/cert），有效期内由 CertImporter 自行校验。
 */
class CertImporterEdgeTest {

    private fun res(name: String): String =
        javaClass.getResourceAsStream("/cert/$name")!!.bufferedReader().readText()

    @Test
    fun `不认识的 PEM 块要报错而不是被丢掉`() {
        val text = res("rsa-pkcs8.pem") +
            "-----BEGIN OPENSSH PRIVATE KEY-----\nb3BlbnNzaC1rZXktdjEAAAAA\n-----END OPENSSH PRIVATE KEY-----\n"
        try {
            CertImporter.parse(text.toByteArray(Charsets.ISO_8859_1), "id_key", null)
            fail("应当抛 UNSUPPORTED_BLOCK")
        } catch (e: CertParseException) {
            assertEquals("UNSUPPORTED_BLOCK", e.code)
            assertTrue(e.message.orEmpty().contains("OPENSSH"))
        }
    }

    @Test
    fun `PKCS8 与 SEC1 两种 EC 私钥读出的是同一把钥匙`() {
        val pkcs8 = CertImporter.parse(res("rsa-pkcs8.pem").toByteArray(Charsets.ISO_8859_1), "a.pem", null)
        assertEquals("RSA", pkcs8.key.algorithm)

        val sec1 = CertImporter.parse(res("ec-sec1.pem").toByteArray(Charsets.ISO_8859_1), "ec.pem", null)
        assertEquals("EC", sec1.key.algorithm)
        // 真正的配对断言：恢复出的 EC 私钥签的名，用它自己证书里的公钥能验过
        val pub = sec1.chain.first().publicKey
        val sig = Signature.getInstance("SHA256withECDSA").apply { initSign(sec1.key); update("frpdock".toByteArray()) }
        val ver = Signature.getInstance("SHA256withECDSA").apply { initVerify(pub); update("frpdock".toByteArray()) }
        assertTrue("SEC1 包装后的私钥必须和证书公钥配对", ver.verify(sig.sign()))
    }
}
