"""Regression tests for pre-execution mutating action intent and idempotency guards."""

from __future__ import annotations

import asyncio
import importlib
import os
import sys
import unittest
from pathlib import Path
from types import SimpleNamespace
from unittest import mock

VOICE_BRIDGE_DIR = Path(__file__).resolve().parent
if str(VOICE_BRIDGE_DIR) not in sys.path:
    sys.path.insert(0, str(VOICE_BRIDGE_DIR))

import voice_bridge_v2 as voice  # noqa: E402
from backend_task_state import BackendTaskStateStore  # noqa: E402


def _make_tool_message(call_name: str, args: dict, call_id: str = "call-1") -> SimpleNamespace:
    fc = SimpleNamespace(name=call_name, args=args, id=call_id)
    return SimpleNamespace(tool_call=SimpleNamespace(function_calls=[fc]))


class _FakeSession:
    def __init__(self, session_type: str = "worker", is_worker_session: bool = True) -> None:
        self.responses: list = []
        self.is_worker_session = is_worker_session
        self.session_type = session_type

    async def send_tool_response(self, *, function_responses=None, **_kwargs):
        self.responses.extend(function_responses or [])


class ActionIdempotencyDispatchTests(unittest.TestCase):
    def tearDown(self) -> None:
        if voice.WORKER_DESKTOP_ACTION_LOCK.locked():
            voice.WORKER_DESKTOP_ACTION_LOCK.release()
        voice.WORKER_DESKTOP_ACTION_LOCK = asyncio.Lock()

    def test_mutating_vs_readonly_classification(self) -> None:
        self.assertTrue(voice.is_mutating_worker_action("perform_playwright_action", {"action": "click"}))
        self.assertTrue(voice.is_mutating_worker_action("send_communication_message", {"message": "hi"}))
        self.assertTrue(voice.is_mutating_worker_action("control_connected_browser", {"operation": "CLICK"}))
        self.assertFalse(voice.is_mutating_worker_action("control_connected_browser", {"operation": "READ_PAGE_CONTENT"}))
        self.assertFalse(voice.is_mutating_worker_action("control_connected_browser", {"operation": "LIST_TABS"}))
        self.assertFalse(voice.is_mutating_worker_action("observe_desktop_screen", {}))
        self.assertFalse(voice.is_mutating_worker_action("inspect_playwright_page", {}))

    def test_mutating_action_persists_started_before_dispatch_and_finalizes_succeeded(self) -> None:
        call_order: list[tuple[str, str | None]] = []
        fake_store = mock.MagicMock(spec=BackendTaskStateStore)

        def _record_action(*args, **kwargs):
            call_order.append(("record", kwargs.get("execution_state")))
            return {"ok": True, "status": "action_recorded", "step": 1}

        fake_store.worker_record_action.side_effect = _record_action

        async def _fake_pw_action(*_a, **_kw):
            call_order.append(("dispatch", None))
            return {"ok": True, "status": "clicked"}

        ctx = voice.WorkerRuntimeContext(task_id="t-1", worker_id="w-1", goal="Click submit", current_step=1)
        token = voice.WORKER_RUNTIME_CONTEXT.set(ctx)
        session = _FakeSession()
        try:
            with mock.patch.dict(os.environ, {"AIFORGE_WORKER_MODE": "1"}), \
                 mock.patch.object(voice, "TASK_STATE", fake_store), \
                 mock.patch.object(voice, "ensure_worker_lease", new=mock.AsyncMock(return_value={"ok": True})), \
                 mock.patch.object(voice, "perform_playwright_action", new=mock.AsyncMock(side_effect=_fake_pw_action)):
                asyncio.run(
                    voice.handle_live_tool_calls(
                        session,
                        _make_tool_message("perform_playwright_action", {"action": "click", "target": "#submit"}),
                    )
                )
        finally:
            voice.WORKER_RUNTIME_CONTEXT.reset(token)

        self.assertEqual(call_order, [("record", "started"), ("dispatch", None), ("record", "succeeded")])
        first_key = fake_store.worker_record_action.call_args_list[0].kwargs["idempotency_key"]
        second_key = fake_store.worker_record_action.call_args_list[1].kwargs["idempotency_key"]
        self.assertEqual(first_key, second_key)
        self.assertIsNone(ctx.unresolved_action)

    def test_intent_persist_failure_prevents_external_dispatch(self) -> None:
        fake_store = mock.MagicMock(spec=BackendTaskStateStore)
        fake_store.worker_record_action.side_effect = OSError("Backend down")
        dispatch_mock = mock.AsyncMock(return_value={"ok": True})

        ctx = voice.WorkerRuntimeContext(task_id="t-2", worker_id="w-1", goal="Click submit", current_step=1)
        token = voice.WORKER_RUNTIME_CONTEXT.set(ctx)
        session = _FakeSession()
        try:
            with mock.patch.dict(os.environ, {"AIFORGE_WORKER_MODE": "1"}), \
                 mock.patch.object(voice, "TASK_STATE", fake_store), \
                 mock.patch.object(voice, "ensure_worker_lease", new=mock.AsyncMock(return_value={"ok": True})), \
                 mock.patch.object(voice, "perform_playwright_action", new=dispatch_mock):
                asyncio.run(
                    voice.handle_live_tool_calls(
                        session,
                        _make_tool_message("perform_playwright_action", {"action": "click", "target": "#submit"}),
                    )
                )
        finally:
            voice.WORKER_RUNTIME_CONTEXT.reset(token)

        dispatch_mock.assert_not_awaited()
        self.assertEqual(session.responses[0].response["status"], "action_intent_persist_failed")

    def test_deterministic_rejection_records_failed_and_timeout_records_outcome_unknown(self) -> None:
        for tool_res, expected_state, expect_unresolved in [
            ({"ok": False, "status": "element_not_found"}, "failed", False),
            ({"ok": False, "status": "browser_timeout"}, "outcome_unknown", True),
        ]:
            with self.subTest(expected_state=expected_state):
                fake_store = mock.MagicMock(spec=BackendTaskStateStore)
                fake_store.worker_record_action.return_value = {"ok": True, "status": "ok", "step": 1}

                ctx = voice.WorkerRuntimeContext(task_id="t-3", worker_id="w-1", goal="Click", current_step=1)
                token = voice.WORKER_RUNTIME_CONTEXT.set(ctx)
                session = _FakeSession()
                try:
                    with mock.patch.dict(os.environ, {"AIFORGE_WORKER_MODE": "1"}), \
                         mock.patch.object(voice, "TASK_STATE", fake_store), \
                         mock.patch.object(voice, "ensure_worker_lease", new=mock.AsyncMock(return_value={"ok": True})), \
                         mock.patch.object(voice, "perform_playwright_action", new=mock.AsyncMock(return_value=tool_res)):
                        asyncio.run(
                            voice.handle_live_tool_calls(
                                session,
                                _make_tool_message("perform_playwright_action", {"action": "click", "target": "#btn"}),
                            )
                        )
                finally:
                    voice.WORKER_RUNTIME_CONTEXT.reset(token)

                final_kwargs = fake_store.worker_record_action.call_args_list[1].kwargs
                self.assertEqual(final_kwargs["execution_state"], expected_state)
                self.assertEqual(ctx.unresolved_action is not None, expect_unresolved)

    def test_unresolved_action_blocks_duplicate_mutating_dispatch_and_allows_reconcile_or_wait(self) -> None:
        fake_store = mock.MagicMock(spec=BackendTaskStateStore)
        fake_store.worker_record_action.return_value = {"ok": True, "status": "action_updated", "step": 1}
        fake_store.worker_set_status.return_value = {"ok": True, "status": "waiting_user"}
        fake_store.worker_save_checkpoint.return_value = {"ok": True, "status": "saved"}
        dispatch_mock = mock.AsyncMock(return_value={"ok": True})

        ctx = voice.WorkerRuntimeContext(
            task_id="t-4",
            worker_id="w-2",
            goal="Send message",
            current_step=1,
            unresolved_action={
                "idempotency_key": "t-4:1:send_communication_message:abc",
                "tool": "send_communication_message",
                "action": "send",
                "target": "chat",
                "execution_state": "started",
            },
        )
        token = voice.WORKER_RUNTIME_CONTEXT.set(ctx)
        session = _FakeSession()
        try:
            with mock.patch.dict(os.environ, {"AIFORGE_WORKER_MODE": "1"}), \
                 mock.patch.object(voice, "TASK_STATE", fake_store), \
                 mock.patch.object(voice, "ensure_worker_lease", new=mock.AsyncMock(return_value={"ok": True})), \
                 mock.patch.object(voice, "perform_playwright_action", new=dispatch_mock):
                # 1. Mutating dispatch must be blocked
                asyncio.run(
                    voice.handle_live_tool_calls(
                        session,
                        _make_tool_message("perform_playwright_action", {"action": "click", "target": "#send"}),
                    )
                )
                dispatch_mock.assert_not_awaited()
                self.assertEqual(session.responses[0].response["status"], "unresolved_action_pending")

                # 2. Reconcile as succeeded clears unresolved_action and allows continuation
                rec = asyncio.run(voice.reconcile_unresolved_worker_action(ctx, "succeeded"))
                self.assertTrue(rec["ok"])
                self.assertIsNone(ctx.unresolved_action)

                asyncio.run(
                    voice.handle_live_tool_calls(
                        session,
                        _make_tool_message("perform_playwright_action", {"action": "click", "target": "#next"}, "call-2"),
                    )
                )
                dispatch_mock.assert_awaited_once()
        finally:
            voice.WORKER_RUNTIME_CONTEXT.reset(token)

    def test_readonly_connected_browser_keeps_posthoc_recording(self) -> None:
        fake_store = mock.MagicMock(spec=BackendTaskStateStore)
        fake_store.worker_record_action.return_value = {"ok": True, "status": "action_recorded", "step": 1}

        ctx = voice.WorkerRuntimeContext(task_id="t-5", worker_id="w-1", goal="Read page", current_step=1)
        token = voice.WORKER_RUNTIME_CONTEXT.set(ctx)
        session = _FakeSession()
        try:
            with mock.patch.dict(os.environ, {"AIFORGE_WORKER_MODE": "1"}), \
                 mock.patch.object(voice, "TASK_STATE", fake_store), \
                 mock.patch.object(voice, "ensure_worker_lease", new=mock.AsyncMock(return_value={"ok": True})), \
                 mock.patch.object(voice, "control_connected_browser", return_value={"ok": True, "status": "ok", "content": "hi"}):
                asyncio.run(
                    voice.handle_live_tool_calls(
                        session,
                        _make_tool_message("control_connected_browser", {"operation": "READ_PAGE_CONTENT"}),
                    )
                )
        finally:
            voice.WORKER_RUNTIME_CONTEXT.reset(token)

        fake_store.worker_record_action.assert_called_once()
        self.assertIsNone(fake_store.worker_record_action.call_args.kwargs.get("execution_state"))

    def test_final_record_failure_leaves_unresolved_action_recoverable(self) -> None:
        fake_store = mock.MagicMock(spec=BackendTaskStateStore)
        fake_store.worker_record_action.side_effect = [
            {"ok": True, "status": "action_recorded", "step": 1},
            OSError("Final persist failed"),
        ]

        ctx = voice.WorkerRuntimeContext(task_id="t-6", worker_id="w-1", goal="Click", current_step=1)
        token = voice.WORKER_RUNTIME_CONTEXT.set(ctx)
        session = _FakeSession()
        try:
            with mock.patch.dict(os.environ, {"AIFORGE_WORKER_MODE": "1"}), \
                 mock.patch.object(voice, "TASK_STATE", fake_store), \
                 mock.patch.object(voice, "ensure_worker_lease", new=mock.AsyncMock(return_value={"ok": True})), \
                 mock.patch.object(voice, "perform_playwright_action", new=mock.AsyncMock(return_value={"ok": True, "status": "clicked"})):
                asyncio.run(
                    voice.handle_live_tool_calls(
                        session,
                        _make_tool_message("perform_playwright_action", {"action": "click", "target": "#save"}),
                    )
                )
        finally:
            voice.WORKER_RUNTIME_CONTEXT.reset(token)

        self.assertIsNotNone(ctx.unresolved_action)
        self.assertEqual(ctx.unresolved_action["execution_state"], "started")

    def test_crash_reclaim_populates_unresolved_action_from_task_actions(self) -> None:
        fake_store = mock.MagicMock(spec=BackendTaskStateStore)
        with mock.patch.dict(
            os.environ,
            {"AIFORGE_JWT": "test-mock-jwt-for-unit-test", "GEMINI_API_KEY": "test-mock-key"},
        ), mock.patch.object(voice, "TASK_STATE", fake_store):
            worker = importlib.import_module("autonomous_task_worker")
            unresolved = worker.find_unresolved_action(
                {
                    "task_id": "t-reclaim",
                    "actions": [
                        {"step": 1, "tool": "send_communication_message", "action": "send", "execution_state": "outcome_unknown", "idempotency_key": "k-1"}
                    ],
                }
            )
            self.assertIsNotNone(unresolved)
            self.assertEqual(unresolved["execution_state"], "outcome_unknown")
            self.assertEqual(unresolved["idempotency_key"], "k-1")

    def test_worker_complete_task_rejected_when_unresolved_action_pending(self) -> None:
        fake_store = mock.MagicMock(spec=BackendTaskStateStore)
        ctx = voice.WorkerRuntimeContext(
            task_id="t-18d-1",
            worker_id="w-1",
            goal="Send",
            current_step=1,
            unresolved_action={
                "idempotency_key": "k-18d-1",
                "tool": "send_communication_message",
                "action": "send",
                "target": "Alice",
                "execution_state": "outcome_unknown",
            },
        )
        token = voice.WORKER_RUNTIME_CONTEXT.set(ctx)
        session = _FakeSession()
        try:
            with mock.patch.dict(os.environ, {"AIFORGE_WORKER_MODE": "1"}), \
                 mock.patch.object(voice, "TASK_STATE", fake_store), \
                 mock.patch.object(voice, "ensure_worker_lease", new=mock.AsyncMock(return_value={"ok": True})):
                asyncio.run(
                    voice.handle_live_tool_calls(
                        session,
                        _make_tool_message("worker_complete_task", {"verification_note": "Done"}),
                    )
                )
        finally:
            voice.WORKER_RUNTIME_CONTEXT.reset(token)

        resp = session.responses[-1].response
        self.assertFalse(resp["ok"])
        self.assertEqual(resp["status"], "unresolved_action_pending")
        fake_store.worker_finish_task.assert_not_called()

    def test_worker_complete_task_rejected_even_with_verification_evidence(self) -> None:
        fake_store = mock.MagicMock(spec=BackendTaskStateStore)
        ctx = voice.WorkerRuntimeContext(
            task_id="t-18d-2",
            worker_id="w-1",
            goal="Send",
            current_step=1,
            verification_evidence="observe_desktop_screen: verified",
            unresolved_action={
                "idempotency_key": "k-18d-2",
                "tool": "execute_desktop_action",
                "action": "click",
                "target": "Save",
                "execution_state": "started",
            },
        )
        token = voice.WORKER_RUNTIME_CONTEXT.set(ctx)
        session = _FakeSession()
        try:
            with mock.patch.dict(os.environ, {"AIFORGE_WORKER_MODE": "1"}), \
                 mock.patch.object(voice, "TASK_STATE", fake_store), \
                 mock.patch.object(voice, "ensure_worker_lease", new=mock.AsyncMock(return_value={"ok": True})):
                asyncio.run(
                    voice.handle_live_tool_calls(
                        session,
                        _make_tool_message("worker_complete_task", {"verification_note": "Looks done"}),
                    )
                )
        finally:
            voice.WORKER_RUNTIME_CONTEXT.reset(token)

        resp = session.responses[-1].response
        self.assertFalse(resp["ok"])
        self.assertEqual(resp["status"], "unresolved_action_pending")
        fake_store.worker_finish_task.assert_not_called()

    def test_readonly_inspection_allowed_and_records_observation_while_unresolved(self) -> None:
        fake_store = mock.MagicMock(spec=BackendTaskStateStore)
        fake_store.worker_record_action.return_value = {"ok": True, "status": "action_recorded", "step": 1}
        ctx = voice.WorkerRuntimeContext(
            task_id="t-18d-3",
            worker_id="w-1",
            goal="Inspect",
            current_step=1,
            unresolved_action={
                "idempotency_key": "k-18d-3",
                "tool": "perform_playwright_action",
                "action": "click",
                "target": "#submit",
                "execution_state": "outcome_unknown",
            },
        )
        token = voice.WORKER_RUNTIME_CONTEXT.set(ctx)
        session = _FakeSession()
        try:
            with mock.patch.dict(os.environ, {"AIFORGE_WORKER_MODE": "1"}), \
                 mock.patch.object(voice, "TASK_STATE", fake_store), \
                 mock.patch.object(voice, "ensure_worker_lease", new=mock.AsyncMock(return_value={"ok": True})), \
                 mock.patch.object(
                     voice,
                     "inspect_playwright_page",
                     new=mock.AsyncMock(return_value={"ok": True, "status": "verified_succeeded", "target": "#submit"}),
                 ):
                asyncio.run(
                    voice.handle_live_tool_calls(
                        session,
                        _make_tool_message("inspect_playwright_page", {"target": "#submit"}),
                    )
                )
        finally:
            voice.WORKER_RUNTIME_CONTEXT.reset(token)

        resp = session.responses[-1].response
        self.assertTrue(resp["ok"])
        self.assertIsNotNone(ctx.latest_reconciliation_observation)
        self.assertEqual(ctx.latest_reconciliation_observation["observed_outcome"], "succeeded")

    def test_model_notes_or_state_alone_cannot_reconcile_unresolved_action(self) -> None:
        fake_store = mock.MagicMock(spec=BackendTaskStateStore)
        ctx = voice.WorkerRuntimeContext(
            task_id="t-18d-4",
            worker_id="w-1",
            goal="Click",
            current_step=1,
            unresolved_action={
                "idempotency_key": "k-18d-4",
                "tool": "perform_playwright_action",
                "action": "click",
                "target": "#submit",
                "execution_state": "outcome_unknown",
            },
        )
        token = voice.WORKER_RUNTIME_CONTEXT.set(ctx)
        session = _FakeSession()
        try:
            with mock.patch.dict(os.environ, {"AIFORGE_WORKER_MODE": "1"}), \
                 mock.patch.object(voice, "TASK_STATE", fake_store), \
                 mock.patch.object(voice, "ensure_worker_lease", new=mock.AsyncMock(return_value={"ok": True})):
                asyncio.run(
                    voice.handle_live_tool_calls(
                        session,
                        _make_tool_message(
                            "worker_save_checkpoint",
                            {
                                "reconciled_action_state": "succeeded",
                                "checkpoint": {
                                    "version": 1,
                                    "current_step": 1,
                                    "last_action": "click",
                                    "verification": "verified",
                                    "notes": "I think it succeeded",
                                },
                            },
                        ),
                    )
                )
        finally:
            voice.WORKER_RUNTIME_CONTEXT.reset(token)

        resp = session.responses[-1].response
        self.assertFalse(resp["ok"])
        self.assertEqual(resp["status"], "reconciliation_evidence_required")
        self.assertIsNotNone(ctx.unresolved_action)
        fake_store.worker_record_action.assert_not_called()

    def test_unverifiable_readonly_observation_keeps_unresolved_action(self) -> None:
        fake_store = mock.MagicMock(spec=BackendTaskStateStore)
        fake_store.worker_record_action.return_value = {"ok": True, "status": "action_recorded", "step": 1}
        fake_store.worker_save_checkpoint.return_value = {"ok": True, "status": "checkpoint_saved"}
        ctx = voice.WorkerRuntimeContext(
            task_id="t-18d-5",
            worker_id="w-1",
            goal="Inspect",
            current_step=1,
            unresolved_action={
                "idempotency_key": "k-18d-5",
                "tool": "observe_desktop_screen",
                "action": "click",
                "target": "Send",
                "execution_state": "started",
            },
        )
        token = voice.WORKER_RUNTIME_CONTEXT.set(ctx)
        session = _FakeSession()
        try:
            with mock.patch.dict(os.environ, {"AIFORGE_WORKER_MODE": "1"}), \
                 mock.patch.object(voice, "TASK_STATE", fake_store), \
                 mock.patch.object(voice, "ensure_worker_lease", new=mock.AsyncMock(return_value={"ok": True})), \
                 mock.patch.object(
                     voice,
                     "inspect_playwright_page",
                     new=mock.AsyncMock(return_value={"ok": True, "status": "page_inspected"}),
                 ):
                asyncio.run(
                    voice.handle_live_tool_calls(
                        session,
                        _make_tool_message("inspect_playwright_page", {}),
                    )
                )
                asyncio.run(
                    voice.handle_live_tool_calls(
                        session,
                        _make_tool_message(
                            "worker_save_checkpoint",
                            {
                                "checkpoint": {
                                    "version": 1,
                                    "current_step": 1,
                                    "last_action": "inspect",
                                    "verification": "pending",
                                    "notes": "Unclear from screenshot",
                                }
                            },
                        ),
                    )
                )
        finally:
            voice.WORKER_RUNTIME_CONTEXT.reset(token)

        self.assertIsNotNone(ctx.unresolved_action)
        for call in fake_store.worker_record_action.call_args_list:
            self.assertNotIn(call.kwargs.get("execution_state"), {"succeeded", "failed"})

    def test_mismatched_target_observation_cannot_reconcile(self) -> None:
        fake_store = mock.MagicMock(spec=BackendTaskStateStore)
        fake_store.worker_record_action.return_value = {"ok": True, "status": "action_recorded", "step": 1}
        ctx = voice.WorkerRuntimeContext(
            task_id="t-18d-6",
            worker_id="w-1",
            goal="Inspect",
            current_step=1,
            unresolved_action={
                "idempotency_key": "k-18d-6",
                "tool": "perform_playwright_action",
                "action": "click",
                "target": "#submit",
                "execution_state": "outcome_unknown",
            },
        )
        token = voice.WORKER_RUNTIME_CONTEXT.set(ctx)
        session = _FakeSession()
        try:
            with mock.patch.dict(os.environ, {"AIFORGE_WORKER_MODE": "1"}), \
                 mock.patch.object(voice, "TASK_STATE", fake_store), \
                 mock.patch.object(voice, "ensure_worker_lease", new=mock.AsyncMock(return_value={"ok": True})), \
                 mock.patch.object(
                     voice,
                     "inspect_playwright_page",
                     new=mock.AsyncMock(return_value={"ok": True, "status": "verified_succeeded", "target": "#other"}),
                 ):
                asyncio.run(
                    voice.handle_live_tool_calls(
                        session,
                        _make_tool_message("inspect_playwright_page", {"target": "#other"}),
                    )
                )
                asyncio.run(
                    voice.handle_live_tool_calls(
                        session,
                        _make_tool_message(
                            "worker_save_checkpoint",
                            {
                                "reconciled_action_state": "succeeded",
                                "checkpoint": {
                                    "version": 1,
                                    "current_step": 1,
                                    "last_action": "inspect",
                                    "verification": "verified",
                                    "notes": "Wrong target",
                                },
                            },
                        ),
                    )
                )
        finally:
            voice.WORKER_RUNTIME_CONTEXT.reset(token)

        resp = session.responses[-1].response
        self.assertFalse(resp["ok"])
        self.assertEqual(resp["status"], "reconciliation_target_mismatch")
        self.assertIsNotNone(ctx.unresolved_action)

    def test_verified_succeeded_observation_reconciles_and_allows_completion(self) -> None:
        fake_store = mock.MagicMock(spec=BackendTaskStateStore)
        fake_store.worker_record_action.return_value = {"ok": True, "status": "action_recorded", "step": 1}
        fake_store.worker_save_checkpoint.return_value = {"ok": True, "status": "checkpoint_saved"}
        fake_store.worker_finish_task.return_value = {"ok": True, "status": "completed"}
        ctx = voice.WorkerRuntimeContext(
            task_id="t-18d-7",
            worker_id="w-1",
            goal="Send",
            current_step=1,
            unresolved_action={
                "idempotency_key": "k-18d-7",
                "tool": "send_communication_message",
                "action": "send",
                "target": "Alice",
                "execution_state": "outcome_unknown",
            },
        )
        token = voice.WORKER_RUNTIME_CONTEXT.set(ctx)
        session = _FakeSession()
        try:
            with mock.patch.dict(os.environ, {"AIFORGE_WORKER_MODE": "1"}), \
                 mock.patch.object(voice, "TASK_STATE", fake_store), \
                 mock.patch.object(voice, "ensure_worker_lease", new=mock.AsyncMock(return_value={"ok": True})), \
                 mock.patch.object(voice, "acquire_worker_desktop_lease", new=mock.AsyncMock(return_value=None)), \
                 mock.patch.object(
                     voice,
                     "evaluate_worker_presence_policy",
                     return_value={"allowed": True, "presence": {"state": "USER_ACTIVE"}},
                 ), \
                 mock.patch.object(
                     voice,
                     "read_visible_communication",
                     new=mock.AsyncMock(return_value={"ok": True, "status": "confirmed", "target": "Alice"}),
                 ):
                asyncio.run(
                    voice.handle_live_tool_calls(
                        session,
                        _make_tool_message("read_visible_communication", {"target": "Alice"}),
                    )
                )
                asyncio.run(
                    voice.handle_live_tool_calls(
                        session,
                        _make_tool_message(
                            "worker_save_checkpoint",
                            {
                                "checkpoint": {
                                    "version": 1,
                                    "current_step": 1,
                                    "last_action": "reconcile_send",
                                    "verification": "confirmed",
                                    "notes": "Message visible in sent thread",
                                }
                            },
                        ),
                    )
                )
                self.assertIsNone(ctx.unresolved_action)
                asyncio.run(
                    voice.handle_live_tool_calls(
                        session,
                        _make_tool_message("worker_complete_task", {"verification_note": "Verified sent"}),
                    )
                )
        finally:
            voice.WORKER_RUNTIME_CONTEXT.reset(token)

        self.assertTrue(session.responses[-1].response["ok"])
        fake_store.worker_finish_task.assert_called_once()
        reconcile_calls = [
            c for c in fake_store.worker_record_action.call_args_list
            if c.kwargs.get("idempotency_key") == "k-18d-7"
        ]
        self.assertEqual(len(reconcile_calls), 1)
        self.assertEqual(reconcile_calls[0].kwargs.get("execution_state"), "succeeded")

    def test_verified_failed_observation_reconciles_and_allows_fresh_retry(self) -> None:
        fake_store = mock.MagicMock(spec=BackendTaskStateStore)
        fake_store.worker_record_action.return_value = {"ok": True, "status": "action_recorded", "step": 1}
        fake_store.worker_save_checkpoint.return_value = {"ok": True, "status": "checkpoint_saved"}
        ctx = voice.WorkerRuntimeContext(
            task_id="t-18d-8",
            worker_id="w-1",
            goal="Click",
            current_step=1,
            unresolved_action={
                "idempotency_key": "k-18d-8",
                "tool": "perform_playwright_action",
                "action": "click",
                "target": "#submit",
                "execution_state": "started",
            },
        )
        token = voice.WORKER_RUNTIME_CONTEXT.set(ctx)
        session = _FakeSession()
        try:
            with mock.patch.dict(os.environ, {"AIFORGE_WORKER_MODE": "1"}), \
                 mock.patch.object(voice, "TASK_STATE", fake_store), \
                 mock.patch.object(voice, "ensure_worker_lease", new=mock.AsyncMock(return_value={"ok": True})), \
                 mock.patch.object(
                     voice,
                     "inspect_playwright_page",
                     new=mock.AsyncMock(return_value={"ok": True, "observed_outcome": "failed", "target": "#submit"}),
                 ), \
                 mock.patch.object(
                     voice,
                     "perform_playwright_action",
                     new=mock.AsyncMock(return_value={"ok": True, "status": "clicked"}),
                 ) as mock_pw:
                asyncio.run(
                    voice.handle_live_tool_calls(
                        session,
                        _make_tool_message("inspect_playwright_page", {"target": "#submit"}),
                    )
                )
                asyncio.run(
                    voice.handle_live_tool_calls(
                        session,
                        _make_tool_message(
                            "worker_save_checkpoint",
                            {
                                "checkpoint": {
                                    "version": 1,
                                    "current_step": 1,
                                    "last_action": "reconcile_click",
                                    "verification": "not_applied",
                                    "notes": "Button still unclicked",
                                }
                            },
                        ),
                    )
                )
                self.assertIsNone(ctx.unresolved_action)
                asyncio.run(
                    voice.handle_live_tool_calls(
                        session,
                        _make_tool_message("perform_playwright_action", {"action": "click", "target": "#submit"}),
                    )
                )
        finally:
            voice.WORKER_RUNTIME_CONTEXT.reset(token)

        mock_pw.assert_awaited_once()
        self.assertTrue(session.responses[-1].response["ok"])

    def test_backend_reconcile_rejection_retains_unresolved_action_and_blocks_completion(self) -> None:
        fake_store = mock.MagicMock(spec=BackendTaskStateStore)
        fake_store.worker_record_action.side_effect = [
            {"ok": True, "status": "action_recorded", "step": 1},
            {"ok": False, "status": "lease_lost"},
        ]
        ctx = voice.WorkerRuntimeContext(
            task_id="t-18d-11",
            worker_id="w-1",
            goal="Send",
            current_step=1,
            unresolved_action={
                "idempotency_key": "k-18d-11",
                "tool": "send_communication_message",
                "action": "send",
                "target": "Alice",
                "execution_state": "outcome_unknown",
            },
        )
        token = voice.WORKER_RUNTIME_CONTEXT.set(ctx)
        session = _FakeSession()
        try:
            with mock.patch.dict(os.environ, {"AIFORGE_WORKER_MODE": "1"}), \
                 mock.patch.object(voice, "TASK_STATE", fake_store), \
                 mock.patch.object(voice, "ensure_worker_lease", new=mock.AsyncMock(return_value={"ok": True})), \
                 mock.patch.object(voice, "acquire_worker_desktop_lease", new=mock.AsyncMock(return_value=None)), \
                 mock.patch.object(
                     voice,
                     "evaluate_worker_presence_policy",
                     return_value={"allowed": True, "presence": {"state": "USER_ACTIVE"}},
                 ), \
                 mock.patch.object(
                     voice,
                     "read_visible_communication",
                     new=mock.AsyncMock(return_value={"ok": True, "status": "confirmed", "target": "Alice"}),
                 ):
                asyncio.run(
                    voice.handle_live_tool_calls(
                        session,
                        _make_tool_message("read_visible_communication", {"target": "Alice"}),
                    )
                )
                asyncio.run(
                    voice.handle_live_tool_calls(
                        session,
                        _make_tool_message(
                            "worker_save_checkpoint",
                            {
                                "checkpoint": {
                                    "version": 1,
                                    "current_step": 1,
                                    "last_action": "reconcile",
                                    "verification": "confirmed",
                                    "notes": "Backend rejects",
                                }
                            },
                        ),
                    )
                )
                self.assertFalse(session.responses[-1].response["ok"])
                self.assertIsNotNone(ctx.unresolved_action)
                asyncio.run(
                    voice.handle_live_tool_calls(
                        session,
                        _make_tool_message("worker_complete_task", {"verification_note": "Done"}),
                    )
                )
        finally:
            voice.WORKER_RUNTIME_CONTEXT.reset(token)

        self.assertEqual(session.responses[-1].response["status"], "unresolved_action_pending")
        fake_store.worker_finish_task.assert_not_called()

    def test_worker_wait_for_user_works_while_unresolved_and_preserves_state(self) -> None:
        fake_store = mock.MagicMock(spec=BackendTaskStateStore)
        fake_store.worker_save_checkpoint.return_value = {"ok": True, "status": "checkpoint_saved"}
        fake_store.worker_set_status.return_value = {"ok": True, "status": "waiting_user"}
        ctx = voice.WorkerRuntimeContext(
            task_id="t-18d-12",
            worker_id="w-1",
            goal="Send",
            current_step=1,
            unresolved_action={
                "idempotency_key": "k-18d-12",
                "tool": "send_communication_message",
                "action": "send",
                "target": "Alice",
                "execution_state": "outcome_unknown",
            },
        )
        token = voice.WORKER_RUNTIME_CONTEXT.set(ctx)
        session = _FakeSession()
        try:
            with mock.patch.dict(os.environ, {"AIFORGE_WORKER_MODE": "1"}), \
                 mock.patch.object(voice, "TASK_STATE", fake_store), \
                 mock.patch.object(voice, "ensure_worker_lease", new=mock.AsyncMock(return_value={"ok": True})):
                asyncio.run(
                    voice.handle_live_tool_calls(
                        session,
                        _make_tool_message("worker_wait_for_user", {"reason": "Please confirm if message arrived"}),
                    )
                )
        finally:
            voice.WORKER_RUNTIME_CONTEXT.reset(token)

        self.assertTrue(session.responses[-1].response["ok"])
        self.assertTrue(ctx.task_finished.is_set())
        self.assertIsNotNone(ctx.unresolved_action)
        fake_store.worker_set_status.assert_called_once_with("t-18d-12", "w-1", "waiting_user")

    def test_reclaim_restores_unresolved_action_and_requires_fresh_verification(self) -> None:
        fake_store = mock.MagicMock(spec=BackendTaskStateStore)
        with mock.patch.dict(
            os.environ,
            {"AIFORGE_JWT": "test-mock-jwt-for-unit-test", "GEMINI_API_KEY": "test-mock-key"},
        ), mock.patch.object(voice, "TASK_STATE", fake_store):
            worker = importlib.import_module("autonomous_task_worker")
            unresolved = worker.find_unresolved_action(
                {
                    "task_id": "t-18d-13",
                    "actions": [
                        {
                            "step": 2,
                            "tool": "execute_desktop_action",
                            "action": "click",
                            "target": "Confirm",
                            "execution_state": "started",
                            "idempotency_key": "k-18d-13",
                        }
                    ],
                }
            )
        reclaimed_ctx = voice.WorkerRuntimeContext(
            task_id="t-18d-13",
            worker_id="w-2",
            goal="Confirm",
            current_step=2,
            unresolved_action=unresolved,
        )
        self.assertIsNotNone(reclaimed_ctx.unresolved_action)
        self.assertIsNone(reclaimed_ctx.verification_evidence)

    def test_non_worker_mode_unaffected_by_reconciliation_guard(self) -> None:
        fake_store = mock.MagicMock(spec=BackendTaskStateStore)
        session = _FakeSession(session_type="voice", is_worker_session=False)
        with mock.patch.dict(os.environ, {"AIFORGE_WORKER_MODE": "0"}), \
             mock.patch.object(voice, "TASK_STATE", fake_store):
            self.assertFalse(voice.is_active_session_worker_mode(session))
            asyncio.run(
                voice.handle_live_tool_calls(
                    session,
                    _make_tool_message("inspect_playwright_page", {}),
                )
            )
            reconcile_none = asyncio.run(
                voice.reconcile_unresolved_worker_action(None, "succeeded")
            )

        if session.responses:
            self.assertNotEqual(
                session.responses[-1].response.get("status"),
                "unresolved_action_pending",
            )
        self.assertEqual(reconcile_none, {"ok": True, "status": "no_unresolved_action"})
        fake_store.worker_record_action.assert_not_called()
        fake_store.worker_finish_task.assert_not_called()

    def test_mismatched_idempotency_key_observation_cannot_reconcile(self) -> None:
        fake_store = mock.MagicMock(spec=BackendTaskStateStore)
        fake_store.worker_record_action.return_value = {"ok": True, "status": "action_recorded", "step": 1}
        ctx = voice.WorkerRuntimeContext(
            task_id="t-18d-key",
            worker_id="w-1",
            goal="Inspect",
            current_step=1,
            unresolved_action={
                "idempotency_key": "k-expected",
                "tool": "perform_playwright_action",
                "action": "click",
                "target": "#submit",
                "execution_state": "outcome_unknown",
            },
        )
        token = voice.WORKER_RUNTIME_CONTEXT.set(ctx)
        session = _FakeSession()
        try:
            with mock.patch.dict(os.environ, {"AIFORGE_WORKER_MODE": "1"}), \
                 mock.patch.object(voice, "TASK_STATE", fake_store), \
                 mock.patch.object(voice, "ensure_worker_lease", new=mock.AsyncMock(return_value={"ok": True})), \
                 mock.patch.object(
                     voice,
                     "inspect_playwright_page",
                     new=mock.AsyncMock(
                         return_value={
                             "ok": True,
                             "status": "verified_succeeded",
                             "target": "#submit",
                             "observed_idempotency_key": "k-stale-other",
                         }
                     ),
                 ):
                asyncio.run(
                    voice.handle_live_tool_calls(
                        session,
                        _make_tool_message("inspect_playwright_page", {"target": "#submit"}),
                    )
                )
                asyncio.run(
                    voice.handle_live_tool_calls(
                        session,
                        _make_tool_message(
                            "worker_save_checkpoint",
                            {
                                "reconciled_action_state": "succeeded",
                                "checkpoint": {
                                    "version": 1,
                                    "current_step": 1,
                                    "last_action": "inspect",
                                    "verification": "verified",
                                    "notes": "Key mismatch",
                                },
                            },
                        ),
                    )
                )
        finally:
            voice.WORKER_RUNTIME_CONTEXT.reset(token)

        resp = session.responses[-1].response
        self.assertFalse(resp["ok"])
        self.assertEqual(resp["status"], "reconciliation_outcome_unverifiable")
        self.assertIsNotNone(ctx.unresolved_action)

    def test_backend_connection_failure_retains_unresolved_action(self) -> None:
        fake_store = mock.MagicMock(spec=BackendTaskStateStore)
        fake_store.worker_record_action.side_effect = [
            {"ok": True, "status": "action_recorded", "step": 1},
            ConnectionError("Backend unreachable"),
        ]
        ctx = voice.WorkerRuntimeContext(
            task_id="t-18d-conn",
            worker_id="w-1",
            goal="Send",
            current_step=1,
            unresolved_action={
                "idempotency_key": "k-18d-conn",
                "tool": "send_communication_message",
                "action": "send",
                "target": "Alice",
                "execution_state": "outcome_unknown",
            },
        )
        token = voice.WORKER_RUNTIME_CONTEXT.set(ctx)
        session = _FakeSession()
        try:
            with mock.patch.dict(os.environ, {"AIFORGE_WORKER_MODE": "1"}), \
                 mock.patch.object(voice, "TASK_STATE", fake_store), \
                 mock.patch.object(voice, "ensure_worker_lease", new=mock.AsyncMock(return_value={"ok": True})), \
                 mock.patch.object(voice, "acquire_worker_desktop_lease", new=mock.AsyncMock(return_value=None)), \
                 mock.patch.object(
                     voice,
                     "evaluate_worker_presence_policy",
                     return_value={"allowed": True, "presence": {"state": "USER_ACTIVE"}},
                 ), \
                 mock.patch.object(
                     voice,
                     "read_visible_communication",
                     new=mock.AsyncMock(return_value={"ok": True, "status": "confirmed", "target": "Alice"}),
                 ):
                asyncio.run(
                    voice.handle_live_tool_calls(
                        session,
                        _make_tool_message("read_visible_communication", {"target": "Alice"}),
                    )
                )
                asyncio.run(
                    voice.handle_live_tool_calls(
                        session,
                        _make_tool_message(
                            "worker_save_checkpoint",
                            {
                                "checkpoint": {
                                    "version": 1,
                                    "current_step": 1,
                                    "last_action": "reconcile",
                                    "verification": "confirmed",
                                    "notes": "Connection drops during reconcile",
                                }
                            },
                        ),
                    )
                )
                reconcile_resp = session.responses[-1].response
                self.assertFalse(reconcile_resp["ok"])
                self.assertEqual(reconcile_resp["status"], "reconcile_failed")
                self.assertIsNotNone(ctx.unresolved_action)
                asyncio.run(
                    voice.handle_live_tool_calls(
                        session,
                        _make_tool_message("worker_complete_task", {"verification_note": "Done"}),
                    )
                )
        finally:
            voice.WORKER_RUNTIME_CONTEXT.reset(token)

        self.assertEqual(session.responses[-1].response["status"], "unresolved_action_pending")
        fake_store.worker_finish_task.assert_not_called()

    def test_uncertain_transport_failures_mark_outcome_unknown_and_block_retry(self) -> None:
        for transport_status in ("bridge_disconnected", "connection_reset", "request_failed"):
            with self.subTest(transport_status=transport_status):
                fake_store = mock.MagicMock(spec=BackendTaskStateStore)
                fake_store.worker_record_action.return_value = {"ok": True, "status": "action_recorded", "step": 1}
                ctx = voice.WorkerRuntimeContext(task_id="t-18e-tr", worker_id="w-1", goal="Click", current_step=1)
                token = voice.WORKER_RUNTIME_CONTEXT.set(ctx)
                session = _FakeSession()
                retry_mock = mock.AsyncMock(return_value={"ok": True, "status": "clicked"})
                try:
                    with mock.patch.dict(os.environ, {"AIFORGE_WORKER_MODE": "1"}), \
                         mock.patch.object(voice, "TASK_STATE", fake_store), \
                         mock.patch.object(voice, "ensure_worker_lease", new=mock.AsyncMock(return_value={"ok": True})), \
                         mock.patch.object(
                             voice,
                             "perform_playwright_action",
                             new=mock.AsyncMock(return_value={"ok": False, "status": transport_status}),
                         ):
                        asyncio.run(
                            voice.handle_live_tool_calls(
                                session,
                                _make_tool_message("perform_playwright_action", {"action": "click", "target": "#send"}, "call-1"),
                            )
                        )

                    first_key = fake_store.worker_record_action.call_args_list[0].kwargs["idempotency_key"]
                    final_kwargs = fake_store.worker_record_action.call_args_list[1].kwargs
                    self.assertEqual(final_kwargs["execution_state"], "outcome_unknown")
                    self.assertEqual(final_kwargs["idempotency_key"], first_key)
                    self.assertIsNotNone(ctx.unresolved_action)
                    self.assertEqual(ctx.unresolved_action["idempotency_key"], first_key)

                    with mock.patch.dict(os.environ, {"AIFORGE_WORKER_MODE": "1"}), \
                         mock.patch.object(voice, "TASK_STATE", fake_store), \
                         mock.patch.object(voice, "ensure_worker_lease", new=mock.AsyncMock(return_value={"ok": True})), \
                         mock.patch.object(voice, "perform_playwright_action", new=retry_mock):
                        asyncio.run(
                            voice.handle_live_tool_calls(
                                session,
                                _make_tool_message("perform_playwright_action", {"action": "click", "target": "#send"}, "call-2"),
                            )
                        )
                finally:
                    voice.WORKER_RUNTIME_CONTEXT.reset(token)

                retry_mock.assert_not_awaited()
                self.assertEqual(session.responses[-1].response["status"], "unresolved_action_pending")

    def test_confirmed_pre_dispatch_rejection_records_failed_without_unresolved_lock(self) -> None:
        for pre_result in (
            {"ok": False, "status": "request_failed", "pre_dispatch": True},
            {"ok": False, "status": "bridge_disconnected", "dispatched": False},
        ):
            with self.subTest(pre_result=pre_result):
                fake_store = mock.MagicMock(spec=BackendTaskStateStore)
                fake_store.worker_record_action.return_value = {"ok": True, "status": "action_recorded", "step": 1}
                ctx = voice.WorkerRuntimeContext(task_id="t-18e-pre", worker_id="w-1", goal="Click", current_step=1)
                token = voice.WORKER_RUNTIME_CONTEXT.set(ctx)
                session = _FakeSession()
                try:
                    with mock.patch.dict(os.environ, {"AIFORGE_WORKER_MODE": "1"}), \
                         mock.patch.object(voice, "TASK_STATE", fake_store), \
                         mock.patch.object(voice, "ensure_worker_lease", new=mock.AsyncMock(return_value={"ok": True})), \
                         mock.patch.object(
                             voice,
                             "perform_playwright_action",
                             new=mock.AsyncMock(return_value=pre_result),
                         ):
                        asyncio.run(
                            voice.handle_live_tool_calls(
                                session,
                                _make_tool_message("perform_playwright_action", {"action": "click", "target": "#send"}),
                            )
                        )
                finally:
                    voice.WORKER_RUNTIME_CONTEXT.reset(token)

                final_kwargs = fake_store.worker_record_action.call_args_list[1].kwargs
                self.assertEqual(final_kwargs["execution_state"], "failed")
                self.assertIsNone(ctx.unresolved_action)

    def test_lease_uncertain_blocks_mutating_allows_readonly_and_resumes_after_recovery(self) -> None:
        fake_store = mock.MagicMock(spec=BackendTaskStateStore)
        fake_store.worker_record_action.return_value = {"ok": True, "status": "action_recorded", "step": 1}
        ctx = voice.WorkerRuntimeContext(task_id="t-18h-unc", worker_id="w-1", goal="Click", current_step=1)
        ctx.lease_uncertain.set()
        token = voice.WORKER_RUNTIME_CONTEXT.set(ctx)
        session = _FakeSession()
        mut_mock = mock.AsyncMock(return_value={"ok": True, "status": "clicked"})
        ro_mock = mock.AsyncMock(return_value={"ok": True, "status": "inspected"})
        try:
            with mock.patch.dict(os.environ, {"AIFORGE_WORKER_MODE": "1"}), \
                 mock.patch.object(voice, "TASK_STATE", fake_store), \
                 mock.patch.object(voice, "ensure_worker_lease", new=mock.AsyncMock(return_value={"ok": True})), \
                 mock.patch.object(voice, "perform_playwright_action", new=mut_mock), \
                 mock.patch.object(voice, "inspect_playwright_page", new=ro_mock):
                # 1. Mutating action blocked while lease_uncertain is set
                asyncio.run(
                    voice.handle_live_tool_calls(
                        session,
                        _make_tool_message("perform_playwright_action", {"action": "click", "target": "#send"}, "call-1"),
                    )
                )
                self.assertFalse(session.responses[-1].response["ok"])
                self.assertEqual(session.responses[-1].response["status"], "worker_lease_uncertain")
                mut_mock.assert_not_awaited()
                fake_store.worker_record_action.assert_not_called()

                # 2. Read-only inspection remains available while lease_uncertain is set
                asyncio.run(
                    voice.handle_live_tool_calls(
                        session,
                        _make_tool_message("inspect_playwright_page", {"target": "#send"}, "call-2"),
                    )
                )
                self.assertTrue(session.responses[-1].response["ok"])
                ro_mock.assert_awaited_once()

                # 3. Confirmed heartbeat recovery clears lease_uncertain and restores mutating dispatch
                ctx.lease_uncertain.clear()
                asyncio.run(
                    voice.handle_live_tool_calls(
                        session,
                        _make_tool_message("perform_playwright_action", {"action": "click", "target": "#send"}, "call-3"),
                    )
                )
                self.assertTrue(session.responses[-1].response["ok"])
                mut_mock.assert_awaited_once()
        finally:
            voice.WORKER_RUNTIME_CONTEXT.reset(token)

    def test_run_terminal_verification_records_completed_action_without_unresolved_lock(self) -> None:
        fake_store = mock.MagicMock(spec=BackendTaskStateStore)
        fake_store.worker_record_action.return_value = {"ok": True, "status": "action_recorded", "step": 1}

        ctx = voice.WorkerRuntimeContext(task_id="t-term-1", worker_id="w-term-1", goal="Verify command", current_step=1)
        token = voice.WORKER_RUNTIME_CONTEXT.set(ctx)
        session = _FakeSession()
        try:
            with mock.patch.dict(os.environ, {"AIFORGE_WORKER_MODE": "1"}), \
                 mock.patch.object(voice, "TASK_STATE", fake_store), \
                 mock.patch.object(voice, "ensure_worker_lease", new=mock.AsyncMock(return_value={"ok": True})), \
                 mock.patch(
                     "autonomous_engineering_delegation.run_terminal_command",
                     return_value={"ok": True, "status": "command_succeeded", "exit_code": 0},
                 ):
                asyncio.run(
                    voice.handle_live_tool_calls(
                        session,
                        _make_tool_message("run_terminal_verification", {"command": "echo ok"}),
                    )
                )
        finally:
            voice.WORKER_RUNTIME_CONTEXT.reset(token)

        self.assertTrue(session.responses[-1].response["ok"])
        self.assertIsNone(ctx.unresolved_action)
        fake_store.worker_record_action.assert_called_once()
        call_args = fake_store.worker_record_action.call_args
        self.assertEqual(call_args.args[2], "run_terminal_verification")
        self.assertEqual(call_args.kwargs["execution_state"], "succeeded")
        self.assertEqual(call_args.kwargs["target"], "echo ok")

    def test_run_terminal_verification_timeout_and_exception_persist_failed_audit_without_lock(self) -> None:
        fake_store = mock.MagicMock(spec=BackendTaskStateStore)
        fake_store.worker_record_action.return_value = {"ok": True, "status": "action_recorded", "step": 1}

        ctx = voice.WorkerRuntimeContext(task_id="t-term-2", worker_id="w-term-2", goal="Verify timeout", current_step=1)
        token = voice.WORKER_RUNTIME_CONTEXT.set(ctx)
        session = _FakeSession()
        try:
            with mock.patch.dict(os.environ, {"AIFORGE_WORKER_MODE": "1"}), \
                 mock.patch.object(voice, "TASK_STATE", fake_store), \
                 mock.patch.object(voice, "ensure_worker_lease", new=mock.AsyncMock(return_value={"ok": True})), \
                 mock.patch(
                     "autonomous_engineering_delegation.run_terminal_command",
                     return_value={"ok": False, "status": "command_timeout", "exit_code": -1, "message": "Command timed out after 5s."},
                 ):
                asyncio.run(
                    voice.handle_live_tool_calls(
                        session,
                        _make_tool_message("run_terminal_verification", {"command": "python hang.py", "timeout_seconds": 5}, "call-to"),
                    )
                )

            self.assertFalse(session.responses[-1].response["ok"])
            self.assertEqual(session.responses[-1].response["status"], "command_timeout")
            self.assertIsNone(ctx.unresolved_action)
            self.assertEqual(fake_store.worker_record_action.call_args.kwargs["execution_state"], "failed")
            self.assertEqual(fake_store.worker_record_action.call_args.args[4]["status"], "command_timeout")

            fake_store.worker_record_action.reset_mock()
            with mock.patch.dict(os.environ, {"AIFORGE_WORKER_MODE": "1"}), \
                 mock.patch.object(voice, "TASK_STATE", fake_store), \
                 mock.patch.object(voice, "ensure_worker_lease", new=mock.AsyncMock(return_value={"ok": True})), \
                 mock.patch(
                     "autonomous_engineering_delegation.run_terminal_command",
                     side_effect=RuntimeError("subprocess boom"),
                 ):
                asyncio.run(
                    voice.handle_live_tool_calls(
                        session,
                        _make_tool_message("run_terminal_verification", {"command": "python boom.py"}, "call-err"),
                    )
                )

            self.assertFalse(session.responses[-1].response["ok"])
            self.assertEqual(session.responses[-1].response["status"], "command_error")
            self.assertIsNone(ctx.unresolved_action)
            self.assertEqual(fake_store.worker_record_action.call_args.kwargs["execution_state"], "failed")
            self.assertEqual(fake_store.worker_record_action.call_args.args[4]["status"], "command_error")
        finally:
            voice.WORKER_RUNTIME_CONTEXT.reset(token)


if __name__ == "__main__":
    unittest.main()
