package store

import (
	"database/sql"
	"fmt"
	"os"
	"path/filepath"
	"strings"
	"time"

	_ "modernc.org/sqlite"
)

type ClipboardEntry struct {
	ID             int64
	SourceDeviceID string
	MIME           string
	SHA256         string
	TextContent    string
	LocalPath      string
	SizeBytes      int64
	Pinned         bool
	CreatedAt      int64
	UpdatedAt      int64
}

type TrustedDevice struct {
	DeviceID    string
	DeviceName  string
	Platform    string
	Fingerprint string
	CertPEM     string
	PairedAt    int64
	LastSeenAt  int64
}

type AuditLog struct {
	ID        int64
	EventType string
	DeviceID  string
	Detail    string
	CreatedAt int64
}

type Store struct {
	db *sql.DB
}

func Open(dbPath string) (*Store, error) {
	if err := os.MkdirAll(filepath.Dir(dbPath), 0o700); err != nil {
		return nil, err
	}
	db, err := sql.Open("sqlite", dbPath)
	if err != nil {
		return nil, err
	}
	s := &Store{db: db}
	if err := s.migrate(); err != nil {
		_ = db.Close()
		return nil, err
	}
	return s, nil
}

func (s *Store) Close() error {
	return s.db.Close()
}

func (s *Store) migrate() error {
	stmts := []string{
		`PRAGMA journal_mode = WAL;`,
		`CREATE TABLE IF NOT EXISTS trusted_devices (
			device_id TEXT PRIMARY KEY,
			device_name TEXT NOT NULL,
			platform TEXT NOT NULL,
			fingerprint TEXT NOT NULL UNIQUE,
			cert_pem TEXT NOT NULL,
			paired_at INTEGER NOT NULL,
			last_seen_at INTEGER NOT NULL
		);`,
		`CREATE TABLE IF NOT EXISTS clipboard_history (
			id INTEGER PRIMARY KEY AUTOINCREMENT,
			source_device_id TEXT NOT NULL,
			mime TEXT NOT NULL,
			sha256 TEXT NOT NULL UNIQUE,
			text_content TEXT NOT NULL DEFAULT '',
			size_bytes INTEGER NOT NULL,
			pinned INTEGER NOT NULL DEFAULT 0,
			created_at INTEGER NOT NULL,
			updated_at INTEGER NOT NULL
		);`,
		`CREATE INDEX IF NOT EXISTS idx_clipboard_updated ON clipboard_history(pinned DESC, updated_at DESC);`,
		`CREATE TABLE IF NOT EXISTS audit_logs (
			id INTEGER PRIMARY KEY AUTOINCREMENT,
			event_type TEXT NOT NULL,
			device_id TEXT NOT NULL DEFAULT '',
			detail TEXT NOT NULL,
			created_at INTEGER NOT NULL
		);`,
	}
	for _, stmt := range stmts {
		if _, err := s.db.Exec(stmt); err != nil {
			return fmt.Errorf("migrate sqlite: %w", err)
		}
	}
	// Backfill local_path column on existing databases without breaking legacy data.
	if _, err := s.db.Exec(`ALTER TABLE clipboard_history ADD COLUMN local_path TEXT NOT NULL DEFAULT '';`); err != nil {
		if !strings.Contains(strings.ToLower(err.Error()), "duplicate column") {
			return fmt.Errorf("migrate local_path: %w", err)
		}
	}
	return nil
}

// UpsertClipboard saves a clipboard item or bumps updated_at if the SHA-256 already exists.
func (s *Store) UpsertClipboard(sourceDeviceID, mime, hash, text string, sizeBytes int64) (int64, error) {
	return s.UpsertClipboardWithPath(sourceDeviceID, mime, hash, text, "", sizeBytes)
}

// UpsertClipboardWithPath saves a clipboard item along with an optional local disk path ("取货单")
// so images and arbitrary files never bloat SQLite or RAM.
func (s *Store) UpsertClipboardWithPath(sourceDeviceID, mime, hash, text, localPath string, sizeBytes int64) (int64, error) {
	now := time.Now().UnixMilli()
	_, err := s.db.Exec(`
		INSERT INTO clipboard_history (source_device_id, mime, sha256, text_content, local_path, size_bytes, pinned, created_at, updated_at)
		VALUES (?, ?, ?, ?, ?, ?, 0, ?, ?)
		ON CONFLICT(sha256) DO UPDATE SET
			source_device_id = excluded.source_device_id,
			local_path = CASE WHEN excluded.local_path != '' THEN excluded.local_path ELSE clipboard_history.local_path END,
			updated_at = excluded.updated_at
	`, sourceDeviceID, mime, hash, text, localPath, sizeBytes, now, now)
	if err != nil {
		return 0, err
	}
	var id int64
	if err := s.db.QueryRow(`SELECT id FROM clipboard_history WHERE sha256 = ?`, hash).Scan(&id); err != nil {
		return 0, err
	}
	return id, nil
}

