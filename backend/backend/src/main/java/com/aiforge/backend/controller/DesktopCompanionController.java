package com.aiforge.backend.controller;

import com.aiforge.backend.discovery.AutonomousProviderOnboardingService;
import com.aiforge.backend.service.DesktopCompanionProcessService;
import com.aiforge.backend.service.VoiceBridgeProcessService;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

import java.util.Map;

@RestController
@RequestMapping("/api/v1/desktop-companion")
public class DesktopCompanionController {

    private final DesktopCompanionProcessService companionProcessService;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.aiforge.backend.config.DatabaseMigrationRunner databaseMigrationRunner;

    @Autowired(required = false)
    private AutonomousProviderOnboardingService onboardingService;

    @Autowired(required = false)
    private VoiceBridgeProcessService voiceBridgeProcessService;

    @Value("${aiforge.companion.auto-restore-worker:false}")
    private boolean autoRestoreWorker = false;

    public DesktopCompanionController(
            DesktopCompanionProcessService companionProcessService
    ) {
        this.companionProcessService = companionProcessService;
    }

    public boolean isAutoRestoreWorker() {
        return autoRestoreWorker;
    }

    public void setAutoRestoreWorker(boolean autoRestoreWorker) {
        this.autoRestoreWorker = autoRestoreWorker;
    }

    // =========================================
    // START DESKTOP COMPANION
    // =========================================

    @PostMapping("/start")
    public DesktopCompanionProcessService.DesktopCompanionResult start(
            HttpServletRequest request
    ) {
        if (databaseMigrationRunner == null || !databaseMigrationRunner.isSchemaReady()) {
            throw new ResponseStatusException(
                    HttpStatus.SERVICE_UNAVAILABLE,
                    "Database schema is not ready."
            );
        }

        String authorization =
                request.getHeader("Authorization");

        if (authorization == null
                || !authorization.startsWith("Bearer ")) {
            throw new ResponseStatusException(
                    HttpStatus.UNAUTHORIZED,
                    "Authentication token is missing."
            );
        }

        String jwt = authorization.substring(7).trim();

        if (jwt.isEmpty()) {
            throw new ResponseStatusException(
                    HttpStatus.UNAUTHORIZED,
                    "Authentication token is missing."
            );
        }

        DesktopCompanionProcessService.DesktopCompanionResult result = companionProcessService.start(jwt);
        if (result.running() && onboardingService != null) {
            onboardingService.triggerAsyncOnboarding("companion_bridge_connected");
        }
        if (result.running() && autoRestoreWorker && voiceBridgeProcessService != null) {
            Thread.ofVirtual().name("worker-auto-restore").start(() -> voiceBridgeProcessService.restoreWorkerIfReady(jwt));
        }
        return result;
    }

    // =========================================
    // STOP DESKTOP COMPANION
    // =========================================

    @PostMapping("/stop")
    public DesktopCompanionProcessService.DesktopCompanionResult stop() {
        if (databaseMigrationRunner == null || !databaseMigrationRunner.isSchemaReady()) {
            throw new ResponseStatusException(
                    HttpStatus.SERVICE_UNAVAILABLE,
                    "Database schema is not ready."
            );
        }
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
