package com.fa26se040.icss.service;

import com.fa26se040.icss.AbstractIntegrationTest;
import com.fa26se040.icss.dto.guard.GuardShiftRequestCreateDto;
import com.fa26se040.icss.dto.guard.GuardShiftRequestResponseDto;
import com.fa26se040.icss.dto.guard.GuardShiftUpdateRequest;
import com.fa26se040.icss.entity.GuardShift;
import com.fa26se040.icss.entity.GuardTeam;
import com.fa26se040.icss.entity.User;
import com.fa26se040.icss.enums.GuardShiftRequestStatus;
import com.fa26se040.icss.enums.GuardShiftRequestType;
import com.fa26se040.icss.enums.Role;
import com.fa26se040.icss.enums.ShiftStatus;
import com.fa26se040.icss.enums.ShiftType;
import com.fa26se040.icss.repository.GuardShiftRepository;
import com.fa26se040.icss.repository.GuardTeamRepository;
import com.fa26se040.icss.repository.UserRepository;
import com.fa26se040.icss.security.JwtTokenProvider;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import java.nio.charset.StandardCharsets;
import java.time.DayOfWeek;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.temporal.TemporalAdjusters;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;

/**
 * Phần 6 trên DB test thật: chặn đơn chờ trùng ca bằng query (shift_id / target_shift_id) và kiểm lại đơn đổi ca lúc
 * duyệt. Ca nằm ở tuần sau nên luôn "cùng tuần, chưa bắt đầu"; dữ liệu tạo qua service / API của ứng dụng.
 */
class GuardShiftRequestIntegrationTest extends AbstractIntegrationTest {

    @Autowired private GuardShiftRequestService requestService;
    @Autowired private GuardScheduleService scheduleService;
    @Autowired private GuardShiftRepository shiftRepository;
    @Autowired private GuardTeamRepository teamRepository;
    @Autowired private UserRepository userRepository;
    @Autowired private JwtTokenProvider jwtTokenProvider;
    @Autowired private MockMvc mockMvc;
    @Autowired private JdbcTemplate jdbc;

    private String suffix;
    private GuardTeam team;
    private User guardA;
    private User guardB;
    private User guardC;
    private User fm;
    private LocalDate monday;
    private final List<UUID> userIds = new ArrayList<>();

    @BeforeEach
    void setUp() {
        suffix = UUID.randomUUID().toString().substring(0, 8);
        team = teamRepository.save(GuardTeam.builder().teamName("Đội P6 " + suffix).isActive(true).build());
        guardA = saveUser("P6A", Role.GUARD, team);
        guardB = saveUser("P6B", Role.GUARD, team);
        guardC = saveUser("P6C", Role.GUARD, team);
        fm = saveUser("P6FM", Role.FACILITY_MANAGER, null);
        monday = LocalDate.now().with(TemporalAdjusters.next(DayOfWeek.MONDAY));
    }

    @AfterEach
    void cleanUp() {
        for (UUID userId : userIds) {
            jdbc.update("DELETE FROM guard_shift_requests WHERE requester_id = ? OR substitute_guard_id = ? OR reviewed_by = ?",
                    userId, userId, userId);
            jdbc.update("DELETE FROM notifications WHERE recipient_id = ?", userId);
        }
        jdbc.execute("ALTER TABLE audit_logs DISABLE TRIGGER trg_audit_logs_append_only");
        try {
            for (UUID userId : userIds) {
                jdbc.update("DELETE FROM audit_logs WHERE changed_by = ? OR subject_user_id = ?", userId, userId);
            }
        } finally {
            jdbc.execute("ALTER TABLE audit_logs ENABLE TRIGGER trg_audit_logs_append_only");
        }
        for (UUID userId : userIds) {
            jdbc.update("DELETE FROM guard_shifts WHERE guard_id = ?", userId);
        }
        for (UUID userId : userIds) {
            jdbc.update("DELETE FROM users WHERE id = ?", userId);
        }
        teamRepository.deleteById(team.getId());
        userIds.clear();
    }

    private User saveUser(String prefix, Role role, GuardTeam guardTeam) {
        User user = userRepository.save(User.builder()
                .userCode(prefix + "-" + suffix)
                .fullName(prefix + " " + suffix)
                .email(prefix.toLowerCase() + "-" + suffix + "@fpt.edu.vn")
                .role(role)
                .accessLevel(2)
                .isActive(true)
                .team(guardTeam)
                .build());
        userIds.add(user.getId());
        return user;
    }

