package com.fa26se040.icss.service;

import com.fa26se040.icss.entity.GuardShift;
import com.fa26se040.icss.entity.SecurityIncident;
import com.fa26se040.icss.entity.User;
import com.fa26se040.icss.enums.ConfigKey;
import com.fa26se040.icss.enums.ShiftStatus;
import com.fa26se040.icss.repository.OnDutyGuardQueryRepository;
import com.fa26se040.icss.util.StringNormalizer;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.Predicate;

/**
 * Chọn người nhận cảnh báo sự cố theo ca trực (BR-IE-01 / BR-IE-02).
 */
@Service
@RequiredArgsConstructor
public class IncidentRecipientResolver {

    private static final ZoneId VN_ZONE = ZoneId.of("Asia/Ho_Chi_Minh");

    /** Các trạng thái ca đang có hiệu lực phân công cho cảnh báo realtime. */
    static final Set<ShiftStatus> ACTIVE_ASSIGNED_STATUSES =
            Set.of(ShiftStatus.SCHEDULED, ShiftStatus.CHECKED_IN);

    /** Các trạng thái ca mà bảo vệ được phân công (kể cả đã hoàn thành) dùng để lọc lịch sử sự cố trên mobile. */
    static final Set<ShiftStatus> ASSIGNED_SHIFT_STATUSES =
            Set.of(ShiftStatus.SCHEDULED, ShiftStatus.CHECKED_IN, ShiftStatus.COMPLETED);

    private final OnDutyGuardQueryRepository onDutyGuardQueryRepository;
    private final SystemConfigService systemConfigService;

    /**
     * C1: true nếu bảo vệ đang trong ca tại thời điểm {@code at} (giờ Việt Nam). Định nghĩa dùng chung cho nhận cảnh báo,
     * nhận sự cố, miễn cảnh báo xâm nhập ban đêm và module ra vào.
     *
     * <p>Đang trong ca = tài khoản đang hoạt động ({@code isActive = true}, {@code deletedAt IS NULL}) và có ít nhất một
     * ca của hôm qua hoặc hôm nay thoả {@link #isOnShift}. Ca qua đêm (end &lt; start) kết thúc vào ngày hôm sau.</p>
     */
    public boolean isGuardOnShift(User guard, OffsetDateTime at) {
        if (guard == null || guard.getId() == null || at == null || !isActiveAccount(guard)) {
            return false;
        }
        LocalDateTime nowLocal = at.atZoneSameInstant(VN_ZONE).toLocalDateTime();
        LocalDate today = nowLocal.toLocalDate();
        int window = checkInWindowMinutes();
        List<GuardShift> shifts = onDutyGuardQueryRepository.findByGuardIdAndStatusInAndShiftDateBetween(
                guard.getId(), ACTIVE_ASSIGNED_STATUSES, today.minusDays(1), today);
        if (shifts == null) {
            return false;
        }
        for (GuardShift shift : shifts) {
            if (isOnShift(shift, nowLocal, window)) {
                return true;
            }
        }
        return false;
    }

    /**
     * C1 cho một ca, N = {@code checkInWindowMinutes} (GUARD_SHIFT_CHECK_IN_WINDOW_MINUTES):
     * <ul>
     *   <li>CHECKED_IN: start − N ≤ now &lt; end;</li>
     *   <li>SCHEDULED: start − N ≤ now ≤ start + N (còn trong khung nhận ca);</li>
     *   <li>trạng thái khác: không.</li>
     * </ul>
     * Ca qua đêm (end &lt; start): end thuộc ngày hôm sau.
     */
    static boolean isOnShift(GuardShift shift, LocalDateTime nowLocal, int checkInWindowMinutes) {
        if (shift == null || nowLocal == null || shift.getStatus() == null || shift.getShiftDate() == null
                || shift.getStartTime() == null || shift.getEndTime() == null) {
            return false;
        }
        LocalDateTime start = shift.getShiftDate().atTime(shift.getStartTime());
        LocalDateTime earliest = start.minusMinutes(checkInWindowMinutes);
        if (nowLocal.isBefore(earliest)) {
            return false;
        }
        return switch (shift.getStatus()) {
            case CHECKED_IN -> nowLocal.isBefore(shiftEnd(shift));
            case SCHEDULED -> !nowLocal.isAfter(start.plusMinutes(checkInWindowMinutes));
            default -> false;
        };
    }

