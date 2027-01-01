# Nearwave（咫尺）工程架构与实现细节手册（v0.2.3）

> 本文档面向**开发者复盘与源码对照**，逐模块记录真实数据结构、协议载荷、状态机、线程/锁模型、边界处理与真实踩坑记录，所有内容均与当前仓库代码一一对应。

---

## 1. 仓库目录与文件级职责映射

```text
Nearwave/
├── pc/                                    # Go 守护进程（无 GUI，-ldflags="-H=windowsgui"）
│   ├── cmd/phonesync/main.go              # 启动入口：初始化配置/证书/SQLite/WebSocket/WebDAV/UDP/本地 API
│   └── internal/
│       ├── api/
│       │   ├── local.go                   # 127.0.0.1:48195 本地 HTTP 管理 API（供 WinUI 3 托盘调用）
│       │   ├── pair_uri.go                # 物理私有 IPv4 筛选、虚拟网卡过滤、nearwave://pair URI 与 QR PNG
│       │   └── pair_uri_test.go           # BuildPairURI / EncodePairQRPNG / isVirtualInterfaceName 单测
│       ├── autostart/windows.go           # Windows 开机自启注册表写入/读取
│       ├── clipboard/
│       │   ├── loopguard.go               # EchoGuard（SHA-256 + 3000ms 窗口，0 alloc）
│       │   ├── cache.go                   # PruneDir（按 maxAge + maxBytes LRU 清理截图缓存）
│       │   ├── windows.go                 # Win32 剪贴板监听（CF_UNICODETEXT / CF_HDROP / CF_DIB → PNG）
│       │   ├── dib_test.go                # 32-bit BI_RGB DIB 无损转 PNG + PruneDir 单测
│       │   └── bench_test.go              # ContentHash / EchoGuard / DibToPNG 1080p 基准测试
│       ├── config/config.go               # 数据目录、挂载盘符（默认 Z:）与路径默认值
│       ├── discovery/
│       │   ├── gateway.go                 # 探测 IPv4 默认网关并过滤私有网段
│       │   ├── lan_beacon.go              # UDP :48194 被动单播应答（仅应答已配对 DeviceID）
│       │   └── lan_beacon_test.go         # ParseDiscoverPacket 单测
│       ├── protocol/messages.go           # PairRequest / PairResponse / SyncMessage / ClipboardPayload 结构体
│       ├── security/tls.go                # ECDSA P-256 自签名证书生成、SHA-256 指纹、TLS 1.3 配置
│       ├── store/
│       │   ├── sqlite.go                  # WAL 模式 SQLite（3 张表 + 索引 + 事务批量去重 + SQL 层过滤）
│       │   └── sqlite_test.go             # TestSearchClipboardFiltered（防止先 LIMIT 再过滤饿死旧数据）
│       ├── sync/
│       │   ├── server.go                  # 配对防爆破、mTLS 1.3 指纹缓存、WS 连接管理、断开/吊销
│       │   ├── remote_api.go              # :48190 远程 API（剪贴板/盘符/Range 下载/续传上传/快传/敏感路径保护）
│       │   ├── hotspot_probe.go           # 热点网关 pc-hello 指数退避探测
│       │   ├── photo_puller.go            # 异步拉取最近拍摄到本机热目录
│       │   ├── security_hardening_test.go # 防爆破锁定 / 敏感路径 403 / 快传重命名 / 吊销清缓存单测
│       │   ├── transfer_bench_test.go     # 512KB Range 断点续传 SHA-256 校验 + 16MB 下载基准
│       │   └── upload_resume_test.go      # upload-status / offset 续传 / 409 Conflict 单测
│       └── webdav/
│           ├── hybrid.go                  # HybridFS：根合并本地目录 + /手机存储/ 代理远端手机
│           ├── phone_fs.go                # 远端 /sdcard/ WebDAV 文件系统适配器
│           └── server.go                  # 127.0.0.1:48192 本地 WebDAV + WinFsp/rclone 挂载
├── pc-winui/                              # Windows 11 原生 WinUI 3 托盘壳（.NET 8）
│   ├── App.xaml / App.xaml.cs             # 入口、单实例/崩溃日志记录（crash.log）
│   ├── MainWindow.xaml / .cs              # 亚克力托盘弹窗、剪贴板列表、二维码配对卡、设备断开/吊销 UI
│   └── ShellFileIconProvider.cs           # SHGetFileInfoW 原生 Windows 文件图标提取
└── android/                               # Kotlin + Jetpack Compose (MIUIX 0.9.5) + 无 Root 无障碍剪贴板同步
    └── app/src/main/java/com/hx/phonesync/
        ├── MainActivity.kt                # 状态汇总、直连重连+静默发现、本地缓存回退、上传/下载调度
        ├── PhoneSyncService.kt            # 前台服务、ConnectivityManager 回调、manual_disconnect 状态机
        ├── media/PhoneFileServer.kt       # :48191 嵌入式 mTLS 1.3 文件服务（有界线程池 + /sdcard 防穿越）
        ├── discovery/LanDiscoveryClient.kt# UDP :48194 主动单播发现客户端
        ├── protocol/
        │   ├── ProtocolConstants.kt       # 端口与阈值常量（48190/48191/10MB/3000ms）
        │   └── PairUriParser.kt           # nearwave://pair?... 严格解析与 6 位数字校验
        ├── security/DeviceIdentityManager.kt # ECDSA P-256 证书、固定指纹 TrustManager、clearTrustedPcCert
        ├── sync/
        │   ├── ClipboardEchoGuard.kt      # Android 端防回环窗口
        │   ├── PhoneClipboardStore.kt     # SharedPreferences("phonesync_clips") 本地 50 条去重缓存
        │   ├── PhoneSyncClient.kt         # 配对（含 fp 校验）+ mTLS WS 长连接 + 指数退避 + 1000/证书拒绝停连
        │   └── PcRemoteClient.kt          # 远程 API 客户端（下载 .part 续传 + 上传 upload-status/409 续传）
        ├── sync/ClipboardAccessibilityService.kt # 无障碍监听：复制动作识别 + 复制菜单监视 + 解锁补采
        ├── WidgetPushActivity.kt          # 0.05s 透明 Activity：抢前台焦点合法读剪贴板（含哈希去重）
        ├── PushClipboardTileService.kt    # 快捷磁贴 / 小组件 / 分享菜单 三个手动入口
        └── compose/                       # HomeScreen / ClipboardScreen / FilesScreen / SettingsScreen / PhoneSyncApp
```

