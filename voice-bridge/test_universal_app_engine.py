"""Focused tests for Phase 1 Universal Autonomous Application Engine."""

from __future__ import annotations

import json
import sys
import tempfile
import threading
import time
import unittest
from pathlib import Path

VOICE_BRIDGE_DIR = Path(__file__).resolve().parent
if str(VOICE_BRIDGE_DIR) not in sys.path:
    sys.path.insert(0, str(VOICE_BRIDGE_DIR))

from agent_desktop_driver import AgentDesktopDriver
from autonomous_engineering_delegation import UniversalUIController
from microsoft_ufo_adapter import (
    CapabilityRouter,
    DRIVER_AGENT_DESKTOP,
    DRIVER_CHROME_EXTENSION,
    DRIVER_DESKTOP_CONTROL,
    DRIVER_UFO_COM,
    DRIVER_UFO_HYBRID,
    DRIVER_WINDOWS_UIA,
    MicrosoftUFOAdapter,
    UFOKnowledgeStore,
    VisualHybridGroundingFallback,
)
from universal_app_engine import (
    APP_CATEGORIES,
    UniversalAppCatalog,
    UniversalValidationMatrix,
)


def _make_fake_agent_desktop_state() -> dict:
    return {
        "calls": [],
        "stale_once": False,
        "snapshot_counter": 0,
        "value": "initial",
    }


def _fake_ad_runner_factory(state: dict):
    def _runner(command: str, params: dict) -> dict:
        stdin_text = params.get("_stdin")
        state["calls"].append((command, dict(params), stdin_text))
        if command == "list-windows":
            if state.get("windows") is not None:
                return {"ok": True, "data": {"windows": list(state["windows"])}}
            return {"ok": True, "data": {"windows": [{"id": "w-4242", "title": "Sample Window", "app": params.get("app") or "Notepad"}]}}
        if command == "snapshot":
            state["snapshot_counter"] += 1
            sid = f"snap_{state['snapshot_counter']}"
            children = [
                {
                    "ref_id": f"@{sid}:e1",
                    "role": "textbox",
                    "name": "Editor",
                    "available_actions": ["set-value", "type", "focus"],
                    "states": ["visible", "enabled"],
                },
                {
                    "ref_id": f"@{sid}:e2",
                    "role": "combobox",
                    "name": "Encoding",
                    "available_actions": ["expand", "collapse", "select"],
                    "states": ["visible", "enabled"],
                },
                {
                    "ref_id": f"@{sid}:e3",
                    "role": "pane",
                    "name": "DocumentPane",
                    "available_actions": ["scroll"],
                    "states": ["visible", "enabled"],
                },
            ]
            return {
                "ok": True,
                "data": {
                    "snapshot_id": sid,
                    "ref_count": len(children),
                    "tree": {"role": "window", "name": "Sample Window", "children": children},
                },
            }
        if command == "find":
            sid = f"snap_{max(1, state['snapshot_counter'])}"
            role = (params.get("role") or "").casefold()
            name = (params.get("name") or "").casefold()
            el_role = role or ("combobox" if "encoding" in name else "textbox")
            el_name = params.get("name") or "Editor"
            return {
                "ok": True,
                "data": {
                    "snapshot_id": sid,
                    "matches": [{"ref_id": f"@{sid}:e1", "role": el_role, "name": el_name}],
                },
            }
        if state.get("stale_once") and command in ("click", "expand", "collapse", "select", "scroll", "set-value", "get"):
            state["stale_once"] = False
            return {"ok": False, "error": {"code": "STALE_REF", "message": "Snapshot expired"}}
        if command == "set-value":
            state["value"] = str(stdin_text or "")
            return {"ok": True, "data": {"set": True}}
        if command == "get":
            prop = params.get("property", "value")
            return {"ok": True, "data": {"property": prop, prop: state["value"], "value": state["value"]}}
        if command in ("click", "expand", "collapse", "select", "scroll", "type"):
            if command == "type":
                state["value"] = str(stdin_text or "")
            return {"ok": True, "data": {"command": command, "params": dict(params)}}
        return {"ok": False, "error": {"code": "UNSUPPORTED", "message": f"Unknown command {command}"}}

    return _runner


