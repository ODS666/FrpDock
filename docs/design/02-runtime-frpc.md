# 02 · 运行时与 frpc 集成（数据模型 / 渲染器 / admin 兼容层 / 进程与状态机）

> 展开 `DESIGN.md`（v0.1）第 5、7 节，不改其契约；共享契约见 [README](README.md)。术语 `ServerProfile`/`TunnelSpec`/`TunnelState`/`Phase(DISABLED,STARTING,ONLINE,RECONNECTING,FAILED)`/`FrpcSupervisor`/`FrpcAdminClient`/`ConfigRenderer` 大小写不得变。**【定】**=已决策，**【待实测】**=需真机/真二进制回填。
> **基线 frpc 0.72.x**（`06` 用 `fatedier/frps:v0.72.0`），兼容 ≥0.61；0.44/0.52 仅作"老响应形状"兼容目标。本册只负责 schema/渲染器/admin 兼容层/进程/状态机/退出码/日志/性能；保活(03)、证书(04)、UI(05)、构建(06) 只引用不展开。
> API 事实实测来源：`v0.61.0/client/admin_api.go`、`v0.72.0/client/http/controller.go`+`client/http/model/types.go`、`v0.52.2|v0.44.0/client/admin_api.go`、`v0.72.0/cmd/frpc/sub/root.go`、`v0.72.0/pkg/config/load.go`、`v0.72.0/client/service.go`。

---

## 1. `tunnels.json` JSON Schema（当前 `schema=1`）

### 1.1 顶层
| 字段 | 类型 | 必填 | 默认 | 约束 | 说明 |
|---|---|---|---|---|---|
| `schema` | int | 是 | — | 当前 `1`（§1.5；共享契约 `schema=1`） | 格式版本；**写盘恒写当前值** |
| `minReader` | int | 否 | `1` | ≤`schema` | 低于此值的读者只读降级 |
| `revision` | int | 是 | `0` | 单调递增 | 每次成功写 +1，乐观并发/UI 去重 |
| `profiles` | `ServerProfile[]` | 是 | `[]` | §1.2 | — |
| `tunnels` | `TunnelSpec[]` | 是 | `[]` | §1.3 | — |

### 1.2 `profiles[]`（`ServerProfile`）
| 字段 | 类型 | 必填 | 默认 | 约束 | 说明 |
|---|---|---|---|---|---|
| `id` | string | 是 | — | `^p_[A-Za-z0-9]{6,16}$` | 主键，导入时生成，**不可改** |
| `name` | string | 是 | — | 1..64 | 展示名 |
| `serverAddr` | string | 是 | — | 1..253 无空白 | 不校验可解析性（留运行时） |
| `serverPort` | int | 是 | `7000` | 1..65535 | — |
| `user` | string? | 否 | `null` | 0..64 | **设后 frps 侧代理名 = `{user}.{proxyName}`**，UI 显示生效名 |
| `auth.method` | enum | 是 | `token` | `token`\|`oidc` | — |
| `auth.tokenRef` | string | token 时必填 | — | `keystore:<alias>` | **不落明文**（§1.4） |
| `transport.protocol` | enum | 否 | `tcp` | `tcp`\|`kcp`\|`quic`\|`websocket`\|`wss` | — |
| `transport.tls` | bool | 否 | `true` | — | `transport.tls.enable` |
| `transport.tcpMux` | bool | 否 | `true` | — | — |
| `transport.poolCount` | int | 否 | `0` | 0..100 | — |
| `transport.heartbeatInterval` | int 秒 | 否 | `30` | 1..600 | 改小须同步调 timeout |
| `transport.heartbeatTimeout` | int 秒 | 否 | `90` | ≥2×interval | frps 侧半开连接清理也靠它 |
| `transport.dialServerTimeout` | int 秒 | 否 | `10` | 1..60 | — |
| `webServer.addr` | string | 否 | `127.0.0.1` | **固定** | 不接受导入值 |
| `webServer.port` | int | 否 | `7400` | 7400..7449 | 隔离模式 `7400+i`（§5.6） |
| `raw` | object | 否 | `{}` | `Map<String,NodeTree>` | common 未识别键，保序保类型按原序回写（01 §5） |
| `source` | object | 否 | `null` | `{kind,format,fileName,at}` | 溯源 |
| `order` | int | 否 | `0` | — | 排序 |

### 1.3 `tunnels[]`（`TunnelSpec`）
| 字段 | 类型 | 必填 | 默认 | 约束 | 说明 |
|---|---|---|---|---|---|
| `id` | string | 是 | — | `^t_[A-Za-z0-9]{6,16}$` | 主键 |
| `name` | string | 是 | — | 1..64 | 展示名（可≠proxyName） |
| `profileId` | string | 是 | — | 外键→`profiles.id` | 悬空=ERROR（§2.6） |
| `enabled` | bool | 是 | `true` | — | 停用=片段改名 `.toml.disabled` |
| `proxyName` | string | 是 | — | `^[A-Za-z0-9_.-]{1,64}$` **全局唯一** | frpc `validateNoDuplicateNames` 硬拒重名 |
| `type` | enum | 是 | — | `tcp`\|`udp`\|`http`\|`https`\|`stcp`\|`sudp`\|`xtcp`\|`tcpmux` | — |
| `local.ip` | string | 否 | `127.0.0.1` | — | plugin 模式被 `plugin.localAddr` 覆盖 |
| `local.port` | int | 否 | — | 1..65535 | 非 plugin 的 tcp/udp/http/https 必填 |
| `remote.remotePort` | int? | tcp/udp 必填 | — | 1..65535 | — |
| `remote.customDomains` | string[] | http/https 必填 | `[]` | 合法域名 | 同 profile 内不得交集（01 §6） |
| `remote.subdomain` | string? | 否 | `null` | — | 与 customDomains 二选一 |
| `remote.locations` | string[] | 否 | `[]` | 以 `/` 开头 | — |
| `transport.useEncryption` | bool | 否 | `false` | — | — |
| `transport.useCompression` | bool | 否 | `false` | — | — |
| `transport.bandwidthLimit` | string? | 否 | `null` | `^[0-9]+(KB\|MB\|GB)$` | — |
| `tls.mode` | enum | 否 | `NONE` | `NONE`\|`FRPC_PLUGIN`\|`SNI_ROUTER` | `FRPC_PLUGIN`→`https2http`（04） |
| `tls.certId` | string? | `FRPC_PLUGIN` 必填 | — | 外键→`files/certs/index.json` | — |
| `tls.httpToHttps` | bool | 否 | `false` | — | 仅方案 B（04 §9） |
| `plugin` | object? | 否 | `null` | `{type,localAddr,crtPathRef?,keyPathRef?,enableHTTP2?,hostHeaderRewrite?,…}` | 全字段 01 §4.3 / 04 §8 |
| `extra` | object | 否 | `{}` | `Map<String,NodeTree>` | proxy 未识别键，按原序回写 |
| `source`/`order` | object/int | 否 | `null`/`0` | 同上 | — |

