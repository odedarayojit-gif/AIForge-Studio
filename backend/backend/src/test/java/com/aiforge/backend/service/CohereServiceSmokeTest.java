package com.aiforge.backend.service;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;

@SpringBootTest
@EnabledIfEnvironmentVariable(
        named = "COHERE_API_KEY",
        matches = ".+"
)
class CohereServiceSmokeTest {

    @Autowired
    private CohereService cohereService;

    @Test
    void shouldGenerateRealCohereResponse() {

        String response =
                cohereService.generateResponse(
                        "Reply with exactly: COHERE_OK"
                );

        assertNotNull(response);

        assertFalse(
                response.isBlank()
        );

        System.out.println(
                "===================================="
        );

        System.out.println(
                "COHERE LIVE RESPONSE = "
                        + response
        );

        System.out.println(
                "===================================="
        );
    }
}