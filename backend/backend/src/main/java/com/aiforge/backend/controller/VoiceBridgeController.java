
package com.aiforge.backend.controller;

import com.aiforge.backend.service.VoiceBridgeProcessService;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.web.bind.annotation.*;

import java.util.Map;

@RestController
@RequestMapping("/api/v1/voice-bridge")
public class VoiceBridgeController {

    private final VoiceBridgeProcessService voiceBridgeProcessService;

    public VoiceBridgeController(
            VoiceBridgeProcessService voiceBridgeProcessService
    ) {
        this.voiceBridgeProcessService = voiceBridgeProcessService;
    }

    // =========================================
    // START VOICE ASSISTANT
    // =========================================

    @PostMapping("/start")
    public VoiceBridgeProcessService.VoiceBridgeResult start(
            HttpServletRequest request
    ) {

        String authorization =
                request.getHeader("Authorization");

        if (authorization == null ||
                !authorization.startsWith("Bearer ")) {

            return new VoiceBridgeProcessService.VoiceBridgeResult(
                    false,
                    false,
                    "Authentication token is missing."
            );
        }

        String jwt = authorization.substring(7).trim();

        return voiceBridgeProcessService.start(jwt);
    }

    // =========================================
    // STOP VOICE ASSISTANT
    // =========================================

    @PostMapping("/stop")
    public VoiceBridgeProcessService.VoiceBridgeResult stop() {

        return voiceBridgeProcessService.stop();
    }

    // =========================================
    // VOICE ASSISTANT STATUS
    // =========================================

    @GetMapping("/status")
    public Map<String, Object> status() {

        boolean running =
                voiceBridgeProcessService.isRunning();

        return Map.of(
                "running", running,
                "status", running ? "RUNNING" : "STOPPED"
        );
    }
    @PostMapping("/token")
    public Map<String, Boolean> updateToken(
            HttpServletRequest request
    ) {
        String authorization = request.getHeader("Authorization");

        if (authorization == null ||
                !authorization.startsWith("Bearer ")) {
            return Map.of("updated", false);
        }

        String jwt = authorization.substring(7).trim();

        return Map.of(
                "updated",
                voiceBridgeProcessService.updateToken(jwt)
        );
    }
}
