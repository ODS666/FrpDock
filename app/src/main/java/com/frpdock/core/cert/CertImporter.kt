package com.frpdock.core.cert

import java.io.ByteArrayInputStream
import java.security.KeyFactory
import java.security.KeyStore
import java.security.PrivateKey
import java.security.cert.CertificateFactory
import android.util.Log
import java.security.cert.X509Certificate
import java.security.spec.PKCS8EncodedKeySpec
import java.util.Base64
import javax.crypto.EncryptedPrivateKeyInfo
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.PBEKeySpec

/**
 * 证书解析入口。设计稿 §2 的决策表在这里落地。
 *
 * 原则：
 * 1. **先看内容再看扩展名**——`.pfx` / `.pem` / `.txt` 都可能是同一种东西，扩展名在 Windows 上
 *    还经常被大写，按扩展名分支一定会错。
 * 2. 单文件上限 2 MiB（正常链 < 8 KB），超了直接拒，防止有人把整包 zip 拖进来。
 * 3. 错误必须是两级文案：第一段说人话，第二段给可复制的 openssl 命令。
 *    用户不是开发者，说「请转 PEM」等于没说。
 */
object CertImporter {

    const val MAX_BYTES = 2 * 1024 * 1024

    fun parse(bytes: ByteArray, fileName: String, password: CharArray?): CertMaterial {
        if (bytes.isEmpty()) throw CertParseException("EMPTY", "这个文件是空的", "换一个文件再试。")
        if (bytes.size > MAX_BYTES) {
            throw CertParseException(
                "TOO_BIG", "文件超过 2 MB",
                "证书链正常不到 8 KB。你选的可能是压缩包或整个备份目录，先解压再挑出 .pem / .pfx。"
            )
        }
        if (bytes.size >= 4 && bytes[0] == 0x50.toByte() && bytes[1] == 0x4B.toByte() &&
            bytes[2] == 0x03.toByte() && bytes[3] == 0x04.toByte()
        ) {
            throw CertParseException(
                "ZIP", "这是压缩包，不是证书",
                "请先解压，再导入里面的 .pem / .crt / .pfx。App 不解压 zip（避免路径穿越和压缩炸弹）。"
            )
        }

        val head = String(bytes, 0, minOf(bytes.size, 4096), Charsets.US_ASCII)
        return when {
            head.contains("-----BEGIN") -> parsePem(bytes, fileName, password)
            bytes[0] == 0x30.toByte() -> parseDerOrPkcs12(bytes, fileName, password)
            else -> throw CertParseException(
                "UNKNOWN", "认不出这是什么文件",
                "支持 PEM（-----BEGIN 开头）、PKCS#12（.pfx/.p12）、裸 DER 证书。"
            )
        }
    }

    // ---------------------------------------------------------------- PEM

    private val BLOCK = Regex(
        "-----BEGIN ([A-Z0-9 ]+)-----(.*?)-----END \\1-----",
        setOf(RegexOption.DOT_MATCHES_ALL)
    )

    private fun parsePem(bytes: ByteArray, fileName: String, password: CharArray?): CertMaterial {
        val text = String(bytes, Charsets.US_ASCII)
        val blocks = BLOCK.findAll(text).map { it.groupValues[1].trim() to it.groupValues[2] }.toList()
        if (blocks.isEmpty()) {
            throw CertParseException("PEM_EMPTY", "这个 PEM 里没有完整的一段", "文件可能被截断了，重新导出一份。")
        }

        val certs = ArrayList<X509Certificate>()
        val warnings = ArrayList<String>()
        var key: PrivateKey? = null
        var encryptedKeyBlock: String? = null
        val unknown = ArrayList<String>()

        for ((label, body) in blocks) {
            when (label) {
                "CERTIFICATE", "X509 CERTIFICATE", "TRUSTED CERTIFICATE" -> {
                    val der = decodeBody(body, fileName)
                    runCatching { certFactory().generateCertificate(ByteArrayInputStream(der)) as X509Certificate }
                        .onSuccess { certs += it }
                        .onFailure {
                            throw CertParseException("BAD_CERT", "有一张证书读不出来", "文件 '$fileName' 里的某段 CERTIFICATE 结构损坏。")
                        }
                }
                "PRIVATE KEY" -> key = key ?: readPkcs8(decodeBody(body, fileName))
                "RSA PRIVATE KEY" -> key = key ?: readPkcs1Rsa(decodeBody(body, fileName))
                "ENCRYPTED PRIVATE KEY" -> encryptedKeyBlock = body
                "EC PRIVATE KEY" -> key = key ?: readSec1Ec(decodeBody(body, fileName))
                "PUBLIC KEY", "PARAMETERS", "DH PARAMETERS", "EC PARAMETERS" -> Unit
                else -> unknown += label
            }
        }
        if (unknown.isNotEmpty()) {
            throw CertParseException(
                "UNSUPPORTED_BLOCK", "文件里有本机不认识的块：" + unknown.joinToString("、"),
                "常见于 OpenSSH 格式私钥（BEGIN OPENSSH PRIVATE KEY）。执行：\n" +
                    "openssl pkcs8 -topk8 -nocrypt -in old.key -out new.key\n再把 new.key 和证书一起导入。"
            )
        }

        if (key == null && encryptedKeyBlock != null) {
            key = readEncryptedPkcs8(decodeBody(encryptedKeyBlock, fileName), password)
        }

        if (certs.isEmpty()) {
            throw CertParseException("NO_CERT", "这个文件里没有证书", "只有私钥。请把 .crt / .pem 证书一起选上。")
        }
        if (key == null) {
            // 只有证书没有私钥：可能是用户只想看，但没私钥就不能做 TLS 服务端。
            throw CertParseException(
                "NO_KEY", "这个文件里没找到私钥",
                "只解析到 ${certs.size} 张证书。若私钥是单独文件，请把 .crt 和 .key 一起选中。"
            )
        }
        if (certs.size > 1) warnings += "文件里有 ${certs.size} 张证书，会用与私钥配对的那张当站点证书。"

        val leaf = pickLeaf(certs, key)
        val ordered = orderChain(leaf, certs)
        return CertMaterial(ordered, key, SourceKind.PEM, warnings)
    }

