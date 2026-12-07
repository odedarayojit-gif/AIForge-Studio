const FREELANCE_ACTION_RE =
    /\b(find|search|look for|browse|shortlist|evaluate|analy[sz]e|review|draft|write|prepare|create|help me with)\b/i;

const FREELANCE_DOMAIN_RE =
    /\b(freelance|upwork|fiverr|freelancer\.com|toptal|gig|gigs|client proposal|job proposal|project proposal|bid proposal|client requirements|freelance opportunities|freelance projects|freelance jobs)\b/i;

const NON_TASK_QUESTION_RE =
    /^(what is|what are|who is|when was|where is|why is|why does|how does|how do|explain|define|tell me about|can you explain|could you explain|difference between)\b/i;

const AUTONOMOUS_RESEARCH_ACTION_RE =
    /\b(research|investigate|deep dive|find and compare|compare|shortlist|inspect|audit|compile|gather|find|check|verify)\b/i;

const AUTONOMOUS_DELIVERABLE_RE =
    /\b(documentation|docs|official|source links|sources|links|url|report|summary|summarize|summarise|top \d+|top five|top three|relevant options|options|alternatives|comparison|findings|step by step|prepare a|create a|write a)\b/i;

const EXPLICIT_DELEGATION_PHRASE_RE =
    /\b(find and compare|compare the top|inspect reliable sources|prepare a report|summarize it with source links|autonomous task|delegate this task|run an agent task|official .* (?:docs|documentation|url|link))\b/i;

const MATH_CALCULATION_INTENT_RE =
    /\b(calculate|compute|evaluate|factorial|fibonacci|is\s+\d+\s+prime|prime\s+check|gcd|greatest common divisor|lcm|least common multiple|compound interest|mean|median|mode|stddev|standard deviation|variance|percent(?:age)?\s+of|sqrt|square root)\b/i;

const PURE_MATH_EXPRESSION_RE =
    /^[0-9+\-*/%^().,\s]+$/;

/**
 * Return true only for clear, actionable natural-language freelance work instructions.
 * Unrelated coding/chat/general knowledge questions return false.
 */
export function isFreelanceTaskIntent(message) {
    const text = String(message || "").trim();
    if (text.length < 8) return false;
    if (NON_TASK_QUESTION_RE.test(text) && !/\b(find|search|shortlist|draft|prepare)\b/i.test(text)) {
        return false;
    }
    return FREELANCE_ACTION_RE.test(text) && FREELANCE_DOMAIN_RE.test(text);
}

/**
 * Return true for explicit autonomous work requests (freelance tasks, multi-step research,
 * source-backed synthesis/comparison, or explicitly delegated multi-step tasks).
 * Ordinary conversational questions remain in normal Chat.
 */
export function isAutonomousTaskIntent(message) {
    const text = String(message || "").trim();
    if (text.length < 8) return false;

    if (isFreelanceTaskIntent(text)) {
        return true;
    }

    if (
        (MATH_CALCULATION_INTENT_RE.test(text) || PURE_MATH_EXPRESSION_RE.test(text))
        && !/\b(autonomous task|delegate this task|run an agent task|source links|official .* (?:docs|documentation|url|link))\b/i.test(text)
    ) {
        return false;
    }

    if (text.length < 15) {
        return false;
    }

    if (NON_TASK_QUESTION_RE.test(text) && !EXPLICIT_DELEGATION_PHRASE_RE.test(text)) {
        return false;
    }

    if (EXPLICIT_DELEGATION_PHRASE_RE.test(text)) {
        return true;
    }

    return AUTONOMOUS_RESEARCH_ACTION_RE.test(text) && AUTONOMOUS_DELIVERABLE_RE.test(text);
}

function isBareEvidenceStub(text) {
    return /^[a-z0-9_]+:\s*[a-z0-9_]+$/i.test(String(text || "").trim());
}

function extractVerifiedSourceUrls(task, checkpoint) {
    const urls = [];
    const pushUrl = (raw) => {
        const value = String(raw || "").trim();
        if ((value.startsWith("http://") || value.startsWith("https://")) && !urls.includes(value)) {
            urls.push(value);
        }
    };

    if (Array.isArray(checkpoint?.source_urls)) {
        checkpoint.source_urls.forEach(pushUrl);
    }
    if (urls.length === 0 && Array.isArray(task?.actions)) {
        task.actions.forEach((action) => {
            if (action?.ok === true || String(action?.execution_state || "").toLowerCase() === "succeeded") {
                pushUrl(action?.target);
            }
        });
    }
    return urls.slice(0, 25);
}

/**
 * Format a concise Chat message describing autonomous task progress or completion.
 */
