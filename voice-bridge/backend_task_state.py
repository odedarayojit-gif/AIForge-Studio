
"""Authenticated PostgreSQL-backed task store for AIForge Voice V2."""

from __future__ import annotations

import contextvars
import json
import os
import threading
import sys
from typing import Any
from urllib.error import HTTPError, URLError
from urllib.parse import urlencode
from urllib.request import Request, urlopen

ACTIVE_STATUSES = frozenset({
    "running",
    "paused",
    "waiting_user",
})

TERMINAL_STATUSES = frozenset({
    "completed",
    "failed",
    "cancelled",
})

# ============================================================
# TASK-LOCAL EXECUTION CONTEXT (ContextVars)
# Isolated per asyncio task / execution fiber.
# Propagates cleanly into child tasks and asyncio.to_thread workers.
# ============================================================

ACTIVE_TASK_ID: contextvars.ContextVar[str | None] = contextvars.ContextVar(
    "backend_active_task_id", default=None
)
ACTIVE_WORKER_ID: contextvars.ContextVar[str | None] = contextvars.ContextVar(
    "backend_active_worker_id", default=None
)


def get_current_task_id() -> str | None:
    """Return the task ID bound to the current task-local execution context, if any."""
    return ACTIVE_TASK_ID.get()


def get_current_worker_id() -> str | None:
    """Return the worker ID bound to the current task-local execution context, if any."""
    return ACTIVE_WORKER_ID.get()


def set_worker_task_context(
    task_id: str,
    worker_id: str | None = None,
) -> tuple[contextvars.Token[str | None], contextvars.Token[str | None] | None]:
    """Bind the current fiber/task to an explicit task_id and optional worker_id."""
    clean_task_id = (task_id or "").strip() or None
    clean_worker_id = (worker_id or "").strip() or None
    token_task = ACTIVE_TASK_ID.set(clean_task_id)
    token_worker = ACTIVE_WORKER_ID.set(clean_worker_id) if clean_worker_id else None
    return token_task, token_worker


def reset_worker_task_context(
    token_task: contextvars.Token[str | None],
    token_worker: contextvars.Token[str | None] | None = None,
) -> None:
    """Restore previous task-local execution context."""
    ACTIVE_TASK_ID.reset(token_task)
    if token_worker is not None:
        ACTIVE_WORKER_ID.reset(token_worker)



