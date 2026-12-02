package com.frpdock.core

/**
 * 网络可用性的「边沿检测」。
 *
 * 为什么单独抽出来：真正需要的不是"现在有没有网"，而是"刚刚从没网变成有网"那一瞬间。
 * 因为 frpc 自己会重连，我们只在**恢复的那一刻**补一次动作才有意义；每次都动手会
 * 跟 frpc 自己的重连打架。抽成纯类之后这段逻辑可以单测，不必上真机开飞行模式。
 */
class NetworkEdge {
    private var hadNetwork: Boolean? = null

    /**
     * @return true 表示发生了「无网 → 有网」的跃变，调用方应当补一次重连。
     *
     * 首次调用永远返回 false：进程刚起来时 frpc 自己就会连，不该被当成"网络刚恢复"。
     * 否则每次冷启动都会多打一次 reload，日志里会出现莫名其妙的重复条目。
     */
    fun onUpdate(hasNetwork: Boolean): Boolean {
        val before = hadNetwork
        hadNetwork = hasNetwork
        if (before == null) return false
        return !before && hasNetwork
    }

    /** 当前是否认为有网；null = 还没收到任何回调。 */
    fun current(): Boolean? = hadNetwork
}
