package com.fa26se040.icss.service;

import com.fa26se040.icss.dto.accesscontrol.snapshot.GuardShiftAuditSnapshot;
import com.fa26se040.icss.dto.accesscontrol.snapshot.GuardShiftBatchAuditSnapshot;
import com.fa26se040.icss.dto.accesscontrol.snapshot.GuardTeamAuditSnapshot;
import com.fa26se040.icss.dto.audit.AuditActor;
import com.fa26se040.icss.dto.guard.AttendanceAdjustmentDto;
import com.fa26se040.icss.dto.guard.ConfirmPresenceRequest;
import com.fa26se040.icss.dto.guard.GuardShiftAbsenceDto;
import com.fa26se040.icss.dto.guard.BuildingRotationReportResponse;
import com.fa26se040.icss.dto.guard.GuardShiftCreateRequest;
import com.fa26se040.icss.dto.guard.GuardShiftDto;
import com.fa26se040.icss.dto.guard.GuardShiftUpdateRequest;
import com.fa26se040.icss.entity.Area;
import com.fa26se040.icss.entity.Building;
import com.fa26se040.icss.entity.GuardShift;
import com.fa26se040.icss.entity.Notification;
import com.fa26se040.icss.entity.User;
import com.fa26se040.icss.enums.AuditAction;
import com.fa26se040.icss.enums.AuditTargetType;
import com.fa26se040.icss.enums.ConfigKey;
import com.fa26se040.icss.enums.NotificationType;
import com.fa26se040.icss.enums.Role;
import com.fa26se040.icss.enums.ShiftStatus;
import com.fa26se040.icss.enums.ShiftType;
import com.fa26se040.icss.entity.DutyPostType;
import com.fa26se040.icss.repository.AreaRepository;
import com.fa26se040.icss.repository.BuildingRepository;
import com.fa26se040.icss.repository.DutyPostTypeRepository;
import com.fa26se040.icss.exception.ConcurrentReviewException;
import com.fa26se040.icss.repository.GuardShiftRepository;
import com.fa26se040.icss.repository.NotificationRepository;
import com.fa26se040.icss.repository.UserRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import com.fa26se040.icss.dto.guard.BulkClearShiftsRequest;
import com.fa26se040.icss.dto.guard.BulkClearShiftsResponse;
import com.fa26se040.icss.dto.guard.CapacityCalculateRequest;
import com.fa26se040.icss.dto.guard.CapacityCalculateResponse;
import com.fa26se040.icss.dto.guard.WizardGenerateShiftsRequest;
import com.fa26se040.icss.entity.GuardShiftRequest;
import com.fa26se040.icss.entity.GuardTeam;
import com.fa26se040.icss.entity.GuardTeamDispatch;
import com.fa26se040.icss.enums.GuardDispatchStatus;
import com.fa26se040.icss.enums.GuardShiftRequestStatus;
import com.fa26se040.icss.repository.GuardShiftRequestRepository;
import com.fa26se040.icss.repository.GuardTeamDispatchRepository;
import com.fa26se040.icss.repository.GuardTeamRepository;
import java.util.UUID;
import java.util.stream.Collectors;

@Slf4j
@Service
@RequiredArgsConstructor
public class GuardScheduleService {

    private final GuardShiftRepository shiftRepository;
    private final UserRepository userRepository;
    private final AreaRepository areaRepository;
    private final GuardTeamRepository teamRepository;
    private final GuardShiftRequestRepository shiftRequestRepository;
    private final GuardTeamDispatchRepository dispatchRepository;
    private final DutyPostTypeRepository dutyPostTypeRepository;
    private final BuildingRepository buildingRepository;
    private final SystemConfigService systemConfigService;
    private final AuditService auditService;
    private final NotificationRepository notificationRepository;

    private static final ZoneId VN_ZONE = ZoneId.of("Asia/Ho_Chi_Minh");
    private static final DateTimeFormatter HH_MM = DateTimeFormatter.ofPattern("HH:mm");
    private static final DateTimeFormatter DD_MM_YYYY = DateTimeFormatter.ofPattern("dd/MM/yyyy");
    /** V154: blockReason của ca VẮNG MẶT FM không điều chỉnh được. */
    public static final String BLOCK_SHIFT_ENDED = "SHIFT_ENDED";
    public static final String BLOCK_ACCOUNT_INACTIVE = "ACCOUNT_INACTIVE";
    public static final String REF_TYPE_GUARD_SHIFT = "GUARD_SHIFT";
    private static final int MIN_ADJUST_NOTE_LENGTH = 10;





    public CapacityCalculateResponse calculateCapacity(CapacityCalculateRequest request) {
        int mDemand = request.getMorningDemand() != null ? request.getMorningDemand() : 0;
        int aDemand = request.getAfternoonDemand() != null ? request.getAfternoonDemand() : 0;
        int nDemand = request.getNightDemand() != null ? request.getNightDemand() : 0;
        int weekdayDaily = mDemand + aDemand + nDemand;

        int weekly;
        boolean customSunday = Boolean.TRUE.equals(request.getHasSundayCustom()) || Boolean.TRUE.equals(request.getHasWeekendCustom());
        if (customSunday) {
            int suMorning = request.getSundayMorningDemand() != null ? request.getSundayMorningDemand()
                    : (request.getWeekendMorningDemand() != null ? request.getWeekendMorningDemand() : mDemand);
            int suAfternoon = request.getSundayAfternoonDemand() != null ? request.getSundayAfternoonDemand()
                    : (request.getWeekendAfternoonDemand() != null ? request.getWeekendAfternoonDemand() : aDemand);
            int suNight = request.getSundayNightDemand() != null ? request.getSundayNightDemand()
                    : (request.getWeekendNightDemand() != null ? request.getWeekendNightDemand() : nDemand);
            int sundayDaily = suMorning + suAfternoon + suNight;
            weekly = (weekdayDaily * 6) + (sundayDaily * 1);
        } else {
            weekly = weekdayDaily * 7;
        }

        int recommended = (int) Math.ceil(weekly / 6.0);
        if (recommended == 0) recommended = 1;

        double avgShifts = Math.round((weekly / (double) recommended) * 100.0) / 100.0;
        double restDays = Math.round((7.0 - avgShifts) * 100.0) / 100.0;

        return CapacityCalculateResponse.builder()
                .dailyTotalShifts(weekdayDaily)
                .weeklyTotalShifts(weekly)
                .recommendedHeadcount(recommended)
                .averageShiftsPerGuard(avgShifts)
                .restDaysPerGuard(restDays)
                .build();
    }

