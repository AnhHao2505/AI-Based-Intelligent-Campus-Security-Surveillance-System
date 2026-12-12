package com.fa26se040.icss.controller;

import com.fa26se040.icss.dto.common.ApiResponse;
import com.fa26se040.icss.dto.edge.AiModelConvertedReport;
import com.fa26se040.icss.dto.edge.AiModelDownloadUrlResponse;
import com.fa26se040.icss.service.AiModelService;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;
import java.util.UUID;

/**
 * G4 P2+P3: API nội bộ cho edge (header X-Service-Key, InternalServiceKeyFilter áp cho /api/internal/**, không JWT).
 * <ul>
 *   <li>GET /{id}/download-url: link ký tạm 5 phút tải file model (chạy model của version ACTIVE, kiểm tra, chuyển đổi).</li>
 *   <li>POST /{id}/converted-upload-url?correlation_id=: link ký tạm PUT tải bản .onnx đã chuyển đổi lên.</li>
 *   <li>POST /{id}/converted: báo kết quả chuyển .pt sang .onnx khi không gửi được qua reply MQTT.</li>
 * </ul>
 */
@RestController
@RequestMapping("/api/internal/ai-models")
@RequiredArgsConstructor
public class InternalAiModelController {

    private final AiModelService aiModelService;

    @GetMapping("/{id}/download-url")
    public ResponseEntity<ApiResponse<AiModelDownloadUrlResponse>> downloadUrl(@PathVariable UUID id) {
        return ResponseEntity.ok(ApiResponse.success(aiModelService.downloadUrl(id), "Lấy link tải model thành công"));
    }

    @PostMapping("/{id}/converted-upload-url")
    public ResponseEntity<ApiResponse<AiModelDownloadUrlResponse>> convertedUploadUrl(
            @PathVariable UUID id,
            @RequestParam("correlation_id") String correlationId) {
        return ResponseEntity.ok(ApiResponse.success(aiModelService.convertedUploadUrl(id, correlationId),
                "Lấy link tải lên bản .onnx thành công"));
    }

    @PostMapping("/{id}/converted")
    public ResponseEntity<ApiResponse<Map<String, Object>>> converted(
            @PathVariable UUID id,
            @Valid @RequestBody AiModelConvertedReport report) {
        boolean accepted = aiModelService.handleConvertedReport(id, report);
        return ResponseEntity.ok(ApiResponse.success(Map.of("accepted", accepted),
                accepted ? "Đã ghi kết quả chuyển đổi model" : "Kết quả chuyển đổi đã được xử lý trước đó"));
    }
}
