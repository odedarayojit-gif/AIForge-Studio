import asyncio
import os
import sys
import types
import unittest
from unittest import mock

sys.path.insert(0, os.path.dirname(__file__))
import mission_orchestrator as mo
import voice_bridge_v2 as v


class TestMissionAutonomy(unittest.TestCase):
    def test_gemini_live_exposes_and_dispatches_mission_tools(self):
        cfg = v.build_session_config()
        decl_names = set()
        for tool in cfg.tools:
            for fd in getattr(tool, "function_declarations", []) or []:
                decl_names.add(fd.name)
        self.assertIn("start_persistent_mission", decl_names)
        self.assertIn("get_mission_status", decl_names)
        self.assertIn("control_persistent_mission", decl_names)

        calls = [
            types.SimpleNamespace(id="m1", name="start_persistent_mission", args={"goal": "Find freelance Spring Boot work", "category": "freelance"}),
            types.SimpleNamespace(id="m2", name="get_mission_status", args={"mission_id": "mission-1"}),
            types.SimpleNamespace(id="m3", name="control_persistent_mission", args={"command": "pause mission", "mission_id": "mission-1"}),
        ]
        msg = types.SimpleNamespace(tool_call=types.SimpleNamespace(function_calls=calls))
        sent = []

        class _FakeSession:
            async def send_tool_response(self, *, function_responses):
                sent.extend(function_responses)

        with mock.patch.object(mo, "start_mission_via_backend", return_value={"ok": True, "mission": {"mission_id": "mission-1"}}) as m_start, \
                mock.patch.object(mo, "get_mission_status_via_backend", return_value={"ok": True, "status": "WAITING_USER"}) as m_status, \
                mock.patch.object(mo, "control_mission_via_backend", return_value={"ok": True, "status": "PAUSED"}) as m_ctrl:
            asyncio.run(v.handle_live_tool_calls(_FakeSession(), msg))

        m_start.assert_called_once()
        m_status.assert_called_once()
        m_ctrl.assert_called_once()
        self.assertEqual([r.name for r in sent], [
            "start_persistent_mission",
            "get_mission_status",
            "control_persistent_mission",
        ])

    def test_python_mission_runner_multi_source_missing_info_pause_resume_and_single_submit(self):
        def _timeout_provider(_goal):
            raise TimeoutError("provider timed out")

        def _ok_provider(_goal):
            return [
                {"title": "Spring Boot API", "url": "https://mock.test/1"},
                {"title": "Spring Boot API", "url": "https://mock.test/1"},  # duplicate
            ]

        dispatched = []

        def _dispatch(tool_name, args):
            dispatched.append((tool_name, args))
            return {"ok": True, "proposal": "Drafted"}

        runner = mo.PythonMissionRunner(
            mission_id="py-m-1",
            goal="Find Spring Boot freelance jobs",
            providers=[
                {"name": "SlowBoard", "search": _timeout_provider},
                {"name": "FastBoard", "search": _ok_provider},
            ],
            tool_dispatcher=_dispatch,
            max_poll_attempts=4,
        )

        # Step 1: discovers 1 deduplicated job, records SlowBoard timeout, pauses at WAITING_USER for missing skills/rate
        step1 = runner.run_bounded_step()
        self.assertEqual(step1["status"], "WAITING_USER")
        self.assertEqual(len(runner.checkpoint["opportunities"]), 1)
        self.assertEqual(runner.checkpoint["provider_errors"][0]["error"], "timeout")
        self.assertIn("hourly_rate", step1["missing_fields"])

        # Safe pause & resume with missing info -> reaches WAITING_APPROVAL via tool dispatcher
        paused = runner.pause()
        self.assertEqual(paused["status"], "PAUSED")
        resumed = runner.resume({"skills": ["Java", "Spring Boot"], "hourly_rate": 60, "password": "ignored"})
        self.assertEqual(resumed["status"], "WAITING_APPROVAL")
        self.assertNotIn("password", runner.checkpoint["profile"])
        self.assertEqual(len(dispatched), 1)

        # Idempotent single submission
        submit_calls = 0

        def _submit():
            nonlocal submit_calls
            submit_calls += 1
            return {"ok": True, "submission_id": "sub-1"}

        first = runner.submit_once("idem-1", _submit)
        second = runner.submit_once("idem-1", _submit)
        self.assertTrue(first["ok"])
        self.assertTrue(second["duplicate_prevented"])
        self.assertEqual(submit_calls, 1)


if __name__ == "__main__":
    unittest.main()
