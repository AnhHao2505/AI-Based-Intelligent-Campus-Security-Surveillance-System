package com.fa26se040.icss.controller;

import com.fa26se040.icss.dto.common.ApiResponse;
import com.fa26se040.icss.dto.incident.IncidentDeadLetterResponse;
import com.fa26se040.icss.enums.IncidentDeadLetterStatus;
import com.fa26se040.icss.service.IncidentDeadLetterService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.domain.Page;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.OffsetDateTime;
import java.util.UUID;

/**
 * V157: tin MQTT sự cố lỗi vĩnh viễn (dead-letter). Chỉ ADMIN; hai endpoint cũng khai báo trong RoleRestrictedEndpoints
 * để vai trò khác bị chặn 403 trước bước bind tham số.
 */
@Slf4j
@RestController
@RequestMapping("/api/incident-dead-letters")
@RequiredArgsConstructor
public class IncidentDeadLetterController {

    private final IncidentDeadLetterService deadLetterService;

    @GetMapping
    @PreAuthorize("hasRole('ADMIN')")
    public ResponseEntity<ApiResponse<Page<IncidentDeadLetterResponse>>> searchDeadLetters(
            @RequestParam(required = false) IncidentDeadLetterStatus status,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) OffsetDateTime from,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) OffsetDateTime to,
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "20") int size
    ) {
        Page<IncidentDeadLetterResponse> result = deadLetterService.search(status, from, to, page, size);
        return ResponseEntity.ok(ApiResponse.success(result, "Lấy danh sách tin MQTT sự cố lỗi thành công"));
    }

    @PatchMapping("/{id}/review")
    @PreAuthorize("hasRole('ADMIN')")
    public ResponseEntity<ApiResponse<IncidentDeadLetterResponse>> markReviewed(
            @PathVariable UUID id,
            Authentication authentication
    ) {
        log.info("Admin [{}] đánh dấu đã xem tin MQTT sự cố lỗi [{}]", authentication.getName(), id);
        IncidentDeadLetterResponse result = deadLetterService.markReviewed(id, authentication.getName());
        return ResponseEntity.ok(ApiResponse.success(result, "Đã đánh dấu đã xem tin MQTT sự cố lỗi"));
    }
}
