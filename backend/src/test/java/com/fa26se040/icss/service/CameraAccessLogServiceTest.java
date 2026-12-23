package com.fa26se040.icss.service;

import com.fa26se040.icss.dto.accessdecision.CheckCameraEntryResponse;
import com.fa26se040.icss.dto.accesslog.CameraAccessLogResponse;
import com.fa26se040.icss.entity.Area;
import com.fa26se040.icss.entity.CameraAccessLog;
import com.fa26se040.icss.entity.User;
import com.fa26se040.icss.enums.AccessResult;
import com.fa26se040.icss.enums.AccessSource;
import com.fa26se040.icss.enums.ConfigKey;
import com.fa26se040.icss.repository.AreaRepository;
import com.fa26se040.icss.repository.CameraAccessLogRepository;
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

import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class CameraAccessLogServiceTest {

    @Mock
    private CameraAccessLogRepository cameraAccessLogRepository;

    @Mock
    private AreaRepository areaRepository;

    @Mock
    private UserRepository userRepository;

    @Mock
    private SimpMessagingTemplate messagingTemplate;

    @Mock
    private SystemConfigService systemConfigService;

    @InjectMocks
    private CameraAccessLogService cameraAccessLogService;

    private Area area;
    private User user;
    private UUID areaId;
    private UUID userId;

    @BeforeEach
    void setUp() {
        areaId = UUID.randomUUID();
        userId = UUID.randomUUID();
        area = Area.builder().id(areaId).name("Phòng Lab AI").build();
        user = User.builder().id(userId).userCode("SE170123").fullName("Nguyễn Văn Minh").accessLevel(1).build();
        cameraAccessLogService.clearDebounceCache();
        // Khung ngoài giờ AI_AFTER_HOUR_START / AI_AFTER_HOUR_END mặc định (V48) = 22:00–06:00
        lenient().when(systemConfigService.getString(ConfigKey.AI_AFTER_HOUR_START)).thenReturn("22:00");
        lenient().when(systemConfigService.getString(ConfigKey.AI_AFTER_HOUR_END)).thenReturn("06:00");
    }

    @Test
    @DisplayName("Ghi log thành công khi truy cập hợp lệ (AUTHORIZED_PERSON) và gửi qua WebSocket")
    void testRecordAccessLog_Authorized_Success() {
        OffsetDateTime now = OffsetDateTime.of(2026, 10, 14, 10, 0, 0, 0, ZoneOffset.ofHours(7));
        CheckCameraEntryResponse entryResponse = CheckCameraEntryResponse.builder()
                .allowed(true)
                .source(AccessSource.ACCESS_REQUEST)
                .reason("Có đơn xin quyền đã duyệt")
                .cameraCode("CAM-001")
                .areaId(areaId)
                .areaName("Phòng Lab AI")
                .userCode("SE170123")
                .build();

        when(areaRepository.findById(areaId)).thenReturn(Optional.of(area));
        when(userRepository.findByUserCodeAndDeletedAtIsNull("SE170123")).thenReturn(Optional.of(user));
        when(cameraAccessLogRepository.save(any(CameraAccessLog.class))).thenAnswer(invocation -> {
            CameraAccessLog log = invocation.getArgument(0);
            log.setId(UUID.randomUUID());
            return log;
        });

        CameraAccessLogResponse result = cameraAccessLogService.recordAccessLog(entryResponse, now);

        assertNotNull(result);
        assertEquals("CAM-001", result.getCameraCode());
        assertEquals("SE170123", result.getUserCode());
        assertEquals(AccessResult.AUTHORIZED_PERSON, result.getAccessResult());
        assertEquals(AccessSource.ACCESS_REQUEST, result.getAccessSource());

        // Verify WebSocket broadcast
        verify(messagingTemplate, times(1))
                .convertAndSend(eq("/topic/cameras/CAM-001/access-logs"), any(CameraAccessLogResponse.class));
    }

    @Test
    @DisplayName("Cơ chế Debounce 30s: Quét lại cùng 1 người tại cùng 1 camera trong 30s sẽ bị bỏ qua không lưu trùng")
    void testRecordAccessLog_Debounce_SkipsDuplicate() {
        OffsetDateTime now = OffsetDateTime.of(2026, 10, 14, 10, 0, 0, 0, ZoneOffset.ofHours(7));
        CheckCameraEntryResponse entryResponse = CheckCameraEntryResponse.builder()
                .allowed(true)
                .source(AccessSource.ACCESS_LEVEL)
                .reason("Cấp độ phù hợp")
                .cameraCode("CAM-001")
                .areaId(areaId)
                .userCode("SE170123")
                .build();

        when(areaRepository.findById(areaId)).thenReturn(Optional.of(area));
        when(userRepository.findByUserCodeAndDeletedAtIsNull("SE170123")).thenReturn(Optional.of(user));
        when(cameraAccessLogRepository.save(any())).thenAnswer(inv -> {
            CameraAccessLog log = inv.getArgument(0);
            log.setId(UUID.randomUUID());
            return log;
        });

        // Lần 1: Lưu thành công
        CameraAccessLogResponse first = cameraAccessLogService.recordAccessLog(entryResponse, now);
        assertNotNull(first);

        // Lần 2: 5 giây sau (vẫn trong khoảng 30s debounce)
        OffsetDateTime fiveSecondsLater = now.plusSeconds(5);
        CameraAccessLogResponse second = cameraAccessLogService.recordAccessLog(entryResponse, fiveSecondsLater);

        // Lần 2 bị debounce bỏ qua
        assertNull(second);
        verify(cameraAccessLogRepository, times(1)).save(any());
        verify(messagingTemplate, times(1)).convertAndSend(anyString(), any(Object.class));
    }

    @Test
    @DisplayName("Phân loại INTRUSION khi xuất hiện ban đêm ngoài giờ (22h - 6h) không có quyền")
    void testRecordAccessLog_NightIntrusion() {
        OffsetDateTime nightTime = OffsetDateTime.of(2026, 10, 14, 23, 30, 0, 0, ZoneOffset.ofHours(7));
        CheckCameraEntryResponse entryResponse = CheckCameraEntryResponse.builder()
                .allowed(false)
                .source(AccessSource.NONE)
                .reason("Không có quyền ra vào khu vực tại thời điểm này")
                .cameraCode("CAM-001")
                .areaId(areaId)
                .userCode("SE170123")
                .build();

        when(areaRepository.findById(areaId)).thenReturn(Optional.of(area));
        when(userRepository.findByUserCodeAndDeletedAtIsNull("SE170123")).thenReturn(Optional.of(user));
        when(cameraAccessLogRepository.save(any())).thenAnswer(inv -> inv.getArgument(0));

        CameraAccessLogResponse result = cameraAccessLogService.recordAccessLog(entryResponse, nightTime);

        assertNotNull(result);
        assertEquals(AccessResult.PERSON_INTRUSION, result.getAccessResult());
    }

    @Test
    @DisplayName("Phân loại UNKNOWN_PERSON khi người dùng không tồn tại trong hệ thống")
    void testRecordAccessLog_UnknownPerson() {
        OffsetDateTime daytime = OffsetDateTime.of(2026, 10, 14, 14, 0, 0, 0, ZoneOffset.ofHours(7));
        CheckCameraEntryResponse entryResponse = CheckCameraEntryResponse.builder()
                .allowed(false)
                .source(AccessSource.NONE)
                .reason("Người dùng không tồn tại hoặc đã bị xoá")
                .cameraCode("CAM-001")
                .areaId(areaId)
                .userCode("UNKNOWN-FACE")
                .build();

        when(areaRepository.findById(areaId)).thenReturn(Optional.of(area));
        when(userRepository.findByUserCodeAndDeletedAtIsNull("UNKNOWN-FACE")).thenReturn(Optional.empty());
        when(cameraAccessLogRepository.save(any())).thenAnswer(inv -> inv.getArgument(0));

        CameraAccessLogResponse result = cameraAccessLogService.recordAccessLog(entryResponse, daytime);

        assertNotNull(result);
        assertEquals(AccessResult.UNKNOWN_PERSON, result.getAccessResult());
        assertEquals("UNKNOWN-FACE", result.getUserCode());
        assertEquals("Người lạ / Chưa rõ mặt", result.getFullName());
        assertEquals("Phát hiện người chưa đăng ký tại khu vực giám sát.", result.getReasonDetails());
    }

    @Test
    @DisplayName("Tài khoản đã bị xoá mềm (deleted_at != null) khi quét camera được chuẩn hóa hoàn toàn về UNKNOWN_PERSON")
    void testRecordAccessLog_SoftDeletedUser_NormalizedToUnknownPerson() {
        OffsetDateTime daytime = OffsetDateTime.of(2026, 10, 16, 10, 41, 42, 0, ZoneOffset.ofHours(7));
        CheckCameraEntryResponse entryResponse = CheckCameraEntryResponse.builder()
                .allowed(false)
                .source(AccessSource.NONE)
                .reason("Người dùng không tồn tại")
                .cameraCode("CAM-001")
                .areaId(areaId)
                .userCode("SE194249")
                .build();

        when(areaRepository.findById(areaId)).thenReturn(Optional.of(area));
        when(userRepository.findByUserCodeAndDeletedAtIsNull("SE194249")).thenReturn(Optional.empty());
        when(cameraAccessLogRepository.save(any())).thenAnswer(inv -> inv.getArgument(0));

        CameraAccessLogResponse result = cameraAccessLogService.recordAccessLog(entryResponse, daytime);

        assertNotNull(result);
        assertEquals(AccessResult.UNKNOWN_PERSON, result.getAccessResult());
        assertEquals("SE194249", result.getUserCode());
        assertEquals("Người lạ / Chưa rõ mặt", result.getFullName());
        assertEquals("Phát hiện người chưa đăng ký tại khu vực giám sát.", result.getReasonDetails());
    }

    @Test
    @DisplayName("Khi AI không phát hiện được mã (userCode null/blank) thì mặc định lưu UNKNOWN")
    void testRecordAccessLog_NullUserCode_DefaultsToUnknown() {
        OffsetDateTime daytime = OffsetDateTime.of(2026, 10, 16, 10, 45, 0, 0, ZoneOffset.ofHours(7));
        CheckCameraEntryResponse entryResponse = CheckCameraEntryResponse.builder()
                .allowed(false)
                .source(AccessSource.NONE)
                .reason("Không nhận diện được khuôn mặt")
                .cameraCode("CAM-001")
                .areaId(areaId)
                .userCode(null)
                .build();

        when(areaRepository.findById(areaId)).thenReturn(Optional.of(area));
        when(cameraAccessLogRepository.save(any())).thenAnswer(inv -> inv.getArgument(0));

        CameraAccessLogResponse result = cameraAccessLogService.recordAccessLog(entryResponse, daytime);

        assertNotNull(result);
        assertEquals(AccessResult.UNKNOWN_PERSON, result.getAccessResult());
        assertEquals("UNKNOWN", result.getUserCode());
        assertEquals("Người lạ / Chưa rõ mặt", result.getFullName());
    }

    @Test
    @DisplayName("Sai giờ (người có đơn nhưng đến sớm hoặc hết hạn) -> UNAUTHORIZED_PERSON theo quyết định 03/11")
    void testRecordAccessLog_OutOfTime() {
        OffsetDateTime daytime = OffsetDateTime.of(2026, 10, 14, 14, 0, 0, 0, ZoneOffset.ofHours(7));
        CheckCameraEntryResponse entryResponse = CheckCameraEntryResponse.builder()
                .allowed(false)
                .source(AccessSource.NONE)
                .reason("Chưa tới khung giờ được cấp phép theo đơn (Bắt đầu lúc: 18:00)")
                .cameraCode("CAM-001")
                .areaId(areaId)
                .userCode("SE170123")
                .build();

        when(areaRepository.findById(areaId)).thenReturn(Optional.of(area));
        when(userRepository.findByUserCodeAndDeletedAtIsNull("SE170123")).thenReturn(Optional.of(user));
        when(cameraAccessLogRepository.save(any())).thenAnswer(inv -> inv.getArgument(0));

        CameraAccessLogResponse result = cameraAccessLogService.recordAccessLog(entryResponse, daytime);

        assertNotNull(result);
        assertEquals(AccessResult.UNAUTHORIZED_PERSON, result.getAccessResult());
    }

    @Test
    @DisplayName("Bỏ qua ghi nhật ký ra khỏi ROI: entryResponse có lý do chứa RA KHỎI ROI -> trả về null, không lưu CSDL")
    void testRecordAccessLog_UnknownPersonExit_ClassifiedAsUnknownPerson() {
        OffsetDateTime daytime = OffsetDateTime.of(2026, 10, 14, 14, 0, 0, 0, ZoneOffset.ofHours(7));
        CheckCameraEntryResponse entryResponse = CheckCameraEntryResponse.builder()
                .allowed(false)
                .source(AccessSource.NONE)
                .reason("[RA KHỎI ROI: Vùng giám sát 1] Người lạ rời khu vực (Thời gian lưu lại: 7s)")
                .cameraCode("CAM-001")
                .areaId(areaId)
                .userCode("UNKNOWN")
                .fullName("Người lạ / Chưa rõ mặt")
                .build();

        CameraAccessLogResponse result = cameraAccessLogService.recordAccessLog(entryResponse, daytime);

        assertNull(result);
        verify(cameraAccessLogRepository, never()).save(any());
    }

    @Test
    @DisplayName("T1: User có thật vào khu ngừng hoạt động (fullName null từ AccessDecisionService) -> nhật ký ghi tên user")
    void testRecordAccessLog_RealUserInactiveArea_LogsUserFullName() {
        OffsetDateTime daytime = OffsetDateTime.of(2026, 10, 14, 9, 0, 0, 0, ZoneOffset.ofHours(7));
        CheckCameraEntryResponse entryResponse = CheckCameraEntryResponse.builder()
                .allowed(false)
                .source(AccessSource.NONE)
                .reason("[VÀO ROI: Vùng 1] Khu vực đã ngừng hoạt động")
                .cameraCode("CAM-001")
                .areaId(areaId)
                .userCode("SE170123")
                .build();

        when(areaRepository.findById(areaId)).thenReturn(Optional.of(area));
        when(userRepository.findByUserCodeAndDeletedAtIsNull("SE170123")).thenReturn(Optional.of(user));
        when(cameraAccessLogRepository.save(any())).thenAnswer(inv -> inv.getArgument(0));

        cameraAccessLogService.recordAccessLog(entryResponse, daytime);

        ArgumentCaptor<CameraAccessLog> captor = ArgumentCaptor.forClass(CameraAccessLog.class);
        verify(cameraAccessLogRepository).save(captor.capture());
        assertEquals("Nguyễn Văn Minh", captor.getValue().getFullName());
        assertEquals(user, captor.getValue().getUser());
    }

    private static final String EXPIRED_ENTRY_REASON = "[VÀO ROI: Vùng 1] Đơn bảo lãnh đã hết hạn (Không có thẩm quyền)";

    private CheckCameraEntryResponse expiredRequestEntry() {
        return CheckCameraEntryResponse.builder()
                .allowed(false)
                .source(AccessSource.NONE)
                .reason(EXPIRED_ENTRY_REASON)
                .cameraCode("CAM-001")
                .areaId(areaId)
                .userCode("SE170123")
                .fullName("Nguyễn Văn Minh")
                .build();
    }

    @Test
    @DisplayName("T3: User vào khu khi đơn đã hết hạn, trong giờ hoạt động -> UNAUTHORIZED_PERSON")
    void testRecordAccessLog_ExpiredRequestExitDuringHours_UnauthorizedPerson() {
        OffsetDateTime daytime = OffsetDateTime.of(2026, 10, 14, 11, 0, 0, 0, ZoneOffset.ofHours(7));
        when(areaRepository.findById(areaId)).thenReturn(Optional.of(area));
        when(userRepository.findByUserCodeAndDeletedAtIsNull("SE170123")).thenReturn(Optional.of(user));
        when(cameraAccessLogRepository.save(any())).thenAnswer(inv -> inv.getArgument(0));

        CameraAccessLogResponse result = cameraAccessLogService.recordAccessLog(expiredRequestEntry(), daytime);

        assertNotNull(result);
        assertEquals(AccessResult.UNAUTHORIZED_PERSON, result.getAccessResult());
        assertEquals("Nguyễn Văn Minh", result.getFullName());
    }

    @Test
    @DisplayName("T4: User vào khu khi đơn đã hết hạn, ngoài giờ hoạt động (23:00) -> PERSON_INTRUSION, giữ tên user")
    void testRecordAccessLog_ExpiredRequestExitAfterHours_PersonIntrusion() {
        OffsetDateTime night = OffsetDateTime.of(2026, 10, 14, 23, 0, 0, 0, ZoneOffset.ofHours(7));
        when(areaRepository.findById(areaId)).thenReturn(Optional.of(area));
        when(userRepository.findByUserCodeAndDeletedAtIsNull("SE170123")).thenReturn(Optional.of(user));
        when(cameraAccessLogRepository.save(any())).thenAnswer(inv -> inv.getArgument(0));

        CameraAccessLogResponse result = cameraAccessLogService.recordAccessLog(expiredRequestEntry(), night);

        assertNotNull(result);
        assertEquals(AccessResult.PERSON_INTRUSION, result.getAccessResult());
        assertEquals("Nguyễn Văn Minh", result.getFullName());
    }

    @Test
    @DisplayName("Phân loại INTRUSION (Ngoài giờ) khi có sự cố gắn nhãn ngoài giờ kể cả trong giờ giả lập")
    void testRecordAccessLog_AfterHoursReason_ClassifiesAsIntrusion() {
        OffsetDateTime testTime = OffsetDateTime.of(2026, 10, 14, 15, 0, 0, 0, ZoneOffset.ofHours(7));
        CheckCameraEntryResponse entryResponse = CheckCameraEntryResponse.builder()
                .allowed(false)
                .source(AccessSource.NONE)
                .reason("[AFTER_HOURS_PRESENCE] Phát hiện đối tượng ngoài giờ quy định tại Lab AI")
                .cameraCode("CAM-001")
                .areaId(areaId)
                .userCode("SE170123")
                .build();

        when(areaRepository.findById(areaId)).thenReturn(Optional.of(area));
        when(userRepository.findByUserCodeAndDeletedAtIsNull("SE170123")).thenReturn(Optional.of(user));
        when(cameraAccessLogRepository.save(any())).thenAnswer(inv -> inv.getArgument(0));

        CameraAccessLogResponse result = cameraAccessLogService.recordAccessLog(entryResponse, testTime);

        assertNotNull(result);
        assertEquals(AccessResult.PERSON_INTRUSION, result.getAccessResult());
    }

    @Test
    @DisplayName("Phân loại UNAUTHORIZED_PERSON (Sai quyền) khi tài khoản không đủ cấp độ vào khu vực")
    void testRecordAccessLog_UnauthorizedAccess_InsufficientLevel() {
        OffsetDateTime daytime = OffsetDateTime.of(2026, 10, 14, 14, 0, 0, 0, ZoneOffset.ofHours(7));
        CheckCameraEntryResponse entryResponse = CheckCameraEntryResponse.builder()
                .allowed(false)
                .source(AccessSource.NONE)
                .reason("Cấp độ truy cập không đủ (Khu vực Cấp 2, người dùng Cấp 1)")
                .cameraCode("CAM-001")
                .areaId(areaId)
                .userCode("SE170123")
                .build();

        when(areaRepository.findById(areaId)).thenReturn(Optional.of(area));
        when(userRepository.findByUserCodeAndDeletedAtIsNull("SE170123")).thenReturn(Optional.of(user));
        when(cameraAccessLogRepository.save(any())).thenAnswer(inv -> inv.getArgument(0));

        CameraAccessLogResponse result = cameraAccessLogService.recordAccessLog(entryResponse, daytime);

        assertNotNull(result);
        assertEquals(AccessResult.UNAUTHORIZED_PERSON, result.getAccessResult());
    }

    // ===================== Khung ngoài giờ đọc từ cấu hình (AI_AFTER_HOUR_START / AI_AFTER_HOUR_END) =====================

    private static OffsetDateTime vn(int hour, int minute) {
        return OffsetDateTime.of(2026, 10, 14, hour, minute, 0, 0, ZoneOffset.ofHours(7));
    }

    private static CheckCameraEntryResponse deniedNoTimeHint() {
        return CheckCameraEntryResponse.builder()
                .allowed(false)
                .source(AccessSource.NONE)
                .reason("Cấp độ truy cập không đủ (Khu vực Cấp 3, người dùng Cấp 1)")
                .cameraCode("CAM-001")
                .areaId(UUID.randomUUID())
                .userCode("SE170123")
                .build();
    }

    private void afterHours(String start, String end) {
        lenient().when(systemConfigService.getString(ConfigKey.AI_AFTER_HOUR_START)).thenReturn(start);
        lenient().when(systemConfigService.getString(ConfigKey.AI_AFTER_HOUR_END)).thenReturn(end);
    }

    @Test
    @DisplayName("AH-01: Cấu hình 23:00–05:00, bị từ chối lúc 22:30 → không phải INTRUSION")
    void ah01_before23_NotIntrusion() {
        afterHours("23:00", "05:00");

        AccessResult result = cameraAccessLogService.classifyResult(deniedNoTimeHint(), vn(22, 30), true);

        assertEquals(AccessResult.UNAUTHORIZED_PERSON, result);
    }

    @Test
    @DisplayName("AH-02: Cấu hình 23:00–05:00, lúc 23:30 → INTRUSION; mốc 23:00 tính, 05:00 không tính; giờ quy về VN")
    void ah02_overnightWindow_Intrusion() {
        afterHours("23:00", "05:00");

        assertEquals(AccessResult.PERSON_INTRUSION, cameraAccessLogService.classifyResult(deniedNoTimeHint(), vn(23, 30), true));
        assertEquals(AccessResult.PERSON_INTRUSION, cameraAccessLogService.classifyResult(deniedNoTimeHint(), vn(23, 0), true));
        assertEquals(AccessResult.PERSON_INTRUSION, cameraAccessLogService.classifyResult(deniedNoTimeHint(), vn(4, 59), true));
        assertEquals(AccessResult.UNAUTHORIZED_PERSON, cameraAccessLogService.classifyResult(deniedNoTimeHint(), vn(5, 0), true));

        // 16:30 UTC = 23:30 giờ VN → INTRUSION; 14:30 UTC = 21:30 giờ VN → không
        OffsetDateTime utc1630 = OffsetDateTime.of(2026, 10, 14, 16, 30, 0, 0, ZoneOffset.UTC);
        OffsetDateTime utc1430 = OffsetDateTime.of(2026, 10, 14, 14, 30, 0, 0, ZoneOffset.UTC);
        assertEquals(AccessResult.PERSON_INTRUSION, cameraAccessLogService.classifyResult(deniedNoTimeHint(), utc1630, true));
        assertEquals(AccessResult.UNAUTHORIZED_PERSON, cameraAccessLogService.classifyResult(deniedNoTimeHint(), utc1430, true));
    }

    @Test
    @DisplayName("AH-03: Đổi cấu hình giữa 2 lần gọi → lần sau áp giá trị mới")
    void ah03_configChangeTakesEffectOnNextCall() {
        afterHours("23:00", "05:00");
        assertEquals(AccessResult.UNAUTHORIZED_PERSON, cameraAccessLogService.classifyResult(deniedNoTimeHint(), vn(22, 30), true));

        afterHours("22:00", "05:00");
        assertEquals(AccessResult.PERSON_INTRUSION, cameraAccessLogService.classifyResult(deniedNoTimeHint(), vn(22, 30), true));
    }

    @Test
    @DisplayName("AH-04: Khung trong ngày 12:00–13:00 → 12:30 INTRUSION; 11:59, 13:00, 23:30 thì không")
    void ah04_sameDayWindow() {
        afterHours("12:00", "13:00");

        assertEquals(AccessResult.PERSON_INTRUSION, cameraAccessLogService.classifyResult(deniedNoTimeHint(), vn(12, 30), true));
        assertEquals(AccessResult.PERSON_INTRUSION, cameraAccessLogService.classifyResult(deniedNoTimeHint(), vn(12, 0), true));
        assertEquals(AccessResult.UNAUTHORIZED_PERSON, cameraAccessLogService.classifyResult(deniedNoTimeHint(), vn(11, 59), true));
        assertEquals(AccessResult.UNAUTHORIZED_PERSON, cameraAccessLogService.classifyResult(deniedNoTimeHint(), vn(13, 0), true));
        assertEquals(AccessResult.UNAUTHORIZED_PERSON, cameraAccessLogService.classifyResult(deniedNoTimeHint(), vn(23, 30), true));
    }

    @Test
    @DisplayName("State Transition: DENIED (t=0) -> ALLOWED (t=10) -> DENIED (t=20) đều được lưu, không bị debounce chặn")
    void testRecordAccessLog_StateTransition_AllowedToDenied_NotDebounced() {
        OffsetDateTime t0 = OffsetDateTime.of(2026, 10, 14, 10, 0, 0, 0, ZoneOffset.ofHours(7));
        when(areaRepository.findById(areaId)).thenReturn(Optional.of(area));
        when(userRepository.findByUserCodeAndDeletedAtIsNull("SE170123")).thenReturn(Optional.of(user));
        when(cameraAccessLogRepository.save(any())).thenAnswer(inv -> inv.getArgument(0));

        CheckCameraEntryResponse denied1 = CheckCameraEntryResponse.builder()
                .allowed(false)
                .source(AccessSource.NONE)
                .reason("Chưa tới khung giờ được cấp phép theo đơn")
                .cameraCode("CAM-001")
                .areaId(areaId)
                .userCode("SE170123")
                .build();

        CheckCameraEntryResponse allowed = CheckCameraEntryResponse.builder()
                .allowed(true)
                .source(AccessSource.ACCESS_REQUEST)
                .reason("Có đơn xin quyền đã được duyệt trong khung thời gian")
                .cameraCode("CAM-001")
                .areaId(areaId)
                .userCode("SE170123")
                .build();

        CheckCameraEntryResponse denied2 = CheckCameraEntryResponse.builder()
                .allowed(false)
                .source(AccessSource.NONE)
                .reason("Hết hạn đơn duyệt")
                .cameraCode("CAM-001")
                .areaId(areaId)
                .userCode("SE170123")
                .build();

        // Lần 1: t=0 -> DENIED lưu thành công
        CameraAccessLogResponse res1 = cameraAccessLogService.recordAccessLog(denied1, t0);
        assertNotNull(res1);
        assertEquals(AccessResult.UNAUTHORIZED_PERSON, res1.getAccessResult());

        // Lần 2: t=10s (chạm startsAt) -> ALLOWED lưu thành công (và xóa DENIED khỏi debounce)
        CameraAccessLogResponse res2 = cameraAccessLogService.recordAccessLog(allowed, t0.plusSeconds(10));
        assertNotNull(res2);
        assertEquals(AccessResult.AUTHORIZED_PERSON, res2.getAccessResult());

        // Lần 3: t=20s (chạm expiresAt) -> DENIED lưu thành công (dù t=20 - t=0 = 20s < 30s debounce)
        CameraAccessLogResponse res3 = cameraAccessLogService.recordAccessLog(denied2, t0.plusSeconds(20));
        assertNotNull(res3);
        assertEquals(AccessResult.UNAUTHORIZED_PERSON, res3.getAccessResult());
    }

    private CheckCameraEntryResponse allowedSighting(String reason) {
        return CheckCameraEntryResponse.builder()
                .allowed(true)
                .source(AccessSource.ACCESS_REQUEST)
                .reason(reason)
                .cameraCode("CAM-001")
                .areaId(areaId)
                .userCode("SE170123")
                .build();
    }

    @Test
    @DisplayName("Debounce ROI: lượt nhận diện thường (t=0) rồi vào ROI (t=5) → log [VÀO ROI] vẫn được lưu")
    void testRecordAccessLog_RoiEntryNotSwallowedByPassiveSighting() {
        OffsetDateTime t0 = OffsetDateTime.of(2026, 10, 14, 10, 0, 0, 0, ZoneOffset.ofHours(7));
        when(areaRepository.findById(areaId)).thenReturn(Optional.of(area));
        when(userRepository.findByUserCodeAndDeletedAtIsNull("SE170123")).thenReturn(Optional.of(user));
        when(cameraAccessLogRepository.save(any())).thenAnswer(inv -> inv.getArgument(0));

        assertNotNull(cameraAccessLogService.recordAccessLog(allowedSighting("Có đơn xin quyền"), t0));
        assertNotNull(cameraAccessLogService.recordAccessLog(allowedSighting("[VÀO ROI: Cửa A] Có đơn xin quyền"), t0.plusSeconds(5)));
        // Vào ROI lần nữa trong 30s → bị chặn
        assertNull(cameraAccessLogService.recordAccessLog(allowedSighting("[VÀO ROI: Cửa A] Có đơn xin quyền"), t0.plusSeconds(10)));
    }

    @Test
    @DisplayName("Debounce ROI: vào ROI (t=0) rồi lượt nhận diện thường (t=5) → lượt thường bị chặn, chỉ 1 dòng")
    void testRecordAccessLog_PassiveSightingSwallowedAfterRoiEntry() {
        OffsetDateTime t0 = OffsetDateTime.of(2026, 10, 14, 10, 0, 0, 0, ZoneOffset.ofHours(7));
        when(areaRepository.findById(areaId)).thenReturn(Optional.of(area));
        when(userRepository.findByUserCodeAndDeletedAtIsNull("SE170123")).thenReturn(Optional.of(user));
        when(cameraAccessLogRepository.save(any())).thenAnswer(inv -> inv.getArgument(0));

        assertNotNull(cameraAccessLogService.recordAccessLog(allowedSighting("[VÀO ROI: Cửa A] Có đơn xin quyền"), t0));
        assertNull(cameraAccessLogService.recordAccessLog(allowedSighting("Có đơn xin quyền"), t0.plusSeconds(5)));
        verify(cameraAccessLogRepository, times(1)).save(any());
    }

    @Test
    @DisplayName("Luật ban đêm: GUARD được phép theo ACCESS_LEVEL lúc 23:00 → AUTHORIZED; người thường → PERSON_INTRUSION")
    void testClassifyResult_NightAllowed_GuardExempt() {
        OffsetDateTime night = OffsetDateTime.of(2026, 10, 14, 23, 0, 0, 0, ZoneOffset.ofHours(7));
        CheckCameraEntryResponse byLevel = CheckCameraEntryResponse.builder()
                .allowed(true)
                .source(AccessSource.ACCESS_LEVEL)
                .reason("Cấp độ truy cập của người dùng phù hợp với khu vực")
                .cameraCode("CAM-001")
                .userCode("GD001")
                .build();

        assertEquals(AccessResult.AUTHORIZED_PERSON, cameraAccessLogService.classifyResult(byLevel, night, true, true));
        assertEquals(AccessResult.PERSON_INTRUSION, cameraAccessLogService.classifyResult(byLevel, night, true, false));
    }

    @Test
    @DisplayName("Luật ban đêm qua recordAccessLog: user role GUARD được phép theo ACCESS_LEVEL lúc 23:00 → ghi AUTHORIZED_PERSON")
    void testRecordAccessLog_NightGuardByAccessLevel_Authorized() {
        OffsetDateTime night = OffsetDateTime.of(2026, 10, 14, 23, 0, 0, 0, ZoneOffset.ofHours(7));
        User guard = User.builder().id(UUID.randomUUID()).userCode("GD001").fullName("Bảo vệ A")
                .accessLevel(2).role(com.fa26se040.icss.enums.Role.GUARD).build();
        when(userRepository.findByUserCodeAndDeletedAtIsNull("GD001")).thenReturn(Optional.of(guard));
        when(cameraAccessLogRepository.save(any())).thenAnswer(inv -> inv.getArgument(0));

        CheckCameraEntryResponse byLevel = CheckCameraEntryResponse.builder()
                .allowed(true)
                .source(AccessSource.ACCESS_LEVEL)
                .reason("Cấp độ truy cập của người dùng phù hợp với khu vực")
                .cameraCode("CAM-001")
                .userCode("GD001")
                .build();

        CameraAccessLogResponse res = cameraAccessLogService.recordAccessLog(byLevel, night);
        assertNotNull(res);
        assertEquals(AccessResult.AUTHORIZED_PERSON, res.getAccessResult());
    }

    // ===================== Nguồn quyền miễn giờ giới nghiêm đọc từ cấu hình (AI_NIGHT_ALLOWED_ACCESS_SOURCES, V150) =====================

    /** Mặc định của khoá (ConfigKey), tách CSV như SystemConfigService.getNightAllowedAccessSources khi chưa sửa. */
    private static List<String> defaultNightSources() {
        return Arrays.stream(ConfigKey.AI_NIGHT_ALLOWED_ACCESS_SOURCES.getDefaultValue().split(","))
                .map(String::trim)
                .toList();
    }

    private void nightSources(List<String> sources) {
        when(systemConfigService.getNightAllowedAccessSources()).thenReturn(sources);
    }

    private static CheckCameraEntryResponse allowedBy(AccessSource source) {
        return CheckCameraEntryResponse.builder()
                .allowed(true)
                .source(source)
                .reason("Được phép ra vào khu vực")
                .cameraCode("CAM-001")
                .userCode("SE170123")
                .build();
    }

    @Test
    @DisplayName("Mặc định 4 nguồn: ACCESS_REQUEST ngoài giờ → AUTHORIZED; ACCESS_LEVEL ngoài giờ → PERSON_INTRUSION")
    void nightSources_defaultList_keepsOldBehaviour() {
        assertEquals(List.of("ASSIGNED_PERSONNEL", "ACCESS_REQUEST", "GUEST_VISIT", "INCIDENT_RESPONSE"), defaultNightSources());
        nightSources(defaultNightSources());

        assertEquals(AccessResult.AUTHORIZED_PERSON,
                cameraAccessLogService.classifyResult(allowedBy(AccessSource.ACCESS_REQUEST), vn(23, 30), true, false));
        assertEquals(AccessResult.PERSON_INTRUSION,
                cameraAccessLogService.classifyResult(allowedBy(AccessSource.ACCESS_LEVEL), vn(23, 30), true, false));
    }

    @Test
    @DisplayName("Admin thêm ACCESS_LEVEL: lần gọi kế tiếp ACCESS_LEVEL ngoài giờ → AUTHORIZED (đọc cấu hình mỗi lần)")
    void nightSources_accessLevelAdded_authorized() {
        nightSources(defaultNightSources());
        assertEquals(AccessResult.PERSON_INTRUSION,
                cameraAccessLogService.classifyResult(allowedBy(AccessSource.ACCESS_LEVEL), vn(23, 30), true, false));

        List<String> withAccessLevel = new ArrayList<>(defaultNightSources());
        withAccessLevel.add("ACCESS_LEVEL");
        nightSources(withAccessLevel);

        assertEquals(AccessResult.AUTHORIZED_PERSON,
                cameraAccessLogService.classifyResult(allowedBy(AccessSource.ACCESS_LEVEL), vn(23, 30), true, false));
    }

    @Test
    @DisplayName("Admin bỏ ACCESS_REQUEST: ACCESS_REQUEST ngoài giờ → PERSON_INTRUSION")
    void nightSources_accessRequestRemoved_intrusion() {
        nightSources(List.of("ASSIGNED_PERSONNEL", "GUEST_VISIT", "INCIDENT_RESPONSE"));

        assertEquals(AccessResult.PERSON_INTRUSION,
                cameraAccessLogService.classifyResult(allowedBy(AccessSource.ACCESS_REQUEST), vn(23, 30), true, false));
    }

    @Test
    @DisplayName("Bảo vệ ngoài giờ, backend cho phép với nguồn bất kỳ → AUTHORIZED, không đọc danh sách nguồn")
    void nightSources_guard_alwaysAuthorized() {
        for (AccessSource source : AccessSource.values()) {
            assertEquals(AccessResult.AUTHORIZED_PERSON,
                    cameraAccessLogService.classifyResult(allowedBy(source), vn(23, 30), true, true), source.name());
        }
        verify(systemConfigService, never()).getNightAllowedAccessSources();
    }

    @Test
    @DisplayName("Trong giờ: không áp luật ban đêm, ACCESS_LEVEL → AUTHORIZED, không đọc danh sách nguồn")
    void nightSources_daytime_ruleNotApplied() {
        assertEquals(AccessResult.AUTHORIZED_PERSON,
                cameraAccessLogService.classifyResult(allowedBy(AccessSource.ACCESS_LEVEL), vn(14, 0), true, false));
        assertEquals(AccessResult.AUTHORIZED_PERSON,
                cameraAccessLogService.classifyResult(allowedBy(AccessSource.ACCESS_REQUEST), vn(14, 0), true, false));
        verify(systemConfigService, never()).getNightAllowedAccessSources();
    }

    @Test
    @DisplayName("Thiếu nguồn hoặc NONE ngoài giờ → PERSON_INTRUSION, không đọc danh sách nguồn")
    void nightSources_missingOrNoneSource_intrusion() {
        assertEquals(AccessResult.PERSON_INTRUSION,
                cameraAccessLogService.classifyResult(allowedBy(null), vn(23, 30), true, false));
        assertEquals(AccessResult.PERSON_INTRUSION,
                cameraAccessLogService.classifyResult(allowedBy(AccessSource.NONE), vn(23, 30), true, false));
        verify(systemConfigService, never()).getNightAllowedAccessSources();
    }

    @Test
    @DisplayName("Debounce đồng thời: 2 luồng gọi recordAccessLog [VÀO ROI] cùng mili-giây -> chỉ ghi đúng 1 bản ghi")
    void testRecordAccessLog_ConcurrentRoiEntryCalls_OnlyOnePersisted() throws Exception {
        OffsetDateTime t0 = OffsetDateTime.of(2026, 12, 3, 15, 35, 1, 0, ZoneOffset.ofHours(7));
        when(areaRepository.findById(areaId)).thenReturn(Optional.of(area));
        when(userRepository.findByUserCodeAndDeletedAtIsNull("SE170123")).thenReturn(Optional.of(user));
        when(cameraAccessLogRepository.save(any())).thenAnswer(inv -> inv.getArgument(0));

        CheckCameraEntryResponse fullFrameEntry = CheckCameraEntryResponse.builder()
                .allowed(false)
                .source(AccessSource.NONE)
                .reason("[VÀO ROI: Toàn khung hình] Cấp độ truy cập không đủ")
                .cameraCode("CAM-005")
                .areaId(areaId)
                .userCode("SE170123")
                .build();
        CheckCameraEntryResponse zoneEntry = CheckCameraEntryResponse.builder()
                .allowed(false)
                .source(AccessSource.NONE)
                .reason("[VÀO ROI: Vùng giám sát] Cấp độ truy cập không đủ")
                .cameraCode("CAM-005")
                .areaId(areaId)
                .userCode("SE170123")
                .build();

        CountDownLatch startGate = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Future<CameraAccessLogResponse> f1 = pool.submit(() -> {
                startGate.await();
                return cameraAccessLogService.recordAccessLog(fullFrameEntry, t0);
            });
            Future<CameraAccessLogResponse> f2 = pool.submit(() -> {
                startGate.await();
                return cameraAccessLogService.recordAccessLog(zoneEntry, t0.plusNanos(1_500_000));
            });
            startGate.countDown();
            CameraAccessLogResponse r1 = f1.get();
            CameraAccessLogResponse r2 = f2.get();
            long savedCount = Arrays.asList(r1, r2).stream().filter(java.util.Objects::nonNull).count();
            assertEquals(1L, savedCount);
            verify(cameraAccessLogRepository, times(1)).save(any());
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    @DisplayName("reconcileLateAuthorizedAccessLog: đã có lượt AUTHORIZED_PERSON gần đó -> xoá lượt UNKNOWN tạm thừa")
    void reconcileLateAuthorizedAccessLog_deletesDuplicateUnknownWhenAuthorizedExists() {
        UUID incidentId = UUID.randomUUID();
        OffsetDateTime detectedAt = OffsetDateTime.now().minusSeconds(2);
        CameraAccessLog tempLog = CameraAccessLog.builder()
                .id(UUID.randomUUID())
                .cameraCode("CAM-0013")
                .userCode("UNKNOWN")
                .accessResult(AccessResult.UNKNOWN_PERSON)
                .sourceReferenceId(incidentId)
                .loggedAt(detectedAt)
                .build();
        when(cameraAccessLogRepository.findBySourceReferenceId(incidentId)).thenReturn(List.of(tempLog));
        when(cameraAccessLogRepository.existsAuthorizedLogInWindow(
                eq("CAM-0013"), eq("SE170123"), eq("Nguyễn Văn Minh"), any(), any())).thenReturn(true);

        cameraAccessLogService.reconcileLateAuthorizedAccessLog(
                incidentId, "CAM-0013", "SE170123", "Nguyễn Văn Minh", "Nguyễn Văn Minh (SE170123)",
                detectedAt, OffsetDateTime.now());

        verify(cameraAccessLogRepository).deleteAll(List.of(tempLog));
        verify(cameraAccessLogRepository, never()).save(any());
    }

    @Test
    @DisplayName("reconcileLateAuthorizedAccessLog: chưa có lượt AUTHORIZED_PERSON -> chuyển đổi lượt UNKNOWN thành AUTHORIZED_PERSON")
    void reconcileLateAuthorizedAccessLog_convertsUnknownToAuthorizedWhenNoneExists() {
        UUID incidentId = UUID.randomUUID();
        OffsetDateTime detectedAt = OffsetDateTime.now().minusSeconds(2);
        CameraAccessLog tempLog = CameraAccessLog.builder()
                .id(UUID.randomUUID())
                .cameraCode("CAM-0013")
                .userCode("UNKNOWN")
                .accessResult(AccessResult.UNKNOWN_PERSON)
                .sourceReferenceId(incidentId)
                .loggedAt(detectedAt)
                .build();
        when(cameraAccessLogRepository.findBySourceReferenceId(incidentId)).thenReturn(List.of(tempLog));
        when(cameraAccessLogRepository.existsAuthorizedLogInWindow(
                eq("CAM-0013"), eq("SE170123"), eq("Nguyễn Văn Minh"), any(), any())).thenReturn(false);
        when(userRepository.findByUserCodeAndDeletedAtIsNull("SE170123")).thenReturn(Optional.of(user));
        when(cameraAccessLogRepository.save(any())).thenAnswer(inv -> inv.getArgument(0));

        cameraAccessLogService.reconcileLateAuthorizedAccessLog(
                incidentId, "CAM-0013", "SE170123", "Nguyễn Văn Minh", "Nguyễn Văn Minh (SE170123)",
                detectedAt, OffsetDateTime.now());

        assertEquals(AccessResult.AUTHORIZED_PERSON, tempLog.getAccessResult());
        assertEquals("SE170123", tempLog.getUserCode());
        assertEquals("Nguyễn Văn Minh", tempLog.getFullName());
        assertNull(tempLog.getSourceReferenceId());
        verify(cameraAccessLogRepository).save(tempLog);
        verify(messagingTemplate).convertAndSend(eq("/topic/cameras/CAM-0013/access-logs"), any(CameraAccessLogResponse.class));
    }

    @Test
    @DisplayName("reconcileLateUnauthorizedAccessLog: đã có lượt UNAUTHORIZED/INTRUSION gần đó -> xoá lượt UNKNOWN tạm thừa")
    void reconcileLateUnauthorizedAccessLog_deletesDuplicateUnknownWhenUnauthorizedExists() {
        UUID incidentId = UUID.randomUUID();
        OffsetDateTime detectedAt = OffsetDateTime.now().minusSeconds(2);
        CameraAccessLog tempLog = CameraAccessLog.builder()
                .id(UUID.randomUUID())
                .cameraCode("CAM-0013")
                .userCode("UNKNOWN")
                .accessResult(AccessResult.UNKNOWN_PERSON)
                .sourceReferenceId(incidentId)
                .loggedAt(detectedAt)
                .build();
        when(cameraAccessLogRepository.findBySourceReferenceId(incidentId)).thenReturn(List.of(tempLog));
        when(cameraAccessLogRepository.existsUnauthorizedLogInWindow(
                eq("CAM-0013"), eq("SE194249"), eq("Nguyễn Hoàng Minh"), any(), any())).thenReturn(true);

        cameraAccessLogService.reconcileLateUnauthorizedAccessLog(
                incidentId, "CAM-0013", "SE194249", "Nguyễn Hoàng Minh", "Nguyễn Hoàng Minh (SE194249)",
                "UNAUTHORIZED_PERSON", "Cấp độ không đủ", detectedAt, OffsetDateTime.now());

        verify(cameraAccessLogRepository).deleteAll(List.of(tempLog));
        verify(cameraAccessLogRepository, never()).save(any());
    }

    @Test
    @DisplayName("reconcileLateUnauthorizedAccessLog: chưa có lượt từ chối -> chuyển đổi lượt UNKNOWN thành UNAUTHORIZED_PERSON / PERSON_INTRUSION")
    void reconcileLateUnauthorizedAccessLog_convertsUnknownToUnauthorizedOrIntrusion() {
        UUID incidentId = UUID.randomUUID();
        OffsetDateTime detectedAt = OffsetDateTime.now().minusSeconds(2);
        CameraAccessLog tempLog = CameraAccessLog.builder()
                .id(UUID.randomUUID())
                .cameraCode("CAM-0013")
                .userCode("UNKNOWN")
                .accessResult(AccessResult.UNKNOWN_PERSON)
                .sourceReferenceId(incidentId)
                .loggedAt(detectedAt)
                .build();
        when(cameraAccessLogRepository.findBySourceReferenceId(incidentId)).thenReturn(List.of(tempLog));
        when(cameraAccessLogRepository.existsUnauthorizedLogInWindow(
                eq("CAM-0013"), eq("SE194249"), eq("Nguyễn Hoàng Minh"), any(), any())).thenReturn(false);
        when(userRepository.findByUserCodeAndDeletedAtIsNull("SE194249")).thenReturn(Optional.of(user));
        when(cameraAccessLogRepository.save(any())).thenAnswer(inv -> inv.getArgument(0));

        cameraAccessLogService.reconcileLateUnauthorizedAccessLog(
                incidentId, "CAM-0013", "SE194249", "Nguyễn Hoàng Minh", "Nguyễn Hoàng Minh (SE194249)",
                "PERSON_INTRUSION", "Tên: Nguyễn Hoàng Minh (SE194249)\nLý do: Đột nhập ngoài giờ hoạt động",
                detectedAt, OffsetDateTime.now());

        assertEquals(AccessResult.PERSON_INTRUSION, tempLog.getAccessResult());
        assertEquals("SE170123", tempLog.getUserCode());
        assertEquals("Nguyễn Văn Minh", tempLog.getFullName());
        assertEquals("Đột nhập ngoài giờ hoạt động", tempLog.getReasonDetails());
        assertNull(tempLog.getSourceReferenceId());
        verify(cameraAccessLogRepository).save(tempLog);
        verify(messagingTemplate).convertAndSend(eq("/topic/cameras/CAM-0013/access-logs"), any(CameraAccessLogResponse.class));
    }

    // ===== Sự cố động vật / vật thể bất thường (fix/animal-access-log) =====

    private CheckCameraEntryResponse objectEntry(String reason, UUID incidentId) {
        return CheckCameraEntryResponse.builder()
                .allowed(false).source(AccessSource.NONE).reason(reason)
                .cameraCode("CAM-OBJ").areaId(areaId).areaName("Phòng Lab AI")
                .userCode("UNKNOWN").sourceReferenceId(incidentId).build();
    }

    private CheckCameraEntryResponse strangerEntry() {
        return CheckCameraEntryResponse.builder()
                .allowed(false).source(AccessSource.NONE)
                .reason("Phát hiện người chưa đăng ký tại khu vực giám sát.")
                .cameraCode("CAM-OBJ").areaId(areaId).areaName("Phòng Lab AI")
                .userCode("UNKNOWN").build();
    }

    private void stubSaveReturnsArgument() {
        lenient().when(areaRepository.findById(areaId)).thenReturn(Optional.of(area));
        when(cameraAccessLogRepository.save(any(CameraAccessLog.class))).thenAnswer(inv -> {
            CameraAccessLog l = inv.getArgument(0);
            l.setId(UUID.randomUUID());
            return l;
        });
    }

    @Test
    @DisplayName("Động vật: lưu đúng ANIMAL_INTRUSION, tên 'Động vật', user null, không tra bảng users")
    void recordAccessLog_animal_savesAnimalResultWithoutUser() {
        OffsetDateTime now = OffsetDateTime.of(2026, 10, 14, 10, 0, 0, 0, ZoneOffset.ofHours(7));
        UUID incidentId = UUID.randomUUID();
        stubSaveReturnsArgument();

        CameraAccessLogResponse result = cameraAccessLogService.recordAccessLog(
                objectEntry("Phát hiện động vật xâm nhập khu vực.", incidentId), now, AccessResult.ANIMAL_INTRUSION);

        assertNotNull(result);
        ArgumentCaptor<CameraAccessLog> captor = ArgumentCaptor.forClass(CameraAccessLog.class);
        verify(cameraAccessLogRepository).save(captor.capture());
        CameraAccessLog saved = captor.getValue();
        assertEquals(AccessResult.ANIMAL_INTRUSION, saved.getAccessResult());
        assertEquals("Động vật", saved.getFullName());
        assertNull(saved.getUser());
        assertNull(saved.getUserAccessLevel());
        assertEquals("UNKNOWN", saved.getUserCode());
        assertEquals(incidentId, saved.getSourceReferenceId());
        assertEquals("Phát hiện động vật xâm nhập khu vực.", saved.getReasonDetails());
        verifyNoInteractions(userRepository);
    }

    @Test
    @DisplayName("Vật thể: lưu đúng SUSPICIOUS_MOVING_OBJECT, tên 'Vật thể bất thường'")
    void recordAccessLog_object_savesObjectResult() {
        OffsetDateTime now = OffsetDateTime.of(2026, 10, 14, 10, 0, 0, 0, ZoneOffset.ofHours(7));
        stubSaveReturnsArgument();

        cameraAccessLogService.recordAccessLog(
                objectEntry("Phát hiện vật thể chuyển động bất thường.", UUID.randomUUID()), now,
                AccessResult.SUSPICIOUS_MOVING_OBJECT);

        ArgumentCaptor<CameraAccessLog> captor = ArgumentCaptor.forClass(CameraAccessLog.class);
        verify(cameraAccessLogRepository).save(captor.capture());
        assertEquals(AccessResult.SUSPICIOUS_MOVING_OBJECT, captor.getValue().getAccessResult());
        assertEquals("Vật thể bất thường", captor.getValue().getFullName());
        assertNull(captor.getValue().getUser());
        verifyNoInteractions(userRepository);
    }

    @Test
    @DisplayName("objectResult không phải động vật / vật thể -> IllegalArgumentException, không lưu")
    void recordAccessLog_invalidObjectResult_throws() {
        OffsetDateTime now = OffsetDateTime.of(2026, 10, 14, 10, 0, 0, 0, ZoneOffset.ofHours(7));
        for (AccessResult bad : List.of(AccessResult.UNKNOWN_PERSON, AccessResult.AUTHORIZED_PERSON, AccessResult.FACE_SPOOF)) {
            assertThrows(IllegalArgumentException.class,
                    () -> cameraAccessLogService.recordAccessLog(strangerEntry(), now, bad), bad.name());
        }
        verifyNoInteractions(cameraAccessLogRepository);
    }

    @Test
    @DisplayName("Cùng camera: động vật rồi 1 giây sau người lạ -> cả hai được lưu")
    void debounce_animalThenStranger_bothSaved() {
        OffsetDateTime t0 = OffsetDateTime.of(2026, 10, 14, 10, 0, 0, 0, ZoneOffset.ofHours(7));
        stubSaveReturnsArgument();

        assertNotNull(cameraAccessLogService.recordAccessLog(
                objectEntry("Phát hiện động vật xâm nhập khu vực.", UUID.randomUUID()), t0, AccessResult.ANIMAL_INTRUSION));
        assertNotNull(cameraAccessLogService.recordAccessLog(strangerEntry(), t0.plusSeconds(1)));

        ArgumentCaptor<CameraAccessLog> captor = ArgumentCaptor.forClass(CameraAccessLog.class);
        verify(cameraAccessLogRepository, times(2)).save(captor.capture());
        assertEquals(AccessResult.ANIMAL_INTRUSION, captor.getAllValues().get(0).getAccessResult());
        assertEquals(AccessResult.UNKNOWN_PERSON, captor.getAllValues().get(1).getAccessResult());
    }

    @Test
    @DisplayName("Cùng camera: người lạ rồi 1 giây sau động vật -> cả hai được lưu")
    void debounce_strangerThenAnimal_bothSaved() {
        OffsetDateTime t0 = OffsetDateTime.of(2026, 10, 14, 10, 0, 0, 0, ZoneOffset.ofHours(7));
        stubSaveReturnsArgument();

        assertNotNull(cameraAccessLogService.recordAccessLog(strangerEntry(), t0));
        assertNotNull(cameraAccessLogService.recordAccessLog(
                objectEntry("Phát hiện động vật xâm nhập khu vực.", UUID.randomUUID()), t0.plusSeconds(1), AccessResult.ANIMAL_INTRUSION));

        ArgumentCaptor<CameraAccessLog> captor = ArgumentCaptor.forClass(CameraAccessLog.class);
        verify(cameraAccessLogRepository, times(2)).save(captor.capture());
        assertEquals(AccessResult.UNKNOWN_PERSON, captor.getAllValues().get(0).getAccessResult());
        assertEquals(AccessResult.ANIMAL_INTRUSION, captor.getAllValues().get(1).getAccessResult());
    }

    @Test
    @DisplayName("Cùng camera: động vật rồi vật thể 1 giây sau -> cả hai được lưu (khoá tách theo loại)")
    void debounce_animalThenObject_bothSaved() {
        OffsetDateTime t0 = OffsetDateTime.of(2026, 10, 14, 10, 0, 0, 0, ZoneOffset.ofHours(7));
        stubSaveReturnsArgument();

        assertNotNull(cameraAccessLogService.recordAccessLog(
                objectEntry("Phát hiện động vật xâm nhập khu vực.", UUID.randomUUID()), t0, AccessResult.ANIMAL_INTRUSION));
        assertNotNull(cameraAccessLogService.recordAccessLog(
                objectEntry("Phát hiện vật thể chuyển động bất thường.", UUID.randomUUID()), t0.plusSeconds(1),
                AccessResult.SUSPICIOUS_MOVING_OBJECT));

        verify(cameraAccessLogRepository, times(2)).save(any(CameraAccessLog.class));
    }

    @Test
    @DisplayName("Hai log động vật cùng camera cách nhau dưới số giây debounce -> chỉ lưu 1")
    void debounce_twoAnimalsWithinWindow_onlyOneSaved() {
        OffsetDateTime t0 = OffsetDateTime.of(2026, 10, 14, 10, 0, 0, 0, ZoneOffset.ofHours(7));
        stubSaveReturnsArgument();

        assertNotNull(cameraAccessLogService.recordAccessLog(
                objectEntry("Phát hiện động vật xâm nhập khu vực.", UUID.randomUUID()), t0, AccessResult.ANIMAL_INTRUSION));
        assertNull(cameraAccessLogService.recordAccessLog(
                objectEntry("Phát hiện động vật xâm nhập khu vực.", UUID.randomUUID()), t0.plusSeconds(5), AccessResult.ANIMAL_INTRUSION));

        verify(cameraAccessLogRepository, times(1)).save(any(CameraAccessLog.class));
    }
}
