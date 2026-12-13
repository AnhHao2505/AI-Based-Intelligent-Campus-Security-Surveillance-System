package com.fa26se040.icss.service;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.fa26se040.icss.dto.accesscontrol.snapshot.CameraAuditSnapshot;
import com.fa26se040.icss.dto.accessrequest.AreaSimpleResponse;
import com.fa26se040.icss.dto.camera.*;
import com.fa26se040.icss.entity.*;
import com.fa26se040.icss.enums.*;
import com.fa26se040.icss.exception.AreaErrorCode;
import com.fa26se040.icss.exception.AreaException;
import com.fa26se040.icss.exception.CameraErrorCode;
import com.fa26se040.icss.exception.CameraException;
import com.fa26se040.icss.repository.*;
import com.fa26se040.icss.util.AesEncryptionUtil;
import com.fa26se040.icss.util.StringNormalizer;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import com.fa26se040.icss.config.AiServiceRestTemplate;

import java.time.OffsetDateTime;
import java.util.*;
import java.util.stream.Collectors;

@Slf4j
@Service
@RequiredArgsConstructor
@Transactional
public class CameraService {

    private final CameraRepository cameraRepository;
    private final CameraStreamConfigurationRepository cameraStreamConfigurationRepository;
    private final MediaMtxService mediaMtxService;
    private final AesEncryptionUtil aesEncryptionUtil;
    private final RoiGeometryValidator roiGeometryValidator;
    private final MinioStorageService minioStorageService;
    private final SystemConfigService systemConfigService;
    private final AreaRepository areaRepository;
    private final AuditService auditService;

    @Value("${ai.service.url:http://localhost:8000}")
    private String aiServiceUrl;

    @Value("${camera.rtsp.timeout-ms:10000}")
    private int defaultTimeoutMs;

    private final AiServiceRestTemplate restTemplate;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private EdgeMqttControlService edgeMqttControlService;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private EdgeStatusService edgeStatusService;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private FloorRepository floorRepository;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private CameraHealthAlertService cameraHealthAlertService;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private AiFaceCacheRefreshNotifier aiFaceCacheRefreshNotifier;

    // V186: mỗi camera có dòng cài đặt phát hiện ngay khi tạo (preset theo loại camera, sau đó độc lập)
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    @org.springframework.context.annotation.Lazy
    private CameraDetectionSettingsService cameraDetectionSettingsService;

    private void notifyAiCacheRefreshAfterCommit() {
        if (aiFaceCacheRefreshNotifier != null) {
            aiFaceCacheRefreshNotifier.notifyAfterCommit();
        }
    }

    // === Camera CRUD ===

    public CameraDetailResponse createCamera(CreateCameraRequest request) {
        log.info("Creating camera with name: {}, type: {}", request.getName(), request.getCameraType());

        String cameraCode = request.getCameraCode();
        if (cameraCode != null && !cameraCode.trim().isEmpty()) {
            cameraCode = cameraCode.trim();
            if (cameraRepository.existsByCameraCode(cameraCode)) {
                throw new CameraException(CameraErrorCode.ERR_CAM_003);
            }
        } else {
            cameraCode = generateCameraCode();
            log.info("Auto-generated camera code: {}", cameraCode);
        }

        CameraType requestedType = request.getCameraType();
        Area area = null;
        CameraType effectiveType;

        if (requestedType == CameraType.CORRIDOR) {
            effectiveType = CameraType.CORRIDOR;
            if (request.getMapBuilding() == null || request.getMapBuilding().isBlank()
                    || request.getMapFloorOrder() == null) {
                throw new CameraException(CameraErrorCode.ERR_CAM_006);
            }
        } else {
            if (request.getAreaId() == null) {
                throw new CameraException(CameraErrorCode.ERR_CAM_004);
            }
            area = areaRepository.findByIdAndDeletedAtIsNull(request.getAreaId())
                    .orElseThrow(() -> new AreaException(AreaErrorCode.ERR_AREA_002));
            if (!Boolean.TRUE.equals(area.getIsActive())) {
                throw new AreaException(AreaErrorCode.ERR_AREA_017);
            }
            validateAreaLevelMatchesCameraType(area, requestedType);
            effectiveType = requestedType != null ? requestedType : inferCameraTypeFromArea(area);
        }

        String effectiveName = resolveEffectiveCameraName(
                request.getName(),
                effectiveType,
                request.getMapBuilding() != null ? request.getMapBuilding() : (area != null ? area.getBuilding() : null),
                request.getMapFloorOrder() != null ? request.getMapFloorOrder()
                        : (area != null && area.getFloorEntity() != null ? area.getFloorEntity().getFloorOrder() : null),
                cameraCode
        );

        Camera camera = Camera.builder()
                .cameraCode(cameraCode)
                .name(effectiveName)
                .cameraType(effectiveType)
                .status(CameraStatus.ACTIVE)
                .operationalStatus(OperationalStatus.OFFLINE)
                .area(area)
                .build();

        applyOptionalMapCoordinates(
                camera,
                request.getMapLongitude(),
                request.getMapLatitude(),
                request.getMapBuilding(),
                request.getMapFloorOrder()
        );

        Camera saved = cameraRepository.save(camera);
        if (cameraDetectionSettingsService != null) {
            cameraDetectionSettingsService.createForNewCamera(saved);
        }
        notifyAiCacheRefreshAfterCommit();
        return mapToDetailResponse(saved);
    }

    private void validateAreaLevelMatchesCameraType(Area area, CameraType requestedType) {
        if (area == null || requestedType == null || area.getAreaLevel() == null) {
            return;
        }
        boolean isPublicArea = area.getAreaLevel() == AreaLevel.PUBLIC;
        if (requestedType == CameraType.RESTRICTED_AREA && isPublicArea) {
            throw new CameraException(CameraErrorCode.ERR_CAM_005);
        }
        if (requestedType == CameraType.PUBLIC_AREA && !isPublicArea) {
            throw new CameraException(CameraErrorCode.ERR_CAM_005);
        }
    }

    private CameraType inferCameraTypeFromArea(Area area) {
        if (area != null && area.getAreaLevel() == AreaLevel.PUBLIC) {
            return CameraType.PUBLIC_AREA;
        }
        return CameraType.RESTRICTED_AREA;
    }

