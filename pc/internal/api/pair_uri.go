package api

import (
	"bytes"
	"fmt"
	"image"
	"image/color"
	"image/png"
	"math"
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

// EncodePairQRGlassPNG renders an anti-aliased, softly rounded, semi-transparent frosted white
// QR code on a transparent background for dark translucent glass / Acrylic surfaces
// (paired with Android MIXED_SCAN decoding).
func EncodePairQRGlassPNG(uri string, size int) ([]byte, error) {
	if strings.TrimSpace(uri) == "" {
		return nil, fmt.Errorf("empty pair uri")
	}
	if size <= 0 {
		size = 512
	}
	q, err := qrcode.New(uri, qrcode.Medium)
	if err != nil {
		return nil, err
	}
	q.DisableBorder = true
	bm := q.Bitmap()
	n := len(bm)
	if n == 0 {
		return nil, fmt.Errorf("empty qr bitmap")
	}

	img := image.NewNRGBA(image.Rect(0, 0, size, size))
	cell := float64(size) / float64(n)
	const maxAlpha = 186.0 // ~73% translucent frosted glass white

	inFinder := func(r, c int) bool {
		return (r < 7 && c < 7) || (r < 7 && c >= n-7) || (r >= n-7 && c < 7)
	}

	// Signed distance to axis-aligned rounded box centered at (cx, cy) with half-sizes (hx, hy) and corner radius rad.
	sdRoundBox := func(px, py, cx, cy, hx, hy, rad float64) float64 {
		qx := math.Abs(px-cx) - (hx - rad)
		qy := math.Abs(py-cy) - (hy - rad)
		ox := math.Max(qx, 0)
		oy := math.Max(qy, 0)
		return math.Hypot(ox, oy) + math.Min(math.Max(qx, qy), 0) - rad
	}

	blendPixel := func(x, y int, cov float64) {
		if x < 0 || y < 0 || x >= size || y >= size || cov <= 0 {
			return
		}
		if cov > 1 {
			cov = 1
		}
		a := uint8(math.Round(cov * maxAlpha))
		cur := img.NRGBAAt(x, y)
		if a > cur.A {
			img.SetNRGBA(x, y, color.NRGBA{R: 255, G: 255, B: 255, A: a})
		}
	}

	// Draw 3 smooth rounded finder eyes (7x7 outer ring + 3x3 inner rounded square).
	finders := [][2]int{{0, 0}, {0, n - 7}, {n - 7, 0}}
	for _, f := range finders {
		cx := (float64(f[1]) + 3.5) * cell
		cy := (float64(f[0]) + 3.5) * cell
		x0 := int(math.Floor(float64(f[1])*cell)) - 1
		y0 := int(math.Floor(float64(f[0])*cell)) - 1
		x1 := int(math.Ceil(float64(f[1]+7)*cell)) + 1
		y1 := int(math.Ceil(float64(f[0]+7)*cell)) + 1
		for y := y0; y <= y1; y++ {
			py := float64(y) + 0.5
			for x := x0; x <= x1; x++ {
				px := float64(x) + 0.5
				dOuter := sdRoundBox(px, py, cx, cy, 3.5*cell, 3.5*cell, 1.85*cell)
				dHole := sdRoundBox(px, py, cx, cy, 2.5*cell, 2.5*cell, 1.05*cell)
				dRing := math.Max(dOuter, -dHole)
				dInner := sdRoundBox(px, py, cx, cy, 1.5*cell, 1.5*cell, 0.85*cell)
				d := math.Min(dRing, dInner)
				cov := 0.5 - d
				if cov > 0 {
					blendPixel(x, y, cov)
				}
			}
		}
	}

	// Draw softly rounded data modules with subtle spacing for crisp frosted-glass texture.
	halfMod := 0.44 * cell
	modRad := 0.24 * cell
	for r := 0; r < n; r++ {
		for c := 0; c < n; c++ {
			if !bm[r][c] || inFinder(r, c) {
				continue
			}
			cx := (float64(c) + 0.5) * cell
			cy := (float64(r) + 0.5) * cell
			x0 := int(math.Floor(cx-halfMod)) - 1
			y0 := int(math.Floor(cy-halfMod)) - 1
			x1 := int(math.Ceil(cx+halfMod)) + 1
			y1 := int(math.Ceil(cy+halfMod)) + 1
			for y := y0; y <= y1; y++ {
				py := float64(y) + 0.5
				for x := x0; x <= x1; x++ {
					px := float64(x) + 0.5
					d := sdRoundBox(px, py, cx, cy, halfMod, halfMod, modRad)
					cov := 0.5 - d
					if cov > 0 {
						blendPixel(x, y, cov)
					}
				}
			}
		}
	}

	var buf bytes.Buffer
	if err := png.Encode(&buf, img); err != nil {
		return nil, err
	}
	return buf.Bytes(), nil
}