---

## 2. 进程与端口架构（谁监听什么、谁连谁）

| 端口 | 绑定地址 | 协议 / 鉴权 | 监听进程 | 调用方 | 关键接口 |
| :--- | :--- | :--- | :--- | :--- | :--- |
| `48190` | `0.0.0.0` | `mTLS 1.3`（校验 SQLite/缓存指纹） | `phonesync.exe` | Android `PhoneSyncClient` / `PcRemoteClient` | `/ws/v1/sync`、`/api/v1/clipboard*`、`/api/v1/fs/*`、`/api/v1/drop` |
| `48191` | `0.0.0.0` | `mTLS 1.3`（校验 `pc.crt.pem`） | Android `PhoneFileServer` | PC `webdav/phone_fs.go` / `hotspot_probe.go` | `/api/v1/fs/*`、`/api/v1/control/pc-hello`、`/api/v1/files/*` |
| `48192` | `127.0.0.1` | 无（仅本机回环） | `phonesync.exe` | `rclone` + WinFsp（挂载 `Z:`） | WebDAV 根目录（`最近拍摄`、`常用文件`、`手机存储`） |
| `48193` | `0.0.0.0` | `TLS 1.3`（免客户端证书，靠一次性配对码） | `phonesync.exe` | Android `PhoneSyncClient.pair()` | `POST /api/v1/pair` |
| `48194` | `0.0.0.0` (UDP) | 仅应答已知 `DeviceID`（静默单播） | `phonesync.exe` | Android `LanDiscoveryClient` | `PHONESYNC_DISCOVER_V1 <id>` → `PHONESYNC_HERE_V1 <pcId> 48190` |
| `48195` | `127.0.0.1` | 无（仅本机回环） | `phonesync.exe` | `PhoneSync.exe` (WinUI 3) | `/api/status`、`/api/pair/*`、`/api/devices/*`、`/api/clipboard/*` |

