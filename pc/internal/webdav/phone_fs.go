package webdav

import (
	"bytes"
	"context"
	"encoding/json"
	"fmt"
	"io"
	"io/fs"
	"net"
	"net/http"
	"net/url"
	"os"
	"path"
	"strings"
	"sync"
	"time"

	xwebdav "golang.org/x/net/webdav"

	"phonesync-pc/internal/config"
	"phonesync-pc/internal/security"
)

type PeerProvider func() (peerIP string, peerCertPEM []byte, ok bool)

type remoteEntry struct {
	Name  string `json:"name"`
	IsDir bool   `json:"is_dir"`
	Size  int64  `json:"size"`
	ModMs int64  `json:"mod_ms"`
}

func (e remoteEntry) ModTime() time.Time {
	if e.ModMs <= 0 {
		return time.Now()
	}
	return time.UnixMilli(e.ModMs)
}

func (e remoteEntry) Mode() fs.FileMode {
	if e.IsDir {
		return fs.ModeDir | 0o755
	}
	return 0o644
}

func (e remoteEntry) Sys() any { return nil }

type remoteFileInfo struct {
	e remoteEntry
}

func (fi remoteFileInfo) Name() string       { return fi.e.Name }
func (fi remoteFileInfo) Size() int64        { return fi.e.Size }
func (fi remoteFileInfo) Mode() fs.FileMode  { return fi.e.Mode() }
func (fi remoteFileInfo) ModTime() time.Time { return fi.e.ModTime() }
func (fi remoteFileInfo) IsDir() bool        { return fi.e.IsDir }
func (fi remoteFileInfo) Sys() any           { return nil }

type dirCacheItem struct {
	expires time.Time
	entries []remoteEntry
}

type statCacheItem struct {
	expires time.Time
	entry   remoteEntry
	exists  bool
}

const cacheTTL = 15 * time.Second

// isWindowsNoise skips Explorer metadata probes that never exist on Android storage.
func isWindowsNoise(rel string) bool {
	base := strings.ToLower(path.Base(rel))
	switch base {
	case "desktop.ini", "thumbs.db", "autorun.inf", "folder.jpg", "folder.gif", "ehthumbs.db":
		return true
	}
	if strings.HasPrefix(base, "._") {
		return true
	}
	return false
}

// PhoneFS exposes the Android /sdcard/ tree over mTLS 1.3 as a WebDAV FileSystem.
type PhoneFS struct {
	pcID      *security.DeviceIdentity
	peerFn    PeerProvider
	mu        sync.Mutex
	cachedIP  string
	client    *http.Client
	dirCache  map[string]dirCacheItem
	statCache map[string]statCacheItem
}

func NewPhoneFS(pcID *security.DeviceIdentity, peerFn PeerProvider) *PhoneFS {
	return &PhoneFS{
		pcID:      pcID,
		peerFn:    peerFn,
		dirCache:  make(map[string]dirCacheItem),
		statCache: make(map[string]statCacheItem),
	}
}

func (p *PhoneFS) getClient() (string, *http.Client, error) {
	ip, certPEM, ok := p.peerFn()
	if !ok || ip == "" || len(certPEM) == 0 {
		return "", nil, os.ErrNotExist
	}
	p.mu.Lock()
	defer p.mu.Unlock()
	if p.client != nil && p.cachedIP == ip {
		return ip, p.client, nil
	}
	tlsCfg, err := security.BuildClientTLSConfigPinned(p.pcID, certPEM)
	if err != nil {
		return "", nil, err
	}
	tr := &http.Transport{
		TLSClientConfig:       tlsCfg,
		DialContext:           (&net.Dialer{Timeout: 2 * time.Second, KeepAlive: 15 * time.Second}).DialContext,
		MaxIdleConnsPerHost:   10,
		MaxConnsPerHost:       12,
		IdleConnTimeout:       12 * time.Second,
		ReadBufferSize:        1024 * 1024,
		WriteBufferSize:       1024 * 1024,
		ResponseHeaderTimeout: 60 * time.Second,
	}
	// No total body timeout so multi-GB video transfers never get aborted mid-stream.
	p.client = &http.Client{Transport: tr, Timeout: 0}
	p.cachedIP = ip
	return ip, p.client, nil
}

