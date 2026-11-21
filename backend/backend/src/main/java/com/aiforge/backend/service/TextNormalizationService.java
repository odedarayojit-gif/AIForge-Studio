package com.aiforge.backend.service;

import org.springframework.stereotype.Service;

import java.util.HashMap;
import java.util.Map;

@Service
public class TextNormalizationService {

    private static final Map<String, String> COMMON_NORMALIZATIONS =
            new HashMap<>();

    static {

        // Hinglish / Hindi typing variants
        COMMON_NORMALIZATIONS.put("kay", "kya");
        COMMON_NORMALIZATIONS.put("kia", "kya");
        COMMON_NORMALIZATIONS.put("kyaa", "kya");

        COMMON_NORMALIZATIONS.put("muje", "mujhe");
        COMMON_NORMALIZATIONS.put("mje", "mujhe");

        COMMON_NORMALIZATIONS.put("btao", "batao");
        COMMON_NORMALIZATIONS.put("btado", "batado");
        COMMON_NORMALIZATIONS.put("bataoo", "batao");

        COMMON_NORMALIZATIONS.put("krna", "karna");
        COMMON_NORMALIZATIONS.put("krdo", "kardo");
        COMMON_NORMALIZATIONS.put("kro", "karo");

        COMMON_NORMALIZATIONS.put("hme", "hume");
        COMMON_NORMALIZATIONS.put("hmko", "hume");

        COMMON_NORMALIZATIONS.put("he", "hai");
        COMMON_NORMALIZATIONS.put("h", "hai");

        // Selected document references
        COMMON_NORMALIZATIONS.put("dusre", "dusra");
        COMMON_NORMALIZATIONS.put("dusri", "dusra");
        COMMON_NORMALIZATIONS.put("doosra", "dusra");
        COMMON_NORMALIZATIONS.put("doosre", "dusra");
        COMMON_NORMALIZATIONS.put("doosri", "dusra");

        COMMON_NORMALIZATIONS.put("pehle", "pehla");
        COMMON_NORMALIZATIONS.put("pehli", "pehla");

        // Common English mistakes
        COMMON_NORMALIZATIONS.put("secnd", "second");
        COMMON_NORMALIZATIONS.put("secon", "second");

        COMMON_NORMALIZATIONS.put("summry", "summary");
        COMMON_NORMALIZATIONS.put("sumary", "summary");

        COMMON_NORMALIZATIONS.put("conclution", "conclusion");
        COMMON_NORMALIZATIONS.put("concluson", "conclusion");

        COMMON_NORMALIZATIONS.put("compar", "compare");
        COMMON_NORMALIZATIONS.put("comapre", "compare");

        COMMON_NORMALIZATIONS.put("explane", "explain");
        COMMON_NORMALIZATIONS.put("expalin", "explain");

        COMMON_NORMALIZATIONS.put("documnt", "document");
        COMMON_NORMALIZATIONS.put("docment", "document");

        COMMON_NORMALIZATIONS.put("simpl", "simple");
        COMMON_NORMALIZATIONS.put("smple", "simple");

        COMMON_NORMALIZATIONS.put("languge", "language");
        COMMON_NORMALIZATIONS.put("langauge", "language");
    }


    public String normalize(String text) {

        if (text == null || text.isBlank()) {
            return "";
        }

        String cleaned =
                text
                        .toLowerCase()
                        .replaceAll("[^a-z0-9\\s]", " ")
                        .replaceAll("\\s+", " ")
                        .trim();

        if (cleaned.isBlank()) {
            return "";
        }

        String[] words =
                cleaned.split("\\s+");

        StringBuilder result =
                new StringBuilder();

        for (String word : words) {

            String normalizedWord =
                    COMMON_NORMALIZATIONS
                            .getOrDefault(
                                    word,
                                    word
                            );

            if (!result.isEmpty()) {
                result.append(" ");
            }

            result.append(
                    normalizedWord
            );
        }

        return result.toString();
    }


    public boolean containsSimilarWord(
            String text,
            String target
    ) {

        String normalizedText =
                normalize(text);

        String normalizedTarget =
                normalize(target);

        if (normalizedTarget.isBlank()) {
            return false;
        }

        String[] words =
                normalizedText.split("\\s+");

        for (String word : words) {

            if (word.equals(normalizedTarget)) {
                return true;
            }

            if (isSimilar(
                    word,
                    normalizedTarget
            )) {

                return true;
            }
        }

        return false;
    }


    public boolean containsAnySimilar(
            String text,
            String... targets
    ) {

        for (String target : targets) {

            if (containsSimilarWord(
                    text,
                    target
            )) {

                return true;
            }
        }

        return false;
    }


    private boolean isSimilar(
            String word1,
            String word2
    ) {

        if (word1 == null
                || word2 == null) {

            return false;
        }

        word1 = word1.toLowerCase();
        word2 = word2.toLowerCase();

        if (word1.equals(word2)) {
            return true;
        }

        /*
         * 1-3 letter words ko generic fuzzy match nahi karenge.
         *
         * "kay" -> "kya" jaise important short words
         * COMMON_NORMALIZATIONS handle karega.
         *
         * Isse false matches kam rahenge.
         */
        if (word1.length() <= 3
                || word2.length() <= 3) {

            return false;
        }

        int distance =
                levenshteinDistance(
                        word1,
                        word2
                );

        int maxLength =
                Math.max(
                        word1.length(),
                        word2.length()
                );

        int allowedDistance;

        if (maxLength <= 6) {

            allowedDistance = 1;

        } else if (maxLength <= 10) {

            allowedDistance = 2;

        } else {

            allowedDistance = 3;
        }

        return distance <= allowedDistance;
    }


    private int levenshteinDistance(
            String first,
            String second
    ) {

        int[][] dp =
                new int[
                        first.length() + 1
                        ][
                        second.length() + 1
                        ];

        for (int i = 0;
             i <= first.length();
             i++) {

            dp[i][0] = i;
        }

        for (int j = 0;
             j <= second.length();
             j++) {

            dp[0][j] = j;
        }

        for (int i = 1;
             i <= first.length();
             i++) {

            for (int j = 1;
                 j <= second.length();
                 j++) {

                int cost =
                        first.charAt(i - 1)
                                == second.charAt(j - 1)
                                ? 0
                                : 1;

                dp[i][j] =
                        Math.min(
                                Math.min(
                                        dp[i - 1][j] + 1,
                                        dp[i][j - 1] + 1
                                ),
                                dp[i - 1][j - 1]
                                        + cost
                        );
            }
        }

        return dp[
                first.length()
                ][
                second.length()
                ];
    }
}