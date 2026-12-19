package com.fa26se040.icss.controller;

import com.fa26se040.icss.dto.BulkImportResponse;
import com.fa26se040.icss.dto.UserInfo;
import com.fa26se040.icss.dto.common.ApiResponse;
import com.fa26se040.icss.dto.user.NextStaffCodeResponse;
import com.fa26se040.icss.dto.user.StaffAccountCreateRequest;
import com.fa26se040.icss.dto.user.StaffAccountCreateResponse;
import com.fa26se040.icss.dto.user.UserListResponse;
import com.fa26se040.icss.dto.user.UserPageResponse;
import com.fa26se040.icss.dto.user.ImportBatchSummaryResponse;
import com.fa26se040.icss.dto.user.ImportBatchOptionResponse;
import com.fa26se040.icss.dto.user.BatchUserResponse;
import com.fa26se040.icss.dto.user.BatchDeleteResponse;
import com.fa26se040.icss.dto.user.BatchRestoreResponse;
import com.fa26se040.icss.dto.user.UserAccessLevelBulkUpdateRequest;
import com.fa26se040.icss.dto.user.UserAccessLevelBulkUpdateResponse;
import com.fa26se040.icss.dto.user.UserAccessLevelUpdateRequest;
import com.fa26se040.icss.dto.user.UserSearchResponse;
import com.fa26se040.icss.enums.Role;
import com.fa26se040.icss.service.UserService;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Sort;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;

import java.util.List;
import java.util.UUID;

@Slf4j
@RestController
@RequestMapping("/api/users")
@RequiredArgsConstructor
public class UserController {

    /**
     * Trường được phép sắp xếp ở GET /api/users (cùng cách AreaController.ALLOWED_SORT_FIELDS). Ngoài danh sách
     * (vd. password, tên không tồn tại) không được đưa vào Sort.by: tránh sắp theo cột nhạy cảm và tránh lỗi 500.
     */
    static final java.util.Set<String> ALLOWED_SORT_FIELDS = java.util.Set.of(
            "createdAt",
            "fullName",
            "userCode",
            "email"
    );
    static final Sort DEFAULT_USER_SORT = Sort.by(Sort.Direction.DESC, "createdAt");

    private final UserService userService;
    private final com.fa26se040.icss.service.UserAccessLevelBulkService userAccessLevelBulkService;

