package com.frpdock.ui.screens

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
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import com.frpdock.BuildConfig
import com.frpdock.core.cert.CertStore
import com.frpdock.core.readAtMost
import com.frpdock.data.AppStore
import com.frpdock.data.Backup
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import com.frpdock.core.AppSettings
import com.frpdock.core.KeepAliveSettings
import com.frpdock.data.TunnelRepository
import com.frpdock.service.TunnelService
import com.frpdock.ui.components.Chip
import com.frpdock.ui.components.SectionCard
import com.frpdock.ui.components.ScreenTitle
import com.frpdock.ui.theme.LocalPalette
import kotlinx.coroutines.launch
import kotlin.math.roundToInt

/**
 * 设置页只放"全局、和某台服务器无关"的东西。
 *
 * 服务器连接参数（地址 / token / TLS / tcpMux）不在这一页：它们在隧道列表的
 * 分组标题上，点铅笔改。这样 App 里就不存在"当前服务器"这个概念，
 * 也就不需要先选一台再干活。
 */
@Composable
fun SettingsScreen() {
    val p = LocalPalette.current
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val cfg: KeepAliveSettings by AppSettings.state.collectAsState()

    // 改完某个旋钮后让正在跑的进程按新参数重启一轮，否则用户改了却看不到任何变化。
    fun applyKeepAlive(block: (KeepAliveSettings) -> KeepAliveSettings) {
        AppSettings.update(block)
        TunnelService.start(ctx, "settings_changed")
    }

    var notice by remember { mutableStateOf<String?>(null) }
    var pendingRestore by remember { mutableStateOf<Backup.Envelope?>(null) }

    // 导出：让用户自己选落地位置（SAF），App 不申请存储权限。
    val exporter = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("application/json"),
    ) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            val data = TunnelRepository.state.value
            val certs = runCatching { CertStore.list().size }.getOrDefault(0)
            val text = Backup.encode(data, BuildConfig.VERSION_NAME, certs, CertStore.nowIso())
            val ok = runCatching {
                ctx.contentResolver.openOutputStream(uri)?.use { it.write(text.toByteArray()) }
                    ?: error("打不开目标文件")
            }.isSuccess
            notice = if (ok) {
                "已导出：${data.profiles.size} 台服务器、${data.tunnels.size} 条隧道、$certs 张证书"
            } else {
                "导出失败：写不进那个位置，换一个目录试试"
            }
        }
    }

    val importer = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument(),
    ) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            val text = runCatching {
                ctx.contentResolver.openInputStream(uri)?.use { it.readAtMost(8 * 1024 * 1024) }
                    ?.toString(Charsets.UTF_8)
            }.getOrNull()
            when (val parsed = Backup.decode(text.orEmpty())) {
                is Backup.Parsed.Ok -> pendingRestore = parsed.envelope
                is Backup.Parsed.Bad -> notice = "${parsed.title}：${parsed.detail}"
            }
        }
    }

    Column(
        Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState()),
    ) {
        ScreenTitle("设置", "保活 · 全局选项")

        Column(
            Modifier.padding(horizontal = 16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {

            // ---------------------------------------------------------- 保活
            SectionCard {
                Column {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text("保活", style = MaterialTheme.typography.titleMedium, color = p.onSurface)
                        Spacer(Modifier.weight(1f))
                        Chip(if (cfg.foregroundService) "常驻中" else "仅前台", p.online)
                    }
                    Spacer(Modifier.height(6.dp))
                    Text(
                        "Android 没有「永久后台」这回事：这里做的是「被系统回收后尽快活过来」，" +
                            "而不是「让它不死」。系统明确 force-stop 之后，任何 App 都拉不起来。",
                        style = MaterialTheme.typography.labelSmall,
                        color = p.faint,
                    )

                    Spacer(Modifier.height(10.dp))
                    SwitchRow(
                        title = "常驻通知（前台服务）",
                        desc = "关掉后系统可随时回收进程，只用于调试。Android 14+ 需要 specialUse 类型，已在清单里申报。",
                        checked = cfg.foregroundService,
                        onChange = { v -> applyKeepAlive { it.copy(foregroundService = v) } },
                    )
                    SwitchRow(
                        title = "意外退出自动重启",
                        desc = "token 错、端口被占这类「起来又挂」的情况会一直重试；关掉就只报错不重试。",
                        checked = cfg.restartOnExit,
                        onChange = { v -> applyKeepAlive { it.copy(restartOnExit = v) } },
                    )
                    SwitchRow(
                        title = "划掉最近任务后自检",
                        desc = "部分 ROM 划掉任务会连带杀进程；开启后 2 秒内自检并尝试复活。",
                        checked = cfg.reviveAfterTaskRemoved,
                        onChange = { v -> applyKeepAlive { it.copy(reviveAfterTaskRemoved = v) } },
                    )
                    SwitchRow(
                        title = "锁屏时持有唤醒锁",
                        desc = "锁屏后 CPU 不休眠，隧道更稳，但耗电明显上升。多数情况不需要开。",
                        checked = cfg.holdWakeLock,
                        onChange = { v -> applyKeepAlive { it.copy(holdWakeLock = v) } },
                    )

                    Spacer(Modifier.height(14.dp))
                    Stepper(
                        title = "连续失败重试次数",
                        value = "${cfg.maxRestarts} 次",
                        desc = "用完就转「失败」状态并在卡片上显示原因，不再无脑重试。",
                        onMinus = { applyKeepAlive { it.copy(maxRestarts = (it.maxRestarts - 1).coerceAtLeast(0)) } },
                        onPlus = { applyKeepAlive { it.copy(maxRestarts = (it.maxRestarts + 1).coerceAtMost(30)) } },
                    )

                    Spacer(Modifier.height(14.dp))
                    Text(
                        "退避上限：${cfg.backoffCapSeconds} 秒",
                        style = MaterialTheme.typography.bodyMedium,
                        color = p.onSurface,
                    )
                    Slider(
                        value = cfg.backoffCapSeconds.toFloat(),
                        onValueChange = { v ->
                            AppSettings.update { it.copy(backoffCapSeconds = v.roundToInt()) }
                        },
                        onValueChangeFinished = { TunnelService.start(ctx, "settings_changed") },
                        valueRange = 5f..120f,
                        steps = 22,
                    )
                    Text(
                        "重启间隔按 1、2、4、8… 递增，到这里封顶。太小会打爆 frps，太大会让恢复变慢。",
                        style = MaterialTheme.typography.labelSmall,
                        color = p.faint,
                    )

                    Spacer(Modifier.height(14.dp))
                    Text(
                        "状态刷新间隔：${cfg.pollIntervalMs} ms",
                        style = MaterialTheme.typography.bodyMedium,
                        color = p.onSurface,
                    )
                    Slider(
                        value = cfg.pollIntervalMs.toFloat(),
                        onValueChange = { v ->
                            AppSettings.update { it.copy(pollIntervalMs = v.roundToInt()) }
                        },
                        onValueChangeFinished = { TunnelService.start(ctx, "settings_changed") },
                        valueRange = 500f..10000f,
                        steps = 18,
                    )
                    Text(
                        "每隔这么久读一次 frpc 的状态接口（只连本机回环，不走网络）。1000~2000 ms 比较跟手。",
                        style = MaterialTheme.typography.labelSmall,
                        color = p.faint,
                    )

                    Spacer(Modifier.height(10.dp))
                    Row {
                        TextButton(onClick = {
                            AppSettings.resetDefaults()
                            TunnelService.start(ctx, "settings_reset")
                        }) { Text("恢复默认", color = p.primary) }
                    }
                }
            }

            // --------------------------------------------------- 被系统杀掉之后
            SectionCard {
                Column {
                    Text("厂商省电策略", style = MaterialTheme.typography.titleMedium, color = p.onSurface)
                    Spacer(Modifier.height(6.dp))
                    Text(
                        "上面这些只管「我们自己」的重启策略。国产 ROM 还会在系统层面冻结后台，" +
                            "需要在系统设置里给本应用单独放行，否则 App 做得再好也会被杀：",
                        style = MaterialTheme.typography.labelSmall,
                        color = p.faint,
                    )
                    Spacer(Modifier.height(8.dp))
                    listOf(
                        "电池 → 应用耗电管理 → 允许后台活动（并关掉「智能省电」）",
                        "应用管理 → 本应用 → 自启动 / 关联启动（小米、OPPO、vivo 都有）",
                        "最近任务里长按卡片 → 加锁（避免一键清理杀掉）",
                    ).forEach {
                        Text("· $it", style = MaterialTheme.typography.bodySmall, color = p.onSurfaceVar)
                    }
                    Spacer(Modifier.height(8.dp))
                    TextButton(onClick = {
                        // 直接跳到本应用的电池优化页；部分 ROM 没有这个 Activity，失败就忽略。
                        runCatching {
                            val i = android.content.Intent(
                                android.provider.Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS,
                            )
                            i.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
                            ctx.startActivity(i)
                        }
                    }) { Text("打开电池优化设置", color = p.primary) }
                }
            }

            // ---------------------------------------------------------- 存储
            SectionCard {
                Column {
                    Text("工作目录", style = MaterialTheme.typography.titleMedium, color = p.onSurface)
                    Spacer(Modifier.height(6.dp))
                    Text(
                        TunnelRepository.workDir().absolutePath,
                        style = MaterialTheme.typography.bodySmall,
                        fontFamily = FontFamily.Monospace,
                        color = p.onSurfaceVar,
                    )
                    Spacer(Modifier.height(6.dp))
                    Text(
                        "每台服务器一个子目录：<id>/frpc.toml + <id>/proxies.d/*.toml，由 App 生成，手改会在下次启动被覆盖。",
                        style = MaterialTheme.typography.labelSmall,
                        color = p.faint,
                    )
                }
            }

            SectionCard {
                Column {
                    Text("配置", style = MaterialTheme.typography.titleMedium, color = p.onSurface)
                    Spacer(Modifier.height(6.dp))
                    Text(
                        "tunnels.json 每次保存前会留两份备份（.bak / .bak.2），撤销可以连退两步。",
                        style = MaterialTheme.typography.labelSmall,
                        color = p.faint,
                    )
                    Row {
                        TextButton(onClick = { scope.launch { TunnelRepository.undo() } }) {
                            Text("撤销上次保存", color = p.primary)
                        }
                    }
                }
            }

            // ------------------------------------------------ 备份 / 恢复
            SectionCard {
                Column {
                    Text("备份与恢复", style = MaterialTheme.typography.titleMedium, color = p.onSurface)
                    Spacer(Modifier.height(6.dp))
                    Text(
                        "导出一份 JSON：服务器、隧道、证书的公开信息。可以在换手机或改坏配置后整份装回来。",
                        style = MaterialTheme.typography.labelSmall,
                        color = p.faint,
                    )
                    Spacer(Modifier.height(6.dp))
                    Text(
                        "注意：备份里有 frps 的 token（明文），等同于服务器凭据，别随手发出去。",
                        style = MaterialTheme.typography.labelSmall,
                        color = p.warn,
                    )
                    Spacer(Modifier.height(6.dp))
                    Text(
                        "证书私钥**不在**备份里——它被硬件密钥加密、搬不走。恢复后需要重新导入证书。",
                        style = MaterialTheme.typography.labelSmall,
                        color = p.faint,
                    )
                    Spacer(Modifier.height(10.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        TextButton(onClick = { exporter.launch("frpdock-backup.json") }) {
                            Text("导出备份", color = p.primary)
                        }
                        TextButton(onClick = { importer.launch(arrayOf("application/json", "text/plain", "*/*")) }) {
                            Text("从备份恢复", color = p.primary)
                        }
                    }
                    notice?.let {
                        Spacer(Modifier.height(8.dp))
                        Text(it, style = MaterialTheme.typography.labelSmall, color = p.onSurfaceVar)
                    }
                }
            }

            Text(
                "安装包：${ctx.packageName}",
                style = MaterialTheme.typography.labelSmall,
                color = p.faint,
                modifier = Modifier.padding(bottom = 24.dp),
            )
        }
    }

    val settingsData by TunnelRepository.state.collectAsStateWithLifecycle()
    val profileCount = settingsData.profiles.size
    val tunnelCount = settingsData.tunnels.size
    val restore = pendingRestore
    if (restore != null) {
        androidx.compose.material3.AlertDialog(
            onDismissRequest = { pendingRestore = null },
            title = { Text("用这份备份替换当前配置？") },
            text = {
                Column {
                    Text(
                        Backup.describe(restore),
                        style = MaterialTheme.typography.bodySmall,
                        color = p.onSurfaceVar,
                    )
                    Spacer(Modifier.height(8.dp))
                    Text(
                        "当前的 $profileCount 台服务器、$tunnelCount 条隧道会被覆盖。" +
                            "被覆盖的配置仍可用「撤销上次保存」找回一步。",
                        style = MaterialTheme.typography.bodySmall,
                        color = p.warn,
                    )
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    pendingRestore = null
                    scope.launch {
                        val ok = TunnelRepository.restoreBackup(restore.data)
                        notice = if (ok) {
                            "已恢复 ${restore.profiles} 台服务器、${restore.tunnels} 条隧道"
                        } else {
                            "恢复失败：这份配置的版本比本机 App 新"
                        }
                        if (ok) TunnelService.start(ctx, "restore_backup")
                    }
                }) { Text("覆盖", color = p.error) }
            },
            dismissButton = { TextButton(onClick = { pendingRestore = null }) { Text("取消") } },
        )
    }
}

