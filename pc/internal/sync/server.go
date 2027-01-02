package syncsrv

import (
	"crypto/tls"
	"encoding/json"
	"fmt"
	"net"
	"net/http"
	"sync"
	"time"

	"golang.org/x/net/websocket"

	"phonesync-pc/internal/clipboard"
	"phonesync-pc/internal/config"
	"phonesync-pc/internal/protocol"
	"phonesync-pc/internal/security"
	"phonesync-pc/internal/store"
)

const (
	maxPairAttempts            = 5
	defaultWSHeartbeatInterval = 5 * time.Second
	defaultWSReadTimeout       = 13 * time.Second
	defaultWSWriteTimeout      = 4 * time.Second
	disconnectFlushGrace       = 150 * time.Millisecond
)

type peerConn struct {
	ws       *websocket.Conn
	deviceID string
	ip       string
	writeMu  sync.Mutex
}

func (p *peerConn) sendJSON(msg protocol.SyncMessage) error {
	p.writeMu.Lock()
	defer p.writeMu.Unlock()
	_ = p.ws.SetWriteDeadline(time.Now().Add(defaultWSWriteTimeout))
	return websocket.JSON.Send(p.ws, msg)
}

func (p *peerConn) writeClose(code int) error {
	p.writeMu.Lock()
	defer p.writeMu.Unlock()
	_ = p.ws.SetWriteDeadline(time.Now().Add(defaultWSWriteTimeout))
	return p.ws.WriteClose(code)
}

type Server struct {
	id         *security.DeviceIdentity
	store      *store.Store
	guard      *clipboard.EchoGuard
	deviceName string
	dataDir    string

	heartbeatInterval time.Duration
	readTimeout       time.Duration

	mu                 sync.Mutex
	pairCode           string
	pairExpires        time.Time
	pairAttempts       int
	trustedFPs         map[string]struct{}
	conns              map[*websocket.Conn]*peerConn
	peerIPs            map[string]string // device_id -> IP
	manualDisconnected map[string]bool   // device_id -> explicitly disconnected (skip pc-hello)
	lastPeerID         string
	onClipboard        func(msg protocol.SyncMessage)
	onPhotoNew         func(peerID, peerIP string, photo protocol.PhotoPayload)
	onStateChange      func(kind string)
	extraRoutes        func(mux *http.ServeMux)
}

func NewServer(id *security.DeviceIdentity, st *store.Store, guard *clipboard.EchoGuard, deviceName string) *Server {
	return &Server{
		id:                 id,
		store:              st,
		guard:              guard,
		deviceName:         deviceName,
		heartbeatInterval:  defaultWSHeartbeatInterval,
		readTimeout:        defaultWSReadTimeout,
		trustedFPs:         make(map[string]struct{}),
		conns:              make(map[*websocket.Conn]*peerConn),
		peerIPs:            make(map[string]string),
		manualDisconnected: make(map[string]bool),
	}
}

func (s *Server) SetOnStateChange(fn func(kind string)) {
	s.mu.Lock()
	s.onStateChange = fn
	s.mu.Unlock()
}

func (s *Server) SetExtraRoutes(fn func(mux *http.ServeMux)) {
	s.mu.Lock()
	s.extraRoutes = fn
	s.mu.Unlock()
}

func (s *Server) notifyStateChange(kind string) {
	s.mu.Lock()
	fn := s.onStateChange
	s.mu.Unlock()
	if fn != nil {
		fn(kind)
	}
}

func (s *Server) IsManuallyDisconnected(deviceID string) bool {
	s.mu.Lock()
	defer s.mu.Unlock()
	return s.manualDisconnected[deviceID]
}

func (s *Server) MarkPeerManualDisconnected(deviceID string) {
	if deviceID == "" {
		return
	}
	s.mu.Lock()
	s.manualDisconnected[deviceID] = true
	s.mu.Unlock()
}

// ActivePeerInfo returns connection status, peer ID, IP, and device name for the desktop UI.
func (s *Server) ActivePeerInfo() (connected bool, peerID, peerIP, peerName string) {
	s.mu.Lock()
	id := s.lastPeerID
	ip := s.peerIPs[id]
	for _, pc := range s.conns {
		if pc.deviceID == id {
			connected = true
			if pc.ip != "" {
				ip = pc.ip
			}
			break
		}
	}
	if !connected {
		for _, pc := range s.conns {
			if pc.deviceID != "" && pc.deviceID != "unknown" {
				connected = true
				id = pc.deviceID
				ip = pc.ip
				if ip == "" {
					ip = s.peerIPs[id]
				}
				break
			}
		}
	}
	s.mu.Unlock()
	if id == "" {
		return false, "", "", ""
	}
	if s.store != nil {
		if devs, err := s.store.ListTrustedDevices(); err == nil {
			for _, d := range devs {
				if d.DeviceID == id {
					peerName = d.DeviceName
					break
				}
			}
		}
	}
	return connected, id, ip, peerName
}

