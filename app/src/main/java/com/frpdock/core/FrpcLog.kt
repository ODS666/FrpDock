package com.frpdock.core

/**
 * frpc stdout 行的清洗。
 *
 * 两件事，都是被真机日志逼出来的：
 * 1. frpc 无论输出是不是终端都会带 ANSI 颜色（`ESC[0mESC[1;31m`），原样显示在日志页上就是
 *    `[1;31m…` 这种垃圾。注意**不能用 Kotlin 原始字符串写 `\u001B`**——原始字符串不处理转义，
 *    之前那份正则匹配的是字面量 `\u001B`，所以一条都没清掉。
 * 2. frpc 自己会打 `2026-12-02 01:44:47.594 [E] …` 前缀：界面上我们已经加了本地时间，
 *    而它这个是 UTC，两者并排只会让人以为时间错乱，所以去掉。
 */
object FrpcLog {

    private val ANSI = Regex("\u001B\\[[0-9;]*m")
    private val FRPC_TS = Regex("^\\d{4}-\\d{2}-\\d{2} \\d{2}:\\d{2}:\\d{2}\\.\\d{3} ")

    /** 去颜色、去 frpc 自带时间戳。解析与显示都用这个结果。 */
    fun plain(raw: String): String = raw.replace(ANSI, "").replace(FRPC_TS, "")
}
