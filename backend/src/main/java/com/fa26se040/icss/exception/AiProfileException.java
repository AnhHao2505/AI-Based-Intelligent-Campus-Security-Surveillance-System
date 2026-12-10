package com.fa26se040.icss.exception;

import lombok.Getter;
import org.springframework.http.HttpStatus;

import java.util.Map;

/**
 * Lỗi nghiệp vụ AI Profile (G4 P1). Trả qua {@link AiProfileExceptionHandler} theo khung ApiResponse lỗi chung;
 * {@code data} chỉ có khi lỗi theo từng tham số ({@code VALIDATION_ERROR}: {@code { <param_key>: <câu lỗi> }}).
 */
@Getter
public class AiProfileException extends RuntimeException {

    /** baseVersionNo khác version ACTIVE: người khác đã kích hoạt version mới trước (409). */
    public static final String VERSION_CONFLICT = "AI_PROFILE_VERSION_CONFLICT";
    /** Mật khẩu xác nhận sai (400, không dùng 401 / 403 để FE không tự đăng xuất / chuyển trang). */
    public static final String PASSWORD_INVALID = "AI_PROFILE_PASSWORD_INVALID";
    /** Tham số lạ / sai kiểu / ngoài khoảng: data = { param_key: câu lỗi }. */
    public static final String VALIDATION_ERROR = "VALIDATION_ERROR";
    /** Tham số mới trùng hoàn toàn version ACTIVE. */
    public static final String NO_CHANGE = "AI_PROFILE_NO_CHANGE";
    /** Chưa có version ACTIVE (DB thiếu seed V171). */
    public static final String NO_ACTIVE = "AI_PROFILE_NO_ACTIVE";

    private final HttpStatus status;
    private final String errorCode;
    private final transient Map<String, String> data;

    public AiProfileException(HttpStatus status, String errorCode, String message) {
        this(status, errorCode, message, null);
    }

    public AiProfileException(HttpStatus status, String errorCode, String message, Map<String, String> data) {
        super(message);
        this.status = status;
        this.errorCode = errorCode;
        this.data = data;
    }
}
