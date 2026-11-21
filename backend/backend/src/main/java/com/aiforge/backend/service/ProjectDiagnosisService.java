package com.aiforge.backend.service;

import com.aiforge.backend.ai.Content;
import com.aiforge.backend.ai.Part;
import com.aiforge.backend.ai.provider.AIProviderManager;
import com.aiforge.backend.ai.router.AITaskType;
import org.springframework.stereotype.Service;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

@Service
public class ProjectDiagnosisService {

    private final ProjectDiagnosticService projectDiagnosticService;
    private final ProjectBuildService projectBuildService;
    private final ProjectContextService projectContextService;
    private final AIProviderManager aiProviderManager;

    private static final int MAX_CANDIDATE_ISSUES = 8;

    public ProjectDiagnosisService(
            ProjectDiagnosticService projectDiagnosticService,
            ProjectBuildService projectBuildService,
            ProjectContextService projectContextService,
            AIProviderManager aiProviderManager
    ) {

        this.projectDiagnosticService =
                projectDiagnosticService;

        this.projectBuildService =
                projectBuildService;

        this.projectContextService =
                projectContextService;

        this.aiProviderManager =
                aiProviderManager;
    }

    // =========================================================
    // READ-ONLY PROJECT DIAGNOSIS
    // =========================================================

    public ProjectDiagnosisResult diagnose(
            String projectPath
    ) {

        if (
                projectPath == null
                        || projectPath.isBlank()
        ) {

            return new ProjectDiagnosisResult(
                    false,
                    "Project path is missing."
            );
        }

        // =====================================================
        // BUILD DIAGNOSTIC
        // =====================================================

        ProjectDiagnosticService.DiagnosticResult
                diagnostic =
                projectDiagnosticService.diagnose(
                        projectPath
                );

        // =====================================================
        // PROJECT TESTS
        // =====================================================

        ProjectBuildService.BuildResult
                testResult =
                null;

        if (diagnostic.isBuildSuccessful()) {

            testResult =
                    projectBuildService.testProject(
                            projectPath
                    );
        }

        // =====================================================
        // PROJECT CONTEXT
        // =====================================================

        String diagnosisContext =
                projectContextService.buildProjectContext(
                        projectPath,
                        """
                        Perform a complete project-wide code diagnosis.

                        Inspect the available project source code carefully.

                        Trace actual relationships between:
                        - controllers
                        - services
                        - repositories
                        - entities/models
                        - DTOs
                        - configuration
                        - tests

                        Look for:
                        - incorrect business logic
                        - wrong variable transformations
                        - incorrect method calls
                        - broken controller/service/repository flow
                        - API endpoint logic problems
                        - incorrect return values
                        - suspicious hardcoded behavior
                        - obvious null handling problems
                        - inconsistent behavior between related methods
                        - code that can compile but behave incorrectly at runtime

                        For every suspected problem, inspect the related
                        caller, callee, model/entity, DTO, endpoint mapping,
                        and test code when available.

                        Do not modify any files.

                        This is a read-only diagnosis.

                        IMPORTANT:
                        Use only source information that is actually visible
                        in the supplied project context.

                        IMPACT RULE:
                        Do not generalize the impact beyond the visible
                        caller/callee/endpoint path.

                        If a problem is proven in one method or endpoint,
                        do not automatically claim that all related methods,
                        all HTTP operations, all callers, or the whole project
                        are affected.

                        Every affected endpoint, caller, method, or flow named
                        in IMPACT must be directly supported by visible code.
                        """
                );

        // =====================================================
        // BUILD STATUS
        // =====================================================

        String buildStatus =
                diagnostic.isBuildSuccessful()
                        ? "BUILD_SUCCESS"
                        : "BUILD_FAILED";

        // =====================================================
        // TEST STATUS
        // =====================================================

        String testStatus;

        if (testResult == null) {

            testStatus =
                    "NOT_RUN";

        } else {

            testStatus =
                    testResult.isSuccess()
                            ? "TESTS_SUCCESS"
                            : "TESTS_FAILED";
        }

        // =====================================================
        // INITIAL AI DIAGNOSIS
        // =====================================================

        String diagnosisPrompt =
                """
                You are AIForge Studio's READ-ONLY Project Diagnosis Engine.

                Your job is to identify ONLY real and verifiable problems
                supported by the supplied project context.

                ================================================================
                STRICT EVIDENCE POLICY
                ================================================================

                Report an issue ONLY when:

                1. The problematic code is visibly present.

                2. The claimed bad behavior follows directly from that code.

                3. The expected/correct behavior is supported by visible project
                   evidence, such as:
                   - caller/callee relationship
                   - endpoint mapping
                   - method contract
                   - entity/model field
                   - DTO mapping
                   - test assertion
                   - visible business logic
                   - explicit configuration

                4. Do not assume missing implementation details.

                5. Do not invent files, methods, fields, endpoints,
                   database behavior, dependencies, or runtime behavior.

                6. Do not report coding-style preferences as bugs.

                7. Do not report naming differences as bugs unless actual
                   behavioral differences are visible.

                8. Do not report hypothetical problems.

                9. Do not report "if exposed", "may", "might", "could",
                   "possibly", "suggests", or similar speculation as a
                   confirmed issue.

                10. When the expected behavior cannot be proven from visible
                    project code, do NOT report the issue.

                ================================================================
                IMPACT EVIDENCE POLICY
                ================================================================

                IMPACT is NOT automatically trusted just because the problem
                itself is confirmed.

                For every affected:
                - endpoint
                - caller
                - callee
                - method
                - HTTP operation
                - project-wide flow

                there must be visible source evidence establishing that the
                problem actually reaches or affects that target.

                NEVER generalize from one visible path to multiple paths.

                For example:

                If:

                @GetMapping("/{id}")
                getStudentById(id)

                visibly calls:

                service.getStudentById(id + 100)

                then you may report the direct effect on that GET flow when
                the endpoint contract proves the supplied id should be used.

                But do NOT automatically claim:

                - PATCH is affected
                - DELETE is affected
                - all GET operations are affected
                - all callers are affected

                unless their visible call paths establish that relationship.

                When broader impact cannot be proven, report only the narrow
                impact that is directly established by visible source code.

                ================================================================
                IMPORTANT EXAMPLES
                ================================================================

                Example A:

                Long wrongId = id + 100;
                service.getById(wrongId);

                If the visible endpoint receives id and the service is called
                with id + 100, this is a directly visible transformation and
                may be reported when the endpoint contract supports that the
                supplied ID is supposed to be used.

                Example B:

                dto.setCity(null);

                This alone does NOT prove a bug.

                Before reporting it, verify that:
                - the underlying model/entity visibly contains city data
                - the data is available in the method
                - the DTO is expected to contain that data
                - the endpoint or caller actually exposes/uses that data

                If any required evidence is missing, do NOT report it.

                Example C:

                findById(id)
                versus
                findStudentById(id)

                Do NOT report a problem merely because the method names differ.

                First inspect the actual implementation.

                If:

                findStudentById(id) -> findById(id)

                then there is no behavioral difference shown by that code.

                ================================================================
                ROOT CAUSE
                ================================================================

                Prefer one root-cause issue instead of multiple symptoms.

                ================================================================
                CONFIDENCE
                ================================================================

                HIGH:
                Directly visible and strongly proven.

                MEDIUM:
                Strongly supported, but one supporting detail is unavailable.

                Do NOT report LOW-confidence suspicions.

                ================================================================
                BUILD / TEST
                ================================================================

                BUILD_SUCCESS means compilation succeeded.

                TESTS_SUCCESS means executed tests passed.

                Neither means business logic is automatically correct.

                However, do not invent runtime failures without source evidence.

                ================================================================
                NO FIX
                ================================================================

                Do not provide fixes.

                Do not rewrite code.

                Do not propose patches.

                Diagnose only.

                ================================================================
                BUILD STATUS
                ================================================================

                %s

                ================================================================
                TEST STATUS
                ================================================================

                %s

                ================================================================
                PROJECT CONTEXT
                ================================================================

                %s

                ================================================================
                REQUIRED OUTPUT
                ================================================================

                Return only the diagnosis.

                PROJECT_STATUS=<HEALTHY|ISSUES_FOUND|BUILD_FAILED>

                ISSUE_COUNT=<number>

                ISSUE_1:
                TYPE=<LOGIC|RUNTIME|BUILD|TEST|API|OTHER>
                FILE=<exact project file path>
                LOCATION=<exact method/class/line if visible>
                PROBLEM=<specific proven problem>
                IMPACT=<specific supported impact only>
                EVIDENCE=<direct source evidence>
                CONFIDENCE=<HIGH|MEDIUM>

                ISSUE_2:
                ...

                If there are no confirmed issues:

                NO_CONFIRMED_ISSUES=true

                Do not report assumptions as issues.
                Do not broaden IMPACT beyond visible source evidence.
                """
                        .formatted(
                                buildStatus,
                                testStatus,
                                diagnosisContext
                        );

        String initialResponse;

        try {

            initialResponse =
                    aiProviderManager.generateResponse(
                            List.of(
                                    new Content(
                                            "user",
                                            List.of(
                                                    new Part(
                                                            diagnosisPrompt
                                                    )
                                            )
                                    )
                            ),
                            AITaskType.PROJECT_QA
                    );

        } catch (Exception error) {

            return new ProjectDiagnosisResult(
                    false,
                    "Project diagnosis AI service failed: "
                            + (
                            error.getMessage() != null
                                    ? error.getMessage()
                                    : "Unknown AI provider error."
                    )
            );
        }

        System.out.println(
                "===================================="
        );

        System.out.println(
                "INITIAL PROJECT DIAGNOSIS"
        );

        System.out.println(
                initialResponse
        );

        System.out.println(
                "===================================="
        );

        // =====================================================
        // PARSE CANDIDATE ISSUES
        // =====================================================

        List<DiagnosisIssue> candidates =
                parseIssues(
                        initialResponse
                );

        System.out.println(
                "CANDIDATE ISSUE COUNT = "
                        + candidates.size()
        );

        if (candidates.isEmpty()) {

            String response =
                    initialResponse == null
                            ? ""
                            : initialResponse.trim();

            boolean validNoIssueResponse =
                    response.lines()
                            .map(String::trim)
                            .anyMatch(
                                    "NO_CONFIRMED_ISSUES=true"::equalsIgnoreCase
                            );

            if (!validNoIssueResponse) {

                System.out.println(
                        "PROJECT DIAGNOSIS PARSE FAILED"
                );

                System.out.println(
                        "INITIAL RESPONSE LENGTH = "
                                + response.length()
                );

                System.out.println(
                        "INITIAL RESPONSE WAS EMPTY OR UNPARSEABLE"
                );

                return new ProjectDiagnosisResult(
                        false,
                        "Project diagnosis AI response was empty or could not be parsed safely."
                );
            }

            return new ProjectDiagnosisResult(
                    true,
                    normalizeNoIssueResult(
                            initialResponse,
                            diagnostic.isBuildSuccessful()
                    )
            );
        }
        // =====================================================
        // EVIDENCE + IMPACT GATE
        // =====================================================

        List<DiagnosisIssue> verifiedIssues =
                new ArrayList<>();

        for (
                DiagnosisIssue candidate
                : candidates
        ) {

            if (
                    verifiedIssues.size()
                            >= MAX_CANDIDATE_ISSUES
            ) {

                break;
            }

            boolean verified =
                    verifyIssue(
                            projectPath,
                            candidate
                    );

            if (verified) {

                verifiedIssues.add(
                        candidate
                );

                System.out.println(
                        "DIAGNOSIS ISSUE VERIFIED = "
                                + candidate.number
                );

            } else {

                System.out.println(
                        "DIAGNOSIS ISSUE REJECTED = "
                                + candidate.number
                );
            }
        }

        // =====================================================
        // FINAL DIAGNOSIS
        // =====================================================

        String finalDiagnosis =
                buildFinalDiagnosis(
                        verifiedIssues,
                        diagnostic.isBuildSuccessful()
                                ? "BUILD_SUCCESS"
                                : "BUILD_FAILED",
                        testStatus
                );

        System.out.println(
                "===================================="
        );

        System.out.println(
                "FINAL VERIFIED PROJECT DIAGNOSIS"
        );

        System.out.println(
                finalDiagnosis
        );

        System.out.println(
                "===================================="
        );

        return new ProjectDiagnosisResult(
                true,
                finalDiagnosis
        );
    }

