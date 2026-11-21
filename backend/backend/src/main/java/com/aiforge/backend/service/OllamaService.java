package com.aiforge.backend.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.web.reactive.function.client.WebClient;

import java.util.Map;

@Service
public class OllamaService {

    private final WebClient webClient;
    private final ObjectMapper objectMapper;

    @Value("${ollama.api.url}")
    private String ollamaApiUrl;

    @Value("${ollama.model}")
    private String ollamaModel;

    public OllamaService() {
        this.webClient = WebClient.builder().build();
        this.objectMapper = new ObjectMapper();
    }

    public String generateResponse(String prompt) {

        try {
            String response = webClient.post()
                    .uri(ollamaApiUrl + "/api/generate")
                    .bodyValue(Map.of(
                            "model", ollamaModel,
                            "prompt", prompt,
                            "stream", false,
                            "options", Map.of(
                                    "temperature", 0
                            )
                    ))
                    .retrieve()
                    .bodyToMono(String.class)
                    .block();

            if (response == null || response.isBlank()) {
                throw new RuntimeException("Ollama returned an empty response.");
            }

            JsonNode jsonNode = objectMapper.readTree(response);

            JsonNode responseNode = jsonNode.get("response");

            if (responseNode == null || responseNode.asText().isBlank()) {
                throw new RuntimeException("Ollama response field is missing.");
            }

            return responseNode.asText();

        } catch (Exception e) {
            throw new RuntimeException(
                    "Ollama is unavailable: " + e.getMessage(),
                    e
            );
        }
    }
}