package com.aiforge.backend.service;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.text.Normalizer;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

public class ProjectFileSidecarLockTest {

    @TempDir
    Path tempDir;

    private ProjectFileSidecarLock lockManager;

    @BeforeEach
    void setUp() {
        lockManager = new ProjectFileSidecarLock();
    }

    private Path findPythonExecutable() {
        // Find voice-bridge/.venv/Scripts/python.exe relative to user.dir
        Path current = Path.of(System.getProperty("user.dir")).toAbsolutePath();
        Path candidate1 = current.getParent().getParent().resolve("voice-bridge/.venv/Scripts/python.exe");
        if (Files.exists(candidate1)) {
            return candidate1;
        }
        Path candidate2 = current.resolve("../../voice-bridge/.venv/Scripts/python.exe").normalize();
        if (Files.exists(candidate2)) {
            return candidate2;
        }
        Path candidate3 = current.resolve("voice-bridge/.venv/Scripts/python.exe").normalize();
        if (Files.exists(candidate3)) {
            return candidate3;
        }
        return null;
    }

    // Case I: Path normalization and SHA-256 hash parity matching Python
    @Test
    void testCaseI_PathNormalizationAndHashParity() {
        String canonicalTarget = "src/main/app.java";
        String expectedHash = "61e5e759b7b84122d8ea608fbe1c5eed8a3d4793db8ba5666356374d79bcbba3";

        String[] testCases = new String[]{
                "src/main/App.java",
                "SRC/MAIN/APP.JAVA",
                ".\\src\\main\\App.java",
                "src//main///App.java",
                "./src/./main/App.java",
                "src/main/App.java/"
        };

        for (String path : testCases) {
            String canonical = ProjectFileSidecarLock.canonicalizePath(path, true);
            assertEquals(canonicalTarget, canonical, "Canonical path mismatch for: " + path);

            String hash = ProjectFileSidecarLock.computeLockFileHash(path);
            assertEquals(expectedHash, hash, "Hash parity mismatch for: " + path);
        }

        // Unicode NFC parity test
        String cafeNfc = "src/main/caf\u00e9.txt";
        String cafeNfd = Normalizer.normalize(cafeNfc, Normalizer.Form.NFD);
        String expectedCafeHash = "9bbd7e01d417c3e85e4e54cafea2cc445bbff546d4c08a4c332b871248dab598";

        assertEquals("src/main/caf\u00e9.txt", ProjectFileSidecarLock.canonicalizePath(cafeNfc, true));
        assertEquals("src/main/caf\u00e9.txt", ProjectFileSidecarLock.canonicalizePath(cafeNfd, true));
        assertEquals(expectedCafeHash, ProjectFileSidecarLock.computeLockFileHash(cafeNfc));
        assertEquals(expectedCafeHash, ProjectFileSidecarLock.computeLockFileHash(cafeNfd));

        // Path traversal rejection
        assertThrows(IllegalArgumentException.class, () -> ProjectFileSidecarLock.canonicalizePath("../outside.txt", true));
        assertThrows(IllegalArgumentException.class, () -> ProjectFileSidecarLock.canonicalizePath("src/../../outside.txt", true));
        assertThrows(IllegalArgumentException.class, () -> ProjectFileSidecarLock.canonicalizePath("", true));
        assertThrows(IllegalArgumentException.class, () -> ProjectFileSidecarLock.canonicalizePath("   ", true));
        assertThrows(IllegalArgumentException.class, () -> ProjectFileSidecarLock.canonicalizePath("C:/abs/path.java", true));

        // Absolute, rooted, UNC, drive-letter, and device namespace path rejections
        String[] prohibitedPaths = new String[]{
                // POSIX absolute
                "/etc/passwd",
                "/var/log/syslog",
                // Windows root-relative
                "\\Windows\\win.ini",
                "\\boot.ini",
                // UNC
                "\\\\server\\share\\file.txt",
                "\\\\127.0.0.1\\c$\\secret.txt",
                // Forward-slash UNC/rooted
                "//server/share/file.txt",
                "//localhost/share/file.txt",
                // Windows drive absolute
                "C:\\Windows\\win.ini",
                "C:/Windows/win.ini",
                "D:\\projects\\file.txt",
                "d:/projects/file.txt",
                // Windows device namespaces
                "\\\\?\\C:\\Windows\\win.ini",
                "\\\\?\\UNC\\server\\share\\file.txt",
                "\\\\.\\COM1",
                "\\\\.\\pipe\\test",
                "//?/C:/Windows/win.ini",
                "//./COM1",
                // Disguised absolute / rooted paths behind ./
                ".//etc/passwd",
                ".\\\\Windows\\win.ini",
                ".\\C:\\Windows\\win.ini",
                "./C:/Windows/win.ini",
                // Empty / root directory dot
                ".",
                "./",
                ".\\"
        };

        for (String path : prohibitedPaths) {
            assertThrows(IllegalArgumentException.class,
                    () -> ProjectFileSidecarLock.canonicalizePath(path, true),
                    "Expected rejection for path (case-insensitive): " + path);
            assertThrows(IllegalArgumentException.class,
                    () -> ProjectFileSidecarLock.canonicalizePath(path, false),
                    "Expected rejection for path (case-sensitive): " + path);
            assertThrows(IllegalArgumentException.class,
                    () -> ProjectFileSidecarLock.computeLockFileHash(path),
                    "Expected computeLockFileHash rejection for path: " + path);
        }
    }

