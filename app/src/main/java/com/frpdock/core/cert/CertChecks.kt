package com.frpdock.core.cert

import java.security.PrivateKey
import java.security.PublicKey
import java.security.SecureRandom
import java.security.Signature
import java.security.interfaces.ECPublicKey
import java.security.interfaces.RSAPublicKey
import java.security.spec.RSAPublicKeySpec
import java.security.KeyFactory
import java.security.interfaces.RSAPrivateCrtKey
import java.security.cert.X509Certificate
import java.util.Date
import java.util.Locale

/**
 * 设计稿 §4 的五项校验，顺序按成本从低到高，**前项失败不阻断后项**——
 * 用户要一次看到所有问题，而不是改一个、再跑一次、再看到下一个。
 */
enum class CheckItem { KEY_MATCH, VALIDITY, SAN, CHAIN, ALGO }

enum class Level { PASS, WARN, REJECT }

data class CheckResult(
    val item: CheckItem,
    val level: Level,
    val title: String,
    val detail: String,
)

data class MatchResult(val matched: Boolean, val detail: String)

object CertChecks {

    private val rnd = SecureRandom()

    // ------------------------------------------------------- 4.1 私钥 ↔ 证书

    /**
     * 主路径是 sign/verify 挑战——因为 JCA **没有**从 EC 私钥反推公钥点的 API，
     * 只做 SPKI 比对会在 EC 证书上静默退化成一无所知。
     * SPKI 快路只在「手头同时有公钥」时可用（RSA 私钥能推出模数与指数）。
     */
    fun keyMatches(key: PrivateKey, cert: X509Certificate): MatchResult {
        quickSpki(key, cert.publicKey)?.let { return it }
        return challenge(key, cert.publicKey)
    }

    private fun quickSpki(key: PrivateKey, pub: PublicKey): MatchResult? {
        if (key !is RSAPrivateCrtKey || pub !is RSAPublicKey) return null
        val derived = runCatching {
            KeyFactory.getInstance("RSA").generatePublic(RSAPublicKeySpec(key.modulus, key.publicExponent))
        }.getOrNull() ?: return null
        val same = derived.encoded.contentEquals(pub.encoded)
        return MatchResult(same, if (same) "SPKI 一致" else "SPKI 不一致（${fp(derived)} ≠ ${fp(pub)}）")
    }

    private fun challenge(key: PrivateKey, pub: PublicKey): MatchResult {
        val nonce = ByteArray(32).also { rnd.nextBytes(it) }
        val algos = when (key.algorithm.uppercase(Locale.ROOT)) {
            "RSA" -> listOf("SHA256withRSA")
            "EC", "ECDSA" -> listOf("SHA256withECDSA")
            "ED25519", "EDDSA" -> listOf("Ed25519")
            else -> emptyList()
        }
        if (algos.isEmpty()) {
            return MatchResult(false, "不支持的私钥算法 ${key.algorithm}，无法验证配对")
        }
        for (alg in algos) {
            val ok = runCatching {
                val s = Signature.getInstance(alg)
                s.initSign(key); s.update(nonce)
                val sig = s.sign()
                val v = Signature.getInstance(alg)
                v.initVerify(pub); v.update(nonce)
                v.verify(sig)
            }.getOrElse { false }
            if (ok) return MatchResult(true, "签名挑战通过（$alg）")
        }
        return MatchResult(false, "签名挑战未通过：私钥与证书不配对")
    }

    // ------------------------------------------------------------- 4.2 有效期

    fun checkValidity(cert: X509Certificate, now: Long = System.currentTimeMillis()): CheckResult {
        val nb = cert.notBefore.time
        val na = cert.notAfter.time
        val fmt = java.text.SimpleDateFormat("yyyy-MM-dd", Locale.ROOT)
        return when {
            now > na -> CheckResult(
                CheckItem.VALIDITY, Level.REJECT,
                "证书已于 ${fmt.format(Date(na))} 过期",
                "有效期 ${fmt.format(Date(nb))} → ${fmt.format(Date(na))}（UTC）。换新证书后在此点『替换』，隧道会自动指向新证书。"
            )
            now < nb && nb - now <= 24L * 3600 * 1000 -> CheckResult(
                CheckItem.VALIDITY, Level.WARN,
                "证书生效时间还在将来",
                "生效于 ${fmt.format(Date(nb))}。若设备时间准确就是签发方的时区漂移，24 小时内会自动对上。"
            )
            now < nb -> CheckResult(
                CheckItem.VALIDITY, Level.REJECT,
                "证书还没生效",
                "生效于 ${fmt.format(Date(nb))}。设备时间如果是错的，先把系统时间调对。"
            )
            else -> CheckResult(
                CheckItem.VALIDITY, Level.PASS, "有效期正常",
                "${fmt.format(Date(nb))} → ${fmt.format(Date(na))}"
            )
        }
    }

