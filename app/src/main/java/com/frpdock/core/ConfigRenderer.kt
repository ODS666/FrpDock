package com.frpdock.core

import com.frpdock.core.model.ProxyType
import com.frpdock.core.model.ServerProfile
import com.frpdock.core.model.TunnelSpec

/**
 * 把内存里的模型渲染成 frpc 0.72 能吃的 TOML。
 *
 * 两条硬约束（实测得来，别改）：
 * 1. `includes` 是**相对进程 CWD** 的路径 → 片段目录必须与 frpc 的工作目录同级，
 *    并且启动时 `ProcessBuilder.directory(...)` 必须指到同一个目录。
 * 2. `--strict-config` 是命令行开关而不是配置项；渲染器只管生成合法 TOML，
 *    含未知字段时的降级由 FrpcProcess 追加参数完成。
 *
 * TOML 顺序要求：顶层键必须写在所有表（[table]）之前，否则解析器会把它归进上一张表。
 */
object ConfigRenderer {

    const val MAIN_CONFIG = "frpc.toml"
    const val PROXY_DIR = "proxies.d"
    const val ADMIN_PORT = 7400

    /** renderCommon 自己负责的顶层键，extras 里出现同名键时必须跳过。 */
    private val COMMON_KNOWN = setOf(
        "serverAddr", "serverPort", "user", "dnsServer", "loginFailExit",
        "udpPacketSize", "includes", "auth", "transport", "log", "webServer",
    )

    fun renderCommon(profile: ServerProfile, adminPort: Int = ADMIN_PORT): String = buildString {
        appendLine("# 由 FrpDock 生成，请勿手工编辑：每次启动都会覆盖。")
        appendLine("# server: ${profile.name.commentSafe()}")
        appendLine("serverAddr = \"${profile.addr.esc()}\"")
        appendLine("serverPort = ${profile.port}")
        // user 与 dnsServer 都是顶层键，必须写在所有表之前。
        // 不写 user 会被第三方 frps 判成"未授权客户端"，这是最常被忽略的一条。
        profile.user.takeIf { it.isNotBlank() }?.let { appendLine("user = \"${it.esc()}\"") }
        profile.dnsServer.takeIf { it.isNotBlank() }?.let { appendLine("dnsServer = \"${it.esc()}\"") }
        appendLine("loginFailExit = false")
        appendLine("udpPacketSize = 1500")
        appendLine("includes = [\"$PROXY_DIR/*.toml\"]")
        // 顶层 extras 必须在任何 [表] 之前；写在其后就不再是顶层键。
        appendExtras(profile.extras, COMMON_KNOWN)
        appendLine()
        appendLine("[auth]")
        appendLine("method = \"token\"")
        appendLine("token = \"${profile.token.esc()}\"")
        appendLine()
        appendLine("[transport]")
        appendLine("tcpMux = ${profile.tcpMux}")
        // 心跳走的是已建连接的应用层 ping（不新开 TCP），默认 30s / 超时 90s。
        // 显式写出来是为了让设置页的"刷新间隔"不会被人误当成心跳 —— 那个只是本机查 admin API。
        appendLine("heartbeatInterval = 30")
        appendLine("heartbeatTimeout = 90")
        // 登录失败后的重连间隔。frp 默认 1s，第三方 frps 把频繁失败登录当爆破，直接按 IP 封 30 分钟。
        // 拉到 30s：正常断网恢复最多多等半分钟，但不会把封禁时间越撞越长。
        appendLine("dialServerTimeout = 10")
        if (profile.protocol.isNotBlank() && profile.protocol != "tcp") {
            appendLine("protocol = \"${profile.protocol.esc()}\"")
        }
        if (profile.poolCount > 0) appendLine("poolCount = ${profile.poolCount}")
        appendLine()
        appendLine("[transport.tls]")
        appendLine("enable = ${profile.useTls}")
        profile.disableCustomTLSFirstByte?.let { appendLine("disableCustomTLSFirstByte = $it") }
        appendLine()
        appendLine("[log]")
        appendLine("to = \"console\"")
        // warn：登录成功/失败、代理启停、本地连接失败都在这级以上；info 级别还包含
        // 每条 work connection 的建立流水，公网被扫时一秒十几行，排障时反而看不见重点。
        appendLine("level = \"warn\"")
        appendLine()
        appendLine("[webServer]")
        appendLine("addr = \"127.0.0.1\"")
        appendLine("port = $adminPort")
        // 口令为空时不渲染 user/password：frpc 遇到只写 user 不写 password 会启动失败。
        if (profile.adminPassword.isNotEmpty()) {
            appendLine("user = \"frpdock\"")
            appendLine("password = \"${profile.adminPassword.esc()}\"")
        }
    }

