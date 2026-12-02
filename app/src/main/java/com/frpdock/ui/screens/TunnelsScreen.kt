package com.frpdock.ui.screens

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.animateContentSize
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.foundation.Canvas
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.frpdock.core.RuntimeState
import com.frpdock.core.TunnelStatus
import com.frpdock.core.model.Phase
import com.frpdock.core.model.ProxyStatus
import com.frpdock.core.model.ProxyType
import com.frpdock.ui.components.SwipeToDelete
import com.frpdock.core.model.ServerProfile
import com.frpdock.core.model.TunnelSpec
import com.frpdock.data.TunnelRepository
import com.frpdock.service.TunnelService
import com.frpdock.ui.components.Chip
import com.frpdock.ui.components.ScreenTitle
import com.frpdock.ui.components.SectionCard
import com.frpdock.ui.components.StatusWord
import com.frpdock.ui.theme.CardCorner
import com.frpdock.ui.theme.LocalPalette
import com.frpdock.ui.theme.Motion
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * 隧道列表：**按服务器分组**，所有服务器的隧道同时显示、同时跑。
 *
 * 「服务器」不是一个需要用户管理的对象，只是分组标签（地址 + 状态 + 编辑入口）。
 */
@Composable
fun TunnelsScreen(
    onEdit: (String?) -> Unit,
    onEditServer: (String) -> Unit,
    onImport: () -> Unit = {},
    notice: String? = null,
    onDismissNotice: () -> Unit = {},
    onNotice: (String) -> Unit = {},
) {
    val p = LocalPalette.current
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    // rememberSaveable：滑开状态、待删除目标在旋转后不丢（审计 P2）。
    var openedId by rememberSaveable { mutableStateOf<String?>(null) }
    var pendingDelete by remember { mutableStateOf<TunnelSpec?>(null) }
    // Switch 节流：500ms 内只接受第一次点击，防止快速连点触发多次 persist/renderAll。
    var toggleBusy by remember { mutableStateOf(false) }
    LaunchedEffect(toggleBusy) {
        if (toggleBusy) { delay(500); toggleBusy = false }
    }

    val data by TunnelRepository.state.collectAsStateWithLifecycle()
    val servers by RuntimeState.servers.collectAsStateWithLifecycle()

    val groups = data.profiles.map { prof ->
        prof to data.tunnels.filter { it.profileId == prof.id }
}

    // 两级导航：多服务器时先看"哪台服务器"，点进去再看那台上的隧道。
    // 单服务器不摆这一层——多一次点击只是多一次点击。
    val multi = groups.size > 1
    var openServer by rememberSaveable { mutableStateOf<String?>(null) }
    val visible = when {
        !multi -> groups
        openServer == null -> emptyList()
        else -> groups.filter { it.first.id == openServer }
    }

    val total = groups.sumOf { it.second.size }
    // 停在那台服务器上把它删了：退回一级，而不是给用户一个空页面。
    LaunchedEffect(data.profiles) {
        val open = openServer
        if (open != null && data.profiles.none { it.id == open }) openServer = null
    }

    val onlineGroups = groups.count { (prof, _) -> servers[prof.id]?.phase == Phase.ONLINE }
    val anyProcess = groups.any { (prof, _) ->
        val ph = servers[prof.id]?.phase ?: Phase.STOPPED
        ph != Phase.STOPPED && ph != Phase.FAILED
    }

    Box(Modifier.fillMaxSize()) {
        LazyColumn(
            Modifier.fillMaxSize(),
            contentPadding = androidx.compose.foundation.layout.PaddingValues(
                start = 16.dp, end = 16.dp, top = 8.dp, bottom = 96.dp,
            ),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            item {
                ScreenTitle(
                    title = "隧道",
                    subtitle = when {
                        total == 0 -> "还没有隧道"
                        multi && openServer == null ->
                            "${groups.size} 台服务器 · $total 条隧道 · $onlineGroups 台在线"
                        else ->
                            "${visible.firstOrNull()?.first?.name ?: ""} · " +
                                "${visible.sumOf { it.second.size }} 条隧道"
                    },
                    trailing = {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            TextButton(onClick = { onEdit(null) }) {
                                Text("新建", color = p.primary)
                            }
                            TextButton(onClick = onImport) {
                                Text("导入", color = p.primary)
                            }
                        }
                    },
                )
            }

            if (notice != null) {
                item {
                    SectionCard {
                        Column {
                            Text(notice, style = MaterialTheme.typography.bodySmall, color = p.onSurfaceVar)
                            TextButton(onClick = onDismissNotice) {
                                Text("知道了", color = p.primary)
                            }
                        }
                    }
                }
            }

            item {
                GlobalCard(
                    online = onlineGroups,
                    groups = groups.size,
                    anyProcess = anyProcess,
                    onStart = { TunnelService.start(ctx, "ui") },
                    onStop = { TunnelService.stop(ctx) },
                )
            }

            if (total == 0) {
                item {
                    SectionCard {
                        Column {
                            Text("还没有隧道", style = MaterialTheme.typography.titleMedium, color = p.onSurface)
                            Spacer(Modifier.height(6.dp))
                            Text(
                                "点右下角「+」新建一条，或者用右上角「导入」粘贴现成的 frpc 配置。",
                                style = MaterialTheme.typography.bodySmall,
                                color = p.faint,
                            )
                        }
                    }
                }
            }

            if (multi && openServer == null) {
                items(groups, key = { "srvrow-" + it.first.id }) { (prof, tunnels) ->
                    val phase = servers[prof.id]?.phase ?: Phase.STOPPED
                    val online = tunnels.count { t ->
                        servers[prof.id]?.proxies?.firstOrNull { it.name == t.name }?.ok == true
                    }
                    val enabled = tunnels.count { it.enabled }
                    ServerRow(
                        profile = prof,
                        phase = phase,
                        tunnelCount = tunnels.size,
                        onlineCount = online,
                        enabledCount = enabled,
                        onClick = {
                            openServer = prof.id
                            openedId = null
                        },
                    )
                }
            }

            for ((prof, tunnels) in visible) {
                item(key = "server-" + prof.id) {
                    if (multi) {
                        TextButton(onClick = { openServer = null; openedId = null }) {
                            Text("← 所有服务器", color = p.primary)
                        }
                    }
                    ServerHeader(
                        tunnelCount = tunnels.size,
                        profile = prof,
                        phase = servers[prof.id]?.phase ?: Phase.STOPPED,
                        error = servers[prof.id]?.lastError,
                        onEdit = { onEditServer(prof.id) },
                    )
                }
                items(tunnels, key = { it.id }) { t ->
                    SwipeToDelete(
                        isOpen = openedId == t.id,
                        onOpenChange = { open -> openedId = if (open) t.id else null },
                        onDelete = { pendingDelete = t },
                        modifier = Modifier.padding(bottom = 8.dp),
                    ) {
                        TunnelCard(
                            tunnel = t,
                            status = servers[prof.id]?.proxies?.firstOrNull { it.name == t.name },
                            serverPhase = servers[prof.id]?.phase ?: Phase.STOPPED,
                            serverAddr = prof.addr,
                            // 滑开状态点卡片 = 收回去，而不是进编辑页（否则容易误触）。
                            onClick = {
                                if (openedId == t.id) openedId = null else onEdit(t.id)
                            },
                            onToggle = { enabled ->
                                if (!toggleBusy) {
                                    toggleBusy = true
                                    scope.launch {
                                        // 必须走 setEnabledAndApply：只改配置不 reload，frps 上那个端口
                                        // 仍然开着（实测继续可用 56 秒），界面上是"关了但还通"。
                                        val ok = TunnelRepository.setEnabledAndApply(t.id, enabled)
                                        if (!ok) {
                                            // 失败要让开关退回原状态并明确告知，不能停在"看起来成功"。
                                            onNotice(
                                                if (enabled) "「${t.name}」未能启用：frpc 没有接受新配置，请检查日志"
                                                else "「${t.name}」未能停用：frpc 仍在运行旧配置，请检查日志"
                                            )
                                        }
                                    }
                                }
                            },
                        )
                    }
                }
            }
        }

    }

    // 删除前必须二次确认：右滑只是"露出按钮"，真正删除要在弹窗里再点一次。
    pendingDelete?.let { target ->
        AlertDialog(
            onDismissRequest = { pendingDelete = null },
            title = { Text("删除这条隧道？") },
            text = {
                Text(
                    "「${target.name}」会从配置里移除，frpc 收到 reload 后不再注册这个代理。删除后无法撤销。",
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    val id = target.id
                    pendingDelete = null
                    openedId = null
                    scope.launch {
                        TunnelRepository.deleteTunnel(id)
                        TunnelRepository.reloadRunning()
                    }
                }) {
                    Text("删除", color = p.error)
                }
            },
            dismissButton = {
                TextButton(onClick = { pendingDelete = null }) { Text("取消") }
            },
        )
    }
}

