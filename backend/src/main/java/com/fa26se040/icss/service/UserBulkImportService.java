package com.fa26se040.icss.service;

import com.fa26se040.icss.config.TechnicalDefaults;
import com.fa26se040.icss.dto.BulkImportResponse;
import com.fa26se040.icss.dto.BulkImportRowResult;
import com.fa26se040.icss.context.AuditContext;
import com.fa26se040.icss.dto.accesscontrol.snapshot.ImportBatchAuditSnapshot;
import com.fa26se040.icss.enums.AuditAction;
import com.fa26se040.icss.enums.AuditTargetType;
import com.fa26se040.icss.enums.Role;
import com.fa26se040.icss.exception.MaxRecordsExceededException;
import com.fa26se040.icss.util.StringNormalizer;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.apache.poi.ss.usermodel.Cell;
import org.apache.poi.ss.usermodel.DataFormatter;
import org.apache.poi.ss.usermodel.Row;
import org.apache.poi.ss.usermodel.Sheet;
import org.apache.poi.ss.usermodel.Workbook;
import org.apache.poi.ss.usermodel.WorkbookFactory;
import org.springframework.stereotype.Service;
import org.springframework.web.multipart.MultipartFile;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.text.Normalizer;
import java.util.*;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

@Service
@RequiredArgsConstructor
@Slf4j
public class UserBulkImportService {

    public static final List<Role> SYSTEM_ROLES = List.of(
            Role.ADMIN,
            Role.FACILITY_MANAGER,
            Role.GUARD
    );

    public static final List<Role> STAFF_ALLOWED_ROLES = List.of(
            Role.FACILITY_MANAGER,
            Role.GUARD
    );

    private static final java.util.regex.Pattern FM_STAFF_CODE_PATTERN = java.util.regex.Pattern.compile("^FM\\d{3}$");
    private static final java.util.regex.Pattern SO_STAFF_CODE_PATTERN = java.util.regex.Pattern.compile("^SO\\d{3}$");

    private static final String DATA_FOR_RANDOM_STRING = "abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789!@#$%^&*()-_=+";
    private final SecureRandom random = new SecureRandom();

    private final UserBulkImportHelper userBulkImportHelper;
    private final SystemConfigService systemConfigService;

    @org.springframework.beans.factory.annotation.Value("${icss.technical.user-bulk-import-max-rows:200}")
    private int userBulkImportMaxRows = TechnicalDefaults.USER_BULK_IMPORT_MAX_ROWS;

    /** PR-AUDIT: field injection để giữ constructor (test dựng service bằng tay); null thì không ghi audit. */
    @Autowired(required = false)
    private AuditService auditService;

    /** Field injection như auditService (giữ constructor cho test dựng tay); null thì không báo. */
    @Autowired(required = false)
    private AiFaceCacheRefreshNotifier aiFaceCacheRefreshNotifier;

    private static class ParsedMetadata {
        final List<String[]> rows;
        final String sourceFileName;

        ParsedMetadata(List<String[]> rows, String sourceFileName) {
            this.rows = rows;
            this.sourceFileName = sourceFileName;
        }
    }

    /** Vị trí các cột trong dòng tiêu đề; -1 = không có cột đó. Cột STT không được đọc nên không lưu. */
    private static class ImportColumns {
        int userCode = -1;
        int fullName = -1;
        int email = -1;
        int role = -1;
    }

    private static final Set<String> USER_CODE_HEADERS = Set.of(
            "usercode", "code", "manguoidung", "mscanbo", "msnv", "manhanvien");
    private static final Set<String> FULL_NAME_HEADERS = Set.of("fullname", "name", "hovaten", "tennguoidung");
    private static final Set<String> EMAIL_HEADERS = Set.of("email");
    private static final Set<String> ROLE_HEADERS = Set.of("role", "vaitro", "quyen");
    /** Cột số thứ tự trong file mẫu: tuỳ chọn, không kiểm tra giá trị, bỏ qua khi đọc. */
    private static final Set<String> SEQUENCE_HEADERS = Set.of("sothutu", "stt");

