package com.fa26se040.icss.dto.suspicion;

import com.fa26se040.icss.enums.SuspicionStatus;
import com.fa26se040.icss.enums.SuspicionTrigger;

import java.time.OffsetDateTime;
import java.util.Map;
import java.util.UUID;

/** Một nghi ngờ, dùng cho API và cho tin đẩy /topic/suspicions. Ảnh là đường dẫn /api/media (cần JWT). */
public record SuspicionResponse(
        UUID id,
        String suspicionType,
        SuspicionTrigger trigger,
        SuspicionStatus status,
        UUID cameraId,
        String cameraCode,
        String cameraName,
        String areaName,
        String snapshotUrl,
        String cropUrl,
        Map<String, Object> evidence,
        OffsetDateTime detectedAt,
        OffsetDateTime expiresAt,
        String handledByName,
        OffsetDateTime handledAt,
        String dismissReason,
        UUID incidentId
) {
}
