package com.frpdock.core.cert

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.system.Os
import android.util.Log
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File
import java.security.KeyStore
import java.security.PrivateKey
import java.util.Base64
import java.util.Date
import java.util.Locale
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * 证书库。设计稿 §1 / §5 / §6 的落盘契约：
 *
 * files/certs/<id>.crt      证书链 PEM（明文——链是公开信息）
 * files/certs/<id>.key.enc  私钥（AndroidKeyStore 的 AES-GCM 加密）
 * files/certs/index.json    元数据（**不含任何私钥派生材料**，它会随备份和日志外泄）
 *
 * 为什么私钥不直接放 Keystore 而要多包一层：
 * Keystore 能存私钥，但只能用硬件生成的密钥，无法导入用户自己的私钥。
 * 所以只能「硬件密钥加密用户私钥」，删除 = deleteEntry + 删文件 = 密文永久不可解。
 */
object CertStore {

    private const val TAG = "FrpDock/cert"
    private const val ALIAS_PREFIX = "cert_"
    private const val MAGIC = "FPDK"
    private const val VER: Byte = 1
    private const val IV_LEN = 12
    private const val TAG_BITS = 128

    private val json = Json { prettyPrint = true; encodeDefaults = true; ignoreUnknownKeys = true }

    private lateinit var certDir: File

    fun init(context: Context) {
        certDir = File(context.filesDir, "certs").apply { mkdirs() }
    }

    fun dir(): File = certDir

    fun indexFile(): File = File(certDir, "index.json")

    @Serializable
    data class CertSource(val kind: String = "pem", val fileName: String = "")

    @Serializable
    data class KeyInfo(
        val scheme: String = "keystore-gcm-v1",
        val alias: String,
        val size: Int = 0,
    )

    @Serializable
    data class CertEntry(
        val id: String,
        val name: String = "",
        val domains: List<String> = emptyList(),
        val notBefore: String = "",
        val notAfter: String = "",
        val selfSigned: Boolean = false,
        val chainCount: Int = 1,
        val keyAlg: String = "",
        val sigAlg: String = "",
        val sha256: String = "",
        val state: String = "active",
        val source: CertSource = CertSource(),
        val importedAt: String = "",
        val key: KeyInfo,
    ) {
        val expired: Boolean
            get() = runCatching {
                java.time.Instant.parse(notAfter).isBefore(java.time.Instant.now())
            }.getOrDefault(false)
    }

    @Serializable
    private data class CertIndex(val schema: Int = 1, val certs: List<CertEntry> = emptyList())

    // ------------------------------------------------------------------ 读写索引

    fun list(): List<CertEntry> {
        val f = indexFile()
        if (!f.exists()) return emptyList()
        // 注意：这里**不能**在解析失败时返回空表。
        // 空表会让下一次 import 的 saveIndex(list() + entry) 把整个索引覆盖成一条，
        // 用户的其它证书条目就此消失（私钥密文还在，但索引没了 = 全丢）。
        return runCatching { json.decodeFromString<CertIndex>(f.readText()).certs }
            .getOrElse { e ->
                Log.w(TAG, "index.json 损坏：${e.message}")
                throw IllegalStateException("证书索引损坏，请勿继续导入（避免覆盖既有证书）", e)
            }
    }

    private fun saveIndex(certs: List<CertEntry>) {
        writeAtomic(indexFile(), json.encodeToString(CertIndex(1, certs)).toByteArray())
    }

    // ------------------------------------------------------------------ 导入

    /**
     * 把一份已通过校验的材料入库。**调用方必须先跑 CertChecks 并确认没有 REJECT**。
     * 返回新条目；同名域名重复导入时生成新 id（设计稿 §7：不原地覆盖，
     * 否则 reload 失败时会留下「隧道指向一张库里已不存在的证书」的中间态）。
     */
    fun import(
        material: CertMaterial,
        domain: String?,
        fileName: String,
        displayName: String? = null,
    ): CertEntry {
        val leaf = material.leaf
        val id = "c_" + java.util.UUID.randomUUID().toString().replace("-", "").take(10)
        val alias = ALIAS_PREFIX + id
        val chainPem = material.chain.joinToString("") { pem("CERTIFICATE", it.encoded) }
        writeAtomic(File(certDir, "$id.crt"), chainPem.toByteArray())

        val pkcs8 = material.key.encoded
        val enc = encrypt(alias, id, pkcs8)
        // 密文也必须原子落盘：中断在主文件上留下半截会让 load() 解不开，而索引里已经有条目
        writeAtomic(File(certDir, "$id.key.enc"), enc)

        val fmt = java.time.format.DateTimeFormatter.ISO_INSTANT
        val entry = CertEntry(
            id = id,
            name = displayName ?: domain ?: certCn(leaf) ?: id,
            domains = CertChecks.dnsNames(leaf),
            notBefore = fmt.format(leaf.notBefore.toInstant()),
            notAfter = fmt.format(leaf.notAfter.toInstant()),
            selfSigned = CertChecks.checkChain(material.chain).level == Level.WARN &&
                material.chain.size == 1,
            chainCount = material.chain.size,
            keyAlg = keyAlgName(leaf),
            sigAlg = leaf.sigAlgName,
            sha256 = sha256Hex(leaf.encoded),
            state = "active",
            source = CertSource(material.sourceKind.name.lowercase(Locale.ROOT), fileName),
            importedAt = fmt.format(java.time.Instant.now()),
            key = KeyInfo(alias = alias, size = enc.size),
        )
        saveIndex(list() + entry)
        pkcs8.fill(0)
        Log.i(TAG, "导入证书 ${entry.id} domains=${entry.domains} 有效期 ${entry.notAfter}")
        return entry
    }

