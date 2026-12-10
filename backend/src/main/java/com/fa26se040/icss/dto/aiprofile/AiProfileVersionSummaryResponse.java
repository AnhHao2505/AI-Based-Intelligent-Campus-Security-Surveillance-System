package com.fa26se040.icss.dto.aiprofile;

import com.fa26se040.icss.enums.AiProfileVersionStatus;

import java.time.OffsetDateTime;
import java.util.Map;

/** Một dòng lịch sử version (GET /api/ai-profile/versions). */
public record AiProfileVersionSummaryResponse(
        Integer versionNo,
        AiProfileVersionStatus status,
        String modelName,
        Map<String, Object> params,
        String changeReason,
        Integer basedOnVersionNo,
        Integer rollbackOfVersionNo,
        String createdByCode,
        String createdByName,
        OffsetDateTime createdAt,
        OffsetDateTime activatedAt
) {}
