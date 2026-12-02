# FrpDock 详细设计：分册索引与共享契约

> 本目录是 [DESIGN.md](../DESIGN.md)（v0.2 总设计稿）的**展开与修正**。总稿保留决策与理由，分册落到实现细节。
> 状态：v0.2 已集成。文档面向"照着能写代码"的实现者。分册与 v0.1 的 12 条冲突已由 lead 裁决并回写总稿（见 DESIGN.md 附 A）。

## 阅读顺序

| # | 分册 | 覆盖总稿的 | 回答什么问题 |
|---|---|---|---|
| 01 | [配置导入](01-config-import.md) | 第 6 节 | 四种格式怎么嗅探/解析/归一化；冲突怎么判；预览与决策的契约；错误码与文案 |
| 02 | [运行时与 frpc 集成](02-runtime-frpc.md) | 第 5、7 节 | JSON Schema；渲染规则；admin API 兼容层与降级；进程与 Supervisor 状态机；退出码分类 |
| 03 | [保活与平台适配](03-keepalive-platform.md) | 第 8 节 | 四层防线怎么落地；Android 8~16 与各 ROM 的差异；看门狗时序；哪些场景物理上救不回来 |
| 04 | [证书与 https](04-tls-https.md) | 第 2、9 节 | 证书解析/校验/加密；方案 A（https2http）全参数；方案 B（自研 SNI 终结器）设计 |
| 05 | [界面与交互](05-ui-ux.md) | （总稿缺失） | 信息架构、导入向导、各屏契约、文案、主题与无障碍 |
| 06 | [构建·测试·发布](06-build-test-release.md) | （总稿缺失） | 工程结构、jniLibs 与可执行位、依赖与体积、测试分层、真机验收、风险登记 |

## 共享契约（所有分册必须一致，改动需同步 6 份文档）

### 固定路径（App 私有目录内的相对路径）

| 路径 | 用途 | 谁写 |
|---|---|---|
| `files/config/tunnels.json` | **唯一真相**，profiles + tunnels + source 溯源 | Repository（原子写） |
| `files/frpc/frpc.toml` | 渲染产物：公共段 + `includes` | ConfigRenderer |
| `files/frpc/proxies.d/*.toml` | 每隧道一片段；停用 = 改名 `.toml.disabled` | ConfigRenderer |
| `files/frpc/run/certs/` | 运行期解密出的证书与私钥（`0600`，Service 停止即删） | CertStore |
| `files/certs/<id>.crt` / `<id>.key.enc` / `index.json` | 证书库（私钥 Keystore 加密） | CertStore |
| `files/logs/` | 导出用日志（环形缓冲在内存） | LogBuffer |

### 固定端口

| 端口 | 用途 | 备注 |
|---|---|---|
| `7400` | frpc admin（`webServer`），隔离模式 `7400 + i` | 只绑 `127.0.0.1`，口令每次启动随机 |
| `8443` | 方案 B `SniRouter` 的本地 TLS 监听 | 仅方案 B 使用 |
| `8080` | 文档中的示例上游 HTTP 服务 | 用户实际端口可变 |
| `8081` | 方案 B 的 80→443 跳转监听 | 仅在用户要求时启用 |

### 术语表（大小写与拼写不得变）

`ServerProfile`、`TunnelSpec`、`TunnelState`、`Phase(DISABLED, STARTING, ONLINE, RECONNECTING, FAILED)`、`ImportPreview`、`Decision(ADD, OVERWRITE, SKIP, RENAME)`、`CertEntry`、`SniRouter`、`FrpcSupervisor`、`FrpcAdminClient`、`ConfigRenderer`、`ImportService`。

### 事实基准

- frp 语义：<https://gofrp.org>（客户端配置、客户端插件、admin API）。**命名定死**：`https2http` = 外网 HTTPS → 本地 HTTP、证书配在 frpc；`http2https` 是反方向。
- Android 行为：<https://developer.android.com>，引用处标注适用 API 级别。
- 凡是无法在本机（无 JDK/SDK/adb）验证的结论，标「待实测」并写出验证命令与在谁的机器上执行。

## 集成规则

1. 分册之间**不得互相修改**；跨册冲突由集成者（lead）裁决并在此处登记。
2. 分册若与 v0.1 总稿冲突，在该册末尾「与 v0.1 的冲突/修正」小节列出，由集成者统一回写总稿。
3. 数值（超时/退避/阈值/上限）必须在分册里给具体值，禁止「适当」「合理」。
4. 每条设计决策都要能回答"失败了会怎样"。

## 待用户拍板（不阻塞文档细化）

| # | 问题 | 默认取值（未答复时按此假设） |
|---|---|---|
| D1 | 应用名 / 包名 / 是否中英双语 | `FrpDock` / `com.example.frpdock`（占位）/ 中文优先、预留 i18n |
| D2 | 内置 frpc 二进制还是首次下载 | 内置（离线可用优先），体积预算 ≤15MB |
| D3 | 隔离模式是否进首版 | 进设计不进首版 UI（配置项保留，M6 后启用） |
| D4 | 是否做 SakuraFrp 配置预设 | **不做**（01 册结论：它导出的就是标准 frpc 配置，走通用管线即可；做专用预设等于维护一个会漂移的影子解析器） |
| D5 | 导入回滚的撤销窗口：5 分钟 / 留 3 个 batch 备份，还是降到 1 个 | 保持 5 分钟 + 3 个（每次 batch 只是几 KB 的 JSON，3 个备份的成本可忽略） |
| D6 | 平板双栏（≥600dp）是否进首版 | 不进（约 0.5 天，但首版没有平板用户；布局用 `WindowSizeClass` 预留分支即可） |

## 跨册冲突裁决记录（lead 维护）

| # | 冲突 | 裁决 | 依据 |
|---|---|---|---|
| C1 | 01 册说"不做 SakuraFrp 预设"，README 原 D4 说"做" | 采纳 01 册：**不做** | SakuraFrp 客户端导出的就是标准 frpc 配置，无需影子解析器 |
| C2 | 02 册证伪 v0.1 的 `/api/proxy/<name>/traffic` | 采纳 02 册：**frpc 无流量端点**，UI 显示「—」 | traffic 端点在 frps（`/api/v2/proxies/{name}/traffic`），不在 frpc |
| C3 | 06 册证伪 v0.1 的"用户可替换 frpc" | 采纳 06 册：**改为构建期替换** | Android 10+ 禁止 exec 应用主目录文件（SELinux `execute` 域） |
| C4 | 05 册写"流量由日志推算显示 ≈"，02 册证明日志无字节数 | 采纳 02 册：**只显示「—」+ 解释**，禁止 `0 B` 与 `≈` | 日志里只有 `proxy added/removed` 事件，无字节数 |
