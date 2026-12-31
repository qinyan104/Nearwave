package syncsrv

import (
	"bytes"
	"crypto/sha256"
	"fmt"
	"io"
	"net/http"
	"net/http/httptest"
	"net/url"
	"os"
	"path/filepath"
	"testing"
)

func TestFsFileRangeResumeAndIntegrity(t *testing.T) {
	dir := t.TempDir()
	srcPath := filepath.Join(dir, "sample.bin")
	payload := make([]byte, 512*1024) // 512 KB
	for i := range payload {
		payload[i] = byte((i*31 + 17) & 0xff)
	}
	if err := os.WriteFile(srcPath, payload, 0o600); err != nil {
		t.Fatal(err)
	}
	wantHash := sha256.Sum256(payload)

	s := &Server{}
	mux := http.NewServeMux()
	mux.HandleFunc("/api/v1/fs/file", s.handleFsFile)
	ts := httptest.NewServer(mux)
	defer ts.Close()

	targetURL := ts.URL + "/api/v1/fs/file?path=" + url.QueryEscape(srcPath)
	splitAt := 196 * 1024

	// Part 1: bytes 0..(splitAt-1)
	req1, _ := http.NewRequest(http.MethodGet, targetURL, nil)
	req1.Header.Set("Range", fmt.Sprintf("bytes=0-%d", splitAt-1))
	resp1, err := http.DefaultClient.Do(req1)
	if err != nil {
		t.Fatal(err)
	}
	part1, _ := io.ReadAll(resp1.Body)
	resp1.Body.Close()
	if resp1.StatusCode != http.StatusPartialContent {
		t.Fatalf("expected 206 for part 1, got %d", resp1.StatusCode)
	}

	// Part 2: resume from splitAt to EOF
	req2, _ := http.NewRequest(http.MethodGet, targetURL, nil)
	req2.Header.Set("Range", fmt.Sprintf("bytes=%d-", splitAt))
	resp2, err := http.DefaultClient.Do(req2)
	if err != nil {
		t.Fatal(err)
	}
	part2, _ := io.ReadAll(resp2.Body)
	resp2.Body.Close()
	if resp2.StatusCode != http.StatusPartialContent {
		t.Fatalf("expected 206 for part 2, got %d", resp2.StatusCode)
	}

	reassembled := append(part1, part2...)
	gotHash := sha256.Sum256(reassembled)
	if !bytes.Equal(gotHash[:], wantHash[:]) {
		t.Fatalf("resumed file SHA-256 mismatch: len=%d want=%d", len(reassembled), len(payload))
	}
}

func BenchmarkFsFileDownload_16MB(b *testing.B) {
	dir := b.TempDir()
	srcPath := filepath.Join(dir, "bench16m.bin")
	payload := make([]byte, 16*1024*1024) // 16 MB
	if err := os.WriteFile(srcPath, payload, 0o600); err != nil {
		b.Fatal(err)
	}

	s := &Server{}
	mux := http.NewServeMux()
	mux.HandleFunc("/api/v1/fs/file", s.handleFsFile)
	ts := httptest.NewServer(mux)
	defer ts.Close()

	targetURL := ts.URL + "/api/v1/fs/file?path=" + url.QueryEscape(srcPath)
	b.SetBytes(int64(len(payload)))
	b.ResetTimer()
	for i := 0; i < b.N; i++ {
		resp, err := http.Get(targetURL)
		if err != nil {
			b.Fatal(err)
		}
		if _, err := io.Copy(io.Discard, resp.Body); err != nil {
			resp.Body.Close()
			b.Fatal(err)
		}
		resp.Body.Close()
	}
}
