package com.frpdock.ui.screens

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.frpdock.core.RuntimeState
import com.frpdock.ui.components.ScreenTitle
import com.frpdock.ui.theme.LocalPalette

/**
 * 日志页。内容是 frpc 的 stdout 原样行 + App 自己的状态行。
 * 不上颜色分类过滤器：真的排障时你要的是「全部、按时间、能看到原始文本」。
 *
 * 但 frpc 对"本地服务没起来"是每 60 秒原样重打一条，300 行两小时就刷满，真正的线索被挤走。
 * 所以**连续**同模板行（去掉数字后相同）折叠成一行「×N」，点一下展开看原样；原始行一条不少。
 */
@Composable
fun LogsScreen() {
    val p = LocalPalette.current
    val logs by RuntimeState.logs.collectAsStateWithLifecycle()
    val listState = rememberLazyListState()
    var expanded by remember { mutableStateOf(false) }
    val rows = remember(logs) { collapseLogs(logs) }

    LaunchedEffect(logs.size) {
        if (rows.isNotEmpty()) listState.animateScrollToItem(rows.lastIndex)
    }

    Column(Modifier.fillMaxSize()) {
        ScreenTitle(
            title = "日志",
            subtitle = if (rows.size == logs.size) "${logs.size} 行" else "${logs.size} 行 · 折叠为 ${rows.size} 条",
            trailing = {
                Row {
                    if (rows.size != logs.size) {
                        TextButton(onClick = { expanded = !expanded }) { Text(if (expanded) "折叠" else "展开") }
                    }
                    TextButton(onClick = { RuntimeState.clearLogs() }) { Text("清空") }
                }
            },
        )
        LazyColumn(
            state = listState,
            modifier = Modifier.fillMaxSize().padding(horizontal = 12.dp),
            verticalArrangement = Arrangement.spacedBy(2.dp),
            contentPadding = androidx.compose.foundation.layout.PaddingValues(bottom = 24.dp),
        ) {
            items(rows) { row ->
                val base = row.lines.last()
                Text(
                    buildString {
                        append(base.time)
                        if (row.count > 1 && !expanded) append("  ×${row.count}  ") else append("  ")
                        append(base.text)
                        if (row.count > 1 && expanded) append("   （${row.firstTime}–${row.lastTime}）")
                    },
                    style = MaterialTheme.typography.bodySmall,
                    fontFamily = FontFamily.Monospace,
                    color = if (base.error) p.error else p.onSurfaceVar,
                    modifier = Modifier.fillMaxWidth().let { m ->
                        if (row.count > 1) m.clickable { expanded = !expanded } else m
                    },
                )
            }
        }
    }
}

/** 一组折叠后的行。[count] 为几条原样行，[lines] 保留全部（展开时用）。 */
data class CollapsedRow(
    val lines: List<RuntimeState.LogLine>,
    val count: Int,
    val firstTime: String,
    val lastTime: String,
)

private val TEMPLATE_NUM = Regex("[0-9]+")
private fun templateOf(text: String) = TEMPLATE_NUM.replace(text, "#")

/** 连续同模板行折成一条；非连续的不合并，保留时间顺序。 */
internal fun collapseLogs(logs: List<RuntimeState.LogLine>): List<CollapsedRow> {
    val out = ArrayList<CollapsedRow>()
    for (l in logs) {
        val key = templateOf(l.text)
        val last = out.lastOrNull()
        if (last != null && templateOf(last.lines.last().text) == key) {
            out[out.lastIndex] = last.copy(lines = last.lines + l, count = last.count + 1, lastTime = l.time)
        } else {
            out += CollapsedRow(listOf(l), 1, l.time, l.time)
        }
    }
    return out
}

/** 测试入口（同包 internal 即可，这里只为让单测不用碰 Compose 运行时）。 */
internal fun collapseLogsForTest(logs: List<RuntimeState.LogLine>): List<CollapsedRow> = collapseLogs(logs)
