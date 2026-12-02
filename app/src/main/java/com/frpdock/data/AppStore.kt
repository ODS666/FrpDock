package com.frpdock.data

import android.content.Context
import android.util.Log
import com.frpdock.core.RuntimeState
import com.frpdock.core.model.AppData
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import java.io.File
import java.io.FileOutputStream

/**
 * tunnels.json 的读写。
 *
 * 三条规矩（都是丢过数据的教训）：
 * 1. 先写 .tmp → fsync → rename，绝不原地覆盖；rename 在同一分区是原子的。
 * 2. 每次成功写入后留一份 .bak，UI 的「撤销」直接读它。
 * 3. 读失败时不要静默返回空数据——那会让下一次保存把用户配置清空。
 *    这里抛异常，由调用方决定是提示还是回退到 .bak。
 */
object AppStore {

    private const val TAG = "FrpDock/Store"
    private const val FILE_NAME = "tunnels.json"

    private val json = Json {
        prettyPrint = true
        encodeDefaults = true
        ignoreUnknownKeys = true
    }

    private val mutex = Mutex()

    @Volatile
    private var dir: File? = null

    fun init(context: Context) {
        dir = File(context.filesDir, "config").apply { mkdirs() }
        // token 与配置分两个文件存：tunnels.json 是可读可导出的"公开信息"，
        // secrets.enc 由 AndroidKeyStore 加密。两者同时初始化，避免出现
        // "配置能读、token 读不出"的半初始化状态。
        SecretStore.init(context)
    }

    /** 把 secrets.enc 里的 token 装回配置；装不回来的列给调用方提示。 */
    private fun attachSecrets(data: AppData): AppData {
        val tokens = SecretStore.load()
        if (tokens.isEmpty()) return data
        return com.frpdock.core.TokenVault.merge(data, tokens)
    }

    private fun file(): File = File(requireNotNull(dir) { "AppStore.init 未调用" }, FILE_NAME)
    private fun backup(): File = File(file().parentFile, "$FILE_NAME.bak")

    suspend fun load(): AppData = withContext(Dispatchers.IO) {
        mutex.withLock { loadLocked() }
    }

    private fun loadLocked(): AppData {
        val f = file()
        if (!f.exists()) return AppData()
        return try {
            attachSecrets(json.decodeFromString(AppData.serializer(), f.readText()))
        } catch (t: Throwable) {
            Log.e(TAG, "解析 ${f.name} 失败：${t.message}")
            val b = backup()
            if (b.exists()) {
                Log.w(TAG, "回退到 .bak")
                json.decodeFromString(AppData.serializer(), b.readText())
            } else {
                throw t
            }
        }
    }

    /**
     * 当前代码能写的最高数据版本。
     *
     * 为什么要这个守卫：`ignoreUnknownKeys = true` 让「新版本 App 写的数据」在旧版本 App 里
     * 读起来毫无报错，但旧代码不认识 `extras`，下一次 persist 就会把它整段丢掉 ——
     * 用户降级一次安装，导入保留的配置就没了。所以读进来先看版本，比本机高就拒绝写入。
     */
    /** 本机能安全读写的最高内容版本。备份导入也要用它做前置判断。 */
    const val MAX_VERSION = 2

    /** 该数据能否被本机安全写回。false 时调用方只读展示，不落盘。 */
    fun isWritable(data: AppData): Boolean = data.version <= MAX_VERSION

    suspend fun save(data: AppData) = withContext(Dispatchers.IO) {
        mutex.withLock { saveLocked(data) }
    }

