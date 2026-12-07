package com.aiforge.backend.service;

import com.aiforge.backend.entity.User;
import org.springframework.stereotype.Service;

import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

@Service
public class UniversalAgentService {

    private final Map<String, AgentCapability> capabilities =
            new ConcurrentHashMap<>();

    private final AgentPlannerService agentPlannerService;
    private final ProjectService projectService;
    private final CodeAgentService codeAgentService;
    private final MultiErrorFixService multiErrorFixService;
    private final Map<Long, PendingPlan> pendingPlans =
            new ConcurrentHashMap<>();

    public UniversalAgentService(
            AgentPlannerService agentPlannerService,
            ProjectService projectService,
            CodeAgentService codeAgentService,
            MultiErrorFixService multiErrorFixService
    ) {
        this.agentPlannerService = agentPlannerService;
        this.projectService = projectService;
        this.codeAgentService = codeAgentService;
        this.multiErrorFixService = multiErrorFixService;

        registerDefaultCapabilities();
    }

    public void register(
            String name,
            AgentCapability capability
    ) {

        if (
                name == null
                        || name.isBlank()
                        || capability == null
        ) {
            throw new IllegalArgumentException(
                    "Invalid capability registration"
            );
        }

        capabilities.put(
                name.toUpperCase(Locale.ROOT),
                capability
        );
    }

    public Set<String> getAvailableCapabilities() {

        return Collections.unmodifiableSet(
                capabilities.keySet()
        );
    }

    public AgentResult execute(
            AgentRequest request
    ) {

        if (
                request == null
                        || request.getUserRequest() == null
                        || request.getUserRequest().isBlank()
        ) {

            return AgentResult.failure(
                    "User request is empty."
            );
        }

        String userRequest =
                request.getUserRequest().trim();

        Long conversationId =
                request.getConversationId();

        /*
         * Confirmation must be handled BEFORE normal
         * planner / intent processing.
         */
        if (
                conversationId != null
                        && isConfirmationPhrase(userRequest)
        ) {

            PendingPlan pendingPlan =
                    pendingPlans.get(
                            conversationId
                    );

            if (pendingPlan != null) {

                return executePendingPlan(
                        conversationId,
                        pendingPlan,
                        request
                );
            }
        }

        AgentPlannerService.AgentPlanResult plannerResult =
                agentPlannerService.createPlan(
                        userRequest
                );

        if (
                plannerResult == null
                        || !plannerResult.isSuccess()
        ) {

            String error =
                    plannerResult != null
                            ? plannerResult.getError()
                            : "Planner returned no result.";

            return AgentResult.failure(error);
        }

        String action =
                plannerResult.getAction();

        if (
                action == null
                        || action.isBlank()
        ) {

            return AgentResult.failure(
                    "Planner did not determine an action."
            );
        }

        action =
                action
                        .trim()
                        .toUpperCase(Locale.ROOT);

        AgentCapability capability =
                capabilities.get(action);

        if (capability == null) {

            return AgentResult.failure(
                    "No capability is registered for action: "
                            + action
            );
        }

        if (
                plannerResult.isConfirmationRequired()
                        || capability.requiresConfirmation(
                        plannerResult
                )
        ) {

            if (conversationId != null) {

                pendingPlans.put(
                        conversationId,
                        new PendingPlan(
                                plannerResult,
                                request.getProjectId(),
                                userRequest,
                                request.getUser()
                        )
                );
            }

            return AgentResult.confirmationRequired(
                    buildConfirmationMessage(
                            plannerResult
                    ),
                    plannerResult
            );
        }

        try {

            AgentResult result =
                    capability.execute(
                            plannerResult,
                            request
                    );

            if (result == null) {

                return AgentResult.failure(
                        "Capability returned no result."
                );
            }

            return result;

        } catch (Exception e) {

            e.printStackTrace();

            return AgentResult.failure(
                    "Execution failed: "
                            + e.getMessage()
            );
        }
    }

