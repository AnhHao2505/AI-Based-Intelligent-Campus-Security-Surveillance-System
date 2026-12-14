package com.fa26se040.icss.guest;

import com.fa26se040.icss.AbstractIntegrationTest;
import com.fa26se040.icss.TestFaces;
import com.fa26se040.icss.entity.*;
import com.fa26se040.icss.enums.*;
import com.fa26se040.icss.repository.*;
import com.fa26se040.icss.security.JwtTokenProvider;
import com.fa26se040.icss.service.AiFaceCacheRefreshNotifier;
import com.fa26se040.icss.service.GuestFaceEmbeddingClient;
import com.fa26se040.icss.service.GuestPhotoStorageService;
import com.fa26se040.icss.service.SystemConfigService;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.mockito.Mockito;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.data.domain.Pageable;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.charset.StandardCharsets;
import java.time.OffsetDateTime;
import java.time.temporal.ChronoUnit;
import java.util.*;

/**
 * Nền chung cho test khách G-A / G-C. Mỗi test dùng user + khu vực riêng (hậu tố ngẫu nhiên),
 * dữ liệu không rollback nên chỉ assert trên dữ liệu của chính test.
 * Kho ảnh MinIO được mock (dự án chưa có MinIO container cho test).
 */
public abstract class GuestTestSupport extends AbstractIntegrationTest {

    protected static final String PURPOSE = "Tham quan phòng thí nghiệm theo lời mời";
    protected static final String REASON = "Lý do hợp lệ đủ mười ký tự";
    protected static final double LAT = 10.8418;
    protected static final double LNG = 106.8100;
    /** Ảnh JPG giả: dịch vụ trích khuôn mặt được mock nên backend không giải mã ảnh. */
    protected static final byte[] JPEG = new byte[]{(byte) 0xFF, (byte) 0xD8, (byte) 0xFF, 0x10, 0x20, 0x30};

    @Autowired protected MockMvc mockMvc;
    @Autowired protected ObjectMapper objectMapper;
    @Autowired protected JwtTokenProvider jwtTokenProvider;
    @Autowired protected UserRepository userRepository;
    @Autowired protected AreaRepository areaRepository;
    @Autowired protected BuildingRepository buildingRepository;
    @Autowired protected FloorRepository floorRepository;
    @Autowired protected AreaAssignedPersonnelRepository assignedPersonnelRepository;
    @Autowired protected AccessRequestRepository accessRequestRepository;
    @Autowired protected AreaEventSessionRepository sessionRepository;
    @Autowired protected AuditLogRepository auditLogRepository;
    @Autowired protected NotificationRepository notificationRepository;
    @Autowired protected SystemConfigService systemConfigService;
    @Autowired protected com.fa26se040.icss.service.GuestPhotoService guestPhotoService;
    @Autowired protected com.fa26se040.icss.service.GuestRules guestRules;
    @Autowired protected GuestVisitRepository guestVisitRepository;
    @Autowired protected GuestRepository guestRepository;
    @Autowired protected GuestFaceEmbeddingRepository embeddingRepository;
    @Autowired protected TransactionTemplate transactionTemplate;
    @Autowired protected jakarta.persistence.EntityManager entityManager;

    @MockBean protected GuestPhotoStorageService photoStorage;
    @MockBean protected GuestFaceEmbeddingClient faceClient;
    /** L3: không gọi AI thật; ghi lại mỗi lần gọi có đang trong transaction không (true = bản thật sẽ gửi sau commit). */
    @MockBean protected AiFaceCacheRefreshNotifier aiFaceCacheRefreshNotifier;
    protected final List<Boolean> refreshCallsInTransaction = new java.util.concurrent.CopyOnWriteArrayList<>();

    protected String suffix;
    protected Building building;
    protected Floor floor;
    protected User admin;
    protected User fm;
    protected User fm2;
    protected User hostL2;
    protected User hostL1;
    protected User otherHost;
    protected User guard;
    /** INTERNAL, cấp 2, không bắt buộc chỉ định: host cấp 2 vào bằng ACCESS_LEVEL. */
    protected Area internalArea;
    /** CONTACT, cấp 2, bắt buộc chỉ định: host chỉ vào được bằng AP. */
    protected Area contactArea;
    protected Area highlyArea;
    protected Area publicArea;