    private fun saveLocked(data: AppData) {
        // 守卫必须在这里，而不是只提供一个没人调的 isWritable()：
        // 数据比本机版本新时，本机的 json 配置里 ignoreUnknownKeys=true 会把新字段读丢，
        // 一旦写回就是"降级一次安装，导入保留的 extras 全没了"。宁可不写。
        if (!isWritable(data)) {
            Log.e(TAG, "拒绝写入：数据 version=" + data.version + " 高于本机支持的 " + MAX_VERSION)
            RuntimeState.log(
                "配置文件来自更新版本的 FrpDock（v" + data.version + "），本机为 v" + MAX_VERSION +
                    "，已停止写入以免丢字段。请升级后再改配置。",
                error = true,
            )
            return
        }
        val f = file()
        val tmp = File(f.parentFile, "$FILE_NAME.tmp")
        // 写出去的一律是最新版本的格式：老文件（version=1）读进来后第一次保存就升到 2。
        // 迁移本身是「加字段 + 给默认值」，所以不需要搬运代码。
        // token 不进 tunnels.json：写盘前摘掉，单独加密进 secrets.enc。
        // 顺序很重要——先写保险箱，再写配置；万一中间断电，配置里仍是空 token，
        // 下次读盘会从保险箱装回来，两者不会互相矛盾。
        val tokens = com.frpdock.core.TokenVault.extract(data)
        if (!SecretStore.save(tokens)) {
            RuntimeState.log("无法加密保存 token（系统密钥异常），本次改动未落盘。", error = true)
            return
        }
        val text = json.encodeToString(
            AppData.serializer(),
            com.frpdock.core.TokenVault.blank(data.copy(version = MAX_VERSION)),
        )

        FileOutputStream(tmp).use { out ->
            out.write(text.toByteArray(Charsets.UTF_8))
            out.flush()
            out.fd.sync()
        }
        if (f.exists()) {
            // 保留上一版，供「撤销」使用。两级备份：.bak1 是上一版，.bak2 是上上版。
            // 单级备份配合 undoLastSave 的旧写法只能撤一次，而且第二次会把备份本身覆盖掉。
            runCatching {
                val b1 = backup()
                val b2 = File(b1.parentFile, FILE_NAME + ".2")
                if (b1.exists()) b1.copyTo(b2, overwrite = true)
                f.copyTo(b1, overwrite = true)
            }
        }
        if (!tmp.renameTo(f)) {
            // 极少数文件系统上 rename 会失败，退化为覆盖写并删掉临时文件。
            f.writeText(text)
            tmp.delete()
        }
        Log.i(TAG, "saved ${text.length} chars, profiles=${data.profiles.size} tunnels=${data.tunnels.size}")
    }

    /**
     * 撤销上一次保存。
     *
     * 关键点：**不能复用 saveLocked**——它第一步就是把当前文件复制成备份，
     * 等于先用自己的备份覆盖掉真正要恢复的那份，结果只能撤一级，第二次撤销又把刚撤掉的内容写回去。
     * 这里走独立的 writeCurrent()，只写主文件，不动备份。
     */
    suspend fun undoLastSave(): AppData? = withContext(Dispatchers.IO) {
        mutex.withLock {
            val b = backup()
            if (!b.exists()) return@withLock null
            // .bak 里也没有 token（写盘时就摘掉了），必须从 secrets.enc 装回来，
            // 否则「撤销」会把手上的 token 一起撤成空字符串，下一次启动就连不上了。
            val data = attachSecrets(json.decodeFromString(AppData.serializer(), b.readText()))
            writeCurrent(com.frpdock.core.TokenVault.blank(data))
            // 恢复完成后把 .bak2 提升为 .bak1，让下一次撤销能继续往前走
            val b2 = File(b.parentFile, FILE_NAME + ".2")
            if (b2.exists()) b2.copyTo(b, overwrite = true) else b.delete()
            data
        }
    }

    /** 只写主文件（tmp → fsync → rename），不动任何备份。 */
    private fun writeCurrent(data: AppData) {
        val f = file()
        val tmp = File(f.parentFile, "$FILE_NAME.tmp")
        val text = json.encodeToString(
            AppData.serializer(),
            com.frpdock.core.TokenVault.blank(data),
        )
        FileOutputStream(tmp).use { out ->
            out.write(text.toByteArray(Charsets.UTF_8))
            out.flush()
            out.fd.sync()
        }
        if (!tmp.renameTo(f)) {
            f.writeText(text)
            tmp.delete()
        }
    }
}