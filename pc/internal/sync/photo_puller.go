package syncsrv

import (
	"fmt"
	"io"
	"net/http"
	"net/url"
	"os"
	"path/filepath"
	"strings"
	"time"

	"phonesync-pc/internal/config"
	"phonesync-pc/internal/protocol"
	"phonesync-pc/internal/security"
)

var winIllegalReplacer = strings.NewReplacer(
	"\\", "_",
	"/", "_",
	":", "：",
	"*", "_",
	"?", "？",
	"\"", "'",
	"<", "《",
	">", "》",
	"|", "_",
)

// SanitizeFileName removes path separators and characters disallowed on Windows filesystems.
func SanitizeFileName(name string) string {
	base := filepath.Base(strings.TrimSpace(name))
	if base == "" || base == "." || base == ".." {
		return fmt.Sprintf("photo_%d.bin", time.Now().UnixMilli())
	}
	clean := winIllegalReplacer.Replace(base)
	clean = strings.TrimRight(clean, ". ")
	if clean == "" {
		return fmt.Sprintf("photo_%d.bin", time.Now().UnixMilli())
	}
	return clean
}

// PullHotPhoto fetches a newly captured photo from the phone over pinned mTLS
// and writes it atomically into <MountRootDir>\最近拍摄\<sanitizedName>.
func PullHotPhoto(
	pcID *security.DeviceIdentity,
	peerCertPEM []byte,
	peerIP string,
	mountRootDir string,
	photo protocol.PhotoPayload,
) (string, error) {
	tlsCfg, err := security.BuildClientTLSConfigPinned(pcID, peerCertPEM)
	if err != nil {
		return "", err
	}
	client := &http.Client{
		Timeout:   60 * time.Second,
		Transport: &http.Transport{TLSClientConfig: tlsCfg},
	}

	endpoint := fmt.Sprintf("https://%s:%d/api/v1/files/blob?path=%s", peerIP, config.FilePort, url.QueryEscape(photo.RelPath))
	resp, err := client.Get(endpoint)
	if err != nil {
		return "", err
	}
	defer resp.Body.Close()
	if resp.StatusCode != http.StatusOK && resp.StatusCode != http.StatusPartialContent {
		return "", fmt.Errorf("fetch hot photo failed: http %d", resp.StatusCode)
	}

	hotDir := filepath.Join(mountRootDir, "最近拍摄")
	if err := os.MkdirAll(hotDir, 0o700); err != nil {
		return "", err
	}
	safeName := SanitizeFileName(photo.FileName)
	destPath := filepath.Join(hotDir, safeName)
	tmpPath := destPath + ".part"

	f, err := os.OpenFile(tmpPath, os.O_CREATE|os.O_WRONLY|os.O_TRUNC, 0o600)
	if err != nil {
		return "", err
	}
	if _, err := io.Copy(f, resp.Body); err != nil {
		_ = f.Close()
		_ = os.Remove(tmpPath)
		return "", err
	}
	if err := f.Close(); err != nil {
		_ = os.Remove(tmpPath)
		return "", err
	}
	if err := os.Rename(tmpPath, destPath); err != nil {
		_ = os.Remove(tmpPath)
		return "", err
	}
	return destPath, nil
}
