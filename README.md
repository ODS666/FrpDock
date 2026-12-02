# FrpDock

Android 上的 frp 客户端：通用配置导入、多隧道管理与保活、证书在手机本地终结 HTTPS。

面向**任意标准 frps**（自建或第三方的都行），不需要绑定任何商业穿透服务的账号。

![隧道列表](docs/images/home.png)

## 功能

- **通用配置导入**：ini / toml / json 三种格式自动嗅探，冲突逐条预览（新增 / 覆盖 / 跳过 / 改名），未知键原样保留
- **多服务器、多隧道**：每台服务器一个独立的 frpc 进程与 admin 端口，互不影响
- **Keepalive 四层**：前台服务 → 任务划掉自愈 → 开机 / 应用更新广播 → Alarm 兜底，加进程级看门狗
- **证书库 + TLS 终结**：导入 PEM / PKCS#12，私钥用 AndroidKeyStore 加密存放，在手机本地把 TCP 隧道终结成 HTTPS（无需 frps 支持 `vhostHTTPSPort`）
- **零第三方网络栈**：frpc 自带 admin API 就是控制面，不引 OkHttp / Retrofit

## 构建

需要 JDK 17+、Android SDK（platform 36、build-tools 36+）。frpc 二进制不入库，构建时按 sha256 拉取：

```bash
bash scripts/fetch-frpc.sh 0.72.0        # 下载并校验 frpc → jniLibs/arm64-v8a/libfrpc.so
./gradlew :app:assembleDebug             # 出包
bash scripts/build.sh debug              # 本机一键包（见下）
```

`scripts/build.sh` 是给**这台 Windows 开发机**准备的：本机 curl 坏、SDK 在 Program Files 只读、火绒会把落盘的 frpc 判毒删除，所以它做了「注入 + 对齐 + 重签」三步绕过。在 CI 或普通机器上直接用 `./gradlew` 即可，细节见 [docs/BUILD-NOTES.md](docs/BUILD-NOTES.md)。

## 文档

| 文件 | 内容 |
|---|---|
| [docs/DESIGN.md](docs/DESIGN.md) | 总体设计（v0.2） |
| [docs/design/](docs/design/) | 六个分册：配置导入 / 运行时 / 保活 / 证书与 TLS / 界面 / 构建发布 |
| [docs/BUILD-NOTES.md](docs/BUILD-NOTES.md) | 本机构建环境的坑与绕法 |
| [docs/AUDIT-2-REPORT.md](docs/AUDIT-2-REPORT.md) | 第三方代码审查报告 |

## 构建方式

**只在本机编译**，不用云端 CI（网页构建太慢，且本机有火绒/只读 SDK 等特有绕法需要脚本处理）。

## 状态

早期开发中（0.1.x），接口与数据格式仍可能变动。

## 许可

未定，暂保留所有权利。
