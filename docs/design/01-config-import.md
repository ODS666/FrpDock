# 01 · 配置导入子系统详细设计

> 本文是 `docs/DESIGN.md` **第 6 节的展开**，面向实现者。术语、数据模型、派生文件布局严格沿用 v0.1 与共享契约（不得改动）。
> 一切 frp 语义以 <https://gofrp.org> 官方文档为准；关键依据：客户端配置 / 代理配置 / 通用配置 / 客户端插件 / 配置文件（v0.52 起支持 TOML/YAML/JSON，INI 已弃用，`frpc verify` 严格模式默认开启）。
> 交付形态：可编译工程源码。本机无 JDK/SDK，文中不能"跑一下验证"的项标 **【待实测】** 并给验证方法。

本文覆盖管线：**来源获取 → 嗅探 → 解析 → 归一化 → 冲突检测 → 预览决策 → 提交渲染**。每节按 **决策 → 理由 → 失败模式** 写。

## 1. 管线总览与职责边界

```
ImportSource ─► SourceLoader ─► (text, SourceMeta, bytes, sha256)
   ─► ConfigSniffer.score() ─► SniffResult(format, score, runnerUp, ambiguous)
   ─► ConfigParser.parse() ─► ParsedDocument(common: NodeTree, proxies: [NodeTree], rawText, format)
   ─► Normalizer.normalize() ─► NormalizedConfig(profiles[], tunnels[], diagnostics[])
   ─► ConflictDetector.check() ─► [Conflict]
   ─► ImportService.preview() ─► ImportPreview(JSON 契约见 §7)
   ─► 用户 decisions ─► ImportService.commit() ─► 原子写 tunnels.json + ConfigRenderer → reload
```

- **决策**：解析层只产出 **带类型的通用树 NodeTree**（不是强类型 data class），归一化层才做字段映射。
- **理由**：未知键必须原样透传（DESIGN §6.1 规则 1）；强类型 `@Serializable` 一旦 `ignoreUnknownKeys=true` 就会把未知键**丢掉**，直接破坏透传。树形保真 + 二次映射是唯一能同时满足"已知字段强类型化、未知字段无损"的结构。
- **失败模式**：如果在解析层就强转 `TunnelSpec`，任何 frpc 新字段（如 0.6x 的 `annotations` / `loadBalancer` / `virtualNet`）都会在导入时静默丢失；后续 reload 生成的 toml 与用户原文件行为不一致，且难排查。

## 2. 嗅探算法（扩展名 / 首字符 / 结构特征 / 解析成功率 打分）

### 2.1 数据结构

```kotlin
data class SniffResult(
  val format: ConfigFormat,      // INI | TOML | JSON | YAML
  val score: Int,                // 归一化 0..100
  val runnerUp: ConfigFormat?, val runnerUpScore: Int,
  val ambiguous: Boolean,        // 需用户确认
  val userChosen: Boolean        // 来自哈希记忆或手选
)
```

### 2.2 打分表（各路信号加权求和，最高者胜）

| 信号（原文特征） | INI | TOML | JSON | YAML |
|---|--:|--:|--:|--:|
| 文件名扩展名 `.ini` | **+40** | 0 | 0 | 0 |
| `.toml` | 0 | **+40** | 0 | 0 |
| `.json` | 0 | 0 | **+40** | 0 |
| `.yaml` / `.yml` | 0 | 0 | 0 | **+40** |
| 首个非空白字符为 `{` | 0 | 0 | **+30** | 0 |
| 首个非空白字符为 `[`（行首） | +12 | +12 | 0 | 0 |
| 存在整行 `[common]` | **+35** | 0 | 0 | 0 |
| 存在整行 `[[proxies]]` / `[[proxies.xxx]]` | 0 | **+35** | 0 | 0 |
| 出现 `server_addr` / `server_port`（下划线键） | **+20** | 0 | 0 | 0 |
| 出现 `serverAddr` / `serverPort`（驼峰键） | 0 | **+18** | 0 | 0 |
| 出现带引号 `"key":` 或 `"key" :`（JSON 字符串键） | 0 | 0 | **+22** | 0 |
| `key = value` 行占多数且无 `{}` | **+8** | **+10** | 0 | 0 |
| `key: value`（冒号后空格）行占多数 | 0 | 0 | 0 | **+18** |
| 存在 `- ` 缩进列表项（2 空格缩进 + `- `） | 0 | 0 | 0 | **+16** |
| 存在 `#` 注释且无 `[section]` | +4 | +4 | 0 | **+8** |
| 每个候选解析器 `parse()` 成功度（0.0–1.0）× **40** | ×40 | ×40 | ×40 | ×40 |

> 解析成功度：解析器不抛异常且能抽出 ≥1 个"可识别锚点"（INI：≥1 个非 common 段；TOML/JSON/YAML：存在 `proxies` 数组或 `serverAddr` 键）记 1.0；仅语法通过但抽不出锚点记 0.5；抛异常记 0。

### 2.3 判定阈值与兜底

- **决策**：`top >= 60` 且 `top - second >= 15` → 直接采用 `top`；否则标记 `ambiguous=true`。
- **兜底（都失败，top < 50，或四路解析全抛异常）**：弹"无法自动识别格式"面板，列出四种格式让用户手选；用户选中后**立即用该格式 parse，成功才允许继续**，并写入 `formatHintStore[sha256(text)] = format`（DataStore，key 用文件内容 SHA-256）。下次导入同一文件（内容哈希一致）直接命中，跳过嗅探。
  - 哈希而非路径：同一份内容可能从剪贴板/URL/SAF 多处来，路径不稳定；内容哈希稳定且能识别"同一文件改了内容"（哈希变化则重新嗅探）。
- **理由**：分值权重让"单一强信号"（扩展名 / `[common]` / `[[proxies]]` / `{`）能独立定案，而模糊输入（无扩展名的纯 `key=value`）靠解析成功度决胜；哈希记忆避免用户重复在同一文件上做同样选择。
- **失败模式**：
  - 扩展名撒谎（`.txt` 里其实是 toml）→ 扩展名只 +40，不足以单独过 60 阈值，必须配合解析成功度，不会盲信扩展名。
  - INI 与 TOML 都用 `[section]`：靠 `[common]`（ini 专属 +35）与 `[[proxies]]`（toml 专属 +35）区分；若两信号都没有（畸形文件），落入 `ambiguous` 手选，不猜。
  - 超大文件先被 §10 的 1MB 上限截断，嗅探只看前 64KB（足够判定），避免全量正则。

## 3. 四格式解析器选型

