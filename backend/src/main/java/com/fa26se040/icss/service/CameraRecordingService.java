package com.fa26se040.icss.service;

import com.fa26se040.icss.dto.camera.RecordingCompletedEventDto;
import com.fa26se040.icss.dto.camera.RecordingVideoResponse;
import com.fa26se040.icss.entity.Camera;
import com.fa26se040.icss.entity.CameraRecording;
import com.fa26se040.icss.entity.SecurityIncident;
import com.fa26se040.icss.enums.RecordingStatus;
import com.fa26se040.icss.enums.RecordingStorageLocation;
import com.fa26se040.icss.enums.RecordingType;
import com.fa26se040.icss.exception.CameraErrorCode;
import com.fa26se040.icss.exception.CameraException;
import com.fa26se040.icss.repository.CameraRecordingRepository;
import com.fa26se040.icss.repository.CameraRepository;
import com.fa26se040.icss.repository.SecurityIncidentRepository;
import io.minio.Result;
import io.minio.messages.Item;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.io.ByteArrayResource;
import org.springframework.core.io.FileSystemResource;
import org.springframework.core.io.InputStreamResource;
import org.springframework.core.io.Resource;
import org.springframework.http.*;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.attribute.BasicFileAttributes;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;

@Slf4j
@Service
@RequiredArgsConstructor
@Transactional(readOnly = true)
public class CameraRecordingService {

    private final CameraRepository cameraRepository;
    private final CameraRecordingRepository cameraRecordingRepository;
    private final SecurityIncidentRepository securityIncidentRepository;
    private final MinioStorageService minioStorageService;

    @Value("${recording.storage.path:./recording}")
    private String recordingStoragePath;

    @Value("${recording.evidence.path:./evidence}")
    private String evidenceStoragePath;

    public Path getEffectiveRecordingPath() {
        return resolveEffectivePath(recordingStoragePath, "recording");
    }

    public Path getEffectiveEvidencePath() {
        return resolveEffectivePath(evidenceStoragePath, "evidence");
    }

    private Path resolveEffectivePath(String configuredPath, String folderName) {
        if (configuredPath != null && !configuredPath.isBlank()) {
            Path direct = Paths.get(configuredPath).normalize();
            if (direct.isAbsolute() && Files.exists(direct)) {
                return direct;
            }
        }
        Path repoPath = Paths.get(folderName).toAbsolutePath().normalize();
        if (Files.exists(repoPath)) {
            return repoPath;
        }
        if (configuredPath != null && !configuredPath.isBlank()) {
            Path direct = Paths.get(configuredPath).toAbsolutePath().normalize();
            if (Files.exists(direct)) {
                return direct;
            }
        }
        Path parentPath = Paths.get("..", folderName).toAbsolutePath().normalize();
        if (Files.exists(parentPath)) {
            return parentPath;
        }
        return Paths.get(configuredPath != null ? configuredPath : folderName).toAbsolutePath().normalize();
    }

    private static final ZoneId VIETNAM_ZONE = ZoneId.of("Asia/Ho_Chi_Minh");
    private static final long MAX_RANGE_CHUNK_BYTES = 4L * 1024 * 1024; // 4MB chunk cho disk fallback
    private static final long MAX_MINIO_RANGE_CHUNK_BYTES = 16L * 1024 * 1024; // 16MB streaming chunk cho MinIO (không buffer RAM)
    private static final List<DateTimeFormatter> DATE_TIME_FORMATTERS = List.of(
            DateTimeFormatter.ofPattern("dd-MM-yyyy - HH-mm-ss"),
            DateTimeFormatter.ofPattern("dd-MM-yyyy-HH-mm-ss"),
            DateTimeFormatter.ofPattern("dd_MM_yyyy_HH_mm_ss"),
            DateTimeFormatter.ofPattern("yyyy-MM-dd - HH-mm-ss"),
            DateTimeFormatter.ofPattern("yyyy-MM-dd_HH-mm-ss"),
            DateTimeFormatter.ofPattern("yyyyMMdd_HHmmss")
    );

    /**
     * Tiếp nhận và lưu trữ (Idempotent UPSERT) metadata video ghi hình hoàn tất từ Edge AI qua MQTT.
     * Đồng thời đánh dấu DELETED các phân đoạn cũ đã bị dọn dẹp theo chính sách xoay vòng.
     */
    @Transactional
    public CameraRecording ingestCompletedRecording(RecordingCompletedEventDto dto) {
        if (dto == null
                || dto.getCameraCode() == null || dto.getCameraCode().isBlank()
                || dto.getStorageKey() == null || dto.getStorageKey().isBlank()
                || dto.getDurationSeconds() == null || dto.getDurationSeconds() < 1
                || dto.getFileSizeBytes() == null || dto.getFileSizeBytes() <= 0) {
            throw new CameraException(CameraErrorCode.ERR_RECORDING_001);
        }

        String normCamCode = dto.getCameraCode().trim().toUpperCase();
        String storageKey = dto.getStorageKey().trim();
        String filename = (dto.getFilename() != null && !dto.getFilename().isBlank())
                ? dto.getFilename().trim()
                : extractFilename(storageKey);

        RecordingType recType = "INCIDENT_EVIDENCE".equalsIgnoreCase(dto.getRecordingType())
                ? RecordingType.INCIDENT_EVIDENCE
                : RecordingType.PERIODIC_SEGMENT;

        RecordingStorageLocation storageLocation = "EDGE_LOCAL".equalsIgnoreCase(dto.getStorageLocation())
                ? RecordingStorageLocation.EDGE_LOCAL
                : RecordingStorageLocation.CLOUD_MINIO;

        OffsetDateTime startTime = parseIsoOffsetDateTime(dto.getStartTime(), OffsetDateTime.now(VIETNAM_ZONE).minusSeconds(dto.getDurationSeconds()));
        OffsetDateTime endTime = parseIsoOffsetDateTime(dto.getEndTime(), startTime.plusSeconds(dto.getDurationSeconds()));

        Camera camera = cameraRepository != null
                ? cameraRepository.findByCameraCode(normCamCode).orElse(null)
                : null;

        SecurityIncident incident = resolveSecurityIncident(dto.getIncidentId(), dto.getEventId());

        CameraRecording entity = cameraRecordingRepository.findByStorageKey(storageKey)
                .orElseGet(CameraRecording::new);

        entity.setCamera(camera);
        entity.setCameraCode(normCamCode);
        entity.setIncident(incident);
        entity.setRecordingType(recType);
        entity.setStorageLocation(storageLocation);
        entity.setStorageBucket(dto.getStorageBucket());
        entity.setStorageKey(storageKey);
        entity.setFilename(filename);
        entity.setStartTime(startTime);
        entity.setEndTime(endTime);
        entity.setDurationSeconds(dto.getDurationSeconds());
        entity.setFileSizeBytes(dto.getFileSizeBytes());
        entity.setResolution(dto.getResolution() != null && !dto.getResolution().isBlank() ? dto.getResolution() : "854x480");
        entity.setFps(dto.getFps() != null && dto.getFps() > 0 ? dto.getFps() : 15.0);
        entity.setChecksumSha256(dto.getChecksumSha256());
        entity.setStatus(RecordingStatus.READY);

        CameraRecording saved = cameraRecordingRepository.save(entity);

        if (dto.getDeletedStorageKeys() != null && !dto.getDeletedStorageKeys().isEmpty()) {
            for (String expiredKey : dto.getDeletedStorageKeys()) {
                if (expiredKey == null || expiredKey.isBlank()) continue;
                cameraRecordingRepository.findByStorageKey(expiredKey.trim()).ifPresent(oldRec -> {
                    if (oldRec.getStatus() != RecordingStatus.DELETED) {
                        oldRec.setStatus(RecordingStatus.DELETED);
                        cameraRecordingRepository.save(oldRec);
                    }
                });
            }
        }

        log.info("💾 [CameraRecording] Đã lưu metadata video [{}] camera={} duration={}s size={}B",
                storageKey, normCamCode, saved.getDurationSeconds(), saved.getFileSizeBytes());
        return saved;
    }