    @Transactional
    public List<GuardShiftDto> generateShiftsFromWizard(WizardGenerateShiftsRequest request) {
        LocalDate effectiveEndDate = request.getEndDate() != null ? request.getEndDate() : request.getStartDate().plusDays(6);
        if (effectiveEndDate.isBefore(request.getStartDate())) {
            throw new IllegalArgumentException("Ngày kết thúc phải lớn hơn hoặc bằng ngày bắt đầu");
        }

        List<User> guards = new ArrayList<>();
        GuardTeam team = null;

        List<UUID> guardIds = request.getMemberGuardIds();
        if ((guardIds == null || guardIds.isEmpty()) && request.getSelectedGuardIds() != null) {
            guardIds = request.getSelectedGuardIds();
        }

        if (request.getTeamId() != null) {
            team = teamRepository.findById(request.getTeamId())
                    .orElseThrow(() -> new IllegalArgumentException("Không tìm thấy tổ đội được chỉ định"));
            guards = userRepository.findByTeamIdAndDeletedAtIsNullAndIsActiveTrue(team.getId());
            if (request.getBuilding() != null && !request.getBuilding().isBlank()) {
                team.setDescription(request.getBuilding());
                team = teamRepository.save(team);
            }
        } else if (request.getNewTeamName() != null && !request.getNewTeamName().isBlank()) {
            String trimmedName = request.getNewTeamName().trim();
            if (guardIds != null && !guardIds.isEmpty()) {
                guards = userRepository.findAllById(guardIds);
            }
            Optional<GuardTeam> existingOpt = teamRepository.findByTeamNameIgnoreCase(trimmedName);
            boolean createdNewTeam = false;
            boolean reactivatedTeam = false;
            GuardTeamAuditSnapshot oldTeamSnap = null;
            if (existingOpt.isPresent()) {
                team = existingOpt.get();
                reactivatedTeam = Boolean.FALSE.equals(team.getIsActive());
                oldTeamSnap = GuardTeamAuditSnapshot.from(team, List.of());
                if (reactivatedTeam) {
                    team.setIsActive(true);
                }
                if (request.getBuilding() != null && !request.getBuilding().isBlank()) {
                    team.setDescription(request.getBuilding());
                }
                GuardTeam savedTeam = teamRepository.save(team);
                team = savedTeam != null ? savedTeam : team;
            } else {
                Building defaultTeamBuilding = null;
                if (request.getBuildingId() != null) {
                    defaultTeamBuilding = buildingRepository.findById(request.getBuildingId()).orElse(null);
                } else if (request.getBuilding() != null && !request.getBuilding().isBlank() && !"ALL".equalsIgnoreCase(request.getBuilding().trim())) {
                    defaultTeamBuilding = buildingRepository.findByNameIgnoreCase(request.getBuilding().trim()).orElse(null);
                }
                team = teamRepository.save(GuardTeam.builder()
                        .teamName(trimmedName)
                        .description(request.getBuilding() != null && !request.getBuilding().isBlank() ? request.getBuilding() : "Tổ tạo nhanh từ Wizard")
                        .building(defaultTeamBuilding)
                        .isActive(true)
                        .build());
                createdNewTeam = (team != null);
            }
            if (team != null && !guards.isEmpty()) {
                for (User g : guards) {
                    g.setTeam(team);
                }
                userRepository.saveAll(guards);
            }
            if (team != null && auditService != null) {
                if (createdNewTeam) {
                    auditService.record(
                            AuditTargetType.GUARD_TEAM,
                            AuditAction.CREATE,
                            team.getId() != null ? team.getId().toString() : "UNKNOWN",
                            null,
                            null,
                            null,
                            GuardTeamAuditSnapshot.from(team, guards),
                            "Tạo nhanh tổ đội bảo vệ từ Wizard: " + team.getTeamName(),
                            auditService.resolveCurrentActor("GUARD_SCHEDULE_SERVICE")
                    );
                } else if (reactivatedTeam) {
                    auditService.record(
                            AuditTargetType.GUARD_TEAM,
                            AuditAction.REACTIVATE,
                            team.getId() != null ? team.getId().toString() : "UNKNOWN",
                            null,
                            null,
                            oldTeamSnap,
                            GuardTeamAuditSnapshot.from(team, guards),
                            "Tái kích hoạt tổ đội bảo vệ từ Wizard: " + team.getTeamName(),
                            auditService.resolveCurrentActor("GUARD_SCHEDULE_SERVICE")
                    );
                }
            }
        } else if (guardIds != null && !guardIds.isEmpty()) {
            guards = userRepository.findAllById(guardIds);
        }

        if (guards.isEmpty()) {
            throw new IllegalArgumentException("Không có bảo vệ nào được chọn để lập lịch trực");
        }

        // P1b (4.2): Xác định tòa nhà của ca trực từ Wizard
        Building wizardBuilding = null;
        if (request.getBuildingId() != null) {
            wizardBuilding = buildingRepository.findById(request.getBuildingId())
                    .orElseThrow(() -> new IllegalArgumentException("Không tìm thấy tòa nhà"));
        } else if (request.getBuilding() != null && !request.getBuilding().isBlank() && !"ALL".equalsIgnoreCase(request.getBuilding().trim())) {
            wizardBuilding = buildingRepository.findByNameIgnoreCase(request.getBuilding().trim()).orElse(null);
        }
        if (wizardBuilding == null && team != null && team.getBuilding() != null) {
            wizardBuilding = team.getBuilding();
        }

        boolean isWizardCross = false;
        String wizardCrossReason = null;
        if (team != null && team.getBuilding() != null && wizardBuilding != null
                && !team.getBuilding().getId().equals(wizardBuilding.getId())) {
            if (!Boolean.TRUE.equals(request.getConfirmCrossBuilding())) {
                throw new IllegalArgumentException("Tòa nhà ca trực (" + wizardBuilding.getName()
                        + ") khác tòa nhà phụ trách của đội (" + team.getBuilding().getName()
                        + "). Cần xác nhận luân chuyển tòa nhà (confirmCrossBuilding = true).");
            }
            isWizardCross = true;
            wizardCrossReason = (request.getCrossBuildingReason() != null && !request.getCrossBuildingReason().isBlank())
                    ? request.getCrossBuildingReason().trim()
                    : null;
        }

        int m = guards.size();
        int nMorning = request.getMorningDemand() != null ? request.getMorningDemand()
                : (team != null && team.getWeekdayMorningDemand() != null ? team.getWeekdayMorningDemand() : 2);
        int nAfternoon = request.getAfternoonDemand() != null ? request.getAfternoonDemand()
                : (team != null && team.getWeekdayAfternoonDemand() != null ? team.getWeekdayAfternoonDemand() : 2);
        int nNight = request.getNightDemand() != null ? request.getNightDemand()
                : (team != null && team.getWeekdayNightDemand() != null ? team.getWeekdayNightDemand() : 2);

        // Ràng buộc an ninh tối thiểu: 1 ca trong tòa phải có ít nhất 2 người (1 camera + 1 tuần tra)
        int minSecLimit = 2;
        if (nMorning > 0 && nMorning < minSecLimit) {
            throw new IllegalArgumentException("Ràng buộc an ninh tòa nhà: Ca Sáng ngày học & làm việc (T2-T7) phải có tối thiểu 2 người (1 trực camera + 1 tuần tra)");
        }
        if (nAfternoon > 0 && nAfternoon < minSecLimit) {
            throw new IllegalArgumentException("Ràng buộc an ninh tòa nhà: Ca Chiều ngày học & làm việc (T2-T7) phải có tối thiểu 2 người (1 trực camera + 1 tuần tra)");
        }
        if (nNight > 0 && nNight < minSecLimit) {
            throw new IllegalArgumentException("Ràng buộc an ninh tòa nhà: Ca Đêm ngày học & làm việc (T2-T7) phải có tối thiểu 2 người (1 trực camera + 1 tuần tra)");
        }

        boolean customSunday = Boolean.TRUE.equals(request.getHasSundayCustom()) || Boolean.TRUE.equals(request.getHasWeekendCustom())
                || (team != null && Boolean.TRUE.equals(team.getHasSundayCustom()));
        Integer suM = request.getSundayMorningDemand() != null ? request.getSundayMorningDemand()
                : (request.getWeekendMorningDemand() != null ? request.getWeekendMorningDemand()
                : (team != null && team.getSundayMorningDemand() != null ? team.getSundayMorningDemand() : nMorning));
        Integer suA = request.getSundayAfternoonDemand() != null ? request.getSundayAfternoonDemand()
                : (request.getWeekendAfternoonDemand() != null ? request.getWeekendAfternoonDemand()
                : (team != null && team.getSundayAfternoonDemand() != null ? team.getSundayAfternoonDemand() : nAfternoon));
        Integer suN = request.getSundayNightDemand() != null ? request.getSundayNightDemand()
                : (request.getWeekendNightDemand() != null ? request.getWeekendNightDemand()
                : (team != null && team.getSundayNightDemand() != null ? team.getSundayNightDemand() : nNight));

        if (customSunday) {
            if (suM != null && suM > 0 && suM < minSecLimit) {
                throw new IllegalArgumentException("Ràng buộc an ninh tòa nhà: Ca Sáng Chủ Nhật phải có tối thiểu 2 người (1 trực camera + 1 tuần tra)");
            }
            if (suA != null && suA > 0 && suA < minSecLimit) {
                throw new IllegalArgumentException("Ràng buộc an ninh tòa nhà: Ca Chiều Chủ Nhật phải có tối thiểu 2 người (1 trực camera + 1 tuần tra)");
            }
            if (suN != null && suN > 0 && suN < minSecLimit) {
                throw new IllegalArgumentException("Ràng buộc an ninh tòa nhà: Ca Đêm Chủ Nhật phải có tối thiểu 2 người (1 trực camera + 1 tuần tra)");
            }
        }

        // Xóa các ca SCHEDULED cũ của các bảo vệ tham gia trong khoảng thời gian này để tránh đè chéo/xung đột khi gán lại lịch
        List<UUID> guardUserIds = guards.stream().map(User::getId).collect(Collectors.toList());
        List<GuardShift> existingScheduledShifts = shiftRepository.findShifts(
                request.getStartDate(),
                effectiveEndDate,
                null,
                null,
                ShiftStatus.SCHEDULED
        ).stream()
        .filter(s -> s.getGuard() != null && guardUserIds.contains(s.getGuard().getId()))
        .collect(Collectors.toList());

        if (!existingScheduledShifts.isEmpty()) {
            shiftRepository.deleteAll(existingScheduledShifts);
            log.info("Cleared {} existing SCHEDULED shifts for team [{}] from {} to {}",
                    existingScheduledShifts.size(), team != null ? team.getTeamName() : "CUSTOM", request.getStartDate(), effectiveEndDate);
        }

        // Tìm khu vực mặc định của tòa nhà nếu có truyền building
        Area targetArea = null;
        if (request.getBuilding() != null && !request.getBuilding().isBlank() && !"ALL".equalsIgnoreCase(request.getBuilding().trim())) {
            List<Area> buildingAreas = areaRepository.findByBuildingIgnoreCaseAndFloorIgnoreCaseAndDeletedAtIsNull(request.getBuilding().trim(), "G");
            if (buildingAreas.isEmpty()) {
                buildingAreas = areaRepository.findByBuildingIgnoreCaseAndFloorIgnoreCaseAndDeletedAtIsNull(request.getBuilding().trim(), "1");
            }
            if (buildingAreas.isEmpty()) {
                buildingAreas = areaRepository.findByBuildingIgnoreCaseAndDeletedAtIsNull(request.getBuilding().trim());
            }
            if (!buildingAreas.isEmpty()) {
                targetArea = buildingAreas.get(0);
            }
        }

        // Khởi tạo bộ theo dõi tải làm việc cho từng bảo vệ (Fair Load Balancing & Ergonomic Rotation)
        class GuardScheduleState {
            final User guard;
            int totalAssigned = 0;
            int morningCount = 0;
            int afternoonCount = 0;
            int nightCount = 0;
            int consecutiveWorkDays = 0;
            int consecutiveRestDays = 0;
            ShiftType yesterdayShift = null;
            ShiftType todayShift = null;

            GuardScheduleState(User guard) {
                this.guard = guard;
            }

            int getShiftTypeCount(ShiftType type) {
                if (type == ShiftType.SHIFT_MORNING) return morningCount;
                if (type == ShiftType.SHIFT_AFTERNOON) return afternoonCount;
                if (type == ShiftType.SHIFT_NIGHT) return nightCount;
                return 0;
            }

            void recordShift(ShiftType type) {
                this.todayShift = type;
                this.totalAssigned++;
                if (type == ShiftType.SHIFT_MORNING) morningCount++;
                else if (type == ShiftType.SHIFT_AFTERNOON) afternoonCount++;
                else if (type == ShiftType.SHIFT_NIGHT) nightCount++;
            }

            void endDay() {
                if (todayShift != null) {
                    consecutiveWorkDays++;
                    consecutiveRestDays = 0;
                    yesterdayShift = todayShift;
                    todayShift = null;
                } else {
                    consecutiveWorkDays = 0;
                    consecutiveRestDays++;
                    yesterdayShift = null;
                }
            }
        }

        // Lấy lịch sử ca trực của các bảo vệ trong 7 ngày trước startDate để bảo đảm an toàn nghỉ ngơi liên tuần (Cross-week Rest & Fatigue Guard)
        LocalDate historyStartDate = request.getStartDate().minusDays(7);
        LocalDate historyEndDate = request.getStartDate().minusDays(1);
        List<GuardShift> priorShifts = shiftRepository.findByShiftDateBetween(historyStartDate, historyEndDate);

        Map<UUID, Map<LocalDate, GuardShift>> priorShiftsByGuard = new HashMap<>();
        for (GuardShift ps : priorShifts) {
            if (ps.getStatus() != ShiftStatus.CANCELLED && ps.getGuard() != null) {
                priorShiftsByGuard
                        .computeIfAbsent(ps.getGuard().getId(), k -> new HashMap<>())
                        .put(ps.getShiftDate(), ps);
            }
        }

        List<GuardScheduleState> guardStates = guards.stream()
                .map(g -> {
                    GuardScheduleState state = new GuardScheduleState(g);
                    Map<LocalDate, GuardShift> guardHistory = priorShiftsByGuard.getOrDefault(g.getId(), Collections.emptyMap());

                    // 1. Ghi nhận ca trực ngày hôm trước (ví dụ: ca đêm Chủ nhật trước Thứ 2 bắt đầu lịch)
                    GuardShift yesterdayShiftObj = guardHistory.get(historyEndDate);
                    if (yesterdayShiftObj != null) {
                        state.yesterdayShift = yesterdayShiftObj.getShiftType();
                    }

                    // 2. Tính số ngày làm/nghỉ liên tiếp lùi dần từ ngày hôm trước
                    LocalDate d = historyEndDate;
                    if (state.yesterdayShift != null) {
                        while (!d.isBefore(historyStartDate) && guardHistory.containsKey(d)) {
                            state.consecutiveWorkDays++;
                            d = d.minusDays(1);
                        }
                    } else {
                        while (!d.isBefore(historyStartDate) && !guardHistory.containsKey(d)) {
                            state.consecutiveRestDays++;
                            d = d.minusDays(1);
                        }
                    }

                    // 3. Tích lũy số lượng từng loại ca trong tuần trước để luân phiên đồng đều
                    for (GuardShift ps : guardHistory.values()) {
                        if (ps.getShiftType() == ShiftType.SHIFT_MORNING) state.morningCount++;
                        else if (ps.getShiftType() == ShiftType.SHIFT_AFTERNOON) state.afternoonCount++;
                        else if (ps.getShiftType() == ShiftType.SHIFT_NIGHT) state.nightCount++;
                    }

                    return state;
                })
                .collect(Collectors.toList());

        List<GuardShift> createdShifts = new ArrayList<>();
        LocalDate currentDate = request.getStartDate();
        int dayIndex = 0;

        while (!currentDate.isAfter(effectiveEndDate)) {
            boolean isSunday = (currentDate.getDayOfWeek() == java.time.DayOfWeek.SUNDAY);

            int dayMorning = (isSunday && customSunday && suM != null) ? suM : nMorning;
            int dayAfternoon = (isSunday && customSunday && suA != null) ? suA : nAfternoon;
            int dayNight = (isSunday && customSunday && suN != null) ? suN : nNight;

            int totalDayDemand = dayMorning + dayAfternoon + dayNight;
            int numRestingToday = Math.max(0, m - totalDayDemand);

            // 1. Chọn trước các nhân viên ĐƯỢC NGHỈ trong ngày hôm nay:
            // Ưu tiên:
            // a. Vừa trực ca Đêm hôm qua (để được nghỉ ngơi hồi phục thể lực)
            // b. Cân bằng tải tuyệt đối: Người có số ca nhiều hơn bắt buộc phải được nghỉ trước
            // c. Nghỉ 2 ngày liền kề (consecutiveRestDays >= 1)
            // d. Người đã làm việc nhiều ngày liên tục
            Set<UUID> restingGuardIdsToday = new HashSet<>();
            if (numRestingToday > 0) {
                List<GuardScheduleState> restCandidates = new ArrayList<>(guardStates);
                restCandidates.sort((a, b) -> {
                    // a. Vừa trực ca đêm hôm qua: Ưu tiên nghỉ ngơi hồi phục thể lực cao nhất
                    boolean aNightYest = (a.yesterdayShift == ShiftType.SHIFT_NIGHT);
                    boolean bNightYest = (b.yesterdayShift == ShiftType.SHIFT_NIGHT);
                    if (aNightYest != bNightYest) {
                        return aNightYest ? -1 : 1;
                    }

                    // b. Người có nhiều ca làm việc tích lũy hơn phải được nghỉ trước để cân bằng tải
                    if (a.totalAssigned != b.totalAssigned) {
                        return Integer.compare(b.totalAssigned, a.totalAssigned);
                    }

                    // c. Ưu tiên nghỉ 2 ngày liền kề (nếu hôm qua đã nghỉ)
                    if (a.consecutiveRestDays != b.consecutiveRestDays) {
                        return Integer.compare(b.consecutiveRestDays, a.consecutiveRestDays);
                    }

                    // d. Đã làm việc nhiều ngày liên tục
                    if (a.consecutiveWorkDays != b.consecutiveWorkDays) {
                        return Integer.compare(b.consecutiveWorkDays, a.consecutiveWorkDays);
                    }

                    return a.guard.getId().compareTo(b.guard.getId());
                });

                for (int i = 0; i < Math.min(numRestingToday, restCandidates.size()); i++) {
                    restingGuardIdsToday.add(restCandidates.get(i).guard.getId());
                }
            }

            // 2. Danh sách nhân sự đi làm trong ngày
            List<GuardScheduleState> workingGuardsToday = guardStates.stream()
                    .filter(s -> !restingGuardIdsToday.contains(s.guard.getId()))
                    .collect(Collectors.toList());

            // 3. Đan xen các ca trực (M, A, N, M, A, N...) để phân bổ người nghỉ đều vào Sáng, Chiều, Đêm
            List<ShiftType> daySlots = new ArrayList<>();
            int mRem = dayMorning;
            int aRem = dayAfternoon;
            int nRem = dayNight;
            while (mRem > 0 || aRem > 0 || nRem > 0) {
                if (mRem > 0) { daySlots.add(ShiftType.SHIFT_MORNING); mRem--; }
                if (aRem > 0) { daySlots.add(ShiftType.SHIFT_AFTERNOON); aRem--; }
                if (nRem > 0) { daySlots.add(ShiftType.SHIFT_NIGHT); nRem--; }
            }

            for (ShiftType shiftType : daySlots) {
                List<GuardScheduleState> availableCandidates = workingGuardsToday.stream()
                        .filter(s -> s.todayShift == null)
                        .collect(Collectors.toList());

                if (availableCandidates.isEmpty()) {
                    break;
                }

                List<GuardScheduleState> eligibleCandidates = availableCandidates;
                // Ràng buộc an toàn sức khỏe tuyệt đối: Ca sáng KHÔNG BAO GIỜ nhận người vừa trực đêm hôm qua nếu có ứng viên khác
                if (shiftType == ShiftType.SHIFT_MORNING) {
                    List<GuardScheduleState> nonNightCandidates = availableCandidates.stream()
                            .filter(s -> s.yesterdayShift != ShiftType.SHIFT_NIGHT)
                            .collect(Collectors.toList());
                    if (!nonNightCandidates.isEmpty()) {
                        eligibleCandidates = nonNightCandidates;
                    }
                }

                eligibleCandidates.sort((a, b) -> {
                    // 1. Ràng buộc an toàn sức khỏe cứng: Ca sáng không nhận người vừa trực đêm hôm qua
                    if (shiftType == ShiftType.SHIFT_MORNING) {
                        boolean aHadNight = (a.yesterdayShift == ShiftType.SHIFT_NIGHT);
                        boolean bHadNight = (b.yesterdayShift == ShiftType.SHIFT_NIGHT);
                        if (aHadNight != bHadNight) {
                            return aHadNight ? 1 : -1;
                        }
                    }

                    // 2. Cân bằng tải tuyệt đối (Min-shift priority)
                    if (a.totalAssigned != b.totalAssigned) {
                        return Integer.compare(a.totalAssigned, b.totalAssigned);
                    }

                    // 3. Ưu tiên nghỉ ngơi: Ca chiều sau đêm hôm qua
                    if (shiftType == ShiftType.SHIFT_AFTERNOON) {
                        boolean aHadNight = (a.yesterdayShift == ShiftType.SHIFT_NIGHT);
                        boolean bHadNight = (b.yesterdayShift == ShiftType.SHIFT_NIGHT);
                        if (aHadNight != bHadNight) {
                            return aHadNight ? 1 : -1;
                        }
                    }

                    // 4. Cân bằng loại ca (Morning / Afternoon / Night)
                    int aTypeCount = a.getShiftTypeCount(shiftType);
                    int bTypeCount = b.getShiftTypeCount(shiftType);
                    if (aTypeCount != bTypeCount) {
                        return Integer.compare(aTypeCount, bTypeCount);
                    }

                    // 5. Cân bằng số ngày làm liên tục
                    if (a.consecutiveWorkDays != b.consecutiveWorkDays) {
                        return Integer.compare(a.consecutiveWorkDays, b.consecutiveWorkDays);
                    }

                    // 6. Ổn định
                    return a.guard.getId().compareTo(b.guard.getId());
                });

                GuardScheduleState chosen = eligibleCandidates.get(0);
                chosen.recordShift(shiftType);
                User guard = chosen.guard;

                LocalTime startTime;
                LocalTime endTime;
                switch (shiftType) {
                    case SHIFT_MORNING:
                        startTime = LocalTime.of(6, 0);
                        endTime = LocalTime.of(14, 0);
                        break;
                    case SHIFT_AFTERNOON:
                        startTime = LocalTime.of(14, 0);
                        endTime = LocalTime.of(22, 0);
                        break;
                    case SHIFT_NIGHT:
                        startTime = LocalTime.of(22, 0);
                        endTime = LocalTime.of(6, 0);
                        break;
                    default:
                        continue;
                }

                boolean exists = shiftRepository.existsByGuardIdAndShiftDateAndStartTime(
                        guard.getId(), currentDate, startTime
                );

                if (!exists) {
                    GuardShift shift = GuardShift.builder()
                            .guard(guard)
                            .shiftDate(currentDate)
                            .shiftType(shiftType)
                            .startTime(startTime)
                            .endTime(endTime)
                            .area(targetArea)
                            .building(wizardBuilding)
                            .isCrossBuilding(isWizardCross)
                            .crossBuildingReason(wizardCrossReason)
                            .status(ShiftStatus.SCHEDULED)
                            .isOvertime(false)
                            .notes(null)
                            .build();
                    createdShifts.add(shiftRepository.save(shift));

                }
            }

            // Chốt kết quả ngày và chuẩn bị cho ngày tiếp theo
            for (GuardScheduleState state : guardStates) {
                state.endDay();
            }

            currentDate = currentDate.plusDays(1);
            dayIndex++;
        }

        log.info("Wizard generated {} shifts for {} guards across {} days",
                createdShifts.size(), m, dayIndex);

        if (auditService != null) {
            String batchTargetId = (team != null && team.getId() != null) ? team.getId().toString() : "WIZARD";
            String buildingLabel = wizardBuilding != null ? wizardBuilding.getName() : request.getBuilding();
            auditService.record(
                    AuditTargetType.GUARD_SHIFT,
                    AuditAction.CREATE,
                    batchTargetId,
                    targetArea,
                    null,
                    null,
                    new GuardShiftBatchAuditSnapshot(
                            "WIZARD_GENERATE",
                            team != null ? team.getId() : null,
                            request.getStartDate(),
                            effectiveEndDate,
                            buildingLabel,
                            createdShifts.size(),
                            existingScheduledShifts.size()
                    ),
                    String.format("Sinh lịch trực tự động (%d ca mới, dọn %d ca cũ)", createdShifts.size(), existingScheduledShifts.size()),
                    auditService.resolveCurrentActor("GUARD_SCHEDULE_SERVICE")
            );
        }

        return mapShiftsToDto(createdShifts);
    }

