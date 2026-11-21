package com.aiforge.backend.service;

import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.TimeUnit;

@Service
public class DesktopCompanionProcessService {

    private static final Logger log =
            LoggerFactory.getLogger(DesktopCompanionProcessService.class);

    private final Path companionDirectory = Path.of(
            System.getProperty("user.home"),
            "OneDrive",
            "Desktop",
            "AIForge Studio",
            "voice-bridge"
    );

    private final Path pythonExecutable =
            companionDirectory
                    .resolve(".venv")
                    .resolve("Scripts")
                    .resolve("python.exe");

    private final Path companionScript =
            companionDirectory.resolve("desktop_companion.py");

    private Process companionProcess;

    public synchronized DesktopCompanionResult start(String jwt) {

        if (jwt == null || jwt.isBlank()) {
            return new DesktopCompanionResult(
                    false,
                    false,
                    "Authentication token is missing."
            );
        }

        if (companionProcess != null && companionProcess.isAlive()) {
            return new DesktopCompanionResult(
                    true,
                    true,
                    "AIForge Desktop Companion is already running."
            );
        }

        if (!Files.exists(pythonExecutable)) {
            return new DesktopCompanionResult(
                    false,
                    false,
                    "Python virtual environment was not found: "
                            + pythonExecutable
            );
        }

        if (!Files.exists(companionScript)) {
            return new DesktopCompanionResult(
                    false,
                    false,
                    "desktop_companion.py was not found: "
                            + companionScript
            );
        }

        try {

            ProcessBuilder builder = new ProcessBuilder(
                    pythonExecutable.toString(),
                    companionScript.toString()
            );

            builder.directory(companionDirectory.toFile());

            builder.environment().put(
                    "PYTHONIOENCODING",
                    "utf-8"
            );

            // Pass authentication securely through the environment.
            // Never put the JWT in command-line arguments or logs.
            builder.environment().put(
                    "AIFORGE_JWT",
                    jwt
            );

            builder.environment().put(
                    "AIFORGE_BACKEND_URL",
                    "http://127.0.0.1:8081"
            );

            // Keep desktop companion output separate from backend logs.
            builder.redirectOutput(ProcessBuilder.Redirect.DISCARD);
            builder.redirectError(ProcessBuilder.Redirect.DISCARD);

            companionProcess = builder.start();

            boolean exited = companionProcess.waitFor(
                    1500,
                    TimeUnit.MILLISECONDS
            );

            if (exited) {

                int exitCode = companionProcess.exitValue();
                companionProcess = null;

                return new DesktopCompanionResult(
                        false,
                        false,
                        "Desktop Companion exited during startup. "
                                + "Exit code: " + exitCode
                );
            }

            log.info("AIForge Desktop Companion process started.");

            return new DesktopCompanionResult(
                    true,
                    true,
                    "AIForge Desktop Companion started."
            );

        } catch (InterruptedException exception) {

            Thread.currentThread().interrupt();

            stopInternal();

            return new DesktopCompanionResult(
                    false,
                    false,
                    "Desktop Companion startup was interrupted."
            );

        } catch (Exception exception) {

            log.error(
                    "Desktop Companion startup failed.",
                    exception
            );

            companionProcess = null;

            return new DesktopCompanionResult(
                    false,
                    false,
                    "Could not start Desktop Companion: "
                            + exception.getMessage()
            );
        }
    }

    public synchronized DesktopCompanionResult stop() {

        if (companionProcess == null || !companionProcess.isAlive()) {

            companionProcess = null;

            return new DesktopCompanionResult(
                    true,
                    false,
                    "Desktop Companion is not running."
            );
        }

        try {

            stopInternal();

            log.info("AIForge Desktop Companion stopped.");

            return new DesktopCompanionResult(
                    true,
                    false,
                    "Desktop Companion stopped."
            );

        } catch (Exception exception) {

            log.error(
                    "Desktop Companion shutdown failed.",
                    exception
            );

            return new DesktopCompanionResult(
                    false,
                    isRunning(),
                    "Could not stop Desktop Companion."
            );
        }
    }

    public synchronized boolean isRunning() {

        return companionProcess != null
                && companionProcess.isAlive();
    }

    private void stopInternal() {

        if (companionProcess == null) {
            return;
        }

        if (companionProcess.isAlive()) {

            companionProcess.destroy();

            try {

                if (!companionProcess.waitFor(
                        5,
                        TimeUnit.SECONDS
                )) {

                    companionProcess.destroyForcibly();

                    companionProcess.waitFor(
                            5,
                            TimeUnit.SECONDS
                    );
                }

            } catch (InterruptedException exception) {

                Thread.currentThread().interrupt();

                companionProcess.destroyForcibly();
            }
        }

        companionProcess = null;
    }

    @PreDestroy
    public synchronized void shutdown() {
        stopInternal();
    }

    public record DesktopCompanionResult(
            boolean success,
            boolean running,
            String message
    ) {
    }
}