package com.fa26se040.icss.service;

import com.fa26se040.icss.config.TechnicalDefaults;
import com.fa26se040.icss.dto.report.SecurityReportSummaryDto;
import com.fa26se040.icss.dto.report.SecurityReportSummaryDto.*;
import com.fa26se040.icss.entity.Camera;
import com.fa26se040.icss.entity.GuardShift;
import com.fa26se040.icss.entity.SecurityIncident;
import com.fa26se040.icss.entity.User;
import com.fa26se040.icss.enums.AccessResult;
import com.fa26se040.icss.enums.GuestVisitStatus;
import com.fa26se040.icss.enums.IncidentOutcome;
import com.fa26se040.icss.enums.IncidentSeverity;
import com.fa26se040.icss.enums.IncidentStatus;
import com.fa26se040.icss.enums.OperationalStatus;
import com.fa26se040.icss.enums.ShiftStatus;
import com.fa26se040.icss.repository.AccessLogStatsQueryRepository;
import com.fa26se040.icss.repository.CameraRepository;
import com.fa26se040.icss.repository.GuardShiftRepository;
import com.fa26se040.icss.repository.GuestVisitRepository;
import com.fa26se040.icss.repository.SecurityIncidentRepository;
import com.fa26se040.icss.repository.UserRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.temporal.ChronoUnit;
import java.util.*;

/**
 * Service tổng hợp báo cáo an ninh chuyên sâu cho Ban Quản trị (Admin), Quản lý cơ sở (Facility Manager) và Bảo vệ (Guard).
 * Chế độ read-only, tổng hợp dữ liệu sự cố, kiểm soát ra vào, ca trực bảo vệ, camera và lưu lượng khách.
 */
@Slf4j
@Service
@RequiredArgsConstructor
@Transactional(readOnly = true)
public class SecurityReportService {

    private static final ZoneId VN_ZONE = ZoneId.of("Asia/Ho_Chi_Minh");
    private static final String CAMPUS_NAME = "Đại học FPT - Cơ sở Tân Uyên";
    private static final int DEFAULT_MAX_RANGE_DAYS = TechnicalDefaults.REPORT_MAX_RANGE_DAYS;
    private static final String UNKNOWN_SUBJECT_LABEL = "Người lạ / Chưa rõ";
    private static final String NOT_DETERMINED = "Không xác định";
    private static final int SIGNIFICANT_LOG_LIMIT = 20;

    @org.springframework.beans.factory.annotation.Value("${icss.technical.report-max-range-days:366}")
    private int maxRangeDaysConfig = TechnicalDefaults.REPORT_MAX_RANGE_DAYS;

    private final SecurityIncidentRepository securityIncidentRepository;
    private final AccessLogStatsQueryRepository accessLogStatsQueryRepository;
    private final GuardShiftRepository guardShiftRepository;
    private final CameraRepository cameraRepository;
    private final GuestVisitRepository guestVisitRepository;
    private final UserRepository userRepository;
    private final SystemConfigService systemConfigService;