    /**
     * Chuẩn hoá tiêu đề cột trước khi so: bỏ dấu tiếng Việt (đ/Đ -> d), chữ thường, bỏ mọi khoảng trắng, "_" và "-".
     * Ví dụ "Mã người dùng" -> "manguoidung", "user_code" -> "usercode".
     */
    static String normalizeHeader(String raw) {
        if (raw == null) return "";
        String s = raw.replace('đ', 'd').replace('Đ', 'D');
        s = Normalizer.normalize(s, Normalizer.Form.NFD).replaceAll("\\p{M}+", "");
        return s.toLowerCase(Locale.ROOT).replaceAll("[\\s_\\-\\u00A0\\uFEFF]+", "");
    }

    private static ImportColumns resolveColumns(String[] headers) {
        ImportColumns cols = new ImportColumns();
        for (int i = 0; i < headers.length; i++) {
            String h = normalizeHeader(headers[i]);
            if (SEQUENCE_HEADERS.contains(h)) {
                continue;
            } else if (USER_CODE_HEADERS.contains(h)) {
                cols.userCode = i;
            } else if (FULL_NAME_HEADERS.contains(h)) {
                cols.fullName = i;
            } else if (EMAIL_HEADERS.contains(h)) {
                cols.email = i;
            } else if (ROLE_HEADERS.contains(h)) {
                cols.role = i;
            }
        }
        return cols;
    }

    /** STT = thứ tự dòng dữ liệu trong file (dòng đầu dưới tiêu đề = 1) = rowIndex - 1; rowIndex giữ nguyên cho log. */
    private static void assignSequenceNumbers(List<BulkImportRowResult> results) {
        for (BulkImportRowResult r : results) {
            r.setSequenceNo(r.getRowIndex() - 1);
        }
    }

    private static class ZipImageEntry {
        final String fileName;
        final byte[] bytes;

        ZipImageEntry(String fileName, byte[] bytes) {
            this.fileName = fileName;
            this.bytes = bytes;
        }
    }

