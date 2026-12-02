package com.frpdock.core

import java.io.InputStream
import java.io.OutputStream

/**
 * chunked 转发（请求体与响应体共用）。
 *
 * 为什么单独抽成对象而不是留在 [TlsTerminator] 里：这段逻辑全是字节级边界判断，
 * 最容易出的错（少校验一个 CRLF、漏了累计上限）在真机上极难复现，只有单测能锁住。
 * 它不依赖 socket、不依赖 Android，所以能直接进 JVM 测试。
 */
object ChunkedCopy {

    /** 单行（分块长度行 / trailer 行）的上限。超过就当作帧损坏。 */
    private const val MAX_LINE = 8192

    /**
     * 原样搬运分块数据：不改分块大小、不改 trailer。
     *
     * @return 是否读到并转发了完整的 0 块。false = 帧损坏或超限，调用方必须关闭连接，
     *   否则残余字节会被上游当成下一个请求解析（请求走私）。
     */
    fun copy(inp: InputStream, out: OutputStream, maxBytes: Long): Boolean {
        // 累计已转发的数据量。单块上限挡不住「每块 8KB × 无限多块」——
        // 分块传输本身不带总长，没有累计上限等于把 body 上限变成一句空话。
        var total = 0L
        while (true) {
            val line = readLine(inp) ?: return false
            out.write(line.toByteArray(Charsets.ISO_8859_1))
            out.flush()
            // 十六进制解析：`FFFFFFFF` 会溢出成负数、`-1` 也是负数，统一按损坏处理。
            val size = line.trim().substringBefore(';').trim().toLongOrNull(16) ?: return false
            if (size < 0 || size > maxBytes) return false
            if (size == 0L) {
                var trailerBytes = 0
                while (true) {
                    val t = readLine(inp) ?: return false
                    trailerBytes += t.length
                    if (trailerBytes > 8 * 1024) return false
                    out.write(t.toByteArray(Charsets.ISO_8859_1))
                    if (t == "\r\n" || t == "\n") break
                }
                out.flush()
                return true
            }
            if (total + size > maxBytes) return false
            total += size
            if (!copyExactly(inp, out, size)) return false

            val crlf = ByteArray(2)
            var got = 0
            while (got < 2) {
                val r = inp.read(crlf, got, 2 - got)
                if (r < 0) return false
                got += r
            }
            // 块尾必须是 CRLF。不校验就等于把这两个字节原样转给上游，
            // 上游可能把它当成下一块的长度前缀，或者当成下一个请求的开头。
            if (crlf[0] != '\r'.code.toByte() || crlf[1] != '\n'.code.toByte()) return false
            out.write(crlf)
            out.flush()
        }
    }

    /** 读一行（到 `\n` 为止，含 `\n`）。EOF 且已有内容时返回已有部分。 */
    private fun readLine(inp: InputStream): String? {
        val sb = StringBuilder()
        while (true) {
            val b = inp.read()
            if (b < 0) return if (sb.isEmpty()) null else sb.toString()
            sb.append(b.toChar())
            if (b == '\n'.code) return sb.toString()
            if (sb.length > MAX_LINE) return null
        }
    }

    /** 精确搬运 n 字节；流提前结束返回 false。 */
    private fun copyExactly(inp: InputStream, out: OutputStream, n: Long): Boolean {
        val buf = ByteArray(8192)
        var left = n
        while (left > 0) {
            val want = minOf(left, buf.size.toLong()).toInt()
            val r = inp.read(buf, 0, want)
            if (r < 0) return false
            out.write(buf, 0, r)
            left -= r
        }
        return true
    }
}