    /**
     * Đánh dấu bản ghi video thành DELETED khi nhận thông báo xoá từ AI service theo storageKey.
     */
    @Transactional
    public void markRecordingDeletedByStorageKey(String storageKey) {
        if (storageKey == null || storageKey.isBlank()) return;
        cameraRecordingRepository.findByStorageKey(storageKey.trim()).ifPresent(oldRec -> {
            if (oldRec.getStatus() != RecordingStatus.DELETED) {
                oldRec.setStatus(RecordingStatus.DELETED);
                cameraRecordingRepository.save(oldRec);
                log.info("🗑️ [CameraRecording] Đã cập nhật trạng thái DELETED cho storageKey: {}", storageKey);
            }
        });
    }

    /**
     * Quản lý chuyển trạng thái vòng đời bản ghi video:
     * Hợp lệ: RECORDING -> READY, RECORDING -> DELETED, READY -> DELETED.
     */
    @Transactional
    public CameraRecording transitionRecordingStatus(UUID recordingId, RecordingStatus targetStatus) {
        if (recordingId == null || targetStatus == null) {
            throw new CameraException(CameraErrorCode.ERR_RECORDING_002);
        }

        CameraRecording recording = cameraRecordingRepository.findById(recordingId)
                .orElseThrow(() -> new CameraException(CameraErrorCode.ERR_RECORDING_001));

        RecordingStatus current = recording.getStatus();
        boolean valid = switch (current) {
            case RECORDING -> targetStatus == RecordingStatus.READY || targetStatus == RecordingStatus.DELETED;
            case READY -> targetStatus == RecordingStatus.DELETED;
            case DELETED -> false;
        };

        if (!valid) {
            throw new CameraException(CameraErrorCode.ERR_RECORDING_002);
        }

        recording.setStatus(targetStatus);
        return cameraRecordingRepository.save(recording);
    }

    /**
     * Liệt kê danh sách video:
     * 1. Ưu tiên đọc từ bảng CSDL camera_recordings (thời gian & thời lượng thực 100%).
     * 2. Tương thích ngược với các tệp cũ trên MinIO / ổ đĩa chưa được index vào CSDL.
     */
    public List<RecordingVideoResponse> listRecordings(
            String cameraCodeFilter,
            String keyword,
            String fromDateStr,
            String toDateStr
    ) {
        Map<String, Camera> cameraMap = cameraRepository.findAll().stream()
                .filter(c -> c.getCameraCode() != null)
                .collect(Collectors.toMap(
                        c -> c.getCameraCode().trim().toUpperCase(),
                        c -> c,
                        (existing, replacement) -> existing
                ));

        List<RecordingVideoResponse> results = new ArrayList<>();
        Set<String> seenKeys = new HashSet<>();

        // 1. Đọc từ CSDL camera_recordings (Primary Source of Truth: cả READY và RECORDING)
        if (cameraRecordingRepository != null) {
            List<CameraRecording> dbRecordings = cameraRecordingRepository.findAllByStatusInOrderByStartTimeDesc(
                    List.of(RecordingStatus.READY, RecordingStatus.RECORDING)
            );
            if (dbRecordings != null) {
                for (CameraRecording rec : dbRecordings) {
                    String dedupKey = rec.getCameraCode().toUpperCase() + ":" + rec.getFilename().toLowerCase();
                    seenKeys.add(dedupKey);
                    seenKeys.add(rec.getStorageKey());

                    if (cameraCodeFilter != null && !cameraCodeFilter.isBlank()
                            && !rec.getCameraCode().equalsIgnoreCase(cameraCodeFilter.trim())) {
                        continue;
                    }
                    if (!matchesDateRange(rec.getStartTime(), fromDateStr, toDateStr)) {
                        continue;
                    }

                    RecordingVideoResponse mapped = mapEntityToResponse(rec, cameraMap);
                    if (keyword != null && !keyword.isBlank() && !matchesKeyword(mapped, keyword)) {
                        continue;
                    }
                    results.add(mapped);
                }
            }
        }

        // 2. Tương thích ngược & quét các file đang ghi dở/chưa sync CSDL trên MinIO & ổ đĩa
        if (minioStorageService != null) {
            scanMinioBucket(minioStorageService.getRecordingsBucket(), false, cameraCodeFilter, keyword, fromDateStr, toDateStr, cameraMap, results, seenKeys);
            scanMinioBucket(minioStorageService.getEvidenceBucket(), true, cameraCodeFilter, keyword, fromDateStr, toDateStr, cameraMap, results, seenKeys);
        }

        scanDirectory(getEffectiveRecordingPath(), false, cameraCodeFilter, keyword, fromDateStr, toDateStr, cameraMap, results, seenKeys);
        scanDirectory(getEffectiveEvidencePath(), true, cameraCodeFilter, keyword, fromDateStr, toDateStr, cameraMap, results, seenKeys);

        results.sort((a, b) -> b.getStartTime().compareTo(a.getStartTime()));
        return results;
    }

