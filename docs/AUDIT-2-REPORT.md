# 第二轮代码审计与修复报告（AUDIT-2）

- 触发：用户要求「全面审查代码，修复代码漏洞，提高代码质量」
- 基线：`f2feaa2`（第一轮收口）→ 本轮终点 `79f6562`
- 方法：5 个只读审计子代理（运行时 / 网络 / 密码学与解析 / 平台与 UI / 代码质量）并行审阅，共 70+ 条发现；lead 按严重度分级，逐条**先在真机上复现、再修、再验**。
- 验证手段：JVM 单测 51 → **57**（全部通过）；真机（adb 直连）上验证服务生命周期、admin API 鉴权、TLS 终结器端到端 7 用例、run/certs 清理、隧道 2/2 在线。

## 一、已修复（按严重度）

### P0 —— 会导致数据丢失或服务互相残杀

| # | 问题 | 真因 | 修法 | 提交 |
|---|---|---|---|---|
| 1 | `refresh()` 读盘失败用空 `AppData()` 覆盖内存，之后任何一次保存都会把用户全部配置抹掉 | catch 分支直接 `_state.value = AppData()` | 失败时保留当前内存态 | `415b993` |
| 2 | 新旧服务实例在 onDestroy/启动之间抢同一组 frpc 进程 | onDestroy 异步 teardown（最多 3s）与 onStartCommand 并发 | `tearingDown` 门闩，启动前最多等 5s；Slot 六字段 volatile；所有启动路径收口 `startLock` 并二次检查 | `16a0680` |
| 3 | `reapOrphanFrpc` 按 comm 名杀掉刚启动的 frpc；每次非幂等 onStartCommand 都 reap → 改设置时全部隧道闪断 | 判据只看进程名 | 只在"无活进程"时 reap，并排除本实例 pid 集合 | `16a0680` `58d2f1c` |
| 4 | `startForegroundService` 却在开关关闭时不调 `startForeground` → 5 秒后 ANR 崩溃 | 开关只控制是否前台 | `startForeground` 必调，开关只决定是否立即 `stopForeground(DETACH)` | `16a0680` |
| 5 | 服务由 BOOT_COMPLETED 拉起时内存为空，对空列表判"幂等"直接返回，什么都不启动 | 幂等判断在 `refresh()` 之前 | 先 `refresh()` 再判；FAILED 不算"已停下" | `58d2f1c` |

### P1 —— 安全 / 功能错误

| # | 问题 | 修法 | 提交 |
|---|---|---|---|
| 6 | frpc admin API（127.0.0.1:7400）无鉴权，同机任意 App 可读 `/api/config` 拿到 frps token | `[webServer] user/password`，口令每台服务器 32 字符随机、首启自动生成并落盘；两处 `FrpcAdminClient` 带 Basic。真机：无口令 **401**，带口令 200 | `415b993` |
| 7 | WebSocket 隧道完全不通（客户端收到 101 后永久挂起） | 三处真因：①握手时 `Connection/Upgrade` 被 hop-by-hop 剥离；②`up.use{}` 在 return 时关闭了刚接管的 socket；③101 被当 1xx 跳过后又去读下一个响应头。改为所有权移交（`HandleResult.Tunnel`），握手路径只跳过 `code in 100..199 && code != 101`。端到端 7/7 | `f7de124` |
| 8 | 上游 1xx（103 Early Hints）被当最终响应；`Expect: 100-continue` 死锁 | 转发循环原样透传 1xx；代答 `100 Continue` | `f7de124` |
| 9 | WS 隧道 `soTimeout=15s` 导致 30s 内必断；连接池 `execute` 被拒不归还 permit；`killer` 不 shutdown | TUNNEL 态 `soTimeout=0` + 300s 空闲看门狗；`RejectedExecutionException` 归还；`close()` 时 `killer.shutdownNow()` | `f7de124` |
| 10 | 证书导入：未知 PEM 块（如 OPENSSH）静默丢弃；SEC1 EC 私钥报"读不了"；PKCS#12 用户输口令后仍回退空口令 | 未知块显式报错；SEC1 手工套 PKCS#8（含曲线推断）；只试用户口令 | `1ec4821` |
| 11 | `run/certs` 明文私钥常驻：证书删了/隧道停了明文还在；`CertStore.delete` 先 delete 再 overwrite 永远擦不到 | 渲染时只保留仍被引用的；服务 teardown 整目录覆写擦除；修正 delete 顺序。真机：目录为空 | `9acd07a` |
| 12 | 分享进前台 App 静默丢（`PendingImport` 普通变量 + `standard` launchMode 不投递 onNewIntent） | `MutableStateFlow` + `singleTop` + `setIntent`。真机：前台再分享也进导入页 | `29ee196` |
| 13 | `scripts/deploy-test.sh` 单引号 heredoc，`${FRP_TOKEN}` 原样进 JSON；release 构建默用 debug keystore | node 生成 JSON 体；release 必须提供 keystore 环境变量 | `29ee196` |
| 14 | TOML 解析接受 `007000`、`1e3`、`1.` 等非法数字（frpc 会拒绝）；行内表允许点分键/尾随逗号 | 严格 TOML 1.0 数字正则；重写行内表解析（+2 单测） | `29ee196` |
| 15 | admin 响应 `readText` 无上限；ini 报错回显整行（可能带 token） | 1 MiB 上限；只回显行首 12 字 | `29ee196` |
| 16 | Android 12+ `allowBackup=false` 挡不住设备迁移 | `data_extraction_rules.xml` + `backup_rules.xml` 排除全部敏感域 | `29ee196` |
| 17 | 导入 OVERWRITE 不释放旧隧道域名 → 后续条目被一个即将消失的名字误判冲突 | 覆盖分支先移除旧归属再校验、登记（+2 单测） | `79f6562` |
| 18 | `undo()` 绕过 persist：内存改了但磁盘不写、frpc 不重启 | 走 `persist` | `79f6562` |

