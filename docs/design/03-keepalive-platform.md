# 03 · 保活 / Android 版本与 ROM 适配 / 看门狗 / 诊断

> 展开 `DESIGN.md` §8，不改其契约：`FrpForegroundService` / `FOREGROUND_SERVICE_TYPE_SPECIAL_USE` / `START_STICKY` / admin `127.0.0.1:7400` / 唯一真相 `files/config/tunnels.json`；术语 `Phase(DISABLED,STARTING,ONLINE,RECONNECTING,FAILED)`、`FrpcSupervisor`、`FrpcAdminClient`、`TunnelState`。
> 范围 minSdk 26（Android 8.0）~ API 36（Android 16），结论以官方文档为准（链接见各节）。**【定】**=已决策；**【待实测】**=需真机回填；耗时均为中端机目标预算，非承诺。

**保活保的不是"进程不死"，而是**：① `frpc` 子进程活着且持有到 frps 的连接（业务价值）；② `FrpForegroundService` 活着（唯一合法常驻点）；③ 用户知道现在什么状态、为什么掉线。
两条纪律：**看门狗只管进程/端点活性，不管隧道业务活性**（业务由 frpc 自身 heartbeat 30s/90s 维持，两套重连逻辑必然打架）；**不做任何对抗系统的花招**——force-stop 之后就不该恢复，我们要做的是如实告知 + 一键回到可用。

## 1. 四层保活：逐层实现

| 层 | 触发源 | 实现 | 覆盖 | 数值 |
|---|---|---|---|---|
| L1 前台服务 | 用户启动 / 系统重建 | `startForeground(id, n, SPECIAL_USE)`，`START_STICKY`，`stopWithTask="false"` | 后台回收、任务清理 | id `1001`；5s 内必须 `startForeground` |
| L2 任务移除 | `onTaskRemoved` | 记账 + 1s 自检，必要时重建并 catch | 划掉最近任务 | 防抖 2s |
| L3 系统事件 | 广播 / 网络回调 | `BOOT_COMPLETED`、`LOCKED_BOOT_COMPLETED`、`MY_PACKAGE_REPLACED`、`MY_PACKAGE_UNSUSPENDED` + `registerDefaultNetworkCallback` | 重启、覆盖安装、挂起恢复、断网回连 | 事件即触发，去重窗口 5s |
| L4 Doze 心跳 | `AlarmManager` | `setAndAllowWhileIdle(ELAPSED_REALTIME_WAKEUP, +15min)` 单次链式重排 | Doze 中无人拉起的空窗 | 15min（官方下限约 9min） |

### 1.1 L1 写法与服务/Manifest 声明【定】

```kotlin
class FrpForegroundService : Service() {
  override fun onCreate() { super.onCreate(); startForegroundCompat(); supervisor.startAll() } // 重活必须异步
  private fun startForegroundCompat() {
    val n = NotificationHelper.status(this, supervisor.snapshot())
    if (Build.VERSION.SDK_INT >= 34) startForeground(1001, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
    else startForeground(1001, n)              // specialUse 常量仅 34+ 存在
  }
  override fun onStartCommand(i: Intent?, f: Int, id: Int): Int {
    when (i?.action) { ACTION_STOP_ALL -> supervisor.stopAll(byUser = true); ACTION_ENSURE -> {} }
    return START_STICKY                          // 重建时 intent == null，必须容忍
  }
  override fun onTaskRemoved(r: Intent?) = TaskRemovedHandler.onRemove(this)
  override fun onDestroy() { supervisor.stopAll(); LockRegistry.releaseAll("destroy"); super.onDestroy() }
}
```

```xml
<uses-permission android:name="android.permission.FOREGROUND_SERVICE" />
<uses-permission android:name="android.permission.FOREGROUND_SERVICE_SPECIAL_USE" />
<uses-permission android:name="android.permission.RECEIVE_BOOT_COMPLETED" />
<uses-permission android:name="android.permission.WAKE_LOCK" />
<uses-permission android:name="android.permission.POST_NOTIFICATIONS" />
<uses-permission android:name="android.permission.REQUEST_IGNORE_BATTERY_OPTIMIZATIONS" />
<!-- 其余：INTERNET / ACCESS_NETWORK_STATE / ACCESS_WIFI_STATE / CHANGE_WIFI_MULTICAST_STATE -->
<service android:name=".platform.FrpForegroundService" android:exported="false"
    android:stopWithTask="false" android:directBootAware="true" android:foregroundServiceType="specialUse">
  <property android:name="android.app.PROPERTY_SPECIAL_USE_FGS_SUBTYPE"
      android:value="self-hosted frpc tunnel client; maintains user-configured reverse tunnels" />
</service>
```

- `stopWithTask="false"` 是 L2 的前提：划掉任务**不**销毁服务，`onTaskRemoved` 不是死亡证明。
- 失败模式：`onCreate` 里在 `startForeground` 之前做 >5s IO（大 JSON、解密证书）→ `RemoteServiceException`。对策：`onCreate` 只发通知 + 起协程。

### 1.2 L2 `onTaskRemoved` 防抖

```kotlin
object TaskRemovedHandler {
  private var lastAt = 0L
  fun onRemove(ctx: Context) {
    if (SystemClock.elapsedRealtime() - lastAt < 2_000) return          // 连续划卡片只处理一次
    lastAt = SystemClock.elapsedRealtime(); EventLog.record(EVT_TASK_REMOVED)
    if (!Prefs.keepAlive) return
    Handler(Looper.getMainLooper()).postDelayed({
      if (!ServiceState.isFgsRunning(ctx)) try {
        ContextCompat.startForegroundService(ctx, Intent(ctx, FrpForegroundService::class.java).setAction(ACTION_ENSURE))
      } catch (e: Exception) { Notifications.hintRestart(ctx) }          // API 31+ 可能抛 StartNotAllowed
    }, 1_000)
  }
}
```