func cleanRel(name string) string {
	c := path.Clean("/" + strings.ReplaceAll(name, "\\", "/"))
	return strings.TrimPrefix(c, "/")
}

func (p *PhoneFS) invalidateCache(rel string) {
	p.mu.Lock()
	defer p.mu.Unlock()
	delete(p.dirCache, rel)
	delete(p.statCache, rel)
	parent := strings.TrimPrefix(path.Dir("/"+rel), "/")
	delete(p.dirCache, parent)
}

// ClearCache drops all cached remote directory/stat metadata and closes idle pooled connections.
// Call this whenever the phone connects, disconnects, or changes IP so Explorer never sees stale state.
func (p *PhoneFS) ClearCache() {
	p.mu.Lock()
	p.dirCache = make(map[string]dirCacheItem)
	p.statCache = make(map[string]statCacheItem)
	cli := p.client
	p.client = nil
	p.cachedIP = ""
	p.mu.Unlock()
	if cli != nil {
		if tr, ok := cli.Transport.(*http.Transport); ok {
			tr.CloseIdleConnections()
		}
	}
}

func (p *PhoneFS) statRemote(rel string) (remoteEntry, error) {
	if isWindowsNoise(rel) {
		return remoteEntry{}, os.ErrNotExist
	}
	now := time.Now()
	p.mu.Lock()
	if item, ok := p.statCache[rel]; ok && now.Before(item.expires) {
		p.mu.Unlock()
		if !item.exists {
			return remoteEntry{}, os.ErrNotExist
		}
		return item.entry, nil
	}
	p.mu.Unlock()

	ip, client, err := p.getClient()
	if err != nil {
		return remoteEntry{}, err
	}
	u := fmt.Sprintf("https://%s:%d/api/v1/fs/stat?path=%s", ip, config.FilePort, url.QueryEscape(rel))
	ctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
	defer cancel()
	req, _ := http.NewRequestWithContext(ctx, http.MethodGet, u, nil)
	resp, err := client.Do(req)
	if err != nil {
		return remoteEntry{}, err
	}
	defer resp.Body.Close()
	if resp.StatusCode == http.StatusNotFound {
		p.mu.Lock()
		p.statCache[rel] = statCacheItem{expires: time.Now().Add(cacheTTL), exists: false}
		p.mu.Unlock()
		return remoteEntry{}, os.ErrNotExist
	}
	if resp.StatusCode != http.StatusOK {
		return remoteEntry{}, fmt.Errorf("stat failed: http %d", resp.StatusCode)
	}
	var e remoteEntry
	if err := json.NewDecoder(resp.Body).Decode(&e); err != nil {
		return remoteEntry{}, err
	}
	p.mu.Lock()
	p.statCache[rel] = statCacheItem{expires: time.Now().Add(cacheTTL), entry: e, exists: true}
	p.mu.Unlock()
	return e, nil
}

func (p *PhoneFS) listRemote(rel string) ([]remoteEntry, error) {
	now := time.Now()
	p.mu.Lock()
	if item, ok := p.dirCache[rel]; ok && now.Before(item.expires) {
		out := append([]remoteEntry(nil), item.entries...)
		p.mu.Unlock()
		return out, nil
	}
	p.mu.Unlock()

	ip, client, err := p.getClient()
	if err != nil {
		return nil, err
	}
	u := fmt.Sprintf("https://%s:%d/api/v1/fs/list?path=%s", ip, config.FilePort, url.QueryEscape(rel))
	ctx, cancel := context.WithTimeout(context.Background(), 8*time.Second)
	defer cancel()
	req, _ := http.NewRequestWithContext(ctx, http.MethodGet, u, nil)
	resp, err := client.Do(req)
	if err != nil {
		return nil, err
	}
	defer resp.Body.Close()
	if resp.StatusCode == http.StatusNotFound {
		return nil, os.ErrNotExist
	}
	if resp.StatusCode != http.StatusOK {
		return nil, fmt.Errorf("list failed: http %d", resp.StatusCode)
	}
	var entries []remoteEntry
	if err := json.NewDecoder(resp.Body).Decode(&entries); err != nil {
		return nil, err
	}

	exp := time.Now().Add(cacheTTL)
	p.mu.Lock()
	p.dirCache[rel] = dirCacheItem{expires: exp, entries: entries}
	// Populate stat cache for every listed child so Explorer never fires N extra mTLS round-trips.
	for _, e := range entries {
		childRel := e.Name
		if rel != "" {
			childRel = rel + "/" + e.Name
		}
		p.statCache[childRel] = statCacheItem{expires: exp, entry: e, exists: true}
	}
	p.mu.Unlock()
	return entries, nil
}

