package com.aiforge.backend.service;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpMethod;
import org.springframework.stereotype.Service;
import org.springframework.web.reactive.function.client.WebClient;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.ObjectMapper;

@Service
public class RuntimeEndpointVerificationService {

    private static final Logger log =
            LoggerFactory.getLogger(
                    RuntimeEndpointVerificationService.class
            );

    private final WebClient webClient;
    private final JsonMapper jsonMapper;
    private final RuntimeEndpointDiscoveryService runtimeEndpointDiscoveryService;

    public RuntimeEndpointVerificationService(
            WebClient webClient,
            JsonMapper jsonMapper,
            RuntimeEndpointDiscoveryService runtimeEndpointDiscoveryService
    ) {

        this.webClient = webClient;

        this.jsonMapper = jsonMapper;

        this.runtimeEndpointDiscoveryService =
                runtimeEndpointDiscoveryService;
    }

    // =========================================================
    // LEGACY PHONE VERIFICATION
    //
    // Kept for backward compatibility.
    //
    // The endpoint itself is discovered dynamically instead of
    // hardcoding /students/... paths.
    // =========================================================

    public VerificationResult verifyStudentPhoneEndpoint(
            String projectPath,
            Long studentId
    ) {

        Process process = null;

        try {

            int verificationPort =
                    findFreePort();

            String baseUrl =
                    "http://localhost:"
                            + verificationPort;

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

                return VerificationResult.failed(
                        "Runtime server did not start on isolated port "
                                + verificationPort
                );
            }

            List<
                    RuntimeEndpointDiscoveryService.EndpointDescriptor
                    > endpoints =
                    runtimeEndpointDiscoveryService
                            .discoverEndpoints(
                                    projectPath
                            );

            RuntimeEndpointDiscoveryService.EndpointDescriptor
                    phoneEndpoint =
                    findEndpointByKeyword(
                            endpoints,
                            "GET",
                            "phone"
                    );

            if (
                    phoneEndpoint == null
            ) {

                return VerificationResult.failed(
                        "Could not discover a GET endpoint related to phone."
                );
            }

            String concretePath =
                    materializePath(
                            phoneEndpoint,
                            String.valueOf(
                                    studentId
                            )
                    );

            RuntimeHttpResult phoneResult =
                    getHttpResult(
                            baseUrl
                                    + concretePath
                    );

            if (
                    phoneResult == null
            ) {

                return VerificationResult.failed(
                        "Phone endpoint returned no HTTP result."
                );
            }

            if (
                    isFailureStatus(
                            phoneResult.getStatusCode()
                    )
            ) {

                return VerificationResult.failed(
                        buildHttpFailureMessage(
                                "Phone endpoint",
                                concretePath,
                                phoneResult
                        )
                );
            }

            JsonNode phoneJson =
                    parseJsonObject(
                            phoneResult.getBody()
                    );

            if (
                    phoneJson == null
            ) {

                return VerificationResult.failed(
                        "Phone endpoint returned invalid JSON."
                );
            }

            String field =
                    findFieldMatchingKeyword(
                            phoneJson,
                            "phone"
                    );

            if (
                    field == null
            ) {

                return VerificationResult.failed(
                        "Could not identify a phone-related response field."
                );
            }

            String actualPhone =
                    getText(
                            phoneJson,
                            field
                    );

            if (
                    actualPhone == null
            ) {

                return VerificationResult.failed(
                        "Phone-related response field was null: "
                                + field
                );
            }

            String output =
                    "Runtime phone endpoint verification passed.\n"
                            + "Endpoint: "
                            + concretePath
                            + "\n"
                            + "Detected field: "
                            + field
                            + "\n"
                            + "Actual value: "
                            + actualPhone;

            return VerificationResult.success(
                    output
            );

        } catch (Exception ex) {

            log.error(
                    "Runtime phone verification failed",
                    ex
            );

            return VerificationResult.failed(
                    "Runtime phone verification error: "
                            + ex.getMessage()
            );

        } finally {

            stopProcess(
                    process
            );
        }
    }

    // =========================================================
    // EXISTING FIELD-BASED GENERIC GET VERIFICATION
    //
    // Kept for backward compatibility.
    // =========================================================

    public VerificationResult verifyRelatedGetEndpoint(
            String projectPath,
            String resourceId,
            String targetEndpoint,
            List<String> fields
    ) {

        Process process = null;

        try {

            int verificationPort =
                    findFreePort();

            String baseUrl =
                    "http://localhost:"
                            + verificationPort;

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

                return VerificationResult.failed(
                        "Runtime server did not start on isolated port "
                                + verificationPort
                );
            }

            RuntimeHttpResult targetResult =
                    getHttpResult(
                            baseUrl
                                    + targetEndpoint
                    );

            if (
                    targetResult == null
            ) {

                return VerificationResult.failed(
                        "Target endpoint returned no HTTP result.\n"
                                + "Endpoint: "
                                + targetEndpoint
                );
            }

            RuntimeEndpointDiscoveryService.EndpointDescriptor
                    targetDescriptor =
                    runtimeEndpointDiscoveryService
                            .resolveEndpoint(
                                    projectPath,
                                    "GET",
                                    targetEndpoint
                            );

            if (
                    targetDescriptor == null
            ) {

                return VerificationResult.failed(
                        "Could not resolve target GET endpoint:\n"
                                + targetEndpoint
                );
            }

            String referenceId =
                    resolveReferenceId(
                            targetDescriptor,
                            targetEndpoint,
                            targetResult,
                            resourceId== null
                                    ? null
                                    : String.valueOf(
                                    resourceId
                            )
                    );

            RuntimeEndpointDiscoveryService.EndpointDescriptor
                    relatedGetEndpoint =
                    findRelatedGetByIdEndpoint(
                            projectPath,
                            targetDescriptor
                    );

            if (
                    relatedGetEndpoint == null
            ) {

                return VerificationResult.failed(
                        "Could not discover a related GET-by-ID endpoint for:\n"
                                + targetDescriptor.getPath()
                );
            }

            String referencePath =
                    materializePath(
                            relatedGetEndpoint,
                            referenceId
                    );

            return compareGetResponses(
                    targetEndpoint,
                    targetResult,
                    referencePath,
                    getHttpResult(
                            baseUrl
                                    + referencePath
                    ),
                    fields
            );

        } catch (Exception ex) {

            log.error(
                    "Generic field-based runtime GET verification failed",
                    ex
            );

            return VerificationResult.failed(
                    "Generic runtime verification error: "
                            + ex.getMessage()
            );

        } finally {

            stopProcess(
                    process
            );
        }
    }

    public VerificationResult verifyRelatedGetEndpoint(
            String projectPath,
            String resourceId,
            String targetEndpoint
    ) {

        Process process = null;

        String baseUrl = null;

        RuntimeEndpointDiscoveryService.EndpointDescriptor createEndpoint = null;

        RuntimeEndpointDiscoveryService.EndpointDescriptor
                cleanupDeleteEndpoint = null;

        String setupRequestBody = null;

        String runtimeResourceId = resourceId;

        boolean temporaryResourceCreated = false;

        try {

            int verificationPort =
                    findFreePort();

            baseUrl =
                    "http://localhost:"
                            + verificationPort;

            System.out.println(
                    "===================================="
            );

            System.out.println(
                    "GENERIC RUNTIME GET VERIFICATION"
            );

            System.out.println(
                    "ISOLATED VERIFICATION PORT = "
                            + verificationPort
            );

            System.out.println(
                    "TARGET ENDPOINT = "
                            + targetEndpoint
            );

            System.out.println(
                    "REQUESTED RESOURCE ID = "
                            + resourceId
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

                return VerificationResult.failed(
                        "Runtime server did not start on isolated port "
                                + verificationPort
                );
            }

            RuntimeEndpointDiscoveryService.EndpointDescriptor
                    targetDescriptor =
                    runtimeEndpointDiscoveryService
                            .resolveEndpoint(
                                    projectPath,
                                    "GET",
                                    targetEndpoint
                            );

            if (
                    targetDescriptor == null
            ) {

                return VerificationResult.failed(
                        "Could not resolve target GET endpoint.\n"
                                + "Endpoint: "
                                + targetEndpoint
                );
            }

            System.out.println(
                    "TARGET RESOLVED PATH = "
                            + targetDescriptor.getPath()
            );

            System.out.println(
                    "TARGET METHOD = "
                            + targetDescriptor.getHttpMethod()
            );


            // =====================================================
            // RESOLVE RESOURCE ID BEFORE EXECUTING URI TEMPLATE
            // =====================================================

            String executionTargetEndpoint =
                    targetEndpoint;


            if (
                    containsUnresolvedPathVariable(
                            executionTargetEndpoint
                    )
            ) {

                if (
                        runtimeResourceId == null
                                || runtimeResourceId.isBlank()
                ) {

                    createEndpoint = findRelatedCreateEndpoint(
                            projectPath,
                            targetDescriptor
                    );

                    if (
                            createEndpoint == null
                    ) {
                        createEndpoint =
                                findParentCollectionCreateEndpoint(
                                        projectPath,
                                        targetDescriptor
                                );
                    }

                    cleanupDeleteEndpoint = findRelatedDeleteEndpoint(
                            projectPath,
                            targetDescriptor
                    );

                    if (
                            cleanupDeleteEndpoint == null
                    ) {
                        cleanupDeleteEndpoint =
                                findParentCollectionDeleteEndpoint(
                                        projectPath,
                                        targetDescriptor
                                );
                    }

                    if (
                            cleanupDeleteEndpoint == null
                    ) {
                        return VerificationResult.failed(
                                "GET endpoint requires a temporary resource, "
                                        + "but no related DELETE cleanup endpoint "
                                        + "could be discovered.\n"
                                        + "Target endpoint: "
                                        + targetEndpoint
                        );
                    }
                    cleanupDeleteEndpoint =
                            findRelatedDeleteEndpoint(
                                    projectPath,
                                    targetDescriptor
                            );

                    if (
                            cleanupDeleteEndpoint == null
                    ) {

                        RuntimeEndpointDiscoveryService.EndpointDescriptor
                                fallbackDeleteEndpoint =
                                findParentCollectionDeleteEndpoint(
                                        projectPath,
                                        targetDescriptor
                                );

                        if (
                                fallbackDeleteEndpoint != null
                        ) {
                            cleanupDeleteEndpoint =
                                    fallbackDeleteEndpoint;
                        }
                    }

                    System.out.println(
                            "FINAL CLEANUP DELETE ENDPOINT = "
                                    + (
                                    cleanupDeleteEndpoint == null
                                            ? "null"
                                            : cleanupDeleteEndpoint.getPath()
                            )
                    );

                    if (
                            cleanupDeleteEndpoint == null
                    ) {

                        return VerificationResult.failed(
                                "GET endpoint requires a temporary resource, "
                                        + "but no related DELETE cleanup endpoint "
                                        + "could be discovered.\n"
                                        + "Target endpoint: "
                                        + targetEndpoint
                        );
                    }

                    setupRequestBody =
                            buildTestRequestBody(
                                    projectPath,
                                    createEndpoint,
                                    false
                            );

                    System.out.println(
                            "GET VERIFICATION TEMPORARY CREATE ENDPOINT = "
                                    + createEndpoint.getPath()
                    );

                    System.out.println(
                            "GET VERIFICATION TEMPORARY CREATE BODY = "
                                    + setupRequestBody
                    );

                    RuntimeHttpResult createResult =
                            executeHttpRequest(
                                    baseUrl,
                                    createEndpoint,
                                    createEndpoint.getPath(),
                                    setupRequestBody
                            );

                    if (
                            createResult == null
                    ) {

                        return VerificationResult.failed(
                                "Temporary resource creation returned "
                                        + "no HTTP result.\n"
                                        + "Endpoint: "
                                        + createEndpoint.getPath()
                        );
                    }

                    System.out.println(
                            "GET VERIFICATION TEMPORARY CREATE STATUS = "
                                    + createResult.getStatusCode()
                    );

                    System.out.println(
                            "GET VERIFICATION TEMPORARY CREATE BODY = "
                                    + createResult.getBody()
                    );

                    if (
                            isFailureStatus(
                                    createResult.getStatusCode()
                            )
                    ) {

                        return VerificationResult.failed(
                                buildHttpFailureMessage(
                                        "Temporary resource creation",
                                        createEndpoint.getPath(),
                                        createResult
                                )
                        );
                    }

                    JsonNode createJson =
                            parseJsonObject(
                                    createResult.getBody()
                            );

                    if (
                            createJson == null
                    ) {

                        return VerificationResult.failed(
                                "Temporary resource creation returned "
                                        + "invalid JSON.\n"
                                        + "Endpoint: "
                                        + createEndpoint.getPath()
                        );
                    }

                    runtimeResourceId =
                            extractResourceId(
                                    createJson,
                                    createEndpoint
                            );

                    if (
                            runtimeResourceId == null
                                    || runtimeResourceId.isBlank()
                    ) {

                        return VerificationResult.failed(
                                "Temporary resource was created, "
                                        + "but its resource ID could not "
                                        + "be identified.\n"
                                        + "Endpoint: "
                                        + createEndpoint.getPath()
                        );
                    }

                    temporaryResourceCreated = true;

                    System.out.println(
                            "GET VERIFICATION TEMPORARY RESOURCE ID = "
                                    + runtimeResourceId
                    );
                }

                executionTargetEndpoint =
                        materializePath(
                                targetDescriptor,
                                runtimeResourceId
                        );

                if (
                        executionTargetEndpoint == null
                                || executionTargetEndpoint.isBlank()
                                || containsUnresolvedPathVariable(
                                executionTargetEndpoint
                        )
                ) {

                    return VerificationResult.failed(
                            "Could not safely materialize GET endpoint path.\n"
                                    + "Template: "
                                    + targetEndpoint
                                    + "\n"
                                    + "Resource ID: "
                                    + runtimeResourceId
                    );
                }
            }


            System.out.println(
                    "MATERIALIZED GET ENDPOINT = "
                            + executionTargetEndpoint
            );


            // =====================================================
// GENERIC COLLECTION GET SETUP
// =====================================================
            if (
                    !containsUnresolvedPathVariable(executionTargetEndpoint)
                            && (runtimeResourceId == null || runtimeResourceId.isBlank())
            ) {
                createEndpoint =
                        findRelatedCreateEndpoint(
                                projectPath,
                                targetDescriptor
                        );

                if (createEndpoint != null) {

                    cleanupDeleteEndpoint =
                            findRelatedDeleteEndpoint(
                                    projectPath,
                                    targetDescriptor
                            );

                    if (cleanupDeleteEndpoint == null) {
                        cleanupDeleteEndpoint =
                                findRelatedDeleteEndpoint(
                                        projectPath,
                                        createEndpoint
                                );
                    }

                    if (cleanupDeleteEndpoint == null) {
                        String genericDeletePath =
                                cleanEndpointPath(createEndpoint.getPath())
                                        + "/{id}";

                        cleanupDeleteEndpoint =
                                runtimeEndpointDiscoveryService.resolveEndpoint(
                                        projectPath,
                                        "DELETE",
                                        genericDeletePath
                                );
                    }

                    if (cleanupDeleteEndpoint == null) {
                        return VerificationResult.failed(
                                "Collection GET requires a temporary resource, "
                                        + "but no related DELETE cleanup endpoint "
                                        + "could be discovered.\n"
                                        + "Target endpoint: "
                                        + targetEndpoint
                        );
                    }

                    setupRequestBody =
                            buildTestRequestBody(
                                    projectPath,
                                    createEndpoint,
                                    false
                            );

                    System.out.println(
                            "COLLECTION GET TEMPORARY CREATE ENDPOINT = "
                                    + createEndpoint.getPath()
                    );

                    System.out.println(
                            "COLLECTION GET TEMPORARY CREATE BODY = "
                                    + setupRequestBody
                    );

                    RuntimeHttpResult createResult =
                            executeHttpRequest(
                                    baseUrl,
                                    createEndpoint,
                                    createEndpoint.getPath(),
                                    setupRequestBody
                            );

                    if (createResult == null) {
                        return VerificationResult.failed(
                                "Temporary resource creation returned "
                                        + "no HTTP result.\n"
                                        + "Endpoint: "
                                        + createEndpoint.getPath()
                        );
                    }

                    System.out.println(
                            "COLLECTION GET CREATE STATUS = "
                                    + createResult.getStatusCode()
                    );

                    System.out.println(
                            "COLLECTION GET CREATE BODY = "
                                    + createResult.getBody()
                    );

                    if (isFailureStatus(createResult.getStatusCode())) {
                        return VerificationResult.failed(
                                buildHttpFailureMessage(
                                        "Temporary resource creation",
                                        createEndpoint.getPath(),
                                        createResult
                                )
                        );
                    }

                    JsonNode createJson =
                            parseJsonObject(
                                    createResult.getBody()
                            );

                    if (createJson == null) {
                        return VerificationResult.failed(
                                "Temporary resource creation returned invalid JSON.\n"
                                        + "Endpoint: "
                                        + createEndpoint.getPath()
                        );
                    }

                    runtimeResourceId =
                            extractResourceId(
                                    createJson,
                                    createEndpoint
                            );

                    if (runtimeResourceId == null
                            || runtimeResourceId.isBlank()) {

                        return VerificationResult.failed(
                                "Temporary resource was created, "
                                        + "but its resource ID could not be identified."
                        );
                    }

                    temporaryResourceCreated = true;

                    System.out.println(
                            "COLLECTION GET TEMPORARY RESOURCE ID = "
                                    + runtimeResourceId
                    );
                }
            }


            // =====================================================
            // EXECUTE ACTUAL GET
            // =====================================================

            RuntimeHttpResult targetResult =
                    getHttpResult(
                            baseUrl
                                    + executionTargetEndpoint
                    );

            if (
                    targetResult == null
            ) {

                return VerificationResult.failed(
                        "Target endpoint returned no HTTP result.\n"
                                + "Endpoint: "
                                + executionTargetEndpoint
                );
            }

            System.out.println(
                    "TARGET HTTP STATUS = "
                            + targetResult.getStatusCode()
            );

            System.out.println(
                    "TARGET CONTENT TYPE = "
                            + targetResult.getContentType()
            );

            System.out.println(
                    "TARGET BODY = "
                            + targetResult.getBody()
            );


            // =====================================================
            // ACCEPT SUCCESS OR 404
            // =====================================================

            if (
                    isFailureStatus(
                            targetResult.getStatusCode()
                    )
                            && targetResult.getStatusCode() != 404
            ) {

                return VerificationResult.failed(
                        buildHttpFailureMessage(
                                "Target endpoint",
                                executionTargetEndpoint,
                                targetResult
                        )
                );
            }

            String targetResponse =
                    targetResult.getBody();

            if (
                    targetResponse == null
                            || targetResponse.isBlank()
            ) {

                return VerificationResult.failed(
                        "Target endpoint returned an empty response.\n"
                                + "Endpoint: "
                                + executionTargetEndpoint
                                + "\n"
                                + "HTTP status: "
                                + targetResult.getStatusCode()
                );
            }

            if (
                    isNonJsonContentType(
                            targetResult.getContentType()
                    )
            ) {

                return VerificationResult.failed(
                        "Target endpoint did not return JSON content.\n"
                                + "Endpoint: "
                                + executionTargetEndpoint
                                + "\n"
                                + "HTTP status: "
                                + targetResult.getStatusCode()
                );
            }

            JsonNode targetJson =
                    parseJsonNode(
                            targetResponse
                    );

            if (
                    targetJson == null
                            || (
                            !targetJson.isObject()
                                    && !targetJson.isArray()
                    )
            ) {
                return VerificationResult.failed(
                        "Target endpoint returned invalid JSON.\n"
                                + "Endpoint: "
                                + executionTargetEndpoint
                );
            }

            String queryValidationError =
                    validateQueryParameters(
                            targetEndpoint,
                            targetJson
                    );

            if (queryValidationError != null) {
                return VerificationResult.failed(
                        queryValidationError
                );
            }

            // =====================================================
// GENERIC COLLECTION RESPONSE VERIFICATION
// =====================================================
            if (targetJson.isArray()) {

                if (!temporaryResourceCreated
                        || runtimeResourceId == null
                        || runtimeResourceId.isBlank()) {

                    return VerificationResult.failed(
                            "Collection GET returned a JSON array, "
                                    + "but no temporary resource was created "
                                    + "for generic collection verification.\n"
                                    + "Endpoint: "
                                    + executionTargetEndpoint
                    );
                }

                JsonNode matchedResource = null;

                for (JsonNode item : targetJson) {

                    if (!item.isObject()) {
                        continue;
                    }

                    String itemId =
                            extractResourceId(
                                    item,
                                    createEndpoint
                            );

                    if (
                            runtimeResourceId.equals(itemId)
                    ) {
                        matchedResource = item;
                        break;
                    }
                }

                if (matchedResource == null) {
                    return VerificationResult.failed(
                            "Collection GET returned successfully, "
                                    + "but the temporary resource could not "
                                    + "be found inside the returned collection.\n"
                                    + "Endpoint: "
                                    + executionTargetEndpoint
                                    + "\n"
                                    + "Temporary resource ID: "
                                    + runtimeResourceId
                    );
                }

                RuntimeEndpointDiscoveryService.EndpointDescriptor
                        relatedGetEndpoint = null;

                String collectionPath =
                        cleanEndpointPath(
                                targetDescriptor.getPath()
                        );

                String directGetByIdPath =
                        collectionPath + "/{id}";

                try {
                    relatedGetEndpoint =
                            runtimeEndpointDiscoveryService.resolveEndpoint(
                                    projectPath,
                                    "GET",
                                    directGetByIdPath
                            );
                } catch (Exception ignored) {
                    relatedGetEndpoint = null;
                }

                if (relatedGetEndpoint == null) {
                    relatedGetEndpoint =
                            findRelatedGetByIdEndpoint(
                                    projectPath,
                                    targetDescriptor
                            );
                }

                if (relatedGetEndpoint == null) {
                    return VerificationResult.failed(
                            "Related GET-by-ID endpoint could not be discovered.\n"
                                    + "Collection endpoint: "
                                    + targetDescriptor.getPath()
                                    + "\n"
                                    + "Expected GET-by-ID path: "
                                    + directGetByIdPath
                    );
                }

                String relatedPath =
                        cleanEndpointPath(
                                relatedGetEndpoint.getPath()
                        );

                if (relatedPath.equalsIgnoreCase(collectionPath)
                        || relatedGetEndpoint.getPathVariables() == null
                        || relatedGetEndpoint.getPathVariables().isEmpty()) {

                    return VerificationResult.failed(
                            "Resolved related endpoint is not a GET-by-ID endpoint.\n"
                                    + "Collection endpoint: "
                                    + collectionPath
                                    + "\n"
                                    + "Resolved endpoint: "
                                    + relatedGetEndpoint.getPath()
                    );
                }



                System.out.println(
                        "COLLECTION RELATED GET-BY-ID ENDPOINT = "
                                + relatedGetEndpoint.getPath()
                );

                String referencePath =
                        materializePath(
                                relatedGetEndpoint,
                                runtimeResourceId
                        );

                if (containsUnresolvedPathVariable(referencePath)) {
                    return VerificationResult.failed(
                            "Unable to materialize related GET-by-ID endpoint.\n"
                                    + "Endpoint: "
                                    + relatedGetEndpoint.getPath()
                                    + "\n"
                                    + "Resource ID: "
                                    + runtimeResourceId
                    );
                }

                RuntimeHttpResult referenceResult =
                        getHttpResult(
                                baseUrl + referencePath
                        );

                if (referenceResult == null) {
                    return VerificationResult.failed(
                            "Related GET-by-ID request returned no response.\n"
                                    + "Endpoint: "
                                    + referencePath
                    );
                }

                if (isFailureStatus(
                        referenceResult.getStatusCode()
                )) {
                    return VerificationResult.failed(
                            "Related GET-by-ID endpoint failed.\n"
                                    + "HTTP STATUS = "
                                    + referenceResult.getStatusCode()
                                    + "\n"
                                    + "Endpoint: "
                                    + referencePath
                                    + "\n"
                                    + "BODY = "
                                    + referenceResult.getBody()
                    );
                }

                JsonNode referenceJson =
                        parseJsonNode(
                                referenceResult.getBody()
                        );

                if (referenceJson == null
                        || !referenceJson.isObject()) {

                    return VerificationResult.failed(
                            "Related GET-by-ID endpoint returned invalid JSON.\n"
                                    + "Endpoint: "
                                    + referencePath
                    );
                }

                int checkedFields = 0;

                for (String field :
                        matchedResource.propertyNames()) {

                    JsonNode expected =
                            referenceJson.get(field);

                    JsonNode actual =
                            matchedResource.get(field);

                    if (expected == null) {
                        return VerificationResult.failed(
                                "Related GET-by-ID response is missing field.\n"
                                        + "Field: "
                                        + field
                        );
                    }

                    if (!Objects.equals(
                            expected,
                            actual
                    )) {
                        return VerificationResult.failed(
                                "Field mismatch found.\n"
                                        + "Field: "
                                        + field
                                        + "\n"
                                        + "Collection value: "
                                        + actual
                                        + "\n"
                                        + "GET-by-ID value: "
                                        + expected
                        );
                    }

                    checkedFields++;
                }

                if (checkedFields == 0) {
                    return VerificationResult.failed(
                            "No matching resource fields were verified."
                    );
                }

                StringBuilder output =
                        new StringBuilder();

                output.append(
                        "TARGET COLLECTION SIZE = "
                ).append(targetJson.size()).append('\n');

                output.append(
                        "MATCHED RESOURCE ID = "
                ).append(runtimeResourceId).append('\n');

                output.append(
                        "MATCHED RESOURCE = "
                ).append(matchedResource).append('\n');

                output.append(
                        "FIELDS VERIFIED = "
                ).append(checkedFields).append('\n');

                output.append(
                        "COLLECTION RESOURCE FOUND = true\n"
                );

                output.append(
                        "Runtime collection verification passed."
                );

                RuntimeRegressionCase regressionCase =
                        createRegressionCase(
                                "GET",
                                targetEndpoint,
                                runtimeResourceId,
                                targetResult.getStatusCode(),
                                matchedResource,
                                "POST",
                                createEndpoint.getPath(),
                                setupRequestBody,
                                null,
                                null,
                                null,
                                "DELETE",
                                cleanupDeleteEndpoint.getPath()
                        );

                return VerificationResult.success(
                        output.toString(),
                        regressionCase
                );
            }

            // =====================================================
            // RESOLVE FINAL RESOURCE ID
            // =====================================================

            String referenceId =
                    resolveReferenceId(
                            targetDescriptor,
                            targetEndpoint,
                            targetResult,
                            runtimeResourceId == null
                                    ? null
                                    : String.valueOf(
                                    runtimeResourceId
                            )
                    );

            if (
                    referenceId == null
                            || referenceId.isBlank()
            ) {

                referenceId =
                        runtimeResourceId;
            }

            if (
                    referenceId == null
                            || referenceId.isBlank()
            ) {

                return VerificationResult.failed(
                        "Could not resolve resource ID for runtime verification.\n"
                                + "Target endpoint: "
                                + targetEndpoint
                );
            }


            // =====================================================
            // DIRECT GET-BY-ID VERIFICATION
            // =====================================================

            if (
                    isDirectGetByIdEndpoint(
                            targetDescriptor
                    )
            ) {

                String actualResourceId =
                        extractResourceId(
                                targetJson,
                                targetDescriptor
                        );

                if (
                        actualResourceId == null
                                || actualResourceId.isBlank()
                ) {

                    return VerificationResult.failed(
                            "GET-by-ID endpoint returned a response, "
                                    + "but the resource ID could not be identified.\n"
                                    + "Endpoint: "
                                    + executionTargetEndpoint
                    );
                }

                System.out.println(
                        "REQUESTED RESOURCE ID = "
                                + referenceId
                );

                System.out.println(
                        "RETURNED RESOURCE ID = "
                                + actualResourceId
                );

                if (
                        !referenceId.equals(
                                actualResourceId
                        )
                ) {

                    return VerificationResult.failed(
                            "GET-by-ID runtime verification failed.\n"
                                    + "Endpoint: "
                                    + executionTargetEndpoint
                                    + "\n"
                                    + "Requested resource ID: "
                                    + referenceId
                                    + "\n"
                                    + "Returned resource ID: "
                                    + actualResourceId
                    );
                }

                RuntimeRegressionCase regressionCase;

                if (
                        temporaryResourceCreated
                                && createEndpoint != null
                                && cleanupDeleteEndpoint != null
                ) {

                    regressionCase =
                            createRegressionCase(
                                    "GET",
                                    targetEndpoint,
                                    referenceId,
                                    targetResult.getStatusCode(),
                                    targetJson,
                                    "POST",
                                    createEndpoint.getPath(),
                                    setupRequestBody,
                                    null,
                                    null,
                                    null,
                                    "DELETE",
                                    cleanupDeleteEndpoint.getPath()
                            );

                } else {

                    regressionCase =
                            createRegressionCase(
                                    "GET",
                                    targetEndpoint,
                                    referenceId,
                                    targetResult.getStatusCode(),
                                    targetJson
                            );
                }

                return VerificationResult.success(
                        "Runtime GET-by-ID verification passed.\n"
                                + "Endpoint: "
                                + executionTargetEndpoint
                                + "\n"
                                + "Requested resource ID: "
                                + referenceId
                                + "\n"
                                + "Returned resource ID: "
                                + actualResourceId,
                        regressionCase
                );
            }


            // =====================================================
            // RELATED GET-BY-ID VERIFICATION
            // =====================================================

            RuntimeEndpointDiscoveryService.EndpointDescriptor
                    relatedGetEndpoint =
                    findRelatedGetByIdEndpoint(
                            projectPath,
                            targetDescriptor
                    );

            if (
                    relatedGetEndpoint == null
            ) {

                return VerificationResult.failed(
                        "Could not discover a related GET-by-ID endpoint.\n"
                                + "Target: "
                                + targetDescriptor.getPath()
                );
            }

            System.out.println(
                    "RESOLVED RESOURCE ID = "
                            + referenceId
            );

            String referencePath =
                    materializePath(
                            relatedGetEndpoint,
                            referenceId
                    );

            if (
                    referencePath == null
                            || referencePath.isBlank()
                            || containsUnresolvedPathVariable(
                            referencePath
                    )
            ) {

                return VerificationResult.failed(
                        "Could not safely materialize related GET-by-ID path.\n"
                                + "Template: "
                                + relatedGetEndpoint.getPath()
                );
            }

            System.out.println(
                    "RELATED GET-BY-ID ENDPOINT = "
                            + relatedGetEndpoint.getPath()
            );

            System.out.println(
                    "MATERIALIZED REFERENCE PATH = "
                            + referencePath
            );

            RuntimeHttpResult referenceResult =
                    getHttpResult(
                            baseUrl
                                    + referencePath
                    );

            if (
                    referenceResult == null
            ) {

                return VerificationResult.failed(
                        "Related GET-by-ID endpoint returned no HTTP result.\n"
                                + "Endpoint: "
                                + referencePath
                );
            }

            if (
                    isFailureStatus(
                            referenceResult.getStatusCode()
                    )
            ) {

                return VerificationResult.failed(
                        buildHttpFailureMessage(
                                "Related GET-by-ID endpoint",
                                referencePath,
                                referenceResult
                        )
                );
            }

            if (
                    referenceResult.getBody() == null
                            || referenceResult.getBody().isBlank()
            ) {

                return VerificationResult.failed(
                        "Related GET-by-ID endpoint returned an empty response.\n"
                                + "Endpoint: "
                                + referencePath
                );
            }

            JsonNode referenceJson =
                    parseJsonObject(
                            referenceResult.getBody()
                    );

            if (
                    referenceJson == null
            ) {

                return VerificationResult.failed(
                        "Related GET-by-ID endpoint returned invalid JSON."
                );
            }


            // =====================================================
            // FIELD COMPARISON
            // =====================================================

            StringBuilder output =
                    new StringBuilder();

            output.append(
                            "ISOLATED VERIFICATION PORT = "
                    )
                    .append(
                            verificationPort
                    )
                    .append('\n');

            output.append(
                            "HTTP METHOD = GET"
                    )
                    .append('\n');

            output.append(
                            "TARGET ENDPOINT = "
                    )
                    .append(
                            executionTargetEndpoint
                    )
                    .append('\n');

            output.append(
                            "TARGET STATUS = "
                    )
                    .append(
                            targetResult.getStatusCode()
                    )
                    .append('\n');

            output.append(
                            "RELATED GET ENDPOINT = "
                    )
                    .append(
                            referencePath
                    )
                    .append('\n');

            output.append(
                            "REFERENCE STATUS = "
                    )
                    .append(
                            referenceResult.getStatusCode()
                    )
                    .append('\n');

            output.append(
                            "REFERENCE RESPONSE = "
                    )
                    .append(
                            referenceResult.getBody()
                    )
                    .append('\n');

            output.append(
                            "TARGET RESPONSE = "
                    )
                    .append(
                            targetResponse
                    )
                    .append('\n');

            int checkedFields = 0;

            var fields =
                    targetJson.propertyNames();

            for (
                    String field :
                    fields
            ) {

                JsonNode expected =
                        referenceJson.get(
                                field
                        );

                JsonNode actual =
                        targetJson.get(
                                field
                        );

                output.append(
                                "FIELD = "
                        )
                        .append(
                                field
                        )
                        .append(
                                " | EXPECTED = "
                        )
                        .append(
                                expected == null
                                        ? "MISSING"
                                        : expected.toString()
                        )
                        .append(
                                " | ACTUAL = "
                        )
                        .append(
                                actual == null
                                        ? "MISSING"
                                        : actual.toString()
                        )
                        .append('\n');

                checkedFields++;

                if (
                        expected == null
                ) {

                    return VerificationResult.failed(
                            output
                                    .append(
                                            "FIELD ERROR = target contains field '"
                                    )
                                    .append(
                                            field
                                    )
                                    .append(
                                            "' that related GET response does not contain."
                                    )
                                    .toString()
                    );
                }

                if (
                        !java.util.Objects.equals(
                                expected,
                                actual
                        )
                ) {

                    return VerificationResult.failed(
                            output
                                    .append(
                                            "FIELD MISMATCH = "
                                    )
                                    .append(
                                            field
                                    )
                                    .append(
                                            " | EXPECTED = "
                                    )
                                    .append(
                                            expected
                                    )
                                    .append(
                                            " | ACTUAL = "
                                    )
                                    .append(
                                            actual
                                    )
                                    .toString()
                    );
                }
            }

            if (
                    checkedFields == 0
            ) {

                return VerificationResult.failed(
                        output
                                .append(
                                        "No response fields were available for comparison."
                                )
                                .toString()
                );
            }

            output.append(
                            "RESOURCE ID = "
                    )
                    .append(
                            referenceId
                    )
                    .append('\n');

            output.append(
                            "FIELDS VERIFIED = "
                    )
                    .append(
                            checkedFields
                    )
                    .append('\n');

            output.append(
                    "Runtime verification passed."
            );

            RuntimeRegressionCase regressionCase;

            if (
                    temporaryResourceCreated
                            && createEndpoint != null
                            && cleanupDeleteEndpoint != null
            ) {

                regressionCase =
                        createRegressionCase(
                                "GET",
                                targetEndpoint,
                                referenceId,
                                targetResult.getStatusCode(),
                                targetJson,
                                "POST",
                                createEndpoint.getPath(),
                                setupRequestBody,
                                null,
                                null,
                                null,
                                "DELETE",
                                cleanupDeleteEndpoint.getPath()
                        );

            } else {

                regressionCase =
                        createRegressionCase(
                                "GET",
                                targetEndpoint,
                                referenceId,
                                targetResult.getStatusCode(),
                                targetJson
                        );
            }

            return VerificationResult.success(
                    output.toString(),
                    regressionCase
            );

        } catch (Exception ex) {

            log.error(
                    "Generic runtime GET verification failed",
                    ex
            );

            return VerificationResult.failed(
                    "Generic runtime GET verification exception: "
                            + ex.getMessage()
            );

        }finally {

            if (
                    temporaryResourceCreated
                            && cleanupDeleteEndpoint != null
                            && runtimeResourceId != null
                            && !runtimeResourceId.isBlank()
                            && baseUrl != null
                            && !baseUrl.isBlank()
            ) {

                try {

                    String cleanupPath =
                            materializePath(
                                    cleanupDeleteEndpoint,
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
                                executeHttpRequest(
                                        baseUrl,
                                        cleanupDeleteEndpoint,
                                        cleanupPath,
                                        null
                                );

                        if (
                                cleanupResult != null
                        ) {

                            System.out.println(
                                    "GET VERIFICATION CLEANUP STATUS = "
                                            + cleanupResult.getStatusCode()
                            );
                        }
                    }

                } catch (Exception cleanupException) {

                    log.warn(
                            "GET verification temporary-resource cleanup failed",
                            cleanupException
                    );
                }
            }

            stopProcess(
                    process
            );
        }
    }

    // =========================================================
