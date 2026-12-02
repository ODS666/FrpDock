package com.frpdock.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream

/**
 * chunked 转发：累计上限与块尾 CRLF 校验。
 *
 * 这两条都是「不测就一定会漏」的边界：
 * - 单块上限挡不住「每块 8KB × 无限多块」，必须累计；
 * - 块尾如果不是 CRLF 而原样转给上游，就是标准的请求走私素材。
 */
class ChunkedCopyTest {

    private val max = 1024L

    private fun run(input: String, limit: Long = max): Pair<Boolean, String> {
        val out = ByteArrayOutputStream()
        val ok = ChunkedCopy.copy(ByteArrayInputStream(input.toByteArray(Charsets.ISO_8859_1)), out, limit)
        return ok to out.toString(Charsets.ISO_8859_1)
    }

    @Test
    fun `forwards a normal single chunk body verbatim`() {
        val body = "5\r\nhello\r\n0\r\n\r\n"
        val (ok, out) = run(body)
        assertTrue(ok)
        assertEquals(body, out)
    }

    @Test
    fun `forwards multiple chunks verbatim`() {
        val body = "3\r\nabc\r\n3\r\ndef\r\n0\r\n\r\n"
        val (ok, out) = run(body)
        assertTrue(ok)
        assertEquals(body, out)
    }

    @Test
    fun `rejects when cumulative size exceeds the limit even though each chunk is small`() {
        // 每块 400 字节、共 4 块 = 1600 > 1024。单块都合法，只有累计才拦得住。
        val chunk = "a".repeat(400)
        val body = buildString {
            repeat(4) { append("190\r\n").append(chunk).append("\r\n") }
            append("0\r\n\r\n")
        }
        val (ok, _) = run(body)
        assertFalse("累计 1600 字节必须被拒", ok)
    }

    @Test
    fun `allows cumulative size exactly at the limit`() {
        val chunk = "a".repeat(256)
        // 4 × 256 = 1024 = 上限，应当放行。
        val body = buildString {
            repeat(4) { append("100\r\n").append(chunk).append("\r\n") }
            append("0\r\n\r\n")
        }
        val (ok, _) = run(body)
        assertTrue(ok)
    }

    @Test
    fun `rejects chunk data not followed by crlf`() {
        // 块尾是 "XX" 而不是 CRLF：原样转给上游就会被当成下一块长度或下个请求的开头。
        val (ok, out) = run("5\r\nhelloXX0\r\n\r\n")
        assertFalse(ok)
        // 关键：坏的那两个字节不能被转发出去。
        assertFalse(out.contains("helloXX"))
    }

    @Test
    fun `rejects invalid hex length line`() {
        val (ok, _) = run("zz\r\nabc\r\n0\r\n\r\n")
        assertFalse(ok)
    }

    @Test
    fun `rejects negative length`() {
        val (ok, _) = run("-5\r\nhello\r\n0\r\n\r\n")
        assertFalse(ok)
    }

    @Test
    fun `rejects oversized single chunk`() {
        val (ok, _) = run("100000\r\nabc\r\n0\r\n\r\n")
        assertFalse(ok)
    }

    @Test
    fun `forwards trailers after the final chunk`() {
        val body = "1\r\na\r\n0\r\nX-Trace: 1\r\n\r\n"
        val (ok, out) = run(body)
        assertTrue(ok)
        assertEquals(body, out)
    }

    @Test
    fun `rejects truncated body`() {
        val (ok, _) = run("5\r\nhel")
        assertFalse(ok)
    }
}
