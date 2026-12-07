from __future__ import annotations

import asyncio
import json
import sys
import threading
import time
import unittest
from pathlib import Path
from unittest import mock

VOICE_BRIDGE_DIR = Path(__file__).resolve().parent
if str(VOICE_BRIDGE_DIR) not in sys.path:
    sys.path.insert(0, str(VOICE_BRIDGE_DIR))

import autonomous_engineering_delegation as aed
import browser_bridge_manager as bbm
import connected_browser_control as cbc
import presence_monitor as pm


def _drain_and_respond(manager: bbm.BrowserBridgeManager, token: str, responder) -> threading.Thread:
    def _worker():
        cmd = manager.next_command(token, timeout_seconds=2)
        if cmd is not None:
            resp = responder(cmd)
            manager.complete(token, cmd["requestId"], resp)

    t = threading.Thread(target=_worker, daemon=True)
    t.start()
    return t


class PresenceMonitorTests(unittest.TestCase):
    def test_user_present_and_away_threshold_boundary(self):
        present = pm.detect_user_presence(
            away_threshold_seconds=15.0,
            idle_ms_resolver=lambda: 14900,
            lock_state_resolver=lambda: False,
            input_desktop_resolver=lambda: True,
            now_fn=lambda: 1000.0,
        )
        self.assertEqual(present.state, pm.PresenceState.USER_PRESENT)
        self.assertEqual(present.idle_seconds, 14.9)
        self.assertFalse(present.session_locked)
        self.assertTrue(present.input_desktop_accessible)

        away = pm.detect_user_presence(
            away_threshold_seconds=15.0,
            idle_ms_resolver=lambda: 15000,
            lock_state_resolver=lambda: False,
            input_desktop_resolver=lambda: True,
            now_fn=lambda: 1001.0,
        )
        self.assertEqual(away.state, pm.PresenceState.USER_AWAY)
        self.assertEqual(away.idle_seconds, 15.0)

    def test_locked_distinguished_from_idle(self):
        locked = pm.detect_user_presence(
            away_threshold_seconds=300.0,
            idle_ms_resolver=lambda: 0,
            lock_state_resolver=lambda: True,
            input_desktop_resolver=lambda: False,
        )
        self.assertEqual(locked.state, pm.PresenceState.USER_LOCKED)
        self.assertTrue(locked.session_locked)

    def test_unknown_when_signals_missing_or_conflicting(self):
        missing = pm.detect_user_presence(
            idle_ms_resolver=lambda: None,
            lock_state_resolver=lambda: False,
            input_desktop_resolver=lambda: True,
        )
        self.assertEqual(missing.state, pm.PresenceState.UNKNOWN)

        conflicting = pm.detect_user_presence(
            idle_ms_resolver=lambda: 1000,
            lock_state_resolver=lambda: False,
            input_desktop_resolver=lambda: False,
        )
        self.assertEqual(conflicting.state, pm.PresenceState.UNKNOWN)

    def test_policy_blocks_focus_steal_when_away_and_desktop_when_locked(self):
        away_snap = pm.PresenceSnapshot(
            state=pm.PresenceState.USER_AWAY,
            observed_at=1000.0,
            idle_seconds=400.0,
            away_threshold_seconds=300.0,
            session_locked=False,
            input_desktop_accessible=True,
            evidence=("wts_session_unlocked", "idle_at_or_above_threshold"),
        )
        focus_decision = pm.evaluate_presence_policy("browser_focus_tab", snapshot=away_snap)
        self.assertFalse(focus_decision["allowed"])
        self.assertEqual(focus_decision["status"], "focus_steal_disallowed_when_away")

        dom_decision = pm.evaluate_presence_policy("browser_dom", snapshot=away_snap)
        self.assertTrue(dom_decision["allowed"])

        locked_snap = pm.PresenceSnapshot(
            state=pm.PresenceState.USER_LOCKED,
            observed_at=1000.0,
            idle_seconds=0.0,
            away_threshold_seconds=300.0,
            session_locked=True,
            input_desktop_accessible=False,
            evidence=("wts_session_locked",),
        )
        gui_decision = pm.evaluate_presence_policy("desktop_gui", snapshot=locked_snap)
        self.assertFalse(gui_decision["allowed"])
        self.assertEqual(gui_decision["status"], "user_locked_desktop_unavailable")