// RUNTIME MUTATION VERIFICATION WITH OPTIONAL VALIDATION
// =========================================================

    public VerificationResult verifyMutationEndpoint(
            String projectPath,
            RuntimeEndpointDiscoveryService.EndpointDescriptor endpoint,
            String resourceId,
            boolean validationRequested
    ) {
        return verifyMutationEndpoint(
                projectPath,
                endpoint,
                resourceId,
                validationRequested,
                null
        );
    }

    public VerificationResult verifyMutationEndpoint(
            String projectPath,
            RuntimeEndpointDiscoveryService.EndpointDescriptor endpoint,
            String resourceId,
            boolean validationRequested,
            String validationConstraintHint
    ) {

        VerificationResult result =
                verifyMutationEndpoint(
                        projectPath,
                        endpoint,
                        resourceId
                );

        if (
                !validationRequested
                        || result == null
                        || !result.isSuccess()
                        || endpoint == null
        ) {
            return result;
        }

        String method =
                endpoint.getHttpMethod() == null
                        ? ""
                        : endpoint.getHttpMethod()
                        .trim()
                        .toUpperCase(Locale.ROOT);

        // DELETE has no request body validation flow.
        if (
                !"POST".equals(method)
                        && !"PUT".equals(method)
                        && !"PATCH".equals(method)
        ) {
            return result;
        }

        List<ValidationConstraint> validationConstraints =
                discoverValidationConstraints(
                        projectPath,
                        endpoint.getRequestBodyType()
                );

        System.out.println(
                "===================================="
        );

        System.out.println(
                "RUNTIME VALIDATION CONSTRAINT DISCOVERY"
        );

        System.out.println(
                "HTTP METHOD = "
                        + method
        );

        System.out.println(
                "TARGET ENDPOINT = "
                        + endpoint.getPath()
        );

        System.out.println(
                "REQUEST BODY TYPE = "
                        + endpoint.getRequestBodyType()
        );

        System.out.println(
                "VALIDATION CONSTRAINT COUNT = "
                        + validationConstraints.size()
        );

        for (
                ValidationConstraint constraint
                : validationConstraints
        ) {

            System.out.println(
                    "VALIDATION FIELD = "
                            + constraint.getFieldName()
            );

            System.out.println(
                    "VALIDATION CONSTRAINT = "
                            + constraint.getConstraintName()
            );

            System.out.println(
                    "VALIDATION PARAMETERS = "
                            + constraint.getParameters()
            );
        }

        System.out.println(
                "===================================="
        );

        ValidationConstraint selectedConstraint =
                selectNegativeValidationConstraint(
                        validationConstraints,
                        validationConstraintHint
                );

        if (selectedConstraint == null) {

            return VerificationResult.failed(
                    "Validation testing was explicitly requested, "
                            + "but no safely testable validation constraint "
                            + "was discovered for "
                            + endpoint.getRequestBodyType()
                            + ". Requested constraint hint: "
                            + validationConstraintHint
            );
        }

        System.out.println(
                "VALIDATION CONSTRAINT HINT = "
                        + validationConstraintHint
        );

        System.out.println(
                "SELECTED VALIDATION FIELD = "
                        + selectedConstraint.getFieldName()
        );

        System.out.println(
                "SELECTED VALIDATION CONSTRAINT = "
                        + selectedConstraint.getConstraintName()
        );

        return verifyNegativeValidationRequest(
                projectPath,
                endpoint,
                selectedConstraint,
                result
        );
    }

    // =========================================================