func (p *PhoneFS) Mkdir(_ context.Context, name string, _ os.FileMode) error {
	rel := cleanRel(name)
	ip, client, err := p.getClient()
	if err != nil {
		return err
	}
	u := fmt.Sprintf("https://%s:%d/api/v1/fs/mkdir?path=%s", ip, config.FilePort, url.QueryEscape(rel))
	req, _ := http.NewRequest(http.MethodPost, u, nil)
	resp, err := client.Do(req)
	if err != nil {
		return err
	}
	_ = resp.Body.Close()
	if resp.StatusCode != http.StatusOK {
		return fmt.Errorf("mkdir failed: http %d", resp.StatusCode)
	}
	p.invalidateCache(rel)
	return nil
}

func (p *PhoneFS) RemoveAll(_ context.Context, name string) error {
	rel := cleanRel(name)
	if rel == "" {
		return os.ErrPermission
	}
	ip, client, err := p.getClient()
	if err != nil {
		return err
	}
	u := fmt.Sprintf("https://%s:%d/api/v1/fs/file?path=%s", ip, config.FilePort, url.QueryEscape(rel))
	req, _ := http.NewRequest(http.MethodDelete, u, nil)
	resp, err := client.Do(req)
	if err != nil {
		return err
	}
	_ = resp.Body.Close()
	if resp.StatusCode == http.StatusNotFound {
		return os.ErrNotExist
	}
	if resp.StatusCode != http.StatusOK {
		return fmt.Errorf("delete failed: http %d", resp.StatusCode)
	}
	p.invalidateCache(rel)
	return nil
}

func (p *PhoneFS) Rename(_ context.Context, _, _ string) error {
	return os.ErrPermission
}

const offlineNoticeName = "手机当前离线.txt"
const offlineNoticeBody = "手机当前未连接，打开手机端「咫尺」并确保与电脑处于同一网络后，刷新即可浏览手机文件。\r\n"

func (p *PhoneFS) isOffline() bool {
	ip, certPEM, ok := p.peerFn()
	return !ok || ip == "" || len(certPEM) == 0
}

func (p *PhoneFS) Stat(_ context.Context, name string) (os.FileInfo, error) {
	rel := cleanRel(name)
	if rel == "" {
		return remoteFileInfo{remoteEntry{Name: "手机存储", IsDir: true, ModMs: time.Now().UnixMilli()}}, nil
	}
	if rel == offlineNoticeName && p.isOffline() {
		return remoteFileInfo{remoteEntry{Name: offlineNoticeName, IsDir: false, Size: int64(len(offlineNoticeBody)), ModMs: time.Now().UnixMilli()}}, nil
	}
	e, err := p.statRemote(rel)
	if err != nil {
		return nil, err
	}
	return remoteFileInfo{e}, nil
}

func (p *PhoneFS) OpenFile(_ context.Context, name string, flag int, _ os.FileMode) (xwebdav.File, error) {
	rel := cleanRel(name)
	isWrite := flag&(os.O_WRONLY|os.O_RDWR|os.O_CREATE|os.O_TRUNC) != 0
	if isWrite {
		return newRemoteWriteFile(p, rel), nil
	}
	if rel == "" {
		return &remoteFile{p: p, rel: "", info: remoteEntry{Name: "手机存储", IsDir: true, ModMs: time.Now().UnixMilli()}}, nil
	}
	if rel == offlineNoticeName && p.isOffline() {
		return &remoteFile{
			p:    p,
			rel:  rel,
			info: remoteEntry{Name: offlineNoticeName, IsDir: false, Size: int64(len(offlineNoticeBody)), ModMs: time.Now().UnixMilli()},
			body: io.NopCloser(strings.NewReader(offlineNoticeBody)),
		}, nil
	}
	e, err := p.statRemote(rel)
	if err != nil {
		return nil, err
	}
	return &remoteFile{p: p, rel: rel, info: e}, nil
}