    @BeforeEach
    void setUpGuestBase() {
        Mockito.reset(photoStorage, faceClient, aiFaceCacheRefreshNotifier);
        resetRefreshCalls();
        Mockito.doAnswer(inv -> {
            refreshCallsInTransaction.add(TransactionSynchronizationManager.isActualTransactionActive());
            return null;
        }).when(aiFaceCacheRefreshNotifier).notifyAfterCommit();
        // Mặc định mỗi ảnh là một người khác (1 khuôn mặt, vector ngẫu nhiên) để không vướng kiểm trùng khuôn mặt
        Mockito.when(faceClient.extract(Mockito.any(), Mockito.any(), Mockito.any()))
                .thenAnswer(inv -> new GuestFaceEmbeddingClient.Result(1, TestFaces.random()));
        suffix = UUID.randomUUID().toString().substring(0, 8);
        building = buildingRepository.findByNameIgnoreCase("Tòa nhà Test khách")
                .orElseGet(() -> buildingRepository.save(Building.builder()
                        .name("Tòa nhà Test khách").isActive(true).build()));
        floor = floorRepository.save(Floor.builder()
                .name("Tầng 1 " + suffix).floorOrder(1)
                .building(building).isActive(true).build());

        admin = newUser("adm", Role.ADMIN, 3, true);
        fm = newUser("fma", Role.FACILITY_MANAGER, 3, true);
        fm2 = newUser("fmb", Role.FACILITY_MANAGER, 3, true);
        hostL2 = newUser("h2", Role.NORMAL_USER, 2, true);
        hostL1 = newUser("h1", Role.NORMAL_USER, 1, true);
        otherHost = newUser("h2b", Role.NORMAL_USER, 2, true);
        guard = newUser("grd", Role.GUARD, 2, true);

        // V83: Nội bộ và Liên hệ trước gộp thành Bảo mật; giữ hai tên field cũ (hai khu Bảo mật khác nhau) để diff nhỏ
        internalArea = newArea(AreaLevel.CONFIDENTIAL);
        contactArea = newArea(AreaLevel.CONFIDENTIAL);
        highlyArea = newArea(AreaLevel.HIGHLY_CONFIDENTIAL);
        publicArea = newArea(AreaLevel.PUBLIC);

        for (ConfigKey k : List.of(ConfigKey.GUEST_HOST_MIN_LEVEL, ConfigKey.GUEST_MAX_PER_VISIT, ConfigKey.GUEST_VISIT_MAX_HOURS,
                ConfigKey.GUEST_MAX_ADVANCE_DAYS, ConfigKey.GUEST_FACE_RETENTION_HOURS, ConfigKey.GUEST_RECORD_RETENTION_DAYS)) {
            setConfig(k, k.getDefaultValue());
        }
        Object photoTarget = org.springframework.test.util.AopTestUtils.getUltimateTargetObject(guestPhotoService);
        org.springframework.test.util.ReflectionTestUtils.setField(photoTarget, "guestPhotoMaxKb",
                com.fa26se040.icss.config.TechnicalDefaults.GUEST_PHOTO_MAX_KB);
        org.springframework.test.util.ReflectionTestUtils.setField(photoTarget, "guestConsentNoticeVersion",
                com.fa26se040.icss.config.TechnicalDefaults.GUEST_CONSENT_NOTICE_VERSION);
        org.springframework.test.util.ReflectionTestUtils.setField(photoTarget, "guestPhotoUrlTtlSeconds",
                com.fa26se040.icss.config.TechnicalDefaults.GUEST_PHOTO_URL_TTL_SECONDS);
        Object rulesTarget = org.springframework.test.util.AopTestUtils.getUltimateTargetObject(guestRules);
        org.springframework.test.util.ReflectionTestUtils.setField(rulesTarget, "guestPurposeMinLength",
                com.fa26se040.icss.config.TechnicalDefaults.GUEST_PURPOSE_MIN_LENGTH);
        org.springframework.test.util.ReflectionTestUtils.setField(rulesTarget, "guestPurposeMaxLength",
                com.fa26se040.icss.config.TechnicalDefaults.GUEST_PURPOSE_MAX_LENGTH);
    }

    /** Xoá lịch sử gọi notifier trước thao tác cần kiểm (dữ liệu chuẩn bị có thể đã gọi). */
    protected void resetRefreshCalls() {
        refreshCallsInTransaction.clear();
    }

    // ------------------------------------------------------------------ dữ liệu

    protected void setConfig(ConfigKey key, String value) {
        if (!value.equals(systemConfigService.getString(key))) {
            systemConfigService.update(key.name(), value, admin.getEmail());
        }
    }

    protected User newUser(String tag, Role role, int accessLevel, boolean active) {
        User u = saveUser(tag, role, accessLevel, active);
        createdUsers.add(u.getId());
        return u;
    }