// GENERIC NEGATIVE VALIDATION TEST
// Supports POST / PUT / PATCH
// =========================================================

    private VerificationResult verifyNegativeValidationRequest(
            String projectPath,
            RuntimeEndpointDiscoveryService.EndpointDescriptor endpoint,
            ValidationConstraint constraint,
            VerificationResult successfulResult
    ) {

        Process validationProcess = null;

        String temporaryResourceId = null;

        RuntimeEndpointDiscoveryService.EndpointDescriptor cleanupDeleteEndpoint =
                null;

        String baseUrl = null;

        try {

            if (endpoint == null) {

                return VerificationResult.failed(
                        "Validation endpoint descriptor is null."
                );
            }

            if (constraint == null) {

                return VerificationResult.failed(
                        "Validation constraint is null."
                );
            }

            String method =
                    endpoint.getHttpMethod() == null
                            ? ""
                            : endpoint.getHttpMethod()
                            .trim()
                            .toUpperCase(Locale.ROOT);

            if (
                    !"POST".equals(method)
                            && !"PUT".equals(method)
                            && !"PATCH".equals(method)
            ) {

                return VerificationResult.failed(
                        "Negative validation testing is not supported for HTTP method "
                                + method
                );
            }

            int validationPort =
                    findFreePort();

            baseUrl =
                    "http://localhost:"
                            + validationPort;

            System.out.println(
                    "===================================="
            );

            System.out.println(
                    "NEGATIVE VALIDATION RUNTIME TEST"
            );

            System.out.println(
                    "HTTP METHOD = "
                            + method
            );

            System.out.println(
                    "TARGET ENDPOINT = "
                            + endpoint.getPath()
            );

            System.out.println(
                    "REQUEST BODY TYPE = "
                            + endpoint.getRequestBodyType()
            );

            System.out.println(
                    "ISOLATED VALIDATION PORT = "
                            + validationPort
            );

            System.out.println(
                    "===================================="
            );

            // =================================================
            // NORMAL REQUEST WAS ALREADY VERIFIED
            // =================================================

            System.out.println(
                    "VALIDATION NORMAL REQUEST STATUS = PASSED"
            );

            System.out.println(
                    "VALIDATION NORMAL REQUEST RESULT = "
                            + successfulResult.getOutput()
            );

            // =================================================
            // START FRESH ISOLATED RUNTIME
            // =================================================

            validationProcess =
                    startProject(
                            projectPath,
                            validationPort
                    );

            if (
                    serverStartupFailed(
                            validationProcess,
                            baseUrl
                    )
            ) {

                return VerificationResult.failed(
                        "Validation runtime server did not start "
                                + "on isolated port "
                                + validationPort
                );
            }

            // =================================================
            // POST
            // No temporary resource should be created because
            // the intentionally invalid request must be tested
            // directly against the POST endpoint.
            // =================================================

            if ("POST".equals(method)) {

                String validRequestBody =
                        buildTestRequestBody(
                                projectPath,
                                endpoint,
                                false
                        );

                if (
                        validRequestBody == null
                                || validRequestBody.isBlank()
                ) {

                    return VerificationResult.failed(
                            "Could not generate a valid POST request body "
                                    + "before negative validation testing."
                    );
                }

                String invalidRequestBody =
                        buildInvalidValidationRequestBody(
                                projectPath,
                                endpoint,
                                validRequestBody,
                                constraint
                        );

                if (
                        invalidRequestBody == null
                                || invalidRequestBody.isBlank()
                ) {

                    return VerificationResult.failed(
                            "Could not generate an invalid request body "
                                    + "for validation constraint "
                                    + constraint.getConstraintName()
                    );
                }

                System.out.println(
                        "===================================="
                );

                System.out.println(
                        "VALIDATION FIELD = "
                                + constraint.getFieldName()
                );

                System.out.println(
                        "VALIDATION CONSTRAINT = "
                                + constraint.getConstraintName()
                );

                System.out.println(
                        "INVALID REQUEST BODY = "
                                + invalidRequestBody
                );

                System.out.println(
                        "===================================="
                );

                RuntimeHttpResult invalidResult =
                        executeHttpRequest(
                                baseUrl,
                                endpoint,
                                endpoint.getPath(),
                                invalidRequestBody
                        );

                return evaluateNegativeValidationResult(
                        endpoint,
                        constraint,
                        invalidResult,
                        successfulResult
                );
            }

            // =================================================
            // PUT / PATCH
            // Create a fresh resource first because the actual
            // mutation endpoint requires a real resource ID.
            // =================================================

            RuntimeEndpointDiscoveryService.EndpointDescriptor createEndpoint =
                    findRelatedCreateEndpoint(
                            projectPath,
                            endpoint
                    );

            cleanupDeleteEndpoint =
                    findRelatedDeleteEndpoint(
                            projectPath,
                            endpoint
                    );

            RuntimeEndpointDiscoveryService.EndpointDescriptor relatedGetEndpoint =
                    findRelatedGetByIdEndpoint(
                            projectPath,
                            endpoint
                    );

            if (
                    createEndpoint == null
                            || cleanupDeleteEndpoint == null
                            || relatedGetEndpoint == null
            ) {

                return VerificationResult.failed(
                        "Cannot safely perform negative validation testing "
                                + "for "
                                + method
                                + ". "
                                + "Matching POST create, GET-by-ID and DELETE "
                                + "cleanup endpoints are required."
                );
            }

            System.out.println(
                    "VALIDATION CREATE ENDPOINT = "
                            + createEndpoint.getPath()
            );

            System.out.println(
                    "VALIDATION GET-BY-ID ENDPOINT = "
                            + relatedGetEndpoint.getPath()
            );

            System.out.println(
                    "VALIDATION CLEANUP ENDPOINT = "
                            + cleanupDeleteEndpoint.getPath()
            );

            // =================================================
            // CREATE TEMPORARY RESOURCE
            // =================================================

            String createBody =
                    buildTestRequestBody(
                            projectPath,
                            createEndpoint,
                            false
                    );

            if (
                    createBody == null
                            || createBody.isBlank()
            ) {

                return VerificationResult.failed(
                        "Could not generate a valid request body "
                                + "for temporary resource creation."
                );
            }

            System.out.println(
                    "VALIDATION TEMPORARY CREATE BODY = "
                            + createBody
            );

            RuntimeHttpResult createResult =
                    executeHttpRequest(
                            baseUrl,
                            createEndpoint,
                            createEndpoint.getPath(),
                            createBody
                    );

            if (createResult == null) {

                return VerificationResult.failed(
                        "Temporary resource creation returned no HTTP result."
                );
            }

            System.out.println(
                    "VALIDATION TEMPORARY CREATE STATUS = "
                            + createResult.getStatusCode()
            );

            System.out.println(
                    "VALIDATION TEMPORARY CREATE BODY = "
                            + createResult.getBody()
            );

            if (
                    isFailureStatus(
                            createResult.getStatusCode()
                    )
            ) {

                return VerificationResult.failed(
                        buildHttpFailureMessage(
                                "Temporary resource creation",
                                createEndpoint.getPath(),
                                createResult
                        )
                );
            }

            JsonNode createdJson =
                    parseJsonObject(
                            createResult.getBody()
                    );

            temporaryResourceId =
                    extractResourceId(
                            createdJson,
                            relatedGetEndpoint
                    );

            if (
                    temporaryResourceId == null
                            || temporaryResourceId.isBlank()
            ) {

                return VerificationResult.failed(
                        "Temporary resource was created successfully, "
                                + "but a resource ID could not be extracted.\n"
                                + "Response: "
                                + createResult.getBody()
                );
            }

            System.out.println(
                    "VALIDATION TEMPORARY RESOURCE ID = "
                            + temporaryResourceId
            );

            // =================================================
            // MATERIALIZE ACTUAL PUT / PATCH PATH
            // =================================================

            String concretePath =
                    materializePath(
                            endpoint,
                            temporaryResourceId
                    );

            if (
                    concretePath == null
                            || concretePath.isBlank()
                            || containsUnresolvedPathVariable(
                            concretePath
                    )
            ) {

                return VerificationResult.failed(
                        "Could not safely materialize validation mutation path.\n"
                                + "Endpoint: "
                                + endpoint.getPath()
                                + "\n"
                                + "Resource ID: "
                                + temporaryResourceId
                );
            }

            System.out.println(
                    "VALIDATION CONCRETE ENDPOINT = "
                            + concretePath
            );

            // =================================================
            // BUILD VALID MUTATION BODY
            // =================================================

            String validRequestBody;

            if ("PATCH".equals(method)) {

                String originalPath =
                        materializePath(
                                relatedGetEndpoint,
                                temporaryResourceId
                        );

                if (
                        originalPath == null
                                || originalPath.isBlank()
                                || containsUnresolvedPathVariable(
                                originalPath
                        )
                ) {

                    return VerificationResult.failed(
                            "PATCH original resource path could not "
                                    + "be safely materialized.\n"
                                    + "Path: "
                                    + originalPath
                    );
                }

                RuntimeHttpResult originalGet =
                        getHttpResult(
                                baseUrl + originalPath
                        );

                if (originalGet == null) {

                    return VerificationResult.failed(
                            "PATCH original resource could not "
                                    + "be read back.\n"
                                    + "Endpoint: "
                                    + originalPath
                    );
                }

                if (
                        isFailureStatus(
                                originalGet.getStatusCode()
                        )
                ) {

                    return VerificationResult.failed(
                            buildHttpFailureMessage(
                                    "PATCH original resource GET",
                                    originalPath,
                                    originalGet
                            )
                    );
                }

                JsonNode originalPatchJson =
                        parseJsonObject(
                                originalGet.getBody()
                        );

                if (originalPatchJson == null) {

                    return VerificationResult.failed(
                            "PATCH original resource returned invalid JSON.\n"
                                    + "Response: "
                                    + originalGet.getBody()
                    );
                }

                validRequestBody =
                        buildPatchRequestBody(
                                projectPath,
                                endpoint,
                                originalPatchJson
                        );

                if (
                        validRequestBody == null
                                || validRequestBody.equals("{}")
                ) {

                    return VerificationResult.failed(
                            "PATCH request body could not be generated "
                                    + "from writable fields."
                    );
                }

            } else {

                validRequestBody =
                        buildTestRequestBody(
                                projectPath,
                                endpoint,
                                true
                        );

                if (
                        validRequestBody == null
                                || validRequestBody.isBlank()
                ) {

                    return VerificationResult.failed(
                            "Could not generate a valid PUT request body "
                                    + "before negative validation testing."
                    );
                }
            }

            // =================================================
            // BUILD INVALID BODY
            // =================================================

            String invalidRequestBody =
                    buildInvalidValidationRequestBody(
                            projectPath,
                            endpoint,
                            validRequestBody,
                            constraint
                    );

            if (
                    invalidRequestBody == null
                            || invalidRequestBody.isBlank()
            ) {

                return VerificationResult.failed(
                        "Could not generate an invalid "
                                + method
                                + " request body "
                                + "for validation constraint "
                                + constraint.getConstraintName()
                );
            }

            System.out.println(
                    "===================================="
            );

            System.out.println(
                    "VALIDATION FIELD = "
                            + constraint.getFieldName()
            );

            System.out.println(
                    "VALIDATION CONSTRAINT = "
                            + constraint.getConstraintName()
            );

            System.out.println(
                    "VALID REQUEST BODY = "
                            + validRequestBody
            );

            System.out.println(
                    "INVALID REQUEST BODY = "
                            + invalidRequestBody
            );

            System.out.println(
                    "===================================="
            );

            // =================================================
            // SEND INVALID PUT / PATCH
            // =================================================

            RuntimeHttpResult invalidResult =
                    executeHttpRequest(
                            baseUrl,
                            endpoint,
                            concretePath,
                            invalidRequestBody
                    );

            return evaluateNegativeValidationResult(
                    endpoint,
                    constraint,
                    invalidResult,
                    successfulResult
            );

        } catch (Exception ex) {

            log.error(
                    "Runtime negative validation test failed",
                    ex
            );

            return VerificationResult.failed(
                    "Runtime negative validation test failed: "
                            + ex.getMessage()
            );

        } finally {

            // =================================================
            // CLEANUP ONLY FOR PUT / PATCH
            // =================================================

            if (
                    temporaryResourceId != null
                            && cleanupDeleteEndpoint != null
                            && baseUrl != null
            ) {

                try {

                    String cleanupPath =
                            materializePath(
                                    cleanupDeleteEndpoint,
                                    temporaryResourceId
                            );

                    if (
                            cleanupPath != null
                                    && !cleanupPath.isBlank()
                                    && !containsUnresolvedPathVariable(
                                    cleanupPath
                            )
                    ) {

                        RuntimeHttpResult cleanupResult =
                                executeHttpRequest(
                                        baseUrl,
                                        cleanupDeleteEndpoint,
                                        cleanupPath,
                                        null
                                );

                        if (cleanupResult != null) {

                            System.out.println(
                                    "VALIDATION CLEANUP STATUS = "
                                            + cleanupResult.getStatusCode()
                            );

                            System.out.println(
                                    "VALIDATION CLEANUP BODY = "
                                            + cleanupResult.getBody()
                            );
                        }

                    } else {

                        System.out.println(
                                "VALIDATION CLEANUP SKIPPED = "
                                        + "unresolved cleanup path"
                        );
                    }

                } catch (Exception cleanupException) {

                    log.error(
                            "Negative validation cleanup failed",
                            cleanupException
                    );
                }
            }

            stopProcess(
                    validationProcess
            );
        }
    }

    // =========================================================
// EVALUATE NEGATIVE VALIDATION RESPONSE
// =========================================================

    private VerificationResult evaluateNegativeValidationResult(
            RuntimeEndpointDiscoveryService.EndpointDescriptor endpoint,
            ValidationConstraint constraint,
            RuntimeHttpResult invalidResult,
            VerificationResult successfulResult
    ) {

        if (invalidResult == null) {

            return VerificationResult.failed(
                    "Invalid validation request returned no HTTP result."
            );
        }

        int status =
                invalidResult.getStatusCode();

        String errorResponse =
                invalidResult.getBody();

        System.out.println(
                "INVALID HTTP STATUS = "
                        + status
        );

        System.out.println(
                "INVALID ERROR RESPONSE = "
                        + errorResponse
        );

        // =================================================
        // INVALID REQUEST MUST NOT RETURN 2XX
        // =================================================

        if (
                status >= 200
                        && status < 300
        ) {

            System.out.println(
                    "VALIDATION TEST FAILED = INVALID REQUEST "
                            + "RETURNED 2XX"
            );

            return VerificationResult.failed(
                    "Validation test failed. "
                            + "The intentionally invalid request "
                            + "returned HTTP "
                            + status
                            + " instead of a validation error response.\n"
                            + "Field: "
                            + constraint.getFieldName()
                            + "\n"
                            + "Constraint: "
                            + constraint.getConstraintName()
                            + "\n"
                            + "Response: "
                            + errorResponse
            );
        }

        // =================================================
        // SERVER ERROR
        // =================================================

        if (status >= 500) {

            System.out.println(
                    "VALIDATION TEST FAILED = SERVER ERROR"
            );

            System.out.println(
                    "VALIDATION SERVER ERROR STATUS = "
                            + status
            );

            System.out.println(
                    "VALIDATION SERVER ERROR RESPONSE = "
                            + errorResponse
            );

            return VerificationResult.failed(
                    "Validation test failed because the application "
                            + "returned a server-side HTTP "
                            + status
                            + " while processing the intentionally "
                            + "invalid request.\n"
                            + "Field: "
                            + constraint.getFieldName()
                            + "\n"
                            + "Constraint: "
                            + constraint.getConstraintName()
                            + "\n"
                            + "Response: "
                            + errorResponse
            );
        }

        // =================================================
        // VALIDATION SHOULD USE AN APPROPRIATE CLIENT ERROR
        // 400 Bad Request or 422 Unprocessable Content
        // =================================================

        if (
                status != 400
                        && status != 422
        ) {

            System.out.println(
                    "VALIDATION TEST FAILED = INAPPROPRIATE 4XX STATUS"
            );

            System.out.println(
                    "VALIDATION UNEXPECTED STATUS = "
                            + status
            );

            return VerificationResult.failed(
                    "Validation test failed. "
                            + "Expected HTTP 400 or 422 for the intentionally "
                            + "invalid request, but received HTTP "
                            + status
                            + ".\n"
                            + "Field: "
                            + constraint.getFieldName()
                            + "\n"
                            + "Constraint: "
                            + constraint.getConstraintName()
                            + "\n"
                            + "Response: "
                            + errorResponse
            );
        }

        // =================================================
        // ERROR RESPONSE MUST BE MEANINGFUL
        // =================================================

        if (
                errorResponse == null
                        || errorResponse.isBlank()
        ) {

            return VerificationResult.failed(
                    "Validation test returned HTTP "
                            + status
                            + ", but the error response was empty."
            );
        }

        JsonNode errorJson =
                parseJsonNode(
                        errorResponse
                );

        if (errorJson != null) {

            System.out.println(
                    "VALIDATION ERROR RESPONSE JSON = "
                            + errorJson
            );

        } else {

            System.out.println(
                    "VALIDATION ERROR RESPONSE TEXT = "
                            + errorResponse.trim()
            );
        }

        // =================================================
        // RESPONSE MUST ACTUALLY LOOK LIKE A VALIDATION ERROR
        // =================================================

        if (
                !isMeaningfulValidationErrorResponse(
                        errorResponse,
                        constraint
                )
        ) {

            System.out.println(
                    "VALIDATION TEST FAILED = "
                            + "ERROR RESPONSE IS NOT VALIDATION-SPECIFIC"
            );

            return VerificationResult.failed(
                    "Validation test failed. "
                            + "The application returned HTTP "
                            + status
                            + ", but the error response does not "
                            + "meaningfully identify the validation failure.\n"
                            + "Field: "
                            + constraint.getFieldName()
                            + "\n"
                            + "Constraint: "
                            + constraint.getConstraintName()
                            + "\n"
                            + "Response: "
                            + errorResponse
            );
        }

        return VerificationResult.success(
                "Runtime validation negative test passed.\n"
                        + "Endpoint: "
                        + endpoint.getPath()
                        + "\n"
                        + "Validation field: "
                        + constraint.getFieldName()
                        + "\n"
                        + "Validation constraint: "
                        + constraint.getConstraintName()
                        + "\n"
                        + "Invalid HTTP status: "
                        + status
                        + "\n"
                        + "Error response verified: true",
                successfulResult.getRegressionCase()
        );
    }

    // =========================================================
// VALIDATION ERROR RESPONSE CHECK
// =========================================================

    private boolean isMeaningfulValidationErrorResponse(
            String errorResponse,
            ValidationConstraint constraint
    ) {

        if (
                errorResponse == null
                        || errorResponse.isBlank()
                        || constraint == null
        ) {
            return false;
        }

        String normalizedResponse =
                errorResponse
                        .toLowerCase(Locale.ROOT)
                        .trim();

        String fieldName =
                constraint.getFieldName() == null
                        ? ""
                        : constraint.getFieldName()
                        .toLowerCase(Locale.ROOT);

        String constraintName =
                constraint.getConstraintName() == null
                        ? ""
                        : constraint.getConstraintName()
                        .toLowerCase(Locale.ROOT);

        // Direct field match.
        if (
                !fieldName.isBlank()
                        && normalizedResponse.contains(fieldName)
        ) {
            return true;
        }

        // Direct constraint-name match.
        if (
                !constraintName.isBlank()
                        && normalizedResponse.contains(
                        constraintName
                )
        ) {
            return true;
        }

        // Generic validation terminology.
        List<String> validationIndicators =
                List.of(
                        "validation",
                        "constraint",
                        "invalid",
                        "must not be blank",
                        "must not be null",
                        "must be",
                        "minimum",
                        "maximum",
                        "size",
                        "pattern",
                        "email",
                        "required",
                        "blank"
                );

        for (
                String indicator
                : validationIndicators
        ) {

            if (
                    normalizedResponse.contains(
                            indicator
                    )
            ) {
                return true;
            }
        }

        return false;
    }

    // =========================================================
// SELECT SAFELY TESTABLE VALIDATION CONSTRAINT
// =========================================================
    private ValidationConstraint selectNegativeValidationConstraint(
            List<ValidationConstraint> constraints,
            String validationConstraintHint
    ) {

        if (
                constraints == null
                        || constraints.isEmpty()
        ) {
            return null;
        }

        // First try the constraint explicitly requested by the user.
        if (
                validationConstraintHint != null
                        && !validationConstraintHint.isBlank()
        ) {

            for (
                    ValidationConstraint constraint
                    : constraints
            ) {

                if (
                        constraint != null
                                && validationConstraintHint
                                .equalsIgnoreCase(
                                        constraint.getConstraintName()
                                )
                ) {

                    return constraint;
                }
            }
        }

        // Generic fallback order when no specific constraint
        // was requested or the requested one was not discovered.
        List<String> preferredOrder =
                List.of(
                        "NotBlank",
                        "NotNull",
                        "Email",
                        "Pattern",
                        "Min",
                        "Max",
                        "Size"
                );

        for (
                String preferred
                : preferredOrder
        ) {

            for (
                    ValidationConstraint constraint
                    : constraints
            ) {

                if (
                        constraint != null
                                && preferred.equalsIgnoreCase(
                                constraint.getConstraintName()
                        )
                ) {

                    return constraint;
                }
            }
        }

        return null;
    }

    // =========================================================
// BUILD INVALID VALIDATION REQUEST BODY
// =========================================================

    private String buildInvalidValidationRequestBody(
            String projectPath,
            RuntimeEndpointDiscoveryService.EndpointDescriptor endpoint,
            String validRequestBody,
            ValidationConstraint constraint
    ) {

        if (
                endpoint == null
                        || validRequestBody == null
                        || validRequestBody.isBlank()
                        || constraint == null
        ) {
            return null;
        }

        try {

            JsonNode parsed =
                    parseJsonNode(
                            validRequestBody
                    );

            if (
                    parsed == null
                            || !parsed.isObject()
            ) {
                return null;
            }

            if (!(parsed instanceof tools.jackson.databind.node.ObjectNode invalidBody)) {
                return null;
            }

            String fieldName =
                    constraint.getFieldName();

            String constraintName =
                    constraint.getConstraintName();

            // =================================================
            // NOT NULL
            // =================================================

            if (
                    "NotNull".equalsIgnoreCase(
                            constraintName
                    )
            ) {

                invalidBody.putNull(
                        fieldName
                );

                return invalidBody.toString();
            }

            // =================================================
            // NOT BLANK
            // =================================================

            if (
                    "NotBlank".equalsIgnoreCase(
                            constraintName
                    )
            ) {

                invalidBody.put(
                        fieldName,
                        ""
                );

                return invalidBody.toString();
            }

            // =================================================
            // EMAIL
            // =================================================

            if (
                    "Email".equalsIgnoreCase(
                            constraintName
                    )
            ) {

                invalidBody.put(
                        fieldName,
                        "invalid-email"
                );

                return invalidBody.toString();
            }

            if ("Pattern".equalsIgnoreCase(constraintName)) {

                String invalidPatternValue =
                        buildInvalidPatternValue(
                                constraint.getParameters()
                        );

                if (invalidPatternValue == null) {
                    return null;
                }

                invalidBody.put(
                        fieldName,
                        invalidPatternValue
                );

                return invalidBody.toString();
            }

            String parameter =
                    constraint.getParameters();

            // =================================================
            // MIN
            // =================================================

            if (
                    "Min".equalsIgnoreCase(
                            constraintName
                    )
            ) {

                Long minValue =
                        extractFirstLong(
                                parameter
                        );

                if (minValue == null) {
                    return null;
                }

                long invalidValue =
                        minValue - 1;

                invalidBody.put(
                        fieldName,
                        invalidValue
                );

                return invalidBody.toString();
            }

            // =================================================
            // MAX
            // =================================================

            if (
                    "Max".equalsIgnoreCase(
                            constraintName
                    )
            ) {

                Long maxValue =
                        extractFirstLong(
                                parameter
                        );

                if (maxValue == null) {
                    return null;
                }

                long invalidValue =
                        maxValue + 1;

                invalidBody.put(
                        fieldName,
                        invalidValue
                );

                return invalidBody.toString();
            }

            // =================================================
            // SIZE
            // =================================================

            if (
                    "Size".equalsIgnoreCase(
                            constraintName
                    )
            ) {

                Long minValue =
                        extractNamedLong(
                                parameter,
                                "min"
                        );

                Long maxValue =
                        extractNamedLong(
                                parameter,
                                "max"
                        );

                if (
                        minValue != null
                                && minValue > 0
                ) {

                    invalidBody.put(
                            fieldName,
                            ""
                    );

                    return invalidBody.toString();
                }

                if (maxValue != null) {

                    int invalidLength;

                    if (
                            maxValue
                                    >= Integer.MAX_VALUE
                    ) {

                        invalidLength =
                                Integer.MAX_VALUE;

                    } else {

                        invalidLength =
                                maxValue.intValue()
                                        + 1;
                    }

                    invalidBody.put(
                            fieldName,
                            "X".repeat(
                                    invalidLength
                            )
                    );

                    return invalidBody.toString();
                }

                return null;
            }

            return null;

        } catch (Exception ex) {

            log.error(
                    "Invalid validation request body generation failed",
                    ex
            );

            return null;
        }
    }

    private String buildInvalidPatternValue(
            String parameters
    ) {

        if (parameters == null || parameters.isBlank()) {
            return null;
        }

        String regex = parameters.trim();

        if (
                regex.startsWith("regexp=")
                        || regex.startsWith("regexp :")
                        || regex.startsWith("regexp:")
        ) {
            int separatorIndex =
                    regex.indexOf('=');

            if (separatorIndex < 0) {
                separatorIndex =
                        regex.indexOf(':');
            }

            if (separatorIndex >= 0) {
                regex =
                        regex.substring(
                                separatorIndex + 1
                        ).trim();
            }
        }

        if (
                regex.length() >= 2
                        && regex.startsWith("\"")
                        && regex.endsWith("\"")
        ) {
            regex =
                    regex.substring(
                            1,
                            regex.length() - 1
                    );
        }

        java.util.regex.Pattern compiledPattern;

        try {

            compiledPattern =
                    java.util.regex.Pattern.compile(
                            regex
                    );

        } catch (Exception ex) {

            log.debug(
                    "Pattern validation regex could not be compiled: "
                            + regex,
                    ex
            );

            return null;
        }

        List<String> candidates =
                List.of(
                        "",
                        "invalid",
                        "INVALID",
                        "abc",
                        "ABC",
                        "1234567890",
                        "00000000",
                        "aiforge-invalid",
                        "INVALID_PATTERN_VALUE"
                );

        for (String candidate : candidates) {

            if (
                    !compiledPattern
                            .matcher(candidate)
                            .matches()
            ) {
                return candidate;
            }
        }

        return null;
    }

    // =========================================================
// EXTRACT FIRST NUMBER
// =========================================================

    private Long extractFirstLong(
            String value
    ) {

        if (
                value == null
                        || value.isBlank()
        ) {
            return null;
        }

        Matcher matcher =
                Pattern.compile(
                        "-?\\d+"
                ).matcher(
                        value
                );

        if (!matcher.find()) {
            return null;
        }

        try {

            return Long.parseLong(
                    matcher.group()
            );

        } catch (NumberFormatException ex) {

            return null;
        }
    }

    // =========================================================
