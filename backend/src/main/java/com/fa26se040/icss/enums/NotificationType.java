package com.fa26se040.icss.enums;

public enum NotificationType {
    REQUEST_APPROVED,
    REQUEST_REJECTED,
    // Nghĩa thực là "sắp BẮT ĐẦU" (nhắc đơn APPROVED sắp tới giờ vào khu vực). Giữ tên cũ vì dữ liệu notifications
    // và CHECK constraint đã dùng giá trị này.
    EXPIRING_SOON,
    ACCESS_DENIED,
    ADDED_TO_GROUP,
    NEW_REQUEST_PENDING,
    REQUEST_CANCELLED,
    PENDING_OVERDUE,
    // V115 (EV-N1): không còn gửi (bỏ trần giờ / ngân sách); giữ giá trị vì dữ liệu cũ và CHECK constraint đang dùng
    EVENT_MODE_LIMIT_CHANGED,
    EVENT_MODE_CHANGED,
    EVENT_MODE_EXPIRING,
    EVENT_MODE_SCHEDULED,
    EVENT_MODE_SCHEDULE_STARTING,
    EVENT_MODE_SCHEDULE_FAILED,
    // Step 5b (BR-TC-10, BR-TC-16) — khung A1, CHECK constraint sẽ bổ sung ở migration V56
    AREA_TYPE_CHANGED,
    REQUEST_SYSTEM_CANCELLED,
    // Khách G-A (BR-GV-33, V60)
    GUEST_VISIT_PENDING,
    GUEST_VISIT_APPROVED,
    GUEST_VISIT_REJECTED,
    GUEST_VISIT_REVOKED,
    GUEST_VISIT_EXPIRED,
    GUEST_PHOTO_REQUIRED,
    // Step 6 follow-up (H1, H2, V63): vô hiệu hoá khu vực
    ACCESS_PERMISSION_REVOKED,
    GUEST_VISIT_CANCELLED_BY_SYSTEM,
    // B-03 (BR-RQ-46, V70): FM chuyển đơn đã duyệt sang Hoàn thành
    REQUEST_FINISHED,
    // BR-IE-04 (V80): sự cố quá hạn chưa bảo vệ nào tiếp nhận -> báo FM
    INCIDENT_ESCALATED,
    // S5 (V84): ADMIN nhận khi sự cố cần leo thang mà không có Quản lý CSVC nào đang hoạt động
    INCIDENT_ESCALATION_NO_FM,
    // PR-AU (V111): ADMIN nhận khi một tài khoản có thật bị khoá đăng nhập tạm thời do sai mật khẩu nhiều lần
    ACCOUNT_LOCKED,
    // V151: camera đang ONLINE bị mất kết nối đột ngột quá NOTIFICATION_CAMERA_OFFLINE_SECONDS giây
    CAMERA_OFFLINE,
    // V154: bảo vệ nhận khi FM xác nhận có mặt, chuyển ca VẮNG MẶT sang ĐANG TRỰC
    SHIFT_PRESENCE_CONFIRMED,
    // V172 (G4 P1): FM nhận khi ADMIN kích hoạt / rollback AI Profile; ADMIN nhận khi camera áp dụng thất bại
    AI_PROFILE_ACTIVATED,
    AI_PROFILE_APPLY_FAILED
}
