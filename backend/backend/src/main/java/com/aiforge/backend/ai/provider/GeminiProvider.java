package com.aiforge.backend.ai.provider;

import com.aiforge.backend.ai.Content;
import com.aiforge.backend.service.GeminiService;
import org.springframework.stereotype.Component;

import java.util.List;

@Component
public class GeminiProvider implements AIProvider {

    private final GeminiService geminiService;

    public GeminiProvider(
            GeminiService geminiService
    ) {
        this.geminiService = geminiService;
    }

    @Override
    public String generateResponse(
            List<Content> contents
    ) {

        return geminiService.generateResponse(
                contents
        );
    }

    @Override
    public String getProviderName() {
        return "Gemini";
    }
}