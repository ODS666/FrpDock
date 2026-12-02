package com.frpdock.ui

import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedContentTransitionScope
import androidx.compose.animation.ContentTransform
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Article
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.SwapVert
import androidx.compose.material3.Icon
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import com.frpdock.data.TunnelRepository
import com.frpdock.import.PendingImport
import com.frpdock.ui.screens.CertScreen
import com.frpdock.ui.screens.ImportScreen
import com.frpdock.ui.screens.LogsScreen
import com.frpdock.ui.screens.ServerEditDialog
import com.frpdock.ui.screens.SettingsScreen
import com.frpdock.ui.screens.TunnelEditScreen
import com.frpdock.ui.screens.TunnelsScreen
import com.frpdock.ui.theme.LocalPalette
import kotlinx.coroutines.launch
import com.frpdock.ui.theme.Motion

/** 顶层导航。故意不用 Navigation 库：三个 tab + 一个编辑页，状态机比图依赖便宜得多。 */
private enum class Tab(val label: String, val icon: ImageVector) {
    Tunnels("隧道", Icons.Filled.SwapVert),
    // AutoMirrored：RTL 语言下图标要跟着镜像，否则箭头方向是反的。
    Logs("日志", Icons.AutoMirrored.Filled.Article),
    Certs("证书", Icons.Filled.Lock),
    Settings("设置", Icons.Filled.Settings),
}

@Composable
fun AppRoot() {
    val p = LocalPalette.current
    // rememberSaveable：旋转屏幕、切后台再回来时 tab/编辑页不丢（审计 P2）。
    var tab by rememberSaveable { mutableStateOf(Tab.Tunnels) }
    // null = 不在编辑页；"" = 新建；其余 = 编辑该 id
    var editingId by rememberSaveable { mutableStateOf<String?>(null) }
    val shared by PendingImport.text.collectAsState()
    var importing by rememberSaveable { mutableStateOf(false) }
    var importSeed by rememberSaveable { mutableStateOf("") }
    var notice by rememberSaveable { mutableStateOf<String?>(null) }
    var editingServer by rememberSaveable { mutableStateOf<String?>(null) }
    // 顶部就订阅一份：编辑页要根据 profiles 找目标、删除按钮要看服务器数量。
    // 直接在组合里读 state.value 不会随更新重绘，lint 会报 StateFlowValueCalledInComposition。
    val data by TunnelRepository.state.collectAsState()
    val scope = rememberCoroutineScope()
    LaunchedEffect(shared) {
        val t = shared ?: return@LaunchedEffect
        PendingImport.take()
        importSeed = t
        importing = true
        editingId = null
        editingServer = null
    }

    LaunchedEffect(Unit) { TunnelRepository.refresh() }

    BackHandler(enabled = editingServer != null) { editingServer = null }
    BackHandler(enabled = editingId != null) { editingId = null }
    BackHandler(enabled = importing) { importing = false }

    Box(Modifier.fillMaxSize()) {
        // 编辑页/导入页用淡入淡出过渡：它们是"覆盖"在 tab 之上的页面，
        // 用 250ms 的淡入让用户感觉到"进入了另一个地方"，而不是瞬间替换。
        AnimatedContent(
            targetState = Triple(editingId, importing, tab),
            transitionSpec = {
                fadeIn(Motion.standard()) togetherWith fadeOut(Motion.fast())
            },
            label = "page",
        ) { (editId, isImporting, currentTab) ->
            if (editId != null) {
                TunnelEditScreen(
                    tunnelId = editId.ifEmpty { null },
                    onDone = { editingId = null },
                )
            } else if (isImporting) {
                ImportScreen(
                    onApplied = { summary ->
                        importing = false
                        notice = summary
                        tab = Tab.Tunnels
                    },
                    onBack = { importing = false; importSeed = "" },
                    initialText = importSeed,
                )
            } else {
                Scaffold(
                    containerColor = p.bg,
                    bottomBar = {
                        NavigationBar(containerColor = p.surface) {
                            Tab.entries.forEach { t ->
                                NavigationBarItem(
                                    selected = currentTab == t,
                                    onClick = { tab = t },
                                    icon = { Icon(t.icon, contentDescription = t.label) },
                                    label = { Text(t.label) },
                                )
                            }
                        }
                    },
                ) { inner ->
                    Column(Modifier.fillMaxSize().padding(inner)) {
                        when (currentTab) {
                            Tab.Tunnels -> TunnelsScreen(
                                onEdit = { id -> editingId = id ?: "" },
                                onEditServer = { pid -> editingServer = pid },
                                onImport = { importing = true; importSeed = "" },
                                notice = notice,
                                onDismissNotice = { notice = null },
                                onNotice = { notice = it },
                            )
                            Tab.Logs -> LogsScreen()
                            Tab.Certs -> CertScreen()
                            Tab.Settings -> SettingsScreen()
                        }
                    }
                }
            }
        }
    }
    // 服务器参数编辑：入口只在隧道列表的分组标题上
    val srvId = editingServer
    if (srvId != null) {
        val prof = data.profiles.firstOrNull { it.id == srvId }
        if (prof != null) {
            ServerEditDialog(
                profile = prof,
                canDelete = data.profiles.size > 1,
                onDelete = {
                    scope.launch {
                        TunnelRepository.deleteProfile(prof.id)
                        TunnelRepository.reloadRunning()
                    }
                },
                onDismiss = { editingServer = null },
            )
        }
    }
}