**设计原则**：所有未配对/本机管理流量都严格收敛在 `127.0.0.1` 或一次性防爆破端口上；所有日常数据通道强制 `TLS 1.3` + 双向证书固定指纹（Certificate Pinning）。

---

## 3. 核心交互时序与连接状态机

### 3.1 二维码扫码配对时序（TOFU + `fp` 前缀防 MITM）

```mermaid
sequenceDiagram
    participant WinUI as PC WinUI 3
    participant Go as PC Go (:48195 / :48193)
    participant App as Android (ZXing + OkHttp)

    WinUI->>Go: GET /api/status
    Go->>Go: LocalPrivateIPv4s() 过滤虚拟/VPN网卡
    Go-->>WinUI: pairCode + pairIP + pairURI (nearwave://pair?ip=&port=&code=&fp=)
    WinUI->>Go: GET /api/pair/qr.png
    Go-->>WinUI: PNG 二维码 (go-qrcode, Medium ECC, no-store)
    App->>App: ZXing 离线扫码 → PairUriParser.parse()
    App->>Go: POST https://<ip>:48193/api/v1/pair (pair_code + phone cert_pem)
    alt pair_code 错误且累计 >= 5 次
        Go->>Go: 清空 pairCode + LogAudit("pair_lockout")
        Go-->>App: 403 Forbidden
    else pair_code 正确
        Go->>Go: UpsertTrustedDevice + 写入 trustedFPs 内存缓存 + 立即作废 pairCode
        Go-->>App: 200 OK (pc cert_pem + device_name)
        App->>App: 计算 cert_pem DER SHA-256，校验 startsWith(qr.fp)
        alt 指纹前缀不匹配
            App->>App: 抛 SecurityException，拒绝落盘
        else 校验通过
            App->>App: saveTrustedPcCert() + 清除 manual_disconnect
            App->>Go: 建立 wss://<ip>:48190/ws/v1/sync (mTLS 1.3)
        end
    end
```

### 3.2 连接三态状态机（断开 vs 吊销 vs 异常离线）

```mermaid
stateDiagram-v2
    [*] --> Unpaired: 无 pc.crt.pem / pcIp 为空
    Unpaired --> Connecting: 扫码/手动配对成功
    Connecting --> Online: WS onOpen (mTLS 1.3)
    Connecting --> Reconnecting: 网络异常 / 超时
    Connecting --> RevokedOrRejected: SSLHandshakeException / 证书 alert
    Online --> ManualDisconnected: 手机点「断开」或收到 PC 关闭帧 1000
    Online --> Reconnecting: 意外断线
    Online --> Unpaired: 任一端「吊销」信任证书
    ManualDisconnected --> Connecting: 用户点「重新连接」
    ManualDisconnected --> Unpaired: 用户点「吊销」
    Reconnecting --> Connecting: 指数退避 2s→4s→...→60s (最多 6 次)
    Reconnecting --> PausedRetryLimit: 连续失败 6 次
    PausedRetryLimit --> Connecting: 切网回调 / pc-hello / 用户点「立即重连」
    RevokedOrRejected --> Connecting: 仅在重新扫码配对后
```

关键边界规则：
- **`manual_disconnect` 持久化在 Android `SharedPreferences("phonesync")`**。只要为 `true`：
  1. `PhoneSyncService.networkCallback.onAvailable()` **不**触发 `reconnectNow()`；
  2. `PhoneFileServer.handlePcHello()` 直接返回 `{"ok":true,"paused":true}`，**不**拉起前台服务。
- **PC 主动「断开」**（`DisconnectDevice`）：发送 RFC 6455 `1000 Normal Closure`，保留 `trusted_devices` 与 `trustedFPs` 缓存；Android `onClosed` 判断 `code == 1000` 后立刻停连并提示「已断开（保留配对）」。
- **PC 主动「吊销」**（`RevokeDevice`）：SQLite 删除记录 + `delete(trustedFPs, fp)` + 关闭 WebSocket + `LogAudit("device_revoke")`。

---

## 4. 安全模型与实现细节

