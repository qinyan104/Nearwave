package diag

import (
	"context"
	"crypto/tls"
	"fmt"
	"net"
	"net/http"
	"os"
	"sort"
	"strings"
	"sync"
	"time"

	"phonesync-pc/internal/config"
	"phonesync-pc/internal/discovery"
	"phonesync-pc/internal/security"
	"phonesync-pc/internal/store"
	syncsrv "phonesync-pc/internal/sync"
	"phonesync-pc/internal/webdav"
)

type Status string

const (
	StatusOK    Status = "ok"
	StatusWarn  Status = "warn"
	StatusError Status = "error"
)

type Check struct {
	ID         string `json:"id"`
	Title      string `json:"title"`
	Status     Status `json:"status"`
	Detail     string `json:"detail"`
	Suggestion string `json:"suggestion,omitempty"`
}

type Report struct {
	GeneratedAt int64   `json:"generatedAt"`
	DurationMs  int64   `json:"durationMs"`
	Overall     Status  `json:"overall"`
	Summary     string  `json:"summary"`
	Checks      []Check `json:"checks"`
}

type AdapterInfo struct {
	Name        string
	Description string
	IfType      uint32 // 71=Wi-Fi, 6=Ethernet, 53=PropVirtual, 131=Tunnel
	Up          bool
	RxBps       uint64
	TxBps       uint64
	IPv4s       []string
}

type ProxyInfo struct {
	SystemEnabled  bool
	SystemServer   string
	SystemOverride string
	EnvProxy       string
}

type FirewallInfo struct {
	Profile         string // "public", "private", "domain", "unknown"
	Enabled         bool
	BlockInbound    bool
	HasNearwaveRule bool
	MatchedRules    []string
	QueryErr        string
}

type PortStatus struct {
	Port      int
	Label     string
	Listening bool
}

type PeerProbeResult struct {
	PairedCount         int
	Connected           bool
	PeerID              string
	PeerName            string
	PeerIP              string
	ManuallyDisconnect  bool
	FileServerReachable bool
	FileServerRTTMs     int64
	FileServerErr       string
	GatewayPhoneFound   string
}

type MountProbeResult struct {
	Drive      string
	Mode       string
	Accessible bool
	Err        string
}

type Deps struct {
	Config *config.Config
	ID     *security.DeviceIdentity
	Store  *store.Store
	Server *syncsrv.Server
}

// Run executes all PC-side network and link health checks concurrently and returns a structured report.
func Run(ctx context.Context, deps Deps) Report {
	start := time.Now()
	if ctx == nil {
		ctx = context.Background()
	}

	var (
		wg          sync.WaitGroup
		adapters    []AdapterInfo
		gateways    []string
		proxyInfo   ProxyInfo
		fwInfo      FirewallInfo
		portStats   []PortStatus
		peerRes     PeerProbeResult
		mountRes    MountProbeResult
	)

	wg.Add(6)
	go func() {
		defer wg.Done()
		adapters = collectAdapters()
		gateways = discovery.DefaultGateways()
	}()
	go func() {
		defer wg.Done()
		proxyInfo = collectProxyInfo()
	}()
	go func() {
		defer wg.Done()
		fwInfo = collectFirewallInfo(ctx)
	}()
	go func() {
		defer wg.Done()
		portStats = probeLocalPorts(deps.Config)
	}()
	go func() {
		defer wg.Done()
		peerRes = probePeerLink(ctx, deps)
	}()
	go func() {
		defer wg.Done()
		mountRes = probeMountDrive(deps.Config)
	}()
	wg.Wait()

	// If offline and paired, check if any physical-LAN default gateway is serving phone file server :48191
	// (reuses gateways discovered in parallel without waiting twice).
	if !peerRes.Connected && peerRes.PairedCount > 0 && !peerRes.ManuallyDisconnect {
		peerRes.GatewayPhoneFound = probeGatewayPhonePort(ctx, filterPhysicalGateways(gateways, adapters))
	}

	checks := []Check{
		EvaluateLAN(adapters, gateways),
		EvaluateProxyAndTUN(adapters, proxyInfo, peerRes.Connected),
		EvaluateWiFiLink(adapters),
		EvaluateLocalPorts(portStats),
		EvaluateFirewall(fwInfo, peerRes.Connected),
		EvaluatePeerLink(peerRes, adapters),
		EvaluateMountDrive(mountRes),
	}

	overall, summary := SummarizeChecks(checks)
	return Report{
		GeneratedAt: time.Now().UnixMilli(),
		DurationMs:  time.Since(start).Milliseconds(),
		Overall:     overall,
		Summary:     summary,
		Checks:      checks,
	}
}

