package com.aiforge.backend.dto;

import java.time.Instant;

public record FileLeaseDto(
        String path,
        long fencingToken,
        String state,
        Instant acquiredAt,
        Instant leaseExpiresAt
) {}