/**
 * 一级列表里的一行服务器。
 *
 * 这一层存在的理由：服务器一多，平铺「服务器标题 + 它下面所有隧道」会让列表长得没有边界，
 * 想改第二台服务器的某条隧道要滑很久。分两级之后一级只回答一个问题——
 * 哪台服务器有问题（在线几条 / 共几条），点进去才看细节。
 */
@Composable
private fun ServerRow(
    profile: ServerProfile,
    phase: Phase,
    tunnelCount: Int,
    onlineCount: Int,
    enabledCount: Int,
    onClick: () -> Unit,
) {
    val p = LocalPalette.current
    val rt = RuntimeState.runtimeOf(profile.id)
    SectionCard {
        Row(
            Modifier
                .fillMaxWidth()
                .clickable(onClick = onClick)
                .padding(vertical = 2.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f)) {
                Text(
                    profile.name.ifBlank { "未命名服务器" },
                    style = MaterialTheme.typography.titleMedium,
                    color = p.onSurface,
                )
                Spacer(Modifier.height(2.dp))
                Text(
                    if (profile.addr.isBlank()) "还没填地址" else "${profile.addr}:${profile.port}",
                    style = MaterialTheme.typography.labelSmall,
                    fontFamily = FontFamily.Monospace,
                    color = p.faint,
                )
                Spacer(Modifier.height(6.dp))
                Text(
                    if (tunnelCount == 0) "0 条隧道"
                    else "$tunnelCount 条隧道 · 启用 $enabledCount · 在线 $onlineCount",
                    style = MaterialTheme.typography.bodySmall,
                    color = p.onSurfaceVar,
                )
                if (!rt.lastError.isNullOrBlank()) {
                    Spacer(Modifier.height(2.dp))
                    Text(
                        rt.lastError,
                        style = MaterialTheme.typography.labelSmall,
                        color = p.error,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            Spacer(Modifier.width(8.dp))
            StatusWord(phase)
        }
    }
}

@Composable
private fun ServerHeader(
    profile: ServerProfile,
    tunnelCount: Int,
    phase: Phase,
    error: String?,
    onEdit: () -> Unit,
) {
    val p = LocalPalette.current
    Column(Modifier.padding(top = 6.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(
                    if (profile.addr.isBlank()) "还没填地址" else "${profile.addr}:${profile.port}",
                    style = MaterialTheme.typography.labelLarge,
                    fontFamily = FontFamily.Monospace,
                    color = p.onSurfaceVar,
                )
                // 空服务器要显式写「0 条隧道」：它自己就是被这一行救回来的。
                // 否则删掉最后一条隧道后，这台服务器会静默从列表消失，连编辑入口都点不到。
                if (tunnelCount == 0) {
                    Text(
                        "0 条隧道 · 点右侧铅笔可编辑或删除",
                        style = MaterialTheme.typography.labelSmall,
                        color = p.faint,
                    )
                }
            }
            StatusWord(phase)
            Spacer(Modifier.width(4.dp))
            Icon(
                Icons.Filled.Edit,
                contentDescription = "编辑服务器",
                tint = p.faint,
                modifier = Modifier
                    .clickable(onClick = onEdit)
                    .padding(6.dp)
                    .height(16.dp)
                    .width(16.dp),
            )
        }
        if (!error.isNullOrBlank()) {
            Text(
                error,
                style = MaterialTheme.typography.labelSmall,
                color = p.error,
                modifier = Modifier.padding(top = 2.dp),
            )
        }
    }
}

@Composable
private fun GlobalCard(
    online: Int,
    groups: Int,
    anyProcess: Boolean,
    onStart: () -> Unit,
    onStop: () -> Unit,
) {
    val p = LocalPalette.current
    SectionCard {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                if (groups == 0) "未配置" else "$online / $groups 台在线",
                style = MaterialTheme.typography.titleMedium,
                color = p.onSurface,
                modifier = Modifier.weight(1f),
            )
            if (anyProcess) {
                TextButton(onClick = onStop) { Text("全部停止") }
            } else {
                TextButton(onClick = onStart) { Text("全部启动") }
            }
        }
    }
}

