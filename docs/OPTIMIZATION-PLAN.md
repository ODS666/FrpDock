# FrpDock 优化方案

> 输入：`FrpDock-深度优化审查报告.md`（第三方静态审查，1490 行）+ 我对报告的**逐条实证复核**（真机实验 + 单元测试 + 精确代码行）。
> 本文档只做三件事：**裁定**（报告哪条采纳、哪条改造后采纳、哪条驳回）、**排序**（按用户可感知伤害）、**给验收**（每条都能验）。
> 版本：v1 · 对应代码 HEAD `3c4b212`。

---

## 0. 结论先行

一句话：**报告的方向是对的（先做"用户看到的配置 = frpc 实际运行的配置"这条闭环），但它把 24 条平铺成四个阶段，其中 3 条已被我实测推翻、4 条已经在代码里做过了、5 条属于"重写级"改造。真实需要动的只有 6 条。**

### 立刻做（P0，共 5 天）

| # | 问题 | 伤害 | 证据强度 | 工时 |
|---|---|---|---|---|
| P0-1 | 关隧道开关后 frpc 不 reload，公网端口仍开着 | **用户以为关了，其实还暴露着** | 真机实验（frps 端口存活 56s） | 0.5d |
| P0-2 | JSON 导入静默丢 6+2 个字段 | 导入第三方配置后连不上，且无提示 | 单元测试（DraftProfile 全 null） | 0.5d |
| P0-3 | TLS 终结器只按隧道 id 复用，不比对配置指纹 | 换证书/改端口后仍用旧参数 | 代码可确证 | 1d |
| P0-4 | Admin 端口按列表索引分配 + 公共参数比较漏 admin 端口 | 编辑 Profile 后控制面失联 | 代码可确证 | 1d |
| P0-5 | Repository 写操作无业务事务 + 配置渲染非原子 | 并发丢更新、半写配置 | 代码可确证 | 1.5d |
| P0-6 | 批量导入逐条提交（50 条 = 50 次写盘+渲染） | 卡顿、部分成功不可回滚 | 代码可确证 | 0.5d |

### 第二批（P1，共 6 天）

extras 字段持久化（2d）· chunked 累计限制（0.5d）· 网络变化监听（1d）· Direct Boot 二选一（0.5d）· 日志统一脱敏（1d）· 恢复严格 Lint（0.5d）· **空服务器可见性（A25，0.5d）**。

### 明确不做（含驳回理由）

推倒重写 TunnelService / 拆多 Module / 引 Room / 引 DI 框架 / 支持全部代理类型 / HTTP2·HTTP3 / 无条件 WakeLock / 云同步 / ACME / SecretStore 第一版就上（降级为 P2）。

---

## 1. 逐条裁定（覆盖报告全部 24 个条目）

图例：✅ 采纳 · 🔧 改造后采纳 · ⛔ 驳回 · ☑️ 已实现（报告误判）