    private void applyOptionalMapCoordinates(
            Camera camera,
            Double lng,
            Double lat,
            String rawBuilding,
            Integer floorOrder
    ) {
        if (lng != null || lat != null) {
            if (lng == null || lat == null || !Double.isFinite(lng) || !Double.isFinite(lat)
                    || lng < -180.0 || lng > 180.0 || lat < -90.0 || lat > 90.0) {
                throw new CameraException(CameraErrorCode.ERR_MAP_003);
            }
            camera.setMapLongitude(lng);
            camera.setMapLatitude(lat);
        }

        Area assignedArea = camera.getArea();
        String building = rawBuilding != null && !rawBuilding.isBlank()
                ? rawBuilding.trim()
                : (assignedArea != null && assignedArea.getBuilding() != null && !assignedArea.getBuilding().isBlank()
                        ? assignedArea.getBuilding().trim()
                        : null);
        Integer effectiveFloorOrder = floorOrder != null
                ? floorOrder
                : (assignedArea != null && assignedArea.getFloorEntity() != null
                        ? assignedArea.getFloorEntity().getFloorOrder()
                        : null);

        if (building != null) {
            camera.setMapBuilding(building);
        }
        if (effectiveFloorOrder != null) {
            camera.setMapFloorOrder(effectiveFloorOrder);
        }
    }

    @Transactional
    public Page<CameraListResponse> listCameras(String search, CameraStatus status,
                                                OperationalStatus opStatus, Boolean forceSync, Pageable pageable) {
        log.info("Listing cameras with search: {}, status: {}, operationalStatus: {}, forceSync: {}",
                search, status, opStatus, forceSync);
        if (Boolean.TRUE.equals(forceSync)) {
            syncLiveOperationalStatuses();
        }
        Pageable effectivePageable = pageable;
        if (pageable == null || pageable.getSort().isUnsorted()) {
            effectivePageable = org.springframework.data.domain.PageRequest.of(
                    pageable != null ? pageable.getPageNumber() : 0,
                    pageable != null ? pageable.getPageSize() : 10,
                    org.springframework.data.domain.Sort.by(org.springframework.data.domain.Sort.Direction.ASC, "cameraCode")
            );
        }
        String searchParam = "%" + (search != null ? search.trim().toLowerCase() : "") + "%";
        Page<Camera> cameras = cameraRepository.findFiltered(searchParam, status, opStatus, effectivePageable);
        return cameras.map(this::mapToListResponse);
    }

    @Transactional
    public Page<CameraListResponse> listCameras(String search, CameraStatus status,
                                                OperationalStatus opStatus, Pageable pageable) {
        return listCameras(search, status, opStatus, false, pageable);
    }

    @Transactional(readOnly = true)
    public List<CameraSimpleResponse> getAllActiveSimple() {
        log.info("Fetching simple list of active cameras");
        return cameraRepository.findByStatusAndDeletedAtIsNullOrderByCameraCodeAsc(CameraStatus.ACTIVE).stream()
                .map(c -> CameraSimpleResponse.builder()
                        .id(c.getId())
                        .cameraCode(c.getCameraCode())
                        .name(c.getName())
                        .cameraType(c.getCameraType() != null ? c.getCameraType() : CameraType.RESTRICTED_AREA)
                        .status(c.getStatus())
                        .operationalStatus(c.getOperationalStatus())
                        .mapLongitude(c.getMapLongitude())
                        .mapLatitude(c.getMapLatitude())
                        .mapBuilding(c.getMapBuilding())
                        .mapFloorOrder(c.getMapFloorOrder())
                        .build())
                .collect(Collectors.toList());
    }

    private Camera findActiveCameraById(UUID id) {
        return cameraRepository.findById(id)
                .filter(c -> c.getDeletedAt() == null)
                .orElseThrow(() -> new CameraException(CameraErrorCode.ERR_CAM_002));
    }

    @Transactional(readOnly = true)
    public CameraDetailResponse getCameraDetail(UUID id) {
        log.info("Fetching camera detail for id: {}", id);
        Camera camera = findActiveCameraById(id);
        return mapToDetailResponse(camera);
    }

    private static final long STREAM_STARTUP_GRACE_SECONDS = 25L;
    private static final long CLOUD_EDGE_STARTUP_GRACE_SECONDS = 40L;

    /**
     * Mốc đầu tiên heartbeat edge báo camera mất kết nối (key: mã camera viết hoa). Camera đang ONLINE chỉ chuyển
     * OFFLINE khi mất kết nối liên tục >= {@link ConfigKey#CAMERA_OFFLINE_CONFIRM_SECONDS}; nhận lại kết nối thì xoá mốc.
     */
    private final Map<String, OffsetDateTime> edgeDisconnectedSince = new java.util.concurrent.ConcurrentHashMap<>();

    /**
     * Tự động kiểm tra trạng thái luồng video từ MediaMTX (hoặc Edge Heartbeat ở chế độ Cloud-Edge)
     * và cập nhật operational_status cho các camera đang ACTIVE.
     * Job này CHỈ cập nhật trạng thái hiển thị: không bao giờ tắt AI worker hay publish enabled=false.
     * Tắt worker chỉ đến từ hành động người dùng (stream/stop, decommission, delete).
     */
    @org.springframework.scheduling.annotation.Scheduled(
            fixedDelayString = "${icss.scheduler.camera-status-sync.fixed-delay-ms:15000}",
            initialDelayString = "${icss.scheduler.camera-status-sync.initial-delay-ms:0}")
    @Transactional
    public void syncLiveOperationalStatuses() {
        try {
            OffsetDateTime now = OffsetDateTime.now();
            boolean edgeOnline = edgeMqttControlService != null
                    && edgeMqttControlService.isConnected()
                    && edgeStatusService != null
                    && edgeStatusService.hasActiveOnlineEdge();
            if (edgeOnline) {
                syncOperationalStatusesFromEdgeHeartbeat(now);
                return;
            }

            java.util.Map<String, Boolean> liveStatuses = mediaMtxService.getLivePathStatuses();
            boolean gatewayUnreachable = (liveStatuses == null);
            if (gatewayUnreachable && !mediaMtxService.isControlApiConfigured()) {
                // (a) Cloud mode (MEDIAMTX_API_URL rỗng) và không có edge ONLINE: không có nguồn sự thật nào
                // -> giữ nguyên trạng thái camera thay vì lật hàng loạt sang OFFLINE.
                log.warn("⚠️ [Camera Sync] Không có edge ONLINE và MEDIAMTX_API_URL rỗng -> bỏ qua lượt đồng bộ, giữ nguyên trạng thái camera");
                return;
            }
            // (b) Gateway có cấu hình nhưng không phản hồi (MediaMTX cục bộ sập): giữ luật V151, camera ONLINE -> OFFLINE
            // và báo Video Loss qua recordStatus. Vẫn chỉ đổi trạng thái hiển thị (không dừng AI worker, không đụng
            // stream_desired_enabled, không publish enabled=false).

            List<Camera> activeCameras = cameraRepository
                    .findActiveWithStreamConfigByStatus(CameraStatus.ACTIVE);

            for (Camera cam : activeCameras) {
                MediaMtxPathStatus mtxStatus = resolveMediaMtxPathStatus(cam.getCameraCode(), liveStatuses);
                OperationalStatus currentStatus = cam.getOperationalStatus();

                if (!gatewayUnreachable && !mtxStatus.hasPath() && currentStatus == OperationalStatus.ONLINE) {
                    if (reregisterMissingMediaMtxPath(cam)) {
                        cam.setUpdatedAt(now);
                        cameraRepository.save(cam);
                        continue;
                    }
                }

                OperationalStatus newStatus;
                if (mtxStatus.isReady()) {
                    newStatus = OperationalStatus.ONLINE;
                } else if (mtxStatus.hasPath() && currentStatus == OperationalStatus.ONLINE && isWithinStreamStartupGrace(cam)) {
                    newStatus = OperationalStatus.ONLINE;
                } else {
                    newStatus = OperationalStatus.OFFLINE;
                }

                if (currentStatus != newStatus) {
                    cam.setOperationalStatus(newStatus);
                    cameraRepository.save(cam);
                    log.info("Cập nhật trạng thái kết nối camera [{}]: {} -> {}", cam.getCameraCode(), currentStatus, newStatus);

                    if (newStatus == OperationalStatus.ONLINE) {
                        startAiStreamWorkerSafely(cam.getCameraCode());
                    }
                    // OFFLINE: chỉ cập nhật trạng thái hiển thị, không dừng AI worker (REST) và không ghi đè MQTT
                    // retained enabled=false, để livestream MediaMTX và AI tự phục hồi khi luồng RTSP quay lại.
                } else if (newStatus == OperationalStatus.ONLINE) {
                    ensureAiWorkerRunningIfNeeded(cam.getCameraCode());
                }

                if (cameraHealthAlertService != null) {
                    cameraHealthAlertService.recordStatus(cam, currentStatus, newStatus, now);
                }
            }
        } catch (Exception e) {
            log.warn("Lỗi khi đồng bộ trạng thái kết nối từ MediaMTX: {}", e.getMessage());
        }
    }

