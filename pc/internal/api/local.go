package api

import (
	"encoding/json"
	"fmt"
	"net/http"
	"os"
	"os/exec"
	"strconv"
	"strings"
	"sync"
	"sync/atomic"
	"time"

	"phonesync-pc/internal/autostart"
	"phonesync-pc/internal/backup"
	"phonesync-pc/internal/clipboard"
	"phonesync-pc/internal/config"
	"phonesync-pc/internal/diag"
	"phonesync-pc/internal/security"
	"phonesync-pc/internal/store"
	syncsrv "phonesync-pc/internal/sync"
	"phonesync-pc/internal/webdav"
)

const LocalAPIAddr = "127.0.0.1:48195"

// EventHub broadcasts lightweight state/clipboard change notifications over SSE (/api/events)
// so the WinUI tray popover reacts immediately instead of waiting on a 2-second poll timer.
type EventHub struct {
	mu   sync.Mutex
	subs map[chan string]struct{}
}

func NewEventHub() *EventHub {
	return &EventHub{subs: make(map[chan string]struct{})}
}

func (h *EventHub) Subscribe() (chan string, func()) {
	ch := make(chan string, 16)
	h.mu.Lock()
	h.subs[ch] = struct{}{}
	h.mu.Unlock()
	return ch, func() {
		h.mu.Lock()
		if _, ok := h.subs[ch]; ok {
			delete(h.subs, ch)
			close(ch)
		}
		h.mu.Unlock()
	}
}

func (h *EventHub) Notify(kind string) {
	if h == nil {
		return
	}
	h.mu.Lock()
	defer h.mu.Unlock()
	for ch := range h.subs {
		select {
		case ch <- kind:
		default:
		}
	}
}

type StatusResponse struct {
	DeviceID      string `json:"deviceId"`
	DeviceName    string `json:"deviceName"`
	Fingerprint   string `json:"fingerprint"`
	PairCode      string `json:"pairCode"`
	PairExpiresAt int64  `json:"pairExpiresAt"`
	PairIP        string `json:"pairIP"`
	PairURI       string `json:"pairURI"`
	MountDrive    string `json:"mountDrive"`
	MountMode     string `json:"mountMode"`
	PeerConnected bool   `json:"peerConnected"`
	PeerName      string `json:"peerName"`
	PeerIP        string `json:"peerIP"`
	Paused        bool   `json:"paused"`
	Autostart     bool   `json:"autostart"`
}

type ClipboardItem struct {
	ID        int64  `json:"id"`
	IsPhone   bool   `json:"isPhone"`
	Mime      string `json:"mime"`
	Text      string `json:"text"`
	LocalPath string `json:"localPath,omitempty"`
	SizeBytes int64  `json:"sizeBytes"`
	Available bool   `json:"available"`
	Pinned    bool   `json:"pinned"`
	UpdatedAt int64  `json:"updatedAt"`
}