### 4.1 证书生成与指纹（`pc/internal/security/tls.go` & `DeviceIdentityManager.kt`）
- 算法：`ECDSA P-256`（`elliptic.P256()` / `secp256r1`），签名算法 `SHA256withECDSA`。
- 有效期：`-5 min` 到 `+5 年`（预留 5 分钟时钟偏差，避免双端时间略微不同步导致刚生成就校验失败）。
- 指纹：`hex(SHA-256(DER))`，`DeviceID = fp[:12]`。
- PC 动态校验证书：`BuildSyncTLSConfig()` 设置 `ClientAuth: tls.RequireAnyClientCert`，在 `VerifyConnection` 中调用 `isTrustedFingerprint(peerFP)`：
  1. 先查内存 `trustedFPs map[string]struct{}`（O(1) 无 SQLite IO）；
  2. 未命中才回源 `store.ListTrustedDeviceCerts()` 重建缓存；
  3. 仍未命中则记录 `mtls_reject` 审计日志并拒绝握手。

### 4.2 最小权限与路径保护
- **双端禁删**：PC `handleFsEntry` 与 Android `handleFsDelete` 固定返回 `403 Forbidden`。
- **PC 敏感路径黑名单**（`isProtectedPCPath`）：拦截位于 `/phonesync/` 或 `/nearwave/` 路径下的 `key.pem`、`cert.pem`、`config.json`、`*.db`、`*.db-wal`、`*.db-shm`，返回 `403 Forbidden`。
- **Android 沙箱防穿越**（`resolveSafeFile`）：使用 `File(storageRoot, cleaned).canonicalFile`，强校验必须以 `storageRoot.path + File.separator` 开头，彻底拦截 `../` 越界。
- **快传防覆盖**（`uniqueFilePath`）：`PUT /api/v1/drop` 若目标已存在，自动按 `name (1).ext` … `name (999).ext` 递增（超上限加 Unix 秒级时间戳）。

---

## 5. SQLite 表结构与剪贴板去重/过滤（`pc/internal/store/sqlite.go`）

采用 `WAL` 模式（`PRAGMA journal_mode = WAL;`），提升并发读写吞吐并降低锁争用：

```sql
CREATE TABLE IF NOT EXISTS trusted_devices (
    device_id    TEXT PRIMARY KEY,
    device_name  TEXT NOT NULL,
    platform     TEXT NOT NULL,
    fingerprint  TEXT NOT NULL UNIQUE,
    cert_pem     TEXT NOT NULL,
    paired_at    INTEGER NOT NULL,
    last_seen_at INTEGER NOT NULL
);

CREATE TABLE IF NOT EXISTS clipboard_history (
    id               INTEGER PRIMARY KEY AUTOINCREMENT,
    source_device_id TEXT NOT NULL,
    mime             TEXT NOT NULL,
    sha256           TEXT NOT NULL UNIQUE,
    text_content     TEXT NOT NULL DEFAULT '',
    local_path       TEXT NOT NULL DEFAULT '', -- “取货单”：指向图片/文件本地路径，避免 SQLite 膨胀
    size_bytes       INTEGER NOT NULL,
    pinned           INTEGER NOT NULL DEFAULT 0,
    created_at       INTEGER NOT NULL,
    updated_at       INTEGER NOT NULL
);
CREATE INDEX IF NOT EXISTS idx_clipboard_updated ON clipboard_history(pinned DESC, updated_at DESC);

CREATE TABLE IF NOT EXISTS audit_logs (
    id         INTEGER PRIMARY KEY AUTOINCREMENT,
    event_type TEXT NOT NULL, -- pair_ok | pair_reject | pair_lockout | mtls_reject | device_revoke
    device_id  TEXT NOT NULL DEFAULT '',
    detail     TEXT NOT NULL,
    created_at INTEGER NOT NULL
);
```

### 重要查询规则：必须先 `WHERE` 过滤再 `LIMIT`
`SearchClipboardFiltered(query, source, selfDeviceID, limit)` 在 SQL 层直接拼装：
- `source == "phone"` → `WHERE source_device_id != ?`
- `source == "pc"` → `WHERE source_device_id = ?`
- `query != ""` → `AND text_content LIKE ?`
然后再执行 `ORDER BY pinned DESC, updated_at DESC LIMIT ?`。

> **真实修复记录**：此前版本先 `LIMIT` 再在 Go 内存里过滤 `source`，当电脑端连续复制超过 80 条后，手机端请求 `?source=phone&limit=80` 会拿到 **0 条手机历史**，造成“手机剪贴板历史丢失”的假象（实际数据一直安全保存在 SQLite 中）。现已用 `TestSearchClipboardFiltered` 回归锁定。

