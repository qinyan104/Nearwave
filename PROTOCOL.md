# Nearwave（咫尺）通信与安全协议约定（v0.3.0）

本文档记录 **Windows PC（Go Daemon + WinUI 3 托盘面板）** 与 **Android（Kotlin + Jetpack Compose + MIUIX）** 之间当前实际运行的端口、安全、心跳、断线对称控制、剪贴板、配对、壁纸与文件接口约定。

---

## 1. 端口与基础常量

| 项 | 值 | 说明 |
| :--- | :--- | :--- |
| 控制/同步端口（PC） | `48190` | mTLS 1.3：WebSocket 剪贴板/控制通道、远程剪贴板/磁盘/壁纸/续传 API |
| 文件/控制端口（Android） | `48191` | mTLS 1.3：手机存储 API（`512KB` Range 流式读取 + 并发分片写入 / 原子提交 + 相册扫描）、热点 `pc-hello` 握手入口；主动断开时停止监听 |
| PC 本地 WebDAV 端口 | `48192` | 仅监听 `127.0.0.1`，供 WinFsp + rclone（`--webdav-vendor rclone --vfs-cache-mode off` 真流式直传）挂载 `Z:`（2s 拨号超时防离线卡死） |
| 首次配对端口（PC） | `48193` | TLS 1.3：`POST /api/v1/pair`（6 位一次性配对码） |
| 局域网发现端口（UDP） | `48194` | 按需静默单播发现（PC 仅向已配对设备 ID 应答） |
| PC 本地管理 API | `127.0.0.1:48195` | 供 `pc-winui` 托盘面板订阅 SSE、读写状态/二维码/设备管理/审计日志与退出；启动失败立即快速报错 |
| rclone RC 控制端口 | `127.0.0.1:48196` | 供 PC Daemon 离线/切线时调用 `vfs/forget` 清理 `Z:` 缓存，消除幽灵目录 |
| PC 单实例互斥锁 | `Global\NearwavePhoneSyncDaemonSingleton` | 防止重复拉起多个 `phonesync.exe` 守护进程 |
| 默认挂载盘符 | `Z:` | 远程列盘自动跳过 `Z:` 防止递归挂载 |
| 剪贴板单条上限 | `10 MB` | 超大内容不走长连接通道 |
| 防回环抑制窗口 | `3000 ms` | 写入本地剪贴板后忽略同 SHA-256 回推 |

---

## 2. 配对、二维码与 mTLS 1.3 鉴权

### 2.1 二维码 / 链接配对格式
```text
nearwave://pair?ip=<pc_ipv4>&port=48193&code=<6位数字>&fp=<pc指纹前16位hex>
```
- PC 端 `LocalPrivateIPv4s()` 自动过滤常见虚拟/VPN 网卡（`VMware`、`VirtualBox`、`vEthernet/Hyper-V/WSL`、`Docker`、`Tailscale`、`Clash/Mihomo`、`TUN/TAP` 等），优先挑选物理网卡的 RFC 1918 地址（`192.168.x` → `172.16-31.x` → `10.x`）。
- 若无物理私有网卡则自动回退兜底。

### 2.2 首次配对（TOFU + 指纹前缀校验 + 防爆破）
- 双端各自生成 **ECDSA P-256** 自签名设备证书，计算 DER `SHA-256` 十六进制指纹。
- PC 生成 6 位一次性配对码（默认 5 分钟有效），**连续输错 `5` 次立即作废配对码并记录 `pair_lockout` 审计日志**。
- 配对接口：`POST https://<pc_ip>:48193/api/v1/pair`
  - 成功返回 `cert_pem` 后，Android 若携带二维码/链接中的 `fp` 前缀，**必须在落盘信任前校验服务端证书指纹前缀匹配**（防公共 Wi-Fi 中间人攻击）。
  - 校验通过后双方将对方证书持久化至本地信任库（PC：SQLite `trusted_devices` + 内存指纹缓存；Android：`pc.crt.pem`）。

### 2.3 双向心跳、对称断开与吊销
- **WebSocket 保活心跳**：
  - PC 与 Android 均以 `5s` 周期发送 Ping、超时阈值 `12s`，网络闪断、合盖或切 Wi-Fi 时可在数秒内识别死连接，不再出现半开幽灵在线状态。
  - PC 端 `ActivePeer()` 实时返回当前活跃 WebSocket 对应的设备信息与连接代次（`connGen`），并通过本地 SSE `event: state` 毫秒级推送给 `pc-winui` 刷新托盘、底栏与设备卡片。
- **对称主动断开（保留配对）**：
  - 任意一端点击「断开」时，先通过 WebSocket 发送显式控制帧：
    ```json
    {"type":"disconnect","reason":"manual"}
    ```
    再发送 RFC 6455 标准关闭帧 `1000`。
  - **Android 收到对端断开或本端点击断开**：持久化 `manual_disconnect = true` 与来源（`local` / `peer`），停止自动重连并**同步停止 `:48191` 手机文件服务**（避免断连后 `Z:` 盘继续访问手机存储）；PC 端则刷新 `rclone` `vfs/forget` 缓存。
  - 切网回调与热点 `pc-hello` 均尊重 `manual_disconnect`，不会擅自重新拉起。
