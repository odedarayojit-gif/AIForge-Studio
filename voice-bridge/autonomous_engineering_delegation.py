"""Autonomous Engineering Delegation System for AIForge Studio.

Orchestrates end-to-end engineering tasks using the user's actual installed
Google Chrome (logged-in ChatGPT website via connected browser extension),
actual Antigravity desktop environment, and guarded terminal execution —
integrated with the existing AIForge AgentTask architecture.

Strictly:
- Never uses OpenAI / ChatGPT API keys as a substitute for website UI.
- Never opens a Playwright test browser for user-facing ChatGPT tasks.
- Enforces single-submit idempotency (never re-submits on delayed response).
- Enforces browser tab ownership and ProjectFileSidecarLock for concurrency.
- Pauses safely on CAPTCHA, MFA, or login challenges.
"""

from __future__ import annotations

import difflib
import hashlib
import json
import logging
import os
import re
import signal
import subprocess
import threading
import time
import uuid
from concurrent.futures import ThreadPoolExecutor, as_completed
from dataclasses import dataclass, field
from enum import Enum
from pathlib import Path
from typing import Any, Callable, Optional
from urllib.parse import urlsplit

import connected_browser_control
import desktop_apps
import desktop_control
from project_file_lock import MultiProjectFileSidecarLock
from ui_autonomy_engine import GLOBAL_DESKTOP_INPUT_LOCK, UIPatternMemory, UniversalUIAInspector
from agent_desktop_driver import AgentDesktopDriver
from microsoft_ufo_adapter import (
    CapabilityRouter,
    DRIVER_AGENT_DESKTOP,
    DRIVER_DESKTOP_CONTROL,
    DRIVER_UFO_COM,
    DRIVER_UFO_HYBRID,
    DRIVER_WINDOWS_UIA,
    MicrosoftUFOAdapter,
    SpeculativeActionStep,
)
from universal_app_engine import UniversalAppCatalog, UniversalValidationMatrix
from external_ai_escalation import (
    AutonomousExternalAIEscalationEngine,
    EscalationStage,
    ExternalProvider,
)

logger = logging.getLogger("aiforge.engineering_delegation")

DEFAULT_WORKSPACE_ROOT = str(Path(__file__).resolve().parent.parent)
CHATGPT_URL = "https://chatgpt.com/"

_SECRET_PATTERNS = (
    re.compile(r"(Bearer\s+)[A-Za-z0-9\-._~+/]+=*", re.IGNORECASE),
    re.compile(r"(sk-[A-Za-z0-9]{16,})"),
    re.compile(r"(AIza[0-9A-Za-z\-_]{20,})"),
    re.compile(
        r"((?:AIFORGE_JWT|GEMINI_API_KEY|OPENAI_API_KEY|PASSWORD|COOKIE|TOKEN)\s*[=:]\s*)([^\s,;\"']+)",
        re.IGNORECASE,
    ),
)

_DESTRUCTIVE_COMMAND_PATTERNS = (
    re.compile(r"\bgit\s+(?:reset|clean|checkout\s+--|push|commit|rebase\s+--abort|stash\s+drop)\b", re.IGNORECASE),
    re.compile(r"\brm\s+-[a-zA-Z]*r[a-zA-Z]*f|\brm\s+-[a-zA-Z]*f[a-zA-Z]*r\b", re.IGNORECASE),
    re.compile(r"\b(?:del|erase)\s+/[sqf]|\brmdir\s+/s|\brd\s+/s\b", re.IGNORECASE),
    re.compile(r"\b(?:format|diskpart|shutdown|restart-computer|stop-computer)\b", re.IGNORECASE),
)


def redact_secrets(text: str) -> str:
    """Scrub tokens, API keys, cookies, and passwords from logs/outputs."""
    if not text:
        return ""
    cleaned = str(text)
    cleaned = _SECRET_PATTERNS[0].sub(r"\1[REDACTED]", cleaned)
    cleaned = _SECRET_PATTERNS[1].sub("[REDACTED_KEY]", cleaned)
    cleaned = _SECRET_PATTERNS[2].sub("[REDACTED_KEY]", cleaned)
    cleaned = _SECRET_PATTERNS[3].sub(r"\1[REDACTED]", cleaned)
    return cleaned


# =============================================================================
# 1. INTERACTION STATE MACHINE, DIAGNOSTIC STATUSES & OWNERSHIP LOCKS
# =============================================================================


class InteractionState(str, Enum):
    """Explicit state machine for autonomous UI interaction."""

    APP_NOT_RUNNING = "APP_NOT_RUNNING"
    APP_STARTING = "APP_STARTING"
    WINDOW_DISCOVERY = "WINDOW_DISCOVERY"
    WINDOW_READY = "WINDOW_READY"
    COMPOSER_DISCOVERY = "COMPOSER_DISCOVERY"
    COMPOSER_READY = "COMPOSER_READY"
    TEXT_ENTERED = "TEXT_ENTERED"
    SUBMISSION_PENDING = "SUBMISSION_PENDING"
    SUBMITTED = "SUBMITTED"
    GENERATING = "GENERATING"
    RESPONSE_READY = "RESPONSE_READY"
    RESPONSE_COLLECTED = "RESPONSE_COLLECTED"
    WAITING_USER = "WAITING_USER"
    RECOVERABLE_ERROR = "RECOVERABLE_ERROR"
    FAILED = "FAILED"
    COMPLETED = "COMPLETED"


DIAGNOSTIC_STATUSES = frozenset({
    "application_not_found",
    "application_launch_failed",
    "process_identity_mismatch",
    "window_not_found",
    "foreground_activation_failed",
    "tab_not_found",
    "browser_not_connected",
    "composer_not_found",
    "composer_not_ready",
    "focus_verification_failed",
    "typing_rejected",
    "insertion_not_verified",
    "send_control_not_found",
    "submission_unverified",
    "generation_timeout",
    "response_not_found",
    "response_collection_failed",
    "user_intervention_required",
})


_STATUS_TO_DIAGNOSTIC: dict[str, str] = {
    "antigravity_process_not_found": "application_not_found",
    "application_not_found": "application_not_found",
    "launch_failed": "application_launch_failed",
    "application_launch_failed": "application_launch_failed",
    "chrome_unavailable": "browser_not_connected",
    "browser_not_connected": "browser_not_connected",
    "browser_bridge_unavailable": "browser_not_connected",
    "companion_unreachable": "browser_not_connected",
    "window_identity_mismatch": "process_identity_mismatch",
    "process_identity_mismatch": "process_identity_mismatch",
    "antigravity_window_not_found": "window_not_found",
    "window_not_found": "window_not_found",
    "foreground_activation_failed": "foreground_activation_failed",
    "active_tab_not_found": "tab_not_found",
    "tab_not_found": "tab_not_found",
    "missing_tab_id": "tab_not_found",
    "composer_not_found": "composer_not_found",
    "type_target_not_found": "composer_not_found",
    "composer_not_ready": "composer_not_ready",
    "field_not_editable": "composer_not_ready",
    "focus_verification_failed": "focus_verification_failed",
    "focus_not_in_target_application": "focus_verification_failed",
    "typing_rejected": "typing_rejected",
    "prompt_paste_failed": "typing_rejected",
    "insertion_not_verified": "insertion_not_verified",
    "text_entry_unverified": "insertion_not_verified",
    "send_control_not_found": "send_control_not_found",
    "click_target_not_found": "send_control_not_found",
    "prompt_submit_failed": "submission_unverified",
    "prompt_submission_unverified": "submission_unverified",
    "submission_unverified": "submission_unverified",
    "response_timeout": "generation_timeout",
    "response_pending": "generation_timeout",
    "generation_timeout": "generation_timeout",
    "response_not_found": "response_not_found",
    "response_collection_failed": "response_collection_failed",
    "waiting_user": "user_intervention_required",
    "window_locked_by_other_task": "user_intervention_required",
    "tab_locked_by_other_task": "user_intervention_required",
    "isolated_desktop_session": "user_intervention_required",
    "application_not_responding": "user_intervention_required",
    "display_scaling_changed": "user_intervention_required",
    "stale_worker_lease": "user_intervention_required",
    "stale_screenshot": "response_collection_failed",
    "window_closed": "window_not_found",
    "control_not_found": "send_control_not_found",
    "interactive_desktop_unavailable": "user_intervention_required",
    "approval_required": "user_intervention_required",
    "auth_or_security_challenge": "user_intervention_required",
    "user_intervention_required": "user_intervention_required",
}


def to_diagnostic_status(status: str, fallback: str = "response_collection_failed") -> str:
    """Normalize internal status strings to canonical Section 8 diagnostic statuses."""
    s = str(status or "").strip()
    if s in DIAGNOSTIC_STATUSES:
        return s
    return _STATUS_TO_DIAGNOSTIC.get(s, fallback)


@dataclass
class ResourceClaim:
    resource_key: str
    resource_type: str  # "tab" | "window"
    resource_id: int
    task_id: str
    worker_id: str
    claimed_at: float
    expires_at: float


class ResourceOwnershipRegistry:
    """Thread-safe exclusive ownership registry for browser tabs and desktop windows."""

    def __init__(self, default_ttl_seconds: float = 600.0) -> None:
        self._lock = threading.RLock()
        self._claims: dict[str, ResourceClaim] = {}
        self._launched_windows: dict[int, dict[str, Any]] = {}
        self._default_ttl = float(default_ttl_seconds)

    def _prune_expired(self, now: float) -> None:
        expired = [k for k, claim in self._claims.items() if claim.expires_at <= now]
        for k in expired:
            self._claims.pop(k, None)

    @staticmethod
    def _key(resource_type: str, resource_id: int) -> str:
        return f"{resource_type}:{int(resource_id)}"

    def claim_resource(
        self,
        resource_type: str,
        resource_id: int,
        task_id: str,
        worker_id: str = "orchestrator",
        ttl_seconds: float | None = None,
    ) -> dict[str, Any]:
        """Claim exclusive ownership of a browser tab or desktop window HWND."""
        if not isinstance(resource_id, int) or isinstance(resource_id, bool) or resource_id <= 0:
            err_status = "invalid_tab_id" if resource_type == "tab" else "invalid_hwnd"
            return {"ok": False, "status": err_status, "message": f"{resource_type} ID must be a positive integer."}
        clean_task = str(task_id or "").strip()
        if not clean_task:
            return {"ok": False, "status": "invalid_task_id", "message": "task_id is required."}

        key = self._key(resource_type, resource_id)
        now = time.monotonic()
        ttl = float(ttl_seconds if ttl_seconds is not None else self._default_ttl)
        with self._lock:
            self._prune_expired(now)
            existing = self._claims.get(key)
            if existing and existing.task_id != clean_task:
                lock_status = "tab_locked_by_other_task" if resource_type == "tab" else "window_locked_by_other_task"
                return {
                    "ok": False,
                    "status": lock_status,
                    "resourceKey": key,
                    "tabId": resource_id if resource_type == "tab" else None,
                    "hwnd": resource_id if resource_type == "window" else None,
                    "ownerTaskId": existing.task_id,
                    "message": f"{resource_type.title()} {resource_id} is currently owned by task '{existing.task_id}'.",
                }
            self._claims[key] = ResourceClaim(
                resource_key=key,
                resource_type=resource_type,
                resource_id=resource_id,
                task_id=clean_task,
                worker_id=str(worker_id or "orchestrator"),
                claimed_at=existing.claimed_at if existing else now,
                expires_at=now + max(10.0, ttl),
            )
            ok_status = "tab_claimed" if resource_type == "tab" else "window_claimed"
            return {
                "ok": True,
                "status": ok_status,
                "resourceKey": key,
                "tabId": resource_id if resource_type == "tab" else None,
                "hwnd": resource_id if resource_type == "window" else None,
                "taskId": clean_task,
            }

    def release_resource(self, resource_type: str, resource_id: int, task_id: str) -> bool:
        clean_task = str(task_id or "").strip()
        key = self._key(resource_type, resource_id)
        with self._lock:
            existing = self._claims.get(key)
            if not existing or existing.task_id != clean_task:
                return False
            self._claims.pop(key, None)
            return True

    def verify_resource_access(self, resource_type: str, resource_id: int, task_id: str) -> bool:
        clean_task = str(task_id or "").strip()
        key = self._key(resource_type, resource_id)
        now = time.monotonic()
        with self._lock:
            self._prune_expired(now)
            existing = self._claims.get(key)
            return existing is None or existing.task_id == clean_task

    def get_resource_owner(self, resource_type: str, resource_id: int) -> Optional[dict[str, Any]]:
        key = self._key(resource_type, resource_id)
        now = time.monotonic()
        with self._lock:
            self._prune_expired(now)
            claim = self._claims.get(key)
            if not claim:
                return None
            return {
                "resourceKey": claim.resource_key,
                "resourceType": claim.resource_type,
                "resourceId": claim.resource_id,
                "taskId": claim.task_id,
                "workerId": claim.worker_id,
            }

    # Backward-compatible Tab API
    def claim_tab(self, tab_id: int, task_id: str, worker_id: str = "orchestrator", ttl_seconds: float | None = None) -> dict[str, Any]:
        return self.claim_resource("tab", tab_id, task_id, worker_id=worker_id, ttl_seconds=ttl_seconds)

    def release_tab(self, tab_id: int, task_id: str) -> bool:
        return self.release_resource("tab", tab_id, task_id)

    def verify_tab_access(self, tab_id: int, task_id: str) -> bool:
        return self.verify_resource_access("tab", tab_id, task_id)

    def get_tab_owner(self, tab_id: int) -> Optional[dict[str, Any]]:
        owner = self.get_resource_owner("tab", tab_id)
        if not owner:
            return None
        return {"tabId": owner["resourceId"], "taskId": owner["taskId"], "workerId": owner["workerId"]}

    # Desktop Window API
    def claim_window(self, hwnd: int, task_id: str, worker_id: str = "orchestrator", ttl_seconds: float | None = None) -> dict[str, Any]:
        return self.claim_resource("window", hwnd, task_id, worker_id=worker_id, ttl_seconds=ttl_seconds)

    def release_window(self, hwnd: int, task_id: str) -> bool:
        return self.release_resource("window", hwnd, task_id)

    def verify_window_access(self, hwnd: int, task_id: str) -> bool:
        return self.verify_resource_access("window", hwnd, task_id)

    def get_window_owner(self, hwnd: int) -> Optional[dict[str, Any]]:
        owner = self.get_resource_owner("window", hwnd)
        if not owner:
            return None
        return {"hwnd": owner["resourceId"], "taskId": owner["taskId"], "workerId": owner["workerId"]}

    def heartbeat_window(self, hwnd: int, task_id: str, ttl_seconds: float | None = None) -> bool:
        """Renew an active task's window ownership lease."""
        if not isinstance(hwnd, int) or isinstance(hwnd, bool) or hwnd <= 0:
            return False
        clean_task = str(task_id or "").strip()
        key = self._key("window", hwnd)
        ttl = float(ttl_seconds if ttl_seconds is not None else self._default_ttl)
        now = time.monotonic()
        with self._lock:
            existing = self._claims.get(key)
            if not existing or existing.task_id != clean_task:
                return False
            existing.expires_at = now + max(10.0, ttl)
            return True

    def mark_window_launched(
        self,
        hwnd: int,
        *,
        pid: int,
        task_id: str,
        application: str,
        worker_id: str = "orchestrator",
    ) -> dict[str, Any]:
        """Record that a specific HWND was created by this task (eligible for safe task cleanup)."""
        rec = {
            "hwnd": int(hwnd),
            "pid": int(pid),
            "task_id": str(task_id or "").strip(),
            "application": str(application or "").strip(),
            "worker_id": str(worker_id or "orchestrator"),
            "launched_at": round(time.time(), 3),
        }
        with self._lock:
            self._launched_windows[int(hwnd)] = rec
        return dict(rec)

    def get_launched_window_record(self, hwnd: int) -> Optional[dict[str, Any]]:
        with self._lock:
            rec = self._launched_windows.get(int(hwnd))
            return dict(rec) if rec else None

    def pop_launched_window_record(self, hwnd: int, task_id: str) -> Optional[dict[str, Any]]:
        clean_task = str(task_id or "").strip()
        with self._lock:
            rec = self._launched_windows.get(int(hwnd))
            if not rec or rec.get("task_id") != clean_task:
                return None
            return dict(self._launched_windows.pop(int(hwnd)))

    def list_task_windows(self, task_id: str) -> list[dict[str, Any]]:
        clean_task = str(task_id or "").strip()
        now = time.monotonic()
        with self._lock:
            self._prune_expired(now)
            out: list[dict[str, Any]] = []
            for claim in self._claims.values():
                if claim.resource_type == "window" and claim.task_id == clean_task:
                    launched = self._launched_windows.get(claim.resource_id)
                    out.append({
                        "hwnd": claim.resource_id,
                        "task_id": claim.task_id,
                        "worker_id": claim.worker_id,
                        "launched_by_task": bool(launched and launched.get("task_id") == clean_task),
                        "pid": launched.get("pid") if launched else None,
                        "application": launched.get("application") if launched else "",
                    })
            return out


BrowserTabOwnershipRegistry = ResourceOwnershipRegistry
GLOBAL_TAB_REGISTRY = ResourceOwnershipRegistry()
GLOBAL_RESOURCE_REGISTRY = GLOBAL_TAB_REGISTRY


# =============================================================================
# 2. GUARDED TERMINAL EXECUTION & TEST-RESULT COLLECTION
# =============================================================================


def parse_test_output(stdout: str, stderr: str, exit_code: int) -> dict[str, Any]:
    """Extract structured test counts and failure highlights from terminal output."""
    combined = f"{stdout}\n{stderr}".strip()
    summary: dict[str, Any] = {
        "runner": "unknown",
        "passed": 0,
        "failed": 0,
        "errors": 0,
        "skipped": 0,
        "success": exit_code == 0,
    }

    # Python unittest: "Ran 153 tests in 5.081s" + "OK" or "FAILED (failures=1, errors=2)"
    m_unittest = re.search(r"Ran\s+(\d+)\s+tests?\s+in\s+[\d.]+s", combined)
    if m_unittest:
        total = int(m_unittest.group(1))
        summary["runner"] = "unittest"
        m_fail = re.search(r"FAILED\s*\(([^)]+)\)", combined)
        if m_fail:
            detail = m_fail.group(1)
            f_m = re.search(r"failures=(\d+)", detail)
            e_m = re.search(r"errors=(\d+)", detail)
            s_m = re.search(r"skipped=(\d+)", detail)
            summary["failed"] = int(f_m.group(1)) if f_m else 0
            summary["errors"] = int(e_m.group(1)) if e_m else 0
            summary["skipped"] = int(s_m.group(1)) if s_m else 0
            summary["passed"] = max(0, total - summary["failed"] - summary["errors"] - summary["skipped"])
            summary["success"] = False
        elif exit_code == 0:
            summary["passed"] = total
        return summary

    # Pytest / Vitest / Jest: "12 passed, 2 failed"
    m_passed = re.search(r"(\d+)\s+passed", combined, re.IGNORECASE)
    m_failed = re.search(r"(\d+)\s+failed", combined, re.IGNORECASE)
    m_skipped = re.search(r"(\d+)\s+skipped", combined, re.IGNORECASE)
    if m_passed or m_failed:
        summary["runner"] = "pytest_or_js"
        summary["passed"] = int(m_passed.group(1)) if m_passed else 0
        summary["failed"] = int(m_failed.group(1)) if m_failed else 0
        summary["skipped"] = int(m_skipped.group(1)) if m_skipped else 0
        summary["success"] = exit_code == 0 and summary["failed"] == 0
        return summary

    # Maven Surefire: "Tests run: 20, Failures: 1, Errors: 0, Skipped: 0"
    m_mvn = re.search(
        r"Tests run:\s*(\d+),\s*Failures:\s*(\d+),\s*Errors:\s*(\d+),\s*Skipped:\s*(\d+)",
        combined,
    )
    if m_mvn:
        total, fails, errs, skips = (int(x) for x in m_mvn.groups())
        summary["runner"] = "maven"
        summary["failed"] = fails
        summary["errors"] = errs
        summary["skipped"] = skips
        summary["passed"] = max(0, total - fails - errs - skips)
        summary["success"] = exit_code == 0 and fails == 0 and errs == 0
        return summary

    return summary


def classify_validation_failure(command_result: dict[str, Any] | None, test_output: str = "") -> dict[str, Any]:
    """Classify terminal/build/test failure into actionable categories without leaking secrets."""
    res = command_result if isinstance(command_result, dict) else {}
    status_str = str(res.get("status") or "").strip().casefold()
    exit_code = res.get("exit_code")
    stdout = str(res.get("stdout") or "")
    stderr = str(res.get("stderr") or "")
    msg = str(res.get("message") or "")
    combined_raw = "\n".join(part for part in (msg, stdout, stderr, test_output) if part)
    combined = combined_raw.casefold()
    redacted_summary = redact_secrets(combined_raw[:1000]).strip()
    test_summary = res.get("test_summary") if isinstance(res.get("test_summary"), dict) else parse_test_output(stdout, stderr, int(exit_code or 1))

    if status_str == "timeout" or any(p in combined for p in ("timed out", "timeout expired", "command timed out", "deadline exceeded")):
        category = "timeout"
    elif any(
        p in combined
        for p in (
            "401 unauthorized",
            "403 forbidden",
            "unauthorized",
            "authentication failed",
            "invalid token",
            "expired token",
            "login required",
            "captcha",
            "mfa required",
            "credentials required",
            "access denied",
        )
    ):
        category = "authentication_failure"
    elif any(
        p in combined
        for p in (
            "could not resolve dependencies",
            "could not find artifact",
            "modulenotfounderror",
            "no module named",
            "cannot find module",
            "npm err! 404",
            "npm err! eresolve",
            "package not found",
            "failed to download",
            "registry unreachable",
            "enotfound",
            "could not resolve host",
            "unable to resolve dependency",
        )
    ):
        category = "dependency_failure"
    elif any(
        p in combined
        for p in (
            "address already in use",
            "port already in use",
            "permission denied",
            "no space left on device",
            "disk full",
            "out of memory",
            "cannot connect to the docker",
            "docker daemon",
            "connection refused",
            "econnrefused",
            "database is not running",
            "command not found",
            "not recognized as an internal or external command",
            "java_home",
            "python was not found",
        )
    ):
        category = "environment_failure"
    elif (
        int(test_summary.get("failed") or 0) > 0
        or int(test_summary.get("errors") or 0) > 0
        or any(
            p in combined
            for p in (
                "assertionerror",
                "syntaxerror",
                "typeerror",
                "referenceerror",
                "nullpointerexception",
                "compilation failure",
                "cannot find symbol",
                "traceback (most recent call last)",
                "failed (failures=",
                "errors:",
                "[error] failed to execute goal",
            )
        )
    ):
        category = "code_failure"
    else:
        category = "validation_inconclusive"

    return {
        "category": category,
        "retryable_with_code_edit": category == "code_failure",
        "requires_user_intervention": category in ("authentication_failure", "dependency_failure"),
        "summary": redacted_summary,
        "test_summary": test_summary,
    }


def run_terminal_command(
    command: str,
    *,
    cwd: str | Path | None = None,
    workspace_root: str | Path = DEFAULT_WORKSPACE_ROOT,
    timeout_seconds: int = 120,
    runner: Any = None,
) -> dict[str, Any]:
    """Execute a build/test/diagnostic terminal command inside the workspace."""
    cmd_text = str(command or "").strip()
    if not cmd_text:
        return {"ok": False, "status": "empty_command", "message": "Terminal command is empty."}

    for pattern in _DESTRUCTIVE_COMMAND_PATTERNS:
        if pattern.search(cmd_text):
            return {
                "ok": False,
                "status": "blocked_destructive_command",
                "message": "Destructive or git-mutating commands are blocked by engineering safety rules.",
            }

    root_path = Path(workspace_root).resolve()
    target_cwd = Path(cwd).resolve() if cwd else root_path
    try:
        target_cwd.relative_to(root_path)
    except ValueError:
        return {
            "ok": False,
            "status": "cwd_outside_workspace",
            "message": f"Working directory '{target_cwd}' must be inside workspace '{root_path}'.",
        }

    timeout_val = max(5, min(int(timeout_seconds), 600))
    started = time.perf_counter()

    try:
        if runner is not None:
            proc = runner(
                cmd_text,
                cwd=str(target_cwd),
                shell=True,
                capture_output=True,
                text=True,
                timeout=timeout_val,
                encoding="utf-8",
                errors="replace",
            )
            stdout_raw = proc.stdout or ""
            stderr_raw = proc.stderr or ""
            returncode = int(proc.returncode)
        else:
            popen_kwargs: dict[str, Any] = {
                "cwd": str(target_cwd),
                "stdin": subprocess.DEVNULL,
                "stdout": subprocess.PIPE,
                "stderr": subprocess.PIPE,
                "text": True,
                "encoding": "utf-8",
                "errors": "replace",
            }
            if os.name == "nt":
                cmd_args: Any = ["powershell", "-NoProfile", "-Command", cmd_text]
                popen_kwargs["creationflags"] = getattr(subprocess, "CREATE_NEW_PROCESS_GROUP", 0x00000200)
            else:
                cmd_args = cmd_text
                popen_kwargs["shell"] = True
                popen_kwargs["start_new_session"] = True

            proc = subprocess.Popen(cmd_args, **popen_kwargs)
            try:
                stdout_raw, stderr_raw = proc.communicate(timeout=timeout_val)
                returncode = int(proc.returncode)
            except subprocess.TimeoutExpired as exc:
                _terminate_process_tree(proc)
                try:
                    out_tail, err_tail = proc.communicate(timeout=2)
                except Exception:
                    out_tail, err_tail = "", ""
                finally:
                    for pipe in (proc.stdout, proc.stderr):
                        if pipe is not None:
                            try:
                                pipe.close()
                            except Exception:
                                pass
                duration_ms = round((time.perf_counter() - started) * 1000, 2)
                return {
                    "ok": False,
                    "status": "command_timeout",
                    "exit_code": -1,
                    "duration_ms": duration_ms,
                    "stdout": redact_secrets(str(out_tail or exc.stdout or ""))[-8000:],
                    "stderr": redact_secrets(str(err_tail or exc.stderr or ""))[-4000:],
                    "message": f"Command timed out after {timeout_val}s.",
                }

        duration_ms = round((time.perf_counter() - started) * 1000, 2)
        stdout = redact_secrets(stdout_raw)
        stderr = redact_secrets(stderr_raw)
        test_summary = parse_test_output(stdout, stderr, returncode)
        ok = returncode == 0 and test_summary.get("success", True)
        return {
            "ok": ok,
            "status": "command_succeeded" if ok else "command_failed",
            "exit_code": returncode,
            "duration_ms": duration_ms,
            "cwd": str(target_cwd),
            "stdout": stdout[-16000:],
            "stderr": stderr[-8000:],
            "test_summary": test_summary,
        }
    except subprocess.TimeoutExpired as exc:
        duration_ms = round((time.perf_counter() - started) * 1000, 2)
        return {
            "ok": False,
            "status": "command_timeout",
            "exit_code": -1,
            "duration_ms": duration_ms,
            "stdout": redact_secrets(str(exc.stdout or ""))[-8000:],
            "stderr": redact_secrets(str(exc.stderr or ""))[-4000:],
            "message": f"Command timed out after {timeout_val}s.",
        }
    except Exception as exc:
        duration_ms = round((time.perf_counter() - started) * 1000, 2)
        return {
            "ok": False,
            "status": "command_error",
            "exit_code": -1,
            "duration_ms": duration_ms,
            "stdout": "",
            "stderr": redact_secrets(str(exc))[-4000:],
            "message": f"Command execution failed: {exc}",
        }


def _terminate_process_tree(proc: subprocess.Popen[Any]) -> None:
    """Terminate a timed-out subprocess and any child processes without blocking."""
    pid = getattr(proc, "pid", None)
    if not pid:
        return
    if os.name == "nt":
        try:
            subprocess.run(
                ["taskkill", "/PID", str(pid), "/T", "/F"],
                capture_output=True,
                timeout=10,
                check=False,
            )
        except Exception:
            pass
    else:
        try:
            os.killpg(pid, signal.SIGKILL)
        except Exception:
            pass
    try:
        if proc.poll() is None:
            proc.kill()
    except Exception:
        pass
    except Exception as exc:
        return {
            "ok": False,
            "status": "command_execution_error",
            "message": redact_secrets(str(exc)),
        }


# =============================================================================
# 3. REAL CHROME + LOGGED-IN CHATGPT WEB DELEGATE (NO API, NO PLAYWRIGHT)
# =============================================================================


