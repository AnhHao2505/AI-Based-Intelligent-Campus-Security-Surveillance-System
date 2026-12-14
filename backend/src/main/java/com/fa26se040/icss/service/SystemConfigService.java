package com.fa26se040.icss.service;

import com.fa26se040.icss.dto.systemconfig.ConfigOptionResponse;
import com.fa26se040.icss.dto.systemconfig.SystemConfigChangeLogResponse;
import com.fa26se040.icss.dto.systemconfig.SystemConfigResponse;
import com.fa26se040.icss.entity.SystemConfiguration;
import com.fa26se040.icss.entity.SystemConfigurationChangeLog;
import com.fa26se040.icss.entity.User;
import com.fa26se040.icss.enums.AccessSource;
import com.fa26se040.icss.enums.ConfigKey;
import com.fa26se040.icss.exception.ResourceNotFoundException;
import com.fa26se040.icss.exception.UnauthorizedException;
import com.fa26se040.icss.repository.SystemConfigurationChangeLogRepository;
import com.fa26se040.icss.repository.SystemConfigurationRepository;
import com.fa26se040.icss.repository.UserRepository;
import jakarta.annotation.PostConstruct;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import com.fa26se040.icss.config.AiServiceRestTemplate;

import java.math.BigDecimal;
import java.time.OffsetDateTime;
import java.time.LocalTime;
import java.time.format.DateTimeParseException;
import java.time.temporal.ChronoUnit;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

@Service
@RequiredArgsConstructor
@Slf4j
public class SystemConfigService {

    /** V150: 6 nguồn quyền hợp lệ cho AI_NIGHT_ALLOWED_ACCESS_SOURCES (trừ AccessSource.NONE), kèm nhãn và mô tả cho FE. */
    static final List<ConfigOptionResponse> NIGHT_ALLOWED_ACCESS_SOURCE_OPTIONS = List.of(
            new ConfigOptionResponse(
                    AccessSource.ASSIGNED_PERSONNEL.name(),
                    "Nhân sự chỉ định",
                    "Người được Quản lý cơ sở vật chất gán trực tiếp vào khu vực (AP)."
            ),
            new ConfigOptionResponse(
                    AccessSource.ACCESS_REQUEST.name(),
                    "Đơn truy cập đã duyệt",
                    "Người có đơn cá nhân hoặc đơn nhóm đã được duyệt trong khung giờ hợp lệ."
            ),
            new ConfigOptionResponse(
                    AccessSource.GUEST_VISIT.name(),
                    "Khách được duyệt",
                    "Khách có lượt ghé thăm đã được duyệt và đang trong khung giờ tiếp đón."
            ),
            new ConfigOptionResponse(
                    AccessSource.INCIDENT_RESPONSE.name(),
                    "Bảo vệ xử lý sự cố",
                    "Bảo vệ đã tiếp nhận sự cố và vào khu vực trong thời hạn xử lý."
            ),
            new ConfigOptionResponse(
                    AccessSource.ACCESS_LEVEL.name(),
                    "Cấp truy cập thông thường",
                    "Người vào chỉ nhờ cấp truy cập mặc định đủ cao (không khuyến nghị miễn giờ giới nghiêm)."
            ),
            new ConfigOptionResponse(
                    AccessSource.OPEN_EVENT.name(),
                    "Chế độ / lịch sự kiện",
                    "Khu vực đang mở chế độ hoặc lịch sự kiện cho thành viên đã đăng ký (không khuyến nghị miễn giờ giới nghiêm)."
            )
    );

    private static final Set<String> VALID_NIGHT_ALLOWED_SOURCES = NIGHT_ALLOWED_ACCESS_SOURCE_OPTIONS.stream()
            .map(ConfigOptionResponse::value)
            .collect(java.util.stream.Collectors.toCollection(LinkedHashSet::new));

    /** V151: lựa chọn hợp lệ cho ACCESS_REQUEST_SPONSOR_ALLOWED_AREA_TYPES (từ V83 chỉ nhận CONFIDENTIAL = Bảo mật). */
    static final List<ConfigOptionResponse> SPONSOR_ALLOWED_AREA_TYPE_OPTIONS = List.of(
            new ConfigOptionResponse(
                    com.fa26se040.icss.enums.AreaLevel.CONFIDENTIAL.name(),
                    com.fa26se040.icss.enums.AreaLevel.CONFIDENTIAL.label(),
                    "Khu vực cấp 2 — cho phép người tạo đơn nhóm đủ điều kiện bảo lãnh thành viên."
            )
    );

    /** V151: 3 mức độ sự cố hợp lệ cho INCIDENT_SEVERITY_DEFAULT, kèm nhãn chuẩn tiếng Việt. */
    static final List<ConfigOptionResponse> INCIDENT_SEVERITY_OPTIONS = List.of(
            new ConfigOptionResponse(
                    com.fa26se040.icss.enums.IncidentSeverity.MEDIUM.name(),
                    "Trung bình",
                    "Mức cảnh báo tiêu chuẩn khi không có quy tắc riêng khớp."
            ),
            new ConfigOptionResponse(
                    com.fa26se040.icss.enums.IncidentSeverity.HIGH.name(),
                    "Cao",
                    "Ưu tiên điều phối cao hơn mức trung bình."
            ),
            new ConfigOptionResponse(
                    com.fa26se040.icss.enums.IncidentSeverity.CRITICAL.name(),
                    "Nghiêm trọng",
                    "Mức nghiêm trọng nhất, báo ngay cho Quản lý cơ sở vật chất."
            )
    );

