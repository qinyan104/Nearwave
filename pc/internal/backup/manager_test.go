package backup

import (
	"bytes"
	"encoding/json"
	"fmt"
	"net/http"
	"net/http/httptest"
	"net/url"
	"os"
	"path/filepath"
	"strconv"
	"strings"
	"testing"
	"time"
)

func TestResolveDestPathAndSanitize(t *testing.T) {
	tmp := t.TempDir()
	dest, err := ResolveDestPath(tmp, "DCIM/Camera/IMG_20270102.jpg")
	if err != nil {
		t.Fatalf("unexpected err: %v", err)
	}
	want := filepath.Join(tmp, "DCIM", "Camera", "IMG_20270102.jpg")
	if dest != want {
		t.Fatalf("got %q want %q", dest, want)
	}

	if _, err := ResolveDestPath(tmp, "../evil.txt"); err == nil {
		t.Fatalf("expected traversal rejection")
	}

	got := SanitizeRelPaths([]string{"/DCIM\\Camera/", "dcim/camera", "../bad", "Pictures/Screenshots"})
	if len(got) != 2 || got[0] != "DCIM/Camera" || got[1] != "Pictures/Screenshots" {
		t.Fatalf("unexpected sanitized paths: %v", got)
	}

	empty := SanitizeRelPaths(nil)
	raw, _ := json.Marshal(empty)
	if string(raw) != "[]" {
		t.Fatalf("expected empty slice JSON [], got %s", string(raw))
	}
}

