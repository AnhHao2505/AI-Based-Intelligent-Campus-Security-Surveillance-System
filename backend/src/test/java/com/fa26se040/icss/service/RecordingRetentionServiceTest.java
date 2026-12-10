package com.fa26se040.icss.service;

import com.fa26se040.icss.entity.CameraRecording;
import com.fa26se040.icss.entity.SecurityIncident;
import com.fa26se040.icss.enums.ConfigKey;
import com.fa26se040.icss.enums.IncidentStatus;
import com.fa26se040.icss.enums.RecordingStatus;
import com.fa26se040.icss.enums.RecordingStorageLocation;
import com.fa26se040.icss.enums.RecordingType;
import com.fa26se040.icss.repository.CameraRecordingRepository;
import io.minio.ListObjectsArgs;
import io.minio.MinioClient;
import io.minio.RemoveObjectArgs;
import io.minio.Result;
import io.minio.messages.Item;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.data.domain.Pageable;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * G1: job dọn video (RecordingRetentionService) với MinioClient giả: dòng DB quá hạn, file mồ côi, bằng chứng gắn sự cố
 * mở (không xoá), MinIO lỗi (giữ READY), sự cố đóng quá / chưa quá hạn, đổi cấu hình có hiệu lực ở lượt sau.
 */
class RecordingRetentionServiceTest {

    private static final String RECORDINGS = "camera-recordings";
    private static final String EVIDENCE = "security-evidence";
    private static final OffsetDateTime NOW = OffsetDateTime.of(2026, 12, 11, 12, 0, 0, 0, ZoneOffset.UTC);

    private CameraRecordingRepository repository;
    private MinioClient minioClient;
    private SystemConfigService config;
    private RecordingRetentionService service;

    @BeforeEach
    void setUp() {
        repository = mock(CameraRecordingRepository.class);
        minioClient = mock(MinioClient.class);
        config = mock(SystemConfigService.class);
        MinioStorageService storage = new MinioStorageService(minioClient);
        ReflectionTestUtils.setField(storage, "bucketRecordings", RECORDINGS);
        ReflectionTestUtils.setField(storage, "bucketEvidence", EVIDENCE);
        service = new RecordingRetentionService(repository, minioClient, storage, config);

        when(config.getDoubleWithinBounds(ConfigKey.RECORDING_RETENTION_HOURS)).thenReturn(0.5);
        when(config.getIntWithinBounds(ConfigKey.EVIDENCE_RETENTION_DAYS)).thenReturn(30);
        when(repository.findExpiredPeriodicRecordings(any(), any(Pageable.class))).thenReturn(List.of());
        when(repository.findExpiredEvidenceRecordings(any(), anyCollection(), any(Pageable.class))).thenReturn(List.of());
        when(minioClient.listObjects(any(ListObjectsArgs.class))).thenReturn(List.of());
    }

    // ------------------------------------------------------------------ helpers

    private static CameraRecording row(String key, RecordingType type, IncidentStatus incidentStatus, OffsetDateTime resolvedAt) {
        SecurityIncident incident = incidentStatus == null ? null : SecurityIncident.builder()
                .id(UUID.randomUUID()).status(incidentStatus).resolvedAt(resolvedAt).build();
        return CameraRecording.builder()
                .id(UUID.randomUUID())
                .cameraCode("CAM-001")
                .incident(incident)
                .recordingType(type)
                .storageLocation(RecordingStorageLocation.CLOUD_MINIO)
                .storageBucket(type == RecordingType.INCIDENT_EVIDENCE ? EVIDENCE : RECORDINGS)
                .storageKey(key)
                .filename("f.mp4")
                .startTime(NOW.minusDays(40))
                .endTime(NOW.minusDays(40))
                .durationSeconds(60)
                .fileSizeBytes(1L)
                .status(RecordingStatus.READY)
                .build();
    }

    private void stubFound(CameraRecording r) {
        when(repository.findById(r.getId())).thenReturn(Optional.of(r));
    }

    private Result<Item> listed(String key, OffsetDateTime lastModified) {
        Item item = mock(Item.class);
        when(item.objectName()).thenReturn(key);
        when(item.isDir()).thenReturn(false);
        when(item.lastModified()).thenReturn(ZonedDateTime.from(lastModified));
        return new Result<>(item);
    }

