package com.fa26se040.icss.service;

import com.fa26se040.icss.entity.EdgeDeviceStatus;
import com.fa26se040.icss.repository.EdgeDeviceStatusRepository;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class EdgeStatusServiceTest {

    @Mock
    private EdgeDeviceStatusRepository repository;

    private EdgeStatusService service;
    private final ObjectMapper objectMapper = new ObjectMapper();

    @BeforeEach
    void setUp() {
        service = new EdgeStatusService(repository, objectMapper);
    }

    @Test
    @DisplayName("M4: processHeartbeat lưu trạng thái ONLINE và danh sách camera từ payload")
    void processHeartbeat_OnlinePayload_Success() {
        String topic = "campus/edge/status/edge-cam-01";
        String payload = """
                {
                    "edge_id": "edge-cam-01",
                    "status": "ONLINE",
                    "ts": "2026-11-11T08:15:30.123Z",
                    "cameras": [
                        {"camera_code": "CAM-001", "fps": 25.0, "connected": true}
                    ],
                    "gpu": false,
                    "version": "1.0.0"
                }
                """;

        when(repository.findById("edge-cam-01")).thenReturn(Optional.empty());

        service.processHeartbeat(topic, payload);

        ArgumentCaptor<EdgeDeviceStatus> captor = ArgumentCaptor.forClass(EdgeDeviceStatus.class);
        verify(repository).save(captor.capture());

        EdgeDeviceStatus saved = captor.getValue();
        assertEquals("edge-cam-01", saved.getEdgeId());
        assertEquals("ONLINE", saved.getStatus());
        // last_seen theo giờ server lúc nhận (không theo ts của edge, tránh flapping khi đồng hồ edge lệch)
        assertTrue(Math.abs(java.time.Duration.between(OffsetDateTime.now(), saved.getLastSeen()).getSeconds()) < 5);
        assertFalse(saved.getGpu());
        assertEquals("1.0.0", saved.getVersion());
        assertTrue(saved.getCamerasJson().contains("CAM-001"));
    }

    @Test
    @DisplayName("M4: processHeartbeat cập nhật trạng thái OFFLINE (LWT) khi nhận tín hiệu ngắt kết nối")
    void processHeartbeat_OfflinePayload_UpdatesStatus() {
        String topic = "campus/edge/status/edge-cam-01";
        String payload = """
                {
                    "edge_id": "edge-cam-01",
                    "status": "OFFLINE",
                    "ts": "2026-11-11T08:20:00.000Z"
                }
                """;

        EdgeDeviceStatus existing = EdgeDeviceStatus.builder()
                .edgeId("edge-cam-01")
                .status("ONLINE")
                .lastSeen(OffsetDateTime.parse("2026-11-11T08:15:30.123Z"))
                .build();
        when(repository.findById("edge-cam-01")).thenReturn(Optional.of(existing));

        service.processHeartbeat(topic, payload);

        verify(repository).save(existing);
        assertEquals("OFFLINE", existing.getStatus());
        assertTrue(Math.abs(java.time.Duration.between(OffsetDateTime.now(), existing.getLastSeen()).getSeconds()) < 5);
    }

    @Test
    @DisplayName("M4: Đồng hồ edge lệch nhiều giờ vẫn được tính là vừa thấy (không bị checkOfflineEdges đánh OFFLINE)")
    void processHeartbeat_EdgeClockSkewed_UsesServerReceiveTime() {
        String payload = """
                {"edge_id": "edge-pi", "status": "ONLINE", "ts": "1970-01-01T00:00:10.000Z"}
                """;
        when(repository.findById("edge-pi")).thenReturn(Optional.empty());

        service.processHeartbeat("campus/edge/status/edge-pi", payload);

        ArgumentCaptor<EdgeDeviceStatus> captor = ArgumentCaptor.forClass(EdgeDeviceStatus.class);
        verify(repository).save(captor.capture());
        assertTrue(captor.getValue().getLastSeen().isAfter(OffsetDateTime.now().minusSeconds(90)));
    }

    @Test
    @DisplayName("M4: checkOfflineEdges đánh dấu OFFLINE các thiết bị quá 3 chu kỳ (90s) không gửi tin")
    void checkOfflineEdges_MarksStaleDevicesOffline() {
        EdgeDeviceStatus staleDevice = EdgeDeviceStatus.builder()
                .edgeId("edge-timeout-01")
                .status("ONLINE")
                .lastSeen(OffsetDateTime.now().minusSeconds(100))
                .build();

        when(repository.findByStatusAndLastSeenBefore(eq("ONLINE"), any(OffsetDateTime.class)))
                .thenReturn(List.of(staleDevice));

        service.checkOfflineEdges();

        assertEquals("OFFLINE", staleDevice.getStatus());
        verify(repository).save(staleDevice);
    }

    @Test
    @DisplayName("M4: processHeartbeat bỏ qua payload rỗng mà không báo lỗi")
    void processHeartbeat_EmptyPayload_Ignored() {
        service.processHeartbeat("campus/edge/status/cam-01", null);
        service.processHeartbeat("campus/edge/status/cam-01", "   ");

        verify(repository, never()).save(any());
    }

    @Test
    @DisplayName("Smart Fallback (Happy Path): hasActiveOnlineEdge trả về true khi có Edge ONLINE trong 90s")
    void hasActiveOnlineEdge_WhenRecentOnlineExists_ShouldReturnTrue() {
        when(repository.existsByStatusAndLastSeenAfter(eq("ONLINE"), any(OffsetDateTime.class)))
                .thenReturn(true);

        assertTrue(service.hasActiveOnlineEdge());
        verify(repository).existsByStatusAndLastSeenAfter(eq("ONLINE"), any(OffsetDateTime.class));
    }

    @Test
    @DisplayName("Smart Fallback (Boundary): hasActiveOnlineEdge trả về false khi không có Edge ONLINE trong 90s")
    void hasActiveOnlineEdge_WhenNoneOnline_ShouldReturnFalse() {
        when(repository.existsByStatusAndLastSeenAfter(eq("ONLINE"), any(OffsetDateTime.class)))
                .thenReturn(false);

        assertFalse(service.hasActiveOnlineEdge());
    }

    @Test
    @DisplayName("Smart Fallback (Error): hasActiveOnlineEdge truyền ngoại lệ khi repository gặp lỗi DB")
    void hasActiveOnlineEdge_WhenRepositoryThrows_ShouldPropagate() {
        when(repository.existsByStatusAndLastSeenAfter(eq("ONLINE"), any(OffsetDateTime.class)))
                .thenThrow(new RuntimeException("DB connection error"));

        org.junit.jupiter.api.Assertions.assertThrows(RuntimeException.class, () -> service.hasActiveOnlineEdge());
    }

    @SuppressWarnings("unchecked")
    private CameraStreamLifecycleService wireLifecycleMock() {
        CameraStreamLifecycleService lifecycle = org.mockito.Mockito.mock(CameraStreamLifecycleService.class);
        org.springframework.beans.factory.ObjectProvider<CameraStreamLifecycleService> provider =
                org.mockito.Mockito.mock(org.springframework.beans.factory.ObjectProvider.class);
        org.mockito.Mockito.lenient().when(provider.getIfAvailable()).thenReturn(lifecycle);
        org.springframework.test.util.ReflectionTestUtils.setField(service, "cameraStreamLifecycleServiceProvider", provider);
        return lifecycle;
    }

    private static final String ONLINE_PAYLOAD = """
            {"edge_id": "edge-cam-01", "status": "ONLINE",
             "cameras": [{"camera_code": "CAM-001", "connected": true}]}
            """;

    @Test
    @DisplayName("V168: edge OFFLINE -> ONLINE thì publish lại cấu hình stream cho camera muốn bật; heartbeat ONLINE kế tiếp không publish lặp")
    void processHeartbeat_EdgeOfflineToOnline_RepublishesOnceOnly() {
        CameraStreamLifecycleService lifecycle = wireLifecycleMock();
        EdgeDeviceStatus existing = EdgeDeviceStatus.builder()
                .edgeId("edge-cam-01")
                .status("OFFLINE")
                .lastSeen(OffsetDateTime.now().minusMinutes(2))
                .build();
        when(repository.findById("edge-cam-01")).thenReturn(Optional.of(existing));

        // Nhịp 1: OFFLINE -> ONLINE
        service.processHeartbeat("campus/edge/status/edge-cam-01", ONLINE_PAYLOAD);
        assertEquals("ONLINE", existing.getStatus());
        verify(lifecycle, org.mockito.Mockito.times(1)).republishDesiredStreamConfigs();

        // Nhịp 2, 3: ONLINE -> ONLINE (vừa thấy) -> không publish thêm
        service.processHeartbeat("campus/edge/status/edge-cam-01", ONLINE_PAYLOAD);
        service.processHeartbeat("campus/edge/status/edge-cam-01", ONLINE_PAYLOAD);
        verify(lifecycle, org.mockito.Mockito.times(1)).republishDesiredStreamConfigs();
    }

    @Test
    @DisplayName("V168: edge chưa từng thấy gửi ONLINE lần đầu -> publish lại cấu hình stream")
    void processHeartbeat_NewEdgeOnline_Republishes() {
        CameraStreamLifecycleService lifecycle = wireLifecycleMock();
        when(repository.findById("edge-cam-01")).thenReturn(Optional.empty());

        service.processHeartbeat("campus/edge/status/edge-cam-01", ONLINE_PAYLOAD);

        verify(lifecycle).republishDesiredStreamConfigs();
    }

    @Test
    @DisplayName("V168: bản ghi còn ONLINE nhưng quá 90s không heartbeat (chưa bị checkOfflineEdges đánh dấu) -> coi như nối lại, publish lại")
    void processHeartbeat_StaleOnlineRecord_Republishes() {
        CameraStreamLifecycleService lifecycle = wireLifecycleMock();
        EdgeDeviceStatus existing = EdgeDeviceStatus.builder()
                .edgeId("edge-cam-01")
                .status("ONLINE")
                .lastSeen(OffsetDateTime.now().minusSeconds(120))
                .build();
        when(repository.findById("edge-cam-01")).thenReturn(Optional.of(existing));

        service.processHeartbeat("campus/edge/status/edge-cam-01", ONLINE_PAYLOAD);

        verify(lifecycle).republishDesiredStreamConfigs();
    }

    @Test
    @DisplayName("V168: edge gửi OFFLINE (LWT) -> không publish lại")
    void processHeartbeat_OfflineMessage_DoesNotRepublish() {
        CameraStreamLifecycleService lifecycle = wireLifecycleMock();
        EdgeDeviceStatus existing = EdgeDeviceStatus.builder()
                .edgeId("edge-cam-01")
                .status("ONLINE")
                .lastSeen(OffsetDateTime.now().minusSeconds(5))
                .build();
        when(repository.findById("edge-cam-01")).thenReturn(Optional.of(existing));

        service.processHeartbeat("campus/edge/status/edge-cam-01", """
                {"edge_id": "edge-cam-01", "status": "OFFLINE"}
                """);

        verify(lifecycle, never()).republishDesiredStreamConfigs();
    }

    @Test
    @DisplayName("G1: 2 edge ONLINE cùng khai một camera, một edge connected=false và edge kia connected=true -> camera vẫn true (ONLINE), mọi thứ tự")
    void getOnlineEdgeCameraStatuses_oneEdgeWithoutVideo_cameraStaysConnected() {
        EdgeDeviceStatus noVideo = EdgeDeviceStatus.builder().edgeId("edge-a").status("ONLINE").lastSeen(OffsetDateTime.now())
                .camerasJson("[{\"camera_code\":\"cam-001\",\"connected\":false},{\"camera_code\":\"CAM-002\",\"connected\":false}]").build();
        EdgeDeviceStatus withVideo = EdgeDeviceStatus.builder().edgeId("edge-b").status("ONLINE").lastSeen(OffsetDateTime.now())
                .camerasJson("[{\"camera_code\":\"CAM-001\",\"connected\":true}]").build();

        when(repository.findByStatusAndLastSeenAfter(eq("ONLINE"), any(OffsetDateTime.class)))
                .thenReturn(List.of(noVideo, withVideo))
                .thenReturn(List.of(withVideo, noVideo));

        for (int i = 0; i < 2; i++) {
            java.util.Map<String, Boolean> map = service.getOnlineEdgeCameraStatuses();
            assertEquals(Boolean.TRUE, map.get("CAM-001"), "lần " + i);
            assertEquals(Boolean.FALSE, map.get("CAM-002"), "chỉ edge không có hình báo -> false, lần " + i);
        }
    }

    @Test
    @DisplayName("G1: edge đã quá 90 giây không heartbeat không được tính (repository chỉ trả edge ONLINE còn mới); không edge nào báo camera -> không có khoá")
    void getOnlineEdgeCameraStatuses_noEdges_empty() {
        when(repository.findByStatusAndLastSeenAfter(eq("ONLINE"), any(OffsetDateTime.class))).thenReturn(List.of());

        assertTrue(service.getOnlineEdgeCameraStatuses().isEmpty());
    }
}
