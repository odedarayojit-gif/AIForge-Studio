package com.aiforge.backend.service;

import com.aiforge.backend.entity.User;
import org.springframework.stereotype.Service;
import org.springframework.beans.factory.annotation.Autowired;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

@Service
public class MultiErrorFixService {

    private final ProjectDiagnosticService projectDiagnosticService;
    private final ProjectDiagnosisService projectDiagnosisService;
    private final ErrorDependencyService errorDependencyService;
    private final CodeAgentService codeAgentService;

    private final BatchFixPlannerService batchFixPlannerService;
    private final BatchFixContextService batchFixContextService;
    private final BatchFixExecutorService batchFixExecutorService;
    private final BatchFixApplyService batchFixApplyService;
    private final ProjectBuildService projectBuildService;
    private final ProjectFileEditService projectFileEditService;
    private final CodeAgentProgressService codeAgentProgressService;
    private final RuntimeEndpointVerificationService runtimeEndpointVerificationService;
    private final RuntimeEndpointDiscoveryService runtimeEndpointDiscoveryService;
    private final RuntimeRegressionTestService runtimeRegressionTestService;
    private final ProjectInventoryService projectInventoryService;
    private final AgentIntentService agentIntentService;
    private final CodeAgentSessionService codeAgentSessionService;

    @Autowired(required = false)
    private GitCheckpointService gitCheckpointService;

    public MultiErrorFixService(
            ProjectDiagnosticService projectDiagnosticService,
            ProjectDiagnosisService projectDiagnosisService,
            ErrorDependencyService errorDependencyService,
            CodeAgentService codeAgentService,
            BatchFixPlannerService batchFixPlannerService,
            BatchFixContextService batchFixContextService,
            BatchFixExecutorService batchFixExecutorService,
            BatchFixApplyService batchFixApplyService,
            ProjectBuildService projectBuildService,
            ProjectFileEditService projectFileEditService,
            CodeAgentProgressService codeAgentProgressService,
            RuntimeEndpointVerificationService runtimeEndpointVerificationService,
            RuntimeEndpointDiscoveryService runtimeEndpointDiscoveryService,
            RuntimeRegressionTestService runtimeRegressionTestService,
            ProjectInventoryService projectInventoryService,
            AgentIntentService agentIntentService,
            CodeAgentSessionService codeAgentSessionService
    ) {

        this.projectDiagnosticService =
                projectDiagnosticService;

        this.projectDiagnosisService =
                projectDiagnosisService;

        this.errorDependencyService =
                errorDependencyService;

        this.codeAgentService =
                codeAgentService;

        this.batchFixPlannerService =
                batchFixPlannerService;

        this.batchFixContextService =
                batchFixContextService;

        this.batchFixExecutorService =
                batchFixExecutorService;

        this.batchFixApplyService =
                batchFixApplyService;

        this.projectBuildService =
                projectBuildService;

        this.projectFileEditService =
                projectFileEditService;

        this.codeAgentProgressService =
                codeAgentProgressService;

        this.runtimeEndpointVerificationService =
                runtimeEndpointVerificationService;

        this.runtimeEndpointDiscoveryService =
                runtimeEndpointDiscoveryService;

        this.runtimeRegressionTestService =
                runtimeRegressionTestService;

        this.projectInventoryService =
                projectInventoryService;

        this.agentIntentService =
                agentIntentService;
        this.codeAgentSessionService = codeAgentSessionService;
    }

    public MultiFixResult fixProject(
            Long projectId,
            String projectPath,
            String userRequest
    ) {
        return fixProject(
                null,
                projectId,
                projectPath,
                userRequest
        );
    }

    public MultiFixResult fixProject(
            User user,
            Long projectId,
            String projectPath,
            String userRequest
    ) {
        return fixProject(
                user,
                projectId,
                projectPath,
                userRequest,
                false
        );
    }

    public MultiFixResult fixProject(
            Long projectId,
            String projectPath,
            String userRequest,
            boolean plannerRuntimeRequested
    ) {
        return fixProject(
                null,
                projectId,
                projectPath,
                userRequest,
                plannerRuntimeRequested
        );
    }

    public MultiFixResult fixProject(
            User user,
            Long projectId,
            String projectPath,
            String userRequest,
            boolean plannerRuntimeRequested
    ) {
        return fixProject(
                user,
                projectId,
                projectPath,
                userRequest,
                plannerRuntimeRequested,
                List.of()
        );
    }

    public MultiFixResult fixProject(
            Long projectId,
            String projectPath,
            String userRequest,
            boolean plannerRuntimeRequested,
            List<String> directChangedFiles
    ) {
        return fixProject(
                null,
                projectId,
                projectPath,
                userRequest,
                plannerRuntimeRequested,
                directChangedFiles
        );
    }

    public MultiFixResult fixProject(
            User user,
            Long projectId,
            String projectPath,
            String userRequest,
            boolean plannerRuntimeRequested,
            List<String> directChangedFiles
    ) {
        codeAgentSessionService.start(projectId);

        try {
            return executeFixProject(
                    user,
                    projectId,
                    projectPath,
                    userRequest,
                    plannerRuntimeRequested,
                    directChangedFiles
            );
        } catch (CodeAgentSessionService.CodeAgentCancelledException cancellation) {
            System.out.println("====================================");
            System.out.println("CODE AGENT CANCELLED");
            System.out.println(cancellation.getMessage());
            System.out.println("====================================");

            codeAgentProgressService.update(
                    projectId,
                    "CANCELLED",
                    cancellation.getMessage(),
                    0
            );

            return new MultiFixResult(
                    false,
                    0,
                    0,
                    List.of(),
                    List.of(
                            "Code Agent cancelled.",
                            cancellation.getMessage()
                    ),
                    cancellation.getMessage()
            );
        } finally {
            codeAgentSessionService.remove(projectId);
        }
    }

    // =========================================================
    // FIX COMPLETE PROJECT
    // =========================================================

    private MultiFixResult executeFixProject(
            Long projectId,
            String projectPath,
            String userRequest,
            boolean plannerRuntimeRequested,
            List<String> directChangedFiles
    ) {
        return executeFixProject(
                null,
                projectId,
                projectPath,
                userRequest,
                plannerRuntimeRequested,
                directChangedFiles
        );
    }

