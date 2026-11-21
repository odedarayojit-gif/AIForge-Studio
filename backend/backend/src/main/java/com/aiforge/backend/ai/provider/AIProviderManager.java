package com.aiforge.backend.ai.provider;

import com.aiforge.backend.ai.Content;
import com.aiforge.backend.ai.router.AITaskRouter;
import com.aiforge.backend.ai.router.AITaskType;
import com.aiforge.backend.service.CohereService;
import com.aiforge.backend.service.GroqService;
import com.aiforge.backend.service.NvidiaService;
import com.aiforge.backend.service.OllamaService;
import com.aiforge.backend.service.XKiroService;
import org.springframework.stereotype.Service;
import org.springframework.web.reactive.function.client.WebClientResponseException;

import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

@Service
public class AIProviderManager {

    private static final long PROVIDER_COOLDOWN_MILLIS =
            60L * 60L * 1000L;

    private static final Pattern PROVIDER_RETRY_DELAY_PATTERN =
            Pattern.compile(
                    "(?i)(?:try again in|retry after)\\s*"
                            + "(\\d+(?:\\.\\d+)?)\\s*"
                            + "(ms|milliseconds|s|sec|seconds?|m|minutes?)\\b"
            );

    private final GeminiProvider geminiProvider;
    private final OpenRouterProvider openRouterProvider;
    private final GroqService groqService;
    private final NvidiaService nvidiaService;
    private final OllamaService ollamaService;
    private final XKiroService xKiroService;
    private final CohereService cohereService;
    private final AITaskRouter aiTaskRouter;

    private final Map<String, Long> providerCooldownUntil =
            new ConcurrentHashMap<>();


    public AIProviderManager(
            GeminiProvider geminiProvider,
            OpenRouterProvider openRouterProvider,
            GroqService groqService,
            NvidiaService nvidiaService,
            OllamaService ollamaService,
            XKiroService xKiroService,
            CohereService cohereService,
            AITaskRouter aiTaskRouter
    ) {

        this.geminiProvider =
                geminiProvider;

        this.openRouterProvider =
                openRouterProvider;

        this.groqService =
                groqService;

        this.nvidiaService =
                nvidiaService;

        this.ollamaService =
                ollamaService;

        this.xKiroService =
                xKiroService;

        this.cohereService =
                cohereService;

        this.aiTaskRouter =
                aiTaskRouter;
    }


    // =========================================================
    // TASK CLASSIFICATION / ROUTING
    //
    // ORDER:
    // OpenRouter -> Groq -> NVIDIA -> Gemini -> xKiro -> Cohere
    // =========================================================

    public String generateRoutingResponse(
            List<Content> contents
    ) {

        if (
                contents == null
                        || contents.isEmpty()
        ) {

            return "SIMPLE";
        }


        // =====================================================
        // 1. OPENROUTER
        // =====================================================

        if (
                isProviderAvailable(
                        "OPENROUTER"
                )
        ) {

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

                clearProviderCooldown(
                        "OPENROUTER"
                );

                System.out.println(
                        "AI TASK ROUTER OPENROUTER SUCCESS"
                );

                return response;

            } catch (Exception openRouterException) {

                handleProviderFailure(
                        "OPENROUTER",
                        openRouterException
                );

                System.out.println(
                        "AI TASK ROUTER OPENROUTER FAILED = "
                                + openRouterException.getMessage()
                );

                System.out.println(
                        "AI TASK ROUTER -> GROQ"
                );
            }

        } else {

            System.out.println(
                    "AI TASK ROUTER OPENROUTER SKIPPED -> COOLDOWN"
            );
        }


        // =====================================================
        // 2. GROQ
        // =====================================================

