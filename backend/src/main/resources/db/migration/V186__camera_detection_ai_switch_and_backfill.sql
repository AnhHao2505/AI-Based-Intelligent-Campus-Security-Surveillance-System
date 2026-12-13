-- ============================================================================
-- V186: Công tắc tổng "Chạy AI" + mỗi camera luôn có đúng một dòng cài đặt phát hiện
--   - ai_enabled: tắt -> AI của camera nghỉ ở mọi khung giờ (luồng xem / ghi hình vẫn chạy). Mặc định bật.
--   - Tắt "Chạy AI" thì được phép tắt cả ban ngày lẫn ban đêm; bật thì vẫn phải bật ít nhất một khung.
--   - Camera tạo sau V178 chưa có dòng cài đặt: tạo bù theo đúng preset lúc tạo camera
--     (CameraDetectionSettingsService.defaultsFor: camera công cộng / hành lang tắt ban ngày, còn lại chạy 24/7).
--   Từ V186, AI không còn tự suy lịch chạy / miễn cảnh báo từ loại camera hay cấp khu vực.
-- ============================================================================
ALTER TABLE camera_detection_settings
    ADD COLUMN ai_enabled BOOLEAN NOT NULL DEFAULT true;

ALTER TABLE camera_detection_settings
    DROP CONSTRAINT chk_camera_detection_any_period;

ALTER TABLE camera_detection_settings
    ADD CONSTRAINT chk_camera_detection_any_period CHECK (NOT ai_enabled OR day_enabled OR night_enabled);

INSERT INTO camera_detection_settings (camera_id, day_enabled)
SELECT c.id,
       NOT (c.camera_type IN ('PUBLIC_AREA', 'CORRIDOR')
            OR (a.id IS NOT NULL AND (a.area_level = 'PUBLIC' OR a.area_access_level <= 1)))
FROM cameras c
LEFT JOIN areas a ON a.id = c.area_id
WHERE c.deleted_at IS NULL
  AND NOT EXISTS (SELECT 1 FROM camera_detection_settings s WHERE s.camera_id = c.id);
