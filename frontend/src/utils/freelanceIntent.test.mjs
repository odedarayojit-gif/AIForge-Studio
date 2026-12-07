import test from "node:test";
import assert from "node:assert/strict";
import fs from "node:fs";
import path from "node:path";
import { fileURLToPath } from "node:url";

import {
    isFreelanceTaskIntent,
    isAutonomousTaskIntent,
    formatAutonomousTaskUpdate,
    formatFreelanceTaskUpdate,
    runAutonomousTaskSubmission
} from "./freelanceIntent.js";

const __dirname = path.dirname(fileURLToPath(import.meta.url));
const chatBoxSource = fs.readFileSync(
    path.join(__dirname, "../components/ChatBox.jsx"),
    "utf8"
);

test("explicit autonomous research and comparison prompts trigger autonomous task intent", () => {
    assert.equal(
        isAutonomousTaskIntent(
            "Research official Spring Boot REST documentation and summarize it with source links."
        ),
        true
    );
    assert.equal(
        isAutonomousTaskIntent("Find and compare the top five relevant options."),
        true
    );
    assert.equal(
        isAutonomousTaskIntent(
            "Research this topic, inspect reliable sources, and prepare a report."
        ),
        true
    );
    assert.equal(
        isAutonomousTaskIntent(
            "Inspect the API endpoints and prepare a summary report."
        ),
        true
    );
});

test("freelance intent behavior and formatting are preserved", () => {
    const prompt = "Find freelance React gigs on Upwork and shortlist top 3";
    assert.equal(isFreelanceTaskIntent(prompt), true);
    assert.equal(isAutonomousTaskIntent(prompt), true);

    const formatted = formatFreelanceTaskUpdate({
        task_id: "task-f1",
        status: "waiting_user",
        current_step_description: "Awaiting user input"
    });
    assert.match(formatted, /Autonomous Freelance Task Update/);
    assert.match(formatted, /Task ID: task-f1/);
    assert.match(formatted, /Action needed:/);
});

test("ordinary conversational prompts remain in normal Chat", () => {
    assert.equal(isAutonomousTaskIntent("What is Spring Boot?"), false);
    assert.equal(isAutonomousTaskIntent("Explain how REST APIs work."), false);
    assert.equal(isAutonomousTaskIntent("How do I write a unit test in Java?"), false);
    assert.equal(isAutonomousTaskIntent("Hello, how are you?"), false);
    assert.equal(isAutonomousTaskIntent("Summarize"), false);
});

test("runAutonomousTaskSubmission creates task with projectId, polls progress, and stops on terminal state", async () => {
    const messages = [];
    const sendingStates = [];
    const scheduled = [];
    let detailCalls = 0;

    const result = await runAutonomousTaskSubmission({
        goal: "Research official Spring Boot REST documentation and summarize it with source links.",
        projectId: 42,
        startAgentTask: async (goal, projectId) => {
            assert.equal(projectId, 42);
            assert.match(goal, /Spring Boot REST/);
            return {
                ok: true,
                task: { task_id: "task-auto-1", status: "queued" }
            };
        },
        getAgentTaskById: async (taskId) => {
            assert.equal(taskId, "task-auto-1");
            detailCalls += 1;
            if (detailCalls === 1) {
                return {
                    task: {
                        task_id: "task-auto-1",
                        status: "running",
                        current_step: 1,
                        current_step_description: "Inspecting official docs"
                    }
                };
            }
            return {
                task: {
                    task_id: "task-auto-1",
                    status: "completed",
                    current_step: 2,
                    current_step_description: "Summary ready",
                    checkpoint_json: JSON.stringify({ notes: "Done with 3 verified links." })
                }
            };
        },
        onMessage: (m) => messages.push(m),
        onSendingChange: (v) => sendingStates.push(v),
        schedulePoll: (fn) => scheduled.push(fn)
    });

    assert.equal(result.createdTaskId, "task-auto-1");
    assert.equal(result.createdStatus, "queued");
    assert.deepEqual(sendingStates, [true, false]);
    assert.equal(messages.length, 1);
    assert.match(messages[0].content, /Started an autonomous task\./);
    assert.match(messages[0].content, /Task ID: task-auto-1/);
    assert.equal(scheduled.length, 1);

    // Poll 1 -> running
    await scheduled[0]();
    assert.equal(messages.length, 2);
    assert.match(messages[1].content, /Autonomous Task Update/);
    assert.match(messages[1].content, /Status: running/);
    assert.equal(scheduled.length, 2);

    // Poll 2 -> completed (terminal, no further polls scheduled)
    await scheduled[1]();
    assert.equal(messages.length, 3);
    assert.match(messages[2].content, /Status: completed/);
    assert.match(messages[2].content, /Done with 3 verified links\./);
    assert.equal(scheduled.length, 2);
});

test("runAutonomousTaskSubmission restores sending state on API error", async () => {
    const messages = [];
    const sendingStates = [];

    await assert.rejects(
        () =>
            runAutonomousTaskSubmission({
                goal: "Find and compare the top five relevant options.",
                projectId: 7,
                startAgentTask: async () => ({
                    ok: false,
                    message: "Backend rejected task"
                }),
                getAgentTaskById: async () => ({}),
                onMessage: (m) => messages.push(m),
                onSendingChange: (v) => sendingStates.push(v)
            }),
        /Backend rejected task/
    );

    assert.deepEqual(sendingStates, [true, false]);
    assert.equal(messages.length, 0);
});

