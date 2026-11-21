package com.aiforge.backend.service;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.Duration;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import org.springframework.stereotype.Service;
import org.springframework.web.reactive.function.client.WebClient;
import org.springframework.http.MediaType;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

@Service
public class RuntimeRegressionTestService {

    private final WebClient webClient;

    private final JsonMapper jsonMapper;


    public RuntimeRegressionTestService(
            WebClient webClient,
            JsonMapper jsonMapper
    ) {

        this.webClient =
                webClient;

        this.jsonMapper =
                jsonMapper;
    }


    // =========================================================
// RUN REGRESSION CASE
// =========================================================

    public RegressionTestResult runRegressionCase(
            String projectPath,
            RuntimeRegressionCase regressionCase
    ) {

        Process process = null;
        String baseUrl = null;

        String runtimeResourceId =
                regressionCase == null
                        ? null
                        : regressionCase.getResourceId();

        try {

            if (regressionCase == null) {

                return RegressionTestResult.failed(
                        "Runtime regression case is null."
                );
            }


            String method =
                    regressionCase.getHttpMethod() == null
                            ? ""
                            : regressionCase
                            .getHttpMethod()
                            .trim()
                            .toUpperCase(
                                    Locale.ROOT
                            );


            if (
                    !"GET".equals(method)
            ) {

                return RegressionTestResult.failed(
                        "Runtime regression currently supports GET cases only.\n"
                                + "Requested method: "
                                + method
                );
            }


            String endpoint =
                    regressionCase.getEndpoint();


            if (
                    endpoint == null
                            || endpoint.isBlank()
            ) {

                return RegressionTestResult.failed(
                        "Runtime regression endpoint is empty."
                );
            }


            int expectedStatus =
                    regressionCase
                            .getExpectedStatus();


            int verificationPort =
                    findFreePort();


            baseUrl =
                    "http://localhost:"
                            + verificationPort;


            System.out.println(
                    "===================================="
            );

            System.out.println(
                    "RUNTIME REGRESSION TEST STARTED"
            );

            System.out.println(
                    "HTTP METHOD = "
                            + method
            );

            System.out.println(
                    "ENDPOINT = "
                            + endpoint
            );

            System.out.println(
                    "RESOURCE ID = "
                            + regressionCase
                            .getResourceId()
            );

            System.out.println(
                    "EXPECTED STATUS = "
                            + expectedStatus
            );

            System.out.println(
                    "EXPECTED FIELDS = "
                            + regressionCase
                            .getExpectedFields()
            );

            System.out.println(
                    "SETUP METHOD = "
                            + regressionCase
                            .getSetupHttpMethod()
            );

            System.out.println(
                    "SETUP ENDPOINT = "
                            + regressionCase
                            .getSetupEndpoint()
            );

            System.out.println(
                    "CLEANUP METHOD = "
                            + regressionCase
                            .getCleanupHttpMethod()
            );

            System.out.println(
                    "CLEANUP ENDPOINT = "
                            + regressionCase
                            .getCleanupEndpoint()
            );

            System.out.println(
                    "ISOLATED VERIFICATION PORT = "
                            + verificationPort
            );

            System.out.println(
                    "===================================="
            );


            process =
                    startProject(
                            projectPath,
                            verificationPort
                    );


            if (
                    serverStartupFailed(
                            process,
                            baseUrl
                    )
            ) {

                return RegressionTestResult.failed(
                        "Runtime regression server did not start on port "
                                + verificationPort
                );
            }


            // =====================================================
            // FRESH RESOURCE SETUP
            // =====================================================

            String setupMethod =
                    regressionCase.getSetupHttpMethod();

            String setupEndpoint =
                    regressionCase.getSetupEndpoint();

            String setupRequestBody =
                    regressionCase.getSetupRequestBody();


            if (
                    setupMethod != null
                            && !setupMethod.isBlank()
                            && setupEndpoint != null
                            && !setupEndpoint.isBlank()
            ) {

                System.out.println(
                        "===================================="
                );

                System.out.println(
                        "RUNTIME REGRESSION SETUP"
                );

                System.out.println(
                        "SETUP HTTP METHOD = "
                                + setupMethod
                );

                System.out.println(
                        "SETUP ENDPOINT = "
                                + setupEndpoint
                );

                System.out.println(
                        "SETUP REQUEST BODY = "
                                + setupRequestBody
                );

                System.out.println(
                        "===================================="
                );


                if (
                        !"GET".equalsIgnoreCase(
                                setupMethod
                        )
                                && (
                                setupRequestBody == null
                                        || setupRequestBody.isBlank()
                        )
                ) {

                    return RegressionTestResult.failed(
                            "Runtime regression setup requires a request body."
                    );
                }


                RuntimeHttpResult setupResult =
                        executeRegressionHttpRequest(
                                baseUrl,
                                setupMethod,
                                setupEndpoint,
                                setupRequestBody
                        );


                if (
                        setupResult == null
                ) {

                    return RegressionTestResult.failed(
                            "Runtime regression setup returned no HTTP result."
                    );
                }


                System.out.println(
                        "SETUP HTTP STATUS = "
                                + setupResult.getStatusCode()
                );

                System.out.println(
                        "SETUP RESPONSE = "
                                + setupResult.getBody()
                );


                if (
                        setupResult.getStatusCode() < 200
                                || setupResult.getStatusCode() >= 300
                ) {

                    return RegressionTestResult.failed(
                            "Runtime regression setup failed.\n"
                                    + "Endpoint: "
                                    + setupEndpoint
                                    + "\n"
                                    + "HTTP status: "
                                    + setupResult.getStatusCode()
                                    + "\n"
                                    + "Response body: "
                                    + setupResult.getBody()
                    );
                }





                JsonNode setupJson =
                        parseJsonObject(
                                setupResult.getBody()
                        );


                if (
                        setupJson == null
                ) {

                    return RegressionTestResult.failed(
                            "Runtime regression setup returned invalid JSON."
                    );
                }


                runtimeResourceId =
                        extractRegressionResourceId(
                                setupJson
                        );


                if (
                        runtimeResourceId == null
                                || runtimeResourceId.isBlank()
                ) {

                    return RegressionTestResult.failed(
                            "Runtime regression setup succeeded "
                                    + "but a resource ID could not be extracted.\n"
                                    + "Response: "
                                    + setupResult.getBody()
                    );
                }


                System.out.println(
                        "REGRESSION FRESH RESOURCE ID = "
                                + runtimeResourceId
                );
            }




            // =====================================================
            // MATERIALIZE TARGET ENDPOINT
            // =====================================================

            String targetEndpoint =
                    materializeRegressionPath(
                            endpoint,
                            runtimeResourceId
                    );


            if (
                    targetEndpoint == null
                            || targetEndpoint.isBlank()
                            || containsUnresolvedPathVariable(
                            targetEndpoint
                    )
            ) {

                return RegressionTestResult.failed(
                        "Runtime regression endpoint could not be safely materialized.\n"
                                + "Endpoint: "
                                + endpoint
                                + "\n"
                                + "Resource ID: "
                                + runtimeResourceId
                );
            }


            System.out.println(
                    "REGRESSION TARGET ENDPOINT = "
                            + targetEndpoint
            );


            if (
                    regressionCase.getMutationHttpMethod() != null
                            && !regressionCase.getMutationHttpMethod().isBlank()
            ) {

                String mutationEndpoint =
                        materializeRegressionPath(
                                regressionCase.getMutationEndpoint(),
                                runtimeResourceId
                        );

                if (
                        mutationEndpoint == null
                                || mutationEndpoint.isBlank()
                                || containsUnresolvedPathVariable(
                                mutationEndpoint
                        )
                ) {

                    return RegressionTestResult.failed(
                            "Regression mutation endpoint contains unresolved path variables: "
                                    + mutationEndpoint
                    );
                }

                System.out.println(
                        "REGRESSION MUTATION HTTP METHOD = "
                                + regressionCase.getMutationHttpMethod()
                );

                System.out.println(
                        "REGRESSION MUTATION ENDPOINT = "
                                + mutationEndpoint
                );

                System.out.println(
                        "REGRESSION MUTATION REQUEST BODY = "
                                + regressionCase.getMutationRequestBody()
                );

                RuntimeHttpResult mutationResult =
                        executeRegressionHttpRequest(
                                baseUrl,
                                regressionCase.getMutationHttpMethod(),
                                mutationEndpoint,
                                regressionCase.getMutationRequestBody()
                        );

                if (mutationResult == null) {

                    return RegressionTestResult.failed(
                            "Runtime regression mutation returned no HTTP result.\n"
                                    + "HTTP method: "
                                    + regressionCase.getMutationHttpMethod()
                                    + "\n"
                                    + "Endpoint: "
                                    + mutationEndpoint
                    );
                }

                System.out.println(
                        "REGRESSION MUTATION STATUS = "
                                + mutationResult.getStatusCode()
                );

                System.out.println(
                        "REGRESSION MUTATION RESPONSE = "
                                + mutationResult.getBody()
                );

                if (
                        mutationResult.getStatusCode() < 200
                                || mutationResult.getStatusCode() >= 300
                ) {

                    return RegressionTestResult.failed(
                            "Regression mutation request failed.\n"
                                    + "HTTP method: "
                                    + regressionCase.getMutationHttpMethod()
                                    + "\n"
                                    + "Endpoint: "
                                    + mutationEndpoint
                                    + "\n"
                                    + "HTTP status: "
                                    + mutationResult.getStatusCode()
                                    + "\n"
                                    + "Response: "
                                    + mutationResult.getBody()
                    );
                }

// =====================================================
// DELETE RESOURCE LIFECYCLE COMPLETED
// =====================================================

                if (
                        "DELETE".equalsIgnoreCase(
                                regressionCase.getMutationHttpMethod()
                        )
                ) {

                    runtimeResourceId = null;

                    System.out.println(
                            "RUNTIME REGRESSION RESOURCE DELETED BY MUTATION"
                    );
                }
            }

            // =====================================================
            // TARGET GET
            // =====================================================

            RuntimeHttpResult result =
                    getHttpResult(
                            baseUrl
                                    + targetEndpoint
                    );


            if (
                    result == null
            ) {

                return RegressionTestResult.failed(
                        "Regression GET returned no HTTP result."
                );
            }


            System.out.println(
                    "REGRESSION HTTP STATUS = "
                            + result.getStatusCode()
            );

            System.out.println(
                    "REGRESSION CONTENT TYPE = "
                            + result.getContentType()
            );

            System.out.println(
                    "REGRESSION RESPONSE = "
                            + result.getBody()
            );


            // =====================================================
            // STATUS VERIFICATION
            // =====================================================

            if (
                    result.getStatusCode()
                            != expectedStatus
            ) {

                return RegressionTestResult.failed(
                        "Runtime regression test failed.\n"
                                + "Endpoint: "
                                + targetEndpoint
                                + "\n"
                                + "Expected HTTP status: "
                                + expectedStatus
                                + "\n"
                                + "Actual HTTP status: "
                                + result.getStatusCode()
                                + "\n"
                                + "Response body: "
                                + result.getBody()
                );
            }

            // =====================================================
// STATUS-ONLY REGRESSION
// =====================================================

            if (
                    regressionCase.getExpectedFields() == null
                            || regressionCase.getExpectedFields().isEmpty()
            ) {

                if (
                        expectedStatus == 404
                                || expectedStatus == 204
                ) {

                    System.out.println(
                            "RUNTIME REGRESSION STATUS-ONLY VERIFICATION PASSED"
                    );

                    return RegressionTestResult.success(
                            "Runtime regression test passed.\n"
                                    + "Endpoint: "
                                    + targetEndpoint
                                    + "\n"
                                    + "HTTP status: "
                                    + expectedStatus
                                    + "\n"
                                    + "Status-only verification."
                    );
                }

                return RegressionTestResult.failed(
                        "Runtime regression expected fields are empty "
                                + "for a status requiring response-body verification.\n"
                                + "Endpoint: "
                                + targetEndpoint
                                + "\n"
                                + "Expected HTTP status: "
                                + expectedStatus
                );
            }


            // =====================================================
// RESPONSE JSON
// =====================================================
            JsonNode actualJson =
                    parseJsonNode(
                            result.getBody()
                    );

            if (actualJson == null) {
                return RegressionTestResult.failed(
                        "Runtime regression response is not valid JSON.\n"
                                + "Endpoint: "
                                + targetEndpoint
                );
            }

// =====================================================
// RESOLVE ACTUAL RESOURCE
// Supports both:
// 1. JSON object
// 2. JSON collection/array
// =====================================================
            JsonNode actualResource = actualJson;

            if (actualJson.isArray()) {

                if (runtimeResourceId == null
                        || runtimeResourceId.isBlank()) {

                    return RegressionTestResult.failed(
                            "Runtime regression returned a JSON array, "
                                    + "but no fresh resource ID is available.\n"
                                    + "Endpoint: "
                                    + targetEndpoint
                    );
                }

                actualResource = null;

                for (JsonNode item : actualJson) {

                    if (!item.isObject()) {
                        continue;
                    }

                    String itemId =
                            extractRegressionResourceId(
                                    item
                            );

                    if (runtimeResourceId.equals(itemId)) {
                        actualResource = item;
                        break;
                    }
                }

                if (actualResource == null) {
                    return RegressionTestResult.failed(
                            "Runtime regression collection response "
                                    + "did not contain the fresh resource.\n"
                                    + "Endpoint: "
                                    + targetEndpoint
                                    + "\n"
                                    + "Fresh resource ID: "
                                    + runtimeResourceId
                    );
                }

                System.out.println(
                        "REGRESSION COLLECTION SIZE = "
                                + actualJson.size()
                );

                System.out.println(
                        "REGRESSION MATCHED RESOURCE = "
                                + actualResource
                );
            }

            if (!actualResource.isObject()) {
                return RegressionTestResult.failed(
                        "Runtime regression response did not resolve "
                                + "to a JSON object.\n"
                                + "Endpoint: "
                                + targetEndpoint
                );
            }

// =====================================================
// FIELD VERIFICATION
// =====================================================
            int verifiedFields = 0;

            if (regressionCase.getExpectedFields() != null) {

                for (var entry :
                        regressionCase
                                .getExpectedFields()
                                .entrySet()) {

                    String field = entry.getKey();

                    if (field == null || field.isBlank()) {
                        continue;
                    }

                    String expectedText =
                            entry.getValue();

                    JsonNode expectedValue =
                            parseJsonValue(
                                    expectedText
                            );

                    // -------------------------------------------------
                    // Dynamic resource ID
                    // -------------------------------------------------
                    if (runtimeResourceId != null
                            && isIdentityField(field)) {

                        expectedValue =
                                parseRegressionScalarValue(
                                        runtimeResourceId
                                );
                    }

                    JsonNode actualValue =
                            actualResource.get(field);

                    System.out.println(
                            "REGRESSION FIELD = "
                                    + field
                                    + " | EXPECTED = "
                                    + (
                                    expectedValue == null
                                            ? "INVALID"
                                            : expectedValue.toString()
                            )
                                    + " | ACTUAL = "
                                    + (
                                    actualValue == null
                                            ? "MISSING"
                                            : actualValue.toString()
                            )
                    );

                    if (expectedValue == null) {
                        return RegressionTestResult.failed(
                                "Runtime regression expected value is invalid.\n"
                                        + "Field: "
                                        + field
                                        + "\n"
                                        + "Expected value: "
                                        + expectedText
                        );
                    }

                    if (actualValue == null
                            || !expectedValue.equals(
                            actualValue
                    )) {

                        return RegressionTestResult.failed(
                                "Runtime regression field mismatch.\n"
                                        + "Endpoint: "
                                        + targetEndpoint
                                        + "\n"
                                        + "Field: "
                                        + field
                                        + "\n"
                                        + "Expected: "
                                        + expectedValue
                                        + "\n"
                                        + "Actual: "
                                        + (
                                        actualValue == null
                                                ? "MISSING"
                                                : actualValue
                                )
                        );
                    }

                    verifiedFields++;
                }
            }


            if (
                    verifiedFields == 0
            ) {

                return RegressionTestResult.failed(
                        "Runtime regression test could not verify any fields.\n"
                                + "Endpoint: "
                                + targetEndpoint
                );
            }



            // =====================================================
            // SUCCESS
            // =====================================================

            System.out.println(
                    "===================================="
            );

            System.out.println(
                    "RUNTIME REGRESSION TEST PASSED"
            );

            System.out.println(
                    "ENDPOINT = "
                            + targetEndpoint
            );

            System.out.println(
                    "STATUS VERIFIED = "
                            + expectedStatus
            );

            System.out.println(
                    "FIELDS VERIFIED = "
                            + verifiedFields
            );

            System.out.println(
                    "===================================="
            );


            return RegressionTestResult.success(
                    "Runtime regression test passed.\n"
                            + "Endpoint: "
                            + targetEndpoint
                            + "\n"
                            + "HTTP status: "
                            + expectedStatus
                            + "\n"
                            + "Fields verified: "
                            + verifiedFields
            );


        } catch (Exception ex) {

            return RegressionTestResult.failed(
                    "Runtime regression test error: "
                            + ex.getMessage()
            );

        } finally {

            // =====================================================
            // FRESH RESOURCE CLEANUP
            // =====================================================

            if (
                    runtimeResourceId != null
                            && regressionCase != null
                            && regressionCase.getCleanupHttpMethod() != null
                            && !regressionCase.getCleanupHttpMethod().isBlank()
                            && regressionCase.getCleanupEndpoint() != null
                            && !regressionCase.getCleanupEndpoint().isBlank()
            ) {

                try {

                    String cleanupPath =
                            materializeRegressionPath(
                                    regressionCase
                                            .getCleanupEndpoint(),
                                    runtimeResourceId
                            );


                    if (
                            cleanupPath != null
                                    && !cleanupPath.isBlank()
                                    && !containsUnresolvedPathVariable(
                                    cleanupPath
                            )
                    ) {

                        RuntimeHttpResult cleanupResult =
                                executeRegressionHttpRequest(
                                        baseUrl,
                                        regressionCase
                                                .getCleanupHttpMethod(),
                                        cleanupPath,
                                        null
                                );


                        if (
                                cleanupResult != null
                        ) {

                            System.out.println(
                                    "RUNTIME REGRESSION CLEANUP STATUS = "
                                            + cleanupResult.getStatusCode()
                            );

                            System.out.println(
                                    "RUNTIME REGRESSION CLEANUP BODY = "
                                            + cleanupResult.getBody()
                            );
                        }

                    } else {

                        System.out.println(
                                "RUNTIME REGRESSION CLEANUP SKIPPED = unresolved path"
                        );
                    }

                } catch (Exception cleanupException) {

                    System.out.println(
                            "RUNTIME REGRESSION CLEANUP ERROR = "
                                    + cleanupException.getMessage()
                    );
                }
            }


            stopProcess(
                    process
            );
        }
    }

