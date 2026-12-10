package com.fa26se040.icss.dto.aiprofile;

import java.util.List;
import java.util.UUID;

public record AiModelResponse(
        UUID id,
        String name,
        String format,
        String sha256,
        Integer imgsz,
        String task,
        List<String> classNames,
        String ultralyticsVersion,
        String status
) {}