type remoteFile struct {
	p       *PhoneFS
	rel     string
	info    remoteEntry
	offset  int64
	dirIdx  int
	entries []os.FileInfo
	body    io.ReadCloser
}

func (f *remoteFile) Close() error {
	if f.body != nil {
		err := f.body.Close()
		f.body = nil
		return err
	}
	return nil
}

func (f *remoteFile) Stat() (os.FileInfo, error) {
	return remoteFileInfo{f.info}, nil
}

func (f *remoteFile) Readdir(count int) ([]os.FileInfo, error) {
	if !f.info.IsDir {
		return nil, os.ErrInvalid
	}
	if f.entries == nil {
		if f.rel == "" && f.p.isOffline() {
			f.entries = []os.FileInfo{
				remoteFileInfo{remoteEntry{Name: offlineNoticeName, IsDir: false, Size: int64(len(offlineNoticeBody)), ModMs: time.Now().UnixMilli()}},
			}
		} else {
			raw, err := f.p.listRemote(f.rel)
			if err != nil {
				if f.rel == "" {
					f.entries = []os.FileInfo{
						remoteFileInfo{remoteEntry{Name: offlineNoticeName, IsDir: false, Size: int64(len(offlineNoticeBody)), ModMs: time.Now().UnixMilli()}},
					}
				} else {
					return nil, err
				}
			} else {
				f.entries = make([]os.FileInfo, 0, len(raw))
				for _, e := range raw {
					f.entries = append(f.entries, remoteFileInfo{e})
				}
			}
		}
	}
	if count <= 0 {
		out := f.entries[f.dirIdx:]
		f.dirIdx = len(f.entries)
		return out, nil
	}
	if f.dirIdx >= len(f.entries) {
		return nil, io.EOF
	}
	end := f.dirIdx + count
	if end > len(f.entries) {
		end = len(f.entries)
	}
	out := f.entries[f.dirIdx:end]
	f.dirIdx = end
	return out, nil
}

func (f *remoteFile) Seek(offset int64, whence int) (int64, error) {
	var next int64
	switch whence {
	case io.SeekStart:
		next = offset
	case io.SeekCurrent:
		next = f.offset + offset
	case io.SeekEnd:
		next = f.info.Size + offset
	default:
		return 0, os.ErrInvalid
	}
	if next < 0 {
		return 0, os.ErrInvalid
	}
	if next != f.offset {
		_ = f.Close()
		f.offset = next
	}
	return f.offset, nil
}

const (
	parallelThreshold = 16 * 1024 * 1024 // enable 8-stream prefetch for files >= 16 MB
	parallelChunkSize = 4 * 1024 * 1024  // 4 MB chunks (reusing Keep-Alive mTLS sockets)
	parallelWorkers   = 8                // bounded window: max 8 * 4 MB = 32 MB RAM
)

type parallelChunk struct {
	data []byte
	err  error
}

// parallelReader prefetches consecutive Range chunks across 8 Keep-Alive mTLS 1.3 workers
// while exposing a single continuous sequential io.ReadCloser to rclone/WinFsp.
type parallelReader struct {
	ctx       context.Context
	cancel    context.CancelFunc
	client    *http.Client
	url       string
	fileSize  int64
	startOff  int64
	numChunks int
	slots     []chan parallelChunk
	windowSem chan struct{}
	curIdx    int
	curBuf    []byte
	curPos    int
	wg        sync.WaitGroup
}