    private fun decodeBody(body: String, fileName: String): ByteArray =
        runCatching { Base64.getMimeDecoder().decode(body.replace(Regex("\\s"), "")) }
            .getOrElse {
                throw CertParseException("BAD_BASE64", "有一段内容不是合法 base64", "文件 '$fileName' 可能被编辑器改坏了。")
            }

    private fun readPkcs8(der: ByteArray): PrivateKey {
        val spec = PKCS8EncodedKeySpec(der)
        for (alg in listOf("RSA", "EC", "Ed25519", "DSA")) {
            runCatching { return KeyFactory.getInstance(alg).generatePrivate(spec) }
        }
        throw CertParseException(
            "BAD_KEY", "私钥读不出来",
            "可能是加密私钥但没标 ENCRYPTED。可以执行：openssl pkey -in old.key -out new.key 去掉口令后重试。"
        )
    }

    /**
     * 传统 `BEGIN RSA PRIVATE KEY` 是 PKCS#1 结构，JCA 只吃 PKCS#8，
     * 所以要手工套一层 PrivateKeyInfo（DER 极简编码，只有两种 tag）。
     */
    private fun readPkcs1Rsa(der: ByteArray): PrivateKey {
        val algId = byteArrayOf(
            0x30, 0x0D, 0x06, 0x09,
            0x2A, 0x86.toByte(), 0x48, 0x86.toByte(), 0xF7.toByte(), 0x0D, 0x01, 0x01, 0x01,
            0x05, 0x00
        )
        val body = derSeq(
            byteArrayOf(0x02, 0x01, 0x00) + algId + derOctet(der)
        )
        return runCatching { KeyFactory.getInstance("RSA").generatePrivate(PKCS8EncodedKeySpec(body)) }
            .getOrElse {
                throw CertParseException("BAD_RSA_KEY", "RSA 私钥结构不对", "重新用 openssl pkcs8 -topk8 -nocrypt -in old.key -out new.key 导出一份。")
            }
    }

