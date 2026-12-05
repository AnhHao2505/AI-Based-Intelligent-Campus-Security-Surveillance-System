package com.fa26se040.icss.service;

import com.fa26se040.icss.dto.BulkImportResponse;
import com.fa26se040.icss.dto.BulkImportRowResult;
import com.fa26se040.icss.enums.ConfigKey;
import com.fa26se040.icss.enums.Role;
import org.apache.poi.ss.usermodel.Cell;
import org.apache.poi.ss.usermodel.DataFormatter;
import org.apache.poi.ss.usermodel.Row;
import org.apache.poi.ss.usermodel.Sheet;
import org.apache.poi.ss.usermodel.Workbook;
import org.apache.poi.ss.usermodel.WorkbookFactory;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockMultipartFile;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Nạp danh sách người dùng: tiêu đề cột tiếng Việt có dấu / tiêu đề tiếng Anh cũ, cột STT tuỳ chọn,
 * trường sequenceNo (= rowIndex - 1) và hai file mẫu tải về. Helper được mock: mỗi dòng hợp lệ trả SUCCESS với đúng rowIndex được truyền vào.
 */
class UserBulkImportHeaderAndSequenceTest {

    private UserBulkImportHelper helper;
    private UserBulkImportService service;

    @BeforeEach
    void setUp() {
        SystemConfigService systemConfigService = mock(SystemConfigService.class);
        when(systemConfigService.getInt(ConfigKey.USER_BULK_IMPORT_MAX_ROWS)).thenReturn(200);
        helper = mock(UserBulkImportHelper.class);
        when(helper.processSingleRow(anyInt(), anyString(), anyString(), anyString(), any(Role.class), any(), any(), any(), any()))
                .thenAnswer(inv -> BulkImportRowResult.builder()
                        .rowIndex(inv.getArgument(0))
                        .userCode(inv.getArgument(1))
                        .fullName(inv.getArgument(2))
                        .email(inv.getArgument(3))
                        .role(((Role) inv.getArgument(4)).name())
                        .status("SUCCESS")
                        .build());
        service = new UserBulkImportService(helper, systemConfigService);
    }

    // ------------------------------------------------------------------ dựng file

    private static byte[] xlsx(String[] header, List<String[]> dataRows) throws Exception {
        try (Workbook wb = new XSSFWorkbook(); ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            Sheet sheet = wb.createSheet("users");
            Row h = sheet.createRow(0);
            for (int c = 0; c < header.length; c++) {
                h.createCell(c).setCellValue(header[c]);
            }
            int r = 1;
            for (String[] data : dataRows) {
                Row row = sheet.createRow(r++);
                if (data == null) {
                    continue; // dòng trống
                }
                for (int c = 0; c < data.length; c++) {
                    row.createCell(c).setCellValue(data[c]);
                }
            }
            wb.write(out);
            return out.toByteArray();
        }
    }

    private static MockMultipartFile zip(String entryName, byte[] content) throws Exception {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (ZipOutputStream zos = new ZipOutputStream(bytes)) {
            zos.putNextEntry(new ZipEntry(entryName));
            zos.write(content);
            zos.closeEntry();
        }
        return new MockMultipartFile("file", "import.zip", "application/zip", bytes.toByteArray());
    }

    private static MockMultipartFile xlsxZip(byte[] xlsx) throws Exception {
        return zip("metadata.xlsx", xlsx);
    }

    private static List<String[]> normalRows() {
        return List.of(
                new String[]{"1", "SV001", "Nguyễn Văn A", "nva@example.com"},
                new String[]{"2", "SV002", "Trần Thị B", "ttb@example.com"});
    }

    // ------------------------------------------------------------------ luồng người dùng thường

    @Test
    @DisplayName("Người dùng thường: tiêu đề tiếng Việt có dấu + cột Số thứ tự -> nạp được, sequenceNo = 1, 2 và rowIndex giữ 2, 3")
    void normal_vietnameseHeaders_withStt() throws Exception {
        byte[] file = xlsx(new String[]{"Số thứ tự", "Mã người dùng", "Tên người dùng", "Email"}, normalRows());

        BulkImportResponse res = service.bulkImportNormalUsers(xlsxZip(file));

        assertEquals(2, res.getTotalRows());
        assertEquals(2, res.getSuccessCount());
        List<BulkImportRowResult> rows = res.getResults();
        assertEquals("SV001", rows.get(0).getUserCode());
        assertEquals("Nguyễn Văn A", rows.get(0).getFullName());
        assertEquals("nva@example.com", rows.get(0).getEmail());
        assertEquals(1, rows.get(0).getSequenceNo());
        assertEquals(2, rows.get(0).getRowIndex());
        assertEquals(2, rows.get(1).getSequenceNo());
        assertEquals(3, rows.get(1).getRowIndex());
    }

