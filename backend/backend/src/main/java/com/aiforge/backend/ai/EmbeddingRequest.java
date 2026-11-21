package com.aiforge.backend.ai;

import com.fasterxml.jackson.annotation.JsonProperty;

public class EmbeddingRequest {

    private Content content;

    @JsonProperty("output_dimensionality")
    private Integer outputDimensionality;

    public EmbeddingRequest() {
    }

    public EmbeddingRequest(Content content) {
        this.content = content;
    }

    public EmbeddingRequest(
            Content content,
            Integer outputDimensionality
    ) {
        this.content = content;
        this.outputDimensionality = outputDimensionality;
    }

    public Content getContent() {
        return content;
    }

    public void setContent(Content content) {
        this.content = content;
    }

    public Integer getOutputDimensionality() {
        return outputDimensionality;
    }

    public void setOutputDimensionality(
            Integer outputDimensionality
    ) {
        this.outputDimensionality = outputDimensionality;
    }
}