| 格式 | 方案 | 理由 |
|---|---|---|
| **INI** | **手写状态机**（唯一自研） | 0.4x 已被官方弃用，任何第三方 ini 库的注释/重复段语义都不可控；且需精确复刻"段→proxy、`[common]`→全局"的 frp 约定。手写代码量小（~150 行）、行为可测。 |
| **JSON** | `kotlinx.serialization.json` → `JsonElement` 树 | 官方库、无反射、天然保留未知键（`JsonObject` 就是 Map）。 |
| **TOML** | `4koma`（纯 Kotlin，`TomlTable` 树）或 `ktoml` | 需要**树 + 类型保真（int/float/bool/string/array/datetime）**；kotlinx 的 TOML 生态不成熟，不要用其序列化器（会丢未知键）。4koma 无 kotlinx 依赖、输出可回写。 |
| **YAML** | `SnakeYAML Engine`（load 为 `Map`/`List`） | frp YAML 支持**锚点与 `<<` 合并、点前缀锚点字段**（如 `.common: &common`），需成熟解析器；kaml（kotlinx）不暴露树且合并语义弱。SnakeYAML 能正确处理 anchor/merge。 |

- **决策**：解析产物统一转成自研 `NodeTree`（`NodeScalar(kind, text)` / `NodeArray` / `NodeTable(LinkedHashMap 保序)`），四种格式最终都落到同一棵树，Normalizer 只面对 NodeTree。
- **理由**：四种格式的"已知字段"映射逻辑完全相同；把差异关在 parser 内，Normalizer 写一份。`LinkedHashMap` 保序是为了渲染回写时**键顺序稳定**（diff 友好）。
- **未知键保留方案**：不做"捕获未知字段的自定义 Serializer"（脆弱、需为每个 frp 结构手写 serializer）。改为 **两遍法**：① Normalizer 用已知键清单从 NodeTree 摘取强类型字段；② 未被摘取的子树原样留在 `extra`/`raw`（NodeTree 片段），渲染时按下标顺序回填。**类型保真**由 NodeTree 的 `kind`（Int/Float/Bool/String/Array/Table）保证。

### 3.1 INI 手写状态机（必须实现的语义）

状态：`LINE_START → (SECTION | KEY) → VALUE → (CONTINUATION?) → LINE_END`。

```
逐行（先做：去 BOM → CRLF→LF → 行尾空白裁剪）：
 LINE_START:
   - 空行 / 首字符 '#' 或 ';'  →  整行注释，跳过
   - 首字符 '[' → 读段名到 ']'；段名 trim；重复段 → 合并到已有 NodeTable（后者键覆盖，记 warning）
   - 否则 → 进入 KEY：在**第一个 '='** 处切分（键名含 '.' 也允许，如 plugin_crt_path）
       键名 trim、值 trim
 VALUE:
   - 值内联注释：仅当 '#'/';' 前**有空白且其后有空白**时视为注释截断（保守策略，见下"失败模式"）
   - 行尾为 '\' → 续行：读下一行拼接（frp 不要求，容错用）
   - 布尔/数字保持字符串存储（ValueKind=String，归一化时再解析），保留原字面量
 段名 'common' → common 表；其余段名 → proxies[name]
```

- **决策**：行内注释只在"空白包围"时截断；重复段合并（后者覆盖）。
- **理由**：go-ini 默认**只支持整行注释**，行内注释非默认行为；frp 老配置几乎不用行内注释。保守策略避免把 `password=ab#cd` 里的 `#` 误当注释截断成 `ab`（那会悄悄改掉 token/密码，属高危）。
- **失败模式**：若某老配置确实用行内注释，值会带上 `#...`，表现为 token 错误；缓解：解析后对含 ` #` 的值给 warning「疑似行内注释被保留，请核对」，并提供"按 go-ini 严格语义重解析"开关。**【待实测】**：用 0.61 `frpc verify -c` 验证带行内注释的 ini 是否被接受。

## 4. 全字段映射表（frpc 键 → 内部模型）

> 左列给 **0.4x ini 键名** 与 **0.52+ toml/yaml/json 键名**；括号内为内部字段。层级以 0.52+ 为准。

### 4.1 `[common]` 段 → `ServerProfile`

| 0.4x (ini, `[common]`) | 0.52+ (toml) | 内部字段 |
|---|---|---|
| `server_addr` | `serverAddr` | `profile.serverAddr` |
| `server_port` | `serverPort`（默认 7000） | `profile.serverPort` |
| `token` | `auth.token` | `profile.auth.token`（明文仅入 Keystore，模型存 `tokenRef`） |
| `user` | `user` | `profile.user`（0.6x：代理名自动变 `{user}.{proxyName}`） |
| `protocol` | `transport.protocol`（tcp/kcp/quic/websocket/wss） | `profile.transport.protocol` |
| `tls_enable` | `transport.tls.enable` | `profile.transport.tls.enable` |
| —（0.4x 无） | `transport.tls.disableCustomTLSFirstByte`（默认 true） | `profile.transport.tls.disableCustomTLSFirstByte` |
| `tls_cert_file` | `transport.tls.certFile` | `profile.transport.tls.certFile`（**禁透传**，见 §5） |
| `tls_key_file` | `transport.tls.keyFile` | 同上（禁透传） |
| `tls_trusted_ca_file` | `transport.tls.trustedCaFile` | 同上（禁透传） |
| `tcp_mux` | `transport.tcpMux`（默认 true） | `profile.transport.tcpMux` |
| `pool_count` | `transport.poolCount` | `profile.transport.poolCount` |
| `heartbeat_interval` | `transport.heartbeatInterval` | `profile.transport.heartbeatInterval` |
| `heartbeat_timeout` | `transport.heartbeatTimeout` | `profile.transport.heartbeatTimeout` |
| `dns_server` | `dnsServer` | `profile.dnsServer` |
| `login_fail_exit` | `loginFailExit`（默认 true） | `profile.loginFailExit`（**渲染时强制 false**，见 DESIGN §7.2） |
| `log_file` | `log.to`（`console`=标准输出/路径） | `profile.raw.log.to` |
| `log_level` | `log.level`（trace..error） | `profile.raw.log.level` |
| `log_max_days` | `log.maxDays` | `profile.raw.log.maxDays` |
| `admin_addr` | `webServer.addr` | `profile.webServer.addr` |
| `admin_port` | `webServer.port` | `profile.webServer.port` |
| `admin_user` | `webServer.user` | `profile.webServer.user` |
| `admin_pwd` | `webServer.password` | `profile.webServer.password`（入 Keystore，随机重置） |
| —（0.4x 无） | `start`（[]string，仅启用部分代理） | `profile.raw.start`（**语义保留**，见 §5） |
| —（0.4x 无） | `metadatas`（map[string]string） | `profile.raw.metadatas` |
| —（0.4x 无） | `udpPacketSize` / `featureGates` / `natHoleStunServer` / `virtualNet` | `profile.raw.*` |
| —（0.4x 无） | `includes` | **禁透传**（由本 App 接管，见 §5） |
| —（0.4x 无） | `store.path` | **禁透传**（本 App 不需要 frpc 运行时动态管理） |

