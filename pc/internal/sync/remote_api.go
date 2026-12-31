package syncsrv

import (
	"encoding/json"
	"fmt"
	"io"
	"net/http"
	"os"
	"path/filepath"
	"runtime"
	"sort"
	"strconv"
	"strings"
	"time"

	"phonesync-pc/internal/clipboard"
	"phonesync-pc/internal/config"
)

type RemoteClipboardItem struct {
	ID        int64  `json:"id"`
	IsPhone   bool   `json:"isPhone"`
	Mime      string `json:"mime"`
	Text      string `json:"text"`
	SizeBytes int64  `json:"sizeBytes"`
	Pinned    bool   `json:"pinned"`
	UpdatedAt int64  `json:"updatedAt"`
}

type DriveInfo struct {
	Name string `json:"name"`
	Path string `json:"path"`
}

type FsEntry struct {
	Name    string `json:"name"`
	Path    string `json:"path"`
	IsDir   bool   `json:"isDir"`
	Size    int64  `json:"size"`
	ModTime int64  `json:"modTime"`
}

func (s *Server) registerRemoteAPIs(mux *http.ServeMux) {
	mux.HandleFunc("/api/v1/clipboard", s.handleRemoteClipboard)
	mux.HandleFunc("/api/v1/clipboard/media", s.handleRemoteClipboardMedia)
	mux.HandleFunc("/api/v1/clipboard/pin", s.handleRemoteClipboardPin)
	mux.HandleFunc("/api/v1/clipboard/delete", s.handleRemoteClipboardDelete)
	mux.HandleFunc("/api/v1/fs/drives", s.handleFsDrives)
	mux.HandleFunc("/api/v1/fs/list", s.handleFsList)
	mux.HandleFunc("/api/v1/fs/file", s.handleFsFile)
	mux.HandleFunc("/api/v1/fs/upload-status", s.handleFsUploadStatus)
	mux.HandleFunc("/api/v1/fs/mkdir", s.handleFsMkdir)
	mux.HandleFunc("/api/v1/fs/entry", s.handleFsEntry)
	mux.HandleFunc("/api/v1/drop", s.handleQuickDrop)
}

func writeAPIJSON(w http.ResponseWriter, code int, v any) {
	w.Header().Set("Content-Type", "application/json; charset=utf-8")
	w.WriteHeader(code)
	_ = json.NewEncoder(w).Encode(v)
}

func (s *Server) handleRemoteClipboard(w http.ResponseWriter, r *http.Request) {
	if r.Method != http.MethodGet {
		http.Error(w, "method not allowed", http.StatusMethodNotAllowed)
		return
	}
	q := strings.TrimSpace(r.URL.Query().Get("q"))
	src := r.URL.Query().Get("source")
	limit := 100
	if l, err := strconv.Atoi(r.URL.Query().Get("limit")); err == nil && l > 0 && l <= 300 {
		limit = l
	}
	rows, err := s.store.SearchClipboard(q, limit)
	if err != nil {
		writeAPIJSON(w, http.StatusInternalServerError, map[string]string{"error": err.Error()})
		return
	}
	out := make([]RemoteClipboardItem, 0, len(rows))
	for _, row := range rows {
		isPhone := row.SourceDeviceID != s.id.DeviceID
		if src == "phone" && !isPhone {
			continue
		}
		if src == "pc" && isPhone {
			continue
		}
		out = append(out, RemoteClipboardItem{
			ID:        row.ID,
			IsPhone:   isPhone,
			Mime:      row.MIME,
			Text:      row.TextContent,
			SizeBytes: row.SizeBytes,
			Pinned:    row.Pinned,
			UpdatedAt: row.UpdatedAt,
		})
	}
	writeAPIJSON(w, http.StatusOK, out)
}

func (s *Server) handleRemoteClipboardMedia(w http.ResponseWriter, r *http.Request) {
	if r.Method != http.MethodGet {
		http.Error(w, "method not allowed", http.StatusMethodNotAllowed)
		return
	}
	itemID, err := strconv.ParseInt(r.URL.Query().Get("id"), 10, 64)
	if err != nil {
		http.Error(w, "invalid id", http.StatusBadRequest)
		return
	}
	e, err := s.store.GetClipboardByID(itemID)
	if err != nil || e.LocalPath == "" {
		http.Error(w, "not found", http.StatusNotFound)
		return
	}
	http.ServeFile(w, r, e.LocalPath)
}

