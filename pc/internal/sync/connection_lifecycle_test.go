package syncsrv

import (
	"crypto/tls"
	"net/http"
	"path/filepath"
	"sync/atomic"
	"testing"
	"time"

	"golang.org/x/net/websocket"

	"phonesync-pc/internal/clipboard"
	"phonesync-pc/internal/protocol"
	"phonesync-pc/internal/security"
	"phonesync-pc/internal/store"
)

func newTestSyncEnv(t *testing.T) (*Server, *security.DeviceIdentity, *security.DeviceIdentity, string, func()) {
	t.Helper()
	dir := t.TempDir()
	pcID, err := security.EnsureDeviceIdentity(filepath.Join(dir, "pc.crt"), filepath.Join(dir, "pc.key"), "PC")
	if err != nil {
		t.Fatal(err)
	}
	phoneID, err := security.EnsureDeviceIdentity(filepath.Join(dir, "phone.crt"), filepath.Join(dir, "phone.key"), "Redmi-K60")
	if err != nil {
		t.Fatal(err)
	}
	st, err := store.Open(filepath.Join(dir, "test.db"))
	if err != nil {
		t.Fatal(err)
	}
	if err := st.UpsertTrustedDevice(store.TrustedDevice{
		DeviceID:    phoneID.DeviceID,
		DeviceName:  "Redmi-K60",
		Platform:    "android",
		Fingerprint: phoneID.Fingerprint,
		CertPEM:     string(phoneID.CertPEM),
	}); err != nil {
		t.Fatal(err)
	}

	guard := clipboard.NewEchoGuard(200 * time.Millisecond)
	srv := NewServer(pcID, st, guard, "PC-Test")
	ln, err := tls.Listen("tcp", "127.0.0.1:0", srv.BuildSyncTLSConfig())
	if err != nil {
		t.Fatal(err)
	}
	httpSrv := &http.Server{Handler: srv.SyncHandler()}
	go func() { _ = httpSrv.Serve(ln) }()

	cleanup := func() {
		_ = httpSrv.Close()
		_ = ln.Close()
		_ = st.Close()
	}
	return srv, pcID, phoneID, ln.Addr().String(), cleanup
}

func dialPhoneWS(t *testing.T, addr string, phoneID, pcID *security.DeviceIdentity) *websocket.Conn {
	t.Helper()
	tlsCfg, err := security.BuildClientTLSConfigPinned(phoneID, pcID.CertPEM)
	if err != nil {
		t.Fatal(err)
	}
	wsCfg, err := websocket.NewConfig("wss://"+addr+"/ws/v1/sync", "https://"+addr)
	if err != nil {
		t.Fatal(err)
	}
	wsCfg.TlsConfig = tlsCfg
	ws, err := websocket.DialConfig(wsCfg)
	if err != nil {
		t.Fatalf("dial ws failed: %v", err)
	}
	return ws
}

func waitUntil(t *testing.T, timeout time.Duration, cond func() bool, msg string) {
	t.Helper()
	deadline := time.Now().Add(timeout)
	for time.Now().Before(deadline) {
		if cond() {
			return
		}
		time.Sleep(15 * time.Millisecond)
	}
	t.Fatalf("timed out: %s", msg)
}

func TestDisconnectDeviceSendsControlFrameAndMarksOffline(t *testing.T) {
	srv, pcID, phoneID, addr, cleanup := newTestSyncEnv(t)
	defer cleanup()

	var stateEvents atomic.Int32
	srv.SetOnStateChange(func(kind string) {
		if kind == "state" {
			stateEvents.Add(1)
		}
	})

	ws := dialPhoneWS(t, addr, phoneID, pcID)
	defer ws.Close()

	waitUntil(t, 2*time.Second, func() bool {
		ok, _, _, _ := srv.ActivePeerInfo()
		return ok && stateEvents.Load() >= 1
	}, "phone should be connected and emit initial state event")

	if _, _, ok := srv.ActivePeer(); !ok {
		t.Fatal("expected ActivePeer() ok=true while connected")
	}

	if err := srv.DisconnectDevice(phoneID.DeviceID); err != nil {
		t.Fatalf("DisconnectDevice failed: %v", err)
	}

	// ActivePeer and ActivePeerInfo must immediately report offline.
	if _, _, ok := srv.ActivePeer(); ok {
		t.Fatal("expected ActivePeer() ok=false immediately after DisconnectDevice")
	}
	if connected, _, _, _ := srv.ActivePeerInfo(); connected {
		t.Fatal("expected ActivePeerInfo() connected=false immediately after DisconnectDevice")
	}
	if !srv.IsManuallyDisconnected(phoneID.DeviceID) {
		t.Fatal("expected IsManuallyDisconnected=true after DisconnectDevice")
	}

	// Phone must receive explicit application-level disconnect message before socket tears down.
	_ = ws.SetReadDeadline(time.Now().Add(2 * time.Second))
	var msg protocol.SyncMessage
	if err := websocket.JSON.Receive(ws, &msg); err != nil {
		t.Fatalf("expected disconnect control frame, got err: %v", err)
	}
	if msg.Type != "disconnect" || msg.Reason != "manual" {
		t.Fatalf("unexpected control frame: %+v", msg)
	}
	waitUntil(t, 2*time.Second, func() bool {
		return stateEvents.Load() >= 2
	}, "expected at least 2 state change notifications (connect+disconnect)")
}

