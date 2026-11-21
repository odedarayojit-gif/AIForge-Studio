package com.aiforge.backend.dto;

import java.util.List;

public class DocumentSummaryResponse {

    private String summary;

    private List<SourceInfo> sources;


    public DocumentSummaryResponse() {
    }


    public DocumentSummaryResponse(
            String summary,
            List<SourceInfo> sources
    ) {
        this.summary = summary;
        this.sources = sources;
    }


    public String getSummary() {
        return summary;
    }


    public List<SourceInfo> getSources() {
        return sources;
    }


    public void setSummary(String summary) {
        this.summary = summary;
    }


    public void setSources(List<SourceInfo> sources) {
        this.sources = sources;
    }
}