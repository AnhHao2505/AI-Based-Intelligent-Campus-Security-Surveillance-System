-- ============================================================================
-- V156: Tra cứu lịch sử sự cố (cột subject_full_name + chỉ mục) và cấu hình thời hạn
--       tự động dọn ảnh bằng chứng sự cố / ảnh khuôn mặt tài khoản đã xóa mềm
-- ============================================================================

-- 1. Cột họ tên người liên quan trên security_incidents để lọc nhanh theo tên / mã người
ALTER TABLE security_incidents
    ADD COLUMN IF NOT EXISTS subject_full_name VARCHAR(150) NULL;

UPDATE security_incidents si
SET subject_full_name = u.full_name
FROM users u
WHERE si.subject_user_code IS NOT NULL
  AND si.subject_full_name IS NULL
  AND UPPER(si.subject_user_code) = UPPER(u.user_code);

CREATE INDEX IF NOT EXISTS idx_security_incidents_detected_at_desc
    ON security_incidents (detected_at DESC);

CREATE INDEX IF NOT EXISTS idx_security_incidents_area_detected
    ON security_incidents (area_id, detected_at DESC)
    WHERE area_id IS NOT NULL;

CREATE INDEX IF NOT EXISTS idx_security_incidents_subject_code_lower
    ON security_incidents (LOWER(subject_user_code))
    WHERE subject_user_code IS NOT NULL;

-- 2. Tham số cấu hình thời hạn lưu trữ ảnh sự cố & ảnh khuôn mặt tài khoản đã xóa
INSERT INTO system_configurations (
    config_key,
    config_value,
    data_type,
    min_value,
    max_value,
    unit,
    config_group,
    display_order,
    description,
    editable,
    tooltip
) VALUES
    ('INCIDENT_IMAGE_RETENTION_DAYS', '90', 'INTEGER', 7, 3650, 'ngày', 'SECURITY', 76,
     'Thời gian lưu trữ ảnh bằng chứng sự cố', true,
     'Ảnh chụp cảnh báo và ảnh bằng chứng xử lý của sự cố cũ hơn số ngày này sẽ được tác vụ dọn dẹp hằng ngày tự động xóa trên kho lưu trữ (giữ nguyên bản ghi sự cố).'),
    ('DELETED_USER_FACE_RETENTION_DAYS', '30', 'INTEGER', 1, 365, 'ngày', 'ACCOUNT', 3,
     'Thời gian lưu giữ dữ liệu khuôn mặt sau khi xóa tài khoản', true,
     'Sau khi tài khoản bị xóa quá số ngày này, tác vụ dọn dẹp hằng ngày sẽ tự động xóa ảnh chân dung và vector khuôn mặt tương ứng trên kho lưu trữ.')
ON CONFLICT (config_key) DO NOTHING;
