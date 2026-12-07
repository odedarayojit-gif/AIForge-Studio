package com.aiforge.backend.service;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.text.Normalizer;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Production Java OS Sidecar Lock Manager.
 *
 * Provides cross-process, OS-level mutual exclusion between Java and Python writers
 * using native Windows file byte-range locking (offset 0, length 1) via FileChannel.tryLock().
 *
 * Guarantees:
 * 1. Byte offset 0, length 1 exclusive locking.
 * 2. Sidecar files opened with CREATE + WRITE, never truncated or deleted.
 * 3. JVM-local thread synchronization to prevent OverlappingFileLockException.
 * 4. Configurable acquisition timeout (default 3 seconds).
 * 5. Safe cleanup via AutoCloseable handles.
 * 6. Deterministic alphabetical multi-file acquisition and reverse-order release.
 * 7. Shared lock identity (.aiforge-locks/<SHA256>.lock) with Unicode NFC and case folding parity.
 */
@Component
public class ProjectFileSidecarLock {

    private static final Logger log = LoggerFactory.getLogger(ProjectFileSidecarLock.class);

    public static final Duration DEFAULT_TIMEOUT = Duration.ofSeconds(3);
    public static final String LOCK_DIR_NAME = ".aiforge-locks";

    // In-memory per-path locks to serialize threads within the same JVM and prevent OverlappingFileLockException
    private static final ConcurrentHashMap<String, ReentrantLock> JVM_LOCK_MAP = new ConcurrentHashMap<>();

    public static boolean isCaseInsensitiveFileSystem() {
        String os = System.getProperty("os.name", "").toLowerCase(Locale.ROOT);
        return os.contains("win") || os.contains("mac");
    }

    /**
     * Canonicalizes a project-relative file path with separators normalized to '/',
     * trimmed whitespace, traversal prevention, Unicode NFC normalization, and platform case folding.
     */
    public static String canonicalizePath(String rawPath, boolean caseInsensitive) {
        if (rawPath == null || rawPath.isBlank()) {
            throw new IllegalArgumentException("Path must not be blank");
        }

        String trimmed = rawPath.trim();

        // Reject absolute or rooted paths BEFORE removing or normalizing leading separators
        if (trimmed.startsWith("/") || trimmed.startsWith("\\")) {
            throw new IllegalArgumentException("Absolute or rooted paths are strictly prohibited: " + rawPath);
        }

        // Reject Windows drive-letter paths (e.g. C:\..., C:/..., c:...)
        if (trimmed.length() >= 2 && Character.isLetter(trimmed.charAt(0)) && trimmed.charAt(1) == ':') {
            throw new IllegalArgumentException("Drive-letter absolute or relative paths are strictly prohibited: " + rawPath);
        }

        String normalized = trimmed.replace('\\', '/');

        if (normalized.contains("..")) {
            throw new IllegalArgumentException("Path traversal ('..') is strictly prohibited: " + rawPath);
        }

        // Strip leading "./" only - never strip "/"
        while (normalized.startsWith("./")) {
            normalized = normalized.substring(2).trim();
        }

        // Guard against absolute/rooted or drive paths disguised behind leading "./" (e.g. ".//etc/passwd", ".\\C:\...")
        if (normalized.startsWith("/")) {
            throw new IllegalArgumentException("Absolute or rooted paths are strictly prohibited: " + rawPath);
        }
        if (normalized.length() >= 2 && Character.isLetter(normalized.charAt(0)) && normalized.charAt(1) == ':') {
            throw new IllegalArgumentException("Drive-letter absolute or relative paths are strictly prohibited: " + rawPath);
        }

        while (normalized.endsWith("/.") || normalized.endsWith("/")) {
            if (normalized.endsWith("/.")) {
                normalized = normalized.substring(0, normalized.length() - 2).trim();
            } else {
                normalized = normalized.substring(0, normalized.length() - 1).trim();
            }
        }

        normalized = normalized.replaceAll("/+", "/");

        while (normalized.contains("/./")) {
            normalized = normalized.replace("/./", "/");
        }

        if (normalized.contains(":") || normalized.isEmpty() || normalized.equals(".")) {
            throw new IllegalArgumentException("Invalid canonical file path: " + rawPath);
        }

        normalized = Normalizer.normalize(normalized, Normalizer.Form.NFC);

        return caseInsensitive ? normalized.toLowerCase(Locale.ROOT) : normalized;
    }