    private record CameraLocationMeta(String cameraName, String areaName, String building, String floor) {
    }

    private static String normalizeFloorLabel(String rawFloor) {
        if (rawFloor == null || rawFloor.isBlank()) {
            return null;
        }
        String trimmed = rawFloor.trim();
        if (trimmed.regionMatches(true, 0, "tầng", 0, 4)) {
            return trimmed;
        }
        return "0".equals(trimmed) ? "Tầng Trệt" : "Tầng " + trimmed;
    }

    private CameraLocationMeta resolveCameraLocation(Camera cam, String cameraCode) {
        String cameraName = cam != null && cam.getName() != null ? cam.getName() : ("Camera " + cameraCode);
        String areaName = "Khuôn viên FPTU";
        if (cam != null) {
            if (cam.getCameraType() != null && "CORRIDOR".equalsIgnoreCase(cam.getCameraType().name())) {
                areaName = "Hành lang";
            } else if (cam.getName() != null && !cam.getName().equalsIgnoreCase(cameraCode)) {
                areaName = cam.getName();
            }
        }
        String building = (cam != null && cam.getMapBuilding() != null && !cam.getMapBuilding().isBlank())
                ? cam.getMapBuilding()
                : "Tòa nhà";
        String floor = (cam != null && cam.getMapFloorOrder() != null)
                ? (cam.getMapFloorOrder() == 0 ? "Tầng Trệt" : "Tầng " + cam.getMapFloorOrder())
                : "Tầng 1";
        try {
            if (cam != null && cam.getArea() != null) {
                if (cam.getArea().getName() != null && !cam.getArea().getName().isBlank()) {
                    areaName = cam.getArea().getName();
                }
                if (cam.getArea().getBuilding() != null && !cam.getArea().getBuilding().isBlank()) {
                    building = cam.getArea().getBuilding();
                }
                String areaFloor = normalizeFloorLabel(cam.getArea().getFloor());
                if (areaFloor != null) {
                    floor = areaFloor;
                }
            }
        } catch (Exception ignored) {
        }
        return new CameraLocationMeta(cameraName, areaName, building, floor);
    }

    private RecordingVideoResponse mapEntityToResponse(CameraRecording rec, Map<String, Camera> cameraMap) {
        String cameraCode = rec.getCameraCode().toUpperCase();
        Camera cam = rec.getCamera() != null ? rec.getCamera() : cameraMap.get(cameraCode);
        CameraLocationMeta loc = resolveCameraLocation(cam, cameraCode);
        String cameraName = loc.cameraName();
        String areaName = loc.areaName();
        String building = loc.building();
        String floor = loc.floor();

        boolean isIncident = rec.getRecordingType() == RecordingType.INCIDENT_EVIDENCE;
        boolean isMinio = rec.getStorageLocation() == RecordingStorageLocation.CLOUD_MINIO;
        boolean isUnderActiveRecording = rec.getStatus() == RecordingStatus.RECORDING;
        String status = isUnderActiveRecording ? "RECORDING" : "READY";

        String encodedKey = URLEncoder.encode(rec.getStorageKey(), StandardCharsets.UTF_8);
        String sourceParam;
        String storageDisplay;
        if (isMinio) {
            sourceParam = isIncident ? "&source=minio_evidence" : "&source=minio_recording";
            String bucket = rec.getStorageBucket() != null ? rec.getStorageBucket()
                    : (isIncident ? "security-evidence" : "camera-recordings");
            storageDisplay = "minio://" + bucket + "/" + rec.getStorageKey();
        } else {
            sourceParam = isIncident ? "&source=evidence" : "&source=recording";
            storageDisplay = rec.getStorageKey();
        }

        String streamUrl = "/api/cameras/recordings/stream?path=" + encodedKey + sourceParam;
        String downloadUrl = streamUrl + "&download=true";
        String thumbnailUrl = "/api/cameras/recordings/thumbnail?path=" + encodedKey + sourceParam;

        int durSec = rec.getDurationSeconds() != null ? rec.getDurationSeconds() : 0;
        if (isUnderActiveRecording && rec.getStartTime() != null) {
            long currentElapsed = Math.max(1, (System.currentTimeMillis() - rec.getStartTime().toInstant().toEpochMilli()) / 1000);
            durSec = (int) currentElapsed;
        }
        String durationDisplay = isUnderActiveRecording
                ? String.format("%02d:%02d (đang ghi)", durSec / 60, durSec % 60)
                : String.format("%02d:%02d (%ds)", durSec / 60, durSec % 60, durSec);
        long sizeBytes = rec.getFileSizeBytes() != null ? rec.getFileSizeBytes() : 0L;
        int fpsInt = rec.getFps() != null ? (int) Math.round(rec.getFps()) : 15;
        String resolutionDisplay = (rec.getResolution() != null ? rec.getResolution() : "854x480")
                + " (" + fpsInt + "fps)";

        String severity = null;
        try {
            if (rec.getIncident() != null && rec.getIncident().getSeverity() != null) {
                severity = rec.getIncident().getSeverity().name();
            } else if (isIncident) {
                severity = "HIGH";
            }
        } catch (Exception ignored) {
            if (isIncident) {
                severity = "HIGH";
            }
        }

        return RecordingVideoResponse.builder()
                .id(rec.getId() != null ? rec.getId().toString() : ("REC-" + cameraCode + "-" + rec.getStartTime().toEpochSecond()))
                .cameraId(cameraCode)
                .cameraName(cameraName)
                .areaName(areaName)
                .building(building)
                .floor(floor)
                .eventType(isIncident ? "SECURITY_EVENT" : "NORMAL_RECORDING")
                .eventTypeName(isIncident ? "Bằng chứng sự cố" : "Video định kỳ")
                .severity(severity)
                .startTime(rec.getStartTime())
                .endTime(isUnderActiveRecording ? OffsetDateTime.now(VIETNAM_ZONE) : rec.getEndTime())
                .duration(durationDisplay)
                .fileSize(formatFileSize(sizeBytes))
                .fileSizeBytes(sizeBytes)
                .resolution(resolutionDisplay)
                .format("MP4 (H.264 / AVC1)")
                .storagePath(storageDisplay)
                .relativePath(rec.getStorageKey())
                .videoUrl(streamUrl)
                .downloadUrl(downloadUrl)
                .thumbnailUrl(thumbnailUrl)
                .filename(rec.getFilename())
                .status(status)
                .notes(rec.getChecksumSha256() != null ? "SHA-256: " + rec.getChecksumSha256() : "Đã xác thực metadata từ Edge")
                .build();
    }

