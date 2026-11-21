package com.aiforge.backend.service;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.springframework.stereotype.Service;

@Service
public class RuntimeEndpointDiscoveryService {

    // =========================================================
    // CONTROLLER DISCOVERY
    // =========================================================

    private static final Pattern CONTROLLER_PATTERN =
            Pattern.compile(
                    "@(?:RestController|Controller)\\b",
                    Pattern.MULTILINE
            );

    private static final Pattern CLASS_NAME_PATTERN =
            Pattern.compile(
                    "\\bclass\\s+([A-Za-z_$][A-Za-z0-9_$]*)"
            );

    // =========================================================
    // REQUEST MAPPING DISCOVERY
    // =========================================================

    private static final Pattern CLASS_REQUEST_MAPPING_PATTERN =
            Pattern.compile(
                    "@RequestMapping\\b\\s*(?:\\((.*?)\\))?",
                    Pattern.DOTALL
            );

    private static final Pattern METHOD_MAPPING_PATTERN =
            Pattern.compile(
                    "@(GetMapping|PostMapping|PutMapping|PatchMapping|DeleteMapping|RequestMapping)\\b"
                            + "\\s*(?:\\((.*?)\\))?",
                    Pattern.DOTALL
            );

    private static final Pattern HTTP_METHOD_PATTERN =
            Pattern.compile(
                    "RequestMethod\\.([A-Z]+)"
            );

    private static final Pattern PATH_ATTRIBUTE_VALUE_PATTERN =
            Pattern.compile(
                    "\\b(?:value|path)\\s*=\\s*(\\{[^}]*\\}|\"[^\"]*\"|'[^']*')",
                    Pattern.DOTALL
            );

    private static final Pattern STRING_PATTERN =
            Pattern.compile(
                    "\"([^\"]*)\""
            );

    // =========================================================
    // METHOD DISCOVERY
    // =========================================================

    private static final Pattern METHOD_NAME_PATTERN =
            Pattern.compile(
                    "(?:public|protected|private)?"
                            + "\\s*"
                            + "(?:static\\s+)?"
                            + "(?:final\\s+)?"
                            + "[A-Za-z_$][A-Za-z0-9_$<>\\[\\],.?\\s]*"
                            + "\\s+"
                            + "([A-Za-z_$][A-Za-z0-9_$]*)"
                            + "\\s*\\("
            );

    // =========================================================
    // SPRING PARAMETER DISCOVERY
    // =========================================================

    private static final Pattern PATH_VARIABLE_PATTERN =
            Pattern.compile(
                    "@PathVariable\\s*"
                            + "(?:\\(([^)]*)\\))?"
                            + "(?:\\s+@\\w+(?:\\([^)]*\\))?)*"
                            + "\\s*"
                            + "(?:final\\s+)?"
                            + "[A-Za-z_$][A-Za-z0-9_$<>\\[\\],.?\\s]*"
                            + "\\s+"
                            + "([A-Za-z_$][A-Za-z0-9_$]*)"
            );

    private static final Pattern REQUEST_PARAM_PATTERN =
            Pattern.compile(
                    "@RequestParam\\s*"
                            + "(?:\\(([^)]*)\\))?"
                            + "(?:\\s+@\\w+(?:\\([^)]*\\))?)*"
                            + "\\s*"
                            + "(?:final\\s+)?"
                            + "[A-Za-z_$][A-Za-z0-9_$<>\\[\\],.?\\s]*"
                            + "\\s+"
                            + "([A-Za-z_$][A-Za-z0-9_$]*)"
            );

    private static final Pattern REQUEST_BODY_PATTERN =
            Pattern.compile(
                    "@RequestBody\\s*"
                            + "(?:\\(([^)]*)\\))?"
                            + "(?:\\s+@\\w+(?:\\([^)]*\\))?)*"
                            + "\\s*"
                            + "(?:final\\s+)?"
                            + "([A-Za-z_$][A-Za-z0-9_$<>\\[\\],.?\\s]*)"
                            + "\\s+"
                            + "([A-Za-z_$][A-Za-z0-9_$]*)"
            );

    // =========================================================
    // JAVA TYPE DISCOVERY
    // =========================================================

    private static final Pattern TYPE_DECLARATION_PATTERN =
            Pattern.compile(
                    "\\b(?:class|record)\\s+([A-Za-z_$][A-Za-z0-9_$]*)"
            );

    private static final Pattern RECORD_DECLARATION_PATTERN =
            Pattern.compile(
                    "\\brecord\\s+([A-Za-z_$][A-Za-z0-9_$]*)\\s*\\((.*?)\\)",
                    Pattern.DOTALL
            );

    private static final Pattern PATH_TEMPLATE_VARIABLE_PATTERN =
            Pattern.compile(
                    "\\{([^}]+)}"
            );

    // =========================================================
    // DISCOVER ALL ENDPOINTS
    // =========================================================

    public List<EndpointDescriptor> discoverEndpoints(
            String projectPath
    ) {

        if (
                projectPath == null
                        || projectPath.isBlank()
        ) {

            return Collections.emptyList();
        }

        Path root =
                Paths.get(
                                projectPath
                        )
                        .toAbsolutePath()
                        .normalize();

        Path javaRoot =
                root.resolve(
                        "src/main/java"
                );

        if (
                !Files.exists(javaRoot)
                        || !Files.isDirectory(javaRoot)
        ) {

            System.out.println(
                    "RUNTIME ENDPOINT DISCOVERY SKIPPED"
            );

            System.out.println(
                    "JAVA SOURCE ROOT NOT FOUND = "
                            + javaRoot
            );

            return Collections.emptyList();
        }

        List<EndpointDescriptor> endpoints =
                new ArrayList<>();

        try {

            try (
                    var stream =
                            Files.walk(
                                    javaRoot
                            )
            ) {

                stream
                        .filter(
                                Files::isRegularFile
                        )
                        .filter(
                                path ->
                                        path.toString()
                                                .endsWith(
                                                        ".java"
                                                )
                        )
                        .forEach(
                                file ->
                                        discoverFromFile(
                                                root,
                                                file,
                                                endpoints
                                        )
                        );
            }

        } catch (IOException ex) {

            System.out.println(
                    "RUNTIME ENDPOINT DISCOVERY ERROR = "
                            + ex.getMessage()
            );
        }

        endpoints.sort(
                (a, b) -> {

                    int methodCompare =
                            a.getHttpMethod()
                                    .compareTo(
                                            b.getHttpMethod()
                                    );

                    if (
                            methodCompare != 0
                    ) {

                        return methodCompare;
                    }

                    int pathCompare =
                            a.getPath()
                                    .compareTo(
                                            b.getPath()
                                    );

                    if (
                            pathCompare != 0
                    ) {

                        return pathCompare;
                    }

                    return a.getSourceFile()
                            .compareTo(
                                    b.getSourceFile()
                            );
                }
        );

        System.out.println(
                "===================================="
        );

        System.out.println(
                "RUNTIME ENDPOINT DISCOVERY"
        );

        System.out.println(
                "PROJECT = "
                        + root
        );

        System.out.println(
                "ENDPOINT COUNT = "
                        + endpoints.size()
        );

        for (
                EndpointDescriptor endpoint :
                endpoints
        ) {

            System.out.println(
                    "DISCOVERED ENDPOINT = "
                            + endpoint.getHttpMethod()
                            + " "
                            + endpoint.getPath()
            );

            System.out.println(
                    "CONTROLLER = "
                            + endpoint.getControllerClass()
            );

            System.out.println(
                    "METHOD = "
                            + endpoint.getMethodName()
            );

            System.out.println(
                    "FILE = "
                            + endpoint.getSourceFile()
            );

            System.out.println(
                    "PATH VARIABLES = "
                            + endpoint.getPathVariables()
            );

            System.out.println(
                    "REQUEST PARAMS = "
                            + endpoint.getRequestParameters()
            );

            System.out.println(
                    "REQUEST BODY TYPE = "
                            + endpoint.getRequestBodyType()
            );

            System.out.println(
                    "REQUEST BODY FIELDS = "
                            + endpoint.getRequestBodyFields()
            );
        }

        System.out.println(
                "===================================="
        );

        return endpoints;
    }

    // =========================================================
    // RESOLVE REQUESTED ENDPOINT
    // =========================================================

