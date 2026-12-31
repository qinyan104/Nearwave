package clipboard

import (
	"bytes"
	"encoding/binary"
	"image/png"
	"os"
	"path/filepath"
	"testing"
	"time"
)

func TestDibToPNG32Bit(t *testing.T) {
	// 2x2 32-bit BI_RGB DIB (bottom-up)
	w, h := 2, 2
	dib := make([]byte, 40+w*h*4)
	binary.LittleEndian.PutUint32(dib[0:4], 40)
	binary.LittleEndian.PutUint32(dib[4:8], uint32(w))
	binary.LittleEndian.PutUint32(dib[8:12], uint32(h))
	binary.LittleEndian.PutUint16(dib[12:14], 1)
	binary.LittleEndian.PutUint16(dib[14:16], 32)
	// Bottom row pixel (0,1) -> pure red in BGRA
	off := 40
	dib[off+2] = 255 // R
	dib[off+3] = 255 // A

	data, err := DibToPNG(dib)
	if err != nil {
		t.Fatalf("DibToPNG failed: %v", err)
	}
	img, err := png.Decode(bytes.NewReader(data))
	if err != nil {
		t.Fatalf("png.Decode failed: %v", err)
	}
	if img.Bounds().Dx() != 2 || img.Bounds().Dy() != 2 {
		t.Fatalf("unexpected bounds: %v", img.Bounds())
	}
	r, g, b, _ := img.At(0, 1).RGBA()
	if r>>8 != 255 || g>>8 != 0 || b>>8 != 0 {
		t.Fatalf("expected red at (0,1), got (%d,%d,%d)", r>>8, g>>8, b>>8)
	}
}

func TestPruneDir(t *testing.T) {
	dir := t.TempDir()
	old := filepath.Join(dir, "old.png")
	fresh := filepath.Join(dir, "fresh.png")
	_ = os.WriteFile(old, make([]byte, 100), 0o600)
	_ = os.WriteFile(fresh, make([]byte, 100), 0o600)
	oldTime := time.Now().Add(-40 * 24 * time.Hour)
	_ = os.Chtimes(old, oldTime, oldTime)

	PruneDir(dir, 150, 30*24*time.Hour)
	if _, err := os.Stat(old); !os.IsNotExist(err) {
		t.Fatal("expected expired file to be pruned")
	}
	if _, err := os.Stat(fresh); err != nil {
		t.Fatal("expected fresh file to remain")
	}
}
