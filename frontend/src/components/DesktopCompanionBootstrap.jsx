import { useEffect, useRef } from "react";
import { useLocation } from "react-router-dom";
import api, { ensureAccessToken } from "../services/api";

const BASE_RETRY_DELAY_MS = 2000;
const MAX_RETRY_DELAY_MS = 30000;
const MAX_BACKOFF_RETRIES = 6;
const RECHECK_COOLDOWN_MS = 10000;
const INTENTIONAL_WORKER_STOP_KEY = "aiforge.worker.intentionalStop";

/**
 * Automatic runtime activation is OFF by default.
 * Set VITE_AUTO_ACTIVATE_RUNTIME=true (or pass autoActivate={true} in tests) to opt in.
 */
function isAutoRuntimeActivationEnabled(autoActivateOverride) {
    if (typeof autoActivateOverride === "boolean") {
        return autoActivateOverride;
    }
    try {
        return typeof import.meta !== "undefined"
            && String(import.meta.env?.VITE_AUTO_ACTIVATE_RUNTIME || "").trim().toLowerCase() === "true";
    } catch {
        return false;
    }
}

function isIntentionalWorkerStop() {
    try {
        return typeof window !== "undefined"
            && window.sessionStorage?.getItem(INTENTIONAL_WORKER_STOP_KEY) === "1";
    } catch {
        return false;
    }
}

