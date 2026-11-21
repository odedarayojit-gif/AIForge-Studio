package com.aiforge.backend.service;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.lang.reflect.Method;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;

class RuntimeEndpointVerificationServiceTest {

    private RuntimeEndpointVerificationService service;
    private JsonMapper jsonMapper;

    @BeforeEach
    void setUp() {

        jsonMapper =
                JsonMapper.builder()
                        .build();

        service =
                new RuntimeEndpointVerificationService(
                        mock(org.springframework.web.reactive.function.client.WebClient.class),
                        jsonMapper,
                        mock(RuntimeEndpointDiscoveryService.class)
                );
    }

    @Test
    void shouldPassQueryParameterValidationWhenResponseMatches() throws Exception {

        JsonNode response =
                jsonMapper.readTree(
                        """
                        {
                            "status": "active"
                        }
                        """
                );

        String error =
                invokeValidateQueryParameters(
                        "/resources?status=active",
                        response
                );

        assertNull(error);
    }

    @Test
    void shouldFailQueryParameterValidationWhenResponseDoesNotMatch() throws Exception {

        JsonNode response =
                jsonMapper.readTree(
                        """
                        {
                            "status": "inactive"
                        }
                        """
                );

        String error =
                invokeValidateQueryParameters(
                        "/resources?status=active",
                        response
                );

        assertNotNull(error);

        assertTrue(
                error.contains(
                        "Query parameter verification failed"
                )
        );

        assertTrue(
                error.contains(
                        "status"
                )
        );

        assertTrue(
                error.contains(
                        "active"
                )
        );

        assertTrue(
                error.contains(
                        "inactive"
                )
        );
    }

    private String invokeValidateQueryParameters(
            String endpoint,
            JsonNode response
    ) throws Exception {

        Method method =
                RuntimeEndpointVerificationService.class
                        .getDeclaredMethod(
                                "validateQueryParameters",
                                String.class,
                                JsonNode.class
                        );

        method.setAccessible(true);

        return (String)
                method.invoke(
                        service,
                        endpoint,
                        response
                );
    }
}