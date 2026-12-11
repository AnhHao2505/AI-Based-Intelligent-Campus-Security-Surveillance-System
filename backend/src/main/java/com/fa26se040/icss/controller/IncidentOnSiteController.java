package com.fa26se040.icss.controller;

import com.fa26se040.icss.dto.common.ApiResponse;
import com.fa26se040.icss.dto.incident.IncidentOnSiteResponse;
import com.fa26se040.icss.enums.OnSiteManualReason;
import com.fa26se040.icss.service.IncidentOnSiteService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RequestPart;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

import java.util.UUID;

/** G2: bảo vệ đang giữ sự cố vật thể xác nhận đã đến nơi khi camera không nhận ra (kèm ảnh). */
@Slf4j
@RestController
@RequestMapping("/api/incidents")
@RequiredArgsConstructor
public class IncidentOnSiteController {

    private final IncidentOnSiteService incidentOnSiteService;

    /**
     * multipart: image (bắt buộc, JPEG), reason (bắt buộc: BACKLIGHT / FACE_COVERED / TOO_FAR / OTHER).
     * Người không giữ sự cố -> 403; sự cố không phải vật thể -> 400 INCIDENT_ONSITE_NOT_APPLICABLE;
     * đã ghi nhận đến nơi -> 409 INCIDENT_ONSITE_ALREADY_RECORDED; thiếu / sai ảnh -> 400 VALIDATION_ERROR { image };
     * thiếu / sai lý do -> 400 VALIDATION_ERROR { reason }. Kiểm trong service để 403 / 409 vẫn đứng trước.
     */
    @PostMapping(value = "/{id}/on-site", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    @PreAuthorize("hasRole('GUARD')")
    public ResponseEntity<ApiResponse<IncidentOnSiteResponse>> confirmOnSite(
            @PathVariable UUID id,
            @RequestPart(value = "image", required = false) MultipartFile image,
            @RequestParam(value = "reason", required = false) String reason,
            Authentication authentication
    ) {
        log.info("Guard [{}] confirming on-site arrival for incident [{}]", authentication.getName(), id);
        IncidentOnSiteResponse response = incidentOnSiteService.confirmManually(id, image, reason, authentication.getName());
        return ResponseEntity.ok(ApiResponse.success(response, "Đã ghi nhận bảo vệ đến nơi"));
    }
}