    private MultiFixResult executeFixProject(
            User user,
            Long projectId,
            String projectPath,
            String userRequest,
            boolean plannerRuntimeRequested,
            List<String> directChangedFiles
    ) {
        int maxRounds = 5;

        codeAgentProgressService.update(
                projectId,
                "DIAGNOSING",
                "Starting project diagnosis...",
                0
        );

        List<String> fixedFiles =
                new ArrayList<>();

        List<String> activityLog =
                new ArrayList<>();

        ProjectInventoryService.ProjectInventory
                projectInventory =
                projectInventoryService.analyzeProject(
                        projectPath
                );
        codeAgentSessionService.checkActive(projectId);

        System.out.println(
                "===================================="
        );

        System.out.println(
                "PROJECT INVENTORY"
        );

        System.out.println(
                "SUCCESS = "
                        + projectInventory.isSuccess()
        );

        System.out.println(
                "PROJECT TYPE = "
                        + projectInventory.getProjectType()
        );

        System.out.println(
                "TOTAL FILES = "
                        + projectInventory.getFiles().size()
        );

        System.out.println(
                "SOURCE FILES = "
                        + projectInventory.getSourceFiles().size()
        );

        System.out.println(
                "BUILD FILES = "
                        + projectInventory.getBuildFiles()
        );

        System.out.println(
                "EXTENSIONS = "
                        + projectInventory.getExtensionCounts()
        );

        if (!projectInventory.isSuccess()) {

            System.out.println(
                    "PROJECT INVENTORY ERROR = "
                            + projectInventory.getError()
            );

        } else {

            activityLog.add(
                    "Project inventory completed: "
                            + projectInventory.getProjectType()
                            + " project with "
                            + projectInventory.getFiles().size()
                            + " files."
            );
        }

        System.out.println(
                "===================================="
        );

        // =====================================================
        // AI AGENT INTENT UNDERSTANDING
        // =====================================================

        AgentIntentService.AgentIntentResult agentIntent =
                agentIntentService.understand(
                        userRequest
                );
        codeAgentSessionService.checkActive(projectId);

        System.out.println(
                "===================================="
        );

        System.out.println(
                "AI AGENT INTENT"
        );

        System.out.println(
                "INTENT = "
                        + agentIntent.getIntent()
        );

        System.out.println(
                "AUTO FIX = "
                        + agentIntent.isAutoFix()
        );

        System.out.println(
                "SCOPE = "
                        + agentIntent.getScope()
        );

        System.out.println(
                "RUNTIME = "
                        + agentIntent.isRuntime()
        );

        System.out.println(
                "===================================="
        );

        RuntimeVerificationRequest detectedRuntimeRequest =
                detectRuntimeVerificationRequest(
                        userRequest
                );

        RuntimeVerificationRequest runtimeRequest =
                resolvePlannerRuntimeRequest(
                        projectPath,
                        detectedRuntimeRequest,
                        plannerRuntimeRequested
                );

        if (
                runtimeRequest.isRequested()
                        && directChangedFiles != null
                        && !directChangedFiles.isEmpty()
        ) {
            RuntimeVerificationRequest refinedRuntimeRequest =
                    refineRuntimeRequestFromChangedFilePaths(
                            projectPath,
                            runtimeRequest,
                            directChangedFiles
                    );

            if (refinedRuntimeRequest != null) {
                runtimeRequest = refinedRuntimeRequest;
            }
        }

        /*
         * =====================================================
         * DIRECT EDIT VERIFICATION MODE
         * =====================================================
         * UniversalAgent already performed the requested direct
         * code edit. When runtime verification is also requested,
         * this phase must verify the result only.
         *
         * It must NOT enter the autonomous multi-round repair loop.
         */
        boolean directEditVerificationMode =
                runtimeRequest.isRequested()
                        && directChangedFiles != null
                        && !directChangedFiles.isEmpty();

        System.out.println(
                "DIRECT EDIT VERIFICATION MODE = "
                        + directEditVerificationMode
        );

        // =====================================================
        // AUTONOMOUS LOGIC FIX REQUEST
        // =====================================================

        boolean autoFixRequested =
                agentIntent != null
                        && (
                        agentIntent.isAutoFix()
                                || agentIntent.getIntent()
                                == AgentIntentService.AgentIntent.ERROR_FIX
                );

        System.out.println(
                "AUTONOMOUS LOGIC FIX REQUEST = "
                        + autoFixRequested
        );



        // =====================================================
        // RUNTIME REQUEST RESOLUTION
        // =====================================================

        if (runtimeRequest.isRequested()) {

            System.out.println(
                    "===================================="
            );

            System.out.println(
                    "RUNTIME ENDPOINT DISCOVERY STARTED"
            );

            RuntimeEndpointDiscoveryService.EndpointDescriptor
                    resolvedEndpoint =
                    runtimeEndpointDiscoveryService
                            .resolveEndpoint(
                                    projectPath,
                                    runtimeRequest.getHttpMethod(),
                                    runtimeRequest.getEndpoint()
                            );
            codeAgentSessionService.checkActive(projectId);

            if (resolvedEndpoint != null) {

                System.out.println(
                        "===================================="
                );

                System.out.println(
                        "RUNTIME REQUEST ENDPOINT RESOLVED"
                );

                System.out.println(
                        "REQUESTED HTTP METHOD = "
                                + runtimeRequest.getHttpMethod()
                );

                System.out.println(
                        "HTTP METHOD = "
                                + resolvedEndpoint.getHttpMethod()
                );

                System.out.println(
                        "DISCOVERED PATH = "
                                + resolvedEndpoint.getPath()
                );

                System.out.println(
                        "SOURCE FILE = "
                                + resolvedEndpoint.getSourceFile()
                );

                System.out.println(
                        "CONTROLLER = "
                                + resolvedEndpoint.getControllerClass()
                );

                System.out.println(
                        "METHOD = "
                                + resolvedEndpoint.getMethodName()
                );

                System.out.println(
                        "PATH VARIABLES = "
                                + resolvedEndpoint.getPathVariables()
                );

                System.out.println(
                        "REQUEST PARAMETERS = "
                                + resolvedEndpoint.getRequestParameters()
                );

                System.out.println(
                        "REQUEST BODY TYPE = "
                                + resolvedEndpoint.getRequestBodyType()
                );

                System.out.println(
                        "REQUEST BODY FIELDS = "
                                + resolvedEndpoint.getRequestBodyFields()
                );

                System.out.println(
                        "===================================="
                );

            } else {

                System.out.println(
                        "RUNTIME REQUEST ENDPOINT COULD NOT BE RESOLVED"
                );
            }
        }

        System.out.println(
                "===================================="
        );

        System.out.println(
                "RUNTIME REQUEST DETECTION"
        );

        System.out.println(
                "REQUESTED = "
                        + runtimeRequest.isRequested()
        );

        System.out.println(
                "HTTP METHOD = "
                        + runtimeRequest.getHttpMethod()
        );

        System.out.println(
                "ENDPOINT = "
                        + runtimeRequest.getEndpoint()
        );

        System.out.println(
                "RESOURCE ID = "
                        + runtimeRequest.getResourceId()
        );

        System.out.println(
                "===================================="
        );

        // =====================================================
// READ-ONLY RUNTIME VERIFICATION
// =====================================================
// When auto-fix is disabled, runtime verification may
// execute tests, but it must NEVER enter the automatic
// diagnosis/fix/apply loop.
// =====================================================
        if (
                runtimeRequest.isRequested()
                        && (
                        directEditVerificationMode
                                || !autoFixRequested
                )
        ) {

            codeAgentProgressService.update(
                    projectId,
                    "VALIDATING",
                    "Auto-fix is disabled. Running runtime verification in read-only mode...",
                    0
            );

            System.out.println(
                    "===================================="
            );

            System.out.println(
                    "READ-ONLY RUNTIME VERIFICATION"
            );

            System.out.println(
                    "AUTO FIX = false"
            );

            System.out.println(
                    "NO SOURCE MODIFICATION ALLOWED"
            );

            System.out.println(
                    "===================================="
            );

            RuntimeEndpointVerificationService.VerificationResult
                    runtimeResult =
                    verifyRuntimeEndpoint(
                            projectPath,
                            runtimeRequest
                    );

            System.out.println(
                    "===================================="
            );

            System.out.println(
                    "READ-ONLY RUNTIME VERIFICATION RESULT"
            );

            if (runtimeResult != null) {
                System.out.println(
                        runtimeResult.getOutput()
                );
            } else {
                System.out.println(
                        "Runtime endpoint could not be resolved."
                );
            }

            System.out.println(
                    "===================================="
            );

            // =================================================
            // RUNTIME VERIFICATION PASSED
            // =================================================

            if (
                    runtimeResult != null
                            && runtimeResult.isSuccess()
            ) {

                boolean regressionPassed =
                        runRuntimeRegressionTests(
                                projectId,
                                projectPath,
                                0,
                                runtimeResult.getRegressionCase()
                        );

                if (!regressionPassed) {

                    codeAgentProgressService.update(
                            projectId,
                            "FAILED",
                            "Runtime verification passed, but the generated runtime regression test failed. Auto-fix is disabled; no source changes were attempted.",
                            0
                    );

                    return new MultiFixResult(
                            false,
                            0,
                            1,
                            fixedFiles,
                            activityLog,
                            "Runtime verification passed, but the generated runtime regression test failed. Auto-fix is disabled; no source changes were attempted."
                    );
                }

                ProjectBuildService.BuildResult
                        projectTestResult =
                        projectBuildService.testProject(
                                projectPath
                        );

                System.out.println(
                        "===================================="
                );

                System.out.println(
                        "READ-ONLY PROJECT TEST RESULT"
                );

                System.out.println(
                        "SUCCESS = "
                                + projectTestResult.isSuccess()
                );

                System.out.println(
                        "OUTPUT:"
                );

                System.out.println(
                        projectTestResult.getOutput()
                );

                System.out.println(
                        "===================================="
                );

                if (
                        !projectTestResult.isSuccess()
                ) {

                    codeAgentProgressService.update(
                            projectId,
                            "FAILED",
                            "Runtime verification passed, but project tests failed. Auto-fix is disabled; no source changes were attempted.",
                            0
                    );

                    return new MultiFixResult(
                            false,
                            0,
                            1,
                            fixedFiles,
                            activityLog,
                            "Runtime verification passed, but project tests failed. Auto-fix is disabled; no source changes were attempted.\n"
                                    + projectTestResult.getOutput()
                    );
                }

                codeAgentProgressService.update(
                        projectId,
                        "COMPLETED",
                        "Runtime verification and regression test passed. Auto-fix was disabled; no source changes were attempted.",
                        0
                );

                return new MultiFixResult(
                        true,
                        0,
                        0,
                        fixedFiles,
                        activityLog,
                        "Runtime "
                                + runtimeRequest.getHttpMethod()
                                + " endpoint verification and generated runtime regression test passed for "
                                + runtimeRequest.getEndpoint()
                                + ". Auto-fix was disabled; no source changes were attempted."
                );
            }

            // =================================================
            // RUNTIME VERIFICATION FAILED
            // =================================================

            String runtimeError =
                    runtimeResult == null
                            ? "Runtime endpoint could not be resolved."
                            : runtimeResult.getOutput();

            codeAgentProgressService.update(
                    projectId,
                    "FAILED",
                    "Runtime verification failed. Auto-fix is disabled; no source changes were attempted.",
                    0
            );

            return new MultiFixResult(
                    false,
                    0,
                    1,
                    fixedFiles,
                    activityLog,
                    "Runtime verification failed. Auto-fix is disabled; no source changes were attempted.\n"
                            + runtimeError
            );
        }

        // =====================================================
// READ-ONLY RUNTIME VERIFICATION
// =====================================================
// AUTO FIX = false hone par runtime verification sirf
// test/diagnosis karega. Source files ko modify nahi karega.
// =====================================================

        if (
                runtimeRequest.isRequested()
                        && (
                        directEditVerificationMode
                                || !autoFixRequested
                )
        ) {

            codeAgentProgressService.update(
                    projectId,
                    "VALIDATING",
                    "Auto-fix is disabled. Running runtime verification in read-only mode...",
                    0
            );

            System.out.println("====================================");
            System.out.println("READ-ONLY RUNTIME VERIFICATION");
            System.out.println("AUTO FIX = false");
            System.out.println("NO SOURCE MODIFICATION ALLOWED");
            System.out.println("====================================");

            RuntimeEndpointVerificationService.VerificationResult
                    runtimeResult =
                    verifyRuntimeEndpoint(
                            projectPath,
                            runtimeRequest
                    );

            System.out.println("====================================");
            System.out.println("READ-ONLY RUNTIME VERIFICATION RESULT");

            if (runtimeResult != null) {
                System.out.println(runtimeResult.getOutput());
            } else {
                System.out.println(
                        "Runtime endpoint could not be resolved."
                );
            }

            System.out.println("====================================");

            if (
                    runtimeResult != null
                            && runtimeResult.isSuccess()
            ) {

                boolean regressionPassed =
                        runRuntimeRegressionTests(
                                projectId,
                                projectPath,
                                0,
                                runtimeResult.getRegressionCase()
                        );

                if (!regressionPassed) {

                    codeAgentProgressService.update(
                            projectId,
                            "FAILED",
                            "Runtime verification passed, but the generated runtime regression test failed. Auto-fix is disabled; no source changes were attempted.",
                            0
                    );

                    return new MultiFixResult(
                            false,
                            0,
                            1,
                            fixedFiles,
                            activityLog,
                            "Runtime verification passed, but the generated runtime regression test failed. Auto-fix is disabled; no source changes were attempted."
                    );
                }

                ProjectBuildService.BuildResult
                        projectTestResult =
                        projectBuildService.testProject(
                                projectPath
                        );

                System.out.println("====================================");
                System.out.println("READ-ONLY PROJECT TEST RESULT");
                System.out.println(
                        "SUCCESS = "
                                + projectTestResult.isSuccess()
                );
                System.out.println("OUTPUT:");
                System.out.println(
                        projectTestResult.getOutput()
                );
                System.out.println("====================================");

                if (!projectTestResult.isSuccess()) {

                    codeAgentProgressService.update(
                            projectId,
                            "FAILED",
                            "Runtime verification passed, but project tests failed. Auto-fix is disabled; no source changes were attempted.",
                            0
                    );

                    return new MultiFixResult(
                            false,
                            0,
                            1,
                            fixedFiles,
                            activityLog,
                            "Runtime verification passed, but project tests failed. Auto-fix is disabled; no source changes were attempted.\n"
                                    + projectTestResult.getOutput()
                    );
                }

                codeAgentProgressService.update(
                        projectId,
                        "COMPLETED",
                        "Runtime verification and regression test passed. Auto-fix was disabled; no source changes were attempted.",
                        0
                );

                return new MultiFixResult(
                        true,
                        0,
                        0,
                        fixedFiles,
                        activityLog,
                        "Runtime "
                                + runtimeRequest.getHttpMethod()
                                + " endpoint verification and generated runtime regression test passed for "
                                + runtimeRequest.getEndpoint()
                                + ". Auto-fix was disabled; no source changes were attempted."
                );
            }

            String runtimeError =
                    runtimeResult == null
                            ? "Runtime endpoint could not be resolved."
                            : runtimeResult.getOutput();

            codeAgentProgressService.update(
                    projectId,
                    "FAILED",
                    "Runtime verification failed. Auto-fix is disabled; no source changes were attempted.",
                    0
            );

            return new MultiFixResult(
                    false,
                    0,
                    1,
                    fixedFiles,
                    activityLog,
                    "Runtime verification failed. Auto-fix is disabled; no source changes were attempted.\n"
                            + runtimeError
            );
        }

        // =====================================================
        // MULTI ROUND REPAIR
        // =====================================================

        for (
                int round = 1;
                round <= maxRounds;
                round++
        ) {

            codeAgentSessionService.checkActive(projectId);

            /*
             * Each round gets its own rollback scope.
             *
             * Changes from an earlier successful round must
             * NEVER be rolled back because a later round fails.
             */
            List<BatchFixApplyService.AppliedFile>
                    roundAppliedFiles =
                    new ArrayList<>();

            GitCheckpointService.Checkpoint
                    roundCheckpoint =
                    gitCheckpointService == null
                            ? GitCheckpointService.Checkpoint.unavailable(
                            "Git checkpoint service is unavailable."
                    )
                            : gitCheckpointService.createCheckpoint(
                            projectPath,
                            "AIForge pre-fix checkpoint - round "
                                    + round
                    );

            // =========================================================
            // PUBLISH GIT CHECKPOINT TO AGENT TIMELINE
            // =========================================================

            if (
                    roundCheckpoint != null
                            && roundCheckpoint.isCreated()
            ) {

                codeAgentProgressService.update(
                        projectId,
                        "DIAGNOSING",
                        "Git checkpoint created before round changes.",
                        round,
                        roundCheckpoint.getCheckpointId(),
                        roundCheckpoint.getCommitHash(),
                        List.of(),
                        "NOT_REQUIRED"
                );

                System.out.println(
                        "GIT CHECKPOINT PUBLISHED"
                                + " | id="
                                + roundCheckpoint.getCheckpointId()
                                + " | commit="
                                + roundCheckpoint.getCommitHash()
                );

            } else {

                String checkpointReason =
                        roundCheckpoint == null
                                ? "Checkpoint object is null."
                                : roundCheckpoint.getReason();

                codeAgentProgressService.update(
                        projectId,
                        "DIAGNOSING",
                        "Git checkpoint was not created: "
                                + checkpointReason,
                        round,
                        null,
                        null,
                        List.of(),
                        "NOT_AVAILABLE"
                );

                System.out.println(
                        "GIT CHECKPOINT NOT AVAILABLE = "
                                + checkpointReason
                );
            }

            if (
                    roundCheckpoint != null
                            && roundCheckpoint.isCreated()
            ) {

                System.out.println(
                        "GIT CHECKPOINT CREATED"
                );

                System.out.println(
                        "CHECKPOINT ID = "
                                + roundCheckpoint.getCheckpointId()
                );

                System.out.println(
                        "CHECKPOINT COMMIT = "
                                + roundCheckpoint.getCommitHash()
                );

            } else {

                System.out.println(
                        "GIT CHECKPOINT SKIPPED = "
                                + (
                                roundCheckpoint == null
                                        ? "Checkpoint object is null."
                                        : roundCheckpoint.getReason()
                        )
                );
            }

            List<String> roundNewFixedFiles =
                    new ArrayList<>();

            System.out.println(
                    "===================================="
            );

            System.out.println(
                    "MULTI ERROR FIX ROUND = "
                            + round
            );

            System.out.println(
                    "===================================="
            );

            codeAgentProgressService.update(
                    projectId,
                    "DIAGNOSING",
                    "Scanning project for errors...",
                    round
            );

            // =====================================================
            // STEP 1 - DIAGNOSE
            // =====================================================

            ProjectDiagnosticService.DiagnosticResult diagnostic =
                    projectDiagnosticService.diagnose(
                            projectPath
                    );

            codeAgentSessionService.checkActive(projectId);

            // =====================================================
            // BUILD IS ALREADY SUCCESSFUL
            // =====================================================

            if (diagnostic.isBuildSuccessful()) {

                // =====================================================
                // PROJECT DIAGNOSIS REQUEST
                // =====================================================

                if (
                        agentIntentService != null
                                && agentIntentService
                                .understand(userRequest)
                                .getIntent()
                                == AgentIntentService.AgentIntent.PROJECT_DIAGNOSIS
                                && !runtimeRequest.isRequested()
                ) {

                    codeAgentProgressService.update(
                            projectId,
                            "ANALYZING",
                            "Build passed. Performing project-wide diagnosis...",
                            round
                    );

                    activityLog.add(
                            "Round "
                                    + round
                                    + ": build passed. Project-wide diagnosis requested."
                    );

                    ProjectBuildService.BuildResult testResult =
                            projectBuildService.testProject(
                                    projectPath
                            );

                    System.out.println(
                            "===================================="
                    );

                    System.out.println(
                            "PROJECT DIAGNOSIS TEST RESULT"
                    );

                    System.out.println(
                            "SUCCESS = "
                                    + testResult.isSuccess()
                    );

                    System.out.println(
                            testResult.getOutput()
                    );

                    System.out.println(
                            "===================================="
                    );

                    if (!testResult.isSuccess()) {

                        activityLog.add(
                                "Project tests detected failures."
                        );

                        codeAgentProgressService.update(
                                projectId,
                                "COMPLETED",
                                "Project diagnosis completed. Test failures were detected.",
                                round
                        );

                        return new MultiFixResult(
                                true,
                                round,
                                0,
                                fixedFiles,
                                activityLog,
                                "Project diagnosis completed. Test failures were detected."
                        );
                    }

                    // =================================================
                    // AUTONOMOUS LOGIC DIAGNOSIS AFTER BUILD + TEST PASS
                    // =================================================

                    if (
                            autoFixRequested
                                    && !runtimeRequest.isRequested()
                    ) {

                        codeAgentProgressService.update(
                                projectId,
                                "ANALYZING",
                                "Build and tests passed. Performing autonomous project-wide diagnosis...",
                                round
                        );

                        System.out.println(
                                "===================================="
                        );

                        System.out.println(
                                "AUTONOMOUS PROJECT DIAGNOSIS AFTER BUILD + TEST"
                        );

                        System.out.println(
                                "===================================="
                        );

                        ProjectDiagnosisService.ProjectDiagnosisResult
                                diagnosisResult =
                                projectDiagnosisService.diagnose(
                                        projectPath
                                );

                        if (
                                diagnosisResult == null
                                        || !diagnosisResult.isSuccess()
                        ) {

                            System.out.println(
                                    "AUTONOMOUS PROJECT DIAGNOSIS FAILED"
                            );

                            codeAgentProgressService.update(
                                    projectId,
                                    "FAILED",
                                    "Autonomous project diagnosis failed after build/test success.",
                                    round
                            );

                            return new MultiFixResult(
                                    false,
                                    round,
                                    0,
                                    fixedFiles,
                                    activityLog,
                                    "Autonomous project diagnosis failed after build/test success."
                            );
                        }

                        System.out.println(
                                "===================================="
                        );

                        System.out.println(
                                "AUTONOMOUS PROJECT DIAGNOSIS RESULT"
                        );

                        System.out.println(
                                diagnosisResult.getOutput()
                        );

                        System.out.println(
                                "===================================="
                        );

                        VerifiedDiagnosisIssue verifiedIssue =
                                parseFirstVerifiedDiagnosisIssue(
                                        diagnosisResult.getOutput()
                                );

                        // -------------------------------------------------
                        // NO VERIFIED LOGIC ISSUE
                        // -------------------------------------------------

                        if (verifiedIssue == null) {

                            activityLog.add(
                                    "Project build and tests passed; no verified autonomous logic issue was found."
                            );

                            codeAgentProgressService.update(
                                    projectId,
                                    "COMPLETED",
                                    "Project build and tests passed; no verified autonomous logic issue was found.",
                                    round
                            );

                            return new MultiFixResult(
                                    true,
                                    round,
                                    0,
                                    fixedFiles,
                                    activityLog,
                                    "Project build and tests passed; no verified autonomous logic issue was found."
                            );
                        }

                        // -------------------------------------------------
                        // VERIFIED LOGIC ISSUE FOUND
                        // -------------------------------------------------

                        System.out.println(
                                "AUTONOMOUS VERIFIED ISSUE FILE = "
                                        + verifiedIssue.getFile()
                        );

                        System.out.println(
                                "AUTONOMOUS VERIFIED ISSUE PROBLEM = "
                                        + verifiedIssue.getProblem()
                        );

                        activityLog.add(
                                "Round "
                                        + round
                                        + ": verified autonomous logic issue detected in "
                                        + verifiedIssue.getFile()
                                        + "."
                        );

                        codeAgentProgressService.update(
                                projectId,
                                "FIXING",
                                "Verified project-wide logic issue found. Preparing autonomous fix...",
                                round
                        );

                        // -------------------------------------------------
                        // CREATE FIX BATCH
                        // -------------------------------------------------

                        BatchFixPlannerService.FixBatch
                                autonomousBatch =
                                batchFixPlannerService.createFixBatch(
                                        projectPath,
                                        verifiedIssue.getFile(),
                                        verifiedIssue.getProblem()
                                );

                        // -------------------------------------------------
                        // BUILD SAFE CONTEXT
                        // -------------------------------------------------

                        BatchFixContextService.BatchContext
                                autonomousContext =
                                batchFixContextService.buildContext(
                                        projectPath,
                                        autonomousBatch
                                );

                        // -------------------------------------------------
                        // BUILD VERIFIED DIAGNOSIS CONTEXT
                        // -------------------------------------------------

                        String verifiedDiagnosisContext =
                                buildVerifiedDiagnosisContext(
                                        verifiedIssue
                                );

                        // -------------------------------------------------
                        // AI FIX PROPOSAL
                        // -------------------------------------------------

                        BatchFixExecutorService.BatchFixProposal
                                autonomousProposal =
                                batchFixExecutorService.createProposal(
                                        autonomousContext,
                                        verifiedDiagnosisContext
                                );

                        if (
                                autonomousProposal == null
                                        || autonomousProposal.getEdits() == null
                                        || autonomousProposal.getEdits().isEmpty()
                        ) {

                            codeAgentProgressService.update(
                                    projectId,
                                    "FAILED",
                                    "Autonomous diagnosis found a verified issue, but the AI produced no safe fix.",
                                    round
                            );

                            return new MultiFixResult(
                                    false,
                                    round,
                                    0,
                                    fixedFiles,
                                    activityLog,
                                    "Autonomous diagnosis found a verified issue, but the AI produced no safe fix."
                            );
                        }

                        // -------------------------------------------------
                        // APPLY + VALIDATE + ROLLBACK
                        // -------------------------------------------------

                        BatchFixApplyService.BatchApplyResult
                                autonomousApplyResult =
                                applyProposalInternal(
                                        user,
                                        projectId,
                                        projectPath,
                                        autonomousProposal
                                );

                        if (
                                autonomousApplyResult == null
                                        || !autonomousApplyResult.isSuccess()
                        ) {

                            codeAgentProgressService.update(
                                    projectId,
                                    "FAILED",
                                    "Autonomous fix was not successfully applied and validated.",
                                    round
                            );

                            return new MultiFixResult(
                                    false,
                                    round,
                                    0,
                                    fixedFiles,
                                    activityLog,
                                    "Autonomous fix was not successfully applied and validated."
                            );
                        }

                        // -------------------------------------------------
// RECORD APPLIED FILES FOR CURRENT ROUND
// -------------------------------------------------
                        recordAppliedFiles(
                                autonomousApplyResult,
                                roundAppliedFiles,
                                fixedFiles,
                                roundNewFixedFiles
                        );

                        publishRoundChangedFiles(
                                projectId,
                                round,
                                roundCheckpoint,
                                roundAppliedFiles
                        );

                        activityLog.add(
                                "Round "
                                        + round
                                        + ": autonomous verified logic fix applied successfully."
                        );

                        codeAgentProgressService.update(
                                projectId,
                                "VALIDATING",
                                "Autonomous logic fix applied. Re-validating project in the next round...",
                                round
                        );

// -------------------------------------------------
// IMPORTANT:
// DO NOT COMPLETE HERE.
// Go to next autonomous round so project is
// diagnosed again after the change.
// -------------------------------------------------
                        continue;

                    }

                    codeAgentProgressService.update(
                            projectId,
                            "COMPLETED",
                            "Project build and tests passed. No build/test issues were detected.",
                            round
                    );

                    return new MultiFixResult(
                            true,
                            round,
                            0,
                            fixedFiles,
                            activityLog,
                            "Project build and tests passed. No build/test issues were detected."
                    );

                }

// =================================================
// RUNTIME VERIFICATION
// =================================================
                if (runtimeRequest.isRequested()) {

                    codeAgentProgressService.update(
                            projectId,
                            "VALIDATING",
                            "Build passed. Verifying runtime "
                                    + runtimeRequest.getHttpMethod()
                                    + " endpoint...",
                            round
                    );

                    RuntimeEndpointVerificationService.VerificationResult runtimeResult =
                            verifyRuntimeEndpoint(
                                    projectPath,
                                    runtimeRequest
                            );

                    System.out.println(
                            "===================================="
                    );

                    System.out.println(
                            "RUNTIME VERIFICATION RESULT"
                    );

                    if (runtimeResult != null) {
                        System.out.println(
                                runtimeResult.getOutput()
                        );
                    } else {
                        System.out.println(
                                "Runtime endpoint could not be resolved."
                        );
                    }

                    System.out.println(
                            "===================================="
                    );

                    // =============================================
                    // RUNTIME PASSED
                    // =============================================
                    if (
                            runtimeResult != null
                                    && runtimeResult.isSuccess()
                    ) {

                        /*
                         * Runtime verification passed.
                         *
                         * Now run the generated runtime regression test
                         * before declaring the project successful.
                         */

                        boolean regressionPassed =
                                runRuntimeRegressionTests(
                                        projectId,
                                        projectPath,
                                        round,
                                        runtimeResult.getRegressionCase()
                                );

                        // =============================================
                        // REGRESSION TEST FAILED
                        // =============================================
                        if (!regressionPassed) {

                            activityLog.add(
                                    "Round "
                                            + round
                                            + ": runtime verification passed, "
                                            + "but generated runtime regression test failed. "
                                            + "Rolling back current round changes."
                            );

                            codeAgentProgressService.update(
                                    projectId,
                                    "ROLLING_BACK",
                                    "Runtime regression test failed. Rolling back current round changes...",
                                    round
                            );

                            boolean rollbackComplete =
                                    rollbackRoundChanges(
                                            user,
                                            projectId,
                                            projectPath,
                                            roundAppliedFiles,
                                            fixedFiles,
                                            roundNewFixedFiles,
                                            roundCheckpoint
                                    );

                            String rollbackMessage =
                                    publishRollbackProgress(
                                            projectId,
                                            round,
                                            roundCheckpoint,
                                            roundAppliedFiles,
                                            rollbackComplete,
                                            "Runtime verification passed, but generated runtime regression test failed. Current round changes were rolled back.",
                                            "Runtime verification passed, but generated runtime regression test failed. Rollback was incomplete; project may contain partial current-round changes."
                                    );

                            return new MultiFixResult(
                                    false,
                                    round,
                                    1,
                                    fixedFiles,
                                    activityLog,
                                    rollbackMessage
                            );
                        }

                        // =============================================
                        // RUNTIME + REGRESSION TEST PASSED
                        // =============================================

                        activityLog.add(
                                "Round "
                                        + round
                                        + ": runtime "
                                        + runtimeRequest.getHttpMethod()
                                        + " endpoint verification passed for "
                                        + runtimeRequest.getEndpoint()
                        );

                        ProjectBuildService.BuildResult projectTestResult =
                                projectBuildService.testProject(
                                        projectPath
                                );

                        System.out.println(
                                "===================================="
                        );

                        System.out.println(
                                "PROJECT TEST RESULT AFTER RUNTIME REGRESSION"
                        );

                        System.out.println(
                                "SUCCESS = "
                                        + projectTestResult.isSuccess()
                        );

                        System.out.println(
                                "OUTPUT:"
                        );

                        System.out.println(
                                projectTestResult.getOutput()
                        );

                        System.out.println(
                                "===================================="
                        );

                        if (!projectTestResult.isSuccess()) {

                            activityLog.add(
                                    "Round "
                                            + round
                                            + ": runtime verification and regression test passed, "
                                            + "but project tests failed. Rolling back current round changes."
                            );

                            codeAgentProgressService.update(
                                    projectId,
                                    "ROLLING_BACK",
                                    "Project tests failed after runtime verification. Rolling back current round changes...",
                                    round
                            );

                            boolean rollbackComplete =
                                    rollbackRoundChanges(
                                            user,
                                            projectId,
                                            projectPath,
                                            roundAppliedFiles,
                                            fixedFiles,
                                            roundNewFixedFiles,
                                            roundCheckpoint
                                    );

                            String rollbackMessage =
                                    publishRollbackProgress(
                                            projectId,
                                            round,
                                            roundCheckpoint,
                                            roundAppliedFiles,
                                            rollbackComplete,
                                            "Runtime verification and generated regression test passed, but project tests failed. Current round changes were rolled back.",
                                            "Runtime verification and generated regression test passed, but project tests failed. Rollback was incomplete; project may contain partial current-round changes."
                                    );

                            return new MultiFixResult(
                                    false,
                                    round,
                                    1,
                                    fixedFiles,
                                    activityLog,
                                    rollbackMessage
                                            + "\n"
                                            + projectTestResult.getOutput()
                            );
                        }

                        codeAgentProgressService.update(
                                projectId,
                                "COMPLETED",
                                "Project build, runtime "
                                        + runtimeRequest.getHttpMethod()
                                        + " verification and generated runtime regression test passed.",
                                round
                        );

                        return new MultiFixResult(
                                true,
                                round,
                                0,
                                fixedFiles,
                                activityLog,
                                "Project build, runtime "
                                        + runtimeRequest.getHttpMethod()
                                        + " verification and generated runtime regression test passed for "
                                        + runtimeRequest.getEndpoint()
                        );
                    }

                    // =============================================
                    // RUNTIME ENDPOINT COULD NOT BE RESOLVED
                    // =============================================
                    if (runtimeResult == null) {

                        activityLog.add(
                                "Round "
                                        + round
                                        + ": runtime endpoint could not be resolved for "
                                        + runtimeRequest.getHttpMethod()
                                        + " "
                                        + runtimeRequest.getEndpoint()
                        );

                        codeAgentProgressService.update(
                                projectId,
                                "FAILED",
                                "Requested runtime endpoint could not be resolved safely.",
                                round
                        );

                        return new MultiFixResult(
                                false,
                                round,
                                1,
                                fixedFiles,
                                activityLog,
                                "Requested runtime endpoint could not be resolved safely: "
                                        + runtimeRequest.getHttpMethod()
                                        + " "
                                        + runtimeRequest.getEndpoint()
                        );
                    }

                    // =============================================
                    // RUNTIME FAILED
                    // =============================================

                    activityLog.add(
                            "Round "
                                    + round
                                    + ": runtime "
                                    + runtimeRequest.getHttpMethod()
                                    + " endpoint verification failed for "
                                    + runtimeRequest.getEndpoint()
                    );

                    codeAgentProgressService.update(
                            projectId,
                            "ANALYZING",
                            "Runtime behavior is incorrect. Analyzing root cause...",
                            round
                    );

                    String runtimeError =
                            runtimeResult.getOutput();

                    String runtimeErrorFile =
                            resolveRuntimeErrorFile(
                                    projectPath,
                                    runtimeRequest
                            );

                    if (
                            runtimeErrorFile == null
                                    || runtimeErrorFile.isBlank()
                    ) {

                        codeAgentProgressService.update(
                                projectId,
                                "FAILED",
                                "Runtime endpoint source file could not be safely resolved.",
                                round
                        );

                        return new MultiFixResult(
                                false,
                                round,
                                1,
                                fixedFiles,
                                activityLog,
                                "Runtime endpoint source file could not be safely resolved."
                        );
                    }

                    System.out.println(
                            "RUNTIME ERROR TARGET = "
                                    + runtimeErrorFile
                    );

                    BatchFixPlannerService.FixBatch runtimeBatch =
                            batchFixPlannerService.createFixBatch(
                                    projectPath,
                                    runtimeErrorFile,
                                    runtimeError
                            );

                    BatchFixContextService.BatchContext runtimeContext =
                            batchFixContextService.buildContext(
                                    projectPath,
                                    runtimeBatch
                            );

                    codeAgentProgressService.update(
                            projectId,
                            "FIXING",
                            "AI is fixing runtime behavior for "
                                    + runtimeRequest.getHttpMethod()
                                    + " "
                                    + runtimeRequest.getEndpoint()
                                    + "...",
                            round
                    );

                    BatchFixExecutorService.BatchFixProposal runtimeProposal = createRuntimeFixProposalWithRetry(
                            projectId,
                            runtimeContext
                    );

                    BatchFixApplyService.BatchApplyResult runtimeApplyResult =
                            applyProposalInternal(
                                    user,
                                    projectId,
                                    projectPath,
                                    runtimeProposal,
                                    false
                            );

                    activityLog.add(
                            "Round "
                                    + round
                                    + ": runtime fix -> "
                                    + runtimeApplyResult.getMessage()
                    );

                    // =============================================
                    // RUNTIME FIX APPLIED
                    // =============================================
                    if (
                            runtimeApplyResult.isSuccess()
                                    && runtimeApplyResult.isChangesAttempted()
                    ) {

                        recordAppliedFiles(
                                runtimeApplyResult,
                                roundAppliedFiles,
                                fixedFiles,
                                roundNewFixedFiles
                        );

                        publishRoundChangedFiles(
                                projectId,
                                round,
                                roundCheckpoint,
                                roundAppliedFiles
                        );

                        continue;
                    }

                    // =============================================
                    // RUNTIME FIX FAILED
                    // =============================================
                    codeAgentProgressService.update(
                            projectId,
                            "FAILED",
                            "Runtime behavior is incorrect and no safe automatic fix was applied.",
                            round
                    );

                    return new MultiFixResult(
                            false,
                            round,
                            1,
                            fixedFiles,
                            activityLog,
                            "Runtime verification failed and no safe automatic fix was applied.\n"
                                    + runtimeError
                    );
                }

// =================================================
// AUTONOMOUS VERIFIED LOGIC FIX
// =================================================

                if (
                        autoFixRequested
                                && !runtimeRequest.isRequested()
                ) {

                    codeAgentProgressService.update(
                            projectId,
                            "ANALYZING",
                            "Build passed. Verifying project logic before completing the fix...",
                            round
                    );

                    activityLog.add(
                            "Round "
                                    + round
                                    + ": build passed. Running verified project diagnosis before completion."
                    );

                    ProjectDiagnosisService.ProjectDiagnosisResult projectDiagnosis =
                            projectDiagnosisService.diagnose(
                                    projectPath
                            );

                    if (!projectDiagnosis.isSuccess()) {

                        codeAgentProgressService.update(
                                projectId,
                                "FAILED",
                                "Project diagnosis could not be completed safely.",
                                round
                        );

                        return new MultiFixResult(
                                false,
                                round,
                                1,
                                fixedFiles,
                                activityLog,
                                "Project diagnosis could not be completed safely.\n"
                                        + projectDiagnosis.getOutput()
                        );
                    }

                    System.out.println(
                            "===================================="
                    );

                    System.out.println(
                            "AUTONOMOUS LOGIC DIAGNOSIS"
                    );

                    System.out.println(
                            projectDiagnosis.getOutput()
                    );

                    System.out.println(
                            "===================================="
                    );

                    VerifiedDiagnosisIssue verifiedIssue =
                            parseFirstVerifiedDiagnosisIssue(
                                    projectDiagnosis.getOutput()
                            );

                    // =================================================
                    // NO VERIFIED LOGIC ISSUE
                    // =================================================

                    if (verifiedIssue == null) {

                        activityLog.add(
                                "Round "
                                        + round
                                        + ": no additional verified logic issue was found."
                        );

                        codeAgentProgressService.update(
                                projectId,
                                "COMPLETED",
                                "Build passed and no additional verified logic issues were found.",
                                round
                        );

                        return new MultiFixResult(
                                true,
                                round,
                                0,
                                fixedFiles,
                                activityLog,
                                "Project build passed and no additional verified logic issues were found."
                        );
                    }

                    // =================================================
                    // VERIFIED ISSUE FOUND
                    // =================================================

                    System.out.println(
                            "===================================="
                    );

                    System.out.println(
                            "VERIFIED LOGIC ISSUE SELECTED FOR FIX"
                    );

                    System.out.println(
                            "FILE = "
                                    + verifiedIssue.file
                    );

                    System.out.println(
                            "PROBLEM = "
                                    + verifiedIssue.problem
                    );

                    System.out.println(
                            "IMPACT = "
                                    + verifiedIssue.impact
                    );

                    System.out.println(
                            "EVIDENCE = "
                                    + verifiedIssue.evidence
                    );

                    System.out.println(
                            "===================================="
                    );

                    String verifiedIssueContext =
                            buildVerifiedDiagnosisContext(
                                    verifiedIssue
                            );

                    // =================================================
                    // CREATE FIX BATCH FROM VERIFIED DIAGNOSIS
                    // =================================================

                    BatchFixPlannerService.FixBatch diagnosisBatch =
                            batchFixPlannerService.createFixBatch(
                                    projectPath,
                                    verifiedIssue.file,
                                    verifiedIssueContext
                            );

                    // =================================================
                    // BUILD SAFE CONTEXT
                    // =================================================

                    BatchFixContextService.BatchContext diagnosisContext =
                            batchFixContextService.buildContext(
                                    projectPath,
                                    diagnosisBatch
                            );

                    codeAgentProgressService.update(
                            projectId,
                            "FIXING",
                            "AI is fixing verified logic issue in "
                                    + verifiedIssue.file
                                    + "...",
                            round
                    );

                    BatchFixExecutorService.BatchFixProposal diagnosisProposal;

                    try {

                        diagnosisProposal =
                                batchFixExecutorService.createProposal(
                                        diagnosisContext,
                                        verifiedIssueContext
                                );

                    } catch (Exception diagnosisAiError) {

                        String errorMessage =
                                diagnosisAiError.getMessage() != null
                                        ? diagnosisAiError.getMessage()
                                        : "Unknown logic fix generation error.";

                        System.out.println(
                                "VERIFIED LOGIC FIX AI FAILED = "
                                        + errorMessage
                        );

                        activityLog.add(
                                "Round "
                                        + round
                                        + ": verified logic fix generation failed for "
                                        + verifiedIssue.file
                                        + "."
                        );

                        codeAgentProgressService.update(
                                projectId,
                                "ROLLING_BACK",
                                "Verified logic fix could not be generated. Rolling back current round changes...",
                                round
                        );

                        boolean rollbackComplete =
                                rollbackRoundChanges(
                                        user,
                                        projectId,
                                        projectPath,
                                        roundAppliedFiles,
                                        fixedFiles,
                                        roundNewFixedFiles,
                                        roundCheckpoint
                                );

                        String rollbackMessage =
                                publishRollbackProgress(
                                        projectId,
                                        round,
                                        roundCheckpoint,
                                        roundAppliedFiles,
                                        rollbackComplete,
                                        "Verified logic fix could not be generated. Current round changes were rolled back.",
                                        "Verified logic fix could not be generated. Rollback was incomplete; project may contain partial current-round changes."
                                );

                        return new MultiFixResult(
                                false,
                                round,
                                1,
                                fixedFiles,
                                activityLog,
                                rollbackMessage
                                        + "\n"
                                        + errorMessage
                        );
                    }

                    // =================================================
                    // APPLY VERIFIED LOGIC FIX
                    // =================================================

                    BatchFixApplyService.BatchApplyResult diagnosisApplyResult =
                            applyProposalInternal(
                                    user,
                                    projectId,
                                    projectPath,
                                    diagnosisProposal,
                                    false
                            );

                    activityLog.add(
                            "Round "
                                    + round
                                    + ": verified logic fix for "
                                    + verifiedIssue.file
                                    + " -> "
                                    + diagnosisApplyResult.getMessage()
                    );

                    if (
                            diagnosisApplyResult.isSuccess()
                                    && diagnosisApplyResult.isChangesAttempted()
                    ) {

                        recordAppliedFiles(
                                diagnosisApplyResult,
                                roundAppliedFiles,
                                fixedFiles,
                                roundNewFixedFiles
                        );

                        publishRoundChangedFiles(
                                projectId,
                                round,
                                roundCheckpoint,
                                roundAppliedFiles
                        );

                        activityLog.add(
                                "Round "
                                        + round
                                        + ": verified logic fix applied. Re-diagnosing in next round."
                        );

                        codeAgentProgressService.update(
                                projectId,
                                "VALIDATING",
                                "Verified logic fix applied. Re-validating the project...",
                                round
                        );

                        continue;
                    }

                    // =================================================
                    // NO SAFE CHANGE
                    // =================================================

                    codeAgentProgressService.update(
                            projectId,
                            "ROLLING_BACK",
                            "Verified logic issue was found, but no safe automatic change was applied. Restoring previous round state...",
                            round
                    );

                    boolean rollbackComplete =
                            rollbackRoundChanges(
                                    user,
                                    projectId,
                                    projectPath,
                                    roundAppliedFiles,
                                    fixedFiles,
                                    roundNewFixedFiles,
                                    roundCheckpoint
                            );

                    String rollbackMessage =
                            publishRollbackProgress(
                                    projectId,
                                    round,
                                    roundCheckpoint,
                                    roundAppliedFiles,
                                    rollbackComplete,
                                    "Verified logic issue was found, but no safe automatic change was applied. Current round changes were rolled back.",
                                    "Verified logic issue was found, but no safe automatic change was applied. Rollback was incomplete; project may contain partial current-round changes."
                            );

                    return new MultiFixResult(
                            false,
                            round,
                            1,
                            fixedFiles,
                            activityLog,
                            rollbackMessage
                    );
                }

// =================================================
// NORMAL COMPILE-ONLY REQUEST
// =================================================

                activityLog.add(
                        "Round "
                                + round
                                + ": project validation passed."
                );

                codeAgentProgressService.update(
                        projectId,
                        "COMPLETED",
                        "Project validation passed. No remaining errors.",
                        round
                );

                return new MultiFixResult(
                        true,
                        round,
                        0,
                        fixedFiles,
                        activityLog,
                        "All detected build/syntax errors were fixed."
                );

            }

            int errorsBefore =
                    diagnostic.getTotalErrors();

            codeAgentProgressService.update(
                    projectId,
                    "ANALYZING",
                    "Detected "
                            + errorsBefore
                            + " error(s). Analyzing root causes...",
                    round
            );

            activityLog.add(
                    "Round "
                            + round
                            + ": detected "
                            + errorsBefore
                            + " error(s)."
            );

// =====================================================
// BUILD FAILED BUT NO SOURCE FILE FOUND
// =====================================================

            if (
                    diagnostic.getErrorsByFile()
                            .isEmpty()
            ) {

                activityLog.add(
                        "Diagnostic output could not be mapped to a source file."
                );

                codeAgentProgressService.update(
                        projectId,
                        "FAILED",
                        "Build failed, but no safe source file could be identified.",
                        round
                );

                return new MultiFixResult(
                        false,
                        round,
                        errorsBefore,
                        fixedFiles,
                        activityLog,
                        "Build failed, but no safe source file could be identified."
                );
            }

// =====================================================
// STEP 2 - PROCESS ERROR FILE GROUPS
// =====================================================

            boolean anyBatchApplied =
                    false;

            for (
                    Map.Entry<
                            String,
                            List<BuildErrorParserService.BuildError>
                            > errorGroup :
                    diagnostic.getErrorsByFile().entrySet()
            ) {

                codeAgentSessionService.checkActive(projectId);

                String errorFile = errorGroup.getKey();

                // ================================================
                // RESOLVE ACTUAL PROJECT FILE
                // ================================================

                List<String> relatedFiles =
                        errorDependencyService.findRelatedFiles(
                                projectPath,
                                errorFile
                        );

                String actualErrorFile =
                        resolveActualFile(
                                errorFile,
                                relatedFiles
                        );

                if (actualErrorFile == null) {

                    activityLog.add(
                            "Round "
                                    + round
                                    + ": could not resolve "
                                    + errorFile
                    );

                    System.out.println(
                            "BATCH FILE RESOLUTION FAILED = "
                                    + errorFile
                    );

                    continue;
                }

                System.out.println(
                        "BATCH ACTUAL ERROR FILE = "
                                + actualErrorFile
                );

                List<BuildErrorParserService.BuildError> fileErrors =
                        errorGroup.getValue();

                System.out.println(
                        "BATCH ERROR FILE = "
                                + errorFile
                );

                // ================================================
                // BUILD ERROR MESSAGE
                // ================================================

                String errorContext =
                        buildErrorContext(
                                fileErrors
                        );

                // ================================================
                // CREATE BATCH PLAN
                // ================================================

                BatchFixPlannerService.FixBatch batch =
                        batchFixPlannerService.createFixBatch(
                                projectPath,
                                actualErrorFile,
                                errorContext
                        );

                // ================================================
                // BUILD SOURCE CONTEXT
                // ================================================

                BatchFixContextService.BatchContext context =
                        batchFixContextService.buildContext(
                                projectPath,
                                batch
                        );

                codeAgentSessionService.checkActive(projectId);

                // ================================================
                // AI MULTI-FILE PROPOSAL
                // ================================================

                codeAgentProgressService.update(
                        projectId,
                        "FIXING",
                        "AI is fixing "
                                + actualErrorFile
                                + "...",
                        round
                );

                BatchFixExecutorService.BatchFixProposal proposal;

                try {

                    proposal =
                            batchFixExecutorService.createProposal(
                                    context
                            );
                    codeAgentSessionService.checkActive(projectId);

                } catch (Exception aiError) {

                    String errorMessage =
                            aiError.getMessage() != null
                                    ? aiError.getMessage()
                                    : "Unknown AI fix generation error.";

                    System.out.println(
                            "AI FIX GENERATION FAILED = "
                                    + errorMessage
                    );

                    // ============================================
                    // SECURITY REJECTION
                    // ============================================

                    if (
                            errorMessage.contains(
                                    "AI attempted to edit unauthorized file"
                            )
                    ) {

                        activityLog.add(
                                "Round "
                                        + round
                                        + ": blocked unsafe AI edit while fixing "
                                        + actualErrorFile
                                        + "."
                        );

                        codeAgentProgressService.update(
                                projectId,
                                "FAILED",
                                "Unsafe AI edit was blocked. No unauthorized file was modified.",
                                round
                        );

                        return new MultiFixResult(
                                false,
                                round,
                                errorsBefore,
                                fixedFiles,
                                activityLog,
                                "Unsafe AI edit was blocked. No unauthorized file was modified."
                        );
                    }

                    // ============================================
                    // NORMAL AI/PROVIDER FAILURE
                    // ============================================

                    activityLog.add(
                            "Round "
                                    + round
                                    + ": AI provider failed while fixing "
                                    + actualErrorFile
                                    + "."
                    );

                    codeAgentProgressService.update(
                            projectId,
                            "ROLLING_BACK",
                            "AI providers failed while fixing the project. Restoring current round state...",
                            round
                    );

                    boolean rollbackComplete =
                            rollbackRoundChanges(
                                    user,
                                    projectId,
                                    projectPath,
                                    roundAppliedFiles,
                                    fixedFiles,
                                    roundNewFixedFiles,
                                    roundCheckpoint
                            );

                    String rollbackMessage =
                            publishRollbackProgress(
                                    projectId,
                                    round,
                                    roundCheckpoint,
                                    roundAppliedFiles,
                                    rollbackComplete,
                                    "AI providers failed while fixing the project. Current round changes were rolled back.",
                                    "AI providers failed while fixing the project. Rollback was incomplete; project may contain partial current-round changes."
                            );

                    return new MultiFixResult(
                            false,
                            round,
                            errorsBefore,
                            fixedFiles,
                            activityLog,
                            rollbackMessage
                                    + "\n"
                                    + errorMessage
                    );
                }

                codeAgentSessionService.checkActive(projectId);

                // ================================================
                // APPLY ATOMIC FIX
                // ================================================

                BatchFixApplyService.BatchApplyResult result =
                        applyProposalInternal(
                                user,
                                projectId,
                                projectPath,
                                proposal,
                                false
                        );

                if (!codeAgentSessionService.isActive(projectId)) {

                    codeAgentProgressService.update(
                            projectId,
                            "ROLLING_BACK",
                            "Code Agent was cancelled after applying the current-round changes. Rolling back...",
                            round
                    );

                    boolean rollbackComplete =
                            rollbackRoundChanges(
                                    user,
                                    projectId,
                                    projectPath,
                                    roundAppliedFiles,
                                    fixedFiles,
                                    roundNewFixedFiles,
                                    roundCheckpoint
                            );

                    String message =
                            rollbackComplete
                                    ? "Code Agent cancelled. Current-round changes were rolled back."
                                    : "Code Agent cancelled, but current-round rollback was incomplete.";

                    codeAgentProgressService.update(
                            projectId,
                            "CANCELLED",
                            message,
                            round,
                            roundCheckpoint != null && roundCheckpoint.isCreated()
                                    ? roundCheckpoint.getCheckpointId()
                                    : null,
                            roundCheckpoint != null && roundCheckpoint.isCreated()
                                    ? roundCheckpoint.getCommitHash()
                                    : null,
                            roundAppliedFiles == null
                                    ? List.of()
                                    : roundAppliedFiles.stream()
                                    .map(
                                            BatchFixApplyService.AppliedFile::getFilePath
                                    )
                                    .filter(
                                            filePath ->
                                                    filePath != null &&
                                                            !filePath.isBlank()
                                    )
                                    .distinct()
                                    .toList(),
                            rollbackComplete
                                    ? "COMPLETED"
                                    : "INCOMPLETE"
                    );

                    throw new CodeAgentSessionService.CodeAgentCancelledException(
                            message
                    );
                }

                activityLog.add(
                        "Round "
                                + round
                                + ": "
                                + actualErrorFile
                                + " -> "
                                + result.getMessage()
                );

                if (
                        result.isSuccess()
                                && result.isChangesAttempted()
                ) {

                    anyBatchApplied =
                            true;

                    recordAppliedFiles(
                            result,
                            roundAppliedFiles,
                            fixedFiles,
                            roundNewFixedFiles
                    );
                }
            }

// =====================================================
// PUBLISH ROUND CHANGED FILES
// =====================================================

            publishRoundChangedFiles(
                    projectId,
                    round,
                    roundCheckpoint,
                    roundAppliedFiles
            );

// =====================================================
// CHECK IF ANY FIX WAS APPLIED
// =====================================================

            if (!anyBatchApplied) {

                activityLog.add(
                        "Round "
                                + round
                                + ": no safe batch changes were applied."
                );

                codeAgentProgressService.update(
                        projectId,
                        "FAILED",
                        "Errors were detected, but no safe automatic changes could be applied.",
                        round
                );

                return new MultiFixResult(
                        false,
                        round,
                        errorsBefore,
                        fixedFiles,
                        activityLog,
                        "Errors were detected, but no safe automatic changes could be applied."
                );
            }

// =====================================================
// STEP 3 - FINAL PROJECT VALIDATION
// =====================================================

            codeAgentProgressService.update(
                    projectId,
                    "VALIDATING",
                    "Validating all project changes...",
                    round
            );

            ProjectBuildService.BuildResult roundBuild =
                    projectBuildService.buildProject(
                            projectPath
                    );

            System.out.println(
                    "===================================="
            );

            System.out.println(
                    "ROUND VALIDATION RESULT"
            );

            System.out.println(
                    "ROUND = "
                            + round
            );

            System.out.println(
                    "SUCCESS = "
                            + roundBuild.isSuccess()
            );

            System.out.println(
                    "RAW VALIDATION BUILD OUTPUT:"
            );

            System.out.println(
                    roundBuild.getOutput()
            );

            System.out.println(
                    "===================================="
            );

// =====================================================
// VALIDATION PASSED
// =====================================================

            if (roundBuild.isSuccess()) {

                System.out.println(
                        "ROUND VALIDATION SUCCESS = "
                                + round
                );

                // =================================================
                // RUNTIME VERIFICATION AFTER FIX
                // =================================================

                if (runtimeRequest.isRequested()) {

                    codeAgentProgressService.update(
                            projectId,
                            "VALIDATING",
                            "Build passed. Verifying runtime "
                                    + runtimeRequest.getHttpMethod()
                                    + " endpoint...",
                            round
                    );


                    RuntimeEndpointVerificationService.VerificationResult runtimeResult =
                            verifyRuntimeEndpoint(
                                    projectPath,
                                    runtimeRequest
                            );

                    System.out.println(
                            "===================================="
                    );

                    System.out.println(
                            "RUNTIME VERIFICATION RESULT"
                    );

                    if (runtimeResult != null) {

                        System.out.println(
                                runtimeResult.getOutput()
                        );

                    } else {

                        System.out.println(
                                "Runtime endpoint could not be resolved."
                        );
                    }

                    System.out.println(
                            "===================================="
                    );

                    // =============================================
                    // RUNTIME PASSED AFTER FIX
                    // =============================================

                    if (
                            runtimeResult != null
                                    && runtimeResult.isSuccess()
                    ) {

                        // =====================================================
                        // REGRESSION TEST VALIDATION
                        // =====================================================

                        boolean regressionPassed =
                                runRuntimeRegressionTests(
                                        projectId,
                                        projectPath,
                                        round,
                                        runtimeResult.getRegressionCase()
                                );

                        // =============================================
                        // REGRESSION TEST FAILED
                        // =============================================

                        if (!regressionPassed) {

                            activityLog.add(
                                    "Round "
                                            + round
                                            + ": runtime verification passed, "
                                            + "but generated runtime regression test failed. "
                                            + "Rolling back current round changes."
                            );

                            codeAgentProgressService.update(
                                    projectId,
                                    "ROLLING_BACK",
                                    "Runtime regression test failed. Rolling back current round changes...",
                                    round
                            );

                            boolean rollbackComplete =
                                    rollbackRoundChanges(
                                            user,
                                            projectId,
                                            projectPath,
                                            roundAppliedFiles,
                                            fixedFiles,
                                            roundNewFixedFiles,
                                            roundCheckpoint
                                    );

                            String rollbackMessage =
                                    publishRollbackProgress(
                                            projectId,
                                            round,
                                            roundCheckpoint,
                                            roundAppliedFiles,
                                            rollbackComplete,
                                            "Runtime verification passed, but generated runtime regression test failed. Current round changes were rolled back.",
                                            "Runtime verification passed, but generated runtime regression test failed. Rollback was incomplete; project may contain partial current-round changes."
                                    );

                            return new MultiFixResult(
                                    false,
                                    round,
                                    1,
                                    fixedFiles,
                                    activityLog,
                                    rollbackMessage
                            );
                        }

                        // =============================================
                        // RUNTIME + REGRESSION PASSED
                        // =============================================

                        activityLog.add(
                                "Round "
                                        + round
                                        + ": runtime "
                                        + runtimeRequest.getHttpMethod()
                                        + " endpoint verification passed for "
                                        + runtimeRequest.getEndpoint()
                        );

                        codeAgentProgressService.update(
                                projectId,
                                "COMPLETED",
                                "Project build, runtime "
                                        + runtimeRequest.getHttpMethod()
                                        + " verification and generated runtime regression test passed.",
                                round
                        );

                        return new MultiFixResult(
                                true,
                                round,
                                0,
                                fixedFiles,
                                activityLog,
                                "Project build, runtime "
                                        + runtimeRequest.getHttpMethod()
                                        + " verification and generated runtime regression test passed for "
                                        + runtimeRequest.getEndpoint()
                        );
                    }

                    // =============================================
                    // RUNTIME ENDPOINT RESOLUTION FAILED
                    // =============================================

                    if (runtimeResult == null) {

                        activityLog.add(
                                "Round "
                                        + round
                                        + ": runtime endpoint could not be resolved for "
                                        + runtimeRequest.getHttpMethod()
                                        + " "
                                        + runtimeRequest.getEndpoint()
                        );

                        codeAgentProgressService.update(
                                projectId,
                                "FAILED",
                                "Requested runtime endpoint could not be resolved safely.",
                                round
                        );

                        return new MultiFixResult(
                                false,
                                round,
                                1,
                                fixedFiles,
                                activityLog,
                                "Requested runtime endpoint could not be resolved safely: "
                                        + runtimeRequest.getHttpMethod()
                                        + " "
                                        + runtimeRequest.getEndpoint()
                        );
                    }

                    // =============================================
                    // RUNTIME STILL FAILED
                    // =============================================

                    String runtimeError =
                            runtimeResult.getOutput();

                    String runtimeErrorFile =
                            resolveRuntimeErrorFile(
                                    projectPath,
                                    runtimeRequest
                            );

                    if (
                            runtimeErrorFile == null
                                    || runtimeErrorFile.isBlank()
                    ) {

                        codeAgentProgressService.update(
                                projectId,
                                "FAILED",
                                "Runtime endpoint source file could not be safely resolved.",
                                round
                        );

                        return new MultiFixResult(
                                false,
                                round,
                                1,
                                fixedFiles,
                                activityLog,
                                "Runtime endpoint source file could not be safely resolved."
                        );
                    }

                    activityLog.add(
                            "Round "
                                    + round
                                    + ": runtime "
                                    + runtimeRequest.getHttpMethod()
                                    + " verification failed for "
                                    + runtimeRequest.getEndpoint()
                                    + "."
                    );

                    codeAgentProgressService.update(
                            projectId,
                            "ANALYZING",
                            "Runtime behavior is still incorrect. Analyzing root cause...",
                            round
                    );

                    System.out.println(
                            "RUNTIME ERROR TARGET = "
                                    + runtimeErrorFile
                    );

                    BatchFixPlannerService.FixBatch runtimeBatch =
                            batchFixPlannerService.createFixBatch(
                                    projectPath,
                                    runtimeErrorFile,
                                    runtimeError
                            );

                    BatchFixContextService.BatchContext runtimeContext =
                            batchFixContextService.buildContext(
                                    projectPath,
                                    runtimeBatch
                            );

                    codeAgentProgressService.update(
                            projectId,
                            "FIXING",
                            "AI is fixing runtime behavior for "
                                    + runtimeRequest.getHttpMethod()
                                    + " "
                                    + runtimeRequest.getEndpoint()
                                    + "...",
                            round
                    );

                    BatchFixExecutorService.BatchFixProposal runtimeProposal;

                    try {

                        runtimeProposal = createRuntimeFixProposalWithRetry(
                                projectId,
                                runtimeContext
                        );

                    } catch (Exception runtimeAiError) {

                        String errorMessage =
                                runtimeAiError.getMessage() != null
                                        ? runtimeAiError.getMessage()
                                        : "Unknown runtime AI fix generation error.";

                        System.out.println(
                                "RUNTIME AI FIX GENERATION FAILED = "
                                        + errorMessage
                        );

                        activityLog.add(
                                "Round "
                                        + round
                                        + ": runtime AI fix generation failed for "
                                        + runtimeErrorFile
                                        + "."
                        );

                        codeAgentProgressService.update(
                                projectId,
                                "ROLLING_BACK",
                                "Runtime AI fix could not be generated. Rolling back current round changes...",
                                round
                        );

                        boolean rollbackComplete =
                                rollbackRoundChanges(
                                        user,
                                        projectId,
                                        projectPath,
                                        roundAppliedFiles,
                                        fixedFiles,
                                        roundNewFixedFiles,
                                        roundCheckpoint
                                );

                        String rollbackMessage =
                                publishRollbackProgress(
                                        projectId,
                                        round,
                                        roundCheckpoint,
                                        roundAppliedFiles,
                                        rollbackComplete,
                                        "Runtime AI fix could not be generated. Current round changes were rolled back.",
                                        "Runtime AI fix could not be generated. Rollback was incomplete; project may contain partial current-round changes."
                                );

                        return new MultiFixResult(
                                false,
                                round,
                                1,
                                fixedFiles,
                                activityLog,
                                rollbackMessage
                        );
                    }

                    BatchFixApplyService.BatchApplyResult runtimeApplyResult =
                            applyProposalInternal(
                                    user,
                                    projectId,
                                    projectPath,
                                    runtimeProposal,
                                    false
                            );

                    activityLog.add(
                            "Round "
                                    + round
                                    + ": runtime fix -> "
                                    + runtimeApplyResult.getMessage()
                    );

                    // =============================================
                    // RUNTIME FIX APPLIED
                    // =============================================

                    if (
                            runtimeApplyResult.isSuccess()
                                    && runtimeApplyResult.isChangesAttempted()
                    ) {

                        recordAppliedFiles(
                                runtimeApplyResult,
                                roundAppliedFiles,
                                fixedFiles,
                                roundNewFixedFiles
                        );

                        publishRoundChangedFiles(
                                projectId,
                                round,
                                roundCheckpoint,
                                roundAppliedFiles
                        );

                        continue;
                    }

                    // =============================================
                    // RUNTIME FIX FAILED
                    // =============================================

                    codeAgentProgressService.update(
                            projectId,
                            "ROLLING_BACK",
                            "Runtime behavior is incorrect, but no safe automatic fix could be applied. Restoring current round state...",
                            round
                    );

                    boolean rollbackComplete =
                            rollbackRoundChanges(
                                    user,
                                    projectId,
                                    projectPath,
                                    roundAppliedFiles,
                                    fixedFiles,
                                    roundNewFixedFiles,
                                    roundCheckpoint
                            );

                    String rollbackMessage =
                            publishRollbackProgress(
                                    projectId,
                                    round,
                                    roundCheckpoint,
                                    roundAppliedFiles,
                                    rollbackComplete,
                                    "Runtime behavior is incorrect, but no safe automatic fix could be applied. Current round changes were rolled back.",
                                    "Runtime behavior is incorrect, but no safe automatic fix could be applied. Rollback was incomplete; project may contain partial current-round changes."
                            );

                    return new MultiFixResult(
                            false,
                            round,
                            1,
                            fixedFiles,
                            activityLog,
                            rollbackMessage
                                    + "\n"
                                    + runtimeError
                    );
                }

                // =================================================
                // NORMAL SUCCESS
                // =================================================

                activityLog.add(
                        "Round "
                                + round
                                + ": project validation passed."
                );

                codeAgentProgressService.update(
                        projectId,
                        "COMPLETED",
                        "Project build validation passed. No remaining errors.",
                        round
                );

                return new MultiFixResult(
                        true,
                        round,
                        0,
                        fixedFiles,
                        activityLog,
                        "All detected build/syntax errors were fixed."
                );

            } else {

                // =================================================
                // VALIDATION FAILED
                // =================================================

                ProjectDiagnosticService.DiagnosticResult postValidationDiagnostic =
                        projectDiagnosticService.diagnose(
                                projectPath
                        );

                if (
                        !postValidationDiagnostic.isBuildSuccessful()
                                && !postValidationDiagnostic
                                .getErrorsByFile()
                                .isEmpty()
                ) {

                    int remainingErrors =
                            postValidationDiagnostic.getTotalErrors();

                    activityLog.add(
                            "Round "
                                    + round
                                    + ": validation found "
                                    + remainingErrors
                                    + " remaining error(s). Keeping current fixes and continuing to next round."
                    );

                    codeAgentProgressService.update(
                            projectId,
                            "ANALYZING",
                            "Validation found "
                                    + remainingErrors
                                    + " remaining error(s). Continuing automatic repair...",
                            round
                    );

                    System.out.println(
                            "VALIDATION FOUND REMAINING ERRORS = "
                                    + remainingErrors
                    );

                    continue;
                }

                // =================================================
                // VALIDATION FAILED WITH NO SAFE SOURCE ERRORS
                // =================================================

                activityLog.add(
                        "Round "
                                + round
                                + ": final project build failed and no safe remaining source errors could be identified. Rolling back round."
                );

                codeAgentProgressService.update(
                        projectId,
                        "ROLLING_BACK",
                        "Validation failed. Restoring previous files...",
                        round
                );

                boolean rollbackComplete =
                        rollbackRoundChanges(
                                user,
                                projectId,
                                projectPath,
                                roundAppliedFiles,
                                fixedFiles,
                                roundNewFixedFiles,
                                roundCheckpoint
                        );

                String rollbackMessage =
                        publishRollbackProgress(
                                projectId,
                                round,
                                roundCheckpoint,
                                roundAppliedFiles,
                                rollbackComplete,
                                "Round validation failed. All current-round changes were rolled back.",
                                "Round validation failed. Rollback was incomplete; project may contain partial current-round changes."
                        );

                return new MultiFixResult(
                        false,
                        round,
                        postValidationDiagnostic.getTotalErrors(),
                        fixedFiles,
                        activityLog,
                        rollbackMessage
                                + "\n"
                                + roundBuild.getOutput()
                );
            }

        }

// =====================================================
// FINAL DIAGNOSTIC
// =====================================================

        ProjectDiagnosticService.DiagnosticResult finalDiagnostic =
                projectDiagnosticService.diagnose(
                        projectPath
                );

        if (finalDiagnostic.isBuildSuccessful()) {

            if (runtimeRequest.isRequested()) {

                codeAgentProgressService.update(
                        projectId,
                        "FAILED",
                        "Maximum automatic fix rounds reached before runtime verification completed.",
                        maxRounds
                );

                return new MultiFixResult(
                        false,
                        maxRounds,
                        1,
                        fixedFiles,
                        activityLog,
                        "Maximum automatic fix rounds reached before runtime verification completed."
                );
            }

            codeAgentProgressService.update(
                    projectId,
                    "COMPLETED",
                    "Project successfully fixed.",
                    maxRounds
            );

        } else {

            codeAgentProgressService.update(
                    projectId,
                    "FAILED",
                    "Maximum automatic fix rounds reached. "
                            + finalDiagnostic.getTotalErrors()
                            + " error(s) still remain.",
                    maxRounds
            );
        }

        return new MultiFixResult(
                finalDiagnostic.isBuildSuccessful(),
                maxRounds,
                finalDiagnostic.getTotalErrors(),
                fixedFiles,
                activityLog,
                finalDiagnostic.isBuildSuccessful()
                        ? "Project successfully fixed."
                        : "Maximum automatic fix rounds reached."
        );
    }
// =========================================================
// RUN RUNTIME REGRESSION TESTS
// =========================================================

