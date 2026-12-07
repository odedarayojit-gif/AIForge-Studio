# Phase 4 Technical Evaluation — OpenHands Software Agent SDK

- **Upstream Repository**: https://github.com/OpenHands/software-agent-sdk
- **Pinned Branch**: `main`
- **Pinned Commit SHA**: `7cfef13a0aaf967d192b1db5e01ace609863dcce` (`2026-11-26`)
- **Upstream Version**: `openhands-sdk 1.64.1`
- **License**: MIT License

## Inspected Subsystems

- `openhands-sdk/openhands/sdk/agent/` (`agent.py`, `parallel_executor.py`)
- `openhands-sdk/openhands/sdk/security/` (`defense_in_depth/pattern.py`, `confirmation_policy.py`, `analyzer.py`)
- `openhands-sdk/openhands/sdk/workspace/` (`local.py`, `remote/`)
- `openhands-tools/openhands/tools/` (`file_editor/`, `terminal/`, `browser_use/`, `apply_patch/`)

## Fit Evaluation Against Existing AIForge Architecture

1. **Runtime & Billing Fit (`NO_INSTALL_RECOMMENDED`)**:
   - `openhands-sdk` depends on `litellm>=1.108.3,<1.109`, `fastmcp>=4.2.0,<5`, `agent-client-protocol>=1.0.0`, `fakeredis`, `tree-sitter`, `lmnr`, and targets an autonomous LLM API agent loop (API key / LiteLLM billing).
   - AIForge explicitly keeps `voice_bridge_v2.py` (Gemini Live) and user-logged-in Chrome ChatGPT Web / desktop Antigravity UI delegation as primary, without introducing external LLM API billing.
2. **File-Edit & Workspace Safety**:
   - AIForge already provides atomic guarded file-edit transactions, SHA-256 verification, rollback snapshots, and IntelliJ/git diff validation.
   - Adopting `openhands-tools` `file_editor` would duplicate existing guarded edit pipelines and introduce heavy dependency conflicts (`protobuf`, `pydantic`, `websockets` version pins differ from `voice-bridge/.venv`).
3. **Reusable Architectural Patterns Worth Borrowing Without SDK Dependency**:
   - **Per-Resource Parallel Locking (`ParallelToolExecutor` + `ResourceLockManager`)**: reinforces AIForge's `ResourceOwnershipRegistry` + per-HWND exclusive driver lock design inside `CapabilityRouter`.
   - **Stable Detector IDs in Defense-in-Depth (`defense_in_depth/pattern.py`)**: clean taxonomy (`exec.*`, `inject.*`) that complements AIForge's existing `PromptInjectionDefense` in `reliability_engine.py` without pulling in LiteLLM or runtime bloat.

## Decision

Keep `OpenHands/software-agent-sdk` un-installed and **do not** replace AIForge file editing, agent orchestration, ChatGPT Web, or Antigravity UI delegation with OpenHands SDK.
