package com.fa26se040.icss.consumer;

import com.fa26se040.icss.dto.incident.IncidentEventDto;
import com.fa26se040.icss.service.IncidentDeadLetterService;
import com.fa26se040.icss.service.SecurityIncidentService;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.eclipse.paho.client.mqttv3.IMqttMessageListener;
import org.eclipse.paho.client.mqttv3.MqttMessage;
import org.springframework.core.NestedExceptionUtils;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.dao.RecoverableDataAccessException;
import org.springframework.dao.TransientDataAccessException;
import org.springframework.stereotype.Component;
import org.springframework.transaction.CannotCreateTransactionException;

import java.nio.charset.StandardCharsets;
import java.sql.SQLException;
import java.sql.SQLRecoverableException;
import java.sql.SQLTransientConnectionException;
import java.sql.SQLTransientException;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Set;

@Slf4j
@Component
@RequiredArgsConstructor
public class SecurityIncidentMqttConsumer implements IMqttMessageListener {

    private final SecurityIncidentService securityIncidentService;
    private final ObjectMapper objectMapper;
    /** V157: tin lỗi vĩnh viễn được lưu vào incident_dead_letters trước khi ack, thay vì mất hẳn. */
    private final IncidentDeadLetterService deadLetterService;

    /** Unique index chống trùng sự cố theo event_id (V92). */
    static final String EVENT_ID_UNIQUE_INDEX = "uq_security_incidents_event_id";

    /** SQLState PostgreSQL của lỗi tạm, ngoài cả lớp "08" (connection exception). */
    private static final Set<String> TRANSIENT_SQL_STATES = Set.of(
            "40001",                            // serialization_failure
            "40P01",                            // deadlock_detected
            "55P03",                            // lock_not_available (lock_timeout)
            "57014",                            // query_canceled (statement_timeout)
            "57P01", "57P02", "57P03",          // DB đang tắt / vừa sập / đang khởi động
            "53000", "53100", "53200", "53300"  // thiếu tài nguyên, đầy đĩa, hết bộ nhớ, quá số kết nối
    );

    /** Chặn vòng lặp khi chuỗi cause tự trỏ vòng. */
    private static final int MAX_CAUSE_DEPTH = 20;

    /**
     * Callback khi nhận được message từ MQTT broker
     */
    @Override
    public void messageArrived(String topic, MqttMessage message) {
        if (message == null) {
            log.warn("⚠️ [MQTT Consumer] Bỏ qua message null từ topic {}", topic);
            return;
        }
        OffsetDateTime receivedAt = OffsetDateTime.now(ZoneOffset.UTC);
        String payload = message.getPayload() != null ? new String(message.getPayload(), StandardCharsets.UTF_8) : "";
        log.info("🔔 [MQTT Consumer] Nhận sự kiện từ topic [{}]: {}", topic, payload);
        processMessage(topic, payload, receivedAt);
    }

    /**
     * Xử lý payload chuỗi JSON sự kiện an ninh từ AI Service
     */
    public void processMessage(String payload) {
        processMessage(null, payload, null);
    }

    public void processMessage(String payload, OffsetDateTime receivedAt) {
        processMessage(null, payload, receivedAt);
    }

    public void processMessage(String topic, String payload, OffsetDateTime receivedAt) {
        if (payload == null || payload.isBlank()) {
            log.warn("⚠️ [MQTT Consumer] Payload rỗng hoặc null từ topic {}", topic);
            recordDeadLetter(topic, payload, null, "EmptyPayload", "Payload rỗng", receivedAt);
            return;
        }

        String eventId = null;
        try {
            IncidentEventDto incident = objectMapper.readValue(payload, IncidentEventDto.class);
            if (incident == null) {
                log.warn("⚠️ [MQTT Consumer] Không thể parse IncidentEventDto từ payload");
                recordDeadLetter(topic, payload, null, "NullPayload", "Payload JSON là null", receivedAt);
                return;
            }
            if (receivedAt != null && (incident.getMqttReceivedAt() == null || incident.getMqttReceivedAt().isBlank())) {
                incident.setMqttReceivedAt(receivedAt.toString());
            }
            eventId = incident.getEventId();
            securityIncidentService.ingestIncident(incident);
        } catch (DataIntegrityViolationException e) {
            // Hai tin trùng event_id đến cùng lúc: bản đến sau vấp unique index -> bỏ qua, không phải lỗi.
            // Vi phạm ràng buộc khác vẫn ghi lỗi như nhánh catch chung.
            if (isDuplicateEventId(e)) {
                log.info("[MQTT Consumer] Bỏ qua sự cố trùng event_id [{}]", eventId);
            } else {
                log.error("❌ [MQTT Consumer] Lỗi xử lý sự kiện an ninh từ MQTT: {}", e.getMessage(), e);
                recordDeadLetter(topic, payload, eventId, e, receivedAt);
            }
        } catch (Exception e) {
            // Lỗi tạm (mất kết nối DB, timeout, deadlock...): ném lại để paho KHÔNG gửi PUBACK. Paho 1.2.5 khi listener ném lỗi
            // sẽ ngắt kết nối, tự kết nối lại (automaticReconnect) và broker gửi lại tin chưa ack (cleanSession=false, QoS 1).
            // Transaction của ingestIncident đã rollback nên lần gửi lại tạo sự cố như bình thường; nếu bản trước thực ra
            // đã commit thì bước chống trùng event_id bỏ qua. Lỗi vĩnh viễn: lưu dead-letter (V157) rồi ack, để tin không
            // bị gửi lại mãi mà cũng không mất hẳn.
            if (e instanceof RuntimeException runtime && isTransientFailure(runtime)) {
                log.warn("⚠️ [MQTT Consumer] Lỗi tạm khi xử lý sự cố event_id [{}]: {}. Không xác nhận tin, broker sẽ gửi lại.",
                        eventId, NestedExceptionUtils.getMostSpecificCause(runtime).toString());
                throw runtime;
            }
            log.error("❌ [MQTT Consumer] Lỗi xử lý sự kiện an ninh từ MQTT: {}", e.getMessage(), e);
            recordDeadLetter(topic, payload, eventId, e, receivedAt);
        }
    }