    private boolean runRuntimeRegressionTests (
            Long projectId,
            String projectPath,
            int round,
            RuntimeRegressionCase regressionCase
    ){

        codeAgentProgressService.update(
                projectId,
                "VALIDATING",
                "Runtime verification passed. Running generated runtime regression test...",
                round
        );

        if (regressionCase == null) {

            System.out.println(
                    "RUNTIME REGRESSION CASE = NULL"
            );

            return false;
        }

        for (
                int attempt = 1;
                attempt <= RuntimeVerificationRequest.RUNTIME_REGRESSION_MAX_ATTEMPTS;
                attempt++
        ) {

            codeAgentSessionService.checkActive(projectId);

            System.out.println(
                    "===================================="
            );


            System.out.println(
                    "RUNTIME REGRESSION TEST ATTEMPT = "
                            + attempt
                            + "/"
                            + RuntimeVerificationRequest.RUNTIME_REGRESSION_MAX_ATTEMPTS
            );

            System.out.println(
                    "===================================="
            );

            try {

                RuntimeRegressionTestService.RegressionTestResult regressionResult =
                        runtimeRegressionTestService
                                .runRegressionCase(
                                        projectPath,
                                        regressionCase
                                );

                System.out.println(
                        "===================================="
                );

                System.out.println(
                        "GENERATED RUNTIME REGRESSION RESULT"
                );

                System.out.println(
                        "ATTEMPT = "
                                + attempt
                );

                System.out.println(
                        "SUCCESS = "
                                + regressionResult.isSuccess()
                );

                System.out.println(
                        "OUTPUT:"
                );

                System.out.println(
                        regressionResult.getOutput()
                );

                System.out.println(
                        "===================================="
                );

                if (regressionResult.isSuccess()) {
                    return true;
                }

                if (
                        attempt
                                >= RuntimeVerificationRequest.RUNTIME_REGRESSION_MAX_ATTEMPTS
                ) {
                    return false;
                }

                System.out.println(
                        "RUNTIME REGRESSION TEST FAILED. "
                                + "RETRYING..."
                );

                Thread.sleep(
                        RuntimeVerificationRequest.RUNTIME_REGRESSION_RETRY_DELAY_MS
                                * attempt
                );

            } catch (Exception regressionError) {

                String errorMessage =
                        regressionError.getMessage() != null
                                ? regressionError.getMessage()
                                : "Unknown runtime regression test error.";

                System.out.println(
                        "RUNTIME REGRESSION TEST EXCEPTION = "
                                + errorMessage
                );

                if (
                        attempt
                                >= RuntimeVerificationRequest.RUNTIME_REGRESSION_MAX_ATTEMPTS
                ) {
                    return false;
                }

                System.out.println(
                        "RUNTIME REGRESSION TEST EXCEPTION. "
                                + "RETRYING..."
                );

                try {

                    Thread.sleep(
                            RuntimeVerificationRequest.RUNTIME_REGRESSION_RETRY_DELAY_MS
                                    * attempt
                    );

                } catch (InterruptedException interruptedException) {

                    Thread.currentThread()
                            .interrupt();

                    return false;
                }
            }
        }

        return false;
    }

// =========================================================
// RUNTIME AI FIX WITH RETRY
// =========================================================

