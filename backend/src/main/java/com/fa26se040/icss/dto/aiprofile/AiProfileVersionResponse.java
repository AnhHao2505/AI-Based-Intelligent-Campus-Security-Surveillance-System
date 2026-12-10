package com.fa26se040.icss.dto.aiprofile;

import com.fa26se040.icss.enums.AiProfileVersionStatus;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;

public record AiProfileVersionResponse(
        Integer versionNo,
        AiProfileVersionStatus status,
        AiModelResponse model,
        List<AiProfileParamResponse> params,
        List<Map<String, Object>> classPolicies,
        String changeReason,
        Integer basedOnVersionNo,
        Integer rollbackOfVersionNo,
        String createdByCode,
        String createdByName,
        OffsetDateTime createdAt,
        OffsetDateTime activatedAt
) {}
