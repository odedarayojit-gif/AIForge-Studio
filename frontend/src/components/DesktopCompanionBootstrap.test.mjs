import assert from "node:assert/strict";
import test from "node:test";
import fs from "node:fs";
import path from "node:path";
import { fileURLToPath } from "node:url";
import { createRequire } from "node:module";

const require = createRequire(import.meta.url);
const esbuild = require("esbuild");

const __dirname = path.dirname(fileURLToPath(import.meta.url));
const componentPath = path.resolve(__dirname, "DesktopCompanionBootstrap.jsx");
const source = fs.readFileSync(componentPath, "utf8");

function createBootstrapHarness(options = {}) {
    const { pathname = "/chat", ensureTokens = [], apiGet, apiPost, sessionStorageMap = null } = options;
    const autoActivate = Object.prototype.hasOwnProperty.call(options, "autoActivate") ? options.autoActivate : true;
    let cleanupFn = null;
    const refs = [];
    const getCalls = [];
    const postCalls = [];
    let ensureIndex = 0;

    const windowListeners = new Map();
    const documentListeners = new Map();
    const storageBacking = sessionStorageMap || new Map();
    const mockWindow = {
        sessionStorage: {
            getItem: (key) => (storageBacking.has(key) ? storageBacking.get(key) : null),
            setItem: (key, val) => storageBacking.set(key, String(val)),
            removeItem: (key) => storageBacking.delete(key),
        },
        setTimeout: (fn, ms) => globalThis.setTimeout(fn, Math.min(ms, 25)),
        clearTimeout: (id) => globalThis.clearTimeout(id),
        addEventListener: (ev, fn) => {
            if (!windowListeners.has(ev)) windowListeners.set(ev, new Set());
            windowListeners.get(ev).add(fn);
        },
        removeEventListener: (ev, fn) => {
            windowListeners.get(ev)?.delete(fn);
        },
    };
    const mockDocument = {
        visibilityState: "visible",
        addEventListener: (ev, fn) => {
            if (!documentListeners.has(ev)) documentListeners.set(ev, new Set());
            documentListeners.get(ev).add(fn);
        },
        removeEventListener: (ev, fn) => {
            documentListeners.get(ev)?.delete(fn);
        },
    };

    const mount = () => {
        let refCursor = 0;
        const mockReact = {
            useRef: (initialValue) => {
                const idx = refCursor;
                refCursor += 1;
                if (!refs[idx]) {
                    refs[idx] = { current: initialValue };
                }
                return refs[idx];
            },
            useEffect: (fn) => {
                cleanupFn = fn();
            },
        };
        const mockRouter = {
            useLocation: () => ({ pathname }),
        };
        const mockApi = {
            get: async (url, config) => {
                getCalls.push({ url, config });
                return apiGet ? apiGet(url, config, getCalls.length) : { data: { running: false } };
            },
            post: async (url, data, config) => {
                postCalls.push({ url, data, config });
                return apiPost ? apiPost(url, data, config, postCalls.length) : { data: { success: true, running: true } };
            },
        };
        const mockEnsureAccessToken = async () => {
            const val = ensureIndex < ensureTokens.length ? ensureTokens[ensureIndex] : ensureTokens[ensureTokens.length - 1];
            ensureIndex += 1;
            return typeof val === "function" ? val() : val;
        };

        const rewritten = source
            .replace('import { useEffect, useRef } from "react";', "const { useEffect, useRef } = __mocks.react;")
            .replace('import { useLocation } from "react-router-dom";', "const { useLocation } = __mocks.router;")
            .replace('import api, { ensureAccessToken } from "../services/api";', "const api = __mocks.api; const ensureAccessToken = __mocks.ensureAccessToken;");

        const transformed = esbuild.transformSync(rewritten, {
            loader: "jsx",
            format: "cjs",
            jsx: "automatic",
        });

        const mod = { exports: {} };
        const fn = new Function("exports", "module", "window", "document", "__mocks", transformed.code);
        fn(mod.exports, mod, mockWindow, mockDocument, {
            react: mockReact,
            router: mockRouter,
            api: mockApi,
            ensureAccessToken: mockEnsureAccessToken,
        });

        mod.exports.default({ autoActivate });
    };

    mount();
    return {
        getCalls,
        postCalls,
        get refObj() {
            return refs[0];
        },
        cancel: () => {
            if (cleanupFn) {
                const fn = cleanupFn;
                cleanupFn = null;
                fn();
            }
        },
        remount: () => mount(),
        emitWindowEvent: (ev) => {
            for (const fn of windowListeners.get(ev) || []) fn();
        },
        emitDocumentEvent: (ev) => {
            for (const fn of documentListeners.get(ev) || []) fn();
        },
        mockDocument,
    };
}