    /** N của C1, đọc mỗi lần gọi để sửa trên màn Cấu hình có hiệu lực ngay. */
    private int checkInWindowMinutes() {
        return systemConfigService.getIntWithinBounds(ConfigKey.GUARD_SHIFT_CHECK_IN_WINDOW_MINUTES);
    }

    /**
     * BR-IE-02 (C1): bảo vệ đang trực = có ca SCHEDULED hoặc CHECKED_IN của hôm nay / hôm qua thoả {@link #isOnShift}
     * tại {@code now} (giờ Việt Nam). Ca CHECKED_IN đã quá giờ kết thúc (quên trả ca) và ca SCHEDULED đã quá khung nhận
     * ca bị loại. Tài khoản bị vô hiệu hoá hoặc đã xoá mềm bị loại dù còn ca. Nhiều ca khớp -> mỗi bảo vệ một lần, giữ
     * thứ tự ca.
     */
    public List<User> findOnDutyGuards(OffsetDateTime now) {
        LocalDateTime nowLocal = now.atZoneSameInstant(VN_ZONE).toLocalDateTime();
        LocalDate today = nowLocal.toLocalDate();
        int window = checkInWindowMinutes();

        List<GuardShift> shifts = onDutyGuardQueryRepository.findByStatusInAndShiftDateBetween(
                ACTIVE_ASSIGNED_STATUSES, today.minusDays(1), today);

        Map<UUID, User> guards = new LinkedHashMap<>();
        for (GuardShift shift : shifts) {
            User guard = shift.getGuard();
            if (guard == null || guard.getId() == null || !isActiveAccount(guard) || !isOnShift(shift, nowLocal, window)) {
                continue;
            }
            guards.putIfAbsent(guard.getId(), guard);
        }
        return new ArrayList<>(guards.values());
    }

    /**
     * V151: tìm bảo vệ đang trực (C1, tài khoản hoạt động) thuộc toà nhà của camera.
     * Nếu camera chưa gắn toà nhà hoặc toà nhà đó hiện không có ca trực nào khớp, fallback trả về toàn bộ
     * bảo vệ đang trực toàn khuôn viên để không bỏ sót cảnh báo mất góc nhìn camera.
     */
    public List<User> findOnDutyGuardsForCameraBuilding(OffsetDateTime now, UUID buildingId, String buildingName) {
        LocalDateTime nowLocal = now.atZoneSameInstant(VN_ZONE).toLocalDateTime();
        LocalDate today = nowLocal.toLocalDate();
        boolean hasBuildingName = buildingName != null && !buildingName.isBlank();
        int window = checkInWindowMinutes();

        List<GuardShift> shifts = onDutyGuardQueryRepository.findByStatusInAndShiftDateBetween(
                ACTIVE_ASSIGNED_STATUSES, today.minusDays(1), today);

        Map<UUID, User> allOnDuty = new LinkedHashMap<>();
        Map<UUID, User> matchedBuilding = new LinkedHashMap<>();
        for (GuardShift shift : shifts) {
            User guard = shift.getGuard();
            if (guard == null || guard.getId() == null || !isActiveAccount(guard) || !isOnShift(shift, nowLocal, window)) {
                continue;
            }
            allOnDuty.putIfAbsent(guard.getId(), guard);
            if (shift.getBuilding() != null) {
                boolean idMatch = buildingId != null && buildingId.equals(shift.getBuilding().getId());
                boolean nameMatch = hasBuildingName && shift.getBuilding().getName() != null
                        && StringNormalizer.matchesBuildingName(buildingName, shift.getBuilding().getName());
                if (idMatch || nameMatch) {
                    matchedBuilding.putIfAbsent(guard.getId(), guard);
                }
            }
        }
        return !matchedBuilding.isEmpty()
                ? new ArrayList<>(matchedBuilding.values())
                : new ArrayList<>(allOnDuty.values());
    }

