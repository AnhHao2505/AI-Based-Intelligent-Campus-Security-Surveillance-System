package com.fa26se040.icss.service;

import com.fa26se040.icss.config.TechnicalDefaults;
import com.fa26se040.icss.entity.User;
import com.fa26se040.icss.guest.GuestTestSupport;
import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.util.AopTestUtils;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.MvcResult;

import java.time.OffsetDateTime;
import java.time.temporal.ChronoUnit;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

/**
 * Việc 7 + V191: mục đích đơn truy cập kiểm theo ReasonValidator (@Value / TechnicalDefaults) qua HTTP thật (@Valid trên controller).
 */
class AccessRequestPurposeLengthIntegrationTest extends GuestTestSupport {

    @Autowired private ReasonValidator reasonValidator;

    @BeforeEach
    @AfterEach
    void resetReasonLimits() {
        Object target = AopTestUtils.getUltimateTargetObject(reasonValidator);
        ReflectionTestUtils.setField(target, "reasonMaxLength", TechnicalDefaults.REASON_MAX_LENGTH);
        ReflectionTestUtils.setField(target, "reasonMinLength", TechnicalDefaults.REASON_MIN_LENGTH);
    }

    private Map<String, Object> body(String purpose, boolean group) {
        OffsetDateTime start = OffsetDateTime.now().plusDays(2).truncatedTo(ChronoUnit.HOURS);
        Map<String, Object> b = new HashMap<>();
        b.put("areaId", internalArea.getId());
        b.put("startTime", start.toString());
        b.put("endTime", start.plusHours(2).toString());
        b.put("purpose", purpose);
        if (group) {
            b.put("memberUserCodes", List.of(otherHost.getUserCode()));
        }
        return b;
    }

    private MvcResult create(User actor, String purpose, boolean group) throws Exception {
        return send(post(group ? "/api/access-requests/group" : "/api/access-requests/individual"), actor,
                body(purpose, group)).andReturn();
    }

    /**
     * Lỗi validate của trường purpose (null nếu trường này không lỗi). Chỉ đọc khi response là lỗi validate: tạo đơn
     * thành công thì data.purpose là chính mục đích của đơn, không phải câu báo lỗi.
     */
    private String purposeError(MvcResult r) throws Exception {
        if (!"VALIDATION_ERROR".equals(errorCode(r))) {
            return null;
        }
        JsonNode node = json(r).path("data").path("purpose");
        return node.isMissingNode() || node.isNull() ? null : node.asText();
    }

    @Test
    @DisplayName("PLI-01: đơn cá nhân và nhóm — mục đích 9 ký tự và 501 ký tự -> 400, câu báo theo cấu hình 10 / 500")
    void tooShortAndTooLong_rejected() throws Exception {
        for (boolean group : List.of(false, true)) {
            for (String purpose : List.of("a".repeat(9), "a".repeat(501))) {
                MvcResult r = create(hostL2, purpose, group);
                assertEquals(400, status(r), r.getResponse().getContentAsString());
                assertEquals("Mục đích phải có từ 10 đến 500 ký tự", purposeError(r), "group=" + group);
            }
        }
    }

    @Test
    @DisplayName("PLI-02 + V191: đổi reasonMaxLength 500 -> 50 -> mục đích 60 ký tự bị 400 ngay (cá nhân và nhóm)")
    void maxLengthChange_appliesImmediately() throws Exception {
        String purpose60 = "Mục đích sáu mươi ký tự ".repeat(3).substring(0, 60);
        assertEquals(60, purpose60.length());
        for (boolean group : List.of(false, true)) {
            assertEquals(null, purposeError(create(hostL2, purpose60, group)), "trước khi đổi cấu hình, group=" + group);
        }

        ReflectionTestUtils.setField(reasonValidator, "reasonMaxLength", 50);

        for (boolean group : List.of(false, true)) {
            MvcResult r = create(hostL2, purpose60, group);
            assertEquals(400, status(r), r.getResponse().getContentAsString());
            assertEquals("Mục đích phải có từ 10 đến 50 ký tự", purposeError(r), "group=" + group);
        }
        assertFalse(purposeError(create(hostL2, "m".repeat(50), false)) != null, "50 ký tự vẫn hợp lệ");
    }
}
