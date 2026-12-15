-- ============================================================================
-- V194: Chuyển TAILGATING thành sự cố an ninh thực thụ, bỏ module Nghi ngờ
--       (surveillance_suspicions), và tối ưu đóng mềm security_incidents thay vì xoá cứng.
-- ============================================================================

-- 1. Cột cấu trúc đóng mềm / gộp / nâng cấp tại chỗ thay cho lọc chuỗi "đã gộp vào sự cố%"
ALTER TABLE security_incidents
    ADD COLUMN IF NOT EXISTS ai_superseded BOOLEAN NOT NULL DEFAULT FALSE,
    ADD COLUMN IF NOT EXISTS merged_into_incident_id UUID NULL REFERENCES security_incidents (id) ON DELETE SET NULL,
    ADD COLUMN IF NOT EXISTS upgrade_event_id VARCHAR(64) NULL;

CREATE UNIQUE INDEX IF NOT EXISTS uq_security_incidents_upgrade_event_id
    ON security_incidents (upgrade_event_id)
    WHERE upgrade_event_id IS NOT NULL;

CREATE INDEX IF NOT EXISTS idx_security_incidents_ai_superseded_detected
    ON security_incidents (ai_superseded, detected_at DESC);

-- Đồng bộ dữ liệu gộp cũ (nếu còn dòng chưa bị V187 xoá)
UPDATE security_incidents
SET ai_superseded = TRUE
WHERE ai_superseded = FALSE
  AND LOWER(COALESCE(resolution_notes, '')) LIKE 'đã gộp vào sự cố%';

-- 2. Bỏ bảng và cấu hình riêng của module Nghi ngờ (giữ nguyên audit_event_types để toàn vẹn FK V55)
DROP TABLE IF EXISTS surveillance_suspicions;

DELETE FROM system_configurations
WHERE config_key IN ('SUSPICION_TTL_MINUTES', 'SUSPICION_DEDUP_SECONDS');

UPDATE system_configurations
SET description = 'Sự cố bám đuôi: giãn cách tối thiểu giữa hai lần cảnh báo (giây)',
    tooltip = 'Khoảng thời gian tối thiểu giữa hai lần AI phát sự cố TAILGATING trên cùng một camera.'
WHERE config_key = 'AI_TAILGATING_COOLDOWN_SECONDS';

-- 3. Thêm luật mức độ nghiêm trọng cho sự cố TAILGATING
INSERT INTO incident_severity_rules (event_type, area_level_code, time_window, severity) VALUES
    ('TAILGATING', 'PUBLIC',              'ANY', 'MEDIUM'),
    ('TAILGATING', 'CONFIDENTIAL',        'ANY', 'HIGH'),
    ('TAILGATING', 'HIGHLY_CONFIDENTIAL', 'ANY', 'CRITICAL')
ON CONFLICT (event_type, area_level_code, time_window) DO NOTHING;
