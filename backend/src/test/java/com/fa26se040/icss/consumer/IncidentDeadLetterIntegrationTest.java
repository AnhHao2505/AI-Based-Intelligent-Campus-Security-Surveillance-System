package com.fa26se040.icss.consumer;

import com.fa26se040.icss.AbstractIntegrationTest;
import com.fa26se040.icss.dto.incident.IncidentEventDto;
import com.fa26se040.icss.entity.IncidentDeadLetter;
import com.fa26se040.icss.entity.User;
import com.fa26se040.icss.enums.Role;
import com.fa26se040.icss.repository.IncidentDeadLetterRepository;
import com.fa26se040.icss.repository.UserRepository;
import com.fa26se040.icss.security.JwtTokenProvider;
import com.fa26se040.icss.service.IncidentDeadLetterService;
import com.fa26se040.icss.service.SecurityIncidentService;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.eclipse.paho.client.mqttv3.MqttMessage;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.mockito.stubbing.Answer;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.mock.mockito.SpyBean;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.CannotCreateTransactionException;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.UnexpectedRollbackException;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.charset.StandardCharsets;
import java.sql.SQLException;
import java.sql.SQLTransientConnectionException;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.hamcrest.Matchers.hasItem;
import static org.hamcrest.Matchers.not;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mockingDetails;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * V157 trên DB test thật: tin lỗi vĩnh viễn tạo đúng 1 dòng incident_dead_letters và consumer không ném; payload rỗng /
 * không phải JSON vẫn lưu; lỗi tạm và trùng event_id không tạo dòng nào; lưu dead-letter gặp lỗi DB tạm thì ném lại;
 * dead-letter lưu trong transaction riêng (không mất khi transaction bên ngoài rollback); endpoint chỉ ADMIN.
 *
 * <p>Mọi dòng test tạo có topic riêng của lần chạy để dọn đúng dòng của mình. Tách class riêng vì @SpyBean tạo context
 * riêng.</p>
 */
class IncidentDeadLetterIntegrationTest extends AbstractIntegrationTest {

    private static final String BASE = "/api/incident-dead-letters";

    @SpyBean
    private SecurityIncidentService incidentService;
    @SpyBean
    private IncidentDeadLetterRepository deadLetterRepository;

    @Autowired
    private SecurityIncidentMqttConsumer mqttConsumer;
    @Autowired
    private IncidentDeadLetterService deadLetterService;
    @Autowired
    private UserRepository userRepository;
    @Autowired
    private JwtTokenProvider jwtTokenProvider;
    @Autowired
    private PlatformTransactionManager transactionManager;
    @Autowired
    private MockMvc mockMvc;
    @Autowired
    private JdbcTemplate jdbc;
    @Autowired
    private ObjectMapper objectMapper;

    private String suffix;
    private String topic;
    private final List<User> createdUsers = new ArrayList<>();

    @BeforeEach
    void setUp() {
        suffix = UUID.randomUUID().toString().substring(0, 8);
        topic = "test/dead-letter/" + suffix;
    }

    @AfterEach
    void cleanUp() {
        jdbc.update("DELETE FROM incident_dead_letters WHERE topic = ?", topic);
        // Nhật ký kiểm toán không xoá được và giữ FK changed_by tới người thao tác (audit REVIEW), nên chỉ vô hiệu hoá user
        createdUsers.forEach(user -> userRepository.findById(user.getId()).ifPresent(u -> {
            u.setIsActive(false);
            userRepository.save(u);
        }));
        createdUsers.clear();
    }

    private MqttMessage message(String payload) {
        return new MqttMessage(payload.getBytes(StandardCharsets.UTF_8));
    }

    private String alert(String eventId, String cameraCode) throws Exception {
        return objectMapper.writeValueAsString(Map.of(
                "event_id", eventId,
                "camera_code", cameraCode,
                "event_type", "UNAUTHORIZED_ENTRY",
                "details", "Kiểm thử dead-letter"));
    }

    private int countRows() {
        return jdbc.queryForObject("SELECT count(*) FROM incident_dead_letters WHERE topic = ?", Integer.class, topic);
    }

    private User persistUser(Role role) {
        User user = userRepository.save(User.builder()
                .userCode("DL-" + role.name().substring(0, 3) + "-" + suffix)
                .fullName("Dead-letter " + role.name() + " " + suffix)
                .email("dl-" + role.name().toLowerCase() + "-" + suffix + "@fpt.edu.vn")
                .role(role)
                .accessLevel(3)
                .isActive(true)
                .build());
        createdUsers.add(user);
        return user;
    }

    private String bearer(User user) {
        return "Bearer " + jwtTokenProvider.generateToken(user);
    }

    // ---- Consumer ----

