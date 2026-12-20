package com.fa26se040.icss.service;

import com.fa26se040.icss.controller.SystemConfigController;
import com.fa26se040.icss.dto.audit.AuditActor;
import com.fa26se040.icss.dto.systemconfig.SystemConfigResponse;
import com.fa26se040.icss.entity.SystemConfiguration;
import com.fa26se040.icss.entity.SystemConfigurationChangeLog;
import com.fa26se040.icss.entity.User;
import com.fa26se040.icss.enums.AuditAction;
import com.fa26se040.icss.enums.AuditTargetType;
import com.fa26se040.icss.enums.ConfigKey;
import com.fa26se040.icss.exception.GlobalExceptionHandler;
import com.fa26se040.icss.repository.SystemConfigurationChangeLogRepository;
import com.fa26se040.icss.repository.SystemConfigurationRepository;
import com.fa26se040.icss.repository.UserRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.http.MediaType;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.validation.Errors;
import org.springframework.validation.Validator;
import org.mockito.ArgumentCaptor;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.math.BigDecimal;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@ExtendWith(MockitoExtension.class)
class SystemConfigServiceTest {

    @Mock
    private SystemConfigurationRepository systemConfigurationRepository;

    @Mock
    private SystemConfigurationChangeLogRepository changeLogRepository;

    @Mock
    private UserRepository userRepository;

    @InjectMocks
    private SystemConfigService systemConfigService;

    private User adminUser;
    private SystemConfiguration maxMembersConfig;
    private SystemConfiguration readOnlyConfig;

    @BeforeEach
    void setUp() {
        adminUser = User.builder()
                .id(UUID.randomUUID())
                .email("admin@fpt.edu.vn")
                .fullName("Quản trị viên")
                .build();

        maxMembersConfig = SystemConfiguration.builder()
                .configKey(ConfigKey.ACCESS_REQUEST_MAX_GROUP_MEMBERS.getKey())
                .configValue("30")
                .dataType("INTEGER")
                .minValue(BigDecimal.valueOf(1))
                .maxValue(BigDecimal.valueOf(100))
                .unit("người")
                .configGroup("ACCESS_REQUEST")
                .displayOrder(1)
                .description("Số thành viên tối đa")
                .editable(true)
                .updatedAt(OffsetDateTime.now())
                .build();

        readOnlyConfig = SystemConfiguration.builder()
                .configKey("READ_ONLY_KEY")
                .configValue("system_fixed")
                .dataType("STRING")
                .editable(false)
                .build();
    }

    @Test
    void timingBudget_acceptsExactlyFourSeconds() {
        mockTimingConfigs("1.4", "1.0");
        allowConfigSave();

        var result = systemConfigService.update(ConfigKey.AI_IDENTITY_GRACE_SECONDS.getKey(), "1.5", adminUser.getEmail());

        assertEquals("1.5", result.configValue());
        verify(changeLogRepository).save(any());
    }

    @ParameterizedTest
    @CsvSource({
            "AI_IDENTITY_GRACE_SECONDS, Thời gian chờ nhận diện khuôn mặt",
            "AI_IDENTITY_HOLD_SECONDS, Thời gian chờ trước khi chốt kết quả nhận diện"
    })
    void timingBudget_rejectsAnIncreaseBeforeWriting(String key, String label) {
        List<SystemConfiguration> configs = mockTimingConfigs("1.0", "1.0");
        when(systemConfigurationRepository.findAll()).thenReturn(configs);
        systemConfigService.initCache();
        AuditService audit = mock(AuditService.class);
        EdgeMqttControlService mqtt = mock(EdgeMqttControlService.class);
        ReflectionTestUtils.setField(systemConfigService, "auditService", audit);
        ReflectionTestUtils.setField(systemConfigService, "edgeMqttControlService", mqtt);

        var error = assertThrows(IllegalArgumentException.class,
                () -> systemConfigService.update(key, "1.8", adminUser.getEmail()));
        String parts = key.equals("AI_IDENTITY_GRACE_SECONDS") ? "1,8 giây, chờ chốt kết quả nhận diện 1 giây"
                : "1 giây, chờ chốt kết quả nhận diện 1,8 giây";
        assertEquals("Tổng thời gian chờ là 4,3 giây (chờ nhận diện khuôn mặt " + parts
                + ", chờ kiểm tra quyền 1,5 giây), vượt giới hạn 4 giây. "
                + label + " có thể đặt tối đa 1,5 giây.", error.getMessage());
        assertEquals("1.0", systemConfigService.getString(ConfigKey.valueOf(key)));
        verify(systemConfigurationRepository, never()).save(any());
        verifyNoInteractions(changeLogRepository, userRepository, audit, mqtt);
    }

