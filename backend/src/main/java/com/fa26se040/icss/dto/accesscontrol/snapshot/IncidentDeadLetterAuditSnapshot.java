package com.fa26se040.icss.dto.accesscontrol.snapshot;

import com.fa26se040.icss.entity.IncidentDeadLetter;

import java.time.OffsetDateTime;

/**
 * V162: audit đánh dấu đã xem tin MQTT sự cố lỗi. Chỉ có thông tin nhận diện bản ghi (không có payload, không có thông điệp
 * lỗi) để nhật ký không chép lại dữ liệu của tin.
 */
public record IncidentDeadLetterAuditSnapshot(
        String status,
        String eventId,
        String errorType,
        OffsetDateTime receivedAt,
        OffsetDateTime reviewedAt
) implements AuditSnapshot {

    public static IncidentDeadLetterAuditSnapshot from(IncidentDeadLetter deadLetter) {
        return new IncidentDeadLetterAuditSnapshot(
                deadLetter.getStatus() != null ? deadLetter.getStatus().name() : null,
                deadLetter.getEventId(),
                deadLetter.getErrorType(),
                deadLetter.getReceivedAt(),
                deadLetter.getReviewedAt());
    }
}
