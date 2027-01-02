package backup

import (
	"context"
	"crypto/tls"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net"
	"net/http"
	"net/url"
	"os"
	"path/filepath"
	"sort"
	"strings"
	"sync"
	"sync/atomic"
	"time"

	"phonesync-pc/internal/config"
	"phonesync-pc/internal/security"
	"phonesync-pc/internal/store"
)

const (
	smallFileThreshold = 8 << 20 // 8 MB: <8MB uses 4 concurrent workers; >=8MB uses resumable Range chunks
	largeChunkSize     = 4 << 20 // 4 MB Range chunks for large videos
	smallWorkers       = 4
	partSuffix         = ".nearwave.part"
)

type Config struct {
	TargetDir     string   `json:"targetDir"`
	SelectedPaths []string `json:"selectedPaths"`
	AutoOnConnect bool     `json:"autoOnConnect"`
}

type RemoteAlbum struct {
	Name        string `json:"name"`
	RelPath     string `json:"rel_path"`
	PhotoCount  int    `json:"photo_count"`
	VideoCount  int    `json:"video_count"`
	TotalBytes  int64  `json:"total_bytes"`
	LatestModMs int64  `json:"latest_mod_ms"`
}

type WalkEntry struct {
	RelPath string `json:"rel_path"`
	Size    int64  `json:"size"`
	ModMs   int64  `json:"mod_ms"`
}

type Status struct {
	State        string `json:"state"` // idle | scanning | running | completed | cancelled | error
	CurrentFile  string `json:"currentFile"`
	TotalFiles   int    `json:"totalFiles"`
	CopiedFiles  int    `json:"copiedFiles"`
	SkippedFiles int    `json:"skippedFiles"`
	FailedFiles  int    `json:"failedFiles"`
	TotalBytes   int64  `json:"totalBytes"`
	CopiedBytes  int64  `json:"copiedBytes"`
	SpeedBps     int64  `json:"speedBps"`
	StartedAt    int64  `json:"startedAt"`
	FinishedAt   int64  `json:"finishedAt"`
	LastBackupAt int64  `json:"lastBackupAt"`
	LastSummary  string `json:"lastSummary"`
	Error        string `json:"error,omitempty"`
}

// PeerProvider abstracts active paired phone lookup so the engine is easy to unit-test.
type PeerProvider func() (peerID, peerIP string, peerCertPEM []byte, ok bool)

type Manager struct {
	dataDir    string
	cfgPath    string
	pcID       *security.DeviceIdentity
	store      *store.Store
	peerFn     PeerProvider
	filePort   int
	onNotify   func(kind string) // "config" | "state" | "progress"
	httpClient func(peerCertPEM []byte) (*http.Client, error) // nil uses pinned mTLS 1.3 default

	mu          sync.Mutex
	cfg         Config
	status      Status
	cancelRun   context.CancelFunc
	lastAutoRun time.Time
}

func NewManager(dataDir string, pcID *security.DeviceIdentity, st *store.Store, peerFn PeerProvider, onNotify func(kind string)) *Manager {
	m := &Manager{
		dataDir:  dataDir,
		cfgPath:  filepath.Join(dataDir, "backup_config.json"),
		pcID:     pcID,
		store:    st,
		peerFn:   peerFn,
		filePort: config.FilePort,
		onNotify: onNotify,
		status:   Status{State: "idle"},
	}
	m.cfg = m.loadConfig()
	return m
}

