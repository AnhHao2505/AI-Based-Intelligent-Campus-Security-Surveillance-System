package com.fa26se040.icss.dto.incident;

import com.fa26se040.icss.enums.IncidentDeadLetterStatus;

import java.time.OffsetDateTime;
import java.util.UUID;

/** V157: một tin MQTT sự cố lỗi vĩnh viễn cho màn quản trị (chỉ ADMIN). */
public record IncidentDeadLetterResponse(
        UUID id,
        String topic,
        String payload,
        Integer payloadSizeBytes,
        boolean payloadTruncated,
        boolean payloadRedacted,
        String eventId,
        String errorType,
        String errorMessage,
        OffsetDateTime receivedAt,
        IncidentDeadLetterStatus status,
        OffsetDateTime reviewedAt,
        UUID reviewedById,
        String reviewedByName
) {
}