    private String buildConfirmationMessage(
            AgentPlannerService.AgentPlanResult plan
    ) {

        StringBuilder message =
                new StringBuilder();

        message.append(
                "This action requires your confirmation before execution."
        );

        message.append(
                "\n\nAction: "
        );

        message.append(
                plan.getAction()
        );

        if (
                plan.getSteps() != null
                        && !plan.getSteps().isEmpty()
        ) {

            message.append(
                    "\n\nPlanned steps:"
            );

            int number = 1;

            for (String step : plan.getSteps()) {

                message.append(
                        "\n"
                                + number
                                + ". "
                                + step
                );

                number++;
            }
        }

        return message.toString();
    }

    private void registerDefaultCapabilities() {

        // =====================================================
        // CODE AGENT
        // =====================================================

        register(
                "CODE_AGENT",
                new AgentCapability() {

                    @Override
                    public AgentResult execute(
                            AgentPlannerService.AgentPlanResult plan,
                            AgentRequest request
                    ) {

                        return executeCodeAgent(
                                plan,
                                request
                        );
                    }

                    @Override
                    public boolean requiresConfirmation(
                            AgentPlannerService.AgentPlanResult plan
                    ) {

                        return false;
                    }
                }
        );

        // =====================================================
        // WEB SEARCH
        // =====================================================

        register(
                "WEB_SEARCH",
                new AgentCapability() {

                    @Override
                    public AgentResult execute(
                            AgentPlannerService.AgentPlanResult plan,
                            AgentRequest request
                    ) {

                        return AgentResult.success(
                                "WEB_SEARCH capability selected. Web search execution will be connected next.",
                                plan
                        );
                    }

                    @Override
                    public boolean requiresConfirmation(
                            AgentPlannerService.AgentPlanResult plan
                    ) {

                        return false;
                    }
                }
        );

        // =====================================================
        // DOCUMENT ANALYSIS
        // =====================================================

        register(
                "DOCUMENT_ANALYSIS",
                new AgentCapability() {

                    @Override
                    public AgentResult execute(
                            AgentPlannerService.AgentPlanResult plan,
                            AgentRequest request
                    ) {

                        return AgentResult.success(
                                "DOCUMENT_ANALYSIS capability selected. Document execution will be connected next.",
                                plan
                        );
                    }

                    @Override
                    public boolean requiresConfirmation(
                            AgentPlannerService.AgentPlanResult plan
                    ) {

                        return false;
                    }
                }
        );

        // =====================================================
        // LIVE SCREEN
        // =====================================================

        register(
                "LIVE_SCREEN",
                new AgentCapability() {

                    @Override
                    public AgentResult execute(
                            AgentPlannerService.AgentPlanResult plan,
                            AgentRequest request
                    ) {

                        return AgentResult.success(
                                "LIVE_SCREEN capability selected. Live screen execution will be connected next.",
                                plan
                        );
                    }

                    @Override
                    public boolean requiresConfirmation(
                            AgentPlannerService.AgentPlanResult plan
                    ) {

                        return false;
                    }
                }
        );

        // =====================================================
        // RUN PROJECT
        // =====================================================

        register(
                "RUN_PROJECT",
                new AgentCapability() {

                    @Override
                    public AgentResult execute(
                            AgentPlannerService.AgentPlanResult plan,
                            AgentRequest request
                    ) {

                        return AgentResult.success(
                                "RUN_PROJECT capability selected. Project runtime execution will be connected next.",
                                plan
                        );
                    }

                    @Override
                    public boolean requiresConfirmation(
                            AgentPlannerService.AgentPlanResult plan
                    ) {

                        return false;
                    }
                }
        );

        // =====================================================
        // TRADING
        // =====================================================

        register(
                "TRADING_ACTION",
                new AgentCapability() {

                    @Override
                    public AgentResult execute(
                            AgentPlannerService.AgentPlanResult plan,
                            AgentRequest request
                    ) {

                        return AgentResult.success(
                                "TRADING_ACTION capability selected.",
                                plan
                        );
                    }

                    @Override
                    public boolean requiresConfirmation(
                            AgentPlannerService.AgentPlanResult plan
                    ) {

                        return true;
                    }
                }
        );
    }

