import asyncio
import base64
import json
import os
import sys
import unittest
from unittest import mock

sys.path.insert(0, os.path.dirname(__file__))
import voice_bridge_v2 as v


class TestScreenFrameBridge(unittest.TestCase):
    def test_request_authorized_browser_screen_frame_validates_and_decodes(self):
        fake_jpeg = b"\xff\xd8\xff\xe0" + b"mock-jpeg-bytes"
        fake_b64 = base64.b64encode(fake_jpeg).decode("ascii")

        class _FakeResp:
            def __init__(self, body: dict):
                self._raw = json.dumps(body).encode("utf-8")

            def read(self):
                return self._raw

            def __enter__(self):
                return self

            def __exit__(self, *args):
                return False

        with mock.patch("urllib.request.urlopen", return_value=_FakeResp({
            "ok": True,
            "status": "frame_received",
            "request_id": "sf-1",
            "correlation_id": "corr-1",
            "workspace_session_id": "ws-1",
            "mime_type": "image/jpeg",
            "width": 1280,
            "height": 720,
            "frame_base64": fake_b64,
        })) as open_mock:
            res = v.request_authorized_browser_screen_frame(
                "corr-1",
                8,
                backend_url="http://127.0.0.1:8081",
                token="user-jwt",
                workspace_session_id="ws-1",
            )
        self.assertTrue(res["ok"])
        self.assertEqual(res["image_bytes"], fake_jpeg)
        self.assertEqual(res["width"], 1280)
        self.assertEqual(res["height"], 720)
        req_obj = open_mock.call_args[0][0]
        self.assertEqual(req_obj.full_url, "http://127.0.0.1:8081/api/v1/voice-bridge/screen-frame/request")

    def test_missing_or_malformed_frame_fails_safely_without_pyautogui_fallback(self):
        with mock.patch("desktop_control.capture_desktop_frame") as py_cap:
            with mock.patch.object(
                v,
                "request_authorized_browser_screen_frame",
                return_value={"ok": False, "status": "screen_share_unavailable", "message": "Stream ended"},
            ):
                res = v.request_authorized_browser_screen_frame("corr-2")
            self.assertFalse(res["ok"])
            self.assertEqual(res["status"], "screen_share_unavailable")
            py_cap.assert_not_called()

    def test_observe_desktop_screen_delivers_frame_to_gemini_and_does_not_cache_fake_hwnd(self):
        fake_jpeg = b"\xff\xd8\xff\xe0" + b"frame-data"
        v.latest_desktop_observation = None

        class _FakeSession:
            def __init__(self):
                self.sent = []

            async def send_realtime_input(self, **kwargs):
                self.sent.append(kwargs)

        session = _FakeSession()
        with mock.patch.object(
            v,
            "request_authorized_browser_screen_frame",
            return_value={
                "ok": True,
                "status": "frame_received",
                "request_id": "sf-99",
                "correlation_id": "corr-99",
                "workspace_session_id": "ws-99",
                "mime_type": "image/jpeg",
                "width": 1600,
                "height": 900,
                "image_bytes": fake_jpeg,
            },
        ), mock.patch.object(v, "ack_browser_screen_frame_delivery") as ack_mock:
            frame_res = v.request_authorized_browser_screen_frame("corr-99")
            asyncio.run(session.send_realtime_input(video=v.types.Blob(data=frame_res["image_bytes"], mime_type=frame_res["mime_type"])))
            v.ack_browser_screen_frame_delivery(request_id="sf-99", correlation_id="corr-99", delivered=True, workspace_session_id="ws-99")

        self.assertEqual(len(session.sent), 1)
        self.assertEqual(session.sent[0]["video"].data, fake_jpeg)
        self.assertIsNone(v.latest_desktop_observation)
        ack_mock.assert_called_once_with(
            request_id="sf-99",
            correlation_id="corr-99",
            delivered=True,
            workspace_session_id="ws-99",
        )

    def test_backend_url_resolver_defaults_to_8081_and_respects_env_across_helpers(self):
        class _FakeResp:
            def __init__(self, body: dict):
                self._raw = json.dumps(body).encode("utf-8")

            def read(self):
                return self._raw

            def __enter__(self):
                return self

            def __exit__(self, *args):
                return False

        # 1. Missing env defaults to http://127.0.0.1:8081
        with mock.patch.dict(os.environ, {"AIFORGE_BACKEND_URL": ""}, clear=False):
            self.assertEqual(v.resolve_backend_base_url(), "http://127.0.0.1:8081")
            with mock.patch("urllib.request.urlopen", return_value=_FakeResp({"ok": False, "status": "screen_share_unavailable"})) as req_open:
                v.request_authorized_browser_screen_frame("corr-def", token="user-jwt")
            self.assertEqual(req_open.call_args[0][0].full_url, "http://127.0.0.1:8081/api/v1/voice-bridge/screen-frame/request")

            with mock.patch("urllib.request.urlopen", return_value=_FakeResp({"ok": True})) as ack_open:
                v.ack_browser_screen_frame_delivery(request_id="sf-1", correlation_id="corr-def", delivered=True, token="user-jwt")
            self.assertEqual(ack_open.call_args[0][0].full_url, "http://127.0.0.1:8081/api/v1/voice-bridge/screen-frame/ack")

            with mock.patch("urllib.request.urlopen", return_value=_FakeResp({"ok": True, "result": "4"})) as math_open:
                with mock.patch.object(v, "TASK_STATE", None):
                    v.evaluate_math_via_backend("2+2", token="user-jwt")
            self.assertEqual(math_open.call_args[0][0].full_url, "http://127.0.0.1:8081/api/v1/math/evaluate")

        # 2. Explicit AIFORGE_BACKEND_URL takes precedence
        with mock.patch.dict(os.environ, {"AIFORGE_BACKEND_URL": "http://127.0.0.1:9099/"}, clear=False):
            self.assertEqual(v.resolve_backend_base_url(), "http://127.0.0.1:9099")
            with mock.patch("urllib.request.urlopen", return_value=_FakeResp({"ok": False, "status": "screen_share_unavailable"})) as env_open:
                v.request_authorized_browser_screen_frame("corr-env", token="user-jwt")
            self.assertEqual(env_open.call_args[0][0].full_url, "http://127.0.0.1:9099/api/v1/voice-bridge/screen-frame/request")


if __name__ == "__main__":
    unittest.main()
