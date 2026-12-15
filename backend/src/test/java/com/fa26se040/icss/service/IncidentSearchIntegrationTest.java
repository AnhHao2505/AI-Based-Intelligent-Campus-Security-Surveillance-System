package com.fa26se040.icss.service;

import com.fa26se040.icss.AbstractIntegrationTest;
import com.fa26se040.icss.entity.Area;
import com.fa26se040.icss.entity.Building;
import com.fa26se040.icss.entity.Floor;
import com.fa26se040.icss.entity.SecurityIncident;
import com.fa26se040.icss.entity.User;
import com.fa26se040.icss.enums.AreaLevel;
import com.fa26se040.icss.enums.ConfigKey;
import com.fa26se040.icss.enums.IncidentStatus;
import com.fa26se040.icss.enums.Role;
import com.fa26se040.icss.repository.AreaRepository;
import com.fa26se040.icss.repository.BuildingRepository;
import com.fa26se040.icss.repository.FloorRepository;
import com.fa26se040.icss.repository.SecurityIncidentRepository;
import com.fa26se040.icss.repository.UserRepository;
import com.fa26se040.icss.security.JwtTokenProvider;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.web.servlet.MockMvc;

import java.time.OffsetDateTime;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class IncidentSearchIntegrationTest extends AbstractIntegrationTest {

    @Autowired
    private MockMvc mockMvc;
    @Autowired
    private SecurityIncidentRepository incidentRepository;
    @Autowired
    private AreaRepository areaRepository;
    @Autowired
    private BuildingRepository buildingRepository;
    @Autowired
    private FloorRepository floorRepository;
    @Autowired
    private UserRepository userRepository;
    @Autowired
    private JwtTokenProvider jwtTokenProvider;
    @Autowired
    private SystemConfigService systemConfigService;

    private String suffix;
    private Area areaA;
    private Area areaB;
    private User fmUser;
    private User guardUser;
    private User normalUser;
    private SecurityIncident inc1;
    private SecurityIncident inc2;
    private SecurityIncident mergedTempInc;

    @BeforeEach
    void setUp() {
        suffix = UUID.randomUUID().toString().substring(0, 8);
        Building bldg = buildingRepository.findByNameIgnoreCase("Tòa Beta")
                .orElseGet(() -> buildingRepository.save(Building.builder().name("Tòa Beta").build()));
        Floor floor = floorRepository.findByBuildingNameIgnoreCaseAndNameIgnoreCase("Tòa Beta", "Tầng 1")
                .orElseGet(() -> floorRepository.save(Floor.builder().building(bldg).name("Tầng 1").floorOrder(1).build()));

        areaA = areaRepository.save(Area.builder()
                .name("Phòng Server " + suffix)
                .building("TOA_BETA")
                .floor("1")
                .floorEntity(floor)
                .areaLevel(AreaLevel.HIGHLY_CONFIDENTIAL)
                .areaAccessLevel(3)
                .isActive(true)
                .version(0L)
                .build());

        areaB = areaRepository.save(Area.builder()
                .name("Phòng Lab " + suffix)
                .building("TOA_BETA")
                .floor("1")
                .floorEntity(floor)
                .areaLevel(AreaLevel.CONFIDENTIAL)
                .areaAccessLevel(2)
                .isActive(true)
                .version(0L)
                .build());

        fmUser = userRepository.save(User.builder()
                .userCode("FM-SRCH-" + suffix)
                .fullName("FM Search " + suffix)
                .email("fm-srch-" + suffix + "@fpt.edu.vn")
                .role(Role.FACILITY_MANAGER)
                .accessLevel(3)
                .isActive(true)
                .build());

        guardUser = userRepository.save(User.builder()
                .userCode("GD-SRCH-" + suffix)
                .fullName("Guard Search " + suffix)
                .email("gd-srch-" + suffix + "@fpt.edu.vn")
                .role(Role.GUARD)
                .accessLevel(2)
                .isActive(true)
                .build());

        normalUser = userRepository.save(User.builder()
                .userCode("NU-SRCH-" + suffix)
                .fullName("Normal Search " + suffix)
                .email("nu-srch-" + suffix + "@fpt.edu.vn")
                .role(Role.NORMAL_USER)
                .accessLevel(1)
                .isActive(true)
                .build());

        OffsetDateTime now = OffsetDateTime.now();
        inc1 = incidentRepository.save(SecurityIncident.builder()
                .eventId("SRCH-1-" + suffix)
                .cameraCode("CAM-SRCH-A-" + suffix)
                .area(areaA)
                .building("TOA_BETA")
                .eventType("UNAUTHORIZED_PERSON")
                .subjectUserCode("SE99" + suffix.substring(0, 4))
                .subjectFullName("Nguyễn Minh Khôi " + suffix)
                .claimedBy(guardUser)
                .resolvedBy(guardUser)
                .status(IncidentStatus.NEW)
                .detectedAt(now.minusHours(2))
                .version(0)
                .build());

        inc2 = incidentRepository.save(SecurityIncident.builder()
                .eventId("SRCH-2-" + suffix)
                .cameraCode("CAM-SRCH-B-" + suffix)
                .area(areaB)
                .building("TOA_BETA")
                .eventType("PERSON_INTRUSION")
                .status(IncidentStatus.RESOLVED_VERIFIED)
                .detectedAt(now.minusDays(10))
                .version(0)
                .build());

        mergedTempInc = incidentRepository.save(SecurityIncident.builder()
                .eventId("SRCH-MERGED-" + suffix)
                .cameraCode("CAM-SRCH-A-" + suffix)
                .area(areaA)
                .building("TOA_BETA")
                .eventType("UNKNOWN_PERSON")
                .status(IncidentStatus.RESOLVED_DISMISSED)
                .aiSuperseded(true)
                .mergedIntoIncidentId(inc1.getId())
                .resolutionNotes("Đã gộp vào sự cố #" + inc1.getId())
                .detectedAt(now.minusHours(1))
                .version(0)
                .build());
    }

    @AfterEach
    void tearDown() {
        incidentRepository.deleteById(mergedTempInc.getId());
        incidentRepository.deleteById(inc1.getId());
        incidentRepository.deleteById(inc2.getId());
        areaRepository.deleteById(areaA.getId());
        areaRepository.deleteById(areaB.getId());
        userRepository.deleteById(fmUser.getId());
        userRepository.deleteById(guardUser.getId());
        userRepository.deleteById(normalUser.getId());
    }

    private String bearer(User u) {
        return "Bearer " + jwtTokenProvider.generateToken(u);
    }

    @Test
    @DisplayName("V156: 2 tham số thời hạn xóa ảnh sự cố và ảnh mặt tài khoản đã nạp vào SystemConfigService")
    void v156RetentionConfigs_loadedWithDefaults() {
        systemConfigService.refreshCache();
        assertEquals(90, systemConfigService.getIntWithinBounds(ConfigKey.INCIDENT_IMAGE_RETENTION_DAYS));
        assertEquals(30, systemConfigService.getIntWithinBounds(ConfigKey.DELETED_USER_FACE_RETENTION_DAYS));
    }

    @Test
    @DisplayName("GET /api/incidents/search lọc theo người (họ tên / mã), khu vực, khoảng ngày và phân trang; GUARD & NORMAL_USER bị 403")
    void searchIncidents_filtersByPersonAreaTimeAndEnforcesRbac() throws Exception {
        // 1. Lọc theo họ tên người vi phạm trong 7 ngày mặc định (FM gọi được) + trả kèm mã người xử lý
        mockMvc.perform(get("/api/incidents/search")
                        .param("search", "Minh Khôi " + suffix)
                        .header("Authorization", bearer(fmUser)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.totalElements").value(1))
                .andExpect(jsonPath("$.data.content[0].id").value(inc1.getId().toString()))
                .andExpect(jsonPath("$.data.content[0].subjectFullName").value("Nguyễn Minh Khôi " + suffix))
                .andExpect(jsonPath("$.data.content[0].claimedByCode").value(guardUser.getUserCode()))
                .andExpect(jsonPath("$.data.content[0].resolvedByCode").value(guardUser.getUserCode()));

        // 1b. Bản ghi tạm "Đã gộp vào sự cố #..." bị ẩn khỏi Tra cứu sự cố khi lọc theo khu vực areaA
        mockMvc.perform(get("/api/incidents/search")
                        .param("areaId", areaA.getId().toString())
                        .header("Authorization", bearer(fmUser)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.totalElements").value(1))
                .andExpect(jsonPath("$.data.content[0].id").value(inc1.getId().toString()));

        // 2. Lọc theo khu vực areaB nhưng mặc định 7 ngày -> inc2 (10 ngày trước) không nằm trong 7 ngày
        mockMvc.perform(get("/api/incidents/search")
                        .param("areaId", areaB.getId().toString())
                        .header("Authorization", bearer(fmUser)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.totalElements").value(0));

        // 3. Mở rộng khoảng thời gian 15 ngày trước -> tìm thấy inc2 ở areaB
        OffsetDateTime from15d = OffsetDateTime.now().minusDays(15);
        OffsetDateTime toNow = OffsetDateTime.now().plusMinutes(5);
        mockMvc.perform(get("/api/incidents/search")
                        .param("areaId", areaB.getId().toString())
                        .param("from", from15d.toString())
                        .param("to", toNow.toString())
                        .header("Authorization", bearer(fmUser)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.totalElements").value(1))
                .andExpect(jsonPath("$.data.content[0].id").value(inc2.getId().toString()));

        // 4. Khoảng thời gian không hợp lệ (from > to) -> 400
        mockMvc.perform(get("/api/incidents/search")
                        .param("from", toNow.toString())
                        .param("to", from15d.toString())
                        .header("Authorization", bearer(fmUser)))
                .andExpect(status().isBadRequest());

        // 5. GUARD và NORMAL_USER đều bị chặn 403 ngay tầng filter (chỉ dành cho FM và ADMIN)
        mockMvc.perform(get("/api/incidents/search")
                        .header("Authorization", bearer(guardUser)))
                .andExpect(status().isForbidden());
        mockMvc.perform(get("/api/incidents/search")
                        .header("Authorization", bearer(normalUser)))
                .andExpect(status().isForbidden());
    }
}