    // =========================================================
// JSON NODE
// Supports JSON object and JSON array
// =========================================================
    private JsonNode parseJsonNode(String body) {

        if (body == null || body.isBlank()) {
            return null;
        }

        try {
            return new tools.jackson.databind.ObjectMapper()
                    .readTree(body);

        } catch (Exception ex) {

            System.out.println(
                    "Runtime JSON parsing failed: "
                            + ex.getMessage()
            );

            return null;
        }
    }

    // =========================================================
    // JSON OBJECT
    // =========================================================

    private JsonNode parseJsonObject(
            String body
    ) {

        if (
                body == null
                        || body.isBlank()
        ) {

            return null;
        }


        try {

            JsonNode json =
                    jsonMapper.readTree(
                            body
                    );


            if (
                    json == null
                            || !json.isObject()
            ) {

                return null;
            }


            return json;

        } catch (Exception ex) {

            return null;
        }
    }

    // =========================================================
// IDENTITY FIELD DETECTION
// =========================================================

    private boolean isIdentityField(
            String field
    ) {

        if (
                field == null
                        || field.isBlank()
        ) {
            return false;
        }

        String normalized =
                field
                        .trim()
                        .toLowerCase(
                                Locale.ROOT
                        );

        return normalized.equals("id")
                || normalized.equals("_id")
                || normalized.equals("uuid")
                || normalized.equals("identifier")
                || normalized.endsWith("id")
                || normalized.endsWith("uuid");
    }