    /**
     * 删除一条证书。
     *
     * @param runDir materialize() 用的运行目录。**必须传**：明文私钥落在那里，
     *   不传就只删了库里的密文，磁盘上仍留一份可用的明文私钥（旧代码的 `run_$id.key`
     *   路径从来不存在，等于从来没清理过）。
     */
    fun delete(id: String, runDir: File? = null) {
        val entry = get(id)
        entry?.let {
            runCatching { keyStore().deleteEntry(it.key.alias) }
            File(certDir, "$id.crt").delete()
            File(certDir, "$id.key.enc").delete()
        }
        if (runDir != null) {
            overwriteAndDelete(File(runDir, "$id.key"))
            File(runDir, "$id.crt").delete()
        }
        saveIndex(list().filterNot { it.id == id })
    }

    /** 明文私钥擦除：先覆写同样长度的随机字节再删，缩短"删除后仍可恢复"的窗口。 */
    /** [overwriteAndDelete] 对服务层开放：服务停止时整目录清 run/certs。 */
    fun scrubRunCerts(dir: File) {
        dir.listFiles()?.forEach { if (it.isFile) overwriteAndDelete(it) }
    }

    private fun overwriteAndDelete(f: File) {
        if (!f.exists()) return
        val len = f.length().toInt().coerceAtLeast(1)
        runCatching {
            java.io.FileOutputStream(f).use { out ->
                val rnd = ByteArray(len)
                java.security.SecureRandom().nextBytes(rnd)
                out.write(rnd)
                out.flush()
                out.fd.sync()
            }
        }
        f.delete()
    }

    fun get(id: String?): CertEntry? = id?.let { list().firstOrNull { c -> c.id == it } }

    // ------------------------------------------------------------------ 解密 / 落盘

    data class Material(val chain: List<java.security.cert.X509Certificate>, val key: PrivateKey)

    /** 解密私钥 + 读证书链（供 TLS 终结器直接建 SSLContext，不落盘）。 */
    fun load(id: String): Material? {
        val entry = get(id) ?: return null
        val crtFile = File(certDir, "${entry.id}.crt")
        val encFile = File(certDir, "${entry.id}.key.enc")
        if (!crtFile.exists() || !encFile.exists()) {
            Log.w(TAG, "证书 ${entry.id} 材料缺失（crt=${crtFile.exists()} enc=${encFile.exists()}）")
            return null
        }
        return runCatching {
            val chain = readPemChain(crtFile.readBytes())
            val pkcs8 = decrypt(entry.key.alias, entry.id, encFile.readBytes())
            val key = readPrivate(pkcs8)
            pkcs8.fill(0)
            if (chain.isEmpty()) null else Material(chain, key)
        }.onFailure { Log.w(TAG, "解密 ${entry.id} 失败：${it.javaClass.simpleName}: ${it.message}") }
            .getOrNull()
    }

    /**
     * 落盘到 frpc 的 run 目录，供 `https2http` 插件使用（方案 A）。
     * 顺序必须是 .tmp → fsync → rename → chmod：先落盘后 reload，
     * 否则 frpc 读到不存在的 crtPath 会报 `load cert file failed` 而且不会回滚。
     */
    fun materialize(id: String, runDir: File): Pair<File, File>? {
        val m = load(id) ?: return null
        runDir.mkdirs()
        runCatching { Os.chmod(runDir.absolutePath, 448) } // 0700
        val crt = File(runDir, "$id.crt")
        val key = File(runDir, "$id.key")
        writeAtomic(crt, m.chain.joinToString("") { pem("CERTIFICATE", it.encoded) }.toByteArray())
        writeAtomic(key, pem("PRIVATE KEY", m.key.encoded).toByteArray())
        return crt to key
    }