func SummarizeChecks(checks []Check) (Status, string) {
	var errCount, warnCount int
	for _, c := range checks {
		switch c.Status {
		case StatusError:
			errCount++
		case StatusWarn:
			warnCount++
		}
	}
	switch {
	case errCount > 0 && warnCount > 0:
		return StatusError, fmt.Sprintf("发现 %d 项异常、%d 项提醒，建议按下方指引排查", errCount, warnCount)
	case errCount > 0:
		return StatusError, fmt.Sprintf("发现 %d 项异常，请按下方指引修复", errCount)
	case warnCount > 0:
		return StatusWarn, fmt.Sprintf("链路基本可用，有 %d 项优化提醒", warnCount)
	default:
		return StatusOK, fmt.Sprintf("全部 %d 项体检通过，局域网链路健康", len(checks))
	}
}

// EvaluateLAN inspects physical vs virtual IPv4 addresses and default gateways.
func EvaluateLAN(adapters []AdapterInfo, gateways []string) Check {
	var physicalIPs, virtualIPs []string
	seenPhys := map[string]struct{}{}
	seenVirt := map[string]struct{}{}

	for _, a := range adapters {
		if !a.Up {
			continue
		}
		isVirt := isVirtualOrTunnelAdapter(a)
		for _, ipStr := range a.IPv4s {
			ip := net.ParseIP(ipStr).To4()
			if ip == nil || !isPrivateIPv4(ip) {
				continue
			}
			if isVirt {
				if _, ok := seenVirt[ipStr]; !ok {
					seenVirt[ipStr] = struct{}{}
					virtualIPs = append(virtualIPs, ipStr)
				}
			} else {
				if _, ok := seenPhys[ipStr]; !ok {
					seenPhys[ipStr] = struct{}{}
					physicalIPs = append(physicalIPs, ipStr)
				}
			}
		}
	}
	sort.Strings(physicalIPs)
	sort.Strings(virtualIPs)

	if len(physicalIPs) == 0 && len(virtualIPs) == 0 {
		return Check{
			ID:         "lan_adapter",
			Title:      "局域网网卡与私网 IP",
			Status:     StatusError,
			Detail:     "未检测到有效的局域网 IPv4 地址",
			Suggestion: "请确认电脑已连接路由器 Wi-Fi、网线或手机个人热点",
		}
	}
	if len(physicalIPs) == 0 {
		return Check{
			ID:         "lan_adapter",
			Title:      "局域网网卡与私网 IP",
			Status:     StatusWarn,
			Detail:     fmt.Sprintf("仅检测到虚拟网卡 IP（%s），未发现物理 Wi-Fi/有线网卡私网 IP", strings.Join(virtualIPs, ", ")),
			Suggestion: "请检查物理无线/有线网卡是否已连接，避免扫码配对获取到虚拟机或 VPN 网段",
		}
	}

	var cleanGWs []string
	for _, gw := range gateways {
		ip := net.ParseIP(gw).To4()
		if ip == nil || isFakeIPRange(ip) || ip[3] == 0 {
			continue
		}
		if isPrivateIPv4(ip) {
			cleanGWs = append(cleanGWs, gw)
		}
	}
	gwText := "无"
	if len(cleanGWs) > 0 {
		gwText = strings.Join(cleanGWs, ", ")
	} else if len(gateways) > 0 {
		gwText = strings.Join(gateways, ", ")
	}
	return Check{
		ID:     "lan_adapter",
		Title:  "局域网网卡与私网 IP",
		Status: StatusOK,
		Detail: fmt.Sprintf("本机私网 IP：%s · 默认网关：%s", strings.Join(physicalIPs, ", "), gwText),
	}
}

