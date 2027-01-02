<p align="center">
  <img src="docs/nearwave-icon.png" width="112" alt="Nearwave Icon" />
</p>

# Nearwave (咫尺)

<p align="center">
  <a href="README.md">简体中文</a> | <b>English</b>
</p>

<p align="center">
  <img src="https://img.shields.io/badge/License-MIT-blue.svg" alt="MIT License" />
  <img src="https://img.shields.io/badge/Platform-Windows%2011%20%7C%20Android%2010%2B-0A84FF.svg" alt="Platform" />
  <img src="https://img.shields.io/badge/Go-1.22%2B-00ADD8.svg" alt="Go" />
  <img src="https://img.shields.io/badge/UI-WinUI%203%20%7C%20MIUIX%200.9.5-5C2D91.svg" alt="UI" />
  <a href="https://github.com/qinyan104/Nearwave/actions"><img src="https://github.com/qinyan104/Nearwave/actions/workflows/ci.yml/badge.svg" alt="CI" /></a>
</p>

> **LAN / Hotspot Cross-Device Sync between Windows 11 and Android** — built with Go (`mTLS 1.3`), native WinUI 3, WinFsp, and Jetpack Compose (MIUIX / HyperOS style).

## Screenshots

### Windows 11 Native Tray Popover (WinUI 3 + DesktopAcrylicBackdrop)

| Clipboard History & Image Preview | `mTLS 1.3` Mutual Auth & Settings |
| :---: | :---: |
| <img src="docs/pc-clipboard.png" width="380" alt="PC Tray Clipboard History" /> | <img src="docs/pc-settings.png" width="380" alt="PC Tray mTLS Settings" /> |

### Hybrid `Z:\` Virtual Drive (WinFsp + rclone)

<p align="center">
  <img src="docs/z-drive.png" width="760" alt="Windows Explorer Z Drive Mount" />
</p>

### Android Client (MIUIX `0.9.5` / HyperOS Style)

| Browse PC Drives (C:\ / D:\) | Root-free Clipboard Sync & Theme Settings |
| :---: | :---: |
| <img src="docs/android-files.png" width="270" alt="Android PC Files Browser" /> | <img src="docs/android-settings.png" width="270" alt="Android Settings" /> |

## Why Nearwave? (Key Differentiators)

Most LAN transfer tools stop at "send a file" or "send a snippet." **Nearwave** focuses deeply on making Windows 11 and Android feel like one cohesive workspace:

1. **Native `Z:\` Virtual Drive, not just upload/download** — Mounts phone storage directly into Windows Explorer via WinFsp + rclone streaming (`PutStream` with no fake SSD-cache progress): 8-stream 4 MB Range prefetch for downloads and 6-stream 4 MB parallel chunked uploads with atomic commit & Android MediaScanner refresh (~**60–70 MB/s** bidirectional on local Wi-Fi), alongside hybrid cache folders (`Z:\最近拍摄`, `Z:\常用文件`).
2. **Power-user Clipboard Sync** — Handles text, file references (`CF_HDROP`, zero RAM copy), and raw screenshots / browser-copied images (`CF_DIB` → lossless PNG) with SQLite history, SHA-256 dedup, search, pinning, offline file indicators, LRU pruning (200 MB / 30d), and a `3000 ms` loop guard.
3. **Android 17+ Clipboard Sync without Root** — No root, no Shizuku, no custom keyboard. An Accessibility service detects the copy action (tap / Toast / copy-menu dismissal / post-selection interaction) and a 0.05 s transparent Activity takes focus just long enough to read the clipboard legally. Missed copies are caught up on unlock or when the app opens. Widgets, Quick Settings tile and Share Sheet stay as a 100% reliable manual fallback.
4. **Zero-Cloud & Least-Privilege Security** — Enforces **`mTLS 1.3` mutual certificate auth** with a 6-digit pairing code (5-min TTL) and **disables remote file deletion (`DELETE` → `403 Forbidden`)** on both ends to prevent accidental data loss.
5. **Lossless Incremental Album & Folder Backup + One-Click Network Diagnostics** — Discovers real Android albums via `MediaStore` plus an in-app visual `/sdcard/` folder picker (photos, videos, music, documents, downloads). Mirrors the exact phone directory tree onto PC with preserved timestamps, `size + mtime (≤ 2s)` incremental diffing (auto-heals accidental PC deletions and catches edited docs), 4-worker small-file concurrency + 4 MB `Range` resumable large-video transfers (~**90 MB/s** direct over Wi-Fi 6), pre-flight disk free-space check, and instant bidirectional config sync. Built-in PC (7-item) & Android (5-item) one-click diagnostics pinpoint TUN/VPN hijacking, 2.4 GHz links, firewall rules, battery restrictions, and mTLS RTT.
6. **Native Look & Feel** — WinUI 3 acrylic tray popover on Windows (`SHGetFileInfoW` icons, aspect-preserving previews, and a zero-WebView2 120-frame 360° interactive 3D phone model with live peer wallpaper UV compositing) and MIUIX `0.9.5` on Android (`GlassTopAppBar`, Monet dynamic color, optional floating navigation bar).
7. **Honest Scope** — Purpose-built for **Windows 11 + Android**. If you need macOS / iOS / Linux support, pair with LocalSend or KDE Connect.

## Comparison

| Feature | **Nearwave (咫尺)** | KDE Connect | LocalSend | Windows Phone Link |
| :--- | :---: | :---: | :---: | :---: |
| Native Windows `Z:\` Drive (WinFsp) | **✅ (~70 MB/s)** | ⚠️ Partial (SFTP) | ❌ | ❌ |
| Searchable Clipboard History + Images/Files | **✅ SQLite + PNG + `CF_HDROP`** | ⚠️ Text only | ❌ | ⚠️ Cloud/OS limited |
| Android 17+ Background Clipboard | **✅ Accessibility + transparent Activity (no root)** | ⚠️ Restricted | ❌ | ⚠️ Device limited |
| Zero-Cloud Mutual Auth | **✅ `mTLS 1.3` + 6-digit code** | ⚠️ TLS | ⚠️ TLS (no pairing) | ❌ Microsoft Account |
| Least-Privilege (Remote `DELETE` Disabled) | **✅ Both ends `403 Forbidden`** | ❌ | — | — |
| Hotspot Auto-Reconnect & Quiet Discovery | **✅ Backoff + Unicast only** | ⚠️ mDNS broadcast | ⚠️ Multicast | ❌ |
| Cross-Platform (Linux / macOS / iOS) | Win + Android focused | ✅ | ✅ | Win + Android/iOS |

## Quick Start

1. **Android**: Install the APK from **Releases**, grant Notifications, and optionally configure Battery (`No restrictions`), Autostart, plus the Accessibility service and overlay / background-popup permissions for automatic clipboard sync.
2. **Windows 11**: *(Optional)* Install [WinFsp](https://winfsp.dev/) for `Z:\` drive mounting. Extract the Windows release zip and run `PhoneSync.exe`.
3. **Pair**: On the same Wi-Fi / hotspot, enter your PC's LAN IPv4 and the 6-digit code shown in the tray popover settings.

## Architecture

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
├── pc/             # Headless Go daemon (mTLS 1.3, SQLite, Win32 clipboard, hybrid WebDAV, UDP discovery)
├── pc-winui/       # Native Windows 11 WinUI 3 tray popover (communicates with pc/ over 127.0.0.1:48195)
├── android/        # Kotlin + Jetpack Compose (MIUIX 0.9.5) client + root-free accessibility clipboard sync
├── docs/           # Icon, design rationale (DESIGN.md), and README assets
└── PROTOCOL.md     # Wire protocol specification
```

> For design rationale, trade-offs, and explicit non-goals, see [docs/DESIGN.md](docs/DESIGN.md) (Chinese).

## Star History

<a href="https://star-history.com/#qinyan104/Nearwave&Date">
  <picture>
    <source media="(prefers-color-scheme: dark)" srcset="https://api.star-history.com/svg?repos=qinyan104/Nearwave&type=Date&theme=dark" />
    <source media="(prefers-color-scheme: light)" srcset="https://api.star-history.com/svg?repos=qinyan104/Nearwave&type=Date" />
    <img alt="Star History Chart" src="https://api.star-history.com/svg?repos=qinyan104/Nearwave&type=Date" />
  </picture>
</a>

## License

[MIT](LICENSE)