    // =========================================================
// GENERIC REGRESSION HTTP REQUEST
// =========================================================

    private RuntimeHttpResult executeRegressionHttpRequest(
            String baseUrl,
            String method,
            String endpoint,
            String requestBody
    ) {

        if (
                baseUrl == null
                        || endpoint == null
                        || method == null
        ) {
            return null;
        }


        String url =
                baseUrl + endpoint;


        String normalizedMethod =
                method
                        .trim()
                        .toUpperCase(
                                Locale.ROOT
                        );


        switch (normalizedMethod) {

            case "GET":

                return getHttpResult(
                        url
                );


            case "POST":

                return webClient
                        .post()
                        .uri(url)
                        .contentType(
                                MediaType.APPLICATION_JSON
                        )
                        .accept(
                                MediaType.APPLICATION_JSON
                        )
                        .bodyValue(
                                requestBody
                        )
                        .exchangeToMono(
                                response ->
                                        response
                                                .bodyToMono(
                                                        String.class
                                                )
                                                .defaultIfEmpty(
                                                        ""
                                                )
                                                .map(
                                                        body ->
                                                                new RuntimeHttpResult(
                                                                        response
                                                                                .statusCode()
                                                                                .value(),
                                                                        response
                                                                                .headers()
                                                                                .contentType()
                                                                                .map(
                                                                                        Object::toString
                                                                                )
                                                                                .orElse(
                                                                                        null
                                                                                ),
                                                                        body
                                                                )
                                                )
                        )
                        .block(
                                Duration.ofSeconds(
                                        10
                                )
                        );


            case "PUT":

                return webClient
                        .put()
                        .uri(url)
                        .contentType(
                                MediaType.APPLICATION_JSON
                        )
                        .accept(
                                MediaType.APPLICATION_JSON
                        )
                        .bodyValue(
                                requestBody
                        )
                        .exchangeToMono(
                                response ->
                                        response
                                                .bodyToMono(
                                                        String.class
                                                )
                                                .defaultIfEmpty(
                                                        ""
                                                )
                                                .map(
                                                        body ->
                                                                new RuntimeHttpResult(
                                                                        response
                                                                                .statusCode()
                                                                                .value(),
                                                                        response
                                                                                .headers()
                                                                                .contentType()
                                                                                .map(
                                                                                        Object::toString
                                                                                )
                                                                                .orElse(
                                                                                        null
                                                                                ),
                                                                        body
                                                                )
                                                )
                        )
                        .block(
                                Duration.ofSeconds(
                                        10
                                )
                        );


            case "PATCH":

                return webClient
                        .patch()
                        .uri(url)
                        .contentType(
                                MediaType.APPLICATION_JSON
                        )
                        .accept(
                                MediaType.APPLICATION_JSON
                        )
                        .bodyValue(
                                requestBody
                        )
                        .exchangeToMono(
                                response ->
                                        response
                                                .bodyToMono(
                                                        String.class
                                                )
                                                .defaultIfEmpty(
                                                        ""
                                                )
                                                .map(
                                                        body ->
                                                                new RuntimeHttpResult(
                                                                        response
                                                                                .statusCode()
                                                                                .value(),
                                                                        response
                                                                                .headers()
                                                                                .contentType()
                                                                                .map(
                                                                                        Object::toString
                                                                                )
                                                                                .orElse(
                                                                                        null
                                                                                ),
                                                                        body
                                                                )
                                                )
                        )
                        .block(
                                Duration.ofSeconds(
                                        10
                                )
                        );


            case "DELETE":

                return webClient
                        .delete()
                        .uri(url)
                        .accept(
                                MediaType.APPLICATION_JSON
                        )
                        .exchangeToMono(
                                response ->
                                        response
                                                .bodyToMono(
                                                        String.class
                                                )
                                                .defaultIfEmpty(
                                                        ""
                                                )
                                                .map(
                                                        body ->
                                                                new RuntimeHttpResult(
                                                                        response
                                                                                .statusCode()
                                                                                .value(),
                                                                        response
                                                                                .headers()
                                                                                .contentType()
                                                                                .map(
                                                                                        Object::toString
                                                                                )
                                                                                .orElse(
                                                                                        null
                                                                                ),
                                                                        body
                                                                )
                                                )
                        )
                        .block(
                                Duration.ofSeconds(
                                        10
                                )
                        );


            default:

                return null;
        }
    }


// =========================================================
// MATERIALIZE REGRESSION PATH
// =========================================================

