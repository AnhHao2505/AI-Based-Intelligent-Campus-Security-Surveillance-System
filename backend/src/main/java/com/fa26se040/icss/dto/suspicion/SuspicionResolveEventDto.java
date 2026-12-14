package com.fa26se040.icss.dto.suspicion;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

/** Tin TAILGATING_RESOLVED AI gửi qua topic cảnh báo khi xác minh mặt muộn hợp lệ hoặc đã nổ sự cố đỏ. */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
@JsonIgnoreProperties(ignoreUnknown = true)
public class SuspicionResolveEventDto {

    public static final String EVENT_TYPE = "TAILGATING_RESOLVED";

    @JsonProperty("event_id")
    private String eventId;

    @JsonProperty("camera_code")
    private String cameraCode;

    @JsonProperty("event_type")
    private String eventType;

    @JsonProperty("target_event_id")
    private String targetEventId;

    @JsonProperty("resolution_reason")
    private String resolutionReason;

    @JsonProperty("user_code")
    private String userCode;

    @JsonProperty("detected_at")
    private String detectedAt;
}
