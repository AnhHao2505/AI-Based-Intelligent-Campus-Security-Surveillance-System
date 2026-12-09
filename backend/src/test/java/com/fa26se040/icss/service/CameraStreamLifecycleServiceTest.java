package com.fa26se040.icss.service;

import com.fa26se040.icss.dto.camera.CameraStreamLifecycleResponse;
import com.fa26se040.icss.entity.Camera;
import com.fa26se040.icss.entity.CameraStreamConfiguration;
import com.fa26se040.icss.enums.CameraStatus;
import com.fa26se040.icss.enums.OperationalStatus;
import com.fa26se040.icss.exception.CameraErrorCode;
import com.fa26se040.icss.exception.CameraException;
import com.fa26se040.icss.repository.CameraRepository;
import com.fa26se040.icss.repository.CameraStreamConfigurationRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.test.util.ReflectionTestUtils;
import com.fa26se040.icss.config.AiServiceRestTemplate;

import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class CameraStreamLifecycleServiceTest {

    @Mock
    private CameraRepository cameraRepository;

    @Mock
    private CameraStreamConfigurationRepository streamConfigRepo;

    @Mock
    private CameraService cameraService;

    @Mock
    private MediaMtxService mediaMtxService;

    @Mock
    private AiServiceRestTemplate restTemplate;

    @Mock
    private EdgeMqttControlService edgeMqttControlService;

    @Mock
    private EdgeStatusService edgeStatusService;

    @Mock
    private AuditService auditService;

    @InjectMocks
    private CameraStreamLifecycleService cameraStreamLifecycleService;

    private UUID cameraId;
    private Camera camera;
    private CameraStreamConfiguration streamConfig;

    @BeforeEach
    void setUp() {
        cameraId = UUID.randomUUID();
        camera = Camera.builder()
                .id(cameraId)
                .cameraCode("CAM-001")
                .name("Camera Cổng Chính")
                .status(CameraStatus.ACTIVE)
                .operationalStatus(OperationalStatus.OFFLINE)
                .build();

        streamConfig = CameraStreamConfiguration.builder()
                .camera(camera)
                .host("192.168.1.50")
                .port(554)
                .mainStreamPath("/stream1")
                .build();

        ReflectionTestUtils.setField(cameraStreamLifecycleService, "aiServiceUrl", "http://ai-service:8000");
        ReflectionTestUtils.setField(cameraStreamLifecycleService, "edgeMqttControlService", edgeMqttControlService);
        ReflectionTestUtils.setField(cameraStreamLifecycleService, "edgeStatusService", edgeStatusService);
        ReflectionTestUtils.setField(cameraStreamLifecycleService, "restTemplate", restTemplate);
    }

    @Test
    @DisplayName("Phân tầng 1 (Valid Transition): startStream kích hoạt MediaMTX, AI Worker, chuyển ONLINE")
    void startStream_Success_ShouldSyncMediaMtxStartAiSetOnlineAndLog() {
        when(cameraRepository.findById(cameraId)).thenReturn(Optional.of(camera));
        when(streamConfigRepo.findByCameraId(cameraId)).thenReturn(Optional.of(streamConfig));
        when(cameraService.buildRtspUrl(streamConfig)).thenReturn("rtsp://192.168.1.50:554/stream1");
        when(mediaMtxService.awaitPathReady("CAM-001", 3000L)).thenReturn(MediaMtxService.PathReadinessState.READY);
        when(mediaMtxService.getGatewayRtspUrl("CAM-001")).thenReturn("rtsp://mediamtx:8554/cam-001");

        CameraStreamLifecycleResponse response = cameraStreamLifecycleService.startStream(cameraId);

        assertNotNull(response);
        assertTrue(response.isSuccess());
        assertTrue(response.isAiWorkerRunning());
        assertTrue(response.isAiWorkerRunning());
        assertEquals(OperationalStatus.ONLINE, response.getOperationalStatus());
        assertEquals("CAM-001", response.getCameraCode());

        // Kiểm tra side-effects
        verify(mediaMtxService).syncCameraPathStrict("CAM-001", "rtsp://192.168.1.50:554/stream1");
        verify(restTemplate).postForObject(eq("http://ai-service:8000/api/v1/stream/start"), any(Map.class), eq(Map.class));
        verify(cameraRepository).save(argThat(c -> c.getOperationalStatus() == OperationalStatus.ONLINE));
    }

    @Test
    @DisplayName("Dual-Stream: startStream đồng bộ Sub Stream cho UI (CAM-001) và Main Stream cho AI Worker (CAM-001_main)")
    void startStream_DualStream_ShouldSyncBothStreamsAndRouteMainToAi() {
        CameraStreamConfiguration dualConfig = CameraStreamConfiguration.builder()
                .camera(camera)
                .host("192.168.1.50")
                .port(554)
                .mainStreamPath("/cam/realmonitor?channel=1&subtype=0")
                .subStreamPath("/cam/realmonitor?channel=1&subtype=1")
                .build();

        when(cameraRepository.findById(cameraId)).thenReturn(Optional.of(camera));
        when(streamConfigRepo.findByCameraId(cameraId)).thenReturn(Optional.of(dualConfig));
        when(cameraService.buildRtspUrl(dualConfig)).thenReturn("rtsp://192.168.1.50:554/cam/realmonitor?channel=1&subtype=0");
        when(cameraService.buildSubRtspUrl(dualConfig)).thenReturn("rtsp://192.168.1.50:554/cam/realmonitor?channel=1&subtype=1");
        when(mediaMtxService.awaitPathReady("CAM-001", 3000L)).thenReturn(MediaMtxService.PathReadinessState.READY);
        when(mediaMtxService.getGatewayRtspUrl("CAM-001_main")).thenReturn("rtsp://mediamtx:8554/cam-001_main");

        CameraStreamLifecycleResponse response = cameraStreamLifecycleService.startStream(cameraId);

        assertNotNull(response);
        assertTrue(response.isSuccess());
        assertTrue(response.isAiWorkerRunning());

        // Kiểm tra đồng bộ 2 luồng: Luồng phụ gán vào CAM-001 cho WHEP UI, Luồng chính gán vào CAM-001_main
        verify(mediaMtxService).syncCameraPathStrict("CAM-001", "rtsp://192.168.1.50:554/cam/realmonitor?channel=1&subtype=1");
        verify(mediaMtxService).syncCameraPathStrict("CAM-001_main", "rtsp://192.168.1.50:554/cam/realmonitor?channel=1&subtype=0");

        // Kiểm tra AI Worker nhận luồng Main Stream
        ArgumentCaptor<Map> bodyCaptor = ArgumentCaptor.forClass(Map.class);
        verify(restTemplate).postForObject(eq("http://ai-service:8000/api/v1/stream/start"), bodyCaptor.capture(), eq(Map.class));
        assertEquals("rtsp://mediamtx:8554/cam-001_main", bodyCaptor.getValue().get("rtsp_url"));
        assertEquals("CAM-001", bodyCaptor.getValue().get("camera_code"));
    }

    @Test
    @DisplayName("Dual-Stream: Khi kết nối MQTT Edge, publish dual-stream config gồm sub stream và main stream qua MQTT")
    void startStream_DualStream_WhenMqttConnected_ShouldPublishDualStreamConfigViaMqtt() {
        CameraStreamConfiguration dualConfig = CameraStreamConfiguration.builder()
                .camera(camera)
                .host("192.168.1.50")
                .port(554)
                .mainStreamPath("/cam/realmonitor?channel=1&subtype=0")
                .subStreamPath("/cam/realmonitor?channel=1&subtype=1")
                .build();

        when(cameraRepository.findById(cameraId)).thenReturn(Optional.of(camera));
        when(streamConfigRepo.findByCameraId(cameraId)).thenReturn(Optional.of(dualConfig));
        when(cameraService.buildRtspUrl(dualConfig)).thenReturn("rtsp://192.168.1.50:554/cam/realmonitor?channel=1&subtype=0");
        when(cameraService.buildSubRtspUrl(dualConfig)).thenReturn("rtsp://192.168.1.50:554/cam/realmonitor?channel=1&subtype=1");
        when(edgeMqttControlService.isConnected()).thenReturn(true);
        when(edgeStatusService.hasActiveOnlineEdge()).thenReturn(true);

        CameraStreamLifecycleResponse response = cameraStreamLifecycleService.startStream(cameraId);

        assertNotNull(response);
        assertTrue(response.isSuccess());
        assertTrue(response.isAiWorkerRunning());

        verify(edgeMqttControlService).publishCameraStreamConfig(
                eq("CAM-001"),
                eq("rtsp://192.168.1.50:554/cam/realmonitor?channel=1&subtype=1"),
                eq("rtsp://192.168.1.50:554/cam/realmonitor?channel=1&subtype=0"),
                eq(true),
                any()
        );
        // Không gọi mediaMtxService vì đã handled qua MQTT với Edge ONLINE
        verify(mediaMtxService, never()).syncCameraPath(anyString(), anyString());
    }

    @Test
    @DisplayName("Smart Fallback: Khi Broker MQTT bật nhưng Edge OFFLINE, vẫn publish retained config và chạy MediaMTX + AI REST fallback")
    void startStream_WhenMqttConnectedButEdgeOffline_ShouldPublishMqttAndFallbackToMediaMtx() {
        when(cameraRepository.findById(cameraId)).thenReturn(Optional.of(camera));
        when(streamConfigRepo.findByCameraId(cameraId)).thenReturn(Optional.of(streamConfig));
        when(cameraService.buildRtspUrl(streamConfig)).thenReturn("rtsp://192.168.1.50:554/stream1");
        when(edgeMqttControlService.isConnected()).thenReturn(true);
        when(edgeStatusService.hasActiveOnlineEdge()).thenReturn(false);
        when(mediaMtxService.awaitPathReady("CAM-001", 3000L)).thenReturn(MediaMtxService.PathReadinessState.READY);
        when(mediaMtxService.getGatewayRtspUrl("CAM-001")).thenReturn("rtsp://mediamtx:8554/cam-001");

        CameraStreamLifecycleResponse response = cameraStreamLifecycleService.startStream(cameraId);

        assertTrue(response.isSuccess());
        verify(edgeMqttControlService).publishCameraStreamConfig(eq("CAM-001"), eq("rtsp://192.168.1.50:554/stream1"), eq(true), any());
        verify(mediaMtxService).syncCameraPathStrict("CAM-001", "rtsp://192.168.1.50:554/stream1");
        verify(restTemplate).postForObject(eq("http://ai-service:8000/api/v1/stream/start"), any(Map.class), eq(Map.class));
    }

    @Test
    @DisplayName("Phân tầng 1 (Valid Transition): stopStream xóa MediaMTX path, dừng AI Worker, chuyển OFFLINE")
    void stopStream_Success_ShouldDeleteMediaMtxStopAiSetOfflineAndLog() {
        camera.setOperationalStatus(OperationalStatus.ONLINE);
        when(cameraRepository.findById(cameraId)).thenReturn(Optional.of(camera));

        CameraStreamLifecycleResponse response = cameraStreamLifecycleService.stopStream(cameraId);

        assertNotNull(response);
        assertTrue(response.isSuccess());
        assertFalse(response.isAiWorkerRunning());
        assertEquals(OperationalStatus.OFFLINE, response.getOperationalStatus());

        verify(mediaMtxService).deleteCameraPath("CAM-001");
        verify(restTemplate).postForObject(contains("/api/v1/stream/stop?camera_code=CAM-001"), isNull(), eq(Map.class));
        verify(cameraRepository).save(argThat(c -> c.getOperationalStatus() == OperationalStatus.OFFLINE));
        verify(auditService).record(
                eq(com.fa26se040.icss.enums.AuditTargetType.CAMERA),
                eq(com.fa26se040.icss.enums.AuditAction.STOP_STREAM),
                eq(cameraId.toString()),
                eq(camera.getArea()),
                isNull(),
                argThat(snap -> snap instanceof com.fa26se040.icss.dto.accesscontrol.snapshot.CameraAuditSnapshot s
                        && s.operationalStatus() == OperationalStatus.ONLINE),
                argThat(snap -> snap instanceof com.fa26se040.icss.dto.accesscontrol.snapshot.CameraAuditSnapshot s
                        && s.operationalStatus() == OperationalStatus.OFFLINE),
                contains("Ngắt kết nối stream"),
                nullable(com.fa26se040.icss.dto.audit.AuditActor.class)
        );
    }

    @Test
    @DisplayName("V168: startStream thất bại (Edge ONLINE, MediaMTX không có luồng, rollback MQTT) -> stream_desired_enabled = false")
    void startStream_EdgeOnlineRollback_SetsStreamDesiredEnabledFalse() {
        camera.setStreamDesiredEnabled(true);
        when(cameraRepository.findById(cameraId)).thenReturn(Optional.of(camera));
        when(streamConfigRepo.findByCameraId(cameraId)).thenReturn(Optional.of(streamConfig));
        when(cameraService.buildRtspUrl(streamConfig)).thenReturn("rtsp://192.168.1.50:554/stream1");
        when(edgeMqttControlService.isConnected()).thenReturn(true);
        when(edgeStatusService.hasActiveOnlineEdge()).thenReturn(true);
        when(mediaMtxService.awaitPathReady("CAM-001", 3000L)).thenReturn(MediaMtxService.PathReadinessState.NOT_READY);

        CameraStreamLifecycleResponse response = cameraStreamLifecycleService.startStream(cameraId);

        assertFalse(response.isSuccess());
        assertFalse(camera.isStreamDesiredEnabled());
        verify(cameraRepository).save(argThat(c -> !c.isStreamDesiredEnabled()));
        verify(edgeMqttControlService).publishCameraStreamConfig(eq("CAM-001"), eq(""), eq(false), any());
    }

    @Test
    @DisplayName("V168: startStream thất bại (không có Edge, MediaMTX chưa sẵn sàng) -> stream_desired_enabled = false")
    void startStream_LocalNotReady_SetsStreamDesiredEnabledFalse() {
        camera.setStreamDesiredEnabled(true);
        when(cameraRepository.findById(cameraId)).thenReturn(Optional.of(camera));
        when(streamConfigRepo.findByCameraId(cameraId)).thenReturn(Optional.of(streamConfig));
        when(cameraService.buildRtspUrl(streamConfig)).thenReturn("rtsp://192.168.1.50:554/stream1");
        when(edgeMqttControlService.isConnected()).thenReturn(false);
        when(mediaMtxService.awaitPathReady("CAM-001", 3000L)).thenReturn(MediaMtxService.PathReadinessState.UNAVAILABLE);

        CameraStreamLifecycleResponse response = cameraStreamLifecycleService.startStream(cameraId);

        assertFalse(response.isSuccess());
        assertFalse(camera.isStreamDesiredEnabled());
        verify(cameraRepository).save(argThat(c -> !c.isStreamDesiredEnabled()));
    }

    @Test
    @DisplayName("V168: autoSync chế độ local chỉ gọi REST stream/start cho camera có stream_desired_enabled = true")
    void autoSync_Local_CallsRestStartOnlyForDesiredCameras() {
        camera.setOperationalStatus(OperationalStatus.OFFLINE);
        camera.setStreamDesiredEnabled(true);

        Camera notDesired = Camera.builder()
                .id(UUID.randomUUID())
                .cameraCode("CAM-002")
                .status(CameraStatus.ACTIVE)
                .operationalStatus(OperationalStatus.ONLINE)
                .streamDesiredEnabled(false)
                .build();
        CameraStreamConfiguration notDesiredCfg = CameraStreamConfiguration.builder()
                .camera(notDesired).host("192.168.1.51").port(554).mainStreamPath("/stream1").build();

        when(streamConfigRepo.findAll()).thenReturn(java.util.List.of(streamConfig, notDesiredCfg));
        when(cameraService.buildRtspUrl(streamConfig)).thenReturn("rtsp://192.168.1.50:554/stream1");
        when(cameraService.buildRtspUrl(notDesiredCfg)).thenReturn("rtsp://192.168.1.51:554/stream1");
        when(edgeMqttControlService.isConnected()).thenReturn(false);

        cameraStreamLifecycleService.autoSyncActiveCamerasOnStartup();

        verify(restTemplate).postForObject(
                eq("http://ai-service:8000/api/v1/stream/start"),
                argThat((Map<String, Object> body) -> "CAM-001".equals(body.get("camera_code"))),
                eq(Map.class));
        verify(restTemplate, never()).postForObject(
                anyString(),
                argThat((Map<String, Object> body) -> body != null && "CAM-002".equals(body.get("camera_code"))),
                eq(Map.class));
    }

    @Test
    @DisplayName("V168: republish đọc cờ tại thời điểm chạy - camera vừa stopStream (cờ false) không bị publish enabled=true")
    void republishDesiredStreamConfigs_AfterStopStream_DoesNotReEnable() {
        camera.setOperationalStatus(OperationalStatus.ONLINE);
        camera.setStreamDesiredEnabled(true);
        camera.setStreamConfiguration(streamConfig);
        when(cameraRepository.findById(cameraId)).thenReturn(Optional.of(camera));
        when(edgeMqttControlService.isConnected()).thenReturn(true);
        when(edgeStatusService.hasActiveOnlineEdge()).thenReturn(true);
        when(cameraRepository.findActiveWithStreamConfigByStatus(CameraStatus.ACTIVE)).thenReturn(java.util.List.of(camera));

        cameraStreamLifecycleService.stopStream(cameraId);
        int count = cameraStreamLifecycleService.republishDesiredStreamConfigs();

        assertEquals(0, count);
        verify(edgeMqttControlService, never()).publishCameraStreamConfig(eq("CAM-001"), any(), eq(true), any());
        verify(edgeMqttControlService, never()).publishCameraStreamConfig(eq("CAM-001"), any(), any(), eq(true), any());
    }

    @Test
    @DisplayName("V168: startStream thành công -> stream_desired_enabled = true")
    void startStream_Success_SetsStreamDesiredEnabledTrue() {
        camera.setStreamDesiredEnabled(false);
        when(cameraRepository.findById(cameraId)).thenReturn(Optional.of(camera));
        when(streamConfigRepo.findByCameraId(cameraId)).thenReturn(Optional.of(streamConfig));
        when(cameraService.buildRtspUrl(streamConfig)).thenReturn("rtsp://192.168.1.50:554/stream1");
        when(edgeMqttControlService.isConnected()).thenReturn(true);
        when(edgeStatusService.hasActiveOnlineEdge()).thenReturn(false);
        when(mediaMtxService.awaitPathReady("CAM-001", 3000L)).thenReturn(MediaMtxService.PathReadinessState.READY);

        CameraStreamLifecycleResponse response = cameraStreamLifecycleService.startStream(cameraId);

        assertTrue(response.isSuccess());
        assertTrue(camera.isStreamDesiredEnabled());
        verify(cameraRepository).save(argThat(Camera::isStreamDesiredEnabled));
    }

    @Test
    @DisplayName("V168: stopStream -> stream_desired_enabled = false")
    void stopStream_SetsStreamDesiredEnabledFalse() {
        camera.setOperationalStatus(OperationalStatus.ONLINE);
        camera.setStreamDesiredEnabled(true);
        when(cameraRepository.findById(cameraId)).thenReturn(Optional.of(camera));

        cameraStreamLifecycleService.stopStream(cameraId);

        assertFalse(camera.isStreamDesiredEnabled());
        verify(cameraRepository).save(argThat(c -> !c.isStreamDesiredEnabled()));
    }

    @Test
    @DisplayName("V168: autoSync khi khởi động - camera muốn bật nhưng đang OFFLINE vẫn publish enabled=true")
    void autoSync_DesiredTrueButOffline_PublishesEnabledTrue() {
        camera.setOperationalStatus(OperationalStatus.OFFLINE);
        camera.setStreamDesiredEnabled(true);
        when(streamConfigRepo.findAll()).thenReturn(java.util.List.of(streamConfig));
        when(cameraService.buildRtspUrl(streamConfig)).thenReturn("rtsp://192.168.1.50:554/stream1");
        when(edgeMqttControlService.isConnected()).thenReturn(true);

        cameraStreamLifecycleService.autoSyncActiveCamerasOnStartup();

        verify(edgeMqttControlService).publishCameraStreamConfig(eq("CAM-001"), eq("rtsp://192.168.1.50:554/stream1"), eq(true), any());
        verify(edgeMqttControlService, never()).publishCameraStreamConfig(eq("CAM-001"), anyString(), eq(false), any());
    }

    @Test
    @DisplayName("V168: autoSync khi khởi động - camera người dùng không muốn bật (dù đang ONLINE) publish enabled=false")
    void autoSync_DesiredFalse_PublishesEnabledFalse() {
        camera.setOperationalStatus(OperationalStatus.ONLINE);
        camera.setStreamDesiredEnabled(false);
        when(streamConfigRepo.findAll()).thenReturn(java.util.List.of(streamConfig));
        when(cameraService.buildRtspUrl(streamConfig)).thenReturn("rtsp://192.168.1.50:554/stream1");
        when(edgeMqttControlService.isConnected()).thenReturn(true);

        cameraStreamLifecycleService.autoSyncActiveCamerasOnStartup();

        verify(edgeMqttControlService).publishCameraStreamConfig(eq("CAM-001"), eq("rtsp://192.168.1.50:554/stream1"), eq(false), any());
        verify(edgeMqttControlService, never()).publishCameraStreamConfig(eq("CAM-001"), anyString(), eq(true), any());
    }

    @Test
    @DisplayName("V168: edge nối lại -> publish lại enabled=true (cùng URL như autoSync) chỉ cho camera muốn bật")
    void republishDesiredStreamConfigs_OnlyDesiredCameras() {
        camera.setOperationalStatus(OperationalStatus.OFFLINE);
        camera.setStreamDesiredEnabled(true);
        camera.setStreamConfiguration(streamConfig);

        Camera notDesired = Camera.builder()
                .id(UUID.randomUUID())
                .cameraCode("CAM-002")
                .status(CameraStatus.ACTIVE)
                .operationalStatus(OperationalStatus.ONLINE)
                .streamDesiredEnabled(false)
                .build();
        CameraStreamConfiguration notDesiredCfg = CameraStreamConfiguration.builder()
                .camera(notDesired).host("192.168.1.51").port(554).mainStreamPath("/stream1").build();
        notDesired.setStreamConfiguration(notDesiredCfg);

        when(cameraRepository.findActiveWithStreamConfigByStatus(CameraStatus.ACTIVE))
                .thenReturn(java.util.List.of(camera, notDesired));
        when(cameraService.buildRtspUrl(streamConfig)).thenReturn("rtsp://192.168.1.50:554/stream1");
        when(edgeMqttControlService.isConnected()).thenReturn(true);

        int count = cameraStreamLifecycleService.republishDesiredStreamConfigs();

        assertEquals(1, count);
        verify(edgeMqttControlService).publishCameraStreamConfig(eq("CAM-001"), eq("rtsp://192.168.1.50:554/stream1"), eq(true), any());
        verify(edgeMqttControlService, never()).publishCameraStreamConfig(eq("CAM-002"), any(), anyBoolean(), any());
        verify(edgeMqttControlService, never()).publishCameraStreamConfig(eq("CAM-002"), any(), any(), anyBoolean(), any());
    }

    @Test
    @DisplayName("Cloud-Edge: stopStream do người dùng bấm vẫn publish cấu hình retained enabled=false qua MQTT")
    void stopStream_MqttConnected_StillPublishesEnabledFalse() {
        camera.setOperationalStatus(OperationalStatus.ONLINE);
        when(cameraRepository.findById(cameraId)).thenReturn(Optional.of(camera));
        when(edgeMqttControlService.isConnected()).thenReturn(true);
        when(edgeStatusService.hasActiveOnlineEdge()).thenReturn(true);

        CameraStreamLifecycleResponse response = cameraStreamLifecycleService.stopStream(cameraId);

        assertTrue(response.isSuccess());
        assertEquals(OperationalStatus.OFFLINE, response.getOperationalStatus());
        verify(edgeMqttControlService).publishCameraStreamConfig(eq("CAM-001"), eq(""), eq(false), any());
    }

    @Test
    @DisplayName("Phân tầng 2 (Idempotency): Gọi stopStream khi camera đã OFFLINE vẫn dọn dẹp và trả về thành công an toàn")
    void stopStream_AlreadyOffline_ShouldRemainIdempotent() {
        camera.setOperationalStatus(OperationalStatus.OFFLINE);
        when(cameraRepository.findById(cameraId)).thenReturn(Optional.of(camera));

        CameraStreamLifecycleResponse response = cameraStreamLifecycleService.stopStream(cameraId);

        assertNotNull(response);
        assertTrue(response.isSuccess());
        assertFalse(response.isAiWorkerRunning());
        assertEquals(OperationalStatus.OFFLINE, response.getOperationalStatus());
    }

    @Test
    @DisplayName("Phân tầng 3 (Invalid Transition): Camera đã DECOMMISSIONED không được phép startStream")
    void startStream_DecommissionedCamera_ShouldThrowErrStream003() {
        camera.setStatus(CameraStatus.DECOMMISSIONED);
        when(cameraRepository.findById(cameraId)).thenReturn(Optional.of(camera));

        CameraException ex = assertThrows(CameraException.class, () -> cameraStreamLifecycleService.startStream(cameraId));
        assertEquals(CameraErrorCode.ERR_STREAM_003, ex.getErrorCode());

        verify(mediaMtxService, never()).syncCameraPath(anyString(), anyString());
        verify(cameraRepository, never()).save(any());
    }

    @Test
    @DisplayName("MediaMTX NOT_READY sau khi sync: startStream dọn path, giữ OFFLINE và trả success=false")
    void startStream_WhenMediaMtxNotReady_ShouldRollbackPathAndStayOffline() {
        when(cameraRepository.findById(cameraId)).thenReturn(Optional.of(camera));
        when(streamConfigRepo.findByCameraId(cameraId)).thenReturn(Optional.of(streamConfig));
        when(cameraService.buildRtspUrl(streamConfig)).thenReturn("rtsp://192.168.1.50:554/stream1");
        when(mediaMtxService.awaitPathReady("CAM-001", 3000L)).thenReturn(MediaMtxService.PathReadinessState.NOT_READY);

        CameraStreamLifecycleResponse response = cameraStreamLifecycleService.startStream(cameraId);

        assertNotNull(response);
        assertFalse(response.isSuccess());
        assertFalse(response.isAiWorkerRunning());
        assertEquals(OperationalStatus.OFFLINE, response.getOperationalStatus());
        verify(mediaMtxService).deleteCameraPath("CAM-001");
        verify(restTemplate, never()).postForObject(eq("http://ai-service:8000/api/v1/stream/start"), any(), eq(Map.class));
        verify(cameraRepository).save(argThat(c -> c.getOperationalStatus() == OperationalStatus.OFFLINE));
    }

    @Test
    @DisplayName("MediaMTX UNAVAILABLE sau khi sync: startStream dọn path, giữ OFFLINE và trả success=false")
    void startStream_WhenMediaMtxUnavailable_ShouldRollbackPathAndStayOffline() {
        when(cameraRepository.findById(cameraId)).thenReturn(Optional.of(camera));
        when(streamConfigRepo.findByCameraId(cameraId)).thenReturn(Optional.of(streamConfig));
        when(cameraService.buildRtspUrl(streamConfig)).thenReturn("rtsp://192.168.1.50:554/stream1");
        when(mediaMtxService.awaitPathReady("CAM-001", 3000L)).thenReturn(MediaMtxService.PathReadinessState.UNAVAILABLE);

        CameraStreamLifecycleResponse response = cameraStreamLifecycleService.startStream(cameraId);

        assertNotNull(response);
        assertFalse(response.isSuccess());
        assertFalse(response.isAiWorkerRunning());
        assertEquals(OperationalStatus.OFFLINE, response.getOperationalStatus());
        verify(mediaMtxService).deleteCameraPath("CAM-001");
        verify(restTemplate, never()).postForObject(eq("http://ai-service:8000/api/v1/stream/start"), any(), eq(Map.class));
        verify(cameraRepository).save(argThat(c -> c.getOperationalStatus() == OperationalStatus.OFFLINE));
    }

    @Test
    @DisplayName("AI Service lỗi khi start: Vẫn chuyển ONLINE (Graceful Degraded) nhưng aiWorkerRunning=false và có cảnh báo trong message")
    void startStream_WhenAiServiceFails_ShouldStillSetOnlineWithAiWorkerRunningFalseAndWarningMessage() {
        when(cameraRepository.findById(cameraId)).thenReturn(Optional.of(camera));
        when(streamConfigRepo.findByCameraId(cameraId)).thenReturn(Optional.of(streamConfig));
        when(cameraService.buildRtspUrl(streamConfig)).thenReturn("rtsp://192.168.1.50:554/stream1");
        when(mediaMtxService.awaitPathReady("CAM-001", 3000L)).thenReturn(MediaMtxService.PathReadinessState.READY);
        when(mediaMtxService.getGatewayRtspUrl("CAM-001")).thenReturn("rtsp://mediamtx:8554/cam-001");
        when(restTemplate.postForObject(eq("http://ai-service:8000/api/v1/stream/start"), any(Map.class), eq(Map.class)))
                .thenThrow(new RuntimeException("Connection refused to AI Service"));

        CameraStreamLifecycleResponse response = cameraStreamLifecycleService.startStream(cameraId);

        assertNotNull(response);
        assertTrue(response.isSuccess());
        assertEquals(OperationalStatus.ONLINE, response.getOperationalStatus());
        assertFalse(response.isAiWorkerRunning());
        assertTrue(response.getMessage().contains("Cảnh báo: AI Worker chưa sẵn sàng"));

        verify(mediaMtxService).syncCameraPathStrict("CAM-001", "rtsp://192.168.1.50:554/stream1");
        verify(cameraRepository).save(argThat(c -> c.getOperationalStatus() == OperationalStatus.ONLINE));
    }

    @Test
    @DisplayName("F-03: stopStream trên camera đã xóa mềm (deletedAt != null) -> ném ERR_CAM_002")
    void stopStream_SoftDeletedCamera_ShouldThrowErrCam002() {
        camera.setDeletedAt(java.time.OffsetDateTime.now().minusMinutes(1));
        when(cameraRepository.findById(cameraId)).thenReturn(Optional.of(camera));

        CameraException ex = assertThrows(CameraException.class, () -> cameraStreamLifecycleService.stopStream(cameraId));
        assertEquals(CameraErrorCode.ERR_CAM_002, ex.getErrorCode());
        verify(cameraRepository, never()).save(any());
    }

    @Test
    @DisplayName("Edge ONLINE nhưng MediaMTX chưa có luồng (NOT_READY): rollback MQTT enabled=false, xóa path và giữ OFFLINE")
    void startStream_WhenEdgeOnlineAndMediaMtxNotReady_ShouldRollbackMqttAndKeepOffline() {
        when(cameraRepository.findById(cameraId)).thenReturn(Optional.of(camera));
        when(streamConfigRepo.findByCameraId(cameraId)).thenReturn(Optional.of(streamConfig));
        when(cameraService.buildRtspUrl(streamConfig)).thenReturn("rtsp://192.168.1.50:554/stream1");
        when(edgeMqttControlService.isConnected()).thenReturn(true);
        when(edgeStatusService.hasActiveOnlineEdge()).thenReturn(true);
        when(mediaMtxService.awaitPathReady("CAM-001", 3000L)).thenReturn(MediaMtxService.PathReadinessState.NOT_READY);

        CameraStreamLifecycleResponse response = cameraStreamLifecycleService.startStream(cameraId);

        assertNotNull(response);
        assertFalse(response.isSuccess());
        assertFalse(response.isAiWorkerRunning());
        assertEquals(OperationalStatus.OFFLINE, response.getOperationalStatus());
        verify(edgeMqttControlService).publishCameraStreamConfig(eq("CAM-001"), eq("rtsp://192.168.1.50:554/stream1"), eq(true), any());
        verify(edgeMqttControlService).publishCameraStreamConfig(eq("CAM-001"), eq(""), eq(false), any());
        verify(mediaMtxService).deleteCameraPath("CAM-001");
        verify(cameraRepository).save(argThat(c -> c.getOperationalStatus() == OperationalStatus.OFFLINE));
    }

    @Test
    @DisplayName("Edge stale ONLINE (AI vừa tắt) nhưng Backend tự đồng bộ MediaMTX thành công -> giữ ONLINE với aiWorkerRunning=false")
    void startStream_WhenEdgeOnlineStaleAndMediaMtxFallbackReady_ShouldSetOnline() {
        when(cameraRepository.findById(cameraId)).thenReturn(Optional.of(camera));
        when(streamConfigRepo.findByCameraId(cameraId)).thenReturn(Optional.of(streamConfig));
        when(cameraService.buildRtspUrl(streamConfig)).thenReturn("rtsp://192.168.1.50:554/stream1");
        when(edgeMqttControlService.isConnected()).thenReturn(true);
        when(edgeStatusService.hasActiveOnlineEdge()).thenReturn(true);
        when(mediaMtxService.awaitPathReady("CAM-001", 3000L))
                .thenReturn(MediaMtxService.PathReadinessState.NOT_READY)
                .thenReturn(MediaMtxService.PathReadinessState.READY);

        CameraStreamLifecycleResponse response = cameraStreamLifecycleService.startStream(cameraId);

        assertNotNull(response);
        assertTrue(response.isSuccess());
        assertFalse(response.isAiWorkerRunning());
        assertEquals(OperationalStatus.ONLINE, response.getOperationalStatus());
        verify(mediaMtxService).syncCameraPath("CAM-001", "rtsp://192.168.1.50:554/stream1");
        verify(edgeMqttControlService, never()).publishCameraStreamConfig(eq("CAM-001"), eq(""), eq(false), any());
        verify(cameraRepository).save(argThat(c -> c.getOperationalStatus() == OperationalStatus.ONLINE));
    }
}