    /** Khoá cấu hình runtime của AI (trừ giờ ngoài giờ): đổi khoá nào trong tập này thì đồng bộ ngay xuống AI. */
    // V171 (G4 P1): 3 ngưỡng AI chuyển sang AI Profile (AiProfileService), không còn là khoá cấu hình hệ thống
    static final Set<String> AI_RUNTIME_KEYS = Set.of(
            ConfigKey.AI_NIGHT_ALLOWED_ACCESS_SOURCES.getKey(),
            ConfigKey.AI_UNKNOWN_ALERT_COOLDOWN_SECONDS.getKey(),
            ConfigKey.AI_UNAUTHORIZED_ALERT_COOLDOWN_SECONDS.getKey(),
            ConfigKey.AI_SUSPICIOUS_MOTION_COOLDOWN_SECONDS.getKey(),
            ConfigKey.RECORDING_RETENTION_HOURS.getKey(),
            ConfigKey.INCIDENT_RECORDING_NO_DETECTION_TIMEOUT_SECONDS.getKey(),
            ConfigKey.AI_TAILGATING_OCCLUSION_RATIO.getKey(),
            ConfigKey.AI_TAILGATING_MIN_DURATION_SECONDS.getKey(),
            ConfigKey.AI_TAILGATING_MIN_FRAMES.getKey(),
            ConfigKey.AI_TAILGATING_EDGE_MARGIN_RATIO.getKey(),
            ConfigKey.AI_TAILGATING_REAPPEAR_SECONDS.getKey(),
            ConfigKey.AI_TAILGATING_REAPPEAR_RADIUS_RATIO.getKey(),
            ConfigKey.AI_TAILGATING_COOLDOWN_SECONDS.getKey(),
            ConfigKey.AI_TAILGATING_GAP_TOLERANCE_SECONDS.getKey(),
            // V182 (G4 P2+P3): edge chờ khung không còn phát hiện tối đa bấy nhiêu giây rồi mới thay model
            ConfigKey.AI_MODEL_SWAP_MAX_WAIT_SECONDS.getKey());

    private final SystemConfigurationRepository systemConfigurationRepository;
    private final SystemConfigurationChangeLogRepository changeLogRepository;
    private final UserRepository userRepository;
    private final org.springframework.beans.factory.ObjectProvider<AreaService> areaServiceProvider;
    private final org.springframework.beans.factory.ObjectProvider<InAppNotificationService> notificationServiceProvider;
    private final AiServiceRestTemplate aiRestTemplate;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private EdgeMqttControlService edgeMqttControlService;

    /** PR-AUDIT: field injection để giữ constructor (test dựng service bằng tay); null thì không ghi audit. */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private AuditService auditService;

    /**
     * G4 P1: phần AI Profile của payload runtime (3 ngưỡng, thời gian chốt danh tính, ai_profile_version). Lấy lười vì
     * AiProfileService phụ thuộc ngược lại SystemConfigService; null (test dựng tay) -> giá trị dự phòng của AiProfileService.
     */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private org.springframework.beans.factory.ObjectProvider<AiProfileService> aiProfileServiceProvider;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private org.springframework.beans.factory.ObjectProvider<SuspicionService> suspicionServiceProvider;

    @Value("${ai.service.url:http://localhost:8000}")
    private String aiServiceUrl;

    private volatile Map<String, String> cache = new ConcurrentHashMap<>();

    /** min_value / max_value của từng khoá (metadata, không sửa qua API) — nạp cùng cache, dùng cho getIntWithinBounds. */
    private record Bounds(BigDecimal min, BigDecimal max) {
    }

    private volatile Map<String, Bounds> bounds = new ConcurrentHashMap<>();

    @PostConstruct
    public void initCache() {
        refreshCache();
    }

    public synchronized void refreshCache() {
        try {
            List<SystemConfiguration> configs = systemConfigurationRepository.findAll();
            Map<String, String> newCache = new ConcurrentHashMap<>();
            Map<String, Bounds> newBounds = new ConcurrentHashMap<>();
            for (SystemConfiguration config : configs) {
                if (config.getConfigKey() != null && config.getConfigValue() != null) {
                    newCache.put(config.getConfigKey(), config.getConfigValue());
                }
                if (config.getConfigKey() != null && (config.getMinValue() != null || config.getMaxValue() != null)) {
                    newBounds.put(config.getConfigKey(), new Bounds(config.getMinValue(), config.getMaxValue()));
                }
            }
            this.bounds = newBounds;
            this.cache = newCache;
            log.info("SystemConfiguration cache loaded with {} entries", newCache.size());
        } catch (Exception e) {
            log.error("Failed to load SystemConfiguration cache from database", e);
        }
    }

    public int getInt(ConfigKey configKey) {
        String raw = cache.get(configKey.getKey());
        if (raw == null) {
            log.warn("Config key [{}] not found in cache. Using default value: {}",
                    configKey.getKey(), configKey.getDefaultValue());
            return Integer.parseInt(configKey.getDefaultValue());
        }
        try {
            return Integer.parseInt(raw.trim());
        } catch (NumberFormatException e) {
            log.warn("Invalid integer value [{}] for config key [{}]. Using default: {}",
                    raw, configKey.getKey(), configKey.getDefaultValue());
            return Integer.parseInt(configKey.getDefaultValue());
        }
    }

    /**
     * N2: như getInt nhưng giá trị phải nằm trong min_value / max_value khai báo ở DB (sửa thẳng trong DB có thể lọt khỏi
     * khoảng mà PATCH chặn). Ngoài khoảng -> log WARN + trả mặc định của ConfigKey. Khoá không khai báo min / max -> như getInt.
     */
    public int getIntWithinBounds(ConfigKey configKey) {
        int value = getInt(configKey);
        Bounds b = bounds.get(configKey.getKey());
        if (b == null) {
            return value;
        }
        BigDecimal v = BigDecimal.valueOf(value);
        boolean belowMin = b.min() != null && v.compareTo(b.min()) < 0;
        boolean aboveMax = b.max() != null && v.compareTo(b.max()) > 0;
        if (belowMin || aboveMax) {
            int fallback = Integer.parseInt(configKey.getDefaultValue());
            log.warn("Config key [{}] value [{}] out of range [{} - {}]. Using default: {}",
                    configKey.getKey(), value, b.min(), b.max(), fallback);
            return fallback;
        }
        return value;
    }

