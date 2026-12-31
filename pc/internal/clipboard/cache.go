package clipboard

import (
	"os"
	"path/filepath"
	"sort"
	"time"
)

// PruneDir keeps cached clipboard images/thumbnails under maxBytes and maxAge
// by removing expired entries first, then oldest entries by modification time.
func PruneDir(dir string, maxBytes int64, maxAge time.Duration) {
	entries, err := os.ReadDir(dir)
	if err != nil {
		return
	}
	type fileMeta struct {
		path string
		size int64
		mod  time.Time
	}
	now := time.Now()
	var total int64
	kept := make([]fileMeta, 0, len(entries))
	for _, e := range entries {
		if e.IsDir() {
			continue
		}
		info, err := e.Info()
		if err != nil {
			continue
		}
		full := filepath.Join(dir, e.Name())
		if maxAge > 0 && now.Sub(info.ModTime()) > maxAge {
			_ = os.Remove(full)
			continue
		}
		total += info.Size()
		kept = append(kept, fileMeta{path: full, size: info.Size(), mod: info.ModTime()})
	}
	if maxBytes <= 0 || total <= maxBytes {
		return
	}
	sort.Slice(kept, func(i, j int) bool { return kept[i].mod.Before(kept[j].mod) })
	for _, f := range kept {
		if total <= maxBytes {
			break
		}
		if os.Remove(f.path) == nil {
			total -= f.size
		}
	}
}
