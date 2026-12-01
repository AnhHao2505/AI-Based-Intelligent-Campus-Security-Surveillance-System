package com.fa26se040.icss.service;

import com.fa26se040.icss.AbstractIntegrationTest;
import com.fa26se040.icss.dto.incident.IncidentDetailResponse;
import com.fa26se040.icss.dto.incident.IncidentEventDto;
import com.fa26se040.icss.entity.Area;
import com.fa26se040.icss.entity.Building;
import com.fa26se040.icss.entity.Camera;
import com.fa26se040.icss.entity.Floor;
import com.fa26se040.icss.entity.SecurityIncident;
import com.fa26se040.icss.entity.User;
import com.fa26se040.icss.enums.AreaLevel;
import com.fa26se040.icss.enums.CameraStatus;
import com.fa26se040.icss.enums.IncidentStatus;
import com.fa26se040.icss.enums.OperationalStatus;
import com.fa26se040.icss.enums.Role;
import com.fa26se040.icss.repository.AreaRepository;
import com.fa26se040.icss.repository.BuildingRepository;
import com.fa26se040.icss.repository.CameraRepository;
import com.fa26se040.icss.repository.FloorRepository;
import com.fa26se040.icss.repository.IncidentEscalationRepository;
import com.fa26se040.icss.repository.SecurityIncidentRepository;
import com.fa26se040.icss.repository.UserRepository;
import com.fa26se040.icss.security.JwtTokenProvider;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.stubbing.Answer;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.mock.mockito.SpyBean;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.messaging.simp.SimpMessagingTemplate;
import org.springframework.test.util.AopTestUtils;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mockingDetails;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Trên DB test thật:
 * <ul>
 *   <li>Cảnh báo WebSocket của ingest (kênh riêng bảo vệ, toà nhà, toàn cục) chỉ gửi sau commit, mỗi kênh đúng 1 lần;
 *       lúc gửi, sự cố đã thấy được từ một kết nối DB khác (đã commit).</li>
 *   <li>Lỗi DB ở bước phụ (tìm bảo vệ, lưu bản ghi leo thang) làm transaction rollback-only -> ingest ném lại đúng lỗi gốc
 *       (không thành UnexpectedRollbackException), không ai nhận cảnh báo; gửi lại cùng tin (như broker gửi lại khi
 *       consumer không ack) -> đúng 1 sự cố; gửi thêm lần nữa -> chống trùng event_id bỏ qua.</li>
 *   <li>Đóng sự cố với VERIFIED + FALSE_ALARM -> 400 INVALID_STATE, sự cố giữ CLAIMED.</li>
 * </ul>
 *
 * <p>Cách ép lỗi: lần gọi đầu trên luồng test của bước phụ chạy một TransactionTemplate (REQUIRED, tham gia transaction
 * ingest) ném lỗi mất kết nối DB (SQLState 08006) — đúng cơ chế Spring đánh dấu rollback-only khi repository tham gia
 * transaction gặp lỗi. Kênh riêng bảo vệ dùng một bảo vệ giả lập trả từ findAssignedGuardsAt (không cần dựng ca trực).
 * Tách class riêng vì @SpyBean tạo Spring context riêng. Tắt gọi ghi hình sang AI service (aiServiceUrl rỗng).</p>
 */
class SecurityIncidentAfterCommitIntegrationTest extends AbstractIntegrationTest {

    @SpyBean
    private IncidentRecipientResolver recipientResolver;
    @SpyBean
    private IncidentEscalationRepository escalationRepository;
    @SpyBean
    private SimpMessagingTemplate messagingTemplate;

    @Autowired
    private SecurityIncidentService incidentService;
    @Autowired
    private SecurityIncidentRepository incidentRepository;
    @Autowired
    private CameraRepository cameraRepository;
    @Autowired
    private AreaRepository areaRepository;
    @Autowired
    private BuildingRepository buildingRepository;
    @Autowired
    private FloorRepository floorRepository;
    @Autowired
    private UserRepository userRepository;
    @Autowired
    private PlatformTransactionManager transactionManager;
    @Autowired
    private JwtTokenProvider jwtTokenProvider;
    @Autowired
    private MockMvc mockMvc;
    @Autowired
    private JdbcTemplate jdbc;

