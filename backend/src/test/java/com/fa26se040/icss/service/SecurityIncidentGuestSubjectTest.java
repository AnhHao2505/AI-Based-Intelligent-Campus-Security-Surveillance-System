package com.fa26se040.icss.service;

import com.fa26se040.icss.dto.incident.IncidentDetailResponse;
import com.fa26se040.icss.dto.incident.IncidentEventDto;
import com.fa26se040.icss.entity.Area;
import com.fa26se040.icss.entity.Camera;
import com.fa26se040.icss.entity.Guest;
import com.fa26se040.icss.entity.SecurityIncident;
import com.fa26se040.icss.entity.User;
import com.fa26se040.icss.enums.AreaLevel;
import com.fa26se040.icss.enums.IncidentStatus;
import com.fa26se040.icss.enums.Role;
import com.fa26se040.icss.repository.CameraRepository;
import com.fa26se040.icss.repository.GuardShiftRepository;
import com.fa26se040.icss.repository.GuestRepository;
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

import java.time.OffsetDateTime;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * Sự cố của khách đã nhận diện: cột "Người" hiện họ tên khách (không "Người lạ"), không lộ mã nội bộ guests.id (UUID)
 * ở mã người hay ghi chú trả cho client. Người dùng thường và người lạ giữ nguyên như cũ.
 */
@ExtendWith(MockitoExtension.class)
class SecurityIncidentGuestSubjectTest {

    private static final String CAMERA = "CAM-001";
    private static final String SESSION = "6f1c2a52-0d55-4a5e-9a3e-1f7e0c1d2b3a";
    private static final String UPDATES_TOPIC = "/topic/incidents/updates";
    private static final UUID GUEST_ID = UUID.fromString("3b2f9c1e-7a4d-4e8b-9c0f-1a2b3c4d5e6f");
    private static final String UUID_PATTERN = "(?i).*[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}.*";

    @Mock private SecurityIncidentRepository incidentRepository;
    @Mock private CameraRepository cameraRepository;
    @Mock private UserRepository userRepository;
    @Mock private SimpMessagingTemplate messagingTemplate;
    @Mock private CameraAccessLogService cameraAccessLogService;
    @Mock private GuardShiftRepository guardShiftRepository;
    @Mock private IncidentRecipientResolver incidentRecipientResolver;
    @Mock private IncidentEscalationRepository incidentEscalationRepository;
    @Mock private com.fa26se040.icss.config.AiServiceRestTemplate restTemplate;
    @Mock private GuestRepository guestRepository;

    @InjectMocks
    private SecurityIncidentService incidentService;

    private Area area;

    @BeforeEach
    void setUp() {
        ReflectionTestUtils.setField(incidentService, "guestRepository", guestRepository);
        area = Area.builder().id(UUID.randomUUID()).name("Phòng Lab 1").building("TOA_ALPHA")
                .areaLevel(AreaLevel.CONFIDENTIAL).build();
    }

    private void stubCameraAndSave() {
        when(cameraRepository.findByCameraCodeAndDeletedAtIsNull(CAMERA))
                .thenReturn(Optional.of(Camera.builder().cameraCode(CAMERA).area(area).build()));
        when(incidentRepository.save(any())).thenAnswer(inv -> {
            SecurityIncident i = inv.getArgument(0);
            i.setId(UUID.randomUUID());
            return i;
        });
    }

    private static IncidentEventDto alert(String eventType, String details) {
        return IncidentEventDto.builder()
                .eventId(UUID.randomUUID().toString())
                .cameraCode(CAMERA)
                .eventType(eventType)
                .details(details)
                .build();
    }