    /**
     * LUỒNG NẠP RIÊNG CHO NGƯỜI DÙNG THƯỜNG:
     * - Chỉ chấp nhận nạp tài khoản người dùng thường (Role.NORMAL_USER).
     * - Cần 3 cột: user_code, full_name, email.
     * - Nếu file có cột role và giá trị khác NORMAL_USER (ví dụ GUARD, ADMIN, FACILITY_MANAGER) -> Từ chối dòng đó.
     * - Hỗ trợ cả file Excel (.xlsx / .xls) và file CSV (.csv) trong file ZIP.
     */
    public BulkImportResponse bulkImportNormalUsers(MultipartFile zipFile) {
        validateZipFile(zipFile);
        File tempZip = createTempZipFile(zipFile);
        // PR-AUDIT: mọi audit của lô (IMPORT + CREATE từng tài khoản + REGISTER_FACE) dùng correlation_id = importBatchId
        UUID previousCorrelation = AuditContext.getCorrelationId();

        try {
            try (ZipFile zf = new ZipFile(tempZip)) {
                ParsedMetadata metadata = extractMetadata(zf);
                List<String[]> rows = metadata.rows;
                int dataRowCount = rows.size() - 1;
                if (dataRowCount <= 0) {
                    throw new IllegalArgumentException("File dữ liệu không có bản ghi người dùng nào.");
                }
                checkRowLimit(dataRowCount);

                String[] headers = rows.get(0);
                ImportColumns cols = resolveColumns(headers);
                int colUserCode = cols.userCode;
                int colFullName = cols.fullName;
                int colEmail = cols.email;
                int colRole = cols.role;

                if (colUserCode == -1 || colFullName == -1 || colEmail == -1) {
                    throw new IllegalArgumentException("File metadata thiếu cột bắt buộc. Luồng người dùng thường cần đủ 3 cột: Mã người dùng, Tên người dùng, Email (vẫn nhận tiêu đề cũ: user_code, full_name, email). Cột Số thứ tự là tuỳ chọn.");
                }

                Map<String, ZipImageEntry> imageMap = extractImagesFromZip(zf);

                // Đếm trùng lặp trong nội bộ file
                Map<String, Integer> codeCountsInFile = new HashMap<>();
                Map<String, Integer> emailCountsInFile = new HashMap<>();
                for (int i = 1; i < rows.size(); i++) {
                    String[] tokens = rows.get(i);
                    String rawCode = (colUserCode < tokens.length) ? tokens[colUserCode] : "";
                    String rawEmail = (colEmail < tokens.length) ? tokens[colEmail] : "";
                    String userCode = StringNormalizer.normCode(rawCode);
                    String email = StringNormalizer.normEmail(rawEmail);
                    if (!userCode.isBlank()) codeCountsInFile.merge(userCode, 1, Integer::sum);
                    if (!email.isBlank()) emailCountsInFile.merge(email, 1, Integer::sum);
                }

                UUID importBatchId = UUID.randomUUID();
                AuditContext.setCorrelationId(importBatchId);
                log.info("Bulk import normal users batch {} started from {}, file: {}",
                        importBatchId, metadata.sourceFileName, zipFile.getOriginalFilename());

                List<BulkImportRowResult> rowResults = new ArrayList<>();
                int successCount = 0;
                int failureCount = 0;

                for (int i = 1; i < rows.size(); i++) {
                    int rowIndex = i + 1;
                    String[] tokens = rows.get(i);
                    String rawUserCode = (colUserCode < tokens.length) ? tokens[colUserCode] : "";
                    String rawFullName = (colFullName < tokens.length) ? tokens[colFullName] : "";
                    String rawEmail = (colEmail < tokens.length) ? tokens[colEmail] : "";
                    String rawRole = (colRole != -1 && colRole < tokens.length) ? tokens[colRole].trim() : "";

                    String userCode = StringNormalizer.normCode(rawUserCode);
                    String fullName = StringNormalizer.normName(rawFullName);
                    String email = StringNormalizer.normEmail(rawEmail);

                    // Kiểm tra vai trò: Luồng người dùng thường từ chối vai trò cán bộ
                    if (!rawRole.isBlank()) {
                        try {
                            Role parsedRole = Role.valueOf(rawRole.toUpperCase());
                            if (SYSTEM_ROLES.contains(parsedRole)) {
                                failureCount++;
                                rowResults.add(BulkImportRowResult.builder()
                                        .rowIndex(rowIndex)
                                        .userCode(userCode)
                                        .fullName(fullName)
                                        .email(email)
                                        .role(rawRole)
                                        .status("FAILED")
                                        .errorMessage("Luồng Người dùng thường không cho phép vai trò cán bộ (" + rawRole + "). Vui lòng sử dụng tính năng 'Nạp cán bộ / bảo vệ'.")
                                        .build());
                                continue;
                            }
                        } catch (IllegalArgumentException ex) {
                            failureCount++;
                            rowResults.add(BulkImportRowResult.builder()
                                    .rowIndex(rowIndex)
                                    .userCode(userCode)
                                    .fullName(fullName)
                                    .email(email)
                                    .role(rawRole)
                                    .status("FAILED")
                                    .errorMessage("Giá trị vai trò không hợp lệ: " + rawRole)
                                    .build());
                            continue;
                        }
                    }

                    List<String> inDuplicateErrors = new ArrayList<>();
                    if (!userCode.isBlank() && codeCountsInFile.getOrDefault(userCode, 0) > 1) {
                        inDuplicateErrors.add("Mã người dùng bị trùng lặp trong file import");
                    }
                    if (!email.isBlank() && emailCountsInFile.getOrDefault(email, 0) > 1) {
                        inDuplicateErrors.add("Email bị trùng lặp trong file import");
                    }
                    if (!inDuplicateErrors.isEmpty()) {
                        failureCount++;
                        rowResults.add(BulkImportRowResult.builder()
                                .rowIndex(rowIndex)
                                .userCode(userCode)
                                .fullName(fullName)
                                .email(email)
                                .role(Role.NORMAL_USER.name())
                                .status("FAILED")
                                .errorMessage(String.join(". ", inDuplicateErrors))
                                .build());
                        continue;
                    }

                    ZipImageEntry imgEntry = imageMap.get(userCode.toLowerCase());
                    byte[] imgBytes = imgEntry != null ? imgEntry.bytes : null;
                    String imgFileName = imgEntry != null ? imgEntry.fileName : userCode + ".jpg";
                    String tempPassword = newTemporaryPassword();

                    BulkImportRowResult result = userBulkImportHelper.processSingleRow(
                            rowIndex, userCode, fullName, email, Role.NORMAL_USER, importBatchId, imgBytes, imgFileName, tempPassword
                    );

                    if ("SUCCESS".equalsIgnoreCase(result.getStatus())) {
                        successCount++;
                    } else {
                        failureCount++;
                    }
                    rowResults.add(result);
                }
                assignSequenceNumbers(rowResults);
                notifyFaceCacheAfterImport(successCount);

                log.info("Bulk import normal users batch {} finished: total={}, success={}, failed={}",
                        importBatchId, dataRowCount, successCount, failureCount);
                recordImportAudit("NORMAL", zipFile.getOriginalFilename(), importBatchId, dataRowCount, successCount, failureCount);

                return BulkImportResponse.builder()
                        .importBatchId(importBatchId)
                        .totalRows(dataRowCount)
                        .successCount(successCount)
                        .failureCount(failureCount)
                        .results(rowResults)
                        .build();
            } catch (IOException e) {
                log.error("Lỗi khi đọc file ZIP: {}", e.getMessage(), e);
                throw new IllegalArgumentException("Không thể đọc file ZIP: " + e.getMessage());
            }
        } finally {
            restoreCorrelation(previousCorrelation);
            cleanupTempZip(tempZip);
        }
    }