// EvaluateProxyAndTUN checks for active VPN/TUN interfaces (Clash/Mihomo/Sing-Box/WireGuard/etc.)
// and Windows system HTTP proxy settings.
func EvaluateProxyAndTUN(adapters []AdapterInfo, proxy ProxyInfo, peerConnected bool) Check {
	var tunMatches []string
	for _, a := range adapters {
		if !a.Up {
			continue
		}
		if isVPNOrTUNAdapter(a) {
			label := strings.TrimSpace(a.Name)
			desc := strings.TrimSpace(a.Description)
			if desc != "" && !strings.EqualFold(label, desc) {
				label = fmt.Sprintf("%s (%s)", label, desc)
			}
			tunMatches = append(tunMatches, label)
		}
	}

	if len(tunMatches) > 0 {
		detail := fmt.Sprintf("检测到活跃 TUN/VPN 网卡：%s", strings.Join(tunMatches, "、"))
		if proxy.SystemEnabled && proxy.SystemServer != "" {
			detail += fmt.Sprintf("；系统代理 %s 已开启", proxy.SystemServer)
		}
		if peerConnected {
			return Check{
				ID:         "proxy_tun",
				Title:      "代理 / VPN / TUN 干扰",
				Status:     StatusWarn,
				Detail:     detail + "（当前已连通）",
				Suggestion: "若出现偶尔断连或传文件掉速，请在代理软件中确认开启「绕过局域网 (Bypass LAN)」并将 192.168.0.0/16、10.0.0.0/8 加入直连规则",
			}
		}
		return Check{
			ID:         "proxy_tun",
			Title:      "代理 / VPN / TUN 干扰",
			Status:     StatusWarn,
			Detail:     detail,
			Suggestion: "TUN/VPN 虚拟网卡常会劫持局域网直连流量：请在代理软件中开启「绕过局域网」，或临时关闭 TUN 模式后重试连接",
		}
	}

	if proxy.SystemEnabled && proxy.SystemServer != "" {
		overrideLow := strings.ToLower(proxy.SystemOverride)
		if overrideLow != "" && !strings.Contains(overrideLow, "<local>") && !strings.Contains(overrideLow, "192.168.") {
			return Check{
				ID:         "proxy_tun",
				Title:      "代理 / VPN / TUN 干扰",
				Status:     StatusWarn,
				Detail:     fmt.Sprintf("系统 HTTP 代理已开启（%s），且未配置跳过本地地址", proxy.SystemServer),
				Suggestion: "Nearwave 核心采用局域网直连不受普通 HTTP 代理影响，但建议勾选系统代理的「跳过本地地址」避免干扰本地服务",
			}
		}
		return Check{
			ID:     "proxy_tun",
			Title:  "代理 / VPN / TUN 干扰",
			Status: StatusOK,
			Detail: fmt.Sprintf("未发现 TUN 网卡；系统 HTTP 代理 (%s) 已跳过本地地址，不影响局域网直连", proxy.SystemServer),
		}
	}

	if proxy.EnvProxy != "" {
		return Check{
			ID:     "proxy_tun",
			Title:  "代理 / VPN / TUN 干扰",
			Status: StatusOK,
			Detail: fmt.Sprintf("未发现 TUN 网卡（检测到环境变量代理 %s，局域网直连不受影响）", proxy.EnvProxy),
		}
	}

	return Check{
		ID:     "proxy_tun",
		Title:  "代理 / VPN / TUN 干扰",
		Status: StatusOK,
		Detail: "未检测到 TUN / VPN 虚拟网卡或代理劫持风险",
	}
}