    private GuardShift shift(User guard, LocalDate date, ShiftType type) {
        LocalTime start = switch (type) {
            case SHIFT_MORNING -> LocalTime.of(6, 0);
            case SHIFT_AFTERNOON -> LocalTime.of(14, 0);
            case SHIFT_NIGHT -> LocalTime.of(22, 0);
        };
        return shiftRepository.save(GuardShift.builder().guard(guard).shiftDate(date).shiftType(type)
                .startTime(start).endTime(start.plusHours(8)).status(ShiftStatus.SCHEDULED).build());
    }

    private static GuardShiftRequestCreateDto swap(GuardShift own, GuardShift target) {
        return GuardShiftRequestCreateDto.builder().shiftId(own.getId()).requestType(GuardShiftRequestType.SWAP_SHIFT)
                .targetShiftId(target.getId()).reason("Đổi ca kiểm thử").build();
    }

    private UUID guardOf(GuardShift s) {
        return jdbc.queryForObject("SELECT guard_id FROM guard_shifts WHERE id = ?", UUID.class, s.getId());
    }

    @Test
    @DisplayName("P6-1. Hai đơn PENDING cùng nhắm ca đối ứng Sb -> đơn thứ hai bị từ chối khi tạo; Sb cũng không xin nghỉ được")
    void secondPendingRequestOnSameTargetShift_rejected() {
        LocalDate wed = monday.plusDays(2);
        GuardShift sa = shift(guardA, wed, ShiftType.SHIFT_MORNING);
        GuardShift sb = shift(guardB, wed, ShiftType.SHIFT_AFTERNOON);
        GuardShift sc = shift(guardC, monday.plusDays(3), ShiftType.SHIFT_MORNING);

        GuardShiftRequestResponseDto first = requestService.createRequest(swap(sa, sb), guardA.getEmail());
        assertEquals(GuardShiftRequestStatus.PENDING, first.getStatus());

        IllegalStateException second = assertThrows(IllegalStateException.class,
                () -> requestService.createRequest(swap(sc, sb), guardC.getEmail()));
        assertTrue(second.getMessage().contains("Ca trực đối ứng đang nằm trong một đơn khác"), second.getMessage());

        GuardShiftRequestCreateDto leaveSb = GuardShiftRequestCreateDto.builder().shiftId(sb.getId())
                .requestType(GuardShiftRequestType.LEAVE_REQUEST).reason("Nghỉ ốm").build();
        IllegalStateException leave = assertThrows(IllegalStateException.class,
                () -> requestService.createRequest(leaveSb, guardB.getEmail()));
        assertTrue(leave.getMessage().contains("đã có một đơn đang chờ phê duyệt"), leave.getMessage());

        Integer pending = jdbc.queryForObject(
                "SELECT COUNT(*) FROM guard_shift_requests WHERE status = 'PENDING' AND (shift_id = ? OR target_shift_id = ?)",
                Integer.class, sb.getId(), sb.getId());
        assertEquals(1, pending);
    }

    @Test
    @DisplayName("P6-2. Duyệt SWAP sau khi FM chuyển Sb cho người khác -> HTTP 409, không ca nào đổi chủ, đơn giữ PENDING")
    void approveSwapAfterTargetReassigned_conflictAndNothingChanges() throws Exception {
        LocalDate wed = monday.plusDays(2);
        GuardShift sa = shift(guardA, wed, ShiftType.SHIFT_MORNING);
        GuardShift sb = shift(guardB, wed, ShiftType.SHIFT_AFTERNOON);
        GuardShiftRequestResponseDto request = requestService.createRequest(swap(sa, sb), guardA.getEmail());

        // FM chuyển Sb cho bảo vệ C qua nghiệp vụ sửa ca
        scheduleService.updateShift(sb.getId(), GuardShiftUpdateRequest.builder()
                .guardId(guardC.getId()).shiftDate(sb.getShiftDate()).shiftType(sb.getShiftType())
                .startTime(sb.getStartTime()).endTime(sb.getEndTime()).build());

        MvcResult result = mockMvc.perform(put("/api/guard-shift-requests/" + request.getId() + "/approve")
                        .header("Authorization", "Bearer " + jwtTokenProvider.generateToken(fm))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{}"))
                .andReturn();

        String body = result.getResponse().getContentAsString(StandardCharsets.UTF_8);
        assertEquals(409, result.getResponse().getStatus(), body);
        assertTrue(body.contains("chuyển cho người khác"), body);
        assertEquals(guardA.getId(), guardOf(sa));
        assertEquals(guardC.getId(), guardOf(sb));
        assertEquals("PENDING", jdbc.queryForObject("SELECT status FROM guard_shift_requests WHERE id = ?",
                String.class, request.getId()));
    }
}
