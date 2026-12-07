"""Focused regression suite for Master Antigravity Autonomous Delegation Fix.

Covers every required verification area from Section 9:
- Window discovery (executable path, PID, dynamic titles, Chrome/IntelliJ rejection, stale HWNDs, multi-window)
- Window activation (minimized restore without duplicate launch, wrong PID rejection, activation failure)
- Typing authorization (real desktop_control.execute_desktop_action guard, wrong focus/HWND/PID/intent rejection, insertion verification)
- Prompt lifecycle (single entry, submission verification, duplicate prevention, real response collection, never inferring completion from typing alone)
- Task reliability (progress/checkpoints, heartbeat & stale lease recovery, existing task resume, terminal transitions, waiting_user preservation)
"""

from __future__ import annotations

import json
import os
import sys
import tempfile
import unittest
from pathlib import Path
from unittest.mock import MagicMock

BASE_DIR = os.path.dirname(os.path.abspath(__file__))
VENV_PKGS = os.path.join(BASE_DIR, ".venv", "Lib", "site-packages")
if os.path.exists(VENV_PKGS) and VENV_PKGS not in sys.path:
    sys.path.insert(0, VENV_PKGS)
if BASE_DIR not in sys.path:
    sys.path.insert(0, BASE_DIR)

import autonomous_engineering_delegation as aed
import desktop_apps
import desktop_control
import task_state


AG_EXE = r"C:\Users\odeda\AppData\Local\Programs\antigravity\Antigravity.exe"
CHROME_EXE = r"C:\Program Files\Google\Chrome\Application\chrome.exe"
INTELLIJ_EXE = r"C:\Program Files\JetBrains\IntelliJ IDEA\bin\idea64.exe"
TERMINAL_EXE = r"C:\Windows\System32\WindowsPowerShell\v1.0\powershell.exe"


