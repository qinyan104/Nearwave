package store

import (
	"fmt"
	"path/filepath"
	"testing"
	"time"
)

func TestSearchClipboardFiltered(t *testing.T) {
	st, err := Open(filepath.Join(t.TempDir(), "test.db"))
	if err != nil {
		t.Fatal(err)
	}
	defer st.Close()

	// Insert 5 older phone entries, then 10 newer PC entries.
	for i := 0; i < 5; i++ {
		if _, err := st.UpsertClipboard("phone-1", "text/plain", fmt.Sprintf("p-%d", i), fmt.Sprintf("phone %d", i), 7); err != nil {
			t.Fatal(err)
		}
		time.Sleep(2 * time.Millisecond)
	}
	for i := 0; i < 10; i++ {
		if _, err := st.UpsertClipboard("pc-self", "text/plain", fmt.Sprintf("c-%d", i), fmt.Sprintf("pc %d", i), 4); err != nil {
			t.Fatal(err)
		}
		time.Sleep(2 * time.Millisecond)
	}

	// Previously, LIMIT 3 ran before filtering in Go and returned 0 phone items.
	phoneRows, err := st.SearchClipboardFiltered("", "phone", "pc-self", 3)
	if err != nil {
		t.Fatal(err)
	}
	if len(phoneRows) != 3 {
		t.Fatalf("expected 3 phone rows, got %d", len(phoneRows))
	}
	for _, r := range phoneRows {
		if r.SourceDeviceID == "pc-self" {
			t.Fatalf("unexpected PC row in phone filter: %+v", r)
		}
	}

	pcRows, err := st.SearchClipboardFiltered("", "pc", "pc-self", 4)
	if err != nil {
		t.Fatal(err)
	}
	if len(pcRows) != 4 {
		t.Fatalf("expected 4 PC rows, got %d", len(pcRows))
	}
}
