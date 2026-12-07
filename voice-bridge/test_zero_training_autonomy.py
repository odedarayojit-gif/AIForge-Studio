"""Regression and performance tests for Zero-Training, Self-Adaptive Multi-App Autonomy Engine."""

from __future__ import annotations

import json
import os
import sys
import tempfile
import threading
import time
import unittest
from pathlib import Path
from unittest.mock import MagicMock, patch

VOICE_BRIDGE_DIR = Path(__file__).resolve().parent
if str(VOICE_BRIDGE_DIR) not in sys.path:
    sys.path.insert(0, str(VOICE_BRIDGE_DIR))

import autonomous_engineering_delegation as aed  # noqa: E402
import connected_browser_control as cbc  # noqa: E402
import desktop_apps  # noqa: E402
import desktop_control  # noqa: E402
from ui_autonomy_engine import GLOBAL_DESKTOP_INPUT_LOCK, UIPatternMemory, UniversalUIAInspector  # noqa: E402


class _FakeTaskStore:
    def __init__(self) -> None:
        self.heartbeats = 0
        self.tasks: dict[str, dict] = {}

    def start_task(self, goal: str) -> dict:
        tid = f"multi-t-{len(self.tasks) + 1}"
        self.tasks[tid] = {"task_id": tid, "goal": goal, "status": "RUNNING", "worker_id": "w-main"}
        return {"ok": True, "task_id": tid, "task": self.tasks[tid]}

    def worker_heartbeat(self, task_id: str, worker_id: str, lease_seconds: int) -> dict:
        self.heartbeats += 1
        return {"ok": True}


