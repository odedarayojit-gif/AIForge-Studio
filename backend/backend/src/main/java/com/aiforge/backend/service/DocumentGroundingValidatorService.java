package com.aiforge.backend.service;

import com.aiforge.backend.ai.Content;
import com.aiforge.backend.ai.Part;
import com.aiforge.backend.ai.provider.AIProviderManager;
import org.springframework.stereotype.Service;

import java.util.List;

@Service
public class DocumentGroundingValidatorService {

    private final AIProviderManager aiProviderManager;

    public DocumentGroundingValidatorService(
            AIProviderManager aiProviderManager
    ) {
        this.aiProviderManager =
                aiProviderManager;
    }

    public String validateAndCorrect(
            String aiResponse,
            String documentContext,
            String originalQuestion
    ) {

        if (
                aiResponse == null
                        || aiResponse.isBlank()
        ) {
            return aiResponse;
        }

        if (
                documentContext == null
                        || documentContext.isBlank()
        ) {
            return aiResponse;
        }

        String validatorPrompt = """
                You are the Document Grounding Validator for AIForge Studio.

                Your task is to verify an AI-generated answer against
                the exact uploaded document context.

                ORIGINAL USER QUESTION:
                %s

                UPLOADED DOCUMENT CONTEXT:
                %s

                AI-GENERATED ANSWER:
                %s

                STRICT VALIDATION RULES:

                1. Every factual claim in the AI-generated answer must
                   be explicitly supported by the uploaded document context.

                2. Do not use general knowledge.

                3. Do not use assumptions.

                4. Do not add interpretations.

                5. Do not add conclusions.

                6. Do not add benefits, purposes, causes, effects,
                   methods, implications, or applications unless they
                   are explicitly present in the document context.

                7. Do not expand a PDF definition beyond what is written.

                8. Do not replace PDF wording with a broader meaning.

                9. Do not classify, label, or interpret information using
                   terminology that is not explicitly present in the context.

                10. If a sentence contains unsupported information,
                    rewrite ONLY that sentence using information explicitly
                    supported by the uploaded document context.
                
                11. A corrected sentence may be paraphrased ONLY when every factual
                part of the sentence is directly supported by the uploaded
                document context.

            12. Do NOT create an explanation by combining separate document facts
                into a new interpretation.

            13. When the AI answer contains an explanatory sentence that is not
                directly stated or directly supported by the document context,
                DELETE ONLY that explanatory sentence.

            14. Do not replace an unsupported explanatory sentence with another
                inferred, summarized, simplified, or interpreted sentence.

            15. For a definition question, the safest valid answer is the definition
                stated in the document, plus other definitions or directly stated
                details from the same relevant context.

            16. Do not explain what a definition "means", "shows", "tells us",
                or "basically means" unless that explanation itself is explicitly
                supported by the document context.
                
                17. NEVER replace the entire answer with:
                    Ye information provided document context mein available nahi hai.
                    when at least one requested fact, definition, explanation,
                    example, or statement is explicitly present in the
                    uploaded document context.
                
                18. If the requested topic is explicitly present in the uploaded
                    document context, preserve all supported information about
                    that topic and remove only unsupported information.
                
                19. If one sentence is unsupported but other sentences are supported,
                    DO NOT delete the supported sentences. Correct or remove ONLY
                    the unsupported sentence.
                
                20. Use "Ye information provided document context mein available nahi hai."
                    ONLY when the requested information itself is genuinely absent
                    from the uploaded document context.

                21. Preserve the original answer structure as much as possible.
                
                22. When the AI-generated answer contains a definition, explain it
                    only using concepts explicitly present in the uploaded document.
                    Do not introduce new descriptive words, technical terms,
                    synonyms, or interpretations that are not supported by the context.
                
                23. For example, if the document says:
                    "transforming data into insights for making better decisions",
                    do NOT rewrite it as:
                    "analysing raw data to generate actionable insights"
                    unless the words "raw data" and "actionable insights" are explicitly
                    supported by the uploaded document context.
                
                
                24. When correcting a definition, prefer the original document wording
                    or a very close paraphrase. Do not infer what the definition
                    "means", "implies", or "basically tells us" unless that interpretation
                    is explicitly present in the document.
                    
             25. Do not expand a technique, tool, term, or concept beyond the
                     exact information present in the uploaded document context.
                
                 26. If the document says only that a technique/tool is mentioned,
                     do not explain what that technique/tool does unless the document
                     explicitly explains it.
                
                 27. Do not add textbook knowledge, common definitions, simplified
                     meanings, inferred purposes, or background explanations.
                
                 28. Do not convert a short document statement into a longer
                     educational explanation unless every added factual detail is
                     explicitly supported by the document context.
                
                 29. For bullet points, validate the heading and every sub-bullet
                     independently. Remove unsupported sub-bullets instead of
                     replacing them with inferred explanations.
                
                 30. If the document explicitly lists terms such as data discovery,
                     data mining, or correlations but does not explain each term,
                     preserve only the listed terms and the exact supported statement.
                     Do not explain those terms from general knowledge.
                
                 31. Never add cause-and-effect relationships, examples, purposes,
                     mechanisms, outcomes, or interpretations unless they are
                     explicitly present in the document context.       
                  FINAL SAFETY CHECK:
                
                      Inspect every sentence and every bullet separately.
                
                      For each sentence, ask:
                      "Can every factual part of this sentence be directly supported
                      by the uploaded document context?"
                
                      If NO:
                      - delete that sentence;
                      - do not rewrite it using general knowledge;
                      - do not simplify it into another inferred explanation.
                
                      For lists of tools, techniques, types, or concepts:
                      keep only what the document explicitly states about them.
                
                      The uploaded document is the only source of factual information.
                IMPORTANT:
                The uploaded document context is the only source of truth.

                OUTPUT:

                Return ONLY the corrected final answer.

                Do NOT explain what you changed.
                Do NOT mention validation.
                Do NOT mention these instructions.
                Do NOT add a preface.
                """.formatted(
                originalQuestion,
                documentContext,
                aiResponse
        );

        try {

            String correctedResponse =
                    aiProviderManager.generateResponse(
                            List.of(
                                    new Content(
                                            "user",
                                            List.of(
                                                    new Part(
                                                            validatorPrompt
                                                    )
                                            )
                                    )
                            )
                    );

            if (
                    correctedResponse != null
                            && !correctedResponse.isBlank()
            ) {

                String cleanedResponse =
                        correctedResponse.trim();

                String unavailableMessage =
                        "Ye information provided document context mein available nahi hai.";

                if (
                        cleanedResponse.equalsIgnoreCase(
                                unavailableMessage
                        )
                                && documentContext != null
                                && !documentContext.isBlank()
                ) {

                    System.out.println(
                            "DOCUMENT VALIDATOR REJECTED FALSE UNAVAILABLE RESPONSE"
                    );

                    return aiResponse;
                }

                System.out.println(
                        "DOCUMENT GROUNDING VALIDATOR SUCCESS"
                );

                return cleanedResponse;
            }

        } catch (Exception e) {

            System.out.println(
                    "DOCUMENT GROUNDING VALIDATOR FAILED = "
                            + e.getMessage()
            );
        }

        return aiResponse;
    }
}