func DefaultTargetDir() string {
	// Prefer D:\NearwaveBackup when a non-system D: drive exists so C: doesn't fill up.
	if info, err := os.Stat(`D:\`); err == nil && info.IsDir() {
		return `D:\NearwaveBackup`
	}
	if home, err := os.UserHomeDir(); err == nil && home != "" {
		return filepath.Join(home, "Pictures", "NearwaveBackup")
	}
	return filepath.Join(".", "NearwaveBackup")
}

func DefaultSelectedPaths() []string {
	// DCIM/Camera is universal across Android OEMs; other albums & folders are chosen dynamically.
	return []string{
		"DCIM/Camera",
	}
}

func (m *Manager) loadConfig() Config {
	def := Config{
		TargetDir:     DefaultTargetDir(),
		SelectedPaths: DefaultSelectedPaths(),
		AutoOnConnect: false,
	}
	raw, err := os.ReadFile(m.cfgPath)
	if err != nil {
		return def
	}
	var loaded Config
	if err := json.Unmarshal(raw, &loaded); err != nil {
		return def
	}
	if strings.TrimSpace(loaded.TargetDir) == "" {
		loaded.TargetDir = def.TargetDir
	}
	loaded.SelectedPaths = SanitizeRelPaths(loaded.SelectedPaths)
	return loaded
}

func (m *Manager) saveConfigLocked() error {
	if err := os.MkdirAll(filepath.Dir(m.cfgPath), 0o700); err != nil {
		return err
	}
	data, err := json.MarshalIndent(m.cfg, "", "  ")
	if err != nil {
		return err
	}
	return os.WriteFile(m.cfgPath, data, 0o600)
}

func (m *Manager) Config() Config {
	m.mu.Lock()
	defer m.mu.Unlock()
	cp := m.cfg
	cp.SelectedPaths = make([]string, len(m.cfg.SelectedPaths))
	copy(cp.SelectedPaths, m.cfg.SelectedPaths)
	return cp
}

func (m *Manager) UpdateConfig(next Config) (Config, error) {
	m.mu.Lock()
	defer m.mu.Unlock()
	if strings.TrimSpace(next.TargetDir) != "" {
		m.cfg.TargetDir = filepath.Clean(strings.TrimSpace(next.TargetDir))
	}
	if next.SelectedPaths != nil {
		m.cfg.SelectedPaths = SanitizeRelPaths(next.SelectedPaths)
	}
	m.cfg.AutoOnConnect = next.AutoOnConnect
	if err := m.saveConfigLocked(); err != nil {
		return m.cfg, err
	}
	cp := m.cfg
	cp.SelectedPaths = make([]string, len(m.cfg.SelectedPaths))
	copy(cp.SelectedPaths, m.cfg.SelectedPaths)
	go m.notify("config")
	return cp, nil
}

func (m *Manager) Status() Status {
	m.mu.Lock()
	defer m.mu.Unlock()
	return m.status
}

func (m *Manager) notify(kind string) {
	if m.onNotify != nil {
		m.onNotify(kind)
	}
}

// OnPeerConnected triggers a delayed silent incremental backup when AutoOnConnect is enabled.
func (m *Manager) OnPeerConnected() {
	m.mu.Lock()
	auto := m.cfg.AutoOnConnect
	running := m.status.State == "scanning" || m.status.State == "running"
	since := time.Since(m.lastAutoRun)
	if !auto || running || since < 30*time.Second {
		m.mu.Unlock()
		return
	}
	m.lastAutoRun = time.Now()
	m.mu.Unlock()

	go func() {
		time.Sleep(4 * time.Second)
		_ = m.Start()
	}()
}

// FetchPhoneAlbums queries the connected phone's MediaStore album inventory over pinned mTLS.
func (m *Manager) FetchPhoneAlbums(ctx context.Context, forceRefresh bool) ([]RemoteAlbum, error) {
	if m.peerFn == nil {
		return nil, errors.New("手机未连接")
	}
	_, peerIP, peerCert, ok := m.peerFn()
	if !ok || peerIP == "" {
		return nil, errors.New("手机当前离线")
	}
	client, err := m.buildClient(peerCert, 10*time.Second)
	if err != nil {
		return nil, err
	}
	scheme := "https"
	if m.httpClient != nil {
		scheme = "http"
	}
	u := fmt.Sprintf("%s://%s:%d/api/v1/media/albums", scheme, peerIP, m.filePort)
	if forceRefresh {
		u += "?refresh=1"
	}
	req, err := http.NewRequestWithContext(ctx, http.MethodGet, u, nil)
	if err != nil {
		return nil, err
	}
	resp, err := client.Do(req)
	if err != nil {
		return nil, err
	}
	defer resp.Body.Close()
	if resp.StatusCode != http.StatusOK {
		return nil, fmt.Errorf("phone albums HTTP %d", resp.StatusCode)
	}
	var albums []RemoteAlbum
	if err := json.NewDecoder(resp.Body).Decode(&albums); err != nil {
		return nil, err
	}
	return albums, nil
}

// Start launches an asynchronous incremental backup run (Way B exact paths, Strategy 2 disk-existence diff).
func (m *Manager) Start() error {
	m.mu.Lock()
	if m.status.State == "scanning" || m.status.State == "running" {
		m.mu.Unlock()
		return errors.New("备份任务正在进行中")
	}
	cfg := m.cfg
	cfg.SelectedPaths = append([]string(nil), m.cfg.SelectedPaths...)
	if strings.TrimSpace(cfg.TargetDir) == "" {
		m.mu.Unlock()
		return errors.New("请先选择电脑备份目标目录")
	}
	if len(cfg.SelectedPaths) == 0 {
		m.mu.Unlock()
		return errors.New("请至少选择一个要备份的手机相册或目录")
	}
	if m.peerFn == nil {
		m.mu.Unlock()
		return errors.New("手机未连接")
	}
	peerID, peerIP, peerCert, ok := m.peerFn()
	if !ok || peerIP == "" {
		m.mu.Unlock()
		return errors.New("手机当前离线，请先连接后再备份")
	}

	ctx, cancel := context.WithCancel(context.Background())
	m.cancelRun = cancel
	prevLastBackup := m.status.LastBackupAt
	m.status = Status{
		State:        "scanning",
		CurrentFile:  "正在扫描手机相册清单...",
		StartedAt:    time.Now().UnixMilli(),
		LastBackupAt: prevLastBackup,
	}
	m.mu.Unlock()
	m.notify("state")

	go m.runBackup(ctx, cfg, peerID, peerIP, peerCert)
	return nil
}

func (m *Manager) Cancel() {
	m.mu.Lock()
	cancel := m.cancelRun
	m.mu.Unlock()
	if cancel != nil {
		cancel()
	}
}

func (m *Manager) runBackup(ctx context.Context, cfg Config, peerID, peerIP string, peerCert []byte) {
	defer func() {
		m.mu.Lock()
		if m.cancelRun != nil {
			m.cancelRun()
			m.cancelRun = nil
		}
		m.mu.Unlock()
		m.notify("state")
	}()

	if err := os.MkdirAll(cfg.TargetDir, 0o755); err != nil {
		m.finishWithError(fmt.Errorf("无法创建目标目录 %s: %w", cfg.TargetDir, err))
		return
	}

	client, err := m.buildClient(peerCert, 60*time.Second)
	if err != nil {
		m.finishWithError(err)
		return
	}
	scheme := "https"
	if m.httpClient != nil {
		scheme = "http"
	}

	// 1. Walk all selected phone folders in fast single-RTT requests.
	seen := map[string]struct{}{}
	var allEntries []WalkEntry
	for _, folder := range cfg.SelectedPaths {
		if ctx.Err() != nil {
			m.finishCancelled()
			return
		}
		entries, err := m.walkFolder(ctx, client, scheme, peerIP, folder)
		if err != nil {
			m.finishWithError(fmt.Errorf("扫描 %s 失败: %w", folder, err))
			return
		}
		for _, e := range entries {
			key := strings.ToLower(e.RelPath)
			if _, dup := seen[key]; dup {
				continue
			}
			seen[key] = struct{}{}
			allEntries = append(allEntries, e)
		}
	}

	// 2. Strategy 2 diff: check actual PC disk existence + exact file size + mtime (<= 2s tolerance).
	//    Missing, size-mismatched, or edited (newer mtime) files are queued; unchanged files are skipped.
	type pullTask struct {
		entry    WalkEntry
		destPath string
	}
	var smallTasks, largeTasks []pullTask
	var skipped int
	var totalBytes int64

	for _, e := range allEntries {
		destPath, err := ResolveDestPath(cfg.TargetDir, e.RelPath)
		if err != nil {
			continue
		}
		if !ShouldPullFile(destPath, e.Size, e.ModMs) {
			skipped++
			continue
		}
		t := pullTask{entry: e, destPath: destPath}
		totalBytes += e.Size
		if e.Size >= smallFileThreshold {
			largeTasks = append(largeTasks, t)
		} else {
			smallTasks = append(smallTasks, t)
		}
	}

	// Pre-flight disk space check so we never fill up the target drive mid-transfer.
	if totalBytes > 0 {
		if avail, err := availableDiskBytes(cfg.TargetDir); err == nil {
			const safetyHeadroom = 64 << 20 // 64 MB breathing room
			need := uint64(totalBytes) + safetyHeadroom
			if avail < need {
				m.finishWithError(fmt.Errorf("目标磁盘空间不足：剩余 %s，本次备份需要 %s", formatBytes(int64(avail)), formatBytes(totalBytes)))
				return
			}
		}
	}

	totalTodo := len(smallTasks) + len(largeTasks)
	if totalTodo == 0 {
		now := time.Now().UnixMilli()
		summary := fmt.Sprintf("已是最新：跳过 %d 个已备份文件", skipped)
		m.mu.Lock()
		m.status.State = "completed"
		m.status.SkippedFiles = skipped
		m.status.TotalFiles = 0
		m.status.CurrentFile = ""
		m.status.FinishedAt = now
		m.status.LastBackupAt = now
		m.status.LastSummary = summary
		m.mu.Unlock()
		return
	}

	m.mu.Lock()
	m.status.State = "running"
	m.status.TotalFiles = totalTodo
	m.status.SkippedFiles = skipped
	m.status.TotalBytes = totalBytes
	m.status.CurrentFile = "准备开始传输..."
	m.mu.Unlock()
	m.notify("state")

	var copiedFiles atomic.Int64
	var failedFiles atomic.Int64
	var copiedBytes atomic.Int64
	transferStart := time.Now()
	var lastNotifyNs atomic.Int64

	publishProgress := func(currentFile string, force bool) {
		nowNs := time.Now().UnixNano()
		if !force && nowNs-lastNotifyNs.Load() < int64(250*time.Millisecond) {
			return
		}
		lastNotifyNs.Store(nowNs)
		cb := copiedBytes.Load()
		elapsed := time.Since(transferStart).Seconds()
		var speed int64
		if elapsed > 0.05 {
			speed = int64(float64(cb) / elapsed)
		}
		m.mu.Lock()
		m.status.CopiedFiles = int(copiedFiles.Load())
		m.status.FailedFiles = int(failedFiles.Load())
		m.status.CopiedBytes = cb
		m.status.SpeedBps = speed
		if currentFile != "" {
			m.status.CurrentFile = currentFile
		}
		m.mu.Unlock()
		m.notify("progress")
	}

	// 3. Pull small files (<8MB) with 4 concurrent workers for maximum Wi-Fi throughput.
	if len(smallTasks) > 0 && ctx.Err() == nil {
		taskCh := make(chan pullTask, len(smallTasks))
		for _, t := range smallTasks {
			taskCh <- t
		}
		close(taskCh)

		workers := smallWorkers
		if len(smallTasks) < workers {
			workers = len(smallTasks)
		}
		var wg sync.WaitGroup
		for i := 0; i < workers; i++ {
			wg.Add(1)
			go func() {
				defer wg.Done()
				for t := range taskCh {
					if ctx.Err() != nil {
						return
					}
					publishProgress(filepath.Base(t.destPath), false)
					err := m.pullSmallFile(ctx, client, scheme, peerIP, t.entry, t.destPath, func(n int64) {
						copiedBytes.Add(n)
						publishProgress("", false)
					})
					if err != nil {
						if ctx.Err() == nil {
							failedFiles.Add(1)
						}
					} else {
						copiedFiles.Add(1)
					}
					publishProgress(filepath.Base(t.destPath), false)
				}
			}()
		}
		wg.Wait()
	}

	// 4. Pull large files (>=8MB) sequentially with Range resume into .nearwave.part.
	for _, t := range largeTasks {
		if ctx.Err() != nil {
			break
		}
		base := filepath.Base(t.destPath)
		publishProgress(base, true)
		err := m.pullLargeFileResumable(ctx, client, scheme, peerIP, t.entry, t.destPath, func(n int64) {
			copiedBytes.Add(n)
			publishProgress(base, false)
		})
		if err != nil {
			if ctx.Err() == nil {
				failedFiles.Add(1)
			}
		} else {
			copiedFiles.Add(1)
		}
		publishProgress(base, true)
	}

	if ctx.Err() != nil {
		m.finishCancelled()
		return
	}

	now := time.Now().UnixMilli()
	cCount := int(copiedFiles.Load())
	fCount := int(failedFiles.Load())
	cb := copiedBytes.Load()
	elapsed := time.Since(transferStart).Seconds()
	var speed int64
	if elapsed > 0.05 {
		speed = int64(float64(cb) / elapsed)
	}
	summary := fmt.Sprintf("已备份 %d 个文件（%s），跳过 %d 个", cCount, formatBytes(cb), skipped)
	if fCount > 0 {
		summary += fmt.Sprintf("，失败 %d 个", fCount)
	}

	m.mu.Lock()
	m.status.State = "completed"
	m.status.CopiedFiles = cCount
	m.status.FailedFiles = fCount
	m.status.CopiedBytes = cb
	m.status.SpeedBps = speed
	m.status.CurrentFile = ""
	m.status.FinishedAt = now
	m.status.LastBackupAt = now
	m.status.LastSummary = summary
	m.mu.Unlock()

	if m.store != nil {
		_ = m.store.LogAudit("photo_backup", peerID, summary)
	}
}

func (m *Manager) finishWithError(err error) {
	m.mu.Lock()
	m.status.State = "error"
	m.status.Error = err.Error()
	m.status.CurrentFile = ""
	m.status.FinishedAt = time.Now().UnixMilli()
	m.mu.Unlock()
}

func (m *Manager) finishCancelled() {
	m.mu.Lock()
	m.status.State = "cancelled"
	m.status.CurrentFile = ""
	m.status.FinishedAt = time.Now().UnixMilli()
	m.status.LastSummary = fmt.Sprintf("已取消（已备份 %d / %d 个）", m.status.CopiedFiles, m.status.TotalFiles)
	m.mu.Unlock()
}

func (m *Manager) walkFolder(ctx context.Context, client *http.Client, scheme, peerIP, folder string) ([]WalkEntry, error) {
	u := fmt.Sprintf("%s://%s:%d/api/v1/fs/walk?path=%s", scheme, peerIP, m.filePort, url.QueryEscape(folder))
	req, err := http.NewRequestWithContext(ctx, http.MethodGet, u, nil)
	if err != nil {
		return nil, err
	}
	resp, err := client.Do(req)
	if err != nil {
		return nil, err
	}
	defer resp.Body.Close()
	if resp.StatusCode != http.StatusOK {
		return nil, fmt.Errorf("walk HTTP %d", resp.StatusCode)
	}
	var entries []WalkEntry
	if err := json.NewDecoder(resp.Body).Decode(&entries); err != nil {
		return nil, err
	}
	return entries, nil
}

func (m *Manager) pullSmallFile(
	ctx context.Context,
	client *http.Client,
	scheme, peerIP string,
	entry WalkEntry,
	destPath string,
	onBytes func(int64),
) error {
	if err := os.MkdirAll(filepath.Dir(destPath), 0o755); err != nil {
		return err
	}
	if entry.Size == 0 {
		f, err := os.OpenFile(destPath, os.O_CREATE|os.O_WRONLY|os.O_TRUNC, 0o644)
		if err != nil {
			return err
		}
		_ = f.Close()
		restoreMtime(destPath, entry.ModMs)
		return nil
	}

	partPath := destPath + partSuffix
	u := fmt.Sprintf("%s://%s:%d/api/v1/fs/file?path=%s", scheme, peerIP, m.filePort, url.QueryEscape(entry.RelPath))
	req, err := http.NewRequestWithContext(ctx, http.MethodGet, u, nil)
	if err != nil {
		return err
	}
	resp, err := client.Do(req)
	if err != nil {
		return err
	}
	defer resp.Body.Close()
	if resp.StatusCode != http.StatusOK && resp.StatusCode != http.StatusPartialContent {
		return fmt.Errorf("HTTP %d", resp.StatusCode)
	}

	f, err := os.OpenFile(partPath, os.O_CREATE|os.O_WRONLY|os.O_TRUNC, 0o644)
	if err != nil {
		return err
	}
	buf := make([]byte, 256*1024)
	var written int64
	for {
		n, rerr := resp.Body.Read(buf)
		if n > 0 {
			wn, werr := f.Write(buf[:n])
			written += int64(wn)
			onBytes(int64(wn))
			if werr != nil {
				_ = f.Close()
				_ = os.Remove(partPath)
				return werr
			}
		}
		if rerr == io.EOF {
			break
		}
		if rerr != nil {
			_ = f.Close()
			_ = os.Remove(partPath)
			return rerr
		}
	}
	if err := f.Close(); err != nil {
		_ = os.Remove(partPath)
		return err
	}
	if entry.Size > 0 && written != entry.Size {
		_ = os.Remove(partPath)
		return fmt.Errorf("size mismatch: got %d want %d", written, entry.Size)
	}
	restoreMtime(partPath, entry.ModMs)
	if err := os.Rename(partPath, destPath); err != nil {
		_ = os.Remove(partPath)
		return err
	}
	restoreMtime(destPath, entry.ModMs)
	return nil
}

func (m *Manager) pullLargeFileResumable(
	ctx context.Context,
	client *http.Client,
	scheme, peerIP string,
	entry WalkEntry,
	destPath string,
	onBytes func(int64),
) error {
	if err := os.MkdirAll(filepath.Dir(destPath), 0o755); err != nil {
		return err
	}
	partPath := destPath + partSuffix
	var offset int64
	if info, err := os.Stat(partPath); err == nil && info.Mode().IsRegular() {
		if info.Size() > 0 && info.Size() < entry.Size {
			offset = info.Size()
			onBytes(offset)
		} else if info.Size() >= entry.Size {
			_ = os.Remove(partPath)
		}
	}

	f, err := os.OpenFile(partPath, os.O_CREATE|os.O_WRONLY, 0o644)
	if err != nil {
		return err
	}
	if _, err := f.Seek(offset, io.SeekStart); err != nil {
		_ = f.Close()
		return err
	}

	u := fmt.Sprintf("%s://%s:%d/api/v1/fs/file?path=%s", scheme, peerIP, m.filePort, url.QueryEscape(entry.RelPath))
	buf := make([]byte, 512*1024)

	for offset < entry.Size {
		if ctx.Err() != nil {
			_ = f.Close() // keep .nearwave.part for next resume!
			return ctx.Err()
		}
		end := offset + largeChunkSize - 1
		if end >= entry.Size {
			end = entry.Size - 1
		}
		req, err := http.NewRequestWithContext(ctx, http.MethodGet, u, nil)
		if err != nil {
			_ = f.Close()
			return err
		}
		req.Header.Set("Range", fmt.Sprintf("bytes=%d-%d", offset, end))
		resp, err := client.Do(req)
		if err != nil {
			_ = f.Close()
			return err
		}
		if resp.StatusCode != http.StatusPartialContent && resp.StatusCode != http.StatusOK {
			_ = resp.Body.Close()
			_ = f.Close()
			return fmt.Errorf("range HTTP %d", resp.StatusCode)
		}
		// If server ignored Range and returned 200 OK from byte 0 while we were resuming, reset.
		if resp.StatusCode == http.StatusOK && offset > 0 {
			offset = 0
			_ = f.Truncate(0)
			_, _ = f.Seek(0, io.SeekStart)
		}
		for {
			n, rerr := resp.Body.Read(buf)
			if n > 0 {
				wn, werr := f.Write(buf[:n])
				offset += int64(wn)
				onBytes(int64(wn))
				if werr != nil {
					_ = resp.Body.Close()
					_ = f.Close()
					return werr
				}
			}
			if rerr == io.EOF {
				break
			}
			if rerr != nil {
				_ = resp.Body.Close()
				_ = f.Close()
				return rerr
			}
		}
		_ = resp.Body.Close()
	}

	if err := f.Close(); err != nil {
		return err
	}
	if offset != entry.Size {
		return fmt.Errorf("incomplete transfer: %d/%d", offset, entry.Size)
	}
	restoreMtime(partPath, entry.ModMs)
	if err := os.Rename(partPath, destPath); err != nil {
		return err
	}
	restoreMtime(destPath, entry.ModMs)
	return nil
}

func (m *Manager) buildClient(peerCertPEM []byte, timeout time.Duration) (*http.Client, error) {
	if m.httpClient != nil {
		return m.httpClient(peerCertPEM)
	}
	tlsCfg, err := security.BuildClientTLSConfigPinned(m.pcID, peerCertPEM)
	if err != nil {
		return nil, err
	}
	tlsCfg.MinVersion = tls.VersionTLS13
	return &http.Client{
		Timeout: timeout,
		Transport: &http.Transport{
			TLSClientConfig:     tlsCfg,
			MaxIdleConns:        12,
			MaxIdleConnsPerHost: 8,
			MaxConnsPerHost:     8,
			IdleConnTimeout:     15 * time.Second,
			DialContext: (&net.Dialer{
				Timeout:   5 * time.Second,
				KeepAlive: 15 * time.Second,
			}).DialContext,
		},
	}, nil
}

// --- Pure helpers (unit tested) ---

var winBadSegmentChars = strings.NewReplacer(
	":", "：",
	"*", "_",
	"?", "？",
	"\"", "'",
	"<", "《",
	">", "》",
	"|", "_",
)

// SanitizeRelPaths normalizes user-selected phone relative folder paths and rejects traversal.
func SanitizeRelPaths(paths []string) []string {
	seen := map[string]struct{}{}
	out := make([]string, 0, len(paths))
	for _, raw := range paths {
		p := strings.ReplaceAll(strings.TrimSpace(raw), `\`, `/`)
		p = strings.Trim(p, "/")
		if p == "" {
			continue
		}
		bad := false
		for _, seg := range strings.Split(p, "/") {
			if seg == "" || seg == "." || seg == ".." {
				bad = true
				break
			}
		}
		if bad {
			continue
		}
		low := strings.ToLower(p)
		if _, ok := seen[low]; !ok {
			seen[low] = struct{}{}
			out = append(out, p)
		}
	}
	sort.Strings(out)
	return out
}

// ResolveDestPath maps a phone relative path (e.g. "DCIM/Camera/IMG_01.jpg") into TargetDir
// while preserving Way B exact directory layout and preventing path traversal.
func ResolveDestPath(targetDir, phoneRelPath string) (string, error) {
	baseAbs, err := filepath.Abs(targetDir)
	if err != nil {
		return "", err
	}
	cleaned := strings.ReplaceAll(strings.TrimSpace(phoneRelPath), `\`, `/`)
	cleaned = strings.Trim(cleaned, "/")
	if cleaned == "" {
		return "", errors.New("empty relative path")
	}
	segs := strings.Split(cleaned, "/")
	safeSegs := make([]string, 0, len(segs))
	for _, seg := range segs {
		if seg == "" || seg == "." || seg == ".." {
			return "", fmt.Errorf("invalid path segment: %q", seg)
		}
		s := strings.TrimRight(winBadSegmentChars.Replace(seg), ". ")
		if s == "" {
			s = "_"
		}
		safeSegs = append(safeSegs, s)
	}
	dest := filepath.Join(append([]string{baseAbs}, safeSegs...)...)
	destAbs, err := filepath.Abs(dest)
	if err != nil {
		return "", err
	}
	prefix := baseAbs
	if !strings.HasSuffix(prefix, string(filepath.Separator)) {
		prefix += string(filepath.Separator)
	}
	if !strings.HasPrefix(strings.ToLower(destAbs), strings.ToLower(prefix)) {
		return "", errors.New("path escapes target dir")
	}
	return destAbs, nil
}

// ShouldPullFile implements Strategy 2+: skip only if the file exists on PC disk,
// matches exact byte size, and (when remoteModMs > 0) matches modification time within 2 seconds.
// This keeps photo/video skips instant while catching same-size edits in notes/docs/music tags.
func ShouldPullFile(destPath string, remoteSize int64, remoteModMs int64) bool {
	info, err := os.Stat(destPath)
	if err != nil || info.IsDir() {
		return true
	}
	if info.Size() != remoteSize {
		return true
	}
	if remoteModMs > 0 {
		diffMs := info.ModTime().UnixMilli() - remoteModMs
		if diffMs < 0 {
			diffMs = -diffMs
		}
		if diffMs > 2000 {
			return true
		}
	}
	return false
}

func restoreMtime(path string, modMs int64) {
	if modMs <= 0 {
		return
	}
	t := time.UnixMilli(modMs)
	_ = os.Chtimes(path, t, t)
}

func formatBytes(b int64) string {
	if b < 1024 {
		return fmt.Sprintf("%d B", b)
	}
	kb := float64(b) / 1024.0
	if kb < 1024 {
		return fmt.Sprintf("%.1f KB", kb)
	}
	mb := kb / 1024.0
	if mb < 1024 {
		return fmt.Sprintf("%.1f MB", mb)
	}
	return fmt.Sprintf("%.2f GB", mb/1024.0)
}