1s 的理由：部分 ROM 在 `onTaskRemoved` 返回后才决定 kill，立即重启会与 kill 竞争。必须 catch：后台起 FGS 在 API 31+ 受限（§4）。MIUI/ColorOS 的"清理"若直接 force-stop，本条无效，按 §8 场景 1 处理，不加码。

### 1.3 L3 注册方式（manifest vs 运行时）

| 事件 | 方式 | 理由 |
|---|---|---|
| `BOOT_COMPLETED` / `LOCKED_BOOT_COMPLETED` / `MY_PACKAGE_REPLACED` | manifest（DBA） | 进程未启动时唯一入口；前两者属 API 31+ 后台起 FGS 豁免 |
| `MY_PACKAGE_UNSUSPENDED` | manifest | 被系统挂起后恢复的唯一信号 |
| `ACTION_USER_UNLOCKED` | 运行时（`RECEIVER_NOT_EXPORTED`） | 只在解锁瞬间需要，锁屏阶段即可注册 |
| `CONNECTIVITY_ACTION` | **禁 manifest** → `registerDefaultNetworkCallback` | API 26 起隐式广播不可 manifest 注册（DESIGN §3 的 `ConnectivityReceiver` 据此修正，见 §13） |

网络回调：`onAvailable` → 立刻探测；`onLost` → 全部 `RECONNECTING` + 暂停退避重启。失败模式：captive portal 下 `onAvailable` 不代表有出口，需结合 `NET_CAPABILITY_VALIDATED`，否则误报。

### 1.4 L4 Doze 心跳

```kotlin
fun scheduleHeartbeat(ctx: Context) {
  val pi = PendingIntent.getBroadcast(ctx, 1001, Intent(ctx, HeartbeatReceiver::class.java).setAction(ACTION_HEARTBEAT),
      PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
  ctx.getSystemService(AlarmManager::class.java)
     .setAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, SystemClock.elapsedRealtime() + 15 * 60_000L, pi)
}   // 单次；收到后必重排下一次
```

- 不用 `setExact*`：API 31+ 需 `SCHEDULE_EXACT_ALARM`，API 34 起新装默认拒绝；`USE_EXACT_ALARM` 仅限闹钟/日历类。心跳晚 5 分钟无所谓。
- 不用 `setRepeating`：API 19 起不精确且被批量对齐；单次链式才能按"当前是否在线"跳过。
- `setAndAllowWhileIdle` 在 Doze 中**约 9 分钟最多一次**（官方 Doze 限制）且可再延后，15min 是留余量的工程取值。
- **闹钟不是复活术**：force-stop 会取消该应用全部 alarm（§8 场景 3）。

## 2. 生命周期时序（谁触发 → 调什么 → 几百毫秒内发生什么）

`SVC`=服务，`WD`=看门狗，`ADM`=`FrpcAdminClient`。

**2.1 冷启动自启（重启 → 解锁）**
```
t=0      开机完成：LOCKED_BOOT_COMPLETED（仅 DBA 组件）→ 读 DE 区 autostart=true → 起 DBA 通知「等待解锁」，不启 frpc
t+解锁   ACTION_USER_UNLOCKED → CE 可用 → startForegroundService(ACTION_START_ALL)
t+5ms    BOOT_COMPLETED 也可能到达（非 DBA 在此才收到）→ 幂等键去重，重复即 return
t+12ms   后台起 FGS 属 API 31+ 豁免，不抛异常
t+150ms  SVC.onCreate → startForeground(1001, SPECIAL_USE) → 通知「正在启动」
t+180ms  startAll：读 tunnels.json → 渲染 frpc.toml（<40ms）→ ProcessBuilder.start
t+400ms  frpc up；ADM 首次 TCP connect 7400 成功（目标 200~600ms）
t+600ms  WD 200 + /api/status 解析 → STARTING→ONLINE；t+1.2s 通知「3/5 条在线」
t+3s     仍未 ONLINE 不报错，走 §7 启动宽限期（NOT_READY 不计失败）
```

**2.2 用户点「启动」**
```
t=0      点击 → markUserStart()（清除"用户主动停止"抑制）；t+16ms startForegroundService(ACTION_START_ALL)
t+120ms  已在跑（幂等）→ startAll；未跑走 2.1。t+150ms 通知「正在启动」，列表 STARTING
t+400ms  首条隧道可能已 ONLINE（本机已有 frps 连接时建链很快）
t+900ms  逐条 /api/status 落 StateFlow → UI 刷新（不等全部 ONLINE）
```

**2.3 划掉最近任务**
```
t=0      AMS 调 SVC.onTaskRemoved()；t+2ms 防抖检查 + 记 EVT_TASK_REMOVED
t+1s     自检：SVC 在 → 只记账；不在 → startForegroundService + catch
t+1.2s   通知仍在（stopWithTask=false）；若被 ROM 杀 → 5~10s 后 START_STICKY 重建
```

**2.4 断网 30s 后恢复**
```
t=0      NetworkCallback.onLost → 全部 RECONNECTING，暂停退避重启，探测跳过不计数
t+0.1s   通知「网络已断开，等待恢复」
t+30s    onAvailable → 立即探测；frpc 通常已自行重连（loginFailExit=false）→ 直接 ONLINE
t+30.3s  若 frpc 已退出 → attempt 重置并立刻重启（跳过 1s 首级退避）
```

**2.5 被系统杀死（低内存 / Doze 清理）后回来**
```
t=0      LMKD 杀进程（FGS 一起死）→ 通知消失
t+5~10s  AMS 按 START_STICKY 重建：intent=null → onCreate → startForeground（5s 内）
t+150ms  查 pid 文件 → 无孤儿 → startAll；t+400ms frpc up → ONLINE
若在 Doze 深度空闲：重建可能推迟到下次唤醒（最长约 15min = L4 心跳）
```