class TestAntigravityDelegationFixes(unittest.TestCase):
    """Comprehensive tests for Antigravity discovery, activation, typing, lifecycle & task reliability."""

    # =========================================================================
    # 1. WINDOW DISCOVERY
    # =========================================================================

    def test_window_discovery_dynamic_title_and_reject_chrome_intellij_stale(self):
        """Discovers Antigravity by executable/PID even with dynamic title; rejects Chrome, IntelliJ, stale HWNDs."""
        raw_windows = [
            {"hwnd": 1001, "title": "Antigravity - Google Chrome", "visible": True, "iconic": False, "width": 1200, "height": 800},
            {"hwnd": 1002, "title": "AIForge Studio - IntelliJ IDEA", "visible": True, "iconic": False, "width": 1200, "height": 800},
            {"hwnd": 1003, "title": "Windows PowerShell", "visible": True, "iconic": False, "width": 900, "height": 600},
            {"hwnd": 1004, "title": "Voice Bridge Application - Old Stale", "visible": False, "iconic": False, "width": 1200, "height": 800},
            {"hwnd": 920888, "title": "Voice Bridge Application", "visible": True, "iconic": False, "width": 1600, "height": 900},
        ]
        pid_map = {1001: 201, 1002: 202, 1003: 203, 1004: 35312, 920888: 35312}
        img_map = {201: CHROME_EXE, 202: INTELLIJ_EXE, 203: TERMINAL_EXE, 35312: AG_EXE}

        found = desktop_apps.find_antigravity_windows(
            win32_enumerator=lambda: raw_windows,
            pid_resolver=lambda h: pid_map.get(h),
            image_resolver=lambda p: img_map.get(p),
            window_validator=lambda h: h != 1004,  # 1004 is stale/invalid
            iconic_checker=lambda h: False,
            expected_exe=AG_EXE,
        )
        self.assertEqual(len(found), 1)
        self.assertEqual(found[0]["hwnd"], 920888)
        self.assertEqual(found[0]["pid"], 35312)
        self.assertEqual(found[0]["title"], "Voice Bridge Application")

    def test_window_discovery_handles_multiple_antigravity_windows(self):
        """Selects preferred workspace or non-minimized primary window among multiple Antigravity windows."""
        raw_windows = [
            {"hwnd": 111, "title": "Other Workspace", "visible": True, "iconic": True, "width": 1200, "height": 800},
            {"hwnd": 222, "title": "Voice Bridge Application", "visible": True, "iconic": False, "width": 1400, "height": 900},
            {"hwnd": 333, "title": "AIForge Studio", "visible": True, "iconic": False, "width": 1600, "height": 1000},
        ]
        found_default = desktop_apps.find_antigravity_windows(
            win32_enumerator=lambda: raw_windows,
            pid_resolver=lambda h: 35312,
            image_resolver=lambda p: AG_EXE,
            window_validator=lambda h: h != 111,
            iconic_checker=lambda h: h == 111,
            expected_exe=AG_EXE,
        )
        self.assertEqual(len(found_default), 3)
        self.assertEqual(found_default[0]["hwnd"], 333)  # largest visible

        found_pref = desktop_apps.find_antigravity_windows(
            preferred_title="Voice Bridge",
            win32_enumerator=lambda: raw_windows,
            pid_resolver=lambda h: 35312,
            image_resolver=lambda p: AG_EXE,
            window_validator=lambda h: h != 111,
            iconic_checker=lambda h: h == 111,
            expected_exe=AG_EXE,
        )
        self.assertEqual(found_pref[0]["hwnd"], 222)

    # =========================================================================
    # 2. WINDOW ACTIVATION
    # =========================================================================

    def test_window_activation_restores_minimized_without_duplicate_launch(self):
        """Restores minimized Antigravity HWND and verifies foreground + PID without launching duplicate."""
        restored = []
        activated = []
        fg_state = [100]  # different initial foreground

        def mock_restore(h):
            restored.append(h)

        def mock_activate(h):
            activated.append(h)
            fg_state[0] = h

        res = desktop_apps.discover_and_activate_antigravity(
            win32_enumerator=lambda: [
                {"hwnd": 920888, "title": "Voice Bridge Application", "visible": False, "iconic": True, "width": 1600, "height": 900}
            ],
            pid_resolver=lambda h: 35312 if h == 920888 else 999,
            image_resolver=lambda p: AG_EXE if p == 35312 else CHROME_EXE,
            window_validator=lambda h: True,
            iconic_checker=lambda h: h == 920888,
            foreground_hwnd_resolver=lambda: fg_state[0],
            restore_fn=mock_restore,
            activation_fn=mock_activate,
            expected_exe=AG_EXE,
        )
        self.assertTrue(res["ok"])
        self.assertEqual(res["status"], "activated")
        self.assertEqual(res["hwnd"], 920888)
        self.assertEqual(res["pid"], 35312)
        self.assertEqual(restored, [920888])
        self.assertEqual(activated, [920888])

    def test_window_activation_failure_and_wrong_pid_and_missing_states(self):
        """Correctly reports foreground_activation_failed, window_identity_mismatch, antigravity_process_not_found, and antigravity_window_not_found."""
        # 1. Foreground activation blocked by Windows
        res_fg_fail = desktop_apps.discover_and_activate_antigravity(
            win32_enumerator=lambda: [
                {"hwnd": 920888, "title": "Voice Bridge Application", "visible": True, "iconic": False, "width": 1600, "height": 900}
            ],
            pid_resolver=lambda h: 35312,
            image_resolver=lambda p: AG_EXE,
            window_validator=lambda h: True,
            iconic_checker=lambda h: False,
            foreground_hwnd_resolver=lambda: 7777,  # stays stuck on another window
            activation_fn=lambda h: None,
            expected_exe=AG_EXE,
        )
        self.assertFalse(res_fg_fail["ok"])
        self.assertEqual(res_fg_fail["status"], "foreground_activation_failed")

        # 2. Wrong PID when foreground resolves
        pid_calls = [0]
        def flaky_pid(h):
            pid_calls[0] += 1
            return 35312 if pid_calls[0] == 1 else 99999  # PID changes / mismatch at verification

        res_pid_mismatch = desktop_apps.discover_and_activate_antigravity(
            win32_enumerator=lambda: [
                {"hwnd": 920888, "title": "Voice Bridge Application", "visible": True, "iconic": False, "width": 1600, "height": 900}
            ],
            pid_resolver=flaky_pid,
            image_resolver=lambda p: AG_EXE if p == 35312 else CHROME_EXE,
            window_validator=lambda h: True,
            iconic_checker=lambda h: False,
            foreground_hwnd_resolver=lambda: 920888,
            activation_fn=lambda h: None,
            expected_exe=AG_EXE,
        )
        self.assertFalse(res_pid_mismatch["ok"])
        self.assertEqual(res_pid_mismatch["status"], "window_identity_mismatch")

        # 3. Process running but no window -> antigravity_window_not_found
        res_no_win = desktop_apps.discover_and_activate_antigravity(
            win32_enumerator=lambda: [],
            process_enumerator=lambda: [{"pid": 35312, "exe": "Antigravity.exe", "image": AG_EXE}],
            expected_exe=AG_EXE,
        )
        self.assertFalse(res_no_win["ok"])
        self.assertEqual(res_no_win["status"], "antigravity_window_not_found")

        # 4. No process running -> antigravity_process_not_found
        res_no_proc = desktop_apps.discover_and_activate_antigravity(
            win32_enumerator=lambda: [],
            process_enumerator=lambda: [],
            allow_launch_if_missing=False,
            expected_exe=AG_EXE,
        )
        self.assertFalse(res_no_proc["ok"])
        self.assertEqual(res_no_proc["status"], "antigravity_process_not_found")

    # =========================================================================
    # 3. TYPING AUTHORIZATION (REAL desktop_control.execute_desktop_action GUARD)
    # =========================================================================

    def _base_type_kwargs(self):
        return dict(
            expected_hwnd=920888,
            target_app="Antigravity",
            active_window_title="Voice Bridge Application",
            observed_pid=35312,
            observed_image=AG_EXE,
            task_context={
                "task_id": "c6d18a57aef445f3b1be38acb623c04a",
                "target_app": "Antigravity",
                "target_hwnd": 920888,
                "target_pid": 35312,
                "authorized_goal": "Reply exactly: AIForge ANTIGRAVITY LIVE UI TEST PASS.",
                "engineering_delegation_authorized": True,
                "document_writing_authorized": True,
                "lease_expired": False,
            },
            foreground_hwnd_resolver=lambda: 920888,
            ancestor_resolver=lambda h: h,
            style_resolver=lambda h: 0x40000000,
            pid_resolver=lambda h: 35312 if h == 920888 else 111,
            image_resolver=lambda p: AG_EXE if p == 35312 else CHROME_EXE,
            package_resolver=lambda p: None,
            focus_hwnd_resolver=lambda: 920888,
            same_executable_verifier=desktop_apps._same_executable_path,
            activation_fn=lambda h: None,
            window_validator=lambda h: True,
        )

    def test_typing_authorized_into_verified_antigravity_composer(self):
        """Authorized typing into verified Antigravity HWND + PID + composer succeeds cleanly."""
        copied = []
        hotkeys = []
        kwargs = self._base_type_kwargs()
        kwargs.update(
            clipboard_copier=lambda t: copied.append(t),
            hotkey_sender=lambda *keys: hotkeys.append(keys),
            composer_focus_verifier=lambda h: (True, "composer_focused"),
            insertion_verifier=lambda t: (True, "insertion_verified"),
        )
        res = desktop_control.execute_desktop_action(
            "type_text",
            text="Reply exactly: AIForge ANTIGRAVITY LIVE UI TEST PASS.",
            **kwargs,
        )
        self.assertTrue(res["ok"], res)
        self.assertEqual(res["status"], "action_sent")
        self.assertEqual(copied, ["Reply exactly: AIForge ANTIGRAVITY LIVE UI TEST PASS."])
        self.assertEqual(hotkeys, [("ctrl", "v")])

    def test_typing_rejects_unauthorized_wrong_focus_missing_insertion_and_stale_hwnd(self):
        """Rejects missing auth, wrong foreground app, missing insertion ownership, unverified insertion, and stale HWND."""
        # 1. Unauthorized typing intent (empty transcript + no engineering/doc authorization)
        k1 = self._base_type_kwargs()
        k1["task_context"] = {"task_id": "t1"}
        r1 = desktop_control.execute_desktop_action("type_text", text="hello", clipboard_copier=lambda t: None, hotkey_sender=lambda *a: None, **k1)
        self.assertFalse(r1["ok"])
        self.assertEqual(r1["status"], "typing_rejected")
        self.assertEqual(r1["reason"], "unauthorized_typing_intent")

        # 2. Wrong application focus (Chrome is in foreground)
        k2 = self._base_type_kwargs()
        k2["foreground_hwnd_resolver"] = lambda: 7777
        r2 = desktop_control.execute_desktop_action("type_text", text="hello", clipboard_copier=lambda t: None, hotkey_sender=lambda *a: None, **k2)
        self.assertFalse(r2["ok"])
        self.assertEqual(r2["status"], "typing_rejected")

        # 3. Missing insertion ownership (composer not focused)
        k3 = self._base_type_kwargs()
        k3["composer_focus_verifier"] = lambda h: (False, "focus_in_non_composer_control")
        r3 = desktop_control.execute_desktop_action("type_text", text="hello", clipboard_copier=lambda t: None, hotkey_sender=lambda *a: None, **k3)
        self.assertFalse(r3["ok"])
        self.assertEqual(r3["status"], "typing_rejected")
        self.assertEqual(r3["reason"], "focus_in_non_composer_control")

        # 4. Paste did not stick -> insertion_not_verified
        k4 = self._base_type_kwargs()
        k4["composer_focus_verifier"] = lambda h: (True, "composer_focused")
        k4["insertion_verifier"] = lambda t: (False, "composer_empty_after_paste")
        r4 = desktop_control.execute_desktop_action("type_text", text="hello", clipboard_copier=lambda t: None, hotkey_sender=lambda *a: None, **k4)
        self.assertFalse(r4["ok"])
        self.assertEqual(r4["status"], "insertion_not_verified")

        # 5. Stale HWND / task binding mismatch
        k5 = self._base_type_kwargs()
        k5["task_context"]["target_hwnd"] = 12345  # bound to a different HWND
        r5 = desktop_control.execute_desktop_action("type_text", text="hello", clipboard_copier=lambda t: None, hotkey_sender=lambda *a: None, **k5)
        self.assertFalse(r5["ok"])
        self.assertEqual(r5["status"], "typing_rejected")
        self.assertEqual(r5["reason"], "task_hwnd_binding_mismatch")

    # =========================================================================
    # 4. PROMPT LIFECYCLE
    # =========================================================================

    def test_prompt_lifecycle_single_entry_submission_verification_and_duplicate_prevention(self):
        """Enters prompt once, verifies submission, collects real response, and prevents duplicate submit on retry."""
        type_calls = []
        submit_calls = []
        checkpoints = []

        mock_uia = MagicMock()
        mock_uia.focus_composer.return_value = {"ok": True, "has_focus": True}
        mock_uia.verify_composer_focus.return_value = (True, "composer_focused")
        # 1) read_composer_text after paste returns exact prompt; 2) read_composer_text after submit returns "" (cleared)
        mock_uia.read_composer_text.side_effect = [
            "Reply exactly: AIForge ANTIGRAVITY LIVE UI TEST PASS.",
            "",
        ]
        def mock_submit(hwnd, pid):
            submit_calls.append((hwnd, pid))
            return {"ok": True, "status": "send_button_invoked"}
        mock_uia.submit_composer.side_effect = mock_submit

        # Transcript polling: initial -> post-submit generating -> completed with real response
        mock_uia.read_transcript_state.side_effect = [
            {"ok": True, "is_generating": False, "transcript_blocks": ["Previous block"]},
            {"ok": True, "is_generating": True, "transcript_blocks": ["Previous block", "Reply exactly: AIForge ANTIGRAVITY LIVE UI TEST PASS."]},
            {"ok": True, "is_generating": True, "transcript_blocks": ["Previous block", "Reply exactly: AIForge ANTIGRAVITY LIVE UI TEST PASS."]},
            {"ok": True, "is_generating": False, "transcript_blocks": ["Previous block", "Reply exactly: AIForge ANTIGRAVITY LIVE UI TEST PASS.", "AIForge ANTIGRAVITY LIVE UI TEST PASS."]},
        ]

        def mock_exec(action, **kwargs):
            if action == "type_text":
                type_calls.append(kwargs["text"])
                ins_ok, _ = kwargs["insertion_verifier"](kwargs["text"])
                return {"ok": ins_ok, "status": "action_sent"}
            return {"ok": True}

        ag = aed.AntigravityDelegate(
            window_activator=lambda **kw: {"ok": True, "hwnd": 920888, "pid": 35312, "image": AG_EXE, "window_title": "Voice Bridge Application"},
            ui_adapter=mock_uia,
            screen_observer=lambda: ({"ok": True, "active_hwnd": 920888, "active_pid": 35312, "active_image": AG_EXE, "screen_width": 1920, "screen_height": 1080}, b"jpg"),
            desktop_executor=mock_exec,
            sleep_fn=lambda _: None,
        )
        checkpoint = {}
        res1 = ag.delegate_coding_task(
            task_id="c6d18a57aef445f3b1be38acb623c04a",
            instruction="Reply exactly: AIForge ANTIGRAVITY LIVE UI TEST PASS.",
            checkpoint=checkpoint,
            checkpoint_saver=lambda lbl, data: checkpoints.append(lbl),
        )
        self.assertTrue(res1["ok"])
        self.assertEqual(res1["status"], "antigravity_completed")
        self.assertEqual(res1["response"], "AIForge ANTIGRAVITY LIVE UI TEST PASS.")
        self.assertEqual(len(type_calls), 1)
        self.assertEqual(len(submit_calls), 1)
        self.assertIn("antigravity_prompt_typed", checkpoints)
        self.assertIn("antigravity_prompt_submitted", checkpoints)
        self.assertIn("antigravity_completed", checkpoints)

        # Retry same prompt -> MUST NOT type or submit again!
        res2 = ag.delegate_coding_task(
            task_id="c6d18a57aef445f3b1be38acb623c04a",
            instruction="Reply exactly: AIForge ANTIGRAVITY LIVE UI TEST PASS.",
            checkpoint=checkpoint,
        )
        self.assertTrue(res2["ok"])
        self.assertTrue(res2["duplicate_prevented"])
        self.assertEqual(len(type_calls), 1)
        self.assertEqual(len(submit_calls), 1)

    def test_prompt_submission_unverified_and_never_inferred_from_typing(self):
        """If composer stays populated and generation never starts, returns prompt_submission_unverified."""
        mock_uia = MagicMock()
        mock_uia.focus_composer.return_value = {"ok": True, "has_focus": True}
        mock_uia.read_composer_text.return_value = "My prompt still sitting unsubmitted"
        mock_uia.submit_composer.return_value = {"ok": True, "status": "send_button_invoked"}
        mock_uia.read_transcript_state.return_value = {"ok": True, "is_generating": False, "transcript_blocks": []}

        ag = aed.AntigravityDelegate(
            window_activator=lambda **kw: {"ok": True, "hwnd": 920888, "pid": 35312, "image": AG_EXE, "window_title": "Voice Bridge Application"},
            ui_adapter=mock_uia,
            screen_observer=lambda: ({"ok": True, "active_hwnd": 920888, "active_pid": 35312, "active_image": AG_EXE, "screen_width": 1920, "screen_height": 1080}, b"jpg"),
            desktop_executor=lambda action, **kw: {"ok": True},
            sleep_fn=lambda _: None,
        )
        res = ag.delegate_coding_task(task_id="t-unver", instruction="My prompt still sitting unsubmitted")
        self.assertFalse(res["ok"])
        self.assertEqual(res["status"], "prompt_submission_unverified")

    # =========================================================================
    # 5. TASK RELIABILITY, STALL PREVENTION, LEASE RECOVERY & EXISTING RESUME
    # =========================================================================

    def test_task_progress_checkpoints_heartbeat_and_stale_lease_detection(self):
        """Persists steps, actions, checkpoints, heartbeats; detects stale_worker_lease cleanly."""
        fake_store = MagicMock()
        fake_store.get_task.return_value = {
            "task_id": "c6d18a57aef445f3b1be38acb623c04a",
            "status": "running",
            "worker_id": "worker-slot1",
            "current_step": 0,
            "checkpoint_json": "",
        }
        fake_store.worker_set_step.return_value = {"ok": True}
        fake_store.worker_save_checkpoint.return_value = {"ok": True}
        fake_store.worker_record_action.return_value = {"ok": True}
        fake_store.worker_heartbeat.return_value = {"ok": True}
        fake_store.worker_finish_task.return_value = {"ok": True}

        mock_cg = MagicMock()
        mock_cg.submit_and_read.return_value = {"ok": True, "tabId": 10, "response": "ChatGPT plan"}
        mock_ag = MagicMock()
        mock_ag.delegate_coding_task.return_value = {"ok": True, "report": "Antigravity done", "files_modified": ["x.py"]}

        orch = aed.AutonomousEngineeringOrchestrator(
            task_store=fake_store,
            chatgpt_delegate=mock_cg,
            antigravity_delegate=mock_ag,
            terminal_runner=lambda *a, **kw: {"ok": True, "exit_code": 0, "stdout": "OK", "stderr": ""},
            workspace_root=BASE_DIR,
        )
        res = orch.run_workflow(
            objective="Fix Antigravity typing",
            test_command="echo OK",
            task_id="c6d18a57aef445f3b1be38acb623c04a",
            worker_id="worker-slot1",
        )
        self.assertTrue(res["ok"])
        self.assertEqual(res["task_id"], "c6d18a57aef445f3b1be38acb623c04a")
        fake_store.start_task.assert_not_called()
        fake_store.worker_set_step.assert_called()
        fake_store.worker_save_checkpoint.assert_called()
        fake_store.worker_record_action.assert_called()
        fake_store.worker_heartbeat.assert_called()
        fake_store.worker_finish_task.assert_called_with("c6d18a57aef445f3b1be38acb623c04a", "worker-slot1", "completed")

        # Verify stale/lost worker lease fails cleanly with stale_worker_lease
        fake_store.worker_heartbeat.return_value = {"ok": False, "status": "lease_expired"}
        res_stale = orch.run_workflow(
            objective="Fix Antigravity typing",
            test_command="echo OK",
            task_id="c6d18a57aef445f3b1be38acb623c04a",
            worker_id="worker-slot1",
        )
        self.assertFalse(res_stale["ok"])
        self.assertEqual(res_stale["status"], "stale_worker_lease")

    def test_failed_and_waiting_user_tasks_never_stay_stuck_running(self):
        """Failed tasks call worker_finish_task('failed'); activation blockers pause in waiting_user with checkpoint."""
        fake_store = MagicMock()
        fake_store.get_task.return_value = {
            "task_id": "t-block-1",
            "status": "running",
            "worker_id": "worker-slot2",
            "checkpoint_json": "",
        }
        fake_store.worker_set_step.return_value = {"ok": True}
        fake_store.worker_save_checkpoint.return_value = {"ok": True}
        fake_store.worker_record_action.return_value = {"ok": True}
        fake_store.worker_heartbeat.return_value = {"ok": True}
        fake_store.worker_set_status.return_value = {"ok": True}
        fake_store.worker_finish_task.return_value = {"ok": True}

        mock_cg = MagicMock()
        mock_cg.submit_and_read.return_value = {"ok": True, "tabId": 10, "response": "Plan"}

        # Case A: foreground activation fails -> transitions to waiting_user & preserves checkpoint
        mock_ag_wait = MagicMock()
        mock_ag_wait.delegate_coding_task.return_value = {
            "ok": False,
            "status": "foreground_activation_failed",
            "message": "Windows blocked SetForegroundWindow.",
        }
        orch_wait = aed.AutonomousEngineeringOrchestrator(
            task_store=fake_store,
            chatgpt_delegate=mock_cg,
            antigravity_delegate=mock_ag_wait,
            workspace_root=BASE_DIR,
        )
        r_wait = orch_wait.run_workflow(
            objective="Test blocker",
            test_command="echo OK",
            task_id="t-block-1",
            worker_id="worker-slot2",
        )
        self.assertFalse(r_wait["ok"])
        self.assertEqual(r_wait["status"], "foreground_activation_failed")
        self.assertEqual(r_wait["task_record"]["completion_state"], "waiting_user")
        fake_store.worker_set_status.assert_called_with("t-block-1", "worker-slot2", "waiting_user")

        # Case B: terminal tests fail -> calls worker_finish_task(..., "failed"), never stuck running
        mock_ag_ok = MagicMock()
        mock_ag_ok.delegate_coding_task.return_value = {"ok": True, "report": "Done", "files_modified": []}
        orch_fail = aed.AutonomousEngineeringOrchestrator(
            task_store=fake_store,
            chatgpt_delegate=mock_cg,
            antigravity_delegate=mock_ag_ok,
            terminal_runner=lambda *a, **kw: {"ok": False, "exit_code": 1, "stdout": "FAIL", "stderr": "boom"},
            workspace_root=BASE_DIR,
        )
        r_fail = orch_fail.run_workflow(
            objective="Test fail exit",
            test_command="pytest",
            max_fix_iterations=0,
            task_id="t-block-1",
            worker_id="worker-slot2",
        )
        self.assertFalse(r_fail["ok"])
        self.assertEqual(r_fail["status"], "failed")
        fake_store.worker_finish_task.assert_called_with("t-block-1", "worker-slot2", "failed")


