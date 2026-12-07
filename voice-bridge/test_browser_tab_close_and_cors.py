import sys
import threading
import time
import unittest
from pathlib import Path
from unittest import mock

VOICE_BRIDGE_DIR = Path(__file__).resolve().parent
if str(VOICE_BRIDGE_DIR) not in sys.path:
    sys.path.insert(0, str(VOICE_BRIDGE_DIR))

import browser_bridge_manager as bbm  # noqa: E402
import connected_browser_control as cbc  # noqa: E402
import desktop_companion as dc  # noqa: E402
import voice_bridge_v2 as vb  # noqa: E402


class _FakeChromeSession:
    """Simulated Chrome extension polling worker attached to BrowserBridgeManager."""

    def __init__(self, mgr: bbm.BrowserBridgeManager, handler):
        self.mgr = mgr
        self.handler = handler
        self.token = "t" * 40
        reg = mgr.register(self.token, "Chrome")
        assert reg.get("ok"), reg
        self._stop = threading.Event()
        self._thread = threading.Thread(target=self._run, daemon=True)
        self._thread.start()

    def _run(self):
        while not self._stop.is_set():
            cmd = self.mgr.next_command(self.token, timeout_seconds=0.05)
            if not cmd:
                continue
            resp = self.handler(cmd)
            self.mgr.complete(self.token, cmd["requestId"], resp)

    def stop(self):
        self._stop.set()
        self._thread.join(timeout=1.0)