    // ==========================================
    // 3. CONCRETE SHIFTS MANAGEMENT (ADMIN)
    // ==========================================

    @Transactional
    public List<GuardShiftDto> getShifts(LocalDate startDate, LocalDate endDate, UUID guardId, String building, ShiftStatus status) {
        if (startDate == null) startDate = LocalDate.now().minusDays(7);
        if (endDate == null) endDate = LocalDate.now().plusDays(14);

        String normalizedBuilding = (building == null || building.isBlank() || "ALL".equalsIgnoreCase(building.trim()))
                ? null
                : building.trim();

        List<GuardShift> list = shiftRepository.findShifts(startDate, endDate, guardId, normalizedBuilding, status);
        autoMarkAbsentIfOverdue(list);
        return mapShiftsToDto(list);
    }

    @Transactional
    public GuardShiftDto createShift(GuardShiftCreateRequest request) {
        User guard = userRepository.findById(request.getGuardId())
                .orElseThrow(() -> new IllegalArgumentException("Không tìm thấy nhân viên bảo vệ"));

        if (guard.getRole() != Role.GUARD) {
            throw new IllegalArgumentException("Tài khoản được gán phải có vai trò GUARD");
        }

        if (shiftRepository.existsByGuardIdAndShiftDateAndStartTime(
                guard.getId(), request.getShiftDate(), request.getStartTime())) {
            throw new IllegalArgumentException("Bảo vệ này đã có ca trực vào ngày và giờ này");
        }

        Area area = null;
        if (request.getAreaId() != null) {
            area = areaRepository.findById(request.getAreaId())
                    .orElseThrow(() -> new IllegalArgumentException("Không tìm thấy khu vực được chỉ định"));
        }

        // P1b (4.2): Xác định tòa nhà của ca và kiểm tra luân chuyển
        Building shiftBuilding = null;
        if (request.getBuildingId() != null) {
            shiftBuilding = buildingRepository.findById(request.getBuildingId())
                    .orElseThrow(() -> new IllegalArgumentException("Không tìm thấy tòa nhà"));
        } else if (guard.getTeam() != null && guard.getTeam().getBuilding() != null) {
            shiftBuilding = guard.getTeam().getBuilding();
        } else if (area != null && area.getFloorEntity() != null && area.getFloorEntity().getBuilding() != null) {
            shiftBuilding = area.getFloorEntity().getBuilding();
        }

        boolean isCross = false;
        String crossReason = null;
        if (guard.getTeam() != null && guard.getTeam().getBuilding() != null && shiftBuilding != null) {
            if (!guard.getTeam().getBuilding().getId().equals(shiftBuilding.getId())) {
                if (!Boolean.TRUE.equals(request.getCrossBuilding())) {
                    throw new IllegalArgumentException("Tòa nhà ca trực (" + shiftBuilding.getName()
                            + ") khác tòa nhà phụ trách của đội (" + guard.getTeam().getBuilding().getName()
                            + "). Cần xác nhận luân chuyển bảo vệ (crossBuilding = true).");
                }
                isCross = true;
                crossReason = request.getCrossBuildingReason();
            }
        }

        // BR-GB-04: Khu vực khi gán phải thuộc tòa nhà của ca trực
        if (area != null && shiftBuilding != null) {
            Building areaBuilding = (area.getFloorEntity() != null) ? area.getFloorEntity().getBuilding() : null;
            if (areaBuilding != null && !areaBuilding.getId().equals(shiftBuilding.getId())) {
                throw new IllegalArgumentException("Khu vực trực (" + area.getName() + " thuộc " + areaBuilding.getName()
                        + ") không thuộc tòa nhà của ca (" + shiftBuilding.getName() + ").");
            } else if (areaBuilding == null && area.getBuilding() != null && !area.getBuilding().equalsIgnoreCase(shiftBuilding.getName())) {
                throw new IllegalArgumentException("Khu vực trực (" + area.getName() + " thuộc " + area.getBuilding()
                        + ") không thuộc tòa nhà của ca (" + shiftBuilding.getName() + ").");
            }
        }

        GuardShift shift = GuardShift.builder()
                .guard(guard)
                .shiftDate(request.getShiftDate())
                .shiftType(request.getShiftType())
                .startTime(request.getStartTime())
                .endTime(request.getEndTime())
                .area(area)
                .building(shiftBuilding)
                .isCrossBuilding(isCross)
                .crossBuildingReason(crossReason)
                .status(ShiftStatus.SCHEDULED)
                .notes(request.getNotes())
                .isOvertime(Boolean.TRUE.equals(request.getIsOvertime()))
                .dutyPostCode(resolveDutyPostCode(request.getDutyPostCode(), null))
                .build();

        GuardShift saved = shiftRepository.save(shift);
        GuardShift effective = saved != null ? saved : shift;
        if (auditService != null) {
            auditService.record(
                    AuditTargetType.GUARD_SHIFT,
                    AuditAction.CREATE,
                    effective.getId() != null ? effective.getId().toString() : "UNKNOWN",
                    effective.getArea(),
                    effective.getGuard(),
                    null,
                    GuardShiftAuditSnapshot.from(effective),
                    truncateReason(effective.getNotes()),
                    auditService.resolveCurrentActor("GUARD_SCHEDULE_SERVICE")
            );
        }
        return mapShiftToDto(effective);
    }

