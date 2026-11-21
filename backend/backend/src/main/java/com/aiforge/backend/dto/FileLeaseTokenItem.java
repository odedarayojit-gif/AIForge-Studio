package com.aiforge.backend.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;

public record FileLeaseTokenItem(
        @NotBlank
        @Size(max = 1000)
        String path,

        @NotNull
        Long fencingToken
) {}
