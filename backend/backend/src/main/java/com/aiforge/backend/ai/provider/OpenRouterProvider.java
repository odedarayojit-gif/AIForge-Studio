package com.aiforge.backend.ai.provider;

import com.aiforge.backend.ai.Content;
import com.aiforge.backend.service.OpenRouterService;
import org.springframework.stereotype.Component;

import java.util.List;

@Component
public class OpenRouterProvider implements AIProvider {

    private final OpenRouterService openRouterService;

    public OpenRouterProvider(
            OpenRouterService openRouterService
    ) {
        this.openRouterService = openRouterService;
    }

    @Override
    public String generateResponse(
            List<Content> contents
    ) {

        StringBuilder prompt =
                new StringBuilder();

        for (Content content : contents) {

            if (content.getParts() == null) {
                continue;
            }

            for (var part : content.getParts()) {

                if (part.getText() != null) {

                    prompt.append(
                            part.getText()
                    );

                    prompt.append("\n");
                }
            }
        }

        String response =
                openRouterService.generateResponse(
                        prompt.toString()
                );

        if (
                response == null
                        || response.isBlank()
        ) {

            throw new RuntimeException(
                    "OpenRouter returned an empty response."
            );
        }

        return response;
    }

    @Override
    public String getProviderName() {
        return "OpenRouter";
    }
}