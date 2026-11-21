# AIForge Freelance Workspace + External AI Handoff (Milestone 1)

This patch is designed to be extracted over the existing AIForge Studio project root. It contains only the changed/new source files listed below; it does not include application configuration, credentials, node_modules, virtual environments, databases, browser profiles or build output.

## Included changes

- Adds a protected `/freelance` workspace route and a workspace-selection tile.
- Reuses the existing AgentTask queue, owner checks, worker lease, execution plan, checkpoint and action history. No new task engine or database table is introduced.
- Adds structured `checkpoint.freelance_workflow` fields for a bounded shortlist (up to 10) with evidence, proposal drafts, selected opportunity, client requirements and acceptance criteria.
- Adds a saved-details view in the task panel so the user can inspect checkpoint notes and structured freelance results.
- Adds ChatGPT/Gemini handoff prompt generation from the saved task, including sensitive-field redaction and saved progress.
- Adds an authenticated `POST /api/v1/agent-tasks/{taskId}/external-ai-response` endpoint. It accepts a user-pasted response only when the same user's task is explicitly waiting for an external AI handoff; CAPTCHA handoffs are rejected by this endpoint. Accepted output is saved as untrusted candidate content and requeues the same task.
- Keeps external AI response content until the worker writes a non-empty checkpoint summary and explicitly marks the response consumed.
- Adds a worker handoff when Gemini Live reports a clear quota-exhaustion condition, rather than retrying that exhausted request indefinitely.
- Adds freelance research/proposal safety instructions. Listings and client content are treated as untrusted; no fabricated skills; no automatic application submission, client messaging, purchases or contract acceptance.

## External website behaviour and limitations

- ChatGPT and Gemini websites remain user-operated. AIForge prepares a copyable prompt and opens the official site. The user manually uses ChatGPT's native **Continue in a new chat** control when ChatGPT offers it, and manually pastes the resulting AI output back into AIForge.
- This patch does not automate reading/scraping provider conversations or click the native Continue control. It does not bypass account/model usage limits.
- The pasted provider response is capped at 30,000 characters and stored in the existing 64 KB task checkpoint. Split larger output into smaller pieces or ask the provider for a concise patch/diff.
- The autonomous worker still uses the configured Gemini Live API during normal task execution. If a clear Gemini quota-exhaustion error is reported, it parks the same task for a user-operated ChatGPT/Gemini website handoff. This patch does not make the whole worker API-free.
- This milestone adds freelance task research/proposal workflow state and website handoff. It does not yet implement automatic job-platform submissions, a payment/contract workflow, or direct programmatic application of a pasted full codebase. Existing Code Agent endpoints remain unchanged.

## Files in this patch

- `backend/backend/src/main/java/com/aiforge/backend/service/AgentTaskService.java`
- `backend/backend/src/main/java/com/aiforge/backend/controller/AgentTaskController.java`
- `backend/backend/src/test/java/com/aiforge/backend/service/AgentTaskServiceTest.java`
- `frontend/src/App.jsx`
- `frontend/src/components/AgentTasksPanel.jsx`
- `frontend/src/pages/WorkspaceSelect.jsx`
- `frontend/src/pages/FreelanceWorkspace.jsx` (new)
- `voice-bridge/voice_bridge_v2.py`
- `voice-bridge/autonomous_task_worker.py`

## Apply safely

1. Stop the backend and frontend before replacing files.
2. Back up the existing copies of every listed file.
3. Extract the ZIP into the existing `AIForge Studio` root, preserving the directory structure and allowing the new `FreelanceWorkspace.jsx` file to be added.
4. Rebuild/test using the project's configured Java 26 and the existing frontend Node environment.
5. Restart the backend, frontend and Voice Bridge/worker after tests pass.

No `application.properties`, `.env` or other credential-bearing configuration file is included in this patch.
