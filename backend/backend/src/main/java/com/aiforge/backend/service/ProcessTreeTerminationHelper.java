package com.aiforge.backend.service;

import org.slf4j.Logger;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/**
 * Shared Windows/cross-platform process-tree termination helper.
 * Snapshots descendants bottom-up before terminating the parent, attempts graceful exit,
 * force-terminates remaining owned processes if needed, and verifies complete tree exit.
 */
final class ProcessTreeTerminationHelper {

    private ProcessTreeTerminationHelper() {
    }

    static List<ProcessHandle> snapshotDescendantsBottomUp(ProcessHandle root) {
        List<ProcessHandle> descendants = new ArrayList<>(root.descendants().toList());
        Collections.reverse(descendants);
        return descendants;
    }

    static boolean terminateProcessTree(
            Process process,
            String processName,
            long gracefulTimeoutMs,
            Logger log
    ) {
        if (process == null) {
            return true;
        }

        List<ProcessHandle> trackedDescendants = Collections.emptyList();
        try {
            trackedDescendants = snapshotDescendantsBottomUp(process.toHandle());
        } catch (Exception ignored) {
            // Best-effort snapshot; continue terminating direct process handle.
        }

        if (!process.isAlive() && trackedDescendants.stream().noneMatch(ProcessHandle::isAlive)) {
            return true;
        }

        try {
            for (ProcessHandle descendant : trackedDescendants) {
                if (descendant.isAlive()) {
                    descendant.destroy();
                }
            }
            if (process.isAlive()) {
                process.destroy();
            }

            long timeoutMs = Math.max(50L, gracefulTimeoutMs);
            boolean exitedGracefully = waitForTreeExit(process, trackedDescendants, timeoutMs);

            if (!exitedGracefully) {
                if (log != null) {
                    log.warn("{} did not stop normally. Forcing process-tree shutdown.", processName);
                }
                forceDestroyTree(process, trackedDescendants);
                waitForTreeExit(process, trackedDescendants, 5000L);
            }
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            forceDestroyTree(process, trackedDescendants);
        } catch (Exception exception) {
            if (log != null) {
                log.error("Could not stop {} process.", processName, exception);
            }
        }

        return !process.isAlive() && trackedDescendants.stream().noneMatch(ProcessHandle::isAlive);
    }

    private static void forceDestroyTree(
            Process process,
            List<ProcessHandle> initialDescendants
    ) {
        Map<Long, ProcessHandle> allHandles = new LinkedHashMap<>();
        for (ProcessHandle handle : initialDescendants) {
            allHandles.put(handle.pid(), handle);
        }
        try {
            for (ProcessHandle current : snapshotDescendantsBottomUp(process.toHandle())) {
                allHandles.put(current.pid(), current);
            }
        } catch (Exception ignored) {
            // Root may already be gone or unsupported on mock Process.
        }

        for (ProcessHandle handle : allHandles.values()) {
            if (handle.isAlive()) {
                handle.destroyForcibly();
            }
        }
        if (process.isAlive()) {
            process.destroyForcibly();
        }
    }

    private static boolean waitForTreeExit(
            Process process,
            List<ProcessHandle> descendants,
            long timeoutMs
    ) throws InterruptedException {
        long deadlineNanos = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs);

        if (process.isAlive()) {
            long remainingMs = Math.max(1L, TimeUnit.NANOSECONDS.toMillis(deadlineNanos - System.nanoTime()));
            if (!process.waitFor(remainingMs, TimeUnit.MILLISECONDS)) {
                return false;
            }
        }

        for (ProcessHandle descendant : descendants) {
            while (descendant.isAlive()) {
                if (System.nanoTime() >= deadlineNanos) {
                    return false;
                }
                Thread.sleep(25L);
            }
        }

        return !process.isAlive();
    }
}
