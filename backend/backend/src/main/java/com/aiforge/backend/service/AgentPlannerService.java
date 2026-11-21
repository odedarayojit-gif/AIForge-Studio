package com.aiforge.backend.service;

import com.aiforge.backend.ai.Content;
import com.aiforge.backend.ai.Part;
import com.aiforge.backend.ai.provider.AIProviderManager;
import com.aiforge.backend.ai.router.AITaskType;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Locale;

@Service
public class AgentPlannerService {

    private final AIProviderManager aiProviderManager;

    public AgentPlannerService(
            AIProviderManager aiProviderManager
    ) {
        this.aiProviderManager = aiProviderManager;
    }

    public AgentPlanResult createPlan(String userRequest) {

        if (userRequest == null || userRequest.isBlank()) {

            return AgentPlanResult.failure(
                    "User request is empty."
            );
        }

        String plannerPrompt = buildPlannerPrompt(userRequest);

        List<Content> contents = List.of(
                new Content(
                        "user",
                        List.of(
                                new Part(plannerPrompt)
                        )
                )
        );

        try {

            String rawResponse =
                    aiProviderManager.generateResponse(
                            contents,
                            AITaskType.SIMPLE
                    );

            System.out.println(
                    "===================================="
            );

            System.out.println(
                    "UNIVERSAL AGENT PLANNER RESPONSE"
            );

            System.out.println(
                    rawResponse
            );

            System.out.println(
                    "===================================="
            );

            return parsePlan(
                    userRequest,
                    rawResponse
            );

        } catch (Exception e) {

            System.out.println(
                    "UNIVERSAL AGENT PLANNER FAILED = "
                            + e.getMessage()
            );

            return AgentPlanResult.failure(
                    "Agent planner failed: "
                            + e.getMessage()
            );
        }
    }