    private void bucketHas(String bucket, Result<Item>... objects) {
        when(minioClient.listObjects(any(ListObjectsArgs.class))).thenAnswer(inv -> {
            ListObjectsArgs args = inv.getArgument(0);
            return bucket.equals(args.bucket()) ? List.of(objects) : List.of();
        });
    }

    private List<String> removed() throws Exception {
        ArgumentCaptor<RemoveObjectArgs> captor = ArgumentCaptor.forClass(RemoveObjectArgs.class);
        verify(minioClient, org.mockito.Mockito.atLeast(0)).removeObject(captor.capture());
        return captor.getAllValues().stream().map(a -> a.bucket() + "/" + a.object()).toList();
    }

    // ------------------------------------------------------------------ dòng DB quá hạn

    @Test
    @DisplayName("Video định kỳ quá hạn có dòng DB: xoá video + ảnh .jpg cùng tên trên MinIO rồi mới đánh DELETED")
    void expiredPeriodicRow_deletesVideoAndThumbnail_thenMarksDeleted() throws Exception {
        CameraRecording r = row("CAM-001/2026/12/10/a.mp4", RecordingType.PERIODIC_SEGMENT, null, null);
        stubFound(r);
        when(repository.findExpiredPeriodicRecordings(any(), any(Pageable.class))).thenReturn(List.of(r));

        RecordingRetentionService.RunSummary summary = service.purge(NOW);

        assertEquals(List.of(RECORDINGS + "/CAM-001/2026/12/10/a.mp4", RECORDINGS + "/CAM-001/2026/12/10/a.jpg"), removed());
        assertEquals(RecordingStatus.DELETED, r.getStatus());
        verify(repository).save(r);
        assertEquals(1, summary.expiredDeleted());
        assertEquals(0, summary.expiredFailed());
    }

    @Test
    @DisplayName("MinIO lỗi khi xoá: giữ READY, không save, lần sau thử lại (xoá thành công thì mới DELETED)")
    void minioFailure_keepsReady_andRetriesNextRun() throws Exception {
        CameraRecording r = row("CAM-001/a.mp4", RecordingType.PERIODIC_SEGMENT, null, null);
        stubFound(r);
        when(repository.findExpiredPeriodicRecordings(any(), any(Pageable.class))).thenReturn(List.of(r));
        doThrow(new RuntimeException("MinIO down")).when(minioClient).removeObject(any(RemoveObjectArgs.class));

        RecordingRetentionService.RunSummary first = service.purge(NOW);

        assertEquals(RecordingStatus.READY, r.getStatus());
        verify(repository, never()).save(any());
        assertEquals(0, first.expiredDeleted());
        assertEquals(1, first.expiredFailed());

        doAnswer(inv -> null).when(minioClient).removeObject(any(RemoveObjectArgs.class));
        RecordingRetentionService.RunSummary second = service.purge(NOW.plusMinutes(10));

        assertEquals(RecordingStatus.DELETED, r.getStatus());
        assertEquals(1, second.expiredDeleted());
    }

    @Test
    @DisplayName("Ảnh .jpg xoá lỗi (video đã xoá): vẫn giữ READY để lần sau xoá lại cả hai")
    void thumbnailFailure_keepsReady() throws Exception {
        CameraRecording r = row("CAM-001/a.mp4", RecordingType.PERIODIC_SEGMENT, null, null);
        stubFound(r);
        when(repository.findExpiredPeriodicRecordings(any(), any(Pageable.class))).thenReturn(List.of(r));
        doAnswer(inv -> {
            RemoveObjectArgs args = inv.getArgument(0);
            if (args.object().endsWith(".jpg")) {
                throw new RuntimeException("jpg lỗi");
            }
            return null;
        }).when(minioClient).removeObject(any(RemoveObjectArgs.class));

        RecordingRetentionService.RunSummary summary = service.purge(NOW);

        assertEquals(RecordingStatus.READY, r.getStatus());
        assertEquals(1, summary.expiredFailed());
    }

    // ------------------------------------------------------------------ bằng chứng gắn sự cố

