package com.aiforge.backend.controller;

import com.aiforge.backend.service.XKiroService;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.security.test.context.support.WithMockUser;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * HTTP-level security tests verifying /api/test/xkiro is restricted to ADMIN callers.
 */
@SpringBootTest
@AutoConfigureMockMvc
class XKiroTestControllerSecurityTest {

    @Autowired
    private MockMvc mockMvc;

    @MockitoBean
    private XKiroService xKiroService;

    @Test
    @DisplayName("GET /api/test/xkiro: Unauthenticated request is rejected with 401")
    void testXKiro_unauthenticated_rejectedWith401() throws Exception {
        mockMvc.perform(get("/api/test/xkiro"))
                .andExpect(status().isUnauthorized());

        verify(xKiroService, never()).generateResponse(anyString());
    }

    @Test
    @WithMockUser(username = "user@example.com", roles = "USER")
    @DisplayName("GET /api/test/xkiro: Authenticated USER request is rejected with 403")
    void testXKiro_user_rejectedWith403() throws Exception {
        mockMvc.perform(get("/api/test/xkiro"))
                .andExpect(status().isForbidden());

        verify(xKiroService, never()).generateResponse(anyString());
    }

    @Test
    @WithMockUser(username = "admin@example.com", roles = "ADMIN")
    @DisplayName("GET /api/test/xkiro: Authenticated ADMIN request succeeds with 200")
    void testXKiro_admin_succeedsWith200() throws Exception {
        when(xKiroService.generateResponse(anyString())).thenReturn("VERIFICATION_OK");

        mockMvc.perform(get("/api/test/xkiro"))
                .andExpect(status().isOk())
                .andExpect(content().string("VERIFICATION_OK"));

        verify(xKiroService, times(1)).generateResponse(anyString());
    }
}
