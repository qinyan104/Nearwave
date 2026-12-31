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
- [x] Core unit tests (`loopguard`, `filterPrivateGateways`, `isHiddenRemoteEntry`, `DELETE 403`, `DibToPNG`, `PruneDir`)

## Planned
- [ ] Reproducible throughput & latency benchmark suite
- [ ] GitHub Actions CI & signed Release packaging (Android APK + Windows portable zip)
- [ ] Optional Gradle wrapper (`gradlew`) for one-command Android builds
- [ ] Custom app branding & icon
- [ ] Screenshots & architecture diagram for README
