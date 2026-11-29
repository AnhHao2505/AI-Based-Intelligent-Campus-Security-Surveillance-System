package com.fa26se040.icss.service;

import com.fa26se040.icss.AbstractIntegrationTest;
import com.fa26se040.icss.dto.guard.BuildingRotationReportResponse;
import com.fa26se040.icss.entity.Building;
import com.fa26se040.icss.entity.GuardShift;
import com.fa26se040.icss.entity.GuardTeam;
import com.fa26se040.icss.entity.User;
import com.fa26se040.icss.enums.Role;
import com.fa26se040.icss.enums.ShiftStatus;
import com.fa26se040.icss.enums.ShiftType;
import com.fa26se040.icss.repository.BuildingRepository;
import com.fa26se040.icss.repository.GuardShiftRepository;
import com.fa26se040.icss.repository.GuardTeamRepository;
import com.fa26se040.icss.repository.UserRepository;
import com.fa26se040.icss.security.JwtTokenProvider;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.StatementCallback;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.charset.StandardCharsets;
import java.sql.SQLWarning;
import java.time.LocalDate;
import java.time.LocalTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;

/**
 * V155 (F1): bỏ khu vực và vị trí trực của ca.
 *
 * <p>Migration: chạy NGUYÊN VĂN file V155 trên một schema tạm dựng trong transaction (bảng tối thiểu như trước V155, có
 * ca cũ chỉ có area_id), kiểm xong thì rollback; DDL của PostgreSQL nằm trong transaction nên schema tạm không còn lại.
 * Schema thật đã chạy V155 qua Flyway như bình thường. Phần còn lại kiểm các query viết lại trên schema thật.</p>
 */
class V155ShiftAreaDutyPostRemovalIntegrationTest extends AbstractIntegrationTest {

    private static final String MIGRATION = "db/migration/V155__drop_shift_area_and_duty_post.sql";

    @Autowired private JdbcTemplate jdbc;
    @Autowired private PlatformTransactionManager transactionManager;
    @Autowired private GuardShiftRepository shiftRepository;
    @Autowired private GuardScheduleService scheduleService;
    @Autowired private GuardTeamRepository teamRepository;
    @Autowired private BuildingRepository buildingRepository;
    @Autowired private UserRepository userRepository;
    @Autowired private JwtTokenProvider jwtTokenProvider;
    @Autowired private MockMvc mockMvc;

    private String suffix;
    private final List<UUID> userIds = new ArrayList<>();
    private final List<UUID> teamIds = new ArrayList<>();
    private final List<UUID> buildingIds = new ArrayList<>();

    @BeforeEach
    void setUp() {
        suffix = UUID.randomUUID().toString().substring(0, 8);
    }

