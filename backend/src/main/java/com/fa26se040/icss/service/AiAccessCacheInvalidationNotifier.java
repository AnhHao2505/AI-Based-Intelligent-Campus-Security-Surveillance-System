package com.fa26se040.icss.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.function.BiConsumer;

/**
 * Báo AI Service xoá access_cache (và đánh dấu recheck các track đang theo dõi) khi quyền truy cập thay đổi:
 * kết thúc sớm / huỷ / duyệt đơn truy cập, gán / thu hồi nhân sự chỉ định, khoá / đổi cấp tài khoản, huỷ / thu hồi khách.
 * Trong transaction: gom userCode và gửi MỘT lần sau khi commit (rollback thì không gửi).
 */
@Slf4j
@Component
public class AiAccessCacheInvalidationNotifier {

    static final String INVALIDATE_PATH = "/api/v1/access/invalidate-cache";

    @Autowired(required = false)
    private EdgeMqttControlService edgeMqttControlService;

    @Autowired(required = false)
    private ObjectMapper objectMapper = new ObjectMapper();

    @Value("${ai.service.url:http://localhost:8000}")
    private String aiServiceUrl = "http://localhost:8000";

    @Value("${icss.internal.service-key:}")
    private String internalServiceKey;

    private BiConsumer<String, String> invalidateHttpCaller = (url, jsonBody) -> {
        try {
            HttpClient client = HttpClient.newBuilder()
                    .version(HttpClient.Version.HTTP_1_1)
                    .connectTimeout(Duration.ofMillis(1000))
                    .build();
            HttpRequest.Builder reqBuilder = HttpRequest.newBuilder();
            if (internalServiceKey != null && !internalServiceKey.isBlank()) {
                reqBuilder.header("X-Service-Key", internalServiceKey);
            }
            HttpRequest request = reqBuilder
                    .uri(URI.create(url))
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(jsonBody))
                    .timeout(Duration.ofMillis(2000))
                    .build();
            HttpResponse<Void> response = client.send(request, HttpResponse.BodyHandlers.discarding());
            if (response.statusCode() < 200 || response.statusCode() >= 300) {
                log.warn("AI Service did not invalidate access_cache via {}: HTTP {}", url, response.statusCode());
                return;
            }
            log.info("Notified AI Service to invalidate access_cache via {}", url);
        } catch (Exception e) {
            log.warn("Could not notify AI Service to invalidate access_cache: {}", e.getMessage());
        }
    };

    void setAiServiceUrl(String aiServiceUrl) {
        this.aiServiceUrl = aiServiceUrl;
    }

    void setInternalServiceKey(String internalServiceKey) {
        this.internalServiceKey = internalServiceKey;
    }

    void setInvalidateHttpCaller(BiConsumer<String, String> invalidateHttpCaller) {
        this.invalidateHttpCaller = invalidateHttpCaller;
    }

    void setEdgeMqttControlService(EdgeMqttControlService edgeMqttControlService) {
        this.edgeMqttControlService = edgeMqttControlService;
    }

    /**
     * Thông báo xoá cache quyền cho danh sách {@code userCodes} (null/rỗng = xoá toàn bộ access_cache).
     * Nếu đang trong transaction thì trì hoãn tới sau commit và gộp các lần gọi cùng transaction.
     */
    public void notifyAfterCommit(Collection<String> userCodes) {
        List<String> normalized = normalizeCodes(userCodes);
        if (!TransactionSynchronizationManager.isSynchronizationActive()) {
            sendAsync(normalized);
            return;
        }

        InvalidateAfterCommit sync = TransactionSynchronizationManager.getSynchronizations().stream()
                .filter(InvalidateAfterCommit.class::isInstance)
                .map(InvalidateAfterCommit.class::cast)
                .findFirst()
                .orElse(null);

        if (sync != null) {
            sync.merge(normalized);
            return;
        }
        TransactionSynchronizationManager.registerSynchronization(new InvalidateAfterCommit(normalized));
    }

    private static List<String> normalizeCodes(Collection<String> userCodes) {
        if (userCodes == null || userCodes.isEmpty()) {
            return Collections.emptyList();
        }
        Set<String> cleaned = new LinkedHashSet<>();
        for (String code : userCodes) {
            if (code != null && !code.isBlank()) {
                cleaned.add(code.trim());
            }
        }
        return cleaned.isEmpty() ? Collections.emptyList() : List.copyOf(cleaned);
    }

    private final class InvalidateAfterCommit implements TransactionSynchronization {
        private boolean invalidateAll;
        private final Set<String> userCodes = new LinkedHashSet<>();

        InvalidateAfterCommit(List<String> initialCodes) {
            merge(initialCodes);
        }

        void merge(List<String> moreCodes) {
            if (moreCodes == null || moreCodes.isEmpty()) {
                invalidateAll = true;
                userCodes.clear();
            } else if (!invalidateAll) {
                userCodes.addAll(moreCodes);
            }
        }

        @Override
        public void afterCommit() {
            sendAsync(invalidateAll ? Collections.emptyList() : List.copyOf(userCodes));
        }
    }

    private void sendAsync(List<String> userCodes) {
        CompletableFuture.runAsync(() -> {
            if (edgeMqttControlService != null && edgeMqttControlService.isConnected()) {
                edgeMqttControlService.publishAccessCacheInvalidate(userCodes);
                if (aiServiceUrl == null || aiServiceUrl.isBlank()) {
                    return;
                }
            }
            String baseUrl = (aiServiceUrl != null && !aiServiceUrl.isBlank()) ? aiServiceUrl.trim() : "http://localhost:8000";
            if (baseUrl.endsWith("/")) {
                baseUrl = baseUrl.substring(0, baseUrl.length() - 1);
            }
            String targetUrl = baseUrl + INVALIDATE_PATH;
            if (invalidateHttpCaller != null) {
                try {
                    ObjectMapper mapper = objectMapper != null ? objectMapper : new ObjectMapper();
                    String jsonBody = mapper.writeValueAsString(Map.of(
                            "user_codes", userCodes != null ? userCodes : Collections.emptyList()
                    ));
                    invalidateHttpCaller.accept(targetUrl, jsonBody);
                } catch (Exception e) {
                    log.warn("Could not serialize/send HTTP access_cache invalidation to AI Service: {}", e.getMessage());
                }
            }
        }).exceptionally(ex -> {
            log.warn("Could not notify AI Service to invalidate access_cache: {}", ex.getMessage());
            return null;
        });
    }
}