### Android 本地缓存（`PhoneClipboardStore.kt`）
- 存在 `SharedPreferences("phonesync_clips")` 的 `items_json` 键，最多保留 **50 条**，按 `sha256` 去重。
- 用途：① 离线/断连时的剪贴板历史兜底展示（`localFallbackClips()`）；② 批量去重推送（`clipboard_batch` → `clipboard_batch_ack`）。
- 解除配对（`doUnpair`）不会清空该本地缓存。

---

## 6. 消息协议 Schema（`pc/internal/protocol/messages.go`）

WebSocket 文本帧统一使用 `SyncMessage`：

```json
{
  "type": "clipboard | clipboard_batch | clipboard_batch_ack | photo_new | ping | pong",
  "id": "msg-uuid",
  "source_device_id": "dfc40bdc666d",
  "timestamp_ms": 1735689600000,
  "payload": {
    "mime": "text/plain",
    "sha256": "...",
    "size_bytes": 12,
    "text": "hello world"
  },
  "items": [ /* clipboard_batch 使用 */ ],
  "ack": { "received": 10, "inserted": 3, "skipped_dup": 7 },
  "photo": { "media_id": "...", "file_name": "...", "rel_path": "...", "size_bytes": 0, "taken_at_ms": 0 }
}
```

### 防回环三重机制
1. **PC `EchoGuard`**（`loopguard.go`）：写入系统剪贴板前登记 `(sha256, now + 3000ms)`；窗口期内忽略同哈希回推。单次 Mark+Check 实测 **`0 B/op · 0 allocs`**。
2. **Android `ClipboardEchoGuard`**：与 PC 同逻辑，窗口期 3000ms。
3. **Android 静默读取哈希去重**（`WidgetPushActivity` → `last_focus_read_hash`）：
   - 静默读取（解锁 / 菜单关闭 / 打开 App 补采）前先比对内容 SHA-256，与上次相同直接跳过，不推送也不打扰电脑端；
   - 手动入口（磁贴 / 小组件 / 分享）不受此限制，永远照推。

---

## 7. `Z:\` 混合盘与双向断点续传

### 7.1 `HybridFS` 路由（`pc/internal/webdav/hybrid.go`）
- `/` → 合并本地 `最近拍摄`、`常用文件` 与虚拟目录 `手机存储`
- `/手机存储/*` → 透传至 `phone_fs.go`（走 mTLS `:48191` 到手机 `/sdcard/`）
- 其他路径 → 本地磁盘目录 `xwebdav.Dir(localRoot)`
- 跨源 `Rename`（如本地移入手机）直接返回 `os.ErrPermission`，防止半成品状态。

### 7.2 双向断点续传协议
- **下载（PC → Android）**：
  - 写入 `<dest>.part`；若已存在则发送 `Range: bytes=<existing>-`；
  - 服务端使用 `http.ServeContent` 返回 `206 Partial Content`（追加写）、`200 OK`（从头覆盖写）或 `416 Range Not Satisfiable`（删除过期 `.part` 重试一次）；
  - 全部收完后原子替换 `<dest>`。
- **上传（Android → PC）**：
  - 上传前调用 `GET /api/v1/fs/upload-status?path=...` 获取 `.phonesync.tmp` 当前 `receivedBytes`；
  - 调用 `PUT /api/v1/fs/file?path=...&offset=<n>&total=<m>`：
    - `offset == 0` 创建/截断临时文件；
    - `offset > 0` 必须严格等于服务端 `.phonesync.tmp` 大小，否则返回 **`409 Conflict` + 实际 `receivedBytes`**，客户端自动校正重试一次；
    - 写入异常且 `total > 0` 时保留 `.phonesync.tmp` 供下次续传；
    - `received >= total` 后原子 `os.Rename(tmp, target)`。

### 7.3 手机端 `PhoneFileServer` 并发控制
- 使用有界线程池：`ThreadPoolExecutor(4, 24, 30L, TimeUnit.SECONDS, LinkedBlockingQueue(128), ThreadPoolExecutor.CallerRunsPolicy())`。
- Socket 读取超时 `30s`，单次流式缓冲 `256KB`，所有异常用 `runCatching` 隔离在单连接内，防止视频播放器/资源管理器 seek 中断把整个 App 进程带崩。

