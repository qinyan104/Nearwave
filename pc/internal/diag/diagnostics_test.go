package diag

import (
	"strings"
	"testing"
)

func TestEvaluateLAN(t *testing.T) {
	c := EvaluateLAN([]AdapterInfo{
		{Name: "WLAN", Description: "Realtek WiFi 6", IfType: 71, Up: true, IPv4s: []string{"192.168.1.20"}},
		{Name: "影子", Description: "Meta Tunnel", IfType: 53, Up: true, IPv4s: []string{"198.18.0.1"}},
	}, []string{"192.168.1.1"})
	if c.Status != StatusOK || !strings.Contains(c.Detail, "192.168.1.20") {
		t.Fatalf("expected OK with physical IP, got %+v", c)
	}

	cNone := EvaluateLAN(nil, nil)
	if cNone.Status != StatusError {
		t.Fatalf("expected error when no adapters, got %+v", cNone)
	}

	cOnlyVirt := EvaluateLAN([]AdapterInfo{
		{Name: "VMware VMnet8", Description: "VMware Virtual Ethernet", IfType: 6, Up: true, IPv4s: []string{"192.168.100.1"}},
	}, nil)
	if cOnlyVirt.Status != StatusWarn {
		t.Fatalf("expected warn when only virtual IP, got %+v", cOnlyVirt)
	}
}

func TestEvaluateProxyAndTUN(t *testing.T) {
	adapters := []AdapterInfo{
		{Name: "WLAN", Description: "Realtek WiFi 6", IfType: 71, Up: true, IPv4s: []string{"10.24.24.87"}},
		{Name: "影子", Description: "Meta Tunnel", IfType: 53, Up: true, IPv4s: []string{"198.18.0.1"}},
	}
	c := EvaluateProxyAndTUN(adapters, ProxyInfo{SystemEnabled: true, SystemServer: "127.0.0.1:7890"}, false)
	if c.Status != StatusWarn || !strings.Contains(c.Detail, "Meta Tunnel") {
		t.Fatalf("expected TUN warning catching Meta Tunnel, got %+v", c)
	}

	// VMware adapter alone must NOT trigger VPN/TUN warning.
	vmOnly := []AdapterInfo{
		{Name: "VMware VMnet8", Description: "VMware Virtual Ethernet", IfType: 6, Up: true, IPv4s: []string{"192.168.100.1"}},
	}
	cClean := EvaluateProxyAndTUN(vmOnly, ProxyInfo{}, true)
	if cClean.Status != StatusOK {
		t.Fatalf("expected OK for VMware only, got %+v", cClean)
	}
}

func TestEvaluateWiFiLink(t *testing.T) {
	fast := EvaluateWiFiLink([]AdapterInfo{
		{Name: "WLAN", Description: "RTL8852BE WiFi 6", IfType: 71, Up: true, RxBps: 1_201_000_000, TxBps: 1_201_000_000},
	})
	if fast.Status != StatusOK || !strings.Contains(fast.Detail, "1.2 Gbps") {
		t.Fatalf("expected OK 1.2 Gbps, got %+v", fast)
	}

	slow := EvaluateWiFiLink([]AdapterInfo{
		{Name: "WLAN", Description: "2.4G WiFi", IfType: 71, Up: true, RxBps: 72_000_000, TxBps: 72_000_000},
	})
	if slow.Status != StatusWarn || !strings.Contains(slow.Suggestion, "5 GHz") {
		t.Fatalf("expected slow Wi-Fi warn, got %+v", slow)
	}
}

func TestParseFirewallOutputs(t *testing.T) {
	cnProfile := `
公用配置文件 设置:
----------------------------------------------------------------------
状态                                  启用
防火墙策略                          BlockInbound,AllowOutbound
`
	fw := parseFirewallProfileOutput(cnProfile)
	if fw.Profile != "public" || !fw.Enabled || !fw.BlockInbound {
		t.Fatalf("unexpected parsed CN firewall profile: %+v", fw)
	}

	cnRules := `
规则名称:                             PhoneSync LAN (48190,48193)
----------------------------------------------------------------------
已启用:                               是
方向:                                 入站
配置文件:                             域,专用,公用
本地端口:                             48190,48193
操作:                                 允许

规则名称:                             Other Disabled Rule
已启用:                               否
本地端口:                             48190
操作:                                 允许
`
	matched := parseFirewallInboundAllowRules(cnRules)
	if len(matched) != 1 || matched[0] != "PhoneSync LAN (48190,48193)" {
		t.Fatalf("expected single matched rule, got %v", matched)
	}
	fw.HasNearwaveRule = true
	fw.MatchedRules = matched
	chk := EvaluateFirewall(fw, false)
	if chk.Status != StatusOK {
		t.Fatalf("expected firewall OK when Nearwave rule present, got %+v", chk)
	}
}

func TestEvaluatePeerLinkAndSummary(t *testing.T) {
	adapters := []AdapterInfo{{Name: "WLAN", IfType: 71, Up: true, IPv4s: []string{"10.24.24.87"}}}
	okPeer := EvaluatePeerLink(PeerProbeResult{
		PairedCount:         1,
		Connected:           true,
		PeerName:            "Redmi K60",
		PeerIP:              "10.24.24.1",
		FileServerReachable: true,
		FileServerRTTMs:     4,
	}, adapters)
	if okPeer.Status != StatusOK || !strings.Contains(okPeer.Detail, "4 ms") {
		t.Fatalf("expected healthy peer link, got %+v", okPeer)
	}

	gwPeer := EvaluatePeerLink(PeerProbeResult{
		PairedCount:       1,
		Connected:         false,
		GatewayPhoneFound: "10.24.24.1",
	}, adapters)
	if gwPeer.Status != StatusWarn || !strings.Contains(gwPeer.Detail, "10.24.24.1") {
		t.Fatalf("expected hotspot gateway hint, got %+v", gwPeer)
	}

	overall, summary := SummarizeChecks([]Check{
		{Status: StatusOK},
		{Status: StatusWarn},
		{Status: StatusError},
	})
	if overall != StatusError || !strings.Contains(summary, "1 项异常") {
		t.Fatalf("unexpected summary: %s %s", overall, summary)
	}

	// Ensure TUN/ZeroTier non-LAN gateways (like 25.255.255.254 or 198.18.0.1) are never probed as phone hotspot.
	physGWs := filterPhysicalGateways([]string{"25.255.255.254", "198.18.0.1", "10.0.0.0", "10.24.24.72"}, adapters)
	if len(physGWs) != 1 || physGWs[0] != "10.24.24.72" {
		t.Fatalf("expected only physical subnet gateway 10.24.24.72, got %v", physGWs)
	}
}