    public SecurityReportSummaryDto generateReport(LocalDate startDate, LocalDate endDate, String userEmail) {
        validateDateRange(startDate, endDate);
        log.info("Generating security surveillance report from [{}] to [{}] for user [{}]", startDate, endDate, userEmail);

        OffsetDateTime from = startDate.atStartOfDay(VN_ZONE).toOffsetDateTime();
        OffsetDateTime to = endDate.atTime(LocalTime.MAX).atZone(VN_ZONE).toOffsetDateTime();
        OffsetDateTime now = OffsetDateTime.now(VN_ZONE);

        // 1. User metadata
        User adminUser = userEmail != null ? userRepository.findByEmail(userEmail).orElse(null) : null;
        String generatedByName = adminUser != null ? adminUser.getFullName() : "Administrator";
        String generatedByEmail = adminUser != null ? adminUser.getEmail() : (userEmail != null ? userEmail : "admin@fpt.edu.vn");

        // 2. Fetch incidents in period
        List<SecurityIncident> incidents = securityIncidentRepository.findIncidentsInPeriod(from, to);

        long totalIncidents = incidents.size();
        long verifiedIncidents = 0;
        long dismissedIncidents = 0;
        long pendingIncidents = 0;

        List<Long> responseTimes = new ArrayList<>();
        List<Long> resolutionTimes = new ArrayList<>();

        Map<String, Long> severityMap = new LinkedHashMap<>();
        for (IncidentSeverity s : IncidentSeverity.values()) {
            severityMap.put(s.name(), 0L);
        }

        Map<String, Long> eventTypeMap = new HashMap<>();
        Map<String, Long> resolutionCategoryMap = new HashMap<>();
        Map<String, Long> areaCountMap = new HashMap<>();
        Map<String, AreaIncidentStatDto> areaDtoMap = new HashMap<>();
        Map<UUID, GuardAggregate> guardMap = new HashMap<>();

        for (SecurityIncident inc : incidents) {
            // Status categorization
            if (inc.getOutcome() == IncidentOutcome.VERIFIED || inc.getStatus() == IncidentStatus.RESOLVED_VERIFIED) {
                verifiedIncidents++;
            } else if (inc.getOutcome() == IncidentOutcome.DISMISSED || inc.getStatus() == IncidentStatus.RESOLVED_DISMISSED) {
                dismissedIncidents++;
            } else if (inc.getStatus() == IncidentStatus.NEW || inc.getStatus() == IncidentStatus.CLAIMED) {
                pendingIncidents++;
            }

            // Response time: detectedAt -> claimedAt
            if (inc.getDetectedAt() != null && inc.getClaimedAt() != null && !inc.getClaimedAt().isBefore(inc.getDetectedAt())) {
                responseTimes.add(Duration.between(inc.getDetectedAt(), inc.getClaimedAt()).getSeconds());
            }

            // Resolution time: claimedAt -> resolvedAt
            if (inc.getClaimedAt() != null && inc.getResolvedAt() != null && !inc.getResolvedAt().isBefore(inc.getClaimedAt())) {
                resolutionTimes.add(Duration.between(inc.getClaimedAt(), inc.getResolvedAt()).getSeconds());
            }

            // Severity
            String sevKey = inc.getSeverity() != null ? inc.getSeverity().name() : "MEDIUM";
            severityMap.put(sevKey, severityMap.getOrDefault(sevKey, 0L) + 1L);

            // Event type
            String eventType = inc.getEventType() != null ? inc.getEventType() : "UNAUTHORIZED_ENTRY";
            eventTypeMap.put(eventType, eventTypeMap.getOrDefault(eventType, 0L) + 1L);

            // Resolution Category
            if (inc.getResolutionCategory() != null) {
                String resCat = inc.getResolutionCategory().name();
                resolutionCategoryMap.put(resCat, resolutionCategoryMap.getOrDefault(resCat, 0L) + 1L);
            }

            // Area aggregation
            String bld = inc.getBuilding() != null && !inc.getBuilding().isBlank() ? inc.getBuilding() : "Toàn trường";
            String areaName = inc.getArea() != null ? inc.getArea().getName() : "Khu vực chung (" + bld + ")";
            UUID areaId = inc.getArea() != null ? inc.getArea().getId() : null;
            areaCountMap.put(areaName, areaCountMap.getOrDefault(areaName, 0L) + 1L);
            areaDtoMap.putIfAbsent(areaName, new AreaIncidentStatDto(areaId, areaName, bld, 0L));

            // Guard performance
            if (inc.getResolvedBy() != null) {
                User g = inc.getResolvedBy();
                guardMap.computeIfAbsent(g.getId(), k -> new GuardAggregate(g.getId(), g.getFullName(), g.getUserCode(), 0L))
                        .increment();
            }
        }

        long resolvedCount = verifiedIncidents + dismissedIncidents;
        Double falseAlarmRate = resolvedCount > 0 ? (double) dismissedIncidents / resolvedCount : 0.0;
        Long avgResponseTimeSeconds = responseTimes.isEmpty() ? null : Math.round(responseTimes.stream().mapToLong(Long::longValue).average().orElse(0.0));
        Long avgResolutionTimeSeconds = resolutionTimes.isEmpty() ? null : Math.round(resolutionTimes.stream().mapToLong(Long::longValue).average().orElse(0.0));

        // Format severity counts
        List<CategoryCountDto> severityCounts = severityMap.entrySet().stream()
                .map(e -> new CategoryCountDto(e.getKey(), getSeverityLabel(e.getKey()), e.getValue(),
                        totalIncidents > 0 ? (double) e.getValue() / totalIncidents : 0.0))
                .toList();

        // Format event type counts
        List<CategoryCountDto> eventTypeCounts = eventTypeMap.entrySet().stream()
                .sorted(Map.Entry.<String, Long>comparingByValue().reversed())
                .map(e -> new CategoryCountDto(e.getKey(), getEventTypeLabel(e.getKey()), e.getValue(),
                        totalIncidents > 0 ? (double) e.getValue() / totalIncidents : 0.0))
                .toList();

        // Format resolution category counts
        List<CategoryCountDto> resolutionCategoryCounts = resolutionCategoryMap.entrySet().stream()
                .sorted(Map.Entry.<String, Long>comparingByValue().reversed())
                .map(e -> new CategoryCountDto(e.getKey(), getResolutionCategoryLabel(e.getKey()), e.getValue(),
                        resolvedCount > 0 ? (double) e.getValue() / resolvedCount : 0.0))
                .toList();

        // Top incident areas (top 5)
        List<AreaIncidentStatDto> topIncidentAreas = areaCountMap.entrySet().stream()
                .sorted(Map.Entry.<String, Long>comparingByValue().reversed())
                .limit(5)
                .map(e -> {
                    AreaIncidentStatDto template = areaDtoMap.get(e.getKey());
                    return new AreaIncidentStatDto(
                            template != null ? template.areaId() : null,
                            e.getKey(),
                            template != null ? template.building() : "",
                            e.getValue()
                    );
                })
                .toList();

        // Top guards
        List<GuardIncidentStatDto> topGuards = guardMap.values().stream()
                .sorted(Comparator.comparingLong(GuardAggregate::getCount).reversed())
                .limit(5)
                .map(g -> new GuardIncidentStatDto(g.guardId, g.fullName, g.userCode, g.count))
                .toList();

        // Sự cố trọng yếu: khi vượt giới hạn thì giữ mức nghiêm trọng hơn, rồi liệt kê theo thời điểm mới nhất
        List<SecurityIncident> significant = incidents.stream()
                .filter(SecurityReportService::isSignificant)
                .toList();
        List<ReportIncidentItemDto> significantIncidents = significant.stream()
                .sorted(Comparator.comparingInt(SecurityReportService::severityRank).reversed())
                .limit(SIGNIFICANT_LOG_LIMIT)
                .sorted(Comparator.comparing(SecurityIncident::getDetectedAt,
                        Comparator.nullsLast(Comparator.reverseOrder())))
                .map(SecurityReportService::toReportItem)
                .toList();

        // 3. Access logs aggregation
        Map<LocalDate, Map<AccessResult, Long>> accessByDay = new HashMap<>();
        Map<AccessResult, Long> accessTotals = new EnumMap<>(AccessResult.class);
        for (AccessResult r : AccessResult.CANONICAL) {
            accessTotals.put(r, 0L);
        }

        for (AccessLogStatsQueryRepository.DayResultCount row
                : accessLogStatsQueryRepository.countByDayAndResult(from, to, VN_ZONE.getId())) {
            try {
                // Tên cũ chưa migrate gộp vào nhãn chuẩn (03/11)
                AccessResult result = AccessResult.valueOf(row.getAccessResult()).canonical();
                LocalDate day = LocalDate.parse(row.getDay());
                long count = row.getTotal() != null ? row.getTotal() : 0L;
                accessByDay.computeIfAbsent(day, d -> new EnumMap<>(AccessResult.class))
                        .merge(result, count, Long::sum);
                accessTotals.merge(result, count, Long::sum);
            } catch (Exception ex) {
                log.warn("Invalid access log result row: {}", row.getAccessResult());
            }
        }

        long totalAccessScans = accessTotals.values().stream().mapToLong(Long::longValue).sum();
        // Nhãn mới (03/11) cộng nhãn cũ chưa migrate
        long authorizedAccessCount = accessTotals.getOrDefault(AccessResult.AUTHORIZED_PERSON, 0L)
                + accessTotals.getOrDefault(AccessResult.AUTHORIZED_ACCESS, 0L);
        long violationAccessCount = totalAccessScans - authorizedAccessCount;

        List<DailyAccessTrendDto> dailyAccessTrends = new ArrayList<>();
        for (LocalDate d = startDate; !d.isAfter(endDate); d = d.plusDays(1)) {
            Map<AccessResult, Long> counts = accessByDay.getOrDefault(d, Map.of());
            long auth = counts.getOrDefault(AccessResult.AUTHORIZED_PERSON, 0L)
                    + counts.getOrDefault(AccessResult.AUTHORIZED_ACCESS, 0L);
            long unauth = counts.getOrDefault(AccessResult.UNAUTHORIZED_PERSON, 0L)
                    + counts.getOrDefault(AccessResult.UNAUTHORIZED_ACCESS, 0L);
            // Sai khung giờ đã gộp vào UNAUTHORIZED_PERSON (03/11); cột này chỉ còn dữ liệu chưa migrate
            long outTime = counts.getOrDefault(AccessResult.ACCESS_OUT_OF_TIME, 0L);
            long unknown = counts.getOrDefault(AccessResult.UNKNOWN_PERSON, 0L);
            long intrusion = counts.getOrDefault(AccessResult.PERSON_INTRUSION, 0L)
                    + counts.getOrDefault(AccessResult.INTRUSION, 0L);
            long suspicious = counts.getOrDefault(AccessResult.SUSPICIOUS_MOVING_OBJECT, 0L);
            long spoof = counts.getOrDefault(AccessResult.FACE_SPOOF, 0L);
            long tailgating = counts.getOrDefault(AccessResult.TAILGATING, 0L);
            long dayTotal = auth + unauth + outTime + unknown + intrusion + suspicious + spoof + tailgating;
            dailyAccessTrends.add(new DailyAccessTrendDto(d, auth, unauth, outTime, unknown, intrusion, dayTotal));
        }

        List<CategoryCountDto> accessResultCounts = accessTotals.entrySet().stream()
                .map(e -> new CategoryCountDto(e.getKey().name(), getAccessResultLabel(e.getKey()), e.getValue(),
                        totalAccessScans > 0 ? (double) e.getValue() / totalAccessScans : 0.0))
                .toList();

        // 4. Guard shift operations
        List<GuardShift> shifts = guardShiftRepository.findByShiftDateBetween(startDate, endDate);
        long scheduledShiftsCount = shifts.size();
        long completedShiftsCount = shifts.stream()
                .filter(s -> s.getStatus() == ShiftStatus.COMPLETED || s.getStatus() == ShiftStatus.CHECKED_IN)
                .count();
        Double shiftFulfillmentRate = scheduledShiftsCount > 0
                ? (double) completedShiftsCount / scheduledShiftsCount
                : 1.0;

        // 5. Cameras
        List<Camera> cameras = cameraRepository.findAll();
        long activeCamerasCount = cameras.stream().filter(c -> c.getDeletedAt() == null).count();
        long onlineCamerasCount = cameras.stream()
                .filter(c -> c.getDeletedAt() == null && c.getOperationalStatus() == OperationalStatus.ONLINE)
                .count();

        // 6. Guest visits
        long totalGuestVisits = guestVisitRepository.countVisitsInPeriod(from, to);
        long approvedGuestVisits = guestVisitRepository.countVisitsInPeriodWithStatuses(
                from, to, List.of(GuestVisitStatus.APPROVED, GuestVisitStatus.COMPLETED)
        );

        return new SecurityReportSummaryDto(
                startDate,
                endDate,
                now,
                generatedByName,
                generatedByEmail,
                CAMPUS_NAME,
                totalIncidents,
                verifiedIncidents,
                dismissedIncidents,
                pendingIncidents,
                falseAlarmRate,
                avgResponseTimeSeconds,
                avgResolutionTimeSeconds,
                totalAccessScans,
                authorizedAccessCount,
                violationAccessCount,
                activeCamerasCount,
                onlineCamerasCount,
                scheduledShiftsCount,
                completedShiftsCount,
                shiftFulfillmentRate,
                totalGuestVisits,
                approvedGuestVisits,
                severityCounts,
                eventTypeCounts,
                resolutionCategoryCounts,
                topIncidentAreas,
                accessResultCounts,
                dailyAccessTrends,
                topGuards,
                significantIncidents,
                significant.size()
        );
    }

