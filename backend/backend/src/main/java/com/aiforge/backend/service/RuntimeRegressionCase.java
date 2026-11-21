package com.aiforge.backend.service;

import java.util.LinkedHashMap;
import java.util.Map;

public class RuntimeRegressionCase {

    private final String httpMethod;

    private final String endpoint;

    private final String resourceId;

    private final int expectedStatus;

    private final Map<String, String> expectedFields;

    private final String setupHttpMethod;

    private final String setupEndpoint;

    private final String setupRequestBody;

    private final String mutationHttpMethod;

    private final String mutationEndpoint;

    private final String mutationRequestBody;

    private final String cleanupHttpMethod;

    private final String cleanupEndpoint;


    public RuntimeRegressionCase(
            String httpMethod,
            String endpoint,
            String resourceId,
            int expectedStatus,
            Map<String, String> expectedFields
    ) {

        this(
                httpMethod,
                endpoint,
                resourceId,
                expectedStatus,
                expectedFields,
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                null
        );
    }


    public RuntimeRegressionCase(
            String httpMethod,
            String endpoint,
            String resourceId,
            int expectedStatus,
            Map<String, String> expectedFields,
            String setupHttpMethod,
            String setupEndpoint,
            String setupRequestBody,
            String cleanupHttpMethod,
            String cleanupEndpoint
    ) {

        this(
                httpMethod,
                endpoint,
                resourceId,
                expectedStatus,
                expectedFields,
                setupHttpMethod,
                setupEndpoint,
                setupRequestBody,
                null,
                null,
                null,
                cleanupHttpMethod,
                cleanupEndpoint
        );
    }


    public RuntimeRegressionCase(
            String httpMethod,
            String endpoint,
            String resourceId,
            int expectedStatus,
            Map<String, String> expectedFields,
            String setupHttpMethod,
            String setupEndpoint,
            String setupRequestBody,
            String mutationHttpMethod,
            String mutationEndpoint,
            String mutationRequestBody,
            String cleanupHttpMethod,
            String cleanupEndpoint
    ) {

        this.httpMethod =
                httpMethod;

        this.endpoint =
                endpoint;

        this.resourceId =
                resourceId;

        this.expectedStatus =
                expectedStatus;

        this.expectedFields =
                expectedFields == null
                        ? new LinkedHashMap<>()
                        : new LinkedHashMap<>(
                        expectedFields
                );

        this.setupHttpMethod =
                setupHttpMethod;

        this.setupEndpoint =
                setupEndpoint;

        this.setupRequestBody =
                setupRequestBody;

        this.mutationHttpMethod =
                mutationHttpMethod;

        this.mutationEndpoint =
                mutationEndpoint;

        this.mutationRequestBody =
                mutationRequestBody;

        this.cleanupHttpMethod =
                cleanupHttpMethod;

        this.cleanupEndpoint =
                cleanupEndpoint;
    }


    public String getHttpMethod() {
        return httpMethod;
    }


    public String getEndpoint() {
        return endpoint;
    }


    public String getResourceId() {
        return resourceId;
    }


    public int getExpectedStatus() {
        return expectedStatus;
    }


    public Map<String, String> getExpectedFields() {
        return expectedFields;
    }


    public String getSetupHttpMethod() {
        return setupHttpMethod;
    }


    public String getSetupEndpoint() {
        return setupEndpoint;
    }


    public String getSetupRequestBody() {
        return setupRequestBody;
    }


    public String getMutationHttpMethod() {
        return mutationHttpMethod;
    }


    public String getMutationEndpoint() {
        return mutationEndpoint;
    }


    public String getMutationRequestBody() {
        return mutationRequestBody;
    }


    public String getCleanupHttpMethod() {
        return cleanupHttpMethod;
    }


    public String getCleanupEndpoint() {
        return cleanupEndpoint;
    }
}