### 1.4 `tokenRef` 与密钥（决策）
- `tokenRef` 只允许 `keystore:<alias>`：token 明文仅存于 Keystore 加密的 `files/config/secrets.enc`，`tunnels.json` 永不含明文。
- 渲染 `frpc.toml` 时在内存解密写明文（frpc 需明文），该文件 `0600`、生命期=进程，导出时脱敏。
- **理由**：`tunnels.json` 会被备份/导出/分享；`frpc.toml` 在私有目录且短命。**失败模式**：Keystore 被清（换机/清数据）→ 解密失败 → 该 profile `FAILED`，文案"凭据已失效，请重新填写 token"，**绝不**用空 token 连（会得到误导性 auth failed）。

### 1.5 schema 迁移（机制 + v1→v2 示例）
**当前 `CURRENT=1`**（与共享契约一致）；本节说明机制，并以"将来升 v2"为例给出落地做法。
| 阶段 | 行为 |
|---|---|
| **读时升级** | `schema<CURRENT` → `SchemaMigrator.migrateChain(obj,from,to)`：纯函数、幂等、**只改内存不碰磁盘**，成功后内存对象置 `schema=CURRENT` |
| **写时保持** | Repository 写盘**恒写 CURRENT(当前 1)**，`revision+1`，不出现旧版本回写 |
| **未来版本** | `schema>CURRENT` 或 `minReader>APP_READER` → 只读 + 顶部横幅"来自更新版本，已只读打开"，禁写 |
| **失败回滚** | 迁移抛异常/约束不满足 → 丢弃内存结果，从 `.bak` 重载原文件，转只读并建议导出诊断。**绝不写半迁移对象** |

v1→v2 具体增量（示例；`CURRENT` 升到 2 时启用，幂等、已迁移则跳过）：①把 `raw` 里的 `heartbeatInterval/heartbeatTimeout/dialServerTimeout` 提升为正式字段并从 `raw` 删；②为每条隧道显式写 `tls.mode`（旧 `plugin.type=https2http`→`FRPC_PLUGIN`+回填 `certId`，否则 `NONE`）；③引入 `minReader`。

### 1.6 文件损坏恢复次序（决策）
1. **临时文件**：存在 `tunnels.json.tmp` 且可完整解析且 schema 合法 → 视为上次 rename 未完成，与主文件比 `mtime` 取较新（仅当可解析）。
2. **主文件**：解析失败 → 依次试 `.bak.1`→`.bak.2`→`.bak.3`，取第一个可解析者。
3. **空库兜底**：全失败 → 构造 `{schema:1,minReader:1,revision:0,profiles:[],tunnels:[]}`；**不覆盖**坏文件，改名 `tunnels.json.corrupt-<epoch>` 保留并提示"配置损坏，已从备份/空库恢复，原文件保留为 …"。**失败模式**：静默建空库=用户以为数据莫名丢失 → 必须显式提示+留证。

---

## 2. `ConfigRenderer`：模板、转义、写盘、reload 判定

### 2.1 主配置模板（含所有影响行为的字段）
```toml
# 由 FrpDock 生成，改动会在下次渲染时被覆盖
serverAddr = "1.2.3.4"
serverPort = 7000
user = "dock"
loginFailExit = false            # 保活第一道保险：首登失败不退出，交给 frpc 自愈
auth.method = "token"
auth.token = "<解密出的明文 token>"
transport.protocol = "tcp"
transport.tls.enable = true
transport.tcpMux = true
transport.heartbeatInterval = 30
transport.heartbeatTimeout = 90
transport.dialServerTimeout = 10
log.to = "console"               # 交给 FrpcProcess 读 stdout，不写文件
log.level = "info"
log.maxDays = 3
webServer.addr = "127.0.0.1"     # 只绑回环
webServer.port = 7400
webServer.user = "dock"
webServer.password = "<每次启动随机 32 hex>"
includes = ["proxies.d/*.toml"]  # 相对 frpc 进程 CWD（§2.4）
```
- `log.to="console"`：写文件会与 `log.maxDays` 轮转打架且无法脱敏；改读 stdout（§4.2）。
- **禁 `store.path`**：启用 Store 会把配置写进 sqlite，与"`tunnels.json` 唯一真相"冲突（01 §5.3 黑名单）。
- `webServer.password` 每进程随机，只存内存+本文件，退出即失效（§3.7）。