// ConnectedDeviceIDs returns the set of device IDs with an active WebSocket session.
func (s *Server) ConnectedDeviceIDs() map[string]bool {
	s.mu.Lock()
	defer s.mu.Unlock()
	out := make(map[string]bool, len(s.conns))
	for _, pc := range s.conns {
		out[pc.deviceID] = true
	}
	return out
}

// RevokeDevice removes a paired device from the trust store, invalidates its TLS
// fingerprint cache entry, and immediately terminates any active WebSocket session.
func (s *Server) RevokeDevice(deviceID string) error {
	if deviceID == "" {
		return fmt.Errorf("empty device_id")
	}
	var revokedFP string
	if s.store != nil {
		if devs, err := s.store.ListTrustedDevices(); err == nil {
			for _, d := range devs {
				if d.DeviceID == deviceID {
					revokedFP = d.Fingerprint
					break
				}
			}
		}
		if err := s.store.DeleteTrustedDevice(deviceID); err != nil {
			return err
		}
		_ = s.store.LogAudit("device_revoke", deviceID, "revoked by local user")
	}

	var toClose []*peerConn
	s.mu.Lock()
	if revokedFP != "" && s.trustedFPs != nil {
		delete(s.trustedFPs, revokedFP)
	}
	delete(s.peerIPs, deviceID)
	delete(s.manualDisconnected, deviceID)
	if s.lastPeerID == deviceID {
		s.lastPeerID = ""
	}
	for ws, pc := range s.conns {
		if pc.deviceID == deviceID {
			toClose = append(toClose, pc)
			delete(s.conns, ws)
		}
	}
	s.mu.Unlock()

	for _, pc := range toClose {
		_ = pc.ws.Close()
	}
	s.notifyStateChange("state")
	return nil
}

// DisconnectDevice gracefully closes active WebSocket sessions for a paired device
// WITHOUT removing it from the trust store.
func (s *Server) DisconnectDevice(deviceID string) error {
	if deviceID == "" {
		return fmt.Errorf("empty device_id")
	}
	var toClose []*peerConn
	s.mu.Lock()
	s.manualDisconnected[deviceID] = true
	for ws, pc := range s.conns {
		if pc.deviceID == deviceID {
			toClose = append(toClose, pc)
			delete(s.conns, ws)
		}
	}
	s.mu.Unlock()

	if s.store != nil {
		_ = s.store.TouchTrustedDevice(deviceID)
		_ = s.store.LogAudit("ws_disconnect", deviceID, "manual disconnect by PC")
	}

	var selfID string
	if s.id != nil {
		selfID = s.id.DeviceID
	}
	for _, pc := range toClose {
		// 1. Send an explicit application-level disconnect control frame first so Android
		//    never mistakes a fast TCP close/RST for an unexpected network drop.
		_ = pc.sendJSON(protocol.SyncMessage{
			Type:           "disconnect",
			ID:             fmt.Sprintf("disc-%d", time.Now().UnixNano()),
			SourceDeviceID: selfID,
			TimestampMs:    time.Now().UnixMilli(),
			Reason:         "manual",
		})
		// 2. Follow with standard RFC 6455 close frame 1000 (Normal Closure).
		_ = pc.writeClose(1000)
		// 3. Allow the close frames to flush over TLS before tearing down the socket.
		ws := pc.ws
		go func() {
			time.Sleep(disconnectFlushGrace)
			_ = ws.Close()
		}()
	}
	s.notifyStateChange("state")
	return nil
}

// PairingCode returns the current pairing code (or empty if expired).
func (s *Server) PairingCode() string {
	code, _ := s.PairingInfo()
	return code
}

// PairingInfo returns the current active pairing code and its Unix expiry timestamp in milliseconds.
func (s *Server) PairingInfo() (string, int64) {
	s.mu.Lock()
	defer s.mu.Unlock()
	if s.pairCode == "" || time.Now().After(s.pairExpires) {
		return "", 0
	}
	return s.pairCode, s.pairExpires.UnixMilli()
}

