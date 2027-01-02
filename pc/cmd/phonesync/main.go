package main

import (
	"bytes"
	"context"
	"crypto/tls"
	"encoding/json"
	"fmt"
	"io"
	"log"
	"net"
	"net/http"
	"net/http/httptest"
	"os"
	"os/signal"
	"path/filepath"
	"strings"
	"sync/atomic"
	"syscall"
	"time"

	"golang.org/x/net/websocket"

	"phonesync-pc/internal/api"
	"phonesync-pc/internal/backup"
	"phonesync-pc/internal/clipboard"
	"phonesync-pc/internal/config"
	"phonesync-pc/internal/diag"
	"phonesync-pc/internal/discovery"
	"phonesync-pc/internal/protocol"
	"phonesync-pc/internal/security"
	"phonesync-pc/internal/store"
	syncsrv "phonesync-pc/internal/sync"
	"phonesync-pc/internal/webdav"
)

func main() {
	cfg, err := config.Default()
	if err != nil {
		log.Fatalf("load config: %v", err)
	}
	cmd := "daemon"
	if len(os.Args) >= 2 {
		cmd = os.Args[1]
	}

	switch cmd {
	case "init":
		if err := cmdInit(cfg); err != nil {
			log.Fatalf("init failed: %v", err)
		}
	case "serve", "daemon", "tray":
		if err := cmdServe(cfg); err != nil {
			log.Fatalf("serve failed: %v", err)
		}
	case "serve-dav":
		if err := cmdServeDAV(cfg); err != nil {
			log.Fatalf("serve-dav failed: %v", err)
		}
	case "mount":
		if err := webdav.MountDrive(cfg.MountDrive, cfg.WebDAVAddr); err != nil {
			log.Fatalf("mount failed: %v", err)
		}
		fmt.Printf("Mounted %s -> http://%s/\n", cfg.MountDrive, cfg.WebDAVAddr)
	case "unmount":
		if err := webdav.UnmountDrive(cfg.MountDrive); err != nil {
			log.Fatalf("unmount failed: %v", err)
		}
		fmt.Printf("Unmounted %s\n", cfg.MountDrive)
	case "gateways":
		gws := discovery.DefaultGateways()
		if len(gws) == 0 {
			fmt.Println("(no IPv4 default gateway found)")
			return
		}
		for _, gw := range gws {
			fmt.Println(gw)
		}
	case "history":
		query := ""
		if len(os.Args) > 2 {
			query = os.Args[2]
		}
		if err := cmdHistory(cfg, query); err != nil {
			log.Fatalf("history failed: %v", err)
		}
	case "diag":
		cmdDiag(cfg)
	case "selftest":
		if err := cmdSelfTest(); err != nil {
			log.Fatalf("selftest failed: %v", err)
		}
	default:
		printUsage()
		os.Exit(1)
	}
}

func printUsage() {
	fmt.Println("PhoneSync PC CLI (v0.2)")
	fmt.Println("Commands:")
	fmt.Println("  init              Initialize data dir, SQLite DB, and ECDSA device cert")
	fmt.Println("  serve             Run mTLS sync server + local WebDAV + clipboard watcher")
	fmt.Println("  tray              Run silently in Windows system tray + auto-mount Z:")
	fmt.Println("  serve-dav         Start local WebDAV server only (127.0.0.1:48192)")
	fmt.Println("  mount             Mount Z: -> local WebDAV server")
	fmt.Println("  unmount           Unmount Z:")
	fmt.Println("  gateways          Print detected IPv4 default gateways (hotspot phone probe)")
	fmt.Println("  history [query]   Search local SQLite clipboard history")
	fmt.Println("  diag              Run one-click local network & link diagnostics")
	fmt.Println("  selftest          Run offline mTLS + pairing + WS + SQLite + EchoGuard + WebDAV tests")
}

