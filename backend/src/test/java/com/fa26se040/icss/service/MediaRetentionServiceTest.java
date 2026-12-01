package com.fa26se040.icss.service;

import com.fa26se040.icss.entity.FaceData;
import com.fa26se040.icss.entity.SecurityIncident;
import com.fa26se040.icss.entity.User;
import com.fa26se040.icss.enums.ConfigKey;
import com.fa26se040.icss.enums.IncidentStatus;
import com.fa26se040.icss.repository.FaceDataRepository;
import com.fa26se040.icss.repository.SecurityIncidentRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class MediaRetentionServiceTest {

    @Mock
    private SecurityIncidentRepository incidentRepository;
    @Mock
    private FaceDataRepository faceDataRepository;
    @Mock
    private MinioStorageService minioStorageService;
    @Mock
    private SystemConfigService systemConfigService;
    @Mock
    private AiFaceCacheRefreshNotifier aiFaceCacheRefreshNotifier;

    private MediaRetentionService service;

    @BeforeEach
    void setUp() {
        service = new MediaRetentionService(
                incidentRepository, faceDataRepository, minioStorageService, systemConfigService);
        ReflectionTestUtils.setField(service, "aiFaceCacheRefreshNotifier", aiFaceCacheRefreshNotifier);
    }

    @Test
    @DisplayName("extractBucketObjectKey bóc đúng object key từ cả 3 dạng URL/key của MinIO và bỏ qua đường dẫn local")
    void extractBucketObjectKey_handlesAllSupportedFormats() {
        assertEquals("2026-12-01/CAM-01/snap.jpg",
                MinioStorageService.extractBucketObjectKey("security-evidence/2026-12-01/CAM-01/snap.jpg", "security-evidence"));
        assertEquals("2026-12-01/CAM-01/snap.jpg",
                MinioStorageService.extractBucketObjectKey("/api/media/security-evidence/2026-12-01/CAM-01/snap.jpg", "security-evidence"));
        assertEquals("2026-12-01/CAM-01/snap.jpg",
                MinioStorageService.extractBucketObjectKey("http://localhost:9000/security-evidence/2026-12-01/CAM-01/snap.jpg?X-Amz-Expires=60", "security-evidence"));
        assertNull(MinioStorageService.extractBucketObjectKey("C:\\evidence_snapshots\\snap.jpg", "security-evidence"));
    }

    @Test
    @DisplayName("Dọn ảnh sự cố quá hạn: xóa trên MinIO và set null image_url / evidence_image_url, giữ nguyên bản ghi sự cố")
    void purgeExpiredIncidentImages_clearsUrlsWhenMinioSucceeds() {
        OffsetDateTime now = OffsetDateTime.parse("2026-12-01T03:00:00+07:00");
        when(systemConfigService.getIntWithinBounds(ConfigKey.INCIDENT_IMAGE_RETENTION_DAYS)).thenReturn(90);

        UUID id = UUID.randomUUID();
        SecurityIncident oldIncident = SecurityIncident.builder()
                .id(id)
                .cameraCode("CAM-001")
                .building("TOA_ALPHA")
                .eventType("UNAUTHORIZED_PERSON")
                .status(IncidentStatus.RESOLVED_VERIFIED)
                .detectedAt(now.minusDays(95))
                .imageUrl("security-evidence/2026-08-25/CAM-001/snap.jpg")
                .evidenceImageUrl("/api/media/security-evidence/2026-08-25/CAM-001/evid.jpg")
                .build();

        when(incidentRepository.findIncidentsWithImagesBefore(eq(now.minusDays(90)), any()))
                .thenReturn(List.of(oldIncident));
        when(minioStorageService.deleteEvidenceObjectByUrl(oldIncident.getImageUrl())).thenReturn(true);
        when(minioStorageService.deleteEvidenceObjectByUrl(oldIncident.getEvidenceImageUrl())).thenReturn(true);
        when(incidentRepository.findById(id)).thenReturn(Optional.of(oldIncident));

        int cleaned = service.purgeExpiredIncidentImages(now);

        assertEquals(1, cleaned);
        assertNull(oldIncident.getImageUrl());
        assertNull(oldIncident.getEvidenceImageUrl());
        verify(incidentRepository).save(oldIncident);
        verify(incidentRepository, never()).delete(any(SecurityIncident.class));
        verify(incidentRepository, never()).deleteById(any());
    }

    @Test
    @DisplayName("Dọn ảnh sự cố: MinIO lỗi kết nối -> giữ lại cột URL trong DB để lần sau thử lại")
    void purgeExpiredIncidentImages_keepsUrlWhenMinioFails() {
        OffsetDateTime now = OffsetDateTime.parse("2026-12-01T03:00:00+07:00");
        when(systemConfigService.getIntWithinBounds(ConfigKey.INCIDENT_IMAGE_RETENTION_DAYS)).thenReturn(90);

        SecurityIncident oldIncident = SecurityIncident.builder()
                .id(UUID.randomUUID())
                .cameraCode("CAM-001")
                .building("TOA_ALPHA")
                .eventType("UNAUTHORIZED_PERSON")
                .detectedAt(now.minusDays(100))
                .imageUrl("security-evidence/2026-08-20/CAM-001/snap.jpg")
                .build();

        when(incidentRepository.findIncidentsWithImagesBefore(any(), any())).thenReturn(List.of(oldIncident));
        when(minioStorageService.deleteEvidenceObjectByUrl(any())).thenReturn(false);

        int cleaned = service.purgeExpiredIncidentImages(now);

        assertEquals(0, cleaned);
        assertNotNull(oldIncident.getImageUrl());
        verify(incidentRepository, never()).save(any());
    }

    @Test
    @DisplayName("Dọn ảnh khuôn mặt của tài khoản đã xóa mềm quá hạn -> xóa trên MinIO, xóa dòng face_data và báo AI làm mới cache")
    void purgeExpiredDeletedUserFaces_deletesMinioAndRowAndNotifiesAi() {
        OffsetDateTime now = OffsetDateTime.parse("2026-12-01T03:00:00+07:00");
        when(systemConfigService.getIntWithinBounds(ConfigKey.DELETED_USER_FACE_RETENTION_DAYS)).thenReturn(30);

        User softDeleted = User.builder()
                .id(UUID.randomUUID())
                .userCode("SV999")
                .deletedAt(now.minusDays(35))
                .isActive(false)
                .build();
        UUID faceId = UUID.randomUUID();
        FaceData face = FaceData.builder()
                .id(faceId)
                .user(softDeleted)
                .code("SV999")
                .imageFrontUrl("http://localhost:9000/face-profiles/SV999/SV999_front.jpg")
                .embeddingFront("[0.1,0.2]")
                .build();

        when(faceDataRepository.findExpiredDeletedUserFaces(eq(now.minusDays(30)), any()))
                .thenReturn(List.of(face));
        when(minioStorageService.deleteFaceImage("SV999")).thenReturn(true);
        when(faceDataRepository.existsById(faceId)).thenReturn(true);

        int deleted = service.purgeExpiredDeletedUserFaces(now);

        assertEquals(1, deleted);
        verify(minioStorageService).deleteFaceImage("SV999");
        verify(faceDataRepository).deleteById(faceId);
        verify(aiFaceCacheRefreshNotifier).notifyAfterCommit();
    }
}