// ActivePeer returns the IP and pinned certificate PEM of the currently connected peer.
// Returns ok=false immediately when no live WebSocket session is open so Z:\ reflects offline state.
func (s *Server) ActivePeer() (peerIP string, peerCertPEM []byte, ok bool) {
	s.mu.Lock()
	var id, ip string
	for _, pc := range s.conns {
		if pc.deviceID == s.lastPeerID && pc.deviceID != "" {
			id = pc.deviceID
			ip = pc.ip
			if ip == "" {
				ip = s.peerIPs[id]
			}
			break
		}
	}
	if id == "" {
		for _, pc := range s.conns {
			if pc.deviceID != "" && pc.deviceID != "unknown" {
				id = pc.deviceID
				ip = pc.ip
				if ip == "" {
					ip = s.peerIPs[id]
				}
				break
			}
		}
	}
	s.mu.Unlock()
	if id == "" || ip == "" || s.store == nil {
		return "", nil, false
	}
	cert, err := s.store.GetTrustedDeviceCert(id)
	if err != nil {
		return "", nil, false
	}
	return ip, cert, true
}

func (s *Server) SetOnClipboard(fn func(msg protocol.SyncMessage)) {
	s.mu.Lock()
	defer s.mu.Unlock()
	s.onClipboard = fn
}

func (s *Server) SetOnPhotoNew(fn func(peerID, peerIP string, photo protocol.PhotoPayload)) {
	s.mu.Lock()
	defer s.mu.Unlock()
	s.onPhotoNew = fn
}

func (s *Server) StartPairingWindow(ttl time.Duration) (string, error) {
	code, err := security.GeneratePairingCode()
	if err != nil {
		return "", err
	}
	s.mu.Lock()
	s.pairCode = code
	s.pairExpires = time.Now().Add(ttl)
	s.pairAttempts = 0
	s.mu.Unlock()
	return code, nil
}

// Handler returns the HTTP mux for pairing and WebSocket clipboard sync.
// Note: pairing uses TLS without requiring an already-pinned client cert; sync requires mTLS.
func (s *Server) PairingHandler() http.Handler {
	mux := http.NewServeMux()
	mux.HandleFunc("/api/v1/pair", s.handlePair)
	return mux
}

func (s *Server) SyncHandler() http.Handler {
	mux := http.NewServeMux()
	mux.HandleFunc("/api/v1/ping", func(w http.ResponseWriter, r *http.Request) {
		w.Header().Set("Content-Type", "application/json")
		_ = json.NewEncoder(w).Encode(map[string]any{
			"ok":          true,
			"device_id":   s.id.DeviceID,
			"device_name": s.deviceName,
		})
	})
	mux.Handle("/ws/v1/sync", websocket.Server{
		Handler: s.handleWS,
		// Security is enforced by mTLS 1.3 client certificate pinning; skip browser-only Origin check for OkHttp.
		Handshake: func(_ *websocket.Config, _ *http.Request) error {
			return nil
		},
	})
	s.registerRemoteAPIs(mux)
	s.mu.Lock()
	extra := s.extraRoutes
	s.mu.Unlock()
	if extra != nil {
		extra(mux)
	}
	return mux
}

// BuildSyncTLSConfig dynamically checks incoming client certificates against SQLite trusted_devices.
func (s *Server) BuildSyncTLSConfig() *tls.Config {
	return &tls.Config{
		MinVersion:   tls.VersionTLS13,
		Certificates: []tls.Certificate{s.id.Certificate},
		ClientAuth:   tls.RequireAnyClientCert,
		VerifyConnection: func(cs tls.ConnectionState) error {
			if len(cs.PeerCertificates) == 0 {
				_ = s.store.LogAudit("mtls_reject", "", "no peer certificate presented")
				return fmt.Errorf("client certificate required")
			}
			peerFP := security.FingerprintDER(cs.PeerCertificates[0].Raw)
			if s.isTrustedFingerprint(peerFP) {
				return nil
			}
			_ = s.store.LogAudit("mtls_reject", peerFP[:12], "untrusted peer fingerprint")
			return fmt.Errorf("untrusted peer certificate: %s", peerFP[:12])
		},
	}
}

