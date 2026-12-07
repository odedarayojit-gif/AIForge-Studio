package com.aiforge.backend.service;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

class VoiceBridgeProcessServiceTest {

    private final List<Process> disposableProcesses = new ArrayList<>();

    @AfterEach
    void cleanUpDisposableProcesses() {
        for (Process process : disposableProcesses) {
            if (process == null) continue;
            try {
                process.toHandle().descendants().forEach(ProcessHandle::destroyForcibly);
            } catch (Exception ignored) {
            }
            if (process.isAlive()) {
                process.destroyForcibly();
            }
        }
        disposableProcesses.clear();
    }

    private String resolvePythonExecutable() {
        Path venvPython = Path.of(
                System.getProperty("user.home"),
                "OneDrive",
                "Desktop",
                "AIForge Studio",
                "voice-bridge",
                ".venv",
                "Scripts",
                "python.exe"
        );
        if (Files.exists(venvPython)) {
            return venvPython.toString();
        }
        return "python";
    }

    private Process spawnParentWithChild(String pythonExe) throws Exception {
        String code =
                "import subprocess, sys, time; " +
                "c = subprocess.Popen([sys.executable, '-c', 'import time; time.sleep(60)']); " +
                "print(c.pid, flush=True); " +
                "time.sleep(60)";
        ProcessBuilder pb = new ProcessBuilder(pythonExe, "-c", code);
        pb.redirectErrorStream(true);
        Process p = pb.start();
        disposableProcesses.add(p);
        waitForDescendants(p, 1, 5000);
        return p;
    }