func TestIncrementalBackupStrategy2AndResumableLargeFile(t *testing.T) {
	tmpData := t.TempDir()
	tmpDest := t.TempDir()

	smallPayload := []byte("hello-lossless-photo-bytes-1234567890")
	// 9 MB payload to exercise the >= 8MB Range resumable path!
	largePayload := bytes.Repeat([]byte("ABCDEFGH01234567"), (9<<20)/16)
	origModMs := time.Date(2026, 11, 15, 14, 30, 0, 0, time.UTC).UnixMilli()

	files := map[string][]byte{
		"DCIM/Camera/IMG_001.jpg":       smallPayload,
		"DCIM/Camera/VID_4K_001.mp4":    largePayload,
		"Pictures/Screenshots/shot.png": []byte("png-bytes"),
	}

	ts := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		switch r.URL.Path {
		case "/api/v1/fs/walk":
			folder := r.URL.Query().Get("path")
			var out []WalkEntry
			for rel, data := range files {
				if strings.HasPrefix(rel, folder+"/") {
					out = append(out, WalkEntry{RelPath: rel, Size: int64(len(data)), ModMs: origModMs})
				}
			}
			_ = json.NewEncoder(w).Encode(out)
		case "/api/v1/fs/file":
			rel := r.URL.Query().Get("path")
			data, ok := files[rel]
			if !ok {
				http.NotFound(w, r)
				return
			}
			rng := r.Header.Get("Range")
			if strings.HasPrefix(rng, "bytes=") {
				parts := strings.Split(strings.TrimPrefix(rng, "bytes="), "-")
				start, _ := strconv.ParseInt(parts[0], 10, 64)
				end := int64(len(data)) - 1
				if len(parts) > 1 && parts[1] != "" {
					end, _ = strconv.ParseInt(parts[1], 10, 64)
				}
				if end >= int64(len(data)) {
					end = int64(len(data)) - 1
				}
				w.Header().Set("Content-Range", fmt.Sprintf("bytes %d-%d/%d", start, end, len(data)))
				w.WriteHeader(http.StatusPartialContent)
				_, _ = w.Write(data[start : end+1])
				return
			}
			w.WriteHeader(http.StatusOK)
			_, _ = w.Write(data)
		default:
			http.NotFound(w, r)
		}
	}))
	defer ts.Close()

	u, _ := url.Parse(ts.URL)
	host := u.Hostname()
	port, _ := strconv.Atoi(u.Port())

	mgr := NewManager(tmpData, nil, nil, func() (string, string, []byte, bool) {
		return "phone-1", host, nil, true
	}, nil)
	mgr.filePort = port
	mgr.httpClient = func(_ []byte) (*http.Client, error) { return ts.Client(), nil }

	_, err := mgr.UpdateConfig(Config{
		TargetDir:     tmpDest,
		SelectedPaths: []string{"DCIM/Camera", "Pictures/Screenshots"},
		AutoOnConnect: false,
	})
	if err != nil {
		t.Fatalf("update config failed: %v", err)
	}

	// Pre-seed a 2 MB partial file for the 9 MB video to verify Range resume!
	vidDest := filepath.Join(tmpDest, "DCIM", "Camera", "VID_4K_001.mp4")
	if err := os.MkdirAll(filepath.Dir(vidDest), 0o755); err != nil {
		t.Fatal(err)
	}
	if err := os.WriteFile(vidDest+partSuffix, largePayload[:2<<20], 0o644); err != nil {
		t.Fatal(err)
	}

	waitDone := func() Status {
		deadline := time.Now().Add(10 * time.Second)
		for time.Now().Before(deadline) {
			st := mgr.Status()
			if st.State == "completed" || st.State == "error" || st.State == "cancelled" {
				return st
			}
			time.Sleep(25 * time.Millisecond)
		}
		t.Fatalf("backup timed out, status=%+v", mgr.Status())
		return Status{}
	}

	// Run 1: pulls all 3 files (resuming the 9 MB video from byte 2MB).
	if err := mgr.Start(); err != nil {
		t.Fatalf("start run 1 failed: %v", err)
	}
	st1 := waitDone()
	if st1.State != "completed" || st1.CopiedFiles != 3 || st1.FailedFiles != 0 {
		t.Fatalf("unexpected run 1 status: %+v", st1)
	}
	gotVid, err := os.ReadFile(vidDest)
	if err != nil || !bytes.Equal(gotVid, largePayload) {
		t.Fatalf("resumed video bytes mismatch (err=%v, len=%d)", err, len(gotVid))
	}
	info, _ := os.Stat(filepath.Join(tmpDest, "DCIM", "Camera", "IMG_001.jpg"))
	if info.ModTime().UTC().UnixMilli() != origModMs {
		t.Fatalf("expected original mtime %d preserved, got %d", origModMs, info.ModTime().UTC().UnixMilli())
	}

	// Run 2: all 3 exist on disk -> 0 copied, 3 skipped.
	if err := mgr.Start(); err != nil {
		t.Fatalf("start run 2 failed: %v", err)
	}
	st2 := waitDone()
	if st2.State != "completed" || st2.CopiedFiles != 0 || st2.SkippedFiles != 3 {
		t.Fatalf("expected 3 skipped on run 2, got %+v", st2)
	}

	// Run 3 (Strategy 2 auto-heal): delete IMG_001.jpg from PC disk -> must re-pull only that 1 file.
	imgDest := filepath.Join(tmpDest, "DCIM", "Camera", "IMG_001.jpg")
	if err := os.Remove(imgDest); err != nil {
		t.Fatal(err)
	}
	if err := mgr.Start(); err != nil {
		t.Fatalf("start run 3 failed: %v", err)
	}
	st3 := waitDone()
	if st3.State != "completed" || st3.CopiedFiles != 1 || st3.SkippedFiles != 2 {
		t.Fatalf("expected Strategy 2 auto-heal 1 copied / 2 skipped, got %+v", st3)
	}
	if gotImg, err := os.ReadFile(imgDest); err != nil || !bytes.Equal(gotImg, smallPayload) {
		t.Fatalf("auto-healed image mismatch: err=%v", err)
	}

	// Run 4 (same-size edit detection via mtime): modify content with exact same length & newer mtime -> must re-pull!
	editedPayload := []byte("HELLO-EDITED-NOTES-BYTES-1234567890!!")
	if len(editedPayload) != len(smallPayload) {
		t.Fatalf("test setup: expected identical byte length")
	}
	files["DCIM/Camera/IMG_001.jpg"] = editedPayload
	origModMs += 10_000 // +10s newer mtime
	if err := mgr.Start(); err != nil {
		t.Fatalf("start run 4 failed: %v", err)
	}
	st4 := waitDone()
	if st4.State != "completed" || st4.CopiedFiles != 3 {
		// All 3 mock entries share origModMs, so bumping origModMs by 10s updates all 3
		t.Fatalf("expected mtime bump to trigger re-pull, got %+v", st4)
	}
	if gotEdited, err := os.ReadFile(imgDest); err != nil || !bytes.Equal(gotEdited, editedPayload) {
		t.Fatalf("expected same-size edited file to be updated atomically")
	}
}