    private static String getSeverityLabel(String sev) {
        if (sev == null) return "Trung bình";
        return switch (sev.toUpperCase()) {
            case "CRITICAL" -> "Nguy cấp";
            case "HIGH" -> "Cao";
            case "MEDIUM" -> "Trung bình";
            case "LOW" -> "Thấp";
            default -> sev;
        };
    }

    /** Trọng yếu: không phải báo động giả, và mức Cao/Nguy cấp hoặc đã lập biên bản / chuyển cấp thẩm quyền. */
    private static boolean isSignificant(SecurityIncident inc) {
        if (inc.getStatus() == IncidentStatus.RESOLVED_DISMISSED || inc.getOutcome() == IncidentOutcome.DISMISSED) {
            return false;
        }
        String category = inc.getResolutionCategory() != null ? inc.getResolutionCategory().name() : "";
        return severityRank(inc) >= 2 || "REPORT_FILED".equals(category) || "DETAINED_ESCALATED".equals(category);
    }

    private static int severityRank(SecurityIncident inc) {
        if (inc.getSeverity() == IncidentSeverity.CRITICAL) return 3;
        return inc.getSeverity() == IncidentSeverity.HIGH ? 2 : 1;
    }

    private static ReportIncidentItemDto toReportItem(SecurityIncident inc) {
        String areaName = inc.getArea() != null ? inc.getArea().getName() : null;
        String severity = inc.getSeverity() != null ? inc.getSeverity().name() : "MEDIUM";
        String subject = reportSubject(inc);
        String subjectName = reportSubjectName(inc, subject);
        String notes = stripRepeatedNoteLines(
                formatReportResolutionNotes(inc.getEventType(), inc.getResolutionNotes()),
                areaName, subject, subjectName);
        return new ReportIncidentItemDto(
                inc.getId(),
                inc.getDetectedAt(),
                inc.getCameraCode(),
                (inc.getBuilding() != null ? inc.getBuilding() + " · " : "") + (areaName != null ? areaName : NOT_DETERMINED),
                getEventTypeLabel(inc.getEventType()),
                severity,
                getStatusLabel(inc.getStatus()),
                subject,
                inc.getClaimedBy() != null ? inc.getClaimedBy().getFullName() : NOT_DETERMINED,
                inc.getResolvedBy() != null ? inc.getResolvedBy().getFullName() : NOT_DETERMINED,
                notes,
                inc.getResolutionCategory() != null ? getResolutionCategoryLabel(inc.getResolutionCategory().name()) : NOT_DETERMINED,
                getSeverityLabel(severity),
                subjectName,
                reportHandler(inc)
        );
    }