// EvaluateWiFiLink inspects the active physical Wi-Fi (or Ethernet) link speed and standard.
func EvaluateWiFiLink(adapters []AdapterInfo) Check {
	var wifi, eth *AdapterInfo
	for i := range adapters {
		a := &adapters[i]
		if !a.Up || isVirtualOrTunnelAdapter(*a) {
			continue
		}
		if a.IfType == 71 && wifi == nil { // IF_TYPE_IEEE80211
			wifi = a
		} else if a.IfType == 6 && eth == nil { // IF_TYPE_ETHERNET_CSMACD
			eth = a
		}
	}

	if wifi != nil {
		rxMbps := wifi.RxBps / 1_000_000
		txMbps := wifi.TxBps / 1_000_000
		peakMbps := rxMbps
		if txMbps > peakMbps {
			peakMbps = txMbps
		}
		desc := strings.TrimSpace(wifi.Description)
		if desc == "" {
			desc = wifi.Name
		}

		speedLabel := formatLinkRate(wifi.RxBps, wifi.TxBps)
		if peakMbps > 0 && peakMbps < 200 {
			return Check{
				ID:         "wifi_link",
				Title:      "无线链路与协商速率",
				Status:     StatusWarn,
				Detail:     fmt.Sprintf("%s · 协商速率偏低（%s）", desc, speedLabel),
				Suggestion: "当前可能处于 2.4 GHz 频段或信号较弱，传大文件会明显变慢；建议改连 5 GHz Wi-Fi，或在手机个人热点中开启「支持第 6 代技术标准 (802.11ax)」",
			}
		}
		if peakMbps >= 600 {
			return Check{
				ID:     "wifi_link",
				Title:  "无线链路与协商速率",
				Status: StatusOK,
				Detail: fmt.Sprintf("%s · 协商速率 %s（高速 5 GHz / Wi-Fi 6 链路）", desc, speedLabel),
			}
		}
		if peakMbps > 0 {
			return Check{
				ID:     "wifi_link",
				Title:  "无线链路与协商速率",
				Status: StatusOK,
				Detail: fmt.Sprintf("%s · 协商速率 %s", desc, speedLabel),
			}
		}
		return Check{
			ID:     "wifi_link",
			Title:  "无线链路与协商速率",
			Status: StatusOK,
			Detail: fmt.Sprintf("无线网卡 %s 已连接", desc),
		}
	}

	if eth != nil {
		speedLabel := formatLinkRate(eth.RxBps, eth.TxBps)
		return Check{
			ID:     "wifi_link",
			Title:  "无线链路与协商速率",
			Status: StatusOK,
			Detail: fmt.Sprintf("有线网卡 %s 已连接（协商速率 %s）", eth.Name, speedLabel),
		}
	}

	return Check{
		ID:         "wifi_link",
		Title:      "无线链路与协商速率",
		Status:     StatusWarn,
		Detail:     "未检测到已连接的物理 Wi-Fi 或有线网卡",
		Suggestion: "请先开启 Wi-Fi 或插上网线后再尝试局域网互联",
	}
}

func EvaluateLocalPorts(ports []PortStatus) Check {
	var failed []string
	var okPorts []string
	for _, p := range ports {
		if p.Listening {
			okPorts = append(okPorts, fmt.Sprintf("%d", p.Port))
		} else {
			failed = append(failed, fmt.Sprintf("%d(%s)", p.Port, p.Label))
		}
	}
	if len(failed) > 0 {
		return Check{
			ID:         "local_ports",
			Title:      "本机服务端口监听",
			Status:     StatusError,
			Detail:     fmt.Sprintf("以下核心端口未正常监听：%s", strings.Join(failed, "、")),
			Suggestion: "可能存在端口被其他程序占用，或后台守护进程未启动；请重启 咫尺 (Nearwave) 客户端",
		}
	}
	return Check{
		ID:     "local_ports",
		Title:  "本机服务端口监听",
		Status: StatusOK,
		Detail: fmt.Sprintf("核心端口正常监听（%s）", strings.Join(okPorts, " / ")),
	}
}

