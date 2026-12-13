package com.fa26se040.icss.service;

import com.fa26se040.icss.AbstractIntegrationTest;
import com.fa26se040.icss.dto.accessdecision.CheckCameraEntryResponse;
import com.fa26se040.icss.dto.audit.AuditActor;
import com.fa26se040.icss.dto.incident.IncidentDetailResponse;
import com.fa26se040.icss.dto.incident.IncidentEventDto;
import com.fa26se040.icss.dto.incident.IncidentResolveRequest;
import com.fa26se040.icss.entity.Area;
import com.fa26se040.icss.entity.Building;
import com.fa26se040.icss.entity.Camera;
import com.fa26se040.icss.entity.CameraAccessLog;
import com.fa26se040.icss.entity.Floor;
import com.fa26se040.icss.entity.SecurityIncident;
import com.fa26se040.icss.entity.User;
import com.fa26se040.icss.enums.AccessResult;
import com.fa26se040.icss.enums.AccessSource;
import com.fa26se040.icss.enums.AuditAction;
import com.fa26se040.icss.enums.AreaLevel;
import com.fa26se040.icss.enums.AuditTargetType;
import com.fa26se040.icss.enums.CameraStatus;
import com.fa26se040.icss.enums.ConfigKey;
import com.fa26se040.icss.enums.FalseAlarmReason;
import com.fa26se040.icss.enums.IncidentOutcome;
import com.fa26se040.icss.enums.IncidentResolutionCategory;
import com.fa26se040.icss.enums.IncidentStatus;
import com.fa26se040.icss.enums.OnSiteCrosscheck;
import com.fa26se040.icss.enums.OnSiteManualReason;
import com.fa26se040.icss.enums.OnSiteMethod;
import com.fa26se040.icss.enums.OperationalStatus;
import com.fa26se040.icss.enums.Role;
import com.fa26se040.icss.repository.AreaRepository;
import com.fa26se040.icss.repository.CameraAccessLogRepository;
import com.fa26se040.icss.repository.BuildingRepository;
import com.fa26se040.icss.repository.CameraRepository;
import com.fa26se040.icss.repository.FloorRepository;
import com.fa26se040.icss.repository.SecurityIncidentRepository;
import com.fa26se040.icss.repository.UserRepository;
import com.fa26se040.icss.security.JwtTokenProvider;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.eclipse.paho.client.mqttv3.MqttMessage;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.boot.test.mock.mockito.SpyBean;
import org.springframework.core.io.ClassPathResource;
import org.mockito.ArgumentCaptor;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.messaging.simp.SimpMessagingTemplate;
import org.springframework.test.util.AopTestUtils;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.charset.StandardCharsets;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.nullable;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

/**
 * G2: xác minh tại chỗ cho sự cố SUSPICIOUS_MOVING_OBJECT trên DB test thật.
 * Sự cố CLAIMED được dựng thẳng bằng repository (không phụ thuộc ca trực); requires_on_site lúc tạo kiểm qua ingest.
 * Audit SECURITY_INCIDENT được chặn ở spy AuditService (bảng audit_logs append-only), chỉ kiểm có gọi.
 * Tắt gọi ghi hình sang AI service (aiServiceUrl rỗng).
 */
class IncidentOnSiteIntegrationTest extends AbstractIntegrationTest {

    @SpyBean
    private AuditService auditService;
    @SpyBean
    private SimpMessagingTemplate messagingTemplate;
    /** Không gọi MinIO thật: ảnh xác nhận "lưu" vào bucket bằng chứng giả lập. */
    @MockBean
    private MinioStorageService minioStorageService;
    /**
     * Job nền CameraService.syncLiveOperationalStatuses (@Scheduled 15 s, không tắt được bằng cấu hình) lật camera test
     * sang OFFLINE giữa chừng -> đối chiếu ra CAMERA_OFFLINE ngẫu nhiên. Spy để tắt job đó trong lớp test này.
     */
    @org.springframework.boot.test.mock.mockito.SpyBean
    private CameraService cameraService;
    /** Job dọn file mồ côi xoá object qua MinioClient trực tiếp. */
    @MockBean
    private io.minio.MinioClient minioClient;

    @Autowired private SecurityIncidentService incidentService;
    @Autowired private com.fa26se040.icss.consumer.SecurityIncidentMqttConsumer mqttConsumer;
    @Autowired private AccessDecisionService accessDecisionService;
    @Autowired private IncidentOnSiteService onSiteService;
    @Autowired private CameraAccessLogRepository accessLogRepository;
    @SpyBean private SystemConfigService systemConfigService;
    @Autowired private PlatformTransactionManager transactionManager;
    @Autowired private RecordingRetentionService recordingRetentionService;
    @Autowired private com.fa26se040.icss.repository.GuardShiftRepository guardShiftRepository;
    @Autowired private com.fa26se040.icss.scheduler.IncidentOnSiteEscalationJob onSiteEscalationJob;
    @Autowired private SecurityIncidentRepository incidentRepository;
    @Autowired private CameraRepository cameraRepository;
    @Autowired private AreaRepository areaRepository;
    @Autowired private BuildingRepository buildingRepository;
    @Autowired private FloorRepository floorRepository;
    @Autowired private UserRepository userRepository;
    @Autowired private JwtTokenProvider jwtTokenProvider;
    @Autowired private MockMvc mockMvc;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private ObjectMapper objectMapper;

    private static final String EVIDENCE_BUCKET = "security-evidence";
    private static final String ORIGINAL_NOTES = "Phát hiện vật thể chuyển động bất thường";
    private static final byte[] JPEG = {(byte) 0xFF, (byte) 0xD8, (byte) 0xFF, (byte) 0xE0,
            0, 16, 'J', 'F', 'I', 'F', (byte) 0xFF, (byte) 0xD9};

    private String suffix;
    private String eventIdPrefix;
    private Floor floor;
    private final List<Area> areas = new ArrayList<>();
    private final List<Camera> cameras = new ArrayList<>();
    private final List<User> users = new ArrayList<>();
    private Object originalAiServiceUrl;

    @BeforeEach
    void setUp() {
        org.mockito.Mockito.doNothing().when(cameraService).syncLiveOperationalStatuses();
        suffix = UUID.randomUUID().toString().substring(0, 8);
        eventIdPrefix = "G2-" + suffix;
        Building building = buildingRepository.findByNameIgnoreCase("Tòa Beta")
                .orElseGet(() -> buildingRepository.save(Building.builder().name("Tòa Beta").build()));
        floor = floorRepository.findByBuildingNameIgnoreCaseAndNameIgnoreCase("Tòa Beta", "Tầng 1")
                .orElseGet(() -> floorRepository.save(Floor.builder().building(building).name("Tầng 1").floorOrder(1).build()));
        doReturn(null).when(auditService).record(eq(AuditTargetType.SECURITY_INCIDENT), any(), any(), any(), any(),
                any(), any(), any(), nullable(AuditActor.class));
        when(minioStorageService.getEvidenceBucket()).thenReturn(EVIDENCE_BUCKET);
        Object target = AopTestUtils.getUltimateTargetObject(incidentService);
        originalAiServiceUrl = ReflectionTestUtils.getField(target, "aiServiceUrl");
        ReflectionTestUtils.setField(target, "aiServiceUrl", "");
    }

    @AfterEach
    void cleanUp() {
        Object target = AopTestUtils.getUltimateTargetObject(incidentService);
        ReflectionTestUtils.setField(target, "aiServiceUrl", originalAiServiceUrl);
        jdbc.update("DELETE FROM security_incidents WHERE event_id LIKE ?", eventIdPrefix + "%");
        for (Camera camera : cameras) {
            jdbc.update("DELETE FROM security_incidents WHERE camera_code = ?", camera.getCameraCode());
            jdbc.update("DELETE FROM camera_access_logs WHERE camera_code = ?", camera.getCameraCode());
            cameraRepository.deleteById(camera.getId());
        }
        // test release ghi audit thật (append-only): gỡ trigger tạm để dọn dòng của user test, như IncidentDispatchIntegrationTest
        jdbc.execute("ALTER TABLE audit_logs DISABLE TRIGGER trg_audit_logs_append_only");
        try {
            for (User user : users) {
                jdbc.update("DELETE FROM audit_logs WHERE changed_by = ? OR subject_user_id = ?", user.getId(), user.getId());
                jdbc.update("DELETE FROM notifications WHERE recipient_id = ?", user.getId());
                jdbc.update("DELETE FROM incident_dispatch_offers WHERE guard_id = ?", user.getId());
                jdbc.update("DELETE FROM guard_shifts WHERE guard_id = ?", user.getId());
            }
            for (Area area : areas) {
                jdbc.update("DELETE FROM audit_logs WHERE area_id = ?", area.getId());
            }
        } finally {
            jdbc.execute("ALTER TABLE audit_logs ENABLE TRIGGER trg_audit_logs_append_only");
        }
        areas.forEach(area -> areaRepository.deleteById(area.getId()));
        users.forEach(user -> userRepository.deleteById(user.getId()));
        areas.clear();
        cameras.clear();
        users.clear();
    }

