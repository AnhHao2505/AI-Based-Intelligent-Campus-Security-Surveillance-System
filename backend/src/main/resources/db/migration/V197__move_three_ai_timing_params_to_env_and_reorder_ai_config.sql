-- ============================================================================
-- V197: Cấu hình AI (tab AI_CONFIG)
--   1) Gỡ 3 tham số khỏi màn hình quản trị, chuyển sang .env / config.py của ai-service:
--        AI_UNKNOWN_MARKER_SECONDS            -> UNKNOWN_MARKER_SECONDS (mặc định 3)
--        AI_SUSPICIOUS_MOTION_MIN_DURATION    -> SUSPICIOUS_MOTION_MIN_DURATION (mặc định 0.5)
--        AI_SUSPICIOUS_MOTION_CONFIRM_SECONDS -> SUSPICIOUS_MOTION_CONFIRM_SECONDS (mặc định 1.0)
--      Backend không còn gửi 3 khoá này xuống AI; AI dùng giá trị trong .env.
--   2) Xếp "Độ nhạy phát hiện giả mạo khuôn mặt" ngay sau "Độ nhạy phát hiện khuôn mặt" và đánh lại thứ tự liên tục.
-- ============================================================================

DELETE FROM system_configurations
WHERE config_key IN ('AI_UNKNOWN_MARKER_SECONDS', 'AI_SUSPICIOUS_MOTION_MIN_DURATION', 'AI_SUSPICIOUS_MOTION_CONFIRM_SECONDS');

UPDATE system_configurations AS c
SET display_order = v.ord
FROM (VALUES
    ('AI_AFTER_HOUR_START', 1),
    ('AI_AFTER_HOUR_END', 2),
    ('AI_NIGHT_ALLOWED_ACCESS_SOURCES', 3),
    ('AI_FACE_CONFIDENCE', 4),
    ('AI_LIVENESS_MODEL_THRESHOLD', 5),
    ('AI_FACE_MATCH_THRESHOLD', 6),
    ('AI_IDENTITY_GRACE_SECONDS', 7),
    ('AI_IDENTITY_HOLD_SECONDS', 8),
    ('AI_UNKNOWN_ALERT_COOLDOWN_SECONDS', 9),
    ('AI_UNAUTHORIZED_ALERT_COOLDOWN_SECONDS', 10),
    ('AI_SUSPICIOUS_MOTION_COOLDOWN_SECONDS', 11),
    ('AI_TAILGATING_COOLDOWN_SECONDS', 12)
) AS v(config_key, ord)
WHERE c.config_key = v.config_key
  AND c.config_group = 'AI_CONFIG';
