package security

import (
	"crypto/ecdsa"
	"crypto/elliptic"
	"crypto/rand"
	"crypto/sha256"
	"crypto/tls"
	"crypto/x509"
	"crypto/x509/pkix"
	"encoding/hex"
	"encoding/pem"
	"errors"
	"fmt"
	"math/big"
	"os"
	"path/filepath"
	"time"
)

type DeviceIdentity struct {
	DeviceID    string
	Fingerprint string
	CertPEM     []byte
	KeyPEM      []byte
	Certificate tls.Certificate
}

// EnsureDeviceIdentity loads an existing ECDSA P-256 device certificate or creates a new one.
func EnsureDeviceIdentity(certPath, keyPath, commonName string) (*DeviceIdentity, error) {
	if _, err := os.Stat(certPath); err == nil {
		if _, err := os.Stat(keyPath); err == nil {
			return loadIdentity(certPath, keyPath)
		}
	}
	if err := os.MkdirAll(filepath.Dir(certPath), 0o700); err != nil {
		return nil, err
	}
	if err := os.MkdirAll(filepath.Dir(keyPath), 0o700); err != nil {
		return nil, err
	}

	priv, err := ecdsa.GenerateKey(elliptic.P256(), rand.Reader)
	if err != nil {
		return nil, fmt.Errorf("generate ecdsa key: %w", err)
	}

	serialLimit := new(big.Int).Lsh(big.NewInt(1), 128)
	serial, err := rand.Int(rand.Reader, serialLimit)
	if err != nil {
		return nil, fmt.Errorf("generate serial: %w", err)
	}

	now := time.Now()
	tmpl := &x509.Certificate{
		SerialNumber: serial,
		Subject: pkix.Name{
			CommonName:   commonName,
			Organization: []string{"PhoneSync-Local"},
		},
		NotBefore:             now.Add(-5 * time.Minute),
		NotAfter:              now.Add(5 * 365 * 24 * time.Hour),
		KeyUsage:              x509.KeyUsageDigitalSignature | x509.KeyUsageKeyEncipherment | x509.KeyUsageCertSign,
		ExtKeyUsage:           []x509.ExtKeyUsage{x509.ExtKeyUsageServerAuth, x509.ExtKeyUsageClientAuth},
		BasicConstraintsValid: true,
		IsCA:                  true,
	}

	derBytes, err := x509.CreateCertificate(rand.Reader, tmpl, tmpl, &priv.PublicKey, priv)
	if err != nil {
		return nil, fmt.Errorf("create certificate: %w", err)
	}

	keyBytes, err := x509.MarshalECPrivateKey(priv)
	if err != nil {
		return nil, fmt.Errorf("marshal private key: %w", err)
	}

	certPEM := pem.EncodeToMemory(&pem.Block{Type: "CERTIFICATE", Bytes: derBytes})
	keyPEM := pem.EncodeToMemory(&pem.Block{Type: "EC PRIVATE KEY", Bytes: keyBytes})

	if err := os.WriteFile(certPath, certPEM, 0o600); err != nil {
		return nil, err
	}
	if err := os.WriteFile(keyPath, keyPEM, 0o600); err != nil {
		return nil, err
	}
	return loadIdentity(certPath, keyPath)
}

func loadIdentity(certPath, keyPath string) (*DeviceIdentity, error) {
	certPEM, err := os.ReadFile(certPath)
	if err != nil {
		return nil, err
	}
	keyPEM, err := os.ReadFile(keyPath)
	if err != nil {
		return nil, err
	}
	tlsCert, err := tls.X509KeyPair(certPEM, keyPEM)
	if err != nil {
		return nil, err
	}
	if len(tlsCert.Certificate) == 0 {
		return nil, errors.New("empty certificate chain")
	}
	fp := FingerprintDER(tlsCert.Certificate[0])
	return &DeviceIdentity{
		DeviceID:    fp[:12],
		Fingerprint: fp,
		CertPEM:     certPEM,
		KeyPEM:      keyPEM,
		Certificate: tlsCert,
	}, nil
}

func FingerprintDER(der []byte) string {
	sum := sha256.Sum256(der)
	return hex.EncodeToString(sum[:])
}

func FingerprintPEM(certPEM []byte) (string, error) {
	block, _ := pem.Decode(certPEM)
	if block == nil {
		return "", errors.New("invalid PEM certificate")
	}
	if _, err := x509.ParseCertificate(block.Bytes); err != nil {
		return "", err
	}
	return FingerprintDER(block.Bytes), nil
}

// BuildMutualTLSConfig enforces TLS 1.3 and verifies peer certificate against pinned PEMs.
func BuildMutualTLSConfig(local *DeviceIdentity, trustedCertPEMs [][]byte) (*tls.Config, error) {
	pool := x509.NewCertPool()
	for _, pemBytes := range trustedCertPEMs {
		if ok := pool.AppendCertsFromPEM(pemBytes); !ok {
			return nil, errors.New("failed to append trusted peer certificate")
		}
	}
	return &tls.Config{
		MinVersion:   tls.VersionTLS13,
		Certificates: []tls.Certificate{local.Certificate},
		ClientAuth:   tls.RequireAndVerifyClientCert,
		ClientCAs:    pool,
		RootCAs:      pool,
		// Peer identity is strictly pinned by certificate rather than public DNS names.
		InsecureSkipVerify: false,
		VerifyPeerCertificate: func(rawCerts [][]byte, _ [][]*x509.Certificate) error {
			if len(rawCerts) == 0 {
				return errors.New("peer presented no certificate")
			}
			peerFP := FingerprintDER(rawCerts[0])
			for _, pemBytes := range trustedCertPEMs {
				trustedFP, err := FingerprintPEM(pemBytes)
				if err == nil && trustedFP == peerFP {
					return nil
				}
			}
			return fmt.Errorf("untrusted peer fingerprint: %s", peerFP[:12])
		},
	}, nil
}

// BuildClientTLSConfigPinned verifies the remote server strictly by its pinned certificate.
func BuildClientTLSConfigPinned(local *DeviceIdentity, serverCertPEM []byte) (*tls.Config, error) {
	trustedFP, err := FingerprintPEM(serverCertPEM)
	if err != nil {
		return nil, err
	}
	return &tls.Config{
		MinVersion:         tls.VersionTLS13,
		Certificates:       []tls.Certificate{local.Certificate},
		InsecureSkipVerify: true, // Manual certificate pinning performed in VerifyPeerCertificate below.
		VerifyPeerCertificate: func(rawCerts [][]byte, _ [][]*x509.Certificate) error {
			if len(rawCerts) == 0 {
				return errors.New("server presented no certificate")
			}
			if got := FingerprintDER(rawCerts[0]); got != trustedFP {
				return fmt.Errorf("server fingerprint mismatch: got %s want %s", got[:12], trustedFP[:12])
			}
			return nil
		},
	}, nil
}

// GeneratePairingCode generates a cryptographically random 6-digit pairing code.
func GeneratePairingCode() (string, error) {
	n, err := rand.Int(rand.Reader, big.NewInt(1_000_000))
	if err != nil {
		return "", err
	}
	return fmt.Sprintf("%06d", n.Int64()), nil
}
