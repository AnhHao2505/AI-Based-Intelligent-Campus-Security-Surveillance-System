package com.fa26se040.icss.dto.accesscontrol.snapshot;

import java.util.List;
import java.util.UUID;

/**
 * V182 (G4 P2+P3): audit AI_MODEL (UPLOAD / VALIDATE / REJECT / DELETE) — trạng thái model trước / sau thao tác.
 * lastCheck*: kết quả lần kiểm gần nhất (kiểm lại model version ACTIVE đang dùng chỉ đổi hai trường này).
 */
public record AiModelAuditSnapshot(
        UUID modelId,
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
        UUID sourceModelId,
        String edgeId,
        String lastCheckStatus,
        String lastCheckMessage
) implements AuditSnapshot {}
