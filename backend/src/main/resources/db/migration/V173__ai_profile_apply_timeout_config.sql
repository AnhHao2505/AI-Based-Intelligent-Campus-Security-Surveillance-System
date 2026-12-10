-- ============================================================================
-- V173 (G4 P1): thời gian chờ edge xác nhận đã áp dụng AI Profile mới
--   Quá số giây này kể từ lúc kích hoạt (hoặc gửi lại cấu hình) mà camera đang trực tuyến vẫn chạy version cũ
--   -> trạng thái FAILED, job báo ADMIN một lần cho mỗi version. Nhóm AI_CONFIG, display_order 16 (sau V167).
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
    'AI_PROFILE_APPLY_TIMEOUT_SECONDS',
    '30',
    'INTEGER',
    10,
    300,
    'giây',
    'AI_CONFIG',
    16,
    'Thời gian chờ camera áp dụng AI Profile mới',
    true,
    'Sau khi kích hoạt version AI Profile mới, camera đang trực tuyến phải xác nhận đã chạy version đó trong số giây này. Quá thời gian vẫn chạy version cũ thì camera bị đánh dấu áp dụng thất bại và ADMIN nhận một thông báo.'
)
ON CONFLICT (config_key) DO NOTHING;
