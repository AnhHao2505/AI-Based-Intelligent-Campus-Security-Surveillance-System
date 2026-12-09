package com.fa26se040.icss.service;

import com.fa26se040.icss.dto.camera.CameraDetailResponse;
import com.fa26se040.icss.dto.camera.CameraStreamConfigRequest;
import com.fa26se040.icss.dto.camera.CameraStreamConfigResponse;
import com.fa26se040.icss.dto.camera.CreateCameraRequest;
import com.fa26se040.icss.dto.camera.RoiGeometry;
import com.fa26se040.icss.dto.camera.RoiUpdateRequest;
import com.fa26se040.icss.entity.Area;
import com.fa26se040.icss.entity.Camera;
import com.fa26se040.icss.entity.CameraStreamConfiguration;
import com.fa26se040.icss.enums.AreaLevel;
import com.fa26se040.icss.enums.AuditAction;
import com.fa26se040.icss.enums.AuditTargetType;
import com.fa26se040.icss.enums.CameraStatus;
import com.fa26se040.icss.enums.CameraType;
import com.fa26se040.icss.enums.OperationalStatus;
import com.fa26se040.icss.exception.CameraErrorCode;
import com.fa26se040.icss.exception.CameraException;
import com.fa26se040.icss.repository.AreaRepository;
import com.fa26se040.icss.repository.CameraRepository;
import com.fa26se040.icss.repository.CameraStreamConfigurationRepository;
import com.fa26se040.icss.util.AesEncryptionUtil;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;