    private BatchFixExecutorService.BatchFixProposal createRuntimeFixProposalWithRetry(
            Long projectId,
            BatchFixContextService.BatchContext runtimeContext
    ){

        Exception lastError =
                null;

        for (
                int attempt = 1;
                attempt <= RuntimeVerificationRequest.RUNTIME_AI_MAX_ATTEMPTS;
                attempt++
        ) {

            codeAgentSessionService.checkActive(projectId);

            try {

                System.out.println(
                        "RUNTIME AI FIX ATTEMPT = "
                                + attempt
                                + "/"
                                + RuntimeVerificationRequest.RUNTIME_AI_MAX_ATTEMPTS
                );

                return batchFixExecutorService.createProposal(
                        runtimeContext
                );

            } catch (Exception error) {

                lastError =
                        error;

                String errorMessage =
                        error.getMessage() != null
                                ? error.getMessage()
                                : "Unknown runtime AI fix generation error.";

                System.out.println(
                        "RUNTIME AI FIX ATTEMPT FAILED = "
                                + attempt
                                + " | "
                                + errorMessage
                );

                String normalized =
                        errorMessage.toLowerCase(
                                Locale.ROOT
                        );

                boolean nonRetryable =
                        normalized.contains(
                                "unauthorized file"
                        )
                                || normalized.contains(
                                "unsafe ai edit"
                        )
                                || normalized.contains(
                                "too many file edits"
                        );

                if (
                        nonRetryable
                                || attempt
                                >= RuntimeVerificationRequest.RUNTIME_AI_MAX_ATTEMPTS
                ) {

                    throw error;
                }

                long delay =
                        RuntimeVerificationRequest.RUNTIME_AI_RETRY_DELAY_MS
                                * attempt;

                System.out.println(
                        "RUNTIME AI RETRY WAITING = "
                                + delay
                                + " ms"
                );

                try {

                    Thread.sleep(
                            delay
                    );

                    codeAgentSessionService.checkActive(projectId);

                } catch (InterruptedException interruptedException) {

                    Thread.currentThread()
                            .interrupt();

                    throw new RuntimeException(
                            "Runtime AI retry was interrupted.",
                            interruptedException
                    );
                }
            }
        }

        throw new RuntimeException(
                "Runtime AI fix generation failed.",
                lastError
        );
    }

// =========================================================
// ROLLBACK CURRENT ROUND
// =========================================================