    // =========================================================
    // VERIFY SINGLE ISSUE
    // =========================================================

    private boolean verifyIssue(
            String projectPath,
            DiagnosisIssue issue
    ) {

        if (
                issue == null
                        || issue.file == null
                        || issue.file.isBlank()
                        || issue.problem == null
                        || issue.problem.isBlank()
                        || issue.evidence == null
                        || issue.evidence.isBlank()
        ) {

            return false;
        }

        // =====================================================
        // REJECT GENERATED / NON-SOURCE TARGETS
        // =====================================================

        String normalizedFile =
                issue.file
                        .replace("\\", "/")
                        .toLowerCase();

        if (
                normalizedFile.contains("/target/")
                        || normalizedFile.contains("/build/")
                        || normalizedFile.contains("/.gradle/")
                        || normalizedFile.contains("/bin/")
                        || normalizedFile.endsWith(".class")
                        || normalizedFile.endsWith(".jar")
        ) {

            return false;
        }

        // =====================================================
        // TARGETED EVIDENCE CONTEXT
        // =====================================================

        String verificationQuery =
                """
                Verify this project diagnosis candidate using the actual
                project source code.

                TARGET FILE:
                %s

                LOCATION:
                %s

                CANDIDATE PROBLEM:
                %s

                CANDIDATE IMPACT:
                %s

                CANDIDATE EVIDENCE:
                %s

                Carefully inspect:
                - the target file
                - its callers
                - its callees
                - related entity/model classes
                - related DTOs
                - endpoint mappings
                - repository methods
                - relevant tests

                Determine whether the candidate problem can be directly
                proven from visible project code.

                IMPORTANT:
                Do not trust the candidate IMPACT automatically.

                Trace every endpoint, caller, callee, method, or HTTP
                operation mentioned by the candidate impact.

                A broad impact claim must be rejected or narrowed when the
                visible project source does not establish that relationship.

                If the problem is proven but the candidate impact is too broad,
                preserve the confirmed problem and produce a narrower impact
                statement based only on visible source evidence.

                Do not assume missing fields, endpoints, contracts, or data.
                """
                        .formatted(
                                issue.file,
                                issue.location,
                                issue.problem,
                                issue.impact,
                                issue.evidence
                        );

        String verificationContext;

        try {

            verificationContext =
                    projectContextService.buildProjectContext(
                            projectPath,
                            verificationQuery
                    );

            verificationContext =
                    enrichVerificationContextWithSourceFiles(
                            projectPath,
                            verificationContext
                    );

        } catch (Exception error) {

            System.out.println(
                    "EVIDENCE CONTEXT BUILD FAILED FOR ISSUE "
                            + issue.number
                            + " = "
                            + error.getMessage()
            );

            return false;
        }

        // =====================================================
        // TARGET FILE MUST BE PRESENT IN VERIFICATION CONTEXT
        // =====================================================

        String normalizedContext =
                verificationContext
                        .replace("\\", "/")
                        .toLowerCase();

        if (
                !normalizedContext.contains(
                        normalizedFile
                )
        ) {

            System.out.println(
                    "TARGET FILE NOT FOUND IN VERIFICATION CONTEXT = "
                            + issue.file
            );

            return false;
        }

        // =====================================================
        // COMPACT VERIFICATION PROMPT
        // =====================================================

        String verificationPrompt =
                """
                You are AIForge Studio's Evidence Verification Engine.

                Verify ONE diagnosis candidate using ONLY the supplied
                project source context.

                CANDIDATE
                FILE=%s
                LOCATION=%s
                PROBLEM=%s
                IMPACT=%s
                EVIDENCE=%s

                SOURCE CONTEXT
                %s

                VERIFICATION RULES

                1. VERIFIED=true only when the problematic code is visible.

                2. Candidate evidence must actually exist in SOURCE CONTEXT.

                3. The claimed bad behavior must follow directly from visible
                   source code.

                4. Expected/correct behavior must also be supported by visible
                   source code.

                5. Do not assume missing fields, methods, endpoints, callers,
                   contracts, database behavior, or runtime behavior.

                6. A DTO field does NOT prove the same field exists in an
                   entity/model.

                7. A null assignment is NOT automatically a bug.

                8. Method-name differences are NOT automatically bugs.
                   Inspect the actual implementation.

                9. Verify caller/callee and endpoint relationships when the
                   candidate depends on them.

                10. Do not broaden impact beyond the visible code path.

                11. Reject speculative reasoning such as:
                    may, might, could, possibly, probably, suggests,
                    if exposed, if configured, or expected by convention.

                SYMBOL / CONTRACT EVIDENCE

                Return only symbols actually visible in SOURCE CONTEXT.

                Verify required:
                - classes/types
                - entity/model fields
                - DTO fields
                - getters/setters
                - service methods
                - repository methods
                - controller methods
                - endpoint mappings
                - caller/callee relationships
                - request/response properties

                For every concrete symbol required by the candidate, include
                its exact visible form in VERIFIED_SYMBOLS.

                Example:

                VERIFIED_SYMBOLS=Student, Student.id,
                StudentService.getStudentById(), StudentRepository.findStudentById()

                Do NOT include a symbol unless it is visibly present.

                SYMBOL_CONTRACT_SUPPORTED=true ONLY when every important symbol
                and contract required to establish the issue is visibly
                supported.

                If the candidate depends on:
                - a missing field
                - missing getter/setter
                - missing method
                - missing endpoint
                - missing declaring type
                - invisible caller/callee relationship
                - a DTO field without corresponding model evidence

                then SYMBOL_CONTRACT_SUPPORTED=false.

                CRITICAL NULL RULE

                For code such as:

                dto.setCity(null);

                verify that visible source establishes:
                - city exists in the source model/data
                - city should flow into the DTO
                - the endpoint/caller expects that value
                - assigning null contradicts visible behavior

                If this cannot be established:

                VERIFIED=false

                IMPACT RULE

                IMPACT_SUPPORTED=true only when the complete candidate impact
                is directly established by visible source.

                If the candidate impact is too broad but the problem itself
                is proven:

                IMPACT_SUPPORTED=false

                Then provide only the narrowest evidence-based
                VERIFIED_IMPACT.

                VERIFIED_IMPACT must:
                - contain only visible affected behavior
                - contain no speculation
                - not claim unrelated endpoints/callers
                - not expand a local defect into project-wide impact

                Example:

                Candidate:
                IMPACT=All GET and PATCH operations are broken.

                Visible source:
                One GET endpoint passes id + 100 to the service.

                Correct:
                IMPACT_SUPPORTED=false
                VERIFIED_IMPACT=The getStudentById flow passes a transformed id to the service instead of the supplied id, causing incorrect lookup behavior in that visible flow.

                Do NOT claim that PATCH, DELETE, all GET operations, or the
                whole application are affected unless visibly established.

                EXPECTED BEHAVIOR

                Do not infer expected behavior from conventions alone.

                It must be supported by visible:
                - caller behavior
                - endpoint contract
                - method implementation
                - model/entity
                - DTO mapping
                - tests
                - explicit business logic
                - configuration

                ASSUMPTION RULE

                If the verification depends on an unsupported assumption,
                return:

                VERIFIED=false

                REQUIRED OUTPUT

                Return ONLY these lines:

                VERIFIED=<true|false>
                PROBLEM_VISIBLE=<true|false>
                EXPECTED_BEHAVIOR_SUPPORTED=<true|false>
                SYMBOL_CONTRACT_SUPPORTED=<true|false>
                IMPACT_SUPPORTED=<true|false>
                NO_UNSUPPORTED_ASSUMPTION=<true|false>
                VERIFIED_SYMBOLS=<comma-separated exact visible symbols>
                VERIFIED_IMPACT=<specific evidence-based impact>
                REASON=<one concise reason>

                VERIFIED_IMPACT must always be supplied when VERIFIED=true.
                """
                        .formatted(
                                issue.file,
                                issue.location,
                                issue.problem,
                                issue.impact,
                                issue.evidence,
                                verificationContext
                        );

        String verificationResponse;

        try {

            verificationResponse =
                    aiProviderManager.generateResponse(
                            List.of(
                                    new Content(
                                            "user",
                                            List.of(
                                                    new Part(
                                                            verificationPrompt
                                                    )
                                            )
                                    )
                            ),
                            AITaskType.PROJECT_QA
                    );

        } catch (Exception error) {

            System.out.println(
                    "EVIDENCE VERIFICATION AI FAILED FOR ISSUE "
                            + issue.number
                            + " = "
                            + error.getMessage()
            );

            return false;
        }

        System.out.println(
                "===================================="
        );

        System.out.println(
                "EVIDENCE VERIFICATION ISSUE "
                        + issue.number
        );

        System.out.println(
                verificationResponse
        );

        System.out.println(
                "===================================="
        );

        boolean verified =
                readBoolean(
                        verificationResponse,
                        "VERIFIED"
                );

        boolean problemVisible =
                readBoolean(
                        verificationResponse,
                        "PROBLEM_VISIBLE"
                );

        boolean expectedBehaviorSupported =
                readBoolean(
                        verificationResponse,
                        "EXPECTED_BEHAVIOR_SUPPORTED"
                );

        boolean impactSupported =
                readBoolean(
                        verificationResponse,
                        "IMPACT_SUPPORTED"
                );

        boolean symbolContractSupported =
                readBoolean(
                        verificationResponse,
                        "SYMBOL_CONTRACT_SUPPORTED"
                );

        String verifiedSymbols =
                extractField(
                        verificationResponse,
                        "VERIFIED_SYMBOLS"
                );

        boolean deterministicContractCheck =
                validateSymbolAndContractEvidence(
                        verificationContext,
                        issue,
                        verifiedSymbols
                );

        boolean noUnsupportedAssumption =
                readBoolean(
                        verificationResponse,
                        "NO_UNSUPPORTED_ASSUMPTION"
                );

        // =====================================================
        // READ VERIFIED / NARROWED IMPACT
        // =====================================================

        String verifiedImpact =
                extractField(
                        verificationResponse,
                        "VERIFIED_IMPACT"
                );

        if (
                verified
                        && problemVisible
                        && expectedBehaviorSupported
                        && symbolContractSupported
                        && deterministicContractCheck
                        && noUnsupportedAssumption
        ) {

            if (
                    verifiedImpact != null
                            && !verifiedImpact.isBlank()
            ) {

                issue.impact =
                        cleanValue(
                                verifiedImpact
                        );

                if (!impactSupported) {

                    System.out.println(
                            "CANDIDATE IMPACT WAS TOO BROAD - NARROWED IMPACT = "
                                    + issue.impact
                    );

                } else {

                    System.out.println(
                            "IMPACT VERIFIED = "
                                    + issue.impact
                    );
                }

            } else {

                issue.impact =
                        buildSafeImpactFallback(
                                issue
                        );

                System.out.println(
                        "VERIFIED IMPACT MISSING - SAFE FALLBACK = "
                                + issue.impact
                );
            }
        }

        // =====================================================
        // EXTRA DETERMINISTIC SAFETY CHECK
        // =====================================================

        String lowerEvidence =
                (
                        issue.problem
                                + " "
                                + issue.impact
                                + " "
                                + issue.evidence
                )
                        .toLowerCase();

        boolean containsWeakSpeculation =
                lowerEvidence.contains("if exposed")
                        || lowerEvidence.contains("may be")
                        || lowerEvidence.contains("might be")
                        || lowerEvidence.contains("could be")
                        || lowerEvidence.contains("possibly")
                        || lowerEvidence.contains("probably")
                        || lowerEvidence.contains("suggests");

        if (containsWeakSpeculation) {

            System.out.println(
                    "ISSUE REJECTED DUE TO SPECULATIVE LANGUAGE = "
                            + issue.number
            );

            return false;
        }

        return
                verified
                        && problemVisible
                        && expectedBehaviorSupported
                        && symbolContractSupported
                        && deterministicContractCheck
                        && noUnsupportedAssumption;
    }