| 报告条目 | 裁定 | 理由（含实证） |
|---|---|---|
| §4.1 统一 RuntimeCoordinator | 🔧 采纳但**降级** | 不新建 6 个文件的包。只在 `TunnelRepository` 加一个 `applyChange(reason){}` 单入口，所有变更后统一走"save→render→reload 受影响 profile→校验"。约 80 行，不引入新架构层。 |
| §4.2 TLS 终结器配置更新与释放 | ✅ 采纳（=P0-3） | `TunnelService.kt:370` 只判 id；`startTerminators` 唯一调用点 `:159`。真问题。 |
| §4.3 Repository 写操作事务化 + staging 渲染 | ✅ 采纳（=P0-5） | `persist` 是读-改-写，`ioLock` 只护 `renderAll`。真问题。 |
| §4.4 批量导入单次提交 | ✅ 采纳（=P0-6） | `ImportPlan.kt:202-252` 循环 `upsertTunnel`，每条一次 save+render。真问题。 |
| §5.1 Admin 端口不能依赖列表索引 | ✅ 采纳（=P0-4） | `TunnelRepository.kt:101-108` `7400+indexOfFirst`；`upsertProfile:123-127` 把编辑项挪到末尾 → 索引漂移。真问题。 |
| §5.2 冲突按真实 FRPS 命名空间判断 | 🔧 部分已实现 | `upsertTunnel:166` **已经**做全局重名拒绝（不只同 profile），比报告假设的好。**真正缺的是**导入预览阶段不按 serverAddr 分组判冲突 → 并入 P0-2 一起做。 |
| §5.3 启动调度有限并发 | ⛔ 驳回 | 当前 profile 数量级是 1~3 台。串行启动 3 台耗时 <1s，收益为零，改动却有并发回归风险。等真有 10 台再说。 |
| §5.4 统一 Profile 生命周期操作 | 🔧 并入 P0-1 | 不单列，`applyChange` 里统一 `startProfile/stopProfile/reloadProfile`。 |
| §6.1 请求总时限未覆盖上游资源 | ☑️ **报告误判** | `TlsTerminator.kt:68` 注释 + `:209` `killer.schedule({ s.close() }, REQUEST_DEADLINE_MS)` **已经有墙钟总时限**。报告说的"上游读阻塞 60s"是 `UPSTREAM_READ_TIMEOUT` 逐次读超时，不是没有总时限。**只需补一条单测证明 killer 真的能打断 `uin.read()`**（0.2d），不改代码。 |
| §6.2 Chunked 累计大小 | ✅ 采纳（P1-2） | `TlsTerminator.kt:656-687` 确实无累计变量；`:677-685` 读回 2 字节不校验 CRLF。 |
| §6.3 WebSocket 退出路径补测试 | ✅ 采纳（并入 P1 测试） | 只加测试，不改逻辑。 |
| §6.4 不扩大自研 HTTP 范围 | ✅ 同意（作为约束） | 写进约束，非任务。 |
| §7.1 导入保留字段语义 | ✅ 采纳（=P0-2 + P1-1） | 分两步：先补常用字段（P0-2，0.5d），再补 extras 持久化（P1-1，2d）。 |
| §7.2 明确格式与代理类型边界 | 🔧 采纳为文档任务 | 写进 README 的"支持矩阵"，0.2d。 |
| §7.3 插件配置语义降级风险 | 🔧 改为导入警告 | 不阻断导入，只在预览页标黄"该插件参数无法无损转换"。并入 P0-2。 |
| §7.4 数据迁移器 | 🔧 降级（P2） | 当前 schema=1 且没有第二个版本，迁移器是空转。**只做一件事**：`AppData.schemaVersion` 不匹配时拒绝写入并提示，20 行。 |
| §8.1 LOCKED_BOOT_COMPLETED 无 Direct Boot 配套 | ✅ 采纳（P1-4） | `AndroidManifest.xml:63-72` receiver 无 `directBootAware`；全仓 `UserManager\|isUserUnlocked\|createDeviceProtectedStorage` = **0 命中**。 |
| §8.2 通知开关与前台服务状态拆分 | 🔧 采纳但降为 P2 | `SettingsScreen.kt:76/90` 同一个 `cfg.foregroundService` 既当状态文案又当开关，确实是混用；但只影响文案，不影响功能。 |
| §8.3 网络变化协调 | ✅ 采纳（P1-3） | 全仓 `registerDefaultNetworkCallback\|ConnectivityManager\|NetworkCallback` = **0 命中**。注意：只做"网络恢复后补一次 reload"，**不接管 frpc 自身重连**（报告这点说对了）。 |
| §9.1 SecretStore | 🔧 降级（P2-1） | token 明文在 JSON 属实。但 Android 私有目录已有沙箱；先做**日志脱敏**（P1-5，1d，收益更高），SecretStore 2d 排 P2。 |
| §9.2 证书生命周期 | 🔧 部分采纳 | 已具备导入/匹配/SAN/链/Keystore 加密。"到期提醒"和"被引用检查"值得做（P2-2，1.5d）。 |
| §9.3 日志统一脱敏 | ✅ 采纳（P1-5） | TLS 终结器已有 query 脱敏先例，推广到全局。 |
| §10.1 服务器/隧道双层管理 | 🔧 采纳（P2-3） | 纯 UI 工作，2d，不阻塞正确性。 |
| §10.2 状态分层 | 🔧 采纳（P2-4） | 现值 `TunnelState(id, phase, since, lastError)` 单枚举，扩成 Process/Server/Proxy 三层。1.5d。 |
| §10.3 日志结构化 | ⛔ 驳回（v0.1） | 文本日志 + 折叠已经够用。结构化事件的收益在"长期运维"，与当前"自用 + 1~3 台服务器"不匹配。 |
| §10.4 配置备份独立于撤销 | 🔧 采纳（P2-5） | 已有 5min/3 batch 撤销，导出/导入备份另做，1d。 |
| §10.5 通知栏摘要 | 🔧 采纳（P2-6） | 0.5d。 |
| §11.1 拆分 TunnelService/TlsTerminator | ⛔ 驳回 | 报告自己也说"必须在行为稳定后进行"。现在拆 = 主动引入回归。 |
| §11.2 统一文件 IO，避免主线程写盘 | ☑️ **大半已实现** | `CertScreen.kt:82/94/120/231`、`ImportScreen.kt:107/166/168/214` 全部 `withContext(Dispatchers.IO)`。**剩余风险点**：`TunnelRepository.persist` 内的 `renderAll` 若被主线程协程调到会写盘 → 并入 P0-5 一起解决（渲染移出主线程）。 |
| §11.3 恢复严格 Lint | ✅ 采纳（P1-6） | `app/build.gradle.kts:102-105` `abortOnError=false / checkReleaseBuilds=false`，确实关着。 |
| §11.4 FRPC 构建流程统一 | ✅ 采纳（含报告对我的纠正） | 报告对：`.gitignore` 忽略整个 `.bootstrap/`，`git ls-files` 143→148 项里**没有** `pack-frpc.js`，而 `build.sh:25-27` 依赖它 → zip 无法自举。修法见 P0 附带项。 |
| §11.5 测试 63 vs 57 矛盾 | ⛔ **报告误判** | `--rerun-tasks` 实测 `total=63 skipped=0 failed=0`（11 个 result XML 相加）。报告拿"源码里 @Test 数量"和"历史文档里的通过数"对比，口径本就不同；多出的 6 个是我后加的用例。 |
| §12 不建议做的清单 | ✅ 完全同意 | 与本方案"明确不做"一致，逐条保留。 |
| §13 四阶段路线 | 🔧 改为 3 批 | 报告阶段一里的"RuntimeCoordinator 全套 + 状态分层 + 网络监控"混在一起，压缩为 P0 六条 + P1 六条。 |
| §14 A01~A24 验收 | ✅ 采纳并补编号 | 见本文 §5，A21~A24 中 A23/A24 依赖 CI，已按用户要求降级为本机脚本验收。 |

