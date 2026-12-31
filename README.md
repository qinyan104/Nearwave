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

<!-- 截图占位，后续补充脱敏截图
![PC 托盘面板](docs/pc-popover.png)
![Android 首页](docs/android-home.png)
-->

## 核心特性

- **零云端、端到端双向加密（`mTLS 1.3`）**：通过一次性 6 位配对码（5 分钟有效）交换 ECDSA P-256 设备证书，绑定后长期自动互信。
- **丰富的跨端剪贴板**：
  - 支持文本、文件路径引用（`CF_HDROP`，零内存拷贝）以及截图/浏览器复制图片（`CF_DIB` 无损转 PNG 落盘）。
  - SQLite 历史记录，支持 SHA-256 去重、搜索、置顶、失效/离线文件提示以及自动 LRU 缓存清理。
  - 防回环守卫（Loop Guard），避免双端复制来回弹乒乓球。
- **兼容 Android 17+ 的双模式剪贴板**：
  - **标准模式（免 Root / 免 Xposed）**：桌面小组件、下拉快捷磁贴、系统分享菜单。
  - **可选 LSPosed 模式**：只读后台剪贴板广播，**无需授予 Root 权限**，可在设置页即时暂停/开启。
- **双向文件浏览与 `Z:\` 虚拟盘挂载**：
  - 通过 WinFsp + rclone 将手机存储挂载为 Windows 原生 `Z:\手机存储`（无线局域网实测约 **70 MB/s**）；`Z:\最近拍摄`、`Z:\常用文件` 为本机混合缓存目录。
  - 手机端可浏览、上传、下载电脑磁盘及新建文件夹。
  - **最小权限安全策略**：双端均已禁用远端文件删除（`403 Forbidden`），防止误删。
- **智能局域网发现**：
  - 手机热点下自动探测默认网关并带指数退避重连。
  - 家里 Wi-Fi 环境下支持按需 UDP `:48194` 发现（PC 仅向已配对设备单播应答，静默不广播骚扰）。
- **双端原生质感**：
  - **Windows 端**：原生 WinUI 3 托盘面板（`DesktopAcrylicBackdrop` 亚克力背景、原生资源管理器文件图标 `SHGetFileInfoW`、等比完整图片预览 + `DecodePixelHeight` 省内存）。
  - **Android 端**：基于 **MIUIX `0.9.5`**（`GlassTopAppBar` 渐进毛玻璃、`ThemeController` + Monet 动态取色、可选悬浮底栏）。

## 与同类工具对比

| 特性 | **Nearwave（咫尺）** | KDE Connect | LocalSend |
| :--- | :---: | :---: | :---: |
| Windows 原生 `Z:\` 虚拟盘挂载（WinFsp） | ✅ | 部分（SFTP） | ❌ |
| 可搜索剪贴板历史 + 截图/文件引用 | ✅ | 基础文本 | ❌ |
| Android 17 后台无感剪贴板（LSPosed 只读） | ✅（可选） | 受限 | ❌ |
| `mTLS 1.3` + 6 位配对 + 双端禁用远端删除 | ✅ | TLS | TLS（无配对） |
| 原生 WinUI 3 + HyperOS/MIUIX 界面 | ✅ | Qt / Views | Flutter |
| 跨平台（Linux / macOS / iOS） | 暂不支持（Win + Android） | ✅ | ✅ |

## 快速开始

### 1. Android 端
1. 从 **Releases** 下载最新 `.apk` 安装（要求 Android 10+）。
2. 打开应用并授予 **通知权限**（用于前台同步服务保活与传输进度显示）。
3. 在 HyperOS 等对后台限制较严的系统上建议设置：
   - **省电策略**：无限制
   - **自启动**：开启
   - *（可选）* 在 **LSPosed** 中勾选本模块，作用域仅选择 `系统框架 (android)`，即可开启后台无感同步。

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
        LSP["Optional LSPosed Hook<br/>(Read-only · No Root)"]
        LSP -.->|"Broadcast"| SVC
        APP <--> SVC
        SVC <--> FS
    end

    GO <-->|"mTLS 1.3 (:48191 / :48193 Pair)<br/>UDP :48194 Unicast Discovery"| SVC
```

```text
├── pc/             # Go 无头守护进程（mTLS 1.3、SQLite、Win32 剪贴板、混合 WebDAV、UDP 发现）
├── pc-winui/       # Windows 11 原生 WinUI 3 托盘壳（通过 127.0.0.1:48195 与 pc/ 通信）
├── android/        # Kotlin + Jetpack Compose（MIUIX 0.9.5）客户端 + 可选 LSPosed 模块
├── docs/           # 图标与 README 演示图资源
└── PROTOCOL.md     # 通信协议说明
```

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
gradle assembleDebug
```

## 开源协议

[MIT](LICENSE)
