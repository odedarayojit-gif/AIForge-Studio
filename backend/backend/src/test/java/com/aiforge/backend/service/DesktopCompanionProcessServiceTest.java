package com.aiforge.backend.service;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class DesktopCompanionProcessServiceTest {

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
        return Files.exists(venvPython) ? venvPython.toString() : "python";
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
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (System.nanoTime() < deadline) {
            if (!p.toHandle().descendants().toList().isEmpty()) {
                break;
            }
            Thread.sleep(50);
        }
        return p;
    }

    @Test
    void stopTerminatesCompanionParentAndChildTreeWhileUnrelatedSurvives() throws Exception {
        String pythonExe = resolvePythonExecutable();
        Process companion = spawnParentWithChild(pythonExe);
        Process unrelated = spawnParentWithChild(pythonExe);

        List<ProcessHandle> companionDescendants = companion.toHandle().descendants().toList();
        List<ProcessHandle> unrelatedDescendants = unrelated.toHandle().descendants().toList();
        assertFalse(companionDescendants.isEmpty());
        assertFalse(unrelatedDescendants.isEmpty());

        DesktopCompanionProcessService service = new DesktopCompanionProcessService();
        service.setCompanionProcessForTest(companion);

        DesktopCompanionProcessService.DesktopCompanionResult firstStop = service.stop();
        assertTrue(firstStop.success());
        assertFalse(firstStop.running());
        assertFalse(service.isRunning());
        assertFalse(companion.isAlive(), "Companion parent must be terminated");
        for (ProcessHandle child : companionDescendants) {
            assertFalse(child.isAlive(), "Companion child must be terminated: pid=" + child.pid());
        }

        assertTrue(unrelated.isAlive(), "Unrelated process must remain alive");
        for (ProcessHandle child : unrelatedDescendants) {
            assertTrue(child.isAlive(), "Unrelated child must remain alive");
        }

        // Repeated stop is idempotent and safe
        DesktopCompanionProcessService.DesktopCompanionResult secondStop = service.stop();
        assertTrue(secondStop.success());
        assertFalse(secondStop.running());
        assertEquals("Desktop Companion is not running.", secondStop.message());
    }

    @Test
    void shutdownPreDestroyTerminatesCompanionParentAndChildTree() throws Exception {
        String pythonExe = resolvePythonExecutable();
        Process companion = spawnParentWithChild(pythonExe);
        List<ProcessHandle> descendants = companion.toHandle().descendants().toList();
        assertFalse(descendants.isEmpty());

        DesktopCompanionProcessService service = new DesktopCompanionProcessService();
        service.setCompanionProcessForTest(companion);

        service.shutdown();

        assertFalse(service.isRunning());
        assertFalse(companion.isAlive());
        for (ProcessHandle child : descendants) {
            assertFalse(child.isAlive(), "Companion child must not be orphaned on @PreDestroy shutdown");
        }
    }

    @Test
    void stopReportsFailureWhenOwnedProcessRemainsAlive() throws Exception {
        Process stubborn = mock(Process.class);
        when(stubborn.isAlive()).thenReturn(true);
        when(stubborn.toHandle()).thenThrow(new UnsupportedOperationException("mock handle"));
        when(stubborn.waitFor(anyLong(), any(TimeUnit.class))).thenReturn(false);

        DesktopCompanionProcessService service = new DesktopCompanionProcessService();
        service.setCompanionProcessForTest(stubborn);

        DesktopCompanionProcessService.DesktopCompanionResult result = service.stop();
        assertFalse(result.success());
        assertTrue(result.running());
        assertTrue(result.message().contains("did not exit cleanly"));
    }
}
