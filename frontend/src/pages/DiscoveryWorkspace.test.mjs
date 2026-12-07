import assert from "node:assert/strict";
import test from "node:test";
import fs from "node:fs";
import path from "node:path";
import { fileURLToPath } from "node:url";

const __dirname = path.dirname(fileURLToPath(import.meta.url));
const discoverySource = fs.readFileSync(path.resolve(__dirname, "DiscoveryWorkspace.jsx"), "utf8");
const appSource = fs.readFileSync(path.resolve(__dirname, "../App.jsx"), "utf8");

test("DiscoveryWorkspace renders autonomous provider status without manual Discover/Connect buttons", () => {
    assert.match(appSource, /path="\/discovery"/);
    assert.match(discoverySource, /\/api\/v1\/discovery\/registry/);
    for (const status of ["CONNECTED", "SUPPORTED", "EVALUATED", "DISCOVERED", "AUTH_REQUIRED", "STALE_SESSION", "WAITING_USER", "UNAVAILABLE", "DEPRECATED"]) {
        assert.match(discoverySource, new RegExp(status));
    }
    assert.match(discoverySource, /Lifecycle:/);
    assert.match(discoverySource, /Auth:/);
    assert.match(discoverySource, /Auth Requirement:/);
    assert.match(discoverySource, /Verified Capabilities:/);
    assert.match(discoverySource, /Last Health Check:/);
    assert.match(discoverySource, /Recovery:/);
    assert.match(discoverySource, /Current Blocker:/);

    // Must not expose manual Discover / Evaluate / Connect / Reconnect action buttons
    assert.doesNotMatch(discoverySource, /Discover Candidate/);
    assert.doesNotMatch(discoverySource, /Authorize Connection/);
    assert.doesNotMatch(discoverySource, /Reconnect/);
});