### 4.2 代理段（ini `[name]` / toml `[[proxies]]`）→ `TunnelSpec`

| 0.4x (ini) | 0.52+ (toml) | 内部字段 |
|---|---|---|
| 段名 `[blog]` | `name` | `tunnel.proxyName`（INI 段名即 proxyName，注意 `{user}.` 前缀语义） |
| `type` | `type`（tcp/udp/http/https/tcpmux/stcp/xtcp/sudp） | `tunnel.type` |
| —（0.4x 无） | `enabled`（\*bool，默认 true） | `tunnel.enabled`（`false` → 渲染为 `.toml.disabled`） |
| `local_ip` | `localIP`（默认 127.0.0.1） | `tunnel.local.ip` |
| `local_port` | `localPort` | `tunnel.local.port` |
| `remote_port` | `remotePort` | `tunnel.remote.remotePort` |
| `custom_domain` / `custom_domains`（逗号分隔） | `customDomains`（[]string） | `tunnel.remote.customDomains` |
| `subdomain` | `subdomain` | `tunnel.remote.subdomain` |
| `use_encryption` | `transport.useEncryption` | `tunnel.transport.useEncryption` |
| `use_compression` | `transport.useCompression` | `tunnel.transport.useCompression` |
| `bandwidth_limit`（如 `1MB`） | `transport.bandwidthLimit`（string） | `tunnel.transport.bandwidthLimit` |
| —（0.4x 无） | `transport.proxyProtocolVersion` | `tunnel.extra` 或强类型 `transport.proxyProtocolVersion` |
| `group` / `group_key` | `loadBalancer.group` / `loadBalancer.groupKey` | `tunnel.extra.loadBalancer`（**结构变了**，见 §5 冲突） |
| `secret_key` | `secretKey`（stcp/xtcp/sudp） | `tunnel.extra.secretKey` |
| `multiplexer` | `multiplexer`（tcpmux，仅 httpconnect） | `tunnel.extra.multiplexer` |
| —（0.4x 无） | `annotations` / `metadatas`（proxy 级） | `tunnel.extra.*` |
| `health_check_type` | `healthCheck.type`（tcp/http） | `tunnel.healthCheck.type` |
| `health_check_timeout_s` | `healthCheck.timeoutSeconds`（默认 3） | `tunnel.healthCheck.timeoutSeconds` |
| `health_check_max_failed` | `healthCheck.maxFailed`（默认 1） | `tunnel.healthCheck.maxFailed` |
| `health_check_interval_s` | `healthCheck.intervalSeconds`（默认 10） | `tunnel.healthCheck.intervalSeconds` |
| `health_check_url`（完整 URL） | `healthCheck.path`（仅路径部分） | `tunnel.healthCheck.path`（**需截取 path**，见 §5） |

### 4.3 `plugin` 与 `plugin_*` → `tunnel.plugin`

0.4x 把一个扁平 `plugin=<type>` + `plugin_*` 键展开；0.52+ 是 `plugin = { type=..., ... }` 子表。字段集随插件类型不同（**关键：不能一刀切**）：

| 0.4x ini 键 | 0.52+ 键（`plugin.*`） | 适用插件类型 |
|---|---|---|
| `plugin`（值） | `plugin.type` | 全部 |
| `plugin_local_addr` | `plugin.localAddr` | http_proxy / socks5 / http2https / https2http / https2https / tls2raw |
| `plugin_crt_path` | `plugin.crtPath` | **仅** https2http / https2https / tls2raw |
| `plugin_key_path` | `plugin.keyPath` | **仅** https2http / https2https / tls2raw |
| `plugin_enable_http2` | `plugin.enableHTTP2` | **仅** https2http / https2https |
| `plugin_host_header_rewrite` | `plugin.hostHeaderRewrite` | http2https / https2http / https2https |
| `plugin_http_user` / `plugin_http_passwd` | `plugin.httpUser` / `plugin.httpPassword` | http_proxy / static_file |
| `plugin_socks5_username` / `plugin_socks5_password` | `plugin.username` / `plugin.password` | socks5 |
| `plugin_static_file_path` | `plugin.localPath` | static_file（**禁透传**，见 §5） |
| `plugin_static_file_strip_prefix` | `plugin.stripPrefix` | static_file |
| `plugin_unix_path` | `plugin.unixPath` | unix_domain_socket |

> **语义锚点**（与 DESIGN §2 对齐）：用户"给自己的 http 服务套我的证书"= 插件 `https2http`（外网 HTTPS 进、本地 HTTP 出、证书在 frpc）。`http2https` 是反方向（外网 HTTP 进、本地 HTTPS 出），**它没有 `crtPath/keyPath`**。

## 5. 未知键透传（`extra` / `raw`）

### 5.1 存储形状

```kotlin
// ServerProfile / TunnelSpec 各带一棵"未识别子树"，按原始位置分桶：
profile.raw  : Map<String, NodeTree>   // [common] 里未识别的键（含 log 子表里未识别项）
tunnel.extra : Map<String, NodeTree>   // 本 proxy 未识别的键（含 plugin 子表里未识别项）
// NodeTree 保序（LinkedHashMap）+ 带 ValueKind，保证重渲染时可还原 int/float/bool/string/array/table
```

### 5.2 渲染回写规则

- **顺序**：先写**已知字段**（按 §4 表的固定顺序），再把 `extra`/`raw` 里的未知键**按原文件出现顺序追加**在末尾；`plugin` 子表内同理（已知 plugin 键在前，未知 plugin 键在后）。TOML/JSON 语义上键序无关，但稳定顺序让派生文件 diff 干净。
- **位置**：proxy 级未知键写进对应 `[[proxies]]` 表体；嵌套子表（如未知的 `foo.bar`）按点号还原为 `[proxies.foo]` 子表或 inline table。common 级未知键写进主配置顶层。
- **类型保真**：`NodeScalar.kind` 决定输出——`Int` → 裸数字 `6000`；`Bool` → `true/false`；`String` → 引号 `"6000"`；`Array`/`Table` 递归。**INI→TOML 的类型推断退化**：INI 一切皆字符串，若一个未知键在 INI 里是 `"6000"`、渲染到 TOML，默认按**字符串**输出（保守，不猜数字），并在预览里标 warning「键 X 源自 INI，已按字符串保留；若 frpc 期望数字请手工改正」。