    /**
     * 单条隧道的片段。返回 null 表示这条隧道当前不该出现在 proxies.d 里
     * （停用、或者缺必填项）。
     *
     * @param certFiles 给 certId 取出「已落盘的 crt 与 key 的绝对路径」；
     *   由仓库层在渲染前把证书从证书库解密到 run 目录后提供。
     */
    fun renderTunnel(t: TunnelSpec, certFiles: ((String) -> Pair<String, String>?)? = null): String? {
        if (!t.enabled) return null
        return when (t.type) {
            ProxyType.TCP, ProxyType.UDP -> renderPortProxy(t)
            ProxyType.HTTP -> renderHttpProxy(t)
            ProxyType.HTTPS -> renderHttpsProxy(t, certFiles)
        }
    }

    /** 代理层各渲染器自己负责的键，extras 里出现同名键时必须跳过。 */
    private val PROXY_KNOWN = setOf(
        "name", "type", "localIP", "localPort", "remotePort", "customDomains",
        "subdomain", "transport", "plugin",
    )

    /**
     * 把导入时保留的未知键原样写回。
     *
     * 两条硬约束：
     * 1. **位置**：必须写在本表所有已知键之后、任何子表（[proxies.transport]、
     *    [proxies.plugin]）之前。表头一旦出现，后面的键就归那张子表，位置错了语义就变了。
     * 2. **不覆盖已知键**：万一某个 extras 的键和已知键同名（例如老版本存过的 type），
     *    跳过它——否则同一张表里出现两个同名键，TOML 解析直接报重复键。
     */
    private fun StringBuilder.appendExtras(extras: Map<String, String>, known: Set<String> = emptySet()) {
        val usable = extras.filterKeys { it !in known && it.isNotBlank() }
        if (usable.isEmpty()) return
        for ((k, literal) in usable) {
            appendLine("${com.frpdock.core.toml.TomlWrite.bareKey(k)} = $literal")
        }
    }

    /**
     * 代理级传输选项。
     *
     * TOML 里 `[proxies.transport]` 挂在**最近的那个** `[[proxies]]` 上，所以必须紧跟在该条
     * 代理的字段后面；两个值都未设置时不写这一段，避免把 frpc 默认值覆盖成显式 false。
     */
    private fun StringBuilder.appendProxyTransport(t: TunnelSpec) {
        val enc = t.useEncryption
        val cmp = t.useCompression
        if (enc == null && cmp == null) return
        appendLine()
        appendLine("[proxies.transport]")
        enc?.let { appendLine("useEncryption = $it") }
        cmp?.let { appendLine("useCompression = $it") }
    }

    private fun renderPortProxy(t: TunnelSpec): String? {
        val remote = t.remotePort ?: return null
        if (t.localPort <= 0) return null
        // TLS 终结模式：frpc 指向终结器，终结器再转给真正的 localPort。
        val exposePort = if (t.tlsTerminate) (t.tlsPort ?: return null) else t.localPort
        return buildString {
            appendLine("[[proxies]]")
            appendLine("name = \"${t.name.esc()}\"")
            appendLine("type = \"${t.type.name.lowercase()}\"")
            appendLine("localIP = \"${if (t.tlsTerminate) "127.0.0.1" else t.localIp.esc()}\"")
            appendLine("localPort = $exposePort")
            appendLine("remotePort = $remote")
            if (t.tlsTerminate) {
                appendLine("# 本机 TLS 终结（证书 ${t.certId.orEmpty().commentSafe()}）→ ${t.localIp.commentSafe()}:${t.localPort}")
            }
            appendExtras(t.extras, PROXY_KNOWN)
            appendProxyTransport(t)
        }
    }

