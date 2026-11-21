
package com.aiforge.backend.service;

import jakarta.annotation.PreDestroy;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.concurrent.TimeUnit;

@Service
public class VoiceBridgeProcessService {

    private static final Logger log =
            LoggerFactory.getLogger(VoiceBridgeProcessService.class);

    private static final long VOICE_STARTUP_CHECK_MS = 1500;
    private static final long WORKER_STARTUP_CHECK_MS = 2500;

    private final Path voiceBridgeDirectory = Path.of(
            System.getProperty("user.home"),
            "OneDrive",
            "Desktop",
            "AIForge Studio",
            "voice-bridge"
    );

    private final Path pythonExecutable =
            voiceBridgeDirectory
                    .resolve(".venv")
                    .resolve("Scripts")
                    .resolve("python.exe");

    private final Path voiceBridgeScript =
            voiceBridgeDirectory.resolve("voice_bridge_v2.py");

    private final Path workerScript =
            voiceBridgeDirectory.resolve("autonomous_task_worker.py");

    private Process voiceProcess;
    private Process workerProcess;

    // Store only a fingerprint, not the JWT itself.
    private String workerTokenFingerprint;

    public synchronized VoiceBridgeResult start(String jwt) {

        if (jwt == null || jwt.isBlank()) {
            return new VoiceBridgeResult(
                    false,
                    false,
                    "Authentication token is missing."
            );
        }

        if (!Files.exists(pythonExecutable)) {
            return new VoiceBridgeResult(
                    false,
                    false,
                    "Python virtual environment was not found: "
                            + pythonExecutable
            );
        }

        if (!Files.exists(voiceBridgeScript)) {
            return new VoiceBridgeResult(
                    false,
                    false,
                    "Voice bridge script was not found: "
                            + voiceBridgeScript
            );
        }

        if (!Files.exists(workerScript)) {
            return new VoiceBridgeResult(
                    false,
                    false,
                    "Autonomous worker script was not found: "
                            + workerScript
            );
        }

        String geminiApiKey = System.getenv("GEMINI_API_KEY");

        if (geminiApiKey == null || geminiApiKey.isBlank()) {
            return new VoiceBridgeResult(
                    false,
                    false,
                    "GEMINI_API_KEY is not available to the backend process."
            );
        }

        try {

            Path logDirectory = Path.of(
                    System.getProperty("user.home"),
                    ".aiforge",
                    "voice-logs"
            );

            Files.createDirectories(logDirectory);

            // --------------------------------------------------
            // START OR REUSE THE INDEPENDENT AUTONOMOUS WORKER
            // --------------------------------------------------

            boolean workerStarted = ensureWorkerStarted(
                    jwt,
                    logDirectory
            );

            // --------------------------------------------------
            // VOICE MAY ALREADY BE RUNNING
            // --------------------------------------------------

            if (voiceProcess != null && voiceProcess.isAlive()) {

                sendTokenUpdate(voiceProcess, jwt);

                return new VoiceBridgeResult(
                        true,
                        true,
                        workerStarted
                                ? "AIForge Voice and Autonomous Worker are running."
                                : "AIForge Voice is running, but the Autonomous Worker "
                                + "is unavailable. Check autonomous_task_worker.log."
                );
            }

            // --------------------------------------------------
            // START VOICE PROCESS
            // --------------------------------------------------

            Path voiceLogFile = logDirectory.resolve(
                    "voice_bridge_process.log"
            );

            ProcessBuilder builder = createProcessBuilder(
                    voiceBridgeScript,
                    jwt,
                    voiceLogFile,
                    false
            );

            // Existing voice security behavior is preserved.
            builder.environment().put(
                    "AIFORGE_VOICE_SECURITY_ENABLED",
                    "false"
            );

            voiceProcess = builder.start();

            boolean exited = voiceProcess.waitFor(
                    VOICE_STARTUP_CHECK_MS,
                    TimeUnit.MILLISECONDS
            );

            if (exited) {

                int exitCode = voiceProcess.exitValue();
                voiceProcess = null;

                return new VoiceBridgeResult(
                        false,
                        false,
                        "Voice bridge exited during startup. Exit code: "
                                + exitCode
                                + (workerStarted
                                ? ". Autonomous Worker remains running."
                                : ". Check autonomous_task_worker.log.")
                );
            }

            log.info(
                    "AIForge Voice Bridge process started. workerRunning={}",
                    workerStarted
            );

            return new VoiceBridgeResult(
                    true,
                    true,
                    workerStarted
                            ? "AIForge Voice Assistant and Autonomous Worker started."
                            : "AIForge Voice Assistant started. "
                            + "Autonomous Worker failed to start; "
                            + "check autonomous_task_worker.log."
            );

        } catch (InterruptedException exception) {

            Thread.currentThread().interrupt();

            stopVoiceInternal();

            return new VoiceBridgeResult(
                    false,
                    false,
                    "Voice bridge startup was interrupted."
            );

        } catch (Exception exception) {

            log.error(
                    "AIForge Voice/Worker startup failed.",
                    exception
            );

            return new VoiceBridgeResult(
                    false,
                    isRunning(),
                    "Could not start AIForge processes: "
                            + exception.getMessage()
            );
        }
    }