    private String materializeRegressionPath(
            String endpoint,
            String resourceId
    ) {

        if (
                endpoint == null
                        || endpoint.isBlank()
        ) {

            return null;
        }


        if (
                resourceId == null
                        || resourceId.isBlank()
        ) {

            return endpoint;
        }


        return endpoint.replaceAll(
                "\\{[^/{}]+\\}",
                java.util.regex.Matcher.quoteReplacement(
                        resourceId
                )
        );
    }


// =========================================================
// UNRESOLVED PATH VARIABLE
// =========================================================

    private boolean containsUnresolvedPathVariable(
            String endpoint
    ) {

        return endpoint != null
                && endpoint.matches(
                ".*\\{[^/{}]+\\}.*"
        );
    }


// =========================================================
// EXTRACT RESOURCE ID
// =========================================================

    private String extractRegressionResourceId(
            JsonNode json
    ) {

        if (
                json == null
                        || !json.isObject()
        ) {

            return null;
        }


        String[] preferredFields = {
                "id",
                "_id",
                "uuid",
                "identifier",
                "key"
        };


        for (
                String field :
                preferredFields
        ) {

            JsonNode value =
                    json.get(
                            field
                    );


            if (
                    value != null
                            && !value.isNull()
                            && value.isValueNode()
            ) {

                return value.asText();
            }
        }


        for (
                String field :
                json.propertyNames()
        ) {

            if (
                    field == null
                            || field.isBlank()
            ) {
                continue;
            }

            String normalized =
                    field
                            .toLowerCase(
                                    Locale.ROOT
                            );

            if (
                    normalized.endsWith("id")
                            || normalized.contains("uuid")
            ) {

                JsonNode value =
                        json.get(
                                field
                        );

                if (
                        value != null
                                && !value.isNull()
                                && value.isValueNode()
                ) {

                    return value.asText();
                }
            }
        }



        return null;
    }


// =========================================================
// PARSE FLEXIBLE SCALAR
// =========================================================

