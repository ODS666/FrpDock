package com.frpdock.core.cert

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.time.Instant

class CertExpiryTest {

    private val now = Instant.parse("2026-06-01T00:00:00Z")

    @Test
    fun `还能用一年时算 OK`() {
        val level = CertExpiry.level("2027-06-01T00:00:00Z", now)
        assertEquals(CertExpiry.Level.OK, level)
        assertEquals(365L, CertExpiry.daysLeft("2027-06-01T00:00:00Z", now))
    }

    @Test
    fun `剩 13 天进入提醒区间`() {
        // REMIND_DAYS 是 14：13 天必须提醒，14 天不提醒——这是最容易写错的边界。
        assertEquals(CertExpiry.Level.SOON, CertExpiry.level("2026-06-14T00:00:00Z", now))
        assertEquals(CertExpiry.Level.OK, CertExpiry.level("2026-06-15T00:00:00Z", now))
    }

    @Test
    fun `今天到期算已过期`() {
        // notAfter 等于"现在"时证书已经失效（有效期区间是左闭右开）。
        assertEquals(CertExpiry.Level.EXPIRED, CertExpiry.level("2026-06-01T00:00:00Z", now))
        assertNull(CertExpiry.daysLeft("2026-06-01T00:00:00Z", now))
    }

    @Test
    fun `到期时间无法解析时按已过期处理`() {
        // 宁可误报"已过期"，也不要把坏数据当"可用"——后者会让 HTTPS 隧道在用户不知情时挂掉。
        assertEquals(CertExpiry.Level.EXPIRED, CertExpiry.level("", now))
        assertEquals(CertExpiry.Level.EXPIRED, CertExpiry.level("2026/06/01", now))
        assertEquals("到期时间无法解析", CertExpiry.describe("garbage", now))
    }

    @Test
    fun `描述文案覆盖三个档位`() {
        assertEquals("已过期", CertExpiry.describe("2026-05-01T00:00:00Z", now))
        assertEquals("还剩 3 天到期", CertExpiry.describe("2026-06-04T00:00:00Z", now))
        assertEquals("还剩约 1 年", CertExpiry.describe("2027-08-01T00:00:00Z", now))
    }
}
