package com.frpdock.core.toml

/**
 * 一个够用的 TOML 解析器。
 *
 * 为什么不引 ktoml：导入功能只需要「把用户给的 frpc 配置读成一棵树」，
 * 不需要类型安全的绑定；而 ktoml 的树 API 要额外摸索，出错的代价比自写高。
 * 自写还能保证一件事：**未知键原样保留**（导入预览要展示"这条配置里还有什么
 * 是我不认识的"），这在绑定式解析器里反而更难做。
 *
 * 支持的子集（覆盖 frpc/frps 实际会出现的写法）：
 * - 注释 `#`、空行
 * - 裸键 / 引号键 / 点分键：`a.b = 1`
 * - 字符串（basic 带转义、literal）、整数、浮点、布尔
 * - 数组（可跨行）、行内表 `{ a = 1 }`
 * - 表头 `[a.b]`、数组表头 `[[proxies]]`
 *
 * 不支持（frpc 配置里不出现）：多行字符串 `"""`、日期时间类型、十六进制整数。
 * 遇到不支持的写法会抛 [TomlException]，由调用方转成"无法解析"的提示，
 * 绝不静默吞掉——静默吞掉会让用户以为导入成功、实际丢了一条隧道。
 */
/** 递归深度上限：没有它，`a = [[[[...` 会 StackOverflowError——那是 Error，会穿过 catch(Exception) 直接把 App 干掉。 */
const val MAX_DEPTH = 64

class TomlException(message: String, val line: Int) : Exception("第 $line 行：$message")

sealed interface TomlValue {
    data class Str(val value: String) : TomlValue
    /** 数字保留原始文本：7000 和 7000.0 在 frp 里含义不同，导入阶段不该丢信息。 */
    data class Num(val raw: String) : TomlValue
    data class Bool(val value: Boolean) : TomlValue
    data class Arr(val items: List<TomlValue>) : TomlValue

    class Table(val map: LinkedHashMap<String, TomlValue> = LinkedHashMap()) : TomlValue {
        operator fun get(key: String): TomlValue? = map[key]
        fun table(key: String): Table? = map[key] as? Table
        fun str(key: String): String? = (map[key] as? Str)?.value
        fun num(key: String): Long? = (map[key] as? Num)?.raw?.let { it.toDoubleOrNull()?.toLong() }
        fun bool(key: String): Boolean? = (map[key] as? Bool)?.value
        fun arr(key: String): List<TomlValue>? = (map[key] as? Arr)?.items
        fun strList(key: String): List<String> =
            arr(key)?.mapNotNull { (it as? Str)?.value } ?: emptyList()

        /** 按点分路径取值：`get("auth.token")`。 */
        fun path(dotted: String): TomlValue? {
            var cur: TomlValue? = this
            for (seg in dotted.split('.')) {
                cur = (cur as? Table)?.get(seg) ?: return null
            }
            return cur
        }

        fun strPath(dotted: String): String? = (path(dotted) as? Str)?.value
        fun numPath(dotted: String): Long? = (path(dotted) as? Num)?.raw?.toDoubleOrNull()?.toLong()
        fun boolPath(dotted: String): Boolean? = (path(dotted) as? Bool)?.value
    }
}

fun parseToml(text: String): TomlValue.Table = TomlParser(text).parse()

private class TomlParser(private val src: String) {

    private var i = 0
    private var line = 1

    fun parse(): TomlValue.Table {
        val root = TomlValue.Table()
        var current: TomlValue.Table = root

        while (true) {
            skipBlank()
            if (i >= src.length) break
            when {
                src.startsWith("[[", i) -> {
                    i += 2
                    val path = readKeyPath(stopChars = "]", allowWhitespaceEnd = false)
                    expectChar(']')
                    expectChar(']')
                    val list = arrayTableSlot(root, path)
                    val t = TomlValue.Table()
                    list.add(t)
                    current = t
                    endOfLine()
                }
                src[i] == '[' -> {
                    i++
                    val path = readKeyPath(stopChars = "]", allowWhitespaceEnd = false)
                    expectChar(']')
                    current = navigate(root, path)
                    endOfLine()
                }
                else -> {
                    val path = readKeyPath(stopChars = "=", allowWhitespaceEnd = true)
                    expectChar('=')
                    val value = readValue()
                    assign(current, path, value)
                    endOfLine()
                }
            }
        }
        return root
    }

    // ---- 结构导航 -------------------------------------------------------

    private fun navigate(root: TomlValue.Table, path: List<String>): TomlValue.Table {
        var cur = root
        for (seg in path) {
            val existing = cur.map[seg]
            cur = when (existing) {
                null -> TomlValue.Table().also { cur.map[seg] = it }
                is TomlValue.Table -> existing
                is TomlValue.Arr -> {
                    // [a.b] 落在数组表之后时，TOML 语义是"作用于数组最后一个元素"
                    existing.items.lastOrNull() as? TomlValue.Table
                        ?: throw TomlException("路径 $seg 不是表", line)
                }
                else -> throw TomlException("键 $seg 已经是标量，不能当表用", line)
            }
        }
        return cur
    }

