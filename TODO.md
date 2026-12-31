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
- [x] Custom app branding & icon (`docs/nearwave-icon.png`)
- [x] README screenshots, comparison table, Mermaid architecture diagram & Star History chart
- [x] GitHub Actions CI (`.github/workflows/ci.yml`)
- [x] Tag-triggered Release workflow (`.github/workflows/release.yml`: Windows portable zip + optional Android debug APK)
- [x] Gradle wrapper (`gradlew` / `gradlew.bat`) for one-command Android builds
- [x] Reproducible PC clipboard hot-path benchmark suite (`scripts/bench.ps1`, `pc/internal/clipboard/bench_test.go`)
- [x] QR code pairing (`nearwave://pair?...`, Go `/api/pair/qr.png`, WinUI 3 QR card + copy link, Android ZXing offline scanner + paste link)
- [x] Strict Android APK CI job in `release.yml` (verified green on `v0.2.2`)
- [x] HTTP Range resumable file download (`.part` + `Range: bytes=<offset>-`) & 16 MB loopback transfer benchmark (`scripts/bench.ps1`)
- [x] Security hardening (5-attempt pair lockout, QR `fp` MITM check, PC protected paths, TLS fingerprint cache, quick-drop auto-rename, bounded Android thread pool)
- [x] Paired devices management & one-click revoke (`GET /api/devices`, `POST /api/devices/revoke`, WinUI 3 Settings card)

## Next
- [ ] Switch Android Release job to signed release APK (once keystore secrets are configured)
- [ ] Optional notification mirror / OTP code quick-copy (opt-in, least-privilege)