    /**
     * LUỒNG NẠP RIÊNG CHO TÀI KHOẢN HỆ THỐNG (CÁN BỘ / BẢO VỆ):
     * - Bắt buộc có đủ 4 cột: user_code, full_name, email, role.
     * - Cột role bắt buộc có giá trị và chỉ chấp nhận: GUARD, FACILITY_MANAGER.
     * - Từ chối NORMAL_USER, ADMIN hoặc để trống role.
     * - Hỗ trợ cả file Excel (.xlsx / .xls) và file CSV (.csv) trong file ZIP.
     */
    public BulkImportResponse bulkImportStaffUsers(MultipartFile zipFile) {
        validateZipFile(zipFile);
        File tempZip = createTempZipFile(zipFile);
        // PR-AUDIT: mọi audit của lô (IMPORT + CREATE từng tài khoản + REGISTER_FACE) dùng correlation_id = importBatchId
        UUID previousCorrelation = AuditContext.getCorrelationId();

        try {
            try (ZipFile zf = new ZipFile(tempZip)) {
                ParsedMetadata metadata = extractMetadata(zf);
                List<String[]> rows = metadata.rows;
                int dataRowCount = rows.size() - 1;
                if (dataRowCount <= 0) {
                    throw new IllegalArgumentException("File dữ liệu không có bản ghi cán bộ nào.");
                }
                checkRowLimit(dataRowCount);

                String[] headers = rows.get(0);
                ImportColumns cols = resolveColumns(headers);
                int colUserCode = cols.userCode;
                int colFullName = cols.fullName;
                int colEmail = cols.email;
                int colRole = cols.role;

                if (colUserCode == -1 || colFullName == -1 || colEmail == -1 || colRole == -1) {
                    throw new IllegalArgumentException("File metadata thiếu cột bắt buộc. Luồng cán bộ / bảo vệ cần đủ 4 cột: Mã nhân viên, Tên người dùng, Email, Vai trò (vẫn nhận tiêu đề cũ: user_code, full_name, email, role). Cột Số thứ tự là tuỳ chọn.");
                }

                Map<String, ZipImageEntry> imageMap = extractImagesFromZip(zf);

                // Đếm trùng lặp trong nội bộ file
                Map<String, Integer> codeCountsInFile = new HashMap<>();
                Map<String, Integer> emailCountsInFile = new HashMap<>();
                for (int i = 1; i < rows.size(); i++) {
                    String[] tokens = rows.get(i);
                    String rawCode = (colUserCode < tokens.length) ? tokens[colUserCode] : "";
                    String rawEmail = (colEmail < tokens.length) ? tokens[colEmail] : "";
                    String userCode = StringNormalizer.normCode(rawCode);
                    String email = StringNormalizer.normEmail(rawEmail);
                    if (!userCode.isBlank()) codeCountsInFile.merge(userCode, 1, Integer::sum);
                    if (!email.isBlank()) emailCountsInFile.merge(email, 1, Integer::sum);
                }

                UUID importBatchId = UUID.randomUUID();
                AuditContext.setCorrelationId(importBatchId);
                log.info("Bulk import staff users batch {} started from {}, file: {}",
                        importBatchId, metadata.sourceFileName, zipFile.getOriginalFilename());

                List<BulkImportRowResult> rowResults = new ArrayList<>();
                int successCount = 0;
                int failureCount = 0;

                for (int i = 1; i < rows.size(); i++) {
                    int rowIndex = i + 1;
                    String[] tokens = rows.get(i);
                    String rawUserCode = (colUserCode < tokens.length) ? tokens[colUserCode] : "";
                    String rawFullName = (colFullName < tokens.length) ? tokens[colFullName] : "";
                    String rawEmail = (colEmail < tokens.length) ? tokens[colEmail] : "";
                    String rawRole = (colRole < tokens.length) ? tokens[colRole].trim() : "";

                    String userCode = StringNormalizer.normCode(rawUserCode);
                    String fullName = StringNormalizer.normName(rawFullName);
                    String email = StringNormalizer.normEmail(rawEmail);

                    if (rawRole.isBlank()) {
                        failureCount++;
                        rowResults.add(BulkImportRowResult.builder()
                                .rowIndex(rowIndex)
                                .userCode(userCode)
                                .fullName(fullName)
                                .email(email)
                                .role(null)
                                .status("FAILED")
                                .errorMessage("Cột role không được để trống cho tài khoản hệ thống")
                                .build());
                        continue;
                    }

                    Role targetRole;
                    try {
                        targetRole = Role.valueOf(rawRole.toUpperCase());
                    } catch (IllegalArgumentException ex) {
                        targetRole = null;
                    }

                    if (targetRole == Role.ADMIN) {
                        failureCount++;
                        rowResults.add(BulkImportRowResult.builder()
                                .rowIndex(rowIndex)
                                .userCode(userCode)
                                .fullName(fullName)
                                .email(email)
                                .role(rawRole)
                                .status("FAILED")
                                .errorMessage("Hệ thống chỉ cho phép duy nhất 1 Quản trị viên (ADMIN). Không thể nạp tài khoản Quản trị viên.")
                                .build());
                        continue;
                    }

                    if (targetRole == null || !STAFF_ALLOWED_ROLES.contains(targetRole)) {
                        failureCount++;
                        rowResults.add(BulkImportRowResult.builder()
                                .rowIndex(rowIndex)
                                .userCode(userCode)
                                .fullName(fullName)
                                .email(email)
                                .role(rawRole)
                                .status("FAILED")
                                .errorMessage("Vai trò không hợp lệ cho tài khoản cán bộ (chỉ chấp nhận: GUARD, FACILITY_MANAGER). Không chấp nhận NORMAL_USER hoặc ADMIN.")
                                .build());
                        continue;
                    }

                    String staffCodeFormatError = validateStaffCodeFormatForRole(userCode, targetRole);
                    if (staffCodeFormatError != null) {
                        failureCount++;
                        rowResults.add(BulkImportRowResult.builder()
                                .rowIndex(rowIndex)
                                .userCode(userCode)
                                .fullName(fullName)
                                .email(email)
                                .role(targetRole.name())
                                .status("FAILED")
                                .errorMessage(staffCodeFormatError)
                                .build());
                        continue;
                    }

                    List<String> inDuplicateErrors = new ArrayList<>();
                    if (!userCode.isBlank() && codeCountsInFile.getOrDefault(userCode, 0) > 1) {
                        inDuplicateErrors.add("Mã người dùng bị trùng lặp trong file import");
                    }
                    if (!email.isBlank() && emailCountsInFile.getOrDefault(email, 0) > 1) {
                        inDuplicateErrors.add("Email bị trùng lặp trong file import");
                    }
                    if (!inDuplicateErrors.isEmpty()) {
                        failureCount++;
                        rowResults.add(BulkImportRowResult.builder()
                                .rowIndex(rowIndex)
                                .userCode(userCode)
                                .fullName(fullName)
                                .email(email)
                                .role(targetRole.name())
                                .status("FAILED")
                                .errorMessage(String.join(". ", inDuplicateErrors))
                                .build());
                        continue;
                    }

                    ZipImageEntry imgEntry = imageMap.get(userCode.toLowerCase());
                    byte[] imgBytes = imgEntry != null ? imgEntry.bytes : null;
                    String imgFileName = imgEntry != null ? imgEntry.fileName : userCode + ".jpg";
                    String tempPassword = newTemporaryPassword();

                    BulkImportRowResult result = userBulkImportHelper.processSingleRow(
                            rowIndex, userCode, fullName, email, targetRole, importBatchId, imgBytes, imgFileName, tempPassword
                    );

                    if ("SUCCESS".equalsIgnoreCase(result.getStatus())) {
                        successCount++;
                    } else {
                        failureCount++;
                    }
                    rowResults.add(result);
                }
                assignSequenceNumbers(rowResults);
                notifyFaceCacheAfterImport(successCount);

                log.info("Bulk import staff users batch {} finished: total={}, success={}, failed={}",
                        importBatchId, dataRowCount, successCount, failureCount);
                recordImportAudit("STAFF", zipFile.getOriginalFilename(), importBatchId, dataRowCount, successCount, failureCount);

                return BulkImportResponse.builder()
                        .importBatchId(importBatchId)
                        .totalRows(dataRowCount)
                        .successCount(successCount)
                        .failureCount(failureCount)
                        .results(rowResults)
                        .build();
            } catch (IOException e) {
                log.error("Lỗi khi đọc file ZIP: {}", e.getMessage(), e);
                throw new IllegalArgumentException("Không thể đọc file ZIP: " + e.getMessage());
            }
        } finally {
            restoreCorrelation(previousCorrelation);
            cleanupTempZip(tempZip);
        }
    }