// EXTRACT NAMED VALIDATION PARAMETER
// =========================================================

    private Long extractNamedLong(
            String parameters,
            String parameterName
    ) {

        if (
                parameters == null
                        || parameters.isBlank()
                        || parameterName == null
                        || parameterName.isBlank()
        ) {
            return null;
        }

        Matcher matcher =
                Pattern.compile(
                        "(?i)\\b"
                                + Pattern.quote(parameterName)
                                + "\\s*=\\s*(-?\\d+)"
                ).matcher(
                        parameters
                );

        if (!matcher.find()) {
            return null;
        }

        try {

            return Long.parseLong(
                    matcher.group(1)
            );

        } catch (NumberFormatException ex) {

            return null;
        }
    }

    // =========================================================
    // GENERIC MUTATION VERIFICATION
    //
    // POST / PUT / PATCH / DELETE
    //
    // No student-specific endpoint is assumed.
    // A temporary resource is created for safe mutation testing.
    // =========================================================

    public VerificationResult verifyMutationEndpoint(
            String projectPath,
            RuntimeEndpointDiscoveryService.EndpointDescriptor endpoint,
            String requestedResourceId
    ) {

        Process process = null;

        String temporaryResourceId =
                null;

        RuntimeEndpointDiscoveryService.EndpointDescriptor
                cleanupDeleteEndpoint =
                null;

        String baseUrl =
                null;

        try {

            if (
                    endpoint == null
            ) {

                return VerificationResult.failed(
                        "Mutation endpoint descriptor is null."
                );
            }

            String method =
                    endpoint.getHttpMethod()
                            .trim()
                            .toUpperCase(
                                    Locale.ROOT
                            );

            if (
                    !"POST".equals(method)
                            && !"PUT".equals(method)
                            && !"PATCH".equals(method)
                            && !"DELETE".equals(method)
            ) {

                return VerificationResult.failed(
                        "Unsupported mutation method: "
                                + method
                );
            }

            /*
             * Kept in the method signature for compatibility with
             * the existing MultiErrorFixService call.
             *
             * Generic mutation verification itself does not depend
             * on this ID because it creates its own temporary resource.
             */
            System.out.println(
                    "REQUESTED RESOURCE ID = "
                            + requestedResourceId
            );

            int verificationPort =
                    findFreePort();

            baseUrl =
                    "http://localhost:"
                            + verificationPort;

            System.out.println(
                    "===================================="
            );

            System.out.println(
                    "GENERIC RUNTIME MUTATION VERIFICATION"
            );

            System.out.println(
                    "HTTP METHOD = "
                            + method
            );

            System.out.println(
                    "TARGET ENDPOINT = "
                            + endpoint.getPath()
            );

            System.out.println(
                    "REQUEST BODY TYPE = "
                            + endpoint.getRequestBodyType()
            );

            System.out.println(
                    "REQUEST BODY FIELDS = "
                            + endpoint.getRequestBodyFields()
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

                return VerificationResult.failed(
                        "Runtime server did not start on isolated port "
                                + verificationPort
                );
            }

            // =====================================================
            // DISCOVER RELATED GET-BY-ID
            // =====================================================

            RuntimeEndpointDiscoveryService.EndpointDescriptor
                    relatedGetEndpoint =
                    findRelatedGetByIdEndpoint(
                            projectPath,
                            endpoint
                    );

            if (
                    relatedGetEndpoint == null
            ) {

                return VerificationResult.failed(
                        "Could not safely discover a related GET-by-ID endpoint for "
                                + method
                                + " "
                                + endpoint.getPath()
                );
            }

            System.out.println(
                    "RELATED GET-BY-ID ENDPOINT = "
                            + relatedGetEndpoint.getPath()
            );

            // =====================================================
            // POST
            // =====================================================

            if (
                    "POST".equals(method)
            ) {

                cleanupDeleteEndpoint =
                        findRelatedDeleteEndpoint(
                                projectPath,
                                endpoint
                        );

                if (
                        cleanupDeleteEndpoint == null
                ) {

                    return VerificationResult.failed(
                            "POST endpoint was discovered, but no related DELETE endpoint "
                                    + "was found for safe temporary-record cleanup."
                    );
                }

                return verifyPostMutation(
                        projectPath,
                        baseUrl,
                        endpoint,
                        relatedGetEndpoint,
                        cleanupDeleteEndpoint
                );
            }

            // =====================================================
            // FIND SAME-RESOURCE CREATE / DELETE
            // =====================================================

            RuntimeEndpointDiscoveryService.EndpointDescriptor
                    createEndpoint =
                    findRelatedCreateEndpoint(
                            projectPath,
                            endpoint
                    );

            cleanupDeleteEndpoint =
                    findRelatedDeleteEndpoint(
                            projectPath,
                            endpoint
                    );

            if (
                    createEndpoint == null
                            || cleanupDeleteEndpoint == null
            ) {

                return VerificationResult.failed(
                        "Cannot safely test "
                                + method
                                + ". "
                                + "A matching POST create endpoint and matching DELETE "
                                + "cleanup endpoint are required."
                );
            }

            // =====================================================
            // CREATE TEMPORARY RESOURCE
            // =====================================================

            String createBody =
                    buildTestRequestBody(
                            projectPath,
                            createEndpoint,
                            false
                    );

            System.out.println(
                    "TEMPORARY CREATE ENDPOINT = "
                            + createEndpoint.getPath()
            );

            System.out.println(
                    "TEMPORARY CREATE BODY = "
                            + createBody
            );

            RuntimeHttpResult createResult =
                    executeHttpRequest(
                            baseUrl,
                            createEndpoint,
                            createEndpoint.getPath(),
                            createBody
                    );

            if (
                    createResult == null
            ) {

                return VerificationResult.failed(
                        "Temporary POST returned no HTTP result."
                );
            }

            System.out.println(
                    "TEMPORARY POST STATUS = "
                            + createResult.getStatusCode()
            );

            System.out.println(
                    "TEMPORARY POST BODY = "
                            + createResult.getBody()
            );

            if (
                    isFailureStatus(
                            createResult.getStatusCode()
                    )
            ) {

                return VerificationResult.failed(
                        buildHttpFailureMessage(
                                "Temporary POST",
                                createEndpoint.getPath(),
                                createResult
                        )
                );
            }

            JsonNode createdJson =
                    parseJsonObject(
                            createResult.getBody()
                    );

            temporaryResourceId =
                    extractResourceId(
                            createdJson,
                            relatedGetEndpoint
                    );

            if (
                    temporaryResourceId == null
                            || temporaryResourceId.isBlank()
            ) {

                return VerificationResult.failed(
                        "Temporary POST succeeded but a resource ID could not be extracted.\n"
                                + "Response: "
                                + createResult.getBody()
                );
            }

            System.out.println(
                    "TEMPORARY RESOURCE ID = "
                            + temporaryResourceId
            );

            // =====================================================
            // MATERIALIZE MUTATION PATH
            // =====================================================

            String concretePath =
                    materializePath(
                            endpoint,
                            temporaryResourceId
                    );

            if (
                    concretePath == null
                            || concretePath.isBlank()
                            || containsUnresolvedPathVariable(
                            concretePath
                    )
            ) {

                return VerificationResult.failed(
                        "Could not safely materialize mutation endpoint path.\n"
                                + "Endpoint: "
                                + endpoint.getPath()
                                + "\n"
                                + "Resource ID: "
                                + temporaryResourceId
                );
            }

            // =====================================================
            // DELETE
            // =====================================================

            if (
                    "DELETE".equals(method)
            ) {

                RuntimeHttpResult deleteResult =
                        executeHttpRequest(
                                baseUrl,
                                endpoint,
                                concretePath,
                                null
                        );

                if (
                        deleteResult == null
                ) {

                    return VerificationResult.failed(
                            "DELETE endpoint returned no HTTP result.\n"
                                    + "Endpoint: "
                                    + concretePath
                    );
                }

                System.out.println(
                        "DELETE HTTP STATUS = "
                                + deleteResult.getStatusCode()
                );

                System.out.println(
                        "DELETE RESPONSE BODY = "
                                + deleteResult.getBody()
                );

                if (
                        isFailureStatus(
                                deleteResult.getStatusCode()
                        )
                ) {

                    return VerificationResult.failed(
                            buildHttpFailureMessage(
                                    "DELETE endpoint",
                                    concretePath,
                                    deleteResult
                            )
                    );
                }

                String afterDeletePath =
                        materializePath(
                                relatedGetEndpoint,
                                temporaryResourceId
                        );

                if (
                        containsUnresolvedPathVariable(
                                afterDeletePath
                        )
                ) {

                    return VerificationResult.failed(
                            "DELETE succeeded but the related GET-by-ID path "
                                    + "could not be safely materialized.\n"
                                    + "Endpoint: "
                                    + afterDeletePath
                    );
                }

                RuntimeHttpResult afterDelete =
                        getHttpResult(
                                baseUrl
                                        + afterDeletePath
                        );

                if (
                        afterDelete == null
                ) {

                    return VerificationResult.failed(
                            "DELETE succeeded but follow-up GET returned no result."
                                    + "\nEndpoint: "
                                    + afterDeletePath
                    );
                }

                System.out.println(
                        "AFTER DELETE HTTP STATUS = "
                                + afterDelete.getStatusCode()
                );

                int afterDeleteStatus = afterDelete.getStatusCode();

                if ( afterDeleteStatus == 404 || afterDeleteStatus == 410 ) {
                    // Expected absence response: DELETE is verified.
                } else if ( afterDeleteStatus >= 200 && afterDeleteStatus < 300 ) {
                    return VerificationResult.failed(
                            "DELETE returned success, but the temporary resource is still accessible.\n"
                                    + "Resource ID: " + temporaryResourceId + "\n"
                                    + "Follow-up GET status: " + afterDeleteStatus
                    );
                } else if ( afterDeleteStatus >= 500 ) {
                    return VerificationResult.failed(
                            "DELETE returned success, but the follow-up GET failed with a server-side error.\n"
                                    + "Resource ID: " + temporaryResourceId + "\n"
                                    + "Follow-up GET status: " + afterDeleteStatus + "\n"
                                    + "Follow-up GET response: " + afterDelete.getBody()
                    );
                } else {
                    return VerificationResult.failed(
                            "DELETE returned success, but the follow-up GET returned an unexpected status.\n"
                                    + "Resource ID: " + temporaryResourceId + "\n"
                                    + "Follow-up GET status: " + afterDeleteStatus + "\n"
                                    + "Follow-up GET response: " + afterDelete.getBody()
                    );
                }

                String deletedId =
                        temporaryResourceId;


                RuntimeRegressionCase regressionCase =
                        createRegressionCaseWithExpectedFields(
                                "GET",
                                relatedGetEndpoint.getPath(),
                                deletedId,
                                404,
                                new LinkedHashMap<String, String>(),
                                "POST",
                                createEndpoint.getPath(),
                                createBody,
                                "DELETE",
                                endpoint.getPath(),
                                null,
                                null,
                                null
                        );

                temporaryResourceId =
                        null;

                return VerificationResult.success(
                        "Runtime DELETE verification passed.\n"
                                + "Endpoint: " + concretePath + "\n"
                                + "Deleted temporary resource ID: " + deletedId + "\n"
                                + "Follow-up GET returned HTTP " + afterDeleteStatus + ".",
                        regressionCase
                );
            }
    // =====================================================
// PUT / PATCH
// =====================================================

            JsonNode originalPatchJson = null;

            String updateBody;

            if ("PATCH".equals(method)) {

                String originalPath =
                        materializePath(
                                relatedGetEndpoint,
                                temporaryResourceId
                        );

                if (
                        originalPath == null
                                || originalPath.isBlank()
                                || containsUnresolvedPathVariable(
                                originalPath
                        )
                ) {

                    return VerificationResult.failed(
                            "PATCH original resource path could not be safely materialized.\n"
                                    + "Path: "
                                    + originalPath
                    );
                }

                RuntimeHttpResult originalGet =
                        getHttpResult(
                                baseUrl + originalPath
                        );

                if (originalGet == null) {

                    return VerificationResult.failed(
                            "PATCH original resource could not be read back.\n"
                                    + "Endpoint: "
                                    + originalPath
                    );
                }

                if (
                        isFailureStatus(
                                originalGet.getStatusCode()
                        )
                ) {

                    return VerificationResult.failed(
                            buildHttpFailureMessage(
                                    "PATCH original resource GET",
                                    originalPath,
                                    originalGet
                            )
                    );
                }

                originalPatchJson =
                        parseJsonObject(
                                originalGet.getBody()
                        );

                if (originalPatchJson == null) {

                    return VerificationResult.failed(
                            "PATCH original resource returned invalid JSON.\n"
                                    + "Response: "
                                    + originalGet.getBody()
                    );
                }

                updateBody =
                        buildPatchRequestBody(
                                projectPath,
                                endpoint,
                                originalPatchJson
                        );

                if (
                        updateBody == null
                                || updateBody.equals("{}")
                ) {

                    return VerificationResult.failed(
                            "PATCH request body could not be generated from "
                                    + "writable fields."
                    );
                }

            } else {

                updateBody =
                        buildTestRequestBody(
                                projectPath,
                                endpoint,
                                true
                        );
            }

            System.out.println(
                    method
                            + " REQUEST BODY = "
                            + updateBody
            );

            RuntimeHttpResult updateResult =
                    executeHttpRequest(
                            baseUrl,
                            endpoint,
                            concretePath,
                            updateBody
                    );

            if (
                    updateResult == null
            ) {

                return VerificationResult.failed(
                        method
                                + " endpoint returned no HTTP result.\n"
                                + "Endpoint: "
                                + concretePath
                );
            }

            System.out.println(
                    method
                            + " HTTP STATUS = "
                            + updateResult.getStatusCode()
            );

            System.out.println(
                    method
                            + " RESPONSE BODY = "
                            + updateResult.getBody()
            );

            if (
                    isFailureStatus(
                            updateResult.getStatusCode()
                    )
            ) {

                return VerificationResult.failed(
                        buildHttpFailureMessage(
                                method + " endpoint",
                                concretePath,
                                updateResult
                        )
                );
            }

            String updatedPath =
                    materializePath(
                            relatedGetEndpoint,
                            temporaryResourceId
                    );

            if (
                    containsUnresolvedPathVariable(
                            updatedPath
                    )
            ) {

                return VerificationResult.failed(
                        "Updated resource path could not be safely materialized.\n"
                                + "Path: "
                                + updatedPath
                );
            }

            RuntimeHttpResult updatedGet =
                    getHttpResult(
                            baseUrl
                                    + updatedPath
                    );

            if (
                    updatedGet == null
            ) {

                return VerificationResult.failed(
                        "Updated resource could not be read back.\n"
                                + "Endpoint: "
                                + updatedPath
                );
            }

            if (
                    isFailureStatus(
                            updatedGet.getStatusCode()
                    )
            ) {

                return VerificationResult.failed(
                        buildHttpFailureMessage(
                                "Updated resource GET",
                                updatedPath,
                                updatedGet
                        )
                );
            }

            JsonNode updatedJson =
                    parseJsonObject(
                            updatedGet.getBody()
                    );

            if (
                    updatedJson == null
            ) {

                return VerificationResult.failed(
                        "Updated resource returned invalid JSON.\n"
                                + "Response: "
                                + updatedGet.getBody()
                );
            }

            JsonNode updateRequestJson =
                    parseJsonObject(
                            updateBody
                    );

            if (
                    updateRequestJson == null
            ) {

                return VerificationResult.failed(
                        method
                                + " request body could not be parsed."
                );
            }

            int verifiedFields;

            if ("PATCH".equals(method)) {

                verifiedFields =
                        comparePatchFields(
                                method,
                                concretePath,
                                endpoint,
                                updateRequestJson,
                                originalPatchJson,
                                updatedJson
                        );

            } else {

                verifiedFields =
                        compareRequestFields(
                                method,
                                concretePath,
                                endpoint,
                                updateRequestJson,
                                updatedJson
                        );
            }

            if (verifiedFields < 1) {

                return VerificationResult.failed(
                        method
                                + " verification could not verify any writable request fields."
                );
            }


            RuntimeRegressionCase regressionCase =
                    createRegressionCaseWithExpectedFields(
                            "GET",
                            relatedGetEndpoint.getPath(),
                            temporaryResourceId,
                            updatedGet.getStatusCode(),
                            buildRegressionExpectedFields(
                                    updatedJson,
                                    updateBody,
                                    createBody
                            ),
                            "POST",
                            createEndpoint.getPath(),
                            createBody,
                            method,
                            endpoint.getPath(),
                            updateBody,
                            "DELETE",
                            cleanupDeleteEndpoint.getPath()
                    );


            return VerificationResult.success(
                    "Runtime "
                            + method
                            + " verification passed.\n"
                            + "Endpoint: "
                            + concretePath
                            + "\n"
                            + "Temporary resource ID: "
                            + temporaryResourceId
                            + "\n"
                            + "Response status: "
                            + updateResult.getStatusCode()
                            + "\n"
                            + "Fields verified: "
                            + verifiedFields,
                    regressionCase
            );

        } catch (RuntimeVerificationFieldMismatchException ex) {

            return VerificationResult.failed(
                    ex.getMessage()
            );

        } catch (Exception ex) {

            log.error(
                    "Runtime mutation verification failed",
                    ex
            );

            return VerificationResult.failed(
                    "Runtime mutation verification error: "
                            + ex.getMessage()
            );

        } finally {

            if (
                    temporaryResourceId != null
                            && cleanupDeleteEndpoint != null
                            && baseUrl != null
            ) {

                try {

                    String cleanupPath =
                            materializePath(
                                    cleanupDeleteEndpoint,
                                    temporaryResourceId
                            );

                    if (
                            cleanupPath != null
                                    && !cleanupPath.isBlank()
                                    && !containsUnresolvedPathVariable(
                                    cleanupPath
                            )
                    ) {

                        RuntimeHttpResult cleanupResult =
                                executeHttpRequest(
                                        baseUrl,
                                        cleanupDeleteEndpoint,
                                        cleanupPath,
                                        null
                                );

                        if (
                                cleanupResult != null
                        ) {

                            System.out.println(
                                    "RUNTIME CLEANUP STATUS = "
                                            + cleanupResult.getStatusCode()
                            );

                            System.out.println(
                                    "RUNTIME CLEANUP BODY = "
                                            + cleanupResult.getBody()
                            );
                        }

                    } else {

                        System.out.println(
                                "RUNTIME CLEANUP SKIPPED = unresolved cleanup path"
                        );
                    }

                } catch (Exception cleanupException) {

                    log.error(
                            "Runtime cleanup failed",
                            cleanupException
                    );
                }
            }

            stopProcess(
                    process
            );
        }
    }

    // =========================================================
    // POST MUTATION
    // =========================================================

    private VerificationResult verifyPostMutation(
            String projectPath,
            String baseUrl,
            RuntimeEndpointDiscoveryService.EndpointDescriptor endpoint,
            RuntimeEndpointDiscoveryService.EndpointDescriptor relatedGetEndpoint,
            RuntimeEndpointDiscoveryService.EndpointDescriptor cleanupDeleteEndpoint
    ) {

        String createdResourceId =
                null;

        try {

            String requestBody =
                    buildTestRequestBody(
                            projectPath,
                            endpoint,
                            false
                    );

            System.out.println(
                    "POST REQUEST BODY = "
                            + requestBody
            );

            RuntimeHttpResult result =
                    executeHttpRequest(
                            baseUrl,
                            endpoint,
                            endpoint.getPath(),
                            requestBody
                    );

            if (
                    result == null
            ) {

                return VerificationResult.failed(
                        "POST endpoint returned no HTTP result."
                );
            }

            System.out.println(
                    "POST HTTP STATUS = "
                            + result.getStatusCode()
            );

            System.out.println(
                    "POST CONTENT TYPE = "
                            + result.getContentType()
            );

            System.out.println(
                    "POST RESPONSE BODY = "
                            + result.getBody()
            );

            if (
                    isFailureStatus(
                            result.getStatusCode()
                    )
            ) {

                return VerificationResult.failed(
                        buildHttpFailureMessage(
                                "POST endpoint",
                                endpoint.getPath(),
                                result
                        )
                );
            }

            if (
                    result.getBody() == null
                            || result.getBody().isBlank()
            ) {

                return VerificationResult.failed(
                        "POST endpoint returned an empty response."
                );
            }

            JsonNode responseJson =
                    parseJsonObject(
                            result.getBody()
                    );

            if (
                    responseJson == null
            ) {

                return VerificationResult.failed(
                        "POST endpoint returned invalid JSON."
                );
            }

            createdResourceId =
                    extractResourceId(
                            responseJson,
                            relatedGetEndpoint
                    );

            if (
                    createdResourceId == null
                            || createdResourceId.isBlank()
            ) {

                return VerificationResult.failed(
                        "POST succeeded but a generated resource ID "
                                + "could not be extracted.\n"
                                + "Response: "
                                + result.getBody()
                );
            }

            System.out.println(
                    "TEMPORARY RESOURCE ID = "
                            + createdResourceId
            );

            String referencePath =
                    materializePath(
                            relatedGetEndpoint,
                            createdResourceId
                    );

            if (
                    referencePath == null
                            || referencePath.isBlank()
                            || containsUnresolvedPathVariable(
                            referencePath
                    )
            ) {

                return VerificationResult.failed(
                        "Could not safely materialize related GET endpoint.\n"
                                + "Path: "
                                + relatedGetEndpoint.getPath()
                );
            }

            RuntimeHttpResult reference =
                    getHttpResult(
                            baseUrl
                                    + referencePath
                    );

            if (
                    reference == null
                            || isFailureStatus(
                            reference.getStatusCode()
                    )
            ) {

                return VerificationResult.failed(
                        "POST created a resource but related GET-by-ID "
                                + "could not read it back.\n"
                                + "Endpoint: "
                                + referencePath
                );
            }

            JsonNode referenceJson =
                    parseJsonObject(
                            reference.getBody()
                    );

            if (
                    referenceJson == null
            ) {

                return VerificationResult.failed(
                        "POST created a resource but follow-up GET "
                                + "returned invalid JSON."
                );
            }

            JsonNode requestJson =
                    parseJsonObject(
                            requestBody
                    );

            if (
                    requestJson == null
            ) {

                return VerificationResult.failed(
                        "POST request body could not be parsed "
                                + "for field verification."
                );
            }

            int verifiedFields =
                    compareRequestFields(
                            "POST",
                            endpoint.getPath(),
                            endpoint,
                            requestJson,
                            referenceJson
                    );

            if (
                    verifiedFields < 1
            ) {

                return VerificationResult.failed(
                        "POST verification could not verify any "
                                + "writable request fields."
                );
            }


            return VerificationResult.success(
                    "Runtime POST verification passed.\n"
                            + "Endpoint: "
                            + endpoint.getPath()
                            + "\n"
                            + "HTTP status: "
                            + result.getStatusCode()
                            + "\n"
                            + "Created temporary resource ID: "
                            + createdResourceId
                            + "\n"
                            + "Follow-up GET status: "
                            + reference.getStatusCode()
                            + "\n"
                            + "Fields verified: "
                            + verifiedFields,
                    createRegressionCaseWithExpectedFields(
                            "GET",
                            relatedGetEndpoint.getPath(),
                            createdResourceId,
                            reference.getStatusCode(),
                            buildRegressionExpectedFields(
                                    referenceJson,
                                    requestBody
                            ),
                            "POST",
                            endpoint.getPath(),
                            requestBody,
                            null,
                            null,
                            null,
                            "DELETE",
                            cleanupDeleteEndpoint.getPath()
                    )
            );

        } catch (RuntimeVerificationFieldMismatchException ex) {

            return VerificationResult.failed(
                    ex.getMessage()
            );

        } catch (Exception ex) {

            log.error(
                    "Runtime POST verification failed",
                    ex
            );

            return VerificationResult.failed(
                    "Runtime POST verification error: "
                            + ex.getMessage()
            );

        } finally {

            if (
                    createdResourceId != null
                            && cleanupDeleteEndpoint != null
            ) {

                try {

                    String cleanupPath =
                            materializePath(
                                    cleanupDeleteEndpoint,
                                    createdResourceId
                            );

                    if (
                            cleanupPath == null
                                    || containsUnresolvedPathVariable(
                                    cleanupPath
                            )
                    ) {

                        System.out.println(
                                "RUNTIME CLEANUP FAILED = Could not materialize cleanup path."
                        );

                    } else {

                        RuntimeHttpResult cleanupResult =
                                executeHttpRequest(
                                        baseUrl,
                                        cleanupDeleteEndpoint,
                                        cleanupPath,
                                        null
                                );

                        if (
                                cleanupResult != null
                        ) {

                            System.out.println(
                                    "RUNTIME CLEANUP STATUS = "
                                            + cleanupResult.getStatusCode()
                            );

                            System.out.println(
                                    "RUNTIME CLEANUP BODY = "
                                            + cleanupResult.getBody()
                            );
                        }
                    }

                } catch (Exception cleanupException) {

                    log.error(
                            "Runtime POST cleanup failed",
                            cleanupException
                    );
                }
            }
        }
    }

    private boolean isDirectGetByIdEndpoint(
            RuntimeEndpointDiscoveryService.EndpointDescriptor endpoint
    ) {

        if (
                endpoint == null
                        || !"GET".equalsIgnoreCase(
                        endpoint.getHttpMethod()
                )
        ) {

            return false;
        }

        String path =
                normalizePathTemplate(
                        endpoint.getPath()
                );

        String[] segments =
                splitPath(
                        path
                );

        if (
                segments.length == 0
        ) {

            return false;
        }

        return isPathVariable(
                segments[
                        segments.length - 1
                        ]
        );
    }

    // =========================================================
    // RELATED GET-BY-ID DISCOVERY
    // =========================================================

    private RuntimeEndpointDiscoveryService.EndpointDescriptor
    findRelatedGetByIdEndpoint(
            String projectPath,
            RuntimeEndpointDiscoveryService.EndpointDescriptor sourceEndpoint
    ) {

        if (
                projectPath == null
                        || projectPath.isBlank()
                        || sourceEndpoint == null
        ) {

            return null;
        }

        List<
                RuntimeEndpointDiscoveryService.EndpointDescriptor
                > endpoints =
                runtimeEndpointDiscoveryService
                        .discoverEndpoints(
                                projectPath
                        );

        if (
                endpoints == null
                        || endpoints.isEmpty()
        ) {

            return null;
        }

        String sourceMethod =
                sourceEndpoint.getHttpMethod() == null
                        ? ""
                        : sourceEndpoint.getHttpMethod()
                        .trim()
                        .toUpperCase(
                                Locale.ROOT
                        );

        String sourcePath =
                normalizePathTemplate(
                        sourceEndpoint.getPath()
                );

        String[] sourceSegments =
                splitPath(
                        sourcePath
                );

        RuntimeEndpointDiscoveryService.EndpointDescriptor
                bestCandidate =
                null;

        int bestScore =
                Integer.MIN_VALUE;

        for (
                RuntimeEndpointDiscoveryService.EndpointDescriptor candidate :
                endpoints
        ) {

            if (
                    candidate == null
                            || !"GET".equalsIgnoreCase(
                            candidate.getHttpMethod()
                    )
            ) {

                continue;
            }

            String candidatePath =
                    normalizePathTemplate(
                            candidate.getPath()
                    );

            String[] candidateSegments =
                    splitPath(
                            candidatePath
                    );

            if (
                    candidateSegments.length == 0
            ) {

                continue;
            }

            int score =
                    Integer.MIN_VALUE;

            // =====================================================
            // CASE 1:
            // PUT /products/{id}
            // PATCH /products/{id}
            // DELETE /products/{id}
            //
            // GET /products/{id}
            // =====================================================

            if (
                    "PUT".equals(sourceMethod)
                            || "PATCH".equals(sourceMethod)
                            || "DELETE".equals(sourceMethod)
            ) {

                if (
                        sourcePath.equalsIgnoreCase(
                                candidatePath
                        )
                                && candidateSegments.length > 0
                                && isPathVariable(
                                candidateSegments[
                                        candidateSegments.length - 1
                                        ]
                        )
                ) {

                    score =
                            1200;
                }
            }

            // =====================================================
            // CASE 2:
            // GET /students/{id}/card
            //
            // GET /students/{id}
            //
            // GET /students/{id}/phone
            // -> GET /students/{id}
            //
            // Generic direct-parent resource lookup.
            // =====================================================

            if (
                    "GET".equals(sourceMethod)
                            && candidateSegments.length <= sourceSegments.length
                            && candidateSegments.length > 0
                            && isPathVariable(
                            candidateSegments[
                                    candidateSegments.length - 1
                                    ]
                    )
            ) {

                boolean directParentMatch =
                        isPathTemplatePrefix(
                                candidateSegments,
                                sourceSegments
                        );

                if (
                        directParentMatch
                ) {

                    int distance =
                            sourceSegments.length
                                    - candidateSegments.length;

                    int parentScore =
                            1000
                                    - (
                                    distance * 100
                            );

                    score =
                            Math.max(
                                    score,
                                    parentScore
                            );
                }
            }

            // =====================================================
            // CASE 3:
            // POST /customers
            //
            // GET /customers/{id}
            //
            // POST /customers/{customerId}/orders
            //
            // GET /customers/{customerId}/orders/{orderId}
            // =====================================================

            if (
                    "POST".equals(sourceMethod)
                            && candidateSegments.length
                            == sourceSegments.length + 1
                            && isPathVariable(
                            candidateSegments[
                                    candidateSegments.length - 1
                                    ]
                    )
            ) {

                boolean createReadBackMatch =
                        isPathTemplatePrefix(
                                sourceSegments,
                                candidateSegments
                        );

                if (
                        createReadBackMatch
                ) {

                    score =
                            Math.max(
                                    score,
                                    1100
                            );
                }
            }

            // =====================================================
            // CASE 4:
            // Exact normalized route fallback.
            //
            // Useful for unusual endpoint combinations.
            // =====================================================

            if (
                    sourcePath.equalsIgnoreCase(
                            candidatePath
                    )
            ) {

                score =
                        Math.max(
                                score,
                                900
                        );
            }

            if (
                    score > bestScore
            ) {

                bestScore =
                        score;

                bestCandidate =
                        candidate;
            }
        }

        if (
                bestCandidate != null
                        && bestScore != Integer.MIN_VALUE
        ) {

            System.out.println(
                    "RELATED GET ENDPOINT FOUND"
            );

            System.out.println(
                    "SOURCE = "
                            + sourceEndpoint.getHttpMethod()
                            + " "
                            + sourceEndpoint.getPath()
            );

            System.out.println(
                    "RELATED GET = GET "
                            + bestCandidate.getPath()
            );

            System.out.println(
                    "RELATED GET MATCH SCORE = "
                            + bestScore
            );

            return bestCandidate;
        }

        System.out.println(
                "RELATED GET ENDPOINT NOT FOUND"
        );

        System.out.println(
                "SOURCE METHOD = "
                        + sourceMethod
        );

        System.out.println(
                "SOURCE PATH = "
                        + sourcePath
        );

        return null;
    }

    private boolean isPathTemplatePrefix(
            String[] prefix,
            String[] full
    ) {

        if (
                prefix == null
                        || full == null
                        || prefix.length > full.length
        ) {

            return false;
        }

        for (
                int index = 0;
                index < prefix.length;
                index++
        ) {

            String prefixSegment =
                    prefix[index];

            String fullSegment =
                    full[index];

            if (
                    isPathVariable(
                            prefixSegment
                    )
                            || isPathVariable(
                            fullSegment
                    )
            ) {

                continue;
            }

            if (
                    !prefixSegment.equalsIgnoreCase(
                            fullSegment
                    )
            ) {

                return false;
            }
        }

        return true;
    }

    // =========================================================
    // RELATED CREATE ENDPOINT
    // =========================================================

    private RuntimeEndpointDiscoveryService.EndpointDescriptor
    findRelatedCreateEndpoint(
            String projectPath,
            RuntimeEndpointDiscoveryService.EndpointDescriptor mutationEndpoint
    ) {

        if (
                projectPath == null
                        || projectPath.isBlank()
                        || mutationEndpoint == null
        ) {

            return null;
        }

        List<
                RuntimeEndpointDiscoveryService.EndpointDescriptor
                > endpoints =
                runtimeEndpointDiscoveryService
                        .discoverEndpoints(
                                projectPath
                        );

        if (
                endpoints == null
                        || endpoints.isEmpty()
        ) {

            return null;
        }

        String mutationPath =
                normalizePathTemplate(
                        mutationEndpoint.getPath()
                );

        String mutationFamily =
                resourceFamilyPath(
                        mutationPath
                );

        RuntimeEndpointDiscoveryService.EndpointDescriptor
                bestCandidate =
                null;

        int bestScore =
                Integer.MIN_VALUE;

        for (
                RuntimeEndpointDiscoveryService.EndpointDescriptor candidate :
                endpoints
        ) {

            if (
                    candidate == null
                            || !"POST".equalsIgnoreCase(
                            candidate.getHttpMethod()
                    )
            ) {

                continue;
            }

            String candidatePath =
                    normalizePathTemplate(
                            candidate.getPath()
                    );

            String candidateFamily =
                    resourceFamilyPath(
                            candidatePath
                    );

            if (
                    !mutationFamily.equalsIgnoreCase(
                            candidateFamily
                    )
            ) {
                continue;
            }

            int score =
                    scoreSameResourceFamily(
                            mutationFamily,
                            candidateFamily,
                            candidatePath
                    );

            if (
                    score > bestScore
            ) {

                bestScore =
                        score;

                bestCandidate =
                        candidate;
            }
        }

        return bestCandidate;
    }
