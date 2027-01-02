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

// EncodePairQRGlassPNG renders a 512px anti-aliased liquid-connected QR code with a
// translucent sky-blue-to-frosted-white gradient and centered Nearwave twin-squircle wave emblem.
// Uses High (30%) error correction so the centered emblem leaves generous scan margin.
func EncodePairQRGlassPNG(uri string, size int) ([]byte, error) {
	if strings.TrimSpace(uri) == "" {
		return nil, fmt.Errorf("empty pair uri")
	}
	if size <= 0 {
		size = 512
	}
	q, err := qrcode.New(uri, qrcode.High)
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
	const maxAlpha = 212.0 // ~83% frosted translucency (lets Acrylic breathe through while scanning reliably)

	// Carve a centered ~21% square clearance for the Nearwave emblem (~4.4% area, well within 30% High ECC).
	centerHalf := float64(n) * 0.115
	centerMid := float64(n) * 0.5
	inLogoHole := func(r, c int) bool {
		return math.Abs(float64(r)+0.5-centerMid) < centerHalf &&
			math.Abs(float64(c)+0.5-centerMid) < centerHalf
	}
	inFinder := func(r, c int) bool {
		return (r < 7 && c < 7) || (r < 7 && c >= n-7) || (r >= n-7 && c < 7)
	}
	isActiveData := func(r, c int) bool {
		if r < 0 || c < 0 || r >= n || c >= n {
			return false
		}
		if inFinder(r, c) || inLogoHole(r, c) {
			return false
		}
		return bm[r][c]
	}

	// Diagonal frosted sky-blue (#7DD3FC) -> ice pearl (#CCECFF) -> silky white (#F8FBFF)
	gradRGB := func(x, y int) (uint8, uint8, uint8) {
		t := (float64(x) + float64(y)) / (2.0 * float64(size))
		if t < 0 {
			t = 0
		} else if t > 1 {
			t = 1
		}
		var r, g, b float64
		if t < 0.55 {
			u := t / 0.55
			r = 125 + (204-125)*u
			g = 211 + (236-211)*u
			b = 252 + (255-252)*u
		} else {
			u := (t - 0.55) / 0.45
			r = 204 + (248-204)*u
			g = 236 + (251-236)*u
			b = 255
		}
		return uint8(math.Round(r)), uint8(math.Round(g)), uint8(math.Round(b))
	}

	// Signed distance to a rounded box with independent per-corner radii (rTL, rTR, rBR, rBL).
	sdVarRoundBox := func(px, py, cx, cy, hx, hy, rTL, rTR, rBR, rBL float64) float64 {
		dx := px - cx
		dy := py - cy
		var rad float64
		if dx < 0 {
			if dy < 0 {
				rad = rTL
			} else {
				rad = rBL
			}
		} else {
			if dy < 0 {
				rad = rTR
			} else {
				rad = rBR
			}
		}
		qx := math.Abs(dx) - (hx - rad)
		qy := math.Abs(dy) - (hy - rad)
		ox := math.Max(qx, 0)
		oy := math.Max(qy, 0)
		return math.Hypot(ox, oy) + math.Min(math.Max(qx, qy), 0) - rad
	}

	blendGradPixel := func(x, y int, cov float64, alphaScale float64) {
		if x < 0 || y < 0 || x >= size || y >= size || cov <= 0 {
			return
		}
		if cov > 1 {
			cov = 1
		}
		a := uint8(math.Round(cov * maxAlpha * alphaScale))
		cur := img.NRGBAAt(x, y)
		if a > cur.A {
			r, g, b := gradRGB(x, y)
			img.SetNRGBA(x, y, color.NRGBA{R: r, G: g, B: b, A: a})
		}
	}

	// 1. Draw 3 smooth rounded finder eyes (7x7 outer ring + 3x3 inner rounded core).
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
				rOut := 1.95 * cell
				rHole := 1.10 * cell
				rIn := 0.90 * cell
				dOuter := sdVarRoundBox(px, py, cx, cy, 3.5*cell, 3.5*cell, rOut, rOut, rOut, rOut)
				dHole := sdVarRoundBox(px, py, cx, cy, 2.5*cell, 2.5*cell, rHole, rHole, rHole, rHole)
				dRing := math.Max(dOuter, -dHole)
				dInner := sdVarRoundBox(px, py, cx, cy, 1.5*cell, 1.5*cell, rIn, rIn, rIn, rIn)
				d := math.Min(dRing, dInner)
				if cov := 0.5 - d; cov > 0 {
					blendGradPixel(x, y, cov, 1.0)
				}
			}
		}
	}

	// 2. Draw liquid-connected data modules: connected edges merge seamlessly, exposed corners round smoothly.
	edgeInset := 0.055 * cell
	cornerRad := 0.42 * cell
	for r := 0; r < n; r++ {
		for c := 0; c < n; c++ {
			if !isActiveData(r, c) {
				continue
			}
			hasT := isActiveData(r-1, c)
			hasB := isActiveData(r+1, c)
			hasL := isActiveData(r, c-1)
			hasR := isActiveData(r, c+1)

			left := float64(c) * cell
			right := float64(c+1) * cell
			top := float64(r) * cell
			bottom := float64(r+1) * cell
			if !hasL {
				left += edgeInset
			} else {
				left -= 0.01 * cell
			}
			if !hasR {
				right -= edgeInset
			} else {
				right += 0.01 * cell
			}
			if !hasT {
				top += edgeInset
			} else {
				top -= 0.01 * cell
			}
			if !hasB {
				bottom -= edgeInset
			} else {
				bottom += 0.01 * cell
			}

			cx := 0.5 * (left + right)
			cy := 0.5 * (top + bottom)
			hx := 0.5 * (right - left)
			hy := 0.5 * (bottom - top)

			rTL, rTR, rBR, rBL := 0.0, 0.0, 0.0, 0.0
			if !hasT && !hasL {
				rTL = cornerRad
			}
			if !hasT && !hasR {
				rTR = cornerRad
			}
			if !hasB && !hasR {
				rBR = cornerRad
			}
			if !hasB && !hasL {
				rBL = cornerRad
			}

			x0 := int(math.Floor(left)) - 1
			y0 := int(math.Floor(top)) - 1
			x1 := int(math.Ceil(right)) + 1
			y1 := int(math.Ceil(bottom)) + 1
			for y := y0; y <= y1; y++ {
				py := float64(y) + 0.5
				for x := x0; x <= x1; x++ {
					px := float64(x) + 0.5
					d := sdVarRoundBox(px, py, cx, cy, hx, hy, rTL, rTR, rBR, rBL)
					if cov := 0.5 - d; cov > 0 {
						blendGradPixel(x, y, cov, 1.0)
					}
				}
			}
		}
	}

	// 3. Draw centered Nearwave emblem (twin overlapping rounded squircles bisected by a smooth sine wave).
	mid := float64(size) * 0.5
	emHalf := float64(size) * 0.095
	sqHalf := emHalf * 0.62
	sqRad := sqHalf * 0.34
	shiftX := emHalf * 0.34
	shiftY := emHalf * 0.16
	waveAmp := emHalf * 0.28
	waveHalfThick := emHalf * 0.11

	lx0 := int(math.Floor(mid-emHalf)) - 2
	ly0 := int(math.Floor(mid-emHalf)) - 2
	lx1 := int(math.Ceil(mid+emHalf)) + 2
	ly1 := int(math.Ceil(mid+emHalf)) + 2
	for y := ly0; y <= ly1; y++ {
		py := float64(y) + 0.5
		for x := lx0; x <= lx1; x++ {
			px := float64(x) + 0.5
			// Wave cutout: smooth sine wave flowing horizontally across both squircles
			nx := (px - mid) / emHalf
			waveY := mid - waveAmp*math.Sin(nx*math.Pi*1.15)
			// Approximate distance to sine curve using local slope correction
			slope := -waveAmp * (math.Pi * 1.15 / emHalf) * math.Cos(nx*math.Pi*1.15)
			dWave := math.Abs(py-waveY) / math.Hypot(1.0, slope)
			waveCut := waveHalfThick - dWave // > 0 inside wave gap

			dSq1 := sdVarRoundBox(px, py, mid-shiftX, mid-shiftY, sqHalf, sqHalf, sqRad, sqRad, sqRad, sqRad)
			dSq2 := sdVarRoundBox(px, py, mid+shiftX, mid+shiftY, sqHalf, sqHalf, sqRad, sqRad, sqRad, sqRad)

			// Back squircle (bottom-right, softer translucent sky-blue)
			cov2 := math.Min(0.5-dSq2, 0.5-waveCut)
			if cov2 > 0 {
				blendGradPixel(x, y, cov2, 0.62)
			}
			// Front squircle (top-left, crisp bright frosted white-blue)
			cov1 := math.Min(0.5-dSq1, 0.5-waveCut)
			if cov1 > 0 {
				blendGradPixel(x, y, cov1, 1.0)
			}
		}
	}

	var buf bytes.Buffer
	if err := png.Encode(&buf, img); err != nil {
		return nil, err
	}
	return buf.Bytes(), nil
}
