package com.fa26se040.icss.service;

import com.fa26se040.icss.dto.accesscontrol.snapshot.IncidentDeadLetterAuditSnapshot;
import com.fa26se040.icss.dto.audit.AuditActor;
import com.fa26se040.icss.dto.incident.IncidentDeadLetterResponse;
import com.fa26se040.icss.entity.IncidentDeadLetter;
import com.fa26se040.icss.entity.User;
import com.fa26se040.icss.enums.AuditAction;
import com.fa26se040.icss.enums.AuditTargetType;
import com.fa26se040.icss.enums.IncidentDeadLetterStatus;
import com.fa26se040.icss.exception.ResourceNotFoundException;
import com.fa26se040.icss.repository.IncidentDeadLetterRepository;
import com.fa26se040.icss.repository.UserRepository;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fasterxml.jackson.databind.node.TextNode;
import jakarta.persistence.criteria.Predicate;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.core.NestedExceptionUtils;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Sort;
import org.springframework.data.jpa.domain.Specification;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.nio.charset.StandardCharsets;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * V157: lưu và tra cứu tin MQTT sự cố lỗi vĩnh viễn (dead-letter).
 *
 * <p>Trước khi lưu, payload được làm sạch để không giữ dữ liệu cá nhân thừa: ảnh base64 (data URI hoặc chuỗi base64
 * dài) và embedding / vector khuôn mặt (mảng số dài, hoặc trường có tên chứa "base64" / "embedding") bị thay bằng
 * nhãn "[đã bỏ: ...]". Sau đó payload bị cắt ở {@link #MAX_PAYLOAD_CHARS} ký tự. Lý do lỗi chỉ gồm tên lớp ngoại lệ và
 * dòng đầu thông điệp (không lưu stack trace, không lưu phần "Detail: Failing row contains" của PostgreSQL vì phần đó
 * chép lại cả dòng dữ liệu).</p>
 *
 * <p>Các giới hạn dưới đây là kích thước kỹ thuật khớp độ dài cột ở V157, không phải tham số nghiệp vụ.</p>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class IncidentDeadLetterService {

    /** Khớp cột payload VARCHAR(16384): tin hợp lệ của AI khoảng 1 KB, 16 KB đủ dư mà vẫn chặn tin rác cực lớn. */
    static final int MAX_PAYLOAD_CHARS = 16_384;
    static final int MAX_TOPIC_CHARS = 255;
    /** Khớp security_incidents.event_id VARCHAR(100). */
    static final int MAX_EVENT_ID_CHARS = 100;
    static final int MAX_ERROR_TYPE_CHARS = 100;
    static final int MAX_ERROR_MESSAGE_CHARS = 500;
    /** Chuỗi liền từ chừng này ký tự bảng base64 trở lên coi là ảnh / dữ liệu nhị phân mã hoá. */
    static final int BASE64_MIN_RUN = 256;
    /** Mảng toàn số dài hơn mức này coi là embedding / vector khuôn mặt (thường 128 hoặc 512 chiều). */
    static final int NUMERIC_ARRAY_MAX_ITEMS = 32;

    private static final Pattern DATA_URI = Pattern.compile("data:[\\w.+-]+/[\\w.+-]+;base64,[A-Za-z0-9+/=_-]*");
    private static final Pattern BASE64_RUN = Pattern.compile("[A-Za-z0-9+/=_-]{" + BASE64_MIN_RUN + ",}");

    private final IncidentDeadLetterRepository deadLetterRepository;
    private final UserRepository userRepository;
    private final ObjectMapper objectMapper;
    private final AuditService auditService;

    /**
     * Lưu một tin lỗi vĩnh viễn trong transaction riêng (REQUIRES_NEW): không dính rollback của ingest, và lưu xong là
     * commit ngay trước khi consumer ack tin. Lỗi khi lưu được ném ra để consumer phân loại (lỗi DB tạm -> không ack).
     */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public IncidentDeadLetter record(String topic, String rawPayload, String eventId, String errorType, String errorMessage,
                                     OffsetDateTime receivedAt) {
        String raw = rawPayload != null ? rawPayload : "";
        SanitizedPayload clean = sanitize(raw);
        String effectiveEventId = eventId != null && !eventId.isBlank() ? eventId : clean.eventId();

        IncidentDeadLetter deadLetter = IncidentDeadLetter.builder()
                .topic(truncate(topic, MAX_TOPIC_CHARS))
                .payload(clean.payload())
                .payloadSizeBytes(raw.getBytes(StandardCharsets.UTF_8).length)
                .payloadTruncated(clean.truncated())
                .payloadRedacted(clean.redacted())
                .eventId(truncate(effectiveEventId, MAX_EVENT_ID_CHARS))
                .errorType(truncate(errorType != null && !errorType.isBlank() ? errorType : "UNKNOWN", MAX_ERROR_TYPE_CHARS))
                .errorMessage(truncate(firstLine(errorMessage), MAX_ERROR_MESSAGE_CHARS))
                .receivedAt(receivedAt != null ? receivedAt : OffsetDateTime.now(ZoneOffset.UTC))
                .status(IncidentDeadLetterStatus.NEW)
                .build();
        IncidentDeadLetter saved = deadLetterRepository.save(deadLetter);
        log.warn("[MQTT Dead-letter] Đã lưu tin lỗi vĩnh viễn [{}] event_id [{}]: {}",
                saved.getId(), saved.getEventId(), saved.getErrorType());
        return saved;
    }

    /** Tên lớp ngoại lệ ngắn gọn để lưu vào error_type. */
    public static String errorTypeOf(Throwable error) {
        return error != null ? error.getClass().getSimpleName() : null;
    }

    /**
     * Thông điệp lỗi ngắn: Jackson lấy getOriginalMessage() (bỏ phần "Source: ..." chép lại payload); lỗi khác lấy
     * thông điệp của nguyên nhân sâu nhất. Chỉ giữ dòng đầu khi lưu.
     */
    public static String errorMessageOf(Throwable error) {
        if (error == null) {
            return null;
        }
        if (error instanceof JsonProcessingException jsonError) {
            return jsonError.getOriginalMessage();
        }
        return NestedExceptionUtils.getMostSpecificCause(error).getMessage();
    }

    @Transactional(readOnly = true)
    public Page<IncidentDeadLetterResponse> search(IncidentDeadLetterStatus status, OffsetDateTime from, OffsetDateTime to,
                                                   int page, int size) {
        if (from != null && to != null && from.isAfter(to)) {
            throw new IllegalArgumentException("Thời gian bắt đầu không được lớn hơn thời gian kết thúc");
        }
        int safePage = Math.max(0, page);
        int safeSize = size < 1 ? 20 : Math.min(size, 100);
        Pageable pageable = PageRequest.of(safePage, safeSize, Sort.by(Sort.Direction.DESC, "receivedAt"));

        Specification<IncidentDeadLetter> spec = (root, query, cb) -> {
            List<Predicate> predicates = new ArrayList<>();
            if (status != null) {
                predicates.add(cb.equal(root.get("status"), status));
            }
            if (from != null) {
                predicates.add(cb.greaterThanOrEqualTo(root.get("receivedAt"), from));
            }
            if (to != null) {
                predicates.add(cb.lessThanOrEqualTo(root.get("receivedAt"), to));
            }
            return cb.and(predicates.toArray(Predicate[]::new));
        };
        return deadLetterRepository.findAll(spec, pageable).map(IncidentDeadLetterService::toResponse);
    }

    /**
     * Đánh dấu đã xem. Đã REVIEWED thì giữ nguyên người và thời điểm xem lần đầu, và không ghi audit (không có gì thay đổi).
     * Lần đầu: ghi một bản ghi audit REVIEW cùng transaction; ghi audit lỗi thì không đánh dấu được.
     */
    @Transactional
    public IncidentDeadLetterResponse markReviewed(UUID id, String adminEmail) {
        IncidentDeadLetter deadLetter = deadLetterRepository.findById(id)
                .orElseThrow(() -> new ResourceNotFoundException("Không tìm thấy tin MQTT sự cố lỗi"));
        if (deadLetter.getStatus() != IncidentDeadLetterStatus.REVIEWED) {
            User admin = userRepository.findByEmail(adminEmail).orElse(null);
            IncidentDeadLetterAuditSnapshot before = IncidentDeadLetterAuditSnapshot.from(deadLetter);
            deadLetter.setStatus(IncidentDeadLetterStatus.REVIEWED);
            deadLetter.setReviewedAt(OffsetDateTime.now());
            deadLetter.setReviewedBy(admin);
            deadLetter = deadLetterRepository.save(deadLetter);
            auditService.record(AuditTargetType.INCIDENT_DEAD_LETTER, AuditAction.REVIEW, deadLetter.getId().toString(),
                    null, null, before, IncidentDeadLetterAuditSnapshot.from(deadLetter), null,
                    admin != null ? AuditActor.user(admin) : null);
        }
        return toResponse(deadLetter);
    }

    private static IncidentDeadLetterResponse toResponse(IncidentDeadLetter d) {
        User reviewer = d.getReviewedBy();
        return new IncidentDeadLetterResponse(
                d.getId(),
                d.getTopic(),
                d.getPayload(),
                d.getPayloadSizeBytes(),
                d.isPayloadTruncated(),
                d.isPayloadRedacted(),
                d.getEventId(),
                d.getErrorType(),
                d.getErrorMessage(),
                d.getReceivedAt(),
                d.getStatus(),
                d.getReviewedAt(),
                reviewer != null ? reviewer.getId() : null,
                reviewer != null ? reviewer.getFullName() : null);
    }

    // ===== Làm sạch payload =====

    record SanitizedPayload(String payload, boolean redacted, boolean truncated, String eventId) {
    }

    /**
     * JSON đọc được: bỏ ảnh base64 / embedding trong cây JSON (giữ nguyên chuỗi gốc nếu không có gì phải bỏ) và đọc
     * event_id. Không phải JSON: bỏ data URI và chuỗi base64 dài trong văn bản. Sau đó cắt ở MAX_PAYLOAD_CHARS.
     */
    SanitizedPayload sanitize(String raw) {
        String text = raw;
        boolean redacted = false;
        String eventId = null;
        JsonNode root = parseJson(raw);
        if (root != null && root.isContainerNode()) {
            if (root.path("event_id").isTextual()) {
                eventId = root.path("event_id").asText();
            }
            if (redactNode(root)) {
                redacted = true;
                try {
                    text = objectMapper.writeValueAsString(root);
                } catch (JsonProcessingException e) {
                    text = scrubText(raw);
                }
            }
        } else {
            String scrubbed = scrubText(raw);
            redacted = !scrubbed.equals(raw);
            text = scrubbed;
        }
        boolean truncated = text.length() > MAX_PAYLOAD_CHARS;
        if (truncated) {
            int end = MAX_PAYLOAD_CHARS;
            if (Character.isHighSurrogate(text.charAt(end - 1))) {
                end--; // không cắt đôi một ký tự ngoài BMP
            }
            text = text.substring(0, end);
        }
        return new SanitizedPayload(text, redacted, truncated, eventId);
    }

    private JsonNode parseJson(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            return objectMapper.readTree(raw);
        } catch (JsonProcessingException e) {
            return null;
        }
    }

    /** Thay giá trị chứa ảnh base64 / embedding bằng nhãn. Trả về true nếu có thay đổi. */
    private static boolean redactNode(JsonNode node) {
        boolean changed = false;
        if (node instanceof ObjectNode object) {
            List<String> names = new ArrayList<>();
            object.fieldNames().forEachRemaining(names::add);
            for (String name : names) {
                JsonNode child = object.get(name);
                String lower = name.toLowerCase(Locale.ROOT);
                if ((lower.contains("base64") || lower.contains("embedding")) && !child.isNull()) {
                    object.set(name, TextNode.valueOf("[đã bỏ: trường " + name + "]"));
                    changed = true;
                    continue;
                }
                JsonNode replacement = redactedValue(child);
                if (replacement != null) {
                    object.set(name, replacement);
                    changed = true;
                } else if (child.isContainerNode()) {
                    changed |= redactNode(child);
                }
            }
        } else if (node instanceof ArrayNode array) {
            for (int i = 0; i < array.size(); i++) {
                JsonNode child = array.get(i);
                JsonNode replacement = redactedValue(child);
                if (replacement != null) {
                    array.set(i, replacement);
                    changed = true;
                } else if (child.isContainerNode()) {
                    changed |= redactNode(child);
                }
            }
        }
        return changed;
    }

    /** Nhãn thay thế nếu giá trị là chuỗi có base64 hoặc mảng số dài (embedding); null nếu giữ nguyên. */
    private static JsonNode redactedValue(JsonNode value) {
        if (value.isTextual()) {
            String scrubbed = scrubText(value.asText());
            return scrubbed.equals(value.asText()) ? null : TextNode.valueOf(scrubbed);
        }
        if (value.isArray() && value.size() > NUMERIC_ARRAY_MAX_ITEMS) {
            for (JsonNode item : value) {
                if (!item.isNumber()) {
                    return null;
                }
            }
            return TextNode.valueOf("[đã bỏ: mảng số " + value.size() + " phần tử]");
        }
        return null;
    }

    /** Bỏ data URI base64 và chuỗi base64 dài khỏi văn bản. */
    static String scrubText(String text) {
        if (text == null || text.isEmpty()) {
            return text;
        }
        String result = replaceAll(DATA_URI, text, "data URI");
        return replaceAll(BASE64_RUN, result, "base64");
    }

    private static String replaceAll(Pattern pattern, String text, String label) {
        Matcher matcher = pattern.matcher(text);
        StringBuilder out = null;
        int last = 0;
        while (matcher.find()) {
            if (out == null) {
                out = new StringBuilder(text.length());
            }
            out.append(text, last, matcher.start())
                    .append("[đã bỏ: ").append(label).append(' ').append(matcher.end() - matcher.start()).append(" ký tự]");
            last = matcher.end();
        }
        if (out == null) {
            return text;
        }
        return out.append(text, last, text.length()).toString();
    }

    private static String firstLine(String message) {
        if (message == null) {
            return null;
        }
        String trimmed = message.strip();
        int newline = trimmed.indexOf('\n');
        return newline >= 0 ? trimmed.substring(0, newline).strip() : trimmed;
    }

    private static String truncate(String value, int max) {
        if (value == null) {
            return null;
        }
        return value.length() <= max ? value : value.substring(0, max);
    }
}