class TestAntigravityHydrogenModelVerification(unittest.TestCase):
    def _make_delegate(self, fake_driver=None):
        fake_uia = MagicMock()
        fake_uia.focus_composer.return_value = {"ok": True, "status": "composer_focused", "target_label": "Ask anything"}
        fake_uia.read_recent_response_blocks.return_value = []
        fake_uia.read_composer_text.side_effect = ["Implement feature X", ""]
        fake_uia.submit_composer.return_value = {"ok": True, "status": "send_button_invoked"}
        fake_uia.read_transcript_state.side_effect = [
            {"ok": True, "is_generating": False, "transcript_blocks": ["Prev"]},
            {"ok": True, "is_generating": True, "transcript_blocks": ["Prev", "Implement feature X"]},
            {"ok": True, "is_generating": False, "transcript_blocks": ["Prev", "Implement feature X", "Done"]},
            {"ok": True, "is_generating": False, "transcript_blocks": ["Prev", "Implement feature X", "Done"]},
        ]

        def _mock_exec(action, **kwargs):
            if action == "type_text" and "insertion_verifier" in kwargs:
                ins_ok, _ = kwargs["insertion_verifier"](kwargs["text"])
                return {"ok": ins_ok, "status": "action_sent"}
            return {"ok": True}

        ag = aed.AntigravityDelegate(
            window_activator=lambda **kw: {"ok": True, "hwnd": 9001, "pid": 4321, "image": AG_EXE, "window_title": "Antigravity"},
            ui_adapter=fake_uia,
            screen_observer=lambda *a, **kw: ({"ok": True, "active_hwnd": 9001, "active_pid": 4321, "active_image": AG_EXE, "screen_width": 1920, "screen_height": 1080}, b"frame"),
            desktop_executor=_mock_exec,
            terminal_runner=lambda *a, **kw: {"ok": True, "stdout": ""},
            resource_registry=aed.ResourceOwnershipRegistry(),
            sleep_fn=lambda _: None,
            agent_desktop_driver=fake_driver,
        )
        return ag, fake_uia

    def test_universal_ui_controller_shares_agent_desktop_driver_with_antigravity_delegate(self):
        shared_driver = MagicMock()
        ctrl = aed.UniversalUIController(agent_desktop_driver=shared_driver)
        self.assertIs(ctrl.agent_desktop, shared_driver)
        self.assertIs(ctrl._antigravity._agent_desktop, shared_driver)

    def test_hydrogen_selected_passes_and_never_clicks_selector(self):
        driver = MagicMock()
        driver.list_windows.return_value = {"ok": True, "windows": [{"id": "w-9001", "hwnd": 9001, "pid": 4321}]}
        driver.snapshot.return_value = {
            "ok": True,
            "app": "Antigravity",
            "window_id": "w-9001",
            "elements": [
                {"ref": "e1", "role": "button", "name": "Orchestrator New"},
                {"ref": "e2", "role": "menubutton", "name": "Model", "value": "Gemini 4 Hydrogen Medium"},
            ],
            "raw_tree": None,
        }
        ag, fake_uia = self._make_delegate(driver)
        ckpt = {}
        res = ag.delegate_coding_task(
            task_id="t-h1",
            instruction="Implement feature X",
            checkpoint=ckpt,
            expected_model="Gemini 4 Hydrogen Medium",
        )
        self.assertTrue(res["ok"])
        driver.list_windows.assert_called_once_with(app="Antigravity")
        driver.snapshot.assert_called_once_with(app="Antigravity", window_id="w-9001")
        driver.click_ref.assert_not_called()
        driver.expand_ref.assert_not_called()
        driver.select_ref.assert_not_called()
        fake_uia.focus_composer.assert_called_once()

    def test_different_model_selected_fails_before_typing(self):
        driver = MagicMock()
        driver.list_windows.return_value = {"ok": True, "windows": [{"id": "w-9001", "hwnd": 9001, "pid": 4321}]}
        driver.snapshot.return_value = {
            "ok": True,
            "app": "Antigravity",
            "window_id": "w-9001",
            "elements": [
                {"ref": "e2", "role": "menubutton", "name": "Model", "value": "Gemini 4 Carbon Medium"},
            ],
            "raw_tree": None,
        }
        ag, fake_uia = self._make_delegate(driver)
        res = ag.delegate_coding_task(
            task_id="t-h2",
            instruction="Implement feature X",
            expected_model="Gemini 4 Hydrogen Medium",
        )
        self.assertFalse(res["ok"])
        self.assertEqual(res["status"], "unexpected_antigravity_model")
        self.assertEqual(res["selected_model"], "Gemini 4 Carbon Medium")
        fake_uia.focus_composer.assert_not_called()
        driver.click_ref.assert_not_called()
        driver.select_ref.assert_not_called()

    def test_selector_missing_or_ambiguous_fails_before_typing(self):
        driver = MagicMock()
        driver.list_windows.return_value = {"ok": True, "windows": [{"id": "w-9001", "hwnd": 9001, "pid": 4321}]}
        driver.snapshot.return_value = {
            "ok": True,
            "app": "Antigravity",
            "window_id": "w-9001",
            "elements": [{"ref": "e1", "role": "button", "name": "Orchestrator New"}],
            "raw_tree": None,
        }
        ag, fake_uia = self._make_delegate(driver)
        res_missing = ag.delegate_coding_task(
            task_id="t-h3",
            instruction="Implement feature X",
            expected_model="Gemini 4 Hydrogen Medium",
        )
        self.assertFalse(res_missing["ok"])
        self.assertEqual(res_missing["status"], "model_selector_not_found")
        fake_uia.focus_composer.assert_not_called()

        # Ambiguous selector
        driver.snapshot.return_value = {
            "ok": True,
            "app": "Antigravity",
            "window_id": "w-9001",
            "elements": [
                {"ref": "e2", "role": "menubutton", "name": "Model", "value": "Gemini 4 Hydrogen Medium"},
                {"ref": "e3", "role": "menubutton", "name": "Secondary Model", "value": "Gemini 4 Hydrogen Medium"},
            ],
            "raw_tree": None,
        }
        res_ambig = ag.delegate_coding_task(
            task_id="t-h4",
            instruction="Implement feature X",
            expected_model="Gemini 4 Hydrogen Medium",
        )
        self.assertFalse(res_ambig["ok"])
        self.assertEqual(res_ambig["status"], "model_selector_ambiguous")
        fake_uia.focus_composer.assert_not_called()

    def test_snapshot_failure_fails_before_typing(self):
        driver = MagicMock()
        driver.list_windows.return_value = {"ok": True, "windows": [{"id": "w-9001", "hwnd": 9001, "pid": 4321}]}
        driver.snapshot.return_value = {"ok": False, "status": "agent_desktop_snapshot_failed"}
        ag, fake_uia = self._make_delegate(driver)
        res = ag.delegate_coding_task(
            task_id="t-h5",
            instruction="Implement feature X",
            expected_model="Gemini 4 Hydrogen Medium",
        )
        self.assertFalse(res["ok"])
        self.assertEqual(res["status"], "agent_desktop_snapshot_failed")
        fake_uia.focus_composer.assert_not_called()

    def test_expected_model_none_preserves_existing_behavior_and_hash(self):
        import hashlib

        driver = MagicMock()
        ag, fake_uia = self._make_delegate(driver)
        ckpt = {}
        instruction = "Implement feature X"
        expected_hash = hashlib.sha256(instruction.encode("utf-8")).hexdigest()
        res = ag.delegate_coding_task(
            task_id="t-h6",
            instruction=instruction,
            checkpoint=ckpt,
        )
        self.assertTrue(res["ok"])
        self.assertIn(expected_hash, ckpt["antigravity_delegations"])
        driver.list_windows.assert_not_called()
        driver.snapshot.assert_not_called()
        fake_uia.focus_composer.assert_called_once()

    def test_live_accessible_name_prefix_hydrogen_passes_and_carbon_fails(self):
        driver = MagicMock()
        driver.list_windows.return_value = {"ok": True, "windows": [{"id": "w-9001", "hwnd": 9001, "pid": 4321}]}
        driver.snapshot.return_value = {
            "ok": True,
            "app": "Antigravity",
            "window_id": "w-9001",
            "elements": [
                {"ref": "e1", "role": "button", "name": "Orchestrator New"},
                {"ref": "e2", "role": "menubutton", "name": "Select model, current: Gemini 4 Hydrogen Medium"},
            ],
            "raw_tree": None,
        }
        ag, fake_uia = self._make_delegate(driver)
        res_ok = ag.delegate_coding_task(
            task_id="t-live-prefix-ok",
            instruction="Implement feature X",
            checkpoint={},
            expected_model="Gemini 4 Hydrogen Medium",
        )
        self.assertTrue(res_ok["ok"])
        driver.click_ref.assert_not_called()
        fake_uia.focus_composer.assert_called_once()

        # Carbon mismatch with exact live prefix
        driver.snapshot.return_value = {
            "ok": True,
            "app": "Antigravity",
            "window_id": "w-9001",
            "elements": [
                {"ref": "e2", "role": "menubutton", "name": "Select model, current: Gemini 4 Carbon Medium"},
            ],
            "raw_tree": None,
        }
        ag2, fake_uia2 = self._make_delegate(driver)
        res_bad = ag2.delegate_coding_task(
            task_id="t-live-prefix-bad",
            instruction="Implement feature X",
            checkpoint={},
            expected_model="Gemini 4 Hydrogen Medium",
        )
        self.assertFalse(res_bad["ok"])
        self.assertEqual(res_bad["status"], "unexpected_antigravity_model")
        self.assertEqual(res_bad["selected_model"], "Gemini 4 Carbon Medium")
        fake_uia2.focus_composer.assert_not_called()

    def test_window_identity_pid_and_hwnd_strict_verification(self):
        # 1. Correct PID + wrong explicit HWND -> fail closed
        driver = MagicMock()
        driver.list_windows.return_value = {"ok": True, "windows": [{"id": "w-9999", "hwnd": 9999, "pid": 4321}]}
        ag, fake_uia = self._make_delegate(driver)
        res_wrong_hwnd = ag.delegate_coding_task(
            task_id="t-id-1",
            instruction="Implement feature X",
            expected_model="Gemini 4 Hydrogen Medium",
        )
        self.assertFalse(res_wrong_hwnd["ok"])
        self.assertEqual(res_wrong_hwnd["status"], "antigravity_window_identity_mismatch")
        driver.snapshot.assert_not_called()
        fake_uia.focus_composer.assert_not_called()

        # 2. Opaque/unmapped/inferred non-canonical IDs and invalid explicit HWNDs fail closed
        for bad_record in (
            {"window_id": "w-9001", "pid": 4321},
            {"id": "hwnd:9001", "pid": 4321},
            {"id": "9001", "pid": 4321},
            {"id": "w1", "pid": 4321},
            {"id": "w-0", "pid": 4321},
            {"id": "w--9001", "pid": 4321},
            {"id": "w-9001", "hwnd": True, "pid": 4321},
            {"id": "w-9001", "hwnd": 0, "pid": 4321},
            {"id": "w-9001", "hwnd": -9001, "pid": 4321},
            {"id": "w-9001", "hwnd": "abc", "pid": 4321},
        ):
            driver.list_windows.return_value = {"ok": True, "windows": [bad_record]}
            res_bad = ag.delegate_coding_task(
                task_id="t-id-missing-hwnd",
                instruction="Implement feature X",
                expected_model="Gemini 4 Hydrogen Medium",
            )
            self.assertFalse(res_bad["ok"], f"Expected failure for {bad_record}")
            self.assertEqual(res_bad["status"], "antigravity_window_identity_mismatch")
        driver.snapshot.assert_not_called()

        # 3. Multiple same-PID windows with one exact explicit HWND match -> resolves only that window
        driver.list_windows.return_value = {
            "ok": True,
            "windows": [
                {"id": "w-9002", "hwnd": 9002, "pid": 4321},
                {"id": "w-9001", "hwnd": 9001, "pid": 4321},
            ],
        }
        driver.snapshot.return_value = {
            "ok": True,
            "app": "Antigravity",
            "window_id": "w-9001",
            "elements": [
                {"ref": "e2", "role": "menubutton", "name": "Select model, current: Gemini 4 Hydrogen Medium"},
            ],
            "raw_tree": None,
        }
        ag3, fake_uia3 = self._make_delegate(driver)
        res_multi_ok = ag3.delegate_coding_task(
            task_id="t-id-3",
            instruction="Implement feature X",
            expected_model="Gemini 4 Hydrogen Medium",
        )
        self.assertTrue(res_multi_ok["ok"])
        driver.snapshot.assert_called_once_with(app="Antigravity", window_id="w-9001")

        # 4. Multiple same-PID windows without an exact match -> fail closed
        driver.list_windows.return_value = {
            "ok": True,
            "windows": [
                {"id": "w-9002", "hwnd": 9002, "pid": 4321},
                {"id": "w-9003", "hwnd": 9003, "pid": 4321},
            ],
        }
        ag4, fake_uia4 = self._make_delegate(driver)
        res_multi_bad = ag4.delegate_coding_task(
            task_id="t-id-4",
            instruction="Implement feature X",
            expected_model="Gemini 4 Hydrogen Medium",
        )
        self.assertFalse(res_multi_bad["ok"])
        self.assertEqual(res_multi_bad["status"], "antigravity_window_identity_mismatch")
        fake_uia4.focus_composer.assert_not_called()

        # 5. Snapshot reports a different window_id -> fail closed
        driver.list_windows.return_value = {"ok": True, "windows": [{"id": "w-9001", "hwnd": 9001, "pid": 4321}]}
        driver.snapshot.return_value = {
            "ok": True,
            "app": "Antigravity",
            "window_id": "w-9999",
            "elements": [
                {"ref": "e2", "role": "menubutton", "name": "Select model, current: Gemini 4 Hydrogen Medium"},
            ],
            "raw_tree": None,
        }
        ag5, fake_uia5 = self._make_delegate(driver)
        res_snap_mismatch = ag5.delegate_coding_task(
            task_id="t-id-5",
            instruction="Implement feature X",
            expected_model="Gemini 4 Hydrogen Medium",
        )
        self.assertFalse(res_snap_mismatch["ok"])
        self.assertEqual(res_snap_mismatch["status"], "antigravity_snapshot_window_mismatch")
        fake_uia5.focus_composer.assert_not_called()

    def test_universal_ui_controller_and_parallel_routes_enforce_hydrogen(self):
        mock_ag = MagicMock()
        mock_ag.delegate_coding_task.return_value = {"ok": True, "report": "Done", "files_modified": []}
        ctrl = aed.UniversalUIController(
            antigravity_delegate=mock_ag,
            agent_desktop_driver=MagicMock(),
            interactive_checker=lambda: {"ok": True, "status": "interactive_desktop_ready"},
        )
        res = ctrl.interact_prompt(task_id="t-uic-1", application="Antigravity", prompt="Implement X")
        self.assertTrue(res["ok"])
        self.assertEqual(
            mock_ag.delegate_coding_task.call_args.kwargs.get("expected_model"),
            "Gemini 4 Hydrogen Medium",
        )

        # Parallel Antigravity implementation route via run_multi_app_workflow -> _ui.interact_prompt
        mock_ag2 = MagicMock()
        mock_ag2.delegate_coding_task.return_value = {"ok": True, "report": "Done", "files_modified": []}
        mock_cg = MagicMock()
        mock_cg.submit_and_read.return_value = {"ok": True, "tabId": 10, "response": "Plan"}
        ctrl2 = aed.UniversalUIController(
            chatgpt_delegate=mock_cg,
            antigravity_delegate=mock_ag2,
            agent_desktop_driver=MagicMock(),
            interactive_checker=lambda: {"ok": True, "status": "interactive_desktop_ready"},
        )
        orch = aed.AutonomousEngineeringOrchestrator(
            task_store=MagicMock(),
            chatgpt_delegate=mock_cg,
            antigravity_delegate=mock_ag2,
            ui_controller=ctrl2,
            workspace_root=BASE_DIR,
        )
        orch.run_multi_app_workflow(
            objective="Implement feature X",
            needs_implementation=True,
            inspect_intellij=False,
            max_workers=1,
        )
        self.assertTrue(mock_ag2.delegate_coding_task.called)
        self.assertEqual(
            mock_ag2.delegate_coding_task.call_args.kwargs.get("expected_model"),
            "Gemini 4 Hydrogen Medium",
        )

    def test_snapshot_app_mismatch_fails_closed_before_composer_interaction(self):
        driver = MagicMock()
        driver.list_windows.return_value = {"ok": True, "windows": [{"id": "w-9001", "hwnd": 9001, "pid": 4321}]}
        driver.snapshot.return_value = {
            "ok": True,
            "app": "Chrome",
            "window_id": "w-9001",
            "elements": [
                {"ref": "e2", "role": "menubutton", "name": "Select model, current: Gemini 4 Hydrogen Medium"},
            ],
            "raw_tree": None,
        }
        ag, fake_uia = self._make_delegate(driver)
        ag._execute = MagicMock(wraps=ag._execute)
        res = ag.delegate_coding_task(
            task_id="t-snap-app-mismatch",
            instruction="Implement feature X",
            expected_model="Gemini 4 Hydrogen Medium",
        )
        self.assertFalse(res["ok"])
        self.assertEqual(res["status"], "antigravity_snapshot_app_mismatch")
        fake_uia.focus_composer.assert_not_called()
        fake_uia.submit_composer.assert_not_called()
        ag._execute.assert_not_called()

    def test_upstream_producer_canonical_id_and_mismatch_handling(self):
        driver = MagicMock()
        # Upstream vercel-labs/agent-desktop WindowInfo shape (no explicit hwnd field)
        driver.list_windows.return_value = {
            "ok": True,
            "windows": [
                {
                    "id": "w-9001",
                    "app_name": "Antigravity",
                    "title": "AIForge Studio - Antigravity",
                    "pid": 4321,
                    "process_instance": "Antigravity.exe",
                }
            ],
        }
        driver.snapshot.return_value = {
            "ok": True,
            "app": "Antigravity",
            "window_id": "w-9001",
            "elements": [
                {"ref": "e2", "role": "menubutton", "name": "Select model, current: Gemini 4 Hydrogen Medium"},
            ],
            "raw_tree": None,
        }
        ag, fake_uia = self._make_delegate(driver)
        res_ok = ag.delegate_coding_task(
            task_id="t-upstream-ok",
            instruction="Implement feature X",
            checkpoint={},
            expected_model="Gemini 4 Hydrogen Medium",
        )
        self.assertTrue(res_ok["ok"])
        driver.snapshot.assert_called_once_with(app="Antigravity", window_id="w-9001")
        fake_uia.focus_composer.assert_called_once()

        # Incorrect HWND encoded in canonical id -> fail closed before composer focus
        driver.list_windows.return_value = {
            "ok": True,
            "windows": [
                {
                    "id": "w-9999",
                    "app_name": "Antigravity",
                    "title": "AIForge Studio - Antigravity",
                    "pid": 4321,
                    "process_instance": "Antigravity.exe",
                }
            ],
        }
        ag2, fake_uia2 = self._make_delegate(driver)
        res_wrong = ag2.delegate_coding_task(
            task_id="t-upstream-wrong",
            instruction="Implement feature X",
            checkpoint={},
            expected_model="Gemini 4 Hydrogen Medium",
        )
        self.assertFalse(res_wrong["ok"])
        self.assertEqual(res_wrong["status"], "antigravity_window_identity_mismatch")
        fake_uia2.focus_composer.assert_not_called()

    def test_fail_closed_snapshot_identity_with_nested_producer_schema(self):
        from agent_desktop_driver import AgentDesktopDriver

        # 1. Valid nested producer response (data.app="Antigravity.exe", data.window.id="w-9001", no snapshot pid/process_instance)
        def _ok_runner(cmd, params):
            if cmd == "list-windows":
                return {
                    "ok": True,
                    "data": {
                        "windows": [
                            {
                                "id": "w-9001",
                                "app_name": "Antigravity",
                                "title": "AIForge Studio",
                                "pid": 4321,
                                "process_instance": "Antigravity.exe",
                            }
                        ]
                    },
                }
            if cmd == "snapshot":
                return {
                    "ok": True,
                    "data": {
                        "snapshot_id": "s-1",
                        "app": "Antigravity.exe",
                        "window": {"id": "w-9001", "title": "AIForge Studio"},
                        "tree": {
                            "role": "window",
                            "name": "Antigravity",
                            "children": [
                                {"role": "menubutton", "name": "Select model, current: Gemini 4 Hydrogen Medium", "ref_id": "@s-1:e1"},
                            ],
                        },
                    },
                }
            raise AssertionError(f"Unexpected command: {cmd}")

        real_driver = AgentDesktopDriver(runner=_ok_runner)
        ag_ok, fake_uia_ok = self._make_delegate(real_driver)
        res_ok = ag_ok.delegate_coding_task(
            task_id="t-nested-ok",
            instruction="Implement feature X",
            checkpoint={},
            expected_model="Gemini 4 Hydrogen Medium",
        )
        self.assertTrue(res_ok["ok"])
        fake_uia_ok.focus_composer.assert_called_once()

        # 2. Nested data.window.id mismatch -> fail closed before composer focus/typing/submission
        def _mismatch_wid_runner(cmd, params):
            if cmd == "list-windows":
                return {"ok": True, "data": {"windows": [{"id": "w-9001", "pid": 4321}]}}
            return {
                "ok": True,
                "data": {
                    "snapshot_id": "s-2",
                    "app": "Antigravity.exe",
                    "window": {"id": "w-9999"},
                    "tree": {"role": "menubutton", "name": "Select model, current: Gemini 4 Hydrogen Medium"},
                },
            }

        ag_bad_wid, fake_uia_bad_wid = self._make_delegate(AgentDesktopDriver(runner=_mismatch_wid_runner))
        ag_bad_wid._execute = MagicMock(wraps=ag_bad_wid._execute)
        res_bad_wid = ag_bad_wid.delegate_coding_task(
            task_id="t-nested-bad-wid",
            instruction="Implement feature X",
            expected_model="Gemini 4 Hydrogen Medium",
        )
        self.assertFalse(res_bad_wid["ok"])
        self.assertEqual(res_bad_wid["status"], "antigravity_snapshot_window_mismatch")
        fake_uia_bad_wid.focus_composer.assert_not_called()
        fake_uia_bad_wid.submit_composer.assert_not_called()
        ag_bad_wid._execute.assert_not_called()

        # 3. Missing snapshot window_id -> fail closed
        mock_driver = MagicMock()
        mock_driver.list_windows.return_value = {"ok": True, "windows": [{"id": "w-9001", "hwnd": 9001, "pid": 4321}]}
        mock_driver.snapshot.return_value = {
            "ok": True,
            "app": "Antigravity.exe",
            "window_id": None,
            "elements": [{"ref": "e1", "role": "menubutton", "name": "Select model, current: Gemini 4 Hydrogen Medium"}],
            "raw_tree": None,
        }
        ag_no_wid, fake_uia_no_wid = self._make_delegate(mock_driver)
        ag_no_wid._execute = MagicMock(wraps=ag_no_wid._execute)
        res_no_wid = ag_no_wid.delegate_coding_task(
            task_id="t-missing-wid",
            instruction="Implement feature X",
            expected_model="Gemini 4 Hydrogen Medium",
        )
        self.assertFalse(res_no_wid["ok"])
        self.assertEqual(res_no_wid["status"], "antigravity_snapshot_window_mismatch")
        fake_uia_no_wid.focus_composer.assert_not_called()
        fake_uia_no_wid.submit_composer.assert_not_called()
        ag_no_wid._execute.assert_not_called()

        # 4. Missing snapshot app -> fail closed
        mock_driver.snapshot.return_value = {
            "ok": True,
            "app": "",
            "window_id": "w-9001",
            "elements": [{"ref": "e1", "role": "menubutton", "name": "Select model, current: Gemini 4 Hydrogen Medium"}],
            "raw_tree": None,
        }
        ag_no_app, fake_uia_no_app = self._make_delegate(mock_driver)
        ag_no_app._execute = MagicMock(wraps=ag_no_app._execute)
        res_no_app = ag_no_app.delegate_coding_task(
            task_id="t-missing-app",
            instruction="Implement feature X",
            expected_model="Gemini 4 Hydrogen Medium",
        )
        self.assertFalse(res_no_app["ok"])
        self.assertEqual(res_no_app["status"], "antigravity_snapshot_app_mismatch")
        fake_uia_no_app.focus_composer.assert_not_called()
        fake_uia_no_app.submit_composer.assert_not_called()
        ag_no_app._execute.assert_not_called()


if __name__ == "__main__":
    unittest.main()
