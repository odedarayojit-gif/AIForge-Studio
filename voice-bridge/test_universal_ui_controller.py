"""Regression tests for Universal Autonomous UI Controller & Interaction Intelligence."""

from __future__ import annotations

import json
import os
import sys
import unittest
from pathlib import Path
from unittest.mock import MagicMock

VOICE_BRIDGE_DIR = Path(__file__).resolve().parent
if str(VOICE_BRIDGE_DIR) not in sys.path:
    sys.path.insert(0, str(VOICE_BRIDGE_DIR))

import autonomous_engineering_delegation as aed  # noqa: E402
import desktop_apps  # noqa: E402


class _MockFakeTaskStore:
    """In-memory AgentTask store for orchestrator state & checkpoint tests."""

    def __init__(self) -> None:
        self.tasks: dict[str, dict] = {}
        self.counter = 0

    def start_task(self, goal: str) -> dict:
        self.counter += 1
        tid = f"uitask-{self.counter}"
        self.tasks[tid] = {
            "task_id": tid,
            "goal": goal,
            "status": "RUNNING",
            "worker_id": "worker-ui-1",
            "checkpoint_json": None,
            "execution_plan_json": None,
            "actions": [],
        }
        return {"ok": True, "task_id": tid, "task": self.tasks[tid]}

    def get_task(self, task_id: str) -> dict | None:
        return self.tasks.get(task_id)

    def worker_save_plan(self, task_id: str, worker_id: str, plan: dict) -> dict:
        self.tasks[task_id]["execution_plan_json"] = json.dumps(plan)
        return {"ok": True}

    def worker_set_step(self, task_id: str, worker_id: str, step: int, desc: str) -> dict:
        self.tasks[task_id]["step"] = (step, desc)
        return {"ok": True}

    def worker_save_checkpoint(self, task_id: str, worker_id: str, payload: dict) -> dict:
        self.tasks[task_id]["checkpoint_json"] = json.dumps(payload)
        return {"ok": True}

    def worker_record_action(self, task_id: str, worker_id: str, tool: str, action: str, result: dict) -> dict:
        self.tasks[task_id]["actions"].append((tool, action, result))
        return {"ok": True}

    def worker_heartbeat(self, task_id: str, worker_id: str, lease_seconds: int) -> dict:
        return {"ok": True}

    def worker_set_status(self, task_id: str, worker_id: str, status: str) -> dict:
        self.tasks[task_id]["status"] = status
        return {"ok": True}

    def worker_finish_task(self, task_id: str, worker_id: str, status: str) -> dict:
        self.tasks[task_id]["status"] = status
        return {"ok": True}


