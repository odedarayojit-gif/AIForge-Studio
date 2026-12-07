import test from "node:test";
import assert from "node:assert/strict";
import fs from "node:fs";
import path from "node:path";
import vm from "node:vm";
import { fileURLToPath } from "node:url";

const __dirname = path.dirname(fileURLToPath(import.meta.url));
const browserApiSource = fs.readFileSync(path.join(__dirname, "browser_api.js"), "utf8");
const backgroundSource = fs.readFileSync(path.join(__dirname, "background.js"), "utf8");

function createChromeHarness({ initialStorage = {}, initialAlarms = {}, connectBehavior = null } = {}) {
    const storageData = structuredClone(initialStorage);
    const alarms = new Map(Object.entries(initialAlarms));
    const alarmListeners = [];
    const startupListeners = [];
    const installedListeners = [];
    const createdPorts = [];
    const scheduledTimeouts = [];
    let nextTimeoutId = 1;

    const chrome = {
        runtime: {
            lastError: null,
            onMessage: { addListener() {} },
            onStartup: { addListener(fn) { startupListeners.push(fn); } },
            onInstalled: { addListener(fn) { installedListeners.push(fn); } },
            connectNative(hostName) {
                const msgListeners = [];
                const discListeners = [];
                const posted = [];
                const port = {
                    hostName,
                    posted,
                    disconnected: false,
                    onMessage: { addListener(fn) { msgListeners.push(fn); } },
                    onDisconnect: { addListener(fn) { discListeners.push(fn); } },
                    postMessage(msg) {
                        posted.push(msg);
                        if (connectBehavior) {
                            connectBehavior(port, msg, {
                                emitMessage: (m) => msgListeners.forEach((fn) => fn(m)),
                                emitDisconnect: (errMsg) => {
                                    chrome.runtime.lastError = errMsg ? { message: errMsg } : null;
                                    discListeners.forEach((fn) => fn());
                                    chrome.runtime.lastError = null;
                                }
                            });
                        }
                    },
                    disconnect() {
                        port.disconnected = true;
                    }
                };
                port._emitMessage = (m) => msgListeners.forEach((fn) => fn(m));
                port._emitDisconnect = (errMsg) => {
                    chrome.runtime.lastError = errMsg ? { message: errMsg } : null;
                    discListeners.forEach((fn) => fn());
                    chrome.runtime.lastError = null;
                };
                createdPorts.push(port);
                return port;
            }
        },
        alarms: {
            create(name, info) {
                alarms.set(name, { name, ...info });
            },
            get(name, cb) {
                cb(alarms.get(name) || null);
            },
            clear(name, cb) {
                const existed = alarms.delete(name);
                cb(existed);
            },
            onAlarm: { addListener(fn) { alarmListeners.push(fn); } }
        },
        storage: {
            local: {
                get(key, cb) {
                    cb(key in storageData ? { [key]: storageData[key] } : {});
                },
                set(items, cb) {
                    Object.assign(storageData, structuredClone(items));
                    cb?.();
                }
            }
        },
        tabs: { onUpdated: { addListener() {} }, onActivated: { addListener() {} } },
        windows: { WINDOW_ID_NONE: -1, onFocusChanged: { addListener() {} } },
        scripting: {},
        action: {}
    };

    const sandbox = {
        chrome,
        navigator: { userAgent: "Mozilla/5.0 Chrome/131.0.0.0" },
        console: { info() {}, warn() {}, error() {} },
        URL,
        Set,
        Map,
        Promise,
        Number,
        String,
        Boolean,
        Object,
        Array,
        Math,
        Date,
        Error,
        setTimeout(fn, delay) {
            const id = nextTimeoutId++;
            scheduledTimeouts.push({ id, fn, delay, cleared: false });
            return id;
        },
        clearTimeout(id) {
            const entry = scheduledTimeouts.find((t) => t.id === id);
            if (entry) entry.cleared = true;
        },
        importScripts() {}
    };
    sandbox.globalThis = sandbox;

    vm.runInNewContext(browserApiSource, sandbox, { filename: "browser_api.js" });
    vm.runInNewContext(backgroundSource, sandbox, { filename: "background.js" });

    return {
        storageData,
        alarms,
        createdPorts,
        scheduledTimeouts,
        triggerAlarm(name) {
            alarmListeners.forEach((fn) => fn({ name }));
        },
        triggerStartup() {
            startupListeners.forEach((fn) => fn());
        },
        flushMicrotasks() {
            return new Promise((resolve) => setImmediate(resolve));
        }
    };
}

