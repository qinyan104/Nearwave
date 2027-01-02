<p align="center">
  <img src="docs/nearwave-icon.png" width="112" alt="Nearwave Icon" />
</p>

# Nearwave（咫尺）

<p align="center">
  <b>简体中文</b> | <a href="README_EN.md">English</a>
</p>

<p align="center">
  <img src="https://img.shields.io/badge/License-MIT-blue.svg" alt="MIT License" />
  <img src="https://img.shields.io/badge/Platform-Windows%2011%20%7C%20Android%2010%2B-0A84FF.svg" alt="Platform" />
  <img src="https://img.shields.io/badge/Go-1.22%2B-00ADD8.svg" alt="Go" />
  <img src="https://img.shields.io/badge/UI-WinUI%203%20%7C%20MIUIX%200.9.5-5C2D91.svg" alt="UI" />
  <a href="https://github.com/qinyan104/Nearwave/actions"><img src="https://github.com/qinyan104/Nearwave/actions/workflows/ci.yml/badge.svg" alt="CI" /></a>
</p>

> **Windows 11 与 Android 局域网 / 热点无感协同工具** —— 基于 Go（`mTLS 1.3`）、原生 WinUI 3、WinFsp 与 Jetpack Compose（MIUIX / HyperOS 风格）。

## 界面预览

### Windows 11 原生托盘面板（WinUI 3 + DesktopAcrylicBackdrop）

| 剪贴板历史 & 图片预览 | `mTLS 1.3` 双向认证 & 设置 |
| :---: | :---: |
| <img src="docs/pc-clipboard.png" width="380" alt="PC 托盘剪贴板历史" /> | <img src="docs/pc-settings.png" width="380" alt="PC 托盘认证与设置" /> |

### `Z:\` 混合虚拟盘（WinFsp + rclone）

<p align="center">
  <img src="docs/z-drive.png" width="760" alt="Windows 资源管理器 Z 盘挂载" />
</p>

### Android 端（MIUIX `0.9.5` / HyperOS 风格）

| 电脑磁盘浏览（C:\ / D:\） | 无 Root 剪贴板同步 & 主题设置 |
| :---: | :---: |
| <img src="docs/android-files.png" width="270" alt="Android 电脑文件浏览" /> | <img src="docs/android-settings.png" width="270" alt="Android 设置页" /> |

## 为什么选择 Nearwave？（核心优势与差异化）

大多数局域网互传工具只解决了「发一个文件」或「发一段文字」，而 **Nearwave（咫尺）** 把 Windows 11 和 Android 往「像同一台设备」的方向做深：