class ZeroTrainingAutonomyTests(unittest.TestCase):
    def test_pattern_memory_privacy_scrubbing_stale_invalidation_and_adaptation(self) -> None:
        with tempfile.TemporaryDirectory() as tmpdir:
            mem_path = Path(tmpdir) / "patterns.json"
            mem = UIPatternMemory(storage_path=mem_path)

            saved = mem.record_success(
                app_identity="chatgpt.com",
                app_version="2026.11",
                control_intent="send_button",
                interaction_method="browser_dom_click",
                accessibility_role={"role": "button", "name": "Send prompt"},
                dom_fingerprint={
                    "selector": '[data-testid="send-button"]',
                    "url": "https://chatgpt.com/c/abc?token=Bearer%20SECRET_XYZ",
                    "password": "my-secret-password",
                    "cookie": "session=abcdef",
                    "input_value": "private prompt body",
                },
                verification_evidence={"status": "submitted", "bearer": "Bearer abc.def.ghi"},
            )
            self.assertEqual(saved["hit_count"], 1)
            raw_file = mem_path.read_text(encoding="utf-8")
            self.assertNotIn("my-secret-password", raw_file)
            self.assertNotIn("session=abcdef", raw_file)
            self.assertNotIn("SECRET_XYZ", raw_file)
            self.assertNotIn("private prompt body", raw_file)
            self.assertNotIn("Bearer abc.def.ghi", raw_file)

            hit = mem.lookup("chatgpt.com", "send_button", app_version="2026.11")
            self.assertIsNotNone(hit)
            self.assertEqual(hit["interaction_method"], "browser_dom_click")

            # Mark stale on selector layout change -> lookup hides stale entry
            self.assertTrue(mem.mark_stale("chatgpt.com", "send_button", reason="dom_selector_changed"))
            self.assertIsNone(mem.lookup("chatgpt.com", "send_button"))

            # Reload from disk and verify re-learning increments invalidations + resets stale=False
            mem2 = UIPatternMemory(storage_path=mem_path)
            updated = mem2.record_success(
                app_identity="chatgpt.com",
                app_version="2026.12",
                control_intent="send_button",
                interaction_method="browser_dom_click",
                accessibility_role={"role": "button", "name": "Submit"},
                dom_fingerprint={"selector": 'button[aria-label="Submit"]'},
                verification_evidence={"status": "submitted"},
            )
            self.assertFalse(updated["stale"])
            self.assertEqual(updated["stale_invalidations"], 1)
            self.assertEqual(updated["hit_count"], 2)

    def test_unseen_application_discovery_dynamic_titles_and_cache_speedup(self) -> None:
        desktop_apps.clear_discovery_caches()
        processes = {9001: "C:\\Tools\\CustomCAD\\customcad.exe"}
        win_rows = [
            {"hwnd": 6001, "title": "CustomCAD - blueprint_v1.cad", "visible": True},
            {"hwnd": 6002, "title": "CustomCAD - blueprint_final.cad", "visible": True},
        ]
        found = desktop_apps.find_application_windows(
            "CustomCAD",
            preferred_title="blueprint_final",
            pid_resolver=lambda hwnd: 9001 if hwnd in (6001, 6002) else None,
            image_resolver=lambda pid: processes.get(pid, ""),
            window_validator=lambda hwnd: True,
            iconic_checker=lambda hwnd: False,
            win32_enumerator=lambda: win_rows,
        )
        self.assertEqual([w["hwnd"] for w in found], [6002, 6001])

        # Benchmark cached executable metadata + cached Win32 index speedup
        t0 = time.perf_counter()
        meta_cold = desktop_apps.get_executable_metadata(sys.executable)
        cold_meta_ms = (time.perf_counter() - t0) * 1000.0
        t1 = time.perf_counter()
        meta_warm = desktop_apps.get_executable_metadata(sys.executable)
        warm_meta_ms = (time.perf_counter() - t1) * 1000.0
        self.assertFalse(meta_cold["cached"])
        self.assertTrue(meta_warm["cached"])
        self.assertLessEqual(warm_meta_ms, max(cold_meta_ms, 2.0))

        # Cached Win32 enum avoids repeat EnumWindows overhead when live IsWindow holds
        with patch.object(desktop_apps, "_enum_top_level_windows_win32", return_value=[{"hwnd": 111, "title": "A"}]) as mock_enum:
            if os.name == "nt":
                with patch.object(desktop_apps.ctypes.windll.user32, "IsWindow", return_value=1):
                    r1 = desktop_apps._cached_enum_top_level_windows_win32(use_cache=True)
                    r2 = desktop_apps._cached_enum_top_level_windows_win32(use_cache=True)
                    self.assertEqual(r1, r2)
                    self.assertEqual(mock_enum.call_count, 1)

    def test_zero_training_discovery_hierarchy_ambiguous_refusal_and_self_adaptation(self) -> None:
        with tempfile.TemporaryDirectory() as tmpdir:
            mem = UIPatternMemory(storage_path=Path(tmpdir) / "ui.json")
            # Seed stale selector for an unfamiliar web portal
            mem.record_success(
                app_identity="portal.example",
                control_intent="submit",
                interaction_method="browser_dom_click",
                dom_fingerprint={"id": "old-submit-btn", "role": "button"},
                verification_evidence={"ok": True},
            )

            click_targets: list[str] = []

            def fake_browser(_b: str, op: str, params: dict) -> dict:
                if op == "CLICK":
                    click_targets.append(params.get("text", ""))
                    if params.get("text") == "submit":
                        return {"ok": False, "status": "click_target_not_found"}
                    return {"ok": True, "status": "clicked", "matchedText": params.get("text")}
                if op == "DISCOVER_UI":
                    return {
                        "ok": True,
                        "url": "https://portal.example/form",
                        "elements": [
                            {"category": "button", "role": "button", "label": "Confirm Action", "id": "new-confirm-btn"},
                            {"category": "composer", "role": "textbox", "label": "Notes", "id": "notes-field"},
                        ],
                    }
                if op == "SELECT_OPTION":
                    return {"ok": True, "status": "option_selected"}
                return {"ok": False}

            ctrl = aed.UniversalUIController(
                pattern_memory=mem,
                browser_controller=fake_browser,
            )

            # Ambiguous target check refuses to guess between identical buttons
            ambig_ctrl = aed.UniversalUIController(
                pattern_memory=UIPatternMemory(storage_path=Path(tmpdir) / "ui2.json"),
                browser_controller=lambda _b, op, _p: {
                    "ok": True,
                    "url": "https://portal.example",
                    "elements": [
                        {"category": "button", "role": "button", "label": "Delete item", "id": "d1"},
                        {"category": "button", "role": "button", "label": "Delete row", "id": "d2"},
                    ],
                } if op == "DISCOVER_UI" else {"ok": False},
            )
            ambig = ambig_ctrl.discover_ui(application="Chrome", control_intent="Delete", category="button", tab_id=10)
            self.assertFalse(ambig["ok"])
            self.assertEqual(ambig["status"], "ambiguous_target")

            # perform_operation detects old click failure -> invalidates old pattern -> rediscovers & succeeds!
            res = ctrl.perform_operation(
                task_id="t-adapt-1",
                application="Chrome",
                operation="click",
                target="submit",
                category="button",
                tab_id=25,
                user_approved=True,
            )
            self.assertTrue(res["ok"])
            self.assertIn("Confirm Action", click_targets)

            # New pattern saved after verified success (without overwriting on failure)
            snap = mem.snapshot_all()
            self.assertIn("chrome::submit", snap)
            self.assertFalse(snap["chrome::submit"]["stale"])

    def test_global_desktop_input_lock_serializes_concurrent_physical_actions(self) -> None:
        in_flight = 0
        max_concurrent = 0
        overlap_lock = threading.Lock()
        barrier = threading.Barrier(4)
        results: list[dict] = []

        class _SlowPyAutoGUI:
            def size(self):
                return (1920, 1080)

            def moveTo(self, *_a, **_k):
                nonlocal in_flight, max_concurrent
                with overlap_lock:
                    in_flight += 1
                    max_concurrent = max(max_concurrent, in_flight)
                time.sleep(0.025)

            def mouseDown(self, **_k):
                time.sleep(0.01)

            def mouseUp(self, **_k):
                nonlocal in_flight
                with overlap_lock:
                    in_flight -= 1

        class _FakeWin:
            _hWnd = 4455
            title = "TargetApp"
            visible = True
            isMinimized = False

        class _FakePyGW:
            def getActiveWindow(self):
                return _FakeWin()

        def _worker(idx: int) -> None:
            barrier.wait(timeout=3.0)
            out = desktop_control.execute_desktop_action(
                "click",
                expected_hwnd=4455,
                observed_screen_width=1920,
                observed_screen_height=1080,
                frame_width=1920,
                frame_height=1080,
                x=200 + idx * 10,
                y=200,
                task_context={"task_id": f"w-{idx}"},
                pygetwindow_module=_FakePyGW(),
                pyautogui_module=_SlowPyAutoGUI(),
                foreground_hwnd_resolver=lambda: 4455,
                ancestor_resolver=lambda h: h,
                window_bounds_resolver=lambda _h: (0, 0, 1920, 1080),
                window_responding_checker=lambda _h: True,
                dpi_scale_resolver=lambda _h: 1.0,
            )
            results.append(out)

        threads = [threading.Thread(target=_worker, args=(i,)) for i in range(4)]
        for t in threads:
            t.start()
        for t in threads:
            t.join(timeout=5.0)

        self.assertEqual(len(results), 4)
        self.assertEqual(max_concurrent, 1)
        stats = GLOBAL_DESKTOP_INPUT_LOCK.snapshot_stats()
        self.assertGreaterEqual(stats["acquisitions"], 4)

    def test_true_multi_app_parallel_execution_and_tab_window_isolation(self) -> None:
        with tempfile.TemporaryDirectory() as tmpdir:
            registry = aed.ResourceOwnershipRegistry()
            store = _FakeTaskStore()

            tab_claims_observed: list[tuple[int, str]] = []
            submitted_tabs: set[int] = set()
            orig_claim = registry.claim_tab

            def tracked_claim(tab_id: int, task_id: str, worker_id: str = "orchestrator", ttl_seconds=None):
                tab_claims_observed.append((tab_id, task_id))
                return orig_claim(tab_id, task_id, worker_id=worker_id, ttl_seconds=ttl_seconds)

            registry.claim_tab = tracked_claim  # type: ignore[method-assign]

            def fake_browser(_b: str, op: str, params: dict) -> dict:
                time.sleep(0.03)
                if op == "LIST_TABS":
                    return {"ok": True, "tabs": [{"tabId": 301, "url": "https://chatgpt.com/c/multi1", "title": "ChatGPT"}]}
                if op == "OPEN_TAB":
                    target_url = str((params or {}).get("url") or "")
                    tid = 302 if "chatgpt.com" in target_url else 303
                    return {"ok": True, "tabId": tid, "data": {"tabId": tid}}
                if op == "FOCUS_TAB":
                    return {"ok": True}
                if op == "TYPE":
                    return {"ok": True}
                if op == "CLICK":
                    if isinstance(params.get("tabId"), int):
                        submitted_tabs.add(int(params["tabId"]))
                    return {"ok": True}
                if op == "READ_PAGE_CONTENT":
                    tid = params.get("tabId")
                    if tid == 303:
                        return {"ok": True, "url": params.get("url", "https://docs.python.org"), "visibleText": "Docs summary"}
                    is_submitted = isinstance(tid, int) and tid in submitted_tabs
                    return {
                        "ok": True,
                        "url": "https://chatgpt.com/c/multi1",
                        "chatgpt": {
                            "conversationId": "multi1",
                            "userMessageCount": 1 if is_submitted else 0,
                            "assistantMessageCount": 1 if is_submitted else 0,
                            "latestAssistantMessage": "ChatGPT architecture advice" if is_submitted else "",
                            "isGenerating": False,
                            "responseComplete": is_submitted,
                        },
                    }
                return {"ok": False}

            ag_delegate = MagicMock()
            ag_delegate._uia = UniversalUIAInspector()
            ag_delegate.delegate_coding_task.return_value = {
                "ok": True,
                "status": "antigravity_completed",
                "report": "Implemented fix cleanly",
                "files_modified": ["voice-bridge/ui_autonomy_engine.py"],
                "hwnd": 8010,
                "pid": 5100,
            }

            ui = aed.UniversalUIController(
                chatgpt_delegate=aed.ChatGPTWebDelegate(browser_controller=fake_browser, tab_registry=registry, sleep_fn=lambda _s: None),
                antigravity_delegate=ag_delegate,
                resource_registry=registry,
                pattern_memory=UIPatternMemory(storage_path=Path(tmpdir) / "pm.json"),
                browser_controller=fake_browser,
                interactive_checker=lambda: {"ok": True, "status": "interactive_desktop_ready"},
                stabilization_polls=1,
            )

            orch = aed.AutonomousEngineeringOrchestrator(
                task_store=store,
                ui_controller=ui,
                tab_registry=registry,
                terminal_runner=lambda cmd, **kw: time.sleep(0.03) or {"ok": True, "status": "passed", "exit_code": 0, "stdout": "10 passed"},
                workspace_root=VOICE_BRIDGE_DIR.parent,
            )

            report = orch.run_multi_app_workflow(
                objective="Research async locks, inspect IDE context, test suite, and implement improvement",
                test_command="pytest",
                needs_implementation=True,
                extra_browser_urls=["https://docs.python.org/3/library/threading.html"],
                intellij_inspector=lambda: time.sleep(0.03) or {"ok": True, "fileName": "VoiceBridgeController.java"},
                max_workers=5,
                worker_id="w-pool",
            )
            self.assertTrue(report["ok"])
            self.assertGreaterEqual(report["peak_concurrency"], 2)
            self.assertIn("chatgpt_research", report["subtasks"])
            self.assertIn("intellij_context", report["subtasks"])
            self.assertIn("baseline_terminal_tests", report["subtasks"])
            self.assertIn("browser_research_1", report["subtasks"])
            self.assertIn("antigravity_implement", report["subtasks"])
            self.assertIn("final_terminal_verify", report["subtasks"])
            self.assertEqual(report["files_modified"], ["voice-bridge/ui_autonomy_engine.py"])
            self.assertGreaterEqual(store.heartbeats, 4)

            claimed_tabs = {t[0] for t in tab_claims_observed}
            self.assertEqual(claimed_tabs, {302, 303})
            self.assertNotIn(301, claimed_tabs)

    def test_failure_recovery_unresponding_dpi_stale_screenshot_and_submission_guard(self) -> None:
        with tempfile.TemporaryDirectory() as tmpdir:
            mem = UIPatternMemory(storage_path=Path(tmpdir) / "rec.json")
            mem.record_success(
                app_identity="IntelliJ IDEA",
                control_intent="composer",
                interaction_method="uia",
                verification_evidence={"ok": True},
            )

            # App not responding fails closed
            hung = desktop_control.execute_desktop_action(
                "click",
                expected_hwnd=777,
                window_responding_checker=lambda _h: False,
            )
            self.assertFalse(hung["ok"])
            self.assertEqual(hung["status"], "application_not_responding")

            # Stale screenshot fails closed
            stale = desktop_control.execute_desktop_action(
                "click",
                expected_hwnd=777,
                observed_at=time.monotonic() - 20.0,
                max_observation_age_seconds=2.0,
                window_responding_checker=lambda _h: True,
            )
            self.assertFalse(stale["ok"])
            self.assertEqual(stale["status"], "stale_screenshot")

            # Changed DPI scaling fails closed
            scaled = desktop_control.execute_desktop_action(
                "click",
                expected_hwnd=777,
                observed_dpi_scale=1.0,
                dpi_scale_resolver=lambda _h: 1.5,
                window_responding_checker=lambda _h: True,
            )
            self.assertFalse(scaled["ok"])
            self.assertEqual(scaled["status"], "display_scaling_changed")

            # Recovery verifies whether ChatGPT submission actually arrived before retrying
            ctrl = aed.UniversalUIController(
                pattern_memory=mem,
                browser_controller=lambda _b, op, _p: {
                    "ok": True,
                    "chatgpt": {"isGenerating": True, "assistantMessageCount": 0},
                },
                interactive_checker=lambda: {"ok": True, "status": "interactive_desktop_ready"},
            )
            rec = ctrl.recover_from_failure(
                task_id="t-rec-1",
                application="ChatGPT",
                failure_result={"status": "submission_unverified"},
                tab_id=88,
            )
            self.assertTrue(rec["ok"])
            self.assertEqual(rec["action"], "resume_polling_without_resubmit")
            self.assertTrue(rec["duplicate_prevented"])

            # Recovery on control_not_found invalidates stale saved pattern cleanly
            ctrl2 = aed.UniversalUIController(pattern_memory=mem)
            rec_ctrl = ctrl2.recover_from_failure(
                task_id="t-rec-2",
                application="IntelliJ IDEA",
                failure_result={"status": "composer_not_found"},
            )
            self.assertTrue(rec_ctrl["ok"])
            self.assertEqual(rec_ctrl["action"], "pattern_invalidated_for_rediscovery")
            self.assertIsNone(mem.lookup("IntelliJ IDEA", "composer"))

    def test_connected_browser_allows_discover_ui_and_select_option_operations(self) -> None:
        self.assertIn("DISCOVER_UI", cbc.ALLOWED_OPERATIONS)
        self.assertIn("SELECT_OPTION", cbc.ALLOWED_OPERATIONS)
        self.assertIn("changedSinceHash", cbc.ALLOWED_OPERATIONS["READ_PAGE_CONTENT"])


if __name__ == "__main__":
    unittest.main()
