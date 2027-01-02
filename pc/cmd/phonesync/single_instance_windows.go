package main

import (
	"fmt"
	"syscall"
	"unsafe"
)

const errorAlreadyExists = 183

var (
	kernel32Single     = syscall.NewLazyDLL("kernel32.dll")
	procCreateMutexW   = kernel32Single.NewProc("CreateMutexW")
	procCloseHandleSng = kernel32Single.NewProc("CloseHandle")
)

// acquireDaemonSingleton obtains a Windows named mutex so two phonesync daemons
// can never run concurrently and split ports 48190 / 48195.
func acquireDaemonSingleton() (release func(), alreadyRunning bool, err error) {
	name, err := syscall.UTF16PtrFromString(`Local\PhoneSyncDaemon_SingleInstance`)
	if err != nil {
		return func() {}, false, err
	}
	h, _, callErr := procCreateMutexW.Call(0, 0, uintptr(unsafe.Pointer(name)))
	if h == 0 {
		return func() {}, false, fmt.Errorf("CreateMutexW failed: %w", callErr)
	}
	if errno, ok := callErr.(syscall.Errno); ok && errno == errorAlreadyExists {
		_, _, _ = procCloseHandleSng.Call(h)
		return func() {}, true, nil
	}
	return func() {
		_, _, _ = procCloseHandleSng.Call(h)
	}, false, nil
}
