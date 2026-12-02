package com.frpdock.ui.screens

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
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
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import com.frpdock.core.model.ServerProfile
import com.frpdock.data.TunnelRepository
import com.frpdock.ui.theme.LocalPalette
import kotlinx.coroutines.launch

/**
 * 一台服务器的全部连接参数：名称 / 地址 / 端口 / token / TLS / tcpMux。
 *
 * 入口只有一个——隧道列表里那行分组标题的铅笔。App 里没有"服务器管理页"，
 * 也不存在"先选一台服务器再建隧道"这种前置动作：隧道的归属由导入或新建时决定。
 */
@Composable
fun ServerEditDialog(
    profile: ServerProfile,
    canDelete: Boolean,
    onDelete: () -> Unit,
    onDismiss: () -> Unit,
) {
    val p = LocalPalette.current
    val scope = rememberCoroutineScope()

    var name by remember { mutableStateOf(profile.name) }
    var addr by remember { mutableStateOf(profile.addr) }
    var port by remember { mutableStateOf(profile.port.toString()) }
    var user by remember { mutableStateOf(profile.user) }
    var dns by remember { mutableStateOf(profile.dnsServer) }
    var token by remember { mutableStateOf(profile.token) }
    var tls by remember { mutableStateOf(profile.useTls) }
    var mux by remember { mutableStateOf(profile.tcpMux) }
    var confirmDelete by remember { mutableStateOf(false) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("服务器参数") },
        text = {
            Column(
                Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState())
            ) {
                Text(
                    "改地址或 token 会重启这一台的 frpc（frp 不支持热改公共参数）。",
                    style = MaterialTheme.typography.bodySmall,
                    color = p.onSurfaceVar,
                )
                Spacer(Modifier.height(12.dp))
                OutlinedTextField(
                    value = name,
                    onValueChange = { name = it },
                    label = { Text("备注名") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                Spacer(Modifier.height(8.dp))
                OutlinedTextField(
                    value = addr,
                    onValueChange = { addr = it.trim() },
                    label = { Text("地址") },
                    singleLine = true,
                    placeholder = { Text("1.2.3.4 或 frp.example.com") },
                    modifier = Modifier.fillMaxWidth(),
                )
                Spacer(Modifier.height(8.dp))
                OutlinedTextField(
                    value = port,
                    onValueChange = { v -> port = v.filter { it.isDigit() }.take(5) },
                    label = { Text("端口") },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    modifier = Modifier.fillMaxWidth(),
                )
                Spacer(Modifier.height(8.dp))
                OutlinedTextField(
                    value = user,
                    onValueChange = { user = it.trim() },
                    label = { Text("user（第三方面板的账号标识）") },
                    singleLine = true,
                    placeholder = { Text("留空表示服务器不需要") },
                    supportingText = {
                        Text(
                            "ChmlFrp / frp-box 这类面板必须填：不填会被判成未授权客户端。",
                            style = MaterialTheme.typography.bodySmall,
                            color = p.faint,
                        )
                    },
                    modifier = Modifier.fillMaxWidth(),
                )
                Spacer(Modifier.height(8.dp))
                OutlinedTextField(
                    value = dns,
                    onValueChange = { dns = it.trim() },
                    label = { Text("dnsServer（可选）") },
                    singleLine = true,
                    placeholder = { Text("例如 223.6.6.6") },
                    modifier = Modifier.fillMaxWidth(),
                )
                Spacer(Modifier.height(8.dp))
                OutlinedTextField(
                    value = token,
                    onValueChange = { token = it },
                    label = { Text("token") },
                    singleLine = true,
                    visualTransformation = PasswordVisualTransformation(),
                    modifier = Modifier.fillMaxWidth(),
                )
                Spacer(Modifier.height(4.dp))
                SwitchLine(
                    title = "传输层 TLS",
                    hint = "frp 自身连接的加密，和隧道里的 HTTPS 证书无关",
                    checked = tls,
                    onChange = { tls = it },
                )
                SwitchLine(
                    title = "tcpMux 多路复用",
                    hint = "一条连接跑多条隧道，通常开着更好",
                    checked = mux,
                    onChange = { mux = it },
                )
            }
        },
        confirmButton = {
            TextButton(onClick = {
                scope.launch {
                    TunnelRepository.upsertProfile(
                        profile.copy(
                            name = name.ifBlank { "frps" },
                            addr = addr,
                            port = port.toIntOrNull() ?: 7000,
                            token = token,
                            useTls = tls,
                            tcpMux = mux,
                        )
                    )
                }
                onDismiss()
            }) { Text("保存") }
        },
        dismissButton = {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                // 删除入口必须在这里：空服务器的唯一出路。
                // 没有它，删掉某台服务器最后一条隧道之后，这台服务器就再也删不掉了。
                if (canDelete) {
                    TextButton(onClick = { confirmDelete = true }) {
                        Text("删除服务器", color = p.error)
                    }
                }
                Spacer(Modifier.weight(1f))
                TextButton(onClick = onDismiss) { Text("取消") }
            }
        },
    )

    // 二次确认：删服务器会连带删掉它下面所有隧道，不能一步到位。
    if (confirmDelete) {
        AlertDialog(
            onDismissRequest = { confirmDelete = false },
            title = { Text("删除这台服务器？") },
            text = {
                Text(
                    "它下面的隧道会一起删掉，磁盘上的 frpc 配置也会清空。这个操作不能撤销。",
                    style = MaterialTheme.typography.bodySmall,
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    confirmDelete = false
                    onDelete()
                    onDismiss()
                }) { Text("删除", color = p.error) }
            },
            dismissButton = {
                TextButton(onClick = { confirmDelete = false }) { Text("取消") }
            },
        )
    }
}

@Composable
private fun SwitchLine(
    title: String,
    hint: String,
    checked: Boolean,
    onChange: (Boolean) -> Unit,
) {
    val p = LocalPalette.current
    Row(
        Modifier.fillMaxWidth().padding(top = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.bodyMedium, color = p.onSurface)
            Text(hint, style = MaterialTheme.typography.labelSmall, color = p.faint)
        }
        Switch(checked = checked, onCheckedChange = onChange)
    }
}