    @ParameterizedTest
    @CsvSource({"2.5", "3.0"})
    void timingBudget_acceptsReductionOrSameValueWhenAlreadyOver(String proposed) {
        mockTimingConfigs("3.0", "1.0");
        allowConfigSave();

        var result = systemConfigService.update(ConfigKey.AI_IDENTITY_GRACE_SECONDS.getKey(), proposed, adminUser.getEmail());

        assertEquals(proposed, result.configValue());
        verify(changeLogRepository).save(any());
    }

    @Test
    void timingBudget_doesNotApplyToOtherSettings() {
        when(systemConfigurationRepository.findById(maxMembersConfig.getConfigKey()))
                .thenReturn(Optional.of(maxMembersConfig));
        allowConfigSave();

        var result = systemConfigService.update(maxMembersConfig.getConfigKey(), "31", adminUser.getEmail());

        assertEquals("31", result.configValue());
        verify(systemConfigurationRepository, never()).findByConfigKeyInOrderByConfigKeyAsc(any());
    }

    @Test
    void timingBudget_patchReturnsVietnameseMessageAndClampsMaximumToZero() throws Exception {
        mockTimingConfigs("0.0", "2.7");
        ReflectionTestUtils.setField(systemConfigService, "accessCheckTimeoutSeconds", 2.1);
        ReflectionTestUtils.setField(systemConfigService, "alertTargetSeconds", 4.2);
        Validator noValidation = new Validator() {
            @Override
            public boolean supports(Class<?> clazz) {
                return true;
            }

            @Override
            public void validate(Object target, Errors errors) {
            }
        };
        MockMvc mockMvc = MockMvcBuilders
                .standaloneSetup(new SystemConfigController(systemConfigService, mock(ReasonValidator.class), mock(GuestRules.class)))
                .setControllerAdvice(new GlobalExceptionHandler())
                .setValidator(noValidation)
                .build();

        mockMvc.perform(patch("/api/system-configurations/AI_IDENTITY_GRACE_SECONDS")
                        .principal(new UsernamePasswordAuthenticationToken(adminUser.getEmail(), null))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"configValue":"0.1","reason":"Kiểm tra ngân sách thời gian"}
                                """))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value("Tổng thời gian chờ là 4,9 giây (chờ nhận diện khuôn mặt 0,1 giây, "
                        + "chờ chốt kết quả nhận diện 2,7 giây, chờ kiểm tra quyền 2,1 giây), vượt giới hạn 4,2 giây. "
                        + "Thời gian chờ nhận diện khuôn mặt có thể đặt tối đa 0 giây."));
    }

    private List<SystemConfiguration> mockTimingConfigs(String grace, String hold) {
        var graceKey = ConfigKey.AI_IDENTITY_GRACE_SECONDS;
        var holdKey = ConfigKey.AI_IDENTITY_HOLD_SECONDS;
        List<SystemConfiguration> configs = List.of(timingConfig(graceKey, grace), timingConfig(holdKey, hold));
        when(systemConfigurationRepository.findByConfigKeyInOrderByConfigKeyAsc(List.of(graceKey.getKey(), holdKey.getKey())))
                .thenReturn(configs);
        return configs;
    }

    private static SystemConfiguration timingConfig(ConfigKey key, String value) {
        return SystemConfiguration.builder().configKey(key.getKey()).configValue(value)
                .dataType("DECIMAL").minValue(BigDecimal.ZERO).maxValue(BigDecimal.valueOf(3))
                .configGroup("AI_CONFIG").editable(true).build();
    }

    private void allowConfigSave() {
        when(userRepository.findByEmail(adminUser.getEmail())).thenReturn(Optional.of(adminUser));
        when(systemConfigurationRepository.save(any(SystemConfiguration.class))).thenAnswer(i -> i.getArgument(0));
    }

    @Test
    @DisplayName("1. getInt trả đúng giá trị từ cache")
    void getInt_ReturnsValueFromCache() {
        when(systemConfigurationRepository.findAll()).thenReturn(List.of(maxMembersConfig));
        systemConfigService.initCache();

        int result = systemConfigService.getInt(ConfigKey.ACCESS_REQUEST_MAX_GROUP_MEMBERS);

        assertEquals(30, result);
    }

    @Test
    @DisplayName("2. getInt khi thiếu key trong cache thì trả defaultValue, không ném exception")
    void getInt_MissingKey_ReturnsDefaultValue() {
        when(systemConfigurationRepository.findAll()).thenReturn(List.of());
        systemConfigService.initCache();

        int result = systemConfigService.getInt(ConfigKey.ACCESS_REQUEST_MAX_GROUP_MEMBERS);

        assertEquals(30, result);
    }

    @Test
    @DisplayName("3. update vượt maxValue ném IllegalArgumentException")
    void update_ExceedsMaxValue_ThrowsIllegalArgumentException() {
        when(systemConfigurationRepository.findById(ConfigKey.ACCESS_REQUEST_MAX_GROUP_MEMBERS.getKey()))
                .thenReturn(Optional.of(maxMembersConfig));

        IllegalArgumentException ex = assertThrows(
                IllegalArgumentException.class,
                () -> systemConfigService.update(
                        ConfigKey.ACCESS_REQUEST_MAX_GROUP_MEMBERS.getKey(),
                        "101",
                        adminUser.getEmail()
                )
        );

        assertTrue(ex.getMessage().contains("không được lớn hơn"));
    }

    @Test
    @DisplayName("4. update sai kiểu dữ liệu (chữ cho INTEGER) ném IllegalArgumentException")
    void update_InvalidType_ThrowsIllegalArgumentException() {
        when(systemConfigurationRepository.findById(ConfigKey.ACCESS_REQUEST_MAX_GROUP_MEMBERS.getKey()))
                .thenReturn(Optional.of(maxMembersConfig));

        IllegalArgumentException ex = assertThrows(
                IllegalArgumentException.class,
                () -> systemConfigService.update(
                        ConfigKey.ACCESS_REQUEST_MAX_GROUP_MEMBERS.getKey(),
                        "not_a_number",
                        adminUser.getEmail()
                )
        );

        assertTrue(ex.getMessage().contains("phải là số nguyên"));
    }

    @Test
    @DisplayName("5. update khi editable = false ném IllegalArgumentException")
    void update_NotEditable_ThrowsIllegalArgumentException() {
        when(systemConfigurationRepository.findById("READ_ONLY_KEY"))
                .thenReturn(Optional.of(readOnlyConfig));

        IllegalArgumentException ex = assertThrows(
                IllegalArgumentException.class,
                () -> systemConfigService.update(
                        "READ_ONLY_KEY",
                        "new_val",
                        adminUser.getEmail()
                )
        );

        assertTrue(ex.getMessage().contains("không được phép chỉnh sửa"));
    }

    @Test
    @DisplayName("6. update thành công thì cache đổi ngay và ghi đúng 1 change log")
    void update_Success_UpdatesCacheAndWritesChangeLog() {
        when(systemConfigurationRepository.findAll()).thenReturn(List.of(maxMembersConfig));
        systemConfigService.initCache();
        assertEquals(30, systemConfigService.getInt(ConfigKey.ACCESS_REQUEST_MAX_GROUP_MEMBERS));

        when(systemConfigurationRepository.findById(ConfigKey.ACCESS_REQUEST_MAX_GROUP_MEMBERS.getKey()))
                .thenReturn(Optional.of(maxMembersConfig));
        when(userRepository.findByEmail(adminUser.getEmail())).thenReturn(Optional.of(adminUser));
        when(systemConfigurationRepository.save(any(SystemConfiguration.class))).thenAnswer(i -> i.getArgument(0));

        SystemConfigResponse response = systemConfigService.update(
                ConfigKey.ACCESS_REQUEST_MAX_GROUP_MEMBERS.getKey(),
                "50",
                adminUser.getEmail()
        );

        assertNotNull(response);
        assertEquals("50", response.configValue());
        assertEquals("admin@fpt.edu.vn", response.updatedByEmail());

        // Cache đổi ngay lập tức
        assertEquals(50, systemConfigService.getInt(ConfigKey.ACCESS_REQUEST_MAX_GROUP_MEMBERS));

        // Ghi đúng 1 change log
        ArgumentCaptor<SystemConfigurationChangeLog> logCaptor = ArgumentCaptor.forClass(SystemConfigurationChangeLog.class);
        verify(changeLogRepository).save(logCaptor.capture());
        SystemConfigurationChangeLog savedLog = logCaptor.getValue();
        assertEquals("ACCESS_REQUEST_MAX_GROUP_MEMBERS", savedLog.getConfigKey());
        assertEquals("30", savedLog.getOldValue());
        assertEquals("50", savedLog.getNewValue());
        assertEquals(adminUser, savedLog.getChangedBy());
    }

    @Test
    @DisplayName("7. getBoolean với giá trị rác trả default không ném exception")
    void getBoolean_InvalidValue_ReturnsDefaultWithoutException() {
        SystemConfiguration invalidBoolConfig = SystemConfiguration.builder()
                .configKey(ConfigKey.ACCESS_REQUEST_GROUP_ALLOWED_IN_PRIVATE.getKey())
                .configValue("invalid_boolean_string")
                .dataType("BOOLEAN")
                .editable(true)
                .build();

        when(systemConfigurationRepository.findAll()).thenReturn(List.of(invalidBoolConfig));
        systemConfigService.initCache();

        boolean result = systemConfigService.getBoolean(ConfigKey.ACCESS_REQUEST_GROUP_ALLOWED_IN_PRIVATE);

        // Default value của ACCESS_REQUEST_GROUP_ALLOWED_IN_PRIVATE là false
        assertFalse(result);
    }

    @Test
    @DisplayName("8. update thành công thì cache chỉ đổi SAU khi commit")
    void update_Success_CacheUpdatesOnlyAfterCommit() {
        when(systemConfigurationRepository.findAll()).thenReturn(List.of(maxMembersConfig));
        systemConfigService.initCache();
        assertEquals(30, systemConfigService.getInt(ConfigKey.ACCESS_REQUEST_MAX_GROUP_MEMBERS));

        when(systemConfigurationRepository.findById(ConfigKey.ACCESS_REQUEST_MAX_GROUP_MEMBERS.getKey()))
                .thenReturn(Optional.of(maxMembersConfig));
        when(userRepository.findByEmail(adminUser.getEmail())).thenReturn(Optional.of(adminUser));
        when(systemConfigurationRepository.save(any(SystemConfiguration.class))).thenAnswer(i -> i.getArgument(0));

        TransactionSynchronizationManager.initSynchronization();
        try {
            systemConfigService.update(
                    ConfigKey.ACCESS_REQUEST_MAX_GROUP_MEMBERS.getKey(),
                    "50",
                    adminUser.getEmail()
            );

            // Trong transaction: Cache đã được cập nhật giá trị mới (50) để các lời gọi cùng transaction đọc được
            assertEquals(50, systemConfigService.getInt(ConfigKey.ACCESS_REQUEST_MAX_GROUP_MEMBERS));

            // Giả lập rollback transaction: Cache phải được khôi phục về giá trị cũ (30)
            for (TransactionSynchronization sync : TransactionSynchronizationManager.getSynchronizations()) {
                sync.afterCompletion(TransactionSynchronization.STATUS_ROLLED_BACK);
            }
            assertEquals(30, systemConfigService.getInt(ConfigKey.ACCESS_REQUEST_MAX_GROUP_MEMBERS));
        } finally {
            TransactionSynchronizationManager.clearSynchronization();
        }
    }

    @Test
    @DisplayName("getDouble returns parsed double value from cache or default fallback")
    void testGetDouble_ValidAndDefault() {
        SystemConfiguration config = SystemConfiguration.builder()
                .configKey(ConfigKey.RECORDING_RETENTION_HOURS.getKey())
                .configValue("12.5")
                .dataType("DECIMAL")
                .build();
        when(systemConfigurationRepository.findAll()).thenReturn(List.of(config));
        systemConfigService.initCache();

        assertEquals(12.5, systemConfigService.getDouble(ConfigKey.RECORDING_RETENTION_HOURS));
        assertEquals(30, systemConfigService.getInt(ConfigKey.AI_UNKNOWN_ALERT_COOLDOWN_SECONDS));
    }

    @Test
    @DisplayName("V150 + G4 P1 + G1 + V178 + V180 + V182 + V184 + V191: getAiRuntimeConfigMap gửi 22 khoá (11 khoá cấu hình + 11 khoá AI Profile), gồm night_allowed_access_sources mặc định 4 nguồn")
    void testGetAiRuntimeConfigMap_AdminKeysWithDefaults() {
        when(systemConfigurationRepository.findAll()).thenReturn(List.of());
        systemConfigService.initCache();

        var map = systemConfigService.getAiRuntimeConfigMap();
        assertNotNull(map);
        // Không có AiProfileService (dựng tay): phần AI Profile dùng giá trị dự phòng, ai_profile_version null
        assertEquals(20, map.size());
        assertEquals(0.50, map.get("face_match_threshold"));
        assertEquals(0.25, map.get("animal_detection_confidence"));
        assertEquals(1.5, map.get("identity_grace_seconds"));
        assertEquals(1.0, map.get("identity_hold_seconds"));
        // V197: 3 tham số unknown_marker_seconds, suspicious_motion_min_duration, suspicious_motion_confirm_seconds không còn trong payload
        assertFalse(map.containsKey("unknown_marker_seconds"));
        assertFalse(map.containsKey("suspicious_motion_min_duration"));
        assertFalse(map.containsKey("suspicious_motion_confirm_seconds"));
        assertEquals(1.5, map.get("access_check_timeout_seconds"));
        assertFalse(map.containsKey("alert_target_seconds"));
        assertTrue(map.containsKey("ai_profile_version"));
        assertNull(map.get("ai_profile_version"));
        assertEquals(0.35, map.get("detection_confidence"));
        assertEquals(0.45, map.get("face_confidence"));
        assertEquals("22:00", map.get("after_hour_start"));
        assertEquals("06:00", map.get("after_hour_end"));
        assertEquals(
                List.of("ASSIGNED_PERSONNEL", "ACCESS_REQUEST", "GUEST_VISIT", "INCIDENT_RESPONSE"),
                map.get("night_allowed_access_sources")
        );
        assertEquals(30, map.get("unknown_alert_cooldown"));
        assertEquals(30, map.get("unauthorized_alert_cooldown"));
        assertEquals(30, map.get("suspicious_motion_cooldown"));
        // V178: công tắc chuyển động lạ chuyển sang cài đặt theo camera, không còn trong payload hệ thống
        assertFalse(map.containsKey("suspicious_motion_enabled"));
        assertEquals(0.5, map.get("recording_retention_hours"));
        assertEquals(0.0, map.get("incident_no_detection_timeout_seconds"));
        // V191: 7 tham số kỹ thuật tailgating đã chuyển sang config mặc định ở AI Service
        assertEquals(30, map.get("tailgating_cooldown_seconds"));
        // V195/V196: độ nhạy liveness mặc định 0.3 (cho chỉnh 0.25–0.40 trên màn hình admin)
        assertEquals(0.3, map.get("liveness_model_threshold"));
        // V201: thời gian tối đa CHỜ XÁC MINH khi mặt quá nhỏ để kiểm tra người thật, mặc định 3 giây (admin chỉnh 1–3)
        assertEquals(3.0, map.get("liveness_pending_max_seconds"));
        // V182 (G4 P2+P3): thời gian tối đa edge chờ khung không còn phát hiện trước khi thay model
        assertEquals(120, map.get("model_swap_max_wait_seconds"));
    }

    @Test
    @DisplayName("V150: cập nhật AI_NIGHT_ALLOWED_ACCESS_SOURCES hợp lệ -> chuẩn hoá CSV, ghi audit, cập nhật runtime-config và sync MQTT")
    void updateNightAllowedAccessSources_ValidValue_NormalizesAuditsAndSyncs() {
        String key = ConfigKey.AI_NIGHT_ALLOWED_ACCESS_SOURCES.getKey();
        SystemConfiguration nightConfig = SystemConfiguration.builder()
                .configKey(key)
                .configValue(ConfigKey.AI_NIGHT_ALLOWED_ACCESS_SOURCES.getDefaultValue())
                .dataType("STRING")
                .configGroup("AI_CONFIG")
                .displayOrder(12)
                .description("Nguồn quyền miễn giờ giới nghiêm")
                .editable(true)
                .build();

        AuditService mockAudit = mock(AuditService.class);
        EdgeMqttControlService mockMqtt = mock(EdgeMqttControlService.class);
        when(mockMqtt.isConnected()).thenReturn(true);
        ReflectionTestUtils.setField(systemConfigService, "auditService", mockAudit);
        ReflectionTestUtils.setField(systemConfigService, "edgeMqttControlService", mockMqtt);

        when(systemConfigurationRepository.findById(key)).thenReturn(Optional.of(nightConfig));
        when(userRepository.findByEmail(adminUser.getEmail())).thenReturn(Optional.of(adminUser));
        when(systemConfigurationRepository.save(any(SystemConfiguration.class))).thenAnswer(i -> i.getArgument(0));

        SystemConfigResponse response = systemConfigService.update(
                key,
                " guest_visit , ASSIGNED_PERSONNEL , GUEST_VISIT , open_event ",
                "Mở thử nghiệm sự kiện tối và bỏ đơn tạm thời",
                adminUser.getEmail()
        );

        assertEquals("ASSIGNED_PERSONNEL,GUEST_VISIT,OPEN_EVENT", response.configValue());
        assertNotNull(response.options());
        assertEquals(6, response.options().size());
        assertEquals(
                List.of("ASSIGNED_PERSONNEL", "GUEST_VISIT", "OPEN_EVENT"),
                systemConfigService.getAiRuntimeConfigMap().get("night_allowed_access_sources")
        );

        ArgumentCaptor<SystemConfigurationChangeLog> logCaptor = ArgumentCaptor.forClass(SystemConfigurationChangeLog.class);
        verify(changeLogRepository).save(logCaptor.capture());
        assertEquals("ASSIGNED_PERSONNEL,GUEST_VISIT,OPEN_EVENT", logCaptor.getValue().getNewValue());
        verify(mockAudit).record(eq(AuditTargetType.SYSTEM_CONFIG), eq(AuditAction.UPDATE), eq(key),
                any(), any(), any(), any(), eq("Mở thử nghiệm sự kiện tối và bỏ đơn tạm thời"), any(AuditActor.class));
        verify(mockMqtt).publishSystemConfig(anyMap());
    }

    @Test
    @DisplayName("V150: từ chối giá trị lạ, NONE, phần tử rỗng hoặc danh sách rỗng cho AI_NIGHT_ALLOWED_ACCESS_SOURCES")
    void updateNightAllowedAccessSources_InvalidOrEmpty_ThrowsIllegalArgumentException() {
        String key = ConfigKey.AI_NIGHT_ALLOWED_ACCESS_SOURCES.getKey();
        SystemConfiguration nightConfig = SystemConfiguration.builder()
                .configKey(key)
                .configValue(ConfigKey.AI_NIGHT_ALLOWED_ACCESS_SOURCES.getDefaultValue())
                .dataType("STRING")
                .configGroup("AI_CONFIG")
                .editable(true)
                .build();

        // Danh sách rỗng bị chặn ngay trước findById
        for (String empty : List.of("", "   ")) {
            assertThrows(IllegalArgumentException.class,
                    () -> systemConfigService.update(key, empty, "Lý do kiểm thử", adminUser.getEmail()));
        }

        when(systemConfigurationRepository.findById(key)).thenReturn(Optional.of(nightConfig));
        for (String invalid : List.of(
                "UNKNOWN_SOURCE",
                "NONE",
                "ASSIGNED_PERSONNEL,INVALID_VAL",
                "ASSIGNED_PERSONNEL,",
                ",ACCESS_REQUEST",
                "ASSIGNED_PERSONNEL,,GUEST_VISIT"
        )) {
            assertThrows(IllegalArgumentException.class,
                    () -> systemConfigService.update(key, invalid, "Lý do kiểm thử", adminUser.getEmail()),
                    "Phải từ chối giá trị không hợp lệ: " + invalid);
        }
        verify(systemConfigurationRepository, never()).save(any());
    }

    @Test
    @DisplayName("V150 / V151: getAll gắn options tiếng Việt cho AI_NIGHT_ALLOWED_ACCESS_SOURCES, ACCESS_REQUEST_SPONSOR_ALLOWED_AREA_TYPES và INCIDENT_SEVERITY_DEFAULT; khoá khác giữ options = null")
    void getAll_AttachesOptionsToSupportedKeysOnly() {
        SystemConfiguration nightConfig = SystemConfiguration.builder()
                .configKey(ConfigKey.AI_NIGHT_ALLOWED_ACCESS_SOURCES.getKey())
                .configValue(ConfigKey.AI_NIGHT_ALLOWED_ACCESS_SOURCES.getDefaultValue())
                .dataType("STRING")
                .configGroup("AI_CONFIG")
                .displayOrder(12)
                .description("Nguồn quyền miễn giờ giới nghiêm")
                .editable(true)
                .build();
        SystemConfiguration sponsorConfig = SystemConfiguration.builder()
                .configKey(ConfigKey.ACCESS_REQUEST_SPONSOR_ALLOWED_AREA_TYPES.getKey())
                .configValue("CONFIDENTIAL")
                .dataType("STRING")
                .configGroup("ACCESS_REQUEST")
                .displayOrder(6)
                .description("Loại khu vực được bảo lãnh thành viên")
                .editable(true)
                .build();
        SystemConfiguration severityConfig = SystemConfiguration.builder()
                .configKey(ConfigKey.INCIDENT_SEVERITY_DEFAULT.getKey())
                .configValue("MEDIUM")
                .dataType("STRING")
                .configGroup("SECURITY")
                .displayOrder(62)
                .description("Mức độ mặc định khi tạo sự cố an ninh")
                .editable(true)
                .build();
        when(systemConfigurationRepository.findAllByOrderByConfigGroupAscDisplayOrderAsc())
                .thenReturn(List.of(maxMembersConfig, nightConfig, sponsorConfig, severityConfig));

        List<SystemConfigResponse> responses = systemConfigService.getAll();
        assertEquals(4, responses.size());
        assertNull(responses.get(0).options());
        assertNull(responses.get(0).multiSelect());
        assertNotNull(responses.get(1).options());
        assertEquals(6, responses.get(1).options().size());
        assertEquals(Boolean.TRUE, responses.get(1).multiSelect());
        assertNotNull(responses.get(2).options());
        assertEquals(1, responses.get(2).options().size());
        assertEquals("Bảo mật", responses.get(2).options().get(0).label());
        assertEquals(Boolean.FALSE, responses.get(2).multiSelect());
        assertNotNull(responses.get(3).options());
        assertEquals(3, responses.get(3).options().size());
        assertEquals(List.of("Trung bình", "Cao", "Nghiêm trọng"),
                responses.get(3).options().stream().map(o -> o.label()).toList());
        assertEquals(Boolean.FALSE, responses.get(3).multiSelect());
    }

    @Test
    @DisplayName("V150: PATCH /api/system-configurations/AI_NIGHT_ALLOWED_ACCESS_SOURCES với giá trị lạ -> HTTP 400")
    void patchNightAllowedSources_InvalidValue_Returns400() throws Exception {
        String key = ConfigKey.AI_NIGHT_ALLOWED_ACCESS_SOURCES.getKey();
        SystemConfiguration nightConfig = SystemConfiguration.builder()
                .configKey(key)
                .configValue(ConfigKey.AI_NIGHT_ALLOWED_ACCESS_SOURCES.getDefaultValue())
                .dataType("STRING")
                .configGroup("AI_CONFIG")
                .editable(true)
                .build();
        when(systemConfigurationRepository.findById(key)).thenReturn(Optional.of(nightConfig));

        Validator noValidation = new Validator() {
            @Override
            public boolean supports(Class<?> clazz) {
                return true;
            }

            @Override
            public void validate(Object target, Errors errors) {
            }
        };
        MockMvc mockMvc = MockMvcBuilders
                .standaloneSetup(new SystemConfigController(systemConfigService, mock(ReasonValidator.class), mock(GuestRules.class)))
                .setControllerAdvice(new GlobalExceptionHandler())
                .setValidator(noValidation)
                .build();

        mockMvc.perform(patch("/api/system-configurations/{configKey}", key)
                        .principal(new UsernamePasswordAuthenticationToken(adminUser.getEmail(), null))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"configValue\":\"ASSIGNED_PERSONNEL,STRANGE_SOURCE\",\"reason\":\"Kiểm thử từ chối giá trị lạ\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.httpCode").value(400))
                .andExpect(jsonPath("$.message").value(org.hamcrest.Matchers.containsString("STRANGE_SOURCE")));
    }

    @Test
    @DisplayName("V142: không gửi tham số kỹ thuật, để AI dùng giá trị .env (G4 P1: identity_grace / hold, G1: access_check_timeout nay thuộc AI Profile)")
    void testGetAiRuntimeConfigMap_OmitsTechnicalKeys() {
        when(systemConfigurationRepository.findAll()).thenReturn(List.of());
        systemConfigService.initCache();

        var map = systemConfigService.getAiRuntimeConfigMap();
        for (String removed : List.of("max_inactive_seconds",
                "access_decision_cache_ttl", "access_deny_cache_ttl",
                "camera_unknown_min_interval", "recording_segment_seconds",
                "incident_start_delay_seconds")) {
            assertFalse(map.containsKey(removed), removed);
        }
    }

    @Test
    @DisplayName("V126+: mọi khoá AI runtime (trừ giờ ngoài giờ) đều kích hoạt đồng bộ xuống AI")
    void testAiRuntimeKeys_CoverAllRuntimeConfigKeys() {
        for (ConfigKey k : ConfigKey.values()) {
            String key = k.getKey();
            boolean isAiRuntime = key.startsWith("AI_")
                    || key.equals(ConfigKey.RECORDING_RETENTION_HOURS.getKey())
                    || key.equals(ConfigKey.INCIDENT_RECORDING_NO_DETECTION_TIMEOUT_SECONDS.getKey());
            boolean isAfterHour = key.equals("AI_AFTER_HOUR_START") || key.equals("AI_AFTER_HOUR_END");
            // G4 P1: thời gian chờ áp dụng AI Profile chỉ dùng ở backend, không gửi xuống AI
            // G4 P2+P3 (V182): giới hạn tải model / thời gian chờ edge chuyển đổi, kiểm tra model chỉ dùng ở backend
            boolean backendOnly = key.equals(ConfigKey.AI_PROFILE_APPLY_TIMEOUT_SECONDS.getKey())
                    || key.equals(ConfigKey.AI_MODEL_MAX_UPLOAD_MB.getKey())
                    || key.equals(ConfigKey.AI_MODEL_CONVERT_TIMEOUT_SECONDS.getKey());
            assertEquals(isAiRuntime && !isAfterHour && !backendOnly, SystemConfigService.AI_RUNTIME_KEYS.contains(key), key);
        }
    }
}
