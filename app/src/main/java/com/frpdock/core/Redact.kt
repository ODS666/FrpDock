package com.frpdock.core

/**
 * 日志脱敏。
 *
 * 为什么要在「写日志的那一刻」做，而不是在「分享的那一刻」做：
 * 日志有三条出口——App 内日志页、logcat、用户手抄/截图。后两条我们管不了。
 * 只要明文进过一次 logcat，adb bugreport 里就有一份，事后擦不掉。
 * 所以唯一可靠的时机是入口：[RuntimeState.log] 是所有日志的唯一闸门，在它里面过一遍。
 *
 * 设计取舍：
 * - **只打码「值」，保留「键」**。`token = ***` 对排障有用（能看出是哪一项），
 *   而 `*** = ***` 等于把线索也删了。
 * - **不猜**。只处理有明确结构的东西（key=value、URL query、Basic 头、PEM 块）。
 *   不去用「32 位十六进制」这类启发式乱杀——那会把隧道 id、sha256、端口全打掉。
 * - 纯函数、不碰 Android，所以能进 JVM 单测。
 */
object Redact {

    /** 一旦出现在键的位置上，它的值就要打码。全部小写比较。 */
    private val SENSITIVE_KEYS = setOf(
        "token", "authtoken", "auth_token", "auth.token",
        "admintoken", "admin_token", "adminpassword", "admin_password", "admin.pwd",
        "password", "passwd", "pwd", "secret", "clientsecret", "client_secret",
        "passphrase", "psk", "privatekey", "private_key",
    )

    const val MASK = "***"
    const val KEY_BLOCK = "[私钥已隐藏]"

    /**
     * `token = "abc"` / `token: abc` / `auth.token=abc` / `"token": "abc"`
     *
     * 三种引号形态都要吃：toml 用 `"…"`，json 用 `"key": "value"`，
     * 命令行/ini 用裸值。值的边界是引号、逗号、分号、右括号、行尾。
     */
    private val KV = Regex(
        """(?i)(["']?)([A-Za-z0-9_.\-]*?([A-Za-z0-9_\-]+))(["']?\s*[=:]\s*)""" +
            // 裸值不能吃 `{` / `(`：否则 JSON 的 `"auth":{"token":…}` 会被整段当成
            // 「auth = {…」一个值吞掉，里面的 token 反而漏掉了。
            """("[^"]*"|'[^']*'|[^\s,;&(){}\]]+)""",
    )

    /** `Authorization: Basic xxxx` / `Basic xxxx` */
    private val BASIC = Regex("""(?i)\bBasic\s+[A-Za-z0-9+/=]{8,}""")

    /** PEM 私钥块（含 RSA/EC/OPENSSH/PKCS#8 各种头） */
    private val PEM = Regex(
        """-----BEGIN [A-Z0-9 ]*PRIVATE KEY-----[\s\S]*?-----END [A-Z0-9 ]*PRIVATE KEY-----""",
    )

    /** URL 里的敏感 query。整段 URL 只换掉 query 的值，保留路径便于定位。 */
    private val URL_QUERY = Regex("""([?&])([A-Za-z0-9_.\-]+)=([^&\s#]*)""")

    fun redact(text: String): String {
        if (text.isEmpty()) return text
        var s = text

        // 1. 私钥块最先处理：它跨行，先整体换掉，避免后续 KV 正则把里面某一行当成 key=value。
        s = PEM.replace(s, KEY_BLOCK)

        // 2. Basic 认证头：整段 base64 是 user:password。
        s = BASIC.replace(s, "Basic $MASK")

        // 3. URL query 里的敏感项。
        s = URL_QUERY.replace(s) { m ->
            val key = m.groupValues[2]
            if (key.lowercase() in SENSITIVE_KEYS) {
                "${m.groupValues[1]}$key=$MASK"
            } else {
                m.value
            }
        }

        // 4. 普通 key=value / key: value。
        s = KV.replace(s) { m ->
            val quoteOpen = m.groupValues[1]
            val fullKey = m.groupValues[2]
            val lastSeg = m.groupValues[3]
            val sep = m.groupValues[4]
            val value = m.groupValues[5]
            // 键名可能带前缀（auth.token、proxy.token），只要最后一段或全名命中就打码。
            val hit = lastSeg.lowercase() in SENSITIVE_KEYS || fullKey.lowercase() in SENSITIVE_KEYS
            if (!hit) return@replace m.value
            if (value == MASK || value == "\"$MASK\"" || value == "'$MASK'") return@replace m.value
            val masked = when {
                value.startsWith("\"") -> "\"$MASK\""
                value.startsWith("'") -> "'$MASK'"
                else -> MASK
            }
            "$quoteOpen$fullKey$sep$masked"
        }

        return s
    }

    /** 便捷重载：null 原样返回。（用不同名字，避免与 `redact(String)` 的 JVM 签名冲突。） */
    @JvmName("redactNullable")
    fun redactOrNull(text: String?): String? = text?.let { redact(it) }
}