    private static String validateStaffCodeFormatForRole(String userCode, Role role) {
        if (userCode == null || userCode.isBlank()) {
            return null;
        }
        if (role == Role.FACILITY_MANAGER && !FM_STAFF_CODE_PATTERN.matcher(userCode).matches()) {
            return "Mã cán bộ Quản lý cơ sở vật chất phải có định dạng FM + 3 chữ số (ví dụ: FM001)";
        }
        if (role == Role.GUARD && !SO_STAFF_CODE_PATTERN.matcher(userCode).matches()) {
            return "Mã cán bộ Bảo vệ phải có định dạng SO + 3 chữ số (ví dụ: SO001)";
        }
        return null;
    }

    /**
     * UI-19: giới hạn số dòng đọc từ cấu hình USER_BULK_IMPORT_MAX_ROWS mỗi lần nạp (không cache trong service),
     * sửa trên màn System Configuration có hiệu lực ngay. Thiếu key / sai kiểu -> SystemConfigService trả mặc định 200.
     */
    private void checkRowLimit(int dataRowCount) {
        int maxRows = userBulkImportMaxRows;
        if (dataRowCount > maxRows) {
            throw new MaxRecordsExceededException("File dữ liệu chứa " + dataRowCount + " bản ghi, vượt quá số lượng tối đa "
                    + maxRows + " bản ghi cho phép.");
        }
    }