    private boolean reregisterMissingMediaMtxPath(Camera cam) {
        CameraStreamConfiguration cfg = cameraStreamConfigurationRepository.findByCameraId(cam.getId()).orElse(null);
        if (cfg == null) {
            return false;
        }
        String mainRtspUrl = buildRtspUrl(cfg);
        if (mainRtspUrl == null || mainRtspUrl.isBlank()) {
            return false;
        }
        String subRtspUrl = buildSubRtspUrl(cfg);
        boolean hasSub = (subRtspUrl != null && !subRtspUrl.isBlank());
        if (hasSub) {
            mediaMtxService.syncCameraPath(cam.getCameraCode(), subRtspUrl);
            mediaMtxService.syncCameraPath(cam.getCameraCode() + "_main", mainRtspUrl);
        } else {
            mediaMtxService.syncCameraPath(cam.getCameraCode(), mainRtspUrl);
        }
        log.info("🔄 [MediaMTX Re-sync] Đã đăng ký lại path bị mất cho camera ONLINE [{}]", cam.getCameraCode());
        return true;
    }

    private record MediaMtxPathStatus(boolean isReady, boolean hasPath) {}

    private MediaMtxPathStatus resolveMediaMtxPathStatus(String cameraCode, Map<String, Boolean> liveStatuses) {
        if (liveStatuses == null) {
            return new MediaMtxPathStatus(false, false);
        }
        String pathName = mediaMtxService.formatPathName(cameraCode);
        boolean isSubReady = Boolean.TRUE.equals(liveStatuses.get(pathName));
        boolean isMainReady = Boolean.TRUE.equals(liveStatuses.get(pathName + "_main"));
        boolean hasPath = liveStatuses.containsKey(pathName) || liveStatuses.containsKey(pathName + "_main");
        return new MediaMtxPathStatus(isSubReady || isMainReady, hasPath);
    }

    private void syncOperationalStatusesFromEdgeHeartbeat(OffsetDateTime now) {
        Map<String, Boolean> edgeCamStatuses = edgeStatusService.getOnlineEdgeCameraStatuses();
        if (edgeCamStatuses == null) {
            return;
        }
        List<Camera> activeCameras = cameraRepository.findActiveWithStreamConfigByStatus(CameraStatus.ACTIVE);
        boolean mediaMtxFetched = false;
        Map<String, Boolean> liveStatuses = null;
        int confirmSeconds = -1;

        for (Camera cam : activeCameras) {
            String code = cam.getCameraCode() != null ? cam.getCameraCode().trim().toUpperCase(Locale.ROOT) : "";
            Boolean edgeConnected = edgeCamStatuses.get(code);
            OperationalStatus currentStatus = cam.getOperationalStatus();

            OperationalStatus newStatus;
            if (Boolean.TRUE.equals(edgeConnected)) {
                newStatus = OperationalStatus.ONLINE;
            } else {
                // Nếu AI worker chưa bật / dừng / mất heartbeat cục bộ, ưu tiên kiểm tra MediaMTX
                // để livestream không bị tắt oan khi MediaMTX vẫn đang kéo RTSP từ camera.
                if (!mediaMtxFetched) {
                    liveStatuses = mediaMtxService.getLivePathStatuses();
                    mediaMtxFetched = true;
                }
                if (liveStatuses != null) {
                    MediaMtxPathStatus mtxStatus = resolveMediaMtxPathStatus(cam.getCameraCode(), liveStatuses);
                    if (!mtxStatus.hasPath() && currentStatus == OperationalStatus.ONLINE) {
                        if (reregisterMissingMediaMtxPath(cam)) {
                            cam.setUpdatedAt(now);
                            cameraRepository.save(cam);
                            continue;
                        }
                    }
                    if (mtxStatus.isReady()) {
                        newStatus = OperationalStatus.ONLINE;
                    } else if (mtxStatus.hasPath() && currentStatus == OperationalStatus.ONLINE && isWithinStreamStartupGrace(cam)) {
                        newStatus = OperationalStatus.ONLINE;
                    } else {
                        newStatus = OperationalStatus.OFFLINE;
                    }
                } else if (edgeConnected == null && currentStatus == OperationalStatus.ONLINE
                        && isWithinGraceSeconds(cam, CLOUD_EDGE_STARTUP_GRACE_SECONDS)) {
                    newStatus = OperationalStatus.ONLINE;
                } else {
                    newStatus = OperationalStatus.OFFLINE;
                }
            }

            if (currentStatus == OperationalStatus.ONLINE && newStatus == OperationalStatus.OFFLINE) {
                // Chỉ chuyển OFFLINE khi edge báo mất kết nối liên tục >= CAMERA_OFFLINE_CONFIRM_SECONDS
                if (confirmSeconds < 0) {
                    confirmSeconds = systemConfigService.getIntWithinBounds(ConfigKey.CAMERA_OFFLINE_CONFIRM_SECONDS);
                }
                OffsetDateTime since = edgeDisconnectedSince.computeIfAbsent(code, k -> now);
                long disconnectedSeconds = java.time.Duration.between(since, now).getSeconds();
                if (disconnectedSeconds < confirmSeconds) {
                    newStatus = OperationalStatus.ONLINE;
                    log.debug("[Cloud-Edge Sync] Camera [{}] mất kết nối {}s < {}s, giữ ONLINE chờ xác nhận",
                            cam.getCameraCode(), disconnectedSeconds, confirmSeconds);
                } else {
                    edgeDisconnectedSince.remove(code);
                }
            } else {
                edgeDisconnectedSince.remove(code);
            }

            if (currentStatus != newStatus) {
                cam.setOperationalStatus(newStatus);
                cameraRepository.save(cam);
                log.info("🔄 [Cloud-Edge Sync] Cập nhật trạng thái camera [{}]: {} -> {}",
                        cam.getCameraCode(), currentStatus, newStatus);
            }

            if (cameraHealthAlertService != null) {
                cameraHealthAlertService.recordStatus(cam, currentStatus, newStatus, now);
            }
        }
    }