    @Test
    @DisplayName("Người dùng thường: tiêu đề tiếng Anh cũ, KHÔNG có cột STT -> vẫn nạp được, dòng đầu có sequenceNo = 1")
    void normal_legacyEnglishHeaders_withoutStt() throws Exception {
        byte[] file = xlsx(new String[]{"user_code", "full_name", "email"}, List.of(
                new String[]{"SV001", "Nguyễn Văn A", "nva@example.com"},
                new String[]{"SV002", "Trần Thị B", "ttb@example.com"}));

        BulkImportResponse res = service.bulkImportNormalUsers(xlsxZip(file));

        assertEquals(2, res.getSuccessCount());
        assertEquals(1, res.getResults().get(0).getSequenceNo());
        assertEquals("SV001", res.getResults().get(0).getUserCode());
        assertEquals(2, res.getResults().get(1).getSequenceNo());
    }

    @Test
    @DisplayName("Cột STT tuỳ chọn và không kiểm tra giá trị: STT trống / chữ / trùng không làm hỏng dòng")
    void normal_sttValueIsNeverValidated() throws Exception {
        byte[] file = xlsx(new String[]{"STT", "Mã người dùng", "Tên người dùng", "Email"}, List.of(
                new String[]{"abc", "SV001", "Nguyễn Văn A", "nva@example.com"},
                new String[]{"", "SV002", "Trần Thị B", "ttb@example.com"},
                new String[]{"1", "SV003", "Lê C", "lc@example.com"}));

        BulkImportResponse res = service.bulkImportNormalUsers(xlsxZip(file));

        assertEquals(3, res.getSuccessCount());
        assertEquals(0, res.getFailureCount());
        assertEquals(List.of(1, 2, 3), res.getResults().stream().map(BulkImportRowResult::getSequenceNo).toList());
    }

    @Test
    @DisplayName("Có dòng trống giữa file: dòng trống bị bỏ qua nên sequenceNo vẫn liên tục 1, 2, 3 (= rowIndex - 1)")
    void normal_blankRowInMiddle_sequenceStaysContiguous() throws Exception {
        List<String[]> rows = new ArrayList<>();
        rows.add(new String[]{"1", "SV001", "Nguyễn Văn A", "nva@example.com"});
        rows.add(null);
        rows.add(new String[]{"2", "SV002", "Trần Thị B", "ttb@example.com"});
        rows.add(new String[]{"3", "SV003", "Lê C", "lc@example.com"});
        byte[] file = xlsx(new String[]{"Số thứ tự", "Mã người dùng", "Tên người dùng", "Email"}, rows);

        BulkImportResponse res = service.bulkImportNormalUsers(xlsxZip(file));

        assertEquals(3, res.getTotalRows());
        for (BulkImportRowResult r : res.getResults()) {
            assertEquals(r.getRowIndex() - 1, r.getSequenceNo());
        }
        assertEquals(List.of(1, 2, 3), res.getResults().stream().map(BulkImportRowResult::getSequenceNo).toList());
    }

    @Test
    @DisplayName("Dòng FAILED (trùng mã trong file) cũng có sequenceNo đúng thứ tự dòng")
    void normal_failedRowAlsoGetsSequenceNo() throws Exception {
        byte[] file = xlsx(new String[]{"Số thứ tự", "Mã người dùng", "Tên người dùng", "Email"}, List.of(
                new String[]{"1", "SV001", "Nguyễn Văn A", "a@example.com"},
                new String[]{"2", "SV001", "Trần Thị B", "b@example.com"}));

        BulkImportResponse res = service.bulkImportNormalUsers(xlsxZip(file));

        assertEquals(2, res.getFailureCount());
        assertEquals(1, res.getResults().get(0).getSequenceNo());
        assertEquals(2, res.getResults().get(1).getSequenceNo());
    }

    @Test
    @DisplayName("Tiêu đề viết hoa / thừa khoảng trắng / gạch nối / chữ Đ vẫn nhận: \" MÃ  NGƯỜI-DÙNG \", \"HỌ VÀ TÊN\", \"Số_thứ_tự\"")
    void normal_headerNormalization_caseSpacesAndDashes() throws Exception {
        byte[] file = xlsx(new String[]{"Số_thứ_tự", " MÃ  NGƯỜI-DÙNG ", "HỌ VÀ TÊN", "EMAIL"}, normalRows());

        BulkImportResponse res = service.bulkImportNormalUsers(xlsxZip(file));

        assertEquals(2, res.getSuccessCount());
    }