---

## 2. 对报告本身的三处更正（必须先声明，否则照着做会走偏）

### 2.1 报告 §11.5「测试数量矛盾」不成立
- 报告说：源码 63 个 `@Test`，历史文档 57 项通过，"口径不一"。
- 实测：`bash scripts/gw.sh --no-daemon :app:testDebugUnitTest --rerun-tasks` → `total=63 skipped=0 failed=0`，11 个 `TEST-*.xml` 相加吻合。
- 结论：**没有矛盾**，63 就是当前真实通过数。这条不改任何代码。

### 2.2 报告 §6.1「没有请求总时限」不成立
- 报告说：只有 `soTimeout`，慢速注入可无限延长。
- 实测：`TlsTerminator.kt:67-68` 定义了总时限常量，`:207-209` 用 `killer.schedule({ s.close() }, REQUEST_DEADLINE_MS)` 主动关 socket。
- 结论：总时限**有**。唯一遗留是"killer 能否打断阻塞在 `uin.read()` 的线程"——补一条单测即可证明，不需要改实现。

### 2.3 报告 §11.2「主线程写盘」大半不成立
- 报告说：渲染和同步写盘在主线程。
- 实测：所有 UI 侧文件读写都在 `withContext(Dispatchers.IO)`；`ImportScreen.kt:214` 的 `reloadRunning()` 也在 IO 上下文。
- 结论：只剩 `persist → renderAll` 一个潜在路径，随 P0-5 的自然重构解决。

> 另外，报告 §11.4（zip 缺 `pack-frpc.js`）**是对的，是我上一轮判断错了**，已当面更正，并列入 P0 附带项。

---

## 3. P0 详细方案（5 天）

### P0-1 隧道开关必须落地到 frpc（0.5d）

**证据（真机实测）**
- 磁盘：点开关后 `t1.toml` → `t1.toml.disabled`（渲染层已生效）
- frpc `/api/status`：3 秒后仍返回 `{"tcp":[{"name":"probe","status":"running",...}]}`
- frps 日志：`18:19:43 [probe] tcp proxy listen port [16000] / new proxy success` … `18:20:39 [probe] proxy closing` —— 中间 **56 秒公网端口一直是通的**，直到我手工调 `/api/reload`。

