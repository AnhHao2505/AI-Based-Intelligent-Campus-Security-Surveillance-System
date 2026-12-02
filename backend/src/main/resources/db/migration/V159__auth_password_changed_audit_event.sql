-- ============================================================================
-- V159: nhật ký kiểm toán cho đổi mật khẩu khi đang đăng nhập (PUT /api/auth/change-password)
-- ============================================================================
-- audit_logs có FK (target_type, action) -> audit_event_types (V55), nên khai báo cặp mới trước khi ghi.
-- Module AUTH đã có quyền đọc cho ADMIN (V112), không thêm audit_module_roles.
INSERT INTO audit_event_types (target_type, action, module, description) VALUES
    ('AUTH', 'PASSWORD_CHANGED', 'AUTH', 'Đổi mật khẩu')
ON CONFLICT (target_type, action) DO NOTHING;