func EvaluateFirewall(fw FirewallInfo, peerConnected bool) Check {
	if fw.QueryErr != "" {
		return Check{
			ID:         "firewall",
			Title:      "Windows 防火墙策略",
			Status:     StatusWarn,
			Detail:     "无法读取 Windows 防火墙状态：" + fw.QueryErr,
			Suggestion: "如手机连不上电脑，请检查 Windows Defender 防火墙是否放行 48190 / 48193 端口",
		}
	}
	if !fw.Enabled {
		return Check{
			ID:     "firewall",
			Title:  "Windows 防火墙策略",
			Status: StatusOK,
			Detail: "当前配置文件防火墙未拦截入站连接",
		}
	}
	if fw.HasNearwaveRule {
		ruleDesc := strings.Join(fw.MatchedRules, "、")
		if ruleDesc == "" {
			ruleDesc = "48190/48193"
		}
		return Check{
			ID:     "firewall",
			Title:  "Windows 防火墙策略",
			Status: StatusOK,
			Detail: fmt.Sprintf("已检测到入站放行规则（%s）", ruleDesc),
		}
	}
	if fw.BlockInbound {
		profCN := map[string]string{
			"public":  "公用网络",
			"private": "专用网络",
			"domain":  "域网络",
		}[fw.Profile]
		if profCN == "" {
			profCN = "当前网络"
		}
		if peerConnected {
			return Check{
				ID:         "firewall",
				Title:      "Windows 防火墙策略",
				Status:     StatusWarn,
				Detail:     fmt.Sprintf("当前为「%s」且未查到显式 48190/48193 放行规则（当前链路已通）", profCN),
				Suggestion: "如切换新 Wi-Fi 后手机连不上，建议在 Windows 网络设置中设为「专用网络」或放行 phonesync.exe",
			}
		}
		return Check{
			ID:         "firewall",
			Title:      "Windows 防火墙策略",
			Status:     StatusError,
			Detail:     fmt.Sprintf("当前为「%s」且入站默认拦截，未检测到 Nearwave 放行规则", profCN),
			Suggestion: "请在 Windows「网络和 Internet」将当前 Wi-Fi 改为「专用网络」，或在防火墙允许 phonesync.exe / TCP 48190、48193 入站",
		}
	}
	return Check{
		ID:     "firewall",
		Title:  "Windows 防火墙策略",
		Status: StatusOK,
		Detail: "防火墙策略正常",
	}
}