    private SecurityIncident resolveSecurityIncident(String incidentIdStr, String eventId) {
        if (securityIncidentRepository == null) return null;
        if (incidentIdStr != null && !incidentIdStr.isBlank()) {
            try {
                UUID uuid = UUID.fromString(incidentIdStr.trim());
                Optional<SecurityIncident> byUuid = securityIncidentRepository.findById(uuid);
                if (byUuid.isPresent()) return byUuid.get();
            } catch (IllegalArgumentException ignored) {
                Optional<SecurityIncident> byEvent = securityIncidentRepository.findByEventId(incidentIdStr.trim());
                if (byEvent.isPresent()) return byEvent.get();
            }
        }
        if (eventId != null && !eventId.isBlank()) {
            return securityIncidentRepository.findByEventId(eventId.trim()).orElse(null);
        }
        return null;
    }

    private OffsetDateTime parseIsoOffsetDateTime(String iso, OffsetDateTime fallback) {
        if (iso == null || iso.isBlank()) return fallback;
        try {
            return OffsetDateTime.parse(iso.trim());
        } catch (Exception e) {
            return fallback;
        }
    }

    private String extractFilename(String storageKey) {
        int idx = Math.max(storageKey.lastIndexOf('/'), storageKey.lastIndexOf('\\'));
        return idx >= 0 ? storageKey.substring(idx + 1) : storageKey;
    }

    private boolean matchesDateRange(OffsetDateTime startTime, String fromDateStr, String toDateStr) {
        if (startTime == null) return true;
        if (fromDateStr != null && !fromDateStr.isBlank()) {
            OffsetDateTime fromDate = OffsetDateTime.parse(fromDateStr + "T00:00:00+07:00");
            if (startTime.isBefore(fromDate)) return false;
        }
        if (toDateStr != null && !toDateStr.isBlank()) {
            OffsetDateTime toDate = OffsetDateTime.parse(toDateStr + "T23:59:59+07:00");
            if (startTime.isAfter(toDate)) return false;
        }
        return true;
    }

    private boolean matchesKeyword(RecordingVideoResponse r, String keyword) {
        String kw = keyword.toLowerCase().trim();
        return (r.getCameraId() != null && r.getCameraId().toLowerCase().contains(kw))
                || (r.getCameraName() != null && r.getCameraName().toLowerCase().contains(kw))
                || (r.getAreaName() != null && r.getAreaName().toLowerCase().contains(kw))
                || (r.getFilename() != null && r.getFilename().toLowerCase().contains(kw));
    }

    private static boolean isInProgressRecordingFilename(String name) {
        if (name == null) return true;
        String lower = name.toLowerCase();
        return lower.endsWith(".recording.mp4") || lower.startsWith("_recording_");
    }