    // =========================================================
    // ENRICH VERIFICATION CONTEXT
    // =========================================================

    private String enrichVerificationContextWithSourceFiles(
            String projectPath,
            String verificationContext
    ) {

        if (
                projectPath == null
                        || projectPath.isBlank()
                        || verificationContext == null
                        || verificationContext.isBlank()
        ) {

            return verificationContext;
        }

        Path root =
                Paths.get(
                                projectPath
                        )
                        .toAbsolutePath()
                        .normalize();

        if (!Files.exists(root)) {

            return verificationContext;
        }

        java.util.Set<String> likelyTypes =
                new java.util.LinkedHashSet<>();

        Matcher typeMatcher =
                Pattern.compile(
                                "\\b[A-Z][A-Za-z0-9_$]*\\b"
                        )
                        .matcher(
                                verificationContext
                        );

        while (
                typeMatcher.find()
        ) {

            String type =
                    typeMatcher.group();

            if (
                    type.length() > 1
                            && !List.of(
                            "GET",
                            "POST",
                            "PUT",
                            "PATCH",
                            "DELETE",
                            "HTTP",
                            "JSON",
                            "DTO",
                            "API"
                    ).contains(type)
            ) {

                likelyTypes.add(
                        type
                );
            }
        }

        if (
                likelyTypes.isEmpty()
        ) {

            return verificationContext;
        }

        StringBuilder enriched =
                new StringBuilder(
                        verificationContext
                );

        int addedFiles =
                0;

        try (
                java.util.stream.Stream<Path> files =
                        Files.walk(root)
        ) {

            List<Path> sourceFiles =
                    files
                            .filter(
                                    Files::isRegularFile
                            )
                            .filter(
                                    path ->
                                            isVerificationSourceFile(
                                                    path
                                            )
                            )
                            .filter(
                                    path ->
                                            !isVerificationExcludedPath(
                                                    path
                                            )
                            )
                            .toList();

            for (
                    Path sourceFile :
                    sourceFiles
            ) {

                if (
                        addedFiles >= 8
                ) {

                    break;
                }

                String fileName =
                        sourceFile
                                .getFileName()
                                .toString();

                String baseName =
                        fileName.contains(".")
                                ? fileName.substring(
                                0,
                                fileName.lastIndexOf('.')
                        )
                                : fileName;

                if (
                        !likelyTypes.contains(
                                baseName
                        )
                ) {

                    continue;
                }

                String source =
                        Files.readString(
                                sourceFile
                        );

                if (
                        source == null
                                || source.isBlank()
                ) {

                    continue;
                }

                Path relative =
                        root.relativize(
                                sourceFile
                        );

                String relativePath =
                        relative.toString()
                                .replace(
                                        "\\",
                                        "/"
                                );

                String declarationMarkerClass =
                        "class " + baseName;

                String declarationMarkerInterface =
                        "interface " + baseName;

                String declarationMarkerRecord =
                        "record " + baseName;

                String declarationMarkerEnum =
                        "enum " + baseName;

                boolean sourceAlreadyVisible =
                        verificationContext.contains(
                                declarationMarkerClass
                        )
                                || verificationContext.contains(
                                declarationMarkerInterface
                        )
                                || verificationContext.contains(
                                declarationMarkerRecord
                        )
                                || verificationContext.contains(
                                declarationMarkerEnum
                        );

                if (
                        verificationContext.contains(
                                relativePath
                        )
                                && sourceAlreadyVisible
                ) {

                    continue;
                }

                enriched.append(
                        "\n\n====================================\n"
                );

                enriched.append(
                        "DETERMINISTIC RELATED SOURCE FILE\n"
                );

                enriched.append(
                        "FILE: "
                                + relativePath
                                + "\n"
                );

                enriched.append(
                        "SOURCE:\n"
                );

                enriched.append(
                        source
                );

                enriched.append(
                        "\n====================================\n"
                );

                addedFiles++;
            }

        } catch (Exception ex) {

            System.out.println(
                    "VERIFICATION CONTEXT SOURCE ENRICHMENT FAILED = "
                            + ex.getMessage()
            );
        }

        System.out.println(
                "VERIFICATION CONTEXT RELATED SOURCE FILES ADDED = "
                        + addedFiles
        );

        return enriched.toString();
    }

