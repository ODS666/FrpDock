package com.frpdock.core

import com.frpdock.core.model.AppData
import com.frpdock.core.model.ServerProfile
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class TokenVaultTest {

    private fun data(vararg tokens: Pair<String, String>) = AppData(
        profiles = tokens.map { (id, t) ->
            ServerProfile(id = id, name = "s-$id", addr = "$id.example.com", token = t)
        },
    )

    @Test
    fun `摘掉的 token 能原样装回`() {
        val original = data("a" to "tok-a", "b" to "tok-b")
        val extracted = TokenVault.extract(original)
        val blanked = TokenVault.blank(original)
        assertTrue(blanked.profiles.all { it.token.isEmpty() })
        assertEquals(original, TokenVault.merge(blanked, extracted))
    }

    @Test
    fun `空 token 不进保险箱`() {
        val extracted = TokenVault.extract(data("a" to "", "b" to "tok-b"))
        assertEquals(mapOf("b" to "tok-b"), extracted)
    }

    @Test
    fun `装不回来的服务器被列出来`() {
        // 系统密钥重置后 secrets.enc 解不出东西：这些服务器必须被点名，让用户重填。
        val blanked = TokenVault.blank(data("a" to "x", "b" to ""))
        val merged = TokenVault.merge(blanked, emptyMap())
        assertTrue(merged.profiles.all { it.token.isEmpty() })
        assertEquals(listOf("a", "b"), TokenVault.missing(blanked, emptyMap()))
    }

    @Test
    fun `已有 token 的服务器不会被空值覆盖`() {
        // 保险箱里有 a 但没有 c：c 必须原样保留（例如刚从导入里填好还没来得及落盘）。
        val blanked = data("a" to "", "c" to "tok-c")
        val merged = TokenVault.merge(blanked, mapOf("a" to "tok-a"))
        assertEquals("tok-a", merged.profiles.first { it.id == "a" }.token)
        assertEquals("tok-c", merged.profiles.first { it.id == "c" }.token)
        assertEquals(emptyList<String>(), TokenVault.missing(merged, mapOf("a" to "tok-a")))
    }
}
