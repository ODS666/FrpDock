package com.frpdock.ui.screens

import androidx.compose.foundation.background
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
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.frpdock.core.cert.CertStore
import com.frpdock.core.model.ProxyType
import com.frpdock.data.TunnelRepository
import com.frpdock.ui.components.FieldLabel
import com.frpdock.ui.components.ScreenTitle
import com.frpdock.ui.components.SectionCard
import com.frpdock.ui.theme.LocalPalette
import kotlinx.coroutines.launch

@Composable
fun TunnelEditScreen(tunnelId: String?, onDone: () -> Unit) {
    val p = LocalPalette.current
    val scope = rememberCoroutineScope()
    val data by TunnelRepository.state.collectAsStateWithLifecycle()

    val existing = remember(tunnelId, data.tunnels) { data.tunnel(tunnelId) }
    val base = remember(tunnelId) {
        existing ?: TunnelRepository.newTunnel(data.activeProfile?.id ?: "")
    }

    var name by remember(tunnelId) { mutableStateOf(base.name) }
    var type by remember(tunnelId) { mutableStateOf(base.type) }
    var localIp by remember(tunnelId) { mutableStateOf(base.localIp) }
    var localPort by remember(tunnelId) { mutableStateOf(base.localPort.takeIf { it > 0 }?.toString() ?: "") }
    var remotePort by remember(tunnelId) { mutableStateOf(base.remotePort?.toString() ?: "") }
    var domains by remember(tunnelId) { mutableStateOf(base.customDomains.joinToString(", ")) }
    var certId by remember(tunnelId) { mutableStateOf(base.certId ?: "") }
    var tlsTerminate by remember(tunnelId) { mutableStateOf(base.tlsTerminate) }
    var error by remember(tunnelId) { mutableStateOf<String?>(null) }

    // 证书列表只在进入页面时读一次；导入新证书后回到这里会重新组合。
    val certs = remember { CertStore.list() }
    val isPortType = type == ProxyType.TCP || type == ProxyType.UDP
    val needsCert = type == ProxyType.HTTPS || (isPortType && tlsTerminate)

    Column(Modifier.fillMaxSize()) {
        ScreenTitle(
            title = if (tunnelId == null) "新建隧道" else "编辑隧道",
            subtitle = if (tunnelId == null) "保存后会立刻渲染并热加载" else base.name,
            trailing = { TextButton(onClick = onDone) { Text("取消") } },
        )

        Column(
            Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            SectionCard {
                Column {
                    FieldLabel("代理名（frps 上唯一）")
                    OutlinedTextField(
                        value = name,
                        onValueChange = { name = it.trim() },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Spacer(Modifier.height(12.dp))
                    FieldLabel("类型")
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        ProxyType.entries.forEach { t ->
                            TypeChip(t.name, t == type) {
                                type = t
                                if (t != ProxyType.TCP && t != ProxyType.UDP) tlsTerminate = false
                            }
                        }
                    }
                }
            }

            SectionCard {
                Column {
                    FieldLabel("本地地址")
                    OutlinedTextField(
                        value = localIp,
                        onValueChange = { localIp = it.trim() },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Spacer(Modifier.height(12.dp))
                    FieldLabel(if (isPortType && tlsTerminate) "本地端口（明文 HTTP 服务）" else "本地端口")
                    OutlinedTextField(
                        value = localPort,
                        onValueChange = { localPort = it.filter(Char::isDigit) },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )

                    if (isPortType) {
                        Spacer(Modifier.height(12.dp))
                        FieldLabel("远程端口（frps 上对外暴露）")
                        OutlinedTextField(
                            value = remotePort,
                            onValueChange = { remotePort = it.filter(Char::isDigit) },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth(),
                        )
                    } else {
                        Spacer(Modifier.height(12.dp))
                        FieldLabel("域名（多个用逗号分隔）")
                        OutlinedTextField(
                            value = domains,
                            onValueChange = { domains = it },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth(),
                        )
                        Text(
                            "需要 frps 配了 vhostHTTPPort / vhostHTTPSPort，并把域名解析到 frps。",
                            style = MaterialTheme.typography.labelSmall,
                            color = p.faint,
                            modifier = Modifier.padding(top = 6.dp),
                        )
                    }
                }
            }

            // ---- TCP/UDP 的本地 TLS 终结（设计稿 §9 方案 B 的端口型变体）----
            if (isPortType) {
                SectionCard {
                    Column {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Column(Modifier.weight(1f)) {
                                Text(
                                    "本地 TLS 终结（公网变 HTTPS）",
                                    style = MaterialTheme.typography.titleSmall,
                                    color = p.onSurface,
                                )
                                Text(
                                    "本机用你的证书在 127.0.0.1:<内部端口> 提供 HTTPS，" +
                                        "明文只出现在本机回环上；frps 全程看不到明文。",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = p.faint,
                                )
                            }
                            Switch(checked = tlsTerminate, onCheckedChange = { tlsTerminate = it })
                        }
                        if (tlsTerminate) {
                            Spacer(Modifier.height(10.dp))
                            Text(
                                "公网访问：https://<服务器>:${remotePort.ifBlank { "远程端口" }}" +
                                    "　·　本机监听：127.0.0.1:" +
                                    (base.tlsPort?.toString() ?: "保存后自动分配"),
                                style = MaterialTheme.typography.labelSmall
                                    .copy(fontFamily = FontFamily.Monospace),
                                color = p.onSurfaceVar,
                            )
                        }
                    }
                }
            }

            if (needsCert) {
                SectionCard {
                    Column {
                        FieldLabel("使用的证书")
                        if (certs.isEmpty()) {
                            Text(
                                "证书库是空的。去底部「证书」标签页导入一张，" +
                                    "没有证书这条隧道不会生效。",
                                style = MaterialTheme.typography.bodySmall,
                                color = p.warn,
                            )
                        } else {
                            certs.forEach { c ->
                                val selected = c.id == certId
                                Row(
                                    Modifier
                                        .fillMaxWidth()
                                        .clip(RoundedCornerShape(8.dp))
                                        .background(if (selected) p.surfaceVar else p.surface)
                                        .clickable { certId = if (selected) "" else c.id }
                                        .padding(vertical = 10.dp, horizontal = 8.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Text(
                                        if (selected) "●" else "○",
                                        color = if (selected) p.primary else p.faint,
                                        style = MaterialTheme.typography.bodySmall,
                                    )
                                    Spacer(Modifier.height(0.dp))
                                    Column(Modifier.padding(start = 8.dp)) {
                                        Text(
                                            c.name,
                                            style = MaterialTheme.typography.bodySmall,
                                            color = p.onSurface,
                                        )
                                        Text(
                                            c.domains.joinToString(", ").ifBlank { "（无域名）" } +
                                                " · 到 " + CertStore.humanDate(c.notAfter),
                                            style = MaterialTheme.typography.labelSmall,
                                            color = if (c.expired) p.error else p.faint,
                                        )
                                    }
                                }
                            }
                            if (certId.isBlank()) {
                                Spacer(Modifier.height(6.dp))
                                Text(
                                    "还没选证书——选一张，或者先去「证书」页导入。",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = p.warn,
                                )
                            }
                        }

                        if (type == ProxyType.HTTPS) {
                            Spacer(Modifier.height(8.dp))
                            Text(
                                "这条走 frps 的 vhostHTTPSPort + SNI 分流，证书由 frpc 直接交给访客；" +
                                    "需要域名已解析到 frps。",
                                style = MaterialTheme.typography.labelSmall,
                                color = p.faint,
                            )
                        }
                    }
                }
            }

            if (error != null) {
                Text(error!!, color = p.error, style = MaterialTheme.typography.bodySmall)
            }

            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                Button(
                    onClick = {
                        val spec = base.copy(
                            name = name.ifBlank { return@Button },
                            type = type,
                            localIp = localIp.ifBlank { "127.0.0.1" },
                            localPort = localPort.toIntOrNull() ?: 0,
                            remotePort = remotePort.toIntOrNull(),
                            customDomains = domains.split(',', ' ', '\n')
                                .map { it.trim() }.filter { it.isNotEmpty() },
                            certId = certId.ifBlank { null },
                            tlsTerminate = isPortType && tlsTerminate,
                            tlsPort = if (isPortType && tlsTerminate) base.tlsPort else null,
                        )
                        if (spec.localPort <= 0) {
                            error = "本地端口要填一个 1~65535 的数字"
                            return@Button
                        }
                        if (needsCert && spec.certId == null) {
                            error = "这条隧道要用证书，先选一张"
                            return@Button
                        }
                        scope.launch {
                            if (TunnelRepository.upsertTunnel(spec)) {
                                TunnelRepository.reloadRunning()
                                onDone()
                            } else {
                                error = "代理名重复，换一个"
                            }
                        }
                    },
                    modifier = Modifier.weight(1f),
                ) { Text("保存") }

                if (tunnelId != null) {
                    TextButton(
                        onClick = {
                            scope.launch {
                                TunnelRepository.deleteTunnel(tunnelId)
                                TunnelRepository.reloadRunning()
                                onDone()
                            }
                        },
                    ) { Text("删除", color = p.error) }
                }
            }

            Spacer(Modifier.height(32.dp))
        }
    }
}

@Composable
private fun TypeChip(label: String, selected: Boolean, onClick: () -> Unit) {
    val p = LocalPalette.current
    Box(
        Modifier
            .clip(RoundedCornerShape(6.dp))
            .background(if (selected) p.primary else p.surfaceVar)
            .clickable(onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 6.dp),
    ) {
        Text(
            label,
            color = if (selected) p.onPrimary else p.onSurfaceVar,
            style = MaterialTheme.typography.bodySmall,
        )
    }
}