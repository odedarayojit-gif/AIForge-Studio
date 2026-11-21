package com.aiforge.backend.service;

import org.springframework.stereotype.Service;

@Service
public class OcrCleanupService {

    public String clean(String text) {

        if (text == null || text.isBlank()) {
            return text;
        }

        String cleaned = text;

        // Common Java OCR mistakes
        cleaned = cleaned.replace("nextint()", "nextInt()");
        cleaned = cleaned.replace("nextlnt()", "nextInt()");

        // Common OCR spacing issues
        cleaned = cleaned.replace("publicstatic", "public static");
        cleaned = cleaned.replace("staticint", "static int");
        cleaned = cleaned.replace("staticboolean", "static boolean");

        cleaned = cleaned.replace("nextint()", "nextInt()");
        cleaned = cleaned.replace("nextlnt()", "nextInt()");

        cleaned = cleaned.replace("Cint ", "int ");
        cleaned = cleaned.replace("DooleanL]", "boolean[]");
        cleaned = cleaned.replace("pooleanlL", "boolean[");

        cleaned = cleaned.replace("dfs(i. -1", "dfs(i, -1");

        cleaned = cleaned.replace("System.out.println(\"Cycle Detected”);",
                "System.out.println(\"Cycle Detected\");");

        cleaned = cleaned.replaceAll("(?m)^\\s*[t+]\\s*$", "");

        cleaned = cleaned.replace("System.out.println(\"No Cycle”);",
                "System.out.println(\"No Cycle\");");

        cleaned = cleaned.replaceAll(
                "(nextInt\\(\\))\\s*:",
                "$1;"
        );

        cleaned = cleaned.replaceAll(
                "(nextDouble\\(\\))\\s*:",
                "$1;"
        );

        cleaned = cleaned.replaceAll(
                "(nextLong\\(\\))\\s*:",
                "$1;"
        );

        // Remove excessive blank lines
        cleaned = cleaned.replaceAll(
                "(\\r?\\n){4,}",
                "\n\n\n"
        );

        cleaned = cleaned.replaceAll(
                "(sc\\.close\\(\\))\\s*:",
                "$1;"
        );

        return cleaned;
    }
}