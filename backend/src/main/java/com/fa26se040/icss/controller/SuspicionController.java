package com.fa26se040.icss.controller;

import com.fa26se040.icss.dto.common.ApiResponse;
import com.fa26se040.icss.dto.suspicion.SuspicionDismissRequest;
import com.fa26se040.icss.dto.suspicion.SuspicionResponse;
import com.fa26se040.icss.enums.SuspicionStatus;
import com.fa26se040.icss.service.SuspicionService;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.data.domain.Page;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.UUID;

/**
 * V180: nghi ngờ người nấp sau người có quyền. GUARD / ADMIN xem và xử lý; FACILITY_MANAGER chỉ xem.
 * Hai endpoint POST cũng khai báo trong RoleRestrictedEndpoints.
 */
@RestController
@RequestMapping("/api/suspicions")
@RequiredArgsConstructor
public class SuspicionController {

    private final SuspicionService suspicionService;

    @GetMapping
    @PreAuthorize("hasAnyRole('ADMIN', 'GUARD', 'FACILITY_MANAGER')")
    public ResponseEntity<ApiResponse<Page<SuspicionResponse>>> search(
            @RequestParam(required = false) SuspicionStatus status,
            @RequestParam(required = false) UUID cameraId,
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "20") int size
    ) {
        return ResponseEntity.ok(ApiResponse.success(suspicionService.search(status, cameraId, page, size),
                "Lấy danh sách nghi ngờ thành công"));
    }

    @GetMapping("/{id}")
    @PreAuthorize("hasAnyRole('ADMIN', 'GUARD', 'FACILITY_MANAGER')")
    public ResponseEntity<ApiResponse<SuspicionResponse>> get(@PathVariable UUID id) {
        return ResponseEntity.ok(ApiResponse.success(suspicionService.get(id), "Lấy chi tiết nghi ngờ thành công"));
    }

    @PostMapping("/{id}/escalate")
    @PreAuthorize("hasAnyRole('ADMIN', 'GUARD')")
    public ResponseEntity<ApiResponse<SuspicionResponse>> escalate(@PathVariable UUID id, Authentication authentication) {
        return ResponseEntity.ok(ApiResponse.success(suspicionService.escalate(id, authentication.getName()),
                "Đã nâng nghi ngờ thành sự cố"));
    }

    @PostMapping("/{id}/dismiss")
    @PreAuthorize("hasAnyRole('ADMIN', 'GUARD')")
    public ResponseEntity<ApiResponse<SuspicionResponse>> dismiss(
            @PathVariable UUID id,
            @Valid @RequestBody SuspicionDismissRequest request,
            Authentication authentication
    ) {
        return ResponseEntity.ok(ApiResponse.success(
                suspicionService.dismiss(id, request.reason(), authentication.getName()), "Đã bỏ qua nghi ngờ"));
    }
}