- **吊销（删除信任）**：
  - PC 端从 SQLite 删除设备、驱逐内存指纹缓存、强制关闭 WebSocket 并写 `device_revoke` 审计日志。
  - Android 端收到证书拒绝异常（`SSLHandshakeException` / 证书类 `SSLException`）时**立即停止重连**；Android「设备管理 / 设置 → 解除配对」带二次确认，清空本地 `pc.crt.pem`、`pc_ip` 与缓存壁纸。

### 2.4 异常断线重连与 DHCP IP 自愈
- **PC 热点探测**：离线时探测私有默认网关，向 `https://<gateway>:48191/api/v1/control/pc-hello?ip=<pc_ip>` 发送 mTLS 通知；指数退避 `8s → 16s → 32s → 64s`，连续失败 `4` 次静默。
- **Android 退避重连 + DHCP 自愈**：
  - 异常断线最多重试 `4` 次（指数退避）；从第 `2` 次失败起在 Wi-Fi 下自动触发 UDP `:48194` 局域网发现，若检测到电脑新 DHCP IP 则自动更新 `pc_ip`、重建 TLS 客户端并重连。
  - 用户点击「立即重连」时瞬间直连上次已知 IP，同时后台并行跑 UDP `:48194` 发现兜底。
- **Android 单一状态源**：`ConnectionStateStore`（`StateFlow<ConnectionSnapshot>` + `clipboardRevision`）统一驱动首页、剪贴板、文件页、通知栏与桌面小组件，彻底消除多处状态不同步。

---

## 3. 剪贴板同步（WebSocket over mTLS）

- 连接地址：`wss://<pc_ip>:48190/ws/v1/sync`
- 支持消息类型：
  - `clipboard`：单条实时文本同步；
  - `clipboard_batch` / `clipboard_batch_ack`：批量去重同步（Android 重连成功后自动静默补推离线缓存）；
  - `clipboard_changed`：PC 端历史发生变更（如新增图片/文件、置顶、删除、清空）时推送的轻量刷新提示，Android 收到后递增 `clipboardRevision` 即时刷新列表（替代轮询）；
  - `disconnect`：优雅主动断开控制帧。
- **Echo Guard 防回环**：写入系统剪贴板前登记 `(sha256, now + 3000ms)`，窗口期内忽略同哈希回推。
- **Android 采集分层**：
  - 手动推送（默认）：首页按钮 / 下拉磁贴 / 桌面小组件 / 系统分享菜单；
  - 无障碍自动剪贴板（实验，免 Root）：通过 `ClipboardAccessibilityService` 监听复制事件后拉起 0.05s 透明焦点窗读取剪贴板，辅以可选「解锁补采」与前台兜底补读，全链路按 SHA-256 去重。

---

## 4. 双向文件、剪贴板与壁纸接口（最小权限）

### 4.1 手机 → 电脑（PC `48190`, mTLS 1.3）
- `GET /api/v1/ping` — 连通性检查与本机设备名返回
- `GET /api/v1/clipboard?q=&source=&limit=` — 读取 PC SQLite 剪贴板历史
- `GET /api/v1/clipboard/media?id=...` — 读取剪贴板图片/文件缩略图或原文件
- `POST /api/v1/clipboard/pin?id=...` — 置顶 / 取消置顶剪贴板条目
- `DELETE /api/v1/clipboard/delete?id=...` — 从剪贴板历史记录移除条目
- `GET /api/v1/wallpaper` — 拉取 PC 桌面壁纸缩略图（供 Android Hero 卡片毛玻璃背景）
- `PUT /api/v1/wallpaper` — 上传手机壁纸缩略图（供 PC WinUI 3D 手机模型屏幕 UV 实时合成）
- `GET /api/v1/fs/drives` — 列出电脑盘符（自动跳过 `Z:`）
- `GET /api/v1/fs/list?path=...` — 目录列表（过滤 `.` / `$` 前缀与 Windows 系统文件）
- `GET /api/v1/fs/file?path=...` — HTTP Range 下载（`http.ServeContent`，支持 `206 Partial Content`）
- `GET /api/v1/fs/upload-status?path=...` — 查询 `.phonesync.tmp` 已接收字节数 `receivedBytes`
- `PUT /api/v1/fs/file?path=...&offset=<n>&total=<m>` — **支持断点续传**：
  - `offset == 0` 创建/截断临时文件；`offset > 0` 校验临时文件大小等于 `offset`（不符返回 `409 Conflict` + 实际 `receivedBytes`）。
  - 达到 `total`（或兼容未传 `total` 的单次 PUT）后原子 `os.Rename(tmp, target)`。
