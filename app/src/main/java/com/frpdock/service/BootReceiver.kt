package com.frpdock.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log

/**
 * 开机 / 应用更新后重启隧道服务（保活 L3）。
 *
 * 注意：
 * - `LOCKED_BOOT_COMPLETED` 在 Direct Boot 阶段触发，此时 CE 存储不可用，
 *   所以这里只做「尽量拉起」，具体配置读取由 Service 内部按存储是否解锁决定。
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