    @PostMapping(value = "/normal/bulk-import", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    @PreAuthorize("hasRole('ADMIN')")
    public ResponseEntity<ApiResponse<BulkImportResponse>> bulkImportNormalUsers(
            @RequestParam("file") MultipartFile file
    ) {
        log.info("Received request for bulk import normal users with file: {}", file.getOriginalFilename());
        BulkImportResponse response = userService.bulkImportNormalUsers(file);
        return ResponseEntity.ok(ApiResponse.success(response, "Import danh sách người dùng thành công"));
    }

    @GetMapping("/normal/bulk-import/template")
    @PreAuthorize("hasRole('ADMIN')")
    public ResponseEntity<byte[]> downloadNormalUserTemplate() {
        byte[] excelData = userService.generateSampleExcel();
        return ResponseEntity.ok()
                .header(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=\"metadata.xlsx\"")
                .contentType(MediaType.parseMediaType("application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"))
                .body(excelData);
    }

    @PostMapping(value = "/staff/bulk-import", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    @PreAuthorize("hasRole('ADMIN')")
    public ResponseEntity<ApiResponse<BulkImportResponse>> bulkImportStaffUsers(
            @RequestParam("file") MultipartFile file
    ) {
        log.info("Received request for bulk import staff users with file: {}", file.getOriginalFilename());
        BulkImportResponse response = userService.bulkImportStaffUsers(file);
        return ResponseEntity.ok(ApiResponse.success(response, "Import danh sách cán bộ/nhân viên thành công"));
    }

    @GetMapping("/staff/bulk-import/template")
    @PreAuthorize("hasRole('ADMIN')")
    public ResponseEntity<byte[]> downloadStaffUserTemplate() {
        byte[] excelData = userService.generateSampleStaffExcel();
        return ResponseEntity.ok()
                .header(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=\"metadata.xlsx\"")
                .contentType(MediaType.parseMediaType("application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"))
                .body(excelData);
    }

    @GetMapping("/staff-accounts/next-code")
    @PreAuthorize("hasRole('ADMIN')")
    public ResponseEntity<ApiResponse<NextStaffCodeResponse>> getNextStaffCode(
            @RequestParam Role role
    ) {
        NextStaffCodeResponse response = userService.getNextStaffCode(role);
        return ResponseEntity.ok(ApiResponse.success(response, "Lấy gợi ý mã cán bộ thành công"));
    }

    @PostMapping(value = "/staff-accounts", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    @PreAuthorize("hasRole('ADMIN')")
    public ResponseEntity<ApiResponse<StaffAccountCreateResponse>> createStaffAccount(
            @Valid @ModelAttribute StaffAccountCreateRequest request
    ) {
        log.info("Request received to create staff account for userCode: {}", request.getUserCode());
        StaffAccountCreateResponse response = userService.createStaffAccount(request);
        return new ResponseEntity<>(ApiResponse.created(response, "Tạo tài khoản nhân viên thành công"), HttpStatus.CREATED);
    }

    @GetMapping
    @PreAuthorize("hasAnyRole('ADMIN', 'FACILITY_MANAGER')")
    public ResponseEntity<ApiResponse<UserPageResponse>> getUsers(
            @RequestParam(required = false) String keyword,
            @RequestParam(required = false) String accountType,
            @RequestParam(required = false) Boolean isActive,
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "10") int size,
            @RequestParam(defaultValue = "createdAt,desc") String sort,
            Authentication authentication
    ) {
        int cappedSize = Math.min(Math.max(1, size), 100);
        Sort sortOrder = resolveUserSort(sort);
        Pageable pageable = PageRequest.of(Math.max(0, page), cappedSize, sortOrder);
        boolean isAdmin = authentication != null && authentication.getAuthorities().stream()
                .anyMatch(a -> a.getAuthority().equals("ROLE_ADMIN"));
        Role callerRole = isAdmin ? Role.ADMIN : Role.FACILITY_MANAGER;
        UserPageResponse result = userService.getUsers(keyword, accountType, isActive, pageable, callerRole);
        return ResponseEntity.ok(ApiResponse.success(result, "Lấy danh sách người dùng thành công"));
    }

    @GetMapping("/{code}")
    @PreAuthorize("hasRole('ADMIN')")
    public ResponseEntity<ApiResponse<UserInfo>> getUserByCode(@PathVariable String code) {
        log.info("Received request to get user by code: {}", code);
        UserInfo userInfo = userService.getUserByCode(code);
        return ResponseEntity.ok(ApiResponse.success(userInfo, "Lấy thông tin người dùng thành công"));
    }

    @PatchMapping("/{id}/toggle-active")
    @PreAuthorize("hasRole('ADMIN')")
    public ResponseEntity<ApiResponse<UserListResponse>> toggleActive(
            @PathVariable UUID id,
            Authentication authentication
    ) {
        String currentUserEmail = authentication != null ? authentication.getName() : null;
        log.info("Admin {} toggling active for user {}", currentUserEmail, id);
        UserListResponse response = userService.toggleActive(id, currentUserEmail);
        return ResponseEntity.ok(ApiResponse.success(response, "Cập nhật trạng thái người dùng thành công"));
    }

    @DeleteMapping("/{id}")
    @PreAuthorize("hasRole('ADMIN')")
    public ResponseEntity<ApiResponse<Void>> softDelete(
            @PathVariable UUID id,
            Authentication authentication
    ) {
        String currentUserEmail = authentication != null ? authentication.getName() : null;
        log.info("Admin {} soft-deleting user {}", currentUserEmail, id);
        userService.softDelete(id, currentUserEmail);
        return ResponseEntity.ok(ApiResponse.success("Xóa người dùng thành công"));
    }

    @GetMapping("/import-batches")
    @PreAuthorize("hasRole('ADMIN')")
    public ResponseEntity<ApiResponse<Page<ImportBatchSummaryResponse>>> getImportBatches(
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "10") int size
    ) {
        int cappedSize = Math.min(Math.max(1, size), 100);
        Pageable pageable = PageRequest.of(Math.max(0, page), cappedSize);
        Page<ImportBatchSummaryResponse> result = userService.getImportBatches(pageable);
        return ResponseEntity.ok(ApiResponse.success(result, "Lấy danh sách lô import thành công"));
    }

    @GetMapping("/import-batches/{batchId}")
    @PreAuthorize("hasRole('ADMIN')")
    public ResponseEntity<ApiResponse<List<BatchUserResponse>>> getBatchDetails(
            @PathVariable UUID batchId
    ) {
        log.info("Admin requested details for import batch: {}", batchId);
        List<BatchUserResponse> users = userService.getBatchDetails(batchId);
        return ResponseEntity.ok(ApiResponse.success(users, "Lấy chi tiết lô import thành công"));
    }

    @DeleteMapping("/import-batches/{batchId}")
    @PreAuthorize("hasRole('ADMIN')")
    public ResponseEntity<ApiResponse<BatchDeleteResponse>> deleteBatch(
            @PathVariable UUID batchId,
            Authentication authentication
    ) {
        String currentUserEmail = authentication != null ? authentication.getName() : null;
        log.info("Admin {} soft-deleting import batch: {}", currentUserEmail, batchId);
        BatchDeleteResponse response = userService.deleteBatch(batchId, currentUserEmail);
        return ResponseEntity.ok(ApiResponse.success(response, "Xóa lô import thành công"));
    }

    @PostMapping("/import-batches/{batchId}/restore")
    @PreAuthorize("hasRole('ADMIN')")
    public ResponseEntity<ApiResponse<BatchRestoreResponse>> restoreBatch(
            @PathVariable UUID batchId,
            Authentication authentication
    ) {
        log.info("Admin restoring import batch: {}", batchId);
        // PR-AUDIT: người khôi phục ghi vào audit RESTORE / USER_IMPORT_BATCH
        String currentUserEmail = authentication != null ? authentication.getName() : null;
        BatchRestoreResponse response = userService.restoreBatch(batchId, currentUserEmail);
        return ResponseEntity.ok(ApiResponse.success(response, "Khôi phục lô import thành công"));
    }

    @GetMapping("/search")
    @PreAuthorize("hasAnyRole('FACILITY_MANAGER', 'ADMIN')")
    public ResponseEntity<ApiResponse<Page<UserSearchResponse>>> searchUsers(
            @RequestParam(required = false) String q,
            @RequestParam(required = false) Integer accessLevel,
            @RequestParam(required = false) UUID importBatchId,
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "10") int size
    ) {
        int cappedSize = Math.min(Math.max(1, size), 20);
        Pageable pageable = PageRequest.of(Math.max(0, page), cappedSize);
        // Lọc theo lô import ở màn Cấp truy cập (tuỳ chọn), kết hợp q và accessLevel
        if (importBatchId != null) {
            Page<UserSearchResponse> byBatch = userService.searchUsers(q, accessLevel, importBatchId, pageable);
            return ResponseEntity.ok(ApiResponse.success(byBatch, "Tìm kiếm người dùng thành công"));
        }
        // BR-AL-28: accessLevel tuỳ chọn — lọc theo cấp hiện tại ở màn Cấp truy cập
        Page<UserSearchResponse> result = accessLevel == null
                ? userService.searchUsers(q, pageable)
                : userService.searchUsers(q, accessLevel, pageable);
        return ResponseEntity.ok(ApiResponse.success(result, "Tìm kiếm người dùng thành công"));
    }