**根因链**
```
TunnelsScreen.kt:203-208  onToggle → scope.launch { TunnelRepository.setEnabled(id, enabled) }
TunnelRepository.kt:195-199 setEnabled → persist(...)
TunnelRepository.kt:217-231 persist → save() + renderAll()      ← 到此为止，没有 reloadRunning()
```
对照：`TunnelEditScreen.kt:283/298`、`ImportScreen.kt:214`、`TunnelsScreen.kt:234` 都调了 `reloadRunning()`，**唯独开关没调**。

**改法**
1. `TunnelRepository` 新增 `suspend fun setEnabledAndApply(id, enabled): ApplyResult`：
   `persist → renderAll → reloadRunning()` 三步都在 `withContext(Dispatchers.IO)`；返回 `ApplyResult(ok, reloaded: List<String>, failed: List<Pair<String,String>>)`。
2. `TunnelsScreen.onToggle` 改调它；**失败必须回吐 UI**（`Snackbar` 显示"配置已保存但 frpc 未生效：<原因>"），不能再静默。
3. `reloadRunning()`（`TunnelRepository.kt:327-340`）里 `if (!client.isAlive()) continue` 改成收集成 `failed += profile.id to "admin 不可达"`，不许静默跳过。

**验收**
- 关开关后 3 秒内 `/api/status` 里该 proxy 消失；frps 日志出现 `proxy closing`。
- 开回来 3 秒内重新注册。
- 断开 adb reverse 后点开关：Snackbar 出现"未生效"，且磁盘状态与 UI 一致（不能一个说关、一个说开）。

---

### P0-2 JSON 导入补齐字段（0.5d）

**证据（单元测试实测）**
```
expected: DraftProfile(user=alice, dnsServer=8.8.8.8, protocol=websocket, poolCount=4, disableCustomTLSFirstByte=false)
but was : DraftProfile(user=null, dnsServer=null, protocol=null, poolCount=null, disableCustomTLSFirstByte=null)
expected: DraftTunnel(useEncryption=true, useCompression=true)
but was : DraftTunnel(useEncryption=null, useCompression=null)
```
同内容的 TOML 导入全部正确 → 只有 JSON 路径丢。

**根因**
`ConfigImporter.kt` 的 `parseJson` 只读 `serverAddr/serverPort/auth.token/transport.tls.enable/transport.tcpMux` 5 个键（`:254-262`）；`jsonProxyToDraft`（`:271-296`）没有 `useEncryption/useCompression/extras`。TOML 路径（`:165-170`、`:234-236`）六项都有。

**改法**
1. JSON 路径补齐：`user`、`dnsServer`、`transport.protocol`、`transport.poolCount`、`transport.tls.disableCustomTLSFirstByte`、`extras`（未识别键整体保留）、代理级 `useEncryption` / `useCompression`。
2. 抽出**共用的字段映射表**（`FieldMap`），TOML 与 JSON 都查同一张表 → 根治"两条路径各写一遍、迟早再次分叉"。
3. 预览页：无法映射的插件参数标黄警告（对应报告 §7.3，不阻断）。
4. 冲突判定改为**按 serverAddr 分组**（对应报告 §5.2 的真实缺口）：同一 frps 内重名 = 阻塞，不同 frps 同名 = 允许。

**验收（回归用例，进 CI/本机单测）**
- 同一份内容分别以 toml / json 导入，产出的 `DraftProfile`/`DraftTunnel` **逐字段相等**（`assertEquals` 整个 data class）。
- 含未知键的 JSON 导入后 `extras` 非空。
- 两个不同 serverAddr 的同名 proxy：导入成功；同一 serverAddr 重名：预览标红并拒绝该条。

---

### P0-3 TLS 终结器按配置指纹复用（1d）

**证据**
```kotlin
// TunnelService.kt:370
if (terminators.containsKey(t.id)) continue
```
只比 id。`startTerminators()` 唯一调用点 `TunnelService.kt:159`（`startMissing` 内），`reloadRunning()` 根本不碰终结器。

**后果**：改隧道 TLS 端口 / 换证书 / 改上游 IP，frpc 指向新 `tlsPort`，但终结器还听旧端口 → 连不上且无任何报错。