    public EndpointDescriptor resolveEndpoint(
            String projectPath,
            String httpMethod,
            String requestedEndpoint
    ) {

        if (
                projectPath == null
                        || projectPath.isBlank()
                        || httpMethod == null
                        || httpMethod.isBlank()
                        || requestedEndpoint == null
                        || requestedEndpoint.isBlank()
        ) {

            return null;
        }

        List<EndpointDescriptor> endpoints =
                discoverEndpoints(
                        projectPath
                );

        if (
                endpoints == null
                        || endpoints.isEmpty()
        ) {

            return null;
        }

        String normalizedMethod =
                httpMethod
                        .trim()
                        .toUpperCase(
                                Locale.ROOT
                        );

        String requestedPath =
                extractPathOnly(
                        requestedEndpoint
                );

        EndpointDescriptor bestMatch =
                null;

        int bestScore =
                Integer.MIN_VALUE;

        for (
                EndpointDescriptor endpoint :
                endpoints
        ) {

            if (
                    endpoint == null
            ) {

                continue;
            }

            String endpointMethod =
                    endpoint.getHttpMethod();

            if (
                    endpointMethod == null
                            || endpointMethod.isBlank()
            ) {

                continue;
            }

            if (
                    !"ANY".equalsIgnoreCase(
                            endpointMethod
                    )
                            && !normalizedMethod.equalsIgnoreCase(
                            endpointMethod
                    )
            ) {

                continue;
            }

            if (
                    !pathMatches(
                            endpoint.getPath(),
                            requestedPath
                    )
            ) {

                continue;
            }

            int score =
                    pathMatchScore(
                            endpoint.getPath(),
                            requestedPath
                    );

            if (
                    "ANY".equalsIgnoreCase(
                            endpointMethod
                    )
            ) {

                score -= 10;
            }

            if (
                    score > bestScore
            ) {

                bestScore =
                        score;

                bestMatch =
                        endpoint;
            }
        }

        if (
                bestMatch != null
        ) {

            System.out.println(
                    "===================================="
            );

            System.out.println(
                    "RUNTIME ENDPOINT RESOLVED"
            );

            System.out.println(
                    "REQUEST METHOD = "
                            + normalizedMethod
            );

            System.out.println(
                    "REQUEST PATH = "
                            + requestedPath
            );

            System.out.println(
                    "DISCOVERED PATH = "
                            + bestMatch.getPath()
            );

            System.out.println(
                    "CONTROLLER = "
                            + bestMatch.getControllerClass()
            );

            System.out.println(
                    "METHOD = "
                            + bestMatch.getMethodName()
            );

            System.out.println(
                    "SOURCE FILE = "
                            + bestMatch.getSourceFile()
            );

            System.out.println(
                    "PATH VARIABLES = "
                            + bestMatch.getPathVariables()
            );

            System.out.println(
                    "REQUEST PARAMETERS = "
                            + bestMatch.getRequestParameters()
            );

            System.out.println(
                    "REQUEST BODY TYPE = "
                            + bestMatch.getRequestBodyType()
            );

            System.out.println(
                    "REQUEST BODY FIELDS = "
                            + bestMatch.getRequestBodyFields()
            );

            System.out.println(
                    "MATCH SCORE = "
                            + bestScore
            );

            System.out.println(
                    "===================================="
            );

            return bestMatch;
        }

        System.out.println(
                "===================================="
        );

        System.out.println(
                "RUNTIME ENDPOINT NOT RESOLVED"
        );

        System.out.println(
                "REQUEST METHOD = "
                        + normalizedMethod
        );

        System.out.println(
                "REQUEST ENDPOINT = "
                        + requestedEndpoint
        );

        System.out.println(
                "===================================="
        );

        return null;
    }

    // =========================================================
    // FIND RELATED GET-BY-ID ENDPOINT
    //
    // PUT    /customers/{id}       -> GET /customers/{id}
    // PATCH  /products/{id}        -> GET /products/{id}
    // DELETE /orders/{id}          -> GET /orders/{id}
    //
    // POST   /customers            -> GET /customers/{id}
    // POST   /customers/{id}/orders
    //        -> GET /customers/{id}/orders/{orderId}
    // =========================================================

    public EndpointDescriptor findRelatedGetByIdEndpoint(
            String projectPath,
            EndpointDescriptor mutationEndpoint
    ) {

        if (
                projectPath == null
                        || projectPath.isBlank()
                        || mutationEndpoint == null
        ) {

            return null;
        }

        String mutationMethod =
                mutationEndpoint
                        .getHttpMethod()
                        .toUpperCase(
                                Locale.ROOT
                        );

        if (
                "GET".equals(
                        mutationMethod
                )
        ) {

            return mutationEndpoint;
        }

        List<EndpointDescriptor> endpoints =
                discoverEndpoints(
                        projectPath
                );

        if (
                endpoints == null
                        || endpoints.isEmpty()
        ) {

            return null;
        }

        String mutationPath =
                cleanEndpointPath(
                        mutationEndpoint.getPath()
                );

        // =====================================================
        // PUT / PATCH / DELETE
        //
        // Exact same normalized route.
        // =====================================================

        if (
                "PUT".equals(mutationMethod)
                        || "PATCH".equals(mutationMethod)
                        || "DELETE".equals(mutationMethod)
        ) {

            String normalizedMutationPath =
                    normalizePathTemplate(
                            mutationPath
                    );

            EndpointDescriptor bestCandidate =
                    null;

            int bestScore =
                    Integer.MIN_VALUE;

            for (
                    EndpointDescriptor candidate :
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
                        cleanEndpointPath(
                                candidate.getPath()
                        );

                String normalizedCandidatePath =
                        normalizePathTemplate(
                                candidatePath
                        );

                if (
                        !normalizedMutationPath.equals(
                                normalizedCandidatePath
                        )
                ) {

                    continue;
                }

                int score =
                        scoreSamePathTemplate(
                                normalizedMutationPath,
                                normalizedCandidatePath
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

            if (
                    bestCandidate != null
            ) {

                System.out.println(
                        "RELATED GET ENDPOINT FOUND"
                );

                System.out.println(
                        "MUTATION = "
                                + mutationMethod
                                + " "
                                + mutationPath
                );

                System.out.println(
                        "GET = GET "
                                + bestCandidate.getPath()
                );

                System.out.println(
                        "MATCH SCORE = "
                                + bestScore
                );
            }

            return bestCandidate;
        }

        // =====================================================
        // POST
        //
        // The related GET-by-ID should have exactly one
        // additional final path variable.
        // =====================================================

        if (
                "POST".equals(
                        mutationMethod
                )
        ) {

            String normalizedBasePath =
                    normalizePathTemplate(
                            mutationPath
                    );

            String[] baseSegments =
                    splitPath(
                            normalizedBasePath
                    );

            EndpointDescriptor bestCandidate =
                    null;

            int bestScore =
                    Integer.MIN_VALUE;

            for (
                    EndpointDescriptor candidate :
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
                        cleanEndpointPath(
                                candidate.getPath()
                        );

                String normalizedCandidatePath =
                        normalizePathTemplate(
                                candidatePath
                        );

                String[] candidateSegments =
                        splitPath(
                                normalizedCandidatePath
                        );

                if (
                        candidateSegments.length
                                != baseSegments.length + 1
                ) {

                    continue;
                }

                String lastSegment =
                        candidateSegments[
                                candidateSegments.length - 1
                                ];

                if (
                        !isPathVariable(
                                lastSegment
                        )
                ) {

                    continue;
                }

                boolean prefixMatches =
                        true;

                int score =
                        0;

                for (
                        int index = 0;
                        index < baseSegments.length;
                        index++
                ) {

                    String baseSegment =
                            baseSegments[index];

                    String candidateSegment =
                            candidateSegments[index];

                    if (
                            isPathVariable(
                                    baseSegment
                            )
                    ) {

                        if (
                                !isPathVariable(
                                        candidateSegment
                                )
                        ) {

                            prefixMatches =
                                    false;

                            break;
                        }

                        score += 3;

                        continue;
                    }

                    if (
                            isPathVariable(
                                    candidateSegment
                            )
                    ) {

                        prefixMatches =
                                false;

                        break;
                    }

                    if (
                            baseSegment.equalsIgnoreCase(
                                    candidateSegment
                            )
                    ) {

                        score += 10;

                    } else {

                        prefixMatches =
                                false;

                        break;
                    }
                }

                if (
                        !prefixMatches
                ) {

                    continue;
                }

                // Final GET id variable.
                score += 20;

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
            ) {

                System.out.println(
                        "RELATED GET ENDPOINT FOUND"
                );

                System.out.println(
                        "POST = POST "
                                + mutationPath
                );

                System.out.println(
                        "GET = GET "
                                + bestCandidate.getPath()
                );

                System.out.println(
                        "MATCH SCORE = "
                                + bestScore
                );
            }

            return bestCandidate;
        }

        return null;
    }

    // =========================================================
    // SAME PATH TEMPLATE SCORE
    // =========================================================

    private int scoreSamePathTemplate(
            String firstPath,
            String secondPath
    ) {

        String[] first =
                splitPath(
                        firstPath
                );

        String[] second =
                splitPath(
                        secondPath
                );

        if (
                first.length != second.length
        ) {

            return Integer.MIN_VALUE;
        }

        int score =
                0;

        for (
                int index = 0;
                index < first.length;
                index++
        ) {

            String left =
                    first[index];

            String right =
                    second[index];

            if (
                    isPathVariable(left)
                            && isPathVariable(right)
            ) {

                score += 3;

            } else if (
                    left.equalsIgnoreCase(right)
            ) {

                score += 10;
            }
        }

        return score;
    }

    // =========================================================
    // CLEAN ENDPOINT PATH
    // =========================================================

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
                cleaned.indexOf("?");

        if (
                queryIndex >= 0
        ) {

            cleaned =
                    cleaned.substring(
                            0,
                            queryIndex
                    );
        }

        return normalizePath(
                cleaned
        );
    }

    // =========================================================
    // NORMALIZE PATH TEMPLATE
    //
    // /customers/{customerId}
    // /customers/{id}
    //
    // both become:
    //
    // /customers/{}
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
                        || "/".equals(cleaned)
        ) {

            return cleaned;
        }