func EvaluatePeerLink(peer PeerProbeResult, adapters []AdapterInfo) Check {
	if peer.PairedCount == 0 {
		return Check{
			ID:         "peer_link",
			Title:      "手机链路与 mTLS 握手",
			Status:     StatusWarn,
			Detail:     "尚未配对任何手机设备",
			Suggestion: "点击「绑定新设备」后用手机端 咫尺 扫码完成首次配对",
		}
	}

	if peer.Connected {
		name := peer.PeerName
		if name == "" {
			name = "已配对手机"
		}
		sameSub := isSameSubnet24(peer.PeerIP, adapters)
		if peer.FileServerReachable {
			detail := fmt.Sprintf("%s (%s) · mTLS 1.3 在线 · 文件服务 RTT %d ms", name, peer.PeerIP, peer.FileServerRTTMs)
			if peer.FileServerRTTMs >= 80 {
				return Check{
					ID:         "peer_link",
					Title:      "手机链路与 mTLS 握手",
					Status:     StatusWarn,
					Detail:     detail + "（延迟偏高）",
					Suggestion: "局域网延迟偏高可能导致浏览 Z:\\ 卡顿，请确认没有绕行 VPN 或远离路由器",
				}
			}
			return Check{
				ID:     "peer_link",
				Title:  "手机链路与 mTLS 握手",
				Status: StatusOK,
				Detail: detail,
			}
		}
		detail := fmt.Sprintf("%s (%s) 控制通道在线，但文件服务 :48191 探测失败", name, peer.PeerIP)
		if peer.FileServerErr != "" {
			detail += "（" + peer.FileServerErr + "）"
		}
		sugg := "Z:\\ 手机存储可能无法打开：请检查手机端是否被系统省电策略限制后台，或打开手机端 App 重新激活服务"
		if !sameSub {
			sugg = "手机与电脑不在同一 /24 网段，可能存在跨网段防火墙或代理路由问题；建议连到同一 Wi-Fi 或手机热点"
		}
		return Check{
			ID:         "peer_link",
			Title:      "手机链路与 mTLS 握手",
			Status:     StatusWarn,
			Detail:     detail,
			Suggestion: sugg,
		}
	}

	if peer.ManuallyDisconnect {
		return Check{
			ID:         "peer_link",
			Title:      "手机链路与 mTLS 握手",
			Status:     StatusWarn,
			Detail:     "已配对设备当前处于手动断开状态",
			Suggestion: "如需恢复同步，请在手机端首页点击「重新连接」",
		}
	}

	if peer.GatewayPhoneFound != "" {
		return Check{
			ID:         "peer_link",
			Title:      "手机链路与 mTLS 握手",
			Status:     StatusWarn,
			Detail:     fmt.Sprintf("已在热点网关 %s 发现手机服务端口 :48191，但控制通道尚未连上", peer.GatewayPhoneFound),
			Suggestion: "电脑正在等待手机回连；请检查电脑防火墙是否拦截 48190 端口，或在手机端点击「重新连接」",
		}
	}

	return Check{
		ID:         "peer_link",
		Title:      "手机链路与 mTLS 握手",
		Status:     StatusWarn,
		Detail:     fmt.Sprintf("已配对 %d 台设备，当前均离线", peer.PairedCount),
		Suggestion: "请确认手机端 咫尺 已开启且与电脑在同一 Wi-Fi；若公司/校园 Wi-Fi 开启了 AP 隔离导致互相 ping 不通，建议直接连手机个人热点",
	}
}

func EvaluateMountDrive(m MountProbeResult) Check {
	drive := m.Drive
	if drive == "" {
		drive = "Z:"
	}
	if !m.Accessible {
		detail := fmt.Sprintf("虚拟盘 %s 当前不可访问（模式：%s）", drive, m.Mode)
		if m.Err != "" {
			detail += " · " + m.Err
		}
		return Check{
			ID:         "mount_drive",
			Title:      "Z:\\ 虚拟盘与挂载引擎",
			Status:     StatusError,
			Detail:     detail,
			Suggestion: "请确认已安装 WinFsp 与 rclone，并重启 咫尺 让后台重新挂载虚拟盘",
		}
	}
	if strings.Contains(strings.ToLower(m.Mode), "winfsp") {
		return Check{
			ID:     "mount_drive",
			Title:  "Z:\\ 虚拟盘与挂载引擎",
			Status: StatusOK,
			Detail: fmt.Sprintf("%s 已挂载且可读写 · 引擎：%s（流式并行高速通道）", drive, m.Mode),
		}
	}
	if m.Mode == "" || m.Mode == "未挂载" || m.Mode == "none" {
		return Check{
			ID:     "mount_drive",
			Title:  "Z:\\ 虚拟盘与挂载引擎",
			Status: StatusOK,
			Detail: fmt.Sprintf("%s 已挂载且可访问", drive),
		}
	}
	return Check{
		ID:         "mount_drive",
		Title:      "Z:\\ 虚拟盘与挂载引擎",
		Status:     StatusWarn,
		Detail:     fmt.Sprintf("%s 已挂载，但当前处于回退模式：%s", drive, m.Mode),
		Suggestion: "系统自带 WebDAV 有单文件大小和速度限制，建议安装 WinFsp + rclone 以获得 60+ MB/s 无缓存流式传输",
	}
}

// --- Runtime probes ---