**2.6 force-stop 后用户手动再开**
```
t=0      设置/管家「强行停止」→ FLAG_STOPPED；alarm/job/receiver 全取消；START_STICKY 失效
t+任意   用户点图标 → Activity 启动（stopped 清除）
t+80ms   onStart：isFgsRunning()==false → startForegroundService(ACTION_ENSURE)
t+300ms  SVC 起来 → startAll → ONLINE；诊断页红字「上次为强行停止」
```

## 3. FGS 类型：`specialUse` vs `dataSync` vs `connectedDevice`

| 维度 | `specialUse` | `dataSync` | `connectedDevice` |
|---|---|---|---|
| 引入 / 类型权限 | API 34；`FOREGROUND_SERVICE_SPECIAL_USE` | API 29；`FOREGROUND_SERVICE_DATA_SYNC` | API 29；`FOREGROUND_SERVICE_CONNECTED_DEVICE` |
| 运行上限 | **无超时**（截至 API 36） | **Android 15 起 6h/24h** | 无超时 |
| 从 `BOOT_COMPLETED` 启动 | 允许 | API 35 起**禁止** | 允许 |
| Play 审核 | 需 `<property>` 说明 + 人工审核 | 无额外要求 | 需解释外设，蓝牙/USB 场景更易过 |
| 语义契合 | 高：通用隧道客户端 | 中：长连接不是数据同步 | 低：frps 是服务器不是外设 |
| 结论 | **✅ 采用** | ❌ 6h 被杀，命题不成立 | ❌ 语义不符，审核风险更高 |

