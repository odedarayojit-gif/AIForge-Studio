package com.aiforge.backend.dto;

import java.util.List;

public record EngineeringPolicyRequest(
        List<String> allowedPaths,
        List<String> protectedPaths,
        List<String> targetFiles,
        String validationProfile,
        String validationCommand,
        Integer maxFixIterations,
        Boolean requiresApproval,
        Boolean allowNetwork,
        Boolean allowPackageInstall
) {}
