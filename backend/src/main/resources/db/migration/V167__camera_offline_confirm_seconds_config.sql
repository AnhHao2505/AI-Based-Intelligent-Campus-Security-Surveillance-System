-- ============================================================================
-- V167: Cấu hình thời gian xác nhận camera mất kết nối trước khi đổi trạng thái hiển thị
--   Job đồng bộ trạng thái camera (CameraService.syncLiveOperationalStatuses, chế độ Cloud-Edge) chỉ chuyển
--   ONLINE -> OFFLINE khi heartbeat của edge báo camera mất kết nối liên tục đủ số giây này, tránh trạng thái
--   nhảy ONLINE/OFFLINE khi nguồn video chập chờn vài giây. Nhóm AI_CONFIG (AI & Camera), display_order 15
--   ngay sau 14 tham số của nhóm đã xếp ở V165.
--   V166 đã được dùng trên main (V166__delete_merged_duplicate_incidents.sql).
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
    'CAMERA_OFFLINE_CONFIRM_SECONDS',
    '20',
    'INTEGER',
    5,
    120,
    'giây',
    'AI_CONFIG',
    15,
    'Thời gian xác nhận camera mất kết nối trước khi chuyển Ngoại tuyến',
    true,
    'Camera đang trực tuyến chỉ được chuyển sang ngoại tuyến khi thiết bị biên báo mất kết nối liên tục đạt số giây này. Mất tín hiệu ngắn hơn ngưỡng sẽ không làm đổi trạng thái hiển thị.'
)
ON CONFLICT (config_key) DO NOTHING;