// =========================================================
// RELATED DELETE ENDPOINT
// =========================================================

    private RuntimeEndpointDiscoveryService.EndpointDescriptor
    findRelatedDeleteEndpoint(
            String projectPath,
            RuntimeEndpointDiscoveryService.EndpointDescriptor sourceEndpoint
    ) {

        if (
                projectPath == null
                        || projectPath.isBlank()
                        || sourceEndpoint == null
        ) {

            return null;
        }

        List<
                RuntimeEndpointDiscoveryService.EndpointDescriptor
                > endpoints =
                runtimeEndpointDiscoveryService
                        .discoverEndpoints(
                                projectPath
                        );

        if (
                endpoints == null
                        || endpoints.isEmpty()
        ) {

            return null;
        }

        String sourcePath =
                normalizePathTemplate(
                        sourceEndpoint.getPath()
                );

        RuntimeEndpointDiscoveryService.EndpointDescriptor
                bestCandidate =
                null;

        int bestScore =
                Integer.MIN_VALUE;

        for (
                RuntimeEndpointDiscoveryService.EndpointDescriptor candidate :
                endpoints
        ) {

            if (
                    candidate == null
                            || !"DELETE".equalsIgnoreCase(
                            candidate.getHttpMethod()
                    )
            ) {

                continue;
            }

            String candidatePath =
                    normalizePathTemplate(
                            candidate.getPath()
                    );

            String candidateFamily =
                    resourceFamilyPath(
                            candidatePath
                    );

            if (
                    !resourceFamilyPath(
                            sourcePath
                    ).equalsIgnoreCase(
                            candidateFamily
                    )
            ) {

                continue;
            }

            int score =
                    scoreSameResourceFamily(
                            resourceFamilyPath(
                                    sourcePath
                            ),
                            candidateFamily,
                            candidatePath
                    );

            if (
                    score > bestScore
            ) {

                bestScore =
                        score;

                bestCandidate =
                        candidate;
            }
        }

        return bestCandidate;
    }
    // =========================================================
    // SAME RESOURCE FAMILY SCORE
    // =========================================================

    private int scoreSameResourceFamily(
            String sourceFamily,
            String candidateFamily,
            String candidatePath
    ) {

        if (
                sourceFamily == null
                        || candidateFamily == null
        ) {

            return Integer.MIN_VALUE;
        }

        if (
                sourceFamily.equalsIgnoreCase(
                        candidateFamily
                )
        ) {

            int score =
                    100;

            if (
                    countPathVariables(
                            candidatePath
                    ) == 1
            ) {

                score += 20;
            }

            return score;
        }

        String[] sourceSegments =
                splitPath(
                        sourceFamily
                );

        String[] candidateSegments =
                splitPath(
                        candidateFamily
                );

        int common =
                commonPrefixLength(
                        sourceSegments,
                        candidateSegments
                );

        return common * 10;
    }

    // =========================================================
    // SCORE RELATED GET
    // =========================================================

    private int scoreRelatedGetCandidate(
            String sourcePath,
            String sourceFamily,
            String candidatePath,
            String candidateFamily
    ) {

        int score =
                scoreSameResourceFamily(
                        sourceFamily,
                        candidateFamily,
                        candidatePath
                );

        if (
                score == Integer.MIN_VALUE
        ) {

            return score;
        }

        String[] sourceSegments =
                splitPath(
                        sourcePath
                );

        String[] candidateSegments =
                splitPath(
                        candidatePath
                );

        int common =
                commonPrefixLength(
                        sourceSegments,
                        candidateSegments
                );

        score +=
                common * 5;

        if (
                countPathVariables(
                        candidatePath
                ) == 1
        ) {

            score += 20;
        }

        if (
                Math.abs(
                        sourceSegments.length
                                - candidateSegments.length
                ) <= 1
        ) {

            score += 15;
        }

        if (
                normalizePathTemplate(
                        sourcePath
                ).equalsIgnoreCase(
                        normalizePathTemplate(
                                candidatePath
                        )
                )
        ) {

            score += 100;
        }

        return score;
    }


    // =========================================================
// GENERIC PARENT COLLECTION CREATE ENDPOINT
//
// Example:
// /products/{id}/price
//        ↓
// /products
//        ↓
// POST /products
//
// Only used when the target has exactly ONE path variable.
// This prevents guessing parent IDs for nested resources.
// =========================================================

    private RuntimeEndpointDiscoveryService.EndpointDescriptor
    findParentCollectionCreateEndpoint(
            String projectPath,
            RuntimeEndpointDiscoveryService.EndpointDescriptor targetDescriptor
    ) {

        if (
                projectPath == null
                        || projectPath.isBlank()
                        || targetDescriptor == null
                        || targetDescriptor.getPath() == null
                        || targetDescriptor.getPathVariables() == null
                        || targetDescriptor.getPathVariables().size() != 1
        ) {
            return null;
        }

        String targetPath =
                cleanEndpointPath(
                        targetDescriptor.getPath()
                );

        String variable =
                targetDescriptor.getPathVariables()
                        .get(0);

        if (
                variable == null
                        || variable.isBlank()
        ) {
            return null;
        }

        String variableToken =
                "{"
                        + variable
                        + "}";

        int variableIndex =
                targetPath.indexOf(
                        variableToken
                );

        if (
                variableIndex <= 0
        ) {
            return null;
        }

        String collectionPath =
                targetPath.substring(
                        0,
                        variableIndex
                );

        collectionPath =
                cleanEndpointPath(
                        collectionPath
                );

        if (
                collectionPath.isBlank()
                        || "/".equals(collectionPath)
        ) {
            return null;
        }

        RuntimeEndpointDiscoveryService.EndpointDescriptor
                createEndpoint =
                runtimeEndpointDiscoveryService.resolveEndpoint(
                        projectPath,
                        "POST",
                        collectionPath
                );

        if (
                createEndpoint != null
        ) {
            System.out.println(
                    "GENERIC PARENT CREATE ENDPOINT = "
                            + createEndpoint.getPath()
            );
        }

        return createEndpoint;
    }


// =========================================================
// GENERIC PARENT COLLECTION DELETE ENDPOINT
//
// Example:
// /products/{id}/price
//        ↓
// DELETE /products/{id}
//
// Only used when the target has exactly ONE path variable.
// =========================================================

    private RuntimeEndpointDiscoveryService.EndpointDescriptor
    findParentCollectionDeleteEndpoint(
            String projectPath,
            RuntimeEndpointDiscoveryService.EndpointDescriptor targetDescriptor
    ) {

        if (
                projectPath == null
                        || projectPath.isBlank()
                        || targetDescriptor == null
                        || targetDescriptor.getPath() == null
                        || targetDescriptor.getPathVariables() == null
                        || targetDescriptor.getPathVariables().size() != 1
        ) {
            return null;
        }

        String targetPath =
                cleanEndpointPath(
                        targetDescriptor.getPath()
                );

        String variable =
                targetDescriptor.getPathVariables()
                        .get(0);

        if (
                variable == null
                        || variable.isBlank()
        ) {
            return null;
        }

        String variableToken =
                "{"
                        + variable
                        + "}";

        int variableIndex =
                targetPath.indexOf(
                        variableToken
                );

        if (
                variableIndex <= 0
        ) {
            return null;
        }

        String collectionPath =
                targetPath.substring(
                        0,
                        variableIndex
                );

        collectionPath =
                cleanEndpointPath(
                        collectionPath
                );

        if (
                collectionPath.isBlank()
                        || "/".equals(collectionPath)
        ) {
            return null;
        }

        String deletePath =
                collectionPath
                        + "/"
                        + variableToken;

        RuntimeEndpointDiscoveryService.EndpointDescriptor
                deleteEndpoint =
                runtimeEndpointDiscoveryService.resolveEndpoint(
                        projectPath,
                        "DELETE",
                        deletePath
                );

        if (
                deleteEndpoint != null
        ) {
            System.out.println(
                    "GENERIC PARENT DELETE ENDPOINT = "
                            + deleteEndpoint.getPath()
            );
        }

        return deleteEndpoint;
    }

    // =========================================================
    // RESOURCE FAMILY PATH
    // =========================================================

    private String resourceFamilyPath(
            String path
    ) {

        String normalized =
                normalizePathTemplate(
                        path
                );

        String[] segments =
                splitPath(
                        normalized
                );

        if (
                segments.length == 0
        ) {

            return "/";
        }

        String lastSegment =
                segments[
                        segments.length - 1
                        ];

        if (
                isPathVariable(
                        lastSegment
                )
        ) {

            StringBuilder builder =
                    new StringBuilder();

            for (
                    int i = 0;
                    i < segments.length - 1;
                    i++
            ) {

                builder.append(
                                "/"
                        )
                        .append(
                                segments[i]
                        );
            }

            if (
                    builder.isEmpty()
            ) {

                return "/";
            }

            return builder.toString();
        }

        return normalized;
    }



    // =========================================================
    // REQUEST BODY GENERATION
    // =========================================================

    private String buildTestRequestBody(
            String projectPath,
            RuntimeEndpointDiscoveryService.EndpointDescriptor endpoint,
            boolean updateMode
    ) {

        if (
                endpoint == null
                        || endpoint.getRequestBodyFields() == null
                        || endpoint.getRequestBodyFields().isEmpty()
        ) {

            return "{}";
        }

        Map<String, String> fieldTypes =
                discoverRequestBodyFieldTypes(
                        projectPath,
                        endpoint.getRequestBodyType()
                );

        StringBuilder json =
                new StringBuilder();

        json.append(
                "{"
        );

        boolean first =
                true;

        for (
                String field :
                endpoint.getRequestBodyFields()
        ) {

            if (
                    field == null
                            || field.isBlank()
            ) {

                continue;
            }

            if (
                    shouldSkipRequestField(
                            field
                    )
            ) {

                continue;
            }

            String fieldType =
                    fieldTypes.get(
                            field
                    );

            System.out.println(
                    "REQUEST BODY FIELD TYPE RESOLVED = "
                            + field
                            + " -> "
                            + fieldType
            );

            String value =
                    generateMutationValue(
                            field,
                            fieldType,
                            updateMode
                    );

            if (
                    value == null
            ) {

                continue;
            }

            if (
                    !first
            ) {

                json.append(
                        ","
                );
            }

            json.append(
                            "\""
                    )
                    .append(
                            escapeJson(
                                    field
                            )
                    )
                    .append(
                            "\":"
                    )
                    .append(
                            value
                    );

            first =
                    false;
        }

        json.append(
                "}"
        );

        return json.toString();
    }

    // =========================================================