    private JsonNode parseRegressionScalarValue(
            String value
    ) {

        if (
                value == null
                        || value.isBlank()
        ) {

            return null;
        }


        JsonNode parsed =
                parseJsonValue(
                        value
                );


        if (
                parsed != null
        ) {

            return parsed;
        }


        try {

            String escaped =
                    value
                            .replace(
                                    "\\",
                                    "\\\\"
                            )
                            .replace(
                                    "\"",
                                    "\\\""
                            );


            return jsonMapper.readTree(
                    "\""
                            + escaped
                            + "\""
            );

        } catch (Exception ex) {

            return null;
        }
    }

    // =========================================================
    // JSON VALUE
    // =========================================================

    private JsonNode parseJsonValue(
            String value
    ) {

        if (
                value == null
                        || value.isBlank()
        ) {

            return null;
        }


        try {

            return jsonMapper.readTree(
                    value
            );

        } catch (Exception ex) {

            return null;
        }
    }


    // =========================================================
    // GET RESULT
    // =========================================================

    private RuntimeHttpResult getHttpResult(
            String url
    ) {

        return webClient
                .get()
                .uri(url)
                .header(
                        "Accept",
                        "application/json"
                )
                .exchangeToMono(
                        response ->
                                response
                                        .bodyToMono(
                                                String.class
                                        )
                                        .defaultIfEmpty(
                                                ""
                                        )
                                        .map(
                                                body ->
                                                        new RuntimeHttpResult(
                                                                response
                                                                        .statusCode()
                                                                        .value(),
                                                                response
                                                                        .headers()
                                                                        .contentType()
                                                                        .map(
                                                                                Object::toString
                                                                        )
                                                                        .orElse(
                                                                                null
                                                                        ),
                                                                body
                                                        )
                                        )
                )
                .block(
                        Duration.ofSeconds(
                                10
                        )
                );
    }


