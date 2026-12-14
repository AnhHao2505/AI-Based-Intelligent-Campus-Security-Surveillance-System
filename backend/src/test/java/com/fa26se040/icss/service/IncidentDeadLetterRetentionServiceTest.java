package com.fa26se040.icss.service;

import com.fa26se040.icss.config.TechnicalDefaults;
import com.fa26se040.icss.dto.accesscontrol.snapshot.IncidentDeadLetterPurgeAuditSnapshot;
import com.fa26se040.icss.dto.audit.AuditActor;
import com.fa26se040.icss.enums.AuditAction;
import com.fa26se040.icss.enums.AuditTargetType;
import com.fa26se040.icss.exception.AuditWriteException;
import com.fa26se040.icss.repository.IncidentDeadLetterRepository;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.OffsetDateTime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * V161 + V191: mốc cắt = now - retentionDaysConfig (giới hạn 7..365, ngoài khoảng fallback TechnicalDefaults).
 */
class IncidentDeadLetterRetentionServiceTest {

    private static final OffsetDateTime NOW = OffsetDateTime.parse("2026-12-03T02:45:00+07:00");

    private static IncidentDeadLetterRetentionService serviceWith(int days, IncidentDeadLetterRepository repo, AuditService audit) {
        IncidentDeadLetterRetentionService service = new IncidentDeadLetterRetentionService(
                repo, mock(SystemConfigService.class), audit);
        ReflectionTestUtils.setField(service, "retentionDaysConfig", days);
        return service;
    }

    private static OffsetDateTime cutoffUsed(int days) {
        IncidentDeadLetterRepository repository = mock(IncidentDeadLetterRepository.class);
        when(repository.deleteReviewedBefore(any())).thenReturn(2);
        int deleted = serviceWith(days, repository, mock(AuditService.class)).purgeExpiredReviewed(NOW);
        assertEquals(2, deleted);
        ArgumentCaptor<OffsetDateTime> captor = ArgumentCaptor.forClass(OffsetDateTime.class);
        verify(repository).deleteReviewedBefore(captor.capture());
        return captor.getValue();
    }

    @Test
    @DisplayName("Mốc cắt = now - số ngày cấu hình; đổi số ngày thì mốc cắt đổi theo")
    void cutoff_followsConfiguredDays() {
        OffsetDateTime cutoffA = cutoffUsed(45);
        OffsetDateTime cutoffB = cutoffUsed(10);

        assertEquals(NOW.minusDays(45), cutoffA);
        assertEquals(NOW.minusDays(10), cutoffB);
        assertNotEquals(cutoffA, cutoffB);
    }

    @Test
    @DisplayName("Giá trị ngoài khoảng 7..365 -> dùng mặc định của TechnicalDefaults")
    void outOfBounds_usesTechnicalDefault() {
        int fallback = TechnicalDefaults.INCIDENT_DEAD_LETTER_RETENTION_DAYS;

        assertEquals(NOW.minusDays(fallback), cutoffUsed(3));
        assertEquals(NOW.minusDays(fallback), cutoffUsed(400));
    }

    @Test
    @DisplayName("Giá trị < 1 -> cảnh báo và bỏ qua lần dọn, không xóa gì")
    void nonPositive_skipsPurge() {
        IncidentDeadLetterRepository repository = mock(IncidentDeadLetterRepository.class);

        int deleted = serviceWith(0, repository, mock(AuditService.class)).purgeExpiredReviewed(NOW);

        assertEquals(0, deleted);
        verify(repository, never()).deleteReviewedBefore(any());
    }

    @Test
    @DisplayName("Có xoá: ghi đúng MỘT audit PURGE, actor hệ thống, snapshot có số bản ghi đã xoá, thời hạn lưu và mốc cắt")
    void purge_withDeletions_writesOneSystemAudit() {
        IncidentDeadLetterRepository repository = mock(IncidentDeadLetterRepository.class);
        when(repository.deleteReviewedBefore(any())).thenReturn(3);
        AuditService auditService = mock(AuditService.class);

        int deleted = serviceWith(45, repository, auditService).purgeExpiredReviewed(NOW);

        assertEquals(3, deleted);
        ArgumentCaptor<IncidentDeadLetterPurgeAuditSnapshot> newSnapshot = ArgumentCaptor.forClass(IncidentDeadLetterPurgeAuditSnapshot.class);
        ArgumentCaptor<AuditActor> actor = ArgumentCaptor.forClass(AuditActor.class);
        verify(auditService, times(1)).record(eq(AuditTargetType.INCIDENT_DEAD_LETTER), eq(AuditAction.PURGE), any(),
                isNull(), isNull(), isNull(), newSnapshot.capture(), isNull(), actor.capture());
        assertEquals(3, newSnapshot.getValue().deletedCount());
        assertEquals(45, newSnapshot.getValue().retentionDays());
        assertEquals(NOW.minusDays(45), newSnapshot.getValue().cutoff());
        assertEquals("SYSTEM", actor.getValue().getActorType());
        assertEquals(IncidentDeadLetterRetentionService.AUDIT_SOURCE, actor.getValue().getActorSource());
    }

    @Test
    @DisplayName("Không xoá được bản ghi nào: không ghi audit")
    void purge_nothingDeleted_noAudit() {
        IncidentDeadLetterRepository repository = mock(IncidentDeadLetterRepository.class);
        when(repository.deleteReviewedBefore(any())).thenReturn(0);
        AuditService auditService = mock(AuditService.class);

        int deleted = serviceWith(30, repository, auditService).purgeExpiredReviewed(NOW);

        assertEquals(0, deleted);
        verifyNoInteractions(auditService);
    }

    @Test
    @DisplayName("Ghi audit lỗi: lỗi lan ra ngoài để transaction (cả lệnh xoá) rollback")
    void purge_auditFails_exceptionPropagates() {
        IncidentDeadLetterRepository repository = mock(IncidentDeadLetterRepository.class);
        when(repository.deleteReviewedBefore(any())).thenReturn(1);
        AuditService auditService = mock(AuditService.class);
        when(auditService.record(any(), any(), any(), any(), any(), any(), any(), any(), any(AuditActor.class)))
                .thenThrow(new AuditWriteException("audit down"));

        assertThrows(AuditWriteException.class, () ->
                serviceWith(30, repository, auditService).purgeExpiredReviewed(NOW));
    }
}
