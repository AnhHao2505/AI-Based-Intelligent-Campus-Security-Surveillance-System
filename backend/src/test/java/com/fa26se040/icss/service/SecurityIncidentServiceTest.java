package com.fa26se040.icss.service;

import com.fa26se040.icss.dto.incident.IncidentClaimResponse;
import com.fa26se040.icss.dto.incident.IncidentDetailResponse;
import com.fa26se040.icss.dto.incident.IncidentEventDto;
import com.fa26se040.icss.dto.incident.IncidentResolveRequest;
import com.fa26se040.icss.entity.Area;
import com.fa26se040.icss.entity.GuardShift;
import com.fa26se040.icss.entity.IncidentEscalation;
import com.fa26se040.icss.entity.SecurityIncident;
import com.fa26se040.icss.entity.User;
import com.fa26se040.icss.enums.IncidentOutcome;
import com.fa26se040.icss.enums.IncidentResolutionCategory;
import com.fa26se040.icss.enums.IncidentStatus;
import com.fa26se040.icss.enums.Role;
import com.fa26se040.icss.enums.ShiftStatus;
import com.fa26se040.icss.enums.ShiftType;
import com.fa26se040.icss.entity.Camera;
import com.fa26se040.icss.repository.CameraRepository;
import com.fa26se040.icss.repository.IncidentEscalationRepository;
import com.fa26se040.icss.repository.OnDutyGuardQueryRepository;
import com.fa26se040.icss.repository.SecurityIncidentRepository;
import com.fa26se040.icss.repository.UserRepository;
import com.fa26se040.icss.repository.GuardShiftRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.mockito.ArgumentCaptor;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.aop.framework.ProxyFactory;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.dao.OptimisticLockingFailureException;
import org.springframework.messaging.simp.SimpMessagingTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.AnnotationTransactionAttributeSource;
import org.springframework.transaction.interceptor.TransactionInterceptor;
import org.springframework.transaction.support.SimpleTransactionStatus;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionSynchronizationUtils;

import java.sql.SQLException;

