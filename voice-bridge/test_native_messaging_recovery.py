import threading
import unittest
from unittest.mock import patch

from browser_bridge_manager import BrowserBridgeManager
from desktop_companion import CompanionHandler
import native_messaging_host


class NativeMessagingRecoveryTests(unittest.TestCase):
    def test_has_session_reflects_registration_lifecycle(self):
        manager = BrowserBridgeManager()
        token = "a" * 40
        self.assertFalse(manager.has_session(""))
        self.assertFalse(manager.has_session(token))

        reg = manager.register(token, "Chrome")
        self.assertTrue(reg["ok"])
        self.assertTrue(manager.has_session(token))

        manager.unregister(token)
        self.assertFalse(manager.has_session(token))

    def test_duplicate_token_updates_in_place_without_competing_sessions(self):
        manager = BrowserBridgeManager()
        token_a = "e" * 40
        token_b = "f" * 40

        first = manager.register(token_a, "Chrome")
        second = manager.register(token_a, "Chrome")
        other = manager.register(token_b, "Microsoft Edge")

        self.assertEqual(first["status"], "browser_registered")
        self.assertEqual(second["status"], "browser_already_registered")
        self.assertEqual(other["status"], "browser_registered")
        status = manager.status()
        self.assertEqual(status["connectedBrowsers"], 2)

    def test_poll_loop_reregisters_when_session_missing(self):
        relay = native_messaging_host.BrowserSessionRelay()
        token = "b" * 40
        stop_event = threading.Event()
        relay._token = token
        relay._browser_name = "Chrome"
        relay._stop_event = stop_event

        calls = []

        def fake_companion_request(path, payload=None, timeout=10):
            calls.append((path, payload))
            if len(calls) == 1:
                return 404, {"ok": False, "status": "browser_session_not_found"}
            if len(calls) == 2:
                return 200, {"ok": True, "status": "browser_registered"}
            stop_event.set()
            return 200, {"ok": True, "status": "no_command"}

        with patch.object(native_messaging_host, "companion_request", side_effect=fake_companion_request):
            relay._poll_loop(token, stop_event)

        self.assertEqual(calls[0][0], "/browser/next")
        self.assertEqual(calls[1][0], "/browser/register")
        self.assertEqual(calls[1][1], {"token": token, "browserName": "Chrome"})
        self.assertEqual(calls[2][0], "/browser/next")

    def test_mark_active_reregisters_when_session_missing(self):
        relay = native_messaging_host.BrowserSessionRelay()
        token = "c" * 40
        relay._token = token
        relay._browser_name = "Chrome"

        calls = []

        def fake_companion_request(path, payload=None, timeout=10):
            calls.append((path, payload))
            if len(calls) == 1:
                return 404, {"ok": False, "status": "browser_session_not_found"}
            if len(calls) == 2:
                return 200, {"ok": True, "status": "browser_registered"}
            return 200, {"ok": True, "status": "browser_marked_active"}

        with patch.object(native_messaging_host, "companion_request", side_effect=fake_companion_request):
            result = relay.mark_active()

        self.assertTrue(result.get("ok"))
        self.assertEqual(result.get("status"), "browser_marked_active")
        self.assertEqual([c[0] for c in calls], ["/browser/active", "/browser/register", "/browser/active"])

    def test_companion_browser_next_returns_404_for_unregistered_token(self):
        import io
        import json
        import desktop_companion

        token = "d" * 40
        desktop_companion.browser_bridge_manager.unregister(token)

        body = json.dumps({"token": token, "waitSeconds": 0}).encode("utf-8")
        handler = object.__new__(CompanionHandler)
        handler.client_address = ("127.0.0.1", 12345)
        handler.path = "/browser/next"
        handler.headers = {
            "Content-Length": str(len(body)),
            "Host": f"127.0.0.1:{desktop_companion.LOCAL_PORT}",
        }
        handler.rfile = io.BytesIO(body)
        sent = {}

        def fake_send_json(status, payload):
            sent["status"] = status
            sent["payload"] = payload

        handler.send_json = fake_send_json
        handler.do_POST()

        self.assertEqual(sent["status"], 404)
        self.assertEqual(sent["payload"], {"ok": False, "status": "browser_session_not_found"})


if __name__ == "__main__":
    unittest.main()
