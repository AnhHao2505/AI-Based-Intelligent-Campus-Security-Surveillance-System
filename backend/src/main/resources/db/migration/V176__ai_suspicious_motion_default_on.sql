-- ============================================================================
-- V176 (G1): sửa V174
--   1. AI_SUSPICIOUS_MOTION_ENABLED mặc định BẬT. Chỉ đổi khi chưa ai chỉnh tay (updated_by IS NULL): admin đã tắt / bật
--      trên màn Cấu hình hệ thống thì giữ nguyên lựa chọn đó.
--   2. display_order của khoá này trùng 16 với AI_PROFILE_APPLY_TIMEOUT_SECONDS (V173) -> đặt 17.
-- ============================================================================
UPDATE system_configurations
SET config_value = 'true'
WHERE config_key = 'AI_SUSPICIOUS_MOTION_ENABLED'
  AND updated_by IS NULL;

UPDATE system_configurations
SET display_order = 17
WHERE config_key = 'AI_SUSPICIOUS_MOTION_ENABLED';