    /**
     * 传统 `BEGIN EC PRIVATE KEY` 是 SEC1 结构（RFC 5915：SEQUENCE { version, privateKey OCTET STRING,
     * [0] parameters, [1] publicKey }），JCA 只吃 PKCS#8，所以手工套一层 PrivateKeyInfo，
     * 算法标识用命名曲线 id-ecPublicKey + 曲线 OID（从 SEC1 的 parameters 里原样搬）。
     */
    private fun readSec1Ec(der: ByteArray): PrivateKey {
        // 极简 DER 读取：只认 2 字节以内的长度
        fun rd(b: ByteArray, off: Int): Triple<Int, Int, Int> {
            val tag = b[off].toInt() and 0xFF
            var len = b[off + 1].toInt() and 0xFF
            var hdr = 2
            if (len and 0x80 != 0) {
                val n = len and 0x7F
                len = 0
                for (i in 0 until n) len = (len shl 8) or (b[off + 2 + i].toInt() and 0xFF)
                hdr = 2 + n
            }
            return Triple(tag, len, off + hdr)
        }
        return runCatching {
            // rd 返回 (tag, length, bodyOffset)；推进偏移必须用 bodyOffset + length
            val (_, seqLen, seqBody) = rd(der, 0)
            val seqEnd = seqBody + seqLen
            // version INTEGER
            val (_, verLen, verBody) = rd(der, seqBody)
            // privateKey OCTET STRING
            val (t1, l1, p1) = rd(der, verBody + verLen)
            check(t1 == 0x04)
            val priv = der.copyOfRange(p1, p1 + l1)
            // 找 [0] parameters（可选）
            var off = p1 + l1
            var params: ByteArray? = null
            while (off < seqEnd) {
                val (t, l, p) = rd(der, off)
                if (t == 0xA0) params = der.copyOfRange(p, p + l) // 已经是一个完整 DER 对象（OID 或 SEQ）
                off = p + l
            }
            // SEC1 里 [0] parameters 可省略（JDK 导出就省略）：按私钥字节长度推断命名曲线
            val curveOid = params ?: when (priv.size) {
                32 -> byteArrayOf(0x06, 0x08, 0x2A, 0x86.toByte(), 0x48, 0xCE.toByte(), 0x3D, 0x03, 0x01, 0x07) // prime256v1
                48 -> byteArrayOf(0x06, 0x05, 0x2B, 0x81.toByte(), 0x04, 0x00, 0x22) // secp384r1
                66 -> byteArrayOf(0x06, 0x05, 0x2B, 0x81.toByte(), 0x04, 0x00, 0x23) // secp521r1
                else -> throw IllegalArgumentException("未知曲线，私钥长度 " + priv.size)
            }
            val algId = derSeq(
                byteArrayOf(0x06, 0x07, 0x2A, 0x86.toByte(), 0x48, 0xCE.toByte(), 0x3D, 0x02, 0x01) + curveOid
            )
            // RFC 5958：PKCS#8 的 privateKey 字段对 EC 必须是完整 SEC1 SEQUENCE（version+私有键），不能只放裸字节
            val sec1 = derSeq(byteArrayOf(0x02, 0x01, 0x01) + derOctet(priv))
            val body = derSeq(byteArrayOf(0x02, 0x01, 0x00) + algId + derOctet(sec1))
            KeyFactory.getInstance("EC").generatePrivate(PKCS8EncodedKeySpec(body))
        }.getOrElse {
            throw CertParseException("BAD_EC_KEY", "EC 私钥结构不对", "执行：openssl pkcs8 -topk8 -nocrypt -in old.key -out new.key 转成 PKCS#8 后重试。")
        }
    }

    private fun readEncryptedPkcs8(der: ByteArray, password: CharArray?): PrivateKey {
        if (password == null || password.isEmpty()) {
            throw CertParseException("NEED_PASSWORD", "这把私钥有口令", "请输入私钥口令。如果确实没有口令，选「没有口令」再试一次。")
        }
        val info = runCatching { EncryptedPrivateKeyInfo(der) }.getOrElse {
            throw CertParseException("BAD_ENCRYPTED_KEY", "加密私钥块损坏", "重新导出一次。")
        }
        val alg = info.algName
        // JDK 支持的 PBES2 组合足够覆盖 OpenSSL 1.1+ / Windows 现代导出；
        // PBES1（RC2-40 / DES）在 Android 上不可用，只能明确告知转 PEM。
        return runCatching {
            val factory = SecretKeyFactory.getInstance(alg)
            val key = factory.generateSecret(PBEKeySpec(password))
            val cipher = javax.crypto.Cipher.getInstance(alg)
            cipher.init(javax.crypto.Cipher.DECRYPT_MODE, key, info.algParameters)
            readPkcs8(info.getKeySpec(cipher).encoded)
        }.getOrElse {
            throw CertParseException(
                "KEY_DECRYPT_FAILED", "私钥口令不对，或这把私钥用了老式加密",
                "先确认口令。若确认没错，说明它用了 RC2/RC4 老算法（Java 不支持），请在文件所在目录执行：\n" +
                    "openssl pkcs8 -topk8 -nocrypt -in old.key -out new.key\n然后把 new.key 和证书一起导入。"
            )
        }
    }

    // ------------------------------------------------------------ DER / PKCS#12