class CentralTabOwnershipTests(unittest.TestCase):
    def setUp(self):
        self.manager = bbm.BrowserBridgeManager(lease_ttl_seconds=60.0)
        self.token = "a" * 40
        reg = self.manager.register(self.token, "Chrome")
        self.assertTrue(reg["ok"])

    def test_parallel_tasks_own_separate_tabs_and_block_cross_task_mutation(self):
        t1 = _drain_and_respond(
            self.manager,
            self.token,
            lambda cmd: (
                {"ok": True, "status": "opened", "tabId": 101}
                if cmd["operation"] == "OPEN_TAB" and cmd["args"].get("active") is False
                else {"ok": False, "status": "unexpected_active_flag"}
            ),
        )
        open_a = self.manager.submit(
            "OPEN_TAB",
            {"url": "https://example.com/a"},
            browser_name="Chrome",
            task_id="task-A",
        )
        t1.join(timeout=2)
        self.assertTrue(open_a["ok"])
        self.assertTrue(open_a["tabOwned"])
        self.assertEqual(open_a["taskId"], "task-A")

        t2 = _drain_and_respond(
            self.manager,
            self.token,
            lambda cmd: {"ok": True, "status": "opened", "tabId": 102},
        )
        open_b = self.manager.submit(
            "OPEN_TAB",
            {"url": "https://example.com/b"},
            browser_name="Chrome",
            task_id="task-B",
        )
        t2.join(timeout=2)
        self.assertTrue(open_b["ok"])
        self.assertEqual(open_b["taskId"], "task-B")

        # Task B cannot mutate Task A's tab 101.
        hijack = self.manager.submit(
            "NAVIGATE",
            {"tabId": 101, "url": "https://evil.example"},
            browser_name="Chrome",
            task_id="task-B",
        )
        self.assertFalse(hijack["ok"])
        self.assertEqual(hijack["status"], "tab_locked_by_other_task")

        # Task A cannot mutate pre-existing unowned user tab 999.
        unowned = self.manager.submit(
            "CLICK",
            {"tabId": 999, "text": "Submit"},
            browser_name="Chrome",
            task_id="task-A",
        )
        self.assertFalse(unowned["ok"])
        self.assertEqual(unowned["status"], "tab_not_owned_by_task")

        # Task A without tabId fails closed.
        missing_tab = self.manager.submit(
            "READ_PAGE_CONTENT",
            {},
            browser_name="Chrome",
            task_id="task-A",
        )
        self.assertFalse(missing_tab["ok"])
        self.assertEqual(missing_tab["status"], "tab_id_required_for_task")

        # Inactive task-owned tab runs DOM ops when USER_AWAY without FOCUS_TAB.
        t3 = _drain_and_respond(
            self.manager,
            self.token,
            lambda cmd: {"ok": True, "status": "read", "tabId": cmd["args"]["tabId"], "content": "ok"},
        )
        dom_read = self.manager.submit(
            "READ_PAGE_CONTENT",
            {"tabId": 101},
            browser_name="Chrome",
            task_id="task-A",
            presence_state="USER_AWAY",
        )
        t3.join(timeout=2)
        self.assertTrue(dom_read["ok"])

        focus_blocked = self.manager.submit(
            "FOCUS_TAB",
            {"tabId": 101},
            browser_name="Chrome",
            task_id="task-A",
            presence_state="USER_AWAY",
        )
        self.assertFalse(focus_blocked["ok"])
        self.assertEqual(focus_blocked["status"], "focus_steal_disallowed_when_away")

        # LIST_TABS remains read-only without requiring a lease.
        t4 = _drain_and_respond(
            self.manager,
            self.token,
            lambda cmd: {"ok": True, "status": "tabs_listed", "tabs": [{"tabId": 999}]},
        )
        listed = self.manager.submit("LIST_TABS", {}, browser_name="Chrome", task_id="task-A")
        t4.join(timeout=2)
        self.assertTrue(listed["ok"])

    def test_lease_expiry_and_release(self):
        t1 = _drain_and_respond(
            self.manager,
            self.token,
            lambda cmd: {"ok": True, "status": "opened", "tabId": 201},
        )
        opened = self.manager.submit(
            "OPEN_TAB",
            {"url": "https://example.com"},
            browser_name="Chrome",
            task_id="task-exp",
        )
        t1.join(timeout=2)
        self.assertTrue(opened["ok"])

        # Force lease expiry.
        self.manager._tab_leases[201].expires_at = time.monotonic() - 1.0
        expired = self.manager.submit(
            "READ_PAGE_CONTENT",
            {"tabId": 201},
            browser_name="Chrome",
            task_id="task-exp",
        )
        self.assertFalse(expired["ok"])
        self.assertEqual(expired["status"], "tab_lease_expired")

        # Wrong task cannot release lease.
        wrong_rel = self.manager.release_tab_lease("other-task", tab_id=201)
        self.assertFalse(wrong_rel["ok"])
        self.assertEqual(wrong_rel["status"], "tab_locked_by_other_task")

        # Owning task can release lease.
        ok_rel = self.manager.release_tab_lease("task-exp", tab_id=201)
        self.assertTrue(ok_rel["ok"])
        self.assertEqual(ok_rel["releasedTabIds"], [201])
        self.assertEqual(self.manager.get_tab_leases("task-exp"), [])

    def test_open_tab_without_tab_id_fails_closed(self):
        t1 = _drain_and_respond(
            self.manager,
            self.token,
            lambda cmd: {"ok": True, "status": "opened"},
        )
        res = self.manager.submit(
            "OPEN_TAB",
            {"url": "https://example.com"},
            browser_name="Chrome",
            task_id="task-no-tab",
        )
        t1.join(timeout=2)
        self.assertFalse(res["ok"])
        self.assertEqual(res["status"], "tab_ownership_unverified")

    def test_control_connected_browser_forwards_task_id_and_presence(self):
        captured = {}

        def fake_post(encoded_payload, timeout_seconds):
            captured["payload"] = json.loads(encoded_payload.decode("utf-8"))
            return 200, {"ok": True, "status": "ok", "tabId": 301}, 0

        with mock.patch.object(cbc, "_post_companion_json", side_effect=fake_post):
            res = cbc.control_connected_browser(
                "chrome",
                "OPEN_TAB",
                {"url": "https://example.com"},
                task_id="task-xyz",
                presence_state="USER_AWAY",
            )
        self.assertTrue(res["ok"])
        self.assertEqual(captured["payload"]["taskId"], "task-xyz")
        self.assertEqual(captured["payload"]["presenceState"], "USER_AWAY")


