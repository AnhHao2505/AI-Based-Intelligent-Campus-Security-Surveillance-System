package com.fa26se040.icss.consumer;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.fa26se040.icss.dto.incident.IncidentEventDto;
import com.fa26se040.icss.service.IncidentDeadLetterService;
import com.fa26se040.icss.service.SecurityIncidentService;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.eclipse.paho.client.mqttv3.MqttMessage;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Named;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.slf4j.LoggerFactory;
import org.springframework.dao.CannotAcquireLockException;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.dao.OptimisticLockingFailureException;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.transaction.CannotCreateTransactionException;
import org.springframework.transaction.TransactionSystemException;

import java.nio.charset.StandardCharsets;
import java.sql.SQLException;
import java.sql.SQLTransientConnectionException;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class SecurityIncidentMqttConsumerTest {

    @Mock
    private SecurityIncidentService securityIncidentService;

    @Mock
    private IncidentDeadLetterService deadLetterService;

    private ObjectMapper objectMapper;
    private SecurityIncidentMqttConsumer mqttConsumer;

    @BeforeEach
    void setUp() {
        objectMapper = new ObjectMapper();
        mqttConsumer = new SecurityIncidentMqttConsumer(securityIncidentService, objectMapper, deadLetterService);
    }

    @Test
    @DisplayName("1. Happy Path: Process valid JSON payload from MQTT and forward to SecurityIncidentService")
    void consumeIncident_happyPath_success() {
        String validJson = """
            {
                "event_id": "EVT-TEST-001",
                "camera_code": "CAM_GATE_01",
                "event_type": "RESTRICTED_AREA_INTRUSION",
                "track_id": 105,
                "duration_seconds": 12.5,
                "confidence": 0.95,
                "image_url": "http://minio:9000/security-evidence/evidence1.jpg",
                "detected_at": "2026-10-31T10:00:00Z",
                "details": "Person detected in restricted zone"
            }
            """;

        assertThatCode(() -> mqttConsumer.processMessage(validJson))
                .doesNotThrowAnyException();

        ArgumentCaptor<IncidentEventDto> captor = ArgumentCaptor.forClass(IncidentEventDto.class);
        verify(securityIncidentService, times(1)).ingestIncident(captor.capture());

        IncidentEventDto captured = captor.getValue();
        assertThat(captured.getEventId()).isEqualTo("EVT-TEST-001");
        assertThat(captured.getCameraCode()).isEqualTo("CAM_GATE_01");
        assertThat(captured.getEventType()).isEqualTo("RESTRICTED_AREA_INTRUSION");
        assertThat(captured.getTrackId()).isEqualTo(105);
        assertThat(captured.getConfidence()).isEqualTo(0.95);
        assertThat(captured.getImageUrl()).isEqualTo("http://minio:9000/security-evidence/evidence1.jpg");
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {"   ", "not-a-json", "{broken_json:"})
    @DisplayName("2. Data Validation / Boundary: Malformed, null or empty payloads are handled gracefully")
    void consumeIncident_boundaryAndMalformedJson_handlesGracefullyWithoutException(String malformedPayload) {
        assertThatCode(() -> mqttConsumer.processMessage(malformedPayload))
                .doesNotThrowAnyException();

        verify(securityIncidentService, never()).ingestIncident(any());
    }

    @Test
    @DisplayName("3. Exception / Domain Error: Handles service exception without crashing MQTT consumer loop")
    void consumeIncident_domainServiceException_handlesGracefullyWithoutThrowing() {
        String validJson = """
            {
                "event_id": "EVT-ERR-999",
                "camera_code": "CAM_GATE_02",
                "event_type": "FIRE_DETECTED",
                "confidence": 0.88
            }
            """;

        doThrow(new RuntimeException("Database error or inactive camera"))
                .when(securityIncidentService).ingestIncident(any(IncidentEventDto.class));

        assertThatCode(() -> mqttConsumer.processMessage(validJson))
                .doesNotThrowAnyException();

        verify(securityIncidentService, times(1)).ingestIncident(any(IncidentEventDto.class));
    }

    private static final String DUPLICATE_JSON = """
            {
                "event_id": "EVT-DUP-001",
                "camera_code": "CAM_GATE_01",
                "event_type": "UNAUTHORIZED_ENTRY"
            }
            """;

    private ListAppender<ILoggingEvent> attachLogAppender() {
        Logger logger = (Logger) LoggerFactory.getLogger(SecurityIncidentMqttConsumer.class);
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        logger.addAppender(appender);
        return appender;
    }

    private void detachLogAppender(ListAppender<ILoggingEvent> appender) {
        ((Logger) LoggerFactory.getLogger(SecurityIncidentMqttConsumer.class)).detachAppender(appender);
    }

    @Test
    @DisplayName("4. Tin trùng event_id vấp unique index -> log INFO 'bỏ qua sự cố trùng' kèm event_id, không ném lỗi, không log ERROR")
    void consumeIncident_duplicateEventIdViolation_loggedAsInfoAndSkipped() {
        doThrow(new DataIntegrityViolationException("could not execute statement",
                new SQLException("ERROR: duplicate key value violates unique constraint \"uq_security_incidents_event_id\"", "23505")))
                .when(securityIncidentService).ingestIncident(any(IncidentEventDto.class));
        ListAppender<ILoggingEvent> appender = attachLogAppender();
        try {
            assertThatCode(() -> mqttConsumer.processMessage(DUPLICATE_JSON)).doesNotThrowAnyException();

            assertThat(appender.list).anySatisfy(e -> {
                assertThat(e.getLevel()).isEqualTo(Level.INFO);
                assertThat(e.getFormattedMessage()).contains("Bỏ qua sự cố trùng event_id").contains("EVT-DUP-001");
            });
            assertThat(appender.list).noneMatch(e -> e.getLevel() == Level.ERROR);
        } finally {
            detachLogAppender(appender);
        }
    }

    @Test
    @DisplayName("5. Vi phạm ràng buộc khác -> vẫn log ERROR như nhánh catch chung, không ném lỗi")
    void consumeIncident_otherIntegrityViolation_stillLoggedAsError() {
        doThrow(new DataIntegrityViolationException("could not execute statement",
                new SQLException("ERROR: null value in column \"camera_code\" violates not-null constraint", "23502")))
                .when(securityIncidentService).ingestIncident(any(IncidentEventDto.class));
        ListAppender<ILoggingEvent> appender = attachLogAppender();
        try {
            assertThatCode(() -> mqttConsumer.processMessage(DUPLICATE_JSON)).doesNotThrowAnyException();

            assertThat(appender.list).anyMatch(e -> e.getLevel() == Level.ERROR
                    && e.getFormattedMessage().contains("Lỗi xử lý sự kiện an ninh từ MQTT"));
            assertThat(appender.list).noneMatch(e -> e.getFormattedMessage().contains("Bỏ qua sự cố trùng"));
        } finally {
            detachLogAppender(appender);
        }
    }

    @Test
    @DisplayName("6. messageArrived stamps mqtt_received_at and forwards frame_captured_at, mqtt_published_at, verification_status")
    void messageArrived_stampsMqttReceivedAtAndForwardsTraceFields() {
        String json = """
            {
                "event_id": "EVT-NFR-001",
                "camera_code": "CAM-005",
                "event_type": "PERSON_INTRUSION",
                "verification_status": "UNVERIFIED_TIMEOUT",
                "frame_captured_at": "2026-11-26T15:00:00.100Z",
                "mqtt_published_at": "2026-11-26T15:00:00.250Z",
                "details": "[PERSON_INTRUSION] Tên: Nguyen Van A (SE001)\\nLý do: Không thể xác thực quyền (Backend không phản hồi / quá thời gian)\\nVị trí: Phòng Lab"
            }
            """;

        MqttMessage msg = new MqttMessage(json.getBytes(java.nio.charset.StandardCharsets.UTF_8));
        mqttConsumer.messageArrived("campus/alerts/incidents", msg);

        ArgumentCaptor<IncidentEventDto> captor = ArgumentCaptor.forClass(IncidentEventDto.class);
        verify(securityIncidentService, times(1)).ingestIncident(captor.capture());

        IncidentEventDto dto = captor.getValue();
        assertThat(dto.getVerificationStatus()).isEqualTo("UNVERIFIED_TIMEOUT");
        assertThat(dto.getFrameCapturedAt()).isEqualTo("2026-11-26T15:00:00.100Z");
        assertThat(dto.getMqttPublishedAt()).isEqualTo("2026-11-26T15:00:00.250Z");
        assertThat(dto.getMqttReceivedAt()).isNotBlank();
    }

    // ---- Lỗi tạm / lỗi vĩnh viễn: paho 1.2.5 chỉ PUBACK khi messageArrived trả về bình thường ----

    private static final String TOPIC = "campus/alerts/incidents";

    private static final String RETRY_JSON = """
            {
                "event_id": "EVT-RETRY-001",
                "camera_code": "CAM_GATE_01",
                "event_type": "UNAUTHORIZED_ENTRY"
            }
            """;

    private static MqttMessage mqttMessage(String json) {
        return new MqttMessage(json.getBytes(StandardCharsets.UTF_8));
    }

    private static SQLException sqlError(String message, String sqlState) {
        return new SQLException(message, sqlState);
    }

    private static CannotCreateTransactionException dbDownAtBegin() {
        return new CannotCreateTransactionException("Could not open JPA EntityManager for transaction",
                new SQLTransientConnectionException("HikariPool-1 - Connection is not available, request timed out after 30000ms."));
    }

    static Stream<Arguments> transientFailures() {
        return Stream.of(
                Arguments.of(Named.of("DB sập: Hikari hết thời gian chờ kết nối khi mở transaction", dbDownAtBegin())),
                Arguments.of(Named.of("Mất kết nối giữa câu lệnh (08006)",
                        new DataAccessResourceFailureException("could not execute statement",
                                sqlError("An I/O error occurred while sending to the backend.", "08006")))),
                Arguments.of(Named.of("Mất kết nối lúc commit (08003)",
                        new TransactionSystemException("Could not commit JPA transaction",
                                sqlError("This connection has been closed.", "08003")))),
                Arguments.of(Named.of("Hết statement_timeout (57014)",
                        new QueryTimeoutException("could not execute statement",
                                sqlError("ERROR: canceling statement due to statement timeout", "57014")))),
                Arguments.of(Named.of("Deadlock (40P01)",
                        new CannotAcquireLockException("could not execute statement",
                                sqlError("ERROR: deadlock detected", "40P01")))),
                Arguments.of(Named.of("Hết lock_timeout (55P03)",
                        new CannotAcquireLockException("could not execute statement",
                                sqlError("ERROR: canceling statement due to lock timeout", "55P03")))),
                Arguments.of(Named.of("Optimistic lock, không có SQLState",
                        new OptimisticLockingFailureException("Row was updated or deleted by another transaction"))));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("transientFailures")
    @DisplayName("7. Lỗi tạm -> messageArrived ném lại đúng ngoại lệ (paho không PUBACK, broker gửi lại), log WARN kèm event_id, không log ERROR")
    void transientFailure_rethrownSoBrokerRedelivers(RuntimeException failure) {
        doThrow(failure).when(securityIncidentService).ingestIncident(any(IncidentEventDto.class));
        ListAppender<ILoggingEvent> appender = attachLogAppender();
        try {
            assertThatThrownBy(() -> mqttConsumer.messageArrived(TOPIC, mqttMessage(RETRY_JSON))).isSameAs(failure);

            assertThat(appender.list).anySatisfy(e -> {
                assertThat(e.getLevel()).isEqualTo(Level.WARN);
                assertThat(e.getFormattedMessage()).contains("Lỗi tạm").contains("EVT-RETRY-001").contains("broker sẽ gửi lại");
            });
            assertThat(appender.list).noneMatch(e -> e.getLevel() == Level.ERROR);
            verifyNoInteractions(deadLetterService);
        } finally {
            detachLogAppender(appender);
        }
    }

    @Test
    @DisplayName("8. Lỗi tạm lần đầu, broker gửi lại -> lần sau xử lý bình thường với cùng event_id, không ném lỗi")
    void transientFailureThenRedelivery_processedOnRetry() {
        doThrow(dbDownAtBegin())
                .doReturn(null)
                .when(securityIncidentService).ingestIncident(any(IncidentEventDto.class));

        assertThatThrownBy(() -> mqttConsumer.messageArrived(TOPIC, mqttMessage(RETRY_JSON)))
                .isInstanceOf(CannotCreateTransactionException.class);
        assertThatCode(() -> mqttConsumer.messageArrived(TOPIC, mqttMessage(RETRY_JSON))).doesNotThrowAnyException();

        ArgumentCaptor<IncidentEventDto> captor = ArgumentCaptor.forClass(IncidentEventDto.class);
        verify(securityIncidentService, times(2)).ingestIncident(captor.capture());
        assertThat(captor.getAllValues()).extracting(IncidentEventDto::getEventId)
                .containsExactly("EVT-RETRY-001", "EVT-RETRY-001");
    }

    static Stream<Arguments> permanentFailures() {
        return Stream.of(
                Arguments.of(Named.of("Camera không tồn tại",
                        new IllegalArgumentException("Không tìm thấy camera với mã: CAM_GATE_01"))),
                Arguments.of(Named.of("Camera chưa có toà nhà",
                        new IllegalStateException("Camera CAM_GATE_01 chưa có thông tin tòa nhà để ghi nhận sự cố!"))),
                Arguments.of(Named.of("Vi phạm NOT NULL (23502)",
                        new DataIntegrityViolationException("could not execute statement",
                                sqlError("ERROR: null value in column \"camera_code\" violates not-null constraint", "23502")))),
                Arguments.of(Named.of("Spring xếp vào DataAccessResourceFailure nhưng SQLState 54000 (vượt giới hạn, gửi lại vẫn lỗi)",
                        new DataAccessResourceFailureException("could not execute statement",
                                sqlError("ERROR: index row size 3016 exceeds btree version 4 maximum 2704", "54000")))),
                Arguments.of(Named.of("Lỗi không rõ nguồn", new RuntimeException("Unexpected"))));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("permanentFailures")
    @DisplayName("9. Lỗi vĩnh viễn -> messageArrived không ném (paho PUBACK, broker không gửi lại), log ERROR")
    void permanentFailure_notRethrown(RuntimeException failure) {
        doThrow(failure).when(securityIncidentService).ingestIncident(any(IncidentEventDto.class));
        ListAppender<ILoggingEvent> appender = attachLogAppender();
        try {
            assertThatCode(() -> mqttConsumer.messageArrived(TOPIC, mqttMessage(RETRY_JSON))).doesNotThrowAnyException();

            assertThat(appender.list).anyMatch(e -> e.getLevel() == Level.ERROR
                    && e.getFormattedMessage().contains("Lỗi xử lý sự kiện an ninh từ MQTT"));
            assertThat(appender.list).noneMatch(e -> e.getFormattedMessage().contains("broker sẽ gửi lại"));
            // V157: lưu đúng 1 dead-letter kèm topic, payload, event_id và loại lỗi trước khi ack
            verify(deadLetterService, times(1)).record(eq(TOPIC), eq(RETRY_JSON), eq("EVT-RETRY-001"),
                    eq(failure.getClass().getSimpleName()), any(), any());
        } finally {
            detachLogAppender(appender);
        }
    }

    @Test
    @DisplayName("10. Payload hỏng qua messageArrived -> không ném (paho PUBACK, broker không gửi lại), không gọi service, lưu dead-letter")
    void malformedPayloadViaMessageArrived_notRethrown() {
        assertThatCode(() -> mqttConsumer.messageArrived(TOPIC, mqttMessage("{broken_json:"))).doesNotThrowAnyException();

        verify(securityIncidentService, never()).ingestIncident(any());
        verify(deadLetterService, times(1)).record(eq(TOPIC), eq("{broken_json:"), isNull(), eq("JsonParseException"), any(), any());
    }

    @Test
    @DisplayName("11. Trùng event_id vấp unique index qua messageArrived -> vẫn bỏ qua, không ném, không bị coi là lỗi tạm")
    void duplicateEventIdViaMessageArrived_stillSkipped() {
        doThrow(new DataIntegrityViolationException("could not execute statement",
                sqlError("ERROR: duplicate key value violates unique constraint \"uq_security_incidents_event_id\"", "23505")))
                .when(securityIncidentService).ingestIncident(any(IncidentEventDto.class));

        assertThatCode(() -> mqttConsumer.messageArrived(TOPIC, mqttMessage(DUPLICATE_JSON))).doesNotThrowAnyException();
        verifyNoInteractions(deadLetterService);
    }

    // ---- V157: dead-letter cho lỗi vĩnh viễn ----

    @ParameterizedTest(name = "payload [{0}]")
    @ValueSource(strings = {"", "   ", "not-a-json", "null"})
    @DisplayName("12. Payload rỗng / không phải JSON / JSON null -> không ném, không gọi service, lưu đúng 1 dead-letter")
    void emptyOrNonJsonPayload_savedAsDeadLetter(String payload) {
        assertThatCode(() -> mqttConsumer.messageArrived(TOPIC, mqttMessage(payload))).doesNotThrowAnyException();

        verify(securityIncidentService, never()).ingestIncident(any());
        verify(deadLetterService, times(1)).record(eq(TOPIC), eq(payload), isNull(), anyString(), any(), any());
    }

    @Test
    @DisplayName("13. Lưu dead-letter gặp lỗi DB tạm -> ném lại đúng lỗi đó (paho không PUBACK, broker gửi lại)")
    void deadLetterSaveTransientFailure_rethrown() {
        doThrow(new IllegalArgumentException("Không tìm thấy camera với mã: CAM_GATE_01"))
                .when(securityIncidentService).ingestIncident(any(IncidentEventDto.class));
        CannotCreateTransactionException saveFailure = dbDownAtBegin();
        doThrow(saveFailure).when(deadLetterService).record(any(), any(), any(), any(), any(), any());

        assertThatThrownBy(() -> mqttConsumer.messageArrived(TOPIC, mqttMessage(RETRY_JSON))).isSameAs(saveFailure);
    }

    @Test
    @DisplayName("14. Lưu dead-letter gặp lỗi khác (không phải lỗi tạm) -> chỉ log ERROR, không ném (tin bị ack)")
    void deadLetterSaveOtherFailure_loggedOnly() {
        doThrow(new IllegalArgumentException("Không tìm thấy camera với mã: CAM_GATE_01"))
                .when(securityIncidentService).ingestIncident(any(IncidentEventDto.class));
        doThrow(new IllegalStateException("Lỗi lạ khi lưu"))
                .when(deadLetterService).record(any(), any(), any(), any(), any(), any());
        ListAppender<ILoggingEvent> appender = attachLogAppender();
        try {
            assertThatCode(() -> mqttConsumer.messageArrived(TOPIC, mqttMessage(RETRY_JSON))).doesNotThrowAnyException();

            assertThat(appender.list).anyMatch(e -> e.getLevel() == Level.ERROR
                    && e.getFormattedMessage().contains("Không lưu được dead-letter")
                    && e.getFormattedMessage().contains("EVT-RETRY-001"));
        } finally {
            detachLogAppender(appender);
        }
    }

    @Test
    @DisplayName("15. Lỗi tạm sau đó lưu dead-letter thành công: lỗi tạm không bao giờ vào dead-letter, kể cả khi lần gửi lại lỗi vĩnh viễn")
    void transientThenPermanent_onlyPermanentAttemptSaved() {
        doThrow(dbDownAtBegin())
                .doThrow(new IllegalArgumentException("Không tìm thấy camera với mã: CAM_GATE_01"))
                .when(securityIncidentService).ingestIncident(any(IncidentEventDto.class));

        assertThatThrownBy(() -> mqttConsumer.messageArrived(TOPIC, mqttMessage(RETRY_JSON)))
                .isInstanceOf(CannotCreateTransactionException.class);
        verifyNoInteractions(deadLetterService);

        assertThatCode(() -> mqttConsumer.messageArrived(TOPIC, mqttMessage(RETRY_JSON))).doesNotThrowAnyException();
        verify(deadLetterService, times(1)).record(eq(TOPIC), eq(RETRY_JSON), eq("EVT-RETRY-001"),
                eq("IllegalArgumentException"), eq("Không tìm thấy camera với mã: CAM_GATE_01"), any());
    }
}
