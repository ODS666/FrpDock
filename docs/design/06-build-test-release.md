# 06 · 工程结构、构建打包、测试策略、真机验收与发布

> 读者：实现者（一个人）。只写「怎么落地」，取舍依据见 [`docs/DESIGN.md`](../DESIGN.md)（v0.1），不重复。
> 环境：【用户机】= 你的 Windows + Android Studio；【CI】= GitHub Actions；【真机】= arm64 手机；【本机】= 写文档的 Agent，无 JDK/SDK/adb/gradle。凡「跑起来才知道」的结论标 **待实测**，并写明命令与执行方。

## 0. 三条硬约束

| # | 约束 | 直接后果 |
|---|---|---|
| C1 | 交付可编译源码，用户本机出包 | 不提交 apk/keystore；`local.properties` 进 gitignore；每条命令注明在哪台机器执行 |
| C2 | APK ≤ 15MB（含 frpc，单 ABI） | 依赖按「每 MB 换来的功能」取舍（§5）；frpc 以 deflate 进包约 4~5MB |
| C3 | `targetSdk=36`、`minSdk=26` | Android 10+ 私有目录不可 exec（§3.4）→ frpc 只能从 `nativeLibraryDir` 跑，「用户替换二进制」必须重新设计（§4.5） |

## 1. 工程结构

### 1.1 决策表：单 module vs 多 module

| 维度 | 单 module `:app` + 包分层 | 多 module（`:core` + `:app` + `:feature-*`） |
|---|---|---|
| 增量编译 | 改一人类 → 整模块 kotlinc（~7k 行：首编 60~90s、增量 8~15s，待实测） | `:core` 改动要重编 `:core`+`:app`；模块 <5 时配置阶段更慢，无净收益 |
| 边界强度 | 约定 + 一条 Gradle 任务机检（§1.4），`import android.*` 直接 fail | 编译期硬边界（`:core` 无 android.jar） |
| 单人维护 | 1 套 build + 1 个 version catalog | 每模块一套 build、要判 `api/implementation`、版本仍靠人盯 |
| Compose 预览 | 与 App 同 module，改 `@Preview` 触发 app 编译（可接受） | 拆 `:ui` 才能独立编译，但预览仍须全编，收益 < 成本 |
| 测试隔离 | 纯 JVM 逻辑靠包规则隔离（可机检） | 天然可 `test`，但缺 SDK 时整个构建仍起不来（§6.6），收益打折 |
| **结论** | ✅ **选它**；拆分触发条件：`domain/` > 8k 行或出现第二个消费方 | — |

**理由**：复杂度集中在 `domain/`（解析/归一化/渲染/证书），而它恰好是纯 JVM，一条 15 行任务就能守住边界。**失败模式**：某天有人在 `domain/` 里 `import android.util.Log`，`test` 立刻要 Robolectric，测试慢 10 倍 → 缓解即 §1.4。

### 1.2 目录树

```
frp-dock/
├─ settings.gradle.kts  build.gradle.kts  gradle.properties
├─ gradle/libs.versions.toml        # 版本唯一来源，禁止模块内写死版本号
├─ .gitattributes                   # testdata/** -text（§6.2 Windows 换行陷阱）
├─ app/
│  ├─ build.gradle.kts
│  └─ src/main/
│     ├─ AndroidManifest.xml
│     ├─ java/dev/frpdock/{FrpDockApp.kt, ui/, domain/, data/, platform/}
│     │                            # domain: model import render runtime tls（禁 import android.*）
│     ├─ jniLibs/arm64-v8a/libfrpc.so    ← tools/fetch-frpc.sh 落盘，不入 git
│     └─ res/                      # 仅 mipmap/values/xml（无 XML layout）
│  └─ src/{test,androidTest}/      # 纯 JVM 单测 / 仪器测试
├─ testdata/{import/{ini,toml,json,yaml}/, render/<case>/{input.json,expected.toml}, certs/}
├─ tools/{frpc.lock, fetch-frpc.sh, gen-cert-fixtures.py, check.ps1, frpc.cache/}
├─ deploy/dev/{docker-compose.yml, frps.toml, html/, certs/}
└─ docs/{DESIGN.md, design/*.md}
```

**为什么 `jniLibs` 不入 git**：15MB 二进制 × 每次升级 = 仓库膨胀且历史不可删；用 `frpc.lock` 的 sha256 + 一次性脚本替代。代价是 clone 后必须联网跑一次脚本（Gradle 会检查并给明确报错，§4.2）。

### 1.3 包依赖方向（单向）

`ui → domain ← data`；`platform → data/domain`；`domain` 不知道自己被谁调用——`FrpcSupervisor` 通过构造参数拿 `ProcessLauncher`/`Clock`/`AdminApi` 三个接口，这也是 §6.4 能用假替身的前提。

### 1.4 边界机检（进 `check`，CI 必跑）

```kotlin
val checkDomainPurity by tasks.registering {
    val dir = layout.projectDirectory.dir("src/main/java/dev/frpdock/domain"); inputs.dir(dir)
    doLast {
        val bad = dir.asFile.walkTopDown().filter { it.isFile && it.extension == "kt" }
            .flatMap { f -> f.readLines().withIndex()
                .filter { (_, l) -> l.trimStart().startsWith("import android.") }
                .map { (i, l) -> "${f.name}:${i + 1}: $l" } }.toList()
        if (bad.isNotEmpty()) error("domain 层禁止依赖 android.*：\n" + bad.joinToString("\n"))
    }
}
tasks.named("check") { dependsOn(checkDomainPurity) }
```

## 2. 版本策略

### 2.1 原则：**最低可行 + 可升**，不是「用最新版」

只锁 4 个数字（AGP / Kotlin / BOM / compileSdk）；每次升级**只动一个数字**，跑完 §9.2 再提交；大版本跳变（AGP 8→9、Kotlin 2.3→2.4）单独开分支，升不动就记进 §11 不阻塞功能；不追 alpha/beta/RC，`libs.versions.toml` 禁用 `+`/`latest.release`。
**失败模式**：写了通配符，某天构建突然红且无法定位（依赖漂移）。

### 2.2 一个具体可用组合（照抄；不匹配按 §2.4 调）

| 组件 | 锁定值 | 为什么是它 | 验证（【用户机】） |
|---|---|---|---|
| JDK | **17**（Temurin / Studio 自带 JBR 17） | AGP 8.13 最低 17；CI 与本机保持一致少一个变量 | `./gradlew -version` |
| Gradle wrapper | **8.14.3** | AGP 8.13 要求 ≥8.13 | 同上 |
| AGP | **8.13.0** | 支持 `compileSdk=36`；仍是「显式 Kotlin 插件」模型。AGP 9 的 built-in Kotlin 对单人项目是纯风险，首版不碰 | `:app:dependencies` 能出图 |
| Kotlin / `.plugin.compose` | **2.3.0** / **2.3.0**（`version.ref="kotlin"`） | 同代可用；Compose 编译器插件必须与 Kotlin 严格同版本 | `buildEnvironment \| grep kotlin` |
| Compose BOM | **2026.06.00** | 2026 年中稳定 BOM；只写 BOM，不写各库版本 | `:app:dependencies --configuration releaseRuntimeClasspath` |
| compileSdk / targetSdk / minSdk | **36 / 36 / 26** | 见 §2.3 | `apkanalyzer manifest print <apk>` |
| buildTools | 不手写，用 AGP 默认 | 手写是又一个漂移源 | — |