1. **真·原生 `Z:\` 虚拟盘，不只是「上传 / 下载」**
   - 通过 WinFsp + rclone（`PutStream` 真流式直传）将手机存储直接挂载为 Windows 原生 `Z:\手机存储`：下载采用 **8 路 4 MB Range 并发预取**，上传采用 **6 路 4 MB 并发分片直传 + 原子落盘 + 手机相册自动扫描**，告别本地假进度条与内存暴涨，无线局域网双向实测约 **60~70 MB/s**；`Z:\最近拍摄`、`Z:\常用文件` 为本机混合缓存目录。
   - 直接在资源管理器里拖拽、看图、剪视频，不用在浏览器和下载目录之间反复倒腾。
2. **为剪贴板重度用户设计（不止同步纯文本）**
   - 同时支持文本、文件路径引用（`CF_HDROP`，零内存拷贝）以及截图/浏览器复制图片（`CF_DIB` 无损转 PNG 落盘）。
   - 自带 SQLite 历史、SHA-256 去重、搜索、置顶、失效/离线文件提示、LRU 自动清理（200 MB / 30 天）与 `3000 ms` 防回环守卫。
3. **兼容 Android 17+ 的无 Root 剪贴板方案（免 Root / 免 Shizuku / 不换输入法）**
   - **自动模式**：无障碍服务识别复制动作（点击 / Toast / 复制菜单消失 / 选中后操作），再拉起 0.05 秒透明 Activity 合法读取剪贴板；解锁与打开 App 时自动补采，内容不变不重复推送。
   - **手动模式**：桌面小组件、下拉快捷磁贴、系统分享菜单，100% 稳定兜底。
4. **零云端 + 最小权限安全设计**
   - 不是“局域网里谁都能连”的裸奔工具：强制 **`mTLS 1.3` 双向证书认证** + 6 位一次性配对码（5 分钟有效）+ **双端禁用远端文件删除（`DELETE` 固定返回 `403 Forbidden`）**，从协议层杜绝误删和未授权访问。
   - 自动跳过 `Z:\` 递归挂载，过滤隐藏目录与系统文件。
5. **相册与文件无损增量备份 + 网络一键体检**
   - **相册与文件增量备份（实测可达 90 MB/s）**：手机端通过 `MediaStore` 通用扫描全品牌真实本地相册，并内置可视化 `/sdcard/` 文件夹选择器（支持音乐、文档、下载等任意目录）；电脑端按原样目录树无损落盘并还原原始修改时间，增量比对采用「存在 + 字节大小 + 修改时间（≤ 2s）」，兼具防误删自愈与文档编辑更新感知；小文件 4 并发拉取、大视频（≥ 8 MB）走 4 MB `Range` 分片断点续传，传输前自动预检目标磁盘剩余空间；双端勾选与自动备份开关毫秒级双向同步。
   - **双端网络一键体检**：PC 端 7 项并发自检（私网网卡/网关、TUN/VPN 代理劫持、Wi-Fi 协商速率、核心端口、Windows 防火墙、手机 mTLS 链路 RTT、`Z:\` 挂载引擎），Android 端 5 项自检（Wi-Fi 频段、VPN 隧道、`:48191` 文件服务、电池保活与存储权限、电脑 `:48190` 握手 RTT），连不上或掉速时直接给出可执行排查建议。
6. **双端原生质感，告别“跨平台凑合感”**
   - Windows 端采用原生 **WinUI 3** 托盘面板（`DesktopAcrylicBackdrop` 亚克力背景、`SHGetFileInfoW` 原生文件图标、`DecodePixelHeight` 等比省内存预览），设备卡片内置 **360° 可拖拽 3D 手机模型**（离线 PBR 渲染 120 帧 + 屏幕 UV 通道动态贴合手机当前真实壁纸，零 WebView2 负担、静止 CPU 0%）。
   - Android 端采用 **MIUIX `0.9.5`**（`GlassTopAppBar` 渐进毛玻璃、`ThemeController` + Monet 动态取色、可选悬浮底栏）。
7. **坦诚边界**：当前专注于打磨 **Windows 11 + Android** 深度协同。如果你需要 macOS / iOS / Linux 跨平台互传，推荐搭配使用 LocalSend 或 KDE Connect。

## 与同类工具对比

| 维度 | **Nearwave（咫尺）** | KDE Connect | LocalSend | Windows 连接至手机 |
| :--- | :---: | :---: | :---: | :---: |
| Windows 原生 `Z:\` 虚拟盘（WinFsp + 混合缓存） | **✅ 原生挂载（~70 MB/s）** | ⚠️ 部分（SFTP） | ❌ | ❌ |
| 可搜索剪贴板历史 + 截图/文件引用 | **✅ SQLite + PNG + `CF_HDROP`** | ⚠️ 仅基础文本 | ❌ | ⚠️ 依赖云端/系统限制 |
| Android 17+ 后台无感剪贴板 | **✅ 无障碍 + 透明窗（免 Root / 免 Shizuku）** | ⚠️ 受系统限制 | ❌ | ⚠️ 限指定机型/系统 |
| 零云端 + 双向证书鉴权 | **✅ `mTLS 1.3` + 6 位配对码** | ⚠️ TLS | ⚠️ TLS（无配对） | ❌ 依赖微软云账号 |
| 防误删最小权限策略（禁用远端 `DELETE`） | **✅ 双端 `403 Forbidden`** | ❌ | — | — |
| 热点网关自动重连 + 静默单播发现 | **✅ 指数退避 + 仅应答已配对设备** | ⚠️ mDNS 广播 | ⚠️ 组播发现 | ❌ |
| 界面质感 | **WinUI 3 + MIUIX `0.9.5`** | Qt / Views | Flutter | 原生（偏重） |
| 跨平台（Linux / macOS / iOS） | 暂不支持（聚焦 Win + Android） | ✅ | ✅ | 仅 Win + Android/iOS |

## 快速开始

### 1. Android 端
1. 从 **Releases** 下载最新 `.apk` 安装（要求 Android 10+）。
2. 打开应用并授予 **通知权限**（用于前台同步服务保活与传输进度显示）。
3. 在 HyperOS 等对后台限制较严的系统上建议设置：
   - **省电策略**：无限制
   - **自启动**：开启
   - *（可选）* 打开应用内 **无障碍自动剪贴板** 开关，并授予「无障碍服务」与「悬浮窗 / 后台弹出界面」权限，即可开启无感同步；抓不到时解锁屏幕或打开应用会自动补采。

### 2. Windows 11 端
1. *（可选，如需 `Z:\` 手机存储盘）* 提前安装一次 [WinFsp](https://winfsp.dev/)。
2. 从 **Releases** 下载 Windows 压缩包（含 `PhoneSync.exe` + `phonesync.exe`），解压到任意目录。
3. 双击运行 **`PhoneSync.exe`**，右下角托盘会出现 **咫尺** 图标。
4. 点击托盘图标 → 设置 → 查看 **6 位一次性配对码**。

### 3. 首次配对
1. 确保手机与电脑处于同一 Wi-Fi 或手机热点下。
2. 在手机端填入电脑当前的局域网 IPv4 地址和 6 位配对码，点击配对。
3. 配对完成后双端通过双向证书自动记住彼此，后续无需重复配对。

## 架构设计

```mermaid
flowchart LR
    subgraph PC["Windows 11 PC"]
        UI["WinUI 3 Tray Popover<br/>(DesktopAcrylic · Native Icons)"]
        GO["Go Headless Daemon<br/>(mTLS 1.3 · SQLite · LoopGuard)"]
        CLIP["Win32 Clipboard Watcher<br/>(Text · CF_HDROP · CF_DIB PNG)"]
        DAV["WinFsp + rclone<br/>(Z:\\ Virtual Drive)"]
        UI <-->|"127.0.0.1:48195 HTTP"| GO
        CLIP --> GO
        GO <-->|"127.0.0.1:48192 WebDAV"| DAV
    end

    subgraph Phone["Android 10+ (HyperOS / MIUIX 0.9.5)"]
        APP["Compose Client<br/>(GlassTopAppBar · Monet)"]
        SVC["Foreground Service<br/>(PhoneSyncService)"]
        FS["Local File Server<br/>(/sdcard · DELETE 403)"]
        A11Y["Accessibility + Transparent Activity<br/>(Zero Root · Zero Shizuku)"]
        A11Y -.->|"silent FocusRead"| SVC
        APP <--> SVC
        SVC <--> FS
    end

    GO <-->|"mTLS 1.3 (PC :48190 / Android :48191)<br/>TLS Pair :48193 · UDP :48194 Unicast"| SVC
