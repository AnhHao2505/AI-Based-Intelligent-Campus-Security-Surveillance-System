package com.fa26se040.icss.service;

import com.fa26se040.icss.dto.camera.CameraDetectionSettingsRequest;
import com.fa26se040.icss.dto.camera.CameraDetectionSettingsResponse;
import com.fa26se040.icss.entity.Area;
import com.fa26se040.icss.entity.Camera;
import com.fa26se040.icss.entity.CameraDetectionSettings;
import com.fa26se040.icss.enums.AreaLevel;
import com.fa26se040.icss.enums.CameraType;
import com.fa26se040.icss.enums.ConfigKey;
import com.fa26se040.icss.enums.LivenessMode;
import com.fa26se040.icss.exception.CameraException;
import com.fa26se040.icss.repository.CameraDetectionSettingsRepository;
import com.fa26se040.icss.repository.CameraRepository;
import com.fa26se040.icss.repository.UserRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;

import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** V178: cài đặt phát hiện theo camera. */
class CameraDetectionSettingsServiceTest {

    private CameraDetectionSettingsRepository settingsRepository;
    private CameraRepository cameraRepository;
    private CameraStreamLifecycleService lifecycle;
    private CameraDetectionSettingsService service;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        settingsRepository = mock(CameraDetectionSettingsRepository.class);
        cameraRepository = mock(CameraRepository.class);
        UserRepository userRepository = mock(UserRepository.class);
        SystemConfigService systemConfigService = mock(SystemConfigService.class);
        when(systemConfigService.getString(ConfigKey.AI_AFTER_HOUR_START)).thenReturn("22:00");
        when(systemConfigService.getString(ConfigKey.AI_AFTER_HOUR_END)).thenReturn("06:00");
        ObjectProvider<AuditService> auditProvider = mock(ObjectProvider.class);
        ObjectProvider<CameraStreamLifecycleService> lifecycleProvider = mock(ObjectProvider.class);
        lifecycle = mock(CameraStreamLifecycleService.class);
        when(lifecycleProvider.getIfAvailable()).thenReturn(lifecycle);
        when(settingsRepository.save(any())).thenAnswer(inv -> inv.getArgument(0));
        service = new CameraDetectionSettingsService(settingsRepository, cameraRepository, userRepository,
                systemConfigService, auditProvider, lifecycleProvider);
    }

    private Camera camera(CameraType type, AreaLevel level) {
        Camera c = new Camera();
        c.setId(UUID.randomUUID());
        c.setCameraCode("CAM-T1");
        c.setCameraType(type);
        if (level != null) {
            Area a = new Area();
            a.setAreaLevel(level);
            c.setArea(a);
        }
        when(cameraRepository.findById(c.getId())).thenReturn(Optional.of(c));
        when(cameraRepository.findByCameraCodeAndDeletedAtIsNull("CAM-T1")).thenReturn(Optional.of(c));
        when(settingsRepository.findById(c.getId())).thenReturn(Optional.empty());
        return c;
    }

    @Test
    @DisplayName("Chưa có dòng cài đặt: camera công cộng / hành lang chỉ chạy ban đêm, camera hạn chế chạy 24/7")
    void defaultsKeepPreviousBehaviour() {
        CameraDetectionSettingsResponse pub = service.get(camera(CameraType.PUBLIC_AREA, AreaLevel.PUBLIC).getId());
        assertFalse(pub.saved());
        assertFalse(pub.dayEnabled());
        assertTrue(pub.nightEnabled());
        assertEquals(LivenessMode.ENFORCE, pub.livenessMode());
        assertEquals("22:00", pub.nightStart());

        assertFalse(service.get(camera(CameraType.CORRIDOR, null).getId()).dayEnabled());
        assertTrue(service.get(camera(CameraType.RESTRICTED_AREA, AreaLevel.CONFIDENTIAL).getId()).dayEnabled());
    }

    @Test
    @DisplayName("Lưu: ghi đủ trường và gửi lại cấu hình camera xuống edge")
    void updateSavesAndRepublishes() {
        Camera cam = camera(CameraType.PUBLIC_AREA, AreaLevel.PUBLIC);
        CameraDetectionSettingsResponse res = service.update(cam.getId(), new CameraDetectionSettingsRequest(
                true, true, false, true, true, false, LivenessMode.ENFORCE, true));
        assertTrue(res.saved());
        assertTrue(res.dayEnabled());
        assertFalse(res.unknownAlertEnabled());
        assertFalse(res.suspiciousMotionEnabled());
        assertTrue(res.tailgatingAlertEnabled());
        assertEquals(LivenessMode.ENFORCE, res.livenessMode());
        verify(lifecycle).republishStreamConfig(cam.getId());
    }

    @Test
    @DisplayName("V180: nghi ngờ người nấp mặc định tắt; client cũ không gửi trường này thì giữ giá trị đang lưu")
    void tailgatingSwitchDefaultsOffAndIsKeptWhenOmitted() {
        Camera cam = camera(CameraType.RESTRICTED_AREA, AreaLevel.CONFIDENTIAL);
        assertFalse(service.get(cam.getId()).tailgatingAlertEnabled());
        assertEquals(false, service.edgePayload("CAM-T1").get("tailgating_alert_enabled"));

        CameraDetectionSettings saved = CameraDetectionSettingsService.defaultsFor(cam);
        saved.setTailgatingAlertEnabled(true);
        when(settingsRepository.findById(cam.getId())).thenReturn(Optional.of(saved));
        CameraDetectionSettingsResponse res = service.update(cam.getId(),
                new CameraDetectionSettingsRequest(true, true, true, true, true, true, LivenessMode.ENFORCE, null));

        assertTrue(res.tailgatingAlertEnabled());
        assertEquals(true, service.edgePayload("CAM-T1").get("tailgating_alert_enabled"));
    }

    @Test
    @DisplayName("V185: động vật / hoá trang mặc định bật; gửi false thì lưu và xuống edge; bỏ trống thì giữ giá trị đang lưu")
    void animalAndDisguisedSwitches() {
        Camera cam = camera(CameraType.RESTRICTED_AREA, AreaLevel.CONFIDENTIAL);
        CameraDetectionSettingsResponse def = service.get(cam.getId());
        assertTrue(def.animalAlertEnabled());
        assertTrue(def.disguisedAlertEnabled());

        CameraDetectionSettingsResponse off = service.update(cam.getId(), new CameraDetectionSettingsRequest(
                true, true, true, true, true, true, LivenessMode.ENFORCE, false, false, false));
        assertFalse(off.animalAlertEnabled());
        assertFalse(off.disguisedAlertEnabled());

        CameraDetectionSettings saved = CameraDetectionSettingsService.defaultsFor(cam);
        saved.setAnimalAlertEnabled(false);
        saved.setDisguisedAlertEnabled(false);
        when(settingsRepository.findById(cam.getId())).thenReturn(Optional.of(saved));
        assertEquals(false, service.edgePayload("CAM-T1").get("animal_alert_enabled"));
        assertEquals(false, service.edgePayload("CAM-T1").get("disguised_alert_enabled"));

        CameraDetectionSettingsResponse kept = service.update(cam.getId(),
                new CameraDetectionSettingsRequest(true, true, true, true, true, true, LivenessMode.ENFORCE, null));
        assertFalse(kept.animalAlertEnabled());
        assertFalse(kept.disguisedAlertEnabled());
    }

    @Test
    @DisplayName("V186: tắt \"Chạy AI\" thì được tắt cả ngày lẫn đêm; gửi xuống edge ai_enabled=false")
    void aiSwitchOffAllowsBothPeriodsOff() {
        Camera cam = camera(CameraType.RESTRICTED_AREA, AreaLevel.CONFIDENTIAL);
        assertTrue(service.get(cam.getId()).aiEnabled());

        CameraDetectionSettingsResponse off = service.update(cam.getId(), new CameraDetectionSettingsRequest(
                false, false, true, true, true, true, LivenessMode.ENFORCE, false, true, true, false));
        assertFalse(off.aiEnabled());
        assertFalse(off.dayEnabled());
        assertFalse(off.nightEnabled());

        CameraDetectionSettings saved = CameraDetectionSettingsService.defaultsFor(cam);
        saved.setAiEnabled(false);
        when(settingsRepository.findById(cam.getId())).thenReturn(Optional.of(saved));
        assertEquals(false, service.edgePayload("CAM-T1").get("ai_enabled"));

        // Client V185 không gửi aiEnabled -> giữ giá trị đang lưu (tắt), nên tắt cả hai khung vẫn hợp lệ
        CameraDetectionSettingsResponse kept = service.update(cam.getId(), new CameraDetectionSettingsRequest(
                false, false, true, true, true, true, LivenessMode.ENFORCE, false, true, true));
        assertFalse(kept.aiEnabled());
    }

    @Test
    @DisplayName("V186: tạo camera -> tạo dòng cài đặt theo preset; đã có dòng thì giữ nguyên")
    void createForNewCameraSeedsPresetOnce() {
        Camera pub = camera(CameraType.PUBLIC_AREA, AreaLevel.PUBLIC);
        when(settingsRepository.existsById(pub.getId())).thenReturn(false);
        service.createForNewCamera(pub);
        org.mockito.ArgumentCaptor<CameraDetectionSettings> captor =
                org.mockito.ArgumentCaptor.forClass(CameraDetectionSettings.class);
        verify(settingsRepository).save(captor.capture());
        CameraDetectionSettings seeded = captor.getValue();
        assertTrue(seeded.isAiEnabled());
        assertFalse(seeded.isDayEnabled());           // preset khu công cộng: chỉ chạy ban đêm
        assertTrue(seeded.isNightEnabled());
        assertFalse(seeded.isTailgatingAlertEnabled());
        assertNotNull(seeded.getUpdatedAt());

        Camera existing = camera(CameraType.RESTRICTED_AREA, AreaLevel.CONFIDENTIAL);
        when(settingsRepository.existsById(existing.getId())).thenReturn(true);
        service.createForNewCamera(existing);
        verify(settingsRepository, times(1)).save(any());
    }

    @Test
    @DisplayName("Không cho tắt cả ban ngày lẫn ban đêm")
    void rejectsNoActivePeriod() {
        Camera cam = camera(CameraType.RESTRICTED_AREA, null);
        assertThrows(IllegalArgumentException.class, () -> service.update(cam.getId(),
                new CameraDetectionSettingsRequest(false, false, true, true, true, true, LivenessMode.OFF, false)));
        verify(settingsRepository, never()).save(any());
    }

    @Test
    @DisplayName("Camera không tồn tại / đã xoá -> ERR_CAM_002")
    void unknownCamera() {
        UUID id = UUID.randomUUID();
        when(cameraRepository.findById(id)).thenReturn(Optional.empty());
        assertThrows(CameraException.class, () -> service.get(id));
    }

    @Test
    @DisplayName("Payload gửi edge: khoá snake_case, liveness chữ thường, kèm area_public cho phân quyền")
    void edgePayload() {
        Camera cam = camera(CameraType.RESTRICTED_AREA, AreaLevel.CONFIDENTIAL);
        CameraDetectionSettings saved = CameraDetectionSettingsService.defaultsFor(cam);
        saved.setSuspiciousMotionEnabled(false);
        saved.setLivenessMode(LivenessMode.ENFORCE);
        when(settingsRepository.findById(cam.getId())).thenReturn(Optional.of(saved));

        Map<String, Object> p = service.edgePayload("cam-t1");
        assertEquals(true, p.get("day_enabled"));
        assertEquals(false, p.get("suspicious_motion_enabled"));
        assertEquals("enforce", p.get("liveness_mode"));
        assertEquals(false, p.get("area_public"));
        assertEquals(false, p.get("tailgating_alert_enabled"));
        assertEquals(true, p.get("animal_alert_enabled"));
        assertEquals(true, p.get("disguised_alert_enabled"));
        assertEquals(true, p.get("ai_enabled"));
        assertEquals(12, p.size());
        assertNull(service.edgePayload("CAM-KHONG-CO"));
    }

    @Test
    @DisplayName("Audit reason ghi rõ từng mục cài đặt phát hiện đã thay đổi")
    void buildDetectionAuditReason_listsChangedFields() {
        Camera cam = camera(CameraType.RESTRICTED_AREA, AreaLevel.CONFIDENTIAL);
        CameraDetectionSettings before = CameraDetectionSettingsService.defaultsFor(cam);
        CameraDetectionSettings after = CameraDetectionSettingsService.defaultsFor(cam);
        after.setAiEnabled(false);
        after.setAnimalAlertEnabled(false);
        after.setLivenessMode(LivenessMode.OFF);

        String reason = CameraDetectionSettingsService.buildDetectionAuditReason(
                "CAM-0013",
                com.fa26se040.icss.dto.accesscontrol.snapshot.CameraDetectionSettingsAuditSnapshot.from("CAM-0013", before),
                com.fa26se040.icss.dto.accesscontrol.snapshot.CameraDetectionSettingsAuditSnapshot.from("CAM-0013", after)
        );
        assertTrue(reason.contains("Chạy AI (Bật → Tắt)"));
        assertTrue(reason.contains("Động vật (Bật → Tắt)"));
        assertTrue(reason.contains("Chống giả mạo ảnh in (Bật → Tắt)"));
    }
}
