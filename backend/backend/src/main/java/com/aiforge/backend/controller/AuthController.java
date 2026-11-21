package com.aiforge.backend.controller;

import com.aiforge.backend.auth.AuthService;
import com.aiforge.backend.dto.LoginRequest;
import com.aiforge.backend.dto.LoginResponse;
import jakarta.validation.Valid;
import org.springframework.web.bind.annotation.*;
import com.aiforge.backend.dto.RefreshTokenRequest;
import com.aiforge.backend.dto.RefreshTokenResponse;
import org.springframework.security.core.Authentication;
import com.aiforge.backend.dto.RegisterRequest;
import com.aiforge.backend.dto.UserResponse;
@RestController
@RequestMapping("/api/v1/auth")
public class AuthController {

    private final AuthService authService;

    public AuthController(AuthService authService) {
        this.authService = authService;
    }

    @PostMapping("/register")
    public UserResponse register(
            @Valid @RequestBody RegisterRequest request
    ) {

        return authService.register(request);
    }

    @PostMapping("/login")
    public LoginResponse login(
            @Valid @RequestBody LoginRequest request) {

        return authService.login(request);

    }

    @PostMapping("/refresh")
    public RefreshTokenResponse refreshToken(
            @RequestBody RefreshTokenRequest request) {

        return authService.refreshToken(request);

    }


    @PostMapping("/logout")
    public String logout(Authentication authentication) {

        String email = authentication.getName();

        return authService.logout(email);
    }
}