@Composable
private fun SwitchRow(
    title: String,
    desc: String,
    checked: Boolean,
    onChange: (Boolean) -> Unit,
) {
    val p = LocalPalette.current
    Row(
        Modifier.fillMaxWidth().padding(vertical = 6.dp),
        verticalAlignment = Alignment.Top,
    ) {
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.bodyMedium, color = p.onSurface)
            Text(
                desc,
                style = MaterialTheme.typography.labelSmall,
                color = p.faint,
                modifier = Modifier.padding(top = 2.dp),
            )
        }
        Switch(checked = checked, onCheckedChange = onChange)
    }
}

@Composable
private fun Stepper(
    title: String,
    value: String,
    desc: String,
    onMinus: () -> Unit,
    onPlus: () -> Unit,
) {
    val p = LocalPalette.current
    Column {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(title, style = MaterialTheme.typography.bodyMedium, color = p.onSurface, modifier = Modifier.weight(1f))
            TextButton(onClick = onMinus) { Text("−", color = p.primary) }
            Text(value, style = MaterialTheme.typography.bodyMedium, fontFamily = FontFamily.Monospace, color = p.onSurface)
            TextButton(onClick = onPlus) { Text("+", color = p.primary) }
        }
        Text(desc, style = MaterialTheme.typography.labelSmall, color = p.faint)
    }
}
