package com.fa26se040.icss.dto.guard;

import com.fa26se040.icss.enums.AttendanceAdjustReason;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.time.LocalDateTime;

/**
 * V154 (L4): FM xác nhận bảo vệ có mặt, chuyển ca VẮNG MẶT sang ĐANG TRỰC.
 * Kiểm tra (giờ có mặt trong [giờ bắt đầu ca, hiện tại], lý do, ghi chú ≥ 10 ký tự, đã xác minh) nằm ở
 * GuardScheduleService để trả câu báo riêng cho từng trường hợp.
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class ConfirmPresenceRequest {

    /** Giờ có mặt thực tế (giờ Việt Nam), dùng làm giờ nhận ca. Ca qua đêm: có thể thuộc ngày hôm sau. */
    private LocalDateTime arrivalAt;

    private AttendanceAdjustReason reason;

    /** Ghi chú xác minh, tối thiểu 10 ký tự sau khi bỏ khoảng trắng hai đầu. */
    private String note;

    /** FM đã xác minh bảo vệ đang có mặt tại toà được phân công; phải là true. */
    private Boolean verified;
}
