package com.aiforge.backend.service;

import com.aiforge.backend.ai.Content;
import com.aiforge.backend.ai.Part;
import com.aiforge.backend.ai.provider.AIProviderManager;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.Locale;

@Service
public class AgentIntentService {

    private final AIProviderManager aiProviderManager;

    public AgentIntentService(
            AIProviderManager aiProviderManager
    ) {
        this.aiProviderManager =
                aiProviderManager;
    }

    // =========================================================
    // MAIN INTENT UNDERSTANDING
    // =========================================================

    public AgentIntentResult understand(
            String userRequest
    ) {

        if (
                userRequest == null
                        || userRequest.isBlank()
        ) {

            return AgentIntentResult.simple();
        }

        AgentIntentResult localResult =
                tryLocalInterpretation(
                        userRequest
                );

        if (localResult != null) {

            return enforceExplicitRuntimeIntent(
                    userRequest,
                    localResult
            );
        }

        String prompt =
                buildIntentPrompt(
                        userRequest
                );

        String response =
                aiProviderManager.generateRoutingResponse(
                        List.of(
                                new Content(
                                        "system",
                                        List.of(
                                                new Part(
                                                        "You are AIForge Intent Understanding Engine."
                                                )
                                        )
                                ),
                                new Content(
                                        "user",
                                        List.of(
                                                new Part(prompt)
                                        )
                                )
                        )
                );

        AgentIntentResult result =
                parseResponse(
                        response
                );

        if (
                result.getIntent()
                        == AgentIntent.UNKNOWN
        ) {

            result =
                    fallbackInterpretation(
                            userRequest
                    );
        }

        return enforceExplicitRuntimeIntent(
                userRequest,
                result
        );
    }

