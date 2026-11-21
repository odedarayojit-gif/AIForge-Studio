package com.aiforge.backend.service;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Service;
import org.springframework.web.reactive.function.client.WebClient;

import java.util.List;
import java.util.Map;
import org.springframework.web.reactive.function.client.WebClientResponseException;

@Service
public class GroqService {

    private final WebClient webClient;

    @Value("${groq.api.key}")
    private String apiKey;

    @Value("${groq.api.url}")
    private String apiUrl;

    private final String model = "openai/gpt-oss-20b";

    public GroqService() {
        this.webClient = WebClient.builder().build();
    }

    public String generateResponse(String prompt) {

        return callGroq(
                List.of(
                        Map.of(
                                "role", "user",
                                "content", prompt
                        )
                )
        );
    }

    public String generateFinalResponse(String prompt) {

        String systemInstruction =
                """
                You are the final response generator of AIForge Studio.

                STRICT RESPONSE LANGUAGE RULES:

                1. Follow the response language explicitly present in the user's
                   provided response-language decision.

                2. Follow the response script explicitly present there.

                3. If Script = latin, output Latin characters only.
                   NEVER switch to Devanagari, Gujarati, Arabic, or another script.

                4. If Style = roman_hindi, answer in natural Roman Hindi /
                   Hinglish using Latin characters.

                5. If the project context contains English code, class names,
                   method names, file paths, annotations, or API names, keep
                   those technical identifiers exactly as written.

                6. Do not translate Java code, class names, method names,
                   file paths, annotations, HTTP methods, or technical
                   identifiers merely because the response language changes.

                7. Do not invent project details.

                8. Answer only from the supplied project context.
                
                9. Use precise terminology for annotations and components.
                   Do not describe a controller-local @ExceptionHandler as "global"
                   unless the provided project context shows @ControllerAdvice or
                   @RestControllerAdvice.

                10. The user's current response-language decision has priority
                   over any previous assistant response.

                11. Before producing the final answer, silently verify that
                    the output script matches the requested script.
                """;

        return callGroq(
                List.of(
                        Map.of(
                                "role",
                                "system",
                                "content",
                                systemInstruction
                        ),
                        Map.of(
                                "role",
                                "user",
                                "content",
                                prompt
                        )
                )
        );
    }

    private String callGroq(
            List<Map<String, String>> messages
    ) {

        Map<String, Object> requestBody =
                Map.of(
                        "model",
                        model,
                        "messages",
                        messages,
                        "max_completion_tokens",
                        12000,
                        "temperature",
                        0.1,
                        "reasoning_effort",
                        "low",
                        "include_reasoning",
                        false
                );

        // ============================================================
// GROQ REQUEST SIZE DEBUG
// Do not print source code or API credentials.
// ============================================================

        int totalMessageChars = messages.stream()
                .filter(message -> message != null)
                .mapToInt(message ->
                        message.getOrDefault("content", "").length()
                )
                .sum();

        System.out.println(
                "GROQ MESSAGE CONTENT CHARS = " + totalMessageChars
        );

        System.out.println(
                "GROQ MODEL = " + model
        );

        try {

            Map response =
                    webClient.post()
                            .uri(apiUrl)
                            .header(
                                    "Authorization",
                                    "Bearer " + apiKey
                            )
                            .contentType(
                                    MediaType.APPLICATION_JSON
                            )
                            .bodyValue(requestBody)
                            .retrieve()
                            .bodyToMono(Map.class)
                            .block();

            if (response == null) {
                throw new RuntimeException(
                        "No response from Groq."
                );
            }

            List<Map<String, Object>> choices =
                    (List<Map<String, Object>>)
                            response.get("choices");

            if (
                    choices == null
                            || choices.isEmpty()
            ) {
                throw new RuntimeException(
                        "No choices returned from Groq."
                );
            }

            Map<String, Object> message =
                    (Map<String, Object>)
                            choices.get(0)
                                    .get("message");

            if (message == null) {
                throw new RuntimeException(
                        "No message returned from Groq."
                );
            }

            Object content =
                    message.get("content");

            if (content == null) {
                throw new RuntimeException(
                        "No text returned from Groq."
                );
            }

            Object finishReason =
                    choices.get(0).get("finish_reason");

            System.out.println(
                    "GROQ FINISH REASON = "
                            + finishReason
            );

            if (
                    "length".equalsIgnoreCase(
                            String.valueOf(
                                    finishReason
                            )
                    )
            ) {

                throw new RuntimeException(
                        "Groq response was truncated because the completion limit was reached."
                );
            }

            String responseContent =
                    content.toString();

            if (responseContent.isBlank()) {

                throw new RuntimeException(
                        "Groq returned an empty response."
                );
            }

            return responseContent;

        } catch (Exception e) {

            System.out.println(
                    "Groq Error = " + e.getMessage()
            );

            Throwable current = e;

            while (current != null) {

                if (current instanceof WebClientResponseException responseException) {

                    System.out.println(
                            "GROQ HTTP STATUS = "
                                    + responseException.getStatusCode().value()
                    );

                    String errorBody =
                            responseException.getResponseBodyAsString();

                    if (errorBody != null && !errorBody.isBlank()) {

                        System.out.println(
                                "GROQ ERROR RESPONSE = "
                                        + errorBody.substring(
                                        0,
                                        Math.min(errorBody.length(), 2000)
                                )
                        );
                    }

                    break;
                }

                current = current.getCause();
            }

            throw new RuntimeException(
                    "Groq request failed.",
                    e
            );
        }
    }
}