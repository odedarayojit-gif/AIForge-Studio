package com.aiforge.backend.service;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Service;
import org.springframework.web.reactive.function.client.WebClient;

import java.time.Duration;
import java.util.List;
import java.util.Map;

@Service
public class CohereService {

    private final WebClient webClient;

    private final String apiKey;

    private final String apiUrl;

    private final String model;

    public CohereService(
            WebClient webClient,
            @Value("${cohere.api-key:}") String apiKey,
            @Value("${cohere.api-url:https://api.cohere.com/v2/chat}") String apiUrl,
            @Value("${cohere.model:command-a-plus-05-2026}") String model
    ) {

        this.webClient =
                webClient;

        this.apiKey =
                apiKey;

        this.apiUrl =
                apiUrl;

        this.model =
                model;
    }

    public String generateResponse(
            String prompt
    ) {

        if (
                prompt == null
                        || prompt.isBlank()
        ) {

            throw new IllegalArgumentException(
                    "Cohere prompt cannot be empty."
            );
        }

        if (
                apiKey == null
                        || apiKey.isBlank()
        ) {

            throw new IllegalStateException(
                    "Cohere API key is not configured."
            );
        }

        Map<String, Object> message =
                Map.of(
                        "role",
                        "user",
                        "content",
                        prompt
                );

        Map<String, Object> request =
                Map.of(
                        "model",
                        model,
                        "messages",
                        List.of(message),
                        "temperature",
                        0
                );

        try {

            Map<String, Object> response =
                    webClient.post()
                            .uri(apiUrl)
                            .header(
                                    "Authorization",
                                    "Bearer " + apiKey
                            )
                            .contentType(
                                    MediaType.APPLICATION_JSON
                            )
                            .bodyValue(
                                    request
                            )
                            .retrieve()
                            .bodyToMono(
                                    Map.class
                            )
                            .timeout(
                                    Duration.ofSeconds(30)
                            )
                            .block();

            if (response == null) {

                throw new RuntimeException(
                        "Cohere returned an empty response."
                );
            }

            Object messageObject =
                    response.get(
                            "message"
                    );

            if (!(messageObject instanceof Map<?, ?> responseMessage)) {

                throw new RuntimeException(
                        "Cohere response does not contain a valid message."
                );
            }

            Object contentObject =
                    responseMessage.get(
                            "content"
                    );

            if (
                    !(contentObject instanceof List<?> contentList)
                            || contentList.isEmpty()
            ) {

                throw new RuntimeException(
                        "Cohere response does not contain message content."
                );
            }

            StringBuilder responseText =
                    new StringBuilder();

            for (Object contentItem : contentList) {

                if (!(contentItem instanceof Map<?, ?> contentMap)) {

                    continue;
                }

                Object typeObject =
                        contentMap.get(
                                "type"
                        );

                if (
                        typeObject == null
                                || !"text".equalsIgnoreCase(
                                typeObject.toString()
                        )
                ) {

                    continue;
                }

                Object textObject =
                        contentMap.get(
                                "text"
                        );

                if (
                        textObject != null
                                && !textObject.toString().isBlank()
                ) {

                    if (responseText.length() > 0) {

                        responseText.append(
                                "\n"
                        );
                    }

                    responseText.append(
                            textObject.toString()
                    );
                }
            }

            if (responseText.isEmpty()) {

                throw new RuntimeException(
                        "Cohere response did not contain usable text content."
                );
            }

            return responseText.toString();

        } catch (Exception e) {

            throw new RuntimeException(
                    "Cohere response generation failed: "
                            + e.getMessage(),
                    e
            );
        }
    }
}