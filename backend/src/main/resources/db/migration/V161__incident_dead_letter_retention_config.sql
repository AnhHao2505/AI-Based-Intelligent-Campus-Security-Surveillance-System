-- ============================================================================
-- V161: Cấu hình thời hạn lưu tin MQTT sự cố lỗi (dead-letter, V157) đã được ADMIN xem
--   Tác vụ dọn dẹp hằng ngày chỉ xóa bản ghi REVIEWED quá hạn (tính từ reviewed_at, thiếu thì received_at);
--   bản ghi NEW (chưa ai xem) không bao giờ bị xóa. Nhóm SECURITY, display_order 76–77 đã dùng (V156, V158).
--   V160 để trống: nhánh feat/jwt-revoke-on-password-change đang giữ số này.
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
    'INCIDENT_DEAD_LETTER_RETENTION_DAYS',
    '30',
    'INTEGER',
    7,
    365,
    'ngày',
    'SECURITY',
    78,
    'Thời gian lưu trữ tin MQTT sự cố lỗi đã xem',
    true,
    'Tin MQTT sự cố lỗi đã được quản trị viên đánh dấu đã xem quá số ngày này (tính từ lúc xem) sẽ được tác vụ dọn dẹp hằng ngày tự động xóa. Tin chưa xem không bao giờ bị xóa.'
)
ON CONFLICT (config_key) DO NOTHING;