    private void scanMinioBucket(
            String bucketName,
            boolean isEvidenceBucket,
            String cameraCodeFilter,
            String keyword,
            String fromDateStr,
            String toDateStr,
            Map<String, Camera> cameraMap,
            List<RecordingVideoResponse> results,
            Set<String> seenKeys
    ) {
        if (minioStorageService == null || bucketName == null) return;
        try {
            Iterable<Result<Item>> objects = minioStorageService.listObjects(bucketName, "", true);
            if (objects == null) return;

            for (Result<Item> result : objects) {
                try {
                    Item item = result.get();
                    if (item.isDir()) continue;
                    String objectName = item.objectName();
                    if (objectName == null || !objectName.toLowerCase().endsWith(".mp4")) continue;
                    if (seenKeys.contains(objectName)) continue;

                    String[] parts = objectName.split("/");
                    String cameraCode = "CAM-UNKNOWN";
                    String filename = parts[parts.length - 1];
                    if (isInProgressRecordingFilename(filename)) continue;

                    if (parts.length > 1) {
                        cameraCode = (parts[0].equalsIgnoreCase("recordings") || parts[0].equalsIgnoreCase("evidence"))
                                ? (parts.length > 2 ? parts[1] : "CAM-UNKNOWN")
                                : parts[0];
                    }

                    if (cameraCodeFilter != null && !cameraCodeFilter.isBlank()
                            && !cameraCode.equalsIgnoreCase(cameraCodeFilter.trim())) {
                        continue;
                    }

                    String dedupKey = cameraCode.toUpperCase() + ":" + filename.toLowerCase();
                    if (!seenKeys.add(dedupKey)) continue;

                    long fileSizeBytes = item.size();
                    boolean isIncidentVideo = isEvidenceBucket || filename.toLowerCase().startsWith("incident");

                    OffsetDateTime lastModified = item.lastModified() != null ? item.lastModified().toOffsetDateTime() : OffsetDateTime.now(VIETNAM_ZONE);
                    OffsetDateTime startTime = parseStartTimeFromFilename(filename, lastModified);
                    long diffSec = (lastModified.toInstant().toEpochMilli() - startTime.toInstant().toEpochMilli()) / 1000;
                    long durationSeconds;
                    if (diffSec >= 5 && diffSec <= 7200) {
                        durationSeconds = diffSec;
                    } else if (fileSizeBytes > 0) {
                        long rateBytesPerSec = isIncidentVideo ? (120L * 1024) : (275L * 1024);
                        durationSeconds = Math.max(5, Math.round((double) fileSizeBytes / rateBytesPerSec));
                    } else {
                        durationSeconds = 60;
                    }
                    OffsetDateTime endTime = startTime.plusSeconds(durationSeconds);

                    if (!matchesDateRange(startTime, fromDateStr, toDateStr)) continue;

                    Camera cam = cameraMap.get(cameraCode.toUpperCase());
                    CameraLocationMeta loc = resolveCameraLocation(cam, cameraCode);
                    String cameraName = loc.cameraName();
                    String areaName = loc.areaName();
                    String building = loc.building();
                    String floor = loc.floor();

                    if (keyword != null && !keyword.isBlank()) {
                        String kw = keyword.toLowerCase().trim();
                        boolean matches = cameraCode.toLowerCase().contains(kw)
                                || cameraName.toLowerCase().contains(kw)
                                || areaName.toLowerCase().contains(kw)
                                || filename.toLowerCase().contains(kw);
                        if (!matches) continue;
                    }

                    String encodedRelPath = URLEncoder.encode(objectName, StandardCharsets.UTF_8);
                    String sourceParam = isEvidenceBucket ? "&source=minio_evidence" : "&source=minio_recording";
                    String streamUrl = "/api/cameras/recordings/stream?path=" + encodedRelPath + sourceParam;
                    String downloadUrl = streamUrl + "&download=true";
                    String thumbnailUrl = "/api/cameras/recordings/thumbnail?path=" + encodedRelPath + sourceParam;

                    String formattedSize = formatFileSize(fileSizeBytes);
                    String durationDisplay = String.format("%02d:%02d (%ds)", durationSeconds / 60, durationSeconds % 60, durationSeconds);
                    String eventType = isIncidentVideo ? "SECURITY_EVENT" : "NORMAL_RECORDING";
                    String eventTypeName = isIncidentVideo ? "Sự cố an ninh (Incident Evidence - MinIO)" : "Video định kỳ (MinIO)";
                    String severity = isIncidentVideo ? "CRITICAL" : null;
                    String notes = "Video lưu tại MinIO Object Storage (bucket: " + bucketName + ").";
                    String idPrefix = isIncidentVideo ? "EVD-MINIO-" : "REC-MINIO-";

                    RecordingVideoResponse rec = RecordingVideoResponse.builder()
                            .id(idPrefix + cameraCode + "-" + startTime.toEpochSecond())
                            .cameraId(cameraCode)
                            .cameraName(cameraName)
                            .areaName(areaName)
                            .building(building)
                            .floor(floor)
                            .eventType(eventType)
                            .eventTypeName(eventTypeName)
                            .severity(severity)
                            .startTime(startTime)
                            .endTime(endTime)
                            .duration(durationDisplay)
                            .fileSize(formattedSize)
                            .fileSizeBytes(fileSizeBytes)
                            .resolution("854x480 (480p 15fps)")
                            .format("MP4 (H.264 / AVC1)")
                            .storagePath("minio://" + bucketName + "/" + objectName)
                            .relativePath(objectName)
                            .videoUrl(streamUrl)
                            .downloadUrl(downloadUrl)
                            .thumbnailUrl(thumbnailUrl)
                            .filename(filename)
                            .notes(notes)
                            .build();

                    results.add(rec);
                } catch (Exception ex) {
                    log.warn("⚠️ Bỏ qua object MinIO: {}", ex.getMessage());
                }
            }
        } catch (Exception e) {
            log.warn("⚠️ Không thể quét MinIO bucket {}: {}", bucketName, e.getMessage());
        }
    }

    private void scanDirectory(
            String dirPathStr,
            boolean isEvidenceFolder,
            String cameraCodeFilter,
            String keyword,
            String fromDateStr,
            String toDateStr,
            Map<String, Camera> cameraMap,
            List<RecordingVideoResponse> results,
            Set<String> seenKeys
    ) {
        Path baseDirPath = resolveEffectivePath(dirPathStr, isEvidenceFolder ? "evidence" : "recording");
        scanDirectory(baseDirPath, isEvidenceFolder, cameraCodeFilter, keyword, fromDateStr, toDateStr, cameraMap, results, seenKeys);
    }

