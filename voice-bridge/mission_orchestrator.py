"""
Persistent Mission Autonomy helper & isolated Python discovery orchestrator.

Bridges Gemini Live voice commands to the authoritative Java Backend
(/api/v1/missions/*) and provides bounded, checkpointed local orchestration
for multi-source discovery, missing-information detection, safe pause/resume,
and idempotent single-submission enforcement.
"""

from __future__ import annotations

import hashlib
import json
import os
import time
import urllib.error
import urllib.request
from typing import Any, Callable, Optional


def _resolve_backend_url(explicit: Optional[str] = None) -> str:
    raw = (explicit or os.environ.get("AIFORGE_BACKEND_URL") or "http://127.0.0.1:8081").strip()
    return raw.rstrip("/")


def _mission_http(
    method: str,
    path: str,
    *,
    payload: Optional[dict[str, Any]] = None,
    backend_url: Optional[str] = None,
    token: Optional[str] = None,
    timeout: float = 10.0,
) -> dict[str, Any]:
    base = _resolve_backend_url(backend_url)
    jwt = str(token or os.environ.get("AIFORGE_AUTH_TOKEN") or "").strip()
    if not jwt:
        return {"ok": False, "status": "unauthorized", "message": "Authentication token is required."}

    headers = {
        "Accept": "application/json",
        "Authorization": f"Bearer {jwt}",
    }
    data_bytes = None
    if payload is not None:
        headers["Content-Type"] = "application/json"
        data_bytes = json.dumps(payload).encode("utf-8")

    req = urllib.request.Request(
        f"{base}/api/v1/missions{path}",
        data=data_bytes,
        headers=headers,
        method=method.upper(),
    )
    try:
        with urllib.request.urlopen(req, timeout=timeout) as resp:
            raw = resp.read().decode("utf-8")
            parsed = json.loads(raw) if raw else {}
            return parsed if isinstance(parsed, dict) else {"ok": False, "status": "invalid_response"}
    except urllib.error.HTTPError as exc:
        err_raw = exc.read().decode("utf-8", errors="replace")
        try:
            parsed_err = json.loads(err_raw)
            if isinstance(parsed_err, dict):
                parsed_err.setdefault("ok", False)
                parsed_err.setdefault("http_status", exc.code)
                return parsed_err
        except Exception:
            pass
        return {"ok": False, "status": f"http_{exc.code}", "message": f"Mission backend request failed ({exc.code})."}
    except Exception as exc:
        return {"ok": False, "status": "backend_unavailable", "message": f"Mission service error: {type(exc).__name__}"}


def start_mission_via_backend(
    goal: str,
    *,
    category: Optional[str] = None,
    project_id: Optional[int] = None,
    idempotency_key: Optional[str] = None,
    backend_url: Optional[str] = None,
    token: Optional[str] = None,
) -> dict[str, Any]:
    payload: dict[str, Any] = {"goal": str(goal or "").strip(), "autoAdvance": True}
    if category:
        payload["category"] = str(category).strip()
    if project_id is not None:
        payload["projectId"] = int(project_id)
    if idempotency_key:
        payload["idempotencyKey"] = str(idempotency_key).strip()
    ws_sid = str(os.environ.get("AIFORGE_WORKSPACE_SESSION_ID") or "").strip()
    if ws_sid:
        payload["workspaceSessionId"] = ws_sid
    return _mission_http("POST", "/start", payload=payload, backend_url=backend_url, token=token)


def get_mission_status_via_backend(
    *,
    mission_id: Optional[str] = None,
    backend_url: Optional[str] = None,
    token: Optional[str] = None,
) -> dict[str, Any]:
    if mission_id:
        return _mission_http("GET", f"/{str(mission_id).strip()}", backend_url=backend_url, token=token)
    return _mission_http("GET", "", backend_url=backend_url, token=token)


def control_mission_via_backend(
    command: str,
    *,
    mission_id: Optional[str] = None,
    backend_url: Optional[str] = None,
    token: Optional[str] = None,
) -> dict[str, Any]:
    payload: dict[str, Any] = {"command": str(command or "").strip()}
    if mission_id:
        payload["missionId"] = str(mission_id).strip()
    return _mission_http("POST", "/voice-command", payload=payload, backend_url=backend_url, token=token)