    // =========================================================
    // REAL CODE AGENT EXECUTION
    // =========================================================

    private AgentResult executeCodeAgent(
            AgentPlannerService.AgentPlanResult plan,
            AgentRequest request
    ) {

        if (request.getUser() == null) {

            return AgentResult.failure(
                    "An authenticated user is required for CODE_AGENT execution."
            );
        }

        if (request.getProjectId() == null) {

            return AgentResult.failure(
                    "A projectId is required for CODE_AGENT execution."
            );
        }

        String projectPath =
                projectService.resolveProjectPath(
                        request.getProjectId()
                );

        boolean requiresDirectEdit =
                requiresDirectCodeEdit(
                        plan
                );

        boolean requiresVerification =
                requiresBuildOrRuntimeVerification(
                        plan
                );

        boolean needsAutonomousFixFlow =
                requiresAutonomousFixFlow(
                        plan
                );

        List<String> directChangedFiles =
                List.of();

        System.out.println(
                "===================================="
        );

        System.out.println(
                "UNIVERSAL AGENT -> CODE AGENT"
        );

        System.out.println(
                "PROJECT ID = "
                        + request.getProjectId()
        );

        System.out.println(
                "PROJECT PATH = "
                        + projectPath
        );

        System.out.println(
                "DIRECT CODE EDIT REQUIRED = "
                        + requiresDirectEdit
        );

        System.out.println(
                "BUILD/RUNTIME VERIFICATION REQUIRED = "
                        + requiresVerification
        );

        System.out.println(
                "AUTONOMOUS FIX FLOW = "
                        + needsAutonomousFixFlow
        );

        System.out.println(
                "===================================="
        );

        // =====================================================
        // FEATURE / DIRECT CODE EDIT FIRST
        // =====================================================

        if (
                requiresDirectEdit
                        && !needsAutonomousFixFlow
        ) {

            System.out.println(
                    "UNIVERSAL AGENT -> DIRECT CODE EDIT"
            );

            CodeAgentService.CodeEditResult editResult =
                    codeAgentService.autoFix(
                            request.getUser(),
                            request.getProjectId(),
                            projectPath,
                            request.getUserRequest()
                    );

            String editMessage =
                    editResult.getMessage();

            if (
                    editResult.getFilePath() != null
                            && !editResult.getFilePath().isBlank()
            ) {

                editMessage =
                        editMessage
                                + "\n\nModified file:\n"
                                + editResult.getFilePath();
            }

            System.out.println(
                    "UNIVERSAL AGENT DIRECT EDIT RESULT = "
                            + editResult.isSuccess()
            );

            if (!editResult.isSuccess()) {

                return AgentResult.failure(
                        editMessage,
                        plan
                );
            }

            directChangedFiles =
                    editResult.getChangedFiles() == null
                            ? List.of()
                            : editResult.getChangedFiles();

            System.out.println(
                    "DIRECT EDIT CHANGED FILES = "
                            + directChangedFiles
            );

            /*
             * If the planner requested only a code edit,
             * the job is complete here.
             */
            if (!requiresVerification) {

                return AgentResult.success(
                        editMessage,
                        plan
                );
            }

            /*
             * The edit succeeded and the planner also requested
             * build/runtime verification.
             *
             * Continue into verification flow.
             */
            System.out.println(
                    "DIRECT EDIT SUCCESS -> CONTINUING TO VERIFICATION"
            );
        }

        // =====================================================
        // MULTI-ERROR / BUILD / RUNTIME FLOW
        // =====================================================

        if (
                needsAutonomousFixFlow
                        || requiresVerification
        ) {

            boolean plannerRuntimeRequested =
                    plan.getCapabilities() != null
                            && plan.getCapabilities()
                            .stream()
                            .anyMatch(capability ->
                                    capability != null
                                            && "RUNTIME_VERIFY".equalsIgnoreCase(
                                            capability.trim()
                                    )
                            );

            System.out.println(
                    "PLANNER RUNTIME VERIFY = "
                            + plannerRuntimeRequested
            );

            MultiErrorFixService.MultiFixResult result =
                    multiErrorFixService.fixProject(
                            request.getUser(),
                            request.getProjectId(),
                            projectPath,
                            request.getUserRequest(),
                            plannerRuntimeRequested,
                            directChangedFiles
                    );

            String message =
                    result.getMessage();

            if (
                    result.getFixedFiles() != null
                            && !result.getFixedFiles().isEmpty()
            ) {

                message =
                        message
                                + "\n\nFixed files:\n"
                                + String.join(
                                "\n",
                                result.getFixedFiles()
                        );
            }

            System.out.println(
                    "UNIVERSAL AGENT CODE RESULT = "
                            + result.isSuccess()
            );

            if (result.isSuccess()) {

                return AgentResult.success(
                        message,
                        plan
                );
            }

            return AgentResult.failure(
                    message,
                    plan
            );
        }

        // =====================================================
        // NORMAL DIRECT CODE EDIT FLOW
        // =====================================================

        CodeAgentService.CodeEditResult result =
                codeAgentService.autoFix(
                        request.getUser(),
                        request.getProjectId(),
                        projectPath,
                        request.getUserRequest()
                );

        String message =
                result.getMessage();

        if (
                result.getFilePath() != null
                        && !result.getFilePath().isBlank()
        ) {

            message =
                    message
                            + "\n\nModified file:\n"
                            + result.getFilePath();
        }

        System.out.println(
                "UNIVERSAL AGENT DIRECT EDIT RESULT = "
                        + result.isSuccess()
        );

        if (result.isSuccess()) {

            return AgentResult.success(
                    message,
                    plan
            );
        }

        return AgentResult.failure(
                message,
                plan
        );
    }

