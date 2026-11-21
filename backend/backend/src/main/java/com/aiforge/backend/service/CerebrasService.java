package com.aiforge.backend.service;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Service;
import org.springframework.web.reactive.function.client.WebClient;

import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

@Service
public class CerebrasService {

    private static final String DEFAULT_BASE_URL =
            "https://api.cerebras.ai/v1";

    private static final String DEFAULT_MODEL =
            "gpt-oss-120b";

    private final WebClient webClient;

    private final String apiKey;
    private final String model;

    public CerebrasService(
            @Value("${cerebras.api.key:}") String apiKey,
            @Value("${cerebras.api.url:" + DEFAULT_BASE_URL + "}") String apiUrl,
            @Value("${cerebras.model:" + DEFAULT_MODEL + "}") String model
    ) {

        this.apiKey = apiKey;
        this.model = model;

        this.webClient =
                WebClient
                        .builder()
                        .baseUrl(apiUrl)
                        .defaultHeader(
                                HttpHeaders.CONTENT_TYPE,
                                MediaType.APPLICATION_JSON_VALUE
                        )
                        .build();
    }

    public String generateResponse(
            String prompt
    ) {

        if (
                prompt == null
                        || prompt.isBlank()
        ) {

            throw new IllegalArgumentException(
                    "Cerebras prompt cannot be empty."
            );
        }

        return generateResponse(
                List.of(
                        new Message(
                                "user",
                                prompt
                        )
                )
        );
    }

    public String generateResponse(
            List<Message> messages
    ) {

        if (
                apiKey == null
                        || apiKey.isBlank()
        ) {

            throw new IllegalStateException(
                    "Cerebras API key is not configured."
            );
        }

        if (
                messages == null
                        || messages.isEmpty()
        ) {

            throw new IllegalArgumentException(
                    "Cerebras messages cannot be empty."
            );
        }

        List<Map<String, Object>> requestMessages =
                new ArrayList<>();

        for (Message message : messages) {

            Map<String, Object> messageMap =
                    new HashMap<>();

            messageMap.put(
                    "role",
                    message.role()
            );

            messageMap.put(
                    "content",
                    message.content()
            );

            requestMessages.add(
                    messageMap
            );
        }

        Map<String, Object> requestBody =
                new HashMap<>();

        requestBody.put(
                "model",
                model
        );

        requestBody.put(
                "messages",
                requestMessages
        );

        requestBody.put(
                "temperature",
                0.2
        );

        requestBody.put(
                "max_completion_tokens",
                4096
        );

        try {

            Map<?, ?> response =
                    webClient
                            .post()
                            .uri("/chat/completions")
                            .header(
                                    HttpHeaders.AUTHORIZATION,
                                    "Bearer " + apiKey
                            )
                            .bodyValue(
                                    requestBody
                            )
                            .retrieve()
                            .bodyToMono(
                                    Map.class
                            )
                            .block(
                                    Duration.ofSeconds(30)
                            );

            if (response == null) {

                throw new RuntimeException(
                        "Cerebras returned an empty response."
                );
            }

            Object choicesObject =
                    response.get("choices");

            if (!(choicesObject instanceof List<?> choices)
                    || choices.isEmpty()) {

                throw new RuntimeException(
                        "Cerebras response contains no choices."
                );
            }

            Object firstChoice =
                    choices.get(0);

            if (!(firstChoice instanceof Map<?, ?> choiceMap)) {

                throw new RuntimeException(
                        "Invalid Cerebras choice response."
                );
            }

            Object messageObject =
                    choiceMap.get("message");

            if (!(messageObject instanceof Map<?, ?> messageMap)) {

                throw new RuntimeException(
                        "Invalid Cerebras message response."
                );
            }

            Object content =
                    messageMap.get("content");

            if (
                    content == null
                            || content.toString().isBlank()
            ) {

                throw new RuntimeException(
                        "Cerebras returned empty content."
                );
            }

            return content.toString();

        } catch (Exception e) {

            System.out.println(
                    "===================================="
            );

            System.out.println(
                    "CEREBRAS PROVIDER FAILED"
            );

            System.out.println(
                    "Reason: "
                            + e.getMessage()
            );

            System.out.println(
                    "===================================="
            );

            throw new RuntimeException(
                    "Cerebras request failed.",
                    e
            );
        }
    }

    public boolean isConfigured() {

        return apiKey != null
                && !apiKey.isBlank();
    }

    public String getModel() {

        return model;
    }

    public record Message(
            String role,
            String content
    ) {
    }
}