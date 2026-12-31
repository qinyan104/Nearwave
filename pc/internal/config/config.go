package config

import (
	"os"
	"path/filepath"
)

const (
	MDNSServiceType  = "_phonesync._tcp.local."
	ControlPort      = 48190
	FilePort         = 48191
	LocalWebDAVPort  = 48192
	DefaultDrive     = "Z:"
	MaxClipboardSize = 10 * 1024 * 1024 // 10 MB
	EchoWindowMillis = 3000
)

type Config struct {
	DataDir      string
	CertPath     string
	KeyPath      string
	DBPath       string
	MountRootDir string
	WebDAVAddr   string
	MountDrive   string
}

func Default() (*Config, error) {
	baseDir := os.Getenv("LOCALAPPDATA")
	if baseDir == "" {
		var err error
		baseDir, err = os.Getwd()
		if err != nil {
			return nil, err
		}
	}
	dataDir := filepath.Join(baseDir, "PhoneSync")
	return ForDir(dataDir), nil
}

func ForDir(dataDir string) *Config {
	mountRoot := filepath.Join(dataDir, "mount")
	return &Config{
		DataDir:      dataDir,
		CertPath:     filepath.Join(dataDir, "certs", "device.crt.pem"),
		KeyPath:      filepath.Join(dataDir, "certs", "device.key.pem"),
		DBPath:       filepath.Join(dataDir, "phonesync.db"),
		MountRootDir: mountRoot,
		WebDAVAddr:   "127.0.0.1:48192",
		MountDrive:   DefaultDrive,
	}
}

func (c *Config) EnsureDirs() error {
	dirs := []string{
		c.DataDir,
		filepath.Dir(c.CertPath),
		filepath.Join(c.MountRootDir, "最近拍摄"),
		filepath.Join(c.MountRootDir, "全部相册"),
		filepath.Join(c.MountRootDir, "常用文件"),
	}
	for _, d := range dirs {
		if err := os.MkdirAll(d, 0o700); err != nil {
			return err
		}
	}
	return nil
}
