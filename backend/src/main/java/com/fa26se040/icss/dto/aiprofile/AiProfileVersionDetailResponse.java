package com.fa26se040.icss.dto.aiprofile;

import java.util.List;

/** Chi tiết version kèm khác biệt với version liền trước (previousVersionNo null = version đầu tiên). */
public record AiProfileVersionDetailResponse(
        AiProfileVersionResponse version,
        Integer previousVersionNo,
        List<AiProfileParamChange> diff
) {}