import java.util.*;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class CameraServiceTest {

    @Mock
    private CameraRepository cameraRepository;

    @Mock
    private CameraStreamConfigurationRepository cameraStreamConfigurationRepository;

    @Mock
    private MediaMtxService mediaMtxService;

    @Mock
    private AesEncryptionUtil aesEncryptionUtil;

    @Mock
    private MinioStorageService minioStorageService;

    @Mock
    private RoiGeometryValidator roiGeometryValidator;

    @Mock
    private SystemConfigService systemConfigService;

    @Mock
    private AreaRepository areaRepository;

    @Mock
    private AuditService auditService;

    @Mock
    private com.fa26se040.icss.util.RtspHandshakeChecker rtspHandshakeChecker;
    @Mock
    private com.fa26se040.icss.config.AiServiceRestTemplate restTemplate;
    @Mock
    private AiFaceCacheRefreshNotifier aiFaceCacheRefreshNotifier;

    @InjectMocks
    private CameraService cameraService;

    private Camera testCamera;
    private UUID testCameraId;

    @BeforeEach
    void setUp() {
        testCameraId = UUID.randomUUID();
        testCamera = Camera.builder()
                .id(testCameraId)
                .cameraCode("CAM-001")
                .name("Camera Cổng Chính")
                .status(CameraStatus.ACTIVE)
                .operationalStatus(OperationalStatus.ONLINE)
                .area(Area.builder().id(UUID.randomUUID()).name("Cổng chính").build())
                .build();
        org.springframework.test.util.ReflectionTestUtils.setField(cameraService, "defaultTimeoutMs", 10000);
        org.springframework.test.util.ReflectionTestUtils.setField(cameraService, "aiFaceCacheRefreshNotifier", aiFaceCacheRefreshNotifier);
    }

    @Test
    @DisplayName("CreateCamera: should auto-generate 4-digit gap-filling camera code (CAM-%04d)")
    void testCreateCameraAutoCodeFromSequence() {
        UUID areaId = UUID.randomUUID();
        when(areaRepository.findByIdAndDeletedAtIsNull(areaId))
                .thenReturn(Optional.of(Area.builder().id(areaId).isActive(true).build()));
        when(cameraRepository.findAllCamCodes()).thenReturn(List.of("CAM-001", "CAM-0002", "CAM-0004"));
        when(cameraRepository.save(any(Camera.class))).thenAnswer(invocation -> {
            Camera c = invocation.getArgument(0);
            c.setId(UUID.randomUUID());
            return c;
        });

        CreateCameraRequest req = CreateCameraRequest.builder()
                .name("Camera Tòa Nhà Alpha")
                .areaId(areaId)
                .build();

        CameraDetailResponse response = cameraService.createCamera(req);

        assertNotNull(response);
        assertEquals("CAM-0003", response.getCameraCode());
        assertEquals("Camera Tòa Nhà Alpha", response.getName());
        assertEquals(CameraStatus.ACTIVE, response.getStatus());
        assertEquals(OperationalStatus.OFFLINE, response.getOperationalStatus());
        verify(cameraRepository).findAllCamCodes();
    }

    @Test
    @DisplayName("CreateCamera: should throw ERR_CAM_003 when cameraCode already exists")
    void testCreateCameraDuplicateCode() {
        UUID areaId = UUID.randomUUID();
        when(cameraRepository.existsByCameraCode("CAM-999")).thenReturn(true);

        CreateCameraRequest req = CreateCameraRequest.builder()
                .cameraCode("CAM-999")
                .name("Camera Trùng")
                .areaId(areaId)
                .build();

        CameraException ex = assertThrows(CameraException.class, () -> cameraService.createCamera(req));
        assertEquals(CameraErrorCode.ERR_CAM_003, ex.getErrorCode());
        verify(cameraRepository, never()).save(any());
    }

    @Test
    @DisplayName("ListCameras: forceSync=true should query MediaMTX live status")
    void testListCamerasWithForceSync() {
        Pageable effectivePageable = PageRequest.of(0, 10, org.springframework.data.domain.Sort.by(org.springframework.data.domain.Sort.Direction.ASC, "cameraCode"));
        Page<Camera> cameraPage = new PageImpl<>(List.of(testCamera));
        when(cameraRepository.findFiltered(eq("%%"), isNull(), isNull(), eq(effectivePageable))).thenReturn(cameraPage);
        when(mediaMtxService.getLivePathStatuses()).thenReturn(Collections.emptyMap());

        cameraService.listCameras(null, null, null, true, PageRequest.of(0, 10));

        verify(mediaMtxService).getLivePathStatuses();
    }

    @Test
    @DisplayName("UpsertStreamConfig: Pure persistence saves DB without MediaMTX side-effects and returns encrypted config")
    void testUpsertStreamConfigSuccess() {
        testCamera.setOperationalStatus(OperationalStatus.OFFLINE);
        when(cameraRepository.findById(testCameraId)).thenReturn(Optional.of(testCamera));
        when(cameraStreamConfigurationRepository.findByCameraId(testCameraId)).thenReturn(Optional.empty());
        when(mediaMtxService.formatPathName("CAM-001")).thenReturn("cam-001");
        when(aesEncryptionUtil.encrypt("Secret123")).thenReturn("ENC_GCM:encrypted-blob");

        when(cameraStreamConfigurationRepository.save(any(CameraStreamConfiguration.class)))
                .thenAnswer(invocation -> {
                    CameraStreamConfiguration cfg = invocation.getArgument(0);
                    cfg.setId(UUID.randomUUID());
                    return cfg;
                });

        CameraStreamConfigRequest req = CameraStreamConfigRequest.builder()
                .host("192.168.1.50")
                .port(554)
                .username("admin")
                .password("Secret123")
                .mainStreamPath("/live/ch0")
                .build();

        CameraStreamConfigResponse response = cameraService.upsertStreamConfig(testCameraId, req);

        assertNotNull(response);
        assertEquals("192.168.1.50", response.getHost());
        assertEquals(554, response.getPort());
        assertEquals("admin", response.getUsername());
        assertTrue(response.getIsPasswordConfigured());
        assertEquals("http://localhost:8889/cam-001/whep", response.getWhepUrl());
        assertEquals(OperationalStatus.OFFLINE, response.getOperationalStatus());

        // Verify Gateway và Socket RTSP KHÔNG bị gọi khi chỉ Lưu cấu hình
        verify(mediaMtxService, never()).syncCameraPathStrict(any(), any());
        verify(mediaMtxService, never()).syncCameraPath(any(), any());
        verify(rtspHandshakeChecker, never()).check(any(), anyInt(), any(), anyInt());

        verify(aesEncryptionUtil).encrypt("Secret123");
        verify(cameraStreamConfigurationRepository).save(any());
        verify(cameraRepository).save(any());
    }

    @Test
    @DisplayName("UpsertStreamConfig: Throws ERR_STREAM_004 when camera is ONLINE to prevent hot-reload stream breakage")
    void testUpsertStreamConfig_rejectedWhenCameraIsOnline() {
        testCamera.setOperationalStatus(OperationalStatus.ONLINE);
        when(cameraRepository.findById(testCameraId)).thenReturn(Optional.of(testCamera));

        CameraStreamConfigRequest req = CameraStreamConfigRequest.builder()
                .host("192.168.1.50")
                .port(554)
                .username("admin")
                .password("Secret123")
                .mainStreamPath("/live/ch0")
                .build();

        CameraException ex = assertThrows(CameraException.class, () ->
                cameraService.upsertStreamConfig(testCameraId, req));
        assertEquals(CameraErrorCode.ERR_STREAM_004, ex.getErrorCode());

        verify(cameraStreamConfigurationRepository, never()).save(any());
        verify(mediaMtxService, never()).syncCameraPath(any(), any());
    }

    @Test
    @DisplayName("DeleteCamera: happy path should soft-delete, keep the original area, and clean MediaMTX path")
    void testDeleteCamera_happyPath_keepsAreaAndCleansGateway() {
        when(cameraRepository.findById(testCameraId)).thenReturn(Optional.of(testCamera));
        Area originalArea = testCamera.getArea();

        cameraService.deleteCamera(testCameraId);

        verify(cameraRepository).save(argThat(c ->
                c.getArea() == originalArea &&
                c.getStatus() == CameraStatus.DECOMMISSIONED &&
                c.getOperationalStatus() == OperationalStatus.OFFLINE &&
                c.getDeletedAt() != null
        ));
        verify(mediaMtxService).deleteCameraPath("CAM-001");
        verify(auditService).record(
                eq(AuditTargetType.CAMERA),
                eq(AuditAction.DELETE),
                eq(testCameraId.toString()),
                eq(originalArea),
                isNull(),
                argThat(snap -> snap instanceof com.fa26se040.icss.dto.accesscontrol.snapshot.CameraAuditSnapshot s
                        && !s.deleted() && s.status() == CameraStatus.ACTIVE),
                argThat(snap -> snap instanceof com.fa26se040.icss.dto.accesscontrol.snapshot.CameraAuditSnapshot s
                        && s.deleted() && s.status() == CameraStatus.DECOMMISSIONED && s.operationalStatus() == OperationalStatus.OFFLINE),
                contains("Xóa camera"),
                nullable(com.fa26se040.icss.dto.audit.AuditActor.class)
        );
    }

    @Test
    @DisplayName("DecommissionCamera: should transition to DECOMMISSIONED and OFFLINE, retain area, and clean MediaMTX path")
    void testDecommissionCamera_happyPath_retainsAreaAndCleansGateway() {
        when(cameraRepository.findById(testCameraId)).thenReturn(Optional.of(testCamera));
        when(cameraRepository.save(any(Camera.class))).thenAnswer(invocation -> invocation.getArgument(0));

        CameraDetailResponse response = cameraService.decommissionCamera(testCameraId);

        assertNotNull(response);
        assertEquals(CameraStatus.DECOMMISSIONED, response.getStatus());
        assertEquals(OperationalStatus.OFFLINE, response.getOperationalStatus());
        assertNotNull(testCamera.getArea(), "Decommission camera must retain area association (BR-CAM-06)");
        verify(cameraRepository).save(argThat(c ->
                c.getArea() != null &&
                c.getStatus() == CameraStatus.DECOMMISSIONED &&
                c.getOperationalStatus() == OperationalStatus.OFFLINE
        ));
        verify(mediaMtxService).deleteCameraPath("CAM-001");
        verify(auditService).record(
                eq(AuditTargetType.CAMERA),
                eq(AuditAction.DEACTIVATE),
                eq(testCameraId.toString()),
                eq(testCamera.getArea()),
                isNull(),
                argThat(snap -> snap instanceof com.fa26se040.icss.dto.accesscontrol.snapshot.CameraAuditSnapshot s
                        && !s.deleted() && s.status() == CameraStatus.ACTIVE),
                argThat(snap -> snap instanceof com.fa26se040.icss.dto.accesscontrol.snapshot.CameraAuditSnapshot s
                        && !s.deleted() && s.status() == CameraStatus.DECOMMISSIONED && s.operationalStatus() == OperationalStatus.OFFLINE),
                contains("Tắt camera"),
                nullable(com.fa26se040.icss.dto.audit.AuditActor.class)
        );
    }

    @Test
    @DisplayName("DeleteCamera: not found should throw ERR_CAM_002")
    void testDeleteCamera_notFound_throwsERR_CAM_002() {
        UUID nonExistentId = UUID.randomUUID();
        when(cameraRepository.findById(nonExistentId)).thenReturn(Optional.empty());

        CameraException ex = assertThrows(CameraException.class, () -> cameraService.deleteCamera(nonExistentId));
        assertEquals(CameraErrorCode.ERR_CAM_002, ex.getErrorCode());
        verify(cameraRepository, never()).save(any());
        verify(mediaMtxService, never()).deleteCameraPath(anyString());
    }

    @Test
    @DisplayName("ROI (Hạng mục 3): updateRoiGeometry lưu polygon hợp lệ khi snapshotBase64 == null, không gọi MinIO upload")
    void testUpdateRoiGeometry_withoutSnapshot_savesPolygonsWithoutMinio() {
        when(cameraRepository.findById(testCameraId)).thenReturn(Optional.of(testCamera));
        when(cameraRepository.save(any(Camera.class))).thenAnswer(invocation -> invocation.getArgument(0));

        RoiGeometry.RoiPolygon polygon = RoiGeometry.RoiPolygon.builder()
                .label("Khu vực cấm")
                .vertices(List.of(
                        RoiGeometry.RoiPolygon.Vertex.builder().x(java.math.BigDecimal.valueOf(0.1)).y(java.math.BigDecimal.valueOf(0.1)).build(),
                        RoiGeometry.RoiPolygon.Vertex.builder().x(java.math.BigDecimal.valueOf(0.9)).y(java.math.BigDecimal.valueOf(0.1)).build(),
                        RoiGeometry.RoiPolygon.Vertex.builder().x(java.math.BigDecimal.valueOf(0.9)).y(java.math.BigDecimal.valueOf(0.9)).build()
                ))
                .build();
        RoiUpdateRequest req = new RoiUpdateRequest();
        req.setRoiGeometry(RoiGeometry.builder().polygons(List.of(polygon)).build());
        req.setSnapshotBase64(null);

        CameraDetailResponse response = cameraService.updateRoiGeometry(testCameraId, req);

        assertNotNull(response);
        assertNotNull(response.getRoiGeometry());
        assertEquals(1, response.getRoiGeometry().getPolygons().size());
        verify(roiGeometryValidator).validate(any(RoiGeometry.class));
    }

    @Test
    @DisplayName("ROI (Hạng mục 3 - Error): updateRoiGeometry từ chối polygon ngoài [0, 1] bằng ERR_ROI_* và không lưu DB")
    void testUpdateRoiGeometry_invalidPolygon_throwsErrRoiAndDoesNotSave() {
        when(cameraRepository.findById(testCameraId)).thenReturn(Optional.of(testCamera));
        doThrow(new CameraException(CameraErrorCode.ERR_ROI_003))
                .when(roiGeometryValidator).validate(any(RoiGeometry.class));

        RoiGeometry.RoiPolygon invalidPolygon = RoiGeometry.RoiPolygon.builder()
                .label("Out of bounds")
                .vertices(List.of(
                        RoiGeometry.RoiPolygon.Vertex.builder().x(java.math.BigDecimal.valueOf(-0.2)).y(java.math.BigDecimal.valueOf(0.1)).build(),
                        RoiGeometry.RoiPolygon.Vertex.builder().x(java.math.BigDecimal.valueOf(1.2)).y(java.math.BigDecimal.valueOf(0.1)).build(),
                        RoiGeometry.RoiPolygon.Vertex.builder().x(java.math.BigDecimal.valueOf(0.5)).y(java.math.BigDecimal.valueOf(0.9)).build()
                ))
                .build();
        RoiUpdateRequest req = new RoiUpdateRequest();
        req.setRoiGeometry(RoiGeometry.builder().polygons(List.of(invalidPolygon)).build());

        CameraException ex = assertThrows(CameraException.class,
                () -> cameraService.updateRoiGeometry(testCameraId, req));
        assertEquals(CameraErrorCode.ERR_ROI_003, ex.getErrorCode());
        verify(cameraRepository, never()).save(any());
    }

    @Test
    @DisplayName("SyncLiveStatus: Camera ONLINE nhưng MediaMTX ready=false quá thời gian khởi tạo -> chuyển OFFLINE và dừng AI worker")
    void testSyncLiveOperationalStatuses_unreadyPathPastGraceWindow_marksOffline() {
        testCamera.setStatus(CameraStatus.ACTIVE);
        testCamera.setOperationalStatus(OperationalStatus.ONLINE);
        testCamera.setUpdatedAt(java.time.OffsetDateTime.now().minusSeconds(60));

        when(mediaMtxService.formatPathName("CAM-001")).thenReturn("cam-001");
        when(mediaMtxService.getLivePathStatuses()).thenReturn(Map.of("cam-001", false));
        when(cameraRepository.findActiveWithStreamConfigByStatus(CameraStatus.ACTIVE)).thenReturn(List.of(testCamera));

        cameraService.syncLiveOperationalStatuses();

        assertEquals(OperationalStatus.OFFLINE, testCamera.getOperationalStatus());
        verify(cameraRepository).save(argThat(c -> c.getOperationalStatus() == OperationalStatus.OFFLINE));
    }

    @Test
    @DisplayName("SyncLiveStatus: Camera ONLINE trong 25s đầu sau khi bật stream vẫn được giữ ONLINE để chờ MediaMTX kéo luồng")
    void testSyncLiveOperationalStatuses_unreadyPathWithinGraceWindow_staysOnline() {
        testCamera.setStatus(CameraStatus.ACTIVE);
        testCamera.setOperationalStatus(OperationalStatus.ONLINE);
        testCamera.setUpdatedAt(java.time.OffsetDateTime.now().minusSeconds(5));

        when(mediaMtxService.formatPathName("CAM-001")).thenReturn("cam-001");
        when(mediaMtxService.getLivePathStatuses()).thenReturn(Map.of("cam-001", false));
        when(cameraRepository.findActiveWithStreamConfigByStatus(CameraStatus.ACTIVE)).thenReturn(List.of(testCamera));

        cameraService.syncLiveOperationalStatuses();

        assertEquals(OperationalStatus.ONLINE, testCamera.getOperationalStatus());
        verify(cameraRepository, never()).save(any());
    }

    @Test
    @DisplayName("SyncLiveStatus: MediaMTX trả về 0 path (emptyMap) khi camera đã ONLINE quá grace -> chuyển OFFLINE")
    void testSyncLiveOperationalStatuses_emptyMediaMtxPathsPastGrace_marksOffline() {
        testCamera.setStatus(CameraStatus.ACTIVE);
        testCamera.setOperationalStatus(OperationalStatus.ONLINE);
        testCamera.setUpdatedAt(java.time.OffsetDateTime.now().minusSeconds(60));

        when(mediaMtxService.formatPathName("CAM-001")).thenReturn("cam-001");
        when(mediaMtxService.getLivePathStatuses()).thenReturn(Collections.emptyMap());
        when(cameraRepository.findActiveWithStreamConfigByStatus(CameraStatus.ACTIVE)).thenReturn(List.of(testCamera));

        cameraService.syncLiveOperationalStatuses();

        assertEquals(OperationalStatus.OFFLINE, testCamera.getOperationalStatus());
        verify(cameraRepository).save(argThat(c -> c.getOperationalStatus() == OperationalStatus.OFFLINE));
    }

    @Test
    @DisplayName("F-03: Camera đã xóa mềm (deletedAt != null) bị chặn ở getCameraDetail, updateCamera, decommissionCamera")
    void softDeletedCamera_isRejectedAcrossDetailUpdateDecommission() {
        testCamera.setDeletedAt(java.time.OffsetDateTime.now().minusMinutes(5));
        when(cameraRepository.findById(testCameraId)).thenReturn(Optional.of(testCamera));

        CameraException exDetail = assertThrows(CameraException.class, () -> cameraService.getCameraDetail(testCameraId));
        assertEquals(CameraErrorCode.ERR_CAM_002, exDetail.getErrorCode());

        com.fa26se040.icss.dto.camera.UpdateCameraRequest updateReq =
                com.fa26se040.icss.dto.camera.UpdateCameraRequest.builder().name("Updated").build();
        CameraException exUpdate = assertThrows(CameraException.class, () -> cameraService.updateCamera(testCameraId, updateReq));
        assertEquals(CameraErrorCode.ERR_CAM_002, exUpdate.getErrorCode());

        CameraException exDecomm = assertThrows(CameraException.class, () -> cameraService.decommissionCamera(testCameraId));
        assertEquals(CameraErrorCode.ERR_CAM_002, exDecomm.getErrorCode());
    }

    @Test
    @DisplayName("F-03: Camera DECOMMISSIONED bị chặn ở updateCamera với ERR_STREAM_003")
    void decommissionedCamera_isRejectedOnUpdate() {
        testCamera.setStatus(CameraStatus.DECOMMISSIONED);
        when(cameraRepository.findById(testCameraId)).thenReturn(Optional.of(testCamera));

        com.fa26se040.icss.dto.camera.UpdateCameraRequest updateReq =
                com.fa26se040.icss.dto.camera.UpdateCameraRequest.builder().name("Updated").build();
        CameraException ex = assertThrows(CameraException.class, () -> cameraService.updateCamera(testCameraId, updateReq));
        assertEquals(CameraErrorCode.ERR_STREAM_003, ex.getErrorCode());
    }

    @Test
    @DisplayName("F-04: Camera ONLINE + MediaMTX ready nhưng AI Worker chưa chạy -> tự động retry /api/v1/stream/start")
    void syncLiveOperationalStatuses_onlineCameraWithStoppedAiWorker_retriesAiWorkerStart() {
        org.springframework.test.util.ReflectionTestUtils.setField(cameraService, "aiServiceUrl", "http://localhost:8000");
        testCamera.setStatus(CameraStatus.ACTIVE);
        testCamera.setOperationalStatus(OperationalStatus.ONLINE);

        when(mediaMtxService.formatPathName("CAM-001")).thenReturn("cam-001");
        when(mediaMtxService.getLivePathStatuses()).thenReturn(Map.of("cam-001", true));
        when(mediaMtxService.getGatewayRtspUrl("CAM-001")).thenReturn("rtsp://mediamtx:8554/cam-001");
        when(cameraRepository.findActiveWithStreamConfigByStatus(CameraStatus.ACTIVE)).thenReturn(List.of(testCamera));
        when(cameraRepository.findByCameraCodeAndDeletedAtIsNull("CAM-001")).thenReturn(Optional.of(testCamera));
        when(restTemplate.getForObject("http://localhost:8000/api/v1/stream/status?camera_code=CAM-001", Map.class))
                .thenReturn(Map.of("is_running", false));

        cameraService.syncLiveOperationalStatuses();

        verify(restTemplate).postForObject(
                eq("http://localhost:8000/api/v1/stream/start"),
                argThat((Map<String, Object> body) -> "CAM-001".equals(body.get("camera_code"))),
                eq(Map.class)
        );
    }

    @Test
    @DisplayName("F-04: Cloud-Edge mode (Edge ONLINE) đọc trạng thái từ EdgeStatusService, không lật sai về OFFLINE khi MediaMTX local rỗng")
    void syncLiveOperationalStatuses_cloudEdgeOnline_usesEdgeHeartbeatWithoutFlippingOffline() {
        EdgeMqttControlService mockMqtt = mock(EdgeMqttControlService.class);
        EdgeStatusService mockEdgeStatus = mock(EdgeStatusService.class);
        org.springframework.test.util.ReflectionTestUtils.setField(cameraService, "edgeMqttControlService", mockMqtt);
        org.springframework.test.util.ReflectionTestUtils.setField(cameraService, "edgeStatusService", mockEdgeStatus);

        testCamera.setStatus(CameraStatus.ACTIVE);
        testCamera.setOperationalStatus(OperationalStatus.ONLINE);
        testCamera.setUpdatedAt(java.time.OffsetDateTime.now().minusMinutes(5));

        when(mockMqtt.isConnected()).thenReturn(true);
        when(mockEdgeStatus.hasActiveOnlineEdge()).thenReturn(true);
        when(mockEdgeStatus.getOnlineEdgeCameraStatuses()).thenReturn(Map.of("CAM-001", true));
        when(cameraRepository.findActiveWithStreamConfigByStatus(CameraStatus.ACTIVE)).thenReturn(List.of(testCamera));

        cameraService.syncLiveOperationalStatuses();

        assertEquals(OperationalStatus.ONLINE, testCamera.getOperationalStatus());
        verify(mediaMtxService, never()).getLivePathStatuses();
        verify(cameraRepository, never()).save(any());
    }

    @Test
    @DisplayName("F-04: Cloud-Edge mode đánh OFFLINE khi worker trên Edge ngừng chạy quá cửa sổ grace và MediaMTX không có luồng")
    void syncLiveOperationalStatuses_cloudEdgeWorkerStoppedPastGrace_marksOffline() {
        EdgeMqttControlService mockMqtt = mock(EdgeMqttControlService.class);
        EdgeStatusService mockEdgeStatus = mock(EdgeStatusService.class);
        org.springframework.test.util.ReflectionTestUtils.setField(cameraService, "edgeMqttControlService", mockMqtt);
        org.springframework.test.util.ReflectionTestUtils.setField(cameraService, "edgeStatusService", mockEdgeStatus);

        testCamera.setStatus(CameraStatus.ACTIVE);
        testCamera.setOperationalStatus(OperationalStatus.ONLINE);
        testCamera.setUpdatedAt(java.time.OffsetDateTime.now().minusMinutes(5));

        when(mockMqtt.isConnected()).thenReturn(true);
        when(mockEdgeStatus.hasActiveOnlineEdge()).thenReturn(true);
        when(mockEdgeStatus.getOnlineEdgeCameraStatuses()).thenReturn(Map.of("CAM-001", false));
        when(cameraRepository.findActiveWithStreamConfigByStatus(CameraStatus.ACTIVE)).thenReturn(List.of(testCamera));

        cameraService.syncLiveOperationalStatuses();

        assertEquals(OperationalStatus.OFFLINE, testCamera.getOperationalStatus());
        verify(cameraRepository).save(argThat(c -> c.getOperationalStatus() == OperationalStatus.OFFLINE));
    }

    @Test
    @DisplayName("Edge ONLINE nhưng AI worker dừng/chưa chạy trong khi MediaMTX vẫn ready=true -> giữ camera ONLINE cho livestream")
    void syncLiveOperationalStatuses_edgeWorkerStoppedButMediaMtxReady_keepsOnline() {
        EdgeMqttControlService mockMqtt = mock(EdgeMqttControlService.class);
        EdgeStatusService mockEdgeStatus = mock(EdgeStatusService.class);
        org.springframework.test.util.ReflectionTestUtils.setField(cameraService, "edgeMqttControlService", mockMqtt);
        org.springframework.test.util.ReflectionTestUtils.setField(cameraService, "edgeStatusService", mockEdgeStatus);

        testCamera.setStatus(CameraStatus.ACTIVE);
        testCamera.setOperationalStatus(OperationalStatus.ONLINE);
        testCamera.setUpdatedAt(java.time.OffsetDateTime.now().minusMinutes(5));

        when(mockMqtt.isConnected()).thenReturn(true);
        when(mockEdgeStatus.hasActiveOnlineEdge()).thenReturn(true);
        when(mockEdgeStatus.getOnlineEdgeCameraStatuses()).thenReturn(Collections.emptyMap());
        when(mediaMtxService.formatPathName("CAM-001")).thenReturn("cam-001");
        when(mediaMtxService.getLivePathStatuses()).thenReturn(Map.of("cam-001", true));
        when(cameraRepository.findActiveWithStreamConfigByStatus(CameraStatus.ACTIVE)).thenReturn(List.of(testCamera));

        cameraService.syncLiveOperationalStatuses();

        assertEquals(OperationalStatus.ONLINE, testCamera.getOperationalStatus());
        verify(cameraRepository, never()).save(any());
        verify(mockMqtt, never()).publishCameraStreamConfig(anyString(), anyString(), eq(false), any());
    }

    @Test
    @DisplayName("SyncLiveStatus: Khi MediaMTX mất tín hiệu tạm thời (ready=false), chuyển OFFLINE nhưng KHÔNG gửi MQTT retained enabled=false")
    void syncLiveOperationalStatuses_mediaMtxDropPastGrace_doesNotDisableMqttRetainedConfig() {
        EdgeMqttControlService mockMqtt = mock(EdgeMqttControlService.class);
        EdgeStatusService mockEdgeStatus = mock(EdgeStatusService.class);
        org.springframework.test.util.ReflectionTestUtils.setField(cameraService, "edgeMqttControlService", mockMqtt);
        org.springframework.test.util.ReflectionTestUtils.setField(cameraService, "edgeStatusService", mockEdgeStatus);

        testCamera.setStatus(CameraStatus.ACTIVE);
        testCamera.setOperationalStatus(OperationalStatus.ONLINE);
        testCamera.setUpdatedAt(java.time.OffsetDateTime.now().minusSeconds(60));

        when(mockMqtt.isConnected()).thenReturn(true);
        when(mockEdgeStatus.hasActiveOnlineEdge()).thenReturn(false);
        when(mediaMtxService.formatPathName("CAM-001")).thenReturn("cam-001");
        when(mediaMtxService.getLivePathStatuses()).thenReturn(Map.of("cam-001", false));
        when(cameraRepository.findActiveWithStreamConfigByStatus(CameraStatus.ACTIVE)).thenReturn(List.of(testCamera));

        cameraService.syncLiveOperationalStatuses();

        assertEquals(OperationalStatus.OFFLINE, testCamera.getOperationalStatus());
        verify(mockMqtt, never()).publishCameraStreamConfig(anyString(), anyString(), eq(false), any());
    }

    @Test
    @DisplayName("V168: job đồng bộ đổi operational_status nhưng KHÔNG đổi stream_desired_enabled (cả hai chiều)")
    void syncLiveOperationalStatuses_neverChangesStreamDesiredEnabled() {
        testCamera.setStatus(CameraStatus.ACTIVE);
        testCamera.setOperationalStatus(OperationalStatus.ONLINE);
        testCamera.setStreamDesiredEnabled(true);
        testCamera.setUpdatedAt(java.time.OffsetDateTime.now().minusSeconds(60));

        Camera userStopped = Camera.builder()
                .id(UUID.randomUUID())
                .cameraCode("CAM-002")
                .status(CameraStatus.ACTIVE)
                .operationalStatus(OperationalStatus.OFFLINE)
                .streamDesiredEnabled(false)
                .build();

        when(mediaMtxService.formatPathName("CAM-001")).thenReturn("cam-001");
        when(mediaMtxService.formatPathName("CAM-002")).thenReturn("cam-002");
        when(mediaMtxService.getLivePathStatuses()).thenReturn(Map.of("cam-001", false, "cam-002", true));
        when(cameraRepository.findActiveWithStreamConfigByStatus(CameraStatus.ACTIVE)).thenReturn(List.of(testCamera, userStopped));

        cameraService.syncLiveOperationalStatuses();

        assertEquals(OperationalStatus.OFFLINE, testCamera.getOperationalStatus());
        assertTrue(testCamera.isStreamDesiredEnabled());
        assertEquals(OperationalStatus.ONLINE, userStopped.getOperationalStatus());
        assertFalse(userStopped.isStreamDesiredEnabled());
    }

    @Test
    @DisplayName("V168: decommission camera -> stream_desired_enabled = false")
    void decommissionCamera_setsStreamDesiredEnabledFalse() {
        testCamera.setStreamDesiredEnabled(true);
        when(cameraRepository.findById(testCameraId)).thenReturn(Optional.of(testCamera));
        when(cameraRepository.save(any(Camera.class))).thenAnswer(invocation -> invocation.getArgument(0));

        cameraService.decommissionCamera(testCameraId);

        assertFalse(testCamera.isStreamDesiredEnabled());
        verify(cameraRepository).save(argThat(c -> !c.isStreamDesiredEnabled()));
    }

    @Test
    @DisplayName("V168: xoá camera -> stream_desired_enabled = false")
    void deleteCamera_setsStreamDesiredEnabledFalse() {
        testCamera.setStreamDesiredEnabled(true);
        when(cameraRepository.findById(testCameraId)).thenReturn(Optional.of(testCamera));

        cameraService.deleteCamera(testCameraId);

        assertFalse(testCamera.isStreamDesiredEnabled());
        verify(cameraRepository).save(argThat(c -> !c.isStreamDesiredEnabled()));
    }

    private void verifyNoWorkerDisable(EdgeMqttControlService mockMqtt) {
        verify(mockMqtt, never()).publishCameraStreamConfig(anyString(), nullable(String.class), eq(false), any());
        verify(mockMqtt, never()).publishCameraStreamConfig(anyString(), nullable(String.class), nullable(String.class), eq(false), any());
        verify(restTemplate, never()).postForObject(contains("/api/v1/stream/stop"), any(), eq(Map.class));
    }

    @Test
    @DisplayName("Cloud mode: không có edge ONLINE và không đọc được MediaMTX -> bỏ qua lượt đồng bộ, camera giữ ONLINE, không tắt worker")
    void syncLiveOperationalStatuses_cloudModeNoEdgeOnlineMediaMtxUnavailable_skipsSyncAndNeverDisables() {
        EdgeMqttControlService mockMqtt = mock(EdgeMqttControlService.class);
        EdgeStatusService mockEdgeStatus = mock(EdgeStatusService.class);
        org.springframework.test.util.ReflectionTestUtils.setField(cameraService, "edgeMqttControlService", mockMqtt);
        org.springframework.test.util.ReflectionTestUtils.setField(cameraService, "edgeStatusService", mockEdgeStatus);
        org.springframework.test.util.ReflectionTestUtils.setField(cameraService, "aiServiceUrl", "http://ai-service:8000");

        testCamera.setStatus(CameraStatus.ACTIVE);
        testCamera.setOperationalStatus(OperationalStatus.ONLINE);
        testCamera.setUpdatedAt(java.time.OffsetDateTime.now().minusMinutes(5));

        when(mockMqtt.isConnected()).thenReturn(true);
        when(mockEdgeStatus.hasActiveOnlineEdge()).thenReturn(false);
        when(mediaMtxService.isControlApiConfigured()).thenReturn(false);
        when(mediaMtxService.getLivePathStatuses()).thenReturn(null);
        lenient().when(cameraRepository.findActiveWithStreamConfigByStatus(CameraStatus.ACTIVE)).thenReturn(List.of(testCamera));

        cameraService.syncLiveOperationalStatuses();

        assertEquals(OperationalStatus.ONLINE, testCamera.getOperationalStatus());
        verify(cameraRepository, never()).save(any());
        verifyNoWorkerDisable(mockMqtt);
    }

    @Test
    @DisplayName("Local: MEDIAMTX_API_URL có cấu hình nhưng gateway không phản hồi -> camera ONLINE sang OFFLINE + recordStatus, KHÔNG tắt worker, KHÔNG đổi stream_desired_enabled")
    void syncLiveOperationalStatuses_gatewayConfiguredButUnreachable_marksOfflineWithoutDisablingWorker() {
        EdgeMqttControlService mockMqtt = mock(EdgeMqttControlService.class);
        EdgeStatusService mockEdgeStatus = mock(EdgeStatusService.class);
        CameraHealthAlertService mockAlert = mock(CameraHealthAlertService.class);
        org.springframework.test.util.ReflectionTestUtils.setField(cameraService, "edgeMqttControlService", mockMqtt);
        org.springframework.test.util.ReflectionTestUtils.setField(cameraService, "edgeStatusService", mockEdgeStatus);
        org.springframework.test.util.ReflectionTestUtils.setField(cameraService, "cameraHealthAlertService", mockAlert);
        org.springframework.test.util.ReflectionTestUtils.setField(cameraService, "aiServiceUrl", "http://ai-service:8000");

        testCamera.setStatus(CameraStatus.ACTIVE);
        testCamera.setOperationalStatus(OperationalStatus.ONLINE);
        testCamera.setStreamDesiredEnabled(true);
        testCamera.setUpdatedAt(java.time.OffsetDateTime.now().minusMinutes(5));

        when(mockMqtt.isConnected()).thenReturn(true);
        when(mockEdgeStatus.hasActiveOnlineEdge()).thenReturn(false);
        when(mediaMtxService.isControlApiConfigured()).thenReturn(true);
        when(mediaMtxService.getLivePathStatuses()).thenReturn(null);
        when(cameraRepository.findActiveWithStreamConfigByStatus(CameraStatus.ACTIVE)).thenReturn(List.of(testCamera));

        cameraService.syncLiveOperationalStatuses();

        assertEquals(OperationalStatus.OFFLINE, testCamera.getOperationalStatus());
        assertTrue(testCamera.isStreamDesiredEnabled());
        verify(cameraRepository).save(argThat(c -> c.getOperationalStatus() == OperationalStatus.OFFLINE
                && c.isStreamDesiredEnabled()));
        verify(mockAlert).recordStatus(eq(testCamera), eq(OperationalStatus.ONLINE), eq(OperationalStatus.OFFLINE), any());
        verifyNoWorkerDisable(mockMqtt);
        verify(restTemplate, never()).postForObject(anyString(), any(), eq(Map.class));
    }

    @Test
    @DisplayName("Job đồng bộ (nhánh MediaMTX): camera chuyển OFFLINE nhưng KHÔNG gọi stream/stop tắt AI worker")
    void syncLiveOperationalStatuses_mediaMtxNotReadyPastGrace_marksOfflineWithoutStoppingWorker() {
        EdgeMqttControlService mockMqtt = mock(EdgeMqttControlService.class);
        EdgeStatusService mockEdgeStatus = mock(EdgeStatusService.class);
        org.springframework.test.util.ReflectionTestUtils.setField(cameraService, "edgeMqttControlService", mockMqtt);
        org.springframework.test.util.ReflectionTestUtils.setField(cameraService, "edgeStatusService", mockEdgeStatus);
        org.springframework.test.util.ReflectionTestUtils.setField(cameraService, "aiServiceUrl", "http://ai-service:8000");

        testCamera.setStatus(CameraStatus.ACTIVE);
        testCamera.setOperationalStatus(OperationalStatus.ONLINE);
        testCamera.setUpdatedAt(java.time.OffsetDateTime.now().minusSeconds(60));

        when(mockMqtt.isConnected()).thenReturn(true);
        when(mockEdgeStatus.hasActiveOnlineEdge()).thenReturn(false);
        when(mediaMtxService.formatPathName("CAM-001")).thenReturn("cam-001");
        when(mediaMtxService.getLivePathStatuses()).thenReturn(Map.of("cam-001", false));
        when(cameraRepository.findActiveWithStreamConfigByStatus(CameraStatus.ACTIVE)).thenReturn(List.of(testCamera));

        cameraService.syncLiveOperationalStatuses();

        assertEquals(OperationalStatus.OFFLINE, testCamera.getOperationalStatus());
        verifyNoWorkerDisable(mockMqtt);
    }

    @Test
    @DisplayName("Cloud-Edge: heartbeat báo connected=false lần đầu -> giữ ONLINE; liên tục >= CAMERA_OFFLINE_CONFIRM_SECONDS -> OFFLINE; không tắt worker")
    void syncLiveOperationalStatuses_edgeReportsDisconnected_offlineOnlyAfterConfirmWindow() {
        EdgeMqttControlService mockMqtt = mock(EdgeMqttControlService.class);
        EdgeStatusService mockEdgeStatus = mock(EdgeStatusService.class);
        org.springframework.test.util.ReflectionTestUtils.setField(cameraService, "edgeMqttControlService", mockMqtt);
        org.springframework.test.util.ReflectionTestUtils.setField(cameraService, "edgeStatusService", mockEdgeStatus);
        org.springframework.test.util.ReflectionTestUtils.setField(cameraService, "aiServiceUrl", "http://ai-service:8000");

        testCamera.setStatus(CameraStatus.ACTIVE);
        testCamera.setOperationalStatus(OperationalStatus.ONLINE);
        testCamera.setUpdatedAt(java.time.OffsetDateTime.now().minusMinutes(5));

        when(mockMqtt.isConnected()).thenReturn(true);
        when(mockEdgeStatus.hasActiveOnlineEdge()).thenReturn(true);
        when(mockEdgeStatus.getOnlineEdgeCameraStatuses()).thenReturn(Map.of("CAM-001", false));
        when(mediaMtxService.getLivePathStatuses()).thenReturn(null);
        when(cameraRepository.findActiveWithStreamConfigByStatus(CameraStatus.ACTIVE)).thenReturn(List.of(testCamera));
        lenient().when(systemConfigService.getIntWithinBounds(com.fa26se040.icss.enums.ConfigKey.CAMERA_OFFLINE_CONFIRM_SECONDS))
                .thenReturn(20);

        // Nhịp 1: lần đầu edge báo mất kết nối -> chưa đủ 20s, vẫn ONLINE
        cameraService.syncLiveOperationalStatuses();
        assertEquals(OperationalStatus.ONLINE, testCamera.getOperationalStatus());
        verify(cameraRepository, never()).save(any());

        // Giả lập mất kết nối đã kéo dài 25s (>= 20s): dời mốc bắt đầu mất kết nối về quá khứ
        @SuppressWarnings("unchecked")
        Map<String, java.time.OffsetDateTime> disconnectedSince = (Map<String, java.time.OffsetDateTime>)
                org.springframework.test.util.ReflectionTestUtils.getField(cameraService, "edgeDisconnectedSince");
        assertNotNull(disconnectedSince);
        disconnectedSince.put("CAM-001", java.time.OffsetDateTime.now().minusSeconds(25));

        // Nhịp 2: quá N giây -> OFFLINE
        cameraService.syncLiveOperationalStatuses();
        assertEquals(OperationalStatus.OFFLINE, testCamera.getOperationalStatus());
        verify(cameraRepository).save(argThat(c -> c.getOperationalStatus() == OperationalStatus.OFFLINE));
        verifyNoWorkerDisable(mockMqtt);
    }

    @Test
    @DisplayName("F-08: upsertStreamConfig ném ERR_STREAM_005 (409) khi (host, port, mainStreamPath) đã bị camera ACTIVE khác sử dụng")
    void upsertStreamConfig_duplicateRtspEndpoint_throwsErrStream005() {
        testCamera.setStatus(CameraStatus.ACTIVE);
        testCamera.setOperationalStatus(OperationalStatus.OFFLINE);
        when(cameraRepository.findById(testCameraId)).thenReturn(Optional.of(testCamera));
        when(cameraStreamConfigurationRepository.existsActiveRtspConflict(
                testCameraId,
                "192.168.1.8",
                554,
                "/stream",
                CameraStatus.DECOMMISSIONED
        )).thenReturn(true);

        CameraStreamConfigRequest req = CameraStreamConfigRequest.builder()
                .host(" 192.168.1.8 ")
                .port(554)
                .mainStreamPath("stream")
                .build();

        CameraException ex = assertThrows(CameraException.class, () -> cameraService.upsertStreamConfig(testCameraId, req));
        assertEquals(CameraErrorCode.ERR_STREAM_005, ex.getErrorCode());
        verify(cameraStreamConfigurationRepository, never()).save(any());
    }

    @Test
    @DisplayName("Phase 2: CreateCamera CORRIDOR không cần areaId, lưu mapBuilding & mapFloorOrder")
    void createCamera_corridorType_succeedsWithoutAreaId() {
        when(cameraRepository.findAllCamCodes()).thenReturn(List.of("CAM-0001", "CAM-0002"));
        when(cameraRepository.save(any(Camera.class))).thenAnswer(inv -> {
            Camera c = inv.getArgument(0);
            c.setId(UUID.randomUUID());
            return c;
        });

        CreateCameraRequest req = CreateCameraRequest.builder()
                .name("Hành lang Cánh Đông")
                .cameraType(CameraType.CORRIDOR)
                .areaId(null)
                .mapBuilding("Tòa Alpha")
                .mapFloorOrder(1)
                .mapLongitude(106.8099)
                .mapLatitude(10.8414)
                .build();

        CameraDetailResponse res = cameraService.createCamera(req);
        assertEquals(CameraType.CORRIDOR, res.getCameraType());
        assertNull(res.getAssignedArea());
        assertEquals("Tòa Alpha", res.getMapBuilding());
        assertEquals(1, res.getMapFloorOrder());
        assertEquals(106.8099, res.getMapLongitude());
        assertEquals(10.8414, res.getMapLatitude());
    }

    @Test
    @DisplayName("Phase 2: CreateCamera RESTRICTED_AREA với khu vực PUBLIC ném ERR_CAM_005")
    void createCamera_restrictedTypeOnPublicArea_throwsErrCam005() {
        UUID areaId = UUID.randomUUID();
        when(areaRepository.findByIdAndDeletedAtIsNull(areaId))
                .thenReturn(Optional.of(Area.builder().id(areaId).areaLevel(AreaLevel.PUBLIC).isActive(true).build()));

        CreateCameraRequest req = CreateCameraRequest.builder()
                .name("Cam Phòng Hạn Chế")
                .cameraType(CameraType.RESTRICTED_AREA)
                .areaId(areaId)
                .build();

        CameraException ex = assertThrows(CameraException.class, () -> cameraService.createCamera(req));
        assertEquals(CameraErrorCode.ERR_CAM_005, ex.getErrorCode());
    }

    @Test
    @DisplayName("Edit Camera: Đổi khu vực nhưng không truyền tọa độ ghim mới phải ném ERR_CAM_007")
    void updateCamera_changeAreaWithoutNewCoordinates_throwsErrCam007() {
        UUID oldAreaId = UUID.randomUUID();
        UUID newAreaId = UUID.randomUUID();
        Area oldArea = Area.builder()
                .id(oldAreaId)
                .name("Phòng A")
                .areaLevel(AreaLevel.CONFIDENTIAL)
                .building("Tòa Epsilon")
                .floor("Tầng 1")
                .isActive(true)
                .build();
        Area newArea = Area.builder()
                .id(newAreaId)
                .name("Phòng B")
                .areaLevel(AreaLevel.CONFIDENTIAL)
                .building("Tòa Epsilon")
                .floor("Tầng 2")
                .isActive(true)
                .build();
        Camera existing = Camera.builder()
                .id(testCameraId)
                .name("Cam cũ")
                .cameraCode("CAM-001")
                .status(CameraStatus.ACTIVE)
                .cameraType(CameraType.RESTRICTED_AREA)
                .area(oldArea)
                .mapLongitude(106.8091)
                .mapLatitude(10.8411)
                .mapBuilding("Tòa Epsilon")
                .mapFloorOrder(1)
                .build();

        when(cameraRepository.findById(testCameraId)).thenReturn(Optional.of(existing));
        when(areaRepository.findByIdAndDeletedAtIsNull(newAreaId)).thenReturn(Optional.of(newArea));

        com.fa26se040.icss.dto.camera.UpdateCameraRequest req =
                com.fa26se040.icss.dto.camera.UpdateCameraRequest.builder()
                        .name("Cam mới")
                        .cameraType(CameraType.RESTRICTED_AREA)
                        .areaId(newAreaId)
                        .build();

        CameraException ex = assertThrows(CameraException.class, () -> cameraService.updateCamera(testCameraId, req));
        assertEquals(CameraErrorCode.ERR_CAM_007, ex.getErrorCode());
    }

    @Test
    @DisplayName("Edit Camera: Đổi khu vực kèm tọa độ ghim mới cập nhật thành công cả Area và vị trí ghim")
    void updateCamera_changeAreaWithNewCoordinates_updatesAreaAndPin() {
        UUID oldAreaId = UUID.randomUUID();
        UUID newAreaId = UUID.randomUUID();
        Area oldArea = Area.builder()
                .id(oldAreaId)
                .name("Phòng A")
                .areaLevel(AreaLevel.CONFIDENTIAL)
                .building("Tòa Epsilon")
                .floor("Tầng 1")
                .isActive(true)
                .build();
        Area newArea = Area.builder()
                .id(newAreaId)
                .name("Phòng B")
                .areaLevel(AreaLevel.CONFIDENTIAL)
                .building("Tòa Epsilon")
                .floor("Tầng 2")
                .isActive(true)
                .build();
        Camera existing = Camera.builder()
                .id(testCameraId)
                .name("Cam cũ")
                .cameraCode("CAM-001")
                .status(CameraStatus.ACTIVE)
                .cameraType(CameraType.RESTRICTED_AREA)
                .area(oldArea)
                .mapLongitude(106.8091)
                .mapLatitude(10.8411)
                .mapBuilding("Tòa Epsilon")
                .mapFloorOrder(1)
                .build();

        when(cameraRepository.findById(testCameraId)).thenReturn(Optional.of(existing));
        when(areaRepository.findByIdAndDeletedAtIsNull(newAreaId)).thenReturn(Optional.of(newArea));
        when(cameraRepository.save(any(Camera.class))).thenAnswer(inv -> inv.getArgument(0));

        com.fa26se040.icss.dto.camera.UpdateCameraRequest req =
                com.fa26se040.icss.dto.camera.UpdateCameraRequest.builder()
                        .name("Cam mới")
                        .cameraType(CameraType.RESTRICTED_AREA)
                        .areaId(newAreaId)
                        .mapLongitude(106.8099)
                        .mapLatitude(10.8419)
                        .mapBuilding("Tòa Epsilon")
                        .mapFloorOrder(2)
                        .build();

        CameraDetailResponse res = cameraService.updateCamera(testCameraId, req);
        assertEquals(newAreaId, res.getAssignedArea().id());
        assertEquals(106.8099, res.getMapLongitude());
        assertEquals(10.8419, res.getMapLatitude());
        assertEquals("Tòa Epsilon", res.getMapBuilding());
        assertEquals(2, res.getMapFloorOrder());
        verify(aiFaceCacheRefreshNotifier).notifyAfterCommit();
    }

    @Test
    @DisplayName("Edit Camera: Đổi từ RESTRICTED_AREA sang CORRIDOR phải kích hoạt làm mới cache AI ngay sau commit")
    void updateCamera_changeTypeToCorridor_notifiesAiCacheRefresh() {
        Area oldArea = Area.builder()
                .id(UUID.randomUUID())
                .name("KT Điện")
                .areaLevel(AreaLevel.CONFIDENTIAL)
                .building("Tòa Alpha")
                .floor("Tầng 1")
                .isActive(true)
                .build();
        Camera existing = Camera.builder()
                .id(testCameraId)
                .name("Hành lang cam góc")
                .cameraCode("CAM-006")
                .status(CameraStatus.ACTIVE)
                .cameraType(CameraType.RESTRICTED_AREA)
                .area(oldArea)
                .mapLongitude(106.8091)
                .mapLatitude(10.8411)
                .mapBuilding("Tòa Alpha")
                .mapFloorOrder(1)
                .build();

        when(cameraRepository.findById(testCameraId)).thenReturn(Optional.of(existing));
        when(cameraRepository.save(any(Camera.class))).thenAnswer(inv -> inv.getArgument(0));

        com.fa26se040.icss.dto.camera.UpdateCameraRequest req =
                com.fa26se040.icss.dto.camera.UpdateCameraRequest.builder()
                        .name("Hành lang cam góc")
                        .cameraType(CameraType.CORRIDOR)
                        .mapLongitude(106.8095)
                        .mapLatitude(10.8415)
                        .mapBuilding("Tòa Alpha")
                        .mapFloorOrder(1)
                        .build();

        CameraDetailResponse res = cameraService.updateCamera(testCameraId, req);
        assertEquals(CameraType.CORRIDOR, res.getCameraType());
        assertNull(res.getAssignedArea());
        verify(aiFaceCacheRefreshNotifier).notifyAfterCommit();
    }

    @Test
    @DisplayName("CreateCamera without name falls back to cameraCode for room camera")
    void createCamera_withoutName_roomFallsBackToCameraCode() {
        UUID areaId = UUID.randomUUID();
        when(cameraRepository.findAllCamCodes()).thenReturn(List.of("CAM-0001"));
        when(areaRepository.findByIdAndDeletedAtIsNull(areaId))
                .thenReturn(Optional.of(Area.builder()
                        .id(areaId)
                        .name("KT Điện")
                        .areaLevel(AreaLevel.HIGHLY_CONFIDENTIAL)
                        .building("Tòa Epsilon")
                        .floor("Tầng 1")
                        .isActive(true)
                        .build()));
        when(cameraRepository.save(any(Camera.class))).thenAnswer(inv -> {
            Camera c = inv.getArgument(0);
            c.setId(UUID.randomUUID());
            return c;
        });

        CreateCameraRequest req = CreateCameraRequest.builder()
                .cameraType(CameraType.RESTRICTED_AREA)
                .areaId(areaId)
                .build();

        CameraDetailResponse res = cameraService.createCamera(req);
        assertEquals("CAM-0002", res.getCameraCode());
        assertEquals("CAM-0002", res.getName());
    }

    @Test
    @DisplayName("CreateCamera CORRIDOR without name falls back to corridor location label")
    void createCamera_corridorWithoutName_fallsBackToLocationLabel() {
        when(cameraRepository.findAllCamCodes()).thenReturn(List.of("CAM-0001", "CAM-0002"));
        when(cameraRepository.save(any(Camera.class))).thenAnswer(inv -> {
            Camera c = inv.getArgument(0);
            c.setId(UUID.randomUUID());
            return c;
        });

        CreateCameraRequest req = CreateCameraRequest.builder()
                .cameraType(CameraType.CORRIDOR)
                .mapBuilding("Tòa Epsilon")
                .mapFloorOrder(2)
                .build();

        CameraDetailResponse res = cameraService.createCamera(req);
        assertEquals("CAM-0003", res.getCameraCode());
        assertEquals("Hành lang · Tòa Epsilon · Tầng 2", res.getName());
    }
}