    private fun parseDerOrPkcs12(bytes: ByteArray, fileName: String, password: CharArray?): CertMaterial {
        // 先当 PKCS#12 试：它是本 App 最常见的「一个文件包含证书+私钥」形态。
        // 只在「用户没输口令」时才尝试空口令；用户输错口令不能悄悄用空口令打开（那等于绕过了口令）。
        val candidates: List<CharArray?> = when {
            password == null -> listOf(null, CharArray(0))
            else -> listOf(password)
        }
        var lastError: Exception? = null
        for (pwd in candidates) {
            try {
                return readPkcs12(bytes, pwd)
            } catch (e: CertParseException) {
                if (e.code == "NEED_PASSWORD" && password != null) throw e
                lastError = e
            } catch (e: Exception) {
                lastError = e
            }
        }
        // 再试裸 DER：只有证书，或者只有 PKCS#8 私钥
        runCatching {
            val cert = certFactory().generateCertificate(ByteArrayInputStream(bytes)) as X509Certificate
            throw CertParseException(
                "ONLY_CERT", "这是证书，还差私钥",
                "解析到「${cert.subjectX500Principal.name}」。请把配对的私钥文件一起选上。"
            )
        }
        runCatching { readPkcs8(bytes) }.onSuccess {
            throw CertParseException("ONLY_KEY", "这是私钥，还差证书", "请把 .crt / .pem 证书一起选上。")
        }
        throw CertParseException(
            "P12_FAILED", "这个 .pfx/.p12 打不开",
            "两种可能：①口令不对；②它用了老式加密（RC2/RC4，Java 不支持）。\n" +
                "判别：openssl pkcs12 -info -noout -in old.pfx\n" +
                "若是老式加密，执行：openssl pkcs12 -legacy -in old.pfx -nodes -out old.pem\n" +
                "（在文件所在目录执行，会要口令）然后把 old.pem 导入。${lastError?.message?.let { "\n底层信息：$it" } ?: ""}"
        )
    }

    private fun readPkcs12(bytes: ByteArray, password: CharArray?): CertMaterial {
        val store = KeyStore.getInstance("PKCS12")
        try {
            store.load(ByteArrayInputStream(bytes), password)
        } catch (e: java.io.IOException) {
            throw CertParseException("NEED_PASSWORD", "这个 .pfx 需要口令（或口令不对）", "请输入导出时设置的口令。")
        }
        var entry: KeyStore.PrivateKeyEntry? = null
        var certOnly = 0
        for (alias in store.aliases()) {
            when (val e = store.getEntry(alias, password?.let { KeyStore.PasswordProtection(it) })) {
                is KeyStore.PrivateKeyEntry -> if (entry == null) entry = e
                is KeyStore.TrustedCertificateEntry -> certOnly++
            }
        }
        val e = entry ?: throw CertParseException(
            "P12_NO_KEY", if (certOnly > 0) "这个 .pfx 里没有私钥" else "这个 .pfx 里没有证书",
            "它是「只含证书」的导出（常见于只导出公钥）。请重新导出时勾选「导出私钥」。"
        )
        val chain = e.certificateChain.mapNotNull { it as? X509Certificate }
        if (chain.isEmpty()) throw CertParseException("P12_EMPTY_CHAIN", ".pfx 里的证书链是空的", "重新导出。")
        val leaf = pickLeaf(chain, e.privateKey)
        return CertMaterial(orderChain(leaf, chain), e.privateKey, SourceKind.PKCS12)
    }

    // ---------------------------------------------------------------- 工具

    private fun certFactory() = CertificateFactory.getInstance("X.509")

    /** 找出与私钥配对的那张证书；全都不配对就返回第一张，交给 §4.1 的校验去报错。 */
    private fun pickLeaf(certs: List<X509Certificate>, key: PrivateKey): X509Certificate =
        certs.firstOrNull { CertChecks.keyMatches(key, it).matched } ?: certs.first()

    /** 叶子在前，其余按 issuer/subject 串起来，串不上的追加在后面。 */
    private fun orderChain(leaf: X509Certificate, all: List<X509Certificate>): List<X509Certificate> {
        val out = ArrayList<X509Certificate>()
        out += leaf
        var cur = leaf
        val pool = all.filter { it != leaf }.toMutableList()
        while (pool.isNotEmpty()) {
            val next = pool.firstOrNull { it.subjectX500Principal == cur.issuerX500Principal }
            if (next == null) break
            out += next
            pool.remove(next)
            cur = next
        }
        out += pool
        return out
    }

    private fun derLen(n: Int): ByteArray = when {
        n < 0x80 -> byteArrayOf(n.toByte())
        n < 0x100 -> byteArrayOf(0x81.toByte(), n.toByte())
        n < 0x10000 -> byteArrayOf(0x82.toByte(), (n shr 8).toByte(), n.toByte())
        else -> byteArrayOf(0x83.toByte(), (n shr 16).toByte(), (n shr 8).toByte(), n.toByte())
    }

    private fun derSeq(content: ByteArray): ByteArray =
        byteArrayOf(0x30) + derLen(content.size) + content

    private fun derOctet(content: ByteArray): ByteArray =
        byteArrayOf(0x04) + derLen(content.size) + content
}

enum class SourceKind { PEM, PKCS12, DER }

data class CertMaterial(
    /** 叶子证书在第一位。 */
    val chain: List<X509Certificate>,
    val key: PrivateKey,
    val sourceKind: SourceKind,
    val warnings: List<String> = emptyList(),
) {
    val leaf: X509Certificate get() = chain.first()
}

class CertParseException(val code: String, val title: String, val detail: String) : Exception(title)