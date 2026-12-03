package com.fa26se040.icss.service;

import com.fa26se040.icss.dto.accesscontrol.snapshot.IncidentDeadLetterAuditSnapshot;
import com.fa26se040.icss.dto.audit.AuditActor;
import com.fa26se040.icss.entity.IncidentDeadLetter;
import com.fa26se040.icss.entity.User;
import com.fa26se040.icss.enums.AuditAction;
import com.fa26se040.icss.enums.AuditTargetType;
import com.fa26se040.icss.enums.Role;
import com.fa26se040.icss.exception.AuditWriteException;
import com.fa26se040.icss.enums.IncidentDeadLetterStatus;
import com.fa26se040.icss.repository.IncidentDeadLetterRepository;
import com.fa26se040.icss.repository.UserRepository;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.dao.DataIntegrityViolationException;

import java.nio.charset.StandardCharsets;
import java.sql.SQLException;
import java.time.OffsetDateTime;
import java.util.Base64;
import java.util.Random;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/** V157: làm sạch payload (ảnh base64, embedding), cắt kích thước, mô tả lỗi ngắn cho dead-letter. */
@ExtendWith(MockitoExtension.class)
class IncidentDeadLetterServiceTest {

    @Mock
    private IncidentDeadLetterRepository repository;
    @Mock
    private UserRepository userRepository;
    @Mock
    private AuditService auditService;

    private final ObjectMapper objectMapper = new ObjectMapper();
    private IncidentDeadLetterService service;

    @BeforeEach
    void setUp() {
        service = new IncidentDeadLetterService(repository, userRepository, objectMapper, auditService);
    }

    private static String base64Image(int bytes) {
        byte[] data = new byte[bytes];
        new Random(42).nextBytes(data);
        return Base64.getEncoder().encodeToString(data);
    }

    private IncidentDeadLetter recordAndCapture(String payload, String eventId, String errorType, String errorMessage) {
        when(repository.save(any(IncidentDeadLetter.class))).thenAnswer(inv -> inv.getArgument(0));
        return service.record("campus/alerts/incidents", payload, eventId, errorType, errorMessage, null);
    }

    @Test
    @DisplayName("JSON hợp lệ không có gì phải bỏ -> giữ nguyên chuỗi gốc, đọc event_id, NEW, không cắt")
    void plainJson_keptAsIs() {
        String payload = "{\"event_id\":\"EVT-DL-1\",\"camera_code\":\"CAM-X\",\"details\":\"Tên: A (SE001)\"}";

        IncidentDeadLetter d = recordAndCapture(payload, null, "IllegalArgumentException", "Không tìm thấy camera");

        assertThat(d.getPayload()).isEqualTo(payload);
        assertThat(d.getEventId()).isEqualTo("EVT-DL-1");
        assertThat(d.isPayloadRedacted()).isFalse();
        assertThat(d.isPayloadTruncated()).isFalse();
        assertThat(d.getPayloadSizeBytes()).isEqualTo(payload.getBytes(StandardCharsets.UTF_8).length);
        assertThat(d.getStatus()).isEqualTo(IncidentDeadLetterStatus.NEW);
        assertThat(d.getReceivedAt()).isNotNull();
    }

    @Test
    @DisplayName("Ảnh base64, data URI, embedding, trường *base64* / *embedding* -> bị thay nhãn, giữ các trường khác")
    void imagesAndEmbeddings_redacted() throws Exception {
        String image = base64Image(3000);
        String embedding = IntStream.range(0, 512).mapToObj(i -> Double.toString(i * 0.001)).collect(Collectors.joining(","));
        String payload = "{\"event_id\":\"EVT-DL-2\",\"camera_code\":\"CAM-X\","
                + "\"snapshot\":\"" + image + "\","
                + "\"thumb\":\"data:image/jpeg;base64," + base64Image(30) + "\","
                + "\"location\":{\"vector\":[" + embedding + "],\"x\":1,\"y\":2},"
                + "\"face_embedding\":[0.1,0.2],"
                + "\"image_base64\":\"abc\","
                + "\"details\":\"Phát hiện người lạ\"}";

        IncidentDeadLetter d = recordAndCapture(payload, null, "MismatchedInputException", "lỗi");

        assertThat(d.isPayloadRedacted()).isTrue();
        assertThat(d.getPayload()).doesNotContain(image).doesNotContain("data:image/jpeg;base64,")
                .doesNotContain("0.511").doesNotContain("0.1,0.2").doesNotContain("\"abc\"");
        var tree = objectMapper.readTree(d.getPayload());
        assertThat(tree.path("snapshot").asText()).startsWith("[đã bỏ: base64 ");
        assertThat(tree.path("thumb").asText()).startsWith("[đã bỏ: data URI ");
        assertThat(tree.path("location").path("vector").asText()).isEqualTo("[đã bỏ: mảng số 512 phần tử]");
        assertThat(tree.path("location").path("x").asInt()).isEqualTo(1);
        assertThat(tree.path("face_embedding").asText()).isEqualTo("[đã bỏ: trường face_embedding]");
        assertThat(tree.path("image_base64").asText()).isEqualTo("[đã bỏ: trường image_base64]");
        assertThat(tree.path("details").asText()).isEqualTo("Phát hiện người lạ");
        assertThat(d.getEventId()).isEqualTo("EVT-DL-2");
        assertThat(d.getPayloadSizeBytes()).isEqualTo(payload.getBytes(StandardCharsets.UTF_8).length);
    }

