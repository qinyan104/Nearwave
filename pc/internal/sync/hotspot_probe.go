package syncsrv

import (
	"crypto/tls"
	"encoding/json"
	"encoding/pem"
	"fmt"
	"net"
	"net/http"
	"net/url"
	"strings"
	"time"

	"phonesync-pc/internal/config"
	"phonesync-pc/internal/discovery"
	"phonesync-pc/internal/security"
)

type pcHelloResult int

const (
	pcHelloFailed pcHelloResult = iota
	pcHelloAccepted
	pcHelloPaused
)

// StartHotspotAutoReconnect periodically probes private IPv4 default gateways (phone hotspot)
// while no peer is connected, with exponential backoff so corporate/home WiFi is never hammered.
// When the default gateway changes (e.g. user switches to phone hotspot), backoff resets immediately.
func (s *Server) StartHotspotAutoReconnect(stop <-chan struct{}) {
	go func() {
		const (
			minDelay = 8 * time.Second
			maxDelay = 90 * time.Second
			maxTries = 4 // stop probing unchanged non-hotspot gateway until network changes
		)

		var (
			lastGatewayKey string
			failCount      int
			delay          = minDelay
			timer          = time.NewTimer(3 * time.Second)
		)
		defer timer.Stop()

		probeOnce := func() time.Duration {
			connected, _, _, _ := s.ActivePeerInfo()
			if connected {
				failCount = 0
				delay = minDelay
				return 15 * time.Second
			}
			devs, err := s.store.ListTrustedDevices()
			if err != nil || len(devs) == 0 {
				return 30 * time.Second
			}
			gws := filterPrivateGateways(discovery.DefaultGateways())
			if len(gws) == 0 {
				lastGatewayKey = ""
				failCount = 0
				delay = minDelay
				return 15 * time.Second
			}

			gwKey := strings.Join(gws, ",")
			if gwKey != lastGatewayKey {
				// Network / hotspot changed: reset backoff so switching to hotspot reconnects quickly.
				lastGatewayKey = gwKey
				failCount = 0
				delay = minDelay
			}
			if failCount >= maxTries {
				// Same gateway didn't answer: stay quiet on company/home WiFi and just watch for gateway changes.
				return 20 * time.Second
			}

			probedAny := false
			for _, gw := range gws {
				localIP := localIPForTarget(gw)
				if localIP == "" {
					continue
				}
				for _, dev := range devs {
					if s.IsManuallyDisconnected(dev.DeviceID) {
						continue
					}
					certPEM, err := s.store.GetTrustedDeviceCert(dev.DeviceID)
					if err != nil || len(certPEM) == 0 {
						continue
					}
					probedAny = true
					switch sendPcHello(s.id, certPEM, gw, localIP) {
					case pcHelloAccepted:
						failCount = 0
						delay = minDelay
						return 15 * time.Second
					case pcHelloPaused:
						s.MarkPeerManualDisconnected(dev.DeviceID)
						return 30 * time.Second
					}
				}
			}
			if !probedAny {
				// All paired devices are explicitly disconnected; stay quiet until user reconnects.
				return 20 * time.Second
			}

			failCount++
			next := delay
			delay *= 2
			if delay > maxDelay {
				delay = maxDelay
			}
			return next
		}

		for {
			select {
			case <-stop:
				return
			case <-timer.C:
				next := probeOnce()
				timer.Reset(next)
			}
		}
	}()
}

func filterPrivateGateways(gws []string) []string {
	var out []string
	for _, gw := range gws {
		ip := net.ParseIP(gw)
		if ip == nil || ip.To4() == nil {
			continue
		}
		if ip.IsPrivate() {
			out = append(out, gw)
		}
	}
	return out
}

func localIPForTarget(targetIP string) string {
	conn, err := net.DialTimeout("udp4", net.JoinHostPort(targetIP, "48191"), 500*time.Millisecond)
	if err != nil {
		return ""
	}
	defer conn.Close()
	ua, ok := conn.LocalAddr().(*net.UDPAddr)
	if !ok || ua.IP == nil {
		return ""
	}
	return ua.IP.String()
}

func sendPcHello(id *security.DeviceIdentity, peerCertPEM []byte, gwIP, pcIP string) pcHelloResult {
	block, _ := pem.Decode(peerCertPEM)
	if block == nil {
		return pcHelloFailed
	}
	expectedFP := security.FingerprintDER(block.Bytes)
	tlsCfg := &tls.Config{
		MinVersion:         tls.VersionTLS13,
		Certificates:       []tls.Certificate{id.Certificate},
		InsecureSkipVerify: true,
		VerifyConnection: func(cs tls.ConnectionState) error {
			if len(cs.PeerCertificates) == 0 {
				return fmt.Errorf("missing peer cert")
			}
			if security.FingerprintDER(cs.PeerCertificates[0].Raw) != expectedFP {
				return fmt.Errorf("peer cert fingerprint mismatch")
			}
			return nil
		},
	}
	cli := &http.Client{
		Timeout: 1200 * time.Millisecond,
		Transport: &http.Transport{
			TLSClientConfig: tlsCfg,
		},
	}
	endpoint := fmt.Sprintf("https://%s:%d/api/v1/control/pc-hello?ip=%s", gwIP, config.FilePort, url.QueryEscape(pcIP))
	req, err := http.NewRequest(http.MethodPost, endpoint, nil)
	if err != nil {
		return pcHelloFailed
	}
	resp, err := cli.Do(req)
	if err != nil {
		return pcHelloFailed
	}
	defer resp.Body.Close()
	if resp.StatusCode != http.StatusOK {
		return pcHelloFailed
	}
	var payload struct {
		OK     bool `json:"ok"`
		Paused bool `json:"paused"`
	}
	if err := json.NewDecoder(resp.Body).Decode(&payload); err == nil && payload.Paused {
		return pcHelloPaused
	}
	return pcHelloAccepted
}