### 5.3 禁止透传的键（黑名单，导入时剔除并提示）

| 键 | 原因 | 处置 |
|---|---|---|
| `includes`（common） | 若透传，frpc 会去加载任意路径文件，绕过本 App 的片段管理，且指向 Android 上不存在的绝对路径 | 丢弃，warning「已接管 includes」 |
| `store.path`（common） | frpc 运行时动态管理代理，与本 App 的"唯一真相 tunnels.json"冲突 | 丢弃 |
| `transport.tls.certFile/keyFile/trustedCaFile` | 绝对路径，Android 沙箱不可读；且属 frps↔frpc mTLS 凭据 | 丢弃，提示"如需 mTLS 请在证书库导入" |
| `log.to`（绝对路径） | 指向宿主机路径 | 强制改写为 `console` |
| `webServer.assetsDir` | 指向宿主机磁盘 | 丢弃 |
| `plugin_crt_path/key_path`（https2http 等） | 指向宿主机证书绝对路径 | **不改写原路径**，改为"检测到证书引用 → 提示导入证书库 → 重定向到 `files/frpc/run/certs/`"；用户拒绝导入则该 proxy 标 blocking |
| `plugin_static_file_path`（static_file） | 绝对路径，Android 不可读 | 丢弃 plugin 或标 blocking，提示手动指定可读目录 |
| 任何值含 `{{ .Envs.* }}` 模板 | 需环境变量渲染，无法在导入期求值 | 保留原文 + blocking 提示"需手填该值" |

- **决策**：黑名单键一律**在解析后、预览前剔除**，并把"剔除了什么"作为 warning 呈现；用户可在预览里看到 `extraKeys` 与 `droppedKeys`。
- **理由**：这些键的共同点是"本 App 无法正确承载的绝对路径 / 会被 frpc 二次解释的外部引用"；透传它们等于把宿主机配置语义硬搬到手机，必然产生"配置写了但跑不起来"的静默故障。宁可显式剔除+告警，也不留一个看不见的雷。
- **失败模式**：frpc **严格模式默认开启**（官方 configure 页），若把一个 frpc 真不认识的键透传回去，`reload`/`verify` 会报 `unknown field` 而整份配置加载失败 → **一条坏键拖垮全部隧道**。因此提交前必须跑一次 §9 的自检（渲染 → `frpc verify`），失败则回滚并给出 `IMP503`。**【待实测】**：确认 0.61 对未知字段是否确为硬错误（决定是否需要在极端情况下对未知键启用 `--strict-config=false` 兜底，但默认不启用）。

## 6. 冲突检测与决策引擎

### 6.1 冲突矩阵

| 冲突类型 | 检测方法 | 严重度 | 默认决策 | 允许决策 |
|---|---|---|---|---|
| `PROXY_NAME_DUP` | 同 `profileId` 下 proxyName 归一化（去 `{user}.` 前缀、大小写敏感）后相等 | 警告 | SKIP | OVERWRITE / SKIP / RENAME(`name_2`) |
| `PROXY_NAME_DUP_IN_BATCH` | 本批内部两条 proxy 同名 | 警告 | RENAME（后者自动改名） | 手工改 |
| `DOMAIN_DUP` | `customDomains` 集合求交，**跨全部 profile / 全部 serverAddr 全局判**（frps 的 vhost 域名是服务器级唯一） | **阻塞** | 无（必须人工） | OVERWRITE / SKIP / RENAME（域名不能 RENAME，只能换域名或覆盖） |
| `REMOTE_PORT_DUP` | 同 `serverAddr` 下 `remotePort` 相等（**跨 profile 同 serverAddr 也算**，frps 端口是服务器级） | **阻塞** | 无 | 换端口（给空闲建议）/ OVERWRITE / SKIP |
| `LOCAL_PORT_DOWN` | `connect localIP:localPort` 300ms 超时 | 警告 | 保留（ADD） | 忽略 |
| `PROFILE_SPLIT` | 同一文件出现多个 `serverAddr`，或同 `serverAddr` 但 token/protocol 不同 | 信息 | 自动拆多个 `ServerProfile` | 强制合并（同 serverAddr+auth 才允许） |
| `VERSION_MISMATCH` | ini 风格文件里出现仅 0.52+ 存在的键（`transport.*`/`metadatas`/`loadBalancer`），或反之 | 警告 | 提示升级/降级 | 继续（尽力映射） |
| `CERT_REF_UNRESOLVED` | plugin 引用 crtPath/keyPath 但用户拒绝导入证书 | **阻塞** | 无 | 导入证书 / 跳过该 proxy |
| `FIELD_SEMANTIC_CONFLICT` | 同一 proxy 同时给 `remotePort` 与 `customDomains`（类型冲突，如 tcp 有域名） | 警告 | 按 type 保留合法者 | 手改 |
| `DUPLICATE_IMPORT` | 源 `sha256` 命中历史导入且目标隧道未改 | 信息 | 全 SKIP（幂等） | 强制覆盖 |

### 6.2 "阻塞冲突" vs "警告冲突"的边界

- **阻塞（blocking）**：不解决就会让 **frps 拒绝加载 / 静默遮蔽已有隧道 / 流量错误路由** 的问题——即"数据正确性 / 可达性"问题（域名抢占、端口占用、证书未决）。阻塞冲突存在时**禁用"全部应用"**；用户必须逐条选定合法决策（OVERWRITE/SKIP/RENAME/换端口）后才能提交。**不允许"我知道，仍然原样导入"**——因为原样写入的配置 frps 会拒，reload 失败会把**现有全部隧道一起拖下线**，代价远大于阻止。
- **警告（warning）**：本地环境问题或风格问题（本地端口没监听、版本提示、INI 类型退化、行内注释疑似）。用户可**自由忽略并继续**，因为不写入会让 frps 拒绝的内容。
- **理由**：把"会让服务器拒配置"和"只是本机可能没起服务"分开——前者必须硬拦，后者拦了就是爹味。这条边界直接对应"提交后 reload 若失败会连坐全部隧道"的工程现实。

### 6.3 决策引擎伪代码

