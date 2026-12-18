package com.fa26se040.icss.service;

import com.fa26se040.icss.AbstractIntegrationTest;
import com.fa26se040.icss.dto.guard.GuardTeamDispatchCreateRequest;
import com.fa26se040.icss.entity.Building;
import com.fa26se040.icss.entity.GuardTeam;
import com.fa26se040.icss.entity.User;
import com.fa26se040.icss.enums.Role;
import com.fa26se040.icss.enums.ShiftType;
import com.fa26se040.icss.repository.BuildingRepository;
import com.fa26se040.icss.repository.GuardTeamRepository;
import com.fa26se040.icss.repository.UserRepository;
import jakarta.persistence.EntityManager;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Điều động sang đội ở toà khác: guard_shifts.cross_building_reason (VARCHAR(255), V91) nhận chuỗi ghép
 * "Điều động sang &lt;tên đội&gt;: &lt;lý do&gt;". Lý do 255 ký tự + tên đội 100 ký tự vẫn lưu được (chuỗi bị cắt, kết thúc
 * bằng "…"), lý do đầy đủ giữ ở guard_team_dispatches.reason. @Transactional: rollback sau test.
 */
@Transactional
class GuardTeamDispatchCrossReasonIntegrationTest extends AbstractIntegrationTest {

    @Autowired private GuardTeamDispatchService dispatchService;
    @Autowired private BuildingRepository buildingRepository;
    @Autowired private GuardTeamRepository teamRepository;
    @Autowired private UserRepository userRepository;
    @Autowired private EntityManager entityManager;
    @Autowired private JdbcTemplate jdbc;

    @Test
    @DisplayName("Lý do 255 ký tự + tên đội 100 ký tự -> lưu thành công, cross_building_reason ≤ 255 và kết thúc bằng '…'")
    void longReasonAndTeamNameAreTruncatedForShift() {
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        Building fromBuilding = buildingRepository.save(Building.builder().name("Toà đi " + suffix).build());
        Building toBuilding = buildingRepository.save(Building.builder().name("Toà đến " + suffix).build());
        GuardTeam fromTeam = teamRepository.save(GuardTeam.builder().teamName("Đội đi " + suffix).building(fromBuilding).build());
        String longTeamName = ("Đội nhận tăng cường " + suffix + " ").repeat(5).substring(0, 100);
        GuardTeam toTeam = teamRepository.save(GuardTeam.builder().teamName(longTeamName).building(toBuilding).build());
        User guard = userRepository.save(User.builder()
                .userCode("DSP-" + suffix)
                .fullName("Bảo vệ điều động " + suffix)
                .email("dsp-" + suffix + "@fpt.edu.vn")
                .role(Role.GUARD)
                .accessLevel(1)
                .isActive(true)
                .team(fromTeam)
                .build());

        String reason = "L".repeat(255);
        LocalDate day = LocalDate.now().plusDays(30);
        GuardTeamDispatchCreateRequest request = GuardTeamDispatchCreateRequest.builder()
                .guardIds(List.of(guard.getId()))
                .toTeamId(toTeam.getId())
                .startDate(day)
                .endDate(day)
                .shiftType(ShiftType.SHIFT_MORNING)
                .reason(reason)
                .build();

        dispatchService.createDispatches(request, null);
        entityManager.flush();

        String crossReason = jdbc.queryForObject(
                "SELECT cross_building_reason FROM guard_shifts WHERE guard_id = ? AND shift_date = ?",
                String.class, guard.getId(), day);
        assertThat(crossReason).isNotNull();
        assertThat(crossReason.codePointCount(0, crossReason.length())).isLessThanOrEqualTo(255);
        assertThat(crossReason).startsWith("Điều động sang " + longTeamName + ": ").endsWith("…");

        String storedReason = jdbc.queryForObject(
                "SELECT reason FROM guard_team_dispatches WHERE guard_id = ?", String.class, guard.getId());
        assertThat(storedReason).isEqualTo(reason);
    }

    @Test
    @DisplayName("truncateCrossBuildingReason: ngắn giữ nguyên; dài cắt đúng 255 code point, ký tự cuối '…'")
    void truncateHelper() {
        assertThat(GuardTeamDispatchService.truncateCrossBuildingReason("Điều động sang Đội A: ngắn"))
                .isEqualTo("Điều động sang Đội A: ngắn");
        assertThat(GuardTeamDispatchService.truncateCrossBuildingReason(null)).isNull();
        String exact = "ệ".repeat(255);
        assertThat(GuardTeamDispatchService.truncateCrossBuildingReason(exact)).isEqualTo(exact);
        String cut = GuardTeamDispatchService.truncateCrossBuildingReason("ệ".repeat(400));
        assertThat(cut.codePointCount(0, cut.length())).isEqualTo(255);
        assertThat(cut).endsWith("ệ…");
    }
}