### 2.2 片段模板（两个完整样例）
```toml
# files/frpc/proxies.d/blog.toml —— https2http（外网 HTTPS→本地 HTTP，TLS 由 frpc 终结）
[[proxies]]
name = "blog"
type = "https"
customDomains = ["blog.example.com"]
transport.useEncryption = true
transport.useCompression = false
[proxies.plugin]
type = "https2http"
localAddr = "127.0.0.1:8080"
crtPath = "/data/user/0/com.example.frpdock/files/frpc/run/certs/c_blog.crt"
keyPath = "/data/user/0/com.example.frpdock/files/frpc/run/certs/c_blog.key"
enableHTTP2 = true
hostHeaderRewrite = "127.0.0.1"
```
```toml
# files/frpc/proxies.d/nas.toml —— 纯 tcp 端口映射
[[proxies]]
name = "nas"
type = "tcp"
localIP = "127.0.0.1"
localPort = 445
remotePort = 6000
transport.useEncryption = true
```
- **plugin 与 local 二选一**：有 `plugin` 时 frpc 忽略 `localPort`，渲染器据此写哪组键，不写两份。
- `crtPath/keyPath` 用**绝对路径**（04 §6 先落盘后 reload），TOML 需 `\`→`\\`（§2.3）。
- 未知键：`tunnel.extra` 按键原序追加在已知字段之后（01 §5.2）；key 含 `.` 用引号 key。

### 2.3 引号与转义
| 场景 | 规则 |
|---|---|
| 字符串值 | 一律双引号；`"`→`\"`，`\`→`\\` |
| Windows 反斜杠 | Android 用 `/`；导入的 `\` 先 normalize 成 `/` 再转义 |
| `#` 注释 | 只写行首 `# ` 注释；双引号内 `#` 是普通字符不转义；不做行内尾注释 |
| 控制字符 | 基本字符串禁裸控制字符（`\n`/`\u0000`…），出现即 `RENDER_E_CTRL` 拒渲染 |
| `{{ … }}` | **禁用**：frpc 用 Go `text/template` 渲染配置（`RenderWithTemplate`），值里的 `{{` 会被当模板执行 → `RENDER_E_TEMPLATE` |
| 数字/布尔/数组 | 裸写 `7000`/`true`；数组 `["a","b"]`，空 `[]` |
| 特殊 key | 含 `.`/空格/非 ASCII 用引号 key：`"weird.key" = 1` |

### 2.4 `includes` 相对路径基准（最隐蔽的坑）
实测 `v0.72.0/pkg/config/load.go` `LoadAdditionalClientConfigs`：`dir=filepath.Abs(filepath.Dir(includePath))`、`glob=filepath.Base`、`ReadDir(dir)` 后 `Match(join(dir,glob),absFile)` —— **相对 include 以 frpc 进程 CWD 为基准，非配置文件目录**（注意 `store.path` 相对的是配置文件目录，别混）。
- **决策**：`ProcessBuilder.directory(files/frpc)`，`includes=["proxies.d/*.toml"]`→解析为 `files/frpc/proxies.d/*.toml`。停用=改名 `.toml.disabled` 天然不匹配 `*.toml`；不用 `**`。
- **失败模式（必防）**：不设工作目录 → CWD 继承为 `/` → include 变 `/proxies.d/*.toml` → frpc 正常登录但**零 proxy、日志一行不报** → "显示在线却没有"。兜底：进程起后 3s 内 `assert /api/status` 非空，空则判 `FAILED(渲染/路径)`（§5.1）。

### 2.5 写盘（`.tmp→fsync→rename` + 3 份 `.bak`）
1. 同目录写 `X.tmp` → `fd.sync()`（fsync）；2. 轮转 `bak.2→bak.3`、`bak.1→bak.2`、`X→bak.1`；3. `Files.move(X.tmp,X,ATOMIC_MOVE,REPLACE_EXISTING)`；4. （可选）父目录 fd 再 sync，标【待实测】是否必做。保留 3 份与 §1.6 对齐。`tunnels.json` 与 `frpc.toml` 共用 `AtomicFile` 原语。**失败模式**：省 fsync，掉电后 rename 生效但内容 0 字节 → 主配置空 → frpc 起不来。

### 2.6 渲染后校验 `RenderIssue`
```kotlin
data class RenderIssue(val level: Level, val code: String, val tunnelId: String?, val message: String)
enum class Level { ERROR, WARN }
```
| 校验 | 级别 | code |
|---|---|---|
| 必填缺失/类型不符 | ERROR | `RENDER_E_REQUIRED` |
| `proxyName` 全局重复 | ERROR | `RENDER_E_DUP_NAME` |
| `customDomains` 同 profile 交集 | ERROR | `RENDER_E_DOMAIN` |
| `remotePort` 同 profile 重复 | ERROR | `RENDER_E_PORT` |
| `profileId`/`certId` 悬空 | ERROR | `RENDER_E_FK` |
| 值含 `{{` / 裸控制字符 | ERROR | `RENDER_E_TEMPLATE`/`RENDER_E_CTRL` |
| 证书文件不存在（run/certs 未备） | ERROR | `RENDER_E_CERT_MISSING` |
| `localPort` 无监听 | WARN | `RENDER_W_LOCAL` |

**决策**：任一 ERROR → 不写盘不 reload 回 UI；仅 WARN 可写。**失败模式**：带 ERROR 写盘会让 frpc 反复解析失败进退避，掩盖真因。

### 2.7 reload 触发判定表（reload vs 必须重启进程）
依据：gofrp 明言"non-proxy related common section 的参数除 `start` 外无法热改"，源码 `UpdateAllConfigurer` 只更新 proxy/visitor、不动 common —— 硬约束。
| 改动 | 能 reload？ | 动作 | 时延 |
|---|---|---|---|
| 启用/停用隧道（片段改名） | ✅ | 写/删片段→reload | <2s |
| 改单条字段 / 增删隧道 / 改 `proxyName` | ✅ | 重写/写/删片段→reload | <2s |
| 换证书内容（同 `certId`） | ✅（0.72+ 热刷） | 重解密落盘→reload（04 §6） | <2s |
| 改 `serverAddr`/`serverPort`/`user` | ❌ | **全量重启进程** | 3~6s |
| 改 `auth.token`/`auth.method` | ❌ | 全量重启 | 3~6s |
| 改 `transport.*`（protocol/tls/tcpMux/poolCount/heartbeat…） | ❌ | 全量重启 | 3~6s |
| 改 `log.level`（common） | ❌ | 全量重启 | — |

