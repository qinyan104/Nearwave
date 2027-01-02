# Roadmap

## Done
- [x] Go headless daemon with `mTLS 1.3` mutual authentication and ECDSA P-256 device identity
- [x] SQLite clipboard history (SHA-256 dedup, search, pin, clear unpinned)
- [x] Windows 11 native WinUI 3 tray popover (`DesktopAcrylicBackdrop`, Fluent 2 cards)
- [x] Windows `CF_UNICODETEXT`, `CF_HDROP` file refs (up to 10/copy), and `CF_DIB` screenshot capture (lossless PNG + 200 MB / 30d LRU)
- [x] Android Compose client built with MIUIX `0.9.5` (ThemeController, Monet dynamic color, GlassTopAppBar progressive blur, FloatingNavigationBar)
- [x] Optional read-only LSPosed clipboard sync (no root grant required, instant toggle) + standard Widget / Tile / Share Sheet fallback
- [x] Live hybrid `Z:\` mount via WinFsp + rclone (`Z:\最近拍摄`, `Z:\常用文件`, `Z:\手机存储`), ~70 MB/s LAN wireless transfer
- [x] Least-privilege security: remote file `DELETE` disabled (`403 Forbidden`) on both ends
- [x] Offline/moved file availability status + thumbnail fallback & LRU pruning
- [x] Core unit tests (`loopguard`, `filterPrivateGateways`, `isHiddenRemoteEntry`, `DELETE 403`, `DibToPNG`, `PruneDir`, `pair_uri`, `security_hardening`, `transfer_bench`, `upload_resume`)
- [x] Custom app branding & icon (`docs/nearwave-icon.png`)
- [x] README screenshots, comparison table, Mermaid architecture diagram & Star History chart
- [x] GitHub Actions CI (`.github/workflows/ci.yml`) & strict dual-platform Release workflow (`v0.2.3`)
- [x] Gradle wrapper (`gradlew` / `gradlew.bat`) & optional release signing config
- [x] Reproducible benchmark suite (`scripts/bench.ps1`: clipboard hot-path + 16 MB Range download)
- [x] QR code pairing (`nearwave://pair?...`, virtual adapter filter, Go `/api/pair/qr.png`, WinUI 3 QR card, Android one-tap offline ZXing scanner)
- [x] Security hardening (5-attempt pair lockout, QR `fp` MITM check, PC protected paths, TLS fingerprint cache, quick-drop auto-rename, bounded Android thread pool)
- [x] Paired devices management, one-click revoke & symmetric manual disconnect (RFC 6455 close `1000` + `manual_disconnect`)
- [x] Bidirectional resumable file transfers (download `.part` + `Range`, upload `upload-status` + `offset/total` + `409 Conflict`)
- [x] Redesigned Android HomeScreen (4-state card, direct reconnect with silent UDP fallback, decluttered SettingsScreen)
- [x] Architecture & design review summary (`docs/ARCHITECTURE.md`)
- [x] Release signing configured (keystore generated locally, 4 GitHub Secrets set, `assembleRelease` verified signed)
- [x] Connection lifecycle log (`Conn` tag) + in-app 连接记录 dialog in Settings
- [x] Zero-root clipboard detection hardened: 4 app-agnostic triggers (click / Toast / copy-menu dismissal / post-selection), generic Toast rule instead of a vendor word list, unlock + app-open catch-up, SHA-256 silent-read dedup; verified on WeChat / QQ / MIUI SMS
- [x] 360° interactive 3D phone showcase in WinUI 3 device card (120 pre-rendered PBR frames, zero-WebView2 lazy load, live peer wallpaper UV compositing)
- [x] True streaming `Z:\` upload pipeline (`rclone --webdav-vendor rclone --vfs-cache-mode off`, 6-stream 4 MB parallel chunked upload, atomic `.nearwave.part` commit + Android MediaScanner refresh, `SynchronousQueue` thread-pool starvation & idle-timeout hardening)

## Next
- [ ] Real-world daily dogfooding on HyperOS + Windows 11 (collect real friction & bugs before adding new features)
- [ ] Refresh README Android screenshots to match the `v0.2.3` redesigned HomeScreen & QR pairing card
- [ ] Optional notification mirror / OTP code quick-copy (evaluate after dogfooding)
