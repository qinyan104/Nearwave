package clipboard

import (
	"testing"
	"time"
)

func TestContentHashGoldenVectorMatchesAndroid(t *testing.T) {
	// sha256("text/plain" + 0x00 + "hello"). The Android ClipboardEchoGuard pins the same vector
	// (android/app/src/test/.../ClipboardEchoGuardTest.kt): both ends look up each other's hashes,
	// so a format change on one side silently disables echo suppression and starts a sync loop.
	const want = "97ef98f924d843749ab0e7f56c8362af9c86e7d214492543f8dbfb6cdf679037"
	if got := ContentHash("text/plain", []byte("hello")); got != want {
		t.Fatalf("ContentHash format changed: got %s, want %s", got, want)
	}
}

func TestContentHashStableAndTyped(t *testing.T) {
	h1 := ContentHash("text/plain", []byte("hello"))
	h2 := ContentHash("text/plain", []byte("hello"))
	h3 := ContentHash("image/png", []byte("hello"))
	if h1 != h2 {
		t.Fatalf("expected identical hash, got %q vs %q", h1, h2)
	}
	if h1 == h3 {
		t.Fatalf("expected MIME type to differentiate hash")
	}
}

func TestEchoGuardWindow(t *testing.T) {
	g := NewEchoGuard(80 * time.Millisecond)
	h := ContentHash("text/plain", []byte("sync-payload"))
	other := ContentHash("text/plain", []byte("different"))

	if g.ShouldSuppress(h) {
		t.Fatalf("unexpected suppression before MarkIncoming")
	}
	g.MarkIncoming(h)
	if !g.ShouldSuppress(h) {
		t.Fatalf("expected hash to be suppressed within window")
	}
	if g.ShouldSuppress(other) {
		t.Fatalf("unexpected suppression for unrelated hash")
	}
	time.Sleep(110 * time.Millisecond)
	if g.ShouldSuppress(h) {
		t.Fatalf("expected suppression window to expire")
	}
}