    @AfterEach
    void cleanUp() {
        jdbc.execute("ALTER TABLE audit_logs DISABLE TRIGGER trg_audit_logs_append_only");
        try {
            jdbc.update("DELETE FROM audit_logs WHERE target_type = 'DUTY_POST_TYPE' AND target_id = ?", "V155-" + suffix);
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
        teamIds.forEach(teamRepository::deleteById);
        buildingIds.forEach(buildingRepository::deleteById);
        userIds.clear();
        teamIds.clear();
        buildingIds.clear();
    }

    // ===== Migration trên schema tạm =====

    @Test
    @DisplayName("Flyway V155 trên ca cũ chỉ có area_id: điền building_id (khu vực -> tầng -> toà, tên toà của khu vực, toà của đội), "
            + "báo số ca còn thiếu, bỏ cột area_id / duty_post_code, index, bảng duty_post_types")
    void migration_backfillsBuildingThenDropsColumnsAndTable() throws Exception {
        String sql = new ClassPathResource(MIGRATION).getContentAsString(StandardCharsets.UTF_8);
        String schema = "v155_check_" + suffix.replace('-', '_');

        new TransactionTemplate(transactionManager).executeWithoutResult(status -> {
            status.setRollbackOnly();
            jdbc.execute("CREATE SCHEMA " + schema);
            jdbc.execute("SET LOCAL search_path TO " + schema);
            jdbc.execute("CREATE TABLE buildings (id UUID PRIMARY KEY, name VARCHAR(100) NOT NULL)");
            jdbc.execute("CREATE TABLE floors (id UUID PRIMARY KEY, building_id UUID REFERENCES buildings(id))");
            jdbc.execute("CREATE TABLE areas (id UUID PRIMARY KEY, building VARCHAR(100), floor_id UUID REFERENCES floors(id))");
            jdbc.execute("CREATE TABLE guard_teams (id UUID PRIMARY KEY, building_id UUID REFERENCES buildings(id))");
            jdbc.execute("CREATE TABLE users (id UUID PRIMARY KEY, team_id UUID REFERENCES guard_teams(id))");
            jdbc.execute("CREATE TABLE duty_post_types (code VARCHAR(30) PRIMARY KEY)");
            jdbc.execute("CREATE TABLE guard_shifts (id UUID PRIMARY KEY, guard_id UUID NOT NULL REFERENCES users(id), "
                    + "shift_date DATE NOT NULL, area_id UUID REFERENCES areas(id) ON DELETE SET NULL, "
                    + "building_id UUID REFERENCES buildings(id), duty_post_code VARCHAR(30) NOT NULL DEFAULT 'PATROL', "
                    + "CONSTRAINT fk_guard_shifts_duty_post FOREIGN KEY (duty_post_code) REFERENCES duty_post_types(code))");
            jdbc.execute("CREATE INDEX idx_guard_shifts_date_area ON guard_shifts(shift_date, area_id)");

            UUID a = UUID.randomUUID();
            UUID b = UUID.randomUUID();
            UUID c = UUID.randomUUID();
            UUID d = UUID.randomUUID();
            for (Object[] row : List.of(new Object[]{a, "Tòa A V155"}, new Object[]{b, "Tòa B V155"},
                    new Object[]{c, "Tòa C V155"}, new Object[]{d, "Tòa D V155"})) {
                jdbc.update("INSERT INTO buildings (id, name) VALUES (?, ?)", row);
            }
            UUID floorA = UUID.randomUUID();
            jdbc.update("INSERT INTO floors (id, building_id) VALUES (?, ?)", floorA, a);
            UUID areaOnFloorA = UUID.randomUUID();
            UUID areaNamedB = UUID.randomUUID();
            jdbc.update("INSERT INTO areas (id, building, floor_id) VALUES (?, ?, ?)", areaOnFloorA, "Tên khác", floorA);
            jdbc.update("INSERT INTO areas (id, building, floor_id) VALUES (?, ?, NULL)", areaNamedB, "  tòa b v155 ");
            UUID teamC = UUID.randomUUID();
            UUID teamNoBuilding = UUID.randomUUID();
            jdbc.update("INSERT INTO guard_teams (id, building_id) VALUES (?, ?)", teamC, c);
            jdbc.update("INSERT INTO guard_teams (id, building_id) VALUES (?, NULL)", teamNoBuilding);
            UUID guardC = UUID.randomUUID();
            UUID guardNoBuilding = UUID.randomUUID();
            UUID guardNoTeam = UUID.randomUUID();
            jdbc.update("INSERT INTO users (id, team_id) VALUES (?, ?)", guardC, teamC);
            jdbc.update("INSERT INTO users (id, team_id) VALUES (?, ?)", guardNoBuilding, teamNoBuilding);
            jdbc.update("INSERT INTO users (id, team_id) VALUES (?, NULL)", guardNoTeam);
            jdbc.update("INSERT INTO duty_post_types (code) VALUES ('PATROL')");

            UUID viaFloor = shift(guardNoBuilding, areaOnFloorA, null);
            UUID viaAreaName = shift(guardNoBuilding, areaNamedB, null);
            UUID viaTeam = shift(guardC, null, null);
            UUID alreadySet = shift(guardC, areaOnFloorA, d);
            UUID stillMissing = shift(guardNoTeam, null, null);
            UUID areaNameBeforeTeam = shift(guardC, areaNamedB, null);

            String notice = jdbc.execute((StatementCallback<String>) stmt -> {
                stmt.execute(sql);
                StringBuilder all = new StringBuilder();
                for (SQLWarning w = stmt.getWarnings(); w != null; w = w.getNextWarning()) {
                    all.append(w.getMessage()).append('\n');
                }
                return all.toString();
            });

            assertEquals(a, buildingOf(viaFloor));
            assertEquals(b, buildingOf(viaAreaName));
            assertEquals(c, buildingOf(viaTeam));
            assertEquals(d, buildingOf(alreadySet));
            assertNull(buildingOf(stillMissing));
            assertEquals(b, buildingOf(areaNameBeforeTeam));
            assertNotNull(notice);
            assertTrue(notice.contains("V155: 1 ca trực vẫn chưa có building_id"), notice);

            List<String> columns = jdbc.queryForList("SELECT column_name FROM information_schema.columns "
                    + "WHERE table_schema = ? AND table_name = 'guard_shifts'", String.class, schema);
            assertTrue(!columns.contains("area_id") && !columns.contains("duty_post_code") && columns.contains("building_id"),
                    columns.toString());
            assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM information_schema.tables "
                    + "WHERE table_schema = ? AND table_name = 'duty_post_types'", Integer.class, schema));
            assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM pg_indexes "
                    + "WHERE schemaname = ? AND indexname = 'idx_guard_shifts_date_area'", Integer.class, schema));
        });

        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM information_schema.schemata WHERE schema_name = ?",
                Integer.class, schema), "schema tạm phải bị rollback");
    }

    private UUID shift(UUID guardId, UUID areaId, UUID buildingId) {
        UUID id = UUID.randomUUID();
        jdbc.update("INSERT INTO guard_shifts (id, guard_id, shift_date, area_id, building_id) VALUES (?, ?, ?, ?, ?)",
                id, guardId, LocalDate.of(2026, 11, 1), areaId, buildingId);
        return id;
    }

    private UUID buildingOf(UUID shiftId) {
        return jdbc.queryForObject("SELECT building_id FROM guard_shifts WHERE id = ?", UUID.class, shiftId);
    }

    // ===== Query viết lại trên schema thật =====

    private Building building(String name) {
        Building b = buildingRepository.save(Building.builder().name(name + " " + suffix).build());
        buildingIds.add(b.getId());
        return b;
    }

    private GuardTeam team(String name, Building building, String description) {
        GuardTeam t = teamRepository.save(GuardTeam.builder().teamName(name + " " + suffix)
                .building(building).description(description).isActive(true).build());
        teamIds.add(t.getId());
        return t;
    }

    private User guard(String prefix, GuardTeam team, Role role) {
        User u = userRepository.save(User.builder().userCode(prefix + "-" + suffix).fullName(prefix + " " + suffix)
                .email(prefix.toLowerCase() + "-" + suffix + "@fpt.edu.vn").role(role).accessLevel(2).isActive(true)
                .team(team).build());
        userIds.add(u.getId());
        return u;
    }

    private GuardShift save(User guard, LocalDate date, LocalTime start, Building building, ShiftStatus status) {
        return shiftRepository.save(GuardShift.builder().guard(guard).shiftDate(date).shiftType(ShiftType.SHIFT_MORNING)
                .startTime(start).endTime(start.plusHours(8)).building(building).status(status).build());
    }

    @Test
    @DisplayName("findShifts lọc theo toà: ca có building_id, ca chỉ có toà qua đội, ca của đội chỉ có mô tả -> có; ca toà khác -> không")
    void findShifts_filtersByShiftThenTeamBuildingThenDescription() {
        Building x = building("Tòa P8X");
        Building y = building("Tòa P8Y");
        GuardTeam teamX = team("Đội P8X", x, null);
        GuardTeam legacyTeam = team("Đội P8 cũ", null, x.getName());
        User gx = guard("P8GX", teamX, Role.GUARD);
        User legacy = guard("P8GL", legacyTeam, Role.GUARD);
        LocalDate day = LocalDate.of(2031, 7, 7);
        GuardShift ownBuilding = save(gx, day, LocalTime.of(6, 0), x, ShiftStatus.SCHEDULED);
        GuardShift teamOnly = save(gx, day, LocalTime.of(14, 0), null, ShiftStatus.SCHEDULED);
        GuardShift otherBuilding = save(gx, day.plusDays(1), LocalTime.of(6, 0), y, ShiftStatus.SCHEDULED);
        GuardShift descriptionOnly = save(legacy, day, LocalTime.of(6, 0), null, ShiftStatus.SCHEDULED);

        Set<UUID> found = shiftRepository.findShifts(day, day.plusDays(1), null, x.getName(), null).stream()
                .map(GuardShift::getId).collect(Collectors.toSet());

        assertTrue(found.containsAll(Set.of(ownBuilding.getId(), teamOnly.getId(), descriptionOnly.getId())), found.toString());
        assertTrue(!found.contains(otherBuilding.getId()), found.toString());

        // Xem trước đổi toà của đội: ca SCHEDULED tương lai ở toà hiện tại (theo ca, rồi theo đội)
        Set<UUID> blockers = shiftRepository.findFutureScheduledShiftsInBuilding(teamX.getId(), day, x.getId()).stream()
                .map(GuardShift::getId).collect(Collectors.toSet());
        assertEquals(Set.of(ownBuilding.getId(), teamOnly.getId()), blockers);
    }

    @Test
    @DisplayName("Báo cáo luân chuyển toà (query không còn JOIN khu vực) -> không lỗi, đếm đúng ca ngoài toà đội và ca chưa rõ toà")
    void rotationReport_noError() {
        Building x = building("Tòa P8RX");
        Building y = building("Tòa P8RY");
        GuardTeam teamX = team("Đội P8R", x, null);
        User g = guard("P8RG", teamX, Role.GUARD);
        LocalDate day = LocalDate.of(2031, 8, 4);
        save(g, day, LocalTime.of(6, 0), x, ShiftStatus.COMPLETED);
        save(g, day.plusDays(1), LocalTime.of(6, 0), y, ShiftStatus.COMPLETED);
        save(g, day.plusDays(2), LocalTime.of(6, 0), null, ShiftStatus.COMPLETED);

        BuildingRotationReportResponse report = scheduleService.getBuildingRotationReport(day, day.plusDays(6), teamX.getId());

        BuildingRotationReportResponse.GuardRotationItemDto item = report.items().stream()
                .filter(i -> i.guardId().equals(g.getId())).findFirst().orElseThrow();
        assertEquals(3, item.totalShifts());
        assertEquals(1, item.outsideTeamBuildingShifts());
        assertEquals(1, item.unknownBuildingShifts());
    }

    @Test
    @DisplayName("Trang nhật ký có log cũ loại DUTY_POST_TYPE -> đọc được (200), không lỗi")
    void auditLogPage_readsOldDutyPostTypeLogs() throws Exception {
        User admin = guard("P8ADM", null, Role.ADMIN);
        jdbc.update("INSERT INTO audit_logs (id, target_type, action, target_id, old_value, new_value, reason, changed_by, "
                        + "changed_at, actor_type, correlation_id) VALUES (gen_random_uuid(), 'DUTY_POST_TYPE', 'UPDATE', ?, "
                        + "?::jsonb, ?::jsonb, ?, ?, now(), 'USER', gen_random_uuid())",
                "V155-" + suffix,
                "{\"code\":\"GATE\",\"label\":\"Trực cổng\",\"dispatchable\":false,\"isActive\":true,\"sortOrder\":2}",
                "{\"code\":\"GATE\",\"label\":\"Cổng chính\",\"dispatchable\":false,\"isActive\":true,\"sortOrder\":2}",
                "Cập nhật vị trí trực GATE", admin.getId());

        MvcResult result = mockMvc.perform(get("/api/access-control/audit-logs")
                        .param("targetType", "DUTY_POST_TYPE")
                        .param("changedBy", admin.getId().toString())
                        .header("Authorization", "Bearer " + jwtTokenProvider.generateToken(admin)))
                .andReturn();

        String body = result.getResponse().getContentAsString(StandardCharsets.UTF_8);
        assertEquals(200, result.getResponse().getStatus(), body);
        assertTrue(body.contains("V155-" + suffix), body);
        assertTrue(body.contains("Cập nhật vị trí trực GATE"), body);
    }
}