func cmdInit(cfg *config.Config) error {
	if err := cfg.EnsureDirs(); err != nil {
		return err
	}
	id, err := security.EnsureDeviceIdentity(cfg.CertPath, cfg.KeyPath, "PhoneSync-PC")
	if err != nil {
		return err
	}
	st, err := store.Open(cfg.DBPath)
	if err != nil {
		return err
	}
	defer st.Close()
	if err := st.LogAudit("init", id.DeviceID, "PC device identity initialized"); err != nil {
		return err
	}
	fmt.Printf("DataDir     : %s\n", cfg.DataDir)
	fmt.Printf("MountRoot   : %s\n", cfg.MountRootDir)
	fmt.Printf("DeviceID    : %s\n", id.DeviceID)
	fmt.Printf("Fingerprint : %s\n", id.Fingerprint)
	fmt.Printf("Gateways    : %v\n", discovery.DefaultGateways())
	return nil
}

func cmdServe(cfg *config.Config) error {
	releaseSingleton, alreadyRunning, err := acquireDaemonSingleton()
	if err != nil {
		log.Printf("[Daemon] singleton mutex warning: %v", err)
	} else if alreadyRunning {
		log.Printf("[Daemon] another phonesync instance is already running; exiting")
		return nil
	} else {
		defer releaseSingleton()
	}

	if err := cfg.EnsureDirs(); err != nil {
		return err
	}
	hostName, _ := os.Hostname()
	if hostName == "" {
		hostName = "PhoneSync-PC"
	}
	id, err := security.EnsureDeviceIdentity(cfg.CertPath, cfg.KeyPath, hostName)
	if err != nil {
		return err
	}
	st, err := store.Open(cfg.DBPath)
	if err != nil {
		return err
	}
	defer st.Close()

	var paused atomic.Bool
	guard := clipboard.NewEchoGuard(config.EchoWindowMillis * time.Millisecond)
	srv := syncsrv.NewServer(id, st, guard, hostName)
	srv.SetDataDir(filepath.Dir(cfg.DBPath))
	srv.SetOnClipboard(func(msg protocol.SyncMessage) {
		if paused.Load() {
			return
		}
		if msg.Payload != nil && msg.Payload.MIME == "text/plain" {
			if err := clipboard.WriteText(msg.Payload.Text); err != nil {
				log.Printf("write windows clipboard failed: %v", err)
			}
		}
	})
	srv.SetOnPhotoNew(func(peerID, peerIP string, photo protocol.PhotoPayload) {
		peerCert, err := st.GetTrustedDeviceCert(peerID)
		if err != nil {
			log.Printf("[Photo] load peer cert failed (%s): %v", peerID, err)
			return
		}
		dest, err := syncsrv.PullHotPhoto(id, peerCert, peerIP, cfg.MountRootDir, photo)
		if err != nil {
			log.Printf("[Photo] pull failed (%s): %v", photo.FileName, err)
			return
		}
		_ = st.LogAudit("photo_pull", peerID, dest)
		log.Printf("[Photo] saved hot photo -> %s", dest)
	})

	pairCode, err := srv.StartPairingWindow(5 * time.Minute)
	if err != nil {
		return err
	}

	// Start local hybrid WebDAV for Explorer mount (127.0.0.1 only):
	// Z:\最近拍摄 (local hot cache), Z:\常用文件 (local), Z:\手机存储 (live Android /sdcard/ over mTLS 1.3).
	phoneFS := webdav.NewPhoneFS(id, srv.ActivePeer)
	localHub := api.NewEventHub()
	backupMgr := backup.NewManager(
		filepath.Dir(cfg.DBPath),
		id,
		st,
		func() (string, string, []byte, bool) {
			connected, peerID, peerIP, _ := srv.ActivePeerInfo()
			if !connected || peerIP == "" {
				return "", "", nil, false
			}
			cert, err := st.GetTrustedDeviceCert(peerID)
			if err != nil {
				return "", "", nil, false
			}
			return peerID, peerIP, cert, true
		},
		func(kind string) {
			localHub.Notify("backup")
			if kind == "config" || kind == "state" {
				go srv.BroadcastBackupUpdated()
			}
		},
	)
	srv.SetExtraRoutes(func(mux *http.ServeMux) {
		backupMgr.RegisterHTTPRoutes(mux, "/api/v1/backup", false)
	})
	srv.SetOnStateChange(func(kind string) {
		if kind == "state" {
			phoneFS.ClearCache()
			go webdav.ForgetVFSCache()
			if connected, _, _, _ := srv.ActivePeerInfo(); connected {
				backupMgr.OnPeerConnected()
			}
		}
		localHub.Notify(kind)
	})
	go func() {
		log.Printf("[WebDAV] http://%s/ -> %s + /手机存储", cfg.WebDAVAddr, cfg.MountRootDir)
		if err := http.ListenAndServe(cfg.WebDAVAddr, webdav.NewHybridHandler(cfg.MountRootDir, phoneFS)); err != nil {
			log.Printf("[WebDAV] stopped: %v", err)
		}
	}()

	// Start pairing listener on port 48193 for one-time TLS pairing.
	pairAddr := "0.0.0.0:48193"
	go func() {
		pairTLS := &tls.Config{
			MinVersion:   tls.VersionTLS13,
			Certificates: []tls.Certificate{id.Certificate},
		}
		ln, err := tls.Listen("tcp", pairAddr, pairTLS)
		if err != nil {
			log.Printf("[Pair] listen failed: %v", err)
			return
		}
		log.Printf("[Pair] https://%s/api/v1/pair (code: %s, TTL: 5m)", pairAddr, pairCode)
		if err := http.Serve(ln, srv.PairingHandler()); err != nil {
			log.Printf("[Pair] stopped: %v", err)
		}
	}()

	// Watch local Windows clipboard changes (text + CF_HDROP file refs + CF_DIB screenshots).
	// Seed lastSeq at startup so restarting never bumps an existing item's timestamp,
	// and skip OpenClipboard completely when Windows' sequence counter hasn't changed.
	go func() {
		clipCacheDir := filepath.Join(filepath.Dir(cfg.DBPath), "clip_cache")
		_ = os.MkdirAll(clipCacheDir, 0o700)
		clipboard.PruneDir(clipCacheDir, 200<<20, 30*24*time.Hour)

		lastSeq := clipboard.SequenceNumber()
		var lastTextHash string
		var lastFileKey string
		var lastImgHash string
		ticker := time.NewTicker(400 * time.Millisecond)
		defer ticker.Stop()
		for range ticker.C {
			if paused.Load() {
				// Advance lastSeq while paused so secrets copied during pause
				// are never leaked to the phone the instant sync resumes.
				lastSeq = clipboard.SequenceNumber()
				continue
			}
			seq := clipboard.SequenceNumber()
			if seq == lastSeq {
				continue
			}
			lastSeq = seq

			// Check CF_HDROP file copies first (zero RAM overhead: stores only path "取货单").
			if files, err := clipboard.ReadFiles(); err == nil && len(files) > 0 {
				if len(files) > 10 {
					files = files[:10]
				}
				key := strings.Join(files, "|")
				if key != lastFileKey {
					lastFileKey = key
					lastTextHash = ""
					lastImgHash = ""
					for _, p := range files {
						info, statErr := os.Stat(p)
						if statErr != nil {
							continue
						}
						mime := "file/ref"
						ext := strings.ToLower(filepath.Ext(p))
						switch ext {
						case ".png", ".jpg", ".jpeg", ".webp", ".gif", ".bmp":
							mime = "image/" + strings.TrimPrefix(ext, ".")
							if mime == "image/jpg" {
								mime = "image/jpeg"
							}
						}
						sz := info.Size()
						if info.IsDir() {
							sz = 0
						}
						h := clipboard.ContentHash(mime, []byte(p))
						_, _ = st.UpsertClipboardWithPath(id.DeviceID, mime, h, filepath.Base(p), p, sz)
					}
					localHub.Notify("clipboard")
					go srv.BroadcastClipboardUpdated()
				}
				continue
			}

			// Check plain text next.
			if text, err := clipboard.ReadText(); err == nil && text != "" {
				hash := clipboard.ContentHash("text/plain", []byte(text))
				if hash == lastTextHash {
					continue
				}
				lastTextHash = hash
				lastFileKey = ""
				lastImgHash = ""
				if guard.ShouldSuppress(hash) {
					continue
				}
				if err := srv.BroadcastClipboard(text); err != nil {
					log.Printf("[Clipboard] broadcast failed: %v", err)
				}
				continue
			}

			// Check raw CF_DIB screenshots / browser-copied images (saved to clip_cache with LRU prune).
			if pngBytes, err := clipboard.ReadImagePNG(); err == nil && len(pngBytes) > 0 {
				hash := clipboard.ContentHash("image/png", pngBytes)
				if hash == lastImgHash {
					continue
				}
				lastImgHash = hash
				lastTextHash = ""
				lastFileKey = ""
				fileName := "screenshot_" + hash[:12] + ".png"
				destPath := filepath.Join(clipCacheDir, fileName)
				if os.WriteFile(destPath, pngBytes, 0o600) == nil {
					clipboard.PruneDir(clipCacheDir, 200<<20, 30*24*time.Hour)
					_, _ = st.UpsertClipboardWithPath(id.DeviceID, "image/png", hash, fileName, destPath, int64(len(pngBytes)))
					localHub.Notify("clipboard")
					go srv.BroadcastClipboardUpdated()
				}
			}
		}
	}()

	// Auto-discover paired phone over hotspot default gateway and push PC's current IP.
	srv.StartHotspotAutoReconnect(make(chan struct{}))

	// Passive UDP responder for quiet on-demand discovery on home WiFi (replies only to paired device IDs).
	discovery.StartLanResponder(id.DeviceID, config.ControlPort, func(reqDeviceID string) bool {
		devs, err := st.ListTrustedDevices()
		if err != nil {
			return false
		}
		for _, d := range devs {
			if d.DeviceID == reqDeviceID {
				return true
			}
		}
		return false
	})

	syncAddr := fmt.Sprintf("0.0.0.0:%d", config.ControlPort)
	ln, err := tls.Listen("tcp", syncAddr, srv.BuildSyncTLSConfig())
	if err != nil {
		return err
	}
	localLn, err := net.Listen("tcp", api.LocalAPIAddr)
	if err != nil {
		_ = ln.Close()
		return fmt.Errorf("bind local API %s: %w", api.LocalAPIAddr, err)
	}
	log.Printf("[Sync] mTLS 1.3 wss://%s/ws/v1/sync | DeviceID=%s", syncAddr, id.DeviceID)
	log.Printf("[Discovery] Default gateways: %v", discovery.DefaultGateways())

	go func() {
		time.Sleep(500 * time.Millisecond)
		_ = webdav.MountDrive(cfg.MountDrive, cfg.WebDAVAddr)
	}()
	var shuttingDown atomic.Bool
	shutdown := func() {
		if !shuttingDown.CompareAndSwap(false, true) {
			return
		}
		_ = webdav.UnmountDrive(cfg.MountDrive)
		_ = localLn.Close()
		_ = ln.Close()
		os.Exit(0)
	}
	sigCh := make(chan os.Signal, 1)
	signal.Notify(sigCh, os.Interrupt, syscall.SIGTERM)
	go func() {
		<-sigCh
		log.Printf("[Shutdown] caught signal, unmounting %s...", cfg.MountDrive)
		shutdown()
	}()
	go func() {
		log.Printf("[LocalAPI] http://%s", api.LocalAPIAddr)
		if err := http.Serve(localLn, api.NewLocalHandler(cfg, id, hostName, st, srv, guard, &paused, localHub, backupMgr, shutdown)); err != nil {
			log.Printf("[LocalAPI] stopped: %v", err)
		}
	}()
	return http.Serve(ln, srv.SyncHandler())
}

