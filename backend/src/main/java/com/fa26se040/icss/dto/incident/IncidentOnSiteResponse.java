package com.fa26se040.icss.dto.incident;

import com.fa26se040.icss.enums.OnSiteCrosscheck;
import com.fa26se040.icss.enums.OnSiteManualReason;
import com.fa26se040.icss.enums.OnSiteMethod;

import java.time.OffsetDateTime;
import java.util.UUID;

/**
 * G2: kết quả POST /api/incidents/{id}/on-site. onSiteManualImageKey là object key trong bucket bằng chứng (như
 * relatedEvents[].snapshotKey), không phải link: ảnh chỉ xem qua GET /api/media/security-evidence/{key} (có xác thực).
 * onSiteCrosscheck null = đối chiếu chưa xong (chờ hết cửa sổ ONSITE_CROSSCHECK_SECONDS sau lúc xác nhận).
 */
public record IncidentOnSiteResponse(
        UUID incidentId,
        OffsetDateTime onSiteAt,
        OnSiteMethod onSiteMethod,
        OnSiteManualReason onSiteManualReason,
        String onSiteManualImageKey,
        OnSiteCrosscheck onSiteCrosscheck,
        boolean imageStored
) {}
