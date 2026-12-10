package com.fa26se040.icss.service;

import com.fa26se040.icss.AbstractIntegrationTest;
import com.fa26se040.icss.entity.CameraRecording;
import com.fa26se040.icss.entity.SecurityIncident;
import com.fa26se040.icss.entity.User;
import com.fa26se040.icss.enums.ConfigKey;
import com.fa26se040.icss.enums.IncidentStatus;
import com.fa26se040.icss.enums.RecordingStatus;
import com.fa26se040.icss.enums.RecordingStorageLocation;
import com.fa26se040.icss.enums.RecordingType;
import com.fa26se040.icss.enums.Role;
import com.fa26se040.icss.repository.CameraRecordingRepository;
import com.fa26se040.icss.repository.SecurityIncidentRepository;
import com.fa26se040.icss.repository.UserRepository;
import io.minio.MinioClient;
import io.minio.RemoveObjectArgs;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.data.domain.PageRequest;
import org.springframework.security.crypto.password.PasswordEncoder;

import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.atLeast;
import static org.mockito.Mockito.verify;

/**
 * G1: câu truy vấn của job dọn video trên DB test thật + cả lượt dọn với MinioClient giả. Dòng test có end_time từ năm
 * 2000 (xếp đầu theo end_time tăng dần) nên không bị các dòng cũ của test khác chiếm hết giới hạn mỗi lượt.
 * EVIDENCE_RETENTION_DAYS được đổi qua SystemConfigService và trả về giá trị cũ sau test.
 */
class RecordingRetentionIntegrationTest extends AbstractIntegrationTest {

    @MockBean private MinioClient minioClient;

    @Autowired private RecordingRetentionService retentionService;
    @Autowired private CameraRecordingRepository recordingRepository;
    @Autowired private SecurityIncidentRepository incidentRepository;
    @Autowired private SystemConfigService systemConfigService;
    @Autowired private UserRepository userRepository;
    @Autowired private PasswordEncoder passwordEncoder;

    private String suffix;
    private User admin;
    private final List<UUID> recordingIds = new ArrayList<>();
    private final List<UUID> incidentIds = new ArrayList<>();
    private String originalEvidenceDays;

    @BeforeAll
    void createAdmin() {
        suffix = UUID.randomUUID().toString().substring(0, 8);
        admin = userRepository.save(User.builder()
                .email("rrt.ad." + suffix + "@fpt.edu.vn")
                .userCode("RRT-AD-" + suffix)
                .fullName("Test Recording Retention " + suffix)
                .password(passwordEncoder.encode("rrt-test-password-1"))
                .role(Role.ADMIN)
                .accessLevel(3)
                .isActive(true)
                .build());
        originalEvidenceDays = String.valueOf(systemConfigService.getIntWithinBounds(ConfigKey.EVIDENCE_RETENTION_DAYS));
    }

    @AfterAll
    void deactivateAdmin() {
        userRepository.findById(admin.getId()).ifPresent(u -> {
            u.setIsActive(false);
            userRepository.save(u);
        });
    }

    @BeforeEach
    void resetMinio() {
        clearInvocations(minioClient);
    }

    @AfterEach
    void cleanUp() {
        recordingRepository.deleteAllById(recordingIds);
        incidentRepository.deleteAllById(incidentIds);
        recordingIds.clear();
        incidentIds.clear();
        systemConfigService.update(ConfigKey.EVIDENCE_RETENTION_DAYS.getKey(), originalEvidenceDays, admin.getEmail());
    }

    // ------------------------------------------------------------------ helpers

    private SecurityIncident incident(IncidentStatus status, OffsetDateTime resolvedAt) {
        SecurityIncident saved = incidentRepository.save(SecurityIncident.builder()
                .cameraCode("CAM-RRT-" + suffix)
                .building("Tòa RRT")
                .eventType("UNAUTHORIZED_ACCESS")
                .detectedAt(OffsetDateTime.now().minusDays(60))
                .status(status)
                .resolvedAt(resolvedAt)
                .version(0)
                .build());
        incidentIds.add(saved.getId());
        return saved;
    }

