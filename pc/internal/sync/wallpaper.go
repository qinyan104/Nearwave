package syncsrv

import (
	"bytes"
	"crypto/sha256"
	"encoding/hex"
	"image"
	"image/draw"
	"image/jpeg"
	_ "image/png"
	"io"
	"net/http"
	"os"
	"os/exec"
	"path/filepath"
	"strings"
	"sync"
	"time"
)

const (
	maxWallpaperThumbWidth = 360
	maxPeerWallpaperBytes  = 512 * 1024
)

type wallpaperCache struct {
	mu      sync.Mutex
	srcPath string
	modTime time.Time
	size    int64
	etag    string
	data    []byte
}

var pcWallpaperCache wallpaperCache

func (s *Server) SetDataDir(dir string) {
	s.mu.Lock()
	s.dataDir = dir
	s.mu.Unlock()
}

func (s *Server) PeerWallpaperPath() string {
	s.mu.Lock()
	dir := s.dataDir
	s.mu.Unlock()
	if dir == "" {
		dir = os.TempDir()
	}
	return filepath.Join(dir, "peer_wallpaper.jpg")
}

func (s *Server) handleRemoteWallpaper(w http.ResponseWriter, r *http.Request) {
	switch r.Method {
	case http.MethodGet:
		data, etag, err := loadPCWallpaperThumb()
		if err != nil || len(data) == 0 {
			http.Error(w, "wallpaper unavailable", http.StatusNotFound)
			return
		}
		if match := r.Header.Get("If-None-Match"); match != "" && match == etag {
			w.WriteHeader(http.StatusNotModified)
			return
		}
		w.Header().Set("Content-Type", "image/jpeg")
		w.Header().Set("ETag", etag)
		w.Header().Set("Cache-Control", "no-cache")
		w.WriteHeader(http.StatusOK)
		_, _ = w.Write(data)

	case http.MethodPost:
		body, err := io.ReadAll(io.LimitReader(r.Body, maxPeerWallpaperBytes+1))
		if err != nil || len(body) == 0 {
			http.Error(w, "invalid body", http.StatusBadRequest)
			return
		}
		if len(body) > maxPeerWallpaperBytes {
			http.Error(w, "wallpaper too large", http.StatusRequestEntityTooLarge)
			return
		}
		if !isJPEGOrPNG(body) {
			http.Error(w, "unsupported image format", http.StatusUnsupportedMediaType)
			return
		}
		dest := s.PeerWallpaperPath()
		if err := os.MkdirAll(filepath.Dir(dest), 0o700); err != nil {
			http.Error(w, "storage error", http.StatusInternalServerError)
			return
		}
		tmp := dest + ".tmp"
		if err := os.WriteFile(tmp, body, 0o600); err != nil {
			http.Error(w, "write error", http.StatusInternalServerError)
			return
		}
		if err := os.Rename(tmp, dest); err != nil {
			_ = os.Remove(tmp)
			http.Error(w, "commit error", http.StatusInternalServerError)
			return
		}
		w.Header().Set("Content-Type", "application/json")
		_, _ = w.Write([]byte(`{"ok":true}`))

	default:
		http.Error(w, "method not allowed", http.StatusMethodNotAllowed)
	}
}

func isJPEGOrPNG(b []byte) bool {
	if len(b) >= 3 && b[0] == 0xFF && b[1] == 0xD8 && b[2] == 0xFF {
		return true
	}
	if len(b) >= 8 && string(b[:8]) == "\x89PNG\r\n\x1a\n" {
		return true
	}
	return false
}

func windowsWallpaperPath() string {
	if appData := os.Getenv("APPDATA"); appData != "" {
		transcoded := filepath.Join(appData, "Microsoft", "Windows", "Themes", "TranscodedWallpaper")
		if info, err := os.Stat(transcoded); err == nil && info.Size() > 0 {
			return transcoded
		}
	}
	// Fallback: query HKCU\Control Panel\Desktop\WallPaper
	out, err := exec.Command("reg", "query", `HKCU\Control Panel\Desktop`, "/v", "WallPaper").Output()
	if err != nil {
		return ""
	}
	for _, line := range strings.Split(string(out), "\n") {
		if strings.Contains(line, "REG_SZ") {
			parts := strings.SplitN(line, "REG_SZ", 2)
			if len(parts) == 2 {
				p := strings.TrimSpace(parts[1])
				if info, statErr := os.Stat(p); statErr == nil && info.Size() > 0 {
					return p
				}
			}
		}
	}
	return ""
}

func loadPCWallpaperThumb() ([]byte, string, error) {
	path := windowsWallpaperPath()
	if path == "" {
		return nil, "", os.ErrNotExist
	}
	info, err := os.Stat(path)
	if err != nil {
		return nil, "", err
	}

	pcWallpaperCache.mu.Lock()
	if pcWallpaperCache.srcPath == path &&
		pcWallpaperCache.modTime.Equal(info.ModTime()) &&
		pcWallpaperCache.size == info.Size() &&
		len(pcWallpaperCache.data) > 0 {
		data, etag := pcWallpaperCache.data, pcWallpaperCache.etag
		pcWallpaperCache.mu.Unlock()
		return data, etag, nil
	}
	pcWallpaperCache.mu.Unlock()

	raw, err := os.ReadFile(path)
	if err != nil {
		return nil, "", err
	}
	img, _, err := image.Decode(bytes.NewReader(raw))
	if err != nil {
		return nil, "", err
	}

	thumb := resizeMaxWidth(img, maxWallpaperThumbWidth)
	var buf bytes.Buffer
	if err := jpeg.Encode(&buf, thumb, &jpeg.Options{Quality: 82}); err != nil {
		return nil, "", err
	}
	out := buf.Bytes()
	sum := sha256.Sum256(out)
	etag := `"` + hex.EncodeToString(sum[:8]) + `"`

	pcWallpaperCache.mu.Lock()
	pcWallpaperCache.srcPath = path
	pcWallpaperCache.modTime = info.ModTime()
	pcWallpaperCache.size = info.Size()
	pcWallpaperCache.etag = etag
	pcWallpaperCache.data = out
	pcWallpaperCache.mu.Unlock()
	return out, etag, nil
}

// resizeMaxWidth downscales an image with fast bilinear interpolation (zero external dependencies).
func resizeMaxWidth(src image.Image, maxW int) image.Image {
	b := src.Bounds()
	sw, sh := b.Dx(), b.Dy()
	if sw <= 0 || sh <= 0 {
		return src
	}
	if sw <= maxW {
		dst := image.NewRGBA(image.Rect(0, 0, sw, sh))
		draw.Draw(dst, dst.Bounds(), src, b.Min, draw.Src)
		return dst
	}
	dw := maxW
	dh := sh * dw / sw
	if dh < 1 {
		dh = 1
	}
	dst := image.NewRGBA(image.Rect(0, 0, dw, dh))
	for y := 0; y < dh; y++ {
		sy := b.Min.Y + y*sh/dh
		for x := 0; x < dw; x++ {
			sx := b.Min.X + x*sw/dw
			dst.Set(x, y, src.At(sx, sy))
		}
	}
	return dst
}
