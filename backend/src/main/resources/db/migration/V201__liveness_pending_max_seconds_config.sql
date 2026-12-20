-- ============================================================================
-- V201: Cấu hình AI (tab AI_CONFIG) cho nhận diện ở xa
--   1) Thêm AI_LIVENESS_PENDING_MAX_SECONDS: mặt đã khớp danh tính nhưng quá nhỏ để kiểm tra người thật thì hệ thống
--      chờ tối đa số giây này (sau thời gian chờ nhận diện) để người đó lại gần; hết giờ mà chưa xác minh được thì
--      coi là người lạ. Mặc định 3, cho chỉnh 1–3 giây (trước đây cố định FACE_LIVENESS_PENDING_MAX_SECONDS trong .env).
--   2) Xếp mục mới ngay sau "Độ nhạy phát hiện giả mạo khuôn mặt" và đánh lại thứ tự liên tục.
-- ============================================================================

INSERT INTO system_configurations (config_key, config_value, data_type, min_value, max_value, unit, config_group, display_order, description, tooltip, editable)
VALUES
    ('AI_LIVENESS_PENDING_MAX_SECONDS', '3.0', 'DECIMAL', 1.0, 3.0, 'giây', 'AI_CONFIG', 6,
     'Thời gian chờ xác minh người thật khi khuôn mặt ở xa',
     'Khi khuôn mặt đã khớp danh tính nhưng còn quá nhỏ để kiểm tra người thật hay ảnh in, hệ thống chờ thêm tối đa số giây này (sau thời gian chờ nhận diện khuôn mặt) để người đó tiến lại gần. Xác minh được thì nhận đúng người; hết giờ thì xử lý như người lạ. Tăng lên: ít báo nhầm người lạ cho người có quyền đứng xa nhưng cảnh báo đến muộn hơn. Áp dụng ngay cho cả camera đang chạy.',
     true)
ON CONFLICT (config_key) DO NOTHING;

UPDATE system_configurations AS c
SET display_order = v.ord
FROM (VALUES
    ('AI_AFTER_HOUR_START', 1),
    ('AI_AFTER_HOUR_END', 2),
    ('AI_NIGHT_ALLOWED_ACCESS_SOURCES', 3),
    ('AI_FACE_CONFIDENCE', 4),
    ('AI_LIVENESS_MODEL_THRESHOLD', 5),
    ('AI_LIVENESS_PENDING_MAX_SECONDS', 6),
    ('AI_FACE_MATCH_THRESHOLD', 7),
    ('AI_IDENTITY_GRACE_SECONDS', 8),
    ('AI_IDENTITY_HOLD_SECONDS', 9),
    ('AI_UNKNOWN_ALERT_COOLDOWN_SECONDS', 10),
    ('AI_UNAUTHORIZED_ALERT_COOLDOWN_SECONDS', 11),
    ('AI_SUSPICIOUS_MOTION_COOLDOWN_SECONDS', 12),
    ('AI_TAILGATING_COOLDOWN_SECONDS', 13)
) AS v(config_key, ord)
WHERE c.config_key = v.config_key
  AND c.config_group = 'AI_CONFIG';
