import assert from "node:assert/strict";
import test from "node:test";
import fs from "node:fs";
import path from "node:path";
import { fileURLToPath } from "node:url";

const __dirname = path.dirname(fileURLToPath(import.meta.url));
const workspaceSource = fs.readFileSync(path.resolve(__dirname, "VoiceWorkspace.jsx"), "utf8");

test("VoiceWorkspace provides separate Autonomous Worker start/stop/status controls", () => {
    assert.match(workspaceSource, /\/api\/v1\/voice-bridge\/worker\/status/);
    assert.match(workspaceSource, /\/api\/v1\/voice-bridge\/worker\/start/);
    assert.match(workspaceSource, /\/api\/v1\/voice-bridge\/worker\/stop/);
    assert.match(workspaceSource, /data-testid="start-worker-btn"/);
    assert.match(workspaceSource, /data-testid="stop-worker-btn"/);
    assert.match(workspaceSource, /data-testid="worker-status-label"/);
    // Duplicate click guard and non-optimistic API check
    assert.match(workspaceSource, /if \(workerBusy \|\| workerStatus === "running"\) return;/);
    assert.match(workspaceSource, /if \(workerBusy \|\| workerStatus === "stopped"\) return;/);
    assert.match(workspaceSource, /if \(!data\.success\) \{\s*throw new Error/);
    // Voice stop endpoint remains separate
    assert.match(workspaceSource, /\/api\/v1\/voice-bridge\/stop/);
});

test("VoiceWorkspace only triggers /api/v1/voice-bridge/start from explicit user click (startVoiceSession)", () => {
    const startMatches = workspaceSource.match(/\/api\/v1\/voice-bridge\/start/g) || [];
    assert.equal(startMatches.length, 1);
    assert.match(workspaceSource, /const startVoiceSession = async \(\) => \{[\s\S]*getDisplayMedia[\s\S]*\/api\/v1\/voice-bridge\/start/);
    assert.match(workspaceSource, /onClick=\{startVoiceSession\}/);
});

test("VoiceWorkspace provides explicit Desktop Companion start/stop/status controls separate from Worker and Voice", () => {
    assert.match(workspaceSource, /\/api\/v1\/desktop-companion\/status/);
    assert.match(workspaceSource, /\/api\/v1\/desktop-companion\/start/);
    assert.match(workspaceSource, /\/api\/v1\/desktop-companion\/stop/);
    assert.match(workspaceSource, /data-testid="start-companion-btn"/);
    assert.match(workspaceSource, /data-testid="stop-companion-btn"/);
    assert.match(workspaceSource, /data-testid="companion-status-label"/);
    assert.match(workspaceSource, /if \(companionBusy \|\| companionStatus === "running"\) return;/);
    assert.match(workspaceSource, /if \(companionBusy \|\| companionStatus === "stopped"\) return;/);
    assert.match(workspaceSource, /onClick=\{handleStartCompanion\}/);
    assert.match(workspaceSource, /onClick=\{handleStopCompanion\}/);
});

test("VoiceWorkspace provides idempotent explicit R13 Pilot Setup action", () => {
    assert.match(workspaceSource, /data-testid="r13-pilot-setup-btn"/);
    assert.match(workspaceSource, /if \(pilotBusy \|\| pilotTaskId\) return;/);
    assert.match(workspaceSource, /taskType:\s*"engineering"/);
    assert.match(workspaceSource, /requiresApproval:\s*true/);
});

test("VoiceWorkspace provides Unified Start/Stop Voice Workspace, BALANCED AUTONOMY badge, and read-only Open Existing R13 Pilot", () => {
    assert.match(workspaceSource, /data-testid="start-voice-workspace-btn"/);
    assert.match(workspaceSource, /data-testid="stop-voice-workspace-btn"/);
    assert.match(workspaceSource, /data-testid="autonomy-mode-badge"/);
    assert.match(workspaceSource, /BALANCED AUTONOMY/);
    assert.match(workspaceSource, /workspaceOpGenRef/);
    assert.match(workspaceSource, /data-testid="r13-open-existing-btn"/);
    assert.match(workspaceSource, /Open Existing R13 Pilot/);
});

test("VoiceWorkspace propagates workspaceSessionId to worker/start and guards against duplicate R13 pilot creation", () => {
    assert.match(workspaceSource, /\/api\/v1\/voice-bridge\/worker\/start",\s*\{\s*workspaceSessionId:\s*startedSessionId\s*\}/);
    assert.match(workspaceSource, /\/api\/v1\/voice-bridge\/worker\/start",\s*\{\s*workspaceSessionId\s*\}/);
    assert.match(workspaceSource, /if \(!workspaceSessionId\)\s*\{/);
    assert.match(workspaceSource, /Number\(resolvedProjectId\)\s*===\s*959/);
    assert.match(workspaceSource, /Existing R13 Pilot Locked/);
});

test("VoiceWorkspace uses honest screenStatus states and on-demand session-bound frame bridge", () => {
    assert.doesNotMatch(workspaceSource, /screenSelected\s*\?\s*"VERIFIED"/);
    assert.match(workspaceSource, /data-testid="screen-status-label"/);
    assert.match(workspaceSource, /"NOT_SHARED"/);
    assert.match(workspaceSource, /"SHARE_GRANTED"/);
    assert.match(workspaceSource, /"FRAME_CAPTURE_READY"/);
    assert.match(workspaceSource, /"FRAME_DELIVERED"/);
    assert.match(workspaceSource, /"SCREEN_OBSERVATION_FAILED"/);
    assert.match(workspaceSource, /\/api\/v1\/voice-bridge\/screen-frame\/pending/);
    assert.match(workspaceSource, /\/api\/v1\/voice-bridge\/screen-frame\/submit/);
    assert.match(workspaceSource, /captureSingleFrameFromStream/);
});

test("VoiceWorkspace provides read-only Project File Intelligence search, preview, cancel, and IntelliJ open", () => {
    assert.match(workspaceSource, /data-testid="file-intelligence-card"/);
    assert.match(workspaceSource, /data-testid="file-search-input"/);
    assert.match(workspaceSource, /data-testid="file-search-mode"/);
    assert.match(workspaceSource, /data-testid="file-search-btn"/);
    assert.match(workspaceSource, /data-testid="file-search-cancel-btn"/);
    assert.match(workspaceSource, /data-testid="file-preview-panel"/);
    assert.match(workspaceSource, /data-testid="file-ide-message"/);
    assert.match(workspaceSource, /new AbortController\(\)/);
    assert.match(workspaceSource, /handleCancelFileSearch/);
    assert.match(workspaceSource, /handlePreviewProjectFile/);
    assert.match(workspaceSource, /\/api\/v1\/project-files\/search/);
    assert.match(workspaceSource, /\/api\/v1\/project-files\/list-directory/);
    assert.match(workspaceSource, /\/api\/v1\/project-files\/read/);
    assert.match(workspaceSource, /\/api\/v1\/project-files\/cancel\//);
    assert.match(workspaceSource, /\/api\/v1\/project-files\/open-check/);
    assert.match(workspaceSource, /http:\/\/127\.0\.0\.1:38476\/intellij\/open/);
    assert.match(workspaceSource, /expected_project_root:\s*verified\.project_root/);
    assert.match(workspaceSource, /stale_project_context/);
});

test("VoiceWorkspace provides Persistent Missions, Needs-You cards, Approval preview, and Pause/Resume/Stop controls", () => {
    assert.match(workspaceSource, /data-testid="needs-you-workspace"/);
    assert.match(workspaceSource, /data-testid="mission-goal-input"/);
    assert.match(workspaceSource, /data-testid="mission-start-btn"/);
    assert.match(workspaceSource, /data-testid="needs-you-card"/);
    assert.match(workspaceSource, /data-testid="needs-you-resume-btn"/);
    assert.match(workspaceSource, /data-testid="mission-approval-preview"/);
    assert.match(workspaceSource, /data-testid="mission-approve-submit-btn"/);
    assert.match(workspaceSource, /\/api\/v1\/missions\/start/);
    assert.match(workspaceSource, /\/api\/v1\/missions/);
    assert.match(workspaceSource, /\/respond/);
    assert.match(workspaceSource, /\/approve-submission/);
    assert.match(workspaceSource, /"pause"/);
    assert.match(workspaceSource, /"resume"/);
    assert.match(workspaceSource, /"cancel"/);
    assert.match(workspaceSource, /data-testid="mission-ide-disconnected"/);
    assert.match(workspaceSource, /data-testid="mission-verified-file"/);
    assert.match(workspaceSource, /data-testid="mission-opportunities-list"/);
    assert.match(workspaceSource, /active_discovery_provider/);
    assert.match(workspaceSource, /websites_searched/);
    assert.match(workspaceSource, /data-testid="file-project-select"/);
    assert.match(workspaceSource, /data-testid="file-active-project-info"/);
    assert.match(workspaceSource, /data-testid="chrome-bridge-status"/);
    assert.match(workspaceSource, /data-testid="intellij-bridge-status"/);
    assert.match(workspaceSource, /data-testid="voice-mic-status"/);
});

test("ChatBox and chatService expose user-controlled useMemory toggle and propagate explicit boolean", () => {
    const chatBoxSource = fs.readFileSync(path.resolve("src/components/ChatBox.jsx"), "utf8");
    const chatServiceSource = fs.readFileSync(path.resolve("src/services/chatService.js"), "utf8");
    assert.match(chatBoxSource, /data-testid="chat-memory-toggle"/);
    assert.match(chatBoxSource, /useState\(true\)/);
    assert.match(chatBoxSource, /useMemory \? "Memory: ON" : "Memory: OFF"/);
    assert.match(chatServiceSource, /useMemory = true/);
    assert.match(chatServiceSource, /useMemory:\s*useMemory !== false/);
});