    @Test
    @DisplayName("Người dùng thường thiếu cột bắt buộc -> thông báo tiếng Việt nêu 3 cột, kèm tên cũ")
    void normal_missingColumn_vietnameseMessage() throws Exception {
        byte[] file = xlsx(new String[]{"Số thứ tự", "Mã người dùng", "Tên người dùng"},
                List.<String[]>of(new String[]{"1", "SV900", "Thiếu Email"}));

        IllegalArgumentException ex = assertThrows(IllegalArgumentException.class,
                () -> service.bulkImportNormalUsers(xlsxZip(file)));

        assertTrue(ex.getMessage().contains("thiếu cột bắt buộc"), ex.getMessage());
        assertTrue(ex.getMessage().contains("Mã người dùng, Tên người dùng, Email"), ex.getMessage());
        assertTrue(ex.getMessage().contains("user_code, full_name, email"), ex.getMessage());
    }

    // ------------------------------------------------------------------ luồng cán bộ

    @Test
    @DisplayName("Cán bộ: tiêu đề tiếng Việt (Mã nhân viên, Tên người dùng, Email, Vai trò) + Số thứ tự -> nạp được, sequenceNo từ 1")
    void staff_vietnameseHeaders_withStt() throws Exception {
        byte[] file = xlsx(new String[]{"Số thứ tự", "Mã nhân viên", "Tên người dùng", "Email", "Vai trò"}, List.of(
                new String[]{"1", "SO001", "Nguyễn Văn An", "nva@fpt.edu.vn", "GUARD"},
                new String[]{"2", "FM001", "Trần Thị Bình", "ttb@fpt.edu.vn", "FACILITY_MANAGER"}));

        BulkImportResponse res = service.bulkImportStaffUsers(xlsxZip(file));

        assertEquals(2, res.getSuccessCount());
        assertEquals("SO001", res.getResults().get(0).getUserCode());
        assertEquals("Nguyễn Văn An", res.getResults().get(0).getFullName());
        assertEquals("GUARD", res.getResults().get(0).getRole());
        assertEquals(1, res.getResults().get(0).getSequenceNo());
        assertEquals(2, res.getResults().get(0).getRowIndex());
        assertEquals(2, res.getResults().get(1).getSequenceNo());
    }

    @Test
    @DisplayName("Cán bộ: tiêu đề tiếng Anh cũ, không có cột STT -> vẫn nạp được")
    void staff_legacyEnglishHeaders_withoutStt() throws Exception {
        byte[] file = xlsx(new String[]{"user_code", "full_name", "email", "role"}, List.<String[]>of(
                new String[]{"SO001", "Nguyễn Văn An", "nva@fpt.edu.vn", "GUARD"}));

        BulkImportResponse res = service.bulkImportStaffUsers(xlsxZip(file));

        assertEquals(1, res.getSuccessCount());
        assertEquals(1, res.getResults().get(0).getSequenceNo());
    }

    @Test
    @DisplayName("Cán bộ thiếu cột Vai trò -> thông báo tiếng Việt nêu 4 cột, kèm tên cũ")
    void staff_missingRole_vietnameseMessage() throws Exception {
        byte[] file = xlsx(new String[]{"Số thứ tự", "Mã nhân viên", "Tên người dùng", "Email"},
                List.<String[]>of(new String[]{"1", "SO900", "Thiếu Vai Trò", "so900@fpt.edu.vn"}));

        IllegalArgumentException ex = assertThrows(IllegalArgumentException.class,
                () -> service.bulkImportStaffUsers(xlsxZip(file)));

        assertTrue(ex.getMessage().contains("thiếu cột bắt buộc"), ex.getMessage());
        assertTrue(ex.getMessage().contains("Mã nhân viên, Tên người dùng, Email, Vai trò"), ex.getMessage());
        assertTrue(ex.getMessage().contains("user_code, full_name, email, role"), ex.getMessage());
    }

    // ------------------------------------------------------------------ CSV (UTF-8 có / không BOM)

    @Test
    @DisplayName("CSV tiêu đề tiếng Việt có dấu: đọc đúng cả khi không BOM và khi có BOM UTF-8")
    void csv_vietnameseHeaders_withAndWithoutBom() throws Exception {
        String csv = "Số thứ tự,Mã người dùng,Tên người dùng,Email\n"
                + "1,SV001,Nguyễn Văn A,nva@example.com\n"
                + "2,SV002,Trần Thị B,ttb@example.com\n";
        byte[] plain = csv.getBytes(StandardCharsets.UTF_8);
        byte[] withBom = ("﻿" + csv).getBytes(StandardCharsets.UTF_8);

        for (byte[] content : List.of(plain, withBom)) {
            BulkImportResponse res = service.bulkImportNormalUsers(zip("metadata.csv", content));

            assertEquals(2, res.getSuccessCount());
            assertEquals("SV001", res.getResults().get(0).getUserCode());
            assertEquals("Nguyễn Văn A", res.getResults().get(0).getFullName());
            assertEquals(1, res.getResults().get(0).getSequenceNo());
            assertEquals(2, res.getResults().get(1).getSequenceNo());
        }
    }

