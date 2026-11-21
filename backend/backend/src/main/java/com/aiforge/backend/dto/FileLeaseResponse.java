package com.aiforge.backend.dto;

import java.util.List;

public record FileLeaseResponse(
        boolean success,
        List<FileLeaseDto> leases,
        String message
) {}
