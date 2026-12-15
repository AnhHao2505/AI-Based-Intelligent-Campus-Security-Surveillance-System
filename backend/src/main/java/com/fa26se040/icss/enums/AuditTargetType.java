package com.fa26se040.icss.enums;

public enum AuditTargetType {
    AREA,
    AREA_EVENT_MODE,
    AREA_ASSIGNMENT,
    USER_ACCESS_LEVEL,
    AREA_ACCESS_RULES,
    LEVEL_PRESET,
    ACCESS_REQUEST,
    REASON_CATALOG,
    AREA_EVENT_SCHEDULE,
    // Khách G-A (BR-GV-30, V60)
    GUEST_VISIT,
    GUEST,
    // Xem ảnh qua /api/media (V81): ảnh khuôn mặt người dùng, ảnh bằng chứng sự cố
    FACE_PROFILE,
    SECURITY_EVIDENCE,
    // Phân phối sự cố (V90): luật severity, chính sách dispatch theo mức, danh mục vị trí trực
    INCIDENT_SEVERITY_RULE,
    INCIDENT_DISPATCH_POLICY,
    // V155: danh mục vị trí trực đã bỏ; chỉ giữ giá trị để đọc nhật ký cũ (audit_event_types vẫn còn dòng này)
    DUTY_POST_TYPE,
    // PR-AUDIT (V112): tài khoản, lô import, đăng ký khuôn mặt, đăng nhập / đặt lại mật khẩu, cấu hình hệ thống
    USER_ACCOUNT,
    USER_IMPORT_BATCH,
    FACE_REGISTRATION,
    AUTH,
    SYSTEM_CONFIG,
    // V142: camera & stream lifecycle
    CAMERA,
    // V144: đội bảo vệ, điều động tăng cường, ca trực và đơn đổi ca / nghỉ phép
    GUARD_TEAM,
    GUARD_TEAM_DISPATCH,
    GUARD_SHIFT,
    GUARD_SHIFT_REQUEST,
    // V149: sự cố an ninh (thao tác tiếp nhận, từ chối lời mời, xử lý đóng)
    SECURITY_INCIDENT,
    // V162: tin MQTT sự cố lỗi (dead-letter): ADMIN đánh dấu đã xem, tác vụ dọn dẹp xoá tin quá hạn
    INCIDENT_DEAD_LETTER,
    // V172 (G4 P1): AI Profile có version (kích hoạt, rollback, camera áp dụng thất bại)
    AI_PROFILE,
    // V180: nghi ngờ người nấp sau người có quyền (đã bỏ từ V194; chỉ giữ giá trị để đọc nhật ký audit cũ)
    @Deprecated
    SURVEILLANCE_SUSPICION,
    // V182 (G4 P2+P3): model AI tải lên (tải lên, kiểm tra đạt / bị từ chối, xoá)
    AI_MODEL
}