func newParallelReader(client *http.Client, url string, startOff, fileSize int64) *parallelReader {
	remaining := fileSize - startOff
	numChunks := int((remaining + parallelChunkSize - 1) / parallelChunkSize)
	ctx, cancel := context.WithCancel(context.Background())
	pr := &parallelReader{
		ctx:       ctx,
		cancel:    cancel,
		client:    client,
		url:       url,
		fileSize:  fileSize,
		startOff:  startOff,
		numChunks: numChunks,
		slots:     make([]chan parallelChunk, numChunks),
		windowSem: make(chan struct{}, parallelWorkers),
	}
	for i := 0; i < numChunks; i++ {
		pr.slots[i] = make(chan parallelChunk, 1)
	}
	jobs := make(chan int, parallelWorkers)
	workers := parallelWorkers
	if numChunks < workers {
		workers = numChunks
	}
	for w := 0; w < workers; w++ {
		pr.wg.Add(1)
		go func() {
			defer pr.wg.Done()
			for idx := range jobs {
				if pr.ctx.Err() != nil {
					return
				}
				cStart := pr.startOff + int64(idx)*parallelChunkSize
				cEnd := cStart + parallelChunkSize - 1
				if cEnd >= pr.fileSize {
					cEnd = pr.fileSize - 1
				}
				data, err := pr.fetchRange(cStart, cEnd)
				select {
				case pr.slots[idx] <- parallelChunk{data: data, err: err}:
				case <-pr.ctx.Done():
					return
				}
			}
		}()
	}
	pr.wg.Add(1)
	go func() {
		defer pr.wg.Done()
		defer close(jobs)
		for i := 0; i < numChunks; i++ {
			// Strict backpressure: never have more than parallelWorkers (32 MB) in flight or buffered.
			select {
			case pr.windowSem <- struct{}{}:
			case <-pr.ctx.Done():
				return
			}
			select {
			case jobs <- i:
			case <-pr.ctx.Done():
				return
			}
		}
	}()
	return pr
}

func (pr *parallelReader) fetchRange(start, end int64) ([]byte, error) {
	chunkCtx, cancel := context.WithTimeout(pr.ctx, 15*time.Second)
	defer cancel()
	req, err := http.NewRequestWithContext(chunkCtx, http.MethodGet, pr.url, nil)
	if err != nil {
		return nil, err
	}
	req.Header.Set("Range", fmt.Sprintf("bytes=%d-%d", start, end))
	resp, err := pr.client.Do(req)
	if err != nil {
		return nil, err
	}
	defer resp.Body.Close()
	if resp.StatusCode != http.StatusPartialContent && resp.StatusCode != http.StatusOK {
		return nil, fmt.Errorf("range read failed: http %d", resp.StatusCode)
	}
	want := end - start + 1
	buf := make([]byte, want)
	n, err := io.ReadFull(resp.Body, buf)
	if err != nil && err != io.EOF && err != io.ErrUnexpectedEOF {
		return nil, err
	}
	return buf[:n], nil
}

func (pr *parallelReader) Read(p []byte) (int, error) {
	for pr.curPos >= len(pr.curBuf) {
		if pr.curIdx >= pr.numChunks {
			return 0, io.EOF
		}
		select {
		case ch := <-pr.slots[pr.curIdx]:
			pr.curIdx++
			// Release window token immediately so the next chunk starts prefetching while we copy.
			select {
			case <-pr.windowSem:
			default:
			}
			if ch.err != nil {
				return 0, ch.err
			}
			pr.curBuf = ch.data
			pr.curPos = 0
		case <-pr.ctx.Done():
			return 0, pr.ctx.Err()
		}
	}
	n := copy(p, pr.curBuf[pr.curPos:])
	pr.curPos += n
	return n, nil
}

func (pr *parallelReader) Close() error {
	pr.cancel()
	// Release any queued chunks immediately and let workers unwind in the background.
	go pr.wg.Wait()
	return nil
}

func (f *remoteFile) Read(p []byte) (int, error) {
	if f.info.IsDir {
		return 0, os.ErrInvalid
	}
	if f.offset >= f.info.Size {
		return 0, io.EOF
	}
	if f.body == nil {
		ip, client, err := f.p.getClient()
		if err != nil {
			return 0, err
		}
		u := fmt.Sprintf("https://%s:%d/api/v1/fs/file?path=%s", ip, config.FilePort, url.QueryEscape(f.rel))
		if f.info.Size-f.offset >= parallelThreshold {
			f.body = newParallelReader(client, u, f.offset, f.info.Size)
		} else {
			req, _ := http.NewRequest(http.MethodGet, u, nil)
			if f.offset > 0 {
				req.Header.Set("Range", fmt.Sprintf("bytes=%d-", f.offset))
			}
			resp, err := client.Do(req)
			if err != nil {
				return 0, err
			}
			if resp.StatusCode != http.StatusOK && resp.StatusCode != http.StatusPartialContent {
				_ = resp.Body.Close()
				return 0, fmt.Errorf("read failed: http %d", resp.StatusCode)
			}
			f.body = resp.Body
		}
	}
	n, err := f.body.Read(p)
	f.offset += int64(n)
	return n, err
}

func (f *remoteFile) Write(_ []byte) (int, error) {
	return 0, os.ErrPermission
}