class BrowserTabCloseAndCorsTests(unittest.TestCase):
    def test_34_tool_registry_preserved_unchanged(self):
        self.assertEqual(len(vb.STANDARD_SESSION_TOOL_DECLARATIONS), 29)
        self.assertEqual(len(vb.WORKER_SESSION_TOOL_DECLARATIONS), 30)
        self.assertEqual(len(vb.CONFIGURED_TOOL_DECLARATIONS), 34)
        self.assertEqual(len(vb.REGISTERED_TOOL_HANDLERS), 34)

    def test_same_task_close_succeeds_and_already_closed_idempotent(self):
        mgr = bbm.BrowserBridgeManager(lease_ttl_seconds=60.0)
        open_tabs = {501}

        def handler(cmd):
            op = cmd["operation"]
            args = cmd["args"]
            if op == "OPEN_TAB":
                open_tabs.add(701)
                return {"ok": True, "status": "tab_opened", "tabId": 701}
            if op == "CLOSE_TAB":
                tid = args["tabId"]
                if tid not in open_tabs:
                    return {"ok": True, "status": "tab_already_closed", "tabId": tid}
                open_tabs.remove(tid)
                return {"ok": True, "status": "tab_closed", "tabId": tid}
            return {"ok": False, "status": "unsupported_operation"}

        sess = _FakeChromeSession(mgr, handler)
        try:
            op_res = mgr.submit("OPEN_TAB", {"url": "https://example.com"}, browser_name="Chrome", task_id="task-A")
            self.assertTrue(op_res["ok"])
            self.assertEqual(op_res["tabId"], 701)

            # Pre-existing user tab 501 must never be closable by task-A
            user_close = mgr.submit("CLOSE_TAB", {"tabId": 501}, browser_name="Chrome", task_id="task-A")
            self.assertFalse(user_close["ok"])
            self.assertEqual(user_close["status"], "tab_not_owned_by_task")
            self.assertIn(501, open_tabs)

            # Same-task close succeeds and releases lease
            cls_res = mgr.submit("CLOSE_TAB", {"tabId": 701}, browser_name="Chrome", task_id="task-A")
            self.assertTrue(cls_res["ok"])
            self.assertEqual(cls_res["status"], "tab_closed")
            self.assertTrue(cls_res["leaseReleased"])
            self.assertNotIn(701, open_tabs)
            self.assertNotIn(701, mgr._tab_leases)

            # Repeated close after lease release fails closed (tab is no longer leased)
            repeat_res = mgr.submit("CLOSE_TAB", {"tabId": 701}, browser_name="Chrome", task_id="task-A")
            self.assertFalse(repeat_res["ok"])
            self.assertEqual(repeat_res["status"], "tab_not_owned_by_task")

            # Truthful tab_already_closed when tab was externally closed while lease still held
            mgr._tab_leases[702] = bbm.TabLease(
                tab_id=702, task_id="task-A", browser_name="Chrome",
                leased_at=time.monotonic(), expires_at=time.monotonic() + 30.0,
            )
            absent_res = mgr.submit("CLOSE_TAB", {"tabId": 702}, browser_name="Chrome", task_id="task-A")
            self.assertTrue(absent_res["ok"])
            self.assertEqual(absent_res["status"], "tab_already_closed")
            self.assertTrue(absent_res["leaseReleased"])
            self.assertNotIn(702, mgr._tab_leases)
        finally:
            sess.stop()

    def test_cross_task_expired_and_foreign_cleanup_rejected(self):
        mgr = bbm.BrowserBridgeManager(lease_ttl_seconds=60.0)
        mgr._tab_leases[801] = bbm.TabLease(
            tab_id=801, task_id="task-A", browser_name="Chrome",
            leased_at=time.monotonic(), expires_at=time.monotonic() + 60.0,
        )
        # Missing taskId rejected
        no_task = mgr.submit("CLOSE_TAB", {"tabId": 801}, browser_name="Chrome", task_id=None)
        self.assertFalse(no_task["ok"])
        self.assertEqual(no_task["status"], "task_id_required_for_close")

        # Cross-task close rejected & owner lease preserved
        cross = mgr.submit("CLOSE_TAB", {"tabId": 801}, browser_name="Chrome", task_id="task-B")
        self.assertFalse(cross["ok"])
        self.assertEqual(cross["status"], "tab_locked_by_other_task")
        self.assertIn(801, mgr._tab_leases)

        # Foreign terminal cleanup cannot release task-A's lease
        rel_b = mgr.release_tab_lease(task_id="task-B", tab_id=801)
        self.assertFalse(rel_b["ok"])
        self.assertEqual(rel_b["status"], "tab_locked_by_other_task")
        self.assertEqual(mgr._tab_leases[801].task_id, "task-A")

        # Expired lease close rejected
        mgr._tab_leases[802] = bbm.TabLease(
            tab_id=802, task_id="task-A", browser_name="Chrome",
            leased_at=time.monotonic() - 120.0, expires_at=time.monotonic() - 1.0,
        )
        exp = mgr.submit("CLOSE_TAB", {"tabId": 802}, browser_name="Chrome", task_id="task-A")
        self.assertFalse(exp["ok"])
        self.assertEqual(exp["status"], "tab_lease_expired")

    def test_concurrent_close_and_release_is_safe(self):
        mgr = bbm.BrowserBridgeManager(lease_ttl_seconds=60.0)
        open_tabs = {901}

        def handler(cmd):
            if cmd["operation"] == "CLOSE_TAB":
                open_tabs.discard(cmd["args"]["tabId"])
                return {"ok": True, "status": "tab_closed", "tabId": cmd["args"]["tabId"]}
            return {"ok": False}

        sess = _FakeChromeSession(mgr, handler)
        try:
            mgr._tab_leases[901] = bbm.TabLease(
                tab_id=901, task_id="task-A", browser_name="Chrome",
                leased_at=time.monotonic(), expires_at=time.monotonic() + 60.0,
            )
            barrier = threading.Barrier(2)
            errors = []

            def do_close():
                try:
                    barrier.wait()
                    mgr.submit("CLOSE_TAB", {"tabId": 901}, browser_name="Chrome", task_id="task-A")
                except Exception as exc:
                    errors.append(exc)

            def do_release():
                try:
                    barrier.wait()
                    mgr.release_tab_lease(task_id="task-A", tab_id=901)
                except Exception as exc:
                    errors.append(exc)

            t1 = threading.Thread(target=do_close)
            t2 = threading.Thread(target=do_release)
            t1.start()
            t2.start()
            t1.join(timeout=3.0)
            t2.join(timeout=3.0)
            self.assertEqual(errors, [])
            self.assertNotIn(901, mgr._tab_leases)
        finally:
            sess.stop()

    def test_connected_browser_control_validates_close_tab_contract(self):
        with mock.patch("backend_task_state.get_current_task_id", return_value=None):
            missing_tab = cbc.control_connected_browser("Chrome", "CLOSE_TAB", {}, task_id="task-A")
            self.assertFalse(missing_tab["ok"])
            self.assertEqual(missing_tab["status"], "tab_id_required_for_close")

            missing_task = cbc.control_connected_browser("Chrome", "CLOSE_TAB", {"tabId": 100}, task_id=None)
            self.assertFalse(missing_task["ok"])
            self.assertEqual(missing_task["status"], "task_id_required_for_close")

            bad_tab = cbc.control_connected_browser("Chrome", "CLOSE_TAB", {"tabId": "100"}, task_id="task-A")
            self.assertFalse(bad_tab["ok"])
            self.assertEqual(bad_tab["status"], "invalid_tab_id")

    def test_companion_browser_status_cors_and_options_preflight(self):
        # Trusted origin GET /browser/status emits ACAO without wildcard or credentials
        h_trusted = dc.CompanionHandler.__new__(dc.CompanionHandler)
        h_trusted.path = "/browser/status"
        h_trusted.headers = {"Origin": "http://localhost:5173"}
        sent_headers = []
        h_trusted.send_response = mock.Mock()
        h_trusted.send_header = lambda k, v: sent_headers.append((k, v))
        h_trusted.end_headers = mock.Mock()
        h_trusted.wfile = mock.Mock()
        with mock.patch.object(dc.browser_bridge_manager, "status", return_value={"connectedBrowsers": 1}):
            h_trusted.do_GET()
        hdr_dict = dict(sent_headers)
        self.assertEqual(hdr_dict.get("Access-Control-Allow-Origin"), "http://localhost:5173")
        self.assertNotIn("Access-Control-Allow-Credentials", hdr_dict)

        # Untrusted origin GET /browser/status omits ACAO
        h_evil = dc.CompanionHandler.__new__(dc.CompanionHandler)
        h_evil.path = "/browser/status"
        h_evil.headers = {"Origin": "https://evil.example"}
        evil_headers = []
        h_evil.send_response = mock.Mock()
        h_evil.send_header = lambda k, v: evil_headers.append((k, v))
        h_evil.end_headers = mock.Mock()
        h_evil.wfile = mock.Mock()
        with mock.patch.object(dc.browser_bridge_manager, "status", return_value={"connectedBrowsers": 1}):
            h_evil.do_GET()
        self.assertNotIn("Access-Control-Allow-Origin", dict(evil_headers))

        # OPTIONS /browser/status returns 405 because simple GET fetch requires no preflight
        h_opt = dc.CompanionHandler.__new__(dc.CompanionHandler)
        h_opt.path = "/browser/status"
        h_opt.headers = {"Origin": "http://localhost:5173"}
        h_opt.send_json = mock.Mock()
        h_opt.do_OPTIONS()
        h_opt.send_json.assert_called_once_with(405, {"error": "Method not allowed"})


if __name__ == "__main__":
    unittest.main()