        if (
                isProviderAvailable(
                        "GROQ"
                )
        ) {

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

                String prompt =
                        extractPromptFromContents(
                                contents
                        );

                String response =
                        groqService.generateResponse(
                                prompt
                        );

                clearProviderCooldown(
                        "GROQ"
                );

                System.out.println(
                        "AI TASK ROUTER GROQ SUCCESS"
                );

                return response;

            } catch (Exception groqException) {

                handleProviderFailure(
                        "GROQ",
                        groqException
                );

                System.out.println(
                        "AI TASK ROUTER GROQ FAILED = "
                                + groqException.getMessage()
                );

                System.out.println(
                        "AI TASK ROUTER -> NVIDIA"
                );
            }

        } else {

            System.out.println(
                    "AI TASK ROUTER GROQ SKIPPED -> COOLDOWN"
            );
        }


        // =====================================================
        // 3. NVIDIA
        // =====================================================

        if (
                isProviderAvailable(
                        "NVIDIA"
                )
        ) {

            try {

                System.out.println(
                        "===================================="
                );

                System.out.println(
                        "AI TASK ROUTER -> NVIDIA"
                );

                System.out.println(
                        "MODEL = "
                                + nvidiaService.getModel()
                );

                System.out.println(
                        "===================================="
                );

                String prompt =
                        extractPromptFromContents(
                                contents
                        );

                String response =
                        nvidiaService.generateResponse(
                                prompt
                        );

                clearProviderCooldown(
                        "NVIDIA"
                );

                System.out.println(
                        "AI TASK ROUTER NVIDIA SUCCESS"
                );

                return response;

            } catch (Exception nvidiaException) {

                handleProviderFailure(
                        "NVIDIA",
                        nvidiaException
                );

                System.out.println(
                        "AI TASK ROUTER NVIDIA FAILED = "
                                + nvidiaException.getMessage()
                );

                System.out.println(
                        "AI TASK ROUTER -> GEMINI"
                );
            }

        } else {

            System.out.println(
                    "AI TASK ROUTER NVIDIA SKIPPED -> COOLDOWN"
            );
        }


        // =====================================================
        // 4. GEMINI
        // =====================================================

        if (
                isProviderAvailable(
                        "GEMINI"
                )
        ) {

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

                clearProviderCooldown(
                        "GEMINI"
                );

                System.out.println(
                        "AI TASK ROUTER GEMINI SUCCESS"
                );

                return response;

            } catch (Exception geminiException) {

                handleProviderFailure(
                        "GEMINI",
                        geminiException
                );

                System.out.println(
                        "AI TASK ROUTER GEMINI FAILED = "
                                + geminiException.getMessage()
                );

                System.out.println(
                        "AI TASK ROUTER -> XKIRO"
                );
            }

        } else {

            System.out.println(
                    "AI TASK ROUTER GEMINI SKIPPED -> COOLDOWN"
            );
        }


        // =====================================================
        // 5. XKIRO
        // =====================================================

        if (
                isProviderAvailable(
                        "XKIRO"
                )
        ) {

            try {

                System.out.println(
                        "===================================="
                );

                System.out.println(
                        "AI TASK ROUTER -> XKIRO"
                );

                System.out.println(
                        "MODEL = "
                                + xKiroService.getModel()
                );

                System.out.println(
                        "===================================="
                );

                String prompt =
                        extractPromptFromContents(
                                contents
                        );

                String response =
                        xKiroService.generateResponse(
                                prompt
                        );

                clearProviderCooldown(
                        "XKIRO"
                );

                System.out.println(
                        "AI TASK ROUTER XKIRO SUCCESS"
                );

                return response;

            } catch (Exception xKiroException) {

                handleProviderFailure(
                        "XKIRO",
                        xKiroException
                );

                System.out.println(
                        "AI TASK ROUTER XKIRO FAILED = "
                                + xKiroException.getMessage()
                );

                System.out.println(
                        "AI TASK ROUTER -> COHERE"
                );
            }

        } else {

            System.out.println(
                    "AI TASK ROUTER XKIRO SKIPPED -> COOLDOWN"
            );
        }


        // =====================================================
        // 6. COHERE
        // =====================================================

        if (
                isProviderAvailable(
                        "COHERE"
                )
        ) {

            try {

                System.out.println(
                        "===================================="
                );

                System.out.println(
                        "AI TASK ROUTER -> COHERE"
                );

                System.out.println(
                        "===================================="
                );

                String prompt =
                        extractPromptFromContents(
                                contents
                        );

                String response =
                        cohereService.generateResponse(
                                prompt
                        );

                clearProviderCooldown(
                        "COHERE"
                );

                System.out.println(
                        "AI TASK ROUTER COHERE SUCCESS"
                );

                return response;

            } catch (Exception cohereException) {

                handleProviderFailure(
                        "COHERE",
                        cohereException
                );

                System.out.println(
                        "AI TASK ROUTER COHERE FAILED = "
                                + cohereException.getMessage()
                );

                throw new RuntimeException(
                        "AI task routing providers are unavailable.",
                        cohereException
                );
            }

        } else {

            throw new RuntimeException(
                    "AI task routing providers are unavailable."
            );
        }
    }


    // =========================================================
    // NORMAL RESPONSE
    // =========================================================

    public String generateResponse(
            List<Content> contents
    ) {

        return generateResponse(
                contents,
                null
        );
    }


    // =========================================================
    // MAIN AI RESPONSE
    //
    // ORDER:
    // OpenRouter -> Groq -> NVIDIA -> Gemini -> xKiro -> Cohere
    // =========================================================

    public String generateResponse(
            List<Content> contents,
            AITaskType providedTaskType
    ) {

        StringBuilder userPromptBuilder =
                new StringBuilder();

        if (contents != null) {

            for (Content content : contents) {

                if (
                        content == null
                                || content.getParts() == null
                ) {

                    continue;
                }

                for (var part : content.getParts()) {

                    if (
                            part != null
                                    && part.getText() != null
                    ) {

                        userPromptBuilder
                                .append(part.getText())
                                .append("\n");
                    }
                }
            }
        }

        String fullRouterPrompt =
                userPromptBuilder.toString();

        String routerPrompt =
                extractUserRequest(
                        fullRouterPrompt
                );

        AITaskType taskType =
                providedTaskType;

        if (taskType == null) {

            taskType =
                    aiTaskRouter.classify(
                            routerPrompt
                    );
        }


        // =====================================================
        // SIMPLE + ACTUAL PROJECT FILE REFERENCE
        // -> PROJECT_QA
        // =====================================================

        if (
                taskType == AITaskType.SIMPLE
                        && (
                        containsActualProjectFileReference(
                                fullRouterPrompt,
                                routerPrompt
                        )
                                || fullRouterPrompt.contains(
                                "\nFILE:"
                        )
                )
        ) {

            taskType =
                    AITaskType.PROJECT_QA;
        }


        System.out.println(
                "AI TASK ROUTER -> "
                        + taskType
        );

        String response;


        // =====================================================
        // 1. OPENROUTER
        // =====================================================

        if (
                isProviderAvailable(
                        "OPENROUTER"
                )
        ) {

            try {

                System.out.println(
                        "===================================="
                );

                System.out.println(
                        "AI PROVIDER -> OPENROUTER"
                );

                System.out.println(
                        "===================================="
                );

                response =
                        openRouterProvider.generateResponse(
                                contents
                        );

                if (
                        !isValidCodeEditResponse(
                                response,
                                taskType
                        )
                ) {

                    throw new RuntimeException(
                            "OpenRouter returned an invalid Code Agent response."
                    );
                }

                clearProviderCooldown(
                        "OPENROUTER"
                );

                System.out.println(
                        "OPENROUTER PROVIDER SUCCESS"
                );

                return response;

            } catch (Exception openRouterException) {

                handleProviderFailure(
                        "OPENROUTER",
                        openRouterException
                );

                System.out.println(
                        "===================================="
                );

                System.out.println(
                        "OPENROUTER PROVIDER FAILED"
                );

                System.out.println(
                        "Reason: "
                                + openRouterException.getMessage()
                );

                System.out.println(
                        "SWITCHING TO GROQ..."
                );

                System.out.println(
                        "===================================="
                );
            }

        } else {

            System.out.println(
                    "OPENROUTER PROVIDER SKIPPED -> COOLDOWN"
            );
        }


        // =====================================================
        // 2. GROQ
        // =====================================================

        if (
                isProviderAvailable(
                        "GROQ"
                )
        ) {

            try {

                System.out.println(
                        "===================================="
                );

                System.out.println(
                        "AI PROVIDER -> GROQ"
                );

                System.out.println(
                        "===================================="
                );

                response =
                        groqService.generateFinalResponse(
                                fullRouterPrompt
                        );

                if (
                        !isValidCodeEditResponse(
                                response,
                                taskType
                        )
                ) {

                    throw new RuntimeException(
                            "Groq returned an invalid Code Agent response."
                    );
                }

                clearProviderCooldown(
                        "GROQ"
                );

                System.out.println(
                        "GROQ PROVIDER SUCCESS"
                );

                return response;

            } catch (Exception groqException) {

                handleProviderFailure(
                        "GROQ",
                        groqException
                );

                System.out.println(
                        "===================================="
                );

                System.out.println(
                        "GROQ PROVIDER FAILED"
                );

                System.out.println(
                        "Reason: "
                                + groqException.getMessage()
                );

                System.out.println(
                        "SWITCHING TO NVIDIA..."
                );

                System.out.println(
                        "===================================="
                );
            }

        } else {

            System.out.println(
                    "GROQ PROVIDER SKIPPED -> COOLDOWN"
            );
        }


        // =====================================================
        // 3. NVIDIA
        // =====================================================

        if (
                isProviderAvailable(
                        "NVIDIA"
                )
        ) {

            try {

                System.out.println(
                        "===================================="
                );

                System.out.println(
                        "AI PROVIDER -> NVIDIA"
                );

                System.out.println(
                        "MODEL = "
                                + nvidiaService.getModel()
                );

                System.out.println(
                        "===================================="
                );

                response =
                        nvidiaService.generateResponse(
                                fullRouterPrompt
                        );

                if (
                        !isValidCodeEditResponse(
                                response,
                                taskType
                        )
                ) {

                    throw new RuntimeException(
                            "NVIDIA returned an invalid Code Agent response."
                    );
                }

                clearProviderCooldown(
                        "NVIDIA"
                );

                System.out.println(
                        "NVIDIA PROVIDER SUCCESS"
                );

                return response;

            } catch (Exception nvidiaException) {

                handleProviderFailure(
                        "NVIDIA",
                        nvidiaException
                );

                System.out.println(
                        "===================================="
                );

                System.out.println(
                        "NVIDIA PROVIDER FAILED"
                );

                System.out.println(
                        "Reason: "
                                + nvidiaException.getMessage()
                );

                System.out.println(
                        "SWITCHING TO GEMINI..."
                );

                System.out.println(
                        "===================================="
                );
            }

        } else {

            System.out.println(
                    "NVIDIA PROVIDER SKIPPED -> COOLDOWN"
            );
        }


        // =====================================================
        // 4. GEMINI
        // =====================================================

        if (
                isProviderAvailable(
                        "GEMINI"
                )
        ) {

            try {

                System.out.println(
                        "===================================="
                );

                System.out.println(
                        "AI PROVIDER -> GEMINI"
                );

                System.out.println(
                        "===================================="
                );

                response =
                        geminiProvider.generateResponse(
                                contents
                        );

                if (
                        !isValidCodeEditResponse(
                                response,
                                taskType
                        )
                ) {

                    throw new RuntimeException(
                            "Gemini returned an invalid Code Agent response."
                    );
                }

                clearProviderCooldown(
                        "GEMINI"
                );

                System.out.println(
                        "GEMINI PROVIDER SUCCESS"
                );

                return response;

            } catch (Exception geminiException) {

                handleProviderFailure(
                        "GEMINI",
                        geminiException
                );

                System.out.println(
                        "===================================="
                );

                System.out.println(
                        "GEMINI PROVIDER FAILED"
                );

                System.out.println(
                        "Reason: "
                                + geminiException.getMessage()
                );

                System.out.println(
                        "SWITCHING TO XKIRO..."
                );

                System.out.println(
                        "===================================="
                );
            }

        } else {

            System.out.println(
                    "GEMINI PROVIDER SKIPPED -> COOLDOWN"
            );
        }


        // =====================================================
        // 5. XKIRO
        // =====================================================

        if (
                isProviderAvailable(
                        "XKIRO"
                )
        ) {

            try {

                System.out.println(
                        "===================================="
                );

                System.out.println(
                        "AI PROVIDER -> XKIRO"
                );

                System.out.println(
                        "MODEL = "
                                + xKiroService.getModel()
                );

                System.out.println(
                        "===================================="
                );

                response =
                        xKiroService.generateResponse(
                                fullRouterPrompt
                        );

                if (
                        !isValidCodeEditResponse(
                                response,
                                taskType
                        )
                ) {

                    throw new RuntimeException(
                            "xKiro returned an invalid Code Agent response."
                    );
                }

                clearProviderCooldown(
                        "XKIRO"
                );

                System.out.println(
                        "XKIRO PROVIDER SUCCESS"
                );

                return response;

            } catch (Exception xKiroException) {

                handleProviderFailure(
                        "XKIRO",
                        xKiroException
                );

                System.out.println(
                        "===================================="
                );

                System.out.println(
                        "XKIRO PROVIDER FAILED"
                );

                System.out.println(
                        "Reason: "
                                + xKiroException.getMessage()
                );

                System.out.println(
                        "SWITCHING TO COHERE..."
                );

                System.out.println(
                        "===================================="
                );
            }

        } else {

            System.out.println(
                    "XKIRO PROVIDER SKIPPED -> COOLDOWN"
            );
        }


        // =====================================================
        // 6. COHERE
        // =====================================================

        if (
                isProviderAvailable(
                        "COHERE"
                )
        ) {

            try {

                System.out.println(
                        "===================================="
                );

                System.out.println(
                        "AI PROVIDER -> COHERE"
                );

                System.out.println(
                        "===================================="
                );

                response =
                        cohereService.generateResponse(
                                fullRouterPrompt
                        );

                if (
                        !isValidCodeEditResponse(
                                response,
                                taskType
                        )
                ) {

                    throw new RuntimeException(
                            "Cohere returned an invalid Code Agent response."
                    );
                }

                clearProviderCooldown(
                        "COHERE"
                );

                System.out.println(
                        "COHERE PROVIDER SUCCESS"
                );

                return response;

            } catch (Exception cohereException) {

                handleProviderFailure(
                        "COHERE",
                        cohereException
                );

                System.out.println(
                        "===================================="
                );

                System.out.println(
                        "COHERE PROVIDER FAILED"
                );

                System.out.println(
                        "Reason: "
                                + cohereException.getMessage()
                );

                System.out.println(
                        "===================================="
                );

                throw new RuntimeException(
                        "All AI providers are currently unavailable.",
                        cohereException
                );
            }

        } else {

            throw new RuntimeException(
                    "All AI providers are currently unavailable."
            );
        }
    }


    // =========================================================
    // GEMINI CODE FALLBACK
    //
    // ORDER:
    // Gemini -> NVIDIA -> OpenRouter -> xKiro -> Cohere
    // =========================================================

    public String generateGeminiResponse(
            List<Content> contents
    ) {

        System.out.println(
                "===================================="
        );

        System.out.println(
                "AI PROVIDER -> GEMINI CODE FALLBACK"
        );

        System.out.println(
                "===================================="
        );


        // =====================================================
        // 1. GEMINI
        // =====================================================

        if (
                isProviderAvailable(
                        "GEMINI"
                )
        ) {

            try {

                String response =
                        geminiProvider.generateResponse(
                                contents
                        );

                clearProviderCooldown(
                        "GEMINI"
                );

                System.out.println(
                        "GEMINI CODE FALLBACK SUCCESS"
                );

                return response;

            } catch (Exception geminiException) {

                handleProviderFailure(
                        "GEMINI",
                        geminiException
                );

                System.out.println(
                        "GEMINI CODE FALLBACK FAILED"
                );

                System.out.println(
                        "Reason: "
                                + geminiException.getMessage()
                );

                System.out.println(
                        "SWITCHING CODE FALLBACK -> NVIDIA"
                );
            }

        } else {

            System.out.println(
                    "GEMINI CODE FALLBACK SKIPPED -> COOLDOWN"
            );
        }


        // =====================================================
        // 2. NVIDIA
        // =====================================================

        if (
                isProviderAvailable(
                        "NVIDIA"
                )
        ) {

            try {

                String prompt =
                        extractPromptFromContents(
                                contents
                        );

                String response =
                        nvidiaService.generateResponse(
                                prompt
                        );

                clearProviderCooldown(
                        "NVIDIA"
                );

                System.out.println(
                        "NVIDIA CODE FALLBACK SUCCESS"
                );

                return response;

            } catch (Exception nvidiaException) {

                handleProviderFailure(
                        "NVIDIA",
                        nvidiaException
                );

                System.out.println(
                        "NVIDIA CODE FALLBACK FAILED"
                );

                System.out.println(
                        "Reason: "
                                + nvidiaException.getMessage()
                );

                System.out.println(
                        "SWITCHING CODE FALLBACK -> OPENROUTER"
                );
            }

        } else {

            System.out.println(
                    "NVIDIA CODE FALLBACK SKIPPED -> COOLDOWN"
            );
        }


        // =====================================================
        // 3. OPENROUTER
        // =====================================================

        if (
                isProviderAvailable(
                        "OPENROUTER"
                )
        ) {

            try {

                String response =
                        openRouterProvider.generateResponse(
                                contents
                        );

                clearProviderCooldown(
                        "OPENROUTER"
                );

                System.out.println(
                        "OPENROUTER CODE FALLBACK SUCCESS"
                );

                return response;

            } catch (Exception openRouterException) {

                handleProviderFailure(
                        "OPENROUTER",
                        openRouterException
                );

                System.out.println(
                        "OPENROUTER CODE FALLBACK FAILED"
                );

                System.out.println(
                        "Reason: "
                                + openRouterException.getMessage()
                );

                System.out.println(
                        "SWITCHING CODE FALLBACK -> XKIRO"
                );
            }

        } else {

            System.out.println(
                    "OPENROUTER CODE FALLBACK SKIPPED -> COOLDOWN"
            );
        }


        // =====================================================
        // 4. XKIRO
        // =====================================================

        if (
                isProviderAvailable(
                        "XKIRO"
                )
        ) {

            try {

                String prompt =
                        extractPromptFromContents(
                                contents
                        );

                String response =
                        xKiroService.generateResponse(
                                prompt
                        );

                clearProviderCooldown(
                        "XKIRO"
                );

                System.out.println(
                        "XKIRO CODE FALLBACK SUCCESS"
                );

                return response;

            } catch (Exception xKiroException) {

                handleProviderFailure(
                        "XKIRO",
                        xKiroException
                );

                System.out.println(
                        "XKIRO CODE FALLBACK FAILED"
                );

                System.out.println(
                        "Reason: "
                                + xKiroException.getMessage()
                );

                System.out.println(
                        "SWITCHING CODE FALLBACK -> COHERE"
                );
            }

        } else {

            System.out.println(
                    "XKIRO CODE FALLBACK SKIPPED -> COOLDOWN"
            );
        }


        // =====================================================
        // 5. COHERE
        // =====================================================

        if (
                isProviderAvailable(
                        "COHERE"
                )
        ) {

            try {

                String prompt =
                        extractPromptFromContents(
                                contents
                        );

                String response =
                        cohereService.generateResponse(
                                prompt
                        );

                clearProviderCooldown(
                        "COHERE"
                );

                System.out.println(
                        "COHERE CODE FALLBACK SUCCESS"
                );

                return response;

            } catch (Exception cohereException) {

                handleProviderFailure(
                        "COHERE",
                        cohereException
                );

                System.out.println(
                        "COHERE CODE FALLBACK FAILED"
                );

                System.out.println(
                        "Reason: "
                                + cohereException.getMessage()
                );

                throw new RuntimeException(
                        "Gemini, NVIDIA, OpenRouter, xKiro and Cohere fallback providers are currently unavailable.",
                        cohereException
                );
            }

        } else {

            throw new RuntimeException(
                    "Gemini, NVIDIA, OpenRouter, xKiro and Cohere fallback providers are currently unavailable."
            );
        }
    }


    // =========================================================
    // PROVIDER COOLDOWN
    // =========================================================

    private boolean isProviderAvailable(
            String providerName
    ) {

        Long cooldownUntil =
                providerCooldownUntil.get(
                        providerName
                );

        if (cooldownUntil == null) {

            return true;
        }

        long now =
                System.currentTimeMillis();

        if (
                now >= cooldownUntil
        ) {

            providerCooldownUntil.remove(
                    providerName,
                    cooldownUntil
            );

            System.out.println(
                    "AI PROVIDER COOLDOWN EXPIRED -> "
                            + providerName
            );

            return true;
        }

        long remainingMillis =
                cooldownUntil - now;

        long remainingMinutes =
                Math.max(
                        1L,
                        (remainingMillis + 59999L)
                                / 60000L
                );

        System.out.println(
                "AI PROVIDER SKIPPED -> "
                        + providerName
                        + " | COOLDOWN REMAINING = "
                        + remainingMinutes
                        + " MINUTES"
        );

        return false;
    }


    private void markProviderCooldown(
            String providerName
    ) {

        long cooldownUntil =
                System.currentTimeMillis()
                        + PROVIDER_COOLDOWN_MILLIS;

        providerCooldownUntil.put(
                providerName,
                cooldownUntil
        );

        System.out.println(
                "AI PROVIDER COOLDOWN SET -> "
                        + providerName
                        + " | 60 MINUTES"
        );
    }


    private void clearProviderCooldown(
            String providerName
    ) {

        providerCooldownUntil.remove(
                providerName
        );
    }


    private void handleProviderFailure(
            String providerName,
            Exception exception
    ) {

        Long retryDelayMillis =
                extractProviderRetryDelayMillis(exception);

        if (retryDelayMillis != null) {

            markProviderCooldown(
                    providerName,
                    retryDelayMillis
            );

            return;
        }

        if (isQuotaOrRateLimitFailure(exception)) {
            markProviderCooldown(providerName);
        }
    }

    private Long extractProviderRetryDelayMillis(
            Throwable throwable
    ) {

        Throwable current = throwable;

        while (current != null) {

            if (current instanceof WebClientResponseException responseException) {

                String retryAfter =
                        responseException.getHeaders()
                                .getFirst("Retry-After");

                if (retryAfter != null) {

                    try {

                        double seconds =
                                Double.parseDouble(retryAfter.trim());

                        return Math.max(
                                1000L,
                                (long) Math.ceil(seconds * 1000.0) + 2000L
                        );

                    } catch (NumberFormatException ignored) {
                        // Check response body instead.
                    }
                }

                String responseBody =
                        responseException.getResponseBodyAsString();

                Long bodyDelay =
                        parseProviderRetryDelay(responseBody);

                if (bodyDelay != null) {
                    return bodyDelay;
                }
            }

            Long messageDelay =
                    parseProviderRetryDelay(current.getMessage());

            if (messageDelay != null) {
                return messageDelay;
            }

            current = current.getCause();
        }

        return null;
    }

    private Long parseProviderRetryDelay(String value) {

        if (value == null || value.isBlank()) {
            return null;
        }

        Matcher matcher =
                PROVIDER_RETRY_DELAY_PATTERN.matcher(value);

        if (!matcher.find()) {
            return null;
        }

        try {

            double amount =
                    Double.parseDouble(matcher.group(1));

            String unit =
                    matcher.group(2).toLowerCase(Locale.ROOT);

            double multiplier;

            if (unit.equals("ms") || unit.equals("millisecond")
                    || unit.equals("milliseconds")) {

                multiplier = 1.0;

            } else if (unit.equals("m") || unit.equals("minute")
                    || unit.equals("minutes")) {

                multiplier = 60_000.0;

            } else {

                multiplier = 1000.0;
            }

            return Math.max(
                    1000L,
                    (long) Math.ceil(amount * multiplier) + 2000L
            );

        } catch (NumberFormatException e) {
            return null;
        }
    }

    private void markProviderCooldown(
            String providerName,
            long cooldownMillis
    ) {

        long safeCooldown =
                Math.max(1000L, cooldownMillis);

        long cooldownUntil =
                System.currentTimeMillis() + safeCooldown;

        providerCooldownUntil.put(
                providerName,
                cooldownUntil
        );

        System.out.println(
                "AI PROVIDER COOLDOWN SET -> "
                        + providerName
                        + " | "
                        + ((safeCooldown + 999L) / 1000L)
                        + " SECONDS"
        );
    }

    private boolean isQuotaOrRateLimitFailure(
            Throwable throwable
    ) {

        Throwable current =
                throwable;

        while (current != null) {

            if (
                    current instanceof WebClientResponseException responseException
            ) {

                if (
                        responseException
                                .getStatusCode()
                                .value()
                                == 429
                ) {

                    return true;
                }
            }

            String message =
                    current.getMessage();

            if (
                    message != null
                            && !message.isBlank()
            ) {

                String normalized =
                        message
                                .toLowerCase(
                                        Locale.ROOT
                                );

                if (
                        normalized.contains("429")
                                || normalized.contains(
                                "too many requests"
                        )
                                || normalized.contains(
                                "rate limit"
                        )
                                || normalized.contains(
                                "rate_limit"
                        )
                                || normalized.contains(
                                "rate limited"
                        )
                                || normalized.contains(
                                "quota exceeded"
                        )
                                || normalized.contains(
                                "quota exhausted"
                        )
                                || normalized.contains(
                                "resource exhausted"
                        )
                                || normalized.contains(
                                "free-models-per-day"
                        )
                ) {

                    return true;
                }
            }

            current =
                    current.getCause();
        }

        return false;
    }


    // =========================================================
    // EXTRACT PROMPT
    // =========================================================

    private String extractPromptFromContents(
            List<Content> contents
    ) {

        if (
                contents == null
                        || contents.isEmpty()
        ) {

            return "";
        }

        StringBuilder builder =
                new StringBuilder();

        for (Content content : contents) {

            if (
                    content == null
                            || content.getParts() == null
            ) {

                continue;
            }

            for (var part : content.getParts()) {

                if (
                        part != null
                                && part.getText() != null
                ) {

                    builder
                            .append(part.getText())
                            .append("\n");
                }
            }
        }

        return builder
                .toString()
                .trim();
    }


    // =========================================================
    // EXTRACT USER REQUEST
    // =========================================================

    private String extractUserRequest(
            String fullPrompt
    ) {

        if (
                fullPrompt == null
                        || fullPrompt.isBlank()
        ) {

            return "";
        }

        int userRequestIndex =
                fullPrompt.lastIndexOf(
                        "USER REQUEST:"
                );

        if (userRequestIndex < 0) {

            return fullPrompt.trim();
        }

        String request =
                fullPrompt.substring(
                        userRequestIndex
                                + "USER REQUEST:".length()
                );

        int importantIndex =
                request.indexOf(
                        "IMPORTANT:"
                );

        if (importantIndex >= 0) {

            request =
                    request.substring(
                            0,
                            importantIndex
                    );
        }

        return request.trim();
    }


    // =========================================================
    // PROJECT FILE REFERENCE DETECTION
    // =========================================================

    private boolean containsActualProjectFileReference(
            String fullPrompt,
            String userRequest
    ) {

        if (
                fullPrompt == null
                        || fullPrompt.isBlank()
                        || userRequest == null
                        || userRequest.isBlank()
        ) {

            return false;
        }

        String normalizedRequest =
                normalizeForMatching(
                        userRequest
                );

        String[] lines =
                fullPrompt.split("\\R");

        for (String line : lines) {

            String trimmed =
                    line.trim();

            if (
                    !trimmed.startsWith(
                            "FILE:"
                    )
            ) {

                continue;
            }

            String filePath =
                    trimmed.substring(
                            "FILE:".length()
                    ).trim();

            String lowerFilePath =
                    filePath.toLowerCase(
                            Locale.ROOT
                    );

            if (
                    !lowerFilePath.endsWith(
                            ".java"
                    )
                            && !lowerFilePath.endsWith(
                            ".js"
                    )
                            && !lowerFilePath.endsWith(
                            ".jsx"
                    )
                            && !lowerFilePath.endsWith(
                            ".ts"
                    )
                            && !lowerFilePath.endsWith(
                            ".tsx"
                    )
                            && !lowerFilePath.endsWith(
                            ".py"
                    )
                            && !lowerFilePath.endsWith(
                            ".go"
                    )
                            && !lowerFilePath.endsWith(
                            ".cs"
                    )
                            && !lowerFilePath.endsWith(
                            ".cpp"
                    )
                            && !lowerFilePath.endsWith(
                            ".c"
                    )
            ) {

                continue;
            }

            String fileName =
                    filePath;

            int slashIndex =
                    Math.max(
                            fileName.lastIndexOf('/'),
                            fileName.lastIndexOf('\\')
                    );

            if (slashIndex >= 0) {

                fileName =
                        fileName.substring(
                                slashIndex + 1
                        );
            }

            String fileStem =
                    fileName;

            int dotIndex =
                    fileStem.lastIndexOf('.');

            if (dotIndex > 0) {

                fileStem =
                        fileStem.substring(
                                0,
                                dotIndex
                        );
            }

            String normalizedFileName =
                    normalizeForMatching(
                            fileName
                    );

            String normalizedFileStem =
                    normalizeForMatching(
                            fileStem
                    );

            if (
                    normalizedFileStem.length() >= 4
                            && normalizedRequest.contains(
                            normalizedFileStem
                    )
            ) {

                System.out.println(
                        "PROJECT FILE MATCH = "
                                + filePath
                );

                return true;
            }

            if (
                    normalizedFileName.length() >= 4
                            && normalizedRequest.contains(
                            normalizedFileName
                    )
            ) {

                System.out.println(
                        "PROJECT FILE MATCH = "
                                + filePath
                );

                return true;
            }
        }

        return false;
    }


    // =========================================================
    // VALIDATE CODE AGENT RESPONSE
    // =========================================================

    private boolean isValidCodeEditResponse(
            String response,
            AITaskType taskType
    ) {

        if (
                taskType != AITaskType.CODE_EDIT
                        && taskType != AITaskType.PROJECT_ERROR_FIX
        ) {

            return true;
        }

        if (
                response == null
                        || response.isBlank()
        ) {

            return false;
        }

        String normalized =
                response
                        .trim()
                        .toUpperCase(
                                Locale.ROOT
                        );

        boolean hasEditFile =
                normalized.contains(
                        "EDIT_FILE="
                );

        boolean hasCreateFile =
                normalized.contains(
                        "CREATE_FILE="
                );

        boolean hasContentStart =
                normalized.contains(
                        "<<<CONTENT"
                );

        boolean hasContentEnd =
                normalized.contains(
                        "CONTENT>>>"
                )
                        || normalized.contains(
                        ">>>"
                );

        if (
                taskType
                        == AITaskType.PROJECT_ERROR_FIX
        ) {

            return normalized.startsWith(
                    "ROOT_CAUSE="
            )
                    && hasEditFile
                    && hasContentStart
                    && hasContentEnd;
        }

        if (
                hasEditFile
                        || hasCreateFile
        ) {

            return hasContentStart;
        }

        return normalized.startsWith(
                "ROOT_CAUSE="
        )
                && normalized.contains(
                "END"
        );
    }


    // =========================================================
    // NORMALIZE MATCHING TEXT
    // =========================================================

    private String normalizeForMatching(
            String value
    ) {

        if (value == null) {

            return "";
        }

        return value
                .toLowerCase(
                        Locale.ROOT
                )
                .replaceAll(
                        "[^a-z0-9]",
                        ""
                );
    }
}