package com.frpdock

import android.app.Application
import com.frpdock.core.AppSettings
import com.frpdock.core.cert.CertStore
import com.frpdock.data.TunnelRepository
import com.frpdock.service.TunnelService

class FrpDockApp : Application() {
    override fun onCreate() {
        super.onCreate()
        // 仓库依赖 filesDir，必须在任何页面/服务访问它之前初始化。
        TunnelRepository.init(this)
        // 证书库要先把目录和索引读起来；它不碰网络，不做 IO 也很便宜。
        CertStore.init(this)
        // 保活参数（重启次数/退避上限/轮询间隔）也在同一个 Application 里先读起来，
        // 服务被系统直接拉起时不必等到 UI 打开才有值。
        AppSettings.init(this)
        // 打开 App 就等于"我要隧道跑起来"：这里补一次启动，幂等（已在跑就只做自检）。
        // 用户常见路径是「装完就点图标」，而不是「等开机广播」。
        runCatching { TunnelService.start(this, "app_launch") }
            .onFailure { android.util.Log.w("FrpDock/app", "服务启动失败: ${it.message}") }
    }
}