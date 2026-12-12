package com.fa26se040.icss.dto.edge;

import com.fasterxml.jackson.annotation.JsonProperty;

import java.util.UUID;

/** G4 P2+P3 (API nội bộ cho edge): link ký tạm GET / PUT file model trong bucket ai-models. */
public record AiModelDownloadUrlResponse(
        @JsonProperty("model_id") UUID modelId,
        @JsonProperty("object_key") String objectKey,
        @JsonProperty("sha256") String sha256,
        @JsonProperty("format") String format,
        @JsonProperty("url") String url,
        @JsonProperty("expires_in_seconds") int expiresInSeconds
) {}
