package com.frpdock.import

import com.frpdock.core.toml.TomlValue
import com.frpdock.core.toml.TomlException
import com.frpdock.core.toml.parseToml
import com.frpdock.core.toml.TomlLiteral
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull

/**
 * 配置导入：把用户手里任意一份 frpc 配置（ini / toml / json）读成统一的草稿。
 *
 * 设计约束（见 docs/design/01-config-import.md）：
 * 1. **ini 是单向只读**：frp 从 0.52 起弃用 ini，导入端读它只为兼容存量配置，
 *    渲染端永远写 toml，绝不回写 ini。
 * 2. **未知键不能丢**：解析成 `extras` 原样带出来，导入预览里展示给用户看。
 * 3. **不做静默降级**：读不懂就报明确原因，不带病导入。
 */
enum class ConfigFormat { TOML, INI, JSON }

/** 草稿：还没落库的中间态，字段都比 `ServerProfile` / `TunnelSpec` 宽松。 */
data class DraftProfile(
    val name: String = "",
    val addr: String? = null,
    val port: Int = 7000,
    val token: String? = null,
    val tls: Boolean = true,
    val tcpMux: Boolean = true,
    val user: String? = null,
    val dnsServer: String? = null,
    val protocol: String? = null,
    val poolCount: Int? = null,
    val disableCustomTLSFirstByte: Boolean? = null,
    val extras: Map<String, String> = emptyMap(),
)

data class DraftTunnel(
    val name: String,
    val type: String,
    val localIp: String = "127.0.0.1",
    val localPort: Int? = null,
    val remotePort: Int? = null,
    val domains: List<String> = emptyList(),
    val subdomain: String? = null,
    val crtPath: String? = null,
    val keyPath: String? = null,
    val useEncryption: Boolean? = null,
    val useCompression: Boolean? = null,
    val extras: Map<String, String> = emptyMap(),
    /** 这条隧道自身的问题（缺端口、缺证书、类型不支持），不阻塞其它条目。 */
    val issues: List<String> = emptyList(),
) {
    val supported: Boolean get() = type in SUPPORTED_TYPES

    companion object {
        val SUPPORTED_TYPES = setOf("tcp", "udp", "http", "https")
    }
}

data class ImportDraft(
    val format: ConfigFormat,
    val profile: DraftProfile,
    val tunnels: List<DraftTunnel>,
    val warnings: List<String>,
    val unknownTopLevel: List<String> = emptyList(),
)

data class SniffResult(
    val format: ConfigFormat?,
    /** true 表示两个格式分数太接近，应该让用户手选。 */
    val ambiguous: Boolean,
    val scores: Map<ConfigFormat, Int>,
)

object ConfigImporter {

    private val json = Json { ignoreUnknownKeys = true; isLenient = true }

    // ---- 1. 嗅探 ---------------------------------------------------------

    /**
     * 打分式嗅探。不用扩展名做唯一依据：用户经常从聊天框里粘贴一段内容，
     * 或者在文件管理器里选到一个改了后缀的文件。
     *
     * 阈值：最高分 ≥ 60 且领先第二名 ≥ 15，否则判为 ambiguous。
     */
    fun sniff(text: String): SniffResult {
        val t = text.trim()
        val scores = mutableMapOf(ConfigFormat.INI to 0, ConfigFormat.TOML to 0, ConfigFormat.JSON to 0)

        if (Regex("(?m)^\\s*\\[common\\]\\s*$").containsMatchIn(t)) scores[ConfigFormat.INI] = scores.getValue(ConfigFormat.INI) + 45
        if (Regex("(?m)^\\s*\\[\\[[^]]+]]\\s*$").containsMatchIn(t)) scores[ConfigFormat.TOML] = scores.getValue(ConfigFormat.TOML) + 45
        if (t.startsWith("{")) scores[ConfigFormat.JSON] = scores.getValue(ConfigFormat.JSON) + 40

        // ini 的特征：小节头是单方括号且不带引号，键值用 `=`
        if (Regex("(?m)^\\s*\\[[A-Za-z0-9_.-]+]\\s*$").containsMatchIn(t) &&
            !t.contains("[[")
        ) {
            scores[ConfigFormat.INI] = scores.getValue(ConfigFormat.INI) + 20
        }

        runCatching { parseToml(t) }
            .onSuccess { scores[ConfigFormat.TOML] = scores.getValue(ConfigFormat.TOML) + 30 }
            .onFailure { scores[ConfigFormat.TOML] = scores.getValue(ConfigFormat.TOML) - 20 }

        runCatching { json.parseToJsonElement(t) as? JsonObject }
            .onSuccess { if (it != null) scores[ConfigFormat.JSON] = scores.getValue(ConfigFormat.JSON) + 30 }
            .onFailure { scores[ConfigFormat.JSON] = scores.getValue(ConfigFormat.JSON) - 20 }

        val sorted = scores.entries.sortedByDescending { it.value }
        val best = sorted.first()
        val second = sorted[1]
        val ambiguous = if (best.value < 60) true else (best.value - second.value) < 15
        return SniffResult(
            format = if (best.value < 30) null else best.key,
            ambiguous = ambiguous && best.value >= 30,
            scores = scores,
        )
    }

