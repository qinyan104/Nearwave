//go:build windows

package diag

import (
	"bytes"
	"context"
	"net"
	"os"
	"os/exec"
	"strings"
	"syscall"
	"time"
	"unsafe"

	"golang.org/x/sys/windows"
	"golang.org/x/sys/windows/registry"
)

// collectAdapters queries Windows IP Helper GetAdaptersAddresses in <5ms (no admin/location required).
func collectAdapters() []AdapterInfo {
	flags := uint32(windows.GAA_FLAG_INCLUDE_PREFIX)
	var size uint32 = 32 * 1024
	buf := make([]byte, size)
	for {
		err := windows.GetAdaptersAddresses(windows.AF_INET, flags, 0, (*windows.IpAdapterAddresses)(unsafe.Pointer(&buf[0])), &size)
		if err == windows.ERROR_BUFFER_OVERFLOW {
			buf = make([]byte, size)
			continue
		}
		if err != nil {
			return collectAdaptersFallback()
		}
		break
	}

	var out []AdapterInfo
	for aa := (*windows.IpAdapterAddresses)(unsafe.Pointer(&buf[0])); aa != nil; aa = aa.Next {
		if aa.IfType == windows.IF_TYPE_SOFTWARE_LOOPBACK {
			continue
		}
		info := AdapterInfo{
			Name:        windows.UTF16PtrToString(aa.FriendlyName),
			Description: windows.UTF16PtrToString(aa.Description),
			IfType:      aa.IfType,
			Up:          aa.OperStatus == windows.IfOperStatusUp,
			RxBps:       aa.ReceiveLinkSpeed,
			TxBps:       aa.TransmitLinkSpeed,
		}
		for ua := aa.FirstUnicastAddress; ua != nil; ua = ua.Next {
			sa, err := ua.Address.Sockaddr.Sockaddr()
			if err != nil {
				continue
			}
			if sa4, ok := sa.(*syscall.SockaddrInet4); ok {
				ip := net.IP(sa4.Addr[:]).String()
				info.IPv4s = append(info.IPv4s, ip)
			}
		}
		out = append(out, info)
	}
	return out
}

func collectAdaptersFallback() []AdapterInfo {
	ifaces, err := net.Interfaces()
	if err != nil {
		return nil
	}
	var out []AdapterInfo
	for _, iface := range ifaces {
		if iface.Flags&net.FlagLoopback != 0 {
			continue
		}
		info := AdapterInfo{
			Name: iface.Name,
			Up:   iface.Flags&net.FlagUp != 0,
		}
		if addrs, err := iface.Addrs(); err == nil {
			for _, a := range addrs {
				if ipNet, ok := a.(*net.IPNet); ok {
					if ip4 := ipNet.IP.To4(); ip4 != nil {
						info.IPv4s = append(info.IPv4s, ip4.String())
					}
				}
			}
		}
		out = append(out, info)
	}
	return out
}

func collectProxyInfo() ProxyInfo {
	var info ProxyInfo
	k, err := registry.OpenKey(registry.CURRENT_USER, `Software\Microsoft\Windows\CurrentVersion\Internet Settings`, registry.QUERY_VALUE)
	if err == nil {
		defer k.Close()
		if v, _, err := k.GetIntegerValue("ProxyEnable"); err == nil {
			info.SystemEnabled = v != 0
		}
		if s, _, err := k.GetStringValue("ProxyServer"); err == nil {
			info.SystemServer = strings.TrimSpace(s)
		}
		if s, _, err := k.GetStringValue("ProxyOverride"); err == nil {
			info.SystemOverride = strings.TrimSpace(s)
		}
	}
	for _, env := range []string{"ALL_PROXY", "HTTPS_PROXY", "HTTP_PROXY", "all_proxy", "https_proxy", "http_proxy"} {
		if v := strings.TrimSpace(os.Getenv(env)); v != "" {
			info.EnvProxy = v
			break
		}
	}
	return info
}