    @Test
    @DisplayName("Payload không phải JSON có base64 dài -> bỏ đoạn base64 trong văn bản; payload rỗng / null -> lưu chuỗi rỗng")
    void nonJsonAndEmptyPayload() {
        String image = base64Image(3000);
        IncidentDeadLetter nonJson = recordAndCapture("broken{ img: " + image + " end", null, "JsonParseException", "x");
        assertThat(nonJson.getPayload()).startsWith("broken{ img: [đã bỏ: base64 ").endsWith(" end");
        assertThat(nonJson.isPayloadRedacted()).isTrue();
        assertThat(nonJson.getEventId()).isNull();

        IncidentDeadLetter empty = recordAndCapture(null, null, "EmptyPayload", "Payload rỗng");
        assertThat(empty.getPayload()).isEmpty();
        assertThat(empty.getPayloadSizeBytes()).isZero();
    }

    @Test
    @DisplayName("Payload dài hơn 16 384 ký tự -> cắt đúng 16 384, đánh dấu truncated, giữ kích thước gốc")
    void longPayload_truncated() {
        String longText = "{\"event_id\":\"EVT-DL-3\",\"details\":\"" + "Người lạ ".repeat(5000) + "\"}";

        IncidentDeadLetter d = recordAndCapture(longText, null, "IllegalStateException", "x");

        assertThat(d.isPayloadTruncated()).isTrue();
        assertThat(d.getPayload()).hasSize(IncidentDeadLetterService.MAX_PAYLOAD_CHARS);
        assertThat(d.getPayloadSizeBytes()).isEqualTo(longText.getBytes(StandardCharsets.UTF_8).length);
        assertThat(d.getEventId()).isEqualTo("EVT-DL-3");
    }

    @Test
    @DisplayName("Lý do lỗi: chỉ dòng đầu (bỏ 'Detail: Failing row contains'), tối đa 500 ký tự; event_id cắt ở 100")
    void errorMessage_firstLineOnly_andLimits() {
        DataIntegrityViolationException error = new DataIntegrityViolationException("could not execute statement",
                new SQLException("ERROR: null value in column \"camera_code\" violates not-null constraint\n"
                        + "  Detail: Failing row contains (Nguyễn Văn A, SE001, ...)", "23502"));

        IncidentDeadLetter d = recordAndCapture("{}", "E".repeat(150), IncidentDeadLetterService.errorTypeOf(error),
                IncidentDeadLetterService.errorMessageOf(error));

        assertThat(d.getErrorType()).isEqualTo("DataIntegrityViolationException");
        assertThat(d.getErrorMessage()).isEqualTo("ERROR: null value in column \"camera_code\" violates not-null constraint");
        assertThat(d.getErrorMessage()).doesNotContain("Failing row").doesNotContain("SE001");
        assertThat(d.getEventId()).hasSize(100);

        IncidentDeadLetter longMessage = recordAndCapture("{}", null, "X", "a".repeat(800));
        assertThat(longMessage.getErrorMessage()).hasSize(500);
    }

    @Test
    @DisplayName("Lỗi Jackson -> lấy getOriginalMessage(), không kèm phần 'Source:' chép lại payload")
    void jacksonError_originalMessageOnly() {
        assertThatThrownBy(() -> objectMapper.readTree("{\"secret\":\"SE001\" broken"))
                .isInstanceOf(JsonProcessingException.class)
                .satisfies(e -> {
                    String message = IncidentDeadLetterService.errorMessageOf(e);
                    assertThat(message).doesNotContain("Source:").doesNotContain("SE001");
                    assertThat(IncidentDeadLetterService.errorTypeOf(e)).isEqualTo("JsonParseException");
                });
    }

