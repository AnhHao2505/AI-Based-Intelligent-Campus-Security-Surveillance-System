package com.fa26se040.icss.service;

import com.fa26se040.icss.AbstractIntegrationTest;
import com.fa26se040.icss.config.TechnicalDefaults;
import com.fa26se040.icss.dto.BulkImportResponse;
import com.fa26se040.icss.exception.MaxRecordsExceededException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.util.AopTestUtils;
import org.springframework.test.util.ReflectionTestUtils;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.UUID;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.junit.jupiter.api.Assertions.*;

/**
 * UI-19 + V191: giới hạn số dòng nạp tài khoản theo lô đọc từ @Value userBulkImportMaxRows (mặc định TechnicalDefaults = 200).
 */
class UserBulkImportRowLimitConfigTest extends AbstractIntegrationTest {

    @Autowired private UserBulkImportService bulkImportService;
    @Autowired private JdbcTemplate jdbc;

    private String suffix;

    @BeforeEach
    void setUp() {
        suffix = UUID.randomUUID().toString().substring(0, 8);
    }

    @AfterEach
    void tearDown() {
        ReflectionTestUtils.setField(bulkImportService,
                "userBulkImportMaxRows", TechnicalDefaults.USER_BULK_IMPORT_MAX_ROWS);
    }

    /** ZIP chỉ có metadata.csv: header + n dòng với role cho trước. */
    private MockMultipartFile zip(int rows, String role) throws Exception {
        StringBuilder csv = new StringBuilder("user_code,full_name,email,role\n");
        for (int i = 1; i <= rows; i++) {
            csv.append("BIL-").append(suffix).append("-").append(i).append(",")
                    .append("Bulk Row ").append(i).append(",")
                    .append("bil-").append(suffix).append("-").append(i).append("@fpt.edu.vn,")
                    .append(role).append("\n");
        }
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (ZipOutputStream zos = new ZipOutputStream(bytes)) {
            zos.putNextEntry(new ZipEntry("metadata.csv"));
            zos.write(csv.toString().getBytes(StandardCharsets.UTF_8));
            zos.closeEntry();
        }
        return new MockMultipartFile("file", "import.zip", "application/zip", bytes.toByteArray());
    }

    @Test
    @DisplayName("Đổi userBulkImportMaxRows 200 -> 5: file 6 dòng bị từ chối (message nêu 5), 5 dòng qua giới hạn — cả 2 luồng")
    void rowLimitReadFromConfigAtRuntime() throws Exception {
        ReflectionTestUtils.setField(bulkImportService, "userBulkImportMaxRows", 5);

        // Luồng người dùng thường
        MaxRecordsExceededException normal6 = assertThrows(MaxRecordsExceededException.class,
                () -> bulkImportService.bulkImportNormalUsers(zip(6, "ADMIN")));
        assertTrue(normal6.getMessage().contains("tối đa 5 "), normal6.getMessage());
        assertTrue(normal6.getMessage().contains("6"), normal6.getMessage());
        assertFalse(normal6.getMessage().contains("200"), normal6.getMessage());

        BulkImportResponse normal5 = bulkImportService.bulkImportNormalUsers(zip(5, "ADMIN"));
        assertEquals(5, normal5.getTotalRows(), "5 dòng vượt qua kiểm tra giới hạn");
        assertEquals(0, normal5.getSuccessCount());

        // Luồng cán bộ / bảo vệ
        MaxRecordsExceededException staff6 = assertThrows(MaxRecordsExceededException.class,
                () -> bulkImportService.bulkImportStaffUsers(zip(6, "")));
        assertTrue(staff6.getMessage().contains("tối đa 5 "), staff6.getMessage());

        BulkImportResponse staff5 = bulkImportService.bulkImportStaffUsers(zip(5, ""));
        assertEquals(5, staff5.getTotalRows());
        assertEquals(0, staff5.getSuccessCount());
    }

    @Test
    @DisplayName("V191: USER_BULK_IMPORT_MAX_ROWS đã gỡ khỏi DB, mặc định TechnicalDefaults (200) -> 201 dòng bị từ chối")
    void defaultLimitIs200() throws Exception {
        Integer count = jdbc.queryForObject(
                "SELECT count(*) FROM system_configurations WHERE config_key = 'USER_BULK_IMPORT_MAX_ROWS'",
                Integer.class);
        assertEquals(0, count);
        assertEquals(200, TechnicalDefaults.USER_BULK_IMPORT_MAX_ROWS);

        MaxRecordsExceededException ex = assertThrows(MaxRecordsExceededException.class,
                () -> bulkImportService.bulkImportNormalUsers(zip(201, "ADMIN")));
        assertTrue(ex.getMessage().contains("tối đa 200 "), ex.getMessage());
    }
}