    private CameraRecording recording(String name, RecordingType type, SecurityIncident incident, OffsetDateTime endTime,
                                      RecordingStorageLocation location) {
        CameraRecording saved = recordingRepository.save(CameraRecording.builder()
                .cameraCode("CAM-RRT-" + suffix)
                .incident(incident)
                .recordingType(type)
                .storageLocation(location)
                .storageBucket(type == RecordingType.INCIDENT_EVIDENCE ? "security-evidence" : "camera-recordings")
                .storageKey("RRT-" + suffix + "/" + name + ".mp4")
                .filename(name + ".mp4")
                .startTime(endTime.minusSeconds(60))
                .endTime(endTime)
                .durationSeconds(60)
                .fileSizeBytes(1024L)
                .status(RecordingStatus.READY)
                .build());
        recordingIds.add(saved.getId());
        return saved;
    }

    private CameraRecording recording(String name, RecordingType type, SecurityIncident incident, OffsetDateTime endTime) {
        return recording(name, type, incident, endTime, RecordingStorageLocation.CLOUD_MINIO);
    }

    private static OffsetDateTime ancient(int n) {
        return OffsetDateTime.parse("2000-01-01T00:00:00Z").plusMinutes(n);
    }

    private List<String> mine(List<CameraRecording> rows) {
        return rows.stream().map(CameraRecording::getStorageKey).filter(k -> k.startsWith("RRT-" + suffix + "/"))
                .map(k -> k.substring(("RRT-" + suffix + "/").length()).replace(".mp4", "")).sorted().toList();
    }

    private CameraRecording reload(CameraRecording r) {
        return recordingRepository.findById(r.getId()).orElseThrow();
    }

    private List<String> removedKeys() throws Exception {
        ArgumentCaptor<RemoveObjectArgs> captor = ArgumentCaptor.forClass(RemoveObjectArgs.class);
        verify(minioClient, atLeast(0)).removeObject(captor.capture());
        return captor.getAllValues().stream().map(RemoveObjectArgs::object).filter(k -> k.startsWith("RRT-" + suffix + "/")).toList();
    }

    // ------------------------------------------------------------------ truy vấn

    @Test
    @DisplayName("Truy vấn video bằng chứng: chỉ sự cố RESOLVED_* có resolved_at quá hạn; NEW / CLAIMED / chưa quá hạn / thiếu resolved_at / EDGE_LOCAL không được chọn")
    void evidenceQuery_selectsOnlyClosedIncidentsPastCutoff() {
        OffsetDateTime now = OffsetDateTime.now();
        OffsetDateTime cutoff = now.minusDays(30);
        recording("closed-old", RecordingType.INCIDENT_EVIDENCE, incident(IncidentStatus.RESOLVED_VERIFIED, now.minusDays(31)), ancient(1));
        recording("dismissed-old", RecordingType.INCIDENT_EVIDENCE, incident(IncidentStatus.RESOLVED_DISMISSED, now.minusDays(45)), ancient(2));
        recording("closed-recent", RecordingType.INCIDENT_EVIDENCE, incident(IncidentStatus.RESOLVED_VERIFIED, now.minusDays(29)), ancient(3));
        recording("new-old", RecordingType.INCIDENT_EVIDENCE, incident(IncidentStatus.NEW, null), ancient(4));
        recording("claimed-old", RecordingType.INCIDENT_EVIDENCE, incident(IncidentStatus.CLAIMED, null), ancient(5));
        recording("closed-no-resolved-at", RecordingType.INCIDENT_EVIDENCE, incident(IncidentStatus.RESOLVED_VERIFIED, null), ancient(6));
        recording("closed-old-edge", RecordingType.INCIDENT_EVIDENCE, incident(IncidentStatus.RESOLVED_VERIFIED, now.minusDays(40)), ancient(7),
                RecordingStorageLocation.EDGE_LOCAL);
        recording("unlinked-old", RecordingType.INCIDENT_EVIDENCE, null, ancient(8));
        recording("unlinked-recent", RecordingType.INCIDENT_EVIDENCE, null, now.minusDays(2));

        List<CameraRecording> rows = recordingRepository.findExpiredEvidenceRecordings(cutoff,
                List.of(IncidentStatus.RESOLVED_VERIFIED, IncidentStatus.RESOLVED_DISMISSED), PageRequest.of(0, 500));

        assertEquals(List.of("closed-old", "dismissed-old", "unlinked-old"), mine(rows));
    }

