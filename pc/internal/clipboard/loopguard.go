package clipboard

import (
	"crypto/sha256"
	"encoding/hex"
	"sync"
	"time"
)

// EchoGuard suppresses bounce-back syncs when we programmatically write a remote
// clipboard item into the local OS clipboard.
type EchoGuard struct {
	mu      sync.Mutex
	window  time.Duration
	entries map[string]time.Time
}

func NewEchoGuard(window time.Duration) *EchoGuard {
	return &EchoGuard{
		window:  window,
		entries: make(map[string]time.Time),
	}
}

func ContentHash(mime string, data []byte) string {
	h := sha256.New()
	h.Write([]byte(mime))
	h.Write([]byte{0})
	h.Write(data)
	return hex.EncodeToString(h.Sum(nil))
}

// MarkIncoming records a hash right before writing remote content into the local clipboard.
func (g *EchoGuard) MarkIncoming(hash string) {
	g.mu.Lock()
	defer g.mu.Unlock()
	now := time.Now()
	g.pruneLocked(now)
	g.entries[hash] = now.Add(g.window)
}

// ShouldSuppress returns true if the hash was recently written from a remote peer.
func (g *EchoGuard) ShouldSuppress(hash string) bool {
	g.mu.Lock()
	defer g.mu.Unlock()
	now := time.Now()
	g.pruneLocked(now)
	exp, ok := g.entries[hash]
	if !ok {
		return false
	}
	return now.Before(exp)
}

func (g *EchoGuard) pruneLocked(now time.Time) {
	for k, exp := range g.entries {
		if !now.Before(exp) {
			delete(g.entries, k)
		}
	}
}
