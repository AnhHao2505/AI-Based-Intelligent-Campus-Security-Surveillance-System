package com.fa26se040.icss.service;

import com.fa26se040.icss.AbstractIntegrationTest;
import com.fa26se040.icss.entity.GuardShift;
import com.fa26se040.icss.entity.GuardTeam;
import com.fa26se040.icss.entity.User;
import com.fa26se040.icss.enums.Role;
import com.fa26se040.icss.enums.ShiftStatus;
import com.fa26se040.icss.enums.ShiftType;
import com.fa26se040.icss.repository.GuardShiftRepository;
import com.fa26se040.icss.repository.GuardTeamRepository;
import com.fa26se040.icss.repository.UserRepository;
import com.fa26se040.icss.security.JwtTokenProvider;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

/**
 * L4 (V154) trên DB test thật: job tự đánh vắng mặt, GET /api/guard-shifts/absences và POST /{id}/confirm-presence
 * (FM). Ca dựng quanh giờ hiện tại (giờ Việt Nam) vì service đọc LocalDateTime.now(Asia/Ho_Chi_Minh).
 */
class GuardShiftAbsenceIntegrationTest extends AbstractIntegrationTest {

    private static final ZoneId VN = ZoneId.of("Asia/Ho_Chi_Minh");

    @Autowired private GuardScheduleService scheduleService;
    @Autowired private GuardShiftRepository shiftRepository;
    @Autowired private GuardTeamRepository teamRepository;
    @Autowired private UserRepository userRepository;
    @Autowired private JwtTokenProvider jwtTokenProvider;
    @Autowired private MockMvc mockMvc;
    @Autowired private ObjectMapper objectMapper;
    @Autowired private JdbcTemplate jdbc;

    private String suffix;
    private GuardTeam team;
    private User fm;
    private final List<UUID> userIds = new ArrayList<>();

    @BeforeEach
    void setUp() {
        suffix = UUID.randomUUID().toString().substring(0, 8);
        team = teamRepository.save(GuardTeam.builder().teamName("Đội P7 " + suffix).isActive(true).build());
        fm = saveUser("P7FM", Role.FACILITY_MANAGER, null, true);
    }

