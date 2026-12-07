"""Tests for Vercel Agent Desktop v1.3.1 driver, PersonalJarvis selective adapters, and Browser Use probe."""

from __future__ import annotations

import json
import os
import subprocess
import sys
import time
import unittest
from pathlib import Path
from unittest.mock import MagicMock

VOICE_BRIDGE_DIR = Path(__file__).resolve().parent
if str(VOICE_BRIDGE_DIR) not in sys.path:
    sys.path.insert(0, str(VOICE_BRIDGE_DIR))

import agent_desktop_driver as add  # noqa: E402
import autonomous_engineering_delegation as aed  # noqa: E402
import desktop_apps  # noqa: E402
import reliability_engine as rel  # noqa: E402


class AgentDesktopAndOpenSourceIntegrationTests(unittest.TestCase):
    def test_01_live_agent_desktop_binary_status_and_persistent_mcp_handshake(self) -> None:
        import tempfile
        from unittest.mock import patch

        bin_path = add.default_agent_desktop_binary()
        if bin_path is None:
            self.skipTest("agent-desktop binary not installed in environment")

        # Isolate state root in a private temp directory so shared host ACLs on ~/.agent-desktop do not trigger PERM_DENIED
        with tempfile.TemporaryDirectory() as tmpdir, patch.dict(os.environ, {"USERPROFILE": tmpdir}):
            drv = add.AgentDesktopDriver(binary_path=bin_path, prefer_mcp=True)
            try:
                # Verify CLI status JSON envelope v2.6
                proc = subprocess.run([str(bin_path), "status"], capture_output=True, text=True, timeout=5.0)
                self.assertEqual(proc.returncode, 0)
                status_json = json.loads(proc.stdout.strip())
                self.assertTrue(status_json["ok"])
                self.assertEqual(status_json["version"], "2.6")
                self.assertEqual(status_json["data"]["version"], "1.3.1")
                self.assertEqual(status_json["data"]["permissions"]["accessibility"]["state"], "granted")

                # Verify live persistent MCP stdio JSON-RPC call (`desktop_status` inside MCP server)
                t0 = time.perf_counter()
                mcp_res = drv._invoke("status", {})
                mcp_ms = (time.perf_counter() - t0) * 1000.0
                self.assertTrue(mcp_res.get("ok"))
                self.assertEqual(mcp_res.get("command"), "status")
                t1 = time.perf_counter()
                mcp_res_warm = drv._invoke("status", {})
                warm_ms = (time.perf_counter() - t1) * 1000.0
                self.assertTrue(mcp_res_warm.get("ok"))
                self.assertLess(warm_ms, mcp_ms + 50.0)
            finally:
                drv.close()

    def test_02_snapshot_scoped_refs_stale_rejection_and_ambiguity_detection(self) -> None:
        snap_counter = 0

        def fake_runner(cmd: str, params: dict) -> dict:
            nonlocal snap_counter
            if cmd == "list-windows":
                return {"ok": True, "data": {"windows": [{"window_id": "w1", "title": "Notepad"}]}}
            if cmd == "snapshot":
                snap_counter += 1
                sid = f"snap_{snap_counter}"
                return {
                    "ok": True,
                    "data": {
                        "app": "Notepad",
                        "window_id": "w1",
                        "snapshot_id": sid,
                        "ref_count": 2,
                        "tree": {
                            "role": "window",
                            "name": "Notepad",
                            "children": [
                                {"role": "textfield", "name": "Text Editor", "ref_id": f"@{sid}:e1", "available_actions": ["Type"]},
                                {"role": "button", "name": "Save", "ref_id": f"@{sid}:e2", "available_actions": ["Click"]},
                            ],
                        },
                    },
                }
            if cmd == "find":
                if params.get("name") == "Delete":
                    return {
                        "ok": False,
                        "error": {"code": "AMBIGUOUS_TARGET", "message": "2 Delete buttons matched", "details": [{"ref_id": "@snap_1:e9"}, {"ref_id": "@snap_1:e10"}]},
                    }
                return {
                    "ok": True,
                    "data": {
                        "snapshot_id": "snap_find_1",
                        "matches": [{"role": "button", "name": "Save", "ref_id": "@snap_find_1:e2"}],
                    },
                }
            if cmd == "click":
                return {"ok": True, "data": {"clicked": params.get("ref")}}
            if cmd == "type":
                return {"ok": True, "data": {"typed": len(params.get("_stdin") or "")}}
            if cmd == "get":
                return {"ok": True, "data": {"value": "Hello AIForge UIA"}}
            return {"ok": False, "error": {"code": "INTERNAL", "message": "unknown"}}

        drv = add.AgentDesktopDriver(prefer_mcp=False, runner=fake_runner)

        # Bare ref must be rejected immediately without invoking native UI
        bare = drv.click_ref("@e1")
        self.assertFalse(bare["ok"])
        self.assertEqual(bare["error_code"], "INVALID_ARGS")

        # Initial snapshot creates @snap_1:e1 and @snap_1:e2
        snap1 = drv.snapshot(app="Notepad")
        self.assertTrue(snap1["ok"])
        self.assertEqual(snap1["snapshot_id"], "snap_1")

        # Ambiguity propagates AMBIGUOUS_TARGET cleanly
        ambig = drv.find_elements(app="Notepad", role="button", name="Delete")
        self.assertFalse(ambig["ok"])
        self.assertEqual(ambig["status"], "ambiguous_target")

        # Click @snap_1:e2 triggers fresh post-action snapshot snap_2 AND invalidates snap_1!
        click_res = drv.click_ref("@snap_1:e2", app="Notepad", verify_fresh_snapshot=True)
        self.assertTrue(click_res["ok"])
        self.assertEqual(click_res["fresh_snapshot"]["snapshot_id"], "snap_2")

        # Reusing @snap_1:e1 MUST fail with STALE_REF!
        stale_retry = drv.type_ref("@snap_1:e1", "Should fail")
        self.assertFalse(stale_retry["ok"])
        self.assertEqual(stale_retry["error_code"], "STALE_REF")

        # Fresh @snap_2:e1 succeeds and verifies readback + fresh post-type snapshot snap_3!
        type_res = drv.type_ref("@snap_2:e1", "Hello AIForge UIA", app="Notepad", verify_readback=True)
        self.assertTrue(type_res["ok"])
        self.assertEqual(type_res["verified_value"], "Hello AIForge UIA")
        self.assertEqual(type_res["fresh_snapshot"]["snapshot_id"], "snap_3")

        metrics = drv.get_metrics()
        self.assertEqual(metrics["click_verify_ms"]["count"], 1)
        self.assertEqual(metrics["text_verify_ms"]["count"], 1)

    def test_03_personal_jarvis_pruning_redacts_passwords_and_prunes_bounds(self) -> None:
        tree = {
            "role": "window",
            "name": "LoginWindow",
            "bounds": {"x": 0, "y": 0, "width": 800, "height": 600},
            "children": [
                {"role": "textfield", "name": "Password", "is_password": True, "value": "TOP_SECRET", "ref_id": "@s1:e1", "bounds": {"x": 10, "y": 10, "width": 100, "height": 30}},
                {"role": "textfield", "name": "Offscreen", "ref_id": "@s1:e2", "bounds": {"x": 2000, "y": 2000, "width": 100, "height": 30}},
                {"role": "button", "name": "Continue", "ref_id": "@s1:e3", "bounds": {"x": 50, "y": 50, "width": 100, "height": 30}},
            ],
        }
        pruned = add.prune_accessibility_tree(tree, viewport_bounds=(0, 0, 1920, 1080))
        serialized = json.dumps(pruned)
        self.assertNotIn("TOP_SECRET", serialized)
        self.assertNotIn("Offscreen", serialized)
        self.assertIn("Continue", serialized)

    def test_04_personal_jarvis_process_identity_liveness_and_dead_owner_recovery(self) -> None:
        pid, start_ms = rel.current_process_identity()
        self.assertEqual(pid, os.getpid())
        self.assertTrue(rel.owner_is_alive(pid, start_ms))
        self.assertFalse(rel.owner_is_alive(99999999, 12345))

        # Spawn short-lived process, stamp its real identity, terminate it, verify owner_is_alive == False!
        child = subprocess.Popen([sys.executable, "-c", "import time; time.sleep(0.05)"])
        child_start = rel._process_start_ms(child.pid)
        job_h = add.assign_process_kill_on_close(child.pid)
        child.wait(timeout=5.0)
        if os.name == "nt" and job_h:
            import ctypes
            ctypes.windll.kernel32.CloseHandle(job_h)
        self.assertFalse(rel.owner_is_alive(child.pid, child_start))

        # Even if lease_expires_at is still in the future, CheckpointManager reclaims crashed dead owner!
        store = MagicMock()
        store.get_task.return_value = {
            "task_id": "t-dead-owner",
            "worker_id": "worker-dead",
            "lease_expires_at": time.time() + 120.0,
            "checkpoint_json": json.dumps({"owner_pid": child.pid, "owner_start_ms": child_start}),
        }
        store.claim_specific_task.return_value = {"ok": True, "status": "claimed", "task_id": "t-dead-owner", "worker_id": "worker-alive"}
        cm = rel.CheckpointManager(store)
        reclaim = cm.acquire_recovery_lease("t-dead-owner", "worker-alive")
        self.assertTrue(reclaim["ok"])
        self.assertEqual(reclaim["worker_id"], "worker-alive")

    def test_05_universal_controller_routes_desktop_ops_through_agent_desktop_driver(self) -> None:
        ad_calls: list[tuple[str, dict]] = []

        def fake_ad_runner(cmd: str, params: dict) -> dict:
            ad_calls.append((cmd, params))
            if cmd == "find":
                return {"ok": True, "data": {"snapshot_id": "s_ad_1", "matches": [{"role": "button", "name": "Run Tests", "ref_id": "@s_ad_1:e4"}]}}
            if cmd == "click":
                return {"ok": True, "data": {"clicked": params["ref"]}}
            if cmd == "snapshot":
                return {"ok": True, "data": {"app": "Notepad", "snapshot_id": "s_ad_2", "ref_count": 1, "tree": {"role": "window", "name": "Notepad", "children": []}}}
            return {"ok": False, "error": {"code": "ELEMENT_NOT_FOUND", "message": "not found"}}

        drv = add.AgentDesktopDriver(prefer_mcp=False, runner=fake_ad_runner)
        ctrl = aed.UniversalUIController(
            agent_desktop_driver=drv,
            interactive_checker=lambda: {"ok": True, "status": "interactive_desktop_ready"},
            desktop_discoverer=lambda *a, **kw: {"ok": True, "hwnd": 3344, "pid": 5566, "image": "notepad.exe"},
        )
        res = ctrl.perform_operation(
            task_id="t-ad-ctrl",
            application="Notepad",
            operation="click",
            target="Run Tests",
            category="button",
        )
        self.assertTrue(res["ok"])
        self.assertEqual(res["driver"], "agent_desktop")
        self.assertEqual(res["status"], "click_verified")
        self.assertEqual([c[0] for c in ad_calls], ["find", "click", "snapshot"])
        perf = ctrl.get_performance_metrics()
        self.assertEqual(perf["agent_desktop"]["click_verify_ms"]["count"], 1)

    def test_06_third_party_attribution_and_licenses_present(self) -> None:
        tp = VOICE_BRIDGE_DIR / "third_party"
        for sub, required in (
            ("agent-desktop", ("LICENSE", "ATTRIBUTION.md", "checksums.txt")),
            ("personal-jarvis", ("LICENSE", "NOTICE", "ATTRIBUTION.md")),
            ("browser-use", ("LICENSE", "ATTRIBUTION.md")),
        ):
            for fname in required:
                self.assertTrue((tp / sub / fname).is_file(), f"Missing {sub}/{fname}")

    def test_07_snapshot_normalizes_nested_window_id_and_preserves_top_level(self) -> None:
        from agent_desktop_driver import AgentDesktopDriver
        # 1. Nested data.window.id without top-level data.window_id
        driver_nested = AgentDesktopDriver(
            runner=lambda cmd, params: {
                "ok": True,
                "data": {
                    "snapshot_id": "snap_nested",
                    "app": "Antigravity.exe",
                    "window": {"id": "w-7864950", "title": "AIForge Studio"},
                    "tree": {"role": "window", "name": "Antigravity", "children": []},
                },
            }
        )
        snap_nested = driver_nested.snapshot(app="Antigravity", window_id="w-7864950")
        self.assertTrue(snap_nested["ok"])
        self.assertEqual(snap_nested["window_id"], "w-7864950")
        self.assertEqual(snap_nested["app"], "Antigravity.exe")

        # 2. Top-level data.window_id remains supported and preferred
        driver_top = AgentDesktopDriver(
            runner=lambda cmd, params: {
                "ok": True,
                "data": {
                    "snapshot_id": "snap_top",
                    "app": "Antigravity",
                    "window_id": "w-top-1",
                    "window": {"id": "w-nested-ignored"},
                    "tree": {"role": "window", "name": "Antigravity", "children": []},
                },
            }
        )
        snap_top = driver_top.snapshot(app="Antigravity", window_id="w-top-1")
        self.assertTrue(snap_top["ok"])
        self.assertEqual(snap_top["window_id"], "w-top-1")


if __name__ == "__main__":
    unittest.main()