    /** Một lần gửi WebSocket của sự cố test: kênh, id sự cố, số bản ghi đã commit thấy được lúc gửi. */
    private record Sent(String destination, UUID incidentId, int committedRowsAtSend) {
    }

    private final List<Sent> sent = new CopyOnWriteArrayList<>();
    private String suffix;
    private String eventIdPrefix;
    private Area area;
    private Camera camera;
    private User assignedGuard;
    private User claimingGuard;
    private Object originalAiServiceUrl;

    @BeforeEach
    void setUp() {
        suffix = UUID.randomUUID().toString().substring(0, 8);
        eventIdPrefix = "AFTER-COMMIT-" + suffix;
        Building building = buildingRepository.findByNameIgnoreCase("Tòa Beta")
                .orElseGet(() -> buildingRepository.save(Building.builder().name("Tòa Beta").build()));
        Floor floor = floorRepository.findByBuildingNameIgnoreCaseAndNameIgnoreCase("Tòa Beta", "Tầng 1")
                .orElseGet(() -> floorRepository.save(Floor.builder().building(building).name("Tầng 1").floorOrder(1).build()));
        area = areaRepository.save(Area.builder()
                .name("Phòng gửi sau commit " + suffix)
                .building("TOA_BETA")
                .floor("1")
                .floorEntity(floor)
                .areaLevel(AreaLevel.CONFIDENTIAL)
                .areaAccessLevel(2)
                .isActive(true)
                .version(0L)
                .build());
        camera = cameraRepository.save(Camera.builder()
                .cameraCode("CAM-AC-" + suffix)
                .name("Camera gửi sau commit " + suffix)
                .status(CameraStatus.ACTIVE)
                .operationalStatus(OperationalStatus.ONLINE)
                .area(area)
                .build());
        // Bảo vệ giả lập (không lưu DB): chỉ cần id để có kênh /topic/guards/{id}/alerts
        assignedGuard = User.builder()
                .id(UUID.randomUUID())
                .fullName("Bảo vệ phân công " + suffix)
                .email("ac-assigned-" + suffix + "@fpt.edu.vn")
                .role(Role.GUARD)
                .build();
        doReturn(List.of(assignedGuard)).when(recipientResolver).findAssignedGuardsAt(any());

        sent.clear();
        doAnswer(invocation -> {
            Object payload = invocation.getArgument(1);
            if (payload instanceof IncidentDetailResponse response && response.getEventId() != null
                    && response.getEventId().startsWith(eventIdPrefix)) {
                sent.add(new Sent(invocation.getArgument(0), response.getId(), committedRows(response.getEventId())));
            }
            return invocation.callRealMethod();
        }).when(messagingTemplate).convertAndSend(anyString(), any(Object.class));

        Object target = AopTestUtils.getUltimateTargetObject(incidentService);
        originalAiServiceUrl = ReflectionTestUtils.getField(target, "aiServiceUrl");
        ReflectionTestUtils.setField(target, "aiServiceUrl", "");
    }

    @AfterEach
    void cleanUp() {
        Object target = AopTestUtils.getUltimateTargetObject(incidentService);
        ReflectionTestUtils.setField(target, "aiServiceUrl", originalAiServiceUrl);
        jdbc.update("DELETE FROM security_incidents WHERE event_id LIKE ?", eventIdPrefix + "%");
        jdbc.update("DELETE FROM camera_access_logs WHERE camera_code = ?", camera.getCameraCode());
        cameraRepository.deleteById(camera.getId());
        areaRepository.deleteById(area.getId());
        if (claimingGuard != null) {
            userRepository.deleteById(claimingGuard.getId());
            claimingGuard = null;
        }
    }

    private IncidentEventDto event(String eventId) {
        return IncidentEventDto.builder()
                .eventId(eventId)
                .cameraCode(camera.getCameraCode())
                .eventType("UNAUTHORIZED_ENTRY")
                .details("Kiểm thử gửi sau commit")
                .build();
    }

