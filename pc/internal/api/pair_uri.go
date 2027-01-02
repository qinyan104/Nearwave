package api

import (
	"fmt"
	"image/color"
	"net"
	"net/url"
	"sort"
	"strings"

	qrcode "github.com/skip2/go-qrcode"
)

const DefaultPairPort = 48193

// LocalPrivateIPv4s returns active non-loopback RFC 1918 IPv4 addresses sorted
// by preference (192.168.x.x -> 172.16-31.x.x -> 10.x.x.x).
// Common virtual/VPN adapters (VMware, Hyper-V/WSL, VirtualBox, Docker, TUN/TAP, etc.)
// are skipped unless no physical private IPv4 adapter is found.
func LocalPrivateIPv4s() []string {
	ifaces, err := net.Interfaces()
	if err != nil {
		return nil
	}
	seenPhysical := make(map[string]struct{})
	seenAll := make(map[string]struct{})
	var physical, all []string
	for _, iface := range ifaces {
		if iface.Flags&net.FlagUp == 0 || iface.Flags&net.FlagLoopback != 0 {
			continue
		}
		addrs, err := iface.Addrs()
		if err != nil {
			continue
		}
		virtual := isVirtualInterfaceName(iface.Name)
		for _, a := range addrs {
			ipNet, ok := a.(*net.IPNet)
			if !ok {
				continue
			}
			ip := ipNet.IP.To4()
			if ip == nil || !isPrivateIPv4(ip) {
				continue
			}
			s := ip.String()
			if _, exists := seenAll[s]; !exists {
				seenAll[s] = struct{}{}
				all = append(all, s)
			}
			if !virtual {
				if _, exists := seenPhysical[s]; !exists {
					seenPhysical[s] = struct{}{}
					physical = append(physical, s)
				}
			}
		}
	}
	out := physical
	if len(out) == 0 {
		out = all
	}
	sort.Slice(out, func(i, j int) bool {
		pi, pj := ipv4Rank(out[i]), ipv4Rank(out[j])
		if pi != pj {
			return pi < pj
		}
		return out[i] < out[j]
	})
	return out
}

func isVirtualInterfaceName(name string) bool {
	low := strings.ToLower(name)
	for _, kw := range []string{
		"vmware", "vmnet", "virtualbox", "vbox", "vethernet", "hyper-v",
		"wsl", "docker", "podman", "tailscale", "zerotier", "wireguard",
		"clash", "mihomo", "sing-box", "tun", "tap", "npcap", "bluetooth",
		"loopback",
	} {
		if strings.Contains(low, kw) {
			return true
		}
	}
	return false
}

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

func ipv4Rank(s string) int {
	switch {
	case strings.HasPrefix(s, "192.168."):
		return 0
	case strings.HasPrefix(s, "172."):
		return 1
	case strings.HasPrefix(s, "10."):
		return 2
	default:
		return 3
	}
}

// BuildPairURI encodes pairing connection parameters into a compact URI that
// keeps QR codes low-density and fast to scan on mobile cameras.
func BuildPairURI(ip string, port int, code string, fingerprint string) string {
	ip = strings.TrimSpace(ip)
	code = strings.TrimSpace(code)
	if ip == "" || code == "" {
		return ""
	}
	if port <= 0 {
		port = DefaultPairPort
	}
	q := url.Values{}
	q.Set("ip", ip)
	q.Set("port", fmt.Sprintf("%d", port))
	q.Set("code", code)
	if fp := strings.TrimSpace(fingerprint); fp != "" {
		if len(fp) > 16 {
			fp = fp[:16]
		}
		q.Set("fp", fp)
	}
	return "nearwave://pair?" + q.Encode()
}

// EncodePairQRPNG renders a classic dark-on-light QR code PNG for the given pairing URI.
func EncodePairQRPNG(uri string, size int) ([]byte, error) {
	if strings.TrimSpace(uri) == "" {
		return nil, fmt.Errorf("empty pair uri")
	}
	if size <= 0 {
		size = 256
	}
	return qrcode.Encode(uri, qrcode.Medium, size)
}

// EncodePairQRGlassPNG renders a borderless pure-white QR code on a transparent background
// for dark translucent glass / Acrylic surfaces (paired with Android MIXED_SCAN decoding).
func EncodePairQRGlassPNG(uri string, size int) ([]byte, error) {
	if strings.TrimSpace(uri) == "" {
		return nil, fmt.Errorf("empty pair uri")
	}
	if size <= 0 {
		size = 256
	}
	q, err := qrcode.New(uri, qrcode.Medium)
	if err != nil {
		return nil, err
	}
	q.DisableBorder = true
	q.BackgroundColor = color.Transparent
	q.ForegroundColor = color.NRGBA{R: 255, G: 255, B: 255, A: 242}
	return q.PNG(size)
}