    /** Ô lọc "Lô import" ở màn Cấp truy cập: tóm tắt lô (không có tên / email người trong lô). Chi tiết, xoá, khôi phục lô vẫn chỉ ADMIN. */
    @GetMapping("/search/import-batches")
    @PreAuthorize("hasAnyRole('FACILITY_MANAGER', 'ADMIN')")
    public ResponseEntity<ApiResponse<List<ImportBatchOptionResponse>>> getImportBatchOptions() {
        return ResponseEntity.ok(ApiResponse.success(userService.getImportBatchOptions(), "Lấy danh sách lô import thành công"));
    }

    /** "Chọn tất cả kết quả lọc": id những người FM được đổi cấp theo bộ lọc; vượt giới hạn mỗi lần -> 400. */
    @GetMapping("/search/ids")
    @PreAuthorize("hasRole('FACILITY_MANAGER')")
    public ResponseEntity<ApiResponse<List<UUID>>> getAccessLevelAssignableIds(
            @RequestParam(required = false) String q,
            @RequestParam(required = false) Integer accessLevel,
            @RequestParam(required = false) UUID importBatchId,
            Authentication authentication
    ) {
        String actorEmail = authentication != null ? authentication.getName() : null;
        List<UUID> ids = userService.findAccessLevelAssignableIds(q, accessLevel, importBatchId, actorEmail);
        return ResponseEntity.ok(ApiResponse.success(ids, "Lấy danh sách người theo bộ lọc thành công"));
    }

