package syncsrv

import (
	"bytes"
	"crypto/sha256"
	"encoding/json"
	"fmt"
	"net/http"
	"net/http/httptest"
	"net/url"
	"os"
	"path/filepath"
	"testing"
)

func TestFsFileResumableUploadAndConflict(t *testing.T) {
	dir := t.TempDir()
	destPath := filepath.Join(dir, "uploaded.bin")
	payload := make([]byte, 256*1024)
	for i := range payload {
		payload[i] = byte((i*13 + 7) & 0xff)
	}
	wantHash := sha256.Sum256(payload)
	total := len(payload)
	splitAt := 100 * 1024

	s := &Server{}
	mux := http.NewServeMux()
	mux.HandleFunc("/api/v1/fs/file", s.handleFsFile)
	mux.HandleFunc("/api/v1/fs/upload-status", s.handleFsUploadStatus)
	ts := httptest.NewServer(mux)
	defer ts.Close()

	encPath := url.QueryEscape(destPath)

	// 1. Upload first chunk (0..splitAt)
	req1, _ := http.NewRequest(http.MethodPut, fmt.Sprintf("%s/api/v1/fs/file?path=%s&offset=0&total=%d", ts.URL, encPath, total), bytes.NewReader(payload[:splitAt]))
	resp1, err := http.DefaultClient.Do(req1)
	if err != nil {
		t.Fatal(err)
	}
	resp1.Body.Close()
	if resp1.StatusCode != http.StatusOK {
		t.Fatalf("part 1 expected 200, got %d", resp1.StatusCode)
	}

	// 2. Check upload-status returns exact receivedBytes
	stResp, err := http.Get(fmt.Sprintf("%s/api/v1/fs/upload-status?path=%s", ts.URL, encPath))
	if err != nil {
		t.Fatal(err)
	}
	var stBody struct {
		ReceivedBytes int `json:"receivedBytes"`
	}
	_ = json.NewDecoder(stResp.Body).Decode(&stBody)
	stResp.Body.Close()
	if stBody.ReceivedBytes != splitAt {
		t.Fatalf("expected receivedBytes=%d, got %d", splitAt, stBody.ReceivedBytes)
	}

	// 3. Mismatched offset must return 409 Conflict
	badReq, _ := http.NewRequest(http.MethodPut, fmt.Sprintf("%s/api/v1/fs/file?path=%s&offset=%d&total=%d", ts.URL, encPath, splitAt+123, total), bytes.NewReader(payload[splitAt:]))
	badResp, err := http.DefaultClient.Do(badReq)
	if err != nil {
		t.Fatal(err)
	}
	badResp.Body.Close()
	if badResp.StatusCode != http.StatusConflict {
		t.Fatalf("expected 409 Conflict on bad offset, got %d", badResp.StatusCode)
	}

	// 4. Resume from exact offset to completion
	req2, _ := http.NewRequest(http.MethodPut, fmt.Sprintf("%s/api/v1/fs/file?path=%s&offset=%d&total=%d", ts.URL, encPath, splitAt, total), bytes.NewReader(payload[splitAt:]))
	resp2, err := http.DefaultClient.Do(req2)
	if err != nil {
		t.Fatal(err)
	}
	resp2.Body.Close()
	if resp2.StatusCode != http.StatusOK {
		t.Fatalf("part 2 expected 200, got %d", resp2.StatusCode)
	}

	gotBytes, err := os.ReadFile(destPath)
	if err != nil {
		t.Fatal(err)
	}
	gotHash := sha256.Sum256(gotBytes)
	if !bytes.Equal(gotHash[:], wantHash[:]) {
		t.Fatalf("uploaded file SHA-256 mismatch")
	}
}