    /**
     * P-MAP-2: như {@link #getIntWithinBounds} cho số thực (vd WALKING_SPEED_MPS): ngoài min_value / max_value ở DB
     * (sửa thẳng trong DB) hoặc không phải số hữu hạn -> log WARN + mặc định của ConfigKey.
     */
    public double getDoubleWithinBounds(ConfigKey configKey) {
        double value = getDouble(configKey);
        double fallback = Double.parseDouble(configKey.getDefaultValue());
        if (!Double.isFinite(value)) {
            log.warn("Config key [{}] value [{}] is not finite. Using default: {}", configKey.getKey(), value, fallback);
            return fallback;
        }
        Bounds b = bounds.get(configKey.getKey());
        if (b == null) {
            return value;
        }
        BigDecimal v = BigDecimal.valueOf(value);
        boolean belowMin = b.min() != null && v.compareTo(b.min()) < 0;
        boolean aboveMax = b.max() != null && v.compareTo(b.max()) > 0;
        if (belowMin || aboveMax) {
            log.warn("Config key [{}] value [{}] out of range [{} - {}]. Using default: {}",
                    configKey.getKey(), value, b.min(), b.max(), fallback);
            return fallback;
        }
        return value;
    }

    public String getString(ConfigKey configKey) {
        String value = cache.get(configKey.getKey());
        return value == null || value.isBlank() ? configKey.getDefaultValue() : value.trim();
    }

    public double getDouble(ConfigKey configKey) {
        String raw = cache.get(configKey.getKey());
        if (raw == null) {
            log.warn("Config key [{}] not found in cache. Using default value: {}",
                    configKey.getKey(), configKey.getDefaultValue());
            return Double.parseDouble(configKey.getDefaultValue());
        }
        try {
            return Double.parseDouble(raw.trim());
        } catch (NumberFormatException e) {
            log.warn("Invalid double value [{}] for config key [{}]. Using default: {}",
                    raw, configKey.getKey(), configKey.getDefaultValue());
            return Double.parseDouble(configKey.getDefaultValue());
        }
    }

    public boolean getBoolean(ConfigKey configKey) {
        String raw = cache.get(configKey.getKey());
        if (raw == null) {
            log.warn("Config key [{}] not found in cache. Using default value: {}",
                    configKey.getKey(), configKey.getDefaultValue());
            return Boolean.parseBoolean(configKey.getDefaultValue());
        }
        String trimmed = raw.trim();
        if (!trimmed.equalsIgnoreCase("true") && !trimmed.equalsIgnoreCase("false")) {
            log.warn("Invalid boolean value [{}] for config key [{}]. Using default: {}",
                    raw, configKey.getKey(), configKey.getDefaultValue());
            return Boolean.parseBoolean(configKey.getDefaultValue());
        }
        return Boolean.parseBoolean(trimmed);
    }

    @Transactional(readOnly = true)
    public List<SystemConfigResponse> getAll() {
        return systemConfigurationRepository.findAllByOrderByConfigGroupAscDisplayOrderAsc().stream()
                .map(this::mapToResponse)
                .toList();
    }

    @Transactional(readOnly = true)
    public Page<SystemConfigChangeLogResponse> getHistory(String configKey, Pageable pageable) {
        if (!systemConfigurationRepository.existsById(configKey)) {
            throw new ResourceNotFoundException("Không tìm thấy cấu hình với mã: " + configKey);
        }
        return changeLogRepository.findByConfigKeyOrderByChangedAtDesc(configKey, pageable)
                .map(this::mapToChangeLogResponse);
    }

    @Transactional
    public SystemConfigResponse update(String key, String rawValue, String actorEmail) {
        return update(key, rawValue, null, actorEmail);
    }

    @Transactional
    public SystemConfigResponse update(String key, String rawValue, String reason, String actorEmail) {
        if (rawValue == null || rawValue.trim().isEmpty()) {
            throw new IllegalArgumentException("Giá trị cấu hình không được để trống");
        }
        String value = rawValue.trim();

        SystemConfiguration config = systemConfigurationRepository.findById(key)
                .orElseThrow(() -> new ResourceNotFoundException("Không tìm thấy cấu hình với mã: " + key));

        if (!Boolean.TRUE.equals(config.getEditable())) {
            throw new IllegalArgumentException("Cấu hình này không được phép chỉnh sửa");
        }

        validateValue(config, value);
        if (ConfigKey.AI_NIGHT_ALLOWED_ACCESS_SOURCES.getKey().equals(key)) {
            value = normalizeNightAllowedAccessSources(value);
        }
        // #262: START = END bị từ chối TRƯỚC mọi ghi (DB, change log, audit, cache), đồng bộ AI và EV-N8
        if (isAfterHoursKey(key)) {
            requireDistinctAfterHours(key, value);
        }

        User actor = userRepository.findByEmail(actorEmail)
                .orElseThrow(() -> new UnauthorizedException("Không tìm thấy thông tin người dùng: " + actorEmail));

        String oldValue = config.getConfigValue();
        OffsetDateTime now = OffsetDateTime.now();

        config.setConfigValue(value);
        config.setUpdatedBy(actor);
        config.setUpdatedAt(now);

        SystemConfiguration saved = systemConfigurationRepository.save(config);

        SystemConfigurationChangeLog logEntry = SystemConfigurationChangeLog.builder()
                .configKey(key)
                .oldValue(oldValue)
                .newValue(value)
                .changedBy(actor)
                .changedAt(now)
                .reason(reason)
                .build();
        changeLogRepository.save(logEntry);

        // PR-AUDIT (B3): UPDATE / SYSTEM_CONFIG cùng transaction (giữ change log riêng ở trên). Lỗi ghi audit -> rollback,
        // cache bên dưới chưa bị ghi vì exception ném trước dòng cache.put.
        if (auditService != null) {
            auditService.record(com.fa26se040.icss.enums.AuditTargetType.SYSTEM_CONFIG,
                    com.fa26se040.icss.enums.AuditAction.UPDATE, key, null, null,
                    new com.fa26se040.icss.dto.accesscontrol.snapshot.SystemConfigAuditSnapshot(key, oldValue),
                    new com.fa26se040.icss.dto.accesscontrol.snapshot.SystemConfigAuditSnapshot(key, value),
                    reason, com.fa26se040.icss.dto.audit.AuditActor.user(actor));
        }

        // Update in-memory cache immediately so in-transaction reads see the new value
        cache.put(key, value);

        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    if ("AI_AFTER_HOUR_START".equals(key) || "AI_AFTER_HOUR_END".equals(key)) {
                        syncAfterHourToAi();
                    } else if (AI_RUNTIME_KEYS.contains(key)) {
                        syncAiRuntimeConfig();
                    }
                }