    @Transactional
    public GuardShiftDto updateShift(UUID id, GuardShiftUpdateRequest request) {
        GuardShift shift = shiftRepository.findById(id)
                .orElseThrow(() -> new IllegalArgumentException("Không tìm thấy ca trực"));
        GuardShiftAuditSnapshot oldSnap = GuardShiftAuditSnapshot.from(shift);

        User guard = userRepository.findById(request.getGuardId())
                .orElseThrow(() -> new IllegalArgumentException("Không tìm thấy nhân viên bảo vệ"));

        Area area = null;
        if (request.getAreaId() != null) {
            area = areaRepository.findById(request.getAreaId())
                    .orElseThrow(() -> new IllegalArgumentException("Không tìm thấy khu vực được chỉ định"));
        }

        // P1b (4.2): Sửa ca không gửi buildingId (hoặc gửi đúng toà hiện tại) thì giữ toà hiện tại
        Building shiftBuilding = shift.getBuilding();
        boolean buildingChanged = false;
        if (request.getBuildingId() != null
                && (shiftBuilding == null || !request.getBuildingId().equals(shiftBuilding.getId()))) {
            shiftBuilding = buildingRepository.findById(request.getBuildingId())
                    .orElseThrow(() -> new IllegalArgumentException("Không tìm thấy tòa nhà"));
            buildingChanged = true;
        }
        boolean guardChanged = shift.getGuard() == null || !guard.getId().equals(shift.getGuard().getId());

        // Toà và bảo vệ không đổi: giữ nguyên cờ luân chuyển và lý do hiện có (ca điều chuyển, ca đã luân chuyển)
        boolean isCross = Boolean.TRUE.equals(shift.getIsCrossBuilding());
        String crossReason = shift.getCrossBuildingReason();
        if (buildingChanged || guardChanged) {
            Building teamBuilding = guard.getTeam() != null ? guard.getTeam().getBuilding() : null;
            isCross = teamBuilding != null && shiftBuilding != null && !teamBuilding.getId().equals(shiftBuilding.getId());
            if (isCross && !Boolean.TRUE.equals(request.getCrossBuilding())) {
                throw new IllegalArgumentException("Tòa nhà ca trực (" + shiftBuilding.getName()
                        + ") khác tòa nhà phụ trách của đội (" + teamBuilding.getName()
                        + "). Cần xác nhận luân chuyển bảo vệ (crossBuilding = true).");
            }
            if (!isCross) {
                crossReason = null;
            }
        }
        if (isCross && request.getCrossBuildingReason() != null) {
            crossReason = request.getCrossBuildingReason().isBlank() ? null : request.getCrossBuildingReason().trim();
        }

        // BR-GB-04: Khu vực khi gán phải thuộc tòa nhà của ca trực
        // Chỉ kiểm khi đổi khu vực hoặc đổi toà, để sửa ca cũ (vd. ca điều chuyển lấy khu vực dự phòng) không bị chặn
        UUID currentAreaId = shift.getArea() != null ? shift.getArea().getId() : null;
        boolean areaChanged = area != null && !area.getId().equals(currentAreaId);
        if (area != null && shiftBuilding != null && (areaChanged || buildingChanged)) {
            Building areaBuilding = (area.getFloorEntity() != null) ? area.getFloorEntity().getBuilding() : null;
            if (areaBuilding != null && !areaBuilding.getId().equals(shiftBuilding.getId())) {
                throw new IllegalArgumentException("Khu vực trực (" + area.getName() + " thuộc " + areaBuilding.getName()
                        + ") không thuộc tòa nhà của ca (" + shiftBuilding.getName() + ").");
            } else if (areaBuilding == null && area.getBuilding() != null && !area.getBuilding().equalsIgnoreCase(shiftBuilding.getName())) {
                throw new IllegalArgumentException("Khu vực trực (" + area.getName() + " thuộc " + area.getBuilding()
                        + ") không thuộc tòa nhà của ca (" + shiftBuilding.getName() + ").");
            }
        }

        shift.setGuard(guard);
        shift.setShiftDate(request.getShiftDate());
        shift.setShiftType(request.getShiftType());
        shift.setStartTime(request.getStartTime());
        shift.setEndTime(request.getEndTime());
        shift.setArea(area);
        shift.setBuilding(shiftBuilding);
        shift.setIsCrossBuilding(isCross);
        shift.setCrossBuildingReason(crossReason);
        if (request.getStatus() != null) {
            shift.setStatus(request.getStatus());
        }
        if (request.getIsOvertime() != null) {
            shift.setIsOvertime(request.getIsOvertime());
        }
        shift.setNotes(request.getNotes());
        if (request.getDutyPostCode() != null && !request.getDutyPostCode().isBlank()) {
            shift.setDutyPostCode(resolveDutyPostCode(request.getDutyPostCode(), shift.getDutyPostCode()));
        }

        GuardShift saved = shiftRepository.save(shift);
        GuardShift effective = saved != null ? saved : shift;
        if (auditService != null) {
            auditService.record(
                    AuditTargetType.GUARD_SHIFT,
                    AuditAction.UPDATE,
                    effective.getId() != null ? effective.getId().toString() : id.toString(),
                    effective.getArea(),
                    effective.getGuard(),
                    oldSnap,
                    GuardShiftAuditSnapshot.from(effective),
                    truncateReason(effective.getNotes()),
                    auditService.resolveCurrentActor("GUARD_SCHEDULE_SERVICE")
            );
        }
        return mapShiftToDto(effective);
    }

