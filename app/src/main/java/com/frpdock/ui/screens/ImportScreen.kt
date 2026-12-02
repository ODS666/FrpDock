package com.frpdock.ui.screens

import android.content.Context
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CheckboxDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.frpdock.core.RuntimeState
import com.frpdock.core.readAtMost
import com.frpdock.data.TunnelRepository
import com.frpdock.import.ConfigFormat
import com.frpdock.import.ConfigImporter
import com.frpdock.import.ImportDecision
import com.frpdock.import.ImportException
import com.frpdock.import.ImportPlan
import com.frpdock.import.ImportPlanner
import com.frpdock.ui.components.Chip
import com.frpdock.ui.components.FieldLabel
import com.frpdock.ui.components.ScreenTitle
import com.frpdock.ui.components.SectionCard
import com.frpdock.ui.theme.CardCorner
import com.frpdock.ui.theme.LocalPalette
import com.frpdock.ui.theme.ScreenPadding
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.nio.charset.Charset

/**
 * 配置导入页：粘贴或选文件 → 解析预览 → 逐条确认 → 落库并 reload。
 *
 * 两个刻意的设计：
 * 1. 解析与导入分两步。用户能看到「哪条会新增、哪条会覆盖、哪条被跳过以及为什么」，
 *    而不是点一下就把 30 条隧道灌进去。
 * 2. 编码按「UTF-8 失败退 GB18030」处理。frp 配置在 Windows 上常被存成 GBK，
 *    直接按 UTF-8 读会得到一堆 U+FFFD，用户只会看到"解析失败"却不知道原因。
 */
private const val MAX_CONFIG_BYTES = 1 shl 20

