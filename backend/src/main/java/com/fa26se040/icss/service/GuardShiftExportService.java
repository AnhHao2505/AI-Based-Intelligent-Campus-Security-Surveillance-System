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
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.apache.poi.ss.usermodel.*;
import org.apache.poi.ss.util.CellRangeAddress;
import org.apache.poi.xssf.usermodel.XSSFColor;
import org.apache.poi.xssf.usermodel.XSSFFont;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.time.LocalDate;
import java.time.YearMonth;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.stream.Collectors;

@Slf4j
@Service
@RequiredArgsConstructor
public class GuardShiftExportService {

    private final GuardShiftRepository guardShiftRepository;
    private final GuardShiftRequestRepository guardShiftRequestRepository;
    private final UserRepository userRepository;
    private final GuardTeamRepository guardTeamRepository;

    private static final DateTimeFormatter DATE_FORMATTER = DateTimeFormatter.ofPattern("dd/MM/yyyy");
    private static final DateTimeFormatter TIME_FORMATTER = DateTimeFormatter.ofPattern("HH:mm");
    private static final DateTimeFormatter DATETIME_FORMATTER = DateTimeFormatter.ofPattern("HH:mm:ss dd/MM/yyyy");

    @Transactional(readOnly = true)
    public byte[] exportMonthlyTimesheet(int year, int month, UUID teamId) throws IOException {
        log.info("Generating guard shift-count timesheet Excel export for year={}, month={}, teamId={}", year, month, teamId);

        YearMonth ym = YearMonth.of(year, month);
        LocalDate startDate = ym.atDay(1);
        LocalDate endDate = ym.atEndOfMonth();

        // 1. Fetch guards
        List<User> guards = userRepository.findActiveUsersByRole(Role.GUARD).stream()
                .filter(g -> teamId == null || (g.getTeam() != null && teamId.equals(g.getTeam().getId())))
                .sorted(Comparator.comparing(User::getFullName, String.CASE_INSENSITIVE_ORDER))
                .collect(Collectors.toList());

        // Optional team name
        String teamName = "Tất cả các đội bảo vệ";
        if (teamId != null) {
            Optional<GuardTeam> tOpt = guardTeamRepository.findById(teamId);
            if (tOpt.isPresent()) {
                teamName = tOpt.get().getTeamName();
            }
        }

        // 2. Fetch shifts in month
        List<GuardShift> allShifts = guardShiftRepository.findByShiftDateBetween(startDate, endDate).stream()
                .filter(s -> teamId == null || (s.getGuard() != null && s.getGuard().getTeam() != null && teamId.equals(s.getGuard().getTeam().getId())))
                .sorted(Comparator.comparing(GuardShift::getShiftDate).thenComparing(GuardShift::getStartTime))
                .collect(Collectors.toList());

        // Group shifts by guard id
        Map<UUID, List<GuardShift>> shiftsByGuard = allShifts.stream()
                .filter(s -> s.getGuard() != null)
                .collect(Collectors.groupingBy(s -> s.getGuard().getId()));

        // 3. Fetch approved leave requests in month
        List<GuardShiftRequest> leaveRequests = guardShiftRequestRepository.findRequests(
                GuardShiftRequestStatus.APPROVED,
                teamId,
                startDate,
                endDate
        );
        Map<UUID, Long> leavesByGuard = (leaveRequests == null ? Collections.<GuardShiftRequest>emptyList() : leaveRequests).stream()
                .filter(r -> r.getRequestType() == GuardShiftRequestType.LEAVE_REQUEST && r.getRequester() != null)
                .collect(Collectors.groupingBy(r -> r.getRequester().getId(), Collectors.counting()));

        // 4. Build Excel Workbook
        try (XSSFWorkbook workbook = new XSSFWorkbook()) {
            CreationHelper createHelper = workbook.getCreationHelper();

            // Setup Styles
            Styles styles = createStyles(workbook, createHelper);

            // Sheet 1: Tổng hợp chi tiết ca trực từng bảo vệ (không tiền, không chữ ký)
            buildSummarySheet(workbook, styles, year, month, teamName, guards, shiftsByGuard, leavesByGuard);

            // Sheet 2: Shift Details Logs
            buildDetailSheet(workbook, styles, year, month, teamName, allShifts);

            // Write to stream
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            workbook.write(out);
            return out.toByteArray();
        }
    }

