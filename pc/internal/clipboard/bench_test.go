package clipboard

import (
	"bytes"
	"encoding/binary"
	"fmt"
	"testing"
	"time"
)

func makeSyntheticDIB(w, h int) []byte {
	dib := make([]byte, 40+w*h*4)
	binary.LittleEndian.PutUint32(dib[0:4], 40)
	binary.LittleEndian.PutUint32(dib[4:8], uint32(w))
	binary.LittleEndian.PutUint32(dib[8:12], uint32(h))
	binary.LittleEndian.PutUint16(dib[12:14], 1)
	binary.LittleEndian.PutUint16(dib[14:16], 32)
	// Fill with a non-trivial gradient so PNG compression exercises realistic work.
	off := 40
	for y := 0; y < h; y++ {
		for x := 0; x < w; x++ {
			idx := off + (y*w+x)*4
			dib[idx] = byte((x + y) & 0xff)
			dib[idx+1] = byte((y * 2) & 0xff)
			dib[idx+2] = byte((x * 3) & 0xff)
			dib[idx+3] = 255
		}
	}
	return dib
}

func BenchmarkContentHash_1KB(b *testing.B) {
	payload := bytes.Repeat([]byte("nearwave-clipboard-"), 60)
	b.SetBytes(int64(len(payload)))
	b.ResetTimer()
	for i := 0; i < b.N; i++ {
		_ = ContentHash("text/plain", payload)
	}
}

func BenchmarkContentHash_1MB(b *testing.B) {
	payload := bytes.Repeat([]byte("0123456789abcdef"), 64*1024)
	b.SetBytes(int64(len(payload)))
	b.ResetTimer()
	for i := 0; i < b.N; i++ {
		_ = ContentHash("image/png", payload)
	}
}

func BenchmarkEchoGuard_MarkAndCheck(b *testing.B) {
	g := NewEchoGuard(3 * time.Second)
	hashes := make([]string, 64)
	for i := range hashes {
		hashes[i] = fmt.Sprintf("hash-%02d", i)
	}
	b.ResetTimer()
	for i := 0; i < b.N; i++ {
		h := hashes[i&63]
		g.MarkIncoming(h)
		_ = g.ShouldSuppress(h)
	}
}

func BenchmarkDibToPNG_1080p(b *testing.B) {
	dib := makeSyntheticDIB(1920, 1080)
	b.SetBytes(int64(len(dib)))
	b.ResetTimer()
	for i := 0; i < b.N; i++ {
		if _, err := DibToPNG(dib); err != nil {
			b.Fatal(err)
		}
	}
}
