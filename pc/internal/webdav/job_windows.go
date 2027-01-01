package webdav

import (
	"os"
	"syscall"
	"unsafe"
)

const (
	jobObjectExtendedLimitInformation = 9
	jobObjectLimitKillOnJobClose        = 0x00002000
	processSetQuota                     = 0x0100
	processTerminate                    = 0x0001
)

type ioCounters struct {
	ReadOperationCount  uint64
	WriteOperationCount uint64
	OtherOperationCount uint64
	ReadTransferCount   uint64
	WriteTransferCount  uint64
	OtherTransferCount  uint64
}

type jobObjectBasicLimitInformation struct {
	PerProcessUserTimeLimit int64
	PerJobUserTimeLimit     int64
	LimitFlags              uint32
	MinimumWorkingSetSize   uintptr
	MaximumWorkingSetSize   uintptr
	ActiveProcessLimit      uint32
	Affinity                uintptr
	PriorityClass           uint32
	SchedulingClass         uint32
}

type jobObjectExtendedLimitInformationStruct struct {
	BasicLimitInformation jobObjectBasicLimitInformation
	IoInfo                ioCounters
	ProcessMemoryLimit    uintptr
	JobMemoryLimit        uintptr
	PeakProcessMemoryUsed uintptr
	PeakJobMemoryUsed     uintptr
}

var (
	kernel32                    = syscall.NewLazyDLL("kernel32.dll")
	procCreateJobObjectW        = kernel32.NewProc("CreateJobObjectW")
	procSetInformationJobObject = kernel32.NewProc("SetInformationJobObject")
	procAssignProcessToJobObj   = kernel32.NewProc("AssignProcessToJobObject")
	procOpenProcess             = kernel32.NewProc("OpenProcess")
	procCloseHandle             = kernel32.NewProc("CloseHandle")

	rcloneJobHandle syscall.Handle
)

// attachKillOnCloseJob binds a child process (e.g. rclone mount) to a Windows Job Object
// with JOB_OBJECT_LIMIT_KILL_ON_JOB_CLOSE so even Task Manager / force-kill tears down Z: cleanly.
func attachKillOnCloseJob(proc *os.Process) {
	if proc == nil {
		return
	}
	if rcloneJobHandle == 0 {
		h, _, _ := procCreateJobObjectW.Call(0, 0)
		if h == 0 {
			return
		}
		var info jobObjectExtendedLimitInformationStruct
		info.BasicLimitInformation.LimitFlags = jobObjectLimitKillOnJobClose
		ret, _, _ := procSetInformationJobObject.Call(
			h,
			jobObjectExtendedLimitInformation,
			uintptr(unsafe.Pointer(&info)),
			unsafe.Sizeof(info),
		)
		if ret == 0 {
			procCloseHandle.Call(h)
			return
		}
		rcloneJobHandle = syscall.Handle(h)
	}
	pHandle, _, _ := procOpenProcess.Call(processSetQuota|processTerminate, 0, uintptr(proc.Pid))
	if pHandle == 0 {
		return
	}
	defer procCloseHandle.Call(pHandle)
	procAssignProcessToJobObj.Call(uintptr(rcloneJobHandle), pHandle)
}