    @Test
    @DisplayName("receivedAt được truyền vào thì giữ nguyên")
    void receivedAt_kept() {
        when(repository.save(any(IncidentDeadLetter.class))).thenAnswer(inv -> inv.getArgument(0));
        OffsetDateTime at = OffsetDateTime.parse("2026-12-01T10:00:00Z");

        IncidentDeadLetter d = service.record("t", "{}", null, "X", "y", at);

        assertThat(d.getReceivedAt()).isEqualTo(at);
    }

    private IncidentDeadLetter deadLetter(IncidentDeadLetterStatus status) {
        IncidentDeadLetter d = IncidentDeadLetter.builder()
                .id(java.util.UUID.randomUUID())
                .topic("t").payload("{}").eventId("evt-1").errorType("X").errorMessage("y")
                .receivedAt(OffsetDateTime.parse("2026-12-01T10:00:00Z"))
                .status(status)
                .build();
        when(repository.findById(d.getId())).thenReturn(java.util.Optional.of(d));
        return d;
    }

    private User admin() {
        User admin = User.builder().id(java.util.UUID.randomUUID()).email("admin-dl@fpt.edu.vn").role(Role.ADMIN).build();
        when(userRepository.findByEmail(admin.getEmail())).thenReturn(java.util.Optional.of(admin));
        return admin;
    }

    @Test
    @DisplayName("Đánh dấu đã xem lần đầu: ghi đúng MỘT audit REVIEW (NEW -> REVIEWED, actor là ADMIN, id dead-letter), không kèm payload")
    void markReviewed_firstTime_writesOneAudit() {
        IncidentDeadLetter d = deadLetter(IncidentDeadLetterStatus.NEW);
        User admin = admin();
        when(repository.save(any(IncidentDeadLetter.class))).thenAnswer(inv -> inv.getArgument(0));

        service.markReviewed(d.getId(), admin.getEmail());

        ArgumentCaptor<IncidentDeadLetterAuditSnapshot> before = ArgumentCaptor.forClass(IncidentDeadLetterAuditSnapshot.class);
        ArgumentCaptor<IncidentDeadLetterAuditSnapshot> after = ArgumentCaptor.forClass(IncidentDeadLetterAuditSnapshot.class);
        ArgumentCaptor<AuditActor> actor = ArgumentCaptor.forClass(AuditActor.class);
        verify(auditService, times(1)).record(eq(AuditTargetType.INCIDENT_DEAD_LETTER), eq(AuditAction.REVIEW),
                eq(d.getId().toString()), isNull(), isNull(), before.capture(), after.capture(), isNull(), actor.capture());
        assertThat(before.getValue().status()).isEqualTo("NEW");
        assertThat(after.getValue().status()).isEqualTo("REVIEWED");
        assertThat(after.getValue().reviewedAt()).isNotNull();
        assertThat(after.getValue().eventId()).isEqualTo("evt-1");
        assertThat(actor.getValue().getUser()).isSameAs(admin);
    }

    @Test
    @DisplayName("Đã REVIEWED rồi thì đánh dấu lại không đổi gì và không ghi audit")
    void markReviewed_alreadyReviewed_noAudit() {
        IncidentDeadLetter d = deadLetter(IncidentDeadLetterStatus.REVIEWED);

        service.markReviewed(d.getId(), "admin-dl@fpt.edu.vn");

        verifyNoInteractions(auditService);
    }

    @Test
    @DisplayName("Ghi audit lỗi: lỗi lan ra ngoài để transaction (cả việc đánh dấu đã xem) rollback")
    void markReviewed_auditFails_exceptionPropagates() {
        IncidentDeadLetter d = deadLetter(IncidentDeadLetterStatus.NEW);
        User admin = admin();
        when(repository.save(any(IncidentDeadLetter.class))).thenAnswer(inv -> inv.getArgument(0));
        when(auditService.record(any(), any(), any(), any(), any(), any(), any(), any(), any(AuditActor.class)))
                .thenThrow(new AuditWriteException("audit down"));

        assertThatThrownBy(() -> service.markReviewed(d.getId(), admin.getEmail())).isInstanceOf(AuditWriteException.class);
    }
}
