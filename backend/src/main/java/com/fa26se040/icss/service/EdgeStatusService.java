package com.fa26se040.icss.service;

import com.fa26se040.icss.dto.edge.EdgeHeartbeatDto;
import com.fa26se040.icss.entity.EdgeDeviceStatus;
import com.fa26se040.icss.repository.EdgeDeviceStatusRepository;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.time.OffsetDateTime;
import java.time.format.DateTimeParseException;
import java.util.List;

@Slf4j
@Service
@RequiredArgsConstructor
public class EdgeStatusService {

    /** Edge quá 3 chu kỳ heartbeat (90 giây) không gửi tin bị coi là OFFLINE (cùng mốc checkOfflineEdges). */
    public static final int EDGE_OFFLINE_AFTER_SECONDS = 90;

    private final EdgeDeviceStatusRepository edgeDeviceStatusRepository;
    private final ObjectMapper objectMapper;

    /** G4 P1: ghi AI Profile / model edge báo đang chạy cho từng camera. Lấy lười, null trong test dựng tay. */
    @Autowired(required = false)
    private ObjectProvider<AiProfileRuntimeService> aiProfileRuntimeServiceProvider;

    /**
     * Lấy lười để tránh vòng phụ thuộc bean (CameraService / CameraStreamLifecycleService đều phụ thuộc EdgeStatusService).
     */
    @Autowired(required = false)
    private ObjectProvider<CameraStreamLifecycleService> cameraStreamLifecycleServiceProvider;

    /**
     * Xử lý tin nhắn heartbeat / status từ thiết bị biên qua MQTT topic campus/edge/status/{edge_id}
     */
    @Transactional
    public void processHeartbeat(String topic, String payload) {
        if (payload == null || payload.isBlank()) {
            log.warn("⚠️ [EdgeStatusService] Payload trạng thái rỗng, bỏ qua");
            return;
        }

        try {
            EdgeHeartbeatDto dto = objectMapper.readValue(payload, EdgeHeartbeatDto.class);
            String edgeId = dto.getEdgeId();
            if (edgeId == null || edgeId.isBlank()) {
                // Trích xuất từ topic nếu payload không có
                if (topic != null && topic.startsWith("campus/edge/status/")) {
                    edgeId = topic.substring("campus/edge/status/".length()).trim();
                }
            }
            if (edgeId == null || edgeId.isBlank()) {
                log.warn("⚠️ [EdgeStatusService] Không xác định được edge_id từ topic [{}] và payload", topic);
                return;
            }

            // last_seen dùng GIỜ SERVER lúc nhận tin: checkOfflineEdges() so với giờ server, nếu lấy ts của edge
            // thì edge lệch giờ > 90s (Raspberry Pi không RTC / chưa NTP) sẽ bị đánh OFFLINE liên tục dù vẫn gửi đều.
            // Tin LWT OFFLINE cũng mang ts lúc connect (có thể cũ nhiều giờ) nên không dùng được làm mốc.
            OffsetDateTime eventTime = OffsetDateTime.now();
            if (dto.getTs() != null && !dto.getTs().isBlank()) {
                try {
                    OffsetDateTime edgeTs = OffsetDateTime.parse(dto.getTs().trim());
                    long skewSeconds = Math.abs(java.time.Duration.between(edgeTs, eventTime).getSeconds());
                    if (skewSeconds > 60 && "ONLINE".equalsIgnoreCase(dto.getStatus())) {
                        log.warn("⚠️ [EdgeStatusService] Đồng hồ edge [{}] lệch {}s so với server (ts={}), kiểm tra NTP trên thiết bị",
                                edgeId, skewSeconds, dto.getTs());
                    }
                } catch (DateTimeParseException ex) {
                    log.warn("⚠️ [EdgeStatusService] Timestamp ts [{}] sai định dạng", dto.getTs());
                }
            }

            String status = dto.getStatus() != null ? dto.getStatus().toUpperCase() : "ONLINE";
            String camerasJson = null;
            if (dto.getCameras() != null) {
                try {
                    camerasJson = objectMapper.writeValueAsString(dto.getCameras());
                } catch (Exception e) {
                    camerasJson = "[]";
                }
            }

            EdgeDeviceStatus deviceStatus = edgeDeviceStatusRepository.findById(edgeId)
                    .orElse(EdgeDeviceStatus.builder()
                            .edgeId(edgeId)
                            .createdAt(eventTime)
                            .build());

            // Edge đang được coi là ONLINE trước tin này? (bản ghi mới, OFFLINE hoặc quá 90s không heartbeat -> không)
            boolean wasOnline = "ONLINE".equalsIgnoreCase(deviceStatus.getStatus())
                    && deviceStatus.getLastSeen() != null
                    && deviceStatus.getLastSeen().isAfter(eventTime.minusSeconds(90));

            deviceStatus.setStatus(status);
            deviceStatus.setLastSeen(eventTime);
            if (camerasJson != null) {
                deviceStatus.setCamerasJson(camerasJson);
            }
            if (dto.getGpu() != null) {
                deviceStatus.setGpu(dto.getGpu());
            }
            if (dto.getVersion() != null) {
                deviceStatus.setVersion(dto.getVersion());
            }
            deviceStatus.setUpdatedAt(OffsetDateTime.now());

            edgeDeviceStatusRepository.save(deviceStatus);
            if ("ONLINE".equals(status)) {
                recordAiRuntime(edgeId, payload);
            }
            log.debug("💓 [EdgeStatusService] Đã cập nhật trạng thái edge [{}] -> {} (last seen: {})",
                    edgeId, status, eventTime);

            if (!wasOnline && "ONLINE".equals(status)) {
                // Chỉ lúc chuyển OFFLINE / chưa thấy -> ONLINE, không phải mỗi heartbeat
                log.info("🔌 [EdgeStatusService] Edge [{}] kết nối lại -> gửi lại cấu hình stream cho camera người dùng đang bật", edgeId);
                republishDesiredStreamConfigsAfterCommit();
            }
        } catch (Exception e) {
            log.error("❌ [EdgeStatusService] Lỗi khi xử lý heartbeat edge từ topic [{}]: {}", topic, e.getMessage(), e);
        }
    }

