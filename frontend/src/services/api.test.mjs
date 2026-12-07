import assert from "node:assert/strict";
import test from "node:test";
import axios from "axios";

const store = new Map();
globalThis.localStorage = {
    getItem: (key) => (store.has(key) ? store.get(key) : null),
    setItem: (key, value) => store.set(key, String(value)),
    removeItem: (key) => store.delete(key),
    clear: () => store.clear(),
};

const apiModule = await import("./api.js");
const api = apiModule.default;
const {
    ensureAccessToken,
    isAccessTokenExpiring,
    isValidJwtStructure,
    clearAuthentication,
} = apiModule;

function makeJwt(payloadObj) {
    const header = Buffer.from(JSON.stringify({ alg: "HS256", typ: "JWT" })).toString("base64url");
    const payload = Buffer.from(JSON.stringify(payloadObj)).toString("base64url");
    return `${header}.${payload}.sig`;
}

test("malformed JWTs, literal null/undefined, and missing/invalid exp fail closed", async () => {
    store.clear();
    assert.equal(isAccessTokenExpiring(), true);

    for (const bad of ["null", "undefined", "", "not-a-jwt", "a.b", "a.b.c.d", "a.!!!.c"]) {
        localStorage.setItem("token", bad);
        assert.equal(isValidJwtStructure(bad), false, `expected invalid for ${bad}`);
        assert.equal(isAccessTokenExpiring(bad), true, `expected expiring for ${bad}`);
        assert.equal(await ensureAccessToken(), null);
    }

    const noExpJwt = makeJwt({ sub: "user@aiforge.local" });
    localStorage.setItem("token", noExpJwt);
    assert.equal(isValidJwtStructure(noExpJwt), false);
    assert.equal(isAccessTokenExpiring(noExpJwt), true);
    assert.equal(await ensureAccessToken(), null);

    const badExpJwt = makeJwt({ sub: "user@aiforge.local", exp: "not-a-number" });
    localStorage.setItem("token", badExpJwt);
    assert.equal(isValidJwtStructure(badExpJwt), false);
    assert.equal(isAccessTokenExpiring(badExpJwt), true);
    assert.equal(await ensureAccessToken(), null);
});

test("valid non-expiring JWT passes ensureAccessToken", async () => {
    store.clear();
    const validJwt = makeJwt({ sub: "user@aiforge.local", exp: Math.floor(Date.now() / 1000) + 3600 });
    localStorage.setItem("token", validJwt);
    assert.equal(isValidJwtStructure(validJwt), true);
    assert.equal(isAccessTokenExpiring(validJwt), false);
    assert.equal(await ensureAccessToken(), validJwt);
});

test("concurrent ensureAccessToken calls share a single refreshPromise", async () => {
    store.clear();
    localStorage.setItem("token", "malformed");
    localStorage.setItem("refreshToken", "refresh-1");

    const refreshedJwt = makeJwt({ sub: "user@aiforge.local", exp: Math.floor(Date.now() / 1000) + 3600 });
    const origPost = axios.post;
    let refreshCalls = 0;

    axios.post = async (url) => {
        if (String(url).includes("/api/v1/auth/refresh")) {
            refreshCalls += 1;
            await new Promise((r) => setTimeout(r, 20));
            return { data: { accessToken: refreshedJwt, refreshToken: "refresh-2" } };
        }
        return { data: {} };
    };

    try {
        const [t1, t2, t3] = await Promise.all([
            ensureAccessToken(),
            ensureAccessToken(),
            ensureAccessToken(),
        ]);
        assert.equal(refreshCalls, 1);
        assert.equal(t1, refreshedJwt);
        assert.equal(t2, refreshedJwt);
        assert.equal(t3, refreshedJwt);
    } finally {
        axios.post = origPost;
    }
});

test("request interceptor preserves explicit Authorization and never attaches cleared/malformed tokens", async () => {
    store.clear();
    const reqHandler = api.interceptors.request.handlers[0].fulfilled;

    // 1. Explicit Authorization preserved even when localStorage was cleared
    clearAuthentication();
    const explicitConfig = await reqHandler({
        url: "/api/v1/desktop-companion/start",
        headers: { Authorization: "Bearer explicit.jwt.token" },
    });
    assert.equal(explicitConfig.headers.Authorization, "Bearer explicit.jwt.token");

    // 2. Cleared or malformed token produces no Authorization header
    localStorage.setItem("token", "null");
    const clearedConfig = await reqHandler({ url: "/api/v1/desktop-companion/status", headers: {} });
    assert.equal(clearedConfig.headers.Authorization, undefined);

    // 3. Valid token in localStorage is attached when no explicit header is provided
    const validJwt = makeJwt({ sub: "user@aiforge.local", exp: Math.floor(Date.now() / 1000) + 3600 });
    localStorage.setItem("token", validJwt);
    const attachedConfig = await reqHandler({ url: "/api/v1/desktop-companion/status", headers: {} });
    assert.equal(attachedConfig.headers.Authorization, `Bearer ${validJwt}`);
});