---

## 8. 局域网发现与虚拟网卡过滤

1. **PC 选物理 IP**（`LocalPrivateIPv4s`）：过滤 `vmware` / `vmnet` / `virtualbox` / `vbox` / `vethernet` / `hyper-v` / `wsl` / `docker` / `podman` / `tailscale` / `zerotier` / `wireguard` / `clash` / `mihomo` / `sing-box` / `tun` / `tap` / `npcap` / `bluetooth` / `loopback`；按 `192.168.x` → `172.16-31.x` → `10.x` 排序；若无物理私有网卡则兜底返回全部私有 IP。
2. **PC 静默 UDP 应答**（`:48194`）：只响应格式合法且 `DeviceID` 在信任库内的请求，且仅通过单播回包给请求方；对陌生扫描完全静默。
3. **Android 立即重连**：点按钮先直连上次已知 IP，同时后台异步跑 UDP 发现；只有发现新 IP 才自动切换。

---

## 9. 真实踩坑复盘（工程经验）

| 问题 | 根因 | 解决 |
| :--- | :--- | :--- |
| 双击 `PhoneSync.exe` 启动报 `InvalidCastException: MenuFlyoutItem` | 旧版 `PhoneSync.exe` 锁住 `bin/` 里的 `PhoneSync.dll`，新编译更新了 `MainWindow.xbf` 但没覆盖 DLL，导致 `connectionId` 错位 | 退出旧进程后 `--no-incremental` 完整重编对齐 |
| 二维码编码出 `192.168.172.1`，局域网非目标网段 | PC 开启了 VMware/WSL 虚拟网卡，同样是 RFC 1918 私有地址 | 在 `LocalPrivateIPv4s()` 过滤常见虚拟/VPN 网卡并加物理兜底 |
| GitHub Actions `v0.2.1` Android 构建静默失败 | `android-actions/setup-android@v3` 在云端 runner 报错，且 `continue-on-error: true` 掩盖了失败 | 直接使用 `ubuntu-latest` 预装 Android SDK，验证 `v0.2.2`/`v0.2.3` 全绿后移除 `continue-on-error` |
| 手机剪贴板历史“丢失” | PC 端 `local.go`/`remote_api.go` **先 SQL `LIMIT` 再 Go 内存过滤 `source`**，电脑连续复制 >80 条后 `source=phone` 返回 0 条 | 下沉为 SQL `WHERE source_device_id != ?`（`SearchClipboardFiltered`）并加回归单测 |
| 手机端「断开」后切网/热点握手又偷偷重连 | 缺少持久化手动断开标志，`networkCallback` 与 `pc-hello` 强行拉起连接 | 新增 `manual_disconnect` 标志 + RFC 6455 `1000` 关闭帧识别 |
| 无障碍方案抓不到 QQ 复制 | ① `clipboard_accessibility_config.xml` 没订阅 `typeViewTextSelectionChanged`，选中文本触发从未生效；② QQ 的复制菜单只在 `TYPE_WINDOW_STATE_CHANGED` 里露出 `复制\|转发\|…` 文本，点菜单项时**一个事件都不发** | 补订阅选中事件；新增「菜单监视」：菜单出现后每 250 ms 轮询节点树（不抢焦点），菜单消失即读 |
| MIUI 短信复制漏抓 | 它的 Toast 是「已添加到剪贴板」，不在原白名单里 | 改用通用规则（含 `复制/拷贝/copied` 或 `剪贴板/剪切板/粘贴板`，排除否定词），不再逐条枚举 |
| 解锁补采会重复推送旧内容 | 静默读取没有比对上次结果 | `last_focus_read_hash` 哈希去重，手动入口不受限 |
| 复制菜单刚弹出就被关掉 | 监视器只看 `rootInActiveWindow`，而弹窗是独立窗口、活跃窗口仍是下面的聊天页 → 第一次轮询（250 ms）就误判「菜单已关闭」并拉起透明窗，抢焦点反而把菜单关了 | 改为扫描 `getWindows()` 全部窗口（需 `flagRetrieveInteractiveWindows`）；菜单必须被真正看到过一次才允许判「已关闭」，并加 1.5 s 宽限期；菜单监视期间屏蔽 armed 类触发 |
| 修好之后 QQ 菜单不再被关，但「菜单可见」永远判不出来（`menu never visible`） | `getWindows()` 能列出 QQ 的弹窗（windowId=870），但它的节点树取不到文字（各窗口 `txt=` 全空），按标签扫描必然失败 | 改用**窗口身份**判定：记录 menu 事件的 `windowId`，轮询时只看这个窗口是否还在窗口列表里，不再依赖弹窗的节点文本 |

