package com.aiforge.backend.ai.provider;

import com.aiforge.backend.ai.Content;

import java.util.List;

public interface AIProvider {

    String generateResponse(List<Content> contents);

    String getProviderName();
}