    private boolean sendTokenUpdate(
            Process process,
            String jwt
    ) throws Exception {

        if (process == null || !process.isAlive()) {
            return false;
        }

        String message =
                "AIFORGE_TOKEN_UPDATE:" + jwt + "\n";

        process.getOutputStream().write(
                message.getBytes(StandardCharsets.UTF_8)
        );

        process.getOutputStream().flush();

        return true;
    }

    public synchronized boolean updateToken(String jwt) {
        if (jwt == null || jwt.isBlank()) {
            return false;
        }

        try {
            boolean updated = false;

            if (workerProcess != null && workerProcess.isAlive()) {
                updated |= sendTokenUpdate(workerProcess, jwt);
                workerTokenFingerprint = fingerprint(jwt);
            }

            if (voiceProcess != null && voiceProcess.isAlive()) {
                updated |= sendTokenUpdate(voiceProcess, jwt);
            }

            if (updated) {
                log.info("Voice/Worker authentication token updated.");
            }

            return updated;

        } catch (Exception exception) {
            log.error("Could not update Voice/Worker authentication token.");
            return false;
        }
    }

    // ==========================================================
    // AUTONOMOUS WORKER START
    // ==========================================================

    private boolean ensureWorkerStarted(
            String jwt,
            Path logDirectory
    ) throws Exception {

        String requestedFingerprint = fingerprint(jwt);

        if (workerProcess != null && workerProcess.isAlive()) {

            if (!requestedFingerprint.equals(workerTokenFingerprint)) {

                sendTokenUpdate(workerProcess, jwt);

                workerTokenFingerprint = requestedFingerprint;

                log.info(
                        "Worker authentication token updated without restart."
                );
            }

            return true;
        }
        Path workerLogFile = logDirectory.resolve(
                "autonomous_task_worker.log"
        );

        ProcessBuilder builder = createProcessBuilder(
                workerScript,
                jwt,
                workerLogFile,
                true
        );

        workerProcess = builder.start();

        boolean exited = workerProcess.waitFor(
                WORKER_STARTUP_CHECK_MS,
                TimeUnit.MILLISECONDS
        );

        if (exited) {

            int exitCode = workerProcess.exitValue();

            workerProcess = null;
            workerTokenFingerprint = null;

            log.error(
                    "Autonomous Worker exited during startup. exitCode={}",
                    exitCode
            );

            return false;
        }

        workerTokenFingerprint = requestedFingerprint;

        log.info("AIForge Autonomous Worker process started.");

        return true;
    }

    // ==========================================================
    // PROCESS BUILDER
    // ==========================================================