    // =========================================================
    // VERIFICATION SOURCE FILE
    // =========================================================

    private boolean isVerificationSourceFile(
            Path path
    ) {

        if (
                path == null
                        || path.getFileName() == null
        ) {

            return false;
        }

        String name =
                path.getFileName()
                        .toString()
                        .toLowerCase();

        return name.endsWith(".java")
                || name.endsWith(".kt")
                || name.endsWith(".groovy")
                || name.endsWith(".js")
                || name.endsWith(".jsx")
                || name.endsWith(".ts")
                || name.endsWith(".tsx");
    }

    // =========================================================
    // VERIFICATION EXCLUDED PATH
    // =========================================================

    private boolean isVerificationExcludedPath(
            Path path
    ) {

        String normalized =
                path.toAbsolutePath()
                        .normalize()
                        .toString()
                        .replace(
                                "\\",
                                "/"
                        )
                        .toLowerCase();

        return normalized.contains("/target/")
                || normalized.contains("/build/")
                || normalized.contains("/.gradle/")
                || normalized.contains("/node_modules/")
                || normalized.contains("/dist/")
                || normalized.contains("/out/")
                || normalized.contains("/bin/")
                || normalized.contains("/.git/");
    }

    // =========================================================
    // SYMBOL / CONTRACT EVIDENCE GATE
    // =========================================================