---

## 10. 基准测试与 CI/CD

运行 `.\scripts\bench.ps1`（`AMD Ryzen 7 6800H` / Windows 11 实测）：

| 基准项 | 耗时 | 吞吐 / 分配 |
| :--- | ---: | :--- |
| `ContentHash_1KB` | `1.20 µs/op` | `950 MB/s` · `160 B/op` · `3 allocs` |
| `ContentHash_1MB` | `0.76 ms/op` | `1.37 GB/s` · `160 B/op` · `3 allocs` |
| `EchoGuard_MarkAndCheck` | `3.61 µs/op` | **`0 B/op` · `0 allocs`** |
| `DibToPNG_1080p` | `149 ms/op` | `55.8 MB/s` · `30 allocs` |
| `FsFileDownload_16MB` | `131 ms/op` | `128 MB/s` · `60.6 KB/op` |

**Android 正式签名发版**：在 GitHub Repo → Settings → Secrets 添加 `ANDROID_KEYSTORE_BASE64`、`ANDROID_KEYSTORE_PASSWORD`、`ANDROID_KEY_ALIAS`、`ANDROID_KEY_PASSWORD` 后，`release.yml` 会自动产出签名 `Nearwave-<tag>-android-release.apk`。

---

## 11. 无 Root 剪贴板自动同步：检测链路与边界

> 这一节解释「为什么不能直接读剪贴板」以及「那现在到底怎么读的」。

### 11.1 为什么没有别的路

Android 10+ 起，只有**当前拥有前台焦点的应用**可以读系统剪贴板；后台进程调用 `ClipboardManager.getPrimaryClip()` 一律返回 `null`。
在 Redmi K60 / Android 17 / HyperOS OS4.0 上逐条实测排除：

| 方案 | 结果 |
| :--- | :--- |
| `READ_LOGS` 偷听 `system` buffer | ❌ 正常运行时 buffer 只剩开机那一秒，`dumpsys clipboard` 也为空 |
| Shizuku `ShizukuBinderWrapper` + `HiddenApiBypass` 调 `IClipboard` | ❌ `onTransact` 能收到事件，`getPrimaryClip` 静默返回 `null`，还会卡住系统剪贴板 |
| Shizuku 标准 `UserService` + AIDL（KDE Connect / AirSync 架构） | ❌ uid=0 同样返回 `null`；uid=2000 下 `UserService` 绑定回调不完成 |
| 无障碍 + 悬浮窗 + 小米「后台弹出界面」(`MIUIOP 10021`) + 透明 Activity | ✅ 实测可用，且不卡系统剪贴板 |
| 原生手动入口（磁贴 / 小组件 / 分享菜单） | ✅ 100% 稳定，需手动点一下 |

**结论**：无 Root 前提下「读」这一环没有等价物，能做的只是把「什么时候去读」的信号做全。

### 11.2 两步走：听信号 → 合法读

1. **听**：`ClipboardAccessibilityService` 订阅无障碍事件，只做判断，不读剪贴板。
2. **读**：命中后拉起 `WidgetPushActivity`（透明、无动画、`noHistory`），它在拿到焦点的那一瞬间就是「前台应用」，
   此时调用 `getPrimaryClip()` 完全合法，读完后立即 `finish()` 并 `overridePendingTransition(0, 0)`。

小米额外门槛：`SYSTEM_ALERT_WINDOW` + `MIUIOP 10021`（后台弹出界面），否则后台拉不起 Activity。

### 11.3 四类触发信号（全部与具体 App 无关）