export function formatAutonomousTaskUpdate(task, options = {}) {
    const isFreelance = Boolean(options?.isFreelance);
    const taskId = task?.task_id || task?.taskId || "";
    const status = String(task?.status || "unknown").toLowerCase();
    let checkpoint = {};
    try {
        if (typeof task?.checkpoint_json === "string" && task.checkpoint_json.trim()) {
            checkpoint = JSON.parse(task.checkpoint_json);
        }
    } catch {
        checkpoint = {};
    }

    const lines = [
        isFreelance ? "Autonomous Freelance Task Update" : "Autonomous Task Update",
        `Task ID: ${taskId}`,
        `Status: ${status}`
    ];
    if (task?.current_step_description) {
        lines.push(`Step: ${task.current_step_description}`);
    }

    const candidates = [
        checkpoint?.final_answer,
        checkpoint?.summary,
        checkpoint?.result,
        checkpoint?.notes,
        checkpoint?.error
    ];
    const detailText = candidates.find(
        (val) => typeof val === "string" && val.trim() && !isBareEvidenceStub(val)
    ) || "";

    const verificationText = String(checkpoint?.verification || "").trim();
    const sourceUrls = extractVerifiedSourceUrls(task, checkpoint);

    if (detailText) {
        lines.push("", detailText.trim());
    } else if (status === "completed") {
        lines.push(
            "",
            "Task completed, but no synthesized final answer was recorded by the worker."
        );
        if (verificationText) {
            lines.push(`Verification: ${verificationText}`);
        }
    }

    if (sourceUrls.length > 0) {
        lines.push("", "Sources:");
        sourceUrls.forEach((url) => lines.push(`- ${url}`));
    }

    if (status === "waiting_user") {
        const pendingApprovals = Array.isArray(task?.pending_approvals) ? task.pending_approvals : [];
        if (pendingApprovals.length > 0) {
            lines.push("", "Pending Approval Required:");
            pendingApprovals.forEach((ap) => {
                lines.push(
                    `- [${ap.risk_level || "HIGH"}] ${ap.action_type || "action"} -> ${ap.resource_or_destination || "destination"} (Expires: ${ap.expires_at || "soon"})`,
                    `  Preview: ${String(ap.action_preview || "").slice(0, 240)}`
                );
            });
            lines.push("Use the Approve or Reject controls in Agent Tasks to authorize or cancel.");
        } else {
            lines.push("", "Action needed: Please reply in chat (or complete any required sign-in/CAPTCHA manually) so AIForge can continue.");
        }
    }
    return lines.join("\n");
}

export function formatFreelanceTaskUpdate(task) {
    return formatAutonomousTaskUpdate(task, { isFreelance: true });
}

const TERMINAL_TASK_STATUSES = new Set([
    "completed",
    "failed",
    "cancelled",
    "waiting_user"
]);

/**
 * Create an autonomous AgentTask from Chat, post the initial real task ID/status,
 * restore sending state cleanly even on failure, and poll task progress until terminal.
 */
export async function runAutonomousTaskSubmission({
    goal,
    projectId = null,
    conversationId = null,
    linkConversation = false,
    isFreelance = isFreelanceTaskIntent(goal),
    startAgentTask,
    getAgentTaskById,
    onConversationId,
    onMessage,
    onSendingChange,
    isMounted = () => true,
    schedulePoll = (fn, delay) => window.setTimeout(fn, delay),
    pollIntervalMs = 4000,
    maxPolls = 120
}) {
    onSendingChange?.(true);
    try {
        const startResult = await startAgentTask(
            goal,
            projectId || null,
            conversationId ?? null,
            Boolean(linkConversation)
        );
        if (startResult?.ok === false) {
            throw new Error(
                startResult.message ||
                    (isFreelance
                        ? "Could not start autonomous freelance task."
                        : "Could not start autonomous task.")
            );
        }

        const createdTask = startResult?.active_task || startResult?.task || {};
        const createdTaskId = createdTask?.task_id || startResult?.task_id || "";
        const createdStatus = String(createdTask?.status || startResult?.status || "queued");
        const resolvedConversationId =
            startResult?.conversation_id ?? createdTask?.conversation_id ?? null;

        if (resolvedConversationId != null && isMounted()) {
            onConversationId?.(resolvedConversationId);
        }

        const introLine = isFreelance
            ? "Started an autonomous task for your freelance request."
            : "Started an autonomous task.";
        const safetyLine = isFreelance
            ? "AIForge will research and prepare candidate results safely (no auto-submissions, client messages, or payments). Progress will appear here."
            : "AIForge will execute and verify this task autonomously. Progress will appear here and in Agent Tasks.";

        if (isMounted()) {
            onMessage?.({
                role: "AI",
                content:
                    `${introLine}\n\n` +
                    `Task ID: ${createdTaskId || "pending"}\n` +
                    `Status: ${createdStatus}\n\n` +
                    safetyLine,
                sources: []
            });
        }

        if (createdTaskId && typeof getAgentTaskById === "function") {
            let lastSignature = `${createdStatus}:0::`;
            let deliveredTerminal = false;
            let polls = 0;
            let consecutiveErrors = 0;

            const pollTaskProgress = async () => {
                if (!isMounted() || deliveredTerminal) return;
                polls += 1;
                if (polls > maxPolls) return;

                try {
                    const detail = await getAgentTaskById(createdTaskId);
                    consecutiveErrors = 0;
                    if (!isMounted() || deliveredTerminal) return;

                    const taskObj = detail?.task;
                    if (taskObj) {
                        const st = String(taskObj.status || "").toLowerCase();
                        const sig = `${st}:${taskObj.current_step || 0}:${taskObj.current_step_description || ""}:${taskObj.checkpoint_json || ""}`;
                        if (sig !== lastSignature) {
                            lastSignature = sig;
                            if (TERMINAL_TASK_STATUSES.has(st)) {
                                deliveredTerminal = true;
                            }
                            onMessage?.({
                                role: "AI",
                                content: formatAutonomousTaskUpdate(taskObj, { isFreelance }),
                                sources: []
                            });
                        } else if (TERMINAL_TASK_STATUSES.has(st)) {
                            deliveredTerminal = true;
                        }
                        if (deliveredTerminal) {
                            return;
                        }
                    }
                } catch {
                    consecutiveErrors += 1;
                    if (consecutiveErrors >= 3) {
                        return;
                    }
                }

                if (isMounted() && !deliveredTerminal) {
                    schedulePoll(pollTaskProgress, pollIntervalMs);
                }
            };

            schedulePoll(pollTaskProgress, pollIntervalMs);
        }

        return {
            createdTaskId,
            createdStatus,
            conversationId: resolvedConversationId
        };
    } finally {
        onSendingChange?.(false);
    }
}
