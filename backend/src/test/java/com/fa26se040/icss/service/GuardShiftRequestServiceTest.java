package com.fa26se040.icss.service;

import com.fa26se040.icss.dto.accesscontrol.snapshot.GuardShiftAuditSnapshot;
import com.fa26se040.icss.dto.accesscontrol.snapshot.GuardShiftRequestAuditSnapshot;
import com.fa26se040.icss.dto.audit.AuditActor;
import com.fa26se040.icss.dto.guard.GuardShiftRequestCreateDto;
import com.fa26se040.icss.dto.guard.GuardShiftRequestResponseDto;
import com.fa26se040.icss.dto.guard.GuardShiftRequestReviewDto;
import com.fa26se040.icss.entity.GuardShift;
import com.fa26se040.icss.entity.GuardShiftRequest;
import com.fa26se040.icss.entity.GuardTeam;
import com.fa26se040.icss.entity.Notification;
import com.fa26se040.icss.entity.User;
import com.fa26se040.icss.enums.AuditAction;
import com.fa26se040.icss.enums.AuditTargetType;
import com.fa26se040.icss.enums.GuardShiftRequestStatus;
import com.fa26se040.icss.enums.GuardShiftRequestType;
import com.fa26se040.icss.enums.Role;
import com.fa26se040.icss.enums.ShiftStatus;
import com.fa26se040.icss.enums.ShiftType;
import com.fa26se040.icss.exception.ConcurrentReviewException;
import com.fa26se040.icss.repository.GuardShiftRepository;
import com.fa26se040.icss.repository.GuardShiftRequestRepository;
import com.fa26se040.icss.repository.NotificationRepository;
import com.fa26se040.icss.repository.UserRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.time.DayOfWeek;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.temporal.TemporalAdjusters;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class GuardShiftRequestServiceTest {

    @Mock
    private GuardShiftRequestRepository requestRepository;

    @Mock
    private GuardShiftRepository shiftRepository;

    @Mock
    private UserRepository userRepository;

    @Mock
    private NotificationRepository notificationRepository;

    @Mock
    private AuditService auditService;

    @InjectMocks
    private GuardShiftRequestService requestService;

    private User requester;
    private User substitute;
    private User reviewer;
    private GuardShift shift;
    private GuardShift targetShift;
    private GuardTeam team;
    /** Thứ 2 của tuần sau: mọi ca của test nằm trong cùng một tuần, ở tương lai, không phụ thuộc ngày chạy. */
    private LocalDate monday;

    @BeforeEach
    void setUp() {
        requester = User.builder()
                .id(UUID.randomUUID())
                .fullName("Bảo vệ A")
                .userCode("BV-01")
                .email("bva@icss.com")
                .role(Role.GUARD)
                .build();
        substitute = User.builder()
                .id(UUID.randomUUID())
                .fullName("Bảo vệ B")
                .userCode("BV-02")
                .email("bvb@icss.com")
                .role(Role.GUARD)
                .build();
        reviewer = User.builder()
                .id(UUID.randomUUID())
                .fullName("Quản lý")
                .userCode("FM-01")
                .email("fm@icss.com")
                .role(Role.FACILITY_MANAGER)
                .build();

        team = GuardTeam.builder().id(UUID.randomUUID()).teamName("Đội A1").build();
        requester.setTeam(team);
        substitute.setTeam(team);

        monday = LocalDate.now().with(TemporalAdjusters.next(DayOfWeek.MONDAY));
        LocalDate futureDate = monday;
        shift = GuardShift.builder()
                .id(UUID.randomUUID())
                .guard(requester)
                .shiftDate(futureDate)
                .shiftType(ShiftType.SHIFT_MORNING)
                .startTime(LocalTime.of(6, 0))
                .endTime(LocalTime.of(14, 0))
                .status(ShiftStatus.SCHEDULED)
                .build();

        targetShift = GuardShift.builder()
                .id(UUID.randomUUID())
                .guard(substitute)
                .shiftDate(futureDate.plusDays(1))
                .shiftType(ShiftType.SHIFT_AFTERNOON)
                .startTime(LocalTime.of(14, 0))
                .endTime(LocalTime.of(22, 0))
                .status(ShiftStatus.SCHEDULED)
                .build();
    }

    @Test
    @DisplayName("Audit: Tạo, phê duyệt (SWAP_SHIFT) và từ chối đơn đều ghi audit GUARD_SHIFT_REQUEST & GUARD_SHIFT")
    void createApproveSwapAndReject_RecordAudit() {
        UUID reqId = UUID.randomUUID();
        when(userRepository.findByEmail(requester.getEmail())).thenReturn(Optional.of(requester));
        when(shiftRepository.findById(shift.getId())).thenReturn(Optional.of(shift));
        when(shiftRepository.findById(targetShift.getId())).thenReturn(Optional.of(targetShift));
        when(requestRepository.save(any(GuardShiftRequest.class))).thenAnswer(inv -> {
            GuardShiftRequest r = inv.getArgument(0);
            if (r.getId() == null) r.setId(reqId);
            return r;
        });

        GuardShiftRequestCreateDto createDto = GuardShiftRequestCreateDto.builder()
                .shiftId(shift.getId())
                .requestType(GuardShiftRequestType.SWAP_SHIFT)
                .targetShiftId(targetShift.getId())
                .reason("Đổi ca bận việc gia đình")
                .build();

        GuardShiftRequestResponseDto created = requestService.createRequest(createDto, requester.getEmail());
        assertEquals(GuardShiftRequestStatus.PENDING, created.getStatus());
        verify(auditService).record(
                eq(AuditTargetType.GUARD_SHIFT_REQUEST),
                eq(AuditAction.CREATE),
                eq(reqId.toString()),
                isNull(),
                eq(requester),
                isNull(),
                any(GuardShiftRequestAuditSnapshot.class),
                eq("Đổi ca bận việc gia đình"),
                argThat((AuditActor a) -> a != null && "USER".equals(a.getActorType()) && requester.equals(a.getUser()))
        );

        // APPROVE SWAP_SHIFT
        GuardShiftRequest pendingReq = GuardShiftRequest.builder()
                .id(reqId)
                .requester(requester)
                .shift(shift)
                .requestType(GuardShiftRequestType.SWAP_SHIFT)
                .substituteGuard(substitute)
                .targetShift(targetShift)
                .reason("Đổi ca bận việc gia đình")
                .status(GuardShiftRequestStatus.PENDING)
                .build();
        when(userRepository.findByEmail(reviewer.getEmail())).thenReturn(Optional.of(reviewer));
        when(requestRepository.findById(reqId)).thenReturn(Optional.of(pendingReq));
        when(shiftRepository.save(any(GuardShift.class))).thenAnswer(inv -> inv.getArgument(0));

        GuardShiftRequestReviewDto approveDto = new GuardShiftRequestReviewDto();
        approveDto.setReviewNotes("Đồng ý đổi ca");
        GuardShiftRequestResponseDto approved = requestService.approveRequest(reqId, approveDto, reviewer.getEmail());
        assertEquals(GuardShiftRequestStatus.APPROVED, approved.getStatus());

        verify(auditService, times(2)).record(
                eq(AuditTargetType.GUARD_SHIFT),
                eq(AuditAction.UPDATE),
                anyString(),
                isNull(),
                any(User.class),
                any(GuardShiftAuditSnapshot.class),
                any(GuardShiftAuditSnapshot.class),
                eq("Chấp thuận đổi ca trực"),
                argThat((AuditActor a) -> a != null && "USER".equals(a.getActorType()) && reviewer.equals(a.getUser()))
        );
        verify(auditService).record(
                eq(AuditTargetType.GUARD_SHIFT_REQUEST),
                eq(AuditAction.APPROVE),
                eq(reqId.toString()),
                isNull(),
                eq(requester),
                any(GuardShiftRequestAuditSnapshot.class),
                argThat((GuardShiftRequestAuditSnapshot snap) -> snap != null && snap.status() == GuardShiftRequestStatus.APPROVED),
                eq("Đồng ý đổi ca"),
                argThat((AuditActor a) -> a != null && "USER".equals(a.getActorType()) && reviewer.equals(a.getUser()))
        );

        // REJECT another request
        UUID req2Id = UUID.randomUUID();
        GuardShiftRequest pendingReq2 = GuardShiftRequest.builder()
                .id(req2Id)
                .requester(requester)
                .shift(shift)
                .requestType(GuardShiftRequestType.LEAVE_REQUEST)
                .reason("Xin nghỉ phép")
                .status(GuardShiftRequestStatus.PENDING)
                .build();
        when(requestRepository.findById(req2Id)).thenReturn(Optional.of(pendingReq2));

        GuardShiftRequestReviewDto rejectDto = new GuardShiftRequestReviewDto();
        rejectDto.setReviewNotes("Thiếu nhân sự");
        GuardShiftRequestResponseDto rejected = requestService.rejectRequest(req2Id, rejectDto, reviewer.getEmail());
        assertEquals(GuardShiftRequestStatus.REJECTED, rejected.getStatus());
        verify(auditService).record(
                eq(AuditTargetType.GUARD_SHIFT_REQUEST),
                eq(AuditAction.REJECT),
                eq(req2Id.toString()),
                isNull(),
                eq(requester),
                any(GuardShiftRequestAuditSnapshot.class),
                argThat((GuardShiftRequestAuditSnapshot snap) -> snap != null && snap.status() == GuardShiftRequestStatus.REJECTED),
                eq("Thiếu nhân sự"),
                argThat((AuditActor a) -> a != null && "USER".equals(a.getActorType()) && reviewer.equals(a.getUser()))
        );
    }

    // ===== Phần 6: luật đổi ca dùng chung, chặn đơn chờ trùng, kiểm lại khi duyệt =====

    private User guardOf(String code, GuardTeam guardTeam) {
        return User.builder().id(UUID.randomUUID()).fullName("Bảo vệ " + code).userCode(code)
                .email(code.toLowerCase() + "@icss.com").role(Role.GUARD).team(guardTeam).build();
    }

    private static GuardShift shiftOf(User guard, LocalDate date, ShiftType type, ShiftStatus status) {
        LocalTime start = switch (type) {
            case SHIFT_MORNING -> LocalTime.of(6, 0);
            case SHIFT_AFTERNOON -> LocalTime.of(14, 0);
            case SHIFT_NIGHT -> LocalTime.of(22, 0);
        };
        return GuardShift.builder().id(UUID.randomUUID()).guard(guard).shiftDate(date).shiftType(type)
                .startTime(start).endTime(start.plusHours(8)).status(status).build();
    }

    /** findByGuardIdAndShiftDateAndStatusNot đọc từ danh sách ca trong bộ nhớ, như DB. */
    private void givenAllShifts(List<GuardShift> all) {
        lenient().when(shiftRepository.findByGuardIdAndShiftDateAndStatusNot(any(), any(), any())).thenAnswer(inv -> {
            UUID guardId = inv.getArgument(0);
            LocalDate date = inv.getArgument(1);
            ShiftStatus excluded = inv.getArgument(2);
            return all.stream()
                    .filter(s -> s.getGuard().getId().equals(guardId) && s.getShiftDate().equals(date) && s.getStatus() != excluded)
                    .toList();
        });
    }

    private GuardShiftRequestCreateDto swapDto(GuardShift sa, GuardShift sb) {
        return GuardShiftRequestCreateDto.builder().shiftId(sa.getId()).requestType(GuardShiftRequestType.SWAP_SHIFT)
                .targetShiftId(sb.getId()).reason("Đổi ca").build();
    }

    private void givenCreate(GuardShift sa, GuardShift sb) {
        when(userRepository.findByEmail(sa.getGuard().getEmail())).thenReturn(Optional.of(sa.getGuard()));
        when(shiftRepository.findById(sa.getId())).thenReturn(Optional.of(sa));
        lenient().when(shiftRepository.findById(sb.getId())).thenReturn(Optional.of(sb));
    }

    private GuardShiftRequest pendingSwap(GuardShift sa, GuardShift sb, User substituteGuard) {
        return GuardShiftRequest.builder().id(UUID.randomUUID()).requester(sa.getGuard()).shift(sa)
                .requestType(GuardShiftRequestType.SWAP_SHIFT).substituteGuard(substituteGuard).targetShift(sb)
                .reason("Đổi ca").status(GuardShiftRequestStatus.PENDING).build();
    }

    @Test
    @DisplayName("Duyệt SWAP sau khi Sb đã bị FM chuyển cho người khác -> 409, không ca nào đổi chủ, đơn giữ PENDING")
    void approveSwap_targetTransferredToOther_conflict() {
        User other = guardOf("BV-03", team);
        GuardShiftRequest req = pendingSwap(shift, targetShift, substitute);
        targetShift.setGuard(other);
        when(userRepository.findByEmail(reviewer.getEmail())).thenReturn(Optional.of(reviewer));
        when(requestRepository.findById(req.getId())).thenReturn(Optional.of(req));

        ConcurrentReviewException ex = assertThrows(ConcurrentReviewException.class,
                () -> requestService.approveRequest(req.getId(), null, reviewer.getEmail()));

        assertTrue(ex.getMessage().contains("chuyển cho người khác"), ex.getMessage());
        assertSame(requester, shift.getGuard());
        assertSame(other, targetShift.getGuard());
        assertEquals(GuardShiftRequestStatus.PENDING, req.getStatus());
        verify(shiftRepository, never()).save(any());
        verify(requestRepository, never()).save(any());
    }

    @Test
    @DisplayName("Hai đơn PENDING cùng nhắm Sb -> đơn thứ hai bị từ chối khi tạo")
    void createSwap_targetAlreadyInPendingRequest_rejected() {
        givenCreate(shift, targetShift);
        when(requestRepository.existsPendingRequestInvolvingShifts(List.of(shift.getId()))).thenReturn(false);
        when(requestRepository.existsPendingRequestInvolvingShifts(List.of(targetShift.getId()))).thenReturn(true);

        IllegalStateException ex = assertThrows(IllegalStateException.class,
                () -> requestService.createRequest(swapDto(shift, targetShift), requester.getEmail()));

        assertTrue(ex.getMessage().contains("Ca trực đối ứng đang nằm trong một đơn khác"), ex.getMessage());
        verify(requestRepository, never()).save(any());
    }

    @Test
    @DisplayName("Ca cần đổi đang là ca đối ứng của một đơn PENDING khác -> không tạo được đơn mới")
    void createRequest_ownShiftInvolvedInPendingRequest_rejected() {
        when(userRepository.findByEmail(requester.getEmail())).thenReturn(Optional.of(requester));
        when(shiftRepository.findById(shift.getId())).thenReturn(Optional.of(shift));
        when(requestRepository.existsPendingRequestInvolvingShifts(List.of(shift.getId()))).thenReturn(true);
        GuardShiftRequestCreateDto leave = GuardShiftRequestCreateDto.builder().shiftId(shift.getId())
                .requestType(GuardShiftRequestType.LEAVE_REQUEST).reason("Nghỉ ốm").build();

        IllegalStateException ex = assertThrows(IllegalStateException.class,
                () -> requestService.createRequest(leave, requester.getEmail()));

        assertTrue(ex.getMessage().contains("đã có một đơn đang chờ phê duyệt"), ex.getMessage());
        verify(requestRepository, never()).save(any());
    }

    @Test
    @DisplayName("Tạo SWAP lấy ca sáng ngay sau ca đêm của chính mình -> lỗi")
    void createSwap_morningRightAfterOwnNight_rejected() {
        GuardShift sa = shiftOf(requester, monday.plusDays(1), ShiftType.SHIFT_AFTERNOON, ShiftStatus.SCHEDULED);
        GuardShift ownNight = shiftOf(requester, monday.plusDays(2), ShiftType.SHIFT_NIGHT, ShiftStatus.SCHEDULED);
        GuardShift sb = shiftOf(substitute, monday.plusDays(3), ShiftType.SHIFT_MORNING, ShiftStatus.SCHEDULED);
        givenAllShifts(List.of(sa, ownNight, sb));
        givenCreate(sa, sb);

        IllegalStateException ex = assertThrows(IllegalStateException.class,
                () -> requestService.createRequest(swapDto(sa, sb), requester.getEmail()));

        assertTrue(ex.getMessage().contains("vừa trực ca đêm hôm trước"), ex.getMessage());
        verify(requestRepository, never()).save(any());
    }

    @Test
    @DisplayName("Tạo SWAP với ca tuần khác -> lỗi")
    void createSwap_otherWeek_rejected() {
        GuardShift sb = shiftOf(substitute, monday.plusDays(7), ShiftType.SHIFT_AFTERNOON, ShiftStatus.SCHEDULED);
        givenCreate(shift, sb);

        IllegalStateException ex = assertThrows(IllegalStateException.class,
                () -> requestService.createRequest(swapDto(shift, sb), requester.getEmail()));

        assertTrue(ex.getMessage().contains("cùng tuần"), ex.getMessage());
        verify(requestRepository, never()).save(any());
    }

    @Test
    @DisplayName("Tạo SWAP với bảo vệ đội khác -> lỗi; bảo vệ chưa phân đội -> được")
    void createSwap_otherTeam_rejected_unassigned_allowed() {
        User otherTeamGuard = guardOf("BV-09", GuardTeam.builder().id(UUID.randomUUID()).teamName("Đội B1").build());
        GuardShift sbOtherTeam = shiftOf(otherTeamGuard, monday.plusDays(1), ShiftType.SHIFT_AFTERNOON, ShiftStatus.SCHEDULED);
        givenCreate(shift, sbOtherTeam);

        IllegalStateException ex = assertThrows(IllegalStateException.class,
                () -> requestService.createRequest(swapDto(shift, sbOtherTeam), requester.getEmail()));
        assertTrue(ex.getMessage().contains("cùng đội"), ex.getMessage());

        User unassigned = guardOf("BV-10", null);
        GuardShift sbUnassigned = shiftOf(unassigned, monday.plusDays(1), ShiftType.SHIFT_AFTERNOON, ShiftStatus.SCHEDULED);
        when(shiftRepository.findById(sbUnassigned.getId())).thenReturn(Optional.of(sbUnassigned));
        when(requestRepository.save(any(GuardShiftRequest.class))).thenAnswer(inv -> inv.getArgument(0));

        assertEquals(GuardShiftRequestStatus.PENDING,
                requestService.createRequest(swapDto(shift, sbUnassigned), requester.getEmail()).getStatus());
    }

    @Test
    @DisplayName("Duyệt SWAP khi targetShift = null -> 409, không chuyển một chiều")
    void approveSwap_targetShiftDeleted_conflictNoOneWayTransfer() {
        GuardShiftRequest req = pendingSwap(shift, null, substitute);
        when(userRepository.findByEmail(reviewer.getEmail())).thenReturn(Optional.of(reviewer));
        when(requestRepository.findById(req.getId())).thenReturn(Optional.of(req));

        ConcurrentReviewException ex = assertThrows(ConcurrentReviewException.class,
                () -> requestService.approveRequest(req.getId(), null, reviewer.getEmail()));

        assertEquals("Ca trực đã bị xoá, vui lòng từ chối đơn", ex.getMessage());
        assertSame(requester, shift.getGuard());
        verify(shiftRepository, never()).save(any());
    }

    @Test
    @DisplayName("Reject đơn có shift = null -> thành công, thông báo lấy loại ca và ngày ca từ snapshot")
    void reject_shiftDeleted_usesSnapshot() {
        GuardShiftRequest req = GuardShiftRequest.builder().id(UUID.randomUUID()).requester(requester).shift(null)
                .requestType(GuardShiftRequestType.LEAVE_REQUEST).reason("Nghỉ ốm")
                .shiftDateSnapshot(LocalDate.of(2026, 12, 7)).shiftTypeSnapshot("SHIFT_MORNING")
                .startTimeSnapshot(LocalTime.of(6, 0)).endTimeSnapshot(LocalTime.of(14, 0))
                .status(GuardShiftRequestStatus.PENDING).build();
        when(userRepository.findByEmail(reviewer.getEmail())).thenReturn(Optional.of(reviewer));
        when(requestRepository.findById(req.getId())).thenReturn(Optional.of(req));

        GuardShiftRequestResponseDto rejected = requestService.rejectRequest(req.getId(), null, reviewer.getEmail());

        assertEquals(GuardShiftRequestStatus.REJECTED, rejected.getStatus());
        verify(notificationRepository).save(argThat((Notification n) ->
                n.getMessage().contains("Ca Sáng (06:00 - 14:00)") && n.getMessage().contains("07/12/2026")));
    }

    @Test
    @DisplayName("Duyệt LEAVE với người trực thay bị khoá -> 409, ca giữ nguyên")
    void approveLeave_lockedSubstitute_conflict() {
        User locked = guardOf("BV-11", team);
        locked.setIsActive(false);
        GuardShiftRequest req = GuardShiftRequest.builder().id(UUID.randomUUID()).requester(requester).shift(shift)
                .requestType(GuardShiftRequestType.LEAVE_REQUEST).reason("Nghỉ ốm")
                .status(GuardShiftRequestStatus.PENDING).build();
        when(userRepository.findByEmail(reviewer.getEmail())).thenReturn(Optional.of(reviewer));
        when(requestRepository.findById(req.getId())).thenReturn(Optional.of(req));
        when(userRepository.findById(locked.getId())).thenReturn(Optional.of(locked));
        GuardShiftRequestReviewDto review = new GuardShiftRequestReviewDto();
        review.setSubstituteGuardId(locked.getId());

        ConcurrentReviewException ex = assertThrows(ConcurrentReviewException.class,
                () -> requestService.approveRequest(req.getId(), review, reviewer.getEmail()));

        assertTrue(ex.getMessage().contains("không phải bảo vệ đang hoạt động"), ex.getMessage());
        assertSame(requester, shift.getGuard());
        assertEquals(ShiftStatus.SCHEDULED, shift.getStatus());
        verify(shiftRepository, never()).save(any());
    }

    @Test
    @DisplayName("Duyệt LEAVE khi ca đã bị chuyển cho người khác -> 409")
    void approveLeave_shiftNoLongerRequesters_conflict() {
        GuardShiftRequest req = GuardShiftRequest.builder().id(UUID.randomUUID()).requester(requester).shift(shift)
                .requestType(GuardShiftRequestType.LEAVE_REQUEST).reason("Nghỉ ốm")
                .status(GuardShiftRequestStatus.PENDING).build();
        shift.setGuard(substitute);
        when(userRepository.findByEmail(reviewer.getEmail())).thenReturn(Optional.of(reviewer));
        when(requestRepository.findById(req.getId())).thenReturn(Optional.of(req));

        assertThrows(ConcurrentReviewException.class, () -> requestService.approveRequest(req.getId(), null, reviewer.getEmail()));
        assertEquals(ShiftStatus.SCHEDULED, shift.getStatus());
        verify(shiftRepository, never()).save(any());
    }

    /**
     * getAvailableSwapShifts: cùng một kịch bản chạy được trên code trước và sau khi gom luật (Phần 6), kết quả phải giống
     * nhau. Sa = ca sáng thứ 4 của A (Đội A1). Ứng viên:
     * B1 chiều thứ 4 (cùng ngày, khác loại) -> có; B2 sáng thứ 4 (cùng ngày, cùng loại) -> không;
     * B3 đêm thứ 5, A có ca sáng thứ 6 -> không (nghỉ sau ca đêm); B4 chiều thứ 6 (A đã có ca thứ 6) -> không;
     * B4 chiều thứ 7 -> có; U1 (chưa phân đội) sáng thứ 5 nhưng U1 trực đêm thứ 3 -> không (B nhận ca sáng sau ca đêm);
     * U1 đêm thứ 3 (U1 nhường chính ca đêm đó) -> có; U1 ca thứ 7 đã huỷ -> không.
     */
    @Test
    @DisplayName("getAvailableSwapShifts trước/sau khi gom luật đổi ca -> cùng kết quả cho cùng kịch bản")
    void getAvailableSwapShifts_sameResultAsBeforeRefactor() {
        LocalDate tue = monday.plusDays(1);
        LocalDate wed = monday.plusDays(2);
        LocalDate thu = monday.plusDays(3);
        LocalDate fri = monday.plusDays(4);
        LocalDate sat = monday.plusDays(5);
        User b1 = guardOf("B1", team);
        User b2 = guardOf("B2", team);
        User b3 = guardOf("B3", team);
        User b4 = guardOf("B4", team);
        User u1 = guardOf("U1", null);
        GuardShift sa = shiftOf(requester, wed, ShiftType.SHIFT_MORNING, ShiftStatus.SCHEDULED);
        GuardShift aFriday = shiftOf(requester, fri, ShiftType.SHIFT_MORNING, ShiftStatus.SCHEDULED);
        GuardShift sb1 = shiftOf(b1, wed, ShiftType.SHIFT_AFTERNOON, ShiftStatus.SCHEDULED);
        GuardShift sb2 = shiftOf(b2, wed, ShiftType.SHIFT_MORNING, ShiftStatus.SCHEDULED);
        GuardShift sb3 = shiftOf(b3, thu, ShiftType.SHIFT_NIGHT, ShiftStatus.SCHEDULED);
        GuardShift sb4Fri = shiftOf(b4, fri, ShiftType.SHIFT_AFTERNOON, ShiftStatus.SCHEDULED);
        GuardShift sb4Sat = shiftOf(b4, sat, ShiftType.SHIFT_AFTERNOON, ShiftStatus.SCHEDULED);
        GuardShift u1Tuesday = shiftOf(u1, tue, ShiftType.SHIFT_NIGHT, ShiftStatus.SCHEDULED);
        GuardShift su1Thu = shiftOf(u1, thu, ShiftType.SHIFT_MORNING, ShiftStatus.SCHEDULED);
        GuardShift su1Cancelled = shiftOf(u1, sat, ShiftType.SHIFT_MORNING, ShiftStatus.CANCELLED);
        List<GuardShift> all = new ArrayList<>(List.of(sa, aFriday, sb1, sb2, sb3, sb4Fri, sb4Sat, u1Tuesday, su1Thu, su1Cancelled));
        givenAllShifts(all);

        LocalDate weekStart = monday;
        LocalDate weekEnd = monday.plusDays(6);
        when(shiftRepository.findById(sa.getId())).thenReturn(Optional.of(sa));
        when(userRepository.findByEmail(requester.getEmail())).thenReturn(Optional.of(requester));
        when(userRepository.findByTeamIdAndDeletedAtIsNullAndIsActiveTrue(team.getId()))
                .thenReturn(List.of(requester, b1, b2, b3, b4));
        when(userRepository.findByRoleAndTeamIsNullAndDeletedAtIsNullAndIsActiveTrue(Role.GUARD)).thenReturn(List.of(u1));
        for (User g : List.of(b1, b2, b3, b4, u1)) {
            when(shiftRepository.findByGuardIdAndShiftDateBetweenOrderByShiftDateAscStartTimeAsc(g.getId(), weekStart, weekEnd))
                    .thenReturn(all.stream().filter(s -> s.getGuard() == g).toList());
        }

        List<UUID> offered = requestService.getAvailableSwapShifts(sa.getId(), requester.getEmail()).stream()
                .map(com.fa26se040.icss.dto.guard.AvailableSwapShiftDto::getTargetShiftId)
                .toList();

        assertEquals(List.of(u1Tuesday.getId(), sb1.getId(), sb4Sat.getId()), offered);
    }

    @Test
    @DisplayName("Audit: Duyệt đơn nghỉ phép không có người thay -> hủy ca và ghi audit GUARD_SHIFT / CANCEL")
    void approveLeaveWithoutSubstitute_CancelsShiftAndRecordsAudit() {
        UUID reqId = UUID.randomUUID();
        GuardShiftRequest leaveReq = GuardShiftRequest.builder()
                .id(reqId)
                .requester(requester)
                .shift(shift)
                .requestType(GuardShiftRequestType.LEAVE_REQUEST)
                .reason("Nghỉ ốm")
                .status(GuardShiftRequestStatus.PENDING)
                .build();

        when(userRepository.findByEmail(reviewer.getEmail())).thenReturn(Optional.of(reviewer));
        when(requestRepository.findById(reqId)).thenReturn(Optional.of(leaveReq));
        when(shiftRepository.save(any(GuardShift.class))).thenAnswer(inv -> inv.getArgument(0));
        when(requestRepository.save(any(GuardShiftRequest.class))).thenAnswer(inv -> inv.getArgument(0));

        requestService.approveRequest(reqId, null, reviewer.getEmail());

        assertEquals(ShiftStatus.CANCELLED, shift.getStatus());
        verify(auditService).record(
                eq(AuditTargetType.GUARD_SHIFT),
                eq(AuditAction.CANCEL),
                eq(shift.getId().toString()),
                isNull(),
                eq(requester),
                any(GuardShiftAuditSnapshot.class),
                argThat((GuardShiftAuditSnapshot snap) -> snap != null && snap.status() == ShiftStatus.CANCELLED),
                anyString(),
                any(AuditActor.class)
        );
        verify(auditService).record(
                eq(AuditTargetType.GUARD_SHIFT_REQUEST),
                eq(AuditAction.APPROVE),
                eq(reqId.toString()),
                isNull(),
                eq(requester),
                any(GuardShiftRequestAuditSnapshot.class),
                any(GuardShiftRequestAuditSnapshot.class),
                isNull(),
                any(AuditActor.class)
        );
    }
}
