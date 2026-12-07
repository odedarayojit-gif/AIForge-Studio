"""Regression tests for connected Chrome tab lease cleanup on autonomous task exit."""

from __future__ import annotations

import asyncio
import importlib
import os
import sys
import unittest
from pathlib import Path
from unittest import mock

VOICE_BRIDGE_DIR = Path(__file__).resolve().parent
if str(VOICE_BRIDGE_DIR) not in sys.path:
    sys.path.insert(0, str(VOICE_BRIDGE_DIR))

import voice_bridge_v2 as voice  # noqa: E402
from backend_task_state import BackendTaskStateStore  # noqa: E402


def _run_execute_claimed_task(
    task_id: str,
    task_status: str,
    release_tab_mock: mock.MagicMock,
    *,
    desktop_release_mock: mock.AsyncMock | None = None,
    reset_ctx_mock: mock.MagicMock | None = None,
) -> tuple[mock.AsyncMock, mock.MagicMock]:
    fake_store = mock.MagicMock(spec=BackendTaskStateStore)
    fake_store.get_task.return_value = {"task_id": task_id, "status": task_status}
    fake_store.worker_release.return_value = {"ok": True, "status": "queued"}

    desktop_mock = desktop_release_mock or mock.AsyncMock(return_value=None)

    with mock.patch.dict(
        os.environ,
        {"AIFORGE_JWT": "test-mock-jwt-for-unit-test", "GEMINI_API_KEY": "test-mock-key"},
    ), mock.patch.object(voice, "TASK_STATE", fake_store):
        worker = importlib.import_module("autonomous_task_worker")

        async def _fake_connect_worker_session(client, task, tid, goal):
            ctx = voice.WORKER_RUNTIME_CONTEXT.get()
            if ctx is not None:
                ctx.task_finished.set()

        reset_mock = reset_ctx_mock or mock.MagicMock(
            side_effect=worker.backend_task_state.reset_worker_task_context
        )

        with mock.patch.object(worker, "connect_worker_session", side_effect=_fake_connect_worker_session), \
             mock.patch.object(worker, "heartbeat_loop", return_value=None), \
             mock.patch.object(voice, "release_worker_desktop_lease", new=desktop_mock), \
             mock.patch.object(worker.browser_runtime, "close_task_browser", new=mock.AsyncMock(return_value=None)), \
             mock.patch.object(worker.connected_browser_control, "release_connected_browser_tab", new=release_tab_mock), \
             mock.patch.object(worker.backend_task_state, "reset_worker_task_context", new=reset_mock):
            asyncio.run(
                worker.execute_claimed_task(
                    object(),
                    "w-tab-cleanup-1",
                    {"task_id": task_id, "goal": "Verify browser tab cleanup", "current_step": 0},
                )
            )
    return desktop_mock, reset_mock


class AutonomousTaskWorkerTabCleanupTests(unittest.TestCase):
    def test_terminal_statuses_release_only_current_task_tab_lease(self) -> None:
        for status in ("completed", "failed", "cancelled"):
            with self.subTest(status=status):
                release_mock = mock.MagicMock(return_value={"ok": True, "status": "tab_lease_released"})
                task_id = f"task-{status}-1"
                desktop_mock, reset_mock = _run_execute_claimed_task(task_id, status, release_mock)

                release_mock.assert_called_once_with(task_id=task_id)
                desktop_mock.assert_awaited_once()
                reset_mock.assert_called_once()

    def test_non_terminal_statuses_preserve_tab_lease(self) -> None:
        for status in ("waiting_user", "running", "paused"):
            with self.subTest(status=status):
                release_mock = mock.MagicMock(return_value={"ok": True, "status": "tab_lease_released"})
                _run_execute_claimed_task(f"task-{status}-1", status, release_mock)
                release_mock.assert_not_called()

    def test_companion_unavailable_response_still_runs_desktop_and_context_cleanup(self) -> None:
        release_mock = mock.MagicMock(
            return_value={"ok": False, "status": "companion_unavailable", "message": "Offline"}
        )
        desktop_mock, reset_mock = _run_execute_claimed_task("task-offline-1", "completed", release_mock)

        release_mock.assert_called_once_with(task_id="task-offline-1")
        desktop_mock.assert_awaited_once()
        reset_mock.assert_called_once()

    def test_release_exception_still_runs_desktop_and_context_cleanup(self) -> None:
        release_mock = mock.MagicMock(side_effect=RuntimeError("Socket error"))
        desktop_mock, reset_mock = _run_execute_claimed_task("task-err-1", "failed", release_mock)

        release_mock.assert_called_once_with(task_id="task-err-1")
        desktop_mock.assert_awaited_once()
        reset_mock.assert_called_once()

    def test_multiple_tasks_release_strictly_their_own_task_ids(self) -> None:
        release_mock = mock.MagicMock(return_value={"ok": True, "status": "tab_lease_released"})
        _run_execute_claimed_task("task-alpha", "completed", release_mock)
        _run_execute_claimed_task("task-beta", "cancelled", release_mock)

        self.assertEqual(
            release_mock.call_args_list,
            [mock.call(task_id="task-alpha"), mock.call(task_id="task-beta")],
        )


if __name__ == "__main__":
    unittest.main()