    private ProcessBuilder createProcessBuilder(
            Path script,
            String jwt,
            Path logFile,
            boolean workerMode
    ) throws Exception {

        ProcessBuilder builder = new ProcessBuilder(
                pythonExecutable.toString(),
                script.toString()
        );

        builder.directory(
                voiceBridgeDirectory.toFile()
        );

        builder.environment().put(
                "PYTHONIOENCODING",
                "utf-8"
        );

        builder.environment().put(
                "PYTHONUTF8",
                "1"
        );

        builder.environment().put(
                "AIFORGE_JWT",
                jwt
        );

        if (workerMode) {

            builder.environment().put(
                    "AIFORGE_WORKER_MODE",
                    "1"
            );

        } else {

            // Never accidentally activate worker-mode guards in voice.
            builder.environment().remove(
                    "AIFORGE_WORKER_MODE"
            );
        }

        builder.redirectErrorStream(true);

        builder.redirectOutput(
                ProcessBuilder.Redirect.appendTo(
                        logFile.toFile()
                )
        );

        return builder;
    }

    // ==========================================================
    // JWT FINGERPRINT
    // ==========================================================

    private String fingerprint(String jwt) throws Exception {

        byte[] digest = MessageDigest
                .getInstance("SHA-256")
                .digest(
                        jwt.getBytes(StandardCharsets.UTF_8)
                );

        return HexFormat.of().formatHex(digest);
    }

    // ==========================================================
    // STOP VOICE ONLY
    // ==========================================================

    public synchronized VoiceBridgeResult stop() {

        if (voiceProcess == null || !voiceProcess.isAlive()) {

            voiceProcess = null;

            return new VoiceBridgeResult(
                    true,
                    false,
                    isWorkerRunning()
                            ? "Voice Assistant is not running. "
                            + "Autonomous Worker continues in the background."
                            : "Voice Assistant is not running."
            );
        }

        stopVoiceInternal();

        log.info(
                "AIForge Voice stopped. Autonomous Worker remains independent."
        );

        return new VoiceBridgeResult(
                true,
                false,
                isWorkerRunning()
                        ? "AIForge Voice stopped. Background tasks continue running."
                        : "AIForge Voice Assistant stopped."
        );
    }

    // ==========================================================
    // VOICE STATUS
    // ==========================================================

    public synchronized boolean isRunning() {
        return voiceProcess != null && voiceProcess.isAlive();
    }

    // ==========================================================
    // WORKER STATUS
    // ==========================================================

    public synchronized boolean isWorkerRunning() {
        return workerProcess != null && workerProcess.isAlive();
    }

    // ==========================================================
    // STOP HELPERS
    // ==========================================================

    private void stopVoiceInternal() {

        Process process = voiceProcess;
        voiceProcess = null;

        terminateProcess(
                process,
                "Voice Bridge"
        );
    }

    private void stopWorkerInternal() {

        Process process = workerProcess;

        workerProcess = null;
        workerTokenFingerprint = null;

        terminateProcess(
                process,
                "Autonomous Worker"
        );
    }

    private void terminateProcess(
            Process process,
            String processName
    ) {

        if (process == null || !process.isAlive()) {
            return;
        }

        try {

            process.destroy();

            if (!process.waitFor(5, TimeUnit.SECONDS)) {

                log.warn(
                        "{} did not stop normally. Forcing shutdown.",
                        processName
                );

                process.destroyForcibly();

                process.waitFor(
                        5,
                        TimeUnit.SECONDS
                );
            }

        } catch (InterruptedException exception) {

            Thread.currentThread().interrupt();

            process.destroyForcibly();

        } catch (Exception exception) {

            log.error(
                    "Could not stop {} process.",
                    processName,
                    exception
            );
        }
    }

    // ==========================================================
    // BACKEND SHUTDOWN
    // ==========================================================

    @PreDestroy
    public synchronized void shutdown() {

        log.info(
                "Shutting down AIForge Voice and Autonomous Worker."
        );

        stopVoiceInternal();
        stopWorkerInternal();
    }

    // ==========================================================
    // EXISTING API RESPONSE CONTRACT — PRESERVED
    // ==========================================================

    public record VoiceBridgeResult(
            boolean success,
            boolean running,
            String message
    ) {
    }
}
