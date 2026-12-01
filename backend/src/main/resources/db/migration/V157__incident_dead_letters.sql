-- ============================================================================
-- V157: Lưu tin MQTT sự cố lỗi vĩnh viễn (dead-letter) để ADMIN xem lại
--   Trước đây consumer chỉ ghi log ERROR rồi ack tin: payload hỏng, vi phạm ràng buộc (không phải trùng event_id),
--   camera không tồn tại, lỗi không phân loại được -> tin mất hẳn. Lỗi tạm và trùng event_id không vào bảng này.
-- ============================================================================

CREATE TABLE IF NOT EXISTS incident_dead_letters (
    id                 UUID          PRIMARY KEY,
    topic              VARCHAR(255),
    -- Payload đã làm sạch (bỏ ảnh base64 / embedding) và cắt ở 16 384 ký tự: tin hợp lệ của AI khoảng 1 KB,
    -- 16 KB đủ dư để xem lại mà vẫn chặn được tin rác cực lớn làm phình bảng.
    payload            VARCHAR(16384) NOT NULL,
    payload_size_bytes INTEGER       NOT NULL,
    payload_truncated  BOOLEAN       NOT NULL DEFAULT FALSE,
    payload_redacted   BOOLEAN       NOT NULL DEFAULT FALSE,
    event_id           VARCHAR(100),
    -- Tên lớp ngoại lệ + dòng đầu thông điệp (không lưu stack trace, không lưu phần "Detail: Failing row contains")
    error_type         VARCHAR(100)  NOT NULL,
    error_message      VARCHAR(500),
    received_at        TIMESTAMPTZ   NOT NULL,
    status             VARCHAR(20)   NOT NULL DEFAULT 'NEW',
    reviewed_at        TIMESTAMPTZ,
    reviewed_by        UUID          REFERENCES users (id) ON DELETE SET NULL,
    created_at         TIMESTAMPTZ   NOT NULL DEFAULT now(),
    CONSTRAINT chk_incident_dead_letters_status CHECK (status IN ('NEW', 'REVIEWED')),
    CONSTRAINT chk_incident_dead_letters_size CHECK (payload_size_bytes >= 0)
);

CREATE INDEX IF NOT EXISTS idx_incident_dead_letters_received_at
    ON incident_dead_letters (received_at DESC);

CREATE INDEX IF NOT EXISTS idx_incident_dead_letters_status_received
    ON incident_dead_letters (status, received_at DESC);
