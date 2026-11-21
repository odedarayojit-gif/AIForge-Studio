package com.aiforge.backend.controller;

import com.aiforge.backend.service.DesktopCompanionProcessService;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.web.bind.annotation.*;

import java.util.Map;

@RestController
@RequestMapping("/api/v1/desktop-companion")
public class DesktopCompanionController {

    private final DesktopCompanionProcessService companionProcessService;

    public DesktopCompanionController(
            DesktopCompanionProcessService companionProcessService
    ) {
        this.companionProcessService = companionProcessService;
    }

    // =========================================
    // START DESKTOP COMPANION
    // =========================================

    @PostMapping("/start")
    public DesktopCompanionProcessService.DesktopCompanionResult start(
            HttpServletRequest request
    ) {

        String authorization =
                request.getHeader("Authorization");

        if (authorization == null
                || !authorization.startsWith("Bearer ")) {

            return new DesktopCompanionProcessService.DesktopCompanionResult(
                    false,
                    false,
                    "Authentication token is missing."
            );
        }

        String jwt = authorization.substring(7).trim();

        return companionProcessService.start(jwt);
    }

    // =========================================
    // STOP DESKTOP COMPANION
    // =========================================

    @PostMapping("/stop")
    public DesktopCompanionProcessService.DesktopCompanionResult stop() {

        return companionProcessService.stop();
    }

    // =========================================
    // DESKTOP COMPANION STATUS
    // =========================================

    @GetMapping("/status")
    public Map<String, Object> status() {

        boolean running =
                companionProcessService.isRunning();

        return Map.of(
                "running", running,
                "status", running ? "RUNNING" : "STOPPED"
        );
    }
}