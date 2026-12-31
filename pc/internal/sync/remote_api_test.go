package syncsrv

import (
	"net/http"
	"net/http/httptest"
	"testing"
)

func TestIsHiddenRemoteEntry(t *testing.T) {
	hidden := []string{
		".git",
		"$Recycle.Bin",
		"System Volume Information",
		"pagefile.sys",
		"HIBERFIL.SYS",
		"bootmgr",
		"Config.Msi",
	}
	for _, name := range hidden {
		if !isHiddenRemoteEntry(name) {
			t.Errorf("expected %q to be hidden", name)
		}
	}

	visible := []string{"Documents", "Photos", "video.mp4", "report.pdf"}
	for _, name := range visible {
		if isHiddenRemoteEntry(name) {
			t.Errorf("expected %q to be visible", name)
		}
	}
}

func TestRemoteDeleteDisabledByPolicy(t *testing.T) {
	s := &Server{}
	req := httptest.NewRequest(http.MethodDelete, "/api/v1/fs/entry?path=C:/test.txt", nil)
	rec := httptest.NewRecorder()
	s.handleFsEntry(rec, req)
	if rec.Code != http.StatusForbidden {
		t.Fatalf("expected 403 Forbidden for remote delete, got %d", rec.Code)
	}
}