    @Test
    @DisplayName("Truy vấn video định kỳ: chỉ video không gắn sự cố, CLOUD_MINIO, READY, end_time trước mốc; video gắn sự cố không chịu RECORDING_RETENTION_HOURS")
    void periodicQuery_ignoresIncidentLinkedVideos() {
        OffsetDateTime now = OffsetDateTime.now();
        recording("periodic-old", RecordingType.PERIODIC_SEGMENT, null, ancient(1));
        recording("periodic-recent", RecordingType.PERIODIC_SEGMENT, null, now.minusMinutes(5));
        recording("periodic-edge", RecordingType.PERIODIC_SEGMENT, null, ancient(2), RecordingStorageLocation.EDGE_LOCAL);
        recording("evidence-open", RecordingType.INCIDENT_EVIDENCE, incident(IncidentStatus.NEW, null), ancient(3));
        recording("evidence-unlinked", RecordingType.INCIDENT_EVIDENCE, null, ancient(4));
        CameraRecording deleted = recording("periodic-deleted", RecordingType.PERIODIC_SEGMENT, null, ancient(5));
        deleted.setStatus(RecordingStatus.DELETED);
        recordingRepository.save(deleted);

        List<CameraRecording> rows = recordingRepository.findExpiredPeriodicRecordings(now.minusMinutes(30), PageRequest.of(0, 500));

        assertEquals(List.of("periodic-old"), mine(rows));
    }

    @Test
    @DisplayName("existsByStorageKey*: dòng chưa DELETED giữ object; dòng DELETED chỉ còn giữ khi sự cố NEW / CLAIMED")
    void referenceQueries() {
        CameraRecording live = recording("live", RecordingType.PERIODIC_SEGMENT, null, ancient(1));
        CameraRecording deletedOpen = recording("deleted-open", RecordingType.INCIDENT_EVIDENCE, incident(IncidentStatus.CLAIMED, null), ancient(2));
        deletedOpen.setStatus(RecordingStatus.DELETED);
        recordingRepository.save(deletedOpen);
        CameraRecording deletedClosed = recording("deleted-closed", RecordingType.INCIDENT_EVIDENCE,
                incident(IncidentStatus.RESOLVED_VERIFIED, OffsetDateTime.now().minusDays(1)), ancient(3));
        deletedClosed.setStatus(RecordingStatus.DELETED);
        recordingRepository.save(deletedClosed);
        List<IncidentStatus> open = List.of(IncidentStatus.NEW, IncidentStatus.CLAIMED);

        assertTrue(recordingRepository.existsByStorageKeyAndStatusNot(live.getStorageKey(), RecordingStatus.DELETED));
        assertFalse(recordingRepository.existsByStorageKeyAndStatusNot(deletedOpen.getStorageKey(), RecordingStatus.DELETED));
        assertTrue(recordingRepository.existsByStorageKeyAndIncident_StatusIn(deletedOpen.getStorageKey(), open));
        assertFalse(recordingRepository.existsByStorageKeyAndIncident_StatusIn(deletedClosed.getStorageKey(), open));
        assertFalse(recordingRepository.existsByStorageKeyAndIncident_StatusIn(live.getStorageKey(), open));
    }

