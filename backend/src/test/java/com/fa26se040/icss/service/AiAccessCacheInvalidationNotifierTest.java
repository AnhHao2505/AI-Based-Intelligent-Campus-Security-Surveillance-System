package com.fa26se040.icss.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.eclipse.paho.client.mqttv3.MqttClient;
import org.eclipse.paho.client.mqttv3.MqttMessage;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

class AiAccessCacheInvalidationNotifierTest {

    private final ObjectMapper objectMapper = new ObjectMapper();

    @AfterEach
    void cleanupSync() {
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.clearSynchronization();
        }
    }

    @Test
    @DisplayName("notifyAfterCommit ngoài transaction: gửi ngay MQTT + HTTP chứa user_codes")
    void notifyOutsideTransaction_sendsMqttAndHttp() throws Exception {
        MqttClient mqttClient = mock(MqttClient.class);
        when(mqttClient.isConnected()).thenReturn(true);
        EdgeMqttControlService mqttService = new EdgeMqttControlService(objectMapper, "");
        mqttService.bindMqttClient(mqttClient);

        AiAccessCacheInvalidationNotifier notifier = new AiAccessCacheInvalidationNotifier();
        notifier.setEdgeMqttControlService(mqttService);
        notifier.setAiServiceUrl("http://ai.local:8000");

        CountDownLatch latch = new CountDownLatch(1);
        AtomicReference<String> capturedUrl = new AtomicReference<>();
        AtomicReference<String> capturedBody = new AtomicReference<>();
        notifier.setInvalidateHttpCaller((url, body) -> {
            capturedUrl.set(url);
            capturedBody.set(body);
            latch.countDown();
        });

        notifier.notifyAfterCommit(List.of("SE198765", "SE198765", " "));

        assertTrue(latch.await(3, TimeUnit.SECONDS));
        assertEquals("http://ai.local:8000/api/v1/access/invalidate-cache", capturedUrl.get());
        JsonNode httpJson = objectMapper.readTree(capturedBody.get());
        assertEquals(1, httpJson.path("user_codes").size());
        assertEquals("SE198765", httpJson.path("user_codes").get(0).asText());

        ArgumentCaptor<MqttMessage> msgCaptor = ArgumentCaptor.forClass(MqttMessage.class);
        verify(mqttClient).publish(eq(EdgeMqttControlService.TOPIC_EVENTS_ACCESS), msgCaptor.capture());
        MqttMessage sent = msgCaptor.getValue();
        assertFalse(sent.isRetained());
        JsonNode mqttJson = objectMapper.readTree(new String(sent.getPayload(), StandardCharsets.UTF_8));
        assertEquals("INVALIDATE_ACCESS", mqttJson.path("action").asText());
        assertEquals("SE198765", mqttJson.path("user_codes").get(0).asText());
    }

    @Test
    @DisplayName("notifyAfterCommit trong transaction: gom user_codes thành 1 lần gửi sau commit; rollback không gửi")
    void notifyInsideTransaction_coalescesOnCommitAndSkipsRollback() throws Exception {
        AiAccessCacheInvalidationNotifier notifier = new AiAccessCacheInvalidationNotifier();
        notifier.setAiServiceUrl("http://ai.local:8000");

        AtomicInteger calls = new AtomicInteger();
        AtomicReference<String> capturedBody = new AtomicReference<>();
        CountDownLatch latch = new CountDownLatch(1);
        notifier.setInvalidateHttpCaller((url, body) -> {
            calls.incrementAndGet();
            capturedBody.set(body);
            latch.countDown();
        });

        // 1. Rollback: không gửi
        TransactionSynchronizationManager.initSynchronization();
        notifier.notifyAfterCommit(List.of("SE00001"));
        for (TransactionSynchronization sync : TransactionSynchronizationManager.getSynchronizations()) {
            sync.afterCompletion(TransactionSynchronization.STATUS_ROLLED_BACK);
        }
        TransactionSynchronizationManager.clearSynchronization();
        assertEquals(0, calls.get());

        // 2. Commit: gom 2 lần gọi thành 1 request
        TransactionSynchronizationManager.initSynchronization();
        notifier.notifyAfterCommit(List.of("SE198765"));
        notifier.notifyAfterCommit(List.of("SE198766"));
        assertEquals(0, calls.get(), "Không được gửi trước khi commit");

        for (TransactionSynchronization sync : TransactionSynchronizationManager.getSynchronizations()) {
            sync.afterCommit();
        }
        TransactionSynchronizationManager.clearSynchronization();

        assertTrue(latch.await(3, TimeUnit.SECONDS));
        assertEquals(1, calls.get());
        JsonNode body = objectMapper.readTree(capturedBody.get());
        assertEquals(2, body.path("user_codes").size());
        assertEquals("SE198765", body.path("user_codes").get(0).asText());
        assertEquals("SE198766", body.path("user_codes").get(1).asText());
    }
}
