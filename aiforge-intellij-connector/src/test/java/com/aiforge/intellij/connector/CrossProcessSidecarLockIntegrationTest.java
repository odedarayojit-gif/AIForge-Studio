package com.aiforge.intellij.connector;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Real independent OS cross-process sidecar lock interoperability tests.
 *
 * Verifies byte-range mutual exclusion across separate operating system processes:
 * Direction A: Backend JVM child process holds lock -> IntelliJ Connector in-process times out.
 * Direction B: IntelliJ Connector in-process holds lock -> Backend JVM child process times out.
 * Direction C: Python child process holds lock -> IntelliJ Connector in-process times out.
 * Direction D: IntelliJ Connector in-process holds lock -> Python child process times out.
 */
public class CrossProcessSidecarLockIntegrationTest {

    private final ProjectFileSidecarLock connectorLock = new ProjectFileSidecarLock();

    private static Path findJava26Executable() {
        Path jdk26 = Path.of("C:\\Program Files\\Java\\jdk-26.0.1\\bin\\java.exe");
        if (Files.exists(jdk26)) {
            return jdk26;
        }
        return Path.of(System.getProperty("java.home"), "bin", "java.exe");
    }

    private static Path findPythonExecutable() {
        Path venv = Path.of("voice-bridge/.venv/Scripts/python.exe").toAbsolutePath();
        if (Files.exists(venv)) {
            return venv;
        }
        Path venvParent = Path.of("../voice-bridge/.venv/Scripts/python.exe").toAbsolutePath().normalize();
        if (Files.exists(venvParent)) {
            return venvParent;
        }
        Path python314 = Path.of("C:\\Python314\\python.exe");
        if (Files.exists(python314)) {
            return python314;
        }
        return Path.of("python");
    }

    private static String getBackendClasspath() {
        Path backendClasses = Path.of("../backend/backend/target/classes").toAbsolutePath().normalize();
        if (!Files.exists(backendClasses)) {
            backendClasses = Path.of("backend/backend/target/classes").toAbsolutePath().normalize();
        }
        Path slf4jJar = Path.of(System.getProperty("user.home"), ".m2/repository/org/slf4j/slf4j-api/1.7.36/slf4j-api-1.7.36.jar");
        Path springContextJar = Path.of(System.getProperty("user.home"), ".m2/repository/org/springframework/spring-context/7.0.8/spring-context-7.0.8.jar");
        return backendClasses.toString() + ";" + slf4jJar.toString() + ";" + springContextJar.toString();
    }

    private static Path getPythonScriptPath() {
        Path p = Path.of("voice-bridge/project_file_lock.py").toAbsolutePath();
        if (Files.exists(p)) return p;
        return Path.of("../voice-bridge/project_file_lock.py").toAbsolutePath().normalize();
    }