    private String buildPlannerPrompt(
            String userRequest
    ) {

        return """
            You are the planning brain of AIForge Studio Universal Agent.

            Your job is to understand the user's actual intent and create
            a precise execution plan.

            The user may speak in:
            - English
            - Hindi
            - Hinglish
            - Gujarati
            - mixed languages
            - informal language

            Understand semantic intent, not isolated keywords.

            ============================================================
            AVAILABLE ACTION TYPES
            ============================================================

            CODE_AGENT
            WEB_SEARCH
            DOCUMENT_ANALYSIS
            LIVE_SCREEN
            RUN_PROJECT
            TRADING_ACTION

            ============================================================
            CODE CAPABILITY TYPES
            ============================================================

            PROJECT_READ
            CODE_EDIT_SELECTED
            CODE_EDIT
            PROJECT_DIAGNOSIS
            MULTI_ERROR_FIX
            BUILD
            RUNTIME_VERIFY
            PROJECT_RUNTIME

            IMPORTANT SEMANTIC DISTINCTION:

            CODE_EDIT_SELECTED means:
            The user wants a specific, targeted code modification,
            such as:
            - rename a variable
            - rename a method
            - change one condition
            - modify one function
            - add one small requested behavior
            - update one selected file
            - make a harmless local code change

            CODE_EDIT means:
            The request requires code modification but the exact scope
            may involve multiple code areas.

            PROJECT_DIAGNOSIS means:
            The user explicitly wants the project inspected for errors,
            failures, bugs, broken behavior, or root causes.

            MULTI_ERROR_FIX means:
            The request asks to fix multiple errors, all errors,
            project-wide problems, or automatically resolve discovered
            failures.

            BUILD means:
            The user explicitly asks to compile/build/test the project.

            RUNTIME_VERIFY means:
            The user explicitly asks to run/execute the project and
            verify actual runtime behavior.

            PROJECT_RUNTIME means:
            The user explicitly asks to start, stop, inspect, or monitor
            the project runtime.

            ============================================================
            CRITICAL PLANNING RULES
            ============================================================

            1. A targeted feature/edit request MUST prefer
               CODE_EDIT_SELECTED.

            2. A targeted edit request MUST NOT automatically become
               PROJECT_DIAGNOSIS or MULTI_ERROR_FIX merely because the
               user also asks for build or runtime verification.

            3. Build and runtime verification are separate capabilities
               that can be combined with CODE_EDIT_SELECTED.

            4. An error/debugging/project-health request should use
               PROJECT_DIAGNOSIS.

            5. A project-wide or multiple-error request should use
               MULTI_ERROR_FIX.

            6. Do not confuse "modify this code" with "find and fix all
               project errors".

            7. Preserve the user's requested execution order.

            8. Do not execute anything. Only create the plan.

            9. Do not invent capabilities that are not required.

            10. Prefer the smallest sufficient capability set.

            ============================================================
            EXAMPLES
            ============================================================

            User:
            "ProductController me variable ka naam change karo"

            Expected:
            ACTION=CODE_AGENT
            STEPS=inspect relevant file || rename targeted variable || validate code
            CAPABILITIES=PROJECT_READ,CODE_EDIT_SELECTED
            CONFIRMATION=FALSE
            REASON=The user requested a targeted code modification in a specific scope.
            END_PLAN

            User:
            "is method ka variable rename karo, build karo aur run karke check bhi karo"

            Expected:
            ACTION=CODE_AGENT
            STEPS=inspect relevant code || rename targeted variable || build project || run project || runtime verify
            CAPABILITIES=PROJECT_READ,CODE_EDIT_SELECTED,BUILD,RUNTIME_VERIFY
            CONFIRMATION=FALSE
            REASON=The request is a targeted code edit followed by build and runtime verification.
            END_PLAN

            User:
            "project ka error fix karo"

            Expected:
            ACTION=CODE_AGENT
            STEPS=inspect project || diagnose error || identify root cause || edit affected code || build project || validate result
            CAPABILITIES=PROJECT_READ,PROJECT_DIAGNOSIS,CODE_EDIT,BUILD
            CONFIRMATION=FALSE
            REASON=The user wants an existing project error diagnosed and fixed.
            END_PLAN

            User:
            "project ke saare errors fix karo aur build karke check karo"

            Expected:
            ACTION=CODE_AGENT
            STEPS=inspect project || diagnose all discovered errors || determine dependencies || fix errors || build project || validate result
            CAPABILITIES=PROJECT_READ,PROJECT_DIAGNOSIS,MULTI_ERROR_FIX,CODE_EDIT,BUILD
            CONFIRMATION=FALSE
            REASON=The request requires project-wide diagnosis and multiple error fixes followed by a build validation.
            END_PLAN

            User:
            "project run karo aur runtime check karo"

            Expected:
            ACTION=RUN_PROJECT
            STEPS=inspect project runtime configuration || start project || verify runtime behavior
            CAPABILITIES=PROJECT_READ,PROJECT_RUNTIME,RUNTIME_VERIFY
            CONFIRMATION=FALSE
            REASON=The user explicitly requested project execution and runtime verification.
            END_PLAN

            User:
            "Latest BTC news dekh, current price check kar aur situation samjha"

            Expected:
            ACTION=WEB_SEARCH
            STEPS=get live market data || search current web information || compare timestamps || analyze combined evidence
            CAPABILITIES=LIVE_MARKET_DATA,WEB_SEARCH,KNOWLEDGE_ANALYSIS
            CONFIRMATION=FALSE
            REASON=The user requested current market data and current web information.
            END_PLAN

            User:
            "BTC buy karo"

            Expected:
            ACTION=TRADING_ACTION
            STEPS=inspect current market context || prepare order || wait for explicit user confirmation || execute order
            CAPABILITIES=LIVE_MARKET_DATA,TRADING_ORDER
            CONFIRMATION=TRUE
            REASON=Placing a real financial order requires explicit user confirmation.
            END_PLAN

            ============================================================
            GENERAL INTENT RULES
            ============================================================

            For coding requests determine:

            A. Is the user asking for a specific modification?
               -> CODE_EDIT_SELECTED

            B. Is the user asking to find/fix an existing error?
               -> PROJECT_DIAGNOSIS

            C. Is the user asking to fix all/multiple discovered errors?
               -> MULTI_ERROR_FIX

            D. Is the user asking to build/test?
               -> BUILD

            E. Is the user asking to run and verify behavior?
               -> RUNTIME_VERIFY

            These capabilities may coexist when the user requests
            multiple operations.

            Example combination:

            Specific edit + build + runtime:

            PROJECT_READ,CODE_EDIT_SELECTED,BUILD,RUNTIME_VERIFY

            Project diagnosis + multiple fixes + build:

            PROJECT_READ,PROJECT_DIAGNOSIS,MULTI_ERROR_FIX,CODE_EDIT,BUILD

            ============================================================
            OTHER POSSIBLE REQUEST TYPES
            ============================================================

            The request may involve:
            - web search
            - current/live information
            - documents
            - PDFs
            - images
            - live screen
            - microphone
            - system audio
            - runtime testing
            - live monitoring
            - market data
            - trading
            - paper trading
            - automation
            - multiple actions in one request

            Use multiple capabilities when genuinely required.

            Never assume that a request belongs to a specific business
            domain. Resources, entities, endpoints and files must be
            discovered dynamically by execution systems.

            ============================================================
            OUTPUT FORMAT
            ============================================================

            Output ONLY this format:

            ACTION=<primary action>
            STEPS=<step 1> || <step 2> || <step 3>
            CAPABILITIES=<capability 1>,<capability 2>,<capability 3>
            CONFIRMATION=<TRUE or FALSE>
            REASON=<short reason>
            END_PLAN

            Never add markdown fences.
            Never add explanations outside this format.

            USER REQUEST:
            """ + userRequest;
    }
    private AgentPlanResult parsePlan(
            String userRequest,
            String rawResponse
    ) {

        if (
                rawResponse == null
                        || rawResponse.isBlank()
        ) {

            return AgentPlanResult.failure(
                    "Planner returned an empty response."
            );
        }

        String normalizedResponse =
                rawResponse
                        .replace("```text", "")
                        .replace("```", "")
                        .trim();

        String action =
                extractValue(
                        normalizedResponse,
                        "ACTION="
                );

        String stepsValue =
                extractValue(
                        normalizedResponse,
                        "STEPS="
                );

        String capabilitiesValue =
                extractValue(
                        normalizedResponse,
                        "CAPABILITIES="
                );

        String confirmationValue =
                extractValue(
                        normalizedResponse,
                        "CONFIRMATION="
                );

        String reason =
                extractValue(
                        normalizedResponse,
                        "REASON="
                );

        if (
                action == null
                        || action.isBlank()
        ) {

            return AgentPlanResult.failure(
                    "Planner response did not contain ACTION."
            );
        }

        List<String> steps =
                parseSteps(stepsValue);

        List<String> capabilities =
                parseCapabilities(capabilitiesValue);

        boolean confirmationRequired =
                "TRUE".equalsIgnoreCase(
                        confirmationValue
                );

        return AgentPlanResult.success(
                userRequest,
                normalizeAction(action),
                steps,
                capabilities,
                confirmationRequired,
                reason == null
                        ? ""
                        : reason
        );
    }