    private AgentResult executePendingPlan(
            Long conversationId,
            PendingPlan pendingPlan,
            AgentRequest confirmationRequest
    ) {

        /*
         * Claim the pending plan atomically for this conversation.
         * Only one simultaneous confirmation may execute it.
         */
        synchronized (pendingPlan) {

            if (pendingPlan.isExecuting()) {

                return AgentResult.failure(
                        "The pending action is already being executed."
                );
            }

            pendingPlan.setExecuting(true);
        }

        AgentPlannerService.AgentPlanResult plan =
                pendingPlan.getPlan();

        String action =
                plan.getAction();

        if (
                action == null
                        || action.isBlank()
        ) {

            synchronized (pendingPlan) {
                pendingPlan.setExecuting(false);
            }

            return AgentResult.failure(
                    "Stored plan has no action.",
                    plan
            );
        }

        action =
                action
                        .trim()
                        .toUpperCase(Locale.ROOT);

        AgentCapability capability =
                capabilities.get(action);

        if (capability == null) {

            synchronized (pendingPlan) {
                pendingPlan.setExecuting(false);
            }

            return AgentResult.failure(
                    "No capability is registered for stored action: "
                            + action,
                    plan
            );
        }

        /*
         * Reconstruct the original request context.
         * The confirmation text itself must never be sent
         * to the Code Agent.
         */
        User effectiveUser = confirmationRequest != null && confirmationRequest.getUser() != null
                ? confirmationRequest.getUser()
                : pendingPlan.getUser();

        AgentRequest executionRequest =
                new AgentRequest(
                        effectiveUser,
                        pendingPlan.getOriginalUserRequest(),
                        pendingPlan.getProjectId(),
                        conversationId
                );

        AgentResult result;

        try {

            result =
                    capability.execute(
                            plan,
                            executionRequest
                    );

            if (result == null) {

                result =
                        AgentResult.failure(
                                "Capability returned no result.",
                                plan
                        );
            }

            if (result.isSuccess()) {

                /*
                 * Remove exactly this pending plan.
                 * This also prevents duplicate execution.
                 */
                pendingPlans.remove(
                        conversationId,
                        pendingPlan
                );

            } else {

                /*
                 * Keep the plan available for a retry.
                 */
                synchronized (pendingPlan) {
                    pendingPlan.setExecuting(false);
                }
            }

            return result;

        } catch (Exception e) {

            /*
             * Execution failed, so preserve the pending plan
             * and allow a later confirmation retry.
             */
            synchronized (pendingPlan) {
                pendingPlan.setExecuting(false);
            }

            e.printStackTrace();

            return AgentResult.failure(
                    "Execution failed: "
                            + e.getMessage(),
                    plan
            );
        }
    }


