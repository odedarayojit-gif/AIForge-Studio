"""Tests and comparative benchmarks for Microsoft UFO selective integration and CapabilityRouter."""

from __future__ import annotations

import os
import sys
import tempfile
import threading
import time
import tracemalloc
import unittest
from pathlib import Path
from unittest import mock

VOICE_BRIDGE_DIR = Path(__file__).resolve().parent
if str(VOICE_BRIDGE_DIR) not in sys.path:
    sys.path.insert(0, str(VOICE_BRIDGE_DIR))

from agent_desktop_driver import AgentDesktopDriver
from autonomous_engineering_delegation import ResourceOwnershipRegistry, UniversalUIController
from microsoft_ufo_adapter import (
    CapabilityRouter,
    DRIVER_AGENT_DESKTOP,
    DRIVER_CHROME_EXTENSION,
    DRIVER_DESKTOP_CONTROL,
    DRIVER_UFO_COM,
    DRIVER_UFO_HYBRID,
    DRIVER_WINDOWS_UIA,
    MicrosoftUFOAdapter,
    SpeculativeActionStep,
    UFOKnowledgeStore,
    VisualHybridGroundingFallback,
    WinCOMAppAdapter,
    compute_bbox_iou,
)
from ui_autonomy_engine import UIPatternMemory


class _FakeInspector:
    def __init__(self, *, elements=None, invoke_ok=False):
        self._elements = elements or []
        self._invoke_ok = invoke_ok

    def discover_elements(self, hwnd, pid, category="", query=""):
        return {"ok": bool(self._elements), "elements": list(self._elements)}

    def invoke_control(self, hwnd, name_or_id="", category="", set_value=None):
        if self._invoke_ok:
            return {"ok": True, "status": "uia_interacted", "method": "uia_invoke", "name": name_or_id}
        return {"ok": False, "status": "control_not_found"}


class _FakeAgentDesktop(AgentDesktopDriver):
    def __init__(self, available: bool = True, elements=None, click_ok: bool = True):
        super().__init__(binary_path="fake-agent-desktop.exe", prefer_mcp=False)
        self._available = available
        self._elements = elements if elements is not None else [
            {"ref_id": "@s1:e1", "role": "button", "name": "Submit"},
            {"ref_id": "@s1:e2", "role": "textbox", "name": "Prompt Input"},
        ]
        self._click_ok = click_ok

    def is_available(self) -> bool:
        return self._available

    def find_elements(self, *, app=None, window_id=None, role=None, name=None):
        matches = []
        for el in self._elements:
            if name and name.casefold() in str(el.get("name", "")).casefold():
                matches.append(el)
            elif role and role.casefold() in str(el.get("role", "")).casefold():
                matches.append(el)
        return {"ok": bool(matches), "snapshot_id": "s1", "matches": matches}

    def snapshot(self, *, app=None, window_id=None, **kwargs):
        return {"ok": True, "snapshot_id": "s1", "elements": list(self._elements)}

    def click_ref(self, ref_id, *, app=None, window_id=None):
        if not self._click_ok:
            return {"ok": False, "status": "ref_action_failed"}
        return {"ok": True, "status": "clicked", "ref_id": ref_id, "snapshot_id": "s2"}

    def type_ref(self, ref_id, text, *, app=None, window_id=None, clear_first=False):
        return {"ok": True, "status": "typed", "ref_id": ref_id, "snapshot_id": "s2"}


class _FakeSheet:
    def __init__(self):
        self.cells = {}
        self.UsedRange = mock.Mock(Value=(("ColA", "ColB"), (1, 2)))

    def Cells(self, row, col):
        cell = self.cells.setdefault((row, col), mock.Mock(Value=None))
        return cell


class _FakeWorkbook:
    def __init__(self, name="Budget.xlsx"):
        self.Name = name
        self._sheet = _FakeSheet()
        self.saved = False

    def Sheets(self, _ref):
        return self._sheet

    def Save(self):
        self.saved = True


class _FakeExcelApp:
    def __init__(self):
        self.ActiveWorkbook = _FakeWorkbook()
        self.Workbooks = [self.ActiveWorkbook]


class _FakeWordDoc:
    def __init__(self):
        self.Name = "Spec.docx"
        self.saved = False
        self.tables = []

        class _Tables:
            def __init__(self, parent):
                self._p = parent

            def Add(self, _range, rows, cols):
                self._p.tables.append((rows, cols))

        self.Tables = _Tables(self)

    def Range(self):
        r = mock.Mock()
        r.Text = "Architecture Plan Title\nBody details"
        r.Collapse = mock.Mock()
        return r

    def Save(self):
        self.saved = True


class _FakePowerPointApp:
    def __init__(self):
        pres = mock.Mock()
        pres.Name = "Deck.pptx"
        pres.Slides = mock.Mock(Count=7)
        self.ActivePresentation = pres