    private String extractValue(
            String response,
            String prefix
    ) {

        if (
                response == null
                        || response.isBlank()
        ) {

            return null;
        }

        String[] lines =
                response.split("\\R");

        for (String line : lines) {

            String trimmed =
                    line.trim();

            if (
                    trimmed
                            .toUpperCase(Locale.ROOT)
                            .startsWith(
                                    prefix.toUpperCase(Locale.ROOT)
                            )
            ) {

                return trimmed.substring(
                        prefix.length()
                ).trim();
            }
        }

        return null;
    }

    private List<String> parseSteps(
            String value
    ) {

        if (
                value == null
                        || value.isBlank()
        ) {

            return Collections.emptyList();
        }

        List<String> result =
                new ArrayList<>();

        for (
                String step
                : value.split("\\|\\|")
        ) {

            String trimmed =
                    step.trim();

            if (!trimmed.isBlank()) {

                result.add(trimmed);
            }
        }

        return result;
    }

    private List<String> parseCapabilities(
            String value
    ) {

        if (
                value == null
                        || value.isBlank()
        ) {

            return Collections.emptyList();
        }

        List<String> result =
                new ArrayList<>();

        for (
                String capability
                : value.split(",")
        ) {

            String trimmed =
                    capability
                            .trim()
                            .toUpperCase(Locale.ROOT);

            if (!trimmed.isBlank()) {

                result.add(trimmed);
            }
        }

        return result;
    }