@Composable
private fun TunnelCard(
    tunnel: TunnelSpec,
    status: ProxyStatus?,
    serverPhase: Phase,
    serverAddr: String,
    onClick: () -> Unit,
    onToggle: (Boolean) -> Unit,
) {
    val p = LocalPalette.current
    val ctx = LocalContext.current
    // 隧道状态与服务器状态分开算：服务器没登录时这里得到 SERVER_DOWN/SERVER_CONNECTING，
    // 而不是含糊的「启动中」——这两件事用户要做的事完全不同。
    val tunnelState = TunnelStatus.derive(tunnel.enabled, status, serverPhase)
    val localPhase = tunnelState.phase

    Box(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(CardCorner))
            .background(p.surface)
            .border(1.dp, p.border, RoundedCornerShape(CardCorner))
            .clickable(onClick = onClick)
            // 卡片内容高度变化（错误行出现/消失）时平滑过渡，不跳动。
            .animateContentSize(animationSpec = Motion.standard())
            .padding(14.dp),
    ) {
        Column {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    tunnel.name,
                    style = MaterialTheme.typography.titleMedium,
                    color = animateColorAsState(
                        targetValue = if (tunnel.enabled) p.onSurface else p.faint,
                        animationSpec = Motion.colorShift(),
                        label = "nameColor",
                    ).value,
                    modifier = Modifier.weight(1f),
                )
                Chip(tunnel.type.name)
                if (tunnel.tlsTerminate) {
                    Spacer(Modifier.width(4.dp))
                    Chip("TLS")
                }
                Spacer(Modifier.width(8.dp))
                Switch(checked = tunnel.enabled, onCheckedChange = onToggle)
            }
            Spacer(Modifier.height(8.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    localPart(tunnel),
                    style = MaterialTheme.typography.bodySmall,
                    fontFamily = FontFamily.Monospace,
                    color = p.onSurfaceVar,
                    modifier = Modifier.weight(1f, fill = false),
                )
                Spacer(Modifier.width(6.dp))
                when (tunnel.type) {
                    ProxyType.TCP, ProxyType.UDP -> {
                        Text("\u2192", style = MaterialTheme.typography.bodySmall, color = p.faint)
                        Spacer(Modifier.width(6.dp))
                        val port = tunnel.remotePort
                        if (port != null) {
                            CopyChip(
                                label = port.toString(),
                                copied = "$serverAddr:$port",
                                onCopied = { text -> copyAndToast(ctx, text) },
                            )
                        } else {
                            Text("?", style = MaterialTheme.typography.bodySmall, color = p.faint)
                        }
                    }
                    ProxyType.HTTP -> Text(
                        tunnel.customDomains.firstOrNull() ?: tunnel.subdomain ?: "?",
                        style = MaterialTheme.typography.bodySmall,
                        fontFamily = FontFamily.Monospace,
                        color = p.onSurfaceVar,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    ProxyType.HTTPS -> Text(
                        "https://" + (tunnel.customDomains.firstOrNull() ?: tunnel.subdomain ?: "?"),
                        style = MaterialTheme.typography.bodySmall,
                        fontFamily = FontFamily.Monospace,
                        color = p.onSurfaceVar,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                Spacer(Modifier.width(8.dp))
                StatusWord(localPhase, label = tunnelState.label)
            }
            if (status?.err?.isNotBlank() == true) {
                Spacer(Modifier.height(6.dp))
                Text(status.err, style = MaterialTheme.typography.bodySmall, color = p.error)
            }
            Spacer(Modifier.height(6.dp))
            Text(
                "流量 — · frpc 不提供流量统计",
                style = MaterialTheme.typography.labelSmall,
                color = p.faint,
            )
        }
    }
}

