package com.frpdock.ui.screens

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import com.frpdock.core.readAtMost
import com.frpdock.core.cert.CertChecks
import com.frpdock.data.TunnelRepository
import com.frpdock.core.cert.CertImporter
import com.frpdock.core.cert.CertMaterial
import com.frpdock.core.cert.CertParseException as ParseError
import com.frpdock.core.cert.CheckResult
import com.frpdock.core.cert.SourceKind
import com.frpdock.core.cert.CertStore
import com.frpdock.core.cert.Level
import com.frpdock.core.model.Phase
import com.frpdock.ui.components.Chip
import com.frpdock.ui.components.FieldLabel
import com.frpdock.ui.components.ScreenTitle
import com.frpdock.ui.components.SectionCard
import com.frpdock.ui.theme.LocalPalette
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 证书库（设计稿 05 册第 4 屏）。
 *
 * 落盘契约与加密细节在 core/cert/CertStore.kt；这里只负责挑选文件、
 * 收口令、把五项校验的结果如实摆出来、以及删除。
 */
@Composable
fun CertScreen() {
    val p = LocalPalette.current
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()

    var certs by remember { mutableStateOf(CertStore.list()) }
    var pending by remember { mutableStateOf<PendingFile?>(null) }
    var askPassword by remember { mutableStateOf(false) }
    var password by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var problem by remember { mutableStateOf<Pair<String, String>?>(null) }
    var report by remember { mutableStateOf<List<CheckResult>?>(null) }
    var confirmDelete by remember { mutableStateOf<CertStore.CertEntry?>(null) }
    // SAN 校验的期望域名：必须由用户给，不能拿证书自己的 SAN 反查自己（那样检查恒真）
    var expectDomain by remember { mutableStateOf("") }

    fun refresh() { certs = CertStore.list() }

    fun finishParse(bytes: ByteArray, fileName: String, pwd: CharArray?) {
        scope.launch {
            busy = true
            problem = null
            val result = withContext(Dispatchers.IO) {
                runCatching { CertImporter.parse(bytes, fileName, pwd) }
            }
            busy = false
            result.onSuccess { material ->
                val expected = expectDomain.trim().takeIf { it.isNotEmpty() }
                val domain = expected ?: CertChecks.dnsNames(material.leaf).firstOrNull()
                val checks = CertChecks.validate(material, expected)
                if (CertChecks.hasReject(checks)) {
                    report = checks
                    return@onSuccess
                }
                val entry = withContext(Dispatchers.IO) {
                    CertStore.import(material, domain, fileName)
                }
                refresh()
                report = checks
                RuntimeStateLog("证书「${entry.name}」已入库（${entry.id}）")
            }.onFailure { e ->
                if (e is ParseError && e.code == "NEED_PASSWORD") {
                    pending = PendingFile(bytes, fileName)
                    askPassword = true
                } else if (e is ParseError) {
                    problem = e.title to e.detail
                } else {
                    problem = ("导入失败" to (e.message ?: e.javaClass.simpleName))
                }
            }
        }
    }

    // 多选：.crt 和 .key 是两个文件，必须能一次选中，否则用户得记住"先选哪个"
    // 再把另一个文件的内容手工拼进去——那不是人干的事。
    val picker = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenMultipleDocuments(),
    ) { uris ->
        if (uris.isEmpty()) return@rememberLauncherForActivityResult
        scope.launch {
            val picked = withContext(Dispatchers.IO) { readAll(ctx, uris) }
            if (picked.isEmpty()) {
                problem = "读不到文件" to "系统没给出文件内容（或文件超过 2 MiB），换一个文件管理器再选试试。"
                return@launch
            }
            val merged = com.frpdock.core.cert.CertMerge.merge(picked)
            if (merged == null) {
                problem = "选的文件对不上" to
                    "一次选中的是多个二进制证书（.pfx/.p12），没法合并。请只选一个 p12，或者选 .crt + .key。"
                return@launch
            }
            pending = PendingFile(merged.second, merged.first)
            finishParse(merged.second, merged.first, null)
        }
    }

    Column(Modifier.fillMaxSize()) {
        ScreenTitle(
            title = "证书",
            subtitle = "私钥加密存在 App 私有目录，只在这一台手机上",
            trailing = { TextButton(onClick = { picker.launch(arrayOf("*/*")) }) { Text("导入") } },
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
                    FieldLabel("这张证书要服务的域名（用于校验 SAN）")
                    OutlinedTextField(
                        value = expectDomain,
                        onValueChange = { expectDomain = it.trim() },
                        singleLine = true,
                        placeholder = { Text("比如 frp.example.com") },
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Spacer(Modifier.height(6.dp))
                    Text(
                        "留空则只检查证书自身是否有效，不校验域名是否匹配。",
                        style = MaterialTheme.typography.bodySmall,
                        color = p.faint,
                    )
                }
            }

            if (certs.isEmpty()) {
                SectionCard {
                    Column {
                        Text("还没有证书", style = MaterialTheme.typography.titleSmall, color = p.onSurface)
                        Spacer(Modifier.height(6.dp))
                        Text(
                            "点右上角「导入」，一次可以多选：" +
                                "把 .crt 和 .key 一起勾上就行（也可以选单个 .pem 合并文件或 .pfx/.p12）。" +
                                "HTTPS 隧道和「本地 TLS 终结」都要从这里取证书。",
                            style = MaterialTheme.typography.bodySmall,
                            color = p.onSurfaceVar,
                        )
                    }
                }
            }

            certs.forEach { entry ->
                SectionCard {
                    Column {
                        Row(verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
                            Text(
                                entry.name,
                                style = MaterialTheme.typography.titleSmall,
                                color = p.onSurface,
                                modifier = Modifier.weight(1f),
                            )
                            val lv = com.frpdock.core.cert.CertExpiry.level(entry.notAfter)
                            when (lv) {
                                com.frpdock.core.cert.CertExpiry.Level.EXPIRED ->
                                    Chip("已过期", p.error)
                                com.frpdock.core.cert.CertExpiry.Level.SOON ->
                                    Chip(
                                        com.frpdock.core.cert.CertExpiry.describe(entry.notAfter),
                                        p.warn,
                                    )
                                com.frpdock.core.cert.CertExpiry.Level.OK ->
                                    Chip("可用", p.online)
                            }
                        }
                        Spacer(Modifier.height(6.dp))
                        Text(
                            entry.domains.joinToString(", ").ifBlank { "（证书里没有域名）" },
                            style = MaterialTheme.typography.bodySmall,
                            color = p.onSurfaceVar,
                        )
                        Spacer(Modifier.height(4.dp))
                        Text(
                            "${CertStore.humanDate(entry.notBefore)} → ${CertStore.humanDate(entry.notAfter)}",
                            style = MaterialTheme.typography.labelSmall.copy(fontFamily = FontFamily.Monospace),
                            color = p.faint,
                        )
                        val users = remember(entry.id, certs) {
                            TunnelRepository.tunnelsUsingCert(entry.id)
                        }
                        if (users.isNotEmpty()) {
                            Spacer(Modifier.height(4.dp))
                            Text(
                                "被 ${users.size} 条隧道使用：" +
                                    users.joinToString("、") { it.name },
                                style = MaterialTheme.typography.labelSmall,
                                color = p.onSurfaceVar,
                            )
                        }
                        Spacer(Modifier.height(4.dp))
                        Text(
                            "${entry.keyAlg} · ${entry.sigAlg} · 链 ${entry.chainCount} 张" +
                                (if (entry.selfSigned) " · 自签" else ""),
                            style = MaterialTheme.typography.labelSmall,
                            color = p.faint,
                        )
                        if (entry.chainCount == 1 && !entry.selfSigned) {
                            Spacer(Modifier.height(4.dp))
                            Text(
                                "链里只有一张证书，缺中间证书时部分客户端会报错。",
                                style = MaterialTheme.typography.labelSmall,
                                color = p.warn,
                            )
                        }
                        Spacer(Modifier.height(8.dp))
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            TextButton(onClick = { confirmDelete = entry }) {
                                Text("删除", color = p.error)
                            }
                            TextButton(onClick = {
                                scope.launch {
                                    val checks = withContext(Dispatchers.IO) {
                                        CertStore.load(entry.id)?.let { m ->
                                            CertChecks.validate(
                                                CertMaterial(m.chain, m.key, SourceKind.PEM),
                                                entry.domains.firstOrNull(),
                                            )
                                        }
                                    }
                                    report = checks ?: emptyList()
                                }
                            }) { Text("重新校验") }
                        }
                    }
                }
            }

            Spacer(Modifier.height(32.dp))
        }
    }

    // ---- 口令对话框 ----
    if (askPassword) {
        AlertDialog(
            onDismissRequest = { askPassword = false; password = "" },
            title = { Text("这个文件有口令") },
            text = {
                Column {
                    Text(
                        ".pfx/.p12 或者加密私钥需要口令。留空再试一次也可以（有些导出是空口令）。",
                        style = MaterialTheme.typography.bodySmall,
                    )
                    Spacer(Modifier.height(10.dp))
                    FieldLabel("口令")
                    OutlinedTextField(
                        value = password,
                        onValueChange = { password = it },
                        singleLine = true,
                        visualTransformation = PasswordVisualTransformation(),
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    val pf = pending ?: return@TextButton
                    askPassword = false
                    finishParse(pf.bytes, pf.name, password.toCharArray())
                    password = ""
                }) { Text("试试") }
            },
            dismissButton = {
                TextButton(onClick = {
                    val pf = pending ?: return@TextButton
                    askPassword = false
                    // 用空口令再试一次：很多 .p12 是空口令导出的
                    finishParse(pf.bytes, pf.name, CharArray(0))
                    password = ""
                }) { Text("没有口令") }
            },
        )
    }

    // ---- 校验报告 ----
    val r = report
    if (r != null) {
        AlertDialog(
            onDismissRequest = { report = null },
            title = { Text("校验结果") },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    if (r.isEmpty()) Text("没有可报告的项目。", style = MaterialTheme.typography.bodySmall)
                    r.forEach { c ->
                        val color = when (c.level) {
                            Level.PASS -> p.online
                            Level.WARN -> p.warn
                            Level.REJECT -> p.error
                        }
                        Row {
                            Text(
                                when (c.level) {
                                    Level.PASS -> "✓ "
                                    Level.WARN -> "! "
                                    Level.REJECT -> "✕ "
                                },
                                color = color,
                                style = MaterialTheme.typography.bodySmall,
                            )
                            Column {
                                Text(c.title, style = MaterialTheme.typography.bodySmall, color = p.onSurface)
                                if (c.detail.isNotBlank()) {
                                    Text(c.detail, style = MaterialTheme.typography.labelSmall, color = p.faint)
                                }
                            }
                        }
                        Spacer(Modifier.height(8.dp))
                    }
                }
            },
            confirmButton = { TextButton(onClick = { report = null }) { Text("知道了") } },
        )
    }

    // ---- 解析失败 ----
    val pb = problem
    if (pb != null) {
        AlertDialog(
            onDismissRequest = { problem = null },
            title = { Text(pb.first) },
            text = {
                Text(
                    pb.second,
                    style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                )
            },
            confirmButton = { TextButton(onClick = { problem = null }) { Text("知道了") } },
        )
    }

    // ---- 删除确认 ----
    val del = confirmDelete
    if (del != null) {
        val users = remember(del.id) { TunnelRepository.tunnelsUsingCert(del.id) }
        AlertDialog(
            onDismissRequest = { confirmDelete = null },
            title = { Text("删除证书？") },
            text = {
                Column {
                    Text(
                        "「${del.name}」的私钥会被销毁，这一步无法撤销。",
                        style = MaterialTheme.typography.bodySmall,
                    )
                    if (users.isNotEmpty()) {
                        Spacer(Modifier.height(8.dp))
                        Text(
                            "下面 ${users.size} 条隧道正在用它，删掉后它们会停在「起不来」：" +
                                users.joinToString("、") { it.name },
                            style = MaterialTheme.typography.bodySmall,
                            color = p.error,
                        )
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    CertStore.delete(del.id, TunnelRepository.certRunDir())
                    confirmDelete = null
                    refresh()
                }) { Text("删除", color = p.error) }
            },
            dismissButton = { TextButton(onClick = { confirmDelete = null }) { Text("取消") } },
        )
    }
}

private data class PendingFile(val bytes: ByteArray, val name: String)

/** 证书页也需要写日志，但 RuntimeState 属于运行时层；这里轻量转发一下。 */
private fun RuntimeStateLog(msg: String) {
    com.frpdock.core.RuntimeState.log(msg)
}

/** 单文件上限，和 CertImporter 内部的限制保持一致。 */
private const val MAX_CERT_BYTES = 2 * 1024 * 1024

/** 读一批选中的 uri：跳过读不到或超限的，不要让一个坏文件毁掉整次导入。 */
private fun readAll(
    ctx: android.content.Context,
    uris: List<android.net.Uri>,
): List<Pair<String, ByteArray>> {
    return uris.mapNotNull { u ->
        val bytes = runCatching {
            ctx.contentResolver.openInputStream(u)?.use { it.readAtMost(MAX_CERT_BYTES) }
        }.getOrNull()
        if (bytes == null || bytes.isEmpty() || bytes.size > MAX_CERT_BYTES) return@mapNotNull null
        val name = u.lastPathSegment?.substringAfterLast('/')?.ifBlank { null } ?: "cert.pem"
        name to bytes
    }
}
