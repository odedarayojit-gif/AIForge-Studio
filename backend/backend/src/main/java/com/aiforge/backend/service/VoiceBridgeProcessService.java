
package com.aiforge.backend.service;

import jakarta.annotation.PreDestroy;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

@Service
public class VoiceBridgeProcessService {

    private static final Logger log =
            LoggerFactory.getLogger(VoiceBridgeProcessService.class);

    private static final long VOICE_STARTUP_CHECK_MS = 1500;
    private static final long WORKER_STARTUP_CHECK_MS = 2500;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.aiforge.backend.config.DatabaseMigrationRunner databaseMigrationRunner;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.aiforge.backend.security.JwtService jwtService;

    @org.springframework.beans.factory.annotation.Value("${server.port:8081}")
    private int serverPort = 8081;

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

        String geminiApiKey = getGeminiApiKey();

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
                    logDirectory,
                    null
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
            Path logDirectory,
            String workspaceSessionId
    ) throws Exception {

        String effectiveWorkerJwt = jwt;
        if (jwtService != null) {
            try {
                String email = jwtService.extractEmail(jwt);
                if (email != null && !email.isBlank()) {
                    effectiveWorkerJwt = jwtService.generateWorkerToken(email);
                }
            } catch (Exception ignored) {
                // Keep provided token if extraction fails in test mocks.
            }
        }

        String requestedFingerprint = fingerprint(effectiveWorkerJwt);

        if (workerProcess != null && workerProcess.isAlive()) {

            if (!requestedFingerprint.equals(workerTokenFingerprint)) {

                sendTokenUpdate(workerProcess, effectiveWorkerJwt);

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
                effectiveWorkerJwt,
                workerLogFile,
                true,
                workspaceSessionId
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

    String getGeminiApiKey() {
        return System.getenv("GEMINI_API_KEY");
    }

    void setManagedProcessesForTest(
            Process voice,
            Process worker,
            String workerFingerprint
    ) {
        this.voiceProcess = voice;
        this.workerProcess = worker;
        this.workerTokenFingerprint = workerFingerprint;
    }

    ProcessBuilder createProcessBuilder(
            Path script,
            String jwt,
            Path logFile,
            boolean workerMode
    ) throws Exception {
        return createProcessBuilder(script, jwt, logFile, workerMode, null);
    }

    ProcessBuilder createProcessBuilder(
            Path script,
            String jwt,
            Path logFile,
            boolean workerMode,
            String workspaceSessionId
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

        String existingBackendUrl = builder.environment().get("AIFORGE_BACKEND_URL");
        if (existingBackendUrl == null || existingBackendUrl.isBlank()) {
            int effectivePort = serverPort > 0 ? serverPort : 8081;
            builder.environment().put(
                    "AIFORGE_BACKEND_URL",
                    "http://127.0.0.1:" + effectivePort
            );
        }

        if (workerMode) {

            builder.environment().put(
                    "AIFORGE_WORKER_MODE",
                    "1"
            );
            if (workspaceSessionId != null && !workspaceSessionId.isBlank()) {
                builder.environment().put(
                        "AIFORGE_WORKSPACE_SESSION_ID",
                        workspaceSessionId.trim()
                );
            } else {
                builder.environment().remove("AIFORGE_WORKSPACE_SESSION_ID");
            }

        } else {

            // Never accidentally activate worker-mode guards in voice.
            builder.environment().remove(
                    "AIFORGE_WORKER_MODE"
            );
            builder.environment().remove(
                    "AIFORGE_WORKSPACE_SESSION_ID"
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
    // WORKER STATUS & DEDICATED LIFECYCLE CONTROLS
    // ==========================================================

    public synchronized boolean isWorkerRunning() {
        return workerProcess != null && workerProcess.isAlive();
    }

    public synchronized WorkerLifecycleResult getWorkerStatus() {
        boolean running = isWorkerRunning();
        return new WorkerLifecycleResult(
                true,
                running,
                running ? "running" : "stopped",
                running ? "Autonomous Worker is running." : "Autonomous Worker is stopped."
        );
    }

    /**
     * Automatically restores the user-scoped Autonomous Worker after Backend startup/restart
     * when a valid user JWT and GEMINI_API_KEY are available. Never starts generic Voice and
     * never launches duplicate worker processes.
     */
    public synchronized WorkerLifecycleResult restoreWorkerIfReady(String jwt) {
        if (jwt == null || jwt.isBlank()) {
            return new WorkerLifecycleResult(false, isWorkerRunning(), "skipped", "Authentication token is missing.");
        }
        String geminiApiKey = getGeminiApiKey();
        if (geminiApiKey == null || geminiApiKey.isBlank()) {
            return new WorkerLifecycleResult(
                    false,
                    isWorkerRunning(),
                    "skipped",
                    "GEMINI_API_KEY is not available to the backend process."
            );
        }
        if (isWorkerRunning()) {
            return new WorkerLifecycleResult(true, true, "running", "Autonomous Worker is already running.");
        }
        return startWorker(jwt);
    }

    public synchronized WorkerLifecycleResult startWorker(String jwt) {
        return startWorker(jwt, null);
    }

    public synchronized WorkerLifecycleResult startWorker(String jwt, String workspaceSessionId) {
        if (databaseMigrationRunner == null || !databaseMigrationRunner.isSchemaReady()) {
            return new WorkerLifecycleResult(
                    false,
                    isWorkerRunning(),
                    "failed",
                    "Database schema is not ready."
            );
        }
        if (jwt == null || jwt.isBlank()) {
            return new WorkerLifecycleResult(
                    false,
                    isWorkerRunning(),
                    "failed",
                    "Authentication token is missing."
            );
        }
        if (workspaceSessionId == null || workspaceSessionId.isBlank()) {
            return new WorkerLifecycleResult(
                    false,
                    isWorkerRunning(),
                    "failed",
                    "An active workspaceSessionId is required to start Autonomous Worker."
            );
        }

        if (!Files.exists(pythonExecutable)) {
            return new WorkerLifecycleResult(
                    false,
                    isWorkerRunning(),
                    "failed",
                    "Python virtual environment was not found: " + pythonExecutable
            );
        }

        if (!Files.exists(workerScript)) {
            return new WorkerLifecycleResult(
                    false,
                    isWorkerRunning(),
                    "failed",
                    "Autonomous worker script was not found: " + workerScript
            );
        }

        String geminiApiKey = getGeminiApiKey();
        if (geminiApiKey == null || geminiApiKey.isBlank()) {
            return new WorkerLifecycleResult(
                    false,
                    isWorkerRunning(),
                    "failed",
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

            boolean alreadyRunning = isWorkerRunning();
            boolean workerStarted = ensureWorkerStarted(jwt, logDirectory, workspaceSessionId.trim());

            if (!workerStarted) {
                return new WorkerLifecycleResult(
                        false,
                        false,
                        "failed",
                        "Autonomous Worker failed to start; check autonomous_task_worker.log."
                );
            }

            return new WorkerLifecycleResult(
                    true,
                    true,
                    "running",
                    alreadyRunning
                            ? "Autonomous Worker is already running."
                            : "Autonomous Worker started."
            );
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            return new WorkerLifecycleResult(
                    false,
                    isWorkerRunning(),
                    "failed",
                    "Autonomous Worker startup was interrupted."
            );
        } catch (Exception exception) {
            log.error("Autonomous Worker startup failed.", exception);
            return new WorkerLifecycleResult(
                    false,
                    isWorkerRunning(),
                    "failed",
                    "Could not start Autonomous Worker: " + exception.getMessage()
            );
        }
    }

    public synchronized WorkerLifecycleResult stopWorker() {
        if (workerProcess == null || !workerProcess.isAlive()) {
            workerProcess = null;
            workerTokenFingerprint = null;
            return new WorkerLifecycleResult(
                    true,
                    false,
                    "stopped",
                    "Autonomous Worker is already stopped."
            );
        }

        Process process = workerProcess;
        List<ProcessHandle> trackedDescendants = Collections.emptyList();
        try {
            trackedDescendants = snapshotDescendantsBottomUp(process.toHandle());
        } catch (Exception ignored) {
            // Best-effort snapshot before termination.
        }

        stopWorkerInternal();

        boolean parentAlive = process.isAlive();
        boolean childAlive = trackedDescendants.stream().anyMatch(ProcessHandle::isAlive);
        if (parentAlive || childAlive) {
            this.workerProcess = process;
            log.error("Autonomous Worker process tree did not fully exit after stopWorker().");
            return new WorkerLifecycleResult(
                    false,
                    true,
                    "failed",
                    "Autonomous Worker process tree did not exit cleanly."
            );
        }

        log.info("AIForge Autonomous Worker stopped. Voice and other services remain unaffected.");
        return new WorkerLifecycleResult(
                true,
                false,
                "stopped",
                "Autonomous Worker stopped."
        );
    }

    public record WorkerLifecycleResult(
            boolean success,
            boolean running,
            String status,
            String message
    ) {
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
        terminateProcessTree(process, processName, 5000L);
    }

    void terminateProcessTree(
            Process process,
            String processName,
            long gracefulTimeoutMs
    ) {
        ProcessTreeTerminationHelper.terminateProcessTree(
                process,
                processName,
                gracefulTimeoutMs,
                log
        );
    }

    private List<ProcessHandle> snapshotDescendantsBottomUp(ProcessHandle root) {
        return ProcessTreeTerminationHelper.snapshotDescendantsBottomUp(root);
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