    // ---------------------------------------------------------- 4.3 SAN 覆盖

    /** RFC 6125 的精简实现。不要用 sun.* 的 HostnameChecker，那是内部 API。 */
    fun sanMatches(pattern: String, host: String): Boolean {
        val p = normalize(pattern)
        val h = normalize(host)
        if (p.isEmpty() || h.isEmpty()) return false
        if (p == h) return true
        if (!p.startsWith("*.")) return false
        if (p.count { it == '*' } != 1) return false
        val suffix = p.substring(2)
        if (suffix.isEmpty() || suffix.contains('*')) return false
        if (!h.endsWith(".$suffix")) return false
        val prefix = h.substring(0, h.length - suffix.length - 1)
        return prefix.isNotEmpty() && !prefix.contains('.')
    }

    fun normalize(s: String): String {
        var v = s.trim().lowercase(Locale.ROOT).trimEnd('.')
        if (v.any { it.code > 127 }) {
            v = runCatching { java.net.IDN.toASCII(v, java.net.IDN.ALLOW_UNASSIGNED) }.getOrDefault(v)
        }
        return v
    }

    fun dnsNames(cert: X509Certificate): List<String> =
        runCatching {
            cert.subjectAlternativeNames.orEmpty()
                .filter { it.size >= 2 && (it[0] as? Int) == 2 }
                .map { it[1].toString() }
        }.getOrDefault(emptyList())

    fun covers(cert: X509Certificate, host: String): Boolean {
        val names = dnsNames(cert)
        if (names.isNotEmpty()) return names.any { sanMatches(it, host) }
        // 只有完全没有 dNSName SAN 时才回退 CN（Chrome 58+ / Android 的行为）
        val cn = Regex("(?i)CN=([^,]+)").find(cert.subjectX500Principal.name)?.groupValues?.get(1)?.trim()
        return cn != null && sanMatches(cn, host)
    }

    fun checkSan(cert: X509Certificate, domain: String?): CheckResult {
        val names = dnsNames(cert)
        if (domain.isNullOrBlank()) {
            return CheckResult(
                CheckItem.SAN, Level.PASS, "证书域名",
                if (names.isEmpty()) "这张证书没有 SAN 域名（只有 CN），旧客户端可能不认。" else "SAN：${names.joinToString("、")}"
            )
        }
        val ok = covers(cert, domain)
        val shown = if (names.isEmpty()) "（无 SAN）" else names.joinToString("、")
        return if (ok) {
            CheckResult(CheckItem.SAN, Level.PASS, "覆盖 $domain", "SAN 现有：$shown")
        } else {
            CheckResult(
                CheckItem.SAN, Level.REJECT,
                "证书不覆盖 $domain",
                "SAN 现有：$shown。要么换证书，要么把域名改成列表里的一个。"
            )
        }
    }

    // ---------------------------------------------------------- 4.4 链完整性

    fun checkChain(chain: List<X509Certificate>): CheckResult {
        if (chain.isEmpty()) return CheckResult(CheckItem.CHAIN, Level.REJECT, "没有证书", "")
        var selfSigned = false
        var broken = false
        // 名字接得上 ≠ 真签过。旧实现只看 issuerDN/subjectDN，两张名字凑巧相同的假证书
        // 就能让"链完整"通过（而用户会以为这张证书能用于生产）。这里对每一环做真验签。
        for (i in chain.indices) {
            val c = chain[i]
            val issuerEqSubject = c.issuerX500Principal == c.subjectX500Principal
            if (i == chain.lastIndex) {
                if (issuerEqSubject) {
                    selfSigned = runCatching { c.verify(c.publicKey); true }.getOrDefault(false)
                } else {
                    broken = true
                }
            } else {
                val parent = chain[i + 1]
                if (c.issuerX500Principal != parent.subjectX500Principal) {
                    broken = true
                } else {
                    // 用上一级公钥验证本级签名；失败即是伪造/错配的链
                    val ok = runCatching { c.verify(parent.publicKey); true }.getOrDefault(false)
                    if (!ok) broken = true
                }
            }
        }
        return when {
            chain.size == 1 && selfSigned -> CheckResult(
                CheckItem.CHAIN, Level.WARN, "自签证书",
                "浏览器会提示不安全，但加密本身有效。自签可以正常用于本 App。"
            )
            broken -> CheckResult(
                CheckItem.CHAIN, Level.WARN, "中间证书可能缺失",
                "当前链只有 ${chain.size} 张，且顺序接不上。把 CA 给的 ca_bundle.crt 一起导入，或自查：openssl verify -CAfile chain.pem leaf.pem"
            )
            selfSigned -> CheckResult(
                CheckItem.CHAIN, Level.WARN, "链末端是自签根",
                "共 ${chain.size} 张：叶子 + 自签根。私有 CA 场景正常。"
            )
            else -> CheckResult(
                CheckItem.CHAIN, Level.PASS, "证书链完整",
                "共 ${chain.size} 张，末端为公共 CA。"
            )
        }
    }