test("DesktopCompanionBootstrap attaches Bearer Authorization to both status and start and revalidates before start", async () => {
    const result = createBootstrapHarness({
        ensureTokens: ["token-status", "token-start"],
        apiGet: async () => ({ data: { running: false } }),
        apiPost: async () => ({ data: { success: true, running: true } }),
    });

    await new Promise((r) => setTimeout(r, 30));
    assert.equal(result.getCalls.length, 1);
    assert.equal(result.getCalls[0].url, "/api/v1/desktop-companion/status");
    assert.equal(result.getCalls[0].config?.headers?.Authorization, "Bearer token-status");

    assert.equal(result.postCalls.length, 1);
    assert.equal(result.postCalls[0].url, "/api/v1/desktop-companion/start");
    assert.equal(result.postCalls[0].config?.headers?.Authorization, "Bearer token-start");
    assert.equal(result.refObj.current, "RUNNING");
    result.cancel();
});

test("DesktopCompanionBootstrap aborts start if clearAuthentication occurs between status and start", async () => {
    const result = createBootstrapHarness({
        ensureTokens: ["token-status", null],
        apiGet: async () => ({ data: { running: false } }),
    });

    await new Promise((r) => setTimeout(r, 30));
    assert.equal(result.getCalls.length, 1);
    assert.equal(result.postCalls.length, 0);
    assert.equal(result.refObj.current, "IDLE");
    result.cancel();
});

test("DesktopCompanionBootstrap does not trigger status or start when token is missing", async () => {
    const result = createBootstrapHarness({
        ensureTokens: [null],
    });

    await new Promise((r) => setTimeout(r, 30));
    assert.equal(result.getCalls.length, 0);
    assert.equal(result.postCalls.length, 0);
    assert.equal(result.refObj.current, "IDLE");
    result.cancel();
});

test("DesktopCompanionBootstrap prevents duplicate start when Companion is already running", async () => {
    const result = createBootstrapHarness({
        ensureTokens: ["token-status"],
        apiGet: async () => ({ data: { running: true } }),
    });

    await new Promise((r) => setTimeout(r, 30));
    assert.equal(result.getCalls.length, 1);
    assert.equal(result.postCalls.length, 0);
    assert.equal(result.refObj.current, "RUNNING");
    result.cancel();
});

test("DesktopCompanionBootstrap cancellation prevents late start requests", async () => {
    let resolveStatus;
    const result = createBootstrapHarness({
        ensureTokens: ["token-status", "token-start"],
        apiGet: () => new Promise((resolve) => { resolveStatus = resolve; }),
    });

    await new Promise((r) => setTimeout(r, 10));
    result.cancel();
    resolveStatus({ data: { running: false } });
    await new Promise((r) => setTimeout(r, 30));

    assert.equal(result.getCalls.length, 1);
    assert.equal(result.postCalls.length, 0);
    assert.equal(result.refObj.current, "IDLE");
});

test("DesktopCompanionBootstrap StrictMode setup -> cleanup -> setup executes exactly one Companion startup even if first status resolves late", async () => {
    let resolveFirstStatus;
    const result = createBootstrapHarness({
        ensureTokens: ["token-1", "token-2", "token-3"],
        apiGet: (_url, _cfg, callNum) => {
            if (callNum === 1) {
                return new Promise((resolve) => { resolveFirstStatus = resolve; });
            }
            return Promise.resolve({ data: { running: false } });
        },
        apiPost: async () => ({ data: { success: true, running: true } }),
    });

    await new Promise((r) => setTimeout(r, 10));
    // StrictMode unmount then immediate remount
    result.cancel();
    result.remount();

    // First stale status request finishes after cleanup + remount
    resolveFirstStatus({ data: { running: false } });
    await new Promise((r) => setTimeout(r, 40));

    assert.equal(result.getCalls.length, 2);
    assert.equal(result.postCalls.length, 1);
    assert.equal(result.refObj.current, "RUNNING");
    result.cancel();
});