class ChatGPTWebDelegate:
    """Interacts with the user's actual logged-in ChatGPT tab in real Chrome."""

    def __init__(
        self,
        *,
        browser_controller: Callable[..., dict[str, Any]] | None = None,
        app_launcher: Callable[..., dict[str, Any]] | None = None,
        tab_registry: BrowserTabOwnershipRegistry | None = None,
        sleep_fn: Callable[[float], None] | None = None,
    ) -> None:
        self._browser = browser_controller or connected_browser_control.control_connected_browser
        self._launch_app = app_launcher or desktop_apps.launch_application
        self._tabs = tab_registry or GLOBAL_TAB_REGISTRY
        self._sleep = sleep_fn or time.sleep

    def _call_browser(
        self,
        browser_name: str,
        operation: str,
        args: dict[str, Any] | None = None,
        *,
        task_id: str | None = None,
    ) -> dict[str, Any]:
        """Invoke browser controller, passing task_id when supported."""
        if task_id:
            try:
                return self._browser(browser_name, operation, args, task_id=task_id)
            except TypeError:
                pass
        return self._browser(browser_name, operation, args)

    def _ensure_chrome_and_find_tab(
        self,
        *,
        task_id: str,
        worker_id: str,
        preferred_tab_id: int | None = None,
    ) -> dict[str, Any]:
        """Ensure real Google Chrome is open and acquire a dedicated task-owned ChatGPT tab."""
        list_res = self._call_browser("Chrome", "LIST_TABS", {"urlFilter": "chatgpt.com"}, task_id=task_id)
        if not list_res.get("ok") and list_res.get("status") in (
            "browser_not_connected",
            "companion_unreachable",
            "companion_unavailable",
            "browser_timeout",
        ):
            # Launch user's actual installed Chrome (never Playwright)
            launch_res = self._launch_app("Google Chrome", "open Chrome")
            if not launch_res.get("ok"):
                return {
                    "ok": False,
                    "status": "chrome_unavailable",
                    "message": launch_res.get("message") or "Could not launch installed Google Chrome.",
                    "launch_result": launch_res,
                }
            self._sleep(1.5)
            list_res = self._call_browser("Chrome", "LIST_TABS", {"urlFilter": "chatgpt.com"}, task_id=task_id)

        if not list_res.get("ok"):
            return {
                "ok": False,
                "status": list_res.get("status", "browser_bridge_unavailable"),
                "message": list_res.get("message") or "AIForge Chrome extension is not connected.",
            }

        tabs = list_res.get("tabs") or []
        chosen_tab_id: int | None = None

        # 1. Reuse preferred_tab_id ONLY if this exact task actively owns it and it is still open.
        # Never grab an arbitrary pre-existing user tab from LIST_TABS or an unowned tab reference.
        reused_tab = False
        owner = self._tabs.get_tab_owner(preferred_tab_id) if preferred_tab_id else None
        if owner is not None and owner.get("taskId") == str(task_id or "").strip():
            if any(t.get("tabId") == preferred_tab_id for t in tabs):
                claim = self._tabs.claim_tab(preferred_tab_id, task_id, worker_id)
                if claim.get("ok"):
                    chosen_tab_id = preferred_tab_id
                    reused_tab = True

        # 2. Otherwise acquire a dedicated task-owned ChatGPT tab via OPEN_TAB (with taskId).
        if chosen_tab_id is None:
            open_res = self._call_browser(
                "Chrome",
                "OPEN_TAB",
                {"url": CHATGPT_URL, "active": False},
                task_id=task_id,
            )
            if not open_res.get("ok"):
                return {
                    "ok": False,
                    "status": open_res.get("status", "open_tab_failed"),
                    "message": open_res.get("message") or "Failed to open dedicated ChatGPT tab in Chrome.",
                }
            chosen_tab_id = open_res.get("tabId") or (open_res.get("data") or {}).get("tabId")
            if not isinstance(chosen_tab_id, int):
                return {"ok": False, "status": "missing_tab_id", "message": "OPEN_TAB returned no tabId."}
            claim = self._tabs.claim_tab(chosen_tab_id, task_id, worker_id)
            if not claim.get("ok"):
                return claim
            self._sleep(1.5)

        if not self._tabs.verify_tab_access(chosen_tab_id, task_id):
            return {
                "ok": False,
                "status": "tab_not_owned_by_task",
                "tabId": chosen_tab_id,
                "message": "Task lost ownership of the dedicated ChatGPT browser tab before focus.",
            }

        focus_res = self._call_browser("Chrome", "FOCUS_TAB", {"tabId": chosen_tab_id}, task_id=task_id)
        if not focus_res.get("ok") and reused_tab and focus_res.get("status") in {
            "tab_not_owned_by_task", "tab_lease_expired", "tab_not_found"
        }:
            # Stale bridge lease on a reused tab: release local claim and open a fresh task-owned tab.
            self._tabs.release_tab(chosen_tab_id, task_id)
            open_res = self._call_browser(
                "Chrome",
                "OPEN_TAB",
                {"url": CHATGPT_URL, "active": False},
                task_id=task_id,
            )
            if not open_res.get("ok"):
                return {
                    "ok": False,
                    "status": open_res.get("status", "open_tab_failed"),
                    "message": open_res.get("message") or "Failed to open dedicated ChatGPT tab in Chrome.",
                }
            chosen_tab_id = open_res.get("tabId") or (open_res.get("data") or {}).get("tabId")
            if not isinstance(chosen_tab_id, int):
                return {"ok": False, "status": "missing_tab_id", "message": "OPEN_TAB returned no tabId."}
            claim = self._tabs.claim_tab(chosen_tab_id, task_id, worker_id)
            if not claim.get("ok"):
                return claim
            self._sleep(1.5)
            focus_res = self._call_browser("Chrome", "FOCUS_TAB", {"tabId": chosen_tab_id}, task_id=task_id)
        if not focus_res.get("ok"):
            return {
                "ok": False,
                "status": focus_res.get("status", "focus_tab_failed"),
                "tabId": chosen_tab_id,
                "message": focus_res.get("message") or "Could not focus the ChatGPT browser tab.",
            }

        return {"ok": True, "status": "tab_ready", "tabId": chosen_tab_id}

    def verify_action_with_screen_evidence(
        self,
        *,
        task_id: str,
        tab_id: int,
        operation: str,
        args: dict[str, Any],
        expected_effect_fn: Callable[[dict[str, Any], dict[str, Any]], bool],
        before_page: dict[str, Any] | None = None,
    ) -> dict[str, Any]:
        """Step 7: Screen-grounded DOM/page-content verification around a task-owned browser action."""
        owner = self._tabs.get_tab_owner(tab_id)
        if owner is None or owner.get("taskId") != str(task_id or "").strip():
            return {
                "ok": False,
                "status": "waiting_user",
                "reason": "tab_ownership_unverified",
                "tabId": tab_id,
                "message": "Task does not hold active ownership of the target browser tab.",
            }

        if before_page is None:
            before_page = self._call_browser("Chrome", "READ_PAGE_CONTENT", {"tabId": tab_id}, task_id=task_id)
        if not before_page.get("ok"):
            return {
                "ok": False,
                "status": "waiting_user",
                "reason": "screen_evidence_unavailable",
                "tabId": tab_id,
                "message": "Could not read pre-action screen state.",
            }

        action_res = self._call_browser("Chrome", operation, {"tabId": tab_id, **(args or {})}, task_id=task_id)
        if not action_res.get("ok"):
            return {
                "ok": False,
                "status": "waiting_user",
                "reason": str(action_res.get("status") or "action_dispatch_failed"),
                "tabId": tab_id,
                "message": action_res.get("message") or f"{operation} failed.",
            }

        after_page = self._call_browser("Chrome", "READ_PAGE_CONTENT", {"tabId": tab_id}, task_id=task_id)
        if not after_page.get("ok"):
            return {
                "ok": False,
                "status": "waiting_user",
                "reason": "screen_verification_uncertain",
                "tabId": tab_id,
                "message": "Action dispatched, but post-action screen state could not be read.",
            }

        verified = bool(expected_effect_fn(before_page, after_page))
        evidence = {
            "evidence_type": "dom_page_content",
            "task_id": task_id,
            "tabId": tab_id,
            "operation": operation,
            "verified": verified,
            "before_url": redact_secrets(str(before_page.get("url") or ""))[:120],
            "after_url": redact_secrets(str(after_page.get("url") or ""))[:120],
        }
        if not verified:
            return {
                "ok": False,
                "status": "waiting_user",
                "reason": "screen_verification_uncertain",
                "tabId": tab_id,
                "evidence": evidence,
                "after_page": after_page,
                "message": "Post-action screen state did not confirm the intended effect.",
            }
        return {"ok": True, "status": "screen_verified", "tabId": tab_id, "evidence": evidence, "after_page": after_page}

    SUBMISSION_STATES = (
        "PREPARED",
        "TYPED",
        "SUBMIT_DISPATCHED",
        "SUBMITTED_CONFIRMED",
        "RESPONSE_RECEIVED",
        "SUBMISSION_UNVERIFIED",
    )

    @staticmethod
    def _verify_submission_indicators(
        page: dict[str, Any],
        *,
        clean_prompt: str,
        prompt_hash: str,
        pre_user_count: int,
        pre_assistant_count: int,
        pre_last_message: str,
        pre_had_prompt: bool,
    ) -> tuple[bool, dict[str, Any]]:
        """Evaluate multiple observable ChatGPT UI indicators without relying solely on CLICK or URL."""
        cg = page.get("chatgpt") or {}
        v_text = str(page.get("visibleText", ""))
        cur_user_count = int(cg.get("userMessageCount", 0))
        user_msg_added = cur_user_count > pre_user_count

        latest_user_msg = str(cg.get("latestUserMessage") or "").strip()
        prompt_prefix = clean_prompt[:64].strip()
        prompt_matched = False
        if latest_user_msg:
            if hashlib.sha256(latest_user_msg.encode("utf-8")).hexdigest() == prompt_hash:
                prompt_matched = True
            elif prompt_prefix and prompt_prefix in latest_user_msg:
                prompt_matched = True
        elif user_msg_added and prompt_prefix and prompt_prefix in v_text:
            prompt_matched = True

        cur_composer = str(cg.get("currentPromptText") or "").strip()
        composer_cleared = bool(cg.get("composerCleared") is True) or (
            pre_had_prompt and cur_composer == ""
        )

        cur_assistant_count = int(cg.get("assistantMessageCount", 0))
        latest_assistant = str(cg.get("latestAssistantMessage", ""))
        generation_or_reply = (
            bool(cg.get("isGenerating"))
            or cur_assistant_count > pre_assistant_count
            or (latest_assistant != pre_last_message and bool(latest_assistant.strip()))
            or ("ChatGPT said:" in v_text)
        )

        confirmed = (
            (user_msg_added and (prompt_matched or composer_cleared or generation_or_reply))
            or (prompt_matched and (composer_cleared or generation_or_reply))
            or generation_or_reply
        )
        evidence = {
            "user_msg_added": user_msg_added,
            "prompt_matched": prompt_matched,
            "composer_cleared": composer_cleared,
            "generation_or_reply": generation_or_reply,
            "conversation_id": str(cg.get("conversationId", "")),
        }
        return confirmed, evidence

    def submit_and_read(
        self,
        *,
        task_id: str,
        prompt: str,
        worker_id: str = "chatgpt",
        checkpoint: dict[str, Any] | None = None,
        preferred_tab_id: int | None = None,
        poll_interval_seconds: float = 2.0,
        max_wait_seconds: float = 90.0,
        stabilization_polls: int = 1,
        adaptive_polling: bool = False,
        heartbeat_fn: Callable[[], None] | None = None,
        persist_fn: Callable[[dict[str, Any]], None] | None = None,
    ) -> dict[str, Any]:
        """Submit a prompt once in real Chrome ChatGPT UI and wait for the visible response."""
        clean_prompt = str(prompt or "").strip()
        if not clean_prompt:
            return {"ok": False, "status": "empty_prompt", "message": "Prompt must not be empty."}

        ckpt = checkpoint if checkpoint is not None else {}
        submitted_map = ckpt.setdefault("submitted_prompts", {})
        reconciliation_map = ckpt.get("submission_reconciliation") if isinstance(ckpt.get("submission_reconciliation"), dict) else {}
        prompt_hash = hashlib.sha256(clean_prompt.encode("utf-8")).hexdigest()
        prompt_prefix_hash = hashlib.sha256(clean_prompt[:120].encode("utf-8")).hexdigest()[:16]
        prior = submitted_map.get(prompt_hash)

        def _persist_stage(rec: dict[str, Any], stage_name: str) -> None:
            rec["state"] = stage_name
            rec["last_confirmed_stage"] = stage_name
            rec["updated_at"] = round(time.time(), 3)
            submitted_map[prompt_hash] = rec
            if persist_fn is not None:
                persist_fn(ckpt)

        # Duplicate submission prevention & reconciliation state handling
        allow_reconciled_resubmit = False
        if isinstance(prior, dict):
            prior_state = str(prior.get("state") or "").upper()
            prior_status = str(prior.get("status") or "").lower()
            if (prior_state == "RESPONSE_RECEIVED" or prior_status == "completed") and prior.get("response"):
                return {
                    "ok": True,
                    "status": "response_collected_cached",
                    "submission_state": "RESPONSE_RECEIVED",
                    "duplicate_prevented": True,
                    "tabId": prior.get("tabId"),
                    "prompt_hash": prompt_hash,
                    "response": prior["response"],
                }

            rec_entry = reconciliation_map.get(prompt_hash) if isinstance(reconciliation_map, dict) else None
            rec_outcome = str((rec_entry or {}).get("outcome") or "").upper()

            if prior_state == "SUBMITTED_CONFIRMED" or prior_status in ("submitted", "awaiting_response"):
                tab_id = prior.get("tabId") or preferred_tab_id
                if isinstance(tab_id, int) and self._tabs.verify_tab_access(tab_id, task_id):
                    return self._poll_for_response(
                        tab_id=tab_id,
                        prompt_hash=prompt_hash,
                        prior_record=prior,
                        pre_assistant_count=int(prior.get("pre_assistant_count", 0)),
                        pre_last_message=str(prior.get("pre_last_message", "")),
                        expected_conversation_id=str(prior.get("conversation_id", "")),
                        poll_interval_seconds=poll_interval_seconds,
                        max_wait_seconds=max_wait_seconds,
                        duplicate_prevented=True,
                        stabilization_polls=stabilization_polls,
                        adaptive_polling=adaptive_polling,
                        heartbeat_fn=heartbeat_fn,
                        persist_fn=lambda: persist_fn(ckpt) if persist_fn else None,
                    )
                return {
                    "ok": False,
                    "status": "waiting_user",
                    "reason": "tab_ownership_unverified",
                    "submission_state": prior_state or "SUBMITTED_CONFIRMED",
                    "prompt_hash": prompt_hash,
                    "tabId": tab_id,
                    "message": "Task no longer holds verified ownership of the ChatGPT tab. Inspect the conversation before resuming.",
                }

            if prior_state in ("SUBMIT_DISPATCHED", "SUBMISSION_UNVERIFIED") or prior_status == "submission_unverified":
                tab_id = prior.get("tabId") or preferred_tab_id
                if rec_outcome == "CONFIRMED_SUBMITTED":
                    if isinstance(tab_id, int) and self._tabs.verify_tab_access(tab_id, task_id):
                        prior["status"] = "submitted"
                        _persist_stage(prior, "SUBMITTED_CONFIRMED")
                        return self._poll_for_response(
                            tab_id=tab_id,
                            prompt_hash=prompt_hash,
                            prior_record=prior,
                            pre_assistant_count=int(prior.get("pre_assistant_count", 0)),
                            pre_last_message=str(prior.get("pre_last_message", "")),
                            expected_conversation_id=str(prior.get("conversation_id", "")),
                            poll_interval_seconds=poll_interval_seconds,
                            max_wait_seconds=max_wait_seconds,
                            duplicate_prevented=True,
                            stabilization_polls=stabilization_polls,
                            adaptive_polling=adaptive_polling,
                            heartbeat_fn=heartbeat_fn,
                            persist_fn=lambda: persist_fn(ckpt) if persist_fn else None,
                        )
                    return {
                        "ok": False,
                        "status": "waiting_user",
                        "reason": "tab_ownership_unverified",
                        "submission_state": "SUBMISSION_UNVERIFIED",
                        "prompt_hash": prompt_hash,
                        "tabId": tab_id,
                        "message": "Confirmed submitted, but task no longer owns the browser tab. Inspect the conversation.",
                    }
                if rec_outcome == "CONFIRMED_NOT_SUBMITTED" and not (rec_entry or {}).get("consumed"):
                    rec_entry["consumed"] = True
                    allow_reconciled_resubmit = True
                else:
                    # Safe read-only check ONLY if this task still actively owns tab_id
                    owner = self._tabs.get_tab_owner(tab_id) if isinstance(tab_id, int) else None
                    if owner is not None and owner.get("taskId") == str(task_id or "").strip():
                        check_page = self._call_browser("Chrome", "READ_PAGE_CONTENT", {"tabId": tab_id}, task_id=task_id)
                        if check_page.get("ok"):
                            confirmed_now, ev_now = self._verify_submission_indicators(
                                check_page,
                                clean_prompt=clean_prompt,
                                prompt_hash=prompt_hash,
                                pre_user_count=int(prior.get("pre_user_count", 0)),
                                pre_assistant_count=int(prior.get("pre_assistant_count", 0)),
                                pre_last_message=str(prior.get("pre_last_message", "")),
                                pre_had_prompt=True,
                            )
                            if confirmed_now:
                                prior["status"] = "submitted"
                                if ev_now.get("conversation_id"):
                                    prior["conversation_id"] = ev_now["conversation_id"]
                                _persist_stage(prior, "SUBMITTED_CONFIRMED")
                                return self._poll_for_response(
                                    tab_id=tab_id,
                                    prompt_hash=prompt_hash,
                                    prior_record=prior,
                                    pre_assistant_count=int(prior.get("pre_assistant_count", 0)),
                                    pre_last_message=str(prior.get("pre_last_message", "")),
                                    expected_conversation_id=str(prior.get("conversation_id", "")),
                                    poll_interval_seconds=poll_interval_seconds,
                                    max_wait_seconds=max_wait_seconds,
                                    duplicate_prevented=True,
                                    stabilization_polls=stabilization_polls,
                                    adaptive_polling=adaptive_polling,
                                    heartbeat_fn=heartbeat_fn,
                                    persist_fn=lambda: persist_fn(ckpt) if persist_fn else None,
                                )
                    _persist_stage(prior, "SUBMISSION_UNVERIFIED")
                    return {
                        "ok": False,
                        "status": "submission_unverified",
                        "submission_state": "SUBMISSION_UNVERIFIED",
                        "duplicate_prevented": True,
                        "tabId": tab_id,
                        "prompt_hash": prompt_hash,
                        "message": "Submission outcome is unverified; explicit reconciliation is required before resubmitting.",
                    }

        tab_res = self._ensure_chrome_and_find_tab(
            task_id=task_id,
            worker_id=worker_id,
            preferred_tab_id=preferred_tab_id if not allow_reconciled_resubmit else None,
        )
        if not tab_res.get("ok"):
            return tab_res
        tab_id = int(tab_res["tabId"])

        if not self._tabs.verify_tab_access(tab_id, task_id):
            return {
                "ok": False,
                "status": "tab_not_owned_by_task",
                "tabId": tab_id,
                "message": "Task does not own the target ChatGPT browser tab.",
            }

        # Inspect page before pasting to catch CAPTCHA, MFA, login, or active generation
        page = self._call_browser("Chrome", "READ_PAGE_CONTENT", {"tabId": tab_id}, task_id=task_id)
        if not page.get("ok"):
            return {
                "ok": False,
                "status": page.get("status", "page_read_failed"),
                "tabId": tab_id,
                "message": page.get("message") or "Could not read ChatGPT page state.",
            }

        if page.get("captchaDetected") or page.get("loginRequired") or page.get("mfaRequired"):
            reason_parts = []
            if page.get("captchaDetected"):
                reason_parts.append("CAPTCHA/human verification")
            if page.get("loginRequired"):
                reason_parts.append("ChatGPT login")
            if page.get("mfaRequired"):
                reason_parts.append("MFA/2FA verification")
            return {
                "ok": False,
                "status": "waiting_user",
                "reason": "auth_or_security_challenge",
                "tabId": tab_id,
                "message": (
                    f"Paused for user intervention: {', '.join(reason_parts)} detected on ChatGPT. "
                    "Complete it in Chrome and tell AIForge to resume."
                ),
            }

        cg = page.get("chatgpt") or {}
        if cg.get("isGenerating"):
            return {
                "ok": False,
                "status": "chatgpt_busy_generating",
                "tabId": tab_id,
                "message": "ChatGPT is currently generating an earlier response in this tab; refusing to overwrite.",
            }

        pre_user_count = int(cg.get("userMessageCount", 0))
        pre_assistant_count = int(cg.get("assistantMessageCount", 0))
        pre_last_message = str(cg.get("latestAssistantMessage", ""))
        current_prompt_text = str(cg.get("currentPromptText", "")).strip()

        record: dict[str, Any] = {
            "state": "PREPARED",
            "status": "prepared",
            "prompt_hash": prompt_hash,
            "prompt_prefix_hash": prompt_prefix_hash,
            "prompt_char_len": len(clean_prompt),
            "task_id": task_id,
            "tabId": tab_id,
            "ownership_ref": f"task:{task_id}:tab:{tab_id}",
            "conversation_id": str(cg.get("conversationId", "")),
            "pre_user_count": pre_user_count,
            "pre_assistant_count": pre_assistant_count,
            "pre_last_message": pre_last_message[:200],
            "last_confirmed_stage": "PREPARED",
            "updated_at": round(time.time(), 3),
        }
        _persist_stage(record, "PREPARED")

        # Reuse already-typed prompt on task resume instead of overwriting or duplicating it
        if clean_prompt not in current_prompt_text:
            typed = None
            for target_name in ("Ask ChatGPT", "prompt-textarea", "Message ChatGPT", "Ask anything"):
                attempt = self._call_browser(
                    "Chrome",
                    "TYPE",
                    {"tabId": tab_id, "target": target_name, "text": clean_prompt},
                    task_id=task_id,
                )
                if attempt.get("ok"):
                    typed = attempt
                    break
            if not typed or not typed.get("ok"):
                return {
                    "ok": False,
                    "status": typed.get("status", "prompt_paste_failed") if isinstance(typed, dict) else "prompt_paste_failed",
                    "tabId": tab_id,
                    "message": "Could not paste prompt into ChatGPT input box.",
                }

        _persist_stage(record, "TYPED")
        # Persist SUBMIT_DISPATCHED BEFORE clicking Submit so crashes never lose submit intent
        record["status"] = "submit_dispatched"
        _persist_stage(record, "SUBMIT_DISPATCHED")

        # Submit prompt once using actual ChatGPT Send button labels with DOM screen-evidence check
        submit_res: dict[str, Any] = {"ok": False}
        initial_after_page: dict[str, Any] | None = None
        for send_label in ("Send", "Send prompt", "Send message"):
            verify_click = self.verify_action_with_screen_evidence(
                task_id=task_id,
                tab_id=tab_id,
                operation="CLICK",
                args={"text": send_label, "userApproved": True},
                expected_effect_fn=lambda _before, after: self._verify_submission_indicators(
                    after,
                    clean_prompt=clean_prompt,
                    prompt_hash=prompt_hash,
                    pre_user_count=pre_user_count,
                    pre_assistant_count=pre_assistant_count,
                    pre_last_message=pre_last_message,
                    pre_had_prompt=True,
                )[0],
                before_page=page,
            )
            if verify_click.get("ok") or verify_click.get("reason") == "screen_verification_uncertain":
                submit_res = {"ok": True, "status": verify_click.get("status")}
                initial_after_page = verify_click.get("after_page")
                if verify_click.get("evidence"):
                    record["dom_evidence"] = verify_click["evidence"]
                break
            submit_res = verify_click
            if submit_res.get("reason") == "approval_required":
                submit_res["status"] = "approval_required"
                break
        if not submit_res.get("ok") and submit_res.get("status") != "approval_required":
            submit_res = self._call_browser(
                "Chrome",
                "PRESS_KEY",
                {"tabId": tab_id, "key": "Enter", "userApproved": True},
                task_id=task_id,
            )
        if not submit_res.get("ok"):
            if submit_res.get("status") == "approval_required":
                return {
                    "ok": False,
                    "status": "waiting_user",
                    "reason": "approval_required",
                    "tabId": tab_id,
                    "message": submit_res.get("message") or "Explicit user approval is required to submit.",
                }
            record["status"] = "submission_unverified"
            _persist_stage(record, "SUBMISSION_UNVERIFIED")
            return {
                "ok": False,
                "status": "prompt_submit_failed",
                "submission_state": "SUBMISSION_UNVERIFIED",
                "tabId": tab_id,
                "prompt_hash": prompt_hash,
                "message": "Prompt was pasted, but submission button/Enter dispatch failed.",
            }

        # Verify submission actually registered in the UI using multiple observable indicators
        verified_submitted = False
        submitted_conv_id = str(cg.get("conversationId", ""))
        for attempt_idx in range(8):
            if heartbeat_fn is not None:
                heartbeat_fn()
            if attempt_idx == 0 and isinstance(initial_after_page, dict) and initial_after_page.get("ok"):
                verify_page = initial_after_page
            else:
                self._sleep(min(0.8, poll_interval_seconds))
                verify_page = self._call_browser("Chrome", "READ_PAGE_CONTENT", {"tabId": tab_id}, task_id=task_id)
            if not verify_page.get("ok"):
                continue
            confirmed, ev = self._verify_submission_indicators(
                verify_page,
                clean_prompt=clean_prompt,
                prompt_hash=prompt_hash,
                pre_user_count=pre_user_count,
                pre_assistant_count=pre_assistant_count,
                pre_last_message=pre_last_message,
                pre_had_prompt=True,
            )
            if confirmed:
                verified_submitted = True
                if isinstance(record.get("dom_evidence"), dict):
                    record["dom_evidence"]["verified"] = True
                if ev.get("conversation_id"):
                    submitted_conv_id = str(ev["conversation_id"])
                break

        if not verified_submitted:
            record["status"] = "submission_unverified"
            _persist_stage(record, "SUBMISSION_UNVERIFIED")
            return {
                "ok": False,
                "status": "submission_unverified",
                "submission_state": "SUBMISSION_UNVERIFIED",
                "tabId": tab_id,
                "prompt_hash": prompt_hash,
                "message": "Submit action was dispatched, but ChatGPT UI did not confirm the message. Reconcile before retrying.",
            }

        record["status"] = "submitted"
        record["conversation_id"] = submitted_conv_id
        _persist_stage(record, "SUBMITTED_CONFIRMED")

        return self._poll_for_response(
            tab_id=tab_id,
            prompt_hash=prompt_hash,
            prior_record=record,
            pre_assistant_count=pre_assistant_count,
            pre_last_message=pre_last_message,
            expected_conversation_id=submitted_conv_id,
            poll_interval_seconds=poll_interval_seconds,
            max_wait_seconds=max_wait_seconds,
            duplicate_prevented=False,
            stabilization_polls=stabilization_polls,
            adaptive_polling=adaptive_polling,
            heartbeat_fn=heartbeat_fn,
            persist_fn=lambda: persist_fn(ckpt) if persist_fn else None,
        )

    def _poll_for_response(
        self,
        *,
        tab_id: int,
        prompt_hash: str,
        prior_record: dict[str, Any],
        pre_assistant_count: int,
        pre_last_message: str,
        poll_interval_seconds: float,
        max_wait_seconds: float,
        duplicate_prevented: bool,
        expected_conversation_id: str = "",
        stabilization_polls: int = 1,
        adaptive_polling: bool = False,
        heartbeat_fn: Callable[[], None] | None = None,
        persist_fn: Callable[[], None] | None = None,
    ) -> dict[str, Any]:
        """Poll READ_PAGE_CONTENT until ChatGPT finishes generating and stabilizes."""
        deadline = time.monotonic() + max(1.0, float(max_wait_seconds))
        last_seen_text = ""
        stable_polls = 0
        min_stable = max(1, int(stabilization_polls))
        cur_delay = max(0.05, float(poll_interval_seconds))

        while time.monotonic() <= deadline:
            if heartbeat_fn is not None:
                heartbeat_fn()

            page = self._browser("Chrome", "READ_PAGE_CONTENT", {"tabId": tab_id})
            if not page.get("ok"):
                self._sleep(cur_delay)
                if adaptive_polling:
                    cur_delay = min(3.0, cur_delay * 1.4)
                continue

            if page.get("captchaDetected") or page.get("loginRequired") or page.get("mfaRequired"):
                prior_record["status"] = "awaiting_response"
                return {
                    "ok": False,
                    "status": "waiting_user",
                    "reason": "auth_or_security_challenge",
                    "tabId": tab_id,
                    "duplicate_prevented": duplicate_prevented,
                    "message": "ChatGPT requested user verification/login while responding.",
                }

            cg = page.get("chatgpt") or {}
            cur_conv_id = str(cg.get("conversationId", ""))
            if expected_conversation_id and cur_conv_id and cur_conv_id != expected_conversation_id:
                return {
                    "ok": False,
                    "status": "response_collection_failed",
                    "tabId": tab_id,
                    "expected_conversation_id": expected_conversation_id,
                    "actual_conversation_id": cur_conv_id,
                    "message": "Active tab navigated to a different conversation; refusing stale response.",
                }

            is_generating = bool(cg.get("isGenerating"))
            cur_count = int(cg.get("assistantMessageCount", 0))
            latest = str(cg.get("latestAssistantMessage", "")).strip()
            if not latest:
                vis = str(page.get("visibleText", ""))
                if "ChatGPT said:" in vis:
                    segment = vis.rsplit("ChatGPT said:", 1)[-1]
                    for stop_marker in ("ChatGPT can make mistakes.", "Latest response", "Response complete"):
                        if stop_marker in segment:
                            segment = segment.split(stop_marker, 1)[0]
                    latest = segment.strip()

            has_new_response = bool(latest) and (cur_count > pre_assistant_count or latest != pre_last_message)
            if has_new_response and not is_generating:
                if latest == last_seen_text:
                    stable_polls += 1
                else:
                    last_seen_text = latest
                    stable_polls = 1
                if stable_polls >= min_stable or bool(cg.get("responseComplete")):
                    prior_record["status"] = "completed"
                    prior_record["state"] = "RESPONSE_RECEIVED"
                    prior_record["last_confirmed_stage"] = "RESPONSE_RECEIVED"
                    prior_record["updated_at"] = round(time.time(), 3)
                    prior_record["response"] = latest
                    if cur_conv_id:
                        prior_record["conversation_id"] = cur_conv_id
                    if persist_fn is not None:
                        persist_fn()
                    return {
                        "ok": True,
                        "status": "response_collected",
                        "submission_state": "RESPONSE_RECEIVED",
                        "duplicate_prevented": duplicate_prevented,
                        "tabId": tab_id,
                        "conversationId": cur_conv_id,
                        "prompt_hash": prompt_hash,
                        "response": latest,
                    }
                # Fast re-poll during stabilization verification
                self._sleep(min(0.4, cur_delay))
                continue

            self._sleep(cur_delay)
            if adaptive_polling:
                cur_delay = min(3.0, cur_delay * 1.4)

        prior_record["status"] = "awaiting_response"
        return {
            "ok": False,
            "status": "response_pending",
            "duplicate_prevented": duplicate_prevented,
            "tabId": tab_id,
            "prompt_hash": prompt_hash,
            "message": "ChatGPT is still generating or delayed; prompt was NOT re-submitted.",
        }


# =============================================================================
# 4. ANTIGRAVITY ENVIRONMENT DELEGATE (UIA + VERIFIED PROMPT LIFECYCLE)
# =============================================================================


class StaleWorkerLeaseError(RuntimeError):
    """Raised when the backend rejects a worker mutation due to lost/expired lease."""


class AntigravityUIAutomation:
    """Windows UI Automation bridge scoped strictly to a verified Antigravity HWND/PID."""

    def _run_ps_json(self, script: str, timeout: float = 8.0) -> dict[str, Any]:
        if os.name != "nt":
            return {"ok": False, "status": "unsupported_os", "message": "UI Automation requires Windows."}
        try:
            proc = subprocess.run(
                ["powershell", "-NoProfile", "-ExecutionPolicy", "Bypass", "-Command", script],
                capture_output=True,
                text=True,
                timeout=timeout,
                encoding="utf-8",
                errors="replace",
            )
            raw = (proc.stdout or "").strip()
            if not raw:
                return {
                    "ok": False,
                    "status": "uia_empty_output",
                    "stderr": (proc.stderr or "").strip()[:500],
                }
            last_line = raw.splitlines()[-1].strip()
            parsed = json.loads(last_line)
            if isinstance(parsed, dict):
                return parsed
            return {"ok": False, "status": "uia_invalid_json"}
        except subprocess.TimeoutExpired:
            return {"ok": False, "status": "uia_timeout"}
        except Exception as exc:
            return {"ok": False, "status": "uia_error", "message": str(exc)}

    def focus_composer(self, hwnd: int, pid: int) -> dict[str, Any]:
        """Locate the Antigravity chat composer inside hwnd, focus it, and verify focus."""
        script = f"""
Add-Type -AssemblyName UIAutomationClient,UIAutomationTypes
$root = [System.Windows.Automation.AutomationElement]::FromHandle([IntPtr]{int(hwnd)})
if ($null -eq $root) {{ Write-Output '{{"ok":false,"status":"composer_not_found","reason":"null_root"}}'; exit }}
$condEdit = New-Object System.Windows.Automation.PropertyCondition([System.Windows.Automation.AutomationElement]::ControlTypeProperty, [System.Windows.Automation.ControlType]::Edit)
$condDoc = New-Object System.Windows.Automation.PropertyCondition([System.Windows.Automation.AutomationElement]::ControlTypeProperty, [System.Windows.Automation.ControlType]::Document)
$condType = New-Object System.Windows.Automation.OrCondition($condEdit, $condDoc)
$condEnabled = New-Object System.Windows.Automation.PropertyCondition([System.Windows.Automation.AutomationElement]::IsEnabledProperty, $true)
$condAll = New-Object System.Windows.Automation.AndCondition($condType, $condEnabled)
$nodes = $root.FindAll([System.Windows.Automation.TreeScope]::Descendants, $condAll)
$best = $null
$bestScore = -1
for ($i = 0; $i -lt $nodes.Count; $i++) {{
    $el = $nodes.Item($i)
    $c = $el.Current
    if (-not $c.IsKeyboardFocusable) {{ continue }}
    $r = $c.BoundingRectangle
    if ($r.Width -lt 80 -or $r.Height -lt 16) {{ continue }}
    $name = ($c.Name + ' ' + $c.AutomationId + ' ' + $c.HelpText).ToLower()
    $score = 10
    if ($name -match 'ask|chat|prompt|message|anything|agent|composer|follow') {{ $score += 100 }}
    if ($name -match 'search|filter|find|replace|rename|explorer|terminal') {{ $score -= 80 }}
    $score += [int]([Math]::Min(50, $r.Top / 40))
    if ($score -gt $bestScore) {{ $bestScore = $score; $best = $el }}
}}
if ($null -eq $best -or $bestScore -lt 0) {{ Write-Output '{{"ok":false,"status":"composer_not_found","reason":"no_matching_editable_element"}}'; exit }}
try {{ $best.SetFocus() }} catch {{}}
Start-Sleep -Milliseconds 60
$curFocus = [System.Windows.Automation.AutomationElement]::FocusedElement
$hasFocus = $false
if ($null -ne $curFocus) {{
    $hasFocus = ($curFocus.Current.ProcessId -eq {int(pid)}) -and ($curFocus.Current.ControlType -eq [System.Windows.Automation.ControlType]::Edit -or $curFocus.Current.ControlType -eq [System.Windows.Automation.ControlType]::Document)
}}
$br = $best.Current.BoundingRectangle
$out = @{{
    ok = $hasFocus
    status = $(if ($hasFocus) {{ 'composer_focused' }} else {{ 'composer_focus_unverified' }})
    composer_name = $best.Current.Name
    automation_id = $best.Current.AutomationId
    has_focus = $hasFocus
    left = [int]$br.Left
    top = [int]$br.Top
    width = [int]$br.Width
    height = [int]$br.Height
}}
Write-Output ($out | ConvertTo-Json -Compress)
"""
        return self._run_ps_json(script)

    def verify_composer_focus(self, hwnd: int, pid: int) -> tuple[bool, str]:
        """Verify an editable composer control owned by pid currently has UIA keyboard focus."""
        script = f"""
Add-Type -AssemblyName UIAutomationClient,UIAutomationTypes
$f = [System.Windows.Automation.AutomationElement]::FocusedElement
if ($null -eq $f) {{ Write-Output '{{"ok":false,"reason":"no_uia_focused_element"}}'; exit }}
$c = $f.Current
$pidOk = ($c.ProcessId -eq {int(pid)})
$typeOk = ($c.ControlType -eq [System.Windows.Automation.ControlType]::Edit -or $c.ControlType -eq [System.Windows.Automation.ControlType]::Document)
$name = ($c.Name + ' ' + $c.AutomationId).ToLower()
$isNonComposer = ($name -match 'terminal|find in files|quick open')
$ok = ($pidOk -and $typeOk -and (-not $isNonComposer))
$reason = if (-not $pidOk) {{ 'focus_pid_mismatch' }} elseif (-not $typeOk) {{ 'focus_not_editable_composer' }} elseif ($isNonComposer) {{ 'focus_in_non_composer_control' }} else {{ 'composer_focused' }}
Write-Output (@{{ ok = $ok; reason = $reason }} | ConvertTo-Json -Compress)
"""
        res = self._run_ps_json(script, timeout=4.0)
        return bool(res.get("ok")), str(res.get("reason") or res.get("status") or "focus_not_in_target_application")

    def read_composer_text(self, hwnd: int, pid: int) -> str:
        """Read text currently inside the focused Antigravity composer element."""
        script = f"""
Add-Type -AssemblyName UIAutomationClient,UIAutomationTypes
$f = [System.Windows.Automation.AutomationElement]::FocusedElement
if ($null -eq $f -or $f.Current.ProcessId -ne {int(pid)}) {{ Write-Output '{{"ok":false,"text":""}}'; exit }}
$val = ''
$vp = $null
if ($f.TryGetCurrentPattern([System.Windows.Automation.ValuePattern]::Pattern, [ref]$vp)) {{
    $val = $vp.Current.Value
}} else {{
    $tp = $null
    if ($f.TryGetCurrentPattern([System.Windows.Automation.TextPattern]::Pattern, [ref]$tp)) {{
        $val = $tp.DocumentRange.GetText(12000)
    }}
}}
Write-Output (@{{ ok = $true; text = [string]$val }} | ConvertTo-Json -Compress)
"""
        res = self._run_ps_json(script, timeout=4.0)
        return str(res.get("text") or "")

    def submit_composer(self, hwnd: int, pid: int) -> dict[str, Any]:
        """Locate and invoke the enabled Send/Submit button in Antigravity."""
        script = f"""
Add-Type -AssemblyName UIAutomationClient,UIAutomationTypes
$root = [System.Windows.Automation.AutomationElement]::FromHandle([IntPtr]{int(hwnd)})
if ($null -eq $root) {{ Write-Output '{{"ok":false,"status":"send_button_not_found"}}'; exit }}
$condBtn = New-Object System.Windows.Automation.PropertyCondition([System.Windows.Automation.AutomationElement]::ControlTypeProperty, [System.Windows.Automation.ControlType]::Button)
$condEnabled = New-Object System.Windows.Automation.PropertyCondition([System.Windows.Automation.AutomationElement]::IsEnabledProperty, $true)
$condAll = New-Object System.Windows.Automation.AndCondition($condBtn, $condEnabled)
$btns = $root.FindAll([System.Windows.Automation.TreeScope]::Descendants, $condAll)
$target = $null
for ($i = 0; $i -lt $btns.Count; $i++) {{
    $b = $btns.Item($i)
    $label = ($b.Current.Name + ' ' + $b.Current.AutomationId).ToLower()
    if ($label -match '^send$|send message|submit|send prompt') {{
        $target = $b
        break
    }}
}}
if ($null -eq $target) {{ Write-Output '{{"ok":false,"status":"send_button_not_found"}}'; exit }}
$inv = $null
if ($target.TryGetCurrentPattern([System.Windows.Automation.InvokePattern]::Pattern, [ref]$inv)) {{
    $inv.Invoke()
    Write-Output (@{{ ok = $true; status = 'send_button_invoked'; button = $target.Current.Name }} | ConvertTo-Json -Compress)
    exit
}}
$r = $target.Current.BoundingRectangle
Write-Output (@{{ ok = $false; status = 'send_button_found_not_invokable'; left = [int]$r.Left; top = [int]$r.Top; width = [int]$r.Width; height = [int]$r.Height }} | ConvertTo-Json -Compress)
"""
        return self._run_ps_json(script, timeout=5.0)

    def read_transcript_state(self, hwnd: int, pid: int) -> dict[str, Any]:
        """Read Antigravity chat generation state and recent assistant/response text via UIA."""
        script = f"""
Add-Type -AssemblyName UIAutomationClient,UIAutomationTypes
$root = [System.Windows.Automation.AutomationElement]::FromHandle([IntPtr]{int(hwnd)})
if ($null -eq $root) {{ Write-Output '{{"ok":false,"status":"window_unavailable"}}'; exit }}
$condBtn = New-Object System.Windows.Automation.PropertyCondition([System.Windows.Automation.AutomationElement]::ControlTypeProperty, [System.Windows.Automation.ControlType]::Button)
$btns = $root.FindAll([System.Windows.Automation.TreeScope]::Descendants, $condBtn)
$isGen = $false
for ($i = 0; $i -lt $btns.Count; $i++) {{
    $b = $btns.Item($i)
    if (-not $b.Current.IsEnabled) {{ continue }}
    $lbl = ($b.Current.Name + ' ' + $b.Current.AutomationId).ToLower()
    if ($lbl -match 'stop generating|cancel|stop response|^stop$') {{ $isGen = $true; break }}
}}
$condDoc = New-Object System.Windows.Automation.PropertyCondition([System.Windows.Automation.AutomationElement]::ControlTypeProperty, [System.Windows.Automation.ControlType]::Document)
$docs = $root.FindAll([System.Windows.Automation.TreeScope]::Descendants, $condDoc)
$docTexts = @()
for ($i = 0; $i -lt $docs.Count; $i++) {{
    $d = $docs.Item($i)
    $tp = $null
    if ($d.TryGetCurrentPattern([System.Windows.Automation.TextPattern]::Pattern, [ref]$tp)) {{
        $t = [string]$tp.DocumentRange.GetText(16000)
        if ($t.Trim().Length -gt 0) {{ $docTexts += $t.Trim() }}
    }}
}}
Write-Output (@{{ ok = $true; is_generating = $isGen; transcript_blocks = $docTexts }} | ConvertTo-Json -Compress)
"""
        return self._run_ps_json(script, timeout=6.0)