    private fun renderHttpProxy(t: TunnelSpec): String? {
        if (t.localPort <= 0) return null
        val domains = t.customDomains.filter { it.isNotBlank() }
        if (domains.isEmpty() && t.subdomain.isNullOrBlank()) return null
        return buildString {
            appendLine("[[proxies]]")
            appendLine("name = \"${t.name.esc()}\"")
            appendLine("type = \"http\"")
            appendLine("localIP = \"${t.localIp.esc()}\"")
            appendLine("localPort = ${t.localPort}")
            if (domains.isNotEmpty()) {
                appendLine("customDomains = [${domains.joinToString(", ") { "\"${it.esc()}\"" }}]")
            }
            t.subdomain?.takeIf { it.isNotBlank() }?.let { appendLine("subdomain = \"${it.esc()}\"") }
            appendExtras(t.extras, PROXY_KNOWN)
            appendProxyTransport(t)
        }
    }

    /**
     * 外网 HTTPS → 本地 HTTP，证书在手机上。
     *
     * 注意 frp 的命名：这个方向叫 `https2http`（不是 http2https）。
     * 插件型代理不能写 localIP/localPort，本地地址进 plugin.localAddr。
     */
    private fun renderHttpsProxy(t: TunnelSpec, certFiles: ((String) -> Pair<String, String>?)?): String? {
        if (t.localPort <= 0) return null
        val domains = t.customDomains.filter { it.isNotBlank() }
        if (domains.isEmpty() && t.subdomain.isNullOrBlank()) return null
        // 证书来源：优先证书库（certId → 已落盘的绝对路径），退化到手工填的路径。
        val pair = t.certId?.let { id -> certFiles?.invoke(id) }
        val crt = pair?.first ?: t.crtPath
        val key = pair?.second ?: t.keyPath
        if (crt.isNullOrBlank() || key.isNullOrBlank()) return null
        return buildString {
            appendLine("[[proxies]]")
            appendLine("name = \"${t.name.esc()}\"")
            appendLine("type = \"https\"")
            if (domains.isNotEmpty()) {
                appendLine("customDomains = [${domains.joinToString(", ") { "\"${it.esc()}\"" }}]")
            }
            t.subdomain?.takeIf { it.isNotBlank() }?.let { appendLine("subdomain = \"${it.esc()}\"") }
            appendExtras(t.extras, PROXY_KNOWN)
            appendProxyTransport(t)
            appendLine()
            appendLine("[proxies.plugin]")
            appendLine("type = \"https2http\"")
            appendLine("localAddr = \"${t.localIp.esc()}:${t.localPort}\"")
            appendLine("hostHeaderRewrite = \"${t.localIp.esc()}\"")
            appendLine("crtPath = \"${crt.esc()}\"")
            appendLine("keyPath = \"${key.esc()}\"")
        }
    }

    /** 片段文件名：用隧道 id，避免与 name 里的特殊字符纠缠。 */
    fun proxyFileName(t: TunnelSpec): String = "${t.id}.toml"

    /**
     * TOML basic string 的转义。
     *
     * 必须按字符白名单做，不能只 replace 两次：导入时 `Toml.kt` 会把 `\n` 还原成真实换行，
     * 只转义 `\` 和 `"` 会让真实换行原样写回，生成非法 TOML（frpc: `basic strings cannot have new lines`），
     * 一条坏数据就能让整个 profile 的 verify 失败、所有隧道都起不来。
     */
    private fun String.esc(): String = buildString(length + 8) {
        for (c in this@esc) when {
            c == '\\' -> append("\\\\")
            c == '"' -> append("\\\"")
            c == '\n' -> append("\\n")
            c == '\r' -> append("\\r")
            c == '\t' -> append("\\t")
            c < ' ' || c == '\u007F' -> append("\\u").append(c.code.toString(16).padStart(4, '0'))
            else -> append(c)
        }
    }

    /**
     * 注释行专用：注释没有转义语法，换行会直接结束注释、把后半段变成真正的 TOML。
     * 所以这里只能把控制字符降级成空格，并限长。
     */
    private fun String.commentSafe(): String {
        val sb = StringBuilder(minOf(length, 120))
        for (c in this) {
            if (sb.length >= 120) break
            sb.append(if (c < ' ' || c == '\u007F') ' ' else c)
        }
        return sb.toString()
    }
}