func cmdServeDAV(cfg *config.Config) error {
	if err := cfg.EnsureDirs(); err != nil {
		return err
	}
	fmt.Printf("Serving WebDAV at http://%s/ -> %s\n", cfg.WebDAVAddr, cfg.MountRootDir)
	fmt.Printf("Tip: open another terminal and run `phonesync.exe mount` to map %s\n", cfg.MountDrive)
	srv := &http.Server{
		Addr:    cfg.WebDAVAddr,
		Handler: webdav.NewHandler(cfg.MountRootDir),
	}
	return srv.ListenAndServe()
}

func cmdHistory(cfg *config.Config, query string) error {
	st, err := store.Open(cfg.DBPath)
	if err != nil {
		return err
	}
	defer st.Close()
	items, err := st.SearchClipboard(query, 20)
	if err != nil {
		return err
	}
	if len(items) == 0 {
		fmt.Println("(no clipboard history records)")
		return nil
	}
	for _, it := range items {
		ts := time.UnixMilli(it.UpdatedAt).Format("2006-01-02 15:04:05")
		fmt.Printf("[%s] (%s) %s\n", ts, it.SourceDeviceID, it.TextContent)
	}
	return nil
}

func cmdDiag(cfg *config.Config) {
	ctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
	defer cancel()
	// Prefer live daemon API so connected peer & Z:\ mount mode reflect running state.
	client := &http.Client{Timeout: 4 * time.Second}
	if resp, err := client.Get("http://" + api.LocalAPIAddr + "/api/diagnostics"); err == nil {
		defer resp.Body.Close()
		var rep diag.Report
		if resp.StatusCode == http.StatusOK && json.NewDecoder(resp.Body).Decode(&rep) == nil {
			printDiagReport(rep)
			return
		}
	}
	rep := diag.Run(ctx, diag.Deps{Config: cfg})
	printDiagReport(rep)
}