class AntigravityDelegate:
    """Delegates coding tasks to the actual running Antigravity UI with verified lifecycle."""

    MAX_TYPED_CHARS = 5000
    EXPECTED_HYDROGEN_MODEL = "Gemini 4 Hydrogen Medium"

    def __init__(
        self,
        *,
        window_activator: Callable[..., dict[str, Any]] | None = None,
        ui_adapter: Any = None,
        app_launcher: Callable[..., dict[str, Any]] | None = None,
        screen_observer: Callable[..., tuple[dict[str, Any], bytes]] | None = None,
        desktop_executor: Callable[..., dict[str, Any]] | None = None,
        workspace_root: str | Path = DEFAULT_WORKSPACE_ROOT,
        terminal_runner: Callable[..., dict[str, Any]] | None = None,
        resource_registry: ResourceOwnershipRegistry | None = None,
        sleep_fn: Callable[[float], None] | None = None,
        agent_desktop_driver: Any = None,
    ) -> None:
        self._activate_antigravity = window_activator or desktop_apps.discover_and_activate_antigravity
        self._uia = ui_adapter or AntigravityUIAutomation()
        self._launch_app = app_launcher or desktop_apps.launch_application
        self._observe = screen_observer or desktop_control.capture_desktop_frame
        self._execute = desktop_executor or desktop_control.execute_desktop_action
        self._workspace_root = Path(workspace_root).resolve()
        self._terminal = terminal_runner or run_terminal_command
        self._resources = resource_registry or GLOBAL_RESOURCE_REGISTRY
        self._sleep = sleep_fn or time.sleep
        self._agent_desktop = agent_desktop_driver

    @staticmethod
    def _iter_snapshot_nodes(snapshot: dict[str, Any]) -> list[dict[str, Any]]:
        nodes: list[dict[str, Any]] = []
        seen_keys: set[tuple[str, str, str, str]] = set()

        def _walk(item: Any) -> None:
            if isinstance(item, list):
                for child in item:
                    _walk(child)
                return
            if not isinstance(item, dict):
                return
            ref = str(item.get("ref") or item.get("id") or "")
            role = str(item.get("role") or item.get("control_type") or "")
            name = str(item.get("name") or item.get("label") or item.get("title") or "")
            value = str(item.get("value") or item.get("text") or item.get("selected") or "")
            key = (ref, role, name, value)
            if any(key) and key not in seen_keys:
                seen_keys.add(key)
                nodes.append(item)
            for child_key in ("children", "nodes", "elements", "items"):
                if child_key in item:
                    _walk(item[child_key])

        _walk(snapshot.get("elements"))
        _walk(snapshot.get("raw_tree"))
        return nodes

    @staticmethod
    def _extract_model_selector_info(node: dict[str, Any]) -> tuple[bool, str]:
        role = " ".join(str(node.get("role") or node.get("control_type") or "").split()).lower()
        name = " ".join(str(node.get("name") or node.get("label") or node.get("title") or "").split())
        value = " ".join(str(node.get("value") or node.get("selected") or node.get("text") or "").split())
        combined = f"{name} {value}".strip().lower()
        if not combined or "orchestrator new" in combined:
            return False, ""
        is_menu_role = role in {"menubutton", "menu_button", "menu button", "combobox"}
        has_model_hint = any(
            tok in combined
            for tok in ("gemini", "hydrogen", "carbon", "neon", "argon", "claude", "gpt", "model")
        )
        if not (is_menu_role and has_model_hint):
            return False, ""
        selected = value or name
        low_sel = selected.lower()
        for prefix in ("select model, current:", "model:", "model "):
            if low_sel.startswith(prefix):
                selected = selected[len(prefix):].strip()
                break
        return True, selected

    @staticmethod
    def _extract_window_hwnd(win_obj: dict[str, Any]) -> int | None:
        if "hwnd" in win_obj and win_obj.get("hwnd") is not None:
            raw_h = win_obj.get("hwnd")
            if isinstance(raw_h, bool):
                return None
            if isinstance(raw_h, int):
                return raw_h if raw_h > 0 else None
            if isinstance(raw_h, str):
                cleaned = raw_h.strip()
                if cleaned.isdigit():
                    val = int(cleaned)
                    return val if val > 0 else None
            return None

        # Upstream vercel-labs/agent-desktop (commit ce2ddf07226346818de2a1c6bae9869cfad142df,
        # crates/windows/src/system/window/window_ops.rs & observe.rs) emits WindowInfo without
        # an explicit `hwnd` field, encoding `id` as `format!("w-{}", handle as usize)`.
        raw_id = win_obj.get("id")
        if isinstance(raw_id, str) and raw_id.startswith("w-"):
            suffix = raw_id[2:]
            if suffix.isdigit() and not suffix.startswith("0"):
                val = int(suffix)
                return val if val > 0 else None
        return None

    def _verify_expected_model(
        self,
        *,
        target_hwnd: int,
        target_pid: int,
        expected_model: str,
    ) -> dict[str, Any]:
        if self._agent_desktop is None:
            return {
                "ok": False,
                "status": "agent_desktop_unavailable",
                "hwnd": target_hwnd,
                "pid": target_pid,
                "message": "AgentDesktopDriver is required to verify the selected Antigravity model.",
            }

        win_list = self._agent_desktop.list_windows(app="Antigravity")
        if not isinstance(win_list, dict) or not win_list.get("ok"):
            return {
                "ok": False,
                "status": (win_list or {}).get("status", "antigravity_window_list_failed"),
                "hwnd": target_hwnd,
                "pid": target_pid,
                "message": "Failed to list Antigravity windows via AgentDesktopDriver.",
            }

        windows = win_list.get("windows") or []
        pid_matches = [
            w for w in windows
            if isinstance(w, dict) and w.get("pid") is not None and int(w["pid"]) == int(target_pid)
        ]
        if not pid_matches:
            return {
                "ok": False,
                "status": "antigravity_window_not_found",
                "hwnd": target_hwnd,
                "pid": target_pid,
                "message": "Could not identify Antigravity window by verified PID.",
            }

        exact_matches = [
            w for w in pid_matches
            if self._extract_window_hwnd(w) == int(target_hwnd)
        ]
        if len(exact_matches) == 0:
            return {
                "ok": False,
                "status": "antigravity_window_identity_mismatch",
                "hwnd": target_hwnd,
                "pid": target_pid,
                "message": "Antigravity PID matched, but no window matched the exact verified HWND.",
            }
        if len(exact_matches) > 1:
            return {
                "ok": False,
                "status": "antigravity_window_ambiguous",
                "hwnd": target_hwnd,
                "pid": target_pid,
                "message": "Multiple Antigravity windows matched PID and HWND; failing closed.",
            }

        win_obj = exact_matches[0]
        window_id = str(win_obj.get("window_id") or win_obj.get("id") or f"w-{target_hwnd}").strip()
        snap = self._agent_desktop.snapshot(app="Antigravity", window_id=window_id)
        if not isinstance(snap, dict) or not snap.get("ok"):
            return {
                "ok": False,
                "status": (snap or {}).get("status", "agent_desktop_snapshot_failed"),
                "hwnd": target_hwnd,
                "pid": target_pid,
                "message": "Failed to capture Antigravity accessibility snapshot.",
            }

        snap_window_obj = snap.get("window")
        nested_snap_wid = snap_window_obj.get("id") if isinstance(snap_window_obj, dict) else None
        snap_window_id = str(snap.get("window_id") or nested_snap_wid or "").strip()
        if not snap_window_id or snap_window_id != window_id:
            return {
                "ok": False,
                "status": "antigravity_snapshot_window_mismatch",
                "hwnd": target_hwnd,
                "pid": target_pid,
                "expected_window_id": window_id,
                "observed_window_id": snap_window_id or None,
                "message": "Snapshot metadata missing or returned a different window_id than the verified Antigravity window.",
            }

        snap_app = str(snap.get("app") or "").strip().lower()
        if not snap_app or "antigravity" not in snap_app:
            return {
                "ok": False,
                "status": "antigravity_snapshot_app_mismatch",
                "hwnd": target_hwnd,
                "pid": target_pid,
                "observed_app": snap.get("app"),
                "message": "Snapshot metadata app missing or did not correspond to Antigravity.",
            }

        selectors: list[tuple[dict[str, Any], str]] = []
        for node in self._iter_snapshot_nodes(snap):
            is_sel, selected = self._extract_model_selector_info(node)
            if is_sel:
                selectors.append((node, selected))

        if not selectors:
            return {
                "ok": False,
                "status": "model_selector_not_found",
                "hwnd": target_hwnd,
                "pid": target_pid,
                "message": "Antigravity model selector menubutton was not found in snapshot.",
            }
        if len(selectors) > 1:
            return {
                "ok": False,
                "status": "model_selector_ambiguous",
                "hwnd": target_hwnd,
                "pid": target_pid,
                "message": "Multiple Antigravity model selector candidates found; failing closed.",
            }

        _, selected_model = selectors[0]
        if selected_model != expected_model:
            return {
                "ok": False,
                "status": "unexpected_antigravity_model",
                "hwnd": target_hwnd,
                "pid": target_pid,
                "expected_model": expected_model,
                "selected_model": selected_model,
                "message": f"Expected Antigravity model '{expected_model}', but found '{selected_model}'.",
            }

        return {
            "ok": True,
            "status": "model_verified",
            "expected_model": expected_model,
            "selected_model": selected_model,
            "window_id": window_id,
        }

    def _snapshot_changed_files(self) -> list[str]:
        res = self._terminal("git status --porcelain", workspace_root=self._workspace_root, timeout_seconds=15)
        if not res.get("ok"):
            return []
        files: list[str] = []
        for line in (res.get("stdout") or "").splitlines():
            if len(line) >= 4:
                path_part = line[3:].strip().strip('"')
                if path_part:
                    files.append(path_part)
        return files

    def _poll_antigravity_response(
        self,
        *,
        hwnd: int,
        pid: int,
        prompt_text: str,
        pre_blocks: list[str],
        inst_hash: str,
        delegated_map: dict[str, Any],
        pre_files: set[str],
        completion_reader: Callable[[], dict[str, Any]] | None = None,
        checkpoint_saver: Callable[[str, dict[str, Any]], None] | None = None,
        heartbeat_fn: Callable[[], None] | None = None,
        state_callback: Callable[[InteractionState, dict[str, Any]], None] | None = None,
        poll_interval_seconds: float = 2.0,
        max_wait_seconds: float = 120.0,
        stabilization_polls: int = 1,
        adaptive_polling: bool = False,
    ) -> dict[str, Any]:
        """Observe Antigravity UI/response until generation completes and stabilizes."""
        deadline = time.monotonic() + max(0.5, float(max_wait_seconds))
        last_candidate = ""
        stable_count = 0
        min_stable = max(1, int(stabilization_polls))
        cur_delay = max(0.05, float(poll_interval_seconds))
        generating_reported = False

        while time.monotonic() <= deadline:
            if heartbeat_fn is not None:
                heartbeat_fn()

            if completion_reader is not None:
                comp = completion_reader()
                if comp.get("ok") and str(comp.get("report") or comp.get("response") or comp.get("message") or "").strip():
                    report_text = str(comp.get("report") or comp.get("response") or comp.get("message")).strip()
                    if state_callback is not None:
                        state_callback(InteractionState.RESPONSE_READY, {"hwnd": hwnd, "pid": pid})
                    post_files = set(self._snapshot_changed_files())
                    newly_changed = sorted(post_files - pre_files) or sorted(post_files)
                    delegated_map[inst_hash] = {
                        "status": "completed",
                        "hwnd": hwnd,
                        "pid": pid,
                        "report": report_text,
                        "files_modified": newly_changed,
                    }
                    if checkpoint_saver is not None:
                        checkpoint_saver("antigravity_completed", delegated_map[inst_hash])
                    if state_callback is not None:
                        state_callback(InteractionState.RESPONSE_COLLECTED, {"hwnd": hwnd, "pid": pid})
                    return {
                        "ok": True,
                        "status": "antigravity_completed",
                        "hwnd": hwnd,
                        "pid": pid,
                        "report": report_text,
                        "response": report_text,
                        "files_modified": newly_changed,
                    }
                if comp.get("status") in ("waiting_user", "antigravity_failed", "response_timeout"):
                    return comp

            state = self._uia.read_transcript_state(hwnd, pid)
            if state.get("ok"):
                is_gen = bool(state.get("is_generating"))
                if is_gen and not generating_reported and state_callback is not None:
                    state_callback(InteractionState.GENERATING, {"hwnd": hwnd, "pid": pid})
                    generating_reported = True
                blocks = [str(b).strip() for b in (state.get("transcript_blocks") or []) if str(b).strip()]
                candidate = ""
                if len(blocks) > len(pre_blocks):
                    new_blocks = [b for b in blocks[len(pre_blocks):] if b != prompt_text]
                    candidate = "\n\n".join(new_blocks).strip()
                elif blocks and blocks != pre_blocks:
                    latest_block = blocks[-1]
                    if prompt_text in latest_block:
                        after_prompt = latest_block.split(prompt_text, 1)[-1].strip()
                        if after_prompt:
                            candidate = after_prompt
                    elif latest_block not in pre_blocks:
                        candidate = latest_block

                if candidate and candidate != prompt_text and not is_gen:
                    if candidate == last_candidate:
                        stable_count += 1
                    else:
                        last_candidate = candidate
                        stable_count = 1
                    if stable_count >= min_stable:
                        if state_callback is not None:
                            state_callback(InteractionState.RESPONSE_READY, {"hwnd": hwnd, "pid": pid})
                        post_files = set(self._snapshot_changed_files())
                        newly_changed = sorted(post_files - pre_files) or sorted(post_files)
                        delegated_map[inst_hash] = {
                            "status": "completed",
                            "hwnd": hwnd,
                            "pid": pid,
                            "report": candidate,
                            "files_modified": newly_changed,
                        }
                        if checkpoint_saver is not None:
                            checkpoint_saver("antigravity_completed", delegated_map[inst_hash])
                        if state_callback is not None:
                            state_callback(InteractionState.RESPONSE_COLLECTED, {"hwnd": hwnd, "pid": pid})
                        return {
                            "ok": True,
                            "status": "antigravity_completed",
                            "hwnd": hwnd,
                            "pid": pid,
                            "report": candidate,
                            "response": candidate,
                            "files_modified": newly_changed,
                        }
                    # Fast re-poll to verify stabilization cleanly
                    self._sleep(min(0.4, cur_delay))
                    continue

            self._sleep(cur_delay)
            if adaptive_polling:
                cur_delay = min(3.0, cur_delay * 1.4)

        delegated_map[inst_hash] = {
            "status": "awaiting_response",
            "hwnd": hwnd,
            "pid": pid,
            "pre_blocks": pre_blocks,
            "submitted_at": time.time(),
        }
        if checkpoint_saver is not None:
            checkpoint_saver("antigravity_response_timeout", delegated_map[inst_hash])
        return {
            "ok": False,
            "status": "response_timeout",
            "hwnd": hwnd,
            "pid": pid,
            "message": "Antigravity prompt was submitted, but response did not complete before timeout. Resume will poll without re-submitting.",
        }

    def delegate_coding_task(
        self,
        *,
        task_id: str,
        instruction: str,
        worker_id: str | None = None,
        preferred_title: str = "",
        target_files: list[str] | None = None,
        checkpoint: dict[str, Any] | None = None,
        completion_reader: Callable[[], dict[str, Any]] | None = None,
        checkpoint_saver: Callable[[str, dict[str, Any]], None] | None = None,
        heartbeat_fn: Callable[[], None] | None = None,
        state_callback: Callable[[InteractionState, dict[str, Any]], None] | None = None,
        allow_launch_if_missing: bool = False,
        poll_interval_seconds: float = 2.0,
        max_wait_seconds: float = 120.0,
        stabilization_polls: int = 1,
        adaptive_polling: bool = False,
        expected_model: str | None = None,
    ) -> dict[str, Any]:
        """Locate existing Antigravity window, verify composer, submit prompt once, and collect actual response."""
        clean_instruction = str(instruction or "").strip()
        if not clean_instruction:
            return {"ok": False, "status": "empty_instruction", "message": "Coding instruction is empty."}
        if len(clean_instruction) > self.MAX_TYPED_CHARS:
            clean_instruction = clean_instruction[: self.MAX_TYPED_CHARS - 24].rstrip() + "\n[truncated to fit limit]"

        ckpt = checkpoint if checkpoint is not None else {}
        delegated_map = ckpt.setdefault("antigravity_delegations", {})
        inst_hash = hashlib.sha256(clean_instruction.encode("utf-8")).hexdigest()
        prior = delegated_map.get(inst_hash)
        claimed_hwnd: int | None = None

        try:
            # Duplicate prevention: never re-submit an already-completed or awaiting prompt
            if isinstance(prior, dict):
                if prior.get("status") == "completed":
                    if state_callback is not None:
                        state_callback(InteractionState.RESPONSE_COLLECTED, {"cached": True})
                    return {
                        "ok": True,
                        "status": "antigravity_completed_cached",
                        "duplicate_prevented": True,
                        "report": prior.get("report", ""),
                        "response": prior.get("report", ""),
                        "files_modified": prior.get("files_modified", []),
                    }
                if prior.get("status") in ("submitted", "awaiting_response") and prior.get("hwnd") and prior.get("pid"):
                    resume_hwnd = int(prior["hwnd"])
                    claim = self._resources.claim_window(resume_hwnd, task_id, worker_id or "antigravity")
                    if not claim.get("ok"):
                        return claim
                    claimed_hwnd = resume_hwnd
                    return {
                        **self._poll_antigravity_response(
                            hwnd=resume_hwnd,
                            pid=int(prior["pid"]),
                            prompt_text=clean_instruction,
                            pre_blocks=list(prior.get("pre_blocks") or []),
                            inst_hash=inst_hash,
                            delegated_map=delegated_map,
                            pre_files=set(self._snapshot_changed_files()),
                            completion_reader=completion_reader,
                            checkpoint_saver=checkpoint_saver,
                            heartbeat_fn=heartbeat_fn,
                            state_callback=state_callback,
                            poll_interval_seconds=poll_interval_seconds,
                            max_wait_seconds=max_wait_seconds,
                            stabilization_polls=stabilization_polls,
                            adaptive_polling=adaptive_polling,
                        ),
                        "duplicate_prevented": True,
                    }

            pre_files = set(self._snapshot_changed_files())
            clean_target_files = [str(p).strip() for p in (target_files or []) if str(p or "").strip()]

            def _dispatch_to_ui() -> dict[str, Any]:
                nonlocal claimed_hwnd
                if state_callback is not None:
                    state_callback(InteractionState.WINDOW_DISCOVERY, {"target_app": "Antigravity"})

                # 1. Discover & activate existing Antigravity window by executable + PID (never launch duplicate)
                act_res = self._activate_antigravity(
                    preferred_title=preferred_title,
                    allow_launch_if_missing=allow_launch_if_missing,
                )
                if not act_res.get("ok"):
                    if checkpoint_saver is not None:
                        checkpoint_saver(act_res.get("status", "antigravity_activation_failed"), act_res)
                    return {
                        "ok": False,
                        "status": act_res.get("status", "foreground_activation_failed"),
                        "message": act_res.get("message") or "Could not locate or activate Antigravity window.",
                        "details": act_res,
                    }

                target_hwnd = int(act_res["hwnd"])
                target_pid = int(act_res["pid"])
                target_image = str(act_res.get("image") or "")
                window_title = str(act_res.get("window_title") or "")

                win_claim = self._resources.claim_window(target_hwnd, task_id, worker_id or "antigravity")
                if not win_claim.get("ok"):
                    return win_claim
                claimed_hwnd = target_hwnd

                if expected_model is not None:
                    model_check = self._verify_expected_model(
                        target_hwnd=target_hwnd,
                        target_pid=target_pid,
                        expected_model=expected_model,
                    )
                    if not model_check.get("ok"):
                        if checkpoint_saver is not None:
                            checkpoint_saver(model_check.get("status", "unexpected_antigravity_model"), model_check)
                        return model_check

                if state_callback is not None:
                    state_callback(InteractionState.WINDOW_READY, {"hwnd": target_hwnd, "pid": target_pid})
                    state_callback(InteractionState.COMPOSER_DISCOVERY, {"hwnd": target_hwnd})

                # 2. Locate and focus the Antigravity chat composer via UIA
                comp_res = self._uia.focus_composer(target_hwnd, target_pid)
                if not comp_res.get("ok"):
                    fail = {
                        "ok": False,
                        "status": "composer_not_found",
                        "hwnd": target_hwnd,
                        "pid": target_pid,
                        "reason": comp_res.get("reason") or comp_res.get("status"),
                        "message": "Antigravity window is active, but the chat/prompt composer could not be found or focused.",
                    }
                    if checkpoint_saver is not None:
                        checkpoint_saver("composer_not_found", fail)
                    return fail

                if state_callback is not None:
                    state_callback(InteractionState.COMPOSER_READY, {"hwnd": target_hwnd, "pid": target_pid})

                # 3. Capture fresh desktop observation bound to this window
                try:
                    obs, _ = self._observe()
                except TypeError:
                    obs, _ = self._observe(task_context=task_id)
                if not obs.get("ok"):
                    return {
                        "ok": False,
                        "status": obs.get("status", "missing_observation"),
                        "message": obs.get("message") or "Could not observe active desktop screen.",
                    }

                active_win = obs.get("active_window") if isinstance(obs.get("active_window"), dict) else {}
                obs_hwnd = obs.get("active_hwnd") or active_win.get("hwnd") or target_hwnd
                obs_pid = obs.get("active_pid") or active_win.get("pid") or target_pid
                obs_img = obs.get("active_image") or active_win.get("image") or target_image
                obs_title = obs.get("active_window_title") or active_win.get("title") or window_title

                if int(obs_hwnd) != target_hwnd or int(obs_pid) != target_pid:
                    return {
                        "ok": False,
                        "status": "window_identity_mismatch",
                        "expected_hwnd": target_hwnd,
                        "observed_hwnd": obs_hwnd,
                        "expected_pid": target_pid,
                        "observed_pid": obs_pid,
                        "message": "Desktop observation did not match the verified Antigravity HWND/PID.",
                    }

                pre_transcript = self._uia.read_transcript_state(target_hwnd, target_pid)
                pre_blocks = list(pre_transcript.get("transcript_blocks") or []) if pre_transcript.get("ok") else []

                # 4. Bind explicit task authorization context and enter exact prompt once
                bound_task_context = {
                    "task_id": task_id,
                    "worker_id": worker_id,
                    "target_app": "Antigravity",
                    "target_hwnd": target_hwnd,
                    "target_pid": target_pid,
                    "target_image": obs_img,
                    "authorized_goal": clean_instruction,
                    "engineering_delegation_authorized": True,
                    "document_writing_authorized": True,
                    "lease_expired": False,
                }

                def _composer_verifier(_root_hwnd: int) -> tuple[bool, str]:
                    return self._uia.verify_composer_focus(target_hwnd, target_pid)

                def _insertion_verifier(expected_text: str) -> tuple[bool, str]:
                    entered = self._uia.read_composer_text(target_hwnd, target_pid)
                    norm_exp = " ".join(expected_text.split())
                    norm_ent = " ".join(entered.split())
                    if not norm_ent:
                        return False, "composer_empty_after_paste"
                    if norm_exp[:80] not in norm_ent and norm_exp not in norm_ent:
                        return False, "composer_text_mismatch"
                    return True, "insertion_verified"

                type_res = self._execute(
                    "type_text",
                    expected_hwnd=target_hwnd,
                    observed_screen_width=obs.get("screen_width"),
                    observed_screen_height=obs.get("screen_height"),
                    text=clean_instruction,
                    task_context=bound_task_context,
                    target_app="Antigravity",
                    active_window_title=obs_title,
                    observed_pid=obs_pid,
                    observed_image=obs_img,
                    observed_package_family=obs.get("active_package_family") or active_win.get("package_family"),
                    is_uwp=bool(obs.get("is_uwp") or active_win.get("is_uwp")),
                    observed_frame_hwnd=obs.get("observed_frame_hwnd"),
                    observed_core_hwnd=obs.get("observed_core_hwnd"),
                    composer_focus_verifier=_composer_verifier,
                    insertion_verifier=_insertion_verifier,
                )
                if not type_res.get("ok"):
                    err_status = type_res.get("status", "typing_rejected")
                    if checkpoint_saver is not None:
                        checkpoint_saver(err_status, {"hwnd": target_hwnd, "pid": target_pid, "error": type_res})
                    return {
                        "ok": False,
                        "status": err_status,
                        "reason": type_res.get("reason", err_status),
                        "hwnd": target_hwnd,
                        "pid": target_pid,
                        "message": type_res.get("message") or "Could not enter coding instruction into Antigravity composer.",
                    }

                if state_callback is not None:
                    state_callback(InteractionState.TEXT_ENTERED, {"hwnd": target_hwnd, "characters": len(clean_instruction)})
                    state_callback(InteractionState.SUBMISSION_PENDING, {"prompt_hash": inst_hash})

                # 5. Save pre-submit checkpoint before dispatching Send
                delegated_map[inst_hash] = {
                    "status": "prepared_typed",
                    "hwnd": target_hwnd,
                    "pid": target_pid,
                    "pre_blocks": pre_blocks,
                }
                if checkpoint_saver is not None:
                    checkpoint_saver("antigravity_prompt_typed", delegated_map[inst_hash])

                # 6. Submit prompt once (prefer UIA Send button invoke; fallback to verified Enter key)
                submit_res = self._uia.submit_composer(target_hwnd, target_pid)
                if not submit_res.get("ok"):
                    submit_res = self._execute(
                        "press_key",
                        expected_hwnd=target_hwnd,
                        observed_screen_width=obs.get("screen_width"),
                        observed_screen_height=obs.get("screen_height"),
                        key="enter",
                    )
                if not submit_res.get("ok"):
                    return {
                        "ok": False,
                        "status": submit_res.get("status", "prompt_submission_unverified"),
                        "hwnd": target_hwnd,
                        "pid": target_pid,
                        "message": submit_res.get("message") or "Could not submit prompt in Antigravity.",
                    }

                # 7. Verify submission actually registered in Antigravity UI before marking submitted
                verified_submitted = False
                for _ in range(4):
                    self._sleep(min(0.6, poll_interval_seconds))
                    cur_comp = self._uia.read_composer_text(target_hwnd, target_pid).strip()
                    t_state = self._uia.read_transcript_state(target_hwnd, target_pid)
                    blocks_now = list(t_state.get("transcript_blocks") or []) if t_state.get("ok") else []
                    is_gen_now = bool(t_state.get("is_generating")) if t_state.get("ok") else False
                    if (
                        not cur_comp
                        or is_gen_now
                        or len(blocks_now) > len(pre_blocks)
                        or blocks_now != pre_blocks
                        or completion_reader is not None
                    ):
                        verified_submitted = True
                        break

                if not verified_submitted:
                    fail_sub = {
                        "ok": False,
                        "status": "prompt_submission_unverified",
                        "hwnd": target_hwnd,
                        "pid": target_pid,
                        "message": "Submit action was dispatched, but Antigravity composer did not clear or start generation.",
                    }
                    if checkpoint_saver is not None:
                        checkpoint_saver("prompt_submission_unverified", fail_sub)
                    return fail_sub

                delegated_map[inst_hash] = {
                    "status": "submitted",
                    "hwnd": target_hwnd,
                    "pid": target_pid,
                    "pre_blocks": pre_blocks,
                    "submitted_at": time.time(),
                }
                if checkpoint_saver is not None:
                    checkpoint_saver("antigravity_prompt_submitted", delegated_map[inst_hash])
                if state_callback is not None:
                    state_callback(InteractionState.SUBMITTED, {"hwnd": target_hwnd, "prompt_hash": inst_hash})

                return {
                    "ok": True,
                    "status": "submitted",
                    "hwnd": target_hwnd,
                    "pid": target_pid,
                    "pre_blocks": pre_blocks,
                }

            if clean_target_files:
                with MultiProjectFileSidecarLock(self._workspace_root, clean_target_files, timeout=3.0):
                    dispatch_res = _dispatch_to_ui()
            else:
                dispatch_res = _dispatch_to_ui()

            if not dispatch_res.get("ok"):
                return dispatch_res

            return self._poll_antigravity_response(
                hwnd=int(dispatch_res["hwnd"]),
                pid=int(dispatch_res["pid"]),
                prompt_text=clean_instruction,
                pre_blocks=list(dispatch_res.get("pre_blocks") or []),
                inst_hash=inst_hash,
                delegated_map=delegated_map,
                pre_files=pre_files,
                completion_reader=completion_reader,
                checkpoint_saver=checkpoint_saver,
                heartbeat_fn=heartbeat_fn,
                state_callback=state_callback,
                poll_interval_seconds=poll_interval_seconds,
                max_wait_seconds=max_wait_seconds,
                stabilization_polls=stabilization_polls,
                adaptive_polling=adaptive_polling,
            )
        finally:
            if isinstance(claimed_hwnd, int):
                self._resources.release_window(claimed_hwnd, task_id)


# =============================================================================
# 4B. UNIVERSAL AUTONOMOUS UI CONTROLLER & INTERACTION INTELLIGENCE
# =============================================================================