func probeLocalPorts(cfg *config.Config) []PortStatus {
	targets := []struct {
		port  int
		label string
	}{
		{config.ControlPort, "mTLS 控制"},
		{48193, "扫码配对"},
		{48192, "本地 WebDAV"},
		{48195, "本地 UI 接口"},
	}
	out := make([]PortStatus, len(targets))
	var wg sync.WaitGroup
	for i, t := range targets {
		wg.Add(1)
		go func(idx int, port int, label string) {
			defer wg.Done()
			conn, err := net.DialTimeout("tcp", fmt.Sprintf("127.0.0.1:%d", port), 350*time.Millisecond)
			listening := err == nil
			if conn != nil {
				_ = conn.Close()
			}
			out[idx] = PortStatus{Port: port, Label: label, Listening: listening}
		}(i, t.port, t.label)
	}
	wg.Wait()
	return out
}

func probePeerLink(ctx context.Context, deps Deps) PeerProbeResult {
	var res PeerProbeResult
	if deps.Store != nil {
		if devs, err := deps.Store.ListTrustedDevices(); err == nil {
			res.PairedCount = len(devs)
		}
	}
	if deps.Server == nil {
		return res
	}
	connected, peerID, peerIP, peerName := deps.Server.ActivePeerInfo()
	res.Connected = connected
	res.PeerID = peerID
	res.PeerIP = peerIP
	res.PeerName = peerName
	if !connected && peerID != "" {
		res.ManuallyDisconnect = deps.Server.IsManuallyDisconnected(peerID)
	}

	if connected && peerIP != "" && deps.ID != nil && deps.Store != nil {
		peerCert, err := deps.Store.GetTrustedDeviceCert(peerID)
		if err != nil {
			res.FileServerErr = "未找到设备证书"
			return res
		}
		tlsCfg, err := security.BuildClientTLSConfigPinned(deps.ID, peerCert)
		if err != nil {
			res.FileServerErr = "TLS 配置失败"
			return res
		}
		tlsCfg.MinVersion = tls.VersionTLS13
		client := &http.Client{
			Timeout: 1800 * time.Millisecond,
			Transport: &http.Transport{
				TLSClientConfig: tlsCfg,
				DialContext: (&net.Dialer{
					Timeout: 1200 * time.Millisecond,
				}).DialContext,
				DisableKeepAlives: true,
			},
		}
		probeURL := fmt.Sprintf("https://%s:%d/api/v1/fs/stat?path=/", peerIP, config.FilePort)
		req, err := http.NewRequestWithContext(ctx, http.MethodGet, probeURL, nil)
		if err != nil {
			res.FileServerErr = err.Error()
			return res
		}
		t0 := time.Now()
		resp, err := client.Do(req)
		rtt := time.Since(t0).Milliseconds()
		if err != nil {
			res.FileServerErr = simplifyNetErr(err)
			return res
		}
		_ = resp.Body.Close()
		if resp.StatusCode == http.StatusOK {
			res.FileServerReachable = true
			res.FileServerRTTMs = rtt
		} else {
			res.FileServerErr = fmt.Sprintf("HTTP %d", resp.StatusCode)
		}
	}
	return res
}

func filterPhysicalGateways(gateways []string, adapters []AdapterInfo) []string {
	var out []string
	for _, gw := range gateways {
		ip := net.ParseIP(gw).To4()
		if ip == nil || !isPrivateIPv4(ip) || isFakeIPRange(ip) || ip[3] == 0 || ip[3] == 255 {
			continue
		}
		if len(adapters) > 0 && !isSameSubnet24(gw, adapters) {
			continue
		}
		out = append(out, gw)
	}
	return out
}

func probeGatewayPhonePort(ctx context.Context, gateways []string) string {
	for _, gw := range gateways {
		d := net.Dialer{Timeout: 450 * time.Millisecond}
		conn, err := d.DialContext(ctx, "tcp", fmt.Sprintf("%s:%d", gw, config.FilePort))
		if err == nil {
			_ = conn.Close()
			return gw
		}
	}
	return ""
}