class MicrosoftUFOIntegrationTests(unittest.TestCase):
    def setUp(self) -> None:
        self._tmp = tempfile.TemporaryDirectory()
        self.knowledge_path = Path(self._tmp.name) / "ufo_traces.json"
        self.pattern_path = Path(self._tmp.name) / "ui_patterns.json"

    def tearDown(self) -> None:
        self._tmp.cleanup()

    def test_capability_router_selection_and_exclusive_hwnd_lock(self):
        excel_com = WinCOMAppAdapter(com_connector=lambda clsid: _FakeExcelApp())
        ufo = MicrosoftUFOAdapter(com_adapter=excel_com, knowledge_path=self.knowledge_path)
        router = CapabilityRouter(ufo_adapter=ufo)

        r_browser = router.plan_route(application="chrome", operation="click", is_browser=True, tab_id=12)
        self.assertEqual(r_browser.selected_driver, DRIVER_CHROME_EXTENSION)

        r_excel = router.plan_route(
            application="EXCEL.EXE",
            operation="read_sheet_preview",
            is_browser=False,
            hwnd=101,
            agent_desktop_available=True,
        )
        self.assertEqual(r_excel.selected_driver, DRIVER_UFO_COM)

        r_desktop = router.plan_route(
            application="notepad",
            operation="click",
            is_browser=False,
            hwnd=202,
            agent_desktop_available=True,
        )
        self.assertEqual(r_desktop.selected_driver, DRIVER_AGENT_DESKTOP)
        self.assertEqual(r_desktop.fallback_chain[0], DRIVER_AGENT_DESKTOP)

        # Exclusive single-driver-per-HWND enforcement
        lease_a = router.acquire_hwnd_driver(202, DRIVER_AGENT_DESKTOP, "task-1")
        self.assertTrue(lease_a["ok"])
        lease_b = router.acquire_hwnd_driver(202, DRIVER_UFO_HYBRID, "task-1")
        self.assertFalse(lease_b["ok"])
        self.assertEqual(lease_b["status"], "driver_lock_conflict")
        # Different HWND succeeds simultaneously
        lease_c = router.acquire_hwnd_driver(303, DRIVER_UFO_HYBRID, "task-2")
        self.assertTrue(lease_c["ok"])
        router.release_hwnd_driver(202, DRIVER_AGENT_DESKTOP, "task-1")
        router.release_hwnd_driver(303, DRIVER_UFO_HYBRID, "task-2")

    def test_wincom_adapters_and_path_guard(self):
        ok_path, _ = WinCOMAppAdapter._validate_target_path("C:\\Users\\demo\\report.xlsx")
        self.assertTrue(ok_path)
        bad_trav, _ = WinCOMAppAdapter._validate_target_path("C:\\Users\\demo\\..\\secret.xlsx")
        self.assertFalse(bad_trav)
        bad_sys, _ = WinCOMAppAdapter._validate_target_path("C:\\Windows\\System32\\evil.docx")
        self.assertFalse(bad_sys)

        fake_excel = _FakeExcelApp()
        fake_word = mock.Mock(ActiveDocument=_FakeWordDoc())
        fake_ppt = _FakePowerPointApp()

        def connector(clsid):
            if clsid == "Excel.Application":
                return fake_excel
            if clsid == "Word.Application":
                return fake_word
            if clsid == "PowerPoint.Application":
                return fake_ppt
            return None

        adapter = MicrosoftUFOAdapter(
            com_adapter=WinCOMAppAdapter(com_connector=connector),
            knowledge_path=self.knowledge_path,
        )
        res_xls = adapter.execute_com_operation(application="EXCEL.EXE", operation="read_sheet_preview")
        self.assertTrue(res_xls["ok"])
        self.assertEqual(res_xls["workbook"], "Budget.xlsx")
        self.assertEqual(res_xls["rows_preview"][0], ["ColA", "ColB"])

        res_ins = adapter.execute_com_operation(
            application="excel",
            operation="insert_table",
            params={"table": [["H1", "H2"], [10, 20]], "start_row": 2, "start_col": 1},
        )
        self.assertTrue(res_ins["ok"])
        self.assertEqual(res_ins["rows_written"], 2)

        res_doc = adapter.execute_com_operation(application="WINWORD.EXE", operation="read_document_summary")
        self.assertTrue(res_doc["ok"])
        self.assertEqual(res_doc["document"], "Spec.docx")

        res_ppt = adapter.execute_com_operation(application="POWERPNT.EXE", operation="read_slides_summary")
        self.assertTrue(res_ppt["ok"])
        self.assertEqual(res_ppt["slide_count"], 7)

    def test_visual_hybrid_iou_merge_and_stale_frame_guard(self):
        self.assertGreater(compute_bbox_iou((10, 10, 100, 50), (12, 12, 98, 48)), 0.7)

        def fake_visual(_obs, _frame, _app):
            return [
                # Overlaps UIA button -> must be deduplicated in favor of UIA
                {"control_type": "Button", "name": "VisualDup", "bbox": [12, 12, 98, 48]},
                # Non-overlapping custom canvas control -> must be added
                {"control_type": "Custom", "name": "Custom Canvas Node", "bbox": [200, 300, 320, 360]},
            ]

        hybrid = VisualHybridGroundingFallback(visual_detector=fake_visual, iou_merge_threshold=0.5)
        now = time.time()
        res = hybrid.discover_with_fallback(
            uia_elements=[{"name": "Native Save", "control_type": "Button", "bbox": [10, 10, 100, 50]}],
            observation={"ok": True, "captured_at": now, "screen_width": 1920, "screen_height": 1080},
            query="Custom Canvas Node",
        )
        self.assertTrue(res["ok"])
        self.assertEqual(res["uia_count"], 1)
        self.assertEqual(res["visual_added_count"], 1)
        self.assertEqual(res["best"]["id"], "ufo_v1")
        self.assertEqual(res["best"]["center_x"], 260)
        self.assertEqual(res["best"]["center_y"], 330)

        stale = hybrid.discover_with_fallback(
            uia_elements=[],
            observation={"ok": True, "captured_at": now - 30.0},
            query="Custom Canvas Node",
            max_observation_age_seconds=5.0,
        )
        self.assertFalse(stale["ok"])
        self.assertEqual(stale["status"], "stale_screenshot")

        unconfigured = VisualHybridGroundingFallback(visual_detector=None)
        denied = unconfigured.discover_with_fallback(
            uia_elements=[],
            observation={"ok": True, "captured_at": now},
            query="Any",
        )
        self.assertFalse(denied["ok"])
        self.assertEqual(denied["status"], "visual_grounding_unavailable")

    def test_knowledge_store_privacy_and_restart_persistence(self):
        store = UFOKnowledgeStore(path=self.knowledge_path)
        store.record_trace(
            application="EXCEL.EXE",
            operation="read_sheet_preview",
            driver=DRIVER_UFO_COM,
            ok=True,
            latency_ms=4.5,
            control_hint="Bearer sk-secretToken1234567890abcdef",
            detail="password=my_secret_pass",
        )
        raw_text = self.knowledge_path.read_text(encoding="utf-8")
        self.assertNotIn("my_secret_pass", raw_text)
        self.assertNotIn("sk-secretToken", raw_text)

        reloaded = UFOKnowledgeStore(path=self.knowledge_path)
        guidance = reloaded.lookup_guidance("excel", "read_sheet_preview")
        self.assertEqual(guidance["preferred_driver"], DRIVER_UFO_COM)
        self.assertEqual(len(guidance["traces"]), 1)

    def test_speculative_batch_disabled_by_default_and_safe_when_enabled(self):
        ufo_default = MicrosoftUFOAdapter(knowledge_path=self.knowledge_path)
        disabled = ufo_default.execute_speculative_batch(
            application="notepad",
            steps=[SpeculativeActionStep(operation="click", target="Editor")],
            step_runner=lambda _s: {"ok": True},
        )
        self.assertFalse(disabled["ok"])
        self.assertEqual(disabled["status"], "speculative_batches_disabled")
        self.assertEqual(disabled["executed_steps"], 0)

        ufo = MicrosoftUFOAdapter(knowledge_path=self.knowledge_path, speculative_batches_enabled=True)
        blocked = ufo.execute_speculative_batch(
            application="notepad",
            steps=[
                SpeculativeActionStep(operation="click", target="Editor", expected_snapshot_id="s1"),
                SpeculativeActionStep(operation="submit", target="Send", expected_snapshot_id="s1", sensitive=True),
            ],
            step_runner=lambda _s: {"ok": True},
            user_approved=False,
            current_snapshot_id="s1",
        )
        self.assertFalse(blocked["ok"])
        self.assertEqual(blocked["status"], "approval_required")
        self.assertEqual(blocked["executed_steps"], 0)

        calls = []

        def runner(step):
            calls.append(step.target)
            if len(calls) == 1:
                return {"ok": False, "status": "target_disabled"}
            return {"ok": True}

        aborted = ufo.execute_speculative_batch(
            application="notepad",
            steps=[
                SpeculativeActionStep(operation="click", target="Step1"),
                SpeculativeActionStep(operation="click", target="Step2"),
            ],
            step_runner=runner,
        )
        self.assertFalse(aborted["ok"])
        self.assertEqual(aborted["aborted_at_step"], 0)
        self.assertEqual(calls, ["Step1"])

    def test_live_validation_runner_fails_closed_when_desktop_isolated(self):
        import live_ufo_validation

        with mock.patch("live_ufo_validation.desktop_apps.check_interactive_desktop_access", return_value={
            "ok": False,
            "status": "isolated_desktop_session",
            "reason": "isolated_desktop_name",
            "desktop_name": "exebox-TEST",
        }):
            res = live_ufo_validation.run_validation(allow_live=True)
        self.assertFalse(res["ok"])
        self.assertEqual(res["classification"], "LIVE_FAIL")
        self.assertEqual(res["reason"], "isolated_desktop_session")
        self.assertFalse(res["speculative_batches_enabled"])

    def test_universal_controller_routes_agent_desktop_wincom_and_visual_fallback(self):
        now = time.time()
        fake_excel = _FakeExcelApp()
        ufo = MicrosoftUFOAdapter(
            com_adapter=WinCOMAppAdapter(com_connector=lambda _clsid: fake_excel),
            visual_fallback=VisualHybridGroundingFallback(
                visual_detector=lambda _obs, _bytes, _app: [
                    {"control_type": "Custom", "name": "Canvas Deploy", "bbox": [100, 200, 180, 240]}
                ]
            ),
            knowledge_path=self.knowledge_path,
        )
        executed_coords = []
        controller = UniversalUIController(
            resource_registry=ResourceOwnershipRegistry(),
            interactive_checker=lambda: {"ok": True, "status": "interactive_desktop_ready"},
            desktop_discoverer=lambda app, **_kw: {
                "ok": True,
                "hwnd": 404 if "excel" in app.casefold() else 505,
                "pid": 4444,
                "image": f"{app}.exe",
                "app_version": "1.0",
            },
            uia_inspector=_FakeInspector(invoke_ok=False),
            agent_desktop_driver=_FakeAgentDesktop(available=True, elements=[
                {"ref_id": "@s1:e1", "role": "button", "name": "Submit"}
            ]),
            ufo_adapter=ufo,
            pattern_memory=UIPatternMemory(self.pattern_path),
            screen_observer=lambda: (
                {
                    "ok": True,
                    "captured_at": now,
                    "screen_width": 1920,
                    "screen_height": 1080,
                    "frame_width": 1920,
                    "frame_height": 1080,
                    "dpi_scale": 1.0,
                },
                b"png",
            ),
            desktop_executor=lambda action, **kw: executed_coords.append((action, kw)) or {
                "ok": True,
                "status": "executed",
                "hwnd": kw.get("expected_hwnd"),
            },
        )

        # 1. Excel routes to native WinCOM via CapabilityRouter
        res_com = controller.perform_operation(
            task_id="t-com",
            application="excel",
            operation="read_sheet_preview",
        )
        self.assertTrue(res_com["ok"])
        self.assertEqual(res_com["driver"], DRIVER_UFO_COM)
        self.assertEqual(res_com["route"]["selected_driver"], DRIVER_UFO_COM)

        # 2. Standard app routes to AgentDesktopDriver @ref primary
        res_ad = controller.perform_operation(
            task_id="t-ad",
            application="notepad",
            operation="click",
            target="Submit",
        )
        self.assertTrue(res_ad["ok"])
        self.assertEqual(res_ad["driver"], DRIVER_AGENT_DESKTOP)

        # 3. Missing from UIA on custom Electron surface falls back safely to UFO hybrid visual grounding
        res_vis = controller.perform_operation(
            task_id="t-vis",
            application="code",
            operation="click",
            target="Canvas Deploy",
        )
        self.assertTrue(res_vis["ok"])
        self.assertEqual(res_vis["driver"], DRIVER_UFO_HYBRID)
        self.assertEqual(executed_coords[-1][1]["x"], 140)
        self.assertEqual(executed_coords[-1][1]["y"], 220)

        metrics = controller.get_performance_metrics()
        self.assertIn("microsoft_ufo", metrics)
        self.assertIn("capability_router", metrics)
        self.assertEqual(metrics["capability_router"]["exclusive_lock_conflicts"], 0)

    def test_benchmark_agent_desktop_vs_microsoft_ufo_metrics(self):
        """MOCK_ONLY structured benchmark comparing AgentDesktopDriver vs MicrosoftUFOAdapter."""
        iterations = 40
        now = time.time()
        fake_excel = _FakeExcelApp()
        ad_driver = _FakeAgentDesktop(available=True)
        ufo = MicrosoftUFOAdapter(
            com_adapter=WinCOMAppAdapter(com_connector=lambda _clsid: fake_excel),
            visual_fallback=VisualHybridGroundingFallback(
                visual_detector=lambda _obs, _bytes, _app: [
                    {"control_type": "Button", "name": "Submit", "bbox": [10, 10, 90, 40]}
                ]
            ),
            knowledge_path=self.knowledge_path,
        )
        ctrl = UniversalUIController(
            resource_registry=ResourceOwnershipRegistry(),
            interactive_checker=lambda: {"ok": True, "status": "interactive_desktop_ready"},
            desktop_discoverer=lambda app, **_kw: {"ok": True, "hwnd": 700, "pid": 7000, "image": app},
            uia_inspector=_FakeInspector(invoke_ok=False),
            agent_desktop_driver=ad_driver,
            ufo_adapter=ufo,
            pattern_memory=UIPatternMemory(self.pattern_path),
            screen_observer=lambda: ({"ok": True, "captured_at": now, "screen_width": 1920, "screen_height": 1080}, b"png"),
            desktop_executor=lambda action, **kw: {"ok": True, "status": "executed"},
        )

        tracemalloc.start()
        t_cpu0 = time.process_time()
        t_ad0 = time.perf_counter()
        for idx in range(iterations):
            ctrl.discover_ui(application="notepad", control_intent="Submit", hwnd=700, pid=7000)
            ctrl.perform_operation(task_id=f"bench-ad-{idx}", application="notepad", operation="click", target="Submit")
        ad_wall_ms = ((time.perf_counter() - t_ad0) * 1000.0) / iterations
        ad_cpu_ms = ((time.process_time() - t_cpu0) * 1000.0) / iterations
        _, ad_peak_mem = tracemalloc.get_traced_memory()
        tracemalloc.stop()

        tracemalloc.start()
        t_cpu1 = time.process_time()
        t_ufo0 = time.perf_counter()
        for _ in range(iterations):
            ufo.discover_hybrid_controls(
                application="code",
                uia_elements=[],
                observation={"ok": True, "captured_at": time.time()},
                query="Submit",
            )
            ufo.execute_com_operation(application="EXCEL.EXE", operation="read_sheet_preview")
        ufo_wall_ms = ((time.perf_counter() - t_ufo0) * 1000.0) / iterations
        ufo_cpu_ms = ((time.process_time() - t_cpu1) * 1000.0) / iterations
        _, ufo_peak_mem = tracemalloc.get_traced_memory()
        tracemalloc.stop()

        self.assertGreaterEqual(ad_wall_ms, 0.0)
        self.assertGreaterEqual(ufo_wall_ms, 0.0)
        self.assertGreater(ad_peak_mem, 0)
        self.assertGreater(ufo_peak_mem, 0)
        print(
            f"[BENCHMARK MOCK_ONLY] iterations={iterations} "
            f"AgentDesktop(wall_ms={ad_wall_ms:.3f}, cpu_ms={ad_cpu_ms:.3f}, peak_kb={ad_peak_mem/1024:.1f}, model_calls_per_action=0) "
            f"MicrosoftUFOAdapter(wall_ms={ufo_wall_ms:.3f}, cpu_ms={ufo_cpu_ms:.3f}, peak_kb={ufo_peak_mem/1024:.1f}, model_calls_per_action=0)"
        )

    def test_office_check_normalizes_tuple_dict_and_fails_closed_on_malformed(self):
        import live_ufo_validation

        fake_excel = _FakeExcelApp()
        fake_word = mock.Mock(ActiveDocument=_FakeWordDoc())
        fake_ppt = _FakePowerPointApp()

        def connector(clsid):
            if clsid == "Excel.Application":
                return fake_excel
            if clsid == "Word.Application":
                return fake_word
            if clsid == "PowerPoint.Application":
                return fake_ppt
            return None

        ufo = MicrosoftUFOAdapter(
            com_adapter=WinCOMAppAdapter(com_connector=connector),
            knowledge_path=self.knowledge_path,
        )

        # 1. Successful tuple (procs, wins, elapsed_ms): Excel has verified HWND, Word has process only (no HWND), PowerPoint absent
        def ok_tuple_enum(app_exe):
            if app_exe == "EXCEL.EXE":
                return (
                    [{"pid": 111, "exe": "EXCEL.EXE", "image": "C:\\Office\\EXCEL.EXE"}],
                    [{"hwnd": 9001, "title": "Budget.xlsx - Excel", "visible": True}],
                    1.25,
                )
            if app_exe == "WINWORD.EXE":
                return (
                    [{"pid": 222, "exe": "WINWORD.EXE", "image": "C:\\Office\\WINWORD.EXE"}],
                    [{"hwnd": 9002, "title": "Other Window"}],
                    1.1,
                )
            return ([], [], 0.8)

        res_tuple = live_ufo_validation._run_office_readonly_and_temp_check(
            ufo,
            enumerator=ok_tuple_enum,
            window_pid_resolver=lambda hwnd: 111 if hwnd == 9001 else 999,
        )
        self.assertEqual(res_tuple["EXCEL.EXE"]["status"], "LIVE_PASS")
        self.assertEqual(res_tuple["EXCEL.EXE"]["verified_hwnds"], [9001])
        self.assertEqual(res_tuple["WINWORD.EXE"]["status"], "NOT_TESTED")
        self.assertEqual(res_tuple["WINWORD.EXE"]["reason"], "no_existing_live_instance")
        self.assertEqual(res_tuple["POWERPNT.EXE"]["status"], "NOT_TESTED")

        # 2. Unsuccessful tuple results must fail closed (NEVER treated as empty process list)
        for bad_tuple in (
            (False, "EnumWindows failed", 0.0),
            (None, [], 0.0),
        ):
            res_err = live_ufo_validation._run_office_readonly_and_temp_check(
                ufo,
                enumerator=lambda _app, bt=bad_tuple: bt,
            )
            for app_exe in ("EXCEL.EXE", "WINWORD.EXE", "POWERPNT.EXE"):
                self.assertEqual(res_err[app_exe]["status"], "LIVE_FAIL")
                self.assertEqual(res_err[app_exe]["reason"], "unsuccessful_enumeration_tuple")

        # 3. Malformed tuples and non-dict / invalid entries must fail closed
        malformed_cases = [
            ("only_one_item",),
            ([], "wins_not_a_list", 1.0),
            (["not_a_dict"], [], 1.0),
            ([{"pid": "not_int"}], [], 1.0),
            ([{"pid": 10}], [{"hwnd": "bad_hwnd"}], 1.0),
            ([], [], True),
            "raw_string_result",
        ]
        for bad_shape in malformed_cases:
            res_mal = live_ufo_validation._run_office_readonly_and_temp_check(
                ufo,
                enumerator=lambda _app, bs=bad_shape: bs,
            )
            for app_exe in ("EXCEL.EXE", "WINWORD.EXE", "POWERPNT.EXE"):
                self.assertEqual(res_mal[app_exe]["status"], "LIVE_FAIL")

        # 4. Dictionary results (success with HWND, empty list, failed ok=False, missing processes)
        def dict_enum(app_exe):
            if app_exe == "EXCEL.EXE":
                return {"ok": True, "processes": [{"pid": 333, "hwnds": [8001]}]}
            if app_exe == "WINWORD.EXE":
                return {"ok": False, "status": "access_denied"}
            return {"ok": True, "processes": []}

        res_dict = live_ufo_validation._run_office_readonly_and_temp_check(
            ufo,
            enumerator=dict_enum,
            window_pid_resolver=lambda _hwnd: None,
        )
        self.assertEqual(res_dict["EXCEL.EXE"]["status"], "LIVE_PASS")
        self.assertEqual(res_dict["EXCEL.EXE"]["verified_hwnds"], [8001])
        self.assertEqual(res_dict["WINWORD.EXE"]["status"], "LIVE_FAIL")
        self.assertEqual(res_dict["WINWORD.EXE"]["reason"], "access_denied")
        self.assertEqual(res_dict["POWERPNT.EXE"]["status"], "NOT_TESTED")

    def test_notepad_editor_locator_handles_textfield_raw_tree_stale_and_save_readback(self):
        import live_ufo_validation

        # 1. Realistic Windows 11 Notepad UIA snapshot: editor uses role='textfield' (missing from old filter)
        snap_win11 = {
            "ok": True,
            "snapshot_id": "s10",
            "elements": [
                {"ref_id": "@s10:e1", "role": "button", "name": "File"},
                {"ref_id": "@s10:e2", "role": "textfield", "name": "Find", "states": ["enabled", "visible"], "bounds": {"width": 120, "height": 24}},
                {"ref_id": "@s10:e3", "role": "textfield", "name": "RichEditD2DPT Text Editor", "states": ["enabled", "visible"], "available_actions": ["TypeText", "SetValue"], "bounds": {"width": 900, "height": 600}},
                {"ref_id": "@s10:e4", "role": "document", "name": "Disabled Overlay", "states": ["disabled", "visible"], "bounds": {"width": 950, "height": 650}},
            ],
        }
        picked = live_ufo_validation._select_notepad_editor_control(snap_win11)
        self.assertTrue(picked["ok"])
        self.assertEqual(picked["ref_id"], "@s10:e3")

        # 2. Malformed & stale refs must be rejected fail-closed
        snap_bad_refs = {
            "ok": True,
            "snapshot_id": "s11",
            "elements": [
                {"ref_id": "e1", "role": "textfield", "name": "BareRef"},
                {"ref_id": "@s_old:e2", "role": "textfield", "name": "StaleSnapRef"},
                {"ref_id": "@s11:e3", "role": "textfield", "name": "ReadOnlyDoc", "states": ["readonly"]},
            ],
        }
        rejected = live_ufo_validation._select_notepad_editor_control(snap_bad_refs)
        self.assertFalse(rejected["ok"])
        self.assertEqual(rejected["stage"], "find_editor")

        # 3. Full Notepad temp flow verifies PID/HWND ownership, writes only to temp file, and verifies readback
        class _NotepadFakeDriver(_FakeAgentDesktop):
            def list_windows(self, *, app=None):
                return {
                    "ok": True,
                    "windows": [
                        {"id": "hwnd:100", "hwnd": 100, "pid": 1111, "title": "MyPrivateUserDoc.txt - Notepad"},
                        {"id": "hwnd:200", "hwnd": 200, "pid": 2222, "title": "aiforge_live_notepad_temp - Notepad"},
                    ],
                }

            def snapshot(self, *, app=None, window_id=None, **kwargs):
                self._snapshot_window_seen = window_id
                return {
                    "ok": True,
                    "snapshot_id": "s20",
                    "elements": [
                        {"ref_id": "@s20:e7", "role": "textfield", "name": "Text Editor", "states": ["enabled", "visible"], "available_actions": ["TypeText"]},
                    ],
                }

            def focus_control(self, ref_id):
                return {"ok": True, "ref": ref_id}

            def type_ref(self, ref_id, text, *, app=None, window_id=None):
                self._typed_payload = text
                return {"ok": True, "status": "type_verified", "ref_id": ref_id}

        drv = _NotepadFakeDriver()
        fake_proc = mock.Mock(pid=2222, terminate=mock.Mock(), wait=mock.Mock())
        with tempfile.TemporaryDirectory() as tmp_d:
            res_np = live_ufo_validation._run_notepad_validation(
                drv,
                Path(tmp_d),
                launcher=lambda _cmd: fake_proc,
                pid_resolver=lambda hwnd: 2222 if hwnd == 200 else 1111,
                window_validator=lambda hwnd: hwnd in (100, 200),
                save_fn=lambda win, path: (
                    path.write_text(drv._typed_payload, encoding="utf-8"),
                    {"ok": True, "hwnd": win.get("_verified_hwnd")},
                )[1],
                sleep_fn=lambda _s: None,
            )
        self.assertEqual(res_np["status"], "LIVE_PASS")
        self.assertEqual(drv._snapshot_window_seen, "hwnd:200")
        self.assertTrue(res_np["saved_verified"])
        self.assertEqual(res_np["editor_role"], "textfield")

        # Fail closed if saved file readback mismatches typed text
        with tempfile.TemporaryDirectory() as tmp_d2:
            res_mismatch = live_ufo_validation._run_notepad_validation(
                drv,
                Path(tmp_d2),
                launcher=lambda _cmd: fake_proc,
                pid_resolver=lambda hwnd: 2222 if hwnd == 200 else 1111,
                window_validator=lambda hwnd: hwnd in (100, 200),
                save_fn=lambda _win, _path: {"ok": True},
                sleep_fn=lambda _s: None,
            )
        self.assertEqual(res_mismatch["status"], "LIVE_FAIL")
        self.assertEqual(res_mismatch["stage"], "verify_saved_file")

    def test_aggregate_classification_rss_unavailable_and_unmeasured_clicks(self):
        import live_ufo_validation

        # Mandatory notepad fail + office NOT_TESTED MUST NOT become LIVE_PASS
        agg_fail_notepad = live_ufo_validation._classify_validation_results({
            "notepad": {"status": "LIVE_FAIL"},
            "explorer": {"status": "LIVE_PASS", "uia_status": "LIVE_PASS", "com_status": "LIVE_PASS"},
            "office": {
                "EXCEL.EXE": {"status": "NOT_TESTED"},
                "WINWORD.EXE": {"status": "NOT_TESTED"},
                "POWERPNT.EXE": {"status": "NOT_TESTED"},
            },
            "electron": {"status": "NOT_TESTED"},
            "multi_window_and_restart_recovery": {"status": "LIVE_PASS"},
        })
        self.assertFalse(agg_fail_notepad["ok"])
        self.assertEqual(agg_fail_notepad["classification"], "PARTIAL_PASS")
        self.assertEqual(agg_fail_notepad["summary"]["live_pass"], 2)
        self.assertEqual(agg_fail_notepad["summary"]["not_tested"], 4)

        # All checks failing -> LIVE_FAIL
        agg_all_fail = live_ufo_validation._classify_validation_results({
            "notepad": {"status": "LIVE_FAIL"},
            "explorer": {"status": "LIVE_FAIL"},
            "office": {"EXCEL.EXE": {"status": "NOT_TESTED"}},
            "electron": {"status": "NOT_TESTED"},
            "multi_window_and_restart_recovery": {"status": "LIVE_FAIL"},
        })
        self.assertFalse(agg_all_fail["ok"])
        self.assertEqual(agg_all_fail["classification"], "LIVE_FAIL")

        # All mandatory passing -> LIVE_PASS while preserving not_tested optional count
        agg_pass = live_ufo_validation._classify_validation_results({
            "notepad": {"status": "LIVE_PASS"},
            "explorer": {"status": "LIVE_PASS"},
            "office": {"EXCEL.EXE": {"status": "NOT_TESTED"}},
            "electron": {"status": "NOT_TESTED"},
            "multi_window_and_restart_recovery": {"status": "LIVE_PASS"},
        })
        self.assertTrue(agg_pass["ok"])
        self.assertEqual(agg_pass["classification"], "LIVE_PASS")
        self.assertEqual(agg_pass["summary"]["not_tested"], 2)

        # Unmeasured click metrics never report accuracy or fake click latency
        fake_drv = _FakeAgentDesktop()
        comp = live_ufo_validation._build_driver_comparison(fake_drv, MicrosoftUFOAdapter())
        self.assertEqual(comp["agent_desktop"]["click_verify_count"], 0)
        self.assertIsNone(comp["agent_desktop"]["click_verify_avg_ms"])
        self.assertIsNone(comp["agent_desktop"]["click_accuracy"])
        self.assertEqual(comp["agent_desktop"]["click_accuracy_status"], "unmeasured")

        # Unavailable RSS reports None/unavailable instead of 0.0
        with mock.patch("live_ufo_validation.psutil", None), mock.patch("live_ufo_validation.os.name", "posix"):
            proc_snap = live_ufo_validation._measure_process_snapshot()
        self.assertIsNone(proc_snap["rss_mb"])
        self.assertEqual(proc_snap["rss_status"], "unavailable")

    def test_notepad_semantic_set_value_and_policy_denied_limitation_and_explorer_uia_post_launch(self):
        import live_ufo_validation

        fake_proc = mock.Mock(pid=4242, terminate=mock.Mock(), wait=mock.Mock())

        # 1. Element exposing ValuePattern SetValue succeeds cleanly via headless semantic set_value_ref
        class _SetValueDriver(_FakeAgentDesktop):
            def list_windows(self, *, app=None):
                return {"ok": True, "windows": [{"id": "hwnd:501", "hwnd": 501, "pid": 4242, "title": "aiforge_live_notepad_x - Notepad"}]}

            def snapshot(self, *, app=None, window_id=None, **kwargs):
                return {
                    "ok": True,
                    "snapshot_id": "s30",
                    "elements": [
                        {
                            "ref_id": "@s30:e1",
                            "role": "textfield",
                            "name": "Text Editor",
                            "states": ["enabled", "visible"],
                            "available_actions": ["SetValue", "SetFocus"],
                        }
                    ],
                }

            def set_value_ref(self, ref_id, value, *, app=None, window_id=None):
                self._written = value
                return {"ok": True, "status": "value_set_verified", "ref_id": ref_id}

        drv_sv = _SetValueDriver()
        with tempfile.TemporaryDirectory() as tmp_d:
            res_sv = live_ufo_validation._run_notepad_validation(
                drv_sv,
                Path(tmp_d),
                launcher=lambda _cmd: fake_proc,
                pid_resolver=lambda _hwnd: 4242,
                window_validator=lambda hwnd: hwnd == 501,
                save_fn=lambda win, p: (p.write_text(drv_sv._written, encoding="utf-8"), {"ok": True})[1],
                sleep_fn=lambda _s: None,
            )
        self.assertEqual(res_sv["status"], "LIVE_PASS")
        self.assertEqual(res_sv["text_method"], "semantic_set_value")

        # 2. Unsupported semantic actions (RichEditD2DPT returning POLICY_DENIED on headless type_ref, SetValue absent)
        #    MUST fail closed without weakening policy or calling focus-steal
        class _PolicyDeniedDriver(_FakeAgentDesktop):
            def list_windows(self, *, app=None):
                return {"ok": True, "windows": [{"id": "hwnd:502", "hwnd": 502, "pid": 4242, "title": "aiforge_live_notepad_y - Notepad"}]}

            def snapshot(self, *, app=None, window_id=None, **kwargs):
                return {
                    "ok": True,
                    "snapshot_id": "s31",
                    "elements": [
                        {
                            "ref_id": "@s31:e1",
                            "role": "textfield",
                            "name": "RichEditD2DPT",
                            "states": ["enabled", "visible"],
                            "available_actions": [],
                        }
                    ],
                }

            def set_value_ref(self, ref_id, value, *, app=None, window_id=None):
                return {"ok": False, "status": "control_not_found", "error_code": "ACTION_NOT_SUPPORTED"}

            def type_ref(self, ref_id, text, *, app=None, window_id=None):
                return {"ok": False, "status": "user_intervention_required", "error_code": "POLICY_DENIED"}

        drv_denied = _PolicyDeniedDriver()
        with tempfile.TemporaryDirectory() as tmp_d2:
            res_denied = live_ufo_validation._run_notepad_validation(
                drv_denied,
                Path(tmp_d2),
                launcher=lambda _cmd: fake_proc,
                pid_resolver=lambda _hwnd: 4242,
                window_validator=lambda hwnd: hwnd == 502,
                save_fn=lambda _w, _p: {"ok": True},
                sleep_fn=lambda _s: None,
            )
        self.assertEqual(res_denied["status"], "LIVE_FAIL")
        self.assertIn(res_denied["error_code"], ("ACTION_NOT_SUPPORTED", "POLICY_DENIED"))
        self.assertIn("limitation", res_denied)

        # 3. Explorer validation: post-launch UIA discovery succeeds when Explorer window appears after open,
        #    and never fakes UIA LIVE_PASS when list_windows finds 0 windows even if Shell COM succeeds.
        fake_shell = mock.Mock()
        fake_shell.Windows.return_value = [mock.Mock(LocationURL="file:///C:/temp")]
        ufo = MicrosoftUFOAdapter(
            com_adapter=WinCOMAppAdapter(com_connector=lambda _cls: fake_shell),
            knowledge_path=self.knowledge_path,
        )

        class _ExplorerDriverPostLaunch(_FakeAgentDesktop):
            def __init__(self, post_launch_windows):
                super().__init__()
                self._calls = 0
                self._post = post_launch_windows

            def list_windows(self, *, app=None):
                self._calls += 1
                if self._calls == 1:
                    return {"ok": True, "windows": []}
                return {"ok": True, "windows": list(self._post)}

        with tempfile.TemporaryDirectory() as tmp_exp:
            res_exp_ok = live_ufo_validation._run_explorer_validation(
                _ExplorerDriverPostLaunch([{"id": "hwnd:777", "pid": 909, "app": "explorer.exe", "title": Path(tmp_exp).name}]),
                ufo,
                Path(tmp_exp),
                enumerator=lambda _exe: ([{"pid": 909, "exe": "explorer.exe", "image": "C:\\Windows\\explorer.exe"}], [{"hwnd": 777, "pid": 909}], 1.0),
                launcher=lambda _cmd: mock.Mock(pid=910, terminate=mock.Mock(), wait=mock.Mock()),
                sleep_fn=lambda _s: None,
            )
            self.assertEqual(res_exp_ok["status"], "LIVE_PASS")
            self.assertEqual(res_exp_ok["uia_status"], "LIVE_PASS")
            self.assertEqual(res_exp_ok["com_status"], "LIVE_PASS")
            self.assertEqual(res_exp_ok["uia_windows"], 1)

            # UIA returns 0 -> COM cannot mask UIA failure
            res_exp_partial = live_ufo_validation._run_explorer_validation(
                _ExplorerDriverPostLaunch([]),
                ufo,
                Path(tmp_exp),
                enumerator=lambda _exe: ([{"pid": 909, "exe": "explorer.exe", "image": "C:\\Windows\\explorer.exe"}], [], 1.0),
                launcher=lambda _cmd: mock.Mock(pid=910, terminate=mock.Mock(), wait=mock.Mock()),
                sleep_fn=lambda _s: None,
            )
            self.assertEqual(res_exp_partial["status"], "PARTIAL_PASS")
            self.assertEqual(res_exp_partial["uia_status"], "LIVE_FAIL")
            self.assertEqual(res_exp_partial["com_status"], "LIVE_PASS")
            self.assertEqual(res_exp_partial["uia_windows"], 0)

    def test_notepad_w_hwnd_corroboration_revalidation_and_semantic_save(self):
        import live_ufo_validation

        fake_proc = mock.Mock(pid=8888, terminate=mock.Mock(), wait=mock.Mock())

        # 1. AgentDesktop real "w-<hwnd>" format (no "hwnd" key) -> verified + semantic File->Save -> disk readback
        class _WFormatSemanticSaveDriver(_FakeAgentDesktop):
            def __init__(self):
                super().__init__()
                self.written_file: Path | None = None
                self.clicked_refs: list[str] = []

            def list_windows(self, *, app=None):
                return {
                    "ok": True,
                    "windows": [{"id": "w-98765", "pid": 8888, "app": "notepad.exe", "title": "temp - Notepad"}],
                }

            def snapshot(self, *, app=None, window_id=None, **kwargs):
                self._window_scoped = window_id
                return {
                    "ok": True,
                    "snapshot_id": "s40",
                    "elements": [
                        {"ref_id": "@s40:e1", "role": "textfield", "name": "Text Editor", "states": ["enabled", "visible"], "available_actions": ["SetValue"]},
                        {"ref_id": "@s40:e2", "role": "menuitem", "name": "File", "states": ["enabled", "visible"], "available_actions": ["Click"]},
                    ],
                }

            def set_value_ref(self, ref_id, value, *, app=None, window_id=None):
                self._payload = value
                return {
                    "ok": True,
                    "status": "value_set_verified",
                    "ref_id": ref_id,
                    "fresh_snapshot": {
                        "ok": True,
                        "snapshot_id": "s41",
                        "elements": [
                            {"ref_id": "@s41:e1", "role": "textfield", "name": "Text Editor", "states": ["enabled", "visible"], "available_actions": ["SetValue"]},
                            {"ref_id": "@s41:e2", "role": "menuitem", "name": "File", "states": ["enabled", "visible"], "available_actions": ["Click"]},
                        ],
                    },
                }

            def click_ref(self, ref_id, *, app=None, window_id=None):
                self.clicked_refs.append(ref_id)
                if ref_id == "@s41:e2":
                    return {
                        "ok": True,
                        "status": "click_verified",
                        "fresh_snapshot": {
                            "ok": True,
                            "snapshot_id": "s42",
                            "elements": [
                                {"ref_id": "@s42:e5", "role": "menuitem", "name": "Save\tCtrl+S", "states": ["enabled", "visible"], "available_actions": ["Click"]},
                            ],
                        },
                    }
                if ref_id == "@s42:e5" and self.written_file is not None:
                    self.written_file.write_text(self._payload, encoding="utf-8")
                    return {"ok": True, "status": "click_verified"}
                return {"ok": False, "status": "action_failed"}

        drv_sem = _WFormatSemanticSaveDriver()
        with tempfile.TemporaryDirectory() as tmp_sem:
            tmp_path = Path(tmp_sem)
            def _launch_and_bind(cmd):
                drv_sem.written_file = Path(cmd[1])
                return fake_proc

            res_sem = live_ufo_validation._run_notepad_validation(
                drv_sem,
                tmp_path,
                launcher=_launch_and_bind,
                pid_resolver=lambda hwnd: 8888 if hwnd == 98765 else None,
                window_validator=lambda hwnd: hwnd == 98765,
                sleep_fn=lambda _s: None,
            )
        self.assertEqual(res_sem["status"], "LIVE_PASS")
        self.assertEqual(res_sem["hwnd"], 98765)
        self.assertEqual(res_sem["pid"], 8888)
        self.assertEqual(drv_sem._window_scoped, "w-98765")
        self.assertEqual(drv_sem.clicked_refs, ["@s41:e2", "@s42:e5"])
        self.assertTrue(res_sem["saved_verified"])

        # 2. Synthetic window ID ("syn-999"), PID mismatch, and HWND mismatch MUST fail closed
        for bad_win, bad_pid_res, bad_valid, expected_reason in [
            ({"id": "syn-999", "pid": 8888, "title": "aiforge_live_notepad - Notepad"}, lambda _h: 8888, lambda _h: True, "missing_or_synthetic_hwnd"),
            ({"id": "w-98765", "pid": 8888, "title": "aiforge_live_notepad - Notepad"}, lambda _h: 9999, lambda _h: True, "pid_hwnd_mismatch"),
            ({"id": "w-98765", "pid": 7777, "title": "aiforge_live_notepad - Notepad"}, lambda _h: 7777, lambda _h: True, "pid_mismatch"),
            ({"id": "w-98765", "pid": 8888, "title": "aiforge_live_notepad - Notepad"}, lambda _h: 8888, lambda _h: False, "invalid_or_closed_hwnd"),
        ]:
            hwnd_v, pid_v, st_v = live_ufo_validation._verify_hwnd_ownership(
                bad_win,
                launched_pid=8888,
                pid_resolver=bad_pid_res,
                window_validator=bad_valid,
                image_resolver=lambda _p: "C:\\Windows\\System32\\other.exe",
            )
            self.assertIsNone(hwnd_v)
            self.assertIsNone(pid_v)
            self.assertEqual(st_v, expected_reason)

        # Synthetic ID rejected at run level with save_requires_verified_hwnd
        class _SyntheticDriver(_FakeAgentDesktop):
            def list_windows(self, *, app=None):
                return {"ok": True, "windows": [{"id": "syn-999", "pid": 8888, "title": "Untitled - Notepad"}]}

        with tempfile.TemporaryDirectory() as tmp_syn:
            res_syn = live_ufo_validation._run_notepad_validation(
                _SyntheticDriver(),
                Path(tmp_syn),
                launcher=lambda _c: fake_proc,
                sleep_fn=lambda _s: None,
            )
        self.assertEqual(res_syn["status"], "LIVE_FAIL")
        self.assertEqual(res_syn["stage"], "save_requires_verified_hwnd")

        # 3. Notepad restarted / HWND stale immediately before Save -> fail closed before Save!
        class _RestartBetweenTypeAndSaveDriver(_WFormatSemanticSaveDriver):
            def __init__(self):
                super().__init__()
                self._list_calls = 0

            def list_windows(self, *, app=None):
                self._list_calls += 1
                if self._list_calls == 1:
                    return {"ok": True, "windows": [{"id": "w-98765", "pid": 8888, "title": "Notepad"}]}
                # Simulate Notepad closed and reopened with new HWND/PID before Save!
                return {"ok": True, "windows": [{"id": "w-11111", "pid": 9999, "title": "Notepad"}]}

        drv_restart = _RestartBetweenTypeAndSaveDriver()
        with tempfile.TemporaryDirectory() as tmp_rst:
            res_rst = live_ufo_validation._run_notepad_validation(
                drv_restart,
                Path(tmp_rst),
                launcher=lambda _c: fake_proc,
                pid_resolver=lambda hwnd: 8888 if hwnd == 98765 else 9999,
                window_validator=lambda _h: True,
                sleep_fn=lambda _s: None,
            )
        self.assertEqual(res_rst["status"], "LIVE_FAIL")
        self.assertEqual(res_rst["stage"], "stale_window_identity_before_save")
        self.assertEqual(drv_restart.clicked_refs, [])

    def test_mcp_ref_id_translation_and_granular_save_failure_diagnostics(self):
        import live_ufo_validation

        # 1. Verify live MCP click_ref sends ref_id (not 'ref') and preserves structured INVALID_ARGS instead of INTERNAL
        drv_live_mcp = AgentDesktopDriver(prefer_mcp=True)
        try:
            with drv_live_mcp._lock:
                drv_live_mcp._snapshots["s_fake"] = {
                    "snapshot_id": "s_fake",
                    "refs": {"@s_fake:e1"},
                    "valid": True,
                }
                drv_live_mcp._active_snapshot_id = "s_fake"
            res_mcp = drv_live_mcp.click_ref("@s_fake:e1", verify_fresh_snapshot=False)
        finally:
            drv_live_mcp.close()
        self.assertFalse(res_mcp["ok"])
        self.assertNotIn("Unknown argument 'ref'", res_mcp.get("message", ""))
        self.assertIn(res_mcp["error_code"], ("SNAPSHOT_NOT_FOUND", "STALE_REF", "INVALID_ARGS"))

        # 2. Verify all distinct save failure categories preserve underlying error codes/details cleanly
        self.assertEqual(
            live_ufo_validation._classify_save_error_category({"error_code": "STALE_REF", "status": "stale_ref"}),
            "stale_reference",
        )
        self.assertEqual(
            live_ufo_validation._classify_save_error_category({"error_code": "ACTION_NOT_SUPPORTED", "status": "action_not_supported"}),
            "action_not_supported",
        )
        self.assertEqual(
            live_ufo_validation._classify_save_error_category({"error_code": "POLICY_DENIED", "status": "user_intervention_required"}),
            "policy_denied",
        )
        self.assertEqual(
            live_ufo_validation._classify_save_error_category({"error_code": "ELEMENT_NOT_FOUND", "status": "control_not_found"}),
            "menu_element_not_found",
        )
        self.assertEqual(
            live_ufo_validation._classify_save_error_category({"error_code": "INTERNAL", "status": "action_failed"}),
            "accessibility_operation_failed",
        )

        # 3. Verify Expand-only File control + menu surface fallback succeeds cleanly
        class _ExpandMenuDriver(_FakeAgentDesktop):
            def __init__(self):
                super().__init__()
                self.expanded = []
                self.clicked = []
                self.surfaces_seen = []

            def snapshot(self, *, app=None, window_id=None, **kwargs):
                surf = kwargs.get("surface", "window")
                self.surfaces_seen.append(surf)
                if surf == "menu":
                    return {
                        "ok": True,
                        "snapshot_id": "s52",
                        "elements": [
                            {"ref_id": "@s52:e9", "role": "menuitem", "name": "Save", "states": ["enabled", "visible"], "available_actions": ["Click"]},
                        ],
                    }
                return {
                    "ok": True,
                    "snapshot_id": "s50",
                    "elements": [
                        {"ref_id": "@s50:e2", "role": "menuitem", "name": "File", "states": ["enabled", "visible"], "available_actions": ["Expand"]},
                    ],
                }

            def expand_ref(self, ref_id, *, app=None, window_id=None):
                self.expanded.append(ref_id)
                return {"ok": True, "status": "expand_verified", "fresh_snapshot": {"ok": True, "snapshot_id": "s51", "elements": []}}

            def click_ref(self, ref_id, *, app=None, window_id=None):
                self.clicked.append(ref_id)
                return {"ok": True, "status": "click_verified"}

        drv_exp = _ExpandMenuDriver()
        res_exp = live_ufo_validation._perform_semantic_notepad_save(
            drv_exp,
            win_id="w-1",
            initial_snapshot={
                "ok": True,
                "snapshot_id": "s50",
                "elements": [
                    {"ref_id": "@s50:e2", "role": "menuitem", "name": "File", "states": ["enabled", "visible"], "available_actions": ["Expand"]},
                ],
            },
        )
        self.assertTrue(res_exp["ok"])
        self.assertEqual(drv_exp.expanded, ["@s50:e2"])
        self.assertEqual(drv_exp.clicked, ["@s52:e9"])
        self.assertIn("menu", drv_exp.surfaces_seen)

        # 4. Verify failure on Save click preserves error_code & menu_element diagnostics
        class _SavePolicyDeniedDriver(_ExpandMenuDriver):
            def click_ref(self, ref_id, *, app=None, window_id=None):
                return {"ok": False, "status": "user_intervention_required", "error_code": "POLICY_DENIED", "message": "Focus fallback denied"}

        res_pd = live_ufo_validation._perform_semantic_notepad_save(
            _SavePolicyDeniedDriver(),
            win_id="w-1",
            initial_snapshot={
                "ok": True,
                "snapshot_id": "s60",
                "elements": [
                    {"ref_id": "@s60:e3", "role": "button", "name": "Save", "states": ["enabled", "visible"], "available_actions": ["Click"]},
                ],
            },
        )
        self.assertFalse(res_pd["ok"])
        self.assertEqual(res_pd["failure_category"], "policy_denied")
        self.assertEqual(res_pd["error_code"], "POLICY_DENIED")
        self.assertEqual(res_pd["menu_element"]["ref_id"], "@s60:e3")


if __name__ == "__main__":
    unittest.main()