    // ---- 2. 解析成草稿 ---------------------------------------------------

    fun parse(text: String, format: ConfigFormat, profileName: String = ""): ImportDraft =
        when (format) {
            ConfigFormat.INI -> parseIni(text, profileName)
            ConfigFormat.TOML -> parseTomlDraft(text, profileName)
            ConfigFormat.JSON -> parseJson(text, profileName)
        }

    fun parseAuto(text: String, profileName: String = "", prefer: ConfigFormat? = null): ImportDraft {
        val f = prefer ?: sniff(text).format
            ?: throw ImportException("认不出这是哪种配置格式（不是 ini、toml 或 json）")
        return parse(text, f, profileName)
    }

    // ---- toml ------------------------------------------------------------

    private fun parseTomlDraft(text: String, profileName: String): ImportDraft {
        val root = try {
            parseToml(text)
        } catch (e: TomlException) {
            throw ImportException("TOML 解析失败：${e.message}")
        }

        val knownTop = setOf(
            "serverAddr", "serverPort", "user", "auth", "transport", "log", "webServer",
            "loginFailExit", "dnsServer", "natHoleStunServer", "udpPacketSize", "metadatas",
            "includes", "start", "proxies", "serverName",
        )
        val profile = DraftProfile(
            name = profileName,
            addr = root.str("serverAddr"),
            port = root.num("serverPort")?.toInt() ?: 7000,
            token = root.strPath("auth.token"),
            // transport.tls.enable 默认 true（frp 文档：不写就是启用）
            tls = root.boolPath("transport.tls.enable") ?: true,
            tcpMux = root.boolPath("transport.tcpMux") ?: true,
            // 这四个以前只列在 knownTop 里却没读，导致 user 被静默丢掉 →
            // 第三方 frps 直接拒连。见 docs/AUDIT 里的"名单里但没建模"。
            user = root.str("user"),
            dnsServer = root.str("dnsServer"),
            protocol = root.strPath("transport.protocol"),
            poolCount = root.numPath("transport.poolCount")?.toInt(),
            disableCustomTLSFirstByte = root.boolPath("transport.tls.disableCustomTLSFirstByte"),
            extras = collectExtras(root, knownTop),
        )

        val warnings = mutableListOf<String>()
        val tunnels = mutableListOf<DraftTunnel>()
        val proxies = (root["proxies"] as? TomlValue.Arr)?.items.orEmpty()
        if (proxies.isEmpty()) warnings += "这份配置里没有 [[proxies]]，导入后不会新增隧道"

        proxies.forEachIndexed { idx, item ->
            val t = item as? TomlValue.Table ?: run {
                warnings += "第 ${idx + 1} 个 proxies 不是表，已跳过"
                return@forEachIndexed
            }
            tunnels += tomlProxyToDraft(t)
        }

        return ImportDraft(
            format = ConfigFormat.TOML,
            profile = profile,
            tunnels = tunnels,
            warnings = warnings,
            unknownTopLevel = profile.extras.keys.toList(),
        )
    }