    /**
     * Sheet 1 thống kê số ca theo loại (Sáng/Chiều/Đêm/Trực thay -> Tổng Ca Thường, Tổng Ca Tăng Cường, Tổng Ca Trực),
     * Nghỉ phép, Vắng mặt và Ghi chú tóm tắt; không chứa công thức tiền hay vùng ký tên.
     * Chỉ đếm ca COMPLETED và CHECKED_IN vào nhóm ca đã làm; SCHEDULED và CANCELLED không cộng vào tổng công.
     */
    private void buildSummarySheet(
            XSSFWorkbook workbook,
            Styles styles,
            int year,
            int month,
            String teamName,
            List<User> guards,
            Map<UUID, List<GuardShift>> shiftsByGuard,
            Map<UUID, Long> leavesByGuard
    ) {
        Sheet sheet = workbook.createSheet("Tổng Hợp Ca Trực");
        sheet.setDisplayGridlines(true);

        String[] headers = {
                "STT", "Mã NV", "Họ và Tên", "Email", "Đội Bảo Vệ",
                "Ca Sáng", "Ca Chiều", "Ca Đêm", "Trực Thay",
                "Tổng Ca Thường", "Tổng Ca Tăng Cường", "Tổng Ca Trực",
                "Nghỉ Phép", "Vắng Mặt", "Ghi Chú"
        };
        int lastCol = headers.length - 1;
        int rowIdx = 0;

        // Title
        Row titleRow = sheet.createRow(rowIdx++);
        titleRow.setHeightInPoints(30);
        Cell titleCell = titleRow.createCell(0);
        titleCell.setCellValue(String.format("BẢNG TỔNG HỢP SỐ CA TRỰC BẢO VỆ - THÁNG %02d/%d", month, year));
        titleCell.setCellStyle(styles.titleStyle);
        sheet.addMergedRegion(new CellRangeAddress(0, 0, 0, lastCol));

        // Subtitle Info
        Row infoRow1 = sheet.createRow(rowIdx++);
        Cell infoCell1 = infoRow1.createCell(0);
        infoCell1.setCellValue(String.format("Đội bảo vệ: %s  |  Kỳ chấm công: 01/%02d/%d - %02d/%02d/%d  |  Ngày xuất file: %s",
                teamName, month, year, YearMonth.of(year, month).lengthOfMonth(), month, year,
                LocalDate.now().format(DATE_FORMATTER)));
        infoCell1.setCellStyle(styles.subInfoStyle);
        sheet.addMergedRegion(new CellRangeAddress(1, 1, 0, lastCol));

        rowIdx++; // Blank line

        // Table Headers (Row index 3)
        Row headerRow = sheet.createRow(rowIdx++);
        headerRow.setHeightInPoints(26);
        for (int i = 0; i < headers.length; i++) {
            Cell c = headerRow.createCell(i);
            c.setCellValue(headers[i]);
            c.setCellStyle(styles.headerStyle);
        }

        int dataStartRow = rowIdx + 1; // 1-based index in Excel for formulas

        // Data Rows
        int stt = 1;
        for (User guard : guards) {
            Row r = sheet.createRow(rowIdx++);
            r.setHeightInPoints(20);
            int excelRowNum = rowIdx; // 1-based Excel row index

            int morningCount = 0;
            int afternoonCount = 0;
            int nightCount = 0;
            int substituteCount = 0;
            int overtimeCount = 0;
            int absentCount = 0;
            int checkedInCount = 0;
            int scheduledCount = 0;

            for (GuardShift s : shiftsByGuard.getOrDefault(guard.getId(), Collections.emptyList())) {
                if (s.getStatus() == ShiftStatus.CANCELLED) {
                    continue;
                }
                if (s.getStatus() == ShiftStatus.ABSENT) {
                    absentCount++;
                    continue;
                }
                if (s.getStatus() == ShiftStatus.SCHEDULED) {
                    scheduledCount++;
                    continue;
                }
                if (!countsAsWorkedShift(s)) {
                    continue;
                }
                if (s.getStatus() == ShiftStatus.CHECKED_IN) {
                    checkedInCount++;
                }

                if (isOvertimeShift(s)) {
                    overtimeCount++;
                } else if (isSubstituteShift(s)) {
                    substituteCount++;
                } else if (s.getShiftType() == ShiftType.SHIFT_MORNING) {
                    morningCount++;
                } else if (s.getShiftType() == ShiftType.SHIFT_AFTERNOON) {
                    afternoonCount++;
                } else if (s.getShiftType() == ShiftType.SHIFT_NIGHT) {
                    nightCount++;
                }
            }

            long leaveCount = leavesByGuard.getOrDefault(guard.getId(), 0L);

            Cell c0 = r.createCell(0);
            c0.setCellValue(stt++);
            c0.setCellStyle(styles.centerDataStyle);

            Cell c1 = r.createCell(1);
            c1.setCellValue(guard.getUserCode() != null ? guard.getUserCode() : "");
            c1.setCellStyle(styles.centerDataStyle);

            Cell c2 = r.createCell(2);
            c2.setCellValue(guard.getFullName() != null ? guard.getFullName() : "");
            c2.setCellStyle(styles.leftDataStyle);

            Cell c3 = r.createCell(3);
            c3.setCellValue(guard.getEmail() != null ? guard.getEmail() : "");
            c3.setCellStyle(styles.leftDataStyle);

            Cell c4 = r.createCell(4);
            c4.setCellValue(guard.getTeam() != null ? guard.getTeam().getTeamName() : "Chưa phân đội");
            c4.setCellStyle(styles.leftDataStyle);

            Cell c5 = r.createCell(5);
            c5.setCellValue(morningCount);
            c5.setCellStyle(styles.numberDataStyle);

            Cell c6 = r.createCell(6);
            c6.setCellValue(afternoonCount);
            c6.setCellStyle(styles.numberDataStyle);

            Cell c7 = r.createCell(7);
            c7.setCellValue(nightCount);
            c7.setCellStyle(styles.numberDataStyle);

            Cell c8 = r.createCell(8);
            c8.setCellValue(substituteCount);
            c8.setCellStyle(styles.numberDataStyle);

            // Tổng Ca Thường = SUM(F<row>:I<row>)
            Cell c9 = r.createCell(9);
            c9.setCellFormula(String.format("SUM(F%d:I%d)", excelRowNum, excelRowNum));
            c9.setCellStyle(styles.formulaNumberStyle);

            // Tổng Ca Tăng Cường
            Cell c10 = r.createCell(10);
            c10.setCellValue(overtimeCount);
            c10.setCellStyle(styles.numberDataStyle);

            // Tổng Ca Trực = Tổng Ca Thường + Tổng Ca Tăng Cường
            Cell c11 = r.createCell(11);
            c11.setCellFormula(String.format("J%d+K%d", excelRowNum, excelRowNum));
            c11.setCellStyle(styles.formulaNumberStyle);

            Cell c12 = r.createCell(12);
            c12.setCellValue(leaveCount);
            c12.setCellStyle(styles.numberDataStyle);

            Cell c13 = r.createCell(13);
            c13.setCellValue(absentCount);
            c13.setCellStyle(styles.numberDataStyle);

            Cell c14 = r.createCell(14);
            c14.setCellValue(buildSummaryNote(checkedInCount, scheduledCount));
            c14.setCellStyle(styles.leftDataStyle);
        }

        int dataEndRow = rowIdx; // 1-based index of last data row

        // Total Row = tổng các cột số F (5) .. N (13)
        Row totalRow = sheet.createRow(rowIdx++);
        totalRow.setHeightInPoints(24);
        Cell totLabel = totalRow.createCell(0);
        totLabel.setCellValue("TỔNG CỘNG:");
        totLabel.setCellStyle(styles.totalLabelStyle);
        sheet.addMergedRegion(new CellRangeAddress(rowIdx - 1, rowIdx - 1, 0, 4));
        for (int col = 1; col <= 4; col++) {
            Cell emptyC = totalRow.createCell(col);
            emptyC.setCellStyle(styles.totalLabelStyle);
        }
        for (int col = 5; col <= 13; col++) {
            Cell totalCell = totalRow.createCell(col);
            String colLetter = getColumnLetter(col);
            if (dataStartRow <= dataEndRow) {
                totalCell.setCellFormula(String.format("SUM(%s%d:%s%d)", colLetter, dataStartRow, colLetter, dataEndRow));
            } else {
                totalCell.setCellValue(0);
            }
            totalCell.setCellStyle(styles.totalNumberStyle);
        }
        Cell totalNoteCell = totalRow.createCell(14);
        totalNoteCell.setCellStyle(styles.totalLabelStyle);

        // Auto-fit columns
        for (int i = 0; i < headers.length; i++) {
            sheet.autoSizeColumn(i);
            int width = sheet.getColumnWidth(i);
            sheet.setColumnWidth(i, Math.max(width + 700, 2800));
        }
        sheet.setColumnWidth(0, 1800);   // STT
        sheet.setColumnWidth(2, 5500);   // Họ và tên
        sheet.setColumnWidth(3, 6200);   // Email
        sheet.setColumnWidth(4, 4500);   // Đội bảo vệ
        sheet.setColumnWidth(9, 4200);   // Tổng Ca Thường
        sheet.setColumnWidth(10, 4600);  // Tổng Ca Tăng Cường
        sheet.setColumnWidth(11, 3800);  // Tổng Ca Trực
        sheet.setColumnWidth(14, 6500);  // Ghi chú
    }