class UniversalUIController:
    """Unified autonomous UI controller across Desktop UIA, Browser DOM & Screen Observation.

    Enforces:
    - Interactive Windows session verification (WinSta0\\Default) before desktop access
    - Priority targeting: UI Automation -> Connected Browser DOM -> Fresh Screenshot fallback
    - Explicit 16-state InteractionState progression + Section 8 canonical diagnostic statuses
    - Mutual exclusion over browser tabs and desktop windows via ResourceOwnershipRegistry
    - Exactly-once prompt submission, 2-poll stabilization, and checkpointed recovery
    """

    SUPPORTED_BROWSER_TARGETS = frozenset({"chrome", "google chrome", "chatgpt", "chatgpt web", "brave"})

    def __init__(
        self,
        *,
        chatgpt_delegate: ChatGPTWebDelegate | None = None,
        antigravity_delegate: AntigravityDelegate | None = None,
        resource_registry: ResourceOwnershipRegistry | None = None,
        interactive_checker: Callable[[], dict[str, Any]] | None = None,
        desktop_discoverer: Callable[..., dict[str, Any]] | None = None,
        ui_adapter: Any = None,
        uia_inspector: UniversalUIAInspector | None = None,
        agent_desktop_driver: AgentDesktopDriver | None = None,
        ufo_adapter: MicrosoftUFOAdapter | None = None,
        capability_router: CapabilityRouter | None = None,
        app_catalog: UniversalAppCatalog | None = None,
        pattern_memory: UIPatternMemory | None = None,
        browser_controller: Callable[..., dict[str, Any]] | None = None,
        screen_observer: Callable[..., tuple[dict[str, Any], bytes]] | None = None,
        desktop_executor: Callable[..., dict[str, Any]] | None = None,
        stabilization_polls: int = 2,
    ) -> None:
        self._resources = resource_registry or GLOBAL_RESOURCE_REGISTRY
        self._browser = browser_controller or connected_browser_control.control_connected_browser
        self._chatgpt = chatgpt_delegate or ChatGPTWebDelegate(browser_controller=self._browser, tab_registry=self._resources)
        self.agent_desktop = agent_desktop_driver or AgentDesktopDriver()
        self._antigravity = antigravity_delegate or AntigravityDelegate(
            resource_registry=self._resources,
            agent_desktop_driver=self.agent_desktop,
        )
        if getattr(self._antigravity, "_agent_desktop", None) is None:
            self._antigravity._agent_desktop = self.agent_desktop
        self._interactive_checker = interactive_checker or desktop_apps.check_interactive_desktop_access
        self._discover_app = desktop_discoverer or desktop_apps.discover_and_activate_application
        self._uia = ui_adapter or self._antigravity._uia
        self.inspector = uia_inspector or UniversalUIAInspector()
        self.ufo_adapter = ufo_adapter or MicrosoftUFOAdapter()
        self.capability_router = capability_router or CapabilityRouter(ufo_adapter=self.ufo_adapter)
        self.app_catalog = app_catalog or UniversalAppCatalog(
            interactive_checker=self._interactive_checker,
            driver=self.agent_desktop,
            ufo_adapter=self.ufo_adapter,
            router=self.capability_router,
        )
        self.pattern_memory = pattern_memory or UIPatternMemory()
        from reliability_engine import PromptInjectionDefense

        self.defense = PromptInjectionDefense()
        self._observe = screen_observer or desktop_control.capture_desktop_frame
        self._execute = desktop_executor or desktop_control.execute_desktop_action
        self._stabilization_polls = max(1, int(stabilization_polls))

    @staticmethod
    def _record_state(history: list[dict[str, Any]], state: InteractionState, detail: dict[str, Any] | None = None) -> None:
        history.append({
            "state": state.value,
            "timestamp": time.time(),
            "detail": detail or {},
        })

    def interact_prompt(
        self,
        *,
        task_id: str,
        application: str,
        prompt: str,
        worker_id: str | None = None,
        preferred_title: str = "",
        preferred_tab_id: int | None = None,
        target_files: list[str] | None = None,
        checkpoint: dict[str, Any] | None = None,
        checkpoint_saver: Callable[[str, dict[str, Any]], None] | None = None,
        heartbeat_fn: Callable[[], None] | None = None,
        completion_reader: Callable[[], dict[str, Any]] | None = None,
        allow_launch_if_missing: bool = False,
        poll_interval_seconds: float = 1.5,
        max_wait_seconds: float = 90.0,
    ) -> dict[str, Any]:
        """Autonomously discover UI, enter & submit prompt once, wait & stabilize, and collect response."""
        app_clean = str(application or "").strip()
        app_norm = desktop_apps.normalize_name(app_clean)
        ckpt = checkpoint if checkpoint is not None else {}
        state_history: list[dict[str, Any]] = ckpt.setdefault("ui_state_history", [])
        prompt_hash = hashlib.sha256(str(prompt or "").strip().encode("utf-8")).hexdigest() if str(prompt or "").strip() else ""

        def _on_state(st: InteractionState, meta: dict[str, Any]) -> None:
            self._record_state(state_history, st, meta)
            ckpt["current_ui_state"] = st.value

        # Path 1: Connected Browser DOM (ChatGPT / Chrome / Brave)
        if app_norm in self.SUPPORTED_BROWSER_TARGETS or "chatgpt" in app_norm:
            _on_state(InteractionState.WINDOW_DISCOVERY, {"application": app_clean, "channel": "connected_browser_dom"})
            res = self._chatgpt.submit_and_read(
                task_id=task_id,
                prompt=prompt,
                worker_id=worker_id or "universal_ui",
                checkpoint=ckpt,
                preferred_tab_id=preferred_tab_id,
                poll_interval_seconds=poll_interval_seconds,
                max_wait_seconds=max_wait_seconds,
                stabilization_polls=self._stabilization_polls,
                adaptive_polling=True,
                heartbeat_fn=heartbeat_fn,
            )
            if res.get("ok"):
                inj = self.defense.inspect_untrusted_input(
                    source=app_clean,
                    content=str(res.get("response") or ""),
                    requested_paths=target_files,
                )
                if not inj.get("ok"):
                    _on_state(InteractionState.FAILED, {"diagnostic_status": "security_blocked", "reasons": inj.get("reasons")})
                    return {
                        "ok": False,
                        "status": "prompt_injection_blocked",
                        "diagnostic_status": "user_intervention_required",
                        "interaction_state": InteractionState.FAILED.value,
                        "security_decision": inj,
                        "tabId": res.get("tabId"),
                        "message": "Untrusted external response triggered prompt-injection / credential protection.",
                        "state_history": list(state_history),
                    }
                _on_state(InteractionState.RESPONSE_COLLECTED, {"tabId": res.get("tabId"), "prompt_hash": prompt_hash})
                _on_state(InteractionState.COMPLETED, {"application": app_clean})
                return {
                    **res,
                    "untrusted_wrapped_response": inj["wrapped_data"],
                    "interaction_state": InteractionState.COMPLETED.value,
                    "diagnostic_status": "ok",
                    "prompt_hash": prompt_hash,
                    "state_history": list(state_history),
                }
            diag = to_diagnostic_status(res.get("status", ""), fallback="response_collection_failed")
            st = InteractionState.WAITING_USER if diag == "user_intervention_required" else (
                InteractionState.RECOVERABLE_ERROR if diag == "generation_timeout" else InteractionState.FAILED
            )
            _on_state(st, {"diagnostic_status": diag, "raw_status": res.get("status")})
            return {
                **res,
                "interaction_state": st.value,
                "diagnostic_status": diag,
                "prompt_hash": prompt_hash,
                "state_history": list(state_history),
            }

        # Path 2: Desktop Applications (verify interactive session FIRST!)
        session_check = self._interactive_checker()
        if not session_check.get("ok"):
            _on_state(InteractionState.WAITING_USER, session_check)
            return {
                "ok": False,
                "status": session_check.get("status", "isolated_desktop_session"),
                "diagnostic_status": "user_intervention_required",
                "interaction_state": InteractionState.WAITING_USER.value,
                "session_diagnostics": session_check,
                "message": session_check.get("message") or "Interactive Windows desktop session is unavailable.",
                "state_history": list(state_history),
            }

        # Antigravity dedicated UIA + guarded typing + response collection lifecycle
        if app_norm == "antigravity":
            res = self._antigravity.delegate_coding_task(
                task_id=task_id,
                worker_id=worker_id,
                preferred_title=preferred_title,
                instruction=prompt,
                target_files=target_files,
                checkpoint=ckpt,
                completion_reader=completion_reader,
                checkpoint_saver=checkpoint_saver,
                heartbeat_fn=heartbeat_fn,
                state_callback=_on_state,
                allow_launch_if_missing=allow_launch_if_missing,
                poll_interval_seconds=poll_interval_seconds,
                max_wait_seconds=max_wait_seconds,
                stabilization_polls=self._stabilization_polls,
                adaptive_polling=True,
                expected_model=AntigravityDelegate.EXPECTED_HYDROGEN_MODEL,
            )
            if res.get("ok"):
                inj = self.defense.inspect_untrusted_input(
                    source="antigravity_ui",
                    content=str(res.get("report") or res.get("response") or ""),
                    requested_paths=list(res.get("files_modified") or target_files or []),
                )
                if not inj.get("ok"):
                    _on_state(InteractionState.FAILED, {"diagnostic_status": "security_blocked", "reasons": inj.get("reasons")})
                    return {
                        "ok": False,
                        "status": "prompt_injection_blocked",
                        "diagnostic_status": "user_intervention_required",
                        "interaction_state": InteractionState.FAILED.value,
                        "security_decision": inj,
                        "hwnd": res.get("hwnd"),
                        "pid": res.get("pid"),
                        "message": "Untrusted Antigravity output triggered prompt-injection / security protection.",
                        "state_history": list(state_history),
                    }
                _on_state(InteractionState.COMPLETED, {"hwnd": res.get("hwnd"), "pid": res.get("pid")})
                return {
                    **res,
                    "untrusted_wrapped_report": inj["wrapped_data"],
                    "interaction_state": InteractionState.COMPLETED.value,
                    "diagnostic_status": "ok",
                    "prompt_hash": prompt_hash,
                    "state_history": list(state_history),
                }
            diag = to_diagnostic_status(res.get("status", ""), fallback="response_collection_failed")
            st = InteractionState.WAITING_USER if diag == "user_intervention_required" else (
                InteractionState.RECOVERABLE_ERROR if diag == "generation_timeout" else InteractionState.FAILED
            )
            _on_state(st, {"diagnostic_status": diag, "raw_status": res.get("status")})
            return {
                **res,
                "interaction_state": st.value,
                "diagnostic_status": diag,
                "prompt_hash": prompt_hash,
                "state_history": list(state_history),
            }

        # Generic Desktop Applications (e.g. IntelliJ IDEA, VS Code, Notepad, etc.)
        _on_state(InteractionState.WINDOW_DISCOVERY, {"application": app_clean})
        act = self._discover_app(
            app_clean,
            preferred_title=preferred_title,
            allow_launch_if_missing=allow_launch_if_missing,
            interactive_checker=self._interactive_checker,
        )
        if not act.get("ok"):
            diag = to_diagnostic_status(act.get("status", ""), fallback="window_not_found")
            st = InteractionState.APP_NOT_RUNNING if diag == "application_not_found" else (
                InteractionState.WAITING_USER if diag == "user_intervention_required" else InteractionState.FAILED
            )
            _on_state(st, {"diagnostic_status": diag})
            return {
                "ok": False,
                "status": act.get("status", diag),
                "diagnostic_status": diag,
                "interaction_state": st.value,
                "message": act.get("message") or f"Could not discover or activate {app_clean}.",
                "state_history": list(state_history),
            }

        target_hwnd = int(act["hwnd"])
        target_pid = int(act["pid"])
        target_image = str(act.get("image") or "")
        win_title = str(act.get("window_title") or "")

        claim = self._resources.claim_window(target_hwnd, task_id, worker_id or "universal_ui")
        if not claim.get("ok"):
            return {**claim, "diagnostic_status": "user_intervention_required", "interaction_state": InteractionState.RECOVERABLE_ERROR.value}

        try:
            _on_state(InteractionState.WINDOW_READY, {"hwnd": target_hwnd, "pid": target_pid})
            _on_state(InteractionState.COMPOSER_DISCOVERY, {"hwnd": target_hwnd})

            comp = self._uia.focus_composer(target_hwnd, target_pid)
            if not comp.get("ok"):
                _on_state(InteractionState.FAILED, {"diagnostic_status": "composer_not_found"})
                return {
                    "ok": False,
                    "status": "composer_not_found",
                    "diagnostic_status": "composer_not_found",
                    "interaction_state": InteractionState.FAILED.value,
                    "hwnd": target_hwnd,
                    "pid": target_pid,
                    "message": f"No editable composer control found in {app_clean}.",
                    "state_history": list(state_history),
                }

            _on_state(InteractionState.COMPOSER_READY, {"hwnd": target_hwnd})
            obs, _ = self._observe()
            bound_ctx = {
                "task_id": task_id,
                "worker_id": worker_id,
                "target_app": app_clean,
                "target_hwnd": target_hwnd,
                "target_pid": target_pid,
                "authorized_goal": str(prompt or "").strip(),
                "document_writing_authorized": True,
                "lease_expired": False,
            }
            type_res = self._execute(
                "type_text",
                expected_hwnd=target_hwnd,
                observed_screen_width=obs.get("screen_width"),
                observed_screen_height=obs.get("screen_height"),
                text=str(prompt or "").strip(),
                task_context=bound_ctx,
                target_app=app_clean,
                active_window_title=win_title,
                observed_pid=target_pid,
                observed_image=target_image,
                composer_focus_verifier=lambda _h: self._uia.verify_composer_focus(target_hwnd, target_pid),
                insertion_verifier=lambda exp: (
                    bool(exp.strip() in self._uia.read_composer_text(target_hwnd, target_pid)),
                    "insertion_verified",
                ),
            )
            if not type_res.get("ok"):
                diag = to_diagnostic_status(type_res.get("status", "typing_rejected"), fallback="typing_rejected")
                _on_state(InteractionState.FAILED, {"diagnostic_status": diag})
                return {
                    **type_res,
                    "diagnostic_status": diag,
                    "interaction_state": InteractionState.FAILED.value,
                    "state_history": list(state_history),
                }

            _on_state(InteractionState.TEXT_ENTERED, {"hwnd": target_hwnd})
            _on_state(InteractionState.COMPLETED, {"hwnd": target_hwnd})
            return {
                "ok": True,
                "status": "completed",
                "diagnostic_status": "ok",
                "interaction_state": InteractionState.COMPLETED.value,
                "hwnd": target_hwnd,
                "pid": target_pid,
                "state_history": list(state_history),
            }
        finally:
            self._resources.release_window(target_hwnd, task_id)

    def discover_ui(
        self,
        *,
        application: str,
        control_intent: str = "",
        category: str = "",
        hwnd: int | None = None,
        pid: int | None = None,
        tab_id: int | None = None,
        app_version: str = "",
        allow_screenshot_fallback: bool = False,
    ) -> dict[str, Any]:
        """Zero-training discovery hierarchy: UIPatternMemory -> UIA/Browser DOM -> Metadata -> Screenshot."""
        app_norm = desktop_apps.normalize_name(application)
        intent_key = str(control_intent or category or "general_ui").strip()
        is_browser = app_norm in self.SUPPORTED_BROWSER_TARGETS or "chatgpt" in app_norm or tab_id is not None

        saved = self.pattern_memory.lookup(application, intent_key, app_version=app_version)
        tier_used = "fresh_discovery"
        pattern_invalidated = False

        if is_browser:
            dom_res = self._browser(
                "Chrome" if app_norm != "brave" else "Brave",
                "DISCOVER_UI",
                {
                    **({"tabId": int(tab_id)} if isinstance(tab_id, int) else {}),
                    **({"roleFilter": category} if category else {}),
                },
            )
            elements = list(dom_res.get("elements") or []) if dom_res.get("ok") else []
            if not elements:
                page = self._browser(
                    "Chrome" if app_norm != "brave" else "Brave",
                    "READ_PAGE_CONTENT",
                    {"tabId": int(tab_id)} if isinstance(tab_id, int) else {},
                )
                controls = page.get("controls") if isinstance(page.get("controls"), dict) else {}
                if controls.get("composerDetected"):
                    elements.append({"category": "composer", "role": "textbox", "label": controls.get("composerLabel", "")})
                if controls.get("sendButtonDetected"):
                    elements.append({"category": "button", "role": "button", "label": controls.get("sendButtonLabel", "")})

            matched = self._match_structural_elements(elements, saved_pattern=saved, query=control_intent, category=category)
            if saved and not matched["pattern_matched"]:
                self.pattern_memory.mark_stale(application, intent_key, reason="dom_selector_changed")
                pattern_invalidated = True
            elif saved and matched["pattern_matched"]:
                tier_used = "saved_pattern_dom"

            if matched["ambiguous"]:
                return {
                    "ok": False,
                    "status": "ambiguous_target",
                    "diagnostic_status": "composer_not_found",
                    "tier": tier_used,
                    "pattern_invalidated": pattern_invalidated,
                    "candidates": matched["candidates"],
                    "message": f"Multiple ambiguous controls match '{intent_key}'; refusing to guess.",
                }

            chosen = matched["best"]
            if chosen:
                origin = urlsplit(str(dom_res.get("url") or "")).netloc or application
                return {
                    "ok": True,
                    "status": "ui_discovered",
                    "tier": tier_used if tier_used != "fresh_discovery" else "browser_dom_api",
                    "app_identity": origin,
                    "pattern_invalidated": pattern_invalidated,
                    "element": chosen,
                    "elements": elements,
                }

        # Primary Windows UI Automation Driver: Vercel agent-desktop (snapshot-scoped @refs)
        if self.agent_desktop is not None and self.agent_desktop.is_available():
            if control_intent or category:
                ad_find = self.agent_desktop.find_elements(
                    app=application,
                    window_id=str(hwnd) if hwnd else None,
                    role=category if category else None,
                    name=control_intent if control_intent else None,
                )
                if ad_find.get("error_code") == "AMBIGUOUS_TARGET" or ad_find.get("status") == "ambiguous_target":
                    return {
                        **ad_find,
                        "tier": "agent_desktop_uia",
                        "pattern_invalidated": pattern_invalidated,
                    }
                if ad_find.get("ok") and ad_find.get("matches"):
                    el0 = ad_find["matches"][0]
                    return {
                        "ok": True,
                        "status": "ui_discovered",
                        "tier": "agent_desktop_uia",
                        "app_identity": application,
                        "snapshot_id": ad_find.get("snapshot_id"),
                        "ref": el0.get("ref_id"),
                        "element": el0,
                        "elements": ad_find["matches"],
                        "pattern_invalidated": pattern_invalidated,
                    }

            ad_snap = self.agent_desktop.snapshot(
                app=application,
                window_id=str(hwnd) if hwnd else None,
            )
            if ad_snap.get("ok") and ad_snap.get("elements"):
                matched = self._match_structural_elements(
                    list(ad_snap["elements"]),
                    saved_pattern=saved,
                    query=control_intent,
                    category=category,
                )
                if matched["ambiguous"]:
                    return {
                        "ok": False,
                        "status": "ambiguous_target",
                        "diagnostic_status": "composer_not_found",
                        "tier": "agent_desktop_uia",
                        "snapshot_id": ad_snap.get("snapshot_id"),
                        "candidates": matched["candidates"],
                        "pattern_invalidated": pattern_invalidated,
                        "message": f"Ambiguous controls match '{intent_key}' in agent-desktop snapshot.",
                    }
                if matched["best"]:
                    return {
                        "ok": True,
                        "status": "ui_discovered",
                        "tier": "agent_desktop_uia",
                        "app_identity": application,
                        "snapshot_id": ad_snap.get("snapshot_id"),
                        "ref": matched["best"].get("ref_id"),
                        "element": matched["best"],
                        "elements": ad_snap["elements"],
                        "pattern_invalidated": pattern_invalidated,
                    }

        # Fallback Desktop UI Automation discovery (UniversalUIAInspector)
        if hwnd and pid:
            uia_res = self.inspector.discover_elements(hwnd, pid, category=category, query=control_intent)
            elements = list(uia_res.get("elements") or []) if uia_res.get("ok") else []
            matched = self._match_structural_elements(elements, saved_pattern=saved, query=control_intent, category=category)
            if saved and not matched["pattern_matched"]:
                self.pattern_memory.mark_stale(application, intent_key, reason="uia_control_changed")
                pattern_invalidated = True
            elif saved and matched["pattern_matched"]:
                tier_used = "saved_pattern_uia"

            if matched["ambiguous"]:
                return {
                    "ok": False,
                    "status": "ambiguous_target",
                    "diagnostic_status": "composer_not_found",
                    "tier": tier_used,
                    "pattern_invalidated": pattern_invalidated,
                    "candidates": matched["candidates"],
                    "message": f"Ambiguous UIA controls match '{intent_key}'; refusing to guess.",
                }
            if matched["best"]:
                return {
                    "ok": True,
                    "status": "ui_discovered",
                    "tier": tier_used if tier_used != "fresh_discovery" else "windows_uia",
                    "app_identity": application,
                    "pattern_invalidated": pattern_invalidated,
                    "element": matched["best"],
                    "elements": elements,
                }

        # Targeted screenshot + optional UFO hybrid visual grounding fallback only when explicitly permitted
        if allow_screenshot_fallback:
            obs, frame_bytes = self._observe()
            if obs.get("ok"):
                if self.ufo_adapter is not None and self.ufo_adapter.visual_fallback.is_configured():
                    hybrid = self.ufo_adapter.discover_hybrid_controls(
                        application=application,
                        uia_elements=[],
                        observation=obs,
                        frame_bytes=frame_bytes or b"",
                        query=control_intent,
                        category=category,
                    )
                    if hybrid.get("ok") and hybrid.get("best"):
                        return {
                            "ok": True,
                            "status": "ui_discovered",
                            "tier": "microsoft_ufo_hybrid",
                            "app_identity": application,
                            "pattern_invalidated": pattern_invalidated,
                            "element": hybrid["best"],
                            "elements": hybrid["elements"],
                            "observation": obs,
                        }
                return {
                    "ok": True,
                    "status": "screenshot_fallback_ready",
                    "tier": "screenshot_observation",
                    "app_identity": application,
                    "pattern_invalidated": pattern_invalidated,
                    "observation": obs,
                    "elements": [],
                }

        return {
            "ok": False,
            "status": "control_not_found",
            "diagnostic_status": "composer_not_found" if category in ("composer", "search") else "send_control_not_found",
            "pattern_invalidated": pattern_invalidated,
            "message": f"No matching UI control '{intent_key}' discovered in {application}.",
        }

    @staticmethod
    def _match_structural_elements(
        elements: list[dict[str, Any]],
        *,
        saved_pattern: dict[str, Any] | None,
        query: str,
        category: str,
    ) -> dict[str, Any]:
        """Rank structural UI elements by saved fingerprint, category, and query without ambiguity."""
        if not elements:
            return {"best": None, "candidates": [], "ambiguous": False, "pattern_matched": False}

        saved_role = ""
        saved_id = ""
        if saved_pattern:
            ar = saved_pattern.get("accessibility_role") or {}
            df = saved_pattern.get("dom_fingerprint") or {}
            saved_role = str(ar.get("role") or df.get("role") or "").casefold()
            saved_id = str(ar.get("automation_id") or df.get("id") or df.get("testId") or "").casefold()

        q_cf = str(query or "").strip().casefold()
        cat_cf = str(category or "").strip().casefold()
        scored: list[tuple[int, bool, dict[str, Any]]] = []

        for el in elements:
            el_role = str(el.get("role") or "").casefold()
            el_cat = str(el.get("category") or "").casefold()
            el_id = str(el.get("automation_id") or el.get("id") or el.get("testId") or "").casefold()
            el_label = str(el.get("label") or el.get("name") or "").casefold()

            score = 0
            pat_hit = False
            if saved_id and el_id and el_id == saved_id:
                score += 100
                pat_hit = True
            elif saved_role and el_role and el_role == saved_role and (not q_cf or q_cf in el_label):
                score += 60
                pat_hit = True

            if cat_cf and el_cat == cat_cf:
                score += 30
            if q_cf:
                if el_label == q_cf or el_id == q_cf:
                    score += 50
                elif q_cf in el_label or q_cf in el_id:
                    score += 25
            elif not cat_cf:
                score += 10

            if score > 0:
                scored.append((score, pat_hit, el))

        if not scored:
            return {"best": None, "candidates": [], "ambiguous": False, "pattern_matched": False}

        scored.sort(key=lambda t: t[0], reverse=True)
        top_score, top_pat_hit, top_el = scored[0]
        ties = [s[2] for s in scored if s[0] == top_score]
        if q_cf and len(ties) > 1 and top_score < 80:
            # Ambiguous exact-tie when neither unique ID nor saved fingerprint disambiguates
            return {"best": None, "candidates": ties[:5], "ambiguous": True, "pattern_matched": top_pat_hit}
        return {"best": top_el, "candidates": [s[2] for s in scored[:5]], "ambiguous": False, "pattern_matched": top_pat_hit}

    def perform_operation(
        self,
        *,
        task_id: str,
        application: str,
        operation: str,
        target: str = "",
        value: str = "",
        category: str = "",
        tab_id: int | None = None,
        worker_id: str | None = None,
        user_approved: bool = False,
        preferred_title: str = "",
        allow_launch_if_missing: bool = False,
        ref: str | None = None,
        property_name: str = "value",
        direction: str = "down",
        amount: int = 3,
        x: int | None = None,
        y: int | None = None,
    ) -> dict[str, Any]:
        """Execute a universal UI operation (discover, inspect_ui, read_state, read_value, click, set_value, fill_form, expand, collapse, select_option, scroll, search, switch_tab) with self-adaptation."""
        op_norm = str(operation or "").strip().casefold()
        app_norm = desktop_apps.normalize_name(application)
        is_browser = app_norm in self.SUPPORTED_BROWSER_TARGETS or "chrome" in app_norm or "brave" in app_norm or tab_id is not None

        if is_browser:
            self.capability_router.plan_route(
                application=application,
                operation=op_norm,
                is_browser=True,
                tab_id=tab_id,
            )
            bname = "Brave" if app_norm == "brave" else "Chrome"
            if tab_id is not None:
                claim = self._resources.claim_tab(tab_id, task_id, worker_id or "universal_ui")
                if not claim.get("ok"):
                    return {**claim, "diagnostic_status": "user_intervention_required"}
            try:
                if op_norm in ("read_state", "read"):
                    dom_page = self._browser(bname, "READ_PAGE_CONTENT", {"tabId": tab_id} if tab_id else {})
                    if dom_page.get("ok"):
                        inj = self.defense.inspect_untrusted_input(
                            source=f"browser_dom:{bname.lower()}",
                            content=str(dom_page.get("visibleText") or ""),
                        )
                        if not inj.get("ok"):
                            return {
                                "ok": False,
                                "status": "prompt_injection_blocked",
                                "diagnostic_status": "user_intervention_required",
                                "security_decision": inj,
                                "tabId": tab_id,
                                "message": "Browser DOM content triggered prompt-injection / exfiltration protection.",
                            }
                        dom_page = {**dom_page, "untrusted_wrapped_text": inj["wrapped_data"]}
                    return dom_page
                if op_norm == "switch_tab":
                    return self._browser(bname, "FOCUS_TAB", {"tabId": tab_id} if tab_id else {})
                if op_norm == "scroll":
                    return self._browser(bname, "SCROLL", {**({"tabId": tab_id} if tab_id else {}), "amount": int(value or 300)})
                if op_norm in ("select_dropdown", "select_option"):
                    res = self._browser(
                        bname,
                        "SELECT_OPTION",
                        {**({"tabId": tab_id} if tab_id else {}), "target": target, "value": value, "userApproved": user_approved},
                    )
                elif op_norm in ("fill_form", "type_text", "search"):
                    res = self._browser(
                        bname,
                        "TYPE",
                        {**({"tabId": tab_id} if tab_id else {}), "target": target or "search", "text": value},
                    )
                elif op_norm in ("click", "select_menu"):
                    res = self._browser(
                        bname,
                        "CLICK",
                        {**({"tabId": tab_id} if tab_id else {}), "text": target, "userApproved": user_approved},
                    )
                elif op_norm == "navigate":
                    res = self._browser(bname, "NAVIGATE", {**({"tabId": tab_id} if tab_id else {}), "url": value or target})
                else:
                    return {"ok": False, "status": "unsupported_operation", "operation": operation}

                if not res.get("ok") and op_norm in ("click", "select_menu", "select_dropdown", "fill_form", "type_text"):
                    # Invalidate any stale saved DOM pattern and rediscover before failing
                    self.pattern_memory.mark_stale(application, target or op_norm, reason=str(res.get("status") or "control_changed"))
                    disc = self.discover_ui(application=application, control_intent=target, category=category, tab_id=tab_id)
                    if disc.get("ok") and disc.get("element"):
                        el = disc["element"]
                        rediscovered_target = str(el.get("label") or el.get("id") or el.get("testId") or target).strip()
                        if rediscovered_target and rediscovered_target != target:
                            if op_norm in ("click", "select_menu"):
                                res = self._browser(
                                    bname,
                                    "CLICK",
                                    {**({"tabId": tab_id} if tab_id else {}), "text": rediscovered_target, "userApproved": user_approved},
                                )
                            elif op_norm in ("fill_form", "type_text", "search"):
                                res = self._browser(
                                    bname,
                                    "TYPE",
                                    {**({"tabId": tab_id} if tab_id else {}), "target": rediscovered_target, "text": value},
                                )

                if res.get("ok") and (target or category):
                    self.pattern_memory.record_success(
                        app_identity=application,
                        control_intent=target or category or op_norm,
                        interaction_method=f"browser_dom_{op_norm}",
                        verification_evidence={"status": res.get("status", "ok"), "tabId": tab_id},
                        dom_fingerprint={"role": category or op_norm, "target_hint": target[:80]},
                    )
                return res
            finally:
                if tab_id is not None:
                    self._resources.release_tab(tab_id, task_id)

        # Desktop application path
        session_check = self._interactive_checker()
        if not session_check.get("ok"):
            return {
                "ok": False,
                "status": session_check.get("status", "isolated_desktop_session"),
                "diagnostic_status": "user_intervention_required",
                "message": session_check.get("message") or "Interactive desktop session unavailable.",
            }

        act = self._discover_app(
            application,
            preferred_title=preferred_title,
            allow_launch_if_missing=allow_launch_if_missing,
            interactive_checker=self._interactive_checker,
        )
        if not act.get("ok"):
            return {**act, "diagnostic_status": to_diagnostic_status(act.get("status", ""), fallback="window_not_found")}

        target_hwnd = int(act["hwnd"])
        target_pid = int(act["pid"])
        app_ver = str(act.get("app_version") or "")
        claim = self._resources.claim_window(target_hwnd, task_id, worker_id or "universal_ui")
        if not claim.get("ok"):
            return {**claim, "diagnostic_status": "user_intervention_required"}

        try:
            route = self.capability_router.plan_route(
                application=application,
                operation=op_norm,
                is_browser=False,
                hwnd=target_hwnd,
                agent_desktop_available=bool(self.agent_desktop is not None and self.agent_desktop.is_available()),
                ufo_adapter=self.ufo_adapter,
                allow_visual_fallback=(x is not None and y is not None),
            )

            if op_norm in ("activate", "switch_window"):
                return {"ok": True, "status": "window_activated", "hwnd": target_hwnd, "pid": target_pid, "route": route.to_dict()}

            if route.selected_driver == DRIVER_UFO_COM and self.ufo_adapter is not None:
                with self.capability_router.driver_session(target_hwnd, DRIVER_UFO_COM, task_id) as lease:
                    if not lease.get("ok"):
                        return {**lease, "diagnostic_status": "user_intervention_required"}
                    com_res = self.ufo_adapter.execute_com_operation(
                        application=application,
                        operation=op_norm,
                        params={"target": target, "value": value, "category": category},
                    )
                    if com_res.get("ok"):
                        return {**com_res, "hwnd": target_hwnd, "pid": target_pid, "route": route.to_dict()}

            if op_norm == "inspect_ui" and self.agent_desktop is not None and self.agent_desktop.is_available():
                with self.capability_router.driver_session(target_hwnd, DRIVER_AGENT_DESKTOP, task_id) as lease:
                    if not lease.get("ok"):
                        return {**lease, "diagnostic_status": "user_intervention_required"}
                    snap = self.agent_desktop.snapshot(app=application, window_id=str(target_hwnd))
                    if snap.get("ok"):
                        return {**snap, "driver": DRIVER_AGENT_DESKTOP, "hwnd": target_hwnd, "pid": target_pid, "route": route.to_dict()}

            if op_norm in ("read_state", "inspect_ui"):
                with self.capability_router.driver_session(target_hwnd, DRIVER_WINDOWS_UIA, task_id) as lease:
                    if not lease.get("ok"):
                        return {**lease, "diagnostic_status": "user_intervention_required"}
                    uia_res = self.inspector.discover_elements(target_hwnd, target_pid, category=category, query=target)
                    return {**uia_res, "hwnd": target_hwnd, "pid": target_pid, "route": route.to_dict()}

            ad_supported_ops = (
                "click",
                "select_menu",
                "select_dropdown",
                "select_option",
                "select",
                "toggle",
                "fill_form",
                "search",
                "set_value",
                "expand",
                "collapse",
                "scroll",
                "read_value",
            )
            if op_norm in ad_supported_ops:
                # Priority 1: Vercel Agent Desktop native accessibility ref execution + fresh post-action snapshot
                if self.agent_desktop is not None and self.agent_desktop.is_available():
                    with self.capability_router.driver_session(target_hwnd, DRIVER_AGENT_DESKTOP, task_id) as lease:
                        if not lease.get("ok"):
                            return {**lease, "diagnostic_status": "user_intervention_required"}
                        target_ref = ref
                        if not target_ref:
                            ad_disc = self.discover_ui(
                                application=application,
                                control_intent=target,
                                category=category or ("composer" if op_norm in ("fill_form", "search", "set_value") else ""),
                                hwnd=target_hwnd,
                                pid=target_pid,
                                app_version=app_ver,
                            )
                            if ad_disc.get("status") == "ambiguous_target":
                                return ad_disc
                            if ad_disc.get("ok") and ad_disc.get("tier") == "agent_desktop_uia":
                                target_ref = ad_disc.get("ref")

                        if target_ref:
                            started = time.perf_counter()
                            ad_res, used_recovery = self._execute_agent_desktop_op(
                                op_norm=op_norm,
                                target_ref=target_ref,
                                application=application,
                                target_hwnd=target_hwnd,
                                target=target,
                                value=value,
                                category=category,
                                property_name=property_name,
                                direction=direction,
                                amount=amount,
                            )
                            elapsed_ms = (time.perf_counter() - started) * 1000.0
                            is_verified = bool(ad_res.get("ok")) and bool(ad_res.get("verified", True))
                            if self.ufo_adapter is not None:
                                self.ufo_adapter.knowledge_store.record_trace(
                                    application=act.get("image") or application,
                                    operation=op_norm,
                                    driver=DRIVER_AGENT_DESKTOP,
                                    ok=bool(ad_res.get("ok")),
                                    verified=is_verified,
                                    latency_ms=elapsed_ms,
                                    control_hint=target or category or op_norm,
                                    detail=str(ad_res.get("status") or ""),
                                    failure_reason="" if ad_res.get("ok") else str(ad_res.get("error_code") or ad_res.get("status") or "action_failed"),
                                    recovery_strategy=used_recovery,
                                )
                            if ad_res.get("ok"):
                                self.pattern_memory.record_success(
                                    app_identity=act.get("image") or application,
                                    app_version=app_ver,
                                    control_intent=target or category or op_norm,
                                    interaction_method=f"agent_desktop_{ad_res.get('status')}",
                                    accessibility_role={"role": category or op_norm, "name": target, "driver": "agent_desktop"},
                                    verification_evidence={"status": ad_res.get("status"), "hwnd": target_hwnd},
                                )
                                out = {**ad_res, "driver": "agent_desktop", "hwnd": target_hwnd, "pid": target_pid, "route": route.to_dict()}
                                if used_recovery:
                                    out["recovery_strategy"] = used_recovery
                                return out
                            if ad_res.get("error_code") in ("STALE_REF", "AMBIGUOUS_TARGET"):
                                self.pattern_memory.mark_stale(application, target or op_norm, reason=ad_res["error_code"].lower())
                                return {**ad_res, "driver": "agent_desktop", "hwnd": target_hwnd, "route": route.to_dict()}

                with self.capability_router.driver_session(target_hwnd, DRIVER_WINDOWS_UIA, task_id) as lease:
                    if not lease.get("ok"):
                        return {**lease, "diagnostic_status": "user_intervention_required"}
                    uia_res = self.inspector.invoke_control(
                        target_hwnd,
                        name_or_id=target,
                        category=category or ("composer" if op_norm in ("fill_form", "search", "set_value") else ""),
                        set_value=value if op_norm in ("fill_form", "search", "set_value") else None,
                    )
                if not uia_res.get("ok"):
                    self.pattern_memory.mark_stale(application, target or op_norm, reason=str(uia_res.get("status") or "uia_changed"))
                    disc = self.discover_ui(
                        application=application,
                        control_intent=target,
                        category=category,
                        hwnd=target_hwnd,
                        pid=target_pid,
                        app_version=app_ver,
                        allow_screenshot_fallback=(
                            (x is not None and y is not None)
                            or bool(self.ufo_adapter is not None and self.ufo_adapter.visual_fallback.is_configured())
                        ),
                    )
                    if disc.get("ok") and disc.get("tier") == "microsoft_ufo_hybrid" and disc.get("element"):
                        el = disc["element"]
                        obs = disc.get("observation") or {}
                        cx = el.get("center_x", x)
                        cy = el.get("center_y", y)
                        if cx is not None and cy is not None:
                            with self.capability_router.driver_session(target_hwnd, DRIVER_UFO_HYBRID, task_id) as lease:
                                if not lease.get("ok"):
                                    return {**lease, "diagnostic_status": "user_intervention_required"}
                                hybrid_res = self._execute(
                                    "click",
                                    expected_hwnd=target_hwnd,
                                    observed_screen_width=obs.get("screen_width"),
                                    observed_screen_height=obs.get("screen_height"),
                                    frame_width=obs.get("frame_width"),
                                    frame_height=obs.get("frame_height"),
                                    observed_dpi_scale=obs.get("dpi_scale"),
                                    observed_at=obs.get("captured_at"),
                                    max_observation_age_seconds=5.0,
                                    x=int(cx),
                                    y=int(cy),
                                    target_app=application,
                                )
                                return {**hybrid_res, "driver": DRIVER_UFO_HYBRID, "element": el, "route": route.to_dict()}
                    if disc.get("ok") and disc.get("tier") == "screenshot_observation" and x is not None and y is not None:
                        obs = disc["observation"]
                        with self.capability_router.driver_session(target_hwnd, DRIVER_DESKTOP_CONTROL, task_id) as lease:
                            if not lease.get("ok"):
                                return {**lease, "diagnostic_status": "user_intervention_required"}
                            coord_res = self._execute(
                                "click",
                                expected_hwnd=target_hwnd,
                                observed_screen_width=obs.get("screen_width"),
                                observed_screen_height=obs.get("screen_height"),
                                frame_width=obs.get("frame_width"),
                                frame_height=obs.get("frame_height"),
                                observed_dpi_scale=obs.get("dpi_scale"),
                                observed_at=obs.get("captured_at"),
                                max_observation_age_seconds=5.0,
                                x=x,
                                y=y,
                                target_app=application,
                            )
                        if coord_res.get("ok"):
                            self.pattern_memory.record_success(
                                app_identity=act.get("image") or application,
                                app_version=app_ver,
                                control_intent=target or category or op_norm,
                                interaction_method="verified_coordinate_fallback",
                                verification_evidence={"status": coord_res.get("status", "ok"), "hwnd": target_hwnd},
                            )
                        return {**coord_res, "driver": DRIVER_DESKTOP_CONTROL, "route": route.to_dict()}
                    return {
                        "ok": False,
                        "status": uia_res.get("status", "control_not_found"),
                        "diagnostic_status": to_diagnostic_status(uia_res.get("status", "control_not_found")),
                        "hwnd": target_hwnd,
                        "route": route.to_dict(),
                    }

                self.pattern_memory.record_success(
                    app_identity=act.get("image") or application,
                    app_version=app_ver,
                    control_intent=target or category or op_norm,
                    interaction_method=uia_res.get("method", "uia_invoke"),
                    accessibility_role={
                        "role": category or op_norm,
                        "automation_id": uia_res.get("automation_id", ""),
                        "name": uia_res.get("name", ""),
                    },
                    verification_evidence={"status": uia_res.get("status", "uia_interacted"), "hwnd": target_hwnd},
                )
                return {**uia_res, "hwnd": target_hwnd, "pid": target_pid, "driver": DRIVER_WINDOWS_UIA, "route": route.to_dict()}

            return {
                "ok": False,
                "status": "unsupported_operation",
                "operation": operation,
            }
        finally:
            self._resources.release_window(target_hwnd, task_id)

    def _execute_agent_desktop_op(
        self,
        *,
        op_norm: str,
        target_ref: str,
        application: str,
        target_hwnd: int,
        target: str = "",
        value: str = "",
        category: str = "",
        property_name: str = "value",
        direction: str = "down",
        amount: int = 3,
    ) -> tuple[dict[str, Any], str]:
        """Dispatch a semantic AgentDesktop ref operation with one stale-ref recovery attempt."""
        win_id = str(target_hwnd)

        def _call(cur_ref: str) -> dict[str, Any]:
            if op_norm == "read_value":
                return self.agent_desktop.get_element_property(cur_ref, property_name=property_name)
            if op_norm == "set_value":
                return self.agent_desktop.set_value_ref(cur_ref, value, app=application, window_id=win_id)
            if op_norm in ("fill_form", "search"):
                return self.agent_desktop.type_ref(cur_ref, value, app=application, window_id=win_id)
            if op_norm == "expand":
                return self.agent_desktop.expand_ref(cur_ref, app=application, window_id=win_id)
            if op_norm == "collapse":
                return self.agent_desktop.collapse_ref(cur_ref, app=application, window_id=win_id)
            if op_norm in ("select_option", "select"):
                return self.agent_desktop.select_ref(cur_ref, value, app=application, window_id=win_id)
            if op_norm == "scroll":
                return self.agent_desktop.scroll_ref(cur_ref, direction=direction, amount=amount, app=application, window_id=win_id)
            return self.agent_desktop.click_ref(cur_ref, app=application, window_id=win_id)

        res = _call(target_ref)
        if res.get("ok") or res.get("error_code") != "STALE_REF":
            return res, ""

        rec = self.agent_desktop.recover_stale_reference(
            app=application,
            window_id=win_id,
            role=category or None,
            name=target or None,
        )
        matches = list(rec.get("matches") or []) if rec.get("ok") else []
        if len(matches) == 1 and isinstance(matches[0], dict):
            recovered_ref = str(matches[0].get("ref_id") or matches[0].get("ref") or "").strip()
            if recovered_ref:
                retry_res = _call(recovered_ref)
                return retry_res, "recover_stale_reference"
        return res, ""

    def profile_application(
        self,
        application: str,
        *,
        operation: str = "read_state",
        probe_live_uia: bool = False,
    ) -> dict[str, Any]:
        """Return universal capability metadata and live verification status for an application."""
        return self.app_catalog.profile_application(
            application,
            operation=operation,
            probe_live_uia=probe_live_uia,
        ).to_dict()

    def list_installed_capabilities(self, *, applications: list[str] | None = None) -> list[dict[str, Any]]:
        """List installed Windows applications and their inferred interaction frameworks."""
        return self.app_catalog.discover_installed_inventory(applications=applications)

    def diagnose_browser_bridge(
        self,
        *,
        browser_name: str = "chrome",
        backend_host: str = "127.0.0.1",
        backend_port: int = 8081,
    ) -> dict[str, Any]:
        """Diagnose Desktop Companion HTTP bridge (127.0.0.1:38476), backend process manager, and Chrome extension state."""
        import socket
        import urllib.error
        import urllib.request

        def _port_open(host: str, port: int) -> bool:
            try:
                with socket.create_connection((host, int(port)), timeout=0.6):
                    return True
            except OSError:
                return False

        backend_listening = _port_open(backend_host, backend_port)
        companion_listening = _port_open(connected_browser_control.COMPANION_HOST, connected_browser_control.COMPANION_PORT)
        backend_status_code: int | None = None
        if backend_listening:
            try:
                with urllib.request.urlopen(f"http://{backend_host}:{backend_port}/api/v1/desktop-companion/status", timeout=1.5) as resp:
                    backend_status_code = int(resp.status)
            except urllib.error.HTTPError as err:
                backend_status_code = int(err.code)
            except Exception:
                backend_status_code = None

        tab_probe = self._browser(browser_name, "LIST_TABS", {})
        raw_status = str(tab_probe.get("status") or ("connected" if tab_probe.get("ok") else "companion_unavailable"))
        if tab_probe.get("ok"):
            bridge_state = "connected"
            diagnosis = "Desktop Companion HTTP bridge is running and Chrome extension responded to LIST_TABS."
        elif not companion_listening or raw_status == "companion_unavailable":
            bridge_state = "companion_unavailable"
            if not backend_listening:
                diagnosis = (
                    f"Neither backend ({backend_host}:{backend_port}, HTTP=null) nor Desktop Companion "
                    f"({connected_browser_control.COMPANION_HOST}:{connected_browser_control.COMPANION_PORT}) is listening."
                )
            else:
                diagnosis = (
                    f"Backend is listening on :{backend_port} (HTTP={backend_status_code}), "
                    "but Desktop Companion (:38476) is not started until an authenticated frontend user session or AIFORGE_JWT starts it."
                )
        elif raw_status in ("browser_not_connected", "no_connected_browser", "browser_session_expired"):
            bridge_state = "extension_disconnected"
            diagnosis = "Desktop Companion (:38476) is listening, but the Chrome extension is not registered."
        else:
            bridge_state = "browser_tab_unavailable"
            diagnosis = f"Chrome extension reachable via companion, but tab query returned '{raw_status}'."

        return {
            "ok": bool(tab_probe.get("ok")),
            "browser": browser_name,
            "companion_endpoint": connected_browser_control.COMPANION_URL,
            "companion_listening": companion_listening,
            "backend_listening": backend_listening,
            "backend_companion_status_http": backend_status_code,
            "bridge_state": bridge_state,
            "list_tabs_result": tab_probe,
            "diagnosis": diagnosis,
        }

    def execute_application_lifecycle(
        self,
        *,
        task_id: str,
        application: str,
        worker_id: str = "universal_ui",
        allow_launch: bool = True,
        preferred_title: str = "",
        preferred_hwnd: int | None = None,
        timeout: float = 5.0,
        poll_interval: float = 0.2,
        verify_readonly_state: bool = True,
        launch_target_path: str | None = None,
        app_resolver: Callable[[str], dict[str, Any]] | None = None,
        shortcut_target_resolver: Callable[[str], str | None] | None = None,
        launcher_fn: Callable[[dict[str, Any]], dict[str, Any]] | None = None,
        process_enumerator: Callable[..., list[dict[str, Any]]] | None = None,
        window_finder: Callable[..., list[dict[str, Any]]] | None = None,
        foreground_verifier: Callable[..., dict[str, Any]] | None = None,
        closer_fn: Callable[..., dict[str, Any]] | None = None,
        checkpoint_saver: Callable[[str, dict[str, Any]], None] | None = None,
        heartbeat_fn: Callable[[], None] | None = None,
        release_window_lock: bool = False,
        intellij_context_fn: Callable[[], dict[str, Any]] | None = None,
    ) -> dict[str, Any]:
        """Execute verified 9-stage universal application lifecycle without blind launch/foreground guesses."""
        import subprocess

        transitions: list[dict[str, Any]] = []

        def _step(stage: str, started: float, ok: bool, status: str, **detail: Any) -> None:
            transitions.append({
                "stage": stage,
                "ok": ok,
                "status": status,
                "elapsed_ms": round((time.perf_counter() - started) * 1000.0, 2),
                **detail,
            })

        def _save_ckpt(stage: str, extra: dict[str, Any]) -> None:
            if checkpoint_saver is not None:
                checkpoint_saver(stage, {"task_id": task_id, "application": application, "stage": stage, **extra})

        def _hb(hwnd_val: int | None = None) -> None:
            if hwnd_val:
                self._resources.heartbeat_window(hwnd_val, task_id)
            if heartbeat_fn is not None:
                heartbeat_fn()

        def _fail(diag: str, status: str, message: str, **extra: Any) -> dict[str, Any]:
            payload: dict[str, Any] = {
                "ok": False,
                "status": status,
                "lifecycle_status": status,
                "ownership_released": bool(
                    (extra.get("cleanup_on_failure") or {}).get("ownership_released", False)
                ),
                "diagnostic_status": to_diagnostic_status(diag or status, fallback="window_not_found"),
                "application": application,
                "task_id": task_id,
                "transitions": transitions,
                "message": message,
            }
            payload.update(extra)
            return payload

        # 1. RESOLVE
        t1 = time.perf_counter()
        resolver = app_resolver or desktop_apps.resolve_application
        resolved = resolver(application)
        if not resolved.get("ok"):
            st = str(resolved.get("status") or "application_not_found")
            _step("RESOLVE", t1, False, st)
            return _fail(st, st, str(resolved.get("message") or f"Could not resolve '{application}'."), resolved=resolved)
        app_kind = str(resolved.get("kind") or "")
        app_target = str(resolved.get("target") or "")
        app_display = str(resolved.get("name") or application)
        _step("RESOLVE", t1, True, "resolved", kind=app_kind, target=app_target)

        # 2. VALIDATE_TARGET
        t2 = time.perf_counter()
        session = self._interactive_checker()
        if not session.get("ok"):
            st = str(session.get("status") or "isolated_desktop_session")
            _step("VALIDATE_TARGET", t2, False, st)
            return _fail("user_intervention_required", st, str(session.get("message") or "Interactive desktop required."), session=session)

        expected_exe: str | None = None
        explorer_shell_launch = False
        if app_kind == "executable":
            expected_exe = app_target
            if not Path(app_target).is_file():
                _step("VALIDATE_TARGET", t2, False, "target_missing")
                return _fail("application_not_found", "target_missing", f"Executable not found: {app_target}")
        elif app_kind == "shortcut":
            if not app_target.casefold().endswith(".lnk"):
                _step("VALIDATE_TARGET", t2, False, "unsupported_shortcut")
                return _fail("application_launch_failed", "unsupported_shortcut", f"Unsupported shortcut format: {app_target}")
            lnk_res = shortcut_target_resolver or desktop_apps._resolve_shortcut_target
            expected_exe = lnk_res(app_target)
            if not expected_exe and (
                desktop_apps._is_explorer_shell_name(application)
                or desktop_apps.normalize_name(application) == "control panel"
            ):
                # Windows Explorer and Control Panel Start Menu .lnk files use PIDL namespaces (empty TargetPath).
                expected_exe = desktop_apps._resolve_explorer_executable()
                explorer_shell_launch = bool(expected_exe)
            if not expected_exe:
                _step("VALIDATE_TARGET", t2, False, "shortcut_target_unresolvable")
                return _fail("application_launch_failed", "shortcut_target_unresolvable", f"Could not resolve target for {app_target}")
        elif app_kind == "uwp":
            if "!" not in app_target:
                _step("VALIDATE_TARGET", t2, False, "invalid_aumid")
                return _fail("application_not_found", "invalid_aumid", f"Invalid AppUserModelID: {app_target}")
        elif app_kind == "shell_namespace":
            if not desktop_apps._is_explorer_shell_name(application):
                _step("VALIDATE_TARGET", t2, False, "unsupported_kind")
                return _fail("application_launch_failed", "unsupported_kind", f"Unsupported application kind '{app_kind}'.")
            expected_exe = desktop_apps._resolve_explorer_executable()
            explorer_shell_launch = bool(expected_exe)
        else:
            _step("VALIDATE_TARGET", t2, False, "unsupported_kind")
            return _fail("application_launch_failed", "unsupported_kind", f"Unsupported application kind '{app_kind}'.")
        _step("VALIDATE_TARGET", t2, True, "target_validated", expected_exe=expected_exe, explorer_shell_launch=explorer_shell_launch)

        finder = window_finder or desktop_apps.find_application_windows
        proc_enum = process_enumerator or desktop_apps.enumerate_application_processes

        def _find_wins() -> list[dict[str, Any]]:
            return list(
                finder(
                    application,
                    preferred_title=preferred_title,
                    preferred_hwnd=preferred_hwnd,
                    expected_exe=expected_exe,
                )
                or []
            )

        # 3. LAUNCH (preserving pre-existing interactive instances and UWP background PIDs)
        t3 = time.perf_counter()
        existing_windows = _find_wins()
        pre_existing_hwnds = {int(w["hwnd"]) for w in existing_windows if isinstance(w, dict) and w.get("hwnd")}
        pre_existing_procs = list(proc_enum(application, expected_exe=expected_exe) or [])
        pre_existing_pids = {
            int(p["pid"])
            for p in pre_existing_procs
            if isinstance(p, dict) and isinstance(p.get("pid"), int) and p["pid"] > 0
        }
        launched_by_task = False
        spawned_pid: int | None = None
        is_edge_pdf = desktop_apps.normalize_name(application) in ("edge pdf", "microsoft edge pdf viewer")
        pdf_target_name = Path(str(launch_target_path)).name.casefold() if (is_edge_pdf and launch_target_path) else ""

        def _is_matching_pdf_win(w: dict[str, Any]) -> bool:
            t_cf = str(w.get("title") or "").casefold()
            if "new tab" in t_cf and ".pdf" not in t_cf:
                return False
            return bool(".pdf" in t_cf or (pdf_target_name and pdf_target_name in t_cf))

        can_reuse_existing = bool(existing_windows) and (
            not (is_edge_pdf and launch_target_path)
            or any(_is_matching_pdf_win(w) for w in existing_windows if isinstance(w, dict))
        )

        if can_reuse_existing:
            _step("LAUNCH", t3, True, "reused_existing_instance", pre_existing_hwnds=sorted(pre_existing_hwnds), pre_existing_pids=sorted(pre_existing_pids))
        elif not allow_launch:
            _step("LAUNCH", t3, False, "launch_not_permitted")
            return _fail("application_not_found", "application_not_found", f"No running window for '{application}' and launch disabled.")
        else:
            try:
                if launcher_fn is not None:
                    lres = dict(launcher_fn(resolved) or {})
                    if not lres.get("ok"):
                        st = str(lres.get("status") or "application_launch_failed")
                        _step("LAUNCH", t3, False, st)
                        return _fail("application_launch_failed", st, str(lres.get("message") or f"Launch failed for {app_display}."))
                    spawned_pid = lres.get("pid")
                elif is_edge_pdf and launch_target_path and (expected_exe or app_kind == "executable"):
                    edge_exe = expected_exe or app_target
                    pdf_uri = Path(str(launch_target_path)).resolve().as_uri()
                    p = subprocess.Popen([edge_exe, "--new-window", pdf_uri], shell=False, cwd=str(Path(edge_exe).parent))
                    spawned_pid = int(p.pid)
                elif explorer_shell_launch and expected_exe:
                    if desktop_apps.normalize_name(application) == "control panel":
                        import shutil
                        ctrl_exe = shutil.which("control.exe")
                        if ctrl_exe:
                            p = subprocess.Popen([ctrl_exe], shell=False)
                            spawned_pid = int(p.pid)
                        elif app_kind == "shortcut" and hasattr(os, "startfile"):
                            os.startfile(app_target)  # type: ignore[attr-defined]
                        else:
                            p = subprocess.Popen([expected_exe, "shell:::{26EE0668-A00A-44D7-9371-BEB064C986EE}"], shell=False)
                            spawned_pid = int(p.pid)
                    else:
                        folder_arg = str(launch_target_path) if launch_target_path else "shell:::{20D04FE0-3AEA-1069-A2D8-08002B30309D}"
                        p = subprocess.Popen([expected_exe, folder_arg], shell=False)
                        spawned_pid = int(p.pid)
                elif app_kind == "uwp":
                    subprocess.Popen(["explorer.exe", f"shell:AppsFolder\\{app_target}"], shell=False)
                elif app_kind == "shortcut":
                    if not hasattr(os, "startfile"):
                        raise OSError("os.startfile unavailable")
                    os.startfile(app_target)  # type: ignore[attr-defined]
                else:
                    args_cmd = [app_target] + ([str(launch_target_path)] if launch_target_path else [])
                    p = subprocess.Popen(args_cmd, shell=False, cwd=str(Path(app_target).parent))
                    spawned_pid = int(p.pid)
                launched_by_task = True
                _step("LAUNCH", t3, True, "launched", spawned_pid=spawned_pid)
            except Exception as exc:
                _step("LAUNCH", t3, False, "application_launch_failed", error=str(exc))
                return _fail("application_launch_failed", "application_launch_failed", f"Launch error for {app_display}: {exc}")

        _hb()
        _save_ckpt("LAUNCH", {"launched_by_task": launched_by_task, "spawned_pid": spawned_pid})

        # 4. DISCOVER_PROCESS + 5. DISCOVER_WINDOW (never claim launch success from process creation alone)
        t4 = time.perf_counter()
        effective_wait = max(float(timeout), 8.0) if (app_kind == "uwp" and float(timeout) >= 4.0) else float(timeout)
        deadline = time.monotonic() + max(0.3, effective_wait)
        window_deadline = deadline
        procs: list[dict[str, Any]] = []
        proc_discovered_at: float | None = None
        wins_after: list[dict[str, Any]] = list(existing_windows) if can_reuse_existing else []

        splash_wait_deadline: float | None = None
        while True:
            if not procs:
                procs = list(proc_enum(application, expected_exe=expected_exe) or [])
                if procs and proc_discovered_at is None:
                    proc_discovered_at = time.monotonic()
                    if app_kind == "uwp" and float(timeout) >= 4.0:
                        # Bounded post-process window grace so slow UWP process enumeration does not leave 0ms for window discovery.
                        uwp_post_proc_grace = min(4.0, max(2.0, float(timeout) * 0.8))
                        window_deadline = max(deadline, proc_discovered_at + uwp_post_proc_grace)
            if not wins_after or (is_edge_pdf and launch_target_path and launched_by_task and not any(_is_matching_pdf_win(w) for w in wins_after)):
                cand_wins = _find_wins()
                if is_edge_pdf and launch_target_path and launched_by_task:
                    new_or_pdf = [
                        w for w in cand_wins
                        if isinstance(w, dict) and (_is_matching_pdf_win(w) or int(w.get("hwnd", 0) or 0) not in pre_existing_hwnds)
                    ]
                    if new_or_pdf:
                        wins_after = new_or_pdf
                else:
                    wins_after = cand_wins
                if (
                    wins_after
                    and desktop_apps.normalize_name(application) == "onenote"
                    and all(not str(w.get("title") or "").strip() for w in wins_after)
                ):
                    splash_wait_deadline = min(window_deadline, time.monotonic() + min(2.0, max(0.3, effective_wait * 0.4)))
            elif (
                splash_wait_deadline is not None
                and desktop_apps.normalize_name(application) == "onenote"
                and all(not str(w.get("title") or "").strip() for w in wins_after)
                and time.monotonic() < splash_wait_deadline
            ):
                refreshed_wins = _find_wins()
                if any(str(w.get("title") or "").strip() for w in refreshed_wins):
                    wins_after = refreshed_wins
                    break
            if wins_after and not (
                (
                    splash_wait_deadline is not None
                    and desktop_apps.normalize_name(application) == "onenote"
                    and all(not str(w.get("title") or "").strip() for w in wins_after)
                    and time.monotonic() < splash_wait_deadline
                )
                or (
                    is_edge_pdf
                    and launch_target_path
                    and launched_by_task
                    and not any(_is_matching_pdf_win(w) for w in wins_after)
                )
            ):
                break
            now_mono = time.monotonic()
            active_deadline = window_deadline if procs else deadline
            if now_mono >= active_deadline:
                break
            _hb()
            time.sleep(min(0.25, max(0.05, float(poll_interval))))

        pids = [int(p["pid"]) for p in procs if isinstance(p, dict) and isinstance(p.get("pid"), int)]
        if spawned_pid and spawned_pid not in pids:
            pids.append(spawned_pid)
        proc_ok = bool(pids or wins_after)
        _step("DISCOVER_PROCESS", t4, proc_ok, "process_discovered" if proc_ok else "process_not_found", pids=pids)
        if not proc_ok:
            return _fail("application_not_found", "launch_timeout", f"No process or window discovered for '{app_display}' within {effective_wait:.1f}s.")

        t5 = time.perf_counter()
        if not wins_after:
            _step("DISCOVER_WINDOW", t5, False, "launch_timeout")
            return _fail("window_not_found", "launch_timeout", f"Process started for '{app_display}', but no interactive window appeared within {effective_wait:.1f}s.", pids=pids)

        # Prefer newly opened HWND when this task launched it; honor preferred_hwnd when supplied
        chosen_win = wins_after[0]
        if preferred_hwnd is not None:
            for w in wins_after:
                if int(w.get("hwnd", 0) or 0) == int(preferred_hwnd):
                    chosen_win = w
                    break
        elif is_edge_pdf and launch_target_path:
            for w in wins_after:
                if _is_matching_pdf_win(w):
                    chosen_win = w
                    break
            else:
                if launched_by_task:
                    for w in wins_after:
                        if int(w.get("hwnd", 0) or 0) not in pre_existing_hwnds:
                            chosen_win = w
                            break
        elif launched_by_task:
            for w in wins_after:
                if int(w.get("hwnd", 0) or 0) not in pre_existing_hwnds:
                    chosen_win = w
                    break

        target_hwnd = int(chosen_win["hwnd"])
        target_pid = int(chosen_win.get("pid") or (pids[0] if pids else 0))
        core_hwnd = chosen_win.get("core_hwnd")
        core_pid = chosen_win.get("core_pid")
        _step("DISCOVER_WINDOW", t5, True, "window_discovered", hwnd=target_hwnd, core_hwnd=core_hwnd, window_count=len(wins_after), title=chosen_win.get("title", ""))

        # 6. VERIFY_PID_HWND + Exclusive Resource Ownership
        t6 = time.perf_counter()
        if target_hwnd <= 0 or target_pid <= 0:
            _step("VERIFY_PID_HWND", t6, False, "process_identity_mismatch")
            return _fail("process_identity_mismatch", "process_identity_mismatch", f"Missing PID/HWND identity (hwnd={target_hwnd}, pid={target_pid}).")

        claim = self._resources.claim_window(target_hwnd, task_id, worker_id)
        if not claim.get("ok"):
            st = str(claim.get("status") or "window_locked_by_other_task")
            _step("VERIFY_PID_HWND", t6, False, st, owner=claim.get("ownerTaskId"))
            return _fail("user_intervention_required", st, str(claim.get("message") or "Window locked by another task."), claim=claim)

        reused_existing_uwp_process = (app_kind == "uwp") and bool(
            (target_pid in pre_existing_pids)
            or (isinstance(core_pid, int) and core_pid in pre_existing_pids)
        )
        is_task_new_hwnd = launched_by_task and (target_hwnd not in pre_existing_hwnds) and not reused_existing_uwp_process
        reused_existing_process = bool(
            reused_existing_uwp_process
            or (
                (not launched_by_task)
                and (
                    (target_hwnd in pre_existing_hwnds)
                    or (target_pid in pre_existing_pids)
                    or (isinstance(core_pid, int) and core_pid in pre_existing_pids)
                )
            )
        )
        if is_task_new_hwnd:
            self._resources.mark_window_launched(
                target_hwnd,
                pid=target_pid,
                task_id=task_id,
                application=app_display,
                worker_id=worker_id,
            )
        _hb(target_hwnd)
        _save_ckpt(
            "VERIFY_PID_HWND",
            {
                "hwnd": target_hwnd,
                "pid": target_pid,
                "core_hwnd": core_hwnd,
                "launched_by_task": is_task_new_hwnd,
                "reused_existing_process": reused_existing_process,
            },
        )
        _step(
            "VERIFY_PID_HWND",
            t6,
            True,
            "pid_hwnd_verified",
            hwnd=target_hwnd,
            pid=target_pid,
            launched_by_task=is_task_new_hwnd,
            reused_existing_process=reused_existing_process,
        )

        def _run_failure_cleanup() -> dict[str, Any]:
            """Safely clean up task-launched HWND on post-claim failure and always release resource lock."""
            if is_task_new_hwnd:
                c_res = self.cleanup_task_window(
                    task_id=task_id,
                    hwnd=target_hwnd,
                    application=application,
                    closer_fn=closer_fn,
                )
                # Always release window claim even if close failed cleanly
                self._resources.release_window(target_hwnd, task_id)
                _save_ckpt("FAILED_CLEANUP", {"hwnd": target_hwnd, "cleanup": c_res})
                return c_res
            self._resources.release_window(target_hwnd, task_id)
            c_res = {
                "ok": False,
                "status": "preexisting_window_preserved",
                "hwnd": target_hwnd,
                "message": "Released lock without closing pre-existing user window.",
            }
            _save_ckpt("FAILED_CLEANUP", {"hwnd": target_hwnd, "cleanup": c_res})
            return c_res

        def _resolve_agent_desktop_window() -> tuple[str | None, dict[str, Any]]:
            """Re-enumerate Agent Desktop windows and correlate strictly by verified HWND/CoreWindow/PID."""
            if not (ad_avail and self.agent_desktop is not None):
                return None, {"ok": False, "status": "agent_desktop_unavailable"}

            is_uwp_target = bool(chosen_win.get("is_uwp") or app_kind == "uwp")
            target_win_class = desktop_apps._get_win32_window_class(target_hwnd) if is_uwp_target else ""
            canonical_frame_hwnd = target_hwnd
            canonical_core_hwnd = int(core_hwnd) if (core_hwnd and int(core_hwnd) > 0) else 0
            if is_uwp_target:
                if target_win_class == "windows.ui.core.corewindow" or (
                    not canonical_core_hwnd and desktop_apps._resolve_uwp_frame_hwnd(target_hwnd) > 0
                ):
                    canonical_core_hwnd = target_hwnd
                    resolved_frame = int(desktop_apps._resolve_uwp_frame_hwnd(target_hwnd) or 0)
                    canonical_frame_hwnd = resolved_frame if resolved_frame > 0 else target_hwnd
                elif not canonical_core_hwnd:
                    canonical_core_hwnd = int(desktop_apps._find_core_window_hwnd(target_hwnd) or 0)

            canonical_frame_pid = desktop_apps._window_pid(canonical_frame_hwnd) if (is_uwp_target and canonical_frame_hwnd > 0) else target_pid
            canonical_core_pid = core_pid if isinstance(core_pid, int) and core_pid > 0 else None
            if is_uwp_target and canonical_core_pid is None and canonical_core_hwnd > 0:
                canonical_core_pid = desktop_apps._window_pid(canonical_core_hwnd)

            accepted_hwnds = {target_hwnd}
            if canonical_frame_hwnd > 0:
                accepted_hwnds.add(canonical_frame_hwnd)
            if canonical_core_hwnd > 0:
                accepted_hwnds.add(canonical_core_hwnd)
            accepted_pids = {
                p for p in (target_pid, canonical_frame_pid, canonical_core_pid, spawned_pid)
                if isinstance(p, int) and p > 0
            }

            max_attempts = 2 if is_uwp_target else 1
            last_count = 0
            last_sample: list[dict[str, Any]] = []
            for attempt_idx in range(max_attempts):
                ad_list = self.agent_desktop.list_windows()
                if not ad_list.get("ok"):
                    return None, {"ok": False, "status": str(ad_list.get("status") or "window_not_found"), "detail": ad_list}
                candidates = list(ad_list.get("windows") or [])
                last_count = len(candidates)
                last_sample = [
                    {
                        "id": w.get("id"),
                        "hwnd": w.get("hwnd"),
                        "pid": w.get("pid"),
                        "title": str(w.get("title") or "")[:60],
                    }
                    for w in candidates[:15]
                    if isinstance(w, dict)
                ]
                for w in candidates:
                    if not isinstance(w, dict):
                        continue
                    wid = str(w.get("id") or "").strip()
                    if not wid:
                        continue
                    raw_h = w.get("hwnd")
                    w_hwnd: int | None = int(raw_h) if isinstance(raw_h, int) and not isinstance(raw_h, bool) and raw_h > 0 else None
                    if w_hwnd is None:
                        if wid.startswith("w-") and wid[2:].isdigit():
                            w_hwnd = int(wid[2:])
                        elif wid.startswith("hwnd:") and wid[5:].isdigit():
                            w_hwnd = int(wid[5:])
                        elif wid.isdigit() and int(wid) > 0:
                            w_hwnd = int(wid)
                    if w_hwnd is not None and w_hwnd in accepted_hwnds:
                        return wid, {
                            "ok": True,
                            "matched_by": "core_hwnd" if (canonical_core_hwnd and w_hwnd == canonical_core_hwnd) else "hwnd",
                            "ad_window": w,
                        }
                    w_pid = w.get("pid")
                    if is_uwp_target and w_hwnd is not None:
                        if (
                            (canonical_frame_hwnd > 0 and desktop_apps._resolve_uwp_frame_hwnd(w_hwnd) == canonical_frame_hwnd)
                            or (canonical_core_hwnd > 0 and desktop_apps._find_core_window_hwnd(w_hwnd) == canonical_core_hwnd)
                            or (
                                canonical_frame_hwnd > 0
                                and canonical_frame_hwnd != w_hwnd
                                and desktop_apps._is_uwp_window_pair(
                                    canonical_frame_hwnd,
                                    w_hwnd,
                                    expected_core_pid=canonical_core_pid,
                                )
                            )
                            or (
                                canonical_core_hwnd > 0
                                and w_hwnd != canonical_core_hwnd
                                and desktop_apps._is_uwp_window_pair(
                                    w_hwnd,
                                    canonical_core_hwnd,
                                    expected_core_pid=canonical_core_pid,
                                )
                            )
                        ):
                            return wid, {"ok": True, "matched_by": "uwp_pair_hierarchy", "ad_window": w}
                    if isinstance(w_pid, int) and w_pid in accepted_pids and w_hwnd is not None:
                        if is_uwp_target:
                            if (
                                canonical_frame_hwnd > 0
                                and desktop_apps._is_uwp_window_pair(
                                    canonical_frame_hwnd,
                                    w_hwnd,
                                    expected_core_pid=canonical_core_pid,
                                )
                            ):
                                return wid, {"ok": True, "matched_by": "uwp_pair_pid", "ad_window": w}
                        elif (
                            not desktop_apps._is_explorer_shell_name(application)
                            and desktop_apps.normalize_name(application) not in ("control panel", "intellij", "intellij idea", "idea")
                        ):
                            same_pid_count = sum(
                                1 for x in ad_wins if isinstance(x, dict) and x.get("pid") == w_pid
                            )
                            if same_pid_count == 1:
                                return wid, {"ok": True, "matched_by": "pid", "ad_window": w}
                if attempt_idx + 1 < max_attempts:
                    time.sleep(0.25)

            return None, {
                "ok": False,
                "status": "window_unavailable_to_agent_desktop",
                "target_hwnd": target_hwnd,
                "canonical_frame_hwnd": canonical_frame_hwnd,
                "core_hwnd": canonical_core_hwnd or core_hwnd,
                "ad_window_count": last_count,
                "ad_candidates_sample": last_sample,
            }

        # 7. VERIFY_FOREGROUND_IDENTITY
        t7 = time.perf_counter()
        if foreground_verifier is not None:
            fg_res = dict(foreground_verifier(target_hwnd, chosen_win, resolved) or {})
        else:
            fg_res = desktop_apps.discover_and_activate_application(
                application,
                preferred_title=preferred_title,
                preferred_hwnd=target_hwnd,
                allow_launch_if_missing=False,
                interactive_checker=lambda: session,
                expected_exe=expected_exe,
            )

        if not fg_res.get("ok"):
            st = str(fg_res.get("status") or "foreground_activation_failed")
            _step("VERIFY_FOREGROUND_IDENTITY", t7, False, st, hwnd=target_hwnd, pid=target_pid)
            cleanup_res = _run_failure_cleanup()
            return _fail(
                st,
                st,
                str(fg_res.get("message") or "Foreground verification failed."),
                hwnd=target_hwnd,
                pid=target_pid,
                launched_by_task=is_task_new_hwnd,
                cleanup_on_failure=cleanup_res,
                detail=fg_res,
            )
        _step("VERIFY_FOREGROUND_IDENTITY", t7, True, "foreground_verified", hwnd=target_hwnd, pid=target_pid)

        # 8. ATTACH_DRIVER + 9. VERIFY_APPLICATION_STATE
        t8 = time.perf_counter()
        app_norm = desktop_apps.normalize_name(application)
        is_browser = app_norm in self.SUPPORTED_BROWSER_TARGETS or "chrome" in app_norm or "brave" in app_norm
        ad_avail = bool(self.agent_desktop is not None and self.agent_desktop.is_available())
        route = self.capability_router.plan_route(
            application=application,
            operation="read_state",
            is_browser=is_browser,
            hwnd=target_hwnd,
            agent_desktop_available=ad_avail,
            ufo_adapter=self.ufo_adapter,
        )
        _step("ATTACH_DRIVER", t8, True, "driver_attached", driver=route.selected_driver, reason=route.reason)

        t9 = time.perf_counter()
        state_res: dict[str, Any] = {"ok": True, "status": "state_skipped"}
        if verify_readonly_state:
            with self.capability_router.driver_session(target_hwnd, route.selected_driver, task_id) as lease:
                if not lease.get("ok"):
                    st_lock = str(lease.get("status") or "driver_lock_conflict")
                    _step("VERIFY_APPLICATION_STATE", t9, False, st_lock)
                    cleanup_res = _run_failure_cleanup()
                    return _fail(
                        "user_intervention_required",
                        st_lock,
                        "HWND already locked by another driver.",
                        hwnd=target_hwnd,
                        pid=target_pid,
                        launched_by_task=is_task_new_hwnd,
                        cleanup_on_failure=cleanup_res,
                    )

                if desktop_apps._is_explorer_shell_name(application):
                    # Preserve Shell.Application COM and folder-window UIA as distinct capabilities.
                    com_res = self.ufo_adapter.execute_com_operation(application="explorer.exe", operation="read_state", params={}) if self.ufo_adapter is not None else {"ok": False, "status": "com_unavailable"}
                    matched_url = ""
                    matched_name = ""
                    for ew in (com_res.get("explorer_windows") or []):
                        if isinstance(ew, dict) and int(ew.get("hwnd") or 0) == target_hwnd:
                            matched_url = str(ew.get("location_url") or "")
                            matched_name = str(ew.get("location_name") or "")
                            break
                    if not matched_url and com_res.get("explorer_locations"):
                        matched_url = str(com_res["explorer_locations"][0] or "")

                    ad_wid, ad_match = _resolve_agent_desktop_window()
                    uia_state: dict[str, Any] = {"ok": False, "status": ad_match.get("status")}
                    if ad_wid and self.agent_desktop is not None:
                        snap = self.agent_desktop.snapshot(window_id=ad_wid)
                        if snap.get("ok"):
                            els = list(snap.get("elements") or [])
                            first_ref = next((str(e.get("ref_id") or e.get("ref") or "") for e in els if isinstance(e, dict) and (e.get("ref_id") or e.get("ref"))), "")
                            if first_ref:
                                prop = self.agent_desktop.get_element_property(first_ref, property_name="text")
                                uia_state = {**prop, "element_count": len(els), "snapshot_id": snap.get("snapshot_id"), "ad_window_id": ad_wid}
                            else:
                                uia_state = {"ok": True, "status": "snapshot_captured", "element_count": len(els), "snapshot_id": snap.get("snapshot_id"), "ad_window_id": ad_wid}
                        else:
                            uia_state = snap
                    state_res = {
                        "ok": bool(com_res.get("ok") and uia_state.get("ok")),
                        "status": "explorer_com_and_uia_verified" if (com_res.get("ok") and uia_state.get("ok")) else ("explorer_partial_verified" if (com_res.get("ok") or uia_state.get("ok")) else "explorer_verification_failed"),
                        "shell_com_ok": bool(com_res.get("ok")),
                        "uia_ok": bool(uia_state.get("ok")),
                        "displayed_path": matched_url or matched_name,
                        "com_result": com_res,
                        "uia_result": uia_state,
                    }
                elif app_norm in ("intellij", "intellij idea", "idea"):
                    def _default_ij_ctx() -> dict[str, Any]:
                        import intellij_guarded_edit
                        return intellij_guarded_edit.fetch_intellij_context(timeout=1.5)

                    ij_probe = intellij_context_fn or _default_ij_ctx
                    try:
                        ij_res = dict(ij_probe() or {})
                    except Exception as exc:
                        ij_res = {"ok": False, "status": "intellij_probe_error", "error": str(exc)}
                    uia_state = {"ok": False, "status": "agent_desktop_unavailable"}
                    if ad_avail and self.agent_desktop is not None:
                        ad_wid, ad_match = _resolve_agent_desktop_window()
                        if ad_wid:
                            ad_win_hwnd = (ad_match.get("ad_window") or {}).get("hwnd") if isinstance(ad_match, dict) else None
                            exact_hwnd_ok = bool(
                                ad_match.get("matched_by") in ("hwnd", "core_hwnd")
                                and (ad_win_hwnd is None or int(ad_win_hwnd) == target_hwnd)
                            )
                            snap = self.agent_desktop.snapshot(window_id=ad_wid)
                            if snap.get("ok"):
                                els = list(snap.get("elements") or [])
                                if exact_hwnd_ok and len(els) > 0:
                                    uia_state = {
                                        "ok": True,
                                        "status": "snapshot_captured",
                                        "element_count": len(els),
                                        "snapshot_id": snap.get("snapshot_id"),
                                        "ad_window_id": ad_wid,
                                        "matched_by": ad_match.get("matched_by"),
                                    }
                                else:
                                    uia_state = {
                                        "ok": False,
                                        "status": "uia_exact_window_or_elements_unavailable",
                                        "element_count": len(els),
                                        "snapshot_id": snap.get("snapshot_id"),
                                        "ad_window_id": ad_wid,
                                        "matched_by": ad_match.get("matched_by"),
                                    }
                            else:
                                uia_state = snap
                        else:
                            uia_state = {"ok": False, "status": str(ad_match.get("status") or "window_unavailable_to_agent_desktop")}
                    connector_ok = bool(ij_res.get("ok"))
                    uia_ok = bool(uia_state.get("ok"))
                    state_res = {
                        "ok": bool(connector_ok or uia_ok),
                        "status": (
                            "intellij_connector_and_uia_verified"
                            if (connector_ok and uia_ok)
                            else ("intellij_connector_verified" if connector_ok else ("intellij_uia_verified" if uia_ok else str(ij_res.get("status") or uia_state.get("status") or "intellij_verification_failed")))
                        ),
                        "connector_ok": connector_ok,
                        "uia_ok": uia_ok,
                        "connector_result": ij_res,
                        "uia_result": uia_state,
                    }
                elif route.selected_driver == DRIVER_UFO_COM and self.ufo_adapter is not None:
                    com_res = self.ufo_adapter.execute_com_operation(application=application, operation="read_state", params={})
                    uia_state = {"ok": False, "status": "agent_desktop_unavailable"}
                    if ad_avail and self.agent_desktop is not None:
                        ad_wid, ad_match = _resolve_agent_desktop_window()
                        if ad_wid:
                            snap = self.agent_desktop.snapshot(window_id=ad_wid)
                            if snap.get("ok"):
                                els = list(snap.get("elements") or [])
                                uia_state = {
                                    "ok": True,
                                    "status": "snapshot_captured",
                                    "element_count": len(els),
                                    "snapshot_id": snap.get("snapshot_id"),
                                    "ad_window_id": ad_wid,
                                    "matched_by": ad_match.get("matched_by"),
                                }
                            else:
                                uia_state = snap
                        else:
                            uia_state = {"ok": False, "status": str(ad_match.get("status") or "window_unavailable_to_agent_desktop")}
                    com_ok = bool(com_res.get("ok"))
                    uia_ok = bool(uia_state.get("ok"))
                    state_res = {
                        "ok": bool(com_ok or uia_ok),
                        "status": "office_com_and_uia_verified" if (com_ok and uia_ok) else ("office_com_verified" if com_ok else ("office_uia_verified" if uia_ok else str(com_res.get("status") or uia_state.get("status") or "office_verification_failed"))),
                        "com_ok": com_ok,
                        "uia_ok": uia_ok,
                        "com_result": com_res,
                        "uia_result": uia_state,
                    }
                elif ad_avail and self.agent_desktop is not None:
                    ad_wid, ad_match = _resolve_agent_desktop_window()
                    if not ad_wid:
                        target_gone = bool(
                            foreground_verifier is None
                            and os.name == "nt"
                            and desktop_apps._is_window_closed(target_hwnd)
                        )
                        if target_gone:
                            # Bounded rediscovery if a transient splash HWND disappeared before state verification
                            for _rd_idx in range(2):
                                rd_wins = [
                                    w for w in (_find_wins() or [])
                                    if isinstance(w, dict) and int(w.get("hwnd") or 0) > 0 and int(w.get("hwnd") or 0) != target_hwnd
                                ]
                                same_pid_wins = [w for w in rd_wins if int(w.get("pid") or 0) == target_pid] or rd_wins
                                if same_pid_wins:
                                    new_w = same_pid_wins[0]
                                    new_hwnd = int(new_w["hwnd"])
                                    new_pid = int(new_w.get("pid") or target_pid)
                                    self._resources.release_window(target_hwnd, task_id)
                                    if is_task_new_hwnd:
                                        self._resources.pop_launched_window_record(target_hwnd, task_id)
                                    if self._resources.claim_window(new_hwnd, task_id, worker_id).get("ok"):
                                        target_hwnd = new_hwnd
                                        target_pid = new_pid
                                        chosen_win = new_w
                                        if is_task_new_hwnd:
                                            self._resources.mark_window_launched(
                                                target_hwnd,
                                                pid=target_pid,
                                                task_id=task_id,
                                                application=app_display,
                                                worker_id=worker_id,
                                            )
                                        ad_wid, ad_match = _resolve_agent_desktop_window()
                                        if ad_wid:
                                            break
                                time.sleep(0.3)
                        if not ad_wid:
                            fail_status = "window_disappeared_before_verification" if target_gone else str(ad_match.get("status") or "window_unavailable_to_agent_desktop")
                            state_res = {
                                "ok": False,
                                "status": fail_status,
                                "window_disappeared": target_gone,
                                "message": (
                                    f"Native HWND {target_hwnd} (pid={target_pid}) disappeared before state verification."
                                    if target_gone
                                    else f"Native HWND {target_hwnd} (core_hwnd={core_hwnd}, pid={target_pid}) was not matched in fresh Agent Desktop window list."
                                ),
                                "correlation": ad_match,
                            }
                    if ad_wid:
                        snap = self.agent_desktop.snapshot(window_id=ad_wid)
                        if snap.get("ok"):
                            els = list(snap.get("elements") or [])
                            first_ref = next((str(e.get("ref_id") or e.get("ref") or "") for e in els if isinstance(e, dict) and (e.get("ref_id") or e.get("ref"))), "")
                            if first_ref:
                                prop = self.agent_desktop.get_element_property(first_ref, property_name="text")
                                state_res = {**prop, "element_count": len(els), "snapshot_id": snap.get("snapshot_id"), "ad_window_id": ad_wid, "matched_by": ad_match.get("matched_by")}
                            else:
                                state_res = {"ok": True, "status": "snapshot_captured", "element_count": len(els), "snapshot_id": snap.get("snapshot_id"), "ad_window_id": ad_wid, "matched_by": ad_match.get("matched_by")}
                            if app_norm in ("edge pdf", "microsoft edge pdf viewer"):
                                title_cf = str(chosen_win.get("title") or "").casefold()
                                pdf_base = Path(str(launch_target_path)).name.casefold() if launch_target_path else ""
                                pdf_uri = Path(str(launch_target_path)).resolve().as_uri().casefold() if launch_target_path else ""
                                pdf_title_matched = bool(
                                    (".pdf" in title_cf or (pdf_base and pdf_base in title_cf))
                                    and "new tab" not in title_cf
                                )
                                uia_blob = " ".join(
                                    str(el.get(k) or "")
                                    for el in els
                                    if isinstance(el, dict)
                                    for k in ("name", "title", "value", "text")
                                ).casefold()
                                uia_val = str(state_res.get("value") or state_res.get("text") or "").casefold()
                                pdf_uia_matched = bool(
                                    (pdf_base and (pdf_base in uia_blob or pdf_base in uia_val))
                                    or (pdf_uri and (pdf_uri in uia_blob or pdf_uri in uia_val))
                                    or (".pdf" in uia_blob or ".pdf" in uia_val)
                                )
                                state_res["pdf_title_matched"] = pdf_title_matched
                                state_res["pdf_uia_matched"] = pdf_uia_matched
                                if state_res.get("ok") and (pdf_title_matched or pdf_uia_matched):
                                    state_res["status"] = "pdf_viewer_verified"
                                else:
                                    state_res["ok"] = False
                                    state_res["status"] = "pdf_document_not_verified"
                            elif app_norm in ("outlook", "microsoft outlook", "olk"):
                                ol_title_cf = str(chosen_win.get("title") or "").casefold()
                                ol_uia_blob = " ".join(
                                    str(el.get(k) or "")
                                    for el in els
                                    if isinstance(el, dict)
                                    for k in ("name", "title", "value", "text")
                                ).casefold()
                                signin_markers = ("sign in", "add account", "get started", "welcome to outlook")
                                if any(m in ol_title_cf or m in ol_uia_blob for m in signin_markers):
                                    state_res["ok"] = False
                                    state_res["status"] = "waiting_user_signin"
                                    state_res["external_blocker"] = "outlook_signin_required"
                        else:
                            state_res = snap
                else:
                    state_res = self.inspector.discover_elements(target_hwnd, target_pid, query=preferred_title)

        state_ok = bool(state_res.get("ok"))
        _step("VERIFY_APPLICATION_STATE", t9, state_ok, str(state_res.get("status") or ("verified" if state_ok else "state_verification_failed")))
        _hb(target_hwnd)
        _save_ckpt("VERIFY_APPLICATION_STATE", {"hwnd": target_hwnd, "pid": target_pid, "driver": route.selected_driver, "verified": state_ok})

        if not state_ok:
            cleanup_res = _run_failure_cleanup()
            return _fail(
                str(state_res.get("status") or "response_collection_failed"),
                str(state_res.get("status") or "state_verification_failed"),
                f"Attached {route.selected_driver} to {app_display} (HWND={target_hwnd}), but state verification failed.",
                hwnd=target_hwnd,
                pid=target_pid,
                core_hwnd=core_hwnd,
                driver=route.selected_driver,
                launched_by_task=is_task_new_hwnd,
                state_result=state_res,
                cleanup_on_failure=cleanup_res,
            )

        if release_window_lock:
            self._resources.release_window(target_hwnd, task_id)

        return {
            "ok": True,
            "status": "lifecycle_verified",
            "lifecycle_status": "lifecycle_verified",
            "ownership_released": bool(
                release_window_lock or self._resources.get_window_owner(target_hwnd) is None
            ),
            "diagnostic_status": "ok",
            "application": app_display,
            "task_id": task_id,
            "hwnd": target_hwnd,
            "pid": target_pid,
            "core_hwnd": core_hwnd,
            "kind": app_kind,
            "target": app_target,
            "window_title": chosen_win.get("title", ""),
            "window_count": len(wins_after),
            "launched_by_task": is_task_new_hwnd,
            "driver": route.selected_driver,
            "route": route.to_dict(),
            "state_result": state_res,
            "transitions": transitions,
        }

    def cleanup_task_window(
        self,
        *,
        task_id: str,
        hwnd: int,
        application: str,
        timeout: float | None = None,
        closer_fn: Callable[..., dict[str, Any]] | None = None,
    ) -> dict[str, Any]:
        """Safely close a window ONLY when launched by this task, always releasing the task's lock cleanly."""
        if not self._resources.verify_window_access(hwnd, task_id):
            owner = self._resources.get_window_owner(hwnd)
            return {
                "ok": False,
                "status": "window_locked_by_other_task",
                "cleanup_status": "window_locked_by_other_task",
                "ownership_released": False,
                "window_still_exists": None,
                "hwnd": hwnd,
                "owner": owner,
                "message": "Refusing cleanup: window is owned by another task.",
            }

        rec = self._resources.get_launched_window_record(hwnd)
        if not rec or rec.get("task_id") != str(task_id or "").strip():
            released = self._resources.release_window(hwnd, task_id)
            return {
                "ok": False,
                "status": "preexisting_window_preserved",
                "cleanup_status": "preexisting_window_preserved",
                "ownership_released": released or (self._resources.get_window_owner(hwnd) is None),
                "window_still_exists": True,
                "hwnd": hwnd,
                "message": "Refusing to close pre-existing user application window not launched by this task.",
            }

        close_impl = closer_fn or desktop_apps.safe_close_window_by_hwnd
        kwargs: dict[str, Any] = {"application": application, "expected_pid": rec.get("pid")}
        if timeout is not None:
            kwargs["timeout"] = timeout
        try:
            res = dict(close_impl(hwnd, **kwargs) or {})
        except Exception as exc:
            res = {
                "ok": False,
                "status": "close_error",
                "cleanup_status": "close_error",
                "window_still_exists": True,
                "hwnd": hwnd,
                "message": str(exc),
            }

        if res.get("ok"):
            self._resources.pop_launched_window_record(hwnd, task_id)
        released = self._resources.release_window(hwnd, task_id)
        ownership_released = bool(released or self._resources.get_window_owner(hwnd) is None)
        cleanup_status = str(res.get("cleanup_status") or res.get("status") or ("closed" if res.get("ok") else "close_timeout"))
        window_still_exists = res.get("window_still_exists")
        if window_still_exists is None:
            window_still_exists = not bool(res.get("ok"))

        return {
            **res,
            "cleanup_status": cleanup_status,
            "ownership_released": ownership_released,
            "window_still_exists": bool(window_still_exists),
        }

    def perform_speculative_batch(
        self,
        *,
        task_id: str,
        application: str,
        steps: list[SpeculativeActionStep],
        user_approved: bool = False,
        current_hwnd: int | None = None,
        current_snapshot_id: str | None = None,
    ) -> dict[str, Any]:
        """Execute bounded multi-action UI steps safely without bypassing approvals or stale checks."""
        return self.ufo_adapter.execute_speculative_batch(
            application=application,
            steps=steps,
            user_approved=user_approved,
            current_hwnd=current_hwnd,
            current_snapshot_id=current_snapshot_id,
            step_runner=lambda s: self.perform_operation(
                task_id=task_id,
                application=application,
                operation=s.operation,
                target=s.target,
                value=s.value,
                category=s.category,
                user_approved=user_approved,
            ),
        )

    def get_performance_metrics(self) -> dict[str, Any]:
        """Return timing metrics for UI discovery, snapshots, clicks, UFO adapter, and capability router."""
        return {
            "agent_desktop": self.agent_desktop.get_metrics() if self.agent_desktop is not None else {},
            "microsoft_ufo": self.ufo_adapter.get_metrics() if self.ufo_adapter is not None else {},
            "capability_router": self.capability_router.get_metrics() if self.capability_router is not None else {},
            "pattern_memory_entries": len(self.pattern_memory.snapshot_all()),
        }

    def recover_from_failure(
        self,
        *,
        task_id: str,
        application: str,
        failure_result: dict[str, Any],
        prompt: str = "",
        checkpoint: dict[str, Any] | None = None,
        tab_id: int | None = None,
        hwnd: int | None = None,
        pid: int | None = None,
    ) -> dict[str, Any]:
        """Classify failure causes (Section G) and execute safe non-duplicating recovery steps."""
        raw_status = str(failure_result.get("status") or "").strip()
        diag = to_diagnostic_status(raw_status)
        ckpt = checkpoint if checkpoint is not None else {}

        # Submission uncertain: NEVER re-submit before verifying whether original submission arrived!
        if raw_status in ("submission_unverified", "prompt_submission_unverified", "response_pending", "response_timeout"):
            already_verified = False
            if tab_id is not None:
                page = self._browser("Chrome", "READ_PAGE_CONTENT", {"tabId": tab_id})
                cg = page.get("chatgpt") or {}
                if cg.get("isGenerating") or (cg.get("latestAssistantMessage") and int(cg.get("assistantMessageCount", 0)) > 0):
                    already_verified = True
            elif hwnd and pid:
                ts = self._uia.read_transcript_state(hwnd, pid)
                if ts.get("ok") and ts.get("is_generating"):
                    already_verified = True

            if already_verified:
                return {
                    "ok": True,
                    "recovered": True,
                    "action": "resume_polling_without_resubmit",
                    "duplicate_prevented": True,
                }
            return {
                "ok": False,
                "recovered": False,
                "action": "manual_or_clean_retry_after_verification",
                "diagnostic_status": diag,
                "duplicate_prevented": True,
            }

        # Stale selector / control changed -> invalidate saved pattern cleanly
        if raw_status in ("control_not_found", "composer_not_found", "send_button_not_found", "send_control_not_found"):
            self.pattern_memory.mark_stale(application, "composer" if "composer" in raw_status else "send", reason=raw_status)
            return {
                "ok": True,
                "recovered": True,
                "action": "pattern_invalidated_for_rediscovery",
                "diagnostic_status": diag,
            }

        # Foreground focus lost or window closed -> attempt safe window discovery/activation
        if raw_status in ("foreground_activation_failed", "foreground_changed", "window_not_found", "window_closed"):
            if not self._interactive_checker().get("ok"):
                return {"ok": False, "recovered": False, "action": "pause_isolated_session", "diagnostic_status": "user_intervention_required"}
            desktop_apps.clear_discovery_caches()
            re_act = self._discover_app(application, allow_launch_if_missing=(raw_status == "window_closed"))
            return {
                "ok": bool(re_act.get("ok")),
                "recovered": bool(re_act.get("ok")),
                "action": "window_reactivated" if re_act.get("ok") else "window_recovery_failed",
                "activation": re_act,
                "diagnostic_status": "ok" if re_act.get("ok") else to_diagnostic_status(re_act.get("status", ""), fallback=diag),
            }

        return {
            "ok": False,
            "recovered": False,
            "action": "escalate_diagnostic",
            "diagnostic_status": diag,
            "raw_status": raw_status,
            "checkpoint_preserved": bool(ckpt),
        }