    /** Họ tên đi kèm mã ở cột "Đối tượng"; sự cố cũ không lưu họ tên thì lấy từ dòng "Tên: Họ tên (mã)" của ghi chú. */
    private static String reportSubjectName(SecurityIncident inc, String subject) {
        String name = inc.getSubjectFullName();
        if (name == null || name.isBlank()) {
            String suffix = " (" + subject + ")";
            name = inc.getResolutionNotes() == null ? null : inc.getResolutionNotes().lines()
                    .map(String::trim)
                    .filter(line -> line.startsWith("Tên:") && line.endsWith(suffix))
                    .map(line -> line.substring("Tên:".length(), line.length() - suffix.length()))
                    .findFirst()
                    .orElse(null);
        }
        if (name == null) return null;
        String clean = SecurityIncidentService.hideInternalIds(name.trim());
        return clean == null || clean.isBlank() || clean.equalsIgnoreCase(subject) ? null : clean;
    }

    /** Người đang / đã xử lý, hiển thị dưới tình trạng của sự cố. */
    private static String reportHandler(SecurityIncident inc) {
        if (inc.getStatus() == null || inc.getStatus() == IncidentStatus.NEW) {
            return "Chưa có bảo vệ tiếp nhận";
        }
        User handler = inc.getResolvedBy() != null ? inc.getResolvedBy() : inc.getClaimedBy();
        return handler != null ? handler.getFullName() : "Không ghi nhận người xử lý";
    }

