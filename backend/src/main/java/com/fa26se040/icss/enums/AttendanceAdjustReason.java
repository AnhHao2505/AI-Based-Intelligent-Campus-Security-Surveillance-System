package com.fa26se040.icss.enums;

/**
 * V154 (A-2): lý do FM chuyển ca VẮNG MẶT sang ĐANG TRỰC. Danh mục cố định trong code theo quyết định đã chốt
 * (ngoại lệ của quy ước "danh mục nằm trong DB"); lưu tên enum ở guard_shifts.attendance_adjust_reason.
 */
public enum AttendanceAdjustReason {
    LATE_EXCUSED("Đến muộn có lý do chính đáng"),
    FORGOT_CHECKIN("Đã có mặt nhưng quên nhận ca"),
    APP_ERROR("Lỗi ứng dụng / mạng, không nhận ca được"),
    OTHER("Khác");

    private final String label;

    AttendanceAdjustReason(String label) {
        this.label = label;
    }

    /** Nhãn tiếng Việt hiển thị trên màn FM, thông báo và nhật ký kiểm toán. */
    public String label() {
        return label;
    }
}
