"""Regression tests for zero-progress reconnect exhaustion finalization."""

from __future__ import annotations

import asyncio
import importlib
import json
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


def _make_task(task_id: str, checkpoint: dict | None = None, status: str = "running") -> dict:
    return {
        "task_id": task_id,
        "goal": "Complete autonomous workflow",
        "status": status,
        "current_step": 2,
        "checkpoint_json": json.dumps(checkpoint or {}),
    }


def _run_reconnect_exhaustion(
    *,
    task_id: str = "task-rec-1",
    worker_id: str = "w-rec-1",
    initial_checkpoint: dict | None = None,
    checkpoint_side_effect=None,
    finish_return=None,
    finish_side_effect=None,
    final_backend_status: str = "failed",
):
    ckpt = initial_checkpoint if initial_checkpoint is not None else {"notes": "step 2"}
    task_dict = _make_task(task_id, ckpt, status="running")

    fake_store = mock.MagicMock(spec=BackendTaskStateStore)
    fake_store.worker_heartbeat.return_value = {"ok": True, "status": "lease_renewed"}

    # refresh_owned_task calls get_task during reconnects; finally calls get_task once at the end.
    get_task_calls = {"count": 0}

    def _get_task(tid):
        get_task_calls["count"] += 1
        # First 7 calls are inside refresh_owned_task (while status is running); final call is in finally.
        if get_task_calls["count"] <= 7:
            return dict(task_dict)
        return {"task_id": tid, "status": final_backend_status}

    fake_store.get_task.side_effect = _get_task
    if checkpoint_side_effect is not None:
        fake_store.worker_save_checkpoint.side_effect = checkpoint_side_effect
    else:
        fake_store.worker_save_checkpoint.return_value = {"ok": True, "status": "saved"}

    if finish_side_effect is not None:
        fake_store.worker_finish_task.side_effect = finish_side_effect
    else:
        fake_store.worker_finish_task.return_value = (
            finish_return if finish_return is not None else {"ok": True, "status": "failed"}
        )

    close_browser_mock = mock.AsyncMock(return_value=None)
    release_tab_mock = mock.MagicMock(return_value={"ok": True, "status": "tab_lease_released"})
    desktop_release_mock = mock.AsyncMock(return_value=None)
    captured_contexts = []

    with mock.patch.dict(
        os.environ,
        {"AIFORGE_JWT": "test-mock-jwt-for-unit-test", "GEMINI_API_KEY": "test-mock-key"},
    ), mock.patch.object(voice, "TASK_STATE", fake_store):
        worker = importlib.import_module("autonomous_task_worker")
        reset_mock = mock.MagicMock(side_effect=worker.backend_task_state.reset_worker_task_context)

        async def _fake_connect_worker_session(client, task, tid, goal):
            ctx = voice.WORKER_RUNTIME_CONTEXT.get()
            if ctx is not None and not captured_contexts:
                captured_contexts.append(ctx)
            # Return without setting task_finished -> triggers reconnect loop with zero progress.
            return None

        with mock.patch.object(worker, "connect_worker_session", side_effect=_fake_connect_worker_session), \
             mock.patch.object(worker, "heartbeat_loop", return_value=None), \
             mock.patch.object(worker.asyncio, "sleep", new=mock.AsyncMock(return_value=None)), \
             mock.patch.object(voice, "release_worker_desktop_lease", new=desktop_release_mock), \
             mock.patch.object(worker.browser_runtime, "close_task_browser", new=close_browser_mock), \
             mock.patch.object(worker.connected_browser_control, "release_connected_browser_tab", new=release_tab_mock), \
             mock.patch.object(worker.backend_task_state, "reset_worker_task_context", new=reset_mock):
            asyncio.run(worker.execute_claimed_task(object(), worker_id, dict(task_dict)))

    return (
        fake_store,
        captured_contexts[0],
        close_browser_mock,
        release_tab_mock,
        desktop_release_mock,
        reset_mock,
    )


