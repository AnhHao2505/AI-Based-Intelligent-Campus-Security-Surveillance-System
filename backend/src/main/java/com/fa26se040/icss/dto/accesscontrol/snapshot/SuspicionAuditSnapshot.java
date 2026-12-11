package com.fa26se040.icss.dto.accesscontrol.snapshot;

import com.fa26se040.icss.entity.SurveillanceSuspicion;
import com.fa26se040.icss.enums.SuspicionStatus;
import com.fa26se040.icss.enums.SuspicionTrigger;

import java.util.UUID;

/** V180: ảnh chụp một nghi ngờ cho nhật ký kiểm toán (SURVEILLANCE_SUSPICION / ESCALATE, DISMISS). */
public record SuspicionAuditSnapshot(
        String cameraCode,
        SuspicionTrigger trigger,
        SuspicionStatus status,
        UUID incidentId,
        String dismissReason
) implements AuditSnapshot {

    public static SuspicionAuditSnapshot from(SurveillanceSuspicion s) {
        return new SuspicionAuditSnapshot(s.getCamera().getCameraCode(), s.getTrigger(), s.getStatus(),
                s.getIncidentId(), s.getDismissReason());
    }
}