    /**
     * V93 (BR-DSP-02, BR-DSP-13, BR-GB-07): ứng viên bước 1 của một sự cố. Không đổi {@link #findOnDutyGuards}.
     *
     * <p>Bắt đầu từ cùng tập ca như {@link #findOnDutyGuards} (C1, tài khoản hoạt động), rồi giữ
     * bảo vệ: ca có toà và toà của ca = {@code incidentBuildingId} (ca không có toà -> không vào bước 1) · có phiên STOMP
     * từ mobile · không nằm trong {@code excludedGuardIds} (đang giữ sự cố CLAIMED, đang có lời mời chờ) · khác người bị
     * nhận diện trong sự cố ({@code subjectUserCode}, so không phân biệt hoa thường).</p>
     *
     * <p>Vị trí trực (E11): trong số còn lại, chỉ giữ người có vị trí trực thuộc {@code dispatchablePostCodes}; nếu không
     * còn ai thì bỏ điều kiện vị trí. Vị trí trực đọc qua {@link #currentDutyPost}. Thứ tự giữ theo ca; xếp hạng ở
     * IncidentDispatchService.</p>
     *
     * @param incidentBuildingId toà của khu vực xảy ra sự cố; null -> không có ứng viên
     */
    public List<User> findDispatchCandidates(OffsetDateTime now, UUID incidentBuildingId, String subjectUserCode,
                                             Set<UUID> excludedGuardIds, Predicate<UUID> hasMobileSession,
                                             Set<String> dispatchablePostCodes) {
        if (incidentBuildingId == null) {
            return List.of();
        }
        LocalDateTime nowLocal = now.atZoneSameInstant(VN_ZONE).toLocalDateTime();
        LocalDate today = nowLocal.toLocalDate();
        String subject = subjectUserCode == null || subjectUserCode.isBlank()
                ? null : subjectUserCode.trim().toUpperCase(Locale.ROOT);
        int window = checkInWindowMinutes();

        List<GuardShift> shifts = onDutyGuardQueryRepository.findByStatusInAndShiftDateBetween(
                ACTIVE_ASSIGNED_STATUSES, today.minusDays(1), today);

        Map<UUID, User> eligible = new LinkedHashMap<>();
        Map<UUID, User> atDispatchablePost = new LinkedHashMap<>();
        for (GuardShift shift : shifts) {
            User guard = shift.getGuard();
            if (guard == null || guard.getId() == null || !isActiveAccount(guard) || !isOnShift(shift, nowLocal, window)) {
                continue;
            }
            if (shift.getBuilding() == null || !incidentBuildingId.equals(shift.getBuilding().getId())) {
                continue;
            }
            if (excludedGuardIds != null && excludedGuardIds.contains(guard.getId())) {
                continue;
            }
            if (subject != null && guard.getUserCode() != null
                    && subject.equals(guard.getUserCode().trim().toUpperCase(Locale.ROOT))) {
                continue;
            }
            if (hasMobileSession == null || !hasMobileSession.test(guard.getId())) {
                continue;
            }
            eligible.putIfAbsent(guard.getId(), guard);
            String post = currentDutyPost(shift);
            if (dispatchablePostCodes != null && post != null && dispatchablePostCodes.contains(post)) {
                atDispatchablePost.putIfAbsent(guard.getId(), guard);
            }
        }
        return new ArrayList<>(atDispatchablePost.isEmpty() ? eligible.values() : atDispatchablePost.values());
    }

    /**
     * Tìm bảo vệ được phân công vào ca trực (SCHEDULED hoặc CHECKED_IN) có khung giờ chứa thời điểm {@code at}.
     * Dùng để gửi cảnh báo sự cố tới kênh riêng /topic/guards/{id}/alerts trên app mobile của bảo vệ được phân công.
     */
    public List<User> findAssignedGuardsAt(OffsetDateTime at) {
        if (at == null) {
            return List.of();
        }
        LocalDateTime targetLocal = at.atZoneSameInstant(VN_ZONE).toLocalDateTime();
        LocalDate today = targetLocal.toLocalDate();

        List<GuardShift> shifts = onDutyGuardQueryRepository.findByStatusInAndShiftDateBetween(
                ACTIVE_ASSIGNED_STATUSES, today.minusDays(1), today);
        if (shifts == null || shifts.isEmpty()) {
            return List.of();
        }

        Map<UUID, User> guards = new LinkedHashMap<>();
        for (GuardShift shift : shifts) {
            User guard = shift.getGuard();
            if (guard == null || guard.getId() == null || !isActiveAccount(guard) || !isWithinShift(shift, targetLocal)) {
                continue;
            }
            guards.putIfAbsent(guard.getId(), guard);
        }
        return new ArrayList<>(guards.values());
    }

