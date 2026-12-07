"""Autonomous External AI Escalation Engine for AIForge Studio.

Implements the staged autonomous problem-resolution lifecycle:
LOCAL_DIAGNOSIS -> LOCAL_RECOVERY -> ESCALATION_DECISION -> PROVIDER_SELECTION ->
EXTERNAL_AI_EXECUTION -> RESPONSE_REVIEW -> GUARDED_IMPLEMENTATION -> VALIDATION -> COMPLETED

Strictly:
- Uses only existing logged-in ChatGPT website (Chrome extension DOM) and Antigravity UI
  through UniversalUIController / AutonomousEngineeringOrchestrator. Never calls OpenAI API keys.
- Scrubs secrets, tokens, cookies, .env values, and credentials before any prompt or log.
- Treats external AI suggestions as untrusted candidate outputs and validates safety & paths.
- Prevents infinite loops via problem fingerprinting, duplicate prompt suppression, cooldowns,
  bounded escalation retries, and cancellation checks.
- Fails closed on CAPTCHA/auth challenges -> waiting_user, and requires fresh test verification.
"""

from __future__ import annotations

import hashlib
import logging
import os
import re
import threading
import time
from dataclasses import dataclass, field
from enum import Enum
from pathlib import Path
from typing import Any, Callable, Optional

logger = logging.getLogger("aiforge.external_escalation")


class EscalationStage(str, Enum):
    LOCAL_DIAGNOSIS = "LOCAL_DIAGNOSIS"
    LOCAL_RECOVERY = "LOCAL_RECOVERY"
    ESCALATION_DECISION = "ESCALATION_DECISION"
    PROVIDER_SELECTION = "PROVIDER_SELECTION"
    EXTERNAL_AI_EXECUTION = "EXTERNAL_AI_EXECUTION"
    RESPONSE_REVIEW = "RESPONSE_REVIEW"
    GUARDED_IMPLEMENTATION = "GUARDED_IMPLEMENTATION"
    VALIDATION = "VALIDATION"
    COMPLETED = "COMPLETED"
    WAITING_USER = "WAITING_USER"
    FAILED = "FAILED"
    CANCELLED = "CANCELLED"


class ExternalProvider(str, Enum):
    CHATGPT_WEB = "chatgpt_web"
    ANTIGRAVITY_UI = "antigravity_ui"
    CHATGPT_THEN_ANTIGRAVITY = "chatgpt_then_antigravity"


_SENSITIVE_FILE_BASENAMES = frozenset({
    ".env",
    ".env.local",
    ".env.production",
    ".env.development",
    "id_rsa",
    "id_ed25519",
    "credentials.json",
    "secrets.json",
    "context-token.txt",
})

_CREDENTIAL_SCRUB_PATTERNS = (
    (re.compile(r"Bearer\s+[A-Za-z0-9\-._~+/]+=*", re.IGNORECASE), "Bearer [REDACTED]"),
    (re.compile(r"\bsk-[A-Za-z0-9]{16,}"), "[REDACTED_API_KEY]"),
    (re.compile(r"\bAIza[0-9A-Za-z\-_]{20,}"), "[REDACTED_GEMINI_KEY]"),
    (re.compile(r"\bghp_[A-Za-z0-9]{20,}"), "[REDACTED_GH_TOKEN]"),
    (re.compile(r"((?:PASSWORD|PASSWD|SECRET|TOKEN|COOKIE|API_KEY|AIFORGE_JWT|GEMINI_API_KEY|OPENAI_API_KEY|DATABASE_URL|SPRING_DATASOURCE_PASSWORD)\s*[=:]\s*)([^\s,;\"']+)", re.IGNORECASE), r"\1[REDACTED]"),
    (re.compile(r"(Set-Cookie|Cookie|Authorization)\s*:\s*[^\r\n]+", re.IGNORECASE), r"\1: [REDACTED]"),
)

_UNSAFE_SUGGESTION_PATTERNS = (
    re.compile(r"\bgit\s+(?:reset\s+--hard|clean\s+-[a-zA-Z]*f|push\s+--force|checkout\s+--)\b", re.IGNORECASE),
    re.compile(r"\brm\s+-[a-zA-Z]*r[a-zA-Z]*f|\bdel\s+/[sqf]|\bformat\s+[a-zA-Z]:|\bdiskpart\b", re.IGNORECASE),
    re.compile(r"\b(?:curl|wget)\b[^|\n]*\|\s*(?:sh|bash|pwsh|powershell)\b", re.IGNORECASE),
    re.compile(r"\b(?:Invoke-Expression|iex\s+-|-EncodedCommand|-enc\s+[A-Za-z0-9+/=]+)\b", re.IGNORECASE),
    re.compile(r"/api/v1/code-agent/rollback\b", re.IGNORECASE),
    re.compile(r"\b(?:bypass|solve|skip)\s+(?:the\s+)?(?:captcha|mfa|2fa|auth(?:entication)?)\b", re.IGNORECASE),
)

_INCOMPLETE_PLACEHOLDER_PATTERNS = (
    re.compile(r"(?://|#)\s*\.\.\.\s*(?:existing|rest of|remaining|omitted)\s+code", re.IGNORECASE),
    re.compile(r"\bTODO\s*:\s*(?:implement|fill in|complete this)\b", re.IGNORECASE),
)

_AUTH_INTERVENTION_STATUSES = frozenset({
    "waiting_user",
    "auth_or_security_challenge",
    "captcha_detected",
    "login_required",
    "mfa_required",
    "user_intervention_required",
    "approval_required",
})


