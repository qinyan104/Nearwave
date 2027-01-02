//go:build windows

package backup

import (
	"golang.org/x/sys/windows"
)

// availableDiskBytes queries Windows GetDiskFreeSpaceEx for the free bytes available
// to the current user on the volume hosting dir.
func availableDiskBytes(dir string) (uint64, error) {
	p, err := windows.UTF16PtrFromString(dir)
	if err != nil {
		return 0, err
	}
	var freeAvail, totalBytes, totalFree uint64
	if err := windows.GetDiskFreeSpaceEx(p, &freeAvail, &totalBytes, &totalFree); err != nil {
		return 0, err
	}
	return freeAvail, nil
}