    private boolean rollbackRoundChanges (
            User user,
            Long projectId,
            String projectPath,
            List < BatchFixApplyService.AppliedFile > roundAppliedFiles,
            List < String > fixedFiles,
            List < String > roundNewFixedFiles,
            GitCheckpointService.Checkpoint roundCheckpoint
    ){

        boolean rollbackComplete =
                true;

        if (
                roundAppliedFiles == null
                        || roundAppliedFiles.isEmpty()
        ) {
            return true;
        }

        for (
                int i = roundAppliedFiles.size() - 1;
                i >= 0;
                i--
        ) {

            BatchFixApplyService.AppliedFile appliedFile =
                    roundAppliedFiles.get(i);

            if (appliedFile == null) {

                rollbackComplete =
                        false;

                continue;
            }

            try {

                if (user != null && projectId != null) {
                    projectFileEditService.restoreBackup(
                            user,
                            projectId,
                            projectPath,
                            appliedFile.getFilePath(),
                            appliedFile.getBackupId(),
                            appliedFile.getAppliedContentHash()
                    );
                } else {
                    projectFileEditService.restoreBackup(
                            projectPath,
                            appliedFile.getFilePath(),
                            appliedFile.getBackupId()
                    );
                }

                if (
                        roundNewFixedFiles != null
                                && roundNewFixedFiles.contains(
                                appliedFile.getFilePath()
                        )
                ) {

                    fixedFiles.remove(
                            appliedFile.getFilePath()
                    );
                }

                System.out.println(
                        "ROUND ROLLBACK SUCCESS = "
                                + appliedFile.getFilePath()
                );

            } catch (Exception rollbackError) {

                rollbackComplete =
                        false;

                System.out.println(
                        "ROUND BACKUP ROLLBACK FAILED = "
                                + appliedFile.getFilePath()
                                + " | "
                                + rollbackError.getMessage()
                );
            }
        }

        if (!rollbackComplete) {

            System.out.println(
                    "ROUND ROLLBACK INCOMPLETE"
            );

        } else {

            System.out.println(
                    "ROUND ROLLBACK COMPLETE"
            );
        }

        return rollbackComplete;
    }