                @Override
                public void afterCompletion(int status) {
                    if (status != STATUS_COMMITTED) {
                        if (oldValue != null) {
                            cache.put(key, oldValue);
                        } else {
                            cache.remove(key);
                        }
                    }
                }
            });
        } else {
            if ("AI_AFTER_HOUR_START".equals(key) || "AI_AFTER_HOUR_END".equals(key)) {
                syncAfterHourToAi();
            } else if (AI_RUNTIME_KEYS.contains(key)) {
                syncAiRuntimeConfig();
            }
        }

        // EV-N8 (V115): đổi giờ ban đêm -> hệ thống cắt / huỷ lịch, cắt / tắt sự kiện đang mở trong CÙNG transaction.
        // Gọi SAU khi đã đăng ký afterCompletion ở trên: lỗi ở đây rollback cả việc lưu cấu hình và cache về giá trị cũ.
        // EV-N1: không còn thông báo "khu vực vượt giới hạn mới" khi đổi cấu hình sự kiện (BR-EV-29 bỏ).
        List<com.fa26se040.icss.dto.area.EventNightAdjustment> eventAdjustments = null;
        if (isAfterHoursKey(key)) {
            AreaService areaService = areaServiceProvider.getIfAvailable();
            if (areaService != null) {
                eventAdjustments = areaService.applyAfterHoursChange(now);
            }
        } else if (ConfigKey.SUSPICION_TTL_MINUTES.getKey().equals(key) && suspicionServiceProvider != null) {
            SuspicionService suspicionService = suspicionServiceProvider.getIfAvailable();
            if (suspicionService != null) {
                suspicionService.syncPendingDeadlines(Integer.parseInt(value));
            }
        }

        log.info("Cập nhật SystemConfiguration thành công: key={}, old={}, new={}, actor={}",
                key, oldValue, value, actorEmail);

        return mapToResponse(saved).withEventAdjustments(eventAdjustments);
    }

    private static boolean isAfterHoursKey(String key) {
        return ConfigKey.AI_AFTER_HOUR_START.getKey().equals(key) || ConfigKey.AI_AFTER_HOUR_END.getKey().equals(key);
    }

    /** Cùng câu với FE (SystemConfigPage.jsx) và ai-service (#262). */
    static final String AFTER_HOURS_SAME_MESSAGE = "Giờ bắt đầu và kết thúc ngoài giờ không được trùng nhau!";

    /**
     * #262: AI_AFTER_HOUR_START và AI_AFTER_HOUR_END không được bằng nhau. So giá trị mới (đã trim, đã qua kiểm định dạng ở
     * validateValue) với giá trị hiện hành của khoá còn lại, cả hai chuẩn hoá về HH:mm. Chỉ có endpoint sửa từng khoá
     * (PATCH /{configKey}) nên cặp sau khi áp = giá trị mới + giá trị hiện hành của khoá kia.
     */
    private void requireDistinctAfterHours(String key, String value) {
        ConfigKey other = ConfigKey.AI_AFTER_HOUR_START.getKey().equals(key)
                ? ConfigKey.AI_AFTER_HOUR_END : ConfigKey.AI_AFTER_HOUR_START;
        LocalTime newTime = LocalTime.parse(value).truncatedTo(ChronoUnit.MINUTES);
        if (newTime.equals(currentAfterHoursTime(other))) {
            throw new IllegalArgumentException(AFTER_HOURS_SAME_MESSAGE);
        }
    }

    /** Giá trị hiện hành theo HH:mm; sai định dạng -> mặc định của enum, cùng cách AfterHoursWindow đọc cấu hình. */
    private LocalTime currentAfterHoursTime(ConfigKey key) {
        try {
            return LocalTime.parse(getString(key)).truncatedTo(ChronoUnit.MINUTES);
        } catch (DateTimeParseException e) {
            return LocalTime.parse(key.getDefaultValue());
        }
    }

    private void syncAfterHourToAi() {
        if (edgeMqttControlService != null && edgeMqttControlService.isConnected()) {
            edgeMqttControlService.publishSystemConfig(getAiRuntimeConfigMap());
            if (aiServiceUrl == null || aiServiceUrl.isBlank()) {
                return;
            }
        }
        if (aiServiceUrl == null || aiServiceUrl.isBlank()) {
            return;
        }
        try {
            HttpHeaders headers = new HttpHeaders();
            headers.setContentType(MediaType.APPLICATION_JSON);
            Map<String, String> body = Map.of(
                    "start", getString(ConfigKey.AI_AFTER_HOUR_START),
                    "end", getString(ConfigKey.AI_AFTER_HOUR_END));
            aiRestTemplate.postForObject(aiServiceUrl + "/api/v1/system-config/after-hour",
                    new HttpEntity<>(body, headers), Map.class);
        } catch (Exception e) {
            log.warn("Could not sync after-hour configuration to AI service: {}", e.getMessage());
        }
    }

    /**
     * G4 P1: gửi lại toàn bộ cấu hình runtime AI (MQTT retained campus/edge/config/system + REST nếu có ai.service.url).
     * Dùng khi kích hoạt / rollback / gửi lại AI Profile. Trả true nếu đã gửi được qua MQTT.
     */
    public boolean publishAiRuntimeConfig() {
        boolean mqtt = edgeMqttControlService != null && edgeMqttControlService.isConnected();
        syncAiRuntimeConfig();
        return mqtt;
    }

    private void syncAiRuntimeConfig() {
        if (edgeMqttControlService != null && edgeMqttControlService.isConnected()) {
            edgeMqttControlService.publishSystemConfig(getAiRuntimeConfigMap());
            if (aiServiceUrl == null || aiServiceUrl.isBlank()) {
                return;
            }
        }
        if (aiServiceUrl == null || aiServiceUrl.isBlank()) {
            return;
        }
        try {
            HttpHeaders headers = new HttpHeaders();
            headers.setContentType(MediaType.APPLICATION_JSON);
            // Cùng nội dung với bản gửi qua MQTT (trừ giờ ngoài giờ: đi endpoint after-hour riêng)
            Map<String, Object> body = new HashMap<>(getAiRuntimeConfigMap());
            body.remove("after_hour_start");
            body.remove("after_hour_end");
            aiRestTemplate.postForObject(aiServiceUrl + "/api/v1/system-config/ai-runtime",
                    new HttpEntity<>(body, headers), Map.class);
            log.info("Synced AI runtime config to AI service: {}", body);
        } catch (Exception e) {
            log.warn("Could not sync AI runtime configuration to AI service: {}", e.getMessage());
        }
    }

    @EventListener(ApplicationReadyEvent.class)
    public void onApplicationReady() {
        log.info("Application ready - synchronizing initial AI configurations to AI service...");
        syncAfterHourToAi();
        syncAiRuntimeConfig();
    }

    public Map<String, Object> getAiRuntimeConfigMap() {
        Map<String, Object> map = new HashMap<>();
        // G4 P1 (V171): face_match_threshold, detection_confidence, face_confidence (giữ tên khoá cũ) cùng
        // identity_grace_seconds, identity_hold_seconds, unknown_marker_seconds, ai_profile_version lấy từ AI Profile ACTIVE
        map.putAll(aiProfileRuntimePart());
        map.put("after_hour_start", getString(ConfigKey.AI_AFTER_HOUR_START));
        map.put("after_hour_end", getString(ConfigKey.AI_AFTER_HOUR_END));
        map.put("night_allowed_access_sources", getNightAllowedAccessSources());
        map.put("unknown_alert_cooldown", getInt(ConfigKey.AI_UNKNOWN_ALERT_COOLDOWN_SECONDS));
        map.put("unauthorized_alert_cooldown", getInt(ConfigKey.AI_UNAUTHORIZED_ALERT_COOLDOWN_SECONDS));
        map.put("suspicious_motion_cooldown", getInt(ConfigKey.AI_SUSPICIOUS_MOTION_COOLDOWN_SECONDS));
        map.put("recording_retention_hours", getDouble(ConfigKey.RECORDING_RETENTION_HOURS));
        // V142: các tham số kỹ thuật (max_inactive_seconds, identity_grace/hold, cache TTL, timeout check-entry,
        // camera_unknown_min_interval, recording_segment_seconds, incident_start_delay) AI đọc từ .env, không gửi nữa
        map.put("incident_no_detection_timeout_seconds", getDouble(ConfigKey.INCIDENT_RECORDING_NO_DETECTION_TIMEOUT_SECONDS));
        // V180: nghi ngờ người nấp sau người có quyền (khớp RUNTIME_FIELDS của ai-service)
        map.put("tailgating_occlusion_ratio", getDouble(ConfigKey.AI_TAILGATING_OCCLUSION_RATIO));
        map.put("tailgating_min_duration_seconds", getDouble(ConfigKey.AI_TAILGATING_MIN_DURATION_SECONDS));
        map.put("tailgating_min_frames", getInt(ConfigKey.AI_TAILGATING_MIN_FRAMES));
        map.put("tailgating_edge_margin_ratio", getDouble(ConfigKey.AI_TAILGATING_EDGE_MARGIN_RATIO));
        map.put("tailgating_reappear_seconds", getDouble(ConfigKey.AI_TAILGATING_REAPPEAR_SECONDS));
        map.put("tailgating_reappear_radius_ratio", getDouble(ConfigKey.AI_TAILGATING_REAPPEAR_RADIUS_RATIO));
        map.put("tailgating_cooldown_seconds", getInt(ConfigKey.AI_TAILGATING_COOLDOWN_SECONDS));
        map.put("tailgating_gap_tolerance_seconds", getDouble(ConfigKey.AI_TAILGATING_GAP_TOLERANCE_SECONDS));
        // V182 (G4 P2+P3): thời gian tối đa edge chờ khung không còn phát hiện trước khi thay model (0 = thay ngay)
        map.put("model_swap_max_wait_seconds", getIntWithinBounds(ConfigKey.AI_MODEL_SWAP_MAX_WAIT_SECONDS));
        return map;
    }

    private Map<String, Object> aiProfileRuntimePart() {
        AiProfileService aiProfileService = aiProfileServiceProvider != null ? aiProfileServiceProvider.getIfAvailable() : null;
        if (aiProfileService == null) {
            return AiProfileService.fallbackRuntimePart();
        }
        try {
            return aiProfileService.getRuntimeConfigPart();
        } catch (Exception e) {
            log.warn("Không đọc được AI Profile ACTIVE, gửi tham số AI dự phòng: {}", e.getMessage());
            return AiProfileService.fallbackRuntimePart();
        }
    }

    @Transactional(readOnly = true)
    public int reloadCache() {
        refreshCache();
        return cache.size();
    }

    private void validateValue(SystemConfiguration config, String value) {
        String dataType = config.getDataType() != null ? config.getDataType().toUpperCase() : "STRING";
        switch (dataType) {
            case "INTEGER" -> {
                int intVal;
                try {
                    intVal = Integer.parseInt(value);
                } catch (NumberFormatException e) {
                    throw new IllegalArgumentException("Giá trị cấu hình phải là số nguyên");
                }
                validateReasonLengthConfig(config.getConfigKey(), intVal);
                validateGuestPurposeLengthConfig(config.getConfigKey(), intVal);
                if (config.getMinValue() != null && intVal < config.getMinValue().intValue()) {
                    throw new IllegalArgumentException("Giá trị không được nhỏ hơn " + config.getMinValue().intValue());
                }
                if (config.getMaxValue() != null && intVal > config.getMaxValue().intValue()) {
                    throw new IllegalArgumentException("Giá trị không được lớn hơn " + config.getMaxValue().intValue());
                }
                // V115 (EV-N1): bỏ ràng buộc chéo EVENT_MODE_MIN_MINUTES ≤ EVENT_MODE_MAX_HOURS × 60 cùng với EVENT_MODE_MAX_HOURS
                validateNotificationScanConfig(config.getConfigKey(), intVal);
            }
            case "DECIMAL" -> {
                BigDecimal decVal;
                try {
                    decVal = new BigDecimal(value);
                } catch (NumberFormatException e) {
                    throw new IllegalArgumentException("Giá trị cấu hình phải là số thập phân");
                }
                if (config.getMinValue() != null && decVal.compareTo(config.getMinValue()) < 0) {
                    throw new IllegalArgumentException("Giá trị không được nhỏ hơn " + config.getMinValue());
                }
                if (config.getMaxValue() != null && decVal.compareTo(config.getMaxValue()) > 0) {
                    throw new IllegalArgumentException("Giá trị không được lớn hơn " + config.getMaxValue());
                }
            }
            case "BOOLEAN" -> {
                if (!value.equalsIgnoreCase("true") && !value.equalsIgnoreCase("false")) {
                    throw new IllegalArgumentException("Giá trị cấu hình phải là 'true' hoặc 'false'");
                }
            }
            case "STRING" -> {
                if (value.length() > 255) {
                    throw new IllegalArgumentException("Độ dài giá trị cấu hình không được vượt quá 255 ký tự");
                }
                if ("AI_AFTER_HOUR_START".equals(config.getConfigKey()) || "AI_AFTER_HOUR_END".equals(config.getConfigKey())) {
                    try {
                        LocalTime.parse(value);
                    } catch (RuntimeException e) {
                        throw new IllegalArgumentException("Giờ after-hour phải theo định dạng HH:mm");
                    }
                }
                if (ConfigKey.ACCESS_REQUEST_SPONSOR_ALLOWED_AREA_TYPES.getKey().equals(config.getConfigKey())) {
                    validateSponsorAllowedAreaTypes(value);
                }
                if (ConfigKey.AI_NIGHT_ALLOWED_ACCESS_SOURCES.getKey().equals(config.getConfigKey())) {
                    normalizeNightAllowedAccessSources(value);
                }
                if (ConfigKey.INCIDENT_SEVERITY_DEFAULT.getKey().equals(config.getConfigKey())) {
                    validateIncidentSeverityDefault(value);
                }
            }
            default -> log.warn("Unknown dataType [{}] for config [{}]", dataType, config.getConfigKey());
        }
    }

    /**
     * V113: ràng buộc chéo chu kỳ quét của job thông báo, kiểm khi sửa khoá nào trong cặp cũng được (so với giá trị hiện hành
     * của khoá còn lại):
     * <ul>
     *   <li>NOTIFICATION_STARTING_SOON_SCAN_MINUTES &lt; NOTIFICATION_EXPIRING_SOON_LEAD_MINUTES: quét thưa hơn thời gian báo
     *   trước thì đơn có thể lọt, không được nhắc trước giờ bắt đầu</li>
     *   <li>NOTIFICATION_PENDING_OVERDUE_SCAN_MINUTES ≤ NOTIFICATION_PENDING_OVERDUE_HOURS × 60</li>
     * </ul>
     */
    private void validateNotificationScanConfig(String key, int value) {
        String scanSoon = ConfigKey.NOTIFICATION_STARTING_SOON_SCAN_MINUTES.getKey();
        String lead = ConfigKey.NOTIFICATION_EXPIRING_SOON_LEAD_MINUTES.getKey();
        String scanOverdue = ConfigKey.NOTIFICATION_PENDING_OVERDUE_SCAN_MINUTES.getKey();
        String overdueHours = ConfigKey.NOTIFICATION_PENDING_OVERDUE_HOURS.getKey();

        if (scanSoon.equals(key) || lead.equals(key)) {
            int currentScan = getInt(ConfigKey.NOTIFICATION_STARTING_SOON_SCAN_MINUTES);
            int currentLead = getInt(ConfigKey.NOTIFICATION_EXPIRING_SOON_LEAD_MINUTES);
            int newScan = scanSoon.equals(key) ? value : currentScan;
            int newLead = lead.equals(key) ? value : currentLead;
            if (newScan >= newLead) {
                throw new IllegalArgumentException("Chu kỳ quét nhắc sắp đến giờ (" + scanSoon + ") phải nhỏ hơn thời gian báo trước ("
                        + lead + "). Giá trị hiện hành: " + scanSoon + " = " + currentScan + " phút, " + lead + " = " + currentLead
                        + " phút; giá trị vừa nhập: " + key + " = " + value + " phút.");
            }
        }
        if (scanOverdue.equals(key) || overdueHours.equals(key)) {
            int currentScan = getInt(ConfigKey.NOTIFICATION_PENDING_OVERDUE_SCAN_MINUTES);
            int currentHours = getInt(ConfigKey.NOTIFICATION_PENDING_OVERDUE_HOURS);
            int newScan = scanOverdue.equals(key) ? value : currentScan;
            int newHours = overdueHours.equals(key) ? value : currentHours;
            if (newScan > newHours * 60) {
                String unit = overdueHours.equals(key) ? " giờ" : " phút";
                throw new IllegalArgumentException("Chu kỳ quét đơn tồn đọng (" + scanOverdue + ") không được lớn hơn ngưỡng tồn đọng ("
                        + overdueHours + " × 60 phút). Giá trị hiện hành: " + scanOverdue + " = " + currentScan + " phút, "
                        + overdueHours + " = " + currentHours + " giờ; giá trị vừa nhập: " + key + " = " + value + unit + ".");
            }
        }
    }

    /**
     * N1 (V120): độ dài mục đích lượt khách phải thoả 1 ≤ GUEST_PURPOSE_MIN_LENGTH < GUEST_PURPOSE_MAX_LENGTH ≤ độ dài cột
     * ({@link GuestRules#PURPOSE_STORAGE_MAX_LENGTH}). So với giá trị hiện hành của khoá còn lại (cùng mẫu độ dài lý do).
     */
    private void validateGuestPurposeLengthConfig(String key, int value) {
        if (ConfigKey.GUEST_PURPOSE_MIN_LENGTH.getKey().equals(key)) {
            if (value < 1) {
                throw new IllegalArgumentException("Độ dài tối thiểu của mục đích lượt khách phải từ 1 ký tự trở lên");
            }
            int currentMax = getInt(ConfigKey.GUEST_PURPOSE_MAX_LENGTH);
            if (value >= currentMax) {
                throw new IllegalArgumentException("Độ dài tối thiểu của mục đích lượt khách (" + value
                        + ") phải nhỏ hơn độ dài tối đa đang cấu hình (" + currentMax + ")");
            }
        } else if (ConfigKey.GUEST_PURPOSE_MAX_LENGTH.getKey().equals(key)) {
            if (value > GuestRules.PURPOSE_STORAGE_MAX_LENGTH) {
                throw new IllegalArgumentException("Độ dài tối đa của mục đích lượt khách không được vượt quá "
                        + GuestRules.PURPOSE_STORAGE_MAX_LENGTH + " ký tự (độ dài cột lưu mục đích trong cơ sở dữ liệu)");
            }
            int currentMin = getInt(ConfigKey.GUEST_PURPOSE_MIN_LENGTH);
            if (value <= currentMin) {
                throw new IllegalArgumentException("Độ dài tối đa của mục đích lượt khách (" + value
                        + ") phải lớn hơn độ dài tối thiểu đang cấu hình (" + currentMin + ")");
            }
        }
    }

    /**
     * Checklist 6.1 (V82): độ dài lý do phải thoả 1 ≤ REASON_MIN_LENGTH < REASON_MAX_LENGTH ≤ độ dài cột lưu lý do
     * ({@link ReasonValidator#STORAGE_MAX_LENGTH}). So với giá trị hiện hành của khoá còn lại. Kiểm trước khoảng min/max
     * trong metadata để câu báo lỗi nói rõ lý do.
     */
    private void validateReasonLengthConfig(String key, int value) {
        if (ConfigKey.REASON_MIN_LENGTH.getKey().equals(key)) {
            if (value < 1) {
                throw new IllegalArgumentException("Độ dài tối thiểu của lý do phải từ 1 ký tự trở lên");
            }
            int currentMax = getInt(ConfigKey.REASON_MAX_LENGTH);
            if (value >= currentMax) {
                throw new IllegalArgumentException("Độ dài tối thiểu của lý do (" + value
                        + ") phải nhỏ hơn độ dài tối đa đang cấu hình (" + currentMax + ")");
            }
        } else if (ConfigKey.REASON_MAX_LENGTH.getKey().equals(key)) {
            if (value > ReasonValidator.STORAGE_MAX_LENGTH) {
                throw new IllegalArgumentException("Độ dài tối đa của lý do không được vượt quá "
                        + ReasonValidator.STORAGE_MAX_LENGTH + " ký tự (độ dài cột lưu lý do trong cơ sở dữ liệu)");
            }
            int currentMin = getInt(ConfigKey.REASON_MIN_LENGTH);
            if (value <= currentMin) {
                throw new IllegalArgumentException("Độ dài tối đa của lý do (" + value
                        + ") phải lớn hơn độ dài tối thiểu đang cấu hình (" + currentMin + ")");
            }
        }
    }

    /** V90 (BR-SEV-03): INCIDENT_SEVERITY_DEFAULT phải là đúng tên một mức của IncidentSeverity. */
    private void validateIncidentSeverityDefault(String value) {
        try {
            com.fa26se040.icss.enums.IncidentSeverity.valueOf(value);
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("Mức độ mặc định của sự cố phải là một trong: "
                    + java.util.Arrays.stream(com.fa26se040.icss.enums.IncidentSeverity.values())
                            .map(Enum::name)
                            .collect(java.util.stream.Collectors.joining(", ")));
        }
    }

    private void validateSponsorAllowedAreaTypes(String value) {
        if (value == null || value.trim().isEmpty()) {
            throw new IllegalArgumentException("Danh sách loại khu vực cho phép bảo lãnh không được để trống");
        }
        String[] parts = value.split(",");
        boolean hasValid = false;
        for (String raw : parts) {
            String token = raw.trim();
            if (token.isEmpty()) {
                continue;
            }
            com.fa26se040.icss.enums.AreaLevel level;
            try {
                level = com.fa26se040.icss.enums.AreaLevel.valueOf(token);
            } catch (IllegalArgumentException e) {
                throw new IllegalArgumentException("Loại khu vực không hợp lệ: " + token);
            }
            if (level == com.fa26se040.icss.enums.AreaLevel.PUBLIC) {
                throw new IllegalArgumentException("Không cho phép bảo lãnh đối với khu vực Công khai (PUBLIC)");
            }
            if (level == com.fa26se040.icss.enums.AreaLevel.HIGHLY_CONFIDENTIAL) {
                throw new IllegalArgumentException("Không cho phép bảo lãnh đối với khu vực Bảo mật cao (HIGHLY_CONFIDENTIAL)");
            }
            hasValid = true;
        }
        if (!hasValid) {
            throw new IllegalArgumentException("Danh sách loại khu vực cho phép bảo lãnh không được để trống");
        }
    }

    public java.util.Set<com.fa26se040.icss.enums.AreaLevel> getSponsorAllowedAreaLevels() {
        String raw = getString(ConfigKey.ACCESS_REQUEST_SPONSOR_ALLOWED_AREA_TYPES);
        if (raw == null || raw.isBlank()) {
            return java.util.Set.of(com.fa26se040.icss.enums.AreaLevel.CONFIDENTIAL);
        }
        java.util.Set<com.fa26se040.icss.enums.AreaLevel> levels = new java.util.HashSet<>();
        for (String part : raw.split(",")) {
            String token = part.trim();
            if (!token.isEmpty()) {
                try {
                    com.fa26se040.icss.enums.AreaLevel al = com.fa26se040.icss.enums.AreaLevel.valueOf(token);
                    if (al != com.fa26se040.icss.enums.AreaLevel.PUBLIC && al != com.fa26se040.icss.enums.AreaLevel.HIGHLY_CONFIDENTIAL) {
                        levels.add(al);
                    }
                } catch (IllegalArgumentException ignored) {
                }
            }
        }
        return levels.isEmpty() ? java.util.Set.of(com.fa26se040.icss.enums.AreaLevel.CONFIDENTIAL) : levels;
    }

    /**
     * V150: kiểm và chuẩn hoá danh sách nguồn quyền miễn giờ giới nghiêm (CSV, bắt buộc >= 1 nguồn,
     * chỉ nhận 6 giá trị thuộc VALID_NIGHT_ALLOWED_SOURCES, bỏ trùng và sắp theo thứ tự chuẩn).
     */
    private String normalizeNightAllowedAccessSources(String value) {
        if (value == null || value.trim().isEmpty()) {
            throw new IllegalArgumentException("Danh sách nguồn quyền miễn giờ giới nghiêm phải chọn ít nhất 1 nguồn");
        }
        String[] parts = value.split(",", -1);
        Set<String> selected = new LinkedHashSet<>();
        for (String raw : parts) {
            String token = raw.trim().toUpperCase(Locale.ROOT);
            if (token.isEmpty()) {
                throw new IllegalArgumentException("Danh sách nguồn quyền miễn giờ giới nghiêm chứa phần tử rỗng không hợp lệ");
            }
            if (!VALID_NIGHT_ALLOWED_SOURCES.contains(token)) {
                throw new IllegalArgumentException("Nguồn quyền miễn giờ giới nghiêm không hợp lệ: " + token
                        + ". Chỉ chấp nhận: " + String.join(", ", VALID_NIGHT_ALLOWED_SOURCES));
            }
            selected.add(token);
        }
        if (selected.isEmpty()) {
            throw new IllegalArgumentException("Danh sách nguồn quyền miễn giờ giới nghiêm phải chọn ít nhất 1 nguồn");
        }
        return NIGHT_ALLOWED_ACCESS_SOURCE_OPTIONS.stream()
                .map(ConfigOptionResponse::value)
                .filter(selected::contains)
                .collect(java.util.stream.Collectors.joining(","));
    }

    public List<String> getNightAllowedAccessSources() {
        String raw = getString(ConfigKey.AI_NIGHT_ALLOWED_ACCESS_SOURCES);
        Set<String> selected = new LinkedHashSet<>();
        if (raw != null && !raw.isBlank()) {
            for (String part : raw.split(",")) {
                String token = part.trim().toUpperCase(Locale.ROOT);
                if (VALID_NIGHT_ALLOWED_SOURCES.contains(token)) {
                    selected.add(token);
                }
            }
        }
        if (selected.isEmpty()) {
            for (String part : ConfigKey.AI_NIGHT_ALLOWED_ACCESS_SOURCES.getDefaultValue().split(",")) {
                selected.add(part.trim());
            }
        }
        return NIGHT_ALLOWED_ACCESS_SOURCE_OPTIONS.stream()
                .map(ConfigOptionResponse::value)
                .filter(selected::contains)
                .toList();
    }

    private SystemConfigResponse mapToResponse(SystemConfiguration config) {
        String updatedByEmail = null;
        String updatedByName = null;
        if (config.getUpdatedBy() != null) {
            updatedByEmail = config.getUpdatedBy().getEmail();
            updatedByName = config.getUpdatedBy().getFullName();
        }
        List<ConfigOptionResponse> options = resolveConfigOptions(config.getConfigKey());
        Boolean multiSelect = options != null
                ? ConfigKey.AI_NIGHT_ALLOWED_ACCESS_SOURCES.getKey().equals(config.getConfigKey())
                : null;
        return new SystemConfigResponse(
                config.getConfigKey(),
                config.getConfigValue(),
                config.getDataType(),
                config.getMinValue(),
                config.getMaxValue(),
                config.getUnit(),
                config.getConfigGroup(),
                config.getDisplayOrder(),
                config.getDescription(),
                config.getTooltip(),
                config.getEditable(),
                config.getUpdatedAt(),
                updatedByEmail,
                updatedByName,
                null,
                options,
                multiSelect
        );
    }

    private static List<ConfigOptionResponse> resolveConfigOptions(String configKey) {
        if (ConfigKey.AI_NIGHT_ALLOWED_ACCESS_SOURCES.getKey().equals(configKey)) {
            return NIGHT_ALLOWED_ACCESS_SOURCE_OPTIONS;
        }
        if (ConfigKey.ACCESS_REQUEST_SPONSOR_ALLOWED_AREA_TYPES.getKey().equals(configKey)) {
            return SPONSOR_ALLOWED_AREA_TYPE_OPTIONS;
        }
        if (ConfigKey.INCIDENT_SEVERITY_DEFAULT.getKey().equals(configKey)) {
            return INCIDENT_SEVERITY_OPTIONS;
        }
        return null;
    }

    private SystemConfigChangeLogResponse mapToChangeLogResponse(SystemConfigurationChangeLog changeLog) {
        String changedByEmail = null;
        String changedByName = null;
        if (changeLog.getChangedBy() != null) {
            changedByEmail = changeLog.getChangedBy().getEmail();
            changedByName = changeLog.getChangedBy().getFullName();
        }
        return new SystemConfigChangeLogResponse(
                changeLog.getId(),
                changeLog.getConfigKey(),
                changeLog.getOldValue(),
                changeLog.getNewValue(),
                changeLog.getChangedAt(),
                changedByEmail,
                changedByName,
                changeLog.getReason()
        );
    }
}
