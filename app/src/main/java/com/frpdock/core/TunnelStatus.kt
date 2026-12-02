package com.frpdock.core

import com.frpdock.core.model.Phase
import com.frpdock.core.model.ProxyStatus

/**
 * 一条隧道的状态 —— 与「服务器」的状态分开算。
 *
 * 为什么要分层：以前卡片直接拿服务器的相位去顶隧道的相位，于是服务器没登录时，
 * 它下面每条隧道都显示「启动中」。用户看到的是"一直在启动"，实际上是"根本没连上"——
 * 这两件事的处置完全不同（前者等，后者去改地址/token）。
 *
 * 这里的判据只有两个来源：App 自己的 `enabled` 开关，和 frpc 上报的该代理的运行状态；
 * 服务器相位只用来解释"代理为什么还没出现"。纯函数，可在 JVM 单测里穷举。
 */
enum class TunnelState {
    /** 用户关掉了这条隧道（不是故障）。 */
    DISABLED,

    /** frpc 进程没在跑 / 这台服务器没启动。 */
    SERVER_DOWN,

    /** frps 连不上或登录被拒。 */
    SERVER_FAILED,

    /** 正在连 frps / 刚重连，代理还没注册。 */
    SERVER_CONNECTING,

    /** frps 已登录，但这条代理还没出现在 status 里（受 start[] 或 reload 时延影响）。 */
    REGISTERING,

    /** frpc 报 running。 */
    ONLINE,

    /** frpc 明确报错。 */
    FAILED;

    /** 用来选状态点的形状/颜色。 */
    val phase: Phase
        get() = when (this) {
            DISABLED, SERVER_DOWN -> Phase.STOPPED
            SERVER_FAILED, FAILED -> Phase.FAILED
            SERVER_CONNECTING -> Phase.RECONNECTING
            REGISTERING -> Phase.STARTING
            ONLINE -> Phase.ONLINE
        }

    /** 卡片上那句人话。 */
    val label: String
        get() = when (this) {
            DISABLED -> "已关闭"
            SERVER_DOWN -> "服务器未运行"
            SERVER_FAILED -> "服务器连不上"
            SERVER_CONNECTING -> "正在连接服务器"
            REGISTERING -> "注册中"
            ONLINE -> "在线"
            FAILED -> "启动失败"
        }
}

object TunnelStatus {

    fun derive(enabled: Boolean, status: ProxyStatus?, serverPhase: Phase): TunnelState = when {
        !enabled -> TunnelState.DISABLED
        status?.ok == true -> TunnelState.ONLINE
        status != null && status.err.isNotBlank() -> TunnelState.FAILED
        serverPhase == Phase.ONLINE -> TunnelState.REGISTERING
        serverPhase == Phase.STARTING -> TunnelState.SERVER_CONNECTING
        serverPhase == Phase.RECONNECTING -> TunnelState.SERVER_CONNECTING
        serverPhase == Phase.FAILED -> TunnelState.SERVER_FAILED
        else -> TunnelState.SERVER_DOWN
    }
}