    private void scanDirectory(
            Path baseDirPath,
            boolean isEvidenceFolder,
            String cameraCodeFilter,
            String keyword,
            String fromDateStr,
            String toDateStr,
            Map<String, Camera> cameraMap,
            List<RecordingVideoResponse> results,
            Set<String> seenKeys
    ) {
        if (baseDirPath == null) return;
        if (!Files.exists(baseDirPath)) {
            try {
                Files.createDirectories(baseDirPath);
            } catch (IOException e) {
                return;
            }
        }

        try (Stream<Path> stream = Files.walk(baseDirPath)) {
            List<Path> videoFiles = stream
                    .filter(Files::isRegularFile)
                    .filter(p -> p.toString().toLowerCase().endsWith(".mp4"))
                    .toList();

            for (Path filePath : videoFiles) {
                try {
                    Path relativePath = baseDirPath.relativize(filePath);
                    String relPathStr = relativePath.toString().replace('\\', '/');
                    if (seenKeys.contains(relPathStr)) continue;

                    String cameraCode = "CAM-UNKNOWN";
                    if (relativePath.getNameCount() > 1) {
                        cameraCode = relativePath.getName(0).toString();
                    }

                    if (cameraCodeFilter != null && !cameraCodeFilter.isBlank()
                            && !cameraCode.equalsIgnoreCase(cameraCodeFilter.trim())) {
                        continue;
                    }

                    String filename = filePath.getFileName().toString();
                    String dedupKey = cameraCode.toUpperCase() + ":" + filename.toLowerCase();
                    if (!seenKeys.add(dedupKey)) continue;

                    long fileSizeBytes = Files.size(filePath);
                    BasicFileAttributes attrs = Files.readAttributes(filePath, BasicFileAttributes.class);

                    boolean isIncidentVideo = isEvidenceFolder || filename.toLowerCase().startsWith("incident");

                    OffsetDateTime startTime = parseStartTime(filename, attrs);
                    long nowMillis = System.currentTimeMillis();
                    long modifiedMillis = attrs.lastModifiedTime().toMillis();
                    long diffSec = (modifiedMillis - startTime.toInstant().toEpochMilli()) / 1000;

                    boolean isUnderActiveRecording = isInProgressRecordingFilename(filename)
                            || ((nowMillis - modifiedMillis) <= 30_000L);

                    long durationSeconds;
                    if (diffSec >= 1 && diffSec <= 7200) {
                        durationSeconds = diffSec;
                    } else if (fileSizeBytes > 0) {
                        long rateBytesPerSec = isIncidentVideo ? (120L * 1024) : (275L * 1024);
                        durationSeconds = Math.max(1, Math.round((double) fileSizeBytes / rateBytesPerSec));
                    } else {
                        durationSeconds = Math.max(1, (nowMillis - startTime.toInstant().toEpochMilli()) / 1000);
                    }
                    OffsetDateTime endTime = isUnderActiveRecording
                            ? OffsetDateTime.now(VIETNAM_ZONE)
                            : startTime.plusSeconds(durationSeconds);

                    if (!matchesDateRange(startTime, fromDateStr, toDateStr)) continue;

                    Camera cam = cameraMap.get(cameraCode.toUpperCase());
                    CameraLocationMeta loc = resolveCameraLocation(cam, cameraCode);
                    String cameraName = loc.cameraName();
                    String areaName = loc.areaName();
                    String building = loc.building();
                    String floor = loc.floor();

                    if (keyword != null && !keyword.isBlank()) {
                        String kw = keyword.toLowerCase().trim();
                        boolean matches = cameraCode.toLowerCase().contains(kw)
                                || cameraName.toLowerCase().contains(kw)
                                || areaName.toLowerCase().contains(kw)
                                || filename.toLowerCase().contains(kw);
                        if (!matches) continue;
                    }

                    String encodedRelPath = URLEncoder.encode(relPathStr, StandardCharsets.UTF_8);
                    String sourceParam = isEvidenceFolder ? "&source=evidence" : "&source=recording";
                    String streamUrl = "/api/cameras/recordings/stream?path=" + encodedRelPath + sourceParam;
                    String downloadUrl = streamUrl + "&download=true";
                    String thumbnailUrl = "/api/cameras/recordings/thumbnail?path=" + encodedRelPath + sourceParam;

                    String formattedSize = formatFileSize(fileSizeBytes);
                    String durationDisplay = isUnderActiveRecording
                            ? String.format("%02d:%02d (đang ghi)", durationSeconds / 60, durationSeconds % 60)
                            : String.format("%02d:%02d (%ds)", durationSeconds / 60, durationSeconds % 60, durationSeconds);

                    String eventType = isIncidentVideo ? "SECURITY_EVENT" : "NORMAL_RECORDING";
                    String eventTypeName = isIncidentVideo ? "Sự cố an ninh (Incident Evidence)" : "Video định kỳ";
                    String severity = isIncidentVideo ? "CRITICAL" : null;
                    String notes = isIncidentVideo
                            ? "Video ghi lại bằng chứng sự cố an ninh từ khi phát hiện tới khi Bảo vệ 'Xác nhận đã xem' (lưu tại evidence/)."
                            : "Video định kỳ chuẩn xác lưu tại ổ đĩa hệ thống (lưu tại recording/).";
                    String idPrefix = isIncidentVideo ? "EVD-" : "REC-";
                    String status = isUnderActiveRecording ? "RECORDING" : "READY";

                    RecordingVideoResponse rec = RecordingVideoResponse.builder()
                            .id(idPrefix + cameraCode + "-" + startTime.toEpochSecond())
                            .cameraId(cameraCode)
                            .cameraName(cameraName)
                            .areaName(areaName)
                            .building(building)
                            .floor(floor)
                            .eventType(eventType)
                            .eventTypeName(eventTypeName)
                            .severity(severity)
                            .startTime(startTime)
                            .endTime(endTime)
                            .duration(durationDisplay)
                            .fileSize(formattedSize)
                            .fileSizeBytes(fileSizeBytes)
                            .resolution("854x480 (480p 15fps)")
                            .format("MP4 (H.264 / AVC1)")
                            .storagePath(filePath.toAbsolutePath().toString())
                            .relativePath(relPathStr)
                            .videoUrl(streamUrl)
                            .downloadUrl(downloadUrl)
                            .thumbnailUrl(thumbnailUrl)
                            .filename(filename)
                            .status(status)
                            .notes(notes)
                            .build();

                    results.add(rec);
                } catch (Exception ex) {
                    log.warn("⚠️ Bỏ qua file không đọc được {}: {}", filePath, ex.getMessage());
                }
            }
        } catch (IOException e) {
            log.error("❌ Lỗi khi duyệt thư mục {}: {}", baseDirPath, e.getMessage());
        }
    }