    private boolean validateSymbolAndContractEvidence(
            String verificationContext,
            DiagnosisIssue issue,
            String verifiedSymbols
    ) {

        if (
                verificationContext == null
                        || verificationContext.isBlank()
                        || issue == null
        ) {

            return false;
        }

        // =====================================================
        // VERIFIED SYMBOL LIST MUST EXIST
        // =====================================================

        List<String> symbols =
                parseVerifiedSymbols(
                        verifiedSymbols
                );

        if (symbols.isEmpty()) {

            System.out.println(
                    "SYMBOL CONTRACT CHECK FAILED - NO VERIFIED SYMBOLS"
            );

            return false;
        }

        // =====================================================
        // EVERY EXPLICIT SYMBOL MUST EXIST
        // =====================================================
        for (
                String symbol
                : symbols
        ) {

            if (
                    symbol == null
                            || symbol.isBlank()
            ) {

                continue;
            }

            if (
                    isCompoundExpressionSymbol(
                            symbol
                    )
            ) {

                System.out.println(
                        "NON-SYMBOL EXPRESSION IGNORED = "
                                + symbol
                );

                continue;
            }

            if (
                    !visibleSymbolExists(
                            verificationContext,
                            symbol
                    )
            ) {

                System.out.println(
                        "SYMBOL CONTRACT CHECK FAILED = "
                                + symbol
                );

                return false;
            }
        }
        // =====================================================
        // NULL DTO / MAPPING HARDENING
        // =====================================================

        String candidateText =
                (
                        safe(issue.problem)
                                + " "
                                + safe(issue.impact)
                                + " "
                                + safe(issue.evidence)
                );

        List<String> nullMappedFields =
                extractNullMappedFields(
                        candidateText
                );

        if (
                !nullMappedFields.isEmpty()
        ) {

            String sourceType =
                    extractLikelySourceType(
                            verificationContext
                    );

            if (
                    sourceType == null
                            || sourceType.isBlank()
            ) {

                System.out.println(
                        "SYMBOL CONTRACT CHECK FAILED - SOURCE TYPE NOT VISIBLE"
                );

                return false;
            }

            for (
                    String field
                    : nullMappedFields
            ) {

                if (
                        !sourceFieldExists(
                                verificationContext,
                                sourceType,
                                field
                        )
                ) {

                    System.out.println(
                            "SOURCE FIELD CONTRACT FAILED = "
                                    + sourceType
                                    + "."
                                    + field
                    );

                    return false;
                }
            }
        }

        // =====================================================
        // EXPLICIT MEMBER METHOD CALLS
        // =====================================================

        List<String> memberMethods =
                extractMemberMethods(
                        candidateText
                );

        for (
                String method
                : memberMethods
        ) {

            if (
                    isCommonFrameworkMethod(
                            method
                    )
            ) {

                continue;
            }

            if (
                    !visibleMethodExists(
                            verificationContext,
                            method
                    )
            ) {

                System.out.println(
                        "METHOD CONTRACT CHECK FAILED = "
                                + method
                );

                return false;
            }
        }

        System.out.println(
                "SYMBOL CONTRACT CHECK PASSED"
        );

        return true;
    }

    // =========================================================
    // PARSE VERIFIED SYMBOLS
    // =========================================================

    private List<String> parseVerifiedSymbols(
            String value
    ) {

        List<String> symbols =
                new ArrayList<>();

        if (
                value == null
                        || value.isBlank()
        ) {

            return symbols;
        }

        String cleaned =
                value
                        .replace("```", "")
                        .trim();

        if (
                cleaned.equalsIgnoreCase("NONE")
                        || cleaned.equalsIgnoreCase("NOT_VISIBLE")
        ) {

            return symbols;
        }

        String[] parts =
                cleaned.split(",");

        for (
                String part
                : parts
        ) {

            String symbol =
                    part.trim();

            if (
                    !symbol.isBlank()
                            && !symbols.contains(
                            symbol
                    )
            ) {

                symbols.add(
                        symbol
                );
            }
        }

        return symbols;
    }

    private boolean isCompoundExpressionSymbol(
            String symbol
    ) {

        if (
                symbol == null
                        || symbol.isBlank()
        ) {

            return false;
        }

        String cleaned =
                symbol
                        .trim();

        return cleaned.contains("+")
                || cleaned.contains("-")
                || cleaned.contains("*")
                || cleaned.contains("/")
                || cleaned.contains("%")
                || cleaned.contains("&&")
                || cleaned.contains("||")
                || cleaned.contains("==")
                || cleaned.contains("!=")
                || cleaned.contains(">=")
                || cleaned.contains("<=")
                || cleaned.contains(">")
                || cleaned.contains("<")
                || cleaned.contains("?")
                || cleaned.contains(":");
    }

    // =========================================================
    // VISIBLE SYMBOL CHECK
    // =========================================================

