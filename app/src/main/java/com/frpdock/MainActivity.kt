package com.frpdock

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import com.frpdock.import.PendingImport
import com.frpdock.ui.AppRoot
import com.frpdock.ui.theme.FrpDockTheme

private const val MAX_SHARED_CHARS = 1 shl 20

class MainActivity : ComponentActivity() {

    private val notificationPermission =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { /* 拒绝也能跑，只是没有常驻通知 */ }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        // Android 13+ 前台服务通知需要运行时权限；没有它服务照样能起，
        // 但用户看不到「正在运行」，也不好判断是否真的活者。
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val granted = ContextCompat.checkSelfPermission(
                this, Manifest.permission.POST_NOTIFICATIONS,
            ) == PackageManager.PERMISSION_GRANTED
            if (!granted) notificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
        }

        captureSharedConfig(intent)

        // FLAG_SECURE 不能在这里全局加：整个 App 都会变成截屏全黑，
        // 连用户想截图反馈问题都做不到（实测 screencap 拿到全黑图）。
        // 只在真正会明文显示 token 的导入页局部开启，见 ImportScreen 的 DisposableEffect。

        setContent {
            FrpDockTheme {
                AppRoot()
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        captureSharedConfig(intent)
    }

    /**
     * 从「分享」进来的一段文本（聊天窗口里的 frpc 配置最常见）直接送进导入页。
     * 只认 text/plain：其它类型落进来也没有意义，静默忽略即可。
     */
    private fun captureSharedConfig(intent: Intent?) {
        if (intent?.action != Intent.ACTION_SEND) return
        if (intent.type?.startsWith("text/") != true) return
        val text = intent.getStringExtra(Intent.EXTRA_TEXT) ?: return
        if (text.isBlank()) return
        // 任意 App 都能用 ACTION_SEND 塞一段文本进来（包括伪造的 serverAddr + token），
        // 所以这里只做"暂存 + 限长"，导入页仍会走完整预览让用户逐条确认，不会自动落库。
        if (text.length > MAX_SHARED_CHARS) {
            PendingImport.take()
            return
        }
        PendingImport.offer(text)
    }
}