    /** Đếm qua kết nối riêng (không dùng kết nối của transaction đang chạy): chỉ thấy bản ghi đã commit. */
    private int committedRows(String eventId) throws SQLException {
        try (Connection connection = dataSource.getConnection();
             PreparedStatement statement = connection.prepareStatement(
                     "SELECT count(*) FROM security_incidents WHERE event_id = ?")) {
            statement.setString(1, eventId);
            try (ResultSet rs = statement.executeQuery()) {
                rs.next();
                return rs.getInt(1);
            }
        }
    }

    private int countByEventId(String eventId) {
        return jdbc.queryForObject("SELECT count(*) FROM security_incidents WHERE event_id = ?", Integer.class, eventId);
    }

    private int countEscalations(String eventId) {
        return jdbc.queryForObject("SELECT count(*) FROM incident_escalations e JOIN security_incidents i ON i.id = e.incident_id"
                + " WHERE i.event_id = ?", Integer.class, eventId);
    }

    private long sentTo(String destinationPrefix) {
        return sent.stream().filter(s -> s.destination().startsWith(destinationPrefix)).count();
    }

    private static DataAccessResourceFailureException connectionLost() {
        return new DataAccessResourceFailureException("could not execute statement",
                new SQLException("An I/O error occurred while sending to the backend.", "08006"));
    }

    /**
     * Lần gọi đầu trên luồng test: như repository tham gia transaction ingest gặp lỗi DB (Spring đánh dấu rollback-only
     * rồi ném). Các lần sau: gọi thật (qua default answer của spy, dùng được cho cả spy lớp lẫn spy JDK proxy).
     */
    private Answer<Object> failOnceMarkingRollbackOnly(Object spy, RuntimeException failure, AtomicBoolean failed) {
        Answer<?> real = mockingDetails(spy).getMockCreationSettings().getDefaultAnswer();
        Thread testThread = Thread.currentThread();
        return invocation -> {
            if (Thread.currentThread() == testThread && failed.compareAndSet(false, true)) {
                return new TransactionTemplate(transactionManager).execute(status -> {
                    throw failure;
                });
            }
            return real.answer(invocation);
        };
    }

    private void assertAlertedExactlyOnceAfterCommit(IncidentDetailResponse response) {
        assertThat(sentTo("/topic/guards/" + assignedGuard.getId() + "/alerts")).isEqualTo(1);
        assertThat(sentTo("/topic/buildings/")).isEqualTo(1);
        assertThat(sentTo("/topic/security-alerts")).isEqualTo(1);
        assertThat(sent).hasSize(3);
        assertThat(sent).allSatisfy(s -> {
            assertThat(s.incidentId()).isEqualTo(response.getId());
            assertThat(s.committedRowsAtSend()).as("sự cố đã commit lúc gửi %s", s.destination()).isEqualTo(1);
        });
    }

    @Test
    @DisplayName("Commit -> cảnh báo bảo vệ / toà nhà / toàn cục gửi đúng 1 lần mỗi kênh, lúc gửi sự cố đã commit")
    void commit_alertsSentOncePerChannelAfterCommit() {
        String eventId = eventIdPrefix + "-OK";

        IncidentDetailResponse response = incidentService.ingestIncident(event(eventId));

        assertThat(countByEventId(eventId)).isEqualTo(1);
        assertAlertedExactlyOnceAfterCommit(response);
    }