    private AgentIntentResult tryLocalInterpretation(
            String userRequest
    ) {

        String normalized =
                userRequest
                        .toLowerCase(Locale.ROOT)
                        .replaceAll("\\s+", " ")
                        .trim();

        // =====================================================
        // SIMPLE CONVERSATION
        // =====================================================

        boolean projectSignal =
                normalized.contains("project")
                        || normalized.contains("code")
                        || normalized.contains("file")
                        || normalized.contains("backend")
                        || normalized.contains("frontend")
                        || normalized.contains("api")
                        || normalized.contains("endpoint")
                        || normalized.contains("bug")
                        || normalized.contains("error")
                        || normalized.contains("exception")
                        || normalized.contains("compile")
                        || normalized.contains("build")
                        || normalized.contains("runtime")
                        || normalized.contains("database")
                        || normalized.contains("sql")
                        || normalized.contains("dependency")
                        || normalized.contains("dependencies");

        boolean actionSignal =
                normalized.contains("fix")
                        || normalized.contains("repair")
                        || normalized.contains("debug")
                        || normalized.contains("check")
                        || normalized.contains("test")
                        || normalized.contains("review")
                        || normalized.contains("explain")
                        || normalized.contains("add ")
                        || normalized.contains("create ")
                        || normalized.contains("implement ")
                        || normalized.contains("remove ")
                        || normalized.contains("update ")
                        || normalized.contains("change ")
                        || normalized.contains("modify ")
                        || normalized.contains("verify")
                        || normalized.contains("run ");

        // Normal conversational / memory questions
        // should never invoke the expensive AI intent router.
        if (!projectSignal && !actionSignal) {

            return AgentIntentResult.simple();
        }

        // =====================================================
// ACTIVE / SELECTED FILE EXPLANATION
// LOCAL INTENT DETECTION
// =====================================================

        boolean explanationIntent =
                normalized.contains("explain")
                        || normalized.contains("describe")
                        || normalized.contains("what does")
                        || normalized.contains("what is")
                        || normalized.contains("how does")
                        || normalized.contains("samjha")
                        || normalized.contains("kaam kya")
                        || normalized.contains("kya karta")
                        || normalized.contains("kya karti")
                        || normalized.contains("kaise kaam");

        boolean selectedFileReference =
                normalized.contains("active file")
                        || normalized.contains("current file")
                        || normalized.contains("open file")
                        || normalized.contains("selected file")
                        || normalized.contains("this file")
                        || normalized.contains("currently open")
                        || normalized.contains("ye file")
                        || normalized.contains("is file")
                        || normalized.contains("iss file")
                        || normalized.contains("file mein")
                        || normalized.contains("file me")
                        || normalized.contains("jo file open hai");

        if (explanationIntent && selectedFileReference) {

            System.out.println(
                    "LOCAL AGENT INTENT -> EXPLAIN / SELECTED_FILE"
            );

            return new AgentIntentResult(
                    AgentIntent.EXPLAIN,
                    false,
                    Scope.SELECTED_FILE,
                    false
            );
        }

        // =====================================================
        // EXPLICIT EXPLAIN
        // =====================================================

        if (
                normalized.startsWith("explain ")
                        || normalized.startsWith("explain this")
                        || normalized.contains("explain this code")
                        || normalized.contains("samjha")
                        || normalized.contains("samjhao")
                        || normalized.contains("kaise kaam")
        ) {

            return new AgentIntentResult(
                    AgentIntent.EXPLAIN,
                    false,
                    Scope.UNKNOWN,
                    false
            );
        }

        // =====================================================
        // EXPLICIT CODE REVIEW
        // =====================================================

        if (
                normalized.contains("code review")
                        || normalized.contains("review my code")
                        || normalized.contains("code ko review")
        ) {

            return new AgentIntentResult(
                    AgentIntent.CODE_REVIEW,
                    false,
                    Scope.SELECTED_FILE,
                    false
            );
        }

        // =====================================================
        // TEST PROJECT
        // =====================================================

        if (
                normalized.contains("run tests")
                        || normalized.contains("run test")
                        || normalized.contains("test my project")
                        || normalized.contains("project test")
        ) {

            return new AgentIntentResult(
                    AgentIntent.TEST_PROJECT,
                    false,
                    Scope.WHOLE_PROJECT,
                    false
            );
        }

        // =====================================================
        // RUNTIME
        // =====================================================

        if (
                normalized.contains("runtime")
                        || normalized.contains("endpoint")
                        || normalized.contains("api")
                        || normalized.contains("http status")
                        || normalized.contains("response fail")
                        || normalized.contains("response failing")
                        || normalized.contains("run karke verify")
                        || normalized.contains("run and verify")
                        || normalized.contains("endpoint verify")
                        || normalized.contains("api verify")
        ) {

            boolean autoFix =
                    normalized.contains("fix")
                            || normalized.contains("repair")
                            || normalized.contains("solve");

            return new AgentIntentResult(
                    AgentIntent.RUNTIME_DEBUG,
                    autoFix,
                    Scope.ENDPOINT,
                    true
            );
        }

        // =====================================================
        // PROJECT DIAGNOSIS
        // =====================================================

        if (
                normalized.contains("check my project")
                        || normalized.contains("check project")
                        || normalized.contains("project me kya")
                        || normalized.contains("isme kya dikkat")
                        || normalized.contains("isme kya problem")
                        || normalized.contains("find bugs")
                        || normalized.contains("find bug")
                        || normalized.contains("project problem")
                        || normalized.contains("project issue")
                        || normalized.contains("check for bugs")
        ) {

            boolean autoFix =
                    normalized.contains("fix")
                            || normalized.contains("repair")
                            || normalized.contains("solve");

            return new AgentIntentResult(
                    AgentIntent.PROJECT_DIAGNOSIS,
                    autoFix,
                    Scope.WHOLE_PROJECT,
                    false
            );
        }

        // =====================================================
        // ERROR FIX
        // =====================================================

        if (
                normalized.contains("fix this error")
                        || normalized.contains("fix error")
                        || normalized.contains("fix this bug")
                        || normalized.contains("fix the bug")
                        || normalized.contains("repair this")
                        || normalized.contains("solve this error")
        ) {

            return new AgentIntentResult(
                    AgentIntent.ERROR_FIX,
                    true,
                    Scope.UNKNOWN,
                    false
            );
        }

        // =====================================================
        // FEATURE REQUEST
        // =====================================================

        if (
                normalized.contains("add pagination")
                        || normalized.contains("add search")
                        || normalized.contains("add login")
                        || normalized.contains("create login")
                        || normalized.contains("implement ")
                        || normalized.contains("add feature")
                        || normalized.contains("create feature")
        ) {

            return new AgentIntentResult(
                    AgentIntent.FEATURE_REQUEST,
                    false,
                    Scope.WHOLE_PROJECT,
                    false
            );
        }

        // Ambiguous request -> let AI understand it.
        return null;
    }

    // =========================================================
    // AI INTENT PROMPT
    // =========================================================

