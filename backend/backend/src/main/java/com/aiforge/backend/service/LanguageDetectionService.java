package com.aiforge.backend.service;

import org.springframework.stereotype.Service;

import java.util.Locale;

@Service
public class LanguageDetectionService {

    public LanguageDetectionResult detect(
            String text
    ) {

        if (text == null || text.isBlank()) {

            return new LanguageDetectionResult(
                    "unknown",
                    "unknown",
                    "neutral",
                    0.0
            );
        }

        String input =
                text.trim();

        int latinCount = 0;
        int devanagariCount = 0;
        int gujaratiCount = 0;
        int bengaliCount = 0;
        int gurmukhiCount = 0;
        int tamilCount = 0;
        int teluguCount = 0;
        int kannadaCount = 0;
        int malayalamCount = 0;
        int arabicCount = 0;

        int letterCount = 0;

        for (char c : input.toCharArray()) {

            if (!Character.isLetter(c)) {
                continue;
            }

            letterCount++;

            Character.UnicodeBlock block =
                    Character.UnicodeBlock.of(c);

            if (
                    block == Character.UnicodeBlock.DEVANAGARI
            ) {
                devanagariCount++;

            } else if (
                    block == Character.UnicodeBlock.GUJARATI
            ) {
                gujaratiCount++;

            } else if (
                    block == Character.UnicodeBlock.BENGALI
            ) {
                bengaliCount++;

            } else if (
                    block == Character.UnicodeBlock.GURMUKHI
            ) {
                gurmukhiCount++;

            } else if (
                    block == Character.UnicodeBlock.TAMIL
            ) {
                tamilCount++;

            } else if (
                    block == Character.UnicodeBlock.TELUGU
            ) {
                teluguCount++;

            } else if (
                    block == Character.UnicodeBlock.KANNADA
            ) {
                kannadaCount++;

            } else if (
                    block == Character.UnicodeBlock.MALAYALAM
            ) {
                malayalamCount++;

            } else if (
                    block == Character.UnicodeBlock.ARABIC
            ) {
                arabicCount++;

            } else if (
                    block == Character.UnicodeBlock.BASIC_LATIN
                            || block == Character.UnicodeBlock.LATIN_1_SUPPLEMENT
                            || block == Character.UnicodeBlock.LATIN_EXTENDED_A
                            || block == Character.UnicodeBlock.LATIN_EXTENDED_B
            ) {
                latinCount++;
            }
        }

        if (letterCount == 0) {

            return new LanguageDetectionResult(
                    "unknown",
                    "unknown",
                    "neutral",
                    0.0
            );
        }

        int strongestScriptCount =
                Math.max(
                        latinCount,
                        Math.max(
                                devanagariCount,
                                Math.max(
                                        gujaratiCount,
                                        Math.max(
                                                bengaliCount,
                                                Math.max(
                                                        gurmukhiCount,
                                                        Math.max(
                                                                tamilCount,
                                                                Math.max(
                                                                        teluguCount,
                                                                        Math.max(
                                                                                kannadaCount,
                                                                                Math.max(
                                                                                        malayalamCount,
                                                                                        arabicCount
                                                                                )
                                                                        )
                                                                )
                                                        )
                                                )
                                        )
                                )
                        )
                );

        double confidence =
                (double) strongestScriptCount
                        / letterCount;

        String script =
                detectScript(
                        latinCount,
                        devanagariCount,
                        gujaratiCount,
                        bengaliCount,
                        gurmukhiCount,
                        tamilCount,
                        teluguCount,
                        kannadaCount,
                        malayalamCount,
                        arabicCount
                );

        String language =
                detectLanguage(
                        input,
                        script
                );

        String style =
                detectStyle(
                        input,
                        language,
                        script
                );

        return new LanguageDetectionResult(
                language,
                script,
                style,
                confidence
        );
    }

