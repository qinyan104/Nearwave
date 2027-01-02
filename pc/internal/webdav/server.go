package webdav

import (
	"fmt"
	"net/http"
	"os"
	"os/exec"
	"path/filepath"
	"strings"
	"sync"
	"syscall"
	"time"

	xwebdav "golang.org/x/net/webdav"
)

const rcloneRCAddr = "127.0.0.1:48196"

var (
	mountMu       sync.Mutex
	rcloneProc    *exec.Cmd
	lastMountMode = "none"
)

func NewHandler(rootDir string) http.Handler {
	return &xwebdav.Handler{
		Prefix:     "/",
		FileSystem: xwebdav.Dir(rootDir),
		LockSystem: xwebdav.NewMemLS(),
	}
}

func MountMode() string {
	mountMu.Lock()
	defer mountMu.Unlock()
	return lastMountMode
}

func hasWinFsp() bool {
	for _, p := range []string{
		`C:\Program Files (x86)\WinFsp`,
		`C:\Program Files\WinFsp`,
	} {
		if _, err := os.Stat(p); err == nil {
			return true
		}
	}
	return false
}

func findRclone() string {
	if p, err := exec.LookPath("rclone"); err == nil {
		return p
	}
	// Check common winget portable link locations when PATH hasn't refreshed yet.
	localApp := os.Getenv("LOCALAPPDATA")
	candidates := []string{
		filepath.Join(localApp, "Microsoft", "WinGet", "Links", "rclone.exe"),
	}
	if matches, err := filepath.Glob(filepath.Join(localApp, "Microsoft", "WinGet", "Packages", "Rclone.Rclone*", "*", "rclone.exe")); err == nil {
		candidates = append(candidates, matches...)
	}
	for _, c := range candidates {
		if _, err := os.Stat(c); err == nil {
			return c
		}
	}
	return ""
}

// MountDrive prefers WinFsp (via rclone mount) for unlimited file size and fast VFS caching,
// and falls back to Windows built-in WebDAV (`net use`) when WinFsp or rclone is unavailable.
func MountDrive(drive, addr string) error {
	url := fmt.Sprintf("http://%s/", strings.TrimRight(addr, "/"))

	// Clear any stale drive mapping left behind by a previous crashed/killed run.
	_ = UnmountDrive(drive)

	if hasWinFsp() {
		if rcloneBin := findRclone(); rcloneBin != "" {
			args := []string{
				"mount", ":webdav:", drive,
				"--webdav-url", url,
				"--webdav-vendor", "rclone",
				"--vfs-cache-mode", "off",
				"--vfs-read-chunk-streams", "0",
				"--vfs-read-chunk-size", "off",
				"--direct-io",
				"--dir-cache-time", "5s",
				"--attr-timeout", "3s",
				"--buffer-size", "32M",
				"--timeout", "5m",
				"--volname", "PhoneSync",
				"--no-checksum",
				"--rc",
				"--rc-addr", rcloneRCAddr,
				"--rc-no-auth",
			}
			cmd := exec.Command(rcloneBin, args...)
			cmd.SysProcAttr = &syscall.SysProcAttr{HideWindow: true}
			if err := cmd.Start(); err == nil {
				attachKillOnCloseJob(cmd.Process)
				mountMu.Lock()
				rcloneProc = cmd
				lastMountMode = "WinFsp (rclone)"
				mountMu.Unlock()
				return nil
			}
		}
	}

	// Fallback: built-in Windows WebClient WebDAV.
	cmd := exec.Command("net", "use", drive, url, "/persistent:no")
	cmd.SysProcAttr = &syscall.SysProcAttr{HideWindow: true}
	out, err := cmd.CombinedOutput()
	if err != nil {
		return fmt.Errorf("net use mount failed: %w: %s", err, strings.TrimSpace(string(out)))
	}
	mountMu.Lock()
	lastMountMode = "WebDAV (WebClient)"
	mountMu.Unlock()
	return nil
}

// ForgetVFSCache tells the local rclone mount RC endpoint to drop its VFS directory
// and attribute cache immediately (e.g., on phone connect/disconnect) so Explorer reflects
// online/offline state without waiting for --dir-cache-time to expire.
func ForgetVFSCache() {
	mountMu.Lock()
	active := rcloneProc != nil
	mountMu.Unlock()
	if !active {
		return
	}
	cli := &http.Client{Timeout: 600 * time.Millisecond}
	resp, err := cli.Post("http://"+rcloneRCAddr+"/vfs/forget", "application/json", strings.NewReader(`{}`))
	if err == nil && resp != nil {
		_ = resp.Body.Close()
	}
}

// UnmountDrive cleanly stops rclone (WinFsp) if running, or disconnects `net use`.
func UnmountDrive(drive string) error {
	mountMu.Lock()
	proc := rcloneProc
	rcloneProc = nil
	mountMu.Unlock()
	if proc != nil && proc.Process != nil {
		_ = proc.Process.Kill()
		_, _ = proc.Process.Wait()
	}
	cmd := exec.Command("net", "use", drive, "/delete", "/y")
	cmd.SysProcAttr = &syscall.SysProcAttr{HideWindow: true}
	_ = cmd.Run()
	return nil
}