    // =========================================================
    // START PROJECT
    // =========================================================

    private Process startProject(
            String projectPath,
            int port
    ) throws Exception {

        Path root =
                Paths.get(
                                projectPath
                        )
                        .toAbsolutePath()
                        .normalize();


        ProcessBuilder processBuilder;


        if (
                Files.exists(
                        root.resolve(
                                "gradlew.bat"
                        )
                )
        ) {

            processBuilder =
                    new ProcessBuilder(
                            "cmd",
                            "/c",
                            "gradlew.bat",
                            "bootRun",
                            "--args=--server.port="
                                    + port
                    );

        } else if (
                Files.exists(
                        root.resolve(
                                "mvnw.cmd"
                        )
                )
        ) {

            processBuilder =
                    new ProcessBuilder(
                            "cmd",
                            "/c",
                            "mvnw.cmd",
                            "spring-boot:run",
                            "-Dspring-boot.run.arguments=--server.port="
                                    + port
                    );

        } else {

            throw new IllegalStateException(
                    "No gradlew.bat or mvnw.cmd found in project: "
                            + root
            );
        }


        processBuilder
                .environment()
                .put(
                        "SERVER_PORT",
                        String.valueOf(
                                port
                        )
                );


        processBuilder
                .environment()
                .put(
                        "SPRING_DATASOURCE_HIKARI_MAXIMUM_POOL_SIZE",
                        "2"
                );

        processBuilder
                .environment()
                .put(
                        "SPRING_DATASOURCE_HIKARI_MINIMUM_IDLE",
                        "0"
                );

        processBuilder
                .environment()
                .put(
                        "SPRING_DATASOURCE_HIKARI_CONNECTION_TIMEOUT",
                        "5000"
                );

        processBuilder
                .environment()
                .put(
                        "SPRING_DATASOURCE_HIKARI_IDLE_TIMEOUT",
                        "10000"
                );

        processBuilder
                .environment()
                .put(
                        "SPRING_DATASOURCE_HIKARI_MAXIMUM_LIFETIME",
                        "30000"
                );


        processBuilder.directory(
                root.toFile()
        );

        processBuilder.redirectErrorStream(
                true
        );

        processBuilder.inheritIO();


        return processBuilder.start();
    }


