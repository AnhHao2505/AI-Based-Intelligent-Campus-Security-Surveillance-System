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

    // ---- V182 (G4 P2+P3): model AI tải lên
    /** 409: đã có model còn dùng cùng sha256 (BR-AIM-02); data = { existingModelId, existingModelName }. */
    public static final String MODEL_DUPLICATE = "AI_MODEL_DUPLICATE";
    /** 409: model đang được version AI Profile trỏ tới, không xoá (BR-AIM-06). */
    public static final String MODEL_IN_USE = "AI_MODEL_IN_USE";
    /** 400: thao tác không áp cho model dựng sẵn (xoá, kiểm tra lại). */
    public static final String MODEL_BUILT_IN = "AI_MODEL_BUILT_IN";
    /** 400: model đã RETIRED. */
    public static final String MODEL_RETIRED = "AI_MODEL_RETIRED";
    /** 409: model đang chờ edge chuyển đổi / kiểm tra. */
    public static final String MODEL_BUSY = "AI_MODEL_BUSY";
    /** 409: file .pt đã có bản .onnx còn dùng; data = { convertedModelId }. */
    public static final String MODEL_ALREADY_CONVERTED = "AI_MODEL_ALREADY_CONVERTED";
    /** 503: không có edge trực tuyến / chưa kết nối MQTT để gửi lệnh chuyển đổi / kiểm tra. */
    public static final String MODEL_NO_EDGE_ONLINE = "AI_MODEL_NO_EDGE_ONLINE";
    /** 503: lỗi kho lưu trữ (MinIO) khi lưu / ký link file model. */
    public static final String MODEL_STORAGE_ERROR = "AI_MODEL_STORAGE_ERROR";
    /** 400: model chọn cho version chưa VALIDATED / không phải BUILT_IN, hoặc sai BR-AIM-07; data = { modelId }. */
    public static final String MODEL_NOT_USABLE = "AI_MODEL_NOT_USABLE";
    /** 404: model không có file trên MinIO (dựng sẵn / đã xoá). */
    public static final String MODEL_NO_FILE = "AI_MODEL_NO_FILE";
    /** 409 (API nội bộ): model không chờ kết quả với correlation_id này. */
    public static final String MODEL_RPC_MISMATCH = "AI_MODEL_RPC_MISMATCH";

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
