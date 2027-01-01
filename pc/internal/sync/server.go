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

const maxPairAttempts = 5

type Server struct {
	id         *security.DeviceIdentity
	store      *store.Store
	guard      *clipboard.EchoGuard
	deviceName string
	dataDir    string

	mu           sync.Mutex
	pairCode     string
	pairExpires  time.Time
	pairAttempts int
	trustedFPs   map[string]struct{}
	conns        map[*websocket.Conn]string // conn -> device_id
	peerIPs      map[string]string          // device_id -> IP
	lastPeerID   string
	onClipboard  func(msg protocol.SyncMessage)
	onPhotoNew   func(peerID, peerIP string, photo protocol.PhotoPayload)
}

func NewServer(id *security.DeviceIdentity, st *store.Store, guard *clipboard.EchoGuard, deviceName string) *Server {
	return &Server{
		id:         id,
		store:      st,
		guard:      guard,
		deviceName: deviceName,
		trustedFPs: make(map[string]struct{}),
		conns:      make(map[*websocket.Conn]string),
		peerIPs:    make(map[string]string),
	}
}

// ActivePeerInfo returns connection status, peer ID, IP, and device name for the desktop UI.
func (s *Server) ActivePeerInfo() (connected bool, peerID, peerIP, peerName string) {
	s.mu.Lock()
	id := s.lastPeerID
	ip := s.peerIPs[id]
	for _, cid := range s.conns {
		if cid == id {
			connected = true
			break
		}
	}
	s.mu.Unlock()
	if id == "" {
		return false, "", "", ""
	}
	if devs, err := s.store.ListTrustedDevices(); err == nil {
		for _, d := range devs {
			if d.DeviceID == id {
				peerName = d.DeviceName
				break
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
	for _, cid := range s.conns {
		out[cid] = true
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

	var toClose []*websocket.Conn
	s.mu.Lock()
	if revokedFP != "" && s.trustedFPs != nil {
		delete(s.trustedFPs, revokedFP)
	}
	delete(s.peerIPs, deviceID)
	if s.lastPeerID == deviceID {
		s.lastPeerID = ""
	}
	for ws, cid := range s.conns {
		if cid == deviceID {
			toClose = append(toClose, ws)
			delete(s.conns, ws)
		}
	}
	s.mu.Unlock()

	for _, ws := range toClose {
		_ = ws.Close()
	}
	return nil
}

// DisconnectDevice gracefully closes active WebSocket sessions for a paired device
// WITHOUT removing it from the trust store.
func (s *Server) DisconnectDevice(deviceID string) error {
	if deviceID == "" {
		return fmt.Errorf("empty device_id")
	}
	var toClose []*websocket.Conn
	s.mu.Lock()
	for ws, cid := range s.conns {
		if cid == deviceID {
			toClose = append(toClose, ws)
			delete(s.conns, ws)
		}
	}
	s.mu.Unlock()

	for _, ws := range toClose {
		// Standard RFC 6455 close frame (1000 Normal Closure) with explicit reason
		// so Android stops auto-reconnect while keeping pairing intact.
		_ = ws.WriteClose(1000)
		_ = ws.Close()
	}
	return nil
}

// PairingCode returns the current pairing code (or empty if expired).
func (s *Server) PairingCode() string {
	s.mu.Lock()
	defer s.mu.Unlock()
	if s.pairCode == "" || time.Now().After(s.pairExpires) {
		return ""
	}
	return s.pairCode
}

// ActivePeer returns the IP and pinned certificate PEM of the currently connected (or most recent) peer.
func (s *Server) ActivePeer() (peerIP string, peerCertPEM []byte, ok bool) {
	s.mu.Lock()
	id := s.lastPeerID
	ip := s.peerIPs[id]
	s.mu.Unlock()
	if id == "" || ip == "" {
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
	s.mu.Unlock()
	_ = s.store.LogAudit("pair_ok", deviceID, fmt.Sprintf("paired %s (%s)", req.DeviceName, req.Platform))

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
	s.mu.Lock()
	s.conns[ws] = peerID
	if peerIP != "" && peerID != "unknown" {
		s.peerIPs[peerID] = peerIP
		s.lastPeerID = peerID
	}
	s.mu.Unlock()
	_ = s.store.LogAudit("ws_connect", peerID, "mTLS sync session opened")

	defer func() {
		s.mu.Lock()
		delete(s.conns, ws)
		s.mu.Unlock()
		_ = s.store.LogAudit("ws_disconnect", peerID, "mTLS sync session closed")
	}()

	for {
		var msg protocol.SyncMessage
		if err := websocket.JSON.Receive(ws, &msg); err != nil {
			return
		}
		if msg.Type == "ping" {
			_ = websocket.JSON.Send(ws, protocol.SyncMessage{
				Type:           "pong",
				ID:             msg.ID,
				SourceDeviceID: s.id.DeviceID,
				TimestampMs:    time.Now().UnixMilli(),
			})
			continue
		}
		if msg.Type == "photo_new" && msg.Photo != nil {
			peerIP := ""
			if r := ws.Request(); r != nil {
				if host, _, err := net.SplitHostPort(r.RemoteAddr); err == nil {
					peerIP = host
				}
			}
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
			}
			_ = websocket.JSON.Send(ws, protocol.SyncMessage{
				Type:           "clipboard_batch_ack",
				ID:             msg.ID,
				SourceDeviceID: s.id.DeviceID,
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
	peers := make([]*websocket.Conn, 0, len(s.conns))
	for c := range s.conns {
		peers = append(peers, c)
	}
	s.mu.Unlock()

	for _, c := range peers {
		_ = websocket.JSON.Send(c, msg)
	}
	return nil
}

func writeJSON(w http.ResponseWriter, status int, v any) {
	w.Header().Set("Content-Type", "application/json")
	w.WriteHeader(status)
	_ = json.NewEncoder(w).Encode(v)
}
