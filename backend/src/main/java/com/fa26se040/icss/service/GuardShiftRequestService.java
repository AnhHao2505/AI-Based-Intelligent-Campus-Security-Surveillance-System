package com.fa26se040.icss.service;

import com.fa26se040.icss.dto.accesscontrol.snapshot.GuardShiftAuditSnapshot;
import com.fa26se040.icss.dto.accesscontrol.snapshot.GuardShiftRequestAuditSnapshot;
import com.fa26se040.icss.dto.audit.AuditActor;
import com.fa26se040.icss.dto.guard.AvailableSubstituteDto;
import com.fa26se040.icss.dto.guard.AvailableSwapShiftDto;
import com.fa26se040.icss.dto.guard.GuardShiftRequestCreateDto;
import com.fa26se040.icss.dto.guard.GuardShiftRequestResponseDto;
import com.fa26se040.icss.dto.guard.GuardShiftRequestReviewDto;
import com.fa26se040.icss.entity.GuardShift;
import com.fa26se040.icss.entity.GuardShiftRequest;
import com.fa26se040.icss.entity.Notification;
import com.fa26se040.icss.entity.User;
import com.fa26se040.icss.enums.*;
import com.fa26se040.icss.exception.ConcurrentReviewException;
import com.fa26se040.icss.repository.GuardShiftRepository;
import com.fa26se040.icss.repository.GuardShiftRequestRepository;
import com.fa26se040.icss.repository.NotificationRepository;
import com.fa26se040.icss.repository.UserRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.DayOfWeek;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.OffsetDateTime;
import java.time.format.DateTimeFormatter;
import java.time.temporal.TemporalAdjusters;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.UUID;
import java.util.stream.Collectors;

@Service
@RequiredArgsConstructor
@Slf4j
public class GuardShiftRequestService {

    public static final String REF_TYPE_SHIFT_REQUEST = "GUARD_SHIFT_REQUEST";

    private final GuardShiftRequestRepository requestRepository;
    private final GuardShiftRepository shiftRepository;
    private final UserRepository userRepository;
    private final NotificationRepository notificationRepository;
    private final AuditService auditService;

    /**
     * Finds guards who have a day off (OFF) on shiftId date and satisfy circadian fatigue.
     * Used by Manager (FM) when assigning a replacement for LEAVE_REQUEST.
     */
    @Transactional(readOnly = true)
    public List<AvailableSubstituteDto> getAvailableSubstitutes(UUID shiftId, String requesterEmail) {
        GuardShift shift = shiftRepository.findById(shiftId)
                .orElseThrow(() -> new IllegalArgumentException("Không tìm thấy ca trực"));

        User requester = userRepository.findByEmail(requesterEmail)
                .orElseThrow(() -> new IllegalArgumentException("Không tìm thấy thông tin tài khoản"));

        User shiftGuard = shift.getGuard();
        boolean isShiftOwner = shiftGuard != null && shiftGuard.getId().equals(requester.getId());
        boolean isManager = requester.getRole() == Role.ADMIN || requester.getRole() == Role.FACILITY_MANAGER;

        if (!isShiftOwner && !isManager) {
            throw new IllegalArgumentException("Bạn chỉ có thể tìm người trực thay cho ca trực của chính mình");
        }

        // Fetch all active guards across the entire facility
        List<User> allCandidates = userRepository.findByRoleAndDeletedAtIsNullAndIsActiveTrue(Role.GUARD);

        UUID currentTeamId = (shiftGuard != null && shiftGuard.getTeam() != null) ? shiftGuard.getTeam().getId() : null;

        List<AvailableSubstituteDto> availableGuards = new ArrayList<>();

        for (User candidate : allCandidates) {
            if (shiftGuard != null && candidate.getId().equals(shiftGuard.getId())) {
                continue;
            }

            // Rule 1: Strict 1-shift/day. Candidate must have NO active shifts on that day.
            List<GuardShift> candidateShiftsToday = shiftRepository.findByGuardIdAndShiftDateAndStatusNot(
                    candidate.getId(), shift.getShiftDate(), ShiftStatus.CANCELLED
            );
            if (!candidateShiftsToday.isEmpty()) {
                continue;
            }

            // Rule 2A: Backward Circadian Fatigue Check. If target shift is Morning (06:00),
            // candidate must NOT have worked previous day's Night shift (which ends at 06:00).
            if (shift.getShiftType() == ShiftType.SHIFT_MORNING) {
                LocalDate previousDay = shift.getShiftDate().minusDays(1);
                List<GuardShift> candidateShiftsYesterday = shiftRepository.findByGuardIdAndShiftDateAndStatusNot(
                        candidate.getId(), previousDay, ShiftStatus.CANCELLED
                );
                boolean workedNightYesterday = candidateShiftsYesterday.stream()
                        .anyMatch(s -> s.getShiftType() == ShiftType.SHIFT_NIGHT);
                if (workedNightYesterday) {
                    continue;
                }
            }

            // Rule 2B: Forward Circadian Fatigue Check. If target shift is Night (22:00 - 06:00),
            // candidate must NOT have scheduled Morning shift (06:00 - 14:00) on the following day (shiftDate + 1),
            // otherwise candidate would work from 22:00 to 14:00 with 0h rest!
            if (shift.getShiftType() == ShiftType.SHIFT_NIGHT) {
                LocalDate nextDay = shift.getShiftDate().plusDays(1);
                List<GuardShift> candidateShiftsTomorrow = shiftRepository.findByGuardIdAndShiftDateAndStatusNot(
                        candidate.getId(), nextDay, ShiftStatus.CANCELLED
                );
                boolean hasMorningTomorrow = candidateShiftsTomorrow.stream()
                        .anyMatch(s -> s.getShiftType() == ShiftType.SHIFT_MORNING);
                if (hasMorningTomorrow) {
                    continue;
                }
            }

            boolean isSameTeam = currentTeamId != null && candidate.getTeam() != null && currentTeamId.equals(candidate.getTeam().getId());

            availableGuards.add(AvailableSubstituteDto.builder()
                    .id(candidate.getId())
                    .userCode(candidate.getUserCode())
                    .fullName(candidate.getFullName())
                    .email(candidate.getEmail())
                    .teamId(candidate.getTeam() != null ? candidate.getTeam().getId() : null)
                    .teamName(candidate.getTeam() != null ? candidate.getTeam().getTeamName() : "Chưa phân đội")
                    .isSameTeam(isSameTeam)
                    .build());
        }

        // Sort: Prioritize same team first, then by team name, then by full name
        availableGuards.sort((g1, g2) -> {
            boolean same1 = Boolean.TRUE.equals(g1.getIsSameTeam());
            boolean same2 = Boolean.TRUE.equals(g2.getIsSameTeam());
            if (same1 != same2) {
                return same1 ? -1 : 1;
            }
            int teamCmp = (g1.getTeamName() != null ? g1.getTeamName() : "").compareTo(g2.getTeamName() != null ? g2.getTeamName() : "");
            if (teamCmp != 0) return teamCmp;
            return g1.getFullName().compareTo(g2.getFullName());
        });

        return availableGuards;
    }