test("DesktopCompanionBootstrap recovers automatically when Backend is initially unavailable then becomes available", async () => {
    let attempts = 0;
    const result = createBootstrapHarness({
        ensureTokens: ["token-ok"],
        apiGet: async () => {
            attempts += 1;
            if (attempts === 1) {
                throw new Error("Network Error");
            }
            return { data: { running: false } };
        },
        apiPost: async () => ({ data: { success: true, running: true } }),
    });

    await new Promise((r) => setTimeout(r, 80));
    assert.ok(attempts >= 2);
    assert.equal(result.postCalls.length, 1);
    assert.equal(result.refObj.current, "RUNNING");
    result.cancel();
});

test("DesktopCompanionBootstrap recovers on online/focus/visibilitychange without duplicate concurrent starts", async () => {
    let failInitial = true;
    const result = createBootstrapHarness({
        ensureTokens: ["token-ok"],
        apiGet: async () => {
            if (failInitial) {
                throw new Error("Offline");
            }
            return { data: { running: false } };
        },
        apiPost: async () => {
            await new Promise((r) => setTimeout(r, 20));
            return { data: { success: true, running: true } };
        },
    });

    await new Promise((r) => setTimeout(r, 20));
    failInitial = false;

    // Fire duplicate recovery events simultaneously
    result.emitWindowEvent("online");
    result.emitWindowEvent("focus");
    result.emitDocumentEvent("visibilitychange");

    await new Promise((r) => setTimeout(r, 60));
    assert.equal(result.postCalls.length, 1);
    assert.equal(result.refObj.current, "RUNNING");
    result.cancel();
});

test("DesktopCompanionBootstrap recovers automatically when RUNNING and Companion goes offline", async () => {
    let companionOnline = true;
    const result = createBootstrapHarness({
        ensureTokens: ["token-1"],
        apiGet: async (url) => {
            if (url === "/api/v1/desktop-companion/status") {
                return { data: { running: companionOnline } };
            }
            return { data: { running: true } };
        },
        apiPost: async (url) => {
            if (url === "/api/v1/desktop-companion/start") {
                companionOnline = true;
                return { data: { success: true, running: true } };
            }
            return { data: { success: true } };
        },
    });

    await new Promise((r) => setTimeout(r, 30));
    assert.equal(result.refObj.current, "RUNNING");
    assert.equal(result.postCalls.length, 0);

    // Companion crashes while tab remains open
    companionOnline = false;
    result.emitWindowEvent("focus");

    await new Promise((r) => setTimeout(r, 50));
    assert.equal(result.postCalls.length, 1);
    assert.equal(result.postCalls[0].url, "/api/v1/desktop-companion/start");
    assert.ok(!result.postCalls.some((c) => c.url === "/api/v1/voice-bridge/start"));
    assert.equal(result.refObj.current, "RUNNING");
    result.cancel();
});

test("DesktopCompanionBootstrap recovers stopped Worker when RUNNING and Companion stays online without starting generic Voice", async () => {
    let workerOnline = false;
    const result = createBootstrapHarness({
        ensureTokens: ["token-1"],
        apiGet: async (url) => {
            if (url === "/api/v1/desktop-companion/status") {
                return { data: { running: true } };
            }
            if (url === "/api/v1/voice-bridge/worker/status") {
                return { data: { running: workerOnline } };
            }
            return { data: {} };
        },
        apiPost: async (url) => {
            if (url === "/api/v1/voice-bridge/worker/start") {
                workerOnline = true;
                return { data: { success: true, running: true } };
            }
            return { data: { success: true } };
        },
    });

    await new Promise((r) => setTimeout(r, 30));
    assert.equal(result.refObj.current, "RUNNING");

    result.emitDocumentEvent("visibilitychange");
    await new Promise((r) => setTimeout(r, 50));

    assert.equal(result.postCalls.length, 1);
    assert.equal(result.postCalls[0].url, "/api/v1/voice-bridge/worker/start");
    assert.ok(!result.postCalls.some((c) => c.url === "/api/v1/voice-bridge/start"));
    result.cancel();
});