    /** A-3: ca được tính vào tổng số ca trực = đã hoàn thành hoặc đang trực. */
    static boolean countsAsWorkedShift(GuardShift s) {
        return s.getStatus() == ShiftStatus.COMPLETED || s.getStatus() == ShiftStatus.CHECKED_IN;
    }

    static boolean isOvertimeShift(GuardShift s) {
        return Boolean.TRUE.equals(s.getIsOvertime()) || (s.getNotes() != null && s.getNotes().contains("⚡"));
    }

    static boolean isSubstituteShift(GuardShift s) {
        return s.getNotes() != null && (s.getNotes().contains("Trực thay do ") || s.getNotes().contains("Trực thay"));
    }

    private static String buildSummaryNote(int checkedInCount, int scheduledCount) {
        List<String> parts = new ArrayList<>();
        if (checkedInCount > 0) {
            parts.add(checkedInCount + " ca đang trực");
        }
        if (scheduledCount > 0) {
            parts.add(scheduledCount + " ca đã lên lịch");
        }
        return String.join("; ", parts);
    }

    private void buildDetailSheet(
            XSSFWorkbook workbook,
            Styles styles,
            int year,
            int month,
            String teamName,
            List<GuardShift> shifts
    ) {
        Sheet sheet = workbook.createSheet("Chi Tiết Ca Trực");
        sheet.setDisplayGridlines(true);

        String[] headers = {
                "STT", "Ngày Trực", "Mã NV", "Họ và Tên",
                "Đội Bảo Vệ", "Loại Ca", "Giờ Kế Hoạch", "Tòa Nhà",
                "Giờ Check-in", "Giờ Check-out", "Trạng Thái", "Tăng Cường?", "Ghi Chú"
        };
        int lastCol = headers.length - 1;
        int rowIdx = 0;

        // Title
        Row titleRow = sheet.createRow(rowIdx++);
        titleRow.setHeightInPoints(28);
        Cell titleCell = titleRow.createCell(0);
        titleCell.setCellValue(String.format("BẢNG ĐỐI SOÁT CHI TIẾT TỪNG CA TRỰC - THÁNG %02d/%d", month, year));
        titleCell.setCellStyle(styles.titleStyle);
        sheet.addMergedRegion(new CellRangeAddress(0, 0, 0, lastCol));

        // Subtitle
        Row infoRow = sheet.createRow(rowIdx++);
        Cell infoCell = infoRow.createCell(0);
        infoCell.setCellValue(String.format("Đội bảo vệ: %s  |  Tổng số ca: %d ca", teamName, shifts.size()));
        infoCell.setCellStyle(styles.subInfoStyle);
        sheet.addMergedRegion(new CellRangeAddress(1, 1, 0, lastCol));

        rowIdx++; // Blank line

        // Headers
        Row headerRow = sheet.createRow(rowIdx++);
        headerRow.setHeightInPoints(24);
        for (int i = 0; i < headers.length; i++) {
            Cell c = headerRow.createCell(i);
            c.setCellValue(headers[i]);
            c.setCellStyle(styles.detailHeaderStyle);
        }

        int stt = 1;
        for (GuardShift s : shifts) {
            Row r = sheet.createRow(rowIdx++);
            r.setHeightInPoints(19);

            // 0: STT
            Cell c0 = r.createCell(0);
            c0.setCellValue(stt++);
            c0.setCellStyle(styles.centerDataStyle);

            // 1: Ngày trực (gộp thứ: T2 28/09/2026)
            Cell c1 = r.createCell(1);
            c1.setCellValue(formatShiftDateWithDay(s.getShiftDate()));
            c1.setCellStyle(styles.centerDataStyle);

            // 2: Mã NV
            Cell c2 = r.createCell(2);
            c2.setCellValue(s.getGuard() != null && s.getGuard().getUserCode() != null ? s.getGuard().getUserCode() : "");
            c2.setCellStyle(styles.centerDataStyle);

            // 3: Họ tên
            Cell c3 = r.createCell(3);
            c3.setCellValue(s.getGuard() != null && s.getGuard().getFullName() != null ? s.getGuard().getFullName() : "");
            c3.setCellStyle(styles.leftDataStyle);

            // 4: Đội
            Cell c4 = r.createCell(4);
            c4.setCellValue(s.getGuard() != null && s.getGuard().getTeam() != null ? s.getGuard().getTeam().getTeamName() : "");
            c4.setCellStyle(styles.leftDataStyle);

            // 5: Loại ca
            Cell c5 = r.createCell(5);
            c5.setCellValue(formatShiftTypeName(s.getShiftType()));
            c5.setCellStyle(styles.centerDataStyle);

            // 6: Giờ kế hoạch
            Cell c6 = r.createCell(6);
            String planTime = String.format("%s - %s",
                    s.getStartTime() != null ? s.getStartTime().format(TIME_FORMATTER) : "",
                    s.getEndTime() != null ? s.getEndTime().format(TIME_FORMATTER) : "");
            c6.setCellValue(planTime);
            c6.setCellStyle(styles.centerDataStyle);

            // 7: Tòa nhà (V155: toà của ca -> toà của đội -> mô tả đội)
            Cell c7 = r.createCell(7);
            c7.setCellValue(shiftBuildingName(s));
            c7.setCellStyle(styles.leftDataStyle);

            // 8: Check-in
            Cell c8 = r.createCell(8);
            c8.setCellValue(s.getCheckInAt() != null ? s.getCheckInAt().format(DATETIME_FORMATTER) : "--");
            c8.setCellStyle(styles.centerDataStyle);

            // 9: Check-out
            Cell c9 = r.createCell(9);
            c9.setCellValue(s.getCheckOutAt() != null ? s.getCheckOutAt().format(DATETIME_FORMATTER) : "--");
            c9.setCellStyle(styles.centerDataStyle);

            // 10: Trạng thái
            Cell c10 = r.createCell(10);
            c10.setCellValue(formatShiftStatusName(s.getStatus()));
            c10.setCellStyle(styles.centerDataStyle);

            // 11: Tăng cường / OT?
            Cell c11 = r.createCell(11);
            c11.setCellValue(isOvertimeShift(s) ? "Có (OT)" : "Không");
            c11.setCellStyle(styles.centerDataStyle);

            // 12: Ghi chú
            Cell c12 = r.createCell(12);
            c12.setCellValue(s.getNotes() != null ? s.getNotes() : "");
            c12.setCellStyle(styles.leftDataStyle);
        }

        // Auto-fit columns
        for (int i = 0; i < headers.length; i++) {
            sheet.autoSizeColumn(i);
            int width = sheet.getColumnWidth(i);
            sheet.setColumnWidth(i, Math.max(width + 600, 3000));
        }
        sheet.setColumnWidth(0, 1800);  // STT
        sheet.setColumnWidth(1, 3800);  // Ngày Trực (T2 28/09/2026)
        sheet.setColumnWidth(3, 5500);  // Họ tên
        sheet.setColumnWidth(8, 4800);  // Check-in
        sheet.setColumnWidth(9, 4800);  // Check-out
        sheet.setColumnWidth(12, 7000); // Ghi chú
    }