    /**
     * Mỗi dòng import commit trong transaction REQUIRES_NEW riêng (UserBulkImportHelper); luồng nạp bên ngoài không có
     * transaction. Gọi sau vòng lặp: các dòng thành công đã commit, nên báo AI nạp lại kho khuôn mặt MỘT lần cho cả lô
     * (không báo theo từng dòng). Không dòng nào thành công thì không báo. Gọi trước khi ghi audit IMPORT để lỗi audit
     * không chặn việc báo. Nếu nơi gọi có transaction bao ngoài thì notifier tự hoãn tới sau commit của transaction đó.
     */
    private void notifyFaceCacheAfterImport(int successCount) {
        if (successCount > 0 && aiFaceCacheRefreshNotifier != null) {
            aiFaceCacheRefreshNotifier.notifyAfterCommit();
        }
    }

    /** PR-AUDIT (B3): IMPORT / USER_IMPORT_BATCH — người import, tên file, luồng, tổng / thành công / thất bại. */
    private void recordImportAudit(String flow, String fileName, UUID batchId, int total, int success, int failure) {
        if (auditService == null) {
            return;
        }
        auditService.record(AuditTargetType.USER_IMPORT_BATCH, AuditAction.IMPORT, batchId.toString(), null, null,
                null, ImportBatchAuditSnapshot.imported(flow, fileName, total, success, failure), null,
                auditService.resolveCurrentActor("USER_BULK_IMPORT"));
    }