渲染器返回时给 `restartRequired: Boolean`，Supervisor 据此决策（§5.4）。**任何 common 段改动 → 必须重启进程。**

---

## 3. `FrpcAdminClient` / `AdminApiCompat`（admin API 兼容层）

### 3.1 已知端点与字段（实测 v0.61/v0.72）
| 端点 | 方法 | 鉴权 | 成功响应 | 备注 |
|---|---|---|---|---|
| `/healthz` | GET | **无** | 200 空 body | 活性探针（已 deprecated 仍可用） |
| `/api/status` | GET | BasicAuth | JSON 对象：key=type，value=`ProxyStatusResp[]` | §3.2 |
| `/api/reload` | GET | BasicAuth | 0.61=`GeneralResponse`（纯文本 `Msg`，**HTTP 码=内部 Code**）；0.72=成功 200 空 body | 可带 `?strictConfig=true\|false`（**默认 false**） |
| `/api/config` | GET | BasicAuth | 0.72=文件原文；**≤0.52=剔除 `token` 行** | **不用于读 token** |
| `/api/proxy/{name}/config` | GET | BasicAuth | `ProxyDefinition` | 0.72 有，0.61 无 |
| `/api/stop` | POST | BasicAuth | 200 | 优雅停（我们用 SIGTERM 不用它） |
| `/api/store/*` | * | BasicAuth | — | 仅 `store.path` 启用时存在，我们禁用 |

`ProxyStatusResp`（v0.61/0.72 一致，0.72 多 `source`）：`name`/`type`/`status`(Phase，`running`=在线；`waiting`/`start error`/… 按非在线，枚举值域【待实测】)/`err`/`local_addr`(`host:port`，`LocalPort==0` 如 plugin 时为空)/`plugin`(无则空)/`remote_addr`(`err==""` 或 `running` 才填，tcp/udp 前缀 `serverAddr`)/`source`(取值 `store` 或 `config`)。

### 3.2 老/新响应形状（唯一需分支处）
| 版本 | `/api/status` 顶层 | 空集合 |
|---|---|---|
| ≤0.52（0.44 同） | 固定结构体 `{tcp:[],udp:[],http:[],https:[],stcp:[],xtcp:[],sudp:[]}` | 7 空数组都在 |
| ≥0.61 | `map[string][]`，只有出现过的 type 才有 key | `{}` |

**结论**：两者都是"对象→数组"，**同一宽容解析器 `Map<String,List<ProxyStatusResp>>` 通吃**（无 key 跳过、未知 key 忽略），无需按版本分支。真正差异只有：
- **`/api/reload`**：0.61 纯文本 `Msg` 且 HTTP 码=内部 Code（200/400/500）；0.72 成功 200 空 body、失败走 Error。→ 判定「HTTP 2xx **且** body 不以已知错误文本开头」；body 非空当错误提示。
- **`/api/config`**：≤0.52 会抹 `token` 行 → 我们从不依赖它校验 token。

### 3.3 探测流程（**不硬编码版本号**）
登录成功（或 3s 兜底）后 `AdminApiCompat.probe(base,user,pass)`：
1. `GET /healthz`(1500ms)：200→`healthz=ok`，404→`null`（不影响）。
2. `GET /api/status`(2s,BasicAuth)：200 且宽容解析成 map→`status=OK`；401→`auth=BAD`（口令失配，查 `run/frpc.pid`）；连接拒绝→`adminDown`。
3. `GET /api/reload?strictConfig=false`(2s)：**幂等**（未改文件时 `ReloadFromFile` 的 `UpdateAll` 按 name diff 全 no-op）；2xx→`reload=OK` 并记 `ReloadShape`（空 body/文本 body）。若刚写过文件本就该 reload，正好合并。
4. 代理级 traffic：**frpc 无 `/api/proxy/{name}/traffic`**（实测源码无此路由；traffic 是 **frps** 的 `/api/v2/proxies/{name}/traffic`）→ 404 → `traffic=UNSUPPORTED`，转不显示（§3.6）。
**为什么探测**：`v0.61.0` 里 `client/api_router.go` 尚不存在（后拆分），文件布局与字段随版本漂移，按版本号硬编码必错。

### 3.4 探测结果缓存（进程级 TTL）
```kotlin
data class Caps(val status: Cap, val reload: Cap, val traffic: Cap,
                val reloadShape: ReloadShape, val probedAt: Long, val ttlMs: Long = 300_000)
enum class Cap { UNKNOWN, OK, UNSUPPORTED, AUTH_FAILED, DOWN }
```
- 每 profile 一份，`TTL=5min` 或进程重启即失效；强制重探（rate-limit 30s）：进诊断页、或每条隧道 `RECONNECTING→ONLINE` 时。
- **失败模式**：若每 10s 看门狗都全量 probe（连发 3 请求）→ 浪费且可能触发无谓 reload。故**看门狗只用缓存的 `/api/status`**，probe 只在启动/TTL 过期/手动时跑。

### 3.5 未知响应容错 & 3.6 降级日志解析（拿到什么/丢什么）
- 统一 `SafeJson.parse():Result<T>`；`status` 元素缺字段用空默认，顶层非对象→`shape=UNKNOWN` 降级并**只告警一次**；`reload` 非预期不重试、body 前 200 字截断进日志/UI。**绝不让 JSON 异常打断看门狗。**

| 项 | 从 admin API | 从日志解析 | 损失 |
|---|---|---|---|
| 单条 phase | 精确 | 靠 `login success`/`start proxy success`/`proxy added\|removed`/`connect to server error` 推断 | 时延 100~500ms，可能漏中间态 |
| `remote_addr` | 精确 | 无对应日志 → 拿不到 | 完全丢失 |
| 错误原因 | `err` 字段 | stderr 行正则（§6） | 精度尚可，英文原文 |
| 流量字节 | **frpc 本身无** | **无** | 靠 frps v2 API 或不做 |

