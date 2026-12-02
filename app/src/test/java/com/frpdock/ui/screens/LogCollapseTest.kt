package com.frpdock.ui.screens

import com.frpdock.core.RuntimeState
import org.junit.Assert.assertEquals
import org.junit.Test

/** 日志折叠：连续同模板行折成「×N」，非连续的不合并。 */
class LogCollapseTest {

    private fun l(t: String, text: String) = RuntimeState.LogLine(time = t, text = text, error = true)

    @Test
    fun `consecutive same template collapse into one row`() {
        val logs = listOf(
            l("09:18:22", "[E] [proxy/proxy.go:240] [c96310d9] [ace3] connect to local service [127.0.0.1:8765] error: dial tcp 127.0.0.1:8765: connect: connection refused"),
            l("09:18:25", "[E] [proxy/proxy.go:240] [c96310d9] [ace3] connect to local service [127.0.0.1:8765] error: dial tcp 127.0.0.1:8765: connect: connection refused"),
            l("09:19:25", "[E] [proxy/proxy.go:240] [c96310d9] [ace3] connect to local service [127.0.0.1:8765] error: dial tcp 127.0.0.1:8765: connect: connection refused"),
        )
        val rows = collapseLogsForTest(logs)
        assertEquals(1, rows.size)
        assertEquals(3, rows[0].count)
        assertEquals("09:18:22", rows[0].firstTime)
        assertEquals("09:19:25", rows[0].lastTime)
    }

    @Test
    fun `different templates and non-adjacent repeats are kept apart`() {
        val refused = "[E] connect to local service [127.0.0.1:8765] error: connection refused"
        val logs = listOf(
            l("09:18:22", refused),
            l("09:18:23", "[I] login to server success"),
            l("09:18:24", refused),
            l("09:18:25", "[E] connect to local service [127.0.0.1:9090] error: connection refused"),
            l("09:18:26", "[E] connect to local service [127.0.0.1:9090] error: connection refused"),
        )
        val rows = collapseLogsForTest(logs)
        // 模板把数字抹掉后，8765 与 9090 的 refused 是同一模板且相邻 → 合并：refused / login / refused×3
        // （这是有意的取舍：相邻的本地拒绝无论端口都是同一件事，展开后原样行端口仍在）
        assertEquals(3, rows.size)
        assertEquals(listOf(1, 1, 3), rows.map { it.count })
    }
}