/** 本机这一端：连接信息永远是"地址:端口"，没有远程端口时也照原样显示。 */
private fun localPart(t: TunnelSpec): String = t.localIp + ":" + t.localPort

/**
 * 公网入口的复制按钮。
 *
 * 显示的是 remotePort（不带冒号，因为服务器地址已经在左边那一段里出现过一次了），
 * 点一下把「服务器地址:端口」整串放进剪贴板 —— 这才是别人真正要粘走的东西。
 */
@Composable
private fun CopyChip(label: String, copied: String, onCopied: (String) -> Unit) {
    val p = LocalPalette.current
    Row(
        Modifier
            .clip(RoundedCornerShape(6.dp))
            .background(p.primary.copy(alpha = 0.12f))
            .clickable { onCopied(copied) }
            .padding(horizontal = 7.dp, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        CopyGlyph(color = p.primary)
        Spacer(Modifier.width(5.dp))
        Text(
            label,
            style = MaterialTheme.typography.labelMedium,
            fontFamily = FontFamily.Monospace,
            color = p.primary,
        )
    }
}

/** 两个叠在一起的圆角方框 = 通用的"复制"图形，不引 icons-extended。 */
@Composable
private fun CopyGlyph(color: Color, size: Dp = 12.dp) {
    Canvas(Modifier.size(size)) {
        val w = this.size.width
        val sw = w * 0.10f
        val corner = CornerRadius(w * 0.14f, w * 0.14f)
        drawRoundRect(
            color = color,
            topLeft = Offset(w * 0.30f, w * 0.02f),
            size = Size(w * 0.66f, w * 0.66f),
            cornerRadius = corner,
            style = Stroke(width = sw),
        )
        drawRoundRect(
            color = color,
            topLeft = Offset(w * 0.04f, w * 0.32f),
            size = Size(w * 0.66f, w * 0.66f),
            cornerRadius = corner,
            style = Stroke(width = sw),
        )
    }
}

private fun copyAndToast(ctx: android.content.Context, text: String) {
    val cm = ctx.getSystemService(android.content.Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
    cm.setPrimaryClip(android.content.ClipData.newPlainText("frp 地址", text))
    android.util.Log.i("FrpDock/app", "已复制到剪贴板: " + text)
    // Android 13+ 系统自己会弹"已复制"，我们再弹一次就重复了。
    if (android.os.Build.VERSION.SDK_INT < 33) {
        android.widget.Toast.makeText(ctx, "已复制 " + text, android.widget.Toast.LENGTH_SHORT).show()
    }
}