    private boolean requiresDirectCodeEdit(
            AgentPlannerService.AgentPlanResult plan
    ) {

        if (plan == null) {
            return false;
        }

        List<String> capabilities =
                plan.getCapabilities();

        if (
                capabilities == null
                        || capabilities.isEmpty()
        ) {
            return false;
        }

        boolean hasCodeEdit =
                false;

        boolean hasProjectDiagnosis =
                false;

        boolean hasMultiErrorFix =
                false;

        for (String capability : capabilities) {

            if (capability == null) {
                continue;
            }

            String normalized =
                    capability
                            .trim()
                            .toUpperCase(Locale.ROOT);

            if (
                    normalized.equals("CODE_EDIT")
                            || normalized.equals("CODE_EDIT_SELECTED")
            ) {

                hasCodeEdit = true;
            }

            if (
                    normalized.equals("PROJECT_DIAGNOSIS")
                            || normalized.equals("ERROR_ANALYSIS")
            ) {

                hasProjectDiagnosis = true;
            }

            if (
                    normalized.equals("MULTI_ERROR_FIX")
            ) {

                hasMultiErrorFix = true;
            }
        }

        /*
         * A plan that explicitly requests project-wide diagnosis
         * or multi-error fixing belongs to the autonomous fix engine.
         */
        if (
                hasProjectDiagnosis
                        || hasMultiErrorFix
        ) {

            return false;
        }

        return hasCodeEdit;
    }


    private boolean requiresBuildOrRuntimeVerification(
            AgentPlannerService.AgentPlanResult plan
    ) {

        if (plan == null) {
            return false;
        }

        List<String> capabilities =
                plan.getCapabilities();

        if (
                capabilities == null
                        || capabilities.isEmpty()
        ) {

            return false;
        }

        for (String capability : capabilities) {

            if (capability == null) {
                continue;
            }

            String normalized =
                    capability
                            .trim()
                            .toUpperCase(Locale.ROOT);

            if (
                    normalized.equals("BUILD")
                            || normalized.equals(
                            "RUNTIME_VERIFY"
                    )
                            || normalized.equals(
                            "PROJECT_RUNTIME"
                    )
            ) {

                return true;
            }
        }

        return false;
    }

    private boolean requiresAutonomousFixFlow(
            AgentPlannerService.AgentPlanResult plan
    ) {

        if (plan == null) {
            return false;
        }

        List<String> capabilities =
                plan.getCapabilities();

        if (
                capabilities == null
                        || capabilities.isEmpty()
        ) {
            return false;
        }

        for (String capability : capabilities) {

            if (capability == null) {
                continue;
            }

            String normalized =
                    capability
                            .trim()
                            .toUpperCase(Locale.ROOT);

            /*
             * Autonomous multi-error flow is selected only when
             * the planner explicitly identifies project diagnosis
             * or multi-error fixing.
             *
             * BUILD and RUNTIME_VERIFY alone must NOT force this path.
             *
             * Example:
             *
             * CODE_EDIT_SELECTED + BUILD + RUNTIME_VERIFY
             * -> Direct edit + verification
             *
             * PROJECT_DIAGNOSIS + MULTI_ERROR_FIX + BUILD
             * -> MultiErrorFixService
             */
            if (
                    normalized.equals(
                            "PROJECT_DIAGNOSIS"
                    )
                            || normalized.equals(
                            "MULTI_ERROR_FIX"
                    )
            ) {

                return true;
            }
        }

        return false;
    }

    public interface AgentCapability {

        AgentResult execute(
                AgentPlannerService.AgentPlanResult plan,
                AgentRequest request
        );

