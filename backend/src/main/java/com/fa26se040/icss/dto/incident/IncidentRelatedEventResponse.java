package com.fa26se040.icss.dto.incident;

import java.time.OffsetDateTime;
import java.util.UUID;

/**
 * G2 (E3): sự kiện camera gắn vào sự cố (vd. người lạ khi bảo vệ đang kiểm tra). snapshotKey là object key trong bucket
 * bằng chứng, không phải link.
 */
public record IncidentRelatedEventResponse(
        UUID id,
        String eventId,
        String eventType,
        UUID cameraId,
        OffsetDateTime occurredAt,
        String snapshotKey,
        String cameraCode
) {}