    private static void restoreCorrelation(UUID previous) {
        if (previous != null) {
            AuditContext.setCorrelationId(previous);
        } else {
            AuditContext.clearCorrelationId();
        }
    }

    private void validateZipFile(MultipartFile zipFile) {
        if (zipFile == null || zipFile.isEmpty()) {
            throw new IllegalArgumentException("Vui lòng chọn file ZIP để nạp dữ liệu.");
        }
        String originalFilename = zipFile.getOriginalFilename();
        if (originalFilename == null || !originalFilename.toLowerCase().endsWith(".zip")) {
            throw new IllegalArgumentException("Định dạng file không hợp lệ. Chỉ chấp nhận file nén .zip.");
        }
    }

    private File createTempZipFile(MultipartFile zipFile) {
        try {
            File tempZip = File.createTempFile("import-", ".zip");
            zipFile.transferTo(tempZip);
            return tempZip;
        } catch (IOException e) {
            log.error("Lỗi khi tạo/ghi file ZIP tạm: {}", e.getMessage(), e);
            throw new IllegalArgumentException("Không thể lưu file ZIP tải lên: " + e.getMessage());
        }
    }

    private void cleanupTempZip(File tempZip) {
        if (tempZip != null && tempZip.exists()) {
            boolean deleted = tempZip.delete();
            if (!deleted) {
                log.warn("Không thể xoá file ZIP tạm: {}", tempZip.getAbsolutePath());
            }
        }
    }

    private ParsedMetadata extractMetadata(ZipFile zf) throws IOException {
        ZipEntry excelEntry = null;
        ZipEntry csvEntry = null;

        Enumeration<? extends ZipEntry> entries = zf.entries();
        while (entries.hasMoreElements()) {
            ZipEntry entry = entries.nextElement();
            if (entry.isDirectory() || entry.getName().startsWith("__MACOSX") || entry.getName().startsWith(".")) {
                continue;
            }
            String entryName = entry.getName().replace('\\', '/');
            String fileNameOnly = entryName.contains("/") ? entryName.substring(entryName.lastIndexOf('/') + 1) : entryName;
            String lower = fileNameOnly.toLowerCase();

            if (lower.equals("metadata.xlsx") || lower.equals("metadata.xls")) {
                excelEntry = entry;
                break; // Ưu tiên cao nhất
            } else if (lower.endsWith(".xlsx") || lower.endsWith(".xls")) {
                if (excelEntry == null) excelEntry = entry;
            } else if (lower.equals("metadata.csv")) {
                if (csvEntry == null || !csvEntry.getName().toLowerCase().endsWith("metadata.csv")) {
                    csvEntry = entry;
                }
            } else if (lower.endsWith(".csv")) {
                if (csvEntry == null) csvEntry = entry;
            }
        }

        // 1. Ưu tiên đọc Excel (.xlsx/.xls) bằng Apache POI để giữ 100% tiếng Việt Unicode chuẩn
        if (excelEntry != null) {
            try (InputStream is = zf.getInputStream(excelEntry);
                 Workbook workbook = WorkbookFactory.create(is)) {
                Sheet sheet = workbook.getNumberOfSheets() > 0 ? workbook.getSheetAt(0) : null;
                if (sheet == null) {
                    throw new IllegalArgumentException("File Excel trong ZIP không có sheet dữ liệu nào.");
                }
                DataFormatter formatter = new DataFormatter();
                List<String[]> rows = new ArrayList<>();
                for (Row row : sheet) {
                    short lastCell = row.getLastCellNum();
                    if (lastCell <= 0) continue;
                    String[] cells = new String[lastCell];
                    boolean hasContent = false;
                    for (int c = 0; c < lastCell; c++) {
                        Cell cell = row.getCell(c, Row.MissingCellPolicy.RETURN_BLANK_AS_NULL);
                        String val = cell != null ? formatter.formatCellValue(cell).trim() : "";
                        if (!val.isEmpty()) hasContent = true;
                        cells[c] = val;
                    }
                    if (hasContent) {
                        rows.add(cells);
                    }
                }
                if (rows.isEmpty()) {
                    throw new IllegalArgumentException("File Excel (" + excelEntry.getName() + ") rỗng.");
                }
                log.info("Đã trích xuất metadata từ file Excel: {} ({} dòng)", excelEntry.getName(), rows.size());
                return new ParsedMetadata(rows, excelEntry.getName());
            } catch (Exception e) {
                log.error("Lỗi khi đọc file Excel từ ZIP: {}", e.getMessage(), e);
                throw new IllegalArgumentException("Không thể đọc file Excel trong ZIP: " + e.getMessage());
            }
        }

        // 2. Fallback đọc file CSV (hỗ trợ UTF-8 chuẩn và UTF-8 BOM)
        if (csvEntry != null) {
            byte[] csvBytes;
            try (InputStream is = zf.getInputStream(csvEntry)) {
                csvBytes = is.readAllBytes();
            } catch (IOException e) {
                log.error("Lỗi khi đọc file CSV từ ZIP: {}", e.getMessage(), e);
                throw new IllegalArgumentException("Không thể đọc file CSV trong file ZIP: " + e.getMessage());
            }

            String csvText = new String(csvBytes, StandardCharsets.UTF_8);
            if (csvText.startsWith("\uFEFF")) {
                csvText = csvText.substring(1);
            }

            String[] lines = csvText.split("\\r?\\n");
            List<String[]> rows = new ArrayList<>();
            for (String line : lines) {
                if (!line.trim().isEmpty()) {
                    rows.add(parseCsvLine(line));
                }
            }
            if (rows.isEmpty()) {
                throw new IllegalArgumentException("File CSV (" + csvEntry.getName() + ") rỗng.");
            }
            log.info("Đã trích xuất metadata từ file CSV: {} ({} dòng)", csvEntry.getName(), rows.size());
            return new ParsedMetadata(rows, csvEntry.getName());
        }

        throw new IllegalArgumentException("Không tìm thấy file dữ liệu (metadata.xlsx hoặc metadata.csv) trong file ZIP.");
    }

