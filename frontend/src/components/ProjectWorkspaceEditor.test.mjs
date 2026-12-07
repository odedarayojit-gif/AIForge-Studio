import assert from "node:assert/strict";
import test from "node:test";
import fs from "node:fs";
import path from "node:path";
import { fileURLToPath } from "node:url";
import { computeLineDiff, parseNaturalWorkspaceCommand } from "../utils/workspaceCommandUtils.js";

const __dirname = path.dirname(fileURLToPath(import.meta.url));
const editorSource = fs.readFileSync(path.resolve(__dirname, "ProjectWorkspaceEditor.jsx"), "utf8");

test("parseNaturalWorkspaceCommand routes open, navigate, explain, save, and test commands", () => {
    assert.deepEqual(parseNaturalWorkspaceCommand("Open MemoryService.java"), {
        action: "open_file",
        target: "MemoryService.java",
    });
    assert.deepEqual(parseNaturalWorkspaceCommand("Go to the method searchTopMemory1536"), {
        action: "navigate_symbol",
        target: "searchTopMemory1536",
    });
    assert.deepEqual(parseNaturalWorkspaceCommand("Explain error on line 45"), {
        action: "explain_current",
        lineNumber: 45,
    });
    assert.deepEqual(parseNaturalWorkspaceCommand("Explain this method"), {
        action: "explain_current",
        lineNumber: null,
    });
    assert.deepEqual(parseNaturalWorkspaceCommand("Run the backend tests"), {
        action: "run_tests",
        suite: "backend_maven",
    });
    assert.deepEqual(parseNaturalWorkspaceCommand("Save these changes"), {
        action: "save_file",
    });
    assert.deepEqual(parseNaturalWorkspaceCommand("Find my DAA Unit 4 PPT"), {
        action: "discover_documents",
        query: "Find my DAA Unit 4 PPT",
    });
});

test("computeLineDiff identifies modified lines accurately", () => {
    const diff = computeLineDiff("line1\noldValue\nline3", "line1\nnewValue\nline3");
    const changed = diff.filter((d) => d.type !== "equal");
    assert.equal(changed.length, 2);
    assert.deepEqual(changed[0], { type: "remove", line: 2, text: "oldValue" });
    assert.deepEqual(changed[1], { type: "add", line: 2, text: "newValue" });
});

test("ProjectWorkspaceEditor enforces guarded edit, stale hash check, approval bar, and test runner", () => {
    assert.match(editorSource, /\/api\/v1\/code-agent\/apply-guarded-edit/);
    assert.match(editorSource, /\/api\/v1\/code-agent\/rollback/);
    assert.match(editorSource, /native-editor-rollback-btn/);
    assert.match(editorSource, /expectedCurrentHash:\s*activeHash/);
    assert.match(editorSource, /native-editor-stale-warning/);
    assert.match(editorSource, /native-editor-approval-bar/);
    assert.match(editorSource, /\/api\/v1\/project-files\/run-tests/);
    assert.match(editorSource, /IntelliJ:\s*Optional/);
});
