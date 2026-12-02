package com.frpdock.core

import com.frpdock.core.model.Phase
import com.frpdock.core.model.ServerProfile
import com.frpdock.core.model.TunnelSpec

/**
 * 常驻通知的一句话摘要。
 *
 * 为什么值得单独做（而不是在服务里拼字符串）：通知是**唯一**在 App 被切到后台后
 * 还能看见的东西。以前它永远写「隧道运行中」——一条隧道都没起来时也这么写，
 * 用户就被一句正确但无用的话安抚住了。这里改成如实报数：
 * 几台服务器、几条隧道在线、几条有问题。
 *
 * 纯函数 + 单测：这些数字要在"没登录""一条都没启用""全挂了"这些边界上都说对。
 */
object NotifSummary {

    data class Counts(
        val servers: Int = 0,
        /** phase == ONLINE 的服务器数。 */
        val serversOnline: Int = 0,
        /** App 侧 enabled = true 的隧道数（用户以为"应该在跑"的数量）。 */
        val tunnelsEnabled: Int = 0,
        /** frpc 报 running 的代理数。 */
        val tunnelsOnline: Int = 0,
        /** 有 err 的代理数 + 处于 FAILED 的服务器数里的隧道的近似，见 [line] 的说明。 */
        val tunnelsFailing: Int = 0,
    )

    fun counts(
        profiles: List<ServerProfile>,
        tunnels: List<TunnelSpec>,
        phaseOf: (String) -> Phase,
        proxiesOf: (String) -> List<com.frpdock.core.model.ProxyStatus>,
    ): Counts {
        var serversOnline = 0
        var enabled = 0
        var online = 0
        var failing = 0
        for (p in profiles) {
            if (phaseOf(p.id) == Phase.ONLINE) serversOnline++
            val mine = tunnels.filter { it.profileId == p.id }
            enabled += mine.count { it.enabled }
            val proxies = proxiesOf(p.id)
            online += proxies.count { it.ok }
            // 「有问题」按代理名对齐到启用中的隧道，避免把已停用隧道的残留行算进来。
            val enabledNames = mine.filter { it.enabled }.map { it.name }.toSet()
            failing += proxies.count { !it.ok && it.name in enabledNames }
        }
        return Counts(
            servers = profiles.size,
            serversOnline = serversOnline,
            tunnelsEnabled = enabled,
            tunnelsOnline = online,
            tunnelsFailing = failing,
        )
    }

    /** 通知正文。没启用的隧道不参与措辞：它们本来就不该在跑。 */
    fun line(c: Counts): String {
        if (c.servers == 0) return "还没有配置服务器"
        if (c.tunnelsEnabled == 0) {
            return "${c.servers} 台服务器 · 0 条隧道启用"
        }
        val serverPart = if (c.serversOnline == c.servers) {
            "${c.servers} 台服务器"
        } else {
            "${c.serversOnline}/${c.servers} 台服务器已连接"
        }
        val tunnelPart = when {
            c.tunnelsOnline >= c.tunnelsEnabled -> "${c.tunnelsEnabled} 条隧道在线"
            c.tunnelsFailing > 0 -> "${c.tunnelsOnline}/${c.tunnelsEnabled} 条隧道在线 · ${c.tunnelsFailing} 条有问题"
            else -> "${c.tunnelsOnline}/${c.tunnelsEnabled} 条隧道在线"
        }
        return "$serverPart · $tunnelPart"
    }
}