    // =========================================================
    // WAIT FOR SERVER
    // =========================================================

    private boolean serverStartupFailed(
            Process process,
            String baseUrl
    ) {

        try {

            java.net.URI uri =
                    java.net.URI.create(
                            baseUrl
                    );


            String host =
                    uri.getHost();


            int port =
                    uri.getPort();


            if (
                    host == null
                            || port <= 0
            ) {

                return true;
            }


            for (
                    int second = 0;
                    second < 60;
                    second++
            ) {

                if (
                        process != null
                                && !process.isAlive()
                ) {

                    System.out.println(
                            "RUNTIME REGRESSION SERVER PROCESS EXITED BEFORE READY"
                    );

                    return true;
                }


                try (
                        java.net.Socket socket =
                                new java.net.Socket()
                ) {

                    socket.connect(
                            new java.net.InetSocketAddress(
                                    host,
                                    port
                            ),
                            1000
                    );


                    System.out.println(
                            "RUNTIME REGRESSION SERVER READY"
                    );

                    System.out.println(
                            "RUNTIME REGRESSION SERVER = "
                                    + host
                                    + ":"
                                    + port
                    );


                    return false;

                } catch (Exception ignored) {

                    // Server not ready yet.
                }


                try {

                    java.util.concurrent.TimeUnit.SECONDS.sleep(
                            1
                    );

                } catch (InterruptedException ex) {

                    Thread.currentThread()
                            .interrupt();

                    return true;
                }
            }

        } catch (Exception ex) {

            return true;
        }


        return true;
    }


