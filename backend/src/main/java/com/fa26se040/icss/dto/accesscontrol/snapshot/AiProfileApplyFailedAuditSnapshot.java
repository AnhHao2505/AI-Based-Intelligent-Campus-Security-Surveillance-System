package com.fa26se040.icss.dto.accesscontrol.snapshot;

/** G4 P1: audit AI_PROFILE / APPLY_FAILED — camera không áp dụng được version ACTIVE (new_value). */
public record AiProfileApplyFailedAuditSnapshot(
        Integer versionNo,
        String cameraCode,
        String edgeId,
        Integer runningProfileVersion,
        String reason
) implements AuditSnapshot {}