    /**
     * Trả về Stream Video hỗ trợ HTTP Range (206 Partial Content) chuẩn cho thẻ <video> HTML5.
     * Hỗ trợ tìm kiếm tệp ở MinIO và cả ổ đĩa cục bộ.
     */
    public ResponseEntity<Resource> streamVideo(String relativePathStr, String source, HttpHeaders headers, boolean download) throws IOException {
        if (relativePathStr == null || relativePathStr.isBlank()
                || relativePathStr.contains("..")
                || relativePathStr.startsWith("/")
                || relativePathStr.startsWith("\\")
                || relativePathStr.matches("^[A-Za-z]:.*")
                || !relativePathStr.toLowerCase().endsWith(".mp4")) {
            log.warn("🚨 Từ chối truy cập đường dẫn không hợp lệ hoặc chứa ký tự nguy hiểm: {}", relativePathStr);
            return ResponseEntity.status(HttpStatus.BAD_REQUEST).build();
        }

        // 1. Kiểm tra nếu video được lưu tại MinIO
        if (source != null && source.startsWith("minio") && minioStorageService != null) {
            String bucket = source.contains("evidence")
                    ? minioStorageService.getEvidenceBucket()
                    : minioStorageService.getRecordingsBucket();
            try {
                var statOpt = minioStorageService.statObject(bucket, relativePathStr);
                if (statOpt.isPresent()) {
                    var stat = statOpt.get();
                    long totalLength = stat.size();
                    String filename = relativePathStr.contains("/") ? relativePathStr.substring(relativePathStr.lastIndexOf("/") + 1) : relativePathStr;

                    if (download) {
                        InputStream inputStream = minioStorageService.getObject(bucket, relativePathStr);
                        Resource resource = new InputStreamResource(inputStream) {
                            @Override
                            public long contentLength() {
                                return totalLength;
                            }
                        };
                        return ResponseEntity.ok()
                                .header(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=\"" + filename + "\"")
                                .contentType(MediaType.valueOf("video/mp4"))
                                .contentLength(totalLength)
                                .body(resource);
                    }

                    List<HttpRange> ranges = headers != null ? headers.getRange() : Collections.emptyList();
                    if (!ranges.isEmpty() && totalLength > 0) {
                        HttpRange range = ranges.get(0);
                        long start = range.getRangeStart(totalLength);
                        long end = range.getRangeEnd(totalLength);
                        if (end - start + 1 > MAX_MINIO_RANGE_CHUNK_BYTES) {
                            end = start + MAX_MINIO_RANGE_CHUNK_BYTES - 1;
                        }
                        long rangeLength = end - start + 1;

                        // Stream trực tiếp từ MinIO xuống client thay vì readAllBytes() vào RAM
                        InputStream rangeStream = minioStorageService.getObject(bucket, relativePathStr, start, rangeLength);
                        Resource rangeResource = new InputStreamResource(rangeStream) {
                            @Override
                            public long contentLength() {
                                return rangeLength;
                            }
                        };

                        return ResponseEntity.status(HttpStatus.PARTIAL_CONTENT)
                                .contentType(MediaType.valueOf("video/mp4"))
                                .header(HttpHeaders.ACCEPT_RANGES, "bytes")
                                .header(HttpHeaders.CONTENT_RANGE, "bytes " + start + "-" + end + "/" + totalLength)
                                .contentLength(rangeLength)
                                .body(rangeResource);
                    }

                    InputStream inputStream = minioStorageService.getObject(bucket, relativePathStr);
                    Resource resource = new InputStreamResource(inputStream) {
                        @Override
                        public long contentLength() {
                            return totalLength;
                        }
                    };
                    return ResponseEntity.ok()
                            .contentType(MediaType.valueOf("video/mp4"))
                            .header(HttpHeaders.ACCEPT_RANGES, "bytes")
                            .contentLength(totalLength)
                            .body(resource);
                }
            } catch (Exception e) {
                log.error("❌ Lỗi stream video từ MinIO bucket {} object {}: {}", bucket, relativePathStr, e.getMessage());
            }
        }

        // 2. Fallback đọc từ đĩa cục bộ
        Path recBasePath = getEffectiveRecordingPath();
        Path evdBasePath = getEffectiveEvidencePath();

        Path targetPath;
        if ("evidence".equalsIgnoreCase(source)) {
            targetPath = evdBasePath.resolve(relativePathStr).normalize();
            if (!Files.exists(targetPath) || !targetPath.startsWith(evdBasePath)) {
                targetPath = recBasePath.resolve(relativePathStr).normalize();
            }
        } else {
            targetPath = recBasePath.resolve(relativePathStr).normalize();
            if (!Files.exists(targetPath) || !targetPath.startsWith(recBasePath)) {
                targetPath = evdBasePath.resolve(relativePathStr).normalize();
            }
        }

        if (!targetPath.startsWith(recBasePath) && !targetPath.startsWith(evdBasePath)) {
            log.warn("🚨 Từ chối truy cập đường dẫn bất thường: {}", relativePathStr);
            return ResponseEntity.status(HttpStatus.FORBIDDEN).build();
        }

        File file = targetPath.toFile();
        if (!file.exists() || !file.isFile()) {
            return ResponseEntity.status(HttpStatus.NOT_FOUND).build();
        }

        Resource resource = new FileSystemResource(file);
        long contentLength = file.length();

        if (download) {
            return ResponseEntity.ok()
                    .header(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=\"" + file.getName() + "\"")
                    .contentType(MediaType.valueOf("video/mp4"))
                    .contentLength(contentLength)
                    .body(resource);
        }

        List<HttpRange> ranges = headers != null ? headers.getRange() : Collections.emptyList();
        if (!ranges.isEmpty() && contentLength > 0) {
            HttpRange range = ranges.get(0);
            long start = range.getRangeStart(contentLength);
            long end = range.getRangeEnd(contentLength);
            if (end - start + 1 > MAX_RANGE_CHUNK_BYTES) {
                end = start + MAX_RANGE_CHUNK_BYTES - 1;
            }
            long rangeLength = end - start + 1;

            byte[] data = new byte[(int) rangeLength];
            int readBytes;
            try (java.io.RandomAccessFile raf = new java.io.RandomAccessFile(file, "r")) {
                raf.seek(start);
                readBytes = raf.read(data, 0, (int) rangeLength);
            }
            if (readBytes < 0) {
                readBytes = 0;
            }
            if (readBytes < data.length) {
                data = Arrays.copyOf(data, readBytes);
            }
            long actualEnd = start + Math.max(0, data.length - 1);

            return ResponseEntity.status(HttpStatus.PARTIAL_CONTENT)
                    .contentType(MediaType.valueOf("video/mp4"))
                    .header(HttpHeaders.ACCEPT_RANGES, "bytes")
                    .header(HttpHeaders.CONTENT_RANGE, "bytes " + start + "-" + actualEnd + "/" + contentLength)
                    .contentLength(data.length)
                    .body(new ByteArrayResource(data));
        }

        return ResponseEntity.ok()
                .contentType(MediaType.valueOf("video/mp4"))
                .header(HttpHeaders.ACCEPT_RANGES, "bytes")
                .contentLength(contentLength)
                .body(resource);
    }

