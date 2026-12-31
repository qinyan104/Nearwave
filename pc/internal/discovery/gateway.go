package discovery

import (
	"bytes"
	"net"
	"os/exec"
	"strings"
	"syscall"
)

// DefaultGateways inspects Windows IPv4 routing table and returns unique default gateway IPs.
// When an Android phone shares a hotspot to this PC, the phone itself is typically the default gateway.
func DefaultGateways() []string {
	cmd := exec.Command("route", "print", "-4", "0.0.0.0")
	// Hide console window so background probes never flash a black cmd window.
	cmd.SysProcAttr = &syscall.SysProcAttr{
		HideWindow:    true,
		CreationFlags: 0x08000000, // CREATE_NO_WINDOW
	}
	out, err := cmd.Output()
	if err != nil {
		return nil
	}
	return parseWindowsRouteGateways(out)
}

func parseWindowsRouteGateways(output []byte) []string {
	seen := make(map[string]struct{})
	var result []string
	lines := strings.Split(string(bytes.ReplaceAll(output, []byte("\r\n"), []byte("\n"))), "\n")
	for _, line := range lines {
		fields := strings.Fields(line)
		// Expected IPv4 default route row: 0.0.0.0  0.0.0.0  <gateway>  <interface>  <metric>
		if len(fields) < 4 {
			continue
		}
		if fields[0] != "0.0.0.0" || fields[1] != "0.0.0.0" {
			continue
		}
		ip := net.ParseIP(fields[2])
		if ip == nil || ip.To4() == nil || ip.IsUnspecified() {
			continue
		}
		gw := ip.String()
		if _, ok := seen[gw]; !ok {
			seen[gw] = struct{}{}
			result = append(result, gw)
		}
	}
	return result
}
