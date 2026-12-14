package com.fa26se040.icss.service;

import com.fa26se040.icss.config.TechnicalDefaults;
import org.mockito.Mockito;
import org.springframework.test.util.ReflectionTestUtils;

/**
 * ReasonValidator dùng giới hạn mặc định trong TechnicalDefaults (REASON_MIN_LENGTH / REASON_MAX_LENGTH),
 * cho test Mockito dựng service bằng {@code @InjectMocks}: khai báo {@code @Spy ReasonValidator reasonValidator = withDefaults()}.
 */
public final class ReasonValidatorTestSupport {

    private ReasonValidatorTestSupport() {
    }

    public static ReasonValidator withDefaults() {
        ReasonValidator validator = new ReasonValidator(Mockito.mock(SystemConfigService.class));
        ReflectionTestUtils.setField(validator, "reasonMinLength", TechnicalDefaults.REASON_MIN_LENGTH);
        ReflectionTestUtils.setField(validator, "reasonMaxLength", TechnicalDefaults.REASON_MAX_LENGTH);
        return validator;
    }
}
