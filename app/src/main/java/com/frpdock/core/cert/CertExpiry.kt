package com.frpdock.core.cert

import java.time.Instant

/**
 * 证书到期判定。
 *
 * 单独抽成纯函数是为了能进 JVM 单测：真正决定用户会不会在半夜收到一笔故障的，
 * 就是"还剩几天"这个边界——`notAfter` 正好等于今天、时区差 8 小时、
 * 以及 `notAfter` 字段是坏字符串，这几种情况都不能算成"可用"。
 */
object CertExpiry {

    /** 提前多少天开始提醒。14 天是给用户留一次"重新申请 + 导入"的窗口。 */
    const val REMIND_DAYS = 14

    enum class Level {
        /** 还没到期，且离到期还有 REMIND_DAYS 天以上。 */
        OK,

        /** 还没到期，但不足 REMIND_DAYS 天。 */
        SOON,

        /** 已经过期，或者解析不出到期时间（宁可当成过期，也不能当成可用）。 */
        EXPIRED,
    }

    /**
     * 距到期还有几天（向下取整）。
     *
     * @return 已过期或时间无法解析时为 null。用 null 而不是负数，
     *   是为了让调用方没法把"解析失败"当成"已过期 3 天"显示出来。
     */
    fun daysLeft(notAfterIso: String, now: Instant = Instant.now()): Long? {
        val end = parse(notAfterIso) ?: return null
        if (!end.isAfter(now)) return null
        val seconds = end.epochSecond - now.epochSecond
        return seconds / 86_400
    }

    fun level(notAfterIso: String, now: Instant = Instant.now()): Level {
        val end = parse(notAfterIso) ?: return Level.EXPIRED
        if (!end.isAfter(now)) return Level.EXPIRED
        val days = daysLeft(notAfterIso, now) ?: return Level.EXPIRED
        return if (days < REMIND_DAYS) Level.SOON else Level.OK
    }

    /** 人类可读的剩余时间，用于卡片和通知。 */
    fun describe(notAfterIso: String, now: Instant = Instant.now()): String = when (level(notAfterIso, now)) {
        Level.EXPIRED -> if (parse(notAfterIso) == null) "到期时间无法解析" else "已过期"
        Level.SOON -> "还剩 ${daysLeft(notAfterIso, now) ?: 0} 天到期"
        Level.OK -> {
            val d = daysLeft(notAfterIso, now) ?: 0
            if (d >= 365) "还剩约 ${d / 365} 年" else "还剩 $d 天"
        }
    }

    private fun parse(iso: String): Instant? =
        if (iso.isBlank()) null else runCatching { Instant.parse(iso.trim()) }.getOrNull()
}
