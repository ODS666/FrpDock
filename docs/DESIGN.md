# FrpDock 设计方案（Android 通用 frpc 壳 + 多隧道保活 + 自有证书 http→https）

> 状态：**设计稿（v0.2）**，未开始编码。v0.2 为团队分册细化后的集成版：决策保留在本文，落地细节（嗅探打分、JSON Schema、admin API 兼容、版本矩阵、证书校验、UI 契约、构建验收）见 [docs/design/](design/README.md) 六册。
> 目标平台：Android 8.0 (API 26) ~ 16 (API 36)，ABI 以 `arm64-v8a` 为主，可选 `armeabi-v7a`。
> 代码名 `FrpDock` 仅为占位，可随时改名（包名同理）。

---

## 0. 一句话定位

**一个"配置能吃、隧道能管、进程能活、证书能自己带"的 frpc 图形壳**——不绑定任何内网穿透服务商，你给它任意 frps 地址与任意 frpc 配置，它负责多隧道并行、掉线自愈、以及「本地 HTTP 服务 → 用你自己的证书对外 HTTPS」。

对照原版 SakuraLauncher 的取舍：**不学**它的私有 gRPC 控制面与账号体系（那是绑定萨卡的价值，也意味着你要复刻它的服务器）；**学**它的执行链（伪装成 `.so` 的 frpc + 前台服务 + 看门狗），但把控制面简化成「配置渲染 + frpc admin API」，代码量约为原版的三分之一。

---

## 1. 范围

### 做
1. **通用配置导入**：`frpc.toml / frpc.yaml / frpc.json / frpc.ini` 四种格式，来源支持 文件选择器（SAF）、粘贴文本、剪贴板、HTTPS URL（首版不做二维码，见 §6）；导入前有冲突预检与预览，导入后可导出备份。
2. **多隧道管理**：一条 frpc 进程承载 N 条隧道（默认）或每隧道独立进程（隔离模式）；逐条启停、状态、日志、最近错误。（**流量除外**：frpc 不提供代理级流量端点，见 §7.5）
3. **保活**：前台服务 + 系统事件重入 + 看门狗 + Doze 心跳，四层兜底；附各家 ROM 自启引导。
4. **http2https（自有证书）**：把本地 HTTP 服务以你的证书对外提供 HTTPS；证书导入、校验、加密存储、到期提醒；可选 80→443 跳转。

### 不做（明确划界）
- 不做账号登录 / 节点选择 / 计费查询（那是 SakuraFrp 这类平台的功能）。
- 不自研隧道协议，不重写 frpc；一切隧道能力来自官方 `frpc` 二进制。
- 不做 root 相关能力（无 root 也要能跑；有 root 也不利用）。
- 不做"伪装成正常 App"的规避性设计（如隐藏图标、模拟系统进程）。

---

## 2. 关键澄清：frp 的 `http2https` 与 `https2http` 命名是**反直觉**的