    private boolean visibleSymbolExists(
            String context,
            String symbol
    ) {

        if (
                context == null
                        || context.isBlank()
                        || symbol == null
                        || symbol.isBlank()
        ) {

            return false;
        }

        String cleanedSymbol =
                symbol
                        .trim()
                        .replace(
                                "```",
                                ""
                        )
                        .trim();

        // -----------------------------------------------------
        // ANNOTATION SYMBOL
        // -----------------------------------------------------

        Matcher annotationMatcher =
                Pattern.compile(
                                "^@([A-Za-z_$][A-Za-z0-9_$]*)"
                                        + "(?:\\s*\\(.*\\))?$"
                        )
                        .matcher(
                                cleanedSymbol
                        );

        if (
                annotationMatcher.matches()
        ) {

            String annotationName =
                    annotationMatcher.group(
                            1
                    );

            Pattern annotationPattern =
                    Pattern.compile(
                            "@"
                                    + Pattern.quote(
                                    annotationName
                            )
                                    + "\\b"
                    );

            return annotationPattern
                    .matcher(
                            context
                    )
                    .find();
        }

        // -----------------------------------------------------
        // ANNOTATED PARAMETER SYMBOL
        // -----------------------------------------------------

        Matcher annotatedParameterMatcher =
                Pattern.compile(
                                "@([A-Za-z_$][A-Za-z0-9_$]*)"
                                        + "\\s+"
                                        + "[A-Za-z0-9_<>,.?\\[\\]]+"
                                        + "\\s+"
                                        + "([A-Za-z_$][A-Za-z0-9_$]*)"
                        )
                        .matcher(
                                cleanedSymbol
                        );

        if (
                annotatedParameterMatcher.matches()
        ) {

            String annotationName =
                    annotatedParameterMatcher.group(
                            1
                    );

            String parameterName =
                    annotatedParameterMatcher.group(
                            2
                    );

            Pattern annotationPattern =
                    Pattern.compile(
                            "@"
                                    + Pattern.quote(
                                    annotationName
                            )
                                    + "\\b"
                    );

            Pattern parameterPattern =
                    Pattern.compile(
                            "\\b"
                                    + Pattern.quote(
                                    parameterName
                            )
                                    + "\\b"
                    );

            return annotationPattern
                    .matcher(
                            context
                    )
                    .find()
                    &&
                    parameterPattern
                            .matcher(
                                    context
                            )
                            .find();
        }

        String normalizedSymbol =
                cleanedSymbol
                        .replace(
                                " ",
                                ""
                        );

        // -----------------------------------------------------
        // METHOD SYMBOL
        // -----------------------------------------------------

        Matcher qualifiedMethodMatcher =
                Pattern.compile(
                                "^([A-Za-z_$][A-Za-z0-9_$]*)"
                                        + "\\."
                                        + "([A-Za-z_$][A-Za-z0-9_$]*)"
                                        + "\\s*(?:\\(.*\\))?$"
                        )
                        .matcher(
                                cleanedSymbol
                        );

        if (
                qualifiedMethodMatcher.matches()
        ) {

            String typeName =
                    qualifiedMethodMatcher.group(
                            1
                    );

            String methodName =
                    qualifiedMethodMatcher.group(
                            2
                    );

            Pattern typePattern =
                    Pattern.compile(
                            "\\b(?:class|record|interface|enum)"
                                    + "\\s+"
                                    + Pattern.quote(
                                    typeName
                            )
                                    + "\\b"
                    );

            boolean typeExists =
                    typePattern
                            .matcher(
                                    context
                            )
                            .find();

            if (!typeExists) {

                return false;
            }

            return visibleMethodExists(
                    context,
                    methodName
            );
        }

        // -----------------------------------------------------
        // UNQUALIFIED METHOD SYMBOL
        // -----------------------------------------------------

        Matcher methodMatcher =
                Pattern.compile(
                                "^([A-Za-z_$][A-Za-z0-9_$]*)"
                                        + "\\s*\\(.*\\)$"
                        )
                        .matcher(
                                cleanedSymbol
                        );

        if (
                methodMatcher.matches()
        ) {

            String methodName =
                    methodMatcher.group(
                            1
                    );

            return visibleMethodExists(
                    context,
                    methodName
            );
        }

        // -----------------------------------------------------
        // CLASS.FIELD SYMBOL
        // -----------------------------------------------------

        Matcher fieldMatcher =
                Pattern.compile(
                                "^([A-Za-z_$][A-Za-z0-9_$]*)"
                                        + "\\."
                                        + "([A-Za-z_$][A-Za-z0-9_$]*)$"
                        )
                        .matcher(
                                normalizedSymbol
                        );

        if (
                fieldMatcher.matches()
        ) {

            String typeName =
                    fieldMatcher.group(
                            1
                    );

            String fieldName =
                    fieldMatcher.group(
                            2
                    );

            return sourceFieldExists(
                    context,
                    typeName,
                    fieldName
            );
        }

        // -----------------------------------------------------
        // PLAIN METHOD SYMBOL
        //
        // Example:
        // getStudentById
        // -----------------------------------------------------

        if (
                normalizedSymbol.matches(
                        "^[A-Za-z_$][A-Za-z0-9_$]*$"
                )
        ) {

            if (
                    visibleMethodExists(
                            context,
                            normalizedSymbol
                    )
            ) {

                return true;
            }
        }

        // -----------------------------------------------------
        // CLASS / TYPE SYMBOL
        // -----------------------------------------------------

        Pattern typePattern =
                Pattern.compile(
                        "\\b(?:class|record|interface|enum)"
                                + "\\s+"
                                + Pattern.quote(
                                normalizedSymbol
                        )
                                + "\\b"
                );

        return typePattern
                .matcher(
                        context
                )
                .find();
    }

    // =========================================================
    // VISIBLE METHOD CHECK
    // =========================================================

    private boolean visibleMethodExists(
            String context,
            String methodName
    ) {

        if (
                context == null
                        || context.isBlank()
                        || methodName == null
                        || methodName.isBlank()
        ) {

            return false;
        }

        Pattern pattern =
                Pattern.compile(
                        "\\b"
                                + Pattern.quote(
                                methodName
                        )
                                + "\\s*\\("
                );

        return pattern
                .matcher(
                        context
                )
                .find();
    }

    // =========================================================
    // SOURCE FIELD CHECK
    // =========================================================

    private boolean sourceFieldExists(
            String context,
            String typeName,
            String fieldName
    ) {

        if (
                context == null
                        || context.isBlank()
                        || typeName == null
                        || typeName.isBlank()
                        || fieldName == null
                        || fieldName.isBlank()
        ) {

            return false;
        }

        String classSection =
                extractTypeSection(
                        context,
                        typeName
                );

        if (
                classSection == null
                        || classSection.isBlank()
        ) {

            return false;
        }

        // -----------------------------------------------------
        // FIELD DECLARATION
        // -----------------------------------------------------

        Pattern fieldPattern =
                Pattern.compile(
                        "(?m)\\b"
                                + "(?:private|protected|public)"
                                + "\\s+"
                                + "(?:static\\s+)?"
                                + "(?:final\\s+)?"
                                + "[A-Za-z0-9_<>,.?\\[\\] ]+"
                                + "\\s+"
                                + Pattern.quote(
                                fieldName
                        )
                                + "\\s*(?:=|;)"
                );

        if (
                fieldPattern
                        .matcher(
                                classSection
                        )
                        .find()
        ) {

            return true;
        }

        // -----------------------------------------------------
        // GETTER
        // -----------------------------------------------------

        String capitalized =
                capitalize(
                        fieldName
                );

        Pattern getterPattern =
                Pattern.compile(
                        "\\bget"
                                + Pattern.quote(
                                capitalized
                        )
                                + "\\s*\\("
                );

        if (
                getterPattern
                        .matcher(
                                classSection
                        )
                        .find()
        ) {

            return true;
        }

        // -----------------------------------------------------
        // BOOLEAN GETTER
        // -----------------------------------------------------

        Pattern booleanGetterPattern =
                Pattern.compile(
                        "\\bis"
                                + Pattern.quote(
                                capitalized
                        )
                                + "\\s*\\("
                );

        return booleanGetterPattern
                .matcher(
                        classSection
                )
                .find();
    }

    // =========================================================
    // EXTRACT TYPE SECTION
    // =========================================================

    private String extractTypeSection(
            String context,
            String typeName
    ) {

        if (
                context == null
                        || context.isBlank()
                        || typeName == null
                        || typeName.isBlank()
        ) {

            return "";
        }

        Pattern typePattern =
                Pattern.compile(
                        "(?s)"
                                + "\\b(?:public\\s+|protected\\s+|private\\s+)?"
                                + "(?:class|record|interface|enum)"
                                + "\\s+"
                                + Pattern.quote(
                                typeName
                        )
                                + "\\b"
                );

        Matcher matcher =
                typePattern.matcher(
                        context
                );

        if (
                !matcher.find()
        ) {

            return "";
        }

        int start =
                matcher.start();

        Matcher nextType =
                Pattern.compile(
                                "(?m)^\\s*(?:public\\s+|protected\\s+|private\\s+)?"
                                        + "(?:class|record|interface|enum)"
                                        + "\\s+[A-Za-z_$][A-Za-z0-9_$]*\\b"
                        )
                        .matcher(
                                context
                        );

        int end =
                context.length();

        while (
                nextType.find()
        ) {

            if (
                    nextType.start()
                            > start
            ) {

                end =
                        nextType.start();

                break;
            }
        }

        // Prevent an extremely large scan.
        if (
                end - start
                        > 30000
        ) {

            end =
                    Math.min(
                            context.length(),
                            start + 30000
                    );
        }

        return context.substring(
                start,
                end
        );
    }

