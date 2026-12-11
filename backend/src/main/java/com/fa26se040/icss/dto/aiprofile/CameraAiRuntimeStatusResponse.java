package com.fa26se040.icss.dto.aiprofile;

import com.fa26se040.icss.enums.AiProfileApplyStatus;

import java.time.OffsetDateTime;
import java.util.UUID;

public record CameraAiRuntimeStatusResponse(
        UUID cameraId,
        String cameraCode,
        String cameraName,
        String edgeId,
        AiProfileApplyStatus status,
        String reason,
        Integer runningProfileVersion,
        String runningModelName,
        String runningModelSha256,
        OffsetDateTime reportedAt
) {}
