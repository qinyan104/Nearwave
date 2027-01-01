# Nearwave（咫尺）全景设计总结（v0.2.3）

> 这份文档用大白话把 **Nearwave 目前到底做了什么、怎么实现的、为什么这么设计、以及还有哪些刻意没做的取舍** 一次理清，方便后续迭代复盘，也方便整理项目亮点。

---

## 1. 一句话定位

**零云端、双向 `mTLS 1.3` 加密、聚焦 Windows 11 + Android 深度原生体验的局域网 / 热点无感协同工具。**

不试图成为另一个 macOS/iOS/Linux 全能互传工具（那是 LocalSend / KDE Connect 的主场），而是把 Windows 11 和 Android 做得像同一台设备：
- 电脑上像插了一块手机硬盘（`Z:\手机存储`）
- 剪贴板复制即达、有历史可搜可置顶
- 手机上随时浏览电脑磁盘、双向断点续传
- 拔线即断、零云端中转、协议层禁止远端删除防误删

---

## 2. 总体架构与三端分工

```text
Windows 11 PC
├── pc/           Go 无头守护进程（网络、安全、存储、挂载、发现的核心大脑）
└── pc-winui/     WinUI 3 原生托盘壳（纯 UI，仅通过 127.0.0.1:48195 调 Go）

Android 10+
└── android/      Kotlin + Jetpack Compose (MIUIX 0.9.5) 客户端
                  + 可选只读 LSPosed 模块（免 Root 授权）
```

**为什么要把 PC 端拆成 `pc/`（Go）+ `pc-winui/`（WinUI 3）？**
- Go 负责并发网络、`mTLS 1.3`、SQLite、Win32 剪贴板监听、WebDAV 服务，稳、快、好写单测；
- WinUI 3 只负责亚克力毛玻璃托盘、原生资源管理器图标和交互，UI 崩了或关闭重启也不会影响后台同步和 `Z:\` 盘挂载。

### 端口分工表

| 端口 | 协议 | 用途 |
| :--- | :--- | :--- |
| `48190` | mTLS 1.3 (TCP/WS) | PC 控制/同步：WebSocket 剪贴板、远程剪贴板/磁盘/上传续传 API |
| `48191` | mTLS 1.3 (TCP) | 手机文件服务：`/sdcard` 256KB Range 流式读写、热点 `pc-hello` 握手 |
| `48192` | HTTP (`127.0.0.1`) | PC 本地 WebDAV，供 WinFsp + rclone 挂载 `Z:` |
| `48193` | TLS 1.3 (TCP) | 首次配对专用端口（6 位一次性配对码） |
| `48194` | UDP | 按需静默单播发现（PC 仅向已配对设备 ID 应答） |
| `48195` | HTTP (`127.0.0.1`) | WinUI 3 托盘专用本地管理 API |

---

## 3. 已实现功能清单与实现思路

### 3.1 配对与安全体系（最小权限 + 零云端）
- **设备身份**：双端首次启动各自生成 **ECDSA P-256** 自签名证书，以 DER 的 SHA-256 前 12 位作为 `DeviceID`。
- **二维码扫码配对**：
  - PC 端自动过滤 `VMware`、`VirtualBox`、`WSL/Hyper-V`、`Docker`、`Tailscale`、`Clash/Mihomo`、`TUN/TAP` 等虚拟/VPN 网卡，优先挑物理网卡的私有 IPv4。
  - 编码为 `nearwave://pair?ip=<ip>&port=48193&code=<6位>&fp=<指纹前16位>`，由纯 Go `go-qrcode` 在 `127.0.0.1:48195/api/pair/qr.png` 输出二维码。
  - Android 端内置 **离线 ZXing**（不依赖 Google Play 服务，适配国行 HyperOS），首页未配对时一键直达相机扫码；同时支持粘贴配对链接或手输。
- **防爆破 & 防 MITM**：
  - 配对码 5 分钟有效，**连续输错 5 次立即作废**并写 `pair_lockout` 审计日志。
  - 扫码/粘贴配对时，Android 在信任落盘前**强制校验服务端证书 SHA-256 是否匹配二维码里的 `fp` 前缀**。
- **TLS 指纹内存缓存**：PC 端 `BuildSyncTLSConfig()` 优先查内存 `map[string]struct{}`，避免每次握手全表扫描 SQLite。
- **敏感路径保护**：PC 端 `isProtectedPCPath()` 禁止远端读写自身 `key.pem`、`cert.pem`、`config.json`、`*.db` / `*.db-wal` / `*.db-shm`（`403 Forbidden`）。
- **防误删**：双端远端 `DELETE` 固定返回 `403 Forbidden`。
- **设备管理（断开 vs 吊销）**：
  - **断开（保留配对）**：PC 发 RFC 6455 关闭帧 `1000`；手机端持久化 `manual_disconnect = true`，切网和热点 `pc-hello` 均不再偷偷拉起连接。
  - **吊销（删除信任）**：PC 删库 + 驱逐内存缓存 + 踢线 + 写审计日志；手机端遇证书拒绝立即停止重连，也可在首页「已配对设备 → 吊销」主动清空本地 `pc.crt.pem`。

