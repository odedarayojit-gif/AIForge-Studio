package com.aiforge.backend.controller;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.security.test.context.support.WithMockUser;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;
import com.aiforge.backend.auth.AuthService;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import com.aiforge.backend.exception.UserNotFoundException;

import static org.mockito.Mockito.when;
import com.aiforge.backend.dto.LoginRequest;
import org.springframework.security.authentication.BadCredentialsException;

import static org.mockito.ArgumentMatchers.any;
import com.aiforge.backend.dto.LoginResponse;

import static org.mockito.Mockito.when;

@SpringBootTest
@AutoConfigureMockMvc
class UserControllerSecurityTest {

    @Autowired
    private MockMvc mockMvc;

    @MockitoBean
    private AuthService authService;

    @Test
    void contextLoads() {
    }

    @Test
    @WithMockUser(
            username = "user@example.com",
            roles = "USER"
    )
    void shouldRejectNormalUserFromGettingAllUsers() throws Exception {

        mockMvc.perform(
                        get("/api/v1/users")
                )
                .andExpect(
                        status().isForbidden()
                );
    }

    @Test
    @WithMockUser(
            username = "admin@example.com",
            roles = "ADMIN"
    )
    void shouldAllowAdminToGetAllUsers() throws Exception {

        mockMvc.perform(
                        get("/api/v1/users")
                )
                .andExpect(
                        status().isOk()
                );
    }

    @Test
    void shouldRejectLogoutWhenUserIsNotAuthenticated() throws Exception {

        mockMvc.perform(
                        org.springframework.test.web.servlet.request.MockMvcRequestBuilders
                                .post("/api/v1/auth/logout")
                )
                .andExpect(
                        status().isUnauthorized()
                );
    }

    @Test
    @WithMockUser(
            username = "user@example.com",
            roles = "USER"
    )
    void shouldAllowAuthenticatedUserToLogout() throws Exception {

        mockMvc.perform(
                        org.springframework.test.web.servlet.request.MockMvcRequestBuilders
                                .post("/api/v1/auth/logout")
                )
                .andExpect(
                        status().isOk()
                );
    }

    @Test
    @WithMockUser(
            username = "missing@example.com",
            roles = "USER"
    )
    void shouldReturnNotFoundWhenLogoutUserDoesNotExist() throws Exception {

        when(
                authService.logout(
                        "missing@example.com"
                )
        ).thenThrow(
                new UserNotFoundException(
                        "User not found"
                )
        );


        mockMvc.perform(
                        org.springframework.test.web.servlet.request.MockMvcRequestBuilders
                                .post("/api/v1/auth/logout")
                )
                .andExpect(
                        status().isNotFound()
                );
    }

    @Test
    void shouldReturnUnauthorizedForInvalidLogin() throws Exception {

        when(
                authService.login(
                        any(LoginRequest.class)
                )
        ).thenThrow(
                new BadCredentialsException(
                        "Invalid email or password"
                )
        );


        mockMvc.perform(
                        org.springframework.test.web.servlet.request.MockMvcRequestBuilders
                                .post("/api/v1/auth/login")
                                .contentType("application/json")
                                .content("""
                            {
                              "email": "wrong@example.com",
                              "password": "WrongPassword123"
                            }
                            """)
                )
                .andExpect(
                        status().isUnauthorized()
                );
    }

    @Test
    void shouldAllowSuccessfulLogin() throws Exception {

        when(
                authService.login(
                        any(LoginRequest.class)
                )
        ).thenReturn(
                new LoginResponse(
                        "Login Successful",
                        "access-token",
                        "refresh-token"
                )
        );


        mockMvc.perform(
                        org.springframework.test.web.servlet.request.MockMvcRequestBuilders
                                .post("/api/v1/auth/login")
                                .contentType("application/json")
                                .content("""
                            {
                              "email": "user@example.com",
                              "password": "Password123"
                            }
                            """)
                )
                .andExpect(
                        status().isOk()
                );
    }

}