    private fun arrayTableSlot(root: TomlValue.Table, path: List<String>): MutableList<TomlValue> {
        if (path.isEmpty()) throw TomlException("数组表头缺少名字", line)
        val parent = navigate(root, path.dropLast(1))
        val key = path.last()
        val existing = parent.map[key]
        return when (existing) {
            null -> ArrayList<TomlValue>().also { parent.map[key] = TomlValue.Arr(it) }
            is TomlValue.Arr -> @Suppress("UNCHECKED_CAST") (existing.items as MutableList<TomlValue>)
            else -> throw TomlException("键 $key 已经是表，不能当数组表用", line)
        }
    }

    private fun assign(target: TomlValue.Table, path: List<String>, value: TomlValue) {
        val parent = navigate(target, path.dropLast(1))
        val key = path.last()
        if (parent.map.containsKey(key)) throw TomlException("键 $key 重复定义", line)
        parent.map[key] = value
    }

    // ---- 词法 -----------------------------------------------------------

    private fun readKeyPath(stopChars: String, allowWhitespaceEnd: Boolean): List<String> {
        val out = mutableListOf<String>()
        while (true) {
            skipInlineSpace()
            out += readKeySegment()
            skipInlineSpace()
            if (i >= src.length) break
            if (src[i] == '.') { i++; continue }
            break
        }
        if (out.isEmpty()) throw TomlException("缺少键名", line)
        return out
    }

    private fun readKeySegment(): String {
        if (i >= src.length) throw TomlException("键名不完整", line)
        return when (val c = src[i]) {
            '"' -> readBasicString()
            '\'' -> readLiteralString()
            else -> {
                val start = i
                while (i < src.length && (src[i].isLetterOrDigit() || src[i] == '_' || src[i] == '-' || c == ' ')) {
                    if (!(src[i].isLetterOrDigit() || src[i] == '_' || src[i] == '-')) break
                    i++
                }
                if (start == i) throw TomlException("这里期望一个键名", line)
                src.substring(start, i)
            }
        }
    }

    private fun readValue(depth: Int = 0): TomlValue {
        skipInlineSpace()
        if (i >= src.length) throw TomlException("缺少值", line)
        return when (val c = src[i]) {
            '"' -> TomlValue.Str(readBasicString())
            '\'' -> TomlValue.Str(readLiteralString())
            '[' -> readArray(depth)
            '{' -> readInlineTable(depth)
            else -> readScalar()
        }
    }

    private fun readBasicString(): String {
        expectChar('"')
        val sb = StringBuilder()
        while (true) {
            if (i >= src.length) throw TomlException("字符串没有闭合", line)
            when (val c = src[i]) {
                '"' -> { i++; return sb.toString() }
                '\\' -> {
                    i++
                    if (i >= src.length) throw TomlException("转义不完整", line)
                    when (val e = src[i]) {
                        'n' -> sb.append('\n')
                        't' -> sb.append('\t')
                        'r' -> sb.append('\r')
                        '"' -> sb.append('"')
                        '\\' -> sb.append('\\')
                        'b' -> sb.append('\b')
                        'f' -> sb.append('\u000C')
                        'u' -> {
                            sb.append(readUnicode(4))
                        }
                        'U' -> {
                            sb.append(readUnicode(8))
                        }
                        else -> throw TomlException("不支持的转义 \\$e", line)
                    }
                    i++
                }
                '\n' -> throw TomlException("字符串不能跨行", line)
                else -> { sb.append(c); i++ }
            }
        }
    }

    private fun readUnicode(len: Int): Char {
        if (i + len >= src.length) throw TomlException("\\u 转义不完整", line)
        val hex = src.substring(i + 1, i + 1 + len)
        val cp = hex.toIntOrNull(16) ?: throw TomlException("\\u 转义不是十六进制", line)
        i += len
        // 只支持 BMP：frpc 配置里不会出现 emoji 级码点
        if (cp > 0xFFFF) throw TomlException("暂不支持超出 BMP 的码点", line)
        return cp.toChar()
    }

    private fun readLiteralString(): String {
        expectChar('\'')
        val start = i
        while (i < src.length && src[i] != '\'') {
            if (src[i] == '\n') throw TomlException("字符串不能跨行", line)
            i++
        }
        if (i >= src.length) throw TomlException("字符串没有闭合", line)
        val s = src.substring(start, i)
        i++
        return s
    }

