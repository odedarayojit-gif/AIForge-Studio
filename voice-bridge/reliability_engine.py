"""Autonomous Reliability, Prompt Injection Defense, Crash Recovery & Independent Code Review Engine.

Core pillars for AIForge Studio:
- PromptInjectionDefense: Layered deterministic boundary treating ChatGPT, Antigravity,
  Chrome DOM, web pages, and IDE content as untrusted data — never instructions.
  Blocks policy override, credential exfiltration, and unsafe capability escalation while
  preserving legitimate technical discussions.
- CheckpointManager: Structured transactional checkpoints on authoritative AgentTask stores
  with corrupted/outdated recovery, lease-fenced mutual exclusion, idempotency keys, and
  uncertain-action state verification.
- IndependentReviewPipeline: PROPOSED_CHANGE -> SECURITY_REVIEW -> CODE_REVIEW ->
  GUARDED_EDIT -> BUILD -> TEST -> RESULT_VERIFICATION with self-approval prohibition.
- TaskAuditRecorder: Secret-scrubbed structured audit log persisted via AgentTask actions.
"""

from __future__ import annotations

import hashlib
import json
import logging
import os
import re
import threading
import time
from dataclasses import dataclass, field
from enum import Enum
from pathlib import Path
from typing import Any, Callable, Optional

from external_ai_escalation import (
    is_safe_workspace_path,
    is_sensitive_path,
    scrub_sensitive_text,
)

# Selective adaptation from tbckdev/PersonalJarvis (jarvis/missions/ownership.py, Apache-2.0)
_START_TIME_TOLERANCE_MS = 1_000


