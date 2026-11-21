package com.aiforge.backend.service;

import org.springframework.stereotype.Service;

import com.aiforge.backend.dto.HealthResponse;

@Service
public class HealthService {

    public HealthResponse getHealth() {

        return new HealthResponse(
                "UP",
                "AIForge Studio",
                "1.0.0",
                "Yojit",
                "Spring Boot 4"
        );
    }
}