package com.fa26se040.icss.controller;

import com.fa26se040.icss.exception.GlobalExceptionHandler;
import com.fa26se040.icss.service.GuardTeamDispatchService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.util.List;
import java.util.UUID;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * POST /api/guard-teams/dispatches: reason dài hơn cột guard_team_dispatches.reason VARCHAR(255) (V44) bị chặn ở DTO
 * (400 VALIDATION_ERROR), không xuống DB rồi bị báo nhầm 409 "trùng lặp".
 */
@ExtendWith(MockitoExtension.class)
class GuardTeamDispatchReasonValidationTest {

    @Mock private GuardTeamDispatchService dispatchService;
    @InjectMocks private GuardTeamDispatchController controller;

    private MockMvc mockMvc;

    @BeforeEach
    void setUp() {
        mockMvc = MockMvcBuilders.standaloneSetup(controller)
                .setControllerAdvice(new GlobalExceptionHandler())
                .build();
    }

    private static String body(String reason) {
        return """
                {"guardIds":["%s"],"toTeamId":"%s","startDate":"2026-12-20","endDate":"2026-12-21","reason":"%s"}
                """.formatted(UUID.randomUUID(), UUID.randomUUID(), reason);
    }

    @Test
    @DisplayName("reason 300 ký tự -> 400 VALIDATION_ERROR, data.reason = 'Lý do tối đa 255 ký tự', không gọi service")
    void reasonTooLongIsRejectedByValidation() throws Exception {
        mockMvc.perform(post("/api/guard-teams/dispatches")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body("a".repeat(300))))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.errorCode").value("VALIDATION_ERROR"))
                .andExpect(jsonPath("$.data.reason").value("Lý do tối đa 255 ký tự"));

        verify(dispatchService, never()).createDispatches(any(), any());
    }

    @Test
    @DisplayName("reason đúng 255 ký tự -> qua validation (201)")
    void reasonAtLimitPasses() throws Exception {
        when(dispatchService.createDispatches(any(), any())).thenReturn(List.of());

        mockMvc.perform(post("/api/guard-teams/dispatches")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body("a".repeat(255))))
                .andExpect(status().isCreated());
    }
}
