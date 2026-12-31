package discovery

import "testing"

func TestParseDiscoverPacket(t *testing.T) {
	id, ok := ParseDiscoverPacket([]byte("PHONESYNC_DISCOVER_V1 abc123def456\n"))
	if !ok || id != "abc123def456" {
		t.Fatalf("expected valid device ID, got (%q, %v)", id, ok)
	}

	cases := []string{
		"",
		"OTHER_PROTO abc123",
		"PHONESYNC_DISCOVER_V1 ",
		"PHONESYNC_DISCOVER_V1 123",
		"PHONESYNC_DISCOVER_V1 bad id with spaces",
	}
	for _, c := range cases {
		if _, ok := ParseDiscoverPacket([]byte(c)); ok {
			t.Errorf("expected packet %q to be rejected", c)
		}
	}
}
