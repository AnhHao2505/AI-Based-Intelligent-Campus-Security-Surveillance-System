-- ============================================================================
-- V172 (G4 P1): trạng thái áp dụng AI Profile trên từng camera + version profile của sự cố
--   camera_ai_runtime_status: ghi từ heartbeat campus/edge/status/{edge_id} (camera có trong danh sách cameras của edge).
--     running_profile_version NULL = edge chưa báo (edge cũ) / không rõ.
--     failure_notified_for_version: version đã báo lỗi áp dụng cho ADMIN, để job không báo lặp.
--   security_incidents.ai_profile_version: version profile AI đang chạy lúc phát hiện (payload cảnh báo gửi kèm).
--   Thêm cặp audit AI_PROFILE (module SYSTEM_CONFIG, chỉ ADMIN đọc - V112) và 2 loại thông báo.
-- ============================================================================
CREATE TABLE camera_ai_runtime_status (
    camera_id                   UUID PRIMARY KEY REFERENCES cameras (id) ON DELETE CASCADE,
    edge_id                     VARCHAR(100) NULL,
    running_profile_version     INTEGER      NULL,
    running_model_name          VARCHAR(100) NULL,
    running_model_sha256        VARCHAR(64)  NULL,
    apply_error                 TEXT         NULL,
    reported_at                 TIMESTAMPTZ  NOT NULL,
    failure_notified_for_version INTEGER     NULL
);

ALTER TABLE security_incidents
    ADD COLUMN IF NOT EXISTS ai_profile_version INTEGER NULL;

INSERT INTO audit_event_types (target_type, action, module, description) VALUES
    ('AI_PROFILE', 'ACTIVATE', 'SYSTEM_CONFIG', 'Kích hoạt version AI Profile mới'),
    ('AI_PROFILE', 'ROLLBACK', 'SYSTEM_CONFIG', 'Khôi phục AI Profile về tham số của version cũ'),
    ('AI_PROFILE', 'APPLY_FAILED', 'SYSTEM_CONFIG', 'Camera không áp dụng được AI Profile đang hoạt động')
ON CONFLICT (target_type, action) DO NOTHING;

ALTER TABLE notifications
    DROP CONSTRAINT IF EXISTS chk_notifications_type,
    ADD CONSTRAINT chk_notifications_type CHECK (type IN (
        'REQUEST_APPROVED',
        'REQUEST_REJECTED',
        'EXPIRING_SOON',
        'ACCESS_DENIED',
        'ADDED_TO_GROUP',
        'NEW_REQUEST_PENDING',
        'REQUEST_CANCELLED',
        'PENDING_OVERDUE',
        'EVENT_MODE_LIMIT_CHANGED',
        'EVENT_MODE_CHANGED',
        'EVENT_MODE_EXPIRING',
        'EVENT_MODE_SCHEDULED',
        'EVENT_MODE_SCHEDULE_STARTING',
        'EVENT_MODE_SCHEDULE_FAILED',
        'AREA_TYPE_CHANGED',
        'REQUEST_SYSTEM_CANCELLED',
        'GUEST_VISIT_PENDING',
        'GUEST_VISIT_APPROVED',
        'GUEST_VISIT_REJECTED',
        'GUEST_VISIT_REVOKED',
        'GUEST_VISIT_EXPIRED',
        'GUEST_PHOTO_REQUIRED',
        'ACCESS_PERMISSION_REVOKED',
        'GUEST_VISIT_CANCELLED_BY_SYSTEM',
        'REQUEST_FINISHED',
        'INCIDENT_ESCALATED',
        'INCIDENT_ESCALATION_NO_FM',
        'ACCOUNT_LOCKED',
        'CAMERA_OFFLINE',
        'SHIFT_PRESENCE_CONFIRMED',
        'AI_PROFILE_ACTIVATED',
        'AI_PROFILE_APPLY_FAILED'
    ));
