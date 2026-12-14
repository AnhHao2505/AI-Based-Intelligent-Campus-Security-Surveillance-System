package com.fa26se040.icss.dto.aiprofile;

import com.fa26se040.icss.validation.ReasonLength;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;

import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Tạo version mới. params: các tham số muốn đổi (khoá như ai_profile_param_specs.param_key); khoá không gửi giữ giá trị
 * của version ACTIVE. baseVersionNo: version ACTIVE mà người sửa đang xem (khác -> 409).
 * <p>
 * G4 P2+P3: modelId (tuỳ chọn, mặc định model của version ACTIVE) phải VALIDATED hoặc BUILT_IN; classPolicies (tuỳ chọn,
 * mặc định chép của version ACTIVE) dạng [{class_name, action}]. Phải có ít nhất một thay đổi: params không rỗng, hoặc
 * modelId, hoặc classPolicies (thiếu cả ba -> 400 VALIDATION_ERROR { params: "Chưa có tham số nào" }).
 * <p>
 * Không còn trường mật khẩu: xác nhận bằng lý do (độ dài {@code @ReasonLength}, ký tự kiểm ở service). Client cũ còn gửi
 * {@code password}: Jackson bỏ qua trường lạ (không bật FAIL_ON_UNKNOWN_PROPERTIES), không kiểm, không ghi.
 */
public record AiProfileCreateVersionRequest(
        @NotNull(message = "Thiếu version gốc")
        Integer baseVersionNo,

        Map<String, Object> params,

        @NotBlank(message = "Vui lòng nhập lý do thay đổi")
        @ReasonLength(subject = "Lý do thay đổi")
        String reason,

        UUID modelId,

        List<Map<String, Object>> classPolicies
) {
    /** Giữ chữ ký cũ (G4 P1): chỉ đổi tham số. */
    public AiProfileCreateVersionRequest(Integer baseVersionNo, Map<String, Object> params, String reason) {
        this(baseVersionNo, params, reason, null, null);
    }
}
