package com.aiforge.backend.service;

import com.aiforge.backend.entity.UserLanguageProfile;
import org.springframework.stereotype.Service;

@Service
public class LanguageDecisionService {

    private final UserLanguageProfileService userLanguageProfileService;
    private final AILanguageResolverService aiLanguageResolverService;
    private final LanguageDetectionService languageDetectionService;

    public LanguageDecisionService(
            UserLanguageProfileService userLanguageProfileService,
            AILanguageResolverService aiLanguageResolverService,
            LanguageDetectionService languageDetectionService
    ) {
        this.userLanguageProfileService =
                userLanguageProfileService;
        this.aiLanguageResolverService =
                aiLanguageResolverService;
        this.languageDetectionService =
                languageDetectionService;
    }


    public LanguageDecision decide(
            String currentMessage,
            String userEmail
    ) {

        UserLanguageProfile profile =
                userLanguageProfileService.getProfile(
                        userEmail
                );

        LanguageDetectionService.LanguageDetectionResult
                localResult =
                null;

        if (
                currentMessage != null
                        && !currentMessage.isBlank()
        ) {

            localResult =
                    languageDetectionService.detect(
                            currentMessage
                    );
        }


        /*
         * 0. Strong local detection
         */
        if (
                localResult != null
                        && localResult.getLanguage() != null
                        && !localResult.getLanguage().isBlank()
                        && !"unknown".equalsIgnoreCase(
                        localResult.getLanguage()
                )
                        && localResult.getConfidence() >= 0.80
                        && !hasExplicitLanguageRequest(currentMessage)
        ) {

            return new LanguageDecision(
                    localResult.getLanguage(),
                    localResult.getScript(),
                    localResult.getStyle(),
                    "current"
            );
        }

        // =====================================================
// SAVED LANGUAGE PREFERENCE FAST PATH
// =====================================================

        if (
                !hasExplicitLanguageRequest(currentMessage)
                        && profile != null
        ) {

            String preferredLanguage =
                    profile.getPreferredLanguage();

            if (
                    preferredLanguage != null
                            && !preferredLanguage.isBlank()
                            && !"unknown".equalsIgnoreCase(
                            preferredLanguage
                    )
            ) {

                System.out.println(
                        "LANGUAGE DECISION -> SAVED PROFILE"
                                + " | AI RESOLVER SKIPPED"
                );

                return new LanguageDecision(
                        preferredLanguage,
                        profile.getPreferredScript(),
                        profile.getPreferredStyle(),
                        "memory"
                );
            }
        }

        /*
         * 1. Explicit response-language request
         * or uncertain local detection.
         *
         * IMPORTANT:
         * Resolve only once per message.
         */

        if (currentMessage != null && !currentMessage.isBlank()) {

            AILanguageResolverService.LanguageResolution aiResult =
                    aiLanguageResolverService.resolve(currentMessage);

            if (aiResult != null) {

                String requestedLanguage =
                        aiResult.getRequestedLanguage();

                String requestedScript =
                        aiResult.getRequestedScript();

                double requestedConfidence =
                        aiResult.getRequestedConfidence();

                // Explicit language request

                if (
                        requestedLanguage != null
                                && !requestedLanguage.isBlank()
                                && !"none".equalsIgnoreCase(requestedLanguage)
                                && !"unknown".equalsIgnoreCase(requestedLanguage)
                                && requestedConfidence >= 0.80
                ) {

                    String finalScript =
                            requestedScript == null
                                    || requestedScript.isBlank()
                                    || "none".equalsIgnoreCase(requestedScript)
                                    ? aiResult.getScript()
                                    : requestedScript;

                    return new LanguageDecision(
                            requestedLanguage,
                            finalScript,
                            "natural",
                            "explicit_request"
                    );
                }

                // AI language detection fallback

                if (
                        aiResult.getLanguage() != null
                                && !aiResult.getLanguage().isBlank()
                                && !"unknown".equalsIgnoreCase(
                                aiResult.getLanguage()
                        )
                                && aiResult.getConfidence() >= 0.80
                ) {

                    return new LanguageDecision(
                            aiResult.getLanguage(),
                            aiResult.getScript(),
                            aiResult.getStyle(),
                            "ai"
                    );
                }
            }
        }

        /*
         * 3. AI resolver is also uncertain.
         * Use learned user preference.
         */
        if (profile != null) {

            String preferredLanguage =
                    profile.getPreferredLanguage();

            if (
                    preferredLanguage != null
                            && !preferredLanguage.isBlank()
                            && !"unknown".equalsIgnoreCase(
                            preferredLanguage
                    )
            ) {

                return new LanguageDecision(
                        preferredLanguage,
                        profile.getPreferredScript(),
                        profile.getPreferredStyle(),
                        "memory"
                );
            }
        }

        /*
         * 4. Final fallback
         */
        if (localResult != null) {

            return new LanguageDecision(
                    localResult.getLanguage(),
                    localResult.getScript(),
                    localResult.getStyle(),
                    "current_low_confidence"
            );
        }

        return new LanguageDecision(
                "unknown",
                "unknown",
                "natural",
                "unknown"
        );
    }