    private fun tomlProxyToDraft(t: TomlValue.Table): DraftTunnel {
        val issues = mutableListOf<String>()
        val type = t.str("type")?.lowercase() ?: "tcp"
        val pluginType = t.strPath("plugin.type")?.lowercase()

        // 证书：https2http / https2https 插件把证书放在 plugin 表里；
        // 极少数写法把 crtPath 直接写在 proxy 上，两种都认。
        val crt = t.strPath("plugin.crtPath") ?: t.str("crtPath")
        val key = t.strPath("plugin.keyPath") ?: t.str("keyPath")

        val localPort = t.num("localPort")?.toInt()
            // 插件模式的 localAddr 是 "host:port"，localPort 字段本身就是空的
            ?: t.strPath("plugin.localAddr")?.substringAfterLast(':')?.toIntOrNull()

        if (type !in DraftTunnel.SUPPORTED_TYPES) issues += "类型 $type 暂不支持（本 App 只做 tcp/udp/http/https）"
        if ((type == "tcp" || type == "udp") && t.num("remotePort") == null) issues += "tcp/udp 缺少 remotePort"
        if (localPort == null) issues += "缺少本地端口"
        if (type == "https" && (crt == null || key == null)) {
            issues += when (pluginType) {
                "https2http", "https2https" -> "https 插件缺少 crtPath/keyPath"
                null -> "https 需要 https2http 插件提供证书，这份配置里没有"
                else -> "插件 $pluginType 暂不支持"
            }
        }

        val known = setOf(
            "name", "type", "localIP", "localPort", "remotePort", "customDomains", "subdomain",
            "plugin", "crtPath", "keyPath", "enabled", "transport", "metadatas",
        )
        return DraftTunnel(
            name = t.str("name") ?: "unnamed",
            type = type,
            localIp = t.str("localIP") ?: "127.0.0.1",
            localPort = localPort,
            remotePort = t.num("remotePort")?.toInt(),
            domains = t.strList("customDomains"),
            subdomain = t.str("subdomain"),
            crtPath = crt,
            keyPath = key,
            useEncryption = t.boolPath("transport.useEncryption"),
            useCompression = t.boolPath("transport.useCompression"),
            extras = collectExtras(t, known),
            issues = issues,
        )
    }

    // ---- json ------------------------------------------------------------

    private fun parseJson(text: String, profileName: String): ImportDraft {
        val root = try {
            json.parseToJsonElement(text) as? JsonObject
        } catch (e: Exception) {
            throw ImportException("JSON 解析失败：${e.message?.take(120)}")
        } ?: throw ImportException("JSON 顶层不是对象")

        val warnings = mutableListOf<String>()
        val transport = root.obj("transport")
        val profile = DraftProfile(
            name = profileName,
            addr = root.string("serverAddr"),
            port = root.string("serverPort")?.toIntOrNull() ?: 7000,
            token = root.obj("auth")?.string("token"),
            tls = transport?.obj("tls")?.bool("enable") ?: true,
            tcpMux = transport?.bool("tcpMux") ?: true,
            // 这几项以前在 JSON 路径上是"解析了就丢"：同一份配置写成 toml 能连、写成 json
            // 连不上（user 为空 → frps 拒连）。TOML 路径早就读了，这里补齐并加回归用例。
            user = root.string("user"),
            dnsServer = root.string("dnsServer"),
            protocol = transport?.string("protocol"),
            poolCount = transport?.int("poolCount"),
            disableCustomTLSFirstByte = transport?.obj("tls")?.bool("disableCustomTLSFirstByte"),
            extras = collectJsonExtras(root, JSON_PROFILE_KNOWN),
        )

        val tunnels = mutableListOf<DraftTunnel>()
        (root["proxies"] as? JsonArray)?.forEach { el ->
            val o = el as? JsonObject ?: return@forEach
            tunnels += jsonProxyToDraft(o)
        }
        if (tunnels.isEmpty()) warnings += "这份配置里没有 proxies，导入后不会新增隧道"

        return ImportDraft(
            format = ConfigFormat.JSON,
            profile = profile,
            tunnels = tunnels,
            warnings = warnings,
            unknownTopLevel = profile.extras.keys.toList(),
        )
    }