func (s *Server) isTrustedFingerprint(peerFP string) bool {
	s.mu.Lock()
	if s.trustedFPs == nil {
		s.trustedFPs = make(map[string]struct{})
	}
	_, cached := s.trustedFPs[peerFP]
	s.mu.Unlock()
	if cached {
		return true
	}
	if s.store == nil {
		return false
	}
	certs, err := s.store.ListTrustedDeviceCerts()
	if err != nil {
		return false
	}
	rebuilt := make(map[string]struct{}, len(certs))
	for _, pemBytes := range certs {
		if fp, err := security.FingerprintPEM(pemBytes); err == nil {
			rebuilt[fp] = struct{}{}
		}
	}
	s.mu.Lock()
	s.trustedFPs = rebuilt
	_, ok := s.trustedFPs[peerFP]
	s.mu.Unlock()
	return ok
}

func (s *Server) handlePair(w http.ResponseWriter, r *http.Request) {
	if r.Method != http.MethodPost {
		http.Error(w, "method not allowed", http.StatusMethodNotAllowed)
		return
	}
	var req protocol.PairRequest
	if err := json.NewDecoder(http.MaxBytesReader(w, r.Body, 64*1024)).Decode(&req); err != nil {
		writeJSON(w, http.StatusBadRequest, protocol.PairResponse{OK: false, Error: "invalid json"})
		return
	}

	s.mu.Lock()
	valid := s.pairCode != "" && time.Now().Before(s.pairExpires) && req.PairCode == s.pairCode
	lockedOut := false
	if valid {
		// One-time pairing code consumed immediately upon success.
		s.pairCode = ""
		s.pairExpires = time.Time{}
		s.pairAttempts = 0
	} else if s.pairCode != "" {
		s.pairAttempts++
		if s.pairAttempts >= maxPairAttempts {
			s.pairCode = ""
			s.pairExpires = time.Time{}
			s.pairAttempts = 0
			lockedOut = true
		}
	}
	s.mu.Unlock()

	if !valid {
		if s.store != nil {
			if lockedOut {
				_ = s.store.LogAudit("pair_lockout", req.DeviceID, "too many invalid pair attempts; code invalidated")
			} else {
				_ = s.store.LogAudit("pair_reject", req.DeviceID, "invalid or expired pair code")
			}
		}
		writeJSON(w, http.StatusForbidden, protocol.PairResponse{OK: false, Error: "invalid or expired pair code"})
		return
	}

	fp, err := security.FingerprintPEM([]byte(req.CertPEM))
	if err != nil {
		writeJSON(w, http.StatusBadRequest, protocol.PairResponse{OK: false, Error: "invalid cert_pem"})
		return
	}
	deviceID := fp[:12]
	if err := s.store.UpsertTrustedDevice(store.TrustedDevice{
		DeviceID:    deviceID,
		DeviceName:  req.DeviceName,
		Platform:    req.Platform,
		Fingerprint: fp,
		CertPEM:     req.CertPEM,
	}); err != nil {
		writeJSON(w, http.StatusInternalServerError, protocol.PairResponse{OK: false, Error: err.Error()})
		return
	}
	s.mu.Lock()
	if s.trustedFPs == nil {
		s.trustedFPs = make(map[string]struct{})
	}
	s.trustedFPs[fp] = struct{}{}
	delete(s.manualDisconnected, deviceID)
	s.mu.Unlock()
	_ = s.store.LogAudit("pair_ok", deviceID, fmt.Sprintf("paired %s (%s)", req.DeviceName, req.Platform))
	s.notifyStateChange("state")

	writeJSON(w, http.StatusOK, protocol.PairResponse{
		OK:          true,
		DeviceID:    s.id.DeviceID,
		DeviceName:  s.deviceName,
		Fingerprint: s.id.Fingerprint,
		CertPEM:     string(s.id.CertPEM),
	})
}

