import assert from "node:assert/strict";
import test from "node:test";
import fs from "node:fs";
import path from "node:path";
import { fileURLToPath } from "node:url";
import { createRequire } from "node:module";

const require = createRequire(import.meta.url);
const esbuild = require("esbuild");
const React = require("react");
const { renderToStaticMarkup } = require("react-dom/server");

const __dirname = path.dirname(fileURLToPath(import.meta.url));
const panelPath = path.resolve(__dirname, "AgentTasksPanel.jsx");
const panelRequire = createRequire(panelPath);

function loadPanelModule() {
    const source = fs.readFileSync(panelPath, "utf8");
    const stripped = source.replace(
        'import api from "../services/api";',
        'const api = { get: async () => ({ data: {} }), post: async () => ({ data: {} }), patch: async () => ({ data: {} }) };'
    );
    const transformed = esbuild.transformSync(stripped, {
        loader: "jsx",
        format: "cjs",
        jsx: "automatic",
        sourcefile: panelPath,
    });
    const mod = { exports: {} };
    const fn = new Function("exports", "require", "module", transformed.code);
    fn(mod.exports, panelRequire, mod);
    return mod.exports;
}

test("getActionExecutionPresentation marks started and outcome_unknown as unresolved with amber styling", () => {
    const { getActionExecutionPresentation } = loadPanelModule();

    const started = getActionExecutionPresentation({
        step: 1,
        tool: "send_communication_message",
        execution_state: "started",
        target: "Alice",
        result_status: "started",
    });
    assert.equal(started.isUnresolved, true);
    assert.equal(started.executionState, "started");
    assert.equal(started.target, "Alice");
    assert.equal(started.statusColor, "#fbbf24");
    assert.match(started.statusLabel, /Unresolved \(started\)/);

    const unknown = getActionExecutionPresentation({
        step: 2,
        tool: "perform_playwright_action",
        execution_state: "outcome_unknown",
        target: "#submit",
        result_status: "bridge_disconnected",
    });
    assert.equal(unknown.isUnresolved, true);
    assert.equal(unknown.executionState, "outcome_unknown");
    assert.equal(unknown.target, "#submit");
    assert.equal(unknown.statusColor, "#fbbf24");
    assert.match(unknown.statusLabel, /Unresolved \(outcome_unknown\)/);
});

test("getActionExecutionPresentation handles finalized and legacy actions without missing-field errors", () => {
    const { getActionExecutionPresentation } = loadPanelModule();

    const finalized = getActionExecutionPresentation({
        step: 3,
        tool: "perform_playwright_action",
        execution_state: "succeeded",
        target: "#next",
        ok: true,
        result_status: "clicked",
    });
    assert.equal(finalized.isUnresolved, false);
    assert.equal(finalized.statusColor, "#6ee7b7");
    assert.equal(finalized.statusLabel, "clicked");
    assert.equal(finalized.target, "#next");

    const legacy = getActionExecutionPresentation({
        step: 1,
        tool: "observe_desktop_screen",
        ok: true,
        completed: true,
    });
    assert.equal(legacy.isUnresolved, false);
    assert.equal(legacy.executionState, "");
    assert.equal(legacy.target, "");
    assert.equal(legacy.statusLabel, "Success");
});

test("buildExternalAiHandoffPrompt includes execution_state and target and never marks unresolved as successful", () => {
    const { buildExternalAiHandoffPrompt } = loadPanelModule();

    const prompt = buildExternalAiHandoffPrompt(
        {
            task_id: "task-ui-1",
            goal: "Send status update",
            current_step: 2,
            current_step_description: "Confirm send",
            actions: [
                {
                    step: 1,
                    tool: "observe_desktop_screen",
                    action: "observe",
                    result_status: "screen_sent",
                    ok: true,
                },
                {
                    step: 2,
                    tool: "send_communication_message",
                    action: "send",
                    target: "Alice",
                    execution_state: "outcome_unknown",
                    result_status: "bridge_disconnected",
                    ok: true,
                },
            ],
        },
        "CHATGPT"
    );

    const start = prompt.indexOf("TASK_SNAPSHOT_JSON:\n") + "TASK_SNAPSHOT_JSON:\n".length;
    const end = prompt.indexOf("\nEND_TASK_SNAPSHOT_JSON", start);
    const snapshot = JSON.parse(prompt.slice(start, end));

    assert.equal(snapshot.recent_actions.length, 2);
    assert.equal(snapshot.recent_actions[0].successful, true);
    assert.equal("execution_state" in snapshot.recent_actions[0], false);
    assert.equal("target" in snapshot.recent_actions[0], false);

    assert.equal(snapshot.recent_actions[1].execution_state, "outcome_unknown");
    assert.equal(snapshot.recent_actions[1].target, "Alice");
    assert.equal(snapshot.recent_actions[1].successful, false);
});

