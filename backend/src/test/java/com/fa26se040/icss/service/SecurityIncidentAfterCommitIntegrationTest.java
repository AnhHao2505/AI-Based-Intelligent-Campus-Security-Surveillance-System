package com.fa26se040.icss.service;

import com.fa26se040.icss.AbstractIntegrationTest;
import com.fa26se040.icss.dto.audit.AuditActor;
import com.fa26se040.icss.dto.incident.IncidentDetailResponse;
import com.fa26se040.icss.dto.incident.IncidentEventDto;
import com.fa26se040.icss.dto.incident.IncidentResolveRequest;
import com.fa26se040.icss.entity.Area;
import com.fa26se040.icss.entity.Building;
import com.fa26se040.icss.entity.Camera;
import com.fa26se040.icss.entity.Floor;
import com.fa26se040.icss.entity.SecurityIncident;
import com.fa26se040.icss.entity.User;
import com.fa26se040.icss.enums.AreaLevel;
import com.fa26se040.icss.enums.AuditTargetType;
import com.fa26se040.icss.enums.CameraStatus;
import com.fa26se040.icss.enums.IncidentOutcome;
import com.fa26se040.icss.enums.IncidentResolutionCategory;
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
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.mockito.stubbing.Answer;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.mock.mockito.SpyBean;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.messaging.simp.SimpMessagingTemplate;
import org.springframework.security.access.AccessDeniedException;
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
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.nullable;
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
 *   <li>Claim / resolve: /topic/incidents/updates gửi đúng 1 lần sau commit, lúc gửi kết nối DB khác đã đọc được trạng thái
 *       mới; transaction rollback (transaction bên ngoài rollback, xung đột optimistic lock, không phải người nhận) thì
 *       không gửi.</li>
 * </ul>
 *
 * <p>Cách ép lỗi: lần gọi đầu trên luồng test của bước phụ chạy một TransactionTemplate (REQUIRED, tham gia transaction
 * ingest) ném lỗi mất kết nối DB (SQLState 08006) — đúng cơ chế Spring đánh dấu rollback-only khi repository tham gia
 * transaction gặp lỗi. Kênh riêng bảo vệ dùng một bảo vệ giả lập trả từ findAssignedGuardsAt (không cần dựng ca trực).
 * Tách class riêng vì @SpyBean tạo Spring context riêng. Tắt gọi ghi hình sang AI service (aiServiceUrl rỗng).
 * Audit SECURITY_INCIDENT của claim / resolve được bỏ qua (spy AuditService) để test không để lại bản ghi audit_logs
 * (bảng append-only), không ảnh hưởng thời điểm gửi đang kiểm.</p>
 */
class SecurityIncidentAfterCommitIntegrationTest extends AbstractIntegrationTest {

    private static final String UPDATES_TOPIC = "/topic/incidents/updates";

    @SpyBean
    private IncidentRecipientResolver recipientResolver;
    @SpyBean
    private IncidentEscalationRepository escalationRepository;
    @SpyBean
    private SimpMessagingTemplate messagingTemplate;
    @SpyBean
    private AuditService auditService;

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

    /** Một lần gửi /topic/incidents/updates của sự cố test: trạng thái trong payload và trạng thái đã commit lúc gửi. */
    private record Update(UUID incidentId, Object payloadStatus, Object claimedById, String committedStatusAtSend) {
    }

    private final List<Sent> sent = new CopyOnWriteArrayList<>();
    private final List<Update> updates = new CopyOnWriteArrayList<>();
    private final Set<UUID> testIncidentIds = ConcurrentHashMap.newKeySet();
    private final List<User> createdUsers = new CopyOnWriteArrayList<>();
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
        updates.clear();
        testIncidentIds.clear();
        doAnswer(invocation -> {
            Object payload = invocation.getArgument(1);
            if (payload instanceof IncidentDetailResponse response && response.getEventId() != null
                    && response.getEventId().startsWith(eventIdPrefix)) {
                sent.add(new Sent(invocation.getArgument(0), response.getId(), committedRows(response.getEventId())));
            } else if (UPDATES_TOPIC.equals(invocation.getArgument(0)) && payload instanceof Map<?, ?> map
                    && map.get("incidentId") instanceof UUID incidentId && testIncidentIds.contains(incidentId)) {
                updates.add(new Update(incidentId, map.get("status"), map.get("claimedById"), committedStatus(incidentId)));
            }
            return invocation.callRealMethod();
        }).when(messagingTemplate).convertAndSend(anyString(), any(Object.class));
        doReturn(null).when(auditService).record(eq(AuditTargetType.SECURITY_INCIDENT), any(), any(), any(), any(),
                any(), any(), any(), nullable(AuditActor.class));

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
        createdUsers.forEach(user -> userRepository.deleteById(user.getId()));
        createdUsers.clear();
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

