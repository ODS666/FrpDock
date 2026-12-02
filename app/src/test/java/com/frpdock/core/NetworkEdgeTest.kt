package com.frpdock.core

import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 网络边沿检测：只有「无网 → 有网」才算恢复，首次回调与重复回调都不算。 */
class NetworkEdgeTest {

    @Test
    fun `first callback never counts as restored`() {
        val e = NetworkEdge()
        assertNull(e.current())
        // 进程刚起来就有网：frpc 自己会连，不该被当成"网络刚恢复"而多打一次 reload。
        assertFalse(e.onUpdate(true))
        assertTrue(e.current() == true)
    }

    @Test
    fun `first callback without network is not restored`() {
        val e = NetworkEdge()
        assertFalse(e.onUpdate(false))
        assertFalse(e.current() == true)
    }

    @Test
    fun `losing then regaining network counts exactly once`() {
        val e = NetworkEdge()
        e.onUpdate(true)
        assertFalse(e.onUpdate(false))   // 掉线
        assertFalse(e.onUpdate(false))   // 持续无网
        assertTrue(e.onUpdate(true))     // 恢复 —— 只有这一次为 true
        assertFalse(e.onUpdate(true))    // 网络继续正常，不该再触发
    }

    @Test
    fun `regaining then losing again counts again`() {
        val e = NetworkEdge()
        e.onUpdate(true)
        e.onUpdate(false)
        assertTrue(e.onUpdate(true))
        e.onUpdate(false)
        assertTrue(e.onUpdate(true))
    }
}