    private SecurityIncident savedIncident() {
        ArgumentCaptor<SecurityIncident> captor = ArgumentCaptor.forClass(SecurityIncident.class);
        verify(incidentRepository).save(captor.capture());
        return captor.getValue();
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> sentUpdate() {
        ArgumentCaptor<Object> captor = ArgumentCaptor.forClass(Object.class);
        verify(messagingTemplate).convertAndSend(eq(UPDATES_TOPIC), captor.capture());
        return (Map<String, Object>) captor.getValue();
    }

    // ===== Sự cố AI gửi thẳng (UNAUTHORIZED_PERSON / PERSON_INTRUSION / UNKNOWN_PERSON) =====

    @Test
    @DisplayName("Khách (AI hiện tại, nhãn 'Tên: Họ Tên (Khách)'): lưu họ tên khách, không lưu mã")
    void guestLabel_savesGuestName() {
        stubCameraAndSave();

        IncidentDetailResponse res = incidentService.ingestIncident(alert("UNAUTHORIZED_PERSON",
                "[UNAUTHORIZED_PERSON] Tên: Lê Thị Hoa (Khách)\nLý do: Ngoài giờ tiếp khách\nVị trí: Phòng Lab 1"));

        SecurityIncident saved = savedIncident();
        assertEquals("Lê Thị Hoa (Khách)", saved.getSubjectFullName());
        assertNull(saved.getSubjectUserCode());
        assertEquals("Lê Thị Hoa (Khách)", res.getSubjectFullName());
        assertNull(res.getSubjectUserCode());
    }

    @Test
    @DisplayName("Khách (AI trước 30/11, kèm '(guests.id)'): họ tên lấy từ DB, ghi chú trả về không có UUID")
    void guestLabelWithInternalId_nameFromDb_noUuidShown() {
        stubCameraAndSave();
        when(guestRepository.findById(GUEST_ID))
                .thenReturn(Optional.of(Guest.builder().id(GUEST_ID).fullName("Lê Thị Hoa").build()));

        IncidentDetailResponse res = incidentService.ingestIncident(alert("PERSON_INTRUSION",
                "[PERSON_INTRUSION] Tên: Lê Thị Hoa (Khách) (" + GUEST_ID + ")\nLý do: Ngoài giờ hoạt động\nVị trí: Phòng Lab 1"));

        SecurityIncident saved = savedIncident();
        assertEquals("Lê Thị Hoa (Khách)", saved.getSubjectFullName());
        assertNull(saved.getSubjectUserCode());
        assertEquals("Lê Thị Hoa (Khách)", res.getSubjectFullName());
        assertEquals("Tên: Lê Thị Hoa (Khách)\nLý do: Ngoài giờ hoạt động\nVị trí: Phòng Lab 1", res.getResolutionNotes());
        assertFalse(res.getResolutionNotes().matches("(?s)" + UUID_PATTERN));
    }

    @Test
    @DisplayName("Người dùng thường: mã và họ tên lấy từ bảng users như cũ, không tra bảng khách")
    void normalUser_unchanged() {
        stubCameraAndSave();
        User u = User.builder().id(UUID.randomUUID()).userCode("SV-001").fullName("Nguyễn Văn Tuấn")
                .role(Role.NORMAL_USER).build();
        when(userRepository.findByUserCodeAndDeletedAtIsNull("SV-001")).thenReturn(Optional.of(u));

        IncidentDetailResponse res = incidentService.ingestIncident(alert("UNAUTHORIZED_PERSON",
                "[UNAUTHORIZED_PERSON] Tên: Nguyễn Văn Tuấn (SV-001)\nLý do: Cấp độ không đủ\nVị trí: Phòng Lab 1"));

        SecurityIncident saved = savedIncident();
        assertEquals("SV-001", saved.getSubjectUserCode());
        assertEquals("Nguyễn Văn Tuấn", saved.getSubjectFullName());
        assertEquals("SV-001", res.getSubjectUserCode());
        assertEquals("Nguyễn Văn Tuấn", res.getSubjectFullName());
        verifyNoInteractions(guestRepository);
    }

    @Test
    @DisplayName("Người lạ: không mã, không tên (FE hiện 'Người lạ'), không tra bảng khách")
    void stranger_staysUnnamed() {
        stubCameraAndSave();

        IncidentDetailResponse res = incidentService.ingestIncident(alert("UNKNOWN_PERSON",
                "[UNKNOWN_PERSON] Vị trí: Phòng Lab 1"));

        SecurityIncident saved = savedIncident();
        assertNull(saved.getSubjectUserCode());
        assertNull(saved.getSubjectFullName());
        assertNull(res.getSubjectUserCode());
        assertNull(res.getSubjectFullName());
        verifyNoInteractions(guestRepository);
    }

    // ===== IDENTITY_UPDATE: AI nhận ra khách sau khi đã chốt cảnh báo người lạ =====

    private SecurityIncident openUnknownIncident() {
        return SecurityIncident.builder()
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

    private static IncidentEventDto guestIdentityUpdate(String outcome, String details) {
        return IncidentEventDto.builder()
                .eventId(UUID.randomUUID().toString())
                .cameraCode(CAMERA)
                .eventType("IDENTITY_UPDATE")
                .roiSessionId(SESSION)
                .identityOutcome(outcome)
                .userCode(GUEST_ID.toString())
                .userName("Lê Thị Hoa (Khách)")
                .details(details)
                .build();
    }

    @Test
    @DisplayName("IDENTITY_UPDATE AUTHORIZED cho khách: đóng mềm sự cố tạm, ghi chú và identityNotice chỉ có họ tên, không có UUID")
    void identityAuthorized_guest_noUuidInNotes() {
        SecurityIncident incident = openUnknownIncident();
        when(incidentRepository.findFirstByAiSessionIdAndCameraCodeOrderByDetectedAtDesc(SESSION, CAMERA))
                .thenReturn(Optional.of(incident));
        when(incidentRepository.saveAndFlush(any())).thenAnswer(inv -> inv.getArgument(0));

        IncidentDetailResponse res = incidentService.ingestIncident(guestIdentityUpdate("AUTHORIZED",
                "[IDENTITY_UPDATE] Tên: Lê Thị Hoa (Khách) (" + GUEST_ID + ")\nKết quả: Có quyền ra vào"));

        verify(incidentRepository).saveAndFlush(incident);
        assertEquals(IncidentStatus.RESOLVED_DISMISSED, incident.getStatus());
        assertTrue(incident.isAiSuperseded());
        assertTrue(res.getResolutionNotes().contains("Tự đóng: AI xác minh danh tính muộn, Lê Thị Hoa (Khách) có quyền ra vào."));
        assertFalse(res.getResolutionNotes().matches("(?s)" + UUID_PATTERN));
        Map<String, Object> payload = sentUpdate();
        assertEquals("RESOLVED_DISMISSED", payload.get("status"));
        assertEquals(true, payload.get("aiSuperseded"));
        assertEquals(true, payload.get("autoResolved"));
        assertFalse(String.valueOf(payload.get("identityNotice")).matches("(?s)" + UUID_PATTERN));
        assertFalse(String.valueOf(payload.get("resolutionNotes")).matches("(?s)" + UUID_PATTERN));
    }

    @Test
    @DisplayName("IDENTITY_UPDATE UNAUTHORIZED cho khách: client nhận họ tên khách, mã người rỗng (DB vẫn giữ mã để gộp sự cố)")
    void identityUnauthorized_guest_nameShownCodeHidden() {
        SecurityIncident incident = openUnknownIncident();
        when(incidentRepository.findFirstByAiSessionIdAndCameraCodeOrderByDetectedAtDesc(SESSION, CAMERA))
                .thenReturn(Optional.of(incident));
        when(incidentRepository.saveAndFlush(any())).thenAnswer(inv -> inv.getArgument(0));

        IncidentDetailResponse res = incidentService.ingestIncident(guestIdentityUpdate("UNAUTHORIZED",
                "[UNAUTHORIZED_PERSON] Tên: Lê Thị Hoa (Khách)\nLý do: Ngoài giờ tiếp khách\nVị trí: Phòng Lab 1"));

        assertEquals(GUEST_ID.toString(), incident.getSubjectUserCode());
        assertEquals("Lê Thị Hoa (Khách)", incident.getSubjectFullName());
        assertNull(res.getSubjectUserCode());
        assertEquals("Lê Thị Hoa (Khách)", res.getSubjectFullName());
        Map<String, Object> payload = sentUpdate();
        assertNull(payload.get("subjectUserCode"));
        assertEquals("Lê Thị Hoa (Khách)", payload.get("subjectFullName"));
        assertFalse(String.valueOf(payload.get("identityNotice")).matches("(?s)" + UUID_PATTERN));
    }

    @Test
    @DisplayName("IDENTITY_UPDATE UNAUTHORIZED cho khách không kèm tên: tra họ tên khách theo guests.id")
    void identityUnauthorized_guestWithoutName_nameFromDb() {
        SecurityIncident incident = openUnknownIncident();
        when(incidentRepository.findFirstByAiSessionIdAndCameraCodeOrderByDetectedAtDesc(SESSION, CAMERA))
                .thenReturn(Optional.of(incident));
        when(incidentRepository.saveAndFlush(any())).thenAnswer(inv -> inv.getArgument(0));
        when(guestRepository.findById(GUEST_ID))
                .thenReturn(Optional.of(Guest.builder().id(GUEST_ID).fullName("Lê Thị Hoa").build()));
        IncidentEventDto dto = guestIdentityUpdate("UNAUTHORIZED", "");
        dto.setUserName(null);

        incidentService.ingestIncident(dto);

        assertEquals("Lê Thị Hoa (Khách)", incident.getSubjectFullName());
        assertFalse(String.valueOf(sentUpdate().get("identityNotice")).matches("(?s)" + UUID_PATTERN));
    }

    // ===== Dữ liệu cũ: chỉ đổi phần hiển thị =====

    @Test
    @DisplayName("Ghi chú cũ có '(UUID)': bỏ khi hiển thị; mã người dùng thật giữ nguyên")
    void displayHelpers_hideOnlyInternalIds() {
        assertEquals("Tên: Anh Hào\nLý do: Ngoài giờ tiếp khách",
                SecurityIncidentService.hideInternalIds("Tên: Anh Hào (" + GUEST_ID + ")\nLý do: Ngoài giờ tiếp khách"));
        assertEquals("Tên: Nguyễn Văn Tuấn (SV-001)",
                SecurityIncidentService.hideInternalIds("Tên: Nguyễn Văn Tuấn (SV-001)"));
        assertEquals("Đã gộp vào sự cố #" + GUEST_ID,
                SecurityIncidentService.hideInternalIds("Đã gộp vào sự cố #" + GUEST_ID));
        assertNull(SecurityIncidentService.hideInternalIds(null));
        assertNull(SecurityIncidentService.displaySubjectCode(GUEST_ID.toString()));
        assertEquals("SV-001", SecurityIncidentService.displaySubjectCode("SV-001"));
        assertNull(SecurityIncidentService.displaySubjectCode(null));
    }
}
