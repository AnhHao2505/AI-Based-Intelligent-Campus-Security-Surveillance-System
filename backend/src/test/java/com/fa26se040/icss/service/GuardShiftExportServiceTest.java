package com.fa26se040.icss.service;

import com.fa26se040.icss.entity.GuardShift;
import com.fa26se040.icss.entity.GuardShiftRequest;
import com.fa26se040.icss.entity.GuardTeam;
import com.fa26se040.icss.entity.User;
import com.fa26se040.icss.enums.GuardShiftRequestStatus;
import com.fa26se040.icss.enums.GuardShiftRequestType;
import com.fa26se040.icss.enums.Role;
import com.fa26se040.icss.enums.ShiftStatus;
import com.fa26se040.icss.enums.ShiftType;
import com.fa26se040.icss.repository.GuardShiftRepository;
import com.fa26se040.icss.repository.GuardShiftRequestRepository;
import com.fa26se040.icss.repository.GuardTeamRepository;
import com.fa26se040.icss.repository.UserRepository;
import org.apache.poi.ss.usermodel.CellType;
import org.apache.poi.ss.usermodel.FormulaEvaluator;
import org.apache.poi.ss.usermodel.Row;
import org.apache.poi.ss.usermodel.Sheet;
import org.apache.poi.ss.usermodel.Workbook;
import org.apache.poi.ss.usermodel.WorkbookFactory;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.time.LocalDate;
import java.time.LocalTime;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class GuardShiftExportServiceTest {

    @Mock
    private GuardShiftRepository guardShiftRepository;

    @Mock
    private GuardShiftRequestRepository guardShiftRequestRepository;

    @Mock
    private UserRepository userRepository;

    @Mock
    private GuardTeamRepository guardTeamRepository;

    @InjectMocks
    private GuardShiftExportService guardShiftExportService;

    private User guard1;
    private GuardTeam team1;

    @BeforeEach
    void setUp() {
        team1 = GuardTeam.builder()
                .id(UUID.randomUUID())
                .teamName("Đội 1 (Ca Sáng)")
                .description("Phụ trách Tòa Alpha")
                .isActive(true)
                .build();

        guard1 = User.builder()
                .id(UUID.randomUUID())
                .fullName("Trần Quốc Bảo")
                .userCode("GU002")
                .email("bao.tran@campus.fa26.edu.vn")
                .role(Role.GUARD)
                .team(team1)
                .isActive(true)
                .build();
    }

    @Test
    @DisplayName("Xuất 2 sheet: Tổng Hợp Ca Trực (đếm ca) và Chi Tiết Ca Trực (cột Tòa Nhà)")
    void testExportMonthlyTimesheet_Success() throws IOException {
        // Arrange
        LocalDate date1 = LocalDate.of(2026, 9, 10);
        LocalDate date2 = LocalDate.of(2026, 9, 15);
        LocalDate date3 = LocalDate.of(2026, 9, 20);
        LocalDate date4 = LocalDate.of(2026, 9, 25);

        GuardShift morningShift = GuardShift.builder()
                .id(UUID.randomUUID())
                .guard(guard1)
                .shiftDate(date1)
                .shiftType(ShiftType.SHIFT_MORNING)
                .startTime(LocalTime.of(6, 0))
                .endTime(LocalTime.of(14, 0))
                .status(ShiftStatus.COMPLETED)
                .build();

        GuardShift nightShift = GuardShift.builder()
                .id(UUID.randomUUID())
                .guard(guard1)
                .shiftDate(date2)
                .shiftType(ShiftType.SHIFT_NIGHT)
                .startTime(LocalTime.of(22, 0))
                .endTime(LocalTime.of(6, 0))
                .status(ShiftStatus.COMPLETED)
                .build();

        GuardShift otShift = GuardShift.builder()
                .id(UUID.randomUUID())
                .guard(guard1)
                .shiftDate(date3)
                .shiftType(ShiftType.SHIFT_AFTERNOON)
                .startTime(LocalTime.of(14, 0))
                .endTime(LocalTime.of(22, 0))
                .isOvertime(true)
                .status(ShiftStatus.COMPLETED)
                .build();

        GuardShift substituteShift = GuardShift.builder()
                .id(UUID.randomUUID())
                .guard(guard1)
                .shiftDate(date4)
                .shiftType(ShiftType.SHIFT_MORNING)
                .startTime(LocalTime.of(6, 0))
                .endTime(LocalTime.of(14, 0))
                .notes("Trực thay do Nguyễn Văn An nghỉ phép")
                .status(ShiftStatus.COMPLETED)
                .build();

        List<GuardShift> shifts = List.of(morningShift, nightShift, otShift, substituteShift);
        GuardShiftRequest leaveReq = GuardShiftRequest.builder()
                .id(UUID.randomUUID())
                .requestType(GuardShiftRequestType.LEAVE_REQUEST)
                .status(GuardShiftRequestStatus.APPROVED)
                .requester(guard1)
                .build();

        when(userRepository.findActiveUsersByRole(Role.GUARD)).thenReturn(List.of(guard1));
        when(guardShiftRepository.findByShiftDateBetween(any(), any())).thenReturn(shifts);
        when(guardShiftRequestRepository.findRequests(any(), any(), any(), any())).thenReturn(List.of(leaveReq));

        // Act
        byte[] excelBytes = guardShiftExportService.exportMonthlyTimesheet(2026, 9, null);

        // Assert
        assertNotNull(excelBytes);
        assertTrue(excelBytes.length > 0);

        try (Workbook workbook = WorkbookFactory.create(new ByteArrayInputStream(excelBytes))) {
            assertEquals(2, workbook.getNumberOfSheets());

            // 1. Sheet 1: chỉ còn tổng số ca trực (F2), 4 ca COMPLETED -> 4
            FormulaEvaluator evaluator = workbook.getCreationHelper().createFormulaEvaluator();
            Sheet summarySheet = workbook.getSheetAt(0);
            assertEquals("Tổng Hợp Ca Trực", summarySheet.getSheetName());
            Row titleRow = summarySheet.getRow(0);
            assertNotNull(titleRow);
            assertTrue(titleRow.getCell(0).getStringCellValue().contains("THÁNG 09/2026"));

            Row summaryHeader = summarySheet.getRow(3);
            List<String> expectedSummaryHeaders = List.of(
                    "STT", "Mã NV", "Họ và Tên", "Email", "Đội Bảo Vệ",
                    "Ca Sáng", "Ca Chiều", "Ca Đêm", "Trực Thay",
                    "Tổng Ca Thường", "Tổng Ca Tăng Cường", "Tổng Ca Trực",
                    "Nghỉ Phép", "Vắng Mặt", "Ghi Chú"
            );
            List<String> actualSummaryHeaders = new java.util.ArrayList<>();
            summaryHeader.forEach(c -> actualSummaryHeaders.add(c.getStringCellValue()));
            assertEquals(expectedSummaryHeaders, actualSummaryHeaders);

            Row dataRow = summarySheet.getRow(4);
            assertEquals("GU002", dataRow.getCell(1).getStringCellValue());
            assertEquals("Trần Quốc Bảo", dataRow.getCell(2).getStringCellValue());
            assertEquals("bao.tran@campus.fa26.edu.vn", dataRow.getCell(3).getStringCellValue());
            assertEquals(1, (int) dataRow.getCell(5).getNumericCellValue());  // Ca Sáng
            assertEquals(0, (int) dataRow.getCell(6).getNumericCellValue());  // Ca Chiều
            assertEquals(1, (int) dataRow.getCell(7).getNumericCellValue());  // Ca Đêm
            assertEquals(1, (int) dataRow.getCell(8).getNumericCellValue());  // Trực Thay
            assertEquals(3, (int) evaluator.evaluate(dataRow.getCell(9)).getNumberValue());  // Tổng Ca Thường
            assertEquals(1, (int) dataRow.getCell(10).getNumericCellValue()); // Tổng Ca Tăng Cường
            assertEquals(4, (int) evaluator.evaluate(dataRow.getCell(11)).getNumberValue()); // Tổng Ca Trực
            assertEquals(1, (int) dataRow.getCell(12).getNumericCellValue()); // Nghỉ Phép
            assertEquals(0, (int) dataRow.getCell(13).getNumericCellValue()); // Vắng Mặt

            // Không còn vùng ký tên cuối bảng
            StringBuilder summaryText = new StringBuilder();
            summarySheet.forEach(r -> r.forEach(c -> {
                if (c.getCellType() == CellType.STRING) {
                    summaryText.append(c.getStringCellValue()).append('|');
                }
            }));
            for (String removed : List.of("Người Lập Bảng", "Đội Trưởng Bảo Vệ", "Trưởng Phòng QLVH / Kế Toán")) {
                assertFalse(summaryText.toString().contains(removed), removed + " vẫn còn trong sheet 1");
            }

            // 2. Verify Sheet 2: Details
            Sheet detailSheet = workbook.getSheetAt(1);
            assertEquals("Chi Tiết Ca Trực", detailSheet.getSheetName());

            Row detailHeader = detailSheet.getRow(3);
            assertNotNull(detailHeader);
            List<String> actualDetailHeaders = new java.util.ArrayList<>();
            detailHeader.forEach(c -> actualDetailHeaders.add(c.getStringCellValue()));
            assertEquals(List.of(
                    "STT", "Ngày Trực", "Mã NV", "Họ và Tên",
                    "Đội Bảo Vệ", "Loại Ca", "Giờ Kế Hoạch", "Tòa Nhà",
                    "Giờ Check-in", "Giờ Check-out", "Trạng Thái", "Tăng Cường?", "Ghi Chú"
            ), actualDetailHeaders);

            assertEquals("T5 10/09/2026", detailSheet.getRow(4).getCell(1).getStringCellValue());
            assertEquals("CN 20/09/2026", detailSheet.getRow(6).getCell(1).getStringCellValue());
            assertNotNull(detailSheet.getRow(7));
        }
    }

    private GuardShift shiftOf(User guard, LocalDate date, ShiftStatus status) {
        return GuardShift.builder()
                .id(UUID.randomUUID())
                .guard(guard)
                .shiftDate(date)
                .shiftType(ShiftType.SHIFT_MORNING)
                .startTime(LocalTime.of(6, 0))
                .endTime(LocalTime.of(14, 0))
                .status(status)
                .build();
    }

    @Test
    @DisplayName("Sheet 1 chỉ đếm COMPLETED và CHECKED_IN vào công; SCHEDULED chỉ ghi vào Ghi Chú; ABSENT vào Vắng Mặt")
    void summarySheet_countsOnlyWorkedShifts_noMoneyColumns() throws IOException {
        User guard2 = User.builder().id(UUID.randomUUID()).fullName("Lê Văn Thứ Hai").userCode("GU003")
                .email("hai.le@campus.fa26.edu.vn").role(Role.GUARD).team(team1).isActive(true).build();
        GuardShift otShift = GuardShift.builder()
                .id(UUID.randomUUID())
                .guard(guard2)
                .shiftDate(LocalDate.of(2026, 9, 8))
                .shiftType(ShiftType.SHIFT_AFTERNOON)
                .startTime(LocalTime.of(14, 0))
                .endTime(LocalTime.of(22, 0))
                .isOvertime(true)
                .status(ShiftStatus.COMPLETED)
                .build();
        List<GuardShift> shifts = List.of(
                shiftOf(guard1, LocalDate.of(2026, 9, 1), ShiftStatus.COMPLETED),
                shiftOf(guard1, LocalDate.of(2026, 9, 2), ShiftStatus.CHECKED_IN),
                shiftOf(guard1, LocalDate.of(2026, 9, 28), ShiftStatus.SCHEDULED),
                shiftOf(guard1, LocalDate.of(2026, 9, 3), ShiftStatus.ABSENT),
                shiftOf(guard1, LocalDate.of(2026, 9, 4), ShiftStatus.CANCELLED),
                shiftOf(guard2, LocalDate.of(2026, 9, 5), ShiftStatus.COMPLETED),
                shiftOf(guard2, LocalDate.of(2026, 9, 6), ShiftStatus.COMPLETED),
                otShift);
        when(userRepository.findActiveUsersByRole(Role.GUARD)).thenReturn(List.of(guard1, guard2));
        when(guardShiftRepository.findByShiftDateBetween(any(), any())).thenReturn(shifts);
        when(guardShiftRequestRepository.findRequests(any(), any(), any(), any())).thenReturn(List.of());

        byte[] excelBytes = guardShiftExportService.exportMonthlyTimesheet(2026, 9, null);

        try (Workbook workbook = WorkbookFactory.create(new ByteArrayInputStream(excelBytes))) {
            Sheet sheet = workbook.getSheetAt(0);
            StringBuilder allText = new StringBuilder();
            sheet.forEach(r -> r.forEach(c -> {
                if (c.getCellType() == CellType.STRING) {
                    allText.append(c.getStringCellValue()).append('|');
                }
            }));
            for (String money : List.of("Lương", "VNĐ", "Hệ số", "Đơn giá", "Quy Đổi")) {
                assertFalse(allText.toString().contains(money), money + " vẫn còn trong sheet 1");
            }

            FormulaEvaluator evaluator = workbook.getCreationHelper().createFormulaEvaluator();
            java.util.Map<String, Row> rowByCode = new java.util.HashMap<>();
            for (int i = 4; i <= 5; i++) {
                rowByCode.put(sheet.getRow(i).getCell(1).getStringCellValue(), sheet.getRow(i));
            }

            // guard1 (GU002): 2 Ca Sáng (COMPLETED+CHECKED_IN), 0 tăng cường, 1 vắng mặt, ghi chú tóm tắt đang trực & đã lên lịch
            Row g1Row = rowByCode.get("GU002");
            assertEquals(2, (int) evaluator.evaluate(g1Row.getCell(9)).getNumberValue());
            assertEquals(0, (int) g1Row.getCell(10).getNumericCellValue());
            assertEquals(2, (int) evaluator.evaluate(g1Row.getCell(11)).getNumberValue());
            assertEquals(1, (int) g1Row.getCell(13).getNumericCellValue());
            assertEquals("1 ca đang trực; 1 ca đã lên lịch", g1Row.getCell(14).getStringCellValue());

            // guard2 (GU003): 2 Ca Thường + 1 Tăng Cường = 3 Tổng Ca Trực
            Row g2Row = rowByCode.get("GU003");
            assertEquals(2, (int) evaluator.evaluate(g2Row.getCell(9)).getNumberValue());
            assertEquals(1, (int) g2Row.getCell(10).getNumericCellValue());
            assertEquals(3, (int) evaluator.evaluate(g2Row.getCell(11)).getNumberValue());
            assertEquals("", g2Row.getCell(14).getStringCellValue());

            Row total = sheet.getRow(6);
            assertEquals("TỔNG CỘNG:", total.getCell(0).getStringCellValue());
            assertEquals(4, (int) evaluator.evaluate(total.getCell(9)).getNumberValue());  // Tổng Ca Thường
            assertEquals(1, (int) evaluator.evaluate(total.getCell(10)).getNumberValue()); // Tổng Ca Tăng Cường
            assertEquals(5, (int) evaluator.evaluate(total.getCell(11)).getNumberValue()); // Tổng Ca Trực
            assertEquals(1, (int) evaluator.evaluate(total.getCell(13)).getNumberValue()); // Vắng Mặt
        }
    }
}
