# Nearwave（咫尺）通信与安全协议约定（v0.2.3）

本文档记录 **Windows PC（Go + WinUI 3）** 与 **Android（Kotlin + MIUIX + 可选 LSPosed）** 之间当前实际运行的端口、安全、剪贴板、配对与文件接口约定。

---

## 1. 端口与基础常量

| 项 | 值 | 说明 |
| :--- | :--- | :--- |
| 控制/同步端口（PC） | `48190` | mTLS 1.3：WebSocket 剪贴板通道、远程剪贴板/磁盘/续传 API |
| 文件/控制端口（Android） | `48191` | mTLS 1.3：手机存储 API（256KB Range 流式读写）、热点 `pc-hello` 握手入口 |
| PC 本地 WebDAV 端口 | `48192` | 仅监听 `127.0.0.1`，供 WinFsp + rclone 挂载 `Z:` |
| 首次配对端口（PC） | `48193` | TLS 1.3：`POST /api/v1/pair`（6 位一次性配对码） |
| 局域网发现端口（UDP） | `48194` | 按需静默单播发现（PC 仅向已配对设备 ID 应答） |
| PC 本地管理 API | `127.0.0.1:48195` | 供 `pc-winui` 托盘面板读取状态、二维码、设备管理与退出 |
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

### 2.3 断开 vs 吊销（三态连接模型）
- **断开（保留配对）**：
  - PC 端发送标准 RFC 6455 关闭帧 `1000`（保留 `trusted_devices` 与 TLS 指纹缓存）。
  - Android 端收到 `code == 1000` 或用户手动点「断开」（持久化 `manual_disconnect = true`）后，**立即停止自动重连**；切网回调与热点 `pc-hello` 均尊重该标志，不再偷偷拉起连接。
- **吊销（删除信任）**：
  - PC 端从 SQLite 删除设备、驱逐内存指纹缓存、强制关闭该设备 WebSocket 并写 `device_revoke` 审计日志。
  - Android 端收到证书拒绝异常（`SSLHandshakeException` / 证书类 `SSLException`）时**立即停止重连**；Android 首页「已配对设备 → 吊销」带二次确认，清空本地 `pc.crt.pem` 与 `pc_ip`。

### 2.4 异常断线重连
- **PC 热点探测**：离线时探测私有默认网关，向 `https://<gateway>:48191/api/v1/control/pc-hello?ip=<pc_ip>` 发送 mTLS 通知；指数退避 `8s → 16s → 32s → 64s`，连续失败 `4` 次静默。
- **Android 立即重连**：点「立即重连」瞬间直连上次已知 IP，同时后台静默跑 UDP `:48194` 发现；仅当检测到 DHCP 新 IP 时无感切换。

---

## 3. 剪贴板同步（WebSocket over mTLS）

- 连接地址：`wss://<pc_ip>:48190/ws/v1/sync`
- 支持单条事件 `clipboard` 及批量去重同步 `clipboard_batch` / `clipboard_batch_ack`。
- **Echo Guard 防回环**：写入系统剪贴板前登记 `(sha256, now + 3000ms)`，窗口期内忽略同哈希回推。
- **Android 监听分层**：
  - 标准模式（默认）：小组件 / 下拉磁贴 / 系统分享；
  - LSPosed 模式（可选）：在 `system_server` `ClipboardService.setPrimaryClipInternalLocked` 内仅读取纯内存 `item.text`，通过单线程异步发送广播，App 设置页即时启停，无需授予 KSU Root 权限。

---

## 4. 双向文件接口与断点续传（最小权限）

### 4.1 手机 → 电脑（PC `48190`, mTLS 1.3）
- `GET /api/v1/clipboard?q=&source=&limit=` — 读取 PC SQLite 剪贴板历史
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
- **敏感路径保护**：禁止远端读写 Nearwave/PhoneSync 目录下的 `key.pem`、`cert.pem`、`config.json`、`*.db` / `*.db-wal` / `*.db-shm`（固定 `403 Forbidden`）。

### 4.2 电脑 → 手机（Android `48191`, mTLS 1.3）
- 线程池为有界 `ThreadPoolExecutor(4, 24, 30s, queue=128, CallerRunsPolicy)`，避免并发缩略图压垮内存。
- `resolveSafeFile()` 严格限制 `canonicalFile` 位于 `/sdcard` 内，阻止路径穿越。
- `POST /api/v1/control/pc-hello?ip=<pc_ip>` — 热点自动发现握手（尊重 `manual_disconnect`）
- `GET /api/v1/fs/list?path=...` / `stat` / `file`（`256KB` 缓冲 HTTP Range 流式下载）/ `PUT file` / `POST mkdir`
- `DELETE /api/v1/fs/file?path=...` — **禁用，固定返回 `403 Forbidden`**

---

## 5. PC 本地管理 API（仅 `127.0.0.1:48195`）

- `GET /api/status` — 状态、指纹、`pairCode`、`pairIP`、`pairURI`、挂载状态、在线设备
- `GET /api/pair/qr.png` — 动态生成配对二维码 PNG（`Cache-Control: no-store`）
- `POST /api/pair/refresh` — 刷新 6 位一次性配对码并重置失败计数
- `GET /api/devices` — 已配对设备列表（含在线状态）
- `POST /api/devices/disconnect?id=...` — 主动断开（保留配对）
- `POST /api/devices/revoke?id=...` — 一键吊销（删库 + 驱逐缓存 + 踢线）
- `GET /api/clipboard`、`POST /api/clipboard/{copy,pin,delete,clear,reveal}`、`GET /api/clipboard/media`
- `POST /api/pause/toggle`、`POST /api/autostart/toggle`、`POST /api/mount/open`、`POST /api/quit`