| 信号 | 判定 | 覆盖 |
| :--- | :--- | :--- |
| 点击事件 | `TYPE_VIEW_CLICKED`，文案含 复制 / 拷贝 / 剪切 / copy / cut | 标准菜单项 |
| Toast / 播报 | `TYPE_NOTIFICATION_STATE_CHANGED` / `TYPE_ANNOUNCEMENT`，文案像复制成功 | 微信、短信、大多数 App |
| 复制菜单窗口 | `TYPE_WINDOW_STATE_CHANGED` 的文本里有完整的「复制」标签 → 记下该事件的 `windowId`，每 250 ms 用 `getWindows()` 看这个窗口还在不在，**窗口消失即读**；必须先真正看到过它、且过了 1.5 s 宽限期，才允许把「看不到」当作「已关闭」 | QQ（点菜单项时一个事件都不发） |
| 选中后任意操作 | `TYPE_VIEW_TEXT_SELECTION_CHANGED` 且 `fromIndex >= 0 && toIndex > fromIndex` → 武装 6 秒 | 自绘菜单、无文案按钮 |

Toast 判定不靠白名单堆词，而是**通用规则**（按顺序判定）：
1. 含硬失败词（`失败 / 无法 / 不能 / 不可 / 不支持 / 禁止 / fail / denied …`）→ 不算；
2. 含明确成功词（`已复制 / 复制成功 / 已拷贝 / 复制完成 / 拷贝成功`）→ 算（即使后面跟了「请前往粘贴」这类软词）；
3. 含软否决词（`请 / 权限 / 允许 / 是否 / 确认 / 无内容 / 读取 …`）→ 不算；
4. 含 `剪贴板 / 剪切板 / 粘贴板 / clipboard` 或 `复制 / 拷贝 / copied` → 算。

（该规则对照过 20 个真机已装 App 的 `resources.arsc` 字符串，外加单独下载的钉钉安装包：微信「已复制到剪切板」、
QQ「你已成功复制到粘贴板」、抖音「已复制到剪切板」、小米便签/短信「已添加到剪贴板」、淘宝「淘口令已复制」、
企业微信「内容已复制到到剪贴板」等全部命中。）

### 11.4 三层补采（漏抓 = 延迟，而不是丢失）

| 时机 | 实现 |
| :--- | :--- |
| 解锁屏幕 | 动态注册 `ACTION_USER_PRESENT` 广播 → 静默读一次（节流 5s） |
| 打开咫尺 | `MainActivity.onResume` 直接读（前台应用本身就有权限，不用绕透明窗） |
| 手动入口 | 快捷磁贴 / 桌面小组件 / 系统分享菜单 |

### 11.5 去重与节流

- 实时触发节流 `700 ms`，菜单监视轮询 `250 ms`、上限 `12 s`；
- 静默读取前比对 `last_focus_read_hash`，内容没变就跳过（避免每次解锁都重复推送）；
- 手动入口不做去重，用户点了就推。

### 11.6 边界

- 若某 App 复制时既不发事件、也不弹 Toast、菜单也不是窗口，则只能靠补采；
- Google Play 对无障碍 API 的用途审核较严，本项目按**自用 / GitHub 分发**定位；
- 调试开关：`a11y_raw_log=true` 会把所有无障碍事件原样写入 `files/debug.log`（`run-as` 可读），用于排查漏抓。

### 11.7 单元测试

判断逻辑全部收在纯 Kotlin 的 `sync/CopySignal.kt` 里（不依赖 Android API），可以在 JVM 上直接测：

```bash
cd android && ./gradlew :app:testDebugUnitTest
```

- `CopySignalTest` — 用真机上扫出来的 Toast 文案做正例（微信 / QQ / 小米便签 / 抖音 / 淘宝…），以及「复制失败 / 读取剪贴板 / 权限提示」等反例；
- 菜单监视状态机的回归测试（首轮轮询看不到菜单不能算「已关闭」，必须先见到过）；
- `SilentReadDedupTest` — 静默读取哈希去重，手动入口不受限；
- `ClipboardEchoGuardTest` — 3 秒防回环窗口，以及**跨语言黄金向量**：Android 的 `ClipboardEchoGuard.hash`
  与 Go 的 `clipboard.ContentHash` 必须逐字节一致（两端各钉了同一条 `sha256("text/plain hello")` 向量，改坏任一端测试即红）。