        boolean requiresConfirmation(
                AgentPlannerService.AgentPlanResult plan
        );
    }

    private static final Set<String> CONFIRMATION_PHRASES =
            Set.of(
                    "confirm",
                    "ok confirm",
                    "yes",
                    "approve",
                    "execute"
            );

    private boolean isConfirmationPhrase(
            String userRequest
    ) {

        if (
                userRequest == null
                        || userRequest.isBlank()
        ) {
            return false;
        }

        return CONFIRMATION_PHRASES.contains(
                userRequest
                        .trim()
                        .toLowerCase(Locale.ROOT)
        );
    }

    private static class PendingPlan {

        private final AgentPlannerService.AgentPlanResult plan;
        private final Long projectId;
        private final String originalUserRequest;
        private final User user;

        private boolean executing;

        private PendingPlan(
                AgentPlannerService.AgentPlanResult plan,
                Long projectId,
                String originalUserRequest,
                User user
        ) {

            this.plan =
                    plan;

            this.projectId =
                    projectId;

            this.originalUserRequest =
                    originalUserRequest;

            this.user =
                    user;

            this.executing =
                    false;
        }

        private PendingPlan(
                AgentPlannerService.AgentPlanResult plan,
                Long projectId,
                String originalUserRequest
        ) {
            this(plan, projectId, originalUserRequest, null);
        }

        private AgentPlannerService.AgentPlanResult getPlan() {
            return plan;
        }

        private Long getProjectId() {
            return projectId;
        }

        private String getOriginalUserRequest() {
            return originalUserRequest;
        }

        private User getUser() {
            return user;
        }

        private boolean isExecuting() {
            return executing;
        }

        private void setExecuting(
                boolean executing
        ) {
            this.executing =
                    executing;
        }
    }

    public static class AgentRequest {

        private final User user;
        private final String userRequest;
        private final Long projectId;
        private final Long conversationId;

        public AgentRequest(
                User user,
                String userRequest,
                Long projectId,
                Long conversationId
        ) {

            this.user =
                    user;

            this.userRequest =
                    userRequest;

            this.projectId =
                    projectId;

            this.conversationId =
                    conversationId;
        }

        public AgentRequest(
                String userRequest,
                Long projectId,
                Long conversationId
        ) {
            this(null, userRequest, projectId, conversationId);
        }

        public User getUser() {
            return user;
        }

        public String getUserRequest() {
            return userRequest;
        }

        public Long getProjectId() {
            return projectId;
        }

        public Long getConversationId() {
            return conversationId;
        }
    }

    public static class AgentResult {

        private final boolean success;
        private final boolean confirmationRequired;
        private final String message;
        private final AgentPlannerService.AgentPlanResult plan;

        private AgentResult(
                boolean success,
                boolean confirmationRequired,
                String message,
                AgentPlannerService.AgentPlanResult plan
        ) {

            this.success =
                    success;

            this.confirmationRequired =
                    confirmationRequired;

            this.message =
                    message;

            this.plan =
                    plan;
        }

        public static AgentResult success(
                String message,
                AgentPlannerService.AgentPlanResult plan
        ) {

            return new AgentResult(
                    true,
                    false,
                    message,
                    plan
            );
        }

        public static AgentResult failure(
                String message
        ) {

            return new AgentResult(
                    false,
                    false,
                    message,
                    null
            );
        }

        public static AgentResult failure(
                String message,
                AgentPlannerService.AgentPlanResult plan
        ) {

            return new AgentResult(
                    false,
                    false,
                    message,
                    plan
            );
        }

        public static AgentResult confirmationRequired(
                String message,
                AgentPlannerService.AgentPlanResult plan
        ) {

            return new AgentResult(
                    false,
                    true,
                    message,
                    plan
            );
        }

        public boolean isSuccess() {
            return success;
        }

        public boolean isConfirmationRequired() {
            return confirmationRequired;
        }

        public String getMessage() {
            return message;
        }

        public AgentPlannerService.AgentPlanResult getPlan() {
            return plan;
        }
    }
}