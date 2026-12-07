import asyncio
import unittest
from unittest.mock import MagicMock, patch

from backend_task_state import BackendTaskStateStore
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


class VoiceSharedAgentTaskTests(unittest.TestCase):
    def test_autonomous_intent_vs_conversation_and_direct_commands(self):
        self.assertTrue(
            voice.is_autonomous_task_intent(
                "Research official Spring Boot REST documentation and summarize it with source links."
            )
        )
        self.assertTrue(
            voice.is_autonomous_task_intent(
                "Find and compare the top five relevant options."
            )
        )
        self.assertFalse(voice.is_autonomous_task_intent("What is Spring Boot?"))
        self.assertFalse(voice.is_autonomous_task_intent("Explain REST APIs."))
        self.assertFalse(voice.is_autonomous_task_intent("Open YouTube"))

    def test_manage_task_state_start_creates_one_task_and_prevents_duplicates(self):
        mock_store = MagicMock()
        created = {
            "ok": True,
            "status": "queued",
            "task": {
                "task_id": "voice-task-101",
                "goal": "Research official Spring Boot REST documentation and summarize it with source links.",
                "status": "queued",
            },
        }
        mock_store.get_active_tasks.side_effect = [
            [],
            [created["task"]],
        ]
        mock_store.start_task.return_value = created

        session = _MockSession()
        goal = "Research official Spring Boot REST documentation and summarize it with source links."

        with patch.object(voice, "TASK_STATE", mock_store):
            asyncio.run(
                voice.handle_live_tool_calls(
                    session,
                    _MockToolCall([_MockCall("manage_task_state", "call-1", {"operation": "start", "goal": goal})]),
                )
            )
            asyncio.run(
                voice.handle_live_tool_calls(
                    session,
                    _MockToolCall([_MockCall("manage_task_state", "call-2", {"operation": "start", "goal": goal})]),
                )
            )

        self.assertEqual(mock_store.start_task.call_count, 1)
        first_resp = session.sent_responses[0].response
        second_resp = session.sent_responses[1].response
        self.assertTrue(first_resp["ok"])
        self.assertEqual(first_resp["task"]["task_id"], "voice-task-101")
        self.assertTrue(second_resp["duplicate_prevented"])
        self.assertEqual(second_resp["task_id"], "voice-task-101")

    def test_manage_task_state_start_reports_failure_truthfully_and_rejects_empty_goal(self):
        mock_store = MagicMock()
        mock_store.get_active_tasks.return_value = []
        mock_store.start_task.return_value = {"ok": False, "status": "backend_error", "message": "Backend unavailable"}

        session = _MockSession()
        with patch.object(voice, "TASK_STATE", mock_store):
            asyncio.run(
                voice.handle_live_tool_calls(
                    session,
                    _MockToolCall([_MockCall("manage_task_state", "call-empty", {"operation": "start", "goal": "   "})]),
                )
            )
            asyncio.run(
                voice.handle_live_tool_calls(
                    session,
                    _MockToolCall([_MockCall("manage_task_state", "call-fail", {"operation": "start", "goal": "Research topic"})]),
                )
            )

        empty_resp = session.sent_responses[0].response
        fail_resp = session.sent_responses[1].response
        self.assertFalse(empty_resp["ok"])
        self.assertEqual(empty_resp["status"], "invalid_goal")
        self.assertFalse(fail_resp["ok"])
        self.assertEqual(fail_resp["status"], "backend_error")
        self.assertEqual(mock_store.start_task.call_count, 1)

    def test_manage_task_state_start_rejects_unconfirmed_missing_task_id(self):
        mock_store = MagicMock()
        mock_store.get_active_tasks.return_value = []
        mock_store.start_task.return_value = {"ok": True, "status": "queued", "task": {}}

        session = _MockSession()
        with patch.object(voice, "TASK_STATE", mock_store):
            asyncio.run(
                voice.handle_live_tool_calls(
                    session,
                    _MockToolCall([_MockCall("manage_task_state", "call-no-id", {"operation": "start", "goal": "Research topic"})]),
                )
            )

        resp = session.sent_responses[0].response
        self.assertFalse(resp["ok"])
        self.assertEqual(resp["status"], "task_creation_unconfirmed")

    def test_voice_created_task_visible_in_shared_backend_state(self):
        with patch.dict("os.environ", {"AIFORGE_JWT": "test-jwt"}):
            store = BackendTaskStateStore(base_url="http://127.0.0.1:8081")
        created_task = {"task_id": "shared-v-1", "goal": "Research docs", "status": "queued"}
        with patch.object(
            store,
            "_request",
            side_effect=[
                {"ok": True, "status": "queued", "task": created_task},
                {"ok": True, "status": "task_state_inspected", "active_tasks": [created_task]},
            ],
        ):
            started = store.start_task("Research docs")
            active = store.get_active_tasks()

        self.assertTrue(started["ok"])
        self.assertEqual(active[0]["task_id"], "shared-v-1")
        self.assertEqual(active[0]["status"], "queued")

    def test_worker_complete_task_preserves_final_answer_and_verified_inspected_urls(self):
        mock_store = MagicMock()
        mock_store.worker_save_checkpoint.return_value = {"ok": True, "status": "checkpoint_saved"}
        mock_store.worker_finish_task.return_value = {"ok": True, "status": "completed"}

        ctx = voice.WorkerRuntimeContext(
            task_id="t-res-1",
            worker_id="w-1",
            goal="Research Spring Boot REST documentation",
            current_step=2,
            verification_evidence="control_connected_browser: page_content_read",
            inspected_urls=["https://docs.spring.io/spring-boot/reference/web/servlet.html"],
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
                                "worker_complete_task",
                                "call-complete-1",
                                {
                                    "verification_note": "Read official docs",
                                    "final_answer": "Spring Boot REST uses RestClient and @RestController.",
                                    "source_urls": [
                                        "https://docs.spring.io/spring-boot/reference/web/servlet.html",
                                        "https://unvisited.example.com/fabricated",
                                    ],
                                },
                            )
                        ]),
                    )
                )
        finally:
            voice.WORKER_RUNTIME_CONTEXT.reset(token)

        saved_checkpoint = mock_store.worker_save_checkpoint.call_args.args[2]
        self.assertEqual(saved_checkpoint["final_answer"], "Spring Boot REST uses RestClient and @RestController.")
        self.assertEqual(
            saved_checkpoint["source_urls"],
            ["https://docs.spring.io/spring-boot/reference/web/servlet.html"],
        )
        self.assertNotIn("https://unvisited.example.com/fabricated", saved_checkpoint["source_urls"])


if __name__ == "__main__":
    unittest.main()