// InsertClipboardBatch inserts unique clipboard items inside one transaction,
// skipping duplicates both within the batch itself and already stored in SQLite.
func (s *Store) InsertClipboardBatch(sourceDeviceID string, items []ClipboardEntry) (inserted int, skipped int, err error) {
	tx, err := s.db.Begin()
	if err != nil {
		return 0, 0, err
	}
	defer func() {
		if err != nil {
			_ = tx.Rollback()
		}
	}()

	stmt, err := tx.Prepare(`
		INSERT INTO clipboard_history (source_device_id, mime, sha256, text_content, size_bytes, pinned, created_at, updated_at)
		VALUES (?, ?, ?, ?, ?, 0, ?, ?)
		ON CONFLICT(sha256) DO NOTHING
	`)
	if err != nil {
		return 0, 0, err
	}
	defer stmt.Close()

	seen := make(map[string]struct{}, len(items))
	now := time.Now().UnixMilli()
	for i, it := range items {
		if it.SHA256 == "" {
			skipped++
			continue
		}
		if _, dup := seen[it.SHA256]; dup {
			skipped++
			continue
		}
		seen[it.SHA256] = struct{}{}

		ts := it.UpdatedAt
		if ts <= 0 {
			ts = now + int64(i)
		}
		res, execErr := stmt.Exec(sourceDeviceID, it.MIME, it.SHA256, it.TextContent, it.SizeBytes, ts, ts)
		if execErr != nil {
			return 0, 0, execErr
		}
		aff, _ := res.RowsAffected()
		if aff > 0 {
			inserted++
		} else {
			skipped++
		}
	}
	if err = tx.Commit(); err != nil {
		return 0, 0, err
	}
	return inserted, skipped, nil
}

func (s *Store) SearchClipboard(query string, limit int) ([]ClipboardEntry, error) {
	return s.SearchClipboardFiltered(query, "all", "", limit)
}

// SearchClipboardFiltered applies text and source filters in SQL BEFORE LIMIT
// so newer PC entries never starve older phone entries (and vice versa).
func (s *Store) SearchClipboardFiltered(query, source, selfDeviceID string, limit int) ([]ClipboardEntry, error) {
	if limit <= 0 {
		limit = 50
	}
	var conds []string
	var args []any
	if query != "" {
		conds = append(conds, "text_content LIKE ?")
		args = append(args, "%"+query+"%")
	}
	switch source {
	case "phone":
		if selfDeviceID != "" {
			conds = append(conds, "source_device_id != ?")
			args = append(args, selfDeviceID)
		}
	case "pc":
		if selfDeviceID != "" {
			conds = append(conds, "source_device_id = ?")
			args = append(args, selfDeviceID)
		}
	}
	whereClause := ""
	if len(conds) > 0 {
		whereClause = "WHERE " + strings.Join(conds, " AND ")
	}
	args = append(args, limit)
	rows, err := s.db.Query(`
		SELECT id, source_device_id, mime, sha256, text_content, local_path, size_bytes, pinned, created_at, updated_at
		FROM clipboard_history
		`+whereClause+`
		ORDER BY pinned DESC, updated_at DESC
		LIMIT ?
	`, args...)
	if err != nil {
		return nil, err
	}
	defer rows.Close()

	var result []ClipboardEntry
	for rows.Next() {
		var e ClipboardEntry
		var pinned int
		if err := rows.Scan(&e.ID, &e.SourceDeviceID, &e.MIME, &e.SHA256, &e.TextContent, &e.LocalPath, &e.SizeBytes, &pinned, &e.CreatedAt, &e.UpdatedAt); err != nil {
			return nil, err
		}
		e.Pinned = pinned == 1
		result = append(result, e)
	}
	return result, rows.Err()
}

func (s *Store) UpsertTrustedDevice(d TrustedDevice) error {
	now := time.Now().UnixMilli()
	if d.PairedAt == 0 {
		d.PairedAt = now
	}
	if d.LastSeenAt == 0 {
		d.LastSeenAt = now
	}
	_, err := s.db.Exec(`
		INSERT INTO trusted_devices (device_id, device_name, platform, fingerprint, cert_pem, paired_at, last_seen_at)
		VALUES (?, ?, ?, ?, ?, ?, ?)
		ON CONFLICT(device_id) DO UPDATE SET
			device_name = excluded.device_name,
			fingerprint = excluded.fingerprint,
			cert_pem = excluded.cert_pem,
			last_seen_at = excluded.last_seen_at
	`, d.DeviceID, d.DeviceName, d.Platform, d.Fingerprint, d.CertPEM, d.PairedAt, d.LastSeenAt)
	return err
}