    /**
     * G4 P1: heartbeat ONLINE có ai_profile_version / apply_error / model -> camera_ai_runtime_status (transaction riêng).
     * Lỗi chỉ log, không làm hỏng việc lưu trạng thái edge. Tin OFFLINE (LWT) mang dữ liệu cũ nên bỏ qua.
     */
    private void recordAiRuntime(String edgeId, String payload) {
        if (aiProfileRuntimeServiceProvider == null) {
            return;
        }
        try {
            AiProfileRuntimeService runtimeService = aiProfileRuntimeServiceProvider.getIfAvailable();
            if (runtimeService != null) {
                runtimeService.recordHeartbeat(edgeId, objectMapper.readTree(payload));
            }
        } catch (Exception e) {
            log.warn("⚠️ [EdgeStatusService] Không ghi được trạng thái AI Profile của edge [{}]: {}", edgeId, e.getMessage());
        }
    }

    /**
     * Gửi lại cấu hình stream retained sau khi transaction heartbeat commit (không có transaction thì gửi ngay).
     * Lỗi khi gửi chỉ log, không làm hỏng việc lưu trạng thái edge.
     */
    private void republishDesiredStreamConfigsAfterCommit() {
        if (cameraStreamLifecycleServiceProvider == null) {
            return;
        }
        Runnable task = () -> {
            try {
                CameraStreamLifecycleService lifecycle = cameraStreamLifecycleServiceProvider.getIfAvailable();
                if (lifecycle != null) {
                    lifecycle.republishDesiredStreamConfigs();
                }
            } catch (Exception ex) {
                log.warn("⚠️ [EdgeStatusService] Không gửi lại được cấu hình stream khi edge kết nối lại: {}", ex.getMessage());
            }
        };
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    task.run();
                }
            });
        } else {
            task.run();
        }
    }

    /**
     * Scheduled job: Kiểm tra các thiết bị biên quá 3 chu kỳ heartbeat (90 giây) không gửi tin
     * để tự động đánh dấu OFFLINE và ghi log WARN.
     */
    @Scheduled(fixedDelay = 30000)
    @Transactional
    public void checkOfflineEdges() {
        OffsetDateTime cutoff = OffsetDateTime.now().minusSeconds(90);
        List<EdgeDeviceStatus> offlineEdges = edgeDeviceStatusRepository.findByStatusAndLastSeenBefore("ONLINE", cutoff);
        for (EdgeDeviceStatus edge : offlineEdges) {
            edge.setStatus("OFFLINE");
            edge.setUpdatedAt(OffsetDateTime.now());
            edgeDeviceStatusRepository.save(edge);
            log.warn("⚠️ [Edge Heartbeat] Thiết bị biên [{}] quá 3 chu kỳ (90s) không có heartbeat (last seen: {}), đánh dấu OFFLINE",
                    edge.getEdgeId(), edge.getLastSeen());
        }
    }

    /**
     * G4 P2+P3: edge đang ONLINE (heartbeat trong 90 s), edge có heartbeat gần nhất đứng đầu. Dùng chọn edge nhận lệnh
     * chuyển đổi / kiểm tra model AI.
     */
    @Transactional(readOnly = true)
    public List<String> findOnlineEdgeIds() {
        OffsetDateTime cutoff = OffsetDateTime.now().minusSeconds(EDGE_OFFLINE_AFTER_SECONDS);
        return edgeDeviceStatusRepository.findByStatusAndLastSeenAfter("ONLINE", cutoff).stream()
                .sorted(java.util.Comparator.comparing(EdgeDeviceStatus::getLastSeen,
                        java.util.Comparator.nullsLast(java.util.Comparator.reverseOrder())))
                .map(EdgeDeviceStatus::getEdgeId)
                .toList();
    }

    @Transactional(readOnly = true)
    public boolean hasActiveOnlineEdge() {
        OffsetDateTime cutoff = OffsetDateTime.now().minusSeconds(90);
        return edgeDeviceStatusRepository.existsByStatusAndLastSeenAfter("ONLINE", cutoff);
    }

    /**
     * F-04: Lấy bản đồ trạng thái kết nối của các camera do các trạm Edge đang ONLINE báo cáo qua heartbeat.
     * Key: cameraCode chuẩn hóa viết hoa, Value: true nếu worker đang chạy trên Edge.
     */
    @Transactional(readOnly = true)
    public java.util.Map<String, Boolean> getOnlineEdgeCameraStatuses() {
        OffsetDateTime cutoff = OffsetDateTime.now().minusSeconds(90);
        List<EdgeDeviceStatus> onlineEdges = edgeDeviceStatusRepository.findByStatusAndLastSeenAfter("ONLINE", cutoff);
        java.util.Map<String, Boolean> statusMap = new java.util.HashMap<>();
        for (EdgeDeviceStatus edge : onlineEdges) {
            String json = edge.getCamerasJson();
            if (json == null || json.isBlank()) {
                continue;
            }
            try {
                List<java.util.Map<String, Object>> cameras = objectMapper.readValue(
                        json,
                        new com.fasterxml.jackson.core.type.TypeReference<>() {}
                );
                for (java.util.Map<String, Object> item : cameras) {
                    Object codeObj = item.get("camera_code");
                    if (codeObj == null) {
                        continue;
                    }
                    String code = String.valueOf(codeObj).trim().toUpperCase(java.util.Locale.ROOT);
                    if (!code.isEmpty()) {
                        boolean connected = Boolean.TRUE.equals(item.get("connected"));
                        statusMap.merge(code, connected, (a, b) -> a || b);
                    }
                }
            } catch (Exception e) {
                log.warn("⚠️ [EdgeStatusService] Không thể parse camerasJson của edge [{}]: {}",
                        edge.getEdgeId(), e.getMessage());
            }
        }
        return statusMap;
    }
}
