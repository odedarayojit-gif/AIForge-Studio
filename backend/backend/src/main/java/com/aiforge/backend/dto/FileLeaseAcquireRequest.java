package com.aiforge.backend.dto;

import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.Size;

import java.util.List;

public record FileLeaseAcquireRequest(
        @NotBlank
        @Size(max = 64)
        String taskId,

        @NotBlank
        @Size(max = 100)
        String workerId,

        @NotEmpty
        @Size(max = 50)
        List<@NotBlank @Size(max = 1000) String> paths,

        @Min(5)
        @Max(600)
        Integer leaseDurationSeconds
) {}
