package com.frpdock.core.toml

/**
 * 把解析出来的 [TomlValue] 再写回 TOML 文本。
 *
 * 存在的唯一理由：**导入时必须能把不认识的键原样带回去**。
 * 只 import 不 export 的话，用户在第三方 frps 面板上配的
 * `metadatas` / `healthCheck` / `plugin` 之类会在第一次保存时被静默抹掉。
 *
 * 取舍：嵌套表写成 **inline table**（`plugin = { type = "http_proxy" }`），
 * 而不是展开成 `[proxies.plugin]` 段。原因是表段只能出现在「本表所有 key 之后」，
 * 而 extras 的键集合是导入时才知道的、顺序不固定，展开成段很容易写错位置
 * （写成下一个 `[[proxies]]` 的子表，语义完全变了）。inline table 没有位置约束，
 * TOML 规范与 frpc 的 go-toml 解码器都支持。
 * 代价是**不是逐字节一致**，但语义等价 —— 我们按「重新解析后值相等」验收。
 */
object TomlWrite {

    fun value(v: TomlValue): String = when (v) {
        is TomlValue.Str -> quote(v.value)
        is TomlValue.Num -> v.raw
        is TomlValue.Bool -> v.value.toString()
        is TomlValue.Arr -> v.items.joinToString(", ", "[", "]") { value(it) }
        is TomlValue.Table -> v.map.entries.joinToString(", ", "{ ", " }") { (k, vv) ->
            "${bareKey(k)} = ${value(vv)}"
        }
    }

    /** 字符串字面量。只转义 TOML 基本字符串里必须转义的字符。 */
    fun quote(s: String): String = buildString(s.length + 8) {
        append('"')
        for (c in s) {
            when (c) {
                '\\' -> append("\\\\")
                '"' -> append("\\\"")
                '\n' -> append("\\n")
                '\r' -> append("\\r")
                '\t' -> append("\\t")
                else -> if (c.code < 0x20) append("\\u%04x".format(c.code)) else append(c)
            }
        }
        append('"')
    }

    /**
     * key 是否需要加引号：TOML 的 bare key 只允许 `A-Za-z0-9_-`。
     * 例如 `plugin.user` 这类带点的键、或含空格的键必须写成 `"…"`，否则会被解析成嵌套路径。
     */
    fun bareKey(k: String): String =
        if (k.isNotEmpty() && k.all { it.isLetterOrDigit() && it.code < 128 || it == '_' || it == '-' }) k
        else quote(k)
}

/**
 * 把「纯文本值」转成 TOML 字面量。
 *
 * 只用于 INI 与 JSON 来源的 extras：那两种格式没有类型信息（INI 全是字符串），
 * 直接加引号会把 `health_check_interval_s = 3` 变成字符串，frpc 解码时类型不匹配直接起不来。
 * 所以按文本长相判断：能当数字/布尔就原样，否则按字符串加引号。
 */
object TomlLiteral {

    fun fromText(raw: String): String {
        val t = raw.trim()
        if (t.isEmpty()) return "\"\""
        if (t == "true" || t == "false") return t
        // 纯数字（含负号与小数点）：原样输出。注意不认 "0x10" —— TOML 1.0 不支持十六进制整数写法以外的场景，宁可按字符串处理。
        // TOML 整数不允许前导零（"007" 是非法整数），必须按字符串写。
        if (t.matches(Regex("-?(0|[1-9]\\d*)(\\.\\d+)?"))) return t
        // 看起来已经是一个数组/内联表（来自 JSON 的数组/对象），原样输出。
        if ((t.startsWith("[") && t.endsWith("]")) || (t.startsWith("{") && t.endsWith("}"))) return t
        return TomlWrite.quote(t)
    }
}