    private boolean isWithinStreamStartupGrace(Camera camera) {
        return isWithinGraceSeconds(camera, STREAM_STARTUP_GRACE_SECONDS);
    }

    private boolean isWithinGraceSeconds(Camera camera, long graceSeconds) {
        if (camera == null || camera.getUpdatedAt() == null) {
            return false;
        }
        return !camera.getUpdatedAt().isBefore(OffsetDateTime.now().minusSeconds(graceSeconds));
    }

    public CameraDetailResponse updateCamera(UUID id, UpdateCameraRequest request) {
        log.info("Updating camera basic details for id: {}", id);
        Camera camera = findActiveCameraById(id);
        if (camera.getStatus() == CameraStatus.DECOMMISSIONED) {
            throw new CameraException(CameraErrorCode.ERR_STREAM_003);
        }

        UUID previousAreaId = camera.getArea() != null ? camera.getArea().getId() : null;
        CameraType previousType = camera.getCameraType() != null
                ? camera.getCameraType()
                : (camera.getArea() != null && camera.getArea().getAreaLevel() != null
                        ? inferCameraTypeFromArea(camera.getArea())
                        : null);

        if (request.getName() != null && !request.getName().isBlank()) {
            camera.setName(request.getName().trim());
        } else if (camera.getName() == null || camera.getName().isBlank()) {
            camera.setName(camera.getCameraCode());
        }
        CameraType requestedType = request.getCameraType();

        if (requestedType == CameraType.CORRIDOR) {
            camera.setCameraType(CameraType.CORRIDOR);
            camera.setArea(null);
            String effectiveBuilding = request.getMapBuilding() != null && !request.getMapBuilding().isBlank()
                    ? request.getMapBuilding().trim()
                    : camera.getMapBuilding();
            Integer effectiveFloorOrder = request.getMapFloorOrder() != null
                    ? request.getMapFloorOrder()
                    : camera.getMapFloorOrder();
            if (effectiveBuilding == null || effectiveBuilding.isBlank() || effectiveFloorOrder == null) {
                throw new CameraException(CameraErrorCode.ERR_CAM_006);
            }
            applyOptionalMapCoordinates(
                    camera,
                    request.getMapLongitude(),
                    request.getMapLatitude(),
                    effectiveBuilding,
                    effectiveFloorOrder
            );
        } else {
            Area targetArea = camera.getArea();
            if (request.getAreaId() != null) {
                targetArea = areaRepository.findByIdAndDeletedAtIsNull(request.getAreaId())
                        .orElseThrow(() -> new AreaException(AreaErrorCode.ERR_AREA_002));
                if (!Boolean.TRUE.equals(targetArea.getIsActive())) {
                    throw new AreaException(AreaErrorCode.ERR_AREA_017);
                }
                camera.setArea(targetArea);
            }
            if (requestedType != null) {
                if (targetArea == null) {
                    throw new CameraException(CameraErrorCode.ERR_CAM_004);
                }
                validateAreaLevelMatchesCameraType(targetArea, requestedType);
                camera.setCameraType(requestedType);
            } else if (request.getAreaId() != null && targetArea != null && targetArea.getAreaLevel() != null) {
                camera.setCameraType(inferCameraTypeFromArea(targetArea));
            }
            applyOptionalMapCoordinates(
                    camera,
                    request.getMapLongitude(),
                    request.getMapLatitude(),
                    request.getMapBuilding(),
                    request.getMapFloorOrder()
            );
        }

        UUID updatedAreaId = camera.getArea() != null ? camera.getArea().getId() : null;
        boolean scopeChanged = !Objects.equals(previousAreaId, updatedAreaId)
                || (previousType != null && camera.getCameraType() != null && previousType != camera.getCameraType());
        boolean hasNewCoordinates = request.getMapLongitude() != null && request.getMapLatitude() != null;
        if (scopeChanged && !hasNewCoordinates) {
            throw new CameraException(CameraErrorCode.ERR_CAM_007);
        }

        Camera saved = cameraRepository.save(camera);
        notifyAiCacheRefreshAfterCommit();
        return mapToDetailResponse(saved);
    }

    /**
     * Cập nhật tọa độ icon camera trên bản đồ 2D/3D (F-05: kiểm tra tọa độ + khớp tòa/tầng với CSDL & Area).
     */
    public CameraDetailResponse updateMapLocation(UUID id, CameraMapLocationRequest request) {
        log.info("Updating map location for camera id: {}", id);
        Camera camera = findActiveCameraById(id);
        if (camera.getStatus() == CameraStatus.DECOMMISSIONED) {
            throw new CameraException(CameraErrorCode.ERR_MAP_002);
        }

        Double lng = request.getLongitude();
        Double lat = request.getLatitude();
        if (lng == null || lat == null || !Double.isFinite(lng) || !Double.isFinite(lat)
                || lng < -180.0 || lng > 180.0 || lat < -90.0 || lat > 90.0) {
            throw new CameraException(CameraErrorCode.ERR_MAP_003);
        }

        String building = request.getBuilding() != null && !request.getBuilding().isBlank()
                ? request.getBuilding().trim()
                : null;
        Integer floorOrder = request.getFloorOrder();

        Area assignedArea = camera.getArea();
        if (floorOrder != null && building == null) {
            if (assignedArea != null && assignedArea.getBuilding() != null && !assignedArea.getBuilding().isBlank()) {
                building = assignedArea.getBuilding().trim();
            } else {
                throw new CameraException(CameraErrorCode.ERR_MAP_004);
            }
        }

        if (building != null) {
            if (assignedArea != null && assignedArea.getBuilding() != null && !assignedArea.getBuilding().isBlank()
                    && !matchesBuildingName(building, assignedArea.getBuilding())) {
                throw new CameraException(CameraErrorCode.ERR_MAP_004);
            }

            if (floorRepository != null) {
                List<Floor> activeFloors = floorRepository.findAllActiveFloors();
                List<Floor> buildingFloors = new ArrayList<>();
                for (Floor f : activeFloors) {
                    if (f.getBuilding() != null && matchesBuildingName(building, f.getBuilding().getName())) {
                        buildingFloors.add(f);
                    }
                }
                if (buildingFloors.isEmpty()) {
                    throw new CameraException(CameraErrorCode.ERR_MAP_004);
                }
                building = buildingFloors.get(0).getBuilding().getName();

                if (floorOrder != null) {
                    Floor matchedFloor = buildingFloors.stream()
                            .filter(f -> Objects.equals(f.getFloorOrder(), floorOrder))
                            .findFirst()
                            .orElseThrow(() -> new CameraException(CameraErrorCode.ERR_MAP_004));

                    if (assignedArea != null) {
                        if (assignedArea.getFloorEntity() != null
                                && !Objects.equals(assignedArea.getFloorEntity().getFloorOrder(), floorOrder)) {
                            throw new CameraException(CameraErrorCode.ERR_MAP_004);
                        }
                        if (assignedArea.getFloorEntity() == null
                                && assignedArea.getFloor() != null
                                && !assignedArea.getFloor().isBlank()
                                && !matchedFloor.getName().trim().equalsIgnoreCase(assignedArea.getFloor().trim())) {
                            throw new CameraException(CameraErrorCode.ERR_MAP_004);
                        }
                    }
                }
            } else if (floorOrder != null && assignedArea != null && assignedArea.getFloorEntity() != null
                    && !Objects.equals(assignedArea.getFloorEntity().getFloorOrder(), floorOrder)) {
                throw new CameraException(CameraErrorCode.ERR_MAP_004);
            }
        }

        camera.setMapLongitude(lng);
        camera.setMapLatitude(lat);
        camera.setMapBuilding(building);
        camera.setMapFloorOrder(floorOrder);

        Camera saved = cameraRepository.save(camera);
        return mapToDetailResponse(saved);
    }