@Composable
fun ImportScreen(
    onApplied: (String) -> Unit,
    onBack: () -> Unit,
    initialText: String = "",
) {
    // 本页会把含 auth.token 的整段配置明文铺在屏幕上：进入时禁截屏，离开时恢复。
    // 全局加 FLAG_SECURE 会让整个 App 截屏全黑，所以只在需要的地方开。
    val view = LocalView.current
    DisposableEffect(view) {
        val w = (view.context as? android.app.Activity)?.window
        w?.addFlags(android.view.WindowManager.LayoutParams.FLAG_SECURE)
        onDispose { w?.clearFlags(android.view.WindowManager.LayoutParams.FLAG_SECURE) }
    }

    val p = LocalPalette.current
    val scope = rememberCoroutineScope()
    val context = LocalContext.current

    var text by remember { mutableStateOf(initialText) }
    var plan by remember { mutableStateOf<ImportPlan?>(null) }
    var selected by remember { mutableStateOf<Set<String>>(emptySet()) }
    var error by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }

    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            error = null
            try {
                val t = withContext(Dispatchers.IO) { readConfigText(context, uri) }
                text = t
                plan = null
            } catch (e: Exception) {
                error = "读取文件失败：${e.message}"
            }
        }
    }

    Column(
        Modifier
            .fillMaxWidth()
            .padding(horizontal = ScreenPadding)
            .verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        ScreenTitle(
            title = "导入配置",
            subtitle = "支持 frpc 的 ini / toml / json，任意 frps",
            trailing = {
                TextButton(onClick = onBack) { Text("返回", color = p.primary) }
            },
        )

        SectionCard {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                FieldLabel("配置内容")
                OutlinedTextField(
                    value = text,
                    onValueChange = { text = it; plan = null; error = null },
                    modifier = Modifier.fillMaxWidth().heightIn(min = 180.dp, max = 320.dp),
                    placeholder = {
                        Text(
                            "把 frpc.toml / frpc.ini / frpc.json 的内容粘到这里",
                            color = p.faint,
                            style = MaterialTheme.typography.bodySmall,
                        )
                    },
                    textStyle = MaterialTheme.typography.bodySmall.copy(
                        fontFamily = FontFamily.Monospace,
                        fontSize = 12.sp,
                    ),
                    colors = OutlinedTextFieldDefaults.colors(
                        focusedBorderColor = p.primary,
                        unfocusedBorderColor = p.border,
                        focusedTextColor = p.onSurface,
                        unfocusedTextColor = p.onSurface,
                    ),
                )

                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    TextButton(onClick = { picker.launch(arrayOf("*/*")) }) {
                        Text("选择文件", color = p.primary)
                    }
                    TextButton(enabled = text.isNotBlank() && !busy, onClick = {
                        scope.launch {
                            error = null
                            busy = true
                            try {
                                val draft = withContext(Dispatchers.IO) { ConfigImporter.parseAuto(text) }
                                val data = TunnelRepository.state.value
                                val built = withContext(Dispatchers.Default) { ImportPlanner.plan(draft, data) }
                                plan = built
                                selected = built.items
                                    .filter { it.decision != ImportDecision.SKIP }
                                    .map { it.draft.name }
                                    .toSet()
                            } catch (e: ImportException) {
                                error = e.message
                            } catch (e: Exception) {
                                error = "解析失败：${e.message}"
                            } finally {
                                busy = false
                            }
                        }
                    }) {
                        Text(if (busy) "解析中…" else "解析", color = p.primary)
                    }
                    if (text.isNotBlank()) {
                        TextButton(onClick = { text = ""; plan = null; error = null }) {
                            Text("清空", color = p.faint)
                        }
                    }
                }

                error?.let {
                    Text(it, color = p.error, style = MaterialTheme.typography.bodySmall)
                }
            }
        }

        val current = plan
        if (current != null) {
            PreviewBlock(
                plan = current,
                selected = selected,
                onToggle = { name ->
                    selected = if (name in selected) selected - name else selected + name
                },
                busy = busy,
                onApply = {
                    scope.launch {
                        busy = true
                        try {
                            val result = ImportPlanner.apply(current, selected)
                            // 一次 reload 覆盖所有新增/覆盖，避免 N 条触发 N 次
                            if (result.added + result.overwritten > 0) {
                                withContext(Dispatchers.IO) { TunnelRepository.reloadRunning() }
                            }
                            onApplied(result.summary() + if (result.failures.isEmpty()) "" else "：" + result.failures.first())
                        } catch (e: Exception) {
                            // 落库/渲染失败不能让 busy 永久为 true，也不能把异常抛到协程外崩 App
                            error = "导入失败：" + (e.message ?: e.javaClass.simpleName)
                        } finally {
                            busy = false
                        }
                    }
                },
                onDiscard = { plan = null },
            )
        } else {
            SectionCard {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text("导入说明", color = p.onSurface, fontWeight = FontWeight.Medium,
                        style = MaterialTheme.typography.bodyMedium)
                    listOf(
                        "ini 是旧格式（frp 0.52 起弃用），导入后统一存成 toml。",
                        "同名隧道会提示覆盖；域名被别人占用会直接跳过并说明原因。",
                        "stcp / xtcp / sudp 这类点对点类型本 App 还不支持，会被跳过。",
                        "本 App 不认识的键不会写进新配置，会在预览里列出来。",
                    ).forEach {
                        Text("· $it", color = p.onSurfaceVar, style = MaterialTheme.typography.bodySmall)
                    }
                }
            }
        }

        Spacer(Modifier.height(24.dp))
    }
}