class AutonomousTaskWorkerReconnectExhaustionTests(unittest.TestCase):
    def test_reconnect_exhaustion_with_valid_lease_preserves_checkpoint_and_fails_task(self) -> None:
        initial_ckpt = {
            "notes": "Drafted 2 proposals",
            "user_response": {"content": "Proceed"},
            "freelance_workflow": {"shortlist": [{"title": "React App"}]},
        }
        store, ctx, close_browser, release_tab, desktop_release, reset_ctx = _run_reconnect_exhaustion(
            task_id="task-valid-1",
            worker_id="w-valid-1",
            initial_checkpoint=initial_ckpt,
            final_backend_status="failed",
        )

        store.worker_save_checkpoint.assert_called_once()
        saved_tid, saved_wid, saved_ckpt = store.worker_save_checkpoint.call_args[0]
        self.assertEqual(saved_tid, "task-valid-1")
        self.assertEqual(saved_wid, "w-valid-1")
        self.assertEqual(saved_ckpt["notes"], "Drafted 2 proposals")
        self.assertEqual(saved_ckpt["user_response"], {"content": "Proceed"})
        self.assertEqual(saved_ckpt["freelance_workflow"], {"shortlist": [{"title": "React App"}]})
        self.assertEqual(saved_ckpt["failure_reason"], "zero_progress_reconnect_cap_reached")
        self.assertEqual(saved_ckpt["reconnect_attempts"], 7)

        store.worker_finish_task.assert_called_once_with("task-valid-1", "w-valid-1", "failed")
        store.worker_release.assert_not_called()
        self.assertTrue(ctx.task_finished.is_set())
        self.assertFalse(ctx.lease_lost.is_set())

        close_browser.assert_awaited_once_with("task-valid-1")
        release_tab.assert_called_once_with(task_id="task-valid-1")
        desktop_release.assert_awaited_once()
        reset_ctx.assert_called_once()

    def test_checkpoint_save_failure_still_attempts_terminal_finalization(self) -> None:
        store, ctx, close_browser, release_tab, desktop_release, reset_ctx = _run_reconnect_exhaustion(
            task_id="task-ckpt-err",
            worker_id="w-ckpt-err",
            checkpoint_side_effect=RuntimeError("Checkpoint write failed"),
            final_backend_status="failed",
        )

        store.worker_finish_task.assert_called_once_with("task-ckpt-err", "w-ckpt-err", "failed")
        self.assertTrue(ctx.task_finished.is_set())
        close_browser.assert_awaited_once_with("task-ckpt-err")
        release_tab.assert_called_once_with(task_id="task-ckpt-err")
        desktop_release.assert_awaited_once()
        reset_ctx.assert_called_once()

    def test_expired_or_reclaimed_lease_sets_lease_lost_and_protects_replacement_worker(self) -> None:
        store, ctx, close_browser, release_tab, desktop_release, reset_ctx = _run_reconnect_exhaustion(
            task_id="task-reclaimed-1",
            worker_id="w-old-1",
            finish_return={"ok": False, "status": "lease_not_owned"},
            final_backend_status="running",
        )

        store.worker_finish_task.assert_called_once_with("task-reclaimed-1", "w-old-1", "failed")
        store.worker_release.assert_not_called()
        self.assertTrue(ctx.lease_lost.is_set())
        self.assertFalse(ctx.task_finished.is_set())

        # Replacement worker is running: must NOT close browser or release connected Chrome tab lease.
        close_browser.assert_not_awaited()
        release_tab.assert_not_called()
        desktop_release.assert_awaited_once()
        reset_ctx.assert_called_once()

    def test_backend_unavailable_during_finish_is_contained_and_runs_local_cleanup(self) -> None:
        store, ctx, close_browser, release_tab, desktop_release, reset_ctx = _run_reconnect_exhaustion(
            task_id="task-down-1",
            worker_id="w-down-1",
            finish_side_effect=OSError("Backend unreachable"),
            final_backend_status="running",
        )

        store.worker_finish_task.assert_called_once_with("task-down-1", "w-down-1", "failed")
        store.worker_release.assert_not_called()
        self.assertTrue(ctx.lease_lost.is_set())
        self.assertFalse(ctx.task_finished.is_set())
        close_browser.assert_not_awaited()
        release_tab.assert_not_called()
        desktop_release.assert_awaited_once()
        reset_ctx.assert_called_once()

    def test_heartbeat_loop_stops_immediately_once_task_finished_is_set(self) -> None:
        fake_store = mock.MagicMock(spec=BackendTaskStateStore)
        with mock.patch.dict(
            os.environ,
            {"AIFORGE_JWT": "test-mock-jwt-for-unit-test", "GEMINI_API_KEY": "test-mock-key"},
        ), mock.patch.object(voice, "TASK_STATE", fake_store):
            worker = importlib.import_module("autonomous_task_worker")
            ctx = voice.WorkerRuntimeContext(
                task_id="task-hb-1",
                worker_id="w-hb-1",
                goal="Check heartbeat stop",
            )
            ctx.task_finished.set()
            with mock.patch.object(worker.asyncio, "sleep", new=mock.AsyncMock(return_value=None)):
                asyncio.run(worker.heartbeat_loop(ctx))
            fake_store.worker_heartbeat.assert_not_called()


if __name__ == "__main__":
    unittest.main()