- `PUT /api/v1/drop?name=...` — 快传直写 `常用文件\快传\`（同名自动重命名 `name (1).ext`，绝不静默覆盖）
- `POST /api/v1/fs/mkdir` — 创建目录
- `DELETE /api/v1/fs/entry` — **禁用，固定返回 `403 Forbidden`**
- `GET/POST /api/v1/backup/config` — 读取/局部更新相册与文件夹增量备份配置（远端仅允许修改 `selectedPaths` / `autoOnConnect`，禁止修改电脑目标目录 `targetDir`）
- `GET /api/v1/backup/status`、`POST /api/v1/backup/start`、`POST /api/v1/backup/cancel` — 查询备份进度/速度与启停增量备份任务（配置与状态变更时通过 WS `backup_updated` 广播帧实时推送至手机端）
- **敏感路径保护**：禁止远端读写 Nearwave/PhoneSync 目录下的 `key.pem`、`cert.pem`、`config.json`、`*.db` / `*.db-wal` / `*.db-shm`（固定 `403 Forbidden`）。

### 4.2 电脑 → 手机（Android `48191`, mTLS 1.3）
- 独立 `PhoneFileServer-Accept` 守护线程接收连接，工作池采用 `ThreadPoolExecutor(8, 64, 30s, SynchronousQueue, AbortPolicy)`，彻底避免高并发 Keep-Alive 连接在有界队列中引发线程饥饿；Socket 启用 `tcpNoDelay`、`2 MB` 收发缓冲，空闲等请求头 `15s` 自动回收、活跃传输放宽至 `60s`。
- `resolveSafeFile()` 严格限制 `canonicalFile` 位于 `/sdcard` 内，阻止路径穿越。
- `POST /api/v1/control/pc-hello?ip=<pc_ip>` — 热点自动发现握手（尊重 `manual_disconnect`）
- `GET /api/v1/fs/list?path=...` / `stat` / `file`（`512KB` 缓冲 HTTP Range 流式下载，PC 端大文件启用 8 路 4 MB 并发预取）
- `GET /api/v1/media/albums[?refresh=1]` — 通过 `MediaStore`（含 30s 内存缓存）返回手机真实本地相册清单（名称、相对路径、照片/视频数、字节数）
- `GET /api/v1/fs/walk?path=...` — 单次请求递归列出选定目录内所有常规文件（过滤隐藏文件、`.thumbnails`、`.pending-*`、`.trashed-*`、`*.tmp`/`*.part`/`*.crdownload`），供增量备份毫秒级差量比对
- `PUT /api/v1/fs/file?path=...` — 小文件（`< 4 MB`）1-RTT 写入 `.nearwave.part.*` 后原子重命名落盘并触发 `MediaScannerConnection.scanFile()`
- `PUT /api/v1/fs/chunk?path=...&offset=<n>` — 大文件（`>= 4 MB`）6 路 4 MB 并发分片无锁 `FileChannel.write(bb, pos)` 流式写入 `.nearwave.part.*`（严格背压，内存封顶 ~24 MB）
- `POST /api/v1/fs/commit?path=...&size=<total>` — 截断至精确大小、原子重命名落盘并触发相册媒体扫描
- `DELETE /api/v1/fs/part?path=...` — 上传取消或异常时清理残余 `.nearwave.part.*` 临时文件
- `POST /api/v1/fs/mkdir?path=...` — 创建目录
- `DELETE /api/v1/fs/file?path=...` — **禁用，固定返回 `403 Forbidden`**

---

## 5. PC 本地管理 API（仅 `127.0.0.1:48195`）

- `GET /api/events` — Server-Sent Events 实时推送流（`ready` / `state` / `clipboard` / `backup`）
- `GET /api/diagnostics` — 执行 PC 端 7 项并发网络与链路体检（物理网卡/网关、TUN/VPN 代理、Wi-Fi 协商速率、核心端口、Windows 防火墙、手机 mTLS RTT、`Z:\` 挂载引擎）
- `GET/POST /api/backup/config`、`GET /api/backup/albums[?refresh=1]`、`GET /api/backup/status`、`POST /api/backup/{start,cancel,open}` — 本地增量备份配置、目标盘符选择/打开、相册列表预热与启停控制
- `GET /api/status` — 连接状态、本机指纹、`pairCode`、`pairIP`、`pairURI`、挂载盘符、在线设备名
- `GET /api/wallpaper/peer` — 读取已缓存的手机壁纸缩略图
- `GET /api/pair/qr.png` — 动态生成配对二维码 PNG（`Cache-Control: no-store`）
- `POST /api/pair/refresh` — 刷新 6 位一次性配对码并重置失败计数
- `GET /api/devices` — 已配对设备列表（含实时在线状态、指纹与最后在线时间）
- `POST /api/devices/disconnect?id=...` — 主动断开（保留配对，发送 `disconnect` 控制帧 + 触发 `vfs/forget`）
- `POST /api/devices/revoke?id=...` — 一键吊销（删库 + 驱逐缓存 + 踢线 + 写审计日志）
- `GET /api/audit?limit=...` — 读取最近安全与连接审计日志（连接/断开/配对/锁定/证书拦截/吊销）
- `GET /api/clipboard`、`POST /api/clipboard/{copy,pin,delete,clear,reveal}`、`GET /api/clipboard/media`
- `POST /api/pause/toggle`、`POST /api/autostart/toggle`、`POST /api/mount/open`、`POST /api/quit`
