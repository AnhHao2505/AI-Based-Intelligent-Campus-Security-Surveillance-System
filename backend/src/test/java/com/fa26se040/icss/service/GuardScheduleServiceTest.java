package com.fa26se040.icss.service;

import com.fa26se040.icss.dto.accesscontrol.snapshot.GuardShiftAuditSnapshot;
import com.fa26se040.icss.dto.accesscontrol.snapshot.GuardShiftBatchAuditSnapshot;
import com.fa26se040.icss.dto.audit.AuditActor;
import com.fa26se040.icss.dto.guard.BulkClearShiftsRequest;
import com.fa26se040.icss.dto.guard.BulkClearShiftsResponse;
import com.fa26se040.icss.dto.guard.GuardShiftCreateRequest;
import com.fa26se040.icss.dto.guard.GuardShiftDto;
import com.fa26se040.icss.dto.guard.GuardShiftUpdateRequest;
import com.fa26se040.icss.entity.GuardShift;
import com.fa26se040.icss.entity.User;
import com.fa26se040.icss.enums.AuditAction;
import com.fa26se040.icss.enums.AuditTargetType;
import com.fa26se040.icss.enums.ConfigKey;
import com.fa26se040.icss.enums.Role;
import com.fa26se040.icss.enums.ShiftStatus;
import com.fa26se040.icss.enums.ShiftType;
import com.fa26se040.icss.repository.AreaRepository;
import com.fa26se040.icss.repository.GuardShiftRepository;
import com.fa26se040.icss.repository.UserRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.time.DayOfWeek;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.temporal.TemporalAdjusters;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class GuardScheduleServiceTest {

    @Mock
    private GuardShiftRepository shiftRepository;

    @Mock
    private UserRepository userRepository;

    @Mock
    private AreaRepository areaRepository;

    @Mock
    private com.fa26se040.icss.repository.GuardTeamRepository teamRepository;

    @Mock
    private com.fa26se040.icss.repository.GuardShiftRequestRepository shiftRequestRepository;

    @Mock
    private com.fa26se040.icss.repository.GuardTeamDispatchRepository dispatchRepository;

    @Mock
    private com.fa26se040.icss.repository.BuildingRepository buildingRepository;

    @Mock
    private SystemConfigService systemConfigService;

    @Mock
    private AuditService auditService;

    @InjectMocks
    private GuardScheduleService guardScheduleService;

    private User guardUser;

    @BeforeEach
    void setUp() {
        lenient().when(systemConfigService.getIntWithinBounds(ConfigKey.GUARD_SHIFT_CHECK_IN_WINDOW_MINUTES)).thenReturn(5);
        lenient().when(systemConfigService.getIntWithinBounds(ConfigKey.GUARD_SHIFT_CHECK_OUT_WINDOW_MINUTES)).thenReturn(5);

        guardUser = User.builder()
                .id(UUID.randomUUID())
                .fullName("Nguyễn Văn An")
                .userCode("SEC-001")
                .role(Role.GUARD)
                .email("guard.an@fpt.edu.vn")
                .build();
    }


    @Test
    @DisplayName("Bảo vệ điểm danh Check-in thành công trong khung giờ cho phép")
    void testCheckIn_Success() {
        UUID shiftId = UUID.randomUUID();
        LocalTime nowTime = LocalTime.now();
        GuardShift shift = GuardShift.builder()
                .id(shiftId)
                .guard(guardUser)
                .shiftDate(LocalDate.now())
                .shiftType(ShiftType.SHIFT_MORNING)
                .startTime(nowTime)
                .endTime(nowTime.plusHours(8))
                .status(ShiftStatus.SCHEDULED)
                .build();

        when(shiftRepository.findById(shiftId)).thenReturn(Optional.of(shift));
        when(userRepository.findByEmail(guardUser.getEmail())).thenReturn(Optional.of(guardUser));
        when(shiftRepository.findByGuardIdAndShiftDateAndStartTimeLessThanOrderByStartTimeAsc(any(), any(), any()))
                .thenReturn(List.of());
        when(shiftRepository.save(any())).thenReturn(shift);

        GuardShiftDto result = guardScheduleService.checkIn(shiftId, guardUser.getEmail());

        assertNotNull(result);
        assertEquals(ShiftStatus.CHECKED_IN, shift.getStatus());
        assertNotNull(shift.getCheckInAt());
    }

    @Test
    @DisplayName("Bảo vệ điểm danh thất bại khi chưa đến khung giờ nhận ca (trước hơn 5 phút)")
    void testCheckIn_Fail_TooEarly() {
        UUID shiftId = UUID.randomUUID();
        LocalDateTime futureDateTime = LocalDateTime.now().plusHours(2);
        LocalTime futureTime = futureDateTime.toLocalTime();
        GuardShift shift = GuardShift.builder()
                .id(shiftId)
                .guard(guardUser)
                .shiftDate(futureDateTime.toLocalDate())
                .shiftType(ShiftType.SHIFT_AFTERNOON)
                .startTime(futureTime)
                .endTime(futureTime.plusHours(8))
                .status(ShiftStatus.SCHEDULED)
                .build();

        when(shiftRepository.findById(shiftId)).thenReturn(Optional.of(shift));
        when(userRepository.findByEmail(guardUser.getEmail())).thenReturn(Optional.of(guardUser));
        when(shiftRepository.findByGuardIdAndShiftDateAndStartTimeLessThanOrderByStartTimeAsc(any(), any(), any()))
                .thenReturn(List.of());

        IllegalStateException ex = assertThrows(IllegalStateException.class,
                () -> guardScheduleService.checkIn(shiftId, guardUser.getEmail()));
        assertTrue(ex.getMessage().contains("Chưa đến giờ nhận ca"));
    }

    @Test
    @DisplayName("Bảo vệ điểm danh thất bại và bị đánh vắng khi quá 5 phút sau giờ bắt đầu ca")
    void testCheckIn_Fail_Overdue_MarksAbsent() {
        UUID shiftId = UUID.randomUUID();
        LocalDateTime pastDateTime = LocalDateTime.now().minusHours(1);
        LocalTime pastTime = pastDateTime.toLocalTime();
        GuardShift shift = GuardShift.builder()
                .id(shiftId)
                .guard(guardUser)
                .shiftDate(pastDateTime.toLocalDate())
                .shiftType(ShiftType.SHIFT_MORNING)
                .startTime(pastTime)
                .endTime(pastTime.plusHours(8))
                .status(ShiftStatus.SCHEDULED)
                .build();

        when(shiftRepository.findById(shiftId)).thenReturn(Optional.of(shift));
        when(userRepository.findByEmail(guardUser.getEmail())).thenReturn(Optional.of(guardUser));
        when(shiftRepository.findByGuardIdAndShiftDateAndStartTimeLessThanOrderByStartTimeAsc(any(), any(), any()))
                .thenReturn(List.of());

        IllegalStateException ex = assertThrows(IllegalStateException.class,
                () -> guardScheduleService.checkIn(shiftId, guardUser.getEmail()));
        assertTrue(ex.getMessage().contains("VẮNG MẶT"));
        assertEquals(ShiftStatus.ABSENT, shift.getStatus());
        verify(shiftRepository, times(1)).save(shift);
    }

    @Test
    @DisplayName("Bảo vệ không được nhận ca sau nếu ca trước đó chưa hoàn thành")
    void testCheckIn_Fail_PriorShiftNotCompleted() {
        UUID shiftId = UUID.randomUUID();
        LocalTime nowTime = LocalTime.now();
        GuardShift morningShift = GuardShift.builder()
                .id(UUID.randomUUID())
                .guard(guardUser)
                .shiftDate(LocalDate.now())
                .shiftType(ShiftType.SHIFT_MORNING)
                .startTime(nowTime.minusHours(4))
                .endTime(nowTime.minusHours(1))
                .status(ShiftStatus.CHECKED_IN)
                .build();

        GuardShift afternoonShift = GuardShift.builder()
                .id(shiftId)
                .guard(guardUser)
                .shiftDate(LocalDate.now())
                .shiftType(ShiftType.SHIFT_AFTERNOON)
                .startTime(nowTime)
                .endTime(nowTime.plusHours(8))
                .status(ShiftStatus.SCHEDULED)
                .build();

        when(shiftRepository.findById(shiftId)).thenReturn(Optional.of(afternoonShift));
        when(userRepository.findByEmail(guardUser.getEmail())).thenReturn(Optional.of(guardUser));
        when(shiftRepository.findByGuardIdAndShiftDateAndStartTimeLessThanOrderByStartTimeAsc(any(), any(), any()))
                .thenReturn(List.of(morningShift));

        IllegalStateException ex = assertThrows(IllegalStateException.class,
                () -> guardScheduleService.checkIn(shiftId, guardUser.getEmail()));
        assertTrue(ex.getMessage().contains("Bạn cần hoàn thành ca trực trước"));
    }

    @Test
    @DisplayName("Bảo vệ điểm danh thất bại nếu check-in cho ca của người khác")
    void testCheckIn_Fail_WrongGuard() {
        UUID shiftId = UUID.randomUUID();
        GuardShift shift = GuardShift.builder()
                .id(shiftId)
                .guard(guardUser)
                .build();

        User otherGuard = User.builder()
                .id(UUID.randomUUID())
                .email("other@fpt.edu.vn")
                .build();

        when(shiftRepository.findById(shiftId)).thenReturn(Optional.of(shift));
        when(userRepository.findByEmail("other@fpt.edu.vn")).thenReturn(Optional.of(otherGuard));

        assertThrows(IllegalArgumentException.class,
                () -> guardScheduleService.checkIn(shiftId, "other@fpt.edu.vn"));
    }

    @Test
    @DisplayName("Bảo vệ check-out thành công trong khung giờ [endTime, endTime + 5min]")
    void testCheckOut_Success() {
        UUID shiftId = UUID.randomUUID();
        LocalDateTime now = LocalDateTime.now();
        LocalTime nowTime = now.toLocalTime();
        LocalTime startTime = nowTime.minusHours(8);
        // Trước 08:00, now - 8h vòng sang tối hôm qua → service coi là ca qua đêm (kết thúc = shiftDate + 1),
        // nên ca phải bắt đầu từ hôm qua thì giờ kết thúc mới rơi đúng vào "bây giờ".
        LocalDate shiftDate = startTime.isAfter(nowTime) ? now.toLocalDate().minusDays(1) : now.toLocalDate();
        GuardShift shift = GuardShift.builder()
                .id(shiftId)
                .guard(guardUser)
                .shiftDate(shiftDate)
                .shiftType(ShiftType.SHIFT_MORNING)
                .startTime(startTime)
                .endTime(nowTime)
                .status(ShiftStatus.CHECKED_IN)
                .build();

        when(shiftRepository.findById(shiftId)).thenReturn(Optional.of(shift));
        when(userRepository.findByEmail(guardUser.getEmail())).thenReturn(Optional.of(guardUser));
        when(shiftRepository.save(any())).thenReturn(shift);

        GuardShiftDto result = guardScheduleService.checkOut(shiftId, guardUser.getEmail());

        assertNotNull(result);
        assertEquals(ShiftStatus.COMPLETED, shift.getStatus());
        assertNotNull(shift.getCheckOutAt());
    }

    @Test
    @DisplayName("Bảo vệ check-out thất bại khi chưa đến giờ kết thúc ca")
    void testCheckOut_Fail_TooEarly() {
        UUID shiftId = UUID.randomUUID();
        LocalTime nowTime = LocalTime.now();
        GuardShift shift = GuardShift.builder()
                .id(shiftId)
                .guard(guardUser)
                .shiftDate(LocalDate.now())
                .shiftType(ShiftType.SHIFT_MORNING)
                .startTime(nowTime.minusHours(4))
                .endTime(nowTime.plusHours(4))
                .status(ShiftStatus.CHECKED_IN)
                .build();

        when(shiftRepository.findById(shiftId)).thenReturn(Optional.of(shift));
        when(userRepository.findByEmail(guardUser.getEmail())).thenReturn(Optional.of(guardUser));

        IllegalStateException ex = assertThrows(IllegalStateException.class,
                () -> guardScheduleService.checkOut(shiftId, guardUser.getEmail()));
        assertTrue(ex.getMessage().contains("Chưa đến giờ kết thúc ca trực"));
    }

    @Test
    @DisplayName("Bảo vệ check-out thất bại khi quá 5 phút sau giờ kết thúc ca")
    void testCheckOut_Fail_TooLate() {
        UUID shiftId = UUID.randomUUID();
        LocalDateTime now = LocalDateTime.now();
        LocalDateTime shiftEnd = now.minusMinutes(10);
        LocalDateTime shiftStart = shiftEnd.minusHours(8);
        GuardShift shift = GuardShift.builder()
                .id(shiftId)
                .guard(guardUser)
                .shiftDate(shiftStart.toLocalDate())
                .shiftType(ShiftType.SHIFT_MORNING)
                .startTime(shiftStart.toLocalTime())
                .endTime(shiftEnd.toLocalTime())
                .status(ShiftStatus.CHECKED_IN)
                .build();

        when(shiftRepository.findById(shiftId)).thenReturn(Optional.of(shift));
        when(userRepository.findByEmail(guardUser.getEmail())).thenReturn(Optional.of(guardUser));

        IllegalStateException ex = assertThrows(IllegalStateException.class,
                () -> guardScheduleService.checkOut(shiftId, guardUser.getEmail()));
        assertTrue(ex.getMessage().contains("Đã quá thời gian kết thúc ca cho phép"));
    }

    @Test
    @DisplayName("Xóa hàng loạt lịch ca trực - Thành công xóa các ca SCHEDULED và bảo vệ ca đang thực hiện / có yêu cầu")
    void testBulkClearShifts_Success() {
        LocalDate startDate = LocalDate.of(2026, 9, 21);
        LocalDate endDate = LocalDate.of(2026, 9, 27);

        GuardShift scheduledShift1 = GuardShift.builder()
                .id(UUID.randomUUID())
                .guard(guardUser)
                .shiftDate(startDate)
                .shiftType(ShiftType.SHIFT_MORNING)
                .status(ShiftStatus.SCHEDULED)
                .build();

        GuardShift scheduledShiftWithRequest = GuardShift.builder()
                .id(UUID.randomUUID())
                .guard(guardUser)
                .shiftDate(startDate.plusDays(1))
                .shiftType(ShiftType.SHIFT_AFTERNOON)
                .status(ShiftStatus.SCHEDULED)
                .build();

        GuardShift checkedInShift = GuardShift.builder()
                .id(UUID.randomUUID())
                .guard(guardUser)
                .shiftDate(startDate.plusDays(2))
                .shiftType(ShiftType.SHIFT_NIGHT)
                .status(ShiftStatus.CHECKED_IN)
                .build();

        when(shiftRepository.findShifts(startDate, endDate, null, null, ShiftStatus.SCHEDULED))
                .thenReturn(List.of(scheduledShift1, scheduledShiftWithRequest, checkedInShift));

        BulkClearShiftsRequest request = BulkClearShiftsRequest.builder()
                .startDate(startDate)
                .endDate(endDate)
                .build();

        BulkClearShiftsResponse response = guardScheduleService.bulkClearShifts(request);

        assertNotNull(response);
        assertEquals(2, response.getClearedCount());
        assertNotNull(response.getMessage());
        verify(shiftRepository, times(1)).deleteAll(List.of(scheduledShift1, scheduledShiftWithRequest));
    }

    @Test
    @DisplayName("Tự động sinh ca từ Wizard - Phân bổ công bằng đều 5 ca/tuần cho 12 bảo vệ (tổng 60 ca)")
    void testGenerateShiftsFromWizard_FairLoadBalancing() {
        LocalDate startDate = LocalDate.now(ZoneId.of("Asia/Ho_Chi_Minh")).with(TemporalAdjusters.next(DayOfWeek.MONDAY));
        LocalDate endDate = startDate.plusDays(6);   // Sunday

        List<User> guards = new java.util.ArrayList<>();
        List<UUID> guardIds = new java.util.ArrayList<>();
        for (int i = 0; i < 12; i++) {
            UUID gId = UUID.randomUUID();
            guardIds.add(gId);
            guards.add(User.builder()
                    .id(gId)
                    .fullName("Guard " + i)
                    .email("guard" + i + "@fpt.edu.vn")
                    .role(Role.GUARD)
                    .build());
        }

        when(userRepository.findAllById(guardIds)).thenReturn(guards);
        when(shiftRepository.save(any(GuardShift.class))).thenAnswer(invocation -> invocation.getArgument(0));

        com.fa26se040.icss.dto.guard.WizardGenerateShiftsRequest request = com.fa26se040.icss.dto.guard.WizardGenerateShiftsRequest.builder()
                .startDate(startDate)
                .endDate(endDate)
                .memberGuardIds(guardIds)
                .morningDemand(3)
                .afternoonDemand(4)
                .nightDemand(2)
                .hasSundayCustom(true)
                .sundayMorningDemand(2)
                .sundayAfternoonDemand(2)
                .sundayNightDemand(2)
                .build();

        List<GuardShiftDto> results = guardScheduleService.generateShiftsFromWizard(request);

        // Tổng số ca sinh ra phải đúng bằng 60 (6 ngày x 9 + 1 ngày x 6)
        assertEquals(60, results.size());

        // Đếm số ca của từng bảo vệ
        java.util.Map<UUID, Long> guardShiftCounts = results.stream()
                .collect(Collectors.groupingBy(GuardShiftDto::getGuardId, Collectors.counting()));

        assertEquals(12, guardShiftCounts.size());
        for (UUID gId : guardIds) {
            long count = guardShiftCounts.getOrDefault(gId, 0L);
            assertTrue(count >= 4 && count <= 6, "Bảo vệ " + gId + " phải có khoảng 4-6 ca (thực tế: " + count + ")");
        }

        // Kiểm tra không có ai bị xếp > 1 ca trong cùng 1 ngày
        java.util.Map<String, Long> guardDayCounts = results.stream()
                .collect(Collectors.groupingBy(s -> s.getGuardId() + "_" + s.getShiftDate(), Collectors.counting()));
        for (Long count : guardDayCounts.values()) {
            assertEquals(1L, count.longValue(), "Mỗi bảo vệ chỉ được trực tối đa 1 ca/ngày");
        }
    }

    @Test
    @DisplayName("Tự động sinh ca - Đảm bảo ca Đêm luôn có người trực thay (người nghỉ hôm nay không bị dồn hết vào sáng mai)")
    void testGenerateShiftsFromWizard_NightShiftHasAvailableSubstitutes() {
        LocalDate startDate = LocalDate.now(ZoneId.of("Asia/Ho_Chi_Minh")).with(TemporalAdjusters.next(DayOfWeek.MONDAY));
        LocalDate endDate = startDate.plusDays(6);   // Sunday

        // 15 guards (tương đương Đội 2)
        List<User> guards = new java.util.ArrayList<>();
        List<UUID> guardIds = new java.util.ArrayList<>();
        for (int i = 0; i < 15; i++) {
            UUID gId = UUID.randomUUID();
            guardIds.add(gId);
            guards.add(User.builder()
                    .id(gId)
                    .fullName("Guard " + i)
                    .email("guard" + i + "@fpt.edu.vn")
                    .role(Role.GUARD)
                    .build());
        }

        when(userRepository.findAllById(guardIds)).thenReturn(guards);
        when(shiftRepository.save(any(GuardShift.class))).thenAnswer(invocation -> invocation.getArgument(0));

        com.fa26se040.icss.dto.guard.WizardGenerateShiftsRequest request = com.fa26se040.icss.dto.guard.WizardGenerateShiftsRequest.builder()
                .startDate(startDate)
                .endDate(endDate)
                .memberGuardIds(guardIds)
                .morningDemand(4)
                .afternoonDemand(4)
                .nightDemand(3)
                .hasSundayCustom(true)
                .sundayMorningDemand(2)
                .sundayAfternoonDemand(3)
                .sundayNightDemand(2)
                .build();

        List<GuardShiftDto> results = guardScheduleService.generateShiftsFromWizard(request);
        assertFalse(results.isEmpty());

        // Xét ngày Thứ 3 (Tuesday, 2026-09-29)
        LocalDate tuesday = startDate.plusDays(1);
        LocalDate wednesday = startDate.plusDays(2);

        // Danh sách bảo vệ trực Thứ 3
        java.util.Set<UUID> tuesdayWorkingGuards = results.stream()
                .filter(s -> s.getShiftDate().equals(tuesday))
                .map(GuardShiftDto::getGuardId)
                .collect(Collectors.toSet());

        // Những bảo vệ ĐƯỢC NGHỈ vào Thứ 3:
        List<UUID> tuesdayRestingGuards = guardIds.stream()
                .filter(id -> !tuesdayWorkingGuards.contains(id))
                .collect(Collectors.toList());

        assertFalse(tuesdayRestingGuards.isEmpty(), "Thứ 3 phải có người được nghỉ luân phiên");

        // Trong số những người nghỉ Thứ 3, tìm xem có ai KHÔNG bị xếp ca Sáng vào Thứ 4 (để có thể thế ca Đêm Thứ 3)
        java.util.Set<UUID> wednesdayMorningGuards = results.stream()
                .filter(s -> s.getShiftDate().equals(wednesday) && s.getShiftType() == ShiftType.SHIFT_MORNING)
                .map(GuardShiftDto::getGuardId)
                .collect(Collectors.toSet());

        List<UUID> eligibleSubstitutesForTuesdayNight = tuesdayRestingGuards.stream()
                .filter(id -> !wednesdayMorningGuards.contains(id))
                .collect(Collectors.toList());

        // PHẢI CÓ ÍT NHẤT 1 BẢO VỆ ĐỦ ĐIỀU KIỆN TRỰC THAY CA ĐÊM THỨ 3
        assertTrue(eligibleSubstitutesForTuesdayNight.size() >= 1,
                "Phải có ít nhất 1 người nghỉ Thứ 3 mà sáng Thứ 4 không trực để có thể thế ca Đêm Thứ 3!");
    }

    @Test
    @DisplayName("Checklist 6.1: Khung nhận ca lấy từ SystemConfigService (ví dụ 15 phút) cho checkIn, lỗi và job đánh vắng mặt")
    void testCheckInAndAbsentScanJob_UseConfiguredWindow() {
        when(systemConfigService.getIntWithinBounds(ConfigKey.GUARD_SHIFT_CHECK_IN_WINDOW_MINUTES)).thenReturn(15);

        // 1. Check-in trước 10 phút (> 5 phút mặc định nhưng <= 15 phút cấu hình) -> thành công
        UUID shiftId = UUID.randomUUID();
        LocalDateTime tenMinutesLater = LocalDateTime.now().plusMinutes(10);
        GuardShift earlyAllowedShift = GuardShift.builder()
                .id(shiftId)
                .guard(guardUser)
                .shiftDate(tenMinutesLater.toLocalDate())
                .shiftType(ShiftType.SHIFT_MORNING)
                .startTime(tenMinutesLater.toLocalTime())
                .endTime(tenMinutesLater.plusHours(8).toLocalTime())
                .status(ShiftStatus.SCHEDULED)
                .build();

        when(shiftRepository.findById(shiftId)).thenReturn(Optional.of(earlyAllowedShift));
        when(userRepository.findByEmail(guardUser.getEmail())).thenReturn(Optional.of(guardUser));
        when(shiftRepository.findByGuardIdAndShiftDateAndStartTimeLessThanOrderByStartTimeAsc(any(), any(), any()))
                .thenReturn(List.of());
        when(shiftRepository.save(any())).thenAnswer(inv -> inv.getArgument(0));

        GuardShiftDto checkedIn = guardScheduleService.checkIn(shiftId, guardUser.getEmail());
        assertEquals(ShiftStatus.CHECKED_IN, checkedIn.getStatus());
        verify(auditService).record(
                eq(AuditTargetType.GUARD_SHIFT),
                eq(AuditAction.CHECK_IN),
                eq(shiftId.toString()),
                isNull(),
                eq(guardUser),
                any(GuardShiftAuditSnapshot.class),
                any(GuardShiftAuditSnapshot.class),
                isNull(),
                any(AuditActor.class)
        );

        // 2. Check-in quá sớm (trước 20 phút > 15 phút) -> câu lỗi nêu đúng 15 phút
        UUID tooEarlyId = UUID.randomUUID();
        LocalDateTime twentyMinutesLater = LocalDateTime.now().plusMinutes(20);
        GuardShift tooEarlyShift = GuardShift.builder()
                .id(tooEarlyId)
                .guard(guardUser)
                .shiftDate(twentyMinutesLater.toLocalDate())
                .shiftType(ShiftType.SHIFT_AFTERNOON)
                .startTime(twentyMinutesLater.toLocalTime())
                .endTime(twentyMinutesLater.plusHours(8).toLocalTime())
                .status(ShiftStatus.SCHEDULED)
                .build();
        when(shiftRepository.findById(tooEarlyId)).thenReturn(Optional.of(tooEarlyShift));
        IllegalStateException earlyEx = assertThrows(IllegalStateException.class,
                () -> guardScheduleService.checkIn(tooEarlyId, guardUser.getEmail()));
        assertTrue(earlyEx.getMessage().contains("15 phút"));

        // 3. Check-in quá muộn (sau 20 phút > 15 phút) -> đánh ABSENT, câu lỗi nêu 15 phút và ghi audit MARK_ABSENT
        UUID overdueId = UUID.randomUUID();
        LocalDateTime twentyMinutesAgo = LocalDateTime.now().minusMinutes(20);
        GuardShift overdueShift = GuardShift.builder()
                .id(overdueId)
                .guard(guardUser)
                .shiftDate(twentyMinutesAgo.toLocalDate())
                .shiftType(ShiftType.SHIFT_NIGHT)
                .startTime(twentyMinutesAgo.toLocalTime())
                .endTime(twentyMinutesAgo.plusHours(8).toLocalTime())
                .status(ShiftStatus.SCHEDULED)
                .build();
        when(shiftRepository.findById(overdueId)).thenReturn(Optional.of(overdueShift));
        IllegalStateException lateEx = assertThrows(IllegalStateException.class,
                () -> guardScheduleService.checkIn(overdueId, guardUser.getEmail()));
        assertTrue(lateEx.getMessage().contains("15 phút"));
        assertEquals(ShiftStatus.ABSENT, overdueShift.getStatus());
        verify(auditService).record(
                eq(AuditTargetType.GUARD_SHIFT),
                eq(AuditAction.MARK_ABSENT),
                eq(overdueId.toString()),
                isNull(),
                eq(guardUser),
                any(GuardShiftAuditSnapshot.class),
                any(GuardShiftAuditSnapshot.class),
                contains("15 phút"),
                any(AuditActor.class)
        );

        // 4. markOverdueShiftsAbsent (job nền): ca trễ 10 phút vẫn SCHEDULED, ca trễ 20 phút thành ABSENT + audit SYSTEM của job
        LocalDateTime tenMinutesAgo = LocalDateTime.now().minusMinutes(10);
        GuardShift graceShift = GuardShift.builder()
                .id(UUID.randomUUID())
                .guard(guardUser)
                .shiftDate(tenMinutesAgo.toLocalDate())
                .shiftType(ShiftType.SHIFT_MORNING)
                .startTime(tenMinutesAgo.toLocalTime())
                .endTime(tenMinutesAgo.plusHours(8).toLocalTime())
                .status(ShiftStatus.SCHEDULED)
                .build();
        GuardShift expiredShift = GuardShift.builder()
                .id(UUID.randomUUID())
                .guard(guardUser)
                .shiftDate(twentyMinutesAgo.toLocalDate())
                .shiftType(ShiftType.SHIFT_MORNING)
                .startTime(twentyMinutesAgo.toLocalTime())
                .endTime(twentyMinutesAgo.plusHours(8).toLocalTime())
                .status(ShiftStatus.SCHEDULED)
                .build();
        when(shiftRepository.findByStatusAndShiftDateBetweenOrderByShiftDateAscStartTimeAsc(eq(ShiftStatus.SCHEDULED), any(), any()))
                .thenReturn(List.of(graceShift, expiredShift));

        OffsetDateTime scanNow = LocalDateTime.now().atZone(ZoneId.of("Asia/Ho_Chi_Minh")).toOffsetDateTime();
        assertEquals(1, guardScheduleService.markOverdueShiftsAbsent(scanNow));
        assertEquals(ShiftStatus.SCHEDULED, graceShift.getStatus());
        assertEquals(ShiftStatus.ABSENT, expiredShift.getStatus());
        verify(auditService).record(
                eq(AuditTargetType.GUARD_SHIFT),
                eq(AuditAction.MARK_ABSENT),
                eq(expiredShift.getId().toString()),
                isNull(),
                eq(guardUser),
                any(GuardShiftAuditSnapshot.class),
                any(GuardShiftAuditSnapshot.class),
                anyString(),
                argThat((AuditActor actor) -> actor != null && "SYSTEM".equals(actor.getActorType()) && "GUARD_SHIFT_ABSENT_SCAN_JOB".equals(actor.getActorSource()))
        );
    }

    @Test
    @DisplayName("GET lịch ca (getShifts, getMyShifts) chỉ đọc: ca SCHEDULED quá hạn nhận ca KHÔNG đổi trạng thái, KHÔNG ghi audit MARK_ABSENT")
    void testReadShiftApis_DoNotMarkAbsent() {
        LocalDateTime twentyMinutesAgo = LocalDateTime.now().minusMinutes(20);
        GuardShift overdue = GuardShift.builder()
                .id(UUID.randomUUID())
                .guard(guardUser)
                .shiftDate(twentyMinutesAgo.toLocalDate())
                .shiftType(ShiftType.SHIFT_MORNING)
                .startTime(twentyMinutesAgo.toLocalTime())
                .endTime(twentyMinutesAgo.plusHours(8).toLocalTime())
                .status(ShiftStatus.SCHEDULED)
                .build();
        LocalDate from = LocalDate.now().minusDays(1);
        LocalDate to = LocalDate.now().plusDays(1);

        when(shiftRepository.findShifts(from, to, null, null, null)).thenReturn(List.of(overdue));
        when(userRepository.findByEmail(guardUser.getEmail())).thenReturn(Optional.of(guardUser));
        when(shiftRepository.findByGuardIdAndShiftDateBetweenOrderByShiftDateAscStartTimeAsc(any(), eq(from), eq(to)))
                .thenReturn(List.of(overdue));

        List<GuardShiftDto> all = guardScheduleService.getShifts(from, to, null, null, null);
        List<GuardShiftDto> mine = guardScheduleService.getMyShifts(guardUser.getEmail(), from, to);

        assertEquals(ShiftStatus.SCHEDULED, all.get(0).getStatus());
        assertEquals(ShiftStatus.SCHEDULED, mine.get(0).getStatus());
        assertEquals(ShiftStatus.SCHEDULED, overdue.getStatus());
        verify(shiftRepository, never()).save(any());
        verify(auditService, never()).record(any(), eq(AuditAction.MARK_ABSENT), any(), any(), any(), any(), any(), any(), any(AuditActor.class));
        verifyNoInteractions(auditService);
    }

    @Test
    @DisplayName("Checklist 6.1: Khung kết thúc ca lấy từ SystemConfigService (ví dụ 15 phút) cho checkOut và thông báo lỗi")
    void testCheckOut_UsesConfiguredWindow_AndRecordsAudit() {
        when(systemConfigService.getIntWithinBounds(ConfigKey.GUARD_SHIFT_CHECK_OUT_WINDOW_MINUTES)).thenReturn(15);

        // 1. Check-out sau giờ kết thúc 10 phút (> 5 phút mặc định nhưng <= 15 phút cấu hình) -> thành công
        UUID shiftId = UUID.randomUUID();
        LocalDateTime end10MinAgo = LocalDateTime.now().minusMinutes(10);
        LocalDateTime start8hEarlier = end10MinAgo.minusHours(8);
        GuardShift shift = GuardShift.builder()
                .id(shiftId)
                .guard(guardUser)
                .shiftDate(start8hEarlier.toLocalDate())
                .shiftType(ShiftType.SHIFT_MORNING)
                .startTime(start8hEarlier.toLocalTime())
                .endTime(end10MinAgo.toLocalTime())
                .status(ShiftStatus.CHECKED_IN)
                .build();

        when(shiftRepository.findById(shiftId)).thenReturn(Optional.of(shift));
        when(userRepository.findByEmail(guardUser.getEmail())).thenReturn(Optional.of(guardUser));
        when(shiftRepository.save(any())).thenAnswer(inv -> inv.getArgument(0));

        GuardShiftDto result = guardScheduleService.checkOut(shiftId, guardUser.getEmail());
        assertEquals(ShiftStatus.COMPLETED, result.getStatus());
        verify(auditService).record(
                eq(AuditTargetType.GUARD_SHIFT),
                eq(AuditAction.CHECK_OUT),
                eq(shiftId.toString()),
                isNull(),
                eq(guardUser),
                any(GuardShiftAuditSnapshot.class),
                any(GuardShiftAuditSnapshot.class),
                isNull(),
                any(AuditActor.class)
        );

        // 2. Check-out trước giờ kết thúc -> câu lỗi nêu 15 phút
        UUID earlyOutId = UUID.randomUUID();
        LocalDateTime endIn1h = LocalDateTime.now().plusHours(1);
        LocalDateTime start7hAgo = endIn1h.minusHours(8);
        GuardShift earlyOutShift = GuardShift.builder()
                .id(earlyOutId)
                .guard(guardUser)
                .shiftDate(start7hAgo.toLocalDate())
                .shiftType(ShiftType.SHIFT_MORNING)
                .startTime(start7hAgo.toLocalTime())
                .endTime(endIn1h.toLocalTime())
                .status(ShiftStatus.CHECKED_IN)
                .build();
        when(shiftRepository.findById(earlyOutId)).thenReturn(Optional.of(earlyOutShift));
        IllegalStateException earlyOutEx = assertThrows(IllegalStateException.class,
                () -> guardScheduleService.checkOut(earlyOutId, guardUser.getEmail()));
        assertTrue(earlyOutEx.getMessage().contains("15 phút"));

        // 3. Check-out quá 15 phút (20 phút sau giờ kết thúc) -> câu lỗi nêu 15 phút
        UUID lateOutId = UUID.randomUUID();
        LocalDateTime end20MinAgo = LocalDateTime.now().minusMinutes(20);
        LocalDateTime startLateOut = end20MinAgo.minusHours(8);
        GuardShift lateOutShift = GuardShift.builder()
                .id(lateOutId)
                .guard(guardUser)
                .shiftDate(startLateOut.toLocalDate())
                .shiftType(ShiftType.SHIFT_MORNING)
                .startTime(startLateOut.toLocalTime())
                .endTime(end20MinAgo.toLocalTime())
                .status(ShiftStatus.CHECKED_IN)
                .build();
        when(shiftRepository.findById(lateOutId)).thenReturn(Optional.of(lateOutShift));
        IllegalStateException lateOutEx = assertThrows(IllegalStateException.class,
                () -> guardScheduleService.checkOut(lateOutId, guardUser.getEmail()));
        assertTrue(lateOutEx.getMessage().contains("15 phút"));
    }

    @Test
    @DisplayName("Audit: Tạo, cập nhật, xóa và xóa hàng loạt ca trực đều ghi audit GUARD_SHIFT")
    void testShiftCrudAndBulkClear_RecordAudit() {
        when(auditService.resolveCurrentActor("GUARD_SCHEDULE_SERVICE"))
                .thenReturn(AuditActor.system("GUARD_SCHEDULE_SERVICE"));

        UUID shiftId = UUID.randomUUID();
        LocalDate date = LocalDate.now(ZoneId.of("Asia/Ho_Chi_Minh")).plusDays(1);
        GuardShiftCreateRequest createReq = GuardShiftCreateRequest.builder()
                .guardId(guardUser.getId())
                .shiftDate(date)
                .shiftType(ShiftType.SHIFT_MORNING)
                .startTime(LocalTime.of(6, 0))
                .endTime(LocalTime.of(14, 0))
                .notes("Trực cổng chính")
                .build();

        when(userRepository.findById(guardUser.getId())).thenReturn(Optional.of(guardUser));
        when(shiftRepository.existsByGuardIdAndShiftDateAndStartTime(any(), any(), any())).thenReturn(false);
        when(shiftRepository.save(any(GuardShift.class))).thenAnswer(inv -> {
            GuardShift s = inv.getArgument(0);
            if (s.getId() == null) s.setId(shiftId);
            return s;
        });

        guardScheduleService.createShift(createReq);
        verify(auditService).record(
                eq(AuditTargetType.GUARD_SHIFT),
                eq(AuditAction.CREATE),
                eq(shiftId.toString()),
                isNull(),
                eq(guardUser),
                isNull(),
                any(GuardShiftAuditSnapshot.class),
                eq("Trực cổng chính"),
                any(AuditActor.class)
        );

        GuardShift existing = GuardShift.builder()
                .id(shiftId)
                .guard(guardUser)
                .shiftDate(date)
                .shiftType(ShiftType.SHIFT_MORNING)
                .startTime(LocalTime.of(6, 0))
                .endTime(LocalTime.of(14, 0))
                .status(ShiftStatus.SCHEDULED)
                .notes("Cũ")
                .build();
        when(shiftRepository.findById(shiftId)).thenReturn(Optional.of(existing));

        guardScheduleService.updateShift(shiftId, GuardShiftUpdateRequest.builder()
                .guardId(guardUser.getId())
                .shiftDate(date)
                .shiftType(ShiftType.SHIFT_AFTERNOON)
                .startTime(LocalTime.of(14, 0))
                .endTime(LocalTime.of(22, 0))
                .notes("Mới")
                .build());
        verify(auditService).record(
                eq(AuditTargetType.GUARD_SHIFT),
                eq(AuditAction.UPDATE),
                eq(shiftId.toString()),
                isNull(),
                eq(guardUser),
                any(GuardShiftAuditSnapshot.class),
                any(GuardShiftAuditSnapshot.class),
                eq("Mới"),
                any(AuditActor.class)
        );

        when(shiftRequestRepository.findAll()).thenReturn(List.of());
        guardScheduleService.deleteShift(shiftId);
        verify(auditService).record(
                eq(AuditTargetType.GUARD_SHIFT),
                eq(AuditAction.DELETE),
                eq(shiftId.toString()),
                isNull(),
                eq(guardUser),
                any(GuardShiftAuditSnapshot.class),
                isNull(),
                eq("Xóa ca trực"),
                any(AuditActor.class)
        );
    }

    @Test
    @DisplayName("checkIn không rollback IllegalStateException để giữ trạng thái ABSENT và audit MARK_ABSENT khi quá hạn")
    void testCheckIn_NoRollbackOnIllegalStateException() throws NoSuchMethodException {
        org.springframework.transaction.annotation.Transactional tx = GuardScheduleService.class
                .getMethod("checkIn", UUID.class, String.class)
                .getAnnotation(org.springframework.transaction.annotation.Transactional.class);
        assertNotNull(tx);
        assertTrue(java.util.Arrays.asList(tx.noRollbackFor()).contains(IllegalStateException.class));
    }

    @Test
    @DisplayName("Audit bulkClearShifts cắt targetId tối đa 100 ký tự khi tên tòa quá dài")
    void testBulkClearShifts_TruncatesLongBuildingTargetId() {
        when(auditService.resolveCurrentActor("GUARD_SCHEDULE_SERVICE"))
                .thenReturn(AuditActor.system("GUARD_SCHEDULE_SERVICE"));

        LocalDate startDate = LocalDate.of(2026, 9, 21);
        LocalDate endDate = LocalDate.of(2026, 9, 27);
        String longBuilding = "B".repeat(140);
        GuardShift scheduledShift = GuardShift.builder()
                .id(UUID.randomUUID())
                .guard(guardUser)
                .shiftDate(startDate)
                .shiftType(ShiftType.SHIFT_MORNING)
                .status(ShiftStatus.SCHEDULED)
                .build();
        when(shiftRepository.findShifts(startDate, endDate, null, longBuilding, ShiftStatus.SCHEDULED))
                .thenReturn(List.of(scheduledShift));

        guardScheduleService.bulkClearShifts(BulkClearShiftsRequest.builder()
                .startDate(startDate)
                .endDate(endDate)
                .building(longBuilding)
                .build());

        ArgumentCaptor<String> targetIdCaptor = ArgumentCaptor.forClass(String.class);
        verify(auditService).record(
                eq(AuditTargetType.GUARD_SHIFT),
                eq(AuditAction.DELETE),
                targetIdCaptor.capture(),
                isNull(),
                isNull(),
                isNull(),
                any(GuardShiftBatchAuditSnapshot.class),
                anyString(),
                any(AuditActor.class)
        );
        assertEquals(100, targetIdCaptor.getValue().length());
    }

    @Test
    @DisplayName("completeOverdueCheckedInShifts tự đóng ca ngày quá hạn check-out thành COMPLETED và ghi audit CHECK_OUT")
    void testCompleteOverdueCheckedInShifts_DaytimeOverdueCompletesWithAudit() {
        ZoneOffset vnOffset = ZoneOffset.ofHours(7);
        LocalDate shiftDate = LocalDate.of(2026, 11, 30);
        UUID shiftId = UUID.randomUUID();
        GuardShift overdueShift = GuardShift.builder()
                .id(shiftId)
                .guard(guardUser)
                .shiftDate(shiftDate)
                .shiftType(ShiftType.SHIFT_MORNING)
                .startTime(LocalTime.of(6, 0))
                .endTime(LocalTime.of(14, 0))
                .status(ShiftStatus.CHECKED_IN)
                .checkInAt(OffsetDateTime.of(shiftDate, LocalTime.of(6, 0), vnOffset))
                .notes("Ghi chú ban đầu")
                .build();

        OffsetDateTime now = OffsetDateTime.of(shiftDate, LocalTime.of(14, 6), vnOffset);
        when(shiftRepository.findByStatusAndShiftDateLessThanEqual(ShiftStatus.CHECKED_IN, shiftDate))
                .thenReturn(List.of(overdueShift));
        when(shiftRepository.save(any(GuardShift.class))).thenAnswer(inv -> inv.getArgument(0));

        int completed = guardScheduleService.completeOverdueCheckedInShifts(now);

        assertEquals(1, completed);
        assertEquals(ShiftStatus.COMPLETED, overdueShift.getStatus());
        assertEquals(OffsetDateTime.of(shiftDate, LocalTime.of(14, 0), vnOffset), overdueShift.getCheckOutAt());
        assertEquals("Ghi chú ban đầu | [Hệ thống tự đóng ca do quá hạn check-out]", overdueShift.getNotes());
        verify(shiftRepository).save(overdueShift);
        verify(auditService).record(
                eq(AuditTargetType.GUARD_SHIFT),
                eq(AuditAction.CHECK_OUT),
                eq(shiftId.toString()),
                isNull(),
                eq(guardUser),
                any(GuardShiftAuditSnapshot.class),
                any(GuardShiftAuditSnapshot.class),
                eq("Job tự động đóng ca do quá giờ check-out"),
                any(AuditActor.class)
        );
    }

    @Test
    @DisplayName("completeOverdueCheckedInShifts xử lý ca đêm qua ngày mới và bỏ qua ca còn trong cửa sổ check-out")
    void testCompleteOverdueCheckedInShifts_OvernightAndWithinWindow() {
        ZoneOffset vnOffset = ZoneOffset.ofHours(7);
        LocalDate shiftDate = LocalDate.of(2026, 11, 30);
        LocalDate nextDay = shiftDate.plusDays(1);

        GuardShift overnightShift = GuardShift.builder()
                .id(UUID.randomUUID())
                .guard(guardUser)
                .shiftDate(shiftDate)
                .shiftType(ShiftType.SHIFT_NIGHT)
                .startTime(LocalTime.of(22, 0))
                .endTime(LocalTime.of(6, 0))
                .status(ShiftStatus.CHECKED_IN)
                .checkInAt(OffsetDateTime.of(shiftDate, LocalTime.of(22, 0), vnOffset))
                .build();

        // Still within [06:00, 06:05] check-out window -> must stay CHECKED_IN
        OffsetDateTime withinWindow = OffsetDateTime.of(nextDay, LocalTime.of(6, 5), vnOffset);
        when(shiftRepository.findByStatusAndShiftDateLessThanEqual(ShiftStatus.CHECKED_IN, nextDay))
                .thenReturn(List.of(overnightShift));

        assertEquals(0, guardScheduleService.completeOverdueCheckedInShifts(withinWindow));
        assertEquals(ShiftStatus.CHECKED_IN, overnightShift.getStatus());
        assertNull(overnightShift.getCheckOutAt());
        verify(shiftRepository, never()).save(any());

        // Past 06:05 -> transitions to COMPLETED with checkOutAt = 06:00 next day
        OffsetDateTime pastWindow = OffsetDateTime.of(nextDay, LocalTime.of(6, 6), vnOffset);
        when(shiftRepository.save(any(GuardShift.class))).thenAnswer(inv -> inv.getArgument(0));

        assertEquals(1, guardScheduleService.completeOverdueCheckedInShifts(pastWindow));
        assertEquals(ShiftStatus.COMPLETED, overnightShift.getStatus());
        assertEquals(OffsetDateTime.of(nextDay, LocalTime.of(6, 0), vnOffset), overnightShift.getCheckOutAt());
        assertEquals("[Hệ thống tự đóng ca do quá hạn check-out]", overnightShift.getNotes());
        verify(shiftRepository).save(overnightShift);
    }

    @Test
    @DisplayName("createShift từ chối khi ngày trực ở trong quá khứ hoặc đã qua giờ bắt đầu ca")
    void testCreateShift_PastDateOrPastStartTime_Throws() {
        LocalDateTime nowVn = LocalDateTime.now(ZoneId.of("Asia/Ho_Chi_Minh"));
        when(userRepository.findById(guardUser.getId())).thenReturn(Optional.of(guardUser));

        GuardShiftCreateRequest pastDateReq = GuardShiftCreateRequest.builder()
                .guardId(guardUser.getId())
                .shiftDate(nowVn.toLocalDate().minusDays(1))
                .shiftType(ShiftType.SHIFT_NIGHT)
                .startTime(LocalTime.of(22, 0))
                .endTime(LocalTime.of(6, 0))
                .build();

        IllegalArgumentException pastDateEx = assertThrows(IllegalArgumentException.class,
                () -> guardScheduleService.createShift(pastDateReq));
        assertTrue(pastDateEx.getMessage().contains("đã qua"));

        LocalDateTime tenMinutesAgo = nowVn.minusMinutes(10);
        GuardShiftCreateRequest pastTimeReq = GuardShiftCreateRequest.builder()
                .guardId(guardUser.getId())
                .shiftDate(tenMinutesAgo.toLocalDate())
                .shiftType(ShiftType.SHIFT_MORNING)
                .startTime(tenMinutesAgo.toLocalTime())
                .endTime(tenMinutesAgo.plusHours(8).toLocalTime())
                .build();

        IllegalArgumentException pastTimeEx = assertThrows(IllegalArgumentException.class,
                () -> guardScheduleService.createShift(pastTimeReq));
        assertTrue(pastTimeEx.getMessage().contains("đã qua"));
        verify(shiftRepository, never()).save(any());
    }

    @Test
    @DisplayName("generateShiftsFromWizard từ chối khi ngày bắt đầu trong quá khứ hoặc mọi ca đều đã qua giờ")
    void testGenerateShiftsFromWizard_PastDateOrAllSlotsPast_Throws() {
        LocalDateTime nowVn = LocalDateTime.now(ZoneId.of("Asia/Ho_Chi_Minh"));
        LocalDate today = nowVn.toLocalDate();

        com.fa26se040.icss.dto.guard.WizardGenerateShiftsRequest pastStartReq =
                com.fa26se040.icss.dto.guard.WizardGenerateShiftsRequest.builder()
                        .startDate(today.minusDays(1))
                        .endDate(today.plusDays(2))
                        .memberGuardIds(List.of(guardUser.getId()))
                        .morningDemand(2)
                        .afternoonDemand(2)
                        .nightDemand(2)
                        .build();

        IllegalArgumentException pastStartEx = assertThrows(IllegalArgumentException.class,
                () -> guardScheduleService.generateShiftsFromWizard(pastStartReq));
        assertTrue(pastStartEx.getMessage().contains("quá khứ"));

        // Nếu hiện tại đã qua 06:00 (ca sáng hôm nay), chọn chỉ hôm nay với mình nhu cầu ca sáng -> phải từ chối
        if (!nowVn.toLocalTime().isBefore(LocalTime.of(6, 0))) {
            when(userRepository.findAllById(List.of(guardUser.getId()))).thenReturn(List.of(guardUser));
            com.fa26se040.icss.dto.guard.WizardGenerateShiftsRequest allPastReq =
                    com.fa26se040.icss.dto.guard.WizardGenerateShiftsRequest.builder()
                            .startDate(today)
                            .endDate(today)
                            .memberGuardIds(List.of(guardUser.getId()))
                            .morningDemand(2)
                            .afternoonDemand(0)
                            .nightDemand(0)
                            .build();

            IllegalArgumentException allPastEx = assertThrows(IllegalArgumentException.class,
                    () -> guardScheduleService.generateShiftsFromWizard(allPastReq));
            assertTrue(allPastEx.getMessage().contains("đã qua giờ bắt đầu"));
        }
        verify(shiftRepository, never()).deleteAll(any());
        verify(shiftRepository, never()).save(any());
    }

    @Test
    @DisplayName("generateShiftsFromWizard bắt đầu từ hôm nay bỏ qua các ca hôm nay đã qua giờ bắt đầu")
    void testGenerateShiftsFromWizard_StartingToday_SkipsPastSlotsOnToday() {
        LocalDateTime nowVn = LocalDateTime.now(ZoneId.of("Asia/Ho_Chi_Minh"));
        LocalDate today = nowVn.toLocalDate();
        LocalDate tomorrow = today.plusDays(1);

        List<User> guards = new java.util.ArrayList<>();
        List<UUID> guardIds = new java.util.ArrayList<>();
        for (int i = 0; i < 6; i++) {
            UUID gId = UUID.randomUUID();
            guardIds.add(gId);
            guards.add(User.builder()
                    .id(gId)
                    .fullName("Guard " + i)
                    .email("guard" + i + "@fpt.edu.vn")
                    .role(Role.GUARD)
                    .build());
        }

        when(userRepository.findAllById(guardIds)).thenReturn(guards);
        when(shiftRepository.save(any(GuardShift.class))).thenAnswer(inv -> inv.getArgument(0));

        com.fa26se040.icss.dto.guard.WizardGenerateShiftsRequest request =
                com.fa26se040.icss.dto.guard.WizardGenerateShiftsRequest.builder()
                        .startDate(today)
                        .endDate(tomorrow)
                        .memberGuardIds(guardIds)
                        .morningDemand(2)
                        .afternoonDemand(2)
                        .nightDemand(2)
                        .hasSundayCustom(false)
                        .build();

        List<GuardShiftDto> created = guardScheduleService.generateShiftsFromWizard(request);
        assertFalse(created.isEmpty());
        for (GuardShiftDto dto : created) {
            assertTrue(LocalDateTime.of(dto.getShiftDate(), dto.getStartTime()).isAfter(nowVn),
                    "Không được sinh ca có giờ bắt đầu <= hiện tại: " + dto.getShiftDate() + " " + dto.getStartTime());
        }
    }
}
