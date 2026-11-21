package com.aiforge.backend.dto;

import java.util.List;

public class GeneratedEmbedding {

    private final List<Double> values;
    private final String vectorString;
    private final float[] floatArray;

    public GeneratedEmbedding(
            List<Double> values,
            String vectorString,
            float[] floatArray
    ) {
        this.values = values;
        this.vectorString = vectorString;
        this.floatArray = floatArray;
    }

    public List<Double> getValues() {
        return values;
    }

    public String getVectorString() {
        return vectorString;
    }

    public float[] getFloatArray() {
        return floatArray;
    }
}