```kotlin
fun check(incoming: List<TunnelSpec>, batchProfiles: List<ServerProfile>,
          existing: List<TunnelSpec>, existingProfiles: List<ServerProfile>): List<Conflict> {
    val out = mutableListOf<Conflict>()

    // 1) profile 归并 / 拆分
    for (g in incoming.groupBy { it.profileId }) {
        val p = batchProfiles.first { it.id == g.key }
        if (existingProfiles.any { it.serverAddr == p.serverAddr && it.auth != p.auth })
            out += Conflict(PROFILE_SPLIT, INFO, suggest = "拆为独立 profile")
    }

    // 2) proxyName（同 profile）
    for (t in incoming) {
        existing.firstOrNull { it.profileId == t.profileId && norm(it.proxyName) == norm(t.proxyName) }
            ?.let { out += Conflict(PROXY_NAME_DUP, WARN, target = t.id, default = SKIP,
                                    allowed = listOf(OVERWRITE, SKIP, RENAME)) }
    }
    // 2b) 批内同名
    incoming.groupBy { norm(it.proxyName) }.values.filter { it.size > 1 }.forEach { dup ->
        dup.drop(1).forEach { out += Conflict(PROXY_NAME_DUP_IN_BATCH, WARN, target = it.id, default = RENAME) }
    }

    // 3) 域名全局交集
    val owner = HashMap<String, String>()               // domain -> tunnelId
    existing.forEach { t -> t.remote.customDomains.forEach { owner[it.lowercase()] = t.id } }
    for (t in incoming) for (d in t.remote.customDomains) {
        val k = d.lowercase()
        if (owner.containsKey(k) && owner[k] != t.id)
            out += Conflict(DOMAIN_DUP, BLOCK, target = t.id, existing = owner[k],
                            msg = "域名 $d 已被隧道 ${owner[k]} 占用")
        owner[k] = t.id                                  // 批内也登记，后续同域即为批内冲突
    }

    // 4) remotePort（同 serverAddr 全局）
    val portOwner = HashMap<Pair<String,Int>, String>()
    existing.forEach { t -> t.remote.remotePort?.let { portOwner[serverAddrOf(t) to it] = t.id } }
    for (t in incoming) t.remote.remotePort?.let { rp ->
        val key = serverAddrOf(t) to rp
        if (portOwner.containsKey(key) && portOwner[key] != t.id)
            out += Conflict(REMOTE_PORT_DUP, BLOCK, target = t.id, existing = portOwner[key],
                            msg = "远端端口 $rp 已被占用", suggestPort = nextFreePort(...))
        portOwner[key] = t.id
    }

    // 5) 本地端口探测（异步批量，300ms 超时）
    incoming.forEach { t -> if (!probe(t.local)) out += Conflict(LOCAL_PORT_DOWN, WARN, target = t.id) }

    // 6) 版本嗅探 / 字段语义
    if (doc.format == INI && hasTomlOnlyKeys(doc)) out += Conflict(VERSION_MISMATCH, WARN)
    incoming.forEach { if (illegalCombo(it)) out += Conflict(FIELD_SEMANTIC_CONFLICT, WARN, target = it.id) }

    // 7) 排序：BLOCK 在前，再按 order
    return out.sortedWith(compareByDescending<Conflict> { it.severity }.thenBy { it.order })
}

fun applyable(conflicts: List<Conflict>, decisions: Map<String, Decision>): Boolean =
    conflicts.none { it.severity == BLOCK && decisions[it.target] !in it.allowed }
```

- **决策**：检测 → 排序（阻塞优先）→ 赋默认决策 → 用 `applyable()` 判定底部按钮可用性。
- **理由**：把"检测"做成纯函数（不依赖 UI），便于单测覆盖 15+ 边界；阻塞判定收敛到 `applyable` 一处，UI 只看一个布尔。
- **失败模式**：`REMOTE_PORT_DUP` 若只按 profile 判（DESIGN 原文写法），跨 profile 同 serverAddr 的端口冲突会漏检 → 提交后 frps 报 `port already used`，reload 失败连坐。本文按 **serverAddr 全局** 修正（见 §12）。

## 7. `ImportPreview` JSON 契约

```json
{
  "previewId": "pv_20261201_7f3a",
  "generatedAt": "2026-12-01T16:20:00+08:00",
  "source": {
    "kind": "file",                       // file | clipboard | url | qr | text
    "fileName": "frpc.ini",
    "ref": "content://com.android.providers.downloads/1234",
    "bytes": 2048,
    "sha256": "9f2c...e1",
    "truncated": false
  },
  "format": "ini",
  "sniff": { "format": "ini", "score": 92, "runnerUp": "toml", "runnerUpScore": 30,
             "ambiguous": false, "userChosen": false },
  "profiles": [{
    "draftId": "pd1", "action": "ADD", "matchProfileId": null, "name": "家里 NAS",
    "serverAddr": "frps.example.com", "serverPort": 7000,
    "authMethod": "token", "tokenPresent": true, "tokenRef": "keystore:p_new",
    "transport": { "protocol": "tcp", "tls": true, "tcpMux": true, "poolCount": 0 },
    "rawKeys": ["heartbeatInterval"], "droppedKeys": ["includes"]
  }],
  "tunnels": [{
    "draftId": "td1", "action": "ADD", "matchTunnelId": null, "profileDraftId": "pd1",
    "proxyName": "blog", "type": "https", "local": { "ip": "127.0.0.1", "port": 8080 },
    "remote": { "customDomains": ["blog.example.com"], "remotePort": null, "subdomain": null },
    "transport": { "useEncryption": false, "useCompression": false, "bandwidthLimit": null },
    "plugin": { "type": "https2http", "localAddr": "127.0.0.1:8080", "certRef": "c_blog",
                "crtPathRewritten": true, "enableHTTP2": true },
    "extraKeys": ["annotations"], "droppedKeys": [], "warnings": ["IMW204"]
  }],
  "conflicts": [{
    "id": "c1", "kind": "DOMAIN_DUP", "severity": "blocking",
    "targetDraftId": "td1", "existingTunnelId": "t_web",
    "message": "域名 blog.example.com 已被隧道 t_web 占用",
    "defaultDecision": null, "allowedDecisions": ["OVERWRITE", "SKIP"]
  }],
  "warnings": [ { "code": "IMW204", "draftId": "td1",
                  "text": "本地端口 8080 无监听，隧道可能连不上本地服务" } ],
  "summary": { "add": 1, "overwrite": 0, "skip": 0, "rename": 0,
               "blocking": 1, "warnings": 1, "applyable": false },
  "decisions": {}                          // draftId -> Decision，用户交互后回填
}
```

