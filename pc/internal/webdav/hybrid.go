package webdav

import (
	"context"
	"io"
	"io/fs"
	"net/http"
	"os"
	"path"
	"strings"
	"time"

	xwebdav "golang.org/x/net/webdav"
)

const phoneMountPrefix = "手机存储"

// HybridFS merges local directories (最近拍摄, 常用文件) with the live remote Android
// /sdcard/ tree mounted under /手机存储/.
type HybridFS struct {
	local xwebdav.FileSystem
	phone xwebdav.FileSystem
}

func NewHybridHandler(localRoot string, phone xwebdav.FileSystem) http.Handler {
	return &xwebdav.Handler{
		Prefix: "/",
		FileSystem: &HybridFS{
			local: xwebdav.Dir(localRoot),
			phone: phone,
		},
		LockSystem: xwebdav.NewMemLS(),
	}
}

func (h *HybridFS) route(name string) (target xwebdav.FileSystem, sub string, isRoot bool) {
	cleaned := path.Clean("/" + strings.ReplaceAll(name, "\\", "/"))
	trimmed := strings.TrimPrefix(cleaned, "/")
	if trimmed == "" {
		return h.local, "/", true
	}
	if trimmed == phoneMountPrefix {
		return h.phone, "/", false
	}
	if strings.HasPrefix(trimmed, phoneMountPrefix+"/") {
		return h.phone, "/" + strings.TrimPrefix(trimmed, phoneMountPrefix+"/"), false
	}
	return h.local, cleaned, false
}

func (h *HybridFS) Mkdir(ctx context.Context, name string, perm os.FileMode) error {
	target, sub, isRoot := h.route(name)
	if isRoot {
		return os.ErrExist
	}
	return target.Mkdir(ctx, sub, perm)
}

func (h *HybridFS) RemoveAll(ctx context.Context, name string) error {
	target, sub, isRoot := h.route(name)
	if isRoot {
		return os.ErrPermission
	}
	return target.RemoveAll(ctx, sub)
}

func (h *HybridFS) Rename(ctx context.Context, oldName, newName string) error {
	t1, s1, r1 := h.route(oldName)
	t2, s2, r2 := h.route(newName)
	if r1 || r2 || t1 != t2 {
		return os.ErrPermission
	}
	return t1.Rename(ctx, s1, s2)
}

func (h *HybridFS) Stat(ctx context.Context, name string) (os.FileInfo, error) {
	target, sub, isRoot := h.route(name)
	if isRoot {
		return virtualDirInfo{name: "/", mod: time.Now()}, nil
	}
	return target.Stat(ctx, sub)
}

func (h *HybridFS) OpenFile(ctx context.Context, name string, flag int, perm os.FileMode) (xwebdav.File, error) {
	target, sub, isRoot := h.route(name)
	if !isRoot {
		return target.OpenFile(ctx, sub, flag, perm)
	}
	f, err := h.local.OpenFile(ctx, "/", os.O_RDONLY, 0)
	if err != nil {
		return nil, err
	}
	return &hybridRootFile{localRoot: f}, nil
}

type virtualDirInfo struct {
	name string
	mod  time.Time
}

func (v virtualDirInfo) Name() string       { return v.name }
func (v virtualDirInfo) Size() int64        { return 0 }
func (v virtualDirInfo) Mode() fs.FileMode  { return fs.ModeDir | 0o755 }
func (v virtualDirInfo) ModTime() time.Time { return v.mod }
func (v virtualDirInfo) IsDir() bool        { return true }
func (v virtualDirInfo) Sys() any           { return nil }

type hybridRootFile struct {
	localRoot xwebdav.File
	idx       int
	merged    []os.FileInfo
}

func (r *hybridRootFile) Close() error { return r.localRoot.Close() }
func (r *hybridRootFile) Read(_ []byte) (int, error) {
	return 0, os.ErrInvalid
}
func (r *hybridRootFile) Write(_ []byte) (int, error) {
	return 0, os.ErrPermission
}
func (r *hybridRootFile) Seek(_ int64, _ int) (int64, error) { return 0, nil }
func (r *hybridRootFile) Stat() (os.FileInfo, error) {
	return virtualDirInfo{name: "/", mod: time.Now()}, nil
}

func (r *hybridRootFile) Readdir(count int) ([]os.FileInfo, error) {
	if r.merged == nil {
		localEntries, err := r.localRoot.Readdir(-1)
		if err != nil && err != io.EOF {
			return nil, err
		}
		hasPhone := false
		for _, e := range localEntries {
			if e.Name() == phoneMountPrefix {
				hasPhone = true
			}
			// Hide legacy empty placeholder "全部相册" if present.
			if e.Name() == "全部相册" {
				continue
			}
			r.merged = append(r.merged, e)
		}
		if !hasPhone {
			r.merged = append(r.merged, virtualDirInfo{name: phoneMountPrefix, mod: time.Now()})
		}
	}
	if count <= 0 {
		out := r.merged[r.idx:]
		r.idx = len(r.merged)
		return out, nil
	}
	if r.idx >= len(r.merged) {
		return nil, io.EOF
	}
	end := r.idx + count
	if end > len(r.merged) {
		end = len(r.merged)
	}
	out := r.merged[r.idx:end]
	r.idx = end
	return out, nil
}
