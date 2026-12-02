# 04 · 证书库 / https2http（方案 A）/ 自研 SNI 终结器（方案 B）

> 状态：设计稿 v0.2 —— DESIGN.md v0.1 第 9 节的展开，冲突以 §13 为准。**共享契约不可改**：`files/certs/`（`<id>.crt` 明文链 + `<id>.key.enc` + `index.json`）、运行期 `files/frpc/run/certs/`（`0600`，Service 停止即删）、A = `type="https"` + `customDomains` + `plugin.type="https2http"`（依赖 frps `vhostHTTPSPort`）、B = `SniRouter` 监听 `8443` → 上游 `127.0.0.1:8080` + frpc `type="tcp"`、80→443 监听 `8081`。
> 依据（2026-12 查阅）：[client-plugin](https://gofrp.org/zh-cn/docs/reference/client-plugin/)、[https2http 示例](https://gofrp.org/zh-cn/docs/examples/https2http/)、[server-configures](https://gofrp.org/zh-cn/docs/reference/server-configures/)、[proxy](https://gofrp.org/zh-cn/docs/reference/proxy/)、[realip](https://gofrp.org/zh-cn/docs/features/common/realip/)。

## 0. 术语与命名基线

`TlsPolicy.mode ∈ {FRPC_PLUGIN, LOCAL_TERMINATOR, NONE}`；`CertEntry`/`TunnelSpec`/`Phase` 同 DESIGN §4，本文件**不新增必填字段**（仅新增可选 `key` 块与 `state`）。`SniRouter` = 方案 B 的进程内 TLS 终结器 + h1 反代 + 80→443 跳转；`SniMatchInfo` = 一次 SNI 匹配结果（§8.3）。

**命名基线（钉死）**：`https2http` = 外网 HTTPS 进来 → 交给本地 **HTTP** 服务，TLS 由 **frpc 终结**，证书写在 `plugin.crtPath/keyPath`；`http2https` 是反方向。用户说的「http2https（导入我的 SSL 证书）」= frp 的 `https2http`。
**决策**：A 默认、B 备选，UI 是一个「TLS 终结位置」单选，禁止同一 `customDomains` 的 A/B 并存。**理由**：并存 = 两条路由竞争 + 两份明文私钥窗口，收益为零。**失败模式**：表现为「有时通有时不通」，排查成本极高。

## 1. 证书库落盘契约

```
files/certs/  {<id>.crt, <id>.key.enc, index.json}
```

```json
{"schema":1,"certs":[{"id":"c_blog","domains":["blog.example.com","*.blog.example.com"],
 "notBefore":"2026-06-01T00:00:00Z","notAfter":"2027-06-01T00:00:00Z","selfSigned":false,"chainCount":2,
 "keyAlg":"RSA-2048","sigAlg":"SHA256withRSA","sha256":"9f2c…","ski":"5a11…","state":"active",
 "source":{"kind":"pkcs12","fileName":"blog.pfx"},"importedAt":"2026-12-01T16:20:00+08:00",
 "key":{"scheme":"keystore-gcm-v1","alias":"cert_c_blog","size":1216}}]}
```

**决策**：`.crt` 明文（链是公开信息，加密只增加启动耗时）；`index.json` 不含任何私钥派生材料（它会随备份/日志外泄）。
**失败模式**：把「文件存在」当证书存在 → 用户删了 `.key.enc` 后 UI 仍绿，直到 reload 才炸。对策：`ensureMaterialized()` 用「文件在 + sha256 对齐 + alias 解密成功」三重判定（§6.2）。

## 2. 证书解析决策表

入口 `CertImporter.parse(bytes, fileName, pass: CharArray?)`，抛 `CertParseException(code, title, detail)`。**先内容嗅探、不信扩展名**：`-----BEGIN` → PEM；首字节 `0x30` → DER/PKCS#12；`PK\x03\x04` → 拒绝（不解压 zip，避免路径穿越与 zip 炸弹）。单文件上限 **2 MiB**（正常链 <8KB）。

| # | 输入形态 | 识别 | 处理路径 | 失败文案（标题／详情） |
|---|---|---|---|---|
| 1 | 单 PEM 多段（链+私钥合一） | `BEGIN CERTIFICATE` ×N 且含私钥 armor | BC `PEMParser` 逐对象读，证书按出现顺序入链 | 「这个文件里没找到私钥」／「只解析到 N 张证书；若私钥是单独文件，请两个一起选中」 |
| 2 | `crt` + `key` 两文件 | 多选，一证一键 | 配对（§4.1） | 「私钥和证书不是一对」+ 两侧 SPKI 指纹 |
| 3 | `crt` + `chain` + `key` | 两证一键 | 叶子 = 与私钥配对成功的那张，其余按 issuer/subject 接后 | 「分不清哪张是站点证书」／「把含你域名的那个 .crt 单独指给我」 |
| 4 | PEM 加密私钥（PBES2） | armor 头 `ENCRYPTED PRIVATE KEY` | BC `JceOpenSSLPKCS8DecryptorProviderBuilder`，失败退回 JDK `EncryptedPrivateKeyInfo` | 「私钥口令不对」／「算法本机不支持，见 §3 的 openssl 命令」 |
| 5 | 传统 OpenSSL 加密 PEM | `Proc-Type: 4,ENCRYPTED` + `DEK-Info` | 只能走 BC `PEMEncryptedKeyPair`（JDK 不支持） | 同上 |
| 6 | `.p12` / `.pfx` | DER `0x30` 且 BC 可加载 | 见 §3 | 见 §3 |
| 7 | 裸 DER 证书 / 裸 DER PKCS#8 私钥 / PKCS#7 | `CertificateFactory` 或 `PKCS8EncodedKeySpec` 可解析 | 只入单向材料，强制再选另一半 | 「这是证书，还差私钥」 |
| 8 | zip / 7z | magic `PK\x03\x04` / `7z¼¯'` | 拒绝 | 「请先解压，再导入 .pem / .pfx」 |

**决策**：引入 BouncyCastle（`bcprov-jdk18on` + `bcpkix-jdk18on`），JDK/Conscrypt 为第二顺位。**理由**：JDK 的 `KeyStore("PKCS12")` 对 PBES1/RC2-40 的支持随版本与安全策略漂移，且**失败统一抛 `IOException: keystore password was incorrect` / `BadPaddingException`，无法区分「口令错」与「算法不支持」**——恰是用户最需要区分的两件事。体积代价 +3.5MB。**失败模式**：只留 JDK 路径 → 老 `.pfx` 一律提示「口令错」，用户试到放弃（DESIGN §12 风险的现实版本）。

## 3. PKCS#12 兼容性坑清单

| # | 坑 | 触发条件 | 现象 | 处置 |
|---|---|---|---|---|
| 1 | **RC2-40（PBES1）** | IIS 6、老 U 盾、2010 年前工具 | OpenSSL 3.x 默认 provider 已移除 RC2 → `unsupported`；Java 侧 `BadPaddingException` | `openssl pkcs12 -legacy -in old.pfx -nodes -out old.pem`；App 内走 BC 可直读 |
| 2 | RC4 / 单 DES | 极老 pfx | 同 #1（均在 legacy provider） | 同上 |
| 3 | 3DES（PBE-SHA1-3DES） | 2008–2015 常规导出 | **默认可用**，常被误判成“老算法不支持” | 别盲目加 `-legacy`，先 `-info -noout` 看算法 |
| 4 | PBES2 + AES-256-CBC / HMAC-SHA256 | OpenSSL 3、macOS、Win2019+ | 正常可读 | 无需处理（API 26+ 已有 `PBKDF2WithHmacSHA256`） |
| 5 | 空口令 / `null` | 国内 U 盾、内网自签工具 | `load(null)` 部分实现抛 NPE，与「口令错」混淆 | 候选序列 `user` → `""` → `null` 依次试；UI 上「没有口令」是独立选项 |
| 6 | 大写扩展名 `.PFX`/`.P12` | Windows 导出 | `endsWith(".pfx")` 判错分支 | `lowercase(Locale.ROOT)`；更稳用内容嗅探 |
| 7 | **Windows 强私钥保护 / EFS** | 导出向导勾选，私钥被 DPAPI 绑到导出机器 | 证书能读，私钥 bag 解不开（`UnrecoverableKeyException` 或 `key == null`） | 手机上无解：「这把私钥被 Windows 强保护加密，只能在那台电脑用；请取消勾选『启用强私钥保护』重新导出」 |
| 8 | 多私钥 bag / 多叶子 | 一个 pfx 塞多套证书 | 取第一个 → 配错证书 | 遍历 `PrivateKeyEntry` 逐个配对；多义时让用户选 |
| 9 | 迭代次数 ≥1e6 | 安全加固导出 | 解析 2–5s，主线程 ANR | 强制 `Dispatchers.IO`，>8s 给进度条 + 可取消 |
| 10 | 口令含非 ASCII（中文） | 国内工具 | `String` 转码差异 → 「口令明明对」 | 口令全程 `CharArray`，BMPString 交给 BC |
| 11 | 中文友好名 / 含空格 | 国内 CA 工具 | 不影响解析，仅日志乱码 | 不参与逻辑判断 |

**决策**：解析失败一律两级文案——第一段说人话（「这个 .pfx 用的是老式加密」），第二段给**可直接粘贴**的 openssl 命令（占位符 `old.pfx`，不带 `./`，注明「在文件所在目录执行」）。**理由**：这类用户不是开发者，说「请转 PEM」等于没说。

## 4. 五项校验

```kotlin
data class CheckResult(val item: CheckItem, val level: Level, val title: String, val detail: String)
enum class CheckItem { KEY_MATCH, VALIDITY, SAN, CHAIN, ALGO }; enum class Level { PASS, WARN, REJECT }
```

顺序按成本从低到高，**前项失败不阻断后项**（一次性把所有问题说完，不挤牙膏）。

**4.1 私钥 ↔ 证书**：主路径是 **sign/verify 挑战**——32B `SecureRandom` nonce，私钥签名、证书公钥验签（RSA→`SHA256withRSA`，EC→`SHA256withECDSA`，Ed25519→`Ed25519`）。快速路径是 **SPKI 字节比对**，仅当材料里同时有公钥时可用（PKCS#12 的 `certificateChain`、PKCS#8 EC 私钥的 `publicKey` 参数、用户额外交的 `.pub`）：`KeyFactory.getInstance(alg).generatePublic(spec).encoded` 与 `cert.publicKey.encoded` 直接比较。**为什么不能只做 SPKI**：JCA **没有**从 `ECPrivateKey` 反推公钥点的 API（无标量乘），RSA 可以（`RSAPrivateCrtKey` → `RSAPublicKeySpec(modulus, publicExponent)`），EC 不行——只写 SPKI 会在 EC 上静默退化成「无法校验」。
文案：「这个私钥和证书不是一对」／「证书公钥 SPKI 的 SHA-256 是 `3f:9a:…`，私钥推出的是 `a1:07:…`。常见原因：两个文件来自不同域名，或私钥是旧证书的。」

**4.2 有效期**：`cert.checkValidity(Date.from(now))`，捕 `CertificateExpiredException`/`CertificateNotYetValidException`。`notBefore` 在未来 **24h 内** → `WARN`（容忍 CA 漂移与时区差）。**决策**：过期 = `REJECT` 但给「仅存档」逃生门（可存不可绑隧道，UI 灰标）。**理由**：DESIGN §9.2「任一失败即拒绝」太硬，用户常要留旧证书对照；逃生门不动「不能用于隧道」这条安全边界。
文案：「证书已于 2026-11-02 过期」／「有效期 2025-11-02 → 2026-11-02（UTC）。换新证书后在此点『替换』，隧道配置会自动指向新证书。」

**4.3 SAN 域名覆盖**（RFC 6125 精简实现；**不要**用 `sun.security.util.HostnameChecker`——内部 API，Android 不可用）：

```
normalize(s): trim → lowercase(ROOT) → 去尾点 → 非 ASCII 时 IDN.toASCII(ALLOW_UNASSIGNED)
matches(p, h): p == h → true
  | 不以 "*." 开头 → false                     # 只接受最左整段通配
  | p 中 '*' 计数 ≠ 1 → false                   # a*.com / *.*.a.com 非法
  | h 必须以 "."+suffix 结尾 → 否则 false       # *.a.com 不匹配 a.com
  | prefix = h 去掉 "."+suffix → 非空且不含 '.'   # * 不跨标签、不匹配空标签
```

只取 SAN `type == 2`（dNSName）；`type == 7`（iPAddress）按字节比较，仅 IP 直连时用。**CN 回退**：仅当证书**完全没有** dNSName SAN 时才看 CN，有 SAN 时忽略 CN（Chrome 58+/Android 如此），否则出现「浏览器不认但 App 说 OK」。不支持 partial-label wildcard、多级通配、`*.com` 这类公共后缀通配（判非法并提示）。
文案：「证书只覆盖 `blog.example.com`，绑不了 `www.example.com`」／「SAN 现有：`blog.example.com`、`*.blog.example.com`。要么换证书，要么把隧道域名改成列表里的一个。」

**4.4 链完整性**：**决策：手工建链，不强制跑 `CertPathValidator`。理由**：PKIX 需要 trust anchor 而用户可能是私有 CA，`CertPathValidatorException` 的 `NO_TRUST_ANCHOR` 与「缺中间证书」不可区分，会把合法私有链误判成坏链；手工建链能给**确定性**结论：顺序对不对、末端是否自签、缺不缺中间证书。**算法**：① 相邻 `chain[i].issuerX500Principal == chain[i+1].subjectX500Principal`，否则按 issuer 匹配稳定重排（叶子始终在前）；② 用 AKI/SKI 扩展消歧同名 CA 交叉签名；③ 末端 `subject==issuer` 且自签验签通过 → `selfSigned=true`（`WARN` 而非拒绝，自签在 B 完全可用）；④ 末端非自签但链不到系统根 → `WARN`「中间证书可能缺失」，用 `TrustManagerFactory("X509").init(null as KeyStore?)` 拿系统 CA **尽力**校验，失败只降级为提示；⑤ 可选跑一次 PKIX，其结果只用于详情文案（区分「私有 CA」与「真缺链」），不参与拒绝判定。
文案：「中间证书缺失，浏览器可能不认」／「当前链只有 1 张（叶子）。把 CA 给的 `ca_bundle.crt` 一起导入，或 `openssl verify -CAfile chain.pem leaf.pem` 自查。自签可忽略。」

**4.5 keyUsage / EKU / 算法下限**：`keyUsage` 存在且既无 `digitalSignature`(bit0) 又无 `keyEncipherment`(bit2) → REJECT（不能做 TLS 服务端）；`extendedKeyUsage` 存在且不含 `serverAuth`(1.3.6.1.5.5.7.3.1) 也不含 `anyExtendedKeyUsage` → REJECT（如只签 clientAuth）；RSA `modulus.bitLength() < 2048` → REJECT；EC 曲线 ∉ {P-256, P-384, P-521} → REJECT；DSA/未知算法 → REJECT；Ed25519 待实测（§14.5）先 WARN 后 PASS；签名算法 SHA-1 → REJECT（Android 7+ 平台 TLS 栈拒 SHA-1 链）。`getKeyUsage()` 返回副本，索引 0=digitalSignature、2=keyEncipherment、5=keyCertSign。

**4.6 文案规范**：标题 ≤20 字、只讲事实（禁「校验失败 (code=3)」）；详情 = 技术事实（具体值/指纹/域名）+ 一步可执行建议（禁「请检查证书」）。UI 为五行清单（✓/⚠/✕），`REJECT` 红且不可折叠、`WARN` 默认收起。底部按钮：无 REJECT → `导入`；仅 VALIDITY/CHAIN 有 REJECT → `仅存档`；KEY_MATCH/ALGO 有 REJECT → 灰掉（存了也没用）。

## 5. Keystore 加密

| 项 | 取值 | 理由 |
|---|---|---|
| 别名 | `cert_<id>`（如 `cert_c_blog`） | 一证一密钥：删条目 = `deleteEntry` = 密文**永久不可解**，这才是「删除证书」的语义 |
| 算法 | `AES/GCM/NoPadding` 256-bit，tag 128-bit | GCM 自带完整性，省掉单独 HMAC |
| IV | 12B，每次 `SecureRandom` 新生成，存文件头 | GCM 标准长度，避免额外 GHASH 派生 |
| AAD | `"FPDK" + 0x1F + "v1" + 0x1F + certId` 的 UTF-8（0x1F 作分隔，避免与 id 撞分隔符） | 防「A 的密文改名成 B 解出私钥」，也防跨版本重放 |
| 强绑设备 | `setUserAuthenticationRequired(false)` | 隧道要锁屏/无人值守自愈；要求解锁会让看门狗夜里重启失败 |
| `setUnlockedDeviceRequired`(28+) | **false** | 取舍见下 |
| StrongBox | 不设 | 老设备缺失、每次加解密 ms 级，导入 10 张明显卡；TEE 足够 |

**`setUnlockedDeviceRequired(true)` 的取舍**：私钥只在「落盘 / reload 重建 / 轮换」时需要，看似可设 `true`；但**看门狗在锁屏期间重启 frpc 时正好需要它**，那一刻解密失败会让隧道一直起不来直到用户解锁，而用户毫不知情。故取 `false`，接受「锁屏期间本进程可解密」这一风险（真正的边界是 UID + SELinux，见 §6.1）。

**文件名与密文格式**：`<id>.key.enc` = `"FPDK"(4) | ver=1(1) | flags(1) | rsv(2) | IV(12) | ciphertext(+16B tag)`。
**备份导出 `.fpdb`** = `"FPDB"(4) | ver=1(1) | kdf=1(1) | rsv(2) | iter(u32 BE=210000) | salt(16) | IV(12) | AES-256-GCM(zip)`，`AAD = "FPDB|v1"`。KDF = `PBKDF2WithHmacSHA256`，**210,000 次**（任务书契约），salt 16B，派生 32B，口令 ≥8 字符且禁纯数字（提示不强制）。顺序：先把 `certs/*.crt` + 导出时解密的私钥 + `index.json` + `tunnels.json` 打成 zip（内存流），再整体加密为单个 `.fpdb`。**理由**：Java `ZipCrypto` 是已知弱算法（明文攻击可破），且 zip 内文件名会泄露「有几张证书」。导入时从文件头读 `iter`、**不写死** 210000——便于升到 OWASP 2023 对 SHA-256 建议的 600,000。待实测：210,000 次在骁龙 6 系约 150–250ms；若 >400ms 导出走进度条而非冻结 UI。

**明文擦除的现实限度（不要吹）**。能做到：自己持有的 `ByteArray` 在 `finally` 里 `Arrays.fill(it, 0)`；口令用 `CharArray` + `PBEKeySpec.clearPassword()`，全程不构造 `String`；明文 PEM 不落盘（`ByteArray` → `PKCS8EncodedKeySpec`）；不进口令/私钥到 `Bundle`、`Intent`、`SavedStateHandle`、日志、崩溃上报。做不到：JVM 无 `zeroize` 语义（GC 会移动对象、`Key.getEncoded()` 每次返回新副本、`String` 进常量池）；Conscrypt/OpenSSL 内部有私钥的 native 副本与 BIGNUM 中间值；页面可能进 zram 而无法 `mlock`。**结论**：只缩小明文**窗口**（时间 + 可达性），不承诺「内存不留痕」；UI 与文档禁用「安全擦除」字样。

## 6. 运行期解密与落盘

**6.1 目录与权限**：`files/frpc/run/certs/` = `0700`，`<id>.crt` / `<id>.key` = `0600`，片段里写绝对路径。**决策**：用 `android.system.Os.chmod(path, mode)`，**不用** `File.setReadable/setWritable`。**理由（陷阱实录）**：`setReadable(true, true)` 只把 owner 读位置 1，**不会清 group/other 已有的位**，必须先 `setReadable(false, false)`；两步写反即留 `0644`。且这些方法**返回 boolean、失败不抛异常**，`chmod` 失败静默返回 `false` 而无人检查；`Os.chmod` 抛 `ErrnoException`，失败可见。**边界诚实说明**：app 私有目录本就受 `/data/data/<pkg>` 0700 + SELinux 保护，`0600` 是纵深防御，**不防同 UID 内的代码**（第三方 SDK、被注入的 so 都能读）。硬约束：证书只写 `context.filesDir`，绝不写外部存储。

**6.2 时序（关键：先落盘，后 reload）**

| 阶段 | 动作 | 失败处理 |
|---|---|---|
| `Service.onCreate` | `cleanRunDir()`：删整个 `run/`（含 `.tmp`、孤儿片段） | 忽略删除失败 |
| `startAll()` / reload 前 | 逐证书 `ensureMaterialized()`：文件在 **且** sha256 == `index.sha256` **且** mtime 不旧 → skip；否则解密 → 写 `.tmp` → `fd.sync()` → `rename` → `chmod 0600` | 解密失败 → 该隧道标 `FAILED`，其余继续 |
| 渲染 | 片段写**绝对路径**（`filesDir/frpc/run/certs/<id>.crt`），TOML 字符串转义 `\` 与 `"` | 路径含空格也安全 |
| 生效 | `GET /api/reload`，随后 `/api/status` 确认该 proxy running | frpc 失败不回滚，故须回滚**我们自己的** `certId` |

**为什么不能 reload 后再写**：reload 异步重读配置并重建 proxy；`crtPath` 此刻不存在则该 proxy 启动失败且**不回滚**，用户看到「这条一直红着」直到下次 reload。日志特征：`load cert file failed`、`open ...: no such file or directory`。**为什么校验 sha256 而不是只查存在**：用户可能手动替换 `files/certs/<id>.crt`，只查存在会跳过更新 → 浏览器仍看旧证书。**为什么不每次重写**：把明文窗口从「启动一次」放大到「每次操作」，且增加无谓 IO。**必须 `fsync`**：否则掉电后可能「文件存在但为空」，frpc 报 `tls: failed to find any PEM data`——这个错极误导。

**6.3 崩溃残留**：正常 stop → 无残留（`cleanRunDir()`）；划掉任务被回收 / `kill -9` / 崩溃 / 重启 → `run/certs/*` + 半个 `.tmp`，**下次 `Service.onCreate` 第一步无条件全删，不信任任何残留**；删除时进程仍持 fd → inode 仍可读直到进程退出（这正是「停隧道不断流」所需，但要清楚**删了 ≠ 擦除**：f2fs unlink + GC 后取证仍可恢复）。措辞统一为「私钥明文在磁盘上的**可达窗口**尽量短」，不写「已安全删除」；更强保证只能靠 Android 默认 FBE（覆盖「设备关机后」这一档）。

## 7. 证书轮换与 14 天提醒

**轮换**：导入与旧条目域名有交集的新证书 → 提示替换 → 新 id `c_blog2` 落库 → 改 `tls.certId` → 渲染 → reload → 成功则旧条目 `state=archived`（保留 7 天再物理删），失败则回滚 `certId`、旧条目保持 active。**决策**：新 id，不原地覆盖。**理由**：原地覆盖会留下「同名文件内容已换」的中间态，reload 失败时隧道指向一张库里已不存在的证书。

**提醒**：`WorkManager` `PeriodicWorkRequest` 24h + flex 1h；约束仅 `NETWORK_NOT_REQUIRED`（不要求充电、不用 expedited，省电）；窗口 `notAfter - 14d` 起，每证书每天最多 1 条；去重键 `certNotified: Map<certId, yyyy-MM-dd>`（DataStore）；通知 id = `certId.hashCode()`，channel `cert_expiry`(LOW)，点按 deep link `frpdock://certs/<id>`。**为什么不只靠 WorkManager**：Doze 下可能延后数小时，故 `Service` 启动时补查一次，共用同一去重键不会双发。到期后每日提醒一次，**不自动停隧道**（frpc 照用过期证书，浏览器报错，UI 红条）。

## 8. 方案 A：`https2http` 全参数

```toml
[[proxies]]
name = "blog"
type = "https"
customDomains = ["blog.example.com"]
[proxies.plugin]
type = "https2http"
localAddr = "127.0.0.1:8080"                       # 本地 HTTP，不是 HTTPS（官方字段表此处是笔误）
crtPath = "/data/user/0/<pkg>/files/frpc/run/certs/c_blog.crt"
keyPath = "/data/user/0/<pkg>/files/frpc/run/certs/c_blog.key"
enableHTTP2 = true
hostHeaderRewrite = "blog.example.com"
```

| 参数 | 必填 | 默认 | 含义 | 本项目取值 / 校验 |
|---|---|---|---|---|
| `type` | 是 | — | `https` = 按 SNI 的 vhost HTTPS | 固定；依赖 frps `vhostHTTPSPort` |
| `name` | 是 | — | 代理名 | `proxyName`，全局唯一 |
| `customDomains` | 二选一 | 空 | 绑定域名，frps 按 SNI 匹配 | ≥1 个，且每个被证书 SAN 覆盖（§4.3 已校验） |
| `subdomain` | 二选一 | 空 | 二级域名（依赖 frps `subDomainHost`） | 一期只透传导入值 |
| `plugin.type` | 是 | — | 插件类型 | 固定 `https2http` |
| `plugin.localAddr` | 是 | — | 本地 **HTTP** 服务 `host:port` | `tunnel.local.ip:port`；`connect` 预检（无监听不报错但请求 502） |
| `plugin.crtPath` | 否* | 空 | 证书链 PEM | `run/certs/<id>.crt` 绝对路径。\*官方标非必填，不填的行为未验证（§14.2），本项目恒填 |
| `plugin.keyPath` | 否* | 空 | 私钥 PEM（**无口令**） | `run/certs/<id>.key`，必须是解密后的明文 |
| `plugin.enableHTTP2` | 否 | **true** | 是否在该 vhost 接受 h2 | 显式写 `true`（幂等，便于用户理解「A 有 h2」） |
| `plugin.hostHeaderRewrite` | 否 | 不改写 | 替换转发给后端的 `Host` | 默认填 `customDomains[0]`；后端只认 `127.0.0.1:8080` 时关掉 |
| `plugin.requestHeaders` | 否 | 空 | `set` / `remove` 请求头 | 见 §8.1 |
| `transport.useEncryption` | 否 | false | frpc↔frps 段加密 | 沿用隧道设置（全局 TLS 已开时无需） |
| `transport.proxyProtocolVersion` | 否 | 空 | 向后端发 PROXY protocol | 不发（本地服务多半不认） |

**8.1 请求头**：`Host` 默认**保留**原值，配 `hostHeaderRewrite` 才替换（后端按 Host 做 vhost 时，漏配会落到默认站点 → 「打开是别的网站」）。`X-Forwarded-For` frp **默认启用**，仅 `http` 类型与 `https2http`/`https2https` 插件（[realip 文档](https://gofrp.org/zh-cn/docs/features/common/realip/) 原文「目前只有 http 类型的代理或者启用了 https2http 或 https2https 插件的代理支持这一功能」）。`X-Forwarded-Proto` / `X-Forwarded-Host` **frp 不设置**（待实测 §14.3），后端据此判协议会误判成 http，出现「重定向到 http」「cookie 无 Secure」；`X-Real-IP` 不设置。**决策**：默认渲染 `requestHeaders.set."X-Forwarded-Proto" = "https"`，UI 可关。**理由**：Django/Spring/Next 普遍靠它生成绝对 URL 与 `Secure` cookie，缺了会出现用户完全想不到的诡异问题。**失败模式**：http-only 后端故意要 `http` 时必须能关。

**8.2 `vhostHTTPSPort` 探测**：frps 只做 SNI 分流、**不解密**，所以「443 上返回的证书是不是我自己那张」就是最强信号。

```
probe(serverAddr, domain, ourCertSha256):
 1) TCP connect serverAddr:443 (3s) 失败 → A 不可用（端口不通/未监听/被墙）
 2) SNI=domain 握手（探测专用全信任 TrustManager，不进生产路径）读叶子：
    a) sha256 == ours        → 生效且路由正确 ✅
    b) 公共 CA 签的别人站点   → 443 被 CDN/nginx 占用 ❌
    c) 握手失败/被重置        → frps 在，但该域名还没有 proxy（先建隧道再探）
 3) SNI=随机不存在域名 再握手：也返回同一张 → ❌ 该 443 不是 SNI 感知的
```

| 组合 | 结论 | UI |
|---|---|---|
| 1✔ 2a 3✘ | A 完全可用 | 默认选 A |
| 1✔ 2b | 443 被别的服务占用 | 「443 上有别的服务，方案 A 不可用」→ 推荐 B |
| 1✔ 2c | frps 在，隧道未建/未起 | 允许保存，提示「建好后点『测试』」 |
| 1✘ / 全超时 | 端口不通 / 服务器不可达 | 分别给「防火墙封 443」与「frps 未开 vhostHTTPSPort」两条验证命令 |

**待实测**：域名挂 CDN（CF 橙云）时 2a 永远失败——TLS 在 CDN 终结，A/B **都不适用**（§9 兼容矩阵末行）。

## 9. 方案 B：`SniRouter`

**拓扑**：`浏览器 ─TLS(8443,SNI)─► SniRouter ─明文 h1─► 127.0.0.1:8080`，`frpc type=tcp` 把 `remotePort` 映射到本机 8443；`浏览器 ─HTTP(80)─► frpc tcp → SniRouter 明文 8081 → 301`。TLS 与明文监听默认**只绑 `127.0.0.1`**（上游是 frpc），局域网直连需显式开关，默认关。

**9.1 启动流程与 `SSLContext`**。**关键坑**：`KeyManagerFactory` 只能从 `KeyStore` 初始化，**无法注入自定义 `KeyManager`**，必须：

```kotlin
val ctx = SSLContext.getInstance("TLS")     // 不要写 "TLSv1.2"，会锁死协议
ctx.init(arrayOf<KeyManager>(SniKeyManager(certStore, defaultCertId)), null, SecureRandom())
```

- `SniKeyManager` 必须继承 **`X509ExtendedKeyManager`**（不是 `X509KeyManager`）：`SSLEngine` 场景只调 `chooseEngineServerAlias`，只实现 `chooseServerAlias` 会拿到 `null` → 握手报 `no cipher suites in common`，错误完全不指向根因；只实现 `X509KeyManager` 时 JSSE 会包一层，SNI 信息丢失。
- 服务端 `trustManagers = null`（不做客户端证书），`needClientAuth = false`。

**9.2 拿到 SNI 的两条路径（方案 B 最大技术风险）**。(a) 握手中读 `ExtendedSSLSession`：

```kotlin
override fun chooseEngineServerAlias(keyType: String?, issuers: Array<out Principal>?, engine: SSLEngine?): String? {
  val names = runCatching {
    (engine?.handshakeSession as? ExtendedSSLSession)?.requestedServerNames
      ?.filterIsInstance<SNIHostName>()?.map { it.asciiName }
  }.getOrNull().orEmpty()
  return resolve(SniMatchInfo.of(names), keyType)     // 命中返回 alias，否则 defaultAlias
}
```

Conscrypt 是否填充 `requestedServerNames` **待实测**（§14.1，API 26/30/34 各测）；返回空 list 说明不暴露，必须走 (b)。(b) **TLS 前置嗅探**：握手前从 socket 预读 ClientHello 解析 SNI，再把「已消费字节」交还 TLS 栈——`createSocket(Socket, InputStream, boolean)` 正是为此设计，比手工 SSLEngine 泵简单一个数量级：

```kotlin
val peeked = SniPeek.read(socket, maxBytes = 4096, timeoutMs = 3000)   // sni + 已读字节
val ssl = contextFor(peeked.certId).socketFactory
            .createSocket(socket, peeked.asInputStream(), true) as SSLSocket
ssl.sslParameters = SSLParameters().apply { applicationProtocols = arrayOf("http/1.1") }
ssl.startHandshake()
```

解析要点：record `0x16 | 0x03 0x01.. | len(2)` → handshake `0x01 | len(3) | ver(2) | random(32) | sidLen(1)+sid | csLen(2)+cs | compLen(1)+comp` → extensions → `type==0x0000` → `listLen(2)` → `{nameType=0x00, nameLen(2), hostname}`。防御：`record.len ≤ 16KB`、`sidLen ≤ 32`、`csLen ≤ 128`、扩展越界即弃；预读 3s 超时直接 close（防 slowloris）。**决策**：先做 (a)，用 `sniSource = AUTO|EXTENDED_SESSION|PEEK` 开关，AUTO 在 (a) 返回空时降级 (b)。**理由**：(a) 约 30 行，(b) 约 250 行且要处理畸形输入；但 (a) 是平台实现细节而非契约，不能只有它。

**9.3 `SniMatchInfo` 与匹配规则**

```kotlin
data class SniMatchInfo(val hostname: String?, val requestedServerNames: List<String>,
  val certId: String?, val kind: MatchKind, val keyType: String?)
enum class MatchKind { EXACT, WILDCARD, DEFAULT, NONE }
```

归一化 `lowercase(ROOT)` + 去尾点 + `IDN.toASCII`（SNI 线上必须是 A-label，但客户端可能发 U-label/大小写混杂）；优先级 **精确 > 通配 > 默认证书 > 断开**；通配复用 §4.3 的 `matches()` **同一份代码**，避免「导入校验过、运行时匹配不上」；`keyType` 传 `RSA`/`EC` 时优先同类型，不匹配也返回（让握手以 cipher mismatch 失败，比静默用错证书好定位）；**无 SNI**（老客户端/IP 直连）→ 默认证书，无默认则断开并记 `SniNoName` 事件。

**9.4 回退策略**：命中 → 正常（链完整时绿锁）；未命中 + 有默认证书 → 用默认证书完成握手，回 **421** 纯文本页（含 `reason=unknown_sni`、`host`、`id`）；未命中 + 无默认证书 → **直接断开**（`SSLSocket` 无法主动发 `unrecognized_name` alert，用户见 `ERR_SSL_UNRECOGNIZED_NAME_ALERT` / `ERR_CONNECTION_CLOSED`）；命中但私钥解密失败 → 断开 + 事件 `CertDecryptFailed`。**决策**：默认不设默认证书（`isDefault=false`）。**理由**：否则任何乱指域名的扫描器都拿到有效证书 + 421 页，等于送上「这台设备在跑什么」的指纹；用户显式勾选「兜底」才开。

**9.5 ALPN 只声明 `http/1.1`**。**后果（必须写进用户可见文案）**：浏览器走 h1.1 → 每资源一条 TCP+TLS 连接（keep-alive 通常 6 条/域名），子资源多时握手开销显著，移动网 RTT 40–80ms 下 20 个子资源约多花 1–2 个 RTT 排队；无 HPACK、无优先级树。**为什么不同时声明 h2**：Chrome 会先发 `PRI * HTTP/2.0` preface，我们的 h1 解析器回 400 → 「所有请求都失败」，比慢更糟。WS 不受 ALPN 影响。

**9.6 HTTP/1.1 转发约束**：请求行 + 头上限 **32 KiB / 100 头**（超限 431，防 header 炸弹）；请求体流式转发（`Content-Length` 或 chunked 原样），不缓冲整包（上传大文件不 OOM）；上游 `127.0.0.1:8080` **每请求新建连接**（本地建连 <1ms，连接池失效检测不值得）；客户端 keep-alive 支持（读完响应继续读下一请求，否则 h1.1 更慢）；逐跳头剥离 `Connection`/`Keep-Alive`/`Proxy-*`/`TE`/`Trailer`/`Upgrade`（WS 除外，否则上游误判长连接）；响应原样流式回写、不改 `Content-Length`；支持 absolute-form 请求行（`GET http://host/path`）取 path+query（少数客户端会这么发）。

**9.7 WebSocket 透传**：`Upgrade: websocket` 且 `Connection` 含 `upgrade` → 转发握手（`Upgrade`/`Connection`/`Sec-WebSocket-*` 全保留）→ 读上游状态行：`101` → 回写并进入 raw 双向泵（不再解析 HTTP）；非 101 → 原样回写并按普通响应结束。双向泵两线程各 16KiB；任一侧 `read() == -1` → 对侧 `shutdownOutput()`（**半关闭**，让对方写完），5s 后整条关闭。空闲探测**不发 WS ping**（会干扰应用层心跳语义），记 `lastActivity`，60s 双向无字节则关闭。失败模式：后端在 101 前回 `200 OK`（配置错）→ 原样回写，浏览器报 `Unexpected response code: 200`，日志带上游响应行即可定位。

**9.8 超时、并发、背压**：accept 后首字节 5s（防 slowloris）、TLS 握手 10s、请求头 15s、上游 connect 3s / 读 60s、空闲连接 60s 关。**并发上限 256**（`Semaphore`，超出立即 503 并 close）；每连接缓冲 **16 KiB** 堆上 `ByteArray`、不池化（省不了多少，反有「归还未清零」的坑）；256×16KiB ≈ 4MiB 实际内存。背压由 blocking `write()` 天然提供，慢客户端靠「写停滞 watchdog」兜底：记每次 `write` 前时刻，30s 无进展则 `SO_LINGER=0` + `close()`（Java 阻塞 socket **没有写超时 API**）。**决策**：blocking IO + 线程池，不用 NIO/Netty。**理由**：256 并发对个人站点远超需求；NIO 状态机 + 半关闭 + TLS 交互会引入大量边界 bug，线程模型能用 thread dump 直接看。**失败模式**：恶意刷满 256 → 正常请求 503（有意的保护，OOM 更糟），UI 显示「连接数 256/256」。

**9.9 80→443 的 301**：读请求行 + `Host`（8 KiB / 2s）→ 校验 → `HTTP/1.1 301 Moved Permanently`，`Location: https://<host><:port><path?query>`，`Content-Length: 0` / `Connection: close`。`Host: blog.example.com:8080` 取主机名去端口；`pathQuery` 原样（不做 URL 解码/重编码）；absolute-form `GET http://host/a?x=1` 取 `URI.path + "?" + query`；空 path（畸形）用 `/`；公网 https 端口 ≠443 时 `Location` 必须带 `:port`，==443 则不带；`Host` 含 `\r`/`\n`/空格 → 400 并断开（防响应头注入）。只处理 GET/HEAD（其它方法也 301，`Content-Length: 0` 保证 HEAD 无 body）。**不发 HSTS**：`Strict-Transport-Security` 不区分端口，B 常在 `:8443`，一开 HSTS 同域名其它 http 端口会被强制升级到 `https://host:8080` → 全挂；此条写进代码注释。

**9.10 错误页**：纯文本 HTML（无外部资源、无 JS），200 字节级：`<h1>421 Misdirected Request</h1><p>reason: unknown_sni<br>host: …<br>id: c_blog<br>time: …</p>`。码表：421 SNI 未命中但有默认证书（含 id）；431 请求头超限；502 上游 `127.0.0.1:8080` 连不上（含 certId）；503 并发满；504 上游 60s 无响应（含 id）。**决策**：带 `id`、不带路径/堆栈。**理由**：用户截图即可定位是哪张证书；堆栈等于把内部结构送给公网扫描器。

## 10. 方案对比、切换与兼容矩阵

| 维度 | 方案 A | 方案 B |
|---|---|---|
| 代理类型 / TLS 终结者 | `https` + `customDomains` / frpc（Go） | `tcp` + `remotePort` / App（Kotlin） |
| 依赖 frps | **必须** `vhostHTTPSPort` | 任意可用 `remotePort`（受 `allowPorts`） |
| 公网 URL | `https://域名` | `https://域名:remotePort` |
| HTTP/2 / WS | ✅ / ✅ | ❌（仅 h1.1） / ✅（自实现） |
| 证书生效 | reload 后（须先落盘） | 新连接即生效（须失效 SSLContext 缓存） |
| 开销 / 排障 | 低 / 低（frpc 日志 + dashboard） | +2 线程每连接，峰值 +8~12MB / 高（自研栈，需自带诊断页） |
| 端口封锁风险 | 443 通常放行 | 高位端口常被封 |

**切换（A⇄B）**：① `TunnelSpec`：`type` 互换、增删 `customDomains`/`remotePort`、`tls.mode` 互换；② 重写 `proxies.d/<name>.toml`（A→B 删 plugin 段，B→A 加 plugin 与两条证书路径）；③ 本地监听顺序：A→B **先起 SniRouter 且确认 listen 成功**再 reload；B→A **先 reload 切走 tcp** 再停 SniRouter（避免残留监听占端口）。证书同一 `CertEntry` 复用，无需重新导入。

**UI 必须声明「不能自动完成」的四件事**（切换向导 checklist，不阻断）：① 公网 URL 变成 `https://域名:端口`，旧链接/书签失效（除非 remotePort=443）；② frps `allowPorts` 可能拒绝该端口（日志 `port not allowed`）；③ DNS 是否仍指向 frps；④ 域名若在 CDN 橙云后，A/B 都不生效，须先改 DNS-only。

| frps / 网络 | A | B | 说明 |
|---|---|---|---|
| `vhostHTTPSPort=443` | ✅ 推荐 | ✅（另选 remotePort，443 已被 vhost 占用） | — |
| 只有 `vhostHTTPPort` | ❌ | ✅ | A 的 https 代理没有监听端口，frps 侧直接拒绝 |
| 纯 TCP 映射（无 vhost 端口） | ❌ | ✅ | 最常见的小白自建 frps |
| `allowPorts` 严格（如 7000-7010） | ✅ | ⚠️ 须选区间内端口 | — |
| 443 被运营商/公司网封 | ❌ | ✅ | 换高位端口，外网 `nc -vz` 验证 |
| 高位端口被封（热点/校园网） | ✅ | ❌ | — |
| 域名在 CDN 后（CF 橙云） | ❌ | ❌ | TLS 在 CDN 终结，证书必须是 CDN 侧的 |
| frps 有 `subDomainHost` | ✅（可用 subdomain） | ❌（B 无域名概念） | 一期不做 subdomain |
| frps < 0.52（ini） | ✅ | ✅ | 渲染层按版本选 ini/toml |

**决策**：导入时若检测到「`type=https` 但探测不到 `vhostHTTPSPort`」，直接建议切 B 并预填 `remotePort`（10000–20000 的偶数，避开常见服务端口）。**理由**：DESIGN §9.3 已定方向，这里补一条——建议值必须大概率落在 frps `allowPorts` 内，否则用户点了「切换」还是失败，信任度归零。

## 11. openssl 命令清单

```bash
# 1) 先看 pfx 实际算法，再决定要不要 -legacy；然后 pfx → PEM
openssl pkcs12 -info -noout -in old.pfx 2>&1 | head -20
openssl pkcs12 -in old.pfx -nodes -out old.pem
openssl pkcs12 -legacy -in old.pfx -nodes -out old.pem        # RC2/RC4/单 DES
# 2) 多段 PEM 拆成单张（cert-01.pem, cert-02.pem …）；无 csplit 时用 awk
csplit -z -f cert- -b '%02d.pem' old.pem '/-----BEGIN CERTIFICATE-----/' '{*}'
awk '/BEGIN CERTIFICATE/{n++} n{print > ("cert-" n ".pem")}' old.pem
# 3) 提取私钥 / 去口令（FrpDock 只要无口令 PEM）
openssl pkey -in encrypted.key -out plain.key
# 4) 校验证书链
openssl verify -CAfile root.pem -untrusted intermediate.pem leaf.pem
openssl verify -show_chain -CAfile chain.pem leaf.pem
# 5) 私钥 ↔ 证书是否配对（两侧指纹应相同）
openssl x509 -in cert.pem -noout -pubkey | openssl sha256
openssl pkey -in key.pem  -pubout      | openssl sha256
# 6) 自签测试证书（含 SAN）
openssl req -x509 -newkey rsa:2048 -sha256 -days 365 -nodes \
  -keyout test.key -out test.crt -subj "/CN=test.example.com" \
  -addext "subjectAltName=DNS:test.example.com,DNS:*.test.example.com"
# 7) 有效期 / 指纹 / SAN / 用途
openssl x509 -in cert.pem -noout -subject -issuer -dates -fingerprint -sha256
openssl x509 -in cert.pem -noout -ext subjectAltName,keyUsage,extendedKeyUsage
# 8) 验证 SNI 返回的是不是你的证书（方案 A 探测核心）
openssl s_client -connect frps:443 -servername blog.example.com -showcerts </dev/null 2>/dev/null \
  | openssl x509 -noout -subject -dates -fingerprint -sha256
# 9) 对比「不存在的 SNI」：若返回同一张，说明 443 不是 frps 的 vhost
openssl s_client -connect frps:443 -servername nope-12345.example.com </dev/null 2>&1 \
  | grep -E "subject=|verify error|alert"
# 10) ALPN：A 应能协商 h2，B 只有 http/1.1
openssl s_client -connect frps:443 -servername blog.example.com -alpn h2,http/1.1 </dev/null 2>/dev/null \
  | grep "ALPN protocol"
# 11) 模拟浏览器做完整链校验
openssl s_client -connect blog.example.com:443 -servername blog.example.com -verify_return_error </dev/null 2>&1 \
  | grep -E "Verify return code|verify error"
```

自签证书在 `s_client` 报 `verify error:num=18:self-signed certificate` 是正常的，加 `-CAfile test.crt` 才能过——不是证书坏了。

## 12. 排查表

| # | 症状 | 最可能原因 | 验证 | 修复 |
|---|---|---|---|---|
| 1 | `ERR_CERT_COMMON_NAME_INVALID` | SAN 不含访问域名（或用户用 IP 访问） | `s_client -servername <域名>` 看返回证书 SAN | 换证或改 `customDomains` |
| 2 | `ERR_CERT_AUTHORITY_INVALID` | 缺中间证书；或自签 | `openssl verify -untrusted intermediate.pem leaf.pem` | 一并导入 `ca_bundle.crt`（叶子→中间→根） |
| 3 | `ERR_CERT_DATE_INVALID` | 证书过期 / 设备时间或时区错 | `openssl x509 -noout -dates` 对比设备时间 | 换证 / 修时间 |
| 4 | A 方案 h2 不生效（DevTools 显示 http/1.1） | 导入值把 `enableHTTP2` 带成 false；中间设备剥 ALPN | `s_client -alpn h2` 看 `ALPN protocol` | 片段显式 `enableHTTP2=true` 后 reload |
| 5 | `ERR_HTTP2_PROTOCOL_ERROR` | 后端/中间层 h2 支持不全 | 同上，临时关 `enableHTTP2` 复测 | 关 `enableHTTP2` 退回 h1.1 |
| 6 | WS 握手 101 变 400/502 | 后端不认 `Upgrade`；`hostHeaderRewrite` 改错 Host；中间层剥 `Connection` | `curl -i -N -H "Connection: Upgrade" -H "Upgrade: websocket"` 直连 8080 | 关 `hostHeaderRewrite`；核对 WS 路径 |
| 7 | frpc `load cert file failed` / `no such file` | `run/certs` 未生成 / 被清 / 路径拼错 | `run-as <pkg> ls -l files/frpc/run/certs`；看片段是否绝对路径 | 修 §6.2 时序；改绝对路径 |
| 8 | frpc `tls: failed to find any PEM data` | key 写入未 fsync 掉电，或写成了 `.enc` 密文 | `head -1` 看是否 `-----BEGIN` | 加 `fd.sync()`；确认写解密后的 key |
| 9 | 443 连不上 / A 完全不通 | frps 未开 `vhostHTTPSPort`，或 443 被封 | §8.2 探测；外网 `nc -vz host 443` | 开 `vhostHTTPSPort`；或切 B |
| 10 | 域名打不开但 `IP:端口` 能通 | DNS 未解析 / 指到旧 IP / CDN 橙云 | `dig +short <域名>` 对比 frps 公网 IP | 改 DNS；关橙云 |
| 11 | B 方案端口连不上 | `remotePort` 被 `allowPorts` 拒，或被运营商封 | frpc 日志 `port not allowed`；外网 `nc -vz` | 换区间内端口；或改 443/80 |
| 12 | 导入 pfx 提示「口令错」但口令确定对 | RC2/RC4 老算法，或 Windows 强保护（EFS） | `openssl pkcs12 -info -noout`；`-legacy` 重试 | 见 §3 #1/#7，转 PEM 再导入 |
| 13 | B 方案 `ERR_SSL_UNRECOGNIZED_NAME_ALERT` | SNI 未命中且无默认证书 | 看日志的 `SniMatchInfo`（hostname/kind） | 导覆盖该域名的证书，或设默认证书 |
| 14 | B 方案页面能开但很慢 | h1.1 + 多连接（ALPN 只声明 h1） | DevTools Protocol 列全是 `http/1.1` | 接受，或切 A 拿 h2 |
| 15 | 浏览器报链错，OpenSSL 报 `unable to get local issuer` | 链顺序错（叶子不在第一）或中途断了 | `openssl verify -show_chain` | 按 §4.4 重排后重新渲染 |

## 13. 与 v0.1 的冲突 / 修正

| # | v0.1 说法 | 本文 | 理由 |
|---|---|---|---|
| 1 | §9.2「5 项校验任一失败即拒绝」 | 有效期/链不完整允许「仅存档」（不可绑定） | 用户需留旧证书对照；安全边界不变 |
| 2 | §4「SSLContext + 自定义 X509ExtendedKeyManager 按 SNI 选证」 | 必须 `SSLContext.init(Array<KeyManager>)` 直塞（`KeyManagerFactory` 无法注入）；SNI 在 JSSE 上不保证可读，需 PEEK 兜底 | 照原文写会卡在「拿不到 SNI」 |
| 3 | §10「备份 PBKDF2 10 万次」 | **210,000**（HMAC-SHA256），格式带 `iter` 字段 | 与任务书对齐；OWASP 2023 对 SHA-256 建议 600,000，故须可升级 |
| 4 | §9.1「A 优势：证书热重载，reload 即生效」 | 前置条件：**必须先落盘再 reload**，否则 proxy 启动失败且不回滚 | reload 异步重建，不会读未来出现的文件 |
| 5 | §9.1「80→443 由 SniRouter 明文监听处理」 | 明确 `8081`；公网 https 端口 ≠443 时 `Location` 必须带端口 | B 常在非标端口，硬编码 443 会跳到不存在的地址 |
| 6 | §5「`files/certs/<id>.crt` 明文链」 | `index.json` 只存公开元数据；「证书存在」以 sha256 + 解密成功判定 | 防「文件在但被换/被删」的假绿标 |
| 7 | §9.2 未提权限实现 | 用 `Os.chmod`，不用 `File.setReadable`（不清 group/other 位且失败静默） | 见 §6.1 |
| 8 | §2「证书配在 frpc 的 crtPath/keyPath」 | 一致；补：官方字段表把 `localAddr` 写成「本地 HTTPS」是笔误 | 防实现者据此指向 https 后端 |
| 9 | 未涉及默认证书 | 默认 `isDefault=false`，SNI 未命中直接断开 | 减少指纹面 |
| 10 | §9.3 兼容矩阵 3 行 | 扩为 9 行（allowPorts、封锁方向、CDN、subDomainHost、老版本） | 真实故障多落在新增格 |

## 14. 待实测清单（M5 前闭环）

| # | 项 | 方法 | 影响 |
|---|---|---|---|
| 1 | Conscrypt 服务端 `requestedServerNames` 是否有值 | API 26/30/34 各写 20 行 demo 打日志 | 决定 B 走 (a) 还是 (b)，差 250 行 |
| 2 | `https2http` 不配 `crtPath/keyPath` 的行为 | 本地 frpc 空配置跑一遍看日志与握手 | 决定这两字段能否在 UI 标「必填」 |
| 3 | frp 是否设置 `X-Forwarded-Proto`；`X-Forwarded-For` 追加还是覆盖 | `nc -l 8080` 抓 frpc 转发的原始头；客户端手发假 XFF 看后端收到几个值 | 决定是否默认注入；影响后端限流/风控 |
| 4 | Ed25519 在 API 26/33 的 `KeyFactory` 可用性 | 生成 Ed25519 自签走 §4.1 | 决定 ALGO 是否放行 |
| 5 | PBKDF2 210,000 次低端机耗时 | 骁龙 6 系跑 10 次取中位 | 决定是否加进度条/降迭代 |
| 6 | `Os.chmod` 在 f2fs 对 app 私有目录的实际效果 | `run-as ls -l` 对比 | 确认 0600 真生效而非被 SELinux 掩盖 |
| 7 | frps 对 `remotePort=8443` tcp 是否有额外空闲超时 | 长连接空闲 5min 后发数据 | 决定 SniRouter idle 超时是否须更小 |
| 8 | 方案 B 下 frps 是否注入 PROXY protocol | 抓 8443 收到的首字节 | 决定 SniRouter 是否要跳过 PROXY header |
| 9 | 443 探测在「frps 前置 nginx」时的表现 | 起 nginx 反代 443 后跑 §8.2 | 修正探测结果 2b 的文案 |