func (s *Store) GetTrustedDeviceCert(deviceID string) ([]byte, error) {
	var pemStr string
	if err := s.db.QueryRow(`SELECT cert_pem FROM trusted_devices WHERE device_id = ?`, deviceID).Scan(&pemStr); err != nil {
		return nil, err
	}
	return []byte(pemStr), nil
}

func (s *Store) ListTrustedDeviceCerts() ([][]byte, error) {
	rows, err := s.db.Query(`SELECT cert_pem FROM trusted_devices`)
	if err != nil {
		return nil, err
	}
	defer rows.Close()
	var certs [][]byte
	for rows.Next() {
		var pemStr string
		if err := rows.Scan(&pemStr); err != nil {
			return nil, err
		}
		certs = append(certs, []byte(pemStr))
	}
	return certs, rows.Err()
}

func (s *Store) LogAudit(eventType, deviceID, detail string) error {
	_, err := s.db.Exec(`
		INSERT INTO audit_logs (event_type, device_id, detail, created_at)
		VALUES (?, ?, ?, ?)
	`, eventType, deviceID, detail, time.Now().UnixMilli())
	return err
}

func (s *Store) GetClipboardByID(id int64) (*ClipboardEntry, error) {
	var e ClipboardEntry
	var pinned int
	err := s.db.QueryRow(`
		SELECT id, source_device_id, mime, sha256, text_content, local_path, size_bytes, pinned, created_at, updated_at
		FROM clipboard_history WHERE id = ?
	`, id).Scan(&e.ID, &e.SourceDeviceID, &e.MIME, &e.SHA256, &e.TextContent, &e.LocalPath, &e.SizeBytes, &pinned, &e.CreatedAt, &e.UpdatedAt)
	if err != nil {
		return nil, err
	}
	e.Pinned = pinned == 1
	return &e, nil
}

func (s *Store) TogglePinClipboard(id int64) (bool, error) {
	_, err := s.db.Exec(`UPDATE clipboard_history SET pinned = CASE WHEN pinned = 1 THEN 0 ELSE 1 END WHERE id = ?`, id)
	if err != nil {
		return false, err
	}
	var pinned int
	if err := s.db.QueryRow(`SELECT pinned FROM clipboard_history WHERE id = ?`, id).Scan(&pinned); err != nil {
		return false, err
	}
	return pinned == 1, nil
}

func (s *Store) DeleteClipboard(id int64) error {
	_, err := s.db.Exec(`DELETE FROM clipboard_history WHERE id = ?`, id)
	return err
}

func (s *Store) ClearClipboard(keepPinned bool) error {
	if keepPinned {
		_, err := s.db.Exec(`DELETE FROM clipboard_history WHERE pinned = 0`)
		return err
	}
	_, err := s.db.Exec(`DELETE FROM clipboard_history`)
	return err
}

func (s *Store) ListTrustedDevices() ([]TrustedDevice, error) {
	rows, err := s.db.Query(`
		SELECT device_id, device_name, platform, fingerprint, '', paired_at, last_seen_at
		FROM trusted_devices ORDER BY last_seen_at DESC
	`)
	if err != nil {
		return nil, err
	}
	defer rows.Close()
	var res []TrustedDevice
	for rows.Next() {
		var d TrustedDevice
		if err := rows.Scan(&d.DeviceID, &d.DeviceName, &d.Platform, &d.Fingerprint, &d.CertPEM, &d.PairedAt, &d.LastSeenAt); err != nil {
			return nil, err
		}
		res = append(res, d)
	}
	return res, rows.Err()
}

// DeleteTrustedDevice permanently removes a paired device from the local trust store.
func (s *Store) DeleteTrustedDevice(deviceID string) error {
	_, err := s.db.Exec(`DELETE FROM trusted_devices WHERE device_id = ?`, deviceID)
	return err
}

// TouchTrustedDevice updates last_seen_at to the current time for a paired device.
func (s *Store) TouchTrustedDevice(deviceID string) error {
	if deviceID == "" {
		return nil
	}
	_, err := s.db.Exec(`UPDATE trusted_devices SET last_seen_at = ? WHERE device_id = ?`, time.Now().UnixMilli(), deviceID)
	return err
}

// ListAuditLogs returns the most recent security & connection audit entries, newest first.
func (s *Store) ListAuditLogs(limit int) ([]AuditLog, error) {
	if limit <= 0 {
		limit = 40
	}
	if limit > 200 {
		limit = 200
	}
	rows, err := s.db.Query(`
		SELECT id, event_type, device_id, detail, created_at
		FROM audit_logs
		ORDER BY id DESC
		LIMIT ?
	`, limit)
	if err != nil {
		return nil, err
	}
	defer rows.Close()
	var res []AuditLog
	for rows.Next() {
		var a AuditLog
		if err := rows.Scan(&a.ID, &a.EventType, &a.DeviceID, &a.Detail, &a.CreatedAt); err != nil {
			return nil, err
		}
		res = append(res, a)
	}
	return res, rows.Err()
}