字段说明：

| 字段 | 说明 |
|---|---|
| `previewId` | 一次预览的稳定 ID，commit 时回传做幂等校验 |
| `source.kind` | 五类来源；`ref` 对 file 是 SAF URI、url 是原 URL、text/clipboard 是 `sha256:`、qr 是解码出的 URL |
| `source.truncated` | 是否被 1MB 上限截断（截断则 `applyable=false`，见 `IMP103`） |
| `format` / `sniff` | 嗅探结论与次选，`ambiguous=true` 时 UI 弹格式确认 |
| `profiles[].action` | `ADD/OVERWRITE/SKIP/RENAME`；`matchProfileId` 为命中的既有 profile |
| `profiles[].rawKeys / droppedKeys` | 透传保留与黑名单剔除的键名清单（§5） |
| `tunnels[].action` | 同上，`matchTunnelId` 为命中的既有隧道 |
| `tunnels[].plugin.certRef` | 证书被重定向到证书库后的引用；`crtPathRewritten=true` 表示原路径已丢弃 |
| `conflicts[].severity` | `blocking / warning / info`；`defaultDecision` 为 null 表示阻塞、无默认 |
| `conflicts[].allowedDecisions` | 该冲突可接受的决策集合，UI 只渲染这些按钮 |
| `summary.applyable` | `= conflicts 无未决阻塞`，底部"全部应用"按钮的唯一开关 |
| `decisions` | 用户在 UI 逐条选择后回填；commit 以此为最终指令 |

- **决策**：`ImportPreview` 必须**完全可序列化**（不内嵌 `TunnelSpec` 对象，只放"草稿态"字段）；**token / 私钥 / 密码永不出现在 JSON 里**，只给 `tokenPresent:true` + `tokenRef`。
- **理由**：预览要能被 UI 层（Compose StateFlow）、日志、以及"导出诊断包"复用；草稿态与落库态解耦，避免预览阶段就把敏感明文落盘。
- **失败模式**：若预览直接塞强类型 `TunnelSpec`，UI 无法表达"字段不合法/待手填"的中间态；草稿态用可空 + 来源标记（`crtPathRewritten` 等）表达。

## 8. 错误码表（`IMPxxx`）

编号分段：`IMP1xx` 来源获取 / `IMP2xx` 编码与嗅探 / `IMP3xx` 语法解析 / `IMP4xx` 归一化与字段校验 / `IMP5xx` 冲突与提交。文案两段式：**原因 + 下一步动作**。

| 码 | 触发条件 | 中文文案（原因 / 动作） | 可重试 |
|---|---|---|---|
| `IMP101` | URL 为 `http://` 明文 | 「这个链接不是 HTTPS，传输内容可能被篡改。/ 请改用 HTTPS 链接，或先下载到本地再导入。」 | 可（换源） |
| `IMP102` | URL 连接 5s / 读取 10s 超时 | 「链接在 10 秒内没有响应。/ 检查网络后重试，或改用本地文件。」 | 可 |
| `IMP103` | 来源超过 1MB | 「配置过大（超过 1MB），无法完整读取。/ 请精简配置或拆分后分批导入。」 | 否 |
| `IMP104` | SAF 流读取失败 / 权限被拒 | 「无法读取这个文件（权限被拒或文件已移走）。/ 重新选择文件，或把文件复制到本机后重试。」 | 可 |
| `IMP105` | 剪贴板为空或无文本 | 「剪贴板里没有可导入的文本。/ 先复制一份 frpc 配置再点导入。」 | 可 |
| `IMP106` | URL 证书校验失败（自签/自定义 CA/域名不符） | 「该链接的 TLS 证书不受信任。/ 请改用可信证书的地址，或下载到本地导入。」 | 否 |
| `IMP201` | 内容为空 / 只有空白 | 「内容是空的。/ 请检查文件或粘贴内容是否完整。」 | 可 |
| `IMP202` | 检测到非 UTF-8（GBK/GB18030 高位字节） | 「文件不是 UTF-8 编码，直接读会乱码。/ 尝试按 GB18030 解码？或另存为 UTF-8 后重试。」 | 可（确认后） |
| `IMP203` | 含 NUL / 二进制字节（疑似非文本） | 「这看起来不是文本配置。/ 请确认选择的是 frpc 配置文件而非其他文件。」 | 否 |
| `IMP204` | 嗅探歧义/全失败（`ambiguous`） | 「无法确定配置格式。/ 请手动选择 INI / TOML / JSON / YAML。」 | 可（手选） |
| `IMP301` | INI 缺少 `[common]` 段 | 「这不是标准 frpc 配置：缺少 [common] 段。/ 若确实是 frpc 配置，请检查是否被截断。」 | 否 |
| `IMP302` | 段内无任何 `key=value` | 「第 N 行起没有可识别的键值对。/ 检查该行是否应为 key=value。」 | 否 |
| `IMP303` | TOML 语法错误 | 「TOML 语法错误（第 N 行：<原文>）。/ 修正该行后重试。」 | 可 |
| `IMP304` | JSON 语法错误 | 「JSON 语法错误（偏移 N）。/ 修正后重试。」 | 可 |
| `IMP305` | YAML 多文档（多个 `---`） | 「YAML 含多个文档，只支持单文档配置。/ 拆成多个文件分别导入。」 | 否 |
| `IMP306` | YAML 锚点 `*ref` 未定义 | 「YAML 引用了不存在的锚点（`*xxx`）。/ 补齐锚点定义后重试。」 | 可 |
| `IMP401` | 归一化后缺 `serverAddr` 且无法继承 | 「没找到服务器地址（serverAddr）。/ 请补上 frps 地址。」 | 否 |
| `IMP402` | 端口越界（≤0 的 local/remote，或 >65535；remotePort=0 除外） | 「端口 N 不合法（应为 1–65535）。/ 改成有效端口。」 | 否 |
| `IMP403` | `type` 不在已知集合 | 「代理类型 “xxx” 无法识别。/ 检查拼写，或该版本不支持此类型。」 | 否 |
| `IMP404` | plugin 与该 type 不兼容（如 stcp 配 plugin / 同时给了 remotePort 与 domain） | 「该代理类型与插件/端口配置矛盾。/ 预览里已按合法项保留，请确认。」 | 可（确认） |
| `IMP405` | 证书引用路径不可读 / 用户拒绝导入 | 「配置引用了宿主机上的证书，本机读不到。/ 请把证书导入证书库，或跳过该隧道。」 | 可 |
| `IMP406` | 未知键在严格模式下不被 frpc 接受（预检） | 「有 frpc 不认识的字段，严格校验会失败。/ 已标出这些键，可移除后重试。」 | 可 |
| `IMP501` | 仍有阻塞冲突未解决 | 「还有未解决的冲突（域名/端口占用）。/ 请逐条选择覆盖、跳过或换端口。」 | 可 |
| `IMP502` | 写 `tunnels.json` IO 失败 | 「保存失败（磁盘写入错误）。/ 确认存储空间后重试，已保留原配置。」 | 可 |
| `IMP503` | 渲染产物 `frpc verify` 非零 | 「生成的配置未通过 frpc 校验，已回滚以免影响在线隧道。/ 查看详情修正后重试。」 | 可 |

