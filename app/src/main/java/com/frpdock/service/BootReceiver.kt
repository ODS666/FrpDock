package com.frpdock.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log

/**
 * 开机 / 应用更新后重启隧道服务（保活 L3）。
 *
 * 注意：
 * - **不处理 LOCKED_BOOT_COMPLETED**。那是 Direct Boot 阶段，CE 存储（tunnels.json、
 *   证书、token）还没法读，frpc 就算起来也连不上服务器，只会让通知栏显示一个假状态。
 *   等 BOOT_COMPLETED（用户解锁后）再启动才是真的能干活。
 * - 若用户 force-stop 过应用，系统不会投递这些广播，这是 Android 的明确语义，
 *   不做任何对抗（见 docs/design/03-keepalive-platform.md §7）。
 */
class BootReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        val action = intent.action ?: return
        Log.i(TAG, "boot event: $action")
        TunnelService.start(context, reason = action)
    }

    private companion object {
        const val TAG = "FrpDock/Boot"
    }
}
