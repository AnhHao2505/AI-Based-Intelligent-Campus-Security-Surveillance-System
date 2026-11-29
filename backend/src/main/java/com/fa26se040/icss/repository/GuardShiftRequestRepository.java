package com.fa26se040.icss.repository;

import com.fa26se040.icss.entity.GuardShiftRequest;
import com.fa26se040.icss.enums.GuardShiftRequestStatus;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.time.LocalDate;
import java.util.Collection;
import java.util.List;
import java.util.UUID;

@Repository
public interface GuardShiftRequestRepository extends JpaRepository<GuardShiftRequest, UUID> {

    List<GuardShiftRequest> findByRequesterIdOrderByCreatedAtDesc(UUID requesterId);

    List<GuardShiftRequest> findBySubstituteGuardIdOrderByCreatedAtDesc(UUID substituteGuardId);

    @Query("SELECT r FROM GuardShiftRequest r " +
            "WHERE r.requester.id = :guardId OR r.substituteGuard.id = :guardId " +
            "ORDER BY r.createdAt DESC")
    List<GuardShiftRequest> findMyRequests(@Param("guardId") UUID guardId);

    /**
     * Có đơn PENDING mà một trong {@code shiftIds} là ca cần đổi / nghỉ (shift_id) hoặc ca đối ứng (target_shift_id).
     * LEFT JOIN để đơn nghỉ phép (target_shift_id NULL) và đơn có ca đã bị xoá vẫn được xét.
     */
    @Query("SELECT COUNT(r) > 0 FROM GuardShiftRequest r " +
            "LEFT JOIN r.shift s " +
            "LEFT JOIN r.targetShift ts " +
            "WHERE r.status = com.fa26se040.icss.enums.GuardShiftRequestStatus.PENDING " +
            "AND (s.id IN :shiftIds OR ts.id IN :shiftIds)")
    boolean existsPendingRequestInvolvingShifts(@Param("shiftIds") Collection<UUID> shiftIds);

    boolean existsByShiftId(UUID shiftId);

    @Query("SELECT r FROM GuardShiftRequest r " +
            "LEFT JOIN r.shift s " +
            "JOIN r.requester req " +
            "WHERE (:status IS NULL OR r.status = :status) " +
            "AND (:teamId IS NULL OR req.team.id = :teamId) " +
            "AND (CAST(:startDate AS date) IS NULL OR COALESCE(s.shiftDate, r.shiftDateSnapshot) >= :startDate) " +
            "AND (CAST(:endDate AS date) IS NULL OR COALESCE(s.shiftDate, r.shiftDateSnapshot) <= :endDate) " +
            "ORDER BY r.createdAt DESC")
    List<GuardShiftRequest> findRequests(
            @Param("status") GuardShiftRequestStatus status,
            @Param("teamId") UUID teamId,
            @Param("startDate") LocalDate startDate,
            @Param("endDate") LocalDate endDate
    );
}