    private fun writeAtomic(target: File, bytes: ByteArray) {
        val tmp = File(target.parentFile, target.name + ".tmp")
        java.io.FileOutputStream(tmp).use { out ->
            out.write(bytes)
            out.flush()
            out.fd.sync()
        }
        if (tmp.exists() && !tmp.renameTo(target)) {
            target.writeBytes(bytes)
            tmp.delete()
        }
        runCatching { Os.chmod(target.absolutePath, 384) } // 0600
    }

    private fun readPemChain(bytes: ByteArray): List<java.security.cert.X509Certificate> {
        val cf = java.security.cert.CertificateFactory.getInstance("X.509")
        return cf.generateCertificates(java.io.ByteArrayInputStream(bytes))
            .mapNotNull { it as? java.security.cert.X509Certificate }
    }

    private fun readPrivate(pkcs8: ByteArray): PrivateKey {
        val spec = java.security.spec.PKCS8EncodedKeySpec(pkcs8)
        for (alg in listOf("RSA", "EC", "Ed25519")) {
            runCatching { return java.security.KeyFactory.getInstance(alg).generatePrivate(spec) }
        }
        throw java.security.spec.InvalidKeySpecException("未知私钥算法")
    }

    // ------------------------------------------------------------------ AES-GCM

    private fun keyStore(): KeyStore = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }

    private fun secretKey(alias: String): SecretKey {
        val ks = keyStore()
        (ks.getEntry(alias, null) as? KeyStore.SecretKeyEntry)?.let { return it.secretKey }
        val gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        gen.init(
            KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                // 隧道要在锁屏、无人值守时自愈；要求解锁会让看门狗夜里重启失败。
                .setUserAuthenticationRequired(false)
                .build()
        )
        return gen.generateKey()
    }

    private fun aad(certId: String): ByteArray =
        "FPDK\u001Fv1\u001F$certId".toByteArray(Charsets.UTF_8)

    private fun encrypt(alias: String, certId: String, plain: ByteArray): ByteArray {
        val key = secretKey(alias)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key)
        cipher.updateAAD(aad(certId))
        val iv = cipher.iv
        val ct = cipher.doFinal(plain)
        require(iv.size == IV_LEN) { "GCM IV 长度异常 ${iv.size}" }
        return MAGIC.toByteArray(Charsets.US_ASCII) +
            byteArrayOf(VER, 0, 0, 0) +
            iv + ct
    }

    private fun decrypt(alias: String, certId: String, blob: ByteArray): ByteArray {
        require(blob.size > 4 + 4 + IV_LEN) { "密文太短" }
        val magic = String(blob, 0, 4, Charsets.US_ASCII)
        require(magic == MAGIC) { "文件头不是 $MAGIC" }
        val iv = blob.copyOfRange(8, 8 + IV_LEN)
        val ct = blob.copyOfRange(8 + IV_LEN, blob.size)
        val key = secretKey(alias)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(TAG_BITS, iv))
        cipher.updateAAD(aad(certId))
        return cipher.doFinal(ct)
    }

    // ------------------------------------------------------------------ 工具

    private fun pem(label: String, der: ByteArray): String {
        val b64 = Base64.getMimeEncoder(64, byteArrayOf('\n'.code.toByte())).encodeToString(der)
        return "-----BEGIN $label-----\n$b64\n-----END $label-----\n"
    }

    private fun sha256Hex(der: ByteArray): String =
        java.security.MessageDigest.getInstance("SHA-256").digest(der)
            .take(16).joinToString("") { "%02x".format(it) }

    private fun keyAlgName(cert: java.security.cert.X509Certificate): String =
        when (val pk = cert.publicKey) {
            is java.security.interfaces.RSAPublicKey -> "RSA-${pk.modulus.bitLength()}"
            is java.security.interfaces.ECPublicKey -> "EC-${pk.params.curve.field.fieldSize}"
            else -> pk.algorithm
        }

    private fun certCn(cert: java.security.cert.X509Certificate): String? =
        Regex("(?i)CN=([^,]+)").find(cert.subjectX500Principal.name)?.groupValues?.get(1)?.trim()

    fun humanDate(iso: String): String =
        runCatching {
            java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd", Locale.ROOT)
                .withZone(java.time.ZoneId.systemDefault())
                .format(java.time.Instant.parse(iso))
        }.getOrDefault(iso)

    fun nowIso(): String = java.time.format.DateTimeFormatter.ISO_INSTANT.format(Date().toInstant())
}