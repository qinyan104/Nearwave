package backup

import (
	"encoding/json"
	"net/http"
	"os"
	"os/exec"
	"strings"
)

// RegisterHTTPRoutes mounts backup endpoints under prefix (e.g. "/api/backup" for local UI
// or "/api/v1/backup" for paired phone over mTLS).
// When localOnly is false (remote phone), TargetDir changes and Explorer open are disallowed.
func (m *Manager) RegisterHTTPRoutes(mux *http.ServeMux, prefix string, localOnly bool) {
	prefix = strings.TrimRight(prefix, "/")
	writeJSON := func(w http.ResponseWriter, code int, v any) {
		w.Header().Set("Content-Type", "application/json; charset=utf-8")
		w.WriteHeader(code)
		_ = json.NewEncoder(w).Encode(v)
	}

	mux.HandleFunc(prefix+"/config", func(w http.ResponseWriter, r *http.Request) {
		if r.Method == http.MethodGet {
			writeJSON(w, http.StatusOK, m.Config())
			return
		}
		if r.Method != http.MethodPost {
			writeJSON(w, http.StatusMethodNotAllowed, map[string]string{"error": "GET/POST required"})
			return
		}
		var req struct {
			TargetDir     *string  `json:"targetDir"`
			SelectedPaths []string `json:"selectedPaths"`
			AutoOnConnect *bool    `json:"autoOnConnect"`
		}
		if err := json.NewDecoder(r.Body).Decode(&req); err != nil {
			writeJSON(w, http.StatusBadRequest, map[string]string{"error": "invalid json"})
			return
		}
		cur := m.Config()
		if localOnly && req.TargetDir != nil && strings.TrimSpace(*req.TargetDir) != "" {
			cur.TargetDir = strings.TrimSpace(*req.TargetDir)
		}
		if req.SelectedPaths != nil {
			cur.SelectedPaths = req.SelectedPaths
		}
		if req.AutoOnConnect != nil {
			cur.AutoOnConnect = *req.AutoOnConnect
		}
		updated, err := m.UpdateConfig(cur)
		if err != nil {
			writeJSON(w, http.StatusInternalServerError, map[string]string{"error": err.Error()})
			return
		}
		writeJSON(w, http.StatusOK, updated)
	})

	mux.HandleFunc(prefix+"/status", func(w http.ResponseWriter, r *http.Request) {
		writeJSON(w, http.StatusOK, m.Status())
	})

	mux.HandleFunc(prefix+"/start", func(w http.ResponseWriter, r *http.Request) {
		if r.Method != http.MethodPost {
			writeJSON(w, http.StatusMethodNotAllowed, map[string]string{"error": "POST required"})
			return
		}
		if err := m.Start(); err != nil {
			writeJSON(w, http.StatusConflict, map[string]string{"error": err.Error()})
			return
		}
		writeJSON(w, http.StatusOK, map[string]any{"ok": true, "status": m.Status()})
	})

	mux.HandleFunc(prefix+"/cancel", func(w http.ResponseWriter, r *http.Request) {
		if r.Method != http.MethodPost {
			writeJSON(w, http.StatusMethodNotAllowed, map[string]string{"error": "POST required"})
			return
		}
		m.Cancel()
		writeJSON(w, http.StatusOK, map[string]any{"ok": true})
	})

	if localOnly {
		mux.HandleFunc(prefix+"/albums", func(w http.ResponseWriter, r *http.Request) {
			force := r.URL.Query().Get("refresh") == "1"
			albums, err := m.FetchPhoneAlbums(r.Context(), force)
			if err != nil {
				writeJSON(w, http.StatusServiceUnavailable, map[string]string{"error": err.Error()})
				return
			}
			writeJSON(w, http.StatusOK, albums)
		})

		mux.HandleFunc(prefix+"/open", func(w http.ResponseWriter, r *http.Request) {
			dir := m.Config().TargetDir
			if dir != "" {
				_ = os.MkdirAll(dir, 0o755)
				_ = exec.Command("explorer.exe", dir).Start()
			}
			writeJSON(w, http.StatusOK, map[string]any{"ok": true, "targetDir": dir})
		})
	}
}