    // =========================================================
    // EXTRACT NULL-MAPPED FIELDS
    // =========================================================

    private List<String> extractNullMappedFields(
            String text
    ) {

        List<String> fields =
                new ArrayList<>();

        if (
                text == null
                        || text.isBlank()
        ) {

            return fields;
        }

        Pattern setterPattern =
                Pattern.compile(
                        "\\.set([A-Z][A-Za-z0-9_]*)"
                                + "\\s*\\(\\s*null\\s*\\)"
                );

        Matcher setterMatcher =
                setterPattern.matcher(
                        text
                );

        while (
                setterMatcher.find()
        ) {

            String field =
                    decapitalize(
                            setterMatcher.group(
                                    1
                            )
                    );

            if (
                    !fields.contains(
                            field
                    )
            ) {

                fields.add(
                        field
                );
            }
        }

        Pattern prosePattern =
                Pattern.compile(
                        "(?i)\\bsets?\\s+"
                                + "([A-Za-z][A-Za-z0-9_]*)"
                                + "(?:\\s+and\\s+"
                                + "([A-Za-z][A-Za-z0-9_]*))?"
                                + "\\s+to\\s+null"
                );

        Matcher proseMatcher =
                prosePattern.matcher(
                        text
                );

        while (
                proseMatcher.find()
        ) {

            String field1 =
                    decapitalize(
                            proseMatcher.group(
                                    1
                            )
                    );

            if (
                    !fields.contains(
                            field1
                    )
            ) {

                fields.add(
                        field1
                );
            }

            String second =
                    proseMatcher.group(
                            2
                    );

            if (
                    second != null
                            && !second.isBlank()
            ) {

                String field2 =
                        decapitalize(
                                second
                        );

                if (
                        !fields.contains(
                                field2
                        )
                ) {

                    fields.add(
                            field2
                    );
                }
            }
        }

        return fields;
    }

    // =========================================================
    // EXTRACT LIKELY SOURCE TYPE
    // =========================================================

    private String extractLikelySourceType(
            String context
    ) {

        if (
                context == null
                        || context.isBlank()
        ) {

            return "";
        }

        Pattern pattern =
                Pattern.compile(
                        "\\b([A-Z][A-Za-z0-9_]*)"
                                + "\\s+([a-z][A-Za-z0-9_]*)"
                                + "\\s*=\\s*[^;\\n]+;"
                );

        Matcher matcher =
                pattern.matcher(
                        context
                );

        while (
                matcher.find()
        ) {

            String type =
                    matcher.group(
                            1
                    );

            String lowerType =
                    type.toLowerCase();

            if (
                    lowerType.contains(
                            "dto"
                    )
                            || lowerType.contains(
                            "request"
                    )
                            || lowerType.contains(
                            "response"
                    )
                            || lowerType.contains(
                            "builder"
                    )
                            || lowerType.contains(
                            "optional"
                    )
            ) {

                continue;
            }

            return type;
        }

        return "";
    }

    // =========================================================
    // EXTRACT MEMBER METHODS
    // =========================================================

    private List<String> extractMemberMethods(
            String text
    ) {

        List<String> methods =
                new ArrayList<>();

        if (
                text == null
                        || text.isBlank()
        ) {

            return methods;
        }

        Pattern pattern =
                Pattern.compile(
                        "\\.([A-Za-z_$][A-Za-z0-9_$]*)"
                                + "\\s*\\("
                );

        Matcher matcher =
                pattern.matcher(
                        text
                );

        while (
                matcher.find()
        ) {

            String method =
                    matcher.group(
                            1
                    );

            if (
                    !methods.contains(
                            method
                    )
            ) {

                methods.add(
                        method
                );
            }
        }

        return methods;
    }

    // =========================================================
    // COMMON FRAMEWORK METHODS
    // =========================================================

    private boolean isCommonFrameworkMethod(
            String method
    ) {

        if (
                method == null
                        || method.isBlank()
        ) {

            return false;
        }

        return List.of(
                "findById",
                "findAll",
                "save",
                "saveAll",
                "saveAndFlush",
                "delete",
                "deleteById",
                "deleteAll",
                "existsById",
                "count",
                "flush",
                "getReferenceById"
        ).contains(
                method
        );
    }

    // =========================================================
    // CAPITALIZE
    // =========================================================

    private String capitalize(
            String value
    ) {

        if (
                value == null
                        || value.isBlank()
        ) {

            return "";
        }

        return
                Character.toUpperCase(
                        value.charAt(
                                0
                        )
                )
                        + value.substring(
                        1
                );
    }

    // =========================================================
    // DECAPITALIZE
    // =========================================================

    private String decapitalize(
            String value
    ) {

        if (
                value == null
                        || value.isBlank()
        ) {

            return "";
        }

        return
                Character.toLowerCase(
                        value.charAt(
                                0
                        )
                )
                        + value.substring(
                        1
                );
    }

    // =========================================================
    // SAFE IMPACT FALLBACK
    // =========================================================

    private String buildSafeImpactFallback(
            DiagnosisIssue issue
    ) {

        String location =
                safe(
                        issue.location
                );

        String file =
                safe(
                        issue.file
                );

        return
                "The defect directly affects the behavior of "
                        + location
                        + " in "
                        + file
                        + "; broader impact beyond the visible code path is not established.";
    }

    // =========================================================
    // PARSE AI ISSUES
    // =========================================================

    private List<DiagnosisIssue> parseIssues(
            String response
    ) {

        List<DiagnosisIssue> issues =
                new ArrayList<>();

        if (
                response == null
                        || response.isBlank()
        ) {

            return issues;
        }

        Pattern issuePattern =
                Pattern.compile(
                        "(?ms)^\\s*ISSUE_(\\d+)\\s*:\\s*\\n?(.*?)(?=^\\s*ISSUE_\\d+\\s*:|^\\s*PROJECT_STATUS\\s*=|\\z)"
                );

        Matcher matcher =
                issuePattern.matcher(
                        response
                );

        while (
                matcher.find()
                        && issues.size()
                        < MAX_CANDIDATE_ISSUES
        ) {

            int number;

            try {

                number =
                        Integer.parseInt(
                                matcher.group(
                                        1
                                )
                        );

            } catch (Exception error) {

                continue;
            }

            String block =
                    matcher.group(
                            2
                    );

            DiagnosisIssue issue =
                    new DiagnosisIssue();

            issue.number =
                    number;

            issue.type =
                    extractField(
                            block,
                            "TYPE"
                    );

            issue.file =
                    extractField(
                            block,
                            "FILE"
                    );

            issue.location =
                    extractField(
                            block,
                            "LOCATION"
                    );

            issue.problem =
                    extractField(
                            block,
                            "PROBLEM"
                    );

            issue.impact =
                    extractField(
                            block,
                            "IMPACT"
                    );

            issue.evidence =
                    extractEvidenceField(
                            block
                    );

            issue.confidence =
                    extractField(
                            block,
                            "CONFIDENCE"
                    );

            if (
                    issue.file != null
                            && !issue.file.isBlank()
                            && issue.problem != null
                            && !issue.problem.isBlank()
                            && issue.evidence != null
                            && !issue.evidence.isBlank()
            ) {

                issues.add(
                        issue
                );
            }
        }

        return issues;
    }