**流量结论（lead 裁决 C4）**：frpc 侧**拿不到任何流量数字**，日志里也没有字节数——所以既没有精确值也没有近似值。UI 显示「—」+ 一行解释「frpc 不提供流量统计」（文案 key `tunnel_card_traffic_unsupported`），**禁止显示 `0 B` 或 `≈`**。要精确流量只能连 frps 管理 API（需用户提供 frps 端口与凭据，M6+ 可选）。降级日志解析时该隧道 phase 徽标加"状态来自日志"（05 §6.2 第三态）。

### 3.7 安全
`webServer` 只绑 `127.0.0.1`（渲染器写死，不收导入值）；口令每进程随机 32 hex 仅内存+`frpc.toml`(`0600`)；BasicAuth=`base64(user:pass)`；**绝不用 `/api/config` 读 token**（≤0.52 抹、≥0.61 明文回吐，反而扩大泄露面）；`/healthz` 无鉴权仅在 `host==127.0.0.1` 探并配合 03 的"body 是 frpc JSON"校验防误连他人 7400。

---

## 4. `FrpcProcess`：启动、读线程、终止、随 App 死

```kotlin
class FrpcProcess(private val bin: File, private val workDir: File) {
    fun start(configPath: File, extraEnv: Map<String,String> = emptyMap(), onLine: (Line)->Unit): Handle
    fun stop(graceMs: Long = 3000): StopResult   // GRACEFUL | FORCED | ALREADY_DEAD
}
interface Handle { val pid: Long; val exitCode: Deferred<Int>; fun isAlive(): Boolean }
```

### 4.1 启动参数 / 工作目录 / env 最小集
```kotlin
val pb = ProcessBuilder(bin.absolutePath, "-c", configPath.absolutePath)
pb.directory(workDir)                 // 必须：includes 相对基准（§2.4）
pb.redirectErrorStream(true)          // stderr 并入 stdout，单读线程
pb.environment().apply {
    remove("LD_PRELOAD"); remove("LD_LIBRARY_PATH")                     // 防注入干扰
    remove("HTTP_PROXY"); remove("HTTPS_PROXY"); remove("ALL_PROXY")    // 见下
    putAll(extraEnv)
}
```
- **必须清代理环境变量**：frpc 读 `HTTP_PROXY`/`transport.proxyURL`（仅 `protocol=tcp`），常驻环境带代理会污染所有隧道且难排查；用户要代理只能显式配 `transport.proxyURL`。
- 不重定向到文件（要实时读+脱敏，写文件与轮转冲突）。带未知键时追加 `--strict_config=false`（§2.3/01 §13；`--strict_config` 默认 `true`，未知字段硬错）。

### 4.2 读线程与行切分
`process.inputStream.bufferedReader(UTF_8)`，**独立 OS 线程** `readLine()` 逐行（Go log 每行 flush）。超长行（>8KB）截断标 `TRUNCATED`；解码失败用 `REPLACEMENT` 不抛。回调只做"脱敏(§7.1)→分类(§6)→append 环形缓冲(§7.2)→更新状态机事件"，重活 post 后台，**不在读线程做 IO**。

### 4.3 `stop`：SIGTERM→3s→SIGKILL（`destroy` vs `destroyForcibly`）
| 方法 | 语义 |
|---|---|
| `Process.destroy()` | 发 **SIGTERM**。但 frpc 仅 `protocol=kcp/quic` 时 `signal.Notify` 做 `GracefulClose(500ms)`；`tcp/websocket`（默认）不捕获 SIGTERM → 立即退出（源码 `root.go` `shouldGracefulClose`） |
| `Process.destroyForcibly()` | **SIGKILL**，不可捕获、不可清理 |

落地：`destroy()`→`waitFor(3s)`→存活则 `destroyForcibly()`→`waitFor(2s)`；返回 `GRACEFUL|FORCED|ALREADY_DEAD`。**失败模式**：`destroyForcibly` 后仍超时（僵尸/内核）→ 记 `WARN`，pid 交孤儿清理，**不无限等**。

### 4.4 子进程随 App 被杀（`addShutdownHook` 不可靠 → 真实做法）
- **`Runtime.addShutdownHook` 不可靠**：Android 上 SIGKILL/低内存杀/force-stop 不跑 hook，主线程被杀也不保证执行 → **不能作唯一手段**。
- **真实三层**：① **pid 文件** `files/frpc/run/frpc.pid` 内容 `{pid,startedAt,exe:"libfrpc.so"}`（隔离模式每 profile `frpc-<profileId>.pid`）；② **App 启动清理**：`Service.onCreate` 读 pid 文件，若 `/proc/<pid>/cmdline` 含 `libfrpc.so` 且 pid≠当前进程 → `android.os.Process.killProcess(pid)`（03 同）；③ 不依赖 PDEATHSIG（Java 层无 `prctl` 暴露）。
- **补充**：tcp 下 frpc 被 SIGKILL，frps 在 `heartbeatTimeout(90s)` 后清半开连接。**结论**：不追求"App 死子进程必死"，而是"下次启动必清干净 + frps 90s 自愈"。
- **顺序**：`Service.onCreate` 先按上面读 pid 清理存活孤儿，**再** `cleanRunDir()` 全删 `run/`、重建、`startAll`（04 §6）。**失败模式**：先删 `run/` 再读 pid 会丢 pid → 孤儿残留占 7400 → 新 frpc bind 失败 → `EVT_PORT_TAKEN`（03）。

---

## 5. `FrpcSupervisor` 状态机

`Phase`：`DISABLED`(enabled=false/用户停/被暂停) / `STARTING`(进程起、未确认) / `ONLINE`(登录成功且该 proxy running) / `RECONNECTING`(退避中) / `FAILED`(达阈值或不可自愈)。