const (
	uploadChunkSize = 4 * 1024 * 1024 // 4 MB parallel upload chunks
	uploadWorkers   = 6               // bounded backpressure: max 6 * 4 MB = 24 MB RAM in flight
)

// remoteWriteFile streams writes directly to the phone over mTLS 1.3 without buffering the
// entire file in RAM. Small files (< 4 MB) upload in a single 1-RTT PUT on Close; larger files
// stream concurrently as 4 MB chunks with strict backpressure so Windows Explorer reflects the
// real phone write speed and never shows fake SSD-cache progress.
type remoteWriteFile struct {
	p   *PhoneFS
	rel string

	ctx    context.Context
	cancel context.CancelFunc

	curBuf   []byte
	nextOff  int64
	totalLen int64
	chunked  bool

	sem chan struct{}
	wg  sync.WaitGroup

	errMu    sync.Mutex
	firstErr error
}

func newRemoteWriteFile(p *PhoneFS, rel string) *remoteWriteFile {
	ctx, cancel := context.WithCancel(context.Background())
	return &remoteWriteFile{
		p:      p,
		rel:    rel,
		ctx:    ctx,
		cancel: cancel,
		sem:    make(chan struct{}, uploadWorkers),
	}
}

func (w *remoteWriteFile) getErr() error {
	w.errMu.Lock()
	defer w.errMu.Unlock()
	return w.firstErr
}

func (w *remoteWriteFile) setErr(err error) {
	if err == nil {
		return
	}
	w.errMu.Lock()
	if w.firstErr == nil {
		w.firstErr = err
		w.cancel()
	}
	w.errMu.Unlock()
}

func (w *remoteWriteFile) dispatchChunk(offset int64, data []byte) error {
	if err := w.getErr(); err != nil {
		return err
	}
	// Backpressure: wait for one of the 6 concurrent upload slots before accepting more bytes.
	select {
	case w.sem <- struct{}{}:
	case <-w.ctx.Done():
		if err := w.getErr(); err != nil {
			return err
		}
		return w.ctx.Err()
	}

	w.chunked = true
	w.wg.Add(1)
	go func(off int64, chunk []byte) {
		defer w.wg.Done()
		defer func() { <-w.sem }()
		if err := w.uploadChunk(off, chunk); err != nil {
			w.setErr(err)
		}
	}(offset, data)
	return nil
}

func (w *remoteWriteFile) uploadChunk(offset int64, chunk []byte) error {
	ip, client, err := w.p.getClient()
	if err != nil {
		return err
	}
	u := fmt.Sprintf("https://%s:%d/api/v1/fs/chunk?path=%s&offset=%d",
		ip, config.FilePort, url.QueryEscape(w.rel), offset)
	chunkCtx, cancel := context.WithTimeout(w.ctx, 15*time.Second)
	defer cancel()
	req, err := http.NewRequestWithContext(chunkCtx, http.MethodPut, u, bytes.NewReader(chunk))
	if err != nil {
		return err
	}
	req.ContentLength = int64(len(chunk))
	resp, err := client.Do(req)
	if err != nil {
		return err
	}
	body, _ := io.ReadAll(io.LimitReader(resp.Body, 512))
	_ = resp.Body.Close()
	if resp.StatusCode != http.StatusOK {
		return fmt.Errorf("chunk upload failed (off=%d): http %d: %s", offset, resp.StatusCode, strings.TrimSpace(string(body)))
	}
	return nil
}

func (w *remoteWriteFile) Write(p []byte) (int, error) {
	if err := w.getErr(); err != nil {
		return 0, err
	}
	if len(p) == 0 {
		return 0, nil
	}

	written := 0
	for len(p) > 0 {
		if w.curBuf == nil {
			w.curBuf = make([]byte, 0, uploadChunkSize)
		}
		space := uploadChunkSize - len(w.curBuf)
		take := len(p)
		if take > space {
			take = space
		}
		w.curBuf = append(w.curBuf, p[:take]...)
		p = p[take:]
		written += take
		w.totalLen += int64(take)

		if len(w.curBuf) == uploadChunkSize {
			chunk := w.curBuf
			off := w.nextOff
			w.curBuf = nil
			w.nextOff += int64(len(chunk))
			if err := w.dispatchChunk(off, chunk); err != nil {
				return written, err
			}
		}
	}
	return written, nil
}

