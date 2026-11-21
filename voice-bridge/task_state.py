
"""Persistent task memory and execution state for AIForge Voice V2.

Stores task progress locally so an interrupted task can be inspected
after restart. It never automatically replays previous desktop actions.

Do not store, OTPs, access tokens, or payment credentials.
"""

from __future__ import annotations

import json
import os
import threading
import uuid

from copy import deepcopy
from datetime import datetime, timezone
from pathlib import Path
from typing import Any


TERMINAL_STATUSES = {"completed", "failed", "cancelled"}
ACTIVE_STATUSES = {"running", "paused", "waiting_user"}

MAX_ACTION_HISTORY = 200
MAX_TASK_HISTORY = 25


def _timestamp() -> str:
    return datetime.now(timezone.utc).isoformat(timespec="seconds")


def _normalize_goal(value: str) -> str:
    return " ".join((value or "").casefold().split())


class TaskStateStore:
    """Thread-safe local JSON store for one active task and recent history."""

    def __init__(
        self,
        state_file: str | Path | None = None,
    ) -> None:

        if state_file is None:
            base = Path(
                os.environ.get("LOCALAPPDATA") or Path.home()
            )

            state_file = (
                base
                / "AIForge"
                / "VoiceV2"
                / "task_state.json"
            )

        self.state_file = Path(state_file)
        self._lock = threading.RLock()

    def _empty_document(self) -> dict[str, Any]:

        return {
            "version": 1,
            "active_task": None,
            "history": [],
        }

    def _read_document(self) -> dict[str, Any]:

        if not self.state_file.exists():
            return self._empty_document()

        try:
            with self.state_file.open(
                "r",
                encoding="utf-8",
            ) as file:
                document = json.load(file)

        except (OSError, json.JSONDecodeError) as exc:
            raise RuntimeError(
                f"Could not safely read task state: {exc}"
            ) from exc

        if (
            not isinstance(document, dict)
            or document.get("version") != 1
            or not isinstance(document.get("history"), list)
        ):
            raise RuntimeError(
                "Task state file has an unsupported or invalid format."
            )

        return document

    def _write_document(
        self,
        document: dict[str, Any],
    ) -> None:

        self.state_file.parent.mkdir(
            parents=True,
            exist_ok=True,
        )

        temporary_file = self.state_file.with_name(
            self.state_file.name
            + f".{threading.get_ident()}.tmp"
        )

        try:
            with temporary_file.open(
                "w",
                encoding="utf-8",
            ) as file:

                json.dump(
                    document,
                    file,
                    ensure_ascii=False,
                    indent=2,
                )

                file.flush()
                os.fsync(file.fileno())

            os.replace(
                temporary_file,
                self.state_file,
            )

        finally:
            try:
                temporary_file.unlink(missing_ok=True)
            except OSError:
                pass

    def start_task(
        self,
        goal: str,
    ) -> dict[str, Any]:
        """Start a task or resume an existing task with the same goal."""

        goal = (goal or "").strip()

        if not goal or len(goal) > 5000:
            return {
                "ok": False,
                "status": "invalid_goal",
                "message": "Task goal must contain 1-5000 characters.",
            }

        with self._lock:

            document = self._read_document()
            active = document.get("active_task")

            if active:

                if _normalize_goal(active.get("goal", "")) == (
                    _normalize_goal(goal)
                ):

                    active["status"] = "running"
                    active["updated_at"] = _timestamp()

                    self._write_document(document)

                    return {
                        "ok": True,
                        "status": "resumed",
                        "task": deepcopy(active),
                    }

                return {
                    "ok": False,
                    "status": "active_task_exists",
                    "task": deepcopy(active),
                    "message": (
                        "Another task is still active. "
                        "Inspect or finish it before starting a new task."
                    ),
                }

            now = _timestamp()

            task = {
                "task_id": uuid.uuid4().hex,
                "goal": goal,
                "status": "running",
                "created_at": now,
                "updated_at": now,
                "current_step": 0,
                "current_step_description": "",
                "actions": [],
            }

            document["active_task"] = task
            self._write_document(document)

            return {
                "ok": True,
                "status": "started",
                "task": deepcopy(task),
            }

    
    def resume_task(self) -> dict[str, Any]:
        """Resume an existing paused task without creating another task."""

        with self._lock:
            document = self._read_document()
            task = document.get("active_task")

            if not task:
                return {
                    "ok": False,
                    "status": "no_active_task",
                }

            current_status = task.get("status")

            if current_status == "waiting_user":
                return {
                    "ok": False,
                    "status": "waiting_for_user",
                    "task": deepcopy(task),
                }

            if current_status == "running":
                return {
                    "ok": True,
                    "status": "already_running",
                    "task": deepcopy(task),
                }

            if current_status != "paused":
                return {
                    "ok": False,
                    "status": "invalid_resume_state",
                    "task": deepcopy(task),
                }

            task["status"] = "running"
            task["updated_at"] = _timestamp()

            self._write_document(document)

            return {
                "ok": True,
                "status": "resumed",
                "task": deepcopy(task),
            }


    def get_active_task(self) -> dict[str, Any] | None:

        with self._lock:
            document = self._read_document()

            return deepcopy(
                document.get("active_task")
            )

    def get_history(
        self,
        limit: int = 10,
    ) -> list[dict[str, Any]]:

        if not 1 <= limit <= MAX_TASK_HISTORY:
            raise ValueError(
                f"History limit must be between 1 and {MAX_TASK_HISTORY}."
            )

        with self._lock:
            document = self._read_document()

            return deepcopy(
                document["history"][-limit:]
            )

    def set_current_step(
        self,
        description: str,
    ) -> dict[str, Any]:

        with self._lock:

            document = self._read_document()
            task = document.get("active_task")

            if not task:
                return {
                    "ok": False,
                    "status": "no_active_task",
                }

            task["current_step_description"] = (
                str(description).strip()[:500]
            )

            task["updated_at"] = _timestamp()

            self._write_document(document)

            return {
                "ok": True,
                "status": "step_updated",
            }

    def record_action(
        self,
        tool_name: str,
        action: str,
        result: dict[str, Any],
    ) -> dict[str, Any]:
        """Record every attempt, but count only successful actions."""

        with self._lock:

            document = self._read_document()
            task = document.get("active_task")

            if not task:
                return {
                    "ok": False,
                    "status": "no_active_task",
                }

            if not isinstance(result, dict):
                result = {}

            actions = task.setdefault("actions", [])

            successful = bool(result.get("ok", False))

            current_step = int(task.get("current_step", 0))
            attempt_number = len(actions) + 1

            record = {
                "attempt": attempt_number,
                "step": current_step + 1,
                "completed": successful,
                "tool": str(tool_name)[:100],
                "action": str(action)[:100],
                "ok": successful,
                "result_status": str(
                    result.get("status", "unknown")
                )[:100],
                "timestamp": _timestamp(),
            }

            actions.append(record)

            task["actions"] = actions[-MAX_ACTION_HISTORY:]

            if successful:
                task["current_step"] = current_step + 1

            task["updated_at"] = _timestamp()
            task["status"] = "running"

            self._write_document(document)

            return {
                "ok": True,
                "status": "action_recorded",
                "attempt": attempt_number,
                "completed": successful,
                "current_step": task["current_step"],
            }

    def set_status(
        self,
        status: str,
    ) -> dict[str, Any]:

        if status not in ACTIVE_STATUSES:
            return {
                "ok": False,
                "status": "invalid_status",
            }

        with self._lock:

            document = self._read_document()
            task = document.get("active_task")

            if not task:
                return {
                    "ok": False,
                    "status": "no_active_task",
                }

            task["status"] = status
            task["updated_at"] = _timestamp()

            self._write_document(document)

            return {
                "ok": True,
                "status": status,
            }

    def finish_task(
        self,
        final_status: str = "completed",
    ) -> dict[str, Any]:

        if final_status not in TERMINAL_STATUSES:
            return {
                "ok": False,
                "status": "invalid_final_status",
            }

        with self._lock:

            document = self._read_document()
            task = document.get("active_task")

            if not task:
                return {
                    "ok": False,
                    "status": "no_active_task",
                }

            task["status"] = final_status
            task["updated_at"] = _timestamp()
            task["finished_at"] = _timestamp()

            document["history"].append(task)
            document["history"] = document["history"][
                -MAX_TASK_HISTORY:
            ]

            document["active_task"] = None

            self._write_document(document)

            return {
                "ok": True,
                "status": final_status,
                "task_id": task["task_id"],
            }
