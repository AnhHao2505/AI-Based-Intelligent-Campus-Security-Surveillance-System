package com.fa26se040.icss.service;

import com.fa26se040.icss.dto.accesscontrol.snapshot.CameraDetectionSettingsAuditSnapshot;
import com.fa26se040.icss.dto.camera.CameraDetectionSettingsRequest;
import com.fa26se040.icss.dto.camera.CameraDetectionSettingsResponse;
import com.fa26se040.icss.entity.Area;
import com.fa26se040.icss.entity.Camera;
import com.fa26se040.icss.entity.CameraDetectionSettings;
import com.fa26se040.icss.entity.User;
import com.fa26se040.icss.enums.AreaLevel;
import com.fa26se040.icss.enums.AuditAction;
import com.fa26se040.icss.enums.AuditTargetType;
import com.fa26se040.icss.enums.CameraType;
import com.fa26se040.icss.enums.ConfigKey;
import com.fa26se040.icss.enums.LivenessMode;
import com.fa26se040.icss.exception.CameraErrorCode;
import com.fa26se040.icss.exception.CameraException;
import com.fa26se040.icss.repository.CameraDetectionSettingsRepository;
import com.fa26se040.icss.repository.CameraRepository;
import com.fa26se040.icss.repository.UserRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.time.OffsetDateTime;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