import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class SecurityIncidentServiceTest {

    @Mock
    private SecurityIncidentRepository incidentRepository;

    @Mock
    private CameraRepository cameraRepository;

    @Mock
    private UserRepository userRepository;

    @Mock
    private SimpMessagingTemplate messagingTemplate;

    @Mock
    private CameraAccessLogService cameraAccessLogService;

    @Mock
    private GuardShiftRepository guardShiftRepository;

    @Mock
    private IncidentRecipientResolver incidentRecipientResolver;

    @Mock
    private IncidentEscalationRepository incidentEscalationRepository;
    @Mock
    private com.fa26se040.icss.config.AiServiceRestTemplate restTemplate;

    @InjectMocks
    private SecurityIncidentService incidentService;

    private User guardUser;
    private Area area;
    private SecurityIncident incident;

    @BeforeEach
    void setUp() {
        guardUser = User.builder()
                .id(UUID.randomUUID())
                .fullName("Trần Văn Bảo")
                .userCode("BV-001")
                .email("guard.bao@fpt.edu.vn")
                .role(Role.GUARD)
                .build();

        area = Area.builder()
                .id(UUID.randomUUID())
                .name("Sảnh Tòa Alpha")
                .building("TOA_ALPHA")
                .build();

        incident = SecurityIncident.builder()
                .id(UUID.randomUUID())
                .cameraCode("CAM-001")
                .area(area)
                .building("TOA_ALPHA")
                .eventType("UNAUTHORIZED_ENTRY")
                .status(IncidentStatus.NEW)
                .version(0)
                .detectedAt(OffsetDateTime.now())
                .build();
    }

    @Test
    @DisplayName("Ingest sự cố từ AI và đẩy WebSocket tới topic tòa nhà thành công")
    void testIngestIncident_SuccessAndDispatchesToWebSocket() {
        IncidentEventDto eventDto = IncidentEventDto.builder()
                .eventId("EVT-100")
                .cameraCode("CAM-001")
                .eventType("UNAUTHORIZED_ENTRY")
                .imageUrl("http://minio:9000/security-evidence/snap.jpg")
                .build();

        when(cameraRepository.findByCameraCodeAndDeletedAtIsNull("CAM-001"))
                .thenReturn(Optional.of(Camera.builder().cameraCode("CAM-001").area(area).build()));
        when(incidentRepository.save(any())).thenReturn(incident);

        IncidentDetailResponse result = incidentService.ingestIncident(eventDto);

        assertNotNull(result);
        assertEquals("CAM-001", result.getCameraCode());
        assertEquals("TOA_ALPHA", result.getBuilding());
        // Verify WebSocket dispatch
        verify(messagingTemplate, times(1)).convertAndSend(eq("/topic/buildings/TOA_ALPHA/alerts"), any(Object.class));
        verify(messagingTemplate, times(1)).convertAndSend(eq("/topic/security-alerts"), any(Object.class));
    }

    @Test
    @DisplayName("Ingest sự cố ném lỗi IllegalArgumentException khi camera chưa được gán khu vực")
    void testIngestIncident_ThrowsException_WhenCameraHasNoArea() {
        IncidentEventDto eventDto = IncidentEventDto.builder()
                .eventId("EVT-101")
                .cameraCode("CAM-UNASSIGNED")
                .eventType("UNAUTHORIZED_ENTRY")
                .imageUrl("http://minio:9000/security-evidence/snap.jpg")
                .build();

        when(cameraRepository.findByCameraCodeAndDeletedAtIsNull("CAM-UNASSIGNED"))
                .thenReturn(Optional.of(Camera.builder().cameraCode("CAM-UNASSIGNED").area(null).build()));

        IllegalArgumentException ex = assertThrows(IllegalArgumentException.class,
                () -> incidentService.ingestIncident(eventDto));

        assertTrue(ex.getMessage().contains("chưa được gán vào khu vực hoạt động"));
        verify(incidentRepository, never()).save(any());
    }

    @Test
    @DisplayName("TC-AIP-05 (G4 P1): payload cảnh báo có ai_profile_version -> lưu vào sự cố, DTO chi tiết trả lại; thiếu khoá -> null")
    void ingest_storesAiProfileVersion() throws Exception {
        IncidentEventDto withVersion = new com.fasterxml.jackson.databind.ObjectMapper().readValue(
                "{\"event_id\":\"EVT-AIP-05\",\"camera_code\":\"CAM-001\",\"event_type\":\"UNAUTHORIZED_ENTRY\","
                        + "\"ai_profile_version\":7}", IncidentEventDto.class);
        assertEquals(7, withVersion.getAiProfileVersion());
        when(cameraRepository.findByCameraCodeAndDeletedAtIsNull("CAM-001"))
                .thenReturn(Optional.of(Camera.builder().cameraCode("CAM-001").area(area).build()));
        when(incidentRepository.save(any())).thenAnswer(inv -> {
            SecurityIncident i = inv.getArgument(0);
            i.setId(UUID.randomUUID());
            return i;
        });

        IncidentDetailResponse result = incidentService.ingestIncident(withVersion);

        ArgumentCaptor<SecurityIncident> saved = ArgumentCaptor.forClass(SecurityIncident.class);
        verify(incidentRepository).save(saved.capture());
        assertEquals(7, saved.getValue().getAiProfileVersion());
        assertEquals(7, result.getAiProfileVersion());

        IncidentEventDto legacy = IncidentEventDto.builder()
                .eventId("EVT-AIP-05-OLD").cameraCode("CAM-001").eventType("UNAUTHORIZED_ENTRY").build();
        IncidentDetailResponse legacyResult = incidentService.ingestIncident(legacy);
        assertNull(legacyResult.getAiProfileVersion());
    }

    // ===== BR-IE-01 / BR-IE-02 / BR-IE-03: gửi bảo vệ đang trực + tạo bản ghi leo thang =====

    private static final ZoneId VN_ZONE = ZoneId.of("Asia/Ho_Chi_Minh");

    private IncidentEventDto alertEvent() {
        return IncidentEventDto.builder()
                .eventId("EVT-IE")
                .cameraCode("CAM-001")
                .eventType("UNAUTHORIZED_ENTRY")
                .imageUrl("http://minio:9000/security-evidence/snap.jpg")
                .build();
    }

    private void stubCameraAndSave() {
        when(cameraRepository.findByCameraCodeAndDeletedAtIsNull("CAM-001"))
                .thenReturn(Optional.of(Camera.builder().cameraCode("CAM-001").area(area).build()));
        when(incidentRepository.save(any())).thenReturn(incident);
    }

    private static User guard(String name) {
        return User.builder().id(UUID.randomUUID()).fullName(name).email(UUID.randomUUID() + "@fpt.edu.vn").role(Role.GUARD).build();
    }

    /** Ca CHECKED_IN từ start tới end (giờ Việt Nam); qua nửa đêm thì end &lt; start như dữ liệu thật. */
    private static GuardShift checkedInShift(User guard, LocalDateTime start, LocalDateTime end) {
        return GuardShift.builder()
                .id(UUID.randomUUID())
                .guard(guard)
                .shiftDate(start.toLocalDate())
                .shiftType(ShiftType.SHIFT_MORNING)
                .startTime(start.toLocalTime())
                .endTime(end.toLocalTime())
                .status(ShiftStatus.CHECKED_IN)
                .build();
    }

    private static String guardTopic(User guard) {
        return "/topic/guards/" + guard.getId() + "/alerts";
    }

    @Test
    @DisplayName("BR-IE-01: gửi kênh riêng của từng bảo vệ đang trực, payload giữ nguyên")
    void ingest_dispatchesToEveryOnDutyGuardTopic() {
        stubCameraAndSave();
        User guardA = guard("Bảo vệ A");
        User guardB = guard("Bảo vệ B");
        when(incidentRecipientResolver.findOnDutyGuards(any())).thenReturn(List.of(guardA, guardB));

        IncidentDetailResponse result = incidentService.ingestIncident(alertEvent());

        verify(messagingTemplate).convertAndSend(eq(guardTopic(guardA)), same((Object) result));
        verify(messagingTemplate).convertAndSend(eq(guardTopic(guardB)), same((Object) result));
    }

    @Test
    @DisplayName("BR-IE-03: tạo đúng 1 bản ghi leo thang, guard_recipient_count = số bảo vệ đã gửi")
    void ingest_createsOneEscalationWithRecipientCount() {
        stubCameraAndSave();
        when(incidentRecipientResolver.findOnDutyGuards(any())).thenReturn(List.of(guard("A"), guard("B")));

        incidentService.ingestIncident(alertEvent());

        ArgumentCaptor<IncidentEscalation> captor = ArgumentCaptor.forClass(IncidentEscalation.class);
        verify(incidentEscalationRepository, times(1)).save(captor.capture());
        IncidentEscalation escalation = captor.getValue();
        assertSame(incident, escalation.getIncident());
        assertEquals(2, escalation.getGuardRecipientCount());
        assertNotNull(escalation.getGuardsNotifiedAt());
        assertNull(escalation.getClosedAt());
        assertNull(escalation.getFmEscalatedAt());
    }

    @Test
    @DisplayName("BR-IE-02: bảo vệ hết ca (quên trả ca) -> KHÔNG nhận")
    void ingest_guardOffShift_notNotified() {
        stubCameraAndSave();
        User onDuty = guard("Bảo vệ đang trực");
        User offShift = guard("Bảo vệ hết ca");
        LocalDateTime nowVn = LocalDateTime.now(VN_ZONE);
        OnDutyGuardQueryRepository shiftQuery = mock(OnDutyGuardQueryRepository.class);
        when(shiftQuery.findByStatusInAndShiftDateBetween(any(), any(), any())).thenReturn(List.of(
                checkedInShift(onDuty, nowVn.minusHours(1), nowVn.plusHours(1)),
                checkedInShift(offShift, nowVn.minusHours(3), nowVn.minusHours(1))));
        SecurityIncidentService service = new SecurityIncidentService(incidentRepository, cameraRepository, userRepository,
                messagingTemplate, cameraAccessLogService, guardShiftRepository,
                new IncidentRecipientResolver(shiftQuery, mock(SystemConfigService.class)), incidentEscalationRepository, mock(IncidentSeverityResolver.class), null);

        IncidentDetailResponse result = service.ingestIncident(alertEvent());

        verify(messagingTemplate).convertAndSend(eq(guardTopic(onDuty)), same((Object) result));
        verify(messagingTemplate, never()).convertAndSend(eq(guardTopic(offShift)), any(Object.class));
        ArgumentCaptor<IncidentEscalation> captor = ArgumentCaptor.forClass(IncidentEscalation.class);
        verify(incidentEscalationRepository).save(captor.capture());
        assertEquals(1, captor.getValue().getGuardRecipientCount());
    }

    // ===== G1 / G2 (C1): miễn cảnh báo xâm nhập ban đêm cho bảo vệ đang trong ca =====

    private static final int CHECK_IN_WINDOW = 5;

    private IncidentEventDto intrusionEventOf(User guard) {
        return IncidentEventDto.builder()
                .eventId("AI-NIGHT-" + UUID.randomUUID())
                .cameraCode("CAM-001")
                .eventType("PERSON_INTRUSION")
                .details("[PERSON_INTRUSION] Phát hiện: " + guard.getFullName() + " (" + guard.getUserCode() + ") ngoài giờ hoạt động")
                .imageUrl("http://minio:9000/security-evidence/snap.jpg")
                .build();
    }

    /** Service với resolver thật (C1) trên query ca giả lập; N = 5 phút. */
    private SecurityIncidentService serviceWithRealResolver(OnDutyGuardQueryRepository shiftQuery) {
        SystemConfigService config = mock(SystemConfigService.class);
        when(config.getIntWithinBounds(com.fa26se040.icss.enums.ConfigKey.GUARD_SHIFT_CHECK_IN_WINDOW_MINUTES))
                .thenReturn(CHECK_IN_WINDOW);
        return new SecurityIncidentService(incidentRepository, cameraRepository, userRepository,
                messagingTemplate, cameraAccessLogService, guardShiftRepository,
                new IncidentRecipientResolver(shiftQuery, config), incidentEscalationRepository,
                mock(IncidentSeverityResolver.class), null);
    }

    private User nightGuard(int accessLevel) {
        User g = User.builder().id(UUID.randomUUID()).fullName("Lê Văn Trực").userCode("BV900")
                .email("bv900@fpt.edu.vn").role(Role.GUARD).accessLevel(accessLevel).build();
        when(userRepository.findByUserCodeAndDeletedAtIsNull("BV900")).thenReturn(Optional.of(g));
        when(userRepository.findById(g.getId())).thenReturn(Optional.of(g));
        return g;
    }

    private void stubIntrusionCamera(Area cameraArea) {
        when(cameraRepository.findByCameraCodeAndDeletedAtIsNull("CAM-001"))
                .thenReturn(Optional.of(Camera.builder().cameraCode("CAM-001").area(cameraArea).build()));
    }

    private static Area areaOf(String name, String building, com.fa26se040.icss.enums.AreaLevel level) {
        return Area.builder().id(UUID.randomUUID()).name(name).building(building).areaLevel(level).build();
    }

    private static GuardShift shiftOf(User guard, LocalDateTime start, LocalDateTime end, ShiftStatus status,
                                      com.fa26se040.icss.entity.Building building) {
        GuardShift s = checkedInShift(guard, start, end);
        s.setStatus(status);
        s.setBuilding(building);
        return s;
    }

    @Test
    @DisplayName("C1: bảo vệ có ca SCHEDULED đã quá start + N, chưa nhận ca, vào khu ban đêm -> tạo sự cố")
    void nightIntrusion_scheduledOverdueGuard_createsIncident() {
        User g = nightGuard(3);
        LocalDateTime nowVn = LocalDateTime.now(VN_ZONE);
        OnDutyGuardQueryRepository shiftQuery = mock(OnDutyGuardQueryRepository.class);
        when(shiftQuery.findByGuardIdAndStatusInAndShiftDateBetween(eq(g.getId()), any(), any(), any()))
                .thenReturn(List.of(shiftOf(g, nowVn.minusMinutes(CHECK_IN_WINDOW + 1L), nowVn.plusHours(4),
                        ShiftStatus.SCHEDULED, null)));
        stubIntrusionCamera(areaOf("Kho Tòa Alpha", "TOA_ALPHA", com.fa26se040.icss.enums.AreaLevel.CONFIDENTIAL));
        when(incidentRepository.save(any())).thenReturn(incident);

        IncidentDetailResponse result = serviceWithRealResolver(shiftQuery).ingestIncident(intrusionEventOf(g));

        assertNotNull(result);
        verify(incidentRepository).save(argThat(i -> "PERSON_INTRUSION".equals(i.getEventType())
                && "BV900".equals(i.getSubjectUserCode())));
    }

    @Test
    @DisplayName("G1: bảo vệ CHECKED_IN trực Tòa Beta, vào khu thuộc Tòa Alpha ban đêm -> không tạo sự cố")
    void nightIntrusion_checkedInGuardOtherBuilding_exemptCampusWide() {
        User g = nightGuard(2);
        LocalDateTime nowVn = LocalDateTime.now(VN_ZONE);
        com.fa26se040.icss.entity.Building beta = com.fa26se040.icss.entity.Building.builder()
                .id(UUID.randomUUID()).name("Tòa Beta").build();
        OnDutyGuardQueryRepository shiftQuery = mock(OnDutyGuardQueryRepository.class);
        when(shiftQuery.findByGuardIdAndStatusInAndShiftDateBetween(eq(g.getId()), any(), any(), any()))
                .thenReturn(List.of(shiftOf(g, nowVn.minusHours(1), nowVn.plusHours(1), ShiftStatus.CHECKED_IN, beta)));
        stubIntrusionCamera(areaOf("Sảnh Tòa Alpha", "TOA_ALPHA", com.fa26se040.icss.enums.AreaLevel.CONFIDENTIAL));

        IncidentDetailResponse result = serviceWithRealResolver(shiftQuery).ingestIncident(intrusionEventOf(g));

        assertNull(result);
        verify(incidentRepository, never()).save(any());
    }

    @Test
    @DisplayName("G2: bảo vệ CHECKED_IN (cấp 2) vào khu Bảo mật cao (cấp 3) ban đêm -> tạo sự cố")
    void nightIntrusion_checkedInGuardBelowAreaLevel_createsIncident() {
        User g = nightGuard(2);
        LocalDateTime nowVn = LocalDateTime.now(VN_ZONE);
        OnDutyGuardQueryRepository shiftQuery = mock(OnDutyGuardQueryRepository.class);
        when(shiftQuery.findByGuardIdAndStatusInAndShiftDateBetween(eq(g.getId()), any(), any(), any()))
                .thenReturn(List.of(shiftOf(g, nowVn.minusHours(1), nowVn.plusHours(1), ShiftStatus.CHECKED_IN, null)));
        stubIntrusionCamera(areaOf("Phòng máy chủ", "TOA_ALPHA", com.fa26se040.icss.enums.AreaLevel.HIGHLY_CONFIDENTIAL));
        when(incidentRepository.save(any())).thenReturn(incident);

        IncidentDetailResponse result = serviceWithRealResolver(shiftQuery).ingestIncident(intrusionEventOf(g));

        assertNotNull(result);
        verify(incidentRepository).save(argThat(i -> "PERSON_INTRUSION".equals(i.getEventType())));
    }

    @Test
    @DisplayName("G2: bảo vệ CHECKED_IN cấp 3 vào khu Bảo mật cao ban đêm -> không tạo sự cố")
    void nightIntrusion_checkedInGuardAtAreaLevel_exempt() {
        User g = nightGuard(3);
        LocalDateTime nowVn = LocalDateTime.now(VN_ZONE);
        OnDutyGuardQueryRepository shiftQuery = mock(OnDutyGuardQueryRepository.class);
        when(shiftQuery.findByGuardIdAndStatusInAndShiftDateBetween(eq(g.getId()), any(), any(), any()))
                .thenReturn(List.of(shiftOf(g, nowVn.minusHours(1), nowVn.plusHours(1), ShiftStatus.CHECKED_IN, null)));
        stubIntrusionCamera(areaOf("Phòng máy chủ", "TOA_ALPHA", com.fa26se040.icss.enums.AreaLevel.HIGHLY_CONFIDENTIAL));

        assertNull(serviceWithRealResolver(shiftQuery).ingestIncident(intrusionEventOf(g)));
        verify(incidentRepository, never()).save(any());
    }

    @Test
    @DisplayName("BR-IE-01: topic toà nhà và /topic/security-alerts vẫn gửi như cũ")
    void ingest_buildingAndGlobalTopicsUnchanged() {
        stubCameraAndSave();
        when(incidentRecipientResolver.findOnDutyGuards(any())).thenReturn(List.of(guard("A")));

        IncidentDetailResponse result = incidentService.ingestIncident(alertEvent());

        verify(messagingTemplate, times(1)).convertAndSend(eq("/topic/buildings/TOA_ALPHA/alerts"), same((Object) result));
        verify(messagingTemplate, times(1)).convertAndSend(eq("/topic/security-alerts"), same((Object) result));
    }

    @Test
    @DisplayName("Không có bảo vệ đang trực -> vẫn tạo bản ghi leo thang với 0 người nhận (BR-IE-05)")
    void ingest_noOnDutyGuard_escalationWithZeroRecipients() {
        stubCameraAndSave();
        when(incidentRecipientResolver.findOnDutyGuards(any())).thenReturn(List.of());

        incidentService.ingestIncident(alertEvent());

        ArgumentCaptor<IncidentEscalation> captor = ArgumentCaptor.forClass(IncidentEscalation.class);
        verify(incidentEscalationRepository).save(captor.capture());
        assertEquals(0, captor.getValue().getGuardRecipientCount());
        verify(messagingTemplate, never()).convertAndSend(startsWith("/topic/guards/"), any(Object.class));
    }

    @Test
    @DisplayName("Resolver lỗi -> sự cố vẫn tạo, bản ghi leo thang 0 người nhận để FM nhận ở lần chạy kế")
    void ingest_resolverFails_incidentStillCreated() {
        stubCameraAndSave();
        when(incidentRecipientResolver.findOnDutyGuards(any())).thenThrow(new IllegalStateException("resolver hỏng"));

        IncidentDetailResponse result = incidentService.ingestIncident(alertEvent());

        assertNotNull(result);
        ArgumentCaptor<IncidentEscalation> captor = ArgumentCaptor.forClass(IncidentEscalation.class);
        verify(incidentEscalationRepository).save(captor.capture());
        assertEquals(0, captor.getValue().getGuardRecipientCount());
        verify(messagingTemplate).convertAndSend(eq("/topic/security-alerts"), same((Object) result));
    }

    @Test
    @DisplayName("Lưu bản ghi leo thang lỗi (tầng Java) -> sự cố vẫn trả về, topic toà nhà / toàn cục vẫn gửi")
    void ingest_escalationSaveFails_incidentStillReturned() {
        stubCameraAndSave();
        when(incidentRecipientResolver.findOnDutyGuards(any())).thenReturn(List.of(guard("A")));
        when(incidentEscalationRepository.save(any())).thenThrow(new IllegalStateException("lưu lỗi"));

        IncidentDetailResponse result = incidentService.ingestIncident(alertEvent());

        assertNotNull(result);
        verify(messagingTemplate).convertAndSend(eq("/topic/buildings/TOA_ALPHA/alerts"), same((Object) result));
        verify(messagingTemplate).convertAndSend(eq("/topic/security-alerts"), same((Object) result));
    }

    // ===== Chống tạo trùng theo event_id =====

    @Test
    @DisplayName("Cùng event_id gửi 2 lần -> lần 2 trả sự cố cũ, không lưu, không gửi WebSocket, không tạo leo thang")
    void ingest_sameEventIdTwice_secondReturnsExistingWithoutSideEffects() {
        stubCameraAndSave();
        when(incidentRecipientResolver.findOnDutyGuards(any())).thenReturn(List.of(guard("A")));
        when(incidentRepository.findByEventId("EVT-IE")).thenReturn(Optional.empty(), Optional.of(incident));

        IncidentDetailResponse first = incidentService.ingestIncident(alertEvent());
        clearInvocations(incidentRepository, cameraRepository, messagingTemplate, cameraAccessLogService,
                incidentRecipientResolver, incidentEscalationRepository);

        IncidentDetailResponse second = incidentService.ingestIncident(alertEvent());

        assertNotNull(first);
        assertNotNull(second);
        assertEquals(incident.getId(), second.getId());
        verify(incidentRepository).findByEventId("EVT-IE");
        verify(incidentRepository, never()).save(any());
        verify(incidentRepository, never()).flush();
        verifyNoInteractions(messagingTemplate, incidentEscalationRepository, incidentRecipientResolver,
                cameraRepository, cameraAccessLogService);
    }

    @Test
    @DisplayName("event_id null gửi 2 lần -> tạo 2 sự cố như cũ, không tra theo event_id")
    void ingest_nullEventIdTwice_createsTwoIncidents() {
        stubCameraAndSave();
        when(incidentRecipientResolver.findOnDutyGuards(any())).thenReturn(List.of(guard("A")));
        IncidentEventDto noEventId = alertEvent();
        noEventId.setEventId(null);

        incidentService.ingestIncident(noEventId);
        incidentService.ingestIncident(noEventId);

        verify(incidentRepository, never()).findByEventId(any());
        verify(incidentRepository, times(2)).save(any());
        verify(incidentEscalationRepository, times(2)).save(any());
        verify(messagingTemplate, times(2)).convertAndSend(eq("/topic/security-alerts"), any(Object.class));
    }

    @Test
    @DisplayName("event_id rỗng (chỉ khoảng trắng) -> chạy như cũ, không tra theo event_id")
    void ingest_blankEventId_runsAsBefore() {
        stubCameraAndSave();
        IncidentEventDto blankEventId = alertEvent();
        blankEventId.setEventId("   ");

        IncidentDetailResponse result = incidentService.ingestIncident(blankEventId);

        assertNotNull(result);
        verify(incidentRepository, never()).findByEventId(any());
        verify(incidentRepository).save(any());
    }

    @Test
    @DisplayName("event_id mới -> lưu và flush ngay sau save, trước khi gửi WebSocket")
    void ingest_newEventId_flushesBeforeDispatch() {
        stubCameraAndSave();

        incidentService.ingestIncident(alertEvent());

        org.mockito.InOrder inOrder = inOrder(incidentRepository, messagingTemplate);
        inOrder.verify(incidentRepository).findByEventId("EVT-IE");
        inOrder.verify(incidentRepository).save(any());
        inOrder.verify(incidentRepository).flush();
        inOrder.verify(messagingTemplate).convertAndSend(eq("/topic/security-alerts"), any(Object.class));
    }

    @Test
    @DisplayName("Tiếp nhận (Claim) sự cố thành công khi còn trạng thái NEW")
    void testClaimIncident_Success() {
        when(incidentRepository.findById(incident.getId())).thenReturn(Optional.of(incident));
        when(userRepository.findByEmail(guardUser.getEmail())).thenReturn(Optional.of(guardUser));
        when(incidentRecipientResolver.isGuardOnShift(eq(guardUser), any())).thenReturn(true);
        when(incidentRepository.saveAndFlush(any())).thenReturn(incident);

        IncidentClaimResponse result = incidentService.claimIncident(incident.getId(), guardUser.getEmail());

        assertNotNull(result);
        assertEquals(IncidentStatus.CLAIMED.name(), result.getStatus());
        assertEquals("Trần Văn Bảo", result.getClaimantName());
        verify(messagingTemplate, times(1)).convertAndSend(eq("/topic/incidents/updates"), any(Object.class));
    }

    @Test
    @DisplayName("Tiếp nhận (Claim) thất bại nếu sự việc đã được người khác claim trước")
    void testClaimIncident_Fail_AlreadyClaimed() {
        User firstGuard = User.builder().id(UUID.randomUUID()).fullName("Lê Văn Nhất").build();
        incident.setStatus(IncidentStatus.CLAIMED);
        incident.setClaimedBy(firstGuard);

        when(incidentRepository.findById(incident.getId())).thenReturn(Optional.of(incident));

        IllegalStateException ex = assertThrows(IllegalStateException.class,
                () -> incidentService.claimIncident(incident.getId(), guardUser.getEmail()));

        assertTrue(ex.getMessage().contains("Lê Văn Nhất"));
        verify(incidentRepository, never()).saveAndFlush(any());
    }

    @Test
    @DisplayName("G3: claim ở BROADCAST khi bảo vệ không trong ca (C1) -> INCIDENT_CLAIM_NOT_ON_SHIFT, không ghi")
    void claim_guardNotOnShift_rejected() {
        when(incidentRepository.findById(incident.getId())).thenReturn(Optional.of(incident));
        when(userRepository.findByEmail(guardUser.getEmail())).thenReturn(Optional.of(guardUser));
        when(incidentRecipientResolver.isGuardOnShift(eq(guardUser), any())).thenReturn(false);

        com.fa26se040.icss.exception.IncidentClaimNotAllowedException ex = assertThrows(
                com.fa26se040.icss.exception.IncidentClaimNotAllowedException.class,
                () -> incidentService.claimIncident(incident.getId(), guardUser.getEmail()));

        assertEquals("INCIDENT_CLAIM_NOT_ON_SHIFT", ex.getErrorCode());
        assertEquals("Bạn không trong ca trực nên không thể nhận sự cố này", ex.getMessage());
        assertFalse(IllegalStateException.class.isAssignableFrom(ex.getClass()), "Không được rơi vào nhánh 409");
        verify(incidentRepository, never()).saveAndFlush(any());
        assertEquals(IncidentStatus.NEW, incident.getStatus());
    }

    @Test
    @DisplayName("G4: bảo vệ là người bị nhận diện trong sự cố (so trim, không phân biệt hoa thường) -> INCIDENT_CLAIM_SUBJECT_CONFLICT")
    void claim_guardIsSubject_rejected() {
        guardUser.setUserCode("BV001");
        incident.setSubjectUserCode(" bv001 ");
        when(incidentRepository.findById(incident.getId())).thenReturn(Optional.of(incident));
        when(userRepository.findByEmail(guardUser.getEmail())).thenReturn(Optional.of(guardUser));
        when(incidentRecipientResolver.isGuardOnShift(eq(guardUser), any())).thenReturn(true);

        com.fa26se040.icss.exception.IncidentClaimNotAllowedException ex = assertThrows(
                com.fa26se040.icss.exception.IncidentClaimNotAllowedException.class,
                () -> incidentService.claimIncident(incident.getId(), guardUser.getEmail()));

        assertEquals("INCIDENT_CLAIM_SUBJECT_CONFLICT", ex.getErrorCode());
        verify(incidentRepository, never()).saveAndFlush(any());
    }

    @Test
    @DisplayName("Giải quyết sự cố với kết quả VERIFIED (Xác thực vi phạm)")
    void testResolveIncident_Verified_Success() {
        incident.setStatus(IncidentStatus.CLAIMED);
        incident.setClaimedBy(guardUser);

        when(incidentRepository.findById(incident.getId())).thenReturn(Optional.of(incident));
        when(userRepository.findByEmail(guardUser.getEmail())).thenReturn(Optional.of(guardUser));
        when(incidentRepository.saveAndFlush(any())).thenReturn(incident);

        IncidentResolveRequest req = IncidentResolveRequest.builder()
                .outcome(IncidentOutcome.VERIFIED)
                .resolutionCategory(IncidentResolutionCategory.REMINDED_DISPERSED)
                .resolutionNotes("Đã nhắc nhở và giải tán sinh viên")
                .build();

        IncidentDetailResponse result = incidentService.resolveIncident(incident.getId(), req, guardUser.getEmail());

        assertNotNull(result);
        assertEquals(IncidentStatus.RESOLVED_VERIFIED, incident.getStatus());
        assertEquals(IncidentOutcome.VERIFIED, incident.getOutcome());
        assertEquals(IncidentResolutionCategory.REMINDED_DISPERSED, incident.getResolutionCategory());
        verify(messagingTemplate, times(1)).convertAndSend(eq("/topic/incidents/updates"), any(Object.class));
    }

    @Test
    @DisplayName("Giải quyết sự cố với kết quả DISMISSED (Bác bỏ / Báo động giả)")
    void testResolveIncident_Dismissed_Success() {
        incident.setStatus(IncidentStatus.CLAIMED);
        incident.setClaimedBy(guardUser);

        when(incidentRepository.findById(incident.getId())).thenReturn(Optional.of(incident));
        when(userRepository.findByEmail(guardUser.getEmail())).thenReturn(Optional.of(guardUser));
        when(incidentRepository.saveAndFlush(any())).thenReturn(incident);

        IncidentResolveRequest req = IncidentResolveRequest.builder()
                .outcome(IncidentOutcome.DISMISSED)
                .resolutionCategory(IncidentResolutionCategory.FALSE_ALARM)
                .resolutionNotes("Camera bị lá cây che tạo bóng")
                .build();

        IncidentDetailResponse result = incidentService.resolveIncident(incident.getId(), req, guardUser.getEmail());

        assertNotNull(result);
        assertEquals(IncidentStatus.RESOLVED_DISMISSED, incident.getStatus());
        assertEquals(IncidentOutcome.DISMISSED, incident.getOutcome());
        assertEquals(IncidentResolutionCategory.FALSE_ALARM, incident.getResolutionCategory());
    }

    @Test
    @DisplayName("Nhiều bảo vệ cùng bấm tiếp nhận 1 sự cố tại cùng thời điểm (Concurrent Race Condition)")
    void testClaimIncident_ConcurrentRaceCondition_OnlyOneGuardSucceeds() throws Exception {
        User guard2 = User.builder()
                .id(UUID.randomUUID())
                .fullName("Nguyễn Văn Hai")
                .email("guard.hai@fpt.edu.vn")
                .role(Role.GUARD)
                .build();

        lenient().when(userRepository.findByEmail(guardUser.getEmail())).thenReturn(Optional.of(guardUser));
        lenient().when(userRepository.findByEmail(guard2.getEmail())).thenReturn(Optional.of(guard2));
        lenient().when(incidentRecipientResolver.isGuardOnShift(any(), any())).thenReturn(true);

        when(incidentRepository.findById(incident.getId()))
                .thenReturn(Optional.of(incident));

        java.util.concurrent.atomic.AtomicBoolean claimed = new java.util.concurrent.atomic.AtomicBoolean(false);
        when(incidentRepository.saveAndFlush(any())).thenAnswer(inv -> {
            if (!claimed.compareAndSet(false, true)) {
                throw new OptimisticLockingFailureException("Row was updated by another transaction");
            }
            return inv.getArgument(0);
        });

        java.util.concurrent.ExecutorService executor = java.util.concurrent.Executors.newFixedThreadPool(2);
        java.util.concurrent.CountDownLatch readyLatch = new java.util.concurrent.CountDownLatch(2);
        java.util.concurrent.CountDownLatch startLatch = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.atomic.AtomicInteger successCount = new java.util.concurrent.atomic.AtomicInteger(0);
        java.util.concurrent.atomic.AtomicInteger conflictCount = new java.util.concurrent.atomic.AtomicInteger(0);

        java.util.concurrent.Future<?> f1 = executor.submit(() -> {
            readyLatch.countDown();
            try {
                startLatch.await();
                incidentService.claimIncident(incident.getId(), guardUser.getEmail());
                successCount.incrementAndGet();
            } catch (IllegalStateException e) {
                conflictCount.incrementAndGet();
            } catch (Exception ignored) {}
        });

        java.util.concurrent.Future<?> f2 = executor.submit(() -> {
            readyLatch.countDown();
            try {
                startLatch.await();
                incidentService.claimIncident(incident.getId(), guard2.getEmail());
                successCount.incrementAndGet();
            } catch (IllegalStateException e) {
                conflictCount.incrementAndGet();
            } catch (Exception ignored) {}
        });

        readyLatch.await();
        startLatch.countDown(); // Bắn 2 luồng đồng thời
        f1.get();
        f2.get();
        executor.shutdown();

        assertEquals(1, successCount.get(), "Chỉ duy nhất 1 bảo vệ được phép tiếp nhận thành công");
        assertEquals(1, conflictCount.get(), "Bảo vệ thứ hai phải nhận lỗi Conflict vì sự cố đã có người nhận");
        assertEquals(IncidentStatus.CLAIMED, incident.getStatus());
        assertNotNull(incident.getClaimedBy());
    }

    @Test
    @DisplayName("OptimisticLockingFailureException khi 2 transaction ghi đè đồng thời -> Báo lỗi người tiếp nhận trước")
    void testClaimIncident_OptimisticLockingConflict() {
        when(userRepository.findByEmail(guardUser.getEmail())).thenReturn(Optional.of(guardUser));
        when(incidentRecipientResolver.isGuardOnShift(eq(guardUser), any())).thenReturn(true);

        User firstWinner = User.builder().id(UUID.randomUUID()).fullName("Bảo vệ Đi Trước").build();
        SecurityIncident freshInDb = SecurityIncident.builder()
                .id(incident.getId())
                .status(IncidentStatus.CLAIMED)
                .claimedBy(firstWinner)
                .build();

        when(incidentRepository.findById(incident.getId()))
                .thenReturn(Optional.of(incident))
                .thenReturn(Optional.of(freshInDb));

        when(incidentRepository.saveAndFlush(any()))
                .thenThrow(new org.springframework.dao.OptimisticLockingFailureException("Row was updated by another transaction"));

        IllegalStateException ex = assertThrows(IllegalStateException.class, () -> {
            incidentService.claimIncident(incident.getId(), guardUser.getEmail());
        });

        assertTrue(ex.getMessage().contains("Bảo vệ Đi Trước"), "Thông điệp lỗi phải chỉ rõ ai vừa tiếp nhận trước");
    }

    // ================================================================== 5 nhãn (quyết định 03/11)

    @Test
    @DisplayName("5 nhãn: event_type cũ ACCESS_OUT_OF_TIME từ AI bản cũ được lưu thành UNAUTHORIZED_PERSON")
    void ingestIncident_legacyAccessOutOfTime_savedAsUnauthorizedPerson() {
        IncidentEventDto eventDto = IncidentEventDto.builder()
                .eventId("EVT-OOT-1")
                .cameraCode("CAM-001")
                .eventType("ACCESS_OUT_OF_TIME")
                .build();
        when(cameraRepository.findByCameraCodeAndDeletedAtIsNull("CAM-001"))
                .thenReturn(Optional.of(Camera.builder().cameraCode("CAM-001").area(area).build()));
        when(incidentRepository.save(any())).thenAnswer(inv -> inv.getArgument(0));

        incidentService.ingestIncident(eventDto);

        ArgumentCaptor<SecurityIncident> saved = ArgumentCaptor.forClass(SecurityIncident.class);
        verify(incidentRepository, atLeastOnce()).save(saved.capture());
        assertEquals("UNAUTHORIZED_PERSON", saved.getAllValues().get(0).getEventType());
    }

    @Test
    @DisplayName("5 nhãn: AUTHORIZED_PERSON / AUTHORIZED_ACCESS chỉ dùng cho lịch sử ra vào, không tạo sự cố")
    void ingestIncident_authorizedPerson_doesNotCreateIncident() {
        when(cameraRepository.findByCameraCodeAndDeletedAtIsNull("CAM-001"))
                .thenReturn(Optional.of(Camera.builder().cameraCode("CAM-001").area(area).build()));

        for (String type : List.of("AUTHORIZED_PERSON", "AUTHORIZED_ACCESS")) {
            IncidentEventDto eventDto = IncidentEventDto.builder()
                    .eventId("EVT-AUTH-" + type)
                    .cameraCode("CAM-001")
                    .eventType(type)
                    .build();
            assertNull(incidentService.ingestIncident(eventDto), type);
        }
        verify(incidentRepository, never()).save(any());
        verify(messagingTemplate, never()).convertAndSend(anyString(), any(Object.class));
    }

    @Test
    @DisplayName("5 nhãn: bảng map tên cũ -> mới đúng quyết định 03/11; loại khác giữ nguyên")
    void normalizeEventType_mapsLegacyNames() {
        for (String t : List.of("INTRUSION", "AFTER_HOURS", "AFTER_HOURS_PRESENCE", "AFTER_HOURS_ACCESS", "PERSON_INTRUSION")) {
            assertEquals("PERSON_INTRUSION", SecurityIncidentService.normalizeEventType(t), t);
        }
        for (String t : List.of("UNAUTHORIZED_ACCESS", "UNAUTHORIZED", "ACCESS_OUT_OF_TIME", "OUT_OF_TIME", "UNAUTHORIZED_PERSON")) {
            assertEquals("UNAUTHORIZED_PERSON", SecurityIncidentService.normalizeEventType(t), t);
        }
        assertEquals("UNKNOWN_PERSON", SecurityIncidentService.normalizeEventType("UNKNOWN"));
        assertEquals("UNKNOWN_PERSON", SecurityIncidentService.normalizeEventType("UNKNOWN_PERSON"));
        for (String t : List.of("SUSPICIOUS_MOTION", "CAMOUFLAGE", "MOVING_OBJECT", "SUSPICIOUS_MOVING_OBJECT")) {
            assertEquals("SUSPICIOUS_MOVING_OBJECT", SecurityIncidentService.normalizeEventType(t), t);
        }
        assertEquals("AUTHORIZED_PERSON", SecurityIncidentService.normalizeEventType("AUTHORIZED_ACCESS"));
        assertEquals("FACE_SPOOF", SecurityIncidentService.normalizeEventType("FACE_SPOOF"));
        assertEquals("FACE_SPOOF", SecurityIncidentService.normalizeEventType("FACE_SPOOFING"));
        assertEquals("CAMERA_TAMPERING", SecurityIncidentService.normalizeEventType("CAMERA_TAMPERING"));
    }

    @Test
    @DisplayName("FACE_SPOOF: tạo sự cố riêng ngay cả ở khu vực PUBLIC và không quy trách nhiệm cho mã người bị giả mạo")
    void ingestIncident_faceSpoof_publicArea_createsDedicatedIncident() {
        Area publicArea = Area.builder()
                .id(UUID.randomUUID())
                .name("Sảnh chính")
                .building("Tòa Epsilon")
                .areaLevel(com.fa26se040.icss.enums.AreaLevel.PUBLIC)
                .areaAccessLevel(1)
                .build();
        when(cameraRepository.findByCameraCodeAndDeletedAtIsNull("CAM-PUB"))
                .thenReturn(Optional.of(Camera.builder().cameraCode("CAM-PUB").area(publicArea).build()));
        when(incidentRepository.save(any())).thenAnswer(inv -> inv.getArgument(0));

        IncidentEventDto eventDto = IncidentEventDto.builder()
                .eventId("EVT-SPOOF-1")
                .cameraCode("CAM-PUB")
                .eventType("FACE_SPOOF")
                .details("[FACE_SPOOF] Lý do: Giả mạo khuôn mặt (SE123456) bằng ảnh in\nVị trí: Sảnh chính")
                .build();

        incidentService.ingestIncident(eventDto);

        ArgumentCaptor<SecurityIncident> saved = ArgumentCaptor.forClass(SecurityIncident.class);
        verify(incidentRepository, atLeastOnce()).save(saved.capture());
        SecurityIncident inc = saved.getAllValues().get(0);
        assertEquals("FACE_SPOOF", inc.getEventType());
        assertNull(inc.getSubjectUserCode());
        assertEquals("Giả mạo ảnh in", inc.getSubjectFullName());
    }

    // ===== M5: Parse detected_at chính xác đến mili giây =====

    @Test
    @DisplayName("M5: parseDetectedAt parse đúng chuẩn ISO UTC có ms, không ms, offset +07:00")
    void parseDetectedAt_validFormats() {
        OffsetDateTime now = OffsetDateTime.parse("2026-11-11T12:00:00Z");

        // 1. UTC có ms
        OffsetDateTime r1 = incidentService.parseDetectedAt("2026-11-11T11:59:30.123Z", now);
        assertEquals(OffsetDateTime.parse("2026-11-11T11:59:30.123Z"), r1);

        // 2. UTC không ms
        OffsetDateTime r2 = incidentService.parseDetectedAt("2026-11-11T11:59:30Z", now);
        assertEquals(OffsetDateTime.parse("2026-11-11T11:59:30Z"), r2);

        // 3. Offset +07:00 có ms (18:59:30.123+07:00 tương đương 11:59:30.123Z)
        OffsetDateTime r3 = incidentService.parseDetectedAt("2026-11-11T18:59:30.123+07:00", now);
        assertEquals(OffsetDateTime.parse("2026-11-11T18:59:30.123+07:00"), r3);
        assertTrue(r3.isEqual(OffsetDateTime.parse("2026-11-11T11:59:30.123Z")));

        // 4. Offset +07:00 không ms
        OffsetDateTime r4 = incidentService.parseDetectedAt("2026-11-11T18:59:30+07:00", now);
        assertEquals(OffsetDateTime.parse("2026-11-11T18:59:30+07:00"), r4);
    }

    @Test
    @DisplayName("M5: parseDetectedAt fallback về now() khi rỗng, null, hoặc rác")
    void parseDetectedAt_fallbackOnInvalid() {
        OffsetDateTime now = OffsetDateTime.parse("2026-11-11T12:00:00Z");

        assertEquals(now, incidentService.parseDetectedAt(null, now));
        assertEquals(now, incidentService.parseDetectedAt("", now));
        assertEquals(now, incidentService.parseDetectedAt("   ", now));
        assertEquals(now, incidentService.parseDetectedAt("invalid-timestamp-string", now));
        assertEquals(now, incidentService.parseDetectedAt("2026/11/11 12:00:00", now));
    }

    @Test
    @DisplayName("M5: parseDetectedAt fallback về now() khi lệch quá xa (> 5 phút tương lai hoặc > 24 giờ quá khứ)")
    void parseDetectedAt_fallbackOnDrift() {
        OffsetDateTime now = OffsetDateTime.parse("2026-11-11T12:00:00Z");

        // Tương lai > 5 phút (ví dụ 6 phút)
        OffsetDateTime future = now.plusMinutes(6);
        assertEquals(now, incidentService.parseDetectedAt(future.toString(), now));

        // Tương lai <= 5 phút (hợp lệ)
        OffsetDateTime futureValid = now.plusMinutes(3);
        assertEquals(futureValid, incidentService.parseDetectedAt(futureValid.toString(), now));

        // Quá khứ > 24 giờ (ví dụ 25 giờ trước)
        OffsetDateTime old = now.minusHours(25);
        assertEquals(now, incidentService.parseDetectedAt(old.toString(), now));

        // Quá khứ trong vòng 24 giờ (hợp lệ - outbox gửi bù sau mất mạng)
        OffsetDateTime oldValid = now.minusHours(12);
        assertEquals(oldValid, incidentService.parseDetectedAt(oldValid.toString(), now));
    }

    @Test
    @DisplayName("M5: Ingest sử dụng detected_at đã parse từ payload")
    void ingestIncident_usesParsedDetectedAt() {
        OffsetDateTime expectedTs = OffsetDateTime.now().minusHours(2).withNano(123_000_000);
        String eventTs = expectedTs.toString();

        IncidentEventDto eventDto = IncidentEventDto.builder()
                .eventId("EVT-M5-001")
                .cameraCode("CAM-001")
                .eventType("UNAUTHORIZED_ENTRY")
                .detectedAt(eventTs)
                .imageUrl("http://minio:9000/security-evidence/snap.jpg")
                .build();

        when(cameraRepository.findByCameraCodeAndDeletedAtIsNull("CAM-001"))
                .thenReturn(Optional.of(Camera.builder().cameraCode("CAM-001").area(area).build()));
        when(incidentRepository.save(any())).thenAnswer(invocation -> invocation.getArgument(0));

        IncidentDetailResponse result = incidentService.ingestIncident(eventDto);

        assertNotNull(result);
        assertEquals(expectedTs, result.getDetectedAt());
    }

    @Test
    @DisplayName("CORRIDOR (area=null): ingest thành công, dùng mapBuilding, trả đủ tọa độ ghim & cameraName trong DTO")
    void ingestIncident_corridorWithoutArea_succeedsAndEnrichesCameraPin() {
        Camera corridorCam = Camera.builder()
                .cameraCode("CAM-CORR-019")
                .name("Hành lang Black")
                .cameraType(com.fa26se040.icss.enums.CameraType.CORRIDOR)
                .area(null)
                .mapBuilding("Tòa Epsilon")
                .mapFloorOrder(3)
                .mapLatitude(10.84118)
                .mapLongitude(106.80985)
                .build();

        IncidentEventDto eventDto = IncidentEventDto.builder()
                .eventId("CORR-EVT-001")
                .cameraCode("CAM-CORR-019")
                .eventType("PERSON_INTRUSION")
                .imageUrl("http://minio:9000/security-evidence/corr.jpg")
                .build();

        when(cameraRepository.findByCameraCodeAndDeletedAtIsNull("CAM-CORR-019"))
                .thenReturn(Optional.of(corridorCam));
        when(incidentRepository.save(any())).thenAnswer(inv -> {
            SecurityIncident s = inv.getArgument(0);
            s.setId(UUID.randomUUID());
            return s;
        });

        IncidentDetailResponse result = incidentService.ingestIncident(eventDto);

        assertNotNull(result);
        assertNull(result.getAreaId());
        assertNull(result.getAreaName());
        assertEquals("CAM-CORR-019", result.getCameraCode());
        assertEquals("Hành lang Black", result.getCameraName());
        assertEquals(com.fa26se040.icss.enums.CameraType.CORRIDOR, result.getCameraType());
        assertEquals("Tòa Epsilon", result.getBuilding());
        assertEquals("Tầng 3", result.getFloor());
        assertEquals(3, result.getMapFloorOrder());
        assertEquals(10.84118, result.getMapLatitude());
        assertEquals(106.80985, result.getMapLongitude());
        assertTrue(result.getResolutionNotes().contains("Hành lang"));
        verify(messagingTemplate).convertAndSend(eq("/topic/buildings/TÒA EPSILON/alerts"), any(Object.class));
        verify(cameraAccessLogService).recordAccessLog(argThat(entry ->
                entry.getAreaId() == null && "Hành lang".equals(entry.getAreaName())), any());
    }

    @Test
    @DisplayName("CORRIDOR thiếu mapBuilding -> ném IllegalStateException, không fallback giả FPT_CAMPUS")
    void ingestIncident_corridorMissingBuilding_throwsIllegalState() {
        Camera corridorCam = Camera.builder()
                .cameraCode("CAM-CORR-NOBLDG")
                .name("Hành lang Trống")
                .cameraType(com.fa26se040.icss.enums.CameraType.CORRIDOR)
                .area(null)
                .mapBuilding(null)
                .build();

        IncidentEventDto eventDto = IncidentEventDto.builder()
                .eventId("CORR-EVT-002")
                .cameraCode("CAM-CORR-NOBLDG")
                .eventType("PERSON_INTRUSION")
                .build();

        when(cameraRepository.findByCameraCodeAndDeletedAtIsNull("CAM-CORR-NOBLDG"))
                .thenReturn(Optional.of(corridorCam));

        IllegalStateException ex = assertThrows(IllegalStateException.class,
                () -> incidentService.ingestIncident(eventDto));
        assertTrue(ex.getMessage().contains("chưa có thông tin tòa nhà"));
        verify(incidentRepository, never()).save(any());
    }

    @Test
    @DisplayName("CORRIDOR áp dụng chuẩn PUBLIC: bỏ qua UNKNOWN_PERSON ban ngày (kể cả event_id bắt đầu bằng EVT-/TEST-)")
    void ingestIncident_corridorDaytimeUnknown_ignoredByPublicRule() {
        Camera corridorCam = Camera.builder()
                .cameraCode("CAM-CORR-PUB")
                .name("Hành lang Cánh Đông")
                .cameraType(com.fa26se040.icss.enums.CameraType.CORRIDOR)
                .area(null)
                .mapBuilding("Tòa Epsilon")
                .mapFloorOrder(1)
                .mapLatitude(10.841)
                .mapLongitude(106.809)
                .build();

        when(cameraRepository.findByCameraCodeAndDeletedAtIsNull("CAM-CORR-PUB"))
                .thenReturn(Optional.of(corridorCam));

        for (String prefixId : List.of("AI-DAY-001", "EVT-DAY-001", "TEST-DAY-001")) {
            IncidentEventDto eventDto = IncidentEventDto.builder()
                    .eventId(prefixId)
                    .cameraCode("CAM-CORR-PUB")
                    .eventType("UNKNOWN_PERSON")
                    .build();

            IncidentDetailResponse result = incidentService.ingestIncident(eventDto);
            assertNull(result, prefixId);
        }
        verify(incidentRepository, never()).save(any());
    }

    @Test
    @DisplayName("Sự kiện có event_id EVT-/TEST- vẫn phải gộp trùng (dedup) trong cửa sổ thời gian")
    void ingestIncident_evtOrTestPrefix_stillDedupesOpenIncident() {
        Area restrictedArea = Area.builder()
                .id(UUID.randomUUID())
                .name("Phòng Server")
                .building("TOA_ALPHA")
                .areaLevel(com.fa26se040.icss.enums.AreaLevel.CONFIDENTIAL)
                .areaAccessLevel(2)
                .build();
        when(cameraRepository.findByCameraCodeAndDeletedAtIsNull("CAM-DEDUP-01"))
                .thenReturn(Optional.of(Camera.builder().cameraCode("CAM-DEDUP-01").area(restrictedArea).build()));

        SecurityIncident openExisting = SecurityIncident.builder()
                .id(UUID.randomUUID())
                .eventId("EVT-FIRST")
                .cameraCode("CAM-DEDUP-01")
                .area(restrictedArea)
                .building("TOA_ALPHA")
                .eventType("UNAUTHORIZED_PERSON")
                .subjectUserCode("SV001")
                .status(IncidentStatus.NEW)
                .repeatCount(1)
                .detectedAt(OffsetDateTime.now().minusMinutes(1))
                .build();

        when(incidentRepository.findFirstByCameraCodeAndEventTypeAndSubjectUserCodeAndStatusInAndDetectedAtAfterOrderByDetectedAtDesc(
                eq("CAM-DEDUP-01"), eq("UNAUTHORIZED_PERSON"), eq("SV001"), any(), any()))
                .thenReturn(Optional.of(openExisting));
        when(incidentRepository.saveAndFlush(any())).thenAnswer(inv -> inv.getArgument(0));

        IncidentEventDto dupTestEvent = IncidentEventDto.builder()
                .eventId("TEST-DUP-002")
                .cameraCode("CAM-DEDUP-01")
                .eventType("UNAUTHORIZED_PERSON")
                .details("[UNAUTHORIZED_PERSON] Đối tượng: Nguyễn Văn A (SV001)")
                .build();

        IncidentDetailResponse result = incidentService.ingestIncident(dupTestEvent);
        assertNull(result);
        assertEquals(2, openExisting.getRepeatCount());
    }

    @Test
    @DisplayName("getActiveIncidents batch lookup camera để điền tọa độ ghim và tên camera hành lang")
    void getActiveIncidents_batchEnrichesCorridorIncident() {
        SecurityIncident corrInc = SecurityIncident.builder()
                .id(UUID.randomUUID())
                .cameraCode("CAM-CORR-019")
                .area(null)
                .building("Tòa Epsilon")
                .eventType("PERSON_INTRUSION")
                .status(IncidentStatus.NEW)
                .detectedAt(OffsetDateTime.now())
                .build();
        Camera cam = Camera.builder()
                .cameraCode("CAM-CORR-019")
                .name("Hành lang Black")
                .cameraType(com.fa26se040.icss.enums.CameraType.CORRIDOR)
                .mapBuilding("Tòa Epsilon")
                .mapFloorOrder(0)
                .mapLatitude(10.8412)
                .mapLongitude(106.8099)
                .build();

        when(incidentRepository.findActiveIncidents(null)).thenReturn(List.of(corrInc));
        when(cameraRepository.findByCameraCodeIn(anyCollection())).thenReturn(List.of(cam));

        List<IncidentDetailResponse> active = incidentService.getActiveIncidents(null);

        assertEquals(1, active.size());
        IncidentDetailResponse dto = active.get(0);
        assertEquals("Hành lang Black", dto.getCameraName());
        assertEquals("Tầng Trệt", dto.getFloor());
        assertEquals(0, dto.getMapFloorOrder());
        assertEquals(10.8412, dto.getMapLatitude());
        assertEquals(106.8099, dto.getMapLongitude());
    }

    @Test
    @DisplayName("Assigned SCHEDULED guard receives real-time alert on personal topic; unassigned demo guard does not")
    void ingest_assignedScheduledGuard_receivesAlertOnPersonalTopic() {
        stubCameraAndSave();
        User guardAn = guard("Guard An");
        User guardDemo = guard("Bảo Vệ Trong Ca (Demo)");

        when(incidentRecipientResolver.findOnDutyGuards(any())).thenReturn(List.of());
        when(incidentRecipientResolver.findAssignedGuardsAt(any())).thenReturn(List.of(guardAn));

        IncidentDetailResponse result = incidentService.ingestIncident(alertEvent());

        verify(messagingTemplate).convertAndSend(eq(guardTopic(guardAn)), same((Object) result));
        verify(messagingTemplate, never()).convertAndSend(eq(guardTopic(guardDemo)), any(Object.class));
        verify(messagingTemplate).convertAndSend(eq("/topic/buildings/TOA_ALPHA/alerts"), same((Object) result));
        verify(messagingTemplate).convertAndSend(eq("/topic/security-alerts"), same((Object) result));

        ArgumentCaptor<IncidentEscalation> captor = ArgumentCaptor.forClass(IncidentEscalation.class);
        verify(incidentEscalationRepository).save(captor.capture());
        assertEquals(0, captor.getValue().getGuardRecipientCount());
    }

    @Test
    @DisplayName("getActiveIncidents filters by assigned shifts when assignedShiftOnly=true for GUARD and keeps Web unfiltered")
    void getActiveIncidents_assignedShiftOnly_filtersForGuardAndLeavesWebUnchanged() {
        SecurityIncident inShift = SecurityIncident.builder()
                .id(UUID.randomUUID())
                .cameraCode("CAM-001")
                .area(area)
                .building("TOA_ALPHA")
                .eventType("PERSON_INTRUSION")
                .status(IncidentStatus.NEW)
                .detectedAt(OffsetDateTime.now())
                .build();
        SecurityIncident outOfShift = SecurityIncident.builder()
                .id(UUID.randomUUID())
                .cameraCode("CAM-001")
                .area(area)
                .building("TOA_ALPHA")
                .eventType("PERSON_INTRUSION")
                .status(IncidentStatus.NEW)
                .detectedAt(OffsetDateTime.now().minusHours(10))
                .build();

        when(incidentRepository.findActiveIncidents(null)).thenReturn(List.of(inShift, outOfShift));
        when(cameraRepository.findByCameraCodeIn(anyCollection())).thenReturn(List.of());
        when(userRepository.findByEmail("guard.an@fpt.edu.vn")).thenReturn(Optional.of(guardUser));
        when(incidentRecipientResolver.filterIncidentsForAssignedShifts(List.of(inShift, outOfShift), guardUser.getId()))
                .thenReturn(List.of(inShift));

        List<IncidentDetailResponse> mobileResult = incidentService.getActiveIncidents(null, true, "guard.an@fpt.edu.vn");
        List<IncidentDetailResponse> webResult = incidentService.getActiveIncidents(null);

        assertEquals(1, mobileResult.size());
        assertEquals(inShift.getId(), mobileResult.get(0).getId());
        assertEquals(2, webResult.size());
    }

    // ===== Gửi sau commit; lỗi làm transaction rollback-only không bị nuốt; VERIFIED + FALSE_ALARM =====

    /** Bọc service bằng TransactionInterceptor thật (như proxy @Transactional của Spring) với transaction manager giả. */
    private SecurityIncidentService transactionalProxy(PlatformTransactionManager txManager) {
        ProxyFactory factory = new ProxyFactory(incidentService);
        factory.setProxyTargetClass(true);
        factory.addAdvice(new TransactionInterceptor(txManager, new AnnotationTransactionAttributeSource()));
        return (SecurityIncidentService) factory.getProxy();
    }

    @Test
    @DisplayName("Có transaction: cảnh báo bảo vệ / toà nhà / toàn cục chỉ gửi sau commit, mỗi kênh đúng 1 lần")
    void ingest_withTransaction_alertsSentOnlyAfterCommit() {
        stubCameraAndSave();
        User onDuty = guard("Bảo vệ đang trực");
        when(incidentRecipientResolver.findOnDutyGuards(any())).thenReturn(List.of(onDuty));

        TransactionSynchronizationManager.initSynchronization();
        try {
            IncidentDetailResponse result = incidentService.ingestIncident(alertEvent());

            // Trong transaction: đã lưu sự cố và bản ghi leo thang, chưa gửi gì ra ngoài
            verify(incidentEscalationRepository).save(any(IncidentEscalation.class));
            verify(messagingTemplate, never()).convertAndSend(anyString(), any(Object.class));

            TransactionSynchronizationUtils.triggerAfterCommit();

            verify(messagingTemplate, times(1)).convertAndSend(eq(guardTopic(onDuty)), same((Object) result));
            verify(messagingTemplate, times(1)).convertAndSend(eq("/topic/buildings/TOA_ALPHA/alerts"), same((Object) result));
            verify(messagingTemplate, times(1)).convertAndSend(eq("/topic/security-alerts"), same((Object) result));
            assertNotNull(result.getWsPushedAt());
        } finally {
            TransactionSynchronizationManager.clearSynchronization();
        }
    }

    @Test
    @DisplayName("Có transaction: transaction rollback -> không gửi cảnh báo nào (không ai nhận id sự cố không tồn tại)")
    void ingest_withTransaction_rollbackSendsNothing() {
        stubCameraAndSave();
        when(incidentRecipientResolver.findOnDutyGuards(any())).thenReturn(List.of(guard("Bảo vệ đang trực")));

        TransactionSynchronizationManager.initSynchronization();
        try {
            incidentService.ingestIncident(alertEvent());

            TransactionSynchronizationUtils.triggerAfterCompletion(TransactionSynchronization.STATUS_ROLLED_BACK);

            verify(messagingTemplate, never()).convertAndSend(anyString(), any(Object.class));
        } finally {
            TransactionSynchronizationManager.clearSynchronization();
        }
    }

    @Test
    @DisplayName("Lỗi DB ở bước tìm bảo vệ đã làm transaction rollback-only -> ném lại đúng lỗi gốc, rollback, không gửi cảnh báo")
    void ingest_dbErrorMarkingRollbackOnly_rethrowsOriginalError() {
        stubCameraAndSave();
        PlatformTransactionManager txManager = mock(PlatformTransactionManager.class);
        SimpleTransactionStatus status = new SimpleTransactionStatus();
        when(txManager.getTransaction(any())).thenReturn(status);
        DataAccessResourceFailureException dbError = new DataAccessResourceFailureException("could not execute statement",
                new SQLException("An I/O error occurred while sending to the backend.", "08006"));
        // Như repository tham gia transaction: lỗi -> TransactionInterceptor đánh dấu rollback-only rồi ném
        when(incidentRecipientResolver.findOnDutyGuards(any())).thenAnswer(invocation -> {
            status.setRollbackOnly();
            throw dbError;
        });

        RuntimeException thrown = assertThrows(RuntimeException.class,
                () -> transactionalProxy(txManager).ingestIncident(alertEvent()));

        assertSame(dbError, thrown);
        verify(txManager).rollback(status);
        verify(txManager, never()).commit(any());
        verify(incidentEscalationRepository, never()).save(any());
        verify(messagingTemplate, never()).convertAndSend(anyString(), any(Object.class));
    }

    @Test
    @DisplayName("Có transaction: resolver lỗi tầng Java (không rollback-only) -> vẫn nuốt như BR-IE-05, commit, leo thang 0 người nhận")
    void ingest_javaLevelResolverError_stillSwallowedAndCommitted() {
        stubCameraAndSave();
        PlatformTransactionManager txManager = mock(PlatformTransactionManager.class);
        SimpleTransactionStatus status = new SimpleTransactionStatus();
        when(txManager.getTransaction(any())).thenReturn(status);
        when(incidentRecipientResolver.findOnDutyGuards(any())).thenThrow(new IllegalStateException("resolver hỏng"));

        IncidentDetailResponse result = transactionalProxy(txManager).ingestIncident(alertEvent());

        assertNotNull(result);
        verify(txManager).commit(status);
        ArgumentCaptor<IncidentEscalation> captor = ArgumentCaptor.forClass(IncidentEscalation.class);
        verify(incidentEscalationRepository).save(captor.capture());
        assertEquals(0, captor.getValue().getGuardRecipientCount());
    }

    static Stream<Arguments> forbiddenResolutionPairs() {
        return Stream.of(
                Arguments.of(IncidentOutcome.VERIFIED, IncidentResolutionCategory.FALSE_ALARM),
                Arguments.of(IncidentOutcome.VERIFIED, IncidentResolutionCategory.AUTHORIZED_EXCEPTION),
                Arguments.of(IncidentOutcome.DISMISSED, IncidentResolutionCategory.REMINDED_DISPERSED),
                Arguments.of(IncidentOutcome.DISMISSED, IncidentResolutionCategory.REPORT_FILED),
                Arguments.of(IncidentOutcome.DISMISSED, IncidentResolutionCategory.DETAINED_ESCALATED)
        );
    }

    static Stream<Arguments> allowedResolutionPairs() {
        return Stream.of(
                Arguments.of(IncidentOutcome.VERIFIED, IncidentResolutionCategory.REMINDED_DISPERSED),
                Arguments.of(IncidentOutcome.VERIFIED, IncidentResolutionCategory.ESCORTED_OUT),
                Arguments.of(IncidentOutcome.VERIFIED, IncidentResolutionCategory.REPORT_FILED),
                Arguments.of(IncidentOutcome.VERIFIED, IncidentResolutionCategory.DETAINED_ESCALATED),
                Arguments.of(IncidentOutcome.VERIFIED, IncidentResolutionCategory.OTHER),
                Arguments.of(IncidentOutcome.DISMISSED, IncidentResolutionCategory.FALSE_ALARM),
                Arguments.of(IncidentOutcome.DISMISSED, IncidentResolutionCategory.AUTHORIZED_EXCEPTION),
                Arguments.of(IncidentOutcome.DISMISSED, IncidentResolutionCategory.ESCORTED_OUT),
                Arguments.of(IncidentOutcome.DISMISSED, IncidentResolutionCategory.OTHER)
        );
    }

    @ParameterizedTest(name = "{0} + {1} -> IllegalStateException (400 INVALID_STATE)")
    @MethodSource("forbiddenResolutionPairs")
    @DisplayName("Đóng sự cố với tổ hợp mâu thuẫn -> IllegalStateException (400 INVALID_STATE), không lưu, không gửi")
    void resolve_forbiddenOutcomeAndCategory_rejected(
            IncidentOutcome outcome,
            IncidentResolutionCategory category
    ) {
        incident.setStatus(IncidentStatus.CLAIMED);
        incident.setClaimedBy(guardUser);
        when(incidentRepository.findById(incident.getId())).thenReturn(Optional.of(incident));
        when(userRepository.findByEmail(guardUser.getEmail())).thenReturn(Optional.of(guardUser));

        IncidentResolveRequest req = IncidentResolveRequest.builder()
                .outcome(outcome)
                .resolutionCategory(category)
                .build();

        IllegalStateException ex = assertThrows(IllegalStateException.class,
                () -> incidentService.resolveIncident(incident.getId(), req, guardUser.getEmail()));

        assertTrue(ex.getMessage().contains(outcome.name() + " + " + category.name()), ex.getMessage());
        // Không chứa "đã được xử lý" để controller trả 400 INVALID_STATE, không phải 409
        assertFalse(ex.getMessage().contains("đã được xử lý"), ex.getMessage());
        assertEquals(IncidentStatus.CLAIMED, incident.getStatus());
        verify(incidentRepository, never()).saveAndFlush(any());
        verify(messagingTemplate, never()).convertAndSend(anyString(), any(Object.class));
    }

    @ParameterizedTest(name = "{0} + {1} -> hợp lệ, đóng thành công")
    @MethodSource("allowedResolutionPairs")
    @DisplayName("Đóng sự cố với tổ hợp hợp lệ -> lưu thành công")
    void resolve_allowedOutcomeAndCategory_succeeds(
            IncidentOutcome outcome,
            IncidentResolutionCategory category
    ) {
        incident.setStatus(IncidentStatus.CLAIMED);
        incident.setClaimedBy(guardUser);
        when(incidentRepository.findById(incident.getId())).thenReturn(Optional.of(incident));
        when(userRepository.findByEmail(guardUser.getEmail())).thenReturn(Optional.of(guardUser));
        when(incidentRepository.saveAndFlush(any())).thenReturn(incident);

        IncidentResolveRequest req = IncidentResolveRequest.builder()
                .outcome(outcome)
                .resolutionCategory(category)
                .build();

        IncidentDetailResponse result = incidentService.resolveIncident(incident.getId(), req, guardUser.getEmail());

        assertNotNull(result);
        IncidentStatus expectedStatus = outcome == IncidentOutcome.VERIFIED
                ? IncidentStatus.RESOLVED_VERIFIED
                : IncidentStatus.RESOLVED_DISMISSED;
        assertEquals(expectedStatus, incident.getStatus());
        assertEquals(outcome, incident.getOutcome());
        assertEquals(category, incident.getResolutionCategory());
        verify(incidentRepository, times(1)).saveAndFlush(incident);
    }

    @Test
    @DisplayName("Bảng tổ hợp đóng sự cố phủ đủ toàn bộ cặp IncidentOutcome x IncidentResolutionCategory")
    void resolutionRulesCoverAllEnumCombinations() {
        long forbiddenCount = forbiddenResolutionPairs().count();
        long allowedCount = allowedResolutionPairs().count();
        assertEquals(
                (long) IncidentOutcome.values().length * IncidentResolutionCategory.values().length,
                forbiddenCount + allowedCount
        );
    }

    // ===== Claim / resolve: /topic/incidents/updates chỉ gửi sau commit =====

    @SuppressWarnings("unchecked")
    private Map<String, Object> sentIncidentUpdate() {
        ArgumentCaptor<Object> captor = ArgumentCaptor.forClass(Object.class);
        verify(messagingTemplate, times(1)).convertAndSend(eq("/topic/incidents/updates"), captor.capture());
        return (Map<String, Object>) captor.getValue();
    }

    @Test
    @DisplayName("Có transaction: claim chỉ gửi /topic/incidents/updates sau commit, đúng 1 lần, payload giữ nguyên")
    void claim_withTransaction_updateSentOnlyAfterCommit() {
        when(incidentRepository.findById(incident.getId())).thenReturn(Optional.of(incident));
        when(userRepository.findByEmail(guardUser.getEmail())).thenReturn(Optional.of(guardUser));
        when(incidentRecipientResolver.isGuardOnShift(eq(guardUser), any())).thenReturn(true);
        when(incidentRepository.saveAndFlush(any())).thenReturn(incident);

        TransactionSynchronizationManager.initSynchronization();
        try {
            incidentService.claimIncident(incident.getId(), guardUser.getEmail());
            verify(messagingTemplate, never()).convertAndSend(anyString(), any(Object.class));

            TransactionSynchronizationUtils.triggerAfterCommit();

            Map<String, Object> payload = sentIncidentUpdate();
            assertEquals(incident.getId(), payload.get("incidentId"));
            assertEquals("CLAIMED", payload.get("status"));
            assertEquals(guardUser.getId(), payload.get("claimedById"));
            assertEquals("Trần Văn Bảo", payload.get("claimedByName"));
            assertNotNull(payload.get("claimedAt"));
        } finally {
            TransactionSynchronizationManager.clearSynchronization();
        }
    }

    @Test
    @DisplayName("Có transaction: claim vấp OptimisticLockingFailureException -> rollback, không gửi cập nhật")
    void claim_optimisticLockConflict_sendsNothing() {
        when(userRepository.findByEmail(guardUser.getEmail())).thenReturn(Optional.of(guardUser));
        when(incidentRecipientResolver.isGuardOnShift(eq(guardUser), any())).thenReturn(true);
        when(incidentRepository.findById(incident.getId())).thenReturn(Optional.of(incident));
        when(incidentRepository.saveAndFlush(any()))
                .thenThrow(new OptimisticLockingFailureException("Row was updated by another transaction"));

        TransactionSynchronizationManager.initSynchronization();
        try {
            assertThrows(IllegalStateException.class,
                    () -> incidentService.claimIncident(incident.getId(), guardUser.getEmail()));

            TransactionSynchronizationUtils.triggerAfterCompletion(TransactionSynchronization.STATUS_ROLLED_BACK);

            verify(messagingTemplate, never()).convertAndSend(anyString(), any(Object.class));
        } finally {
            TransactionSynchronizationManager.clearSynchronization();
        }
    }

    @Test
    @DisplayName("Có transaction: resolve chỉ gửi /topic/incidents/updates sau commit, đúng 1 lần, payload giữ nguyên")
    void resolve_withTransaction_updateSentOnlyAfterCommit() {
        incident.setStatus(IncidentStatus.CLAIMED);
        incident.setClaimedBy(guardUser);
        when(incidentRepository.findById(incident.getId())).thenReturn(Optional.of(incident));
        when(userRepository.findByEmail(guardUser.getEmail())).thenReturn(Optional.of(guardUser));
        when(incidentRepository.saveAndFlush(any())).thenReturn(incident);
        IncidentResolveRequest req = IncidentResolveRequest.builder()
                .outcome(IncidentOutcome.VERIFIED)
                .resolutionCategory(IncidentResolutionCategory.REMINDED_DISPERSED)
                .resolutionNotes("Đã nhắc nhở")
                .build();

        TransactionSynchronizationManager.initSynchronization();
        try {
            incidentService.resolveIncident(incident.getId(), req, guardUser.getEmail());
            verify(messagingTemplate, never()).convertAndSend(anyString(), any(Object.class));

            TransactionSynchronizationUtils.triggerAfterCommit();

            Map<String, Object> payload = sentIncidentUpdate();
            assertEquals(incident.getId(), payload.get("incidentId"));
            assertEquals("RESOLVED_VERIFIED", payload.get("status"));
            assertEquals("VERIFIED", payload.get("outcome"));
            assertEquals("REMINDED_DISPERSED", payload.get("resolutionCategory"));
            assertEquals("Đã nhắc nhở", payload.get("resolutionNotes"));
            assertEquals(guardUser.getId(), payload.get("resolvedById"));
            assertEquals("BV-001", payload.get("resolvedByCode"));
        } finally {
            TransactionSynchronizationManager.clearSynchronization();
        }
    }

    @Test
    @DisplayName("Có transaction: resolve bởi người không nhận sự cố -> AccessDeniedException, không gửi cập nhật")
    void resolve_byNonClaimer_sendsNothing() {
        User other = guard("Bảo vệ khác");
        incident.setStatus(IncidentStatus.CLAIMED);
        incident.setClaimedBy(other);
        when(incidentRepository.findById(incident.getId())).thenReturn(Optional.of(incident));
        when(userRepository.findByEmail(guardUser.getEmail())).thenReturn(Optional.of(guardUser));
        IncidentResolveRequest req = IncidentResolveRequest.builder()
                .outcome(IncidentOutcome.DISMISSED)
                .resolutionCategory(IncidentResolutionCategory.FALSE_ALARM)
                .build();

        TransactionSynchronizationManager.initSynchronization();
        try {
            assertThrows(org.springframework.security.access.AccessDeniedException.class,
                    () -> incidentService.resolveIncident(incident.getId(), req, guardUser.getEmail()));

            TransactionSynchronizationUtils.triggerAfterCompletion(TransactionSynchronization.STATUS_ROLLED_BACK);

            verify(messagingTemplate, never()).convertAndSend(anyString(), any(Object.class));
            verify(incidentRepository, never()).saveAndFlush(any());
        } finally {
            TransactionSynchronizationManager.clearSynchronization();
        }
    }

    @Test
    @DisplayName("searchIncidents: loại trừ bản ghi 'Đã gộp vào sự cố%' và trả kèm claimedByCode / resolvedByCode")
    @SuppressWarnings("unchecked")
    void searchIncidents_excludesMergedAndMapsHandlerCodes() {
        incident.setStatus(IncidentStatus.RESOLVED_VERIFIED);
        incident.setClaimedBy(guardUser);
        incident.setResolvedBy(guardUser);
        incident.setResolutionNotes("Đã xong");
        org.springframework.data.domain.Page<SecurityIncident> page =
                new org.springframework.data.domain.PageImpl<>(List.of(incident));
        when(incidentRepository.findAll(any(org.springframework.data.jpa.domain.Specification.class),
                any(org.springframework.data.domain.Pageable.class))).thenReturn(page);
        when(cameraRepository.findByCameraCodeIn(anyCollection()))
                .thenReturn(List.of(Camera.builder().cameraCode("CAM-001").name("Camera Sảnh").build()));

        org.springframework.data.domain.Page<IncidentDetailResponse> result =
                incidentService.searchIncidents(null, null, null, null, null, null, 0, 20);

        assertEquals(1, result.getTotalElements());
        IncidentDetailResponse item = result.getContent().get(0);
        assertEquals("Trần Văn Bảo", item.getClaimedByName());
        assertEquals("BV-001", item.getClaimedByCode());
        assertEquals("Trần Văn Bảo", item.getResolvedByName());
        assertEquals("BV-001", item.getResolvedByCode());

        ArgumentCaptor<org.springframework.data.jpa.domain.Specification<SecurityIncident>> specCaptor =
                ArgumentCaptor.forClass(org.springframework.data.jpa.domain.Specification.class);
        verify(incidentRepository).findAll(specCaptor.capture(), any(org.springframework.data.domain.Pageable.class));

        jakarta.persistence.criteria.Root<SecurityIncident> root = mock(jakarta.persistence.criteria.Root.class);
        jakarta.persistence.criteria.CriteriaQuery<?> query = mock(jakarta.persistence.criteria.CriteriaQuery.class);
        jakarta.persistence.criteria.CriteriaBuilder cb = mock(jakarta.persistence.criteria.CriteriaBuilder.class);
        jakarta.persistence.criteria.Path<Object> aiSupersededPath = mock(jakarta.persistence.criteria.Path.class);
        jakarta.persistence.criteria.Path<Object> detectedPath = mock(jakarta.persistence.criteria.Path.class);
        jakarta.persistence.criteria.Predicate p1 = mock(jakarta.persistence.criteria.Predicate.class);
        jakarta.persistence.criteria.Predicate p2 = mock(jakarta.persistence.criteria.Predicate.class);
        jakarta.persistence.criteria.Predicate p3 = mock(jakarta.persistence.criteria.Predicate.class);

        when(root.get("aiSuperseded")).thenReturn(aiSupersededPath);
        when(root.get("detectedAt")).thenReturn(detectedPath);
        when(cb.greaterThanOrEqualTo(any(), any(OffsetDateTime.class))).thenReturn(p1);
        when(cb.lessThanOrEqualTo(any(), any(OffsetDateTime.class))).thenReturn(p2);
        when(cb.isFalse(any())).thenReturn(p3);
        when(cb.and(any(jakarta.persistence.criteria.Predicate[].class))).thenReturn(mock(jakarta.persistence.criteria.Predicate.class));

        specCaptor.getValue().toPredicate(root, query, cb);

        verify(root).get("aiSuperseded");
        verify(cb).isFalse(any());
    }

    // ===== Sự cố động vật / vật thể ghi nhật ký ra vào theo đúng loại (fix/animal-access-log) =====

    private IncidentDetailResponse ingestOnConfidentialArea(String eventType, String details) {
        Area confidential = Area.builder()
                .id(UUID.randomUUID())
                .name("Phòng Server")
                .building("TOA_ALPHA")
                .areaLevel(com.fa26se040.icss.enums.AreaLevel.CONFIDENTIAL)
                .build();
        IncidentEventDto eventDto = IncidentEventDto.builder()
                .eventId("EVT-OBJ-" + eventType)
                .cameraCode("CAM-001")
                .eventType(eventType)
                .details(details)
                .imageUrl("http://minio:9000/security-evidence/snap.jpg")
                .build();
        when(cameraRepository.findByCameraCodeAndDeletedAtIsNull("CAM-001"))
                .thenReturn(Optional.of(Camera.builder().cameraCode("CAM-001").area(confidential).build()));
        when(incidentRepository.save(any())).thenAnswer(inv -> {
            SecurityIncident s = inv.getArgument(0);
            if (s.getId() == null) {
                s.setId(UUID.randomUUID());
            }
            return s;
        });
        return incidentService.ingestIncident(eventDto);
    }

    @Test
    @DisplayName("ANIMAL_INTRUSION -> recordAccessLog 3 tham số với ANIMAL_INTRUSION, lý do động vật, giữ sourceReferenceId")
    void ingestIncident_animal_recordsAccessLogAsAnimal() {
        IncidentDetailResponse result = ingestOnConfidentialArea("ANIMAL_INTRUSION", "Phát hiện chó");

        assertNotNull(result);
        ArgumentCaptor<com.fa26se040.icss.dto.accessdecision.CheckCameraEntryResponse> captor =
                ArgumentCaptor.forClass(com.fa26se040.icss.dto.accessdecision.CheckCameraEntryResponse.class);
        verify(cameraAccessLogService).recordAccessLog(captor.capture(), any(),
                eq(com.fa26se040.icss.enums.AccessResult.ANIMAL_INTRUSION));
        verify(cameraAccessLogService, never()).recordAccessLog(any(), any());
        assertEquals("Phát hiện động vật xâm nhập khu vực.", captor.getValue().getReason());
        assertEquals("UNKNOWN", captor.getValue().getUserCode());
        assertEquals(result.getId(), captor.getValue().getSourceReferenceId());
    }

    @Test
    @DisplayName("SUSPICIOUS_MOVING_OBJECT -> recordAccessLog 3 tham số với SUSPICIOUS_MOVING_OBJECT, lý do vật thể")
    void ingestIncident_suspiciousObject_recordsAccessLogAsObject() {
        IncidentDetailResponse result = ingestOnConfidentialArea("SUSPICIOUS_MOVING_OBJECT", "");

        assertNotNull(result);
        ArgumentCaptor<com.fa26se040.icss.dto.accessdecision.CheckCameraEntryResponse> captor =
                ArgumentCaptor.forClass(com.fa26se040.icss.dto.accessdecision.CheckCameraEntryResponse.class);
        verify(cameraAccessLogService).recordAccessLog(captor.capture(), any(),
                eq(com.fa26se040.icss.enums.AccessResult.SUSPICIOUS_MOVING_OBJECT));
        verify(cameraAccessLogService, never()).recordAccessLog(any(), any());
        assertEquals("Phát hiện vật thể chuyển động bất thường.", captor.getValue().getReason());
        assertEquals(result.getId(), captor.getValue().getSourceReferenceId());
    }

    @Test
    @DisplayName("UNKNOWN_PERSON vẫn gọi recordAccessLog 2 tham số như cũ")
    void ingestIncident_unknownPerson_stillUsesTwoArgRecordAccessLog() {
        IncidentDetailResponse result = ingestOnConfidentialArea("UNKNOWN_PERSON", "");

        assertNotNull(result);
        verify(cameraAccessLogService).recordAccessLog(argThat(entry ->
                "Phát hiện người chưa đăng ký tại khu vực giám sát.".equals(entry.getReason())), any());
        verify(cameraAccessLogService, never()).recordAccessLog(any(), any(), any());
    }
}