    @Test
    @DisplayName("Lỗi vĩnh viễn thật (camera không tồn tại) -> không ném, đúng 1 dòng dead-letter với event_id, loại lỗi, NEW")
    void permanentFailure_unknownCamera_exactlyOneRow() throws Exception {
        String eventId = "DL-" + suffix + "-CAM";

        assertThatCode(() -> mqttConsumer.messageArrived(topic, message(alert(eventId, "CAM-DL-KHONG-CO-" + suffix))))
                .doesNotThrowAnyException();

        assertThat(countRows()).isEqualTo(1);
        Map<String, Object> row = jdbc.queryForMap(
                "SELECT event_id, error_type, error_message, status, payload_truncated, payload_redacted, received_at"
                        + " FROM incident_dead_letters WHERE topic = ?", topic);
        assertThat(row.get("event_id")).isEqualTo(eventId);
        assertThat(row.get("error_type")).isEqualTo("IllegalArgumentException");
        assertThat((String) row.get("error_message")).contains("Không tìm thấy camera");
        assertThat(row.get("status")).isEqualTo("NEW");
        assertThat(row.get("payload_truncated")).isEqualTo(false);
        assertThat(row.get("payload_redacted")).isEqualTo(false);
        assertThat(row.get("received_at")).isNotNull();
    }

    @Test
    @DisplayName("Payload rỗng và payload không phải JSON -> không ném, mỗi tin đúng 1 dòng, payload lưu nguyên văn")
    void emptyAndNonJsonPayload_saved() {
        assertThatCode(() -> mqttConsumer.messageArrived(topic, message(""))).doesNotThrowAnyException();
        assertThatCode(() -> mqttConsumer.messageArrived(topic, message("not-a-json"))).doesNotThrowAnyException();

        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT payload, error_type, event_id FROM incident_dead_letters WHERE topic = ? ORDER BY created_at", topic);
        assertThat(rows).hasSize(2);
        assertThat(rows.get(0).get("payload")).isEqualTo("");
        assertThat(rows.get(0).get("error_type")).isEqualTo("EmptyPayload");
        assertThat(rows.get(1).get("payload")).isEqualTo("not-a-json");
        assertThat((String) rows.get(1).get("error_type")).endsWith("Exception");
        assertThat(rows.get(1).get("event_id")).isNull();
    }

    @Test
    @DisplayName("Lỗi tạm của ingest -> consumer ném lại (broker gửi lại), không tạo dòng dead-letter")
    void transientIngestFailure_noRow() throws Exception {
        CannotCreateTransactionException transientFailure = new CannotCreateTransactionException(
                "Could not open JPA EntityManager for transaction",
                new SQLTransientConnectionException("HikariPool-1 - Connection is not available, request timed out after 30000ms."));
        doThrow(transientFailure).when(incidentService).ingestIncident(any(IncidentEventDto.class));

        assertThatThrownBy(() -> mqttConsumer.messageArrived(topic, message(alert("DL-" + suffix + "-TMP", "CAM-X"))))
                .isSameAs(transientFailure);
        assertThat(countRows()).isZero();
    }

    @Test
    @DisplayName("Trùng event_id vấp unique index -> bỏ qua như cũ, không tạo dòng dead-letter")
    void duplicateEventId_noRow() throws Exception {
        doThrow(new DataIntegrityViolationException("could not execute statement",
                new SQLException("ERROR: duplicate key value violates unique constraint \"uq_security_incidents_event_id\"", "23505")))
                .when(incidentService).ingestIncident(any(IncidentEventDto.class));

        assertThatCode(() -> mqttConsumer.messageArrived(topic, message(alert("DL-" + suffix + "-DUP", "CAM-X"))))
                .doesNotThrowAnyException();
        assertThat(countRows()).isZero();
    }

    @Test
    @DisplayName("Lưu dead-letter gặp lỗi DB tạm -> consumer ném lại, 0 dòng; broker gửi lại -> đúng 1 dòng")
    void deadLetterSaveTransientFailure_rethrownThenSavedOnRedelivery() throws Exception {
        DataAccessResourceFailureException connectionLost = new DataAccessResourceFailureException("could not execute statement",
                new SQLException("An I/O error occurred while sending to the backend.", "08006"));
        Answer<?> real = mockingDetails(deadLetterRepository).getMockCreationSettings().getDefaultAnswer();
        Thread testThread = Thread.currentThread();
        AtomicBoolean failed = new AtomicBoolean();
        doAnswer(invocation -> {
            if (Thread.currentThread() == testThread && failed.compareAndSet(false, true)) {
                throw connectionLost;
            }
            return real.answer(invocation);
        }).when(deadLetterRepository).save(any(IncidentDeadLetter.class));
        MqttMessage msg = message(alert("DL-" + suffix + "-SAVE", "CAM-DL-KHONG-CO-" + suffix));

        assertThatThrownBy(() -> mqttConsumer.messageArrived(topic, msg)).isSameAs(connectionLost);
        assertThat(countRows()).isZero();

        assertThatCode(() -> mqttConsumer.messageArrived(topic, msg)).doesNotThrowAnyException();
        assertThat(countRows()).isEqualTo(1);
    }