func (s *Server) handleWS(ws *websocket.Conn) {
	defer ws.Close()
	peerID := "unknown"
	if r := ws.Request(); r != nil && r.TLS != nil && len(r.TLS.PeerCertificates) > 0 {
		peerID = security.FingerprintDER(r.TLS.PeerCertificates[0].Raw)[:12]
	}

	peerIP := ""
	if r := ws.Request(); r != nil {
		if host, _, err := net.SplitHostPort(r.RemoteAddr); err == nil {
			peerIP = host
		}
	}

	pc := &peerConn{
		ws:       ws,
		deviceID: peerID,
		ip:       peerIP,
	}

	var replaced []*peerConn
	s.mu.Lock()
	// Evict any stale/zombie sessions for the same device so BroadcastClipboard and
	// status tracking never keep half-open sockets alive after a quick reconnect.
	if peerID != "unknown" {
		for oldWS, oldPC := range s.conns {
			if oldPC.deviceID == peerID {
				replaced = append(replaced, oldPC)
				delete(s.conns, oldWS)
			}
		}
		delete(s.manualDisconnected, peerID)
	}
	s.conns[ws] = pc
	if peerIP != "" && peerID != "unknown" {
		s.peerIPs[peerID] = peerIP
		s.lastPeerID = peerID
	}
	hbInterval := s.heartbeatInterval
	if hbInterval <= 0 {
		hbInterval = defaultWSHeartbeatInterval
	}
	readTimeout := s.readTimeout
	if readTimeout <= 0 {
		readTimeout = defaultWSReadTimeout
	}
	s.mu.Unlock()

	for _, old := range replaced {
		_ = old.ws.Close()
	}
	if s.store != nil {
		_ = s.store.TouchTrustedDevice(peerID)
		_ = s.store.LogAudit("ws_connect", peerID, "mTLS sync session opened")
	}
	s.notifyStateChange("state")

	done := make(chan struct{})
	defer close(done)

	// Server-initiated application heartbeat so half-open TCP links (Wi-Fi off, Doze,
	// app killed) are detected within seconds rather than lingering forever.
	go func() {
		ticker := time.NewTicker(hbInterval)
		defer ticker.Stop()
		var selfID string
		if s.id != nil {
			selfID = s.id.DeviceID
		}
		for {
			select {
			case <-done:
				return
			case <-ticker.C:
				err := pc.sendJSON(protocol.SyncMessage{
					Type:           "ping",
					ID:             fmt.Sprintf("hb-%d", time.Now().UnixNano()),
					SourceDeviceID: selfID,
					TimestampMs:    time.Now().UnixMilli(),
				})
				if err != nil {
					_ = ws.Close()
					return
				}
			}
		}
	}()

	defer func() {
		s.mu.Lock()
		_, stillActive := s.conns[ws]
		if stillActive {
			delete(s.conns, ws)
		}
		s.mu.Unlock()
		if stillActive {
			if s.store != nil {
				_ = s.store.TouchTrustedDevice(peerID)
				_ = s.store.LogAudit("ws_disconnect", peerID, "mTLS sync session closed")
			}
			s.notifyStateChange("state")
		}
	}()

	for {
		_ = ws.SetReadDeadline(time.Now().Add(readTimeout))
		var msg protocol.SyncMessage
		if err := websocket.JSON.Receive(ws, &msg); err != nil {
			return
		}
		if msg.Type == "pong" {
			continue
		}
		if msg.Type == "ping" {
			var selfID string
			if s.id != nil {
				selfID = s.id.DeviceID
			}
			if err := pc.sendJSON(protocol.SyncMessage{
				Type:           "pong",
				ID:             msg.ID,
				SourceDeviceID: selfID,
				TimestampMs:    time.Now().UnixMilli(),
			}); err != nil {
				return
			}
			continue
		}
		if msg.Type == "disconnect" {
			if peerID != "unknown" && (msg.Reason == "" || msg.Reason == "manual") {
				s.MarkPeerManualDisconnected(peerID)
			}
			return
		}
		if msg.Type == "photo_new" && msg.Photo != nil {
			s.mu.Lock()
			cb := s.onPhotoNew
			s.mu.Unlock()
			if cb != nil && peerIP != "" {
				go cb(peerID, peerIP, *msg.Photo)
			}
			continue
		}
		if msg.Type == "clipboard_batch" {
			entries := make([]store.ClipboardEntry, 0, len(msg.Items))
			for _, it := range msg.Items {
				if it.MIME != "text/plain" || it.Text == "" {
					continue
				}
				if it.SizeBytes > config.MaxClipboardSize || int64(len(it.Text)) > config.MaxClipboardSize {
					continue
				}
				h := it.SHA256
				if h == "" {
					h = clipboard.ContentHash(it.MIME, []byte(it.Text))
				}
				sz := it.SizeBytes
				if sz <= 0 {
					sz = int64(len(it.Text))
				}
				entries = append(entries, store.ClipboardEntry{
					MIME:        it.MIME,
					SHA256:      h,
					TextContent: it.Text,
					SizeBytes:   sz,
				})
			}
			inserted, skipped, err := s.store.InsertClipboardBatch(peerID, entries)
			if err == nil {
				_ = s.store.LogAudit("clipboard_batch", peerID, fmt.Sprintf("received=%d inserted=%d skipped_dup=%d", len(entries), inserted, skipped))
				if inserted > 0 {
					s.notifyStateChange("clipboard")
				}
			}
			var selfID string
			if s.id != nil {
				selfID = s.id.DeviceID
			}
			_ = pc.sendJSON(protocol.SyncMessage{
				Type:           "clipboard_batch_ack",
				ID:             msg.ID,
				SourceDeviceID: selfID,
				TimestampMs:    time.Now().UnixMilli(),
				Ack: &protocol.BatchAck{
					Received:   len(entries),
					Inserted:   inserted,
					SkippedDup: skipped,
				},
			})
			continue
		}
		if msg.Type != "clipboard" || msg.Payload == nil {
			continue
		}
		if msg.Payload.SizeBytes > config.MaxClipboardSize {
			continue
		}
		hash := msg.Payload.SHA256
		if hash == "" {
			hash = clipboard.ContentHash(msg.Payload.MIME, []byte(msg.Payload.Text))
			msg.Payload.SHA256 = hash
		}
		if s.guard.ShouldSuppress(hash) {
			continue
		}
		s.guard.MarkIncoming(hash)
		_, _ = s.store.UpsertClipboard(peerID, msg.Payload.MIME, hash, msg.Payload.Text, msg.Payload.SizeBytes)
		s.notifyStateChange("clipboard")

		s.mu.Lock()
		cb := s.onClipboard
		s.mu.Unlock()
		if cb != nil {
			cb(msg)
		}
	}
}