    private RuntimeVerificationRequest refineRuntimeRequestFromChangedFilePaths(
            String projectPath,
            RuntimeVerificationRequest currentRequest,
            List<String> changedFilePaths
    ) {

        if (
                currentRequest == null
                        || !currentRequest.isRequested()
                        || changedFilePaths == null
                        || changedFilePaths.isEmpty()
        ) {
            return currentRequest;
        }

        List<RuntimeEndpointDiscoveryService.EndpointDescriptor> endpoints =
                runtimeEndpointDiscoveryService.discoverEndpoints(
                        projectPath
                );

        if (endpoints == null || endpoints.isEmpty()) {
            return currentRequest;
        }

        RuntimeEndpointDiscoveryService.EndpointDescriptor bestEndpoint =
                null;

        int bestScore = Integer.MIN_VALUE;

        for (
                RuntimeEndpointDiscoveryService.EndpointDescriptor endpoint
                : endpoints
        ) {

            if (endpoint == null) {
                continue;
            }

            String method =
                    endpoint.getHttpMethod() == null
                            ? ""
                            : endpoint.getHttpMethod()
                            .trim()
                            .toUpperCase(Locale.ROOT);

            if (!"GET".equals(method)) {
                continue;
            }

            String endpointPath =
                    endpoint.getPath() == null
                            ? ""
                            : endpoint.getPath().trim();

            if (
                    endpointPath.isBlank()
                            || "/".equals(endpointPath)
            ) {
                continue;
            }

            String sourceFile =
                    endpoint.getSourceFile() == null
                            ? ""
                            : endpoint.getSourceFile();

            String normalizedSource =
                    sourceFile
                            .replace("\\", "/")
                            .toLowerCase(Locale.ROOT);

            String endpointFamily =
                    extractRuntimeResourceFamily(
                            endpointPath
                    );

            if (
                    endpointFamily == null
                            || endpointFamily.isBlank()
            ) {
                continue;
            }

            int score = 0;

            for (String changedFile : changedFilePaths) {

                if (
                        changedFile == null
                                || changedFile.isBlank()
                ) {
                    continue;
                }

                String normalizedChanged =
                        changedFile
                                .replace("\\", "/")
                                .toLowerCase(Locale.ROOT);

                /*
                 * Exact source-file match
                 */
                if (
                        !normalizedSource.isBlank()
                                && normalizedSource.equals(
                                normalizedChanged
                        )
                ) {
                    score += 1200;
                }

                /*
                 * Relative / absolute path match
                 */
                else if (
                        !normalizedSource.isBlank()
                                && (
                                normalizedSource.endsWith(
                                        "/" + normalizedChanged
                                )
                                        || normalizedChanged.endsWith(
                                        "/" + normalizedSource
                                )
                        )
                ) {
                    score += 1100;
                }

                String changedFileName =
                        extractFileNameWithoutExtension(
                                normalizedChanged
                        );

                String sourceFileName =
                        extractFileNameWithoutExtension(
                                normalizedSource
                        );

                /*
                 * Controller filename match
                 */
                if (
                        !changedFileName.isBlank()
                                && !sourceFileName.isBlank()
                                && changedFileName.equals(
                                sourceFileName
                        )
                ) {
                    score += 1000;
                }

                /*
                 * Generic resource-family match
                 */
                String changedFamily =
                        extractFamilyFromChangedFile(
                                changedFileName
                        );

                if (
                        changedFamily != null
                                && !changedFamily.isBlank()
                                && endpointFamily.equals(
                                changedFamily
                        )
                ) {
                    score += 900;
                }
            }

            /*
             * Prefer collection GET
             */
            if (
                    endpoint.getPathVariables() == null
                            || endpoint.getPathVariables().isEmpty()
            ) {
                score += 100;
            } else {
                score += 20;
            }

            /*
             * Prefer simple GET
             */
            if (
                    endpoint.getRequestParameters() == null
                            || endpoint.getRequestParameters().isEmpty()
            ) {
                score += 40;
            }

            /*
             * Keep current family as a small fallback preference.
             */
            String currentFamily =
                    extractRuntimeResourceFamily(
                            currentRequest.getEndpoint()
                    );

            if (
                    currentFamily != null
                            && currentFamily.equals(
                            endpointFamily
                    )
            ) {
                score += 25;
            }

            System.out.println(
                    "DIRECT CHANGED-FILE RUNTIME CANDIDATE = "
                            + method
                            + " "
                            + endpointPath
                            + " | FAMILY = "
                            + endpointFamily
                            + " | SCORE = "
                            + score
            );

            if (score > bestScore) {
                bestScore = score;
                bestEndpoint = endpoint;
            }
        }

        if (
                bestEndpoint == null
                        || bestScore <= 0
        ) {
            System.out.println(
                    "DIRECT CHANGED-FILE RUNTIME REFINEMENT = NO MATCH"
            );

            return currentRequest;
        }

        System.out.println(
                "===================================="
        );

        System.out.println(
                "RUNTIME ENDPOINT REFINED FROM DIRECT CHANGED FILE"
        );

        System.out.println(
                "OLD ENDPOINT = "
                        + currentRequest.getEndpoint()
        );

        System.out.println(
                "NEW ENDPOINT = "
                        + bestEndpoint.getPath()
        );

        System.out.println(
                "SOURCE FILE = "
                        + bestEndpoint.getSourceFile()
        );

        System.out.println(
                "RESOURCE FAMILY = "
                        + extractRuntimeResourceFamily(
                        bestEndpoint.getPath()
                )
        );

        System.out.println(
                "MATCH SCORE = "
                        + bestScore
        );

        System.out.println(
                "===================================="
        );

        return new RuntimeVerificationRequest(
                true,
                "GET",
                bestEndpoint.getPath(),
                null,
                false,
                null
        );
    }

    // =========================================================
// REFINE PLANNER RUNTIME ENDPOINT FROM CHANGED FILES
// =========================================================

    private RuntimeVerificationRequest refineRuntimeRequestFromChangedFiles(
            String projectPath,
            RuntimeVerificationRequest currentRequest,
            List<BatchFixApplyService.AppliedFile> changedFiles
    ) {

        if (
                currentRequest == null
                        || !currentRequest.isRequested()
                        || changedFiles == null
                        || changedFiles.isEmpty()
        ) {
            return currentRequest;
        }

        List<
                RuntimeEndpointDiscoveryService.EndpointDescriptor
                > endpoints =
                runtimeEndpointDiscoveryService
                        .discoverEndpoints(projectPath);

        if (
                endpoints == null
                        || endpoints.isEmpty()
        ) {
            return currentRequest;
        }

        RuntimeEndpointDiscoveryService.EndpointDescriptor bestEndpoint =
                null;

        int bestScore =
                Integer.MIN_VALUE;

        for (
                RuntimeEndpointDiscoveryService.EndpointDescriptor endpoint
                : endpoints
        ) {

            if (endpoint == null) {
                continue;
            }

            String method =
                    endpoint.getHttpMethod() == null
                            ? ""
                            : endpoint.getHttpMethod()
                            .trim()
                            .toUpperCase(Locale.ROOT);

            if (!"GET".equals(method)) {
                continue;
            }

            String endpointPath =
                    endpoint.getPath() == null
                            ? ""
                            : endpoint.getPath().trim();

            if (
                    endpointPath.isBlank()
                            || "/".equals(endpointPath)
            ) {
                continue;
            }

            String sourceFile =
                    endpoint.getSourceFile();

            String normalizedSource =
                    sourceFile == null
                            ? ""
                            : sourceFile
                            .replace("\\", "/")
                            .toLowerCase(Locale.ROOT);

            String endpointFamily =
                    extractRuntimeResourceFamily(
                            endpointPath
                    );

            if (endpointFamily == null
                    || endpointFamily.isBlank()) {
                continue;
            }

            int score =
                    0;

            for (
                    BatchFixApplyService.AppliedFile changedFile
                    : changedFiles
            ) {

                if (changedFile == null) {
                    continue;
                }

                String changedPath =
                        changedFile.getFilePath();

                if (
                        changedPath == null
                                || changedPath.isBlank()
                ) {
                    continue;
                }

                String normalizedChangedPath =
                        changedPath
                                .replace("\\", "/")
                                .toLowerCase(Locale.ROOT);

                /*
                 * 1. Exact source-file match.
                 */
                if (
                        !normalizedSource.isBlank()
                                && normalizedSource.equals(
                                normalizedChangedPath
                        )
                ) {

                    score += 1200;
                }

                /*
                 * 2. Relative/absolute path match.
                 */
                else if (
                        !normalizedSource.isBlank()
                                && (
                                normalizedSource.endsWith(
                                        "/" + normalizedChangedPath
                                )
                                        || normalizedChangedPath.endsWith(
                                        "/" + normalizedSource
                                )
                        )
                ) {

                    score += 1100;
                }

                /*
                 * 3. Extract changed class/file name.
                 *
                 * Example:
                 * ProductController.java
                 * CustomerController.java
                 * OrderController.java
                 *
                 * No domain is hardcoded.
                 */
                String changedFileName =
                        extractFileNameWithoutExtension(
                                normalizedChangedPath
                        );

                String sourceFileName =
                        extractFileNameWithoutExtension(
                                normalizedSource
                        );

                if (
                        !changedFileName.isBlank()
                                && !sourceFileName.isBlank()
                                && changedFileName.equals(
                                sourceFileName
                        )
                ) {

                    score += 1000;
                }

                /*
                 * 4. Controller/resource-family relationship.
                 *
                 * ProductController -> products
                 * CustomerController -> customers
                 * OrderController -> orders
                 *
                 * The actual domain name is discovered dynamically.
                 */
                String changedFamily =
                        extractFamilyFromChangedFile(
                                changedFileName
                        );

                if (
                        changedFamily != null
                                && !changedFamily.isBlank()
                                && endpointFamily.equals(
                                changedFamily
                        )
                ) {

                    score += 900;
                }
            }

            /*
             * Prefer collection GET endpoints for the first runtime probe.
             */
            if (
                    endpoint.getPathVariables() == null
                            || endpoint.getPathVariables().isEmpty()
            ) {
                score += 100;
            } else {
                score += 20;
            }

            /*
             * Prefer simpler GET endpoints.
             */
            if (
                    endpoint.getRequestParameters() == null
                            || endpoint.getRequestParameters().isEmpty()
            ) {
                score += 40;
            }

            /*
             * Small preference for the endpoint family of the current
             * runtime request, unless changed files clearly identify
             * another family.
             */
            String currentFamily =
                    extractRuntimeResourceFamily(
                            currentRequest.getEndpoint()
                    );

            if (
                    currentFamily != null
                            && currentFamily.equals(
                            endpointFamily
                    )
            ) {
                score += 25;
            }

            System.out.println(
                    "RUNTIME REFINEMENT CANDIDATE = "
                            + method
                            + " "
                            + endpointPath
                            + " | FAMILY = "
                            + endpointFamily
                            + " | SCORE = "
                            + score
            );

            if (score > bestScore) {

                bestScore =
                        score;

                bestEndpoint =
                        endpoint;
            }
        }

        if (
                bestEndpoint == null
                        || bestScore <= 0
        ) {

            System.out.println(
                    "RUNTIME ENDPOINT REFINEMENT = NO MATCH"
            );

            return currentRequest;
        }

        System.out.println(
                "===================================="
        );

        System.out.println(
                "RUNTIME ENDPOINT REFINED FROM CHANGED FILE"
        );

        System.out.println(
                "OLD ENDPOINT = "
                        + currentRequest.getEndpoint()
        );

        System.out.println(
                "NEW ENDPOINT = "
                        + bestEndpoint.getPath()
        );

        System.out.println(
                "SOURCE FILE = "
                        + bestEndpoint.getSourceFile()
        );

        System.out.println(
                "RESOURCE FAMILY = "
                        + extractRuntimeResourceFamily(
                        bestEndpoint.getPath()
                )
        );

        System.out.println(
                "MATCH SCORE = "
                        + bestScore
        );

        System.out.println(
                "===================================="
        );

        return new RuntimeVerificationRequest(
                true,
                "GET",
                bestEndpoint.getPath(),
                null,
                false,
                null
        );
    }


    private String extractRuntimeResourceFamily(
            String path
    ) {

        if (
                path == null
                        || path.isBlank()
        ) {
            return "";
        }

        String[] segments =
                path
                        .trim()
                        .split("/");

        for (
                String segment
                : segments
        ) {

            if (
                    segment == null
                            || segment.isBlank()
            ) {
                continue;
            }

            String normalized =
                    segment
                            .trim()
                            .toLowerCase(Locale.ROOT);

            /*
             * Ignore common API prefixes.
             */
            if (
                    "api".equals(normalized)
                            || "v1".equals(normalized)
                            || "v2".equals(normalized)
                            || "v3".equals(normalized)
            ) {
                continue;
            }

            /*
             * Ignore path variables.
             */
            if (
                    normalized.startsWith("{")
                            && normalized.endsWith("}")
            ) {
                continue;
            }

            return normalized;
        }

        return "";
    }


    private String extractFileNameWithoutExtension(
            String path
    ) {

        if (
                path == null
                        || path.isBlank()
        ) {
            return "";
        }

        String normalized =
                path.replace("\\", "/");

        int slashIndex =
                normalized.lastIndexOf("/");

        String fileName =
                slashIndex >= 0
                        ? normalized.substring(
                        slashIndex + 1
                )
                        : normalized;

        int dotIndex =
                fileName.lastIndexOf(".");

        if (dotIndex > 0) {

            fileName =
                    fileName.substring(
                            0,
                            dotIndex
                    );
        }

        return fileName
                .trim()
                .toLowerCase(Locale.ROOT);
    }


    private String extractFamilyFromChangedFile(
            String fileName
    ) {

        if (
                fileName == null
                        || fileName.isBlank()
        ) {
            return "";
        }

        String normalized =
                fileName
                        .trim()
                        .toLowerCase(Locale.ROOT);

        /*
         * Generic controller naming convention:
         *
         * productcontroller
         * customercontroller
         * ordercontroller
         *
         * The domain prefix is extracted dynamically.
         */
        if (
                normalized.endsWith("controller")
                        && normalized.length() > "controller".length()
        ) {

            String base =
                    normalized.substring(
                            0,
                            normalized.length()
                                    - "controller".length()
                    );

            /*
             * Convert singular controller name to the usual
             * plural REST resource form.
             */
            if (base.endsWith("y")
                    && base.length() > 1) {

                return base.substring(
                        0,
                        base.length() - 1
                ) + "ies";
            }

            if (
                    base.endsWith("s")
                            || base.endsWith("x")
                            || base.endsWith("z")
                            || base.endsWith("ch")
                            || base.endsWith("sh")
            ) {

                return base;
            }

            return base + "s";
        }

        return normalized;
    }

// =========================================================
// PUBLISH ROLLBACK RESULT TO AGENT TIMELINE
// =========================================================

    private String publishRollbackProgress (
            Long projectId,
            int round,
            GitCheckpointService.Checkpoint roundCheckpoint,
            List<BatchFixApplyService.AppliedFile> roundAppliedFiles,
            boolean rollbackComplete,
            String successMessage,
            String failureMessage
    ){

        String rollbackMessage =
                rollbackComplete
                        ? successMessage
                        : failureMessage;

        String rollbackStatus =
                rollbackComplete
                        ? "COMPLETED"
                        : "INCOMPLETE";

        List<String> rollbackFiles =
                roundAppliedFiles == null
                        ? List.of()
                        : roundAppliedFiles
                        .stream()
                        .map(
                                BatchFixApplyService.AppliedFile::getFilePath
                        )
                        .filter(
                                filePath ->
                                        filePath != null
                                                && !filePath.isBlank()
                        )
                        .distinct()
                        .toList();

        String checkpointId =
                roundCheckpoint != null
                        && roundCheckpoint.isCreated()
                        ? roundCheckpoint.getCheckpointId()
                        : null;

        String checkpointCommitHash =
                roundCheckpoint != null
                        && roundCheckpoint.isCreated()
                        ? roundCheckpoint.getCommitHash()
                        : null;

        codeAgentProgressService.update(
                projectId,
                "ROLLING_BACK",
                rollbackComplete
                        ? "Current-round rollback completed."
                        : "Current-round rollback is incomplete; partial changes may remain.",
                round,
                checkpointId,
                checkpointCommitHash,
                rollbackFiles,
                rollbackStatus
        );

        codeAgentProgressService.update(
                projectId,
                "FAILED",
                rollbackMessage,
                round,
                checkpointId,
                checkpointCommitHash,
                rollbackFiles,
                rollbackStatus
        );

        return rollbackMessage;
    }

// =========================================================
// RECORD APPLIED FILES
// =========================================================

    private void recordAppliedFiles (
            BatchFixApplyService.BatchApplyResult applyResult,
            List < BatchFixApplyService.AppliedFile > roundAppliedFiles,
            List < String > fixedFiles,
            List < String > roundNewFixedFiles
    ){

        if (
                applyResult == null
                        || applyResult.getFiles() == null
        ) {
            return;
        }

        for (
                BatchFixApplyService.AppliedFile appliedFile :
                applyResult.getFiles()
        ) {

            if (appliedFile == null) {
                continue;
            }

            roundAppliedFiles.add(
                    appliedFile
            );

            if (
                    !fixedFiles.contains(
                            appliedFile.getFilePath()
                    )
            ) {

                fixedFiles.add(
                        appliedFile.getFilePath()
                );

                roundNewFixedFiles.add(
                        appliedFile.getFilePath()
                );
            }
        }
    }

// =========================================================
// PUBLISH ROUND CHANGED FILES
// =========================================================