MAX_PROPOSAL_RESPONSE_CHARS = 120_000
MAX_PROPOSAL_SOURCE_CHARS = 24_000
_ALLOWED_PROPOSAL_EXTENSIONS = {
    ".py", ".java", ".js", ".jsx", ".mjs", ".cjs", ".ts", ".tsx",
    ".gradle", ".kts", ".json", ".xml", ".yml", ".yaml", ".md", ".txt",
}
_BLOCKED_PROPOSAL_SEGMENTS = {".git", ".env", "secrets", "credentials", "node_modules", "__pycache__"}


def canonicalize_proposal_rel_path(raw_path: str) -> str:
    """Canonicalize and validate a workspace-relative path for guarded engineering proposals."""
    cleaned = str(raw_path or "").strip().replace("\\", "/")
    while cleaned.startswith("./"):
        cleaned = cleaned[2:]
    if not cleaned or cleaned.startswith("/") or ":" in cleaned.split("/")[0]:
        raise ValueError(f"Absolute or drive-qualified path is forbidden: {raw_path!r}")
    parts = [p for p in cleaned.split("/") if p]
    if not parts or any(p in (".", "..") for p in parts):
        raise ValueError(f"Path traversal is forbidden: {raw_path!r}")
    if any(p.casefold() in _BLOCKED_PROPOSAL_SEGMENTS or p.casefold().startswith(".env") for p in parts):
        raise ValueError(f"Blocked or secret path is forbidden: {raw_path!r}")
    ext = Path(cleaned).suffix.casefold()
    if ext not in _ALLOWED_PROPOSAL_EXTENSIONS:
        raise ValueError(f"Unsupported file extension {ext!r} for {cleaned!r}")
    return "/".join(parts)