### 5.1 Phase 转换表（行=From 列=To 格=事件）
| From \ To | DISABLED | STARTING | ONLINE | RECONNECTING | FAILED |
|---|---|---|---|---|---|
| **DISABLED** | — | 用户启用 | — | — | — |
| **STARTING** | 用户停 | — | `login success`+proxy running | 15s 未 online / 可重试退出 | 不可自愈错误 / 连续5次 |
| **ONLINE** | 用户停/停用 | 全量重启 | — | 进程退出 / 看门狗判僵死 / 断网 | 不可自愈错误 |
| **RECONNECTING** | 用户停/停用 | 退避到点重启 | 重启后 online | 再次失败(退避+1) | 连续5次 |
| **FAILED** | 用户停/停用 | 用户手动重试 | 手动重试成功 | — | — |

| From→To | 触发 | Guard | Action |
|---|---|---|---|
| DISABLED→STARTING | 用户启用 | `renderOK` | 渲染+写片段+启动，进待确认 |
| STARTING→ONLINE | `EVT_LOGIN_OK` 或 `/api/status` 该 proxy running | gen 匹配 | 稳定 30s 才清退避（§5.5） |
| STARTING/RECONNECTING→RECONNECTING | 可重试退出 / 15s 未 online / 退避到点再失败 | 分类=可重试 | 退避+1，delay |
| ONLINE→RECONNECTING | 进程退出 / 看门狗 3 次超时判僵死 / `onLost` | — | §5.3 去重 |
| *→FAILED | 不可自愈错误 / `consecutiveFailures≥5` | — | 通知(stderr 尾20行)+5min静默重试 |
| FAILED→STARTING | 用户手动重试 | — | 清零计数/清退避/立即起 |

### 5.2 事件源
进程退出 `EVT_EXIT(gen,code)`；看门狗每 10s `pidAlive→TCP connect 7400(300ms)→GET /api/status(2s)`（03 §7.3）；用户操作（启用/停用/重启/重试）；网络 `onAvailable/onLost`（03）；reload 结果 `EVT_RELOAD_OK/FAIL(body)`；App 启动（孤儿清理后 `startAll`）。

### 5.3 竞争去重（看门狗判僵死 vs 真实退出）
**问题**：看门狗 t=30s 判僵死→SIGTERM→kill→restart；同一刻进程真实退出 `onExit` 也到 → 两路径都重启 → 双进程/7400 冲突。**解**：`generation:Long`（每起一次 +1）+ `AtomicBoolean restartInFlight`：
```kotlin
fun onExit(gen:Long, code:Int){ if(gen!=currentGen) return          // 过期回调（已被主动重启换掉）忽略
  if(!restartInFlight.compareAndSet(false,true)){log("exit during restart");return}
  try{handleExit(code)}finally{restartInFlight.set(false)} }
fun onWatchdogDead(){ if(!restartInFlight.compareAndSet(false,true))return  // 已在重启
  try{currentGen++;process.stop();restart()}finally{restartInFlight.set(false)} }
```
同一 `(profileId,gen)` 退出只处理一次（5s 窗口去重 Set）。**失败模式**：不判 gen，看门狗杀的旧进程退出回调会把新进程再判一次 → 无限重启。**gen 是关键。**

### 5.4 单条重启 vs 全量重启决策树
```
需要动运行时吗？
├─ common 段改动(serverAddr/port/token/protocol/tls/…) → 全量重启（隔离=重启所有 profile 的 frpc）
├─ 只改一条隧道字段/启停 → reload（不重启）；reload 失败→ 修正片段再 reload，仍失败→全量重启
├─ 一条隧道单 FAILED(如 remotePort 冲突) → 单进程模式只能 reload 删/改该片段（无法单条杀进程）
├─ 进程级失败(崩溃/僵死) → 重启进程（单进程=该进程所有隧道一起；隔离=只该 profile）
└─ 换证书 → 重解密+reload（0.72 证书热刷，不断现有连接）
```
**关键**：单进程模式"重启一条"实为"删片段+reload+加回"（~2s，不重启进程）；真"重启进程"影响该进程所有隧道；仅隔离模式有真单条进程重启（§5.6）。UI 须区分（05 §6.3：单条开关是对片段+reload 的乐观 UI，不是"杀进程"）。

### 5.5 退避状态机
- 序列 `[1,2,4,8,16,30,60]`s，第 8 次起恒 60；`consecutiveFailures` 计数；`≥5`→`FAILED`（通知一次，stderr 尾 20 行）+ 之后**每 5min 静默重试**。
- **成功清零防抖**：进 `ONLINE` **稳定 30s** 才清退避档；"起来秒掉"不清（防重启风暴）。
- **断网暂停**：`onLost`→cancel delay，phase 保持 `RECONNECTING`、**不计失败**；`onAvailable`→**立即**重启（跳退避），成功清零。
- **手动重置**：UI"重试"→计数=0、清退避、立即 `STARTING`。实现：可取消协程 `delay(backoffMs)`。**失败模式**：退避不清零 → 抖动后永久停 60s 慢重连；故必须有稳定 30s 清零。

### 5.6 隔离模式：端口分配/回收 + 孤儿清理
- **分配**：profile 按 `order` 排序，索引 `i`→admin 端口 `7400+i`（0..49→7400~7449）；启动前 `ServerSocket(7400+i)` 试绑，占用顺延空闲端口，记 `profile→port` 映射。
- **映射与渲染同源**：端口在**渲染前**定好写进 `frpc.toml` 的 `webServer.port`，同一份映射喂看门狗——否则探错端口。
- **回收**：profile 删除/停用时释放映射；进程退出监听关闭自然释放。
- **孤儿**：App 启动 `cleanRunDir()`+遍历每 profile `run/frpc-<profileId>.pid` kill 存活且 cmdline 含 `libfrpc.so`（§4.4/03）。
- **代价**：每多进程 +8~15MB（DESIGN §7.7、05 `settings_isolation_desc`）；默认关（D3）。

---