func (s *Server) BroadcastClipboard(text string) error {
	data := []byte(text)
	if len(data) > config.MaxClipboardSize {
		return fmt.Errorf("clipboard item exceeds %d bytes", config.MaxClipboardSize)
	}
	hash := clipboard.ContentHash("text/plain", data)
	s.guard.MarkIncoming(hash)
	_, _ = s.store.UpsertClipboard(s.id.DeviceID, "text/plain", hash, text, int64(len(data)))
	s.notifyStateChange("clipboard")

	msg := protocol.SyncMessage{
		Type:           "clipboard",
		ID:             fmt.Sprintf("pc-%d", time.Now().UnixNano()),
		SourceDeviceID: s.id.DeviceID,
		TimestampMs:    time.Now().UnixMilli(),
		Payload: &protocol.ClipboardPayload{
			MIME:      "text/plain",
			SHA256:    hash,
			SizeBytes: int64(len(data)),
			Text:      text,
		},
	}

	s.mu.Lock()
	peers := make([]*peerConn, 0, len(s.conns))
	for _, pc := range s.conns {
		peers = append(peers, pc)
	}
	s.mu.Unlock()

	for _, pc := range peers {
		if err := pc.sendJSON(msg); err != nil {
			// Immediately tear down dead sockets instead of silently ignoring write errors.
			_ = pc.ws.Close()
		}
	}
	return nil
}

// BroadcastClipboardUpdated pushes a lightweight hint over active WebSockets so connected
// mobile clients refresh their clipboard tab immediately without periodic HTTP polling.
func (s *Server) BroadcastClipboardUpdated() {
	s.broadcastHint("clipboard_updated", "upd")
}

// BroadcastBackupUpdated pushes a lightweight hint over active WebSockets so connected
// mobile clients immediately refresh backup album selections, toggles, and run state.
func (s *Server) BroadcastBackupUpdated() {
	s.broadcastHint("backup_updated", "bkp")
}

func (s *Server) broadcastHint(msgType, idPrefix string) {
	var selfID string
	if s.id != nil {
		selfID = s.id.DeviceID
	}
	msg := protocol.SyncMessage{
		Type:           msgType,
		ID:             fmt.Sprintf("%s-%d", idPrefix, time.Now().UnixNano()),
		SourceDeviceID: selfID,
		TimestampMs:    time.Now().UnixMilli(),
	}
	s.mu.Lock()
	peers := make([]*peerConn, 0, len(s.conns))
	for _, pc := range s.conns {
		peers = append(peers, pc)
	}
	s.mu.Unlock()

	for _, pc := range peers {
		if err := pc.sendJSON(msg); err != nil {
			_ = pc.ws.Close()
		}
	}
}

func writeJSON(w http.ResponseWriter, status int, v any) {
	w.Header().Set("Content-Type", "application/json")
	w.WriteHeader(status)
	_ = json.NewEncoder(w).Encode(v)
}