    @Test
    @DisplayName("Dòng gắn sự cố NEW / CLAIMED không bao giờ bị xoá, kể cả khi truy vấn lỡ trả về (chốt chặn cuối)")
    void openIncidentEvidence_neverDeleted() throws Exception {
        CameraRecording isNew = row("CAM-001/n.mp4", RecordingType.INCIDENT_EVIDENCE, IncidentStatus.NEW, null);
        CameraRecording claimed = row("CAM-001/c.mp4", RecordingType.INCIDENT_EVIDENCE, IncidentStatus.CLAIMED, null);
        CameraRecording closedNoResolvedAt = row("CAM-001/x.mp4", RecordingType.INCIDENT_EVIDENCE, IncidentStatus.RESOLVED_VERIFIED, null);
        when(repository.findExpiredEvidenceRecordings(any(), anyCollection(), any(Pageable.class)))
                .thenReturn(List.of(isNew, claimed, closedNoResolvedAt));

        RecordingRetentionService.RunSummary summary = service.purge(NOW);

        assertTrue(removed().isEmpty(), removed().toString());
        assertEquals(RecordingStatus.READY, isNew.getStatus());
        assertEquals(RecordingStatus.READY, claimed.getStatus());
        assertEquals(RecordingStatus.READY, closedNoResolvedAt.getStatus());
        assertEquals(3, summary.expiredKept());
        assertEquals(0, summary.expiredDeleted());
    }

    @Test
    @DisplayName("Sự cố đóng quá EVIDENCE_RETENTION_DAYS: truy vấn nhận mốc now - 30 ngày và chỉ nhận RESOLVED_*, video bị xoá")
    void closedIncidentPastRetention_deleted() throws Exception {
        CameraRecording r = row("CAM-001/e.mp4", RecordingType.INCIDENT_EVIDENCE, IncidentStatus.RESOLVED_DISMISSED, NOW.minusDays(31));
        stubFound(r);
        when(repository.findExpiredEvidenceRecordings(any(), anyCollection(), any(Pageable.class))).thenReturn(List.of(r));

        service.purge(NOW);

        ArgumentCaptor<OffsetDateTime> cutoff = ArgumentCaptor.forClass(OffsetDateTime.class);
        @SuppressWarnings("unchecked")
        ArgumentCaptor<Collection<IncidentStatus>> statuses = ArgumentCaptor.forClass(Collection.class);
        verify(repository).findExpiredEvidenceRecordings(cutoff.capture(), statuses.capture(), any(Pageable.class));
        assertEquals(NOW.minusDays(30), cutoff.getValue());
        assertEquals(List.of(IncidentStatus.RESOLVED_VERIFIED, IncidentStatus.RESOLVED_DISMISSED), List.copyOf(statuses.getValue()));
        assertEquals(List.of(EVIDENCE + "/CAM-001/e.mp4", EVIDENCE + "/CAM-001/e.jpg"), removed());
        assertEquals(RecordingStatus.DELETED, r.getStatus());
    }

    @Test
    @DisplayName("Sự cố đóng chưa quá hạn: truy vấn (theo mốc cutoff) không trả dòng nào -> không xoá gì")
    void closedIncidentWithinRetention_kept() throws Exception {
        RecordingRetentionService.RunSummary summary = service.purge(NOW);

        assertTrue(removed().isEmpty());
        assertEquals(0, summary.expiredDeleted());
        assertEquals(0, summary.expiredKept());
    }

    @Test
    @DisplayName("Đổi RECORDING_RETENTION_HOURS / EVIDENCE_RETENTION_DAYS: lượt sau dùng ngay mốc mới (đọc cấu hình mỗi lượt)")
    void configChange_appliesNextRun() {
        service.purge(NOW);
        when(config.getDoubleWithinBounds(ConfigKey.RECORDING_RETENTION_HOURS)).thenReturn(2.0);
        when(config.getIntWithinBounds(ConfigKey.EVIDENCE_RETENTION_DAYS)).thenReturn(7);
        service.purge(NOW);

        ArgumentCaptor<OffsetDateTime> periodic = ArgumentCaptor.forClass(OffsetDateTime.class);
        verify(repository, times(2)).findExpiredPeriodicRecordings(periodic.capture(), any(Pageable.class));
        assertEquals(List.of(NOW.minusMinutes(30), NOW.minusHours(2)), periodic.getAllValues());

        ArgumentCaptor<OffsetDateTime> evidence = ArgumentCaptor.forClass(OffsetDateTime.class);
        verify(repository, times(2)).findExpiredEvidenceRecordings(evidence.capture(), anyCollection(), any(Pageable.class));
        assertEquals(List.of(NOW.minusDays(30), NOW.minusDays(7)), evidence.getAllValues());
    }

