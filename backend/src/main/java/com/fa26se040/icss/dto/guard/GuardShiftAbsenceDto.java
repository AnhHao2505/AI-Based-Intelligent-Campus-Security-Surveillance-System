package com.fa26se040.icss.dto.guard;

import com.fa26se040.icss.enums.ShiftStatus;
import com.fa26se040.icss.enums.ShiftType;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.util.UUID;

/**
 * V154 (L4): một ca VẮNG MẶT trên tab "Xử Lý Vắng Mặt" của FM. Giờ trả về là giờ Việt Nam.
 * {@code canConfirm = false} thì {@code blockReason} là SHIFT_ENDED (ca đã kết thúc) hoặc ACCOUNT_INACTIVE
 * (tài khoản bảo vệ bị khoá / đã xoá).
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class GuardShiftAbsenceDto {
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
    /** Giờ kết thúc ca; ca qua đêm thuộc ngày hôm sau. */
    private LocalDateTime shiftEndAt;
    private UUID buildingId;
    private String buildingName;
    /** "Ghi vắng lúc" = giờ bắt đầu ca + GUARD_SHIFT_CHECK_IN_WINDOW_MINUTES. */
    private LocalDateTime markedAbsentAt;
    private ShiftStatus status;
    private boolean canConfirm;
    private String blockReason;
}