    private List<ProcessHandle> waitForDescendants(Process parent, int minCount, long timeoutMs)
            throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs);
        List<ProcessHandle> descendants = List.of();
        while (System.nanoTime() < deadline) {
            descendants = parent.toHandle().descendants().toList();
            if (descendants.size() >= minCount) {
                return descendants;
            }
            Thread.sleep(50);
        }
        return descendants;
    }

    @Test
    void stopTerminatesVoiceParentAndChildTreeWhileWorkerSurvives() throws Exception {
        String pythonExe = resolvePythonExecutable();
        Process voice = spawnParentWithChild(pythonExe);
        Process worker = spawnParentWithChild(pythonExe);

        List<ProcessHandle> voiceDescendants = voice.toHandle().descendants().toList();
        List<ProcessHandle> workerDescendants = worker.toHandle().descendants().toList();
        assertFalse(voiceDescendants.isEmpty(), "Expected disposable voice parent to spawn child Python process");
        assertFalse(workerDescendants.isEmpty(), "Expected disposable worker parent to spawn child Python process");

        VoiceBridgeProcessService service = new VoiceBridgeProcessService();
        service.setManagedProcessesForTest(voice, worker, "fp-1");

        VoiceBridgeProcessService.VoiceBridgeResult result = service.stop();

        assertTrue(result.success());
        assertFalse(result.running());
        assertFalse(service.isRunning());
        assertTrue(service.isWorkerRunning());
        assertTrue(result.message().contains("Background tasks continue running."));

        assertFalse(voice.isAlive(), "Voice parent process must be terminated");
        for (ProcessHandle child : voiceDescendants) {
            assertFalse(child.isAlive(), "Voice child process must be terminated: pid=" + child.pid());
        }

        assertTrue(worker.isAlive(), "Worker parent process must remain alive");
        for (ProcessHandle child : workerDescendants) {
            assertTrue(child.isAlive(), "Worker child process must remain alive: pid=" + child.pid());
        }
    }

    @Test
    void shutdownTerminatesBothManagedProcessTrees() throws Exception {
        String pythonExe = resolvePythonExecutable();
        Process voice = spawnParentWithChild(pythonExe);
        Process worker = spawnParentWithChild(pythonExe);

        List<ProcessHandle> voiceDescendants = voice.toHandle().descendants().toList();
        List<ProcessHandle> workerDescendants = worker.toHandle().descendants().toList();

        VoiceBridgeProcessService service = new VoiceBridgeProcessService();
        service.setManagedProcessesForTest(voice, worker, "fp-1");

        service.shutdown();

        assertFalse(service.isRunning());
        assertFalse(service.isWorkerRunning());
        assertFalse(voice.isAlive());
        assertFalse(worker.isAlive());
        for (ProcessHandle child : voiceDescendants) {
            assertFalse(child.isAlive(), "Voice descendant must be terminated on shutdown");
        }
        for (ProcessHandle child : workerDescendants) {
            assertFalse(child.isAlive(), "Worker descendant must be terminated on shutdown");
        }
    }

    @Test
    void repeatedStartReusesExistingHealthyWorkerAndVoice() {
        String pythonExe = resolvePythonExecutable();
        AtomicInteger launchCount = new AtomicInteger(0);

        VoiceBridgeProcessService service = new VoiceBridgeProcessService() {
            @Override
            String getGeminiApiKey() {
                return "test-gemini-key";
            }

            @Override
            ProcessBuilder createProcessBuilder(Path script, String jwt, Path logFile, boolean workerMode) {
                launchCount.incrementAndGet();
                ProcessBuilder pb = new ProcessBuilder(
                        pythonExe,
                        "-c",
                        "import sys, time\n" +
                        "while True:\n" +
                        "    time.sleep(0.2)\n"
                );
                pb.redirectErrorStream(true);
                return pb;
            }
        };

        try {
            VoiceBridgeProcessService.VoiceBridgeResult first = service.start("jwt-token-one");
            VoiceBridgeProcessService.VoiceBridgeResult second = service.start("jwt-token-two");

            assertTrue(first.success());
            assertTrue(first.running());
            assertTrue(second.success());
            assertTrue(second.running());
            assertEquals(1, launchCount.get(), "Voice should be launched only once (Worker requires explicit workspaceSessionId)");
        } finally {
            service.shutdown();
        }
    }

    @Test
    void concurrentStartDoesNotCreateDuplicateProcesses() throws Exception {
        String pythonExe = resolvePythonExecutable();
        AtomicInteger launchCount = new AtomicInteger(0);

        VoiceBridgeProcessService service = new VoiceBridgeProcessService() {
            @Override
            String getGeminiApiKey() {
                return "test-gemini-key";
            }

            @Override
            ProcessBuilder createProcessBuilder(Path script, String jwt, Path logFile, boolean workerMode) {
                launchCount.incrementAndGet();
                ProcessBuilder pb = new ProcessBuilder(
                        pythonExe,
                        "-c",
                        "import time; time.sleep(60)"
                );
                pb.redirectErrorStream(true);
                return pb;
            }
        };

        ExecutorService pool = Executors.newFixedThreadPool(4);
        CountDownLatch ready = new CountDownLatch(4);
        CountDownLatch go = new CountDownLatch(1);
        try {
            List<Future<VoiceBridgeProcessService.VoiceBridgeResult>> futures = new ArrayList<>();
            for (int i = 0; i < 4; i++) {
                futures.add(pool.submit(() -> {
                    ready.countDown();
                    go.await(5, TimeUnit.SECONDS);
                    return service.start("jwt-concurrent");
                }));
            }
            assertTrue(ready.await(5, TimeUnit.SECONDS));
            go.countDown();

            for (Future<VoiceBridgeProcessService.VoiceBridgeResult> f : futures) {
                VoiceBridgeProcessService.VoiceBridgeResult res = f.get(15, TimeUnit.SECONDS);
                assertTrue(res.success());
                assertTrue(res.running());
            }
            assertEquals(1, launchCount.get(), "Concurrent start must spawn only 1 voice (Worker requires explicit workspaceSessionId)");
        } finally {
            pool.shutdownNow();
            service.shutdown();
        }
    }

    @Test
    void terminateProcessTreeHandlesAlreadyDeadAndTimeoutForcedTermination() throws Exception {
        String pythonExe = resolvePythonExecutable();
        VoiceBridgeProcessService service = new VoiceBridgeProcessService();

        // Null and already-exited processes must return cleanly.
        assertDoesNotThrow(() -> service.terminateProcessTree(null, "NullProc", 100L));

        Process shortLived = new ProcessBuilder(pythonExe, "-c", "print('done')").start();
        disposableProcesses.add(shortLived);
        assertTrue(shortLived.waitFor(5, TimeUnit.SECONDS));
        assertDoesNotThrow(() -> service.terminateProcessTree(shortLived, "ExitedProc", 100L));

        // Process tree with tight graceful timeout forces termination of both parent and child.
        Process stubbornTree = spawnParentWithChild(pythonExe);
        List<ProcessHandle> descendants = stubbornTree.toHandle().descendants().toList();
        assertFalse(descendants.isEmpty());

        service.terminateProcessTree(stubbornTree, "StubbornTree", 150L);

        assertFalse(stubbornTree.isAlive());
        for (ProcessHandle child : descendants) {
            assertFalse(child.isAlive(), "Descendant must be forcibly terminated after timeout");
        }
    }

    @Test
    void stopWorkerTerminatesWorkerTreeOnlyAndIsIdempotent() throws Exception {
        String pythonExe = resolvePythonExecutable();
        Process voice = spawnParentWithChild(pythonExe);
        Process worker = spawnParentWithChild(pythonExe);

        List<ProcessHandle> voiceDescendants = voice.toHandle().descendants().toList();
        List<ProcessHandle> workerDescendants = worker.toHandle().descendants().toList();

        VoiceBridgeProcessService service = new VoiceBridgeProcessService();
        service.setManagedProcessesForTest(voice, worker, "fp-1");

        VoiceBridgeProcessService.WorkerLifecycleResult firstStop = service.stopWorker();
        assertTrue(firstStop.success());
        assertFalse(firstStop.running());
        assertEquals("stopped", firstStop.status());
        assertFalse(service.isWorkerRunning());
        assertTrue(service.isRunning(), "Voice must remain unaffected when Worker stops");

        assertFalse(worker.isAlive(), "Worker parent process must be terminated");
        for (ProcessHandle child : workerDescendants) {
            assertFalse(child.isAlive(), "Worker child process must be terminated: pid=" + child.pid());
        }
        assertTrue(voice.isAlive(), "Voice parent process must remain alive");
        for (ProcessHandle child : voiceDescendants) {
            assertTrue(child.isAlive(), "Voice child process must remain alive");
        }

        // Repeated stopWorker() is idempotent and safe
        VoiceBridgeProcessService.WorkerLifecycleResult secondStop = service.stopWorker();
        assertTrue(secondStop.success());
        assertFalse(secondStop.running());
        assertEquals("stopped", secondStop.status());
    }

    @Test
    void startWorkerReusesHealthyWorkerSetsWorkerEnvAndDoesNotStartVoice() throws Exception {
        String pythonExe = resolvePythonExecutable();
        Process worker = spawnParentWithChild(pythonExe);

        VoiceBridgeProcessService service = new VoiceBridgeProcessService() {
            @Override
            String getGeminiApiKey() {
                return "test-gemini-key";
            }
        };
        var runner = org.mockito.Mockito.mock(com.aiforge.backend.config.DatabaseMigrationRunner.class);
        org.mockito.Mockito.when(runner.isSchemaReady()).thenReturn(true);
        var runnerField = VoiceBridgeProcessService.class.getDeclaredField("databaseMigrationRunner");
        runnerField.setAccessible(true);
        runnerField.set(service, runner);

        // Verify startWorker fails closed when DatabaseMigrationRunner is missing
        VoiceBridgeProcessService missingRunnerService = new VoiceBridgeProcessService();
        var missingRes = missingRunnerService.startWorker("jwt-new");
        assertFalse(missingRes.success());
        assertEquals("failed", missingRes.status());
        assertTrue(missingRes.message().contains("Database schema is not ready"));

        // Verify ProcessBuilder propagates AIFORGE_WORKER_MODE=1 for workerMode=true
        ProcessBuilder workerPb = service.createProcessBuilder(
                Path.of("autonomous_task_worker.py"),
                "jwt-123",
                Path.of("worker.log"),
                true
        );
        assertEquals("1", workerPb.environment().get("AIFORGE_WORKER_MODE"));

        // Verify startWorker fails closed without workspaceSessionId, and reuses existing healthy worker when authorized
        assertFalse(service.startWorker("jwt-new").success());
        service.setManagedProcessesForTest(null, worker, "fp-old");
        VoiceBridgeProcessService.WorkerLifecycleResult result = service.startWorker("jwt-new", "ws-reuse-1");
        assertTrue(result.success());
        assertTrue(result.running());
        assertEquals("running", result.status());
        assertFalse(service.isRunning(), "startWorker must never start Voice");
        assertTrue(service.getWorkerStatus().running());
    }

    @Test
    void restoreWorkerIfReadyRequiresJwtAndGeminiAndPreventsDuplicateWorkers() throws Exception {
        VoiceBridgeProcessService noGemini = new VoiceBridgeProcessService() {
            @Override
            String getGeminiApiKey() {
                return null;
            }
        };
        VoiceBridgeProcessService.WorkerLifecycleResult skippedMissingKey = noGemini.restoreWorkerIfReady("jwt-user-2");
        assertFalse(skippedMissingKey.success());
        assertEquals("skipped", skippedMissingKey.status());
        assertFalse(noGemini.isWorkerRunning());
        assertFalse(noGemini.isRunning());

        VoiceBridgeProcessService withGemini = new VoiceBridgeProcessService() {
            @Override
            String getGeminiApiKey() {
                return "test-gemini-key";
            }
        };
        VoiceBridgeProcessService.WorkerLifecycleResult skippedMissingJwt = withGemini.restoreWorkerIfReady("  ");
        assertFalse(skippedMissingJwt.success());
        assertEquals("skipped", skippedMissingJwt.status());

        // When worker is already alive, restoreWorkerIfReady reuses it without starting duplicates or generic Voice
        Process worker = spawnParentWithChild(resolvePythonExecutable());
        withGemini.setManagedProcessesForTest(null, worker, "fp-existing");
        VoiceBridgeProcessService.WorkerLifecycleResult reused = withGemini.restoreWorkerIfReady("jwt-user-2");
        assertTrue(reused.success());
        assertTrue(reused.running());
        assertEquals("running", reused.status());
        assertFalse(withGemini.isRunning(), "restoreWorkerIfReady must never start generic Voice");
        withGemini.stopWorker();
    }

    @Test
    void createProcessBuilderPropagatesConfiguredBackendUrlAndPreservesEnvForVoiceAndWorker() throws Exception {
        VoiceBridgeProcessService service = new VoiceBridgeProcessService();
        Path dummyScript = Path.of("voice_bridge_v2.py");
        Path dummyLog = Files.createTempFile("vb-env-test", ".log");
        try {
            ProcessBuilder voicePb = service.createProcessBuilder(dummyScript, "jwt-voice", dummyLog, false, null);
            assertEquals("http://127.0.0.1:8081", voicePb.environment().get("AIFORGE_BACKEND_URL"));
            assertEquals("jwt-voice", voicePb.environment().get("AIFORGE_JWT"));
            assertNull(voicePb.environment().get("AIFORGE_WORKER_MODE"));
            assertNull(voicePb.environment().get("AIFORGE_WORKSPACE_SESSION_ID"));

            ProcessBuilder workerPb = service.createProcessBuilder(dummyScript, "jwt-worker", dummyLog, true, "ws-test-99");
            assertEquals("http://127.0.0.1:8081", workerPb.environment().get("AIFORGE_BACKEND_URL"));
            assertEquals("jwt-worker", workerPb.environment().get("AIFORGE_JWT"));
            assertEquals("1", workerPb.environment().get("AIFORGE_WORKER_MODE"));
            assertEquals("ws-test-99", workerPb.environment().get("AIFORGE_WORKSPACE_SESSION_ID"));

            org.springframework.test.util.ReflectionTestUtils.setField(service, "serverPort", 9095);
            ProcessBuilder customPortPb = service.createProcessBuilder(dummyScript, "jwt-custom", dummyLog, false, null);
            assertEquals("http://127.0.0.1:9095", customPortPb.environment().get("AIFORGE_BACKEND_URL"));
        } finally {
            Files.deleteIfExists(dummyLog);
        }
    }
}