    // =========================================================
    // EXTRACT FIELD
    // =========================================================

    private String extractField(
            String block,
            String field
    ) {

        if (
                block == null
                        || block.isBlank()
        ) {

            return "";
        }

        Pattern pattern =
                Pattern.compile(
                        "(?mi)^\\s*"
                                + Pattern.quote(
                                field
                        )
                                + "\\s*=\\s*(.*?)\\s*$"
                );

        Matcher matcher =
                pattern.matcher(
                        block
                );

        if (!matcher.find()) {

            return "";
        }

        return cleanValue(
                matcher.group(
                        1
                )
        );
    }

    // =========================================================
    // EXTRACT EVIDENCE FIELD
    // =========================================================

    private String extractEvidenceField(
            String block
    ) {

        if (
                block == null
                        || block.isBlank()
        ) {

            return "";
        }

        Pattern pattern =
                Pattern.compile(
                        "(?ms)^\\s*EVIDENCE\\s*=\\s*(.*?)(?=^\\s*CONFIDENCE\\s*=|\\z)"
                );

        Matcher matcher =
                pattern.matcher(
                        block
                );

        if (!matcher.find()) {

            return "";
        }

        return cleanValue(
                matcher.group(
                        1
                )
        );
    }

    // =========================================================
    // CLEAN FIELD VALUE
    // =========================================================

    private String cleanValue(
            String value
    ) {

        if (value == null) {

            return "";
        }

        return value
                .replace(
                        "```",
                        ""
                )
                .replace(
                        "**",
                        ""
                )
                .trim();
    }

    // =========================================================
    // READ BOOLEAN
    // =========================================================

    private boolean readBoolean(
            String response,
            String field
    ) {

        if (
                response == null
                        || response.isBlank()
        ) {

            return false;
        }

        Pattern pattern =
                Pattern.compile(
                        "(?mi)^\\s*"
                                + Pattern.quote(
                                field
                        )
                                + "\\s*=\\s*(true|false)\\s*$"
                );

        Matcher matcher =
                pattern.matcher(
                        response
                );

        if (!matcher.find()) {

            return false;
        }

        return Boolean.parseBoolean(
                matcher.group(
                        1
                )
        );
    }

    // =========================================================
    // FINAL DIAGNOSIS
    // =========================================================

    private String buildFinalDiagnosis(
            List<DiagnosisIssue> verifiedIssues,
            String buildStatus,
            String testStatus
    ) {

        boolean buildFailed =
                "BUILD_FAILED".equals(
                        buildStatus
                );

        StringBuilder output =
                new StringBuilder();

        if (
                verifiedIssues == null
                        || verifiedIssues.isEmpty()
        ) {

            output.append(
                    "PROJECT_STATUS="
            );

            output.append(
                    buildFailed
                            ? "BUILD_FAILED"
                            : "HEALTHY"
            );

            output.append(
                    "\n"
            );

            output.append(
                    "ISSUE_COUNT=0\n"
            );

            output.append(
                    "NO_CONFIRMED_ISSUES=true"
            );

            return output.toString();
        }

        output.append(
                "PROJECT_STATUS=ISSUES_FOUND\n"
        );

        output.append(
                "ISSUE_COUNT="
        );

        output.append(
                verifiedIssues.size()
        );

        output.append(
                "\n"
        );

        int finalNumber =
                1;

        for (
                DiagnosisIssue issue
                : verifiedIssues
        ) {

            output.append(
                    "ISSUE_"
            );

            output.append(
                    finalNumber
            );

            output.append(
                    ":\n"
            );

            output.append(
                    "TYPE="
            );

            output.append(
                    safe(
                            issue.type
                    )
            );

            output.append(
                    "\n"
            );

            output.append(
                    "FILE="
            );

            output.append(
                    safe(
                            issue.file
                    )
            );

            output.append(
                    "\n"
            );

            output.append(
                    "LOCATION="
            );

            output.append(
                    safe(
                            issue.location
                    )
            );

            output.append(
                    "\n"
            );

            output.append(
                    "PROBLEM="
            );

            output.append(
                    safe(
                            issue.problem
                    )
            );

            output.append(
                    "\n"
            );

            output.append(
                    "IMPACT="
            );

            output.append(
                    safe(
                            issue.impact
                    )
            );

            output.append(
                    "\n"
            );

            output.append(
                    "EVIDENCE="
            );

            output.append(
                    safe(
                            issue.evidence
                    )
            );

            output.append(
                    "\n"
            );

            output.append(
                    "CONFIDENCE="
            );

            output.append(
                    normalizeConfidence(
                            issue.confidence
                    )
            );

            output.append(
                    "\n"
            );

            finalNumber++;
        }

        return output
                .toString()
                .trim();
    }

    // =========================================================
    // NO ISSUE NORMALIZATION
    // =========================================================

    private String normalizeNoIssueResult(
            String originalResponse,
            boolean buildSuccessful
    ) {

        String response =
                originalResponse == null
                        ? ""
                        : originalResponse.trim();

        boolean noConfirmedIssues =
                response.lines()
                        .map(String::trim)
                        .anyMatch(
                                "NO_CONFIRMED_ISSUES=true"::equalsIgnoreCase
                        );

        if (noConfirmedIssues) {

            if (buildSuccessful) {

                return """
                    PROJECT_STATUS=HEALTHY
                    ISSUE_COUNT=0
                    NO_CONFIRMED_ISSUES=true
                    """.trim();
            }

            return """
                PROJECT_STATUS=BUILD_FAILED
                ISSUE_COUNT=0
                NO_CONFIRMED_ISSUES=true
                """.trim();
        }

        if (buildSuccessful) {

            return """
                PROJECT_STATUS=HEALTHY
                ISSUE_COUNT=0
                NO_CONFIRMED_ISSUES=true
                """.trim();
        }

        return """
            PROJECT_STATUS=BUILD_FAILED
            ISSUE_COUNT=0
            NO_CONFIRMED_ISSUES=true
            """.trim();
    }
    // =========================================================
    // SAFE STRING
    // =========================================================

    private String safe(
            String value
    ) {

        if (
                value == null
                        || value.isBlank()
        ) {

            return "NOT_VISIBLE";
        }

        return value.trim();
    }

    // =========================================================
    // NORMALIZE CONFIDENCE
    // =========================================================

    private String normalizeConfidence(
            String confidence
    ) {

        if (confidence == null) {

            return "MEDIUM";
        }

        String value =
                confidence
                        .trim()
                        .toUpperCase();

        if ("HIGH".equals(value)) {

            return "HIGH";
        }

        return "MEDIUM";
    }

    // =========================================================
    // ISSUE MODEL
    // =========================================================

    private static class DiagnosisIssue {

        private int number;

        private String type;

        private String file;

        private String location;

        private String problem;

        private String impact;

        private String evidence;

        private String confidence;
    }

    // =========================================================
    // RESULT
    // =========================================================

    public static class ProjectDiagnosisResult {

        private final boolean success;
        private final String output;

        public ProjectDiagnosisResult(
                boolean success,
                String output
        ) {

            this.success =
                    success;

            this.output =
                    output;
        }

        public boolean isSuccess() {

            return success;
        }

        public String getOutput() {

            return output;
        }
    }
}