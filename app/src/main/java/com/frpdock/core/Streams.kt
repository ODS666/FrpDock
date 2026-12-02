package com.frpdock.core

import java.io.ByteArrayOutputStream
import java.io.InputStream

/**
 * 限长读取。
 *
 * 为什么不用 `InputStream.readNBytes(n)`：它要 API 33，而本 App 的 minSdk 是 26。
 * Kotlin 的 `readBytes()` 又会把整个文件读进内存——用户在导入页选到 100MB 的日志
 * 就是一个 OOM。所以自己实现：最多读 [max] 字节，读满即停，剩下的不碰。
 *
 * 返回的数组长度 > [max] 表示「文件至少比 [max] 长」，调用方据此报"超过上限"，
 * 这样既不用读完整个文件，也能区分「正好等于上限」与「超了」。
 */
internal fun InputStream.readAtMost(max: Int): ByteArray {
    require(max >= 0) { "max 不能为负" }
    val out = ByteArrayOutputStream(minOf(max, 64 * 1024) + 1)
    val buf = ByteArray(16 * 1024)
    var total = 0
    while (total <= max) {
        val want = minOf(buf.size, max + 1 - total)
        if (want <= 0) break
        val n = read(buf, 0, want)
        if (n < 0) break
        out.write(buf, 0, n)
        total += n
    }
    return out.toByteArray()
}