    /**
     * V90 (BR-DSP-13): mã vị trí trực của ca. Không gửi -> PATROL. Gửi mã khác mã hiện tại của ca thì phải là
     * vị trí đang sử dụng; giữ nguyên mã hiện tại thì không kiểm (vị trí đã bị ngừng sau khi xếp ca vẫn giữ được).
     */
    private String resolveDutyPostCode(String requested, String current) {
        if (requested == null || requested.isBlank()) {
            return DutyPostType.DEFAULT_CODE;
        }
        String code = requested.trim().toUpperCase();
        if (code.equals(current)) {
            return code;
        }
        DutyPostType post = dutyPostTypeRepository.findById(code)
                .orElseThrow(() -> new IllegalArgumentException("Không tìm thấy vị trí trực: " + code));
        if (!Boolean.TRUE.equals(post.getIsActive())) {
            throw new IllegalArgumentException("Vị trí trực " + post.getLabel() + " đã ngừng sử dụng");
        }
        return code;
    }

    @Transactional
    public void deleteShift(UUID id) {
        GuardShift shift = shiftRepository.findById(id)
                .orElseThrow(() -> new IllegalArgumentException("Không tìm thấy ca trực cần xóa"));

        if (shift.getStatus() == ShiftStatus.CHECKED_IN || shift.getStatus() == ShiftStatus.COMPLETED) {
            throw new IllegalStateException("Không thể xóa ca trực đang diễn ra hoặc đã hoàn thành");
        }
        GuardShiftAuditSnapshot oldSnap = GuardShiftAuditSnapshot.from(shift);
        Area shiftArea = shift.getArea();
        User shiftGuard = shift.getGuard();

        // Nullify foreign key references in shiftRequestRepository before deletion to preserve audit history
        List<GuardShiftRequest> linkedRequests = shiftRequestRepository.findAll().stream()
                .filter(r -> (r.getShift() != null && r.getShift().getId().equals(id)) ||
                             (r.getTargetShift() != null && r.getTargetShift().getId().equals(id)))
                .toList();

        for (GuardShiftRequest r : linkedRequests) {
            if (r.getStatus() == GuardShiftRequestStatus.PENDING) {
                r.setStatus(GuardShiftRequestStatus.CANCELLED);
                r.setReviewNotes("Ca trực đã bị Quản lý xóa khỏi lịch phân công.");
            }
            if (r.getShift() != null && r.getShift().getId().equals(id)) {
                r.setShift(null);
            }
            if (r.getTargetShift() != null && r.getTargetShift().getId().equals(id)) {
                r.setTargetShift(null);
            }
            shiftRequestRepository.save(r);
        }

        shiftRepository.delete(shift);
        if (auditService != null) {
            auditService.record(
                    AuditTargetType.GUARD_SHIFT,
                    AuditAction.DELETE,
                    id.toString(),
                    shiftArea,
                    shiftGuard,
                    oldSnap,
                    null,
                    "Xóa ca trực",
                    auditService.resolveCurrentActor("GUARD_SCHEDULE_SERVICE")
            );
        }
        log.info("Admin/FM deleted shift [{}]", id);
    }

    @Transactional
    public BulkClearShiftsResponse bulkClearShifts(BulkClearShiftsRequest request) {
        if (request.getStartDate() == null || request.getEndDate() == null) {
            throw new IllegalArgumentException("Ngày bắt đầu và ngày kết thúc không được để trống");
        }
        if (request.getEndDate().isBefore(request.getStartDate())) {
            throw new IllegalArgumentException("Ngày kết thúc không được trước ngày bắt đầu");
        }

        ShiftStatus targetStatus = Boolean.FALSE.equals(request.getOnlyScheduled()) ? null : ShiftStatus.SCHEDULED;
        String buildingParam = (request.getBuilding() == null || request.getBuilding().isBlank() || "ALL".equalsIgnoreCase(request.getBuilding().trim()))
                ? null : request.getBuilding().trim();

        List<GuardShift> candidateShifts = shiftRepository.findShifts(
                request.getStartDate(),
                request.getEndDate(),
                null,
                buildingParam,
                targetStatus
        );

        if (request.getTeamId() != null) {
            List<User> teamMembers = userRepository.findByTeamIdAndDeletedAtIsNullAndIsActiveTrue(request.getTeamId());
            Set<UUID> memberIds = teamMembers.stream().map(User::getId).collect(Collectors.toSet());

            List<GuardTeamDispatch> dispatches = dispatchRepository.findByToTeamIdAndStatus(request.getTeamId(), GuardDispatchStatus.ACTIVE);
            for (GuardTeamDispatch d : dispatches) {
                if (d.getGuard() != null) {
                    memberIds.add(d.getGuard().getId());
                }
            }

            candidateShifts = candidateShifts.stream()
                    .filter(s -> s.getGuard() != null && memberIds.contains(s.getGuard().getId()))
                    .collect(Collectors.toList());
        }

        List<GuardShift> shiftsToDelete = candidateShifts.stream()
                .filter(s -> s.getStatus() == ShiftStatus.SCHEDULED)
                .collect(Collectors.toList());

        Set<UUID> idsToDelete = shiftsToDelete.stream().map(GuardShift::getId).collect(Collectors.toSet());
        if (!idsToDelete.isEmpty()) {
            List<GuardShiftRequest> linkedRequests = shiftRequestRepository.findAll().stream()
                    .filter(r -> (r.getShift() != null && idsToDelete.contains(r.getShift().getId())) ||
                                 (r.getTargetShift() != null && idsToDelete.contains(r.getTargetShift().getId())))
                    .toList();
            for (GuardShiftRequest r : linkedRequests) {
                if (r.getStatus() == GuardShiftRequestStatus.PENDING) {
                    r.setStatus(GuardShiftRequestStatus.CANCELLED);
                    r.setReviewNotes("Lịch tuần đã được xóa hàng loạt bởi Quản lý.");
                }
                if (r.getShift() != null && idsToDelete.contains(r.getShift().getId())) {
                    r.setShift(null);
                }
                if (r.getTargetShift() != null && idsToDelete.contains(r.getTargetShift().getId())) {
                    r.setTargetShift(null);
                }
                shiftRequestRepository.save(r);
            }
        }

        int count = shiftsToDelete.size();
        if (count > 0) {
            shiftRepository.deleteAll(shiftsToDelete);
            if (auditService != null) {
                String targetId = request.getTeamId() != null
                        ? request.getTeamId().toString()
                        : (buildingParam != null ? buildingParam : "ALL");
                if (targetId.length() > 100) {
                    targetId = targetId.substring(0, 100);
                }
                auditService.record(
                        AuditTargetType.GUARD_SHIFT,
                        AuditAction.DELETE,
                        targetId,
                        null,
                        null,
                        null,
                        new GuardShiftBatchAuditSnapshot(
                                "BULK_CLEAR",
                                request.getTeamId(),
                                request.getStartDate(),
                                request.getEndDate(),
                                buildingParam,
                                count,
                                count
                        ),
                        String.format("Xóa hàng loạt %d ca trực chưa diễn ra", count),
                        auditService.resolveCurrentActor("GUARD_SCHEDULE_SERVICE")
                );
            }
        }

        log.info("Bulk cleared {} scheduled shifts from {} to {} (teamId: {}, building: {})",
                count, request.getStartDate(), request.getEndDate(), request.getTeamId(), buildingParam);

        return BulkClearShiftsResponse.builder()
                .clearedCount(count)
                .message(String.format("Đã xóa thành công %d ca trực chưa diễn ra.", count))
                .build();
    }

    // ==========================================
    // 4. GUARD PERSONAL SHIFTS & ATTENDANCE
    // ==========================================

    @Transactional
    public List<GuardShiftDto> getMyShifts(String guardEmail, LocalDate startDate, LocalDate endDate) {
        User guard = userRepository.findByEmail(guardEmail)
                .orElseThrow(() -> new IllegalArgumentException("Không tìm thấy thông tin tài khoản"));

        if (startDate == null) startDate = LocalDate.now().minusDays(3);
        if (endDate == null) endDate = LocalDate.now().plusDays(7);

        List<GuardShift> list = shiftRepository.findByGuardIdAndShiftDateBetweenOrderByShiftDateAscStartTimeAsc(
                guard.getId(), startDate, endDate
        );
        autoMarkAbsentIfOverdue(list);
        return mapShiftsToDto(list);
    }