    private static boolean matchesBuildingName(String b1, String b2) {
        return StringNormalizer.matchesBuildingName(b1, b2);
    }

    /**
     * Gỡ tọa độ icon camera khỏi bản đồ (không xóa camera).
     */
    public CameraDetailResponse clearMapLocation(UUID id) {
        log.info("Clearing map location for camera id: {}", id);
        Camera camera = cameraRepository.findById(id)
                .filter(c -> c.getDeletedAt() == null)
                .orElseThrow(() -> new CameraException(CameraErrorCode.ERR_CAM_002));

        camera.setMapLongitude(null);
        camera.setMapLatitude(null);
        camera.setMapBuilding(null);
        camera.setMapFloorOrder(null);

        Camera saved = cameraRepository.save(camera);
        return mapToDetailResponse(saved);
    }

    public CameraDetailResponse decommissionCamera(UUID id) {
        log.info("Decommissioning camera for id: {}", id);
        Camera camera = findActiveCameraById(id);
        CameraAuditSnapshot oldSnap = CameraAuditSnapshot.from(camera);

        camera.setStatus(CameraStatus.DECOMMISSIONED);
        camera.setOperationalStatus(OperationalStatus.OFFLINE);
        camera.setStreamDesiredEnabled(false);

        Camera saved = cameraRepository.save(camera);
        notifyAiCacheRefreshAfterCommit();
        Camera effective = saved != null ? saved : camera;
        if (cameraHealthAlertService != null) {
            cameraHealthAlertService.markPlannedStop(effective);
        }
        mediaMtxService.deleteCameraPath(camera.getCameraCode());
        stopAiStreamWorkerSafely(camera.getCameraCode());
        if (auditService != null) {
            auditService.record(
                    AuditTargetType.CAMERA,
                    AuditAction.DEACTIVATE,
                    effective.getId().toString(),
                    effective.getArea(),
                    null,
                    oldSnap,
                    CameraAuditSnapshot.from(effective),
                    "Tắt camera " + effective.getCameraCode(),
                    auditService.resolveCurrentActor("CAMERA_SERVICE")
            );
        }
        return mapToDetailResponse(effective);
    }

    public void deleteCamera(UUID id) {
        log.info("Soft deleting camera for id: {}", id);
        Camera camera = findActiveCameraById(id);
        CameraAuditSnapshot oldSnap = CameraAuditSnapshot.from(camera);

        camera.setStatus(CameraStatus.DECOMMISSIONED);
        camera.setOperationalStatus(OperationalStatus.OFFLINE);
        camera.setStreamDesiredEnabled(false);
        camera.setDeletedAt(OffsetDateTime.now());

        Camera saved = cameraRepository.save(camera);
        notifyAiCacheRefreshAfterCommit();
        Camera effective = saved != null ? saved : camera;
        if (cameraHealthAlertService != null) {
            cameraHealthAlertService.markPlannedStop(effective);
        }
        mediaMtxService.deleteCameraPath(camera.getCameraCode());
        stopAiStreamWorkerSafely(camera.getCameraCode());
        if (auditService != null) {
            auditService.record(
                    AuditTargetType.CAMERA,
                    AuditAction.DELETE,
                    effective.getId().toString(),
                    effective.getArea(),
                    null,
                    oldSnap,
                    CameraAuditSnapshot.from(effective),
                    "Xóa camera " + effective.getCameraCode(),
                    auditService.resolveCurrentActor("CAMERA_SERVICE")
            );
        }
    }

    public CameraDetailResponse reactivateCamera(UUID id) {
        log.info("Reactivating camera for id: {}", id);
        // Camera đã xoá mềm coi như không tồn tại; chỉ camera DECOMMISSIONED chưa xoá mới kích hoạt lại được
        Camera camera = cameraRepository.findById(id)
                .filter(c -> c.getDeletedAt() == null)
                .orElseThrow(() -> new CameraException(CameraErrorCode.ERR_CAM_002));

        if (camera.getCameraType() != CameraType.CORRIDOR) {
            Area area = camera.getArea();
            if (area == null || area.getDeletedAt() != null || !Boolean.TRUE.equals(area.getIsActive())) {
                throw new AreaException(AreaErrorCode.ERR_AREA_017);
            }
        }

        camera.setStatus(CameraStatus.ACTIVE);
        camera.setDeletedAt(null);

        Camera saved = cameraRepository.save(camera);
        notifyAiCacheRefreshAfterCommit();
        cameraStreamConfigurationRepository.findByCameraId(id).ifPresent(cfg -> {
            if (hasActiveRtspConflict(id, cfg.getHost(), cfg.getPort(), cfg.getMainStreamPath())) {
                log.warn("Gỡ cấu hình RTSP cũ của camera [{}] khi kích hoạt lại vì endpoint [{}:{}{}] đã được camera khác sử dụng",
                        camera.getCameraCode(), cfg.getHost(), cfg.getPort(), cfg.getMainStreamPath());
                cameraStreamConfigurationRepository.delete(cfg);
                saved.setStreamConfiguration(null);
                return;
            }
            String mainRtspUrl = buildRtspUrl(cfg);
            String subRtspUrl = buildSubRtspUrl(cfg);
            boolean hasSub = (subRtspUrl != null && !subRtspUrl.isBlank());
            if (mainRtspUrl != null) {
                if (hasSub) {
                    mediaMtxService.syncCameraPath(camera.getCameraCode(), subRtspUrl);
                    mediaMtxService.syncCameraPath(camera.getCameraCode() + "_main", mainRtspUrl);
                } else {
                    mediaMtxService.syncCameraPath(camera.getCameraCode(), mainRtspUrl);
                }
            }
        });
        return mapToDetailResponse(saved);
    }