    public static String canonicalizePath(String rawPath) {
        return canonicalizePath(rawPath, isCaseInsensitiveFileSystem());
    }

    /**
     * Computes the SHA-256 hash of the canonical relative path for the lock filename.
     */
    public static String computeLockFileHash(String canonicalRelativePath) {
        String canonical = canonicalizePath(canonicalRelativePath, isCaseInsensitiveFileSystem());
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] hashBytes = digest.digest(canonical.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder(64);
            for (byte b : hashBytes) {
                sb.append(String.format("%02x", b));
            }
            return sb.toString();
        } catch (NoSuchAlgorithmException e) {
            throw new RuntimeException("SHA-256 algorithm not available", e);
        }
    }

    /**
     * Resolves the permanent lock sidecar file path inside the project root:
     * <projectRoot>/.aiforge-locks/<SHA256>.lock
     * Validates that the lock directory does not escape the project root.
     */
    public static Path resolveLockFilePath(Path projectRoot, String rawRelativePath) throws IOException {
        if (projectRoot == null) {
            throw new IllegalArgumentException("Project root must not be null");
        }
        if (!Files.exists(projectRoot)) {
            throw new IllegalArgumentException("Project root does not exist: " + projectRoot);
        }

        Path realProjectRoot = projectRoot.toRealPath();
        Path lockDir = realProjectRoot.resolve(LOCK_DIR_NAME);

        if (!Files.exists(lockDir)) {
            Files.createDirectories(lockDir);
        }

        Path realLockDir = lockDir.toRealPath();
        if (!realLockDir.startsWith(realProjectRoot)) {
            throw new SecurityException("Lock directory escapes project root via reparse point / symlink: " + lockDir);
        }

        String hash = computeLockFileHash(rawRelativePath);
        Path lockFile = lockDir.resolve(hash + ".lock");

        if (Files.exists(lockFile) && Files.isSymbolicLink(lockFile)) {
            throw new SecurityException("Lock file cannot be a symbolic link: " + lockFile);
        }

        return lockFile;
    }

    /**
     * Acquires an exclusive OS sidecar lock on the given file path with default timeout (3s).
     */
    public SidecarLockHandle acquireLock(Path projectRoot, String rawRelativePath) throws TimeoutException, IOException {
        return acquireLock(projectRoot, rawRelativePath, DEFAULT_TIMEOUT);
    }

    /**
     * Acquires an exclusive OS sidecar lock on the given file path with a specified timeout.
     */
    public SidecarLockHandle acquireLock(Path projectRoot, String rawRelativePath, Duration timeout)
            throws TimeoutException, IOException {
        if (timeout == null || timeout.isNegative()) {
            timeout = DEFAULT_TIMEOUT;
        }

        Path lockFile = resolveLockFilePath(projectRoot, rawRelativePath);
        String lockKey = lockFile.toAbsolutePath().normalize().toString();
        if (isCaseInsensitiveFileSystem()) {
            lockKey = lockKey.toLowerCase(Locale.ROOT);
        }

        ReentrantLock localLock = JVM_LOCK_MAP.computeIfAbsent(lockKey, k -> new ReentrantLock(true));

        long deadlineNanos = System.nanoTime() + timeout.toNanos();
        boolean localAcquired;
        try {
            long remainingMillis = Math.max(1, TimeUnit.NANOSECONDS.toMillis(deadlineNanos - System.nanoTime()));
            localAcquired = localLock.tryLock(remainingMillis, TimeUnit.MILLISECONDS);
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
            throw new IOException("Interrupted while waiting for JVM lock on " + lockFile, ie);
        }

        if (!localAcquired) {
            throw new TimeoutException("Timed out waiting for JVM thread lock on " + lockFile);
        }

        FileChannel channel = null;
        FileLock fileLock = null;
        try {
            // Open without truncate and without delete-on-close to preserve permanent infrastructure
            channel = FileChannel.open(lockFile, StandardOpenOption.CREATE, StandardOpenOption.WRITE);

            while (System.nanoTime() < deadlineNanos) {
                try {
                    // Offset 0, length 1, shared=false (exclusive)
                    fileLock = channel.tryLock(0L, 1L, false);
                } catch (OverlappingFileLockException e) {
                    fileLock = null;
                } catch (IOException e) {
                    // Contention error from Windows kernel
                    fileLock = null;
                }

                if (fileLock != null && fileLock.isValid()) {
                    return new SidecarLockHandle(lockFile, channel, fileLock, localLock);
                }

                long remainingNanos = deadlineNanos - System.nanoTime();
                if (remainingNanos <= 0) {
                    break;
                }

                long sleepMillis = Math.min(25, Math.max(1, TimeUnit.NANOSECONDS.toMillis(remainingNanos)));
                try {
                    Thread.sleep(sleepMillis);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    throw new IOException("Interrupted while waiting for OS sidecar lock on " + lockFile, ie);
                }
            }

            throw new TimeoutException("Timed out after " + timeout.toMillis() + " ms acquiring OS sidecar lock on " + lockFile);
        } catch (Throwable t) {
            if (fileLock != null && fileLock.isValid()) {
                try { fileLock.release(); } catch (Throwable ignored) {}
            }
            if (channel != null && channel.isOpen()) {
                try { channel.close(); } catch (Throwable ignored) {}
            }
            localLock.unlock();
            if (t instanceof TimeoutException te) throw te;
            if (t instanceof IOException ioe) throw ioe;
            throw new IOException("Failed acquiring sidecar lock on " + lockFile, t);
        }
    }

    /**
     * Deterministic multi-file sidecar lock acquisition.
     * Sorts canonical relative paths alphabetically to prevent deadlocks,
     * acquires each in order, and rolls back all already-acquired locks in reverse order on failure.
     */
    public MultiSidecarLockHandle acquireMultiLocks(Path projectRoot, List<String> rawRelativePaths, Duration timeout)
            throws TimeoutException, IOException {
        if (rawRelativePaths == null || rawRelativePaths.isEmpty()) {
            return new MultiSidecarLockHandle(Collections.emptyList());
        }
        if (timeout == null || timeout.isNegative()) {
            timeout = DEFAULT_TIMEOUT;
        }

        // Deduplicate and sort canonical paths alphabetically
        List<String> sortedCanonicalPaths = rawRelativePaths.stream()
                .map(p -> canonicalizePath(p, isCaseInsensitiveFileSystem()))
                .distinct()
                .sorted()
                .toList();

        long deadlineNanos = System.nanoTime() + timeout.toNanos();
        List<SidecarLockHandle> acquiredHandles = new ArrayList<>();

        try {
            for (String canonicalPath : sortedCanonicalPaths) {
                long remainingNanos = deadlineNanos - System.nanoTime();
                if (remainingNanos <= 0) {
                    throw new TimeoutException("Timed out before acquiring all multi-file locks in batch");
                }
                Duration remainingTimeout = Duration.ofNanos(remainingNanos);
                SidecarLockHandle handle = acquireLock(projectRoot, canonicalPath, remainingTimeout);
                acquiredHandles.add(handle);
            }
            return new MultiSidecarLockHandle(acquiredHandles);
        } catch (Throwable t) {
            // Roll back in reverse order of acquisition
            List<SidecarLockHandle> rollbackList = new ArrayList<>(acquiredHandles);
            Collections.reverse(rollbackList);
            for (SidecarLockHandle h : rollbackList) {
                try {
                    h.close();
                } catch (Throwable ignored) {}
            }
            if (t instanceof TimeoutException te) throw te;
            if (t instanceof IOException ioe) throw ioe;
            throw new IOException("Failed acquiring multi-file locks", t);
        }
    }

    /**
     * RAII handle for an acquired OS sidecar lock.
     */
    public static class SidecarLockHandle implements AutoCloseable {
        private final Path lockFilePath;
        private final FileChannel channel;
        private final FileLock fileLock;
        private final ReentrantLock localLock;
        private final AtomicBoolean closed = new AtomicBoolean(false);

        public SidecarLockHandle(Path lockFilePath, FileChannel channel, FileLock fileLock, ReentrantLock localLock) {
            this.lockFilePath = lockFilePath;
            this.channel = channel;
            this.fileLock = fileLock;
            this.localLock = localLock;
        }

        public Path getLockFilePath() {
            return lockFilePath;
        }

        public boolean isValid() {
            return !closed.get() && fileLock != null && fileLock.isValid() && channel != null && channel.isOpen();
        }

        @Override
        public void close() {
            if (!closed.compareAndSet(false, true)) {
                return;
            }

            Throwable firstEx = null;
            try {
                if (fileLock != null && fileLock.isValid()) {
                    fileLock.release();
                }
            } catch (Throwable t) {
                firstEx = t;
            }

            try {
                if (channel != null && channel.isOpen()) {
                    channel.close();
                }
            } catch (Throwable t) {
                if (firstEx == null) firstEx = t;
            }

            try {
                if (localLock != null && localLock.isHeldByCurrentThread()) {
                    localLock.unlock();
                }
            } catch (Throwable t) {
                if (firstEx == null) firstEx = t;
            }

            if (firstEx instanceof RuntimeException re) throw re;
            if (firstEx != null) throw new RuntimeException("Error releasing sidecar lock", firstEx);
        }
    }

    /**
     * RAII handle for batch multi-file locks, releasing all acquired handles in reverse order.
     */
    public static class MultiSidecarLockHandle implements AutoCloseable {
        private final List<SidecarLockHandle> handles;
        private final AtomicBoolean closed = new AtomicBoolean(false);

        public MultiSidecarLockHandle(List<SidecarLockHandle> handles) {
            this.handles = handles;
        }

        public List<SidecarLockHandle> getHandles() {
            return Collections.unmodifiableList(handles);
        }

        @Override
        public void close() {
            if (!closed.compareAndSet(false, true)) {
                return;
            }

            List<SidecarLockHandle> reversed = new ArrayList<>(handles);
            Collections.reverse(reversed);

            Throwable firstEx = null;
            for (SidecarLockHandle h : reversed) {
                try {
                    h.close();
                } catch (Throwable t) {
                    if (firstEx == null) firstEx = t;
                }
            }

            if (firstEx instanceof RuntimeException re) throw re;
            if (firstEx != null) throw new RuntimeException("Error releasing multi-sidecar locks", firstEx);
        }
    }

    /**
     * Standalone CLI runner for independent OS-process lock verification.
     */
    public static void main(String[] args) {
        if (args.length < 3) {
            System.err.println("Usage: ProjectFileSidecarLock <hold|try-acquire> <projectRoot> <relativeFilePath> <millis> [readyFile]");
            System.exit(1);
        }
        String command = args[0];
        Path projectRoot = Path.of(args[1]);
        String relativeFilePath = args[2];
        long durationMillis = Long.parseLong(args[3]);
        String readyFile = args.length > 4 ? args[4] : null;

        ProjectFileSidecarLock lock = new ProjectFileSidecarLock();
        try {
            if ("hold".equalsIgnoreCase(command)) {
                try (SidecarLockHandle handle = lock.acquireLock(projectRoot, relativeFilePath, Duration.ofSeconds(5))) {
                    if (readyFile != null) {
                        Files.writeString(Path.of(readyFile), "LOCKED", StandardCharsets.UTF_8);
                    }
                    System.out.println("LOCKED");
                    System.out.flush();
                    Thread.sleep(durationMillis);
                }
                if (readyFile != null) {
                    Path p = Path.of(readyFile + ".released");
                    Files.writeString(p, "RELEASED", StandardCharsets.UTF_8);
                }
                System.out.println("RELEASED");
                System.out.flush();
                System.exit(0);
            } else if ("try-acquire".equalsIgnoreCase(command)) {
                try (SidecarLockHandle handle = lock.acquireLock(projectRoot, relativeFilePath, Duration.ofMillis(durationMillis))) {
                    System.out.println("ACQUIRED");
                    System.out.flush();
                    System.exit(0);
                } catch (TimeoutException te) {
                    System.out.println("TIMEOUT");
                    System.out.flush();
                    System.exit(2);
                }
            } else {
                System.err.println("Unknown command: " + command);
                System.exit(1);
            }
        } catch (Exception e) {
            System.err.println("ERROR: " + e.getMessage());
            e.printStackTrace();
            System.exit(1);
        }
    }
}
