package com.frpdock.data

import com.frpdock.core.model.ServerProfile
import java.security.SecureRandom
import java.util.Base64

/**
 * admin 端口的分配与补齐。**纯函数**，不碰文件与 Context，因此可以直接单测。
 *
 * 为什么要独立出来：这段逻辑以前是 `7400 + profiles.indexOfFirst { ... }` 现算的，
 * 而 `upsertProfile` 会把刚编辑的那台挪到列表末尾 → 序号变化 → 已经跑起来的 frpc
 * 还听着旧端口，而 App 去新端口轮询。用户看到的现象是「隧道其实是通的，但状态一直连不上」。
 *
 * 现在的规则：**端口一旦分配就永不改变**，只给 0（未分配）的补一个「最低空闲」。
 * 这样增删改任何一台服务器，其它服务器的端口都不会漂移。
 */
object AdminPortPlanner {

    const val BASE_PORT = 7400
    /** 7400..7431：再多就没有回环端口可分了。 */
    const val MAX_PROFILES = 31

    /**
     * 给缺 `adminPassword` / `adminPort` 的服务器补值，已有的原样保留。
     *
     * @param log 需要告知用户「端口池已满」时调用（默认丢掉，测试里传收集器）。
     */
    fun assign(
        profiles: List<ServerProfile>,
        generatePassword: () -> String = ::randomPassword,
        log: (String) -> Unit = {},
    ): List<ServerProfile> {
        val used = profiles.mapNotNullTo(mutableSetOf()) { it.adminPort.takeIf { p -> p > 0 } }
        return profiles.map { p ->
            var out = p
            if (out.adminPassword.isEmpty()) out = out.copy(adminPassword = generatePassword())
            if (out.adminPort <= 0) {
                var candidate = BASE_PORT
                // 只在有效区间内找空闲端口；区间用尽时 candidate 会越过上界退出循环。
                while (candidate <= BASE_PORT + MAX_PROFILES && candidate in used) candidate++
                if (candidate <= BASE_PORT + MAX_PROFILES) {
                    used += candidate
                    out = out.copy(adminPort = candidate)
                } else {
                    // 端口池用尽：宁可与别人抢同一个端口，也不给 0（0 会让 frpc 随机监听，
                    // 那就彻底没法连了）。抢端口至少还能手动改一台。
                    log("服务器太多，admin 端口池已满，退回 $BASE_PORT（可能与其它服务器冲突）")
                    out = out.copy(adminPort = BASE_PORT)
                }
            }
            out
        }
    }

    /** 24 字节随机数 → 32 字符 base64url。回环上任何 App 都能连 admin 端口，口令必须不可猜。 */
    fun randomPassword(): String {
        val b = ByteArray(24)
        SecureRandom().nextBytes(b)
        return Base64.getUrlEncoder().withoutPadding().encodeToString(b)
    }
}
