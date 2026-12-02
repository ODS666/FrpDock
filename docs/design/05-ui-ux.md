# 05 · UI/UX 设计（Jetpack Compose / Material3）
> 补齐 `DESIGN.md`(v0.1) 缺失的界面层。上游契约不改：术语（ServerProfile / TunnelSpec / TunnelState / Phase / ImportPreview / Decision / CertEntry）、唯一真相 `files/config/tunnels.json`、frpc admin `127.0.0.1:7400`。读者是写 Compose 的人，冲突处见 §13。每节按「决策 → 理由 → 失败模式」。

## 0. 界面主张与三条禁忌
**仪表盘式的工具，不是卡片式消费级 App。** 等宽数字承载端口/流量/时长，单一青灰主色承载"可点"，状态靠「形状 + 中文词 + 一个色相」三重编码；卡片只在需要分组时出现。分层仅两层：`bg`(#FAFAFA/#12151A)、`surface`(#FFFFFF/#1B1F26) + 1dp 描边；阴影只给浮层。

| # | 禁忌 | 违反后果 |
|---|---|---|
| 1 | 紫粉渐变、装饰插画、大面积主色底 | 主色被背景吃掉，"可点"失去唯一信号；深色下对比度不可控 |
| 2 | 开 Material You 动态取色（写死 `dynamicColor = false`） | 壁纸取色把 online 绿推成"壁纸绿"，四态语义漂移、截图不可复现 |
| 3 | 给每张卡片加 elevation | 滚动时阴影叠成脏灰边；100 条时 overdraw 掉帧 |

## 1. 信息架构与导航
**决策：一级用底部导航 4 项，不用抽屉。** 4 项且"现在几条挂着"必须一眼可见——抽屉关闭时完全不可见且多一次触达；4 项未超 M3 的 5 项上限。**失败模式**：改顶部 Tab 会在竖屏与顶栏抢位置（截断隧道名）。

```
tunnels ─┬─ tunnel/{id} ─ tunnel/{id}/edit    certs ─┬─ cert/{id} ─ cert/{id}/rotate
         └─ import（独立栈，隐藏底栏）        └───────┘
logs(可带 tunnelId) · settings ─┬─ settings/diagnostics ─ settings/backup ─ onboarding(首启)
```

| route | 参数 | 栈 | 底栏 | 返回栈行为 |
|---|---|---|---|---|
| `tunnels` / `certs` | — | 根 | 显示 | 再按返回退出 App（不拦截） |
| `tunnel/{tunnelId}` / `cert/{certId}` | String | 一级 | 显示 | 回列表并保留滚动位置 |
| `tunnel/{tunnelId}/edit` | String | 二级 | 隐藏 | 有未保存改动 → 确认弹窗 |
| `logs?tunnelId={id}` | 可选 | 日志根 | 显示 | 从详情进入时返回到详情 |
| `settings` + `/diagnostics` `/backup` | — | 设置 | 显示 | 逐级回设置 |
| `import/{source,preview,decisions,apply}` | — | **导入栈** | 隐藏 | 见 §5 |
| `onboarding` | — | 全局 | 隐藏 | 首启必过，`popUpTo(0)` 清栈 |

切 tab 统一：`popUpTo(startDestination){saveState=true}` + `launchSingleTop` + `restoreState`。

**导入向导必须独立返回栈。** 理由：向导横跨"隧道列表"与"证书库"两入口（导入可能顺带导入证书），挂在隧道栈里从证书页进入时返回会落到隧道列表，心智断裂；且中途退出必须整批放弃。做法：`navigation(startDestination="import/source", route="import")` 嵌套图，退出 `popBackStack("import", inclusive=true)` 一次清干净。**中途退出必须确认**：返回键/取消在 1~2 步直接退出（无状态可丢），在 3~4 步弹 `import_exit_confirm`（两条按钮「继续导入」/「退出」），**系统手势返回同路径**——只拦 `BackHandler` 不拦手势会漏。**失败模式**：第 4 步被系统回收 → `SavedStateHandle` 存 `source`/`decisions`；重进查 `batchId` 是否已提交，已提交直接展示结果页，未提交回第 3 步提示"上次应用没完成"。

## 2. UiState 建模
### 2.1 三态统一 `Loadable` + 空态外置
```kotlin
sealed interface Loadable<out T> {
  data object Loading : Loadable<Nothing>
  data class Ready<T>(val value: T, val refreshedAt: Instant? = null, val stale: Boolean = false) : Loadable<T>
  data class Failed(val error: UiError) : Loadable<Nothing>
}
data class UiError(val code: ErrorCode, val detail: String?, val retryable: Boolean, val action: ErrorAction? = null)
enum class ErrorAction { RETRY, OPEN_DIAGNOSTICS, OPEN_SETTINGS, IMPORT }
```
**空态不放进 `Loadable`**：空列表是"有内容的界面"，需要 CTA 与格式说明；塞进 `Failed` 会逼每个空态伪造错误码、把"空/错"埋点混在一起。空态由 payload 表达（`TunnelsState.isEmpty`）。**失败模式**：忘判 `isEmpty` 就 `items(list)` 得到白屏——用 `when` 穷举三态 + 空分支。`stale = true` 表示"刷新失败但保留内容"：顶部细条变琥珀 + "数据 12 秒前"。

### 2.2 顶层与各屏 State
```kotlin
data class UiState(val boot: Loadable<AppMeta> = Loadable.Loading, val tunnels: TunnelsState = TunnelsState(),
  val certs: CertsState = CertsState(), val logs: LogsState = LogsState(), val settings: SettingsState = SettingsState(),
  val wizard: ImportWizardState? = null, val diagnostics: DiagnosticsState = DiagnosticsState())
// 没有 runtime、没有 effects，见 2.4 / 2.6。
data class TunnelsState(val phase: Loadable<Unit> = Loadable.Loading, val profiles: List<ServerProfile> = emptyList(),
  val tunnels: List<TunnelSpec> = emptyList(), val pendingToggles: Set<String> = emptySet(),
  val filter: TunnelFilter = TunnelFilter.All, val query: String = "", val lastBatch: ImportBatch? = null
) { val isEmpty get() = phase is Loadable.Ready && tunnels.isEmpty() }

data class CertsState(val phase: Loadable<Unit> = Loadable.Loading, val entries: List<CertEntry> = emptyList(),
  val usage: Map<String, List<String>> = emptyMap())   // certId -> tunnelId[]
data class LogsState(val tail: List<LogLine> = emptyList(),  // 上屏最多 500 行；缓冲 2000
  val bufferLimit: Int = 2000, val dropped: Int = 0, val follow: Boolean = true,
  val tunnelId: String? = null, val minLevel: LogLevel = LogLevel.INFO,
  val query: String = "", val matches: List<Long> = emptyList())   // 命中行 seq

data class SettingsState(val autoStart: Boolean = false, val isolationMode: Boolean = false,
  val ignoredBatteryOptimizations: Boolean = false, val locale: String = "zh-CN",
  val theme: ThemeMode = ThemeMode.System, val proxyCount: Int = 1)
```

### 2.3 Intent（唯一入口）
```kotlin
sealed interface Intent {
  data class Load(val reason: LoadReason) : Intent
  data class ToggleTunnel(val id: String, val target: Boolean) : Intent   // 乐观更新入口
  data class FixTunnel(val id: String, val patch: TunnelPatch) : Intent
  data class ImportStart(val source: ImportSource) : Intent
  data class ImportParsed(val preview: ImportPreview) : Intent
  data class ImportDecide(val draftKey: String, val decision: Decision) : Intent
  data class ImportCommit(val decisions: Map<String, Decision>) : Intent
  data class ImportUndo(val batchId: String) : Intent
  // LogFilter/LogFollow/LogExport/CertImport/CertDelete/CertRotate/RunDiagnostics/SaveSettings… 同构，一行一个 data class
}
```
全部由 `dispatch(intent)` 消费，内部 `viewModelScope.launch`。**禁止** Composable 直接调 Repository / Supervisor。

### 2.4 为什么 ViewModel 不持有 Runtime
| 做法 | 失败模式 |
|---|---|
| ViewModel 持有 `FrpcSupervisor` | 进程被系统杀掉后 ViewModel 仍说在线——UI 与真实 frpc 脱钩，点"停止"没反应 |
| ViewModel 里起 frpc 进程 | 与 Service 首启 / `START_STICKY` 重启路径并存，两个 frpc 抢 7400 |
| ✅ 只订阅 `RuntimeBridge.runtime: StateFlow<RuntimeSnapshot>` | 进程状态唯一来源是常驻 Service，ViewModel 只是投影 |

`RuntimeSnapshot = data class(map: Map<String, TunnelState>, sampledAt: Instant)`；`runtime` 单独暴露，**不进 `UiState`**（10s 变一次，不该让整棵 `UiState` 消费者一起重组）。

### 2.5 不闪屏的局部刷新
**决策：`key` + `contentType` + 按 id 合并运行时状态，绝不整表替换。**

```kotlin
LazyColumn(state = listState) {
  tunnels.groupBy { it.profileId }.forEach { (pid, group) ->
    stickyHeader(key = "h:$pid") { ProfileHeader(profiles[pid]!!) }
    items(group, key = { it.id }, contentType = { "tunnel" }) { t ->
      TunnelCard(spec = t, runtime = runtime.snapshot[t.id])   // 唯一读 runtime 的一层
    }
  }
}
val summary by remember(runtime) { derivedStateOf { runtime.onlineCount() } }
```
- `TunnelState` 不可变 data class，未变 item 走 Compose skipping，不重组；**禁止** `items(list.reversed())` / `items(list.sortedBy{...})`——每次重组新建 list，即使 key 相同也触发多重量测，排序在 ViewModel 里做成稳定列表。
- 滚动位置靠稳定 key + 提升到 Screen 层的 `rememberLazyListState()`。

### 2.6 一次性事件用 Channel，不进 UiState
Snackbar / 跳页 / 震动走 `Channel<UiEffect>(BUFFERED)`，Screen 里 `LaunchedEffect(Unit){ effects.collect{} }`——放进 `UiState` 会在旋转后重放（转个屏又弹一次"已撤销导入"）。**失败模式**：Channel 在配置变更瞬间会丢事件；"必须送达"的（导入失败）改状态驱动（结果留在 `ImportWizardState.result`），Channel 只承载可丢提示。

## 3. 屏幕总览
| 屏 | 核心组件 | 空态 | 加载态 | 错误态 |
|---|---|---|---|---|
| 隧道列表 | `LazyColumn` + `TunnelCard` + `ProfileHeader` | "还没有隧道" + 导入 CTA + 格式说明 | 3 条骨架卡（88dp，无 shimmer） | 整屏错误 + `Retry` + "打开诊断" |
| 隧道详情 | 状态带 + 键值表 + 底部操作条 | — | 5 行骨架 | 单区块降级："原始片段读取失败" |
| 导入向导 | `Stepper(4)` + 内容区 + 底部双按钮 | 第 3 步全跳过 → "未选中任何条目" | 进度条 + "已读 12 KB" | 步内错误条 + 行号定位 |
| 证书列表/详情 | `LazyColumn` + `CertItem`；链可视化 | "证书库为空" + 支持格式 | 2 条骨架 | 私钥解密失败 → "重导这张证书" |
| 日志 | 过滤条 + `LazyColumn` + 跟随按钮 | "还没有日志" | 首帧直出，不阻塞 | 缓冲溢出提示 |
| 诊断 | 6 项检查（每项 3 态）+ 报告区 | — | 逐项 300ms 出现（真实时序） | 单项失败不影响其余 |
| 设置 | 分组列表 + 开关 + 引导入口 | — | DataStore < 16ms，不显示 loading | 权限被拒 → 行内提示 + 去系统设置 |

## 4. 线框图（六张，层级 ①②③，触达区标 `[ ]`）
```
┌──────────────────────────────────────────┐
│ FrpDock        3/5 在线    [⌕48] [⋮48]   │ 顶栏 56dp
│ 家里 NAS · frps.example.com              │ sticky 头 40dp
│ ①● 博客      https    ② 2h13m            │
│ ② blog.example.com → 127.0.0.1:8080      │ 等宽 13sp
│ ③ ≈12.4MB↓ 3.1MB↑          [◉48] ④⑤     │ 卡 88dp 距 8
│ ①◐ NAS 面板  tcp      ② 重连 8s          │
│ ② :6022 → 127.0.0.1:9000   [◉48]         │
│ ①○ 打印机（停用）tcp      · 已停用        │
│ [隧道48][证书48][日志48][设置48]         │ 底栏 80dp
└──────────────────────────────────────────┘
【4.1 隧道列表】① 名称15sp/500 ② 类型+远端/本地等宽13sp ③ 流量 ④状态词 ⑤开关
开关 48dp 独立热区（视觉40+外扩4），与整卡点击互不相交

┌──────────────────────────────────────────┐
│ [←48] 博客                    [⟳48][⋮48] │
│ ③ ● 在线 · 2h13m · ≈12.4MB↓ 3.1MB↑       │ 状态带 56dp
│ 连接                                     │ 段落标题 12sp 次级色
│  127.0.0.1:8080 → blog.example.com:443   │ 等宽，长按复制
│  类型/代理名  https / blog               │
│  公网端口     443（方案A由vhost）        │ ④ 方案B必填
│ TLS 终结 由 frpc 插件终结（证书 c_blog）›│ 整行可点→证书详情
│ 最近错误 （无）      最近日志 [查看48]   │
│ 高级     原始 TOML 片段          [查看]  │
│ [ 停用48 ]    [ 重载48 ]    [ 编辑48 ]   │ 操作条 64dp 常驻 ⑤ 【4.2 隧道详情】
└──────────────────────────────────────────┘

┌──────────────────────────────────────────┐
│ [←48] 导入 2/4 · 预览              [取消] │
│ ■■□□  步骤条（4 段，当前段 4dp）         │
│ ① 来源 frpc.ini · 识别为 ini（0.4x）     │
│   1 服务端 · 3 隧道 · 2 警告             │
│ ▾ 服务器 家里 NAS  frps.example.com:7000 │ ② 可折叠
│ ②  token ✓ 已识别   tls ✓ 开启           │
│ ▾ 隧道                                    │
│ 1 博客 https blog.example.com :8080      │
│ 2 面板 tcp   :6022 → :9000               │
│ 3 nas  tcp   :6023 → :5000      ⚠        │
│ ③ ⚠ 本地端口 5000 无监听（不影响导入）   │ 行内原因 13sp
│ ④ ⚠ https2http 引用的证书改为证书库条目  │ Alert 条 40dp
│      [ 上一步48 ]      [ 下一步48 ]      │ ⑤ 主钮在右 【4.3 预览】
└──────────────────────────────────────────┘

┌──────────────────────────────────────────┐
│ [←48] 导入 3/4 · 逐条决策     [全部跳过] │
│ ① 1 条阻塞冲突 · 当前可应用 2/3          │ 汇总条，粘性
│ 博客  blog.example.com                   │
│ ② 冲突：域名已被「旧博客」占用            │
│ ⛔ 阻塞，必须人工决定                    │ 形状+文字，不只靠红
│ [新增48][覆盖48][改名48][跳过48]         │ ③ 分段按钮，横向可滚
│ 面板  :6022 → :9000        [✓ 新增]      │ 已决定收起为一行
│ 已有 2 项待决定           [ 应用48 ] ⛔  │ ④ 有阻塞禁用 【4.4 决策】
└──────────────────────────────────────────┘

┌──────────────────────────────────────────┐
│ 证书库                3 张      [＋导入] │
│ ① ✓ blog.example.com        有效 · 210d  │ ①按到期紧迫度排序
│ ⚠ *.nas.example.com 2域名  14 天后到期   │ ②到期：警告色 + ⚠
│ ✕ old.example.com          已过期 32d    │
│ ┌─ *.nas.example.com ──────────────────┐ │ 竖屏 BottomSheet
│ │ ③ 自签 · EC P-256 · 2 域名           │ │ ≥600dp 改右侧380
│ │ ④ 2026-02-01 ────●────── 2026-12-15  │ │ 有效期刻度条
│ │ 链 叶子 *.nas.example.com            │ │ 竖排三节点1dp连线
│ │  │ 中间 CA NAS-Root-Intermediate     │ │
│ │  │ 根（自签，未入系统信任库）⑤       │ │ ⑤ 解释浏览器报警
│ │ 引用：NAS 面板（方案A）          ›   │ │ 点击跳隧道
│ │ [替换48][导出公钥48][删除48]         │ │
│ └──────────────────────────────────────┘ │ 【4.5 证书】
└──────────────────────────────────────────┘

┌──────────────────────────────────────────┐
│ [←48] 诊断        [重跑48]     [复制48]  │
│ ① ✓ frpc 进程  pid 24118 · 0.61.1 · 42m  │ 每项 72dp
│ ✓ admin API    127.0.0.1:7400 · 12ms     │
│ ✓ frps 可达    frps.example.com:7000·88ms│
│ ✕ 本地端口 8080 无监听                   │
│  ② 先在本机启动服务，或改到有监听的端口  │ 原因+下一步 13sp
│ ⚠ 证书 c_blog  14 天后到期               │
│   在证书页替换，避免到期后 HTTPS 失败    │
│ ✓ 前台服务     specialUse · 已豁免电池   │
│ ③ 纯文本报告（可复制/分享）       [展开] │ 折叠区 【4.6 诊断】
└──────────────────────────────────────────┘
```

## 5. 导入向导：四步契约
| 步 | 界面元素 | 校验时机 | 可返回 | 失败表现 |
|---|---|---|---|---|
| 1 选源 | 6 瓷砖（文件/粘贴/剪贴板/URL/二维码/备份）；选中显示"识别为 ini（0.4x）" | 点"下一步"才 `sniff`+`parse`；粘贴框只实时判空 | ✅ 自由（无状态可丢） | 停在 1，错误条给**行号 + 该行原文** |
| 2 预览 | 步骤条、来源摘要、服务器卡（token/tls 折叠）、隧道清单、警告条 | 进入即异步 `ImportPreview`；端口探测 300ms/个，并发 4 | ✅ 回 1（丢弃解析结果） | `parseErrors` 非空 → "下一步"禁用；仅警告可继续 |
| 3 决策 | 每条 draft 一决策组（ADD/OVERWRITE/RENAME/SKIP）；阻塞冲突置顶 | 每次点决策即时重算 `blockers` | ✅ 回 2 且**保留** decisions | 有阻塞 → "应用"禁用 + "N 条阻塞" |
| 4 应用 | 进度（写入 i/N）+ 结果清单（成功/失败分开） | — | ❌ 不可回退 | 见 5.1 |

| 冲突类型 | 默认决策 | 可改 |
|---|---|---|
| 无冲突 | `ADD` | 是 |
| `proxyName` 重名 | `SKIP` | OVERWRITE / RENAME |
| `customDomains` 交集 | **无默认**，强制人工 | 四选一 |
| `remotePort` 重复 | `SKIP` | OVERWRITE（一键采纳换端口建议） |
| `localPort` 无监听 | `ADD` + 警告 | 可 SKIP |

"全部跳过"是逃生口，永远可用、不二次确认（撤销窗口内仍能 `Undo`）。

### 5.1 失败回滚：数据层原子，运行时逐条（决策）
放弃纯"逐条应用"，也放弃纯"全部原子"，拆两阶段：

| 阶段 | 实现 | 失败处理 |
|---|---|---|
| A 写库 | 生成 `tunnels.json.new` → 校验（schema + 引用的 certId 存在）→ `rename` 原子替换，留 `tunnels.json.bak.<batchId>` | 失败 = **库完全未变**，`import_apply_failed`，可整批重试 |
| B 渲染+reload | 重写 `proxies.d/*.toml` → `GET /api/reload` | 失败 = 库已变但隧道未生效 → **逐条失败清单**，每条可单条重试 |

**理由**：文件级原子替换是唯一能保证库不半新半旧的手段（`tunnels.json` 是唯一真相，半写直接毁配置）。而 reload 后的运行时失败**无法真正回滚**——旧配置已被 frpc 载入替换，强行回写旧文件再 reload 会造成"UI 说恢复了、frpc 又重连一次"的假象，还会冲掉用户其他改动；所以运行时只承诺**可见 + 可单条重试**。**撤销语义**：仅成功后 5 分钟内。`ImportBatch(id, at, addedIds, overwrittenIds, backupPath)` 存 `lastBatch`；`ImportUndo` → 回写备份 → reload → 清 `lastBatch`（OVERWRITE 的旧条目随备份复活）。超时或 App 重启 → `lastBatch = null`，文案 `import_undo_window_expired`。**不做无限期撤销**：备份只留最近 3 个 batch。

## 6. 隧道卡片
### 6.1 信息密度分级
| 层级 | 内容 | 触发 |
|---|---|---|
| 列表态（4 项） | 名称 / 类型+远端（域名或 `:端口`）/ 本地目标 / 状态（形状+词+开关） | 始终，卡高 88dp |
| 展开态（+5 项） | 最近错误首行、profile 名、加密/压缩标记、上次状态变化、**流量位（显示「—」）** | 点卡右侧 `⌄` 就地展开，168dp |
| 详情页 | 全部 + 原始 TOML + 关联证书 + 单条日志 | 点卡片主体 |

**理由**：手机上"将就操作"意味着一屏要看到多条隧道是否在线，列表只留能回答"这条是什么、通没通"的 4 项；流量与错误"要诊断时才看"，就地展开省一次导航。

**流量位的硬约束（跨册裁决 C4）**：frpc **没有**代理级流量端点，日志里也只有 `proxy added/removed` 这类事件、**没有字节数**，所以"由日志推算"这条路不存在。UI 必须显示「—」并给一句解释（"frpc 不提供流量统计"），**禁止**显示 `0 B`（那是错误信息）也**禁止**显示 `≈`（暗示有近似值，实际没有）。要精确流量只能连 frps 管理 API（M6+ 可选）。

### 6.2 状态颜色 + 形状（双编码，色盲友好）
| Phase | 形状 | 浅色 | 深色 | 文字 | 动效 |
|---|---|---|---|---|---|
| ONLINE | ● 实心圆 8dp | #146C43 | #4ADE80 | 在线 | 无（稳定态不动） |
| STARTING | ◔ 半环 | #8A5A00 | #F5B942 | 正在启动 | 900ms 旋转 |
| RECONNECTING | ◐ 半环（缺口对侧） | #8A5A00 | #F5B942 | 重连中 8s | 1.6s 慢速旋转 |
| FAILED | ■ 实心方块 + 内嵌 ✕ | #B3261E | #FF6B6B | 失败 | 无 |
| DISABLED | ○ 空心环 1.5dp | #5F6672 | #A8AEB8 | 已停用 | 无 |

STARTING 与 RECONNECTING 同色是**有意**：对用户含义都是"还在等"，区别在文案与已持续秒数。

### 6.3 快捷开关：乐观更新 + 失败回滚
```
点开关 → 立即置位（pendingToggles += id）→ Intent.ToggleTunnel
  ├─ reload 成功（< 2s）→ 清 pending，状态交给 runtime（不直接改 UI 的 phase）
  ├─ 失败/5s 超时 → 回退原值 + Snackbar（tunnel_toggle_failed，带"看诊断"）
  └─ 期间开关 disabled（1.2s 防抖），避免连点多次 reload
```
**为什么不等 reload 再置位**：正常 < 200ms，但 frpc 忙时 1~2s，等结果会让开关"粘手"。**为什么必须回滚而不是重试**：不滚回会让用户以为已停用而隧道仍在跑——涉及"暴露面"的错误陈述，比多一次点击严重。`pending` 态在原位叠 12dp 进度圈，**不换控件**（避免布局跳动）。

## 7. 其余四屏要点
### 7.1 日志
| 项 | 决策 | 理由 |
|---|---|---|
| 缓冲 | Supervisor `ArrayDeque` 2000 行；UI 只订最后 500 行 | 一次重组 2000 行掉帧 |
| 过滤 | 隧道下拉 / 级别 Segmented（INFO·WARN·ERROR）/ 搜索（防抖 300ms） | 隧道过滤最高频（"某条为什么挂"） |
| 跟随 | 默认跟随；手指一滑即脱钩（`isScrollInProgress && !canScrollForward`） | 纯自动滚动会在回看时"又跳回去" |
| 回底 | 脱钩时右下角 `↓ 最新` FAB + "↓ 12 条新日志"角标 | 一键恢复跟随，不用拖到底 |
| 溢出/导出 | `dropped > 0` 首行灰字"更早的 N 行已丢弃（缓冲 2000）"；导出 `ACTION_SEND` + text/plain，默认打码 token/口令 | 不假装日志完整；与 DESIGN.md §10 一致 |

行渲染：`HH:mm:ss.SSS`（等宽 11sp 次级色）+ 单字符级别 + 正文（可折行，`SelectionContainer` 可选中复制）。**不做语法高亮**。

### 7.2 证书
- 按**到期紧迫度**排序（已过期 → 30 天内 → 其余按域名），不按导入时间——用户来这里就是为了处理快过期的。
- 每项：主域名（通配符正常显示）+ 覆盖域名数 + `✓ 有效 / ⚠ N 天后到期 / ✕ 已过期 N 天`；≤30 天整行左侧加 3dp 警告竖条。
- 链可视化：竖向三节点 + 1dp 连线；**根证书不在系统信任库时加"未入系统信任库"灰标签**——这是自签"浏览器仍报警"的真实原因，必须在 UI 说清。
- 轮换：`[替换]` 走同一套选源+校验，通过后不立即生效，弹"应用方式"（仅下次启动 / 立即 reload 影响 N 条）；选立即则逐条 reload 并标红失败项。删除时被引用则禁用按钮 + `cert_delete_referenced`。

### 7.3 诊断
| 检查 | 方法 | 超时 | 失败 key |
|---|---|---|---|
| frpc 进程 | 读 `/proc/<pid>` + 版本 | 100ms | `diag_frpc_missing` |
| admin API | `GET /api/status` | 2s | `diag_admin_unreachable` |
| frps 可达 | TCP connect + TLS 握手（若开启） | 3s | `diag_frps_unreachable` |
| 本地端口 | 逐条 `connect 127.0.0.1:port` | 300ms/条，并发 4 | `diag_port_closed` |
| 证书有效性 | `CertValidator` 全量 | 同步 | `diag_cert_expiring` |
| 前台服务/电池 | `ActivityManager` + `isIgnoringBatteryOptimizations` | 同步 | `diag_battery_restricted` |

输出纯文本报告（版本、时间、每项结果、相关日志尾 20 行、**已脱敏**），`[复制]` 直入剪贴板——技术型用户要贴到群里问，所以要能一次全选复制。

### 7.4 设置
分组：连接（隔离模式 / 自定义 frpc）、后台存活（自启 / 电池白名单 / 厂商引导）、界面（语言 / 主题）、数据（备份导出 / 恢复 / 清空）。**隔离模式**开启前确认："每条隧道独立进程，预计多占 {n} MB；切换会重启全部隧道（约 {t} 秒）"，切换中进度不可取消。**电池白名单**未豁免时该行常驻琥珀 + 引导按钮（`ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS`，被拒降级到 `..._SETTINGS`）。**语言**切换后 `Activity.recreate()`；向导内禁用切换（避免步骤文案与已解析内容语言不一致）。

## 8. 文案
### 8.1 语气规范（4 条硬规则）
1. 结构固定 **"现象 · 下一步"**，中间 ` · `（U+00B7 前后各一空格）。纯标签不用此结构。
2. 不用"错误：xxx""失败！"，**感叹号全 App 上限 0 个**。
3. 说人话的因果：不写 `ECONNREFUSED` / `exit code 1`，写"本地 8080 没有服务在监听"。原始错误只进详情/报告。
4. 数字带单位、时间带方向："14 天后到期"而非"即将到期"；"重连中 8s"而非"连接异常"。

| ❌ 不写 | ✅ 写成 |
|---|---|
| 错误：reload 失败 | 开关没有生效 · frpc 管理接口 5 秒内没有响应；再点一次，或到「设置 › 诊断」看 7400 端口 |
| 导入失败 | 写入失败，库未改动 · 重试；若仍失败，先导出备份再排查磁盘空间 |
| 证书无效 | 证书只覆盖 a.com，绑不了 b.com · 换一张含该域名的证书，或改用通配符证书 |

### 8.2 首批 44 条中英对照（★ = 两段式消息；含 {a,b} 合并写法共 44 个 key）
| key | 中文 | English |
|---|---|---|
| ★ `tunnel_toggle_failed` | 开关没有生效 · frpc 管理接口 5 秒内没有响应；再点一次，或到「设置 › 诊断」看 7400 端口 | Switch didn't take effect · frpc's admin API didn't answer within 5s. Try again, or check port 7400 under Settings › Diagnostics. |
| ★ `tunnel_empty_body` | 还没有隧道 · 导入一份 frpc 配置开始，支持 ini / toml / yaml / json | No tunnels yet · Start by importing an frpc config — ini, toml, yaml or json. |
| ★ `tunnel_error_load` | 配置读不出来 · 点重试；若反复失败，用「设置 › 备份」导出后检查 tunnels.json | Couldn't read your config · Tap retry. If it keeps failing, export a backup and check tunnels.json. |
| `tunnel_card_state_{online,starting,failed,disabled}` | 在线 / 正在启动 / 失败 / 已停用 | Online / Starting / Failed / Disabled |
| `tunnel_card_state_reconnecting` | 重连中 %1$ds | Reconnecting %1$ds |
| `tunnel_card_traffic_unsupported` | 流量 — · frpc 不提供流量统计 | Traffic — · frpc doesn't report traffic |
| `tunnel_detail_{no_error,copied,retry}` | 最近没有错误 / 已复制 / 重试 | No recent errors / Copied / Retry |
| `tunnel_detail_tls_plugin` | TLS 由 frpc 插件终结（证书 %1$s） | TLS terminated by the frpc plugin (cert %1$s) |
| ★ `import_parse_failed` | 这份内容不像 frpc 配置 · 检查是否含 [common] 段或 serverAddr 字段，或换一个文件 | This doesn't look like an frpc config · Check for a [common] section or serverAddr, or try another file. |
| ★ `import_parse_failed_line` | 第 %1$d 行解析失败：%2$s · 修好这一行再导入，或用「跳过此行」 | Line %1$d failed to parse: %2$s · Fix that line, or choose "skip this line". |
| ★ `import_warning_port_closed` | 本地端口 %1$d 没有服务在监听 · 先在本机启动你的服务，或改成本机能连上的端口 | Nothing is listening on local port %1$d · Start your service first, or point the tunnel at a port that works. |
| ★ `import_conflict_domain` | 域名 %1$s 已被「%2$s」占用 · 覆盖旧隧道、改名，或跳过这一条 | Domain %1$s is already used by "%2$s" · Overwrite it, rename, or skip this item. |
| ★ `import_conflict_proxy_name` | 代理名 %1$s 已存在 · 覆盖、自动改名为 %2$s，或跳过 | Proxy name %1$s already exists · Overwrite, auto-rename to %2$s, or skip. |
| ★ `import_blocked_apply` | 还有 %1$d 条阻塞冲突没决定 · 逐条选择处理方式后才能应用 | %1$d blocking conflicts left · Decide each one before applying. |
| ★ `import_apply_partial` | 已写入 %1$d 条，%2$d 条在 frpc 重载后未生效 · 点开失败项看原因，可单条重试 | Wrote %1$d items, but %2$d aren't live after the frpc reload · Open a failed item to see why, then retry it individually. |
| ★ `import_apply_failed` | 写入失败，库未改动 · 重试；若仍失败，先导出备份再排查磁盘空间 | Write failed; your library is unchanged · Retry. If it keeps failing, export a backup and check free space. |
| ★ `import_undo_window_expired` | 撤销窗口已过（5 分钟）· 在隧道列表手动删除 | The 5-minute undo window has passed · Delete the entries manually in the tunnel list. |
| ★ `import_exit_confirm` | 退出导入？已解析的 %1$d 条隧道和你的选择会丢失 · 继续导入 / 退出 | Leave import? The %1$d parsed tunnels and your choices will be lost · Keep importing / Leave. |
| `import_step{1..4}_title` | 选择来源 / 预览 / 逐条决策 / 应用结果 | Choose a source / Preview / Review each item / Result |
| `import_decision_{add,overwrite,rename,skip}` | 新增 / 覆盖 / 改名 / 跳过 | Add / Overwrite / Rename / Skip |
| ★ `cert_validate_mismatch` | 这个私钥和证书不是一对 · 确认导入的是同一套 PEM，或重新导出含私钥的 .p12 | This key and certificate don't match · Make sure you're importing one PEM set, or re-export a .p12 that includes the key. |
| ★ `cert_validate_san` | 证书只覆盖 %1$s，绑不了 %2$s · 换一张含该域名的证书，或改用通配符证书 | The certificate only covers %1$s, not %2$s · Use a certificate that includes that domain, or a wildcard one. |
| ★ `cert_validate_chain` | 缺少中间证书，浏览器可能不认 · 把中间证书拼到 .crt 末尾再导入 | The intermediate certificate is missing, so browsers may reject it · Append it to the end of the .crt and import again. |
| ★ `cert_delete_referenced` | 这张证书正被 %1$d 条隧道使用 · 先把这些隧道改成别的证书或停用，再删除 | %1$d tunnels still use this certificate · Point them at another certificate or disable them first. |
| `cert_item_{expiring,expired}` | %1$d 天后到期 / 已过期 %1$d 天 | Expires in %1$d days / Expired %1$d days ago |
| ★ `log_empty` | 还没有日志 · 隧道启动后这里会出现 frpc 的输出 | No logs yet · frpc's output shows up here once a tunnel starts. |
| ★ `log_export_sensitive` | 导出会让 token 与口令以原文写入文件 · 只发给可信的人 | Exporting writes tokens and passwords in plain text · Only share it with people you trust. |
| ★ `diag_frps_unreachable` | 连不上 %1$s:%2$d · 检查手机网络与 frps 是否在跑，再看服务端防火墙是否放行该端口 | Can't reach %1$s:%2$d · Check your network and that frps is running, then make sure its firewall allows that port. |
| ★ `settings_battery_guide` | 系统可能在你息屏后杀掉隧道 · 到「电池 › 不受限制」把 FrpDock 加白，并按厂商指引开启自启 | Your phone may kill the tunnel while the screen is off · Set FrpDock to "unrestricted" under Battery, and enable autostart per your vendor's guide. |
| `settings_isolation_desc` | 每条隧道独立 frpc 进程，单条崩溃不连坐；每条约多占 8~15 MB 内存 | One frpc process per tunnel, so one crash doesn't take the rest down; about 8–15 MB extra memory each. |
| `diag_running` | 正在体检（%1$d 项，约 %2$d 秒） | Running checks (%1$d items, about %2$d s) |

## 9. 主题与设计令牌
### 9.1 颜色语义（深/浅双套，全部实测）
| 令牌 | 浅色 | 深色 | 语义 | 实测对比（浅 / 深） |
|---|---|---|---|---|
| `bg` | #FAFAFA | #12151A | 页面底 | 不承载文字对比判断 |
| `surface` | #FFFFFF | #1B1F26 | 卡片/条 | 与 bg 明度差 ≤2% |
| `surfaceVar` | #F1F2F4 | #232830 | 内嵌块/展开区 | 次要文字在其上仍须 ≥4.5 |
| `onSurface` | #1A1D21 | #E6E8EB | 主文字 | 16.2 / 14.9 |
| `onSurfaceVar` | #3C4249 | #A8AEB8 | 次要文字 | 9.7 / 8.2 |
| `onSurfaceFaint` / `disabled` | #5F6672 | #A8AEB8 | 三级文字（时间戳）、停用态 | 5.3 / 8.2（**浅色不可用于 surfaceVar**：实测 4.32，改用 onSurfaceVar） |
| `primary` | #20658F | #7FB2D9 | 可点/焦点 | 6.1 / 7.2 |
| `online` | #146C43 | #4ADE80 | 在线 | 6.2 / 10.5 |
| `warn` | #8A5A00 | #F5B942 | 重连/启动/到期 | 5.7 / 10.4 |
| `error` | #B3261E | #FF6B6B | 失败/阻塞 | 6.3 / 6.6 |

三个状态色在 `bg`/`surface`/`surfaceVar` 三种底上均 ≥4.5:1（最低在 surfaceVar）：online 5.76/8.30，warn 5.29/7.95，error 5.84/5.34。

### 9.2 对比度验证方法
```
c ≤ 0.04045 ? c/12.92 : ((c+0.055)/1.055)^2.4     // 每通道归一化后线性化
L = 0.2126R + 0.7152G + 0.0722B                  // 相对亮度
对比度 = (L_light + 0.05) / (L_dark + 0.05)
```
门槛：正文/图标文字 ≥ **4.5:1**（WCAG 2.1 AA 1.4.3）；非文字状态点与描边 ≥ **3:1**（1.4.11）。验证三档：① **单元测试 `ContrastTest.kt`**（纯函数 20 行）上表 hex × `bg/surface/surfaceVar` 笛卡尔积断言 ≥4.5，失败即构建失败；② WebAIM Contrast Checker 抽查新加颜色；③ 真机 Accessibility Scanner 跑列表/详情/导入三屏。**失败模式**：只验 `surface` 不验 `surfaceVar`——展开区与内嵌块恰好全用 `surfaceVar`，那里最容易掉到 4.3。

### 9.3 间距 / 圆角 / 字号
| 类别 | 取值 | 规则 |
|---|---|---|
| 间距 | **4 / 8 / 12 / 16 / 24 / 32** | 卡内 16；卡间 8；段落间 24；屏左右 16。**不出现 10/14/18** |
| 圆角 / 按压 | 4（Chip）/ **10（卡片）** / 14（Sheet、Dialog）/ 999（Pill）；ripple 默认 + 整卡 `scale 0.99`（80ms） | 卡片 10 而非 M3 `medium(12)`——12 在 88dp 卡上偏软，10 更"工具"；缩放只对整卡点击生效，开关不加 |

| 令牌 | sp / 行高 / 字重 | 用途 |
|---|---|---|
| `titleLarge` | 20 / 26 / 500 | 屏标题、Sheet 标题 |
| `titleMedium` | 16 / 22 / 500 | 隧道名、证书域名 |
| `bodyMedium` | 14 / 20 / 400 | 正文、原因文案 |
| `bodySmall` | 12 / 16 / 400 | 次要说明、段落标题 |
| `labelMono` | 13 / 18 / 400 + Monospace | 端口、域名、流量、时长、指纹——等宽是为让 `:6022`/`:6023` 竖排对齐读数 |

未用 `display*` / `headlineLarge`：本 App 无营销页，20sp 以上只会挤掉一条隧道。

## 10. 无障碍与适配
### 10.1 contentDescription 规范
| 元素 | 做法 |
|---|---|
| 整张隧道卡 + 状态点 | `semantics(mergeDescendants = true) { stateDescription = "在线，已持续 2 小时 13 分" }`；状态点本身永远 `contentDescription = null`——语义已由 `stateDescription` 表达，重复朗读"绿点 绿点"是噪音 |
| 开关 | 用 `Modifier.toggleable(role = Role.Switch)`，不裸 `Switch` 包 `clickable`；朗读"博客 隧道开关，开" |
| 图标按钮 | 必填（"刷新状态""更多操作""复制报告"）；纯装饰为 `null` |
| 链可视化 | 整块 `mergeDescendants` + "证书链：叶子 *.nas.example.com，中间 CA NAS-Root，根自签且未入系统信任库" |
| 日志行 | 不合并，每行单独聚焦："14:22:31 警告 隧道 blog 重连中" |

### 10.2 触达与动态字体
- 最小触达 **48×48dp**：开关视觉 40dp + 4dp 外扩；行内文字链用 `minimumInteractiveComponentSize()`（视觉 20dp，热区 48）。相邻可点元素间 ≥8dp，尤其"停用"与"重载"。
- `fontScale = 2.0` 退化：**禁止固定 `height`**，一律 `heightIn(min = 88.dp)`；名称 `maxLines = 2` + Ellipsis，原因文案**不设 maxLines**（必须完整，允许卡片变高）；底部双按钮在 `fontScale ≥ 1.6` 或 `maxWidth < 240dp` 时改纵向堆叠（`BoxWithConstraints`）；状态词与开关在 `fontScale ≥ 1.8` 时由同行改两行（`FlowRow`）。步骤条 4 段文字 2.0 倍下必截断 → 只显示"2/4" + 当前步标题。

### 10.3 横屏 / 平板 / 折叠屏
| 形态 | 结论 | 理由 |
|---|---|---|
| 手机竖屏 | 单栏 | 基准 |
| 手机横屏 | **仍单栏**，卡片改两行紧凑布局 | 可视高度仅 ~360dp，双栏会把详情压成 3 行 |
| 平板/折叠展开（`width ≥ 600dp`） | 隧道与证书做 **list-detail 双栏**（列表 360dp + 详情自适应）；导入向导居中单栏、上限 560dp | 列表-详情最适合双栏；向导是线性流程，拉宽反而失焦 |
| ≥840dp / 折叠屏折叠态 | ≥840dp 时双栏列表封顶 400dp、其余留白（别拉成 800dp 宽的一行字）；折叠态视同手机单栏，由 `WindowSizeClass` 驱动，**不听物理折叠事件**（分屏/自由窗口下会误判） | 见左 |

### 10.4 RTL 预留
- 只用 `start/end`（`paddingStart`、`Arrangement.Start`），全仓禁 `Left/Right`；CI 加 `grep -rn "paddingLeft\|paddingRight\|Arrangement.Left"`，白名单为空。端口、域名、IPv4、指纹、TOML 片段用 `TextStyle(textDirection = Ltr)` 局部固定，避免 `127.0.0.1:8080` 在 RTL 下重排成 `8080:127.0.0.1`；图标用 `Icons.AutoMirrored.*`，自绘箭头按 `LocalLayoutDirection` 镜像。首版不做阿语，但边距必须已是逻辑边距——现在省 10 分钟，将来省一次全量 review。

## 11. i18n 规范
### 11.1 key 命名 `screen_component_state`
```
tunnel_list_empty_title        cert_detail_chain_missing_intermediate
tunnel_card_state_reconnecting settings_background_battery_guide
```
- 全小写 + 下划线，3~4 段；`screen` 允许 `common` / `dialog` / `notification`。
- **不把句子拆成 key 片段**（`import_result_prefix` + `_suffix` 禁止——语序换语言就翻车）。数量走 plurals（`tunnel_card_count_online`）；中文只有 `other`，英文要 `one/other`。废弃 key 保留一版并加 `_deprecated` 后缀（旧版本恢复的数据可能还引用）。

### 11.2 插值与格式
| 类型 | 规则 | 例 |
|---|---|---|
| 整数 | `%1$d`，单位不写进数字 | `还有 %1$d 条阻塞冲突没决定` |
| 容量 | 代码里格式化成字符串再传 `%1$s`（B/KB/MB/GB 换算不进 strings.xml） | `≈%1$s（日志推算）` |
| 时长 | `%1$ds`，`Duration` 在代码侧格式化 | `重连中 %1$ds` |
| 日期 | **不拼串**：`DateTimeFormatter.ofLocalizedDate(MEDIUM).withLocale(locale)` 出完整串再插入 | `%1$s 到期` |
| 域名/端口 | `<xliff:g example="blog.example.com">%1$s</xliff:g>` 标注不翻译 | 便于译员跳过 |

**禁止**：`"剩余 " + n + " 天"`（拼接）；`"已写入 ${a} 条"`（模板进不了 strings.xml）；`"%d天后"`（中文缺空格、英文缺复数）。**失败模式**：把单位写死在代码里做 `text + "MB"`，德语更长会把卡宽顶跳。

## 12. Compose 工程注意事项
### 12.1 `remember` / `derivedStateOf` / `collectAsStateWithLifecycle`
| API | 允许 | 禁止 |
|---|---|---|
| `remember` | 纯 UI 派生：`NumberFormat`、`rememberLazyListState()`、`rememberSaveable` 存草稿 | 缓存 Repository 结果；`remember { repo.load() }`（主线程 IO） |
| `remember(key)` | 依赖变化才重建的昂贵对象：`remember(preview) { diff(preview) }` | 兜住每秒都变的值（等于自写一个泄漏状态） |
| `derivedStateOf` | 读多写少派生：`hasOnline`、`canApply`、`scrolledToBottom`、过滤后行数 | 包 suspend/IO；包"只算一次"的东西 |
| `collectAsStateWithLifecycle` | **所有** Flow→State（STOPPED 自动解绑，省电） | `collectAsState()`（后台仍收 10s 快照） |

日志页可把 `minActiveState` 放宽到 `RESUMED`，避免后台刷新 2k 行缓冲。

### 12.2 长列表
- `key` 稳定且全局唯一（`tunnelId` / `certId` / `logLine.seq`），**不用 index**；日志用 `seq` 而非时间（同毫秒多行）。`contentType` 显式给出（`"tunnel"` / `"header"` / `"log"`），复用池才分得开；尾部加载条用条件 `item` 或 `stickyFooter` 避免位置抖动；100+ 条用 `stickyHeader` 分组，**`stickyHeader` 内不放可点元素**（滚动时热区跟着动，误触率高）。

### 12.3 日志跟随（决策：条件自动 + 手动接管）
```kotlin
val atBottom by remember { derivedStateOf { !listState.canScrollForward } }
LaunchedEffect(state.follow, state.tail.size) {          // 用 scrollToItem，不用 animateScrollToItem
  if (state.follow && state.tail.isNotEmpty()) listState.scrollToItem(state.tail.lastIndex) }
if (listState.isScrollInProgress && !atBottom) vm.dispatch(Intent.LogFollow(false))
```
- **不用 `animateScrollToItem`**：每秒几十行时动画互相打断，表现为"日志在抖"。`follow` 是状态不是事件：用户回看 → `follow = false` → 新行只涨角标；触底自动恢复 `follow = true`。
- 反向失败模式：只看 `atBottom` 不看 `isScrollInProgress`，会在程序滚动中把自己判成"用户脱钩"，跟随随机失效。

### 12.4 主线程 IO 检查点（评审必查）
| 位置 | 错误写法 | 正确写法 |
|---|---|---|
| 读 `tunnels.json` | ViewModel init 里 `runBlocking { file.readText() }` | `viewModelScope.launch(Dispatchers.IO)` |
| 端口探活 | 组合/`onCreate` 里 `Socket().connect()` | `withContext(IO)` + 300ms 超时 |
| admin API | Retrofit 同步 `execute()` | suspend + OkHttp 异步 |
| 证书解析 / 派生配置渲染 | `KeyStore.load()` 或 `ConfigRenderer.main()` 直接在 UI 线程/点击回调里（PKCS12 可能 200ms+） | 前者 `Dispatchers.Default`（CPU 密集），后者走 ViewModel 协程 + 失败可重试 |

Debug 构建必开 `StrictMode`（`detectDiskReads/diskWrites/network` + `penaltyLog`），真机滑一遍列表不应命中。`@Immutable` 标注 `TunnelSpec` / `TunnelState` / `CertEntry`（全 `val` + 不可变集合），否则不稳定推断会让整个列表重组。每屏至少 3 个 `@Preview`（默认 / 深色 / `fontScale = 2.0`），另加 `@Preview(widthDp = 840)` 验双栏。

## 13. 与 v0.1 的冲突/修正
| # | `DESIGN.md` 现状 | 本文修正 | 影响面 |
|---|---|---|---|
| 1 | §6.3 只有"预览界面契约"，无分步向导 | 拆 4 步 + 独立返回栈 + 每步校验时机（§5） | 导入相关全部 UI、新增 4 route |
| 2 | §1/§9 标题仍写"http2https（自有证书）"（§2 已纠正为 `https2http`） | UI 文案不出现插件名，只说"用我的证书对外 HTTPS"；技术名只在"高级/原始片段" | 全部文案、证书页 |
| 3 | §7.5 允许"流量为近似值"但未规定呈现 | 强制 `≈` + 长按说明；无端点时**不显示 0 B** | 隧道卡片、详情 |
| 4 | §9.1 方案 B 的 `0.0.0.0:8443` 在 UI 无处体现 | 详情把"公网端口"提为一等字段（方案 B 必填），导入时提示"缺少公网端口" | 详情、导入第 2 步 |
| 5 | §12 未决项 #1（是否中英双语）未定 | 按"中文优先 + 全量 key 抽取 + 首批 44 条英文"推进，不等决议 | i18n、全部文案 |
| 6 | §7.7 隔离模式无 UI 入口 | 设置页开关 + 开启前内存/重启确认 | 设置、诊断（进程数） |
| 7 | §9.2 到期提醒只走通知 | 增加证书页到期排序、角标、≤30 天整行警示条 | 证书列表、底栏角标 |
| 8 | §8.4 通知未定点击行为 | 点击进 `tunnels`；展开项进 `tunnel/{id}`；"全部停止"需 3 秒内二次确认 | 通知、深链 |

**留给 lead 拍板 2 点**：① 撤销窗口 5 分钟 / 保留 3 个 batch 备份，存储敏感可降为 1 个；② 平板双栏是否进首版（只是 `WindowSizeClass` 分支，约 0.5 天）。