    // =========================================================
    // FIND FREE PORT
    // =========================================================

    private int findFreePort()
            throws Exception {

        try (
                java.net.ServerSocket socket =
                        new java.net.ServerSocket(
                                0
                        )
        ) {

            return socket.getLocalPort();
        }
    }


    // =========================================================
    // STOP PROCESS TREE
    // =========================================================

    private void stopProcess(
            Process process
    ) {

        if (
                process == null
        ) {

            return;
        }


        try {

            ProcessHandle rootHandle =
                    process.toHandle();


            List<ProcessHandle> descendants =
                    rootHandle
                            .descendants()
                            .toList();


            for (
                    ProcessHandle child :
                    descendants
            ) {

                try {

                    child.destroy();

                } catch (Exception ignored) {

                    // Best effort cleanup.
                }
            }


            try {

                rootHandle.destroy();

            } catch (Exception ignored) {

                // Best effort cleanup.
            }


            long waitUntil =
                    System.currentTimeMillis()
                            + 3000;


            while (
                    System.currentTimeMillis()
                            < waitUntil
            ) {

                boolean anyAlive =
                        descendants
                                .stream()
                                .anyMatch(
                                        ProcessHandle::isAlive
                                );


                if (
                        !anyAlive
                                && !rootHandle.isAlive()
                ) {

                    return;
                }


                try {

                    Thread.sleep(
                            100
                    );

                } catch (InterruptedException ex) {

                    Thread.currentThread()
                            .interrupt();

                    break;
                }
            }


            for (
                    ProcessHandle child :
                    descendants
            ) {

                try {

                    if (
                            child.isAlive()
                    ) {

                        child.destroyForcibly();
                    }

                } catch (Exception ignored) {

                    // Best effort cleanup.
                }
            }


            try {

                if (
                        rootHandle.isAlive()
                ) {

                    rootHandle.destroyForcibly();
                }

            } catch (Exception ignored) {

                // Best effort cleanup.
            }

        } catch (Exception ex) {

            try {

                process.destroyForcibly();

            } catch (Exception ignored) {

                // Final cleanup attempt.
            }
        }
    }


    // =========================================================
    // HTTP RESULT
    // =========================================================

    private static class RuntimeHttpResult {

        private final int statusCode;

        private final String contentType;

        private final String body;


        private RuntimeHttpResult(
                int statusCode,
                String contentType,
                String body
        ) {

            this.statusCode =
                    statusCode;

            this.contentType =
                    contentType;

            this.body =
                    body;
        }


        public int getStatusCode() {
            return statusCode;
        }


        public String getContentType() {
            return contentType;
        }


        public String getBody() {
            return body;
        }
    }


    // =========================================================
    // RESULT
    // =========================================================

    public static class RegressionTestResult {

        private final boolean success;

        private final String output;


        private RegressionTestResult(
                boolean success,
                String output
        ) {

            this.success =
                    success;

            this.output =
                    output;
        }


        public static RegressionTestResult success(
                String output
        ) {

            return new RegressionTestResult(
                    true,
                    output
            );
        }


        public static RegressionTestResult failed(
                String output
        ) {

            return new RegressionTestResult(
                    false,
                    output
            );
        }


        public boolean isSuccess() {
            return success;
        }


        public String getOutput() {
            return output;
        }
    }
}