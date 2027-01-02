package api

import (
	"bytes"
	"net/url"
	"testing"
)

func TestBuildPairURI(t *testing.T) {
	uri := BuildPairURI("192.168.43.100", 0, "123456", "abcdef0123456789deadbeef")
	if uri == "" {
		t.Fatal("expected non-empty URI")
	}
	u, err := url.Parse(uri)
	if err != nil {
		t.Fatalf("invalid URI: %v", err)
	}
	if u.Scheme != "nearwave" || u.Host != "pair" {
		t.Fatalf("unexpected scheme/host: %s://%s", u.Scheme, u.Host)
	}
	q := u.Query()
	if q.Get("ip") != "192.168.43.100" || q.Get("port") != "48193" || q.Get("code") != "123456" {
		t.Fatalf("unexpected query: %v", q)
	}
	if q.Get("fp") != "abcdef0123456789" {
		t.Fatalf("expected truncated 16-char fp, got %q", q.Get("fp"))
	}
}

func TestBuildPairURIEmpty(t *testing.T) {
	if got := BuildPairURI("", 48193, "123456", ""); got != "" {
		t.Fatalf("expected empty URI when ip missing, got %q", got)
	}
	if got := BuildPairURI("192.168.1.2", 48193, "", ""); got != "" {
		t.Fatalf("expected empty URI when code missing, got %q", got)
	}
}

func TestEncodePairQRPNG(t *testing.T) {
	uri := BuildPairURI("192.168.1.10", 48193, "654321", "0123456789abcdef")
	pngBytes, err := EncodePairQRPNG(uri, 256)
	if err != nil {
		t.Fatalf("EncodePairQRPNG failed: %v", err)
	}
	pngMagic := []byte{0x89, 0x50, 0x4e, 0x47, 0x0d, 0x0a, 0x1a, 0x0a}
	if len(pngBytes) < 100 || !bytes.HasPrefix(pngBytes, pngMagic) {
		t.Fatalf("expected valid PNG bytes, got len=%d", len(pngBytes))
	}
	glassBytes, err := EncodePairQRGlassPNG(uri, 256)
	if err != nil {
		t.Fatalf("EncodePairQRGlassPNG failed: %v", err)
	}
	if len(glassBytes) < 100 || !bytes.HasPrefix(glassBytes, pngMagic) {
		t.Fatalf("expected valid glass PNG bytes, got len=%d", len(glassBytes))
	}
}

func TestIsVirtualInterfaceName(t *testing.T) {
	for _, name := range []string{
		"VMware Network Adapter VMnet8",
		"vEthernet (WSL (Hyper-V firewall))",
		"VirtualBox Host-Only Network",
		"Tailscale",
		"Meta", // Wait - not in keyword list unless clash/mihomo
	} {
		if name == "Meta" {
			continue
		}
		if !isVirtualInterfaceName(name) {
			t.Fatalf("expected %q to be detected as virtual", name)
		}
	}
	for _, name := range []string{
		"WLAN",
		"Wi-Fi",
		"Ethernet",
		"以太网",
	} {
		if isVirtualInterfaceName(name) {
			t.Fatalf("expected physical adapter %q NOT to be marked virtual", name)
		}
	}
}
