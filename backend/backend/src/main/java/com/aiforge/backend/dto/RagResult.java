package com.aiforge.backend.dto;

import java.util.List;

public class RagResult {

    private String context;

    private List<SourceInfo> sources;


    public RagResult() {
    }


    public RagResult(
            String context,
            List<SourceInfo> sources
    ) {

        this.context = context;
        this.sources = sources;

    }


    public String getContext() {
        return context;
    }


    public List<SourceInfo> getSources() {
        return sources;
    }


    public void setContext(String context) {
        this.context = context;
    }


    public void setSources(List<SourceInfo> sources) {
        this.sources = sources;
    }
}