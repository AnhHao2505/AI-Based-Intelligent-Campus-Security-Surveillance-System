package com.fa26se040.icss.consumer;

import com.fa26se040.icss.AbstractIntegrationTest;
import com.fa26se040.icss.entity.Area;
import com.fa26se040.icss.entity.Building;
import com.fa26se040.icss.entity.Camera;
import com.fa26se040.icss.entity.Floor;
import com.fa26se040.icss.enums.AreaLevel;
import com.fa26se040.icss.enums.CameraStatus;
import com.fa26se040.icss.enums.OperationalStatus;
import com.fa26se040.icss.repository.AreaRepository;
import com.fa26se040.icss.repository.BuildingRepository;
import com.fa26se040.icss.repository.CameraRepository;
import com.fa26se040.icss.repository.FloorRepository;
import com.fa26se040.icss.repository.SecurityIncidentRepository;
import com.fa26se040.icss.service.SecurityIncidentService;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.eclipse.paho.client.mqttv3.MqttMessage;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.stubbing.Answer;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.mock.mockito.SpyBean;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.util.AopTestUtils;
import org.springframework.test.util.ReflectionTestUtils;

import java.nio.charset.StandardCharsets;
import java.sql.SQLException;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mockingDetails;

/**
 * Không mất sự cố khi DB lỗi tạm, trên DB test thật: consumer ném lại (paho không PUBACK, broker gửi lại tin),
 * transaction của ingestIncident rollback; lần gửi lại tạo đúng 1 sự cố; gửi lại thêm lần nữa (PUBACK lần trước bị mất)
 * thì bước chống trùng event_id bỏ qua. Lỗi vĩnh viễn (camera không tồn tại) không ném, không tạo sự cố.
 *
 * <p>Cách ép lỗi tạm: @SpyBean SecurityIncidentRepository, lần flush() đầu tiên trên luồng test chạy INSERT thật rồi ném
 * lỗi mất kết nối DB (SQLState 08006, như PgJDBC khi đứt kết nối). Tách class riêng vì @SpyBean tạo Spring context riêng.
 * Tắt gọi ghi hình sang AI service (aiServiceUrl rỗng) để test không bắn request ra cổng 8000.</p>
 */
class SecurityIncidentMqttRedeliveryIntegrationTest extends AbstractIntegrationTest {

    private static final String TOPIC = "campus/alerts/incidents";

    @SpyBean
    private SecurityIncidentRepository incidentRepository;
    @Autowired
    private SecurityIncidentMqttConsumer mqttConsumer;
    @Autowired
    private SecurityIncidentService incidentService;
    @Autowired
    private CameraRepository cameraRepository;
    @Autowired
    private AreaRepository areaRepository;
    @Autowired
    private BuildingRepository buildingRepository;
    @Autowired
    private FloorRepository floorRepository;
    @Autowired
    private JdbcTemplate jdbc;
    @Autowired
    private ObjectMapper objectMapper;

    private String eventIdPrefix;
    private Area area;
    private Camera camera;
    private Object originalAiServiceUrl;

    @BeforeEach
    void setUp() {
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        eventIdPrefix = "MQTT-RETRY-" + suffix;
        Building building = buildingRepository.findByNameIgnoreCase("Tòa Beta")
                .orElseGet(() -> buildingRepository.save(Building.builder().name("Tòa Beta").build()));
        Floor floor = floorRepository.findByBuildingNameIgnoreCaseAndNameIgnoreCase("Tòa Beta", "Tầng 1")
                .orElseGet(() -> floorRepository.save(Floor.builder().building(building).name("Tầng 1").floorOrder(1).build()));
        area = areaRepository.save(Area.builder()
                .name("Phòng gửi lại MQTT " + suffix)
                .building("TOA_BETA")
                .floor("1")
                .floorEntity(floor)
                .areaLevel(AreaLevel.CONFIDENTIAL)
                .areaAccessLevel(2)
                .isActive(true)
                .version(0L)
                .build());
        camera = cameraRepository.save(Camera.builder()
                .cameraCode("CAM-RT-" + suffix)
                .name("Camera gửi lại MQTT " + suffix)
                .status(CameraStatus.ACTIVE)
                .operationalStatus(OperationalStatus.ONLINE)
                .area(area)
                .build());

        Object target = AopTestUtils.getUltimateTargetObject(incidentService);
        originalAiServiceUrl = ReflectionTestUtils.getField(target, "aiServiceUrl");
        ReflectionTestUtils.setField(target, "aiServiceUrl", "");
    }

