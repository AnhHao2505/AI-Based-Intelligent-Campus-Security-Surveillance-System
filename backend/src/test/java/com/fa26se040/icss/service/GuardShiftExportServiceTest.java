package com.fa26se040.icss.service;

import com.fa26se040.icss.entity.GuardShift;
import com.fa26se040.icss.entity.GuardTeam;
import com.fa26se040.icss.entity.User;
import com.fa26se040.icss.enums.Role;
import com.fa26se040.icss.enums.ShiftStatus;
import com.fa26se040.icss.enums.ShiftType;
import com.fa26se040.icss.repository.GuardShiftRepository;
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

        when(userRepository.findActiveUsersByRole(Role.GUARD)).thenReturn(List.of(guard1));
        when(guardShiftRepository.findByShiftDateBetween(any(), any())).thenReturn(shifts);

        // Act
        byte[] excelBytes = guardShiftExportService.exportMonthlyTimesheet(2026, 9, null);

        // Assert
        assertNotNull(excelBytes);
        assertTrue(excelBytes.length > 0);

        try (Workbook workbook = WorkbookFactory.create(new ByteArrayInputStream(excelBytes))) {
            assertEquals(2, workbook.getNumberOfSheets());

            // 1. Sheet 1: chỉ còn tổng số ca trực (F2), 4 ca COMPLETED -> 4
            Sheet summarySheet = workbook.getSheetAt(0);
            assertEquals("Tổng Hợp Ca Trực", summarySheet.getSheetName());
            Row titleRow = summarySheet.getRow(0);
            assertNotNull(titleRow);
            assertTrue(titleRow.getCell(0).getStringCellValue().contains("THÁNG 09/2026"));
            Row dataRow = summarySheet.getRow(4);
            assertEquals("GU002", dataRow.getCell(1).getStringCellValue());
            assertEquals("Trần Quốc Bảo", dataRow.getCell(2).getStringCellValue());
            assertEquals(4, (int) dataRow.getCell(4).getNumericCellValue());

            // 2. Verify Sheet 2: Details
            Sheet detailSheet = workbook.getSheetAt(1);
            assertEquals("Chi Tiết Ca Trực", detailSheet.getSheetName());

            Row detailHeader = detailSheet.getRow(3);
            assertNotNull(detailHeader);
            assertEquals("Ngày Trực", detailHeader.getCell(1).getStringCellValue());
            assertEquals("Tòa Nhà", detailHeader.getCell(8).getStringCellValue());

            // Verify 4 data rows in detail sheet
            assertNotNull(detailSheet.getRow(4));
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
    @DisplayName("A-3: chỉ đếm ca COMPLETED và CHECKED_IN; SCHEDULED (tương lai), ABSENT, CANCELLED không tính; "
            + "header đúng 5 cột, không còn tiền; dòng TỔNG CỘNG = tổng các dòng")
    void summarySheet_countsOnlyWorkedShifts_noMoneyColumns() throws IOException {
        User guard2 = User.builder().id(UUID.randomUUID()).fullName("Lê Văn Thứ Hai").userCode("GU003")
                .role(Role.GUARD).team(team1).isActive(true).build();
        List<GuardShift> shifts = List.of(
                shiftOf(guard1, LocalDate.of(2026, 9, 1), ShiftStatus.COMPLETED),
                shiftOf(guard1, LocalDate.of(2026, 9, 2), ShiftStatus.CHECKED_IN),
                shiftOf(guard1, LocalDate.of(2026, 9, 28), ShiftStatus.SCHEDULED),
                shiftOf(guard1, LocalDate.of(2026, 9, 3), ShiftStatus.ABSENT),
                shiftOf(guard1, LocalDate.of(2026, 9, 4), ShiftStatus.CANCELLED),
                shiftOf(guard2, LocalDate.of(2026, 9, 5), ShiftStatus.COMPLETED),
                shiftOf(guard2, LocalDate.of(2026, 9, 6), ShiftStatus.COMPLETED),
                shiftOf(guard2, LocalDate.of(2026, 9, 7), ShiftStatus.COMPLETED));
        when(userRepository.findActiveUsersByRole(Role.GUARD)).thenReturn(List.of(guard1, guard2));
        when(guardShiftRepository.findByShiftDateBetween(any(), any())).thenReturn(shifts);

        byte[] excelBytes = guardShiftExportService.exportMonthlyTimesheet(2026, 9, null);

        try (Workbook workbook = WorkbookFactory.create(new ByteArrayInputStream(excelBytes))) {
            Sheet sheet = workbook.getSheetAt(0);
            Row header = sheet.getRow(3);
            List<String> headers = new java.util.ArrayList<>();
            header.forEach(c -> headers.add(c.getStringCellValue()));
            assertEquals(List.of("STT", "Mã NV", "Họ và Tên", "Đội Bảo Vệ", "Tổng Số Ca Trực"), headers);

            StringBuilder allText = new StringBuilder();
            sheet.forEach(r -> r.forEach(c -> {
                if (c.getCellType() == CellType.STRING) {
                    allText.append(c.getStringCellValue()).append('|');
                }
            }));
            for (String money : List.of("Lương", "VNĐ", "Hệ số", "Đơn giá")) {
                assertFalse(allText.toString().contains(money), money + " vẫn còn trong sheet 1");
            }

            // guard1 (GU002): COMPLETED + CHECKED_IN = 2; guard2 (GU003): 3 ca COMPLETED
            java.util.Map<String, Integer> countByCode = new java.util.HashMap<>();
            for (int i = 4; i <= 5; i++) {
                countByCode.put(sheet.getRow(i).getCell(1).getStringCellValue(),
                        (int) sheet.getRow(i).getCell(4).getNumericCellValue());
            }
            assertEquals(java.util.Map.of("GU002", 2, "GU003", 3), countByCode);

            Row total = sheet.getRow(6);
            assertEquals("TỔNG CỘNG:", total.getCell(0).getStringCellValue());
            FormulaEvaluator evaluator = workbook.getCreationHelper().createFormulaEvaluator();
            assertEquals(5, (int) evaluator.evaluate(total.getCell(4)).getNumberValue());
        }
    }
}