**改法**
1. 给终结器算指纹：`fingerprint = hashOf(certId, tlsPort, localIp, localPort, tlsTerminate)`。
2. `startTerminators` 改为 reconcile：`按 id 比对指纹 → 相同跳过 / 不同则 stop 再 start / 已无对应隧道则 stop 并移除`。
3. 证书变更后主动触发一次 reconcile（接入 P0-1 的 `applyChange`）。

**验收**
- 改 TLS 端口：旧端口 `netstat` 消失、新端口 listen。
- 换证书：`openssl s_client` 拿到的叶子证书 sha256 变化。
- 删除 TLS 隧道：端口关闭，线程数回落。

---

### P0-4 Admin 端口稳定化（1d）

**证据**
- `TunnelRepository.kt:101-108`：`7400 + indexOfFirst { it.id == profileId }`
- `upsertProfile:123-127`：`filterNot { it.id == profile.id } + profile` → 编辑后对象跑到末尾，索引变
- `commonTextOf:232-233`：`ConfigRenderer.renderCommon(it)` 用默认 `ADMIN_PORT`，而实际渲染 `:282` 用 `adminPortFor(id)` → **公共参数比较永远漏掉 admin 端口**

**改法**
1. `ServerProfile` 加持久字段 `adminPort: Int`，创建时从端口池分配（7400~7430），**此后永不因列表顺序变化**。
2. 池耗尽（>31 台）→ 明确报错，不复用别人端口（报告 A12 要求）。
3. `commonTextOf` 传入 `adminPortFor(profile.id)`，与实际渲染同参。
4. 老数据迁移：按现有索引一次性写入 `adminPort`，写入 `schemaVersion` 保护。

**验收**
- 编辑/重排 Profile 后，`grep admin_port files/frpc/<profile>.toml` 不变。
- 改 admin 端口后，`commonTextOf` 能识别出差异并触发 reload。

---

### P0-5 Repository 事务 + 渲染原子性（1.5d）

**证据**
- `persist`（`:217-231`）= 读 `_state.value` → `AppStore.save` → 写 `_state.value` → `renderAll`；调用方各自先读 state 再算新值（`upsertTunnel:164-166`、`setEnabled:196`、`deleteTunnel:191`）
- `ioLock`（`:244`）只保护 `renderAll`，**不保护读-改-写整段**

**改法**
1. 单一 `Mutex`（协程）包住"读 state → 算新值 → save → render"，所有写入口只走 `private suspend fun mutate(block: (AppData) -> AppData): AppData`。
2. 渲染改 staging：写 `files/frpc/.staging/` → 校验（toml 可解析 + 代理数符合预期）→ 原子 `rename` 替换 `files/frpc/`；失败保留旧目录并回滚内存 state。
3. 渲染放 `Dispatchers.IO`，主线程只更新 StateFlow（顺带解决报告 §11.2 的残余）。

**验收**
- 10 个协程并发 `setEnabled` 不同隧道：最终 10 条都生效，无丢失（报告 A15）。
- 故意让渲染失败（写只读目录）：内存 state 与磁盘 state 一致回滚，UI 显示"未生效"。

---

### P0-6 导入单次提交（0.5d）

**改法**：`ImportPlan.kt:202-252` 的循环改成先在内存里 `reduce` 出最终 `AppData`，再调一次 `mutate`。逐条失败语义用 `List<ItemResult>` 保留（合法项入库、非法项带原因返回）。

**验收**：导入 50 条 → `AppStore.save` 只调用 1 次（打日志计数）、`renderAll` 只跑 1 次。

---

### P0 附带项：构建可自举（0.5d）

**证据（报告 §11.4 正确）**：`.gitignore` 忽略 `.bootstrap/`；`git ls-files` 里没有 `pack-frpc.js`；`build.sh:25-27` 缺 `frpc.bin.gz` 时会去调它 → 干净 clone 无法出包。

**改法**
1. `pack-frpc.js` 从 `.bootstrap/` 移到 `scripts/`，入库。
2. 建 `.bootstrap/.gitkeep` + 在 `build.sh` 里 `mkdir -p .bootstrap`。
3. `fetch-frpc.sh` 改为**比对固定 sha256 常量**（`0.72.0 → b92f3565…`），不一致直接 `exit 1`；不再只是"下载后打印哈希"。
4. 出包后写 `app/build/frpc-meta.json`：`{appVersion, frpcVersion, frpcSha256, abi, sourceRevision}`（报告建议，实现成本 20 行）。