    @AfterEach
    void cleanUp() {
        Object target = AopTestUtils.getUltimateTargetObject(incidentService);
        ReflectionTestUtils.setField(target, "aiServiceUrl", originalAiServiceUrl);
        jdbc.update("DELETE FROM security_incidents WHERE event_id LIKE ?", eventIdPrefix + "%");
        jdbc.update("DELETE FROM incident_dead_letters WHERE event_id LIKE ?", eventIdPrefix + "%");
        jdbc.update("DELETE FROM camera_access_logs WHERE camera_code = ?", camera.getCameraCode());
        cameraRepository.deleteById(camera.getId());
        areaRepository.deleteById(area.getId());
    }

    private MqttMessage message(String eventId, String cameraCode) throws Exception {
        String json = objectMapper.writeValueAsString(Map.of(
                "event_id", eventId,
                "camera_code", cameraCode,
                "event_type", "UNAUTHORIZED_ENTRY",
                "details", "Kiểm thử gửi lại MQTT"));
        return new MqttMessage(json.getBytes(StandardCharsets.UTF_8));
    }

    private int countByEventId(String eventId) {
        return jdbc.queryForObject("SELECT count(*) FROM security_incidents WHERE event_id = ?", Integer.class, eventId);
    }

    private int countEscalations(String eventId) {
        return jdbc.queryForObject("SELECT count(*) FROM incident_escalations e JOIN security_incidents i ON i.id = e.incident_id"
                + " WHERE i.event_id = ?", Integer.class, eventId);
    }

    @Test
    @DisplayName("DB mất kết nối sau INSERT -> consumer ném lại, rollback (0 sự cố); broker gửi lại -> đúng 1 sự cố; gửi lại lần nữa -> vẫn 1")
    void transientDbFailure_redeliveredMessageCreatesExactlyOneIncident() throws Exception {
        String eventId = eventIdPrefix + "-TRANSIENT";
        MqttMessage msg = message(eventId, camera.getCameraCode());

        Thread testThread = Thread.currentThread();
        AtomicBoolean failed = new AtomicBoolean();
        DataAccessResourceFailureException connectionLost = new DataAccessResourceFailureException("could not execute statement",
                new SQLException("An I/O error occurred while sending to the backend.", "08006"));
        // Repository Spring Data là JDK proxy: @SpyBean tạo mock interface, default answer chuyển lời gọi tới repository thật
        // (callRealMethod() không dùng được với method trừu tượng của interface)
        Answer<?> realRepository = mockingDetails(incidentRepository).getMockCreationSettings().getDefaultAnswer();
        doAnswer(invocation -> {
            Object result = realRepository.answer(invocation);
            if (Thread.currentThread() == testThread && failed.compareAndSet(false, true)) {
                throw connectionLost;
            }
            return result;
        }).when(incidentRepository).flush();

        // Lần nhận đầu: INSERT đã chạy rồi mất kết nối -> ném lại, transaction rollback
        assertThatThrownBy(() -> mqttConsumer.messageArrived(TOPIC, msg)).isSameAs(connectionLost);
        assertThat(failed).isTrue();
        assertThat(countByEventId(eventId)).isZero();

        // Broker gửi lại cùng tin -> xử lý bình thường
        assertThatCode(() -> mqttConsumer.messageArrived(TOPIC, msg)).doesNotThrowAnyException();
        assertThat(countByEventId(eventId)).isEqualTo(1);
        assertThat(countEscalations(eventId)).isEqualTo(1);

        // Gửi lại lần nữa (vd PUBACK lần trước bị mất) -> chống trùng event_id bỏ qua, không ném
        assertThatCode(() -> mqttConsumer.messageArrived(TOPIC, msg)).doesNotThrowAnyException();
        assertThat(countByEventId(eventId)).isEqualTo(1);
        assertThat(countEscalations(eventId)).isEqualTo(1);
        // Lỗi tạm không vào dead-letter (V157)
        assertThat(countDeadLetters(eventId)).isZero();
    }

    private int countDeadLetters(String eventId) {
        return jdbc.queryForObject("SELECT count(*) FROM incident_dead_letters WHERE event_id = ?", Integer.class, eventId);
    }

    @Test
    @DisplayName("Lỗi vĩnh viễn (camera không tồn tại) -> consumer không ném (paho PUBACK, broker không gửi lại), không tạo sự cố, lưu đúng 1 dead-letter")
    void permanentFailure_unknownCamera_notRethrownNoIncident() throws Exception {
        String eventId = eventIdPrefix + "-PERMANENT";
        MqttMessage msg = message(eventId, camera.getCameraCode() + "-KHONG-TON-TAI");

        assertThatCode(() -> mqttConsumer.messageArrived(TOPIC, msg)).doesNotThrowAnyException();
        assertThat(countByEventId(eventId)).isZero();
        assertThat(countDeadLetters(eventId)).isEqualTo(1);
    }
}
