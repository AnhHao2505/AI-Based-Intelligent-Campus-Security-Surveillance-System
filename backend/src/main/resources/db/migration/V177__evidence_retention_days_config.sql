-- ============================================================================
-- V177 (G1): thời hạn lưu video bằng chứng sự cố đã đóng (EVIDENCE_RETENTION_DAYS)
--   Job dọn video (RecordingRetentionService): video gắn sự cố RESOLVED_VERIFIED / RESOLVED_DISMISSED bị xoá khi quá số
--   ngày này tính từ resolved_at; video gắn sự cố NEW / CLAIMED không bao giờ bị xoá tự động.
--   RECORDING_RETENTION_HOURS (V126) chỉ áp cho video không gắn sự cố.
--   Chỉ Backend đọc (mỗi lượt chạy), không gửi xuống AI. Nhóm AI_CONFIG, display_order 18 (sau AI_SUSPICIOUS_MOTION_ENABLED = 17).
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
    'EVIDENCE_RETENTION_DAYS',
    '30',
    'INTEGER',
    1,
    365,
    'ngày',
    'AI_CONFIG',
    18,
    'Thời gian lưu video bằng chứng sự cố đã đóng',
    true,
    'Video bằng chứng của sự cố đã xử lý xong (đã xác nhận hoặc đã bỏ qua) được giữ số ngày này kể từ lúc đóng sự cố, sau đó hệ thống tự xoá. Video của sự cố chưa đóng (mới hoặc đang xử lý) không bao giờ bị xoá tự động. Tăng: giữ bằng chứng lâu hơn, tốn dung lượng lưu trữ hơn. Giảm: tiết kiệm dung lượng, nhưng không còn video để xem lại sớm hơn.'
)
ON CONFLICT (config_key) DO NOTHING;
