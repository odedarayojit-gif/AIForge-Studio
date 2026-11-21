package com.aiforge.backend.ai.router;

import com.aiforge.backend.ai.Content;
import com.aiforge.backend.ai.Part;
import com.aiforge.backend.ai.provider.GeminiProvider;
import com.aiforge.backend.ai.provider.OpenRouterProvider;
import com.aiforge.backend.service.GroqService;
import org.springframework.stereotype.Service;

import java.util.List;

@Service
public class AITaskRouter {

    private final GroqService groqService;
    private final OpenRouterProvider openRouterProvider;
    private final GeminiProvider geminiProvider;

    public AITaskRouter(
            GroqService groqService,
            OpenRouterProvider openRouterProvider,
            GeminiProvider geminiProvider
    ) {
        this.groqService = groqService;
        this.openRouterProvider = openRouterProvider;
        this.geminiProvider = geminiProvider;
    }

    public AITaskType classify(String prompt) {

        if (prompt == null || prompt.isBlank()) {
            return AITaskType.SIMPLE;
        }

        String routerPrompt =
                """
                Classify the user's request into exactly ONE task type.

                Return ONLY one of these values:

                SIMPLE
                PROJECT_QA
                CODE_EDIT
                PROJECT_ERROR_FIX
                MEDIUM
                HARD
                VISION
                DOCUMENT

                IMPORTANT RULES:

                PROJECT_QA:
                Use this when the user is asking about an existing
                project, its code, architecture, files, classes,
                methods, dependencies, behavior, flow, database
                interaction, or implementation details.

                Examples:
                - What does this service do?
                - Explain the flow from controller to repository.
                - Which repository does this class use?
                - How does this project work?

                CODE_EDIT:
                Use this ONLY when the user explicitly asks to
                modify, create, delete, rename, replace, refactor,
                implement, repair, or change project code/files.

                Examples:
                - Change this method.
                - Add a login endpoint.
                - Delete this file.
                - Rename this class.
                - Modify the controller.

                PROJECT_ERROR_FIX:
                Use this when the user explicitly asks to diagnose
                or fix project/build/compiler/runtime errors,
                especially when the request means fixing project
                errors rather than explaining them.

                Examples:
                - Fix all project errors.
                - Repair the build.
                - Fix compiler errors.
                - Debug and repair the project.

                IMPORTANT DISTINCTION:

                Asking about what a code operation does is PROJECT_QA,
                not CODE_EDIT.

                Example:
                "How does deleting a student work?"
                -> PROJECT_QA

                Example:
                "Delete the student method."
                -> CODE_EDIT

                The user's language does NOT determine the task type.
                Understand the meaning of the request regardless of
                language or writing system.

                Do not return explanations.
                Do not return markdown.
                Do not return multiple values.

                USER REQUEST:
                %s
                """.formatted(prompt);

        List<Content> contents =
                List.of(
                        new Content(
                                "user",
                                List.of(
                                        new Part(routerPrompt)
                                )
                        )
                );

        // ==========================================
        // 1. GROQ
        // ==========================================

        try {

            System.out.println(
                    "===================================="
            );
            System.out.println(
                    "AI TASK ROUTER -> GROQ"
            );
            System.out.println(
                    "===================================="
            );

            String response =
                    groqService.generateResponse(
                            routerPrompt
                    );

            System.out.println(
                    "AI TASK ROUTER GROQ SUCCESS"
            );

            return parseTaskType(response);

        } catch (Exception groqException) {

            System.out.println(
                    "AI TASK ROUTER GROQ FAILED = "
                            + groqException.getMessage()
            );

            System.out.println(
                    "AI TASK ROUTER -> OPENROUTER"
            );
        }

        // ==========================================
        // 2. OPENROUTER
        // ==========================================

        try {

            System.out.println(
                    "===================================="
            );
            System.out.println(
                    "AI TASK ROUTER -> OPENROUTER"
            );
            System.out.println(
                    "===================================="
            );

            String response =
                    openRouterProvider.generateResponse(
                            contents
                    );

            System.out.println(
                    "AI TASK ROUTER OPENROUTER SUCCESS"
            );

            return parseTaskType(response);

        } catch (Exception openRouterException) {

            System.out.println(
                    "AI TASK ROUTER OPENROUTER FAILED = "
                            + openRouterException.getMessage()
            );

            System.out.println(
                    "AI TASK ROUTER -> GEMINI"
            );
        }

        // ==========================================
        // 3. GEMINI
        // ==========================================

        try {

            System.out.println(
                    "===================================="
            );
            System.out.println(
                    "AI TASK ROUTER -> GEMINI"
            );
            System.out.println(
                    "===================================="
            );

            String response =
                    geminiProvider.generateResponse(
                            contents
                    );

            System.out.println(
                    "AI TASK ROUTER GEMINI SUCCESS"
            );

            return parseTaskType(response);

        } catch (Exception geminiException) {

            System.out.println(
                    "AI TASK ROUTER GEMINI FAILED = "
                            + geminiException.getMessage()
            );

            System.out.println(
                    "AI TASK ROUTER ALL PROVIDERS FAILED"
            );

            /*
             * Keep the existing safe project fallback.
             * This prevents a project-context request from
             * accidentally becoming SIMPLE when the classifier
             * providers are unavailable.
             */
            return AITaskType.PROJECT_QA;
        }
    }

    private AITaskType parseTaskType(
            String response
    ) {

        if (response == null || response.isBlank()) {
            return AITaskType.SIMPLE;
        }

        String value =
                response
                        .trim()
                        .toUpperCase();

        try {

            return AITaskType.valueOf(
                    value
            );

        } catch (IllegalArgumentException exception) {

            System.out.println(
                    "AI TASK ROUTER INVALID RESPONSE = "
                            + response
            );

            return AITaskType.SIMPLE;
        }
    }
}