func (s *Server) handleRemoteClipboardPin(w http.ResponseWriter, r *http.Request) {
	if r.Method != http.MethodPost {
		writeAPIJSON(w, http.StatusMethodNotAllowed, map[string]string{"error": "POST required"})
		return
	}
	itemID, err := strconv.ParseInt(r.URL.Query().Get("id"), 10, 64)
	if err != nil {
		writeAPIJSON(w, http.StatusBadRequest, map[string]string{"error": "invalid id"})
		return
	}
	pinned, err := s.store.TogglePinClipboard(itemID)
	if err != nil {
		writeAPIJSON(w, http.StatusInternalServerError, map[string]string{"error": err.Error()})
		return
	}
	writeAPIJSON(w, http.StatusOK, map[string]any{"ok": true, "pinned": pinned})
}

func (s *Server) handleRemoteClipboardDelete(w http.ResponseWriter, r *http.Request) {
	if r.Method != http.MethodPost {
		writeAPIJSON(w, http.StatusMethodNotAllowed, map[string]string{"error": "POST required"})
		return
	}
	itemID, err := strconv.ParseInt(r.URL.Query().Get("id"), 10, 64)
	if err != nil {
		writeAPIJSON(w, http.StatusBadRequest, map[string]string{"error": "invalid id"})
		return
	}
	if err := s.store.DeleteClipboard(itemID); err != nil {
		writeAPIJSON(w, http.StatusInternalServerError, map[string]string{"error": err.Error()})
		return
	}
	writeAPIJSON(w, http.StatusOK, map[string]any{"ok": true})
}

