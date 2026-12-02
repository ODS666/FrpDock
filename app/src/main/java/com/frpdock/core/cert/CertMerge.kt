package com.frpdock.core.cert

/**
 * 多选文件的合并逻辑。
 *
 * 单独抽出来是因为它是纯函数：用户一次选 `.crt` + `.key` 两个文件时，
 * 真正决定"能不能导入成功"的就是这里的排序与拼接。放在 UI 文件里
 * 既不好测，也不好复用（以后还要支持拖拽、分享导入）。
 */
object CertMerge {

    /** 是不是 PEM 文本（看开头有没有 -----BEGIN）。 */
    fun isPem(bytes: ByteArray): Boolean {
        val head = String(bytes, 0, minOf(bytes.size, 4096), Charsets.ISO_8859_1)
        return head.contains("-----BEGIN")
    }

    /**
     * 合并多选文件。
     *
     * - 全是 PEM：私钥段在前、证书段在后拼接。`CertImporter.parsePem` 本来就支持
     *   一个文件里同时有证书链和私钥，所以拼起来就能一次解析。
     * - 只有一个二进制（.pfx/.p12/DER）：直接用它。
     * - 多个二进制：合并不了，返回 null，让 UI 明确报错而不是悄悄只用第一个。
     * - 混合：忽略二进制、只用 PEM（用户多半是误选）。
     */
    fun merge(files: List<Pair<String, ByteArray>>): Pair<String, ByteArray>? {
        if (files.isEmpty()) return null
        val pems = files.filter { isPem(it.second) }
        val bins = files.filterNot { isPem(it.second) }

        if (pems.isEmpty()) return if (bins.size == 1) bins[0] else null

        val ordered = pems.sortedBy { (_, bytes) ->
            val text = String(bytes, 0, minOf(bytes.size, 4096), Charsets.ISO_8859_1)
            when {
                text.contains("PRIVATE KEY") -> 0
                text.contains("CERTIFICATE") -> 1
                else -> 2
            }
        }
        val joined = ordered.joinToString("\n") { String(it.second, Charsets.ISO_8859_1) }
        val name = if (ordered.size == 1) ordered[0].first else "证书 + 私钥（${ordered.size} 个文件）"
        return name to joined.toByteArray(Charsets.ISO_8859_1)
    }
}
