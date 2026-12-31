package syncsrv

import (
	"bytes"
	"net/http"
	"net/http/httptest"
	"os"
	"path/filepath"
	"testing"
	"time"

	"phonesync-pc/internal/store"
)

func TestPairBruteForceLockout(t *testing.T) {
	s := NewServer(nil, nil, nil, "test-pc")
	code, err := s.StartPairingWindow(5 * time.Minute)
	if err != nil {
		t.Fatal(err)
	}
	wrong := "000000"
	if code == wrong {
		wrong = "111111"
	}

	for i := 0; i < maxPairAttempts; i++ {
		body := `{"device_id":"bad","pair_code":"` + wrong + `","cert_pem":"invalid"}`
		req := httptest.NewRequest(http.MethodPost, "/api/v1/pair", bytes.NewBufferString(body))
		rec := httptest.NewRecorder()
		s.handlePair(rec, req)
		if rec.Code != http.StatusForbidden {
			t.Fatalf("attempt %d: expected 403, got %d", i+1, rec.Code)
		}
	}

	if got := s.PairingCode(); got != "" {
		t.Fatalf("expected pairing code to be invalidated after %d failed attempts, got %q", maxPairAttempts, got)
	}
}

func TestIsProtectedPCPath(t *testing.T) {
	blocked := []string{
		`C:\Users\Alice\AppData\Local\PhoneSync\key.pem`,
		`C:\Users\Alice\AppData\Local\PhoneSync\cert.pem`,
		`C:\Users\Alice\AppData\Local\PhoneSync\config.json`,
		`C:\Users\Alice\AppData\Local\PhoneSync\phonesync.db`,
		`C:\Users\Alice\AppData\Local\Nearwave\phonesync.db-wal`,
	}
	for _, p := range blocked {
		if !isProtectedPCPath(p) {
			t.Errorf("expected %q to be protected", p)
		}
	}

	allowed := []string{
		`C:\Users\Alice\Documents\notes.txt`,
		`D:\Photos\vacation.jpg`,
		`C:\Users\Alice\AppData\Local\PhoneSync\mount\常用文件\report.pdf`,
	}
	for _, p := range allowed {
		if isProtectedPCPath(p) {
			t.Errorf("expected %q NOT to be protected", p)
		}
	}
}

func TestUniqueFilePath(t *testing.T) {
	dir := t.TempDir()
	first := uniqueFilePath(dir, "image.png")
	if filepath.Base(first) != "image.png" {
		t.Fatalf("expected image.png, got %s", first)
	}
	_ = os.WriteFile(first, []byte("a"), 0o600)

	second := uniqueFilePath(dir, "image.png")
	if filepath.Base(second) != "image (1).png" {
		t.Fatalf("expected image (1).png, got %s", second)
	}
	_ = os.WriteFile(second, []byte("b"), 0o600)

	third := uniqueFilePath(dir, "image.png")
	if filepath.Base(third) != "image (2).png" {
		t.Fatalf("expected image (2).png, got %s", third)
	}
}

func TestRevokeDeviceClearsCacheAndStore(t *testing.T) {
	st, err := store.Open(filepath.Join(t.TempDir(), "test.db"))
	if err != nil {
		t.Fatal(err)
	}
	defer st.Close()

	fp := "abcdef0123456789abcdef0123456789abcdef0123456789abcdef0123456789"
	devID := fp[:12]
	if err := st.UpsertTrustedDevice(store.TrustedDevice{
		DeviceID:    devID,
		DeviceName:  "TestPhone",
		Platform:    "android",
		Fingerprint: fp,
		CertPEM:     "dummy",
	}); err != nil {
		t.Fatal(err)
	}

	s := NewServer(nil, st, nil, "test-pc")
	s.trustedFPs[fp] = struct{}{}
	s.peerIPs[devID] = "192.168.1.50"
	s.lastPeerID = devID

	if err := s.RevokeDevice(devID); err != nil {
		t.Fatalf("RevokeDevice failed: %v", err)
	}
	if _, ok := s.trustedFPs[fp]; ok {
		t.Fatal("expected fingerprint to be evicted from memory cache")
	}
	if s.lastPeerID != "" {
		t.Fatalf("expected lastPeerID cleared, got %q", s.lastPeerID)
	}
	devs, err := st.ListTrustedDevices()
	if err != nil {
		t.Fatal(err)
	}
	if len(devs) != 0 {
		t.Fatalf("expected 0 devices in store after revoke, got %d", len(devs))
	}
}