    private String buildIntentPrompt(
            String userRequest
    ) {

        return """
                Understand the user's request for an AI coding assistant.

                The user may write in:
                - English
                - Hindi
                - Hinglish
                - Roman Hindi
                - Gujarati
                - mixed languages
                - informal language
                - short or incomplete sentences

                Do NOT depend on exact keywords.
                Understand the actual meaning and intent.

                Possible INTENT values:

                PROJECT_DIAGNOSIS
                ERROR_FIX
                RUNTIME_DEBUG
                FEATURE_REQUEST
                CODE_REVIEW
                EXPLAIN
                TEST_PROJECT
                SIMPLE

                Possible SCOPE values:

                WHOLE_PROJECT
                SELECTED_FILE
                SELECTED_FILES
                ENDPOINT
                UNKNOWN

                AUTO_FIX:
                true or false

                RUNTIME:
                true or false

                Rules:

                1. "What is wrong in my project?"
                   means PROJECT_DIAGNOSIS.

                2. "Check my project for problems."
                   means PROJECT_DIAGNOSIS.

                3. "isme kya dikkat hai?"
                   means PROJECT_DIAGNOSIS.

                4. "isme kuch hai?"
                   usually means PROJECT_DIAGNOSIS.

                5. "find bugs and fix them"
                   means PROJECT_DIAGNOSIS with AUTO_FIX=true.

                6. "fix this error"
                   means ERROR_FIX with AUTO_FIX=true.

                7. A request about an API/endpoint not working,
                   failing response, HTTP status, or runtime behavior
                   means RUNTIME_DEBUG and RUNTIME=true.

                8. "add pagination", "create login", "add search"
                   means FEATURE_REQUEST.

                9. "review my code"
                   means CODE_REVIEW.

                10. "explain this code"
                    means EXPLAIN.

                11. "run tests", "test my project"
                    means TEST_PROJECT.

                12. If the user asks only a normal conversational
                    question unrelated to project work, use SIMPLE.

                13. "check project" without saying "fix" should usually
                    use AUTO_FIX=false.

                14. "check and fix", "fix all", "repair everything",
                    or equivalent meaning should use AUTO_FIX=true.

                15. If the request clearly refers to the whole project,
                    use WHOLE_PROJECT.

                Return ONLY these lines.
                Do not add markdown.
                Do not add explanations.

                INTENT=<one value>
                AUTO_FIX=<true|false>
                SCOPE=<one value>
                RUNTIME=<true|false>

                USER_REQUEST:
                """ + userRequest;
    }

    // =========================================================
    // PARSE AI RESPONSE
    // =========================================================

    private AgentIntentResult parseResponse(
            String response
    ) {

        if (
                response == null
                        || response.isBlank()
        ) {

            return AgentIntentResult.unknown();
        }

        AgentIntent intent =
                AgentIntent.UNKNOWN;

        boolean autoFix =
                false;

        Scope scope =
                Scope.UNKNOWN;

        boolean runtime =
                false;

        String normalized =
                response
                        .replace("\r", "")
                        .trim();

        String[] lines =
                normalized.split("\\R");

        for (String rawLine : lines) {

            if (
                    rawLine == null
                            || rawLine.isBlank()
            ) {
                continue;
            }

            String line =
                    rawLine.trim();

            String upper =
                    line.toUpperCase(
                            Locale.ROOT
                    );

            // =====================================================
            // INTENT
            // =====================================================

            if (
                    upper.startsWith(
                            "INTENT="
                    )
            ) {

                String value =
                        valueAfterEquals(
                                line
                        );

                intent =
                        parseIntent(
                                value
                        );

                continue;
            }

            // =====================================================
            // AUTO FIX
            // =====================================================

            if (
                    upper.startsWith(
                            "AUTO_FIX="
                    )
            ) {

                String value =
                        valueAfterEquals(
                                line
                        );

                autoFix =
                        parseBoolean(
                                value
                        );

                continue;
            }

            // =====================================================
            // SCOPE
            // =====================================================

            if (
                    upper.startsWith(
                            "SCOPE="
                    )
            ) {

                String value =
                        valueAfterEquals(
                                line
                        );

                scope =
                        parseScope(
                                value
                        );

                continue;
            }

            // =====================================================
            // RUNTIME
            // =====================================================

            if (
                    upper.startsWith(
                            "RUNTIME="
                    )
            ) {

                String value =
                        valueAfterEquals(
                                line
                        );

                runtime =
                        parseBoolean(
                                value
                        );
            }
        }

        return new AgentIntentResult(
                intent,
                autoFix,
                scope,
                runtime
        );
    }

    private AgentIntentResult enforceExplicitRuntimeIntent(
            String userRequest,
            AgentIntentResult result
    ) {

        String normalized =
                userRequest
                        .toLowerCase(
                                Locale.ROOT
                        )
                        .trim();

        boolean explicitRuntime =
                normalized.contains("runtime")
                        || normalized.contains("at runtime")
                        || normalized.contains("runtime par")
                        || normalized.contains("runtime pe")
                        || normalized.contains("runtime me")
                        || normalized.contains("run karke verify")
                        || normalized.contains("run and verify")
                        || normalized.contains("verify the endpoint")
                        || normalized.contains("endpoint verify")
                        || normalized.contains("api verify");

        if (!explicitRuntime) {
            return result;
        }

        return new AgentIntentResult(
                result.getIntent(),
                result.isAutoFix(),
                result.getScope(),
                true
        );
    }

    // =========================================================
    // FALLBACK INTERPRETATION
    // =========================================================