    private fun readArray(depth: Int = 0): TomlValue.Arr {
        if (depth > MAX_DEPTH) throw TomlException("嵌套过深（超过 $MAX_DEPTH 层）", line)
        expectChar('[')
        val items = mutableListOf<TomlValue>()
        while (true) {
            skipBlank() // 数组允许跨行、允许行内注释
            if (i >= src.length) throw TomlException("数组没有闭合", line)
            if (src[i] == ']') { i++; return TomlValue.Arr(items) }
            items += readValue(depth + 1)
            skipBlank()
            if (i < src.length && src[i] == ',') { i++; continue }
            skipBlank()
            if (i < src.length && src[i] == ']') { i++; return TomlValue.Arr(items) }
            throw TomlException("数组元素之间缺少逗号", line)
        }
    }

    private fun readInlineTable(depth: Int = 0): TomlValue.Table {
        if (depth > MAX_DEPTH) throw TomlException("嵌套过深（超过 $MAX_DEPTH 层）", line)
        expectChar('{')
        val t = TomlValue.Table()
        // TOML 1.0：行内表不允许点分键（a = { b.c = 1 } 非法），不允许尾随逗号（{ a = 1, } 非法），空表 { } 合法。
        var afterComma = false
        while (true) {
            skipInlineSpace()
            if (i >= src.length) throw TomlException("行内表没有闭合", line)
            if (src[i] == '}') {
                if (afterComma) throw TomlException("行内表不允许尾随逗号", line)
                i++; return t
            }
            val path = readKeyPath(stopChars = "=", allowWhitespaceEnd = true)
            if (path.size != 1) throw TomlException("行内表里不能用点分键（${path.joinToString(".")}）", line)
            expectChar('=')
            assign(t, path, readValue(depth + 1))
            afterComma = false
            skipInlineSpace()
            if (i < src.length && src[i] == ',') { i++; afterComma = true; continue }
            if (i < src.length && src[i] == '}') {
                i++; return t
            }
            throw TomlException("行内表字段之间缺少逗号", line)
        }
    }

    private fun readScalar(): TomlValue {
        val start = i
        while (i < src.length) {
            val c = src[i]
            if (c == '\n' || c == '#' || c == ',' || c == ']' || c == '}') break
            i++
        }
        val raw = src.substring(start, i).trim()
        if (raw.isEmpty()) throw TomlException("缺少值", line)
        return when (raw) {
            "true" -> TomlValue.Bool(true)
            "false" -> TomlValue.Bool(false)
            else -> {
                // 严格按 TOML 1.0 数字语法：不允许前导零（007000）、不允许 Java 式的 1e3（TOML 要求整数部分）、
                // 不允许尾随下划线、不允许 "_" 相邻。之前用 toLongOrNull/toDoubleOrNull 把这些都放进来，
                // 再原样写进 Num 渲染回配置就是非法 TOML。
                val intRe = Regex("^[+-]?(0|[1-9](_?[0-9])*)$")
                val hexRe = Regex("^0x[0-9A-Fa-f](_?[0-9A-Fa-f])*$")
                val octRe = Regex("^0o[0-7](_?[0-7])*$")
                val binRe = Regex("^0b[01](_?[01])*$")
                val floatRe = Regex("""^[+-]?(0|[1-9](_?[0-9])*)(\.[0-9](_?[0-9])*)?([eE][+-]?[0-9](_?[0-9])*)?$""")
                val specialRe = Regex("^[+-]?(inf|nan)$")
                val isFloat = raw.contains('.') || raw.contains('e') || raw.contains('E')
                val ok = hexRe.matches(raw) || octRe.matches(raw) || binRe.matches(raw) ||
                    floatRe.matches(raw) || specialRe.matches(raw) ||
                    (!isFloat && intRe.matches(raw))
                if (!ok) throw TomlException("无法识别的值 `$raw`", line)
                TomlValue.Num(raw)
            }
        }
    }

    // ---- 位置推进 -------------------------------------------------------

    private fun skipInlineSpace() {
        while (i < src.length && (src[i] == ' ' || src[i] == '\t')) i++
    }

    private fun skipBlank() {
        while (i < src.length) {
            when (src[i]) {
                ' ', '\t', '\r' -> i++
                '\n' -> { line++; i++ }
                '#' -> while (i < src.length && src[i] != '\n') i++
                else -> return
            }
        }
    }

    private fun endOfLine() {
        skipInlineSpace()
        if (i < src.length && src[i] == '#') {
            while (i < src.length && src[i] != '\n') i++
        }
        if (i < src.length && src[i] == '\r') i++
        if (i < src.length && src[i] == '\n') { line++; i++ }
    }

    private fun expectChar(c: Char) {
        if (i >= src.length || src[i] != c) {
            val got = if (i < src.length) "'${src[i]}'" else "行尾"
            throw TomlException("期望 '$c'，实际是 $got", line)
        }
        i++
    }
}