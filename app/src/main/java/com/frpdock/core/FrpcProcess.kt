package com.frpdock.core

import android.content.Context
import android.util.Log
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * frpc 子进程的最小封装（M1 版）。
 *
 * 关键点（每一条都对应一次踩坑，见 docs/design/02-runtime-frpc.md 与 docs/BUILD-NOTES.md）：
 * 1. 二进制从 `nativeLibraryDir/libfrpc.so` 取——这是 Android 上唯一允许 exec 的位置；
 *    应用主目录（files/）在 Android 10+ 被 SELinux 禁止执行，chmod 也救不回来。
 * 2. `directory(workDir)` 必须设，因为 frpc 的 `includes` 相对路径以**进程 CWD** 为基准；
 *    不设的话 proxies.d 下的片段全部匹配不到，frpc 会「零代理上线」且不报错。
 * 3. stdout/stderr 合并读，按行回调，避免管道写满导致 frpc 阻塞。
 * 4. `--strict-config` 是**命令行开关**（默认 true），写进 toml 无效——实测 0.72。
 *    含未识别字段时必须把 `--strict-config=false` 追加到参数里，否则 frpc 直接退出。
 * 5. 启动前先用 `frpc verify -c` 做离线预检：不需要连服务器，exit 0/1 + 精确错误文本。
 */
class FrpcProcess(
    private val binary: File,
    private val workDir: File,
    private val extraArgs: List<String> = listOf("-c", "frpc.toml"),
    /** 配置里含未识别字段时置 true，追加 `--strict-config=false`。 */
    private val relaxedStrictConfig: Boolean = false,
) {

    @Volatile
    private var proc: Process? = null

    /** 子进程 pid。Android 的 java.lang.Process 没有 pid()（Java 9 才有），这里用 UNIXProcess/ProcessImpl
     *  的内部字段反射拿；拿不到返回 null，调用方必须容忍 null。 */
    fun pid(): Int? = runCatching {
        val p = proc?.takeIf { it.isAlive } ?: return null
        val f = p.javaClass.getDeclaredField("pid")
        f.isAccessible = true
        f.getInt(p)
    }.getOrNull()

    @Volatile
    var exitCode: Int? = null
        private set

    val isAlive: Boolean
        get() = proc?.isAlive == true

    fun start(onLine: (String) -> Unit, onExit: (Int) -> Unit) {
        val cmd = buildList {
            add(binary.absolutePath)
            addAll(extraArgs)
            if (relaxedStrictConfig) add("--strict-config=false")
        }
        Log.i(TAG, "exec: ${com.frpdock.core.Redact.redact(cmd.joinToString(" "))} (cwd=${workDir.absolutePath})")

        val pb = ProcessBuilder(cmd)
            .directory(workDir)
            .redirectErrorStream(true)

        // 让 frpc 的输出不被 locale 影响，且不缓冲。
        pb.environment()["LANG"] = "C.UTF-8"

        val p = pb.start()
        proc = p

        Thread({
            try {
                p.inputStream.bufferedReader().useLines { lines ->
                    lines.forEach { line -> onLine(line) }
                }
            } catch (t: Throwable) {
                Log.w(TAG, "read loop ended: ${t.message}")
            }
        }, "frpc-stdout").apply { isDaemon = true }.start()

        Thread({
            val code = try {
                p.waitFor()
            } catch (t: InterruptedException) {
                Thread.currentThread().interrupt()
                -1
            }
            exitCode = code
            proc = null
            onExit(code)
        }, "frpc-waiter").apply { isDaemon = true }.start()
    }

    /** 优雅停止：SIGTERM → 3s → SIGKILL。 */
    fun stop() {
        val p = proc ?: return
        p.destroy()
        if (!p.waitFor(3, TimeUnit.SECONDS)) {
            p.destroyForcibly()
        }
        proc = null
    }

    companion object {
        private const val TAG = "FrpDock/FrpcProcess"
        private const val BINARY_NAME = "libfrpc.so"

        /** `frpc verify -c` 的结果。 */
        data class VerifyResult(val ok: Boolean, val message: String)

        /**
         * 离线校验配置。**不启动服务、不连 frps**，纯语法/语义检查。
         * 实测（0.72）：成功 exit 0 + "frpc: the configuration file ... syntax is ok"；
         * 失败 exit 1 + 精确原因，如 "proxy x: subdomain and custom domains should not be both empty"。
         */
        fun verify(binary: File, workDir: File, configName: String = "frpc.toml"): VerifyResult {
            return try {
                val p = ProcessBuilder(binary.absolutePath, "verify", "-c", configName)
                    .directory(workDir)
                    .redirectErrorStream(true)
                    .start()
                val out = p.inputStream.bufferedReader().readText().trim()
                val finished = p.waitFor(10, TimeUnit.SECONDS)
                if (!finished) {
                    p.destroyForcibly()
                    return VerifyResult(false, "verify timed out")
                }
                VerifyResult(p.exitValue() == 0, out)
            } catch (t: Throwable) {
                VerifyResult(false, "verify failed: ${t.message}")
            }
        }

        /**
         * 定位可执行文件。优先 nativeLibraryDir（正式路径）；
         * 若缺失返回 null，由调用方决定提示文案，绝不回退到 files/ 下的副本
         * ——那条路在 Android 10+ 必然失败。
         */
        fun resolveBinary(context: Context): File? {
            val candidate = File(context.applicationInfo.nativeLibraryDir, BINARY_NAME)
            if (!candidate.isFile) {
                Log.e(TAG, "missing binary: ${candidate.absolutePath}")
                return null
            }
            if (!candidate.canExecute()) {
                // useLegacyPackaging=true 时不应发生；发生即说明打包配置错了。
                Log.e(TAG, "binary not executable: ${candidate.absolutePath}")
                return null
            }
            return candidate
        }

        /**
         * 准备工作目录与主配置。M1 只写一份最小配置，够验证「能连上 frps」。
         * 真实渲染在 M2 由 ConfigRenderer 负责。
         */
        fun prepareWorkDir(context: Context): File {
            val dir = File(context.filesDir, "frpc")
            File(dir, "proxies.d").mkdirs()

            val mainConfig = File(dir, "frpc.toml")
            if (!mainConfig.exists()) {
                mainConfig.writeText(MINIMAL_CONFIG)
                mainConfig.setReadable(false, false)
                mainConfig.setReadable(true, true)
            }
            return dir
        }

        /**
         * 最小可用配置。serverAddr 用占位值，M1 阶段由使用者手动改成自己的 frps。
         * `loginFailExit = false` 是保活第一道保险：frps 暂时不可用时 frpc 不退出。
         */
        private val MINIMAL_CONFIG = """
            serverAddr = "127.0.0.1"
            serverPort = 7000
            loginFailExit = false

            auth.method = "token"
            auth.token = "CHANGE_ME"

            transport.tls.enable = true
            transport.tcpMux = true

            log.to = "console"
            log.level = "info"

            webServer.addr = "127.0.0.1"
            webServer.port = 7400

            includes = ["proxies.d/*.toml"]
        """.trimIndent()
    }
}
