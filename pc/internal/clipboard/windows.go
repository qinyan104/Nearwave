package clipboard

import (
	"bytes"
	"encoding/binary"
	"image"
	"image/color"
	"image/png"
	"runtime"
	"syscall"
	"unsafe"
)

const (
	cfDIB         = 8
	cfUnicodeText = 13
	cfHDrop       = 15
	gmemMoveable  = 0x0002
)

var (
	user32               = syscall.NewLazyDLL("user32.dll")
	kernel32             = syscall.NewLazyDLL("kernel32.dll")
	shell32              = syscall.NewLazyDLL("shell32.dll")
	procOpenClipboard    = user32.NewProc("OpenClipboard")
	procCloseClipboard   = user32.NewProc("CloseClipboard")
	procEmptyClipboard   = user32.NewProc("EmptyClipboard")
	procGetClipboardData           = user32.NewProc("GetClipboardData")
	procSetClipboardData           = user32.NewProc("SetClipboardData")
	procGetClipboardSequenceNumber = user32.NewProc("GetClipboardSequenceNumber")
	procGlobalAlloc                = kernel32.NewProc("GlobalAlloc")
	procGlobalLock       = kernel32.NewProc("GlobalLock")
	procGlobalUnlock     = kernel32.NewProc("GlobalUnlock")
	procGlobalFree       = kernel32.NewProc("GlobalFree")
	procGlobalSize       = kernel32.NewProc("GlobalSize")
	procDragQueryFileW   = shell32.NewProc("DragQueryFileW")
)

// SequenceNumber returns Windows' lock-free clipboard sequence counter without calling OpenClipboard.
// It increments only when clipboard contents actually change.
func SequenceNumber() uint32 {
	r, _, _ := procGetClipboardSequenceNumber.Call()
	return uint32(r)
}

// ReadFiles reads CF_HDROP file paths ("取货单") from the Windows clipboard without CGO.
// It never loads file bytes into RAM.
func ReadFiles() ([]string, error) {
	runtime.LockOSThread()
	defer runtime.UnlockOSThread()

	r, _, err := procOpenClipboard.Call(0)
	if r == 0 {
		return nil, err
	}
	defer procCloseClipboard.Call()

	h, _, _ := procGetClipboardData.Call(cfHDrop)
	if h == 0 {
		return nil, nil
	}
	count, _, _ := procDragQueryFileW.Call(h, 0xFFFFFFFF, 0, 0)
	if count == 0 || count > 64 {
		return nil, nil
	}
	paths := make([]string, 0, count)
	for i := uintptr(0); i < count; i++ {
		n, _, _ := procDragQueryFileW.Call(h, i, 0, 0)
		if n == 0 || n > 32767 {
			continue
		}
		buf := make([]uint16, n+1)
		procDragQueryFileW.Call(h, i, uintptr(unsafe.Pointer(&buf[0])), n+1)
		if p := syscall.UTF16ToString(buf); p != "" {
			paths = append(paths, p)
		}
	}
	return paths, nil
}

// ReadImagePNG reads a raw CF_DIB screenshot/browser image from the Windows clipboard
// and encodes it losslessly to PNG using only the Go standard library (zero CGO).
func ReadImagePNG() ([]byte, error) {
	runtime.LockOSThread()
	defer runtime.UnlockOSThread()

	r, _, err := procOpenClipboard.Call(0)
	if r == 0 {
		return nil, err
	}
	defer procCloseClipboard.Call()

	h, _, _ := procGetClipboardData.Call(cfDIB)
	if h == 0 {
		return nil, nil
	}
	sz, _, _ := procGlobalSize.Call(h)
	if sz < 40 || sz > 64*1024*1024 {
		return nil, nil
	}
	ptr, _, err := procGlobalLock.Call(h)
	if ptr == 0 {
		return nil, err
	}
	defer procGlobalUnlock.Call(h)

	src := unsafe.Slice((*byte)(unsafe.Pointer(ptr)), int(sz))
	buf := make([]byte, len(src))
	copy(buf, src)
	return DibToPNG(buf)
}

