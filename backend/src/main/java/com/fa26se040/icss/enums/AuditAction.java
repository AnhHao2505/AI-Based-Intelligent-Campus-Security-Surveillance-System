package com.fa26se040.icss.enums;

public enum AuditAction {
    CREATE,
    UPDATE,
    UPDATE_GEOMETRY,
    DELETE_GEOMETRY,
    DEACTIVATE,
    REACTIVATE,
    UPDATE_CAMERAS,
    ENABLE_EVENT_MODE,
    DISABLE_EVENT_MODE,
    EXTEND_EVENT_MODE,
    ASSIGN,
    UPDATE_VALIDITY,
    REVOKE,
    APPROVE,
    REJECT,
    CANCEL,
    FINISH,
    EXPIRE,
    FAIL,
    EXPIRE_EVENT_MODE,
    // Step 5b (BR-TC-02): ADMIN đổi loại khu vực
    CHANGE_TYPE,
    // Khách G-A (BR-GV-30, V60)
    COMPLETE,
    ATTACH_PHOTO,
    VIEW_PHOTO,
    DELETE_BIOMETRIC,
    ANONYMIZE,
    // Step 6 (BR-AD-07, V62): ADMIN khôi phục khu vực đã vô hiệu hoá
    RESTORE,
    // PR-AUDIT (V112)
    DELETE,
    IMPORT,
    REGISTER_FACE,
    LOGIN_SUCCESS,
    LOGIN_FAILED,
    ACCOUNT_LOCKED,
    PASSWORD_RESET_REQUESTED,
    PASSWORD_RESET_COMPLETED,
    // V159: người dùng đang đăng nhập tự đổi mật khẩu
    PASSWORD_CHANGED,
    // V142: camera stream lifecycle
    STOP_STREAM,
    // V144: điểm danh ca trực bảo vệ
    CHECK_IN,
    CHECK_OUT,
    MARK_ABSENT,
    // V154: FM xác nhận bảo vệ có mặt, chuyển ca VẮNG MẶT sang ĐANG TRỰC
    CONFIRM_PRESENCE,
    // V149: thao tác sự cố an ninh
    CLAIM,
    DECLINE,
    RESOLVE,
    // V162: dead-letter MQTT sự cố: đánh dấu đã xem / dọn tin quá hạn
    REVIEW,
    PURGE,
    // V172 (G4 P1): AI Profile
    ACTIVATE,
    ROLLBACK,
    APPLY_FAILED,
    // V180: nghi ngờ người nấp: nâng thành sự cố / bỏ qua
    ESCALATE,
    DISMISS,
    // V182 (G4 P2+P3): model AI (REJECT / DELETE dùng lại hằng có sẵn)
    UPLOAD,
    VALIDATE,
    // G2: bảo vệ xác nhận đã đến nơi xử lý sự cố (thủ công, kèm ảnh)
    CONFIRM_ON_SITE,
    // G2: camera nhận ra bảo vệ đang giữ sự cố đi vào khu (actor SYSTEM)
    ON_SITE_ARRIVED_CAMERA
}