    /** Trạng thái đọc qua kết nối riêng: chỉ thấy giá trị đã commit. */
    private String committedStatus(UUID incidentId) throws SQLException {
        try (Connection connection = dataSource.getConnection();
             PreparedStatement statement = connection.prepareStatement(
                     "SELECT status FROM security_incidents WHERE id = ?")) {
            statement.setObject(1, incidentId);
            try (ResultSet rs = statement.executeQuery()) {
                return rs.next() ? rs.getString(1) : null;
            }
        }
    }

    private User persistGuard(String tag) {
        User guard = userRepository.save(User.builder()
                .userCode("ACU-" + tag + "-" + suffix)
                .fullName("Bảo vệ " + tag + " " + suffix)
                .email("ac-" + tag.toLowerCase() + "-" + suffix + "@fpt.edu.vn")
                .role(Role.GUARD)
                .accessLevel(1)
                .isActive(true)
                .build());
        createdUsers.add(guard);
        return guard;
    }

    private SecurityIncident persistIncident(String tag, IncidentStatus status, User claimedBy) {
        SecurityIncident incident = incidentRepository.saveAndFlush(SecurityIncident.builder()
                .eventId(eventIdPrefix + "-" + tag)
                .cameraCode(camera.getCameraCode())
                .area(area)
                .building("TOA_BETA")
                .eventType("UNAUTHORIZED_PERSON")
                .detectedAt(OffsetDateTime.now())
                .status(status)
                .claimedBy(claimedBy)
                .claimedAt(claimedBy != null ? OffsetDateTime.now() : null)
                .version(0)
                .build());
        testIncidentIds.add(incident.getId());
        return incident;
    }

    private String dbStatus(UUID incidentId) {
        return jdbc.queryForObject("SELECT status FROM security_incidents WHERE id = ?", String.class, incidentId);
    }