    private Styles createStyles(XSSFWorkbook workbook, CreationHelper createHelper) {
        Styles s = new Styles();

        // Palette
        byte[] navyBlue = new byte[]{(byte) 30, (byte) 58, (byte) 138};
        byte[] slateBlue = new byte[]{(byte) 51, (byte) 65, (byte) 85};

        // Title Style
        XSSFFont titleFont = workbook.createFont();
        titleFont.setFontName("Segoe UI");
        titleFont.setFontHeightInPoints((short) 15);
        titleFont.setBold(true);
        titleFont.setColor(new XSSFColor(navyBlue, null));

        s.titleStyle = workbook.createCellStyle();
        s.titleStyle.setFont(titleFont);
        s.titleStyle.setAlignment(HorizontalAlignment.CENTER);
        s.titleStyle.setVerticalAlignment(VerticalAlignment.CENTER);

        // Sub Info Style
        XSSFFont subFont = workbook.createFont();
        subFont.setFontName("Segoe UI");
        subFont.setFontHeightInPoints((short) 10);
        subFont.setItalic(true);
        subFont.setColor(IndexedColors.GREY_50_PERCENT.getIndex());

        s.subInfoStyle = workbook.createCellStyle();
        s.subInfoStyle.setFont(subFont);
        s.subInfoStyle.setAlignment(HorizontalAlignment.CENTER);

        // Header Style (Sheet 1)
        XSSFFont headerFont = workbook.createFont();
        headerFont.setFontName("Segoe UI");
        headerFont.setFontHeightInPoints((short) 10);
        headerFont.setBold(true);
        headerFont.setColor(IndexedColors.WHITE.getIndex());

        s.headerStyle = workbook.createCellStyle();
        s.headerStyle.setFont(headerFont);
        s.headerStyle.setFillForegroundColor(new XSSFColor(navyBlue, null));
        s.headerStyle.setFillPattern(FillPatternType.SOLID_FOREGROUND);
        s.headerStyle.setAlignment(HorizontalAlignment.CENTER);
        s.headerStyle.setVerticalAlignment(VerticalAlignment.CENTER);
        s.headerStyle.setWrapText(true);
        setBorders(s.headerStyle, BorderStyle.THIN);

        // Detail Header Style (Sheet 2)
        s.detailHeaderStyle = workbook.createCellStyle();
        s.detailHeaderStyle.setFont(headerFont);
        s.detailHeaderStyle.setFillForegroundColor(new XSSFColor(slateBlue, null));
        s.detailHeaderStyle.setFillPattern(FillPatternType.SOLID_FOREGROUND);
        s.detailHeaderStyle.setAlignment(HorizontalAlignment.CENTER);
        s.detailHeaderStyle.setVerticalAlignment(VerticalAlignment.CENTER);
        setBorders(s.detailHeaderStyle, BorderStyle.THIN);

        // Data Styles
        XSSFFont dataFont = workbook.createFont();
        dataFont.setFontName("Segoe UI");
        dataFont.setFontHeightInPoints((short) 10);

        s.centerDataStyle = workbook.createCellStyle();
        s.centerDataStyle.setFont(dataFont);
        s.centerDataStyle.setAlignment(HorizontalAlignment.CENTER);
        s.centerDataStyle.setVerticalAlignment(VerticalAlignment.CENTER);
        setBorders(s.centerDataStyle, BorderStyle.THIN);

        s.leftDataStyle = workbook.createCellStyle();
        s.leftDataStyle.setFont(dataFont);
        s.leftDataStyle.setAlignment(HorizontalAlignment.LEFT);
        s.leftDataStyle.setVerticalAlignment(VerticalAlignment.CENTER);
        setBorders(s.leftDataStyle, BorderStyle.THIN);

        s.numberDataStyle = workbook.createCellStyle();
        s.numberDataStyle.setFont(dataFont);
        s.numberDataStyle.setDataFormat(createHelper.createDataFormat().getFormat("#,##0"));
        s.numberDataStyle.setAlignment(HorizontalAlignment.RIGHT);
        s.numberDataStyle.setVerticalAlignment(VerticalAlignment.CENTER);
        setBorders(s.numberDataStyle, BorderStyle.THIN);

        // Formula Result Style (Tổng Ca Thường, Tổng Ca Trực)
        XSSFFont totalFont = workbook.createFont();
        totalFont.setFontName("Segoe UI");
        totalFont.setFontHeightInPoints((short) 10);
        totalFont.setBold(true);

        s.formulaNumberStyle = workbook.createCellStyle();
        s.formulaNumberStyle.setFont(totalFont);
        s.formulaNumberStyle.setDataFormat(createHelper.createDataFormat().getFormat("#,##0"));
        s.formulaNumberStyle.setAlignment(HorizontalAlignment.RIGHT);
        s.formulaNumberStyle.setVerticalAlignment(VerticalAlignment.CENTER);
        setBorders(s.formulaNumberStyle, BorderStyle.THIN);

        // Total Row Styles
        s.totalLabelStyle = workbook.createCellStyle();
        s.totalLabelStyle.setFont(totalFont);
        s.totalLabelStyle.setAlignment(HorizontalAlignment.CENTER);
        s.totalLabelStyle.setVerticalAlignment(VerticalAlignment.CENTER);
        s.totalLabelStyle.setFillForegroundColor(IndexedColors.GREY_25_PERCENT.getIndex());
        s.totalLabelStyle.setFillPattern(FillPatternType.SOLID_FOREGROUND);
        setBorders(s.totalLabelStyle, BorderStyle.MEDIUM);

        s.totalNumberStyle = workbook.createCellStyle();
        s.totalNumberStyle.setFont(totalFont);
        s.totalNumberStyle.setDataFormat(createHelper.createDataFormat().getFormat("#,##0"));
        s.totalNumberStyle.setAlignment(HorizontalAlignment.RIGHT);
        s.totalNumberStyle.setVerticalAlignment(VerticalAlignment.CENTER);
        s.totalNumberStyle.setFillForegroundColor(IndexedColors.GREY_25_PERCENT.getIndex());
        s.totalNumberStyle.setFillPattern(FillPatternType.SOLID_FOREGROUND);
        setBorders(s.totalNumberStyle, BorderStyle.MEDIUM);

        return s;
    }

