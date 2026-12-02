package com.frpdock.data

import android.content.Context
import android.util.Log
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
            json.decodeFromString(AppData.serializer(), f.readText())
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

    suspend fun save(data: AppData) = withContext(Dispatchers.IO) {
        mutex.withLock { saveLocked(data) }
    }

    private fun saveLocked(data: AppData) {
        val f = file()
        val tmp = File(f.parentFile, "$FILE_NAME.tmp")
        val text = json.encodeToString(AppData.serializer(), data)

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
            val data = json.decodeFromString(AppData.serializer(), b.readText())
            writeCurrent(data)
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
        val text = json.encodeToString(AppData.serializer(), data)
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