/**
 * V178: cài đặt phát hiện theo từng camera (ADMIN sửa). Thay cho việc AI tự suy chế độ từ loại camera / cấp khu vực.
 * Gửi xuống edge trong mục "detection" của payload retained campus/edge/config/cameras/{code}
 * (EdgeMqttControlService.publishCameraStreamConfig gọi {@link #edgePayload(String)}).
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class CameraDetectionSettingsService {

    private final CameraDetectionSettingsRepository settingsRepository;
    private final CameraRepository cameraRepository;
    private final UserRepository userRepository;
    private final SystemConfigService systemConfigService;
    private final ObjectProvider<AuditService> auditServiceProvider;
    // Lấy lười: CameraStreamLifecycleService -> EdgeMqttControlService -> (lười) service này
    private final ObjectProvider<CameraStreamLifecycleService> streamLifecycleProvider;

    /**
     * Camera thuộc khu công cộng (camera PUBLIC_AREA / CORRIDOR, hoặc khu cấp PUBLIC / truy cập <= 1).
     * Chỉ dùng cho phân quyền (backend không phản hồi thì cho qua) và cho mặc định của cài đặt phát hiện.
     */
    public static boolean isPublicCamera(Camera camera) {
        if (camera == null) {
            return false;
        }
        if (camera.getCameraType() == CameraType.PUBLIC_AREA || camera.getCameraType() == CameraType.CORRIDOR) {
            return true;
        }
        Area area = camera.getArea();
        return area != null && (area.getAreaLevel() == AreaLevel.PUBLIC
                || (area.getAreaAccessLevel() != null && area.getAreaAccessLevel() <= 1));
    }

    /**
     * Preset gán MỘT LẦN khi tạo camera ({@link #createForNewCamera}) và khi V186 tạo bù dòng cài đặt: khu công cộng chỉ
     * chạy ban đêm. Sau đó đổi loại camera / cấp khu vực không làm đổi cài đặt; chỉ ADMIN sửa ở tab "Cài đặt phát hiện".
     */
    public static CameraDetectionSettings defaultsFor(Camera camera) {
        return CameraDetectionSettings.builder()
                .cameraId(camera.getId())
                .aiEnabled(true)
                .dayEnabled(!isPublicCamera(camera))
                .nightEnabled(true)
                .unknownAlertEnabled(true)
                .unauthorizedAlertEnabled(true)
                .intrusionAlertEnabled(true)
                .suspiciousMotionEnabled(true)
                .tailgatingAlertEnabled(false)
                .animalAlertEnabled(true)
                .disguisedAlertEnabled(true)
                .livenessMode(LivenessMode.ENFORCE)
                .build();
    }

    /**
     * V186: tạo dòng cài đặt theo preset ngay khi tạo camera (cùng transaction). Đã có dòng thì giữ nguyên.
     * Không gửi lại xuống edge: camera mới chưa bật stream, payload sẽ có mục "detection" khi bật.
     */
    @Transactional
    public void createForNewCamera(Camera camera) {
        if (camera == null || camera.getId() == null || settingsRepository.existsById(camera.getId())) {
            return;
        }
        CameraDetectionSettings s = defaultsFor(camera);
        s.setUpdatedAt(OffsetDateTime.now());
        settingsRepository.save(s);
    }

    @Transactional(readOnly = true)
    public CameraDetectionSettingsResponse get(UUID cameraId) {
        Camera camera = findActiveCamera(cameraId);
        return settingsRepository.findById(camera.getId())
                .map(s -> toResponse(camera, s, true))
                .orElseGet(() -> toResponse(camera, defaultsFor(camera), false));
    }

    @Transactional
    public CameraDetectionSettingsResponse update(UUID cameraId, CameraDetectionSettingsRequest req) {
        Camera camera = findActiveCamera(cameraId);
        CameraDetectionSettings current = settingsRepository.findById(camera.getId()).orElse(null);
        boolean aiEnabled = req.aiEnabled() != null ? req.aiEnabled() : (current == null || current.isAiEnabled());
        if (aiEnabled && !Boolean.TRUE.equals(req.dayEnabled()) && !Boolean.TRUE.equals(req.nightEnabled())) {
            throw new IllegalArgumentException("Phải bật ít nhất một khung giờ (ban ngày hoặc ban đêm). "
                    + "Muốn camera không chạy AI thì tắt \"Chạy AI\".");
        }
        CameraDetectionSettingsAuditSnapshot oldSnap = CameraDetectionSettingsAuditSnapshot.from(
                camera.getCameraCode(), current != null ? current : defaultsFor(camera));

        CameraDetectionSettings s = current != null ? current : defaultsFor(camera);
        s.setAiEnabled(aiEnabled);
        s.setDayEnabled(req.dayEnabled());
        s.setNightEnabled(req.nightEnabled());
        s.setUnknownAlertEnabled(req.unknownAlertEnabled());
        s.setUnauthorizedAlertEnabled(req.unauthorizedAlertEnabled());
        s.setIntrusionAlertEnabled(req.intrusionAlertEnabled());
        s.setSuspiciousMotionEnabled(req.suspiciousMotionEnabled());
        if (req.tailgatingAlertEnabled() != null) {
            s.setTailgatingAlertEnabled(req.tailgatingAlertEnabled());
        }
        if (req.animalAlertEnabled() != null) {
            s.setAnimalAlertEnabled(req.animalAlertEnabled());
        }
        if (req.disguisedAlertEnabled() != null) {
            s.setDisguisedAlertEnabled(req.disguisedAlertEnabled());
        }
        s.setLivenessMode(req.livenessMode());
        s.setUpdatedAt(OffsetDateTime.now());
        User actor = currentUser();
        s.setUpdatedBy(actor != null ? actor.getId() : null);
        CameraDetectionSettings saved = settingsRepository.save(s);

        CameraDetectionSettingsAuditSnapshot newSnap =
                CameraDetectionSettingsAuditSnapshot.from(camera.getCameraCode(), saved);
        AuditService auditService = auditServiceProvider.getIfAvailable();
        if (auditService != null) {
            auditService.record(
                    AuditTargetType.CAMERA,
                    AuditAction.UPDATE,
                    camera.getId().toString(),
                    camera.getArea(),
                    null,
                    oldSnap,
                    newSnap,
                    buildDetectionAuditReason(camera.getCameraCode(), oldSnap, newSnap),
                    auditService.resolveCurrentActor("CAMERA_DETECTION_SETTINGS")
            );
        }
        republishAfterCommit(camera.getId());
        return toResponse(camera, saved, true);
    }

    /**
     * Mục "detection" của payload cấu hình camera gửi xuống edge. Không tìm thấy camera -> null (edge giữ mặc định).
     * Khoá trùng tên với VideoPipeline (ai-service/src/pipeline/detection_settings.py).
     */
    @Transactional(readOnly = true)
    public Map<String, Object> edgePayload(String cameraCode) {
        if (cameraCode == null || cameraCode.isBlank()) {
            return null;
        }
        Camera camera = cameraRepository.findByCameraCodeAndDeletedAtIsNull(cameraCode.trim().toUpperCase()).orElse(null);
        if (camera == null) {
            return null;
        }
        CameraDetectionSettings s = settingsRepository.findById(camera.getId()).orElseGet(() -> defaultsFor(camera));
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("ai_enabled", s.isAiEnabled());
        m.put("day_enabled", s.isDayEnabled());
        m.put("night_enabled", s.isNightEnabled());
        m.put("unknown_alert_enabled", s.isUnknownAlertEnabled());
        m.put("unauthorized_alert_enabled", s.isUnauthorizedAlertEnabled());
        m.put("intrusion_alert_enabled", s.isIntrusionAlertEnabled());
        m.put("suspicious_motion_enabled", s.isSuspiciousMotionEnabled());
        m.put("tailgating_alert_enabled", s.isTailgatingAlertEnabled());
        m.put("animal_alert_enabled", s.isAnimalAlertEnabled());
        m.put("disguised_alert_enabled", s.isDisguisedAlertEnabled());
        m.put("liveness_mode", s.getLivenessMode().name().toLowerCase());
        m.put("area_public", isPublicCamera(camera));
        return m;
    }

    private void republishAfterCommit(UUID cameraId) {
        Runnable task = () -> {
            CameraStreamLifecycleService lifecycle = streamLifecycleProvider.getIfAvailable();
            if (lifecycle == null) {
                return;
            }
            try {
                lifecycle.republishStreamConfig(cameraId);
            } catch (Exception e) {
                log.warn("⚠️ [DetectionSettings] Không gửi lại được cấu hình camera {} xuống edge: {}", cameraId, e.getMessage());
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

    private CameraDetectionSettingsResponse toResponse(Camera camera, CameraDetectionSettings s, boolean saved) {
        String updatedByName = null;
        if (s.getUpdatedBy() != null) {
            updatedByName = userRepository.findById(s.getUpdatedBy()).map(User::getFullName).orElse(null);
        }
        return new CameraDetectionSettingsResponse(
                camera.getId(),
                camera.getCameraCode(),
                s.isAiEnabled(),
                s.isDayEnabled(),
                s.isNightEnabled(),
                s.isUnknownAlertEnabled(),
                s.isUnauthorizedAlertEnabled(),
                s.isIntrusionAlertEnabled(),
                s.isSuspiciousMotionEnabled(),
                s.isTailgatingAlertEnabled(),
                s.isAnimalAlertEnabled(),
                s.isDisguisedAlertEnabled(),
                s.getLivenessMode(),
                saved,
                systemConfigService.getString(ConfigKey.AI_AFTER_HOUR_START),
                systemConfigService.getString(ConfigKey.AI_AFTER_HOUR_END),
                updatedByName,
                s.getUpdatedAt()
        );
    }

    private Camera findActiveCamera(UUID cameraId) {
        return cameraRepository.findById(cameraId)
                .filter(c -> c.getDeletedAt() == null)
                .orElseThrow(() -> new CameraException(CameraErrorCode.ERR_CAM_002));
    }

    private User currentUser() {
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        if (auth == null || auth.getName() == null || "anonymousUser".equals(auth.getName())) {
            return null;
        }
        return userRepository.findByEmail(auth.getName()).orElse(null);
    }

    static String buildDetectionAuditReason(
            String cameraCode,
            CameraDetectionSettingsAuditSnapshot oldSnap,
            CameraDetectionSettingsAuditSnapshot newSnap
    ) {
        String base = "Cập nhật cài đặt phát hiện camera " + cameraCode;
        if (oldSnap == null || newSnap == null) {
            return base;
        }
        java.util.List<String> changes = new java.util.ArrayList<>();
        addBoolChange(changes, "Chạy AI", oldSnap.aiEnabled(), newSnap.aiEnabled());
        addBoolChange(changes, "Ban ngày", oldSnap.dayEnabled(), newSnap.dayEnabled());
        addBoolChange(changes, "Ban đêm", oldSnap.nightEnabled(), newSnap.nightEnabled());
        addBoolChange(changes, "Người lạ", oldSnap.unknownAlertEnabled(), newSnap.unknownAlertEnabled());
        addBoolChange(changes, "Không có quyền", oldSnap.unauthorizedAlertEnabled(), newSnap.unauthorizedAlertEnabled());
        addBoolChange(changes, "Đột nhập ngoài giờ", oldSnap.intrusionAlertEnabled(), newSnap.intrusionAlertEnabled());
        addBoolChange(changes, "Chuyển động lạ", oldSnap.suspiciousMotionEnabled(), newSnap.suspiciousMotionEnabled());
        addBoolChange(changes, "Nghi ngờ người ẩn nấp sau người khác", oldSnap.tailgatingAlertEnabled(), newSnap.tailgatingAlertEnabled());
        addBoolChange(changes, "Động vật", oldSnap.animalAlertEnabled(), newSnap.animalAlertEnabled());
        addBoolChange(changes, "Người hóa trang động vật", oldSnap.disguisedAlertEnabled(), newSnap.disguisedAlertEnabled());
        if (oldSnap.livenessMode() != newSnap.livenessMode()) {
            String oldMode = oldSnap.livenessMode() == LivenessMode.ENFORCE ? "Bật" : "Tắt";
            String newMode = newSnap.livenessMode() == LivenessMode.ENFORCE ? "Bật" : "Tắt";
            changes.add("Chống giả mạo ảnh in (" + oldMode + " → " + newMode + ")");
        }
        return changes.isEmpty() ? base : base + ": " + String.join(", ", changes);
    }

    private static void addBoolChange(java.util.List<String> changes, String label, boolean oldVal, boolean newVal) {
        if (oldVal != newVal) {
            changes.add(label + " (" + (oldVal ? "Bật" : "Tắt") + " → " + (newVal ? "Bật" : "Tắt") + ")");
        }
    }
}
