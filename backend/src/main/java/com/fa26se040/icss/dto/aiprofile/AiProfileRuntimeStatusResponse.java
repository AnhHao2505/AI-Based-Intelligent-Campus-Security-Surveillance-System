package com.fa26se040.icss.dto.aiprofile;

import com.fa26se040.icss.enums.AiProfileApplyStatus;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;

/** GET /api/ai-profile/runtime-status: trạng thái áp dụng version ACTIVE trên từng camera đang hoạt động. */
public record AiProfileRuntimeStatusResponse(
        Integer activeVersionNo,
        OffsetDateTime activatedAt,
        int applyTimeoutSeconds,
        Map<AiProfileApplyStatus, Long> summary,
        List<CameraAiRuntimeStatusResponse> cameras
) {}