    private void publishRoundChangedFiles (
            Long projectId,
            int round,
            GitCheckpointService.Checkpoint roundCheckpoint,
            List<BatchFixApplyService.AppliedFile> roundAppliedFiles
    ){

        List<String> roundChangedFiles =
                roundAppliedFiles == null
                        ? List.of()
                        : roundAppliedFiles
                        .stream()
                        .map(
                                BatchFixApplyService.AppliedFile::getFilePath
                        )
                        .filter(
                                filePath ->
                                        filePath != null
                                                && !filePath.isBlank()
                        )
                        .distinct()
                        .toList();

        if (roundChangedFiles.isEmpty()) {
            return;
        }

        String checkpointId =
                roundCheckpoint != null
                        && roundCheckpoint.isCreated()
                        ? roundCheckpoint.getCheckpointId()
                        : null;

        String checkpointCommitHash =
                roundCheckpoint != null
                        && roundCheckpoint.isCreated()
                        ? roundCheckpoint.getCommitHash()
                        : null;

        codeAgentProgressService.update(
                projectId,
                "FIXING",
                "Round "
                        + round
                        + " applied changes to "
                        + roundChangedFiles.size()
                        + " file(s).",
                round,
                checkpointId,
                checkpointCommitHash,
                roundChangedFiles,
                "NOT_REQUIRED"
        );

        System.out.println(
                "ROUND CHANGED FILES PUBLISHED = "
                        + roundChangedFiles
        );
    }

// =========================================================
// PUBLIC RUNTIME REQUEST CHECK
// =========================================================

    public boolean isRuntimeVerificationRequest (
            String userRequest
    ){

        return detectRuntimeVerificationRequest(
                userRequest
        ).isRequested();
    }

// =========================================================
// RUNTIME ENDPOINT VERIFICATION DISPATCHER
// =========================================================

    private RuntimeEndpointVerificationService.VerificationResult verifyRuntimeEndpoint (
            String projectPath,
            RuntimeVerificationRequest runtimeRequest
    ){

        if (
                runtimeRequest == null
                        || !runtimeRequest.isRequested()
        ) {
            return null;
        }

        RuntimeEndpointDiscoveryService.EndpointDescriptor resolvedEndpoint =
                runtimeEndpointDiscoveryService
                        .resolveEndpoint(
                                projectPath,
                                runtimeRequest.getHttpMethod(),
                                runtimeRequest.getEndpoint()
                        );

        if (resolvedEndpoint == null) {

            System.out.println(
                    "RUNTIME DISPATCH FAILED: endpoint could not be resolved."
            );

            return null;
        }

        String resolvedMethod =
                resolvedEndpoint.getHttpMethod();

        System.out.println(
                "RUNTIME VERIFICATION DISPATCH"
        );

        System.out.println(
                "REQUESTED METHOD = "
                        + runtimeRequest.getHttpMethod()
        );

        System.out.println(
                "RESOLVED METHOD = "
                        + resolvedMethod
        );

        System.out.println(
                "RESOLVED ENDPOINT = "
                        + resolvedEndpoint.getPath()
        );


        // =====================================================
        // GET
        // =====================================================

        if (
                "GET".equalsIgnoreCase(
                        resolvedMethod
                )
        ) {

            return runtimeEndpointVerificationService
                    .verifyRelatedGetEndpoint(
                            projectPath,
                            runtimeRequest.getResourceId(),
                            runtimeRequest.getEndpoint()
                    );
        }

        // =====================================================
        // POST / PUT / PATCH / DELETE
        // =====================================================
        return runtimeEndpointVerificationService
                .verifyMutationEndpoint(
                        projectPath,
                        resolvedEndpoint,
                        runtimeRequest.getResourceId(),
                        runtimeRequest.isValidationRequested(),
                        runtimeRequest.getValidationConstraintHint()
                );
    }

// =========================================================
// GENERIC RUNTIME REQUEST DETECTION
// =========================================================

    private RuntimeVerificationRequest detectRuntimeVerificationRequest (
            String userRequest
    ){

        if (
                userRequest == null
                        || userRequest.isBlank()
        ) {

            return RuntimeVerificationRequest.notRequested();
        }

        String requestText =
                userRequest
                        .replace("\\", "/")
                        .trim();

        String normalized =
                requestText.toLowerCase(
                        Locale.ROOT
                );

        // =====================================================
        // RUNTIME INTENT
        // =====================================================

        boolean runtimeIntent =
                normalized.contains("runtime")
                        || normalized.contains("runtime error")
                        || normalized.contains("runtime issue")
                        || normalized.contains("runtime check")
                        || normalized.contains("runtime test")
                        || normalized.contains("runtime verify")
                        || normalized.contains("endpoint test")
                        || normalized.contains("api test")
                        || normalized.contains("endpoint verify")
                        || normalized.contains("api verify");

        if (!runtimeIntent) {

            return RuntimeVerificationRequest.notRequested();
        }

        // =====================================================
        // HTTP METHOD
        // =====================================================

        Pattern httpMethodPattern =
                Pattern.compile(
                        "\\b(GET|POST|PUT|PATCH|DELETE)\\b",
                        Pattern.CASE_INSENSITIVE
                );

        Matcher methodMatcher =
                httpMethodPattern.matcher(
                        requestText
                );

        String httpMethod = null;

        if (methodMatcher.find()) {

            httpMethod =
                    methodMatcher.group(1)
                            .toUpperCase(
                                    Locale.ROOT
                            );

        } else if (
                normalized.contains("delete")
                        || normalized.contains("remove")
                        || normalized.contains("hatao")
                        || normalized.contains("delete karo")
        ) {

            httpMethod = "DELETE";

        } else if (
                normalized.contains("patch")
                        || normalized.contains("partial update")
                        || normalized.contains("partial update karo")
        ) {

            httpMethod = "PATCH";

        } else if (
                normalized.contains("put")
                        || normalized.contains("update")
                        || normalized.contains("update karo")
                        || normalized.contains("badlo")
                        || normalized.contains("change karo")
        ) {

            httpMethod = "PUT";

        } else if (
                normalized.contains("post")
                        || normalized.contains("create")
                        || normalized.contains("create karo")
                        || normalized.contains("add")
                        || normalized.contains("add karo")
                        || normalized.contains("banao")
        ) {

            httpMethod = "POST";

        } else {

            httpMethod = "GET";
        }

        System.out.println(
                "DETECTED RUNTIME HTTP METHOD = "
                        + httpMethod
        );

        // =====================================================
        // ENDPOINT
        // =====================================================

        Pattern endpointPattern =
                Pattern.compile(
                        "(?:"
                                + "(?<![A-Za-z0-9_.-])/"
                                + "(?:[A-Za-z0-9_.~:@%+\\-]+|\\{[A-Za-z0-9_.~:@%+\\-]+\\})"
                                + "(?:/(?:[A-Za-z0-9_.~:@%+\\-]+|\\{[A-Za-z0-9_.~:@%+\\-]+\\}))*"
                                + "|"
                                + "(?<![A-Za-z0-9_.-])"
                                + "(?:[A-Za-z0-9_.~:@%+\\-]+|\\{[A-Za-z0-9_.~:@%+\\-]+\\})"
                                + "/(?:[A-Za-z0-9_.~:@%+\\-]+|\\{[A-Za-z0-9_.~:@%+\\-]+\\})"
                                + "(?:/(?:[A-Za-z0-9_.~:@%+\\-]+|\\{[A-Za-z0-9_.~:@%+\\-]+\\}))*"
                                + ")"
                                + "(?:\\?[^\\s]+)?",
                        Pattern.CASE_INSENSITIVE
                );

        Matcher endpointMatcher =
                endpointPattern.matcher(
                        requestText
                );

        if (!endpointMatcher.find()) {

            System.out.println(
                    "RUNTIME REQUEST DETECTED BUT ENDPOINT NOT FOUND"
            );

            return RuntimeVerificationRequest.notRequested();
        }

        String endpoint =
                endpointMatcher.group(0);

        if (
                endpoint == null
                        || endpoint.isBlank()
        ) {

            return RuntimeVerificationRequest.notRequested();
        }

        endpoint =
                endpoint.trim();

        // =====================================================
        // REMOVE NATURAL-LANGUAGE TRAILING PUNCTUATION
        // =====================================================

        endpoint =
                endpoint
                        .replaceAll(
                                "[.,!?;:]+$",
                                ""
                        )
                        .trim();

        if (!endpoint.startsWith("/")) {

            endpoint =
                    "/"
                            + endpoint;
        }

        // =====================================================
        // RESOURCE ID
        // =====================================================

        String resourceId = extractResourceId( endpoint );

// =====================================================
// VALIDATION / ERROR TEST REQUEST
// =====================================================

        boolean validationRequested =
                isValidationTestingRequest(
                        requestText
                );

        String validationConstraintHint =
                detectValidationConstraintHint(
                        requestText
                );

        System.out.println(
                "VALIDATION TEST REQUESTED = "
                        + validationRequested
        );

        System.out.println(
                "VALIDATION CONSTRAINT HINT = "
                        + validationConstraintHint
        );

        System.out.println(
                "DETECTED RUNTIME ENDPOINT = "
                        + endpoint
        );

        System.out.println(
                "DETECTED RESOURCE ID = "
                        + resourceId
        );

        return new RuntimeVerificationRequest(
                true,
                httpMethod,
                endpoint,
                resourceId,
                validationRequested,
                validationConstraintHint
        );
    }

    // =========================================================
// RESOLVE RUNTIME REQUEST FROM AI PLANNER
// =========================================================

    private RuntimeVerificationRequest resolvePlannerRuntimeRequest(
            String projectPath,
            RuntimeVerificationRequest detectedRuntimeRequest,
            boolean plannerRuntimeRequested
    ) {

        // User explicitly provided a runtime endpoint/request.
        if (
                detectedRuntimeRequest != null
                        && detectedRuntimeRequest.isRequested()
        ) {

            System.out.println(
                    "RUNTIME REQUEST SOURCE = USER REQUEST"
            );

            return detectedRuntimeRequest;
        }

        // Planner did not request runtime verification.
        if (!plannerRuntimeRequested) {

            return RuntimeVerificationRequest.notRequested();
        }

        System.out.println(
                "===================================="
        );

        System.out.println(
                "RUNTIME REQUEST SOURCE = AI PLANNER"
        );

        System.out.println(
                "PLANNER REQUESTED RUNTIME VERIFICATION"
        );

        System.out.println(
                "NO EXPLICIT ENDPOINT IN USER REQUEST"
        );

        System.out.println(
                "DISCOVERING GENERIC RUNTIME ENDPOINT"
        );

        System.out.println(
                "===================================="
        );

        RuntimeEndpointDiscoveryService.EndpointDescriptor endpoint =
                discoverGenericRuntimeEndpoint(
                        projectPath
                );

        if (endpoint == null) {

            System.out.println(
                    "GENERIC RUNTIME ENDPOINT DISCOVERY FAILED"
            );

            /*
             * Keep the runtime request active so that the
             * agent does NOT silently skip verification.
             */
            return new RuntimeVerificationRequest(
                    true,
                    "GET",
                    null,
                    null,
                    false,
                    null
            );
        }

        String method =
                endpoint.getHttpMethod() == null
                        ? "GET"
                        : endpoint.getHttpMethod()
                        .trim()
                        .toUpperCase(
                                Locale.ROOT
                        );

        String path =
                endpoint.getPath();

        System.out.println(
                "GENERIC RUNTIME ENDPOINT SELECTED = "
                        + method
                        + " "
                        + path
        );

        return new RuntimeVerificationRequest(
                true,
                method,
                path,
                null,
                false,
                null
        );
    }


// =========================================================
// DISCOVER GENERIC RUNTIME ENDPOINT
// =========================================================