### 第一轮已修、本轮复核通过
封禁自动暂停（`0c51a36`）、启动幂等（`3bd8aec`）、心跳显式（`1e2ea68`）、`ServerEditDialog` 丢 `user/dnsServer` 等字段（`f2feaa2`）。

## 二、未修（接受或留待下一轮）

| 级别 | 项 | 理由 |
|---|---|---|
| P2 | `TunnelService` 800 行"上帝类" | 拆分需重排生命周期时序，风险高于收益；本轮已把并发语义（锁、门闩、volatile）钉死，下一轮按"进程管理 / 状态轮询 / 日志解析"三块拆 |
| P2 | 原子写有 4 份实现（AppStore / AppSettings / CertStore / 渲染器） | 功能正确，仅重复；合并进 `FsAtomic` 工具 |
| P2 | 导航状态全 `remember`，旋转即丢 | 需引入 `rememberSaveable` + 路由密封类，属 UI 重构 |
| P2 | `CertScreen` 组合期主线程 IO | 文件小、数量少，实测无卡顿；改 `produceState` |
| P2 | `isNoiseLine` 共享 `lastLocalRefusedAt` 跨 profile | 只影响日志去重精度 |
| P3 | `localRefusedSuppressed` 只写不读、每行 new Regex、`runCatching` 吞异常 4 处 | 清理项 |

## 三、关键实测证据

- admin API：`adb forward tcp:27400 tcp:7400` → 无口令 `401 Unauthorized`；带口令 `200 {"tcp":[{"name":"ace3","status":"running",…`
- TLS 终结器 `.bootstrap/term-test.js`：来源头剥离 / Expect 100-continue(2048B) / 103→200 / 畸形头→400 / 伪 Upgrade 不走隧道 / **WebSocket echo（`echo:hi xfow=none`）** / keep-alive 两请求 —— **7/7 PASS**
- 生命周期：冷启 `ps -A | grep -c libfrpc` = 2；第二条 BOOT_COMPLETED「跳过重复启动」；改设置后隧道不闪断
- `run/certs`：`run-as … ls files/frpc/run/certs` 为空
- 分享：前台 `am start -a SEND` 后 `Displayed` 仅 1 次且进入导入页

## 四、本轮沉淀的踩坑记录

- `Buffer.includes('\r\n\r\n')` 传字符串永远 false；给 `TLSSocket` 设自定义属性判断不可靠 → 用计数器
- 设备 shell（toybox）无 `/dev/tcp`，`run-as` 下 glob 不展开 → 用 `adb forward` + 本机 node http
- node `-e` 里写 Kotlin 模板串必炸 → 补丁一律落成 `.js` 文件用普通字符串，或直接用 edit 工具
- 编译错误要看**全部**报错文件：`Unresolved reference 'TunnelSpec'` 其实是 `Model.kt` 的 data class 少了 `)`
- Android 单测用 android.jar stub：`sun.security.x509` 不可用；`android.util.Log` 未开 `isReturnDefaultValues` 会抛
- 没有日志 ≠ 代码没跑：APK 里 dex 是压缩的，用 `.bootstrap/dexstr.js` 解压搜字符串；Gradle `FROM-CACHE` 可能返回旧 dex
