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

        // 4. Build Excel Workbook
        try (XSSFWorkbook workbook = new XSSFWorkbook()) {
            CreationHelper createHelper = workbook.getCreationHelper();

            // Setup Styles
            Styles styles = createStyles(workbook, createHelper);

            // Sheet 1: tổng số ca trực từng bảo vệ (F2)
            buildSummarySheet(workbook, styles, year, month, teamName, guards, shiftsByGuard);

            // Sheet 2: Shift Details Logs
            buildDetailSheet(workbook, styles, year, month, teamName, allShifts);

            // Write to stream
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            workbook.write(out);
            return out.toByteArray();
        }
    }

    /**
     * F2 / A-3 (V155): sheet 1 chỉ còn tổng số ca trực của từng bảo vệ, không còn tham số, cột hay công thức tiền.
     * Chỉ đếm ca COMPLETED và CHECKED_IN; ca SCHEDULED (chưa diễn ra), ABSENT, CANCELLED không tính.
     */
    private void buildSummarySheet(
            XSSFWorkbook workbook,
            Styles styles,
            int year,
            int month,
            String teamName,
            List<User> guards,
            Map<UUID, List<GuardShift>> shiftsByGuard
    ) {
        Sheet sheet = workbook.createSheet("Tổng Hợp Ca Trực");
        sheet.setDisplayGridlines(true);

        String[] headers = {"STT", "Mã NV", "Họ và Tên", "Đội Bảo Vệ", "Tổng Số Ca Trực"};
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

            long workedShifts = shiftsByGuard.getOrDefault(guard.getId(), Collections.emptyList()).stream()
                    .filter(GuardShiftExportService::countsAsWorkedShift)
                    .count();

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
            c3.setCellValue(guard.getTeam() != null ? guard.getTeam().getTeamName() : "Chưa phân đội");
            c3.setCellStyle(styles.leftDataStyle);

            Cell c4 = r.createCell(4);
            c4.setCellValue(workedShifts);
            c4.setCellStyle(styles.numberDataStyle);
        }

        int dataEndRow = rowIdx; // 1-based index of last data row

        // Total Row = tổng cột "Tổng Số Ca Trực"
        Row totalRow = sheet.createRow(rowIdx++);
        totalRow.setHeightInPoints(24);
        Cell totLabel = totalRow.createCell(0);
        totLabel.setCellValue("TỔNG CỘNG:");
        totLabel.setCellStyle(styles.totalLabelStyle);
        sheet.addMergedRegion(new CellRangeAddress(rowIdx - 1, rowIdx - 1, 0, lastCol - 1));
        for (int col = 1; col < lastCol; col++) {
            Cell emptyC = totalRow.createCell(col);
            emptyC.setCellStyle(styles.totalLabelStyle);
        }
        Cell totalCell = totalRow.createCell(lastCol);
        String colLetter = getColumnLetter(lastCol);
        if (dataStartRow <= dataEndRow) {
            totalCell.setCellFormula(String.format("SUM(%s%d:%s%d)", colLetter, dataStartRow, colLetter, dataEndRow));
        } else {
            totalCell.setCellValue(0);
        }
        totalCell.setCellStyle(styles.totalNumberStyle);

        // Signatures area
        rowIdx += 2;
        Row sigTitleRow = sheet.createRow(rowIdx++);
        Cell sig1 = sigTitleRow.createCell(1);
        sig1.setCellValue("Người Lập Bảng");
        sig1.setCellStyle(styles.signatureHeaderStyle);

        Cell sig2 = sigTitleRow.createCell(3);
        sig2.setCellValue("Đội Trưởng Bảo Vệ");
        sig2.setCellStyle(styles.signatureHeaderStyle);

        Cell sig3 = sigTitleRow.createCell(4);
        sig3.setCellValue("Trưởng Phòng QLVH / Kế Toán");
        sig3.setCellStyle(styles.signatureHeaderStyle);

        Row sigNoteRow = sheet.createRow(rowIdx);
        Cell sn1 = sigNoteRow.createCell(1);
        sn1.setCellValue("(Ký và ghi rõ họ tên)");
        sn1.setCellStyle(styles.signatureNoteStyle);

        Cell sn2 = sigNoteRow.createCell(3);
        sn2.setCellValue("(Ký và ghi rõ họ tên)");
        sn2.setCellStyle(styles.signatureNoteStyle);

        Cell sn3 = sigNoteRow.createCell(4);
        sn3.setCellValue("(Ký và ghi rõ họ tên)");
        sn3.setCellStyle(styles.signatureNoteStyle);

        // Auto-fit columns
        for (int i = 0; i < headers.length; i++) {
            sheet.autoSizeColumn(i);
            int width = sheet.getColumnWidth(i);
            sheet.setColumnWidth(i, Math.max(width + 800, 3200));
        }
        sheet.setColumnWidth(0, 2000);  // STT
        sheet.setColumnWidth(2, 6000);  // Họ và tên
        sheet.setColumnWidth(3, 4500);  // Đội bảo vệ
        sheet.setColumnWidth(4, 7000);  // Tổng số ca trực / chữ ký kế toán
    }

    /** A-3: ca được tính vào tổng số ca trực = đã hoàn thành hoặc đang trực. */
    static boolean countsAsWorkedShift(GuardShift s) {
        return s.getStatus() == ShiftStatus.COMPLETED || s.getStatus() == ShiftStatus.CHECKED_IN;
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

        int rowIdx = 0;

        // Title
        Row titleRow = sheet.createRow(rowIdx++);
        titleRow.setHeightInPoints(28);
        Cell titleCell = titleRow.createCell(0);
        titleCell.setCellValue(String.format("BẢNG ĐỐI SOÁT CHI TIẾT TỪNG CA TRỰC - THÁNG %02d/%d", month, year));
        titleCell.setCellStyle(styles.titleStyle);
        sheet.addMergedRegion(new CellRangeAddress(0, 0, 0, 13));

        // Subtitle
        Row infoRow = sheet.createRow(rowIdx++);
        Cell infoCell = infoRow.createCell(0);
        infoCell.setCellValue(String.format("Đội bảo vệ: %s  |  Tổng số ca: %d ca", teamName, shifts.size()));
        infoCell.setCellStyle(styles.subInfoStyle);
        sheet.addMergedRegion(new CellRangeAddress(1, 1, 0, 13));

        rowIdx++; // Blank line

        // Headers
        Row headerRow = sheet.createRow(rowIdx++);
        headerRow.setHeightInPoints(24);
        String[] headers = {
                "STT", "Ngày Trực", "Thứ", "Mã NV", "Họ và Tên",
                "Đội Bảo Vệ", "Loại Ca", "Giờ Kế Hoạch", "Tòa Nhà",
                "Giờ Check-in", "Giờ Check-out", "Trạng Thái", "Tăng Cường?", "Ghi Chú"
        };
        for (int i = 0; i < headers.length; i++) {
            Cell c = headerRow.createCell(i);
            c.setCellValue(headers[i]);
            c.setCellStyle(styles.detailHeaderStyle);
        }

        int stt = 1;
        for (GuardShift s : shifts) {
            Row r = sheet.createRow(rowIdx++);
            r.setHeightInPoints(19);

            // STT
            Cell c0 = r.createCell(0);
            c0.setCellValue(stt++);
            c0.setCellStyle(styles.centerDataStyle);

            // Ngày trực
            Cell c1 = r.createCell(1);
            c1.setCellValue(s.getShiftDate().format(DATE_FORMATTER));
            c1.setCellStyle(styles.centerDataStyle);

            // Thứ
            Cell c2 = r.createCell(2);
            c2.setCellValue(getDayOfWeekName(s.getShiftDate()));
            c2.setCellStyle(styles.centerDataStyle);

            // Mã NV
            Cell c3 = r.createCell(3);
            c3.setCellValue(s.getGuard() != null && s.getGuard().getUserCode() != null ? s.getGuard().getUserCode() : "");
            c3.setCellStyle(styles.centerDataStyle);

            // Họ tên
            Cell c4 = r.createCell(4);
            c4.setCellValue(s.getGuard() != null && s.getGuard().getFullName() != null ? s.getGuard().getFullName() : "");
            c4.setCellStyle(styles.leftDataStyle);

            // Đội
            Cell c5 = r.createCell(5);
            c5.setCellValue(s.getGuard() != null && s.getGuard().getTeam() != null ? s.getGuard().getTeam().getTeamName() : "");
            c5.setCellStyle(styles.leftDataStyle);

            // Loại ca
            Cell c6 = r.createCell(6);
            c6.setCellValue(formatShiftTypeName(s.getShiftType()));
            c6.setCellStyle(styles.centerDataStyle);

            // Giờ kế hoạch
            Cell c7 = r.createCell(7);
            String planTime = String.format("%s - %s",
                    s.getStartTime() != null ? s.getStartTime().format(TIME_FORMATTER) : "",
                    s.getEndTime() != null ? s.getEndTime().format(TIME_FORMATTER) : "");
            c7.setCellValue(planTime);
            c7.setCellStyle(styles.centerDataStyle);

            // Tòa nhà (V155: toà của ca -> toà của đội -> mô tả đội)
            Cell c8 = r.createCell(8);
            c8.setCellValue(shiftBuildingName(s));
            c8.setCellStyle(styles.leftDataStyle);

            // Check-in
            Cell c9 = r.createCell(9);
            c9.setCellValue(s.getCheckInAt() != null ? s.getCheckInAt().format(DATETIME_FORMATTER) : "--");
            c9.setCellStyle(styles.centerDataStyle);

            // Check-out
            Cell c10 = r.createCell(10);
            c10.setCellValue(s.getCheckOutAt() != null ? s.getCheckOutAt().format(DATETIME_FORMATTER) : "--");
            c10.setCellStyle(styles.centerDataStyle);

            // Trạng thái
            Cell c11 = r.createCell(11);
            c11.setCellValue(formatShiftStatusName(s.getStatus()));
            c11.setCellStyle(styles.centerDataStyle);

            // OT?
            Cell c12 = r.createCell(12);
            boolean isOt = Boolean.TRUE.equals(s.getIsOvertime()) || (s.getNotes() != null && s.getNotes().contains("⚡"));
            c12.setCellValue(isOt ? "Có (OT)" : "Không");
            c12.setCellStyle(styles.centerDataStyle);

            // Ghi chú
            Cell c13 = r.createCell(13);
            c13.setCellValue(s.getNotes() != null ? s.getNotes() : "");
            c13.setCellStyle(styles.leftDataStyle);
        }

        // Auto-fit columns
        for (int i = 0; i < headers.length; i++) {
            sheet.autoSizeColumn(i);
            int width = sheet.getColumnWidth(i);
            sheet.setColumnWidth(i, Math.max(width + 600, 3000));
        }
        sheet.setColumnWidth(0, 1800);  // STT
        sheet.setColumnWidth(4, 5500);  // Họ tên
        sheet.setColumnWidth(9, 4800);  // Check-in
        sheet.setColumnWidth(10, 4800); // Check-out
        sheet.setColumnWidth(13, 7000); // Ghi chú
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

        // Total Row Styles
        XSSFFont totalFont = workbook.createFont();
        totalFont.setFontName("Segoe UI");
        totalFont.setFontHeightInPoints((short) 10);
        totalFont.setBold(true);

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

        // Signatures
        s.signatureHeaderStyle = workbook.createCellStyle();
        s.signatureHeaderStyle.setFont(totalFont);
        s.signatureHeaderStyle.setAlignment(HorizontalAlignment.CENTER);

        XSSFFont sigNoteFont = workbook.createFont();
        sigNoteFont.setFontName("Segoe UI");
        sigNoteFont.setFontHeightInPoints((short) 9);
        sigNoteFont.setItalic(true);

        s.signatureNoteStyle = workbook.createCellStyle();
        s.signatureNoteStyle.setFont(sigNoteFont);
        s.signatureNoteStyle.setAlignment(HorizontalAlignment.CENTER);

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

    private String getDayOfWeekName(LocalDate date) {
        switch (date.getDayOfWeek()) {
            case MONDAY: return "Thứ 2";
            case TUESDAY: return "Thứ 3";
            case WEDNESDAY: return "Thứ 4";
            case THURSDAY: return "Thứ 5";
            case FRIDAY: return "Thứ 6";
            case SATURDAY: return "Thứ 7";
            case SUNDAY: return "Chủ Nhật";
            default: return "";
        }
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
        CellStyle totalLabelStyle;
        CellStyle totalNumberStyle;
        CellStyle signatureHeaderStyle;
        CellStyle signatureNoteStyle;
    }
}
