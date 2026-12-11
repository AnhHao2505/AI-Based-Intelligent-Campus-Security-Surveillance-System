package com.fa26se040.icss.dto.suspicion;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.List;
import java.util.Map;

/** Tin TAILGATING_SUSPECTED AI gửi qua topic cảnh báo (ai-service: SecurityAlertEvent.to_dict). */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
@JsonIgnoreProperties(ignoreUnknown = true)
public class SuspicionEventDto {

    public static final String EVENT_TYPE = "TAILGATING_SUSPECTED";

    @JsonProperty("event_id")
    private String eventId;

    @JsonProperty("camera_code")
    private String cameraCode;

    @JsonProperty("event_type")
    private String eventType;

    private String trigger;

    @JsonProperty("track_ids")
    private List<Integer> trackIds;

    @JsonProperty("front_identity_code")
    private String frontIdentityCode;

    @JsonProperty("occlusion_ratio")
    private Double occlusionRatio;

    @JsonProperty("appear_point")
    private Map<String, Double> appearPoint;

    @JsonProperty("duration_seconds")
    private Double durationSeconds;

    private Double confidence;

    /** Ảnh toàn cảnh: bucket/objectKey. */
    @JsonProperty("image_url")
    private String imageUrl;

    /** Ảnh cắt người bị nghi ngờ: bucket/objectKey. */
    @JsonProperty("crop_image_url")
    private String cropImageUrl;

    @JsonProperty("detected_at")
    private String detectedAt;

    /** Ngoài giờ theo AI lúc phát hiện; null (tin không có khoá này) coi như trong giờ. */
    @JsonProperty("after_hours")
    private Boolean afterHours;
}