    /** Bỏ dòng ghi chú tự động lặp lại cột "Vị trí" và cột "Đối tượng". */
    private static String stripRepeatedNoteLines(String notes, String areaName, String subject, String subjectName) {
        String kept = notes.lines()
                .map(String::trim)
                .filter(line -> !line.isEmpty())
                .filter(line -> areaName == null || !line.equalsIgnoreCase("Vị trí: " + areaName))
                .filter(line -> !line.equals("Tên: " + subject))
                .filter(line -> subjectName == null || !(line.startsWith("Tên:") && line.contains(subjectName)))
                .collect(java.util.stream.Collectors.joining("\n"));
        return kept.isBlank() ? NOT_DETERMINED : kept;
    }

    /**
     * Cột "Đối tượng" của báo cáo (web và PDF), cùng quy tắc với API sự cố (PR #333): mã người dùng giữ nguyên; mã nội bộ
     * của khách (guests.id, UUID) không in ra mà hiện họ tên đã nhận diện; không có gì -> "Người lạ / Chưa rõ".
     * Chỉ đổi phần hiển thị, dữ liệu trong DB giữ nguyên.
     */
    private static String reportSubject(SecurityIncident inc) {
        String code = SecurityIncidentService.displaySubjectCode(inc.getSubjectUserCode());
        if (code != null && !code.isBlank()) {
            return code;
        }
        String name = inc.getSubjectFullName();
        // Tên chỉ là một UUID trần (không phải họ tên) thì cũng không in
        if (name != null && !name.isBlank() && SecurityIncidentService.displaySubjectCode(name.trim()) != null) {
            return SecurityIncidentService.hideInternalIds(name.trim());
        }
        String type = inc.getEventType() == null ? "" : inc.getEventType().toUpperCase();
        return switch (type) {
            case "SUSPICIOUS_MOVING_OBJECT", "SUSPICIOUS_MOTION" -> "Vật thể (không phải người)";
            case "ANIMAL_INTRUSION", "ANIMAL_DETECTED" -> "Động vật";
            default -> UNKNOWN_SUBJECT_LABEL;
        };
    }

