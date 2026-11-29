package com.fa26se040.icss.controller;

import com.fa26se040.icss.dto.incident.IncidentDetailResponse;
import com.fa26se040.icss.dto.incident.IncidentResolveRequest;
import com.fa26se040.icss.enums.IncidentOutcome;
import com.fa26se040.icss.enums.IncidentResolutionCategory;
import com.fa26se040.icss.enums.IncidentStatus;
import com.fa26se040.icss.exception.GlobalExceptionHandler;
import com.fa26se040.icss.service.SecurityIncidentService;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.http.MediaType;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.util.List;
import java.util.UUID;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@ExtendWith(MockitoExtension.class)
class SecurityIncidentControllerTest {

    @Mock
    private SecurityIncidentService securityIncidentService;

    @InjectMocks
    private SecurityIncidentController securityIncidentController;

    private MockMvc mockMvc;
    private ObjectMapper objectMapper;
    private Authentication mockGuardAuth;

    @BeforeEach
    void setUp() {
        mockMvc = MockMvcBuilders.standaloneSetup(securityIncidentController)
                .setControllerAdvice(new GlobalExceptionHandler())
                .build();
        objectMapper = new ObjectMapper();
        mockGuardAuth = new UsernamePasswordAuthenticationToken("guard@fpt.edu.vn", "password");
    }

    @Test
    @DisplayName("POST /api/incidents/{id}/claim - 409 Conflict khi sự cố đã có người tiếp nhận")
    void claimIncident_ConflictAlreadyClaimed() throws Exception {
        UUID incidentId = UUID.randomUUID();
        when(securityIncidentService.claimIncident(eq(incidentId), eq("guard@fpt.edu.vn")))
                .thenThrow(new IllegalStateException("Sự việc vừa được tiếp nhận bởi Bảo vệ Nguyễn Văn A"));

        mockMvc.perform(post("/api/incidents/" + incidentId + "/claim")
                        .principal(mockGuardAuth))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.message").value("Sự việc vừa được tiếp nhận bởi Bảo vệ Nguyễn Văn A"));
    }

    @org.junit.jupiter.params.ParameterizedTest(name = "{0} -> 403")
    @org.junit.jupiter.params.provider.ValueSource(strings = {
            "INCIDENT_CLAIM_NOT_ON_SHIFT", "INCIDENT_CLAIM_SUBJECT_CONFLICT", "INCIDENT_CLAIM_LIMIT_REACHED"})
    @DisplayName("POST /api/incidents/{id}/claim - G3–G5: 403 kèm errorCode và message của service")
    void claimIncident_notAllowed_forbiddenWithErrorCode(String errorCode) throws Exception {
        UUID incidentId = UUID.randomUUID();
        when(securityIncidentService.claimIncident(eq(incidentId), eq("guard@fpt.edu.vn")))
                .thenThrow(new com.fa26se040.icss.exception.IncidentClaimNotAllowedException(errorCode, "Không đủ điều kiện nhận"));

        mockMvc.perform(post("/api/incidents/" + incidentId + "/claim")
                        .principal(mockGuardAuth))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.errorCode").value(errorCode))
                .andExpect(jsonPath("$.message").value("Không đủ điều kiện nhận"));
    }

    @Test
    @DisplayName("POST /api/incidents/{id}/claim - 403 INCIDENT_NOT_OFFERED giữ nguyên")
    void claimIncident_notOffered_unchanged() throws Exception {
        UUID incidentId = UUID.randomUUID();
        when(securityIncidentService.claimIncident(eq(incidentId), eq("guard@fpt.edu.vn")))
                .thenThrow(new com.fa26se040.icss.exception.IncidentNotOfferedException("Sự cố đang được mời bảo vệ khác xử lý"));

        mockMvc.perform(post("/api/incidents/" + incidentId + "/claim")
                        .principal(mockGuardAuth))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.errorCode").value("INCIDENT_NOT_OFFERED"));
    }

    @Test
    @DisplayName("POST /api/incidents/{id}/resolve - 409 Conflict khi sự cố đã được xử lý trước đó")
    void resolveIncident_ConflictAlreadyResolved() throws Exception {
        UUID incidentId = UUID.randomUUID();
        IncidentResolveRequest req = IncidentResolveRequest.builder()
                .outcome(IncidentOutcome.VERIFIED)
                .resolutionCategory(IncidentResolutionCategory.REMINDED_DISPERSED)
                .resolutionNotes("Đã xử lý")
                .build();

        when(securityIncidentService.resolveIncident(eq(incidentId), any(), eq("guard@fpt.edu.vn")))
                .thenThrow(new IllegalStateException("Sự cố này đã được xử lý"));

        mockMvc.perform(post("/api/incidents/" + incidentId + "/resolve")
                        .principal(mockGuardAuth)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(req)))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.message").value("Sự cố này đã được xử lý"));
    }

    @Test
    @DisplayName("GET /api/incidents/active mặc định (web) trả toàn bộ, assignedShiftOnly=true (mobile) lọc theo ca")
    void getActiveIncidents_webVsMobileShiftFilter() throws Exception {
        IncidentDetailResponse res = IncidentDetailResponse.builder()
                .id(UUID.randomUUID())
                .cameraCode("CAM-001")
                .eventType("UNKNOWN_PERSON")
                .status(IncidentStatus.NEW)
                .build();

        when(securityIncidentService.getActiveIncidents(null)).thenReturn(List.of(res));
        when(securityIncidentService.getActiveIncidents(null, true, "guard@fpt.edu.vn")).thenReturn(List.of());

        mockMvc.perform(get("/api/incidents/active").principal(mockGuardAuth))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.length()").value(1));
        verify(securityIncidentService).getActiveIncidents(null);

        mockMvc.perform(get("/api/incidents/active")
                        .param("assignedShiftOnly", "true")
                        .principal(mockGuardAuth))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.length()").value(0));
        verify(securityIncidentService).getActiveIncidents(null, true, "guard@fpt.edu.vn");
    }

    @Test
    @DisplayName("GET /api/incidents mặc định (web) trả toàn bộ, assignedShiftOnly=true (mobile) lọc theo ca")
    void getIncidents_webVsMobileShiftFilter() throws Exception {
        when(securityIncidentService.getIncidents(null, null)).thenReturn(List.of());
        when(securityIncidentService.getIncidents(null, null, true, "guard@fpt.edu.vn")).thenReturn(List.of());

        mockMvc.perform(get("/api/incidents").principal(mockGuardAuth))
                .andExpect(status().isOk());
        verify(securityIncidentService).getIncidents(null, null);

        mockMvc.perform(get("/api/incidents")
                        .param("assignedShiftOnly", "true")
                        .principal(mockGuardAuth))
                .andExpect(status().isOk());
        verify(securityIncidentService).getIncidents(null, null, true, "guard@fpt.edu.vn");
    }
}
