package com.fa26se040.icss.service;

import com.fa26se040.icss.consumer.SecurityAlertMqttRouter;
import com.fa26se040.icss.consumer.SecurityIncidentMqttConsumer;
import com.fa26se040.icss.dto.suspicion.SuspicionEventDto;
import com.fa26se040.icss.dto.suspicion.SuspicionResolveEventDto;
import com.fa26se040.icss.dto.suspicion.SuspicionResponse;
import com.fa26se040.icss.entity.Area;
import com.fa26se040.icss.entity.Camera;
import com.fa26se040.icss.entity.SurveillanceSuspicion;
import com.fa26se040.icss.enums.CameraStatus;
import com.fa26se040.icss.enums.ConfigKey;
import com.fa26se040.icss.enums.SuspicionStatus;
import com.fa26se040.icss.enums.SuspicionTrigger;
import com.fa26se040.icss.repository.CameraRepository;
import com.fa26se040.icss.repository.SurveillanceSuspicionRepository;
import com.fa26se040.icss.repository.UserRepository;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.eclipse.paho.client.mqttv3.MqttMessage;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.messaging.simp.SimpMessagingTemplate;

import java.nio.charset.StandardCharsets;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class SuspicionServiceTest {

    @Mock
    private SurveillanceSuspicionRepository suspicionRepository;
    @Mock
    private CameraRepository cameraRepository;
    @Mock
    private UserRepository userRepository;
    @Mock
    private SystemConfigService systemConfigService;
    @Mock
    private SecurityIncidentService securityIncidentService;
    @Mock
    private AuditService auditService;
    @Mock
    private SimpMessagingTemplate messagingTemplate;
    @Mock
    private SecurityIncidentMqttConsumer incidentConsumer;
    @Mock
    private IncidentDeadLetterService deadLetterService;

    private final ObjectMapper objectMapper = new ObjectMapper();
    private SuspicionService service;
    private SecurityAlertMqttRouter router;
    private Camera camera;

    @BeforeEach
    void setUp() {
        service = new SuspicionService(
                suspicionRepository, cameraRepository, userRepository, systemConfigService,
                securityIncidentService, auditService, messagingTemplate, objectMapper
        );
        router = new SecurityAlertMqttRouter(incidentConsumer, service, deadLetterService, objectMapper);
        Area area = Area.builder().id(UUID.randomUUID()).name("Phòng Server").build();
        camera = Camera.builder()
                .id(UUID.randomUUID())
                .cameraCode("CAM-WAKE-01")
                .name("CAM-WAKE-01")
                .status(CameraStatus.ACTIVE)
                .area(area)
                .build();
    }

    @Test
    @DisplayName("ingest hỗ trợ đủ 3 trigger mới (TRAILING, SWALLOWED, PEEL_OFF) và gộp sự kiện đẩy WebSocket")
    void ingestSupportsNewWakeTriggersAndPushesOnMerge() {
        OffsetDateTime now = OffsetDateTime.now();
        when(cameraRepository.findByCameraCodeAndDeletedAtIsNull("CAM-WAKE-01")).thenReturn(Optional.of(camera));
        when(suspicionRepository.existsEvent(any(), any())).thenReturn(false);
        when(suspicionRepository.findMergeCandidates(eq(camera.getId()), eq(SuspicionStatus.PENDING), any(), any()))
                .thenReturn(List.of());
        when(systemConfigService.getIntWithinBounds(ConfigKey.SUSPICION_TTL_MINUTES)).thenReturn(10);
        when(suspicionRepository.saveAndFlush(any(SurveillanceSuspicion.class))).thenAnswer(inv -> {
            SurveillanceSuspicion s = inv.getArgument(0);
            if (s.getId() == null) {
                s.setId(UUID.randomUUID());
            }
            return s;
        });

        for (SuspicionTrigger trigger : List.of(SuspicionTrigger.TRAILING, SuspicionTrigger.SWALLOWED, SuspicionTrigger.PEEL_OFF)) {
            SuspicionEventDto dto = SuspicionEventDto.builder()
                    .eventId("ev-" + trigger.name())
                    .cameraCode("CAM-WAKE-01")
                    .eventType(SuspicionEventDto.EVENT_TYPE)
                    .trigger(trigger.name())
                    .trackIds(List.of(1, 2))
                    .detectedAt(now.toString())
                    .build();
            Optional<SuspicionResponse> res = service.ingest(dto);
            assertThat(res).isPresent();
            assertThat(res.get().trigger()).isEqualTo(trigger);
        }

        // Gộp thêm event vào thẻ đang chờ cũng đẩy cập nhật WebSocket
        SurveillanceSuspicion existing = SurveillanceSuspicion.builder()
                .id(UUID.randomUUID())
                .eventId("ev-1")
                .camera(camera)
                .suspicionType(SuspicionEventDto.EVENT_TYPE)
                .trigger(SuspicionTrigger.SWALLOWED)
                .status(SuspicionStatus.PENDING)
                .evidence(new LinkedHashMap<>(Map.of("events", new ArrayList<>(List.of(
                        new LinkedHashMap<>(Map.of("event_id", "ev-1", "trigger", "SWALLOWED"))
                )))))
                .detectedAt(now)
                .expiresAt(now.plusMinutes(10))
                .build();
        when(suspicionRepository.findMergeCandidates(eq(camera.getId()), eq(SuspicionStatus.PENDING), any(), any()))
                .thenReturn(List.of(existing));

        Optional<SuspicionResponse> merged = service.ingest(SuspicionEventDto.builder()
                .eventId("ev-2")
                .cameraCode("CAM-WAKE-01")
                .eventType(SuspicionEventDto.EVENT_TYPE)
                .trigger("PEEL_OFF")
                .detectedAt(now.plusSeconds(3).toString())
                .build());
        assertThat(merged).isPresent();
        verify(messagingTemplate).convertAndSend(eq(SuspicionService.TOPIC_SUSPICIONS), eq(merged.get()));
    }

    @Test
    @DisplayName("resolveByAi xoá cứng thẻ PENDING đơn lẻ và phát sự kiện DELETED qua /topic/suspicions")
    void resolveByAiDeletesSingleCardAndPublishesDelete() {
        UUID suspicionId = UUID.randomUUID();
        SurveillanceSuspicion entity = SurveillanceSuspicion.builder()
                .id(suspicionId)
                .eventId("ev-single")
                .camera(camera)
                .suspicionType(SuspicionEventDto.EVENT_TYPE)
                .trigger(SuspicionTrigger.TRAILING)
                .status(SuspicionStatus.PENDING)
                .evidence(new LinkedHashMap<>(Map.of("events", List.of(
                        Map.of("event_id", "ev-single", "trigger", "TRAILING")
                ))))
                .detectedAt(OffsetDateTime.now())
                .expiresAt(OffsetDateTime.now().plusMinutes(10))
                .build();

        when(suspicionRepository.findIdByEventOrMergedEvent(eq("ev-single"), any())).thenReturn(Optional.of(suspicionId));
        when(suspicionRepository.findByIdForUpdate(suspicionId)).thenReturn(Optional.of(entity));

        boolean resolved = service.resolveByAi(SuspicionResolveEventDto.builder()
                .eventId("res-1")
                .cameraCode("CAM-WAKE-01")
                .eventType(SuspicionResolveEventDto.EVENT_TYPE)
                .targetEventId("ev-single")
                .resolutionReason("AUTHORIZED_LATE")
                .userCode("SE0001")
                .build());

        assertThat(resolved).isTrue();
        verify(suspicionRepository).delete(entity);
        verify(suspicionRepository).flush();

        @SuppressWarnings("unchecked")
        ArgumentCaptor<Map<String, Object>> payloadCaptor = ArgumentCaptor.forClass(Map.class);
        verify(messagingTemplate).convertAndSend(eq(SuspicionService.TOPIC_SUSPICIONS), payloadCaptor.capture());
        Map<String, Object> pushed = payloadCaptor.getValue();
        assertThat(pushed.get("id")).isEqualTo(suspicionId);
        assertThat(pushed.get("status")).isEqualTo("DELETED");
        assertThat(pushed.get("deleted")).isEqualTo(true);
        assertThat(pushed.get("resolutionReason")).isEqualTo("AUTHORIZED_LATE");
    }

    @Test
    @DisplayName("resolveByAi trên thẻ gộp 2 sự kiện: gỡ sự kiện đầu, nâng cấp trigger/ảnh sang sự kiện thứ 2")
    void resolveByAiPartialMergedCardPromotesHeadWithoutDeleting() {
        UUID suspicionId = UUID.randomUUID();
        Map<String, Object> ev1 = new LinkedHashMap<>();
        ev1.put("event_id", "ev-1");
        ev1.put("trigger", "SWALLOWED");
        ev1.put("snapshot_path", "security-evidence/ev1.jpg");
        ev1.put("crop_path", "security-evidence/ev1_crop.jpg");

        Map<String, Object> ev2 = new LinkedHashMap<>();
        ev2.put("event_id", "ev-2");
        ev2.put("trigger", "PEEL_OFF");
        ev2.put("snapshot_path", "security-evidence/ev2.jpg");
        ev2.put("crop_path", "security-evidence/ev2_crop.jpg");

        SurveillanceSuspicion entity = SurveillanceSuspicion.builder()
                .id(suspicionId)
                .eventId("ev-1")
                .camera(camera)
                .suspicionType(SuspicionEventDto.EVENT_TYPE)
                .trigger(SuspicionTrigger.SWALLOWED)
                .status(SuspicionStatus.PENDING)
                .snapshotPath("security-evidence/ev1.jpg")
                .cropPath("security-evidence/ev1_crop.jpg")
                .evidence(new LinkedHashMap<>(Map.of("events", List.of(ev1, ev2))))
                .detectedAt(OffsetDateTime.now())
                .expiresAt(OffsetDateTime.now().plusMinutes(10))
                .build();

        when(suspicionRepository.findIdByEventOrMergedEvent(eq("ev-1"), any())).thenReturn(Optional.of(suspicionId));
        when(suspicionRepository.findByIdForUpdate(suspicionId)).thenReturn(Optional.of(entity));
        when(suspicionRepository.saveAndFlush(any())).thenAnswer(inv -> inv.getArgument(0));

        boolean resolved = service.resolveByAi(SuspicionResolveEventDto.builder()
                .eventId("res-1")
                .targetEventId("ev-1")
                .resolutionReason("SUPERSEDED_BY_INCIDENT")
                .build());

        assertThat(resolved).isTrue();
        verify(suspicionRepository, never()).delete(any());
        assertThat(entity.getEventId()).isEqualTo("ev-2");
        assertThat(entity.getTrigger()).isEqualTo(SuspicionTrigger.PEEL_OFF);
        assertThat(entity.getSnapshotPath()).isEqualTo("security-evidence/ev2.jpg");
        assertThat(entity.getCropPath()).isEqualTo("security-evidence/ev2_crop.jpg");
        assertThat((List<?>) entity.getEvidence().get("events")).hasSize(1);
        verify(messagingTemplate).convertAndSend(eq(SuspicionService.TOPIC_SUSPICIONS), any(SuspicionResponse.class));
    }

    @Test
    @DisplayName("resolveByAi idempotent khi thẻ đã ESCALATED và Router chuyển tin lỗi vào dead-letter")
    void resolveByAiIdempotentAndRouterDeadLetter() throws Exception {
        UUID suspicionId = UUID.randomUUID();
        SurveillanceSuspicion escalated = SurveillanceSuspicion.builder()
                .id(suspicionId)
                .eventId("ev-done")
                .camera(camera)
                .status(SuspicionStatus.ESCALATED)
                .build();
        when(suspicionRepository.findIdByEventOrMergedEvent(eq("ev-done"), any())).thenReturn(Optional.of(suspicionId));
        when(suspicionRepository.findByIdForUpdate(suspicionId)).thenReturn(Optional.of(escalated));

        assertThat(service.resolveByAi(SuspicionResolveEventDto.builder().targetEventId("ev-done").build())).isFalse();
        verify(suspicionRepository, never()).delete(any());

        assertThatThrownBy(() -> service.resolveByAi(SuspicionResolveEventDto.builder().targetEventId("  ").build()))
                .isInstanceOf(IllegalArgumentException.class);

        String badJson = "{\"event_id\":\"res-bad\",\"event_type\":\"TAILGATING_RESOLVED\",\"target_event_id\":\"\"}";
        router.messageArrived("campus/alerts/incidents", new MqttMessage(badJson.getBytes(StandardCharsets.UTF_8)));
        verify(deadLetterService).record(eq("campus/alerts/incidents"), eq(badJson), eq("res-bad"), any(), any(), any());
        verify(incidentConsumer, never()).messageArrived(any(), any());
    }
}