```

```text
├── pc/             # Go 无头守护进程（mTLS 1.3、SQLite、Win32 剪贴板、混合 WebDAV、UDP 发现）
├── pc-winui/       # Windows 11 原生 WinUI 3 托盘壳（通过 127.0.0.1:48195 与 pc/ 通信）
├── android/        # Kotlin + Jetpack Compose（MIUIX 0.9.5）客户端 + 无 Root 无障碍剪贴板同步
├── docs/           # 图标、设计决策文档（DESIGN.md）与演示图资源
└── PROTOCOL.md     # 通信协议说明
```

> 想了解项目初衷、为什么这么设计、以及明确不做什么，请阅读 [设计理念与架构决策（DESIGN.md）](docs/DESIGN.md)。

## 从源码构建

### PC Go 后端（Go 1.22+）
```powershell
cd pc
go test ./...
go build -ldflags="-H=windowsgui" -o phonesync.exe ./cmd/phonesync
```

### Windows WinUI 3 托盘（.NET 8 SDK）
```powershell
dotnet build pc-winui/PhoneSync.csproj -c Release -r win-x64
```

### Android 客户端（JDK 21 / Gradle 9.8.0 / Android SDK 37.2）
```powershell
cd android
.\gradlew.bat assembleDebug   # Linux/macOS: ./gradlew assembleDebug
```

## 基准测试（可复现）

在 `AMD Ryzen 7 6800H` / Windows 11 上运行 `.\scripts\bench.ps1` 的实测结果（剪贴板核心热路径）：

| 基准项 | 耗时 | 吞吐 / 内存分配 |
| :--- | ---: | :--- |
| `ContentHash_1KB`（SHA-256 去重） | `1.20 µs/op` | `950 MB/s` · `160 B/op` · `3 allocs` |
| `ContentHash_1MB`（SHA-256 去重） | `0.76 ms/op` | `1.37 GB/s` · `160 B/op` · `3 allocs` |
| `EchoGuard_MarkAndCheck`（防回环） | `3.61 µs/op` | **`0 B/op` · `0 allocs`** |
| `DibToPNG_1080p`（全屏截图无损转 PNG） | `149 ms/op` | `55.8 MB/s` · `30 allocs` |
| `FsFileDownload_16MB`（HTTP Range 文件流） | `131 ms/op` | `128 MB/s` · `60.6 KB/op` |

```powershell
.\scripts\bench.ps1
```

## Star History

<a href="https://star-history.com/#qinyan104/Nearwave&Date">
  <picture>
    <source media="(prefers-color-scheme: dark)" srcset="https://api.star-history.com/svg?repos=qinyan104/Nearwave&type=Date&theme=dark" />
    <source media="(prefers-color-scheme: light)" srcset="https://api.star-history.com/svg?repos=qinyan104/Nearwave&type=Date" />
    <img alt="Star History Chart" src="https://api.star-history.com/svg?repos=qinyan104/Nearwave&type=Date" />
  </picture>
</a>

## 开源协议

[MIT](LICENSE)
