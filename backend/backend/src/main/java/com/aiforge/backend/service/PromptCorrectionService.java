package com.aiforge.backend.service;

import org.springframework.stereotype.Service;
import java.util.regex.Pattern;

@Service
public class PromptCorrectionService {

    private final OpenRouterService openRouterService;

    public PromptCorrectionService(
            OpenRouterService openRouterService
    ) {
        this.openRouterService = openRouterService;
    }

    public String correctPrompt(String originalPrompt) {

        if (originalPrompt == null
                || originalPrompt.isBlank()) {

            return originalPrompt;
        }

        if (!shouldCorrect(originalPrompt)) {

            return originalPrompt;
        }

        // =====================================================
// LOCAL PROMPT CORRECTION - NO API CALL
// =====================================================

        String locallyCorrected =
                correctKnownTyposLocally(originalPrompt);

        if (!locallyCorrected.equals(originalPrompt)) {

            System.out.println(
                    "LOCAL PROMPT CORRECTION USED -> NO AI CALL"
            );

            System.out.println(
                    "ORIGINAL PROMPT = " + originalPrompt
            );

            System.out.println(
                    "CORRECTED PROMPT = " + locallyCorrected
            );

            return locallyCorrected;
        }

        String correctionPrompt = """
You are a prompt correction engine.

Your job is ONLY to correct spelling mistakes,
typing mistakes, and obvious Hinglish/English errors.

Rules:
- Preserve the exact meaning.
- Do NOT answer the question.
- Do NOT explain anything.
- Do NOT add information.
- Keep technical words unchanged when possible.
- Preserve file names, IDs, numbers, URLs, code and commands.
- Support English, Hindi written in English letters, and Hinglish.
- Return ONLY the corrected user message.

Examples:

Input:
muje dsure pdf ka conclution kay hai

Output:
mujhe dusre pdf ka conclusion kya hai

Input:
secnd documnt ko simpl languge me explane kro

Output:
second document ko simple language me explain karo

Input:
java me arrsy sort kese kre

Output:
java me array sort kaise kare

User message:
%s
""".formatted(originalPrompt);

        try {

            String corrected =
                    openRouterService.generateResponse(
                            correctionPrompt
                    );

            if (corrected == null
                    || corrected.isBlank()) {

                return originalPrompt;
            }

            corrected = corrected.trim();

            System.out.println(
                    "===================================="
            );
            System.out.println(
                    "ORIGINAL PROMPT = " + originalPrompt
            );
            System.out.println(
                    "CORRECTED PROMPT = " + corrected
            );
            System.out.println(
                    "===================================="
            );

            return corrected;

        } catch (Exception e) {

            System.out.println(
                    "PROMPT CORRECTION FAILED -> USING ORIGINAL PROMPT"
            );

            System.out.println(
                    "Reason: " + e.getMessage()
            );

            return originalPrompt;
        }
    }

    // =====================================================
// LOCAL HINGLISH / ENGLISH TYPO CORRECTION
// =====================================================

    private String correctKnownTyposLocally(String prompt) {

        String corrected = prompt;

        corrected = corrected.replaceAll("(?i)\\bdsure\\b", "dusre");
        corrected = corrected.replaceAll("(?i)\\bsecnd\\b", "second");

        corrected = corrected.replaceAll("(?i)\\bsummry\\b", "summary");
        corrected = corrected.replaceAll("(?i)\\bsumary\\b", "summary");

        corrected = corrected.replaceAll("(?i)\\bconclution\\b", "conclusion");
        corrected = corrected.replaceAll("(?i)\\bconcluson\\b", "conclusion");

        corrected = corrected.replaceAll("(?i)\\bexplane\\b", "explain");
        corrected = corrected.replaceAll("(?i)\\bexpalin\\b", "explain");

        corrected = corrected.replaceAll("(?i)\\bdocumnt\\b", "document");
        corrected = corrected.replaceAll("(?i)\\bdocment\\b", "document");

        corrected = corrected.replaceAll("(?i)\\bsimpl\\b", "simple");
        corrected = corrected.replaceAll("(?i)\\bsmple\\b", "simple");

        corrected = corrected.replaceAll("(?i)\\blanguge\\b", "language");
        corrected = corrected.replaceAll("(?i)\\blangauge\\b", "language");

        corrected = corrected.replaceAll("(?i)\\bbtao\\b", "batao");
        corrected = corrected.replaceAll("(?i)\\bbtado\\b", "bata do");

        corrected = corrected.replaceAll("(?i)\\bmuje\\b", "mujhe");
        corrected = corrected.replaceAll("(?i)\\bmje\\b", "mujhe");

        corrected = corrected.replaceAll("(?i)\\bkay\\b", "kya");

        return corrected;
    }

    private boolean shouldCorrect(
            String prompt
    ) {

        String p =
                prompt.toLowerCase();


        String[] suspiciousWords = {
                "dsure",
                "dusr",
                "secnd",
                "summry",
                "sumary",
                "conclution",
                "concluson",
                "explane",
                "expalin",
                "documnt",
                "docment",
                "simpl",
                "smple",
                "languge",
                "langauge",
                "btao",
                "btado",
                "muje",
                "mje",
                "kay"
        };

        for (String word : suspiciousWords) {

            if (
                    Pattern.compile(
                            "\\b" + Pattern.quote(word) + "\\b"
                    ).matcher(p).find()
            ) {
                return true;
            }
        }
        return false;
    }
}