test("ChatBox preserves attachment gating and duplicate-submission guard", () => {
    assert.match(
        chatBoxSource,
        /currentDocumentIds\.length === 0 &&\s*currentDocumentFiles\.length === 0 &&\s*!selectedImage &&\s*isAutonomousTaskIntent\(currentMessage\)/
    );
    assert.match(chatBoxSource, /if \(!currentMessage \|\| sendingRef\.current\) \{\s*return;\s*\}/);
    assert.match(chatBoxSource, /finally \{\s*sendingRef\.current = false;\s*\}/);
    assert.doesNotThrow(() =>
        formatAutonomousTaskUpdate({ task_id: "t1", status: "failed", checkpoint_json: "{bad" })
    );
});

test("formatAutonomousTaskUpdate renders final_answer, verified sources, and transparent missing-answer notice", () => {
    const withAnswer = formatAutonomousTaskUpdate({
        task_id: "t-ans",
        status: "completed",
        current_step_description: "Verified Spring Boot docs",
        checkpoint_json: JSON.stringify({
            final_answer: "Spring Boot REST docs cover RestClient and WebMvc.",
            source_urls: ["https://docs.spring.io/spring-boot/reference/web/servlet.html"],
            notes: "control_connected_browser: page_content_read"
        })
    });
    assert.match(withAnswer, /Spring Boot REST docs cover RestClient and WebMvc\./);
    assert.match(withAnswer, /Sources:\n- https:\/\/docs\.spring\.io\/spring-boot\/reference\/web\/servlet\.html/);
    assert.doesNotMatch(withAnswer, /control_connected_browser: page_content_read/);

    const missingAnswer = formatAutonomousTaskUpdate({
        task_id: "t-stub",
        status: "completed",
        checkpoint_json: JSON.stringify({
            verification: "Checked page",
            notes: "control_connected_browser: page_content_read"
        })
    });
    assert.match(missingAnswer, /no synthesized final answer was recorded/);
    assert.match(missingAnswer, /Verification: Checked page/);
});

test("ChatBox uses word-boundary visual matching so text-only endpoint research never triggers vision", () => {
    assert.match(chatBoxSource, /const matchesWholeKeyword = \(text, keyword\) =>/);
    assert.match(chatBoxSource, /\\b\(highlight\|circle\|box\|mark\|point\|show me/);
    assert.doesNotMatch(chatBoxSource, /screenPrompt\.includes\(keyword\)/);
});

test("runAutonomousTaskSubmission links conversationId and never emits duplicate terminal messages", async () => {
    const messages = [];
    const scheduled = [];
    let convIdSeen = null;

    await runAutonomousTaskSubmission({
        goal: "Research official Spring Boot REST documentation and summarize it with source links.",
        projectId: 9,
        conversationId: null,
        linkConversation: true,
        startAgentTask: async (_goal, _projectId, conversationId, linkConversation) => {
            assert.equal(conversationId, null);
            assert.equal(linkConversation, true);
            return {
                ok: true,
                conversation_id: 77,
                task: { task_id: "t-conv-1", status: "queued", conversation_id: 77 }
            };
        },
        getAgentTaskById: async () => ({
            task: {
                task_id: "t-conv-1",
                status: "completed",
                current_step: 2,
                current_step_description: "Done",
                checkpoint_json: JSON.stringify({
                    final_answer: "Verified answer.",
                    source_urls: ["https://docs.spring.io/spring-boot/"]
                })
            }
        }),
        onConversationId: (id) => { convIdSeen = id; },
        onMessage: (m) => messages.push(m),
        schedulePoll: (fn) => scheduled.push(fn)
    });

    assert.equal(convIdSeen, 77);
    await scheduled[0]();
    await scheduled[0]();
    assert.equal(messages.length, 2);
    assert.match(messages[1].content, /Verified answer\./);
});


test("math, statistics, and compound-interest queries remain in normal Chat instead of autonomous tasks", () => {
    assert.equal(isAutonomousTaskIntent("Calculate factorial(20)"), false);
    assert.equal(isAutonomousTaskIntent("Is 2147483647 prime?"), false);
    assert.equal(isAutonomousTaskIntent("Find the GCD of 48, 180, and 36"), false);
    assert.equal(isAutonomousTaskIntent("Calculate the mean of 10, 20, 30, 40"), false);
    assert.equal(
        isAutonomousTaskIntent("Compare compound interest on 10000 at 6% for 10 years vs 8% for 7 years"),
        false
    );
    assert.equal(isAutonomousTaskIntent("2 + 3 * (4 + 5)^2"), false);
});


test("formatAutonomousTaskUpdate displays pending approval summary, destination, risk level, and expiry in Chat", () => {
    const output = formatAutonomousTaskUpdate({
        task_id: "t-app-1",
        status: "waiting_user",
        current_step_description: "Approval required (HIGH): send_message -> Alice",
        pending_approvals: [
            {
                approval_id: "ap-1",
                action_type: "send_message",
                resource_or_destination: "Alice",
                risk_level: "HIGH",
                expires_at: "2026-12-05T13:00:00Z",
                action_preview: "Send proposal v1 to Alice"
            }
        ]
    });
    assert.match(output, /Pending Approval Required:/);
    assert.match(output, /\[HIGH\] send_message -> Alice/);
    assert.match(output, /Preview: Send proposal v1 to Alice/);
});
