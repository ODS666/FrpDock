package com.frpdock.data

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Log
import java.io.File
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json

/**
 * frps token 的加密落盘（`files/config/secrets.enc`）。
 *
 * 设计选择：
 * - 用 **AndroidKeyStore 里的对称密钥 + AES/GCM/NoPadding**。密钥由系统保管，
 *   不进 App 目录，也不进备份；`setUnlockedDeviceRequired(false)` 是有意的——
 *   看门狗在锁屏后仍要重启 frpc，那一步需要解出 token，设成 true 会静默起不来。
 * - 文件格式：`[12 字节 IV][密文+tag]`。IV 每次重新随机，AAD 绑一个固定串，
 *   防止把别的文件的密文挪过来当 token 用。
 * - 失败不抛给调用方：解不出来就当"没有 token"，让用户在界面上重填。
 *   抛异常会让整个配置读不出来，那比丢一个 token 严重得多。
 */
object SecretStore {

    private const val TAG = "FrpDock/Secret"
    private const val KEY_ALIAS = "frpdock.secrets.v1"
    private const val AAD = "FPDK\u241Ftoken\u241Fv1"
    private const val IV_BYTES = 12
    private const val TAG_BITS = 128

    private const val FILE_NAME = "secrets.enc"

    private val json = Json { ignoreUnknownKeys = true }
    private val mapSerializer = MapSerializer(String.serializer(), String.serializer())

    @Volatile
    private var dir: File? = null

    fun init(context: android.content.Context) {
        dir = File(context.filesDir, "config").apply { mkdirs() }
    }

    private fun file(): File = File(requireNotNull(dir) { "SecretStore.init 未调用" }, FILE_NAME)

    private fun key(): SecretKey {
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (ks.getEntry(KEY_ALIAS, null) as? KeyStore.SecretKeyEntry)?.let { return it.secretKey }
        val gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        gen.init(
            KeyGenParameterSpec.Builder(
                KEY_ALIAS,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
            )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                // 锁屏状态下也要能解：看门狗重启 frpc 时手机常常是锁着的。
                // setUnlockedDeviceRequired 是 API 28+；26/27 上默认就是"不需要解锁"，不调即可。
                .also { if (android.os.Build.VERSION.SDK_INT >= 28) it.setUnlockedDeviceRequired(false) }
                .setUserAuthenticationRequired(false)
                .build(),
        )
        return gen.generateKey()
    }

    /** 写入 token 表；传入空表时删除文件，不在磁盘上留一个"空保险箱"。 */
    fun save(tokens: Map<String, String>): Boolean {
        val f = file()
        if (tokens.isEmpty()) {
            f.delete()
            return true
        }
        return try {
            val plain = json.encodeToString(mapSerializer, tokens).toByteArray(Charsets.UTF_8)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, key())
            cipher.updateAAD(AAD.toByteArray(Charsets.UTF_8))
            val body = cipher.doFinal(plain)
            val out = ByteArray(IV_BYTES + body.size)
            System.arraycopy(cipher.iv, 0, out, 0, IV_BYTES)
            System.arraycopy(body, 0, out, IV_BYTES, body.size)

            val tmp = File(f.parentFile, "$FILE_NAME.tmp")
            tmp.writeBytes(out)
            if (!tmp.renameTo(f)) {
                f.writeBytes(out)
                tmp.delete()
            }
            true
        } catch (t: Throwable) {
            // 加密失败（Keystore 坏了）也不能让用户改不了配置：返回 false，调用方记日志。
            Log.e(TAG, "写入 secrets.enc 失败：${t.javaClass.simpleName}: ${t.message}")
            false
        }
    }

    /** 读出 token 表。文件不存在 / 解不开都返回空表。 */
    fun load(): Map<String, String> {
        val f = file()
        if (!f.exists()) return emptyMap()
        return try {
            val raw = f.readBytes()
            if (raw.size <= IV_BYTES) return emptyMap()
            val iv = raw.copyOfRange(0, IV_BYTES)
            val body = raw.copyOfRange(IV_BYTES, raw.size)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(TAG_BITS, iv))
            cipher.updateAAD(AAD.toByteArray(Charsets.UTF_8))
            val plain = cipher.doFinal(body).toString(Charsets.UTF_8)
            json.decodeFromString(mapSerializer, plain)
        } catch (t: Throwable) {
            Log.e(TAG, "解密 secrets.enc 失败：${t.javaClass.simpleName}: ${t.message}")
            com.frpdock.core.RuntimeState.log(
                "读不出加密的 token（系统密钥可能已重置），请到服务器设置里重新填写。",
                error = true,
            )
            emptyMap()
        }
    }

    /** 仅供"删除全部数据"用。 */
    fun clear() {
        file().delete()
    }
}