    private static IncidentResolveRequest dismissAsFalseAlarm() {
        return IncidentResolveRequest.builder()
                .outcome(IncidentOutcome.DISMISSED)
                .resolutionCategory(IncidentResolutionCategory.FALSE_ALARM)
                .resolutionNotes("Kiểm thử gửi sau commit")
                .build();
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

    private static Stream<Arguments> forbiddenResolutionPairs() {
        return Stream.of(
                Arguments.of(IncidentOutcome.VERIFIED, IncidentResolutionCategory.FALSE_ALARM),
                Arguments.of(IncidentOutcome.VERIFIED, IncidentResolutionCategory.AUTHORIZED_EXCEPTION),
                Arguments.of(IncidentOutcome.DISMISSED, IncidentResolutionCategory.REMINDED_DISPERSED),
                Arguments.of(IncidentOutcome.DISMISSED, IncidentResolutionCategory.REPORT_FILED),
                Arguments.of(IncidentOutcome.DISMISSED, IncidentResolutionCategory.DETAINED_ESCALATED)
        );
    }

    private static Stream<Arguments> allowedResolutionPairs() {
        return Stream.of(
                Arguments.of(IncidentOutcome.VERIFIED, IncidentResolutionCategory.REMINDED_DISPERSED, "RESOLVED_VERIFIED"),
                Arguments.of(IncidentOutcome.VERIFIED, IncidentResolutionCategory.ESCORTED_OUT, "RESOLVED_VERIFIED"),
                Arguments.of(IncidentOutcome.VERIFIED, IncidentResolutionCategory.REPORT_FILED, "RESOLVED_VERIFIED"),
                Arguments.of(IncidentOutcome.VERIFIED, IncidentResolutionCategory.DETAINED_ESCALATED, "RESOLVED_VERIFIED"),
                Arguments.of(IncidentOutcome.VERIFIED, IncidentResolutionCategory.OTHER, "RESOLVED_VERIFIED"),
                Arguments.of(IncidentOutcome.DISMISSED, IncidentResolutionCategory.FALSE_ALARM, "RESOLVED_DISMISSED"),
                Arguments.of(IncidentOutcome.DISMISSED, IncidentResolutionCategory.AUTHORIZED_EXCEPTION, "RESOLVED_DISMISSED"),
                Arguments.of(IncidentOutcome.DISMISSED, IncidentResolutionCategory.ESCORTED_OUT, "RESOLVED_DISMISSED"),
                Arguments.of(IncidentOutcome.DISMISSED, IncidentResolutionCategory.OTHER, "RESOLVED_DISMISSED")
        );
    }

    @ParameterizedTest(name = "POST /api/incidents/'{id}'/resolve với {0} + {1} -> 400 INVALID_STATE")
    @MethodSource("forbiddenResolutionPairs")
    @DisplayName("POST /api/incidents/{id}/resolve với tổ hợp mâu thuẫn -> 400 INVALID_STATE, sự cố giữ CLAIMED")
    void resolve_forbiddenOutcomeAndCategory_returns400(
            IncidentOutcome outcome,
            IncidentResolutionCategory category
    ) throws Exception {
        User guard = persistGuard("RF-" + outcome.name() + "-" + category.name());
        SecurityIncident claimed = persistIncident("RF-" + outcome.name() + "-" + category.name(), IncidentStatus.CLAIMED, guard);
        String token = jwtTokenProvider.generateToken(guard);

        mockMvc.perform(post("/api/incidents/" + claimed.getId() + "/resolve")
                        .header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"outcome\":\"" + outcome.name() + "\",\"resolutionCategory\":\"" + category.name() + "\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.errorCode").value("INVALID_STATE"))
                .andExpect(jsonPath("$.message").value(org.hamcrest.Matchers.containsString(outcome.name() + " + " + category.name())));

        assertThat(dbStatus(claimed.getId())).isEqualTo("CLAIMED");
        assertThat(updates).isEmpty();
    }