    // Không rollback khi ném IllegalStateException vì nhánh quá hạn nhận ca cần lưu ShiftStatus.ABSENT và audit MARK_ABSENT.
    // Các lần ném IllegalStateException khác trong checkIn đều xảy ra trước khi ghi DB; AuditWriteException vẫn rollback bình thường.
    @Transactional(noRollbackFor = IllegalStateException.class)
    public GuardShiftDto checkIn(UUID shiftId, String guardEmail) {
        GuardShift shift = shiftRepository.findById(shiftId)
                .orElseThrow(() -> new IllegalArgumentException("Không tìm thấy ca trực"));

        User guard = userRepository.findByEmail(guardEmail)
                .orElseThrow(() -> new IllegalArgumentException("Không tìm thấy thông tin tài khoản"));

        if (!shift.getGuard().getId().equals(guard.getId())) {
            throw new IllegalArgumentException("Bạn không được phép điểm danh cho ca trực của người khác");
        }

        if (shift.getStatus() == ShiftStatus.CHECKED_IN) {
            throw new IllegalStateException("Ca trực đã được nhận trước đó.");
        }
        if (shift.getStatus() == ShiftStatus.COMPLETED) {
            throw new IllegalStateException("Ca trực đã hoàn thành.");
        }
        if (shift.getStatus() == ShiftStatus.ABSENT) {
            throw new IllegalStateException("Ca trực đã bị đánh vắng mặt do quá giờ nhận ca.");
        }
        if (shift.getStatus() == ShiftStatus.CANCELLED) {
            throw new IllegalStateException("Ca trực đã bị hủy.");
        }

        // Sequential Check: Earlier shifts of the guard on the same date must be completed
        List<GuardShift> priorShifts = shiftRepository
                .findByGuardIdAndShiftDateAndStartTimeLessThanOrderByStartTimeAsc(
                        guard.getId(), shift.getShiftDate(), shift.getStartTime()
                );
        for (GuardShift prior : priorShifts) {
            if (prior.getStatus() == ShiftStatus.CHECKED_IN || prior.getStatus() == ShiftStatus.SCHEDULED) {
                throw new IllegalStateException(String.format(
                        "Bạn cần hoàn thành ca trực trước (%s: %s - %s) trước khi nhận ca này.",
                        prior.getShiftType(), prior.getStartTime(), prior.getEndTime()
                ));
            }
        }

        // Time window check: Only allow check-in from [startTime - N min, startTime + N min]
        int checkInWindowMinutes = getCheckInWindowMinutes();
        LocalDateTime now = LocalDateTime.now();
        LocalDateTime shiftStart = LocalDateTime.of(shift.getShiftDate(), shift.getStartTime());
        LocalDateTime earliestCheckIn = shiftStart.minusMinutes(checkInWindowMinutes);
        LocalDateTime latestCheckIn = shiftStart.plusMinutes(checkInWindowMinutes);

        if (now.isBefore(earliestCheckIn)) {
            throw new IllegalStateException(String.format(
                    "Chưa đến giờ nhận ca. Bạn chỉ có thể nhận ca từ trước giờ bắt đầu %d phút (từ %s).",
                    checkInWindowMinutes,
                    earliestCheckIn.toLocalTime().toString()
            ));
        }

        GuardShiftAuditSnapshot oldSnap = GuardShiftAuditSnapshot.from(shift);
        if (now.isAfter(latestCheckIn)) {
            shift.setStatus(ShiftStatus.ABSENT);
            GuardShift savedAbsent = shiftRepository.save(shift);
            GuardShift effectiveAbsent = savedAbsent != null ? savedAbsent : shift;
            if (auditService != null) {
                auditService.record(
                        AuditTargetType.GUARD_SHIFT,
                        AuditAction.MARK_ABSENT,
                        effectiveAbsent.getId() != null ? effectiveAbsent.getId().toString() : shiftId.toString(),
                        effectiveAbsent.getArea(),
                        guard,
                        oldSnap,
                        GuardShiftAuditSnapshot.from(effectiveAbsent),
                        String.format("Quá thời gian nhận ca cho phép (%d phút)", checkInWindowMinutes),
                        AuditActor.user(guard)
                );
            }
            throw new IllegalStateException(String.format(
                    "Đã quá thời gian nhận ca cho phép (quá %d phút sau giờ bắt đầu ca). Ca trực đã bị ghi nhận VẮNG MẶT.",
                    checkInWindowMinutes
            ));
        }

        shift.setStatus(ShiftStatus.CHECKED_IN);
        shift.setCheckInAt(OffsetDateTime.now());
        GuardShift saved = shiftRepository.save(shift);
        GuardShift effective = saved != null ? saved : shift;
        if (auditService != null) {
            auditService.record(
                    AuditTargetType.GUARD_SHIFT,
                    AuditAction.CHECK_IN,
                    effective.getId() != null ? effective.getId().toString() : shiftId.toString(),
                    effective.getArea(),
                    guard,
                    oldSnap,
                    GuardShiftAuditSnapshot.from(effective),
                    null,
                    AuditActor.user(guard)
            );
        }
        log.info("Guard [{}] checked in for shift [{}] on [{}]", guard.getFullName(), effective.getId(), effective.getShiftDate());
        return mapShiftToDto(effective);
    }

    @Transactional
    public GuardShiftDto checkOut(UUID shiftId, String guardEmail) {
        GuardShift shift = shiftRepository.findById(shiftId)
                .orElseThrow(() -> new IllegalArgumentException("Không tìm thấy ca trực"));

        User guard = userRepository.findByEmail(guardEmail)
                .orElseThrow(() -> new IllegalArgumentException("Không tìm thấy thông tin tài khoản"));

        if (!shift.getGuard().getId().equals(guard.getId())) {
            throw new IllegalArgumentException("Bạn không được phép điểm danh cho ca trực của người khác");
        }

        if (shift.getStatus() != ShiftStatus.CHECKED_IN) {
            throw new IllegalStateException("Ca trực chưa được nhận hoặc đã kết thúc/hủy.");
        }

        // Check-out window check: Only allow checkout from [endTime, endTime + N min]
        int checkOutWindowMinutes = getCheckOutWindowMinutes();
        LocalDateTime now = LocalDateTime.now();
        LocalDate endDate = shift.getEndTime().isBefore(shift.getStartTime())
                ? shift.getShiftDate().plusDays(1)
                : shift.getShiftDate();
        LocalDateTime shiftEnd = LocalDateTime.of(endDate, shift.getEndTime());
        LocalDateTime latestCheckOut = shiftEnd.plusMinutes(checkOutWindowMinutes);

        if (now.isBefore(shiftEnd)) {
            throw new IllegalStateException(String.format(
                    "Chưa đến giờ kết thúc ca trực (%s). Bạn chỉ có thể hoàn thành ca từ đúng giờ kết thúc đến sau %d phút.",
                    shift.getEndTime().toString(),
                    checkOutWindowMinutes
            ));
        }

        if (now.isAfter(latestCheckOut)) {
            throw new IllegalStateException(String.format(
                    "Đã quá thời gian kết thúc ca cho phép (quá %d phút sau giờ kết thúc ca %s). Vui lòng liên hệ Quản trị viên để được hỗ trợ.",
                    checkOutWindowMinutes,
                    shift.getEndTime().toString()
            ));
        }

        GuardShiftAuditSnapshot oldSnap = GuardShiftAuditSnapshot.from(shift);
        shift.setStatus(ShiftStatus.COMPLETED);
        shift.setCheckOutAt(OffsetDateTime.now());
        GuardShift saved = shiftRepository.save(shift);
        GuardShift effective = saved != null ? saved : shift;
        if (auditService != null) {
            auditService.record(
                    AuditTargetType.GUARD_SHIFT,
                    AuditAction.CHECK_OUT,
                    effective.getId() != null ? effective.getId().toString() : shiftId.toString(),
                    effective.getArea(),
                    guard,
                    oldSnap,
                    GuardShiftAuditSnapshot.from(effective),
                    null,
                    AuditActor.user(guard)
            );
        }
        log.info("Guard [{}] checked out from shift [{}] on [{}]", guard.getFullName(), effective.getId(), effective.getShiftDate());
        return mapShiftToDto(effective);
    }

    private void autoMarkAbsentIfOverdue(List<GuardShift> shifts) {
        markAbsentIfOverdue(shifts, LocalDateTime.now(), AuditActor.system("GUARD_SHIFT_AUTO_ABSENT"),
                "Tự động đánh vắng mặt do quá giờ nhận ca");
    }

    /**
     * L4 (V154): job nền ({@code GuardShiftAbsentScanJob}). Ca SCHEDULED của hôm qua / hôm nay (giờ Việt Nam) có
     * now &gt; giờ bắt đầu + GUARD_SHIFT_CHECK_IN_WINDOW_MINUTES -> ABSENT, audit MARK_ABSENT bởi SYSTEM.
     *
     * @return số ca vừa chuyển sang ABSENT
     */
    @Transactional
    public int markOverdueShiftsAbsent(OffsetDateTime now) {
        LocalDateTime nowLocal = now.atZoneSameInstant(VN_ZONE).toLocalDateTime();
        LocalDate today = nowLocal.toLocalDate();
        List<GuardShift> scheduled = shiftRepository.findByStatusAndShiftDateBetweenOrderByShiftDateAscStartTimeAsc(
                ShiftStatus.SCHEDULED, today.minusDays(1), today);
        return markAbsentIfOverdue(scheduled, nowLocal, AuditActor.system("GUARD_SHIFT_ABSENT_SCAN_JOB"),
                "Job tự động ghi nhận vắng mặt do quá giờ nhận ca");
    }

    /**
     * Lõi dùng chung cho job và các chỗ gọi cũ ({@link #autoMarkAbsentIfOverdue}): ca SCHEDULED có
     * {@code nowLocal} &gt; giờ bắt đầu + N -> ABSENT, ghi audit MARK_ABSENT với {@code actor}.
     */
    private int markAbsentIfOverdue(List<GuardShift> shifts, LocalDateTime nowLocal, AuditActor actor, String reason) {
        if (shifts == null || shifts.isEmpty()) return 0;
        int checkInWindowMinutes = getCheckInWindowMinutes();
        int marked = 0;
        for (GuardShift shift : shifts) {
            if (shift.getStatus() == ShiftStatus.SCHEDULED) {
                LocalDateTime shiftStart = LocalDateTime.of(shift.getShiftDate(), shift.getStartTime());
                LocalDateTime latestCheckIn = shiftStart.plusMinutes(checkInWindowMinutes);
                if (nowLocal.isAfter(latestCheckIn)) {
                    GuardShiftAuditSnapshot oldSnap = GuardShiftAuditSnapshot.from(shift);
                    shift.setStatus(ShiftStatus.ABSENT);
                    GuardShift saved = shiftRepository.save(shift);
                    GuardShift effective = saved != null ? saved : shift;
                    if (auditService != null) {
                        auditService.record(
                                AuditTargetType.GUARD_SHIFT,
                                AuditAction.MARK_ABSENT,
                                effective.getId() != null ? effective.getId().toString() : "UNKNOWN",
                                effective.getArea(),
                                effective.getGuard(),
                                oldSnap,
                                GuardShiftAuditSnapshot.from(effective),
                                reason,
                                actor
                        );
                    }
                    marked++;
                }
            }
        }
        return marked;
    }

    // ==========================================
    // 5. XỬ LÝ VẮNG MẶT (V154, L4): FM xác nhận bảo vệ có mặt
    // ==========================================

    /**
     * Ca VẮNG MẶT của ngày {@code date} (mặc định hôm nay), lọc theo đội và toà của ca (toà của ca -> toà của đội).
     * {@code canConfirm} = ca chưa kết thúc (A-1) và tài khoản bảo vệ còn hoạt động.
     */
    @Transactional(readOnly = true)
    public List<GuardShiftAbsenceDto> getAbsences(LocalDate date, UUID teamId, UUID buildingId) {
        LocalDate effectiveDate = date != null ? date : LocalDate.now(VN_ZONE);
        LocalDateTime nowLocal = LocalDateTime.now(VN_ZONE);
        int window = getCheckInWindowMinutes();
        return shiftRepository.findWithGuardByShiftDateAndStatus(effectiveDate, ShiftStatus.ABSENT).stream()
                .filter(s -> teamId == null || (s.getGuard().getTeam() != null && teamId.equals(s.getGuard().getTeam().getId())))
                .filter(s -> {
                    Building b = attendanceBuildingOf(s);
                    return buildingId == null || (b != null && buildingId.equals(b.getId()));
                })
                .map(s -> toAbsenceDto(s, nowLocal, window))
                .collect(Collectors.toList());
    }

