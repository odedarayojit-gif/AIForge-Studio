package com.aiforge.backend.ai;

import java.util.List;

public class Embedding {

    private List<Float> values;

    public Embedding() {
    }

    public List<Float> getValues() {
        return values;
    }

    public void setValues(List<Float> values) {
        this.values = values;
    }
}