    private Map<String, ZipImageEntry> extractImagesFromZip(ZipFile zf) throws IOException {
        Map<String, ZipImageEntry> imageMap = new HashMap<>();
        Enumeration<? extends ZipEntry> entries = zf.entries();
        while (entries.hasMoreElements()) {
            ZipEntry entry = entries.nextElement();
            if (entry.isDirectory() || entry.getName().startsWith("__MACOSX") || entry.getName().startsWith(".")) {
                continue;
            }
            String entryName = entry.getName().replace('\\', '/');
            String fileNameOnly = entryName.contains("/") ? entryName.substring(entryName.lastIndexOf('/') + 1) : entryName;
            if (fileNameOnly.toLowerCase().endsWith(".jpg") || fileNameOnly.toLowerCase().endsWith(".jpeg") || fileNameOnly.toLowerCase().endsWith(".png")) {
                String baseName = fileNameOnly.contains(".") ? fileNameOnly.substring(0, fileNameOnly.lastIndexOf('.')) : fileNameOnly;
                byte[] imgBytes;
                try (InputStream is = zf.getInputStream(entry)) {
                    imgBytes = is.readAllBytes();
                }
                imageMap.put(baseName.toLowerCase(), new ZipImageEntry(fileNameOnly, imgBytes));
            }
        }
        return imageMap;
    }

    private String[] parseCsvLine(String line) {
        List<String> values = new ArrayList<>();
        StringBuilder sb = new StringBuilder();
        boolean inQuotes = false;
        for (int i = 0; i < line.length(); i++) {
            char c = line.charAt(i);
            if (c == '"') {
                inQuotes = !inQuotes;
            } else if (c == ',' && !inQuotes) {
                values.add(sb.toString().trim());
                sb.setLength(0);
            } else {
                sb.append(c);
            }
        }
        values.add(sb.toString().trim());
        return values.toArray(new String[0]);
    }

    // BE-06: mật khẩu tạm dài max(12, PASSWORD_MIN_LENGTH), có chữ + số
    private String newTemporaryPassword() {
        return generateRandomPassword(com.fa26se040.icss.util.TemporaryPasswordGenerator.lengthFor(
                systemConfigService.getInt(com.fa26se040.icss.enums.ConfigKey.PASSWORD_MIN_LENGTH)));
    }

    // BE-06: luôn có ít nhất 1 chữ cái và 1 chữ số
    private String generateRandomPassword(int length) {
        return com.fa26se040.icss.util.TemporaryPasswordGenerator.generate(length, DATA_FOR_RANDOM_STRING, random);
    }
}