class BackendTaskStateStore:
    """TaskStateStore-compatible adapter using AIForge REST APIs."""

    MAX_TASK_HISTORY = 25

    def __init__(
        self,
        base_url: str | None = None,
        token: str | None = None,
        timeout: float = 10.0,
    ) -> None:

        self.base_url = (
            base_url
            or os.environ.get(
                "AIFORGE_BACKEND_URL",
                "http://127.0.0.1:8081",
            )
        ).rstrip("/")

        self.token = token or os.environ.get("AIFORGE_JWT", "")

        self.timeout = timeout
        self._lock = threading.RLock()
        self._active_task_id: str | None = None
        self._terminal_task_ids: set[str] = set()

        if not self.token:
            raise RuntimeError(
                "AIFORGE_JWT is required for PostgreSQL task storage."
            )

    def update_token(self, token: str) -> None:
        token = (token or "").strip()

        if not token:
            raise ValueError("Access token is required.")

        with self._lock:
            self.token = token

        print(
            "AIForge task-store access token updated.",
            flush=True,
        )

    def start_stdin_token_listener(self) -> None:
        prefix = "AIFORGE_TOKEN_UPDATE:"

        def listen() -> None:
            while True:
                line = sys.stdin.readline()
                if not line:
                    return

                line = line.strip()

                if line.startswith(prefix):
                    try:
                        self.update_token(line[len(prefix):])
                    except ValueError:
                        continue

        threading.Thread(
            target=listen,
            name="aiforge-token-update-listener",
            daemon=True,
        ).start()

    def _request(
        self,
        method: str,
        path: str,
        payload: dict[str, Any] | None = None,
    ) -> dict[str, Any]:

        url = f"{self.base_url}/api/v1/agent-tasks{path}"

        headers = {
            "Authorization": f"Bearer {self.token}",
            "Accept": "application/json",
        }

        body = None

        if payload is not None:
            headers["Content-Type"] = "application/json"
            body = json.dumps(payload).encode("utf-8")

        request = Request(
            url,
            data=body,
            headers=headers,
            method=method,
        )

        try:

            with urlopen(
                request,
                timeout=self.timeout,
            ) as response:

                raw = response.read()

            result = json.loads(raw.decode("utf-8"))

            if not isinstance(result, dict):
                raise RuntimeError(
                    "Backend returned an invalid task response."
                )

            return result

        except HTTPError as exc:

            try:
                error_body = exc.read().decode("utf-8")[:500]
            except Exception:
                error_body = "No error details available."

            raise RuntimeError(
                f"Task API HTTP {exc.code}: {error_body}"
            ) from exc

        except URLError as exc:

            raise RuntimeError(
                f"AIForge backend is unavailable: {exc.reason}"
            ) from exc

        except (TimeoutError, json.JSONDecodeError) as exc:

            raise RuntimeError(
                f"Task API request failed: {type(exc).__name__}"
            ) from exc
    

    def get_active_task(self) -> dict[str, Any] | None:
        with self._lock:
            result = self._request("GET", "/state")
            task = result.get("active_task")

            self._active_task_id = (
                task.get("task_id")
                if isinstance(task, dict)
                else None
            )
            return task

    def get_active_tasks(self) -> list[dict[str, Any]]:
        result = self._request("GET", "/state")
        tasks = result.get("active_tasks", [])
        return [task for task in tasks if isinstance(task, dict)]

    def submit_user_response(
        self,
        task_id: str,
        response: str,
    ) -> dict[str, Any]:
        task_id = (task_id or "").strip()
        response = (response or "").strip()

        if not task_id:
            raise ValueError("Task ID is required.")

        if not response or len(response) > 5000:
            raise ValueError("Response must contain 1-5000 characters.")

        return self._request(
            "POST",
            f"/{task_id}/user-response",
            {"response": response},
        )

    

    def get_task(self, task_id: str) -> dict[str, Any] | None:
        task_id = (task_id or "").strip()
        if not task_id:
            raise ValueError("Task ID is required.")

        result = self._request("GET", f"/{task_id}")
        task = result.get("task")
        return task if isinstance(task, dict) else None

    def get_history(
        self,
        limit: int = 10,
    ) -> list[dict[str, Any]]:

        if not 1 <= limit <= self.MAX_TASK_HISTORY:
            raise ValueError(
                "History limit must be between 1 and 25."
            )

        query = urlencode({"historyLimit": limit})

        result = self._request(
            "GET",
            f"/state?{query}",
        )

        history = result.get("recent_history", [])

        return history if isinstance(history, list) else []

    def start_task(
        self,
        goal: str,
    ) -> dict[str, Any]:

        with self._lock:

            result = self._request(
                "POST",
                "",
                {"goal": goal},
            )

            task = result.get("task")

            if isinstance(task, dict):
                self._active_task_id = task.get("task_id")

            return result



    def resume_task(self) -> dict[str, Any]:
        """Resume the existing active task through the backend API."""

        with self._lock:
            result = self._request(
                "POST",
                "/resume",
            )

            task = result.get("task")

            if isinstance(task, dict):
                task_id = task.get("task_id")

                if task_id:
                    self._active_task_id = task_id

            elif result.get("status") == "no_active_task":
                self._active_task_id = None

            return result


    
    # ==========================================
    # AUTONOMOUS WORKER: CLAIM TASK
    # ==========================================

    def claim_next_task(
        self,
        worker_id: str,
        lease_seconds: int = 60,
        workspace_session_id: str | None = None,
    ) -> dict[str, Any]:

        worker_id = (worker_id or "").strip()

        if not worker_id or len(worker_id) > 100:
            raise ValueError("Invalid worker ID.")

        if not 15 <= lease_seconds <= 300:
            raise ValueError("Lease must be between 15 and 300 seconds.")

        clean_session = (
            str(workspace_session_id).strip()
            if workspace_session_id is not None
            else os.environ.get("AIFORGE_WORKSPACE_SESSION_ID", "").strip()
        )
        if not clean_session:
            return {
                "ok": False,
                "status": "workspace_session_required",
                "message": "Active workspaceSessionId is required before claiming tasks.",
            }
        payload: dict[str, Any] = {
            "workerId": worker_id,
            "leaseSeconds": lease_seconds,
            "workspaceSessionId": clean_session,
        }

        with self._lock:
            result = self._request(
                "POST",
                "/worker/claim",
                payload,
            )

            # NOTE: Worker task claiming MUST NOT mutate process-wide self._active_task_id.
            # Multiple workers run concurrently in separate slots/fibers.
            # Mutating a shared instance attribute causes cross-worker race conditions.
            # The standard voice session owns self._active_task_id exclusively.
            return result

    # ==========================================
    # AUTONOMOUS WORKER: HEARTBEAT
    # ==========================================

    def worker_heartbeat(
        self,
        task_id: str,
        worker_id: str,
        lease_seconds: int = 60,
    ) -> dict[str, Any]:

        task_id = (task_id or "").strip()
        worker_id = (worker_id or "").strip()

        if not task_id or not worker_id:
            raise ValueError("Task ID and worker ID are required.")

        if not 15 <= lease_seconds <= 300:
            raise ValueError("Lease must be between 15 and 300 seconds.")

        with self._lock:
            if task_id in self._terminal_task_ids:
                return {
                    "ok": False,
                    "status": "task_already_terminal",
                    "task_id": task_id,
                }

        return self._request(
            "PATCH",
            f"/{task_id}/worker/heartbeat",
            {
                "workerId": worker_id,
                "leaseSeconds": lease_seconds,
            },
        )

    # ==========================================
    # AUTONOMOUS WORKER: RELEASE LEASE
    # ==========================================

    def worker_release(
        self,
        task_id: str,
        worker_id: str,
    ) -> dict[str, Any]:

        task_id = (task_id or "").strip()
        worker_id = (worker_id or "").strip()

        if not task_id or not worker_id:
            raise ValueError("Task ID and worker ID are required.")

        result = self._request(
            "POST",
            f"/{task_id}/worker/release",
            {
                "workerId": worker_id,
            },
        )

        # Worker lease release must not touch process-wide self._active_task_id.
        return result

    # ==========================================
    # AUTONOMOUS WORKER: UPDATE STEP
    # ==========================================

    def worker_set_step(
        self,
        task_id: str,
        worker_id: str,
        step: int,
        description: str,
    ) -> dict[str, Any]:

        task_id = (task_id or "").strip()
        worker_id = (worker_id or "").strip()
        description = (description or "").strip()

        if not task_id or not worker_id:
            raise ValueError("Task ID and worker ID are required.")

        if step < 1 or not description or len(description) > 500:
            raise ValueError("Invalid execution step.")

        return self._request(
            "PATCH",
            f"/{task_id}/worker/step",
            {
                "workerId": worker_id,
                "step": step,
                "description": description,
            },
        )

    
    # ==========================================
    # SAVE AUTONOMOUS EXECUTION PLAN
    # ==========================================

    def worker_save_plan(
        self,
        task_id: str,
        worker_id: str,
        execution_plan: dict[str, Any],
    ) -> dict[str, Any]:

        task_id = (task_id or "").strip()
        worker_id = (worker_id or "").strip()

        if not task_id or not worker_id:
            raise ValueError("Task ID and worker ID are required.")

        if not isinstance(execution_plan, dict):
            raise ValueError("Execution plan must be a dictionary.")

        plan_json = json.dumps(
            execution_plan,
            ensure_ascii=False,
            separators=(",", ":"),
        )

        if len(plan_json) > 65536:
            raise ValueError("Execution plan exceeds 64 KB.")

        return self._request(
            "PUT",
            f"/{task_id}/worker/plan",
            {
                "workerId": worker_id,
                "executionPlanJson": plan_json,
            },
        )

    # ==========================================
    # SAVE AUTONOMOUS EXECUTION CHECKPOINT
    # ==========================================

    def worker_save_checkpoint(
        self,
        task_id: str,
        worker_id: str,
        checkpoint: dict[str, Any],
    ) -> dict[str, Any]:

        task_id = (task_id or "").strip()
        worker_id = (worker_id or "").strip()

        if not task_id or not worker_id:
            raise ValueError("Task ID and worker ID are required.")

        if not isinstance(checkpoint, dict):
            raise ValueError("Checkpoint must be a dictionary.")

        checkpoint_json = json.dumps(
            checkpoint,
            ensure_ascii=False,
            separators=(",", ":"),
        )

        if len(checkpoint_json) > 65536:
            raise ValueError("Checkpoint exceeds 64 KB.")

        return self._request(
            "PUT",
            f"/{task_id}/worker/checkpoint",
            {
                "workerId": worker_id,
                "checkpointJson": checkpoint_json,
            },
        )


    # ==========================================
    # AUTONOMOUS WORKER: RECORD ACTION
    # ==========================================

    def worker_record_action(
        self,
        task_id: str,
        worker_id: str,
        tool_name: str,
        action: str,
        result: dict[str, Any],
        *,
        idempotency_key: str | None = None,
        execution_state: str | None = None,
        target: str | None = None,
    ) -> dict[str, Any]:

        task_id = (task_id or "").strip()
        worker_id = (worker_id or "").strip()

        if not task_id or not worker_id:
            raise ValueError("Task ID and worker ID are required.")

        if not isinstance(result, dict):
            raise ValueError("Action result must be a dictionary.")

        payload: dict[str, Any] = {
            "workerId": worker_id,
            "tool": str(tool_name)[:100],
            "action": str(action)[:100],
            "result": result,
        }
        if idempotency_key:
            payload["idempotencyKey"] = str(idempotency_key).strip()[:128]
        if execution_state:
            payload["executionState"] = str(execution_state).strip().lower()[:32]
        if target:
            payload["target"] = str(target).strip()[:255]

        return self._request(
            "POST",
            f"/{task_id}/worker/actions",
            payload,
        )

    # ==========================================
    # AUTONOMOUS WORKER: UPDATE STATUS
    # ==========================================

    def worker_set_status(
        self,
        task_id: str,
        worker_id: str,
        status: str,
    ) -> dict[str, Any]:

        task_id = (task_id or "").strip()
        worker_id = (worker_id or "").strip()

        if not task_id or not worker_id:
            raise ValueError("Task ID and worker ID are required.")

        if status not in ACTIVE_STATUSES:
            raise ValueError("Invalid active task status.")

        return self._request(
            "PATCH",
            f"/{task_id}/worker/status",
            {
                "workerId": worker_id,
                "status": status,
            },
        )

    # ==========================================
    # AUTONOMOUS WORKER: FINISH TASK
    # ==========================================

    def worker_finish_task(
        self,
        task_id: str,
        worker_id: str,
        final_status: str = "completed", 
    ) -> dict[str, Any]:

        task_id = (task_id or "").strip()
        worker_id = (worker_id or "").strip()

        if not task_id or not worker_id:
            raise ValueError("Task ID and worker ID are required.")

        if final_status not in TERMINAL_STATUSES:
            raise ValueError("Invalid final task status.")

        result = self._request(
            "POST",
            f"/{task_id}/worker/finish",
            {
                "workerId": worker_id,
                "status": final_status,
            },
        )

        if isinstance(result, dict) and result.get("ok") is True and result.get("status") == final_status:
            with self._lock:
                self._terminal_task_ids.add(task_id)

        # Worker finish must not touch process-wide self._active_task_id.
        return result


    def _require_active_task_id(self) -> str:
        # 1. Prefer task-local context (isolated per asyncio task/fiber)
        context_task_id = ACTIVE_TASK_ID.get()
        if context_task_id:
            return context_task_id

        # 2. Fall back to standard session instance-level active task ID
        with self._lock:
            if not self._active_task_id:
                task = self.get_active_task()

            if not self._active_task_id:
                raise RuntimeError(
                    "Active task ID is unavailable."
                )

            return self._active_task_id

    def set_current_step(
        self,
        description: str,
        step: int | None = None,
        task_id: str | None = None,
        worker_id: str | None = None,
    ) -> dict[str, Any]:
        resolved_worker_id = (worker_id or "").strip() or ACTIVE_WORKER_ID.get()
        resolved_task_id = (task_id or "").strip() or ACTIVE_TASK_ID.get()

        if resolved_worker_id and resolved_task_id:
            step_num = step if (isinstance(step, int) and step >= 1) else 1
            return self.worker_set_step(
                resolved_task_id,
                resolved_worker_id,
                step_num,
                description,
            )

        with self._lock:
            target_task_id = (task_id or "").strip() or self._require_active_task_id()
            return self._request(
                "PATCH",
                f"/{target_task_id}/step",
                {"description": str(description)[:500]},
            )

    def record_action(
        self,
        tool_name: str,
        action: str,
        result: dict[str, Any],
        task_id: str | None = None,
        worker_id: str | None = None,
    ) -> dict[str, Any]:
        resolved_worker_id = (worker_id or "").strip() or ACTIVE_WORKER_ID.get()
        resolved_task_id = (task_id or "").strip() or ACTIVE_TASK_ID.get()

        if resolved_worker_id and resolved_task_id:
            return self.worker_record_action(
                resolved_task_id,
                resolved_worker_id,
                tool_name,
                action,
                result,
            )

        with self._lock:
            target_task_id = (task_id or "").strip() or self._require_active_task_id()
            return self._request(
                "POST",
                f"/{target_task_id}/actions",
                {
                    "tool": str(tool_name)[:100],
                    "action": str(action)[:100],
                    "result": (
                        result if isinstance(result, dict) else {}
                    ),
                },
            )

    def set_status(
        self,
        status: str,
        task_id: str | None = None,
        worker_id: str | None = None,
    ) -> dict[str, Any]:
        resolved_worker_id = (worker_id or "").strip() or ACTIVE_WORKER_ID.get()
        resolved_task_id = (task_id or "").strip() or ACTIVE_TASK_ID.get()

        if resolved_worker_id and resolved_task_id:
            return self.worker_set_status(
                resolved_task_id,
                resolved_worker_id,
                status,
            )

        with self._lock:
            target_task_id = (task_id or "").strip() or self._require_active_task_id()
            return self._request(
                "PATCH",
                f"/{target_task_id}/status",
                {"status": status},
            )

    def finish_task(
        self,
        final_status: str = "completed",
        task_id: str | None = None,
        worker_id: str | None = None,
    ) -> dict[str, Any]:
        resolved_worker_id = (worker_id or "").strip() or ACTIVE_WORKER_ID.get()
        resolved_task_id = (task_id or "").strip() or ACTIVE_TASK_ID.get()

        if resolved_worker_id and resolved_task_id:
            return self.worker_finish_task(
                resolved_task_id,
                resolved_worker_id,
                final_status,
            )

        with self._lock:
            target_task_id = (task_id or "").strip() or self._require_active_task_id()
            result = self._request(
                "POST",
                f"/{target_task_id}/finish",
                {"status": final_status},
            )

            if result.get("ok"):
                if self._active_task_id == target_task_id:
                    self._active_task_id = None
                if ACTIVE_TASK_ID.get() == target_task_id:
                    ACTIVE_TASK_ID.set(None)

            return result

    # ============================================================
    # UNIFIED APPROVAL GATE CLIENT METHODS
    # ============================================================

    def prepare_approval(
        self,
        task_id: str,
        *,
        action_type: str,
        resource_or_destination: str,
        action_preview: str,
        payload: dict[str, Any] | None,
        idempotency_key: str,
        risk_level: str | None = None,
        ttl_seconds: int | None = None,
    ) -> dict[str, Any]:
        body: dict[str, Any] = {
            "actionType": action_type,
            "resourceOrDestination": resource_or_destination,
            "actionPreview": action_preview,
            "payload": payload or {},
            "idempotencyKey": idempotency_key,
        }
        if risk_level:
            body["riskLevel"] = risk_level
        if ttl_seconds is not None:
            body["ttlSeconds"] = int(ttl_seconds)
        return self._request("POST", f"/{task_id}/approvals", body)

    def list_approvals(self, task_id: str) -> dict[str, Any]:
        return self._request("GET", f"/{task_id}/approvals")

    def approve_request(
        self,
        task_id: str,
        approval_id: str,
        *,
        expected_payload_hash: str | None = None,
        note: str | None = None,
    ) -> dict[str, Any]:
        body: dict[str, Any] = {}
        if expected_payload_hash:
            body["expectedPayloadHash"] = expected_payload_hash
        if note:
            body["note"] = note
        return self._request("POST", f"/{task_id}/approvals/{approval_id}/approve", body)

    def reject_request(
        self,
        task_id: str,
        approval_id: str,
        *,
        note: str | None = None,
    ) -> dict[str, Any]:
        body: dict[str, Any] = {}
        if note:
            body["note"] = note
        return self._request("POST", f"/{task_id}/approvals/{approval_id}/reject", body)

    def begin_approved_execution(
        self,
        task_id: str,
        approval_id: str,
        *,
        worker_id: str,
        payload_hash: str,
    ) -> dict[str, Any]:
        return self._request(
            "POST",
            f"/{task_id}/approvals/{approval_id}/worker/begin",
            {"workerId": worker_id, "payloadHash": payload_hash},
        )

    def complete_approved_execution(
        self,
        task_id: str,
        approval_id: str,
        *,
        worker_id: str,
        outcome: str,
        detail: str = "",
    ) -> dict[str, Any]:
        return self._request(
            "POST",
            f"/{task_id}/approvals/{approval_id}/worker/complete",
            {"workerId": worker_id, "outcome": outcome, "detail": detail[:300]},
        )