    /** BR-AL-28: FM đổi cấp cho nhiều người; mỗi người theo đúng logic đổi cấp lẻ, trả kết quả từng người. */
    @PatchMapping("/bulk-access-level")
    @PreAuthorize("hasRole('FACILITY_MANAGER')")
    public ResponseEntity<ApiResponse<UserAccessLevelBulkUpdateResponse>> bulkUpdateAccessLevel(
            @Valid @RequestBody UserAccessLevelBulkUpdateRequest request,
            Authentication authentication
    ) {
        String actorEmail = authentication != null ? authentication.getName() : null;
        log.info("Facility Manager [{}] bulk updating access level of {} users to {}", actorEmail, request.userIds().size(), request.accessLevel());
        UserAccessLevelBulkUpdateResponse response = userAccessLevelBulkService.updateAccessLevels(
                request.userIds(), request.accessLevel(), request.reason(), actorEmail);
        return ResponseEntity.ok(ApiResponse.success(response, "Đã xử lý đổi cấp truy cập cho " + response.total() + " người"));
    }

    @PatchMapping("/{id}/access-level")
    @PreAuthorize("hasRole('FACILITY_MANAGER')")
    public ResponseEntity<ApiResponse<UserSearchResponse>> updateAccessLevel(
            @PathVariable UUID id,
            @Valid @RequestBody UserAccessLevelUpdateRequest request,
            Authentication authentication
    ) {
        String actorEmail = authentication != null ? authentication.getName() : null;
        log.info("Facility Manager [{}] updating access level for user {}: {}", actorEmail, id, request.accessLevel());
        UserSearchResponse response = userService.updateAccessLevel(id, request.accessLevel(), request.reason(), actorEmail);
        return ResponseEntity.ok(ApiResponse.success(response, "Cập nhật cấp độ truy cập thành công"));
    }

    /**
     * Đọc tham số sort dạng "field,direction". Như AreaController: giá trị không hợp lệ không trả 400 mà rơi về sắp xếp
     * mặc định (createdAt,desc). Không hợp lệ gồm: field ngoài ALLOWED_SORT_FIELDS, chiều khác asc/desc (không phân biệt
     * hoa thường), thiếu dấu phẩy. Cả cặp bị bỏ, không giữ lại field khi chỉ sai chiều.
     */
    static Sort resolveUserSort(String sort) {
        if (sort == null || !sort.contains(",")) {
            return DEFAULT_USER_SORT;
        }
        String[] parts = sort.split(",");
        if (parts.length != 2) {
            return DEFAULT_USER_SORT;
        }
        String property = parts[0].trim();
        String dir = parts[1].trim();
        if (!ALLOWED_SORT_FIELDS.contains(property)) {
            return DEFAULT_USER_SORT;
        }
        if (dir.equalsIgnoreCase("asc")) {
            return Sort.by(Sort.Direction.ASC, property);
        }
        if (dir.equalsIgnoreCase("desc")) {
            return Sort.by(Sort.Direction.DESC, property);
        }
        return DEFAULT_USER_SORT;
    }
}