    /**
     * Finds candidate shifts of colleagues that can be mutually exchanged (2-way swap)
     * with the current shift Sa.
     */
    @Transactional(readOnly = true)
    public List<AvailableSwapShiftDto> getAvailableSwapShifts(UUID shiftId, String requesterEmail) {
        GuardShift sa = shiftRepository.findById(shiftId)
                .orElseThrow(() -> new IllegalArgumentException("Không tìm thấy ca trực"));

        User requester = userRepository.findByEmail(requesterEmail)
                .orElseThrow(() -> new IllegalArgumentException("Không tìm thấy thông tin tài khoản"));

        User guardA = sa.getGuard();
        boolean isShiftOwner = guardA != null && guardA.getId().equals(requester.getId());
        boolean isManager = requester.getRole() == Role.ADMIN || requester.getRole() == Role.FACILITY_MANAGER;

        if (!isShiftOwner && !isManager) {
            throw new IllegalArgumentException("Bạn chỉ có thể tìm ca đổi cho ca trực của chính mình");
        }

        if (guardA == null || guardA.getTeam() == null) {
            log.warn("Shift guard does not belong to any team");
            return new ArrayList<>();
        }

        UUID teamId = guardA.getTeam().getId();
        List<User> teamMembers = userRepository.findByTeamIdAndDeletedAtIsNullAndIsActiveTrue(teamId);
        List<User> unassignedGuards = userRepository.findByRoleAndTeamIsNullAndDeletedAtIsNullAndIsActiveTrue(Role.GUARD);

        List<User> allCandidates = new ArrayList<>(teamMembers);
        allCandidates.addAll(unassignedGuards);

        LocalDateTime now = LocalDateTime.now();
        LocalDate today = now.toLocalDate();
        // Limit swap scope strictly to the same week of shift Sa (Monday to Sunday)
        LocalDate weekStart = sa.getShiftDate().with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY));
        LocalDate weekEnd = sa.getShiftDate().with(TemporalAdjusters.nextOrSame(DayOfWeek.SUNDAY));
        LocalDate windowStart = today.isAfter(weekStart) ? today : weekStart;
        LocalDate windowEnd = weekEnd;

        List<AvailableSwapShiftDto> result = new ArrayList<>();

        for (User guardB : allCandidates) {
            if (guardB.getId().equals(guardA.getId())) {
                continue;
            }

            // Fetch candidate shifts of guard B
            List<GuardShift> bShifts = shiftRepository.findByGuardIdAndShiftDateBetweenOrderByShiftDateAscStartTimeAsc(
                    guardB.getId(), windowStart, windowEnd
            );

            for (GuardShift sb : bShifts) {
                // Luật đổi ca dùng chung với tạo đơn và duyệt đơn
                if (swapRuleViolation(sa, sb, now) != null) {
                    continue;
                }

                // Add valid swap option
                result.add(AvailableSwapShiftDto.builder()
                        .targetShiftId(sb.getId())
                        .guardId(guardB.getId())
                        .userCode(guardB.getUserCode())
                        .fullName(guardB.getFullName())
                        .email(guardB.getEmail())
                        .teamName(guardB.getTeam() != null ? guardB.getTeam().getTeamName() : "Chưa phân đội")
                        .shiftDate(sb.getShiftDate())
                        .shiftType(sb.getShiftType())
                        .shiftTypeName(getShiftTypeName(sb.getShiftType()))
                        .startTime(sb.getStartTime())
                        .endTime(sb.getEndTime())
                        .building(shiftBuildingName(sb))
                        .build());
            }
        }

        // Sort candidates by Shift Date -> Start Time -> Guard Name
        result.sort(Comparator.comparing(AvailableSwapShiftDto::getShiftDate)
                .thenComparing(AvailableSwapShiftDto::getStartTime)
                .thenComparing(AvailableSwapShiftDto::getFullName));

        return result;
    }

    /**
     * Luật đổi ca A ↔ B dùng chung cho gợi ý ca đổi ({@link #getAvailableSwapShifts}), tạo đơn và duyệt đơn.
     * A = chủ ca {@code sa}, B = chủ ca {@code sb}:
     * <ul>
     *   <li>A thuộc một đội; B là GUARD đang hoạt động, chưa bị xoá, cùng đội với A hoặc chưa có đội;</li>
     *   <li>Sa và Sb đều SCHEDULED và chưa bắt đầu; Sb cùng tuần (Thứ 2 – Chủ nhật) với Sa, từ hôm nay trở đi;</li>
     *   <li>cùng ngày: hai ca khác loại; khác ngày: A không có ca nào (khác CANCELLED) vào ngày của Sb và ngược lại;</li>
     *   <li>nghỉ sau ca đêm cho cả hai chiều: không nhận ca sáng ngay sau ca đêm, không nhận ca đêm khi hôm sau có ca sáng
     *   (ca mỗi người nhường đi trong lần đổi không tính).</li>
     * </ul>
     *
     * @return null nếu hợp lệ, ngược lại câu báo lỗi tiếng Việt
     */
    private String swapRuleViolation(GuardShift sa, GuardShift sb, LocalDateTime now) {
        User guardA = sa.getGuard();
        User guardB = sb.getGuard();
        if (guardA == null || guardA.getTeam() == null) {
            return "Bảo vệ chưa thuộc đội nào nên không thể đổi ca";
        }
        if (guardB == null) {
            return "Ca trực đối ứng chưa có người đảm nhiệm";
        }
        if (guardB.getId().equals(guardA.getId()) || sb.getId().equals(sa.getId())) {
            return "Không thể chọn ca trực của chính mình để đổi";
        }
        if (guardB.getRole() != Role.GUARD || !Boolean.TRUE.equals(guardB.getIsActive()) || guardB.getDeletedAt() != null) {
            return "Đồng nghiệp " + guardB.getFullName() + " không còn là bảo vệ đang hoạt động";
        }
        if (guardB.getTeam() != null && !guardB.getTeam().getId().equals(guardA.getTeam().getId())) {
            return "Chỉ được đổi ca với đồng nghiệp cùng đội hoặc bảo vệ chưa phân đội";
        }
        if (sa.getStatus() != ShiftStatus.SCHEDULED || now.isAfter(LocalDateTime.of(sa.getShiftDate(), sa.getStartTime()))) {
            return "Ca trực cần đổi phải ở trạng thái ĐÃ LÊN LỊCH và chưa bắt đầu";
        }
        if (sb.getStatus() != ShiftStatus.SCHEDULED) {
            return "Ca trực đối ứng phải ở trạng thái ĐÃ LÊN LỊCH";
        }
        if (now.isAfter(LocalDateTime.of(sb.getShiftDate(), sb.getStartTime()))) {
            return "Ca trực đối ứng đã diễn ra, không thể đổi";
        }

        LocalDate today = now.toLocalDate();
        LocalDate weekStart = sa.getShiftDate().with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY));
        LocalDate weekEnd = sa.getShiftDate().with(TemporalAdjusters.nextOrSame(DayOfWeek.SUNDAY));
        LocalDate windowStart = today.isAfter(weekStart) ? today : weekStart;
        if (sb.getShiftDate().isBefore(windowStart) || sb.getShiftDate().isAfter(weekEnd)) {
            return "Chỉ được đổi ca trong cùng tuần (Thứ 2 – Chủ nhật) với ca cần đổi";
        }

        LocalDate dateA = sa.getShiftDate();
        LocalDate dateB = sb.getShiftDate();
        if (dateA.equals(dateB)) {
            if (sa.getShiftType() == sb.getShiftType()) {
                return "Không thể đổi hai ca cùng loại trong cùng một ngày";
            }
        } else {
            if (!shiftRepository.findByGuardIdAndShiftDateAndStatusNot(guardA.getId(), dateB, ShiftStatus.CANCELLED).isEmpty()) {
                return guardA.getFullName() + " đã có ca trực khác vào ngày " + formatDate(dateB);
            }
            if (!shiftRepository.findByGuardIdAndShiftDateAndStatusNot(guardB.getId(), dateA, ShiftStatus.CANCELLED).isEmpty()) {
                return guardB.getFullName() + " đã có ca trực khác vào ngày " + formatDate(dateA);
            }
        }
        // A nhận Sb (bỏ ca Sa), B nhận Sa (bỏ ca Sb)
        String restA = restAfterNightViolation(guardA, dateB, sb.getShiftType(), sa.getId());
        if (restA != null) {
            return restA;
        }
        return restAfterNightViolation(guardB, dateA, sa.getShiftType(), sb.getId());
    }

    /**
     * Nghỉ sau ca đêm khi {@code guard} nhận ca loại {@code type} vào ngày {@code date}: ca sáng không ngay sau ca đêm hôm
     * trước, ca đêm không khi hôm sau có ca sáng. Ca {@code givenUpShiftId} (ca bảo vệ nhường đi) không tính.
     */
    private String restAfterNightViolation(User guard, LocalDate date, ShiftType type, UUID givenUpShiftId) {
        if (type == ShiftType.SHIFT_MORNING
                && hasActiveShiftOfType(guard.getId(), date.minusDays(1), ShiftType.SHIFT_NIGHT, givenUpShiftId)) {
            return guard.getFullName() + " vừa trực ca đêm hôm trước, không thể nhận ca sáng ngày " + formatDate(date);
        }
        if (type == ShiftType.SHIFT_NIGHT
                && hasActiveShiftOfType(guard.getId(), date.plusDays(1), ShiftType.SHIFT_MORNING, givenUpShiftId)) {
            return guard.getFullName() + " có ca sáng ngày hôm sau, không thể nhận ca đêm ngày " + formatDate(date);
        }
        return null;
    }

    private boolean hasActiveShiftOfType(UUID guardId, LocalDate date, ShiftType type, UUID excludedShiftId) {
        return shiftRepository.findByGuardIdAndShiftDateAndStatusNot(guardId, date, ShiftStatus.CANCELLED).stream()
                .filter(s -> excludedShiftId == null || !excludedShiftId.equals(s.getId()))
                .anyMatch(s -> s.getShiftType() == type);
    }

    private static boolean sameUser(User a, User b) {
        return a != null && b != null && a.getId() != null && a.getId().equals(b.getId());
    }

    /** V155: toà của ca -> toà của đội của bảo vệ -> mô tả đội. */
    private static String shiftBuildingName(GuardShift s) {
        if (s.getBuilding() != null) {
            return s.getBuilding().getName();
        }
        if (s.getGuard() != null && s.getGuard().getTeam() != null) {
            return s.getGuard().getTeam().getBuilding() != null
                    ? s.getGuard().getTeam().getBuilding().getName()
                    : s.getGuard().getTeam().getDescription();
        }
        return null;
    }

    private static String formatDate(LocalDate date) {
        return date.format(DateTimeFormatter.ofPattern("dd/MM/yyyy"));
    }

    private String getShiftTypeName(ShiftType type) {
        if (type == null) return "";
        return switch (type) {
            case SHIFT_MORNING -> "Ca Sáng (06:00 - 14:00)";
            case SHIFT_AFTERNOON -> "Ca Chiều (14:00 - 22:00)";
            case SHIFT_NIGHT -> "Ca Đêm (22:00 - 06:00)";
        };
    }

    @Transactional
    public GuardShiftRequestResponseDto createRequest(GuardShiftRequestCreateDto dto, String requesterEmail) {
        User requester = userRepository.findByEmail(requesterEmail)
                .orElseThrow(() -> new IllegalArgumentException("Không tìm thấy thông tin tài khoản"));

        GuardShift shift = shiftRepository.findById(dto.getShiftId())
                .orElseThrow(() -> new IllegalArgumentException("Không tìm thấy ca trực"));

        if (!shift.getGuard().getId().equals(requester.getId())) {
            throw new IllegalArgumentException("Bạn chỉ có thể tạo đơn cho ca trực của chính mình");
        }

        if (shift.getStatus() != ShiftStatus.SCHEDULED) {
            throw new IllegalStateException("Chỉ có thể xin đổi ca hoặc nghỉ phép cho ca trực ở trạng thái ĐÃ LÊN LỊCH");
        }

        // Lead time checks
        LocalDateTime now = LocalDateTime.now();
        LocalDateTime shiftStart = LocalDateTime.of(shift.getShiftDate(), shift.getStartTime());

        if (now.isAfter(shiftStart)) {
            throw new IllegalStateException("Không thể tạo đơn cho ca trực đã diễn ra");
        }

        if (dto.getRequestType() == GuardShiftRequestType.SWAP_SHIFT && now.isAfter(shiftStart.minusHours(2))) {
            throw new IllegalStateException("Yêu cầu đổi ca phải được gửi trước giờ bắt đầu ca ít nhất 2 giờ để kịp thời xác nhận");
        }

        // Ca đã nằm trong một đơn chờ duyệt (là ca cần đổi / nghỉ hoặc là ca đối ứng của đơn khác)
        if (requestRepository.existsPendingRequestInvolvingShifts(List.of(shift.getId()))) {
            throw new IllegalStateException("Ca trực này đã có một đơn đang chờ phê duyệt. Vui lòng chờ phản hồi trước khi gửi đơn mới.");
        }

        User substituteGuard = null;
        GuardShift targetShift = null;

        if (dto.getRequestType() == GuardShiftRequestType.SWAP_SHIFT) {
            if (dto.getTargetShiftId() == null) {
                throw new IllegalArgumentException("Vui lòng chọn ca trực của đồng nghiệp để thực hiện đổi ca");
            }

            targetShift = shiftRepository.findById(dto.getTargetShiftId())
                    .orElseThrow(() -> new IllegalArgumentException("Không tìm thấy ca trực đối ứng của đồng nghiệp"));

            substituteGuard = targetShift.getGuard();
            String violation = swapRuleViolation(shift, targetShift, now);
            if (violation != null) {
                throw new IllegalStateException(violation);
            }
            if (requestRepository.existsPendingRequestInvolvingShifts(List.of(targetShift.getId()))) {
                throw new IllegalStateException("Ca trực đối ứng đang nằm trong một đơn khác chờ phê duyệt, vui lòng chọn ca khác.");
            }
        }

        String finalReason = dto.getReason();
        if (finalReason == null || finalReason.isBlank()) {
            if (dto.getRequestType() == GuardShiftRequestType.SWAP_SHIFT) {
                finalReason = "Đổi ca trực cùng tuần với đồng nghiệp";
            } else {
                throw new IllegalArgumentException("Vui lòng nhập lý do xin nghỉ phép");
            }
        } else {
            finalReason = finalReason.trim();
        }

        GuardShiftRequest request = GuardShiftRequest.builder()
                .requester(requester)
                .shift(shift)
                .requestType(dto.getRequestType())
                .substituteGuard(substituteGuard)
                .targetShift(targetShift)
                .shiftDateSnapshot(shift.getShiftDate())
                .shiftTypeSnapshot(shift.getShiftType() != null ? shift.getShiftType().name() : null)
                .startTimeSnapshot(shift.getStartTime())
                .endTimeSnapshot(shift.getEndTime())
                .reason(finalReason)
                .status(GuardShiftRequestStatus.PENDING)
                .build();

        GuardShiftRequest saved = requestRepository.save(request);
        GuardShiftRequest effective = saved != null ? saved : request;
        if (auditService != null) {
            auditService.record(
                    AuditTargetType.GUARD_SHIFT_REQUEST,
                    AuditAction.CREATE,
                    effective.getId() != null ? effective.getId().toString() : "UNKNOWN",
                    null,
                    requester,
                    null,
                    GuardShiftRequestAuditSnapshot.from(effective),
                    truncateReason(effective.getReason()),
                    AuditActor.user(requester)
            );
        }
        log.info("Guard [{}] submitted [{}] request [{}] for shift [{}] on [{}]",
                requester.getFullName(), effective.getRequestType(), effective.getId(), shift.getId(), shift.getShiftDate());

        return mapToDto(effective);
    }

    @Transactional(readOnly = true)
    public List<GuardShiftRequestResponseDto> getMyRequests(String guardEmail) {
        User user = userRepository.findByEmail(guardEmail)
                .orElseThrow(() -> new IllegalArgumentException("Không tìm thấy thông tin tài khoản"));

        return requestRepository.findMyRequests(user.getId()).stream()
                .map(r -> {
                    GuardShiftRequestResponseDto dto = mapToDto(r);
                    // Hide requester's private leave reason if current user is only the substitute guard
                    if (r.getSubstituteGuard() != null && user.getId().equals(r.getSubstituteGuard().getId())
                            && !user.getId().equals(r.getRequester().getId())
                            && r.getRequestType() == GuardShiftRequestType.LEAVE_REQUEST) {
                        dto.setReason(null);
                    }
                    return dto;
                })
                .collect(Collectors.toList());
    }

    @Transactional(readOnly = true)
    public List<GuardShiftRequestResponseDto> getAllRequests(GuardShiftRequestStatus status, UUID teamId, LocalDate startDate, LocalDate endDate) {
        return requestRepository.findRequests(status, teamId, startDate, endDate).stream()
                .map(this::mapToDto)
                .collect(Collectors.toList());
    }

    @Transactional
    public GuardShiftRequestResponseDto approveRequest(UUID requestId, GuardShiftRequestReviewDto reviewDto, String reviewerEmail) {
        User reviewer = userRepository.findByEmail(reviewerEmail)
                .orElseThrow(() -> new IllegalArgumentException("Không tìm thấy thông tin người duyệt"));

        GuardShiftRequest request = requestRepository.findById(requestId)
                .orElseThrow(() -> new IllegalArgumentException("Không tìm thấy đơn yêu cầu"));

        if (request.getStatus() != GuardShiftRequestStatus.PENDING) {
            throw new IllegalStateException("Đơn yêu cầu này đã được xử lý trước đó");
        }

        GuardShiftRequestAuditSnapshot oldRequestSnap = GuardShiftRequestAuditSnapshot.from(request);
        AuditActor reviewerActor = AuditActor.user(reviewer);
        GuardShift shift = request.getShift();
        LocalDateTime now = LocalDateTime.now();

        // Kiểm lại toàn bộ tại thời điểm duyệt, trước mọi thay đổi: sai điều nào -> 409, đơn giữ PENDING
        if (shift == null) {
            throw new ConcurrentReviewException("Ca trực đã bị xoá, vui lòng từ chối đơn");
        }

        if (request.getRequestType() == GuardShiftRequestType.SWAP_SHIFT) {
            User substitute = request.getSubstituteGuard();
            GuardShift target = request.getTargetShift();

            if (target == null) {
                throw new ConcurrentReviewException("Ca trực đã bị xoá, vui lòng từ chối đơn");
            }
            if (substitute == null) {
                throw new ConcurrentReviewException("Đơn đổi ca thiếu thông tin người trực thay, vui lòng từ chối đơn");
            }
            if (!sameUser(target.getGuard(), substitute) || !sameUser(shift.getGuard(), request.getRequester())) {
                throw new ConcurrentReviewException("Ca trực đã được chuyển cho người khác sau khi gửi đơn, vui lòng từ chối đơn");
            }
            String violation = swapRuleViolation(shift, target, now);
            if (violation != null) {
                throw new ConcurrentReviewException("Đơn đổi ca không còn hợp lệ: " + violation + ". Vui lòng từ chối đơn");
            }

            // 1. Transfer shift Sa to substitute B
            GuardShiftAuditSnapshot oldShiftSnap = GuardShiftAuditSnapshot.from(shift);
            shift.setGuard(substitute);
            shift.setNotes(buildNotes(shift.getNotes(), "Đổi ca: Chuyển từ " + request.getRequester().getFullName() + " sang " + substitute.getFullName()));
            GuardShift savedShift = shiftRepository.save(shift);
            GuardShift effectiveShift = savedShift != null ? savedShift : shift;
            recordShiftAudit(AuditAction.UPDATE, effectiveShift, oldShiftSnap, "Chấp thuận đổi ca trực", reviewerActor);

            // 2. Transfer target shift Sb to requester A (2-way mutual swap)
            GuardShiftAuditSnapshot oldTargetSnap = GuardShiftAuditSnapshot.from(target);
            target.setGuard(request.getRequester());
            target.setNotes(buildNotes(target.getNotes(), "Đổi ca: Chuyển từ " + substitute.getFullName() + " sang " + request.getRequester().getFullName()));
            GuardShift savedTarget = shiftRepository.save(target);
            GuardShift effectiveTarget = savedTarget != null ? savedTarget : target;
            recordShiftAudit(AuditAction.UPDATE, effectiveTarget, oldTargetSnap, "Chấp thuận đổi ca trực", reviewerActor);

            notifyUser(request.getRequester(), "Đổi ca trực thành công",
                    String.format("Yêu cầu đổi ca đã được duyệt. Bạn tiếp nhận %s ngày %s của %s.",
                            formatShiftType(target.getShiftType()), formatDate(target.getShiftDate()), substitute.getFullName()),
                    request.getId());

            notifyUser(substitute, "Hoán đổi ca trực",
                    String.format("Đơn đổi ca đã được phê duyệt. Bạn tiếp nhận %s ngày %s của %s.",
                            formatShiftType(shift.getShiftType()), formatDate(shift.getShiftDate()), request.getRequester().getFullName()),
                    request.getId());

        } else if (request.getRequestType() == GuardShiftRequestType.LEAVE_REQUEST) {
            if (shift.getStatus() != ShiftStatus.SCHEDULED
                    || now.isAfter(LocalDateTime.of(shift.getShiftDate(), shift.getStartTime()))) {
                throw new ConcurrentReviewException("Ca trực không còn ở trạng thái ĐÃ LÊN LỊCH hoặc đã bắt đầu, vui lòng từ chối đơn");
            }
            if (!sameUser(shift.getGuard(), request.getRequester())) {
                throw new ConcurrentReviewException("Ca trực đã được chuyển cho người khác sau khi gửi đơn, vui lòng từ chối đơn");
            }

            // FM optionally provided substitute during approval
            if (reviewDto != null && reviewDto.getSubstituteGuardId() != null) {
                User substitute = userRepository.findById(reviewDto.getSubstituteGuardId())
                        .orElseThrow(() -> new IllegalArgumentException("Không tìm thấy thông tin người trực thay được chỉ định"));

                if (substitute.getRole() != Role.GUARD || !Boolean.TRUE.equals(substitute.getIsActive())
                        || substitute.getDeletedAt() != null) {
                    throw new ConcurrentReviewException("Người trực thay không phải bảo vệ đang hoạt động");
                }
                // Validate substitute is not working today
                List<GuardShift> subToday = shiftRepository.findByGuardIdAndShiftDateAndStatusNot(
                        substitute.getId(), shift.getShiftDate(), ShiftStatus.CANCELLED
                );
                if (!subToday.isEmpty()) {
                    throw new ConcurrentReviewException("Người trực thay đã có ca trực trong ngày này");
                }
                // Backward Circadian Check
                if (shift.getShiftType() == ShiftType.SHIFT_MORNING) {
                    List<GuardShift> yest = shiftRepository.findByGuardIdAndShiftDateAndStatusNot(
                            substitute.getId(), shift.getShiftDate().minusDays(1), ShiftStatus.CANCELLED
                    );
                    if (yest.stream().anyMatch(s -> s.getShiftType() == ShiftType.SHIFT_NIGHT)) {
                        throw new ConcurrentReviewException("Người trực thay vừa trực ca đêm hôm trước, không thể nhận ca sáng");
                    }
                }
                // Forward Circadian Check
                if (shift.getShiftType() == ShiftType.SHIFT_NIGHT) {
                    List<GuardShift> tomo = shiftRepository.findByGuardIdAndShiftDateAndStatusNot(
                            substitute.getId(), shift.getShiftDate().plusDays(1), ShiftStatus.CANCELLED
                    );
                    if (tomo.stream().anyMatch(s -> s.getShiftType() == ShiftType.SHIFT_MORNING)) {
                        throw new ConcurrentReviewException("Người trực thay có ca sáng vào ngày hôm sau, không thể nhận ca đêm");
                    }
                }

                GuardShiftAuditSnapshot oldShiftSnap = GuardShiftAuditSnapshot.from(shift);
                shift.setGuard(substitute);
                shift.setNotes(buildNotes(shift.getNotes(), "Trực thay do " + request.getRequester().getFullName() + " nghỉ phép"));
                GuardShift savedShift = shiftRepository.save(shift);
                GuardShift effectiveShift = savedShift != null ? savedShift : shift;
                recordShiftAudit(AuditAction.UPDATE, effectiveShift, oldShiftSnap, "Phân công bảo vệ trực thay đơn nghỉ phép", reviewerActor);
                request.setSubstituteGuard(substitute);

                notifyUser(substitute, "Phân công trực thay ca trực",
                        String.format("Bạn được Quản lý phân công trực thay cho %s vào %s ngày %s.",
                                request.getRequester().getFullName(), formatShiftType(shift.getShiftType()), formatDate(shift.getShiftDate())),
                        request.getId());
            } else {
                // No substitute assigned -> Cancel shift
                GuardShiftAuditSnapshot oldShiftSnap = GuardShiftAuditSnapshot.from(shift);
                shift.setStatus(ShiftStatus.CANCELLED);
                shift.setNotes(buildNotes(shift.getNotes(), "Ca trực bị hủy do " + request.getRequester().getFullName() + " nghỉ phép"));
                GuardShift savedShift = shiftRepository.save(shift);
                GuardShift effectiveShift = savedShift != null ? savedShift : shift;
                recordShiftAudit(AuditAction.CANCEL, effectiveShift, oldShiftSnap, "Hủy ca trực do nghỉ phép không có người trực thay", reviewerActor);
            }

            notifyUser(request.getRequester(), "Đơn xin nghỉ đã được duyệt",
                    String.format("Đơn xin nghỉ %s ngày %s của bạn đã được Quản lý phê duyệt.",
                            formatShiftType(shift.getShiftType()), formatDate(shift.getShiftDate())),
                    request.getId());
        }

        request.setStatus(GuardShiftRequestStatus.APPROVED);
        request.setReviewedBy(reviewer);
        request.setReviewedAt(OffsetDateTime.now());
        if (reviewDto != null && reviewDto.getReviewNotes() != null) {
            request.setReviewNotes(reviewDto.getReviewNotes().trim());
        }

        GuardShiftRequest updated = requestRepository.save(request);
        GuardShiftRequest effectiveUpdated = updated != null ? updated : request;
        if (auditService != null) {
            auditService.record(
                    AuditTargetType.GUARD_SHIFT_REQUEST,
                    AuditAction.APPROVE,
                    effectiveUpdated.getId() != null ? effectiveUpdated.getId().toString() : requestId.toString(),
                    null,
                    request.getRequester(),
                    oldRequestSnap,
                    GuardShiftRequestAuditSnapshot.from(effectiveUpdated),
                    truncateReason(effectiveUpdated.getReviewNotes()),
                    reviewerActor
            );
        }
        log.info("Request [{}] approved by [{}]", requestId, reviewer.getFullName());

        return mapToDto(effectiveUpdated);
    }

    @Transactional
    public GuardShiftRequestResponseDto rejectRequest(UUID requestId, GuardShiftRequestReviewDto reviewDto, String reviewerEmail) {
        User reviewer = userRepository.findByEmail(reviewerEmail)
                .orElseThrow(() -> new IllegalArgumentException("Không tìm thấy thông tin người duyệt"));

        GuardShiftRequest request = requestRepository.findById(requestId)
                .orElseThrow(() -> new IllegalArgumentException("Không tìm thấy đơn yêu cầu"));

        if (request.getStatus() != GuardShiftRequestStatus.PENDING) {
            throw new IllegalStateException("Đơn yêu cầu này đã được xử lý trước đó");
        }

        GuardShiftRequestAuditSnapshot oldRequestSnap = GuardShiftRequestAuditSnapshot.from(request);
        request.setStatus(GuardShiftRequestStatus.REJECTED);
        request.setReviewedBy(reviewer);
        request.setReviewedAt(OffsetDateTime.now());
        if (reviewDto != null && reviewDto.getReviewNotes() != null) {
            request.setReviewNotes(reviewDto.getReviewNotes().trim());
        }

        GuardShiftRequest updated = requestRepository.save(request);
        GuardShiftRequest effectiveUpdated = updated != null ? updated : request;
        if (auditService != null) {
            auditService.record(
                    AuditTargetType.GUARD_SHIFT_REQUEST,
                    AuditAction.REJECT,
                    effectiveUpdated.getId() != null ? effectiveUpdated.getId().toString() : requestId.toString(),
                    null,
                    request.getRequester(),
                    oldRequestSnap,
                    GuardShiftRequestAuditSnapshot.from(effectiveUpdated),
                    truncateReason(effectiveUpdated.getReviewNotes()),
                    AuditActor.user(reviewer)
            );
        }
        log.info("Request [{}] rejected by [{}]", requestId, reviewer.getFullName());

        // Ca đã bị xoá (shift = null) -> lấy loại ca / ngày ca từ cột snapshot của đơn
        GuardShift rejectedShift = request.getShift();
        ShiftType rejectedType = rejectedShift != null ? rejectedShift.getShiftType() : shiftTypeOfSnapshot(request);
        LocalDate rejectedDate = rejectedShift != null ? rejectedShift.getShiftDate() : request.getShiftDateSnapshot();
        notifyUser(request.getRequester(), "Yêu cầu ca trực bị từ chối",
                String.format("Đơn %s cho %s ngày %s của bạn đã bị từ chối.",
                        request.getRequestType() == GuardShiftRequestType.SWAP_SHIFT ? "đổi ca" : "xin nghỉ",
                        formatShiftType(rejectedType), rejectedDate != null ? formatDate(rejectedDate) : "không rõ"),
                request.getId());

        return mapToDto(effectiveUpdated);
    }

    private static ShiftType shiftTypeOfSnapshot(GuardShiftRequest request) {
        if (request.getShiftTypeSnapshot() == null) {
            return null;
        }
        try {
            return ShiftType.valueOf(request.getShiftTypeSnapshot());
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    private void recordShiftAudit(AuditAction action, GuardShift shift, GuardShiftAuditSnapshot oldSnap,
                                  String reason, AuditActor actor) {
        if (auditService == null || shift == null) {
            return;
        }
        auditService.record(
                AuditTargetType.GUARD_SHIFT,
                action,
                shift.getId() != null ? shift.getId().toString() : "UNKNOWN",
                null,
                shift.getGuard(),
                oldSnap,
                GuardShiftAuditSnapshot.from(shift),
                truncateReason(reason),
                actor
        );
    }

    private static String truncateReason(String reason) {
        if (reason == null) {
            return null;
        }
        return reason.length() > 500 ? reason.substring(0, 500) : reason;
    }

    private void notifyUser(User recipient, String title, String message, UUID requestId) {
        if (recipient == null) return;
        try {
            Notification notification = Notification.builder()
                    .recipient(recipient)
                    .type(NotificationType.REQUEST_APPROVED)
                    .title(title)
                    .message(message)
                    .referenceId(requestId)
                    .referenceType(REF_TYPE_SHIFT_REQUEST)
                    .isRead(false)
                    .build();
            notificationRepository.save(notification);
        } catch (Exception e) {
            log.warn("Failed to create in-app notification for user [{}]: {}", recipient.getId(), e.getMessage());
        }
    }

    private String formatShiftType(ShiftType type) {
        if (type == null) return "Ca trực";
        switch (type) {
            case SHIFT_MORNING:
                return "Ca Sáng (06:00 - 14:00)";
            case SHIFT_AFTERNOON:
                return "Ca Chiều (14:00 - 22:00)";
            case SHIFT_NIGHT:
                return "Ca Đêm (22:00 - 06:00)";
            default:
                return type.name();
        }
    }

    private String buildNotes(String existingNotes, String appendNote) {
        if (existingNotes == null || existingNotes.isBlank()) {
            return appendNote;
        }
        return existingNotes + " | " + appendNote;
    }

    private GuardShiftRequestResponseDto mapToDto(GuardShiftRequest request) {
        GuardShift s = request.getShift();
        User req = request.getRequester();
        User sub = request.getSubstituteGuard();
        User rev = request.getReviewedBy();
        GuardShift ts = request.getTargetShift();

        LocalDate shiftDate = s != null ? s.getShiftDate() : request.getShiftDateSnapshot();
        ShiftType shiftType = s != null ? s.getShiftType() : (request.getShiftTypeSnapshot() != null ? ShiftType.valueOf(request.getShiftTypeSnapshot()) : null);
        LocalTime startTime = s != null ? s.getStartTime() : request.getStartTimeSnapshot();
        LocalTime endTime = s != null ? s.getEndTime() : request.getEndTimeSnapshot();

        // Calculate isEmergency: true if submitted < 24h before shift start
        boolean isEmergency = false;
        if (shiftDate != null && startTime != null) {
            LocalDateTime shiftStart = LocalDateTime.of(shiftDate, startTime);
            LocalDateTime created = request.getCreatedAt() != null ? request.getCreatedAt().toLocalDateTime() : LocalDateTime.now();
            isEmergency = created.plusHours(24).isAfter(shiftStart);
        }

        return GuardShiftRequestResponseDto.builder()
                .id(request.getId())
                .requesterId(req != null ? req.getId() : null)
                .requesterName(req != null ? req.getFullName() : null)
                .requesterCode(req != null ? req.getUserCode() : null)
                .requesterTeamName(req != null && req.getTeam() != null ? req.getTeam().getTeamName() : null)
                .shiftId(s != null ? s.getId() : null)
                .shiftDate(shiftDate)
                .shiftType(shiftType)
                .startTime(startTime)
                .endTime(endTime)
                .requestType(request.getRequestType())
                .isEmergency(isEmergency)
                .substituteGuardId(sub != null ? sub.getId() : null)
                .substituteGuardName(sub != null ? sub.getFullName() : null)
                .substituteGuardCode(sub != null ? sub.getUserCode() : null)
                .targetShiftId(ts != null ? ts.getId() : null)
                .targetShiftDate(ts != null ? ts.getShiftDate() : null)
                .targetShiftType(ts != null ? ts.getShiftType() : null)
                .targetStartTime(ts != null ? ts.getStartTime() : null)
                .targetEndTime(ts != null ? ts.getEndTime() : null)
                .reason(request.getReason())
                .status(request.getStatus())
                .reviewedById(rev != null ? rev.getId() : null)
                .reviewedByName(rev != null ? rev.getFullName() : null)
                .reviewedAt(request.getReviewedAt())
                .reviewNotes(request.getReviewNotes())
                .createdAt(request.getCreatedAt())
                .updatedAt(request.getUpdatedAt())
                .build();
    }
}
