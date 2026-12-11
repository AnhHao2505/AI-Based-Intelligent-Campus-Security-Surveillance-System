-- ============================================================================
-- V178: Cài đặt phát hiện theo từng camera (thay cho việc suy chế độ AI từ loại camera / cấp khu vực)
--   Trước đây AI tự truy vấn DB: camera PUBLIC_AREA / CORRIDOR (hoặc khu cấp 1) thì ngủ ban ngày và không báo người
--   lạ ban ngày; công tắc chuyển động lạ là một khoá toàn hệ thống (AI_SUSPICIOUS_MOTION_ENABLED).
--   Nay mỗi camera có một dòng cài đặt, ADMIN sửa ở tab "Cài đặt phát hiện"; Backend gửi xuống edge trong payload
--   retained campus/edge/config/cameras/{code} (mục "detection"). Loại camera / cấp khu vực chỉ còn dùng cho phân quyền.
--   Dòng khởi tạo giữ NGUYÊN hành vi cũ: camera công cộng / hành lang chỉ chạy ban đêm, camera hạn chế chạy 24/7;
--   chuyển động lạ lấy theo giá trị khoá toàn hệ thống hiện tại; chống giả mạo ENFORCE (chặn ảnh in; không còn chế độ chỉ ghi log).
--   Khoá AI_SUSPICIOUS_MOTION_ENABLED bị xoá (chỉ còn công tắc theo camera).
-- ============================================================================
CREATE TABLE camera_detection_settings (
    camera_id                  UUID PRIMARY KEY REFERENCES cameras (id) ON DELETE CASCADE,
    day_enabled                BOOLEAN     NOT NULL DEFAULT true,
    night_enabled              BOOLEAN     NOT NULL DEFAULT true,
    unknown_alert_enabled      BOOLEAN     NOT NULL DEFAULT true,
    unauthorized_alert_enabled BOOLEAN     NOT NULL DEFAULT true,
    intrusion_alert_enabled    BOOLEAN     NOT NULL DEFAULT true,
    suspicious_motion_enabled  BOOLEAN     NOT NULL DEFAULT true,
    liveness_mode              VARCHAR(10) NOT NULL DEFAULT 'ENFORCE',
    updated_by                 UUID        NULL REFERENCES users (id) ON DELETE SET NULL,
    updated_at                 TIMESTAMPTZ NOT NULL DEFAULT now(),
    CONSTRAINT chk_camera_detection_liveness_mode CHECK (liveness_mode IN ('OFF', 'ENFORCE')),
    CONSTRAINT chk_camera_detection_any_period CHECK (day_enabled OR night_enabled)
);

INSERT INTO camera_detection_settings (camera_id, day_enabled, suspicious_motion_enabled)
SELECT c.id,
       NOT (c.camera_type IN ('PUBLIC_AREA', 'CORRIDOR')
            OR (a.id IS NOT NULL AND (a.area_level = 'PUBLIC' OR a.area_access_level <= 1))),
       COALESCE((SELECT lower(trim(s.config_value)) = 'true'
                 FROM system_configurations s WHERE s.config_key = 'AI_SUSPICIOUS_MOTION_ENABLED'), true)
FROM cameras c
LEFT JOIN areas a ON a.id = c.area_id
WHERE c.deleted_at IS NULL;

DELETE FROM system_configurations WHERE config_key = 'AI_SUSPICIOUS_MOTION_ENABLED';