    // Case D: Two Java threads in same JVM serialize without OverlappingFileLockException
    @Test
    void testCaseD_ThreadsSerializeWithoutOverlappingFileLockException() throws Exception {
        String filePath = "src/main/Service.java";
        int threadCount = 4;
        ExecutorService executor = Executors.newFixedThreadPool(threadCount);
        CountDownLatch startLatch = new CountDownLatch(1);
        CountDownLatch finishLatch = new CountDownLatch(threadCount);

        AtomicInteger concurrencyCounter = new AtomicInteger(0);
        AtomicInteger maxConcurrencyObserved = new AtomicInteger(0);
        List<Throwable> errors = new CopyOnWriteArrayList<>();

        for (int i = 0; i < threadCount; i++) {
            executor.submit(() -> {
                try {
                    startLatch.await();
                    try (ProjectFileSidecarLock.SidecarLockHandle handle = lockManager.acquireLock(tempDir, filePath, Duration.ofSeconds(5))) {
                        assertTrue(handle.isValid());
                        int current = concurrencyCounter.incrementAndGet();
                        maxConcurrencyObserved.accumulateAndGet(current, Math::max);
                        Thread.sleep(50);
                        concurrencyCounter.decrementAndGet();
                    }
                } catch (Throwable t) {
                    errors.add(t);
                } finally {
                    finishLatch.countDown();
                }
            });
        }

        startLatch.countDown();
        boolean completed = finishLatch.await(10, TimeUnit.SECONDS);
        executor.shutdown();

        assertTrue(completed, "Threads timed out");
        assertTrue(errors.isEmpty(), "Errors occurred during JVM thread locking: " + errors);
        assertEquals(1, maxConcurrencyObserved.get(), "Concurrency violated: multiple threads held the lock simultaneously");
    }

