package com.aiforge.backend.ai;

import java.util.List;

public class GeminiResponse {

    private List<GeminiCandidate> candidates;

    public GeminiResponse() {
    }

    public List<GeminiCandidate> getCandidates() {
        return candidates;
    }

    public void setCandidates(List<GeminiCandidate> candidates) {
        this.candidates = candidates;
    }
}