-- ============================================================================
-- V162: nhật ký kiểm toán cho tin MQTT sự cố lỗi (dead-letter, V157)
-- ============================================================================
-- audit_logs có FK (target_type, action) -> audit_event_types (V55), nên khai báo cặp mới trước khi ghi.
--   REVIEW: ADMIN đánh dấu một tin đã xem (PATCH /api/incident-dead-letters/{id}/review)
--   PURGE : tác vụ dọn dẹp hằng ngày xoá các tin đã xem quá thời hạn lưu (V161), một bản ghi tổng mỗi lần chạy có xoá
-- Module SECURITY chỉ ADMIN đọc được (V81_1), cùng đối tượng được xem danh sách dead-letter, nên không thêm audit_module_roles.
INSERT INTO audit_event_types (target_type, action, module, description) VALUES
    ('INCIDENT_DEAD_LETTER', 'REVIEW', 'SECURITY', 'Đánh dấu đã xem tin MQTT sự cố lỗi'),
    ('INCIDENT_DEAD_LETTER', 'PURGE', 'SECURITY', 'Dọn tin MQTT sự cố lỗi đã xem quá thời hạn lưu')
ON CONFLICT (target_type, action) DO NOTHING;