func printDiagReport(rep diag.Report) {
	fmt.Printf("Nearwave 网络体检 [%s] (%d ms) — %s\n", strings.ToUpper(string(rep.Overall)), rep.DurationMs, rep.Summary)
	for _, c := range rep.Checks {
		tag := "OK  "
		if c.Status == diag.StatusWarn {
			tag = "WARN"
		} else if c.Status == diag.StatusError {
			tag = "ERR "
		}
		fmt.Printf("[%s] %s: %s\n", tag, c.Title, c.Detail)
		if c.Suggestion != "" {
			fmt.Printf("       -> %s\n", c.Suggestion)
		}
	}
}

func cmdSelfTest() error {
	tmpDir, err := os.MkdirTemp("", "phonesync-selftest-*")
	if err != nil {
		return err
	}
	defer os.RemoveAll(tmpDir)

	cfg := config.ForDir(tmpDir)
	if err := cfg.EnsureDirs(); err != nil {
		return err
	}

	pcID, err := security.EnsureDeviceIdentity(cfg.CertPath, cfg.KeyPath, "PC")
	if err != nil {
		return err
	}
	phoneID, err := security.EnsureDeviceIdentity(filepath.Join(tmpDir, "phone.crt"), filepath.Join(tmpDir, "phone.key"), "Redmi-K60")
	if err != nil {
		return err
	}
	rogueID, err := security.EnsureDeviceIdentity(filepath.Join(tmpDir, "rogue.crt"), filepath.Join(tmpDir, "rogue.key"), "Rogue")
	if err != nil {
		return err
	}

	st, err := store.Open(cfg.DBPath)
	if err != nil {
		return err
	}
	defer st.Close()

	guard := clipboard.NewEchoGuard(150 * time.Millisecond)
	srv := syncsrv.NewServer(pcID, st, guard, "PC-Test")

	// 1. Pairing endpoint test (wrong code rejected, valid code accepted).
	pairCode, err := srv.StartPairingWindow(30 * time.Second)
	if err != nil {
		return err
	}
	pairTS := httptest.NewTLSServer(srv.PairingHandler())
	defer pairTS.Close()

	pairReq := protocol.PairRequest{
		DeviceID:   phoneID.DeviceID,
		DeviceName: "Redmi-K60",
		Platform:   "android",
		PairCode:   "000000",
		CertPEM:    string(phoneID.CertPEM),
	}
	if pairCode == "000000" {
		pairReq.PairCode = "111111"
	}
	badBody, _ := json.Marshal(pairReq)
	respBad, err := pairTS.Client().Post(pairTS.URL+"/api/v1/pair", "application/json", bytes.NewReader(badBody))
	if err != nil {
		return err
	}
	_ = respBad.Body.Close()
	if respBad.StatusCode != http.StatusForbidden {
		return fmt.Errorf("expected wrong pair code to return 403, got %d", respBad.StatusCode)
	}

	pairReq.PairCode = pairCode
	okBody, _ := json.Marshal(pairReq)
	respOK, err := pairTS.Client().Post(pairTS.URL+"/api/v1/pair", "application/json", bytes.NewReader(okBody))
	if err != nil {
		return err
	}
	_ = respOK.Body.Close()
	if respOK.StatusCode != http.StatusOK {
		return fmt.Errorf("expected valid pair code to return 200, got %d", respOK.StatusCode)
	}
	fmt.Println("[PASS] One-time pairing flow (wrong code 403, valid code 200)")

	// 2. Dynamic mTLS 1.3 sync server + WebSocket clipboard push + rogue rejection.
	ln, err := tls.Listen("tcp", "127.0.0.1:0", srv.BuildSyncTLSConfig())
	if err != nil {
		return err
	}
	syncHTTP := &http.Server{Handler: srv.SyncHandler()}
	go func() { _ = syncHTTP.Serve(ln) }()
	defer syncHTTP.Close()

	addr := ln.Addr().String()
	received := make(chan string, 1)
	srv.SetOnClipboard(func(msg protocol.SyncMessage) {
		if msg.Payload != nil {
			received <- msg.Payload.Text
		}
	})

	// Rogue device must be rejected.
	rogueTLS, _ := security.BuildClientTLSConfigPinned(rogueID, pcID.CertPEM)
	rogueClient := &http.Client{Timeout: 2 * time.Second, Transport: &http.Transport{TLSClientConfig: rogueTLS}}
	if r, err := rogueClient.Get("https://" + addr + "/api/v1/ping"); err == nil {
		_ = r.Body.Close()
		return fmt.Errorf("expected rogue device to be rejected by mTLS")
	}

	// Paired phone connects over mTLS WebSocket and sends clipboard item.
	phoneTLS, _ := security.BuildClientTLSConfigPinned(phoneID, pcID.CertPEM)
	wsCfg, err := websocket.NewConfig("wss://"+addr+"/ws/v1/sync", "https://"+addr)
	if err != nil {
		return err
	}
	wsCfg.TlsConfig = phoneTLS
	ws, err := websocket.DialConfig(wsCfg)
	if err != nil {
		return fmt.Errorf("paired phone WS dial failed: %w", err)
	}
	defer ws.Close()

	testText := "PhoneSync 端到端加密测试"
	msg := protocol.SyncMessage{
		Type:           "clipboard",
		ID:             "test-1",
		SourceDeviceID: phoneID.DeviceID,
		TimestampMs:    time.Now().UnixMilli(),
		Payload: &protocol.ClipboardPayload{
			MIME:      "text/plain",
			SHA256:    clipboard.ContentHash("text/plain", []byte(testText)),
			SizeBytes: int64(len(testText)),
			Text:      testText,
		},
	}
	if err := websocket.JSON.Send(ws, msg); err != nil {
		return err
	}
	select {
	case got := <-received:
		if got != testText {
			return fmt.Errorf("unexpected clipboard text: %q", got)
		}
	case <-time.After(2 * time.Second):
		return fmt.Errorf("timed out waiting for clipboard callback")
	}
	items, err := st.SearchClipboard("加密测试", 10)
	if err != nil || len(items) != 1 {
		return fmt.Errorf("expected 1 SQLite clipboard entry, got %d (err=%v)", len(items), err)
	}
	fmt.Println("[PASS] mTLS 1.3 WebSocket clipboard sync + SQLite persist + rogue rejection")

	// 3. Batch clipboard push + deduplication (within batch and against existing DB rows).
	batchMsg := protocol.SyncMessage{
		Type:           "clipboard_batch",
		ID:             "batch-test-1",
		SourceDeviceID: phoneID.DeviceID,
		TimestampMs:    time.Now().UnixMilli(),
		Items: []protocol.ClipboardPayload{
			{MIME: "text/plain", Text: testText, SHA256: msg.Payload.SHA256, SizeBytes: int64(len(testText))}, // already in DB
			{MIME: "text/plain", Text: "batch-item-1", SizeBytes: 12},
			{MIME: "text/plain", Text: "batch-item-1", SizeBytes: 12}, // duplicate inside batch
			{MIME: "text/plain", Text: "batch-item-2", SizeBytes: 12},
		},
	}
	if err := websocket.JSON.Send(ws, batchMsg); err != nil {
		return err
	}
	var ack protocol.SyncMessage
	if err := websocket.JSON.Receive(ws, &ack); err != nil {
		return fmt.Errorf("receive batch ack failed: %w", err)
	}
	if ack.Type != "clipboard_batch_ack" || ack.Ack == nil || ack.Ack.Inserted != 2 || ack.Ack.SkippedDup != 2 {
		return fmt.Errorf("unexpected batch ack: %+v", ack.Ack)
	}
	fmt.Println("[PASS] Batch clipboard push deduplication (inserted=2, skipped_dup=2)")

	// 4. EchoGuard expiration check.
	if !guard.ShouldSuppress(msg.Payload.SHA256) {
		return fmt.Errorf("expected EchoGuard to suppress freshly received hash")
	}
	time.Sleep(180 * time.Millisecond)
	if guard.ShouldSuppress(msg.Payload.SHA256) {
		return fmt.Errorf("expected EchoGuard window to expire")
	}
	fmt.Println("[PASS] Clipboard EchoGuard anti-loop window")

	// 4. Local WebDAV virtual root test.
	samplePath := filepath.Join(cfg.MountRootDir, "最近拍摄", "hello.txt")
	if err := os.WriteFile(samplePath, []byte("from-phone"), 0o600); err != nil {
		return err
	}
	ts := httptest.NewServer(webdav.NewHandler(cfg.MountRootDir))
	defer ts.Close()
	davResp, err := http.Get(ts.URL + "/最近拍摄/hello.txt")
	if err != nil {
		return err
	}
	davBody, _ := io.ReadAll(davResp.Body)
	_ = davResp.Body.Close()
	if davResp.StatusCode != http.StatusOK || string(davBody) != "from-phone" {
		return fmt.Errorf("unexpected WebDAV response: %d %q", davResp.StatusCode, string(davBody))
	}
	fmt.Println("[PASS] Local WebDAV virtual root read test")

	// 5. Filename sanitizer check.
	if got := syncsrv.SanitizeFileName("DCIM:2026*01?02.jpg"); got != "DCIM：2026_01？02.jpg" {
		return fmt.Errorf("unexpected sanitized filename: %q", got)
	}
	fmt.Println("[PASS] Windows filename sanitizer")

	// 6. Gateway discovery sanity check.
	gws := discovery.DefaultGateways()
	fmt.Printf("[PASS] Default gateway detection (%d found: %v)\n", len(gws), gws)
	return nil
}