    public LanguageDecision decide(
            LanguageDetectionService.LanguageDetectionResult currentResult,
            String userEmail
    ) {

        UserLanguageProfile profile =
                userLanguageProfileService.getProfile(
                        userEmail
                );

        return buildDecision(
                currentResult,
                profile
        );
    }

    private boolean hasExplicitLanguageRequest(
            String message
    ) {

        if (message == null
                || message.isBlank()) {
            return false;
        }

        String q =
                message
                        .toLowerCase()
                        .replaceAll(
                                "\\s+",
                                " "
                        )
                        .trim();

        return q.contains("reply in ")
                || q.contains("respond in ")
                || q.contains("answer in ")
                || q.contains("speak in ")
                || q.contains("write in ")
                || q.contains("english me")
                || q.contains("english mein")
                || q.contains("hindi me")
                || q.contains("hindi mein")
                || q.contains("gujarati me")
                || q.contains("gujarati mein")
                || q.contains("roman hindi")
                || q.contains("devanagari")
                || q.contains("latin script")
                || q.contains("english language")
                || q.contains("hindi language")
                || q.contains("gujarati language");
    }

    private LanguageDecision buildDecision(
            LanguageDetectionService.LanguageDetectionResult currentResult,
            UserLanguageProfile profile
    ) {

        /*
         * 1. Strong local detection
         */
        if (currentResult != null) {

            String currentLanguage =
                    currentResult.getLanguage();

            String currentScript =
                    currentResult.getScript();

            String currentStyle =
                    currentResult.getStyle();

            double confidence =
                    currentResult.getConfidence();

            if (
                    currentLanguage != null
                            && !currentLanguage.isBlank()
                            && !"unknown".equalsIgnoreCase(
                            currentLanguage
                    )
                            && confidence >= 0.80
            ) {

                return new LanguageDecision(
                        currentLanguage,
                        currentScript,
                        currentStyle,
                        "current"
                );
            }
        }

        /*
         * 2. Local detector is uncertain.
         * AI resolver will be used by the overloaded
         * decision method that receives the original message.
         */

        /*
         * 3. Learned user preference
         */
        if (profile != null) {

            String preferredLanguage =
                    profile.getPreferredLanguage();

            if (
                    preferredLanguage != null
                            && !preferredLanguage.isBlank()
                            && !"unknown".equalsIgnoreCase(
                            preferredLanguage
                    )
            ) {

                String preferredScript =
                        profile.getPreferredScript();

                String preferredStyle =
                        profile.getPreferredStyle();

                return new LanguageDecision(
                        preferredLanguage,
                        preferredScript,
                        preferredStyle,
                        "memory"
                );
            }
        }

        /*
         * 4. Final fallback to local detection
         */
        if (currentResult != null) {

            return new LanguageDecision(
                    currentResult.getLanguage(),
                    currentResult.getScript(),
                    currentResult.getStyle(),
                    "current_low_confidence"
            );
        }

        return new LanguageDecision(
                "unknown",
                "unknown",
                "natural",
                "unknown"
        );
    }

    public static class LanguageDecision {

        private final String language;
        private final String script;
        private final String style;
        private final String source;

        public LanguageDecision(
                String language,
                String script,
                String style,
                String source
        ) {

            this.language = language;
            this.script = script;
            this.style = style;
            this.source = source;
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

        public String getSource() {
            return source;
        }
    }
}