    private String normalizeAction(
            String action
    ) {

        String normalized =
                action
                        .trim()
                        .toUpperCase(Locale.ROOT)
                        .replace(" ", "_");

        return switch (normalized) {

            case "CODE_EDIT",
                 "CODE_FIX",
                 "CODE_AGENT",
                 "DEBUG",
                 "DEBUGGING" ->
                    "CODE_AGENT";

            case "SEARCH",
                 "WEB",
                 "WEB_SEARCH",
                 "INTERNET_SEARCH" ->
                    "WEB_SEARCH";

            case "PDF",
                 "DOCUMENT",
                 "DOCUMENT_ANALYSIS",
                 "DOCUMENT_READ" ->
                    "DOCUMENT_ANALYSIS";

            case "SCREEN",
                 "LIVE_SCREEN",
                 "SCREEN_ANALYSIS" ->
                    "LIVE_SCREEN";

            case "RUN",
                 "PROJECT_RUN",
                 "RUN_PROJECT" ->
                    "RUN_PROJECT";

            case "TRADE",
                 "TRADING",
                 "TRADING_ACTION" ->
                    "TRADING_ACTION";

            default ->
                    normalized;
        };
    }

    public static class AgentPlanResult {

        private final boolean success;
        private final String userRequest;
        private final String action;
        private final List<String> steps;
        private final List<String> capabilities;
        private final boolean confirmationRequired;
        private final String reason;
        private final String error;

        private AgentPlanResult(
                boolean success,
                String userRequest,
                String action,
                List<String> steps,
                List<String> capabilities,
                boolean confirmationRequired,
                String reason,
                String error
        ) {

            this.success = success;
            this.userRequest = userRequest;
            this.action = action;
            this.steps = steps;
            this.capabilities = capabilities;
            this.confirmationRequired =
                    confirmationRequired;
            this.reason = reason;
            this.error = error;
        }

        public static AgentPlanResult success(
                String userRequest,
                String action,
                List<String> steps,
                List<String> capabilities,
                boolean confirmationRequired,
                String reason
        ) {

            return new AgentPlanResult(
                    true,
                    userRequest,
                    action,
                    List.copyOf(steps),
                    List.copyOf(capabilities),
                    confirmationRequired,
                    reason,
                    null
            );
        }

        public static AgentPlanResult failure(
                String error
        ) {

            return new AgentPlanResult(
                    false,
                    null,
                    null,
                    Collections.emptyList(),
                    Collections.emptyList(),
                    false,
                    null,
                    error
            );
        }

        public boolean isSuccess() {
            return success;
        }

        public String getUserRequest() {
            return userRequest;
        }

        public String getAction() {
            return action;
        }

        public List<String> getSteps() {
            return steps;
        }

        public List<String> getCapabilities() {
            return capabilities;
        }

        public boolean isConfirmationRequired() {
            return confirmationRequired;
        }

        public String getReason() {
            return reason;
        }

        public String getError() {
            return error;
        }
    }
}