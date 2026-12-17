-- ============================================================================
-- V195: 1) Ngưỡng chống giả mạo khuôn mặt (liveness) cấu hình được trên màn hình admin.
--          Mặc định 0.30, cho chỉnh trong 0.30–0.40. Điểm "người thật" của mô hình dưới ngưỡng này mới bị coi là ảnh in
--          (trước đây cố định 0.50 trong ai-service/.env nên mặt thật điểm 0.47 bị khoá nhầm thành ảnh in).
--       2) Đổi nhãn "bám đuôi" còn sót trong mô tả cấu hình sang "Trà trộn" (khớp tên sự cố TAILGATING trên giao diện).
-- ============================================================================

INSERT INTO system_configurations (config_key, config_value, data_type, min_value, max_value, unit, config_group, display_order, description, tooltip, editable)
VALUES
    ('AI_LIVENESS_MODEL_THRESHOLD', '0.30', 'DECIMAL', 0.30, 0.40, NULL, 'AI_CONFIG', 16,
     'Ngưỡng nhận diện ảnh in giả mạo khuôn mặt',
     'Điểm "người thật" tối thiểu để một khuôn mặt không bị coi là ảnh in. Giảm xuống: ít khoá nhầm mặt thật (người quay mặt, chuyển động, ánh sáng yếu) nhưng ảnh in dễ lọt hơn. Tăng lên: bắt ảnh in chặt hơn nhưng dễ báo nhầm "Giả mạo khuôn mặt" cho người thật. Áp dụng ngay cho cả camera đang chạy.',
     true)
ON CONFLICT (config_key) DO NOTHING;

UPDATE system_configurations
SET description = 'Sự cố trà trộn: giãn cách tối thiểu giữa hai lần cảnh báo (giây)',
    tooltip = 'Khoảng thời gian tối thiểu giữa hai lần AI phát sự cố "Trà trộn" (TAILGATING) trên cùng một camera.'
WHERE config_key = 'AI_TAILGATING_COOLDOWN_SECONDS';