    @Test
    @DisplayName("V183 (G2) đã áp: cột requires_on_site, 3 khoá cấu hình nhóm INCIDENT (13–15), audit CONFIRM_ON_SITE, ON_SITE_ARRIVED_CAMERA, REVOKE, bảng incident_related_events, phần G2-B (index, UNIQUE lời mời đang chờ)")
    void migrationV183_applied() {
        assertThat(jdbc.queryForObject("SELECT count(*) FROM flyway_schema_history WHERE version = '183' "
                + "AND script = 'V183__g2_onsite_verification.sql' AND success", Integer.class)).isEqualTo(1);
        assertThat(jdbc.queryForList("SELECT config_key || ':' || display_order FROM system_configurations "
                + "WHERE config_group = 'INCIDENT' AND config_key LIKE 'ONSITE_%' ORDER BY display_order", String.class))
                .containsExactly("ONSITE_ARRIVAL_DEADLINE_MINUTES:13", "ONSITE_CROSSCHECK_SECONDS:14", "ONSITE_IMAGE_MAX_MB:15");
        assertThat(jdbc.queryForObject("""
                SELECT count(*) FROM system_configurations
                WHERE config_key = 'ONSITE_IMAGE_MAX_MB' AND config_value = '10' AND data_type = 'INTEGER'
                    AND min_value = 1 AND max_value = 50 AND editable = true
                """, Integer.class)).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM audit_event_types WHERE target_type = 'SECURITY_INCIDENT' "
                + "AND action IN ('CONFIRM_ON_SITE', 'ON_SITE_ARRIVED_CAMERA', 'REVOKE')", Integer.class)).isEqualTo(3);
        // G2-B gộp vào V183: không còn bản G2-B riêng ở V185 / V186 (V184 là ngưỡng phát hiện động vật của AI Profile,
        // V185 / V186 là công tắc động vật / hoá trang và công tắc "Chạy AI" của cài đặt phát hiện camera);
        // index job quá hạn, UNIQUE một phần cho lời mời đang chờ
        assertThat(jdbc.queryForObject("SELECT count(*) FROM flyway_schema_history WHERE version IN ('185', '186') "
                + "AND description NOT IN ('camera detection animal disguised switches', "
                + "'camera detection ai switch and backfill')", Integer.class)).isZero();
        assertThat(jdbc.queryForList("SELECT indexname FROM pg_indexes WHERE indexname IN "
                + "('idx_security_incidents_onsite_arrival_due', 'uq_incident_dispatch_offers_pending') ORDER BY indexname",
                String.class)).containsExactly("idx_security_incidents_onsite_arrival_due", "uq_incident_dispatch_offers_pending");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM pg_constraint WHERE conname = 'uq_incident_dispatch_offers'",
                Integer.class)).isZero();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM pg_indexes WHERE indexname = 'idx_audit_logs_onsite_image_key'",
                Integer.class)).isEqualTo(1);
    }

    @Test
    void migrationV183_backfillsOnlyOpenG2IncidentsInHighlyConfidentialAreas() throws Exception {
        Camera high = camera(AreaLevel.HIGHLY_CONFIDENTIAL);
        Camera lower = camera(AreaLevel.CONFIDENTIAL);
        User guard = guard("Backfill");
        SecurityIncident openObject = claimedG2(high, guard, false);
        SecurityIncident openAnimal = claimedIncident(high, guard, false, "ANIMAL_INTRUSION");
        jdbc.update("UPDATE security_incidents SET status = 'NEW', claimed_by = NULL, claimed_at = NULL WHERE id = ?",
                openAnimal.getId());
        SecurityIncident lowAnimal = claimedIncident(lower, guard, false, "ANIMAL_INTRUSION");
        SecurityIncident otherType = claimedIncident(high, guard, false, "UNKNOWN_PERSON");
        SecurityIncident closedObject = claimedG2(high, guard, false);
        assertThat(resolve(closedObject.getId(), guard, dismiss(FalseAlarmReason.OTHER)).getResponse().getStatus()).isEqualTo(200);

        String migration = new ClassPathResource("db/migration/V183__g2_onsite_verification.sql")
                .getContentAsString(StandardCharsets.UTF_8);
        var backfill = Pattern.compile("(?m)^UPDATE security_incidents\\b[^;]+;").matcher(migration);
        assertThat(backfill.find()).isTrue();
        new TransactionTemplate(transactionManager).executeWithoutResult(status -> {
            jdbc.execute(backfill.group());
            assertThat(requiresOnSite(openObject.getEventId())).isTrue();
            assertThat(requiresOnSite(openAnimal.getEventId())).isTrue();
            assertThat(requiresOnSite(lowAnimal.getEventId())).isFalse();
            assertThat(requiresOnSite(otherType.getEventId())).isFalse();
            assertThat(requiresOnSite(closedObject.getEventId())).isFalse();
            status.setRollbackOnly();
        });
    }

    // ------------------------------------------------------------------ TC-G2-01..03

    @Test
    @DisplayName("TC-G2-01: sự cố vật thể khu cấp 2, bác bỏ FALSE_ALARM có lý do -> RESOLVED_DISMISSED, lưu false_alarm_reason; thiếu lý do -> 400 VALIDATION_ERROR { falseAlarmReason }")
    void level2_dismissFalseAlarm_requiresReason() throws Exception {
        Camera camera = camera(AreaLevel.CONFIDENTIAL);
        User guard = guard("A");
        SecurityIncident incident = claimedG2(camera, guard, false);

        MvcResult missing = resolve(incident.getId(), guard, dismiss(null));
        assertThat(missing.getResponse().getStatus()).isEqualTo(400);
        assertThat(body(missing)).contains("\"errorCode\":\"VALIDATION_ERROR\"").contains("\"falseAlarmReason\"");
        assertThat(dbStatus(incident.getId())).isEqualTo("CLAIMED");

        MvcResult ok = resolve(incident.getId(), guard, dismiss(FalseAlarmReason.ANIMAL));
        assertThat(ok.getResponse().getStatus()).as(body(ok)).isEqualTo(200);
        assertThat(dbStatus(incident.getId())).isEqualTo("RESOLVED_DISMISSED");
        assertThat(jdbc.queryForObject("SELECT false_alarm_reason FROM security_incidents WHERE id = ?", String.class,
                incident.getId())).isEqualTo("ANIMAL");
    }

    @Test
    @DisplayName("TC-G2-02: sự cố vật thể khu cấp 2, xác nhận có sự cố (VERIFIED) không cần đến nơi -> RESOLVED_VERIFIED")
    void level2_verify_withoutOnSite() throws Exception {
        Camera camera = camera(AreaLevel.CONFIDENTIAL);
        User guard = guard("B");
        SecurityIncident incident = claimedG2(camera, guard, false);

        MvcResult ok = resolve(incident.getId(), guard, IncidentResolveRequest.builder()
                .outcome(IncidentOutcome.VERIFIED)
                .resolutionCategory(IncidentResolutionCategory.REPORT_FILED)
                .resolutionNotes("Kiểm thử G2 xác nhận từ xa")
                .build());
        assertThat(ok.getResponse().getStatus()).as(body(ok)).isEqualTo(200);
        assertThat(dbStatus(incident.getId())).isEqualTo("RESOLVED_VERIFIED");
        assertThat(jdbc.queryForObject("SELECT false_alarm_reason FROM security_incidents WHERE id = ?", String.class,
                incident.getId())).isNull();
    }

    @Test
    @DisplayName("TC-G2-03: ingest sự cố vật thể khu cấp 3 -> requires_on_site; cấp 2 -> không; resolve trước khi đến nơi -> 409 INCIDENT_ONSITE_REQUIRED")
    void level3_resolveBeforeArrival_conflict() throws Exception {
        Camera level3 = camera(AreaLevel.HIGHLY_CONFIDENTIAL);
        Camera level2 = camera(AreaLevel.CONFIDENTIAL);
        incidentService.ingestIncident(event(level3, "L3", "SUSPICIOUS_MOVING_OBJECT"));
        incidentService.ingestIncident(event(level2, "L2", "SUSPICIOUS_MOVING_OBJECT"));
        incidentService.ingestIncident(event(level3, "L3-PERSON", "UNKNOWN_PERSON"));
        assertThat(requiresOnSite(eventIdPrefix + "-L3")).isTrue();
        assertThat(requiresOnSite(eventIdPrefix + "-L2")).isFalse();
        assertThat(requiresOnSite(eventIdPrefix + "-L3-PERSON")).isFalse();

        User guard = guard("C");
        UUID id = incidentRepository.findByEventId(eventIdPrefix + "-L3").orElseThrow().getId();
        jdbc.update("UPDATE security_incidents SET status = 'CLAIMED', claimed_by = ?, claimed_at = now() WHERE id = ?",
                guard.getId(), id);

        MvcResult conflict = resolve(id, guard, dismiss(FalseAlarmReason.LIGHTING));
        assertThat(conflict.getResponse().getStatus()).isEqualTo(409);
        assertThat(body(conflict)).contains("\"errorCode\":\"INCIDENT_ONSITE_REQUIRED\"");
        assertThat(dbStatus(id)).isEqualTo("CLAIMED");
    }

    // ------------------------------------------------------------------ TC-G2-04

    @Test
    @DisplayName("TC-G2-04: khu cấp 3, camera nhận ra bảo vệ đang giữ sự cố (INCIDENT_RESPONSE) -> on_site_at, CAMERA, audit ON_SITE_ARRIVED_CAMERA (SYSTEM), realtime; bảo vệ khác không ghi; sau đó resolve được")
    void level3_cameraRecognisesGuard_thenResolve() throws Exception {
        Camera camera = camera(AreaLevel.HIGHLY_CONFIDENTIAL);
        User holder = guard("D");
        User other = guard("E");
        SecurityIncident incident = claimedG2(camera, holder, true);
        // bảo vệ khác cũng đang giữ một sự cố (người) ở khu này -> có INCIDENT_RESPONSE nhưng không phải sự cố G2 của mình
        SecurityIncident personIncident = claimedG2(camera, other, false);
        jdbc.update("UPDATE security_incidents SET event_type = 'UNKNOWN_PERSON' WHERE id = ?", personIncident.getId());

        CheckCameraEntryResponse otherEntry = accessDecisionService.checkCameraEntry(camera.getCameraCode(),
                other.getUserCode(), OffsetDateTime.now());
        assertThat(otherEntry.getSource()).isEqualTo(AccessSource.INCIDENT_RESPONSE);
        assertThat(onSiteAt(incident.getId())).isNull();

        CheckCameraEntryResponse entry = accessDecisionService.checkCameraEntry(camera.getCameraCode(),
                holder.getUserCode(), OffsetDateTime.now());
        assertThat(entry.isAllowed()).isTrue();
        assertThat(entry.getSource()).isEqualTo(AccessSource.INCIDENT_RESPONSE);

        Map<String, Object> row = jdbc.queryForMap("SELECT on_site_at, on_site_by, on_site_method, resolution_notes, version "
                + "FROM security_incidents WHERE id = ?", incident.getId());
        assertThat(row.get("on_site_at")).isNotNull();
        assertThat(row.get("on_site_by")).isEqualTo(holder.getId());
        assertThat(row.get("on_site_method")).isEqualTo("CAMERA");
        // không nối ghi chú vào resolution_notes; chi tiết sự cố đọc cột on_site_*
        assertThat(row.get("resolution_notes")).isEqualTo(ORIGINAL_NOTES);
        IncidentDetailResponse detail = detail(incident.getId());
        assertThat(detail.getOnSiteMethod()).isEqualTo(OnSiteMethod.CAMERA);
        assertThat(detail.getOnSiteAt()).isNotNull();
        assertThat(detail.getOnSiteByName()).isEqualTo(holder.getFullName());
        assertThat(detail.isRequiresOnSite()).isTrue();
        assertThat(((Number) row.get("version")).intValue()).isEqualTo(1);
        verify(messagingTemplate).convertAndSend(eq("/topic/incidents/updates"), argThat((Object p) -> p instanceof Map<?, ?> m
                && incident.getId().equals(m.get("incidentId")) && "CAMERA".equals(m.get("onSiteMethod"))));

        // audit ON_SITE_ARRIVED_CAMERA, actor SYSTEM, đúng một lần
        verify(auditService).record(eq(AuditTargetType.SECURITY_INCIDENT), eq(AuditAction.ON_SITE_ARRIVED_CAMERA),
                eq(incident.getId().toString()), any(), argThat((User u) -> u != null && holder.getId().equals(u.getId())),
                any(), any(), any(),
                argThat((AuditActor a) -> a != null && "SYSTEM".equals(a.getActorType()) && a.getUser() == null
                        && "G2_CAMERA_ARRIVAL".equals(a.getActorSource())));

        // lần nhận diện sau không ghi lại, không audit lại
        Object firstAt = row.get("on_site_at");
        accessDecisionService.checkCameraEntry(camera.getCameraCode(), holder.getUserCode(), OffsetDateTime.now());
        assertThat(onSiteAt(incident.getId())).isEqualTo(firstAt);
        verify(auditService, org.mockito.Mockito.times(1)).record(eq(AuditTargetType.SECURITY_INCIDENT),
                eq(AuditAction.ON_SITE_ARRIVED_CAMERA), any(), any(), any(), any(), any(), any(), nullable(AuditActor.class));

        MvcResult ok = resolve(incident.getId(), holder, dismiss(FalseAlarmReason.HANGING_OBJECT));
        assertThat(ok.getResponse().getStatus()).as(body(ok)).isEqualTo(200);
        assertThat(dbStatus(incident.getId())).isEqualTo("RESOLVED_DISMISSED");
    }

    // ------------------------------------------------------------------ TC-G2-05

    @Test
    @DisplayName("TC-G2-05: xác nhận đến nơi thủ công kèm ảnh -> MANUAL, lưu object key (không trả link), audit CONFIRM_ON_SITE; đối chiếu PERSON_SEEN / NO_PERSON / CAMERA_OFFLINE; thiếu ảnh, sai ảnh, gửi lại -> lỗi")
    void manualConfirmation_withImageAndCrosscheck() throws Exception {
        Camera camera = camera(AreaLevel.HIGHLY_CONFIDENTIAL);
        User guard = guard("F");

        // a. có người trong cửa sổ đối chiếu (camera ghi nhận người lạ 10 s trước) -> PERSON_SEEN ngay
        SecurityIncident seen = claimedG2(camera, guard, true);
        accessLogRepository.save(CameraAccessLog.builder().cameraCode(camera.getCameraCode()).area(camera.getArea())
                .userCode("UNKNOWN").fullName("Người lạ").accessResult(AccessResult.UNKNOWN_PERSON)
                .loggedAt(OffsetDateTime.now().minusSeconds(10)).build());

        MvcResult missing = onSite(seen.getId(), guard, null, "FACE_COVERED");
        assertThat(missing.getResponse().getStatus()).isEqualTo(400);
        assertThat(body(missing)).contains("\"errorCode\":\"VALIDATION_ERROR\"").contains("\"image\"");
        MvcResult png = onSite(seen.getId(), guard, new byte[]{(byte) 0x89, 'P', 'N', 'G'}, "FACE_COVERED");
        assertThat(png.getResponse().getStatus()).isEqualTo(400);
        // reason bắt buộc: thiếu hoặc ngoài danh sách -> VALIDATION_ERROR { reason }, không lưu ảnh, không ghi gì
        for (String badReason : new String[]{null, " ", "SLEEPING"}) {
            MvcResult noReason = onSite(seen.getId(), guard, JPEG, badReason);
            assertThat(noReason.getResponse().getStatus()).as(String.valueOf(badReason)).isEqualTo(400);
            assertThat(body(noReason)).contains("\"errorCode\":\"VALIDATION_ERROR\"").contains("\"reason\"");
        }
        verify(minioStorageService, never()).uploadStagingObject(any(), any(), any(), any());
        assertThat(onSiteAt(seen.getId())).isNull();

        MvcResult ok = onSite(seen.getId(), guard, JPEG, "FACE_COVERED");
        assertThat(ok.getResponse().getStatus()).as(body(ok)).isEqualTo(200);
        assertThat(body(ok)).contains("\"onSiteMethod\":\"MANUAL\"").contains("\"onSiteCrosscheck\":\"PERSON_SEEN\"")
                .doesNotContain("http://");
        Map<String, Object> row = jdbc.queryForMap("SELECT on_site_at, on_site_by, on_site_method, on_site_manual_reason, "
                + "on_site_manual_image_key, on_site_crosscheck, resolution_notes FROM security_incidents WHERE id = ?", seen.getId());
        assertThat(row.get("on_site_by")).isEqualTo(guard.getId());
        assertThat(row.get("on_site_method")).isEqualTo("MANUAL");
        assertThat(row.get("on_site_manual_reason")).isEqualTo("FACE_COVERED");
        assertThat((String) row.get("on_site_manual_image_key")).matches(onsiteKeyPattern(seen.getId()));
        assertThat(row.get("on_site_crosscheck")).isEqualTo("PERSON_SEEN");
        assertThat(row.get("resolution_notes")).isEqualTo(ORIGINAL_NOTES);
        IncidentDetailResponse manualDetail = detail(seen.getId());
        assertThat(manualDetail.getOnSiteMethod()).isEqualTo(OnSiteMethod.MANUAL);
        assertThat(manualDetail.getOnSiteManualReason()).isEqualTo(OnSiteManualReason.FACE_COVERED);
        assertThat(manualDetail.getOnSiteCrosscheck()).isEqualTo(OnSiteCrosscheck.PERSON_SEEN);
        verify(auditService).record(eq(AuditTargetType.SECURITY_INCIDENT), eq(AuditAction.CONFIRM_ON_SITE),
                eq(seen.getId().toString()), any(), any(), any(), any(), any(), nullable(AuditActor.class));

        MvcResult again = onSite(seen.getId(), guard, JPEG, null);
        assertThat(again.getResponse().getStatus()).isEqualTo(409);
        assertThat(body(again)).contains("\"errorCode\":\"INCIDENT_ONSITE_ALREADY_RECORDED\"");
        MvcResult resolved = resolve(seen.getId(), guard, dismiss(FalseAlarmReason.OTHER));
        assertThat(resolved.getResponse().getStatus()).as(body(resolved)).isEqualTo(200);

        // b. không có người: chưa hết cửa sổ -> chưa có kết quả; hết cửa sổ -> NO_PERSON
        SecurityIncident empty = claimedG2(camera, guard, true);
        jdbc.update("DELETE FROM camera_access_logs WHERE camera_code = ?", camera.getCameraCode());
        MvcResult pending = onSite(empty.getId(), guard, JPEG, "TOO_FAR");
        assertThat(pending.getResponse().getStatus()).as(body(pending)).isEqualTo(200);
        assertThat(body(pending)).contains("\"onSiteCrosscheck\":null");
        int window = systemConfigService.getIntWithinBounds(com.fa26se040.icss.enums.ConfigKey.ONSITE_CROSSCHECK_SECONDS);
        // job đọc DB: cửa sổ chưa qua -> không đụng; qua cửa sổ -> NO_PERSON
        onSiteService.completeDueCrosschecks(OffsetDateTime.now());
        assertThat(jdbc.queryForObject("SELECT on_site_crosscheck FROM security_incidents WHERE id = ?", String.class,
                empty.getId())).isNull();
        assertThat(onSiteService.completeDueCrosschecks(OffsetDateTime.now().plusSeconds(window + 1))).isPositive();
        assertThat(jdbc.queryForObject("SELECT on_site_crosscheck FROM security_incidents WHERE id = ?", String.class,
                empty.getId())).isEqualTo("NO_PERSON");

        // c. mọi camera của khu ngoại tuyến -> CAMERA_OFFLINE
        Camera offline = camera(AreaLevel.HIGHLY_CONFIDENTIAL);
        jdbc.update("UPDATE cameras SET operational_status = 'OFFLINE' WHERE id = ?", offline.getId());
        SecurityIncident dark = claimedG2(offline, guard, true);
        MvcResult offlineResult = onSite(dark.getId(), guard, JPEG, "BACKLIGHT");
        assertThat(offlineResult.getResponse().getStatus()).as(body(offlineResult)).isEqualTo(200);
        assertThat(body(offlineResult)).contains("\"onSiteCrosscheck\":\"CAMERA_OFFLINE\"");
    }

    // ------------------------------------------------------------------ job đối chiếu đọc DB

    @Test
    @DisplayName("Job đối chiếu đọc DB: xác nhận thủ công ghi thẳng vào DB (không qua API, không có hẹn giờ trong bộ nhớ, như sau khi khởi động lại) vẫn có kết quả khi cửa sổ đã qua; xác nhận qua camera và xác nhận còn trong cửa sổ không bị đụng")
    void crosscheckJob_readsDatabaseWithoutInMemoryTimer() {
        int window = systemConfigService.getIntWithinBounds(com.fa26se040.icss.enums.ConfigKey.ONSITE_CROSSCHECK_SECONDS);
        Camera camera = camera(AreaLevel.HIGHLY_CONFIDENTIAL);
        User guard = guard("K");
        SecurityIncident overdueNoPerson = claimedG2(camera, guard, true);
        SecurityIncident overdueSeen = claimedG2(camera, guard, true);
        SecurityIncident inWindow = claimedG2(camera, guard, true);
        SecurityIncident byCamera = claimedG2(camera, guard, true);
        OffsetDateTime now = OffsetDateTime.now();
        OffsetDateTime longAgo = now.minusSeconds(window * 10L);
        OffsetDateTime seenAt = now.minusSeconds(window * 3L);
        markOnSiteInDb(overdueNoPerson, guard, "MANUAL", longAgo);
        markOnSiteInDb(overdueSeen, guard, "MANUAL", seenAt);
        markOnSiteInDb(inWindow, guard, "MANUAL", now.minusSeconds(1));
        markOnSiteInDb(byCamera, guard, "CAMERA", longAgo);
        // có người trong cửa sổ của overdueSeen, ngoài cửa sổ của overdueNoPerson
        accessLogRepository.save(CameraAccessLog.builder().cameraCode(camera.getCameraCode()).area(camera.getArea())
                .userCode("UNKNOWN").fullName("Người lạ").accessResult(AccessResult.UNKNOWN_PERSON)
                .loggedAt(seenAt.plusSeconds(1)).build());

        assertThat(onSiteService.completeDueCrosschecks(now)).isGreaterThanOrEqualTo(2);

        assertThat(crosscheck(overdueNoPerson.getId())).isEqualTo("NO_PERSON");
        assertThat(crosscheck(overdueSeen.getId())).isEqualTo("PERSON_SEEN");
        assertThat(crosscheck(inWindow.getId())).isNull();
        assertThat(crosscheck(byCamera.getId())).isNull();
        verify(messagingTemplate).convertAndSend(eq("/topic/incidents/updates"), argThat((Object p) -> p instanceof Map<?, ?> m
                && overdueNoPerson.getId().equals(m.get("incidentId")) && "NO_PERSON".equals(m.get("onSiteCrosscheck"))));

        // chạy lại: kết quả đã có thì giữ nguyên, không đẩy lại
        onSiteService.completeDueCrosschecks(now.plusSeconds(window + 1L));
        assertThat(crosscheck(overdueNoPerson.getId())).isEqualTo("NO_PERSON");
        assertThat(crosscheck(inWindow.getId())).isEqualTo("NO_PERSON");
        verify(messagingTemplate, org.mockito.Mockito.times(1)).convertAndSend(eq("/topic/incidents/updates"),
                argThat((Object p) -> p instanceof Map<?, ?> m && overdueNoPerson.getId().equals(m.get("incidentId"))));
    }

    private void markOnSiteInDb(SecurityIncident incident, User guard, String method, OffsetDateTime at) {
        jdbc.update("UPDATE security_incidents SET on_site_at = ?, on_site_by = ?, on_site_method = ?, "
                + "on_site_manual_reason = CASE WHEN ? = 'MANUAL' THEN 'OTHER' END WHERE id = ?",
                at, guard.getId(), method, method, incident.getId());
    }

    private String crosscheck(UUID id) {
        return jdbc.queryForObject("SELECT on_site_crosscheck FROM security_incidents WHERE id = ?", String.class, id);
    }

    // ------------------------------------------------------------------ TC-G2-08

    @Test
    @DisplayName("TC-G2-08: người lạ mới ở khu đang có sự cố vật thể CLAIMED, trong thời hạn INCIDENT_RESPONSE -> gắn vào sự cố đó (incident_related_events, nhật ký, realtime), MQTT gửi lại chỉ 1 dòng, không tạo sự cố mới; quá thời hạn -> luồng cũ")
    void strangerWhileInspecting_attachedToG2() throws Exception {
        Camera camera = camera(AreaLevel.CONFIDENTIAL);
        User guard = guard("I");
        SecurityIncident g2 = claimedG2(camera, guard, false);

        // MQTT gửi tin người lạ 2 lần (broker gửi lại khi mất PUBACK) -> chỉ 1 dòng incident_related_events
        String strangerEventId = eventIdPrefix + "-STRANGER";
        String imageUrl = "http://localhost:9000/" + EVIDENCE_BUCKET + "/2026-12-11/" + camera.getCameraCode()
                + "/UNKNOWN_PERSON_Track7_101010.jpg";
        MqttMessage message = new MqttMessage(objectMapper.writeValueAsString(Map.of(
                "event_id", strangerEventId,
                "camera_code", camera.getCameraCode(),
                "event_type", "UNKNOWN_PERSON",
                "image_url", imageUrl,
                "details", "Kiểm thử G2 người lạ")).getBytes(StandardCharsets.UTF_8));
        mqttConsumer.messageArrived("campus/alerts/incidents", message);
        mqttConsumer.messageArrived("campus/alerts/incidents", message);

        Map<String, Object> related = jdbc.queryForMap("SELECT incident_id, camera_id, snapshot_key, event_type, occurred_at "
                + "FROM incident_related_events WHERE event_id = ?", strangerEventId);
        assertThat(related.get("incident_id")).isEqualTo(g2.getId());
        assertThat(related.get("camera_id")).isEqualTo(camera.getId());
        assertThat(related.get("snapshot_key")).isEqualTo("2026-12-11/" + camera.getCameraCode() + "/UNKNOWN_PERSON_Track7_101010.jpg");
        assertThat(related.get("event_type")).isEqualTo("UNKNOWN_PERSON");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM incident_related_events WHERE incident_id = ?", Integer.class,
                g2.getId())).isEqualTo(1);
        assertThat(detail(g2.getId()).getRelatedEvents()).singleElement()
                .satisfies(e -> assertThat(e.eventId()).isEqualTo(strangerEventId));

        assertThat(jdbc.queryForObject("SELECT count(*) FROM security_incidents WHERE event_id = ?", Integer.class,
                eventIdPrefix + "-STRANGER")).isZero();
        String notes = jdbc.queryForObject("SELECT resolution_notes FROM security_incidents WHERE id = ?", String.class,
                g2.getId());
        assertThat(notes).isEqualTo(ORIGINAL_NOTES);
        assertThat(dbStatus(g2.getId())).isEqualTo("CLAIMED");
        // lần gửi lại không ghi thêm nhật ký, không đẩy realtime thêm
        assertThat(jdbc.queryForObject("SELECT count(*) FROM camera_access_logs WHERE camera_code = ? AND user_code = 'UNKNOWN'",
                Integer.class, camera.getCameraCode())).isEqualTo(1);
        verify(messagingTemplate, org.mockito.Mockito.times(1)).convertAndSend(eq("/topic/incidents/updates"), argThat((Object p) -> p instanceof Map<?, ?> m
                && g2.getId().equals(m.get("incidentId")) && Boolean.TRUE.equals(m.get("strangerAttached"))
                && related.get("snapshot_key").equals(m.get("strangerSnapshotKey"))
                && !m.containsKey("strangerImageUrl") && !m.containsValue(imageUrl)));

        // quá thời hạn quyền INCIDENT_RESPONSE (nhận sự cố từ 3 giờ trước) -> tạo sự cố người lạ như cũ
        jdbc.update("UPDATE security_incidents SET claimed_at = now() - interval '3 hours' WHERE id = ?", g2.getId());
        assertThat(incidentService.ingestIncident(event(camera, "STRANGER-LATE", "UNKNOWN_PERSON"))).isNotNull();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM security_incidents WHERE event_id = ?", Integer.class,
                eventIdPrefix + "-STRANGER-LATE")).isEqualTo(1);
    }

    // ------------------------------------------------------------------ job dọn file mồ côi

    @Test
    @DisplayName("Job dọn file mồ côi: ảnh xác nhận đến nơi (on_site_manual_image_key) và ảnh sự kiện gắn sự cố (snapshot_key) không bị xoá; object không ai tham chiếu thì bị xoá")
    void orphanSweep_keepsOnSiteImages() throws Exception {
        Camera camera = camera(AreaLevel.HIGHLY_CONFIDENTIAL);
        User guard = guard("J");
        SecurityIncident incident = claimedG2(camera, guard, true);
        MvcResult ok = onSite(incident.getId(), guard, JPEG, "BACKLIGHT");
        assertThat(ok.getResponse().getStatus()).as(body(ok)).isEqualTo(200);
        String onSiteKey = jdbc.queryForObject("SELECT on_site_manual_image_key FROM security_incidents WHERE id = ?",
                String.class, incident.getId());
        String snapshotKey = "2026-12-11/" + camera.getCameraCode() + "/UNKNOWN_PERSON_Track1_" + suffix + ".jpg";
        String orphanKey = "2026-12-11/" + camera.getCameraCode() + "/ORPHAN_" + suffix + ".jpg";
        jdbc.update("INSERT INTO incident_related_events (incident_id, event_id, camera_id, occurred_at, snapshot_key, event_type) "
                + "VALUES (?, ?, ?, now(), ?, 'UNKNOWN_PERSON')", incident.getId(), eventIdPrefix + "-SNAP", camera.getId(), snapshotKey);

        OffsetDateTime old = OffsetDateTime.now().minusDays(400);
        List<io.minio.Result<io.minio.messages.Item>> objects =
                List.of(listed(onSiteKey, old), listed(snapshotKey, old), listed(orphanKey, old));
        when(minioStorageService.listObjects(EVIDENCE_BUCKET, "", true)).thenReturn(objects);

        recordingRetentionService.purge(OffsetDateTime.now());

        verify(minioClient, org.mockito.Mockito.never()).removeObject(argThat(args -> onSiteKey.equals(args.object())));
        verify(minioClient, org.mockito.Mockito.never()).removeObject(argThat(args -> snapshotKey.equals(args.object())));
        verify(minioClient).removeObject(argThat(args -> orphanKey.equals(args.object())));
    }

    private static io.minio.Result<io.minio.messages.Item> listed(String key, OffsetDateTime lastModified) {
        io.minio.messages.Item item = org.mockito.Mockito.mock(io.minio.messages.Item.class);
        when(item.objectName()).thenReturn(key);
        when(item.isDir()).thenReturn(false);
        when(item.lastModified()).thenReturn(java.time.ZonedDateTime.from(lastModified));
        return new io.minio.Result<>(item);
    }

    // ------------------------------------------------------------------ key ảnh xác nhận trong DTO

    @Test
    @DisplayName("onSiteManualImageKey: POST /on-site và chi tiết sự cố trả object key (không phải link) cho bảo vệ đang giữ và ADMIN; gọi /api/media/security-evidence/{key} không đăng nhập -> 401")
    void onSiteImageKey_returnedToHolderAndAdmin_mediaRequiresLogin() throws Exception {
        Camera camera = camera(AreaLevel.HIGHLY_CONFIDENTIAL);
        User holder = guard("Q");
        SecurityIncident incident = claimedG2(camera, holder, true);
        MvcResult confirmed = onSite(incident.getId(), holder, JPEG, "FACE_COVERED");
        assertThat(confirmed.getResponse().getStatus()).as(body(confirmed)).isEqualTo(200);
        String imageKey = jdbc.queryForObject("SELECT on_site_manual_image_key FROM security_incidents WHERE id = ?",
                String.class, incident.getId());
        assertThat(imageKey).matches(onsiteKeyPattern(incident.getId()));
        assertThat(objectMapper.readTree(body(confirmed)).path("data").path("onSiteManualImageKey").asText())
                .isEqualTo(imageKey);

        User admin = userRepository.findByEmail("admin@fpt.edu.vn").orElseThrow();
        for (User viewer : List.of(holder, admin)) {
            MvcResult list = mockMvc.perform(get("/api/incidents").param("building", "TOA_BETA")
                    .header("Authorization", "Bearer " + jwtTokenProvider.generateToken(viewer))).andReturn();
            assertThat(list.getResponse().getStatus()).as(viewer.getEmail() + " " + body(list)).isEqualTo(200);
            com.fasterxml.jackson.databind.JsonNode row = null;
            for (com.fasterxml.jackson.databind.JsonNode node : objectMapper.readTree(body(list)).path("data")) {
                if (incident.getId().toString().equals(node.path("id").asText())) {
                    row = node;
                }
            }
            assertThat(row).as(viewer.getEmail()).isNotNull();
            assertThat(row.path("onSiteManualImageKey").asText()).as(viewer.getEmail()).isEqualTo(imageKey);
        }

        MvcResult anonymous = mockMvc.perform(get("/api/media/" + EVIDENCE_BUCKET + "/" + imageKey)).andReturn();
        assertThat(anonymous.getResponse().getStatus()).isEqualTo(401);
    }

    // ------------------------------------------------------------------ release (G2-B)

    @Test
    @DisplayName("Release: A đến nơi (thủ công), A trả lại -> xoá đủ 6 cột on_site_*, audit CONFIRM_ON_SITE cũ giữ nguyên; B nhận rồi kết luận -> 409 INCIDENT_ONSITE_REQUIRED")
    void release_clearsOnSite_nextHolderMustArriveAgain() throws Exception {
        org.mockito.Mockito.reset(auditService); // audit thật để kiểm bản ghi cũ còn nguyên
        Camera camera = camera(AreaLevel.HIGHLY_CONFIDENTIAL);
        User a = guard("L");
        User b = guard("M");
        SecurityIncident incident = claimedG2(camera, a, true);
        UUID id = incident.getId();
        accessLogRepository.save(CameraAccessLog.builder().cameraCode(camera.getCameraCode()).area(camera.getArea())
                .userCode("UNKNOWN").fullName("Người lạ").accessResult(AccessResult.UNKNOWN_PERSON)
                .loggedAt(OffsetDateTime.now().minusSeconds(5)).build());

        MvcResult arrived = onSite(id, a, JPEG, "BACKLIGHT");
        assertThat(arrived.getResponse().getStatus()).as(body(arrived)).isEqualTo(200);
        Map<String, Object> before = jdbc.queryForMap("SELECT on_site_at, on_site_by, on_site_method, on_site_manual_reason, "
                + "on_site_manual_image_key, on_site_crosscheck FROM security_incidents WHERE id = ?", id);
        assertThat(before.values()).doesNotContainNull();
        String imageKey = (String) before.get("on_site_manual_image_key");
        String confirmAudit = "SELECT count(*) FROM audit_logs WHERE target_type = 'SECURITY_INCIDENT' "
                + "AND action = 'CONFIRM_ON_SITE' AND target_id = ? AND new_value ->> 'onSiteManualImageKey' = ?";
        assertThat(jdbc.queryForObject(confirmAudit, Integer.class, id.toString(), imageKey)).isEqualTo(1);

        MvcResult released = mockMvc.perform(post("/api/incidents/" + id + "/release")
                .header("Authorization", "Bearer " + jwtTokenProvider.generateToken(a))).andReturn();
        assertThat(released.getResponse().getStatus()).as(body(released)).isEqualTo(200);

        Map<String, Object> after = jdbc.queryForMap("SELECT status, claimed_by, on_site_at, on_site_by, on_site_method, "
                + "on_site_manual_reason, on_site_manual_image_key, on_site_crosscheck FROM security_incidents WHERE id = ?", id);
        assertThat(after.get("status")).isEqualTo("NEW");
        assertThat(after).containsEntry("on_site_at", null).containsEntry("on_site_by", null)
                .containsEntry("on_site_method", null).containsEntry("on_site_manual_reason", null)
                .containsEntry("on_site_manual_image_key", null).containsEntry("on_site_crosscheck", null);
        assertThat(jdbc.queryForObject(confirmAudit, Integer.class, id.toString(), imageKey)).isEqualTo(1);

        onDutyShift(b); // B đang trong ca để được nhận sự cố
        MvcResult claimed = mockMvc.perform(post("/api/incidents/" + id + "/claim")
                .header("Authorization", "Bearer " + jwtTokenProvider.generateToken(b))).andReturn();
        assertThat(claimed.getResponse().getStatus()).as(body(claimed)).isEqualTo(200);
        MvcResult blocked = resolve(id, b, dismiss(FalseAlarmReason.LIGHTING));
        assertThat(blocked.getResponse().getStatus()).as(body(blocked)).isEqualTo(409);
        assertThat(body(blocked)).contains("\"errorCode\":\"INCIDENT_ONSITE_REQUIRED\"");
        assertThat(dbStatus(id)).isEqualTo("CLAIMED");
    }

    @Test
    @DisplayName("Job dọn file mồ côi: ảnh xác nhận của lượt đã release (sự cố không còn key, audit CONFIRM_ON_SITE còn) không bị xoá; object không ai tham chiếu thì bị xoá")
    void orphanSweep_keepsImageOfReleasedRound() throws Exception {
        org.mockito.Mockito.reset(auditService); // audit thật: nguồn tham chiếu duy nhất còn lại sau release
        Camera camera = camera(AreaLevel.HIGHLY_CONFIDENTIAL);
        User a = guard("P");
        SecurityIncident incident = claimedG2(camera, a, true);
        MvcResult arrived = onSite(incident.getId(), a, JPEG, "TOO_FAR");
        assertThat(arrived.getResponse().getStatus()).as(body(arrived)).isEqualTo(200);
        String imageKey = jdbc.queryForObject("SELECT on_site_manual_image_key FROM security_incidents WHERE id = ?",
                String.class, incident.getId());
        MvcResult released = mockMvc.perform(post("/api/incidents/" + incident.getId() + "/release")
                .header("Authorization", "Bearer " + jwtTokenProvider.generateToken(a))).andReturn();
        assertThat(released.getResponse().getStatus()).as(body(released)).isEqualTo(200);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM security_incidents WHERE on_site_manual_image_key = ?",
                Integer.class, imageKey)).isZero();

        String orphanKey = "2026-12-12/" + camera.getCameraCode() + "/ORPHAN_" + suffix + ".jpg";
        OffsetDateTime old = OffsetDateTime.now().minusDays(400);
        List<io.minio.Result<io.minio.messages.Item>> objects = List.of(listed(imageKey, old), listed(orphanKey, old));
        when(minioStorageService.listObjects(EVIDENCE_BUCKET, "", true)).thenReturn(objects);

        recordingRetentionService.purge(OffsetDateTime.now());

        verify(minioClient, org.mockito.Mockito.never()).removeObject(argThat(args -> imageKey.equals(args.object())));
        verify(minioClient).removeObject(argThat(args -> orphanKey.equals(args.object())));
    }

    // ------------------------------------------------------------------ E1: quá hạn đến nơi, mỗi lượt nhận một lần

    @Test
    @DisplayName("E1: A quá hạn đến nơi -> escalate FM; quét lại không escalate thêm; A release, B nhận, B quá hạn (tính từ lúc B nhận) -> escalate thêm lần nữa")
    void overdueArrival_escalatesOncePerClaimRound() throws Exception {
        int deadline = systemConfigService.getIntWithinBounds(com.fa26se040.icss.enums.ConfigKey.ONSITE_ARRIVAL_DEADLINE_MINUTES);
        Camera camera = camera(AreaLevel.HIGHLY_CONFIDENTIAL);
        User a = guard("N");
        User b = guard("O");
        SecurityIncident incident = claimedG2(camera, a, true);
        UUID id = incident.getId();
        OffsetDateTime now = OffsetDateTime.now();
        // lượt A: nhận từ 2 giờ trước, job chạy lúc (nhận + hạn + 1 phút)
        OffsetDateTime aClaimedAt = now.minusHours(2);
        jdbc.update("UPDATE security_incidents SET claimed_at = ? WHERE id = ?", aClaimedAt, id);
        String escalatedCount = "SELECT count(*) FROM notifications WHERE reference_id = ? AND type = 'INCIDENT_ESCALATED'";

        // chưa tới hạn của A -> không escalate
        onSiteEscalationJob.runOnce(aClaimedAt.plusMinutes(deadline).minusSeconds(1));
        assertThat(jdbc.queryForObject(escalatedCount, Integer.class, id)).isZero();

        onSiteEscalationJob.runOnce(aClaimedAt.plusMinutes(deadline + 1L));
        int afterA = jdbc.queryForObject(escalatedCount, Integer.class, id);
        assertThat(afterA).isPositive();
        OffsetDateTime firstEscalation = jdbc.queryForObject(
                "SELECT fm_escalated_at FROM incident_escalations WHERE incident_id = ?", OffsetDateTime.class, id);
        assertThat(firstEscalation).isNotNull();

        // quét lại trong cùng lượt -> không escalate thêm
        onSiteEscalationJob.runOnce(aClaimedAt.plusMinutes(deadline + 30L));
        assertThat(jdbc.queryForObject(escalatedCount, Integer.class, id)).isEqualTo(afterA);

        // A release, B nhận (B trong ca)
        MvcResult released = mockMvc.perform(post("/api/incidents/" + id + "/release")
                .header("Authorization", "Bearer " + jwtTokenProvider.generateToken(a))).andReturn();
        assertThat(released.getResponse().getStatus()).as(body(released)).isEqualTo(200);
        onDutyShift(b);
        MvcResult claimed = mockMvc.perform(post("/api/incidents/" + id + "/claim")
                .header("Authorization", "Bearer " + jwtTokenProvider.generateToken(b))).andReturn();
        assertThat(claimed.getResponse().getStatus()).as(body(claimed)).isEqualTo(200);
        OffsetDateTime bClaimedAt = jdbc.queryForObject("SELECT claimed_at FROM security_incidents WHERE id = ?",
                OffsetDateTime.class, id);
        assertThat(bClaimedAt).isAfter(firstEscalation);

        // hạn của B tính từ lúc B nhận: trước hạn -> chưa escalate; qua hạn -> escalate thêm một lần
        onSiteEscalationJob.runOnce(bClaimedAt.plusMinutes(deadline).minusSeconds(1));
        assertThat(jdbc.queryForObject(escalatedCount, Integer.class, id)).isEqualTo(afterA);
        onSiteEscalationJob.runOnce(bClaimedAt.plusMinutes(deadline + 1L));
        assertThat(jdbc.queryForObject(escalatedCount, Integer.class, id)).isEqualTo(afterA * 2);
        assertThat(jdbc.queryForObject("SELECT fm_escalated_at FROM incident_escalations WHERE incident_id = ?",
                OffsetDateTime.class, id)).isAfterOrEqualTo(bClaimedAt);
        onSiteEscalationJob.runOnce(bClaimedAt.plusMinutes(deadline + 30L));
        assertThat(jdbc.queryForObject(escalatedCount, Integer.class, id)).isEqualTo(afterA * 2);
    }

    /** Ca CHECKED_IN đang diễn ra (giờ Việt Nam) để bảo vệ được nhận sự cố. */
    private void onDutyShift(User guard) {
        java.time.LocalDateTime nowVn = java.time.LocalDateTime.now(java.time.ZoneId.of("Asia/Ho_Chi_Minh"))
                .truncatedTo(java.time.temporal.ChronoUnit.MINUTES);
        guardShiftRepository.save(com.fa26se040.icss.entity.GuardShift.builder().guard(guard)
                .shiftDate(nowVn.minusHours(1).toLocalDate())
                .shiftType(com.fa26se040.icss.enums.ShiftType.SHIFT_MORNING)
                .startTime(nowVn.minusHours(1).toLocalTime()).endTime(nowVn.plusHours(2).toLocalTime())
                .status(com.fa26se040.icss.enums.ShiftStatus.CHECKED_IN).build());
    }

    @Test
    void concurrentManualConfirmationsCleanUpOnlyTheLosingRequestsObject() throws Exception {
        Camera camera = camera(AreaLevel.HIGHLY_CONFIDENTIAL);
        User holder = guard("Photo");
        UUID incidentId = claimedG2(camera, holder, true).getId();
        var keys = new ArrayList<String>();
        var competingRequest = new TransactionTemplate(transactionManager);
        competingRequest.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        doAnswer(call -> {
            keys.add(call.getArgument(1));
            if (keys.size() == 1) {
                competingRequest.executeWithoutResult(status ->
                        onSiteService.confirmManually(incidentId, new MockMultipartFile("image", JPEG), "OTHER", holder.getEmail()));
            }
            return null;
        }).when(minioStorageService).uploadStagingObject(eq(EVIDENCE_BUCKET), anyString(), any(), eq("image/jpeg"));

        MvcResult rejected = onSite(incidentId, holder, JPEG, "BACKLIGHT");

        assertThat(rejected.getResponse().getStatus()).as(body(rejected)).isEqualTo(409);
        assertThat(keys).hasSize(2).doesNotHaveDuplicates().allMatch(key -> key.matches(onsiteKeyPattern(incidentId)));
        assertThat(detail(incidentId).getOnSiteManualImageKey()).isEqualTo(keys.get(1));
        verify(minioStorageService).removeObjectSafely(EVIDENCE_BUCKET, keys.get(0));
        verify(minioStorageService, never()).removeObjectSafely(EVIDENCE_BUCKET, keys.get(1));
    }

    @Test
    void manualConfirmationRemovesItsPhotoIfAnAuditFailureRollsBackArrival() {
        Camera camera = camera(AreaLevel.HIGHLY_CONFIDENTIAL);
        User holder = guard("Rollback");
        UUID incidentId = claimedG2(camera, holder, true).getId();
        doThrow(new IllegalStateException("Simulated audit write failure")).when(auditService)
                .record(eq(AuditTargetType.SECURITY_INCIDENT), eq(AuditAction.CONFIRM_ON_SITE), eq(incidentId.toString()),
                        any(), any(), any(), any(), any(), nullable(AuditActor.class));

        assertThatThrownBy(() -> onSiteService.confirmManually(incidentId, new MockMultipartFile("image", JPEG),
                "OTHER", holder.getEmail())).isInstanceOf(IllegalStateException.class);
        assertThat(onSiteAt(incidentId)).isNull();

        ArgumentCaptor<String> key = ArgumentCaptor.forClass(String.class);
        verify(minioStorageService).uploadStagingObject(eq(EVIDENCE_BUCKET), key.capture(), any(), eq("image/jpeg"));
        verify(minioStorageService).removeObjectSafely(EVIDENCE_BUCKET, key.getValue());
    }

    @Test
    void manualConfirmationRejectsTruncatedAndOversizedJpeg() throws Exception {
        Camera camera = camera(AreaLevel.HIGHLY_CONFIDENTIAL);
        User holder = guard("Image");
        UUID incidentId = claimedG2(camera, holder, true).getId();
        doReturn(1).when(systemConfigService).getIntWithinBounds(ConfigKey.ONSITE_IMAGE_MAX_MB);
        byte[] truncated = java.util.Arrays.copyOf(JPEG, JPEG.length - 2);
        byte[] oversized = java.util.Arrays.copyOf(JPEG, 1024 * 1024 + 1);
        oversized[oversized.length - 2] = (byte) 0xFF;
        oversized[oversized.length - 1] = (byte) 0xD9;

        for (byte[] image : List.of(truncated, oversized)) {
            MvcResult response = onSite(incidentId, holder, image, "OTHER");
            assertThat(response.getResponse().getStatus()).as(body(response)).isEqualTo(400);
            assertThat(objectMapper.readTree(body(response)).path("data").has("image")).isTrue();
        }
        assertThat(onSiteAt(incidentId)).isNull();
        verify(minioStorageService, never()).uploadStagingObject(any(), any(), any(), any());
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void attachedMqttEventIsIgnoredAfterReleaseOrResolve(boolean release) throws Exception {
        Camera camera = camera(AreaLevel.CONFIDENTIAL);
        User holder = guard("Replay");
        SecurityIncident incident = claimedG2(camera, holder, false);
        String eventId = eventIdPrefix + "-REPLAY";
        MqttMessage message = new MqttMessage(objectMapper.writeValueAsBytes(Map.of(
                "event_id", eventId, "camera_code", camera.getCameraCode(), "event_type", "UNKNOWN_PERSON")));
        mqttConsumer.messageArrived("campus/alerts/incidents", message);
        assertThat(detail(incident.getId()).getRelatedEvents()).singleElement()
                .satisfies(event -> assertThat(event.eventId()).isEqualTo(eventId));

        MvcResult ended = release ? release(incident.getId(), holder)
                : resolve(incident.getId(), holder, dismiss(FalseAlarmReason.OTHER));
        assertThat(ended.getResponse().getStatus()).as(body(ended)).isEqualTo(200);
        mqttConsumer.messageArrived("campus/alerts/incidents", message);

        assertThat(incidentRepository.findByEventId(eventId)).isEmpty();
        assertThat(detail(incident.getId()).getRelatedEvents()).hasSize(1);
    }

    @Test
    void animalIntrusionUsesArrivalEscalationRelatedEventsAndReleaseWorkflow() throws Exception {
        Camera camera = camera(AreaLevel.HIGHLY_CONFIDENTIAL);
        User holder = guard("Animal");
        IncidentDetailResponse animal = incidentService.ingestIncident(event(camera, "ANIMAL", "ANIMAL_INTRUSION"));
        UUID id = animal.getId();
        assertThat(animal.isRequiresOnSite()).isTrue();

        int deadline = systemConfigService.getIntWithinBounds(ConfigKey.ONSITE_ARRIVAL_DEADLINE_MINUTES);
        OffsetDateTime claimedAt = OffsetDateTime.now().minusSeconds(30);
        jdbc.update("UPDATE security_incidents SET status = 'CLAIMED', claimed_by = ?, claimed_at = ? WHERE id = ?",
                holder.getId(), claimedAt, id);
        assertThat(resolve(id, holder, dismiss(FalseAlarmReason.ANIMAL)).getResponse().getStatus()).isEqualTo(409);
        OffsetDateTime now = OffsetDateTime.now();
        onSiteEscalationJob.runOnce(claimedAt.plusMinutes(deadline).plusSeconds(1));
        assertThat(jdbc.queryForObject("SELECT fm_escalated_at FROM incident_escalations WHERE incident_id = ?",
                OffsetDateTime.class, id)).isNotNull();

        IncidentEventDto stranger = event(camera, "ANIMAL-STRANGER", "UNKNOWN_PERSON");
        stranger.setDetectedAt(claimedAt.plusSeconds(1).toString());
        assertThat(incidentService.ingestIncident(stranger)).isNull();
        assertThat(detail(id).getRelatedEvents()).singleElement()
                .satisfies(related -> assertThat(related.eventId()).isEqualTo(stranger.getEventId()));

        assertThat(onSiteService.recordCameraArrival(holder.getId(), camera.getArea().getId(), camera.getCameraCode(), now))
                .isEqualTo(1);
        MvcResult missingReason = resolve(id, holder, dismiss(null));
        assertThat(missingReason.getResponse().getStatus()).isEqualTo(400);
        assertThat(body(missingReason)).contains("falseAlarmReason");
        MvcResult released = release(id, holder);
        assertThat(released.getResponse().getStatus()).as(body(released)).isEqualTo(200);
        assertThat(dbStatus(id)).isEqualTo("NEW");
        assertThat(onSiteAt(id)).isNull();
        assertThat(detail(id).isRequiresOnSite()).isTrue();

        jdbc.update("UPDATE security_incidents SET status = 'CLAIMED', claimed_by = ?, claimed_at = now() WHERE id = ?",
                holder.getId(), id);
        assertThat(onSite(id, holder, JPEG, "OTHER").getResponse().getStatus()).isEqualTo(200);
        assertThat(resolve(id, holder, dismiss(FalseAlarmReason.ANIMAL)).getResponse().getStatus()).isEqualTo(200);
        assertThat(detail(id).getFalseAlarmReason()).isEqualTo(FalseAlarmReason.ANIMAL);
    }

    // ------------------------------------------------------------------ TC-G2-09

    @Test
    @DisplayName("TC-G2-09: bảo vệ không giữ sự cố gọi on-site -> 403, không ghi gì; FM -> 403")
    void notHolder_forbidden() throws Exception {
        Camera camera = camera(AreaLevel.HIGHLY_CONFIDENTIAL);
        User holder = guard("G");
        User other = guard("H");
        SecurityIncident incident = claimedG2(camera, holder, true);

        MvcResult forbidden = onSite(incident.getId(), other, JPEG, "OTHER");
        assertThat(forbidden.getResponse().getStatus()).isEqualTo(403);
        User fm = userRepository.findByEmail("manager.binh@fpt.edu.vn").orElseThrow();
        assertThat(onSite(incident.getId(), fm, JPEG, "OTHER").getResponse().getStatus()).isEqualTo(403);
        assertThat(onSiteAt(incident.getId())).isNull();
        verify(minioStorageService, never()).uploadStagingObject(any(), any(), any(), any());
    }

    // ------------------------------------------------------------------ dựng dữ liệu

    private Camera camera(AreaLevel level) {
        String tag = suffix + "-" + (areas.size() + 1);
        Area area = areaRepository.save(Area.builder()
                .name("Khu G2 " + tag)
                .building("TOA_BETA")
                .floor("1")
                .floorEntity(floor)
                .areaLevel(level)
                .areaAccessLevel(level == AreaLevel.HIGHLY_CONFIDENTIAL ? 3 : level == AreaLevel.CONFIDENTIAL ? 2 : 1)
                .isActive(true)
                .version(0L)
                .build());
        areas.add(area);
        Camera camera = cameraRepository.save(Camera.builder()
                .cameraCode("CAM-G2-" + tag)
                .name("Camera G2 " + tag)
                .status(CameraStatus.ACTIVE)
                .operationalStatus(OperationalStatus.ONLINE)
                .area(area)
                .build());
        cameras.add(camera);
        return camera;
    }

    private User guard(String tag) {
        User guard = userRepository.save(User.builder()
                .userCode("G2-" + tag + "-" + suffix)
                .fullName("Bảo vệ G2 " + tag + " " + suffix)
                .email("g2-" + tag.toLowerCase() + "-" + suffix + "@fpt.edu.vn")
                .role(Role.GUARD)
                .accessLevel(2)
                .isActive(true)
                .build());
        users.add(guard);
        return guard;
    }

    private SecurityIncident claimedG2(Camera camera, User guard, boolean requiresOnSite) {
        return claimedIncident(camera, guard, requiresOnSite, "SUSPICIOUS_MOVING_OBJECT");
    }

    private SecurityIncident claimedIncident(Camera camera, User guard, boolean requiresOnSite, String eventType) {
        return incidentRepository.saveAndFlush(SecurityIncident.builder()
                .eventId(eventIdPrefix + "-" + UUID.randomUUID().toString().substring(0, 8))
                .cameraCode(camera.getCameraCode())
                .area(camera.getArea())
                .building("TOA_BETA")
                .eventType(eventType)
                .detectedAt(OffsetDateTime.now().minusMinutes(1))
                .status(IncidentStatus.CLAIMED)
                .claimedBy(guard)
                .claimedAt(OffsetDateTime.now().minusSeconds(30))
                .requiresOnSite(requiresOnSite)
                .resolutionNotes(ORIGINAL_NOTES)
                .version(0)
                .build());
    }

    private IncidentEventDto event(Camera camera, String tag, String eventType) {
        return IncidentEventDto.builder()
                .eventId(eventIdPrefix + "-" + tag)
                .cameraCode(camera.getCameraCode())
                .eventType(eventType)
                .details("Kiểm thử G2")
                .build();
    }

    private static IncidentResolveRequest dismiss(FalseAlarmReason reason) {
        return IncidentResolveRequest.builder()
                .outcome(IncidentOutcome.DISMISSED)
                .resolutionCategory(IncidentResolutionCategory.FALSE_ALARM)
                .resolutionNotes("Kiểm thử G2 báo động giả")
                .falseAlarmReason(reason)
                .build();
    }

    private static String onsiteKeyPattern(UUID incidentId) {
        return "onsite/" + incidentId + "/[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}\\.jpg";
    }

    private MvcResult release(UUID id, User guard) throws Exception {
        return mockMvc.perform(post("/api/incidents/" + id + "/release")
                .header("Authorization", "Bearer " + jwtTokenProvider.generateToken(guard))).andReturn();
    }

    private MvcResult resolve(UUID id, User guard, IncidentResolveRequest request) throws Exception {
        return mockMvc.perform(post("/api/incidents/" + id + "/resolve")
                        .header("Authorization", "Bearer " + jwtTokenProvider.generateToken(guard))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(request)))
                .andReturn();
    }

    private MvcResult onSite(UUID id, User guard, byte[] image, String reason) throws Exception {
        org.springframework.test.web.servlet.request.MockMultipartHttpServletRequestBuilder request =
                multipart("/api/incidents/" + id + "/on-site");
        request.header("Authorization", "Bearer " + jwtTokenProvider.generateToken(guard));
        if (image != null) {
            request.file(new MockMultipartFile("image", "onsite.jpg", "image/jpeg", image));
        }
        if (reason != null) {
            request.param("reason", reason);
        }
        return mockMvc.perform(request).andReturn();
    }

    private boolean requiresOnSite(String eventId) {
        return Boolean.TRUE.equals(jdbc.queryForObject(
                "SELECT requires_on_site FROM security_incidents WHERE event_id = ?", Boolean.class, eventId));
    }

    /** Chi tiết sự cố như API danh sách trả (mapToDetailResponse). */
    private IncidentDetailResponse detail(UUID id) {
        return incidentService.getIncidents("TOA_BETA", null).stream().filter(d -> id.equals(d.getId())).findFirst().orElseThrow();
    }

    private Object onSiteAt(UUID id) {
        return jdbc.queryForObject("SELECT on_site_at FROM security_incidents WHERE id = ?", Object.class, id);
    }

    private String dbStatus(UUID id) {
        return jdbc.queryForObject("SELECT status FROM security_incidents WHERE id = ?", String.class, id);
    }

    private static String body(MvcResult result) throws Exception {
        return result.getResponse().getContentAsString(StandardCharsets.UTF_8);
    }
}