    private final List<UUID> createdUsers = new ArrayList<>();

    /**
     * Vô hiệu hoá user fixture sau mỗi test: thông báo "mọi FM / ADMIN đang hoạt động" của các module khác không phải
     * gửi thêm cho user test đã xong (DB test không rollback, số user đang hoạt động tăng dần qua các lượt chạy).
     */
    @AfterEach
    void deactivateFixtureUsers() {
        transactionTemplate.executeWithoutResult(tx -> {
            for (User u : userRepository.findAllById(createdUsers)) {
                u.setIsActive(false);
                userRepository.save(u);
            }
        });
        createdUsers.clear();
    }

    private User saveUser(String tag, Role role, int accessLevel, boolean active) {
        return userRepository.save(User.builder()
                .email("tga." + tag + "." + suffix + "@fpt.edu.vn")
                .userCode("TGA-" + tag.toUpperCase() + "-" + suffix)
                .fullName("Test khách " + tag + " " + suffix)
                .role(role)
                .accessLevel(accessLevel)
                .isActive(active)
                .build());
    }

    /** V83: cấp của khu = cấp của loại, không còn cờ chỉ định đích danh. */
    protected Area newArea(AreaLevel level) {
        return areaRepository.save(Area.builder()
                .name("Khu khách " + level.name().substring(0, 6).toLowerCase() + " " + UUID.randomUUID().toString().substring(0, 6))
                .areaLevel(level)
                .areaAccessLevel(level.level())
                .floorEntity(floor)
                .building(building.getName())
                .floor(floor.getName())
                .centerLatitude(LAT)
                .centerLongitude(LNG)
                .isActive(true)
                .openToMembers(false)
                .build());
    }

    protected Area reload(Area area) {
        return areaRepository.findById(area.getId()).orElseThrow();
    }

    protected AreaAssignedPersonnel newAp(Area area, User user, OffsetDateTime from, OffsetDateTime to) {
        return assignedPersonnelRepository.save(AreaAssignedPersonnel.builder()
                .area(area).user(user).validFrom(from).validTo(to).note("AP test khách").createdBy(fm).build());
    }

    protected AccessRequest newApprovedRequest(Area area, User requester, OffsetDateTime start, OffsetDateTime end) {
        return accessRequestRepository.save(AccessRequest.builder()
                .area(area).requester(requester).requestType(RequestType.INDIVIDUAL)
                .purpose("Đơn test khách " + suffix).startTime(start).endTime(end)
                .status(RequestStatus.APPROVED).reviewer(fm).reviewedAt(OffsetDateTime.now().minusHours(1))
                .build());
    }

    /**
     * Mở sự kiện trực tiếp qua JPA và luôn đóng ở @AfterEach: không để phiên mở sót lại trên DB test dùng chung
     * (V115 bỏ EVENT_MODE_MAX_HOURS / ngân sách; phiên còn mở có thể bị EV-N8 cắt khi test khác đổi giờ ban đêm).
     */
    protected void openEvent(Area area, OffsetDateTime startedAt, OffsetDateTime until) {
        Area a = reload(area);
        a.setOpenToMembers(true);
        a.setOpenUntil(until);
        areaRepository.save(a);
        sessionRepository.save(AreaEventSession.builder()
                .area(a).startedAt(startedAt).plannedEnd(until).actualEnd(null).startedBy(fm).createdAt(startedAt).build());
        openedEventAreas.add(a.getId());
    }

    private final List<UUID> openedEventAreas = new ArrayList<>();

    @AfterEach
    void closeOpenedEvents() {
        for (UUID areaId : openedEventAreas) {
            closeEvents(areaId);
        }
        openedEventAreas.clear();
    }

    /** Đóng các sự kiện còn mở của fixture khách từ lượt chạy trước (chỉ khu vực thuộc tòa TEST_BLD_GA). */
    @BeforeAll
    void closeLeftoverGuestFixtureEvents() {
        List<UUID> areaIds = transactionTemplate.execute(tx -> entityManager.createQuery(
                        "SELECT DISTINCT s.area.id FROM AreaEventSession s WHERE s.actualEnd IS NULL AND s.area.building = 'TEST_BLD_GA'", UUID.class)
                .getResultList());
        if (areaIds != null) {
            areaIds.forEach(this::closeEvents);
        }
    }