test("initial connection clears reconnect alarm and persists healthy state", async () => {
    const h = createChromeHarness({
        initialAlarms: { "aiforge-native-reconnect": { name: "aiforge-native-reconnect" } },
        initialStorage: { aiforgeNativeReconnectState: { reconnectNeeded: true, attempts: 3 } },
        connectBehavior(port, msg, api) {
            if (msg.type === "BROWSER_CONNECT") {
                api.emitMessage({ ok: true, status: "browser_connected", browserName: "Chrome" });
            }
        }
    });

    await h.flushMicrotasks();
    assert.equal(h.createdPorts.length, 1);
    assert.equal(h.alarms.has("aiforge-native-reconnect"), false);
    assert.equal(h.storageData.aiforgeNativeReconnectState.reconnectNeeded, false);
    assert.equal(h.storageData.aiforgeNativeReconnectState.attempts, 0);
});

test("port.onDisconnect schedules bounded backoff and creates persistent reconnect alarm", async () => {
    const h = createChromeHarness();
    await h.flushMicrotasks();
    assert.equal(h.createdPorts.length, 1);

    h.createdPorts[0]._emitDisconnect("Native host exited");
    await h.flushMicrotasks();

    assert.equal(h.alarms.has("aiforge-native-reconnect"), true);
    assert.equal(h.storageData.aiforgeNativeReconnectState.reconnectNeeded, true);
    assert.equal(h.scheduledTimeouts.length, 1);
    assert.equal(h.scheduledTimeouts[0].delay, 5000);

    // Trigger timer -> second disconnect doubles backoff to 10000ms
    h.scheduledTimeouts[0].fn();
    assert.equal(h.createdPorts.length, 2);
    h.createdPorts[1]._emitDisconnect("Still unavailable");
    await h.flushMicrotasks();
    assert.equal(h.scheduledTimeouts[1].delay, 10000);
});

test("browser_registration_failed creates reconnect alarm and clears port", async () => {
    const h = createChromeHarness({
        connectBehavior(port, msg, api) {
            if (msg.type === "BROWSER_CONNECT") {
                api.emitMessage({ ok: false, status: "browser_registration_failed", message: "Companion offline" });
            }
        }
    });

    await h.flushMicrotasks();
    assert.equal(h.createdPorts.length, 1);
    assert.equal(h.createdPorts[0].disconnected, true);
    assert.equal(h.alarms.has("aiforge-native-reconnect"), true);
    assert.equal(h.storageData.aiforgeNativeReconnectState.reconnectNeeded, true);
});

test("service-worker restart recreates missing reconnect alarm from storage", async () => {
    const h = createChromeHarness({
        initialStorage: { aiforgeNativeReconnectState: { reconnectNeeded: true, attempts: 2 } },
        initialAlarms: {}
    });

    await h.flushMicrotasks();
    assert.equal(h.alarms.has("aiforge-native-reconnect"), true);
    assert.equal(h.alarms.get("aiforge-native-reconnect").periodInMinutes, 1);
});

test("alarm event wakes worker, recovers companion connection, and clears alarm", async () => {
    let companionUp = false;
    const h = createChromeHarness({
        connectBehavior(port, msg, api) {
            if (msg.type === "BROWSER_CONNECT") {
                if (companionUp) {
                    api.emitMessage({ ok: true, status: "browser_connected", browserName: "Chrome" });
                } else {
                    api.emitMessage({ ok: false, status: "browser_registration_failed", message: "Down" });
                }
            }
        }
    });

    await h.flushMicrotasks();
    assert.equal(h.alarms.has("aiforge-native-reconnect"), true);

    companionUp = true;
    h.triggerAlarm("aiforge-native-reconnect");
    await h.flushMicrotasks();

    assert.equal(h.createdPorts.length, 2);
    assert.equal(h.alarms.has("aiforge-native-reconnect"), false);
    assert.equal(h.storageData.aiforgeNativeReconnectState.reconnectNeeded, false);
});

test("concurrent alarm and timer/startup events do not create duplicate native connections", async () => {
    const h = createChromeHarness();
    await h.flushMicrotasks();
    assert.equal(h.createdPorts.length, 1);

    h.triggerAlarm("aiforge-native-reconnect");
    h.triggerStartup();
    await h.flushMicrotasks();

    assert.equal(h.createdPorts.length, 1);
});
