package api

import (
	"fmt"
	"net"
	"net/url"
	"sort"
	"strings"

	qrcode "github.com/skip2/go-qrcode"
)

const DefaultPairPort = 48193

// LocalPrivateIPv4s returns active non-loopback RFC 1918 IPv4 addresses sorted
// by preference (192.168.x.x -> 172.16-31.x.x -> 10.x.x.x).
func LocalPrivateIPv4s() []string {
	ifaces, err := net.Interfaces()
	if err != nil {
		return nil
	}
	seen := make(map[string]struct{})
	var out []string
	for _, iface := range ifaces {
		if iface.Flags&net.FlagUp == 0 || iface.Flags&net.FlagLoopback != 0 {
			continue
		}
		addrs, err := iface.Addrs()
		if err != nil {
			continue
		}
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
			if _, exists := seen[s]; !exists {
				seen[s] = struct{}{}
				out = append(out, s)
			}
		}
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

// EncodePairQRPNG renders a QR code PNG for the given pairing URI.
func EncodePairQRPNG(uri string, size int) ([]byte, error) {
	if strings.TrimSpace(uri) == "" {
		return nil, fmt.Errorf("empty pair uri")
	}
	if size <= 0 {
		size = 256
	}
	return qrcode.Encode(uri, qrcode.Medium, size)
}