function DesktopCompanionBootstrap({ autoActivate } = {}) {
    const location = useLocation();
    const autoActivateEnabled = isAutoRuntimeActivationEnabled(autoActivate);
    const startupState = useRef("IDLE");
    const generationRef = useRef(0);
    const inFlightStartRef = useRef(null);
    const retryCountRef = useRef(0);
    const retryTimerRef = useRef(null);
    const lastRecheckAtRef = useRef(0);
    const inFlightRecheckRef = useRef(null);
    const inFlightWorkerStartRef = useRef(null);

    useEffect(() => {
        const isPublicRoute =
            location.pathname === "/login" ||
            location.pathname === "/register";

        const clearRetryTimer = () => {
            if (retryTimerRef.current !== null && typeof window !== "undefined") {
                window.clearTimeout(retryTimerRef.current);
                retryTimerRef.current = null;
            }
        };

        if (isPublicRoute || !autoActivateEnabled) {
            clearRetryTimer();
            generationRef.current += 1;
            startupState.current = "IDLE";
            retryCountRef.current = 0;
            return undefined;
        }

        const myGeneration = generationRef.current + 1;
        generationRef.current = myGeneration;
        let isDisposed = false;

        const isStale = () => !autoActivateEnabled || isDisposed || generationRef.current !== myGeneration;

        const scheduleRetry = (runBootstrap) => {
            if (isStale() || typeof window === "undefined") {
                return;
            }
            if (retryCountRef.current >= MAX_BACKOFF_RETRIES) {
                return;
            }
            clearRetryTimer();
            const delay = Math.min(
                MAX_RETRY_DELAY_MS,
                BASE_RETRY_DELAY_MS * Math.pow(2, retryCountRef.current)
            );
            retryCountRef.current += 1;
            retryTimerRef.current = window.setTimeout(() => {
                retryTimerRef.current = null;
                if (!isStale()) {
                    void runBootstrap();
                }
            }, delay);
        };

        const runStartSingleFlight = async (startToken) => {
            if (inFlightStartRef.current) {
                return inFlightStartRef.current;
            }
            const promise = api.post(
                "/api/v1/desktop-companion/start",
                {},
                {
                    headers: {
                        Authorization: `Bearer ${startToken}`
                    }
                }
            ).finally(() => {
                if (inFlightStartRef.current === promise) {
                    inFlightStartRef.current = null;
                }
            });
            inFlightStartRef.current = promise;
            return promise;
        };

        const runWorkerStartSingleFlight = async (startToken) => {
            if (inFlightWorkerStartRef.current) {
                return inFlightWorkerStartRef.current;
            }
            const promise = api.post(
                "/api/v1/voice-bridge/worker/start",
                {},
                {
                    headers: {
                        Authorization: `Bearer ${startToken}`
                    }
                }
            ).finally(() => {
                if (inFlightWorkerStartRef.current === promise) {
                    inFlightWorkerStartRef.current = null;
                }
            });
            inFlightWorkerStartRef.current = promise;
            return promise;
        };

        const bootstrapCompanion = async () => {
            if (isStale()) {
                return;
            }
            if (startupState.current === "STARTING" || startupState.current === "RUNNING") {
                return;
            }

            startupState.current = "STARTING";

            try {
                const token = await ensureAccessToken();
                if (isStale()) {
                    return;
                }
                if (!token) {
                    startupState.current = "IDLE";
                    return;
                }

                const statusResponse = await api.get("/api/v1/desktop-companion/status", {
                    headers: {
                        Authorization: `Bearer ${token}`
                    }
                });

                if (isStale()) {
                    return;
                }

                if (statusResponse.data?.running) {
                    startupState.current = "RUNNING";
                    retryCountRef.current = 0;
                    clearRetryTimer();
                    return;
                }

                // Revalidate token before /start so a concurrent clearAuthentication() cannot cause an unauthenticated POST
                const startToken = await ensureAccessToken();
                if (isStale()) {
                    return;
                }
                if (!startToken) {
                    startupState.current = "IDLE";
                    return;
                }

                const response = await runStartSingleFlight(startToken);
                if (isStale()) {
                    if (response?.data?.success && response?.data?.running) {
                        startupState.current = "RUNNING";
                    } else if (generationRef.current === myGeneration && startupState.current === "STARTING" && !inFlightStartRef.current) {
                        startupState.current = "IDLE";
                    }
                    return;
                }

                const result = response.data;
                if (result?.success && result?.running) {
                    startupState.current = "RUNNING";
                    retryCountRef.current = 0;
                    clearRetryTimer();
                    console.info("AIForge Desktop Companion started.");
                } else {
                    startupState.current = "IDLE";
                    console.warn("Desktop Companion startup failed:", result?.message);
                    scheduleRetry(bootstrapCompanion);
                }
            } catch (error) {
                if (isStale()) {
                    return;
                }
                startupState.current = "IDLE";
                console.error("Desktop Companion connection failed:", error);
                scheduleRetry(bootstrapCompanion);
            }
        };

        const recheckRuntimeHealth = async () => {
            if (isStale() || inFlightRecheckRef.current || inFlightStartRef.current) {
                return;
            }
            const now = Date.now();
            if (now - lastRecheckAtRef.current < RECHECK_COOLDOWN_MS) {
                return;
            }
            lastRecheckAtRef.current = now;

            const recheckPromise = (async () => {
                try {
                    const token = await ensureAccessToken();
                    if (isStale() || !token) {
                        if (!token && !isStale()) {
                            startupState.current = "IDLE";
                        }
                        return;
                    }

                    const statusResponse = await api.get("/api/v1/desktop-companion/status", {
                        headers: {
                            Authorization: `Bearer ${token}`
                        }
                    });
                    if (isStale()) {
                        return;
                    }

                    if (!statusResponse.data?.running) {
                        startupState.current = "IDLE";
                        retryCountRef.current = 0;
                        void bootstrapCompanion();
                        return;
                    }

                    if (isIntentionalWorkerStop()) {
                        return;
                    }

                    const workerStatusResponse = await api.get("/api/v1/voice-bridge/worker/status", {
                        headers: {
                            Authorization: `Bearer ${token}`
                        }
                    });
                    if (isStale() || workerStatusResponse.data?.running) {
                        return;
                    }

                    const workerStartToken = await ensureAccessToken();
                    if (isStale() || !workerStartToken || isIntentionalWorkerStop()) {
                        return;
                    }
                    await runWorkerStartSingleFlight(workerStartToken);
                } catch (recheckError) {
                    if (!isStale()) {
                        console.warn("Runtime health recheck failed:", recheckError);
                    }
                }
            })().finally(() => {
                if (inFlightRecheckRef.current === recheckPromise) {
                    inFlightRecheckRef.current = null;
                }
            });

            inFlightRecheckRef.current = recheckPromise;
            await recheckPromise;
        };

        const handleRecoveryTrigger = () => {
            if (isStale()) {
                return;
            }
            if (typeof document !== "undefined" && document.visibilityState === "hidden") {
                return;
            }
            if (startupState.current === "IDLE") {
                retryCountRef.current = 0;
                void bootstrapCompanion();
            } else if (startupState.current === "RUNNING") {
                void recheckRuntimeHealth();
            }
        };

        void bootstrapCompanion();

        if (typeof window !== "undefined") {
            window.addEventListener("online", handleRecoveryTrigger);
            window.addEventListener("focus", handleRecoveryTrigger);
        }
        if (typeof document !== "undefined") {
            document.addEventListener("visibilitychange", handleRecoveryTrigger);
        }

        return () => {
            isDisposed = true;
            clearRetryTimer();
            if (generationRef.current === myGeneration && startupState.current === "STARTING" && !inFlightStartRef.current) {
                startupState.current = "IDLE";
            }
            if (typeof window !== "undefined") {
                window.removeEventListener("online", handleRecoveryTrigger);
                window.removeEventListener("focus", handleRecoveryTrigger);
            }
            if (typeof document !== "undefined") {
                document.removeEventListener("visibilitychange", handleRecoveryTrigger);
            }
        };
    }, [location.pathname, autoActivateEnabled]);

    return null;
}

export default DesktopCompanionBootstrap;