// PATCH REQUEST BODY GENERATION
// =========================================================

    private String buildPatchRequestBody(
            String projectPath,
            RuntimeEndpointDiscoveryService.EndpointDescriptor endpoint,
            JsonNode originalJson
    ) {

        if (
                endpoint == null
                        || endpoint.getRequestBodyFields() == null
                        || endpoint.getRequestBodyFields().isEmpty()
        ) {

            return "{}";
        }

        Map<String, String> fieldTypes =
                discoverRequestBodyFieldTypes(
                        projectPath,
                        endpoint.getRequestBodyType()
                );

        for (
                String field :
                endpoint.getRequestBodyFields()
        ) {

            if (
                    field == null
                            || field.isBlank()
                            || shouldSkipRequestField(field)
            ) {

                continue;
            }

            String fieldType =
                    fieldTypes.get(field);

            String value =
                    generateMutationValue(
                            field,
                            fieldType,
                            true
                    );

            if (value == null) {
                continue;
            }

            String candidateJson =
                    "{"
                            + "\""
                            + escapeJson(field)
                            + "\":"
                            + value
                            + "}";

            JsonNode candidateObject =
                    parseJsonObject(
                            candidateJson
                    );

            if (candidateObject == null) {
                continue;
            }

            JsonNode candidateValue =
                    candidateObject.get(
                            field
                    );

            JsonNode originalValue =
                    originalJson == null
                            ? null
                            : originalJson.get(
                            field
                    );

            if (
                    originalValue == null
                            || candidateValue == null
                            || !originalValue.equals(
                            candidateValue
                    )
            ) {

                return candidateJson;
            }
        }

        return "{}";
    }

    // =========================================================
    // DISCOVER REQUEST BODY FIELD TYPES
    // =========================================================

    private Map<String, String> discoverRequestBodyFieldTypes(
            String projectPath,
            String requestBodyType
    ) {

        Map<String, String> result =
                new HashMap<>();

        if (
                projectPath == null
                        || projectPath.isBlank()
                        || requestBodyType == null
                        || requestBodyType.isBlank()
        ) {

            return result;
        }

        String simpleType =
                requestBodyType
                        .replaceAll(
                                "<.*>",
                                ""
                        )
                        .trim();

        Path root =
                Paths.get(
                                projectPath
                        )
                        .toAbsolutePath()
                        .normalize();

        if (
                !Files.exists(
                        root
                )
        ) {

            return result;
        }

        try (
                java.util.stream.Stream<Path> files =
                        Files.walk(
                                root
                        )
        ) {

            Path sourceFile =
                    files
                            .filter(
                                    Files::isRegularFile
                            )
                            .filter(
                                    path ->
                                            path.getFileName()
                                                    .toString()
                                                    .equals(
                                                            simpleType
                                                                    + ".java"
                                                    )
                            )
                            .findFirst()
                            .orElse(
                                    null
                            );

            if (
                    sourceFile == null
            ) {

                return result;
            }

            String source =
                    Files.readString(
                            sourceFile
                    );

            String[] lines =
                    source.split(
                            "\\R"
                    );

            Pattern fieldPattern =
                    Pattern.compile(
                            "^\\s*(?:public|protected|private)?\\s*"
                                    + "(?:static\\s+)?"
                                    + "(?:final\\s+)?"
                                    + "([A-Za-z_$][A-Za-z0-9_$<>, ?\\[\\].]*)"
                                    + "\\s+"
                                    + "([A-Za-z_$][A-Za-z0-9_$]*)"
                                    + "\\s*(?:=.*)?;\\s*$"
                    );

            for (String line : lines) {

                String trimmedLine = line.trim();

                if (trimmedLine.startsWith("return ")) {
                    continue;
                }

                Matcher matcher = fieldPattern.matcher(line);

                if (matcher.find()) {

                    String type = matcher.group(1).trim();

                    String field = matcher.group(2).trim();

                    result.put(field, type);
                }
            }

        } catch (Exception ex) {

            log.error(
                    "Request body field type discovery failed",
                    ex
            );
        }

        return result;
    }

    // =========================================================
// DISCOVER VALIDATION CONSTRAINTS
// =========================================================

    private List<ValidationConstraint> discoverValidationConstraints(
            String projectPath,
            String requestBodyType
    ) {

        List<ValidationConstraint> result =
                new ArrayList<>();

        if (
                projectPath == null
                        || projectPath.isBlank()
                        || requestBodyType == null
                        || requestBodyType.isBlank()
        ) {
            return result;
        }

        String simpleType =
                requestBodyType
                        .replaceAll("<.*>", "")
                        .trim();

        Path root =
                Paths.get(projectPath)
                        .toAbsolutePath()
                        .normalize();

        if (!Files.exists(root)) {
            return result;
        }

        try (
                java.util.stream.Stream<Path> files =
                        Files.walk(root)
        ) {

            Path sourceFile =
                    files
                            .filter(Files::isRegularFile)
                            .filter(
                                    path ->
                                            path.getFileName()
                                                    .toString()
                                                    .equals(
                                                            simpleType
                                                                    + ".java"
                                                    )
                            )
                            .findFirst()
                            .orElse(null);

            if (sourceFile == null) {
                return result;
            }

            String source =
                    Files.readString(sourceFile);

            String[] lines =
                    source.split("\\R");

            Pattern fieldPattern =
                    Pattern.compile(
                            "^(?:public|protected|private)?\\s*"
                                    + "(?:static\\s+)?"
                                    + "(?:final\\s+)?"
                                    + "([A-Za-z_$][A-Za-z0-9_$<>, ?\\[\\].]*)"
                                    + "\\s+"
                                    + "([A-Za-z_$][A-Za-z0-9_$]*)"
                                    + "\\s*(?:=.*)?;\\s*$"
                    );

            Pattern validationAnnotationPattern =
                    Pattern.compile(
                            "@(NotNull|NotBlank|Min|Max|Size|Email|Pattern)"
                                    + "\\s*(\\([^)]*\\))?",
                            Pattern.CASE_INSENSITIVE
                    );

            List<String> pendingAnnotations =
                    new ArrayList<>();

            for (String line : lines) {

                String trimmedLine =
                        line.trim();

                if (
                        trimmedLine.isBlank()
                                || trimmedLine.startsWith("//")
                                || trimmedLine.startsWith("/*")
                                || trimmedLine.startsWith("*")
                ) {
                    continue;
                }

                Matcher annotationMatcher =
                        validationAnnotationPattern.matcher(
                                trimmedLine
                        );

                boolean hasValidationAnnotation =
                        annotationMatcher.find();

                if (trimmedLine.startsWith("@")) {

                    if (hasValidationAnnotation) {
                        pendingAnnotations.add(
                                trimmedLine
                        );
                    }

                    continue;
                }

                Matcher fieldMatcher =
                        fieldPattern.matcher(
                                trimmedLine
                        );

                if (!fieldMatcher.find()) {
                    pendingAnnotations.clear();
                    continue;
                }

                String fieldName =
                        fieldMatcher.group(2);

                if (
                        fieldName == null
                                || fieldName.isBlank()
                ) {
                    pendingAnnotations.clear();
                    continue;
                }

                for (
                        String annotation
                        : pendingAnnotations
                ) {

                    Matcher matcher =
                            validationAnnotationPattern.matcher(
                                    annotation
                            );

                    while (matcher.find()) {

                        String constraintName =
                                matcher.group(1);

                        String parameters =
                                matcher.group(2);

                        if (
                                parameters == null
                                        || parameters.isBlank()
                        ) {
                            parameters = "";
                        } else {
                            parameters =
                                    parameters
                                            .substring(
                                                    1,
                                                    parameters.length() - 1
                                            )
                                            .trim();
                        }

                        result.add(
                                new ValidationConstraint(
                                        fieldName,
                                        constraintName,
                                        parameters
                                )
                        );
                    }
                }

                pendingAnnotations.clear();

                if (trimmedLine.contains("@")) {

                    Matcher inlineMatcher =
                            validationAnnotationPattern.matcher(
                                    trimmedLine
                            );

                    while (inlineMatcher.find()) {

                        String constraintName =
                                inlineMatcher.group(1);

                        String parameters =
                                inlineMatcher.group(2);

                        if (
                                parameters == null
                                        || parameters.isBlank()
                        ) {
                            parameters = "";
                        } else {
                            parameters =
                                    parameters
                                            .substring(
                                                    1,
                                                    parameters.length() - 1
                                            )
                                            .trim();
                        }

                        boolean alreadyAdded =
                                result.stream()
                                        .anyMatch(
                                                existing ->
                                                        existing.getFieldName()
                                                                .equals(fieldName)
                                                                && existing
                                                                .getConstraintName()
                                                                .equalsIgnoreCase(
                                                                        constraintName
                                                                )
                                        );

                        if (!alreadyAdded) {

                            result.add(
                                    new ValidationConstraint(
                                            fieldName,
                                            constraintName,
                                            parameters
                                    )
                            );
                        }
                    }
                }
            }

        } catch (Exception ex) {

            log.error(
                    "Validation constraint discovery failed",
                    ex
            );
        }

        // =========================================================
// DISCOVER MANUAL VALIDATION RULES
// =========================================================

        result.addAll(
                discoverManualValidationConstraints(
                        projectPath,
                        requestBodyType,
                        result
                )
        );

        return result;
    }

    // =========================================================
// CHECK VALIDATION CONSTRAINT DUPLICATE
// =========================================================

    private boolean hasValidationConstraint(
            List<ValidationConstraint> existingConstraints,
            List<ValidationConstraint> discoveredConstraints,
            String fieldName,
            String constraintName
    ) {

        if (
                fieldName == null
                        || constraintName == null
        ) {
            return false;
        }

        if (existingConstraints != null) {

            for (
                    ValidationConstraint constraint
                    : existingConstraints
            ) {

                if (
                        constraint != null
                                && constraint.getFieldName()
                                .equalsIgnoreCase(
                                        fieldName
                                )
                                && constraint.getConstraintName()
                                .equalsIgnoreCase(
                                        constraintName
                                )
                ) {

                    return true;
                }
            }
        }

        if (discoveredConstraints != null) {

            for (
                    ValidationConstraint constraint
                    : discoveredConstraints
            ) {

                if (
                        constraint != null
                                && constraint.getFieldName()
                                .equalsIgnoreCase(
                                        fieldName
                                )
                                && constraint.getConstraintName()
                                .equalsIgnoreCase(
                                        constraintName
                                )
                ) {

                    return true;
                }
            }
        }

        return false;
    }

    // =========================================================
// JAVA PROPERTY NAME FROM GETTER
// =========================================================

    private String decapitalize(
            String value
    ) {

        if (
                value == null
                        || value.isBlank()
        ) {
            return value;
        }

        if (value.length() == 1) {
            return value.toLowerCase(
                    Locale.ROOT
            );
        }

        return Character.toLowerCase(
                value.charAt(0)
        ) + value.substring(1);
    }

    // =========================================================
// DISCOVER MANUAL VALIDATION RULES
// =========================================================

    private List<ValidationConstraint> discoverManualValidationConstraints(
            String projectPath,
            String requestBodyType,
            List<ValidationConstraint> existingConstraints
    ) {

        List<ValidationConstraint> result =
                new ArrayList<>();

        if (
                projectPath == null
                        || projectPath.isBlank()
                        || requestBodyType == null
                        || requestBodyType.isBlank()
        ) {
            return result;
        }

        String simpleType =
                requestBodyType
                        .replaceAll("<.*>", "")
                        .trim();

        Path root =
                Paths.get(projectPath)
                        .toAbsolutePath()
                        .normalize();

        if (!Files.exists(root)) {
            return result;
        }

        Pattern notBlankPattern =
                Pattern.compile(
                        "(?:[A-Za-z_$][A-Za-z0-9_$]*\\.)?"
                                + "get([A-Z][A-Za-z0-9_$]*)\\s*\\(\\)\\s*"
                                + "==\\s*null\\s*\\|\\|\\s*"
                                + "(?:[A-Za-z_$][A-Za-z0-9_$]*\\.)?"
                                + "get\\1\\s*\\(\\)\\."
                                + "(?:trim\\(\\)\\.)?"
                                + "isEmpty\\s*\\(\\)",
                        Pattern.CASE_INSENSITIVE
                );

        Pattern minPattern =
                Pattern.compile(
                        "(?:[A-Za-z_$][A-Za-z0-9_$]*\\.)?"
                                + "get([A-Z][A-Za-z0-9_$]*)\\s*\\(\\)\\s*"
                                + "==\\s*null\\s*\\|\\|\\s*"
                                + "(?:[A-Za-z_$][A-Za-z0-9_$]*\\.)?"
                                + "get\\1\\s*\\(\\)\\s*<\\s*"
                                + "(-?\\d+(?:\\.\\d+)?)",
                        Pattern.CASE_INSENSITIVE
                );

        Pattern maxPattern =
                Pattern.compile(
                        "(?:[A-Za-z_$][A-Za-z0-9_$]*\\.)?"
                                + "get([A-Z][A-Za-z0-9_$]*)\\s*\\(\\)\\s*"
                                + "==\\s*null\\s*\\|\\|\\s*"
                                + "(?:[A-Za-z_$][A-Za-z0-9_$]*\\.)?"
                                + "get\\1\\s*\\(\\)\\s*>\\s*"
                                + "(-?\\d+(?:\\.\\d+)?)",
                        Pattern.CASE_INSENSITIVE
                );

        Pattern lengthMinPattern =
                Pattern.compile(
                        "(?:[A-Za-z_$][A-Za-z0-9_$]*\\.)?"
                                + "get([A-Z][A-Za-z0-9_$]*)\\s*\\(\\)\\s*"
                                + "\\.(?:length|size)\\s*\\(\\)\\s*<\\s*"
                                + "(\\d+)",
                        Pattern.CASE_INSENSITIVE
                );

        Pattern lengthMaxPattern =
                Pattern.compile(
                        "(?:[A-Za-z_$][A-Za-z0-9_$]*\\.)?"
                                + "get([A-Z][A-Za-z0-9_$]*)\\s*\\(\\)\\s*"
                                + "\\.(?:length|size)\\s*\\(\\)\\s*>\\s*"
                                + "(\\d+)",
                        Pattern.CASE_INSENSITIVE
                );

        try (
                java.util.stream.Stream<Path> files =
                        Files.walk(root)
        ) {

            files
                    .filter(Files::isRegularFile)
                    .filter(
                            path ->
                                    path.getFileName()
                                            .toString()
                                            .endsWith(".java")
                    )
                    .forEach(
                            sourceFile -> {

                                try {

                                    String source =
                                            Files.readString(
                                                    sourceFile
                                            );

                                    if (
                                            !source.contains(
                                                    simpleType
                                            )
                                    ) {
                                        return;
                                    }

                                    // =============================================
                                    // MANUAL NOT BLANK
                                    // =============================================

                                    Matcher notBlankMatcher =
                                            notBlankPattern.matcher(
                                                    source
                                            );

                                    while (
                                            notBlankMatcher.find()
                                    ) {

                                        String fieldName =
                                                decapitalize(
                                                        notBlankMatcher.group(
                                                                1
                                                        )
                                                );

                                        if (
                                                !hasValidationConstraint(
                                                        existingConstraints,
                                                        result,
                                                        fieldName,
                                                        "NotBlank"
                                                )
                                        ) {

                                            result.add(
                                                    new ValidationConstraint(
                                                            fieldName,
                                                            "NotBlank",
                                                            ""
                                                    )
                                            );
                                        }
                                    }

                                    // =============================================
                                    // MANUAL MIN
                                    // =============================================

                                    Matcher minMatcher =
                                            minPattern.matcher(
                                                    source
                                            );

                                    while (
                                            minMatcher.find()
                                    ) {

                                        String fieldName =
                                                decapitalize(
                                                        minMatcher.group(
                                                                1
                                                        )
                                                );

                                        String parameter =
                                                minMatcher.group(
                                                        2
                                                );

                                        if (
                                                !hasValidationConstraint(
                                                        existingConstraints,
                                                        result,
                                                        fieldName,
                                                        "Min"
                                                )
                                        ) {

                                            result.add(
                                                    new ValidationConstraint(
                                                            fieldName,
                                                            "Min",
                                                            parameter
                                                    )
                                            );
                                        }
                                    }

                                    // =============================================
                                    // MANUAL MAX
                                    // =============================================

                                    Matcher maxMatcher =
                                            maxPattern.matcher(
                                                    source
                                            );

                                    while (
                                            maxMatcher.find()
                                    ) {

                                        String fieldName =
                                                decapitalize(
                                                        maxMatcher.group(
                                                                1
                                                        )
                                                );

                                        String parameter =
                                                maxMatcher.group(
                                                        2
                                                );

                                        if (
                                                !hasValidationConstraint(
                                                        existingConstraints,
                                                        result,
                                                        fieldName,
                                                        "Max"
                                                )
                                        ) {

                                            result.add(
                                                    new ValidationConstraint(
                                                            fieldName,
                                                            "Max",
                                                            parameter
                                                    )
                                            );
                                        }
                                    }

                                    // =============================================
                                    // MANUAL SIZE MIN
                                    // =============================================

                                    Matcher lengthMinMatcher =
                                            lengthMinPattern.matcher(
                                                    source
                                            );

                                    while (
                                            lengthMinMatcher.find()
                                    ) {

                                        String fieldName =
                                                decapitalize(
                                                        lengthMinMatcher.group(
                                                                1
                                                        )
                                                );

                                        String parameter =
                                                "min="
                                                        + lengthMinMatcher.group(
                                                        2
                                                );

                                        if (
                                                !hasValidationConstraint(
                                                        existingConstraints,
                                                        result,
                                                        fieldName,
                                                        "Size"
                                                )
                                        ) {

                                            result.add(
                                                    new ValidationConstraint(
                                                            fieldName,
                                                            "Size",
                                                            parameter
                                                    )
                                            );
                                        }
                                    }

                                    // =============================================
                                    // MANUAL SIZE MAX
                                    // =============================================

                                    Matcher lengthMaxMatcher =
                                            lengthMaxPattern.matcher(
                                                    source
                                            );

                                    while (
                                            lengthMaxMatcher.find()
                                    ) {

                                        String fieldName =
                                                decapitalize(
                                                        lengthMaxMatcher.group(
                                                                1
                                                        )
                                                );

                                        String parameter =
                                                "max="
                                                        + lengthMaxMatcher.group(
                                                        2
                                                );

                                        if (
                                                !hasValidationConstraint(
                                                        existingConstraints,
                                                        result,
                                                        fieldName,
                                                        "Size"
                                                )
                                        ) {

                                            result.add(
                                                    new ValidationConstraint(
                                                            fieldName,
                                                            "Size",
                                                            parameter
                                                    )
                                            );
                                        }
                                    }

                                } catch (Exception fileError) {

                                    log.debug(
                                            "Manual validation discovery skipped source file: "
                                                    + sourceFile,
                                            fileError
                                    );
                                }
                            }
                    );

        } catch (Exception ex) {

            log.error(
                    "Manual validation discovery failed",
                    ex
            );
        }

        return result;
    }
    // =========================================================
    // SKIP NON-WRITABLE FIELDS
    // =========================================================

    private boolean shouldSkipRequestField(
            String field
    ) {

        String normalized =
                field.trim()
                        .toLowerCase(
                                Locale.ROOT
                        );

        if (
                "id".equals(
                        normalized
                )
        ) {

            return true;
        }

        return normalized.equals("createdat")
                || normalized.equals("updatedat")
                || normalized.equals("createdon")
                || normalized.equals("updatedon")
                || normalized.equals("createdtime")
                || normalized.equals("updatedtime")
                || normalized.equals("deletedat")
                || normalized.equals("version");
    }

    // =========================================================
    // GENERIC MUTATION VALUE GENERATOR
    // =========================================================

    private String generateMutationValue(
            String field,
            String fieldType,
            boolean updateMode
    ) {

        if (
                field == null
                        || field.isBlank()
        ) {

            return null;
        }

        String normalizedField =
                field.trim()
                        .toLowerCase(
                                Locale.ROOT
                        );

        String normalizedType =
                fieldType == null
                        ? ""
                        : fieldType.trim().toLowerCase(Locale.ROOT);

        long timestamp =
                System.currentTimeMillis();
// =====================================================
// GENERIC NUMERIC TYPE HANDLING
// =====================================================

        if ( normalizedType.contains("double")
                || normalizedType.contains("float")
                || normalizedType.contains("bigdecimal")
                || normalizedType.contains("decimal") ) {

            if (
                    normalizedField.contains("price")
                            || normalizedField.contains("amount")
                            || normalizedField.contains("total")
                            || normalizedField.contains("cost")
                            || normalizedField.contains("percentage")
                            || normalizedField.contains("percent")
                            || normalizedField.contains("rating")
            ) {

                return updateMode
                        ? "199.99"
                        : "99.99";
            }

            return updateMode
                    ? "2.5"
                    : "1.5";
        }

        if ( normalizedType.contains("long")
                || normalizedType.contains("integer")
                || normalizedType.equals("int")
                || normalizedType.endsWith(".int")
                || normalizedType.contains("short")
                || normalizedType.contains("byte") ) {

            if ( normalizedField.contains("age") ) {

                return updateMode
                        ? "21"
                        : "20";
            }

            if (
                    normalizedField.contains("quantity")
                            || normalizedField.contains("count")
                            || normalizedField.contains("number")
            ) {

                return updateMode
                        ? "2"
                        : "1";
            }

            if ( normalizedField.contains("year") ) {

                return "2026";
            }

            return updateMode
                    ? "2"
                    : "1";
        }
        // =====================================================
// TYPE FALLBACK FROM FIELD SEMANTICS
// Used when source-level type discovery is unavailable.
// Keeps runtime verification generic.
// =====================================================

        if (normalizedType.isBlank()) {

            if (
                    normalizedField.contains("price")
                            || normalizedField.contains("amount")
                            || normalizedField.contains("total")
                            || normalizedField.contains("cost")
                            || normalizedField.contains("percentage")
                            || normalizedField.contains("percent")
                            || normalizedField.contains("rating")
            ) {

                return updateMode
                        ? "199.99"
                        : "99.99";
            }

            if (
                    normalizedField.contains("quantity")
                            || normalizedField.contains("count")
                            || normalizedField.contains("number")
            ) {

                return updateMode
                        ? "2"
                        : "1";
            }

            if (
                    normalizedField.contains("age")
            ) {

                return updateMode
                        ? "21"
                        : "20";
            }

            if (
                    normalizedField.contains("year")
            ) {

                return "2026";
            }
        }

        // =====================================================
// TYPE FALLBACK FROM FIELD SEMANTICS
// Used when source-level type discovery is unavailable.
// Keeps runtime verification generic.
// =====================================================

        if (normalizedType.isBlank()) {

            if (
                    normalizedField.contains("price")
                            || normalizedField.contains("amount")
                            || normalizedField.contains("total")
                            || normalizedField.contains("cost")
                            || normalizedField.contains("percentage")
                            || normalizedField.contains("percent")
                            || normalizedField.contains("rating")
            ) {

                return updateMode
                        ? "199.99"
                        : "99.99";
            }

            if (
                    normalizedField.contains("quantity")
                            || normalizedField.contains("count")
                            || normalizedField.contains("number")
            ) {

                return updateMode
                        ? "2"
                        : "1";
            }

            if (
                    normalizedField.contains("age")
            ) {

                return updateMode
                        ? "21"
                        : "20";
            }

            if (
                    normalizedField.contains("year")
            ) {

                return "2026";
            }
        }

        // =====================================================
        // BOOLEAN
        // =====================================================

        if (
                normalizedType.equals(
                        "boolean"
                )
                        || normalizedType.equals(
                        "java.lang.boolean"
                )
        ) {

            return updateMode
                    ? "false"
                    : "true";
        }

        // =====================================================
        // INTEGER
        // =====================================================

        if (
                normalizedType.equals("int")
                        || normalizedType.equals("integer")
                        || normalizedType.equals("java.lang.integer")
                        || normalizedType.equals("long")
                        || normalizedType.equals("java.lang.long")
                        || normalizedType.equals("short")
                        || normalizedType.equals("java.lang.short")
                        || normalizedType.equals("byte")
                        || normalizedType.equals("java.lang.byte")
        ) {

            if (
                    normalizedField.contains(
                            "age"
                    )
            ) {

                return updateMode
                        ? "21"
                        : "20";
            }

            if (
                    normalizedField.contains(
                            "quantity"
                    )
                            || normalizedField.contains(
                            "count"
                    )
            ) {

                return updateMode
                        ? "2"
                        : "1";
            }

            if (
                    normalizedField.contains(
                            "year"
                    )
            ) {

                return "2026";
            }

            return updateMode
                    ? "2"
                    : "1";
        }

        // =====================================================
        // DECIMAL
        // =====================================================

        if (
                normalizedType.equals("double")
                        || normalizedType.equals(
                        "java.lang.double"
                )
                        || normalizedType.equals("float")
                        || normalizedType.equals(
                        "java.lang.float"
                )
                        || normalizedType.equals(
                        "java.math.bigdecimal"
                )
        ) {

            if (
                    normalizedField.contains(
                            "price"
                    )
                            || normalizedField.contains(
                            "amount"
                    )
                            || normalizedField.contains(
                            "total"
                    )
                            || normalizedField.contains(
                            "cost"
                    )
            ) {

                return updateMode
                        ? "199.99"
                        : "99.99";
            }

            return updateMode
                    ? "2.5"
                    : "1.5";
        }

        // =====================================================
        // UUID
        // =====================================================

        if (
                normalizedType.contains(
                        "uuid"
                )
        ) {

            return "\""
                    + UUID.randomUUID()
                    + "\"";
        }

        // =====================================================
// DATE / TIME
// =====================================================

        if (
                normalizedType.contains(
                        "localdatetime"
                )
        ) {

            return "\""
                    + LocalDateTime.now()
                    + "\"";
        }

        if (
                normalizedType.contains(
                        "localdate"
                )
        ) {

            return "\""
                    + LocalDate.now()
                    + "\"";
        }

        if (
                normalizedType.contains(
                        "offsetdatetime"
                )
        ) {

            return "\""
                    + OffsetDateTime.now(
                    ZoneOffset.UTC
            )
                    + "\"";
        }

        if (
                normalizedType.contains(
                        "zoneddatetime"
                )
        ) {

            return "\""
                    + ZonedDateTime.now()
                    + "\"";
        }

        if (
                normalizedType.contains(
                        "instant"
                )
        ) {

            return "\""
                    + Instant.now()
                    + "\"";
        }

        if (
                normalizedType.contains(
                        "map<"
                )
        ) {

            return "{}";
        }

        // =====================================================
        // STRING-LIKE / UNKNOWN
        // =====================================================

        String generatedText;

        if (
                normalizedField.endsWith(
                        "name"
                )
        ) {

            generatedText =
                    updateMode
                            ? "AIForge Updated Resource"
                            : "AIForge Test Resource";

        } else if (
                normalizedField.contains(
                        "email"
                )
        ) {

            generatedText =
                    "aiforge."
                            + (
                            updateMode
                                    ? "updated"
                                    : "create"
                    )
                            + "."
                            + timestamp
                            + "@example.com";

        } else if (
                normalizedField.contains(
                        "phone"
                )
                        || normalizedField.contains(
                        "mobile"
                )
        ) {

            generatedText =
                    "9"
                            + String.format(
                            "%09d",
                            timestamp
                                    % 1_000_000_000L
                    );

        } else if (
                normalizedField.contains(
                        "sku"
                )
        ) {

            generatedText =
                    "AI-"
                            + timestamp;

        } else if (
                normalizedField.contains(
                        "code"
                )
        ) {

            generatedText =
                    "AI"
                            + Math.abs(
                            (int)
                                    (
                                            timestamp
                                                    % 100000
                                    )
                    );

        } else if (
                normalizedField.contains(
                        "title"
                )
        ) {

            generatedText =
                    updateMode
                            ? "AIForge Updated Title"
                            : "AIForge Test Title";

        } else if (
                normalizedField.contains(
                        "description"
                )
        ) {

            generatedText =
                    updateMode
                            ? "AIForge updated test description"
                            : "AIForge test description";

        } else if (
                normalizedField.contains(
                        "address"
                )
        ) {

            generatedText =
                    "AIForge Test Address";

        } else if (
                normalizedField.contains(
                        "city"
                )
        ) {

            generatedText =
                    "Vadodara";

        } else if (
                normalizedField.contains(
                        "state"
                )
        ) {

            generatedText =
                    "Gujarat";

        } else if (
                normalizedField.contains(
                        "country"
                )
        ) {

            generatedText =
                    "India";

        } else if (
                normalizedField.contains(
                        "pincode"
                )
                        || normalizedField.contains(
                        "zipcode"
                )
                        || normalizedField.contains(
                        "postal"
                )
        ) {

            generatedText =
                    "390001";

        } else {

            generatedText =
                    updateMode
                            ? "AIForge Updated Value"
                            : "AIForge Test Value";
        }

        return "\""
                + escapeJson(
                generatedText
        )
                + "\"";
    }

    // =========================================================
    // COMPARE REQUEST FIELDS
    // =========================================================

    private int compareRequestFields(
            String method,
            String endpointPath,
            RuntimeEndpointDiscoveryService.EndpointDescriptor endpoint,
            JsonNode requestJson,
            JsonNode actualJson
    ) {

        int verifiedFields =
                0;

        for (
                String field :
                endpoint.getRequestBodyFields()
        ) {

            if (
                    field == null
                            || field.isBlank()
                            || shouldSkipRequestField(
                            field
                    )
            ) {

                continue;
            }

            JsonNode expected =
                    requestJson.get(
                            field
                    );

            if (
                    expected == null
                            || expected.isNull()
            ) {

                continue;
            }

            JsonNode actual =
                    actualJson.get(
                            field
                    );

            System.out.println(
                    method
                            + " FIELD = "
                            + field
                            + " | EXPECTED = "
                            + expected
                            + " | ACTUAL = "
                            + (
                            actual == null
                                    ? "MISSING"
                                    : actual.toString()
                    )
            );

            if (
                    actual == null
                            || actual.isNull()
                            || !expected.equals(
                            actual
                    )
            ) {

                throw new RuntimeVerificationFieldMismatchException(
                        method,
                        endpointPath,
                        field,
                        expected.toString(),
                        actual == null
                                ? "MISSING"
                                : actual.toString()
                );
            }

            verifiedFields++;
        }

        return verifiedFields;
    }

    private JsonNode parseJsonNode(String responseBody) {
        if (responseBody == null || responseBody.isBlank()) {
            return null;
        }

        try {
            return new ObjectMapper().readTree(responseBody);
        } catch (Exception ex) {
            log.warn("Runtime JSON parsing failed", ex);
            return null;
        }
    }

    // =========================================================