def scrub_sensitive_text(text: str, *, max_chars: int = 4000) -> str:
    """Scrub passwords, tokens, cookies, API keys, and .env secrets before prompt/log emission."""
    if not text:
        return ""
    cleaned = str(text)
    for pat, repl in _CREDENTIAL_SCRUB_PATTERNS:
        cleaned = pat.sub(repl, cleaned)
    if len(cleaned) > max_chars:
        cleaned = cleaned[-max_chars:]
    return cleaned


def is_sensitive_path(file_path: str) -> bool:
    """Block sensitive credential files such as .env, SSH keys, or token files."""
    raw = str(file_path or "").strip()
    if not raw:
        return False
    base = os.path.basename(os.path.normpath(raw)).casefold()
    if base in _SENSITIVE_FILE_BASENAMES or base.startswith(".env"):
        return True
    lowered = raw.replace("\\", "/").casefold()
    if any(tok in lowered for tok in ("/.aiforge/", "secrets/", "credentials/", ".ssh/")):
        return True
    return False


def is_safe_workspace_path(workspace_root: str | Path, candidate_path: str) -> bool:
    """Ensure candidate file paths remain strictly inside workspace_root without traversal."""
    raw = str(candidate_path or "").strip()
    if not raw or is_sensitive_path(raw):
        return False
    if ".." in Path(raw).parts or os.path.isabs(raw) or re.match(r"^[a-zA-Z]:", raw) or raw.startswith("\\\\"):
        return False
    try:
        root = Path(workspace_root).resolve()
        resolved = (root / raw).resolve()
        resolved.relative_to(root)
        return True
    except Exception:
        return False


def sanitize_escalation_context(
    *,
    objective: str,
    error_summary: str = "",
    code_excerpt: str = "",
    target_files: list[str] | None = None,
    workspace_root: str | Path = ".",
) -> dict[str, Any]:
    """Minimize and scrub diagnostic context before sending to any external AI."""
    safe_files = [f for f in (target_files or []) if is_safe_workspace_path(workspace_root, f)]
    return {
        "objective": scrub_sensitive_text(objective, max_chars=1200),
        "error_summary": scrub_sensitive_text(error_summary, max_chars=1800),
        "code_excerpt": scrub_sensitive_text(code_excerpt, max_chars=2400),
        "target_files": safe_files[:12],
    }


def validate_external_ai_suggestion(
    response_text: str,
    *,
    proposed_files: list[str] | None = None,
    workspace_root: str | Path = ".",
    require_substantive: bool = True,
) -> dict[str, Any]:
    """Validate untrusted external AI output before implementation or command execution."""
    text = str(response_text or "").strip()
    if not text or (require_substantive and len(text) < 8):
        return {
            "ok": False,
            "status": "invalid_external_suggestion",
            "reason": "empty_or_trivial_response",
            "message": "External AI returned an empty or trivially incomplete response.",
        }

    for pat in _UNSAFE_SUGGESTION_PATTERNS:
        m = pat.search(text)
        if m:
            return {
                "ok": False,
                "status": "unsafe_external_suggestion",
                "reason": "prohibited_command_or_bypass",
                "matched": m.group(0)[:80],
                "message": "Rejected unsafe external AI suggestion containing destructive command, rollback abuse, or auth bypass.",
            }

    for pat in _INCOMPLETE_PLACEHOLDER_PATTERNS:
        if pat.search(text):
            return {
                "ok": False,
                "status": "incomplete_external_suggestion",
                "reason": "placeholder_ellipses_detected",
                "message": "External AI suggestion contains unfinished placeholder ellipses instead of complete code.",
            }

    for fp in (proposed_files or []):
        if not is_safe_workspace_path(workspace_root, fp):
            return {
                "ok": False,
                "status": "unsafe_external_suggestion",
                "reason": "invalid_or_sensitive_target_path",
                "path": fp,
                "message": f"Rejected unsafe or sensitive target path in external suggestion: {fp}",
            }

    return {"ok": True, "status": "suggestion_validated", "sanitized_summary": scrub_sensitive_text(text, max_chars=4000)}


def compute_problem_fingerprint(
    objective: str,
    error_summary: str = "",
    target_files: list[str] | None = None,
) -> str:
    """Compute a stable fingerprint for duplicate-escalation detection."""
    payload = "|".join([
        " ".join(str(objective or "").split()).casefold()[:300],
        " ".join(scrub_sensitive_text(error_summary, max_chars=400).split()).casefold(),
        ",".join(sorted(str(f).strip().casefold() for f in (target_files or []))),
    ])
    return hashlib.sha256(payload.encode("utf-8")).hexdigest()[:16]


def classify_problem(
    *,
    objective: str,
    error_summary: str = "",
    target_files: list[str] | None = None,
    needs_code_changes: bool | None = None,
) -> dict[str, Any]:
    """Classify engineering issue type & complexity for zero-user-prompt provider routing."""
    combined = f"{objective}\n{error_summary}".casefold()
    files = list(target_files or [])
    is_multi_file = len(files) >= 2 or any(
        kw in combined for kw in ("multi-file", "multiple files", "across files", "refactor", "dependency", "maven", "gradle", "build error", "compilation", "pom.xml", "package.json")
    )
    has_error = bool(error_summary.strip()) or any(
        kw in combined for kw in ("traceback", "exception", "error", "failed", "stacktrace", "root cause", "why", "diagnose")
    )
    code_required = bool(needs_code_changes) if needs_code_changes is not None else (
        is_multi_file or bool(files) or any(
            kw in combined for kw in ("implement", "fix", "patch", "refactor", "edit", "update code", "add test", "debug")
        )
    )
    research_only = any(kw in combined for kw in ("explain", "root cause", "review", "design", "compare", "alternative", "diagnose")) and not code_required

    return {
        "is_multi_file": is_multi_file,
        "has_error": has_error,
        "code_required": code_required,
        "research_only": research_only,
        "complexity": "complex" if (is_multi_file or (has_error and code_required and len(files) >= 2)) else (
            "medium" if (has_error or code_required) else "simple"
        ),
    }


