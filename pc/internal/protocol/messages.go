package protocol

type PairRequest struct {
	DeviceID   string `json:"device_id"`
	DeviceName string `json:"device_name"`
	Platform   string `json:"platform"`
	PairCode   string `json:"pair_code"`
	CertPEM    string `json:"cert_pem"`
}

type PairResponse struct {
	OK          bool   `json:"ok"`
	DeviceID    string `json:"device_id"`
	DeviceName  string `json:"device_name"`
	Fingerprint string `json:"fingerprint"`
	CertPEM     string `json:"cert_pem"`
	Error       string `json:"error,omitempty"`
}

type ClipboardPayload struct {
	MIME       string `json:"mime"`
	SHA256     string `json:"sha256"`
	SizeBytes  int64  `json:"size_bytes"`
	Text       string `json:"text,omitempty"`
	DataBase64 string `json:"data_base64,omitempty"`
}

type PhotoPayload struct {
	MediaID     string `json:"media_id"`
	FileName    string `json:"file_name"`
	RelPath     string `json:"rel_path"`
	SizeBytes   int64  `json:"size_bytes"`
	TakenAtMs   int64  `json:"taken_at_ms"`
}

type SyncMessage struct {
	Type           string             `json:"type"` // "clipboard" | "clipboard_batch" | "clipboard_batch_ack" | "clipboard_updated" | "photo_new" | "ping" | "pong" | "disconnect"
	ID             string             `json:"id"`
	SourceDeviceID string             `json:"source_device_id"`
	TimestampMs    int64              `json:"timestamp_ms"`
	Reason         string             `json:"reason,omitempty"`
	Payload        *ClipboardPayload  `json:"payload,omitempty"`
	Items          []ClipboardPayload `json:"items,omitempty"`
	Ack            *BatchAck          `json:"ack,omitempty"`
	Photo          *PhotoPayload      `json:"photo,omitempty"`
}

type BatchAck struct {
	Received   int `json:"received"`
	Inserted   int `json:"inserted"`
	SkippedDup int `json:"skipped_dup"`
}
