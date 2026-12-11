-- ============================================================================
-- V174: Công tắc bật/tắt phát hiện "chuyển động lạ" (SUSPICIOUS_MOVING_OBJECT) của AI
--   Có chuyển động trong ROI mà không thấy người -> AI cảnh báo chuyển động lạ. Ở nơi có nhiều vật chuyển động
--   (rèm, cây, màn hình, vật nuôi...) admin có thể bật/tắt loại cảnh báo này. Mặc định TẮT.
--   Đồng bộ xuống AI như các khoá AI runtime khác (SystemConfigService.AI_RUNTIME_KEYS, khoá
--   "suspicious_motion_enabled"). Nhóm AI_CONFIG, display_order 16 (sau V167; V169-V173 là AI Profile G4).
-- ============================================================================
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
) VALUES (
    'AI_SUSPICIOUS_MOTION_ENABLED',
    'false',
    'BOOLEAN',
    NULL,
    NULL,
    NULL,
    'AI_CONFIG',
    16,
    'Phát hiện chuyển động lạ trong vùng giám sát',
    true,
    'Bật: có chuyển động trong vùng giám sát mà không thấy người thì AI tạo cảnh báo chuyển động lạ. Tắt: bỏ qua loại cảnh báo này (nhận diện người và khuôn mặt vẫn hoạt động bình thường).'
)
ON CONFLICT (config_key) DO NOTHING;