test("DesktopCompanionBootstrap repeated focus/visibility events while RUNNING do not duplicate starts and respect intentional stop", async () => {
    let companionOnline = true;
    const result = createBootstrapHarness({
        ensureTokens: ["token-1"],
        apiGet: async (url) => {
            if (url === "/api/v1/desktop-companion/status") {
                await new Promise((r) => setTimeout(r, 15));
                return { data: { running: companionOnline } };
            }
            return { data: { running: true } };
        },
        apiPost: async () => ({ data: { success: true, running: true } }),
    });

    await new Promise((r) => setTimeout(r, 35));
    companionOnline = false;

    result.emitWindowEvent("focus");
    result.emitWindowEvent("online");
    result.emitDocumentEvent("visibilitychange");
    await new Promise((r) => setTimeout(r, 70));

    assert.equal(result.postCalls.length, 1);
    assert.equal(result.postCalls[0].url, "/api/v1/desktop-companion/start");
    result.cancel();

    // Intentional Worker stop suppresses automatic Worker restart
    const intentionalMap = new Map([["aiforge.worker.intentionalStop", "1"]]);
    const intentional = createBootstrapHarness({
        ensureTokens: ["token-1"],
        sessionStorageMap: intentionalMap,
        apiGet: async (url) => {
            if (url === "/api/v1/desktop-companion/status") return { data: { running: true } };
            if (url === "/api/v1/voice-bridge/worker/status") return { data: { running: false } };
            return { data: {} };
        },
    });

    await new Promise((r) => setTimeout(r, 30));
    intentional.emitWindowEvent("focus");
    await new Promise((r) => setTimeout(r, 40));

    assert.equal(intentional.postCalls.length, 0);
    intentional.cancel();
});

test("DesktopCompanionBootstrap keeps stale recheck generations safe and avoids start loops on network failure", async () => {
    let resolveSlowRecheck;
    let recheckMode = "normal";
    const result = createBootstrapHarness({
        ensureTokens: ["token-1"],
        apiGet: async () => {
            if (recheckMode === "slow") {
                return new Promise((resolve) => { resolveSlowRecheck = resolve; });
            }
            if (recheckMode === "error") {
                throw new Error("Backend unreachable");
            }
            return { data: { running: true } };
        },
    });

    await new Promise((r) => setTimeout(r, 30));
    assert.equal(result.refObj.current, "RUNNING");

    // Network failure on recheck does not trigger start loop
    recheckMode = "error";
    result.emitWindowEvent("focus");
    result.emitWindowEvent("focus");
    await new Promise((r) => setTimeout(r, 40));
    assert.equal(result.postCalls.length, 0);
    assert.equal(result.getCalls.length, 2);

    // Stale generation cancellation prevents late recheck from triggering start
    recheckMode = "slow";
    result.remount();
    await new Promise((r) => setTimeout(r, 10));
    result.cancel();
    if (resolveSlowRecheck) {
        resolveSlowRecheck({ data: { running: false } });
    }
    await new Promise((r) => setTimeout(r, 30));
    assert.equal(result.postCalls.length, 0);
});

test("DesktopCompanionBootstrap defaults to automatic activation OFF and makes no startup or status requests", async () => {
    const result = createBootstrapHarness({
        ensureTokens: ["token-1"],
        autoActivate: undefined,
    });

    await new Promise((r) => setTimeout(r, 40));
    assert.equal(result.getCalls.length, 0);
    assert.equal(result.postCalls.length, 0);
    assert.equal(result.refObj.current, "IDLE");
});

test("DesktopCompanionBootstrap focus, visibilitychange, and online events cannot bypass disabled automatic activation", async () => {
    const result = createBootstrapHarness({
        ensureTokens: ["token-1"],
        autoActivate: false,
    });

    await new Promise((r) => setTimeout(r, 20));
    result.emitWindowEvent("focus");
    result.emitWindowEvent("online");
    result.emitDocumentEvent("visibilitychange");
    await new Promise((r) => setTimeout(r, 40));

    assert.equal(result.getCalls.length, 0);
    assert.equal(result.postCalls.length, 0);
    assert.equal(result.refObj.current, "IDLE");
});