    @AfterEach
    void cleanUp() {
        for (UUID userId : userIds) {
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

    // ===== Dữ liệu =====

    private User saveUser(String prefix, Role role, GuardTeam guardTeam, boolean active) {
        User user = userRepository.save(User.builder()
                .userCode(prefix + "-" + suffix)
                .fullName(prefix + " " + suffix)
                .email(prefix.toLowerCase() + "-" + suffix + "@fpt.edu.vn")
                .role(role)
                .accessLevel(2)
                .isActive(active)
                .team(guardTeam)
                .build());
        userIds.add(user.getId());
        return user;
    }

    private User guard(String prefix) {
        return saveUser(prefix, Role.GUARD, team, true);
    }

    private static LocalDateTime nowVn() {
        return LocalDateTime.now(VN).truncatedTo(ChronoUnit.SECONDS);
    }

    /** Ca từ {@code start} tới {@code end} (giờ Việt Nam); end &lt; start (theo giờ) là ca qua đêm như dữ liệu thật. */
    private GuardShift shift(User guard, LocalDateTime start, LocalDateTime end, ShiftStatus status) {
        return shiftRepository.save(GuardShift.builder()
                .guard(guard)
                .shiftDate(start.toLocalDate())
                .shiftType(ShiftType.SHIFT_MORNING)
                .startTime(start.toLocalTime())
                .endTime(end.toLocalTime())
                .status(status)
                .build());
    }

    private Map<String, Object> body(LocalDateTime arrivalAt, String reason, String note, Boolean verified) {
        Map<String, Object> b = new HashMap<>();
        b.put("arrivalAt", arrivalAt != null ? arrivalAt.toString() : null);
        b.put("reason", reason);
        b.put("note", note);
        b.put("verified", verified);
        return b;
    }

    private MvcResult confirm(User actor, GuardShift s, Map<String, Object> body) throws Exception {
        return mockMvc.perform(post("/api/guard-shifts/" + s.getId() + "/confirm-presence")
                        .header("Authorization", "Bearer " + jwtTokenProvider.generateToken(actor))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(body)))
                .andReturn();
    }

    private MvcResult checkOut(User actor, GuardShift s) throws Exception {
        return mockMvc.perform(post("/api/guard-shifts/" + s.getId() + "/check-out")
                        .header("Authorization", "Bearer " + jwtTokenProvider.generateToken(actor)))
                .andReturn();
    }

    private static String text(MvcResult r) throws Exception {
        return r.getResponse().getContentAsString(StandardCharsets.UTF_8);
    }

    private Map<String, Object> row(GuardShift s) {
        return jdbc.queryForMap("SELECT status, check_in_at, attendance_adjusted_by, attendance_adjusted_at, "
                + "attendance_adjust_reason, attendance_adjust_note FROM guard_shifts WHERE id = ?", s.getId());
    }

    // ===== Job =====

    @Test
    @DisplayName("Job: SCHEDULED quá start + N -> ABSENT + audit MARK_ABSENT (SYSTEM); chưa quá hạn / CHECKED_IN -> không đổi")
    void job_marksOnlyOverdueScheduledShifts() {
        LocalDateTime now = nowVn();
        User overdue = guard("P7JA");
        User notYet = guard("P7JB");
        User checkedIn = guard("P7JC");
        GuardShift overdueShift = shift(overdue, now.minusMinutes(10), now.plusHours(2), ShiftStatus.SCHEDULED);
        GuardShift notYetShift = shift(notYet, now.minusMinutes(2), now.plusHours(2), ShiftStatus.SCHEDULED);
        GuardShift checkedInShift = shift(checkedIn, now.minusMinutes(10), now.plusHours(2), ShiftStatus.CHECKED_IN);

        int marked = scheduleService.markOverdueShiftsAbsent(now.atZone(VN).toOffsetDateTime());

        assertTrue(marked >= 1, "ít nhất ca quá hạn của test bị đánh vắng mặt");
        assertEquals("ABSENT", row(overdueShift).get("status"));
        assertEquals("SCHEDULED", row(notYetShift).get("status"));
        assertEquals("CHECKED_IN", row(checkedInShift).get("status"));
        Map<String, Object> audit = jdbc.queryForMap("SELECT actor_type, actor_source FROM audit_logs "
                + "WHERE target_type = 'GUARD_SHIFT' AND action = 'MARK_ABSENT' AND target_id = ?", overdueShift.getId().toString());
        assertEquals("SYSTEM", audit.get("actor_type"));
        assertEquals("GUARD_SHIFT_ABSENT_SCAN_JOB", audit.get("actor_source"));
    }

    // ===== GET /absences =====

    @Test
    @DisplayName("GET /absences: đúng canConfirm và blockReason (ca còn diễn ra / đã kết thúc / tài khoản bị khoá), lọc theo đội")
    void absences_flags() throws Exception {
        LocalDateTime now = nowVn();
        Assumptions.assumeTrue(now.toLocalTime().isAfter(LocalTime.of(2, 0)) && now.toLocalTime().isBefore(LocalTime.of(21, 0)),
                "Ca dựng trong cùng ngày; bỏ qua khi chạy gần nửa đêm");
        User open = guard("P7AO");
        User ended = guard("P7AE");
        User locked = saveUser("P7AL", Role.GUARD, team, false);
        GuardShift openShift = shift(open, now.minusMinutes(30), now.plusHours(2), ShiftStatus.ABSENT);
        GuardShift endedShift = shift(ended, now.minusHours(2), now.minusMinutes(5), ShiftStatus.ABSENT);
        GuardShift lockedShift = shift(locked, now.minusMinutes(30), now.plusHours(2), ShiftStatus.ABSENT);

        MvcResult result = mockMvc.perform(get("/api/guard-shifts/absences")
                        .param("date", now.toLocalDate().toString())
                        .param("teamId", team.getId().toString())
                        .header("Authorization", "Bearer " + jwtTokenProvider.generateToken(fm)))
                .andReturn();

        assertEquals(200, result.getResponse().getStatus(), text(result));
        JsonNode data = objectMapper.readTree(text(result)).path("data");
        assertEquals(3, data.size(), text(result));
        Map<String, JsonNode> byShift = new HashMap<>();
        data.forEach(n -> byShift.put(n.path("shiftId").asText(), n));
        assertTrue(byShift.get(openShift.getId().toString()).path("canConfirm").asBoolean());
        assertTrue(byShift.get(openShift.getId().toString()).path("blockReason").isNull());
        assertFalse(byShift.get(endedShift.getId().toString()).path("canConfirm").asBoolean());
        assertEquals("SHIFT_ENDED", byShift.get(endedShift.getId().toString()).path("blockReason").asText());
        assertFalse(byShift.get(lockedShift.getId().toString()).path("canConfirm").asBoolean());
        assertEquals("ACCOUNT_INACTIVE", byShift.get(lockedShift.getId().toString()).path("blockReason").asText());
        // Ghi vắng lúc = giờ bắt đầu + GUARD_SHIFT_CHECK_IN_WINDOW_MINUTES (mặc định 5)
        assertEquals(now.minusMinutes(30).plusMinutes(5).toString().substring(0, 16),
                byShift.get(openShift.getId().toString()).path("markedAbsentAt").asText().substring(0, 16));
    }

    // ===== POST /confirm-presence =====

    @Test
    @DisplayName("confirm-presence hợp lệ -> 200, CHECKED_IN, check_in_at = giờ có mặt, đủ 4 cột, audit CONFIRM_PRESENCE, thông báo cho bảo vệ")
    void confirmPresence_valid() throws Exception {
        LocalDateTime now = nowVn();
        User g = guard("P7CV");
        GuardShift s = shift(g, now.minusMinutes(40), now.plusHours(3), ShiftStatus.ABSENT);
        LocalDateTime arrival = now.minusMinutes(25);

        MvcResult result = confirm(fm, s, body(arrival, "LATE_EXCUSED", "  Đã gặp trực tiếp tại cổng chính  ", true));

        assertEquals(200, result.getResponse().getStatus(), text(result));
        Map<String, Object> r = row(s);
        assertEquals("CHECKED_IN", r.get("status"));
        OffsetDateTime checkIn = ((java.sql.Timestamp) r.get("check_in_at")).toInstant().atOffset(java.time.ZoneOffset.ofHours(7));
        assertEquals(arrival, checkIn.toLocalDateTime());
        assertEquals(fm.getId(), r.get("attendance_adjusted_by"));
        assertNotNull(r.get("attendance_adjusted_at"));
        assertEquals("LATE_EXCUSED", r.get("attendance_adjust_reason"));
        assertEquals("Đã gặp trực tiếp tại cổng chính", r.get("attendance_adjust_note"));
        Map<String, Object> audit = jdbc.queryForMap("SELECT actor_type, changed_by, reason FROM audit_logs "
                + "WHERE target_type = 'GUARD_SHIFT' AND action = 'CONFIRM_PRESENCE' AND target_id = ?", s.getId().toString());
        assertEquals("USER", audit.get("actor_type"));
        assertEquals(fm.getId(), audit.get("changed_by"));
        assertTrue(String.valueOf(audit.get("reason")).contains("Đến muộn có lý do chính đáng"), String.valueOf(audit.get("reason")));
        Integer notifications = jdbc.queryForObject("SELECT COUNT(*) FROM notifications WHERE recipient_id = ? "
                + "AND type = 'SHIFT_PRESENCE_CONFIRMED' AND reference_id = ?", Integer.class, g.getId(), s.getId());
        assertEquals(1, notifications);

        // Lịch sử điều chỉnh đọc từ 4 cột mới
        MvcResult history = mockMvc.perform(get("/api/guard-shifts/attendance-adjustments")
                        .param("from", s.getShiftDate().toString()).param("to", s.getShiftDate().toString())
                        .param("teamId", team.getId().toString())
                        .header("Authorization", "Bearer " + jwtTokenProvider.generateToken(fm)))
                .andReturn();
        JsonNode item = objectMapper.readTree(text(history)).path("data").get(0);
        assertEquals(s.getId().toString(), item.path("shiftId").asText());
        assertEquals(15, item.path("lateMinutes").asLong());
        assertEquals("Đến muộn có lý do chính đáng", item.path("reasonLabel").asText());
        assertEquals(fm.getFullName(), item.path("adjustedByName").asText());
    }

    @Test
    @DisplayName("confirm-presence: 409 khi ca không VẮNG MẶT / đã kết thúc / tài khoản bị khoá / bảo vệ đang có ca khác ĐANG TRỰC")
    void confirmPresence_conflicts() throws Exception {
        LocalDateTime now = nowVn();
        Assumptions.assumeTrue(now.toLocalTime().isAfter(LocalTime.of(3, 0)), "Ca đã kết thúc dựng trong cùng ngày");
        Map<String, Object> ok = body(now.minusMinutes(1), "FORGOT_CHECKIN", "Đã xác minh qua camera cổng", true);

        User scheduled = guard("P7K1");
        GuardShift notAbsent = shift(scheduled, now.minusMinutes(30), now.plusHours(2), ShiftStatus.SCHEDULED);
        MvcResult r1 = confirm(fm, notAbsent, ok);
        assertEquals(409, r1.getResponse().getStatus(), text(r1));

        User endedGuard = guard("P7K2");
        GuardShift ended = shift(endedGuard, now.minusHours(3), now.minusMinutes(1), ShiftStatus.ABSENT);
        MvcResult r2 = confirm(fm, ended, body(now.minusHours(2), "FORGOT_CHECKIN", "Đã xác minh qua camera cổng", true));
        assertEquals(409, r2.getResponse().getStatus(), text(r2));
        assertTrue(text(r2).contains("đã kết thúc"), text(r2));

        User locked = saveUser("P7K3", Role.GUARD, team, false);
        GuardShift lockedShift = shift(locked, now.minusMinutes(30), now.plusHours(2), ShiftStatus.ABSENT);
        MvcResult r3 = confirm(fm, lockedShift, ok);
        assertEquals(409, r3.getResponse().getStatus(), text(r3));
        assertTrue(text(r3).contains("vô hiệu hoá"), text(r3));

        User busy = guard("P7K4");
        shift(busy, now.minusHours(1), now.plusHours(1), ShiftStatus.CHECKED_IN);
        GuardShift second = shift(busy, now.minusMinutes(20), now.plusHours(3), ShiftStatus.ABSENT);
        MvcResult r4 = confirm(fm, second, ok);
        assertEquals(409, r4.getResponse().getStatus(), text(r4));
        assertTrue(text(r4).contains("ca khác"), text(r4));

        for (GuardShift s : List.of(notAbsent, ended, lockedShift, second)) {
            assertEquals(s == notAbsent ? "SCHEDULED" : "ABSENT", row(s).get("status"));
        }
    }

    @Test
    @DisplayName("confirm-presence: 400 khi giờ có mặt ngoài [giờ bắt đầu, hiện tại], thiếu lý do, ghi chú < 10 ký tự, chưa tick xác minh")
    void confirmPresence_badInput() throws Exception {
        LocalDateTime now = nowVn();
        User g = guard("P7B1");
        GuardShift s = shift(g, now.minusMinutes(30), now.plusHours(2), ShiftStatus.ABSENT);
        String note = "Đã xác minh tại cổng chính";

        List<Map<String, Object>> bad = List.of(
                body(now.minusMinutes(31), "LATE_EXCUSED", note, true),
                body(now.plusMinutes(5), "LATE_EXCUSED", note, true),
                body(null, "LATE_EXCUSED", note, true),
                body(now.minusMinutes(10), null, note, true),
                body(now.minusMinutes(10), "OTHER", "  ngắn quá ", true),
                body(now.minusMinutes(10), "OTHER", note, false),
                body(now.minusMinutes(10), "OTHER", note, null));
        for (Map<String, Object> b : bad) {
            MvcResult r = confirm(fm, s, b);
            assertEquals(400, r.getResponse().getStatus(), b + " -> " + text(r));
        }
        assertEquals("ABSENT", row(s).get("status"));

        // Không phải FM -> 403
        MvcResult forbidden = confirm(g, s, body(now.minusMinutes(10), "OTHER", note, true));
        assertEquals(403, forbidden.getResponse().getStatus(), text(forbidden));
    }

    @Test
    @DisplayName("Ca đêm: giờ có mặt sau 0 giờ (ngày hôm sau của ngày ca) -> hợp lệ")
    void confirmPresence_overnightArrivalAfterMidnight() throws Exception {
        LocalDateTime now = nowVn();
        Assumptions.assumeTrue(now.toLocalTime().isBefore(LocalTime.of(23, 55)), "Cần còn trước 23:58 của hôm nay");
        LocalDate today = now.toLocalDate();
        User g = guard("P7N1");
        // Ca bắt đầu 23:59 hôm qua, kết thúc 23:58 hôm nay (end < start -> qua đêm)
        GuardShift night = shift(g, today.minusDays(1).atTime(23, 59), today.atTime(23, 58), ShiftStatus.ABSENT);
        LocalDateTime arrival = now.toLocalTime().isAfter(LocalTime.of(0, 30)) ? today.atTime(0, 30) : now;

        MvcResult result = confirm(fm, night, body(arrival, "APP_ERROR", "Ứng dụng lỗi mạng lúc nhận ca", true));

        assertEquals(200, result.getResponse().getStatus(), text(result));
        assertEquals("CHECKED_IN", row(night).get("status"));
    }

    @Test
    @DisplayName("Sau khi FM xác nhận có mặt, bảo vệ trả ca như bình thường -> COMPLETED")
    void checkOutAfterConfirmPresence() throws Exception {
        LocalDateTime now = nowVn();
        User g = guard("P7O1");
        GuardShift s = shift(g, now.minusMinutes(20), now.plusSeconds(4), ShiftStatus.ABSENT);

        MvcResult confirmed = confirm(fm, s, body(now.minusMinutes(15), "FORGOT_CHECKIN", "Đã xác minh qua camera cổng", true));
        assertEquals(200, confirmed.getResponse().getStatus(), text(confirmed));

        Thread.sleep(5_500);
        MvcResult out = checkOut(g, s);

        assertEquals(200, out.getResponse().getStatus(), text(out));
        assertEquals("COMPLETED", row(s).get("status"));
    }
}
