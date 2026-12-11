package com.fa26se040.icss.dto.incident;

import com.fa26se040.icss.enums.OnSiteCrosscheck;
import com.fa26se040.icss.enums.OnSiteManualReason;
import com.fa26se040.icss.enums.OnSiteMethod;

import java.time.OffsetDateTime;
import java.util.UUID;

/**
 * G2: kết quả POST /api/incidents/{id}/on-site. Không trả link ảnh (ảnh nằm trong bucket bằng chứng, xem qua luồng media
 * có kiểm quyền). onSiteCrosscheck null = đối chiếu chưa xong (chờ hết cửa sổ ONSITE_CROSSCHECK_SECONDS sau lúc xác nhận).
 */
public record IncidentOnSiteResponse(
        UUID incidentId,
        OffsetDateTime onSiteAt,
        OnSiteMethod onSiteMethod,
        OnSiteManualReason onSiteManualReason,
        OnSiteCrosscheck onSiteCrosscheck,
        boolean imageStored
) {}
