package autostart

import (
	"fmt"
	"os"
	"os/exec"
	"path/filepath"
	"strings"
	"syscall"
)

const (
	regKey    = `HKCU\Software\Microsoft\Windows\CurrentVersion\Run`
	valueName = "PhoneSync"
)

// IsEnabled checks whether PhoneSync is registered under HKCU Run without flashing a console window.
func IsEnabled() bool {
	cmd := exec.Command("reg", "query", regKey, "/v", valueName)
	cmd.SysProcAttr = &syscall.SysProcAttr{HideWindow: true}
	return cmd.Run() == nil
}

// SetEnabled enables or disables launching the current executable on Windows sign-in.
func SetEnabled(enable bool) error {
	if !enable {
		cmd := exec.Command("reg", "delete", regKey, "/v", valueName, "/f")
		cmd.SysProcAttr = &syscall.SysProcAttr{HideWindow: true}
		out, err := cmd.CombinedOutput()
		if err != nil {
			// Ignore error when value does not exist.
			if strings.Contains(string(out), "unable to find") || strings.Contains(string(out), "找不到") {
				return nil
			}
			return fmt.Errorf("disable autostart: %w: %s", err, strings.TrimSpace(string(out)))
		}
		return nil
	}
	exe, err := os.Executable()
	if err != nil {
		return err
	}
	val := resolveAutostartCommand(exe)
	cmd := exec.Command("reg", "add", regKey, "/v", valueName, "/t", "REG_SZ", "/d", val, "/f")
	cmd.SysProcAttr = &syscall.SysProcAttr{HideWindow: true}
	out, err := cmd.CombinedOutput()
	if err != nil {
		return fmt.Errorf("enable autostart: %w: %s", err, strings.TrimSpace(string(out)))
	}
	return nil
}

// resolveAutostartCommand prefers the WinUI 3 tray shell (PhoneSync.exe) so
// Windows login shows the tray icon instead of launching only the headless daemon.
func resolveAutostartCommand(daemonExe string) string {
	dir := filepath.Dir(daemonExe)
	candidates := []string{
		filepath.Join(dir, "PhoneSync.exe"),
		filepath.Join(dir, "..", "pc-winui", "bin", "Release", "net8.0-windows10.0.19041.0", "win-x64", "PhoneSync.exe"),
	}
	for _, c := range candidates {
		abs, err := filepath.Abs(c)
		if err != nil {
			continue
		}
		if info, err := os.Stat(abs); err == nil && !info.IsDir() {
			return fmt.Sprintf(`"%s"`, abs)
		}
	}
	return fmt.Sprintf(`"%s" tray`, daemonExe)
}