    // Case F: Lock acquisition timeout works when lock is held
    @Test
    void testCaseF_AcquisitionTimeout() throws Exception {
        String filePath = "src/main/Data.java";
        ProjectFileSidecarLock.SidecarLockHandle handle1 = lockManager.acquireLock(tempDir, filePath, Duration.ofSeconds(1));
        assertTrue(handle1.isValid());

        try {
            long startNanos = System.nanoTime();
            assertThrows(TimeoutException.class, () -> {
                lockManager.acquireLock(tempDir, filePath, Duration.ofMillis(150));
            });
            long elapsedMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos);
            assertTrue(elapsedMillis >= 100, "Timeout elapsed too quickly: " + elapsedMillis + "ms");
            assertTrue(elapsedMillis < 1000, "Timeout took too long: " + elapsedMillis + "ms");
        } finally {
            handle1.close();
        }
    }

    // Case H: Lock sidecar .lock file remains present on disk after release and termination
    @Test
    void testCaseH_SidecarFilePersistsAfterRelease() throws Exception {
        String filePath = "src/main/Persistent.java";
        Path lockFilePath = ProjectFileSidecarLock.resolveLockFilePath(tempDir, filePath);

        try (ProjectFileSidecarLock.SidecarLockHandle handle = lockManager.acquireLock(tempDir, filePath)) {
            assertTrue(handle.isValid());
            assertTrue(Files.exists(lockFilePath), "Sidecar lock file should exist during acquisition");
        }

        // Must still exist after release (never deleted or truncated)
        assertTrue(Files.exists(lockFilePath), "Sidecar lock file was deleted on release");

        // Second acquisition succeeds
        try (ProjectFileSidecarLock.SidecarLockHandle handle2 = lockManager.acquireLock(tempDir, filePath)) {
            assertTrue(handle2.isValid());
            assertTrue(Files.exists(lockFilePath));
        }

        assertTrue(Files.exists(lockFilePath), "Sidecar lock file was deleted on second release");
    }

    // Multi-file lock: alphabetical sorting, atomic acquire, and reverse rollback
    @Test
    void testMultiFileLockOrderingAndRollback() throws Exception {
        List<String> paths = List.of("zebra.txt", "alpha.txt", "middle.txt");

        try (ProjectFileSidecarLock.MultiSidecarLockHandle multi = lockManager.acquireMultiLocks(tempDir, paths, Duration.ofSeconds(3))) {
            assertEquals(3, multi.getHandles().size());
            for (ProjectFileSidecarLock.SidecarLockHandle h : multi.getHandles()) {
                assertTrue(h.isValid());
            }
        }

        // Test rollback when one file is contended
        ProjectFileSidecarLock.SidecarLockHandle conflictHandle = lockManager.acquireLock(tempDir, "middle.txt", Duration.ofSeconds(2));
        try {
            assertThrows(TimeoutException.class, () -> {
                lockManager.acquireMultiLocks(tempDir, paths, Duration.ofMillis(150));
            });

            // Verify alpha.txt was rolled back and is not held
            try (ProjectFileSidecarLock.SidecarLockHandle alphaHandle = lockManager.acquireLock(tempDir, "alpha.txt", Duration.ofMillis(100))) {
                assertTrue(alphaHandle.isValid());
            }
        } finally {
            conflictHandle.close();
        }
    }

    // Case A & C: Python holds sidecar lock; Java fails to acquire until Python releases
    @Test
    void testCaseA_And_C_PythonHoldsLock_JavaBlocksUntilRelease() throws Exception {
        Path pythonExe = findPythonExecutable();
        if (pythonExe == null) {
            System.out.println("Skipping Python interop test: Python executable not found");
            return;
        }

        String filePath = "interop/fileA.txt";
        Path syncFile = tempDir.resolve("python_locked.flag");
        Path releaseFile = tempDir.resolve("release_python.flag");
        Path voiceBridgeDir = pythonExe.getParent().getParent().getParent();

        String pythonScript = String.format(
                "import sys, time\n" +
                "from pathlib import Path\n" +
                "sys.path.insert(0, %s)\n" +
                "from project_file_lock import ProjectFileSidecarLock\n" +
                "root = Path(%s)\n" +
                "sync = Path(%s)\n" +
                "rel = Path(%s)\n" +
                "lock = ProjectFileSidecarLock(root, %s, timeout=5.0)\n" +
                "lock.acquire()\n" +
                "sync.write_text('LOCKED')\n" +
                "while not rel.exists():\n" +
                "    time.sleep(0.05)\n" +
                "lock.release()\n",
                formatPythonPath(voiceBridgeDir.toString()),
                formatPythonPath(tempDir.toString()),
                formatPythonPath(syncFile.toString()),
                formatPythonPath(releaseFile.toString()),
                formatPythonPath(filePath)
        );

        Path scriptFileA = tempDir.resolve("script_case_a.py");
        Files.writeString(scriptFileA, pythonScript);

        ProcessBuilder pb = new ProcessBuilder(pythonExe.toString(), scriptFileA.toString());
        pb.redirectErrorStream(true);
        Process pyProcess = pb.start();

        try {
            // Wait for Python to acquire the lock
            long waitDeadline = System.currentTimeMillis() + 5000;
            while (!Files.exists(syncFile) && System.currentTimeMillis() < waitDeadline) {
                if (!pyProcess.isAlive()) {
                    String output = new String(pyProcess.getInputStream().readAllBytes());
                    fail("Python process exited prematurely with code " + pyProcess.exitValue() + ": " + output);
                }
                Thread.sleep(50);
            }
            assertTrue(Files.exists(syncFile), "Python process failed to acquire lock in time");

            // Case A: Java fails to acquire while Python holds lock
            assertThrows(TimeoutException.class, () -> {
                lockManager.acquireLock(tempDir, filePath, Duration.ofMillis(150));
            });

            // Case C: Signal Python to release
            Files.writeString(releaseFile, "RELEASE");
            boolean exited = pyProcess.waitFor(5, TimeUnit.SECONDS);
            assertTrue(exited, "Python process did not exit after release signal");
            assertEquals(0, pyProcess.exitValue());

            // After release, Java acquires successfully without orphaned lock state
            try (ProjectFileSidecarLock.SidecarLockHandle handle = lockManager.acquireLock(tempDir, filePath, Duration.ofSeconds(2))) {
                assertTrue(handle.isValid());
            }
        } finally {
            if (pyProcess.isAlive()) {
                pyProcess.destroyForcibly();
            }
        }
    }

    // Case B: Java holds sidecar lock; Python process fails to acquire until Java releases
    @Test
    void testCaseB_JavaHoldsLock_PythonBlocksUntilRelease() throws Exception {
        Path pythonExe = findPythonExecutable();
        if (pythonExe == null) {
            System.out.println("Skipping Python interop test: Python executable not found");
            return;
        }

        String filePath = "interop/fileB.txt";
        Path voiceBridgeDir = pythonExe.getParent().getParent().getParent();

        // 1. Java acquires lock
        try (ProjectFileSidecarLock.SidecarLockHandle javaHandle = lockManager.acquireLock(tempDir, filePath, Duration.ofSeconds(3))) {
            assertTrue(javaHandle.isValid());

            // 2. Python attempts to acquire with 150ms timeout -> should exit with code 2 (TimeoutError)
            String pythonTryScript = String.format(
                    "import sys\n" +
                    "from pathlib import Path\n" +
                    "sys.path.insert(0, %s)\n" +
                    "from project_file_lock import ProjectFileSidecarLock\n" +
                    "root = Path(%s)\n" +
                    "lock = ProjectFileSidecarLock(root, %s, timeout=0.15)\n" +
                    "try:\n" +
                    "    lock.acquire()\n" +
                    "    lock.release()\n" +
                    "    sys.exit(0)\n" +
                    "except TimeoutError:\n" +
                    "    sys.exit(2)\n",
                    formatPythonPath(voiceBridgeDir.toString()),
                    formatPythonPath(tempDir.toString()),
                    formatPythonPath(filePath)
            );

            Path tryScriptFile = tempDir.resolve("script_case_b_try.py");
            Files.writeString(tryScriptFile, pythonTryScript);
            ProcessBuilder pb1 = new ProcessBuilder(pythonExe.toString(), tryScriptFile.toString());
            pb1.redirectErrorStream(true);
            Process p1 = pb1.start();
            String p1Output = new String(p1.getInputStream().readAllBytes());
            boolean exited = p1.waitFor(5, TimeUnit.SECONDS);
            assertTrue(exited);
            assertEquals(2, p1.exitValue(), "Python should have timed out with exit code 2. Output: " + p1Output);
        }

        // 3. After Java release, Python acquires successfully
        String pythonSuccessScript = String.format(
                "import sys\n" +
                "from pathlib import Path\n" +
                "sys.path.insert(0, %s)\n" +
                "from project_file_lock import ProjectFileSidecarLock\n" +
                "root = Path(%s)\n" +
                "lock = ProjectFileSidecarLock(root, %s, timeout=2.0)\n" +
                "lock.acquire()\n" +
                "lock.release()\n" +
                "sys.exit(0)\n",
                formatPythonPath(voiceBridgeDir.toString()),
                formatPythonPath(tempDir.toString()),
                formatPythonPath(filePath)
        );

        Path successScriptFile = tempDir.resolve("script_case_b_success.py");
        Files.writeString(successScriptFile, pythonSuccessScript);
        ProcessBuilder pb2 = new ProcessBuilder(pythonExe.toString(), successScriptFile.toString());
        pb2.redirectErrorStream(true);
        Process p2 = pb2.start();
        String p2Output = new String(p2.getInputStream().readAllBytes());
        boolean p2Exited = p2.waitFor(5, TimeUnit.SECONDS);
        assertTrue(p2Exited);
        assertEquals(0, p2.exitValue(), "Python should succeed after Java released lock. Output: " + p2Output);
    }

    // Case G: Python process termination / crash automatically releases OS lock (Windows kernel cleanup)
    @Test
    void testCaseG_ProcessTerminationReleasesLock() throws Exception {
        Path pythonExe = findPythonExecutable();
        if (pythonExe == null) {
            System.out.println("Skipping Python interop test: Python executable not found");
            return;
        }

        String filePath = "interop/fileG.txt";
        Path syncFile = tempDir.resolve("python_crashed_locked.flag");
        Path voiceBridgeDir = pythonExe.getParent().getParent().getParent();

        String pythonScript = String.format(
                "import sys, time\n" +
                "from pathlib import Path\n" +
                "sys.path.insert(0, %s)\n" +
                "from project_file_lock import ProjectFileSidecarLock\n" +
                "root = Path(%s)\n" +
                "sync = Path(%s)\n" +
                "lock = ProjectFileSidecarLock(root, %s, timeout=5.0)\n" +
                "lock.acquire()\n" +
                "sync.write_text('LOCKED')\n" +
                "while True:\n" +
                "    time.sleep(0.5)\n",
                formatPythonPath(voiceBridgeDir.toString()),
                formatPythonPath(tempDir.toString()),
                formatPythonPath(syncFile.toString()),
                formatPythonPath(filePath)
        );

        Path scriptFileG = tempDir.resolve("script_case_g.py");
        Files.writeString(scriptFileG, pythonScript);

        ProcessBuilder pb = new ProcessBuilder(pythonExe.toString(), scriptFileG.toString());
        pb.redirectErrorStream(true);
        Process pyProcess = pb.start();

        try {
            long waitDeadline = System.currentTimeMillis() + 5000;
            while (!Files.exists(syncFile) && System.currentTimeMillis() < waitDeadline) {
                if (!pyProcess.isAlive()) {
                    String output = new String(pyProcess.getInputStream().readAllBytes());
                    fail("Python process exited prematurely with code " + pyProcess.exitValue() + ": " + output);
                }
                Thread.sleep(50);
            }
            assertTrue(Files.exists(syncFile), "Python process failed to acquire lock in time");

            // Java cannot acquire while Python process is running
            assertThrows(TimeoutException.class, () -> {
                lockManager.acquireLock(tempDir, filePath, Duration.ofMillis(150));
            });

            // Kill Python process abruptly simulating crash
            pyProcess.destroyForcibly();
            pyProcess.waitFor(5, TimeUnit.SECONDS);

            // Windows kernel must have released the OS lock: Java acquires successfully
            try (ProjectFileSidecarLock.SidecarLockHandle handle = lockManager.acquireLock(tempDir, filePath, Duration.ofSeconds(2))) {
                assertTrue(handle.isValid());
            }
        } finally {
            if (pyProcess.isAlive()) {
                pyProcess.destroyForcibly();
            }
        }
    }

    // Case H: Backend in-process holds lock; independent IntelliJ connector OS process times out
    @Test
    void testCaseH_BackendHoldsLock_IntelliJConnectorProcessTimesOut() throws Exception {
        String filePath = "interop/fileH.txt";
        Path javaExe = Path.of(System.getProperty("java.home"), "bin", "java.exe");
        Path connectorClasses = Path.of("../../aiforge-intellij-connector/build/classes/java/main").toAbsolutePath().normalize();
        if (!Files.exists(connectorClasses)) {
            connectorClasses = Path.of("../aiforge-intellij-connector/build/classes/java/main").toAbsolutePath().normalize();
        }
        if (!Files.exists(connectorClasses)) {
            System.out.println("Skipping connector interop test: connector classes not found at " + connectorClasses);
            return;
        }

        // 1. Backend in-process acquires lock
        try (ProjectFileSidecarLock.SidecarLockHandle handle = lockManager.acquireLock(tempDir, filePath, Duration.ofSeconds(4))) {
            assertTrue(handle.isValid());

            // 2. Spawn independent IntelliJ connector child process attempting try-acquire
            ProcessBuilder pb = new ProcessBuilder(
                    javaExe.toString(),
                    "-cp", connectorClasses.toString(),
                    "com.aiforge.intellij.connector.ProjectFileSidecarLock",
                    "try-acquire",
                    tempDir.toAbsolutePath().toString(),
                    filePath,
                    "150"
            );
            pb.redirectErrorStream(true);
            Process p = pb.start();
            String output = new String(p.getInputStream().readAllBytes());
            boolean exited = p.waitFor(5, TimeUnit.SECONDS);
            assertTrue(exited);
            assertEquals(2, p.exitValue(), "IntelliJ connector process must exit with code 2 (TIMEOUT). Output: " + output);
        }

        // 3. After backend releases lock, connector process acquires successfully
        ProcessBuilder pb2 = new ProcessBuilder(
                javaExe.toString(),
                "-cp", connectorClasses.toString(),
                "com.aiforge.intellij.connector.ProjectFileSidecarLock",
                "try-acquire",
                tempDir.toAbsolutePath().toString(),
                filePath,
                "2000"
        );
        pb2.redirectErrorStream(true);
        Process p2 = pb2.start();
        String output2 = new String(p2.getInputStream().readAllBytes());
        boolean exited2 = p2.waitFor(5, TimeUnit.SECONDS);
        assertTrue(exited2);
        assertEquals(0, p2.exitValue(), "IntelliJ connector process must acquire successfully after backend releases lock. Output: " + output2);
    }

    // Case I: Independent IntelliJ connector OS process holds lock; backend in-process times out
    @Test
    void testCaseI_IntelliJConnectorProcessHoldsLock_BackendTimesOut() throws Exception {
        String filePath = "interop/fileI.txt";
        Path javaExe = Path.of(System.getProperty("java.home"), "bin", "java.exe");
        Path connectorClasses = Path.of("../../aiforge-intellij-connector/build/classes/java/main").toAbsolutePath().normalize();
        if (!Files.exists(connectorClasses)) {
            connectorClasses = Path.of("../aiforge-intellij-connector/build/classes/java/main").toAbsolutePath().normalize();
        }
        if (!Files.exists(connectorClasses)) {
            System.out.println("Skipping connector interop test: connector classes not found at " + connectorClasses);
            return;
        }

        Path readyFile = tempDir.resolve("connector_ready.flag");

        // 1. Spawn independent IntelliJ connector child process holding lock for 1200ms
        ProcessBuilder pb = new ProcessBuilder(
                javaExe.toString(),
                "-cp", connectorClasses.toString(),
                "com.aiforge.intellij.connector.ProjectFileSidecarLock",
                "hold",
                tempDir.toAbsolutePath().toString(),
                filePath,
                "1200",
                readyFile.toAbsolutePath().toString()
        );
        pb.redirectErrorStream(true);
        Process connectorProc = pb.start();

        try {
            long waitDeadline = System.currentTimeMillis() + 5000;
            while (!Files.exists(readyFile) && System.currentTimeMillis() < waitDeadline) {
                if (!connectorProc.isAlive()) {
                    String output = new String(connectorProc.getInputStream().readAllBytes());
                    fail("Connector child process exited prematurely with code " + connectorProc.exitValue() + ": " + output);
                }
                Thread.sleep(50);
            }
            assertTrue(Files.exists(readyFile), "Connector child process failed to acquire lock in time");

            // 2. Backend in-process attempts to acquire with 150ms timeout -> MUST throw TimeoutException
            assertThrows(TimeoutException.class, () -> {
                lockManager.acquireLock(tempDir, filePath, Duration.ofMillis(150));
            }, "Backend must time out while IntelliJ connector OS process holds lock");

            // 3. Wait for connector process to exit
            boolean exited = connectorProc.waitFor(5, TimeUnit.SECONDS);
            assertTrue(exited);
            assertEquals(0, connectorProc.exitValue());

            // 4. After connector release, backend in-process acquires successfully
            try (ProjectFileSidecarLock.SidecarLockHandle handle = lockManager.acquireLock(tempDir, filePath, Duration.ofSeconds(2))) {
                assertTrue(handle.isValid());
            }
        } finally {
            if (connectorProc.isAlive()) {
                connectorProc.destroyForcibly();
            }
        }
    }

    private static String formatPythonPath(String p) {
        return "r'" + p.replace('\\', '/') + "'";
    }
}