    @Test
    @DisplayName("Dead-letter lưu trong transaction riêng: transaction bên ngoài rollback (ingest đã đánh dấu rollback-only) vẫn còn dòng")
    void deadLetter_survivesOuterRollback() throws Exception {
        MqttMessage msg = message(alert("DL-" + suffix + "-RB", "CAM-DL-KHONG-CO-" + suffix));

        // ingest tham gia transaction bên ngoài, lỗi -> rollback-only -> lúc commit ném UnexpectedRollbackException
        assertThatThrownBy(() -> new TransactionTemplate(transactionManager).executeWithoutResult(
                status -> mqttConsumer.messageArrived(topic, msg)))
                .isInstanceOf(UnexpectedRollbackException.class);

        assertThat(countRows()).isEqualTo(1);
    }

    // ---- Endpoint ----

    @Test
    @DisplayName("ADMIN: xem danh sách lọc trạng thái / thời gian, đánh dấu REVIEWED; lọc NEW không còn dòng đó")
    void admin_listsAndMarksReviewed() throws Exception {
        User admin = persistUser(Role.ADMIN);
        IncidentDeadLetter saved = deadLetterService.record(topic, "{\"event_id\":\"DL-" + suffix + "\"}", null,
                "IllegalArgumentException", "Không tìm thấy camera", OffsetDateTime.now());
        String id = saved.getId().toString();
        String from = OffsetDateTime.now().minusHours(1).toString();
        String to = OffsetDateTime.now().plusHours(1).toString();

        mockMvc.perform(get(BASE).header("Authorization", bearer(admin))
                        .param("status", "NEW").param("from", from).param("to", to).param("size", "100"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.content[*].id", hasItem(id)));

        mockMvc.perform(patch(BASE + "/" + id + "/review").header("Authorization", bearer(admin)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("REVIEWED"))
                .andExpect(jsonPath("$.data.reviewedById").value(admin.getId().toString()))
                .andExpect(jsonPath("$.data.reviewedAt").isNotEmpty());
        // V162: đánh dấu lần đầu ghi đúng 1 audit REVIEW (người thao tác, id dead-letter); đánh dấu lại không ghi thêm
        mockMvc.perform(patch(BASE + "/" + id + "/review").header("Authorization", bearer(admin)))
                .andExpect(status().isOk());
        List<Map<String, Object>> reviewAudits = jdbc.queryForList(
                "SELECT changed_by, actor_type FROM audit_logs WHERE target_type = 'INCIDENT_DEAD_LETTER' "
                        + "AND action = 'REVIEW' AND target_id = ?", id);
        assertThat(reviewAudits).hasSize(1);
        assertThat(reviewAudits.get(0).get("changed_by").toString()).isEqualTo(admin.getId().toString());
        assertThat(reviewAudits.get(0).get("actor_type")).isEqualTo("USER");

        mockMvc.perform(get(BASE).header("Authorization", bearer(admin))
                        .param("status", "NEW").param("from", from).param("to", to).param("size", "100"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.content[*].id", not(hasItem(id))));
        mockMvc.perform(get(BASE).header("Authorization", bearer(admin))
                        .param("status", "REVIEWED").param("from", from).param("to", to).param("size", "100"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.content[*].id", hasItem(id)));
    }

    @Test
    @DisplayName("ADMIN: from > to -> 400; id không tồn tại -> 404")
    void admin_badRangeAndUnknownId() throws Exception {
        User admin = persistUser(Role.ADMIN);

        mockMvc.perform(get(BASE).header("Authorization", bearer(admin))
                        .param("from", "2026-12-02T00:00:00Z").param("to", "2026-12-01T00:00:00Z"))
                .andExpect(status().isBadRequest());
        mockMvc.perform(patch(BASE + "/" + UUID.randomUUID() + "/review").header("Authorization", bearer(admin)))
                .andExpect(status().isNotFound());
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(value = Role.class, names = {"FACILITY_MANAGER", "GUARD", "NORMAL_USER"})
    @DisplayName("Vai trò khác ADMIN -> 403 cho GET, PATCH, kể cả khi gửi tham số sai")
    void nonAdmin_forbidden(Role role) throws Exception {
        User user = persistUser(role);
        IncidentDeadLetter saved = deadLetterService.record(topic, "{}", null, "X", "y", OffsetDateTime.now());

        mockMvc.perform(get(BASE).header("Authorization", bearer(user)))
                .andExpect(status().isForbidden());
        mockMvc.perform(get(BASE).header("Authorization", bearer(user)).param("status", "KHONG_HOP_LE"))
                .andExpect(status().isForbidden());
        mockMvc.perform(patch(BASE + "/" + saved.getId() + "/review").header("Authorization", bearer(user)))
                .andExpect(status().isForbidden());
        mockMvc.perform(patch(BASE + "/not-a-uuid/review").header("Authorization", bearer(user)))
                .andExpect(status().isForbidden());

        assertThat(jdbc.queryForObject("SELECT status FROM incident_dead_letters WHERE id = ?", String.class, saved.getId()))
                .isEqualTo("NEW");
    }
}
