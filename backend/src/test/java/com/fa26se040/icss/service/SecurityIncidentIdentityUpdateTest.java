package com.fa26se040.icss.service;

import com.fa26se040.icss.dto.incident.IncidentDetailResponse;
import com.fa26se040.icss.dto.incident.IncidentEventDto;
import com.fa26se040.icss.entity.Area;
import com.fa26se040.icss.entity.Camera;
import com.fa26se040.icss.entity.SecurityIncident;
import com.fa26se040.icss.entity.User;
import com.fa26se040.icss.enums.AccessResult;
import com.fa26se040.icss.enums.AreaLevel;
import com.fa26se040.icss.enums.IncidentOutcome;
import com.fa26se040.icss.enums.IncidentResolutionCategory;
import com.fa26se040.icss.enums.IncidentStatus;
import com.fa26se040.icss.repository.CameraRepository;
import com.fa26se040.icss.repository.GuardShiftRepository;
import com.fa26se040.icss.repository.IncidentEscalationRepository;
import com.fa26se040.icss.repository.SecurityIncidentRepository;
import com.fa26se040.icss.repository.UserRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.messaging.simp.SimpMessagingTemplate;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionSynchronizationUtils;

import java.time.OffsetDateTime;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * V129: AI chốt cảnh báo người lạ rồi mới nhận ra mặt -> gửi IDENTITY_UPDATE cùng roi_session_id.
 * Backend cập nhật / tự đóng đúng sự cố cũ, không tạo sự cố mới.
 */
@ExtendWith(MockitoExtension.class)
class SecurityIncidentIdentityUpdateTest {

    private static final String SESSION = "6f1c2a52-0d55-4a5e-9a3e-1f7e0c1d2b3a";
    private static final String CAMERA = "CAM-001";
    private static final String UPDATES_TOPIC = "/topic/incidents/updates";

    @Mock private SecurityIncidentRepository incidentRepository;
    @Mock private CameraRepository cameraRepository;
    @Mock private UserRepository userRepository;
    @Mock private SimpMessagingTemplate messagingTemplate;
    @Mock private CameraAccessLogService cameraAccessLogService;
    @Mock private GuardShiftRepository guardShiftRepository;
    @Mock private IncidentRecipientResolver incidentRecipientResolver;
    @Mock private IncidentEscalationRepository incidentEscalationRepository;
    @Mock private com.fa26se040.icss.config.AiServiceRestTemplate restTemplate;
    @Mock private IncidentDispatchService incidentDispatchService;

    @InjectMocks
    private SecurityIncidentService incidentService;

    private Area area;
    private SecurityIncident incident;

    @BeforeEach
    void setUp() {
        ReflectionTestUtils.setField(incidentService, "incidentDispatchService", incidentDispatchService);
        ReflectionTestUtils.setField(incidentService, "aiServiceUrl", null);
        area = Area.builder().id(UUID.randomUUID()).name("Phòng Lab 1").building("TOA_ALPHA").build();
        incident = SecurityIncident.builder()
                .id(UUID.randomUUID())
                .cameraCode(CAMERA)
                .area(area)
                .building("TOA_ALPHA")
                .eventType("UNKNOWN_PERSON")
                .resolutionNotes("Vị trí: Phòng Lab 1")
                .status(IncidentStatus.NEW)
                .aiSessionId(SESSION)
                .version(0)
                .detectedAt(OffsetDateTime.now())
                .build();
    }