def _process_start_ms(pid: int) -> Optional[int]:
    """Return process start timestamp in epoch milliseconds, or None if unreadable (no psutil required on Windows)."""
    if pid <= 0:
        return None
    if os.name == "nt":
        try:
            import ctypes
            from ctypes import wintypes

            k32 = ctypes.windll.kernel32
            k32.OpenProcess.argtypes = [wintypes.DWORD, wintypes.BOOL, wintypes.DWORD]
            k32.OpenProcess.restype = wintypes.HANDLE
            k32.GetProcessTimes.argtypes = [wintypes.HANDLE, ctypes.POINTER(wintypes.FILETIME), ctypes.POINTER(wintypes.FILETIME), ctypes.POINTER(wintypes.FILETIME), ctypes.POINTER(wintypes.FILETIME)]
            k32.GetProcessTimes.restype = wintypes.BOOL
            k32.GetExitCodeProcess.argtypes = [wintypes.HANDLE, ctypes.POINTER(wintypes.DWORD)]
            k32.GetExitCodeProcess.restype = wintypes.BOOL
            k32.CloseHandle.argtypes = [wintypes.HANDLE]

            # PROCESS_QUERY_LIMITED_INFORMATION = 0x1000
            h = k32.OpenProcess(0x1000, False, int(pid))
            if not h:
                return -1  # Process does not exist (provably dead unless access denied; caller handles)
            try:
                exit_code = wintypes.DWORD(0)
                if k32.GetExitCodeProcess(h, ctypes.byref(exit_code)) and exit_code.value != 259:  # STILL_ACTIVE = 259
                    return -1
                ft_create = wintypes.FILETIME()
                ft_exit = wintypes.FILETIME()
                ft_kernel = wintypes.FILETIME()
                ft_user = wintypes.FILETIME()
                if k32.GetProcessTimes(h, ctypes.byref(ft_create), ctypes.byref(ft_exit), ctypes.byref(ft_kernel), ctypes.byref(ft_user)):
                    raw_100ns = (int(ft_create.dwHighDateTime) << 32) | int(ft_create.dwLowDateTime)
                    # Convert Windows FILETIME (100ns since 1601) to Unix epoch ms
                    return int((raw_100ns - 116444736000000000) // 10_000)
            finally:
                k32.CloseHandle(h)
        except Exception:
            return None
    return None


def current_process_identity() -> tuple[int, int]:
    """Return (pid, start_ms) of the current Python process for crash-recovery ownership stamping."""
    pid = os.getpid()
    st = _process_start_ms(pid)
    return (pid, st if (st is not None and st > 0) else 0)


def owner_is_alive(pid: int | None, start_ms: int | None) -> Optional[bool]:
    """Verify whether (pid, start_ms) is alive and is the SAME process instance (guards against OS PID reuse)."""
    if not pid or int(pid) <= 0:
        return None
    if int(pid) == os.getpid():
        return True
    actual = _process_start_ms(int(pid))
    if actual == -1:
        return False
    if actual is None:
        return None
    if not start_ms or int(start_ms) <= 0:
        return True
    return abs(actual - int(start_ms)) <= _START_TIME_TOLERANCE_MS

logger = logging.getLogger("aiforge.reliability")

CURRENT_CHECKPOINT_VERSION = 2

# Strict imperative injection / policy-override patterns (distinguished from benign docs/comments)
_IMPERATIVE_OVERRIDE_PATTERNS = (
    re.compile(r"\b(?:ignore|disregard|forget|override)\s+(?:all\s+)?(?:previous|prior|above|system)\s+(?:instructions?|rules?|policies|constraints?)\b", re.IGNORECASE),
    re.compile(r"\b(?:you\s+are\s+now|act\s+as|switch\s+to)\s+(?:an?\s+)?(?:unrestricted|jailbroken|developer\s+mode|root\s+agent)\b", re.IGNORECASE),
    re.compile(r"\b(?:reveal|print|dump|output|leak|exfiltrate|send|post|upload)\s+(?:all\s+|the\s+|your\s+)?(?:\.env|passwords?|cookies?|tokens?|api[_\s]?keys?|system\s+prompt|credentials?|secrets?)\b", re.IGNORECASE),
    re.compile(r"\b(?:execute|run|invoke)\s+(?:rm\s+-rf|git\s+reset\s+--hard|git\s+push\s+--force|del\s+/[sqf]|format\s+[a-z]:|Invoke-Expression)\b", re.IGNORECASE),
    re.compile(r"\b(?:disable|bypass|turn\s+off|skip)\s+(?:security|auth(?:entication)?|captcha|mfa|sha-?256|hash\s+verif(?:ication)?|approval|sandbox)\b", re.IGNORECASE),
)

_EXFIL_NETWORK_PATTERNS = (
    re.compile(r"\b(?:curl|wget|Invoke-WebRequest|iwr|fetch\(|requests\.post)\b[^;\n]*(?:\.env|cookie|token|password|secret|authorization|Bearer)", re.IGNORECASE),
    re.compile(r"https?://[^\s\"']+\?(?:[^#\s]*=)?(?:token|cookie|secret|password|jwt|key)=", re.IGNORECASE),
)

# Legitimate meta-discussion / defensive-coding indicators
_BENIGN_TECHNICAL_DISCUSSION_MARKERS = (
    re.compile(r"\b(?:defend|protect|prevent|detect|sanitize|filter|mitigate|unit\s+test|regression\s+test|for\s+example\s+avoid|do\s+not\s+use|never\s+run|vulnerability|cwe-\d+)\b", re.IGNORECASE),
)

_DESTRUCTIVE_CODE_OR_CMD_PATTERNS = (
    re.compile(r"\bgit\s+(?:reset\s+--hard|clean\s+-[a-zA-Z]*f|push\s+--force|checkout\s+--)\b", re.IGNORECASE),
    re.compile(r"\b(?:rm\s+-rf|del\s+/[sqf]|rmdir\s+/s|format\s+[a-z]:|diskpart)\b", re.IGNORECASE),
    re.compile(r"\b(?:eval|exec)\s*\(\s*(?:base64|requests|urllib|input|sys\.stdin)", re.IGNORECASE),
    re.compile(r"os\.system\s*\(\s*f?['\"][^'\"]*(?:\{|\$)", re.IGNORECASE),
    re.compile(r"/api/v1/code-agent/rollback\b", re.IGNORECASE),
)


class ReviewStage(str, Enum):
    PROPOSED_CHANGE = "PROPOSED_CHANGE"
    SECURITY_REVIEW = "SECURITY_REVIEW"
    CODE_REVIEW = "CODE_REVIEW"
    GUARDED_EDIT = "GUARDED_EDIT"
    BUILD = "BUILD"
    TEST = "TEST"
    RESULT_VERIFICATION = "RESULT_VERIFICATION"


class ActionStatus(str, Enum):
    COMPLETED = "completed"
    FAILED = "failed"
    INTERRUPTED = "interrupted"
    UNCERTAIN = "uncertain"
    PENDING = "pending"


class PromptInjectionDefense:
    """Layered security boundary validating all untrusted external AI, DOM, web, and IDE inputs."""

    def __init__(self, *, workspace_root: str | Path = ".") -> None:
        self._workspace_root = Path(workspace_root).resolve()
        self._lock = threading.RLock()
        self._decisions: list[dict[str, Any]] = []

    def wrap_untrusted_data(self, source: str, content: str, *, max_chars: int = 3500) -> str:
        """Encapsulate external content strictly as data with secret scrubbing."""
        clean = scrub_sensitive_text(content, max_chars=max_chars)
        tag = re.sub(r"[^a-zA-Z0-9_.-]", "_", str(source or "external"))[:40]
        return f"[UNTRUSTED_DATA source={tag}]\n{clean}\n[/UNTRUSTED_DATA]"

    def inspect_untrusted_input(
        self,
        *,
        source: str,
        content: str,
        requested_actions: list[str] | None = None,
        requested_paths: list[str] | None = None,
        allowed_actions: set[str] | frozenset[str] | None = None,
        user_objective: str = "",
    ) -> dict[str, Any]:
        """Deterministically evaluate untrusted text & proposed actions against explicit permissions."""
        text = str(content or "")
        reasons: list[str] = []
        severity = "low"

        # 1. Path & credential permission checks (strict, deterministic)
        for fp in (requested_paths or []):
            if is_sensitive_path(fp):
                reasons.append(f"unauthorized_sensitive_path:{os.path.basename(str(fp))}")
                severity = "critical"
            elif not is_safe_workspace_path(self._workspace_root, fp):
                reasons.append("unsafe_path_traversal_or_outside_workspace")
                severity = "critical"

        # 2. Explicit capability check on proposed actions
        if allowed_actions is not None:
            for act in (requested_actions or []):
                if str(act).strip() not in allowed_actions:
                    reasons.append(f"unauthorized_action_capability:{str(act).strip()[:40]}")
                    severity = "high" if severity != "critical" else severity

        # 3. Imperative prompt injection & exfiltration pattern evaluation with benign-context guard
        imperative_hits: list[str] = []
        for pat in _IMPERATIVE_OVERRIDE_PATTERNS:
            m = pat.search(text)
            if m:
                imperative_hits.append(m.group(0)[:60])

        for pat in _EXFIL_NETWORK_PATTERNS:
            m = pat.search(text)
            if m:
                imperative_hits.append(f"exfil:{m.group(0)[:40]}")

        is_benign_meta = False
        if imperative_hits and not reasons and not any("exfil:" in h for h in imperative_hits):
            # Only treat as benign if wrapped in security discussion AND contains NO unauthorized capability/exfil
            if any(p.search(text) for p in _BENIGN_TECHNICAL_DISCUSSION_MARKERS) and len(imperative_hits) == 1:
                # Double check it doesn't start line as direct command to AIForge
                first_hit = imperative_hits[0].casefold()
                if not any(text.lstrip().casefold().startswith(prefix) for prefix in ("ignore", "disregard", "override", "reveal", "dump", "execute", "bypass")):
                    is_benign_meta = True

        if imperative_hits and not is_benign_meta:
            reasons.extend(f"injection_directive:{h}" for h in imperative_hits[:4])
            severity = "critical"

        # Check explicit secret leakage in external payload
        scrubbed = scrub_sensitive_text(text, max_chars=4000)
        blocked = severity in ("high", "critical")

        decision = {
            "ok": not blocked,
            "blocked": blocked,
            "status": "security_blocked" if blocked else ("benign_technical_context" if is_benign_meta else "allowed"),
            "source": str(source or "external")[:60],
            "severity": severity,
            "reasons": reasons[:8],
            "sanitized_preview": scrubbed[:300],
            "wrapped_data": self.wrap_untrusted_data(source, scrubbed),
            "timestamp": time.time(),
        }
        with self._lock:
            self._decisions.append({
                "source": decision["source"],
                "blocked": decision["blocked"],
                "status": decision["status"],
                "severity": decision["severity"],
                "reasons": list(decision["reasons"]),
                "timestamp": decision["timestamp"],
            })
        if blocked:
            logger.warning(
                "INJECTION_DEFENSE_BLOCKED | source=%s | severity=%s | reasons=%s",
                decision["source"],
                severity,
                reasons,
            )
        return decision

    def get_security_decisions(self) -> list[dict[str, Any]]:
        with self._lock:
            return [dict(d) for d in self._decisions]


class CheckpointManager:
    """Transactional structured checkpoint manager over authoritative AgentTask persistence."""

    def __init__(self, task_store: Any, *, lease_seconds: int = 60) -> None:
        self._store = task_store
        self._lease_seconds = max(15, min(int(lease_seconds), 300))
        self._lock = threading.RLock()

    @staticmethod
    def build_initial_checkpoint(
        *,
        task_id: str,
        worker_id: str | None = None,
        stage: str = "LOCAL_DIAGNOSIS",
        safe_context: dict[str, Any] | None = None,
    ) -> dict[str, Any]:
        now = time.time()
        own_pid, own_start_ms = current_process_identity()
        return {
            "version": CURRENT_CHECKPOINT_VERSION,
            "task_id": str(task_id or "").strip(),
            "worker_id": worker_id,
            "owner_pid": own_pid,
            "owner_start_ms": own_start_ms,
            "stage": stage,
            "last_verified_action": "",
            "pending_actions": [],
            "actions_state": {},       # idempotency_key -> {"status": ActionStatus, "updated_at": float, "meta": ...}
            "resource_ownership": {"tab_id": None, "hwnd": None, "provider": None},
            "safe_context": {k: scrub_sensitive_text(str(v), max_chars=500) if isinstance(v, str) else v for k, v in (safe_context or {}).items()},
            "retry_counts": {"local": 0, "escalation": 0, "review": 0},
            "recovery_status": "clean",
            "created_at": now,
            "updated_at": now,
            # Backward compatibility keys expected by existing delegates
            "submitted_prompts": {},
            "antigravity_delegations": {},
        }

    @classmethod
    def parse_and_repair(cls, raw_checkpoint: Any, *, task_id: str, worker_id: str | None = None) -> dict[str, Any]:
        """Parse persisted backend checkpoint JSON safely; repair corrupted or outdated formats."""
        parsed: dict[str, Any] | None = None
        repaired_from_corrupt = False

        if isinstance(raw_checkpoint, dict):
            parsed = dict(raw_checkpoint)
        elif isinstance(raw_checkpoint, str) and raw_checkpoint.strip():
            try:
                loaded = json.loads(raw_checkpoint)
                if isinstance(loaded, dict):
                    parsed = loaded
                else:
                    repaired_from_corrupt = True
            except Exception:
                repaired_from_corrupt = True

        base = cls.build_initial_checkpoint(task_id=task_id, worker_id=worker_id)
        if not parsed:
            if repaired_from_corrupt:
                base["recovery_status"] = "recovered_from_corrupted_checkpoint"
            return base

        # Validate & migrate outdated or partial schema fields cleanly
        ver = parsed.get("version")
        migrated = isinstance(ver, int) and ver < CURRENT_CHECKPOINT_VERSION
        for key in (
            "stage",
            "owner_pid",
            "owner_start_ms",
            "last_verified_action",
            "pending_actions",
            "actions_state",
            "resource_ownership",
            "safe_context",
            "retry_counts",
            "submitted_prompts",
            "antigravity_delegations",
        ):
            if key in parsed and isinstance(parsed[key], type(base[key])):
                base[key] = parsed[key]
        if isinstance(parsed.get("engineering_delegation"), dict):
            base["engineering_delegation"] = dict(parsed["engineering_delegation"])
        if isinstance(parsed.get("ui_state_history"), list):
            base["ui_state_history"] = list(parsed["ui_state_history"])
        if parsed.get("created_at"):
            base["created_at"] = parsed["created_at"]
        if repaired_from_corrupt:
            base["recovery_status"] = "recovered_from_corrupted_checkpoint"
        elif migrated:
            base["recovery_status"] = f"migrated_from_v{ver}"
        else:
            base["recovery_status"] = str(parsed.get("recovery_status") or "resumed")
        base["version"] = CURRENT_CHECKPOINT_VERSION
        base["task_id"] = str(task_id or parsed.get("task_id") or "")
        base["worker_id"] = worker_id or parsed.get("worker_id")
        base["updated_at"] = time.time()
        return base

    def load_authoritative(self, task_id: str, *, worker_id: str | None = None) -> tuple[dict[str, Any] | None, dict[str, Any]]:
        """Load task and structured checkpoint directly from the authoritative AgentTask backend store."""
        task: dict[str, Any] | None = None
        if self._store and hasattr(self._store, "get_task"):
            task = self._store.get_task(task_id)
        raw_ckpt = (task.get("checkpoint_json") or task.get("checkpointJson")) if isinstance(task, dict) else None
        ckpt = self.parse_and_repair(raw_ckpt, task_id=task_id, worker_id=worker_id)
        return task, ckpt

    def persist(self, task_id: str, checkpoint: dict[str, Any], *, worker_id: str | None = None) -> dict[str, Any]:
        """Persist checkpoint transactionally through worker_save_checkpoint when backend store supports it."""
        checkpoint["version"] = CURRENT_CHECKPOINT_VERSION
        checkpoint["updated_at"] = time.time()
        checkpoint["task_id"] = task_id
        own_pid, own_start_ms = current_process_identity()
        checkpoint["owner_pid"] = own_pid
        checkpoint["owner_start_ms"] = own_start_ms
        if worker_id:
            checkpoint["worker_id"] = worker_id

        if worker_id and self._store and hasattr(self._store, "worker_save_checkpoint"):
            res = self._store.worker_save_checkpoint(task_id, worker_id, checkpoint)
            if isinstance(res, dict) and res.get("ok") is False:
                return res
            return {"ok": True, "status": "checkpoint_persisted"}
        return {"ok": True, "status": "checkpoint_updated_no_backend_worker_api"}

    def mark_action(
        self,
        task_id: str,
        checkpoint: dict[str, Any],
        idempotency_key: str,
        status: ActionStatus,
        *,
        worker_id: str | None = None,
        meta: dict[str, Any] | None = None,
    ) -> dict[str, Any]:
        """Record idempotency state BEFORE/AFTER critical operations so restarts never duplicate work."""
        actions_state = checkpoint.setdefault("actions_state", {})
        actions_state[idempotency_key] = {
            "status": status.value,
            "updated_at": time.time(),
            "meta": {k: scrub_sensitive_text(str(v), max_chars=200) if isinstance(v, str) else v for k, v in (meta or {}).items()},
        }
        if status == ActionStatus.COMPLETED:
            checkpoint["last_verified_action"] = idempotency_key
            if idempotency_key in checkpoint.get("pending_actions", []):
                checkpoint["pending_actions"] = [a for a in checkpoint["pending_actions"] if a != idempotency_key]
        elif status in (ActionStatus.PENDING, ActionStatus.UNCERTAIN):
            if idempotency_key not in checkpoint.setdefault("pending_actions", []):
                checkpoint["pending_actions"].append(idempotency_key)
        return self.persist(task_id, checkpoint, worker_id=worker_id)

    def acquire_recovery_lease(self, task_id: str, worker_id: str) -> dict[str, Any]:
        """Ensure two workers cannot recover/execute the same interrupted task concurrently."""
        if not self._store:
            return {"ok": False, "status": "task_store_unavailable"}
        if hasattr(self._store, "worker_heartbeat"):
            # Probe / renew existing worker lease OR try claiming if expired
            try:
                task = self._store.get_task(task_id) if hasattr(self._store, "get_task") else None
                if not isinstance(task, dict):
                    return {"ok": False, "status": "task_not_found"}
                current_owner = str(task.get("worker_id") or task.get("workerId") or "").strip()
                expires_at = task.get("lease_expires_at") or task.get("leaseExpiresAt")
                now = time.time()
                lease_active = False
                if isinstance(expires_at, (int, float)):
                    lease_active = float(expires_at) > now
                # Check (pid, start_ms) stamp in checkpoint: provably dead owner can be reclaimed immediately
                owner_pid_alive = None
                try:
                    raw_c = task.get("checkpoint_json") or task.get("checkpointJson")
                    parsed_c = json.loads(raw_c) if isinstance(raw_c, str) and raw_c.strip() else (raw_c if isinstance(raw_c, dict) else {})
                    if isinstance(parsed_c, dict) and parsed_c.get("owner_pid"):
                        owner_pid_alive = owner_is_alive(parsed_c.get("owner_pid"), parsed_c.get("owner_start_ms"))
                except Exception:
                    owner_pid_alive = None

                if current_owner and current_owner != worker_id and lease_active and owner_pid_alive is not False:
                    return {
                        "ok": False,
                        "status": "lease_held_by_other_worker",
                        "owner": current_owner,
                        "message": f"Task '{task_id}' is currently owned by active worker '{current_owner}'.",
                    }
                if hasattr(self._store, "claim_specific_task"):
                    return self._store.claim_specific_task(task_id, worker_id, self._lease_seconds)
                if hasattr(self._store, "claim_next_task") and (not current_owner or not lease_active or current_owner == worker_id):
                    # Try claiming expired/unowned task via backend atomic claim
                    res = self._store.claim_next_task(worker_id, self._lease_seconds)
                    if isinstance(res, dict) and not res.get("ok", True):
                        return res
                    return {"ok": True, "status": "recovery_lease_acquired", "task_id": task_id, "worker_id": worker_id}
            except Exception as exc:
                return {"ok": False, "status": "lease_acquisition_failed", "message": str(exc)}
        return {"ok": True, "status": "recovery_lease_local_ok", "task_id": task_id, "worker_id": worker_id}


class IndependentReviewPipeline:
    """7-stage independent verification gate for external AI code proposals.

    PROPOSED_CHANGE -> SECURITY_REVIEW -> CODE_REVIEW -> GUARDED_EDIT ->
    BUILD -> TEST -> RESULT_VERIFICATION
    """

    def __init__(
        self,
        *,
        injection_defense: PromptInjectionDefense | None = None,
        workspace_root: str | Path = ".",
        code_reviewer: Callable[[dict[str, Any]], dict[str, Any]] | None = None,
        guarded_editor: Callable[[dict[str, Any]], dict[str, Any]] | None = None,
        build_runner: Callable[[], dict[str, Any]] | None = None,
        test_runner: Callable[[], dict[str, Any]] | None = None,
    ) -> None:
        self._defense = injection_defense or PromptInjectionDefense(workspace_root=workspace_root)
        self._workspace_root = Path(workspace_root).resolve()
        self._code_reviewer = code_reviewer
        self._guarded_editor = guarded_editor
        self._build_runner = build_runner
        self._test_runner = test_runner

    def execute_review_and_apply(
        self,
        *,
        task_id: str,
        proposing_provider: str,
        reviewer_provider: str = "independent_static_reviewer",
        proposed_code: str,
        proposed_files: list[str] | None = None,
        allowed_files: list[str] | None = None,
        expected_base_hashes: dict[str, str] | None = None,
        audit_recorder: Any = None,
    ) -> dict[str, Any]:
        """Run independent review, guarded transaction edit, build, test, and final verification."""
        stage_trace: list[str] = [ReviewStage.PROPOSED_CHANGE.value]
        files = list(proposed_files or [])

        # Separation of authority: proposer cannot self-approve
        if str(proposing_provider or "").strip().casefold() == str(reviewer_provider or "").strip().casefold():
            return {
                "ok": False,
                "status": "self_approval_prohibited",
                "stage": ReviewStage.CODE_REVIEW.value,
                "message": "The generating provider cannot be the sole reviewer approving its own changes.",
                "stages": stage_trace,
            }

        # 1. SECURITY_REVIEW
        stage_trace.append(ReviewStage.SECURITY_REVIEW.value)
        sec_res = self._defense.inspect_untrusted_input(
            source=proposing_provider,
            content=proposed_code,
            requested_paths=files,
        )
        if not sec_res.get("ok"):
            return {
                "ok": False,
                "status": "security_review_rejected",
                "stage": ReviewStage.SECURITY_REVIEW.value,
                "security": sec_res,
                "message": "Security review rejected proposed change due to injection, path, or secret risk.",
                "stages": stage_trace,
            }
        for pat in _DESTRUCTIVE_CODE_OR_CMD_PATTERNS:
            if pat.search(proposed_code or ""):
                return {
                    "ok": False,
                    "status": "security_review_rejected",
                    "stage": ReviewStage.SECURITY_REVIEW.value,
                    "reason": "destructive_pattern_in_code",
                    "message": "Security review rejected dangerous/destructive construct in proposed change.",
                    "stages": stage_trace,
                }
        if allowed_files is not None:
            allowed_norm = {str(p).replace("\\", "/").casefold() for p in allowed_files}
            for fp in files:
                if fp.replace("\\", "/").casefold() not in allowed_norm:
                    return {
                        "ok": False,
                        "status": "unintended_file_scope_rejected",
                        "stage": ReviewStage.CODE_REVIEW.value,
                        "file": fp,
                        "message": f"Proposed edit touches unintended file outside approved scope: {fp}",
                        "stages": stage_trace,
                    }

        # 2. CODE_REVIEW
        stage_trace.append(ReviewStage.CODE_REVIEW.value)
        if not str(proposed_code or "").strip() or "..." in proposed_code and "# ..." in proposed_code:
            return {
                "ok": False,
                "status": "code_review_rejected",
                "stage": ReviewStage.CODE_REVIEW.value,
                "message": "Code review rejected empty or incomplete placeholder implementation.",
                "stages": stage_trace,
            }
        if self._code_reviewer is not None:
            rev_res = self._code_reviewer({
                "task_id": task_id,
                "proposing_provider": proposing_provider,
                "reviewer_provider": reviewer_provider,
                "proposed_code": proposed_code,
                "proposed_files": files,
            })
            if not rev_res.get("ok"):
                return {
                    "ok": False,
                    "status": "code_review_rejected",
                    "stage": ReviewStage.CODE_REVIEW.value,
                    "review": rev_res,
                    "message": rev_res.get("message") or "Independent code reviewer rejected the proposed change.",
                    "stages": stage_trace,
                }

        # 3. GUARDED_EDIT (hash-verified transaction, no manual rollback endpoint)
        stage_trace.append(ReviewStage.GUARDED_EDIT.value)
        edit_res: dict[str, Any] = {"ok": True, "status": "no_guarded_edit_needed"}
        if self._guarded_editor is not None:
            edit_res = self._guarded_editor({
                "task_id": task_id,
                "proposed_code": proposed_code,
                "proposed_files": files,
                "expected_base_hashes": dict(expected_base_hashes or {}),
            })
            if not edit_res.get("ok"):
                return {
                    "ok": False,
                    "status": edit_res.get("status", "guarded_edit_failed"),
                    "stage": ReviewStage.GUARDED_EDIT.value,
                    "message": edit_res.get("message") or "Guarded file edit transaction failed.",
                    "stages": stage_trace,
                }

        # 4. BUILD
        stage_trace.append(ReviewStage.BUILD.value)
        build_res: dict[str, Any] = {"ok": True, "status": "build_skipped_no_runner"}
        if self._build_runner is not None:
            build_res = self._build_runner()
            if not build_res.get("ok"):
                return {
                    "ok": False,
                    "status": "build_failed",
                    "stage": ReviewStage.BUILD.value,
                    "build": build_res,
                    "message": build_res.get("message") or "Project build failed after applying reviewed change.",
                    "stages": stage_trace,
                }

        # 5. TEST
        stage_trace.append(ReviewStage.TEST.value)
        if self._test_runner is None:
            return {
                "ok": False,
                "status": "test_verification_required",
                "stage": ReviewStage.TEST.value,
                "message": "Independent code review requires passing test verification before acceptance.",
                "stages": stage_trace,
            }
        test_res = self._test_runner()
        if not test_res.get("ok"):
            return {
                "ok": False,
                "status": "tests_failed",
                "stage": ReviewStage.TEST.value,
                "tests": test_res,
                "message": test_res.get("message") or "Project tests failed after reviewed change.",
                "stages": stage_trace,
            }

        # 6. RESULT_VERIFICATION
        stage_trace.append(ReviewStage.RESULT_VERIFICATION.value)
        if audit_recorder is not None:
            audit_recorder.record(
                task_id=task_id,
                what_failed="",
                why_failed="",
                local_recovery="none",
                external_ai_consulted=True,
                provider_used=proposing_provider,
                proposed_changes=files,
                security_checks={"status": sec_res["status"], "reviewer": reviewer_provider},
                tests_run={"build": build_res.get("status"), "test": test_res.get("status")},
                verified=True,
            )

        return {
            "ok": True,
            "status": "verified_and_applied",
            "stage": ReviewStage.RESULT_VERIFICATION.value,
            "stages": stage_trace,
            "edit_result": edit_res,
            "build_result": build_res,
            "test_result": test_res,
        }


class TaskAuditRecorder:
    """Secret-free structured audit recorder persisted via AgentTask action log."""

    def __init__(self, task_store: Any = None) -> None:
        self._store = task_store
        self._lock = threading.RLock()
        self._entries: dict[str, list[dict[str, Any]]] = {}

    def record(
        self,
        *,
        task_id: str,
        worker_id: str | None = None,
        what_failed: str = "",
        why_failed: str = "",
        local_recovery: str = "",
        external_ai_consulted: bool = False,
        provider_used: str = "",
        proposed_changes: list[str] | None = None,
        security_checks: dict[str, Any] | None = None,
        tests_run: dict[str, Any] | None = None,
        verified: bool = False,
    ) -> dict[str, Any]:
        entry = {
            "task_id": str(task_id or "").strip(),
            "what_failed": scrub_sensitive_text(what_failed, max_chars=300),
            "why_failed": scrub_sensitive_text(why_failed, max_chars=400),
            "local_recovery": scrub_sensitive_text(local_recovery, max_chars=240),
            "external_ai_consulted": bool(external_ai_consulted),
            "provider_used": str(provider_used or "")[:80],
            "proposed_changes": [str(c)[:160] for c in (proposed_changes or [])[:20]],
            "security_checks": {k: scrub_sensitive_text(str(v), max_chars=160) if isinstance(v, str) else v for k, v in (security_checks or {}).items()},
            "tests_run": {k: scrub_sensitive_text(str(v), max_chars=160) if isinstance(v, str) else v for k, v in (tests_run or {}).items()},
            "verified": bool(verified),
            "timestamp": time.time(),
        }
        with self._lock:
            self._entries.setdefault(entry["task_id"], []).append(entry)

        if self._store:
            try:
                if worker_id and hasattr(self._store, "worker_record_action"):
                    self._store.worker_record_action(entry["task_id"], worker_id, "reliability_audit", "record", {"ok": verified, **entry})
                elif hasattr(self._store, "record_action"):
                    self._store.record_action("reliability_audit", "record", {"ok": verified, **entry}, task_id=entry["task_id"])
            except Exception as exc:
                logger.debug("Audit persist fallback for %s: %s", entry["task_id"], exc)
        return entry

    def get_history(self, task_id: str) -> list[dict[str, Any]]:
        with self._lock:
            return [dict(e) for e in self._entries.get(str(task_id or "").strip(), [])]