func (w *remoteWriteFile) Read(_ []byte) (int, error)         { return 0, io.EOF }
func (w *remoteWriteFile) Seek(_ int64, _ int) (int64, error) { return w.totalLen, nil }
func (w *remoteWriteFile) Readdir(_ int) ([]os.FileInfo, error) {
	return nil, os.ErrInvalid
}
func (w *remoteWriteFile) Stat() (os.FileInfo, error) {
	return remoteFileInfo{remoteEntry{Name: path.Base(w.rel), Size: w.totalLen, ModMs: time.Now().UnixMilli()}}, nil
}

func (w *remoteWriteFile) abortRemotePart() {
	ip, client, err := w.p.getClient()
	if err != nil {
		return
	}
	ctx, cancel := context.WithTimeout(context.Background(), 3*time.Second)
	defer cancel()
	u := fmt.Sprintf("https://%s:%d/api/v1/fs/part?path=%s", ip, config.FilePort, url.QueryEscape(w.rel))
	req, _ := http.NewRequestWithContext(ctx, http.MethodDelete, u, nil)
	if resp, err := client.Do(req); err == nil && resp != nil {
		_ = resp.Body.Close()
	}
}

func (w *remoteWriteFile) Close() error {
	defer w.cancel()

	// Fast path for small files (< 4 MB, including 0-byte probes): single 1-RTT PUT.
	if !w.chunked {
		if err := w.getErr(); err != nil {
			return err
		}
		ip, client, err := w.p.getClient()
		if err != nil {
			return err
		}
		u := fmt.Sprintf("https://%s:%d/api/v1/fs/file?path=%s", ip, config.FilePort, url.QueryEscape(w.rel))
		data := w.curBuf
		w.curBuf = nil
		req, err := http.NewRequest(http.MethodPut, u, bytes.NewReader(data))
		if err != nil {
			return err
		}
		req.ContentLength = int64(len(data))
		resp, err := client.Do(req)
		if err != nil {
			return err
		}
		body, _ := io.ReadAll(io.LimitReader(resp.Body, 512))
		_ = resp.Body.Close()
		if resp.StatusCode != http.StatusOK {
			return fmt.Errorf("upload failed: http %d: %s", resp.StatusCode, strings.TrimSpace(string(body)))
		}
		w.updateStatCache()
		return nil
	}

	// Chunked path: flush any trailing partial chunk, wait for all workers, then atomically commit.
	if len(w.curBuf) > 0 && w.getErr() == nil {
		chunk := w.curBuf
		off := w.nextOff
		w.curBuf = nil
		w.nextOff += int64(len(chunk))
		if err := w.dispatchChunk(off, chunk); err != nil {
			w.setErr(err)
		}
	}
	w.wg.Wait()

	if err := w.getErr(); err != nil {
		w.abortRemotePart()
		return err
	}

	ip, client, err := w.p.getClient()
	if err != nil {
		w.abortRemotePart()
		return err
	}
	u := fmt.Sprintf("https://%s:%d/api/v1/fs/commit?path=%s&size=%d",
		ip, config.FilePort, url.QueryEscape(w.rel), w.totalLen)
	req, err := http.NewRequest(http.MethodPost, u, nil)
	if err != nil {
		w.abortRemotePart()
		return err
	}
	resp, err := client.Do(req)
	if err != nil {
		w.abortRemotePart()
		return err
	}
	body, _ := io.ReadAll(io.LimitReader(resp.Body, 512))
	_ = resp.Body.Close()
	if resp.StatusCode != http.StatusOK {
		w.abortRemotePart()
		return fmt.Errorf("commit failed: http %d: %s", resp.StatusCode, strings.TrimSpace(string(body)))
	}

	w.updateStatCache()
	return nil
}

func (w *remoteWriteFile) updateStatCache() {
	w.p.invalidateCache(w.rel)
	w.p.mu.Lock()
	w.p.statCache[w.rel] = statCacheItem{
		expires: time.Now().Add(cacheTTL),
		exists:  true,
		entry: remoteEntry{
			Name:  path.Base(w.rel),
			IsDir: false,
			Size:  w.totalLen,
			ModMs: time.Now().UnixMilli(),
		},
	}
	w.p.mu.Unlock()
}