    @Test
    @DisplayName("existsIncidentImageReference: ảnh sự cố (image_url / evidence_image_url) trỏ tới object thì được giữ")
    void incidentImageReference() {
        SecurityIncident withImages = incident(IncidentStatus.NEW, null);
        withImages.setImageUrl("http://minio:9000/security-evidence/snap-" + suffix + "/main.jpg");
        withImages.setEvidenceImageUrl("security-evidence/snap-" + suffix + "/evidence.jpg");
        incidentRepository.save(withImages);

        assertTrue(recordingRepository.existsIncidentImageReference("snap-" + suffix + "/main.jpg"));
        assertTrue(recordingRepository.existsIncidentImageReference("snap-" + suffix + "/evidence.jpg"));
        assertFalse(recordingRepository.existsIncidentImageReference("snap-" + suffix + "/other.jpg"));
    }

    // ------------------------------------------------------------------ cả lượt dọn

    @Test
    @DisplayName("Lượt dọn: video định kỳ + bằng chứng đóng quá hạn xoá (MinIO + DELETED); bằng chứng sự cố mở, đóng chưa quá hạn giữ nguyên READY")
    void purge_endToEnd() throws Exception {
        OffsetDateTime now = OffsetDateTime.now();
        CameraRecording periodic = recording("e2e-periodic", RecordingType.PERIODIC_SEGMENT, null, ancient(1));
        CameraRecording closedOld = recording("e2e-closed-old", RecordingType.INCIDENT_EVIDENCE,
                incident(IncidentStatus.RESOLVED_VERIFIED, now.minusDays(40)), ancient(2));
        CameraRecording closedRecent = recording("e2e-closed-recent", RecordingType.INCIDENT_EVIDENCE,
                incident(IncidentStatus.RESOLVED_VERIFIED, now.minusDays(3)), ancient(3));
        CameraRecording open = recording("e2e-open", RecordingType.INCIDENT_EVIDENCE, incident(IncidentStatus.NEW, null), ancient(4));
        CameraRecording claimed = recording("e2e-claimed", RecordingType.INCIDENT_EVIDENCE, incident(IncidentStatus.CLAIMED, null), ancient(5));

        retentionService.purge(now);

        assertEquals(RecordingStatus.DELETED, reload(periodic).getStatus());
        assertEquals(RecordingStatus.DELETED, reload(closedOld).getStatus());
        assertEquals(RecordingStatus.READY, reload(closedRecent).getStatus());
        assertEquals(RecordingStatus.READY, reload(open).getStatus());
        assertEquals(RecordingStatus.READY, reload(claimed).getStatus());
        assertEquals(List.of("RRT-" + suffix + "/e2e-periodic.mp4", "RRT-" + suffix + "/e2e-periodic.jpg",
                        "RRT-" + suffix + "/e2e-closed-old.mp4", "RRT-" + suffix + "/e2e-closed-old.jpg"),
                removedKeys());
    }

    @Test
    @DisplayName("Đổi EVIDENCE_RETENTION_DAYS trên màn Cấu hình: lượt sau áp ngay (đóng 10 ngày trước: giữ khi 30 ngày, xoá khi 7 ngày)")
    void purge_configChangeAppliesNextRun() throws Exception {
        OffsetDateTime now = OffsetDateTime.now();
        CameraRecording closed10Days = recording("cfg-closed-10d", RecordingType.INCIDENT_EVIDENCE,
                incident(IncidentStatus.RESOLVED_DISMISSED, now.minusDays(10)), ancient(1));

        systemConfigService.update(ConfigKey.EVIDENCE_RETENTION_DAYS.getKey(), "30", admin.getEmail());
        retentionService.purge(now);
        assertEquals(RecordingStatus.READY, reload(closed10Days).getStatus());
        assertTrue(removedKeys().isEmpty());

        systemConfigService.update(ConfigKey.EVIDENCE_RETENTION_DAYS.getKey(), "7", admin.getEmail());
        retentionService.purge(now);
        assertEquals(RecordingStatus.DELETED, reload(closed10Days).getStatus());
        assertEquals(List.of("RRT-" + suffix + "/cfg-closed-10d.mp4", "RRT-" + suffix + "/cfg-closed-10d.jpg"), removedKeys());
    }
}
