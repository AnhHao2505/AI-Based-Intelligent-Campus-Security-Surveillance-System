package com.fa26se040.icss.dto.aiprofile;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;

/**
 * G4 P2+P3: một model AI (danh sách và chi tiết). versionCount = số version AI Profile (mọi trạng thái) trỏ tới model;
 * usedByActiveVersion = version ACTIVE đang dùng model này. rpcPending = đang chờ edge (rpcEdgeId) chuyển đổi / kiểm tra.
 * convertedModelId: bản .onnx còn dùng chuyển từ file .pt này (chỉ có với file .pt).
 * lastCheck*: kết quả lần chuyển đổi / kiểm tra gần nhất (PASSED | FAILED); kiểm lại model version ACTIVE đang dùng chỉ đổi
 * các trường này, status giữ nguyên.
 */
public record AiModelDetailResponse(
        UUID id,
        String name,
        String format,
        String sha256,
        Long sizeBytes,
        String status,
        String task,
        List<String> classNames,
        Integer imgsz,
        Double inferMs,
        String ultralyticsVersion,
        String rejectReason,
        String note,
        UUID sourceModelId,
        UUID convertedModelId,
        String validatedByEdgeId,
        boolean rpcPending,
        String rpcEdgeId,
        OffsetDateTime rpcSentAt,
        String lastCheckStatus,
        String lastCheckMessage,
        String lastCheckEdgeId,
        OffsetDateTime lastCheckAt,
        long versionCount,
        boolean usedByActiveVersion,
        String uploadedByCode,
        String uploadedByName,
        OffsetDateTime createdAt,
        OffsetDateTime updatedAt
) {}
