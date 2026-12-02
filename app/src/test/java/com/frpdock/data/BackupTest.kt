package com.frpdock.data

import com.frpdock.core.model.AppData
import com.frpdock.core.model.ServerProfile
import com.frpdock.core.model.TunnelSpec
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class BackupTest {

    private fun sample() = AppData(
        profiles = listOf(
            ServerProfile(id = "p1", name = "公司内网", addr = "frp.example.com", token = "s3cret"),
        ),
        tunnels = listOf(
            TunnelSpec(id = "t1", name = "nas", profileId = "p1", localPort = 5000, remotePort = 15000),
        ),
        activeProfileId = "p1",
    )

    @Test
    fun `导出的备份能原样读回`() {
        val text = Backup.encode(sample(), "0.2.0", certCount = 2, nowIso = "2026-06-01T10:00:00Z")
        val parsed = Backup.decode(text)
        assertTrue(parsed is Backup.Parsed.Ok)
        val env = (parsed as Backup.Parsed.Ok).envelope
        assertEquals(1, env.profiles)
        assertEquals(1, env.tunnels)
        assertEquals(2, env.certs)
        assertEquals("0.2.0", env.appVersion)
        assertEquals("s3cret", env.data.profiles.first().token)
        assertEquals("nas", env.data.tunnels.first().name)
    }

    @Test
    fun `不是备份的文件给出可读原因`() {
        val parsed = Backup.decode("{ \"not\": \"a backup\" }")
        assertTrue(parsed is Backup.Parsed.Bad)
        assertEquals("这不是 FrpDock 的备份", (parsed as Backup.Parsed.Bad).title)
    }

    @Test
    fun `空文件与空备份都拒绝`() {
        assertTrue(Backup.decode("") is Backup.Parsed.Bad)
        val empty = Backup.encode(AppData(), "0.2.0", 0, "2026-06-01T10:00:00Z")
        assertEquals("备份里没有内容", (Backup.decode(empty) as Backup.Parsed.Bad).title)
    }

    @Test
    fun `配置版本比本机新时拒绝恢复`() {
        // 手写一份 dataVersion=99 的信封：不能"尽力而为"地读，宁可让用户升级 App。
        val text = Backup.encode(sample(), "9.9.9", 0, "2026-06-01T10:00:00Z")
            .replace("\"version\": 2", "\"version\": 99")
        val parsed = Backup.decode(text)
        assertEquals("配置比这个版本新", (parsed as Backup.Parsed.Bad).title)
    }

    @Test
    fun `确认文案带上数量与时间`() {
        val env = (Backup.decode(
            Backup.encode(sample(), "0.2.0", 3, "2026-06-01T10:00:00Z"),
        ) as Backup.Parsed.Ok).envelope
        val text = Backup.describe(env)
        assertTrue(text.contains("2026-06-01 10:00:00"))
        assertTrue(text.contains("1 台服务器"))
        assertTrue(text.contains("3 张证书"))
    }
}
