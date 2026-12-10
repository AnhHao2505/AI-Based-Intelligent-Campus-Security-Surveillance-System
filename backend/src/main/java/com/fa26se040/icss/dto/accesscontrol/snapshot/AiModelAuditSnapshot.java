package com.fa26se040.icss.dto.accesscontrol.snapshot;

import java.util.List;
import java.util.UUID;

/** V178 (G4 P2+P3): audit AI_MODEL (UPLOAD / VALIDATE / REJECT / DELETE) — trạng thái model trước / sau thao tác. */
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
        String edgeId
) implements AuditSnapshot {}
