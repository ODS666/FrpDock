package com.frpdock.core

import com.frpdock.core.model.AppData
import com.frpdock.core.model.ServerProfile

/**
 * 把 frps token 从 `tunnels.json` 里摘出去、再装回来的纯函数。
 *
 * 为什么需要它：`tunnels.json` 是在 `files/config/` 下的普通文件，root 或能读 `run-as`
 * 的人直接 `cat` 就能看到所有服务器的登录口令。token 泄露等于把别人服务器的入口
 * 交出去，所以它不该和"隧道叫什么名字"这种公开信息躺在同一个明文文件里。
 *
 * 分工：
 * - 本对象只做**纯数据搬运**（摘掉 / 装回），可在 JVM 单测里验证；
 * - 真正的加密在 [com.frpdock.data.SecretStore] 里（AndroidKeyStore + AES-GCM，只能在设备上跑）。
 *
 * 这样拆开的好处：把"哪些字段属于秘密""装回时按什么主键对齐"这些容易写错的部分
 * 变成可测的纯逻辑，加密那一步就只剩"调系统 API"。
 */
object TokenVault {

    /** 从数据里取出所有非空 token，键是 profile id。 */
    fun extract(data: AppData): Map<String, String> =
        data.profiles.mapNotNull { p -> p.token.takeIf { it.isNotBlank() }?.let { p.id to it } }
            .toMap()

    /** 清空所有 token（写盘用）。返回新对象，不改入参。 */
    fun blank(data: AppData): AppData =
        data.copy(profiles = data.profiles.map { if (it.token.isEmpty()) it else it.copy(token = "") })

    /**
     * 把 token 装回（读盘用）。
     *
     * 已知 token 的服务器用新值；**没有对应记录的服务器保持空**——那种情况是 Keystore 里的
     * 密钥丢了（恢复出厂、换设备、系统升级清 key），此时必须让用户重新填，而不是
     * 悄悄拿一个空 token 去登录然后报"认证失败"，让人以为是服务器坏了。
     */
    fun merge(data: AppData, tokens: Map<String, String>): AppData =
        data.copy(
            profiles = data.profiles.map { p ->
                val t = tokens[p.id]
                if (t.isNullOrEmpty() || t == p.token) p else p.copy(token = t)
            },
        )

    /** 装不回来的服务器 id（需要用户重新填 token）。 */
    fun missing(data: AppData, tokens: Map<String, String>): List<String> =
        data.profiles.filter { it.token.isBlank() && tokens[it.id].isNullOrEmpty() }.map { it.id }
}