    private static final java.util.regex.Pattern TAILGATING_AI_NOTE_PATTERN = java.util.regex.Pattern.compile(
            "^(?:\\[(?:TAILGATING|TAILGATING_SUSPECTED)]\\s*)?(?:Tình huống:\\s*)?(?:(?:người|đối tượng)\\s+)?(?:nấp kín sau lưng người có quyền|tách ra từ sau(?:\\s+lưng)? người có quyền|(?:đi\\s+)?bám sát phía sau người có quyền)(?:\\s+rồi mất dấu)?(?:\\s*\\((?:SWALLOWED|PEEL_OFF|TRAILING)\\))?[.\\s]*$",
            java.util.regex.Pattern.CASE_INSENSITIVE | java.util.regex.Pattern.UNICODE_CASE
    );

    private static final java.util.regex.Pattern TAILGATING_FALLBACK_NOTE_PATTERN = java.util.regex.Pattern.compile(
            "^(?:\\[(?:TAILGATING|TAILGATING_SUSPECTED)]\\s*)?phát hiện người trà trộn sau người có quyền(?:\\s+tại\\s+[^.\\n]+)?[.\\s]*$",
            java.util.regex.Pattern.CASE_INSENSITIVE | java.util.regex.Pattern.UNICODE_CASE
    );

    /**
     * Ẩn câu mô tả trigger tự động của AI cho sự cố TAILGATING trong báo cáo (Web/PDF)
     * mà vẫn giữ nguyên ghi chú xử lý của bảo vệ, dòng tự đóng và mọi loại sự cố khác.
     */
    static String formatReportResolutionNotes(String eventType, String resolutionNotes) {
        if (resolutionNotes == null || resolutionNotes.isBlank()) {
            return "Không xác định";
        }
        String sanitized = SecurityIncidentService.hideInternalIds(resolutionNotes);
        if (sanitized == null || sanitized.isBlank()) {
            return "Không xác định";
        }
        String normalizedType = eventType == null ? "" : eventType.trim().toUpperCase();
        if (!"TAILGATING".equals(normalizedType) && !"TAILGATING_SUSPECTED".equals(normalizedType)) {
            return sanitized;
        }
        String filtered = java.util.Arrays.stream(sanitized.split("\\r?\\n"))
                .map(String::trim)
                .filter(line -> !line.isEmpty())
                .filter(line -> !TAILGATING_AI_NOTE_PATTERN.matcher(line).matches()
                        && !TAILGATING_FALLBACK_NOTE_PATTERN.matcher(line).matches())
                .collect(java.util.stream.Collectors.joining("\n"));
        return filtered.isBlank() ? "Không xác định" : filtered;
    }