    // === Configuration Upsert ===

    public CameraStreamConfigResponse upsertStreamConfig(UUID cameraId, CameraStreamConfigRequest req) {
        log.info("Upserting stream configuration for camera id: {}", cameraId);
        Camera camera = cameraRepository.findById(cameraId)
                .filter(c -> c.getDeletedAt() == null)
                .orElseThrow(() -> new CameraException(CameraErrorCode.ERR_CAM_002));
        if (camera.getStatus() == CameraStatus.DECOMMISSIONED) {
            throw new CameraException(CameraErrorCode.ERR_STREAM_003);
        }
        if (camera.getOperationalStatus() == OperationalStatus.ONLINE) {
            throw new CameraException(CameraErrorCode.ERR_STREAM_004);
        }
        if (hasActiveRtspConflict(cameraId, req.getHost(), req.getPort(), req.getMainStreamPath())) {
            throw new CameraException(CameraErrorCode.ERR_STREAM_005);
        }

        CameraStreamConfiguration config = cameraStreamConfigurationRepository.findByCameraId(cameraId)
                .orElse(CameraStreamConfiguration.builder().camera(camera).build());

        String rawPassword = req.getEffectivePassword();
        if (rawPassword != null && !rawPassword.isBlank()) {
            config.setCredentialRef(aesEncryptionUtil.encrypt(rawPassword));
        }

        config.setHost(req.getHost().trim());
        config.setPort(req.getPort());
        config.setUsername(req.getUsername() != null ? req.getUsername().trim() : null);
        config.setMainStreamPath(req.getMainStreamPath().trim());
        config.setSubStreamPath(req.getSubStreamPath() != null ? req.getSubStreamPath().trim() : null);

        CameraStreamConfiguration saved = cameraStreamConfigurationRepository.save(config);

        camera.setUpdatedAt(OffsetDateTime.now());
        cameraRepository.save(camera);

        CameraStreamConfigResponse streamResponse = mapToStreamResponse(saved);
        streamResponse.setOperationalStatus(camera.getOperationalStatus() != null ? camera.getOperationalStatus() : OperationalStatus.OFFLINE);
        return streamResponse;
    }

    // === ROI Configuration ===

    public CameraDetailResponse updateRoiGeometry(UUID cameraId, RoiUpdateRequest request) {
        log.info("Updating ROI geometry for camera id: {}", cameraId);
        Camera camera = cameraRepository.findById(cameraId)
                .filter(c -> c.getDeletedAt() == null)
                .orElseThrow(() -> new CameraException(CameraErrorCode.ERR_CAM_002));
        if (camera.getStatus() == CameraStatus.DECOMMISSIONED) {
            throw new CameraException(CameraErrorCode.ERR_STREAM_003);
        }

        RoiGeometry roi = request.getRoiGeometry();
        if (roi == null) {
            roi = RoiGeometry.builder().polygons(new ArrayList<>()).build();
        }
        roiGeometryValidator.validate(roi);

        camera.setRoiGeometry(roi);
        camera.setUpdatedAt(OffsetDateTime.now());
        Camera saved = cameraRepository.save(camera);

        syncRoiToAiService(camera.getCameraCode(), saved.getRoiGeometry());

        return mapToDetailResponse(saved);
    }

    private void syncRoiToAiService(String cameraCode, RoiGeometry roi) {
        if (roi == null) {
            return;
        }
        boolean hasMqtt = edgeMqttControlService != null && edgeMqttControlService.isConnected();
        boolean hasHttp = aiServiceUrl != null && !aiServiceUrl.isBlank();
        if (!hasMqtt && !hasHttp) {
            return;
        }
        try {
            String endpoint = aiServiceUrl + "/api/v1/cameras/configure";
            HttpHeaders headers = new HttpHeaders();
            headers.setContentType(MediaType.APPLICATION_JSON);

            List<Map<String, Object>> polygonsList = new ArrayList<>();
            if (roi.getPolygons() != null) {
                for (RoiGeometry.RoiPolygon p : roi.getPolygons()) {
                    Map<String, Object> polyMap = new HashMap<>();
                    polyMap.put("label", p.getLabel() != null ? p.getLabel() : "");
                    List<Map<String, Object>> verticesList = new ArrayList<>();
                    if (p.getVertices() != null) {
                        for (RoiGeometry.RoiPolygon.Vertex v : p.getVertices()) {
                            if (v.getX() != null && v.getY() != null) {
                                verticesList.add(Map.of(
                                        "x", v.getX().doubleValue(),
                                        "y", v.getY().doubleValue()
                                ));
                            }
                        }
                    }
                    polyMap.put("vertices", verticesList);
                    polygonsList.add(polyMap);
                }
            }

            Map<String, Object> body = new HashMap<>();
            body.put("camera_code", cameraCode);
            body.put("after_hour_start", systemConfigService.getString(ConfigKey.AI_AFTER_HOUR_START));
            body.put("after_hour_end", systemConfigService.getString(ConfigKey.AI_AFTER_HOUR_END));
            body.put("reference_width", roi.getReferenceSnapshotWidth() != null ? roi.getReferenceSnapshotWidth() : 1920);
            body.put("reference_height", roi.getReferenceSnapshotHeight() != null ? roi.getReferenceSnapshotHeight() : 1080);
            body.put("polygons", polygonsList);

            if (hasMqtt) {
                edgeMqttControlService.publishRoiConfig(cameraCode, body);
                if (!hasHttp) {
                    return;
                }
            }
            HttpEntity<Map<String, Object>> httpEntity = new HttpEntity<>(body, headers);
            restTemplate.postForObject(endpoint, httpEntity, Map.class);
            log.info("Successfully synced ROI geometry to AI Service for camera [{}]", cameraCode);
        } catch (Exception e) {
            log.warn("Could not sync ROI geometry to AI Service for camera [{}]: {}", cameraCode, e.getMessage());
        }
    }