这一点必须先钉死，否则整个证书方案会做反方向。依据 [frp 客户端插件参考](https://gofrp.org/zh-cn/docs/reference/client-plugin/)：

| 插件 | 实际语义 | 谁终结 TLS | 适用 |
|---|---|---|---|
| `http2https` | 外网**HTTP** 进来 → 转给本地 **HTTPS** 服务 | 本地后端自己 | 你的服务本来就带证书 |
| `https2http` | 外网**HTTPS** 进来 → 转给本地 **HTTP** 服务，**证书配在 frpc 的 `crtPath/keyPath`** | **frpc** | ✅ 正是"给本地 http 服务套我的证书" |
| `https2https` | 外网 HTTPS → 本地 HTTPS（双段 TLS） | frpc + 后端 | 少见 |

所以用户要的「http2https（导入我的 SSL 证书）」= **frp 里的 `https2http` 插件**：外网访问 `https://域名` 用我的证书，frpc 解密后打到我本地的 `http://127.0.0.1:8080`。

同时要注意：`https` 类型代理依赖 **frps 的 `vhostHTTPSPort`**（公网 443）做 SNI 分流——frps 只按 SNI 转发、**不解密**，证书全程留在手机上。这与"证书交给服务端"是完全不同的两件事。

---

## 3. 架构总览

```
┌────────────────────────── UI (Jetpack Compose) ──────────────────────────┐
│ TunnelListScreen  ImportWizardScreen  CertScreen  LogScreen  DiagScreen   │
│                    ↑ UiState (StateFlow) ↓ Intent                          │
├────────────────────────── Domain --------------------------------------------------┤
│ ImportService    ConfigSniffer / Parsers / Normalizer / ConflictDetector   │
│ ConfigRenderer   片段渲染 + 主配置渲染 + 校验                               │
│ Runtime          FrpcSupervisor / FrpcProcess / FrpcAdminClient / Watchdog │
│ Tls              CertStore / CertImporter / CertValidator / SniRouter      │
├────────────────────────── Data ---------------------------------------------------┤
│ TunnelRepository (JSON, 原子写+备份)   CertRepository (Keystore 加密)      │
│ PrefsRepository (DataStore)            BackupCodec (zip+可选口令)          │
├────────────────────────── Platform -----------------------------------------------┤
│ FrpForegroundService  BootReceiver  PackageReplaceReceiver                 │
│ NetworkMonitor(registerDefaultNetworkCallback)  HeartbeatReceiver(AlarmManager) │
│ NotificationHelper                                                          │
└───────────────────────────────────────────────────────────────────────────┘
        │ ProcessBuilder(exec)
        ▼
   libfrpc.so（真身 frpc 二进制）──► frps ──► 公网
```

### 进程 / 线程模型

| 单元 | 位置 | 职责 | 生命周期 |
|---|---|---|---|
| `FrpForegroundService` | 主进程 | 唯一常驻点；持有 Supervisor | 前台服务，`START_STICKY` |
| `FrpcSupervisor` | 主进程（协程） | 进程启停、健康探测、退避重启、事件总线 | 随 Service |
| `frpc` 子进程 | 独立进程 | 真正的隧道引擎 | 由 Supervisor 拉起/杀掉 |
| `SniRouter`（可选） | 主进程（协程） | 方案 B 的 TLS 终结器 + 80→443 | 随 Service |

**为什么不再套一层 Go daemon**：原版需要自研 daemon，是因为它要自己管登录态、节点、统计。我们把这些全部交给 frpc（配置 + admin API），Kotlin 侧只做编排，少一层 IPC、少一份交叉编译工具链。

---

## 4. 模块与类清单（单 Gradle module，按包分层）

```kotlin
// domain/model
data class TunnelSpec(
  val id: String, val name: String, val profileId: String, val enabled: Boolean,
  val proxyName: String, val type: ProxyType,           // TCP/UDP/HTTP/HTTPS/STCP/XTCP/SUDP/TCPMUX
  val local: LocalTarget,                              // ip, port（或 unixPath）
  val remote: RemoteBinding,                           // remotePort / customDomains / subdomain
  val transport: TransportOpt,                         // useEncryption, useCompression, bandwidthLimit
  val tls: TlsPolicy?,                                 // mode = FRPC_PLUGIN | LOCAL_TERMINATOR | NONE
  val plugin: PluginSpec?,                             // 原样透传（http_proxy/socks5/static_file/https2http/...）
  val extra: Map<String, Any?>, val order: Int, val source: ImportSource?
)
data class ServerProfile(val id: String, val name: String, val serverAddr: String, val serverPort: Int,
  val auth: AuthSpec, val transport: ClientTransport, val webServer: AdminSpec?, val raw: Map<String, Any?>)
data class CertEntry(val id: String, val domains: List<String>, val notBefore: Instant, val notAfter: Instant,
  val keyAlg: String, val selfSigned: Boolean, val source: CertSource, val chainCount: Int)
data class TunnelState(val id: String, val phase: Phase, val since: Instant, val lastError: String?);
enum class Phase { DISABLED, STARTING, ONLINE, RECONNECTING, FAILED }

// domain/import
interface ConfigParser { fun sniff(text: String): Int; fun parse(text: String): ParsedDocument }
class FrpcIniParser : ConfigParser        // 0.4x 语法，含 plugin_* 键
class FrpcTomlParser : ConfigParser       // 0.52+
class FrpcJsonParser : ConfigParser       // 0.52+
class FrpcYamlParser : ConfigParser
class ConfigSniffer                       // 扩展名 + 内容特征 + 解析成功度打分，取最高
class Normalizer { fun normalize(doc: ParsedDocument): NormalizedConfig }   // 四格式 → 统一模型
class ConflictDetector { fun check(incoming: List<TunnelSpec>, existing: List<TunnelSpec>): List<Conflict> }
class ImportService { suspend fun preview(src: ImportSource): ImportPreview
                      suspend fun commit(preview: ImportPreview, decisions: Map<String, Resolution>): ImportResult }

// domain/render
class ConfigRenderer { fun main(profiles: List<ServerProfile>, opts: RenderOptions): String
                       fun fragment(t: TunnelSpec, certDir: File?): String
                       fun validate(out: String): List<RenderIssue> }

// domain/runtime
class FrpcProcess(private val binPath: String, private val workDir: File) {
  fun start(configPath: File, onLine: (String) -> Unit): Process
  fun stop(graceMs: Long = 3000)          // SIGTERM → 等待 → SIGKILL
}
class FrpcAdminClient(private val endpoint: AdminSpec) {
  suspend fun status(): List<ProxyStatus>           // GET /api/status，宽容解析新旧形状
  suspend fun reload(): Boolean                     // GET /api/reload，2xx 且 body 无错误文本才算成功
  suspend fun config(): String                      // GET /api/config（仅诊断用，token 不可信）
}
class FrpcSupervisor(repo: TunnelRepository, admin: FrpcAdminClient, ...) {
  val state: StateFlow<Map<String, TunnelState>>
  fun startAll(); fun stopAll(); fun restart(id: String?); fun reload()
  // 内部：退避表、连续失败计数、断网暂停、日志环形缓冲(2k 行)
}
class TunnelProbe   // 本地端口存活探测（connect 300ms）+ 域名/DNS 预检

// domain/tls
class CertImporter  // PEM(cert+chain+key) / PKCS#12(.p12/.pfx + 口令) / 裸 DER
class CertValidator // 私钥↔证书匹配、有效期、SAN、链完整性、keyUsage
class CertStore     // AndroidKeystore AES-GCM 加密私钥，明文只存公钥证书链
class SniRouter     // 方案 B：SSLContext + 自定义 X509ExtendedKeyManager 按 SNI 选证书 + 80→443
```

---

## 5. 数据模型（落盘格式）

`files/config/tunnels.json`（**唯一真相**，派生文件可随时重建）：

```json
{
  "schema": 1,
  "profiles": [{
    "id": "p_home", "name": "家里 NAS", "serverAddr": "frps.example.com", "serverPort": 7000,
    "auth": { "method": "token", "tokenRef": "keystore:p_home" },
    "transport": { "protocol": "tcp", "tls": true, "tcpMux": true, "poolCount": 0 },
    "webServer": { "addr": "127.0.0.1", "port": 7400 },
    "raw": { "log": { "to": "console", "level": "info" } }
  }],
  "tunnels": [{
    "id": "t_web", "name": "博客", "profileId": "p_home", "enabled": true,
    "proxyName": "blog", "type": "https",
    "local": { "ip": "127.0.0.1", "port": 8080 },
    "remote": { "customDomains": ["blog.example.com"] },
    "transport": { "useEncryption": false, "useCompression": false },
    "tls": { "mode": "FRPC_PLUGIN", "certId": "c_blog", "httpToHttps": true },
    "plugin": null,
    "order": 0,
    "source": { "kind": "import", "format": "ini", "fileName": "frpc.ini", "at": "2026-12-01T16:20:00+08:00" }
  }]
}
```

派生文件（每次变更重建，删除安全）：

```
files/frpc/
├── frpc.toml              主配置：serverAddr/auth/transport/log/webServer + includes
└── proxies.d/
    ├── blog.toml          每隧道一个片段（frpc 0.6x+ 的 includes 特性）
    └── nas.toml.disabled  停用 = 改扩展名，reload 后即下线
files/certs/
├── c_blog.crt             证书链（PEM，明文）
├── c_blog.key.enc         私钥（Keystore AES-GCM 加密）
└── index.json             元数据（域名、有效期、指纹、来源）
```

**为什么用 `includes` 目录而不是一个巨文件**：
- 单条隧道增删改只需动一个文件，diff 干净、冲突面小；
- 停用/启用 = 文件改名，无需解析改动；
- 导入的"别人的配置"天然隔离，坏一条不影响整份配置；
- 0.6x+ 的 `includes` 明确支持从目录加载 proxy/visitor。**注意相对路径基准是 frpc 进程的工作目录**（不是配置文件所在目录），所以 `ProcessBuilder` 必须 `directory(files/frpc)`，否则 `proxies.d/*.toml` 匹配不到任何文件、frpc 会零 proxy 静默上线（不报错）。

> 运行期 frpc 读的是**解密后落到 app 私有目录**的 `c_blog.key`（`files/frpc/run/certs/`），Service 停止时清理；私钥在磁盘上的明文窗口尽量短。

---

## 6. 配置导入管线

```
来源(文件 / 剪贴板 / HTTPS URL)
   └─► ConfigSniffer：扩展名(+40) → 内容特征([common] +35 / [[proxies]] +35 / 首字符 { +30) → 解析成功度(×40)
        阈值 top ≥ 60 且领先次名 ≥ 15，否则判 ambiguous 让用户手选（记住 sha256→格式）
        └─► Parser：ini / toml / json / yaml → NodeTree（保序、保类型、未知键不丢）
             └─► Normalizer：字段映射 → TunnelSpec + ServerProfile（未知键进 extra 透传）
                  └─► ConflictDetector：按 serverAddr 全局比对 → List<Conflict>
                       └─► 预览（逐条：新/覆盖/跳过/改名 + 冲突原因 + 本地端口探测结果）
                            └─► 用户逐项决策 → 原子写库 + 渲染派生配置 + reload
```

> 首版**不做二维码**来源（01 册结论：收益低、要引相机权限与扫码库，与"体积 ≤15MB"冲突）。

### 6.1 字段映射（ini → 内部模型，老配置兼容的关键）

> **前提修正（v0.2）**：`ini` 自 frp 0.52 起**已被官方弃用**，未来版本会移除，新功能只加在 toml/yaml/json 上。所以 ini 在本项目里是**单向只读的兼容层**：导入端尽力读，渲染端一律输出 toml，永不回写 ini。这也意味着映射表只保证"老配置能进来"，不保证"能原样还回去"。

| frpc.ini（0.4x） | 内部模型 / toml（0.52+） |
|---|---|
| `[common] server_addr` | `profile.serverAddr` |
| `[common] server_port` | `profile.serverPort`（默认 7000） |
| `[common] token` | `profile.auth.token` → 入 Keystore |
| `[common] tls_enable` | `profile.transport.tls.enable` |
| `[common] protocol` | `profile.transport.protocol`（tcp/kcp/quic/ws/wss） |
| `[common] admin_addr / admin_port / admin_user / admin_pwd` | `profile.webServer.*` |
| `[common] pool_count / tcp_mux / login_fail_exit / user` | 同名驼峰 |
| `[common] log_level / log_file / log_max_days` | `profile.raw.log.*` |
| `[shanghai] type/local_ip/local_port/remote_port` | `tunnel.type/local/remote.remotePort` |
| `custom_domain` / `custom_domains` / `subdomain` | `remote.customDomains[]` / `remote.subdomain` |
| `use_encryption` / `use_compression` / `bandwidth_limit` | `transport.useEncryption` 等 |
| `plugin = https2http` + `plugin_local_addr` + `plugin_crt_path` + `plugin_key_path` | `plugin{type,localAddr,crtPath,keyPath}` 且 `tls.mode = FRPC_PLUGIN`，两条路径**重定向到证书库** |
| `health_check_type` / `health_check_*` | `plugin`/`healthCheck` 原样透传 |

**只有 `https2http` / `https2https` / `tls2raw` 有 `crtPath/keyPath`**；`http2https`（反方向，外网 HTTP → 本地 HTTPS）没有这两个键——老配置里若给 `http2https` 写了证书路径，导入时应丢弃并提示"该方向不需要证书"。

规则三条：
1. **不认识的键不丢**——进 `extra`（`raw`），原样渲染回派生配置。这样任何 frpc 版本的新字段都能"带得过去"。**代价**：0.72 起 `--strict_config` 默认 true，含未知键会启动失败 → 有 `extra` 时降级 `--strict_config=false` 并在 UI 标注"含未识别字段，兼容模式运行"。
2. **证书路径改写**——导入配置里若出现 `plugin_crt_path/key_path`，不信任其原始路径，改写成证书库里的条目（导入时提示"检测到证书引用，是否一并导入？"）。
3. **ini 里的 `[common]` 之外的段**一律视为 proxy；`[common]` 缺失则报"这不是 frpc 配置"。
4. **proxy 级 `enabled`**（0.6x 才有，`*bool`）要单列：它为 `false` 时隧道仍然存在但未启动，与"停用（片段改名）"是两种不同状态，UI 上要能区分（前者是"配置里就关着"，后者是"App 帮你关着"）。

### 6.2 冲突策略

**判定范围是全局（按 `serverAddr` 分组），不是"同 profile 内"**：`proxyName`、`customDomains`、`remotePort` 的唯一性由 **frps 服务器**保证，不是由 App 保证。两个不同 profile 指向同一台 frps 时，重名/同域名照样冲突。v0.1 只判同 profile 是错的。

| 冲突 | 检测（范围） | 默认 | 可选 |
|---|---|---|---|
| `proxyName` 重名 | 归一化后比较（**同一 serverAddr 全局**） | 跳过 | 覆盖 / 自动改名 `name_2` |
| `customDomains` 交集 | 集合求交（**同一 serverAddr 全局**，跨 profile 也算） | **阻塞**，必须人工 | 视为同一隧道则覆盖 |
| `remotePort` 重复 | 数值比较（**同一 serverAddr 全局**） | 跳过 | 换端口（给出空闲建议） |
| `localPort` 无监听 | `connect 127.0.0.1:port` 300ms | 仅警告 | 忽略 |
| 多文件 `serverAddr` 不一致 | profile 维度 | 自动拆成多个 profile | 强制合并 |
| 语法与 frpc 版本不匹配 | 出现仅 v2 字段却是 ini 风格 | 警告 + 建议版本 | — |
| 片段里含未知键 | `extra` 非空 | 警告 + 兼容模式（`--strict_config=false`） | 手工删除该键 |

"阻塞"与"警告"的边界：**只有会让 frps 拒绝或抢占他人资源的才算阻塞**（域名交集）；`localPort` 无监听只是本地没起来，属警告。

### 6.3 预览界面契约（Compose）

`ImportPreview { source, format, profiles: List<ProfileDraft>, tunnels: List<TunnelDraft>, conflicts: List<Conflict>, warnings: List<String> }`；每条 draft 带 `Decision(ADD | OVERWRITE | SKIP | RENAME)`，底部"全部应用"仅在无阻塞冲突时可用。

**应用与回滚分两段**（05 册结论，v0.1 只写了"原子写库"不够）：
- **A 段：写库原子**——`tunnels.json.new` 写入 → 校验 → `rename` 覆盖（同时留 `.bak`）。这一段要么全成、要么全不动。
- **B 段：reload 逐条**——渲染片段后 reload，失败会给出逐条失败清单，可单条重试；B 段失败不回滚 A 段（配置已在库里，只是没生效），UI 必须区分"没保存"与"保存了但没生效"。
- 撤销窗口 5 分钟，保留最近 3 个 batch 备份（每个几 KB）。

---

## 7. frpc 集成

### 7.1 版本与分发
- 内置 **frpc 0.72.x**（0.61 仍兼容，但以 0.72 为基线：0.72 修了 yamux 的 100% CPU 忙循环，直接影响保活）。支持 toml/yaml/json 三种**新格式**；**ini 已被官方弃用**，未来版本会移除，新功能只在 toml/yaml/json 上加。导入端仍读 ini，是"尽力兼容老配置"，渲染侧一律输出 toml。
- 二进制随 APK 分发，命名 `libfrpc.so` 放 `jniLibs/arm64-v8a/`（安装后落在只读 `nativeLibraryDir`，Android 允许在该目录 exec；无需 root）。
- 构建注意：`android.packaging.jniLibs.useLegacyPackaging = true`，确保解压后带可执行位；`frpc` 需静态链接（官方 release 的 `linux_arm64` 是静态的）。
- **不再支持运行时"用户可替换 frpc"**（原 v0.1 的 `files/frpc/custom/frpc`）：Android 10+ 禁止 exec 应用主目录下的文件（SELinux `execute` 域，`chmod` 无效），该入口在 targetSdk 36 下技术上不可行。改为**构建期替换**：升级时用 `fetch-frpc.sh` 换二进制 + `sha256` 门 + 本地验证，见 [06 构建·测试·发布](design/06-build-test-release.md)。

### 7.2 主配置模板（渲染产物）

```toml
serverAddr = "frps.example.com"
serverPort = 7000
user = "dock"
loginFailExit = false          # 关键：首次失败不退出，交给看门狗重试
auth.method = "token"
auth.token = "***"
transport.tls.enable = true
transport.protocol = "tcp"
transport.tcpMux = true
log.to = "console"             # 由 Service 收 stdout，进环形日志缓冲
log.level = "info"
webServer.addr = "127.0.0.1"
webServer.port = 7400
webServer.user = "dock"
webServer.password = "<随机，每次启动重置>"
includes = ["proxies.d/*.toml"]
```

`loginFailExit = false` 是保活的第一道保险：frps 短暂不可用时 frpc 不退出，避免看门狗与 frpc 互相"抢着重启"。

### 7.3 单隧道片段

```toml
# proxies.d/blog.toml
[[proxies]]
name = "blog"
type = "https"
customDomains = ["blog.example.com"]
[proxies.plugin]
type = "https2http"
localAddr = "127.0.0.1:8080"
crtPath = "/data/user/0/<pkg>/files/frpc/run/certs/c_blog.crt"
keyPath = "/data/user/0/<pkg>/files/frpc/run/certs/c_blog.key"
enableHTTP2 = true
hostHeaderRewrite = "blog.example.com"
```

### 7.4 变更与生效

| 操作 | 实现 | 期望耗时 |
|---|---|---|
| 启用/停用单条 | 片段改名 `.toml` ↔ `.toml.disabled` → `GET /api/reload` | < 2s |
| 改单条参数 | 重写片段 → reload | < 2s（**不重启进程**，见下） |
| 改公共段（serverAddr/token/协议） | 全量重启 frpc（reload 改不了公共段，官方明确说明） | 3~6s |
| 新增/删除隧道 | 写/删片段 → reload | < 2s |

**单条的"重启"是渲染层动作，不是进程动作**：单进程模式下单条隧道的启停 = 改片段文件（含改名）+ `reload`，耗时约 2s，frpc 进程本身不动；只有改公共段或看门狗判定僵死才会重启进程。真正的"单条进程重启"只在隔离模式下存在。UI 文案必须区分这两种语义（见 [05 界面与交互](design/05-ui-ux.md) §6.3）。

### 7.5 状态与流量（**本节已实测，见 `.bootstrap/live/` 基线**）
- 状态：`GET /api/status`。**实测形状是 `{type:[ProxyStatusResp…]}`，没有 `proxies` 键**；字段固定 7 个：`name / type / status / err / local_addr / plugin / remote_addr`。0.61 与 0.72 字段集不同，由 `AdminApiCompat` 用宽容解析器通吃，不按版本号硬编码（[02 运行时与 frpc 集成](design/02-runtime-frpc.md) §3）。
- **认证**：配置了 `webServer.user/password` 时所有 `/api/*` 必须带 HTTP Basic，否则 **401 + 纯文本 `Unauthorized`**（不是 JSON）。
- `reload` 的判定是「HTTP 2xx **且 body 为空**」：成功返回 200 + 空 body，失败返回 **400 + `{"Code":400,"Msg":"..."}`**；`POST` 一律 405（只接受 GET）。**reload 失败时 frpc 继续用旧配置运行**，代理状态不变。
- **流量：frpc 没有代理级流量端点**（`/api/proxy/<name>/traffic` 实测 **404 `404 page not found`**；traffic 是 **frps** 的 `/api/v2/proxies/{name}/traffic`，且是 day 粒度）。因此 frpc 侧不做流量统计，UI「今日流量」默认显示「—」；精确流量需要连 frps 管理 API（M6+，需用户提供 frps 凭据），日志解析也拿不到字节数。
- **`GET /api/config` 会回吐用户原始配置文件全文，含 token 明文**——只能用于诊断显示，绝不能当作配置或凭据的真源。
- `includes` 的相对路径基准是 **frpc 进程的工作目录**（实测：配置文件在 `t2/`、CWD 在 `live/` 时报 `GetFileAttributesEx ...\live\proxies.d`）→ `ProcessBuilder` 必须 `directory(files/frpc)`，否则零 proxy 静默上线（02 §2.4）。
- 渲染出的片段若含未知键，`frpc --strict-config`（0.72 默认 true）会**直接启动失败**：无未知键时保持严格模式尽早暴露渲染 bug，有未知键时降级为 `--strict-config=false` 并在 UI 标注"含未识别字段，兼容模式运行"。
  **实测更正**：`--strict-config` 是**命令行开关**，在 toml 里写 `strict_config = false` **完全无效**（仍报 `json: unknown field`）。必须作为进程参数追加。
- **配置预检用 `frpc verify -c <path>`**（实测离线可用，无需启动或连服务器）：成功 exit 0 + `frpc: the configuration file ... syntax is ok`；失败 exit 1 + 精确原因（如 `proxy x: subdomain and custom domains should not be both empty`）。渲染后必须先 verify 再 reload。

### 7.6 退出码分类（决定重启策略与提示文案）

| 现象 | 判定 | 处置 |
|---|---|---|
| 退出码 0 | 正常 stop | 不重启 |
| 端口被占用 | stderr 含 `bind: address already in use` | 提示换端口，不无脑重试 |
| token 错误 | 日志 `authentication failed` / `token in login doesn't match` | 暂停该 profile，红字提示改配置 |
| DNS 失败 | `no such host` / `lookup failed` | 退避重试（网络恢复再启） |
| frps 版本拒绝 | `version not supported` | 提示换 frpc 版本 |
| 其它非零 | 通用 | 退避重试，连续 5 次 → FAILED |

### 7.7 隔离模式（可选开关）
每个 profile 起一个 frpc（各自 admin 端口 7400+i），好处：单条隧道崩溃不连坐、日志天然按 profile 切分；代价：内存 +8~15MB/进程。默认关闭，针对"隧道多但互不相关"或"某条隧道老出问题"时打开。

---

## 8. 保活设计

### 8.1 四层防线

| 层 | 机制 | 覆盖的失效场景 | 参数 |
|---|---|---|---|
| L1 前台服务 | `startForeground(id, notification, FOREGROUND_SERVICE_TYPE_SPECIAL_USE)`，`START_STICKY` | 普通后台回收 | 常驻通知，低优先级 channel |
| L2 任务移除 | `onTaskRemoved` 内 `startForegroundService`（**2s 防抖 + 整段 try/catch**，此刻进程可能已半死） | 用户划掉最近任务 | 2s |
| L3 系统事件 | `BOOT_COMPLETED`、`LOCKED_BOOT_COMPLETED`、`MY_PACKAGE_REPLACED`、`ACTION_MY_PACKAGE_SUSPENDED` 恢复（均 manifest 注册）；**网络变化用 `ConnectivityManager.registerDefaultNetworkCallback`（API 26+ `CONNECTIVITY_CHANGE` 已不能 manifest 注册）** | 重启手机 / 覆盖安装 / 网络切换 | 事件即触发 |
| L4 Doze 心跳 | `AlarmManager.setAndAllowWhileIdle`（15 min，避免 `SCHEDULE_EXACT_ALARM` 权限摩擦） | 深度休眠中进程被清 | 15 min |

### 8.2 看门狗（真正的活性来源）

```
每 10s：GET http://127.0.0.1:7400/api/status (timeout 2s)
  ├─ 成功且 status 正常 → ONLINE，清零失败计数
  ├─ 连续 3 次超时/拒绝 → 判定进程僵死 → SIGTERM → 3s → SIGKILL → 重启
  └─ 进程已退出 → 按退出码分类（7.6）→ 退避重启
退避序列：1s, 2s, 4s, 8s, 16s, 30s, 60s(封顶)
连续 5 次失败 → FAILED + 通知（附 stderr 尾 20 行，可点开完整日志）
网络断开期间：暂停重启（避免 WiFi/4G 抖动刷屏），`registerDefaultNetworkCallback` 的 onAvailable 立即重连
幂等：看门狗判僵死与"进程真实退出"可能同时触发 → 用自增 `gen` 去重，同一代只允许一次重启动作
孤儿清理：App 启动时按 `files/frpc/run/frpc.pid` 杀掉上一代残留进程（崩溃/被系统杀死时进程可能还活着）
```

**Doze 下探测退让**：灭屏/Doze 时把 10s 探测放宽到 30s、再放宽到 60s（`PowerManager.isDeviceIdleMode`），唤醒成本换感知时延；用户打开 App 或网络变化时立即恢复 10s。理由：Doze 中每 10s 唤醒一次会让整机耗电明显上升，而隧道本身在 Doze 期间大多也无流量。

### 8.3 平台坑位（必须写进实现的注意事项）

| 坑 | 说明 | 对策 |
|---|---|---|
| Android 15 FGS 时限 | `dataSync` 类型有 6 小时/24h 运行上限 | 用 `specialUse`（侧载无审核问题）或 `connectedDevice`；在 `<property>` 里写明用途 |
| Android 12+ 后台启动 FGS | 从 `BOOT_COMPLETED` 启动 FGS 属允许例外，但从普通广播/定时器启动会 `ForegroundServiceStartNotAllowedException` | L4 心跳命中时若在前台限制内，先发高优通知再 `startForegroundService`，异常捕获后降级重试 |
| Direct Boot | `LOCKED_BOOT_COMPLETED` 阶段 `credential-protected` 存储不可读 | 配置与"是否开机自启"标记放 `createDeviceProtectedStorageContext()`；证书私钥仍留 credential 区，解锁后再起隧道 |
| 通知权限 | Android 13+ 无通知权限时 FGS 通知不可见（服务仍在） | 首启引导请求 `POST_NOTIFICATIONS` |
| 电池优化 | 厂商杀后台 | `REQUEST_IGNORE_BATTERY_OPTIMIZATIONS` 引导 + 各 ROM 自启管理深链（小米/华为/OPPO/vivo/三星） |
| 省电模式 | Doze 下 socket 被抑制 | `WAKE_LOCK`（仅在有隧道在线时持有）+ `WifiManager.WifiLock(WIFI_MODE_FULL_HIGH_PERF)`（WiFi 场景） |
| **specialUse 缺 `<property>`** | Android 14+ 若 `<service>` 里没有 `android.app.PROPERTY_SPECIAL_USE_FGS_SUBTYPE`，Play 审核直接拒；侧载能跑但不合规 | manifest 里补 `<property android:name="android.app.PROPERTY_SPECIAL_USE_FGS_SUBTYPE" android:value="frp tunnel client keeping user-configured reverse proxies alive"/>` |
| **网络变化监听** | API 26+ `CONNECTIVITY_ACTION` **不能** manifest 注册（已废弃），静态注册收不到 | 用 `ConnectivityManager.registerDefaultNetworkCallback`（进程存活期有效），配合 L4 心跳兜住进程被杀后的空窗 |
| **`startForeground` 三参** | API 34+ 必须显式传类型，否则 `MissingForegroundServiceTypeException` | API≥34 走 `startForeground(id, n, FOREGROUND_SERVICE_TYPE_SPECIAL_USE)`，以下走两参重载 |
| **`onTaskRemoved` 抛异常** | 划掉任务时若 `stopWithTask=true`（默认）服务直接被停，回调不执行 | manifest 声明 `android:stopWithTask="false"`，回调里 2s 防抖后自检重启，且整段 try/catch（此时进程可能已在半死状态） |
| **force-stop 之后** | 用户「强行停止」后，AlarmManager/广播/JobScheduler **全部失效**，直到用户手动再打开 App | 这是 Android 的明确语义，**不设计任何对抗手段**（自启守护、双进程互拉、native 常驻一律不做）；只在下次启动时提示"上次被系统强制停止，隧道已中断" |

### 8.4 常驻通知内容
`FrpDock · 3 条隧道在线`＋展开后逐条状态（图标：绿/黄/红）、`全部停止` action；点击进 App。不使用 `IMPORTANCE_MIN`（部分 ROM 会折叠成一条灰条且无法恢复）。**不显示流量**（frpc 无该数据，显示「—」或直接省略）。

---

## 9. http2https 与证书

### 9.1 两种落法（UI 里作为一个下拉"TLS 终结位置"）

**方案 A（默认）：frpc 插件 `https2http`**
- 隧道 `type = "https"` + `customDomains` + `plugin{type=https2http, localAddr=127.0.0.1:8080, crtPath, keyPath, enableHTTP2=true}`。
- 依赖：frps 开启 `vhostHTTPSPort`（多数公共 frps 的 443）。frps 只按 SNI 转发，**不碰证书明文**。
- 优势：原生支持 HTTP/2、证书热重载（reload 即生效）、零自研网络代码。
- 证书文件：App 每次启动把选中证书解密写到 `files/frpc/run/certs/`（`0600`），Service 停止时删除。

**方案 B（备选）：App 内 TLS 终结器 + `type = "tcp"`**
- 自研 `SniRouter`：`https://0.0.0.0:8443`（多证书按 SNI 选）→ `http://127.0.0.1:8080`，再让 frpc 以 `type=tcp` 把 8443 透传到某 `remotePort`。
- 适用：私搭 frps 没开 443、或想完全绕开 frps 的 vhost 逻辑。
- 限制：自研只做 **HTTP/1.1 + WebSocket**（ALPN 只声明 `http/1.1`）；要 h2 请走方案 A。理由：Kotlin 侧实现 HTTP/2 服务端性价比太低。
- 同一监听器顺带做 **80→443 301**（本地 8081 极简 responder，或直接由 SniRouter 的明文监听处理）。

### 9.2 证书导入与校验

支持格式：PEM（`cert + chain + key`，可分开文件或多段合一）、PKCS#12（`.p12/.pfx` + 口令）、裸 DER（仅证书，需配对私钥）。

导入即做 5 项校验，任一失败即拒绝并给出**人能看懂的原因**：

| 校验 | 失败提示 |
|---|---|
| 私钥 ↔ 证书公钥匹配（**用 sign/verify 挑战，不比对 SPKI**） | 「这个私钥和证书不是一对」 |
| 有效期（now ∈ [notBefore, notAfter]） | 「证书已于 x 过期 / x 之后才生效」 |
| SAN/CN 覆盖要绑定的域名（支持通配） | 「证书只覆盖 a.com，绑不了 b.com」 |
| 链完整性（**手工建链，不用 `CertPathValidator`**） | 「中间证书缺失，浏览器可能不认」 |
| keyUsage/keyAlg 合理（RSA≥2048 / EC P-256） | 「密钥长度过低」 |

两处实现要点（v0.1 写得不够，会直接做错）：
- **公钥匹配不能比 SPKI**：JCA 无法从 EC 私钥反推公钥，`PrivateKey.getEncoded()` 对 EC 返回 PKCS#8 而证书里是 X.509 SPKI，直接比字节永远不等（或更糟：RSA 能比、EC 静默失效）。做法是 `Signature("SHA256with<alg>")` 用私钥签名一段固定字节，再用证书公钥验签。
- **链完整性不能靠 `CertPathValidator`**：它把"缺中间证书"和"根不在系统信任库"都报成 `NO_TRUST_ANCHOR`，会误杀用户自己的私有 CA。做法是手工按 `issuerDN` 串链，只检查"能否串到某个自签根"，并在 UI 上区分"自签根（用户自己的 CA，可接受）"与"链断了（缺中间证书）"。

存储：私钥以 **AndroidKeystore** 里的 AES-GCM-256 密钥加密后落盘（`certs/<id>.key.enc`，IV 12 字节随机，AAD 绑定 certId），证书链明文存（供展示与导出）；`index.json` 记指纹（SHA-256）、域名、有效期、来源、导入时间。**不做**导出私钥（除非用户显式"导出备份"，且要求二次确认 + 口令加密：PBKDF2-HMAC-SHA256 **210,000** 次 + AES-GCM）。`setUnlockedDeviceRequired` 取 **false**——看门狗可能在锁屏状态下重启 frpc，需要解密证书，设 true 会导致锁屏时隧道静默起不来。
**落盘时序**：`.tmp → fsync → rename → chmod(0600)` **全部完成之后**才调 `reload`；反过来会让 frpc 读到半个文件报 `load cert file failed`，且 reload 失败不会自动回滚。

到期提醒：`WorkManager` 每日检查，`notAfter - 14d` 起推通知（每日最多一次），点进直接跳到换证书页。

### 9.3 与 frps 的兼容矩阵

| frps 配置 | 方案 A（https2http） | 方案 B（自建终结） |
|---|---|---|
| 有 `vhostHTTPSPort`（443） | ✅ 推荐，域名直连 443 | ✅ 也可（tcp 隧道 + 端口） |
| 只有 `vhostHTTPPort` | ❌ | ✅（公网走 `https://域名:remotePort`） |
| 纯 TCP 端口映射 | ❌ | ✅（同上，注意端口是否被防火墙放行） |

导入他人配置时若检测到对端 frps 无 443，UI 直接建议切方案 B，而不是让用户自己撞墙。

---

## 10. 安全与隐私

- **凭据**：`auth.token`、`webServer.password`、证书私钥全部走 Keystore 加密；JSON 里只留 `tokenRef`。
- **日志脱敏**：渲染前对 `token`、`password`、`Authorization`、私钥 PEM 头做替换；导出日志默认打码，需显式勾选"含敏感信息"。
- **管理面只绑 127.0.0.1**：`webServer.addr = 127.0.0.1`，口令随机生成；绝不开 `0.0.0.0`。
- **备份文件**：`zip` 内 `tunnels.json` 已脱敏；可选口令加密（AES-GCM + PBKDF2-HMAC-SHA256 **210,000** 次，与证书备份一致，格式里带 `iter` 字段以便日后升级）。导入备份时校验 schema 版本，未来做迁移。
- **不做**：不做 `--insecure` 类的 TLS 校验关闭选项的默认开启（仅在诊断页给出显式开关并红字警告）；不上传任何配置到远端（无遥测）。

---

## 11. 里程碑（每步都有可验收产物）

| # | 内容 | 验收标准 | 预估 |
|---|---|---|---|
| **M1** | 工程骨架 + 前台服务 + frpc 打包 + 手写配置跑通 + **admin API 端点实测并存基线** | 手机装上后，能把本地 `:8080` 通过任意 frps 暴露；`/api/status` 能读到状态；**响应形状存进 `live/` 基线**；reload 的判定条件实测确定 | 1~1.5 天 |
| **M2** | 四格式导入 + 归一化 + 冲突预检 + 落库 + 派生配置渲染 | 拿一份 0.4x 的 `frpc.ini` 导入，隧道列表、端口、域名全对；再导入一份 toml 不产生重复 | 2 天 |
| **M3** | 多隧道列表（Compose）+ 单条启停 + 状态（**流量显示「—」**，frpc 无此端点）+ 日志页 | 5 条隧道同时在线；单独重启一条不影响其他；日志可按隧道过滤 | 2 天 |
| **M4** | 保活四层 + 退出码分类 + 自启引导页 + 证书到期提醒骨架 | 划掉任务/重启手机/断网恢复三种场景均自动回线 | 1.5~2 天 |
| **M5** | 证书库（PEM/PKCS12）+ 校验 + 方案 A（https2http）+ 方案 B（自研终结器） | 导入 `.pfx` → 外网 `https://域名` 绿锁访问本地 http；切方案 B 也能通 | 2.5 天 |
| **M6** | 导出/备份、诊断页（版本、端点探测、网络、端口占用）、引导页打磨 | 一键导出可还原；诊断页能定位"为什么连不上" | 1.5 天 |

合计 **≈ 10~12 个工作日**（不含你本地出包与真机联调等待）。M1 是关键路径：**先证明 frpc 在手机上能跑、admin API 能读**，再谈 UI。

---

## 12. 风险与未决项

| 风险 | 影响 | 缓解 |
|---|---|---|
| frpc 各版本 admin API 端点不一致 | 状态取不到，退回日志解析（**流量无论如何拿不到**，frpc 没有该端点） | `AdminApiCompat` 探测式适配；M1 先实测并存基线 |
| 厂商 ROM 强制杀进程 | 保活失效（这是行业共性，不是本设计缺陷） | 四层防线 + 引导页 + 明示"需要手动加白" |
| Android 15 FGS 类型限制继续收紧 | 前台服务可能限时 | `specialUse` + 心跳兜底；未来若被封，转 `connectedDevice`/无障碍等需谨慎的方案（不推荐） |
| PKCS#12 算法多样性（老 `.pfx` 用 RC2/3DES） | 解析失败 | 失败时提示"请用 openssl 转 PEM 再导入"，并提供命令行示例 |
| 用户 frps 无 443 | 方案 A 不可用 | 自动建议方案 B，并给端口连通性检测 |
| 本机无 JDK/Android SDK | 交付形式受限 | 当前选择：交付可编译工程源码，由你本地出包 |
| 片段含未知键 + `--strict_config` 默认 true | frpc 直接启动失败（比静默丢字段更糟） | 有 `extra` 时降级 `--strict_config=false` 并在 UI 标注 |
| `includes` 相对路径基准是进程 CWD | 忘了 `directory()` 会零 proxy 静默上线 | `ProcessBuilder.directory(files/frpc)` 硬编码 + 启动后校验 proxy 数量 |

**未决（默认取值见 [design/README.md](design/README.md) 的 D1~D6，不阻塞 M1~M3）**
1. 应用名 / 包名 / 是否要中英双语。
2. 是否内置 `frpc` 二进制（体积 +6~10MB）还是首次启动下载并校验。
3. 隔离模式是否需要放在首版（增加 UI 与端口管理复杂度）。
4. ~~是否需要"导入 SakuraFrp 客户端配置"作为专门预设~~ → **已否决**：它导出的就是标准 frpc 配置，通用管线已覆盖。
5. 平板双栏（≥600dp）是否进首版。

---

## 附 A：v0.1 → v0.2 修正清单

团队分册细化（[docs/design/](design/README.md)）证伪或修正了 v0.1 的以下内容，本文已全部回写：

| # | v0.1 的说法 | v0.2 的修正 | 来源 |
|---|---|---|---|
| 1 | ini 与 toml 并列，四格式对等 | ini 自 0.52 已弃用、未来移除；ini 只作**单向只读**兼容层，渲染一律 toml | 01 |
| 2 | 冲突只在同 profile 内判定 | 域名 / proxyName / remotePort 由 **frps 服务器**保证唯一，必须按 `serverAddr` **全局**判定 | 01 |
| 3 | 未提 proxy 级 `enabled` | 补 `enabled *bool`（0.6x），与"App 停用（片段改名）"是两种状态 | 01 |
| 4 | 流量读 frpc `/api/proxy/<name>/traffic` | **该端点不存在**（traffic 在 frps `/api/v2/proxies/{name}/traffic`）→ 不做流量统计，UI 显示「—」 | 02 |
| 5 | 未提 `includes` 的路径基准 | 相对路径基准是 **frpc 进程 CWD** → 必须 `ProcessBuilder.directory(files/frpc)`，否则零 proxy 静默上线 | 02 |
| 6 | 未提 `--strict_config` | 0.72 默认 true，含未知键直接启动失败 → 有 `extra` 时降级 false 并 UI 标注。**实测：它是命令行开关，写进 toml 无效** | 02 |
| 7 | 私钥↔证书比对 SPKI | JCA 无法从 EC 私钥反推公钥，SPKI 比对会**静默失效** → 改 sign/verify 挑战 | 04 |
| 8 | 链完整性用 `CertPathValidator` | 它无法区分"缺中间证书"与"根不受信"，会误杀私有 CA → 手工按 issuerDN 串链 | 04 |
| 9 | 用户可运行时替换 `files/frpc/custom/frpc` | Android 10+ **禁止 exec 应用主目录**（SELinux `execute`，chmod 无效）→ 改**构建期替换** | 06 |
| 10 | 网络变化用 `CONNECTIVITY_CHANGE` 广播 | API 26+ **不能** manifest 注册 → 改 `registerDefaultNetworkCallback` | 03 |
| 11 | 未提 FGS subtype property | Android 14+ 需 `<property PROPERTY_SPECIAL_USE_FGS_SUBTYPE>`，否则不合规 | 03 |
| 12 | 未明确 force-stop 后的行为 | force-stop 后所有唤醒机制失效，**不设计任何对抗手段**，只提示"上次被强制停止" | 03 |

---

## 附 B：与 SakuraLauncher 的差异对照

| 维度 | SakuraLauncher（已逆向确认） | 本设计 |
|---|---|---|
| 控制面 | App ↔ 自研 Go daemon，gRPC over UDS，16 个 RPC | App ↔ frpc admin API（HTTP/127.0.0.1），无自研 daemon |
| 配置来源 | 萨卡账号下发的隧道（`updateTunnel/streamTunnels`） | 用户导入的任意 frpc 配置 + 手动编辑 |
| 隧道引擎 | 打包的 `libfrpc.so`（UPX 壳） | 官方 `frpc` 静态二进制，改名 `libfrpc.so` |
| 证书 | 未涉及 | 证书库 + https2http 插件 / 自研 SNI 终结器 |
| 保活 | 前台服务 + 三把锁 + BootReceiver | 四层防线 + 看门狗 + Doze 心跳 |
| 代码量级（估） | 3 dex ≈ 23MB，310 个 launcher 类 | 主工程约 60~80 个类（不含 Compose 生成的） |

---

## 附 C：已实测的事实（基线文件在 `.bootstrap/live/`）

以下结论不是文档推测，是 2026-12-01 用本机 `frps.exe` + `frpc.exe` 0.72.0 实跑得到的，
原始响应见 `frp-dock/.bootstrap/live/api-shapes.json` 与 `frpc-cli.json`。

| 项 | 实测结论 |
|---|---|
| `/api/status` | `{type:[{name,type,status,err,local_addr,plugin,remote_addr}]}`；plugin 型代理 `local_addr` 为空串 |
| `/api/config` | 回吐**原始配置文件全文**，token 明文 |
| `/api/reload` | 仅 GET；成功 200 + 空 body；失败 400 + `{"Code":400,"Msg":...}`；POST → 405；**失败后旧配置继续跑** |
| `/api/proxy/<n>/traffic` | **404**，端点不存在 |
| 认证 | 配了 `webServer.user/password` → 401 + 纯文本 `Unauthorized` |
| `--strict-config` | 默认 true；**命令行开关**，写进 toml 无效 |
| `frpc verify -c` | **离线**校验，exit 0/1 + 精确错误文本，可作渲染后 pre-flight |
| `frpc reload -c` | 成功 `reload success` / exit 0；失败 `api status code [400]` / exit 1 |
| `includes` 基准 | 进程 CWD（非配置文件目录） |
| proxy `enabled=false` | 合法字段，verify 通过 |
| 公共参数热改 | **不支持**：`reload` 只重读代理。换服务器（serverAddr/token/tls/tcpMux）必须换 frpc 进程 |
| `includes` + 多 profile | includes 按目录 glob，**别的服务器的片段必须删掉**，否则会被加载到当前连接上 |
