import asyncio
import unittest
from unittest.mock import MagicMock, patch

from browser_bridge_manager import BrowserBridgeManager
import voice_bridge_v2 as voice


class _MockCall:
    def __init__(self, name, call_id, args):
        self.name = name
        self.id = call_id
        self.args = args


class _MockToolCall:
    def __init__(self, calls):
        self.function_calls = calls
        self.tool_call = self


class _MockSession:
    def __init__(self):
        self.sent_responses = []

    async def send_tool_response(self, function_responses):
        self.sent_responses.extend(function_responses)


class CaptchaResumeLifecycleTests(unittest.TestCase):
    def test_worker_wait_for_user_normalizes_captcha_and_preserves_tab_and_url(self):
        mock_store = MagicMock()
        mock_store.worker_save_checkpoint.return_value = {"ok": True, "status": "checkpoint_saved"}
        mock_store.worker_set_status.return_value = {"ok": True, "status": "waiting_user"}

        ctx = voice.WorkerRuntimeContext(
            task_id="t-cap-1",
            worker_id="w-1",
            goal="Research Google Search",
            current_step=2,
            active_tab_id=789,
            current_url="https://www.google.com/sorry/index",
        )
        token = voice.WORKER_RUNTIME_CONTEXT.set(ctx)
        session = _MockSession()
        try:
            with patch.dict("os.environ", {"AIFORGE_WORKER_MODE": "1"}), \
                 patch.object(voice, "TASK_STATE", mock_store), \
                 patch.object(voice, "is_active_session_worker_mode", return_value=True), \
                 patch.object(voice, "ensure_worker_lease", return_value={"ok": True}):
                asyncio.run(
                    voice.handle_live_tool_calls(
                        session,
                        _MockToolCall([
                            _MockCall(
                                "worker_wait_for_user",
                                "call-wait-1",
                                {"reason": "CAPTCHA detected on Google Search"},
                            )
                        ]),
                    )
                )
        finally:
            voice.WORKER_RUNTIME_CONTEXT.reset(token)

        saved_ckpt = mock_store.worker_save_checkpoint.call_args.args[2]
        self.assertEqual(saved_ckpt["last_action"], "captcha_handoff")
        self.assertEqual(saved_ckpt["verification"], "pending_user_verification")
        self.assertTrue(saved_ckpt["notes"].startswith("CAPTCHA_HANDOFF:"))
        self.assertEqual(saved_ckpt["browser_tab_id"], 789)
        self.assertEqual(saved_ckpt["current_url"], "https://www.google.com/sorry/index")

    def test_connected_browser_recheck_blocks_mutations_until_captcha_cleared(self):
        mock_store = MagicMock()
        mock_store.worker_record_action.return_value = {"ok": True, "status": "action_recorded", "step": 2}

        ctx = voice.WorkerRuntimeContext(
            task_id="t-cap-2",
            worker_id="w-1",
            goal="Continue Google Search",
            current_step=2,
            captcha_recheck_required=True,
            active_tab_id=789,
            current_url="https://www.google.com/sorry/index",
        )
        token = voice.WORKER_RUNTIME_CONTEXT.set(ctx)
        session = _MockSession()

        def fake_browser(browser, operation, args=None, timeout_seconds=30, **_kw):
            if operation == "READ_PAGE_CONTENT":
                if fake_browser.attempt == 0:
                    fake_browser.attempt += 1
                    return {"ok": True, "status": "page_content_read", "captchaDetected": True, "url": "https://www.google.com/sorry/index"}
                return {"ok": True, "status": "page_content_read", "captchaDetected": False, "url": "https://www.google.com/search?q=spring"}
            return {"ok": True, "status": "clicked"}

        fake_browser.attempt = 0

        voice.WORKER_DESKTOP_ACTION_LOCK = asyncio.Lock()

        async def _run():
            # 1. Mutation blocked before recheck
            await voice.handle_live_tool_calls(
                session,
                _MockToolCall([
                    _MockCall("control_connected_browser", "c-1", {"browser": "chrome", "operation": "CLICK", "args": {"tabId": 789, "text": "Next"}})
                ]),
            )
            self.assertEqual(session.sent_responses[0].response["status"], "captcha_recheck_required")

            # 2. First READ_PAGE_CONTENT still sees captchaDetected=True -> gate stays locked
            await voice.handle_live_tool_calls(
                session,
                _MockToolCall([
                    _MockCall("control_connected_browser", "c-2", {"browser": "chrome", "operation": "READ_PAGE_CONTENT", "args": {"tabId": 789}})
                ]),
            )
            self.assertTrue(ctx.captcha_recheck_required)

            # 3. Second READ_PAGE_CONTENT sees captchaDetected=False -> gate clears
            await voice.handle_live_tool_calls(
                session,
                _MockToolCall([
                    _MockCall("control_connected_browser", "c-3", {"browser": "chrome", "operation": "READ_PAGE_CONTENT", "args": {"tabId": 789}})
                ]),
            )
            self.assertFalse(ctx.captcha_recheck_required)
            self.assertEqual(ctx.current_url, "https://www.google.com/search?q=spring")

            # 4. Subsequent CLICK on same tab succeeds
            await voice.handle_live_tool_calls(
                session,
                _MockToolCall([
                    _MockCall("control_connected_browser", "c-4", {"browser": "chrome", "operation": "CLICK", "args": {"tabId": 789, "text": "Next"}})
                ]),
            )
            self.assertTrue(session.sent_responses[3].response["ok"])

        try:
            with patch.dict("os.environ", {"AIFORGE_WORKER_MODE": "1"}), \
                 patch.object(voice, "TASK_STATE", mock_store), \
                 patch.object(voice, "is_active_session_worker_mode", return_value=True), \
                 patch.object(voice, "ensure_worker_lease", return_value={"ok": True}), \
                 patch.object(voice, "control_connected_browser", side_effect=fake_browser):
                asyncio.run(_run())
        finally:
            voice.WORKER_RUNTIME_CONTEXT.reset(token)

    def test_closed_tab_during_recheck_keeps_gate_locked(self):
        mock_store = MagicMock()
        ctx = voice.WorkerRuntimeContext(
            task_id="t-cap-3",
            worker_id="w-1",
            goal="Continue search",
            current_step=2,
            captcha_recheck_required=True,
            active_tab_id=999,
        )
        token = voice.WORKER_RUNTIME_CONTEXT.set(ctx)
        session = _MockSession()
        try:
            with patch.dict("os.environ", {"AIFORGE_WORKER_MODE": "1"}), \
                 patch.object(voice, "TASK_STATE", mock_store), \
                 patch.object(voice, "is_active_session_worker_mode", return_value=True), \
                 patch.object(voice, "ensure_worker_lease", return_value={"ok": True}), \
                 patch.object(voice, "control_connected_browser", return_value={"ok": False, "status": "tab_not_found"}):
                asyncio.run(
                    voice.handle_live_tool_calls(
                        session,
                        _MockToolCall([
                            _MockCall("control_connected_browser", "c-closed", {"browser": "chrome", "operation": "READ_PAGE_CONTENT", "args": {"tabId": 999}})
                        ]),
                    )
                )
        finally:
            voice.WORKER_RUNTIME_CONTEXT.reset(token)

        self.assertTrue(ctx.captcha_recheck_required)
        self.assertFalse(session.sent_responses[0].response["ok"])

    def test_reattach_tab_lease_allows_same_task_and_blocks_other_task(self):
        manager = BrowserBridgeManager(lease_ttl_seconds=5.0)
        res1 = manager.reattach_tab_lease("task-A", 123, "Chrome")
        self.assertTrue(res1["ok"])
        blocked = manager.reattach_tab_lease("task-B", 123, "Chrome")
        self.assertFalse(blocked["ok"])
        self.assertEqual(blocked["status"], "tab_locked_by_other_task")


if __name__ == "__main__":
    unittest.main()