func collectFirewallInfo(ctx context.Context) FirewallInfo {
	cctx, cancel := context.WithTimeout(ctx, 2500*time.Millisecond)
	defer cancel()

	// Use chcp 65001 so netsh outputs UTF-8 reliably on Chinese/English Windows alike.
	profOut, err := runHiddenCmd(cctx, "cmd", "/c", "chcp 65001 >nul && netsh advfirewall show currentprofile")
	if err != nil {
		return FirewallInfo{QueryErr: err.Error()}
	}
	fw := parseFirewallProfileOutput(profOut)

	rulesOut, err := runHiddenCmd(cctx, "cmd", "/c", "chcp 65001 >nul && netsh advfirewall firewall show rule name=all dir=in")
	if err == nil {
		matched := parseFirewallInboundAllowRules(rulesOut)
		fw.HasNearwaveRule = len(matched) > 0
		fw.MatchedRules = matched
	}
	return fw
}

func runHiddenCmd(ctx context.Context, name string, args ...string) (string, error) {
	cmd := exec.CommandContext(ctx, name, args...)
	cmd.SysProcAttr = &syscall.SysProcAttr{
		HideWindow:    true,
		CreationFlags: 0x08000000, // CREATE_NO_WINDOW
	}
	out, err := cmd.Output()
	return string(bytes.ReplaceAll(out, []byte("\r\n"), []byte("\n"))), err
}

func parseFirewallProfileOutput(out string) FirewallInfo {
	var fw FirewallInfo
	low := strings.ToLower(out)
	switch {
	case strings.Contains(out, "公用") || strings.Contains(low, "public profile"):
		fw.Profile = "public"
	case strings.Contains(out, "专用") || strings.Contains(low, "private profile"):
		fw.Profile = "private"
	case strings.Contains(out, "域") || strings.Contains(low, "domain profile"):
		fw.Profile = "domain"
	default:
		fw.Profile = "unknown"
	}

	for _, line := range strings.Split(out, "\n") {
		trim := strings.TrimSpace(line)
		trimLow := strings.ToLower(trim)
		if strings.HasPrefix(trim, "状态") || strings.HasPrefix(trimLow, "state") {
			if strings.Contains(trim, "启用") || strings.Contains(trimLow, "on") {
				fw.Enabled = true
			}
		}
		if strings.Contains(trimLow, "blockinbound") {
			fw.BlockInbound = true
		}
	}
	return fw
}

// parseFirewallInboundAllowRules scans `netsh advfirewall firewall show rule name=all dir=in` output
// and returns enabled Allow rule names that match Nearwave / PhoneSync or ports 48190/48193.
func parseFirewallInboundAllowRules(out string) []string {
	seen := map[string]struct{}{}
	var matched []string

	var curName string
	var curEnabled, curAllow, curMatches bool
	flush := func() {
		if curName != "" && curEnabled && curAllow && curMatches {
			if _, ok := seen[curName]; !ok {
				seen[curName] = struct{}{}
				matched = append(matched, curName)
			}
		}
	}

	for _, rawLine := range strings.Split(out, "\n") {
		line := strings.TrimSpace(rawLine)
		if line == "" {
			continue
		}
		if strings.HasPrefix(line, "规则名称:") || strings.HasPrefix(strings.ToLower(line), "rule name:") {
			flush()
			curName = strings.TrimSpace(strings.SplitN(line, ":", 2)[1])
			curEnabled = false
			curAllow = false
			curMatches = false
			nameLow := strings.ToLower(curName)
			if strings.Contains(nameLow, "phonesync") || strings.Contains(nameLow, "nearwave") {
				curMatches = true
			}
			continue
		}
		if curName == "" {
			continue
		}
		low := strings.ToLower(line)
		if strings.HasPrefix(line, "已启用:") || strings.HasPrefix(low, "enabled:") {
			val := strings.ToLower(strings.TrimSpace(strings.SplitN(line, ":", 2)[1]))
			curEnabled = val == "yes" || val == "是"
		} else if strings.HasPrefix(line, "操作:") || strings.HasPrefix(low, "action:") {
			val := strings.ToLower(strings.TrimSpace(strings.SplitN(line, ":", 2)[1]))
			curAllow = val == "allow" || val == "允许"
		} else if strings.HasPrefix(line, "本地端口:") || strings.HasPrefix(low, "localport:") {
			if strings.Contains(line, "48190") || strings.Contains(line, "48193") {
				curMatches = true
			}
		} else if strings.HasPrefix(line, "程序:") || strings.HasPrefix(low, "program:") {
			if strings.Contains(low, "phonesync") || strings.Contains(low, "nearwave") {
				curMatches = true
			}
		}
	}
	flush()
	return matched
}