    private void closeEvents(UUID areaId) {
        transactionTemplate.executeWithoutResult(tx -> {
            OffsetDateTime now = OffsetDateTime.now();
            for (AreaEventSession s : sessionRepository.findByAreaId(areaId)) {
                if (s.getActualEnd() == null) {
                    // chk_event_sessions_actual_end: started_at <= actual_end <= planned_end (phiên đã quá hạn thì đóng ở planned_end)
                    OffsetDateTime end = now.isBefore(s.getStartedAt()) ? s.getStartedAt() : now;
                    if (s.getPlannedEnd() != null && end.isAfter(s.getPlannedEnd())) {
                        end = s.getPlannedEnd();
                    }
                    s.setActualEnd(end);
                    sessionRepository.save(s);
                }
            }
            areaRepository.findById(areaId).ifPresent(a -> {
                a.setOpenToMembers(false);
                a.setOpenUntil(null);
                areaRepository.save(a);
            });
        });
    }

    /** Mốc tương lai tròn giây: ngày mai + 2 ngày, 09:00 theo giờ hiện tại + offset phút. */
    protected OffsetDateTime future(long plusMinutes) {
        return OffsetDateTime.now().plusDays(2).truncatedTo(ChronoUnit.MINUTES).plusMinutes(plusMinutes);
    }

    /** Lượt khách dựng thẳng qua JPA (không qua API) cho các trạng thái chưa có API tạo ra. */
    protected GuestVisit newVisit(User host, GuestVisitStatus status, OffsetDateTime start, OffsetDateTime end,
                                  List<Area> areas, String... guestNames) {
        return transactionTemplate.execute(tx -> {
            GuestVisit v = GuestVisit.builder()
                    .host(host).purpose(PURPOSE).startTime(start).endTime(end).status(status)
                    .reviewedBy(status == GuestVisitStatus.PENDING ? null : fm)
                    .reviewedAt(status == GuestVisitStatus.PENDING ? null : OffsetDateTime.now().minusMinutes(5))
                    .closedAt(status == GuestVisitStatus.EXPIRED || status == GuestVisitStatus.COMPLETED ? end : null)
                    .cancelledAt(status == GuestVisitStatus.CANCELLED ? OffsetDateTime.now() : null)
                    .build();
            v.getAreas().addAll(areas);
            for (String n : guestNames) {
                v.getGuests().add(Guest.builder().visit(v).fullName(n).build());
            }
            return guestVisitRepository.save(v);
        });
    }

    /** Gắn ảnh + embedding giả vào khách (không qua API) để thử luồng xoá sinh trắc. */
    protected Guest withPhoto(Guest guest, OffsetDateTime expiresAt) {
        return transactionTemplate.execute(tx -> {
            Guest g = guestRepository.findById(guest.getId()).orElseThrow();
            g.setBiometricStatus(GuestBiometricStatus.PHOTO_READY);
            g.setPhotoObjectKey("visits/" + g.getVisit().getId() + "/" + g.getId() + "/test.jpg");
            g.setConsentConfirmedBy(admin);
            g.setConsentConfirmedAt(OffsetDateTime.now().minusMinutes(1));
            g.setConsentNoticeVersion("v1");
            g.setPhotoAttachedAt(OffsetDateTime.now().minusMinutes(1));
            guestRepository.save(g);
            embeddingRepository.save(GuestFaceEmbedding.builder()
                    .guestId(g.getId()).embedding(vector(0.01f)).expiresAt(expiresAt).build());
            return g;
        });
    }

    protected static String vector(float v) {
        StringJoiner sj = new StringJoiner(",", "[", "]");
        for (int i = 0; i < 512; i++) {
            sj.add(Float.toString(v));
        }
        return sj.toString();
    }

    protected GuestVisit visit(UUID id) {
        return guestVisitRepository.findById(id).orElseThrow();
    }

    protected List<Guest> guestsOf(UUID visitId) {
        return guestRepository.findByVisitIdOrderByCreatedAtAscIdAsc(visitId);
    }

    protected Guest guest(UUID id) {
        return guestRepository.findById(id).orElseThrow();
    }

    // ------------------------------------------------------------------ body

    protected Map<String, Object> guestInput(String name, String org) {
        Map<String, Object> g = new LinkedHashMap<>();
        g.put("fullName", name);
        if (org != null) {
            g.put("organization", org);
        }
        return g;
    }

    protected Map<String, Object> createBody(OffsetDateTime start, OffsetDateTime end, List<Area> areas, List<Map<String, Object>> guests) {
        Map<String, Object> b = new LinkedHashMap<>();
        b.put("purpose", PURPOSE);
        b.put("startTime", start.toString());
        b.put("endTime", end.toString());
        b.put("areaIds", areas.stream().map(a -> a.getId().toString()).toList());
        b.put("guests", guests);
        return b;
    }