## 9. 边界用例清单（期望行为）

| # | 用例 | 输入特征 | 期望行为 | 错误/警告码 |
|---|---|---|---|---|
| 1 | 空文件 | 0 字节 / 全空白 | 拒绝，提示内容为空 | `IMP201` |
| 2 | 仅注释 | 全部 `# ...` / `; ...` | 拒绝，视作无有效内容 | `IMP201` 或 `IMP301` |
| 3 | UTF-8 BOM | 首字节 `EF BB BF` | **剥离 BOM** 后正常解析，不报错（记 info） | — |
| 4 | CRLF 换行 | `\r\n` | 归一化为 `\n` 正常解析 | — |
| 5 | GBK/GB18030 编码（中文注释） | 高字节非 UTF-8 | 检测为非 UTF-8，提示按 GB18030 重解码（用户确认） | `IMP202` |
| 6 | 重复段 `[web]`×2 | 同名段出现两次 | 合并键，后者覆盖，记 warning 指出被覆盖键 | `IMW2xx` |
| 7 | IPv6 地址 | `server_addr = 2001:db8::1` 或 `[::1]` | 保留完整 IPv6；不被 `:` 误判为 YAML；端口仍从 `server_port` 取 | — |
| 8 | `remote_port = 0` | 端口 0 | 视为"由服务端分配"，允许（`remote.remotePort=0`），UI 标"端口由 frps 分配" **【待实测】** | — |
| 9 | `local_port = 0` / `65536` | 越界端口 | 拒绝该字段 | `IMP402` |
| 10 | 超过 1MB | 大文件 | 截断并拒绝完整导入，`truncated=true` | `IMP103` |
| 11 | 证书绝对路径 | `plugin_crt_path=/etc/ssl/a.crt` | 不信任原路径；提示导入证书库并重定向；拒绝导入则阻塞 | `IMP405` |
| 12 | `[common]` 缺失 | 纯 proxy 段 ini | 判定"不是 frpc 配置" | `IMP301` |
| 13 | 未知 `type` | `type = foo_proxy` | 阻塞，无法映射；提示"可能是新版本类型" | `IMP403` |
| 14 | plugin 与 type 矛盾 | `type=tcp` 且带 `plugin` | 按 type 保留合法项 + 警告，不静默丢弃 | `IMP404` |
| 15 | 域名带通配 | `custom_domains = *.example.com` | 允许但 warning「依赖 frps subdomainHost 且 frps 版本需支持通配」**【待实测】** | `IMW2xx` |
| 16 | YAML 多文档 | 多个 `---` 分隔 | 拒绝，要求拆单文档 | `IMP305` |
| 17 | 同一 proxy 既 `remote_port` 又 `custom_domains` | 语义冲突 | warning，按 type 保留（tcp→端口，http/https→域名） | `IMW2xx` |
| 18 | 重复导入同文件（幂等） | 源 `sha256` 命中历史 | 全部默认 SKIP，不产生重复 | `DUPLICATE_IMPORT` |
| 19 | `includes` 指向外部 | common 含 `includes=[...]` | 不跟随，剔除并 warning | 见 §5 |
| 20 | 含模板 `{{ .Envs.X }}` | 值为模板表达式 | 保留原文 + 阻塞「需手填该值」 | `IMP4xx` |
| 21 | 二进制/含 NUL | 非文本 | 拒绝 | `IMP203` |
| 22 | `enabled = false`（0.6x） | proxy 级禁用 | 映射为 `tunnel.enabled=false`，渲染成 `.toml.disabled` | — |
| 23 | 多 serverAddr 同文件 | 两个 `[common]` 风格块 / toml 多顶层 serverAddr | 自动拆多个 profile，预览显示两个 profile 草稿 | `PROFILE_SPLIT` |

> 用例 7/8/15 依赖具体 frps 版本行为，实现时按 §13 实测后再固化阈值。

## 10. 来源获取（SAF / 剪贴板 / URL / 二维码）

| 来源 | 实现 | 安全与限制 |
|---|---|---|
| **SAF 文件** | `ACTION_OPEN_DOCUMENT`（单选，可选多选批量），`ContentResolver.openInputStream`；MIME 白名单 `text/*`、`application/json`、`application/toml`、`application/x-yaml`、`*/*` 兜底 | 先 `query(OpenableColumns.SIZE)`，边读边计数，>1MB 立即截断报 `IMP103`；扩展名取 `DISPLAY_NAME` |
| **剪贴板** | `ClipboardManager.primaryClip`；优先 `text/plain`；Android 10+ 剪贴板可能含 `content://` URI → 走 SAF 同款流读取（同样 1MB 限） | 空 → `IMP105`；读取剪贴板内容不自动导入，只填进文本框让用户确认 |
| **URL** | `OkHttp` 单请求：connect 5s + **read 10s** 硬超时；只接受 `https`；只接受 2xx；最多 3 次重定向且每跳仍须 `https`（防降级）；响应体读取上限 1MB | **http 明文默认拒绝**（`IMP101`）；**自定义 CA / 自签证书拒绝**（`IMP106`），不提供"忽略证书"选项（诊断页也无此开关）；重定向到 http → 拒；只允许 `https` scheme，禁 `content://`、`file://` 等 |
| **二维码** | **首版不做** | 结论见下 |

- **URL 安全决策**：只 HTTPS、不信任自定义 CA、10s 超时、1MB 上限、禁明文降级。
- **理由**：导入内容常含 `token`（凭据），明文 HTTP 或自签证书通道等于把凭据暴露在可篡改通道；超时/大小上限防"慢速无限流"占满前台服务。
- **二维码结论**：**首版不做**。理由（三条）：① 二维码容量上限（版本 40 ≈ 2953 字节）装不下完整 frpc 配置，实际只能放 URL，而"扫出一个 URL"已被 URL 管线 100% 覆盖；② 引入相机权限 + 扫码库（ML Kit / ZBar）的成本与收益不成比例；③ 若将来确需"扫码"，仅做"扫码 → 取 URL → 复用 URL 管线"，不新开解析路径（可放 M6 之后的打磨项）。
- **失败模式**：URL 内容可能是攻击者构造的恶意配置（含黑名单路径、超大嵌套）→ 解析层所有上限（递归深度 ≤32、数组长度 ≤1000、字符串 ≤64KB）必须在 parser 内生效，防树爆炸。

