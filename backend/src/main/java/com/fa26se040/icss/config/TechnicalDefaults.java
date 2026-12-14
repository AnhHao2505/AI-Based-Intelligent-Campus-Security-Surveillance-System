package com.fa26se040.icss.config;

/**
 * V191: Giá trị mặc định của các tham số kỹ thuật / vận hành nội bộ đã tách khỏi bảng {@code system_configurations}.
 * Các service đọc qua {@code @Value("${icss.technical....:...}")} kèm giá trị khởi tạo tại đây để vừa ghi đè được
 * qua {@code application.yml} / biến môi trường, vừa chạy đúng khi test dựng class trực tiếp ngoài Spring.
 */
public final class TechnicalDefaults {

    private TechnicalDefaults() {
    }

    public static final int SUSPICION_DEDUP_SECONDS = 30;
    public static final int RECORDING_STREAM_TOKEN_SECONDS = 300;
    public static final int ANNOTATED_STREAM_TOKEN_SECONDS = 60;
    public static final int GUEST_PHOTO_URL_TTL_SECONDS = 60;

    public static final int DISPATCH_CHECK_SECONDS = 5;
    public static final int INCIDENT_ESCALATION_CHECK_SECONDS = 30;
    public static final int GUARD_SHIFT_ABSENT_SCAN_MINUTES = 1;
    public static final int NOTIFICATION_STARTING_SOON_SCAN_MINUTES = 5;
    public static final int NOTIFICATION_PENDING_OVERDUE_SCAN_MINUTES = 60;

    public static final int ENTRY_LOG_DEBOUNCE_SECONDS = 30;
    public static final int DISPATCH_LOAD_WINDOW_MINUTES = 60;
    public static final int INCIDENT_DEAD_LETTER_RETENTION_DAYS = 30;
    public static final int REPORT_MAX_RANGE_DAYS = 366;
    public static final int ONSITE_CROSSCHECK_SECONDS = 60;
    public static final int ONSITE_IMAGE_MAX_MB = 10;

    public static final double WALKING_SPEED_MPS = 1.45;
    public static final int FLOOR_CHANGE_SECONDS = 14;

    public static final int LOGIN_IP_RATE_PER_MINUTE = 20;
    public static final int SECURITY_MEMBER_LOOKUP_RATE_PER_MINUTE = 20;

    public static final int USER_BULK_IMPORT_MAX_ROWS = 200;
    public static final int USER_FACE_IMAGE_MAX_KB = 550;
    public static final int GUEST_PHOTO_MAX_KB = 2048;

    public static final int REASON_MIN_LENGTH = 10;
    public static final int REASON_MAX_LENGTH = 500;
    public static final int GUEST_PURPOSE_MIN_LENGTH = 10;
    public static final int GUEST_PURPOSE_MAX_LENGTH = 500;
    public static final String GUEST_CONSENT_NOTICE_VERSION = "v1";

    public static final double ACCESS_CHECK_TIMEOUT_SECONDS = 1.5;
    public static final double ALERT_TARGET_SECONDS = 4.0;
}
