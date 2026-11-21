package com.aiforge.backend.dto;

import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.Size;

import java.util.List;

public record FileLeaseRenewRequest(
        @NotBlank
        @Size(max = 64)
        String taskId,

        @NotBlank
        @Size(max = 100)
        String workerId,

        @NotEmpty
        @Size(max = 50)
        List<@Valid FileLeaseTokenItem> leases,

        @Min(5)
        @Max(600)
        Integer leaseDurationSeconds
) {}