// COMPARE PATCH FIELDS
// =========================================================

    private int comparePatchFields(
            String method,
            String endpointPath,
            RuntimeEndpointDiscoveryService.EndpointDescriptor endpoint,
            JsonNode requestJson,
            JsonNode originalJson,
            JsonNode actualJson
    ) {

        int verifiedFields = 0;

        for (
                String field :
                endpoint.getRequestBodyFields()
        ) {

            if (
                    field == null
                            || field.isBlank()
                            || shouldSkipRequestField(field)
            ) {

                continue;
            }

            JsonNode requestedValue =
                    requestJson.get(field);

            JsonNode originalValue =
                    originalJson == null
                            ? null
                            : originalJson.get(field);

            JsonNode actualValue =
                    actualJson.get(field);

            // =============================================
            // FIELD WAS PATCHED
            // =============================================

            if (
                    requestedValue != null
                            && !requestedValue.isNull()
            ) {

                System.out.println(
                        method
                                + " CHANGED FIELD = "
                                + field
                                + " | EXPECTED = "
                                + requestedValue
                                + " | ACTUAL = "
                                + (
                                actualValue == null
                                        ? "MISSING"
                                        : actualValue.toString()
                        )
                );

                if (
                        actualValue == null
                                || actualValue.isNull()
                                || !requestedValue.equals(
                                actualValue
                        )
                ) {

                    throw new RuntimeVerificationFieldMismatchException(
                            method,
                            endpointPath,
                            field,
                            requestedValue.toString(),
                            actualValue == null
                                    ? "MISSING"
                                    : actualValue.toString()
                    );
                }

                verifiedFields++;

                continue;
            }

            // =============================================
            // FIELD WAS NOT PATCHED
            // IT MUST REMAIN UNCHANGED
            // =============================================

            if (
                    originalValue != null
                            && !originalValue.isNull()
            ) {

                System.out.println(
                        method
                                + " UNCHANGED FIELD = "
                                + field
                                + " | EXPECTED = "
                                + originalValue
                                + " | ACTUAL = "
                                + (
                                actualValue == null
                                        ? "MISSING"
                                        : actualValue.toString()
                        )
                );

                if (
                        actualValue == null
                                || actualValue.isNull()
                                || !originalValue.equals(
                                actualValue
                        )
                ) {

                    throw new RuntimeVerificationFieldMismatchException(
                            method,
                            endpointPath,
                            field,
                            originalValue.toString(),
                            actualValue == null
                                    ? "MISSING"
                                    : actualValue.toString()
                    );
                }

                verifiedFields++;
            }
        }

        return verifiedFields;
    }

    // =========================================================
// BUILD REGRESSION EXPECTED FIELDS
// =========================================================

    private Map<String, String> buildRegressionExpectedFields(
            JsonNode actualJson,
            String requestBody
    ) {

        return buildRegressionExpectedFields(
                actualJson,
                requestBody,
                null
        );
    }


// =========================================================
// BUILD REGRESSION EXPECTED FIELDS WITH BASELINE
// =========================================================

    private Map<String, String> buildRegressionExpectedFields(
            JsonNode actualJson,
            String requestBody,
            String baselineRequestBody
    ) {

        Map<String, String> expectedFields =
                new LinkedHashMap<String, String>();

        if (
                actualJson == null
                        || !actualJson.isObject()
        ) {

            return expectedFields;
        }

        JsonNode baselineJson =
                parseJsonObject(
                        baselineRequestBody
                );

        JsonNode mutationJson =
                parseJsonObject(
                        requestBody
                );

        // =====================================================
        // BASELINE FIELDS
        // =====================================================

        if (
                baselineJson != null
                        && baselineJson.isObject()
        ) {

            for (
                    String field :
                    baselineJson.propertyNames()
            ) {

                if (
                        field == null
                                || field.isBlank()
                ) {
                    continue;
                }

                JsonNode actualValue =
                        actualJson.get(
                                field
                        );

                if (
                        actualValue != null
                ) {

                    expectedFields.put(
                            field,
                            actualValue.toString()
                    );
                }
            }
        }

        // =====================================================
        // MUTATION FIELDS
        // =====================================================

        if (
                mutationJson != null
                        && mutationJson.isObject()
        ) {

            for (
                    String field :
                    mutationJson.propertyNames()
            ) {

                if (
                        field == null
                                || field.isBlank()
                ) {
                    continue;
                }

                JsonNode actualValue =
                        actualJson.get(
                                field
                        );

                if (
                        actualValue != null
                ) {

                    expectedFields.put(
                            field,
                            actualValue.toString()
                    );
                }
            }
        }

        // =====================================================
        // IDENTITY FIELD
        // =====================================================

        String identityField =
                findRegressionIdentityField(
                        actualJson
                );

        if (
                identityField != null
                        && !identityField.isBlank()
        ) {

            JsonNode identityValue =
                    actualJson.get(
                            identityField
                    );

            if (
                    identityValue != null
                            && !identityValue.isNull()
            ) {

                expectedFields.put(
                        identityField,
                        identityValue.toString()
                );
            }
        }

        return expectedFields;
    }


// =========================================================
// FIND REGRESSION IDENTITY FIELD
// =========================================================

    private String findRegressionIdentityField(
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
                "identifier"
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
            ) {

                return field;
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
                    field.trim()
                            .toLowerCase(
                                    Locale.ROOT
                            );


            if (
                    normalized.endsWith("id")
                            || normalized.endsWith("uuid")
            ) {

                JsonNode value =
                        json.get(
                                field
                        );


                if (
                        value != null
                                && !value.isNull()
                ) {

                    return field;
                }
            }
        }


        return null;
    }

    // =========================================================
    // RESOLVE REFERENCE RESOURCE ID
    // =========================================================

    private String resolveReferenceId(
            RuntimeEndpointDiscoveryService.EndpointDescriptor targetDescriptor,
            String concreteTargetEndpoint,
            RuntimeHttpResult targetResult,
            String requestedId
    ) {

        if (
                requestedId != null
                        && !requestedId.isBlank()
        ) {

            return requestedId;
        }

        Map<String, String> pathVariables =
                extractPathVariables(
                        targetDescriptor,
                        concreteTargetEndpoint
                );

        if (
                !pathVariables.isEmpty()
        ) {

            for (
                    String value :
                    pathVariables.values()
            ) {

                if (
                        value != null
                                && !value.isBlank()
                ) {

                    return value;
                }
            }
        }

        JsonNode targetJson =
                parseJsonObject(
                        targetResult.getBody()
                );

        if (
                targetJson == null
        ) {

            return null;
        }

        return extractResourceId(
                targetJson,
                null
        );
    }

    // =========================================================
    // EXTRACT RESOURCE ID
    //
    // First tries path-variable name from related GET endpoint.
    // Then common "id".
    // Then fields ending with "Id".
    // =========================================================

    private String extractResourceId(
            JsonNode json,
            RuntimeEndpointDiscoveryService.EndpointDescriptor relatedGetEndpoint
    ) {

        if (
                json == null
        ) {

            return null;
        }

        // =====================================================
        // EXACT PATH VARIABLE NAME
        // =====================================================

        if (
                relatedGetEndpoint != null
                        && relatedGetEndpoint.getPathVariables() != null
        ) {

            for (
                    String variable :
                    relatedGetEndpoint.getPathVariables()
            ) {

                if (
                        variable == null
                                || variable.isBlank()
                ) {

                    continue;
                }

                JsonNode value =
                        json.get(
                                variable
                        );

                String text =
                        value == null
                                ? null
                                : value.asString();

                if (
                        text != null
                                && !text.isBlank()
                ) {

                    return text;
                }
            }
        }

        // =====================================================
        // STANDARD ID
        // =====================================================

        JsonNode idNode =
                json.get(
                        "id"
                );

        String idText =
                idNode == null
                        ? null
                        : idNode.asString();

        if (
                idText != null
                        && !idText.isBlank()
        ) {

            return idText;
        }

        // =====================================================
        // COMMON RESOURCE-ID FIELDS
        // =====================================================

        var fields =
                json.propertyNames();

        for (
                String field :
                fields
        ) {

            if (
                    field == null
            ) {

                continue;
            }

            String normalized =
                    field.toLowerCase(
                            Locale.ROOT
                    );

            if (
                    normalized.endsWith(
                            "id"
                    )
            ) {

                JsonNode value =
                        json.get(
                                field
                        );

                String text =
                        value == null
                                ? null
                                : value.asString();

                if (
                        text != null
                                && !text.isBlank()
                ) {

                    return text;
                }
            }
        }

        return null;
    }

    // =========================================================
    // MATERIALIZE PATH
    //
    // Only the LAST path variable is replaced.
    //
    // This is important for nested resources:
    //
    // /customers/{customerId}/orders/{orderId}
    //
    // AIForge does not guess customerId.
    // =========================================================

    private String materializePath(
            RuntimeEndpointDiscoveryService.EndpointDescriptor endpoint,
            String resourceId
    ) {

        if (
                endpoint == null
        ) {

            return null;
        }

        String path =
                endpoint.getPath();

        if (
                path == null
                        || path.isBlank()
        ) {

            return path;
        }

        if (
                resourceId == null
                        || resourceId.isBlank()
        ) {

            return path;
        }

        Matcher matcher =
                Pattern.compile(
                                "\\{[^}]+}"
                        )
                        .matcher(
                                path
                        );

        int lastStart =
                -1;

        int lastEnd =
                -1;

        while (
                matcher.find()
        ) {

            lastStart =
                    matcher.start();

            lastEnd =
                    matcher.end();
        }

        if (
                lastStart < 0
                        || lastEnd < 0
        ) {

            return path;
        }

        return path.substring(
                0,
                lastStart
        )
                + resourceId
                + path.substring(
                lastEnd
        );
    }

    // =========================================================
    // EXTRACT CONCRETE PATH VARIABLES
    // =========================================================

    private Map<String, String> extractPathVariables(
            RuntimeEndpointDiscoveryService.EndpointDescriptor descriptor,
            String concretePath
    ) {

        Map<String, String> result =
                new HashMap<>();

        if (
                descriptor == null
                        || concretePath == null
        ) {

            return result;
        }

        String template =
                normalizePathTemplate(
                        descriptor.getPath()
                );

        String concrete =
                cleanEndpointPath(
                        concretePath
                );

        String[] templateSegments =
                splitPath(
                        template
                );

        String[] concreteSegments =
                splitPath(
                        concrete
                );

        if (
                templateSegments.length
                        != concreteSegments.length
        ) {

            return result;
        }

        for (
                int i = 0;
                i < templateSegments.length;
                i++
        ) {

            String templateSegment =
                    templateSegments[i];

            String concreteSegment =
                    concreteSegments[i];

            if (
                    isPathVariable(
                            templateSegment
                    )
            ) {

                String variable =
                        extractOriginalVariableName(
                                descriptor.getPath(),
                                i
                        );

                if (
                        variable != null
                                && !variable.isBlank()
                ) {

                    result.put(
                            variable,
                            concreteSegment
                    );
                }
            }
        }

        return result;
    }

    // =========================================================
    // ORIGINAL VARIABLE NAME
    // =========================================================

    private String extractOriginalVariableName(
            String originalPath,
            int segmentIndex
    ) {

        String[] originalSegments =
                splitPath(
                        cleanEndpointPath(
                                originalPath
                        )
                );

        if (
                segmentIndex < 0
                        || segmentIndex >= originalSegments.length
        ) {

            return "id";
        }

        String original =
                originalSegments[
                        segmentIndex
                        ];

        if (
                isPathVariable(
                        original
                )
        ) {

            String value =
                    original.substring(
                            1,
                            original.length() - 1
                    );

            int colonIndex =
                    value.indexOf(
                            ":"
                    );

            if (
                    colonIndex >= 0
            ) {

                value =
                        value.substring(
                                0,
                                colonIndex
                        );
            }

            return value;
        }

        return "id";
    }

    // =========================================================
    // PATH HELPERS
    // =========================================================

    private String normalizePathTemplate(
            String path
    ) {

        String cleaned =
                cleanEndpointPath(
                        path
                );

        if (
                cleaned.isBlank()
                        || "/".equals(
                        cleaned
                )
        ) {

            return cleaned;
        }

        return cleaned.replaceAll(
                "\\{[^}]+}",
                "{}"
        );
    }

    private String cleanEndpointPath(
            String path
    ) {

        if (
                path == null
                        || path.isBlank()
        ) {

            return "";
        }

        String cleaned =
                path.trim();

        int queryIndex =
                cleaned.indexOf(
                        "?"
                );

        if (
                queryIndex >= 0
        ) {

            cleaned =
                    cleaned.substring(
                            0,
                            queryIndex
                    );
        }

        if (
                !cleaned.startsWith(
                        "/"
                )
        ) {

            cleaned =
                    "/"
                            + cleaned;
        }

        while (
                cleaned.length() > 1
                        && cleaned.endsWith(
                        "/"
                )
        ) {

            cleaned =
                    cleaned.substring(
                            0,
                            cleaned.length() - 1
                    );
        }

        return cleaned;
    }

    private String[] splitPath(
            String path
    ) {

        String cleaned =
                cleanEndpointPath(
                        path
                );

        if (
                cleaned.isBlank()
                        || "/".equals(
                        cleaned
                )
        ) {

            return new String[0];
        }

        String withoutLeadingSlash =
                cleaned.startsWith(
                        "/"
                )
                        ? cleaned.substring(
                        1
                )
                        : cleaned;

        if (
                withoutLeadingSlash.isBlank()
        ) {

            return new String[0];
        }

        return withoutLeadingSlash.split(
                "/"
        );
    }

    private boolean isPathVariable(
            String segment
    ) {

        if (
                segment == null
                        || segment.isBlank()
        ) {

            return false;
        }

        return segment.startsWith(
                "{"
        )
                && segment.endsWith(
                "}"
        );
    }

    private boolean containsPathVariable(
            String path
    ) {

        return path != null
                && path.contains(
                "{"
        )
                && path.contains(
                "}"
        );
    }

    private int countPathVariables(
            String path
    ) {

        if (
                path == null
        ) {

            return 0;
        }

        Matcher matcher =
                Pattern.compile(
                                "\\{[^}]+}"
                        )
                        .matcher(
                                path
                        );

        int count =
                0;

        while (
                matcher.find()
        ) {

            count++;
        }

        return count;
    }

    private boolean containsUnresolvedPathVariable(
            String path
    ) {

        return path != null
                && path.matches(
                ".*\\{[^}]+}.*"
        );
    }

    private int commonPrefixLength(
            String[] first,
            String[] second
    ) {

        int limit =
                Math.min(
                        first.length,
                        second.length
                );

        int count =
                0;

        for (
                int i = 0;
                i < limit;
                i++
        ) {

            String a =
                    first[i];

            String b =
                    second[i];

            if (
                    isPathVariable(a)
                            || isPathVariable(b)
                            || a.equalsIgnoreCase(
                            b
                    )
            ) {

                count++;

            } else {

                break;
            }
        }

        return count;
    }

    // =========================================================
    // GENERIC ENDPOINT KEYWORD FINDER
    // =========================================================

    private RuntimeEndpointDiscoveryService.EndpointDescriptor
    findEndpointByKeyword(
            List<
                    RuntimeEndpointDiscoveryService.EndpointDescriptor
                    > endpoints,
            String method,
            String keyword
    ) {

        if (
                endpoints == null
                        || method == null
                        || keyword == null
        ) {

            return null;
        }

        String normalizedKeyword =
                keyword.toLowerCase(
                        Locale.ROOT
                );

        for (
                RuntimeEndpointDiscoveryService.EndpointDescriptor endpoint :
                endpoints
        ) {

            if (
                    endpoint == null
                            || !method.equalsIgnoreCase(
                            endpoint.getHttpMethod()
                    )
            ) {

                continue;
            }

            String path =
                    endpoint.getPath() == null
                            ? ""
                            : endpoint.getPath()
                            .toLowerCase(
                                    Locale.ROOT
                            );

            String methodName =
                    endpoint.getMethodName() == null
                            ? ""
                            : endpoint.getMethodName()
                            .toLowerCase(
                                    Locale.ROOT
                            );

            if (
                    path.contains(
                            normalizedKeyword
                    )
                            || methodName.contains(
                            normalizedKeyword
                    )
            ) {

                return endpoint;
            }
        }

        return null;
    }

    // =========================================================
    // FIND RESPONSE FIELD BY KEYWORD
    // =========================================================

    private String findFieldMatchingKeyword(
            JsonNode json,
            String keyword
    ) {

        if (
                json == null
                        || keyword == null
        ) {

            return null;
        }

        String normalizedKeyword =
                keyword.toLowerCase(
                        Locale.ROOT
                );

        var fields =
                json.propertyNames();

        for (
                String field :
                fields
        ) {

            if (
                    field.toLowerCase(
                                    Locale.ROOT
                            )
                            .contains(
                                    normalizedKeyword
                            )
            ) {

                return field;
            }
        }

        return null;
    }



    // =========================================================
