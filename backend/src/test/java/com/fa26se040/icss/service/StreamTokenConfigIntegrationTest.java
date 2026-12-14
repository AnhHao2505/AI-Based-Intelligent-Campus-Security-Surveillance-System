package com.fa26se040.icss.service;

import com.fa26se040.icss.AbstractIntegrationTest;
import com.fa26se040.icss.config.TechnicalDefaults;
import com.fa26se040.icss.exception.UnauthorizedException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * V121 + V191: thời hạn token xem video ghi hình / live có chú thích chuyển sang application.yml + TechnicalDefaults.
 * Token đã cấp giữ hạn cũ (exp nằm trong token đã ký).
 */
class StreamTokenConfigIntegrationTest extends AbstractIntegrationTest {

    private static final String PATH = "CAM-001/2026/11/13/10-00-00.mp4";

    @Autowired private SystemConfigService systemConfigService;
    @Autowired private RecordingStreamTokenService recordingStreamTokenService;
    @Autowired private AnnotatedStreamTokenService annotatedStreamTokenService;
    @Autowired private JdbcTemplate jdbc;

    @Value("${icss.internal.service-key:}")
    private String serviceKey;

    @AfterEach
    void restore() {
        ReflectionTestUtils.setField(recordingStreamTokenService, "recordingStreamTokenSeconds",
                TechnicalDefaults.RECORDING_STREAM_TOKEN_SECONDS);
        ReflectionTestUtils.setField(annotatedStreamTokenService, "annotatedStreamTokenSeconds",
                TechnicalDefaults.ANNOTATED_STREAM_TOKEN_SECONDS);
    }

    private static void assertExpiresIn(long expiresAt, long before, long after, int seconds) {
        assertTrue(expiresAt >= before + seconds && expiresAt <= after + seconds,
                "exp phải = now + " + seconds + " (exp=" + expiresAt + ", now trong [" + before + ", " + after + "])");
    }

    @Test
    @DisplayName("V191: 2 khoá stream token đã chuyển khỏi system_configurations và giữ mặc định 300 / 60 trong TechnicalDefaults")
    void migrationRemovedDbKeys_defaultsInTechnicalDefaults() {
        Integer count = jdbc.queryForObject(
                "SELECT count(*) FROM system_configurations WHERE config_key IN ('RECORDING_STREAM_TOKEN_SECONDS', 'ANNOTATED_STREAM_TOKEN_SECONDS')",
                Integer.class);
        assertEquals(0, count);
        assertEquals(300, TechnicalDefaults.RECORDING_STREAM_TOKEN_SECONDS);
        assertEquals(60, TechnicalDefaults.ANNOTATED_STREAM_TOKEN_SECONDS);
    }

    @Test
    @DisplayName("Cấu hình RECORDING 300 -> 120 áp dụng cho token cấp mới")
    void recordingTtlChange_appliesToNextToken() {
        long before = Instant.now().getEpochSecond();
        assertExpiresIn(recordingStreamTokenService.issue(PATH, "recording").expiresAt(), before, Instant.now().getEpochSecond(), 300);

        ReflectionTestUtils.setField(recordingStreamTokenService, "recordingStreamTokenSeconds", 120);

        before = Instant.now().getEpochSecond();
        RecordingStreamTokenService.TokenResponse token = recordingStreamTokenService.issue(PATH, "recording");
        assertExpiresIn(token.expiresAt(), before, Instant.now().getEpochSecond(), 120);
        recordingStreamTokenService.verify(PATH, "recording", token.token());
    }

    @Test
    @DisplayName("Cấu hình ANNOTATED 60 -> 45 áp dụng cho token live cấp mới")
    void annotatedTtlChange_appliesToNextToken() {
        ReflectionTestUtils.setField(annotatedStreamTokenService, "annotatedStreamTokenSeconds", 45);

        long before = Instant.now().getEpochSecond();
        AnnotatedStreamTokenService.TokenResponse token = annotatedStreamTokenService.issue("CAM-STC-01");
        assertExpiresIn(token.expiresAt(), before, Instant.now().getEpochSecond(), 45);
        assertEquals(AnnotatedStreamTokenService.generateToken("CAM-STC-01", token.expiresAt(), serviceKey), token.token());
    }

    @Test
    @DisplayName("Token cũ đã hết hạn vẫn 401 dù nâng thời hạn lên 3600 (exp nằm trong token đã ký)")
    void expiredOldToken_staysExpiredAfterRaisingTtl() {
        RecordingStreamTokenService pastService = new RecordingStreamTokenService(serviceKey, systemConfigService,
                Clock.fixed(Instant.now().minusSeconds(200), ZoneOffset.UTC));
        ReflectionTestUtils.setField(pastService, "recordingStreamTokenSeconds", 120);
        String old = pastService.issue(PATH, "recording").token();

        ReflectionTestUtils.setField(recordingStreamTokenService, "recordingStreamTokenSeconds", 3600);

        UnauthorizedException ex = assertThrows(UnauthorizedException.class,
                () -> recordingStreamTokenService.verify(PATH, "recording", old));
        assertEquals(RecordingStreamTokenService.MSG_EXPIRED, ex.getMessage());
    }
}