## 11. SakuraFrp 客户端配置作为专门预设

**结论：不做专用"萨卡预设"；用通用管线 + 识别提示覆盖。**

- **它的导出长什么样**：SakuraLauncher（桌面/安卓客户端）本质也是把节点信息渲染成**标准 frpc 配置**（`server_addr=<节点域名>` / `server_port` / `token=<用户 token>` / `user=<用户 id>`，隧道为 `[[proxies]]` 或 `[隧道名]` 段，含 `type/local_port/remote_port/custom_domains/subdomain`）。**它就是一份 frpc 配置**，通用导入能直接吃下。**【待实测】**：拿一份真实导出文件跑本管线，统计字段丢失数（目标 0）。
- **能对齐**：`serverAddr/serverPort/token/user`→profile；`type/localPort/remotePort/customDomains/subdomain`→tunnel。全部在 §4 表内。
- **对不齐 / 需提示**：
  - 萨卡的隧道"远端端口/域名"由平台侧分配或绑定其域名，导出的 `remote_port` 常为 `0`（服务端分配）或指向 `*.natfrp.com`；离开萨卡节点后这些域名不通 → 导入时若检测到 `serverAddr` 属于已知萨卡域名（`*.natfrp.com` / `*.natfrp.cn` / `*.sakurafrp.com`）给 warning「这是萨卡节点，域名/端口需在平台侧确认，换节点后不可用」。
  - `token` 是"用户 token"跨隧道共享 → 正好映射 `profile.auth.token`（一个 profile 一个 token），无需拆分。
- **理由（为什么不做专用预设）**：① 它导出的就是标准 frpc 配置，专用预设等于把已能跑的通用管线重写一遍；② 专用预设要跟着萨卡私有格式变，维护成本高且与"不绑定任何服务商"的产品定位冲突；③ 真正对不齐的只有"平台侧分配的域名/端口"，那是运营事实而非格式问题，用提示解决即可。
- **失败模式**：若强行做"萨卡预设"并按它的 UI 字段做双向映射，一旦萨卡改版就崩；而通用管线对任何 frps 都成立。

## 12. 与 v0.1 的冲突 / 修正

| # | v0.1 原文 | 问题 | 修正与依据 |
|---|---|---|---|
| 1 | §7.1「内置 frpc 0.6x 支持 toml/yaml/json/ini 四格式」 | 措辞让人以为 ini 是长期一等公民 | **INI 已被官方弃用、未来版本将移除，新功能仅在 toml/yaml/json**（configure 页原文）。导入端支持 ini 只是"尽力兼容老配置"，且 ini 里的 0.52+ 新字段 frpc 不认；渲染侧必须统一 toml。 |
| 2 | §6.1 `tls_enable → profile.transport.tls.enable` | 层级/字段名易写错 | 0.52+ 精确为 `transport.tls.enable`；另补 0.4x 无、0.52+ 有的 `transport.tls.disableCustomTLSFirstByte`（**默认 true**）。它与 §2/§9「https 依赖 vhostHTTPSPort」耦合：默认 true 时首字节 0x17 与 vhostHTTPSPort 复用冲突，方案 A 可能需设 false。**【待实测】** |
| 3 | §6.1「plugin_crt_path/key_path 重定向到证书库」 | 未区分插件类型 | **只有 `https2http/https2https/tls2raw` 有 `crtPath/keyPath`；`http2https` 没有**（它是外网 HTTP 进、本地 HTTPS 出）。把 keyPath 塞给 http2https 会让 `verify` 报未知字段。映射表按插件类型分列（§4.3）。 |
| 4 | §6.2「remotePort 重复（同 profile）」 | 漏检跨 profile | frps 的 remotePort 是**服务器（serverAddr）级**唯一，跨 profile 同 serverAddr 也冲突 → 改为"同 serverAddr 全局"判定（§6.1）。域名同理全局。 |
| 5 | §6.3 `ImportPreview{...}` 字段不全 | 缺 sniff/severity/decisions/droppedKeys | 本文 §7 补全为可序列化契约。 |
| 6 | §6.1 映射表缺 `enabled *bool`（0.6x） | 导入禁用代理会丢 | `enabled=false` → `tunnel.enabled=false` → 渲染 `.toml.disabled`（§4.2、§9 用例 22）。 |
| 7 | §5/§6 未明确 `raw` 与 `extra` 的形状 | 未知键无处安放 | §5.1 明确：`profile.raw`=common 未识别子树，`tunnel.extra`=proxy 未识别子树，均 NodeTree 保序保类型。 |
| 8 | §6.1 规则 2「不信任原始证书路径」未含 static_file | static_file 的 `localPath` 也是绝对路径 | 一并纳入禁透传黑名单（§5.3）。 |

> 注：v0.1 §2 关于 `http2https/https2http` 命名反直觉的结论**正确**，本文沿用；§6.1 的表只是遗漏了"插件类型决定字段集"，已补。

## 13. 待实测清单

验证方法统一为：用 **frpc 0.61** 对构造样本跑 `frpc verify -c <file>`（默认严格模式）并配合一台真实 frps 观察运行行为。
- **严格模式未知字段**：加一个假键，看是否报 `unknown field` → 决定 `extra` 透传是否需 `--strict-config=false` 兜底（默认不启用）。
- **INI 行内 `#`/`;` 注释**：构造 `token=ab#cd`，看实际取值 → 决定 §3.1 截断策略是否放宽。
- **`remotePort = 0`**：真实 frps 下看是否自动分配端口 → 决定边界用例 8 是"允许"还是"报错"。
- **`disableCustomTLSFirstByte` + vhostHTTPSPort**：方案 A 抓包，默认值与 false 各一次 → 决定方案 A 是否必须显式设 false。
- **`customDomains` 通配 `*.x.com`**：真实 frps verify/访问 → 决定用例 15 是 warning 还是允许。
- **SakuraLauncher 导出**：取真实导出跑本管线，统计字段丢失数 → 验证 §11"通用管线覆盖"。
- **GBK 样本占比**：收集中文老配置 → 决定 `IMP202` 一律拒绝还是尝试 GB18030。
