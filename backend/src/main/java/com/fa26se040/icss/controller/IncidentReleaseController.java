package com.fa26se040.icss.controller;

import com.fa26se040.icss.dto.common.ApiResponse;
import com.fa26se040.icss.dto.incident.IncidentDetailResponse;
import com.fa26se040.icss.service.IncidentReleaseService;
import com.fa26se040.icss.service.IncidentReleaseService.IncidentAlreadyResolvedException;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.UUID;

@RestController
@RequestMapping("/api/incidents")
@RequiredArgsConstructor
public class IncidentReleaseController {

    private final IncidentReleaseService releaseService;

    @PostMapping("/{id}/release")
    @PreAuthorize("hasRole('GUARD')")
    public ResponseEntity<ApiResponse<IncidentDetailResponse>> release(@PathVariable UUID id, Authentication authentication) {
        try {
            IncidentDetailResponse response = releaseService.release(id, authentication.getName());
            return ResponseEntity.ok(ApiResponse.success(response, "Đã trả lại sự cố để điều phối lại"));
        } catch (IncidentAlreadyResolvedException ex) {
            return ResponseEntity.status(HttpStatus.CONFLICT)
                    .body(ApiResponse.error(HttpStatus.CONFLICT.value(), "INCIDENT_ALREADY_RESOLVED", ex.getMessage()));
        }
    }
}