    // ------------------------------------------------------------------ chuẩn hoá tiêu đề

    @Test
    @DisplayName("normalizeHeader: bỏ dấu, đ/Đ -> d, chữ thường, bỏ khoảng trắng, \"_\" và \"-\"")
    void normalizeHeader_cases() {
        assertEquals("manguoidung", UserBulkImportService.normalizeHeader("Mã người dùng"));
        assertEquals("manhanvien", UserBulkImportService.normalizeHeader("Mã nhân viên"));
        assertEquals("tennguoidung", UserBulkImportService.normalizeHeader("Tên người dùng"));
        assertEquals("sothutu", UserBulkImportService.normalizeHeader("Số thứ tự"));
        assertEquals("vaitro", UserBulkImportService.normalizeHeader("Vai trò"));
        assertEquals("usercode", UserBulkImportService.normalizeHeader("user_code"));
        assertEquals("fullname", UserBulkImportService.normalizeHeader(" Full-Name "));
        assertEquals("dd", UserBulkImportService.normalizeHeader("Đđ"));
        assertEquals("manguoidung", UserBulkImportService.normalizeHeader("Mã người dùng"));
        assertEquals("", UserBulkImportService.normalizeHeader(null));
    }

    // ------------------------------------------------------------------ file mẫu tải về

    private static List<String> headerRow(byte[] xlsx) throws Exception {
        try (Workbook wb = WorkbookFactory.create(new ByteArrayInputStream(xlsx))) {
            Row header = wb.getSheetAt(0).getRow(0);
            DataFormatter f = new DataFormatter();
            List<String> cols = new ArrayList<>();
            for (Cell cell : header) {
                cols.add(f.formatCellValue(cell));
            }
            return cols;
        }
    }

    private static List<String> firstColumn(byte[] xlsx, int fromRow, int toRowInclusive) throws Exception {
        try (Workbook wb = WorkbookFactory.create(new ByteArrayInputStream(xlsx))) {
            DataFormatter f = new DataFormatter();
            List<String> values = new ArrayList<>();
            for (int r = fromRow; r <= toRowInclusive; r++) {
                values.add(f.formatCellValue(wb.getSheetAt(0).getRow(r).getCell(0)));
            }
            return values;
        }
    }

    private UserService userServiceForTemplates() {
        // Chỉ dùng hai hàm sinh file mẫu (không đụng dependency nào) nên gọi code thật trên mock
        return mock(UserService.class, CALLS_REAL_METHODS);
    }

    @Test
    @DisplayName("File mẫu người dùng thường: cột đầu là Số thứ tự (1, 2), các cột còn lại tiếng Việt, và nạp lại được chính file mẫu")
    void normalTemplate_hasSttFirst_andRoundTrips() throws Exception {
        byte[] template = userServiceForTemplates().generateSampleExcel();

        assertEquals(List.of("Số thứ tự", "Mã người dùng", "Tên người dùng", "Email"), headerRow(template));
        assertEquals(List.of("1", "2"), firstColumn(template, 1, 2));

        BulkImportResponse res = service.bulkImportNormalUsers(xlsxZip(template));
        assertEquals(2, res.getSuccessCount());
        assertEquals("SV001", res.getResults().get(0).getUserCode());
        assertEquals(1, res.getResults().get(0).getSequenceNo());
    }

    @Test
    @DisplayName("File mẫu cán bộ: cột đầu là Số thứ tự (1..4), các cột còn lại tiếng Việt, và nạp lại được 4 dòng ví dụ")
    void staffTemplate_hasSttFirst_andRoundTrips() throws Exception {
        byte[] template = userServiceForTemplates().generateSampleStaffExcel();

        assertEquals(List.of("Số thứ tự", "Mã nhân viên", "Tên người dùng", "Email", "Vai trò"), headerRow(template));
        assertEquals(List.of("1", "2", "3", "4"), firstColumn(template, 1, 4));

        BulkImportResponse res = service.bulkImportStaffUsers(xlsxZip(template));
        // 4 dòng ví dụ hợp lệ + 1 dòng CHÚ THÍCH (không có vai trò) bị từ chối như trước đây
        assertEquals(4, res.getSuccessCount());
        assertEquals("SO001", res.getResults().get(0).getUserCode());
        assertEquals("GUARD", res.getResults().get(0).getRole());
        assertEquals(1, res.getResults().get(0).getSequenceNo());
        assertEquals(4, res.getResults().get(3).getSequenceNo());
    }
}
