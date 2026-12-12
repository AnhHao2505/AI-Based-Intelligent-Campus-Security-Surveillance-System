package com.fa26se040.icss.exception;

import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.ResponseStatus;

import java.util.Map;

/**
 * G2: lỗi xác minh tại chỗ của sự cố SUSPICIOUS_MOVING_OBJECT. GlobalExceptionHandler trả {@link #getStatus()} kèm
 * {@link #getErrorCode()}; {@link #getData()} khác null chỉ với VALIDATION_ERROR ({@code { <trường>: <câu lỗi> }}).
 * Mặc định 409 (trường hợp hay gặp nhất: INCIDENT_ONSITE_REQUIRED).
 */
@ResponseStatus(HttpStatus.CONFLICT)
public class IncidentOnSiteException extends RuntimeException {

    /** 409: sự cố bắt buộc đến nơi mà chưa ghi nhận đến nơi đã đóng. */
    public static final String ONSITE_REQUIRED = "INCIDENT_ONSITE_REQUIRED";
    /** 409: đã ghi nhận đến nơi (camera hoặc thủ công) trước đó. */
    public static final String ONSITE_ALREADY_RECORDED = "INCIDENT_ONSITE_ALREADY_RECORDED";
    /** 400: sự cố không thuộc luồng G2 (không phải SUSPICIOUS_MOVING_OBJECT). */
    public static final String ONSITE_NOT_APPLICABLE = "INCIDENT_ONSITE_NOT_APPLICABLE";
    /** 503: không lưu được ảnh xác nhận vào kho bằng chứng. */
    public static final String ONSITE_STORAGE_ERROR = "INCIDENT_ONSITE_STORAGE_ERROR";
    public static final String VALIDATION_ERROR = "VALIDATION_ERROR";

    private final HttpStatus status;
    private final String errorCode;
    private final Map<String, String> data;

    public IncidentOnSiteException(HttpStatus status, String errorCode, String message) {
        this(status, errorCode, message, null);
    }

    public IncidentOnSiteException(HttpStatus status, String errorCode, String message, Map<String, String> data) {
        super(message);
        this.status = status;
        this.errorCode = errorCode;
        this.data = data;
    }

    public static IncidentOnSiteException validation(String field, String message) {
        return new IncidentOnSiteException(HttpStatus.BAD_REQUEST, VALIDATION_ERROR, "Dữ liệu đầu vào không hợp lệ",
                Map.of(field, message));
    }

    public HttpStatus getStatus() {
        return status;
    }

    public String getErrorCode() {
        return errorCode;
    }

    public Map<String, String> getData() {
        return data;
    }
}
