package com.aiforge.backend.security;

import org.springframework.stereotype.Component;

import java.time.Instant;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;

@Component
public class IdePairingRateLimiter {

    private static final int MAX_ATTEMPTS = 10;
    private static final long WINDOW_SECONDS = 300;
    private static final int MAX_TRACKED_CLIENTS = 10000;

    private final ConcurrentMap<String, AttemptWindow> attempts =
            new ConcurrentHashMap<>();

    public synchronized boolean allow(String clientAddress) {

        if (clientAddress == null || clientAddress.isBlank()) {
            return false;
        }

        Instant now = Instant.now();

        AttemptWindow window = attempts.get(clientAddress);

        if (window == null
                || now.getEpochSecond() - window.startedAt
                >= WINDOW_SECONDS) {

            attempts.put(
                    clientAddress,
                    new AttemptWindow(now.getEpochSecond(), 1)
            );

            cleanupExpired(now.getEpochSecond());

            return true;
        }

        if (window.count >= MAX_ATTEMPTS) {
            return false;
        }

        window.count++;

        return true;
    }

    private void cleanupExpired(long currentTime) {

        if (attempts.size() < MAX_TRACKED_CLIENTS) {
            return;
        }

        attempts.entrySet().removeIf(entry ->
                currentTime - entry.getValue().startedAt
                        >= WINDOW_SECONDS
        );
    }

    private static class AttemptWindow {

        private final long startedAt;
        private int count;

        private AttemptWindow(long startedAt, int count) {
            this.startedAt = startedAt;
            this.count = count;
        }
    }
}