test("TaskActivityList renders unresolved started and outcome_unknown cards with amber warning styling", () => {
    const { TaskActivityList } = loadPanelModule();

    const html = renderToStaticMarkup(
        React.createElement(TaskActivityList, {
            actions: [
                {
                    step: 1,
                    tool: "perform_playwright_action",
                    action: "click",
                    execution_state: "started",
                    target: "#submit-btn",
                    ok: true,
                    result_status: "started",
                },
                {
                    step: 2,
                    tool: "send_communication_message",
                    action: "send",
                    execution_state: "outcome_unknown",
                    target: "Alice",
                    ok: false,
                    result_status: "bridge_disconnected",
                },
            ],
        })
    );

    assert.match(html, /Recorded activity \(2\)/);
    assert.match(html, /Unresolved \(started\)/);
    assert.match(html, /Unresolved \(outcome_unknown\)/);
    assert.match(html, /Target: #submit-btn/);
    assert.match(html, /Target: Alice/);
    assert.match(html, /color:#fbbf24/);
    assert.match(html, /rgba\(251, 191, 36, 0\.45\)/);
    assert.match(html, /rgba\(251, 191, 36, 0\.08\)/);
    assert.doesNotMatch(html, />Success</);
});

test("TaskActivityList redacts sensitive tokens in target and action without leaking raw args", () => {
    const { TaskActivityList } = loadPanelModule();

    const html = renderToStaticMarkup(
        React.createElement(TaskActivityList, {
            actions: [
                {
                    step: 1,
                    tool: "open_website",
                    action: "Bearer supersecrettoken12345",
                    target: "https://example.com?api_key=my_secret_key_999&token=sk-1234567890abcdef1234",
                    execution_state: "succeeded",
                    ok: true,
                    result_status: "opened",
                },
            ],
        })
    );

    assert.match(html, /Target:/);
    assert.doesNotMatch(html, /supersecrettoken12345/);
    assert.doesNotMatch(html, /my_secret_key_999/);
    assert.doesNotMatch(html, /sk-1234567890abcdef1234/);
    assert.match(html, /\[REDACTED\]/);
});

test("TaskActivityList preserves finalized, legacy, null-field rendering and latest-25 ordering", () => {
    const { TaskActivityList } = loadPanelModule();

    const manyActions = Array.from({ length: 28 }, (_, i) => ({
        step: i + 1,
        tool: `tool_${i + 1}`,
        action: i === 27 ? null : `act_${i + 1}`,
        execution_state: i === 26 ? "succeeded" : i === 25 ? "failed" : undefined,
        target: i === 27 ? null : undefined,
        ok: i === 26,
        completed: i === 25 || i === 26,
        result_status: i === 26 ? "clicked" : i === 25 ? "element_not_found" : undefined,
    }));

    const html = renderToStaticMarkup(
        React.createElement(TaskActivityList, { actions: manyActions })
    );

    assert.match(html, /Recorded activity \(28\)/);
    // Earliest 3 actions truncated by slice(-25)
    assert.doesNotMatch(html, /tool_1\b/);
    assert.doesNotMatch(html, /tool_2\b/);
    assert.doesNotMatch(html, /tool_3\b/);
    // Latest 25 actions present in order
    assert.match(html, /tool_4/);
    assert.match(html, /tool_26/);
    assert.match(html, /tool_27/);
    assert.match(html, /tool_28/);
    assert.ok(html.indexOf("tool_4") < html.indexOf("tool_26"));
    assert.ok(html.indexOf("tool_26") < html.indexOf("tool_28"));
    // Finalized & legacy labels rendered cleanly without undefined/null
    assert.match(html, /element_not_found · failed/);
    assert.match(html, /clicked · succeeded/);
    assert.match(html, /Recorded/);
    assert.doesNotMatch(html, /undefined/);
    assert.doesNotMatch(html, /\bnull\b/);
});

test("AgentTasksPanel exposes explicit I've solved CAPTCHA — Resume task control", () => {
    const panelSource = fs.readFileSync(
        path.join(__dirname, "AgentTasksPanel.jsx"),
        "utf8"
    );
    assert.match(panelSource, /I've solved CAPTCHA — Resume task/);
    assert.match(panelSource, /\/api\/v1\/agent-tasks\/\$\{taskId\}\/captcha-resume/);
});


test("AgentTasksPanel renders pending approval cards with Approve/Reject controls and duplicate-click guard", () => {
    const source = fs.readFileSync(panelPath, "utf8");
    assert.match(source, /approval-card-\$\{apId\}/);
    assert.match(source, /Approval Required \(\{approval\.risk_level \|\| "HIGH"\}\)/);
    assert.match(source, /\/approvals\/\$\{encodeURIComponent\(apId\)\}\/approve/);
    assert.match(source, /\/approvals\/\$\{encodeURIComponent\(apId\)\}\/reject/);
    assert.match(source, /disabled=\{Boolean\(busyTaskId\)\}/);
    assert.match(source, /expectedPayloadHash: approval\.payload_hash/);
});


test("AgentTasksPanel renders ApprovalHistoryList for EXECUTED, EXPIRED, REJECTED, and OUTCOME_UNKNOWN states", () => {
    const source = fs.readFileSync(panelPath, "utf8");
    assert.match(source, /function ApprovalHistoryList\(\{ approvals \}\)/);
    assert.match(source, /<ApprovalHistoryList approvals=\{detailedTask\.approvals\} \/>/);
    assert.match(source, /st === "OUTCOME_UNKNOWN" \|\| st === "EXPIRED"/);
    assert.match(source, /st === "REJECTED" \|\| st === "FAILED"/);
});

test("AgentTasksPanel renders Pause and Cancel task controls before View saved details and renders execution_plan_json", () => {
    const source = fs.readFileSync(panelPath, "utf8");
    const pauseIdx = source.indexOf('updateTask(task, "pause")');
    const cancelIdx = source.indexOf('updateTask(task, "cancel")');
    const detailsBtnIdx = source.indexOf("View saved details");
    assert.ok(pauseIdx !== -1 && cancelIdx !== -1 && detailsBtnIdx !== -1);
    assert.ok(pauseIdx < detailsBtnIdx, "Pause button should appear before View saved details");
    assert.ok(cancelIdx < detailsBtnIdx, "Cancel task button should appear before View saved details");
    assert.match(source, /Saved execution plan \(\{planSteps\.length\}\)/);
    assert.match(source, /planSteps\.length === 0 && visibleActions\.length === 0/);
});