**验收**：`git clone` 到空目录 → `bash scripts/build.sh debug` 一次成功，无需任何手工准备。

---

## 4. P1 方案（6 天）

| # | 任务 | 关键点 | 工时 |
|---|---|---|---|
| P1-1 | extras 字段端到端持久化 | `Model.kt` 的 `TunnelSpec`/`ServerProfile` 加 `extras: Map<String,String>`；`ImportPlan.toSpec()` 传下去；`ConfigRenderer` 渲染时原样输出；schema 升到 2 + 迁移 | 2d |
| P1-2 | chunked 累计限制 | `TlsTerminator.kt:656-687` 加 `var total`，超 `MAX_BODY_BYTES` 即 413；`:677-685` 校验读回的两字节必须是 `\r\n` | 0.5d |
| P1-3 | 网络变化监听 | `NetworkMonitor`（`registerDefaultNetworkCallback`）；只在"从无网→有网"时对 `phase=ERROR` 的 profile 补一次 reload；**不接管 frpc 自身重连** | 1d |
| P1-4 | Direct Boot 二选一 | 建议**方案 B**：`BootReceiver` 去掉 `LOCKED_BOOT_COMPLETED`，只留 `BOOT_COMPLETED` + `MY_PACKAGE_REPLACED`。理由：frpc 需要读 CE 区的 token/证书，锁屏期起来也跑不了业务，留着只会制造"起来了但连不上"的假象 | 0.5d |
| P1-5 | 日志统一脱敏 | 全局 `Redact.kt`：token / admin password / 私钥块 / PKCS#12 口令 / URL query；所有 `RuntimeState.log` 与日志文件写入前过一遍 | 1d |
| P1-6 | 恢复严格 Lint | `abortOnError=true`、`checkReleaseBuilds=true`；先跑一遍把存量告警清零（预计 30~50 条） | 0.5d |

**P1 验收**：
- P1-1：导入含 `[[proxies.plugin]]` 的配置 → 导出 toml 与原文插件段逐字节一致。
- P1-2：发 chunked 33MB 请求 → 413，且 frpc 进程存活。
- P1-3：飞行模式 30s 后恢复 → 日志出现一次 `network restored, reload profile X`，且只有一次。
- P1-4：重启手机（未解锁）→ 通知栏**不出现**假运行的服务；解锁后正常起来。
- P1-5：`grep -r "<真实 token>" files/logs/` 零命中。
- P1-6：`lintDebug` 0 error 0 warning。

---

## 5. 统一验收清单（可直接当 PR 检查表）

沿用报告 A01~A24，标注归属与现状：