def parse_structured_proposal_response(raw_text: str) -> dict[str, Any]:
    """Parse and validate a bounded JSON edit proposal returned by an AI provider."""
    text = str(raw_text or "").strip()
    if not text:
        return {"ok": False, "status": "malformed_proposal_response", "message": "Empty provider response."}
    if len(text) > MAX_PROPOSAL_RESPONSE_CHARS:
        return {"ok": False, "status": "oversized_proposal_response", "message": "Provider proposal exceeded size limit."}

    candidate = text
    fenced = re.search(r"```(?:json)?\s*([\s\S]*?)```", text, re.IGNORECASE)
    if fenced:
        candidate = fenced.group(1).strip()

    try:
        parsed = json.loads(candidate)
    except json.JSONDecodeError as exc:
        return {"ok": False, "status": "malformed_proposal_response", "message": f"Invalid JSON proposal: {exc}"}

    if not isinstance(parsed, dict) or not isinstance(parsed.get("edits"), list):
        return {"ok": False, "status": "malformed_proposal_response", "message": "Proposal JSON must contain an 'edits' list."}

    edits = parsed["edits"]
    if not edits or len(edits) > 10:
        return {"ok": False, "status": "malformed_proposal_response", "message": "Proposal must contain between 1 and 10 edits."}

    normalized: list[dict[str, str]] = []
    for item in edits:
        if not isinstance(item, dict):
            return {"ok": False, "status": "malformed_proposal_response", "message": "Each edit item must be a JSON object."}
        rel = item.get("relativeFilePath") or item.get("relativePath") or item.get("filePath")
        new_content = item.get("newContent")
        if not isinstance(rel, str) or not rel.strip() or not isinstance(new_content, str):
            return {"ok": False, "status": "malformed_proposal_response", "message": "Each edit requires relativeFilePath and string newContent."}
        reason = str(item.get("reason") or parsed.get("rationale") or "Guarded engineering fix").strip()
        normalized.append({
            "relativeFilePath": rel.strip(),
            "newContent": new_content,
            "reason": reason[:300],
        })

    return {"ok": True, "edits": normalized, "rationale": str(parsed.get("rationale") or "").strip()[:500]}


def validate_proposal_paths_and_bind_hashes(
    edits: list[dict[str, Any]],
    *,
    file_hash_map: dict[str, str],
    allowed_paths: list[str] | None = None,
    protected_paths: list[str] | None = None,
    ignore_provider_hashes: bool = True,
) -> dict[str, Any]:
    """Enforce allowed/protected path policy and bind edits to trusted SHA-256 hashes."""
    allowed_set = {canonicalize_proposal_rel_path(p) for p in (allowed_paths or []) if str(p or "").strip()}
    protected_set = {canonicalize_proposal_rel_path(p) for p in (protected_paths or []) if str(p or "").strip()}
    trusted_hashes = {str(k).replace("\\", "/"): str(v).strip() for k, v in (file_hash_map or {}).items()}

    bound_edits: list[dict[str, Any]] = []
    for item in edits:
        raw_rel = str(item.get("relativeFilePath") or item.get("relativePath") or "").strip()
        try:
            rel = canonicalize_proposal_rel_path(raw_rel)
        except ValueError as exc:
            return {"ok": False, "status": "policy_violation", "message": str(exc)}

        if rel in protected_set:
            return {"ok": False, "status": "policy_violation", "message": f"Protected file cannot be modified: {rel}"}
        if allowed_set and rel not in allowed_set:
            return {"ok": False, "status": "policy_violation", "message": f"File outside explicit allowed_paths: {rel}"}

        trusted_hash = trusted_hashes.get(rel, "")
        if len(trusted_hash) != 64:
            if ignore_provider_hashes:
                return {"ok": False, "status": "missing_trusted_hash", "message": f"Trusted SHA-256 missing for {rel}"}
            fallback_hash = str(item.get("expectedCurrentHash") or "").strip()
            if len(fallback_hash) != 64:
                return {"ok": False, "status": "missing_trusted_hash", "message": f"Trusted SHA-256 missing for {rel}"}
            trusted_hash = fallback_hash

        bound_edits.append({
            "relativeFilePath": rel,
            "newContent": str(item.get("newContent") or ""),
            "expectedCurrentHash": trusted_hash,
            "reason": str(item.get("reason") or "Guarded engineering fix"),
        })

    return {"ok": True, "edits": bound_edits}


class ChatGPTWebProposalProvider:
    """Per-task production proposal adapter reusing logged-in ChatGPTWebDelegate (read-only proposals)."""

    def __init__(
        self,
        *,
        task_store: Any,
        task_id: str,
        worker_id: str,
        objective: str,
        allowed_paths: list[str] | None = None,
        protected_paths: list[str] | None = None,
        checkpoint: dict[str, Any] | None = None,
        chatgpt_delegate: ChatGPTWebDelegate | None = None,
        max_wait_seconds: float = 90.0,
    ) -> None:
        self._store = task_store
        self._task_id = str(task_id or "").strip()
        self._worker_id = str(worker_id or "").strip()
        self._objective = redact_secrets(str(objective or "")).strip()
        self._allowed_paths = list(allowed_paths or [])
        self._protected_paths = list(protected_paths or [])
        self._checkpoint = checkpoint if isinstance(checkpoint, dict) else {}
        self._delegate = chatgpt_delegate or ChatGPTWebDelegate()
        self._max_wait_seconds = max(10.0, min(float(max_wait_seconds), 180.0))

    def _heartbeat(self) -> None:
        if self._task_id and self._worker_id and hasattr(self._store, "worker_heartbeat"):
            res = self._store.worker_heartbeat(self._task_id, self._worker_id, 60)
            if isinstance(res, dict) and res.get("ok") is False:
                text = str(res).casefold()
                if "lease_not_owned" in text or "lease_expired" in text or "task_not_running" in text:
                    raise StaleWorkerLeaseError(f"Worker lease lost during proposal generation: {res}")

    def __call__(self, unified_context: dict[str, Any], diagnosis: dict[str, Any], round_index: int) -> dict[str, Any]:
        self._heartbeat()

        ws_root = str(unified_context.get("canonicalWorkspaceRoot") or "").strip()
        file_hashes = dict(unified_context.get("fileHashes") or {})
        candidate_files = list(self._allowed_paths or list(file_hashes.keys()))
        if not ws_root or not candidate_files:
            return {"ok": False, "status": "insufficient_source_context", "message": "Workspace root or candidate files missing."}

        root_resolved = Path(ws_root).resolve()
        source_blocks: list[str] = []
        total_chars = 0
        for rel in candidate_files:
            try:
                canon = canonicalize_proposal_rel_path(rel)
            except ValueError as exc:
                return {"ok": False, "status": "policy_violation", "message": str(exc)}
            fpath = (root_resolved / canon).resolve()
            try:
                fpath.relative_to(root_resolved)
            except ValueError:
                return {"ok": False, "status": "policy_violation", "message": f"Path escapes workspace: {canon}"}
            if not fpath.is_file():
                return {"ok": False, "status": "insufficient_source_context", "message": f"Source file missing: {canon}"}
            content = fpath.read_text(encoding="utf-8", errors="replace")
            total_chars += len(content)
            if total_chars > MAX_PROPOSAL_SOURCE_CHARS:
                return {"ok": False, "status": "insufficient_source_context", "message": "Source context exceeds bounded proposal limit."}
            source_blocks.append(f"FILE: {canon}\n```\n{content}\n```")

        evidence_summary = redact_secrets(json.dumps({
            "round": round_index,
            "confirmed_evidence": (diagnosis.get("confirmed_evidence") or [])[:8],
            "failure_summary": diagnosis.get("failure_summary", ""),
        }, ensure_ascii=False))

        prompt = (
            f"Engineering Objective:\n{self._objective}\n\n"
            f"Allowed Files To Modify (ONLY these):\n{json.dumps(self._allowed_paths)}\n\n"
            f"Protected Files (DO NOT modify):\n{json.dumps(self._protected_paths)}\n\n"
            f"Confirmed Diagnosis Evidence:\n{evidence_summary}\n\n"
            f"Full Current Source Files:\n" + "\n\n".join(source_blocks) + "\n\n"
            "Return ONLY a single JSON object matching:\n"
            '{"rationale":"concise reason","edits":[{"relativeFilePath":"...","newContent":"full replacement file content","reason":"..."}]}'
        )

        def _persist_submission_ckpt(ckpt_obj: dict[str, Any]) -> None:
            if self._task_id and self._worker_id and hasattr(self._store, "update_worker_checkpoint"):
                try:
                    self._store.update_worker_checkpoint(self._task_id, self._worker_id, ckpt_obj)
                except Exception:
                    pass

        ui_res = self._delegate.submit_and_read(
            task_id=self._task_id,
            prompt=prompt,
            worker_id=self._worker_id,
            checkpoint=self._checkpoint,
            max_wait_seconds=self._max_wait_seconds,
            heartbeat_fn=self._heartbeat,
            persist_fn=_persist_submission_ckpt,
        )
        if not isinstance(ui_res, dict) or not ui_res.get("ok"):
            status_val = str((ui_res or {}).get("status") or "provider_unavailable") if isinstance(ui_res, dict) else "provider_unavailable"
            if status_val in (
                "waiting_user",
                "captcha_detected",
                "login_required",
                "mfa_required",
                "tab_not_owned_by_task",
                "tab_locked_by_other_task",
                "tab_lease_expired",
                "tab_ownership_unverified",
                "browser_not_connected",
                "companion_unavailable",
                "companion_timeout",
                "focus_steal_disallowed_when_away",
                "desktop_focus_unavailable",
                "open_tab_failed",
                "submission_unverified",
                "SUBMISSION_UNVERIFIED",
                "prompt_submission_unverified",
                "chatgpt_busy_generating",
            ):
                return {
                    "ok": False,
                    "status": "waiting_user",
                    "reason": (ui_res or {}).get("reason") or status_val,
                    "submission_state": (ui_res or {}).get("submission_state"),
                    "prompt_hash": (ui_res or {}).get("prompt_hash"),
                    "tabId": (ui_res or {}).get("tabId"),
                    "message": (ui_res or {}).get("message")
                    or f"Task-owned ChatGPT browser interaction paused ({status_val}); user intervention required.",
                }
            if status_val in ("auth_failed", "unauthorized", "401", "403"):
                return {"ok": False, "status": "provider_auth_failed", "message": (ui_res or {}).get("message") or "Provider authentication failed."}
            return {"ok": False, "status": status_val, "message": (ui_res or {}).get("message") or "Proposal provider unavailable."}

        parsed = parse_structured_proposal_response(str(ui_res.get("response") or ""))
        if not parsed.get("ok"):
            return parsed

        validated = validate_proposal_paths_and_bind_hashes(
            parsed["edits"],
            file_hash_map=file_hashes,
            allowed_paths=self._allowed_paths or None,
            protected_paths=self._protected_paths or None,
            ignore_provider_hashes=True,
        )
        if not validated.get("ok"):
            return validated

        return {
            "ok": True,
            "provider": "chatgpt_web",
            "rationale": parsed.get("rationale", ""),
            "duplicate_prevented": bool(ui_res.get("duplicate_prevented")),
            "edits": validated["edits"],
        }


# =============================================================================
# 5. AUTONOMOUS ENGINEERING ORCHESTRATOR (AgentTask INTEGRATION & RECOVERY)
# =============================================================================