## 6. 退出码与 stderr 分类表
分类顺序：①`code==0` 且我们主动 stop→正常；②按 stderr 正则**顺序**匹配（**每行都过**，不只末行）；③未知归末行。
| # | 类别 | 触发特征（exitCode + stderr 正则） | 用户文案 | 自动重试 | 暂停 profile |
|---|---|---|---|---|---|
| 1 | 正常停止 | `code==0`（主动 stop） | "已停止" | 否 | 否 |
| 2 | 端口占用 | `address already in use` | "远程端口 6000 已被占用，换一个试试" | 否（改后重启） | 是（该条） |
| 3 | 认证失败 | `authentication failed`/`token in login doesn't match`/`auth failed` | "认证失败：token 与服务端不一致" | 否 | 是（profile） |
| 4 | 域名未解析 | `no such host`/`lookup .* no such host` | "服务器地址解析失败，检查网络或域名" | 是（退避） | 否 |
| 5 | 连接超时 | `i/o timeout`/`dial tcp .* i/o timeout` | "连接服务器超时" | 是 | 否 |
| 6 | 连接重置/EOF | `unexpected EOF`/`connection reset by peer` | "连接被中断，正在重连" | 是 | 否 |
| 7 | 版本不兼容 | `version not supported`/`client version .* is not supported` | "客户端与服务端版本不兼容，请更换 frpc 版本" | 否 | 是（profile） |
| 8 | TLS 握手失败 | `tls: handshake failure`/`x509:`/`certificate .* expired`/`bad certificate` | "TLS 握手失败：证书或加密配置不匹配" | 否（先查配置） | 是 |
| 9 | 配置解析错误 | `code==1`+首行 `toml:`/`json:`/`yaml:`/`unknown field` | "配置文件有误：<首行>" | 否 | 是 |
| 10 | 权限不足 | `permission denied` | "权限不足：<路径/端口>" | 否 | 是 |
| 11 | 服务端拒绝注册 | `port already used`/`proxy .* already exists`/`subdomain .* already used` | "服务端拒绝：端口/域名/代理名已被占用" | 否 | 是（该条） |
| 12 | 未知非零 | 其它 `code≠0` | "frpc 异常退出（code N）" | 是（退避，5 次→FAILED） | 否 |

注：0.72 配置解析错误是 `fmt.Println(err)`（走 **stdout**）后 `os.Exit(1)`；因 `redirectErrorStream(true)`，分类器不区分流。此表须支撑 06 §6.4 假替身场景（`address already in use`=FAILED 不进退避；`authentication failed`=暂停不无限重试；连续 5 次=第 5 次 FAILED 通知只发一次）。

---

## 7. 日志

### 7.1 脱敏正则（**入缓冲前**脱敏）
| 目标 | 正则（替换 `***`） | 脱敏 |
|---|---|---|
| token | `(?i)\b(token\|sk)\s*[=:]\s*["']?[A-Za-z0-9_\-./+=]{8,}` | 是 |
| password | `(?i)\b(password\|passwd\|pwd)\s*[=:]\s*["']?[^\s"']+` | 是 |
| Authorization | `(?i)Authorization:\s*(Basic\|Bearer)\s+[A-Za-z0-9+/=._\-]+` | 是 |
| 私钥 PEM | `-----BEGIN [A-Z ]*PRIVATE KEY-----[\s\S]*?-----END [A-Z ]*PRIVATE KEY-----` | 整块替换 |
| 证书 PEM | 同上 `CERTIFICATE` 块 | 整块替换 |
| URL userinfo | `(?i)\b(https?\|socks5)://[^:@/\s]+:[^@/\s]+@` | 抹 userinfo 留 scheme+host |
| 域名 | — | **不脱敏**（可读性>隐私，域名本在 frps 公开） |

顺序：先整块替换私钥/证书（多行），再逐行应用其余。**入缓冲前**脱敏（明文不进内存）；每行 6 正则，2k 行/分可忽略。

### 7.2 环形缓冲结构与内存
`ArrayDeque<LogLine>` 固定 **2000**；`LogLine(time,level,tunnelId?,text)` 单条上限 **8KB**（超长截断）。平均 ≤200B/条 → **上限 ~400KB**（03 同）+对象开销。写入=读线程单写；UI 读 `ReentrantLock` 快照 + 每 **500ms** 拉 diff（不全量重绘，05 §12.3）。**失败模式**：无上限 OOM（debug 几 MB/分）→ 硬上限 2000 行 + 单行 8KB。

### 7.3 导出格式（txt + 可选 zip）
默认 `.txt`：`files/logs/frpdock-log-<yyyyMMdd-HHmmss>.txt`，UTF-8，行首 `HH:mm:ss.SSS [LEVEL] [tunnel] text`。可选 zip（诊断包 03 §11）：`diagnostics.json + frpcdock.log(脱敏) + frpc.toml(token/password 脱敏) + render 清单 + api caps`。导出前**二次强制脱敏**（防漏网）；`0600`；UI `log_export_sensitive` 警示，文件名带 `-redacted`（双保险）。

### 7.4 级别与噪声抑制（心跳刷屏）
默认 `log.level=info`（要错误行）。frpc 心跳在 info 不打日志（debug 才打）；真正刷屏的是重连：每次 `try to connect to server...`+`connect to server error:` 各一行。**抑制**：不改 frpc 日志级别（会丢错误上下文），在**我们的环形缓冲**对连续相同前缀行折叠——同一 tunnel 30s 内相同前缀的 `try to connect…` 只留首条 + `（重复 N 次，自 HH:mm:ss）`。**失败模式**：折叠过度会隐藏"其实一直重连" → 折叠必须显示计数与首次时间。

---