// NewLocalHandler exposes a strict 127.0.0.1-only JSON API for the WinUI 3 native shell.
func NewLocalHandler(
	cfg *config.Config,
	id *security.DeviceIdentity,
	deviceName string,
	st *store.Store,
	srv *syncsrv.Server,
	guard *clipboard.EchoGuard,
	paused *atomic.Bool,
	hub *EventHub,
	backupMgr *backup.Manager,
	onQuit func(),
) http.Handler {
	mux := http.NewServeMux()

	writeJSON := func(w http.ResponseWriter, code int, v any) {
		w.Header().Set("Content-Type", "application/json; charset=utf-8")
		w.WriteHeader(code)
		_ = json.NewEncoder(w).Encode(v)
	}

	mux.HandleFunc("/api/events", func(w http.ResponseWriter, r *http.Request) {
		flusher, ok := w.(http.Flusher)
		if !ok {
			http.Error(w, "streaming unsupported", http.StatusInternalServerError)
			return
		}
		w.Header().Set("Content-Type", "text/event-stream")
		w.Header().Set("Cache-Control", "no-cache")
		w.Header().Set("Connection", "keep-alive")
		w.WriteHeader(http.StatusOK)
		_, _ = fmt.Fprint(w, "event: ready\ndata: ok\n\n")
		flusher.Flush()

		if hub == nil {
			<-r.Context().Done()
			return
		}
		ch, unsub := hub.Subscribe()
		defer unsub()
		keepalive := time.NewTicker(25 * time.Second)
		defer keepalive.Stop()

		for {
			select {
			case <-r.Context().Done():
				return
			case kind, ok := <-ch:
				if !ok {
					return
				}
				_, _ = fmt.Fprintf(w, "event: %s\ndata: %d\n\n", kind, time.Now().UnixMilli())
				flusher.Flush()
			case <-keepalive.C:
				_, _ = fmt.Fprint(w, ": ping\n\n")
				flusher.Flush()
			}
		}
	})

	mux.HandleFunc("/api/status", func(w http.ResponseWriter, r *http.Request) {
		connected, _, peerIP, peerName := srv.ActivePeerInfo()
		mode := webdav.MountMode()
		if mode == "none" {
			mode = "挂载中"
		}
		pairCode, pairExpiresAt := srv.PairingInfo()
		pairIP := ""
		if ips := LocalPrivateIPv4s(); len(ips) > 0 {
			pairIP = ips[0]
		}
		pairURI := BuildPairURI(pairIP, DefaultPairPort, pairCode, id.Fingerprint)
		writeJSON(w, http.StatusOK, StatusResponse{
			DeviceID:      id.DeviceID,
			DeviceName:    deviceName,
			Fingerprint:   id.Fingerprint,
			PairCode:      pairCode,
			PairExpiresAt: pairExpiresAt,
			PairIP:        pairIP,
			PairURI:       pairURI,
			MountDrive:    cfg.MountDrive,
			MountMode:     mode,
			PeerConnected: connected,
			PeerName:      peerName,
			PeerIP:        peerIP,
			Paused:        paused.Load(),
			Autostart:     autostart.IsEnabled(),
		})
	})

	mux.HandleFunc("/api/wallpaper/peer", func(w http.ResponseWriter, r *http.Request) {
		path := srv.PeerWallpaperPath()
		data, err := os.ReadFile(path)
		if err != nil || len(data) == 0 {
			http.Error(w, "no peer wallpaper", http.StatusNotFound)
			return
		}
		ct := "image/jpeg"
		if len(data) >= 8 && string(data[:8]) == "\x89PNG\r\n\x1a\n" {
			ct = "image/png"
		}
		w.Header().Set("Content-Type", ct)
		w.Header().Set("Cache-Control", "no-cache")
		_, _ = w.Write(data)
	})

	mux.HandleFunc("/api/clipboard", func(w http.ResponseWriter, r *http.Request) {
		q := strings.TrimSpace(r.URL.Query().Get("q"))
		src := r.URL.Query().Get("source")
		limit := 100
		if l, err := strconv.Atoi(r.URL.Query().Get("limit")); err == nil && l > 0 && l <= 300 {
			limit = l
		}
		rows, err := st.SearchClipboardFiltered(q, src, id.DeviceID, limit)
		if err != nil {
			writeJSON(w, http.StatusInternalServerError, map[string]string{"error": err.Error()})
			return
		}
		out := make([]ClipboardItem, 0, len(rows))
		for _, row := range rows {
			isPhone := row.SourceDeviceID != id.DeviceID
			avail := true
			if row.LocalPath != "" {
				if _, statErr := os.Stat(row.LocalPath); statErr != nil {
					avail = false
				}
			}
			out = append(out, ClipboardItem{
				ID:        row.ID,
				IsPhone:   isPhone,
				Mime:      row.MIME,
				Text:      row.TextContent,
				LocalPath: row.LocalPath,
				SizeBytes: row.SizeBytes,
				Available: avail,
				Pinned:    row.Pinned,
				UpdatedAt: row.UpdatedAt,
			})
		}
		writeJSON(w, http.StatusOK, out)
	})

	mux.HandleFunc("/api/clipboard/media", func(w http.ResponseWriter, r *http.Request) {
		itemID, err := strconv.ParseInt(r.URL.Query().Get("id"), 10, 64)
		if err != nil {
			http.Error(w, "invalid id", http.StatusBadRequest)
			return
		}
		e, err := st.GetClipboardByID(itemID)
		if err != nil || e.LocalPath == "" {
			http.Error(w, "not found", http.StatusNotFound)
			return
		}
		http.ServeFile(w, r, e.LocalPath)
	})

	mux.HandleFunc("/api/clipboard/reveal", func(w http.ResponseWriter, r *http.Request) {
		if r.Method != http.MethodPost {
			writeJSON(w, http.StatusMethodNotAllowed, map[string]string{"error": "POST required"})
			return
		}
		itemID, err := strconv.ParseInt(r.URL.Query().Get("id"), 10, 64)
		if err != nil {
			writeJSON(w, http.StatusBadRequest, map[string]string{"error": "invalid id"})
			return
		}
		e, err := st.GetClipboardByID(itemID)
		if err != nil || e.LocalPath == "" {
			writeJSON(w, http.StatusNotFound, map[string]string{"error": "file path missing"})
			return
		}
		_ = exec.Command("explorer.exe", "/select,"+e.LocalPath).Start()
		writeJSON(w, http.StatusOK, map[string]any{"ok": true})
	})

	mux.HandleFunc("/api/clipboard/copy", func(w http.ResponseWriter, r *http.Request) {
		if r.Method != http.MethodPost {
			writeJSON(w, http.StatusMethodNotAllowed, map[string]string{"error": "POST required"})
			return
		}
		itemID, err := strconv.ParseInt(r.URL.Query().Get("id"), 10, 64)
		if err != nil {
			writeJSON(w, http.StatusBadRequest, map[string]string{"error": "invalid id"})
			return
		}
		e, err := st.GetClipboardByID(itemID)
		if err != nil {
			writeJSON(w, http.StatusNotFound, map[string]string{"error": err.Error()})
			return
		}
		guard.MarkIncoming(e.SHA256)
		if (e.MIME == "file/ref" || strings.HasPrefix(e.MIME, "image/")) && e.LocalPath != "" {
			if _, statErr := os.Stat(e.LocalPath); statErr != nil {
				writeJSON(w, http.StatusNotFound, map[string]string{"error": "源文件已离线或已移动"})
				return
			}
			_ = exec.Command("explorer.exe", "/select,"+e.LocalPath).Start()
			writeJSON(w, http.StatusOK, map[string]any{"ok": true, "revealed": true})
			return
		}
		if err := clipboard.WriteText(e.TextContent); err != nil {
			writeJSON(w, http.StatusInternalServerError, map[string]string{"error": err.Error()})
			return
		}
		writeJSON(w, http.StatusOK, map[string]any{"ok": true})
	})

	mux.HandleFunc("/api/clipboard/pin", func(w http.ResponseWriter, r *http.Request) {
		if r.Method != http.MethodPost {
			writeJSON(w, http.StatusMethodNotAllowed, map[string]string{"error": "POST required"})
			return
		}
		itemID, err := strconv.ParseInt(r.URL.Query().Get("id"), 10, 64)
		if err != nil {
			writeJSON(w, http.StatusBadRequest, map[string]string{"error": "invalid id"})
			return
		}
		pinned, err := st.TogglePinClipboard(itemID)
		if err != nil {
			writeJSON(w, http.StatusInternalServerError, map[string]string{"error": err.Error()})
			return
		}
		hub.Notify("clipboard")
		go srv.BroadcastClipboardUpdated()
		writeJSON(w, http.StatusOK, map[string]any{"ok": true, "pinned": pinned})
	})

	mux.HandleFunc("/api/clipboard/delete", func(w http.ResponseWriter, r *http.Request) {
		if r.Method != http.MethodPost {
			writeJSON(w, http.StatusMethodNotAllowed, map[string]string{"error": "POST required"})
			return
		}
		itemID, err := strconv.ParseInt(r.URL.Query().Get("id"), 10, 64)
		if err != nil {
			writeJSON(w, http.StatusBadRequest, map[string]string{"error": "invalid id"})
			return
		}
		if err := st.DeleteClipboard(itemID); err != nil {
			writeJSON(w, http.StatusInternalServerError, map[string]string{"error": err.Error()})
			return
		}
		hub.Notify("clipboard")
		go srv.BroadcastClipboardUpdated()
		writeJSON(w, http.StatusOK, map[string]any{"ok": true})
	})

	mux.HandleFunc("/api/clipboard/clear", func(w http.ResponseWriter, r *http.Request) {
		if r.Method != http.MethodPost {
			writeJSON(w, http.StatusMethodNotAllowed, map[string]string{"error": "POST required"})
			return
		}
		if err := st.ClearClipboard(true); err != nil {
			writeJSON(w, http.StatusInternalServerError, map[string]string{"error": err.Error()})
			return
		}
		hub.Notify("clipboard")
		go srv.BroadcastClipboardUpdated()
		writeJSON(w, http.StatusOK, map[string]any{"ok": true})
	})

	mux.HandleFunc("/api/pause/toggle", func(w http.ResponseWriter, r *http.Request) {
		next := !paused.Load()
		paused.Store(next)
		hub.Notify("state")
		writeJSON(w, http.StatusOK, map[string]any{"ok": true, "paused": next})
	})

	mux.HandleFunc("/api/autostart/toggle", func(w http.ResponseWriter, r *http.Request) {
		next := !autostart.IsEnabled()
		if err := autostart.SetEnabled(next); err != nil {
			writeJSON(w, http.StatusInternalServerError, map[string]string{"error": err.Error()})
			return
		}
		writeJSON(w, http.StatusOK, map[string]any{"ok": true, "autostart": next})
	})

	mux.HandleFunc("/api/pair/refresh", func(w http.ResponseWriter, r *http.Request) {
		code, err := srv.StartPairingWindow(5 * time.Minute)
		if err != nil {
			writeJSON(w, http.StatusInternalServerError, map[string]string{"error": err.Error()})
			return
		}
		pairIP := ""
		if ips := LocalPrivateIPv4s(); len(ips) > 0 {
			pairIP = ips[0]
		}
		_, expiresAt := srv.PairingInfo()
		pairURI := BuildPairURI(pairIP, DefaultPairPort, code, id.Fingerprint)
		writeJSON(w, http.StatusOK, map[string]any{
			"ok":            true,
			"pairCode":      code,
			"pairExpiresAt": expiresAt,
			"pairIP":        pairIP,
			"pairURI":       pairURI,
		})
	})

	mux.HandleFunc("/api/pair/qr.png", func(w http.ResponseWriter, r *http.Request) {
		pairCode := srv.PairingCode()
		if pairCode == "" {
			http.Error(w, "no active pairing code", http.StatusNotFound)
			return
		}
		ips := LocalPrivateIPv4s()
		if len(ips) == 0 {
			http.Error(w, "no private LAN IPv4 found", http.StatusNotFound)
			return
		}
		uri := BuildPairURI(ips[0], DefaultPairPort, pairCode, id.Fingerprint)
		var (
			pngBytes []byte
			err      error
		)
		if strings.EqualFold(r.URL.Query().Get("style"), "glass") {
			pngBytes, err = EncodePairQRGlassPNG(uri, 512)
		} else {
			pngBytes, err = EncodePairQRPNG(uri, 256)
		}
		if err != nil {
			http.Error(w, err.Error(), http.StatusInternalServerError)
			return
		}
		w.Header().Set("Content-Type", "image/png")
		w.Header().Set("Cache-Control", "no-store")
		_, _ = w.Write(pngBytes)
	})

	mux.HandleFunc("/api/devices", func(w http.ResponseWriter, r *http.Request) {
		devs, err := st.ListTrustedDevices()
		if err != nil {
			writeJSON(w, http.StatusInternalServerError, map[string]string{"error": err.Error()})
			return
		}
		online := srv.ConnectedDeviceIDs()
		type DeviceItem struct {
			DeviceID    string `json:"deviceId"`
			DeviceName  string `json:"deviceName"`
			Platform    string `json:"platform"`
			Fingerprint string `json:"fingerprint"`
			PairedAt    int64  `json:"pairedAt"`
			LastSeenAt  int64  `json:"lastSeenAt"`
			Connected   bool   `json:"connected"`
		}
		out := make([]DeviceItem, 0, len(devs))
		for _, d := range devs {
			out = append(out, DeviceItem{
				DeviceID:    d.DeviceID,
				DeviceName:  d.DeviceName,
				Platform:    d.Platform,
				Fingerprint: d.Fingerprint,
				PairedAt:    d.PairedAt,
				LastSeenAt:  d.LastSeenAt,
				Connected:   online[d.DeviceID],
			})
		}
		writeJSON(w, http.StatusOK, out)
	})

	mux.HandleFunc("/api/devices/disconnect", func(w http.ResponseWriter, r *http.Request) {
		if r.Method != http.MethodPost {
			writeJSON(w, http.StatusMethodNotAllowed, map[string]string{"error": "POST required"})
			return
		}
		devID := strings.TrimSpace(r.URL.Query().Get("id"))
		if devID == "" {
			writeJSON(w, http.StatusBadRequest, map[string]string{"error": "missing device id"})
			return
		}
		if err := srv.DisconnectDevice(devID); err != nil {
			writeJSON(w, http.StatusInternalServerError, map[string]string{"error": err.Error()})
			return
		}
		writeJSON(w, http.StatusOK, map[string]any{"ok": true, "deviceId": devID})
	})

	mux.HandleFunc("/api/devices/revoke", func(w http.ResponseWriter, r *http.Request) {
		if r.Method != http.MethodPost {
			writeJSON(w, http.StatusMethodNotAllowed, map[string]string{"error": "POST required"})
			return
		}
		devID := strings.TrimSpace(r.URL.Query().Get("id"))
		if devID == "" {
			writeJSON(w, http.StatusBadRequest, map[string]string{"error": "missing device id"})
			return
		}
		if err := srv.RevokeDevice(devID); err != nil {
			writeJSON(w, http.StatusInternalServerError, map[string]string{"error": err.Error()})
			return
		}
		writeJSON(w, http.StatusOK, map[string]any{"ok": true, "deviceId": devID})
	})

	mux.HandleFunc("/api/audit", func(w http.ResponseWriter, r *http.Request) {
		limit := 40
		if l, err := strconv.Atoi(r.URL.Query().Get("limit")); err == nil && l > 0 && l <= 200 {
			limit = l
		}
		rows, err := st.ListAuditLogs(limit)
		if err != nil {
			writeJSON(w, http.StatusInternalServerError, map[string]string{"error": err.Error()})
			return
		}
		type AuditItem struct {
			ID        int64  `json:"id"`
			EventType string `json:"eventType"`
			DeviceID  string `json:"deviceId"`
			Detail    string `json:"detail"`
			CreatedAt int64  `json:"createdAt"`
		}
		out := make([]AuditItem, 0, len(rows))
		for _, a := range rows {
			out = append(out, AuditItem{
				ID:        a.ID,
				EventType: a.EventType,
				DeviceID:  a.DeviceID,
				Detail:    a.Detail,
				CreatedAt: a.CreatedAt,
			})
		}
		writeJSON(w, http.StatusOK, out)
	})

	mux.HandleFunc("/api/diagnostics", func(w http.ResponseWriter, r *http.Request) {
		report := diag.Run(r.Context(), diag.Deps{
			Config: cfg,
			ID:     id,
			Store:  st,
			Server: srv,
		})
		writeJSON(w, http.StatusOK, report)
	})

	if backupMgr != nil {
		backupMgr.RegisterHTTPRoutes(mux, "/api/backup", true)
	}

	mux.HandleFunc("/api/mount/open", func(w http.ResponseWriter, r *http.Request) {
		_ = exec.Command("explorer.exe", cfg.MountDrive+`\`).Start()
		writeJSON(w, http.StatusOK, map[string]any{"ok": true})
	})

	mux.HandleFunc("/api/quit", func(w http.ResponseWriter, r *http.Request) {
		writeJSON(w, http.StatusOK, map[string]any{"ok": true})
		if onQuit != nil {
			go func() {
				time.Sleep(80 * time.Millisecond)
				onQuit()
			}()
		}
	})

	return mux
}