    private AgentIntentResult fallbackInterpretation(
            String userRequest
    ) {

        String normalized =
                userRequest
                        .toLowerCase(
                                Locale.ROOT
                        )
                        .trim();

        // =====================================================
        // RUNTIME FALLBACK
        // =====================================================

        boolean runtime =
                normalized.contains(
                        "runtime"
                )
                        || normalized.contains(
                        "endpoint"
                )
                        || normalized.contains(
                        "api"
                );

        if (runtime) {

            return new AgentIntentResult(
                    AgentIntent.RUNTIME_DEBUG,
                    normalized.contains("fix")
                            || normalized.contains("repair")
                            || normalized.contains("solve"),
                    Scope.ENDPOINT,
                    true
            );
        }

        // =====================================================
        // FIX FALLBACK
        // =====================================================

        boolean autoFix =
                normalized.contains(
                        "fix"
                )
                        || normalized.contains(
                        "repair"
                )
                        || normalized.contains(
                        "solve"
                );

        if (autoFix) {

            return new AgentIntentResult(
                    AgentIntent.ERROR_FIX,
                    true,
                    Scope.WHOLE_PROJECT,
                    false
            );
        }

        // =====================================================
        // PROJECT DIAGNOSIS FALLBACK
        // =====================================================

        boolean diagnosis =
                normalized.contains(
                        "project"
                )
                        || normalized.contains(
                        "bug"
                )
                        || normalized.contains(
                        "problem"
                )
                        || normalized.contains(
                        "issue"
                )
                        || normalized.contains(
                        "dikkat"
                )
                        || normalized.contains(
                        "gadb"
                )
                        || normalized.contains(
                        "problem"
                );

        if (diagnosis) {

            return new AgentIntentResult(
                    AgentIntent.PROJECT_DIAGNOSIS,
                    false,
                    Scope.WHOLE_PROJECT,
                    false
            );
        }

        return AgentIntentResult.simple();
    }

    // =========================================================
    // HELPERS
    // =========================================================

    private String valueAfterEquals(
            String line
    ) {

        int index =
                line.indexOf('=');

        if (index < 0) {
            return "";
        }

        return line.substring(
                index + 1
        ).trim();
    }

    private boolean parseBoolean(
            String value
    ) {

        return "TRUE".equalsIgnoreCase(
                value.trim()
        );
    }

    private AgentIntent parseIntent(
            String value
    ) {

        try {

            return AgentIntent.valueOf(
                    value.trim()
                            .toUpperCase(
                                    Locale.ROOT
                            )
            );

        } catch (Exception ignored) {

            return AgentIntent.UNKNOWN;
        }
    }

    private Scope parseScope(
            String value
    ) {

        try {

            return Scope.valueOf(
                    value.trim()
                            .toUpperCase(
                                    Locale.ROOT
                            )
            );

        } catch (Exception ignored) {

            return Scope.UNKNOWN;
        }
    }

    // =========================================================
    // ENUMS
    // =========================================================

    public enum AgentIntent {

        PROJECT_DIAGNOSIS,

        ERROR_FIX,

        RUNTIME_DEBUG,

        FEATURE_REQUEST,

        CODE_REVIEW,

        EXPLAIN,

        TEST_PROJECT,

        SIMPLE,

        UNKNOWN
    }

    public enum Scope {

        WHOLE_PROJECT,

        SELECTED_FILE,

        SELECTED_FILES,

        ENDPOINT,

        UNKNOWN
    }

    // =========================================================
    // RESULT
    // =========================================================

    public static class AgentIntentResult {

        private final AgentIntent intent;
        private final boolean autoFix;
        private final Scope scope;
        private final boolean runtime;

        public AgentIntentResult(
                AgentIntent intent,
                boolean autoFix,
                Scope scope,
                boolean runtime
        ) {

            this.intent =
                    intent;

            this.autoFix =
                    autoFix;

            this.scope =
                    scope;

            this.runtime =
                    runtime;
        }

        public static AgentIntentResult simple() {

            return new AgentIntentResult(
                    AgentIntent.SIMPLE,
                    false,
                    Scope.UNKNOWN,
                    false
            );
        }

        public static AgentIntentResult unknown() {

            return new AgentIntentResult(
                    AgentIntent.UNKNOWN,
                    false,
                    Scope.UNKNOWN,
                    false
            );
        }

        public AgentIntent getIntent() {

            return intent;
        }

        public boolean isAutoFix() {

            return autoFix;
        }

        public Scope getScope() {

            return scope;
        }

        public boolean isRuntime() {

            return runtime;
        }

        @Override
        public String toString() {

            return "AgentIntentResult{" +
                    "intent=" + intent +
                    ", autoFix=" + autoFix +
                    ", scope=" + scope +
                    ", runtime=" + runtime +
                    '}';
        }
    }
}