func probeMountDrive(cfg *config.Config) MountProbeResult {
	drive := "Z:"
	if cfg != nil && cfg.MountDrive != "" {
		drive = cfg.MountDrive
	}
	mode := webdav.MountMode()
	if mode == "" || mode == "none" {
		mode = "未挂载"
	}
	res := MountProbeResult{
		Drive: drive,
		Mode:  mode,
	}
	done := make(chan error, 1)
	go func() {
		_, err := os.Stat(drive + `\`)
		done <- err
	}()
	select {
	case err := <-done:
		if err == nil {
			res.Accessible = true
		} else {
			res.Err = err.Error()
		}
	case <-time.After(1500 * time.Millisecond):
		res.Err = "访问盘符超时"
	}
	return res
}

// --- Helpers ---

func isPrivateIPv4(ip net.IP) bool {
	if ip[0] == 10 {
		return true
	}
	if ip[0] == 172 && ip[1] >= 16 && ip[1] <= 31 {
		return true
	}
	if ip[0] == 192 && ip[1] == 168 {
		return true
	}
	return false
}

func isFakeIPRange(ip net.IP) bool {
	// 198.18.0.0/15 is RFC 2544 benchmark range widely used by Clash/Mihomo/Sing-Box Fake-IP TUN.
	return ip != nil && ip[0] == 198 && (ip[1] == 18 || ip[1] == 19)
}

func isVPNOrTUNAdapter(a AdapterInfo) bool {
	if a.IfType == 131 { // IF_TYPE_TUNNEL
		return true
	}
	combined := strings.ToLower(a.Name + " " + a.Description)
	for _, kw := range []string{
		"meta tunnel", "wintun", "clash", "mihomo", "sing-box", "wireguard",
		"tailscale", "zerotier", "openvpn", "tap-windows", "nekoray", "v2ray",
		"anyconnect", "sangfor", "easyconnect", "shadowsocks", "outline", "vpn",
		"tunnel",
	} {
		if strings.Contains(combined, kw) {
			return true
		}
	}
	for _, ipStr := range a.IPv4s {
		if ip := net.ParseIP(ipStr).To4(); isFakeIPRange(ip) {
			return true
		}
	}
	return false
}

func isVirtualOrTunnelAdapter(a AdapterInfo) bool {
	if isVPNOrTUNAdapter(a) {
		return true
	}
	combined := strings.ToLower(a.Name + " " + a.Description)
	for _, kw := range []string{
		"vmware", "vmnet", "virtualbox", "vbox", "vethernet", "hyper-v",
		"wsl", "docker", "podman", "npcap", "bluetooth", "loopback", "virtual",
	} {
		if strings.Contains(combined, kw) {
			return true
		}
	}
	return false
}

func isSameSubnet24(peerIP string, adapters []AdapterInfo) bool {
	p := net.ParseIP(peerIP).To4()
	if p == nil {
		return false
	}
	for _, a := range adapters {
		if !a.Up || isVirtualOrTunnelAdapter(a) {
			continue
		}
		for _, ipStr := range a.IPv4s {
			ip := net.ParseIP(ipStr).To4()
			if ip != nil && ip[0] == p[0] && ip[1] == p[1] && ip[2] == p[2] {
				return true
			}
		}
	}
	return false
}

func formatLinkRate(rxBps, txBps uint64) string {
	fmtOne := func(bps uint64) string {
		if bps == 0 {
			return "-"
		}
		mbps := float64(bps) / 1_000_000.0
		if mbps >= 1000 {
			return fmt.Sprintf("%.1f Gbps", mbps/1000.0)
		}
		return fmt.Sprintf("%.0f Mbps", mbps)
	}
	if rxBps == txBps {
		return fmtOne(rxBps)
	}
	return fmt.Sprintf("下行 %s / 上行 %s", fmtOne(rxBps), fmtOne(txBps))
}

func simplifyNetErr(err error) string {
	if err == nil {
		return ""
	}
	s := err.Error()
	switch {
	case strings.Contains(s, "timeout") || strings.Contains(s, "deadline exceeded"):
		return "连接超时"
	case strings.Contains(s, "refused"):
		return "端口拒绝连接"
	case strings.Contains(s, "certificate") || strings.Contains(s, "tls"):
		return "mTLS 证书校验失败"
	default:
		if len(s) > 48 {
			return s[:48] + "..."
		}
		return s
	}
}