@Composable
private fun PreviewBlock(
    plan: ImportPlan,
    selected: Set<String>,
    onToggle: (String) -> Unit,
    busy: Boolean,
    onApply: () -> Unit,
    onDiscard: () -> Unit,
) {
    val p = LocalPalette.current

    SectionCard {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    plan.profile.name,
                    color = p.onSurface,
                    fontWeight = FontWeight.Medium,
                    style = MaterialTheme.typography.bodyLarge,
                )
                Spacer(Modifier.width(8.dp))
                Chip(if (plan.profileIsNew) "新服务器" else "已有服务器", p.primary)
            }
            Text(
                "${plan.profile.addr}:${plan.profile.port}  ·  " +
                    (if (plan.profile.token.isBlank()) "无 token" else "已带 token"),
                color = p.onSurfaceVar,
                style = MaterialTheme.typography.bodySmall,
                fontFamily = FontFamily.Monospace,
            )
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Chip("新增 ${plan.addCount}", p.online)
                if (plan.overwriteCount > 0) Chip("覆盖 ${plan.overwriteCount}", p.warn)
                if (plan.skipCount > 0) Chip("跳过 ${plan.skipCount}", p.faint)
            }
        }
    }

    if (plan.warnings.isNotEmpty()) {
        SectionCard {
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                FieldLabel("注意")
                plan.warnings.forEach {
                    Text("· $it", color = p.warn, style = MaterialTheme.typography.bodySmall)
                }
            }
        }
    }

    plan.items.forEach { item ->
        val checked = item.draft.name in selected
        val tone = when (item.decision) {
            ImportDecision.ADD -> p.online
            ImportDecision.OVERWRITE -> p.warn
            ImportDecision.SKIP -> p.faint
        }
        val label = when (item.decision) {
            ImportDecision.ADD -> "新增"
            ImportDecision.OVERWRITE -> "覆盖"
            ImportDecision.SKIP -> "跳过"
        }
        Box(
            Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(CardCorner))
                .background(p.surface)
                .border(1.dp, p.border, RoundedCornerShape(CardCorner)),
        ) {
            Row(
                Modifier
                    .fillMaxWidth()
                    .clickable(enabled = item.selectable) { onToggle(item.draft.name) }
                    .padding(start = 4.dp, end = 14.dp, top = 10.dp, bottom = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Checkbox(
                    checked = checked,
                    onCheckedChange = { if (item.selectable) onToggle(item.draft.name) },
                    enabled = item.selectable,
                    colors = CheckboxDefaults.colors(
                        checkedColor = p.primary,
                        uncheckedColor = p.faint,
                    ),
                )
                Column(Modifier.weight(1f)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            item.draft.name,
                            color = if (item.selectable) p.onSurface else p.faint,
                            style = MaterialTheme.typography.bodyMedium,
                            fontWeight = FontWeight.Medium,
                        )
                        Spacer(Modifier.width(8.dp))
                        Chip(item.draft.type.uppercase(), p.onSurfaceVar)
                        Spacer(Modifier.width(6.dp))
                        Chip(label, tone)
                    }
                    Text(
                        buildString {
                            append("${item.draft.localIp}:${item.draft.localPort ?: "-"}")
                            item.draft.remotePort?.let { append("  →  :$it") }
                            item.draft.domains.firstOrNull()?.let { append("  ·  $it") }
                        },
                        color = p.onSurfaceVar,
                        style = MaterialTheme.typography.bodySmall,
                        fontFamily = FontFamily.Monospace,
                    )
                    item.note?.let {
                        Text(it, color = tone, style = MaterialTheme.typography.bodySmall)
                    }
                }
            }
        }
    }

    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        TextButton(onClick = onDiscard, enabled = !busy) { Text("重新解析", color = p.faint) }
        TextButton(
            enabled = !busy && selected.isNotEmpty(),
            onClick = onApply,
        ) {
            Text(
                if (busy) "导入中…" else "导入 ${plan.items.count { it.decision != ImportDecision.SKIP && it.draft.name in selected }} 条",
                color = if (selected.isEmpty()) p.faint else p.primary,
                fontWeight = FontWeight.Medium,
            )
        }
    }
}

/**
 * 读配置文本。UTF-8 优先，遇到非法字节退回 GB18030——
 * frp 配置在 Windows 上常被存成 GBK，按 UTF-8 硬读会得到一片替换字符。
 */
private fun readConfigText(context: Context, uri: Uri): String {
    // 限长读取：readBytes() 会把任意大小的文件整个读进内存（选到 100MB 就 OOM）
    val bytes = context.contentResolver.openInputStream(uri)?.use { ins ->
        val buf = ins.readAtMost(MAX_CONFIG_BYTES)
        if (buf.size > MAX_CONFIG_BYTES) {
            throw IllegalStateException("配置文件超过 " + (MAX_CONFIG_BYTES / 1024) + " KiB，已拒绝")
        }
        buf
    }
        ?: throw IllegalStateException("无法打开文件")
    val utf8 = String(bytes, Charsets.UTF_8)
    if ('\uFFFD' !in utf8) return utf8
    val gb = runCatching { String(bytes, Charset.forName("GB18030")) }.getOrNull()
    return if (gb != null && '\uFFFD' !in gb) gb else utf8
}