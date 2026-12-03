package com.fa26se040.icss.dto.accesscontrol.snapshot;

import java.time.OffsetDateTime;

/**
 * V162: audit tổng của một lần dọn tin MQTT sự cố lỗi đã xem quá thời hạn lưu: số bản ghi đã xoá, thời hạn lưu (ngày) đã
 * dùng và mốc cắt (bản ghi đã xem trước mốc này bị xoá).
 */
public record IncidentDeadLetterPurgeAuditSnapshot(
        int deletedCount,
        int retentionDays,
        OffsetDateTime cutoff
) implements AuditSnapshot {
}
