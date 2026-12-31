# PhoneSync 通信与安全协议约定（v0.2）

本文档记录 **Windows PC（Go + WinUI 3）** 与 **Android（Kotlin + 可选 LSPosed）** 之间当前实际运行的端口、安全、剪贴板与文件接口约定。

---

## 1. 端口与基础常量

| 项 | 值 | 说明 |
| :--- | :--- | :--- |
| 控制/同步端口（PC） | `48190` | mTLS 1.3：WebSocket 剪贴板通道、远程剪贴板/磁盘 API |
| 文件/控制端口（Android） | `48191` | mTLS 1.3：手机存储 API（Range 流式读写）、热点 `pc-hello` 握手入口 |
| PC 本地 WebDAV 端口 | `48192` | 仅监听 `127.0.0.1`，供 WinFsp + rclone / WebClient 挂载 `Z:` |
| 首次配对端口（PC） | `48193` | TLS 1.3：`POST /api/v1/pair`（6 位一次性配对码） |
| PC 本地管理 API | `127.0.0.1:48195` | 供 `pc-winui` 托盘面板读取状态、历史与控制退出 |
| 默认挂载盘符 | `Z:` | 远程列盘自动跳过 `Z:` 防止递归挂载 |
| 剪贴板单条上限 | `10 MB` | 超大内容不走长连接通道 |
| 防回环抑制窗口 | `3000 ms` | 写入本地剪贴板后忽略同 SHA-256 回推 |

---

## 2. 首次配对与 mTLS 1.3 鉴权

### 2.1 首次配对（TOFU 指纹钉扎）
- 双端各自生成 **ECDSA P-256** 自签名设备证书，计算 DER `SHA-256` 十六进制指纹。
- PC 生成 6 位一次性配对码（默认 5 分钟有效）。
- 配对接口：`POST https://<pc_ip>:48193/api/v1/pair`
  - 校验通过后，双方将对方证书持久化至本地信任库（PC：SQLite `trusted_devices`；Android：私有证书文件）。

### 2.2 日常连接与退避重连
- 所有日常端口（`48190` / `48191`）强制 **mTLS 1.3（`RequireAndVerifyClientCert`）**，未配对设备在 TLS 握手阶段直接拒绝。
- **热点自动重连**：
  - PC 离线时以隐藏窗口（`HideWindow: true` + `CREATE_NO_WINDOW`）查询 IPv4 默认网关，仅探测私有局域网网关（`192.168.x` / `172.16-31.x` / `10.x`）。
  - 向 `https://<gateway>:48191/api/v1/control/pc-hello?ip=<pc_local_ip>` 发送 mTLS 通知。
  - 失败按 `8s → 16s → 32s → 64s` 指数退避，同一网关连续失败 `4` 次后静默，直到默认网关变化再重置。
- **Android 断线重连**：
  - WebSocket 按 `2s → 4s → ... → 60s` 退避，连续失败 `6` 次后暂停，等待切网、手动连接或 `pc-hello` 恢复。
  - `isOnline` 状态严格绑定 WebSocket `onOpen` / `onFailure` / `onClosed` 回调，不再通过状态文案猜测。

---

## 3. 剪贴板同步（WebSocket over mTLS）

- 连接地址：`wss://<pc_ip>:48190/ws/v1/sync`
- 支持单条事件 `clipboard` 及批量去重同步 `clipboard_batch` / `clipboard_batch_ack`。
- **Echo Guard 防回环**：写入系统剪贴板前登记 `(sha256, now + 3000ms)`，窗口期内忽略同哈希回推。
- **Android 监听分层**：
  - 标准模式（默认）：小组件 / 下拉磁贴 / 系统分享；
  - LSPosed 模式（可选）：在 `system_server` `ClipboardService.setPrimaryClipInternalLocked` 内仅读取纯内存 `item.text`，通过后台单线程异步发送广播，App 层提供即时开关，无需授予 KSU Root 权限。

---

## 4. 双向文件接口（最小权限，禁用远端删除）

### 4.1 手机 → 电脑（PC `48190`, mTLS 1.3）
- `GET /api/v1/clipboard?q=&source=&limit=` — 读取 PC SQLite 剪贴板历史
- `GET /api/v1/fs/drives` — 列出电脑盘符（自动跳过 `Z:`）
- `GET /api/v1/fs/list?path=...` — 目录列表（自动过滤 `.` / `$` 前缀与常见 Windows 系统文件）
- `GET /api/v1/fs/file?path=...` — HTTP Range 下载
- `PUT /api/v1/fs/file?path=...` — 原子临时文件写入上传
- `POST /api/v1/fs/mkdir` — 创建目录
- `DELETE /api/v1/fs/entry` — **禁用，固定返回 `403 Forbidden`**

### 4.2 电脑 → 手机（Android `48191`, mTLS 1.3）
- `POST /api/v1/control/pc-hello?ip=<pc_ip>` — 热点自动发现握手
- `GET /api/v1/fs/list?path=...` — 手机目录列表（自动过滤 `.` 前缀隐藏项）
- `GET /api/v1/fs/stat?path=...` — 节点元数据
- `GET /api/v1/fs/file?path=...` — `256KB` 缓冲 HTTP Range 流式下载
- `PUT /api/v1/fs/file?path=...` — 上传写入
- `POST /api/v1/fs/mkdir?path=...` — 创建目录
- `DELETE /api/v1/fs/file?path=...` — **禁用，固定返回 `403 Forbidden`**
- 保留 `/api/v1/files/list` 与 `/api/v1/files/blob` 供热数据 `Z:\最近拍摄\` 使用。
