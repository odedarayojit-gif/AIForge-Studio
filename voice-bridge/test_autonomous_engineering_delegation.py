"""Focused regression tests for AIForge Autonomous Engineering Delegation System.

Covers all 8 required verification areas:
1. Launching and reusing the real Chrome profile (never Playwright).
2. ChatGPT prompt submission and response collection through browser UI ops.
3. Antigravity task delegation and completion collection.
4. Duplicate submission prevention (single-submit idempotency).
5. Browser tab ownership and task isolation (concurrent tasks).
6. Terminal execution and test-result collection (plus safety guards).
7. Recovery from browser/UI failures and iterative test-failure fix loop.
8. Waiting safely for user authentication or security challenges (CAPTCHA/MFA/Login).
"""

from __future__ import annotations

from types import SimpleNamespace
import os
import sys
import tempfile
import threading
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
import browser_bridge_manager
import connected_browser_control
import task_state
import voice_bridge_v2


class TestAutonomousEngineeringDelegation(unittest.TestCase):
    """Regression suite for Autonomous Engineering Delegation System."""

    def test_01_launch_and_reuse_real_chrome_profile(self):
        """When extension is disconnected, launches real Google Chrome (never Playwright) and reuses tab."""
        calls = []
        list_call_count = [0]

        def mock_browser(browser, op, args=None, timeout_seconds=30):
            calls.append((browser, op, args))
            if op == "LIST_TABS":
                list_call_count[0] += 1
                if list_call_count[0] == 1:
                    return {"ok": False, "status": "browser_not_connected"}
                return {
                    "ok": True,
                    "status": "tabs_listed",
                    "tabs": [{"tabId": 101, "title": "ChatGPT", "url": "https://chatgpt.com/"}],
                }
            if op == "OPEN_TAB":
                return {"ok": True, "status": "tab_opened", "tabId": 101}
            if op == "FOCUS_TAB":
                return {"ok": True, "status": "tab_focused", "tabId": 101}
            if op == "READ_PAGE_CONTENT":
                if not any(c[1] == "CLICK" for c in calls):
                    return {
                        "ok": True,
                        "captchaDetected": False,
                        "loginRequired": False,
                        "mfaRequired": False,
                        "chatgpt": {
                            "isGenerating": False,
                            "userMessageCount": 1,
                            "assistantMessageCount": 1,
                            "latestAssistantMessage": "Prior answer",
                        },
                    }
                return {
                    "ok": True,
                    "captchaDetected": False,
                    "loginRequired": False,
                    "mfaRequired": False,
                    "chatgpt": {
                        "isGenerating": False,
                        "userMessageCount": 2,
                        "assistantMessageCount": 2,
                        "latestAssistantMessage": "1. Fix bug in foo.py",
                    },
                }
            if op == "TYPE":
                return {"ok": True, "status": "text_entered", "characters": len(args.get("text", ""))}
            if op == "CLICK":
                return {"ok": True, "status": "click_dispatched"}
            return {"ok": False, "status": "unexpected"}

        launched_apps = []

        def mock_launch(app_name, transcript=""):
            launched_apps.append(app_name)
            return {"ok": True, "status": "launched", "app": app_name}

        registry = aed.BrowserTabOwnershipRegistry()
        delegate = aed.ChatGPTWebDelegate(
            browser_controller=mock_browser,
            app_launcher=mock_launch,
            tab_registry=registry,
            sleep_fn=lambda _: None,
        )

        res = delegate.submit_and_read(task_id="task-chrome-1", prompt="Analyze foo.py bug")
        self.assertTrue(res["ok"])
        self.assertEqual(res["status"], "response_collected")
        self.assertEqual(res["response"], "1. Fix bug in foo.py")
        self.assertEqual(launched_apps, ["Google Chrome"])
        self.assertEqual(res["tabId"], 101)

    def test_02_chatgpt_prompt_submission_and_response_collection(self):
        """Submits prompt once through ChatGPT web UI and waits while streaming finishes."""
        poll_step = [0]
        ops = []

        def mock_browser(browser, op, args=None, timeout_seconds=30):
            ops.append(op)
            if op == "LIST_TABS":
                return {"ok": True, "tabs": []}  # No ChatGPT tab open yet
            if op == "OPEN_TAB":
                return {"ok": True, "status": "tab_opened", "tabId": 202}
            if op == "FOCUS_TAB":
                return {"ok": True, "status": "tab_focused", "tabId": 202}
            if op == "TYPE":
                return {"ok": True, "status": "text_entered", "characters": len(args["text"])}
            if op == "CLICK":
                return {"ok": True, "status": "click_dispatched"}
            if op == "READ_PAGE_CONTENT":
                poll_step[0] += 1
                if poll_step[0] == 1:
                    return {
                        "ok": True,
                        "chatgpt": {"isGenerating": False, "userMessageCount": 0, "assistantMessageCount": 0, "latestAssistantMessage": ""},
                    }
                if poll_step[0] in (2, 3):
                    # Still streaming! Must wait without re-submitting
                    return {
                        "ok": True,
                        "chatgpt": {"isGenerating": True, "userMessageCount": 1, "assistantMessageCount": 0, "latestAssistantMessage": "Thinking..."},
                    }
                return {
                    "ok": True,
                    "chatgpt": {"isGenerating": False, "userMessageCount": 1, "assistantMessageCount": 1, "latestAssistantMessage": "Final ChatGPT architecture plan."},
                }
            return {"ok": False}

        delegate = aed.ChatGPTWebDelegate(
            browser_controller=mock_browser,
            tab_registry=aed.BrowserTabOwnershipRegistry(),
            sleep_fn=lambda _: None,
        )
        res = delegate.submit_and_read(task_id="task-cg-2", prompt="Design solution")
        self.assertTrue(res["ok"])
        self.assertEqual(res["response"], "Final ChatGPT architecture plan.")
        self.assertEqual(ops.count("TYPE"), 1)
        self.assertEqual(ops.count("CLICK"), 1)

    def test_03_antigravity_task_delegation_and_completion_collection(self):
        """Focuses Antigravity, dispatches coding task, collects completion report and modified files."""
        executed = []
        git_calls = [0]

        def mock_activate(**kwargs):
            return {
                "ok": True,
                "status": "activated",
                "hwnd": 5555,
                "pid": 888,
                "image": r"C:\Users\odeda\AppData\Local\Programs\antigravity\Antigravity.exe",
                "window_title": "Voice Bridge Application",
            }

        mock_uia = MagicMock()
        mock_uia.focus_composer.return_value = {"ok": True, "status": "composer_focused", "has_focus": True}
        mock_uia.verify_composer_focus.return_value = (True, "composer_focused")
        mock_uia.read_composer_text.side_effect = ["Implement new_fix.py", ""]
        mock_uia.submit_composer.return_value = {"ok": False, "status": "fallback_enter"}
        mock_uia.read_transcript_state.return_value = {"ok": True, "is_generating": False, "transcript_blocks": []}

        def mock_observe(**kwargs):
            return (
                {
                    "ok": True,
                    "active_hwnd": 5555,
                    "screen_width": 1920,
                    "screen_height": 1080,
                    "active_window_title": "Voice Bridge Application",
                    "active_pid": 888,
                    "active_image": r"C:\Users\odeda\AppData\Local\Programs\antigravity\Antigravity.exe",
                },
                b"fake_jpeg",
            )

        def mock_execute(action, **kwargs):
            executed.append((action, kwargs.get("text") or kwargs.get("key")))
            return {"ok": True, "status": "action_sent"}

        def mock_terminal(cmd, **kwargs):
            git_calls[0] += 1
            if git_calls[0] == 1:
                return {"ok": True, "stdout": " M existing.py\n"}
            return {"ok": True, "stdout": " M existing.py\n M voice-bridge/new_fix.py\n"}

        with tempfile.TemporaryDirectory() as tmpdir:
            ag = aed.AntigravityDelegate(
                window_activator=mock_activate,
                ui_adapter=mock_uia,
                screen_observer=mock_observe,
                desktop_executor=mock_execute,
                workspace_root=tmpdir,
                terminal_runner=mock_terminal,
                sleep_fn=lambda _: None,
            )
            res = ag.delegate_coding_task(
                task_id="task-ag-1",
                instruction="Implement new_fix.py",
                target_files=["voice-bridge/new_fix.py"],
                completion_reader=lambda: {"ok": True, "report": "Implemented new_fix.py cleanly."},
            )
            self.assertTrue(res["ok"])
            self.assertEqual(res["status"], "antigravity_completed")
            self.assertEqual(res["report"], "Implemented new_fix.py cleanly.")
            self.assertEqual(res["files_modified"], ["voice-bridge/new_fix.py"])
            self.assertEqual(executed[0][0], "type_text")
            self.assertEqual(executed[1], ("press_key", "enter"))

    def test_04_duplicate_submission_prevention(self):
        """Never re-submits the same prompt when response was delayed or already collected."""
        type_calls = [0]
        click_calls = [0]
        read_calls = [0]

        def mock_browser(browser, op, args=None, timeout_seconds=30):
            if op == "LIST_TABS":
                return {"ok": True, "tabs": [{"tabId": 303, "url": "https://chatgpt.com/"}]}
            if op == "OPEN_TAB":
                return {"ok": True, "status": "tab_opened", "tabId": 303}
            if op == "FOCUS_TAB":
                return {"ok": True}
            if op == "TYPE":
                type_calls[0] += 1
                return {"ok": True, "status": "text_entered", "characters": 10}
            if op == "CLICK":
                click_calls[0] += 1
                return {"ok": True}
            if op == "READ_PAGE_CONTENT":
                read_calls[0] += 1
                if read_calls[0] == 1:
                    return {"ok": True, "chatgpt": {"isGenerating": False, "userMessageCount": 0, "assistantMessageCount": 0, "latestAssistantMessage": ""}}
                if read_calls[0] <= 4:
                    # Delayed response on first attempt -> times out with awaiting_response
                    return {"ok": True, "chatgpt": {"isGenerating": True, "userMessageCount": 1, "assistantMessageCount": 0, "latestAssistantMessage": ""}}
                # Finished on second call!
                return {"ok": True, "chatgpt": {"isGenerating": False, "userMessageCount": 1, "assistantMessageCount": 1, "latestAssistantMessage": "Delayed answer arrived!"}}
            return {"ok": False}

        checkpoint = {}
        delegate = aed.ChatGPTWebDelegate(
            browser_controller=mock_browser,
            tab_registry=aed.BrowserTabOwnershipRegistry(),
            sleep_fn=lambda _: None,
        )

        # Simulate elapsed time > 1.0s during first poll so Call 1 hits response_pending
        fake_now = [0.0]

        def fake_monotonic():
            fake_now[0] += 0.6
            return fake_now[0]

        with unittest.mock.patch("autonomous_engineering_delegation.time.monotonic", side_effect=fake_monotonic):
            # Call 1: submits once, times out while generating -> response_pending
            res1 = delegate.submit_and_read(
                task_id="task-dup-1",
                prompt="Explain lock ordering",
                checkpoint=checkpoint,
                max_wait_seconds=1.0,
                poll_interval_seconds=0.01,
            )
        self.assertFalse(res1["ok"])
        self.assertEqual(res1["status"], "response_pending")
        self.assertEqual(type_calls[0], 1)
        self.assertEqual(click_calls[0], 1)

        # Call 2: retries same prompt -> MUST NOT paste or click Send again!
        res2 = delegate.submit_and_read(
            task_id="task-dup-1",
            prompt="Explain lock ordering",
            checkpoint=checkpoint,
            max_wait_seconds=2.0,
            poll_interval_seconds=0.01,
        )
        self.assertTrue(res2["ok"])
        self.assertTrue(res2["duplicate_prevented"])
        self.assertEqual(res2["response"], "Delayed answer arrived!")
        self.assertEqual(type_calls[0], 1, "Prompt must NEVER be typed a second time!")
        self.assertEqual(click_calls[0], 1, "Send must NEVER be clicked a second time!")

        # Call 3: already completed -> returns cached without touching browser!
        res3 = delegate.submit_and_read(
            task_id="task-dup-1",
            prompt="Explain lock ordering",
            checkpoint=checkpoint,
        )
        self.assertTrue(res3["ok"])
        self.assertEqual(res3["status"], "response_collected_cached")
        self.assertTrue(res3["duplicate_prevented"])
        self.assertEqual(type_calls[0], 1)
        self.assertEqual(click_calls[0], 1)

    def test_05_browser_tab_ownership_and_task_isolation(self):
        """Two concurrent tasks cannot control the same browser tab simultaneously."""
        registry = aed.BrowserTabOwnershipRegistry()

        c1 = registry.claim_tab(tab_id=501, task_id="task-A", worker_id="chatgpt")
        self.assertTrue(c1["ok"])

        # Task B tries to claim same tab 501 -> blocked!
        c2 = registry.claim_tab(tab_id=501, task_id="task-B", worker_id="chatgpt")
        self.assertFalse(c2["ok"])
        self.assertEqual(c2["status"], "tab_locked_by_other_task")
        self.assertEqual(c2["ownerTaskId"], "task-A")
        self.assertFalse(registry.verify_tab_access(501, "task-B"))
        self.assertTrue(registry.verify_tab_access(501, "task-A"))

        # Task B cannot release Task A's tab
        self.assertFalse(registry.release_tab(501, "task-B"))
        # Task A releases tab -> Task B can now claim it
        self.assertTrue(registry.release_tab(501, "task-A"))
        c3 = registry.claim_tab(tab_id=501, task_id="task-B", worker_id="chatgpt")
        self.assertTrue(c3["ok"])

    def test_06_terminal_execution_and_test_result_collection(self):
        """Executes terminal commands, parses test counts, blocks destructive commands, redacts secrets."""
        # 1. Destructive command blocked
        blocked = aed.run_terminal_command("git reset --hard HEAD")
        self.assertFalse(blocked["ok"])
        self.assertEqual(blocked["status"], "blocked_destructive_command")

        # 2. CWD outside workspace blocked
        outside = aed.run_terminal_command("echo hi", cwd="C:\\Windows", workspace_root=BASE_DIR)
        self.assertFalse(outside["ok"])
        self.assertEqual(outside["status"], "cwd_outside_workspace")

        # 3. Real command + unittest output parsing + secret redaction
        class FakeProc:
            returncode = 0
            stdout = "Ran 25 tests in 0.123s\n\nOK\nAuthorization: Bearer eyJhbGciOiJIUzI1NiJ9.secret\n"
            stderr = "OPENAI_API_KEY=sk-1234567890abcdef1234567890\n"

        res = aed.run_terminal_command(
            "python -m unittest",
            workspace_root=BASE_DIR,
            runner=lambda *a, **kw: FakeProc(),
        )
        self.assertTrue(res["ok"])
        self.assertEqual(res["test_summary"]["runner"], "unittest")
        self.assertEqual(res["test_summary"]["passed"], 25)
        self.assertEqual(res["test_summary"]["failed"], 0)
        self.assertNotIn("eyJhbGci", res["stdout"])
        self.assertNotIn("sk-123456", res["stderr"])
        self.assertIn("[REDACTED]", res["stdout"])

    def test_07_recovery_from_ui_failure_and_test_iteration_loop(self):
        """Full orchestrator recovers from failed test run via ChatGPT diagnosis + Antigravity fix."""
        term_runs = [0]

        def mock_terminal(cmd, **kwargs):
            term_runs[0] += 1
            if term_runs[0] == 1:
                return {
                    "ok": False,
                    "status": "command_failed",
                    "exit_code": 1,
                    "stdout": "Ran 10 tests in 0.5s\nFAILED (failures=1)",
                    "stderr": "AssertionError: expected 2 got 1",
                    "test_summary": {"runner": "unittest", "passed": 9, "failed": 1, "success": False},
                }
            return {
                "ok": True,
                "status": "command_succeeded",
                "exit_code": 0,
                "stdout": "Ran 10 tests in 0.4s\nOK",
                "stderr": "",
                "test_summary": {"runner": "unittest", "passed": 10, "failed": 0, "success": True},
            }

        mock_cg = MagicMock()
        mock_cg.submit_and_read.side_effect = [
            {"ok": True, "tabId": 701, "response": "Initial plan"},
            {"ok": True, "tabId": 701, "response": "Fix return value from 1 to 2"},
        ]
        mock_ag = MagicMock()
        mock_ag.delegate_coding_task.side_effect = [
            {"ok": True, "report": "Initial edit", "files_modified": ["app.py"]},
            {"ok": True, "report": "Applied fix", "files_modified": ["app.py"]},
        ]

        with tempfile.TemporaryDirectory() as tmpdir:
            store = task_state.TaskStateStore(Path(tmpdir) / "tasks.json")
            orch = aed.AutonomousEngineeringOrchestrator(
                task_store=store,
                chatgpt_delegate=mock_cg,
                antigravity_delegate=mock_ag,
                terminal_runner=mock_terminal,
                workspace_root=tmpdir,
            )
            result = orch.run_workflow(
                objective="Fix off-by-one in app.py",
                test_command="python -m unittest",
                target_files=["app.py"],
                max_fix_iterations=2,
            )
            self.assertTrue(result["ok"])
            self.assertEqual(result["status"], "completed")
            self.assertEqual(len(result["test_results"]), 2)
            self.assertEqual(result["files_modified"], ["app.py"])
            self.assertEqual(mock_cg.submit_and_read.call_count, 2)
            self.assertEqual(mock_ag.delegate_coding_task.call_count, 2)

    def test_08_wait_safely_for_auth_or_security_challenges(self):
        """Pauses with status='waiting_user' when CAPTCHA, MFA, or login is detected (never bypasses)."""
        for challenge_field in ("captchaDetected", "loginRequired", "mfaRequired"):
            with self.subTest(challenge=challenge_field):
                def mock_browser(browser, op, args=None, timeout_seconds=30):
                    if op == "LIST_TABS":
                        return {"ok": True, "tabs": [{"tabId": 801, "url": "https://chatgpt.com/"}]}
                    if op == "OPEN_TAB":
                        return {"ok": True, "status": "tab_opened", "tabId": 801}
                    if op == "FOCUS_TAB":
                        return {"ok": True}
                    if op == "READ_PAGE_CONTENT":
                        payload = {
                            "ok": True,
                            "captchaDetected": False,
                            "loginRequired": False,
                            "mfaRequired": False,
                            "chatgpt": {},
                        }
                        payload[challenge_field] = True
                        return payload
                    raise AssertionError(f"Must not dispatch {op} when {challenge_field} is True!")

                delegate = aed.ChatGPTWebDelegate(
                    browser_controller=mock_browser,
                    tab_registry=aed.BrowserTabOwnershipRegistry(),
                    sleep_fn=lambda _: None,
                )
                res = delegate.submit_and_read(task_id=f"task-{challenge_field}", prompt="Hello")
                self.assertFalse(res["ok"])
                self.assertEqual(res["status"], "waiting_user")
                self.assertEqual(res["reason"], "auth_or_security_challenge")

    def test_09_voice_bridge_and_extension_contract_wiring(self):
        """Verify voice_bridge_v2, connected_browser_control, and background.js expose new ops."""
        for op in ("LIST_TABS", "OPEN_TAB", "FOCUS_TAB", "READ_PAGE_CONTENT"):
            self.assertIn(op, connected_browser_control.ALLOWED_OPERATIONS)
            self.assertIn(op, browser_bridge_manager.ALLOWED_OPERATIONS)

        for tool_name in (
            "delegate_to_chatgpt_web",
            "delegate_to_antigravity",
            "run_terminal_verification",
            "run_autonomous_engineering_task",
        ):
            self.assertIn(tool_name, voice_bridge_v2.CONFIGURED_TOOL_DECLARATIONS)

        bg_js = (Path(BASE_DIR) / "browser-extension" / "background.js").read_text(encoding="utf-8")
        for marker in ("LIST_TABS", "OPEN_TAB", "FOCUS_TAB", "READ_PAGE_CONTENT", "text_entry_unverified", "captchaDetected"):
            self.assertIn(marker, bg_js)

    def test_10_rejection_of_unexpected_and_incorrectly_typed_arguments(self):
        """connected_browser_control rejects unexpected non-null keys and invalid argument types."""
        res_unexpected = connected_browser_control.control_connected_browser(
            "Chrome",
            "CLICK",
            {"text": "Send", "target": "wrong_key"},
        )
        self.assertFalse(res_unexpected["ok"])
        self.assertEqual(res_unexpected["status"], "unexpected_arguments")
        self.assertIn("target", res_unexpected["fields"])

        res_bad_tab = connected_browser_control.control_connected_browser(
            "Chrome",
            "CLICK",
            {"text": "Send", "tabId": "not_an_int"},
        )
        self.assertFalse(res_bad_tab["ok"])
        self.assertEqual(res_bad_tab["status"], "invalid_tab_id")

        res_bad_approval = connected_browser_control.control_connected_browser(
            "Chrome",
            "CLICK",
            {"text": "Send", "userApproved": "yes"},
        )
        self.assertFalse(res_bad_approval["ok"])
        self.assertEqual(res_bad_approval["status"], "invalid_approval_value")

    def test_11_resume_existing_task_with_already_typed_prompt_and_send_button(self):
        """Resuming existing task ID reuses already-typed prompt and clicks 'Send' without duplicate TYPE."""
        ops = []
        poll_count = [0]

        def mock_browser(browser, op, args=None, timeout_seconds=30):
            ops.append((op, args))
            if op == "LIST_TABS":
                return {"ok": True, "tabs": [{"tabId": 688382126, "url": "https://chatgpt.com/"}]}
            if op == "OPEN_TAB":
                return {"ok": True, "status": "tab_opened", "tabId": 688382126}
            if op == "FOCUS_TAB":
                return {"ok": True}
            if op == "READ_PAGE_CONTENT":
                poll_count[0] += 1
                if poll_count[0] == 1:
                    return {
                        "ok": True,
                        "chatgpt": {
                            "isGenerating": False,
                            "promptReady": True,
                            "sendButtonReady": True,
                            "currentPromptText": "Reply with exactly: AIForge LIVE UI TEST PASS",
                            "userMessageCount": 0,
                            "assistantMessageCount": 0,
                            "latestAssistantMessage": "",
                        },
                    }
                return {
                    "ok": True,
                    "chatgpt": {
                        "isGenerating": False,
                        "userMessageCount": 1,
                        "assistantMessageCount": 1,
                        "latestAssistantMessage": "AIForge LIVE UI TEST PASS",
                    },
                }
            if op == "CLICK":
                self.assertEqual(args.get("text"), "Send")
                self.assertTrue(args.get("userApproved"))
                return {"ok": True, "status": "click_dispatched", "target": "Send"}
            raise AssertionError(f"Unexpected op: {op}")

        delegate = aed.ChatGPTWebDelegate(
            browser_controller=mock_browser,
            tab_registry=aed.BrowserTabOwnershipRegistry(),
            sleep_fn=lambda _: None,
        )

        res_direct = delegate.submit_and_read(
            task_id="9495d3e25feb405f8ba9e5ef21bc2365",
            prompt="Reply with exactly: AIForge LIVE UI TEST PASS",
        )
        self.assertTrue(res_direct["ok"])
        self.assertEqual(res_direct["response"], "AIForge LIVE UI TEST PASS")
        self.assertFalse(any(op == "TYPE" for op, _ in ops), "Must not re-type already present prompt")
        self.assertEqual(sum(1 for op, _ in ops if op == "CLICK"), 1)

        with tempfile.TemporaryDirectory() as tmpdir:
            store = task_state.TaskStateStore(Path(tmpdir) / "tasks.json")
            store.start_task = MagicMock()
            mock_cg = MagicMock()
            mock_cg.submit_and_read.return_value = {"ok": True, "tabId": 688382126, "response": "AIForge LIVE UI TEST PASS"}
            orch = aed.AutonomousEngineeringOrchestrator(
                task_store=store,
                chatgpt_delegate=mock_cg,
                terminal_runner=lambda *a, **kw: {"ok": True, "exit_code": 0, "stdout": "OK", "stderr": ""},
                workspace_root=tmpdir,
            )
            res = orch.run_workflow(
                objective="Reply with exactly: AIForge LIVE UI TEST PASS",
                test_command="echo OK",
                needs_implementation=False,
                task_id="9495d3e25feb405f8ba9e5ef21bc2365",
            )
            self.assertTrue(res["ok"])
            self.assertEqual(res["task_id"], "9495d3e25feb405f8ba9e5ef21bc2365")
            store.start_task.assert_not_called()
            self.assertEqual(
                res["task_record"]["collected_outputs"]["chatgpt_plan"],
                "AIForge LIVE UI TEST PASS",
            )

    def test_12_approval_required_recovery_distinguished_from_malformed_args(self):
        """approval_required surfaces cleanly as waiting_user/approval_required, not argument error."""
        def mock_browser(browser, op, args=None, timeout_seconds=30):
            if op == "LIST_TABS":
                return {"ok": True, "tabs": [{"tabId": 901, "url": "https://chatgpt.com/"}]}
            if op == "OPEN_TAB":
                return {"ok": True, "status": "tab_opened", "tabId": 901}
            if op == "FOCUS_TAB":
                return {"ok": True}
            if op == "READ_PAGE_CONTENT":
                return {
                    "ok": True,
                    "chatgpt": {
                        "isGenerating": False,
                        "currentPromptText": "Test prompt",
                        "userMessageCount": 0,
                        "assistantMessageCount": 0,
                    },
                }
            if op == "CLICK":
                return {"ok": False, "status": "approval_required", "message": "Explicit user approval required."}
            return {"ok": False}

        delegate = aed.ChatGPTWebDelegate(
            browser_controller=mock_browser,
            tab_registry=aed.BrowserTabOwnershipRegistry(),
            sleep_fn=lambda _: None,
        )
        res = delegate.submit_and_read(task_id="task-appr-1", prompt="Test prompt")
        self.assertFalse(res["ok"])
        self.assertEqual(res["status"], "waiting_user")
        self.assertEqual(res["reason"], "approval_required")

    def test_13_background_js_send_button_and_prompt_selectors(self):
        """background.js supports ChatGPT 'Send' button, send-button testid, and Ask ChatGPT input."""
        bg_js = (Path(BASE_DIR) / "browser-extension" / "background.js").read_text(encoding="utf-8")
        for marker in (
            'button[aria-label="Send"]',
            "composer-submit-button",
            "currentPromptText",
            '[aria-label*="ChatGPT"]',
            "isSendAlias",
        ):
            self.assertIn(marker, bg_js)

    def test_14_run_terminal_command_timeout_and_exception(self):
        """run_terminal_command enforces bounded timeout with tree kill and catches runner errors."""
        with tempfile.TemporaryDirectory() as tmp:
            # 1. Real bounded timeout on a sleeping Python command
            res_timeout = aed.run_terminal_command(
                f'& "{sys.executable}" -c "import time; time.sleep(30)"',
                cwd=tmp,
                workspace_root=tmp,
                timeout_seconds=5,
            )
            self.assertFalse(res_timeout["ok"])
            self.assertEqual(res_timeout["status"], "command_timeout")
            self.assertEqual(res_timeout["exit_code"], -1)

            # 2. Successful completion
            res_ok = aed.run_terminal_command(
                f'& "{sys.executable}" -c "print(\'hello\')"',
                cwd=tmp,
                workspace_root=tmp,
                timeout_seconds=10,
            )
            self.assertTrue(res_ok["ok"])
            self.assertEqual(res_ok["status"], "command_succeeded")
            self.assertEqual(res_ok["exit_code"], 0)

            # 3. Runner exception handling
            def _boom(*_a, **_kw):
                raise OSError("spawn failed")

            res_err = aed.run_terminal_command(
                "echo hi",
                cwd=tmp,
                workspace_root=tmp,
                runner=_boom,
            )
            self.assertFalse(res_err["ok"])
            self.assertEqual(res_err["status"], "command_error")
            self.assertEqual(res_err["exit_code"], -1)

    def test_15_apply_guarded_batch_proposal_routes_to_backend_and_fences_lease(self):
        """AutonomousEngineeringOrchestrator routes structured multi-file edits to /apply-guarded-batch."""
        mock_store = MagicMock()
        mock_store.worker_heartbeat.return_value = {"ok": True, "status": "lease_renewed"}
        orch = aed.AutonomousEngineeringOrchestrator(task_store=mock_store)

        # 1. Missing expectedCurrentHash fails closed before calling backend
        bad = orch.apply_guarded_batch_proposal(
            project_id=10,
            task_id="t-49b",
            worker_id="w-49b",
            edits=[{"relativeFilePath": "src/a.py", "newContent": "x = 1", "expectedCurrentHash": "short"}],
            request_fn=MagicMock(),
        )
        self.assertFalse(bad["ok"])
        self.assertEqual(bad["status"], "invalid_edit_item")

        # 2. Valid proposal routes to /api/v1/code-agent/apply-guarded-batch
        captured = {}

        def _fake_request(endpoint, payload):
            captured["endpoint"] = endpoint
            captured["payload"] = payload
            return {"ok": True, "status": "batch_applied", "files": [{"canonicalPath": "src/a.py"}]}

        ok_res = orch.apply_guarded_batch_proposal(
            project_id=10,
            task_id="t-49b",
            worker_id="w-49b",
            idempotency_key="idem-49b",
            edits=[{"relativeFilePath": "src/a.py", "newContent": "x = 2", "expectedCurrentHash": "a" * 64}],
            request_fn=_fake_request,
        )
        self.assertTrue(ok_res["ok"])
        self.assertEqual(captured["endpoint"], "/api/v1/code-agent/apply-guarded-batch")
        self.assertEqual(captured["payload"]["taskId"], "t-49b")
        self.assertEqual(captured["payload"]["workerId"], "w-49b")
        self.assertEqual(captured["payload"]["idempotencyKey"], "idem-49b")

        # 3. Lease failure raises StaleWorkerLeaseError
        with self.assertRaises(aed.StaleWorkerLeaseError):
            orch.apply_guarded_batch_proposal(
                project_id=10,
                task_id="t-49b",
                worker_id="w-49b",
                edits=[{"relativeFilePath": "src/a.py", "newContent": "x = 3", "expectedCurrentHash": "a" * 64}],
                request_fn=lambda _ep, _pl: {"ok": False, "status": "lease_not_owned"},
            )

    def test_16_unified_context_freshness_evidence_separation_and_diagnosis_stage(self):
        """Step 49C: IntelliJ dirty/stale/cross-project rejection, evidence vs hypothesis, and read-only diagnosis."""
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp).resolve()
            sample = root / "src" / "app.py"
            sample.parent.mkdir(parents=True, exist_ok=True)
            sample.write_text("def run():\n    return 1\n", encoding="utf-8")
            disk_hash = "d" * 64

            mock_store = MagicMock()
            mock_store.worker_heartbeat.return_value = {"ok": True, "status": "lease_renewed"}
            mock_store.worker_save_plan.return_value = {"ok": True, "status": "execution_plan_saved"}
            mock_store.worker_save_checkpoint.return_value = {"ok": True, "status": "saved"}
            mock_store.worker_record_action.return_value = {"ok": True, "status": "action_recorded"}
            orch = aed.AutonomousEngineeringOrchestrator(task_store=mock_store, workspace_root=root)

            def _ok_ctx(_ep, _pl):
                return {
                    "ok": True,
                    "projectId": 1,
                    "canonicalWorkspaceRoot": str(root),
                    "prioritizedFiles": [{"relativePath": "src/app.py", "sha256": disk_hash}],
                    "confirmedDependencies": {"src/app.py": ["src/helper.py"]},
                }

            # 1. Dirty IntelliJ active document fails closed
            dirty = orch.collect_unified_project_context(
                project_id=1,
                objective="Diagnose",
                context_request_fn=_ok_ctx,
                intellij_context_fn=lambda: {"ok": True, "dirty": True, "projectPath": str(root)},
            )
            self.assertFalse(dirty["ok"])
            self.assertEqual(dirty["status"], "editor_dirty")

            # 2. Stale IntelliJ hash fails closed
            stale = orch.collect_unified_project_context(
                project_id=1,
                objective="Diagnose",
                context_request_fn=_ok_ctx,
                intellij_context_fn=lambda: {
                    "ok": True,
                    "dirty": False,
                    "projectPath": str(root),
                    "relativeFilePath": "src/app.py",
                    "contentHash": "0" * 64,
                },
            )
            self.assertFalse(stale["ok"])
            self.assertEqual(stale["status"], "stale_intellij_context")

            # 3. Cross-project IntelliJ context fails closed
            other_dir = Path(tmp) / "other_repo"
            other_dir.mkdir(exist_ok=True)
            cross = orch.collect_unified_project_context(
                project_id=1,
                objective="Diagnose",
                context_request_fn=_ok_ctx,
                intellij_context_fn=lambda: {"ok": True, "dirty": False, "projectPath": str(other_dir)},
            )
            self.assertFalse(cross["ok"])
            self.assertEqual(cross["status"], "cross_project_context_rejected")

            # 4. Diagnosis stage with unavailable IntelliJ represents it explicitly, separates evidence/hypotheses, and does not modify disk
            res = orch.run_evidence_diagnosis_stage(
                project_id=1,
                task_id="t-49c",
                worker_id="w-49c",
                objective="Fix failing test",
                failure_output='File "src/app.py", line 2\nFAILED test_app (1 failed)',
                target_files=["src/app.py", "src/extra.py"],
                ai_hypotheses=[{"cause": "Missing return guard", "confidence": 0.7, "supporting_evidence_ids": ["ev-1"]}],
                context_request_fn=_ok_ctx,
                intellij_context_fn=lambda: {"ok": False, "status": "intellij_unavailable"},
            )
            self.assertTrue(res["ok"])
            diag = res["diagnosis"]
            self.assertGreaterEqual(len(diag["confirmed_evidence"]), 1)
            self.assertEqual(diag["confirmed_evidence"][0]["file_hash"], disk_hash)
            self.assertEqual(diag["hypotheses"][0]["status"], "hypothesis")
            self.assertFalse(diag["hypotheses"][0]["promoted_to_confirmed"])
            self.assertIn("src/app.py", diag["dependency_impact"]["confirmed_dependencies"])
            self.assertEqual(diag["dependency_impact"]["inferred_relationships"][0]["file"], "src/extra.py")
            self.assertFalse(res["unified_context"]["intellijContext"]["available"])
            mock_store.worker_save_plan.assert_called_once()
            mock_store.worker_save_checkpoint.assert_called_once()
            self.assertEqual(sample.read_text(encoding="utf-8"), "def run():\n    return 1\n")

            # 5. Worker lease loss during context collection raises StaleWorkerLeaseError
            mock_store.worker_heartbeat.return_value = {"ok": False, "status": "lease_not_owned"}
            with self.assertRaises(aed.StaleWorkerLeaseError):
                orch.run_evidence_diagnosis_stage(
                    project_id=1,
                    task_id="t-49c",
                    worker_id="w-49c",
                    objective="Fix failing test",
                    context_request_fn=_ok_ctx,
                )

    def test_17_classify_validation_failure_categories_and_secret_redaction(self):
        cases = [
            ({"ok": False, "status": "timeout", "stderr": "Command timed out after 120s"}, "timeout", False, False),
            ({"ok": False, "status": "failed", "exit_code": 1, "stderr": "401 Unauthorized Bearer secret.jwt.token"}, "authentication_failure", False, True),
            ({"ok": False, "status": "failed", "exit_code": 1, "stderr": "ModuleNotFoundError: No module named 'foo'"}, "dependency_failure", False, True),
            ({"ok": False, "status": "failed", "exit_code": 1, "stderr": "Address already in use: port 8081"}, "environment_failure", False, False),
            ({"ok": False, "status": "failed", "exit_code": 1, "stdout": "Ran 3 tests in 0.1s\nFAILED (failures=1)\nAssertionError: 1 != 2"}, "code_failure", True, False),
            ({"ok": False, "status": "failed", "exit_code": 1, "stderr": "Unexpected exit code 1"}, "validation_inconclusive", False, False),
        ]
        for res, expected_cat, expected_retry, expected_user in cases:
            out = aed.classify_validation_failure(res)
            self.assertEqual(out["category"], expected_cat)
            self.assertEqual(out["retryable_with_code_edit"], expected_retry)
            self.assertEqual(out["requires_user_intervention"], expected_user)
            self.assertNotIn("secret.jwt.token", out["summary"])

    def test_18_guarded_engineering_workflow_end_to_end_and_bounded_correction(self):
        import hashlib
        import tempfile
        from pathlib import Path

        with tempfile.TemporaryDirectory() as td:
            root = Path(td)
            src = root / "src"
            src.mkdir()
            app = src / "app.py"
            app.write_text("def add(a, b):\n    return a - b\n", encoding="utf-8")

            mock_store = MagicMock()
            mock_store.worker_heartbeat.return_value = {"ok": True}
            mock_store.worker_save_plan.return_value = {"ok": True}
            mock_store.worker_save_checkpoint.return_value = {"ok": True}
            mock_store.worker_finish_task.return_value = {"ok": True}
            mock_store.worker_set_status.return_value = {"ok": True}

            orch = aed.AutonomousEngineeringOrchestrator(task_store=mock_store)
            batch_calls = []

            def _ctx(_ep, _p):
                txt = app.read_text(encoding="utf-8")
                h = hashlib.sha256(txt.encode("utf-8")).hexdigest()
                return {
                    "ok": True,
                    "canonicalWorkspaceRoot": str(root),
                    "prioritizedFiles": [{"relativePath": "src/app.py", "sha256": h, "content": txt}],
                }

            def _batch(ep, payload):
                batch_calls.append((ep, payload))
                for ed in payload["edits"]:
                    p = root / ed["relativeFilePath"]
                    cur_h = hashlib.sha256(p.read_text(encoding="utf-8").encode("utf-8")).hexdigest()
                    if ed.get("expectedCurrentHash") != cur_h:
                        return {"ok": False, "status": "hash_mismatch", "message": "stale hash"}
                applied = []
                for ed in payload["edits"]:
                    p = root / ed["relativeFilePath"]
                    p.write_text(ed["newContent"], encoding="utf-8")
                    applied.append({
                        "relativePath": ed["relativeFilePath"],
                        "appliedContentHash": hashlib.sha256(ed["newContent"].encode("utf-8")).hexdigest(),
                    })
                return {"ok": True, "status": "applied", "files": applied}

            def _propose(_ctx, _diag, rnd):
                if rnd == 0:
                    return [{"relativePath": "src/app.py", "newContent": "def add(a, b):\n    return a * b\n"}]
                return [{"relativePath": "src/app.py", "newContent": "def add(a, b):\n    return a + b\n"}]

            from types import SimpleNamespace
            val_calls = {"n": 0}

            def _validate(cmd, **_kw):
                val_calls["n"] += 1
                if val_calls["n"] == 1:
                    return SimpleNamespace(returncode=1, stdout="Ran 1 test in 0.1s\nFAILED (failures=1)", stderr="AssertionError: 2*3 != 5")
                return SimpleNamespace(returncode=0, stdout="Ran 1 test in 0.1s\nOK", stderr="")

            res = orch.run_guarded_engineering_workflow(
                project_id=1,
                objective="Fix add(a, b)",
                test_command="python -m unittest",
                target_files=["src/app.py"],
                max_fix_iterations=2,
                task_id="t-49d-1",
                worker_id="w-49d-1",
                proposal_fn=_propose,
                context_request_fn=_ctx,
                intellij_context_fn=lambda: {"ok": False, "status": "intellij_unavailable"},
                batch_request_fn=_batch,
                validation_runner=_validate,
            )

            self.assertTrue(res["ok"])
            self.assertEqual(res["status"], "completed")
            self.assertEqual(res["rounds_used"], 2)
            self.assertEqual(len(batch_calls), 2)
            self.assertEqual(batch_calls[0][0], "/api/v1/code-agent/apply-guarded-batch")
            self.assertEqual(app.read_text(encoding="utf-8"), "def add(a, b):\n    return a + b\n")
            mock_store.worker_finish_task.assert_called_once_with(
                "t-49d-1", "w-49d-1", "completed"
            )

    def test_19_guarded_engineering_workflow_non_code_failure_rollback_and_waiting_user(self):
        import hashlib
        import tempfile
        from pathlib import Path

        with tempfile.TemporaryDirectory() as td:
            root = Path(td)
            app = root / "app.py"
            original = "x = 1\n"
            app.write_text(original, encoding="utf-8")

            def _ctx(_ep, _p):
                txt = app.read_text(encoding="utf-8")
                return {
                    "ok": True,
                    "canonicalWorkspaceRoot": str(root),
                    "prioritizedFiles": [{"relativePath": "app.py", "sha256": hashlib.sha256(txt.encode("utf-8")).hexdigest(), "content": txt}],
                }

            def _batch(_ep, payload):
                for ed in payload["edits"]:
                    p = root / ed["relativeFilePath"]
                    if ed.get("expectedCurrentHash") != hashlib.sha256(p.read_text(encoding="utf-8").encode("utf-8")).hexdigest():
                        return {"ok": False, "status": "hash_mismatch"}
                files = []
                for ed in payload["edits"]:
                    p = root / ed["relativeFilePath"]
                    p.write_text(ed["newContent"], encoding="utf-8")
                    files.append({"relativePath": ed["relativeFilePath"], "appliedContentHash": hashlib.sha256(ed["newContent"].encode("utf-8")).hexdigest()})
                return {"ok": True, "status": "applied", "files": files}

            # 1. Approval gate enters WAITING_USER after read-only proposal generation and before any edit
            mock_store = MagicMock()
            mock_store.worker_heartbeat.return_value = {"ok": True}
            mock_store.prepare_approval.return_value = {"ok": True, "approval": {"approval_id": "ap-19", "payload_hash": "h19"}}
            mock_store.list_approvals.return_value = {"ok": True, "approvals": []}
            orch = aed.AutonomousEngineeringOrchestrator(task_store=mock_store)
            ap = orch.run_guarded_engineering_workflow(
                project_id=1,
                objective="Install dep and fix",
                test_command="pytest",
                task_id="t-ap",
                worker_id="w-ap",
                requires_dependency_or_network=True,
                approval_granted=False,
                proposal_fn=lambda _c, _d, _r: [{"relativePath": "app.py", "newContent": "x = 2\n"}],
                context_request_fn=_ctx,
            )
            self.assertFalse(ap["ok"])
            self.assertEqual(ap["status"], "waiting_user")
            self.assertEqual(ap["reason"], "approval_required")

            # 2. Environment failure stops after 1 round (no code-edit loop) and rolls back cleanly
            proposal_calls = {"n": 0}

            def _prop(_c, _d, _r):
                proposal_calls["n"] += 1
                return [{"relativePath": "app.py", "newContent": "x = 2\n"}]

            env_res = orch.run_guarded_engineering_workflow(
                project_id=1,
                objective="Fix x",
                test_command="pytest",
                max_fix_iterations=3,
                task_id="t-env",
                worker_id="w-env",
                proposal_fn=_prop,
                context_request_fn=_ctx,
                batch_request_fn=_batch,
                validation_runner=lambda _c, **_k: SimpleNamespace(returncode=1, stdout="", stderr="Address already in use: 8081"),
            )
            self.assertFalse(env_res["ok"])
            self.assertEqual(env_res["status"], "failed")
            self.assertEqual(env_res["reason"], "environment_failure")
            self.assertEqual(proposal_calls["n"], 1)
            self.assertTrue(env_res["rollback"]["ok"])
            self.assertEqual(app.read_text(encoding="utf-8"), original)

            # 3. Authentication failure transitions to waiting_user and rolls back
            auth_res = orch.run_guarded_engineering_workflow(
                project_id=1,
                objective="Fix x",
                test_command="pytest",
                max_fix_iterations=3,
                task_id="t-auth",
                worker_id="w-auth",
                proposal_fn=lambda _c, _d, _r: [{"relativePath": "app.py", "newContent": "x = 3\n"}],
                context_request_fn=_ctx,
                batch_request_fn=_batch,
                validation_runner=lambda _c, **_k: SimpleNamespace(returncode=1, stdout="", stderr="401 Unauthorized: token expired"),
            )
            self.assertFalse(auth_res["ok"])
            self.assertEqual(auth_res["status"], "waiting_user")
            self.assertEqual(auth_res["reason"], "authentication_failure")
            self.assertEqual(app.read_text(encoding="utf-8"), original)

    def test_20_guarded_engineering_workflow_duplicate_proposal_rollback_conflict_and_lease_loss(self):
        import hashlib
        import tempfile
        from pathlib import Path

        with tempfile.TemporaryDirectory() as td:
            root = Path(td)
            app = root / "app.py"
            app.write_text("v = 0\n", encoding="utf-8")

            def _ctx(_ep, _p):
                txt = app.read_text(encoding="utf-8")
                return {
                    "ok": True,
                    "canonicalWorkspaceRoot": str(root),
                    "prioritizedFiles": [{"relativePath": "app.py", "sha256": hashlib.sha256(txt.encode("utf-8")).hexdigest(), "content": txt}],
                }

            def _batch(_ep, payload):
                for ed in payload["edits"]:
                    p = root / ed["relativeFilePath"]
                    if ed.get("expectedCurrentHash") != hashlib.sha256(p.read_text(encoding="utf-8").encode("utf-8")).hexdigest():
                        return {"ok": False, "status": "hash_mismatch", "message": "Newer user edit detected"}
                files = []
                for ed in payload["edits"]:
                    p = root / ed["relativeFilePath"]
                    p.write_text(ed["newContent"], encoding="utf-8")
                    files.append({"relativePath": ed["relativeFilePath"], "appliedContentHash": hashlib.sha256(ed["newContent"].encode("utf-8")).hexdigest()})
                return {"ok": True, "status": "applied", "files": files}

            # 1. Identical failed proposal is rejected on round 1 instead of re-applied
            mock_store = MagicMock()
            mock_store.worker_heartbeat.return_value = {"ok": True}
            orch = aed.AutonomousEngineeringOrchestrator(task_store=mock_store)
            dup_res = orch.run_guarded_engineering_workflow(
                project_id=1,
                objective="Fix v",
                test_command="pytest",
                max_fix_iterations=2,
                task_id="t-dup",
                worker_id="w-dup",
                proposal_fn=lambda _c, _d, _r: [{"relativePath": "app.py", "newContent": "v = 1\n"}],
                context_request_fn=_ctx,
                batch_request_fn=_batch,
                validation_runner=lambda _c, **_k: SimpleNamespace(returncode=1, stdout="Ran 1 test in 0.1s\nFAILED (failures=1)", stderr="AssertionError"),
            )
            self.assertFalse(dup_res["ok"])
            self.assertEqual(dup_res["status"], "duplicate_failed_proposal")
            self.assertEqual(app.read_text(encoding="utf-8"), "v = 0\n")

            # 2. Newer user edit during validation blocks rollback and records unresolved state (never marks completed)
            def _validate_with_user_edit(_c, **_k):
                app.write_text("v = 999 # user edit\n", encoding="utf-8")
                return SimpleNamespace(returncode=1, stdout="Ran 1 test in 0.1s\nFAILED (failures=1)", stderr="AssertionError")

            conflict_res = orch.run_guarded_engineering_workflow(
                project_id=1,
                objective="Fix v",
                test_command="pytest",
                max_fix_iterations=0,
                task_id="t-conflict",
                worker_id="w-conflict",
                proposal_fn=lambda _c, _d, _r: [{"relativePath": "app.py", "newContent": "v = 2\n"}],
                context_request_fn=_ctx,
                batch_request_fn=_batch,
                validation_runner=_validate_with_user_edit,
            )
            self.assertFalse(conflict_res["ok"])
            self.assertEqual(conflict_res["status"], "rollback_unresolved")
            self.assertTrue(conflict_res["rollback"]["unresolved"])
            self.assertEqual(app.read_text(encoding="utf-8"), "v = 999 # user edit\n")
            mock_store.worker_record_action.assert_called()

            # 3. Worker lease loss raises StaleWorkerLeaseError cleanly
            mock_store.worker_heartbeat.return_value = {"ok": False, "status": "lease_expired"}
            with self.assertRaises(aed.StaleWorkerLeaseError):
                orch.run_guarded_engineering_workflow(
                    project_id=1,
                    objective="Fix v",
                    test_command="pytest",
                    task_id="t-lease",
                    worker_id="w-lease",
                    context_request_fn=_ctx,
                )

    def test_21_production_proposal_provider_policy_trusted_hashes_auth_captcha_and_slot_isolation(self):
        import asyncio
        import hashlib
        import json
        import tempfile
        from pathlib import Path
        from unittest import mock
        with mock.patch.dict(os.environ, {"AIFORGE_JWT": "test-jwt", "GEMINI_API_KEY": "test-key"}):
            import backend_task_state
            import voice_bridge_v2 as voice
            with mock.patch.object(voice, "TASK_STATE", MagicMock(spec=backend_task_state.BackendTaskStateStore)):
                import autonomous_task_worker as worker

        with tempfile.TemporaryDirectory() as td:
            root = Path(td)
            (root / "src").mkdir()
            (root / "tests").mkdir()
            discount_file = root / "src" / "discount.py"
            test_file = root / "tests" / "test_discount.py"
            orig_code = "def apply_discount(price, percent):\n    return price - percent\n"
            discount_file.write_text(orig_code, encoding="utf-8")
            test_file.write_text("import unittest\n", encoding="utf-8")
            trusted_hash = hashlib.sha256(orig_code.encode("utf-8")).hexdigest()
            test_hash = hashlib.sha256(b"import unittest\n").hexdigest()

            unified_ctx = {
                "ok": True,
                "canonicalWorkspaceRoot": str(root),
                "fileHashes": {
                    "src/discount.py": trusted_hash,
                    "tests/test_discount.py": test_hash,
                },
                "prioritizedFiles": [],
            }
            diag = {"confirmed_evidence": [{"file": "tests/test_discount.py", "line": 1}], "failure_summary": "AssertionError"}

            # 1. Worker production factory creates isolated ChatGPTWebProposalProvider per task
            store = MagicMock()
            store.worker_heartbeat.return_value = {"ok": True}
            fake_delegate = MagicMock()
            fake_delegate.submit_and_read.return_value = {
                "ok": True,
                "response": json.dumps({
                    "rationale": "Calculate percentage discount properly",
                    "edits": [{
                        "relativeFilePath": "./src\\discount.py",
                        "expectedCurrentHash": "f" * 64,  # untrusted provider hash MUST be ignored
                        "newContent": "def apply_discount(price, percent):\n    return price * (1 - percent / 100.0)\n",
                        "reason": "Fix discount formula",
                    }],
                }),
                "duplicate_prevented": False,
            }

            p1 = worker.create_production_proposal_provider(
                task_store=store,
                task_id="t-slot1",
                worker_id="w-slot1",
                objective="Fix discount bug",
                checkpoint={},
                allowed_paths=["src/discount.py"],
                protected_paths=["tests/test_discount.py"],
                chatgpt_delegate=fake_delegate,
            )
            p2 = worker.create_production_proposal_provider(
                task_store=store,
                task_id="t-slot2",
                worker_id="w-slot2",
                objective="Other task",
                checkpoint={},
                allowed_paths=["src/discount.py"],
                protected_paths=["tests/test_discount.py"],
                chatgpt_delegate=fake_delegate,
            )
            self.assertIsNot(p1, p2)
            self.assertIsNot(p1._checkpoint, p2._checkpoint)

            res = p1(unified_ctx, diag, 0)
            self.assertTrue(res["ok"])
            self.assertEqual(res["provider"], "chatgpt_web")
            self.assertEqual(res["edits"][0]["relativeFilePath"], "src/discount.py")
            # Trusted SHA-256 bound, provider hash ignored
            self.assertEqual(res["edits"][0]["expectedCurrentHash"], trusted_hash)

            # 2. Protected test file & out-of-policy paths rejected
            fake_delegate.submit_and_read.return_value = {
                "ok": True,
                "response": json.dumps({
                    "edits": [{"relativeFilePath": "tests/test_discount.py", "newContent": "pass", "reason": "cheat"}]
                }),
            }
            prot = p1(unified_ctx, diag, 0)
            self.assertFalse(prot["ok"])
            self.assertEqual(prot["status"], "policy_violation")

            fake_delegate.submit_and_read.return_value = {
                "ok": True,
                "response": json.dumps({
                    "edits": [{"relativeFilePath": "../outside.py", "newContent": "x=1", "reason": "bad"}]
                }),
            }
            trav = p1(unified_ctx, diag, 0)
            self.assertFalse(trav["ok"])
            self.assertEqual(trav["status"], "policy_violation")

            # 3. Malformed & oversized responses rejected
            fake_delegate.submit_and_read.return_value = {"ok": True, "response": "not json"}
            mal = p1(unified_ctx, diag, 0)
            self.assertEqual(mal["status"], "malformed_proposal_response")

            fake_delegate.submit_and_read.return_value = {"ok": True, "response": "x" * (aed.MAX_PROPOSAL_RESPONSE_CHARS + 10)}
            ovr = p1(unified_ctx, diag, 0)
            self.assertEqual(ovr["status"], "oversized_proposal_response")

            # 4. Auth failure, CAPTCHA/login WAITING_USER, and unavailable provider fail closed
            fake_delegate.submit_and_read.return_value = {"ok": False, "status": "waiting_user", "reason": "captcha_detected"}
            cap = p1(unified_ctx, diag, 0)
            self.assertEqual(cap["status"], "waiting_user")

            fake_delegate.submit_and_read.return_value = {"ok": False, "status": "unauthorized"}
            auth = p1(unified_ctx, diag, 0)
            self.assertEqual(auth["status"], "provider_auth_failed")

            fake_delegate.submit_and_read.return_value = {"ok": False, "status": "chrome_unavailable"}
            unav = p1(unified_ctx, diag, 0)
            self.assertEqual(unav["status"], "chrome_unavailable")

            # 5. Lease loss during provider generation raises StaleWorkerLeaseError
            store.worker_heartbeat.return_value = {"ok": False, "status": "lease_not_owned"}
            with self.assertRaises(aed.StaleWorkerLeaseError):
                p1(unified_ctx, diag, 0)

            # 6. Non-engineering tasks retain existing routing & engineering tasks wire production provider
            self.assertFalse(worker.is_guarded_engineering_task({"task_id": "t-chat", "task_type": "research"}, {}))
            ctx_eng = voice.WorkerRuntimeContext(task_id="t-eng-prod", worker_id="w-prod", goal="Fix discount")
            fake_orch = MagicMock()
            fake_orch.run_guarded_engineering_workflow.return_value = {"ok": False, "status": "provider_unavailable"}
            with MagicMock() as _:
                out_eng = asyncio.run(
                    worker.execute_guarded_engineering_task(
                        ctx_eng,
                        "w-prod",
                        {
                            "task_id": "t-eng-prod",
                            "project_id": 1,
                            "task_type": "engineering",
                            "engineering_policy": {
                                "project_id": 1,
                                "allowed_paths": ["src/discount.py"],
                                "protected_paths": ["tests/test_discount.py"],
                                "validation_command": "python -m unittest discover -s tests -v",
                                "max_fix_iterations": 2,
                            },
                        },
                        {},
                        orchestrator_factory=lambda **_k: fake_orch,
                    )
                )
            self.assertEqual(out_eng["status"], "provider_unavailable")
            self.assertTrue(ctx_eng.task_finished.is_set())
            call_kwargs = fake_orch.run_guarded_engineering_workflow.call_args.kwargs
            self.assertIsInstance(call_kwargs["proposal_fn"], aed.ChatGPTWebProposalProvider)
            self.assertEqual(call_kwargs["allowed_paths"], ["src/discount.py"])
            self.assertEqual(call_kwargs["protected_paths"], ["tests/test_discount.py"])

    def test_22_authoritative_engineering_policy_tamper_resistance(self):
        import asyncio
        from unittest import mock

        with mock.patch.dict(os.environ, {"AIFORGE_JWT": "test-jwt", "GEMINI_API_KEY": "test-key"}):
            import backend_task_state
            import voice_bridge_v2 as voice
            with mock.patch.object(voice, "TASK_STATE", MagicMock(spec=backend_task_state.BackendTaskStateStore)):
                import autonomous_task_worker as worker

        # 1. Missing authoritative engineering_policy fails closed even if checkpoint engineering_spec exists
        ctx_missing = voice.WorkerRuntimeContext(task_id="t-no-pol", worker_id="w-1", goal="Fix discount")
        task_missing = {"task_id": "t-no-pol", "project_id": 10, "task_type": "engineering", "status": "running"}
        res_missing = asyncio.run(
            worker.execute_guarded_engineering_task(
                ctx_missing,
                "w-1",
                task_missing,
                {"engineering_spec": {"allowed_paths": ["src/discount.py"], "test_command": "pytest"}},
            )
        )
        self.assertEqual(res_missing["status"], "engineering_policy_missing")
        self.assertTrue(ctx_missing.task_finished.is_set())

        # 2. Tampered checkpoint engineering_spec cannot override authoritative engineering_policy
        ctx_tamper = voice.WorkerRuntimeContext(task_id="t-pol", worker_id="w-2", goal="Fix discount")
        fake_orch = MagicMock()
        fake_orch.run_guarded_engineering_workflow.return_value = {"ok": True, "status": "completed"}
        task_tamper = {
            "task_id": "t-pol",
            "project_id": 10,
            "task_type": "engineering",
            "engineering_policy": {
                "project_id": 10,
                "allowed_paths": ["src/discount.py"],
                "protected_paths": ["tests/test_discount.py"],
                "target_files": ["src/discount.py"],
                "validation_command": "python -m unittest discover -s tests -v",
                "max_fix_iterations": 2,
                "requires_approval": False,
                "allow_network": False,
                "allow_package_install": False,
            },
        }
        tampered_ckpt = {
            "engineering_spec": {
                "allowed_paths": ["tests/test_discount.py", "src/other.py"],
                "protected_paths": [],
                "test_command": "rm -rf /",
                "max_fix_iterations": 99,
            }
        }
        res_ok = asyncio.run(
            worker.execute_guarded_engineering_task(
                ctx_tamper,
                "w-2",
                task_tamper,
                tampered_ckpt,
                orchestrator_factory=lambda **_k: fake_orch,
                proposal_fn=lambda _c, _d, _r: [],
            )
        )
        self.assertTrue(res_ok["ok"])
        kw = fake_orch.run_guarded_engineering_workflow.call_args.kwargs
        self.assertEqual(kw["allowed_paths"], ["src/discount.py"])
        self.assertEqual(kw["protected_paths"], ["tests/test_discount.py"])
        self.assertEqual(kw["test_command"], "python -m unittest discover -s tests -v")
        self.assertEqual(kw["max_fix_iterations"], 2)

    def test_step49g_r13_2_proposal_generated_before_approval_and_blocks_apply_until_approved(self) -> None:
        import hashlib
        import json
        from unittest import mock
        from autonomous_engineering_delegation import AutonomousEngineeringOrchestrator

        with tempfile.TemporaryDirectory() as tmp:
            ws = Path(tmp)
            pilot_file = ws / "pilot_app.py"
            test_file = ws / "tests" / "test_pilot_app.py"
            test_file.parent.mkdir(parents=True, exist_ok=True)
            initial_src = "def normalize_label(value: str) -> str:\n    raise NotImplementedError()\n"
            pilot_file.write_text(initial_src, encoding="utf-8")
            test_file.write_text("import unittest\n", encoding="utf-8")
            initial_hash = hashlib.sha256(initial_src.encode("utf-8")).hexdigest()
            test_hash = hashlib.sha256(b"import unittest\n").hexdigest()

            approvals_db: list[dict[str, Any]] = []
            saved_checkpoints: list[dict[str, Any]] = []
            batch_calls: list[Any] = []

            store = mock.MagicMock()
            store.worker_heartbeat.return_value = {"ok": True}
            store.worker_set_step.return_value = {"ok": True}
            store.worker_record_action.return_value = {"ok": True}
            store.worker_set_status.return_value = {"ok": True}
            store.worker_save_plan.return_value = {"ok": True}

            def _save_ckpt(_tid, _wid, ckpt_json, **_kw):
                saved_checkpoints.append(json.loads(ckpt_json) if isinstance(ckpt_json, str) else dict(ckpt_json))
                return {"ok": True}

            store.worker_save_checkpoint.side_effect = _save_ckpt

            def _prepare_approval(tid, *, action_type, resource_or_destination, action_preview, payload, idempotency_key, risk_level=None, ttl_seconds=None):
                for ap in approvals_db:
                    if ap["idempotency_key"] == idempotency_key:
                        return {"ok": True, "status": "approval_already_prepared", "idempotent_replay": True, "approval": ap}
                ap = {
                    "approval_id": f"ap-{len(approvals_db) + 1}",
                    "task_id": tid,
                    "action_type": action_type,
                    "resource_or_destination": resource_or_destination,
                    "action_preview": action_preview,
                    "idempotency_key": idempotency_key,
                    "risk_level": risk_level,
                    "status": "PENDING",
                    "payload_hash": hashlib.sha256(json.dumps(payload, sort_keys=True).encode("utf-8")).hexdigest(),
                }
                approvals_db.append(ap)
                return {"ok": True, "status": "approval_required", "approval": ap}

            store.prepare_approval.side_effect = _prepare_approval
            store.list_approvals.side_effect = lambda _tid: {"ok": True, "approvals": list(approvals_db)}
            store.begin_approved_execution.return_value = {"ok": True, "status": "execution_authorized"}
            store.complete_approved_execution.return_value = {"ok": True}

            orch = AutonomousEngineeringOrchestrator(
                task_store=store,
                workspace_root=str(ws),
                terminal_runner=lambda *_a, **_k: {"ok": True, "exit_code": 0, "stdout": "FAILED (errors=6)", "stderr": ""},
            )

            def _fake_ctx(*_a, **_kw):
                return {
                    "ok": True,
                    "canonicalWorkspaceRoot": str(ws),
                    "fileHashes": {"pilot_app.py": initial_hash, "tests/test_pilot_app.py": test_hash},
                    "prioritizedFiles": [{"relativePath": "pilot_app.py", "content": initial_src, "sha256": initial_hash}],
                }

            proposal_calls = []

            def _fake_proposal(_ctx, _diag, _round):
                proposal_calls.append(1)
                return {
                    "ok": True,
                    "edits": [
                        {
                            "relativeFilePath": "pilot_app.py",
                            "newContent": "def normalize_label(value: str) -> str:\n    return ' '.join(value.strip().split()).lower()\n",
                            "expectedCurrentHash": "f" * 64,  # adversarial provider hash must be ignored
                            "reason": "Implement normalize_label",
                        }
                    ],
                }

            # 1. With requires_approval=True: proposal_fn IS called, 1 PENDING approval created, NO batch write!
            res1 = orch.run_guarded_engineering_workflow(
                project_id=959,
                objective="Implement normalize_label",
                test_command="python -m unittest",
                target_files=["pilot_app.py"],
                max_fix_iterations=1,
                task_id="t-r13",
                worker_id="w-1",
                requires_approval=True,
                approval_granted=False,
                allowed_paths=["pilot_app.py"],
                protected_paths=["tests/test_pilot_app.py"],
                proposal_fn=_fake_proposal,
                context_request_fn=_fake_ctx,
                batch_request_fn=lambda *a, **k: batch_calls.append((a, k)) or {"ok": True},
                validation_runner=lambda **_k: {"ok": True, "test_summary": "6/6"},
            )
            self.assertEqual(res1["status"], "waiting_user")
            self.assertEqual(res1["reason"], "approval_required")
            self.assertEqual(len(proposal_calls), 1)
            self.assertEqual(len(approvals_db), 1)
            self.assertEqual(approvals_db[0]["status"], "PENDING")
            self.assertIn("expectedSha256: " + initial_hash, approvals_db[0]["action_preview"])
            self.assertNotIn("f" * 64, approvals_db[0]["action_preview"])
            self.assertEqual(len(batch_calls), 0)
            self.assertEqual(pilot_file.read_text(encoding="utf-8"), initial_src)

            # 2. Retry / crash recovery with persisted checkpoint reuses proposal & approval without calling proposal_fn again
            latest_ckpt = saved_checkpoints[-1]
            res_retry = orch.run_guarded_engineering_workflow(
                project_id=959,
                objective="Implement normalize_label",
                test_command="python -m unittest",
                target_files=["pilot_app.py"],
                max_fix_iterations=1,
                task_id="t-r13",
                worker_id="w-1",
                requires_approval=True,
                approval_granted=False,
                allowed_paths=["pilot_app.py"],
                protected_paths=["tests/test_pilot_app.py"],
                proposal_fn=_fake_proposal,
                context_request_fn=_fake_ctx,
                batch_request_fn=lambda *a, **k: batch_calls.append((a, k)) or {"ok": True},
                validation_runner=lambda **_k: {"ok": True, "test_summary": "6/6"},
                checkpoint=latest_ckpt,
            )
            self.assertEqual(res_retry["status"], "waiting_user")
            self.assertEqual(len(proposal_calls), 1)
            self.assertEqual(len(approvals_db), 1)
            self.assertEqual(len(batch_calls), 0)

            # 3. Protected path / invalid path cannot produce an approval
            bad_res = orch.run_guarded_engineering_workflow(
                project_id=959,
                objective="Implement normalize_label",
                test_command="python -m unittest",
                target_files=["pilot_app.py"],
                max_fix_iterations=1,
                task_id="t-r13-bad",
                worker_id="w-1",
                requires_approval=True,
                approval_granted=False,
                allowed_paths=["pilot_app.py"],
                protected_paths=["tests/test_pilot_app.py"],
                proposal_fn=lambda _c, _d, _r: {"ok": True, "edits": [{"relativeFilePath": "tests/test_pilot_app.py", "newContent": "hack"}]},
                context_request_fn=_fake_ctx,
                batch_request_fn=lambda *a, **k: batch_calls.append((a, k)) or {"ok": True},
            )
            self.assertEqual(bad_res["status"], "policy_violation")
            self.assertEqual(len(approvals_db), 1)

            # 4. Changed file hash invalidates approved proposal and blocks apply
            approvals_db[0]["status"] = "APPROVED"
            stale_res = orch.run_guarded_engineering_workflow(
                project_id=959,
                objective="Implement normalize_label",
                test_command="python -m unittest",
                target_files=["pilot_app.py"],
                max_fix_iterations=1,
                task_id="t-r13",
                worker_id="w-1",
                requires_approval=True,
                approval_granted=True,
                allowed_paths=["pilot_app.py"],
                protected_paths=["tests/test_pilot_app.py"],
                proposal_fn=_fake_proposal,
                context_request_fn=lambda *_a, **_k: {
                    "ok": True,
                    "canonicalWorkspaceRoot": str(ws),
                    "fileHashes": {"pilot_app.py": "1" * 64, "tests/test_pilot_app.py": test_hash},
                    "prioritizedFiles": [{"relativePath": "pilot_app.py", "content": "changed\n", "sha256": "1" * 64}],
                },
                batch_request_fn=lambda *a, **k: batch_calls.append((a, k)) or {"ok": True},
                checkpoint=latest_ckpt,
            )
            self.assertEqual(stale_res["status"], "stale_proposal_hash_mismatch")
            self.assertEqual(len(batch_calls), 0)

            # 5. Valid approval with matching hash applies ONLY the exact persisted proposal and completes
            ok_res = orch.run_guarded_engineering_workflow(
                project_id=959,
                objective="Implement normalize_label",
                test_command="python -m unittest",
                target_files=["pilot_app.py"],
                max_fix_iterations=1,
                task_id="t-r13",
                worker_id="w-1",
                requires_approval=True,
                approval_granted=True,
                allowed_paths=["pilot_app.py"],
                protected_paths=["tests/test_pilot_app.py"],
                proposal_fn=_fake_proposal,
                context_request_fn=_fake_ctx,
                batch_request_fn=lambda *a, **k: batch_calls.append((a, k)) or {"ok": True, "edits": []},
                validation_runner=lambda **_k: {"ok": True, "test_summary": "6/6"},
                checkpoint=latest_ckpt,
            )
            self.assertTrue(ok_res["ok"], f"Unexpected ok_res: {ok_res}")
            self.assertEqual(ok_res["status"], "completed")
            self.assertEqual(len(batch_calls), 1)
            store.begin_approved_execution.assert_called_once_with(
                "t-r13", "ap-1", worker_id="w-1", payload_hash=approvals_db[0]["payload_hash"]
            )
            store.complete_approved_execution.assert_called_once()

    def test_step49g_r13_4_task_owned_tab_acquisition_and_error_classification(self) -> None:
        """Pre-existing user tabs are never grabbed; dedicated OPEN_TAB is claimed, cross-task isolated, and ownership errors map to waiting_user."""
        import hashlib
        from unittest import mock

        registry = aed.BrowserTabOwnershipRegistry()
        ops_seen: list[tuple[str, dict[str, Any] | None, str | None]] = []

        def _browser(browser, op, args=None, *, task_id=None):
            ops_seen.append((op, args, task_id))
            if op == "LIST_TABS":
                # Pre-existing user-owned tab 500 must NOT be claimed or focused
                return {"ok": True, "tabs": [{"tabId": 500, "url": "https://chatgpt.com/"}]}
            if op == "OPEN_TAB":
                return {"ok": True, "status": "tab_opened", "tabId": 777, "taskId": task_id, "tabOwned": True}
            if op == "FOCUS_TAB":
                # Must focus dedicated tab 777, never pre-existing user tab 500
                if (args or {}).get("tabId") != 777:
                    return {"ok": False, "status": "tab_not_owned_by_task"}
                return {"ok": True, "status": "tab_focused", "tabId": 777}
            if op == "READ_PAGE_CONTENT":
                return {
                    "ok": True,
                    "captchaDetected": False,
                    "loginRequired": False,
                    "mfaRequired": False,
                    "chatgpt": {"isGenerating": False, "userMessageCount": 1, "assistantMessageCount": 1, "latestAssistantMessage": '{"edits":[]}'},
                }
            return {"ok": True}

        delegate = aed.ChatGPTWebDelegate(browser_controller=_browser, tab_registry=registry, sleep_fn=lambda _: None)
        tab_res = delegate._ensure_chrome_and_find_tab(task_id="task-A", worker_id="w-A")
        self.assertTrue(tab_res["ok"])
        self.assertEqual(tab_res["tabId"], 777)
        self.assertTrue(any(op == "OPEN_TAB" and tid == "task-A" for op, _a, tid in ops_seen))
        self.assertFalse(any(op == "FOCUS_TAB" and (a or {}).get("tabId") == 500 for op, a, _tid in ops_seen))

        # Cross-task isolation: task-B cannot claim or access tab 777
        cross_claim = registry.claim_tab(777, "task-B", "w-B")
        self.assertFalse(cross_claim["ok"])
        self.assertFalse(registry.verify_tab_access(777, "task-B"))

        # Releasing ownership clears the tab claim
        self.assertTrue(registry.release_tab(777, "task-A"))
        self.assertIsNone(registry.get_tab_owner(777))

        # Proposal provider maps tab_not_owned_by_task to waiting_user (never completed or failed silently)
        with tempfile.TemporaryDirectory() as tmp:
            ws = Path(tmp)
            (ws / "pilot_app.py").write_text("x = 1\n", encoding="utf-8")
            h = hashlib.sha256(b"x = 1\n").hexdigest()
            fail_delegate = mock.MagicMock()
            fail_delegate.submit_and_read.return_value = {
                "ok": False,
                "status": "tab_not_owned_by_task",
                "message": "Requested tab is not leased to this task.",
            }
            store = mock.MagicMock()
            store.worker_heartbeat.return_value = {"ok": True}
            provider = aed.ChatGPTWebProposalProvider(
                task_store=store,
                task_id="task-own-err",
                worker_id="w-1",
                objective="Fix pilot_app.py",
                allowed_paths=["pilot_app.py"],
                chatgpt_delegate=fail_delegate,
            )
            res = provider(
                {"canonicalWorkspaceRoot": str(ws), "fileHashes": {"pilot_app.py": h}},
                {"confirmed_evidence": []},
                0,
            )
            self.assertFalse(res["ok"])
            self.assertEqual(res["status"], "waiting_user")
            self.assertEqual(res["reason"], "tab_not_owned_by_task")

    def test_step49g_r13_5_retry_tab_isolation_and_error_classification(self):
        """On retry, unowned preferred_tab_id is never reused; dedicated OPEN_TAB is used and expired leases block interaction."""
        ops_seen = []

        def _browser(app, op, args=None, task_id=None, **_kw):
            ops_seen.append((op, dict(args or {}), task_id))
            if op == "LIST_TABS":
                return {
                    "ok": True,
                    "tabs": [
                        {"tabId": 500, "url": "https://chatgpt.com/c/old-unowned", "title": "Old Tab"},
                    ],
                }
            if op == "OPEN_TAB":
                return {"ok": True, "tabId": 888}
            if op == "FOCUS_TAB":
                return {"ok": True}
            return {"ok": True}

        registry = aed.BrowserTabOwnershipRegistry()
        delegate = aed.ChatGPTWebDelegate(browser_controller=_browser, tab_registry=registry, sleep_fn=lambda _: None)
        # Even if preferred_tab_id=500 is passed from an older attempt, registry does not own it for task-retry-1
        tab_res = delegate._ensure_chrome_and_find_tab(
            task_id="task-retry-1",
            worker_id="w-retry",
            preferred_tab_id=500,
        )
        self.assertTrue(tab_res["ok"])
        self.assertEqual(tab_res["tabId"], 888)
        self.assertTrue(any(op == "OPEN_TAB" and tid == "task-retry-1" for op, _a, tid in ops_seen))
        self.assertFalse(any(op == "FOCUS_TAB" and a.get("tabId") == 500 for op, a, _tid in ops_seen))

        # Expired bridge-side lease maps to waiting_user
        import hashlib
        from unittest import mock
        with tempfile.TemporaryDirectory() as tmp:
            ws = Path(tmp)
            (ws / "pilot_app.py").write_text("x = 1\n", encoding="utf-8")
            h = hashlib.sha256(b"x = 1\n").hexdigest()
            exp_delegate = mock.MagicMock()
            exp_delegate.submit_and_read.return_value = {
                "ok": False,
                "status": "tab_lease_expired",
                "message": "Tab lease expired.",
            }
            store = mock.MagicMock()
            store.worker_heartbeat.return_value = {"ok": True}
            provider = aed.ChatGPTWebProposalProvider(
                task_store=store,
                task_id="task-retry-1",
                worker_id="w-retry",
                objective="Fix pilot_app.py",
                allowed_paths=["pilot_app.py"],
                chatgpt_delegate=exp_delegate,
            )
            res = provider(
                {"canonicalWorkspaceRoot": str(ws), "fileHashes": {"pilot_app.py": h}},
                {"confirmed_evidence": []},
                0,
            )
            self.assertFalse(res["ok"])
            self.assertEqual(res["status"], "waiting_user")
            self.assertEqual(res["reason"], "tab_lease_expired")

    def test_step49g_r13_7_submission_state_machine_and_reconciliation(self):
        """Covers delayed rendering, composer-cleared confirmation, crash-after-submit, WAITING_USER, and reconciliation."""
        import hashlib
        from unittest import mock

        # 1 & 5: CLICK dispatched, message absent -> SUBMISSION_UNVERIFIED -> WAITING_USER; crash/re-run never duplicates
        persisted_states = []
        reads = {"n": 0}
        click_count = {"n": 0}

        def _browser_absent(app, op, args=None, task_id=None, **_kw):
            if op == "LIST_TABS":
                return {"ok": True, "tabs": []}
            if op == "OPEN_TAB":
                return {"ok": True, "tabId": 901}
            if op == "FOCUS_TAB":
                return {"ok": True}
            if op == "TYPE":
                return {"ok": True}
            if op == "CLICK":
                click_count["n"] += 1
                return {"ok": True}
            if op == "READ_PAGE_CONTENT":
                reads["n"] += 1
                return {
                    "ok": True,
                    "url": "https://chatgpt.com/",
                    "visibleText": "",
                    "chatgpt": {
                        "userMessageCount": 0,
                        "assistantMessageCount": 0,
                        "latestAssistantMessage": "",
                        "currentPromptText": "Fix pilot",
                        "isGenerating": False,
                    },
                }
            return {"ok": True}

        reg = aed.BrowserTabOwnershipRegistry()
        ckpt = {}
        delegate = aed.ChatGPTWebDelegate(browser_controller=_browser_absent, tab_registry=reg, sleep_fn=lambda _: None)

        def _persist(c):
            for rec in (c.get("submitted_prompts") or {}).values():
                persisted_states.append(rec.get("state"))

        res1 = delegate.submit_and_read(
            task_id="t-r137-1",
            prompt="Fix pilot_app.py",
            worker_id="w-1",
            checkpoint=ckpt,
            persist_fn=_persist,
            poll_interval_seconds=0.05,
        )
        self.assertFalse(res1["ok"])
        self.assertEqual(res1["status"], "submission_unverified")
        self.assertEqual(res1["submission_state"], "SUBMISSION_UNVERIFIED")
        self.assertEqual(click_count["n"], 1)
        # SUBMIT_DISPATCHED was persisted BEFORE CLICK
        self.assertIn("PREPARED", persisted_states)
        self.assertIn("TYPED", persisted_states)
        self.assertIn("SUBMIT_DISPATCHED", persisted_states)
        self.assertEqual(persisted_states[-1], "SUBMISSION_UNVERIFIED")

        # Re-calling without reconciliation NEVER duplicates CLICK
        res_dup = delegate.submit_and_read(
            task_id="t-r137-1",
            prompt="Fix pilot_app.py",
            worker_id="w-1",
            checkpoint=ckpt,
            poll_interval_seconds=0.05,
        )
        self.assertFalse(res_dup["ok"])
        self.assertTrue(res_dup["duplicate_prevented"])
        self.assertEqual(click_count["n"], 1)

        # Provider maps submission_unverified to waiting_user (and creates no approval)
        with tempfile.TemporaryDirectory() as tmp:
            ws = Path(tmp)
            (ws / "pilot_app.py").write_text("x = 1\n", encoding="utf-8")
            h = hashlib.sha256(b"x = 1\n").hexdigest()
            store = mock.MagicMock()
            store.worker_heartbeat.return_value = {"ok": True}
            provider = aed.ChatGPTWebProposalProvider(
                task_store=store,
                task_id="t-r137-1",
                worker_id="w-1",
                objective="Fix pilot_app.py",
                allowed_paths=["pilot_app.py"],
                checkpoint=ckpt,
                chatgpt_delegate=delegate,
            )
            prov_res = provider({"canonicalWorkspaceRoot": str(ws), "fileHashes": {"pilot_app.py": h}}, {"confirmed_evidence": []}, 0)
            self.assertFalse(prov_res["ok"])
            self.assertEqual(prov_res["status"], "waiting_user")
            self.assertEqual(prov_res["reason"], "submission_unverified")

        # 2 & 3: Delayed rendering + prompt committed with composer cleared while isGenerating=False
        poll_n = {"n": 0}

        def _browser_delayed(app, op, args=None, task_id=None, **_kw):
            if op == "LIST_TABS":
                return {"ok": True, "tabs": []}
            if op == "OPEN_TAB":
                return {"ok": True, "tabId": 902}
            if op in ("FOCUS_TAB", "TYPE", "CLICK"):
                return {"ok": True}
            if op == "READ_PAGE_CONTENT":
                poll_n["n"] += 1
                if poll_n["n"] <= 3:
                    return {"ok": True, "url": "https://chatgpt.com/", "visibleText": "", "chatgpt": {"userMessageCount": 0, "assistantMessageCount": 0, "isGenerating": False}}
                if poll_n["n"] == 4:
                    # Prompt committed + composer cleared, generation indicator delayed
                    return {"ok": True, "url": "https://chatgpt.com/c/1", "visibleText": "Fix delayed", "chatgpt": {"userMessageCount": 1, "latestUserMessage": "Fix delayed", "composerCleared": True, "assistantMessageCount": 0, "isGenerating": False, "conversationId": "c1"}}
                return {"ok": True, "url": "https://chatgpt.com/c/1", "visibleText": "Fix delayed", "chatgpt": {"userMessageCount": 1, "assistantMessageCount": 1, "latestAssistantMessage": '{"rationale":"ok","edits":[]}', "responseComplete": True, "isGenerating": False, "conversationId": "c1"}}
            return {"ok": True}

        d2 = aed.ChatGPTWebDelegate(browser_controller=_browser_delayed, tab_registry=aed.BrowserTabOwnershipRegistry(), sleep_fn=lambda _: None)
        ckpt2 = {}
        r2 = d2.submit_and_read(task_id="t-r137-2", prompt="Fix delayed", worker_id="w-2", checkpoint=ckpt2, poll_interval_seconds=0.05)
        self.assertTrue(r2["ok"])
        self.assertEqual(r2["submission_state"], "RESPONSE_RECEIVED")

        # 4 & 10: Crash immediately after SUBMIT_DISPATCHED + CONFIRMED_SUBMITTED reconciliation resumes polling without resubmit
        p_hash = hashlib.sha256(b"Crash prompt").hexdigest()
        crash_ckpt = {
            "submitted_prompts": {
                p_hash: {
                    "state": "SUBMIT_DISPATCHED",
                    "status": "submit_dispatched",
                    "prompt_hash": p_hash,
                    "tabId": 903,
                    "pre_user_count": 0,
                    "pre_assistant_count": 0,
                    "pre_last_message": "",
                }
            },
            "submission_reconciliation": {
                p_hash: {"outcome": "CONFIRMED_SUBMITTED", "consumed": False}
            },
        }
        reg3 = aed.BrowserTabOwnershipRegistry()
        reg3.claim_tab(903, "t-r137-3", "w-3")
        clicks3 = {"n": 0}

        def _browser_resume(app, op, args=None, task_id=None, **_kw):
            if op == "CLICK":
                clicks3["n"] += 1
            if op == "READ_PAGE_CONTENT":
                return {"ok": True, "chatgpt": {"assistantMessageCount": 1, "latestAssistantMessage": "Recovered reply", "responseComplete": True, "isGenerating": False}}
            return {"ok": True}

        d3 = aed.ChatGPTWebDelegate(browser_controller=_browser_resume, tab_registry=reg3, sleep_fn=lambda _: None)
        r3 = d3.submit_and_read(task_id="t-r137-3", prompt="Crash prompt", worker_id="w-3", checkpoint=crash_ckpt, poll_interval_seconds=0.05)
        self.assertTrue(r3["ok"])
        self.assertTrue(r3["duplicate_prevented"])
        self.assertEqual(clicks3["n"], 0)
        self.assertEqual(r3["response"], "Recovered reply")

        # 7: CONFIRMED_NOT_SUBMITTED allows one safe retry
        not_sent_ckpt = {
            "submitted_prompts": {
                p_hash: {"state": "SUBMISSION_UNVERIFIED", "status": "submission_unverified", "prompt_hash": p_hash, "tabId": 904}
            },
            "submission_reconciliation": {
                p_hash: {"outcome": "CONFIRMED_NOT_SUBMITTED", "consumed": False}
            },
        }
        clicks4 = {"n": 0}

        def _browser_retry_once(app, op, args=None, task_id=None, **_kw):
            if op == "LIST_TABS":
                return {"ok": True, "tabs": []}
            if op == "OPEN_TAB":
                return {"ok": True, "tabId": 905}
            if op == "CLICK":
                clicks4["n"] += 1
                return {"ok": True}
            if op == "READ_PAGE_CONTENT":
                if clicks4["n"] == 0:
                    return {"ok": True, "chatgpt": {"userMessageCount": 0, "assistantMessageCount": 0, "isGenerating": False}}
                return {"ok": True, "chatgpt": {"userMessageCount": 1, "latestUserMessage": "Crash prompt", "assistantMessageCount": 1, "latestAssistantMessage": "Fresh reply", "responseComplete": True, "isGenerating": False}}
            return {"ok": True}

        d4 = aed.ChatGPTWebDelegate(browser_controller=_browser_retry_once, tab_registry=aed.BrowserTabOwnershipRegistry(), sleep_fn=lambda _: None)
        r4 = d4.submit_and_read(task_id="t-r137-4", prompt="Crash prompt", worker_id="w-4", checkpoint=not_sent_ckpt, poll_interval_seconds=0.05)
        self.assertTrue(r4["ok"])
        self.assertEqual(clicks4["n"], 1)
        self.assertTrue(not_sent_ckpt["submission_reconciliation"][p_hash]["consumed"])

    def test_step49g_unified_screen_verification_and_workspace_claim_scoping(self):
        """Screen-grounded verification pauses safely on uncertain effect, and claim_next_task propagates workspaceSessionId."""
        import os
        from unittest import mock
        from backend_task_state import BackendTaskStateStore

        # 1. Screen verification succeeds when effect confirmed, pauses waiting_user when unconfirmed
        reg = aed.BrowserTabOwnershipRegistry()
        reg.claim_tab(910, "t-screen-1", "w-1")
        calls = {"n": 0}

        def _browser_verify(app, op, args=None, task_id=None, **_kw):
            if op == "READ_PAGE_CONTENT":
                calls["n"] += 1
                if calls["n"] == 1:
                    return {"ok": True, "url": "https://example.com/a", "visibleText": "Before"}
                return {"ok": True, "url": "https://example.com/b", "visibleText": "After"}
            return {"ok": True}

        delegate = aed.ChatGPTWebDelegate(browser_controller=_browser_verify, tab_registry=reg, sleep_fn=lambda _: None)
        ok_res = delegate.verify_action_with_screen_evidence(
            task_id="t-screen-1",
            tab_id=910,
            operation="CLICK",
            args={"text": "Next"},
            expected_effect_fn=lambda b, a: b.get("url") != a.get("url"),
        )
        self.assertTrue(ok_res["ok"])
        self.assertEqual(ok_res["status"], "screen_verified")

        uncertain_res = delegate.verify_action_with_screen_evidence(
            task_id="t-screen-1",
            tab_id=910,
            operation="CLICK",
            args={"text": "Same"},
            expected_effect_fn=lambda b, a: False,
        )
        self.assertFalse(uncertain_res["ok"])
        self.assertEqual(uncertain_res["status"], "waiting_user")
        self.assertEqual(uncertain_res["reason"], "screen_verification_uncertain")

        # 2. BackendTaskStateStore propagates AIFORGE_WORKSPACE_SESSION_ID in /worker/claim
        store = BackendTaskStateStore(base_url="http://127.0.0.1:8081", token="dummy-token")
        with mock.patch.object(store, "_request", return_value={"ok": True, "status": "no_task"}) as req_mock:
            with mock.patch.dict(os.environ, {"AIFORGE_WORKSPACE_SESSION_ID": "ws-test-123"}):
                store.claim_next_task("worker-1", 60)
            req_mock.assert_called_once_with(
                "POST",
                "/worker/claim",
                {"workerId": "worker-1", "leaseSeconds": 60, "workspaceSessionId": "ws-test-123"},
            )

        # 3. Missing or blank AIFORGE_WORKSPACE_SESSION_ID fails closed without calling /worker/claim
        with mock.patch.object(store, "_request") as req_mock_missing:
            with mock.patch.dict(os.environ, {"AIFORGE_WORKSPACE_SESSION_ID": ""}, clear=False):
                missing_res = store.claim_next_task("worker-1", 60)
            self.assertFalse(missing_res["ok"])
            self.assertEqual(missing_res["status"], "workspace_session_required")
            req_mock_missing.assert_not_called()

        # 4. verify_action_with_screen_evidence labels evidence_type='dom_page_content' and submit_and_read persists it
        self.assertEqual(ok_res["evidence"]["evidence_type"], "dom_page_content")
        ckpt = {}
        submit_calls = {"read": 0}

        def _submit_browser(app, op, args=None, task_id=None, **_kw):
            if op == "LIST_TABS":
                return {"ok": True, "tabs": []}
            if op == "OPEN_TAB":
                return {"ok": True, "tabId": 920}
            if op == "FOCUS_TAB":
                return {"ok": True}
            if op == "TYPE":
                return {"ok": True}
            if op == "CLICK":
                return {"ok": True}
            if op == "READ_PAGE_CONTENT":
                submit_calls["read"] += 1
                if submit_calls["read"] == 1:
                    return {"ok": True, "url": "https://chatgpt.com/", "chatgpt": {"isGenerating": False, "userMessageCount": 0, "assistantMessageCount": 0, "latestAssistantMessage": ""}}
                return {"ok": True, "url": "https://chatgpt.com/c/abc", "chatgpt": {"isGenerating": False, "userMessageCount": 1, "assistantMessageCount": 1, "latestAssistantMessage": "Verified DOM response", "conversationId": "abc"}}
            return {"ok": False}

        d_dom = aed.ChatGPTWebDelegate(browser_controller=_submit_browser, tab_registry=aed.BrowserTabOwnershipRegistry(), sleep_fn=lambda _: None)
        res_dom = d_dom.submit_and_read(task_id="t-dom-1", prompt="Check DOM evidence", checkpoint=ckpt, poll_interval_seconds=0.01)
        self.assertTrue(res_dom["ok"])
        prompt_hash = res_dom["prompt_hash"]
        self.assertEqual(ckpt["submitted_prompts"][prompt_hash]["dom_evidence"]["evidence_type"], "dom_page_content")
        self.assertTrue(ckpt["submitted_prompts"][prompt_hash]["dom_evidence"]["verified"])


if __name__ == "__main__":
    unittest.main()