func (s *Server) handleFsDrives(w http.ResponseWriter, r *http.Request) {
	if r.Method != http.MethodGet {
		http.Error(w, "method not allowed", http.StatusMethodNotAllowed)
		return
	}
	var drives []DriveInfo
	if runtime.GOOS == "windows" {
		for ch := 'A'; ch <= 'Y'; ch++ {
			root := string(ch) + `:\`
			if st, err := os.Stat(root); err == nil && st.IsDir() {
				drives = append(drives, DriveInfo{
					Name: string(ch) + ":",
					Path: root,
				})
			}
		}
	} else {
		drives = append(drives, DriveInfo{Name: "/", Path: "/"})
	}
	writeAPIJSON(w, http.StatusOK, drives)
}

func (s *Server) handleFsList(w http.ResponseWriter, r *http.Request) {
	if r.Method != http.MethodGet {
		http.Error(w, "method not allowed", http.StatusMethodNotAllowed)
		return
	}
	target := strings.TrimSpace(r.URL.Query().Get("path"))
	if target == "" {
		http.Error(w, "missing path", http.StatusBadRequest)
		return
	}
	target = filepath.Clean(target)
	entries, err := os.ReadDir(target)
	if err != nil {
		writeAPIJSON(w, http.StatusBadRequest, map[string]string{"error": err.Error()})
		return
	}
	out := make([]FsEntry, 0, len(entries))
	for _, e := range entries {
		name := e.Name()
		if isHiddenRemoteEntry(name) {
			continue
		}
		full := filepath.Join(target, name)
		info, err := e.Info()
		if err != nil {
			continue
		}
		out = append(out, FsEntry{
			Name:    name,
			Path:    full,
			IsDir:   e.IsDir(),
			Size:    info.Size(),
			ModTime: info.ModTime().UnixMilli(),
		})
	}
	sort.Slice(out, func(i, j int) bool {
		if out[i].IsDir != out[j].IsDir {
			return out[i].IsDir
		}
		return strings.ToLower(out[i].Name) < strings.ToLower(out[j].Name)
	})
	writeAPIJSON(w, http.StatusOK, out)
}

func (s *Server) handleFsUploadStatus(w http.ResponseWriter, r *http.Request) {
	if r.Method != http.MethodGet {
		http.Error(w, "method not allowed", http.StatusMethodNotAllowed)
		return
	}
	target := strings.TrimSpace(r.URL.Query().Get("path"))
	if target == "" {
		http.Error(w, "missing path", http.StatusBadRequest)
		return
	}
	target = filepath.Clean(target)
	if isProtectedPCPath(target) {
		writeAPIJSON(w, http.StatusForbidden, map[string]string{"error": "access to protected application files is denied"})
		return
	}
	tmp := target + ".phonesync.tmp"
	var received int64
	if info, err := os.Stat(tmp); err == nil && !info.IsDir() {
		received = info.Size()
	}
	writeAPIJSON(w, http.StatusOK, map[string]any{"ok": true, "receivedBytes": received})
}

func (s *Server) handleFsFile(w http.ResponseWriter, r *http.Request) {
	target := strings.TrimSpace(r.URL.Query().Get("path"))
	if target == "" {
		http.Error(w, "missing path", http.StatusBadRequest)
		return
	}
	target = filepath.Clean(target)
	if isProtectedPCPath(target) {
		writeAPIJSON(w, http.StatusForbidden, map[string]string{"error": "access to protected application files is denied"})
		return
	}

	switch r.Method {
	case http.MethodGet:
		f, err := os.Open(target)
		if err != nil {
			http.Error(w, err.Error(), http.StatusNotFound)
			return
		}
		defer f.Close()
		info, err := f.Stat()
		if err != nil || info.IsDir() {
			http.Error(w, "not a file", http.StatusBadRequest)
			return
		}
		http.ServeContent(w, r, info.Name(), info.ModTime(), f)

	case http.MethodPut:
		if err := os.MkdirAll(filepath.Dir(target), 0o755); err != nil {
			writeAPIJSON(w, http.StatusInternalServerError, map[string]string{"error": err.Error()})
			return
		}
		tmp := target + ".phonesync.tmp"
		var offset, total int64
		if offStr := strings.TrimSpace(r.URL.Query().Get("offset")); offStr != "" {
			parsed, err := strconv.ParseInt(offStr, 10, 64)
			if err != nil || parsed < 0 {
				writeAPIJSON(w, http.StatusBadRequest, map[string]string{"error": "invalid offset"})
				return
			}
			offset = parsed
		}
		if totStr := strings.TrimSpace(r.URL.Query().Get("total")); totStr != "" {
			parsed, err := strconv.ParseInt(totStr, 10, 64)
			if err != nil || parsed < 0 {
				writeAPIJSON(w, http.StatusBadRequest, map[string]string{"error": "invalid total"})
				return
			}
			total = parsed
		}

		var f *os.File
		var err error
		if offset > 0 {
			var info os.FileInfo
			info, err = os.Stat(tmp)
			if err != nil {
				writeAPIJSON(w, http.StatusConflict, map[string]any{"ok": false, "error": "offset mismatch", "receivedBytes": 0})
				return
			}
			if info.Size() != offset {
				writeAPIJSON(w, http.StatusConflict, map[string]any{"ok": false, "error": "offset mismatch", "receivedBytes": info.Size()})
				return
			}
			f, err = os.OpenFile(tmp, os.O_WRONLY|os.O_APPEND, 0o644)
		} else {
			f, err = os.Create(tmp)
		}
		if err != nil {
			writeAPIJSON(w, http.StatusInternalServerError, map[string]string{"error": err.Error()})
			return
		}
		written, copyErr := io.Copy(f, r.Body)
		closeErr := f.Close()
		received := offset + written
		if copyErr != nil || closeErr != nil {
			// Keep .phonesync.tmp on write error when caller is using resumable upload (total > 0).
			if total == 0 {
				_ = os.Remove(tmp)
			}
			err = copyErr
			if err == nil {
				err = closeErr
			}
			writeAPIJSON(w, http.StatusInternalServerError, map[string]any{"ok": false, "error": err.Error(), "receivedBytes": received})
			return
		}
		if total > 0 && received < total {
			writeAPIJSON(w, http.StatusOK, map[string]any{"ok": true, "path": target, "written": written, "receivedBytes": received, "complete": false})
			return
		}
		if err := os.Rename(tmp, target); err != nil {
			_ = os.Remove(tmp)
			writeAPIJSON(w, http.StatusInternalServerError, map[string]string{"error": err.Error()})
			return
		}
		writeAPIJSON(w, http.StatusOK, map[string]any{"ok": true, "path": target, "written": written, "receivedBytes": received, "complete": true})

	default:
		http.Error(w, "method not allowed", http.StatusMethodNotAllowed)
	}
}

func (s *Server) handleFsMkdir(w http.ResponseWriter, r *http.Request) {
	if r.Method != http.MethodPost {
		http.Error(w, "method not allowed", http.StatusMethodNotAllowed)
		return
	}
	var req struct {
		Path string `json:"path"`
	}
	if err := json.NewDecoder(r.Body).Decode(&req); err != nil || strings.TrimSpace(req.Path) == "" {
		http.Error(w, "invalid path", http.StatusBadRequest)
		return
	}
	target := filepath.Clean(strings.TrimSpace(req.Path))
	if err := os.MkdirAll(target, 0o755); err != nil {
		writeAPIJSON(w, http.StatusInternalServerError, map[string]string{"error": err.Error()})
		return
	}
	writeAPIJSON(w, http.StatusOK, map[string]any{"ok": true, "path": target})
}

func isHiddenRemoteEntry(name string) bool {
	if strings.HasPrefix(name, ".") || strings.HasPrefix(name, "$") {
		return true
	}
	switch strings.ToLower(name) {
	case "system volume information", "pagefile.sys", "hiberfil.sys", "swapfile.sys",
		"dumpstack.log", "dumpstack.log.tmp", "bootmgr", "bootnxt", "recovery", "config.msi":
		return true
	}
	return false
}

func isProtectedPCPath(target string) bool {
	low := strings.ToLower(filepath.ToSlash(filepath.Clean(target)))
	base := filepath.Base(low)
	inAppDir := strings.Contains(low, "/phonesync/") || strings.Contains(low, "/nearwave/")
	if inAppDir {
		switch base {
		case "key.pem", "cert.pem", "config.json":
			return true
		}
		if strings.HasSuffix(base, ".db") || strings.HasSuffix(base, ".db-wal") || strings.HasSuffix(base, ".db-shm") {
			return true
		}
	}
	return strings.HasSuffix(base, ".key") && strings.Contains(low, "phonesync")
}

func uniqueFilePath(dir, safeName string) string {
	candidate := filepath.Join(dir, safeName)
	if _, err := os.Stat(candidate); os.IsNotExist(err) {
		return candidate
	}
	ext := filepath.Ext(safeName)
	stem := strings.TrimSuffix(safeName, ext)
	for i := 1; i <= 999; i++ {
		next := filepath.Join(dir, fmt.Sprintf("%s (%d)%s", stem, i, ext))
		if _, err := os.Stat(next); os.IsNotExist(err) {
			return next
		}
	}
	return filepath.Join(dir, fmt.Sprintf("%s_%d%s", stem, time.Now().Unix(), ext))
}

func (s *Server) handleFsEntry(w http.ResponseWriter, r *http.Request) {
	// Remote delete is intentionally disabled (least-privilege safety policy).
	writeAPIJSON(w, http.StatusForbidden, map[string]string{"error": "remote delete is disabled by policy"})
}

// handleQuickDrop streams any file type (unlimited size) into %LOCALAPPDATA%\PhoneSync\mount\常用文件\快传\
// and stores only a lightweight file/ref pointer ("取货单") in SQLite clipboard_history.
func (s *Server) handleQuickDrop(w http.ResponseWriter, r *http.Request) {
	if r.Method != http.MethodPut && r.Method != http.MethodPost {
		http.Error(w, "method not allowed", http.StatusMethodNotAllowed)
		return
	}
	rawName := strings.TrimSpace(r.URL.Query().Get("name"))
	if rawName == "" {
		rawName = "drop_" + strconv.FormatInt(r.ContentLength, 10)
	}
	safeName := SanitizeFileName(filepath.Base(rawName))
	cfg, err := config.Default()
	if err != nil {
		writeAPIJSON(w, http.StatusInternalServerError, map[string]string{"error": err.Error()})
		return
	}
	dropDir := filepath.Join(cfg.MountRootDir, "常用文件", "快传")
	if err := os.MkdirAll(dropDir, 0o755); err != nil {
		writeAPIJSON(w, http.StatusInternalServerError, map[string]string{"error": err.Error()})
		return
	}
	dest := uniqueFilePath(dropDir, safeName)
	safeName = filepath.Base(dest)
	tmp := dest + ".phonesync.tmp"
	f, err := os.Create(tmp)
	if err != nil {
		writeAPIJSON(w, http.StatusInternalServerError, map[string]string{"error": err.Error()})
		return
	}
	written, err := io.Copy(f, r.Body)
	closeErr := f.Close()
	if err != nil || closeErr != nil {
		_ = os.Remove(tmp)
		if err == nil {
			err = closeErr
		}
		writeAPIJSON(w, http.StatusInternalServerError, map[string]string{"error": err.Error()})
		return
	}
	if err := os.Rename(tmp, dest); err != nil {
		_ = os.Remove(tmp)
		writeAPIJSON(w, http.StatusInternalServerError, map[string]string{"error": err.Error()})
		return
	}

	mime := "file/ref"
	ext := strings.ToLower(filepath.Ext(safeName))
	if ext == ".png" || ext == ".jpg" || ext == ".jpeg" || ext == ".webp" || ext == ".gif" {
		mime = "image/" + strings.TrimPrefix(ext, ".")
		if mime == "image/jpg" {
			mime = "image/jpeg"
		}
	}
	hash := clipboard.ContentHash(mime, []byte(fmt.Sprintf("%s|%d", dest, written)))
	_, _ = s.store.UpsertClipboardWithPath("phone-drop", mime, hash, safeName, dest, written)
	writeAPIJSON(w, http.StatusOK, map[string]any{"ok": true, "path": dest, "name": safeName, "written": written})
}