    protected Map<String, Object> validBody() {
        return createBody(future(0), future(120), List.of(internalArea),
                List.of(guestInput("Nguyễn Văn Khách", "Công ty ABC"), guestInput("Trần Thị Mời", null)));
    }

    /** Ảnh khách gửi kèm khi tạo lượt (phần "photos" của multipart). */
    protected static MockMultipartFile photo(String filename, String contentType, byte[] bytes) {
        return new MockMultipartFile("photos", filename, contentType, bytes);
    }

    protected static MockMultipartFile photo() {
        return photo("khach.jpg", "image/jpeg", JPEG);
    }

    /**
     * Tạo lượt qua API (multipart "data" + "photos"): body chưa có thì tự thêm phiên bản thông báo đồng ý hiện hành
     * và tick đồng ý cho từng khách; mỗi khách một ảnh JPG.
     */
    protected ResultActions createVisit(User actor, Map<String, Object> body) throws Exception {
        Map<String, Object> data = withConsent(body);
        Object guests = data.get("guests");
        int count = guests instanceof List<?> l ? l.size() : 0;
        List<MockMultipartFile> photos = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            photos.add(photo());
        }
        return createVisitRaw(actor, data, photos);
    }

    /** Tạo lượt với đúng body và danh sách ảnh truyền vào (không tự thêm gì). */
    protected ResultActions createVisitRaw(User actor, Map<String, Object> body, List<MockMultipartFile> photos) throws Exception {
        var b = org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart("/api/guest-visits")
                .file(new MockMultipartFile("data", "", MediaType.APPLICATION_JSON_VALUE, objectMapper.writeValueAsBytes(body)));
        photos.forEach(b::file);
        b.header("Authorization", bearer(actor));
        return mockMvc.perform(b);
    }

    /** Bản sao body có consentNoticeVersion (hiện hành) và consentConfirmed = true cho từng khách nếu còn thiếu. */
    @SuppressWarnings("unchecked")
    protected Map<String, Object> withConsent(Map<String, Object> body) {
        Map<String, Object> data = new LinkedHashMap<>(body);
        data.putIfAbsent("consentNoticeVersion", com.fa26se040.icss.config.TechnicalDefaults.GUEST_CONSENT_NOTICE_VERSION);
        if (data.get("guests") instanceof List<?> guests) {
            List<Object> copy = new ArrayList<>();
            for (Object g : guests) {
                if (g instanceof Map<?, ?> m) {
                    Map<String, Object> gm = new LinkedHashMap<>((Map<String, Object>) m);
                    gm.putIfAbsent("consentConfirmed", true);
                    copy.add(gm);
                } else {
                    copy.add(g);
                }
            }
            data.put("guests", copy);
        }
        return data;
    }

    // ------------------------------------------------------------------ HTTP

    protected String bearer(User user) {
        return "Bearer " + jwtTokenProvider.generateToken(user);
    }

    protected ResultActions send(MockHttpServletRequestBuilder builder, User actor, Object body) throws Exception {
        builder.header("Authorization", bearer(actor));
        if (body != null) {
            builder.contentType(MediaType.APPLICATION_JSON)
                    .content(body instanceof String s ? s : objectMapper.writeValueAsString(body));
        }
        return mockMvc.perform(builder);
    }

    protected JsonNode json(MvcResult result) throws Exception {
        String content = result.getResponse().getContentAsString(StandardCharsets.UTF_8);
        return content.isBlank() ? objectMapper.createObjectNode() : objectMapper.readTree(content);
    }

    protected String errorCode(MvcResult result) throws Exception {
        return json(result).path("code").asText(null);
    }

    protected String message(MvcResult result) throws Exception {
        return json(result).path("message").asText("");
    }

    protected int status(MvcResult result) {
        return result.getResponse().getStatus();
    }

    // ------------------------------------------------------------------ audit + thông báo

    protected List<AuditLog> auditsForTarget(String targetId) {
        return auditLogRepository.findAll((root, q, cb) -> cb.equal(root.get("targetId"), targetId));
    }

    protected List<AuditLog> audits(String targetId, AuditTargetType type, AuditAction action) {
        return auditsForTarget(targetId).stream()
                .filter(a -> a.getTargetType() == type && a.getAction() == action).toList();
    }

    protected List<Notification> notificationsOf(User user, NotificationType type) {
        return notificationRepository.findByRecipientIdOrderByCreatedAtDesc(user.getId(), Pageable.unpaged()).getContent()
                .stream().filter(n -> n.getType() == type).toList();
    }
}