    /**
     * Phục vụ ảnh thu nhỏ (khung hình đầu tiên) của video ghi hình từ MinIO hoặc đĩa cục bộ.
     */
    public ResponseEntity<Resource> getThumbnail(String relativePathStr, String source) throws IOException {
        if (relativePathStr == null || relativePathStr.isBlank()
                || relativePathStr.contains("..")
                || relativePathStr.startsWith("/")
                || relativePathStr.startsWith("\\")
                || relativePathStr.matches("^[A-Za-z]:.*")) {
            log.warn("🚨 Từ chối truy cập đường dẫn thumbnail không hợp lệ: {}", relativePathStr);
            return ResponseEntity.status(HttpStatus.BAD_REQUEST).build();
        }

        String thumbPathStr = relativePathStr;
        if (thumbPathStr.toLowerCase().endsWith(".mp4")) {
            thumbPathStr = thumbPathStr.substring(0, thumbPathStr.length() - 4) + ".jpg";
        } else if (!thumbPathStr.toLowerCase().endsWith(".jpg")) {
            thumbPathStr = thumbPathStr + ".jpg";
        }

        // 1. Kiểm tra MinIO
        if (source != null && source.startsWith("minio") && minioStorageService != null) {
            String primaryBucket = source.contains("evidence")
                    ? minioStorageService.getEvidenceBucket()
                    : minioStorageService.getRecordingsBucket();
            String fallbackBucket = (primaryBucket != null && primaryBucket.equals(minioStorageService.getEvidenceBucket()))
                    ? minioStorageService.getRecordingsBucket()
                    : minioStorageService.getEvidenceBucket();

            try {
                if (minioStorageService.statObject(primaryBucket, thumbPathStr).isPresent()) {
                    InputStream is = minioStorageService.getObject(primaryBucket, thumbPathStr);
                    return ResponseEntity.ok()
                            .contentType(MediaType.IMAGE_JPEG)
                            .header(HttpHeaders.CACHE_CONTROL, "public, max-age=86400")
                            .body(new InputStreamResource(is));
                }
                if (minioStorageService.statObject(fallbackBucket, thumbPathStr).isPresent()) {
                    InputStream is = minioStorageService.getObject(fallbackBucket, thumbPathStr);
                    return ResponseEntity.ok()
                            .contentType(MediaType.IMAGE_JPEG)
                            .header(HttpHeaders.CACHE_CONTROL, "public, max-age=86400")
                            .body(new InputStreamResource(is));
                }
            } catch (Exception e) {
                log.debug("Không tìm thấy thumbnail trên MinIO {}: {}", thumbPathStr, e.getMessage());
            }
        }

        // 2. Kiểm tra đĩa cục bộ
        Path recBasePath = getEffectiveRecordingPath();
        Path evdBasePath = getEffectiveEvidencePath();

        Path targetThumb;
        if ("evidence".equalsIgnoreCase(source)) {
            targetThumb = evdBasePath.resolve(thumbPathStr).normalize();
            if (!Files.exists(targetThumb) || !targetThumb.startsWith(evdBasePath)) {
                targetThumb = recBasePath.resolve(thumbPathStr).normalize();
            }
        } else {
            targetThumb = recBasePath.resolve(thumbPathStr).normalize();
            if (!Files.exists(targetThumb) || !targetThumb.startsWith(recBasePath)) {
                targetThumb = evdBasePath.resolve(thumbPathStr).normalize();
            }
        }

        if (Files.exists(targetThumb) && (targetThumb.startsWith(recBasePath) || targetThumb.startsWith(evdBasePath))) {
            return ResponseEntity.ok()
                    .contentType(MediaType.IMAGE_JPEG)
                    .header(HttpHeaders.CACHE_CONTROL, "public, max-age=86400")
                    .body(new InputStreamResource(Files.newInputStream(targetThumb)));
        }

        return ResponseEntity.status(HttpStatus.NOT_FOUND).build();
    }

    private OffsetDateTime parseStartTime(String filename, BasicFileAttributes attrs) {
        long modifiedMillis = attrs.lastModifiedTime().toMillis();
        OffsetDateTime fallback = OffsetDateTime.ofInstant(
                java.time.Instant.ofEpochMilli(modifiedMillis),
                VIETNAM_ZONE
        ).minusSeconds(60);
        return parseStartTimeFromFilename(filename, fallback);
    }

    private OffsetDateTime parseStartTimeFromFilename(String filename, OffsetDateTime fallback) {
        String baseName = filename.replace(".mp4", "").replaceFirst("^(?i)Incident[ _-]*", "").trim();

        for (DateTimeFormatter fmt : DATE_TIME_FORMATTERS) {
            try {
                LocalDateTime ldt = LocalDateTime.parse(baseName, fmt);
                return ldt.atZone(VIETNAM_ZONE).toOffsetDateTime();
            } catch (Exception ignored) {
            }
        }

        Pattern p = Pattern.compile("(\\d{2})[-_](\\d{2})[-_](\\d{4})[-_ ]*(\\d{2})[-_](\\d{2})[-_](\\d{2})");
        Matcher m = p.matcher(baseName);
        if (m.find()) {
            try {
                int day = Integer.parseInt(m.group(1));
                int month = Integer.parseInt(m.group(2));
                int year = Integer.parseInt(m.group(3));
                int hour = Integer.parseInt(m.group(4));
                int min = Integer.parseInt(m.group(5));
                int sec = Integer.parseInt(m.group(6));
                LocalDateTime ldt = LocalDateTime.of(year, month, day, hour, min, sec);
                return ldt.atZone(VIETNAM_ZONE).toOffsetDateTime();
            } catch (Exception ignored) {
            }
        }

        return fallback;
    }

    private String formatFileSize(long bytes) {
        if (bytes < 1024) return bytes + " B";
        int exp = (int) (Math.log(bytes) / Math.log(1024));
        char pre = "KMGTPE".charAt(exp - 1);
        return String.format("%.2f %sB", bytes / Math.pow(1024, exp), pre);
    }
}
