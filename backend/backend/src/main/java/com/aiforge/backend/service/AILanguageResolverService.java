package com.aiforge.backend.service;

import com.aiforge.backend.ai.provider.AIProviderManager;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.Locale;
import com.aiforge.backend.ai.Part;

import com.aiforge.backend.ai.Content;

@Service
public class AILanguageResolverService {

    private final AIProviderManager aiProviderManager;

    public AILanguageResolverService(
            AIProviderManager aiProviderManager
    ) {
        this.aiProviderManager =
                aiProviderManager;
    }

    public LanguageResolution resolve(
            String userMessage
    ) {

        if (userMessage == null
                || userMessage.isBlank()) {

            return new LanguageResolution(
                    "unknown",
                    "unknown",
                    "natural",
                    0.0,
                    "none",
                    "none",
                    0.0
            );
        }

        String prompt =
                """
                Analyze the user's message for response-language preference.
        
                Return ONLY this exact format:
                LANGUAGE=<language>
                SCRIPT=<script>
                STYLE=<style>
                REQUESTED_LANGUAGE=<requested response language or none>
                REQUESTED_SCRIPT=<requested response script or none>
                REQUESTED_CONFIDENCE=<number between 0 and 1>
                CONFIDENCE=<number between 0 and 1>
        
                Rules:
                - LANGUAGE is the language the user is currently writing in.
                - SCRIPT is the script currently used by the user.
                - STYLE describes the writing style.
        
                - REQUESTED_LANGUAGE is the language the AI should use
                  for the response when the user explicitly requests one.
        
                - REQUESTED_SCRIPT is the normal writing script for
                  REQUESTED_LANGUAGE, unless the user explicitly requests
                  a different script.
        
                - If the user explicitly specifies a response script,
                  use that script.
        
                - If the user specifies only a response language,
                  infer the normal standard writing script of that language.
        
                - Do NOT copy the script of the user's current message
                  into REQUESTED_SCRIPT when the user requested another
                  language.
        
                - Example:
                  If the user writes in Latin characters but asks
                  for Japanese, REQUESTED_LANGUAGE should be japanese
                  and REQUESTED_SCRIPT should be japanese.
        
                - Detect languages and scripts dynamically.
                  Do not restrict detection to a predefined language list.
        
                - Detect any natural language, including languages
                  not listed in these instructions.
        
                - If the user does not explicitly request a response
                  language, return REQUESTED_LANGUAGE=none.
        
                - If the user does not explicitly request a response
                  script, return REQUESTED_SCRIPT=none.
        
                - REQUESTED_CONFIDENCE represents confidence that the
                  user explicitly requested that response language/script.
        
                - CONFIDENCE represents confidence in LANGUAGE, SCRIPT,
                  and STYLE detection of the current message.
        
                - Do not answer the user's question.
        
                - Do not explain your decision.
        
                - Do not add markdown.
        
                USER MESSAGE:
                %s
                """.formatted(userMessage);
        try {

            String response =
                    aiProviderManager.generateResponse(
                            List.of(
                                    new Content(
                                            "user",
                                            List.of(
                                                    new Part(prompt)
                                            )
                                    )
                            )
                    );

            return parseResponse(
                    response
            );

        } catch (Exception exception) {

            System.out.println(
                    "AI LANGUAGE RESOLVER FAILED = "
                            + exception.getMessage()
            );

            return new LanguageResolution(
                    "unknown",
                    "unknown",
                    "natural",
                    0.0,
                    "none",
                    "none",
                    0.0
            );
        }
    }

    private LanguageResolution parseResponse(
            String response
    ) {

        if (response == null
                || response.isBlank()) {

            return new LanguageResolution(
                    "unknown",
                    "unknown",
                    "natural",
                    0.0,
                    "none",
                    "none",
                    0.0
            );
        }

        String language =
                extractValue(
                        response,
                        "LANGUAGE="
                );

        String script =
                extractValue(
                        response,
                        "SCRIPT="
                );

        String style =
                extractValue(
                        response,
                        "STYLE="
                );

        String confidenceText =
                extractValue(
                        response,
                        "CONFIDENCE="
                );

        String requestedLanguage =
                extractValue(
                        response,
                        "REQUESTED_LANGUAGE="
                );

        String requestedScript =
                extractValue(
                        response,
                        "REQUESTED_SCRIPT="
                );

        double requestedConfidence = 0.0;

        String requestedConfidenceText =
                extractValue(
                        response,
                        "REQUESTED_CONFIDENCE="
                );

        try {

            requestedConfidence =
                    Double.parseDouble(
                            requestedConfidenceText
                    );

        } catch (NumberFormatException ignored) {
        }

        double confidence = 0.0;

        try {

            confidence =
                    Double.parseDouble(
                            confidenceText
                    );

        } catch (NumberFormatException ignored) {
        }

        confidence =
                Math.max(
                        0.0,
                        Math.min(
                                1.0,
                                confidence
                        )
                );

        return new LanguageResolution(
                normalize(language),
                normalize(script),
                normalize(style),
                confidence,
                normalize(requestedLanguage),
                normalize(requestedScript),
                requestedConfidence
        );
    }

    private String extractValue(
            String response,
            String prefix
    ) {

        String[] lines =
                response.split("\\R");

        for (String line : lines) {

            String trimmed =
                    line.trim();

            if (
                    trimmed
                            .toUpperCase(Locale.ROOT)
                            .startsWith(
                                    prefix
                            )
            ) {

                String value =
                        trimmed.substring(
                                prefix.length()
                        ).trim();

                return value;
            }
        }

        return "";
    }

    private String normalize(
            String value
    ) {

        if (value == null
                || value.isBlank()) {

            return "unknown";
        }

        return value
                .trim()
                .toLowerCase(Locale.ROOT);
    }

    public static class LanguageResolution {

        private final String language;
        private final String script;
        private final String style;
        private final double confidence;
        private final String requestedLanguage;
        private final String requestedScript;
        private final double requestedConfidence;

        public LanguageResolution(
                String language,
                String script,
                String style,
                double confidence,
                String requestedLanguage,
                String requestedScript,
                double requestedConfidence
        ) {

            this.language = language;
            this.script = script;
            this.style = style;
            this.confidence = confidence;
            this.requestedLanguage =
                    requestedLanguage;

            this.requestedScript =
                    requestedScript;

            this.requestedConfidence =
                    requestedConfidence;
        }

        public String getLanguage() {
            return language;
        }

        public String getScript() {
            return script;
        }

        public String getStyle() {
            return style;
        }

        public double getConfidence() {
            return confidence;
        }
        public String getRequestedLanguage() {
            return requestedLanguage;
        }

        public String getRequestedScript() {
            return requestedScript;
        }

        public double getRequestedConfidence() {
            return requestedConfidence;
        }
    }
}