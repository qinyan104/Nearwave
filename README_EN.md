<p align="center">
  <img src="docs/nearwave-icon.png" width="112" alt="Nearwave Icon" />
</p>

# Nearwave (咫尺)

<p align="center">
  <a href="README.md">简体中文</a> | <b>English</b>
</p>

> **LAN / Hotspot Cross-Device Sync between Windows 11 and Android** — built with Go (`mTLS 1.3`), native WinUI 3, WinFsp, and Jetpack Compose (MIUIX / HyperOS style).

<!-- Screenshots coming soon
![PC Tray Popover](docs/pc-popover.png)
![Android Home](docs/android-home.png)
-->

## Features

- **Zero-cloud, end-to-end encrypted (`mTLS 1.3`)**: ECDSA P-256 device certificates exchanged once via a 6-digit pairing code (5-minute TTL).
- **Rich Cross-Device Clipboard**:
  - Syncs text, file references (`CF_HDROP`, zero RAM overhead), and raw screenshots / browser-copied images (`CF_DIB` → PNG).
  - SQLite history with SHA-256 deduplication, search, pinning, offline/moved file detection, and automatic LRU cache pruning.
  - Loop-guard protection prevents ping-pong echoing when copying across devices.
- **Android 17+ Friendly Clipboard Modes**:
  - **Standard Mode (no root/Xposed)**: Home screen widgets, Quick Settings tile, and system Share Sheet.
  - **Optional LSPosed Mode**: Read-only background clipboard broadcast without requiring root permissions, toggleable instantly in Settings.
- **Bidirectional File Access & Virtual `Z:\` Drive**:
  - Mounts your phone storage as `Z:\手机存储` on Windows via WinFsp + rclone (~70 MB/s sustained on local Wi-Fi).
  - Browse, upload, download, and create folders on PC drives from Android.
  - **Safety by design**: Remote file deletion (`DELETE`) is intentionally disabled (`403 Forbidden`) on both ends.
- **Smart Local Discovery**:
  - Hotspot gateway auto-reconnect with exponential backoff.
  - Quiet on-demand UDP `:48194` discovery for home Wi-Fi (replies unicast only to paired device IDs).
- **Native Look & Feel**:
  - **Windows**: Native WinUI 3 tray popover with `DesktopAcrylicBackdrop`, native Explorer file icons (`SHGetFileInfoW`), and aspect-preserving image thumbnails (`DecodePixelHeight`).
  - **Android**: Built with MIUIX `0.9.5` (`GlassTopAppBar` progressive blur, `ThemeController` + Monet dynamic color, optional `FloatingNavigationBar`).

## Quick Start

1. **Android**: Install the APK from **Releases**, grant Notifications, and optionally configure Battery (`No restrictions`), Autostart, and the read-only LSPosed hook (`android`).
2. **Windows 11**: *(Optional)* Install [WinFsp](https://winfsp.dev/) for `Z:\` drive mounting. Extract the Windows release zip and run `PhoneSync.exe`.
3. **Pair**: On the same Wi-Fi / hotspot, enter your PC's LAN IPv4 and the 6-digit code shown in the tray popover settings.

## Architecture

```text
├── pc/             # Headless Go daemon (mTLS 1.3, SQLite, Win32 clipboard, hybrid WebDAV, UDP discovery)
├── pc-winui/       # Native Windows 11 WinUI 3 tray popover (communicates with pc/ over 127.0.0.1:48195)
├── android/        # Kotlin + Jetpack Compose (MIUIX 0.9.5) client + optional LSPosed hook
├── docs/           # Icon & README assets
└── PROTOCOL.md     # Wire protocol specification
```

## License

[MIT](LICENSE)