    /** Lịch sử điều chỉnh vắng mặt (4 cột attendance_adjust_*) của ca trong [from, to]; thiếu ngày thì lấy hôm nay. */
    @Transactional(readOnly = true)
    public List<AttendanceAdjustmentDto> getAttendanceAdjustments(LocalDate from, LocalDate to, UUID teamId) {
        LocalDate effectiveTo = to != null ? to : (from != null ? from : LocalDate.now(VN_ZONE));
        LocalDate effectiveFrom = from != null ? from : effectiveTo;
        if (effectiveFrom.isAfter(effectiveTo)) {
            throw new IllegalArgumentException("Ngày bắt đầu không được sau ngày kết thúc");
        }
        return shiftRepository.findAttendanceAdjustments(effectiveFrom, effectiveTo).stream()
                .filter(s -> teamId == null || (s.getGuard().getTeam() != null && teamId.equals(s.getGuard().getTeam().getId())))
                .map(this::toAdjustmentDto)
                .collect(Collectors.toList());
    }

    /**
     * L4: FM chuyển ca ABSENT -> CHECKED_IN khi đã xác minh bảo vệ có mặt. Khoá dòng ca (PESSIMISTIC_WRITE) để chặn bấm
     * hai lần. Xung đột trạng thái -> 409; dữ liệu nhập sai -> 400. Thành công: giờ nhận ca = {@code arrivalAt}
     * (giờ Việt Nam), lưu người / thời điểm / lý do / ghi chú điều chỉnh, audit CONFIRM_PRESENCE, thông báo
     * SHIFT_PRESENCE_CONFIRMED cho bảo vệ. Sau đó bảo vệ trả ca như bình thường.
     */
    @Transactional
    public GuardShiftDto confirmPresence(UUID shiftId, ConfirmPresenceRequest request, String managerEmail) {
        User manager = userRepository.findByEmail(managerEmail)
                .orElseThrow(() -> new IllegalArgumentException("Không tìm thấy thông tin tài khoản"));
        GuardShift shift = shiftRepository.findByIdForUpdate(shiftId)
                .orElseThrow(() -> new IllegalArgumentException("Không tìm thấy ca trực"));

        LocalDateTime nowLocal = LocalDateTime.now(VN_ZONE);
        LocalDateTime start = LocalDateTime.of(shift.getShiftDate(), shift.getStartTime());
        LocalDateTime end = IncidentRecipientResolver.shiftEnd(shift);
        User guard = shift.getGuard();

        if (shift.getStatus() != ShiftStatus.ABSENT) {
            throw new ConcurrentReviewException("Ca trực không ở trạng thái VẮNG MẶT nên không cần xác nhận có mặt");
        }
        if (!nowLocal.isBefore(end)) {
            throw new ConcurrentReviewException(String.format(
                    "Ca trực đã kết thúc lúc %s ngày %s, không thể chuyển sang ĐANG TRỰC",
                    end.format(HH_MM), end.format(DD_MM_YYYY)));
        }
        if (guard == null || !IncidentRecipientResolver.isActiveAccount(guard)) {
            throw new ConcurrentReviewException("Tài khoản bảo vệ đã bị vô hiệu hoá hoặc đã xoá. Mở lại tài khoản trước khi điều chỉnh");
        }
        if (hasOtherRunningCheckedInShift(guard, shift, nowLocal)) {
            throw new ConcurrentReviewException("Bảo vệ đang có ca khác ở trạng thái ĐANG TRỰC, không thể nhận thêm ca này");
        }

        if (request == null) {
            throw new IllegalArgumentException("Thiếu thông tin xác nhận có mặt");
        }
        LocalDateTime arrivalAt = request.getArrivalAt();
        if (arrivalAt == null || arrivalAt.isBefore(start) || arrivalAt.isAfter(nowLocal)) {
            throw new IllegalArgumentException(String.format(
                    "Giờ có mặt phải từ giờ bắt đầu ca (%s) đến hiện tại (%s)", start.format(HH_MM), nowLocal.format(HH_MM)));
        }
        if (request.getReason() == null) {
            throw new IllegalArgumentException("Vui lòng chọn lý do điều chỉnh");
        }
        String note = request.getNote() != null ? request.getNote().trim() : "";
        if (note.length() < MIN_ADJUST_NOTE_LENGTH) {
            throw new IllegalArgumentException("Ghi chú xác minh phải có ít nhất " + MIN_ADJUST_NOTE_LENGTH + " ký tự");
        }
        if (!Boolean.TRUE.equals(request.getVerified())) {
            throw new IllegalArgumentException("Cần xác nhận đã xác minh bảo vệ đang có mặt tại tòa được phân công");
        }

        GuardShiftAuditSnapshot oldSnap = GuardShiftAuditSnapshot.from(shift);
        shift.setStatus(ShiftStatus.CHECKED_IN);
        shift.setCheckInAt(arrivalAt.atZone(VN_ZONE).toOffsetDateTime());
        shift.setAttendanceAdjustedBy(manager);
        shift.setAttendanceAdjustedAt(OffsetDateTime.now());
        shift.setAttendanceAdjustReason(request.getReason());
        shift.setAttendanceAdjustNote(note);
        GuardShift saved = shiftRepository.save(shift);
        GuardShift effective = saved != null ? saved : shift;

        long lateMinutes = Math.max(0, Duration.between(start, arrivalAt).toMinutes());
        if (auditService != null) {
            auditService.record(
                    AuditTargetType.GUARD_SHIFT,
                    AuditAction.CONFIRM_PRESENCE,
                    effective.getId() != null ? effective.getId().toString() : shiftId.toString(),
                    effective.getArea(),
                    guard,
                    oldSnap,
                    GuardShiftAuditSnapshot.from(effective),
                    truncateReason(String.format("Xác nhận có mặt lúc %s (muộn %d phút). Lý do: %s. Ghi chú: %s",
                            arrivalAt.format(HH_MM), lateMinutes, request.getReason().label(), note)),
                    AuditActor.user(manager)
            );
        }
        notificationRepository.save(Notification.builder()
                .recipient(guard)
                .type(NotificationType.SHIFT_PRESENCE_CONFIRMED)
                .title("Quản lý xác nhận bạn có mặt")
                .message(String.format("%s ngày %s đã được chuyển từ Vắng mặt sang Đang trực, giờ nhận ca %s. Lý do: %s.",
                        shiftTypeLabel(effective.getShiftType()), effective.getShiftDate().format(DD_MM_YYYY),
                        arrivalAt.format(HH_MM), request.getReason().label()))
                .referenceId(effective.getId())
                .referenceType(REF_TYPE_GUARD_SHIFT)
                .isRead(false)
                .build());
        log.info("FM [{}] confirmed presence for shift [{}] of guard [{}] at {}", manager.getEmail(), effective.getId(),
                guard.getFullName(), arrivalAt);
        return mapShiftToDto(effective);
    }

    /** Bảo vệ có ca khác CHECKED_IN chưa kết thúc (hôm qua tới ngày mai) — không cho hai ca cùng ĐANG TRỰC. */
    private boolean hasOtherRunningCheckedInShift(User guard, GuardShift shift, LocalDateTime nowLocal) {
        LocalDate today = nowLocal.toLocalDate();
        return shiftRepository.findByGuardIdAndShiftDateBetweenOrderByShiftDateAscStartTimeAsc(
                        guard.getId(), today.minusDays(1), today.plusDays(1)).stream()
                .anyMatch(s -> !s.getId().equals(shift.getId())
                        && s.getStatus() == ShiftStatus.CHECKED_IN
                        && nowLocal.isBefore(IncidentRecipientResolver.shiftEnd(s)));
    }

    /** Toà của ca cho tab vắng mặt: toà của ca -> toà của đội. */
    private static Building attendanceBuildingOf(GuardShift s) {
        if (s.getBuilding() != null) {
            return s.getBuilding();
        }
        return s.getGuard() != null && s.getGuard().getTeam() != null ? s.getGuard().getTeam().getBuilding() : null;
    }

    private static String attendanceBuildingNameOf(GuardShift s) {
        Building b = attendanceBuildingOf(s);
        if (b != null) {
            return b.getName();
        }
        return s.getGuard() != null && s.getGuard().getTeam() != null ? s.getGuard().getTeam().getDescription() : null;
    }

    private GuardShiftAbsenceDto toAbsenceDto(GuardShift s, LocalDateTime nowLocal, int checkInWindowMinutes) {
        User guard = s.getGuard();
        GuardTeam team = guard != null ? guard.getTeam() : null;
        Building building = attendanceBuildingOf(s);
        LocalDateTime start = LocalDateTime.of(s.getShiftDate(), s.getStartTime());
        LocalDateTime end = IncidentRecipientResolver.shiftEnd(s);
        String blockReason = null;
        if (!nowLocal.isBefore(end)) {
            blockReason = BLOCK_SHIFT_ENDED;
        } else if (guard == null || !IncidentRecipientResolver.isActiveAccount(guard)) {
            blockReason = BLOCK_ACCOUNT_INACTIVE;
        }
        return GuardShiftAbsenceDto.builder()
                .shiftId(s.getId())
                .guardId(guard != null ? guard.getId() : null)
                .guardName(guard != null ? guard.getFullName() : null)
                .guardCode(guard != null ? guard.getUserCode() : null)
                .teamId(team != null ? team.getId() : null)
                .teamName(team != null ? team.getTeamName() : null)
                .shiftDate(s.getShiftDate())
                .shiftType(s.getShiftType())
                .startTime(s.getStartTime())
                .endTime(s.getEndTime())
                .shiftEndAt(end)
                .buildingId(building != null ? building.getId() : null)
                .buildingName(attendanceBuildingNameOf(s))
                .markedAbsentAt(start.plusMinutes(checkInWindowMinutes))
                .status(s.getStatus())
                .canConfirm(blockReason == null)
                .blockReason(blockReason)
                .build();
    }

