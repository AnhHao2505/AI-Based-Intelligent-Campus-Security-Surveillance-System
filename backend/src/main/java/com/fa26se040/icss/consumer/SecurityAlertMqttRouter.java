package com.fa26se040.icss.consumer;

import com.fa26se040.icss.dto.suspicion.SuspicionEventDto;
import com.fa26se040.icss.dto.suspicion.SuspicionResolveEventDto;
import com.fa26se040.icss.service.IncidentDeadLetterService;
import com.fa26se040.icss.service.SuspicionService;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.eclipse.paho.client.mqttv3.IMqttMessageListener;
import org.eclipse.paho.client.mqttv3.MqttMessage;
import org.springframework.core.NestedExceptionUtils;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;

/**
 * V180: phân loại tin trên topic cảnh báo. TAILGATING_SUSPECTED -> {@link SuspicionService} (không tạo sự cố);
 * mọi tin khác, kể cả tin không đọc được, giao nguyên cho {@link SecurityIncidentMqttConsumer} như trước.
 * Lỗi xử lý nghi ngờ theo cùng quy tắc của consumer sự cố: lỗi tạm thì ném lại (broker gửi lại), lỗi vĩnh viễn
 * thì lưu dead-letter.
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class SecurityAlertMqttRouter implements IMqttMessageListener {

    private static final String EVENT_ID_CONSTRAINT = "uq_surveillance_suspicions_event_id";

    private final SecurityIncidentMqttConsumer incidentConsumer;
    private final SuspicionService suspicionService;
    private final IncidentDeadLetterService deadLetterService;
    private final ObjectMapper objectMapper;

    @Override
    public void messageArrived(String topic, MqttMessage message) {
        JsonNode node = message != null && message.getPayload() != null ? readTree(message.getPayload()) : null;
        String eventType = node != null ? node.path("event_type").asText("") : "";
        boolean isSuspicionCreate = SuspicionEventDto.EVENT_TYPE.equals(eventType);
        boolean isSuspicionResolve = SuspicionResolveEventDto.EVENT_TYPE.equals(eventType);
        if (!isSuspicionCreate && !isSuspicionResolve) {
            incidentConsumer.messageArrived(topic, message);
            return;
        }
        OffsetDateTime receivedAt = OffsetDateTime.now(ZoneOffset.UTC);
        String payload = new String(message.getPayload(), StandardCharsets.UTF_8);
        String eventId = node.path("event_id").asText(null);
        log.info("🔎 [MQTT Router] Nhận sự kiện nghi ngờ [{}] từ topic [{}]: {}", eventType, topic, payload);
        try {
            if (isSuspicionCreate) {
                suspicionService.ingest(objectMapper.treeToValue(node, SuspicionEventDto.class));
            } else {
                suspicionService.resolveByAi(objectMapper.treeToValue(node, SuspicionResolveEventDto.class));
            }
        } catch (DataIntegrityViolationException e) {
            if (String.valueOf(NestedExceptionUtils.getMostSpecificCause(e).getMessage()).contains(EVENT_ID_CONSTRAINT)) {
                log.info("[MQTT Router] Bỏ qua nghi ngờ trùng event_id [{}]", eventId);
            } else {
                deadLetter(topic, payload, eventId, e, receivedAt);
            }
        } catch (RuntimeException e) {
            if (SecurityIncidentMqttConsumer.isTransientFailure(e)) {
                log.warn("⚠️ [MQTT Router] Lỗi tạm khi xử lý nghi ngờ event_id [{}]: {}. Không xác nhận tin, broker sẽ gửi lại.",
                        eventId, NestedExceptionUtils.getMostSpecificCause(e).toString());
                throw e;
            }
            deadLetter(topic, payload, eventId, e, receivedAt);
        } catch (JsonProcessingException e) {
            deadLetter(topic, payload, eventId, e, receivedAt);
        }
    }

    private JsonNode readTree(byte[] payload) {
        try {
            return objectMapper.readTree(new String(payload, StandardCharsets.UTF_8));
        } catch (JsonProcessingException e) {
            return null;
        }
    }

    private void deadLetter(String topic, String payload, String eventId, Exception error, OffsetDateTime receivedAt) {
        log.error("❌ [MQTT Router] Lỗi xử lý nghi ngờ event_id [{}]: {}", eventId, error.getMessage(), error);
        try {
            deadLetterService.record(topic, payload, eventId, IncidentDeadLetterService.errorTypeOf(error),
                    IncidentDeadLetterService.errorMessageOf(error), receivedAt);
        } catch (RuntimeException saveError) {
            if (SecurityIncidentMqttConsumer.isTransientFailure(saveError)) {
                throw saveError;
            }
            log.error("❌ [MQTT Router] Không lưu được dead-letter event_id [{}], tin bị bỏ: {}", eventId, saveError.toString());
        }
    }
}