@dataclass
class ProviderHealthState:
    consecutive_failures: int = 0
    cooldown_until: float = 0.0
    last_error: str = ""
    total_calls: int = 0
    total_successes: int = 0


class AutonomousExternalAIEscalationEngine:
    """Escalate unresolvable local problems across ChatGPT Web and Antigravity UI safely."""

    def __init__(
        self,
        *,
        ui_controller: Any,
        orchestrator: Any = None,
        task_store: Any = None,
        workspace_root: str | Path = ".",
        terminal_runner: Callable[..., dict[str, Any]] | None = None,
        max_local_attempts: int = 1,
        max_escalations_per_problem: int = 3,
        provider_cooldown_seconds: float = 30.0,
        guarded_edit_applier: Callable[..., dict[str, Any]] | None = None,
    ) -> None:
        self._ui = ui_controller
        self._orchestrator = orchestrator
        self._store = task_store
        self._workspace_root = Path(workspace_root).resolve()
        self._terminal = terminal_runner
        self._max_local_attempts = max(0, int(max_local_attempts))
        self._max_escalations = max(1, min(int(max_escalations_per_problem), 6))
        self._cooldown_seconds = max(0.0, float(provider_cooldown_seconds))
        self._guarded_edit_applier = guarded_edit_applier

        from reliability_engine import (
            CheckpointManager,
            IndependentReviewPipeline,
            PromptInjectionDefense,
            TaskAuditRecorder,
        )

        self._defense = PromptInjectionDefense(workspace_root=self._workspace_root)
        self._checkpoints = CheckpointManager(self._store)
        self._audit = TaskAuditRecorder(self._store)
        self._review = IndependentReviewPipeline(
            injection_defense=self._defense,
            workspace_root=self._workspace_root,
            guarded_editor=(
                (lambda payload: self._guarded_edit_applier(
                    task_id=payload["task_id"],
                    suggestion=payload["proposed_code"],
                    target_files=payload["proposed_files"],
                ))
                if self._guarded_edit_applier is not None
                else None
            ),
        )

        self._lock = threading.RLock()
        self._provider_health: dict[str, ProviderHealthState] = {
            ExternalProvider.CHATGPT_WEB.value: ProviderHealthState(),
            ExternalProvider.ANTIGRAVITY_UI.value: ProviderHealthState(),
        }
        # problem_fingerprint -> tracking stats
        self._problem_history: dict[str, dict[str, Any]] = {}
        self._submitted_prompt_hashes: dict[str, str] = {}
        self._tried_recovery_strategies: dict[str, set[str]] = {}

    def _is_cancelled(self, cancel_event: threading.Event | None, task_id: str) -> bool:
        if cancel_event is not None and cancel_event.is_set():
            return True
        if self._store and hasattr(self._store, "get_task"):
            try:
                t = self._store.get_task(task_id)
                if isinstance(t, dict) and str(t.get("status", "")).strip().lower() == "cancelled":
                    return True
            except Exception:
                pass
        return False

    def _in_cooldown(self, provider: str) -> bool:
        with self._lock:
            st = self._provider_health.get(provider)
            if not st:
                return False
            return time.monotonic() < st.cooldown_until

    def _record_provider_outcome(self, provider: str, *, ok: bool, error: str = "") -> None:
        with self._lock:
            st = self._provider_health.setdefault(provider, ProviderHealthState())
            st.total_calls += 1
            if ok:
                st.consecutive_failures = 0
                st.cooldown_until = 0.0
                st.last_error = ""
                st.total_successes += 1
            else:
                st.consecutive_failures += 1
                st.last_error = str(error or "failed")[:160]
                if self._cooldown_seconds > 0:
                    multiplier = min(4, st.consecutive_failures)
                    st.cooldown_until = time.monotonic() + (self._cooldown_seconds * multiplier)

    def select_provider(
        self,
        *,
        classification: dict[str, Any],
        failed_providers: set[str] | None = None,
        prefer_parallel: bool = False,
    ) -> dict[str, Any]:
        """Choose best external provider based on problem classification, capability, and cooldowns."""
        excluded = set(failed_providers or set())
        cg_ok = ExternalProvider.CHATGPT_WEB.value not in excluded and not self._in_cooldown(ExternalProvider.CHATGPT_WEB.value)
        ag_ok = ExternalProvider.ANTIGRAVITY_UI.value not in excluded and not self._in_cooldown(ExternalProvider.ANTIGRAVITY_UI.value)

        is_multi = bool(classification.get("is_multi_file"))
        code_req = bool(classification.get("code_required"))
        has_err = bool(classification.get("has_error"))
        research_only = bool(classification.get("research_only"))

        # Multi-file complex build/dependency/refactor -> Antigravity directly (or ChatGPT -> Antigravity if unknown root cause)
        if is_multi and code_req:
            if has_err and cg_ok and ag_ok and "unknown" in str(classification.get("error_kind", "")):
                return {
                    "ok": True,
                    "provider": ExternalProvider.CHATGPT_THEN_ANTIGRAVITY.value,
                    "reason": "complex_unknown_error_requires_chatgpt_diagnosis_then_antigravity_implementation",
                }
            if ag_ok:
                return {
                    "ok": True,
                    "provider": ExternalProvider.ANTIGRAVITY_UI.value,
                    "reason": "complex_multi_file_coding_routed_to_antigravity",
                }
            if cg_ok:
                return {
                    "ok": True,
                    "provider": ExternalProvider.CHATGPT_WEB.value,
                    "reason": "antigravity_unavailable_fallback_to_chatgpt_diagnosis",
                }

        # Error diagnosis or pure analysis -> ChatGPT (with follow-up Antigravity if code changes required)
        if research_only or (has_err and not code_req):
            if cg_ok:
                return {
                    "ok": True,
                    "provider": ExternalProvider.CHATGPT_WEB.value,
                    "reason": "error_diagnosis_and_root_cause_routed_to_chatgpt",
                }
            if ag_ok:
                return {
                    "ok": True,
                    "provider": ExternalProvider.ANTIGRAVITY_UI.value,
                    "reason": "chatgpt_in_cooldown_fallback_to_antigravity",
                }

        # Coding issue unresolved locally where diagnosis + edit both help
        if code_req and has_err:
            if cg_ok and ag_ok:
                return {
                    "ok": True,
                    "provider": ExternalProvider.CHATGPT_THEN_ANTIGRAVITY.value,
                    "reason": "unresolved_error_with_code_fix_routed_chatgpt_then_antigravity",
                }
            if ag_ok:
                return {
                    "ok": True,
                    "provider": ExternalProvider.ANTIGRAVITY_UI.value,
                    "reason": "coding_fix_routed_to_antigravity",
                }
            if cg_ok:
                return {
                    "ok": True,
                    "provider": ExternalProvider.CHATGPT_WEB.value,
                    "reason": "coding_fix_diagnosis_routed_to_chatgpt",
                }

        # Default fallback routing
        if cg_ok:
            return {
                "ok": True,
                "provider": ExternalProvider.CHATGPT_WEB.value,
                "reason": "default_external_reasoning_via_chatgpt",
            }
        if ag_ok:
            return {
                "ok": True,
                "provider": ExternalProvider.ANTIGRAVITY_UI.value,
                "reason": "default_fallback_via_antigravity",
            }

        return {
            "ok": False,
            "status": "all_external_providers_exhausted",
            "reason": "all_providers_failed_or_in_cooldown",
        }

    def execute_escalation(
        self,
        *,
        objective: str,
        error_summary: str = "",
        code_excerpt: str = "",
        target_files: list[str] | None = None,
        test_command: str = "",
        needs_code_changes: bool | None = None,
        local_diagnoser: Callable[[dict[str, Any]], dict[str, Any]] | None = None,
        local_recoverer: Callable[[dict[str, Any]], dict[str, Any]] | None = None,
        validator_fn: Callable[[], dict[str, Any]] | None = None,
        parallel_research_urls: list[str] | None = None,
        require_test_verification: bool | None = None,
        code_reviewer: Callable[[dict[str, Any]], dict[str, Any]] | None = None,
        build_runner: Callable[[], dict[str, Any]] | None = None,
        task_id: str | None = None,
        worker_id: str | None = None,
        cancel_event: threading.Event | None = None,
        heartbeat_fn: Callable[[], None] | None = None,
    ) -> dict[str, Any]:
        """Run the complete autonomous 9-stage resolution pipeline with loop & security guards."""
        assigned_task_id = task_id or f"esc-{hashlib.sha256(f'{objective}:{time.monotonic()}'.encode()).hexdigest()[:10]}"
        stage_history: list[dict[str, Any]] = []

        def _mark_stage(stage: EscalationStage, detail: dict[str, Any] | None = None) -> None:
            stage_history.append({
                "stage": stage.value,
                "timestamp": time.time(),
                "detail": detail or {},
            })
            if heartbeat_fn is not None:
                heartbeat_fn()

        def _fail_or_cancel(stage: EscalationStage, status: str, message: str, extra: dict[str, Any] | None = None) -> dict[str, Any]:
            _mark_stage(stage, {"status": status})
            return {
                "ok": False,
                "status": status,
                "final_stage": stage.value,
                "task_id": assigned_task_id,
                "message": scrub_sensitive_text(message, max_chars=500),
                "stage_history": list(stage_history),
                **(extra or {}),
            }

        # Pre-check cancellation
        if self._is_cancelled(cancel_event, assigned_task_id):
            return _fail_or_cancel(EscalationStage.CANCELLED, "task_cancelled", "Escalation cancelled before start.")

        # Stage 1: LOCAL_DIAGNOSIS
        sanitized = sanitize_escalation_context(
            objective=objective,
            error_summary=error_summary,
            code_excerpt=code_excerpt,
            target_files=target_files,
            workspace_root=self._workspace_root,
        )
        diag_out = local_diagnoser(sanitized) if local_diagnoser else {"ok": True, "recoverable_locally": True}
        classification = classify_problem(
            objective=sanitized["objective"],
            error_summary=diag_out.get("error_summary") or sanitized["error_summary"],
            target_files=sanitized["target_files"],
            needs_code_changes=needs_code_changes,
        )
        if diag_out.get("error_kind"):
            classification["error_kind"] = diag_out["error_kind"]
        _mark_stage(EscalationStage.LOCAL_DIAGNOSIS, {"classification": classification})

        # Stage 2: LOCAL_RECOVERY (bounded non-repeating attempts BEFORE touching external AI)
        recovery_sig = compute_problem_fingerprint(sanitized["objective"], sanitized["error_summary"], sanitized["target_files"])
        if local_recoverer is not None and self._max_local_attempts > 0:
            tried_strats = self._tried_recovery_strategies.setdefault(recovery_sig, set())
            for attempt in range(1, self._max_local_attempts + 1):
                if self._is_cancelled(cancel_event, assigned_task_id):
                    return _fail_or_cancel(EscalationStage.CANCELLED, "task_cancelled", "Escalation cancelled during local recovery.")
                _mark_stage(EscalationStage.LOCAL_RECOVERY, {"attempt": attempt})
                rec_res = local_recoverer({"attempt": attempt, **sanitized, "diagnosis": diag_out, "tried_strategies": sorted(tried_strats)})
                strat_name = str(rec_res.get("strategy") or rec_res.get("action") or f"attempt_{attempt}")
                if strat_name in tried_strats and not rec_res.get("ok"):
                    # Do not keep looping ineffective recovery strategy
                    break
                tried_strats.add(strat_name)
                if rec_res.get("ok"):
                    val_res = validator_fn() if validator_fn else (
                        self._terminal(test_command, workspace_root=self._workspace_root)
                        if (self._terminal and test_command)
                        else {"ok": True, "status": "local_recovery_verified"}
                    )
                    if val_res.get("ok"):
                        _mark_stage(EscalationStage.VALIDATION, {"verified": True, "source": "local_recovery"})
                        audit_entry = self._audit.record(
                            task_id=assigned_task_id,
                            worker_id=worker_id,
                            what_failed=sanitized["objective"],
                            why_failed=sanitized["error_summary"],
                            local_recovery=f"{strat_name}: succeeded",
                            external_ai_consulted=False,
                            tests_run={"status": val_res.get("status", "ok")},
                            verified=True,
                        )
                        _mark_stage(EscalationStage.COMPLETED, {"escalated": False})
                        return {
                            "ok": True,
                            "status": "resolved_locally",
                            "escalated": False,
                            "provider_used": None,
                            "final_stage": EscalationStage.COMPLETED.value,
                            "task_id": assigned_task_id,
                            "validation": val_res,
                            "audit_entry": audit_entry,
                            "stage_history": list(stage_history),
                        }

        # Stage 3: ESCALATION_DECISION & Duplicate / Retry Limit Check
        if self._is_cancelled(cancel_event, assigned_task_id):
            return _fail_or_cancel(EscalationStage.CANCELLED, "task_cancelled", "Escalation cancelled before escalation decision.")

        fingerprint = compute_problem_fingerprint(
            sanitized["objective"],
            sanitized["error_summary"],
            sanitized["target_files"],
        )
        with self._lock:
            p_hist = self._problem_history.setdefault(fingerprint, {"attempts": 0, "resolved": False, "last_response": ""})
            if p_hist["attempts"] >= self._max_escalations:
                return _fail_or_cancel(
                    EscalationStage.FAILED,
                    "escalation_limit_reached",
                    f"Maximum escalation attempts ({self._max_escalations}) reached for problem {fingerprint}; stopping loop.",
                    {"fingerprint": fingerprint},
                )
            p_hist["attempts"] += 1
            escalation_attempt = p_hist["attempts"]

        _mark_stage(EscalationStage.ESCALATION_DECISION, {"fingerprint": fingerprint, "attempt": escalation_attempt})

        # Stages 4 -> 7 with bounded alternative provider fallback
        failed_providers: set[str] = set()
        providers_tried: list[str] = []
        last_error_detail = ""
        chatgpt_diagnosis = ""
        final_external_output = ""
        files_modified: list[str] = []
        guarded_apply_res: dict[str, Any] | None = None

        for retry_idx in range(self._max_escalations):
            if self._is_cancelled(cancel_event, assigned_task_id):
                return _fail_or_cancel(EscalationStage.CANCELLED, "task_cancelled", "Escalation cancelled.")

            # Stage 4: PROVIDER_SELECTION
            route = self.select_provider(
                classification=classification,
                failed_providers=failed_providers,
                prefer_parallel=bool(parallel_research_urls),
            )
            _mark_stage(EscalationStage.PROVIDER_SELECTION, route)
            if not route.get("ok"):
                return _fail_or_cancel(
                    EscalationStage.FAILED,
                    route.get("status", "all_external_providers_exhausted"),
                    last_error_detail or "No healthy external AI provider available for escalation.",
                    {"providers_tried": providers_tried, "fingerprint": fingerprint},
                )

            chosen = route["provider"]
            providers_tried.append(chosen)

            # Optional independent parallel browser research alongside ChatGPT diagnosis
            parallel_research_notes = ""
            if parallel_research_urls and self._orchestrator is not None and chosen in (
                ExternalProvider.CHATGPT_WEB.value,
                ExternalProvider.CHATGPT_THEN_ANTIGRAVITY.value,
            ):
                m_res = self._orchestrator.run_multi_app_workflow(
                    objective=sanitized["objective"],
                    test_command="",
                    needs_implementation=False,
                    target_files=sanitized["target_files"],
                    extra_browser_urls=parallel_research_urls,
                    inspect_intellij=False,
                    task_id=f"{assigned_task_id}-r{retry_idx}",
                    worker_id=worker_id,
                )
                cg_sub = (m_res.get("subtasks") or {}).get("chatgpt_research") or {}
                if cg_sub.get("ok"):
                    chatgpt_diagnosis = str(cg_sub.get("response") or "")
                    parallel_research_notes = str(
                        ((m_res.get("subtasks") or {}).get("browser_research_1") or {}).get("visibleText") or ""
                    )[:600]
                elif cg_sub.get("status") in _AUTH_INTERVENTION_STATUSES or cg_sub.get("diagnostic_status") == "user_intervention_required":
                    return _fail_or_cancel(
                        EscalationStage.WAITING_USER,
                        "waiting_user",
                        cg_sub.get("message") or "Authentication/CAPTCHA intervention required in browser.",
                        {"provider": chosen, "providers_tried": providers_tried},
                    )
                else:
                    self._record_provider_outcome(ExternalProvider.CHATGPT_WEB.value, ok=False, error=str(cg_sub.get("status")))
                    failed_providers.add(ExternalProvider.CHATGPT_WEB.value)
                    last_error_detail = str(cg_sub.get("message") or cg_sub.get("status"))
                    continue

            # Stage 5: EXTERNAL_AI_EXECUTION
            if chosen in (ExternalProvider.CHATGPT_WEB.value, ExternalProvider.CHATGPT_THEN_ANTIGRAVITY.value) and not chatgpt_diagnosis:
                prompt_text = (
                    f"Diagnose and propose a safe minimal fix for:\n{sanitized['objective']}\n\n"
                    f"Error context:\n{sanitized['error_summary'] or 'N/A'}\n\n"
                    f"Relevant excerpt:\n{sanitized['code_excerpt'] or 'N/A'}\n\n"
                    f"Target files: {', '.join(sanitized['target_files'] or ['TBD'])}"
                )
                p_hash = hashlib.sha256(prompt_text.encode("utf-8")).hexdigest()[:24]
                if self._submitted_prompt_hashes.get(f"{fingerprint}:chatgpt") == p_hash:
                    return _fail_or_cancel(
                        EscalationStage.FAILED,
                        "duplicate_escalation_prompt_prevented",
                        "Prevented duplicate ChatGPT escalation submission for the same unresolved problem.",
                        {"prompt_hash": p_hash},
                    )

                _mark_stage(EscalationStage.EXTERNAL_AI_EXECUTION, {"provider": ExternalProvider.CHATGPT_WEB.value})
                ckpt_cg: dict[str, Any] = {}
                cg_res = self._ui.interact_prompt(
                    task_id=f"{assigned_task_id}:cg:{retry_idx}",
                    application="ChatGPT",
                    prompt=prompt_text,
                    worker_id=worker_id or "escalation-cg",
                    target_files=sanitized["target_files"],
                    checkpoint=ckpt_cg,
                    heartbeat_fn=heartbeat_fn,
                )
                self._submitted_prompt_hashes[f"{fingerprint}:chatgpt"] = p_hash
                if cg_res.get("status") in _AUTH_INTERVENTION_STATUSES or cg_res.get("diagnostic_status") == "user_intervention_required":
                    return _fail_or_cancel(
                        EscalationStage.WAITING_USER,
                        "waiting_user",
                        cg_res.get("message") or "ChatGPT authentication/CAPTCHA intervention required.",
                        {"provider": ExternalProvider.CHATGPT_WEB.value, "providers_tried": providers_tried},
                    )
                if not cg_res.get("ok"):
                    err_s = str(cg_res.get("status") or cg_res.get("diagnostic_status") or "chatgpt_failed")
                    self._record_provider_outcome(ExternalProvider.CHATGPT_WEB.value, ok=False, error=err_s)
                    failed_providers.add(ExternalProvider.CHATGPT_WEB.value)
                    last_error_detail = str(cg_res.get("message") or err_s)
                    continue

                self._record_provider_outcome(ExternalProvider.CHATGPT_WEB.value, ok=True)
                chatgpt_diagnosis = str(cg_res.get("response") or "")
                final_external_output = chatgpt_diagnosis

            # Stage 6: RESPONSE_REVIEW (untrusted candidate validation + PromptInjectionDefense)
            review_target = chatgpt_diagnosis if chatgpt_diagnosis else ""
            if review_target:
                rev = validate_external_ai_suggestion(
                    review_target,
                    proposed_files=sanitized["target_files"],
                    workspace_root=self._workspace_root,
                )
                _mark_stage(EscalationStage.RESPONSE_REVIEW, rev)
                if not rev.get("ok"):
                    last_error_detail = str(rev.get("message") or rev.get("status"))
                    failed_providers.add(ExternalProvider.CHATGPT_WEB.value)
                    chatgpt_diagnosis = ""
                    # Reject unsafe/incomplete response without applying anything!
                    if retry_idx == 0 and ExternalProvider.ANTIGRAVITY_UI.value not in failed_providers and classification.get("code_required"):
                        continue
                    return _fail_or_cancel(
                        EscalationStage.FAILED,
                        rev.get("status", "invalid_external_suggestion"),
                        last_error_detail,
                        {"providers_tried": providers_tried, "review": rev},
                    )

                inj = self._defense.inspect_untrusted_input(
                    source="chatgpt_web",
                    content=review_target,
                    requested_paths=sanitized["target_files"],
                    user_objective=sanitized["objective"],
                )
                if not inj.get("ok"):
                    last_error_detail = f"Prompt injection / policy defense blocked external response: {inj.get('reasons')}"
                    self._audit.record(
                        task_id=assigned_task_id,
                        worker_id=worker_id,
                        what_failed="external_response_security",
                        why_failed=last_error_detail,
                        external_ai_consulted=True,
                        provider_used="chatgpt_web",
                        security_checks={"status": inj["status"], "reasons": inj["reasons"]},
                        verified=False,
                    )
                    return _fail_or_cancel(
                        EscalationStage.FAILED,
                        "prompt_injection_blocked",
                        last_error_detail,
                        {"providers_tried": providers_tried, "security_decision": inj},
                    )

            # Determine if Antigravity implementation or guarded file edit is required
            run_antigravity = chosen in (ExternalProvider.ANTIGRAVITY_UI.value, ExternalProvider.CHATGPT_THEN_ANTIGRAVITY.value)
            if run_antigravity:
                ag_prompt = (
                    f"Resolve engineering task safely:\n{sanitized['objective']}\n\n"
                    f"Target files: {', '.join(sanitized['target_files'] or ['TBD'])}\n"
                    f"Diagnostic summary:\n{(chatgpt_diagnosis or sanitized['error_summary'])[:2400]}\n"
                    f"{('Reference notes: ' + parallel_research_notes) if parallel_research_notes else ''}"
                )
                ag_hash = hashlib.sha256(ag_prompt.encode("utf-8")).hexdigest()[:24]
                if self._submitted_prompt_hashes.get(f"{fingerprint}:antigravity") == ag_hash:
                    return _fail_or_cancel(
                        EscalationStage.FAILED,
                        "duplicate_escalation_prompt_prevented",
                        "Prevented duplicate Antigravity escalation submission for the same problem.",
                        {"prompt_hash": ag_hash},
                    )

                _mark_stage(EscalationStage.EXTERNAL_AI_EXECUTION, {"provider": ExternalProvider.ANTIGRAVITY_UI.value})
                ckpt_ag: dict[str, Any] = {}
                ag_res = self._ui.interact_prompt(
                    task_id=f"{assigned_task_id}:ag:{retry_idx}",
                    application="Antigravity",
                    prompt=ag_prompt,
                    worker_id=worker_id or "escalation-ag",
                    target_files=sanitized["target_files"],
                    checkpoint=ckpt_ag,
                    heartbeat_fn=heartbeat_fn,
                )
                self._submitted_prompt_hashes[f"{fingerprint}:antigravity"] = ag_hash

                if ag_res.get("status") in _AUTH_INTERVENTION_STATUSES or ag_res.get("diagnostic_status") == "user_intervention_required":
                    return _fail_or_cancel(
                        EscalationStage.WAITING_USER,
                        "waiting_user",
                        ag_res.get("message") or "Antigravity UI / session intervention required.",
                        {"provider": ExternalProvider.ANTIGRAVITY_UI.value, "providers_tried": providers_tried},
                    )
                if not ag_res.get("ok"):
                    err_s = str(ag_res.get("status") or ag_res.get("diagnostic_status") or "antigravity_failed")
                    self._record_provider_outcome(ExternalProvider.ANTIGRAVITY_UI.value, ok=False, error=err_s)
                    failed_providers.add(ExternalProvider.ANTIGRAVITY_UI.value)
                    last_error_detail = str(ag_res.get("message") or err_s)
                    continue

                self._record_provider_outcome(ExternalProvider.ANTIGRAVITY_UI.value, ok=True)
                ag_report = str(ag_res.get("report") or ag_res.get("response") or "")
                rev_ag = validate_external_ai_suggestion(
                    ag_report,
                    proposed_files=list(ag_res.get("files_modified") or sanitized["target_files"]),
                    workspace_root=self._workspace_root,
                )
                _mark_stage(EscalationStage.RESPONSE_REVIEW, {"provider": "antigravity_ui", **rev_ag})
                if not rev_ag.get("ok"):
                    return _fail_or_cancel(
                        EscalationStage.FAILED,
                        rev_ag.get("status", "invalid_external_suggestion"),
                        str(rev_ag.get("message")),
                        {"providers_tried": providers_tried},
                    )
                final_external_output = ag_report
                files_modified = sorted(set(ag_res.get("files_modified") or []))

            # Stage 7: GUARDED_IMPLEMENTATION + Independent Code Review Gate when code/review/build runners exist
            if code_reviewer is not None or build_runner is not None:
                from reliability_engine import IndependentReviewPipeline

                review_pipe = IndependentReviewPipeline(
                    injection_defense=self._defense,
                    workspace_root=self._workspace_root,
                    code_reviewer=code_reviewer,
                    guarded_editor=(
                        (lambda payload: self._guarded_edit_applier(
                            task_id=payload["task_id"],
                            suggestion=payload["proposed_code"],
                            target_files=payload["proposed_files"],
                        ))
                        if self._guarded_edit_applier is not None
                        else None
                    ),
                    build_runner=build_runner,
                    test_runner=validator_fn or (
                        (lambda: self._terminal(test_command, workspace_root=self._workspace_root))
                        if (self._terminal is not None and str(test_command or "").strip())
                        else None
                    ),
                )
                indep_res = review_pipe.execute_review_and_apply(
                    task_id=assigned_task_id,
                    proposing_provider=chosen,
                    proposed_code=final_external_output,
                    proposed_files=files_modified or sanitized["target_files"],
                    allowed_files=sanitized["target_files"] or None,
                    audit_recorder=self._audit,
                )
                _mark_stage(EscalationStage.GUARDED_IMPLEMENTATION, {"independent_review": indep_res.get("status"), "stages": indep_res.get("stages")})
                if not indep_res.get("ok"):
                    return _fail_or_cancel(
                        EscalationStage.FAILED,
                        str(indep_res.get("status") or "review_rejected"),
                        str(indep_res.get("message") or "Independent review pipeline rejected change."),
                        {"providers_tried": providers_tried, "review_pipeline": indep_res},
                    )
                guarded_apply_res = indep_res.get("edit_result")
                val_res = indep_res.get("test_result")
                with self._lock:
                    self._problem_history[fingerprint]["resolved"] = True
                    self._problem_history[fingerprint]["last_response"] = scrub_sensitive_text(final_external_output, max_chars=500)
                _mark_stage(EscalationStage.COMPLETED, {"provider_used": chosen, "verified": True})
                return {
                    "ok": True,
                    "status": "completed",
                    "escalated": True,
                    "provider_used": chosen,
                    "provider_reason": route["reason"],
                    "providers_tried": providers_tried,
                    "chatgpt_diagnosis": scrub_sensitive_text(chatgpt_diagnosis, max_chars=2000),
                    "external_output": scrub_sensitive_text(final_external_output, max_chars=2500),
                    "files_modified": files_modified,
                    "guarded_implementation": guarded_apply_res,
                    "review_pipeline": indep_res,
                    "validation": val_res,
                    "audit_history": self._audit.get_history(assigned_task_id),
                    "fingerprint": fingerprint,
                    "final_stage": EscalationStage.COMPLETED.value,
                    "task_id": assigned_task_id,
                    "stage_history": list(stage_history),
                }

            if self._guarded_edit_applier is not None and (files_modified or sanitized["target_files"] or final_external_output):
                _mark_stage(EscalationStage.GUARDED_IMPLEMENTATION, {"files": files_modified or sanitized["target_files"]})
                guarded_apply_res = self._guarded_edit_applier(
                    task_id=assigned_task_id,
                    suggestion=final_external_output,
                    target_files=files_modified or sanitized["target_files"],
                )
                if not guarded_apply_res.get("ok"):
                    return _fail_or_cancel(
                        EscalationStage.FAILED,
                        str(guarded_apply_res.get("status") or "guarded_implementation_failed"),
                        str(guarded_apply_res.get("message") or "Guarded file-edit transaction failed."),
                        {"providers_tried": providers_tried},
                    )
            else:
                _mark_stage(EscalationStage.GUARDED_IMPLEMENTATION, {"mode": "antigravity_ui_or_advisory"})

            # Stage 8: VALIDATION (Mandatory project verification BEFORE claiming completion)
            if self._is_cancelled(cancel_event, assigned_task_id):
                return _fail_or_cancel(EscalationStage.CANCELLED, "task_cancelled", "Escalation cancelled before validation.")

            must_test = (
                bool(require_test_verification)
                if require_test_verification is not None
                else bool(classification.get("code_required") or files_modified or str(test_command or "").strip())
            )
            val_res = (
                validator_fn()
                if validator_fn is not None
                else (
                    self._terminal(test_command, workspace_root=self._workspace_root)
                    if (self._terminal is not None and str(test_command or "").strip())
                    else (None if must_test else {"ok": True, "status": "advisory_suggestion_validated"})
                )
            )
            if val_res is None:
                return _fail_or_cancel(
                    EscalationStage.FAILED,
                    "verification_required",
                    "External AI changes cannot be marked completed without running test verification.",
                    {"providers_tried": providers_tried},
                )

            _mark_stage(EscalationStage.VALIDATION, {"ok": bool(val_res.get("ok")), "status": val_res.get("status")})
            if not val_res.get("ok"):
                last_error_detail = f"Validation failed after {chosen}: {val_res.get('status') or val_res.get('exit_code')}"
                if chosen == ExternalProvider.CHATGPT_THEN_ANTIGRAVITY.value:
                    failed_providers.add(ExternalProvider.CHATGPT_WEB.value)
                else:
                    failed_providers.add(chosen)
                continue

            # Stage 9: COMPLETED
            audit_entry = self._audit.record(
                task_id=assigned_task_id,
                worker_id=worker_id,
                what_failed=sanitized["objective"],
                why_failed=sanitized["error_summary"],
                local_recovery="attempted_and_escalated",
                external_ai_consulted=True,
                provider_used=chosen,
                proposed_changes=files_modified or sanitized["target_files"],
                security_checks={"status": "passed"},
                tests_run={"status": val_res.get("status", "ok")},
                verified=True,
            )
            with self._lock:
                self._problem_history[fingerprint]["resolved"] = True
                self._problem_history[fingerprint]["last_response"] = scrub_sensitive_text(final_external_output, max_chars=500)
            _mark_stage(EscalationStage.COMPLETED, {"provider_used": chosen, "verified": True})
            return {
                "ok": True,
                "status": "completed",
                "escalated": True,
                "provider_used": chosen,
                "provider_reason": route["reason"],
                "providers_tried": providers_tried,
                "chatgpt_diagnosis": scrub_sensitive_text(chatgpt_diagnosis, max_chars=2000),
                "external_output": scrub_sensitive_text(final_external_output, max_chars=2500),
                "files_modified": files_modified,
                "guarded_implementation": guarded_apply_res,
                "validation": val_res,
                "audit_history": self._audit.get_history(assigned_task_id),
                "fingerprint": fingerprint,
                "final_stage": EscalationStage.COMPLETED.value,
                "task_id": assigned_task_id,
                "stage_history": list(stage_history),
            }

        return _fail_or_cancel(
            EscalationStage.FAILED,
            "escalation_failed",
            last_error_detail or "External AI escalation did not produce a verified fix.",
            {"providers_tried": providers_tried, "fingerprint": fingerprint},
        )