    private String detectScript(
            int latinCount,
            int devanagariCount,
            int gujaratiCount,
            int bengaliCount,
            int gurmukhiCount,
            int tamilCount,
            int teluguCount,
            int kannadaCount,
            int malayalamCount,
            int arabicCount
    ) {

        int max =
                Math.max(
                        latinCount,
                        Math.max(
                                devanagariCount,
                                Math.max(
                                        gujaratiCount,
                                        Math.max(
                                                bengaliCount,
                                                Math.max(
                                                        gurmukhiCount,
                                                        Math.max(
                                                                tamilCount,
                                                                Math.max(
                                                                        teluguCount,
                                                                        Math.max(
                                                                                kannadaCount,
                                                                                Math.max(
                                                                                        malayalamCount,
                                                                                        arabicCount
                                                                                )
                                                                        )
                                                                )
                                                        )
                                                )
                                        )
                                )
                        )
                );

        if (max == 0) {
            return "unknown";
        }

        if (latinCount == max) {
            return "latin";
        }

        if (devanagariCount == max) {
            return "devanagari";
        }

        if (gujaratiCount == max) {
            return "gujarati";
        }

        if (bengaliCount == max) {
            return "bengali";
        }

        if (gurmukhiCount == max) {
            return "gurmukhi";
        }

        if (tamilCount == max) {
            return "tamil";
        }

        if (teluguCount == max) {
            return "telugu";
        }

        if (kannadaCount == max) {
            return "kannada";
        }

        if (malayalamCount == max) {
            return "malayalam";
        }

        if (arabicCount == max) {
            return "arabic";
        }

        return "unknown";
    }

    private String detectLanguage(
            String text,
            String script
    ) {

        String lower =
                text.toLowerCase(Locale.ROOT);

        if ("gujarati".equals(script)) {
            return "gujarati";
        }

        if ("bengali".equals(script)) {
            return "bengali";
        }

        if ("gurmukhi".equals(script)) {
            return "punjabi";
        }

        if ("tamil".equals(script)) {
            return "tamil";
        }

        if ("telugu".equals(script)) {
            return "telugu";
        }

        if ("kannada".equals(script)) {
            return "kannada";
        }

        if ("malayalam".equals(script)) {
            return "malayalam";
        }

        if ("arabic".equals(script)) {
            return "arabic_or_urdu";
        }

        if ("devanagari".equals(script)) {

            if (
                    containsAny(
                            lower,
                            "hai",
                            "ho",
                            "kya",
                            "kaise",
                            "kyu",
                            "bhai",
                            "mujhe",
                            "mera",
                            "meri",
                            "mein",
                            "karna",
                            "karo",
                            "chahiye"
                    )
            ) {
                return "hindi";
            }

            return "hindi";
        }

        if ("latin".equals(script)) {

            boolean hasHindiPattern =
                    containsAny(
                            lower,
                            "hai",
                            "haan",
                            "bhai",
                            "mujhe",
                            "mera",
                            "meri",
                            "mein",
                            "me",
                            "kaise",
                            "kya",
                            "kyu",
                            "kyon",
                            "karna",
                            "karo",
                            "chahiye",
                            "wala",
                            "wali",
                            "nahi",
                            "nahin",
                            "acha",
                            "accha",
                            "abhi",
                            "batao",
                            "samjha",
                            "samjho"
                    );

            if (hasHindiPattern) {
                return "hindi";
            }

            return "english";
        }

        return "unknown";
    }

    private String detectStyle(
            String text,
            String language,
            String script
    ) {

        String lower =
                text.toLowerCase(Locale.ROOT);

        boolean hasHindiWords =
                containsAny(
                        lower,
                        "hai",
                        "haan",
                        "bhai",
                        "mujhe",
                        "mera",
                        "meri",
                        "mein",
                        "kaise",
                        "kya",
                        "kyu",
                        "karna",
                        "karo",
                        "batao",
                        "nahi",
                        "abhi"
                );

        boolean hasEnglishWords =
                containsAny(
                        lower,
                        "the",
                        "this",
                        "that",
                        "what",
                        "how",
                        "why",
                        "please",
                        "explain",
                        "project",
                        "code",
                        "database",
                        "service",
                        "class"
                );

        if (
                "hindi".equals(language)
                        && "latin".equals(script)
        ) {

            if (
                    hasHindiWords
                            && hasEnglishWords
            ) {
                return "hinglish";
            }

            return "roman_hindi";
        }

        if (
                hasHindiWords
                        && hasEnglishWords
        ) {
            return "mixed";
        }

        return "natural";
    }

    private boolean containsAny(
            String text,
            String... words
    ) {

        for (String word : words) {

            if (text.contains(word)) {
                return true;
            }
        }

        return false;
    }

    public static class LanguageDetectionResult {

        private final String language;
        private final String script;
        private final String style;
        private final double confidence;

        public LanguageDetectionResult(
                String language,
                String script,
                String style,
                double confidence
        ) {

            this.language = language;
            this.script = script;
            this.style = style;
            this.confidence = confidence;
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
    }
}