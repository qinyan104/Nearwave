package syncsrv

import (
	"reflect"
	"testing"
)

func TestFilterPrivateGateways(t *testing.T) {
	in := []string{
		"192.168.43.1",
		"10.0.0.1",
		"172.20.10.1",
		"8.8.8.8",
		"100.64.0.1",
		"not-an-ip",
		"fe80::1",
	}
	want := []string{
		"192.168.43.1",
		"10.0.0.1",
		"172.20.10.1",
	}
	got := filterPrivateGateways(in)
	if !reflect.DeepEqual(got, want) {
		t.Fatalf("filterPrivateGateways() = %v, want %v", got, want)
	}
}