    private RuntimeEndpointDiscoveryService.EndpointDescriptor
    discoverGenericRuntimeEndpoint(
            String projectPath
    ) {

        if (
                projectPath == null
                        || projectPath.isBlank()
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

        java.util.Map<String, Integer> familyScores =
                new java.util.LinkedHashMap<>();

        java.util.Map<
                String,
                RuntimeEndpointDiscoveryService.EndpointDescriptor
                > familyBestGet =
                new java.util.LinkedHashMap<>();

        java.util.Map<String, Integer> familyGetCounts =
                new java.util.LinkedHashMap<>();

        java.util.Map<
                String,
                java.util.Set<String>
                > familyMethods =
                new java.util.LinkedHashMap<>();

        java.util.Map<String, String> familyDisplayNames =
                new java.util.LinkedHashMap<>();

        for (
                RuntimeEndpointDiscoveryService.EndpointDescriptor endpoint
                : endpoints
        ) {

            if (endpoint == null) {
                continue;
            }

            String method =
                    endpoint.getHttpMethod() == null
                            ? ""
                            : endpoint.getHttpMethod()
                            .trim()
                            .toUpperCase(
                                    Locale.ROOT
                            );

            if (method.isBlank()) {
                continue;
            }

            String path =
                    endpoint.getPath() == null
                            ? ""
                            : endpoint.getPath().trim();

            if (
                    path.isBlank()
                            || "/".equals(path)
            ) {
                continue;
            }

            String normalizedPath =
                    path.toLowerCase(
                            Locale.ROOT
                    );

            // Skip documentation/metadata routes.
            if (
                    normalizedPath.contains(
                            "swagger"
                    )
                            || normalizedPath.contains(
                            "api-docs"
                    )
                            || normalizedPath.contains(
                            "openapi"
                    )
                            || normalizedPath.contains(
                            "actuator"
                    )
            ) {
                continue;
            }

            /*
             * Build a generic resource family.
             *
             * Examples:
             * /products             -> /products
             * /products/{id}        -> /products
             * /products/{id}/name   -> /products
             * /api/v1/products     -> /products
             * /api/v1/products/{id} -> /products
             *
             * Infrastructure prefixes such as api/v1/v2 are ignored.
             */
            String[] pathSegments =
                    path.split("/");

            String familyKey =
                    null;

            String familyDisplay =
                    null;

            for (
                    String segment
                    : pathSegments
            ) {

                if (
                        segment == null
                                || segment.isBlank()
                ) {
                    continue;
                }

                String trimmedSegment =
                        segment.trim();

                String lowerSegment =
                        trimmedSegment.toLowerCase(
                                Locale.ROOT
                        );

                if (
                        "api".equals(lowerSegment)
                                || "v1".equals(lowerSegment)
                                || "v2".equals(lowerSegment)
                                || "v3".equals(lowerSegment)
                ) {
                    continue;
                }

                if (
                        trimmedSegment.startsWith("{")
                                && trimmedSegment.endsWith("}")
                ) {
                    continue;
                }

                familyKey =
                        lowerSegment;

                familyDisplay =
                        trimmedSegment;

                break;
            }

            if (
                    familyKey == null
                            || familyKey.isBlank()
            ) {
                continue;
            }

            familyDisplayNames.put(
                    familyKey,
                    familyDisplay
            );

            java.util.Set<String> methods =
                    familyMethods.computeIfAbsent(
                            familyKey,
                            key -> new java.util.HashSet<>()
                    );

            methods.add(method);

            int familyScore =
                    familyScores.getOrDefault(
                            familyKey,
                            0
                    );

            /*
             * Score the RESOURCE FAMILY, not just one endpoint.
             *
             * Richer CRUD families are better runtime candidates because
             * they give the verifier more realistic resource behavior.
             */
            switch (method) {

                case "GET":

                    if (
                            endpoint.getPathVariables() == null
                                    || endpoint.getPathVariables().isEmpty()
                    ) {

                        // Collection GET.
                        familyScore += 60;

                        familyGetCounts.merge(
                                familyKey,
                                1,
                                Integer::sum
                        );

                        RuntimeEndpointDiscoveryService.EndpointDescriptor
                                currentBestGet =
                                familyBestGet.get(
                                        familyKey
                                );

                        if (
                                currentBestGet == null
                                        || runtimeEndpointCandidateScore(
                                        endpoint
                                )
                                        >
                                        runtimeEndpointCandidateScore(
                                                currentBestGet
                                        )
                        ) {

                            familyBestGet.put(
                                    familyKey,
                                    endpoint
                            );
                        }

                    } else {

                        // Related GET-by-ID / parameterized GET.
                        familyScore += 40;
                    }

                    break;

                case "POST":

                    familyScore += 30;
                    break;

                case "PUT":
                case "PATCH":

                    familyScore += 20;
                    break;

                case "DELETE":

                    familyScore += 15;
                    break;

                default:

                    familyScore += 5;
                    break;
            }

            familyScores.put(
                    familyKey,
                    familyScore
            );
        }

        if (familyScores.isEmpty()) {
            return null;
        }

        String bestFamily =
                null;

        int bestFamilyScore =
                Integer.MIN_VALUE;

        int bestFamilyGetCount =
                Integer.MIN_VALUE;

        for (
                java.util.Map.Entry<String, Integer> entry
                : familyScores.entrySet()
        ) {

            String familyKey =
                    entry.getKey();

            int score =
                    entry.getValue();

            int getCount =
                    familyGetCounts.getOrDefault(
                            familyKey,
                            0
                    );

            java.util.Set<String> methods =
                    familyMethods.getOrDefault(
                            familyKey,
                            java.util.Collections.emptySet()
                    );

            System.out.println(
                    "GENERIC RUNTIME FAMILY CANDIDATE = "
                            + familyDisplayNames.get(
                            familyKey
                    )
                            + " | METHODS = "
                            + methods
                            + " | GET COUNT = "
                            + getCount
                            + " | SCORE = "
                            + score
            );

            /*
             * Primary decision:
             *   1. richer resource family
             *   2. more collection GET endpoints
             *
             * This avoids selecting an endpoint merely because its path
             * happens to be short.
             */
            if (
                    score > bestFamilyScore
                            || (
                            score == bestFamilyScore
                                    && getCount > bestFamilyGetCount
                    )
            ) {

                bestFamily =
                        familyKey;

                bestFamilyScore =
                        score;

                bestFamilyGetCount =
                        getCount;
            }
        }

        if (
                bestFamily == null
                        || !familyBestGet.containsKey(
                        bestFamily
                )
        ) {
            return null;
        }

        RuntimeEndpointDiscoveryService.EndpointDescriptor
                bestEndpoint =
                familyBestGet.get(
                        bestFamily
                );

        System.out.println(
                "GENERIC RUNTIME FAMILY SELECTED = "
                        + familyDisplayNames.get(
                        bestFamily
                )
                        + " | FAMILY SCORE = "
                        + bestFamilyScore
        );

        System.out.println(
                "GENERIC RUNTIME ENDPOINT FINAL = "
                        + bestEndpoint.getHttpMethod()
                        + " "
                        + bestEndpoint.getPath()
        );

        return bestEndpoint;
    }


    private int runtimeEndpointCandidateScore(
            RuntimeEndpointDiscoveryService.EndpointDescriptor endpoint
    ) {

        if (endpoint == null) {
            return Integer.MIN_VALUE;
        }

        String method =
                endpoint.getHttpMethod() == null
                        ? ""
                        : endpoint.getHttpMethod()
                        .trim()
                        .toUpperCase(
                                Locale.ROOT
                        );

        if (!"GET".equals(method)) {
            return Integer.MIN_VALUE;
        }

        String path =
                endpoint.getPath() == null
                        ? ""
                        : endpoint.getPath().trim();

        if (path.isBlank()) {
            return Integer.MIN_VALUE;
        }

        int score =
                100;

        if (
                endpoint.getPathVariables() == null
                        || endpoint.getPathVariables().isEmpty()
        ) {
            score += 40;
        }

        if (
                endpoint.getRequestParameters() == null
                        || endpoint.getRequestParameters().isEmpty()
        ) {
            score += 30;
        }

        int pathDepth =
                path.split("/").length;

        score -=
                Math.min(
                        pathDepth * 5,
                        50
                );

        return score;
    }

    // =========================================================
// DETECT VALIDATION / ERROR TEST REQUEST
// =========================================================

    private boolean isValidationTestingRequest(
            String requestText
    ) {

        if (
                requestText == null
                        || requestText.isBlank()
        ) {
            return false;
        }

        String normalized =
                requestText.toLowerCase(
                        Locale.ROOT
                );

        return normalized.contains("validation")
                || normalized.contains("validate")
                || normalized.contains("invalid request")
                || normalized.contains("invalid body")
                || normalized.contains("validation error")
                || normalized.contains("error handling")
                || normalized.contains("error response")
                || normalized.contains("negative test")
                || normalized.contains("negative testing")
                || normalized.contains("4xx")
                || normalized.contains("constraint");
    }

    // =========================================================
// DETECT REQUESTED VALIDATION CONSTRAINT
// =========================================================

    private String detectValidationConstraintHint(
            String requestText
    ) {

        if (
                requestText == null
                        || requestText.isBlank()
        ) {
            return null;
        }

        String normalized =
                requestText.toLowerCase(
                        Locale.ROOT
                );

        if (
                normalized.contains("not blank")
                        || normalized.contains("notblank")
                        || normalized.contains("blank")
        ) {
            return "NotBlank";
        }

        if (
                normalized.contains("not null")
                        || normalized.contains("notnull")
                        || normalized.contains("required")
        ) {
            return "NotNull";
        }

        if (
                normalized.contains("email")
                        || normalized.contains("e-mail")
        ) {
            return "Email";
        }

        if (
                normalized.contains("pattern")
                        || normalized.contains("regex")
                        || normalized.contains("regexp")
        ) {
            return "Pattern";
        }

        if (
                normalized.contains("minimum")
                        || normalized.matches(
                        ".*\\bmin\\b.*"
                )
        ) {
            return "Min";
        }

        if (
                normalized.contains("maximum")
                        || normalized.matches(
                        ".*\\bmax\\b.*"
                )
        ) {
            return "Max";
        }

        if (
                normalized.contains("size")
                        || normalized.contains("length")
        ) {
            return "Size";
        }

        return null;
    }

    // =========================================================
    // EXTRACT GENERIC RESOURCE ID
    // =========================================================

    private String extractResourceId (
            String endpoint
    ){

        if (
                endpoint == null
                        || endpoint.isBlank()
        ) {

            return null;
        }

        String pathOnly =
                endpoint.split(
                        "\\?",
                        2
                )[0];

        String[] segments =
                pathOnly.split(
                        "/"
                );

        for (
                int i = segments.length - 1;
                i >= 0;
                i--
        ) {

            String segment =
                    segments[i];

            if (
                    segment == null
                            || segment.isBlank()
            ) {
                continue;
            }

            String normalized =
                    segment.trim();

            // =================================================
            // UUID RESOURCE ID
            // =================================================

            if (
                    normalized.matches(
                            "(?i)[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}"
                    )
            ) {

                return normalized;
            }

            // =================================================
            // NUMERIC RESOURCE ID
            // =================================================

            if (
                    normalized.matches(
                            "\\d+"
                    )
            ) {

                return normalized;
            }

            // =================================================
            // COMMON PREFIXED / ALPHANUMERIC RESOURCE ID
            // =================================================

            if (
                    normalized.matches(
                            "(?i)(id[-_]?|[a-z]{2,10}[-_])[a-z0-9]+"
                    )
            ) {

                return normalized;
            }
        }

        return null;
    }

    // =========================================================
    // RESOLVE GENERIC RUNTIME ERROR FILE
    // =========================================================

    private String resolveRuntimeErrorFile (
            String projectPath,
            RuntimeVerificationRequest runtimeRequest
    ){

        if (
                runtimeRequest == null
                        || !runtimeRequest.isRequested()
        ) {
            return null;
        }

        RuntimeEndpointDiscoveryService.EndpointDescriptor
                runtimeErrorEndpoint =
                runtimeEndpointDiscoveryService
                        .resolveEndpoint(
                                projectPath,
                                runtimeRequest.getHttpMethod(),
                                runtimeRequest.getEndpoint()
                        );

        if (
                runtimeErrorEndpoint == null
                        || runtimeErrorEndpoint.getSourceFile() == null
                        || runtimeErrorEndpoint.getSourceFile().isBlank()
        ) {

            return null;
        }

        return runtimeErrorEndpoint.getSourceFile();
    }

    // =========================================================
    // RUNTIME REQUEST MODEL
    // =========================================================

    private static class RuntimeVerificationRequest {

        private final boolean requested;
        private final String httpMethod;
        private final String endpoint;
        private final String resourceId;
        private final boolean validationRequested;
        private final String validationConstraintHint;

        private static final int
                RUNTIME_AI_MAX_ATTEMPTS = 2;

        private static final long
                RUNTIME_AI_RETRY_DELAY_MS = 1500L;

        private static final int
                RUNTIME_REGRESSION_MAX_ATTEMPTS = 2;

        private static final long
                RUNTIME_REGRESSION_RETRY_DELAY_MS = 1000L;

        private RuntimeVerificationRequest(
                boolean requested,
                String httpMethod,
                String endpoint,
                String resourceId,
                boolean validationRequested
        ) {
            this(
                    requested,
                    httpMethod,
                    endpoint,
                    resourceId,
                    validationRequested,
                    null
            );
        }

        public RuntimeVerificationRequest(
                boolean requested,
                String httpMethod,
                String endpoint,
                String resourceId,
                boolean validationRequested,
                String validationConstraintHint
        ) {
            this.requested = requested;
            this.httpMethod = httpMethod;
            this.endpoint = endpoint;
            this.resourceId = resourceId;
            this.validationRequested = validationRequested;
            this.validationConstraintHint =
                    validationConstraintHint;
        }

        private static RuntimeVerificationRequest notRequested() {
            return new RuntimeVerificationRequest(
                    false,
                    null,
                    null,
                    null,
                    false
            );
        }

        public boolean isRequested() {
            return requested;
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

        public boolean isValidationRequested() {
            return validationRequested;
        }
        public String getValidationConstraintHint() {
            return validationConstraintHint;
        }
    }

    // =========================================================
    // BUILD ERROR CONTEXT
    // =========================================================

    private String buildErrorContext (
            List < BuildErrorParserService.BuildError > errors
    ) {

        StringBuilder builder =
                new StringBuilder();

        for (
                BuildErrorParserService.BuildError error
                : errors
        ) {

            builder
                    .append("Line ")
                    .append(error.getLine())
                    .append(", Column ")
                    .append(error.getColumn())
                    .append(": ")
                    .append(error.getMessage())
                    .append("\n");
        }

        return builder.toString();
    }

    // =========================================================
    // PARSE FIRST VERIFIED DIAGNOSIS ISSUE
    // =========================================================

    private VerifiedDiagnosisIssue
    parseFirstVerifiedDiagnosisIssue(
            String diagnosisOutput
    ) {

        if (
                diagnosisOutput == null
                        || diagnosisOutput.isBlank()
        ) {

            return null;
        }

        Pattern issuePattern =
                Pattern.compile(
                        "(?ms)^\\s*ISSUE_(\\d+)\\s*:\\s*\\n?(.*?)(?=^\\s*ISSUE_\\d+\\s*:|^\\s*PROJECT_STATUS\\s*=|\\z)"
                );

        Matcher matcher =
                issuePattern.matcher(
                        diagnosisOutput
                );

        if (!matcher.find()) {

            return null;
        }

        String block =
                matcher.group(2);

        String file =
                extractDiagnosisField(
                        block,
                        "FILE"
                );

        String location =
                extractDiagnosisField(
                        block,
                        "LOCATION"
                );

        String problem =
                extractDiagnosisField(
                        block,
                        "PROBLEM"
                );

        String impact =
                extractDiagnosisField(
                        block,
                        "IMPACT"
                );

        String evidence =
                extractDiagnosisField(
                        block,
                        "EVIDENCE"
                );

        String confidence =
                extractDiagnosisField(
                        block,
                        "CONFIDENCE"
                );

        if (
                file.isBlank()
                        || problem.isBlank()
                        || evidence.isBlank()
        ) {

            return null;
        }

        return new VerifiedDiagnosisIssue(
                file,
                location,
                problem,
                impact,
                evidence,
                confidence
        );
    }

    // =========================================================
    // EXTRACT DIAGNOSIS FIELD
    // =========================================================

    private String extractDiagnosisField (
            String block,
            String field
    ){

        if (
                block == null
                        || block.isBlank()
        ) {

            return "";
        }

        Pattern pattern =
                Pattern.compile(
                        "(?mi)^\\s*"
                                + Pattern.quote(field)
                                + "\\s*=\\s*(.*?)\\s*$"
                );

        Matcher matcher =
                pattern.matcher(
                        block
                );

        if (!matcher.find()) {

            return "";
        }

        return matcher.group(1)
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
    // BUILD VERIFIED DIAGNOSIS CONTEXT FOR CODE AGENT
    // =========================================================

    private String buildVerifiedDiagnosisContext (
            VerifiedDiagnosisIssue issue
    ){

        return """
                    VERIFIED PROJECT DIAGNOSIS
                    
                    This issue has already passed AIForge Studio's project evidence verification.
                    
                    FILE: %s
                    LOCATION: %s
                    VERIFIED PROBLEM: %s
                    VERIFIED IMPACT: %s
                    VERIFIED EVIDENCE: %s
                    CONFIDENCE: %s
                    
                    FIXING RULES:
                    - Treat the verified problem as diagnostic evidence, not as permission to modify unrelated code.
                    - Re-check the supplied source context before editing.
                    - Fix the verified root cause.
                    - Preserve unrelated functionality.
                    - Prefer the smallest safe change.
                    - Do not invent APIs, methods, fields, endpoints, dependencies or configuration.
                    - Do not modify files unrelated to the verified issue.
                    - Never insert or expose secrets.
                    - If the supplied source code no longer contains the verified defect, return no edit.
                    """.formatted(
                issue.file,
                issue.location,
                issue.problem,
                issue.impact,
                issue.evidence,
                issue.confidence
        );
    }

    // =========================================================
    // VERIFIED DIAGNOSIS ISSUE MODEL
    // =========================================================

    private static class VerifiedDiagnosisIssue {

        private final String file;
        private final String location;
        private final String problem;
        private final String impact;
        private final String evidence;
        private final String confidence;

        public String getFile() {
            return file;
        }

        public String getProblem() {
            return problem;
        }

        private VerifiedDiagnosisIssue(
                String file,
                String location,
                String problem,
                String impact,
                String evidence,
                String confidence
        ) {

            this.file = file;
            this.location = location;
            this.problem = problem;
            this.impact = impact;
            this.evidence = evidence;
            this.confidence = confidence;
        }
    }

    // =========================================================
    // RESOLVE ACTUAL PROJECT FILE
    // =========================================================

    private String resolveActualFile (
            String diagnosticFile,
            List < String > relatedFiles
    ){

        if (diagnosticFile == null) {
            return null;
        }

        if (relatedFiles == null) {
            return null;
        }

        String normalized =
                diagnosticFile
                        .replace(
                                "\\",
                                "/"
                        );

        for (String file : relatedFiles) {

            if (file == null) {
                continue;
            }

            String candidate =
                    file.replace(
                            "\\",
                            "/"
                    );

            if (
                    candidate.endsWith(
                            normalized
                    )
                            || normalized.endsWith(
                            candidate
                    )
            ) {

                return file;
            }
        }

        /*
         * esbuild commonly reports:
         *
         * src/components/Test.jsx
         *
         * while project file is:
         *
         * frontend/src/components/Test.jsx
         */
        for (String file : relatedFiles) {

            if (file == null) {
                continue;
            }

            String candidate =
                    file.replace(
                            "\\",
                            "/"
                    );

            if (
                    candidate.endsWith(
                            "/"
                                    + normalized
                    )
            ) {

                return file;
            }
        }

        return null;
    }

    private BatchFixApplyService.BatchApplyResult applyProposalInternal(
            User user,
            Long projectId,
            String projectPath,
            BatchFixExecutorService.BatchFixProposal proposal,
            boolean runFullBuild
    ) {
        if (user != null && projectId != null) {
            return batchFixApplyService.applyProposal(
                    user,
                    projectId,
                    projectPath,
                    proposal,
                    runFullBuild
            );
        }
        return batchFixApplyService.applyProposal(
                projectPath,
                proposal,
                runFullBuild
        );
    }

    private BatchFixApplyService.BatchApplyResult applyProposalInternal(
            User user,
            Long projectId,
            String projectPath,
            BatchFixExecutorService.BatchFixProposal proposal
    ) {
        return applyProposalInternal(user, projectId, projectPath, proposal, true);
    }

    // =========================================================
    // RESULT
    // =========================================================

    public static class MultiFixResult {

        private final boolean success;
        private final int rounds;
        private final int remainingErrors;
        private final List<String> fixedFiles;
        private final List<String> activityLog;
        private final String message;

        public MultiFixResult(
                boolean success,
                int rounds,
                int remainingErrors,
                List<String> fixedFiles,
                List<String> activityLog,
                String message
        ) {

            this.success = success;
            this.rounds = rounds;
            this.remainingErrors = remainingErrors;
            this.fixedFiles = fixedFiles;
            this.activityLog = activityLog;
            this.message = message;
        }

        public boolean isSuccess() {
            return success;
        }

        public int getRounds() {
            return rounds;
        }

        public int getRemainingErrors() {
            return remainingErrors;
        }

        public List<String> getFixedFiles() {
            return fixedFiles;
        }

        public List<String> getActivityLog() {
            return activityLog;
        }

        public String getMessage() {
            return message;
        }
    }
}