    private AttendanceAdjustmentDto toAdjustmentDto(GuardShift s) {
        User guard = s.getGuard();
        GuardTeam team = guard != null ? guard.getTeam() : null;
        User adjustedBy = s.getAttendanceAdjustedBy();
        LocalDateTime start = LocalDateTime.of(s.getShiftDate(), s.getStartTime());
        LocalDateTime arrival = s.getCheckInAt() != null
                ? s.getCheckInAt().atZoneSameInstant(VN_ZONE).toLocalDateTime()
                : null;
        return AttendanceAdjustmentDto.builder()
                .shiftId(s.getId())
                .guardId(guard != null ? guard.getId() : null)
                .guardName(guard != null ? guard.getFullName() : null)
                .guardCode(guard != null ? guard.getUserCode() : null)
                .teamId(team != null ? team.getId() : null)
                .teamName(team != null ? team.getTeamName() : null)
                .shiftDate(s.getShiftDate())
                .shiftType(s.getShiftType())
                .startTime(s.getStartTime())
                .endTime(s.getEndTime())
                .buildingId(attendanceBuildingOf(s) != null ? attendanceBuildingOf(s).getId() : null)
                .buildingName(attendanceBuildingNameOf(s))
                .arrivalAt(arrival)
                .lateMinutes(arrival != null ? Math.max(0, Duration.between(start, arrival).toMinutes()) : null)
                .reason(s.getAttendanceAdjustReason())
                .reasonLabel(s.getAttendanceAdjustReason() != null ? s.getAttendanceAdjustReason().label() : null)
                .note(s.getAttendanceAdjustNote())
                .adjustedById(adjustedBy != null ? adjustedBy.getId() : null)
                .adjustedByName(adjustedBy != null ? adjustedBy.getFullName() : null)
                .adjustedAt(s.getAttendanceAdjustedAt())
                .currentStatus(s.getStatus())
                .build();
    }

    private static String shiftTypeLabel(ShiftType type) {
        if (type == null) return "Ca trực";
        return switch (type) {
            case SHIFT_MORNING -> "Ca Sáng (06:00 - 14:00)";
            case SHIFT_AFTERNOON -> "Ca Chiều (14:00 - 22:00)";
            case SHIFT_NIGHT -> "Ca Đêm (22:00 - 06:00)";
        };
    }

    int getCheckInWindowMinutes() {
        if (systemConfigService == null) {
            return Integer.parseInt(ConfigKey.GUARD_SHIFT_CHECK_IN_WINDOW_MINUTES.getDefaultValue());
        }
        return systemConfigService.getIntWithinBounds(ConfigKey.GUARD_SHIFT_CHECK_IN_WINDOW_MINUTES);
    }

    int getCheckOutWindowMinutes() {
        if (systemConfigService == null) {
            return Integer.parseInt(ConfigKey.GUARD_SHIFT_CHECK_OUT_WINDOW_MINUTES.getDefaultValue());
        }
        return systemConfigService.getIntWithinBounds(ConfigKey.GUARD_SHIFT_CHECK_OUT_WINDOW_MINUTES);
    }

    private static String truncateReason(String reason) {
        if (reason == null) {
            return null;
        }
        return reason.length() > 500 ? reason.substring(0, 500) : reason;
    }

    @Transactional(readOnly = true)
    public BuildingRotationReportResponse getBuildingRotationReport(LocalDate from, LocalDate to, UUID teamId) {
        LocalDate effectiveFrom = from != null ? from : LocalDate.now().withDayOfMonth(1);
        LocalDate effectiveTo = to != null ? to : effectiveFrom.plusMonths(1).minusDays(1);

        if (effectiveFrom.isAfter(effectiveTo)) {
            throw new IllegalArgumentException("Ngày bắt đầu không được sau ngày kết thúc");
        }

        List<User> guards;
        if (teamId != null) {
            guards = userRepository.findByTeamIdAndDeletedAtIsNullAndIsActiveTrue(teamId);
        } else {
            guards = userRepository.findByRoleAndDeletedAtIsNullAndIsActiveTrue(Role.GUARD);
        }

        List<GuardShift> shifts = shiftRepository.findShiftsForRotationReport(effectiveFrom, effectiveTo, teamId);
        Map<UUID, List<GuardShift>> shiftsByGuard = shifts.stream()
                .collect(Collectors.groupingBy(s -> s.getGuard().getId()));

        List<Building> activeBuildings = buildingRepository.findByIsActiveTrueOrderByNameAsc();
        List<BuildingRotationReportResponse.BuildingSummaryDto> buildingSummaries = activeBuildings.stream()
                .map(b -> new BuildingRotationReportResponse.BuildingSummaryDto(b.getId(), b.getName()))
                .collect(Collectors.toList());

        List<BuildingRotationReportResponse.GuardRotationItemDto> items = new ArrayList<>();
        int guardsWithCrossBuilding = 0;

        for (User guard : guards) {
            List<GuardShift> guardShifts = shiftsByGuard.getOrDefault(guard.getId(), Collections.emptyList());
            GuardTeam team = guard.getTeam();
            UUID homeBuildingId = (team != null && team.getBuilding() != null) ? team.getBuilding().getId() : null;
            String homeBuildingName = (team != null && team.getBuilding() != null)
                    ? team.getBuilding().getName()
                    : (team != null ? team.getDescription() : null);

            Map<String, Integer> shiftsByBuildingName = new HashMap<>();
            int totalShifts = guardShifts.size();
            int outsideTeamBuildingShifts = 0;
            int unknownBuildingShifts = 0;

            for (GuardShift s : guardShifts) {
                // Toà của ca theo FK (toà của ca -> toà của khu vực qua tầng); không suy từ đội vì đang so với toà đội
                Building shiftB = s.getBuilding() != null ? s.getBuilding()
                        : (s.getArea() != null && s.getArea().getFloorEntity() != null ? s.getArea().getFloorEntity().getBuilding() : null);
                String bName = shiftB != null ? shiftB.getName() : "Chưa xác định";
                shiftsByBuildingName.put(bName, shiftsByBuildingName.getOrDefault(bName, 0) + 1);

                if (shiftB == null) {
                    // N3: ca chưa xác định được toà không tính vào "ngoài toà đội"
                    unknownBuildingShifts++;
                } else if (homeBuildingId != null && !shiftB.getId().equals(homeBuildingId)) {
                    outsideTeamBuildingShifts++;
                }
            }

            if (outsideTeamBuildingShifts > 0) {
                guardsWithCrossBuilding++;
            }

            items.add(new BuildingRotationReportResponse.GuardRotationItemDto(
                    guard.getId(),
                    guard.getFullName(),
                    guard.getUserCode(),
                    team != null ? team.getId() : null,
                    team != null ? team.getTeamName() : null,
                    homeBuildingId,
                    homeBuildingName,
                    totalShifts,
                    outsideTeamBuildingShifts,
                    unknownBuildingShifts,
                    outsideTeamBuildingShifts == 0,
                    shiftsByBuildingName
            ));
        }

        return new BuildingRotationReportResponse(
                effectiveFrom,
                effectiveTo,
                buildingSummaries,
                items,
                guards.size(),
                guardsWithCrossBuilding
        );
    }

    /** Toà của ca theo FK: toà của ca -> toà của khu vực qua tầng -> toà của đội; không xác định được thì null. */
    private Building resolveShiftBuilding(GuardShift s) {
        if (s.getBuilding() != null) {
            return s.getBuilding();
        }
        if (s.getArea() != null && s.getArea().getFloorEntity() != null && s.getArea().getFloorEntity().getBuilding() != null) {
            return s.getArea().getFloorEntity().getBuilding();
        }
        if (s.getGuard() != null && s.getGuard().getTeam() != null) {
            return s.getGuard().getTeam().getBuilding();
        }
        return null;
    }

    private GuardShiftDto mapShiftToDto(GuardShift s) {
        return mapShiftToDto(s, loadDutyPostLabels());
    }

    // P1b (4.4): nạp danh mục vị trí trực một lần cho cả danh sách ca
    private List<GuardShiftDto> mapShiftsToDto(List<GuardShift> shifts) {
        Map<String, String> dutyPostLabels = loadDutyPostLabels();
        return shifts.stream().map(s -> mapShiftToDto(s, dutyPostLabels)).collect(Collectors.toList());
    }

    private Map<String, String> loadDutyPostLabels() {
        Map<String, String> labels = new HashMap<>();
        for (DutyPostType post : dutyPostTypeRepository.findAll()) {
            labels.put(post.getCode(), post.getLabel());
        }
        return labels;
    }

    private GuardShiftDto mapShiftToDto(GuardShift s, Map<String, String> dutyPostLabels) {
        String shiftBuilding = (s.getArea() != null && s.getArea().getBuilding() != null && !s.getArea().getBuilding().isBlank())
                ? s.getArea().getBuilding()
                : (s.getGuard() != null && s.getGuard().getTeam() != null ? s.getGuard().getTeam().getDescription() : null);

        // P1b (4.4): buildingId/buildingName lấy theo thứ tự toà của ca -> toà của khu vực (qua tầng)
        // -> toà của đội -> team.description. Field building giữ cách tính cũ ở trên.
        Building resolvedBuilding = resolveShiftBuilding(s);
        UUID shiftBuildingId = resolvedBuilding != null ? resolvedBuilding.getId() : null;
        String shiftBuildingName = resolvedBuilding != null
                ? resolvedBuilding.getName()
                : (s.getGuard() != null && s.getGuard().getTeam() != null ? s.getGuard().getTeam().getDescription() : null);

        String dutyPostLabel = s.getDutyPostCode() != null
                ? dutyPostLabels.getOrDefault(s.getDutyPostCode(), s.getDutyPostCode())
                : null;

        return GuardShiftDto.builder()
                .id(s.getId())
                .guardId(s.getGuard().getId())
                .guardName(s.getGuard().getFullName())
                .guardCode(s.getGuard().getUserCode())
                .shiftDate(s.getShiftDate())
                .shiftType(s.getShiftType())
                .startTime(s.getStartTime())
                .endTime(s.getEndTime())
                .areaId(s.getArea() != null ? s.getArea().getId() : null)
                .areaName(s.getArea() != null ? s.getArea().getName() : null)
                .buildingId(shiftBuildingId)
                .buildingName(shiftBuildingName)
                .building(shiftBuilding)
                .crossBuilding(Boolean.TRUE.equals(s.getIsCrossBuilding()))
                .crossBuildingReason(s.getCrossBuildingReason())
                .status(s.getStatus())
                .checkInAt(s.getCheckInAt())
                .checkOutAt(s.getCheckOutAt())
                .notes(s.getNotes())
                .isOvertime(s.getIsOvertime())
                .dutyPostCode(s.getDutyPostCode())
                .dutyPostLabel(dutyPostLabel)
                .build();
    }
}
