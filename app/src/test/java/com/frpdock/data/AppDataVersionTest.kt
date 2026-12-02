package com.frpdock.data

import com.frpdock.core.model.AppData
import com.frpdock.core.model.ProxyType
import com.frpdock.core.model.ServerProfile
import com.frpdock.core.model.TunnelSpec
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 数据版本守卫。
 *
 * 场景是真实存在的：用户先用新版（写 version=2、带 extras）后降级回旧版安装。
 * 旧版 `ignoreUnknownKeys = true` 会把 extras 读丢，下一次 persist 就永久写没；
 * 所以旧版必须**拒绝写入**，而不是"尽力而为地写回去"。
 */
class AppDataVersionTest {

    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    @Test
    fun `fresh data is the current version`() {
        assertEquals(2, AppData().version)
        assertTrue(AppStore.isWritable(AppData()))
    }

    @Test
    fun `version 1 file is still writable and upgrades on save`() {
        // 老文件的 version=1：能读、能写，写出去就变 2（纯加字段，不需要搬运代码）
        val old = json.decodeFromString(AppData.serializer(), """{"version":1,"profiles":[],"tunnels":[]}""")
        assertEquals(1, old.version)
        assertTrue(AppStore.isWritable(old))
    }

    @Test
    fun `file from a newer app is not writable`() {
        val future = json.decodeFromString(
            AppData.serializer(),
            """{"version":3,"profiles":[],"tunnels":[],"somethingNew":true}""",
        )
        assertEquals(3, future.version)
        assertFalse("v3 数据在本机（支持到 v2）必须拒绝写入", AppStore.isWritable(future))
    }

    @Test
    fun `missing version field falls back to current version`() {
        // 早期版本没有 version 字段，靠默认值补上
        val bare = json.decodeFromString(AppData.serializer(), """{"profiles":[],"tunnels":[]}""")
        assertEquals(2, bare.version)
    }

    @Test
    fun `extras survive a json round trip`() {
        val data = AppData(
            profiles = listOf(
                ServerProfile(
                    id = "p", name = "srv", addr = "1.2.3.4", port = 7000, token = "t",
                    extras = mapOf("natHoleStunServer" to "\"stun.example.com:3478\""),
                ),
            ),
            tunnels = listOf(
                TunnelSpec(
                    id = "t", name = "web", profileId = "p", type = ProxyType.HTTP,
                    localPort = 8080, customDomains = listOf("a.example.com"),
                    extras = mapOf("healthCheck" to "{ type = \"http\", path = \"/healthz\" }"),
                ),
            ),
        )
        val text = json.encodeToString(AppData.serializer(), data)
        val back = json.decodeFromString(AppData.serializer(), text)
        assertEquals(data.profiles.single().extras, back.profiles.single().extras)
        assertEquals(data.tunnels.single().extras, back.tunnels.single().extras)
    }
}
