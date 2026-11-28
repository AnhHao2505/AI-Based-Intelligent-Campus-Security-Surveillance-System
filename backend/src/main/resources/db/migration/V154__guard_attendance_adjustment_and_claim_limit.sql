-- ============================================================================
-- V154: Điều chỉnh vắng mặt ca trực bởi FM, job tự đánh vắng mặt, giới hạn số sự cố một bảo vệ giữ cùng lúc
-- ============================================================================
-- Chỉ thêm, không xoá:
-- 1. guard_shifts: 4 cột lưu lần FM chuyển ca ABSENT -> CHECKED_IN (người, thời điểm, lý do, ghi chú xác minh).
--    Lý do là mã cố định trong code (AttendanceAdjustReason), không có CHECK để thêm mã không cần migration.
-- 2. system_configurations: chu kỳ job tự đánh vắng mặt (GUARD_SHIFT_ABSENT_SCAN_MINUTES) và số sự cố CLAIMED
--    tối đa một bảo vệ giữ cùng lúc (INCIDENT_CLAIM_MAX_CONCURRENT). Cùng nhóm SECURITY, display_order 74–75
--    nối tiếp V143_1 (72–73).
-- 3. audit_event_types: ('GUARD_SHIFT', 'CONFIRM_PRESENCE'), vì audit_logs có FK (target_type, action) tới bảng này.
-- 4. chk_notifications_type: thêm SHIFT_PRESENCE_CONFIRMED (giữ đủ 29 loại của V151).

-- 1. Cột điều chỉnh vắng mặt
ALTER TABLE guard_shifts
    ADD COLUMN IF NOT EXISTS attendance_adjusted_by UUID NULL,
    ADD COLUMN IF NOT EXISTS attendance_adjusted_at TIMESTAMPTZ NULL,
    ADD COLUMN IF NOT EXISTS attendance_adjust_reason VARCHAR(30) NULL,
    ADD COLUMN IF NOT EXISTS attendance_adjust_note TEXT NULL;

ALTER TABLE guard_shifts
    DROP CONSTRAINT IF EXISTS fk_guard_shifts_attendance_adjusted_by,
    ADD CONSTRAINT fk_guard_shifts_attendance_adjusted_by
        FOREIGN KEY (attendance_adjusted_by) REFERENCES users (id) ON DELETE SET NULL;

-- 2. Tham số cấu hình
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
) VALUES
    ('GUARD_SHIFT_ABSENT_SCAN_MINUTES', '1', 'INTEGER', 1, 5, 'phút', 'SECURITY', 74,
     '[Ca trực bảo vệ] Chu kỳ job tự động ghi nhận vắng mặt (phút)', true,
     'Cứ mỗi N phút, hệ thống chuyển ca chưa nhận đã quá giờ bắt đầu + khung nhận ca sang VẮNG MẶT, kể cả khi không ai mở lịch trực.'),
    ('INCIDENT_CLAIM_MAX_CONCURRENT', '1', 'INTEGER', 1, 5, 'sự cố', 'SECURITY', 75,
     '[Sự cố an ninh] Số sự cố tối đa một bảo vệ được giữ (đã tiếp nhận, chưa xử lý xong) cùng lúc', true,
     'Bảo vệ đang giữ đủ số sự cố này sẽ không nhận được sự cố mới và không được mời ở bước 1 cho đến khi xử lý xong một sự cố.')
ON CONFLICT (config_key) DO NOTHING;

-- 3. Loại sự kiện kiểm toán
INSERT INTO audit_event_types (target_type, action, module, description) VALUES
    ('GUARD_SHIFT', 'CONFIRM_PRESENCE', 'GUARD', 'Xác nhận bảo vệ có mặt (điều chỉnh ca vắng mặt sang đang trực)')
ON CONFLICT (target_type, action) DO NOTHING;

-- 4. Loại thông báo
ALTER TABLE notifications
    DROP CONSTRAINT IF EXISTS chk_notifications_type,
    ADD CONSTRAINT chk_notifications_type CHECK (type IN (
        'REQUEST_APPROVED',
        'REQUEST_REJECTED',
        'EXPIRING_SOON',
        'ACCESS_DENIED',
        'ADDED_TO_GROUP',
        'NEW_REQUEST_PENDING',
        'REQUEST_CANCELLED',
        'PENDING_OVERDUE',
        'EVENT_MODE_LIMIT_CHANGED',
        'EVENT_MODE_CHANGED',
        'EVENT_MODE_EXPIRING',
        'EVENT_MODE_SCHEDULED',
        'EVENT_MODE_SCHEDULE_STARTING',
        'EVENT_MODE_SCHEDULE_FAILED',
        'AREA_TYPE_CHANGED',
        'REQUEST_SYSTEM_CANCELLED',
        'GUEST_VISIT_PENDING',
        'GUEST_VISIT_APPROVED',
        'GUEST_VISIT_REJECTED',
        'GUEST_VISIT_REVOKED',
        'GUEST_VISIT_EXPIRED',
        'GUEST_PHOTO_REQUIRED',
        'ACCESS_PERMISSION_REVOKED',
        'GUEST_VISIT_CANCELLED_BY_SYSTEM',
        'REQUEST_FINISHED',
        'INCIDENT_ESCALATED',
        'INCIDENT_ESCALATION_NO_FM',
        'ACCOUNT_LOCKED',
        'CAMERA_OFFLINE',
        'SHIFT_PRESENCE_CONFIRMED'
    ));
