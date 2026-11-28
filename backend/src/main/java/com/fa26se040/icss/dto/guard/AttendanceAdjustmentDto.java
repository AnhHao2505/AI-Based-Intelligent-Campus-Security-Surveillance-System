package com.fa26se040.icss.dto.guard;

import com.fa26se040.icss.enums.AttendanceAdjustReason;
import com.fa26se040.icss.enums.ShiftStatus;
import com.fa26se040.icss.enums.ShiftType;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.OffsetDateTime;
import java.util.UUID;

/** V154 (L4): một lần FM chuyển ca VẮNG MẶT sang ĐANG TRỰC, đọc từ 4 cột attendance_adjust_* của guard_shifts. */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class AttendanceAdjustmentDto {
    private UUID shiftId;
    private UUID guardId;
    private String guardName;
    private String guardCode;
    private UUID teamId;
    private String teamName;
    private LocalDate shiftDate;
    private ShiftType shiftType;
    private LocalTime startTime;
    private LocalTime endTime;
    private UUID buildingId;
    private String buildingName;
    /** Giờ có mặt thực tế (= giờ nhận ca), giờ Việt Nam. */
    private LocalDateTime arrivalAt;
    /** Số phút muộn so với giờ bắt đầu ca. */
    private Long lateMinutes;
    private AttendanceAdjustReason reason;
    private String reasonLabel;
    private String note;
    private UUID adjustedById;
    private String adjustedByName;
    private OffsetDateTime adjustedAt;
    /** Trạng thái hiện tại của ca (ĐANG TRỰC hoặc đã HOÀN THÀNH sau khi bảo vệ trả ca). */
    private ShiftStatus currentStatus;
}