    private fun jsonProxyToDraft(o: JsonObject): DraftTunnel {
        val issues = mutableListOf<String>()
        val type = o.string("type")?.lowercase() ?: "tcp"
        val plugin = o.obj("plugin")
        val crt = plugin?.string("crtPath") ?: o.string("crtPath")
        val key = plugin?.string("keyPath") ?: o.string("keyPath")
        val localPort = o.string("localPort")?.toIntOrNull()
            ?: plugin?.string("localAddr")?.substringAfterLast(':')?.toIntOrNull()

        if (type !in DraftTunnel.SUPPORTED_TYPES) issues += "类型 $type 暂不支持"
        if ((type == "tcp" || type == "udp") && o.string("remotePort") == null) issues += "tcp/udp 缺少 remotePort"
        if (localPort == null) issues += "缺少本地端口"
        if (type == "https" && (crt == null || key == null)) issues += "https 缺少 crtPath/keyPath"

        return DraftTunnel(
            name = o.string("name") ?: "unnamed",
            type = type,
            localIp = o.string("localIP") ?: "127.0.0.1",
            localPort = localPort,
            remotePort = o.string("remotePort")?.toIntOrNull(),
            domains = (o["customDomains"] as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
                ?: emptyList(),
            subdomain = o.string("subdomain"),
            crtPath = crt,
            keyPath = key,
            // 以前这两项在 JSON 路径上完全没有，加密/压缩的隧道导进来就变成明文直连。
            useEncryption = o.bool("useEncryption") ?: o.bool("use_encryption"),
            useCompression = o.bool("useCompression") ?: o.bool("use_compression"),
            extras = collectJsonExtras(o, JSON_PROXY_KNOWN),
            issues = issues,
        )
    }

    // ---- ini（只读兼容） -------------------------------------------------

    private fun parseIni(text: String, profileName: String): ImportDraft {
        val warnings = mutableListOf("ini 格式自 frp 0.52 起已弃用，导入后会统一存成 toml")
        val sections = linkedMapOf<String, LinkedHashMap<String, String>>()
        var current: LinkedHashMap<String, String>? = null

        text.lineSequence().forEachIndexed { idx, raw ->
            val lineNo = idx + 1
            val line = raw.trim()
            if (line.isEmpty() || line.startsWith("#") || line.startsWith(";")) return@forEachIndexed
            when {
                line.startsWith("[") && line.endsWith("]") -> {
                    val name = line.substring(1, line.length - 1).trim()
                    if (name.isEmpty()) throw ImportException("第 $lineNo 行：小节名为空")
                    current = sections.getOrPut(name) { LinkedHashMap() }
                }
                else -> {
                    val eq = line.indexOf('=')
                    // 不回显整行：ini 里常有 token = xxx，错误提示会把它带上屏/进日志。
                    if (eq <= 0) throw ImportException("第 $lineNo 行：不是 `键 = 值` 形式（行首「${line.trim().take(12)}…」）")
                    val key = line.substring(0, eq).trim()
                    val value = line.substring(eq + 1).trim()
                    val target = current ?: throw ImportException("第 $lineNo 行：键值出现在任何小节之前")
                    target[key] = value
                }
            }
        }

        val common = sections["common"] ?: sections["default"]
        val profile = DraftProfile(
            name = profileName,
            addr = common?.get("server_addr"),
            port = common?.get("server_port")?.toIntOrNull() ?: 7000,
            token = common?.get("token") ?: common?.get("auth.token"),
            // tls_enable 默认 true（与 toml 的 transport.tls.enable 对应）
            tls = common?.get("tls_enable")?.let { it != "false" } ?: true,
            tcpMux = common?.get("tcp_mux")?.let { it != "false" } ?: true,
            user = common?.get("user"),
            dnsServer = common?.get("dns_server"),
            protocol = common?.get("protocol"),
            poolCount = common?.get("pool_count")?.toIntOrNull(),
            extras = common?.filterKeys { it !in INI_COMMON_KNOWN }
                ?.mapValues { (_, v) -> com.frpdock.core.toml.TomlLiteral.fromText(v) }.orEmpty(),
        )
        if (common == null) warnings += "没有 [common] 小节，服务器地址需要手工填"

        val tunnels = sections.filterKeys { it != "common" && it != "default" }.map { (name, kv) ->
            iniSectionToDraft(name, kv)
        }

        return ImportDraft(
            format = ConfigFormat.INI,
            profile = profile,
            tunnels = tunnels,
            warnings = warnings,
            unknownTopLevel = profile.extras.keys.toList(),
        )
    }

    private fun iniSectionToDraft(name: String, kv: Map<String, String>): DraftTunnel {
        val issues = mutableListOf<String>()
        val type = (kv["type"] ?: "tcp").lowercase()
        val plugin = kv["plugin"]?.lowercase()
        val localPort = kv["local_port"]?.toIntOrNull()
            ?: kv["plugin_local_addr"]?.substringAfterLast(':')?.toIntOrNull()
        val crt = kv["plugin_crt_path"] ?: kv["crt_path"]
        val key = kv["plugin_key_path"] ?: kv["key_path"]

        if (type !in DraftTunnel.SUPPORTED_TYPES) issues += "类型 $type 暂不支持"
        if ((type == "tcp" || type == "udp") && kv["remote_port"] == null) issues += "tcp/udp 缺少 remote_port"
        if (localPort == null) issues += "缺少 local_port"
        if (type == "https" && (crt == null || key == null)) issues += "https 缺少 plugin_crt_path/plugin_key_path"

        return DraftTunnel(
            name = name,
            type = type,
            localIp = kv["local_ip"] ?: "127.0.0.1",
            localPort = localPort,
            remotePort = kv["remote_port"]?.toIntOrNull(),
            domains = kv["custom_domains"]?.split(',')?.map { it.trim() }?.filter { it.isNotEmpty() } ?: emptyList(),
            subdomain = kv["subdomain"],
            crtPath = crt,
            keyPath = key,
            extras = kv.filterKeys { it !in INI_PROXY_KNOWN }.mapValues { (_, v) -> com.frpdock.core.toml.TomlLiteral.fromText(v) },
            issues = issues,
        )
    }

    // ---- 工具 ------------------------------------------------------------

    /**
     * 未知键 → TOML 字面量文本。
     *
     * 存**字面量文本**而不是 `toString()`：以前存的是 TomlValue 的 Kotlin toString，
     * 形如 `Str(value=abc)`，导出时原样写回去就是语法错误 —— 等于保存过一次之后
     * 配置彻底坏掉。这里用 [TomlWrite.value] 转成合法的 TOML 字面量
     * （字符串带引号、数组 `[..]`、嵌套表用 inline table）。
     */
    private fun collectExtras(t: TomlValue.Table, known: Set<String>): Map<String, String> =
        t.map.filterKeys { it !in known }.mapValues { (_, v) -> com.frpdock.core.toml.TomlWrite.value(v) }

    /**
     * JSON 的未知键也要带出来，和 TOML 一样。值统一 stringify（对象/数组转 JSON 文本），
     * 只用于展示与诊断，不参与渲染——真渲染走 toml，未知键由 `TunnelSpec.extras` 原样透传。
     */
    private fun collectJsonExtras(o: JsonObject, known: Set<String>): Map<String, String> =
        o.filterKeys { it !in known }.mapValues { (_, v) -> jsonToTomlLiteral(v) }

    /**
     * JSON 值 → TOML 字面量。
     *
     * 不能用 `v.toString()`：那是 JSON 语法（`{"type":"http"}`），冒号不是 TOML 的
     * 内联表写法，写回配置后 frpc 解析直接失败（实测报"期望 '='，实际是 ':'"）。
     * 对象要写成 `{ type = "http" }`，数组要写成 `[ "a", "b" ]`。
     */
    private fun jsonToTomlLiteral(v: JsonElement): String = when (v) {
        is JsonPrimitive -> TomlLiteral.fromText(v.contentOrNull ?: v.toString())
        is JsonObject -> v.entries.joinToString(", ", "{ ", " }") { (k, vv) ->
            "${com.frpdock.core.toml.TomlWrite.bareKey(k)} = ${jsonToTomlLiteral(vv)}"
        }
        is JsonArray -> v.joinToString(", ", "[", "]") { jsonToTomlLiteral(it) }
    }

    private val JSON_PROFILE_KNOWN = setOf(
        "serverAddr", "serverPort", "user", "auth", "transport", "log", "webServer",
        "loginFailExit", "dnsServer", "natHoleStunServer", "udpPacketSize", "metadatas",
        "includes", "start", "proxies", "serverName",
    )

    private val JSON_PROXY_KNOWN = setOf(
        "name", "type", "localIP", "localIp", "localPort", "remotePort", "customDomains",
        "subdomain", "plugin", "crtPath", "keyPath", "useEncryption", "use_encryption",
        "useCompression", "use_compression",
    )

    private fun JsonObject.string(key: String): String? = (this[key] as? JsonPrimitive)?.contentOrNull
    private fun JsonObject.bool(key: String): Boolean? = (this[key] as? JsonPrimitive)?.booleanOrNull
    private fun JsonObject.int(key: String): Int? = (this[key] as? JsonPrimitive)?.intOrNull
    private fun JsonObject.obj(key: String): JsonObject? = this[key] as? JsonObject

    private val INI_COMMON_KNOWN = setOf(
        "server_addr", "server_port", "token", "auth.token", "tls_enable", "tcp_mux",
        "admin_addr", "admin_port", "admin_user", "admin_pwd", "log_level", "log_max_days",
        "protocol", "user", "dns_server",
    )

    private val INI_PROXY_KNOWN = setOf(
        "type", "local_ip", "local_port", "remote_port", "custom_domains", "subdomain",
        "plugin", "plugin_local_addr", "plugin_crt_path", "plugin_key_path",
        "plugin_host_header_rewrite", "host_header_rewrite", "crt_path", "key_path",
        "use_encryption", "use_compression", "health_check_type", "health_check_timeout_s",
        "health_check_max_failed", "health_check_interval_s", "health_check_http_url",
    )
}

class ImportException(message: String) : Exception(message)