    @Test
    @DisplayName("Direction A: Backend JVM child process acquires lock -> IntelliJ connector times out safely")
    void testDirectionA_BackendChildHoldsLock_ConnectorTimesOut(@TempDir Path tempDir) throws Exception {
        String relativePath = "src/main/ServiceA.java";
        Path readyFile = tempDir.resolve("backend_ready.flag");

        Path javaExe = findJava26Executable();
        String backendCp = getBackendClasspath();

        // 1. Launch independent Backend JVM process to acquire and hold the lock for 1200ms
        ProcessBuilder pb = new ProcessBuilder(
                javaExe.toString(),
                "-cp", backendCp,
                "com.aiforge.backend.service.ProjectFileSidecarLock",
                "hold",
                tempDir.toAbsolutePath().toString(),
                relativePath,
                "1200",
                readyFile.toAbsolutePath().toString()
        );
        pb.redirectErrorStream(true);
        Process backendProc = pb.start();

        try {
            // Wait for child process to signal LOCKED
            long waitDeadline = System.currentTimeMillis() + 5000;
            while (!Files.exists(readyFile) && System.currentTimeMillis() < waitDeadline) {
                if (!backendProc.isAlive()) {
                    String output = new String(backendProc.getInputStream().readAllBytes());
                    fail("Backend child process exited prematurely with code " + backendProc.exitValue() + ": " + output);
                }
                Thread.sleep(50);
            }
            assertTrue(Files.exists(readyFile), "Backend child process failed to acquire lock in time");

            // 2. Connector in-process attempts to acquire with 150ms timeout -> MUST throw TimeoutException
            assertThrows(TimeoutException.class, () -> {
                connectorLock.acquireLock(tempDir, relativePath, Duration.ofMillis(150));
            }, "Connector must fail closed with TimeoutException while Backend OS process holds lock");

            // 3. Wait for Backend child process to finish holding and release
            boolean exited = backendProc.waitFor(5, TimeUnit.SECONDS);
            assertTrue(exited, "Backend child process did not exit within timeout");
            assertEquals(0, backendProc.exitValue());

            // 4. After Backend child release, Connector in-process acquires successfully
            try (ProjectFileSidecarLock.SidecarLockHandle handle =
                         connectorLock.acquireLock(tempDir, relativePath, Duration.ofSeconds(2))) {
                assertTrue(handle.isValid(), "Connector must acquire lock after Backend child process releases it");
            }
        } finally {
            if (backendProc.isAlive()) {
                backendProc.destroyForcibly();
            }
        }
    }

    @Test
    @DisplayName("Direction B: IntelliJ connector holds lock -> Backend JVM child process times out")
    void testDirectionB_ConnectorHoldsLock_BackendChildTimesOut(@TempDir Path tempDir) throws Exception {
        String relativePath = "src/main/ServiceB.java";
        Path javaExe = findJava26Executable();
        String backendCp = getBackendClasspath();

        // 1. Connector in-process acquires OS sidecar lock
        try (ProjectFileSidecarLock.SidecarLockHandle handle =
                     connectorLock.acquireLock(tempDir, relativePath, Duration.ofSeconds(4))) {
            assertTrue(handle.isValid());

            // 2. Launch independent Backend JVM child process attempting try-acquire with 150ms timeout
            ProcessBuilder pb1 = new ProcessBuilder(
                    javaExe.toString(),
                    "-cp", backendCp,
                    "com.aiforge.backend.service.ProjectFileSidecarLock",
                    "try-acquire",
                    tempDir.toAbsolutePath().toString(),
                    relativePath,
                    "150"
            );
            pb1.redirectErrorStream(true);
            Process p1 = pb1.start();
            String p1Output = new String(p1.getInputStream().readAllBytes());
            boolean exited1 = p1.waitFor(5, TimeUnit.SECONDS);
            assertTrue(exited1);
            assertEquals(2, p1.exitValue(), "Backend child process must exit with code 2 (TIMEOUT). Output: " + p1Output);
        }

        // 3. After Connector in-process releases lock, Backend child process acquires successfully
        ProcessBuilder pb2 = new ProcessBuilder(
                javaExe.toString(),
                "-cp", backendCp,
                "com.aiforge.backend.service.ProjectFileSidecarLock",
                "try-acquire",
                tempDir.toAbsolutePath().toString(),
                relativePath,
                "2000"
        );
        pb2.redirectErrorStream(true);
        Process p2 = pb2.start();
        String p2Output = new String(p2.getInputStream().readAllBytes());
        boolean exited2 = p2.waitFor(5, TimeUnit.SECONDS);
        assertTrue(exited2);
        assertEquals(0, p2.exitValue(), "Backend child process must acquire successfully after release. Output: " + p2Output);
    }

