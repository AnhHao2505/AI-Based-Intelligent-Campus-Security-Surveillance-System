package com.fa26se040.icss.dto.accesscontrol.snapshot;

import com.fa26se040.icss.dto.aiprofile.AiProfileParamChange;

import java.util.List;
import java.util.Map;

/**
 * G4 P1: audit AI_PROFILE / ACTIVATE | ROLLBACK. old_value = version bị thay (diff null), new_value = version mới
 * kèm diff so với version cũ.
 */
public record AiProfileAuditSnapshot(
        Integer versionNo,
        String modelName,
        Map<String, Object> params,
        List<Map<String, Object>> classPolicies,
        Integer rollbackOfVersionNo,
        List<AiProfileParamChange> diff
) implements AuditSnapshot {}
