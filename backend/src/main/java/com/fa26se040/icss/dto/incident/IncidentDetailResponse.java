package com.fa26se040.icss.dto.incident;

import com.fa26se040.icss.enums.FalseAlarmReason;
import com.fa26se040.icss.enums.OnSiteCrosscheck;
import com.fa26se040.icss.enums.OnSiteManualReason;
import com.fa26se040.icss.enums.OnSiteMethod;
import com.fa26se040.icss.enums.CameraType;
import com.fa26se040.icss.enums.IncidentDispatchStage;
import com.fa26se040.icss.enums.IncidentOutcome;
import com.fa26se040.icss.enums.IncidentResolutionCategory;
import com.fa26se040.icss.enums.IncidentSeverity;
import com.fa26se040.icss.enums.IncidentStatus;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.time.OffsetDateTime;
import java.util.UUID;

@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class IncidentDetailResponse {
    private UUID id;
    private String eventId;
    private String cameraCode;
    private String cameraName;
    private CameraType cameraType;
    private UUID areaId;
    private String areaName;
    private String building;
    private String floor;
    private Double mapLatitude;
    private Double mapLongitude;
    private Integer mapFloorOrder;
    private String eventType;
    private String imageUrl;
    private OffsetDateTime detectedAt;
    private IncidentStatus status;
    private UUID claimedById;
    private String claimedByName;
    private String claimedByCode;
    private OffsetDateTime claimedAt;
    private UUID resolvedById;
    private String resolvedByName;
    private String resolvedByCode;
    private OffsetDateTime resolvedAt;
    private IncidentOutcome outcome;
    private IncidentResolutionCategory resolutionCategory;
    private String resolutionNotes;
    private String evidenceImageUrl;
    private String radioChannel;
    // V90 (BR-SEV-01): null với sự cố tạo trước V90; client dùng bảng cũ theo eventType khi null
    private IncidentSeverity severity;
    // V93 (K6): STEP1 = đang mời một nhóm bảo vệ, chỉ người được mời nhận được; BROADCAST = như trước PR-2
    private IncidentDispatchStage dispatchStage;
    private Integer repeatCount;
    private String verificationStatus;
    // V172 (G4 P1): version AI Profile lúc phát hiện (null: sự cố cũ / edge chưa gửi)
    private Integer aiProfileVersion;
    private String subjectUserCode;
    private String subjectFullName;
    private OffsetDateTime frameCapturedAt;
    private OffsetDateTime mqttPublishedAt;
    private OffsetDateTime mqttReceivedAt;
    private OffsetDateTime wsPushedAt;
    // G2: xác minh tại chỗ (sự cố vật thể hoặc động vật xâm nhập). Ảnh xác nhận thủ công không trả link
    private boolean requiresOnSite;
    private OffsetDateTime onSiteAt;
    private String onSiteByName;
    private OnSiteMethod onSiteMethod;
    private OnSiteManualReason onSiteManualReason;
    // G2: object key ảnh xác nhận thủ công trong bucket bằng chứng (không phải link); xem qua /api/media/security-evidence/{key}
    private String onSiteManualImageKey;
    private OnSiteCrosscheck onSiteCrosscheck;
    private FalseAlarmReason falseAlarmReason;
    // V194: đánh dấu sự cố tạm đã bị AI tự đóng/gộp (mặc định ẩn ở tra cứu/báo cáo)
    private boolean aiSuperseded;
    private UUID mergedIntoIncidentId;
    // G2 (E3): sự kiện camera gắn vào sự cố (incident_related_events), cũ trước; rỗng với sự cố không phải vật thể
    private java.util.List<IncidentRelatedEventResponse> relatedEvents;
}
