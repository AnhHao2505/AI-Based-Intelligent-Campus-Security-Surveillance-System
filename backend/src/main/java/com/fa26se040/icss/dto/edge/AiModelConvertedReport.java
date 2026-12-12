package com.fa26se040.icss.dto.edge;

import com.fasterxml.jackson.annotation.JsonAlias;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;
import jakarta.validation.constraints.NotBlank;

import java.util.Map;

/**
 * G4 P2+P3 (API nội bộ POST /api/internal/ai-models/{id}/converted): edge báo kết quả chuyển .pt sang .onnx khi không
 * gửi được qua RPC reply. Cùng nội dung với data của reply CONVERT_MODEL; correlation_id phải trùng lệnh đang chờ.
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public record AiModelConvertedReport(
        @NotBlank(message = "Thiếu correlation_id")
        @JsonProperty("correlation_id") @JsonAlias("correlationId") String correlationId,
        @JsonProperty("success") Boolean success,
        @JsonProperty("error_code") @JsonAlias("errorCode") String errorCode,
        @JsonProperty("error_message") @JsonAlias("errorMessage") String errorMessage,
        @JsonProperty("data") Map<String, Object> data
) {}
