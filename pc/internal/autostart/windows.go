package autostart

import (
	"fmt"
	"os"
	"os/exec"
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
	val := fmt.Sprintf(`"%s" tray`, exe)
	cmd := exec.Command("reg", "add", regKey, "/v", valueName, "/t", "REG_SZ", "/d", val, "/f")
	cmd.SysProcAttr = &syscall.SysProcAttr{HideWindow: true}
	out, err := cmd.CombinedOutput()
	if err != nil {
		return fmt.Errorf("enable autostart: %w: %s", err, strings.TrimSpace(string(out)))
	}
	return nil
}