    // -------------------------------------------------------- 4.5 算法与用途

    fun checkAlgo(cert: X509Certificate): CheckResult {
        // keyUsage：索引 0=digitalSignature、2=keyEncipherment、5=keyCertSign
        val ku = cert.keyUsage
        if (ku != null && !ku[0] && !ku[2]) {
            return CheckResult(
                CheckItem.ALGO, Level.REJECT, "这张证书不能做 TLS 服务端",
                "它的 keyUsage 既没有 digitalSignature 也没有 keyEncipherment。"
            )
        }
        val eku = runCatching { cert.extendedKeyUsage }.getOrNull()
        if (eku != null && eku.isNotEmpty()) {
            val serverAuth = "1.3.6.1.5.5.7.3.1"
            val anyEku = "2.5.29.37.0"
            if (serverAuth !in eku && anyEku !in eku) {
                return CheckResult(
                    CheckItem.ALGO, Level.REJECT, "证书用途不是服务端",
                    "extendedKeyUsage = ${eku.joinToString("、")}，缺 serverAuth。常见于只签了 clientAuth 的证书。"
                )
            }
        }
        val pk = cert.publicKey
        if (pk is RSAPublicKey && pk.modulus.bitLength() < 2048) {
            return CheckResult(CheckItem.ALGO, Level.REJECT, "RSA 密钥太短", "当前 ${pk.modulus.bitLength()} 位，最低 2048。")
        }
        if (pk is ECPublicKey) {
            val bits = pk.params.curve.field.fieldSize
            if (bits !in setOf(256, 384, 521)) {
                return CheckResult(CheckItem.ALGO, Level.REJECT, "EC 曲线不受支持", "当前 ${bits} 位曲线，只支持 P-256 / P-384 / P-521。")
            }
        }
        val sigAlg = cert.sigAlgName
        if (sigAlg.contains("SHA1", ignoreCase = true) || sigAlg.contains("MD5", ignoreCase = true)) {
            return CheckResult(CheckItem.ALGO, Level.REJECT, "签名算法太旧", "$sigAlg 已被 Android 7+ 的 TLS 栈拒绝。")
        }
        val bits = when (pk) {
            is RSAPublicKey -> "RSA-${pk.modulus.bitLength()}"
            is ECPublicKey -> "EC-${pk.params.curve.field.fieldSize}"
            else -> pk.algorithm
        }
        return CheckResult(CheckItem.ALGO, Level.PASS, "算法合规", "$bits / $sigAlg")
    }

    // ------------------------------------------------------------- 综合

    fun validate(material: CertMaterial, domain: String?): List<CheckResult> {
        val leaf = material.leaf
        val m = keyMatches(material.key, leaf)
        return listOf(
            CheckResult(
                CheckItem.KEY_MATCH, if (m.matched) Level.PASS else Level.REJECT,
                if (m.matched) "私钥与证书配对" else "私钥和证书不是一对",
                m.detail + if (m.matched) "" else "。常见原因：两个文件来自不同域名，或私钥是旧证书的。"
            ),
            checkValidity(leaf),
            checkSan(leaf, domain),
            checkChain(material.chain),
            checkAlgo(leaf),
        )
    }

    fun hasReject(results: List<CheckResult>) = results.any { it.level == Level.REJECT }

    private fun fp(key: PublicKey): String {
        val d = java.security.MessageDigest.getInstance("SHA-256").digest(key.encoded)
        return d.take(4).joinToString(":") { "%02x".format(it) }
    }
}