    @Test
    @DisplayName("Lỗi DB khi tìm bảo vệ (rollback-only) -> ném lỗi gốc, 0 sự cố, không ai nhận cảnh báo; gửi lại -> đúng 1 sự cố")
    void rollbackOnlyErrorInRecipientLookup_noAlerts_thenRedeliveryCreatesExactlyOne() {
        String eventId = eventIdPrefix + "-LOOKUP";
        RuntimeException failure = connectionLost();
        AtomicBoolean failed = new AtomicBoolean();
        doAnswer(failOnceMarkingRollbackOnly(recipientResolver, failure, failed))
                .when(recipientResolver).findOnDutyGuards(any());

        // Trước đây: lỗi bị nuốt, cảnh báo vẫn gửi, commit ném UnexpectedRollbackException không kèm nguyên nhân
        assertThatThrownBy(() -> incidentService.ingestIncident(event(eventId))).isSameAs(failure);
        assertThat(failed).isTrue();
        assertThat(countByEventId(eventId)).isZero();
        assertThat(sent).isEmpty();

        // Broker gửi lại cùng tin
        IncidentDetailResponse response = incidentService.ingestIncident(event(eventId));
        assertThat(countByEventId(eventId)).isEqualTo(1);
        assertThat(countEscalations(eventId)).isEqualTo(1);
        assertAlertedExactlyOnceAfterCommit(response);

        // Gửi lại thêm lần nữa -> chống trùng event_id, không tạo thêm, không gửi thêm
        incidentService.ingestIncident(event(eventId));
        assertThat(countByEventId(eventId)).isEqualTo(1);
        assertThat(countEscalations(eventId)).isEqualTo(1);
        assertThat(sent).hasSize(3);
    }

    @Test
    @DisplayName("Lỗi DB khi lưu bản ghi leo thang (sau khi đã tìm bảo vệ) -> ném lỗi gốc, không ai nhận cảnh báo; gửi lại -> đúng 1 sự cố")
    void rollbackOnlyErrorInEscalationSave_noAlerts_thenRedeliveryCreatesExactlyOne() {
        String eventId = eventIdPrefix + "-ESC";
        RuntimeException failure = connectionLost();
        AtomicBoolean failed = new AtomicBoolean();
        doAnswer(failOnceMarkingRollbackOnly(escalationRepository, failure, failed))
                .when(escalationRepository).save(any());

        // Trước đây: kênh riêng bảo vệ đã gửi trước bước này, sự cố sau đó bị rollback
        assertThatThrownBy(() -> incidentService.ingestIncident(event(eventId))).isSameAs(failure);
        assertThat(failed).isTrue();
        assertThat(countByEventId(eventId)).isZero();
        assertThat(sent).isEmpty();

        IncidentDetailResponse response = incidentService.ingestIncident(event(eventId));
        assertThat(countByEventId(eventId)).isEqualTo(1);
        assertThat(countEscalations(eventId)).isEqualTo(1);
        assertAlertedExactlyOnceAfterCommit(response);
    }

    @Test
    @DisplayName("POST /api/incidents/{id}/resolve với VERIFIED + FALSE_ALARM -> 400 INVALID_STATE, sự cố giữ CLAIMED")
    void resolve_verifiedWithFalseAlarm_returns400() throws Exception {
        claimingGuard = userRepository.save(User.builder()
                .userCode("ACG-" + suffix)
                .fullName("Bảo vệ đóng sự cố " + suffix)
                .email("ac-guard-" + suffix + "@fpt.edu.vn")
                .role(Role.GUARD)
                .accessLevel(1)
                .isActive(true)
                .build());
        SecurityIncident claimed = incidentRepository.saveAndFlush(SecurityIncident.builder()
                .eventId(eventIdPrefix + "-RESOLVE")
                .cameraCode(camera.getCameraCode())
                .area(area)
                .building("TOA_BETA")
                .eventType("UNAUTHORIZED_PERSON")
                .detectedAt(OffsetDateTime.now())
                .status(IncidentStatus.CLAIMED)
                .claimedBy(claimingGuard)
                .claimedAt(OffsetDateTime.now())
                .version(0)
                .build());
        String token = jwtTokenProvider.generateToken(claimingGuard);

        mockMvc.perform(post("/api/incidents/" + claimed.getId() + "/resolve")
                        .header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"outcome\":\"VERIFIED\",\"resolutionCategory\":\"FALSE_ALARM\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.errorCode").value("INVALID_STATE"))
                .andExpect(jsonPath("$.message").value(org.hamcrest.Matchers.containsString("VERIFIED + FALSE_ALARM")));

        assertThat(jdbc.queryForObject("SELECT status FROM security_incidents WHERE id = ?", String.class, claimed.getId()))
                .isEqualTo("CLAIMED");
    }
}