> ⚠️ 以上组合只做了文档级核对，**没在本机跑过构建**（【本机】无 SDK）。不匹配时优先信 Studio 的 AGP Upgrade Assistant，其次按 §2.4 一次降一档；BOM 解析失败就从 `maven.google.com` 里实际存在的次新版本挑，别猜。

### 2.3 SDK 档位依据 + targetSdk 36 的强制变更

| 档位 | 值 | 依据 | 换掉的代价 |
|---|---|---|---|
| minSdk | **26** | `startForegroundService`+通知渠道在 26 才成立，更低要加「先 startService 再 startForeground」双路径（保活 +50 行）；`createDeviceProtectedStorageContext()` 24+ 供 Direct Boot；2026 年 API<26 设备可忽略 | 降到 24 只多覆盖极老设备，代码立刻复杂 |
| compileSdk | **36** | 需要 FGS `specialUse` 常量与 A15/16 行为开关类型；Play 也要求 target 36 | 用 35 会缺 16 的 lint，下次还得重来 |
| targetSdk | **36** | Play：2026-08-31 起新应用与更新须 target API 36（[政策页](https://support.google.com/googleplay/android-developer/answer/11926878)，日期与豁免**以该页为准**，本环境无法二次核实）；侧载不受限但没必要落后 | 停在 33/34 → 失去 Play，且 34 起 FGS 类型强制，早晚要改 |

| 强制变更 | 影响 | 对策 |
|---|---|---|
| A14 FGS 必须声明 type | 缺 → `MissingForegroundServiceTypeException` | `android:foregroundServiceType="specialUse"` + `<property android:name="android.app.PROPERTY_SPECIAL_USE_FGS_SUBTYPE" android:value="frp tunnel client"/>` |
| A15 `dataSync` 6h/24h 上限 | 类型用错会被掐断 | 用 `specialUse`（侧载无审核问题；Play 见 §10.4） |
| A15 edge-to-edge 强制 | 内容被系统栏压住 | `enableEdgeToEdge()` + `WindowInsets` padding |
| A15 16KB 页设备 | `.so` 对齐/`p_align` 不匹配可能无法 exec | §4.3 的 `readelf` 检查；**待实测** |
| A13 通知权限 | 无权限时 FGS 通知不可见（服务仍在） | 首启请求 `POST_NOTIFICATIONS`，拒绝时首页顶部提示 |

### 2.4 可升路径与 ABI

| 想升 | 前置 | 一次动的变量 | 回退 |
|---|---|---|---|
| AGP 8.13 → 8.14/8.15 | Studio 推荐 | 仅 AGP（Gradle 若要求随之升） | 改回 8.13.0 |
| Kotlin 2.3 → 2.4 | compose 插件同步 | Kotlin + 插件（算一个变量） | 同上 |
| BOM → 更新 | 先跑 `:app:test` + 手工 M3 | 仅 BOM | 同上 |
| AGP 8 → 9 | 单独分支、按官方迁移文档 | 一次到位，不混功能改动 | 分支丢弃 |

**ABI/splits**：只打 `arm64-v8a`（minSdk 26 设备 64 位 >99%，每多一 ABI +4~5MB 直接击穿预算）；`splits` 关闭（单 ABI 无收益）；写法 `defaultConfig { ndk { abiFilters += "arm64-v8a" } }` 以裁掉第三方 AAR 带进来的 `.so`；32 位不支持（需另下 `frp_0.72.0_linux_arm.tar.gz`，预算重算）。

## 3. jniLibs 与可执行位（最容易被静默搞坏的一环）

### 3.1 机制：为什么「改名 .so 塞 jniLibs」能跑

- `extractNativeLibs="true"` → PackageManager 安装时把 `lib/**` 解压到 `/data/app/~~<hash>/<pkg>-<hash>/lib/arm64/`，属 `apk_data_file`，SELinux 对 app 域**允许 execute**，权限位 `-rwxr-xr-x`（**待实测**，个别 ROM 为 0711）；`ApplicationInfo.nativeLibraryDir` 指向该目录。
- `extractNativeLibs="false"` → 库以 **STORED（未压缩、页对齐）** 留在 APK，由 linker mmap 给 `System.loadLibrary`；**磁盘上没有可执行文件**，`ProcessBuilder` 无从下手。

`android.packaging.jniLibs.useLegacyPackaging = true` = 「让 AGP 在合并 manifest 时写 `extractNativeLibs="true"`，并把 `.so` 以 deflate 压缩进 APK」。压缩副作用正是我们要的：15MB 的 frpc 在包里只占 4~5MB。

### 3.2 四种组合的结果表

| # | `useLegacyPackaging` | 合并后 `extractNativeLibs` | APK 内 `lib/` | `nativeLibraryDir` 有文件 | 能 exec | 备注 |
|---|---|---|---|---|---|---|
| A | `true` | `true` | deflate 压缩 | ✅ `-rwxr-xr-x` | ✅ | **本项目采用** |
| B | `false`（AGP 默认） | `false` | STORED、4K/16K 对齐 | ❌ 空目录 | ❌ | 最常见「为什么 exec 不到」 |
| C | `true` 但 manifest 手写 `false` | `false`（manifest 优先，AGP 只警告） | 同 B | ❌ | ❌ | 有人「优化启动速度」手改 |
| D | `true` 但某 AAR 设 `false` | 不确定 | 不确定 | 不确定 | ❌/不确定 | 用 `tools:replace="android:extractNativeLibs"` 强压 |

**失败模式（C/D）**：路径存在但目录为空，`ProcessBuilder(nativeLibraryDir + "/libfrpc.so")` 报 `error=2, No such file or directory`——像「打包丢了」，实为 manifest 合并被改。

### 3.3 真机验证可执行位【用户机 + 真机】

```bash
grep -o 'extractNativeLibs="[a-z]*"' app/build/intermediates/merged_manifests/debug/*/AndroidManifest.xml  # 期望 true
adb shell dumpsys package dev.frpdock | grep -iE "EXTRACT_NATIVE_LIBS|legacyNativeLibraryDir|primaryCpuAbi"
adb shell "run-as dev.frpdock ls -l /data/app/*/*/lib/arm64/"                                   # 期望 -rwxr-xr-x
adb shell "run-as dev.frpdock sh -c '/data/app/*/*/lib/arm64/libfrpc.so --version'"             # 期望 0.72.0
```

App 内自检（诊断页展示）：

```kotlin
val f = File(applicationInfo.nativeLibraryDir, "libfrpc.so")
Log.i("FrpcBin", "path=${f.absolutePath} exists=${f.exists()} size=${f.length()} canExec=${f.canExecute()}")
val p = ProcessBuilder(f.absolutePath, "--version").redirectErrorStream(true).start()
Log.i("FrpcBin", "exit=${p.waitFor()} first=${p.inputStream.bufferedReader().readLine()}")
```

| 现象 | 判定 | 处置 |
|---|---|---|
| `exists=false` | 组合 B/C/D | 回 §3.2 修 `useLegacyPackaging` 与 manifest |
| `canExec=false` | 挂载 `noexec` 或权限被改 | `adb shell mount \| grep /data`；定制 ROM 才见 |
| `canExec=true` 但抛 `EACCES` | SELinux `avc: denied { execute }` | `adb logcat \| grep avc`；此类设备降级并在诊断页说明 |
| exec 成功但 frpc 立刻退、日志 `i/o timeout` | **不是打包问题**：缺 `INTERNET`（子进程继承 app uid）或 frps 不可达 | 查 manifest `INTERNET`，M1 第一大坑 |

### 3.4 assets→files 替代方案：**结论是不可行**（别写进产品）

| 约束 | 说明 |
|---|---|
| Android 10（API 29）行为变更 | `targetSdk ≥ 29` 的应用**不能再执行应用主目录**（`/data/user/0/<pkg>/`）中的文件；我们 target 36，`files/bin/frpc` 必然失败，`chmod 700` 无用——拦的是 SELinux `execute`，不是权限位 |
| W^X | 同一策略另一面：可写目录内容不许执行；`Runtime.exec`/`DexClassLoader` 都绕不过，缺的是 sepolicy 规则 |
| 表现 | `IOException ... error=13, Permission denied` + `logcat` 的 `avc: denied { execute } for path=.../files/bin/frpc` |
| 唯一例外 | API ≤28 老设备（仍是 `untrusted_app_28` 域，允许 `app_data_file:file execute`），minSdk 26 只覆盖 26/27/28，占比极小 |
| 结论 | **不作为产品路径**；若给老设备留后门，只在 `SDK_INT <= 28` 尝试，`File.setExecutable(true)` 返回 false 就放弃 |

## 4. frpc 二进制准入

### 4.1 来源与命名

| 项 | 值 |
|---|---|
| 项目 / 许可 | `github.com/fatedier/frp` / Apache-2.0 |
| 版本 | **0.72.0**（2026-11-04 latest；DESIGN.md 的「0.6x」应上移，见 §4.4 与 §13） |
| 资产 | `frp_0.72.0_linux_arm64.tar.gz`（内含 `frpc`/`frps`/`LICENSE`，无子目录，`tar -xzf x.tgz frpc` 取单文件） |
| URL | `https://github.com/fatedier/frp/releases/download/v0.72.0/frp_0.72.0_linux_arm64.tar.gz` |
| 落盘 | `app/src/main/jniLibs/arm64-v8a/libfrpc.so`（只改名；**不做 UPX**：AV 误报 + 启动变慢 + 可能破坏 exec） |

### 4.2 校验：`tools/frpc.lock` + 脚本（sha256 是唯一信任锚）

```bash
# tools/frpc.lock（入 git）: FRPC_VERSION=0.72.0
# FRPC_URL=<上面的 URL>
# FRPC_SHA256=__FILL_ME__          ← 首次下载后回填，只做一次「信任引导」
# ---- tools/fetch-frpc.sh（【用户机】Git Bash /【CI】ubuntu 均可）----
set -euo pipefail; cd "$(dirname "$0")/.."; . tools/frpc.lock
dst=app/src/main/jniLibs/arm64-v8a/libfrpc.so; cache=tools/frpc.cache/frp_${FRPC_VERSION}_linux_arm64.tar.gz
mkdir -p tools/frpc.cache app/src/main/jniLibs/arm64-v8a
[ -f "$cache" ] || curl -fL --retry 3 -o "$cache" "$FRPC_URL"
[ "$FRPC_SHA256" = "__FILL_ME__" ] && { echo "回填这一行进 lock:"; sha256sum "$cache"; exit 1; }
echo "$FRPC_SHA256  $cache" | sha256sum -c - || { echo "sha256 不匹配，拒绝使用"; exit 1; }
tmp=$(mktemp -d); tar -xzf "$cache" -C "$tmp" frpc; size=$(stat -c%s "$tmp/frpc")
{ [ "$size" -gt 8000000 ] && [ "$size" -lt 20000000 ]; } || { echo "体积异常: $size"; exit 1; }
install -m 0644 "$tmp/frpc" "$dst"; echo "ok: $dst ($size bytes)"
```

Gradle 兜底（防「忘了跑脚本」打出没有 frpc 的 APK）：`preBuild` 依赖一个 `verifyFrpc` 任务，检查文件存在、`length > 8_000_000`、`frpc.lock` 不含 `__FILL_ME__`，任一不满足即 `require(...)` 抛错。

### 4.3 静态链接与架构验证

```bash
file app/src/main/jniLibs/arm64-v8a/libfrpc.so      # 期望 ELF 64-bit ... ARM aarch64, statically linked
readelf -d app/src/main/jniLibs/arm64-v8a/libfrpc.so | grep NEEDED    # 期望无输出
readelf -l app/src/main/jniLibs/arm64-v8a/libfrpc.so | grep -E "LOAD|INTERP"  # 无 INTERP；Align ≥0x1000
```

若是 `shared object` 或动态链接（有 `INTERP`/`NEEDED`），装上就是 `error=2`：frpc 依赖 glibc，Android 的 bionic 不兼容。官方 release 用 `CGO_ENABLED=0`，但**每次升级都要用 `file` 再确认一遍**（构建方式可能变）。

### 4.4 升级流程（5 步 + 回滚）

| # | 动作 | 通过标准 |
|---|---|---|
| 1 | docker 起 frps 0.7x + 新 frpc，`--version`、连一次、`GET /api/status` | 能登录、能读状态 |
| 2 | 改 lock 的 `FRPC_VERSION`/`FRPC_URL`，sha256 清空 | — |
| 3 | `tools/fetch-frpc.sh`（回填 sha256 后再跑） | 校验通过 |
| 4 | `./gradlew :app:testDebugUnitTest` + §8 的 M1 三条 | 全绿 |
| 5 | 一个 commit 只含 `frpc.lock` | diff 只有 1 个文件 |

**回滚**：`tools/frpc.cache/` 保留前两个 tarball，回滚 = lock 改回旧版本 + 重跑脚本 + 重打包，**不需要联网**。
**策略**：不跟 frps 最新版（跨 1~2 个小版本兼容），只在安全公告或明确 bug 时升，其余时间保持 0.72.0。

### 4.5 用户可替换二进制：校验与拒绝策略

**结论先行**：`targetSdk 36` 下「用户把 frpc 丢进 `files/frpc/custom/frpc` 然后直接 exec」在 Android 10+ **不可能成功**（§3.4）。

| 方案 | 可行性 | 决策 |
|---|---|---|
| A 运行期替换并 exec（DESIGN §7.1 原文） | A10+ ❌ / API≤28 ✅ | **降为实验性、默认关闭**，保留 30 行 + 失败回退，UI 不宣传 |
| B 构建期替换（用户改 `frpc.lock` 重打包） | ✅ 所有版本 | **唯一推荐路径**，写进 README「换 frpc 版本」 |
| C 运行期替换 + root | ✅ 但违背 DESIGN §1「不做 root」 | 不做 |

方案 A 若实现须**全中**才放行：① 存在且 `8MB < size < 20MB`；② ELF 头 `\x7fELF`/`EI_CLASS=2`/`e_machine=0xB7`（拒绝文案「这不是 arm64 的 Linux 可执行文件」）；③ 无 `PT_INTERP`/`DT_NEEDED`（不足 40 行即可解析）；④ sha256 命中内置 `frpc-allowlist.json` **或** 手输 expected sha256 + 勾选确认；⑤ `--version` 5s 内退出码 0，否则提示「你的系统不允许在应用私有目录执行文件（Android 10+ 限制），请改用构建期替换」并**自动回退** `nativeLibraryDir/libfrpc.so`。
**「无签名怎么办」**：独立 ELF 没有平台级签名可验，上游也只提供哈希（**待实测**：若 release 页附 `frp_sha256_checksums.txt`，改为拉该文件校验比白名单省维护）。可用手段只有 **sha256 白名单**（成本 = 每次升级加一行）+ **明确风险提示**（说清「你放进来的东西拥有本 App 的全部权限」）。策略必须**默认拒绝**：未命中白名单不许一键通过。

### 4.6 许可证

Apache-2.0 → APK 内须提供 `LICENSE`（`res/raw/frp_license.txt`，关于页可点开）并注明「包含 fatedier/frp 0.72.0」。不影响运行，属上线 checklist 项。

## 5. 依赖清单与体积预算

### 5.1 必需依赖（`libs.versions.toml` 唯一来源）

| 依赖 | 用途 | 估算 | 备注 |
|---|---|---|---|
| `compose-bom` + `ui`/`material3`/`ui-tooling-preview` | 全部 UI | ~2.2MB dex + 0.3MB res | 不引 `material-icons-extended`（+2MB），十来个图标用 `icons-core` 或自绘 path |
| `activity-compose` | `ComponentActivity`+`setContent` | ~0.05MB | 替代 `appcompat`（省 ~0.4MB） |
| `lifecycle-runtime-compose`/`viewmodel-compose`/`service` | `collectAsStateWithLifecycle`、`viewModel()`、`LifecycleService` | ~0.13MB | |
| `kotlinx-coroutines-android` | 并发 | ~0.15MB | |
| `kotlinx-serialization-json` | 配置/备份模型 | ~0.35MB | 无反射，R8 友好 |
| `datastore-preferences` | 开关、上次选中 profile | ~0.2MB | 换 Flow + 原子写，值 |
| `androidx.documentfile` | SAF 导入/导出 | ~0.03MB | |
| `androidx.core-ktx` | `NotificationCompat` 等 | ~0.1MB | 多由 Compose 传递引入 |
| **合计新增** | | **≈ 3.2MB** | 待实测（APK Analyzer） |

### 5.2 明确**不引入**

| 不引入 | 省下 | 替代 | 理由 |
|---|---|---|---|
| Hilt/Dagger | ~0.6MB + 构建 3~5s | 手写 `AppContainer`（40 行对象图） | 注入点 <20 个，AP 成本 > 收益 |
| Room | ~0.5MB + KSP | `tunnels.json` 原子写（临时文件 + `renameTo`） | 「几十条隧道」用不上 SQL |
| Retrofit + OkHttp | ~1.0MB | **`HttpURLConnection`** 包 60 行 `AdminHttp` | 只有 3 个 loopback 端点，无 h2/连接池/拦截器需求 |
| Navigation-Compose | ~0.3MB | `sealed interface UiRoute` + `when`（4 屏） | 4 个屏不值得图路由，返回用 `BackHandler` |
| WorkManager | ~0.4MB | 复用 L4 心跳（`AlarmManager` 15min）做「每日一次」检查 | DESIGN §9.2 原写 WorkManager，见 §13 |
| Coil/图片库 | ~0.5MB | 图标用 vector | 无网络图片 |
| BouncyCastle | **+3.5~7MB** | 老 `.p12` 失败时提示 `openssl pkcs12 -in x.p12 -nodes -out x.pem` | 直接击穿预算；RC2/3DES 是长尾 |
| Firebase/Crashlytics/统计 | ~1MB+ | 无 | 与「无遥测」冲突（§10.3） |
| 截图回归（Paparazzi/Roborazzi） | 仅测试依赖 | 首版不做 | UI 还会大改，基线维护 > 收益 |

**bouncycastle 结论**：不要。Android 自带 BC 覆盖现代算法（AES/RSA/EC/PKCS#12 with PBES2），只有 2000 年代的老 `.pfx`（`pbeWithSHA1And40BitRC2-CBC`）会失败，一条 `openssl` 命令即可解决。**待实测**：用 §6.3 的 `p12-legacy` fixture 在真机确认失败信息友好。

### 5.3 体积预算（`assembleRelease` 后填实测）

| 项 | 预算 | 说明 |
|---|---|---|
| `classes.dex`（R8 后） | ≤ 3.5MB | Compose 是大头 |
| `lib/arm64-v8a/libfrpc.so`（deflate） | ≤ 5.0MB | **待实测**：`unzip -lv app-release.apk \| grep libfrpc` |
| `resources.arsc` + `res/` | ≤ 1.0MB | 无 XML 布局 |
| 其它（META-INF、kotlin 元数据） | ≤ 0.5MB | |
| **合计** | **≤ 15MB（目标 9~11MB）** | 留 4MB 给后续功能 |

CI 硬门：`[ "$(stat -c%s app-release.apk)" -le 15728640 ] || exit 1`；本地用 Studio 的 Build > Analyze APK。

### 5.4 R8 保留规则

```proguard
# kotlinx.serialization：唯一反射点（生成的 $$serializer 经伴生对象被查）
-keepattributes *Annotation*, InnerClasses
-keepclassmembers @kotlinx.serialization.Serializable class dev.frpdock.** {
    *** Companion; kotlinx.serialization.KSerializer serializer(...);
}
-keep,includedescriptorclasses class dev.frpdock.**$$serializer { *; }
```

frpc 与 R8 无关（被 exec 的外部二进制，不进 dex）；Compose 自带 consumer rules；`isShrinkResources`/`isMinifyEnabled` 只在 release 开，debug 关掉否则堆栈全废。
**验证**：release 包真机跑一遍 M2（导入 JSON/TOML）+ M5（证书）。序列化被裁表现为「导入后列表为空」——debug 包永远测不出来。

## 6. 测试策略分层

### 6.1 分层与边界

| 层 | 工具/位置 | 覆盖什么 | **不覆盖什么** | 谁跑 |
|---|---|---|---|---|
| L1 纯 JVM 单测 | JUnit4 + `kotlin.test`，`src/test` | 四格式解析、sniffer 打分、字段映射、冲突检测、渲染（黄金文件逐字节）、日志脱敏、备份编解码、退出码分类、退避序列 | Android API、Compose、真实进程、Keystore | 【用户机】+【CI】 |
| L2 证书单测 | 同 L1，`java.security` | PEM/DER/PKCS#12 解析、SPKI 匹配、SAN 通配、过期/未生效、链缺失、RSA1024 拒绝 | AndroidKeystore（设备相关） | 【用户机】+【CI】 |
| L3 Supervisor 单测 | 同 L1，注入 `FakeLauncher`/`FakeClock` | 退避表、连续 5 次→`FAILED`、3 次超时判僵死、断网暂停/恢复、退出码分类 | 真 frpc 的真实行为 | 【用户机】+【CI】 |
| L4 仪器测试 | `androidTest` + `createAndroidComposeRule` | Compose 语义树、`FrpcProcess` 真进程（`/system/bin/sh` 替身 + 真 `libfrpc.so --version`）、DataStore/Keystore 往返 | 重启/划任务/Doze/ROM 杀后台（不可自动化） | 【真机】，**不进 CI** |
| L5 手工验收 | §8 清单 | 保活、真 frps、证书绿锁、诊断页 | — | 【真机】 |

### 6.2 黄金文件测试（渲染器唯一可靠回归手段）

```
testdata/render/https2http_basic/{input.json, expected.toml}   # 期望渲染结果逐字节比对
```

```kotlin
@Test fun `https2http fragment byte for byte`() {
    val dir = File("src/test/resources/render/https2http_basic")
    val spec = Json.decodeFromString<TunnelSpec>(dir.resolve("input.json").readText())
    assertEquals(dir.resolve("expected.toml").readText(), renderer.fragment(spec, certDir = null))
}
```

`.gitattributes` 必须写（Windows 上不加必踩）：`testdata/**  -text`、`*.toml text eol=lf`、`*.kt text eol=lf`。
否则 `core.autocrlf=true` 的机器上 `expected.toml` 带 `\r\n`，比对永远失败，而报错看起来像「渲染逻辑错了」，能浪费半天。更新用 `-DupdateGolden=1` 显式开关，且该 diff **必须人工读一遍**。

### 6.3 证书 fixture（固定时间、可复现、入 git）

```python
# tools/gen-cert-fixtures.py —— 用 cryptography 才能指定过去的时间
from datetime import datetime, timezone
from cryptography import x509
from cryptography.hazmat.primitives import hashes, serialization
from cryptography.hazmat.primitives.asymmetric import rsa
from cryptography.x509.oid import NameOID
UTC = timezone.utc

def make(path, cn, sans, nb, na, key_size=2048):
    key = rsa.generate_private_key(public_exponent=65537, key_size=key_size)
    name = x509.Name([x509.NameAttribute(NameOID.COMMON_NAME, cn)])
    cert = (x509.CertificateBuilder().subject_name(name).issuer_name(name)
            .public_key(key.public_key()).serial_number(x509.random_serial_number())
            .not_valid_before(nb).not_valid_after(na)
            .add_extension(x509.SubjectAlternativeName([x509.DNSName(s) for s in sans]), False)
            .sign(key, hashes.SHA256()))
    open(f"{path}.key","wb").write(key.private_bytes(serialization.Encoding.PEM,
        serialization.PrivateFormat.PKCS8, serialization.NoEncryption()))
    open(f"{path}.crt","wb").write(cert.public_bytes(serialization.Encoding.PEM))

for args in [
    ("rsa2048_ok","blog.example.test",["blog.example.test","*.example.test"],(2020,2035),2048),
    ("expired","old.example.test",["old.example.test"],(2019,2020),2048),
    ("notyet","future.example.test",["future.example.test"],(2035,2036),2048),
    ("rsa1024","weak.example.test",["weak.example.test"],(2020,2035),1024),
]:
    make(f"testdata/certs/{args[0]}", args[1], args[2],
         datetime(args[3][0],1,1,tzinfo=UTC), datetime(args[3][1],1,1,tzinfo=UTC), args[4])
```

老算法 `.p12`（**必须被拒绝且文案友好**）：`openssl pkcs12 -export -legacy -inkey testdata/certs/rsa2048_ok.key -in testdata/certs/rsa2048_ok.crt -out testdata/certs/legacy_rc2.p12 -passout pass:test1234`

| fixture | 期望 |
|---|---|
| `rsa2048_ok` | 通过，`notAfter`=2035-01-01 |
| `expired` / `notyet` | 拒绝，文案含具体日期 |
| `rsa1024` | 拒绝「密钥长度过低」 |
| 错配（`expired.key` + `rsa2048_ok.crt`） | 拒绝「不是一对」 |
| 链缺失（只给叶证书，issuer 非自签） | 警告「中间证书缺失，浏览器可能不认」 |
| `legacy_rc2.p12` | 拒绝（不引 BC），文案给 `openssl` 转换命令 |

### 6.4 Supervisor 用假替身（不要用真进程）

`domain/runtime` 定义 `interface ProcessLauncher { fun launch(bin: String, args: List<String>, onLine: (String) -> Unit): Handle }`，生产实现是 `ProcessBuilder`，测试实现按脚本回调行与退出码。

| 场景 | 假替身行为 | 断言 |
|---|---|---|
| 启动即失败 | 立即 `exitCode=1` + stderr `address already in use` | `FAILED` + 换端口建议，**不进退避** |
| token 错 | `authentication failed` | 该 profile 暂停，不无限重试 |
| 连续失败 5 次 | 每次立即非零退出 | 第 5 次 `FAILED`，通知只发一次 |
| 僵死 | 进程活着、admin 超时 | 3 次超时（30s）→ SIGTERM → 3s → SIGKILL → 重启 |
| 断网 | `FakeNetwork(false)` | 不重启；`onAvailable` 后 1 次重启成功 |

这层不需要 `ProcessBuilder`、设备或 adb——纯 JVM，能在【CI】跑。

### 6.5 Compose 语义树（不做截图回归）

```kotlin
@get:Rule val rule = createAndroidComposeRule<MainActivity>()
@Test fun 在线隧道显示绿色徽标() {
    rule.onNodeWithTag("tunnel-card-blog").assertIsDisplayed()
    rule.onNodeWithContentDescription("状态：在线").assertExists()
    rule.onNodeWithText("3 条隧道在线").assertExists()
}
@Test fun 有阻塞冲突时应用按钮不可点() {
    rule.onNodeWithTag("apply-all").assertIsNotEnabled()
    rule.onNodeWithText("域名冲突：blog.example.com").assertExists()
}
```

规则：每个可点元素都要 `testTag`；断言用语义（`contentDescription`/`text`）不用像素。首版不做截图基线（UI 还在动），M6 后再评估。

### 6.6 「本机没有 SDK」时怎么办

事实：**AGP 在配置阶段就要 SDK**（读 `sdk.dir`/`ANDROID_HOME`），没有 SDK 时**任何 `gradlew` 任务都起不来**，包括 `testDebugUnitTest`。

| 想做的事 | 需要什么 | 备注 |
|---|---|---|
| 写解析/渲染/证书测试代码 | 只要编辑器 | 能写，跑不了 |
| 跑 L1/L2/L3 | **JDK 17 + cmdline-tools + `platforms;android-36` + `build-tools;36.0.0`（≈1.5GB）** | 最小可跑环境，**不需要 Studio/模拟器/真机** |
| 跑 L4 / 打 release | 上面的 + 设备（或 keystore） | 首版只在真机跑 L4 |

```bash
sdkmanager "platform-tools" "platforms;android-36" "build-tools;36.0.0"   # 【用户机】
# local.properties: sdk.dir=C\:\\Users\\<you>\\AppData\\Local\\Android\\Sdk
./gradlew.bat :app:testDebugUnitTest
```

## 7. 本地联调环境

### 7.1 `deploy/dev/docker-compose.yml`（起：`docker compose up -d`；停：`down`）

```yaml
services:
  frps:
    image: fatedier/frps:v0.72.0        # 拉不到就退回 snowdreamtech/frps:0.72.0
    command: ["-c", "/etc/frp/frps.toml"]
    restart: unless-stopped
    ports: ["7000:7000", "8080:8080", "8443:8443", "7500:7500"]
    volumes: ["./frps.toml:/etc/frp/frps.toml:ro"]
  web:
    image: nginx:1.27-alpine             # ① PC 当 frpc 时的本地后端 ② 验证 vhost 通不通
    ports: ["8081:80"]
    volumes: ["./html:/usr/share/nginx/html:ro", "./certs:/etc/nginx/certs:ro"]
```

### 7.2 `deploy/dev/frps.toml`（完整样例）

```toml
bindPort = 7000
vhostHTTPPort = 8080
vhostHTTPSPort = 8443          # 开发用 8443（本机 443 常被占），生产才写 443
# subdomainHost = "frpdock.test"

auth.method = "token"
auth.token  = "dev-token-change-me"

webServer.addr = "0.0.0.0"
webServer.port = 7500
webServer.user = "admin"
webServer.password = "admin"

log.level = "info"             # 容器里默认 stdout，够用
```

手机侧 `serverAddr` 填**电脑的局域网 IP**（`ipconfig` 看 Wi-Fi 网卡，如 `192.168.1.23`），不是 `127.0.0.1`——M1 最常见手误。

### 7.3 自签证书 + 无 Docker 退路

```bash
mkdir -p deploy/dev/certs && openssl req -x509 -newkey rsa:2048 -nodes -sha256 -days 825 \
  -keyout deploy/dev/certs/dev.key -out deploy/dev/certs/dev.crt \
  -subj "/CN=dev.frpdock.test" -addext "subjectAltName=DNS:dev.frpdock.test,DNS:*.frpdock.test"
```

手机访问 `https://dev.frpdock.test:8443` 会有证书警告（自签，正常）；验收「绿锁」要真证书 + 能解析的域名。

| 没有 Docker 时 | 做法 |
|---|---|
| Windows 直跑 | 下 `frp_0.72.0_windows_amd64.zip`，`./frps.exe -c deploy/dev/frps.toml`，手机同 Wi-Fi，`serverAddr=<PC 局域网 IP>` |
| 纯手机（热点） | 手机 A 开热点 → PC 连该热点 → `ipconfig` 得网关 `192.168.137.1` → frps 跑 PC（7000/8080）→ App 填 `192.168.137.1`，`localAddr` 指手机自己的服务 → 手机 A 浏览器访问 `http://192.168.137.1:8080` |
| 完全离线 | 真机 `run-as ... libfrpc.so --version` 打印版本即打包/exec 链路通（§3.3） |

**失败模式**：Windows 防火墙默认拦 7000/8080 入站 → 手机连不上而 frpc 日志只是超时；`telnet <PC-IP> 7000` 不通就是防火墙，不是 frp 配置。

## 8. 真机验收清单

### M1 骨架 + frpc 打包 + admin API

- [ ] `run-as ... ls -l /data/app/*/*/lib/arm64/` 显示 `-rwxr-xr-x libfrpc.so`
- [ ] 诊断页 `exists=true canExec=true`，`--version` 输出 `0.72.0`
- [ ] `type=tcp` 把手机 8080 暴露到 frps `remotePort=6000`，PC `curl http://<frps-ip>:6000` 返回 200
- [ ] `GET http://127.0.0.1:7400/api/status` 返回 JSON，`AdminApiCompat` 记录真实字段（实测形状是 `{type:[ProxyStatusResp…]}`，**没有 `proxies` 键**）；用 `live/` 保存的响应做基线
- [ ] `GET /api/reload` 判为「HTTP 2xx 且 body 无错误文本」（0.61 返回文本，0.72 返回空 body）
- [ ] 确认 frpc 侧**没有**代理级流量端点（traffic 在 frps 的 `/api/v2/proxies/{name}/traffic`）→ UI「今日流量」默认显示「—」而非报错
- [ ] 关掉隧道后该 proxy 消失或为 not running；前台通知文案含隧道数
- [ ] 手动 kill frpc → 10s 内自动重启回 ONLINE
- [ ] `type=http`（vhost）：`curl -H "Host: blog.example.test" http://<frps>:8080` 返回 200

### M2 导入 / 归一化 / 冲突

- [ ] 导入 0.4x `frpc.ini`（含 `[common]` + 2 个 proxy）→ 2 条，端口/域名/`use_encryption` 全对
- [ ] 导入 0.72 `frpc.toml`（`[[proxies]]`）→ 无重复、不丢字段；`json`/`yaml` 结果等价
- [ ] 未知键（如 `metadatas.foo`）在导出配置里原样出现
- [ ] 同 `proxyName` 二次导入 → 默认跳过，可选覆盖/改名
- [ ] 两条隧道 `customDomains` 相同 → 「全部应用」不可点 + 冲突原因明确
- [ ] `localPort` 无监听 → 仅警告仍可保存；杀 App 重开数据仍在（原子写没丢）

### M3 多隧道与 UI

- [ ] 5 条隧道同时在线，逐条显示状态徽标（流量位显示「—」，因 frpc 无该端点）
- [ ] 单独停一条 → 其余 4 条连接不断（`curl` 仍 200）；单独重启 3s 内回 ONLINE
- [ ] 日志页可按隧道过滤，环形缓冲 2000 行不涨内存
- [ ] 导出日志默认脱敏：`grep -i token` 无明文
- [ ] 深色模式 + 系统字体 1.3x 下无截断、无重叠
- [ ] 旋转屏幕不丢状态（`rememberSaveable`/ViewModel）

### M4 保活四层

- [ ] 划掉最近任务 → 15s 内服务回来（`dumpsys activity services | grep frpdock`）
- [ ] 重启手机（未解锁）→ 解锁后 30s 内回线
- [ ] 飞行模式 60s 再关 → 30s 内重连，不刷屏重启
- [ ] 锁屏 30min（Doze）→ 隧道仍在线（PC 侧周期 `curl` 全 200）
- [ ] 电池优化白名单未加时首页有引导条目且可跳系统页
- [ ] `adb install -r` 覆盖安装后服务自动恢复；故意填错 token → 红字「认证失败」不无限重试

### M5 证书与 https2https

- [ ] 导入 PEM（cert+key 分离）→ 通过，显示域名与到期日；现代 `.p12` + 口令 → 通过
- [ ] 口令错误 / 过期证书 / `legacy_rc2.p12` → 均为友好拒绝，后者给 `openssl` 命令
- [ ] 方案 A：外网 `https://<域名>:8443` 打开本地 `http://127.0.0.1:8080`，`openssl s_client` 核对指纹
- [ ] 方案 B：frps 无 443 时切 `type=tcp`，`https://<ip>:<remotePort>` 能通
- [ ] 换证书后 `reload` 即生效（0.72 支持热刷新）
- [ ] 停止服务后 `files/frpc/run/certs/` 无私钥残留

### M6 备份 / 诊断 / 打磨

- [ ] 导出 zip → 清数据 → 导入还原 → 隧道逐条一致；旧 schema 备份有明确迁移提示
- [ ] 诊断页显示 frpc 版本、`nativeLibraryDir` 自检、admin 探测、DNS、端口占用
- [ ] 故意让 frps 不可达 → 诊断页给出「哪一层断了」的结论（不只贴日志）
- [ ] 关于页含 frp LICENSE 与第三方声明
- [ ] 冷启动到首页可交互 < 1.5s（中端机，待实测）

## 9. CI 草案

### 9.1 GitHub Actions（【CI】，不上真机）

```yaml
name: ci
on: [push, pull_request]
jobs:
  build:
    runs-on: ubuntu-latest
    timeout-minutes: 25
    steps:
      - uses: actions/checkout@v4
      - uses: actions/setup-java@v4
        with: { distribution: temurin, java-version: '17' }
      - uses: gradle/actions/setup-gradle@v4      # 自动缓存 ~/.gradle
      - run: bash tools/fetch-frpc.sh             # 可用 actions/cache 缓存 tools/frpc.cache/
      - run: ./gradlew --no-daemon --stacktrace assembleDebug testDebugUnitTest lintDebug
      - name: apk size gate
        run: |
          f=app/build/outputs/apk/debug/app-debug.apk
          echo "apk=$(stat -c%s "$f") bytes"
          [ "$(stat -c%s "$f")" -le 15728640 ] || { echo "APK > 15MB"; exit 1; }
      - uses: actions/upload-artifact@v4
        if: always()
        with: { name: reports, path: '**/build/reports/**', retention-days: 7 }
```

**失败即红**：不加 `continue-on-error`，`lintDebug` 有 error 也退出非零。冷启动 6~9 分钟、缓存命中 3~4 分钟（**待实测**）。用 `assembleDebug` 而非 release（release 要 keystore）；`androidTest` 不进 CI（无真机，模拟器慢且不稳），靠 §8 手工。

### 9.2 没有 CI 时的本地脚本（`tools/check.ps1`）

```powershell
$ErrorActionPreference = "Stop"
bash tools/fetch-frpc.sh
.\gradlew.bat --no-daemon assembleDebug testDebugUnitTest lintDebug
if ($LASTEXITCODE -ne 0) { Write-Host "FAILED"; exit 1 }
$apk = Get-Item "app\build\outputs\apk\debug\app-debug.apk"
if ($apk.Length -gt 15MB) { Write-Host "APK 超预算"; exit 1 }; Write-Host "OK $([math]::Round($apk.Length/1MB,2)) MB"
```

**失败模式**：只在 Studio 点 Run（IDE 增量构建，可能跳过 lint 与单测）→ 提交后 CI 红。**Run ≠ 验证**。

## 10. 发布与合规

### 10.1 版本号

`versionName = 0.<minor>.<patch>`（语义化：minor 加功能、patch 修 bug）；`versionCode = major*10000 + minor*100 + patch`（`0.4.2→402`、`0.5.0→500`），**严格单调**，上限 2.1e9 可用到 `major=210`；tag `v<versionName>` + 3 行 CHANGELOG。**不要**用时间戳（看不出功能代际）或手工 +1（易忘 → Play 拒收）。

### 10.2 应用内更新检查：**不做**（结论）

| 方案 | 决策 | 理由 |
|---|---|---|
| 静默查版本（自建/GitHub API） | ❌ | 引入出网行为，与「无遥测」冲突；还要处理限流/失败/证书 |
| 用户点「检查更新」→ `ACTION_VIEW` 开 Releases 页 | ✅ 可选 | **不发任何请求**，零隐私成本、零维护 |
| 自动下载 APK + `REQUEST_INSTALL_PACKAGES` | ❌ | Play 对自更新敏感，需额外权限与签名校验，单人维护不划算 |

代价：用户可能长期停在旧版。缓解：CHANGELOG 写清修了什么；关于页显示当前 frpc 版本（排查时会看）。

### 10.3 隐私声明要点（可直接抄进「关于 → 隐私」）

1. 无遥测、无崩溃上报、无统计 SDK。
2. 出网只有两类：① frpc 子进程连你配置的 frps；② 你主动用「从 URL 导入」时访问你填的那个 URL。
3. 日志只在本地：环形缓冲 ≤2000 行、仅内存；导出默认对 `token`/`password`/私钥 PEM 头打码。
4. 权限逐条说明：`INTERNET`（隧道必需）、`FOREGROUND_SERVICE` + `..._SPECIAL_USE`、`POST_NOTIFICATIONS`、`RECEIVE_BOOT_COMPLETED`、`REQUEST_IGNORE_BATTERY_OPTIMIZATIONS`（可拒绝）。
5. 凭据本地加密：token/私钥走 AndroidKeystore，明文密钥仅运行期短暂存在，服务停止即删。

### 10.4 Play 风险 vs 只侧载

| 风险点 | 说明 | 侧载 | 上 Play |
|---|---|---|---|
| `specialUse` FGS | 需 Console 填用途并过审，「隧道/代理」可能被要求解释甚至拒 | 无影响 | 备文案 + 可能被拒 |
| `REQUEST_IGNORE_BATTERY_OPTIMIZATIONS` | Play 限制该权限仅用于核心功能必需场景 | 无影响 | 建议 Play 版**去掉权限**，只跳系统设置页 |
| 内置第三方二进制（frpc） | 非「动态下载代码」，通常允许；需 Apache-2.0 声明；扫描可能误报 | 无影响 | 在「数据安全」与描述里说明含隧道客户端 |
| 目标 API | 2026-08-31 起 target 36（以政策页为准） | 无影响 | 已满足 |
| 类目敏感 | 部分区域/审核员对内网穿透工具敏感 | 无影响 | 可能人工复核 |

**结论**：**侧载为主通道**（GitHub Releases 发签名 APK + sha256 + 安装说明），Play 为「能过就过」的第二通道且单独变体（去掉电池优化权限）。F-Droid 不推荐：要求从源码可复现构建，预编译 frpc 违反其政策。
**签名**：`signingConfigs` 从 `key.properties`（gitignore）读，minSdk 24+ 时 v2/v3 默认开启；发布前 `apksigner verify --print-certs`。**keystore 丢了老用户无法覆盖升级**——离线备份两份，这是唯一不可恢复的资产。

## 11. 风险登记册

| 风险 | 概率 | 影响 | 缓解 | 触发信号 |
|---|---|---|---|---|
| admin API 版本差异（`/api/status` 字段形状、reload 响应体差异） | 高 | 状态取不到，UI 残缺 | `AdminApiCompat` 启动探测端点与字段，宽容解析器通吃新旧两种 shape，失败退化到日志解析并标「近似值」 | 升级 frpc 后抛 404/字段缺失；M1 实测清单不符 |
| 厂商 ROM 杀后台（小米/华为/OPPO/vivo） | 高 | 隧道静默掉线，用户以为 App 坏了 | 四层防线 + 自启引导页 + 「需手动加白」文案；诊断页显示上次被杀时间 | 反馈「过一晚就断」；`dumpsys` 里服务不在但无崩溃日志 |
| FGS 政策继续收紧（`specialUse` 需证明、时限扩围） | 中 | 常驻能力受限，核心体验受损 | `specialUse` + 心跳兜底；保留 `connectedDevice` 评估（不推荐但留后路） | 新系统 beta 的 FGS 变更公告；`ForegroundServiceStartNotAllowedException` 增多 |
| PKCS#12 老算法（RC2/3DES）解析失败 | 中 | 部分老 `.pfx` 导入不了 | 不引 BC（体积），失败给 `openssl` 命令；`legacy_rc2.p12` fixture 常驻 | 该 fixture 从「拒绝且友好」退化成抛异常栈 |
| 用户 frps 无 443（只有 vhostHTTP 或纯端口） | 高 | 方案 A（https2http）不可用 | 导入时探测 443，主动建议方案 B；诊断页给端口探测结果 | 反馈「https 打不开但 http 可以」 |
| frpc 体积超预算（APK > 15MB） | 中 | 击穿体积目标 | 单 ABI + R8 + 不引 BC/OkHttp；CI size gate；升级前先看体积 | CI size gate 红；`libfrpc.so` > 5.5MB |
| `extractNativeLibs` 被改默认值（AGP 升级/AAR/手改） | 中 | frpc 无法 exec，核心功能全废 | §3.3 三处验证 + App 内自检进诊断页 + `preBuild` 校验 + 仪器测试跑 `--version` | 诊断页 `exists=false`；`error=2` |
| 16KB 页设备上 frpc 无法 exec | 低 | 新机型直接不可用 | 每次升级 `readelf` 查 `p_align`；向上游确认 16KB-ready；真机验证 | 16KB 设备 `ENOEXEC`；`Align 0x1000` |
| Go 二进制被 AV/Play 误报（用 UPX 更严重） | 中 | 用户装不上 / 被下架 | 不用 UPX；发布页给 sha256；说明「官方 frp 客户端改名」；误报时申诉 | 用户发「检测到风险」截图；Play 预审警告 |
| 单人维护停摆（生病/换工作/失去兴趣） | 中 | 项目停滞，用户无补丁 | 文档即产品（本文 + DESIGN.md 完整）；升级步骤脚本化；README 写「如何自行出包」 | 连续 2 个月无 commit；Issue 无回复 |
| 依赖升级破坏构建（漂移） | 中 | 无法出包，修起来耗时 | 版本全锁 + 一次只升一个 + CI 兜底；升不动记入本节而非阻塞 | 「只改版本号」的 commit 上 CI 红 |
| 本地联调环境不可用（Docker 装不上/7000 被拦） | 中 | M1 无法验证，进度卡住 | §7.3 三条退路（Windows 直跑/手机热点/仅 `--version`） | `docker compose up` 失败；`telnet <ip> 7000` 不通 |

## 12. 月度维护成本（一个人）

| 事项 | 频率 | 单次 | 说明 |
|---|---|---|---|
| frpc 版本评估（读 release notes/安全公告） | 每月 | 0.5h | 只在新版修了保活/协议/安全问题时才升 |
| 实际升级（docker 预检 + 真机回归） | 每季 1 次 | 2h | 按 §4.4 五步 |
| Android 新版本适配（行为变更、targetSdk 门槛） | 每年 1~2 次，摊月 | 1h | 主力是 edge-to-edge/FGS/权限；每年 8 月前必须做完 |
| 依赖升级（AGP/Kotlin/BOM/库） | 每月 | 1h | 一次只升一个，跑 §9.2 |
| Issue 分诊与回复（假设 20 个/月） | 每月 | 2h | 60% 是「frps 没开 vhostHTTPSPort」「token 错」，用模板回 |
| 发版（版本号 + CHANGELOG + 打包 + 上传 + sha256） | 每月 | 1h | 脚本化后可压到 20min |
| 自身基础设施（自己的 frps/域名） | 每月 | 0.5h | 仅自用时需要 |
| **合计** | | **≈ 7~8 h/月** | 有发布或大版本适配的月份 12~15h |

以上不含新功能开发——**可持续上限是「每月 8 小时维护 + 不做平台化」**；任何「加账号体系/节点市场/多协议」都会打破预算，应在 Issue 模板里直接回绝。

## 13. 与 v0.1 的冲突 / 修正

| # | DESIGN.md 原文 | 问题 | 修正 |
|---|---|---|---|
| 1 | §7.1「保留『用户可替换 frpc』入口（`files/frpc/custom/frpc`，校验后优先使用）」 | targetSdk 36 下 Android 10+ 禁止执行应用私有目录文件，该入口**技术上不可用**（§3.4） | 「构建期替换」为唯一推荐路径；运行期入口降为实验性、默认关闭、失败自动回退（§4.5） |
| 2 | §7.1「内置 frpc 0.6x（≥0.61）」 | 0.72.0 修了 yamux 会话关闭后的 100% CPU 忙循环与重连卡死，**直接影响保活质量** | 锁 0.72.0，升级策略见 §4.4 |
| 3 | §7.1「安装后落在只读 nativeLibraryDir，Android 允许在该目录 exec」 | 结论对但**缺前提**：只有 `extractNativeLibs=true` 才会解压出可执行文件 | 补「必须 `useLegacyPackaging=true`，否则该目录为空」（§3.1、§3.2） |
| 4 | §9.2「到期提醒：WorkManager 每日检查」 | 多 0.4MB 依赖，而 L4 心跳本来就有 15min 定时器 | 复用 `AlarmManager` 心跳做「每日一次」检查（§5.2） |
| 5 | §11 M1 验收「把本地 :8080 通过任意 frps 暴露」 | 没有 `vhostHTTPPort` 时 `type=http` 必失败，会被误判为打包问题 | M1 先用 `type=tcp` + `remotePort` 验收，再补 vhost 用例（§8 M1） |
| 6 | §7.7「隔离模式代价：内存 +8~15MB/进程」 | 偏乐观（Go 进程 RSS 常见 20~30MB，待实测） | 真机测一个 frpc 的 RSS 后回填，文案改「每进程 15~30MB」 |

**待实测汇总**：AGP 8.13 + Kotlin 2.3.0 + BOM 2026.06.00 能否解析【用户机】；frpc 0.72.0 体积与 sha256【用户机，`fetch-frpc.sh` 首次运行打印】；解压权限位是否 0755、16KB 设备能否 exec【真机，§3.3】；release APK 各构成项体积【用户机，Analyze APK】；单 frpc 进程 RSS【真机，`dumpsys meminfo`】；CI 冷/热耗时【CI】；中端机冷启动 <1.5s【真机，`am start -W`】。
