package com.aiforge.intellij.connector;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Tests for {@link ProjectFileSidecarLock}.
 *
 * Verifies OS-level mutual exclusion, cross-thread/cross-process lock coordination,
 * lock derivation parity, and resource cleanup under contention and timeouts.
 */
public class ProjectFileSidecarLockTest {

    private final ProjectFileSidecarLock lockManager = new ProjectFileSidecarLock();

    @Test
    @DisplayName("Canonical path normalization matches backend specification")
    void testCanonicalizePath() {
        assertEquals("src/main/App.java", ProjectFileSidecarLock.canonicalizePath("src\\main\\App.java", false));
        assertEquals("src/main/app.java", ProjectFileSidecarLock.canonicalizePath("src\\main\\App.java", true));
        assertEquals("src/main/App.java", ProjectFileSidecarLock.canonicalizePath("  ./src//main/./App.java  ", false));

        // Path traversal rejection
        assertThrows(IllegalArgumentException.class, () -> ProjectFileSidecarLock.canonicalizePath("../secret.txt"));
        assertThrows(IllegalArgumentException.class, () -> ProjectFileSidecarLock.canonicalizePath("src/../../secret.txt"));

        // Absolute / rooted path rejection
        assertThrows(IllegalArgumentException.class, () -> ProjectFileSidecarLock.canonicalizePath("/etc/passwd"));
        assertThrows(IllegalArgumentException.class, () -> ProjectFileSidecarLock.canonicalizePath("\\Windows\\System32"));
        assertThrows(IllegalArgumentException.class, () -> ProjectFileSidecarLock.canonicalizePath("C:/project/file.java"));
    }

    @Test
    @DisplayName("Lock file path derives exact .aiforge-locks directory and SHA-256 hash")
    void testResolveLockFilePath(@TempDir Path tempDir) throws IOException {
        Path lockFile = ProjectFileSidecarLock.resolveLockFilePath(tempDir, "src/main/Service.java");

        assertTrue(lockFile.startsWith(tempDir.resolve(".aiforge-locks")));
        assertTrue(lockFile.getFileName().toString().endsWith(".lock"));
        assertEquals(64 + 5, lockFile.getFileName().toString().length()); // 64 hex + ".lock"
        assertTrue(Files.exists(tempDir.resolve(".aiforge-locks")));
    }

    @Test
    @DisplayName("Scenario 6: Guarded writer holds OS lock -> synchronization must wait and fail safely on timeout")
    void testWriterHoldsLockSynchronizationTimesOut(@TempDir Path tempDir) throws Exception {
        String relativePath = "src/main/GuardedFile.java";
        Path lockFilePath = ProjectFileSidecarLock.resolveLockFilePath(tempDir, relativePath);

        // Simulate external guarded backend writer holding OS byte-range lock
        try (FileChannel writerChannel = FileChannel.open(lockFilePath, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
             FileLock writerLock = writerChannel.lock(0L, 1L, false)) {

            assertTrue(writerLock.isValid(), "Guarded writer must hold valid OS lock");

            // Synchronization handler attempts to acquire lock on the same file with a short bounded timeout
            long startNanos = System.nanoTime();
            assertThrows(TimeoutException.class, () -> {
                lockManager.acquireLock(tempDir, relativePath, Duration.ofMillis(150));
            }, "Synchronization must fail closed with TimeoutException when writer holds OS lock");

            long elapsedMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos);
            assertTrue(elapsedMillis >= 100, "Must have waited for bounded timeout window before aborting");
        }
    }

    @Test
    @DisplayName("Scenario 7: Synchronization holds lock -> another guarded write cannot enter concurrently")
    void testSynchronizationHoldsLockWriterCannotEnter(@TempDir Path tempDir) throws Exception {
        String relativePath = "src/main/ActiveEditor.java";
        Path lockFilePath = ProjectFileSidecarLock.resolveLockFilePath(tempDir, relativePath);

        // Synchronization acquires OS sidecar lock
        try (ProjectFileSidecarLock.SidecarLockHandle syncHandle =
                     lockManager.acquireLock(tempDir, relativePath, Duration.ofSeconds(2))) {

            assertTrue(syncHandle.isValid(), "Synchronization lock handle must be valid");

            // Concurrent external writer attempts to acquire the same OS byte-range lock
            try (FileChannel writerChannel = FileChannel.open(lockFilePath, StandardOpenOption.CREATE, StandardOpenOption.WRITE)) {
                FileLock externalLock = null;
                try {
                    externalLock = writerChannel.tryLock(0L, 1L, false);
                } catch (OverlappingFileLockException | IOException ignored) {
                    // Lock is already held: JVM (OverlappingFileLockException) or OS (IOException) prevents concurrent lock
                    externalLock = null;
                }

                assertNull(externalLock, "External writer must NOT be able to acquire lock while synchronization holds it");
            }
        }

        // Once synchronization releases the lock, writer can acquire immediately
        try (FileChannel writerChannel = FileChannel.open(lockFilePath, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
             FileLock acquired = writerChannel.tryLock(0L, 1L, false)) {
            assertNotNull(acquired, "External writer must be able to acquire lock immediately after synchronization releases it");
            assertTrue(acquired.isValid());
        }
    }

    @Test
    @DisplayName("Scenario 8: Sidecar lock timeout and exception release resources cleanly without leak")
    void testResourceReleaseOnTimeoutAndClose(@TempDir Path tempDir) throws Exception {
        String relativePath = "src/main/ResourceTest.java";
        Path lockFilePath = ProjectFileSidecarLock.resolveLockFilePath(tempDir, relativePath);

        // Step 1: Hold lock externally to force timeout
        FileChannel blockerChannel = FileChannel.open(lockFilePath, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
        FileLock blockerLock = blockerChannel.lock(0L, 1L, false);

        assertThrows(TimeoutException.class, () -> {
            lockManager.acquireLock(tempDir, relativePath, Duration.ofMillis(100));
        });

        // Release external blocker
        blockerLock.release();
        blockerChannel.close();

        // Step 2: Now acquisition must succeed immediately without leftover JVM locks or channel leaks
        try (ProjectFileSidecarLock.SidecarLockHandle handle =
                     lockManager.acquireLock(tempDir, relativePath, Duration.ofMillis(500))) {
            assertTrue(handle.isValid());
        }

        // Step 3: Re-acquire again to verify clean release
        try (ProjectFileSidecarLock.SidecarLockHandle handle =
                     lockManager.acquireLock(tempDir, relativePath, Duration.ofMillis(500))) {
            assertTrue(handle.isValid());
        }
    }
}