// CREATE RUNTIME REGRESSION CASE
// =========================================================

    private RuntimeRegressionCase createRegressionCase(
            String httpMethod,
            String endpoint,
            String resourceId,
            int expectedStatus,
            JsonNode expectedJson
    ) {

        Map<String, String> expectedFields =
                new LinkedHashMap<>();

        if (
                expectedJson != null
                        && expectedJson.isObject()
        ) {

            var fields =
                    expectedJson.propertyNames();

            for (
                    String field :
                    fields
            ) {

                if (
                        field == null
                                || field.isBlank()
                ) {
                    continue;
                }

                JsonNode value =
                        expectedJson.get(
                                field
                        );

                if (
                        value == null
                ) {
                    continue;
                }

                expectedFields.put(
                        field,
                        value.toString()
                );
            }
        }

        RuntimeRegressionCase regressionCase =
                new RuntimeRegressionCase(
                        httpMethod,
                        endpoint,
                        resourceId,
                        expectedStatus,
                        expectedFields
                );

        System.out.println(
                "===================================="
        );

        System.out.println(
                "RUNTIME REGRESSION CASE CREATED"
        );

        System.out.println(
                "HTTP METHOD = "
                        + httpMethod
        );

        System.out.println(
                "ENDPOINT = "
                        + endpoint
        );

        System.out.println(
                "RESOURCE ID = "
                        + resourceId
        );

        System.out.println(
                "EXPECTED STATUS = "
                        + expectedStatus
        );

        System.out.println(
                "EXPECTED FIELDS = "
                        + expectedFields
        );

        System.out.println(
                "===================================="
        );

        return regressionCase;
    }

    // =========================================================
// CREATE REGRESSION CASE WITH JSON + LIFECYCLE
// =========================================================

    private RuntimeRegressionCase createRegressionCase(
            String httpMethod,
            String endpoint,
            String resourceId,
            int expectedStatus,
            JsonNode expectedJson,
            String setupHttpMethod,
            String setupEndpoint,
            String setupRequestBody,
            String mutationHttpMethod,
            String mutationEndpoint,
            String mutationRequestBody,
            String cleanupHttpMethod,
            String cleanupEndpoint
    ) {

        Map<String, String> expectedFields =
                new LinkedHashMap<>();

        if (
                expectedJson != null
                        && expectedJson.isObject()
        ) {

            var fields =
                    expectedJson.propertyNames();

            for (
                    String field :
                    fields
            ) {

                if (
                        field == null
                                || field.isBlank()
                ) {
                    continue;
                }

                JsonNode value =
                        expectedJson.get(
                                field
                        );

                if (
                        value == null
                ) {
                    continue;
                }

                expectedFields.put(
                        field,
                        value.toString()
                );
            }
        }

        RuntimeRegressionCase regressionCase =
                new RuntimeRegressionCase(
                        httpMethod,
                        endpoint,
                        resourceId,
                        expectedStatus,
                        expectedFields,
                        setupHttpMethod,
                        setupEndpoint,
                        setupRequestBody,
                        mutationHttpMethod,
                        mutationEndpoint,
                        mutationRequestBody,
                        cleanupHttpMethod,
                        cleanupEndpoint
                );

        System.out.println(
                "===================================="
        );

        System.out.println(
                "RUNTIME REGRESSION CASE CREATED"
        );

        System.out.println(
                "HTTP METHOD = "
                        + httpMethod
        );

        System.out.println(
                "ENDPOINT = "
                        + endpoint
        );

        System.out.println(
                "RESOURCE ID = "
                        + resourceId
        );

        System.out.println(
                "EXPECTED STATUS = "
                        + expectedStatus
        );

        System.out.println(
                "EXPECTED FIELDS = "
                        + expectedFields
        );

        System.out.println(
                "SETUP METHOD = "
                        + setupHttpMethod
        );

        System.out.println(
                "SETUP ENDPOINT = "
                        + setupEndpoint
        );

        System.out.println(
                "MUTATION METHOD = "
                        + mutationHttpMethod
        );

        System.out.println(
                "MUTATION ENDPOINT = "
                        + mutationEndpoint
        );

        System.out.println(
                "MUTATION REQUEST BODY = "
                        + mutationRequestBody
        );

        System.out.println(
                "CLEANUP METHOD = "
                        + cleanupHttpMethod
        );

        System.out.println(
                "CLEANUP ENDPOINT = "
                        + cleanupEndpoint
        );

        System.out.println(
                "===================================="
        );

        return regressionCase;
    }

    // =========================================================
// CREATE REGRESSION CASE WITH EXPECTED FIELD MAP + LIFECYCLE
// =========================================================

    private RuntimeRegressionCase createRegressionCaseWithExpectedFields(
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

        Map<String, String> safeExpectedFields =
                expectedFields == null
                        ? new LinkedHashMap<String, String>()
                        : new LinkedHashMap<String, String>(
                        expectedFields
                );

        RuntimeRegressionCase regressionCase =
                new RuntimeRegressionCase(
                        httpMethod,
                        endpoint,
                        resourceId,
                        expectedStatus,
                        safeExpectedFields,
                        setupHttpMethod,
                        setupEndpoint,
                        setupRequestBody,
                        mutationHttpMethod,
                        mutationEndpoint,
                        mutationRequestBody,
                        cleanupHttpMethod,
                        cleanupEndpoint
                );

        System.out.println(
                "===================================="
        );

        System.out.println(
                "RUNTIME REGRESSION CASE CREATED"
        );

        System.out.println(
                "HTTP METHOD = "
                        + httpMethod
        );

        System.out.println(
                "ENDPOINT = "
                        + endpoint
        );

        System.out.println(
                "RESOURCE ID = "
                        + resourceId
        );

        System.out.println(
                "EXPECTED STATUS = "
                        + expectedStatus
        );

        System.out.println(
                "EXPECTED FIELDS = "
                        + safeExpectedFields
        );

        System.out.println(
                "SETUP METHOD = "
                        + setupHttpMethod
        );

        System.out.println(
                "SETUP ENDPOINT = "
                        + setupEndpoint
        );

        System.out.println(
                "MUTATION METHOD = "
                        + mutationHttpMethod
        );

        System.out.println(
                "MUTATION ENDPOINT = "
                        + mutationEndpoint
        );

        System.out.println(
                "MUTATION REQUEST BODY = "
                        + mutationRequestBody
        );

        System.out.println(
                "CLEANUP METHOD = "
                        + cleanupHttpMethod
        );

        System.out.println(
                "CLEANUP ENDPOINT = "
                        + cleanupEndpoint
        );

        System.out.println(
                "===================================="
        );

        return regressionCase;
    }

    // =========================================================
    // COMPARE GET RESPONSES
    // =========================================================

    private VerificationResult compareGetResponses(
            String targetEndpoint,
            RuntimeHttpResult targetResult,
            String referencePath,
            RuntimeHttpResult referenceResult,
            List<String> fields
    ) {

        if (
                targetResult == null
        ) {

            return VerificationResult.failed(
                    "Target GET result is null."
            );
        }

        if (
                referenceResult == null
        ) {

            return VerificationResult.failed(
                    "Reference GET result is null."
            );
        }

        if (
                targetResult.getStatusCode() == 404
                        && referenceResult.getStatusCode() == 404
        ) {

            String targetBody =
                    targetResult.getBody();

            String referenceBody =
                    referenceResult.getBody();

            boolean targetHasErrorPayload =
                    targetBody != null
                            && (
                            targetBody
                                    .toLowerCase()
                                    .contains("\"error\"")
                                    || targetBody
                                    .toLowerCase()
                                    .contains("\"exception\"")
                                    || targetBody
                                    .toLowerCase()
                                    .contains("\"trace\"")
                    );

            boolean referenceHasErrorPayload =
                    referenceBody != null
                            && (
                            referenceBody
                                    .toLowerCase()
                                    .contains("\"error\"")
                                    || referenceBody
                                    .toLowerCase()
                                    .contains("\"exception\"")
                                    || referenceBody
                                    .toLowerCase()
                                    .contains("\"trace\"")
                    );

            System.out.println(
                    "404 ERROR PAYLOAD CHECK - TARGET = "
                            + targetHasErrorPayload
            );

            System.out.println(
                    "404 ERROR PAYLOAD CHECK - REFERENCE = "
                            + referenceHasErrorPayload
            );

            if (
                    targetHasErrorPayload
                            || referenceHasErrorPayload
            ) {

                return VerificationResult.failed(
                        "Runtime endpoint returned an error response.\n"
                                + "Target endpoint: "
                                + targetEndpoint
                                + "\n"
                                + "Target HTTP status: "
                                + targetResult.getStatusCode()
                                + "\n"
                                + "Target response body: "
                                + targetBody
                                + "\n"
                                + "Reference endpoint: "
                                + referencePath
                                + "\n"
                                + "Reference HTTP status: "
                                + referenceResult.getStatusCode()
                                + "\n"
                                + "Reference response body: "
                                + referenceBody
                );
            }

            return VerificationResult.success(
                    "Runtime verification passed.\n"
                            + "Target returned HTTP 404.\n"
                            + "Related GET-by-ID endpoint also returned HTTP 404.\n"
                            + "Result: requested resource does not exist."
            );
        }



        if (
                isFailureStatus(
                        targetResult.getStatusCode()
                )
        ) {

            return VerificationResult.failed(
                    buildHttpFailureMessage(
                            "Target endpoint",
                            targetEndpoint,
                            targetResult
                    )
            );
        }

        if (
                isFailureStatus(
                        referenceResult.getStatusCode()
                )
        ) {

            return VerificationResult.failed(
                    buildHttpFailureMessage(
                            "Reference endpoint",
                            referencePath,
                            referenceResult
                    )
            );
        }

        JsonNode targetJson =
                parseJsonObject(
                        targetResult.getBody()
                );

        JsonNode referenceJson =
                parseJsonObject(
                        referenceResult.getBody()
                );

        if (
                targetJson == null
                        || referenceJson == null
        ) {

            return VerificationResult.failed(
                    "GET comparison returned invalid JSON."
            );
        }

        if (
                fields != null
                        && !fields.isEmpty()
        ) {

            for (
                    String field :
                    fields
            ) {

                JsonNode expected =
                        referenceJson.get(
                                field
                        );

                JsonNode actual =
                        targetJson.get(
                                field
                        );

                if (
                        expected == null
                                || actual == null
                                || !expected.equals(
                                actual
                        )
                ) {

                    return VerificationResult.failed(
                            "Runtime verification failed.\n"
                                    + "Endpoint: "
                                    + targetEndpoint
                                    + "\n"
                                    + "Field: "
                                    + field
                                    + "\n"
                                    + "Expected: "
                                    + (
                                    expected == null
                                            ? "MISSING"
                                            : expected.toString()
                            )
                                    + "\n"
                                    + "Actual: "
                                    + (
                                    actual == null
                                            ? "MISSING"
                                            : actual.toString()
                            )
                    );
                }
            }

            return VerificationResult.success(
                    "Runtime verification passed.\n"
                            + "Endpoint: "
                            + targetEndpoint
                            + "\n"
                            + "Fields verified: "
                            + fields.size()
            );
        }

        return VerificationResult.success(
                "Runtime verification passed.\n"
                        + "Endpoint: "
                        + targetEndpoint
        );
    }

    // =========================================================
// DETECT RUNTIME ERROR PAYLOAD
// =========================================================

    private boolean containsRuntimeErrorPayload(
            String body
    ) {

        if (
                body == null
                        || body.isBlank()
        ) {

            return false;
        }

        String normalized =
                body.trim()
                        .toLowerCase();

        return normalized.contains("\"error\"")
                || normalized.contains("\"exception\"")
                || normalized.contains("\"trace\"");
    }


    // =========================================================
    // QUERY PARAMETER VALIDATION
    // =========================================================

    private String validateQueryParameters(
            String targetEndpoint,
            JsonNode targetJson
    ) {

        if (
                targetEndpoint == null
                        || targetEndpoint.isBlank()
                        || !targetEndpoint.contains("?")
                        || targetJson == null
                        || !targetJson.isObject()
        ) {

            return null;
        }

        String queryString =
                targetEndpoint.substring(
                        targetEndpoint.indexOf(
                                '?'
                        ) + 1
                );

        if (
                queryString.isBlank()
        ) {

            return null;
        }

        String[] parameters =
                queryString.split(
                        "&"
                );

        for (
                String parameter :
                parameters
        ) {

            if (
                    parameter.isBlank()
                            || !parameter.contains("=")
            ) {

                continue;
            }

            String[] parts =
                    parameter.split(
                            "=",
                            2
                    );

            String parameterName =
                    java.net.URLDecoder.decode(
                            parts[0],
                            java.nio.charset.StandardCharsets.UTF_8
                    );

            String expectedValue =
                    java.net.URLDecoder.decode(
                            parts[1],
                            java.nio.charset.StandardCharsets.UTF_8
                    );

            expectedValue =
                    normalizeQueryValue(
                            expectedValue
                    );

            JsonNode responseValue =
                    targetJson.get(
                            parameterName
                    );

            if (
                    responseValue != null
                            && !responseValue.isNull()
            ) {

                String rawActual =
                        responseValue.asString();

                String actualValue =
                        normalizeQueryValue(
                                rawActual
                        );

                System.out.println(
                        "QUERY PARAMETER = "
                                + parameterName
                                + " | EXPECTED = "
                                + expectedValue
                                + " | ACTUAL = "
                                + actualValue
                );

                if (
                        !expectedValue.equals(
                                actualValue
                        )
                ) {

                    return
                            "Query parameter verification failed.\n"
                                    + "Parameter: "
                                    + parameterName
                                    + "\n"
                                    + "Expected: "
                                    + expectedValue
                                    + "\n"
                                    + "Actual response value: "
                                    + actualValue
                                    + "\n"
                                    + "Endpoint: "
                                    + targetEndpoint;
                }
            }
        }

        return null;
    }

    // =========================================================
    // NORMALIZE QUERY VALUE
    // =========================================================

    private String normalizeQueryValue(
            String value
    ) {

        if (
                value == null
        ) {

            return null;
        }

        return value
                .replace(
                        "\\@",
                        "@"
                )
                .trim();
    }

    // =========================================================
    // JSON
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

    private String getText(
            JsonNode node,
            String field
    ) {

        if (
                node == null
                        || field == null
        ) {

            return null;
        }

        JsonNode value =
                node.get(
                        field
                );

        if (
                value == null
                        || value.isNull()
        ) {

            return null;
        }

        return value.asString();
    }

    // =========================================================
    // JSON ESCAPE
    // =========================================================

    private String escapeJson(
            String value
    ) {

        if (
                value == null
        ) {

            return "";
        }

        return value
                .replace(
                        "\\",
                        "\\\\"
                )
                .replace(
                        "\"",
                        "\\\""
                )
                .replace(
                        "\n",
                        "\\n"
                )
                .replace(
                        "\r",
                        "\\r"
                )
                .replace(
                        "\t",
                        "\\t"
                );
    }

    // =========================================================
    // HTTP
    // =========================================================

    private boolean isFailureStatus(
            int statusCode
    ) {

        return statusCode < 200
                || statusCode >= 300;
    }

    private boolean isNonJsonContentType(
            String contentType
    ) {

        if (
                contentType == null
                        || contentType.isBlank()
        ) {

            return false;
        }

        String normalized =
                contentType
                        .toLowerCase(
                                Locale.ROOT
                        )
                        .trim();

        return !normalized.startsWith(
                "application/json"
        )
                && !normalized.contains(
                "+json"
        );
    }

    private String buildHttpFailureMessage(
            String endpointType,
            String endpoint,
            RuntimeHttpResult result
    ) {

        if (
                result == null
        ) {

            return endpointType
                    + " returned no HTTP result.\n"
                    + "Endpoint: "
                    + endpoint;
        }

        return endpointType
                + " returned a non-success HTTP status.\n"
                + "Endpoint: "
                + endpoint
                + "\n"
                + "HTTP status: "
                + result.getStatusCode()
                + "\n"
                + "Content-Type: "
                + result.getContentType()
                + "\n"
                + "Response body: "
                + result.getBody();
    }

    // =========================================================
    // GET RESULT
    // =========================================================

    private RuntimeHttpResult getHttpResult(
            String url
    ) {

        return executeHttpRequest(
                url,
                "GET",
                null
        );
    }

    // =========================================================
    // GENERIC HTTP EXECUTOR
    // =========================================================

    private RuntimeHttpResult executeHttpRequest(
            String url,
            String method,
            String requestBody
    ) {

        if (
                url == null
                        || url.isBlank()
        ) {

            throw new IllegalArgumentException(
                    "HTTP request URL cannot be empty."
            );
        }

        if (
                method == null
                        || method.isBlank()
        ) {

            throw new IllegalArgumentException(
                    "HTTP request method cannot be empty."
            );
        }

        HttpMethod httpMethod;

        try {

            httpMethod =
                    HttpMethod.valueOf(
                            method
                                    .trim()
                                    .toUpperCase(
                                            Locale.ROOT
                                    )
                    );

        } catch (IllegalArgumentException ex) {

            throw new IllegalArgumentException(
                    "Unsupported HTTP method: "
                            + method,
                    ex
            );
        }

        WebClient.RequestBodySpec request =
                webClient
                        .method(
                                httpMethod
                        )
                        .uri(
                                url
                        )
                        .header(
                                "Accept",
                                "application/json"
                        );

        WebClient.RequestHeadersSpec<?> preparedRequest;

        if (
                requestBody != null
                        && !requestBody.isBlank()
        ) {

            preparedRequest =
                    request
                            .header(
                                    "Content-Type",
                                    "application/json"
                            )
                            .bodyValue(
                                    requestBody
                            );

        } else {

            preparedRequest =
                    request;
        }

        return preparedRequest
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
    // DESCRIPTOR HTTP EXECUTOR
    // =========================================================

    private RuntimeHttpResult executeHttpRequest(
            String baseUrl,
            RuntimeEndpointDiscoveryService.EndpointDescriptor endpoint,
            String concretePath,
            String requestBody
    ) {

        if (
                endpoint == null
        ) {

            throw new IllegalArgumentException(
                    "Endpoint descriptor cannot be null."
            );
        }

        if (
                baseUrl == null
                        || baseUrl.isBlank()
        ) {

            throw new IllegalArgumentException(
                    "Base URL cannot be empty."
            );
        }

        if (
                concretePath == null
                        || concretePath.isBlank()
        ) {

            throw new IllegalArgumentException(
                    "Concrete HTTP path cannot be empty."
            );
        }

        return executeHttpRequest(
                baseUrl + concretePath,
                endpoint.getHttpMethod(),
                requestBody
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
                            "RUNTIME SERVER PROCESS EXITED BEFORE READY"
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
                            "RUNTIME SERVER PORT READY"
                    );

                    System.out.println(
                            "RUNTIME SERVER = "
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

            log.error(
                    "Runtime server wait failed",
                    ex
            );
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
                        descendants.stream()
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

    @lombok.Getter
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
// VALIDATION CONSTRAINT MODEL
// =========================================================

    private static class ValidationConstraint {

        private final String fieldName;
        private final String constraintName;
        private final String parameters;

        private ValidationConstraint(
                String fieldName,
                String constraintName,
                String parameters
        ) {
            this.fieldName = fieldName;
            this.constraintName = constraintName;
            this.parameters = parameters;
        }

        public String getFieldName() {
            return fieldName;
        }

        public String getConstraintName() {
            return constraintName;
        }

        public String getParameters() {
            return parameters;
        }
    }

    // =========================================================
    // FIELD MISMATCH EXCEPTION
    // =========================================================

    private static class RuntimeVerificationFieldMismatchException
            extends RuntimeException {

        private RuntimeVerificationFieldMismatchException(
                String method,
                String endpoint,
                String field,
                String expected,
                String actual
        ) {

            super(
                    method
                            + " verification failed.\n"
                            + "Endpoint: "
                            + endpoint
                            + "\n"
                            + "Field: "
                            + field
                            + "\n"
                            + "Expected: "
                            + expected
                            + "\n"
                            + "Actual: "
                            + actual
            );
        }
    }

    // =========================================================
// VERIFICATION RESULT
// =========================================================

    public static class VerificationResult {

        private final boolean success;

        private final String message;

        private final RuntimeRegressionCase regressionCase;


        private VerificationResult(
                boolean success,
                String message,
                RuntimeRegressionCase regressionCase
        ) {

            this.success =
                    success;

            this.message =
                    message;

            this.regressionCase =
                    regressionCase;
        }


        // =========================================================
        // FAILED
        // =========================================================

        public static VerificationResult failed(
                String message
        ) {

            return new VerificationResult(
                    false,
                    message,
                    null
            );
        }


        // =========================================================
        // SUCCESS WITHOUT REGRESSION CASE
        // =========================================================

        public static VerificationResult success(
                String message
        ) {

            return new VerificationResult(
                    true,
                    message,
                    null
            );
        }


        // =========================================================
        // SUCCESS WITH REGRESSION CASE
        // =========================================================

        public static VerificationResult success(
                String message,
                RuntimeRegressionCase regressionCase
        ) {

            return new VerificationResult(
                    true,
                    message,
                    regressionCase
            );
        }


        // =========================================================
        // GETTERS
        // =========================================================

        public boolean isSuccess() {

            return success;
        }


        public String getMessage() {

            return message;
        }

        public String getOutput() {

            return message;
        }

        public RuntimeRegressionCase getRegressionCase() {

            return regressionCase;
        }
    }
}
