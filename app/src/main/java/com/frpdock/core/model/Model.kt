package com.frpdock.core.model

import kotlinx.serialization.Serializable

/**
 * 代理类型。只做 frpc 客户端能独立完成的三种：
 * - TCP / UDP：把本地端口映射到 frps 的 remotePort
 * - HTTP：按域名由 frps 的 vhostHTTPPort 分流（frps 不碰加密）
 * - HTTPS：必须配合 https2http 插件，证书留在手机上（frp 的命名反直觉，见设计稿 §9）
 *
 * 注意没有「http2https」：那是「外网 HTTP → 本地 HTTPS」，证书在后端，与本 App 目标相反。
 */
@Serializable
enum class ProxyType { TCP, UDP, HTTP, HTTPS }

/**
 * 一个 frps 服务器（以及连它的凭据）。
 * 多个隧道可以共用同一个 profile；切换 profile 等于换服务器。
 */
@Serializable
data class ServerProfile(
    val id: String,
    val name: String,
    val addr: String,
    val port: Int = 7000,
    val token: String = "",
    /** TLS 是 frp 传输层的加密，与隧道里那张 HTTPS 证书无关。默认开。 */
    val useTls: Boolean = true,
    val tcpMux: Boolean = true,
    /**
     * frp 的 `user`。
     *
     * 第三方 frps（ChmlFrp、frp-box 这类）都靠它把代理归属到账号：设了它，代理在服务器上的
     * 名字会变成 `{user}.{proxyName}`；不设，服务器就回
     * `invalid configuration in upstream client, make sure token and user was set correctly`
     * 或者干脆按 IP 封禁（frpc 日志里能看到 `user []` 是空的）。
     */
    val user: String = "",
    /** 备用 DNS。很多第三方配置会带，用来解析服务器域名。 */
    val dnsServer: String = "",
    /** 传输协议：tcp / kcp / quic / websocket / wss。默认 tcp。 */
    val protocol: String = "tcp",
    /** 连接池大小，0 表示不启用。对延迟敏感的场景有用。 */
    val poolCount: Int = 0,
    /** 只在 websocket + 复用 TLS 的场景需要；null 表示不下发，交给 frpc 默认值。 */
    val disableCustomTLSFirstByte: Boolean? = null,
    /**
     * frpc admin API（webServer）的 Basic 口令。frpc 的 webServer 只监听 127.0.0.1，但同一台手机上
     * 任何 App 都能连回环地址；不配口令时，别的 App 读写 `/api/config` 就能拿到 frps token。
     * 值在 upsertProfile 时生成，空串视为「还没生成」，由仓库层补齐。
     */
    val adminPassword: String = "",
)

/**
 * 一条隧道 = frpc 的一个 proxy。
 * name 是 frps 上的唯一标识（frps 按名字去重），跨 profile 也不能重名。
 */
@Serializable
data class TunnelSpec(
    val id: String,
    val name: String,
    val profileId: String,
    val type: ProxyType = ProxyType.TCP,
    val localIp: String = "127.0.0.1",
    val localPort: Int = 0,
    /** TCP/UDP 用：frps 上对外暴露的端口。 */
    val remotePort: Int? = null,
    /** HTTP/HTTPS 用：绑定的域名，可以有多个。 */
    val customDomains: List<String> = emptyList(),
    /** HTTP 用：frps 主域名下的子域名（与 customDomains 二选一）。 */
    val subdomain: String? = null,
    /** HTTPS 用：证书与私钥的绝对路径（在 App 私有目录内，由证书库运行时生成）。 */
    val crtPath: String? = null,
    val keyPath: String? = null,
    /** 证书库里那张证书的 id。HTTPS 与 TLS 终结都用它取证书。 */
    val certId: String? = null,
    /**
     * 在手机上终结 TLS（设计稿 §9 方案 B）。
     *
     * 为什么需要这个开关：`type = "tcp"` 的代理是裸字节转发，想要公网那头是 https，
     * 只能由某一端把 TLS 收掉。第三方 frps 只给一个 TCP 端口，没有 vhostHTTPSPort，
     * 所以 `https2http` 插件用不了——这时打开它，App 会在 127.0.0.1:tlsPort 起一个
     * TLS 终结器（用 [certId] 那张证书），frpc 的 tcp 代理指向 tlsPort，
     * 终结器再把明文 h1 转给 localIp:localPort（你真正的服务）。
     */
    val tlsTerminate: Boolean = false,
    /** TLS 终结器监听的本地端口（仅 [tlsTerminate] 为 true 时有意义）。 */
    val tlsPort: Int? = null,
    /** 代理级加密（frp 的 `transport.useEncryption`）。null = 不下发。 */
    val useEncryption: Boolean? = null,
    /** 代理级压缩（frp 的 `transport.useCompression`）。null = 不下发。 */
    val useCompression: Boolean? = null,
    /** App 侧停用开关：渲染时跳过该片段，等同于从 frpc 视角删掉。 */
    val enabled: Boolean = true,
) {
    val displayHost: String
        get() = customDomains.firstOrNull() ?: subdomain?.let { "$it.<server>" } ?: ""
}

/** tunnels.json 的根，带 version 便于以后迁移。 */
@Serializable
data class AppData(
    val version: Int = 1,
    val profiles: List<ServerProfile> = emptyList(),
    val tunnels: List<TunnelSpec> = emptyList(),
    /**
     * 当前生效的服务器。同一个 frpc 进程只能连一个 frps，
     * 所以「多服务器同时在线」要等隔离模式（每 profile 一个进程），首版只支持单活。
     */
    val activeProfileId: String? = null,
) {
    val activeProfile: ServerProfile?
        get() = profile(activeProfileId) ?: profiles.firstOrNull()
    fun profile(id: String?): ServerProfile? = profiles.firstOrNull { it.id == id }
    fun tunnel(id: String?): TunnelSpec? = tunnels.firstOrNull { it.id == id }
    fun tunnelsOf(profileId: String): List<TunnelSpec> = tunnels.filter { it.profileId == profileId }
}

/** UI 层用的运行时状态，不持久化。 */
enum class Phase { STOPPED, STARTING, ONLINE, RECONNECTING, FAILED }

data class ProxyStatus(
    val name: String,
    val type: String,
    val status: String,
    val err: String,
    val remoteAddr: String,
) {
    val ok: Boolean get() = status == "running"
}