package com.frpdock.core.toml

import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * 解析器的健壮性回归：深嵌套输入必须抛 [TomlException]，不能把 StackOverflowError 抛给上层
 * （那是 Error，会穿过 catch(Exception) 直接把 App 干掉）。
 */
class TomlDepthTest {

    @Test
    fun `深嵌套数组抛 TomlException 而不是 StackOverflowError`() {
        val deep = "a = " + "[".repeat(5000) + "]".repeat(5000)
        try {
            parseToml(deep)
            fail("应当抛 TomlException")
        } catch (e: TomlException) {
            assertTrue("提示应说明嵌套过深: ${e.message}", e.message!!.contains("嵌套过深"))
        }
    }

    @Test
    fun `深嵌套行内表同样被拦下`() {
        val deep = "a = " + "{b = ".repeat(3000) + "1" + "}".repeat(3000)
        try {
            parseToml(deep)
            fail("应当抛 TomlException")
        } catch (e: TomlException) {
            assertTrue(e.message!!.contains("嵌套过深"))
        }
    }

    @Test
    fun `正常深度的数组仍然可以解析`() {
        val v = parseToml("a = [[1, 2], [3]]")
        assertTrue(v is TomlValue.Table)
    }
}