    private static IncidentEventDto update(String outcome) {
        return IncidentEventDto.builder()
                .eventId(UUID.randomUUID().toString())
                .cameraCode(CAMERA)
                .eventType("IDENTITY_UPDATE")
                .roiSessionId(SESSION)
                .identityOutcome(outcome)
                .userCode("SE194249")
                .userName("Nguyễn Hoàng Minh")
                .imageUrl("security-evidence/2026-11-17/CAM-001/IDENTITY_UPDATE_Track1403_122335.jpg")
                .details("[UNAUTHORIZED_PERSON] Tên: Nguyễn Hoàng Minh (SE194249)\nLý do: Cấp độ không đủ\nVị trí: Phòng Lab 1")
                .build();
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> sentUpdate() {
        ArgumentCaptor<Object> captor = ArgumentCaptor.forClass(Object.class);
        verify(messagingTemplate).convertAndSend(eq(UPDATES_TOPIC), captor.capture());
        return (Map<String, Object>) captor.getValue();
    }

    @Test
    @DisplayName("AUTHORIZED + sự cố NEW: đóng mềm sự cố tạm (aiSuperseded=true) + đối soát access log, huỷ lời mời, báo kèm identityNotice")
    void authorized_newIncident_autoClosed() {
        incident.setEventId("EVT-TEMP-1");
        when(incidentRepository.findFirstByAiSessionIdAndCameraCodeOrderByDetectedAtDesc(SESSION, CAMERA))
                .thenReturn(Optional.of(incident));
        when(incidentRepository.saveAndFlush(any())).thenAnswer(inv -> inv.getArgument(0));
        when(incidentRepository.saveAndFlush(any())).thenAnswer(inv -> inv.getArgument(0));

        IncidentDetailResponse res = incidentService.ingestIncident(update("AUTHORIZED"));

        assertNotNull(res);
        assertEquals(IncidentStatus.RESOLVED_DISMISSED, incident.getStatus());
        assertTrue(incident.isAiSuperseded());
        verify(incidentDispatchService).cancelPendingOffersForClosedIncident(eq(incident.getId()), any());
        verify(cameraAccessLogService).reconcileLateAuthorizedAccessLog(
                eq(incident.getId()), eq(CAMERA), eq("SE194249"), eq("Nguyễn Hoàng Minh"),
                contains("Nguyễn Hoàng Minh (SE194249)"), eq(incident.getDetectedAt()), any());
        verify(incidentRepository).saveAndFlush(incident);
        verifyNoInteractions(cameraRepository);

        Map<String, Object> payload = sentUpdate();
        assertEquals("RESOLVED_DISMISSED", payload.get("status"));
        assertEquals(true, payload.get("aiSuperseded"));
        assertEquals(true, payload.get("autoResolved"));
        assertNull(payload.get("resolvedByName"));
        assertEquals("security-evidence/2026-11-17/CAM-001/IDENTITY_UPDATE_Track1403_122335.jpg", payload.get("imageUrl"));
        assertTrue(String.valueOf(payload.get("identityNotice")).contains("đã tự đóng"));
    }

    @Test
    @DisplayName("AUTHORIZED + sự cố đã CLAIMED: giữ nguyên trạng thái, chỉ gửi thông báo cho bảo vệ")
    void authorized_claimedIncident_onlyNotified() {
        incident.setStatus(IncidentStatus.CLAIMED);
        incident.setClaimedBy(User.builder().id(UUID.randomUUID()).fullName("Bảo vệ A").build());
        when(incidentRepository.findFirstByAiSessionIdAndCameraCodeOrderByDetectedAtDesc(SESSION, CAMERA))
                .thenReturn(Optional.of(incident));
        when(incidentRepository.saveAndFlush(any())).thenAnswer(inv -> inv.getArgument(0));
        when(incidentRepository.saveAndFlush(any())).thenAnswer(inv -> inv.getArgument(0));

        incidentService.ingestIncident(update("AUTHORIZED"));

        assertEquals(IncidentStatus.CLAIMED, incident.getStatus());
        assertEquals("security-evidence/2026-11-17/CAM-001/IDENTITY_UPDATE_Track1403_122335.jpg", incident.getImageUrl());
        verifyNoInteractions(incidentDispatchService);
        Map<String, Object> payload = sentUpdate();
        assertFalse(payload.containsKey("status"), "Không gửi status để client không chạy lại luồng claim");
        assertEquals("security-evidence/2026-11-17/CAM-001/IDENTITY_UPDATE_Track1403_122335.jpg", payload.get("imageUrl"));
        assertTrue(String.valueOf(payload.get("identityNotice")).contains("Bạn có thể đóng sự cố"));
    }

    @Test
    @DisplayName("UNAUTHORIZED: UNKNOWN_PERSON -> UNAUTHORIZED_PERSON, ghi tên và lý do, không tạo sự cố mới")
    void unauthorized_updatesExistingIncident() {
        when(incidentRepository.findFirstByAiSessionIdAndCameraCodeOrderByDetectedAtDesc(SESSION, CAMERA))
                .thenReturn(Optional.of(incident));
        when(incidentRepository.saveAndFlush(any())).thenAnswer(inv -> inv.getArgument(0));
        when(incidentRepository.saveAndFlush(any())).thenAnswer(inv -> inv.getArgument(0));

        incidentService.ingestIncident(update("UNAUTHORIZED"));

        assertEquals("UNAUTHORIZED_PERSON", incident.getEventType());
        assertEquals(IncidentStatus.NEW, incident.getStatus());
        assertEquals("SE194249", incident.getSubjectUserCode());
        assertEquals("Tên: Nguyễn Hoàng Minh (SE194249)\nLý do: Cấp độ không đủ\nVị trí: Phòng Lab 1", incident.getResolutionNotes());
        assertEquals("security-evidence/2026-11-17/CAM-001/IDENTITY_UPDATE_Track1403_122335.jpg", incident.getImageUrl());
        verify(cameraAccessLogService).reconcileLateUnauthorizedAccessLog(
                eq(incident.getId()),
                eq(CAMERA),
                eq("SE194249"),
                eq("Nguyễn Hoàng Minh"),
                eq("Nguyễn Hoàng Minh (SE194249)"),
                eq("UNAUTHORIZED_PERSON"),
                eq("Tên: Nguyễn Hoàng Minh (SE194249)\nLý do: Cấp độ không đủ\nVị trí: Phòng Lab 1"),
                any(),
                any()
        );
        verify(incidentRepository, never()).save(any());
        verifyNoInteractions(incidentDispatchService);
        Map<String, Object> payload = sentUpdate();
        assertEquals("UNAUTHORIZED_PERSON", payload.get("eventType"));
        assertEquals("security-evidence/2026-11-17/CAM-001/IDENTITY_UPDATE_Track1403_122335.jpg", payload.get("imageUrl"));
        assertFalse(payload.containsKey("status"));
    }

    @Test
    @DisplayName("UNAUTHORIZED trên sự cố PERSON_INTRUSION: giữ loại PERSON_INTRUSION")
    void unauthorized_keepsIntrusionType() {
        incident.setEventType("PERSON_INTRUSION");
        when(incidentRepository.findFirstByAiSessionIdAndCameraCodeOrderByDetectedAtDesc(SESSION, CAMERA))
                .thenReturn(Optional.of(incident));
        when(incidentRepository.saveAndFlush(any())).thenAnswer(inv -> inv.getArgument(0));
        when(incidentRepository.saveAndFlush(any())).thenAnswer(inv -> inv.getArgument(0));

        incidentService.ingestIncident(update("UNAUTHORIZED"));

        assertEquals("PERSON_INTRUSION", incident.getEventType());
    }

    @Test
    @DisplayName("Không tìm thấy sự cố của phiên: bỏ qua, không tạo sự cố, không gửi gì")
    void noIncidentForSession_ignored() {
        when(incidentRepository.findFirstByAiSessionIdAndCameraCodeOrderByDetectedAtDesc(SESSION, CAMERA))
                .thenReturn(Optional.empty());

        assertNull(incidentService.ingestIncident(update("AUTHORIZED")));

        verify(incidentRepository, never()).save(any());
        verify(incidentRepository, never()).saveAndFlush(any());
        verifyNoInteractions(messagingTemplate, cameraRepository);
    }

    @Test
    @DisplayName("Sự cố đã đóng: bỏ qua, không đổi gì")
    void resolvedIncident_ignored() {
        incident.setStatus(IncidentStatus.RESOLVED_VERIFIED);
        when(incidentRepository.findFirstByAiSessionIdAndCameraCodeOrderByDetectedAtDesc(SESSION, CAMERA))
                .thenReturn(Optional.of(incident));

        incidentService.ingestIncident(update("AUTHORIZED"));

        assertEquals(IncidentStatus.RESOLVED_VERIFIED, incident.getStatus());
        verify(incidentRepository, never()).saveAndFlush(any());
        verifyNoInteractions(messagingTemplate);
    }

    @Test
    @DisplayName("Thiếu roi_session_id: bỏ qua")
    void missingSession_ignored() {
        IncidentEventDto dto = update("AUTHORIZED");
        dto.setRoiSessionId(null);

        assertNull(incidentService.ingestIncident(dto));

        verifyNoInteractions(messagingTemplate, cameraRepository);
        verify(incidentRepository, never()).findFirstByAiSessionIdAndCameraCodeOrderByDetectedAtDesc(any(), any());
    }

    @Test
    @DisplayName("Cảnh báo người lạ mới: lưu roi_session_id vào ai_session_id của sự cố")
    void newUnknownIncident_storesAiSessionId() {
        IncidentEventDto dto = IncidentEventDto.builder()
                .eventId("EVT-SESSION-1")
                .cameraCode(CAMERA)
                .eventType("UNKNOWN_PERSON")
                .details("[UNKNOWN_PERSON] Vị trí: Phòng Lab 1")
                .roiSessionId(SESSION)
                .build();
        when(cameraRepository.findByCameraCodeAndDeletedAtIsNull(CAMERA))
                .thenReturn(Optional.of(Camera.builder().cameraCode(CAMERA).area(area).build()));
        when(incidentDispatchService.isEnabled()).thenReturn(false);
        when(incidentRepository.save(any())).thenAnswer(inv -> {
            SecurityIncident saved = inv.getArgument(0);
            saved.setId(UUID.randomUUID());
            return saved;
        });

        incidentService.ingestIncident(dto);

        ArgumentCaptor<SecurityIncident> captor = ArgumentCaptor.forClass(SecurityIncident.class);
        verify(incidentRepository).save(captor.capture());
        assertEquals(SESSION, captor.getValue().getAiSessionId());
    }

    @Test
    @DisplayName("AUTHORIZED xoá sự cố: lệnh dừng ghi hình (MQTT) lỗi sau commit -> vẫn gửi cập nhật /topic/incidents/updates với eventId cũ")
    void authorized_autoClose_recordingStopFailure_doesNotBlockUpdate() {
        incident.setEventId("EVT-STOP-KEY");
        when(incidentRepository.findFirstByAiSessionIdAndCameraCodeOrderByDetectedAtDesc(SESSION, CAMERA))
                .thenReturn(Optional.of(incident));
        when(incidentRepository.saveAndFlush(any())).thenAnswer(inv -> inv.getArgument(0));
        EdgeMqttControlService edge = mock(EdgeMqttControlService.class);
        when(edge.isConnected()).thenReturn(true);
        doThrow(new IllegalStateException("MQTT broker mất kết nối"))
                .when(edge).publishIncidentStopCommand(anyString(), anyBoolean());
        ReflectionTestUtils.setField(incidentService, "edgeMqttControlService", edge);

        TransactionSynchronizationManager.initSynchronization();
        try {
            incidentService.ingestIncident(update("AUTHORIZED"));
            verify(messagingTemplate, never()).convertAndSend(anyString(), any(Object.class));

            // Lệnh dừng đăng ký trước cập nhật: lỗi của nó không được lan ra và chặn cập nhật
            assertDoesNotThrow(TransactionSynchronizationUtils::triggerAfterCommit);

            verify(edge).publishIncidentStopCommand(eq("EVT-STOP-KEY"), eq(false));
            Map<String, Object> payload = sentUpdate();
            assertEquals("RESOLVED_DISMISSED", payload.get("status"));
            assertEquals(true, payload.get("aiSuperseded"));
        } finally {
            TransactionSynchronizationManager.clearSynchronization();
        }
    }

    @Test
    @DisplayName("UNAUTHORIZED gộp vào sự cố đang mở: gộp vào primary, xoá sự cố tạm & access log tạm")
    void unauthorized_mergedIntoPrimary_deletesTempIncident() {
        SecurityIncident primary = SecurityIncident.builder()
                .id(UUID.randomUUID())
                .cameraCode(CAMERA)
                .area(area)
                .building("TOA_ALPHA")
                .eventType("UNAUTHORIZED_PERSON")
                .subjectUserCode("SE194249")
                .status(IncidentStatus.NEW)
                .repeatCount(1)
                .detectedAt(OffsetDateTime.now().minusMinutes(1))
                .build();
        incident.setEventId("EVT-TEMP-MERGE");
        when(incidentRepository.findFirstByAiSessionIdAndCameraCodeOrderByDetectedAtDesc(SESSION, CAMERA))
                .thenReturn(Optional.of(incident));
        when(incidentRepository.saveAndFlush(any())).thenAnswer(inv -> inv.getArgument(0));
        when(incidentRepository.findFirstByCameraCodeAndEventTypeAndSubjectUserCodeAndStatusInAndDetectedAtAfterOrderByDetectedAtDesc(
                eq(CAMERA), eq("UNAUTHORIZED_PERSON"), eq("SE194249"), anyList(), any()))
                .thenReturn(Optional.of(primary));
        when(incidentRepository.saveAndFlush(any())).thenAnswer(inv -> inv.getArgument(0));

        IncidentDetailResponse res = incidentService.ingestIncident(update("UNAUTHORIZED"));

        assertNotNull(res);
        assertEquals(primary.getId(), res.getId());
        assertEquals(2, primary.getRepeatCount());
        assertEquals(IncidentStatus.RESOLVED_DISMISSED, incident.getStatus());
        assertTrue(incident.isAiSuperseded());
        assertEquals(primary.getId(), incident.getMergedIntoIncidentId());
        verify(cameraAccessLogService).deleteAccessLogByIncidentId(incident.getId());
        verify(incidentRepository).saveAndFlush(incident);
        verify(messagingTemplate).convertAndSend(eq(UPDATES_TOPIC), argThat((Object o) ->
                o instanceof Map<?, ?> m
                        && incident.getId().equals(m.get("incidentId"))
                        && Boolean.TRUE.equals(m.get("aiSuperseded"))
                        && "RESOLVED_DISMISSED".equals(m.get("status"))
                        && primary.getId().equals(m.get("mergedIntoIncidentId"))));
    }

    @Test
    @DisplayName("TAILGATING tại camera PUBLIC vẫn tạo sự cố, không gán nhầm mã người vào subjectUserCode")
    void tailgating_publicCamera_createsIncidentWithoutFrontCodeAsSubject() {
        Area publicArea = Area.builder().id(UUID.randomUUID()).name("Sảnh chính").building("TOA_ALPHA")
                .areaLevel(AreaLevel.PUBLIC).areaAccessLevel(1).build();
        Camera cam = Camera.builder().id(UUID.randomUUID()).cameraCode(CAMERA).area(publicArea).build();
        when(cameraRepository.findByCameraCodeAndDeletedAtIsNull(CAMERA)).thenReturn(Optional.of(cam));
        when(incidentRepository.save(any())).thenAnswer(inv -> {
            SecurityIncident i = inv.getArgument(0);
            i.setId(UUID.randomUUID());
            return i;
        });

        IncidentEventDto dto = IncidentEventDto.builder()
                .eventId("TG-EVT-1")
                .cameraCode(CAMERA)
                .eventType("TAILGATING")
                .roiSessionId("TG-EVT-1")
                .details("[TAILGATING] Người đi bám sát sau người có quyền (NV001)\nVị trí: Sảnh chính")
                .detectedAt(OffsetDateTime.now().toString())
                .build();

        IncidentDetailResponse res = incidentService.ingestIncident(dto);

        assertNotNull(res);
        assertEquals("TAILGATING", res.getEventType());
        assertNull(res.getSubjectUserCode());
        assertEquals("Bám đuôi trái phép", res.getSubjectFullName());
        verify(cameraAccessLogService).recordAccessLog(argThat(log ->
                "UNKNOWN".equals(log.getUserCode()) && log.getReason().contains("Bám đuôi")), any());
    }

    @Test
    @DisplayName("supersedesSessionId nâng cấp UNKNOWN_PERSON (NEW) -> FACE_SPOOF tại chỗ, giữ eventId gốc & cập nhật access log")
    void supersedesSession_newUnknown_upgradesInPlaceToFaceSpoof() {
        incident.setEventId("EVT-UNK-ORIG");
        Area confidential = Area.builder().id(UUID.randomUUID()).name("Phòng Lab 1").building("TOA_ALPHA")
                .areaLevel(AreaLevel.CONFIDENTIAL).areaAccessLevel(2).build();
        incident.setArea(confidential);
        Camera cam = Camera.builder().id(UUID.randomUUID()).cameraCode(CAMERA).area(confidential).build();

        when(cameraRepository.findByCameraCodeAndDeletedAtIsNull(CAMERA)).thenReturn(Optional.of(cam));
        when(incidentRepository.findFirstByAiSessionIdAndCameraCodeOrderByDetectedAtDesc(SESSION, CAMERA))
                .thenReturn(Optional.of(incident));
        when(incidentRepository.saveAndFlush(any())).thenAnswer(inv -> inv.getArgument(0));
        when(incidentRepository.saveAndFlush(any())).thenAnswer(inv -> inv.getArgument(0));

        IncidentEventDto spoofDto = IncidentEventDto.builder()
                .eventId("EVT-SPOOF-NEW")
                .cameraCode(CAMERA)
                .eventType("FACE_SPOOF")
                .roiSessionId("SESSION-SPOOF-2")
                .supersedesSessionId(SESSION)
                .imageUrl("security-evidence/spoof.jpg")
                .details("[FACE_SPOOF] Lý do: Giả mạo khuôn mặt (SE194249) bằng ảnh in\nVị trí: Phòng Lab 1")
                .detectedAt(OffsetDateTime.now().toString())
                .build();

        IncidentDetailResponse res = incidentService.ingestIncident(spoofDto);

        assertNotNull(res);
        assertEquals(incident.getId(), res.getId());
        assertEquals("EVT-UNK-ORIG", incident.getEventId());
        assertEquals("EVT-SPOOF-NEW", incident.getUpgradeEventId());
        assertEquals("SESSION-SPOOF-2", incident.getAiSessionId());
        assertEquals("FACE_SPOOF", incident.getEventType());
        assertNull(incident.getSubjectUserCode());
        verify(cameraAccessLogService).reconcileSupersededAccessLog(
                eq(incident.getId()), eq(CAMERA), eq(AccessResult.FACE_SPOOF), anyString(), any());
        verify(incidentRepository, never()).save(any());

        Map<String, Object> payload = sentUpdate();
        assertEquals("FACE_SPOOF", payload.get("eventType"));
        assertEquals(true, payload.get("identityUpdate"));
    }

    @Test
    @DisplayName("supersedesSessionId trên TAILGATING đã CLAIMED tại PUBLIC -> vẫn miễn isPublicArea, nâng cấp giữ nguyên claimedBy")
    void supersedesSession_claimedTailgatingPublic_upgradesKeepingGuardClaim() {
        User guard = User.builder().id(UUID.randomUUID()).fullName("Bảo vệ trực").build();
        Area publicArea = Area.builder().id(UUID.randomUUID()).name("Sảnh A").building("TOA_ALPHA")
                .areaLevel(AreaLevel.PUBLIC).areaAccessLevel(1).build();
        Camera cam = Camera.builder().id(UUID.randomUUID()).cameraCode(CAMERA).area(publicArea).build();
        incident.setEventType("TAILGATING");
        incident.setEventId("EVT-TG-1");
        incident.setArea(publicArea);
        incident.setStatus(IncidentStatus.CLAIMED);
        incident.setClaimedBy(guard);

        when(cameraRepository.findByCameraCodeAndDeletedAtIsNull(CAMERA)).thenReturn(Optional.of(cam));
        when(incidentRepository.findFirstByAiSessionIdAndCameraCodeOrderByDetectedAtDesc(SESSION, CAMERA))
                .thenReturn(Optional.of(incident));
        when(incidentRepository.saveAndFlush(any())).thenAnswer(inv -> inv.getArgument(0));
        when(incidentRepository.saveAndFlush(any())).thenAnswer(inv -> inv.getArgument(0));

        IncidentEventDto unauthDto = IncidentEventDto.builder()
                .eventId("EVT-UNAUTH-2")
                .cameraCode(CAMERA)
                .eventType("UNAUTHORIZED_PERSON")
                .supersedesSessionId(SESSION)
                .details("[UNAUTHORIZED_PERSON] Tên: Nguyễn Hoàng Minh (SE194249)\nLý do: Không đủ quyền\nVị trí: Sảnh A")
                .detectedAt(OffsetDateTime.now().toString())
                .build();

        IncidentDetailResponse res = incidentService.ingestIncident(unauthDto);

        assertNotNull(res);
        assertEquals(incident.getId(), res.getId());
        assertEquals(IncidentStatus.CLAIMED, incident.getStatus());
        assertEquals(guard, incident.getClaimedBy());
        assertEquals("UNAUTHORIZED_PERSON", incident.getEventType());
        assertEquals("SE194249", incident.getSubjectUserCode());
        assertEquals("EVT-UNAUTH-2", incident.getUpgradeEventId());
        verify(cameraAccessLogService).reconcileLateUnauthorizedAccessLog(
                eq(incident.getId()), eq(CAMERA), eq("SE194249"), any(), anyString(),
                eq("UNAUTHORIZED_PERSON"), anyString(), any(), any());
    }

    @Test
    @DisplayName("supersedesSessionId idempotent theo upgradeEventId khi MQTT gửi lại")
    void supersedesSession_duplicateUpgradeEventId_returnsExistingIdempotently() {
        incident.setUpgradeEventId("EVT-SPOOF-DUP");
        incident.setEventType("FACE_SPOOF");
        when(incidentRepository.findByEventId("EVT-SPOOF-DUP")).thenReturn(Optional.empty());
        when(incidentRepository.findByUpgradeEventId("EVT-SPOOF-DUP")).thenReturn(Optional.of(incident));

        IncidentEventDto dup = IncidentEventDto.builder()
                .eventId("EVT-SPOOF-DUP")
                .cameraCode(CAMERA)
                .eventType("FACE_SPOOF")
                .supersedesSessionId(SESSION)
                .build();

        IncidentDetailResponse res = incidentService.ingestIncident(dup);

        assertNotNull(res);
        assertEquals(incident.getId(), res.getId());
        verify(cameraRepository, never()).findByCameraCodeAndDeletedAtIsNull(any());
        verify(incidentRepository, never()).saveAndFlush(any());
    }
}
