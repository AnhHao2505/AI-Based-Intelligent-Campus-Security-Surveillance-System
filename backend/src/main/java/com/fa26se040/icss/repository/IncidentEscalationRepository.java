package com.fa26se040.icss.repository;

import com.fa26se040.icss.entity.IncidentEscalation;
import com.fa26se040.icss.enums.EscalationCloseReason;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

public interface IncidentEscalationRepository extends JpaRepository<IncidentEscalation, UUID> {

    @Modifying(flushAutomatically = true)
    @Query(value = """
            INSERT INTO incident_escalations (incident_id, guards_notified_at, guard_recipient_count, created_at)
            VALUES (:incidentId, :now, :guardCount, :now)
            ON CONFLICT (incident_id) DO NOTHING
            """, nativeQuery = true)
    int ensureForIncident(@Param("incidentId") UUID incidentId, @Param("now") OffsetDateTime now,
                          @Param("guardCount") int guardCount);

    /**
     * G2 (E1): báo FM một lần cho mỗi lượt nhận. Lượt hiện tại bắt đầu ở claimedAt: chưa báo trong lượt này khi
     * fmEscalatedAt NULL hoặc trước claimedAt (lượt trước đã release). Conditional UPDATE: 1 dòng = người duy nhất báo.
     */
    @Modifying(flushAutomatically = true)
    @Query("""
            UPDATE IncidentEscalation e SET e.fmEscalatedAt = :now, e.fmRecipientCount = :recipientCount,
                e.closedAt = :now, e.closeReason = com.fa26se040.icss.enums.EscalationCloseReason.ESCALATED
            WHERE e.incident.id = :incidentId AND (e.fmEscalatedAt IS NULL OR e.fmEscalatedAt < :claimedAt)
            """)
    int markOnSiteEscalatedOnce(@Param("incidentId") UUID incidentId, @Param("claimedAt") OffsetDateTime claimedAt,
                               @Param("now") OffsetDateTime now, @Param("recipientCount") int recipientCount);

    @Modifying(flushAutomatically = true)
    @Query("""
            UPDATE IncidentEscalation e SET e.adminNoFmNotifiedAt = :now
            WHERE e.incident.id = :incidentId AND (e.fmEscalatedAt IS NULL OR e.fmEscalatedAt < :claimedAt)
                AND (e.adminNoFmNotifiedAt IS NULL OR e.adminNoFmNotifiedAt < :claimedAt)
            """)
    int markOnSiteNoFmNotifiedOnce(@Param("incidentId") UUID incidentId, @Param("claimedAt") OffsetDateTime claimedAt,
                                   @Param("now") OffsetDateTime now);

    /** Start tracking the new dispatch round without clearing a previous FM escalation or ADMIN notice. */
    @Modifying(flushAutomatically = true)
    @Query("""
            UPDATE IncidentEscalation e SET e.guardsNotifiedAt = :now, e.guardRecipientCount = :guardCount,
                e.closedAt = NULL, e.closeReason = NULL
            WHERE e.incident.id = :incidentId AND e.fmEscalatedAt IS NULL
            """)
    int reopenAfterRelease(@Param("incidentId") UUID incidentId, @Param("now") OffsetDateTime now,
                           @Param("guardCount") int guardCount);

    /** Bản ghi còn mở, cũ nhất trước (dùng index idx_incident_escalations_open). */
    @Query("SELECT e.id FROM IncidentEscalation e WHERE e.closedAt IS NULL ORDER BY e.createdAt ASC")
    List<UUID> findOpenIds();

    /** Bản ghi kèm sự cố + khu vực, đọc trong transaction của job (open-in-view: false). */
    @Query("SELECT e FROM IncidentEscalation e " +
           "JOIN FETCH e.incident i " +
           "LEFT JOIN FETCH i.area " +
           "WHERE e.id = :id")
    Optional<IncidentEscalation> findByIdWithIncident(@Param("id") UUID id);

    Optional<IncidentEscalation> findByIncidentId(UUID incidentId);

    /**
     * BR-IE-04 / BR-IE-07: chỉ một lần chạy giành được quyền báo FM. 1 dòng -> được gửi; 0 dòng -> đã đóng trước đó.
     */
    @Modifying(clearAutomatically = false, flushAutomatically = true)
    @Query("UPDATE IncidentEscalation e " +
           "SET e.fmEscalatedAt = :now, " +
           "    e.closedAt = :now, " +
           "    e.closeReason = com.fa26se040.icss.enums.EscalationCloseReason.ESCALATED " +
           "WHERE e.id = :id AND e.closedAt IS NULL")
    int markEscalatedIfOpen(@Param("id") UUID id, @Param("now") OffsetDateTime now);

    /** BR-IE-06: sự cố rời NEW trước hạn -> đóng, không báo FM. */
    @Modifying(clearAutomatically = false, flushAutomatically = true)
    @Query("UPDATE IncidentEscalation e " +
           "SET e.closedAt = :now, " +
           "    e.closeReason = :reason " +
           "WHERE e.id = :id AND e.closedAt IS NULL")
    int closeIfOpen(@Param("id") UUID id,
                    @Param("reason") EscalationCloseReason reason,
                    @Param("now") OffsetDateTime now);

    /**
     * S5 (V84): không có FM active -> chỉ một lần chạy giành được quyền báo ADMIN; bản ghi vẫn mở.
     * 1 dòng -> được gửi; 0 dòng -> đã báo ADMIN trước đó (hoặc bản ghi đã đóng).
     */
    @Modifying(clearAutomatically = false, flushAutomatically = true)
    @Query("UPDATE IncidentEscalation e " +
           "SET e.adminNoFmNotifiedAt = :now " +
           "WHERE e.id = :id AND e.closedAt IS NULL AND e.adminNoFmNotifiedAt IS NULL")
    int markAdminNoFmNotifiedIfNot(@Param("id") UUID id, @Param("now") OffsetDateTime now);

    @Modifying(clearAutomatically = false, flushAutomatically = true)
    @Query("UPDATE IncidentEscalation e SET e.fmRecipientCount = :count WHERE e.id = :id")
    int updateFmRecipientCount(@Param("id") UUID id, @Param("count") int count);

    /**
     * V93 (K4): sự cố chuyển STEP1 -> BROADCAST thì số bảo vệ được nhắm tới đổi thành số người nhận broadcast.
     * Chỉ sửa bản ghi còn mở; bằng 0 thì job leo thang báo FM ở lần chạy kế (BR-IE-05).
     */
    @Modifying(clearAutomatically = false, flushAutomatically = true)
    @Query("UPDATE IncidentEscalation e SET e.guardRecipientCount = :count " +
           "WHERE e.incident.id = :incidentId AND e.closedAt IS NULL")
    int updateGuardRecipientCountForIncident(@Param("incidentId") UUID incidentId, @Param("count") int count);
}