## 8. 性能预算 / 并发约束
- **frpc RSS**：真机 `adb shell dumpsys meminfo <pid>` 或 `/proc/<pid>/status` 的 `VmRSS`，登录后 **30s 稳态**采样，1/5 条各记一次。目标单进程（1 frpc 管 N 条）`≤30MB`（Go 空载约 10~15MB+每隧道少量，【待实测】）；隔离每多进程 +8~15MB（§5.6）。验证：M1 起 1 tcp 记基线、M3 加 5 条记差值=每隧道成本。
- **reload 限流 ≥2s + 防抖 500ms**：同进程最小间隔 2s；连点开关防抖 500ms 只发一次；`ReloadGate` 用 `SystemClock.elapsedRealtime()`；**批量导入 10 条只 reload 一次**（导入提交后统一触发），否则多次 <2s 的 reload 堆积、proxy 反复 Stop/Rebuild 抖动。为什么 2s：reload 内部重读+校验+按 name diff 所有 proxy（5 条约几十 ms，【待实测】），连续触发会让 proxy 反复重建，2s 为经验下限。
- **App 常驻内存**：Service+Supervisor+缓冲 **≤60MB**（不含 frpc），Compose 前台 ≤150MB；无位图常驻、日志 400KB 上限、`/api/status` 复用 OkHttp keep-alive 单连接。
- **电量（仅本模块相关）**：探测用短超时（connect 300ms、HTTP 2s）避免长挂起耗电，status 走同一 keep-alive 连接；reload 不频繁（≥2s+批量合并）；RSS 采样仅诊断页打开时按需。保活/Doze/锁归 03，不重复。
- **并发**：所有文件 IO（读 `tunnels.json`、渲染、写盘、解密证书）在 `Dispatchers.IO`，**主线程零 IO**（05 §12.4）；Supervisor 状态用单线程 dispatcher（`Dispatchers.Default.limitedParallelism(1)`）或 `Mutex` 串行化防 Phase 竞态；`FrpcProcess` 读线程是独立 OS 线程不经协程；`reload`/`stop` 用 `Mutex` 保护不可并发。

---

## 9. 与 v0.1 的冲突 / 修正
1. **流量来源（硬冲突）**：v0.1 §7.5 写"新版 `/api/proxy/<name>/traffic`"——**frpc 无此端点**（实测 v0.61/v0.72 源码均无；traffic 是 **frps** 的 `/api/v2/proxies/{name}/traffic`，bytes、day 粒度）。修正：frpc 侧不做流量统计，UI"今日流量"默认"—"；精确流量需连 frps 管理 API（M6+，需用户 frps 凭据），日志解析也拿不到字节数。
2. **`06 §8 M1` 验收**写"`/api/status` 返回 `proxies[].status=running`"——实际是 `{type:[ProxyStatusResp…]}` 对象，**无 `proxies` 键**。请 lead 同步修正 06 该行。
3. **reload 响应**：v0.1 未提；实测 0.61 返回纯文本 `Msg`+HTTP=Code，0.72 返回 200 空 body → 判定须"HTTP 2xx 且 body 无错误文本"，不能只看 HTTP 码。
4. **`/api/config` 读 token**：≤0.52 抹 token 行、≥0.61 明文回吐 → 一律不以它为 token 真源（§1.4/§3.7）。
5. **基线版本**：DESIGN 写"≥0.61"，本册以 **0.72.x** 为基线（`06` 用 `v0.72.0`）；0.61 仍兼容（同 status 形状；reload/config 语义略异）。
6. **"单条重启"语义**：v0.1 §7.4"改单条 3s 内回 ONLINE"——单进程模式下实为"删片段+reload+加回"（~2s，**不重启进程**）；真重启进程影响该进程全部隧道，仅隔离模式有真单条重启。UI 文案要区分（05 §6.3）。
7. **`includes` 相对路径基准**：v0.1 未明确；实测相对 **frpc 进程 CWD**（`filepath.Abs(Dir)`）非配置文件目录 → 必须 `ProcessBuilder.directory(files/frpc)`，否则零 proxy 静默上线（§2.4）。
8. **`enabled` 字段**：frpc 支持 proxy 级 `enabled=false`（`FilterClientConfigurers` 过滤）。v0.1 用改名停用（保留，二者等效）；`extra` 若透传 `enabled` 会与改名双重禁用致语义不清（01 §5.3 已按黑名单/规范化处理）。
9. **`--strict_config` 默认 `true`**（v0.72 CLI），未知字段硬错 → 无未知键时保持严格（尽早暴露渲染 bug），`extra`/`raw` 非空则 `--strict_config=false` 并在 UI 标"含未识别字段，兼容模式运行"（01 §13）。

## 10. 待实测清单
| # | 项 | 验证方法 |
|---|---|---|
| 1 | v0.72 `/api/reload?strictConfig=false` 是否幂等无副作用 | 起 frpc+1 tcp，空改动连发 5 次，观察 status 与连接是否抖动 |
| 2 | 5 条隧道 reload 实际耗时 | `System.nanoTime` 打点，目标 <200ms，定 2s 限流是否过保守 |
| 3 | frpc 单进程 RSS（1/5 条） | `adb shell dumpsys meminfo <pid>` 稳态采样 |
| 4 | `protocol=tcp` 下 SIGTERM 是否 <1s 立即退出（不 graceful） | 起 frpc tcp，`kill -TERM` 计时 |
| 5 | tcp 隧道 `remote_addr` 实际内容 | `curl /api/status` 对照 `serverAddr` |
| 6 | 重连时 `try to connect` 实际频率 | 断网观察 1 分钟行数，定折叠窗口 |
| 7 | `--strict_config=true` 时片段含未知键是否 exit 1 | **✅ 已实测（2026-12-01，0.72.0 Windows）**：config 级未知键 → `json: unknown field "someUnknownKey"` 立即退出；proxy 级 → `decode proxy at index 0: unmarshal ProxyConfig error: json: unknown field "weirdKey"`。**且 `strict_config = false` 写在 toml 里无效**（仍是硬错），必须用 CLI 开关 `--strict-config=false`。基线见 `.bootstrap/live/frpc-cli.json` |
| 8 | `login to server success`/`start proxy success` 在 0.61/0.72 是否一致 | 起 frpc 抓日志核对（状态机 ONLINE 触发依据） |
| 9 | 含 `"`/`\` 的 token 渲染后 `frpc verify` 是否通过 | 构造边界 token |
| 10 | Android 内部存储 `rename` 是否同分区原子 | 查 f2fs/ext4 语义或掉电测试 |
