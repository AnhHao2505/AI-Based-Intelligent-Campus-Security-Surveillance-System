package com.fa26se040.icss.dto.aiprofile;

import java.math.BigDecimal;

/** Giá trị một tham số của version kèm khoảng hợp lệ (ai_profile_param_specs). */
public record AiProfileParamResponse(
        String key,
        Object value,
        String dataType,
        BigDecimal minValue,
        BigDecimal maxValue,
        String unit,
        String groupCode,
        Integer displayOrder,
        String label,
        String tooltip,
        boolean editable
) {}