class UniversalUIControllerTests(unittest.TestCase):
    def test_interaction_states_and_canonical_diagnostic_statuses(self) -> None:
        self.assertEqual(len(aed.InteractionState), 16)
        self.assertEqual(
            {s.value for s in aed.InteractionState},
            {
                "APP_NOT_RUNNING",
                "APP_STARTING",
                "WINDOW_DISCOVERY",
                "WINDOW_READY",
                "COMPOSER_DISCOVERY",
                "COMPOSER_READY",
                "TEXT_ENTERED",
                "SUBMISSION_PENDING",
                "SUBMITTED",
                "GENERATING",
                "RESPONSE_READY",
                "RESPONSE_COLLECTED",
                "WAITING_USER",
                "RECOVERABLE_ERROR",
                "FAILED",
                "COMPLETED",
            },
        )
        self.assertEqual(len(aed.DIAGNOSTIC_STATUSES), 18)
        self.assertEqual(aed.to_diagnostic_status("isolated_desktop_session"), "user_intervention_required")
        self.assertEqual(aed.to_diagnostic_status("window_locked_by_other_task"), "user_intervention_required")
        self.assertEqual(aed.to_diagnostic_status("tab_locked_by_other_task"), "user_intervention_required")
        self.assertEqual(aed.to_diagnostic_status("typing_rejected"), "typing_rejected")
        self.assertEqual(aed.to_diagnostic_status("response_timeout"), "generation_timeout")

    def test_interactive_desktop_access_checks_and_live_probe(self) -> None:
        ok_res = desktop_apps.check_interactive_desktop_access(
            target_pid=4242,
            session_resolver=lambda pid=None: 1,
            winsta_resolver=lambda: "WinSta0",
            desktop_resolver=lambda: "Default",
            user_resolver=lambda: "DESKTOP\\odeda",
        )
        self.assertTrue(ok_res["ok"])
        self.assertEqual(ok_res["status"], "interactive_desktop_ready")
        self.assertEqual(ok_res["window_station"], "WinSta0")
        self.assertEqual(ok_res["desktop_name"], "Default")

        isolated_res = desktop_apps.check_interactive_desktop_access(
            target_pid=4242,
            session_resolver=lambda pid=None: 1,
            winsta_resolver=lambda: "WinSta0",
            desktop_resolver=lambda: "exebox-SANDBOX123",
            user_resolver=lambda: "DESKTOP\\odeda",
        )
        self.assertFalse(isolated_res["ok"])
        self.assertEqual(isolated_res["status"], "isolated_desktop_session")

        session0_res = desktop_apps.check_interactive_desktop_access(
            session_resolver=lambda pid=None: 0,
            winsta_resolver=lambda: "Service-0x0-3e7$",
            desktop_resolver=lambda: "Default",
            user_resolver=lambda: "SYSTEM",
        )
        self.assertFalse(session0_res["ok"])
        self.assertEqual(session0_res["status"], "isolated_desktop_session")

        mismatch_res = desktop_apps.check_interactive_desktop_access(
            target_pid=9999,
            session_resolver=lambda pid=None: 1 if pid == os.getpid() else 2,
            winsta_resolver=lambda: "WinSta0",
            desktop_resolver=lambda: "Default",
            user_resolver=lambda: "DESKTOP\\odeda",
        )
        self.assertFalse(mismatch_res["ok"])
        self.assertEqual(mismatch_res["status"], "isolated_desktop_session")

        # Live runtime check: never fakes interactive UI if process is running inside exebox sandbox
        live_probe = desktop_apps.check_interactive_desktop_access()
        self.assertIn("session_id", live_probe)
        self.assertIn("desktop_name", live_probe)
        if live_probe.get("desktop_name", "").lower() != "default" or int(live_probe.get("session_id", 0) or 0) <= 0:
            self.assertFalse(live_probe["ok"])
            self.assertEqual(live_probe["status"], "isolated_desktop_session")

    def test_application_discovery_dynamic_titles_multi_window_and_activation(self) -> None:
        processes = {
            101: "C:\\Program Files\\JetBrains\\IntelliJ IDEA 2025.3\\bin\\idea64.exe",
            102: "C:\\Program Files\\Google\\Chrome\\Application\\chrome.exe",
            103: "C:\\Other\\Fake\\malicious.exe",
        }
        win32_rows = [
            {"hwnd": 2001, "title": "AIForge Studio - Main.java", "visible": True},
            {"hwnd": 2002, "title": "AIForge Studio - VoiceBridgeController.java", "visible": True},
            {"hwnd": 2003, "title": "AIForge Studio - Spoofed Window", "visible": True},
        ]
        pid_map = {2001: 101, 2002: 101, 2003: 103}

        found = desktop_apps.find_application_windows(
            "IntelliJ IDEA",
            preferred_title="VoiceBridgeController.java",
            pid_resolver=lambda hwnd: pid_map.get(hwnd),
            image_resolver=lambda pid: processes.get(pid, ""),
            window_validator=lambda hwnd: True,
            iconic_checker=lambda hwnd: hwnd == 2002,
            win32_enumerator=lambda: win32_rows,
        )
        # Window 2003 (malicious.exe) must be filtered out; preferred window 2002 ranked first
        self.assertEqual([w["hwnd"] for w in found], [2002, 2001])

        restored: list[int] = []
        fg_state = {"hwnd": 9999}
        act = desktop_apps.discover_and_activate_application(
            "IntelliJ IDEA",
            preferred_title="VoiceBridgeController.java",
            allow_launch_if_missing=False,
            pid_resolver=lambda hwnd: pid_map.get(hwnd) or 101,
            image_resolver=lambda pid: processes.get(pid, ""),
            window_validator=lambda hwnd: True,
            iconic_checker=lambda hwnd: hwnd == 2002 and 2002 not in restored,
            win32_enumerator=lambda: win32_rows,
            restore_fn=lambda hwnd: restored.append(hwnd) or True,
            activation_fn=lambda hwnd: fg_state.__setitem__("hwnd", hwnd) or True,
            foreground_hwnd_resolver=lambda: fg_state["hwnd"],
            interactive_checker=lambda pid=None: {"ok": True, "status": "interactive_desktop_ready"},
        )
        self.assertTrue(act["ok"])
        self.assertEqual(act["hwnd"], 2002)
        self.assertEqual(restored, [2002])

        # Foreground verification failure when wrong process holds focus
        fg_fail = desktop_apps.discover_and_activate_application(
            "IntelliJ IDEA",
            allow_launch_if_missing=False,
            pid_resolver=lambda hwnd: 101 if hwnd in (2001, 2002) else 999,
            image_resolver=lambda pid: processes.get(pid, "C:\\Windows\\notepad.exe"),
            window_validator=lambda hwnd: True,
            iconic_checker=lambda hwnd: False,
            win32_enumerator=lambda: win32_rows,
            activation_fn=lambda hwnd: True,
            foreground_hwnd_resolver=lambda: 8888,
            interactive_checker=lambda pid=None: {"ok": True, "status": "interactive_desktop_ready"},
        )
        self.assertFalse(fg_fail["ok"])
        self.assertEqual(fg_fail["status"], "foreground_activation_failed")

        # Application not found when process missing and launch disabled
        missing = desktop_apps.discover_and_activate_application(
            "IntelliJ IDEA",
            allow_launch_if_missing=False,
            win32_enumerator=lambda: [],
            process_enumerator=lambda *a, **kw: [],
            interactive_checker=lambda pid=None: {"ok": True, "status": "interactive_desktop_ready"},
        )
        self.assertFalse(missing["ok"])
        self.assertEqual(missing["status"], "application_not_found")

    def test_universal_controller_isolated_desktop_blocks_cleanly(self) -> None:
        ctrl = aed.UniversalUIController(
            interactive_checker=lambda: {
                "ok": False,
                "status": "isolated_desktop_session",
                "desktop_path": "WinSta0\\exebox-TEST",
                "message": "Isolated desktop session",
            }
        )
        res = ctrl.interact_prompt(
            task_id="t-iso-1",
            application="Antigravity",
            prompt="Say hello",
        )
        self.assertFalse(res["ok"])
        self.assertEqual(res["status"], "isolated_desktop_session")
        self.assertEqual(res["diagnostic_status"], "user_intervention_required")
        self.assertEqual(res["interaction_state"], aed.InteractionState.WAITING_USER.value)

    def test_universal_controller_antigravity_stabilization_and_generic_app_errors(self) -> None:
        # Part A: Antigravity requires 2 identical stable completion polls in UniversalUIController
        ui_state = {"composer": "", "submitted": False, "poll_idx": 0}
        poll_sequence = [
            {"ok": True, "is_generating": True, "transcript_blocks": ["Thinking..."]},                   # submit verify read
            {"ok": True, "is_generating": True, "transcript_blocks": ["Thinking...", "Step 1"]},          # poll 1: generating
            {"ok": True, "is_generating": False, "transcript_blocks": ["Thinking...", "Step 1 Done."]},   # poll 2: complete (stable=1)
            {"ok": True, "is_generating": False, "transcript_blocks": ["Thinking...", "Step 1 Done."]},   # poll 3: complete (stable=2)
        ]

        uia = MagicMock()
        uia.focus_composer.return_value = {"ok": True, "control_name": "Prompt"}
        uia.verify_composer_focus.return_value = (True, "focused")
        uia.read_composer_text.side_effect = lambda _h, _p: ui_state["composer"]
        uia.find_submit_button.return_value = {"ok": True, "name": "Send"}

        def fake_submit(_h, _p):
            ui_state["submitted"] = True
            ui_state["composer"] = ""
            return {"ok": True, "method": "uia_invoke"}

        def fake_read_transcript(_h, _p):
            if not ui_state["submitted"]:
                return {"ok": True, "is_generating": False, "transcript_blocks": ["Thinking..."]}
            idx = min(ui_state["poll_idx"], len(poll_sequence) - 1)
            ui_state["poll_idx"] += 1
            return poll_sequence[idx]

        uia.submit_composer.side_effect = fake_submit
        uia.read_transcript_state.side_effect = fake_read_transcript

        def fake_executor(action, **kwargs):
            if action == "type_text":
                ui_state["composer"] = kwargs.get("text", "")
            return {"ok": True, "status": "ok"}

        executor = MagicMock(side_effect=fake_executor)
        ag = aed.AntigravityDelegate(
            workspace_root=VOICE_BRIDGE_DIR.parent,
            window_activator=lambda **kw: {
                "ok": True,
                "hwnd": 71001,
                "pid": 4401,
                "image": "C:\\Users\\odeda\\AppData\\Local\\Programs\\Antigravity\\Antigravity.exe",
                "window_title": "AIForge Studio - Antigravity",
            },
            ui_adapter=uia,
            screen_observer=lambda: (
                {"ok": True, "screen_width": 1920, "screen_height": 1080, "active_hwnd": 71001, "active_pid": 4401},
                b"png",
            ),
            desktop_executor=executor,
            terminal_runner=lambda *a, **kw: {"ok": True, "stdout": ""},
            sleep_fn=lambda _s: None,
        )
        mock_ad = MagicMock()
        mock_ad.list_windows.return_value = {"ok": True, "windows": [{"id": "w-71001", "hwnd": 71001, "pid": 4401}]}
        mock_ad.snapshot.return_value = {
            "ok": True,
            "app": "Antigravity",
            "window_id": "w-71001",
            "elements": [
                {"ref": "e1", "role": "menubutton", "name": "Select model, current: Gemini 4 Hydrogen Medium"}
            ],
            "raw_tree": None,
        }
        ctrl = aed.UniversalUIController(
            antigravity_delegate=ag,
            agent_desktop_driver=mock_ad,
            interactive_checker=lambda: {"ok": True, "status": "interactive_desktop_ready", "desktop_path": "WinSta0\\Default"},
            stabilization_polls=2,
        )
        ckpt: dict = {}
        res = ctrl.interact_prompt(
            task_id="t-ag-stable",
            application="Antigravity",
            prompt="Build parser",
            worker_id="w-1",
            checkpoint=ckpt,
            poll_interval_seconds=0.05,
            max_wait_seconds=5.0,
        )
        self.assertTrue(res["ok"])
        self.assertEqual(res["report"], "Step 1 Done.")
        self.assertEqual(res["interaction_state"], aed.InteractionState.COMPLETED.value)
        states = [s["state"] for s in res["state_history"]]
        self.assertIn("GENERATING", states)
        self.assertIn("RESPONSE_READY", states)
        self.assertIn("RESPONSE_COLLECTED", states)

        # Resume with same checkpoint must not re-type into composer!
        exec_count_before = executor.call_count
        resume_res = ctrl.interact_prompt(
            task_id="t-ag-stable",
            application="Antigravity",
            prompt="Build parser",
            worker_id="w-1",
            checkpoint=ckpt,
        )
        self.assertTrue(resume_res["ok"])
        self.assertEqual(executor.call_count, exec_count_before)

        # Part B: Generic desktop app composer_not_found diagnostic
        bad_uia = MagicMock()
        bad_uia.focus_composer.return_value = {"ok": False}
        ctrl_missing_comp = aed.UniversalUIController(
            interactive_checker=lambda: {"ok": True, "status": "interactive_desktop_ready"},
            desktop_discoverer=lambda *a, **kw: {"ok": True, "hwnd": 55, "pid": 88, "image": "idea64.exe"},
            ui_adapter=bad_uia,
        )
        comp_fail = ctrl_missing_comp.interact_prompt(task_id="t-idea-1", application="IntelliJ IDEA", prompt="Hi")
        self.assertFalse(comp_fail["ok"])
        self.assertEqual(comp_fail["diagnostic_status"], "composer_not_found")
        self.assertEqual(comp_fail["interaction_state"], aed.InteractionState.FAILED.value)

    def test_chatgpt_stabilization_and_conversation_id_mismatch(self) -> None:
        registry = aed.ResourceOwnershipRegistry()
        read_responses = iter([
            # Pre-submit read
            {
                "ok": True,
                "url": "https://chatgpt.com/c/conv-A",
                "chatgpt": {
                    "conversationId": "conv-A",
                    "userMessageCount": 0,
                    "assistantMessageCount": 0,
                    "latestAssistantMessage": "",
                    "isGenerating": False,
                },
            },
            # Post-submit verification read
            {
                "ok": True,
                "url": "https://chatgpt.com/c/conv-A",
                "chatgpt": {
                    "conversationId": "conv-A",
                    "userMessageCount": 1,
                    "assistantMessageCount": 0,
                    "latestAssistantMessage": "",
                    "isGenerating": True,
                },
            },
            # Poll 1: partial stream (different text, responseComplete False)
            {
                "ok": True,
                "url": "https://chatgpt.com/c/conv-A",
                "chatgpt": {
                    "conversationId": "conv-A",
                    "assistantMessageCount": 1,
                    "latestAssistantMessage": "AST partial...",
                    "isGenerating": False,
                    "responseComplete": False,
                },
            },
            # Poll 2: full text (first observation -> stable_polls = 1)
            {
                "ok": True,
                "url": "https://chatgpt.com/c/conv-A",
                "chatgpt": {
                    "conversationId": "conv-A",
                    "assistantMessageCount": 1,
                    "latestAssistantMessage": "AST answer final.",
                    "isGenerating": False,
                    "responseComplete": False,
                },
            },
            # Poll 3: identical full text (second observation -> stable_polls = 2 -> done!)
            {
                "ok": True,
                "url": "https://chatgpt.com/c/conv-A",
                "chatgpt": {
                    "conversationId": "conv-A",
                    "assistantMessageCount": 1,
                    "latestAssistantMessage": "AST answer final.",
                    "isGenerating": False,
                    "responseComplete": True,
                },
            },
        ])

        def fake_browser(_target: str, action: str, _params: dict) -> dict:
            if action == "LIST_TABS":
                return {"ok": True, "tabs": [{"tabId": 77, "url": "https://chatgpt.com/c/conv-A", "title": "ChatGPT"}]}
            if action == "OPEN_TAB":
                return {"ok": True, "tabId": 78, "data": {"tabId": 78}}
            if action == "FOCUS_TAB":
                return {"ok": True}
            if action == "TYPE":
                return {"ok": True, "typed": True}
            if action == "CLICK":
                return {"ok": True}
            if action == "READ_PAGE_CONTENT":
                return next(read_responses)
            return {"ok": False, "status": "unsupported_action"}

        cg = aed.ChatGPTWebDelegate(browser_controller=fake_browser, tab_registry=registry, sleep_fn=lambda _s: None)
        ctrl = aed.UniversalUIController(chatgpt_delegate=cg, resource_registry=registry, stabilization_polls=2)
        res = ctrl.interact_prompt(
            task_id="t-cg-1",
            application="ChatGPT",
            prompt="Explain AST",
            poll_interval_seconds=0.05,
            max_wait_seconds=5.0,
        )
        self.assertTrue(res["ok"])
        self.assertEqual(res["response"], "AST answer final.")
        self.assertEqual(res["conversationId"], "conv-A")

        # Conversation ID mismatch guard
        def mismatch_browser(_target: str, action: str, _params: dict) -> dict:
            return {
                "ok": True,
                "url": "https://chatgpt.com/c/conv-WRONG",
                "chatgpt": {
                    "conversationId": "conv-WRONG",
                    "isGenerating": False,
                    "assistantMessageCount": 1,
                    "latestAssistantMessage": "Stale chat",
                },
            }

        cg_mismatch = aed.ChatGPTWebDelegate(browser_controller=mismatch_browser, tab_registry=registry, sleep_fn=lambda _s: None)
        mismatch_res = cg_mismatch._poll_for_response(
            tab_id=77,
            prompt_hash="h1",
            prior_record={"status": "submitted"},
            pre_assistant_count=0,
            pre_last_message="",
            expected_conversation_id="conv-EXPECTED",
            poll_interval_seconds=0.01,
            max_wait_seconds=1.0,
            duplicate_prevented=False,
            stabilization_polls=2,
        )
        self.assertFalse(mismatch_res["ok"])
        self.assertEqual(mismatch_res["status"], "response_collection_failed")

    def test_resource_ownership_registry_locks_windows_and_tabs_exclusively(self) -> None:
        reg = aed.ResourceOwnershipRegistry()
        self.assertTrue(reg.claim_window(5001, "task-a", "worker-1")["ok"])
        conflict = reg.claim_window(5001, "task-b", "worker-2")
        self.assertFalse(conflict["ok"])
        self.assertEqual(conflict["status"], "window_locked_by_other_task")

        self.assertTrue(reg.claim_tab(901, "task-a", "worker-1")["ok"])
        tab_conflict = reg.claim_tab(901, "task-b", "worker-2")
        self.assertFalse(tab_conflict["ok"])
        self.assertEqual(tab_conflict["status"], "tab_locked_by_other_task")

        reg.release_window(5001, "task-a")
        reg.release_tab(901, "task-a")
        self.assertTrue(reg.claim_window(5001, "task-b", "worker-2")["ok"])
        self.assertTrue(reg.claim_tab(901, "task-b", "worker-2")["ok"])

    def test_orchestrator_persists_interaction_state_and_diagnostics(self) -> None:
        store = _MockFakeTaskStore()
        cg = MagicMock()
        cg.submit_and_read.return_value = {"ok": True, "status": "ok", "response": "Plan step 1", "tabId": 12}
        ag = MagicMock()
        ag.delegate_coding_task.return_value = {
            "ok": False,
            "status": "isolated_desktop_session",
            "message": "Isolated session",
        }

        orch = aed.AutonomousEngineeringOrchestrator(
            task_store=store,
            chatgpt_delegate=cg,
            antigravity_delegate=ag,
            workspace_root=VOICE_BRIDGE_DIR.parent,
        )
        res = orch.run_workflow(
            objective="Test workflow",
            test_command="pytest",
            needs_implementation=True,
        )
        self.assertFalse(res["ok"])
        self.assertEqual(res["diagnostic_status"], "user_intervention_required")
        self.assertEqual(res["task_record"]["interaction_state"], aed.InteractionState.WAITING_USER.value)
        saved_task = store.get_task(res["task_record"]["task_id"])
        self.assertIsNotNone(saved_task)
        ckpt = json.loads(saved_task["checkpoint_json"])
        self.assertEqual(ckpt["engineering_delegation"]["diagnostic_status"], "user_intervention_required")


if __name__ == "__main__":
    unittest.main()