        return cleaned.replaceAll(
                "\\{[^}]+\\}",
                "{}"
        );
    }

    // =========================================================
    // SPLIT PATH
    // =========================================================

    private String[] splitPath(
            String path
    ) {

        String normalized =
                normalizePath(
                        path
                );

        if (
                normalized.isBlank()
                        || "/".equals(
                        normalized
                )
        ) {

            return new String[0];
        }

        String value =
                normalized.startsWith("/")
                        ? normalized.substring(1)
                        : normalized;

        if (
                value.isBlank()
        ) {

            return new String[0];
        }

        return value.split(
                "/"
        );
    }

    // =========================================================
    // PATH VARIABLE CHECK
    // =========================================================

    private boolean isPathVariable(
            String segment
    ) {

        if (
                segment == null
                        || segment.isBlank()
        ) {

            return false;
        }

        String value =
                segment.trim();

        return value.startsWith("{")
                && value.endsWith("}");
    }

    // =========================================================
    // EXTRACT PATH WITHOUT QUERY
    // =========================================================

    private String extractPathOnly(
            String endpoint
    ) {

        if (
                endpoint == null
                        || endpoint.isBlank()
        ) {

            return "/";
        }

        String value =
                endpoint.trim();

        int queryIndex =
                value.indexOf('?');

        if (
                queryIndex >= 0
        ) {

            value =
                    value.substring(
                            0,
                            queryIndex
                    );
        }

        return normalizePath(
                value
        );
    }

    // =========================================================
    // PATH MATCHING
    // =========================================================

    private boolean pathMatches(
            String discoveredPath,
            String requestedPath
    ) {

        String discovered =
                normalizePath(
                        discoveredPath
                );

        String requested =
                normalizePath(
                        requestedPath
                );

        if (
                discovered.equals(
                        requested
                )
        ) {

            return true;
        }

        String[] discoveredParts =
                splitPath(
                        discovered
                );

        String[] requestedParts =
                splitPath(
                        requested
                );

        if (
                discoveredParts.length
                        != requestedParts.length
        ) {

            return false;
        }

        for (
                int index = 0;
                index < discoveredParts.length;
                index++
        ) {

            String discoveredPart =
                    discoveredParts[index];

            String requestedPart =
                    requestedParts[index];

            if (
                    isPathVariable(
                            discoveredPart
                    )
            ) {

                continue;
            }

            if (
                    discoveredPart.startsWith("${")
                            && discoveredPart.endsWith("}")
            ) {

                continue;
            }

            if (
                    !discoveredPart.equalsIgnoreCase(
                            requestedPart
                    )
            ) {

                return false;
            }
        }

        return true;
    }

    // =========================================================
    // PATH MATCH SCORE
    //
    // Exact/static endpoint gets higher score than
    // variable endpoint.
    //
    // Example:
    //
    // /students/email
    // /students/{id}
    //
    // request = /students/email
    //
    // exact /students/email wins.
    // =========================================================

    private int pathMatchScore(
            String discoveredPath,
            String requestedPath
    ) {

        String discovered =
                normalizePath(
                        discoveredPath
                );

        String requested =
                normalizePath(
                        requestedPath
                );

        if (
                discovered.equalsIgnoreCase(
                        requested
                )
        ) {

            return 10_000;
        }

        String[] discoveredParts =
                splitPath(
                        discovered
                );

        String[] requestedParts =
                splitPath(
                        requested
                );

        if (
                discoveredParts.length
                        != requestedParts.length
        ) {

            return Integer.MIN_VALUE;
        }

        int score =
                0;

        for (
                int index = 0;
                index < discoveredParts.length;
                index++
        ) {

            String discoveredPart =
                    discoveredParts[index];

            String requestedPart =
                    requestedParts[index];

            if (
                    isPathVariable(
                            discoveredPart
                    )
            ) {

                score += 5;

                continue;
            }

            if (
                    discoveredPart.startsWith("${")
                            && discoveredPart.endsWith("}")
            ) {

                score += 3;

                continue;
            }

            if (
                    discoveredPart.equalsIgnoreCase(
                            requestedPart
                    )
            ) {

                score += 100;

            } else {

                return Integer.MIN_VALUE;
            }
        }

        return score;
    }

    // =========================================================
    // DISCOVER SINGLE JAVA FILE
    // =========================================================

    private void discoverFromFile(
            Path projectRoot,
            Path file,
            List<EndpointDescriptor> endpoints
    ) {

        String source;

        try {

            source =
                    Files.readString(
                            file,
                            StandardCharsets.UTF_8
                    );

        } catch (IOException ex) {

            System.out.println(
                    "FAILED TO READ CONTROLLER FILE = "
                            + file
            );

            return;
        }

        if (
                !CONTROLLER_PATTERN
                        .matcher(source)
                        .find()
        ) {

            return;
        }

        Matcher controllerMatcher =
                CONTROLLER_PATTERN.matcher(
                        source
                );

        Set<Integer> processedClassBraces =
                new LinkedHashSet<>();

        while (
                controllerMatcher.find()
        ) {

            int controllerAnnotationEnd =
                    controllerMatcher.end();

            int nextControllerStart =
                    findNextControllerAnnotationStart(
                            source,
                            controllerAnnotationEnd
                    );

            int classSearchEnd =
                    nextControllerStart >= 0
                            ? nextControllerStart
                            : source.length();

            Matcher classMatcher =
                    CLASS_NAME_PATTERN.matcher(
                            source
                    );

            classMatcher.region(
                    controllerAnnotationEnd,
                    classSearchEnd
            );

            if (
                    !classMatcher.find()
            ) {

                continue;
            }

            String controllerClass =
                    classMatcher.group(1);

            int classOpeningBrace =
                    source.indexOf(
                            "{",
                            classMatcher.end()
                    );

            if (
                    classOpeningBrace < 0
                            || classOpeningBrace >= classSearchEnd
            ) {

                continue;
            }

            if (
                    processedClassBraces.contains(
                            classOpeningBrace
                    )
            ) {

                continue;
            }

            processedClassBraces.add(
                    classOpeningBrace
            );

            int classClosingBrace =
                    findMatchingClosingBrace(
                            source,
                            classOpeningBrace
                    );

            if (
                    classClosingBrace < 0
            ) {

                continue;
            }

            String classArea =
                    source.substring(
                            controllerAnnotationEnd,
                            classOpeningBrace
                    );

            List<String> classPrefixes =
                    extractClassPrefixes(
                            classArea
                    );

            if (
                    classPrefixes.isEmpty()
            ) {

                classPrefixes =
                        List.of("");
            }

            String classBody =
                    source.substring(
                            classOpeningBrace + 1,
                            classClosingBrace
                    );

            discoverControllerMethods(
                    projectRoot,
                    file,
                    controllerClass,
                    classPrefixes,
                    classBody,
                    endpoints
            );
        }
    }

    // =========================================================
    // FIND NEXT CONTROLLER ANNOTATION
    // =========================================================

    private int findNextControllerAnnotationStart(
            String source,
            int start
    ) {

        if (
                source == null
                        || start < 0
                        || start >= source.length()
        ) {

            return -1;
        }

        Matcher matcher =
                CONTROLLER_PATTERN.matcher(
                        source
                );

        matcher.region(
                start,
                source.length()
        );

        if (
                matcher.find()
        ) {

            return matcher.start();
        }

        return -1;
    }

    // =========================================================
    // DISCOVER METHODS INSIDE CONTROLLER
    // =========================================================

    private void discoverControllerMethods(
            Path projectRoot,
            Path file,
            String controllerClass,
            List<String> classPrefixes,
            String classBody,
            List<EndpointDescriptor> endpoints
    ) {

        Matcher methodMatcher =
                METHOD_MAPPING_PATTERN.matcher(
                        classBody
                );

        while (
                methodMatcher.find()
        ) {

            /*
             * Ignore mappings that occur inside nested method bodies
             * or nested classes.
             */
            if (
                    braceDepthAt(
                            classBody,
                            methodMatcher.start()
                    ) != 0
            ) {

                continue;
            }

            String annotationName =
                    methodMatcher.group(1);

            String annotationArguments =
                    methodMatcher.group(2);

            // =====================================================
            // HTTP METHODS
            // =====================================================

            List<String> httpMethods =
                    resolveHttpMethods(
                            annotationName,
                            annotationArguments
                    );

            if (
                    httpMethods.isEmpty()
            ) {

                httpMethods =
                        List.of("UNKNOWN");
            }

            // =====================================================
            // METHOD PATHS
            // =====================================================

            List<String> methodPaths =
                    extractMappingPaths(
                            annotationArguments
                    );

            if (
                    methodPaths.isEmpty()
            ) {

                methodPaths =
                        List.of("");
            }

            // =====================================================
            // SIGNATURE
            // =====================================================

            String afterAnnotation =
                    classBody.substring(
                            methodMatcher.end()
                    );

            String methodName =
                    extractMethodName(
                            afterAnnotation
                    );

            String methodSignature =
                    extractMethodSignature(
                            afterAnnotation
                    );

            // =====================================================
            // PARAMETER INFORMATION
            // =====================================================

            Set<String> pathVariables =
                    extractPathVariableNames(
                            methodSignature
                    );

            Set<String> requestParameters =
                    extractRequestParameterNames(
                            methodSignature
                    );

            String requestBodyType =
                    extractRequestBodyType(
                            methodSignature
                    );

            // =====================================================
            // CREATE ALL PATH COMBINATIONS
            // =====================================================

            for (
                    String classPrefix :
                    classPrefixes
            ) {

                for (
                        String methodPath :
                        methodPaths
                ) {

                    String finalPath =
                            combinePaths(
                                    classPrefix,
                                    methodPath
                            );

                    /*
                     * Path template itself is useful even when
                     * @PathVariable annotation is missing.
                     */
                    LinkedHashSet<String> finalPathVariables =
                            new LinkedHashSet<>(
                                    pathVariables
                            );

                    finalPathVariables.addAll(
                            extractTemplateVariableNames(
                                    finalPath
                            )
                    );

                    List<String> requestBodyFields =
                            extractRequestBodyFields(
                                    projectRoot,
                                    requestBodyType
                            );

                    String relativeFile =
                            projectRoot
                                    .relativize(
                                            file
                                    )
                                    .toString()
                                    .replace(
                                            '\\',
                                            '/'
                                    );

                    for (
                            String httpMethod :
                            httpMethods
                    ) {

                        EndpointDescriptor descriptor =
                                new EndpointDescriptor(
                                        httpMethod,
                                        finalPath,
                                        relativeFile,
                                        controllerClass,
                                        methodName,
                                        new ArrayList<>(
                                                finalPathVariables
                                        ),
                                        new ArrayList<>(
                                                requestParameters
                                        ),
                                        requestBodyType,
                                        new ArrayList<>(
                                                requestBodyFields
                                        )
                                );

                        addEndpointIfUnique(
                                endpoints,
                                descriptor
                        );
                    }
                }
            }
        }
    }

    // =========================================================
    // ADD UNIQUE ENDPOINT
    // =========================================================

    private void addEndpointIfUnique(
            List<EndpointDescriptor> endpoints,
            EndpointDescriptor descriptor
    ) {

        boolean duplicate =
                endpoints.stream()
                        .anyMatch(
                                existing ->
                                        existing != null
                                                && existing.getHttpMethod()
                                                .equals(
                                                        descriptor.getHttpMethod()
                                                )
                                                && existing.getPath()
                                                .equals(
                                                        descriptor.getPath()
                                                )
                                                && existing.getSourceFile()
                                                .equals(
                                                        descriptor.getSourceFile()
                                                )
                                                && existing.getMethodName()
                                                .equals(
                                                        descriptor.getMethodName()
                                                )
                        );

        if (
                !duplicate
        ) {

            endpoints.add(
                    descriptor
            );
        }
    }

    // =========================================================
    // CLASS LEVEL @RequestMapping
    // =========================================================

    private List<String> extractClassPrefixes(
            String classArea
    ) {

        if (
                classArea == null
                        || classArea.isBlank()
        ) {

            return List.of("");
        }

        Matcher matcher =
                CLASS_REQUEST_MAPPING_PATTERN.matcher(
                        classArea
                );

        while (
                matcher.find()
        ) {

            String arguments =
                    matcher.group(1);

            List<String> paths =
                    extractMappingPaths(
                            arguments
                    );

            if (
                    !paths.isEmpty()
            ) {

                return paths;
            }
        }

        return List.of("");
    }

    // =========================================================
    // HTTP METHODS
    // =========================================================

    private List<String> resolveHttpMethods(
            String annotationName,
            String annotationArguments
    ) {

        if (
                annotationName == null
                        || annotationName.isBlank()
        ) {

            return List.of("UNKNOWN");
        }

        switch (
                annotationName
        ) {

            case "GetMapping":
                return List.of("GET");

            case "PostMapping":
                return List.of("POST");

            case "PutMapping":
                return List.of("PUT");

            case "PatchMapping":
                return List.of("PATCH");

            case "DeleteMapping":
                return List.of("DELETE");

            case "RequestMapping":

                LinkedHashSet<String> methods =
                        new LinkedHashSet<>();

                if (
                        annotationArguments != null
                                && !annotationArguments.isBlank()
                ) {

                    Matcher methodMatcher =
                            HTTP_METHOD_PATTERN.matcher(
                                    annotationArguments
                            );

                    while (
                            methodMatcher.find()
                    ) {

                        methods.add(
                                methodMatcher.group(1)
                        );
                    }
                }

                if (
                        methods.isEmpty()
                ) {

                    methods.add("ANY");
                }

                return new ArrayList<>(
                        methods
                );

            default:
                return List.of("UNKNOWN");
        }
    }

    // =========================================================
    // EXTRACT MAPPING PATHS
    // =========================================================

    private List<String> extractMappingPaths(
            String annotationArguments
    ) {

        if (
                annotationArguments == null
                        || annotationArguments.isBlank()
        ) {

            return List.of("");
        }

        String arguments =
                annotationArguments.trim();

        LinkedHashSet<String> paths =
                new LinkedHashSet<>();

        // =====================================================
        // EXPLICIT value= / path=
        // =====================================================

        Matcher attributeMatcher =
                PATH_ATTRIBUTE_VALUE_PATTERN.matcher(
                        arguments
                );

        while (
                attributeMatcher.find()
        ) {

            String attributeValue =
                    attributeMatcher.group(1);

            Matcher stringMatcher =
                    STRING_PATTERN.matcher(
                            attributeValue
                    );

            while (
                    stringMatcher.find()
            ) {

                paths.add(
                        stringMatcher.group(1)
                );
            }
        }

        // =====================================================
        // POSITIONAL PATH
        //
        // Example:
        //
        // @GetMapping("/students")
        // @RequestMapping("/customers")
        // =====================================================

        if (
                paths.isEmpty()
                        && !arguments.contains("=")
        ) {

            Matcher stringMatcher =
                    STRING_PATTERN.matcher(
                            arguments
                    );

            while (
                    stringMatcher.find()
            ) {

                paths.add(
                        stringMatcher.group(1)
                );
            }
        }

        if (
                paths.isEmpty()
        ) {

            paths.add("");
        }

        return new ArrayList<>(
                paths
        );
    }

    // =========================================================
    // METHOD NAME
    // =========================================================

    private String extractMethodName(
            String sourceAfterAnnotation
    ) {

        if (
                sourceAfterAnnotation == null
                        || sourceAfterAnnotation.isBlank()
        ) {

            return "unknownMethod";
        }

        Matcher matcher =
                METHOD_NAME_PATTERN.matcher(
                        sourceAfterAnnotation
                );

        if (
                matcher.find()
        ) {

            return matcher.group(1);
        }

        return "unknownMethod";
    }

    // =========================================================
    // METHOD SIGNATURE
    // =========================================================

    private String extractMethodSignature(
            String sourceAfterAnnotation
    ) {

        if (
                sourceAfterAnnotation == null
        ) {

            return "";
        }

        int boundary =
                findFirstMethodBodyBoundary(
                        sourceAfterAnnotation
                );

        if (
                boundary < 0
        ) {

            return sourceAfterAnnotation;
        }

        return sourceAfterAnnotation.substring(
                0,
                boundary
        );
    }

    // =========================================================
    // REQUEST BODY TYPE
    // =========================================================

    private String extractRequestBodyType(
            String methodSignature
    ) {

        if (
                methodSignature == null
                        || methodSignature.isBlank()
        ) {

            return null;
        }

        Matcher matcher =
                REQUEST_BODY_PATTERN.matcher(
                        methodSignature
                );

        if (
                !matcher.find()
        ) {

            return null;
        }

        String bodyType =
                matcher.group(
                        2
                );

        if (
                bodyType == null
                        || bodyType.isBlank()
        ) {

            return null;
        }

        return bodyType.trim();
    }

    // =========================================================
    // REQUEST BODY FIELDS
    // =========================================================

    private List<String> extractRequestBodyFields(
            Path projectRoot,
            String requestBodyType
    ) {

        if (
                projectRoot == null
                        || requestBodyType == null
                        || requestBodyType.isBlank()
        ) {

            return Collections.emptyList();
        }

        Path javaRoot =
                projectRoot.resolve(
                        "src/main/java"
                );

        if (
                !Files.exists(javaRoot)
                        || !Files.isDirectory(javaRoot)
        ) {

            return Collections.emptyList();
        }

        String simpleTypeName =
                extractSimpleTypeName(
                        requestBodyType
                );

        if (
                simpleTypeName == null
                        || simpleTypeName.isBlank()
        ) {

            return Collections.emptyList();
        }

        try (
                var stream =
                        Files.walk(
                                javaRoot
                        )
        ) {

            List<Path> javaFiles =
                    stream
                            .filter(
                                    Files::isRegularFile
                            )
                            .filter(
                                    path ->
                                            path.toString()
                                                    .endsWith(
                                                            ".java"
                                                    )
                            )
                            .toList();

            for (
                    Path file :
                    javaFiles
            ) {

                String source;

                try {

                    source =
                            Files.readString(
                                    file,
                                    StandardCharsets.UTF_8
                            );

                } catch (IOException ex) {

                    continue;
                }

                List<String> fields =
                        extractFieldsFromType(
                                source,
                                simpleTypeName
                        );

                if (
                        !fields.isEmpty()
                ) {

                    System.out.println(
                            "REQUEST BODY TYPE = "
                                    + requestBodyType
                    );

                    System.out.println(
                            "REQUEST BODY FIELDS = "
                                    + fields
                    );

                    return fields;
                }
            }

        } catch (IOException ex) {

            System.out.println(
                    "REQUEST BODY FIELD DISCOVERY ERROR = "
                            + ex.getMessage()
            );
        }

        return Collections.emptyList();
    }

    // =========================================================
    // EXTRACT FIELDS FROM CLASS / RECORD
    // =========================================================

    private List<String> extractFieldsFromType(
            String source,
            String simpleTypeName
    ) {

        if (
                source == null
                        || source.isBlank()
                        || simpleTypeName == null
                        || simpleTypeName.isBlank()
        ) {

            return Collections.emptyList();
        }

        Pattern exactTypePattern =
                Pattern.compile(
                        "\\b(?:class|record)\\s+"
                                + Pattern.quote(
                                simpleTypeName
                        )
                                + "\\b"
                );

        Matcher typeMatcher =
                exactTypePattern.matcher(
                        source
                );

        if (
                !typeMatcher.find()
        ) {

            return Collections.emptyList();
        }

        // =====================================================
        // RECORD
        // =====================================================

        int recordKeyword =
                source.lastIndexOf(
                        "record",
                        typeMatcher.start()
                );

        if (
                recordKeyword >= 0
                        && isLikelyRecordDeclaration(
                        source,
                        typeMatcher.start()
                )
        ) {

            List<String> recordFields =
                    extractRecordComponents(
                            source,
                            typeMatcher
                    );

            if (
                    !recordFields.isEmpty()
            ) {

                return recordFields;
            }
        }

        // =====================================================
        // CLASS
        // =====================================================

        int bodyStart =
                source.indexOf(
                        "{",
                        typeMatcher.end()
                );

        if (
                bodyStart < 0
        ) {

            return Collections.emptyList();
        }

        int bodyEnd =
                findMatchingClosingBrace(
                        source,
                        bodyStart
                );

        if (
                bodyEnd < 0
        ) {

            return Collections.emptyList();
        }

        String classBody =
                source.substring(
                        bodyStart + 1,
                        bodyEnd
                );

        return extractTopLevelFields(
                classBody
        );
    }

    // =========================================================
    // RECORD DETECTION
    // =========================================================

    private boolean isLikelyRecordDeclaration(
            String source,
            int typeStart
    ) {

        if (
                source == null
                        || typeStart < 0
        ) {

            return false;
        }

        int searchStart =
                Math.max(
                        0,
                        typeStart - 20
                );

        String prefix =
                source.substring(
                        searchStart,
                        typeStart
                );

        return prefix.contains(
                "record"
        );
    }

    // =========================================================
    // RECORD COMPONENTS
    // =========================================================

    private List<String> extractRecordComponents(
            String source,
            Matcher typeMatcher
    ) {

        int openParen =
                source.indexOf(
                        "(",
                        typeMatcher.end()
                );

        if (
                openParen < 0
        ) {

            return Collections.emptyList();
        }

        int closeParen =
                findMatchingParenthesis(
                        source,
                        openParen
                );

        if (
                closeParen < 0
        ) {

            return Collections.emptyList();
        }

        String components =
                source.substring(
                        openParen + 1,
                        closeParen
                );

        List<String> pieces =
                splitTopLevelCommaSeparated(
                        components
                );

        LinkedHashSet<String> fields =
                new LinkedHashSet<>();

        for (
                String piece :
                pieces
        ) {

            String name =
                    extractLastIdentifier(
                            removeLeadingAnnotations(
                                    piece
                            )
                    );

            if (
                    name != null
                            && !name.isBlank()
            ) {

                fields.add(
                        name
                );
            }
        }

        return new ArrayList<>(
                fields
        );
    }

    // =========================================================
    // TOP LEVEL CLASS FIELDS
    // =========================================================

    private List<String> extractTopLevelFields(
            String classBody
    ) {

        if (
                classBody == null
                        || classBody.isBlank()
        ) {

            return Collections.emptyList();
        }

        LinkedHashSet<String> fields =
                new LinkedHashSet<>();

        int depth =
                0;

        int segmentStart =
                0;

        boolean inString =
                false;

        boolean inChar =
                false;

        boolean inLineComment =
                false;

        boolean inBlockComment =
                false;

        boolean escaped =
                false;

        for (
                int index = 0;
                index < classBody.length();
                index++
        ) {

            char current =
                    classBody.charAt(
                            index
                    );

            char next =
                    index + 1 < classBody.length()
                            ? classBody.charAt(
                            index + 1
                    )
                            : '\0';

            // =================================================
            // COMMENTS
            // =================================================

            if (
                    inLineComment
            ) {

                if (
                        current == '\n'
                                || current == '\r'
                ) {

                    inLineComment =
                            false;
                }

                continue;
            }

            if (
                    inBlockComment
            ) {

                if (
                        current == '*'
                                && next == '/'
                ) {

                    inBlockComment =
                            false;

                    index++;
                }

                continue;
            }

            // =================================================
            // STRING
            // =================================================

            if (
                    inString
            ) {

                if (
                        escaped
                ) {

                    escaped =
                            false;

                } else if (
                        current == '\\'
                ) {

                    escaped =
                            true;

                } else if (
                        current == '"'
                ) {

                    inString =
                            false;
                }

                continue;
            }

            // =================================================
            // CHAR
            // =================================================

            if (
                    inChar
            ) {

                if (
                        escaped
                ) {

                    escaped =
                            false;

                } else if (
                        current == '\\'
                ) {

                    escaped =
                            true;

                } else if (
                        current == '\''
                ) {

                    inChar =
                            false;
                }

                continue;
            }

            // =================================================
            // START COMMENT
            // =================================================

            if (
                    current == '/'
                            && next == '/'
            ) {

                inLineComment =
                        true;

                index++;

                continue;
            }

            if (
                    current == '/'
                            && next == '*'
            ) {

                inBlockComment =
                        true;

                index++;

                continue;
            }

            // =================================================
            // START STRING / CHAR
            // =================================================

            if (
                    current == '"'
            ) {

                inString =
                        true;

                continue;
            }

            if (
                    current == '\''
            ) {

                inChar =
                        true;

                continue;
            }

            // =================================================
            // BRACES
            // =================================================

            if (
                    current == '{'
            ) {

                if (
                        depth == 0
                ) {

                    /*
                     * A top-level { normally starts a method,
                     * constructor, initializer or nested type.
                     *
                     * Reset the field declaration segment.
                     */
                    segmentStart =
                            index + 1;
                }

                depth++;

                continue;
            }

            if (
                    current == '}'
            ) {

                depth--;

                if (
                        depth < 0
                ) {

                    depth =
                            0;
                }

                if (
                        depth == 0
                ) {

                    segmentStart =
                            index + 1;
                }

                continue;
            }

            // =================================================
            // FIELD DECLARATION
            // =================================================

            if (
                    current == ';'
                            && depth == 0
            ) {

                if (
                        segmentStart <= index
                ) {

                    String declaration =
                            classBody.substring(
                                    segmentStart,
                                    index
                            );

                    List<String> declarationFields =
                            extractFieldNamesFromDeclaration(
                                    declaration
                            );

                    fields.addAll(
                            declarationFields
                    );
                }

                segmentStart =
                        index + 1;
            }
        }

        return new ArrayList<>(
                fields
        );
    }

    // =========================================================
    // FIELD DECLARATION -> FIELD NAME(S)
    // =========================================================

    private List<String> extractFieldNamesFromDeclaration(
            String declaration
    ) {

        if (
                declaration == null
                        || declaration.isBlank()
        ) {

            return Collections.emptyList();
        }

        String value =
                removeLeadingAnnotations(
                        declaration
                ).trim();

        if (
                value.isBlank()
        ) {

            return Collections.emptyList();
        }

        value =
                value.replaceAll(
                        "\\b(public|protected|private|static|final|transient|volatile)\\b",
                        " "
                ).trim();

        if (
                value.isBlank()
        ) {

            return Collections.emptyList();
        }

        String withoutInitializer =
                cutAtTopLevelEquals(
                        value
                );

        List<String> pieces =
                splitTopLevelCommaSeparated(
                        withoutInitializer
                );

        LinkedHashSet<String> names =
                new LinkedHashSet<>();

        for (
                int index = 0;
                index < pieces.size();
                index++
        ) {

            String piece =
                    pieces.get(index).trim();

            if (
                    piece.isBlank()
            ) {

                continue;
            }

            String name =
                    extractLastIdentifier(
                            piece
                    );

            if (
                    name == null
                            || name.isBlank()
            ) {

                continue;
            }

            /*
             * Ignore obvious method-like declarations.
             */
            if (
                    piece.contains("(")
                            && piece.contains(")")
                            && !piece.contains("<")
            ) {

                continue;
            }

            names.add(
                    name
            );
        }

        return new ArrayList<>(
                names
        );
    }

    // =========================================================
    // LAST JAVA IDENTIFIER
    // =========================================================

    private String extractLastIdentifier(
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
                        "([A-Za-z_$][A-Za-z0-9_$]*)\\s*(?:\\[\\])?$"
                ).matcher(
                        value.trim()
                );

        if (
                matcher.find()
        ) {

            return matcher.group(1);
        }

        String[] tokens =
                value.trim()
                        .split(
                                "\\s+"
                        );

        if (
                tokens.length == 0
        ) {

            return null;
        }

        String last =
                tokens[
                        tokens.length - 1
                        ];

        return last
                .replace(
                        "[]",
                        ""
                )
                .trim();
    }

    // =========================================================
    // REMOVE LEADING ANNOTATIONS
    // =========================================================

    private String removeLeadingAnnotations(
            String value
    ) {

        if (
                value == null
                        || value.isBlank()
        ) {

            return "";
        }

        String result =
                value;

        Pattern annotationPattern =
                Pattern.compile(
                        "^\\s*@\\w+(?:\\s*\\([^;]*?\\))?\\s*",
                        Pattern.DOTALL
                );

        boolean changed;

        do {

            int before =
                    result.length();

            result =
                    annotationPattern
                            .matcher(
                                    result
                            )
                            .replaceFirst(
                                    ""
                            );

            changed =
                    result.length() != before;

        } while (
                changed
        );

        return result;
    }

    // =========================================================
    // CUT AT TOP LEVEL =
    // =========================================================

    private String cutAtTopLevelEquals(
            String value
    ) {

        if (
                value == null
        ) {

            return "";
        }

        int angleDepth =
                0;

        int parenDepth =
                0;

        int bracketDepth =
                0;

        boolean inString =
                false;

        boolean inChar =
                false;

        boolean escaped =
                false;

        for (
                int index = 0;
                index < value.length();
                index++
        ) {

            char current =
                    value.charAt(
                            index
                    );

            if (
                    inString
            ) {

                if (
                        escaped
                ) {

                    escaped =
                            false;

                } else if (
                        current == '\\'
                ) {

                    escaped =
                            true;

                } else if (
                        current == '"'
                ) {

                    inString =
                            false;
                }

                continue;
            }

            if (
                    inChar
            ) {

                if (
                        escaped
                ) {

                    escaped =
                            false;

                } else if (
                        current == '\\'
                ) {

                    escaped =
                            true;

                } else if (
                        current == '\''
                ) {

                    inChar =
                            false;
                }

                continue;
            }

            if (
                    current == '"'
            ) {

                inString =
                        true;

                continue;
            }

            if (
                    current == '\''
            ) {

                inChar =
                        true;

                continue;
            }

            if (
                    current == '<'
            ) {

                angleDepth++;
                continue;
            }

            if (
                    current == '>'
            ) {

                if (
                        angleDepth > 0
                ) {

                    angleDepth--;
                }

                continue;
            }

            if (
                    current == '('
            ) {

                parenDepth++;
                continue;
            }

            if (
                    current == ')'
            ) {

                if (
                        parenDepth > 0
                ) {

                    parenDepth--;
                }

                continue;
            }

            if (
                    current == '['
            ) {

                bracketDepth++;
                continue;
            }

            if (
                    current == ']'
            ) {

                if (
                        bracketDepth > 0
                ) {

                    bracketDepth--;
                }

                continue;
            }

            if (
                    current == '='
                            && angleDepth == 0
                            && parenDepth == 0
                            && bracketDepth == 0
            ) {

                return value.substring(
                        0,
                        index
                );
            }
        }

        return value;
    }

    // =========================================================
    // SPLIT TOP LEVEL COMMAS
    // =========================================================

    private List<String> splitTopLevelCommaSeparated(
            String value
    ) {

        if (
                value == null
                        || value.isBlank()
        ) {

            return Collections.emptyList();
        }

        List<String> parts =
                new ArrayList<>();

        StringBuilder current =
                new StringBuilder();

        int angleDepth =
                0;

        int parenDepth =
                0;

        int bracketDepth =
                0;

        boolean inString =
                false;

        boolean inChar =
                false;

        boolean escaped =
                false;

        for (
                int index = 0;
                index < value.length();
                index++
        ) {

            char character =
                    value.charAt(
                            index
                    );

            if (
                    inString
            ) {

                current.append(
                        character
                );

                if (
                        escaped
                ) {

                    escaped =
                            false;

                } else if (
                        character == '\\'
                ) {

                    escaped =
                            true;

                } else if (
                        character == '"'
                ) {

                    inString =
                            false;
                }

                continue;
            }

            if (
                    inChar
            ) {

                current.append(
                        character
                );

                if (
                        escaped
                ) {

                    escaped =
                            false;

                } else if (
                        character == '\\'
                ) {

                    escaped =
                            true;

                } else if (
                        character == '\''
                ) {

                    inChar =
                            false;
                }

                continue;
            }

            if (
                    character == '"'
            ) {

                inString =
                        true;

                current.append(
                        character
                );

                continue;
            }

            if (
                    character == '\''
            ) {

                inChar =
                        true;

                current.append(
                        character
                );

                continue;
            }

            if (
                    character == '<'
            ) {

                angleDepth++;
                current.append(
                        character
                );
                continue;
            }

            if (
                    character == '>'
            ) {

                if (
                        angleDepth > 0
                ) {

                    angleDepth--;
                }

                current.append(
                        character
                );

                continue;
            }

            if (
                    character == '('
            ) {

                parenDepth++;
                current.append(
                        character
                );

                continue;
            }

            if (
                    character == ')'
            ) {

                if (
                        parenDepth > 0
                ) {

                    parenDepth--;
                }

                current.append(
                        character
                );

                continue;
            }

            if (
                    character == '['
            ) {

                bracketDepth++;
                current.append(
                        character
                );

                continue;
            }

            if (
                    character == ']'
            ) {

                if (
                        bracketDepth > 0
                ) {

                    bracketDepth--;
                }

                current.append(
                        character
                );

                continue;
            }

            if (
                    character == ','
                            && angleDepth == 0
                            && parenDepth == 0
                            && bracketDepth == 0
            ) {

                String piece =
                        current.toString().trim();

                if (
                        !piece.isBlank()
                ) {

                    parts.add(
                            piece
                    );
                }

                current.setLength(
                        0
                );

                continue;
            }

            current.append(
                    character
            );
        }

        String last =
                current.toString().trim();

        if (
                !last.isBlank()
        ) {

            parts.add(
                    last
            );
        }

        return parts;
    }

    // =========================================================
    // SIMPLE TYPE NAME
    // =========================================================

    private String extractSimpleTypeName(
            String type
    ) {

        if (
                type == null
                        || type.isBlank()
        ) {

            return null;
        }

        String value =
                type.trim();

        int genericIndex =
                value.indexOf(
                        "<"
                );

        if (
                genericIndex >= 0
        ) {

            value =
                    value.substring(
                            0,
                            genericIndex
                    );
        }

        int arrayIndex =
                value.indexOf(
                        "["
                );

        if (
                arrayIndex >= 0
        ) {

            value =
                    value.substring(
                            0,
                            arrayIndex
                    );
        }

        int dotIndex =
                value.lastIndexOf(
                        "."
                );

        if (
                dotIndex >= 0
        ) {

            value =
                    value.substring(
                            dotIndex + 1
                    );
        }

        return value.trim();
    }

    // =========================================================
    // EXTRACT TEMPLATE VARIABLES
    // =========================================================

    private Set<String> extractTemplateVariableNames(
            String path
    ) {

        if (
                path == null
                        || path.isBlank()
        ) {

            return Collections.emptySet();
        }

        LinkedHashSet<String> values =
                new LinkedHashSet<>();

        Matcher matcher =
                PATH_TEMPLATE_VARIABLE_PATTERN.matcher(
                        path
                );

        while (
                matcher.find()
        ) {

            String value =
                    matcher.group(
                            1
                    );

            if (
                    value == null
                            || value.isBlank()
            ) {

                continue;
            }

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

            value =
                    value.trim();

            if (
                    !value.isBlank()
            ) {

                values.add(
                        value
                );
            }
        }

        return values;
    }

    // =========================================================
    // PATH VARIABLE PARAMETERS
    // =========================================================

    private Set<String> extractPathVariableNames(
            String methodSignature
    ) {

        if (
                methodSignature == null
                        || methodSignature.isBlank()
        ) {

            return Collections.emptySet();
        }

        LinkedHashSet<String> values =
                new LinkedHashSet<>();

        Matcher matcher =
                PATH_VARIABLE_PATTERN.matcher(
                        methodSignature
                );

        while (
                matcher.find()
        ) {

            String annotationArguments =
                    matcher.group(
                            1
                    );

            String javaVariableName =
                    matcher.group(
                            2
                    );

            String resolvedName =
                    resolveAnnotationParameterName(
                            annotationArguments
                    );

            if (
                    resolvedName == null
                            || resolvedName.isBlank()
            ) {

                resolvedName =
                        javaVariableName;
            }

            if (
                    resolvedName != null
                            && !resolvedName.isBlank()
            ) {

                values.add(
                        resolvedName
                );
            }
        }

        return values;
    }

    // =========================================================
    // REQUEST PARAMETER NAMES
    // =========================================================

    private Set<String> extractRequestParameterNames(
            String methodSignature
    ) {

        if (
                methodSignature == null
                        || methodSignature.isBlank()
        ) {

            return Collections.emptySet();
        }

        LinkedHashSet<String> values =
                new LinkedHashSet<>();

        Matcher matcher =
                REQUEST_PARAM_PATTERN.matcher(
                        methodSignature
                );

        while (
                matcher.find()
        ) {

            String annotationArguments =
                    matcher.group(
                            1
                    );

            String javaVariableName =
                    matcher.group(
                            2
                    );

            String resolvedName =
                    resolveAnnotationParameterName(
                            annotationArguments
                    );

            if (
                    resolvedName == null
                            || resolvedName.isBlank()
            ) {

                resolvedName =
                        javaVariableName;
            }

            if (
                    resolvedName != null
                            && !resolvedName.isBlank()
            ) {

                values.add(
                        resolvedName
                );
            }
        }

        return values;
    }

    // =========================================================
    // RESOLVE @PathVariable / @RequestParam NAME
    //
    // Supports:
    //
    // @PathVariable("id")
    // @PathVariable(value = "id")
    // @PathVariable(name = "id")
    // =========================================================

    private String resolveAnnotationParameterName(
            String annotationArguments
    ) {

        if (
                annotationArguments == null
                        || annotationArguments.isBlank()
        ) {

            return null;
        }

        String value =
                annotationArguments.trim();

        Matcher namedMatcher =
                Pattern.compile(
                        "\\b(?:value|name)\\s*=\\s*[\"']([^\"']+)[\"']"
                ).matcher(
                        value
                );

        if (
                namedMatcher.find()
        ) {

            return namedMatcher.group(
                    1
            );
        }

        Matcher directMatcher =
                Pattern.compile(
                        "^\\s*[\"']([^\"']+)[\"']\\s*$"
                ).matcher(
                        value
                );

        if (
                directMatcher.find()
        ) {

            return directMatcher.group(
                    1
            );
        }

        return null;
    }

    // =========================================================
    // FIND FIRST METHOD BODY BOUNDARY
    // =========================================================

    private int findFirstMethodBodyBoundary(
            String source
    ) {

        if (
                source == null
        ) {

            return -1;
        }

        boolean inString =
                false;

        boolean inChar =
                false;

        boolean inLineComment =
                false;

        boolean inBlockComment =
                false;

        boolean escaped =
                false;

        int parenDepth =
                0;

        for (
                int index = 0;
                index < source.length();
                index++
        ) {

            char current =
                    source.charAt(
                            index
                    );

            char next =
                    index + 1 < source.length()
                            ? source.charAt(
                            index + 1
                    )
                            : '\0';

            if (
                    inLineComment
            ) {

                if (
                        current == '\n'
                                || current == '\r'
                ) {

                    inLineComment =
                            false;
                }

                continue;
            }

            if (
                    inBlockComment
            ) {

                if (
                        current == '*'
                                && next == '/'
                ) {

                    inBlockComment =
                            false;

                    index++;
                }

                continue;
            }

            if (
                    inString
            ) {

                if (
                        escaped
                ) {

                    escaped =
                            false;

                } else if (
                        current == '\\'
                ) {

                    escaped =
                            true;

                } else if (
                        current == '"'
                ) {

                    inString =
                            false;
                }

                continue;
            }

            if (
                    inChar
            ) {

                if (
                        escaped
                ) {

                    escaped =
                            false;

                } else if (
                        current == '\\'
                ) {

                    escaped =
                            true;

                } else if (
                        current == '\''
                ) {

                    inChar =
                            false;
                }

                continue;
            }

            if (
                    current == '/'
                            && next == '/'
            ) {

                inLineComment =
                        true;

                index++;

                continue;
            }

            if (
                    current == '/'
                            && next == '*'
            ) {

                inBlockComment =
                        true;

                index++;

                continue;
            }

            if (
                    current == '"'
            ) {

                inString =
                        true;

                continue;
            }

            if (
                    current == '\''
            ) {

                inChar =
                        true;

                continue;
            }

            if (
                    current == '('
            ) {

                parenDepth++;
                continue;
            }

            if (
                    current == ')'
            ) {

                if (
                        parenDepth > 0
                ) {

                    parenDepth--;
                }

                continue;
            }

            if (
                    parenDepth == 0
                            && (
                            current == '{'
                                    || current == ';'
                    )
            ) {

                return index;
            }
        }

        return -1;
    }

    // =========================================================
    // BRACE DEPTH AT POSITION
    // =========================================================

    private int braceDepthAt(
            String source,
            int position
    ) {

        if (
                source == null
                        || position <= 0
        ) {

            return 0;
        }

        int limit =
                Math.min(
                        position,
                        source.length()
                );

        int depth =
                0;

        boolean inString =
                false;

        boolean inChar =
                false;

        boolean inLineComment =
                false;

        boolean inBlockComment =
                false;

        boolean escaped =
                false;

        for (
                int index = 0;
                index < limit;
                index++
        ) {

            char current =
                    source.charAt(
                            index
                    );

            char next =
                    index + 1 < limit
                            ? source.charAt(
                            index + 1
                    )
                            : '\0';

            if (
                    inLineComment
            ) {

                if (
                        current == '\n'
                                || current == '\r'
                ) {

                    inLineComment =
                            false;
                }

                continue;
            }

            if (
                    inBlockComment
            ) {

                if (
                        current == '*'
                                && next == '/'
                ) {

                    inBlockComment =
                            false;

                    index++;
                }

                continue;
            }

            if (
                    inString
            ) {

                if (
                        escaped
                ) {

                    escaped =
                            false;

                } else if (
                        current == '\\'
                ) {

                    escaped =
                            true;

                } else if (
                        current == '"'
                ) {

                    inString =
                            false;
                }

                continue;
            }

            if (
                    inChar
            ) {

                if (
                        escaped
                ) {

                    escaped =
                            false;

                } else if (
                        current == '\\'
                ) {

                    escaped =
                            true;

                } else if (
                        current == '\''
                ) {

                    inChar =
                            false;
                }

                continue;
            }

            if (
                    current == '/'
                            && next == '/'
            ) {

                inLineComment =
                        true;

                index++;

                continue;
            }

            if (
                    current == '/'
                            && next == '*'
            ) {

                inBlockComment =
                        true;

                index++;

                continue;
            }

            if (
                    current == '"'
            ) {

                inString =
                        true;

                continue;
            }

            if (
                    current == '\''
            ) {

                inChar =
                        true;

                continue;
            }

            if (
                    current == '{'
            ) {

                depth++;

            } else if (
                    current == '}'
            ) {

                if (
                        depth > 0
                ) {

                    depth--;
                }
            }
        }

        return depth;
    }

    // =========================================================
    // MATCHING CLOSING BRACE
    // =========================================================

    private int findMatchingClosingBrace(
            String source,
            int openingBraceIndex
    ) {

        if (
                source == null
                        || source.isBlank()
                        || openingBraceIndex < 0
                        || openingBraceIndex >= source.length()
                        || source.charAt(
                        openingBraceIndex
                ) != '{'
        ) {

            return -1;
        }

        int depth =
                0;

        boolean inString =
                false;

        boolean inChar =
                false;

        boolean inLineComment =
                false;

        boolean inBlockComment =
                false;

        boolean escaped =
                false;

        for (
                int index = openingBraceIndex;
                index < source.length();
                index++
        ) {

            char current =
                    source.charAt(
                            index
                    );

            char next =
                    index + 1 < source.length()
                            ? source.charAt(
                            index + 1
                    )
                            : '\0';

            // =================================================
            // LINE COMMENT
            // =================================================

            if (
                    inLineComment
            ) {

                if (
                        current == '\n'
                                || current == '\r'
                ) {

                    inLineComment =
                            false;
                }

                continue;
            }

            // =================================================
            // BLOCK COMMENT
            // =================================================

            if (
                    inBlockComment
            ) {

                if (
                        current == '*'
                                && next == '/'
                ) {

                    inBlockComment =
                            false;

                    index++;
                }

                continue;
            }

            // =================================================
            // STRING
            // =================================================

            if (
                    inString
            ) {

                if (
                        escaped
                ) {

                    escaped =
                            false;

                } else if (
                        current == '\\'
                ) {

                    escaped =
                            true;

                } else if (
                        current == '"'
                ) {

                    inString =
                            false;
                }

                continue;
            }

            // =================================================
            // CHARACTER
            // =================================================

            if (
                    inChar
            ) {

                if (
                        escaped
                ) {

                    escaped =
                            false;

                } else if (
                        current == '\\'
                ) {

                    escaped =
                            true;

                } else if (
                        current == '\''
                ) {

                    inChar =
                            false;
                }

                continue;
            }

            // =================================================
            // COMMENTS
            // =================================================

            if (
                    current == '/'
                            && next == '/'
            ) {

                inLineComment =
                        true;

                index++;

                continue;
            }

            if (
                    current == '/'
                            && next == '*'
            ) {

                inBlockComment =
                        true;

                index++;

                continue;
            }

            // =================================================
            // STRING / CHAR
            // =================================================

            if (
                    current == '"'
            ) {

                inString =
                        true;

                continue;
            }

            if (
                    current == '\''
            ) {

                inChar =
                        true;

                continue;
            }

            // =================================================
            // BRACE COUNT
            // =================================================

            if (
                    current == '{'
            ) {

                depth++;

            } else if (
                    current == '}'
            ) {

                depth--;

                if (
                        depth == 0
                ) {

                    return index;
                }
            }
        }

        return -1;
    }

    // =========================================================
    // MATCHING PARENTHESIS
    // =========================================================

    private int findMatchingParenthesis(
            String source,
            int openingIndex
    ) {

        if (
                source == null
                        || openingIndex < 0
                        || openingIndex >= source.length()
                        || source.charAt(
                        openingIndex
                ) != '('
        ) {

            return -1;
        }

        int depth =
                0;

        boolean inString =
                false;

        boolean inChar =
                false;

        boolean escaped =
                false;

        for (
                int index = openingIndex;
                index < source.length();
                index++
        ) {

            char current =
                    source.charAt(
                            index
                    );

            if (
                    inString
            ) {

                if (
                        escaped
                ) {

                    escaped =
                            false;

                } else if (
                        current == '\\'
                ) {

                    escaped =
                            true;

                } else if (
                        current == '"'
                ) {

                    inString =
                            false;
                }

                continue;
            }

            if (
                    inChar
            ) {

                if (
                        escaped
                ) {

                    escaped =
                            false;

                } else if (
                        current == '\\'
                ) {

                    escaped =
                            true;

                } else if (
                        current == '\''
                ) {

                    inChar =
                            false;
                }

                continue;
            }

            if (
                    current == '"'
            ) {

                inString =
                        true;

                continue;
            }

            if (
                    current == '\''
            ) {

                inChar =
                        true;

                continue;
            }

            if (
                    current == '('
            ) {

                depth++;

            } else if (
                    current == ')'
            ) {

                depth--;

                if (
                        depth == 0
                ) {

                    return index;
                }
            }
        }

        return -1;
    }

    // =========================================================
    // PATH JOIN
    // =========================================================

    private String combinePaths(
            String prefix,
            String path
    ) {

        String left =
                prefix == null
                        ? ""
                        : prefix.trim();

        String right =
                path == null
                        ? ""
                        : path.trim();

        if (
                left.isBlank()
                        && right.isBlank()
        ) {

            return "/";
        }

        if (
                left.isBlank()
        ) {

            return normalizePath(
                    right
            );
        }

        if (
                right.isBlank()
        ) {

            return normalizePath(
                    left
            );
        }

        return normalizePath(
                left
                        + "/"
                        + right
        );
    }

    // =========================================================
    // NORMALIZE PATH
    // =========================================================

    private String normalizePath(
            String path
    ) {

        if (
                path == null
                        || path.isBlank()
        ) {

            return "/";
        }

        String normalized =
                path.trim()
                        .replace(
                                '\\',
                                '/'
                        );

        while (
                normalized.contains(
                        "//"
                )
        ) {

            normalized =
                    normalized.replace(
                            "//",
                            "/"
                    );
        }

        if (
                !normalized.startsWith(
                        "/"
                )
        ) {

            normalized =
                    "/"
                            + normalized;
        }

        if (
                normalized.length() > 1
                        && normalized.endsWith(
                        "/"
                )
        ) {

            normalized =
                    normalized.substring(
                            0,
                            normalized.length() - 1
                    );
        }

        return normalized;
    }

    // =========================================================
    // ENDPOINT DESCRIPTOR
    // =========================================================

    public static class EndpointDescriptor {

        private final String httpMethod;
        private final String path;
        private final String sourceFile;
        private final String controllerClass;
        private final String methodName;
        private final List<String> pathVariables;
        private final List<String> requestParameters;
        private final String requestBodyType;
        private final List<String> requestBodyFields;

        public EndpointDescriptor(
                String httpMethod,
                String path,
                String sourceFile,
                String controllerClass,
                String methodName,
                List<String> pathVariables,
                List<String> requestParameters,
                String requestBodyType,
                List<String> requestBodyFields
        ) {

            this.httpMethod =
                    httpMethod;

            this.path =
                    path;

            this.sourceFile =
                    sourceFile;

            this.controllerClass =
                    controllerClass;

            this.methodName =
                    methodName;

            this.pathVariables =
                    pathVariables == null
                            ? List.of()
                            : List.copyOf(
                            pathVariables
                    );

            this.requestParameters =
                    requestParameters == null
                            ? List.of()
                            : List.copyOf(
                            requestParameters
                    );

            this.requestBodyType =
                    requestBodyType;

            this.requestBodyFields =
                    requestBodyFields == null
                            ? List.of()
                            : List.copyOf(
                            requestBodyFields
                    );
        }

        public String getHttpMethod() {

            return httpMethod;
        }

        public String getPath() {

            return path;
        }

        public String getSourceFile() {

            return sourceFile;
        }

        public String getControllerClass() {

            return controllerClass;
        }

        public String getMethodName() {

            return methodName;
        }

        public List<String> getPathVariables() {

            return pathVariables;
        }

        public List<String> getRequestParameters() {

            return requestParameters;
        }

        public String getRequestBodyType() {

            return requestBodyType;
        }

        public List<String> getRequestBodyFields() {

            return requestBodyFields;
        }

        @Override
        public String toString() {

            return
                    httpMethod
                            + " "
                            + path
                            + " -> "
                            + sourceFile
                            + "#"
                            + methodName;
        }
    }
}