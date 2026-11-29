package com.fa26se040.icss.repository;

import com.fa26se040.icss.entity.GuardShift;
import com.fa26se040.icss.enums.ShiftStatus;
import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.time.LocalDate;
import java.time.LocalTime;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

@Repository
public interface GuardShiftRepository extends JpaRepository<GuardShift, UUID> {

    // V155: lọc toà theo toà của ca, không có thì toà của đội, rồi mô tả đội
    @Query("SELECT s FROM GuardShift s LEFT JOIN s.building sb LEFT JOIN s.guard g LEFT JOIN g.team t LEFT JOIN t.building tb " +
            "WHERE s.shiftDate BETWEEN :startDate AND :endDate " +
            "AND (:guardId IS NULL OR g.id = :guardId) " +
            "AND (CAST(:building AS string) IS NULL OR LOWER(COALESCE(sb.name, tb.name, t.description)) = LOWER(CAST(:building AS string))) " +
            "AND (:status IS NULL OR s.status = :status) " +
            "ORDER BY s.shiftDate ASC, s.startTime ASC")
    List<GuardShift> findShifts(
            @Param("startDate") LocalDate startDate,
            @Param("endDate") LocalDate endDate,
            @Param("guardId") UUID guardId,
            @Param("building") String building,
            @Param("status") ShiftStatus status
    );

    List<GuardShift> findByGuardIdAndShiftDateBetweenOrderByShiftDateAscStartTimeAsc(
            UUID guardId, LocalDate startDate, LocalDate endDate
    );

    Optional<GuardShift> findByGuardIdAndShiftDateAndStatus(
            UUID guardId, LocalDate shiftDate, ShiftStatus status
    );

    boolean existsByGuardIdAndShiftDateAndStartTime(
            UUID guardId, LocalDate shiftDate, LocalTime startTime
    );

    @Query("SELECT s FROM GuardShift s LEFT JOIN s.building sb LEFT JOIN s.guard g LEFT JOIN g.team t LEFT JOIN t.building tb " +
            "WHERE s.shiftDate = :date " +
            "AND LOWER(COALESCE(sb.name, tb.name, t.description)) = LOWER(:building) " +
            "AND s.status IN ('SCHEDULED', 'CHECKED_IN')")
    List<GuardShift> findActiveShiftsInBuilding(
            @Param("date") LocalDate date,
            @Param("building") String building
    );

    List<GuardShift> findByGuardIdAndShiftDateAndStartTimeLessThanOrderByStartTimeAsc(
            UUID guardId, LocalDate shiftDate, LocalTime startTime
    );

    List<GuardShift> findByStatusAndShiftDateLessThanEqual(
            ShiftStatus status, LocalDate shiftDate
    );

    List<GuardShift> findByGuardIdAndShiftDateAndStatusNot(UUID guardId, LocalDate shiftDate, ShiftStatus status);

    boolean existsByGuardIdAndShiftDateAndStatusNot(UUID guardId, LocalDate shiftDate, ShiftStatus status);

    List<GuardShift> findByShiftDate(LocalDate shiftDate);

    List<GuardShift> findByShiftDateBetween(LocalDate startDate, LocalDate endDate);

    /** V154 (L4): ca theo trạng thái trong [startDate, endDate]; job tự đánh vắng mặt đọc ca SCHEDULED hôm qua / hôm nay. */
    List<GuardShift> findByStatusAndShiftDateBetweenOrderByShiftDateAscStartTimeAsc(
            ShiftStatus status, LocalDate startDate, LocalDate endDate
    );

    /** V154: khoá dòng ca khi FM xác nhận có mặt, chặn bấm hai lần. */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT s FROM GuardShift s WHERE s.id = :id")
    Optional<GuardShift> findByIdForUpdate(@Param("id") UUID id);

    /** V154: ca của một ngày theo trạng thái, kèm bảo vệ, đội, toà (tab Xử Lý Vắng Mặt). */
    @Query("SELECT s FROM GuardShift s " +
            "JOIN FETCH s.guard g " +
            "LEFT JOIN FETCH g.team t " +
            "LEFT JOIN FETCH t.building " +
            "LEFT JOIN FETCH s.building " +
            "WHERE s.shiftDate = :date AND s.status = :status " +
            "ORDER BY s.startTime ASC, g.fullName ASC")
    List<GuardShift> findWithGuardByShiftDateAndStatus(@Param("date") LocalDate date, @Param("status") ShiftStatus status);

    /** V154: ca đã được FM điều chỉnh vắng mặt (attendance_adjusted_at có giá trị) trong [from, to], mới nhất trước. */
    @Query("SELECT s FROM GuardShift s " +
            "JOIN FETCH s.guard g " +
            "LEFT JOIN FETCH g.team t " +
            "LEFT JOIN FETCH t.building " +
            "LEFT JOIN FETCH s.building " +
            "LEFT JOIN FETCH s.attendanceAdjustedBy " +
            "WHERE s.attendanceAdjustedAt IS NOT NULL AND s.shiftDate BETWEEN :from AND :to " +
            "ORDER BY s.attendanceAdjustedAt DESC")
    List<GuardShift> findAttendanceAdjustments(@Param("from") LocalDate from, @Param("to") LocalDate to);

    @Query("SELECT s FROM GuardShift s " +
            "JOIN s.guard g " +
            "JOIN g.team t " +
            "LEFT JOIN s.building sb " +
            "LEFT JOIN t.building tb " +
            "WHERE t.id = :teamId " +
            "AND s.shiftDate >= :today " +
            "AND s.status = com.fa26se040.icss.enums.ShiftStatus.SCHEDULED " +
            "AND COALESCE(sb.id, tb.id) = :currentBuildingId " +
            "ORDER BY s.shiftDate ASC, s.startTime ASC")
    List<GuardShift> findFutureScheduledShiftsInBuilding(
            @Param("teamId") UUID teamId,
            @Param("today") LocalDate today,
            @Param("currentBuildingId") UUID currentBuildingId
    );

    @Query("SELECT s FROM GuardShift s " +
            "JOIN FETCH s.guard g " +
            "LEFT JOIN FETCH g.team t " +
            "LEFT JOIN FETCH t.building tb " +
            "LEFT JOIN FETCH s.building sb " +
            "WHERE s.shiftDate BETWEEN :startDate AND :endDate " +
            "AND s.status <> com.fa26se040.icss.enums.ShiftStatus.CANCELLED " +
            "AND (:teamId IS NULL OR (t IS NOT NULL AND t.id = :teamId)) " +
            "ORDER BY g.fullName ASC, s.shiftDate ASC")
    List<GuardShift> findShiftsForRotationReport(
            @Param("startDate") LocalDate startDate,
            @Param("endDate") LocalDate endDate,
            @Param("teamId") UUID teamId
    );
}