    private void setBorders(CellStyle style, BorderStyle border) {
        style.setBorderTop(border);
        style.setBorderBottom(border);
        style.setBorderLeft(border);
        style.setBorderRight(border);
    }

    private String getColumnLetter(int colIndex) {
        StringBuilder sb = new StringBuilder();
        while (colIndex >= 0) {
            sb.insert(0, (char) ('A' + (colIndex % 26)));
            colIndex = (colIndex / 26) - 1;
        }
        return sb.toString();
    }

    private String formatShiftDateWithDay(LocalDate date) {
        if (date == null) return "";
        String dayPrefix;
        switch (date.getDayOfWeek()) {
            case MONDAY: dayPrefix = "T2"; break;
            case TUESDAY: dayPrefix = "T3"; break;
            case WEDNESDAY: dayPrefix = "T4"; break;
            case THURSDAY: dayPrefix = "T5"; break;
            case FRIDAY: dayPrefix = "T6"; break;
            case SATURDAY: dayPrefix = "T7"; break;
            case SUNDAY: dayPrefix = "CN"; break;
            default: dayPrefix = ""; break;
        }
        return dayPrefix + " " + date.format(DATE_FORMATTER);
    }

    /** V155: toà của ca -> toà của đội của bảo vệ -> mô tả đội. */
    private static String shiftBuildingName(GuardShift s) {
        if (s.getBuilding() != null) {
            return s.getBuilding().getName();
        }
        if (s.getGuard() != null && s.getGuard().getTeam() != null) {
            String name = s.getGuard().getTeam().getBuilding() != null
                    ? s.getGuard().getTeam().getBuilding().getName()
                    : s.getGuard().getTeam().getDescription();
            return name != null ? name : "";
        }
        return "";
    }

    private String formatShiftTypeName(ShiftType type) {
        if (type == null) return "";
        switch (type) {
            case SHIFT_MORNING: return "Ca Sáng";
            case SHIFT_AFTERNOON: return "Ca Chiều";
            case SHIFT_NIGHT: return "Ca Đêm";
            default: return type.name();
        }
    }

    private String formatShiftStatusName(ShiftStatus status) {
        if (status == null) return "";
        switch (status) {
            case SCHEDULED: return "Đã lên lịch";
            case CHECKED_IN: return "Đang trực";
            case COMPLETED: return "Hoàn thành";
            case ABSENT: return "Vắng mặt";
            case CANCELLED: return "Đã hủy";
            default: return status.name();
        }
    }

    private static class Styles {
        CellStyle titleStyle;
        CellStyle subInfoStyle;
        CellStyle headerStyle;
        CellStyle detailHeaderStyle;
        CellStyle centerDataStyle;
        CellStyle leftDataStyle;
        CellStyle numberDataStyle;
        CellStyle formulaNumberStyle;
        CellStyle totalLabelStyle;
        CellStyle totalNumberStyle;
    }
}