    @ParameterizedTest(name = "POST /api/incidents/'{id}'/resolve với {0} + {1} -> 200 {2}")
    @MethodSource("allowedResolutionPairs")
    @DisplayName("POST /api/incidents/{id}/resolve với tổ hợp hợp lệ -> 200 OK và đóng được sự cố")
    void resolve_allowedOutcomeAndCategory_returns200(
            IncidentOutcome outcome,
            IncidentResolutionCategory category,
            String expectedDbStatus
    ) throws Exception {
        User guard = persistGuard("RA-" + outcome.name() + "-" + category.name());
        SecurityIncident claimed = persistIncident("RA-" + outcome.name() + "-" + category.name(), IncidentStatus.CLAIMED, guard);
        String token = jwtTokenProvider.generateToken(guard);

        mockMvc.perform(post("/api/incidents/" + claimed.getId() + "/resolve")
                        .header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"outcome\":\"" + outcome.name() + "\",\"resolutionCategory\":\"" + category.name() + "\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value(expectedDbStatus))
                .andExpect(jsonPath("$.data.outcome").value(outcome.name()))
                .andExpect(jsonPath("$.data.resolutionCategory").value(category.name()));

        assertThat(dbStatus(claimed.getId())).isEqualTo(expectedDbStatus);
    }

    @Test
    @DisplayName("Claim commit -> /topic/incidents/updates gửi đúng 1 lần, lúc gửi kết nối khác đã đọc được CLAIMED")
    void claim_commit_updateSentOnceAfterCommit() {
        User guard = persistGuard("CLAIM");
        SecurityIncident incident = persistIncident("CLAIM", IncidentStatus.NEW, null);
        doReturn(true).when(recipientResolver).isGuardOnShift(any(), any());

        incidentService.claimIncident(incident.getId(), guard.getEmail());

        assertThat(updates).containsExactly(new Update(incident.getId(), "CLAIMED", guard.getId(), "CLAIMED"));
    }

    @Test
    @DisplayName("Claim trong transaction bên ngoài bị rollback -> không gửi cập nhật, sự cố vẫn NEW")
    void claim_outerTransactionRolledBack_sendsNothing() {
        User guard = persistGuard("CLAIMRB");
        SecurityIncident incident = persistIncident("CLAIMRB", IncidentStatus.NEW, null);
        doReturn(true).when(recipientResolver).isGuardOnShift(any(), any());

        new TransactionTemplate(transactionManager).executeWithoutResult(status -> {
            incidentService.claimIncident(incident.getId(), guard.getEmail());
            status.setRollbackOnly();
        });

        assertThat(updates).isEmpty();
        assertThat(dbStatus(incident.getId())).isEqualTo("NEW");
    }

    @Test
    @DisplayName("Hai bảo vệ claim cùng lúc -> người thua vấp OptimisticLockingFailureException, chỉ người thắng được gửi cập nhật")
    void claim_optimisticLockConflict_onlyWinnerUpdateSent() throws Exception {
        User winner = persistGuard("WIN");
        User loser = persistGuard("LOSE");
        SecurityIncident incident = persistIncident("RACE", IncidentStatus.NEW, null);
        doReturn(true).when(recipientResolver).isGuardOnShift(any(), any());

        CountDownLatch winnerFlushed = new CountDownLatch(1);
        ExecutorService pool = Executors.newSingleThreadExecutor();
        try {
            // Người thắng claim trong transaction còn mở: dòng sự cố đã đổi version nhưng chưa commit
            Future<?> winnerTx = pool.submit(() -> new TransactionTemplate(transactionManager).executeWithoutResult(status -> {
                incidentService.claimIncident(incident.getId(), winner.getEmail());
                winnerFlushed.countDown();
                try {
                    // Đủ lâu để người thua đọc NEW rồi chờ trên UPDATE ... WHERE version = 0
                    Thread.sleep(1500);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }));
            assertThat(winnerFlushed.await(30, TimeUnit.SECONDS)).isTrue();

            // "vừa được tiếp nhận" chỉ có ở nhánh catch OptimisticLockingFailureException của claimIncident
            assertThatThrownBy(() -> incidentService.claimIncident(incident.getId(), loser.getEmail()))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("vừa được tiếp nhận");
            winnerTx.get(30, TimeUnit.SECONDS);
        } finally {
            pool.shutdownNow();
        }

        assertThat(updates).containsExactly(new Update(incident.getId(), "CLAIMED", winner.getId(), "CLAIMED"));
    }

    @Test
    @DisplayName("Resolve commit -> /topic/incidents/updates gửi đúng 1 lần, lúc gửi kết nối khác đã đọc được RESOLVED_DISMISSED")
    void resolve_commit_updateSentOnceAfterCommit() {
        User guard = persistGuard("RES");
        SecurityIncident incident = persistIncident("RES", IncidentStatus.CLAIMED, guard);

        incidentService.resolveIncident(incident.getId(), dismissAsFalseAlarm(), guard.getEmail());

        assertThat(updates).containsExactly(new Update(incident.getId(), "RESOLVED_DISMISSED", null, "RESOLVED_DISMISSED"));
    }

    @Test
    @DisplayName("Resolve trong transaction bên ngoài bị rollback -> không gửi cập nhật, sự cố vẫn CLAIMED")
    void resolve_outerTransactionRolledBack_sendsNothing() {
        User guard = persistGuard("RESRB");
        SecurityIncident incident = persistIncident("RESRB", IncidentStatus.CLAIMED, guard);

        new TransactionTemplate(transactionManager).executeWithoutResult(status -> {
            incidentService.resolveIncident(incident.getId(), dismissAsFalseAlarm(), guard.getEmail());
            status.setRollbackOnly();
        });

        assertThat(updates).isEmpty();
        assertThat(dbStatus(incident.getId())).isEqualTo("CLAIMED");
    }

    @Test
    @DisplayName("Resolve bởi bảo vệ không phải người nhận -> AccessDeniedException, không gửi cập nhật")
    void resolve_byNonClaimer_accessDenied_sendsNothing() {
        User claimer = persistGuard("OWNER");
        User other = persistGuard("OTHER");
        SecurityIncident incident = persistIncident("DENIED", IncidentStatus.CLAIMED, claimer);

        assertThatThrownBy(() -> incidentService.resolveIncident(incident.getId(), dismissAsFalseAlarm(), other.getEmail()))
                .isInstanceOf(AccessDeniedException.class);

        assertThat(updates).isEmpty();
        assertThat(dbStatus(incident.getId())).isEqualTo("CLAIMED");
    }
}