    // ------------------------------------------------------------------ file mồ côi

    @Test
    @DisplayName("File mồ côi quá hạn trong camera-recordings và security-evidence bị xoá; file mới / có dòng DB / ảnh sự cố tham chiếu thì giữ")
    @SuppressWarnings("unchecked")
    void orphans_deletedWhenOldAndUnreferenced() throws Exception {
        OffsetDateTime old = NOW.minusDays(40);
        when(minioClient.listObjects(any(ListObjectsArgs.class))).thenAnswer(inv -> {
            ListObjectsArgs args = inv.getArgument(0);
            if (RECORDINGS.equals(args.bucket())) {
                return List.of(
                        listed("CAM-001/orphan.mp4", old),
                        listed("CAM-001/fresh.mp4", NOW.minusMinutes(5)),
                        listed("CAM-001/live.mp4", old),
                        listed("CAM-001/live.jpg", old));
            }
            return List.of(
                    listed("snap/orphan.jpg", old),
                    listed("snap/incident-image.jpg", old),
                    listed("CAM-001/open-incident.mp4", old),
                    listed("CAM-001/young.mp4", NOW.minusDays(2)));
        });
        when(repository.existsByStorageKeyAndStatusNot(eq("CAM-001/live.mp4"), eq(RecordingStatus.DELETED))).thenReturn(true);
        when(repository.existsIncidentImageReference("snap/incident-image.jpg")).thenReturn(true);
        when(repository.existsByStorageKeyAndIncident_StatusIn(eq("CAM-001/open-incident.mp4"), anyCollection())).thenReturn(true);

        RecordingRetentionService.RunSummary summary = service.purge(NOW);

        assertEquals(List.of(RECORDINGS + "/CAM-001/orphan.mp4", EVIDENCE + "/snap/orphan.jpg"), removed());
        assertEquals(2, summary.orphansDeleted());
        assertEquals(8, summary.orphansScanned());
        verify(repository, never()).existsIncidentImageReference("CAM-001/orphan.mp4");
    }

    @Test
    @DisplayName("Dòng đã DELETED mà file còn trên MinIO (ca đã thấy trên cloud) -> file là mồ côi, bị xoá khi quá hạn")
    @SuppressWarnings("unchecked")
    void deletedRowWithLeftoverFile_isOrphan() throws Exception {
        bucketHas(RECORDINGS, listed("CAM-001/left.mp4", NOW.minusDays(1)));
        when(repository.existsByStorageKeyAndStatusNot(anyString(), eq(RecordingStatus.DELETED))).thenReturn(false);

        RecordingRetentionService.RunSummary summary = service.purge(NOW);

        assertEquals(List.of(RECORDINGS + "/CAM-001/left.mp4"), removed());
        assertEquals(1, summary.orphansDeleted());
    }

    @Test
    @DisplayName("MinIO sập: sau 5 lỗi liên tiếp bỏ phần còn lại của lượt, không đánh DELETED dòng nào")
    void minioDown_abortsAfterConsecutiveFailures() throws Exception {
        List<CameraRecording> rows = new java.util.ArrayList<>();
        for (int i = 0; i < 8; i++) {
            CameraRecording r = row("CAM-001/" + i + ".mp4", RecordingType.PERIODIC_SEGMENT, null, null);
            stubFound(r);
            rows.add(r);
        }
        when(repository.findExpiredPeriodicRecordings(any(), any(Pageable.class))).thenReturn(rows);
        doThrow(new RuntimeException("MinIO down")).when(minioClient).removeObject(any(RemoveObjectArgs.class));

        RecordingRetentionService.RunSummary summary = service.purge(NOW);

        assertEquals(RecordingRetentionService.MAX_CONSECUTIVE_FAILURES, summary.expiredFailed());
        assertTrue(rows.stream().allMatch(r -> r.getStatus() == RecordingStatus.READY));
        verify(repository, never()).save(any());
    }
}