    private static String getEventTypeLabel(String eventType) {
        if (eventType == null) return "Sự cố an ninh";
        // 5 nhóm nhãn chuẩn lấy từ AccessResult (nguồn nhãn duy nhất); tên cũ trước V95 quy về nhãn của mã mới tương ứng
        return switch (eventType.toUpperCase()) {
            case "UNAUTHORIZED_PERSON", "UNAUTHORIZED_ACCESS", "ACCESS_OUT_OF_TIME", "UNAUTHORIZED_ENTRY", "UNAUTHORIZED" -> AccessResult.UNAUTHORIZED_PERSON.getDescription();
            case "UNKNOWN_PERSON", "UNKNOWN" -> AccessResult.UNKNOWN_PERSON.getDescription();
            case "PERSON_INTRUSION", "INTRUSION", "AFTER_HOURS_ACCESS", "AFTER_HOURS", "AFTER_HOURS_PRESENCE" -> AccessResult.PERSON_INTRUSION.getDescription();
            case "LOITERING" -> "Lảng vảng bất thường";
            case "CROWD_OVERCROWDING" -> "Tụ tập đông người";
            case "CAMERA_TAMPERING" -> "Phá hoại camera / Làm mù";
            case "SUSPICIOUS_MOVING_OBJECT", "SUSPICIOUS_MOTION" -> AccessResult.SUSPICIOUS_MOVING_OBJECT.getDescription();
            case "ANIMAL_INTRUSION", "ANIMAL_DETECTED" -> AccessResult.ANIMAL_INTRUSION.getDescription();
            case "FACE_SPOOF", "FACE_SPOOFING" -> AccessResult.FACE_SPOOF.getDescription();
            case "TAILGATING", "TAILGATING_SUSPECTED" -> AccessResult.TAILGATING.getDescription();
            default -> eventType;
        };
    }

    private static String getResolutionCategoryLabel(String cat) {
        if (cat == null) return "Chưa xác định";
        return switch (cat.toUpperCase()) {
            case "REPORT_FILED" -> "Lập biên bản vi phạm";
            case "ESCORTED_OUT" -> "Áp giải ra ngoài";
            case "REMINDED_DISPERSED" -> "Nhắc nhở / Giải tán";
            case "AUTHORIZED_EXCEPTION" -> "Trường hợp ngoại lệ hợp lệ";
            case "FALSE_ALARM" -> "Báo động giả / Nhầm lẫn";
            case "DETAINED_ESCALATED" -> "Tạm giữ & chuyển cấp thẩm quyền";
            case "OTHER" -> "Xử lý khác";
            default -> cat;
        };
    }

    private static String getStatusLabel(IncidentStatus status) {
        if (status == null) return "—";
        return switch (status) {
            case NEW -> "Chờ xử lý";
            case CLAIMED -> "Đang xử lý";
            case RESOLVED_VERIFIED -> "Đã xác minh";
            case RESOLVED_DISMISSED -> "Báo động giả";
        };
    }

    private static String getAccessResultLabel(AccessResult res) {
        if (res == null) return "—";
        // Nhãn từ AccessResult; tên cũ quy về mã mới (03/11: sai khung giờ tính như không có quyền)
        return res.canonical().getDescription();
    }

    private void validateDateRange(LocalDate startDate, LocalDate endDate) {
        if (startDate == null || endDate == null) {
            throw new IllegalArgumentException("Ngày bắt đầu và ngày kết thúc không được để trống");
        }
        if (startDate.isAfter(endDate)) {
            throw new IllegalArgumentException("Ngày bắt đầu không được lớn hơn ngày kết thúc");
        }
        int maxDays = maxRangeDaysConfig;
        if (maxDays < 1) {
            maxDays = DEFAULT_MAX_RANGE_DAYS;
        }
        long inclusiveDays = ChronoUnit.DAYS.between(startDate, endDate) + 1;
        if (inclusiveDays > maxDays) {
            throw new IllegalArgumentException(
                    "Khoảng thời gian tạo báo cáo không được vượt quá " + maxDays + " ngày (đang chọn: " + inclusiveDays + " ngày)"
            );
        }
    }

    private static class GuardAggregate {
        final UUID guardId;
        final String fullName;
        final String userCode;
        long count;

        GuardAggregate(UUID guardId, String fullName, String userCode, long count) {
            this.guardId = guardId;
            this.fullName = fullName;
            this.userCode = userCode;
            this.count = count;
        }

        void increment() {
            this.count++;
        }

        long getCount() {
            return count;
        }
    }
}
