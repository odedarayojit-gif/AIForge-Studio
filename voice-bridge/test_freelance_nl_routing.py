import importlib
import json
import os
import sys
import unittest
from pathlib import Path
from typing import Any
from unittest import mock

VOICE_BRIDGE_DIR = Path(__file__).resolve().parent
if str(VOICE_BRIDGE_DIR) not in sys.path:
    sys.path.insert(0, str(VOICE_BRIDGE_DIR))

import voice_bridge_v2


class TestFreelanceNaturalLanguageRouting(unittest.TestCase):
    def test_voice_freelance_intent_positive_and_negative(self) -> None:
        self.assertTrue(
            voice_bridge_v2.is_freelance_task_intent(
                "Find freelance Python automation gigs on Upwork and shortlist 5"
            )
        )
        self.assertTrue(
            voice_bridge_v2.is_freelance_task_intent(
                "Prepare a client proposal for the Spring Boot freelance project"
            )
        )
        self.assertFalse(voice_bridge_v2.is_freelance_task_intent("Open Notepad and type hello"))
        self.assertFalse(voice_bridge_v2.is_freelance_task_intent("What is Upwork?"))
        self.assertFalse(voice_bridge_v2.is_freelance_task_intent("Explain Java streams"))

    def test_voice_instructions_require_automatic_task_start_for_freelance(self) -> None:
        self.assertIn("FREELANCE WORK", voice_bridge_v2.SYSTEM_INSTRUCTIONS)
        self.assertIn("operation=start", voice_bridge_v2.SYSTEM_INSTRUCTIONS)
        self.assertIn("Never fabricate skills", voice_bridge_v2.SYSTEM_INSTRUCTIONS)

    def test_worker_prompt_preserves_freelance_checkpoint_and_safety_rules(self) -> None:
        from backend_task_state import BackendTaskStateStore

        fake_backend_store = mock.MagicMock(spec=BackendTaskStateStore)
        with mock.patch.dict(os.environ, {"AIFORGE_JWT": "test-mock-jwt-for-unit-test"}), \
             mock.patch.object(voice_bridge_v2, "TASK_STATE", fake_backend_store):
            autonomous_task_worker = importlib.import_module("autonomous_task_worker")
            task = {
                "task_id": "t-fl-1",
                "goal": "Find freelance React projects and draft a proposal",
                "current_step": 1,
                "checkpoint_json": json.dumps(
                    {
                        "notes": "Shortlisted 2 gigs",
                        "freelance_workflow": {
                            "shortlist": [{"title": "React Dashboard", "source": "Upwork"}],
                            "client_requirements": "React + REST API",
                        },
                    }
                ),
            }
            prompt = autonomous_task_worker.build_task_prompt(task, "t-fl-1", task["goal"])
            self.assertIn("freelance_workflow", prompt)
            self.assertIn("React Dashboard", prompt)
            self.assertIn("Never fabricate skills", prompt)

            non_freelance_prompt = autonomous_task_worker.build_task_prompt(
                {"task_id": "t-code-1", "goal": "Run unit tests in voice-bridge", "current_step": 0},
                "t-code-1",
                "Run unit tests in voice-bridge",
            )
            self.assertNotIn("Freelance workflow safety & output requirements", non_freelance_prompt)

    def test_execute_claimed_task_reaches_session_and_releases_on_pre_session_error(self) -> None:
        import asyncio
        from backend_task_state import BackendTaskStateStore

        fake_backend_store = mock.MagicMock(spec=BackendTaskStateStore)
        fake_backend_store.get_task.return_value = {"ok": True, "task": {"task_id": "t-exec-1", "status": "completed"}}
        fake_backend_store.worker_release.return_value = {"ok": True, "status": "queued"}

        with mock.patch.dict(os.environ, {"AIFORGE_JWT": "test-mock-jwt-for-unit-test"}), \
             mock.patch.object(voice_bridge_v2, "TASK_STATE", fake_backend_store):
            autonomous_task_worker = importlib.import_module("autonomous_task_worker")
            session_calls: list[str] = []

            async def _fake_connect_worker_session(client, task, task_id, goal):
                session_calls.append(task_id)
                ctx = voice_bridge_v2.WORKER_RUNTIME_CONTEXT.get()
                if ctx is not None:
                    ctx.task_finished.set()

            with mock.patch.object(autonomous_task_worker, "connect_worker_session", side_effect=_fake_connect_worker_session), \
                 mock.patch.object(autonomous_task_worker, "heartbeat_loop", return_value=None), \
                 mock.patch.object(voice_bridge_v2, "release_worker_desktop_lease", new=mock.AsyncMock(return_value=None)), \
                 mock.patch.object(autonomous_task_worker.browser_runtime, "close_task_browser", new=mock.AsyncMock(return_value=None)):
                asyncio.run(
                    autonomous_task_worker.execute_claimed_task(
                        object(),
                        "w-test-1",
                        {"task_id": "t-exec-1", "goal": "Find freelance React gigs", "current_step": 0},
                    )
                )
            self.assertEqual(session_calls, ["t-exec-1"])

            # Pre-session exception must release the worker lease cleanly without breaking stdlib time for asyncio
            class _BoomTime:
                @staticmethod
                def monotonic() -> float:
                    raise RuntimeError("pre_session_boom")

            fake_backend_store.worker_release.reset_mock()
            with mock.patch.object(autonomous_task_worker, "time", _BoomTime), \
                 mock.patch.object(autonomous_task_worker, "heartbeat_loop", return_value=None), \
                 mock.patch.object(voice_bridge_v2, "release_worker_desktop_lease", new=mock.AsyncMock(return_value=None)), \
                 mock.patch.object(autonomous_task_worker.browser_runtime, "close_task_browser", new=mock.AsyncMock(return_value=None)):
                with self.assertRaises(RuntimeError):
                    asyncio.run(
                        autonomous_task_worker.execute_claimed_task(
                            object(),
                            "w-test-2",
                            {"task_id": "t-exec-2", "goal": "Find freelance React gigs", "current_step": 0},
                        )
                    )
            fake_backend_store.worker_release.assert_called_once_with("t-exec-2", "w-test-2")

    def test_freelance_worker_blocks_playwright_and_routes_to_chrome_bridge(self) -> None:
        import asyncio
        from types import SimpleNamespace
        from backend_task_state import BackendTaskStateStore

        fake_backend_store = mock.MagicMock()
        fake_backend_store.worker_record_action.return_value = {"ok": True}
        fake_backend_store.worker_heartbeat.return_value = {"ok": True}
        fake_backend_store.worker_set_status.return_value = {"ok": True, "status": "waiting_user"}
        fake_backend_store.get_task.return_value = {
            "ok": True,
            "task": {
                "task_id": "t-fl-browser-1",
                "status": "running",
                "worker_id": "w-fl-1",
                "checkpoint_json": "{}",
            },
        }
        fake_backend_store.inspect_task_state.return_value = {
            "ok": True,
            "active_task": None,
            "active_tasks": [],
        }
        fake_backend_store.get_active_task.return_value = None

        class _FakeSession:
            def __init__(self, *, is_worker: bool) -> None:
                self.is_worker_session = is_worker
                self.session_type = "worker" if is_worker else "standard"
                self.sent_responses: list[Any] = []

            async def send_tool_response(self, *, function_responses: list[Any]) -> None:
                self.sent_responses.extend(function_responses)

        def _make_msg(call_id: str, name: str, args: dict[str, Any]) -> Any:
            call = SimpleNamespace(id=call_id, name=name, args=args)
            return SimpleNamespace(tool_call=SimpleNamespace(function_calls=[call]))

        fl_ctx = voice_bridge_v2.WorkerRuntimeContext(
            task_id="t-fl-browser-1",
            worker_id="w-fl-1",
            goal="Find freelance React projects on Upwork and shortlist 5",
        )

        # 1-4) Freelance worker cannot execute Playwright tools; zero Playwright calls made
        open_pw = mock.AsyncMock(return_value={"ok": True, "status": "opened"})
        insp_pw = mock.AsyncMock(return_value={"ok": True, "status": "inspected"})
        perf_pw = mock.AsyncMock(return_value={"ok": True, "status": "acted"})

        with mock.patch.dict(os.environ, {"AIFORGE_WORKER_MODE": "1"}), \
             mock.patch.object(voice_bridge_v2, "TASK_STATE", fake_backend_store), \
             mock.patch.object(voice_bridge_v2, "open_playwright_website", open_pw), \
             mock.patch.object(voice_bridge_v2, "inspect_playwright_page", insp_pw), \
             mock.patch.object(voice_bridge_v2, "perform_playwright_action", perf_pw):
            tok = voice_bridge_v2.WORKER_RUNTIME_CONTEXT.set(fl_ctx)
            try:
                sess = _FakeSession(is_worker=True)
                asyncio.run(voice_bridge_v2.handle_live_tool_calls(sess, _make_msg("c1", "open_playwright_website", {"target": "https://www.upwork.com"})))
                asyncio.run(voice_bridge_v2.handle_live_tool_calls(sess, _make_msg("c2", "inspect_playwright_page", {})))
                asyncio.run(voice_bridge_v2.handle_live_tool_calls(sess, _make_msg("c3", "perform_playwright_action", {"action": "click", "target": "Jobs"})))
            finally:
                voice_bridge_v2.WORKER_RUNTIME_CONTEXT.reset(tok)

        self.assertEqual(len(sess.sent_responses), 3)
        for resp in sess.sent_responses:
            self.assertIs(resp.response.get("ok"), False)
            self.assertEqual(resp.response.get("status"), "playwright_disallowed_for_freelance_task")
            self.assertIn("control_connected_browser", resp.response.get("message", ""))
        open_pw.assert_not_awaited()
        insp_pw.assert_not_awaited()
        perf_pw.assert_not_awaited()

        # 5-6) Freelance worker uses control_connected_browser(chrome) with tabId + worker lease check
        bridge_calls: list[tuple[Any, ...]] = []

        def _fake_bridge(browser, operation, args, timeout_seconds=30):
            bridge_calls.append((browser, operation, dict(args), timeout_seconds))
            if operation == "OPEN_TAB":
                return {"ok": True, "status": "opened", "tabId": 777}
            return {"ok": True, "status": "read", "tabId": args.get("tabId"), "content": "React Gig"}

        lease_calls: list[str] = []

        async def _fake_run_desktop(fn, *f_args, **f_kwargs):
            ctx = voice_bridge_v2.current_worker_context()
            lease_calls.append(ctx.task_id if ctx else "")
            return fn(*f_args, **f_kwargs)

        with mock.patch.dict(os.environ, {"AIFORGE_WORKER_MODE": "1"}), \
             mock.patch.object(voice_bridge_v2, "TASK_STATE", fake_backend_store), \
             mock.patch.object(voice_bridge_v2, "control_connected_browser", side_effect=_fake_bridge), \
             mock.patch.object(voice_bridge_v2, "run_worker_desktop_action", side_effect=_fake_run_desktop):
            tok = voice_bridge_v2.WORKER_RUNTIME_CONTEXT.set(fl_ctx)
            try:
                sess_br = _FakeSession(is_worker=True)
                asyncio.run(voice_bridge_v2.handle_live_tool_calls(
                    sess_br,
                    _make_msg("c4", "control_connected_browser", {"browser": "chrome", "operation": "OPEN_TAB", "args": {"url": "https://www.upwork.com", "active": False}}),
                ))
                asyncio.run(voice_bridge_v2.handle_live_tool_calls(
                    sess_br,
                    _make_msg("c5", "control_connected_browser", {"browser": "chrome", "operation": "READ_PAGE_CONTENT", "args": {"tabId": 777}}),
                ))
            finally:
                voice_bridge_v2.WORKER_RUNTIME_CONTEXT.reset(tok)

        self.assertEqual(lease_calls, ["t-fl-browser-1", "t-fl-browser-1"])
        self.assertEqual(bridge_calls[0][1], "OPEN_TAB")
        self.assertEqual(bridge_calls[1][1], "READ_PAGE_CONTENT")
        self.assertEqual(bridge_calls[1][2]["tabId"], 777)

        # 7) Bridge unavailable / CAPTCHA leads to worker_wait_for_user without Playwright fallback
        fake_backend_store.worker_set_status.reset_mock()
        with mock.patch.dict(os.environ, {"AIFORGE_WORKER_MODE": "1"}), \
             mock.patch.object(voice_bridge_v2, "TASK_STATE", fake_backend_store), \
             mock.patch.object(voice_bridge_v2, "control_connected_browser", return_value={"ok": False, "status": "companion_unavailable"}), \
             mock.patch.object(voice_bridge_v2, "run_worker_desktop_action", side_effect=_fake_run_desktop), \
             mock.patch.object(voice_bridge_v2, "open_playwright_website", open_pw):
            tok = voice_bridge_v2.WORKER_RUNTIME_CONTEXT.set(fl_ctx)
            try:
                sess_wait = _FakeSession(is_worker=True)
                asyncio.run(voice_bridge_v2.handle_live_tool_calls(
                    sess_wait,
                    _make_msg("c6", "control_connected_browser", {"browser": "chrome", "operation": "LIST_TABS", "args": {}}),
                ))
                self.assertIs(sess_wait.sent_responses[0].response.get("ok"), False)
                asyncio.run(voice_bridge_v2.handle_live_tool_calls(
                    sess_wait,
                    _make_msg("c7", "worker_wait_for_user", {"reason": "Chrome extension bridge unavailable; please connect Chrome or complete login/CAPTCHA."}),
                ))
            finally:
                voice_bridge_v2.WORKER_RUNTIME_CONTEXT.reset(tok)
        open_pw.assert_not_awaited()
        fake_backend_store.worker_set_status.assert_called_once()

        # 8) Unrelated worker task retains Playwright behavior
        code_ctx = voice_bridge_v2.WorkerRuntimeContext(
            task_id="t-code-browser-1",
            worker_id="w-code-1",
            goal="Open https://docs.python.org and inspect asyncio docs",
        )
        with mock.patch.dict(os.environ, {"AIFORGE_WORKER_MODE": "1"}), \
             mock.patch.object(voice_bridge_v2, "TASK_STATE", fake_backend_store), \
             mock.patch.object(voice_bridge_v2, "open_playwright_website", open_pw):
            tok = voice_bridge_v2.WORKER_RUNTIME_CONTEXT.set(code_ctx)
            try:
                sess_code = _FakeSession(is_worker=True)
                asyncio.run(voice_bridge_v2.handle_live_tool_calls(
                    sess_code,
                    _make_msg("c8", "open_playwright_website", {"target": "https://docs.python.org"}),
                ))
            finally:
                voice_bridge_v2.WORKER_RUNTIME_CONTEXT.reset(tok)
        self.assertIs(sess_code.sent_responses[0].response.get("ok"), True)
        open_pw.assert_awaited_once_with("https://docs.python.org", task_id="t-code-browser-1")

        # 9) Normal non-worker session retains Playwright behavior even for freelance URL
        open_pw.reset_mock()
        with mock.patch.dict(os.environ, {"AIFORGE_WORKER_MODE": "0"}), \
             mock.patch.object(voice_bridge_v2, "TASK_STATE", fake_backend_store), \
             mock.patch.object(voice_bridge_v2, "open_playwright_website", open_pw):
            sess_std = _FakeSession(is_worker=False)
            asyncio.run(voice_bridge_v2.handle_live_tool_calls(
                sess_std,
                _make_msg("c9", "open_playwright_website", {"target": "https://example.com"}),
            ))
        self.assertIs(sess_std.sent_responses[0].response.get("ok"), True, sess_std.sent_responses[0].response)
        open_pw.assert_awaited_once_with("https://example.com", task_id="")


if __name__ == "__main__":
    unittest.main()