    private void ensureAiWorkerRunningIfNeeded(String cameraCode) {
        if (cameraCode == null || cameraCode.isBlank() || aiServiceUrl == null || aiServiceUrl.isBlank()) {
            return;
        }
        try {
            String statusUrl = aiServiceUrl + "/api/v1/stream/status?camera_code=" + cameraCode;
            @SuppressWarnings("unchecked")
            Map<String, Object> statusResp = restTemplate.getForObject(statusUrl, Map.class);
            if (statusResp != null && !Boolean.TRUE.equals(statusResp.get("is_running"))) {
                log.info("🔄 [AI Recovery] Camera [{}] đang ONLINE nhưng AI Worker chưa chạy -> thử khởi động lại", cameraCode);
                startAiStreamWorkerSafely(cameraCode);
            }
        } catch (Exception ex) {
            log.debug("Không thể kiểm tra trạng thái AI Stream Worker cho camera [{}]: {}", cameraCode, ex.getMessage());
        }
    }

    private void startAiStreamWorkerSafely(String cameraCode) {
        if (cameraCode == null || cameraCode.isBlank()) {
            return;
        }
        try {
            Camera camera = cameraRepository.findByCameraCodeAndDeletedAtIsNull(cameraCode).orElse(null);
            boolean hasSub = false;
            String mainRtspUrl = null;
            String subRtspUrl = null;
            if (camera != null) {
                CameraStreamConfiguration cfg = cameraStreamConfigurationRepository.findByCameraId(camera.getId()).orElse(null);
                if (cfg != null) {
                    mainRtspUrl = buildRtspUrl(cfg);
                    subRtspUrl = buildSubRtspUrl(cfg);
                    hasSub = (subRtspUrl != null && !subRtspUrl.isBlank());
                }
            }

            if (edgeMqttControlService != null && edgeMqttControlService.isConnected()) {
                if (hasSub) {
                    edgeMqttControlService.publishCameraStreamConfig(
                            cameraCode,
                            subRtspUrl,
                            mainRtspUrl,
                            true,
                            camera != null ? camera.getRoiGeometry() : null
                    );
                } else {
                    edgeMqttControlService.publishCameraStreamConfig(
                            cameraCode,
                            mainRtspUrl,
                            true,
                            camera != null ? camera.getRoiGeometry() : null
                    );
                }
            }

            if (aiServiceUrl == null || aiServiceUrl.isBlank()) {
                return;
            }
            String streamStartUrl = aiServiceUrl + "/api/v1/stream/start";
            String workerRtspUrl = hasSub
                    ? mediaMtxService.getGatewayRtspUrl(cameraCode + "_main")
                    : mediaMtxService.getGatewayRtspUrl(cameraCode);
            Map<String, Object> reqBody = new HashMap<>();
            reqBody.put("camera_code", cameraCode);
            reqBody.put("rtsp_url", workerRtspUrl);
            if (camera != null && camera.getRoiGeometry() != null) {
                reqBody.put("roi_geometry", camera.getRoiGeometry());
            }
            restTemplate.postForObject(streamStartUrl, reqBody, Map.class);
            log.info("✅ Đã tự động kích hoạt AI Stream Worker & Continuous Recording cho camera [{}] qua MediaMTX Gateway ({})",
                    cameraCode, MediaMtxService.maskRtspCredentials(workerRtspUrl));
        } catch (Exception ex) {
            log.warn("⚠️ Không thể tự động kích hoạt AI Stream Worker cho camera [{}]: {}", cameraCode, ex.getMessage());
        }
    }

    private void stopAiStreamWorkerSafely(String cameraCode) {
        if (cameraCode != null && !cameraCode.isBlank() && edgeMqttControlService != null && edgeMqttControlService.isConnected()) {
            edgeMqttControlService.publishCameraStreamConfig(cameraCode, "", false, null);
            if (aiServiceUrl == null || aiServiceUrl.isBlank()) {
                return;
            }
        }
        stopLocalAiWorkerViaRestSafely(cameraCode);
    }

    private void stopLocalAiWorkerViaRestSafely(String cameraCode) {
        if (cameraCode == null || cameraCode.isBlank() || aiServiceUrl == null || aiServiceUrl.isBlank()) {
            return;
        }
        try {
            String streamStopUrl = aiServiceUrl + "/api/v1/stream/stop?camera_code=" + cameraCode;
            restTemplate.postForObject(streamStopUrl, null, Map.class);
            log.info("✅ Đã dừng AI Stream Worker cho camera [{}]", cameraCode);
        } catch (Exception ex) {
            log.debug("Không thể dừng AI stream worker cho camera [{}] (có thể worker chưa chạy): {}", cameraCode, ex.getMessage());
        }
    }

    // === Helpers & Mapping ===

    public String previewNextCameraCode() {
        return resolveNextAvailableCameraCode();
    }

    private String generateCameraCode() {
        return resolveNextAvailableCameraCode();
    }

    private String resolveNextAvailableCameraCode() {
        List<String> existingCodes = cameraRepository.findAllCamCodes();
        java.util.Set<Integer> usedNumbers = new java.util.HashSet<>();
        if (existingCodes != null) {
            for (String code : existingCodes) {
                if (code == null) continue;
                String trimmed = code.trim().toUpperCase();
                if (!trimmed.startsWith("CAM-")) continue;
                String suffix = trimmed.substring(4);
                if (!suffix.isEmpty() && suffix.chars().allMatch(Character::isDigit)) {
                    try {
                        int num = Integer.parseInt(suffix);
                        if (num >= 1) {
                            usedNumbers.add(num);
                        }
                    } catch (NumberFormatException ignored) {
                    }
                }
            }
        }
        int candidate = 1;
        while (usedNumbers.contains(candidate)) {
            candidate++;
        }
        return String.format("CAM-%04d", candidate);
    }

    private String resolveEffectiveCameraName(
            String rawName,
            CameraType type,
            String building,
            Integer floorOrder,
            String cameraCode
    ) {
        if (rawName != null && !rawName.isBlank()) {
            String trimmed = rawName.trim();
            return trimmed.length() > 100 ? trimmed.substring(0, 100) : trimmed;
        }
        if (type == CameraType.CORRIDOR) {
            StringBuilder sb = new StringBuilder("Hành lang");
            if (building != null && !building.isBlank()) {
                sb.append(" · ").append(building.trim());
            }
            if (floorOrder != null) {
                sb.append(" · ").append(floorOrder == 0 ? "Tầng Trệt" : "Tầng " + floorOrder);
            }
            String built = sb.toString();
            return built.length() > 100 ? built.substring(0, 100) : built;
        }
        return cameraCode != null && !cameraCode.isBlank() ? cameraCode.trim() : "CAM";
    }

    private CameraListResponse mapToListResponse(Camera camera) {
        Area area = camera.getArea();
        boolean hasActiveArea = area != null && area.getDeletedAt() == null;
        CameraType effectiveType = camera.getCameraType() != null ? camera.getCameraType() : CameraType.RESTRICTED_AREA;
        String resolvedBuilding = hasActiveArea ? area.getBuilding() : camera.getMapBuilding();
        String resolvedFloor = hasActiveArea ? area.getFloor() : resolveFloorNameFromMap(camera.getMapBuilding(), camera.getMapFloorOrder());
        return CameraListResponse.builder()
                .id(camera.getId())
                .cameraCode(camera.getCameraCode())
                .name(camera.getName())
                .cameraType(effectiveType)
                .status(camera.getStatus())
                .operationalStatus(camera.getOperationalStatus())
                .areaId(hasActiveArea ? area.getId() : null)
                .areaName(hasActiveArea ? area.getName() : null)
                .building(resolvedBuilding)
                .floor(resolvedFloor)
                .mapLongitude(camera.getMapLongitude())
                .mapLatitude(camera.getMapLatitude())
                .mapBuilding(camera.getMapBuilding())
                .mapFloorOrder(camera.getMapFloorOrder())
                .build();
    }

