package com.fa26se040.icss.controller;

import com.fa26se040.icss.dto.aiprofile.AiModelActionResponse;
import com.fa26se040.icss.dto.aiprofile.AiModelDetailResponse;
import com.fa26se040.icss.dto.aiprofile.AiProfileCreateVersionRequest;
import com.fa26se040.icss.dto.aiprofile.AiProfileRepublishResponse;
import com.fa26se040.icss.dto.aiprofile.AiProfileRollbackRequest;
import com.fa26se040.icss.dto.aiprofile.AiProfileRuntimeStatusResponse;
import com.fa26se040.icss.dto.aiprofile.AiProfileVersionDetailResponse;
import com.fa26se040.icss.dto.aiprofile.AiProfileVersionResponse;
import com.fa26se040.icss.dto.aiprofile.AiProfileVersionSummaryResponse;
import com.fa26se040.icss.dto.common.ApiResponse;
import com.fa26se040.icss.service.AiModelService;
import com.fa26se040.icss.service.AiProfileRuntimeService;
import com.fa26se040.icss.service.AiProfileService;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.web.PageableDefault;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RequestPart;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

import java.util.List;
import java.util.UUID;

/**
 * G4 P1: AI Profile có version. ADMIN tạo version / rollback / gửi lại cấu hình (tạo version và rollback chỉ cần lý do
 * hợp lệ, không nhập mật khẩu);
 * ADMIN và Quản lý CSVC xem version ACTIVE, lịch sử, trạng thái áp dụng trên camera.
 * <p>
 * G4 P2+P3: /models (chỉ ADMIN): danh sách, tải lên (.onnx / .pt), chi tiết, xoá, kiểm tra lại.
 */
@RestController
@RequestMapping("/api/ai-profile")
@RequiredArgsConstructor
public class AiProfileController {

    private final AiProfileService aiProfileService;
    private final AiProfileRuntimeService aiProfileRuntimeService;
    private final AiModelService aiModelService;

    @GetMapping("/active")
    @PreAuthorize("hasAnyRole('ADMIN', 'FACILITY_MANAGER')")
    public ResponseEntity<ApiResponse<AiProfileVersionResponse>> getActive() {
        return ResponseEntity.ok(ApiResponse.success(aiProfileService.getActiveResponse(), "Lấy AI Profile đang hoạt động thành công"));
    }

    @GetMapping("/versions")
    @PreAuthorize("hasAnyRole('ADMIN', 'FACILITY_MANAGER')")
    public ResponseEntity<ApiResponse<Page<AiProfileVersionSummaryResponse>>> listVersions(
            @PageableDefault(size = 10) Pageable pageable) {
        return ResponseEntity.ok(ApiResponse.success(aiProfileService.listVersions(pageable), "Lấy lịch sử AI Profile thành công"));
    }

    @GetMapping("/versions/{versionNo}")
    @PreAuthorize("hasAnyRole('ADMIN', 'FACILITY_MANAGER')")
    public ResponseEntity<ApiResponse<AiProfileVersionDetailResponse>> getVersion(@PathVariable int versionNo) {
        return ResponseEntity.ok(ApiResponse.success(aiProfileService.getVersion(versionNo), "Lấy chi tiết AI Profile thành công"));
    }

    @PostMapping("/versions")
    @PreAuthorize("hasRole('ADMIN')")
    public ResponseEntity<ApiResponse<AiProfileVersionResponse>> createVersion(
            @Valid @RequestBody AiProfileCreateVersionRequest request,
            Authentication authentication) {
        AiProfileVersionResponse created = aiProfileService.createVersion(request, authentication.getName());
        return ResponseEntity.status(HttpStatus.CREATED)
                .body(ApiResponse.created(created, "Đã kích hoạt AI Profile version " + created.versionNo()));
    }