    private void recordDeadLetter(String topic, String payload, String eventId, Throwable error, OffsetDateTime receivedAt) {
        recordDeadLetter(topic, payload, eventId, IncidentDeadLetterService.errorTypeOf(error),
                IncidentDeadLetterService.errorMessageOf(error), receivedAt);
    }

    /**
     * Lưu tin lỗi vĩnh viễn (transaction REQUIRES_NEW trong IncidentDeadLetterService) trước khi trả về cho paho ack.
     * Lưu gặp lỗi DB tạm -> ném lại như lỗi tạm của ingest: paho không PUBACK, broker gửi lại, lần sau lưu lại được.
     * Lưu gặp lỗi khác -> chỉ ghi log (tin bị ack), tránh gửi lại mãi một tin không bao giờ lưu được.
     */
    private void recordDeadLetter(String topic, String payload, String eventId, String errorType, String errorMessage,
                                  OffsetDateTime receivedAt) {
        try {
            deadLetterService.record(topic, payload, eventId, errorType, errorMessage, receivedAt);
        } catch (RuntimeException saveError) {
            if (isTransientFailure(saveError)) {
                log.warn("⚠️ [MQTT Consumer] Lỗi tạm khi lưu dead-letter event_id [{}]: {}. Không xác nhận tin, broker sẽ gửi lại.",
                        eventId, NestedExceptionUtils.getMostSpecificCause(saveError).toString());
                throw saveError;
            }
            log.error("❌ [MQTT Consumer] Không lưu được dead-letter event_id [{}], tin bị bỏ: {}", eventId, saveError.toString());
        }
    }

    /**
     * Lỗi tạm: tin vẫn đúng, chỉ là hạ tầng chưa sẵn sàng, gửi lại sau sẽ xử lý được. Xét theo thứ tự:
     * <ol>
     *   <li>Không lấy được kết nối / không mở được transaction: lỗi tạm (chưa chạy câu SQL nào của tin này).</li>
     *   <li>Có SQLState: lớp "08" hoặc {@link #TRANSIENT_SQL_STATES}. SQLState cụ thể hơn loại ngoại lệ Spring dịch ra,
     *       vd Spring xếp 54000 (program_limit_exceeded) vào DataAccessResourceFailureException dù tin đó gửi lại vẫn lỗi.</li>
     *   <li>Không có SQLState: theo loại ngoại lệ tạm của Spring / JDBC (vd optimistic lock).</li>
     * </ol>
     * Không khớp quy tắc nào thì là lỗi vĩnh viễn: xếp nhầm lỗi vĩnh viễn vào nhóm tạm làm tin bị gửi lại mãi và chặn
     * mọi tin MQTT phía sau (paho xử lý tuần tự trên một luồng, mỗi lần lỗi lại ngắt kết nối).
     */
    static boolean isTransientFailure(Throwable error) {
        String sqlState = null;
        boolean transientType = false;
        int depth = 0;
        for (Throwable t = error; t != null && depth < MAX_CAUSE_DEPTH; t = t.getCause(), depth++) {
            if (t instanceof CannotCreateTransactionException || t instanceof SQLTransientConnectionException) {
                return true;
            }
            if (t instanceof SQLException sql && sql.getSQLState() != null) {
                // Giữ SQLState sâu nhất (gần lỗi gốc của PostgreSQL nhất)
                sqlState = sql.getSQLState();
            }
            if (t instanceof TransientDataAccessException
                    || t instanceof RecoverableDataAccessException
                    || t instanceof DataAccessResourceFailureException
                    || t instanceof SQLTransientException
                    || t instanceof SQLRecoverableException) {
                transientType = true;
            }
        }
        if (sqlState != null) {
            return sqlState.startsWith("08") || TRANSIENT_SQL_STATES.contains(sqlState);
        }
        return transientType;
    }

    private static boolean isDuplicateEventId(DataIntegrityViolationException e) {
        for (Throwable t = e; t != null; t = t.getCause()) {
            if (t.getMessage() != null && t.getMessage().contains(EVENT_ID_UNIQUE_INDEX)) {
                return true;
            }
        }
        return false;
    }
}
