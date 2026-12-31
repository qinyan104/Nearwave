package discovery

import (
	"fmt"
	"log"
	"net"
	"strings"
)

const (
	// LanDiscoveryPort is used for quiet on-demand UDP discovery on home WiFi.
	LanDiscoveryPort = 48194
	DiscoverPrefix   = "PHONESYNC_DISCOVER_V1 "
	ResponsePrefix   = "PHONESYNC_HERE_V1 "
)

// ParseDiscoverPacket returns the requester device ID if data is a valid PhoneSync discovery probe.
func ParseDiscoverPacket(data []byte) (string, bool) {
	msg := strings.TrimSpace(string(data))
	if !strings.HasPrefix(msg, DiscoverPrefix) {
		return "", false
	}
	id := strings.TrimSpace(strings.TrimPrefix(msg, DiscoverPrefix))
	if len(id) < 6 || len(id) > 64 || strings.ContainsAny(id, " \t\r\n") {
		return "", false
	}
	return id, true
}

// StartLanResponder passively listens on UDP :48194 and replies ONLY (via unicast)
// to already-paired device IDs. Unpaired probes and random scanners get complete silence.
func StartLanResponder(pcDeviceID string, controlPort int, isTrusted func(deviceID string) bool) {
	go func() {
		addr := &net.UDPAddr{IP: net.IPv4zero, Port: LanDiscoveryPort}
		conn, err := net.ListenUDP("udp4", addr)
		if err != nil {
			log.Printf("[Discovery] UDP responder unavailable: %v", err)
			return
		}
		defer conn.Close()
		log.Printf("[Discovery] Quiet UDP responder listening on :%d", LanDiscoveryPort)

		buf := make([]byte, 256)
		for {
			n, remote, err := conn.ReadFromUDP(buf)
			if err != nil {
				return
			}
			reqID, ok := ParseDiscoverPacket(buf[:n])
			if !ok || !isTrusted(reqID) {
				continue
			}
			reply := fmt.Sprintf("%s%s %d", ResponsePrefix, pcDeviceID, controlPort)
			_, _ = conn.WriteToUDP([]byte(reply), remote)
		}
	}()
}