**最终选择 `specialUse`**，按权重：① Android 15 对 `dataSync` 的硬限制直接判死长期隧道——官方原文："If your app targets Android 15 or higher, the system places restrictions on how long certain foreground services are allowed to run while your app is in the background. Currently, this restriction only applies to `dataSync` and `mediaProcessing` foreground service types." 上限 "a 6-hour timeout limit within a 24-hour period"（[Foreground service timeouts](https://developer.android.com/develop/background-work/services/fgs/timeout)），超时回调 `Service.onTimeout(startId, type)`，不停就 ANR/被杀；② Android 15 禁止从 `BOOT_COMPLETED` 启动 `dataSync`/`camera`/`mediaPlayback`/`phoneCall`/`mediaProjection`/`microphone` 类型 FGS（[Behavior changes: 15](https://developer.android.com/about/versions/15/behavior-changes-15)），`specialUse` 不在名单——这决定"重启自动回线"能否成立；③ API 36 未新增限制。代价是 Play 人工审核，而我们以侧载为主。

### 3.1 低电量模式 / Doze 对 FGS 的影响

| 状态 | FGS 被杀？ | 网络可用？ | 对策 |
|---|---|---|---|
| 省电模式（非 Doze） | 否 | 是（可能限制后台数据） | 通知提示"省电模式会降低重连速度" |
| Doze Light（息屏数分钟） | 否 | 是，闹钟/任务推迟 | 探测退让 30s（§7.5） |
| Doze（深度空闲） | 否 | **否**：应用网络被挂起，仅维护窗口放行 | 白名单是唯一能让隧道持续可达的手段 |
| Standby `restricted` 桶 | 无 FGS 时可能 | 受限 | 引导电池策略设为"不受限制" |

必须写进 UI 的实话：未加电池优化白名单时，深度休眠期间外网访问会超时——这是 Android 电源语义，不是 bug。

## 4. Android 版本差异矩阵（API 26→36）

| 关注点 | 26–28 | 29–30 | 31–32 | 33 | 34 | 35 | 36 |
|---|---|---|---|---|---|---|---|
| **后台起 FGS** | 26 起禁后台 `startService`，须 `startForegroundService`+5s 内 `startForeground`，否则 `RemoteServiceException` → 统一入口 | 同左 | 31 起后台起 FGS 抛 `ForegroundServiceStartNotAllowedException`；`BOOT_COMPLETED`/`MY_PACKAGE_REPLACED`/白名单属豁免 → 所有调用点 try/catch + 通知兜底 | 同左 | 同左 | 同左 | 同左 |
| **FGS 类型** | 无此概念 → 2 参调用 | 29 引入类型属性（可选）→ manifest 先声明、运行时不传 | 同左 | 同左 | **34 起强制**：声明 + 3 参传类型 + 类型权限，否则 `MissingForegroundServiceTypeException` | 同左 | 同左，无新限制 |
| **通知** | 26 必建 channel；FGS 用 LOW → 常驻不折叠 | 同左 | 31 起 FGS 通知默认延迟 ~10s → `FOREGROUND_SERVICE_IMMEDIATE` | **33 起 `POST_NOTIFICATIONS` 运行时权限**；无权限仍可起 FGS 但通知不可见；用户可划掉 FGS 通知 | 同左 | 同左 | 同左（Live Updates 可选） |
| **精确闹钟** | 无需 | 同左 | 31 起 `SCHEDULE_EXACT_ALARM`；我们只用 `setAndAllowWhileIdle`，不申请 | 33 引入 `USE_EXACT_ALARM`（仅闹钟/日历）→ 不申请 | **34 起新装默认拒绝** `SCHEDULE_EXACT_ALARM` → 确认不依赖 | 同左 | 同左 |
| **电源/待机桶** | 23 起可申请忽略电池优化 | 28 起 `getAppStandbyBucket`，桶影响 alarm 频率 → 诊断展示 | 31 起"休眠应用"撤权限/停任务 → 通知点击可唤醒 | 同左 | 同左 | 同左 | 同左 |
| **权限自动重置** | — | **30 起**长期未用可被系统撤运行时权限 | 同左 | **33 起** 30 天未用自动重置 `POST_NOTIFICATIONS` 等 → 诊断页检出 + 引导重授权 | 同左 | 同左 | 同左 |
| **开机广播** | 26 起 manifest 可收（需 `RECEIVE_BOOT_COMPLETED`） | Direct Boot 语义成熟 | 31 起从 `BOOT_COMPLETED` 起 FGS 属豁免 | 同左 | 同左 | **35 起禁 6 类 FGS（不含 specialUse）** | 同左 |
| **超时/其他** | — | 29 起类型可被系统检查 | 31 起 `PendingIntent` 必须 `FLAG_IMMUTABLE`；通知 trampoline 限制 | 33 起 `android:exported` 必须显式 | 34 起 `shortService` 3min 上限（不用） | 35 起 `dataSync/mediaProcessing` 6h/24h | 36 起 JobScheduler 配额按桶收紧（不影响 `AlarmManager`）【待实测】 |

跨版本唯一代码路径：`if (SDK_INT >= 34) startForeground(ID, n, SPECIAL_USE) else startForeground(ID, n)`；后台启动统一 `try { startForegroundService } catch (ForegroundServiceStartNotAllowedException) { Notifications.hintRestart() }`。
验证：`adb shell dumpsys activity services <pkg>`、`dumpsys notification --noredact | grep -A3 <pkg>`、`cmd appops get <pkg> POST_NOTIFICATION`、`dumpsys deviceidle whitelist | grep <pkg>`。

## 5. ROM 自启 / 省电深链与话术

策略：候选组件按序 `resolve`，命中即跳；全不命中 → 应用详情页 + 5 行图文。不用黑科技，不假设组件存在。

| ROM | 目标页 | 候选组件（按序） | 状态 |
|---|---|---|---|
| 小米 MIUI / HyperOS | 自启动管理 | `com.miui.securitycenter/com.miui.permcenter.autostart.AutoStartManagementActivity` | 长期可用；HyperOS 2【待实测】 |
| 华为 EMUI / HarmonyOS ≤4 | 应用启动管理 | `com.huawei.systemmanager/.startupmgr.ui.StartupNormalAppListActivity`；备选 `.../.optimize.process.ProtectActivity` | 【待实测】（HarmonyOS NEXT 不跑 APK，不支持） |
| OPPO ColorOS | 自启动管理 | `com.coloros.safecenter/.permission.startup.StartupAppListActivity`；备选 `com.oppo.safe/.permission.startup.StartupAppListActivity` | 【待实测】 |
| vivo OriginOS / Funtouch | 自启动 | `com.vivo.permissionmanager/.activity.BgStartUpManagerActivity`；备选 `com.iqoo.secure/.safeguard.PurviewTabActivity` | 【待实测】 |
| 三星 One UI | 休眠应用 / 后台用量 | `com.samsung.android.lool/.activity.BatteryActivity`；备选 `com.samsung.android.sm/.ui.powersaving.PowerSavingModeActivity` | 【待实测】 |
| 一加 | 自启动管理 | 同 ColorOS；旧 H2OS `com.oneplus.security/.chainlaunch.view.ChainLaunchAppListActivity` | 【待实测】 |
| 通用兜底 | 应用详情 / 电池优化列表 | `Settings.ACTION_APPLICATION_DETAILS_SETTINGS`、`Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS` | 可用 |

```bash
# 组件存在性：命中打印 priority/name，未命中打印 "No activity found"
adb shell cmd package resolve-activity --brief --user 0 -n com.miui.securitycenter/com.miui.permcenter.autostart.AutoStartManagementActivity
# 组件改名时在包内模糊找
adb shell dumpsys package com.coloros.safecenter | grep -iE "startup|autostart"
# 肉眼确认（会真的跳转）
adb shell am start -n com.vivo.permissionmanager/.activity.BgStartUpManagerActivity
```

运行时等价：`packageManager.getActivityInfo(ComponentName(pkg, cls), 0)`，`NameNotFoundException` 即不存在；**禁止** `queryIntentActivities` 猜（这些页面多无公开 action）。

兜底话术（固定 5 行，弹层 + 机型名，禁止长文）：
```
1. 打开「设置 → 应用 → FrpDock」
2. 找到「自启动 / 后台管理」，允许自启动与后台活动
3. 电池 → 省电策略 → 选「无限制 / 不优化」
4. 最近任务里长按 FrpDock 卡片 → 点锁图标（部分机型）
5. 回到 FrpDock，点「重新检测」
```
失败模式：用户改完仍被"一键清理"杀——诊断页显示「最近 24h 被外部停止次数」，用数据说服，不反复弹窗。

## 6. Direct Boot：DE 区放什么、CE 区留什么

结论：`LOCKED_BOOT_COMPLETED` 阶段只做**轻量接管**（记 boot、起 DBA 前台服务、显示"等待解锁"），**不启动 frpc**；解锁后 `ACTION_USER_UNLOCKED` 才读凭据建链。token/私钥必须在 CE（Keystore 加密），放 DE 等于把凭据降级为明文可读。

| 数据 | 存放 | 理由 |
|---|---|---|
| 开机自启开关、`keepOnTaskRemoved`、用户主动停止标记 | **DE** `files_de/boot.json` | 锁屏阶段就要读，决定是否拉起 |
| 隧道**非敏感快照**（id/name/serverAddr/port/enabled/proxyName） | **DE** `files_de/profiles.snapshot.json`（只读，随 CE 变更覆盖） | 锁屏通知要显示"3 条待启动"，不含凭据 |
| bootId、上次启动时间、心跳记账 | **DE** `files_de/boot.json` | 广播去重 |
| `tunnels.json` 全量、`certs/*`、`frpc.toml`（含 token）、日志 | **CE** `files/` | 凭据与业务数据 |
| token / `webServer.password` / 证书私钥 | **CE + Keystore AES-GCM** | 安全底线，首次解锁前不可用 |

**双注册结论：两个都要。** `LOCKED_BOOT_COMPLETED` 只送 `directBootAware` 组件且只在解锁前送达（用途：置 `pendingStart`、起 DBA 服务、注册 `USER_UNLOCKED`）；`BOOT_COMPLETED` 对非 DBA 组件在解锁后送达、对 DBA 在开机完成时送达（用途：正式启动，兼"从未解锁"兜底）。只注册 LOCKED → 解锁后可能无触发点（不能依赖 ROM 补发 BOOT）；只注册 BOOT → 锁屏期间零接管，用户只看到通知消失。去重：`bootId(Settings.Global.BOOT_COUNT 或 elapsedRealtime 起点) + action` 幂等键，30s 内重复直接 return。

```kotlin
val de = createDeviceProtectedStorageContext()      // /data/user_de/0/<pkg>/
val unlocked = getSystemService(UserManager::class.java).isUserUnlocked
data class BootMark(val bootId: Int, val action: String, val at: Long)
fun shouldHandle(m: BootMark) = store.last?.let {
  it.bootId == m.bootId && it.action == m.action && m.at - it.at < 30_000 } != true
```

解锁后时序：`t=0 USER_UNLOCKED` → `t+5ms` 读 CE、解密 token/私钥、渲染 `frpc.toml` + 证书明文（0600）→ `t+80ms startForegroundService(ACTION_START_ALL)` → `t+150ms` 通知切「正在启动」→ `t+400ms` frpc up → ONLINE。
迁移规则：**不做 DE→CE 复制**；只消费 DE 的 `pendingStart` 并写回 CE 记账；反向复制 secrets 到 DE 一律禁止。

## 7. 看门狗（真正的活性来源）

### 7.1 状态机

```
DISABLED --startAll--> STARTING --probe 200--> ONLINE --探测失败--> RECONNECTING
   ^                       | 超时/退出                  | 网络断             |
   | 用户停止               v                           v                    |
   +-------------------- RECONNECTING <---------- RECONNECTING --5 次--> FAILED
FAILED 非终态：每 5 分钟静默重启一次，成功回 ONLINE
```

### 7.2 伪代码（探测 → 判定 → 动作 → 记账）

```kotlin
suspend fun watchdogLoop() {                     // 每轮：delay → probe → decide → act → 记账
  var fail = 0; var online = false
  while (isActive) {
    delay(nextInterval())                        // 10s / 30s / 60s，见 7.5
    val p = probeOnce()                          // 全回环，不碰外网
    when (decide(p)) {
      OK -> { if (fail > 0) EventLog.record(EVT_PROBE_RECOVER, p.ms); fail = 0
              if (!online) { online = true; emit(Phase.ONLINE) }; restartBook.resetIfStable(60_000) }
      NOT_READY -> {}                            // generation 未变且 uptime<15s：不计失败、不改 Phase
      ZOMBIE -> { fail++; if (fail >= 3) { emit(RECONNECTING); killAndRestart("zombie", p.gen) } }
      EXITED -> {}                               // 交给 onExit(gen)，此处只记账避免双启
      PORT_TAKEN -> { reallocateAdminPort(); killAndRestart("port-taken", p.gen) }
      AUTH_FAIL -> { emit(RECONNECTING); killAndRestart("admin-auth", p.gen) }
    }
    if (fail >= 5) { emit(Phase.FAILED); Notifications.alertFailure(lastStderrTail(20)) }
    EventLog.record(EVT_PROBE, p.toLine())       // 环形缓冲 2k 行，仅本地
  }
}

suspend fun killAndRestart(reason: String, gen: Int) = mutex.withLock {
  if (gen != currentGen) return                  // 去重：gen 变了说明已被别的路径处理
  if (restartInFlight) return
  restartInFlight = true
  try {
    process?.let { p -> p.destroy(); if (!p.waitFor(3, SECONDS)) p.destroyForcibly() }
    val b = restartBook.next(reason)             // 退避 1,2,4,8,16,30,60(封顶)
    delay(b.delayMs); startFrpc(gen = ++currentGen)
  } finally { restartInFlight = false }
}

fun onProcessExit(gen: Int, code: Int) {
  if (gen != currentGen) return                  // 旧进程迟到回调，丢弃（幂等）
  EventLog.record(EVT_EXIT, code)
  when (classify(code, lastStderr)) {            // 复用 DESIGN §7.6
    NORMAL -> Unit; PORT_IN_USE -> Notifications.alertPortConflict()
    AUTH -> { pauseProfile(); emit(Phase.FAILED) }; else -> scheduleRestart(gen)
  }
}
```

### 7.3 探测四步与"失败但进程活着"的区分

`pidAlive` → `TCP connect 7400 (300ms)` → `GET /api/status (2s)` → 校验 body 是 frpc JSON（含 `proxies`）。

| # | 观察 | 判定 | 处置 |
|---|---|---|---|
| 1 | pid 在，TCP 拒绝，uptime >15s | 僵死/启动失败（卡初始化、证书读失败） | SIGTERM → 3s → SIGKILL → 重启，附 stderr 尾 20 行 |
| 2 | pid 在，TCP 接受但 HTTP 2s 超时 | 僵死（goroutine 卡死、磁盘 IO 卡） | 同上 |
| 3 | TCP 通，HTTP `401` | admin 口令失配（旧 frpc 残留/旧实例） | 查 `run/frpc.pid`：pid 不符 → 杀旧 pid 后重启；否则换口令重启 |
| 4 | pid 不在，`bind(127.0.0.1:7400)` 失败 | 端口被他人占用 | 扫 `7400→7409` 首个空闲，重渲染配置，全量重启 |
| 5 | pid 不在，TCP 通，body 非 frpc JSON | 他人占用同端口 | 同 4，诊断页记"非本应用"（无 root 读不到占用者） |
| 6 | pid 不在，`onExit` 未到 | 回调丢失（被 SIGKILL） | pid 复核后按退出码通用分支处理 |

**孤儿清理（启动必做）**：`run/frpc.pid` 记 `{pid, startedAt}`；pid 存活且 `/proc/<pid>/cmdline` 含 `libfrpc.so` → `android.os.Process.killProcess(pid)`（同 uid 允许），否则删文件。可消掉大部分"端口被占"误报。
### 7.4 网络事件与退避

**网络**：`onLost` 不重启不计数，`onAvailable` 立即探测。退避 `1,2,4,8,16,30,60s`（封顶 60s）：`loginFailExit=false` 已让 frpc 自愈，看门狗只在进程级故障时退避，避免互抢。连续 5 次 → `FAILED` + 告警（stderr 尾 20 行 + 日志入口），此后 5min 静默重试。

### 7.5 Doze 探测退让（10s → 30s → 60s）

| 设备状态 | 间隔 | 依据 / 成本 |
|---|---|---|
| 屏幕亮且应用可见 | **10s** | 秒级反馈；单次 ~2–5ms CPU + 一条回环连接 |
| 息屏（非 Doze） | **30s** | 8640→2880 次/天；检测时延 ≤30s；业务由 frpc heartbeat(30s/90s) 兜底 |
| Doze（`isDeviceIdleMode`） | **60s** + 15min 闹钟 | Doze 下 `Handler` 不保证准点（CPU 会睡），可靠的是 L4 闹钟；60s 只在唤醒窗口补刀 |

取舍：Doze 中即使早发现也无法拉起网络（网络本身被挂起），缩短间隔只增加唤醒成本、不改善可用性。按每次唤醒 ~5ms@~100mA 估算，60s 比 10s 少约 7000 次/天、省 1–3mAh/天（量级估算）。

## 8. 失效场景矩阵

| 场景 | 隧道存活 | 恢复路径 | 用户可见症状 |
|---|---|---|---|
| 划掉最近任务 | **通常存活**（`stopWithTask=false`） | 无需恢复；ROM 若杀 → `START_STICKY` 重建 + `onTaskRemoved` 自检 | 无感；通知短暂消失后回来 |
| 重启手机 | 死 → 自动恢复 | `LOCKED_BOOT_COMPLETED`（轻量）→ 解锁后 `BOOT_COMPLETED`/`USER_UNLOCKED` 正式启动；自启被禁则不恢复 | 开机 3–8s 后「3 条在线」；未解锁显示「等待解锁」 |
| 系统 force-stop | **死，物理上不可自动恢复** | 只能用户手动打开 App（清除 stopped 标志） | 通知消失、外网 502/超时；诊断页红字「上次为强行停止」 |
| 低内存回收（LMKD） | 死 → 尽力恢复 | `START_STICKY` 重建（5–10s，可能推迟）+ L4 心跳 | 30s~15min 断流，恢复后通知刷新 |
| 从未启动过 | 死 | 仅 `BOOT_COMPLETED` 能拉起（且装后须重启过）；否则无入口 | 全新安装"看起来没装"——首启必须引导点一次「启动」 |
| 被系统休眠（hibernation） | 死；权限可能被撤 | 打开 App / 点通知解除；诊断页提示"被系统休眠过" | 长期不用后全灭，`POST_NOTIFICATIONS` 可能已丢 |
| 系统升级 OTA / 覆盖安装 | 死 | `MY_PACKAGE_REPLACED` + OTA 后首次开机 `BOOT_COMPLETED` | 升级后首次开机自动回线（需解锁） |
| 用户撤销通知权限（13+） | **存活** | 无需恢复；FGS 照常跑 | 通知栏没有常驻项，用户以为没在跑 |
| 用户点「全部停止」 | 主动停止（`suppressedUntilUserStart=true`） | 只能用户再点启动，所有自动路径被抑制 | 通知消失、列表全灰（设计上正确） |

**`force-stop` 之后不设计任何恢复**：`FLAG_STOPPED` 取消所有 alarm/job/receiver，任何自复活只能靠系统漏洞或伪装，我们不做。同理不做：ROM 管家禁用自启（用户意志）、应用被 disable/卸载、FBE 从未解锁且 token 只在 CE、Doze 未加白名单（网络被挂起）。

## 9. 通知规范

| channel id | 名称 | importance | 用途 | 声音/振动 | 徽标 |
|---|---|---|---|---|---|
| `svc` | 隧道运行状态 | `IMPORTANCE_LOW`(2) | FGS 常驻 | 无 | 否 |
| `alert` | 隧道异常 | `IMPORTANCE_HIGH`(4) | 连续 5 次失败、认证失败、端口冲突 | 默认 | 是 |
| `cert` | 证书到期 | `IMPORTANCE_DEFAULT`(3) | `notAfter-14d` 起每日最多一次 | 默认 | 是 |

`svc` 用 LOW 而非 MIN：`IMPORTANCE_MIN` 在多数 ROM 被折叠成灰条、无图标，用户既感知不到也无法从通知停止；LOW 是 FGS 常驻的行业基线。异常必须 HIGH：隧道断=服务对外不可用，需要打断用户。

模板（多隧道折叠）：
```
折叠：FrpDock · 3/5 条在线   [subText: frps.example.com]
      博客、NAS、调试端口 · 今日 ↑12.4MB ↓3.1MB
展开：InboxStyle，最多 5 行，异常优先、同级按 order：
      ● 博客 ONLINE 1.2KB/s   ● NAS RECONNECTING 12s   ○ 调试 DISABLED   … 还有 2 条
动作：[全部停止] [重连失败项]（contentIntent → 隧道列表页）
```
排序 `FAILED > RECONNECTING > STARTING > ONLINE > DISABLED`；更新节流：仅 Phase 变化或 ≥5s 才 `notify()`。

```kotlin
NotificationCompat.Builder(ctx, "svc")
  .setSmallIcon(R.drawable.ic_stat_tunnel).setContentTitle("FrpDock · 3/5 条在线")
  .setContentIntent(openAppPi)                        // FLAG_IMMUTABLE（API 31+ 必须）
  .setOngoing(true)                                   // 尽量不被划掉（13+ 用户仍可划，见下）
  .setOnlyAlertOnce(true).setShowWhen(false)
  .setCategory(Notification.CATEGORY_SERVICE)
  .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
  .setPublicVersion(publicVersion("FrpDock 运行中"))   // 锁屏不泄露隧道名/域名
  .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE) // 31+：避免通知延迟 ~10s
  .addAction(0, "全部停止", stopAllPi).build()        // PendingIntent.getService，IMMUTABLE
```

- `setOngoing(true)` 只是语义；**Android 13 起用户可划掉 FGS 通知**（服务继续跑），所以"通知是否存在"不能当存活判据，一律用 `ServiceState`/`dumpsys`。
- `FOREGROUND_SERVICE_IMMEDIATE` 针对 Android 12+ 后台起 FGS 时通知默认推迟约 10s；我们的场景用户明确期待立刻看到。
- `PRIVATE + publicVersion`：锁屏可见但隐藏隧道名与域名，避免泄露内网拓扑。

**Android 13+ 无通知权限降级**：`POST_NOTIFICATIONS` 被拒 → FGS 仍可启动（不抛异常），通知不入通知栏，服务在系统「活跃应用/Task Manager」可见且可被用户从那里停掉。策略：① 不因缺权限拒绝启动（保活优先）；② 首启与诊断页黄条「通知已关闭，你将看不到运行状态」+ 跳 `ACTION_APP_NOTIFICATION_SETTINGS`；③ App 内状态区作为唯一可靠视图；④ 用户拒绝 2 次后不再弹权限框。

## 10. WakeLock / WifiLock / 多播锁

| 锁 | 何时获取 | 超时 | 释放 | 备注 |
|---|---|---|---|---|
| `PARTIAL_WAKE_LOCK` `:probe` | 每次探测前后 | **3s**（`acquire(3000)`） | `finally { if (isHeld) release() }` | 保证 Doze 下探测真的执行 |
| `PARTIAL_WAKE_LOCK` `:tunnel` | 仅用户勾选"保持连接"且屏幕关且有 ONLINE 隧道 | 10min 续期 | 隧道全停/屏幕亮/用户取消 | **默认关**，常驻持锁是耗电主因 |
| `WifiLock` `FULL_LOW_LATENCY`(29+)/`FULL_HIGH_PERF`(26–28) | Wi-Fi + 保持连接 + 隧道 ONLINE | 同 `:tunnel` | 同上 | 现代设备收益有限，仅 Wi-Fi 场景 |
| `MulticastLock` | 仅存在 UDP 广播类隧道（mDNS/局域网发现） | 10min | 该类隧道全停/用户关闭 | frpc 的 TCP/UDP 隧道**不需要** |

泄漏防护三重：① 所有 `acquire` 必须 `try/finally`，评审把"无 finally 的 acquire"当错误；② `LockRegistry` 记 `{tag, at, expectedMax}`，`releaseAll(reason)` 供 `onDestroy`/兜底调用；③ 看门狗每轮 `sweep()`：`now-at > 2*expectedMax` 强制释放 + 记 `EVT_LOCK_LEAK`（诊断页可见）。

```kotlin
object LockRegistry {
  fun acquire(ctx: Context, tag: String, timeoutMs: Long) { held[tag] = Held(wl, now, timeoutMs); wl.acquire(timeoutMs) }
  fun release(tag: String) { held.remove(tag)?.lock?.let { if (it.isHeld) it.release() } }
  fun sweep(now: Long) = held.filterValues { now - it.at > it.expectedMax * 2 }
      .forEach { (tag, _) -> EventLog.record(EVT_LOCK_LEAK, tag); release(tag) }
  fun releaseAll(reason: String) = held.keys.toList().forEach(::release)
}
```

耗电估算（可复现）：充电 100% 拔电 → 关闭"保持连接"、开 3 条隧道 → `adb shell dumpsys batterystats --reset` → 静置 8h（Wi-Fi 与移动网络各测一轮）→ `adb shell dumpsys batterystats --charged <pkg> | sed -n '/Estimated power use/,+12p'` 取 uid 级 mAh → 交叉验证 `dumpsys deviceidle`（是否进过 idle）与 `dumpsys power | grep -i wakelock`（锁是否泄漏）。
目标：**整机待机 <2%/h**（4000mAh ≈ <80mAh/h），其中 FrpDock uid **<30mAh/h**；开启"保持连接"允许 +1%/h 并在 UI 明示代价。

## 11. 诊断页数据契约

```kotlin
data class Diagnostics(
  val app: AppInfo,            // versionName/Code、targetSdk/minSdk、abi
  val frpc: FrpcInfo,          // version 字符串、sha256、是否用户替换的 custom 二进制
  val fgs: FgsInfo,            // running / isForeground / foregroundServiceType / startCount / lastStartError
  val notification: NotifInfo, // areNotificationsEnabled、POST_NOTIFICATIONS、channel 状态
  val power: PowerInfo,        // isIgnoringBatteryOptimizations、standbyBucket、isDeviceIdleMode、isPowerSaveMode
  val boot: BootInfo,          // bootId、isUserUnlocked、autostartEnabled、lastBootAutostartOk、上次退出原因
  val admin: AdminProbe,       // endpoint、tcpOk、httpCode、bodyKind(FRPC/OTHER/TIMEOUT)、connectMs、httpMs
  val frps: FrpsProbe,         // dnsMs、resolvedIps、tcpMs、tlsOk、lastError
  val ports: PortInfo,         // 7400 归属(free/ours/other)、各隧道 localPort 是否 listen
  val network: NetInfo,        // type、isMetered、validated、operator、privateDns、ipv6
  val tunnelStates: List<TunnelState>,
  val events: List<Event>,     // 最近 50 条（环形缓冲）
)
```

| 字段组 | 数据来源 | 缺省/失败 |
|---|---|---|
| App / frpc | `PackageManager`；`frpc -v` 启动时执行一次并缓存 | 读不到标"未知"，不算错误 |
| FGS / 通知 | `ServiceState` + `NotificationManager.areNotificationsEnabled()` | — |
| 电源 | `PowerManager` / `UsageStatsManager.getAppStandbyBucket`(28+) | 28 以下桶显示 `N/A` |
| admin | 实测探测（同 §7.3），超时记 2000ms 上限 | `bodyKind=TIMEOUT` |
| frps | 独立探测（**不在看门狗里跑**） | 附 `UnknownHostException` 文本 |
| 端口 | `ServerSocket.bind` + `connect` | 无 root 不显示他人进程名 |
| 网络 | `ConnectivityManager`（`NET_CAPABILITY_VALIDATED`）/ `TelephonyManager` | 权限不足显示"未知" |

### 11.1 「一键体检」判定规则

| # | 症状（自动检出） | 可能原因 | 建议动作 |
|---|---|---|---|
| 1 | 事件含 `EVT_FORCE_STOPPED`，或"alarm 全丢 + bootId 未变" | 被强行停止/厂商清理 | 说明不可自动恢复 + 「立即启动」 |
| 2 | FGS running 但 `admin.bodyKind=TIMEOUT` | frpc 僵死 | 「重启隧道」 |
| 3 | `ports.7400=other` 或 `bodyKind=OTHER` | 端口被他人占用 | 「换 admin 端口并重启」（7401–7409） |
| 4 | admin 正常但 `frps.tcpMs` 超时 | frps 不可达/运营商封锁/域名错 | 「测试其它端口」+ 展示解析 IP |
| 5 | 隧道 localPort 无监听 | 本地后端（NAS/nginx）没起 | 「重新探测」+ 提示先起后端 |
| 6 | 日志含 `authentication failed` | token 错 | 「去改 token」 |
| 7 | 自启开 + `boot.lastBootAutostartOk=false` | ROM 拦截自启 | 「打开自启设置」（§5 深链） |
| 8 | 未忽略电池优化 且 桶 ∈ {rare, restricted} | Doze/待机桶限制 | 「加入电池优化白名单」 |
| 9 | `notification.enabled=false` | Android 13+ 权限被拒 | 「去开通知」 |
| 10 | 24h 内 `EVT_TASK_REMOVED` ≥3 且伴随退出 | 用户/ROM 反复清理 | 展示计数 + §5 话术 |

## 12. 日志与埋点（本地 only）

事件枚举固定：`EVT_BOOT_AUTOSTART_OK/FAIL`、`EVT_TASK_REMOVED(_SURVIVED)`、`EVT_PROBE`、`EVT_EXIT`、`EVT_RESTART`、`EVT_LOCK_LEAK`、`EVT_USER_STOP`、`EVT_FORCE_STOPPED`（启动时推断）、`EVT_PORT_TAKEN`。
存储：CE 环形缓冲 2000 行（≈400KB 上限，超出截断最旧）；DE 只留最近 100 条锁屏事件，解锁后合并。写盘前对 `token`/`password`/`Authorization`/`BEGIN PRIVATE KEY` 段脱敏（复用 DESIGN §10）。**无遥测、无上传**；「导出诊断包」= zip（诊断 JSON + 日志 + 脱敏 frpc.toml），由用户自行分享。

## 13. 与 v0.1（DESIGN.md）的冲突 / 修正

| # | v0.1 原文 | 本文件修正 | 原因 |
|---|---|---|---|
| 1 | §8.1 L2「`onTaskRemoved` 内 `startForegroundService`（延迟 1s）」 | 改"自检 + 必要时启动 + 必须 catch" | `stopWithTask=false` 时服务本不随任务死亡，无条件重建多余且 API 31+ 可能抛异常 |
| 2 | §8.3「L4 命中时先发高优通知再 `startForegroundService`」 | 顺序改为：白名单豁免 → 尝试启动 → 失败才发通知引导 | 发通知**不会**赋予启动 FGS 的资格，原描述会误导实现 |
| 3 | §3 平台层 `ConnectivityReceiver` | 改服务内 `registerDefaultNetworkCallback` | API 26 起 `CONNECTIVITY_ACTION` 不能 manifest 注册 |
| 4 | §8.2 只按"连续 3 次超时判僵死" | 扩为 §7.3 六种观察 | 只按超时会把"端口被占/未就绪"误判僵死，引发重启风暴 |
| 5 | §8.2 退避表未区分网络 | 补 `onLost` 暂停、`onAvailable` 立即探测 | 移动网络抖动会触发无意义重启 |
| 6 | §8.1 L4「15 min」无依据 | 补：Doze 下约 9min 一次上限，15min 是工程取值 | 避免被读成"15min 精确" |
| 7 | §8.4「不使用 `IMPORTANCE_MIN`」 | 保留，补 Android 13 起可划掉 FGS 通知 | 通知存在与否不能作存活判据 |
| 8 | §8.3 只提 `specialUse` | 补 `<property PROPERTY_SPECIAL_USE_FGS_SUBTYPE>` 必填与 Play 审核 | 34+ 缺 property 会被 Play 拒；侧载无影响 |
| 9 | §8.3「`REQUEST_IGNORE_BATTERY_OPTIMIZATIONS` 引导」 | 默认跳 `ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS` 列表页，直接申请弹窗作备选 | 直接申请受 Play 政策限制，部分 ROM 忽略 |
| 10 | §3 架构图 `HeartbeatReceiver(AlarmManager)` | 保留，补"单次链式重排，收到必重排" | `setRepeating` 自 API 19 起不精确且被批量对齐 |

## 14. 待实测（M1/M4 回填）

① HyperOS 2 / ColorOS 15 / OriginOS 5 自启动组件是否改名（`pm resolve-activity` 逐个验）；② 冷启动到 ONLINE 的 P50/P95（§2.1 预算是否成立）；③ Doze 下 `setAndAllowWhileIdle` 的实际间隔分布（`dumpsys deviceidle` + 事件时间戳）；④ 各 ROM"划掉任务"是 kill 还是 force-stop（`dumpsys activity services` 前后对比）；⑤ 8h 待机耗电（§10 步骤）确认 <2%/h，以及 Android 16 JobScheduler 配额是否影响既有路径（预期不影响）。