    @PostMapping("/versions/{versionNo}/rollback")
    @PreAuthorize("hasRole('ADMIN')")
    public ResponseEntity<ApiResponse<AiProfileVersionResponse>> rollback(
            @PathVariable int versionNo,
            @Valid @RequestBody AiProfileRollbackRequest request,
            Authentication authentication) {
        AiProfileVersionResponse created = aiProfileService.rollback(versionNo, request, authentication.getName());
        return ResponseEntity.status(HttpStatus.CREATED)
                .body(ApiResponse.created(created, "Đã khôi phục tham số version " + versionNo
                        + " thành version " + created.versionNo()));
    }

    @GetMapping("/runtime-status")
    @PreAuthorize("hasAnyRole('ADMIN', 'FACILITY_MANAGER')")
    public ResponseEntity<ApiResponse<AiProfileRuntimeStatusResponse>> getRuntimeStatus() {
        return ResponseEntity.ok(ApiResponse.success(aiProfileRuntimeService.getRuntimeStatus(), "Lấy trạng thái áp dụng AI Profile thành công"));
    }

    // ------------------------------------------------------------------ G4 P2+P3: model AI

    @GetMapping("/models")
    @PreAuthorize("hasRole('ADMIN')")
    public ResponseEntity<ApiResponse<List<AiModelDetailResponse>>> listModels() {
        return ResponseEntity.ok(ApiResponse.success(aiModelService.list(), "Lấy danh sách model AI thành công"));
    }

    @PostMapping(value = "/models", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    @PreAuthorize("hasRole('ADMIN')")
    public ResponseEntity<ApiResponse<AiModelActionResponse>> uploadModel(
            @RequestPart(value = "file", required = false) MultipartFile file,
            @RequestParam(value = "name", required = false) String name,
            @RequestParam(value = "note", required = false) String note,
            Authentication authentication) {
        AiModelActionResponse result = aiModelService.upload(file, name, note, authentication.getName());
        String message = result.rpcDispatched()
                ? "Đã tải model lên, thiết bị biên " + result.targetEdgeId() + " đang "
                + ("CONVERTING".equals(result.model().status()) ? "chuyển đổi sang .onnx" : "kiểm tra model")
                : "Đã tải model lên nhưng chưa có thiết bị biên trực tuyến để kiểm tra. Bấm \"Kiểm tra lại\" khi có thiết bị biên trực tuyến.";
        return ResponseEntity.status(HttpStatus.CREATED).body(ApiResponse.created(result, message));
    }

    @GetMapping("/models/{id}")
    @PreAuthorize("hasRole('ADMIN')")
    public ResponseEntity<ApiResponse<AiModelDetailResponse>> getModel(@PathVariable UUID id) {
        return ResponseEntity.ok(ApiResponse.success(aiModelService.get(id), "Lấy chi tiết model AI thành công"));
    }

    @DeleteMapping("/models/{id}")
    @PreAuthorize("hasRole('ADMIN')")
    public ResponseEntity<ApiResponse<AiModelDetailResponse>> deleteModel(@PathVariable UUID id, Authentication authentication) {
        return ResponseEntity.ok(ApiResponse.success(aiModelService.delete(id, authentication.getName()), "Đã xoá model AI"));
    }

    @PostMapping("/models/{id}/revalidate")
    @PreAuthorize("hasRole('ADMIN')")
    public ResponseEntity<ApiResponse<AiModelActionResponse>> revalidateModel(@PathVariable UUID id) {
        AiModelActionResponse result = aiModelService.revalidate(id);
        return ResponseEntity.ok(ApiResponse.success(result, "Đã gửi lệnh "
                + ("CONVERTING".equals(result.model().status()) ? "chuyển đổi" : "kiểm tra") + " model cho thiết bị biên "
                + result.targetEdgeId()));
    }

    @PostMapping("/republish")
    @PreAuthorize("hasRole('ADMIN')")
    public ResponseEntity<ApiResponse<AiProfileRepublishResponse>> republish() {
        AiProfileRepublishResponse result = aiProfileService.republish();
        return ResponseEntity.ok(ApiResponse.success(result, result.published()
                ? "Đã gửi lại cấu hình AI Profile cho thiết bị biên"
                : "Chưa kết nối MQTT, cấu hình AI Profile chưa được gửi tới thiết bị biên"));
    }
}