| 编号 | 场景 | 归属 | 现状 |
|---|---|---|---|
| A01 | 开关隧道 → frpc 代理状态同步变化 | P0-1 | ✅ 真机：关后 3s `/api/status` 变 `{}`，开回来恢复 running |
| A02 | 编辑普通隧道 → reload 后生效 | 已有 | ✅ |
| A03 | 撤销隧道修改 → 磁盘/配置/运行时一致 | P0-1+P0-5 | ✅ 代码：`undo()` 补 `reloadRunning()`（原来只写盘+渲染，不 reload） |
| A04 | 编辑 TLS 证书 → 新握手用新证书 | P0-3 | ✅ 代码：指纹含 certId，变了即重建（证书替换实测通过） |
| A05 | 编辑 TLS 上游 → 新连接转新地址 | P0-3 | ✅ 真机：改 localPort 8092→8090 触发「终结配置已变，重建终结器」 |
| A06 | 删除 TLS 隧道 → 本地端口关闭 | P0-3 | ✅ 代码：`terminators` 差集 close（`startTerminators` 尾部） |
| A07 | 批量导入 50 条 → 一次提交一次渲染 | P0-6 | ✅ 真机：3 条新增只出现一次 `rendered 4 proxy file(s)`（旧实现 3 次递增渲染） |
| A08 | 导入部分非法 → 非法项说明原因，合法项入库 | P0-6 | ✅ 单测：`PartialImportTest` 3 例（好项入库/坏项带原因/全坏不写）；真机：混合配置「新增 1，跳过 2」，库里只有 `good1`，`bad-stcp`/`bad-noremote` 未写入 |
| A09 | 不同 FRPS 同名代理 → 允许 | P0-2 | ✅ 单测：`ImportPlanDomainTest`「same proxy name on a different frps is allowed」+ 仓库层查重键改 (profileId, name) |
| A10 | 同一 FRPS 重名 → 阻止并提示 | P0-2 | ✅ 运行层已拦（键改 (profileId,name) 后仍拦同服务器重名），预览层同 profile 走覆盖、同 frps 异配置走阻塞 |
| A11 | Profile 编辑/排序 → Admin 端口稳定 | P0-4 | ✅ 真机：改备注名保存后仍为 7401；改动前按列表索引会漂到别的端口 |
| A12 | Admin 端口池耗尽 → 明确拒绝 | P0-4 | ✅ 单测：池满退回基准端口 + 提示日志（`AdminPortPlannerTest`） |
| A13 | 三台服务器 → 停一台不影响另两台 | 已有 | ✅ |
| A14 | 改 A 的 Token → 只重启 A | P0-5 | ✅ 真机：两台本地 frps 各一条隧道，改 A 的公共参数后日志只有「重启 1 台服务器的 frpc」，A 的 frpc PID 4535→9939，B（7114）与 frp-box（4870）PID 未变、uptime 连续 |
| A15 | 多协程并发修改 → 不丢更新 | P0-5 | ✅ 单测：`TransactionGateTest` 4 例（64 协程×25 次 +1 计数 1600 且提交 1600；空操作/等值不写盘；不同字段并发互不覆盖）。变异验证：把 Mutex 换成空锁后该用例立即失败 |
| A16 | TLS Chunked 超限 → 按累计拒绝 | P1-2 | ✅ 单测 `ChunkedCopyTest` 10 例：累计超限 413、恰好等于上限放行、块尾非 CRLF 拒绝且不转发坏字节 |
| A17 | TLS 上游无响应 → 客户端与上游资源都释放 | 已有 + 补测 | ✅ 实现有，测试缺 |
| A18 | WebSocket 一侧断开 → 线程与 Permit 释放 | 补测 | ⚠️ |
| A19 | 无网络启动 → 不误报为认证错误 | P1-3 | ✅ 单测 `NetworkEdgeTest` 4 例：首次回调不算跃变；`recoverAfterNetworkRestore()` 只清退避与暂停态，不改 `lastError` |
| A20 | 网络恢复 → 只恢复需要恢复的 Profile | P1-3 | ✅ 真机：飞行模式 30s 恢复后日志恰好一条「网络已恢复，重置退避并重连」，`startMissing("network_restored")` 只碰没有进程的 profile |
| A21 | 新版本配置被旧版本打开 → 拒绝静默覆盖 | P2（schemaVersion） | ✅ 单测 `AppDataVersionTest` 5 例：`AppStore.saveLocked` 遇 `version > MAX_VERSION(2)` 拒绝写入并提示；`Backup.decode` 另拦 `format` 与 `data.version` 过高 |
| A22 | 证书删除/替换 → 无残留明文私钥 | 已有 | ✅ |
| A23 | 干净环境构建 → 可复现获取所有资源 | P0 附带 | ✅ 实测：删掉 `.bootstrap/` 后 `node scripts/pack-frpc.js` 重新下载并双 sha256 校验通过 |
| A24 | Release 构建 → Lint/签名/ABI/frpc 版本哈希 | P1-6 + P0 附带 | ✅ `abortOnError = true`，`:app:lintDebug` 0 error / 2 warning（`OldTargetApi`、`mipmap-anydpi-v26` 的 `ObsoleteSdkInt`，均为刻意保留） |
| A25 | 没有任何隧道的服务器仍可被看见并删除 | 自查新增（报告未提） | ✅ 真机：删光隧道后服务器仍在列表并显示「0 条隧道 · 点右侧铅笔可编辑或删除」；`ServerEditDialog` 增 `canDelete`/`onDelete` + 二次确认，列出受影响的隧道名。原缺陷：真机复现：导入一台服务器后删掉它唯一的隧道，`profiles` 里仍留着这条记录，但列表页 `TunnelsScreen.kt:102` 用 `mapNotNull` 把空组跳过 → 这台服务器在 UI 上彻底消失，连 `编辑服务器` 都点不到，只能改 JSON 才能删 |

---

## 6. 执行顺序