class UniversalAppEngineTests(unittest.TestCase):
    def test_catalog_discovers_all_ten_categories(self) -> None:
        self.assertEqual(
            set(APP_CATEGORIES),
            {
                "browser",
                "ide_editor",
                "office",
                "file_manager",
                "settings_control_panel",
                "pdf_viewer",
                "electron",
                "communication",
                "media",
                "standard_windows",
            },
        )
        fake_paths = {
            "chrome.exe": r"C:\Program Files\Google\Chrome\Application\chrome.exe",
            "winword.exe": r"C:\Program Files\Microsoft Office\root\Office16\WINWORD.EXE",
            "vlc.exe": r"C:\Program Files\VideoLAN\VLC\vlc.exe",
        }
        catalog = UniversalAppCatalog(
            app_resolver=lambda name: (
                {"ok": True, "target": rf"C:\Windows\System32\{name}.exe"}
                if name in ("notepad", "explorer", "calculator")
                else {"ok": False}
            ),
            registry_scanner=lambda: dict(fake_paths),
            interactive_checker=lambda: {"ok": False, "status": "isolated_desktop_session"},
            process_enumerator=lambda _name: [],
        )
        rows = catalog.discover_installed_inventory()
        by_key = {row["key"]: row for row in rows}
        self.assertTrue(by_key["chrome"]["installed"])
        self.assertTrue(by_key["word"]["installed"])
        self.assertTrue(by_key["word"]["wincom_supported"])
        self.assertTrue(by_key["vlc"]["installed"])
        self.assertTrue(by_key["notepad"]["installed"])
        self.assertFalse(by_key["acrobat"]["installed"])

    def test_profile_application_separates_discovery_from_live_uia(self) -> None:
        state = _make_fake_agent_desktop_state()
        ad = AgentDesktopDriver(prefer_mcp=False, runner=_fake_ad_runner_factory(state))

        # Running process + isolated desktop => must remain discovery_only (uia_supported is None)
        isolated_cat = UniversalAppCatalog(
            app_resolver=lambda _: {"ok": True, "target": r"C:\Windows\System32\notepad.exe"},
            registry_scanner=lambda: {},
            interactive_checker=lambda: {"ok": False, "status": "isolated_desktop_session"},
            process_enumerator=lambda _: [{"pid": 1111, "name": "notepad.exe"}],
            driver=ad,
        )
        isolated_prof = isolated_cat.profile_application("notepad", probe_live_uia=True)
        self.assertTrue(isolated_prof.running)
        self.assertEqual(isolated_prof.verification_status, "discovery_only")
        self.assertIsNone(isolated_prof.uia_supported)
        self.assertFalse(isolated_prof.snapshot_supported)

        # Interactive desktop + live UIA snapshot => verified_live with observed roles/actions
        live_cat = UniversalAppCatalog(
            app_resolver=lambda _: {"ok": True, "target": r"C:\Windows\System32\notepad.exe"},
            registry_scanner=lambda: {},
            interactive_checker=lambda: {"ok": True, "status": "interactive_desktop_ok"},
            process_enumerator=lambda _: [{"pid": 1111, "name": "notepad.exe"}],
            driver=ad,
        )
        live_prof = live_cat.profile_application("notepad", probe_live_uia=True)
        self.assertEqual(live_prof.verification_status, "verified_live")
        self.assertTrue(live_prof.uia_supported)
        self.assertTrue(live_prof.snapshot_supported)
        self.assertEqual(live_prof.hwnds, [4242])
        self.assertIn("combobox", live_prof.observed_roles)
        self.assertIn("select", live_prof.observed_actions)

    def test_agent_desktop_expanded_semantic_verbs_and_recovery(self) -> None:
        state = _make_fake_agent_desktop_state()
        state["windows"] = [
            {"id": "w-7001", "pid": 31001, "title": "Untitled - Fake", "app": "FakeApp"},
            {"id": "w-8001", "pid": 41001, "title": "DocA - Fake", "app": "FakeApp"},
            {"id": "w-8002", "pid": 41002, "title": "DocB - Fake", "app": "FakeApp"},
        ]
        ad = AgentDesktopDriver(prefer_mcp=False, runner=_fake_ad_runner_factory(state))

        snap = ad.snapshot(app="Notepad", window_id="w-4242")
        self.assertTrue(snap["ok"])
        ref1 = "@snap_1:e1"

        res_set = ad.set_value_ref(ref1, "hello universal", app="Notepad", window_id="w-4242")
        self.assertTrue(res_set["ok"])
        self.assertEqual(res_set["status"], "value_set_verified")
        self.assertEqual(res_set["verified_value"], "hello universal")

        # Mutating call above invalidated @snap_1 and refreshed @snap_2
        ref2 = "@snap_2:e2"
        res_get = ad.get_element_property(ref2, property_name="value")
        self.assertTrue(res_get["ok"])
        self.assertEqual(res_get["value"], "hello universal")

        res_col = ad.collapse_ref(ref2, app="Notepad", window_id="w-4242")
        self.assertTrue(res_col["ok"])
        self.assertEqual(res_col["status"], "collapse_verified")

        ref3 = "@snap_3:e2"
        res_sel = ad.select_ref(ref3, "UTF-8", app="Notepad", window_id="w-4242")
        self.assertTrue(res_sel["ok"])
        self.assertEqual(res_sel["status"], "select_verified")

        ref4 = "@snap_4:e3"
        res_scr = ad.scroll_ref(ref4, direction="down", amount=5, app="Notepad", window_id="w-4242")
        self.assertTrue(res_scr["ok"])
        self.assertEqual(res_scr["status"], "scroll_verified")
        scroll_call = [c for c in state["calls"] if c[0] == "scroll"][-1]
        self.assertEqual(scroll_call[1]["direction"], "down")
        self.assertEqual(scroll_call[1]["amount"], 5)

        rec = ad.recover_stale_reference(app="Notepad", window_id="w-4242", role="textbox", name="Editor")
        self.assertTrue(rec["ok"])
        self.assertEqual(rec["recovered_window_id"], "w-4242")
        self.assertEqual(len(rec["matches"]), 1)

    def test_capability_router_priority_and_concurrent_hwnd_locking(self) -> None:
        router = CapabilityRouter()
        ufo_no_vis = MicrosoftUFOAdapter(
            visual_fallback=VisualHybridGroundingFallback(visual_detector=None),
        )
        ufo_with_vis = MicrosoftUFOAdapter(
            visual_fallback=VisualHybridGroundingFallback(visual_detector=lambda **_kw: {"ok": False}),
        )

        # 1. Native COM wins over UIA/visual for Excel read_state
        r_excel = router.plan_route(
            application="excel",
            operation="read_state",
            agent_desktop_available=True,
            ufo_adapter=ufo_with_vis,
            allow_visual_fallback=True,
        )
        self.assertEqual(r_excel.selected_driver, DRIVER_UFO_COM)
        self.assertIn(DRIVER_AGENT_DESKTOP, r_excel.fallback_chain)
        self.assertIn(DRIVER_UFO_HYBRID, r_excel.fallback_chain)

        # 2. AgentDesktop wins for regular desktop UIA
        r_notepad = router.plan_route(
            application="notepad",
            operation="click",
            agent_desktop_available=True,
            ufo_adapter=ufo_no_vis,
            allow_visual_fallback=True,
        )
        self.assertEqual(r_notepad.selected_driver, DRIVER_AGENT_DESKTOP)
        self.assertNotIn(DRIVER_UFO_HYBRID, r_notepad.fallback_chain)
        self.assertIn(DRIVER_DESKTOP_CONTROL, r_notepad.fallback_chain)

        # 3. Browser uses ChromeExtensionDriver with UIA chrome fallback
        r_browser = router.plan_route(
            application="chrome",
            operation="click",
            is_browser=True,
            agent_desktop_available=True,
            ufo_adapter=ufo_with_vis,
            allow_visual_fallback=True,
        )
        self.assertEqual(r_browser.selected_driver, DRIVER_CHROME_EXTENSION)
        self.assertEqual(
            r_browser.fallback_chain,
            (DRIVER_CHROME_EXTENSION, DRIVER_AGENT_DESKTOP, DRIVER_WINDOWS_UIA, DRIVER_UFO_HYBRID),
        )

        # 4. Fallback when AgentDesktop unavailable
        r_no_ad = router.plan_route(
            application="vlc",
            operation="click",
            agent_desktop_available=False,
            ufo_adapter=ufo_no_vis,
            allow_visual_fallback=False,
        )
        self.assertEqual(r_no_ad.selected_driver, DRIVER_WINDOWS_UIA)
        self.assertEqual(r_no_ad.fallback_chain, (DRIVER_WINDOWS_UIA,))

        # Concurrent multi-app independent HWND leases vs conflicting lease on same HWND
        with router.driver_session(1001, DRIVER_AGENT_DESKTOP, "task_a") as lease_a:
            self.assertTrue(lease_a["ok"])
            with router.driver_session(2002, DRIVER_UFO_COM, "task_b") as lease_b:
                self.assertTrue(lease_b["ok"])
                with router.driver_session(1001, DRIVER_WINDOWS_UIA, "task_c") as conflict:
                    self.assertFalse(conflict["ok"])
                    self.assertEqual(conflict["status"], "driver_lock_conflict")

    def test_knowledge_store_never_trusts_unverified_and_scrubs_pii(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            store = UFOKnowledgeStore(path=Path(tmp) / "ufo_knowledge.json")
            store.record_trace(
                application="notepad",
                operation="set_value",
                driver=DRIVER_AGENT_DESKTOP,
                ok=True,
                verified=False,
                detail="token=secret_value_abc C:\\Users\\odeda\\secret.txt",
            )
            guidance = store.get_verified_guidance("notepad", operation="set_value")
            self.assertTrue(guidance["requires_verification"])
            self.assertIsNone(guidance["preferred_driver"])
            self.assertEqual(guidance["verified_traces"], [])

            store.record_trace(
                application="notepad",
                operation="set_value",
                driver=DRIVER_AGENT_DESKTOP,
                ok=False,
                verified=False,
                failure_reason="STALE_REF",
            )
            store.record_trace(
                application="notepad",
                operation="set_value",
                driver=DRIVER_AGENT_DESKTOP,
                ok=True,
                verified=True,
                recovery_strategy="recover_stale_reference",
                detail="Saved successfully at C:\\Users\\odeda\\AppData\\temp.txt",
            )
            verified_guidance = store.get_verified_guidance("notepad", operation="set_value")
            self.assertFalse(verified_guidance["requires_verification"])
            self.assertEqual(verified_guidance["preferred_driver"], DRIVER_AGENT_DESKTOP)
            trace = verified_guidance["verified_traces"][0]
            self.assertIn("STALE_REF", trace["failure_reasons"])
            self.assertIn("recover_stale_reference", trace["recovery_strategies"])
            raw_json = Path(tmp, "ufo_knowledge.json").read_text(encoding="utf-8")
            self.assertNotIn("secret_value_abc", raw_json)
            self.assertNotIn(r"C:\Users\odeda", raw_json)

    def test_universal_ui_controller_expanded_ops_and_validation_matrix(self) -> None:
        state = _make_fake_agent_desktop_state()
        ad = AgentDesktopDriver(prefer_mcp=False, runner=_fake_ad_runner_factory(state))
        with tempfile.TemporaryDirectory() as tmp:
            ufo = MicrosoftUFOAdapter(knowledge_store=UFOKnowledgeStore(path=Path(tmp) / "kb.json"))

            class _FakeInspector:
                def discover_elements(self, hwnd, pid, category="", query=""):
                    return {"ok": True, "status": "uia_elements_discovered", "elements": []}

                def invoke_control(self, hwnd, name_or_id="", category="", set_value=None):
                    return {"ok": True, "status": "uia_invoked"}

            ctrl = UniversalUIController(
                interactive_checker=lambda: {"ok": True, "status": "interactive_desktop_ok"},
                desktop_discoverer=lambda app, **_kw: {
                    "ok": True,
                    "hwnd": 4242,
                    "pid": 9001,
                    "image": f"{app}.exe",
                    "app_version": "1.0",
                },
                agent_desktop_driver=ad,
                ufo_adapter=ufo,
                uia_inspector=_FakeInspector(),
            )
            ctrl.app_catalog = UniversalAppCatalog(
                app_resolver=lambda app: {"ok": True, "target": rf"C:\Fake\{app}.exe"},
                registry_scanner=lambda: {},
                interactive_checker=lambda: {"ok": True, "status": "interactive_desktop_ok"},
                process_enumerator=lambda app: (
                    [{"pid": 9001, "name": "notepad.exe"}]
                    if "notepad" in str(app).casefold()
                    else [{"pid": 9002, "name": "chrome.exe"}]
                    if "chrome" in str(app).casefold()
                    else []
                ),
                driver=ad,
                ufo_adapter=ufo,
                browser_checker=lambda _b: {"ok": True, "status": "tabs_listed"},
                win32_enumerator=lambda: [
                    {
                        "hwnd": 4242,
                        "title": "Sample Window",
                        "pid": 9001,
                        "image_base": "notepad.exe",
                        "class_name": "notepad",
                    }
                ],
            )

            inspect_res = ctrl.perform_operation(task_id="t1", application="Notepad", operation="inspect_ui")
            self.assertTrue(inspect_res["ok"])
            self.assertEqual(inspect_res["driver"], DRIVER_AGENT_DESKTOP)

            # Force one STALE_REF on set_value to prove single recover_stale_reference retry succeeds
            state["stale_once"] = True
            set_res = ctrl.perform_operation(
                task_id="t1",
                application="Notepad",
                operation="set_value",
                target="Editor",
                value="verified universal text",
                ref="@snap_1:e1",
            )
            self.assertTrue(set_res["ok"])
            self.assertEqual(set_res["recovery_strategy"], "recover_stale_reference")
            self.assertEqual(set_res["verified_value"], "verified universal text")

            # read_value via get_element_property (uses fresh snapshot after set_value without invalidating it)
            cur_sid = set_res["fresh_snapshot"]["snapshot_id"]
            read_res = ctrl.perform_operation(
                task_id="t1",
                application="Notepad",
                operation="read_value",
                target="Editor",
                ref=f"@{cur_sid}:e1",
                property_name="value",
            )
            self.assertTrue(read_res["ok"])
            self.assertEqual(read_res["value"], "verified universal text")

            # expand -> collapse -> select_option -> scroll chaining fresh snapshots
            for op, eid, kwargs in (
                ("expand", "e2", {"target": "Encoding"}),
                ("collapse", "e2", {"target": "Encoding"}),
                ("select_option", "e2", {"target": "Encoding", "value": "UTF-8"}),
                ("scroll", "e3", {"target": "DocumentPane", "direction": "down", "amount": 4}),
            ):
                r = ctrl.perform_operation(
                    task_id="t1",
                    application="Notepad",
                    operation=op,
                    ref=f"@{cur_sid}:{eid}",
                    **kwargs,
                )
                self.assertTrue(r["ok"], f"{op} failed: {r}")
                cur_sid = r["fresh_snapshot"]["snapshot_id"]

            # Verify verified trace was stored cleanly
            guidance = ufo.knowledge_store.get_verified_guidance("notepad.exe", operation="set_value")
            self.assertFalse(guidance["requires_verification"])
            self.assertIn("recover_stale_reference", guidance["verified_traces"][0]["recovery_strategies"])

            # Profile & validation matrix (must exclude antigravity and classify properly)
            prof = ctrl.profile_application("notepad", probe_live_uia=True)
            self.assertEqual(prof["verification_status"], "verified_live")

            matrix = UniversalValidationMatrix(ctrl.app_catalog).run_matrix(
                applications=["notepad", "antigravity", "chrome"],
                probe_live_uia=True,
            )
            self.assertEqual(matrix["excluded_apps"], ["antigravity"])
            self.assertNotIn("antigravity", matrix["entries"])
            self.assertEqual(matrix["entries"]["notepad"]["classification"], "LIVE_PASS")
            np_prof = matrix["entries"]["notepad"]["profile"]
            self.assertEqual(np_prof["verified_hwnds"], [4242])
            self.assertEqual(np_prof["element_count"], 4)
            self.assertTrue(np_prof["readonly_op_ok"])
            self.assertTrue(np_prof["routing_reason"])

            # Direct antigravity profile call must also fail closed by policy
            ag_prof = ctrl.profile_application("antigravity", probe_live_uia=True)
            self.assertEqual(ag_prof["verification_status"], "excluded_by_policy")
            self.assertEqual(ag_prof["failure_reason"], "antigravity_excluded")

    def test_browser_partial_vs_live_pass_and_cli_fail_closed_in_exebox(self) -> None:
        from unittest import mock
        import io
        import contextlib
        import universal_app_engine as uae

        state = _make_fake_agent_desktop_state()
        state["windows"] = [
            {"id": "w-7001", "pid": 31001, "title": "Untitled - Fake", "app": "FakeApp"},
            {"id": "w-8001", "pid": 41001, "title": "DocA - Fake", "app": "FakeApp"},
            {"id": "w-8002", "pid": 41002, "title": "DocB - Fake", "app": "FakeApp"},
        ]
        ad = AgentDesktopDriver(prefer_mcp=False, runner=_fake_ad_runner_factory(state))

        # Browser UIA works while Chrome extension is disconnected -> PARTIAL_PASS
        cat_partial = UniversalAppCatalog(
            app_resolver=lambda _: {"ok": True, "target": r"C:\Program Files\Google\Chrome\Application\chrome.exe"},
            registry_scanner=lambda: {},
            interactive_checker=lambda: {"ok": True, "status": "interactive_desktop_ok"},
            process_enumerator=lambda _: [{"pid": 2222, "name": "chrome.exe"}],
            driver=ad,
            browser_checker=lambda _b: {"ok": False, "status": "extension_not_connected"},
        )
        m_partial = UniversalValidationMatrix(cat_partial).run_matrix(applications=["chrome"], probe_live_uia=True)
        self.assertEqual(m_partial["entries"]["chrome"]["classification"], "PARTIAL_PASS")

        # Browser UIA + Chrome extension both work -> LIVE_PASS
        cat_pass = UniversalAppCatalog(
            app_resolver=cat_partial._resolve_app,
            registry_scanner=lambda: {},
            interactive_checker=lambda: {"ok": True, "status": "interactive_desktop_ok"},
            process_enumerator=lambda _: [{"pid": 2222, "name": "chrome.exe"}],
            driver=ad,
            browser_checker=lambda _b: {"ok": True, "status": "tabs_listed"},
        )
        m_pass = UniversalValidationMatrix(cat_pass).run_matrix(applications=["chrome"], probe_live_uia=True)
        self.assertEqual(m_pass["entries"]["chrome"]["classification"], "LIVE_PASS")

        # CLI with --probe-live-uia outside WinSta0\Default must fail closed (exit 2, LIVE_FAIL)
        buf = io.StringIO()
        with mock.patch("desktop_apps.check_interactive_desktop_access", return_value={"ok": False, "status": "isolated_desktop_session"}), \
             contextlib.redirect_stdout(buf):
            rc = uae.main(["--probe-live-uia"])
        self.assertEqual(rc, 2)
        payload = json.loads(buf.getvalue())
        self.assertFalse(payload["ok"])
        self.assertEqual(payload["classification"], "LIVE_FAIL")
        self.assertEqual(payload["reason"], "isolated_desktop_session")

    def test_chrome_property_alias_and_bridge_state_distinction(self) -> None:
        state = _make_fake_agent_desktop_state()
        state["windows"] = [
            {"id": "w-7001", "pid": 31001, "title": "Untitled - Fake", "app": "FakeApp"},
            {"id": "w-8001", "pid": 41001, "title": "DocA - Fake", "app": "FakeApp"},
            {"id": "w-8002", "pid": 41002, "title": "DocB - Fake", "app": "FakeApp"},
        ]
        ad = AgentDesktopDriver(prefer_mcp=False, runner=_fake_ad_runner_factory(state))
        ad.snapshot(app="Chrome", window_id="w-11864382")

        # 'name' must normalize to 'text' cleanly; invalid properties fail closed locally
        prop_res = ad.get_element_property("@snap_1:e1", property_name="name")
        self.assertTrue(prop_res["ok"])
        self.assertEqual(prop_res["property"], "text")
        get_call = [c for c in state["calls"] if c[0] == "get"][-1]
        self.assertEqual(get_call[1]["property"], "text")

        bad_prop = ad.get_element_property("@snap_1:e1", property_name="bogus_prop")
        self.assertFalse(bad_prop["ok"])
        self.assertEqual(bad_prop["status"], "invalid_arguments")

        # Chrome UIA passes while companion/extension/tab fails -> PARTIAL_PASS with exact bridge state
        for status_val, expected_state in (
            ("companion_unavailable", "companion_unavailable"),
            ("browser_not_connected", "extension_disconnected"),
            ("no_active_tab", "browser_tab_unavailable"),
        ):
            cat = UniversalAppCatalog(
                app_resolver=lambda _: {"ok": True, "target": r"C:\Program Files\Google\Chrome\Application\chrome.exe"},
                registry_scanner=lambda: {},
                interactive_checker=lambda: {"ok": True, "status": "interactive_desktop_ready"},
                process_enumerator=lambda _: [{"pid": 9804, "exe": "chrome.exe"}],
                driver=ad,
                win32_enumerator=lambda: [{"hwnd": 4242, "pid": 9804, "image": "chrome.exe", "image_base": "chrome.exe", "title": "Google Chrome", "visible": True, "iconic": False}],
                hwnd_pid_resolver=lambda h: 9804 if h == 4242 else None,
                window_validator=lambda h: h == 4242,
                browser_checker=lambda _b, sv=status_val: {"ok": False, "status": sv},
            )
            res = UniversalValidationMatrix(cat).run_matrix(applications=["chrome"], probe_live_uia=True)
            self.assertEqual(res["entries"]["chrome"]["classification"], "PARTIAL_PASS")
            prof = res["entries"]["chrome"]["profile"]
            self.assertTrue(prof["snapshot_supported"])
            self.assertTrue(prof["readonly_op_ok"])
            self.assertEqual(prof["readonly_op"], "uia_get_property_text")
            self.assertEqual(prof["browser_bridge_state"], expected_state)

    def test_explorer_control_panel_isolation_filters_uwp_electron_and_intellij(self) -> None:
        from unittest import mock

        calls_filter_only = {"snapshot_wids": []}

        def multi_runner(command: str, params: dict) -> dict:
            if command == "list-windows":
                # Simulate Agent Desktop failing exact filter "edge"/"vs code"/"intellij",
                # while unfiltered list-windows returns real process names ("msedge", "Code", "idea64").
                if params.get("app"):
                    return {"ok": True, "data": {"windows": []}}
                return {
                    "ok": True,
                    "data": {
                        "windows": [
                            {"id": "w-101", "app": "msedge", "pid": 1001, "title": "New Tab - Edge"},
                            {"id": "w-102", "app": "Code", "pid": 1002, "title": "project - Visual Studio Code"},
                            {"id": "w-103", "app": "idea64", "pid": 1003, "title": "AIForge - IntelliJ IDEA"},
                            {"id": "w-104", "app": "ApplicationFrameHost", "pid": 1004, "title": "Calculator"},
                        ]
                    },
                }
            if command == "snapshot":
                wid = str(params.get("window_id") or "")
                calls_filter_only["snapshot_wids"].append(wid)
                sid = f"sn_{wid.replace('-', '_')}"
                if wid == "w-102":
                    # Shallow Electron tree (<= 2 nodes) -> PARTIAL_PASS
                    children = [{"ref_id": f"@{sid}:e1", "role": "document", "name": "Monaco", "available_actions": []}]
                else:
                    children = [
                        {"ref_id": f"@{sid}:e1", "role": "button", "name": "Toolbar", "available_actions": ["click"]},
                        {"ref_id": f"@{sid}:e2", "role": "textbox", "name": "Input", "available_actions": ["set-value"]},
                        {"ref_id": f"@{sid}:e3", "role": "menuitem", "name": "File", "available_actions": ["click"]},
                    ]
                return {"ok": True, "data": {"snapshot_id": sid, "tree": {"role": "window", "name": "Win", "children": children}}}
            if command == "get":
                return {"ok": True, "data": {"text": "Sample"}}
            return {"ok": False, "error": {"code": "INTERNAL", "message": "unsupported"}}

        ad = AgentDesktopDriver(prefer_mcp=False, runner=multi_runner)
        win32_rows = [
            {"hwnd": 101, "pid": 1001, "image_base": "msedge.exe", "class_name": "chrome_widgetwin_1", "title": "New Tab - Edge", "visible": True, "iconic": False},
            {"hwnd": 102, "pid": 1002, "image_base": "code.exe", "class_name": "chrome_widgetwin_1", "title": "project - Visual Studio Code", "visible": True, "iconic": False},
            {"hwnd": 103, "pid": 1003, "image_base": "idea64.exe", "class_name": "sunawtframe", "title": "AIForge - IntelliJ IDEA", "visible": True, "iconic": False},
            {"hwnd": 104, "pid": 1004, "image_base": "applicationframehost.exe", "class_name": "applicationframewindow", "title": "Calculator", "visible": True, "iconic": False},
            # Explorer desktop shell only (NO CabinetWClass folder window open!)
            {"hwnd": 105, "pid": 2000, "image_base": "explorer.exe", "class_name": "progman", "title": "Program Manager", "visible": True, "iconic": False},
        ]
        pid_by_hwnd = {r["hwnd"]: r["pid"] for r in win32_rows}
        proc_map = {
            "edge": [{"pid": 1001, "exe": "msedge.exe"}],
            "vs code": [{"pid": 1002, "exe": "Code.exe"}],
            "intellij": [{"pid": 1003, "exe": "idea64.exe"}],
            "calculator": [{"pid": 5004, "exe": "CalculatorApp.exe"}],
            "explorer": [{"pid": 2000, "exe": "explorer.exe"}],
            "notepad": [{"pid": 6001, "exe": "notepad.exe"}],  # Running process with 0 HWNDs -> NOT_TESTED!
            "control panel": [],  # Must NOT inherit explorer.exe PID 2000!
        }

        ufo = MicrosoftUFOAdapter()
        ufo.execute_com_operation = mock.Mock(return_value={"ok": True, "status": "wincom_executed", "explorer_locations": []})

        cat = UniversalAppCatalog(
            app_resolver=lambda a: {"ok": False} if a == "intellij" else {"ok": True, "target": f"C:\\Apps\\{a}.exe"},
            registry_scanner=lambda: {},
            interactive_checker=lambda: {"ok": True, "status": "interactive_desktop_ready"},
            process_enumerator=lambda a: proc_map.get(a.casefold(), []),
            driver=ad,
            ufo_adapter=ufo,
            win32_enumerator=lambda: list(win32_rows),
            hwnd_pid_resolver=lambda h: pid_by_hwnd.get(h),
            window_validator=lambda h: h in pid_by_hwnd,
            intellij_checker=lambda: {"ok": False, "status": "intellij_unavailable"},
        )

        # Avoid real desktop_apps._pid_image_name call on fake UWP host PID 1004
        with mock.patch("desktop_apps._pid_image_name", side_effect=lambda p: "C:\\Windows\\System32\\ApplicationFrameHost.exe" if p == 1004 else ""):
            m = UniversalValidationMatrix(cat).run_matrix(
                applications=["edge", "vs code", "intellij", "calculator", "explorer", "control panel", "notepad"],
                probe_live_uia=True,
            )

        # Edge recovered via unfiltered HWND/PID correlation -> LIVE_PASS
        self.assertEqual(m["entries"]["edge"]["classification"], "LIVE_PASS")
        # VS Code shallow Electron tree (<= 2 nodes) -> PARTIAL_PASS
        self.assertEqual(m["entries"]["vs code"]["classification"], "PARTIAL_PASS")
        # IntelliJ UIA works while HTTP context connector unavailable -> PARTIAL_PASS
        self.assertEqual(m["entries"]["intellij"]["classification"], "PARTIAL_PASS")
        # Calculator hosted via UWP ApplicationFrameHost -> LIVE_PASS
        self.assertEqual(m["entries"]["calculator"]["classification"], "LIVE_PASS")
        # Explorer Shell COM ok with 0 open folder windows -> PARTIAL_PASS
        self.assertEqual(m["entries"]["explorer"]["classification"], "PARTIAL_PASS")
        self.assertTrue(m["entries"]["explorer"]["profile"]["shell_com_ok"])
        self.assertFalse(m["entries"]["explorer"]["profile"]["snapshot_supported"])
        # Control Panel did NOT inherit Explorer PID 2000 -> NOT_TESTED
        self.assertEqual(m["entries"]["control panel"]["classification"], "NOT_TESTED")
        self.assertFalse(m["entries"]["control panel"]["profile"]["running"])
        # Notepad background process with 0 HWNDs -> NOT_TESTED (never LIVE_FAIL)
        self.assertEqual(m["entries"]["notepad"]["classification"], "NOT_TESTED")
        self.assertEqual(m["entries"]["notepad"]["profile"]["failure_reason"], "no_visible_window_for_running_process")

    def test_phase22_resolution_shortcuts_uwp_and_invalid_aliases(self) -> None:
        from unittest import mock
        import desktop_apps

        # Two .lnk shortcuts pointing to identical Code.exe must resolve cleanly instead of ambiguous
        dup_candidates = [
            desktop_apps.AppCandidate("Visual Studio Code", "shortcut", r"C:\Users\u\Start\VSCode1.lnk"),
            desktop_apps.AppCandidate("Visual Studio Code", "shortcut", r"C:\Users\u\Start\VSCode2.lnk"),
        ]
        with mock.patch("desktop_apps._find_matches", return_value=dup_candidates), \
             mock.patch("desktop_apps._resolve_shortcut_target", return_value=r"D:\Microsoft VS Code\Code.exe"):
            res_dup = desktop_apps.resolve_application("vs code")
            self.assertTrue(res_dup["ok"])
            self.assertEqual(res_dup["kind"], "shortcut")

        # Two shortcuts pointing to genuinely DIFFERENT executables must remain ambiguous fail-closed
        diff_candidates = [
            desktop_apps.AppCandidate("AppA", "shortcut", r"C:\Users\u\Start\A.lnk"),
            desktop_apps.AppCandidate("AppB", "shortcut", r"C:\Users\u\Start\B.lnk"),
        ]
        with mock.patch("desktop_apps._find_matches", return_value=diff_candidates), \
             mock.patch("desktop_apps._resolve_shortcut_target", side_effect=[r"C:\A\a.exe", r"C:\B\b.exe"]):
            res_ambig = desktop_apps.resolve_application("App")
            self.assertFalse(res_ambig["ok"])
            self.assertEqual(res_ambig["status"], "ambiguous")

        # UWP resolution & invalid/partial alias rejection
        with mock.patch("desktop_apps._find_matches", return_value=[desktop_apps.AppCandidate("Calculator", "uwp", "Microsoft.WindowsCalculator_8wekyb3d8bbwe!App")]):
            res_uwp = desktop_apps.resolve_application("calculator")
            self.assertTrue(res_uwp["ok"])
            self.assertEqual(res_uwp["kind"], "uwp")

        with mock.patch("desktop_apps._find_matches", return_value=[]), \
             mock.patch("shutil.which", return_value=None):
            res_bad = desktop_apps.resolve_application("nonexistent_partial_name_xyz")
            self.assertFalse(res_bad["ok"])
            self.assertEqual(res_bad["status"], "not_found")

    def test_phase22_universal_lifecycle_9_stages_uwp_multiwindow_timeout_and_cleanup(self) -> None:
        import tempfile
        from unittest import mock

        state = _make_fake_agent_desktop_state()
        state["windows"] = [
            {"id": "w-7001", "pid": 31001, "title": "Untitled - Fake", "app": "FakeApp"},
            {"id": "w-8001", "pid": 41001, "title": "DocA - Fake", "app": "FakeApp"},
            {"id": "w-8002", "pid": 41002, "title": "DocB - Fake", "app": "FakeApp"},
        ]
        ad = AgentDesktopDriver(prefer_mcp=False, runner=_fake_ad_runner_factory(state))

        with tempfile.TemporaryDirectory() as tmp:
            fake_exe = Path(tmp) / "notepad_fake.exe"
            fake_exe.write_text("exe", encoding="utf-8")

            ctrl = UniversalUIController(
                interactive_checker=lambda: {"ok": True, "status": "interactive_desktop_ready"},
                agent_desktop_driver=ad,
            )

            # 1. Full 9-stage launch + new window discovery + foreground + heartbeat/checkpoint + safe task cleanup
            checkpoints: list[tuple[str, dict]] = []
            heartbeats: list[int] = []
            launched_flag = {"spawned": False}
            closed_hwnds: list[int] = []

            def fake_win_finder(app, *, preferred_title="", preferred_hwnd=None, expected_exe=None):
                if not launched_flag["spawned"]:
                    return []
                return [{"hwnd": 7001, "pid": 31001, "image": str(fake_exe), "title": "Untitled - Fake", "visible": True, "iconic": False}]

            res_launch = ctrl.execute_application_lifecycle(
                task_id="task_lc_1",
                application="notepad",
                allow_launch=True,
                app_resolver=lambda _: {"ok": True, "name": "FakeApp", "kind": "executable", "target": str(fake_exe)},
                launcher_fn=lambda _r: (launched_flag.__setitem__("spawned", True), {"ok": True, "pid": 31001})[1],
                process_enumerator=lambda *a, **kw: [{"pid": 31001, "image": str(fake_exe)}] if launched_flag["spawned"] else [],
                window_finder=fake_win_finder,
                foreground_verifier=lambda hwnd, win, r: {"ok": True, "status": "activated", "hwnd": hwnd, "pid": 31001},
                checkpoint_saver=lambda st, data: checkpoints.append((st, data)),
                heartbeat_fn=lambda: heartbeats.append(1),
            )
            self.assertTrue(res_launch["ok"], res_launch)
            self.assertTrue(res_launch["launched_by_task"])
            self.assertEqual(res_launch["hwnd"], 7001)
            self.assertEqual(
                [t["stage"] for t in res_launch["transitions"]],
                [
                    "RESOLVE",
                    "VALIDATE_TARGET",
                    "LAUNCH",
                    "DISCOVER_PROCESS",
                    "DISCOVER_WINDOW",
                    "VERIFY_PID_HWND",
                    "VERIFY_FOREGROUND_IDENTITY",
                    "ATTACH_DRIVER",
                    "VERIFY_APPLICATION_STATE",
                ],
            )
            self.assertGreaterEqual(len(heartbeats), 2)
            self.assertEqual([c[0] for c in checkpoints], ["LAUNCH", "VERIFY_PID_HWND", "VERIFY_APPLICATION_STATE"])

            # Other task CANNOT clean up task_lc_1's window
            denied_clean = ctrl.cleanup_task_window(task_id="task_other", hwnd=7001, application="notepad", closer_fn=lambda h, **kw: {"ok": True})
            self.assertFalse(denied_clean["ok"])
            self.assertEqual(denied_clean["status"], "window_locked_by_other_task")

            # Owning task CAN clean up the window it launched
            ok_clean = ctrl.cleanup_task_window(
                task_id="task_lc_1",
                hwnd=7001,
                application="notepad",
                closer_fn=lambda h, **kw: (closed_hwnds.append(h), {"ok": True, "status": "closed", "hwnd": h})[1],
            )
            self.assertTrue(ok_clean["ok"])
            self.assertEqual(closed_hwnds, [7001])

            # 2. Already-running multi-window preservation + selective cleanup REFUSAL
            multi_wins = [
                {"hwnd": 8001, "pid": 41001, "image": str(fake_exe), "title": "DocA - Fake", "visible": True, "iconic": False},
                {"hwnd": 8002, "pid": 41002, "image": str(fake_exe), "title": "DocB - Fake", "visible": True, "iconic": False},
            ]
            res_existing = ctrl.execute_application_lifecycle(
                task_id="task_existing",
                application="notepad",
                allow_launch=True,
                preferred_hwnd=8002,
                app_resolver=lambda _: {"ok": True, "name": "FakeApp", "kind": "executable", "target": str(fake_exe)},
                launcher_fn=lambda _r: self.fail("Must preserve pre-existing instance instead of launching"),
                process_enumerator=lambda *a, **kw: [{"pid": 41001}, {"pid": 41002}],
                window_finder=lambda *a, **kw: list(multi_wins),
                foreground_verifier=lambda hwnd, win, r: {"ok": True, "status": "activated", "hwnd": hwnd, "pid": win["pid"]},
            )
            self.assertTrue(res_existing["ok"])
            self.assertEqual(res_existing["hwnd"], 8002)
            self.assertEqual(res_existing["window_count"], 2)
            self.assertFalse(res_existing["launched_by_task"])

            # Refuses to close pre-existing user window!
            refuse_clean = ctrl.cleanup_task_window(task_id="task_existing", hwnd=8002, application="notepad", closer_fn=lambda h, **kw: self.fail("Never close user window"))
            self.assertFalse(refuse_clean["ok"])
            self.assertEqual(refuse_clean["status"], "preexisting_window_preserved")

            # 3. Foreground activation blocked -> fail closed cleanly
            res_fg_fail = ctrl.execute_application_lifecycle(
                task_id="task_fg_fail",
                application="notepad",
                allow_launch=False,
                app_resolver=lambda _: {"ok": True, "name": "FakeApp", "kind": "executable", "target": str(fake_exe)},
                process_enumerator=lambda *a, **kw: [{"pid": 41001}],
                window_finder=lambda *a, **kw: [multi_wins[0]],
                foreground_verifier=lambda hwnd, win, r: {"ok": False, "status": "foreground_activation_failed", "message": "OS blocked foreground"},
            )
            self.assertFalse(res_fg_fail["ok"])
            self.assertEqual(res_fg_fail["status"], "foreground_activation_failed")

            # 4. Concurrent HWND ownership conflict between two tasks
            with mock.patch("desktop_apps.check_interactive_desktop_access", return_value={"ok": True}):
                claim_first = ctrl._resources.claim_window(9090, "task_A", "w1")
                self.assertTrue(claim_first["ok"])
                conflict = ctrl.execute_application_lifecycle(
                    task_id="task_B",
                    application="notepad",
                    app_resolver=lambda _: {"ok": True, "name": "FakeApp", "kind": "executable", "target": str(fake_exe)},
                    process_enumerator=lambda *a, **kw: [{"pid": 51001}],
                    window_finder=lambda *a, **kw: [{"hwnd": 9090, "pid": 51001, "image": str(fake_exe), "title": "Locked"}],
                )
                self.assertFalse(conflict["ok"])
                self.assertEqual(conflict["status"], "window_locked_by_other_task")

            # 5. Launch timeout when process spawns without window
            res_timeout = ctrl.execute_application_lifecycle(
                task_id="task_to",
                application="notepad",
                timeout=0.35,
                poll_interval=0.05,
                app_resolver=lambda _: {"ok": True, "name": "Calculator", "kind": "uwp", "target": "Microsoft.WindowsCalculator_8wekyb3d8bbwe!App"},
                launcher_fn=lambda _r: {"ok": True, "pid": 61001},
                process_enumerator=lambda *a, **kw: [{"pid": 61001}],
                window_finder=lambda *a, **kw: [],
            )
            self.assertFalse(res_timeout["ok"])
            self.assertEqual(res_timeout["status"], "launch_timeout")
            self.assertEqual(res_timeout["transitions"][-1]["stage"], "DISCOVER_WINDOW")

            # 6. Browser bridge diagnosis helper
            diag = ctrl.diagnose_browser_bridge()
            self.assertIn(diag["bridge_state"], ("companion_unavailable", "extension_disconnected", "browser_tab_unavailable", "connected"))
            self.assertEqual(diag["companion_endpoint"], "http://127.0.0.1:38476")

    def test_phase221_calculator_uwp_mapping_failed_cleanup_and_explorer_shell(self) -> None:
        from unittest import mock
        import desktop_apps
        from autonomous_engineering_delegation import ResourceOwnershipRegistry

        # 1. Calculator UWP: native ApplicationFrameWindow HWND=8718230, AgentDesktop indexes CoreWindow w-999012 -> correlated & passes!
        state_calc = _make_fake_agent_desktop_state()
        state_calc["windows"] = [{"id": "w-999012", "pid": 37012, "title": "Calculator", "app": "CalculatorApp"}]
        ad_calc = AgentDesktopDriver(prefer_mcp=False, runner=_fake_ad_runner_factory(state_calc))
        ctrl_calc = UniversalUIController(
            resource_registry=ResourceOwnershipRegistry(),
            interactive_checker=lambda: {"ok": True, "status": "interactive_desktop_ready"},
            agent_desktop_driver=ad_calc,
        )
        res_calc_ok = ctrl_calc.execute_application_lifecycle(
            task_id="task_calc_core",
            application="calculator",
            app_resolver=lambda _: {"ok": True, "name": "Calculator", "kind": "uwp", "target": "Microsoft.WindowsCalculator_8wekyb3d8bbwe!App"},
            launcher_fn=lambda _r: {"ok": True, "pid": 37012},
            process_enumerator=lambda *a, **kw: [{"pid": 37012}],
            window_finder=lambda *a, **kw: [{
                "hwnd": 8718230,
                "pid": 12000,
                "core_hwnd": 999012,
                "core_pid": 37012,
                "is_uwp": True,
                "image": r"C:\Windows\System32\ApplicationFrameHost.exe",
                "title": "Calculator",
                "visible": True,
                "iconic": False,
            }],
            foreground_verifier=lambda hwnd, win, r: {"ok": True, "status": "activated", "hwnd": hwnd, "pid": 37012},
        )
        self.assertTrue(res_calc_ok["ok"], res_calc_ok)
        self.assertEqual(res_calc_ok["state_result"]["ad_window_id"], "w-999012")
        self.assertEqual(res_calc_ok["state_result"]["matched_by"], "core_hwnd")

        # 2. Stale/missing AgentDesktop window + failed state verification MUST trigger cleanup_on_failure and release lock
        state_missing = _make_fake_agent_desktop_state()
        state_missing["windows"] = [{"id": "w-111111", "pid": 99999, "title": "Other Window"}]
        ad_missing = AgentDesktopDriver(prefer_mcp=False, runner=_fake_ad_runner_factory(state_missing))
        ctrl_fail = UniversalUIController(
            resource_registry=ResourceOwnershipRegistry(),
            interactive_checker=lambda: {"ok": True, "status": "interactive_desktop_ready"},
            agent_desktop_driver=ad_missing,
        )
        closed_calc: list[int] = []
        ckpts_fail: list[tuple[str, dict]] = []
        spawned_calc = {"up": False}
        res_calc_fail = ctrl_fail.execute_application_lifecycle(
            task_id="task_calc_fail",
            application="calculator",
            app_resolver=lambda _: {"ok": True, "name": "Calculator", "kind": "uwp", "target": "Microsoft.WindowsCalculator_8wekyb3d8bbwe!App"},
            launcher_fn=lambda _r: (spawned_calc.__setitem__("up", True), {"ok": True, "pid": 37012})[1],
            process_enumerator=lambda *a, **kw: [{"pid": 37012}] if spawned_calc["up"] else [],
            window_finder=lambda *a, **kw: ([{
                "hwnd": 8718230,
                "pid": 37012,
                "core_hwnd": 999012,
                "is_uwp": True,
                "image": r"C:\Windows\System32\ApplicationFrameHost.exe",
                "title": "Calculator",
            }] if spawned_calc["up"] else []),
            foreground_verifier=lambda hwnd, win, r: {"ok": True, "status": "activated", "hwnd": hwnd, "pid": 37012},
            closer_fn=lambda h, **kw: (closed_calc.append(h), {"ok": True, "status": "closed", "hwnd": h})[1],
            checkpoint_saver=lambda st, data: ckpts_fail.append((st, data)),
        )
        self.assertFalse(res_calc_fail["ok"])
        self.assertEqual(res_calc_fail["status"], "window_unavailable_to_agent_desktop")
        self.assertEqual(closed_calc, [8718230])
        self.assertTrue(res_calc_fail["cleanup_on_failure"]["ok"])
        self.assertIsNone(ctrl_fail._resources.get_window_owner(8718230))
        self.assertIn("FAILED_CLEANUP", [c[0] for c in ckpts_fail])

        # 3. Pre-existing window failing VERIFY_APPLICATION_STATE MUST release lock and NEVER close user window
        res_pre_fail = ctrl_fail.execute_application_lifecycle(
            task_id="task_pre_fail",
            application="calculator",
            app_resolver=lambda _: {"ok": True, "name": "Calculator", "kind": "uwp", "target": "Microsoft.WindowsCalculator_8wekyb3d8bbwe!App"},
            process_enumerator=lambda *a, **kw: [{"pid": 37012}],
            window_finder=lambda *a, **kw: [{
                "hwnd": 8718230,
                "pid": 37012,
                "is_uwp": True,
                "image": r"C:\Windows\System32\ApplicationFrameHost.exe",
                "title": "Calculator",
            }],
            foreground_verifier=lambda hwnd, win, r: {"ok": True, "status": "activated", "hwnd": hwnd, "pid": 37012},
            closer_fn=lambda h, **kw: self.fail("Pre-existing window must NEVER be closed on failure"),
        )
        self.assertFalse(res_pre_fail["ok"])
        self.assertEqual(res_pre_fail["cleanup_on_failure"]["status"], "preexisting_window_preserved")
        self.assertIsNone(ctrl_fail._resources.get_window_owner(8718230))

        # 4. Explorer namespace PIDL shortcut resolution + desktop-shell exclusion + COM & UIA separation
        # Verify real find_application_windows("explorer") rejects Progman & Shell_TrayWnd and keeps only folder window!
        fake_w32_explorer = [
            {"hwnd": 111, "title": "Program Manager", "class_name": "Progman", "visible": True, "iconic": False, "width": 1920, "height": 1080},
            {"hwnd": 112, "title": "", "class_name": "Shell_TrayWnd", "visible": True, "iconic": False, "width": 1920, "height": 40},
            {"hwnd": 113, "title": "TempFolder", "class_name": "CabinetWClass", "visible": True, "iconic": False, "width": 800, "height": 600},
        ]
        ex_wins = desktop_apps.find_application_windows(
            "explorer",
            win32_enumerator=lambda: fake_w32_explorer,
            pid_resolver=lambda _h: 21544,
            image_resolver=lambda _p: r"C:\Windows\explorer.exe",
            window_validator=lambda _h: True,
            iconic_checker=lambda _h: False,
        )
        self.assertEqual([w["hwnd"] for w in ex_wins], [113])

        # Verify File Explorer.lnk (empty TargetPath) validates and completes lifecycle cleanly via COM + UIA
        state_exp = _make_fake_agent_desktop_state()
        state_exp["windows"] = [{"id": "w-6601", "pid": 21544, "title": "This PC", "app": "explorer"}]
        ad_exp = AgentDesktopDriver(prefer_mcp=False, runner=_fake_ad_runner_factory(state_exp))
        ufo_exp = MicrosoftUFOAdapter()
        ufo_exp.execute_com_operation = mock.Mock(return_value={
            "ok": True,
            "status": "wincom_executed",
            "explorer_locations": ["file:///C:/Temp"],
            "explorer_windows": [{"hwnd": 6601, "location_url": "file:///C:/Temp", "location_name": "Temp"}],
        })
        ctrl_exp = UniversalUIController(
            interactive_checker=lambda: {"ok": True, "status": "interactive_desktop_ready"},
            agent_desktop_driver=ad_exp,
            ufo_adapter=ufo_exp,
        )
        exp_spawned = {"up": False}
        with mock.patch("desktop_apps._resolve_explorer_executable", return_value=r"C:\Windows\explorer.exe"):
            res_exp = ctrl_exp.execute_application_lifecycle(
                task_id="task_exp_ok",
                application="explorer",
                app_resolver=lambda _: {"ok": True, "name": "File Explorer", "kind": "shortcut", "target": r"C:\Users\u\File Explorer.lnk"},
                shortcut_target_resolver=lambda _lnk: None,  # Simulates PIDL namespace shortcut with empty TargetPath!
                launcher_fn=lambda _r: (exp_spawned.__setitem__("up", True), {"ok": True, "pid": 21544})[1],
                process_enumerator=lambda *a, **kw: [{"pid": 21544}],
                window_finder=lambda *a, **kw: ([{"hwnd": 6601, "pid": 21544, "image": r"C:\Windows\explorer.exe", "title": "Temp"}] if exp_spawned["up"] else []),
                foreground_verifier=lambda hwnd, win, r: {"ok": True, "status": "activated", "hwnd": hwnd, "pid": 21544},
            )
        self.assertTrue(res_exp["ok"], res_exp)
        self.assertTrue(res_exp["state_result"]["shell_com_ok"])
        self.assertTrue(res_exp["state_result"]["uia_ok"])
        self.assertEqual(res_exp["state_result"]["displayed_path"], "file:///C:/Temp")

        # 5. Pre-existing Explorer instance must be preserved (no duplicate launch, cleanup refused)
        ctrl_exp_pre = UniversalUIController(
            resource_registry=ResourceOwnershipRegistry(),
            interactive_checker=lambda: {"ok": True, "status": "interactive_desktop_ready"},
            agent_desktop_driver=ad_exp,
            ufo_adapter=ufo_exp,
        )
        res_exp_pre = ctrl_exp_pre.execute_application_lifecycle(
            task_id="task_exp_pre",
            application="explorer",
            app_resolver=lambda _: {"ok": True, "name": "File Explorer", "kind": "shortcut", "target": r"C:\Users\u\File Explorer.lnk"},
            shortcut_target_resolver=lambda _lnk: None,
            launcher_fn=lambda _r: self.fail("Must preserve pre-existing Explorer folder window"),
            process_enumerator=lambda *a, **kw: [{"pid": 21544}],
            window_finder=lambda *a, **kw: [{"hwnd": 6601, "pid": 21544, "image": r"C:\Windows\explorer.exe", "title": "Temp"}],
            foreground_verifier=lambda hwnd, win, r: {"ok": True, "status": "activated", "hwnd": hwnd, "pid": 21544},
        )
        self.assertTrue(res_exp_pre["ok"], res_exp_pre)
        self.assertFalse(res_exp_pre["launched_by_task"])
        refuse_exp = ctrl_exp_pre.cleanup_task_window(task_id="task_exp_pre", hwnd=6601, application="explorer")
        self.assertEqual(refuse_exp["status"], "preexisting_window_preserved")

    def test_phase222_uwp_graceful_close_timeout_identity_change_and_lock_release(self):
        import desktop_apps
        import autonomous_engineering_delegation as aed

        calc_entry = {
            "ok": True,
            "key": "calculator",
            "display": "Calculator",
            "kind": "uwp",
            "target": "Microsoft.WindowsCalculator_8wekyb3d8bbwe!App",
            "app_id": "Microsoft.WindowsCalculator_8wekyb3d8bbwe!App",
            "process_names": ["CalculatorApp.exe", "ApplicationFrameHost.exe"],
            "uwp_package_family": "Microsoft.WindowsCalculator_8wekyb3d8bbwe",
            "title_hints": ["calculator"],
        }

        calc_pkg_resolver = (
            lambda pid: "Microsoft.WindowsCalculator_8wekyb3d8bbwe" if pid == 38020 else None
        )

        # 1) UWP graceful close success via WM_SYSCOMMAND:SC_CLOSE
        sys_calls = []
        wm_calls = []
        poll_count_1 = {"n": 0}

        def closed_immediately(h: int) -> bool:
            poll_count_1["n"] += 1
            return True

        res_ok = desktop_apps.safe_close_window_by_hwnd(
            12455062,
            application="calculator",
            expected_pid=38020,
            timeout=1.0,
            poll_interval=0.02,
            app_resolver=lambda _a: calc_entry,
            window_validator=lambda _h: True,
            pid_resolver=lambda _h: 9912,  # ApplicationFrameHost.exe PID
            image_resolver=lambda pid: "ApplicationFrameHost.exe" if pid == 9912 else "CalculatorApp.exe",
            pid_package_resolver=calc_pkg_resolver,
            core_window_pid_resolver=lambda _h: 38020,
            core_window_hwnd_resolver=lambda _h: 12455999,
            syscommand_sender=lambda h: sys_calls.append(h) or True,
            post_message_sender=lambda h: wm_calls.append(h) or True,
            window_closed_checker=closed_immediately,
        )
        self.assertTrue(res_ok["ok"], res_ok)
        self.assertEqual(res_ok["status"], "closed")
        self.assertEqual(res_ok["cleanup_status"], "closed")
        self.assertFalse(res_ok["window_still_exists"])
        self.assertEqual(sys_calls, [12455062])
        self.assertEqual(wm_calls, [])
        self.assertIn("WM_SYSCOMMAND:SC_CLOSE", res_ok["signals_sent"])

        # 2) Delayed HWND destruction triggers single revalidated WM_CLOSE fallback and succeeds
        sys_calls_2 = []
        wm_calls_2 = []
        polls_2 = {"n": 0}

        def closed_after_fallback(h: int) -> bool:
            polls_2["n"] += 1
            return len(wm_calls_2) >= 2

        res_delayed = desktop_apps.safe_close_window_by_hwnd(
            12455063,
            application="calculator",
            expected_pid=38020,
            timeout=1.2,
            poll_interval=0.03,
            app_resolver=lambda _a: calc_entry,
            window_validator=lambda _h: True,
            pid_resolver=lambda _h: 9912,
            image_resolver=lambda pid: "ApplicationFrameHost.exe" if pid == 9912 else "CalculatorApp.exe",
            pid_package_resolver=calc_pkg_resolver,
            core_window_pid_resolver=lambda _h: 38020,
            core_window_hwnd_resolver=lambda _h: 12456000,
            syscommand_sender=lambda h: sys_calls_2.append(h) or True,
            post_message_sender=lambda h: wm_calls_2.append(h) or True,
            window_closed_checker=closed_after_fallback,
        )
        self.assertTrue(res_delayed["ok"], res_delayed)
        self.assertEqual(res_delayed["cleanup_status"], "closed")
        self.assertFalse(res_delayed["window_still_exists"])
        self.assertEqual(sys_calls_2, [12455063])
        self.assertEqual(wm_calls_2, [12455063, 12456000])
        self.assertIn("WM_CLOSE:frame", res_delayed["signals_sent"])
        self.assertIn("WM_CLOSE:core", res_delayed["signals_sent"])

        # 3) Close timeout: returns close_timeout, window_still_exists=True, never kills process,
        # and cleanup_task_window still releases ownership lock cleanly.
        ctrl_timeout = UniversalUIController(
            interactive_checker=lambda: {"ok": True, "status": "interactive_desktop_ready"},
            agent_desktop_driver=object(),
        )
        self.assertTrue(ctrl_timeout._resources.claim_window(7701, "task_calc_timeout")["ok"])
        ctrl_timeout._resources.mark_window_launched(
            7701,
            pid=38020,
            task_id="task_calc_timeout",
            application="Calculator",
        )
        res_timeout = ctrl_timeout.cleanup_task_window(
            task_id="task_calc_timeout",
            hwnd=7701,
            application="calculator",
            timeout=0.25,
            closer_fn=lambda h, **kw: desktop_apps.safe_close_window_by_hwnd(
                h,
                application="calculator",
                expected_pid=kw.get("expected_pid"),
                timeout=kw.get("timeout"),
                poll_interval=0.03,
                app_resolver=lambda _a: calc_entry,
                window_validator=lambda _h: True,
                pid_resolver=lambda _h: 9912,
                image_resolver=lambda pid: "ApplicationFrameHost.exe" if pid == 9912 else "CalculatorApp.exe",
                pid_package_resolver=calc_pkg_resolver,
                core_window_pid_resolver=lambda _h: 38020,
                core_window_hwnd_resolver=lambda _h: 7799,
                syscommand_sender=lambda _h: True,
                post_message_sender=lambda _h: True,
                window_closed_checker=lambda _h: False,
            ),
        )
        self.assertFalse(res_timeout["ok"])
        self.assertEqual(res_timeout["status"], "close_timeout")
        self.assertEqual(res_timeout["cleanup_status"], "close_timeout")
        self.assertTrue(res_timeout["window_still_exists"])
        self.assertTrue(res_timeout["ownership_released"])
        self.assertIsNone(ctrl_timeout._resources.get_window_owner(7701))

        # 4) PID/HWND identity change during cleanup: refuses close & releases task's own lock
        ctrl_mismatch = UniversalUIController(
            interactive_checker=lambda: {"ok": True, "status": "interactive_desktop_ready"},
            agent_desktop_driver=object(),
        )
        self.assertTrue(ctrl_mismatch._resources.claim_window(7702, "task_calc_mismatch")["ok"])
        ctrl_mismatch._resources.mark_window_launched(
            7702,
            pid=38020,
            task_id="task_calc_mismatch",
            application="Calculator",
        )
        wm_mismatch = []
        res_mismatch = ctrl_mismatch.cleanup_task_window(
            task_id="task_calc_mismatch",
            hwnd=7702,
            application="calculator",
            timeout=0.25,
            closer_fn=lambda h, **kw: desktop_apps.safe_close_window_by_hwnd(
                h,
                application="calculator",
                expected_pid=kw.get("expected_pid"),
                timeout=kw.get("timeout"),
                poll_interval=0.03,
                app_resolver=lambda _a: calc_entry,
                window_validator=lambda _h: True,
                pid_resolver=lambda _h: 99999,
                image_resolver=lambda _p: "notepad.exe",
                pid_package_resolver=calc_pkg_resolver,
                core_window_pid_resolver=lambda _h: None,
                syscommand_sender=lambda h2: wm_mismatch.append(h2) or True,
                post_message_sender=lambda h2: wm_mismatch.append(h2) or True,
                window_closed_checker=lambda _h: False,
            ),
        )
        self.assertFalse(res_mismatch["ok"])
        self.assertEqual(res_mismatch["status"], "window_identity_mismatch")
        self.assertEqual(wm_mismatch, [])
        self.assertTrue(res_mismatch["window_still_exists"])
        self.assertTrue(res_mismatch["ownership_released"])
        self.assertIsNone(ctrl_mismatch._resources.get_window_owner(7702))

        # 5) Pre-existing window preservation & lock release
        ctrl_pre = UniversalUIController(
            interactive_checker=lambda: {"ok": True, "status": "interactive_desktop_ready"},
            agent_desktop_driver=object(),
        )
        self.assertTrue(ctrl_pre._resources.claim_window(7703, "task_pre")["ok"])
        res_pre = ctrl_pre.cleanup_task_window(task_id="task_pre", hwnd=7703, application="calculator")
        self.assertFalse(res_pre["ok"])
        self.assertEqual(res_pre["status"], "preexisting_window_preserved")
        self.assertEqual(res_pre["cleanup_status"], "preexisting_window_preserved")
        self.assertTrue(res_pre["window_still_exists"])
        self.assertTrue(res_pre["ownership_released"])
        self.assertIsNone(ctrl_pre._resources.get_window_owner(7703))

        # 6) Foreign task lock refuses release (ownership_released=False)
        self.assertTrue(ctrl_pre._resources.claim_window(7704, "other_task")["ok"])
        res_foreign = ctrl_pre.cleanup_task_window(task_id="task_pre", hwnd=7704, application="calculator")
        self.assertFalse(res_foreign["ok"])
        self.assertEqual(res_foreign["status"], "window_locked_by_other_task")
        self.assertFalse(res_foreign["ownership_released"])
        self.assertEqual((ctrl_pre._resources.get_window_owner(7704) or {}).get("taskId"), "other_task")

        # 7) Lifecycle + Explorer cleanup regression with separated fields
        import tempfile

        with tempfile.TemporaryDirectory() as tmp:
            fake_exp = Path(tmp) / "explorer.exe"
            fake_exp.write_text("exe", encoding="utf-8")

            state_exp = _make_fake_agent_desktop_state()
            state_exp["windows"] = [
                {"id": "w-8801", "pid": 4400, "title": "TempFolder", "app": "File Explorer"},
            ]
            ad_exp = AgentDesktopDriver(prefer_mcp=False, runner=_fake_ad_runner_factory(state_exp))
            ctrl_exp = UniversalUIController(
                interactive_checker=lambda: {"ok": True, "status": "interactive_desktop_ready"},
                agent_desktop_driver=ad_exp,
            )
            exp_entry = {
                "ok": True,
                "name": "File Explorer",
                "key": "explorer",
                "display": "File Explorer",
                "kind": "executable",
                "target": str(fake_exp),
                "process_names": ["explorer.exe"],
                "title_hints": ["file explorer", "tempfolder"],
            }
            exp_spawned = {"done": False}

            def _exp_window_finder(app, *, preferred_title="", preferred_hwnd=None, expected_exe=None):
                if not exp_spawned["done"]:
                    return []
                return [{"hwnd": 8801, "pid": 4400, "title": "TempFolder", "image": str(fake_exp), "visible": True, "iconic": False}]

            lc_exp = ctrl_exp.execute_application_lifecycle(
                task_id="task_exp_222",
                application="explorer",
                allow_launch=True,
                launch_target_path="C:\\Temp\\Probe",
                verify_readonly_state=True,
                release_window_lock=False,
                app_resolver=lambda _q: exp_entry,
                window_finder=_exp_window_finder,
                launcher_fn=lambda _a: (exp_spawned.update({"done": True}), {"ok": True, "pid": 4400, "launch_mode": "explorer_shell_folder"})[1],
                foreground_verifier=lambda h, *args, **kw: {"ok": h == 8801, "hwnd": h, "pid": 4400, "matches_expected": True},
            )
            self.assertTrue(lc_exp["ok"], lc_exp)
            self.assertTrue(lc_exp["launched_by_task"])
            self.assertEqual(lc_exp["lifecycle_status"], "lifecycle_verified")
            self.assertFalse(lc_exp["ownership_released"])
            exp_clean = ctrl_exp.cleanup_task_window(
                task_id="task_exp_222",
                hwnd=8801,
                application="explorer",
                closer_fn=lambda h, **kw: desktop_apps.safe_close_window_by_hwnd(
                    h,
                    application="explorer",
                    expected_pid=kw.get("expected_pid"),
                    timeout=0.3,
                    poll_interval=0.02,
                    app_resolver=lambda _a: exp_entry,
                    window_validator=lambda _h: True,
                    pid_resolver=lambda _h: 4400,
                    image_resolver=lambda _p: str(fake_exp),
                    post_message_sender=lambda _h: True,
                    window_closed_checker=lambda _h: True,
                ),
            )
            self.assertTrue(exp_clean["ok"], exp_clean)
            self.assertEqual(exp_clean["cleanup_status"], "closed")
            self.assertTrue(exp_clean["ownership_released"])
            self.assertFalse(exp_clean["window_still_exists"])
            self.assertIsNone(ctrl_exp._resources.get_window_owner(8801))

    def test_phase223_uwp_corewindow_frame_resolution_uia_close_and_browser_bridge_diagnosis(self):
        import desktop_apps

        calc_entry = {
            "ok": True,
            "key": "calculator",
            "display": "Calculator",
            "kind": "uwp",
            "target": "Microsoft.WindowsCalculator_8wekyb3d8bbwe!App",
            "app_id": "Microsoft.WindowsCalculator_8wekyb3d8bbwe!App",
            "process_names": ["CalculatorApp.exe", "ApplicationFrameHost.exe"],
            "uwp_package_family": "Microsoft.WindowsCalculator_8wekyb3d8bbwe",
            "title_hints": ["calculator"],
        }

        # 1) CoreWindow HWND resolves verified ApplicationFrameWindow and closes via UIA WindowPattern.Close
        uia_targets = []
        closed_set = set()

        def _uia_ok(h: int):
            uia_targets.append(h)
            closed_set.update({4917318, 990011})
            return {"ok": True, "supported": True, "mechanism": "UIA:WindowPattern.Close"}

        res_uia = desktop_apps.safe_close_window_by_hwnd(
            4917318,
            application="calculator",
            expected_pid=38412,
            timeout=1.0,
            poll_interval=0.02,
            app_resolver=lambda _a: calc_entry,
            window_validator=lambda _h: True,
            pid_resolver=lambda h: 38412 if h == 4917318 else 9912,
            image_resolver=lambda pid: "ApplicationFrameHost.exe" if pid == 9912 else "CalculatorApp.exe",
            pid_package_resolver=lambda pid: "Microsoft.WindowsCalculator_8wekyb3d8bbwe" if pid == 38412 else "",
            core_window_hwnd_resolver=lambda h: 4917318 if h == 990011 else 0,
            core_window_pid_resolver=lambda h: 38412 if h == 4917318 else None,
            frame_hwnd_resolver=lambda h: 990011 if h == 4917318 else 0,
            uia_close_fn=_uia_ok,
            window_closed_checker=lambda h: h in closed_set,
        )
        self.assertTrue(res_uia["ok"], res_uia)
        self.assertEqual(uia_targets, [990011])
        self.assertEqual(res_uia["frame_hwnd"], 990011)
        self.assertEqual(res_uia["core_hwnd"], 4917318)
        self.assertEqual(res_uia["close_mechanism"], "UIA:WindowPattern.Close")
        self.assertIn("UIA:WindowPattern.Close", res_uia["signals_sent"])
        self.assertFalse(res_uia["window_still_exists"])

        # 2) UIA WindowPattern unavailable -> falls back to SC_CLOSE on ApplicationFrameWindow, then WM_CLOSE:frame + core
        sc_targets = []
        wm_targets = []

        def _uia_unavail(_h: int):
            return {"ok": False, "supported": False, "reason": "NO_WINDOW_PATTERN"}

        res_fb = desktop_apps.safe_close_window_by_hwnd(
            4917318,
            application="calculator",
            expected_pid=38412,
            timeout=1.2,
            poll_interval=0.03,
            app_resolver=lambda _a: calc_entry,
            window_validator=lambda _h: True,
            pid_resolver=lambda h: 38412 if h == 4917318 else 9912,
            image_resolver=lambda pid: "ApplicationFrameHost.exe" if pid == 9912 else "CalculatorApp.exe",
            pid_package_resolver=lambda pid: "Microsoft.WindowsCalculator_8wekyb3d8bbwe" if pid == 38412 else "",
            core_window_hwnd_resolver=lambda h: 4917318 if h == 990011 else 0,
            core_window_pid_resolver=lambda h: 38412 if h == 4917318 else None,
            frame_hwnd_resolver=lambda h: 990011 if h == 4917318 else 0,
            uia_close_fn=_uia_unavail,
            syscommand_sender=lambda h: sc_targets.append(h) or True,
            post_message_sender=lambda h: wm_targets.append(h) or True,
            window_closed_checker=lambda _h: len(wm_targets) >= 2,
        )
        self.assertTrue(res_fb["ok"], res_fb)
        self.assertEqual(sc_targets, [990011])
        self.assertEqual(wm_targets, [990011, 4917318])
        self.assertEqual(res_fb["signals_sent"], ["WM_SYSCOMMAND:SC_CLOSE", "WM_CLOSE:frame", "WM_CLOSE:core"])

        # 3) Unverified/unrelated ApplicationFrameWindow is refused; stays on verified hwnd and preserves close_timeout
        uia_unrelated = []
        res_unrel = desktop_apps.safe_close_window_by_hwnd(
            4917318,
            application="calculator",
            expected_pid=38412,
            timeout=0.25,
            poll_interval=0.03,
            app_resolver=lambda _a: calc_entry,
            window_validator=lambda _h: True,
            pid_resolver=lambda h: 38412 if h == 4917318 else 77777,
            image_resolver=lambda pid: "ApplicationFrameHost.exe" if pid == 77777 else ("CalculatorApp.exe" if pid == 38412 else "OtherApp.exe"),
            pid_package_resolver=lambda pid: "Microsoft.WindowsCalculator_8wekyb3d8bbwe" if pid == 38412 else "",
            core_window_hwnd_resolver=lambda _h: 0,
            core_window_pid_resolver=lambda h: 38412 if h == 4917318 else None,
            frame_hwnd_resolver=lambda _h: 888888,  # unrelated frame without Calculator CoreWindow
            uia_close_fn=lambda h: (uia_unrelated.append(h), {"ok": False, "supported": False, "reason": "NO_WINDOW_PATTERN"})[1],
            syscommand_sender=lambda _h: True,
            post_message_sender=lambda _h: True,
            window_closed_checker=lambda _h: False,
        )
        self.assertFalse(res_unrel["ok"])
        self.assertEqual(res_unrel["status"], "close_timeout")
        self.assertEqual(uia_unrelated, [4917318])
        self.assertEqual(res_unrel["frame_hwnd"], 4917318)
        self.assertEqual(res_unrel["uia_note"], "NO_WINDOW_PATTERN")
        self.assertTrue(res_unrel["window_still_exists"])

        # 4) Browser bridge diagnosis accurately reports when neither backend nor companion is listening
        ctrl_bb = UniversalUIController(
            interactive_checker=lambda: {"ok": True, "status": "interactive_desktop_ready"},
            agent_desktop_driver=object(),
        )
        ctrl_bb._browser = lambda _b, _a, _p: {"ok": False, "status": "companion_unavailable"}
        bb = ctrl_bb.diagnose_browser_bridge(backend_host="127.0.0.1", backend_port=59999)
        self.assertFalse(bb["backend_listening"])
        self.assertIsNone(bb["backend_companion_status_http"])
        self.assertEqual(bb["bridge_state"], "companion_unavailable")
        self.assertIn("Neither backend", bb["diagnosis"])

    def test_phase23_multi_category_lifecycle_settings_chrome_and_control_panel(self):
        import desktop_apps
        from universal_app_engine import SAFE_LIFECYCLE_ALLOWLIST

        allow_norm = {desktop_apps.normalize_name(a) for a in SAFE_LIFECYCLE_ALLOWLIST}
        self.assertTrue({"settings", "chrome", "control panel"}.issubset(allow_norm))
        self.assertNotIn("antigravity", allow_norm)

        # 1) Windows Settings (UWP SystemSettings + ApplicationFrameWindow) full lifecycle + safe UWP close
        state_settings = _make_fake_agent_desktop_state()
        state_settings["windows"] = [
            {"id": "w-99101", "pid": 9912, "title": "Settings", "app": "Settings"},
        ]
        ad_settings = AgentDesktopDriver(prefer_mcp=False, runner=_fake_ad_runner_factory(state_settings))
        ctrl_settings = UniversalUIController(
            interactive_checker=lambda: {"ok": True, "status": "interactive_desktop_ready"},
            agent_desktop_driver=ad_settings,
        )
        settings_entry = {
            "ok": True,
            "name": "Settings",
            "key": "settings",
            "display": "Settings",
            "kind": "uwp",
            "target": "windows.immersivecontrolpanel_cw5n1h2txyewy!microsoft.windows.immersivecontrolpanel",
            "process_names": ["SystemSettings.exe", "ApplicationFrameHost.exe"],
            "title_hints": ["settings"],
        }
        settings_spawned = {"done": False}

        def _settings_finder(app, *, preferred_title="", preferred_hwnd=None, expected_exe=None):
            if not settings_spawned["done"]:
                return []
            return [{
                "hwnd": 99101,
                "pid": 9912,
                "core_hwnd": 99102,
                "core_pid": 55200,
                "is_uwp": True,
                "image": "ApplicationFrameHost.exe",
                "title": "Settings",
                "visible": True,
                "iconic": False,
            }]

        lc_settings = ctrl_settings.execute_application_lifecycle(
            task_id="task_settings_23",
            application="settings",
            allow_launch=True,
            verify_readonly_state=True,
            release_window_lock=False,
            app_resolver=lambda _q: settings_entry,
            window_finder=_settings_finder,
            launcher_fn=lambda _a: (settings_spawned.update({"done": True}), {"ok": True, "pid": 55200})[1],
            foreground_verifier=lambda h, *args, **kw: {"ok": h == 99101, "hwnd": h, "pid": 9912, "matches_expected": True},
        )
        self.assertTrue(lc_settings["ok"], lc_settings)
        self.assertTrue(lc_settings["launched_by_task"])
        self.assertEqual(lc_settings["lifecycle_status"], "lifecycle_verified")

        closed_set = set()
        clean_settings = ctrl_settings.cleanup_task_window(
            task_id="task_settings_23",
            hwnd=99101,
            application="settings",
            closer_fn=lambda h, **kw: desktop_apps.safe_close_window_by_hwnd(
                h,
                application="settings",
                expected_pid=kw.get("expected_pid"),
                timeout=0.5,
                poll_interval=0.02,
                app_resolver=lambda _a: settings_entry,
                window_validator=lambda _h: True,
                pid_resolver=lambda x: 9912 if x == 99101 else 55200,
                image_resolver=lambda p: "ApplicationFrameHost.exe" if p == 9912 else "SystemSettings.exe",
                pid_package_resolver=lambda p: "windows.immersivecontrolpanel_cw5n1h2txyewy" if p == 55200 else "",
                core_window_hwnd_resolver=lambda x: 99102 if x == 99101 else 0,
                core_window_pid_resolver=lambda x: 55200 if x == 99102 else None,
                uia_close_fn=lambda x: (closed_set.update({99101, 99102}), {"ok": True, "supported": True})[1],
                window_closed_checker=lambda x: x in closed_set,
            ),
        )
        self.assertTrue(clean_settings["ok"], clean_settings)
        self.assertEqual(clean_settings["cleanup_status"], "closed")
        self.assertTrue(clean_settings["ownership_released"])

        # 2) Chrome pre-existing window preservation (never close user's Chrome)
        state_chrome = _make_fake_agent_desktop_state()
        state_chrome["windows"] = [
            {"id": "w-99201", "pid": 11220, "title": "Google Chrome", "app": "Google Chrome"},
        ]
        ad_chrome = AgentDesktopDriver(prefer_mcp=False, runner=_fake_ad_runner_factory(state_chrome))
        ctrl_chrome = UniversalUIController(
            interactive_checker=lambda: {"ok": True, "status": "interactive_desktop_ready"},
            agent_desktop_driver=ad_chrome,
        )
        chrome_entry = {
            "ok": True,
            "name": "Google Chrome",
            "key": "chrome",
            "display": "Google Chrome",
            "kind": "executable",
            "target": str(Path(__file__).resolve()),  # existing path stand-in for mock
            "process_names": ["chrome.exe"],
            "title_hints": ["chrome"],
        }
        lc_chrome = ctrl_chrome.execute_application_lifecycle(
            task_id="task_chrome_23",
            application="chrome",
            allow_launch=True,
            verify_readonly_state=True,
            release_window_lock=False,
            app_resolver=lambda _q: chrome_entry,
            window_finder=lambda *a, **kw: [{"hwnd": 99201, "pid": 11220, "image": "chrome.exe", "title": "Google Chrome", "visible": True, "iconic": False}],
            launcher_fn=lambda _a: self.fail("Pre-existing Chrome must not be relaunched"),
            foreground_verifier=lambda h, *args, **kw: {"ok": h == 99201, "hwnd": h, "pid": 11220, "matches_expected": True},
        )
        self.assertTrue(lc_chrome["ok"], lc_chrome)
        self.assertFalse(lc_chrome["launched_by_task"])
        clean_chrome = ctrl_chrome.cleanup_task_window(
            task_id="task_chrome_23",
            hwnd=99201,
            application="chrome",
            closer_fn=lambda *a, **kw: self.fail("Pre-existing Chrome must NEVER be closed"),
        )
        self.assertFalse(clean_chrome["ok"])
        self.assertEqual(clean_chrome["status"], "preexisting_window_preserved")
        self.assertTrue(clean_chrome["ownership_released"])

        # 3) Control Panel PIDL .lnk shortcut (empty TargetPath) resolves explorer.exe cleanly
        import tempfile
        with tempfile.TemporaryDirectory() as tmp:
            fake_lnk = Path(tmp) / "Control Panel.lnk"
            fake_lnk.write_text("lnk", encoding="utf-8")
            state_cp = _make_fake_agent_desktop_state()
            state_cp["windows"] = [
                {"id": "w-99301", "pid": 4410, "title": "Control Panel", "app": "Control Panel"},
            ]
            ad_cp = AgentDesktopDriver(prefer_mcp=False, runner=_fake_ad_runner_factory(state_cp))
            ctrl_cp = UniversalUIController(
                interactive_checker=lambda: {"ok": True, "status": "interactive_desktop_ready"},
                agent_desktop_driver=ad_cp,
            )
            cp_entry = {
                "ok": True,
                "name": "Control Panel",
                "key": "control panel",
                "display": "Control Panel",
                "kind": "shortcut",
                "target": str(fake_lnk),
                "process_names": ["explorer.exe", "control.exe"],
                "title_hints": ["control panel"],
            }
            cp_spawned = {"done": False}
            lc_cp = ctrl_cp.execute_application_lifecycle(
                task_id="task_cp_23",
                application="control panel",
                allow_launch=True,
                verify_readonly_state=True,
                release_window_lock=True,
                app_resolver=lambda _q: cp_entry,
                shortcut_target_resolver=lambda _p: None,  # PIDL namespace empty TargetPath
                window_finder=lambda *a, **kw: (
                    [{"hwnd": 99301, "pid": 4410, "image": "explorer.exe", "title": "Control Panel", "visible": True, "iconic": False}]
                    if cp_spawned["done"] else []
                ),
                launcher_fn=lambda _a: (cp_spawned.update({"done": True}), {"ok": True, "pid": 4410})[1],
                foreground_verifier=lambda h, *args, **kw: {"ok": h == 99301, "hwnd": h, "pid": 4410, "matches_expected": True},
            )
            self.assertTrue(lc_cp["ok"], lc_cp)
            self.assertTrue(lc_cp["launched_by_task"])
            self.assertEqual(lc_cp["lifecycle_status"], "lifecycle_verified")

    def test_phase23_live_failure_regressions_settings_corewindow_and_control_panel_progman_guard(self):
        import desktop_apps

        # 1) Control Panel discovery NEVER selects Program Manager (1902098) or unrelated Explorer folder
        cp_wins = desktop_apps.find_application_windows(
            "control panel",
            win32_enumerator=lambda: [
                {"hwnd": 1902098, "title": "Program Manager", "class_name": "Progman", "visible": True, "iconic": False, "width": 1920, "height": 1080},
                {"hwnd": 1902099, "title": "Downloads", "class_name": "CabinetWClass", "visible": True, "iconic": False, "width": 1200, "height": 800},
                {"hwnd": 1902100, "title": "Control Panel", "class_name": "CabinetWClass", "visible": True, "iconic": False, "width": 1000, "height": 700},
            ],
            pid_resolver=lambda h: 4100,
            image_resolver=lambda _p: "C:\\Windows\\explorer.exe",
            window_validator=lambda _h: True,
            iconic_checker=lambda _h: False,
            expected_exe="C:\\Windows\\explorer.exe",
        )
        self.assertEqual([w["hwnd"] for w in cp_wins], [1902100])
        self.assertEqual(cp_wins[0]["title"], "Control Panel")

        # 2) Settings discovery prioritizes ApplicationFrameWindow over CoreWindow 5442238 (PID 24780)
        settings_wins = desktop_apps.find_application_windows(
            "settings",
            win32_enumerator=lambda: [
                {"hwnd": 5442238, "title": "Settings", "class_name": "Windows.UI.Core.CoreWindow", "visible": True, "iconic": False, "width": 1200, "height": 800},
                {"hwnd": 99801, "title": "Settings", "class_name": "ApplicationFrameWindow", "visible": True, "iconic": False, "width": 1200, "height": 800},
            ],
            pid_resolver=lambda h: 24780 if h == 5442238 else 9912,
            image_resolver=lambda p: "C:\\Windows\\System32\\ApplicationFrameHost.exe" if p == 9912 else "C:\\Windows\\ImmersiveControlPanel\\SystemSettings.exe",
            pid_package_resolver=lambda p: "windows.immersivecontrolpanel_cw5n1h2txyewy" if p == 24780 else "",
            core_window_hwnd_resolver=lambda h: 5442238 if h == 99801 else 0,
            core_window_pid_resolver=lambda h: 24780 if h == 5442238 else None,
            window_validator=lambda _h: True,
            iconic_checker=lambda _h: False,
        )
        self.assertGreaterEqual(len(settings_wins), 1)
        self.assertEqual(settings_wins[0]["hwnd"], 99801)
        self.assertTrue(settings_wins[0]["is_uwp"])
        self.assertEqual(settings_wins[0]["core_hwnd"], 5442238)

        # 3) Even when cleanup fails with NO_WINDOW_PATTERN + timeout, lock is released and window_still_exists=True
        ctrl = UniversalUIController(
            interactive_checker=lambda: {"ok": True, "status": "interactive_desktop_ready"},
            agent_desktop_driver=object(),
        )
        self.assertTrue(ctrl._resources.claim_window(5442238, "task_settings_fail")["ok"])
        ctrl._resources.mark_window_launched(5442238, pid=24780, task_id="task_settings_fail", application="Settings")
        self.assertIsNotNone(ctrl._resources.get_window_owner(5442238))  # pre-cleanup: held

        settings_entry = {
            "ok": True,
            "name": "Settings",
            "key": "settings",
            "kind": "uwp",
            "target": "windows.immersivecontrolpanel_cw5n1h2txyewy!microsoft.windows.immersivecontrolpanel",
        }
        clean_fail = ctrl.cleanup_task_window(
            task_id="task_settings_fail",
            hwnd=5442238,
            application="settings",
            timeout=0.25,
            closer_fn=lambda h, **kw: desktop_apps.safe_close_window_by_hwnd(
                h,
                application="settings",
                expected_pid=kw.get("expected_pid"),
                timeout=kw.get("timeout"),
                poll_interval=0.03,
                app_resolver=lambda _a: settings_entry,
                window_validator=lambda _h: True,
                pid_resolver=lambda _h: 24780,
                image_resolver=lambda _p: "C:\\Windows\\ImmersiveControlPanel\\SystemSettings.exe",
                pid_package_resolver=lambda _p: "windows.immersivecontrolpanel_cw5n1h2txyewy",
                core_window_hwnd_resolver=lambda _h: 0,
                core_window_pid_resolver=lambda _h: 24780,
                frame_hwnd_resolver=lambda _h: 0,
                uia_close_fn=lambda _h: {"ok": False, "supported": False, "reason": "NO_WINDOW_PATTERN"},
                syscommand_sender=lambda _h: True,
                post_message_sender=lambda _h: True,
                window_closed_checker=lambda _h: False,
            ),
        )
        self.assertFalse(clean_fail["ok"])
        self.assertEqual(clean_fail["cleanup_status"], "close_timeout")
        self.assertTrue(clean_fail["window_still_exists"])
        self.assertTrue(clean_fail["ownership_released"])
        self.assertIsNone(ctrl._resources.get_window_owner(5442238))  # post-cleanup: released

    def test_phase23_settings_ad_uwp_hierarchy_correlation_and_control_panel_control_exe(self):
        from unittest import mock
        import tempfile
        import desktop_apps

        # 1) Settings: Agent Desktop exposes CoreWindow w-8784450 (PID 39592) while chosen_win has frame 3213110
        #    and stale core_hwnd=None -> fresh UWP hierarchy correlation must match w-8784450 without title matching.
        state_s = _make_fake_agent_desktop_state()
        state_s["windows"] = [
            {"id": "w-8784450", "pid": 39592, "title": "Settings", "app": "SystemSettings"},
        ]
        ad_s = AgentDesktopDriver(prefer_mcp=False, runner=_fake_ad_runner_factory(state_s))
        ctrl_s = UniversalUIController(
            interactive_checker=lambda: {"ok": True, "status": "interactive_desktop_ready"},
            agent_desktop_driver=ad_s,
        )
        s_entry = {
            "ok": True,
            "name": "Settings",
            "key": "settings",
            "kind": "uwp",
            "target": "windows.immersivecontrolpanel_cw5n1h2txyewy!microsoft.windows.immersivecontrolpanel",
        }
        s_spawned = {"done": False}
        with mock.patch.object(desktop_apps, "_find_core_window_hwnd", side_effect=lambda h: 8784450 if h == 3213110 else 0), \
             mock.patch.object(desktop_apps, "_resolve_uwp_frame_hwnd", side_effect=lambda h: 3213110 if h == 8784450 else 0), \
             mock.patch.object(desktop_apps, "_is_uwp_window_pair", side_effect=lambda f, c, **kw: {f, c} == {3213110, 8784450}), \
             mock.patch.object(desktop_apps, "_window_pid", side_effect=lambda h: 39592 if h == 8784450 else 9912):
            lc_s = ctrl_s.execute_application_lifecycle(
                task_id="task_settings_ad_23",
                application="settings",
                allow_launch=True,
                verify_readonly_state=True,
                release_window_lock=True,
                app_resolver=lambda _q: s_entry,
                window_finder=lambda *a, **kw: (
                    [{"hwnd": 3213110, "pid": 9912, "core_hwnd": None, "core_pid": None, "is_uwp": True, "image": "ApplicationFrameHost.exe", "title": "Settings", "visible": True, "iconic": False}]
                    if s_spawned["done"] else []
                ),
                launcher_fn=lambda _a: (s_spawned.update({"done": True}), {"ok": True, "pid": 39592})[1],
                foreground_verifier=lambda h, *args, **kw: {"ok": h == 3213110, "hwnd": h, "pid": 9912, "matches_expected": True},
            )
        self.assertTrue(lc_s["ok"], lc_s)
        self.assertEqual(lc_s["hwnd"], 3213110)
        self.assertIn(lc_s["state_result"]["status"], ("state_verified", "property_read"))

        # 2) Control Panel: launches control.exe (not explorer.exe shell:::{26EE...}) and fails closed on timeout
        with tempfile.TemporaryDirectory() as tmp:
            fake_lnk = Path(tmp) / "Control Panel.lnk"
            fake_lnk.write_text("lnk", encoding="utf-8")
            ctrl_cp = UniversalUIController(
                interactive_checker=lambda: {"ok": True, "status": "interactive_desktop_ready"},
                agent_desktop_driver=object(),
            )
            cp_entry = {
                "ok": True,
                "name": "Control Panel",
                "key": "control panel",
                "kind": "shortcut",
                "target": str(fake_lnk),
            }
            popen_calls = []

            class _FakeProc:
                pid = 44556

            with mock.patch("shutil.which", return_value="C:\\Windows\\System32\\control.exe"), \
                 mock.patch("subprocess.Popen", side_effect=lambda cmd, **kw: (popen_calls.append(cmd), _FakeProc())[1]):
                lc_cp = ctrl_cp.execute_application_lifecycle(
                    task_id="task_cp_timeout_23",
                    application="control panel",
                    allow_launch=True,
                    timeout=0.25,
                    poll_interval=0.03,
                    app_resolver=lambda _q: cp_entry,
                    shortcut_target_resolver=lambda _p: None,
                    process_enumerator=lambda *a, **kw: [{"pid": 44556}],
                    window_finder=lambda *a, **kw: [],  # never appears -> must fail closed!
                )
            self.assertEqual(popen_calls, [["C:\\Windows\\System32\\control.exe"]])
            self.assertFalse(lc_cp["ok"])
            self.assertEqual(lc_cp["lifecycle_status"], "launch_timeout")

    def test_phase23_settings_corewindow_target_and_control_panel_shortcut_cleanup(self):
        from unittest import mock
        import tempfile
        import desktop_apps

        # 1) Settings: chosen_win has CoreWindow 4852682 (PID 33596) while Agent Desktop exposes hosting frame w-11667650
        state_s = _make_fake_agent_desktop_state()
        state_s["windows"] = [
            {"id": "w-11667650", "pid": 9912, "title": "Settings", "app": "ApplicationFrameHost"},
        ]
        ad_s = AgentDesktopDriver(prefer_mcp=False, runner=_fake_ad_runner_factory(state_s))
        ctrl_s = UniversalUIController(
            interactive_checker=lambda: {"ok": True, "status": "interactive_desktop_ready"},
            agent_desktop_driver=ad_s,
        )
        s_entry = {
            "ok": True,
            "name": "Settings",
            "key": "settings",
            "kind": "uwp",
            "target": "windows.immersivecontrolpanel_cw5n1h2txyewy!microsoft.windows.immersivecontrolpanel",
        }
        s_spawned = {"done": False}
        with mock.patch.object(desktop_apps, "_get_win32_window_class", side_effect=lambda h: "windows.ui.core.corewindow" if h == 4852682 else "applicationframewindow"), \
             mock.patch.object(desktop_apps, "_resolve_uwp_frame_hwnd", side_effect=lambda h: 11667650 if h == 4852682 else 0), \
             mock.patch.object(desktop_apps, "_find_core_window_hwnd", side_effect=lambda h: 4852682 if h == 11667650 else 0), \
             mock.patch.object(desktop_apps, "_is_uwp_window_pair", side_effect=lambda f, c, **kw: (f, c) == (11667650, 4852682)), \
             mock.patch.object(desktop_apps, "_window_pid", side_effect=lambda h: 33596 if h == 4852682 else 9912):
            lc_s = ctrl_s.execute_application_lifecycle(
                task_id="task_settings_core_23",
                application="settings",
                allow_launch=True,
                verify_readonly_state=True,
                release_window_lock=True,
                app_resolver=lambda _q: s_entry,
                window_finder=lambda *a, **kw: (
                    [{"hwnd": 4852682, "pid": 33596, "core_hwnd": None, "core_pid": None, "is_uwp": False, "image": "SystemSettings.exe", "title": "Settings", "visible": True, "iconic": False}]
                    if s_spawned["done"] else []
                ),
                launcher_fn=lambda _a: (s_spawned.update({"done": True}), {"ok": True, "pid": 33596})[1],
                foreground_verifier=lambda h, *args, **kw: {"ok": h == 4852682, "hwnd": h, "pid": 33596, "matches_expected": True},
            )
        self.assertTrue(lc_s["ok"], lc_s)
        self.assertIn(lc_s["state_result"]["status"], ("state_verified", "property_read"))

        # 2) Control Panel .lnk (empty TargetPath) verifies explorer.exe + CabinetWClass on close, and rejects Progman
        with tempfile.TemporaryDirectory() as tmp:
            fake_lnk = Path(tmp) / "Control Panel.lnk"
            fake_lnk.write_text("lnk", encoding="utf-8")
            cp_entry = {
                "ok": True,
                "name": "Control Panel",
                "key": "control panel",
                "kind": "shortcut",
                "target": str(fake_lnk),
            }
            with mock.patch.object(desktop_apps, "_resolve_shortcut_target", return_value=None), \
                 mock.patch.object(desktop_apps, "_resolve_explorer_executable", return_value="C:\\Windows\\explorer.exe"), \
                 mock.patch.object(desktop_apps, "_get_win32_window_class", return_value="cabinetwclass"):
                res_cp_ok = desktop_apps.safe_close_window_by_hwnd(
                    5442872,
                    application="control panel",
                    expected_pid=28976,
                    timeout=0.3,
                    poll_interval=0.02,
                    app_resolver=lambda _a: cp_entry,
                    window_validator=lambda _h: True,
                    pid_resolver=lambda _h: 28976,
                    image_resolver=lambda _p: "C:\\Windows\\explorer.exe",
                    post_message_sender=lambda _h: True,
                    window_closed_checker=lambda _h: True,
                )
            self.assertTrue(res_cp_ok["ok"], res_cp_ok)
            self.assertEqual(res_cp_ok["cleanup_status"], "closed")

            with mock.patch.object(desktop_apps, "_resolve_shortcut_target", return_value=None), \
                 mock.patch.object(desktop_apps, "_resolve_explorer_executable", return_value="C:\\Windows\\explorer.exe"), \
                 mock.patch.object(desktop_apps, "_get_win32_window_class", return_value="progman"):
                res_cp_progman = desktop_apps.safe_close_window_by_hwnd(
                    1902098,
                    application="control panel",
                    expected_pid=28976,
                    app_resolver=lambda _a: cp_entry,
                )
            self.assertFalse(res_cp_progman["ok"])
            self.assertEqual(res_cp_progman["status"], "refused_desktop_shell_window")

    def test_phase24_office_com_plus_uia_media_brave_and_whatsapp_preservation(self):
        from unittest import mock
        import tempfile
        import desktop_apps
        from universal_app_engine import SAFE_LIFECYCLE_ALLOWLIST

        allow_norm = {desktop_apps.normalize_name(a) for a in SAFE_LIFECYCLE_ALLOWLIST}
        self.assertTrue(
            {"brave", "excel", "word", "powerpoint", "onenote", "vlc", "spotify", "whatsapp"}.issubset(allow_norm)
        )
        self.assertNotIn("antigravity", allow_norm)

        # 1) Office (Excel): DRIVER_UFO_COM verifies COM + UIA, and falls back to UIA if COM ROT is not ready
        state_xl = _make_fake_agent_desktop_state()
        state_xl["windows"] = [{"id": "w-66101", "pid": 41200, "title": "Excel", "app": "EXCEL"}]
        ad_xl = AgentDesktopDriver(prefer_mcp=False, runner=_fake_ad_runner_factory(state_xl))
        fake_ufo = mock.MagicMock()
        fake_ufo.execute_com_operation.return_value = {"ok": False, "status": "com_unavailable"}
        fake_ufo.batch_validator = mock.MagicMock(enabled=False)

        ctrl_xl = UniversalUIController(
            interactive_checker=lambda: {"ok": True, "status": "interactive_desktop_ready"},
            agent_desktop_driver=ad_xl,
            ufo_adapter=fake_ufo,
        )
        with tempfile.TemporaryDirectory() as tmp:
            fake_xl = Path(tmp) / "EXCEL.EXE"
            fake_xl.write_text("exe", encoding="utf-8")
            xl_entry = {"ok": True, "name": "Excel", "key": "excel", "kind": "executable", "target": str(fake_xl)}
            xl_spawned = {"done": False}
            lc_xl = ctrl_xl.execute_application_lifecycle(
                task_id="task_excel_24",
                application="excel",
                allow_launch=True,
                verify_readonly_state=True,
                release_window_lock=True,
                app_resolver=lambda _q: xl_entry,
                window_finder=lambda *a, **kw: (
                    [{"hwnd": 66101, "pid": 41200, "image": str(fake_xl), "title": "Excel", "visible": True, "iconic": False}]
                    if xl_spawned["done"] else []
                ),
                launcher_fn=lambda _a: (xl_spawned.update({"done": True}), {"ok": True, "pid": 41200})[1],
                foreground_verifier=lambda h, *args, **kw: {"ok": h == 66101, "hwnd": h, "pid": 41200, "matches_expected": True},
            )
        self.assertTrue(lc_xl["ok"], lc_xl)
        self.assertEqual(lc_xl["state_result"]["status"], "office_uia_verified")
        self.assertTrue(lc_xl["state_result"]["uia_ok"])
        self.assertFalse(lc_xl["state_result"]["com_ok"])

        # 2) Media (VLC executable): full 9-stage lifecycle + safe cleanup
        state_vlc = _make_fake_agent_desktop_state()
        state_vlc["windows"] = [{"id": "w-66201", "pid": 41300, "title": "VLC media player", "app": "vlc"}]
        ad_vlc = AgentDesktopDriver(prefer_mcp=False, runner=_fake_ad_runner_factory(state_vlc))
        ctrl_vlc = UniversalUIController(
            interactive_checker=lambda: {"ok": True, "status": "interactive_desktop_ready"},
            agent_desktop_driver=ad_vlc,
        )
        with tempfile.TemporaryDirectory() as tmp:
            fake_vlc = Path(tmp) / "vlc.exe"
            fake_vlc.write_text("exe", encoding="utf-8")
            vlc_entry = {"ok": True, "name": "VLC media player", "key": "vlc", "kind": "executable", "target": str(fake_vlc)}
            vlc_spawned = {"done": False}
            lc_vlc = ctrl_vlc.execute_application_lifecycle(
                task_id="task_vlc_24",
                application="vlc",
                allow_launch=True,
                verify_readonly_state=True,
                release_window_lock=False,
                app_resolver=lambda _q: vlc_entry,
                window_finder=lambda *a, **kw: (
                    [{"hwnd": 66201, "pid": 41300, "image": str(fake_vlc), "title": "VLC media player", "visible": True, "iconic": False}]
                    if vlc_spawned["done"] else []
                ),
                launcher_fn=lambda _a: (vlc_spawned.update({"done": True}), {"ok": True, "pid": 41300})[1],
                foreground_verifier=lambda h, *args, **kw: {"ok": h == 66201, "hwnd": h, "pid": 41300, "matches_expected": True},
            )
            self.assertTrue(lc_vlc["ok"], lc_vlc)
            clean_vlc = ctrl_vlc.cleanup_task_window(
                task_id="task_vlc_24",
                hwnd=66201,
                application="vlc",
                closer_fn=lambda h, **kw: desktop_apps.safe_close_window_by_hwnd(
                    h,
                    application="vlc",
                    expected_pid=kw.get("expected_pid"),
                    timeout=0.3,
                    poll_interval=0.02,
                    app_resolver=lambda _a: vlc_entry,
                    window_validator=lambda _h: True,
                    pid_resolver=lambda _h: 41300,
                    image_resolver=lambda _p: str(fake_vlc),
                    post_message_sender=lambda _h: True,
                    window_closed_checker=lambda _h: True,
                ),
            )
            self.assertTrue(clean_vlc["ok"], clean_vlc)
            self.assertTrue(clean_vlc["ownership_released"])

        # 3) Communication (WhatsApp UWP): pre-existing logged-in user session preserved, never closed
        state_wa = _make_fake_agent_desktop_state()
        state_wa["windows"] = [{"id": "w-66301", "pid": 9912, "title": "WhatsApp", "app": "WhatsApp"}]
        ad_wa = AgentDesktopDriver(prefer_mcp=False, runner=_fake_ad_runner_factory(state_wa))
        ctrl_wa = UniversalUIController(
            interactive_checker=lambda: {"ok": True, "status": "interactive_desktop_ready"},
            agent_desktop_driver=ad_wa,
        )
        wa_entry = {
            "ok": True,
            "name": "WhatsApp",
            "key": "whatsapp",
            "kind": "uwp",
            "target": "5319275A.WhatsAppDesktop_cv1g1gvanyjgm!App",
        }
        lc_wa = ctrl_wa.execute_application_lifecycle(
            task_id="task_wa_24",
            application="whatsapp",
            allow_launch=True,
            verify_readonly_state=True,
            release_window_lock=False,
            app_resolver=lambda _q: wa_entry,
            window_finder=lambda *a, **kw: [{"hwnd": 66301, "pid": 9912, "core_hwnd": 66302, "core_pid": 41400, "is_uwp": True, "image": "ApplicationFrameHost.exe", "title": "WhatsApp", "visible": True, "iconic": False}],
            launcher_fn=lambda _a: self.fail("Pre-existing WhatsApp must not be relaunched"),
            foreground_verifier=lambda h, *args, **kw: {"ok": h == 66301, "hwnd": h, "pid": 9912, "matches_expected": True},
        )
        self.assertTrue(lc_wa["ok"], lc_wa)
        self.assertFalse(lc_wa["launched_by_task"])
        clean_wa = ctrl_wa.cleanup_task_window(
            task_id="task_wa_24",
            hwnd=66301,
            application="whatsapp",
            closer_fn=lambda *a, **kw: self.fail("Pre-existing WhatsApp must NEVER be closed"),
        )
        self.assertFalse(clean_wa["ok"])
        self.assertEqual(clean_wa["status"], "preexisting_window_preserved")
        self.assertTrue(clean_wa["ownership_released"])

    def test_phase24_office_zero_doc_com_already_closed_office_uia_close_and_whatsapp_pkg(self):
        from unittest import mock
        import tempfile
        import desktop_apps
        from microsoft_ufo_adapter import WinCOMAppAdapter

        # 1) Excel, Word, PowerPoint COM read_state with 0 open workbooks/documents/presentations -> ok=True
        class _EmptyColl:
            Count = 0

        class _FakeExcel:
            Name = "Microsoft Excel"
            Version = "16.0"
            Hwnd = 11101
            Workbooks = _EmptyColl()
            ActiveWorkbook = None

        class _FakeWord:
            Name = "Microsoft Word"
            Version = "16.0"
            Documents = _EmptyColl()

            @property
            def ActiveDocument(self):
                raise RuntimeError("This command is not available because no document is open.")

        class _FakePpt:
            Name = "Microsoft PowerPoint"
            Version = "16.0"
            Presentations = _EmptyColl()

            @property
            def ActivePresentation(self):
                raise RuntimeError("There is no active presentation.")

        com_xl = WinCOMAppAdapter(com_connector=lambda clsid: _FakeExcel() if clsid == "Excel.Application" else None)
        com_xl.is_com_runtime_available = lambda: True
        res_xl = com_xl.execute_operation(application="excel", operation="read_state")
        self.assertTrue(res_xl["ok"], res_xl)
        self.assertEqual(res_xl["open_workbooks"], 0)
        self.assertEqual(res_xl["application_name"], "Microsoft Excel")

        com_wd = WinCOMAppAdapter(com_connector=lambda clsid: _FakeWord() if clsid == "Word.Application" else None)
        com_wd.is_com_runtime_available = lambda: True
        res_wd = com_wd.execute_operation(application="word", operation="read_state")
        self.assertTrue(res_wd["ok"], res_wd)
        self.assertEqual(res_wd["open_documents"], 0)

        com_pp = WinCOMAppAdapter(com_connector=lambda clsid: _FakePpt() if clsid == "PowerPoint.Application" else None)
        com_pp.is_com_runtime_available = lambda: True
        res_pp = com_pp.execute_operation(application="powerpoint", operation="read_state")
        self.assertTrue(res_pp["ok"], res_pp)
        self.assertEqual(res_pp["open_presentations"], 0)

        # 2) Already-destroyed HWND (e.g. Excel/PowerPoint splash gone) -> already_closed, window_still_exists=False
        res_gone = desktop_apps.safe_close_window_by_hwnd(
            881234,
            application="excel",
            app_resolver=lambda _a: {"ok": True, "kind": "executable", "target": "C:\\Office\\EXCEL.EXE"},
            window_validator=lambda _h: False,
            window_closed_checker=lambda _h: True,
        )
        self.assertTrue(res_gone["ok"], res_gone)
        self.assertEqual(res_gone["status"], "already_closed")
        self.assertEqual(res_gone["cleanup_status"], "already_closed")
        self.assertFalse(res_gone["window_still_exists"])

        # 3) Word / OneNote safe close prefers UIA WindowPattern.Close
        with tempfile.TemporaryDirectory() as tmp:
            fake_wd = Path(tmp) / "WINWORD.EXE"
            fake_wd.write_text("exe", encoding="utf-8")
            uia_called = []
            res_wd_close = desktop_apps.safe_close_window_by_hwnd(
                881235,
                application="word",
                expected_pid=24680,
                timeout=0.4,
                poll_interval=0.02,
                app_resolver=lambda _a: {"ok": True, "kind": "executable", "target": str(fake_wd)},
                window_validator=lambda _h: True,
                pid_resolver=lambda _h: 24680,
                image_resolver=lambda _p: str(fake_wd),
                uia_close_fn=lambda h: (uia_called.append(h), {"ok": True, "supported": True})[1],
                window_closed_checker=lambda _h: len(uia_called) > 0,
            )
            self.assertTrue(res_wd_close["ok"], res_wd_close)
            self.assertEqual(uia_called, [881235])
            self.assertEqual(res_wd_close["close_mechanism"], "UIA:WindowPattern.Close")

        # 4) WhatsApp UWP package-family + WhatsApp.Root.exe process discovery
        exe_names, _, _ = desktop_apps._expected_exe_basenames_for_app("whatsapp")
        self.assertIn("whatsapp.root.exe", exe_names)
        with mock.patch.object(desktop_apps, "resolve_application", return_value={"ok": True, "kind": "uwp", "target": "5319275A.WhatsAppDesktop_cv1g1gvanyjgm!App"}), \
             mock.patch.object(desktop_apps, "_enumerate_processes_by_image", side_effect=lambda base, **kw: [{"pid": 55111, "image": "C:\\Program Files\\WindowsApps\\5319275A.WhatsAppDesktop_2.24_x64__cv1g1gvanyjgm\\WhatsApp.Root.exe"}] if base == "whatsapp.root.exe" else []), \
             mock.patch.object(desktop_apps, "_enumerate_uwp_package_processes", return_value=[]):
            procs = desktop_apps.enumerate_application_processes("whatsapp")
        self.assertEqual([p["pid"] for p in procs], [55111])

    def test_phase24_word_com_quit_onenote_splash_rediscovery_and_whatsapp_winui_fallback(self):
        from unittest import mock
        import tempfile
        import desktop_apps

        # 1) Word modal activation dialog: UIA + WM_CLOSE don't close -> COM:Word.Application.Quit(0) closes cleanly
        with tempfile.TemporaryDirectory() as tmp:
            fake_wd = Path(tmp) / "WINWORD.EXE"
            fake_wd.write_text("exe", encoding="utf-8")
            quit_calls = []
            res_wd = desktop_apps.safe_close_window_by_hwnd(
                4128870,
                application="word",
                expected_pid=26460,
                timeout=0.5,
                poll_interval=0.02,
                app_resolver=lambda _a: {"ok": True, "kind": "executable", "target": str(fake_wd)},
                window_validator=lambda _h: True,
                pid_resolver=lambda _h: 26460,
                image_resolver=lambda _p: str(fake_wd),
                uia_close_fn=lambda _h: {"ok": False, "supported": False, "reason": "MODAL_BLOCKED"},
                syscommand_sender=lambda _h: True,
                post_message_sender=lambda _h: True,
                com_quit_fn=lambda h, pid: (quit_calls.append((h, pid)), {"ok": True, "mechanism": "COM:Word.Application.Quit"})[1],
                window_closed_checker=lambda _h: len(quit_calls) > 0,
            )
            self.assertTrue(res_wd["ok"], res_wd)
            self.assertEqual(quit_calls, [(4128870, 26460)])
            self.assertEqual(res_wd["close_mechanism"], "COM:Word.Application.Quit")

        # 2) OneNote transient splash HWND disappears before state verification -> bounded rediscovery finds real window
        state_on = _make_fake_agent_desktop_state()
        state_on["windows"] = [{"id": "w-591999", "pid": 12672, "title": "Sign In", "app": "ONENOTE"}]
        ad_on = AgentDesktopDriver(prefer_mcp=False, runner=_fake_ad_runner_factory(state_on))
        ctrl_on = UniversalUIController(
            interactive_checker=lambda: {"ok": True, "status": "interactive_desktop_ready"},
            agent_desktop_driver=ad_on,
        )
        with tempfile.TemporaryDirectory() as tmp:
            fake_on = Path(tmp) / "ONENOTE.EXE"
            fake_on.write_text("exe", encoding="utf-8")
            on_entry = {"ok": True, "name": "OneNote", "key": "onenote", "kind": "executable", "target": str(fake_on)}
            find_calls = {"n": 0}

            def _on_finder(*a, **kw):
                find_calls["n"] += 1
                if find_calls["n"] == 1:
                    return []
                if find_calls["n"] == 2:
                    return [{"hwnd": 591764, "pid": 12672, "image": str(fake_on), "title": "", "visible": True, "iconic": False}]
                return [{"hwnd": 591999, "pid": 12672, "image": str(fake_on), "title": "Sign In", "visible": True, "iconic": False}]

            lc_on = ctrl_on.execute_application_lifecycle(
                task_id="task_onenote_splash_24",
                application="onenote",
                allow_launch=True,
                verify_readonly_state=True,
                release_window_lock=True,
                poll_interval=0.02,
                app_resolver=lambda _q: on_entry,
                window_finder=_on_finder,
                launcher_fn=lambda _a: {"ok": True, "pid": 12672},
                foreground_verifier=lambda h, *args, **kw: {"ok": True, "hwnd": h, "pid": 12672, "matches_expected": True},
            )
        self.assertTrue(lc_on["ok"], lc_on)
        self.assertEqual(lc_on["hwnd"], 591999)

        # 3) WhatsApp WinUI3 (winuidesktopwin32windowclass): UIA ignored -> SC_CLOSE + WM_CLOSE fallback closes cleanly
        sc_wa = []
        wm_wa = []
        wa_entry = {
            "ok": True,
            "name": "WhatsApp",
            "key": "whatsapp",
            "kind": "uwp",
            "target": "5319275A.WhatsAppDesktop_cv1g1gvanyjgm!App",
        }
        with mock.patch.object(desktop_apps, "_get_win32_window_class", return_value="winuidesktopwin32windowclass"):
            res_wa = desktop_apps.safe_close_window_by_hwnd(
                724082,
                application="whatsapp",
                expected_pid=18012,
                timeout=0.5,
                poll_interval=0.02,
                app_resolver=lambda _a: wa_entry,
                window_validator=lambda _h: True,
                pid_resolver=lambda _h: 18012,
                image_resolver=lambda _p: "C:\\Program Files\\WindowsApps\\5319275A.WhatsAppDesktop_2.24_x64__cv1g1gvanyjgm\\WhatsApp.Root.exe",
                pid_package_resolver=lambda _p: "5319275A.WhatsAppDesktop_cv1g1gvanyjgm",
                core_window_hwnd_resolver=lambda _h: 0,
                core_window_pid_resolver=lambda _h: 18012,
                uia_close_fn=lambda _h: {"ok": True, "supported": True},  # WinUI3 accepts UIA call but stays open
                syscommand_sender=lambda h: sc_wa.append(h) or True,
                post_message_sender=lambda h: wm_wa.append(h) or True,
                window_closed_checker=lambda _h: len(wm_wa) > 0,
            )
        self.assertTrue(res_wa["ok"], res_wa)
        self.assertEqual(sc_wa, [724082])
        self.assertEqual(wm_wa, [724082])
        self.assertIn("WM_SYSCOMMAND:SC_CLOSE", res_wa["signals_sent"])
        self.assertIn("WM_CLOSE:frame", res_wa["signals_sent"])

    def test_phase24_whatsapp_hidden_fallback_and_onenote_disappeared_status(self):
        from unittest import mock
        import tempfile
        import desktop_apps

        # 1) WhatsApp: UIA WindowPattern.Close hides/minimizes window (IsWindowVisible=False, IsWindow=True) ->
        #    _identity_ok(allow_hidden=True) must still allow SC_CLOSE + WM_CLOSE fallback to execute!
        sc_wa = []
        wm_wa = []
        wa_entry = {
            "ok": True,
            "name": "WhatsApp",
            "key": "whatsapp",
            "kind": "uwp",
            "target": "5319275A.WhatsAppDesktop_cv1g1gvanyjgm!App",
        }
        visible_state = {"visible": True, "alive": True}
        with mock.patch.object(desktop_apps, "_get_win32_window_class", return_value="winuidesktopwin32windowclass"), \
             mock.patch.object(desktop_apps, "_is_valid_visible_window", side_effect=lambda _h: visible_state["visible"]):
            def _uia_hides(_h):
                visible_state["visible"] = False
                return {"ok": True, "supported": True}

            def _wm_closes(_h):
                wm_wa.append(_h)
                visible_state["alive"] = False
                return True

            res_wa = desktop_apps.safe_close_window_by_hwnd(
                724082,
                application="whatsapp",
                expected_pid=18012,
                timeout=0.5,
                poll_interval=0.02,
                app_resolver=lambda _a: wa_entry,
                pid_resolver=lambda _h: 18012,
                image_resolver=lambda _p: "C:\\Program Files\\WindowsApps\\5319275A.WhatsAppDesktop_2.24_x64__cv1g1gvanyjgm\\WhatsApp.Root.exe",
                pid_package_resolver=lambda _p: "5319275A.WhatsAppDesktop_cv1g1gvanyjgm",
                core_window_hwnd_resolver=lambda _h: 0,
                core_window_pid_resolver=lambda _h: 18012,
                uia_close_fn=_uia_hides,
                syscommand_sender=lambda h: sc_wa.append(h) or True,
                post_message_sender=_wm_closes,
                window_closed_checker=lambda _h: not visible_state["alive"],
            )
        self.assertTrue(res_wa["ok"], res_wa)
        self.assertEqual(sc_wa, [724082])
        self.assertEqual(wm_wa, [724082])
        self.assertIn("WM_SYSCOMMAND:SC_CLOSE", res_wa["signals_sent"])
        self.assertIn("WM_CLOSE:frame", res_wa["signals_sent"])

        # 2) OneNote splash disappears before state verification and no replacement exists -> window_disappeared_before_verification
        state_empty = _make_fake_agent_desktop_state()
        state_empty["windows"] = []
        ad_empty = AgentDesktopDriver(prefer_mcp=False, runner=_fake_ad_runner_factory(state_empty))
        ctrl_on = UniversalUIController(
            interactive_checker=lambda: {"ok": True, "status": "interactive_desktop_ready"},
            agent_desktop_driver=ad_empty,
        )
        with tempfile.TemporaryDirectory() as tmp:
            fake_on = Path(tmp) / "ONENOTE.EXE"
            fake_on.write_text("exe", encoding="utf-8")
            on_entry = {"ok": True, "name": "OneNote", "key": "onenote", "kind": "executable", "target": str(fake_on)}
            on_calls = {"n": 0}

            def _on_gone_finder(*a, **kw):
                on_calls["n"] += 1
                if on_calls["n"] == 2:
                    return [{"hwnd": 591764, "pid": 12672, "image": str(fake_on), "title": "", "visible": True, "iconic": False}]
                return []

            with mock.patch("os.name", "nt"), \
                 mock.patch.object(desktop_apps, "_is_window_closed", return_value=True):
                with mock.patch.object(desktop_apps, "discover_and_activate_application", return_value={"ok": True, "hwnd": 591764, "pid": 12672}):
                    lc_on = ctrl_on.execute_application_lifecycle(
                        task_id="task_onenote_gone_24",
                        application="onenote",
                        allow_launch=True,
                        verify_readonly_state=True,
                        timeout=0.3,
                        poll_interval=0.02,
                        app_resolver=lambda _q: on_entry,
                        window_finder=_on_gone_finder,
                        launcher_fn=lambda _a: {"ok": True, "pid": 12672},
                        closer_fn=lambda h, **kw: {"ok": True, "status": "already_closed", "cleanup_status": "already_closed", "window_still_exists": False, "hwnd": h},
                    )
        self.assertFalse(lc_on["ok"])
        self.assertEqual(lc_on["lifecycle_status"], "window_disappeared_before_verification")

    def test_phase24_word_modal_quit_diagnostics_and_whatsapp_preexisting_pid_preservation(self) -> None:
        from unittest import mock
        import desktop_apps
        # 1) WhatsApp tray-hidden preexisting process (PID 18012) must be preserved even if window was hidden pre-launch
        state_wa = _make_fake_agent_desktop_state()
        state_wa["windows"] = [
            {
                "id": "w_wa_724082",
                "hwnd": 724082,
                "pid": 18012,
                "title": "WhatsApp",
                "app_name": "WhatsApp.Root.exe",
                "class_name": "winuidesktopwin32windowclass",
                "is_visible": True,
                "is_enabled": True,
                "rect": {"left": 100, "top": 100, "right": 900, "bottom": 700},
            }
        ]
        ctrl_wa = UniversalUIController(
            interactive_checker=lambda: {"ok": True, "status": "interactive_desktop_ready"},
            agent_desktop_driver=AgentDesktopDriver(prefer_mcp=False, runner=_fake_ad_runner_factory(state_wa)),
        )
        wa_state = {"launched": False, "closed": False}
        wa_entry = {
            "ok": True,
            "name": "WhatsApp",
            "key": "whatsapp",
            "kind": "uwp",
            "target": "5319275A.WhatsAppDesktop_cv1g1gvanyjgm!App",
        }

        def _wa_win_finder(*a, **kw):
            if not wa_state["launched"]:
                return []
            return [
                {
                    "hwnd": 724082,
                    "pid": 18012,
                    "title": "WhatsApp",
                    "window_class": "winuidesktopwin32windowclass",
                    "visible": True,
                    "iconic": False,
                }
            ]

        def _wa_launcher(_app):
            wa_state["launched"] = True
            return {"ok": True, "pid": 18012, "window_found": True}

        def _wa_closer(*a, **kw):
            wa_state["closed"] = True
            return {"ok": True, "status": "closed", "window_still_exists": False}

        with mock.patch("os.name", "nt"), \
             mock.patch.object(desktop_apps, "discover_and_activate_application", return_value={"ok": True, "hwnd": 724082, "pid": 18012}):
            lc_wa = ctrl_wa.execute_application_lifecycle(
                task_id="t-wa-preexisting-pid",
                application="whatsapp",
                worker_id="w1",
                allow_launch=True,
                verify_readonly_state=False,
                app_resolver=lambda _q: wa_entry,
                launcher_fn=_wa_launcher,
                window_finder=_wa_win_finder,
                process_enumerator=lambda *a, **kw: [{"pid": 18012, "exe": "whatsapp.root.exe"}],
                closer_fn=_wa_closer,
                timeout=0.2,
                poll_interval=0.01,
            )
        self.assertTrue(lc_wa["ok"], lc_wa)
        self.assertFalse(lc_wa["launched_by_task"])
        c_wa = ctrl_wa.cleanup_task_window(
            task_id="t-wa-preexisting-pid",
            hwnd=724082,
            application="whatsapp",
            closer_fn=_wa_closer,
        )
        self.assertFalse(c_wa["ok"], c_wa)
        self.assertEqual(c_wa["cleanup_status"], "preexisting_window_preserved")
        self.assertTrue(c_wa["ownership_released"])
        self.assertTrue(c_wa["window_still_exists"])
        self.assertFalse(wa_state["closed"])

        # 2) Word close_timeout must surface com_quit_reason + external_blocker and still release lock
        with mock.patch("os.name", "nt"):
            word_close = desktop_apps.safe_close_window_by_hwnd(
                14618040,
                application="word",
                expected_pid=16688,
                timeout=0.05,
                poll_interval=0.01,
                app_resolver=lambda _q: {"ok": True, "name": "Word", "key": "word", "kind": "executable", "target": "winword.exe"},
                pid_resolver=lambda h: 16688,
                image_resolver=lambda p: "winword.exe",
                window_validator=lambda h: True,
                window_closed_checker=lambda _h: False,
                uia_close_fn=lambda h: {"ok": False, "reason": "uia_timeout"},
                syscommand_sender=lambda h: True,
                post_message_sender=lambda h: True,
                com_quit_fn=lambda h, pid: {"ok": False, "reason": "com_call_rejected:modal"},
            )
        self.assertFalse(word_close["ok"])
        self.assertEqual(word_close["cleanup_status"], "close_timeout")
        self.assertEqual(word_close["com_quit_reason"], "com_call_rejected:modal")
        self.assertEqual(word_close["external_blocker"], "office_product_activation_modal")

        claim = ctrl_wa._resources.claim_window(14618040, "t-word-modal", "w1")
        self.assertTrue(claim["ok"])
        ctrl_wa._resources.mark_window_launched(14618040, pid=16688, task_id="t-word-modal", application="word", worker_id="w1")
        c_word = ctrl_wa.cleanup_task_window(
            task_id="t-word-modal",
            hwnd=14618040,
            application="word",
            closer_fn=lambda *a, **kw: word_close,
        )
        self.assertFalse(c_word["ok"])
        self.assertTrue(c_word["ownership_released"])
        self.assertTrue(c_word["window_still_exists"])
        self.assertEqual(c_word["com_quit_reason"], "com_call_rejected:modal")
        self.assertEqual(c_word["external_blocker"], "office_product_activation_modal")

    def test_phase25_ide_editor_pdf_viewer_and_terminal_lifecycle(self) -> None:
        import tempfile
        from pathlib import Path
        from unittest import mock
        import desktop_apps
        import universal_app_engine

        # 1) SAFE_LIFECYCLE_ALLOWLIST includes Phase 2.5 targets
        for target in ("vs code", "intellij", "edge pdf", "acrobat", "terminal"):
            self.assertIn(target, universal_app_engine.SAFE_LIFECYCLE_ALLOWLIST)

        with tempfile.TemporaryDirectory() as tmp:
            fake_ij = Path(tmp) / "idea64.exe"
            fake_edge = Path(tmp) / "msedge.exe"
            fake_term = Path(tmp) / "WindowsTerminal.exe"
            for p in (fake_ij, fake_edge, fake_term):
                p.write_text("exe", encoding="utf-8")

            # 2) IntelliJ IDEA: preserves pre-existing IDE window and verifies Connector + UIA
            ij_state = _make_fake_agent_desktop_state()
            ij_state["windows"] = [
                {
                    "id": "w_ij_5101",
                    "hwnd": 5101,
                    "pid": 22100,
                    "title": "AIForge Studio - IntelliJ IDEA",
                    "app_name": "idea64.exe",
                    "class_name": "SunAwtFrame",
                    "is_visible": True,
                    "is_enabled": True,
                    "rect": {"left": 0, "top": 0, "right": 1440, "bottom": 900},
                }
            ]
            ctrl_ij = UniversalUIController(
                interactive_checker=lambda: {"ok": True, "status": "interactive_desktop_ready"},
                agent_desktop_driver=AgentDesktopDriver(prefer_mcp=False, runner=_fake_ad_runner_factory(ij_state)),
            )
            ij_entry = {"ok": True, "name": "IntelliJ IDEA", "key": "intellij", "kind": "executable", "target": str(fake_ij)}
            ij_closed = {"called": False}

            def _ij_closer(*a, **kw):
                ij_closed["called"] = True
                return {"ok": True, "status": "closed", "window_still_exists": False}

            with mock.patch("os.name", "nt"), \
                 mock.patch.object(desktop_apps, "discover_and_activate_application", return_value={"ok": True, "hwnd": 5101, "pid": 22100}):
                lc_ij = ctrl_ij.execute_application_lifecycle(
                    task_id="t-phase25-ij",
                    application="intellij",
                    worker_id="w1",
                    allow_launch=True,
                    verify_readonly_state=True,
                    app_resolver=lambda _q: ij_entry,
                    window_finder=lambda *a, **kw: [{"hwnd": 5101, "pid": 22100, "title": "AIForge Studio - IntelliJ IDEA", "visible": True, "iconic": False}],
                    process_enumerator=lambda *a, **kw: [{"pid": 22100, "exe": "idea64.exe"}],
                    intellij_context_fn=lambda: {"ok": True, "activeFile": "universal_app_engine.py", "project": "AIForge Studio"},
                    timeout=0.2,
                    poll_interval=0.01,
                )
            self.assertTrue(lc_ij["ok"], lc_ij)
            self.assertFalse(lc_ij["launched_by_task"])
            self.assertEqual(lc_ij["state_result"]["status"], "intellij_connector_and_uia_verified")
            self.assertTrue(lc_ij["state_result"]["connector_ok"])
            self.assertTrue(lc_ij["state_result"]["uia_ok"])
            c_ij = ctrl_ij.cleanup_task_window(task_id="t-phase25-ij", hwnd=5101, application="intellij", closer_fn=_ij_closer)
            self.assertFalse(c_ij["ok"])
            self.assertEqual(c_ij["cleanup_status"], "preexisting_window_preserved")
            self.assertFalse(ij_closed["called"])

            # 3) Edge PDF: launches with temp PDF fixture, verifies pdf_viewer_verified + pdf_title_matched, and cleans up
            pdf_state = _make_fake_agent_desktop_state()
            pdf_state["windows"] = [
                {
                    "id": "w_pdf_6102",
                    "hwnd": 6102,
                    "pid": 33200,
                    "title": "aiforge_phase25_sample.pdf - Microsoft Edge",
                    "app_name": "msedge.exe",
                    "class_name": "Chrome_WidgetWin_1",
                    "is_visible": True,
                    "is_enabled": True,
                    "rect": {"left": 50, "top": 50, "right": 1000, "bottom": 760},
                }
            ]
            ctrl_pdf = UniversalUIController(
                interactive_checker=lambda: {"ok": True, "status": "interactive_desktop_ready"},
                agent_desktop_driver=AgentDesktopDriver(prefer_mcp=False, runner=_fake_ad_runner_factory(pdf_state)),
            )
            pdf_entry = {"ok": True, "name": "Microsoft Edge", "key": "edge", "kind": "executable", "target": str(fake_edge)}
            pdf_launched = {"open": False}

            def _pdf_finder(*a, **kw):
                if not pdf_launched["open"]:
                    return []
                return [{"hwnd": 6102, "pid": 33200, "title": "aiforge_phase25_sample.pdf - Microsoft Edge", "visible": True, "iconic": False}]

            def _pdf_launcher(_app):
                pdf_launched["open"] = True
                return {"ok": True, "pid": 33200}

            with mock.patch("os.name", "nt"), \
                 mock.patch.object(desktop_apps, "discover_and_activate_application", return_value={"ok": True, "hwnd": 6102, "pid": 33200}):
                lc_pdf = ctrl_pdf.execute_application_lifecycle(
                    task_id="t-phase25-edge-pdf",
                    application="edge pdf",
                    worker_id="w1",
                    allow_launch=True,
                    verify_readonly_state=True,
                    launch_target_path=str(Path(tmp) / "aiforge_phase25_sample.pdf"),
                    app_resolver=lambda _q: pdf_entry,
                    launcher_fn=_pdf_launcher,
                    window_finder=_pdf_finder,
                    process_enumerator=lambda *a, **kw: [{"pid": 33200, "exe": "msedge.exe"}] if pdf_launched["open"] else [],
                    timeout=0.2,
                    poll_interval=0.01,
                )
            self.assertTrue(lc_pdf["ok"], lc_pdf)
            self.assertTrue(lc_pdf["launched_by_task"])
            self.assertEqual(lc_pdf["state_result"]["status"], "pdf_viewer_verified")
            self.assertTrue(lc_pdf["state_result"]["pdf_title_matched"])
            c_pdf = ctrl_pdf.cleanup_task_window(
                task_id="t-phase25-edge-pdf",
                hwnd=6102,
                application="edge pdf",
                closer_fn=lambda *a, **kw: {"ok": True, "status": "closed", "cleanup_status": "closed", "window_still_exists": False},
            )
            self.assertTrue(c_pdf["ok"], c_pdf)
            self.assertEqual(c_pdf["cleanup_status"], "closed")

            # 4) Windows Terminal: verified UIA lifecycle + safe cleanup
            term_state = _make_fake_agent_desktop_state()
            term_state["windows"] = [
                {
                    "id": "w_term_7103",
                    "hwnd": 7103,
                    "pid": 44300,
                    "title": "Windows PowerShell",
                    "app_name": "WindowsTerminal.exe",
                    "class_name": "CASCADIA_HOSTING_WINDOW_CLASS",
                    "is_visible": True,
                    "is_enabled": True,
                    "rect": {"left": 80, "top": 80, "right": 960, "bottom": 680},
                }
            ]
            ctrl_term = UniversalUIController(
                interactive_checker=lambda: {"ok": True, "status": "interactive_desktop_ready"},
                agent_desktop_driver=AgentDesktopDriver(prefer_mcp=False, runner=_fake_ad_runner_factory(term_state)),
            )
            term_entry = {"ok": True, "name": "Windows Terminal", "key": "terminal", "kind": "executable", "target": str(fake_term)}
            term_launched = {"open": False}

            def _term_finder(*a, **kw):
                if not term_launched["open"]:
                    return []
                return [{"hwnd": 7103, "pid": 44300, "title": "Windows PowerShell", "visible": True, "iconic": False}]

            def _term_launcher(_app):
                term_launched["open"] = True
                return {"ok": True, "pid": 44300}

            with mock.patch("os.name", "nt"), \
                 mock.patch.object(desktop_apps, "discover_and_activate_application", return_value={"ok": True, "hwnd": 7103, "pid": 44300}):
                lc_term = ctrl_term.execute_application_lifecycle(
                    task_id="t-phase25-term",
                    application="terminal",
                    worker_id="w1",
                    allow_launch=True,
                    verify_readonly_state=True,
                    app_resolver=lambda _q: term_entry,
                    launcher_fn=_term_launcher,
                    window_finder=_term_finder,
                    process_enumerator=lambda *a, **kw: [{"pid": 44300, "exe": "windowsterminal.exe"}] if term_launched["open"] else [],
                    timeout=0.2,
                    poll_interval=0.01,
                )
            self.assertTrue(lc_term["ok"], lc_term)
            self.assertTrue(lc_term["launched_by_task"])
            c_term = ctrl_term.cleanup_task_window(
                task_id="t-phase25-term",
                hwnd=7103,
                application="terminal",
                closer_fn=lambda *a, **kw: {"ok": True, "status": "closed", "cleanup_status": "closed", "window_still_exists": False},
            )
            self.assertTrue(c_term["ok"], c_term)
            self.assertEqual(c_term["cleanup_status"], "closed")

    def test_phase25_edge_pdf_false_verification_rejected_and_intellij_resolution(self) -> None:
        import tempfile
        from pathlib import Path
        from unittest import mock
        import desktop_apps

        # 1) Edge PDF opening "New tab" with pdf_title_matched=False must NEVER report pdf_viewer_verified
        with tempfile.TemporaryDirectory() as tmp:
            fake_edge = Path(tmp) / "msedge.exe"
            fake_edge.write_text("exe", encoding="utf-8")
            sample_pdf = Path(tmp) / "aiforge_phase25_sample.pdf"
            sample_pdf.write_bytes(b"%PDF-1.4\n%%EOF\n")

            newtab_state = _make_fake_agent_desktop_state()
            newtab_state["windows"] = [
                {
                    "id": "w_edge_newtab",
                    "hwnd": 8101,
                    "pid": 55100,
                    "title": "New tab - Personal - Microsoft Edge",
                    "app_name": "msedge.exe",
                    "class_name": "Chrome_WidgetWin_1",
                    "is_visible": True,
                    "is_enabled": True,
                    "rect": {"left": 50, "top": 50, "right": 1000, "bottom": 760},
                }
            ]
            ctrl_nt = UniversalUIController(
                interactive_checker=lambda: {"ok": True, "status": "interactive_desktop_ready"},
                agent_desktop_driver=AgentDesktopDriver(prefer_mcp=False, runner=_fake_ad_runner_factory(newtab_state)),
            )
            edge_entry = {"ok": True, "name": "Microsoft Edge", "key": "edge", "kind": "executable", "target": str(fake_edge)}
            nt_launched = {"open": False}
            nt_closed = {"called": False}

            def _nt_finder(*a, **kw):
                if not nt_launched["open"]:
                    return []
                return [{"hwnd": 8101, "pid": 55100, "title": "New tab - Personal - Microsoft Edge", "visible": True, "iconic": False}]

            def _nt_launcher(_app):
                nt_launched["open"] = True
                return {"ok": True, "pid": 55100}

            def _nt_closer(*a, **kw):
                nt_closed["called"] = True
                return {"ok": True, "status": "closed", "cleanup_status": "closed", "window_still_exists": False}

            with mock.patch("os.name", "nt"), \
                 mock.patch.object(desktop_apps, "discover_and_activate_application", return_value={"ok": True, "hwnd": 8101, "pid": 55100}):
                lc_nt = ctrl_nt.execute_application_lifecycle(
                    task_id="t-phase25-edge-newtab",
                    application="edge pdf",
                    worker_id="w1",
                    allow_launch=True,
                    verify_readonly_state=True,
                    launch_target_path=str(sample_pdf),
                    app_resolver=lambda _q: edge_entry,
                    launcher_fn=_nt_launcher,
                    window_finder=_nt_finder,
                    process_enumerator=lambda *a, **kw: [{"pid": 55100, "exe": "msedge.exe"}] if nt_launched["open"] else [],
                    closer_fn=_nt_closer,
                    timeout=0.2,
                    poll_interval=0.01,
                )
            self.assertFalse(lc_nt["ok"], lc_nt)
            self.assertEqual(lc_nt["lifecycle_status"], "pdf_document_not_verified")
            self.assertFalse(lc_nt["state_result"]["pdf_title_matched"])
            self.assertFalse(lc_nt["state_result"]["pdf_uia_matched"])
            self.assertTrue(nt_closed["called"])

            # 2) Pre-existing "New tab" Edge window must NOT be reused for edge pdf; must launch new PDF window
            reused_or_new_state = _make_fake_agent_desktop_state()
            reused_or_new_state["windows"] = [
                {
                    "id": "w_edge_pdf_new",
                    "hwnd": 8102,
                    "pid": 55100,
                    "title": "aiforge_phase25_sample.pdf - Microsoft Edge",
                    "app_name": "msedge.exe",
                    "class_name": "Chrome_WidgetWin_1",
                    "is_visible": True,
                    "is_enabled": True,
                    "rect": {"left": 80, "top": 80, "right": 1000, "bottom": 760},
                }
            ]
            ctrl_new = UniversalUIController(
                interactive_checker=lambda: {"ok": True, "status": "interactive_desktop_ready"},
                agent_desktop_driver=AgentDesktopDriver(prefer_mcp=False, runner=_fake_ad_runner_factory(reused_or_new_state)),
            )
            pdf_win_state = {"launched": False}

            def _mixed_finder(*a, **kw):
                wins = [{"hwnd": 8101, "pid": 55100, "title": "New tab - Personal - Microsoft Edge", "visible": True, "iconic": False}]
                if pdf_win_state["launched"]:
                    wins.append({"hwnd": 8102, "pid": 55100, "title": "aiforge_phase25_sample.pdf - Microsoft Edge", "visible": True, "iconic": False})
                return wins

            def _pdf_new_launcher(_app):
                pdf_win_state["launched"] = True
                return {"ok": True, "pid": 55100}

            with mock.patch("os.name", "nt"), \
                 mock.patch.object(desktop_apps, "discover_and_activate_application", return_value={"ok": True, "hwnd": 8102, "pid": 55100}):
                lc_new = ctrl_new.execute_application_lifecycle(
                    task_id="t-phase25-edge-newpdf",
                    application="edge pdf",
                    worker_id="w1",
                    allow_launch=True,
                    verify_readonly_state=True,
                    launch_target_path=str(sample_pdf),
                    app_resolver=lambda _q: edge_entry,
                    launcher_fn=_pdf_new_launcher,
                    window_finder=_mixed_finder,
                    process_enumerator=lambda *a, **kw: [{"pid": 55100, "exe": "msedge.exe"}],
                    timeout=0.2,
                    poll_interval=0.01,
                )
            self.assertTrue(lc_new["ok"], lc_new)
            self.assertEqual(lc_new["hwnd"], 8102)
            self.assertEqual(lc_new["state_result"]["status"], "pdf_viewer_verified")

        # 3) IntelliJ versioned shortcut resolution (e.g. "IntelliJ IDEA 2025.3")
        with mock.patch("os.name", "nt"), \
             mock.patch.object(desktop_apps, "_refresh_cache"), \
             mock.patch.object(desktop_apps, "_start_menu_cache", [desktop_apps.AppCandidate("IntelliJ IDEA 2025.3", "shortcut", r"C:\ProgramData\Microsoft\Windows\Start Menu\Programs\JetBrains\IntelliJ IDEA 2025.3.lnk")]), \
             mock.patch.object(desktop_apps, "_start_apps_cache", []), \
             mock.patch.object(desktop_apps, "_registry_app_paths", return_value=[]):
            ij_resolved = desktop_apps.resolve_application("intellij")
        self.assertTrue(ij_resolved["ok"], ij_resolved)
        self.assertIn("2025.3", ij_resolved["target"])

    def test_phase25_intellij_uia_exact_identity_vscode_reuse_telemetry_and_terminal_not_installed(self) -> None:
        import tempfile
        from pathlib import Path
        from unittest import mock
        import desktop_apps
        import universal_app_engine

        with tempfile.TemporaryDirectory() as tmp:
            fake_ij = Path(tmp) / "idea64.exe"
            fake_code = Path(tmp) / "Code.exe"
            for p in (fake_ij, fake_code):
                p.write_text("exe", encoding="utf-8")

            # 1) IntelliJ same-PID multi-window: AD only has wrong HWND 2428084 while target is 4590144
            #    Must NOT match by PID; must return intellij_connector_verified (uia_ok=False)
            ij_multi_state = _make_fake_agent_desktop_state()
            ij_multi_state["windows"] = [
                {
                    "id": "w-2428084",
                    "hwnd": 2428084,
                    "pid": 12436,
                    "title": "",
                    "app_name": "idea64.exe",
                    "class_name": "SunAwtWindow",
                    "is_visible": True,
                    "is_enabled": True,
                    "rect": {"left": 0, "top": 0, "right": 100, "bottom": 100},
                },
                {
                    "id": "w-2428085",
                    "hwnd": 2428085,
                    "pid": 12436,
                    "title": "Helper",
                    "app_name": "idea64.exe",
                    "class_name": "SunAwtDialog",
                    "is_visible": True,
                    "is_enabled": True,
                    "rect": {"left": 10, "top": 10, "right": 200, "bottom": 200},
                },
            ]
            ctrl_ij = UniversalUIController(
                interactive_checker=lambda: {"ok": True, "status": "interactive_desktop_ready"},
                agent_desktop_driver=AgentDesktopDriver(prefer_mcp=False, runner=_fake_ad_runner_factory(ij_multi_state)),
            )
            ij_entry = {"ok": True, "name": "IntelliJ IDEA 2025.3", "key": "intellij", "kind": "executable", "target": str(fake_ij)}
            with mock.patch("os.name", "nt"), \
                 mock.patch.object(desktop_apps, "discover_and_activate_application", return_value={"ok": True, "hwnd": 4590144, "pid": 12436}):
                lc_ij = ctrl_ij.execute_application_lifecycle(
                    task_id="t-ij-exact-hwnd",
                    application="intellij",
                    worker_id="w1",
                    allow_launch=True,
                    verify_readonly_state=True,
                    app_resolver=lambda _q: ij_entry,
                    window_finder=lambda *a, **kw: [{"hwnd": 4590144, "pid": 12436, "title": "AIForge Studio - IntelliJ IDEA", "visible": True, "iconic": False}],
                    process_enumerator=lambda *a, **kw: [{"pid": 12436, "exe": "idea64.exe"}],
                    intellij_context_fn=lambda: {"ok": True, "projectName": "AIForge Studio", "fileName": "VoiceBridgeController.java"},
                    timeout=0.2,
                    poll_interval=0.01,
                )
            self.assertTrue(lc_ij["ok"], lc_ij)
            self.assertFalse(lc_ij["launched_by_task"])
            self.assertEqual(lc_ij["state_result"]["status"], "intellij_connector_verified")
            self.assertTrue(lc_ij["state_result"]["connector_ok"])
            self.assertFalse(lc_ij["state_result"]["uia_ok"])

            # 2) VS Code pre-existing instance: VERIFY_PID_HWND must report reused_existing_process=True
            vs_state = _make_fake_agent_desktop_state()
            vs_state["windows"] = [
                {
                    "id": "w_vscode_9101",
                    "hwnd": 9101,
                    "pid": 66100,
                    "title": "AIForge Studio - Visual Studio Code",
                    "app_name": "Code.exe",
                    "class_name": "Chrome_WidgetWin_1",
                    "is_visible": True,
                    "is_enabled": True,
                    "rect": {"left": 0, "top": 0, "right": 1440, "bottom": 900},
                }
            ]
            ctrl_vs = UniversalUIController(
                interactive_checker=lambda: {"ok": True, "status": "interactive_desktop_ready"},
                agent_desktop_driver=AgentDesktopDriver(prefer_mcp=False, runner=_fake_ad_runner_factory(vs_state)),
            )
            vs_entry = {"ok": True, "name": "Visual Studio Code", "key": "vs code", "kind": "executable", "target": str(fake_code)}
            with mock.patch("os.name", "nt"), \
                 mock.patch.object(desktop_apps, "discover_and_activate_application", return_value={"ok": True, "hwnd": 9101, "pid": 66100}):
                lc_vs = ctrl_vs.execute_application_lifecycle(
                    task_id="t-vscode-reuse",
                    application="vs code",
                    worker_id="w1",
                    allow_launch=True,
                    verify_readonly_state=True,
                    app_resolver=lambda _q: vs_entry,
                    window_finder=lambda *a, **kw: [{"hwnd": 9101, "pid": 66100, "title": "AIForge Studio - Visual Studio Code", "visible": True, "iconic": False}],
                    process_enumerator=lambda *a, **kw: [{"pid": 66100, "exe": "code.exe"}],
                    timeout=0.2,
                    poll_interval=0.01,
                )
            self.assertTrue(lc_vs["ok"], lc_vs)
            self.assertFalse(lc_vs["launched_by_task"])
            verify_step = next(t for t in lc_vs["transitions"] if t["stage"] == "VERIFY_PID_HWND")
            self.assertTrue(verify_step["reused_existing_process"])

        # 3) Windows Terminal not installed: --probe-lifecycle must classify as NOT_INSTALLED (deferred), not LIVE_FAIL
        import io
        import json
        from contextlib import redirect_stdout
        with mock.patch.object(desktop_apps, "check_interactive_desktop_access", return_value={"ok": True, "status": "interactive_desktop_ready"}), \
             mock.patch.object(desktop_apps, "resolve_application", return_value={"ok": False, "status": "not_found", "message": "not found"}):
            buf = io.StringIO()
            with redirect_stdout(buf):
                rc = universal_app_engine.main(["--probe-lifecycle", "--apps", "terminal", "--compact"])
        self.assertEqual(rc, 0)
        payload = json.loads(buf.getvalue().strip())
        term_res = payload["results"]["terminal"]
        self.assertEqual(term_res["classification"], "NOT_INSTALLED")
        self.assertEqual(term_res["lifecycle_status"], "not_installed")
        self.assertTrue(term_res.get("deferred"))

    def test_phase26_communication_and_remaining_matrix_targets(self) -> None:
        import io
        import json
        from contextlib import redirect_stdout
        from unittest import mock
        import desktop_apps
        import universal_app_engine

        # 1) SAFE_LIFECYCLE_ALLOWLIST includes Phase 2.6 targets
        for target in ("outlook", "teams", "firefox"):
            self.assertIn(target, universal_app_engine.SAFE_LIFECYCLE_ALLOWLIST)

        # 2) Outlook dual-install disambiguation (New Outlook UWP vs Classic OUTLOOK.EXE)
        uwp_ol = desktop_apps.AppCandidate("Outlook", "uwp", "Microsoft.OutlookForWindows_8wekyb3d8bbwe!Microsoft.OutlookforWindows")
        exe_ol = desktop_apps.AppCandidate("OUTLOOK", "executable", r"C:\Program Files\Microsoft Office\Root\Office16\OUTLOOK.EXE")
        with mock.patch("os.name", "nt"), \
             mock.patch.object(desktop_apps, "_find_matches", return_value=[uwp_ol, exe_ol]), \
             mock.patch.object(desktop_apps, "_enumerate_processes_by_image", return_value=[]):
            res_uwp = desktop_apps.resolve_application("outlook")
        self.assertTrue(res_uwp["ok"], res_uwp)
        self.assertEqual(res_uwp["kind"], "uwp")
        self.assertIn("OutlookForWindows", res_uwp["target"])

        with mock.patch("os.name", "nt"), \
             mock.patch.object(desktop_apps, "_find_matches", return_value=[uwp_ol, exe_ol]), \
             mock.patch.object(desktop_apps, "_enumerate_processes_by_image", return_value=[{"pid": 31000, "image": "OUTLOOK.EXE"}]):
            res_classic = desktop_apps.resolve_application("outlook")
        self.assertTrue(res_classic["ok"], res_classic)
        self.assertEqual(res_classic["kind"], "executable")

        # 3) Outlook New-UWP (olk.exe) lifecycle preserves pre-existing user window and verifies UIA read-only state
        ol_state = _make_fake_agent_desktop_state()
        ol_state["windows"] = [
            {
                "id": "w_olk_9501",
                "hwnd": 9501,
                "pid": 77100,
                "title": "Mail - Outlook",
                "app_name": "olk.exe",
                "class_name": "Olk Host",
                "is_visible": True,
                "is_enabled": True,
                "rect": {"left": 0, "top": 0, "right": 1440, "bottom": 900},
            }
        ]
        ctrl_ol = UniversalUIController(
            interactive_checker=lambda: {"ok": True, "status": "interactive_desktop_ready"},
            agent_desktop_driver=AgentDesktopDriver(prefer_mcp=False, runner=_fake_ad_runner_factory(ol_state)),
        )
        ol_entry = {"ok": True, "name": "Outlook", "key": "outlook", "kind": "uwp", "target": uwp_ol.target}
        with mock.patch("os.name", "nt"), \
             mock.patch.object(desktop_apps, "discover_and_activate_application", return_value={"ok": True, "hwnd": 9501, "pid": 77100}):
            lc_ol = ctrl_ol.execute_application_lifecycle(
                task_id="t-phase26-outlook",
                application="outlook",
                worker_id="w1",
                allow_launch=True,
                verify_readonly_state=True,
                app_resolver=lambda _q: ol_entry,
                window_finder=lambda *a, **kw: [{"hwnd": 9501, "pid": 77100, "title": "Mail - Outlook", "visible": True, "iconic": False}],
                process_enumerator=lambda *a, **kw: [{"pid": 77100, "exe": "olk.exe"}],
                timeout=0.2,
                poll_interval=0.01,
            )
        self.assertTrue(lc_ol["ok"], lc_ol)
        self.assertFalse(lc_ol["launched_by_task"])
        c_ol = ctrl_ol.cleanup_task_window(
            task_id="t-phase26-outlook",
            hwnd=9501,
            application="outlook",
            closer_fn=lambda *a, **kw: {"ok": True, "status": "closed"},
        )
        self.assertFalse(c_ol["ok"])
        self.assertEqual(c_ol["cleanup_status"], "preexisting_window_preserved")

        # 4) Absent optional targets (teams, firefox, acrobat) classify as NOT_INSTALLED (deferred)
        with mock.patch.object(desktop_apps, "check_interactive_desktop_access", return_value={"ok": True, "status": "interactive_desktop_ready"}), \
             mock.patch.object(desktop_apps, "resolve_application", return_value={"ok": False, "status": "not_found", "message": "not found"}):
            buf = io.StringIO()
            with redirect_stdout(buf):
                rc = universal_app_engine.main(["--probe-lifecycle", "--apps", "teams", "firefox", "acrobat", "--compact"])
        self.assertEqual(rc, 0)
        payload = json.loads(buf.getvalue().strip())
        for absent_app in ("teams", "firefox", "acrobat"):
            self.assertEqual(payload["results"][absent_app]["classification"], "NOT_INSTALLED")
            self.assertEqual(payload["results"][absent_app]["lifecycle_status"], "not_installed")
            self.assertTrue(payload["results"][absent_app].get("deferred"))

    def test_phase26_outlook_uwp_deadline_accounting_and_delayed_window(self) -> None:
        from unittest import mock
        import desktop_apps

        # 1) Slow UWP process discovery (> initial 8s deadline) + delayed window appearance within post-proc grace
        ol_state = _make_fake_agent_desktop_state()
        ol_state["windows"] = [
            {
                "id": "w_olk_9502",
                "hwnd": 9502,
                "pid": 41628,
                "title": "Inbox - Outlook",
                "app_name": "olk.exe",
                "class_name": "Olk Host",
                "is_visible": True,
                "is_enabled": True,
                "rect": {"left": 0, "top": 0, "right": 1440, "bottom": 900},
            }
        ]
        ctrl_ol = UniversalUIController(
            interactive_checker=lambda: {"ok": True, "status": "interactive_desktop_ready"},
            agent_desktop_driver=AgentDesktopDriver(prefer_mcp=False, runner=_fake_ad_runner_factory(ol_state)),
        )
        ol_entry = {
            "ok": True,
            "name": "Outlook",
            "key": "outlook",
            "kind": "uwp",
            "target": "Microsoft.OutlookForWindows_8wekyb3d8bbwe!Microsoft.OutlookforWindows",
        }
        clock = {"t": 100.0}
        win_polls = {"n": 0}
        ol_launched = {"started": False}

        def _fake_monotonic():
            return clock["t"]

        def _ol_launcher(_a):
            ol_launched["started"] = True
            return {"ok": True}

        def _slow_proc_enum(*a, **kw):
            if not ol_launched["started"]:
                return []
            # Simulate 8.5s consumed by UWP process enumeration
            clock["t"] += 8.5
            return [{"pid": 41628, "exe": "olk.exe"}, {"pid": 1324, "exe": "olk.exe"}]

        def _delayed_win_finder(*a, **kw):
            if not ol_launched["started"]:
                return []
            win_polls["n"] += 1
            if win_polls["n"] <= 2:
                clock["t"] += 0.5
                return []
            return [{"hwnd": 9502, "pid": 41628, "title": "Inbox - Outlook", "visible": True, "iconic": False}]

        with mock.patch("os.name", "nt"), \
             mock.patch("autonomous_engineering_delegation.time.monotonic", side_effect=_fake_monotonic), \
             mock.patch("autonomous_engineering_delegation.time.sleep", side_effect=lambda _s: None), \
             mock.patch.object(desktop_apps, "discover_and_activate_application", return_value={"ok": True, "hwnd": 9502, "pid": 41628}):
            lc_delayed = ctrl_ol.execute_application_lifecycle(
                task_id="t-phase26-ol-delayed",
                application="outlook",
                worker_id="w1",
                allow_launch=True,
                verify_readonly_state=True,
                app_resolver=lambda _q: ol_entry,
                launcher_fn=_ol_launcher,
                process_enumerator=_slow_proc_enum,
                window_finder=_delayed_win_finder,
                timeout=5.0,
                poll_interval=0.2,
            )
        self.assertTrue(lc_delayed["ok"], lc_delayed)
        self.assertTrue(lc_delayed["launched_by_task"])
        self.assertEqual(lc_delayed["hwnd"], 9502)

        # 2) Genuine timeout when window never appears even after post-proc grace
        clock_to = {"t": 200.0}
        with mock.patch("os.name", "nt"), \
             mock.patch("autonomous_engineering_delegation.time.monotonic", side_effect=lambda: clock_to["t"]), \
             mock.patch("autonomous_engineering_delegation.time.sleep", side_effect=lambda s: clock_to.__setitem__("t", clock_to["t"] + 1.0)):
            lc_timeout = ctrl_ol.execute_application_lifecycle(
                task_id="t-phase26-ol-timeout",
                application="outlook",
                worker_id="w1",
                allow_launch=True,
                verify_readonly_state=True,
                app_resolver=lambda _q: ol_entry,
                launcher_fn=lambda _a: {"ok": True},
                process_enumerator=lambda *a, **kw: [{"pid": 41628, "exe": "olk.exe"}],
                window_finder=lambda *a, **kw: [],
                timeout=5.0,
                poll_interval=0.2,
            )
        self.assertFalse(lc_timeout["ok"], lc_timeout)
        self.assertEqual(lc_timeout["lifecycle_status"], "launch_timeout")
        self.assertIn("8.0s", lc_timeout["message"])

        # 3) First-run / sign-in modal state handled honestly as waiting_user_signin
        signin_state = _make_fake_agent_desktop_state()
        signin_state["windows"] = [
            {
                "id": "w_olk_signin",
                "hwnd": 9503,
                "pid": 41628,
                "title": "Sign in - Outlook",
                "app_name": "olk.exe",
                "class_name": "Olk Host",
                "is_visible": True,
                "is_enabled": True,
                "rect": {"left": 0, "top": 0, "right": 1000, "bottom": 700},
            }
        ]
        ctrl_signin = UniversalUIController(
            interactive_checker=lambda: {"ok": True, "status": "interactive_desktop_ready"},
            agent_desktop_driver=AgentDesktopDriver(prefer_mcp=False, runner=_fake_ad_runner_factory(signin_state)),
        )
        with mock.patch("os.name", "nt"), \
             mock.patch.object(desktop_apps, "discover_and_activate_application", return_value={"ok": True, "hwnd": 9503, "pid": 41628}):
            lc_signin = ctrl_signin.execute_application_lifecycle(
                task_id="t-phase26-ol-signin",
                application="outlook",
                worker_id="w1",
                allow_launch=True,
                verify_readonly_state=True,
                app_resolver=lambda _q: ol_entry,
                launcher_fn=lambda _a: {"ok": True},
                process_enumerator=lambda *a, **kw: [{"pid": 41628, "exe": "olk.exe"}],
                window_finder=lambda *a, **kw: [{"hwnd": 9503, "pid": 41628, "title": "Sign in - Outlook", "visible": True, "iconic": False}],
                closer_fn=lambda *a, **kw: {"ok": True, "status": "closed", "cleanup_status": "closed", "window_still_exists": False},
                timeout=0.2,
                poll_interval=0.01,
            )
        self.assertFalse(lc_signin["ok"], lc_signin)
        self.assertEqual(lc_signin["lifecycle_status"], "waiting_user_signin")
        self.assertEqual(lc_signin["state_result"]["external_blocker"], "outlook_signin_required")


if __name__ == "__main__":
    unittest.main()