### 3.2 跨端剪贴板
- **Windows 采集**：支持纯文本（`CF_UNICODETEXT`）、文件引用（`CF_HDROP`，零内存拷贝）、截图/网页图片（`CF_DIB` 无损转 PNG 落盘 + 200 MB / 30 天 LRU 自动清理）。
- **存储与检索**：SQLite 存历史，SHA-256 去重，支持搜索、置顶、清空未置顶、离线/移动文件状态提示。
- **防回环（Echo Guard）**：写入本地剪贴板前登记 `(sha256, now + 3000ms)`，窗口期内忽略同哈希回推。
- **Android 兼容分层**：
  - 标准模式（免 Root/Xposed）：桌面小组件、下拉磁贴、系统分享菜单。
  - 可选 LSPosed 模式：只读监听纯内存 `item.text`，免 Root 授权，设置页即时启停。

### 3.3 `Z:\` 混合虚拟盘与双向文件传输
- **PC → 手机挂载**：WinFsp + rclone 将手机 `/sdcard` 挂载为 `Z:\手机存储`（无线实测 ~70 MB/s）；`Z:\最近拍摄`、`Z:\常用文件` 为本机混合缓存目录。远程列盘自动跳过 `Z:` 防止递归挂载。
- **手机端有界并发**：`PhoneFileServer` 使用有界 `ThreadPoolExecutor(4, 24, 30s, queue=128, CallerRunsPolicy)`，避免并发缩略图打爆内存；`resolveSafeFile()` 严格限制在 `/sdcard` 内。
- **双向断点续传**：
  - 下载（PC → 手机）：先写 `.part`，重连带 `Range: bytes=<offset>-`，支持 `206` 追加、`200` 重写、`416` 清过期重下，完成后原子重命名。
  - 上传（手机 → PC）：先查 `GET /api/v1/fs/upload-status`，再带 `offset/total` 流式 `PUT`，服务端校验大小不符返回 `409 Conflict` + 实际 `receivedBytes`，达到 `total` 后原子重命名。
- **快传防覆盖**：`PUT /api/v1/drop` 同名文件自动重命名为 `name (1).ext`。

### 3.4 连接与发现逻辑
- **Android 立即重连**：点「立即重连」瞬间直连上次已知 IP，后台静默跑一次 UDP `:48194` 发现；仅当 DHCP 换了新 IP 时自动无感切换。
- **PC 热点探测**：PC 离线时探测私有默认网关，向 `https://<gateway>:48191/api/v1/control/pc-hello` 发送 mTLS 通知（指数退避 `8s → 16s → 32s → 64s`，连续失败 4 次静默）。

---

## 4. 工程化与可复现基准数据

- **CI / CD**：
  - `.github/workflows/ci.yml`：每次 push/PR 自动跑 Go 单测、Go 编译与 WinUI 3 编译。
  - `.github/workflows/release.yml`：推送 `v*` 标签自动严格构建 Windows 便携包 + Android APK（支持通过 GitHub Secrets 注入 keystore 自动打出正式签名 `release.apk`）+ `SHA256SUMS.txt` 并发布 Release。
- **一键构建**：Android 已补齐 `gradlew` / `gradlew.bat`（Gradle 9.8.0）。
- **单测覆盖**：`loopguard`、`DibToPNG`、`PruneDir`、`filterPrivateGateways`、`isHiddenRemoteEntry`、`DELETE 403`、`pair_uri`、`isVirtualInterfaceName`、`TestPairBruteForceLockout`、`TestIsProtectedPCPath`、`TestUniqueFilePath`、`TestRevokeDeviceClearsCacheAndStore`、`TestFsFileRangeResumeAndIntegrity`、`TestFsFileResumableUploadAndConflict`。
- **实测基准**（`.\scripts\bench.ps1`，`AMD Ryzen 7 6800H` / Windows 11）：
  - `ContentHash_1KB`：`1.20 µs/op`（`950 MB/s` · `3 allocs`）
  - `ContentHash_1MB`：`0.76 ms/op`（`1.37 GB/s` · `3 allocs`）
  - `EchoGuard_MarkAndCheck`：`3.61 µs/op`（**`0 B/op` · `0 allocs`**）
  - `DibToPNG_1080p`：`149 ms/op`（`55.8 MB/s` · `30 allocs`）
  - `FsFileDownload_16MB`：`131 ms/op`（`128 MB/s` · `60.6 KB/op`）

---

## 5. 刻意没做的取舍（以及原因）

| 暂不做 | 原因 |
| :--- | :--- |
| macOS / Linux / iOS 跨平台 | 分散精力会丢掉 Windows 11 + Android 原生深度体验的护城河 |
| 远端文件删除 | 宁可少一个方便操作，也不冒误删手机/电脑资料的风险 |
| 通知镜像 / 验证码同步 | 牵涉 `NotificationListenerService` 高权限、隐私及 ROM 兼容，等 `v0.2.3` 真机跑稳后再评估 |
| 内部包名全面重命名（`phonesync` → `nearwave`） | 当前功能迭代期收益低、改动面大，留到 `v1.0` 冻结接口时再统一 |