class PythonMissionRunner:
    """
    Bounded, checkpoint-persistent discovery & execution loop for Python worker/voice
    orchestration. Enforces:
    - Multi-source search with error/timeout isolation
    - Deduplication across repeated iterations
    - Missing-information detection -> WAITING_USER
    - Safe pause/resume from exact saved checkpoint
    - Idempotent single-submission guard (never submits twice)
    """

    def __init__(
        self,
        *,
        mission_id: str,
        goal: str,
        providers: Optional[list[dict[str, Any]]] = None,
        tool_dispatcher: Optional[Callable[[str, dict[str, Any]], dict[str, Any]]] = None,
        max_poll_attempts: int = 3,
    ) -> None:
        self.mission_id = mission_id
        self.goal = goal
        self.providers = list(providers or [])
        self.tool_dispatcher = tool_dispatcher
        self.max_poll_attempts = max(1, max_poll_attempts)
        self.state: str = "PLAN_PREPARED"
        self.checkpoint: dict[str, Any] = {
            "mission_id": mission_id,
            "goal": goal,
            "completed_steps": ["MISSION_CREATED", "PLAN_PREPARED"],
            "seen_keys": [],
            "opportunities": [],
            "missing_fields": [],
            "submitted_keys": [],
            "provider_errors": [],
            "poll_attempt": 0,
        }

    def pause(self) -> dict[str, Any]:
        self.checkpoint["paused_from"] = self.state
        self.state = "PAUSED"
        return {"ok": True, "status": self.state, "mission_id": self.mission_id}

    def resume(self, user_inputs: Optional[dict[str, Any]] = None) -> dict[str, Any]:
        if user_inputs:
            profile = self.checkpoint.setdefault("profile", {})
            for k, v in user_inputs.items():
                if str(k).lower() not in {"password", "otp", "bank_account", "card_number", "cookie"}:
                    profile[k] = v
            self.checkpoint["missing_fields"] = []
        self.state = "RESUMING"
        if "RESUMING" not in self.checkpoint["completed_steps"]:
            self.checkpoint["completed_steps"].append("RESUMING")
        return self.run_bounded_step()

    def run_bounded_step(self) -> dict[str, Any]:
        if self.state in {"PAUSED", "COMPLETED", "CANCELLED", "FAILED"}:
            return {"ok": True, "status": self.state, "checkpoint": self.checkpoint}

        # Exponential backoff bound check
        if self.checkpoint["poll_attempt"] >= self.max_poll_attempts:
            self.state = "PAUSED"
            return {"ok": True, "status": "PAUSED", "reason": "max_poll_attempts_reached", "checkpoint": self.checkpoint}

        self.checkpoint["poll_attempt"] += 1
        backoff_s = min(30.0, 0.05 * (2 ** min(self.checkpoint["poll_attempt"], 5)))
        self.checkpoint["next_backoff_seconds"] = backoff_s

        # 1. Multi-source search
        seen = set(self.checkpoint["seen_keys"])
        for p in self.providers:
            name = str(p.get("name") or "unknown")
            search_fn = p.get("search")
            if not callable(search_fn):
                continue
            try:
                items = search_fn(self.goal)
                for item in items or []:
                    key = hashlib.sha256(f"{name}|{item.get('url','')}|{item.get('title','')}".encode("utf-8")).hexdigest()
                    if key not in seen:
                        seen.add(key)
                        enriched = dict(item)
                        enriched["dedup_key"] = key
                        enriched["provider"] = name
                        self.checkpoint["opportunities"].append(enriched)
            except TimeoutError:
                self.checkpoint["provider_errors"].append({"provider": name, "error": "timeout"})
            except Exception as exc:
                self.checkpoint["provider_errors"].append({"provider": name, "error": type(exc).__name__})

        self.checkpoint["seen_keys"] = list(seen)
        if "SEARCHING" not in self.checkpoint["completed_steps"]:
            self.checkpoint["completed_steps"].append("SEARCHING")

        # 2. Missing-information check
        profile = self.checkpoint.get("profile") or {}
        if not profile.get("skills") or not profile.get("hourly_rate"):
            self.state = "WAITING_USER"
            self.checkpoint["missing_fields"] = [f for f in ("skills", "hourly_rate") if not profile.get(f)]
            return {"ok": True, "status": self.state, "missing_fields": self.checkpoint["missing_fields"], "checkpoint": self.checkpoint}

        # 3. Tool selection & dispatch if configured
        if self.tool_dispatcher and self.checkpoint["opportunities"]:
            top = self.checkpoint["opportunities"][0]
            dispatch_res = self.tool_dispatcher("prepare_proposal", {"opportunity": top, "profile": profile})
            self.checkpoint["prepared_proposal"] = dispatch_res

        self.state = "WAITING_APPROVAL"
        return {"ok": True, "status": self.state, "checkpoint": self.checkpoint}

    def submit_once(self, idempotency_key: str, submit_fn: Callable[[], dict[str, Any]]) -> dict[str, Any]:
        if idempotency_key in self.checkpoint["submitted_keys"]:
            return {"ok": True, "status": "already_submitted_idempotent", "duplicate_prevented": True}
        resp = submit_fn()
        if resp.get("ok"):
            self.checkpoint["submitted_keys"].append(idempotency_key)
            self.state = "COMPLETED"
            self.checkpoint["submission_receipt"] = resp
        return resp
