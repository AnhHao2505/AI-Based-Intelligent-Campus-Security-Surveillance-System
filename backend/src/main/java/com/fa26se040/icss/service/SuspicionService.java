package com.fa26se040.icss.service;

import com.fa26se040.icss.config.TechnicalDefaults;
import com.fa26se040.icss.dto.accesscontrol.snapshot.SuspicionAuditSnapshot;
import com.fa26se040.icss.dto.audit.AuditActor;
import com.fa26se040.icss.dto.incident.IncidentDetailResponse;
import com.fa26se040.icss.dto.incident.IncidentEventDto;
import com.fa26se040.icss.dto.suspicion.SuspicionEventDto;
import com.fa26se040.icss.dto.suspicion.SuspicionResolveEventDto;
import com.fa26se040.icss.dto.suspicion.SuspicionResponse;
import com.fa26se040.icss.entity.Camera;
import com.fa26se040.icss.entity.SurveillanceSuspicion;
import com.fa26se040.icss.entity.User;
import com.fa26se040.icss.enums.AuditAction;
import com.fa26se040.icss.enums.AuditTargetType;
import com.fa26se040.icss.enums.CameraStatus;
import com.fa26se040.icss.enums.ConfigKey;
import com.fa26se040.icss.enums.SuspicionStatus;
import com.fa26se040.icss.enums.SuspicionTrigger;
import com.fa26se040.icss.exception.ConcurrentReviewException;
import com.fa26se040.icss.exception.ResourceNotFoundException;
import com.fa26se040.icss.repository.CameraRepository;
import com.fa26se040.icss.repository.SurveillanceSuspicionRepository;
import com.fa26se040.icss.repository.UserRepository;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Sort;
import org.springframework.messaging.simp.SimpMessagingTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.time.OffsetDateTime;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * V180: nghi ngờ người ẩn nấp sau người có quyền. Nhận tin AI, gộp, chỉ cho GUARD nâng thành sự cố hoặc bỏ qua,
 * và tự nâng thành sự cố khi quá thời gian chờ. Chỗ DUY NHẤT gọi sang module sự cố là {@link #ingestIncidentFromSuspicion}.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class SuspicionService {

    public static final String TOPIC_SUSPICIONS = "/topic/suspicions";
    private static final String ESCALATED_EVENT_ID_PREFIX = "suspicion-";
    /** Chặn evidence phình mãi khi một camera gửi liên tục trong cửa sổ gộp. */
    private static final int MAX_EVENTS_PER_SUSPICION = 50;
    private static final int MAX_PAGE_SIZE = 100;
    /** Đồng hồ camera chạy nhanh quá mức này thì dùng giờ Backend. */
    private static final int MAX_FUTURE_SKEW_MINUTES = 5;

    private final SurveillanceSuspicionRepository suspicionRepository;
    private final CameraRepository cameraRepository;
    private final UserRepository userRepository;
    private final SystemConfigService systemConfigService;
    private final SecurityIncidentService securityIncidentService;
    private final AuditService auditService;
    private final SimpMessagingTemplate messagingTemplate;
    private final ObjectMapper objectMapper;

    @org.springframework.beans.factory.annotation.Value("${icss.technical.suspicion-dedup-seconds:30}")
    private int suspicionDedupSeconds = TechnicalDefaults.SUSPICION_DEDUP_SECONDS;

    /**
     * Nhận một tin TAILGATING_SUSPECTED. Trả bản ghi vừa tạo hoặc vừa gộp vào; rỗng nếu tin trùng hoặc camera đã ngừng.
     *
     * @throws IllegalArgumentException tin thiếu / sai dữ liệu (consumer đưa vào dead-letter)
     */
    @Transactional
    public Optional<SuspicionResponse> ingest(SuspicionEventDto event) {
        String eventId = event.getEventId();
        if (eventId == null || eventId.isBlank() || eventId.length() > 64) {
            throw new IllegalArgumentException("event_id của nghi ngờ rỗng hoặc dài quá 64 ký tự");
        }
        SuspicionTrigger trigger = parseTrigger(event.getTrigger());
        Camera camera = cameraRepository.findByCameraCodeAndDeletedAtIsNull(event.getCameraCode())
                .orElseThrow(() -> new IllegalArgumentException("Không tìm thấy camera với mã: " + event.getCameraCode()));
        if (camera.getStatus() == CameraStatus.DECOMMISSIONED) {
            log.warn("Bỏ qua nghi ngờ vì camera [{}] đã ngừng hoạt động", camera.getCameraCode());
            return Optional.empty();
        }
        if (suspicionRepository.existsEvent(eventId, eventProbe(eventId))) {
            log.info("Bỏ qua nghi ngờ trùng event_id [{}]", eventId);
            return Optional.empty();
        }

        OffsetDateTime now = OffsetDateTime.now();
        OffsetDateTime detectedAt = parseDetectedAt(event.getDetectedAt(), now);
        Map<String, Object> evidenceEvent = toEvidenceEvent(event, trigger, detectedAt);

        int dedupSeconds = suspicionDedupSeconds;
        if (dedupSeconds > 0) {
            List<SurveillanceSuspicion> candidates = suspicionRepository.findMergeCandidates(
                    camera.getId(), SuspicionStatus.PENDING, detectedAt.minusSeconds(dedupSeconds), now);
            if (!candidates.isEmpty()) {
                SurveillanceSuspicion target = candidates.get(0);
                merge(target, evidenceEvent, event);
                SurveillanceSuspicion merged = suspicionRepository.saveAndFlush(target);
                SuspicionResponse response = toResponse(merged);
                pushAfterCommit(response);
                log.info("Gộp nghi ngờ [{}] vào bản ghi đang chờ [{}] của camera [{}]",
                        eventId, target.getId(), camera.getCameraCode());
                return Optional.of(response);
            }
        }

        List<Map<String, Object>> events = new ArrayList<>();
        events.add(evidenceEvent);
        Map<String, Object> evidence = new LinkedHashMap<>();
        evidence.put("events", events);
        SurveillanceSuspicion saved = suspicionRepository.saveAndFlush(SurveillanceSuspicion.builder()
                .eventId(eventId)
                .camera(camera)
                .suspicionType(SuspicionEventDto.EVENT_TYPE)
                .trigger(trigger)
                .status(SuspicionStatus.PENDING)
                .evidence(evidence)
                .snapshotPath(cleanPath(event.getImageUrl()))
                .cropPath(cleanPath(event.getCropImageUrl()))
                .detectedAt(detectedAt)
                .expiresAt(detectedAt.plusMinutes(systemConfigService.getIntWithinBounds(ConfigKey.SUSPICION_TTL_MINUTES)))
                .build());
        SuspicionResponse response = toResponse(saved);
        pushAfterCommit(response);
        return Optional.of(response);
    }

    @Transactional(readOnly = true)
    public Page<SuspicionResponse> search(SuspicionStatus status, UUID cameraId, int page, int size) {
        PageRequest pageRequest = PageRequest.of(Math.max(page, 0), Math.min(Math.max(size, 1), MAX_PAGE_SIZE),
                Sort.by(Sort.Direction.DESC, "detectedAt"));
        return suspicionRepository.search(status, cameraId, pageRequest).map(this::toResponse);
    }

    @Transactional(readOnly = true)
    public SuspicionResponse get(UUID id) {
        return toResponse(suspicionRepository.findById(id).orElseThrow(() -> notFound(id)));
    }

    /** Nâng thành sự cố qua đúng đường nhận sự cố của module incident (phân phối, leo thang chạy như sự cố thường). */
    @Transactional
    public SuspicionResponse escalate(UUID id, String actorEmail) {
        SurveillanceSuspicion suspicion = lockPending(id);
        User actor = requireUser(actorEmail);
        SuspicionAuditSnapshot before = SuspicionAuditSnapshot.from(suspicion);

        IncidentDetailResponse incident = ingestIncidentFromSuspicion(
                suspicion,
                "Nâng cấp từ nghi ngờ người ẩn nấp sau người có quyền. Mã nghi ngờ: "
        );
        if (incident == null) {
            throw new ConcurrentReviewException("Camera đang ngừng hoặc thuộc khu công cộng, không tạo được sự cố");
        }

        suspicion.setStatus(SuspicionStatus.ESCALATED);
        suspicion.setIncidentId(incident.getId());
        suspicion.setHandledBy(actor);
        suspicion.setHandledAt(OffsetDateTime.now());
        suspicionRepository.saveAndFlush(suspicion);
        audit(AuditAction.ESCALATE, suspicion, before, "Nâng nghi ngờ thành sự cố", AuditActor.user(actor));

        SuspicionResponse response = toResponse(suspicion);
        pushAfterCommit(response);
        return response;
    }

    @Transactional
    public SuspicionResponse dismiss(UUID id, String reason, String actorEmail) {
        SurveillanceSuspicion suspicion = lockPending(id);
        User actor = requireUser(actorEmail);
        SuspicionAuditSnapshot before = SuspicionAuditSnapshot.from(suspicion);

        suspicion.setStatus(SuspicionStatus.DISMISSED);
        suspicion.setDismissReason(reason.trim());
        suspicion.setHandledBy(actor);
        suspicion.setHandledAt(OffsetDateTime.now());
        suspicionRepository.saveAndFlush(suspicion);
        audit(AuditAction.DISMISS, suspicion, before, suspicion.getDismissReason(), AuditActor.user(actor));

        SuspicionResponse response = toResponse(suspicion);
        pushAfterCommit(response);
        return response;
    }

    /**
     * PENDING quá thời gian chờ (expires_at) -> tự động nâng thành sự cố an ninh thật; nếu camera ngừng hoặc thuộc
     * khu công cộng không sinh được sự cố thì tự đóng với lý do hệ thống. Trả số bản ghi vừa xử lý.
     */
    @Transactional
    public int autoEscalatePending() {
        List<SurveillanceSuspicion> overdue =
                suspicionRepository.findExpiredForUpdate(SuspicionStatus.PENDING, OffsetDateTime.now());
        int processed = 0;
        for (SurveillanceSuspicion suspicion : overdue) {
            SuspicionAuditSnapshot before = SuspicionAuditSnapshot.from(suspicion);
            IncidentDetailResponse incident = ingestIncidentFromSuspicion(
                    suspicion,
                    "Tự động nâng cấp từ nghi ngờ người ẩn nấp sau người có quyền sau khi quá thời gian chờ xác minh. Mã nghi ngờ: "
            );
            AuditActor systemActor = AuditActor.system("SUSPICION_AUTO_ESCALATE");
            suspicion.setHandledBy(null);
            suspicion.setHandledAt(OffsetDateTime.now());
            if (incident != null) {
                suspicion.setStatus(SuspicionStatus.ESCALATED);
                suspicion.setIncidentId(incident.getId());
                suspicionRepository.saveAndFlush(suspicion);
                audit(AuditAction.ESCALATE, suspicion, before,
                        "Hệ thống tự nâng nghi ngờ thành sự cố do quá thời gian chờ", systemActor);
            } else {
                suspicion.setStatus(SuspicionStatus.DISMISSED);
                suspicion.setDismissReason("Hệ thống tự đóng quá hạn chờ: camera ngừng hoạt động hoặc thuộc khu công cộng");
                suspicionRepository.saveAndFlush(suspicion);
                audit(AuditAction.DISMISS, suspicion, before, suspicion.getDismissReason(), systemActor);
            }
            pushAfterCommit(toResponse(suspicion));
            processed++;
        }
        return processed;
    }

    /**
     * Khi cấu hình SUSPICION_TTL_MINUTES thay đổi động, đồng bộ lại hạn chờ (expires_at) của các nghi ngờ PENDING
     * đang chờ xử lý để WebSocket đếm ngược và scheduler tự nâng sự cố áp dụng ngay cấu hình mới.
     */
    @Transactional
    public void syncPendingDeadlines(int ttlMinutes) {
        if (ttlMinutes <= 0) {
            return;
        }
        List<SurveillanceSuspicion> pendingList = suspicionRepository.findByStatusForUpdate(SuspicionStatus.PENDING);
        if (pendingList == null || pendingList.isEmpty()) {
            return;
        }
        OffsetDateTime now = OffsetDateTime.now();
        boolean hasOverdue = false;
        for (SurveillanceSuspicion suspicion : pendingList) {
            OffsetDateTime base = suspicion.getDetectedAt() != null ? suspicion.getDetectedAt() : now;
            OffsetDateTime newDeadline = base.plusMinutes(ttlMinutes);
            suspicion.setExpiresAt(newDeadline);
            suspicionRepository.saveAndFlush(suspicion);
            if (!newDeadline.isAfter(now)) {
                hasOverdue = true;
            } else {
                pushAfterCommit(toResponse(suspicion));
            }
        }
        if (hasOverdue) {
            autoEscalatePending();
        }
    }

    private IncidentDetailResponse ingestIncidentFromSuspicion(SurveillanceSuspicion suspicion, String detailsPrefix) {
        return securityIncidentService.ingestIncident(IncidentEventDto.builder()
                // Cố định theo nghi ngờ: gọi lại không sinh sự cố thứ hai
                .eventId(ESCALATED_EVENT_ID_PREFIX + suspicion.getId())
                .cameraCode(suspicion.getCamera().getCameraCode())
                .eventType(escalatedEventType(suspicion))
                .imageUrl(suspicion.getSnapshotPath())
                .detectedAt(suspicion.getDetectedAt().toString())
                // Không đặt trong ngoặc đơn: module sự cố đọc "(...)" là mã người và ẩn "(UUID)" khi hiển thị
                .details(detailsPrefix + suspicion.getId())
                .build());
    }

    /**
     * Loại sự cố khi nâng cấp: ngoài giờ -> PERSON_INTRUSION, còn lại -> UNKNOWN_PERSON. Lấy after_hours của sự kiện
     * đầu tiên (cùng mốc với detected_at); bản ghi không có khoá này coi như trong giờ.
     */
    private static String escalatedEventType(SurveillanceSuspicion suspicion) {
        boolean afterHours = suspicion.getEvidence() != null
                && suspicion.getEvidence().get("events") instanceof List<?> events
                && !events.isEmpty()
                && events.get(0) instanceof Map<?, ?> first
                && Boolean.TRUE.equals(first.get("after_hours"));
        return afterHours ? "PERSON_INTRUSION" : "UNKNOWN_PERSON";
    }

    private SurveillanceSuspicion lockPending(UUID id) {
        SurveillanceSuspicion suspicion = suspicionRepository.findByIdForUpdate(id).orElseThrow(() -> notFound(id));
        if (suspicion.getStatus() != SuspicionStatus.PENDING) {
            throw new ConcurrentReviewException("Nghi ngờ này không còn chờ xử lý (đã được xử lý hoặc tự nâng thành sự cố).");
        }
        return suspicion;
    }

    private void audit(AuditAction action, SurveillanceSuspicion suspicion, SuspicionAuditSnapshot before,
                       String reason, AuditActor actor) {
        auditService.record(AuditTargetType.SURVEILLANCE_SUSPICION, action, suspicion.getId().toString(),
                suspicion.getCamera().getArea(), null, before, SuspicionAuditSnapshot.from(suspicion), reason,
                actor);
    }

    private User requireUser(String email) {
        return userRepository.findByEmail(email)
                .orElseThrow(() -> new ResourceNotFoundException("Không tìm thấy người dùng đang đăng nhập"));
    }

    private static ResourceNotFoundException notFound(UUID id) {
        return new ResourceNotFoundException("Không tìm thấy nghi ngờ: " + id);
    }

    private static SuspicionTrigger parseTrigger(String raw) {
        for (SuspicionTrigger trigger : SuspicionTrigger.values()) {
            if (trigger.name().equals(raw)) {
                return trigger;
            }
        }
        throw new IllegalArgumentException("trigger của nghi ngờ không hợp lệ: " + raw);
    }

    private static OffsetDateTime parseDetectedAt(String raw, OffsetDateTime now) {
        if (raw == null || raw.isBlank()) {
            return now;
        }
        try {
            OffsetDateTime parsed = OffsetDateTime.parse(raw);
            return parsed.isAfter(now.plusMinutes(MAX_FUTURE_SKEW_MINUTES)) ? now : parsed;
        } catch (DateTimeParseException e) {
            return now;
        }
    }

    private static String cleanPath(String path) {
        if (path == null || path.isBlank() || path.trim().length() > 500) {
            return null;
        }
        return path.trim();
    }

    private String eventProbe(String eventId) {
        try {
            return objectMapper.writeValueAsString(Map.of("events", List.of(Map.of("event_id", eventId))));
        } catch (JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
    }

    private static Map<String, Object> toEvidenceEvent(SuspicionEventDto event, SuspicionTrigger trigger,
                                                       OffsetDateTime detectedAt) {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("event_id", event.getEventId());
        map.put("trigger", trigger.name());
        map.put("detected_at", detectedAt.toString());
        putIfPresent(map, "track_ids", event.getTrackIds());
        putIfPresent(map, "front_identity_code", event.getFrontIdentityCode());
        putIfPresent(map, "occlusion_ratio", event.getOcclusionRatio());
        putIfPresent(map, "appear_point", event.getAppearPoint());
        putIfPresent(map, "duration_seconds", event.getDurationSeconds());
        putIfPresent(map, "confidence", event.getConfidence());
        putIfPresent(map, "after_hours", event.getAfterHours());
        putIfPresent(map, "snapshot_path", cleanPath(event.getImageUrl()));
        putIfPresent(map, "crop_path", cleanPath(event.getCropImageUrl()));
        return map;
    }

    private static void putIfPresent(Map<String, Object> map, String key, Object value) {
        if (value != null) {
            map.put(key, value);
        }
    }

    @SuppressWarnings("unchecked")
    private void merge(SurveillanceSuspicion target, Map<String, Object> evidenceEvent, SuspicionEventDto event) {
        List<Object> events = new ArrayList<>();
        if (target.getEvidence() != null && target.getEvidence().get("events") instanceof List<?> existing) {
            events.addAll((List<Object>) existing);
        }
        if (events.size() < MAX_EVENTS_PER_SUSPICION) {
            events.add(evidenceEvent);
        }
        // Gán map mới để Hibernate nhận ra cột jsonb đã đổi
        Map<String, Object> evidence = new LinkedHashMap<>();
        evidence.put("events", events);
        target.setEvidence(evidence);
        if (target.getSnapshotPath() == null) {
            target.setSnapshotPath(cleanPath(event.getImageUrl()));
        }
        if (target.getCropPath() == null) {
            target.setCropPath(cleanPath(event.getCropImageUrl()));
        }
    }

    /**
     * Nhận tin TAILGATING_RESOLVED khi AI xác minh mặt muộn hợp lệ (AUTHORIZED) hoặc đã phát Sự cố đỏ cho cùng người.
     * Gỡ đúng sự kiện mục tiêu khỏi thẻ PENDING; nếu thẻ chỉ còn 0 sự kiện thì xoá cứng bản ghi khỏi DB và đẩy
     * trạng thái DELETED qua /topic/suspicions để màn GUARD tắt viền/gỡ thẻ ngay. Idempotent nếu thẻ không còn PENDING.
     */
    @Transactional
    public boolean resolveByAi(SuspicionResolveEventDto event) {
        String targetEventId = event != null ? event.getTargetEventId() : null;
        if (targetEventId == null || targetEventId.isBlank() || targetEventId.trim().length() > 64) {
            throw new IllegalArgumentException("target_event_id của giải toả nghi ngờ rỗng hoặc dài quá 64 ký tự");
        }
        targetEventId = targetEventId.trim();

        Optional<UUID> suspicionIdOpt = suspicionRepository.findIdByEventOrMergedEvent(
                targetEventId, eventProbe(targetEventId));
        if (suspicionIdOpt.isEmpty()) {
            log.debug("Bỏ qua giải toả nghi ngờ: không tìm thấy target_event_id [{}]", targetEventId);
            return false;
        }
        SurveillanceSuspicion suspicion = suspicionRepository.findByIdForUpdate(suspicionIdOpt.get()).orElse(null);
        if (suspicion == null || suspicion.getStatus() != SuspicionStatus.PENDING) {
            log.debug("Bỏ qua giải toả nghi ngờ target_event_id [{}]: thẻ không còn ở trạng thái PENDING", targetEventId);
            return false;
        }

        List<Map<String, Object>> remaining = filterOutEvent(suspicion, targetEventId);
        if (remaining == null) {
            return false;
        }

        if (remaining.isEmpty()) {
            UUID deletedId = suspicion.getId();
            UUID cameraId = suspicion.getCamera().getId();
            String cameraCode = suspicion.getCamera().getCameraCode();
            suspicionRepository.delete(suspicion);
            suspicionRepository.flush();

            Map<String, Object> deletedPayload = new LinkedHashMap<>();
            deletedPayload.put("id", deletedId);
            deletedPayload.put("cameraId", cameraId);
            deletedPayload.put("cameraCode", cameraCode);
            deletedPayload.put("status", "DELETED");
            deletedPayload.put("deleted", true);
            if (event.getResolutionReason() != null && !event.getResolutionReason().isBlank()) {
                deletedPayload.put("resolutionReason", event.getResolutionReason().trim());
            }
            pushPayloadAfterCommit(deletedId, deletedPayload);
            log.info("Xoá cứng nghi ngờ [{}] tại camera [{}] theo TAILGATING_RESOLVED (target_event_id={}, reason={})",
                    deletedId, cameraCode, targetEventId, event.getResolutionReason());
            return true;
        }

        Map<String, Object> newEvidence = new LinkedHashMap<>();
        newEvidence.put("events", new ArrayList<Object>(remaining));
        suspicion.setEvidence(newEvidence);
        if (targetEventId.equals(suspicion.getEventId())) {
            promoteHeadFromRemaining(suspicion, remaining);
        }
        SurveillanceSuspicion saved = suspicionRepository.saveAndFlush(suspicion);
        pushAfterCommit(toResponse(saved));
        log.info("Gỡ sự kiện [{}] khỏi nghi ngờ gộp [{}] (còn {} sự kiện)",
                targetEventId, saved.getId(), remaining.size());
        return true;
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> filterOutEvent(SurveillanceSuspicion suspicion, String targetEventId) {
        List<Map<String, Object>> remaining = new ArrayList<>();
        boolean removed = false;
        Object rawEvents = suspicion.getEvidence() != null ? suspicion.getEvidence().get("events") : null;
        if (rawEvents instanceof List<?> list) {
            for (Object item : list) {
                if (item instanceof Map<?, ?> rawMap) {
                    Map<String, Object> entry = new LinkedHashMap<>((Map<String, Object>) rawMap);
                    if (targetEventId.equals(entry.get("event_id"))) {
                        removed = true;
                        continue;
                    }
                    remaining.add(entry);
                }
            }
        } else if (targetEventId.equals(suspicion.getEventId())) {
            removed = true;
        }
        return removed ? remaining : null;
    }

    private static void promoteHeadFromRemaining(SurveillanceSuspicion suspicion, List<Map<String, Object>> remaining) {
        Map<String, Object> head = remaining.get(0);
        Object headEventId = head.get("event_id");
        if (headEventId instanceof String s && !s.isBlank()) {
            suspicion.setEventId(s.trim());
        }
        Object rawTrigger = head.get("trigger");
        if (rawTrigger instanceof String t) {
            suspicion.setTrigger(parseTrigger(t));
        }
        suspicion.setSnapshotPath(firstNonBlankPath(remaining, "snapshot_path"));
        suspicion.setCropPath(firstNonBlankPath(remaining, "crop_path"));
    }

    private static String firstNonBlankPath(List<Map<String, Object>> events, String key) {
        for (Map<String, Object> ev : events) {
            Object val = ev.get(key);
            if (val instanceof String s) {
                String cleaned = cleanPath(s);
                if (cleaned != null) {
                    return cleaned;
                }
            }
        }
        return null;
    }

    private SuspicionResponse toResponse(SurveillanceSuspicion s) {
        Camera camera = s.getCamera();
        return new SuspicionResponse(
                s.getId(), s.getSuspicionType(), s.getTrigger(), s.getStatus(),
                camera.getId(), camera.getCameraCode(), camera.getName(),
                camera.getArea() != null ? camera.getArea().getName() : null,
                mediaUrl(s.getSnapshotPath()), mediaUrl(s.getCropPath()),
                s.getEvidence(), s.getDetectedAt(), s.getExpiresAt(),
                s.getHandledBy() != null ? s.getHandledBy().getFullName() : null,
                s.getHandledAt(), s.getDismissReason(), s.getIncidentId());
    }

    private static String mediaUrl(String path) {
        return path == null ? null : "/api/media/" + path;
    }

    private void pushAfterCommit(SuspicionResponse response) {
        pushPayloadAfterCommit(response.id(), response);
    }

    private void pushPayloadAfterCommit(UUID id, Object payload) {
        Runnable push = () -> {
            try {
                messagingTemplate.convertAndSend(TOPIC_SUSPICIONS, payload);
            } catch (Exception e) {
                log.error("Gửi WebSocket nghi ngờ [{}] lỗi: {}", id, e.getMessage(), e);
            }
        };
        if (!TransactionSynchronizationManager.isSynchronizationActive()) {
            push.run();
            return;
        }
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCommit() {
                push.run();
            }
        });
    }
}