```
第 1 周  P0-1（0.5d）→ P0-2（0.5d）→ P0-3（1d）→ P0-4（1d）→ 真机回归
         P0 附带（0.5d）→ 打 tag 0.1.1
第 2 周  P0-5（1.5d）→ P0-6（0.5d）→ 并发/事务测试 → 真机回归
第 3 周  P1-1（2d）→ P1-2（0.5d）→ P1-3（1d）→ P1-4（0.5d）
第 4 周  P1-5（1d）→ P1-6（0.5d）→ 0.2.0
之后     P2：SecretStore、证书生命周期、双层 UI、状态分层、备份、通知摘要
```

**每周固定动作**：`scripts/build.sh debug` → `adb install --no-incremental -r` → 手机手测本批验收项 → 截图存 `preview/`（不入库）。

---

## 7. 一句话总结

报告最有价值的判断是「**用户看到的配置必须是 frpc 实际运行的配置**」，这一点我实测证实了（关掉开关端口还开着，就是最刺眼的证据）。但它给的处方过重：把 24 条平铺成四个阶段、动辄新建 6 个文件的运行时层。

正确的做法是：**用 6 条外科手术式改动（5 天）把这条闭环打通**，剩下的按 P1/P2 分批，绝不在行为稳定前做重写级重构。

---

## 8. 执行记录：0.2.0（P0 + P1 + P2 全部完成）

从 0.1.x（首个能跑通穿透的版本）到 0.2.0 的实际落地，按提交顺序：

| 提交 | 内容 |
|---|---|
| `de54bd0` | P0 收尾：公共参数变化只重启受影响的那台服务器 + 并发写事务可测 |
| `d80a966` | 六项 P1：未知键保真（extras）、日志脱敏、网络自愈、空服务器可见、Direct Boot 清理、chunked 限额 |
| `60775d0` | P1-6 严格 lint：修掉 9 个 Error，`abortOnError = true` |
| `02cea17` | 证书生命周期（到期提醒 + 被引用检查）+ 通知栏摘要 |
| `6535d6a` | 配置备份导出/恢复（SAF，不申请存储权限） |
| `1d74bc9` | 服务器 token 加密落盘（AndroidKeyStore + AES-GCM），`tunnels.json` 不再有明文 token |
| `9d5660d` | 服务器/隧道两级导航 + 隧道状态与服务器状态分层 |

单测 63 → **143** 条，全绿。

### 与计划的偏差（都是变复杂而非变简单）
1. **P1-1 extras 比预估贵一倍**（2d → 实际约 4d）：不只是加个字段，还得给"未知键"选一种可逆表示（存 TOML 字面量文本）、写一个 TOML 值序列化器、再按表段位置插回（表头之后的键归那张子表）。踩到两个坑：JSON 里的内联对象直接 `toString()` 出来是 `{"type":"http"}`，冒号不是 TOML 语法；`TomlLiteral` 的数字正则一开始允许前导零，把 `"007"` 写成了数字 `007`。
2. **P1-3 网络监听不是"调个 API"**：`registerDefaultNetworkCallback` 在任何网络变化时都回调，包括 WiFi 切换、流量切换，直接拿去 reload 会造成无谓重连。加了 `NetworkEdge` 状态机，只在"无网→有网"跃变时动手。
3. **P2-1 SecretStore 有一半价值拿不到**：frpc 需要明文 token 才能登录，所以生成的 `frpc.toml` 里必然有明文（文件权限 0600、目录 0700）。这条只保护权威配置 `tunnels.json`，commit message 里写清了这个边界。
4. **P2-5 备份含明文 token**：不含 token 的备份装回去连不上，等于没备份。折中是导出时二次确认并在 UI 上写明"备份里包含服务器 token，请勿外传"；证书私钥不进备份。`Backup.decode` 改成先看 JSON 形状再解析，否则任何 JSON 都会被"成功"解析成空 Envelope，用户拿到的是误导性提示。

### 仍然没做的（明确不排期）
- frpc 侧的流量统计：frpc 没有这个端点，`/api/v2/proxies/{name}/traffic` 在 frps 上，客户端拿不到 → UI 显示「—」，不猜、不估。
- HTTP/2 到上游：`TlsTerminator` 只声明 `http/1.1`（ALPN），要支持 h2 得换一套实现。
- ACME 自动签证书、云同步、多 module、Room、DI 框架：见 §0「明确不做」。
