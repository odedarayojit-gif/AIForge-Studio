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
public class NvidiaService {

    private static final String DEFAULT_BASE_URL =
            "https://integrate.api.nvidia.com/v1";

    private static final String DEFAULT_MODEL =
            "openai/gpt-oss-20b";

    private final WebClient webClient;

    private final String apiKey;
    private final String model;

    public NvidiaService(
            @Value("${nvidia.api.key:}") String apiKey,
            @Value("${nvidia.api.url:" + DEFAULT_BASE_URL + "}") String apiUrl,
            @Value("${nvidia.model:" + DEFAULT_MODEL + "}") String model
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

    // =========================================================
    // GENERATE RESPONSE FROM SIMPLE PROMPT
    // =========================================================

    public String generateResponse(
            String prompt
    ) {

        if (
                prompt == null
                        || prompt.isBlank()
        ) {

            throw new IllegalArgumentException(
                    "NVIDIA prompt cannot be empty."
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

    // =========================================================
    // GENERATE RESPONSE FROM MESSAGES
    // =========================================================

    public String generateResponse(
            List<Message> messages
    ) {

        if (
                apiKey == null
                        || apiKey.isBlank()
        ) {

            throw new IllegalStateException(
                    "NVIDIA API key is not configured."
            );
        }

        if (
                messages == null
                        || messages.isEmpty()
        ) {

            throw new IllegalArgumentException(
                    "NVIDIA messages cannot be empty."
            );
        }

        List<Map<String, Object>> requestMessages =
                new ArrayList<>();

        for (Message message : messages) {

            if (message == null) {
                continue;
            }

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

        if (requestMessages.isEmpty()) {

            throw new IllegalArgumentException(
                    "NVIDIA messages cannot be empty."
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
                1
        );

        requestBody.put(
                "top_p",
                1
        );

        requestBody.put(
                "max_tokens",
                4096
        );

        requestBody.put(
                "stream",
                false
        );

        try {

            System.out.println(
                    "===================================="
            );

            System.out.println(
                    "NVIDIA REQUEST"
            );

            System.out.println(
                    "MODEL = "
                            + model
            );

            System.out.println(
                    "MESSAGE COUNT = "
                            + requestMessages.size()
            );

            System.out.println(
                    "===================================="
            );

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
                        "NVIDIA returned an empty response."
                );
            }

            Object choicesObject =
                    response.get("choices");

            if (!(choicesObject instanceof List<?> choices)
                    || choices.isEmpty()) {

                throw new RuntimeException(
                        "NVIDIA response contains no choices."
                );
            }

            Object firstChoice =
                    choices.get(0);

            if (!(firstChoice instanceof Map<?, ?> choiceMap)) {

                throw new RuntimeException(
                        "Invalid NVIDIA choice response."
                );
            }

            Object messageObject =
                    choiceMap.get("message");

            if (!(messageObject instanceof Map<?, ?> messageMap)) {

                throw new RuntimeException(
                        "Invalid NVIDIA message response."
                );
            }

            Object content =
                    messageMap.get("content");

            if (
                    content == null
                            || content.toString().isBlank()
            ) {

                throw new RuntimeException(
                        "NVIDIA returned empty content."
                );
            }

            String result =
                    content.toString();

            System.out.println(
                    "===================================="
            );

            System.out.println(
                    "NVIDIA PROVIDER SUCCESS"
            );

            System.out.println(
                    "===================================="
            );

            return result;

        } catch (Exception e) {

            System.out.println(
                    "===================================="
            );

            System.out.println(
                    "NVIDIA PROVIDER FAILED"
            );

            System.out.println(
                    "Reason: "
                            + e.getMessage()
            );

            System.out.println(
                    "===================================="
            );

            throw new RuntimeException(
                    "NVIDIA request failed.",
                    e
            );
        }
    }

    // =========================================================
    // PROVIDER STATUS
    // =========================================================

    public boolean isConfigured() {

        return apiKey != null
                && !apiKey.isBlank();
    }

    public String getModel() {

        return model;
    }

    // =========================================================
    // MESSAGE
    // =========================================================

    public record Message(
            String role,
            String content
    ) {
    }
}