class IntelliJProbeAndPolicyHookTests(unittest.TestCase):
    def test_default_intellij_inspect_calls_fetch_intellij_context(self):
        import intellij_guarded_edit

        with mock.patch.object(
            intellij_guarded_edit,
            "fetch_intellij_context",
            return_value={"ok": False, "status": "intellij_companion_unauthorized", "message": "401"},
        ) as mocked_fetch:
            result = aed.AutonomousEngineeringOrchestrator(
                task_store=mock.MagicMock(),
            ).run_multi_app_workflow(
                objective="Inspect project",
                needs_implementation=False,
                inspect_intellij=True,
                max_workers=1,
            )
        mocked_fetch.assert_called_once()
        ij_results = [
            item for item in (result.get("subtasks") or {}).values()
            if isinstance(item, dict) and item.get("status") == "intellij_companion_unauthorized"
        ]
        self.assertTrue(ij_results)
        self.assertFalse(ij_results[0]["ok"])

    def test_worker_desktop_action_blocks_when_user_locked(self):
        import voice_bridge_v2 as vb

        locked_policy = {
            "allowed": False,
            "status": "user_locked_desktop_unavailable",
            "message": "Locked",
            "presence": {"state": "USER_LOCKED"},
        }
        dummy_fn = mock.MagicMock(return_value={"ok": True})
        with mock.patch.object(vb, "acquire_worker_desktop_lease", new=mock.AsyncMock()), mock.patch.object(
            vb, "evaluate_worker_presence_policy", return_value=locked_policy
        ):
            res = asyncio.run(vb.run_worker_desktop_action(dummy_fn, "arg1"))

        self.assertFalse(res["ok"])
        self.assertEqual(res["status"], "user_locked_desktop_unavailable")
        dummy_fn.assert_not_called()


if __name__ == "__main__":
    unittest.main()