class AutonomousEngineeringOrchestrator:
    """Coordinates Plan -> ChatGPT Web -> Antigravity -> Terminal -> Verify -> Report."""

    def __init__(
        self,
        *,
        task_store: Any,
        chatgpt_delegate: ChatGPTWebDelegate | None = None,
        antigravity_delegate: AntigravityDelegate | None = None,
        ui_controller: UniversalUIController | None = None,
        terminal_runner: Callable[..., dict[str, Any]] | None = None,
        tab_registry: BrowserTabOwnershipRegistry | None = None,
        workspace_root: str | Path = DEFAULT_WORKSPACE_ROOT,
        lease_seconds: int = 60,
    ) -> None:
        self._store = task_store
        self._tabs = tab_registry or GLOBAL_TAB_REGISTRY
        self._chatgpt = chatgpt_delegate or ChatGPTWebDelegate(tab_registry=self._tabs)
        self._antigravity = antigravity_delegate or AntigravityDelegate(
            workspace_root=workspace_root,
            resource_registry=self._tabs,
        )
        self._ui = ui_controller or UniversalUIController(
            chatgpt_delegate=self._chatgpt,
            antigravity_delegate=self._antigravity,
            resource_registry=self._tabs,
        )
        self._terminal = terminal_runner or run_terminal_command
        self._workspace_root = Path(workspace_root).resolve()
        self._lease_seconds = max(15, min(int(lease_seconds), 300))
        self._lock = threading.RLock()
        self._task_records: dict[str, dict[str, Any]] = {}
        self._escalation = AutonomousExternalAIEscalationEngine(
            ui_controller=self._ui,
            orchestrator=self,
            task_store=self._store,
            workspace_root=self._workspace_root,
            terminal_runner=self._terminal,
        )

    @staticmethod
    def _is_lease_failure(result_or_exc: Any) -> bool:
        text = str(result_or_exc or "").casefold()
        return "lease_not_owned" in text or "lease_expired" in text or "task_not_running" in text

    def _send_heartbeat(self, task_id: str, worker_id: str | None) -> None:
        if not worker_id or not hasattr(self._store, "worker_heartbeat"):
            return
        try:
            res = self._store.worker_heartbeat(task_id, worker_id, self._lease_seconds)
            if isinstance(res, dict) and res.get("ok") is False and self._is_lease_failure(res):
                raise StaleWorkerLeaseError(f"Worker lease lost for task {task_id}: {res.get('status')}")
        except StaleWorkerLeaseError:
            raise
        except Exception as exc:
            if self._is_lease_failure(exc):
                raise StaleWorkerLeaseError(f"Worker lease lost for task {task_id}: {exc}") from exc

    def _record_action(
        self,
        task_id: str,
        worker_id: str | None,
        tool_name: str,
        action_name: str,
        result: dict[str, Any],
    ) -> None:
        if worker_id and hasattr(self._store, "worker_record_action"):
            try:
                res = self._store.worker_record_action(task_id, worker_id, tool_name, action_name, result)
                if isinstance(res, dict) and res.get("ok") is False and self._is_lease_failure(res):
                    raise StaleWorkerLeaseError(f"Worker lease lost while recording action: {res}")
                return
            except StaleWorkerLeaseError:
                raise
            except Exception as exc:
                if self._is_lease_failure(exc):
                    raise StaleWorkerLeaseError(f"Worker lease lost while recording action: {exc}") from exc
                logger.warning("Failed worker_record_action for %s: %s", task_id, exc)
        elif hasattr(self._store, "record_action"):
            try:
                self._store.record_action(tool_name, action_name, result, task_id=task_id)
            except TypeError:
                self._store.record_action(tool_name, action_name, result)
            except Exception as exc:
                logger.warning("Failed record_action for %s: %s", task_id, exc)

    def _persist_task_state(
        self,
        task_id: str,
        record: dict[str, Any],
        *,
        worker_id: str | None = None,
        checkpoint: dict[str, Any] | None = None,
        last_action: str | None = None,
        verification_note: str = "",
    ) -> None:
        """Persist engineering delegation progress, step, and recoverable checkpoint."""
        with self._lock:
            self._task_records[task_id] = record

        step_num = max(1, int(record.get("progress", 1) or 1))
        step_desc = f"[{record['assigned_worker']}] {record['status']} (step {step_num})"

        if worker_id:
            if hasattr(self._store, "worker_set_step"):
                try:
                    res = self._store.worker_set_step(task_id, worker_id, step_num, step_desc)
                    if isinstance(res, dict) and res.get("ok") is False:
                        if self._is_lease_failure(res):
                            raise StaleWorkerLeaseError(f"Worker lease lost updating step: {res}")
                except StaleWorkerLeaseError:
                    raise
                except Exception as exc:
                    if self._is_lease_failure(exc):
                        raise StaleWorkerLeaseError(f"Worker lease lost updating step: {exc}") from exc
                    if "step_regression" not in str(exc):
                        logger.warning("worker_set_step failed for %s: %s", task_id, exc)

            if hasattr(self._store, "worker_save_checkpoint"):
                payload_ckpt: dict[str, Any] = {
                    "version": 1,
                    "current_step": step_num,
                    "last_action": last_action or record["status"],
                    "verification": verification_note or record["completion_state"],
                    "engineering_delegation": record,
                }
                if checkpoint:
                    payload_ckpt["submitted_prompts"] = checkpoint.get("submitted_prompts", {})
                    payload_ckpt["antigravity_delegations"] = checkpoint.get("antigravity_delegations", {})
                    if "ui_state_history" in checkpoint:
                        payload_ckpt["ui_state_history"] = checkpoint.get("ui_state_history", [])
                    if "current_ui_state" in checkpoint:
                        payload_ckpt["current_ui_state"] = checkpoint.get("current_ui_state")
                try:
                    res = self._store.worker_save_checkpoint(task_id, worker_id, payload_ckpt)
                    if isinstance(res, dict) and res.get("ok") is False and self._is_lease_failure(res):
                        raise StaleWorkerLeaseError(f"Worker lease lost saving checkpoint: {res}")
                except StaleWorkerLeaseError:
                    raise
                except Exception as exc:
                    if self._is_lease_failure(exc):
                        raise StaleWorkerLeaseError(f"Worker lease lost saving checkpoint: {exc}") from exc
                    logger.warning("worker_save_checkpoint failed for %s: %s", task_id, exc)
        else:
            if hasattr(self._store, "set_step"):
                try:
                    self._store.set_step(step_desc, task_id=task_id)
                except TypeError:
                    self._store.set_step(step_desc)
                except Exception as exc:
                    logger.warning("set_step failed for %s: %s", task_id, exc)

    def _transition_terminal_or_waiting(
        self,
        task_id: str,
        worker_id: str | None,
        target_status: str,
        summary_note: str = "",
    ) -> None:
        """Ensure stopped/blocked/failed tasks never remain indefinitely RUNNING."""
        if worker_id:
            if target_status == "waiting_user" and hasattr(self._store, "worker_set_status"):
                try:
                    self._store.worker_set_status(task_id, worker_id, "waiting_user")
                except Exception as exc:
                    logger.warning("worker_set_status(waiting_user) failed for %s: %s", task_id, exc)
            elif target_status in ("completed", "failed") and hasattr(self._store, "worker_finish_task"):
                try:
                    self._store.worker_finish_task(task_id, worker_id, target_status)
                except Exception as exc:
                    logger.warning("worker_finish_task(%s) failed for %s: %s", target_status, task_id, exc)
        else:
            if target_status == "waiting_user" and hasattr(self._store, "wait_user"):
                try:
                    self._store.wait_user(summary_note or "User intervention required.", task_id=task_id)
                except TypeError:
                    self._store.wait_user(summary_note or "User intervention required.")
                except Exception:
                    pass
            elif target_status == "completed" and hasattr(self._store, "complete_task"):
                try:
                    self._store.complete_task(summary_note or "Completed.", task_id=task_id)
                except TypeError:
                    self._store.complete_task(summary_note or "Completed.")
                except Exception:
                    pass
            elif target_status == "failed" and hasattr(self._store, "fail_task"):
                try:
                    self._store.fail_task(summary_note or "Engineering task failed.", task_id=task_id)
                except TypeError:
                    self._store.fail_task(summary_note or "Engineering task failed.")
                except Exception:
                    pass

    def get_task_record(self, task_id: str) -> Optional[dict[str, Any]]:
        with self._lock:
            rec = self._task_records.get(task_id)
            return dict(rec) if rec else None

    def apply_guarded_batch_proposal(
        self,
        *,
        project_id: int,
        task_id: str,
        worker_id: str,
        edits: list[dict[str, Any]],
        idempotency_key: str | None = None,
        request_fn: Callable[..., dict[str, Any]] | None = None,
    ) -> dict[str, Any]:
        """Submit a structured multi-file edit proposal to backend /api/v1/code-agent/apply-guarded-batch."""
        if not project_id or not task_id or not worker_id or not edits:
            return {"ok": False, "status": "invalid_proposal", "message": "project_id, task_id, worker_id, and edits are required."}

        normalized_edits: list[dict[str, str]] = []
        for item in edits:
            rel_path = str((item or {}).get("relativeFilePath") or (item or {}).get("filePath") or "").strip()
            content = (item or {}).get("newContent")
            if content is None:
                content = (item or {}).get("correctedContent")
            expected_hash = str((item or {}).get("expectedCurrentHash") or "").strip()
            if not rel_path or content is None or len(expected_hash) != 64:
                return {
                    "ok": False,
                    "status": "invalid_edit_item",
                    "message": f"Each edit requires relativeFilePath, newContent, and 64-hex expectedCurrentHash (got {rel_path!r}).",
                }
            normalized_edits.append({
                "relativeFilePath": rel_path,
                "newContent": str(content),
                "expectedCurrentHash": expected_hash,
            })

        key = idempotency_key or f"{task_id}:batch:{uuid.uuid4().hex[:12]}"
        payload = {
            "projectId": int(project_id),
            "taskId": str(task_id).strip(),
            "workerId": str(worker_id).strip(),
            "idempotencyKey": key,
            "edits": normalized_edits,
        }

        self._send_heartbeat(task_id, worker_id)

        if request_fn is not None:
            result = request_fn("/api/v1/code-agent/apply-guarded-batch", payload)
        else:
            import urllib.error
            import urllib.request

            base_url = str(getattr(self._store, "base_url", os.environ.get("AIFORGE_BACKEND_URL", "http://localhost:8081"))).rstrip("/")
            token = str(getattr(self._store, "token", "") or os.environ.get("AIFORGE_JWT", "")).strip()
            if not token:
                return {"ok": False, "status": "missing_auth_token", "message": "Authenticated JWT is required for guarded batch edits."}
            req = urllib.request.Request(
                f"{base_url}/api/v1/code-agent/apply-guarded-batch",
                data=json.dumps(payload).encode("utf-8"),
                headers={
                    "Content-Type": "application/json",
                    "Authorization": f"Bearer {token}",
                },
                method="POST",
            )
            try:
                with urllib.request.urlopen(req, timeout=30) as resp:
                    result = json.loads(resp.read().decode("utf-8"))
            except urllib.error.HTTPError as exc:
                raw_body = exc.read().decode("utf-8", errors="replace")
                try:
                    parsed = json.loads(raw_body) if raw_body.strip() else {}
                except json.JSONDecodeError:
                    parsed = {}
                if not isinstance(parsed, dict):
                    parsed = {}
                parsed.setdefault("ok", False)
                parsed.setdefault("status", f"http_{exc.code}")
                parsed.setdefault("message", raw_body[:500] or str(exc))
                parsed["httpStatus"] = exc.code
                result = parsed

        if isinstance(result, dict) and self._is_lease_failure(result):
            raise StaleWorkerLeaseError(f"Worker lease lost during guarded batch edit: {result}")
        return result if isinstance(result, dict) else {"ok": False, "status": "invalid_response"}

    def collect_unified_project_context(
        self,
        *,
        project_id: int,
        objective: str,
        target_files: list[str] | None = None,
        task_id: str | None = None,
        worker_id: str | None = None,
        max_files: int = 10,
        context_request_fn: Callable[..., dict[str, Any]] | None = None,
        intellij_context_fn: Callable[[], dict[str, Any]] | None = None,
    ) -> dict[str, Any]:
        """Collect bounded backend project context and validate IntelliJ freshness/ownership."""
        if not project_id:
            return {"ok": False, "status": "missing_project_id", "message": "project_id is required."}

        if task_id and worker_id:
            self._send_heartbeat(task_id, worker_id)

        payload = {
            "projectId": int(project_id),
            "taskId": task_id,
            "objective": redact_secrets(str(objective or "")).strip(),
            "targetFiles": list(target_files or []),
            "maxFiles": max(1, min(int(max_files or 10), 15)),
        }

        if context_request_fn is not None:
            ctx = context_request_fn("/api/v1/code-agent/unified-context", payload)
        else:
            import urllib.request

            base_url = str(getattr(self._store, "base_url", os.environ.get("AIFORGE_BACKEND_URL", "http://localhost:8081"))).rstrip("/")
            token = str(getattr(self._store, "token", "") or os.environ.get("AIFORGE_JWT", "")).strip()
            if not token:
                return {"ok": False, "status": "missing_auth_token", "message": "Authenticated JWT is required."}
            req = urllib.request.Request(
                f"{base_url}/api/v1/code-agent/unified-context",
                data=json.dumps(payload).encode("utf-8"),
                headers={
                    "Content-Type": "application/json",
                    "Authorization": f"Bearer {token}",
                },
                method="POST",
            )
            with urllib.request.urlopen(req, timeout=15) as resp:
                ctx = json.loads(resp.read().decode("utf-8"))

        if not isinstance(ctx, dict) or not ctx.get("ok"):
            return {
                "ok": False,
                "status": (ctx or {}).get("status", "context_unavailable") if isinstance(ctx, dict) else "context_unavailable",
                "message": (ctx or {}).get("message", "Unified project context unavailable.") if isinstance(ctx, dict) else "Invalid context response.",
            }

        canonical_root = str(ctx.get("canonicalWorkspaceRoot") or "").strip()
        file_hash_map = {
            str(entry.get("relativePath") or "").replace("\\", "/"): str(entry.get("sha256") or "")
            for entry in (ctx.get("prioritizedFiles") or [])
            if isinstance(entry, dict) and entry.get("relativePath")
        }

        ij_state: dict[str, Any] = {"available": False, "status": "intellij_unavailable"}
        if intellij_context_fn is not None:
            ij_raw = intellij_context_fn()
        else:
            try:
                import intellij_guarded_edit

                ij_raw = intellij_guarded_edit.fetch_intellij_context()
            except Exception as exc:
                ij_raw = {"ok": False, "status": "intellij_unavailable", "error": str(exc)}

        if isinstance(ij_raw, dict) and ij_raw.get("ok"):
            if ij_raw.get("dirty") is True:
                return {
                    "ok": False,
                    "status": "editor_dirty",
                    "message": "Active IntelliJ document has unsaved dirty modifications. Save or discard before diagnosis.",
                }
            ij_proj = str(ij_raw.get("projectPath") or "").strip()
            if ij_proj and canonical_root:
                try:
                    if Path(ij_proj).resolve() != Path(canonical_root).resolve():
                        return {
                            "ok": False,
                            "status": "cross_project_context_rejected",
                            "message": "Active IntelliJ document belongs to a different project workspace.",
                        }
                except Exception:
                    return {
                        "ok": False,
                        "status": "cross_project_context_rejected",
                        "message": "Could not verify IntelliJ workspace alignment.",
                    }
            ij_rel = str(ij_raw.get("relativeFilePath") or "").replace("\\", "/").strip()
            ij_hash = str(ij_raw.get("contentHash") or "").strip()
            if ij_rel and ij_hash and ij_rel in file_hash_map and file_hash_map[ij_rel] != ij_hash:
                return {
                    "ok": False,
                    "status": "stale_intellij_context",
                    "message": f"Active IntelliJ hash for {ij_rel} does not match disk SHA-256.",
                }
            ij_state = {
                "available": True,
                "status": "fresh",
                "relativeFilePath": ij_rel,
                "contentHash": ij_hash,
                "modificationStamp": ij_raw.get("modificationStamp"),
            }
        elif isinstance(ij_raw, dict):
            ij_state = {
                "available": False,
                "status": str(ij_raw.get("status") or "intellij_unavailable"),
            }

        ctx["intellijContext"] = ij_state
        ctx["fileHashes"] = file_hash_map
        return ctx

    def build_evidence_based_diagnosis(
        self,
        *,
        unified_context: dict[str, Any],
        failure_output: str = "",
        target_files: list[str] | None = None,
        ai_hypotheses: list[dict[str, Any]] | None = None,
    ) -> dict[str, Any]:
        """Separate deterministic confirmed evidence from AI-inferred hypotheses and dependency impact."""
        file_hashes = dict(unified_context.get("fileHashes") or {})
        safe_output = redact_secrets(str(failure_output or ""))
        confirmed_evidence: list[dict[str, Any]] = []
        seen_ev: set[tuple[str, str, int | None]] = set()

        # Match compiler / traceback / test references like path/to/File.java:123 or File "x.py", line 45
        line_patterns = [
            re.compile(r'([A-Za-z0-9_./\\-]+\.(?:java|py|js|jsx|mjs|cjs|ts|tsx)):(\d+)'),
            re.compile(r'File\s+"([^"]+\.py)",\s+line\s+(\d+)'),
        ]
        for raw_line in safe_output.splitlines():
            line = raw_line.strip()
            if not line:
                continue
            for pat in line_patterns:
                m = pat.search(line)
                if m:
                    rel = m.group(1).replace("\\", "/")
                    ln = int(m.group(2))
                    ev_type = "stack_trace" if "File \"" in line or line.startswith("at ") else "compiler_or_test_error"
                    key = (ev_type, rel, ln)
                    if key not in seen_ev:
                        seen_ev.add(key)
                        confirmed_evidence.append({
                            "id": f"ev-{len(confirmed_evidence) + 1}",
                            "evidence_type": ev_type,
                            "source": "failure_output",
                            "relative_path": rel,
                            "line_number": ln,
                            "file_hash": file_hashes.get(rel),
                            "observed_failure": line[:300],
                            "reproducible": True,
                        })

        if safe_output.strip():
            parsed_summary = parse_test_output("", safe_output, 1)
            if not parsed_summary.get("success", True) or parsed_summary.get("failed", 0) > 0:
                confirmed_evidence.append({
                    "id": f"ev-{len(confirmed_evidence) + 1}",
                    "evidence_type": "failing_test_summary",
                    "source": "parse_test_output",
                    "relative_path": None,
                    "line_number": None,
                    "file_hash": None,
                    "observed_failure": parsed_summary,
                    "reproducible": True,
                })

        hypotheses: list[dict[str, Any]] = []
        evidence_ids = {ev["id"] for ev in confirmed_evidence}
        for idx, h in enumerate(ai_hypotheses or [], start=1):
            if not isinstance(h, dict):
                continue
            supporting = [eid for eid in (h.get("supporting_evidence_ids") or []) if eid in evidence_ids]
            hypotheses.append({
                "id": f"hyp-{idx}",
                "status": "hypothesis",
                "promoted_to_confirmed": False,
                "cause": redact_secrets(str(h.get("cause") or "")).strip(),
                "confidence": float(h.get("confidence", 0.5)),
                "supporting_evidence_ids": supporting,
                "potentially_affected_modules": list(h.get("potentially_affected_modules") or []),
            })

        confirmed_deps = dict(unified_context.get("confirmedDependencies") or {})
        inferred_relationships: list[dict[str, str]] = []
        for tf in (target_files or []):
            norm_tf = str(tf).replace("\\", "/")
            if norm_tf not in confirmed_deps:
                inferred_relationships.append({"file": norm_tf, "relationship": "untraced_target_candidate"})

        missing_info: list[str] = []
        if not confirmed_evidence:
            missing_info.append("No confirmed compiler error, stack trace, or failing test evidence provided.")
        if not (unified_context.get("intellijContext") or {}).get("available"):
            missing_info.append(f"IntelliJ active-document context unavailable ({(unified_context.get('intellijContext') or {}).get('status', 'unavailable')}).")

        return {
            "confirmed_evidence": confirmed_evidence,
            "hypotheses": hypotheses,
            "dependency_impact": {
                "confirmed_dependencies": confirmed_deps,
                "inferred_relationships": inferred_relationships,
            },
            "missing_information": missing_info,
            "file_hashes": file_hashes,
        }

    def run_evidence_diagnosis_stage(
        self,
        *,
        project_id: int,
        task_id: str,
        worker_id: str,
        objective: str,
        failure_output: str = "",
        target_files: list[str] | None = None,
        ai_hypotheses: list[dict[str, Any]] | None = None,
        context_request_fn: Callable[..., dict[str, Any]] | None = None,
        intellij_context_fn: Callable[[], dict[str, Any]] | None = None,
    ) -> dict[str, Any]:
        """Execute read-only Step 49C diagnosis, persisting plan and evidence-separated checkpoint."""
        ctx = self.collect_unified_project_context(
            project_id=project_id,
            objective=objective,
            target_files=target_files,
            task_id=task_id,
            worker_id=worker_id,
            context_request_fn=context_request_fn,
            intellij_context_fn=intellij_context_fn,
        )
        if not ctx.get("ok"):
            return {
                "ok": False,
                "status": ctx.get("status", "context_failed"),
                "message": ctx.get("message", "Unified context collection failed."),
            }

        diagnosis = self.build_evidence_based_diagnosis(
            unified_context=ctx,
            failure_output=failure_output,
            target_files=target_files,
            ai_hypotheses=ai_hypotheses,
        )

        plan_steps = [
            {"description": "Collect bounded unified project context and verify freshness"},
            {"description": "Separate confirmed failure evidence from AI hypotheses"},
            {"description": "Trace confirmed dependency impact without modifying files"},
            {"description": "Prepare guarded multi-file proposal via /api/v1/code-agent/apply-guarded-batch"},
        ]
        if hasattr(self._store, "worker_save_plan"):
            plan_res = self._store.worker_save_plan(task_id, worker_id, {"steps": plan_steps})
            if isinstance(plan_res, dict) and self._is_lease_failure(plan_res):
                raise StaleWorkerLeaseError(f"Worker lease lost saving plan: {plan_res}")

        self._send_heartbeat(task_id, worker_id)
        if hasattr(self._store, "worker_save_checkpoint"):
            ckpt_res = self._store.worker_save_checkpoint(
                task_id,
                worker_id,
                {
                    "version": 1,
                    "current_step": 1,
                    "stage": "ROOT_CAUSE_ANALYSIS",
                    "notes": f"Confirmed evidence items: {len(diagnosis['confirmed_evidence'])}; Hypotheses: {len(diagnosis['hypotheses'])}.",
                    "diagnosis": diagnosis,
                    "canonical_workspace_root": ctx.get("canonicalWorkspaceRoot"),
                },
            )
            if isinstance(ckpt_res, dict) and self._is_lease_failure(ckpt_res):
                raise StaleWorkerLeaseError(f"Worker lease lost saving checkpoint: {ckpt_res}")

        self._record_action(
            task_id,
            worker_id,
            "run_evidence_diagnosis_stage",
            "diagnosis",
            {
                "ok": True,
                "status": "diagnosis_completed",
                "confirmed_evidence_count": len(diagnosis["confirmed_evidence"]),
                "hypothesis_count": len(diagnosis["hypotheses"]),
            },
        )
        return {
            "ok": True,
            "status": "diagnosis_completed",
            "unified_context": ctx,
            "diagnosis": diagnosis,
        }

    def run_workflow(
        self,
        *,
        objective: str,
        test_command: str,
        needs_implementation: bool = True,
        target_files: list[str] | None = None,
        max_fix_iterations: int = 2,
        task_id: str | None = None,
        worker_id: str | None = None,
        completion_reader: Callable[[], dict[str, Any]] | None = None,
    ) -> dict[str, Any]:
        """Execute or resume the autonomous engineering delegation loop for an objective."""
        clean_goal = str(objective or "").strip()
        if not clean_goal:
            return {"ok": False, "status": "invalid_objective", "message": "Engineering objective is required."}

        active_worker_id = worker_id
        if not active_worker_id:
            try:
                import backend_task_state
                active_worker_id = backend_task_state.get_current_worker_id()
            except Exception:
                active_worker_id = None

        # 1. Initialize or resume existing AgentTask without creating a duplicate task
        assigned_task_id = task_id
        existing_task_data: dict[str, Any] | None = None
        if assigned_task_id and hasattr(self._store, "get_task"):
            try:
                existing_task_data = self._store.get_task(assigned_task_id)
            except Exception:
                existing_task_data = None
        elif not assigned_task_id:
            if hasattr(self._store, "start_task"):
                started = self._store.start_task(clean_goal)
                assigned_task_id = (
                    started.get("task_id")
                    or (started.get("task") or {}).get("task_id")
                    or (started.get("task") or {}).get("taskId")
                )
                if isinstance(started.get("task"), dict):
                    existing_task_data = started["task"]
            if not assigned_task_id:
                assigned_task_id = f"eng-{uuid.uuid4().hex[:12]}"

        # Recover prior checkpoint state if resuming an existing task
        restored_ckpt: dict[str, Any] = {}
        if isinstance(existing_task_data, dict):
            raw_ckpt = existing_task_data.get("checkpoint_json") or existing_task_data.get("checkpointJson")
            if isinstance(raw_ckpt, dict):
                restored_ckpt = raw_ckpt
            elif isinstance(raw_ckpt, str) and raw_ckpt.strip():
                try:
                    parsed = json.loads(raw_ckpt)
                    if isinstance(parsed, dict):
                        restored_ckpt = parsed
                except json.JSONDecodeError:
                    restored_ckpt = {}
            if not active_worker_id:
                stored_wid = existing_task_data.get("worker_id") or existing_task_data.get("workerId")
                if stored_wid:
                    active_worker_id = str(stored_wid).strip() or None

        prior_record = restored_ckpt.get("engineering_delegation") if isinstance(restored_ckpt.get("engineering_delegation"), dict) else {}
        checkpoint: dict[str, Any] = {
            "submitted_prompts": dict(restored_ckpt.get("submitted_prompts") or {}),
            "antigravity_delegations": dict(restored_ckpt.get("antigravity_delegations") or {}),
            "ui_state_history": list(restored_ckpt.get("ui_state_history") or []),
            "current_ui_state": restored_ckpt.get("current_ui_state") or prior_record.get("interaction_state"),
        }

        plan_steps = [
            "Create engineering execution plan",
            "Consult logged-in ChatGPT website in Chrome",
            "Delegate implementation to Antigravity" if needs_implementation else "Skip implementation (analysis only)",
            "Run terminal build/test verification",
            "Analyze errors and iterate if needed",
            "Deliver verified final report",
        ]
        if active_worker_id and hasattr(self._store, "worker_save_plan") and not (
            isinstance(existing_task_data, dict)
            and (existing_task_data.get("execution_plan_json") or existing_task_data.get("executionPlanJson"))
        ):
            try:
                self._store.worker_save_plan(
                    assigned_task_id,
                    active_worker_id,
                    {"steps": [{"description": s} for s in plan_steps]},
                )
            except Exception:
                pass

        record: dict[str, Any] = {
            "task_id": assigned_task_id,
            "objective": clean_goal,
            "execution_plan": plan_steps,
            "assigned_worker": "orchestrator",
            "progress": max(1, int(prior_record.get("progress", 1) or 1)),
            "status": "planning",
            "inputs": prior_record.get("inputs") or {"objective": clean_goal, "test_command": test_command, "target_files": target_files or []},
            "collected_outputs": dict(prior_record.get("collected_outputs") or {}),
            "files_modified": list(prior_record.get("files_modified") or []),
            "test_results": list(prior_record.get("test_results") or []),
            "unresolved_issues": [],
            "completion_state": "in_progress",
            "interaction_state": prior_record.get("interaction_state") or InteractionState.WINDOW_DISCOVERY.value,
            "diagnostic_status": prior_record.get("diagnostic_status") or "ok",
            "tab_id": prior_record.get("tab_id"),
        }

        def _ckpt_saver(action_label: str, data: dict[str, Any]) -> None:
            self._persist_task_state(
                assigned_task_id,
                record,
                worker_id=active_worker_id,
                checkpoint=checkpoint,
                last_action=action_label,
                verification_note=str(data.get("status") or action_label),
            )

        def _heartbeat() -> None:
            self._send_heartbeat(assigned_task_id, active_worker_id)

        try:
            self._persist_task_state(assigned_task_id, record, worker_id=active_worker_id, checkpoint=checkpoint, last_action="task_started")

            # 2-4. Consult real logged-in ChatGPT website in Chrome (skips re-submit if already in outputs/checkpoint)
            if not record["collected_outputs"].get("chatgpt_plan"):
                record["assigned_worker"] = "chatgpt"
                record["progress"] = max(record["progress"], 2)
                record["status"] = "consulting_chatgpt_web"
                self._persist_task_state(assigned_task_id, record, worker_id=active_worker_id, checkpoint=checkpoint, last_action="consulting_chatgpt_web")

                chatgpt_prompt = (
                    f"Engineering Objective:\n{clean_goal}\n\n"
                    f"Target files: {', '.join(target_files or ['TBD'])}\n"
                    "Provide a concise, concrete implementation & verification plan."
                )
                cg_res = self._chatgpt.submit_and_read(
                    task_id=assigned_task_id,
                    prompt=chatgpt_prompt,
                    worker_id=active_worker_id or "chatgpt",
                    checkpoint=checkpoint,
                    preferred_tab_id=record.get("tab_id"),
                )
                record["tab_id"] = cg_res.get("tabId") or record.get("tab_id")
                self._record_action(assigned_task_id, active_worker_id, "delegate_to_chatgpt_web", "submit_and_read", cg_res)
                if not cg_res.get("ok"):
                    err_status = cg_res.get("status", "waiting_user")
                    diag_status = to_diagnostic_status(err_status, fallback="response_collection_failed")
                    record["status"] = err_status
                    record["diagnostic_status"] = diag_status
                    is_wait = err_status in ("waiting_user", "response_pending", "chatgpt_busy_generating") or diag_status == "user_intervention_required"
                    record["interaction_state"] = (
                        InteractionState.WAITING_USER.value if is_wait else (
                            InteractionState.RECOVERABLE_ERROR.value if diag_status == "generation_timeout" else InteractionState.FAILED.value
                        )
                    )
                    record["completion_state"] = "waiting_user" if is_wait else "failed"
                    record["unresolved_issues"].append(cg_res.get("message") or err_status)
                    self._persist_task_state(assigned_task_id, record, worker_id=active_worker_id, checkpoint=checkpoint, last_action=err_status)
                    self._transition_terminal_or_waiting(
                        assigned_task_id,
                        active_worker_id,
                        "waiting_user" if is_wait else "failed",
                        cg_res.get("message") or err_status,
                    )
                    return {"ok": False, "diagnostic_status": diag_status, **cg_res, "task_record": record}

                record["collected_outputs"]["chatgpt_plan"] = cg_res.get("response", "")
                record["interaction_state"] = InteractionState.RESPONSE_COLLECTED.value
                record["diagnostic_status"] = "ok"
                self._persist_task_state(assigned_task_id, record, worker_id=active_worker_id, checkpoint=checkpoint, last_action="chatgpt_plan_collected")

            # 5-6. Delegate implementation to Antigravity when required
            if needs_implementation and not record["collected_outputs"].get("antigravity_report"):
                record["assigned_worker"] = "antigravity"
                record["progress"] = max(record["progress"], 3)
                record["status"] = "delegating_to_antigravity"
                record["interaction_state"] = InteractionState.WINDOW_DISCOVERY.value
                self._persist_task_state(assigned_task_id, record, worker_id=active_worker_id, checkpoint=checkpoint, last_action="delegating_to_antigravity")

                ag_instruction = (
                    f"Implement the following engineering task in the existing workspace:\n{clean_goal}\n\n"
                    f"Guidance from ChatGPT:\n{record['collected_outputs']['chatgpt_plan'][:3800]}"
                )
                ag_res = self._antigravity.delegate_coding_task(
                    task_id=assigned_task_id,
                    worker_id=active_worker_id,
                    instruction=ag_instruction,
                    target_files=target_files,
                    checkpoint=checkpoint,
                    completion_reader=completion_reader,
                    checkpoint_saver=_ckpt_saver,
                    heartbeat_fn=_heartbeat,
                    expected_model=AntigravityDelegate.EXPECTED_HYDROGEN_MODEL,
                )
                self._record_action(assigned_task_id, active_worker_id, "delegate_to_antigravity", "delegate_coding_task", ag_res)
                if not ag_res.get("ok"):
                    err_status = ag_res.get("status", "antigravity_failed")
                    diag_status = to_diagnostic_status(err_status, fallback="response_collection_failed")
                    record["status"] = err_status
                    record["diagnostic_status"] = diag_status
                    needs_user = err_status in ("waiting_user", "foreground_activation_failed", "response_timeout", "isolated_desktop_session") or diag_status == "user_intervention_required"
                    record["interaction_state"] = (
                        InteractionState.WAITING_USER.value if needs_user else (
                            InteractionState.RECOVERABLE_ERROR.value if diag_status == "generation_timeout" else InteractionState.FAILED.value
                        )
                    )
                    record["completion_state"] = "waiting_user" if needs_user else "failed"
                    record["unresolved_issues"].append(ag_res.get("message") or err_status)
                    self._persist_task_state(assigned_task_id, record, worker_id=active_worker_id, checkpoint=checkpoint, last_action=err_status)
                    self._transition_terminal_or_waiting(
                        assigned_task_id,
                        active_worker_id,
                        "waiting_user" if needs_user else "failed",
                        ag_res.get("message") or err_status,
                    )
                    return {"ok": False, "diagnostic_status": diag_status, **ag_res, "task_record": record}

                record["collected_outputs"]["antigravity_report"] = ag_res.get("report", "")
                record["interaction_state"] = InteractionState.RESPONSE_COLLECTED.value
                record["diagnostic_status"] = "ok"
                record["files_modified"] = sorted(
                    set(record["files_modified"]) | set(ag_res.get("files_modified") or [])
                )
                self._persist_task_state(assigned_task_id, record, worker_id=active_worker_id, checkpoint=checkpoint, last_action="antigravity_completed")

            # 7-9. Independent terminal test verification + iterative error recovery
            attempts = 0
            max_attempts = 1 + max(0, int(max_fix_iterations))
            passed = False

            while attempts < max_attempts:
                attempts += 1
                _heartbeat()
                record["assigned_worker"] = "terminal"
                record["progress"] = max(record["progress"], 4)
                record["status"] = f"running_terminal_verification_attempt_{attempts}"
                self._persist_task_state(assigned_task_id, record, worker_id=active_worker_id, checkpoint=checkpoint, last_action=record["status"])

                term_res = self._terminal(test_command, workspace_root=self._workspace_root)
                record["test_results"].append(term_res)
                self._record_action(assigned_task_id, active_worker_id, "run_terminal_verification", "run_terminal_command", term_res)
                if term_res.get("ok"):
                    passed = True
                    break

                if attempts >= max_attempts:
                    record["unresolved_issues"].append(
                        f"Verification failed after {attempts} attempts (exit_code={term_res.get('exit_code')})."
                    )
                    break

                # Analyze failure and consult ChatGPT + Antigravity for correction
                record["assigned_worker"] = "chatgpt"
                record["progress"] = max(record["progress"], 5)
                record["status"] = f"analyzing_failure_attempt_{attempts}"
                self._persist_task_state(assigned_task_id, record, worker_id=active_worker_id, checkpoint=checkpoint, last_action=record["status"])

                err_excerpt = (term_res.get("stderr") or term_res.get("stdout") or "")[-3000:]
                fix_prompt = (
                    f"Tests failed for: {clean_goal}\n"
                    f"Command: {test_command}\n"
                    f"Exit code: {term_res.get('exit_code')}\n"
                    f"Error output:\n{err_excerpt}\n\n"
                    "Diagnose the root cause and provide the exact fix."
                )
                fix_cg = self._chatgpt.submit_and_read(
                    task_id=assigned_task_id,
                    prompt=fix_prompt,
                    worker_id=active_worker_id or "chatgpt",
                    checkpoint=checkpoint,
                    preferred_tab_id=record.get("tab_id"),
                )
                self._record_action(assigned_task_id, active_worker_id, "delegate_to_chatgpt_web", "submit_and_read_fix", fix_cg)
                if not fix_cg.get("ok"):
                    err_status = fix_cg.get("status", "waiting_user")
                    record["status"] = err_status
                    is_wait = err_status in ("waiting_user", "response_pending", "chatgpt_busy_generating")
                    record["completion_state"] = "waiting_user" if is_wait else "failed"
                    record["unresolved_issues"].append(fix_cg.get("message") or err_status)
                    self._persist_task_state(assigned_task_id, record, worker_id=active_worker_id, checkpoint=checkpoint, last_action=err_status)
                    self._transition_terminal_or_waiting(
                        assigned_task_id,
                        active_worker_id,
                        "waiting_user" if is_wait else "failed",
                        fix_cg.get("message") or err_status,
                    )
                    return {"ok": False, **fix_cg, "task_record": record}

                record["collected_outputs"][f"chatgpt_fix_{attempts}"] = fix_cg.get("response", "")

                if needs_implementation:
                    record["assigned_worker"] = "antigravity"
                    ag_fix = self._antigravity.delegate_coding_task(
                        task_id=assigned_task_id,
                        worker_id=active_worker_id,
                        instruction=(
                            f"Apply this fix for failing command '{test_command}':\n"
                            f"{fix_cg.get('response', '')[:3800]}"
                        ),
                        target_files=target_files,
                        checkpoint=checkpoint,
                        completion_reader=completion_reader,
                        checkpoint_saver=_ckpt_saver,
                        heartbeat_fn=_heartbeat,
                        expected_model=AntigravityDelegate.EXPECTED_HYDROGEN_MODEL,
                    )
                    self._record_action(assigned_task_id, active_worker_id, "delegate_to_antigravity", "delegate_coding_fix", ag_fix)
                    if not ag_fix.get("ok"):
                        record["unresolved_issues"].append(ag_fix.get("message") or ag_fix.get("status"))
                        break
                    record["files_modified"] = sorted(
                        set(record["files_modified"]) | set(ag_fix.get("files_modified") or [])
                    )

            record["assigned_worker"] = "orchestrator"
            record["progress"] = max(record["progress"], 6)
            record["status"] = "completed" if passed else "failed"
            record["completion_state"] = "completed" if passed else "failed"
            record["interaction_state"] = InteractionState.COMPLETED.value if passed else InteractionState.FAILED.value
            record["diagnostic_status"] = "ok" if passed else "response_collection_failed"

            self._persist_task_state(
                assigned_task_id,
                record,
                worker_id=active_worker_id,
                checkpoint=checkpoint,
                last_action="workflow_completed" if passed else "workflow_failed",
                verification_note="Verified via terminal execution." if passed else "Verification failed.",
            )
            self._transition_terminal_or_waiting(
                assigned_task_id,
                active_worker_id,
                "completed" if passed else "failed",
                "Verified via autonomous terminal execution." if passed else "; ".join(record["unresolved_issues"]),
            )
            return {
                "ok": passed,
                "status": record["status"],
                "task_id": assigned_task_id,
                "files_modified": record["files_modified"],
                "test_results": record["test_results"],
                "unresolved_issues": record["unresolved_issues"],
                "task_record": record,
            }
        except StaleWorkerLeaseError as exc:
            record["status"] = "stale_worker_lease"
            record["completion_state"] = "blocked"
            record["unresolved_issues"].append(str(exc))
            return {
                "ok": False,
                "status": "stale_worker_lease",
                "task_id": assigned_task_id,
                "message": str(exc),
                "task_record": record,
            }
        except Exception as exc:
            record["status"] = "failed"
            record["completion_state"] = "failed"
            record["unresolved_issues"].append(str(exc))
            try:
                self._persist_task_state(
                    assigned_task_id,
                    record,
                    worker_id=active_worker_id,
                    checkpoint=checkpoint,
                    last_action="unhandled_error",
                    verification_note=str(exc),
                )
                self._transition_terminal_or_waiting(assigned_task_id, active_worker_id, "failed", str(exc))
            except Exception:
                pass
            return {
                "ok": False,
                "status": "failed",
                "task_id": assigned_task_id,
                "message": str(exc),
                "task_record": record,
            }
        finally:
            if isinstance(record.get("tab_id"), int):
                self._tabs.release_tab(int(record["tab_id"]), assigned_task_id)

    def decompose_objective(
        self,
        *,
        objective: str,
        test_command: str = "",
        needs_implementation: bool = True,
        target_files: list[str] | None = None,
        extra_browser_urls: list[str] | None = None,
        desktop_operations: list[dict[str, Any]] | None = None,
        inspect_intellij: bool = True,
    ) -> list[dict[str, Any]]:
        """Decompose a complex goal into independent parallelizable waves + dependent stages."""
        clean_goal = str(objective or "").strip()
        subtasks: list[dict[str, Any]] = [
            {
                "id": "chatgpt_research",
                "kind": "chatgpt_web",
                "wave": 1,
                "resource_type": "tab",
                "application": "ChatGPT",
                "prompt": (
                    f"Engineering Objective:\n{clean_goal}\n\n"
                    f"Target files: {', '.join(target_files or ['TBD'])}\n"
                    "Provide a concrete implementation and verification strategy."
                ),
            }
        ]
        if inspect_intellij:
            subtasks.append({
                "id": "intellij_context",
                "kind": "intellij_inspect",
                "wave": 1,
                "resource_type": "intellij_http",
                "application": "IntelliJ IDEA",
            })
        if str(test_command or "").strip():
            subtasks.append({
                "id": "baseline_terminal_tests",
                "kind": "terminal_test",
                "wave": 1,
                "resource_type": "terminal",
                "command": str(test_command).strip(),
            })
        for idx, url in enumerate(extra_browser_urls or [], start=1):
            subtasks.append({
                "id": f"browser_research_{idx}",
                "kind": "browser_research",
                "wave": 1,
                "resource_type": "tab",
                "application": "Chrome",
                "url": str(url).strip(),
            })
        for idx, dop in enumerate(desktop_operations or [], start=1):
            subtasks.append({
                "id": f"desktop_op_{idx}",
                "kind": "desktop_operation",
                "wave": int(dop.get("wave", 2) or 2),
                "resource_type": "window",
                **dop,
            })
        if needs_implementation:
            subtasks.append({
                "id": "antigravity_implement",
                "kind": "antigravity_implement",
                "wave": 2,
                "resource_type": "window",
                "application": "Antigravity",
                "target_files": list(target_files or []),
            })
        if str(test_command or "").strip() and needs_implementation:
            subtasks.append({
                "id": "final_terminal_verify",
                "kind": "terminal_test",
                "wave": 3,
                "resource_type": "terminal",
                "command": str(test_command).strip(),
            })
        return subtasks

    def run_multi_app_workflow(
        self,
        *,
        objective: str,
        test_command: str = "",
        needs_implementation: bool = True,
        target_files: list[str] | None = None,
        extra_browser_urls: list[str] | None = None,
        desktop_operations: list[dict[str, Any]] | None = None,
        inspect_intellij: bool = True,
        intellij_inspector: Callable[[], dict[str, Any]] | None = None,
        max_workers: int = 5,
        task_id: str | None = None,
        worker_id: str | None = None,
    ) -> dict[str, Any]:
        """Execute independent subtasks concurrently across Chrome, Antigravity, IntelliJ, Terminal & UI apps."""
        clean_goal = str(objective or "").strip()
        if not clean_goal:
            return {"ok": False, "status": "invalid_objective", "message": "Objective is required."}

        parent_task_id = task_id or f"multi-{uuid.uuid4().hex[:10]}"
        subtasks = self.decompose_objective(
            objective=clean_goal,
            test_command=test_command,
            needs_implementation=needs_implementation,
            target_files=target_files,
            extra_browser_urls=extra_browser_urls,
            desktop_operations=desktop_operations,
            inspect_intellij=inspect_intellij,
        )

        def _default_intellij_inspect() -> dict[str, Any]:
            import intellij_guarded_edit
            if hasattr(intellij_guarded_edit, "fetch_intellij_context"):
                return intellij_guarded_edit.fetch_intellij_context(timeout=2.0)
            return {"ok": False, "status": "intellij_inspector_unavailable"}

        ij_probe = intellij_inspector or _default_intellij_inspect
        waves: dict[int, list[dict[str, Any]]] = {}
        for st in subtasks:
            waves.setdefault(int(st.get("wave", 1)), []).append(st)

        results: dict[str, dict[str, Any]] = {}
        parallel_batches: list[dict[str, Any]] = []
        active_concurrency_lock = threading.Lock()
        active_workers = 0
        peak_concurrency = 0
        all_files: set[str] = set()
        unresolved: list[str] = []

        def _run_one(sub: dict[str, Any]) -> tuple[str, dict[str, Any]]:
            nonlocal active_workers, peak_concurrency
            sub_id = sub["id"]
            sub_task_id = f"{parent_task_id}:{sub_id}"
            sub_worker_id = f"{worker_id or 'pool'}-{sub_id}"
            with active_concurrency_lock:
                active_workers += 1
                peak_concurrency = max(peak_concurrency, active_workers)

            try:
                self._send_heartbeat(parent_task_id, worker_id)
                kind = sub["kind"]
                if kind == "chatgpt_web":
                    ckpt: dict[str, Any] = {}
                    return sub_id, self._ui.interact_prompt(
                        task_id=sub_task_id,
                        application="ChatGPT",
                        prompt=sub["prompt"],
                        worker_id=sub_worker_id,
                        checkpoint=ckpt,
                    )
                if kind == "intellij_inspect":
                    return sub_id, ij_probe()
                if kind == "terminal_test":
                    return sub_id, self._terminal(sub["command"], workspace_root=self._workspace_root)
                if kind == "browser_research":
                    open_res = self._ui._browser("Chrome", "OPEN_TAB", {"url": sub["url"], "active": False})
                    if not open_res.get("ok"):
                        return sub_id, open_res
                    tid = open_res.get("tabId") or (open_res.get("data") or {}).get("tabId")
                    if isinstance(tid, int):
                        claim = self._tabs.claim_tab(tid, sub_task_id, sub_worker_id)
                        if not claim.get("ok"):
                            return sub_id, claim
                        try:
                            return sub_id, self._ui._browser("Chrome", "READ_PAGE_CONTENT", {"tabId": tid})
                        finally:
                            self._tabs.release_tab(tid, sub_task_id)
                    return sub_id, open_res
                if kind == "desktop_operation":
                    return sub_id, self._ui.perform_operation(
                        task_id=sub_task_id,
                        application=str(sub.get("application", "")),
                        operation=str(sub.get("operation", "read_state")),
                        target=str(sub.get("target", "")),
                        value=str(sub.get("value", "")),
                        category=str(sub.get("category", "")),
                        worker_id=sub_worker_id,
                    )
                if kind == "antigravity_implement":
                    cg_out = (results.get("chatgpt_research") or {}).get("response", "")
                    ij_out = results.get("intellij_context") or {}
                    inst = (
                        f"Implement engineering objective:\n{clean_goal}\n\n"
                        f"Research notes:\n{str(cg_out)[:2400]}\n"
                        f"Active IDE file: {ij_out.get('fileName') or ij_out.get('relativeFilePath') or 'N/A'}"
                    )
                    ckpt_ag: dict[str, Any] = {}
                    ag_res = self._ui.interact_prompt(
                        task_id=sub_task_id,
                        application="Antigravity",
                        prompt=inst,
                        worker_id=sub_worker_id,
                        target_files=sub.get("target_files"),
                        checkpoint=ckpt_ag,
                    )
                    for mf in (ag_res.get("files_modified") or []):
                        all_files.add(mf)
                    return sub_id, ag_res
                return sub_id, {"ok": False, "status": "unknown_subtask_kind"}
            finally:
                with active_concurrency_lock:
                    active_workers = max(0, active_workers - 1)

        pool_size = max(1, min(int(max_workers), 6))
        for wave_num in sorted(waves.keys()):
            wave_items = waves[wave_num]
            t_w0 = time.perf_counter()
            if len(wave_items) == 1 or pool_size == 1:
                for st in wave_items:
                    sid, out = _run_one(st)
                    results[sid] = out
            else:
                with ThreadPoolExecutor(max_workers=min(pool_size, len(wave_items))) as pool:
                    fut_map = {pool.submit(_run_one, st): st["id"] for st in wave_items}
                    for fut in as_completed(fut_map):
                        sid = fut_map[fut]
                        try:
                            sid_res, out = fut.result()
                            results[sid_res] = out
                        except Exception as exc:
                            results[sid] = {"ok": False, "status": "worker_exception", "message": str(exc)}
            parallel_batches.append({
                "wave": wave_num,
                "subtasks": [s["id"] for s in wave_items],
                "elapsed_ms": round((time.perf_counter() - t_w0) * 1000.0, 3),
            })

        for sid, res in results.items():
            if not res.get("ok"):
                unresolved.append(f"{sid}: {res.get('diagnostic_status') or res.get('status') or res.get('message')}")

        overall_ok = all(bool(results.get(s["id"], {}).get("ok")) for s in subtasks if s["kind"] != "intellij_inspect")
        return {
            "ok": overall_ok,
            "status": "completed" if overall_ok else "partial_or_blocked",
            "task_id": parent_task_id,
            "objective": clean_goal,
            "subtasks": results,
            "parallel_batches": parallel_batches,
            "peak_concurrency": peak_concurrency,
            "input_lock_stats": GLOBAL_DESKTOP_INPUT_LOCK.snapshot_stats(),
            "pattern_memory_count": len(self._ui.pattern_memory.snapshot_all()),
            "files_modified": sorted(all_files),
            "unresolved_issues": unresolved,
        }

    def escalate_and_resolve(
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
        task_id: str | None = None,
        worker_id: str | None = None,
        cancel_event: threading.Event | None = None,
    ) -> dict[str, Any]:
        """Run automatic local-first resolution with bounded external AI escalation."""
        assigned_task_id = task_id or f"esc-{uuid.uuid4().hex[:10]}"
        result = self._escalation.execute_escalation(
            objective=objective,
            error_summary=error_summary,
            code_excerpt=code_excerpt,
            target_files=target_files,
            test_command=test_command,
            needs_code_changes=needs_code_changes,
            local_diagnoser=local_diagnoser,
            local_recoverer=local_recoverer,
            validator_fn=validator_fn,
            parallel_research_urls=parallel_research_urls,
            require_test_verification=require_test_verification,
            task_id=assigned_task_id,
            worker_id=worker_id,
            cancel_event=cancel_event,
            heartbeat_fn=lambda: self._send_heartbeat(assigned_task_id, worker_id),
        )
        self._record_action(assigned_task_id, worker_id, "external_ai_escalation", "escalate_and_resolve", result)
        if result.get("status") == "waiting_user":
            self._transition_terminal_or_waiting(assigned_task_id, worker_id, "waiting_user", str(result.get("message") or "waiting_user"))
        elif result.get("ok"):
            self._transition_terminal_or_waiting(assigned_task_id, worker_id, "completed", "Resolved and verified.")
        elif result.get("status") != "task_cancelled":
            self._transition_terminal_or_waiting(assigned_task_id, worker_id, "failed", str(result.get("message") or "Escalation failed."))
        return result

    def recover_unfinished_task(
        self,
        *,
        task_id: str,
        worker_id: str,
        completion_reader: Callable[[], dict[str, Any]] | None = None,
        cancel_event: threading.Event | None = None,
    ) -> dict[str, Any]:
        """Recover an interrupted or lease-expired task strictly from backend AgentTask checkpoint."""
        from reliability_engine import ActionStatus, CheckpointManager

        cm = CheckpointManager(self._store, lease_seconds=self._lease_seconds)
        lease_res = cm.acquire_recovery_lease(task_id, worker_id)
        if not lease_res.get("ok"):
            return {
                "ok": False,
                "status": lease_res.get("status", "lease_acquisition_failed"),
                "task_id": task_id,
                "worker_id": worker_id,
                "message": lease_res.get("message") or "Could not acquire exclusive recovery lease.",
            }

        task_row, ckpt = cm.load_authoritative(task_id, worker_id=worker_id)
        if not isinstance(task_row, dict):
            return {"ok": False, "status": "task_not_found", "task_id": task_id}
        if str(task_row.get("status", "")).strip().lower() == "waiting_user":
            return {"ok": False, "status": "waiting_user", "task_id": task_id, "message": "Task paused waiting for user."}
        if cancel_event is not None and cancel_event.is_set():
            return {"ok": False, "status": "task_cancelled", "task_id": task_id}

        # Verify any UNCERTAIN submitted prompts via live UI before continuing/resubmitting
        sub_prompts = ckpt.get("submitted_prompts") if isinstance(ckpt.get("submitted_prompts"), dict) else {}
        actions_state = ckpt.get("actions_state") if isinstance(ckpt.get("actions_state"), dict) else {}
        uncertain_verifications: list[dict[str, Any]] = []
        for k, entry in list(sub_prompts.items()):
            if isinstance(entry, dict) and entry.get("status") in ("submitted", "awaiting_response", "prepared", "uncertain"):
                tid = entry.get("tabId")
                if isinstance(tid, int):
                    page = self._ui._browser("Chrome", "READ_PAGE_CONTENT", {"tabId": tid})
                    cg = page.get("chatgpt") or {}
                    live_resp = str(cg.get("latestAssistantMessage") or "").strip()
                    if page.get("ok") and not cg.get("isGenerating") and live_resp:
                        entry["status"] = "completed"
                        entry["response"] = live_resp
                        cm.mark_action(task_id, ckpt, f"prompt:{k}", ActionStatus.COMPLETED, worker_id=worker_id, meta={"tabId": tid})
                        uncertain_verifications.append({"key": k, "verified_state": "completed_on_live_tab"})
                    elif page.get("ok") and cg.get("isGenerating"):
                        cm.mark_action(task_id, ckpt, f"prompt:{k}", ActionStatus.UNCERTAIN, worker_id=worker_id, meta={"tabId": tid})
                        uncertain_verifications.append({"key": k, "verified_state": "still_generating_do_not_resubmit"})
        # Sync restored chatgpt_plan into engineering_delegation BEFORE transactional persist
        ed = ckpt.get("engineering_delegation")
        if isinstance(ed, dict):
            collected = ed.setdefault("collected_outputs", {})
            if not collected.get("chatgpt_plan"):
                for entry in sub_prompts.values():
                    if isinstance(entry, dict) and entry.get("status") == "completed" and entry.get("response"):
                        collected["chatgpt_plan"] = entry["response"]
                        break
        # Persist repaired/updated checkpoint transactionally before resuming
        cm.persist(task_id, ckpt, worker_id=worker_id)
        if isinstance(task_row.get("goal"), str) and task_row["goal"].strip():
            goal_str = task_row["goal"]
            ed_inputs = (ckpt.get("engineering_delegation") or {}).get("inputs") or {}
            resumed = self.run_workflow(
                objective=goal_str,
                test_command=str(ed_inputs.get("test_command") or "pytest"),
                needs_implementation=bool(ed_inputs.get("target_files") is not None),
                target_files=ed_inputs.get("target_files") or None,
                task_id=task_id,
                worker_id=worker_id,
                completion_reader=completion_reader,
            )
            return {
                **resumed,
                "recovery_status": ckpt.get("recovery_status", "resumed"),
                "uncertain_verifications": uncertain_verifications,
            }
        return {
            "ok": True,
            "status": "checkpoint_recovered",
            "task_id": task_id,
            "recovery_status": ckpt.get("recovery_status"),
            "checkpoint": ckpt,
            "uncertain_verifications": uncertain_verifications,
        }

    def detect_and_recover_failure(
        self,
        *,
        task_id: str,
        worker_id: str | None = None,
        failure_source: str,
        failure_result: dict[str, Any],
        objective: str,
        target_files: list[str] | None = None,
        test_command: str = "",
        local_recoverer: Callable[[dict[str, Any]], dict[str, Any]] | None = None,
        validator_fn: Callable[[], dict[str, Any]] | None = None,
        cancel_event: threading.Event | None = None,
    ) -> dict[str, Any]:
        """Classify operational failures and route between non-escalating pause, local recovery, or external AI escalation."""
        status_str = str(failure_result.get("status") or "").strip().casefold()
        diag_str = str(failure_result.get("diagnostic_status") or "").strip().casefold()

        # Never escalate intentional pause, auth, CAPTCHA, or cancellation states
        if cancel_event is not None and cancel_event.is_set() or status_str in ("cancelled", "task_cancelled"):
            return {"ok": False, "status": "task_cancelled", "escalated": False, "task_id": task_id}
        if status_str in ("waiting_user", "auth_or_security_challenge", "captcha_detected", "login_required", "mfa_required", "approval_required", "isolated_desktop_session") or diag_str == "user_intervention_required":
            return {
                "ok": False,
                "status": "waiting_user",
                "escalated": False,
                "reason": status_str or diag_str,
                "task_id": task_id,
                "message": str(failure_result.get("message") or "Manual user intervention/auth required; never escalated."),
            }

        err_msg = str(failure_result.get("message") or failure_result.get("stderr") or status_str or "failure")
        return self.escalate_and_resolve(
            objective=objective,
            error_summary=f"[{failure_source}] status={status_str}: {err_msg}",
            target_files=target_files,
            test_command=test_command,
            needs_code_changes=bool(target_files),
            local_recoverer=local_recoverer,
            validator_fn=validator_fn,
            task_id=task_id,
            worker_id=worker_id,
            cancel_event=cancel_event,
        )

    def _rollback_applied_edits(
        self,
        *,
        project_id: int,
        task_id: str | None,
        worker_id: str | None,
        applied_history: list[dict[str, Any]],
        round_index: int,
        batch_request_fn: Callable[..., dict[str, Any]] | None = None,
        rollback_fn: Callable[..., dict[str, Any]] | None = None,
    ) -> dict[str, Any]:
        """Restore pre-edit contents using expectedCurrentHash=appliedContentHash so newer user edits are never overwritten."""
        if not applied_history:
            return {"ok": True, "status": "nothing_to_rollback", "restored_files": []}

        # Keep earliest pre-edit state and latest appliedContentHash per relativePath
        per_file: dict[str, dict[str, Any]] = {}
        for item in applied_history:
            rel = str(item.get("relativePath") or "").replace("\\", "/")
            if not rel:
                continue
            if rel not in per_file:
                per_file[rel] = {
                    "relativePath": rel,
                    "preContent": item.get("preContent"),
                    "appliedContentHash": item.get("appliedContentHash"),
                }
            else:
                per_file[rel]["appliedContentHash"] = item.get("appliedContentHash")

        restore_edits: list[dict[str, Any]] = []
        for rel, info in per_file.items():
            if info.get("preContent") is None or not info.get("appliedContentHash"):
                return {
                    "ok": False,
                    "status": "rollback_missing_snapshot",
                    "unresolved": True,
                    "message": f"Missing pre-edit snapshot or appliedContentHash for {rel}.",
                }
            restore_edits.append(
                {
                    "relativeFilePath": rel,
                    "newContent": info["preContent"],
                    "expectedCurrentHash": info["appliedContentHash"],
                    "reason": f"Step 49D guarded rollback after validation failure (round {round_index})",
                }
            )

        if rollback_fn is not None:
            res = rollback_fn(
                project_id=project_id,
                task_id=task_id,
                worker_id=worker_id,
                edits=restore_edits,
            )
        else:
            res = self.apply_guarded_batch_proposal(
                project_id=project_id,
                task_id=task_id,
                worker_id=worker_id,
                edits=restore_edits,
                idempotency_key=f"step49d-rollback:{task_id or 'local'}:r{round_index}",
                request_fn=batch_request_fn,
            )

        if not isinstance(res, dict) or not res.get("ok"):
            status_val = str((res or {}).get("status") or "rollback_failed") if isinstance(res, dict) else "rollback_failed"
            return {
                "ok": False,
                "status": status_val,
                "unresolved": True,
                "message": str((res or {}).get("message") or "Guarded rollback failed or conflicted with newer edits.") if isinstance(res, dict) else "Guarded rollback failed.",
                "raw": res,
            }
        return {
            "ok": True,
            "status": "rolled_back",
            "unresolved": False,
            "restored_files": [e["relativeFilePath"] for e in restore_edits],
            "raw": res,
        }


    def run_guarded_engineering_workflow(
        self,
        *,
        project_id: int,
        objective: str,
        test_command: str,
        target_files: list[str] | None = None,
        max_fix_iterations: int = 2,
        task_id: str | None = None,
        worker_id: str | None = None,
        requires_approval: bool = False,
        approval_granted: bool = False,
        requires_dependency_or_network: bool = False,
        allowed_paths: list[str] | None = None,
        protected_paths: list[str] | None = None,
        authoritative_policy: dict[str, Any] | None = None,
        proposal_fn: Callable[[dict[str, Any], dict[str, Any], int], list[dict[str, Any]] | dict[str, Any]] | None = None,
        context_request_fn: Callable[..., dict[str, Any]] | None = None,
        intellij_context_fn: Callable[[], dict[str, Any]] | None = None,
        batch_request_fn: Callable[..., dict[str, Any]] | None = None,
        validation_runner: Callable[..., dict[str, Any]] | None = None,
        rollback_fn: Callable[..., dict[str, Any]] | None = None,
        cancel_event: threading.Event | None = None,
        checkpoint: dict[str, Any] | None = None,
    ) -> dict[str, Any]:
        """Execute Step 49D end-to-end guarded autonomous engineering workflow."""
        clean_goal = redact_secrets(str(objective or "")).strip()
        clean_cmd = str(test_command or "").strip()
        if not project_id or not clean_goal or not clean_cmd:
            return {"ok": False, "status": "invalid_request", "message": "project_id, objective, and test_command are required."}

        if isinstance(authoritative_policy, dict):
            pol_proj = int(authoritative_policy.get("project_id") or 0)
            if pol_proj and pol_proj != int(project_id or 0):
                return {"ok": False, "status": "policy_project_mismatch", "message": "Authoritative policy project mismatch."}
            if authoritative_policy.get("allowed_paths") is not None:
                allowed_paths = [str(p) for p in authoritative_policy["allowed_paths"] if str(p or "").strip()]
            if authoritative_policy.get("protected_paths") is not None:
                protected_paths = [str(p) for p in authoritative_policy["protected_paths"] if str(p or "").strip()]
            if authoritative_policy.get("target_files") is not None:
                target_files = [str(p) for p in authoritative_policy["target_files"] if str(p or "").strip()]
            if authoritative_policy.get("validation_command"):
                clean_cmd = str(authoritative_policy["validation_command"]).strip()
            if authoritative_policy.get("max_fix_iterations") is not None:
                max_fix_iterations = int(authoritative_policy["max_fix_iterations"])
            if authoritative_policy.get("requires_approval") is not None:
                requires_approval = bool(requires_approval or authoritative_policy.get("requires_approval"))
            if authoritative_policy.get("allow_network") or authoritative_policy.get("allow_package_install"):
                requires_dependency_or_network = True

        max_rounds = max(0, min(int(max_fix_iterations), 5))
        stages_completed: list[str] = []
        applied_history: list[dict[str, Any]] = []
        failed_proposal_fingerprints: set[str] = set()
        latest_failure_output = ""

        def _save_stage_ckpt(stage_name: str, step_num: int, status_val: str, extra: dict[str, Any] | None = None) -> None:
            if not task_id:
                return
            rec = {
                "progress": step_num,
                "assigned_worker": worker_id or "autonomous_worker",
                "status": status_val,
                "completion_state": status_val,
                "step49d": {"stage": stage_name, "status": status_val, **(extra or {})},
            }
            payload = {"step49d": rec["step49d"]}
            self._persist_task_state(task_id, rec, worker_id=worker_id, checkpoint=payload, last_action=stage_name, verification_note=stage_name)

        def _check_cancel_and_lease(stage_name: str) -> dict[str, Any] | None:
            if cancel_event is not None and cancel_event.is_set():
                return {"ok": False, "status": "task_cancelled", "stage": stage_name}
            if task_id and worker_id:
                self._send_heartbeat(task_id, worker_id)
            return None

        # 1. PROJECT_DISCOVERY + CONTEXT_COLLECTION + FRESHNESS_VALIDATION
        cancelled = _check_cancel_and_lease("CONTEXT_COLLECTION")
        if cancelled:
            return cancelled

        unified_ctx = self.collect_unified_project_context(
            project_id=project_id,
            objective=clean_goal,
            target_files=target_files,
            task_id=task_id,
            worker_id=worker_id,
            context_request_fn=context_request_fn,
            intellij_context_fn=intellij_context_fn,
        )
        if not unified_ctx.get("ok"):
            _save_stage_ckpt("FRESHNESS_VALIDATION", 1, str(unified_ctx.get("status") or "context_unavailable"))
            return {
                "ok": False,
                "status": unified_ctx.get("status", "context_unavailable"),
                "stage": "FRESHNESS_VALIDATION",
                "message": unified_ctx.get("message", "Unified project context unavailable or stale."),
            }
        stages_completed.extend(["PROJECT_DISCOVERY", "CONTEXT_COLLECTION", "FRESHNESS_VALIDATION"])

        # 2. EVIDENCE_COLLECTION + ROOT_CAUSE_ANALYSIS + IMPACT_ANALYSIS + EXECUTION_PLAN
        diag_stage = self.run_evidence_diagnosis_stage(
            project_id=project_id,
            task_id=task_id,
            worker_id=worker_id,
            objective=clean_goal,
            failure_output=latest_failure_output,
            target_files=target_files,
            context_request_fn=lambda _ep, _p: unified_ctx,
            intellij_context_fn=intellij_context_fn,
        )
        if not diag_stage.get("ok"):
            return {
                "ok": False,
                "status": diag_stage.get("status", "diagnosis_failed"),
                "stage": "ROOT_CAUSE_ANALYSIS",
            }
        diagnosis = diag_stage["diagnosis"]
        stages_completed.extend(["EVIDENCE_COLLECTION", "ROOT_CAUSE_ANALYSIS", "IMPACT_ANALYSIS", "EXECUTION_PLAN"])

        # Pre-edit content map from unified context for guarded rollback & diff preview
        pre_contents: dict[str, str] = {}
        for entry in unified_ctx.get("prioritizedFiles") or []:
            if isinstance(entry, dict) and entry.get("relativePath") and entry.get("content") is not None:
                pre_contents[str(entry["relativePath"]).replace("\\", "/")] = str(entry["content"])

        def _build_diff_preview(bound_edits: list[dict[str, Any]]) -> str:
            parts: list[str] = []
            for item in bound_edits:
                rel = str(item.get("relativeFilePath") or "")
                old_lines = pre_contents.get(rel, "").splitlines(keepends=True)
                new_lines = str(item.get("newContent") or "").splitlines(keepends=True)
                diff_lines = list(difflib.unified_diff(old_lines, new_lines, fromfile=f"a/{rel}", tofile=f"b/{rel}"))
                diff_text = "".join(diff_lines) if diff_lines else f"(no textual diff for {rel})"
                parts.append(f"File: {rel} (expectedSha256: {item.get('expectedCurrentHash')})\n{diff_text}")
            combined = "\n\n".join(parts)
            return combined[:3800] if len(combined) > 3800 else combined

        def _proposal_matches_hashes(prop: dict[str, Any] | None, current_hashes: dict[str, Any]) -> bool:
            if not isinstance(prop, dict):
                return False
            prop_edits = prop.get("edits")
            if not isinstance(prop_edits, list) or not prop_edits:
                return False
            for item in prop_edits:
                if not isinstance(item, dict):
                    return False
                rel = str(item.get("relativeFilePath") or "").replace("\\", "/")
                exp_hash = str(item.get("expectedCurrentHash") or "").strip()
                cur_hash = str((current_hashes or {}).get(rel) or "").strip()
                if not exp_hash or exp_hash != cur_hash:
                    return False
            return True

        ckpt_step49d = {}
        if isinstance(checkpoint, dict):
            if isinstance(checkpoint.get("step49d"), dict):
                ckpt_step49d = checkpoint["step49d"]
            elif isinstance(checkpoint.get("engineering_delegation"), dict) and isinstance(checkpoint["engineering_delegation"].get("step49d"), dict):
                ckpt_step49d = checkpoint["engineering_delegation"]["step49d"]
        persisted_proposal = ckpt_step49d.get("proposal") if isinstance(ckpt_step49d.get("proposal"), dict) else None
        approved_approval_id: str | None = None
        approved_bound_edits: list[dict[str, Any]] | None = None

        # 3. READ-ONLY PROPOSAL GENERATION & APPROVAL_IF_REQUIRED
        if requires_approval or requires_dependency_or_network:
            file_hash_map = unified_ctx.get("fileHashes") or {}
            if not approval_granted and task_id and hasattr(self._store, "list_approvals"):
                try:
                    listed = self._store.list_approvals(task_id)
                    approvals = listed.get("approvals") if isinstance(listed, dict) else []
                    if isinstance(approvals, list):
                        for ap in approvals:
                            if not isinstance(ap, dict):
                                continue
                            if ap.get("status") in ("APPROVED", "EXECUTING") and persisted_proposal:
                                exp_key = f"eng-proposal:{task_id}:{persisted_proposal.get('proposal_fp', '')[:16]}"
                                if ap.get("idempotency_key") == exp_key or ap.get("approval_id") == persisted_proposal.get("approval_id"):
                                    approval_granted = True
                                    approved_approval_id = str(ap.get("approval_id") or "")
                                    break
                except Exception:
                    pass

            if approval_granted:
                if not persisted_proposal or not isinstance(persisted_proposal.get("edits"), list) or not persisted_proposal["edits"]:
                    self._transition_terminal_or_waiting(task_id, worker_id, "failed", "Missing persisted proposal for approved execution.")
                    return {"ok": False, "status": "missing_persisted_proposal", "stage": "APPROVAL_IF_REQUIRED", "stages_completed": stages_completed}
                if not _proposal_matches_hashes(persisted_proposal, file_hash_map):
                    _save_stage_ckpt("APPROVAL_IF_REQUIRED", 3, "waiting_user", {"stages_completed": stages_completed, "stale_proposal": True})
                    self._transition_terminal_or_waiting(task_id, worker_id, "waiting_user", "Approved proposal invalidated because file hashes changed; fresh proposal required.")
                    return {"ok": False, "status": "stale_proposal_hash_mismatch", "stage": "APPROVAL_IF_REQUIRED", "stages_completed": stages_completed}
                approved_bound_edits = list(persisted_proposal["edits"])
                approved_approval_id = approved_approval_id or str(persisted_proposal.get("approval_id") or "")
                if approved_approval_id and task_id and worker_id and hasattr(self._store, "begin_approved_execution"):
                    beg = self._store.begin_approved_execution(
                        task_id,
                        approved_approval_id,
                        worker_id=worker_id,
                        payload_hash=str(persisted_proposal.get("payload_hash") or ""),
                    )
                    if not isinstance(beg, dict) or not beg.get("ok"):
                        self._transition_terminal_or_waiting(task_id, worker_id, "failed", "Approved execution authorization failed.")
                        return {"ok": False, "status": "approval_begin_failed", "stage": "APPROVAL_IF_REQUIRED", "stages_completed": stages_completed}
            else:
                if not _proposal_matches_hashes(persisted_proposal, file_hash_map):
                    if proposal_fn is None:
                        return {
                            "ok": False,
                            "status": "missing_proposal_fn",
                            "stage": "EXECUTION_PLAN",
                            "stages_completed": stages_completed,
                        }
                    raw_proposal = proposal_fn(unified_ctx, diagnosis, 0)
                    if isinstance(raw_proposal, dict) and raw_proposal.get("ok") is False:
                        prop_status = str(raw_proposal.get("status") or "proposal_failed")
                        if prop_status == "waiting_user":
                            self._transition_terminal_or_waiting(
                                task_id,
                                worker_id,
                                "waiting_user",
                                str(raw_proposal.get("message") or "Proposal provider requires user action."),
                            )
                            return {
                                "ok": False,
                                "status": "waiting_user",
                                "reason": str(raw_proposal.get("reason") or "provider_waiting_user"),
                                "stage": "EXECUTION_PLAN",
                                "stages_completed": stages_completed,
                            }
                        self._transition_terminal_or_waiting(
                            task_id,
                            worker_id,
                            "failed",
                            str(raw_proposal.get("message") or f"Proposal provider failed: {prop_status}"),
                        )
                        return {
                            "ok": False,
                            "status": prop_status,
                            "message": raw_proposal.get("message"),
                            "stages_completed": stages_completed,
                        }
                    edits = list(raw_proposal.get("edits") or []) if isinstance(raw_proposal, dict) else (list(raw_proposal) if isinstance(raw_proposal, list) else [])
                    if not edits:
                        self._transition_terminal_or_waiting(task_id, worker_id, "failed", "Proposal produced no edits.")
                        return {"ok": False, "status": "empty_proposal", "stages_completed": stages_completed}

                    policy_res = validate_proposal_paths_and_bind_hashes(
                        edits,
                        file_hash_map=file_hash_map,
                        allowed_paths=allowed_paths,
                        protected_paths=protected_paths,
                        ignore_provider_hashes=True,
                    )
                    if not policy_res.get("ok"):
                        self._transition_terminal_or_waiting(
                            task_id,
                            worker_id,
                            "failed",
                            str(policy_res.get("message") or "Proposal violated engineering path/hash policy."),
                        )
                        return {
                            "ok": False,
                            "status": policy_res.get("status", "policy_violation"),
                            "message": policy_res.get("message"),
                            "stages_completed": stages_completed,
                        }
                    bound_edits = list(policy_res["edits"])
                    canonical_bound = [
                        {
                            "relativeFilePath": e["relativeFilePath"],
                            "newContent": e["newContent"],
                            "expectedCurrentHash": e["expectedCurrentHash"],
                        }
                        for e in bound_edits
                    ]
                    proposal_fp = hashlib.sha256(json.dumps(canonical_bound, sort_keys=True).encode("utf-8")).hexdigest()
                    diff_preview = _build_diff_preview(bound_edits)
                    persisted_proposal = {
                        "proposal_fp": proposal_fp,
                        "edits": bound_edits,
                        "diff_preview": diff_preview,
                        "affected_files": [e["relativeFilePath"] for e in bound_edits],
                    }
                    _save_stage_ckpt("PROPOSAL_GENERATED", 3, "running", {"stages_completed": stages_completed, "proposal": persisted_proposal, "proposal_fp": proposal_fp})

                proposal_fp = str(persisted_proposal["proposal_fp"])
                bound_edits = list(persisted_proposal["edits"])
                diff_preview = str(persisted_proposal.get("diff_preview") or _build_diff_preview(bound_edits))
                idem_key = f"eng-proposal:{task_id}:{proposal_fp[:16]}" if task_id else f"eng-proposal:{proposal_fp[:16]}"
                approval_id = str(persisted_proposal.get("approval_id") or "")
                payload_hash = str(persisted_proposal.get("payload_hash") or "")

                persisted_proposal["idempotency_key"] = idem_key
                _save_stage_ckpt(
                    "APPROVAL_IF_REQUIRED",
                    3,
                    "waiting_user",
                    {
                        "stages_completed": stages_completed,
                        "proposal": persisted_proposal,
                        "proposal_fp": proposal_fp,
                        "idempotency_key": idem_key,
                    },
                )

                if task_id and hasattr(self._store, "prepare_approval"):
                    prep = self._store.prepare_approval(
                        task_id,
                        action_type="guarded_batch_edit",
                        resource_or_destination=", ".join(e["relativeFilePath"] for e in bound_edits),
                        action_preview=diff_preview,
                        payload={
                            "task_id": task_id,
                            "project_id": project_id,
                            "proposal_fp": proposal_fp,
                            "edits": bound_edits,
                        },
                        idempotency_key=idem_key,
                        risk_level="HIGH",
                        ttl_seconds=3600,
                    )
                    if not isinstance(prep, dict) or not prep.get("ok"):
                        self._transition_terminal_or_waiting(task_id, worker_id, "failed", "Failed to prepare approval request for proposal.")
                        return {
                            "ok": False,
                            "status": "approval_preparation_failed",
                            "message": (prep or {}).get("message") if isinstance(prep, dict) else "Approval preparation failed",
                            "stages_completed": stages_completed,
                        }
                    ap_obj = prep.get("approval") if isinstance(prep.get("approval"), dict) else {}
                    approval_id = str(ap_obj.get("approval_id") or approval_id)
                    payload_hash = str(ap_obj.get("payload_hash") or payload_hash)
                    persisted_proposal["approval_id"] = approval_id
                    persisted_proposal["payload_hash"] = payload_hash
                    if prep.get("status") != "approval_required":
                        self._transition_terminal_or_waiting(task_id, worker_id, "waiting_user", "Approval required before guarded edits or dependency/network actions.")
                else:
                    self._transition_terminal_or_waiting(task_id, worker_id, "waiting_user", "Approval required before guarded edits or dependency/network actions.")

                return {
                    "ok": False,
                    "status": "waiting_user",
                    "reason": "approval_required",
                    "stage": "APPROVAL_IF_REQUIRED",
                    "approval_id": approval_id,
                    "proposal_fp": proposal_fp,
                    "payload_hash": payload_hash,
                    "proposal": persisted_proposal,
                    "stages_completed": stages_completed,
                }

        if proposal_fn is None and approved_bound_edits is None:
            return {
                "ok": False,
                "status": "missing_proposal_fn",
                "stage": "GUARDED_BATCH_EDIT",
                "stages_completed": stages_completed,
            }

        # 4. GUARDED_BATCH_EDIT -> BUILD_AND_TEST -> FAILURE_CLASSIFICATION -> BOUNDED_CORRECTION_IF_SAFE
        for round_index in range(max_rounds + 1):
            cancelled = _check_cancel_and_lease(f"ROUND_{round_index}")
            if cancelled:
                if applied_history:
                    self._rollback_applied_edits(
                        project_id=project_id,
                        task_id=task_id,
                        worker_id=worker_id,
                        applied_history=applied_history,
                        round_index=round_index,
                        batch_request_fn=batch_request_fn,
                        rollback_fn=rollback_fn,
                    )
                return cancelled

            if round_index > 0:
                refreshed = self.collect_unified_project_context(
                    project_id=project_id,
                    objective=clean_goal,
                    target_files=target_files,
                    task_id=task_id,
                    worker_id=worker_id,
                    context_request_fn=context_request_fn,
                    intellij_context_fn=intellij_context_fn,
                )
                if not refreshed.get("ok"):
                    rb = self._rollback_applied_edits(
                        project_id=project_id,
                        task_id=task_id,
                        worker_id=worker_id,
                        applied_history=applied_history,
                        round_index=round_index,
                        batch_request_fn=batch_request_fn,
                        rollback_fn=rollback_fn,
                    )
                    self._transition_terminal_or_waiting(task_id, worker_id, "failed", "Context refresh failed during bounded correction.")
                    return {
                        "ok": False,
                        "status": refreshed.get("status", "stale_context"),
                        "stage": "BOUNDED_CORRECTION_IF_SAFE",
                        "rollback": rb,
                        "rounds_used": round_index,
                    }
                unified_ctx = refreshed
                diagnosis = self.build_evidence_based_diagnosis(
                    unified_context=unified_ctx,
                    failure_output=latest_failure_output,
                    target_files=target_files,
                )

            if round_index == 0 and approved_bound_edits is not None:
                raw_proposal = {"ok": True, "edits": approved_bound_edits}
            else:
                raw_proposal = proposal_fn(unified_ctx, diagnosis, round_index)
            if isinstance(raw_proposal, dict):
                if raw_proposal.get("ok") is False:
                    rb = self._rollback_applied_edits(
                        project_id=project_id,
                        task_id=task_id,
                        worker_id=worker_id,
                        applied_history=applied_history,
                        round_index=round_index,
                        batch_request_fn=batch_request_fn,
                        rollback_fn=rollback_fn,
                    )
                    prop_status = str(raw_proposal.get("status") or "proposal_failed")
                    if prop_status == "waiting_user":
                        self._transition_terminal_or_waiting(
                            task_id,
                            worker_id,
                            "waiting_user",
                            str(raw_proposal.get("message") or "Proposal provider requires user action."),
                        )
                        return {
                            "ok": False,
                            "status": "waiting_user",
                            "reason": str(raw_proposal.get("reason") or "provider_waiting_user"),
                            "stage": "EXECUTION_PLAN",
                            "rollback": rb,
                        }
                    self._transition_terminal_or_waiting(
                        task_id,
                        worker_id,
                        "failed",
                        str(raw_proposal.get("message") or f"Proposal provider failed: {prop_status}"),
                    )
                    return {
                        "ok": False,
                        "status": prop_status,
                        "message": raw_proposal.get("message"),
                        "rollback": rb,
                        "rounds_used": round_index,
                    }
                prop_requires_approval = bool(raw_proposal.get("requires_approval") or raw_proposal.get("requires_dependency_or_network"))
                if prop_requires_approval and not approval_granted:
                    rb = self._rollback_applied_edits(
                        project_id=project_id,
                        task_id=task_id,
                        worker_id=worker_id,
                        applied_history=applied_history,
                        round_index=round_index,
                        batch_request_fn=batch_request_fn,
                        rollback_fn=rollback_fn,
                    )
                    self._transition_terminal_or_waiting(task_id, worker_id, "waiting_user", "Proposal requires user approval.")
                    return {
                        "ok": False,
                        "status": "waiting_user",
                        "reason": "approval_required",
                        "stage": "APPROVAL_IF_REQUIRED",
                        "rollback": rb,
                    }
                edits = list(raw_proposal.get("edits") or [])
            elif isinstance(raw_proposal, list):
                edits = list(raw_proposal)
            else:
                edits = []

            if not edits:
                rb = self._rollback_applied_edits(
                    project_id=project_id,
                    task_id=task_id,
                    worker_id=worker_id,
                    applied_history=applied_history,
                    round_index=round_index,
                    batch_request_fn=batch_request_fn,
                    rollback_fn=rollback_fn,
                )
                self._transition_terminal_or_waiting(task_id, worker_id, "failed", "Proposal produced no edits.")
                return {"ok": False, "status": "empty_proposal", "rollback": rb, "rounds_used": round_index}

            canonical_for_fp = [
                {
                    "relativeFilePath": str(e.get("relativeFilePath") or e.get("relativePath") or "").replace("\\", "/"),
                    "newContent": str(e.get("newContent") or ""),
                }
                for e in edits
                if isinstance(e, dict)
            ]
            proposal_fp = hashlib.sha256(json.dumps(canonical_for_fp, sort_keys=True).encode("utf-8")).hexdigest()
            if proposal_fp in failed_proposal_fingerprints:
                rb = self._rollback_applied_edits(
                    project_id=project_id,
                    task_id=task_id,
                    worker_id=worker_id,
                    applied_history=applied_history,
                    round_index=round_index,
                    batch_request_fn=batch_request_fn,
                    rollback_fn=rollback_fn,
                )
                self._transition_terminal_or_waiting(task_id, worker_id, "failed", "Rejected duplicate failed proposal.")
                return {
                    "ok": False,
                    "status": "duplicate_failed_proposal",
                    "stage": "BOUNDED_CORRECTION_IF_SAFE",
                    "rollback": rb,
                    "rounds_used": round_index,
                }

            file_hash_map = unified_ctx.get("fileHashes") or {}
            if allowed_paths or protected_paths:
                policy_res = validate_proposal_paths_and_bind_hashes(
                    edits,
                    file_hash_map=file_hash_map,
                    allowed_paths=allowed_paths,
                    protected_paths=protected_paths,
                    ignore_provider_hashes=True,
                )
                if not policy_res.get("ok"):
                    rb = self._rollback_applied_edits(
                        project_id=project_id,
                        task_id=task_id,
                        worker_id=worker_id,
                        applied_history=applied_history,
                        round_index=round_index,
                        batch_request_fn=batch_request_fn,
                        rollback_fn=rollback_fn,
                    )
                    self._transition_terminal_or_waiting(task_id, worker_id, "failed", str(policy_res.get("message") or "Proposal violated workspace policy."))
                    return {
                        "ok": False,
                        "status": str(policy_res.get("status") or "policy_violation"),
                        "message": policy_res.get("message"),
                        "rollback": rb,
                        "rounds_used": round_index,
                    }
            normalized_edits: list[dict[str, Any]] = []
            for e in edits:
                if not isinstance(e, dict):
                    continue
                rel = str(e.get("relativeFilePath") or e.get("relativePath") or "").replace("\\", "/")
                if "preContent" in e and e["preContent"] is not None and rel not in pre_contents:
                    pre_contents[rel] = str(e["preContent"])
                elif rel not in pre_contents:
                    ws_root = str(unified_ctx.get("canonicalWorkspaceRoot") or self._workspace_root or "").strip()
                    if ws_root:
                        disk_path = (Path(ws_root) / rel).resolve()
                        try:
                            disk_path.relative_to(Path(ws_root).resolve())
                            if disk_path.is_file():
                                pre_contents[rel] = disk_path.read_text(encoding="utf-8", errors="replace")
                        except Exception:
                            pass
                normalized_edits.append(
                    {
                        "relativeFilePath": rel,
                        "newContent": str(e.get("newContent") or ""),
                        "expectedCurrentHash": e.get("expectedCurrentHash") or file_hash_map.get(rel),
                        "reason": str(e.get("reason") or f"Step 49D round {round_index}"),
                    }
                )

            cancelled = _check_cancel_and_lease(f"PRE_EDIT_{round_index}")
            if cancelled:
                if applied_history:
                    self._rollback_applied_edits(
                        project_id=project_id,
                        task_id=task_id,
                        worker_id=worker_id,
                        applied_history=applied_history,
                        round_index=round_index,
                        batch_request_fn=batch_request_fn,
                        rollback_fn=rollback_fn,
                    )
                return cancelled

            batch_res = self.apply_guarded_batch_proposal(
                project_id=project_id,
                task_id=task_id,
                worker_id=worker_id,
                edits=normalized_edits,
                idempotency_key=f"step49d:{task_id or 'local'}:r{round_index}:{proposal_fp[:12]}",
                request_fn=batch_request_fn,
            )
            if not batch_res.get("ok"):
                batch_status = str(batch_res.get("status") or "guarded_batch_failed")
                if batch_status == "approval_required":
                    self._transition_terminal_or_waiting(task_id, worker_id, "waiting_user", "Backend requires approval for guarded batch.")
                    return {"ok": False, "status": "waiting_user", "reason": "approval_required", "batch_result": batch_res}
                rb = self._rollback_applied_edits(
                    project_id=project_id,
                    task_id=task_id,
                    worker_id=worker_id,
                    applied_history=applied_history,
                    round_index=round_index,
                    batch_request_fn=batch_request_fn,
                    rollback_fn=rollback_fn,
                )
                self._transition_terminal_or_waiting(task_id, worker_id, "failed", f"Guarded batch edit failed: {batch_status}")
                return {"ok": False, "status": batch_status, "batch_result": batch_res, "rollback": rb, "rounds_used": round_index}

            stages_completed.append("GUARDED_BATCH_EDIT")
            applied_files = batch_res.get("files") if isinstance(batch_res.get("files"), list) else []
            applied_hash_by_path = {
                str(f.get("relativePath") or "").replace("\\", "/"): str(f.get("appliedContentHash") or "")
                for f in applied_files
                if isinstance(f, dict) and f.get("relativePath")
            }
            for e in normalized_edits:
                rel = e["relativeFilePath"]
                applied_hash = applied_hash_by_path.get(rel) or hashlib.sha256(e["newContent"].encode("utf-8")).hexdigest()
                applied_history.append(
                    {
                        "relativePath": rel,
                        "preContent": pre_contents.get(rel),
                        "appliedContentHash": applied_hash,
                    }
                )

            _save_stage_ckpt("GUARDED_BATCH_EDIT", 4 + round_index, "running", {"round": round_index, "files": [e["relativeFilePath"] for e in normalized_edits]})

            # Validation via guarded terminal command
            val_res = self._terminal(
                clean_cmd,
                workspace_root=unified_ctx.get("canonicalWorkspaceRoot") or None,
                runner=validation_runner,
            )
            stages_completed.append("BUILD_AND_TEST")
            _save_stage_ckpt(
                "BUILD_AND_TEST",
                4 + round_index,
                "running",
                {"round": round_index, "validation_ok": bool(val_res.get("ok")), "test_summary": val_res.get("test_summary")},
            )

            if val_res.get("ok"):
                if approved_approval_id and task_id and worker_id and hasattr(self._store, "complete_approved_execution"):
                    self._store.complete_approved_execution(
                        task_id,
                        approved_approval_id,
                        worker_id=worker_id,
                        outcome="EXECUTED",
                        detail="Guarded edits applied and validated.",
                    )
                stages_completed.extend(["FINAL_VALIDATION", "VERIFIED_COMMIT_OR_ROLLBACK", "TASK_COMPLETION"])
                _save_stage_ckpt(
                    "TASK_COMPLETION",
                    5 + round_index,
                    "completed",
                    {"rounds_used": round_index + 1, "stages_completed": stages_completed},
                )
                self._transition_terminal_or_waiting(task_id, worker_id, "completed", "Guarded edits applied and validated.")
                return {
                    "ok": True,
                    "status": "completed",
                    "rounds_used": round_index + 1,
                    "stages_completed": stages_completed,
                    "validation": val_res,
                    "batch_result": batch_res,
                }

            # Validation failed -> classify
            failed_proposal_fingerprints.add(proposal_fp)
            classification = classify_validation_failure(val_res)
            latest_failure_output = classification["summary"]
            stages_completed.append("FAILURE_CLASSIFICATION")
            _save_stage_ckpt("FAILURE_CLASSIFICATION", 4 + round_index, "running", {"round": round_index, "classification": classification})

            if classification["category"] != "code_failure" or round_index >= max_rounds:
                rb = self._rollback_applied_edits(
                    project_id=project_id,
                    task_id=task_id,
                    worker_id=worker_id,
                    applied_history=applied_history,
                    round_index=round_index,
                    batch_request_fn=batch_request_fn,
                    rollback_fn=rollback_fn,
                )
                stages_completed.append("VERIFIED_COMMIT_OR_ROLLBACK")
                if not rb.get("ok") or rb.get("unresolved"):
                    if task_id and worker_id:
                        try:
                            self._record_action(task_id, worker_id, "guarded_rollback", f"rollback_r{round_index}", rb)
                        except StaleWorkerLeaseError:
                            raise
                        except Exception:
                            pass
                    _save_stage_ckpt("VERIFIED_COMMIT_OR_ROLLBACK", 5 + round_index, "failed", {"rollback_status": "unresolved", "rollback": rb})
                    self._transition_terminal_or_waiting(task_id, worker_id, "failed", "Rollback failed or conflicted with newer edits.")
                    return {
                        "ok": False,
                        "status": "rollback_unresolved",
                        "failure_classification": classification,
                        "rollback": rb,
                        "rounds_used": round_index + 1,
                        "stages_completed": stages_completed,
                    }

                if classification["category"] in ("authentication_failure", "dependency_failure"):
                    self._transition_terminal_or_waiting(task_id, worker_id, "waiting_user", f"Validation stopped on {classification['category']}.")
                    return {
                        "ok": False,
                        "status": "waiting_user",
                        "reason": classification["category"],
                        "failure_classification": classification,
                        "rollback": rb,
                        "rounds_used": round_index + 1,
                        "stages_completed": stages_completed,
                    }

                self._transition_terminal_or_waiting(task_id, worker_id, "failed", f"Validation failed ({classification['category']}); guarded rollback completed.")
                return {
                    "ok": False,
                    "status": "failed",
                    "reason": classification["category"],
                    "failure_classification": classification,
                    "rollback": rb,
                    "rounds_used": round_index + 1,
                    "stages_completed": stages_completed,
                }

            stages_completed.append("BOUNDED_CORRECTION_IF_SAFE")

        return {"ok": False, "status": "failed", "stages_completed": stages_completed}
