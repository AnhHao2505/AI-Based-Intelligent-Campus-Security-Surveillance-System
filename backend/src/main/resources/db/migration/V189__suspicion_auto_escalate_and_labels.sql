-- V189: Thiết kế lại "Nghi ngờ người ẩn nấp sau người khác":
-- 1) Bỏ luồng hết hạn (EXPIRED); sau thời gian chờ sẽ tự nâng thành sự cố (hoặc đóng hệ thống nếu camera công cộng/ngừng).
-- 2) Cập nhật mô tả cấu hình và audit event sang tên gọi mới "Nghi ngờ người ẩn nấp sau người khác".

UPDATE system_configurations
SET description = 'Thời gian chờ xác minh trước khi tự nâng nghi ngờ người ẩn nấp sau người khác thành sự cố (phút)',
    tooltip = 'Nếu bảo vệ không nâng cấp hoặc bác bỏ trong khoảng thời gian này, hệ thống sẽ tự động nâng nghi ngờ thành sự cố an ninh thật để không bỏ lọt. Áp dụng động ngay cho cả nghi ngờ mới và đang chờ.'
WHERE config_key = 'SUSPICION_TTL_MINUTES';

UPDATE audit_event_types
SET description = 'Nâng nghi ngờ người ẩn nấp sau người khác thành sự cố'
WHERE target_type = 'SURVEILLANCE_SUSPICION' AND action = 'ESCALATE';

UPDATE audit_event_types
SET description = 'Bỏ qua nghi ngờ người ẩn nấp sau người khác'
WHERE target_type = 'SURVEILLANCE_SUSPICION' AND action = 'DISMISS';

UPDATE surveillance_suspicions
SET status = 'DISMISSED',
    dismiss_reason = COALESCE(NULLIF(BTRIM(dismiss_reason), ''), 'Hết hạn chờ theo phiên bản trước khi bật tự nâng sự cố'),
    handled_at = COALESCE(handled_at, expires_at)
WHERE status = 'EXPIRED';