    @Test
    @DisplayName("Direction C: Python child process acquires lock -> IntelliJ connector times out safely")
    void testDirectionC_PythonChildHoldsLock_ConnectorTimesOut(@TempDir Path tempDir) throws Exception {
        Path pythonExe = findPythonExecutable();
        Path pythonScript = getPythonScriptPath();
        String relativePath = "src/main/ServiceC.java";
        Path readyFile = tempDir.resolve("python_ready.flag");

        // 1. Launch independent Python process to acquire and hold the lock for 1200ms
        ProcessBuilder pb = new ProcessBuilder(
                pythonExe.toString(),
                pythonScript.toString(),
                "hold",
                tempDir.toAbsolutePath().toString(),
                relativePath,
                "1200",
                readyFile.toAbsolutePath().toString()
        );
        pb.redirectErrorStream(true);
        Process pyProc = pb.start();

        try {
            long waitDeadline = System.currentTimeMillis() + 5000;
            while (!Files.exists(readyFile) && System.currentTimeMillis() < waitDeadline) {
                if (!pyProc.isAlive()) {
                    String output = new String(pyProc.getInputStream().readAllBytes());
                    fail("Python child process exited prematurely with code " + pyProc.exitValue() + ": " + output);
                }
                Thread.sleep(50);
            }
            assertTrue(Files.exists(readyFile), "Python child process failed to acquire lock in time");

            // 2. Connector in-process attempts acquire with 150ms timeout -> MUST throw TimeoutException
            assertThrows(TimeoutException.class, () -> {
                connectorLock.acquireLock(tempDir, relativePath, Duration.ofMillis(150));
            }, "Connector must time out while Python OS process holds lock");

            // 3. Wait for Python child process to exit
            boolean exited = pyProc.waitFor(5, TimeUnit.SECONDS);
            assertTrue(exited);
            assertEquals(0, pyProc.exitValue());

            // 4. After Python release, Connector acquires successfully
            try (ProjectFileSidecarLock.SidecarLockHandle handle =
                         connectorLock.acquireLock(tempDir, relativePath, Duration.ofSeconds(2))) {
                assertTrue(handle.isValid());
            }
        } finally {
            if (pyProc.isAlive()) {
                pyProc.destroyForcibly();
            }
        }
    }

    @Test
    @DisplayName("Direction D: IntelliJ connector holds lock -> Python child process times out")
    void testDirectionD_ConnectorHoldsLock_PythonChildTimesOut(@TempDir Path tempDir) throws Exception {
        Path pythonExe = findPythonExecutable();
        Path pythonScript = getPythonScriptPath();
        String relativePath = "src/main/ServiceD.java";

        // 1. Connector in-process acquires OS sidecar lock
        try (ProjectFileSidecarLock.SidecarLockHandle handle =
                     connectorLock.acquireLock(tempDir, relativePath, Duration.ofSeconds(4))) {
            assertTrue(handle.isValid());

            // 2. Launch independent Python process attempting try-acquire with 150ms timeout
            ProcessBuilder pb1 = new ProcessBuilder(
                    pythonExe.toString(),
                    pythonScript.toString(),
                    "try-acquire",
                    tempDir.toAbsolutePath().toString(),
                    relativePath,
                    "150"
            );
            pb1.redirectErrorStream(true);
            Process p1 = pb1.start();
            String p1Output = new String(p1.getInputStream().readAllBytes());
            boolean exited1 = p1.waitFor(5, TimeUnit.SECONDS);
            assertTrue(exited1);
            assertEquals(2, p1.exitValue(), "Python child process must exit with code 2 (TIMEOUT). Output: " + p1Output);
        }

        // 3. After Connector in-process releases lock, Python child process acquires successfully
        ProcessBuilder pb2 = new ProcessBuilder(
                pythonExe.toString(),
                pythonScript.toString(),
                "try-acquire",
                tempDir.toAbsolutePath().toString(),
                relativePath,
                "2000"
        );
        pb2.redirectErrorStream(true);
        Process p2 = pb2.start();
        String p2Output = new String(p2.getInputStream().readAllBytes());
        boolean exited2 = p2.waitFor(5, TimeUnit.SECONDS);
        assertTrue(exited2);
        assertEquals(0, p2.exitValue(), "Python child process must acquire successfully after release. Output: " + p2Output);
    }
}