func TestHeartbeatReadTimeoutEvictsDeadPeer(t *testing.T) {
	srv, pcID, phoneID, addr, cleanup := newTestSyncEnv(t)
	defer cleanup()

	srv.heartbeatInterval = 60 * time.Millisecond
	srv.readTimeout = 180 * time.Millisecond

	ws := dialPhoneWS(t, addr, phoneID, pcID)
	defer ws.Close()

	waitUntil(t, 2*time.Second, func() bool {
		ok, _, _, _ := srv.ActivePeerInfo()
		return ok
	}, "phone should be connected")

	// Do NOT reply with pong -> server must detect dead link via readTimeout.
	waitUntil(t, 2*time.Second, func() bool {
		ok, _, _, _ := srv.ActivePeerInfo()
		return !ok
	}, "silent peer should be evicted by readTimeout")
}

func TestReconnectEvictsPreviousSessionAndClearsManualFlag(t *testing.T) {
	srv, pcID, phoneID, addr, cleanup := newTestSyncEnv(t)
	defer cleanup()

	ws1 := dialPhoneWS(t, addr, phoneID, pcID)
	defer ws1.Close()

	waitUntil(t, 2*time.Second, func() bool {
		ok, _, _, _ := srv.ActivePeerInfo()
		return ok
	}, "ws1 should be connected")

	srv.MarkPeerManualDisconnected(phoneID.DeviceID)

	ws2 := dialPhoneWS(t, addr, phoneID, pcID)
	defer ws2.Close()

	waitUntil(t, 2*time.Second, func() bool {
		srv.mu.Lock()
		n := len(srv.conns)
		srv.mu.Unlock()
		return n == 1 && !srv.IsManuallyDisconnected(phoneID.DeviceID)
	}, "ws2 should replace ws1 and clear manualDisconnected flag")
}

func TestClientDisconnectControlFrameMarksManualDisconnected(t *testing.T) {
	srv, pcID, phoneID, addr, cleanup := newTestSyncEnv(t)
	defer cleanup()

	ws := dialPhoneWS(t, addr, phoneID, pcID)
	defer ws.Close()

	waitUntil(t, 2*time.Second, func() bool {
		ok, _, _, _ := srv.ActivePeerInfo()
		return ok
	}, "ws should be connected")

	if err := websocket.JSON.Send(ws, protocol.SyncMessage{
		Type:           "disconnect",
		ID:             "client-disc-1",
		SourceDeviceID: phoneID.DeviceID,
		TimestampMs:    time.Now().UnixMilli(),
		Reason:         "manual",
	}); err != nil {
		t.Fatal(err)
	}

	waitUntil(t, 2*time.Second, func() bool {
		ok, _, _, _ := srv.ActivePeerInfo()
		return !ok && srv.IsManuallyDisconnected(phoneID.DeviceID)
	}, "server should mark offline and manually disconnected on client disconnect frame")
}

func TestBroadcastClipboardUpdatedAndAuditLogs(t *testing.T) {
	srv, pcID, phoneID, addr, cleanup := newTestSyncEnv(t)
	defer cleanup()

	ws := dialPhoneWS(t, addr, phoneID, pcID)
	defer ws.Close()

	waitUntil(t, 2*time.Second, func() bool {
		ok, _, _, _ := srv.ActivePeerInfo()
		return ok
	}, "ws should be connected")

	srv.BroadcastClipboardUpdated()

	_ = ws.SetReadDeadline(time.Now().Add(2 * time.Second))
	var msg protocol.SyncMessage
	if err := websocket.JSON.Receive(ws, &msg); err != nil {
		t.Fatalf("expected clipboard_updated frame, got err: %v", err)
	}
	if msg.Type != "clipboard_updated" {
		t.Fatalf("expected clipboard_updated, got %q", msg.Type)
	}

	waitUntil(t, 2*time.Second, func() bool {
		logs, err := srv.store.ListAuditLogs(10)
		return err == nil && len(logs) > 0 && logs[0].EventType == "ws_connect"
	}, "expected newest audit log ws_connect")
}