// DibToPNG converts a Windows BITMAPINFOHEADER DIB (24-bit BGR or 32-bit BGRA) into PNG bytes.
func DibToPNG(dib []byte) ([]byte, error) {
	if len(dib) < 40 {
		return nil, nil
	}
	headerSize := int(binary.LittleEndian.Uint32(dib[0:4]))
	if headerSize < 40 || headerSize > len(dib) {
		return nil, nil
	}
	width := int(int32(binary.LittleEndian.Uint32(dib[4:8])))
	heightRaw := int(int32(binary.LittleEndian.Uint32(dib[8:12])))
	bitCount := int(binary.LittleEndian.Uint16(dib[14:16]))
	compression := int(binary.LittleEndian.Uint32(dib[16:20]))
	if width <= 0 || heightRaw == 0 || width > 8192 {
		return nil, nil
	}
	topDown := heightRaw < 0
	height := heightRaw
	if topDown {
		height = -height
	}
	if height > 8192 {
		return nil, nil
	}
	if bitCount != 24 && bitCount != 32 {
		return nil, nil
	}
	if compression != 0 && compression != 3 { // BI_RGB or BI_BITFIELDS
		return nil, nil
	}
	pixelsOffset := headerSize
	if compression == 3 && headerSize == 40 {
		pixelsOffset += 12
	}
	bpp := bitCount / 8
	stride := ((width*bitCount + 31) / 32) * 4
	if pixelsOffset+stride*height > len(dib) {
		return nil, nil
	}

	img := image.NewNRGBA(image.Rect(0, 0, width, height))
	for y := 0; y < height; y++ {
		srcRow := y
		if !topDown {
			srcRow = height - 1 - y
		}
		rowStart := pixelsOffset + srcRow*stride
		for x := 0; x < width; x++ {
			off := rowStart + x*bpp
			b := dib[off]
			g := dib[off+1]
			rr := dib[off+2]
			a := byte(255)
			if bpp == 4 && dib[off+3] != 0 {
				a = dib[off+3]
			}
			img.SetNRGBA(x, y, color.NRGBA{R: rr, G: g, B: b, A: a})
		}
	}
	var out bytes.Buffer
	if err := png.Encode(&out, img); err != nil {
		return nil, err
	}
	return out.Bytes(), nil
}

// ReadText reads CF_UNICODETEXT from the Windows clipboard without CGO.
func ReadText() (string, error) {
	runtime.LockOSThread()
	defer runtime.UnlockOSThread()

	r, _, err := procOpenClipboard.Call(0)
	if r == 0 {
		return "", err
	}
	defer procCloseClipboard.Call()

	h, _, err := procGetClipboardData.Call(cfUnicodeText)
	if h == 0 {
		return "", nil
	}
	ptr, _, err := procGlobalLock.Call(h)
	if ptr == 0 {
		return "", err
	}
	defer procGlobalUnlock.Call(h)

	return utf16PtrToString(ptr), nil
}

// WriteText writes CF_UNICODETEXT into the Windows clipboard without CGO.
func WriteText(text string) error {
	runtime.LockOSThread()
	defer runtime.UnlockOSThread()

	utf16, err := syscall.UTF16FromString(text)
	if err != nil {
		return err
	}
	byteLen := uintptr(len(utf16) * 2)

	hMem, _, err := procGlobalAlloc.Call(gmemMoveable, byteLen)
	if hMem == 0 {
		return err
	}
	ptr, _, err := procGlobalLock.Call(hMem)
	if ptr == 0 {
		procGlobalFree.Call(hMem)
		return err
	}
	dst := unsafe.Slice((*uint16)(unsafe.Pointer(ptr)), len(utf16))
	copy(dst, utf16)
	procGlobalUnlock.Call(hMem)

	r, _, err := procOpenClipboard.Call(0)
	if r == 0 {
		procGlobalFree.Call(hMem)
		return err
	}
	defer procCloseClipboard.Call()

	if r, _, err := procEmptyClipboard.Call(); r == 0 {
		procGlobalFree.Call(hMem)
		return err
	}
	if r, _, err := procSetClipboardData.Call(cfUnicodeText, hMem); r == 0 {
		procGlobalFree.Call(hMem)
		return err
	}
	// Ownership of hMem transfers to the OS on SetClipboardData success.
	return nil
}

func utf16PtrToString(ptr uintptr) string {
	// Cap at 10MB worth of UTF-16 code units (~5M chars) as a safety guard.
	const maxUnits = 5 * 1024 * 1024
	u16 := unsafe.Slice((*uint16)(unsafe.Pointer(ptr)), maxUnits)
	n := 0
	for n < maxUnits && u16[n] != 0 {
		n++
	}
	return syscall.UTF16ToString(u16[:n])
}