    /**
     * Lọc danh sách sự cố chỉ giữ lại những sự cố có thời điểm phát hiện nằm trong ca mà bảo vệ {@code guardId}
     * được phân công (SCHEDULED, CHECKED_IN, COMPLETED). Không khớp ca nào -> trả về danh sách rỗng.
     */
    public List<SecurityIncident> filterIncidentsForAssignedShifts(List<SecurityIncident> incidents, UUID guardId) {
        if (incidents == null || incidents.isEmpty() || guardId == null) {
            return List.of();
        }
        LocalDate minDate = null;
        LocalDate maxDate = null;
        for (SecurityIncident incident : incidents) {
            OffsetDateTime ts = incidentTimestamp(incident);
            if (ts == null) {
                continue;
            }
            LocalDate d = ts.atZoneSameInstant(VN_ZONE).toLocalDate();
            if (minDate == null || d.isBefore(minDate)) {
                minDate = d;
            }
            if (maxDate == null || d.isAfter(maxDate)) {
                maxDate = d;
            }
        }
        if (minDate == null) {
            return List.of();
        }

        // Lùi 1 ngày ở minDate để xét cả ca qua đêm bắt đầu từ ngày hôm trước
        List<GuardShift> shifts = onDutyGuardQueryRepository.findByGuardIdAndStatusInAndShiftDateBetween(
                guardId, ASSIGNED_SHIFT_STATUSES, minDate.minusDays(1), maxDate);
        if (shifts == null || shifts.isEmpty()) {
            return List.of();
        }

        List<SecurityIncident> matched = new ArrayList<>();
        for (SecurityIncident incident : incidents) {
            OffsetDateTime ts = incidentTimestamp(incident);
            if (ts == null) {
                continue;
            }
            LocalDateTime detectedLocal = ts.atZoneSameInstant(VN_ZONE).toLocalDateTime();
            boolean inAssignedShift = shifts.stream().anyMatch(shift -> isWithinShift(shift, detectedLocal));
            if (inAssignedShift) {
                matched.add(incident);
            }
        }
        return matched;
    }

    private static OffsetDateTime incidentTimestamp(SecurityIncident incident) {
        if (incident == null) {
            return null;
        }
        return incident.getDetectedAt() != null ? incident.getDetectedAt() : incident.getCreatedAt();
    }

    /**
     * K10-a: vị trí trực hiện tại của bảo vệ = vị trí của ca đang trực. Mọi chỗ đọc vị trí trực đi qua method này để sau
     * nâng lên phương án bảo vệ tự đổi vị trí trong ca mà không sửa chỗ gọi.
     */
    static String currentDutyPost(GuardShift shift) {
        return shift.getDutyPostCode();
    }

    /** isActive = true và chưa xoá mềm (deletedAt IS NULL). */
    static boolean isActiveAccount(User guard) {
        return Boolean.TRUE.equals(guard.getIsActive()) && guard.getDeletedAt() == null;
    }

    /** [shiftDate start, end); end &lt; start -> end thuộc ngày hôm sau. */
    static boolean isWithinShift(GuardShift shift, LocalDateTime nowLocal) {
        if (shift.getShiftDate() == null || shift.getStartTime() == null || shift.getEndTime() == null) {
            return false;
        }
        LocalDateTime start = shift.getShiftDate().atTime(shift.getStartTime());
        return !nowLocal.isBefore(start) && nowLocal.isBefore(shiftEnd(shift));
    }

    /** Giờ kết thúc ca (giờ Việt Nam); end &lt; start -> end thuộc ngày hôm sau. */
    static LocalDateTime shiftEnd(GuardShift shift) {
        LocalDate endDate = shift.getEndTime().isBefore(shift.getStartTime())
                ? shift.getShiftDate().plusDays(1)
                : shift.getShiftDate();
        return endDate.atTime(shift.getEndTime());
    }
}
