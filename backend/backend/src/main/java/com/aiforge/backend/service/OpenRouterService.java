package com.aiforge.backend.service;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Service;
import org.springframework.web.reactive.function.client.WebClient;

import java.util.List;
import java.util.Map;

@Service
public class OpenRouterService {

    private final WebClient webClient;

    @Value("${openrouter.api.key}")
    private String apiKey;

    @Value("${openrouter.api.url}")
    private String apiUrl;

    @Value("${openrouter.model}")
    private String model;
    public OpenRouterService() {
        this.webClient = WebClient.builder().build();
    }
    public String generateResponse(String prompt) {

        System.out.println(
                "OPENROUTER MODEL = "
                        + model
        );

        System.out.println(
                "OPENROUTER PROMPT CHARS = "
                        + (prompt == null ? 0 : prompt.length())
        );

        Map<String, Object> requestBody =
                Map.of(
                        "model", model,
                        "messages",
                        List.of(
                                Map.of(
                                        "role", "user",
                                        "content", prompt
                                )
                        )
                );

        try {

            long openRouterStart =
                    System.nanoTime();

            Map response =
                    webClient.post()
                            .uri(apiUrl)
                            .header(
                                    "Authorization",
                                    "Bearer " + apiKey
                            )
                            .contentType(MediaType.APPLICATION_JSON)
                            .bodyValue(requestBody)
                            .exchangeToMono(clientResponse ->
                                    clientResponse.bodyToMono(String.class)
                                            .flatMap(body -> {

                                                if (clientResponse.statusCode().isError()) {
                                                    return reactor.core.publisher.Mono.error(
                                                            new RuntimeException(
                                                                    "OpenRouter HTTP "
                                                                            + clientResponse.statusCode()
                                                                            + " BODY = "
                                                                            + body
                                                            )
                                                    );
                                                }

                                                try {
                                                    com.fasterxml.jackson.databind.ObjectMapper objectMapper =
                                                            new com.fasterxml.jackson.databind.ObjectMapper();

                                                    Map parsed =
                                                            objectMapper.readValue(body, Map.class);

                                                    return reactor.core.publisher.Mono.just(parsed);

                                                } catch (Exception e) {
                                                    return reactor.core.publisher.Mono.error(e);
                                                }
                                            })
                            )
                            .block();

            long openRouterTimeMs =
                    (System.nanoTime() - openRouterStart)
                            / 1_000_000;

            System.out.println(
                    "OPENROUTER HTTP TIME = "
                            + openRouterTimeMs
                            + " ms"
            );

            if (response == null) {
                throw new RuntimeException(
                        "No response from OpenRouter."
                );
            }

            List<Map<String, Object>> choices =
                    (List<Map<String, Object>>)
                            response.get("choices");

            if (choices == null ||
                    choices.isEmpty()) {

                throw new RuntimeException(
                        "No choices returned from OpenRouter."
                );
            }

            Map<String, Object> message =
                    (Map<String, Object>)
                            choices.get(0)
                                    .get("message");

            if (message == null) {
                throw new RuntimeException(
                        "No message returned from OpenRouter."
                );
            }

            Object content =
                    message.get("content");

            if (content == null) {
                throw new RuntimeException(
                        "No text returned from OpenRouter."
                );
            }

            return content.toString();

        } catch (Exception e) {

            System.out.println(
                    "OpenRouter Error = "
                            + e.getMessage()
            );

            throw new RuntimeException(
                    "OpenRouter request failed.",
                    e
            );
        }
    }
}