    private String resolveFloorNameFromMap(String mapBuilding, Integer mapFloorOrder) {
        if (mapFloorOrder == null) {
            return null;
        }
        if (floorRepository != null && mapBuilding != null && !mapBuilding.isBlank()) {
            try {
                for (Floor f : floorRepository.findAllActiveFloors()) {
                    if (f.getBuilding() != null
                            && matchesBuildingName(mapBuilding, f.getBuilding().getName())
                            && Objects.equals(f.getFloorOrder(), mapFloorOrder)) {
                        return f.getName();
                    }
                }
            } catch (Exception ignored) {
            }
        }
        return mapFloorOrder == 0 ? "Tầng Trệt" : "Tầng " + mapFloorOrder;
    }

    private CameraDetailResponse mapToDetailResponse(Camera camera) {
        Area a = camera.getArea();
        AreaSimpleResponse assignedArea = (a != null && a.getDeletedAt() == null)
                ? new AreaSimpleResponse(
                        a.getId(),
                        a.getName(),
                        a.getAreaLevel(),
                        a.getBuilding(),
                        a.getFloor()
                )
                : null;

        return CameraDetailResponse.builder()
                .id(camera.getId())
                .cameraCode(camera.getCameraCode())
                .name(camera.getName())
                .cameraType(camera.getCameraType() != null ? camera.getCameraType() : CameraType.RESTRICTED_AREA)
                .status(camera.getStatus())
                .operationalStatus(camera.getOperationalStatus())
                .createdAt(camera.getCreatedAt())
                .updatedAt(camera.getUpdatedAt())
                .streamConfig(camera.getStreamConfiguration() != null ? mapToStreamResponse(camera.getStreamConfiguration()) : null)
                .roiGeometry(camera.getRoiGeometry())
                .assignedArea(assignedArea)
                .assignedAreas(assignedArea != null ? List.of(assignedArea) : List.of())
                .mapLongitude(camera.getMapLongitude())
                .mapLatitude(camera.getMapLatitude())
                .mapBuilding(camera.getMapBuilding())
                .mapFloorOrder(camera.getMapFloorOrder())
                .build();
    }

    private CameraStreamConfigResponse mapToStreamResponse(CameraStreamConfiguration config) {
        String cameraCode = (config.getCamera() != null) ? config.getCamera().getCameraCode() : "";
        String pathName = mediaMtxService.formatPathName(cameraCode);
        String configuredWhep = mediaMtxService.getWhepUrl(cameraCode);
        String whepUrl = (configuredWhep != null) ? configuredWhep : ((!pathName.isEmpty()) ? "http://localhost:8889/" + pathName + "/whep" : null);

        return CameraStreamConfigResponse.builder()
                .id(config.getId())
                .host(config.getHost())
                .port(config.getPort())
                .username(config.getUsername())
                .isPasswordConfigured(config.getCredentialRef() != null && !config.getCredentialRef().isBlank())
                .mainStreamPath(config.getMainStreamPath())
                .subStreamPath(config.getSubStreamPath())
                .whepUrl(whepUrl)
                .whepStreamUrl(whepUrl)
                .updatedAt(config.getCamera() != null ? config.getCamera().getUpdatedAt() : null)
                .operationalStatus(config.getCamera() != null ? config.getCamera().getOperationalStatus() : null)
                .build();
    }

    public String decryptCredential(String credentialRef) {
        if (credentialRef == null || credentialRef.isBlank()) {
            return null;
        }
        return aesEncryptionUtil.decrypt(credentialRef);
    }

    public String buildSubRtspUrl(CameraStreamConfiguration config) {
        if (config == null || config.getSubStreamPath() == null || config.getSubStreamPath().isBlank()) {
            return null;
        }
        String password = null;
        if (config.getCredentialRef() != null && !config.getCredentialRef().isBlank()) {
            password = aesEncryptionUtil.decrypt(config.getCredentialRef());
        }
        return buildRtspUrlWithCredentials(
                config.getHost(),
                config.getPort(),
                config.getUsername(),
                password,
                config.getSubStreamPath()
        );
    }

    public String buildRtspUrl(CameraStreamConfiguration config) {
        if (config == null) {
            return null;
        }
        String password = null;
        if (config.getCredentialRef() != null && !config.getCredentialRef().isBlank()) {
            password = aesEncryptionUtil.decrypt(config.getCredentialRef());
        }
        return buildRtspUrlWithCredentials(
                config.getHost(),
                config.getPort(),
                config.getUsername(),
                password,
                config.getMainStreamPath()
        );
    }

    public String buildRtspUrlWithCredentials(String host, Integer port, String username, String password, String path) {
        if (path != null && (path.startsWith("rtsp://") || path.startsWith("rtsps://"))) {
            return path;
        }
        if (host == null || host.isBlank()) {
            return null;
        }
        if (host.startsWith("rtsp://") || host.startsWith("rtsps://")) {
            return host;
        }
        StringBuilder sb = new StringBuilder();
        sb.append("rtsp://");

        if (username != null && !username.isBlank()) {
            sb.append(username.trim());
            if (password != null && !password.isBlank()) {
                sb.append(":").append(password);
            }
            sb.append("@");
        }

        sb.append(host.trim());
        if (port != null) {
            sb.append(":").append(port);
        }

        if (path != null && !path.isBlank()) {
            if (!path.startsWith("/")) {
                sb.append("/");
            }
            sb.append(path.trim());
        }
        return sb.toString();
    }

    private boolean hasActiveRtspConflict(UUID cameraId, String host, Integer port, String mainStreamPath) {
        if (host == null || host.isBlank() || port == null || mainStreamPath == null || mainStreamPath.isBlank()) {
            return false;
        }
        return cameraStreamConfigurationRepository.existsActiveRtspConflict(
                cameraId,
                host.trim(),
                port,
                normalizeMainStreamPathForComparison(mainStreamPath),
                CameraStatus.DECOMMISSIONED
        );
    }

    private String normalizeMainStreamPathForComparison(String path) {
        String trimmed = path.trim();
        String lower = trimmed.toLowerCase(Locale.ROOT);
        if (lower.startsWith("rtsp://") || lower.startsWith("rtsps://") || trimmed.startsWith("/")) {
            return trimmed;
        }
        return "/" + trimmed;
    }

}

