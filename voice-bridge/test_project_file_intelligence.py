import asyncio
import io
import json
import os
import sys
import types
import unittest
import urllib.error
from unittest import mock

sys.path.insert(0, os.path.dirname(__file__))
import desktop_companion as dc
import intellij_guarded_edit as ige
import voice_bridge_v2 as v


class TestProjectFileIntelligence(unittest.TestCase):
    def test_gemini_live_session_exposes_file_intelligence_tools(self):
        cfg = v.build_session_config()
        decl_names = set()
        for tool in cfg.tools:
            for fd in getattr(tool, "function_declarations", []) or []:
                decl_names.add(fd.name)
        self.assertIn("search_project_files", decl_names)
        self.assertIn("list_project_directory", decl_names)
        self.assertIn("read_project_file", decl_names)
        self.assertIn("open_project_file", decl_names)

    def test_search_and_read_route_to_backend_and_handle_missing_root(self):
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
            "search_mode": "symbol",
            "matches": [{
                "relative_path": "voice-bridge/desktop_control.py",
                "classification": "declaration",
                "line_number": 993,
                "snippet": "def capture_desktop_frame(",
            }],
        })) as open_mock:
            res = v.search_project_files_via_backend(
                "capture_desktop_frame",
                search_mode="symbol",
                backend_url="http://127.0.0.1:8081",
                token="user-jwt",
            )
        self.assertTrue(res["ok"])
        self.assertEqual(res["matches"][0]["classification"], "declaration")
        self.assertEqual(res["matches"][0]["line_number"], 993)
        self.assertEqual(open_mock.call_args[0][0].full_url, "http://127.0.0.1:8081/api/v1/project-files/search")

        # Missing project root error surfaces clearly without guessing
        err_bytes = json.dumps({"ok": False, "status": "project_root_required", "message": "Select a project."}).encode("utf-8")
        http_err = v.urllib.error.HTTPError(
            "http://127.0.0.1:8081/api/v1/project-files/search",
            404,
            "Not Found",
            {},
            mock.Mock(read=lambda: err_bytes),
        ) if hasattr(v, "urllib") else None
        import urllib.error
        import io
        http_err = urllib.error.HTTPError(
            "http://127.0.0.1:8081/api/v1/project-files/search",
            404,
            "Not Found",
            {},
            io.BytesIO(err_bytes),
        )
        with mock.patch("urllib.request.urlopen", side_effect=http_err):
            missing = v.search_project_files_via_backend("foo", backend_url="http://127.0.0.1:8081", token="user-jwt")
        self.assertFalse(missing["ok"])
        self.assertEqual(missing["status"], "project_root_required")

    def test_open_project_file_verifies_root_and_handles_ide_disconnected(self):
        with mock.patch.object(
            v,
            "_post_project_files_json",
            return_value={
                "ok": True,
                "canonical_path": r"C:\Repo\voice-bridge\desktop_control.py",
                "project_root": r"C:\Repo",
            },
        ) as check_mock:
            with mock.patch.object(ige, "fetch_intellij_context", return_value={"ok": False, "status": "connection_refused"}):
                res = v.open_project_file_in_intellij(
                    "voice-bridge/desktop_control.py",
                    line_number=993,
                    backend_url="http://127.0.0.1:8081",
                    token="user-jwt",
                )
        self.assertFalse(res["ok"])
        self.assertEqual(res["status"], "ide_disconnected")
        check_mock.assert_called_once()

        # File tools must not be classified as mutating write tools
        self.assertFalse(v.is_mutating_worker_action("search_project_files", {}))
        self.assertFalse(v.is_mutating_worker_action("list_project_directory", {}))
        self.assertFalse(v.is_mutating_worker_action("read_project_file", {}))

    def test_stale_intellij_context_and_directory_and_read_helpers(self):
        with mock.patch.object(
            ige,
            "fetch_intellij_context",
            return_value={"ok": True, "projectRoot": r"C:\OtherRepo"},
        ):
            stale = ige.open_intellij_file(
                r"C:\Repo\App.java",
                line_number=12,
                expected_project_root=r"C:\Repo",
            )
        self.assertFalse(stale["ok"])
        self.assertEqual(stale["status"], "stale_project_context")

        with mock.patch.object(
            v,
            "_post_project_files_json",
            return_value={"ok": True, "folders": ["src"], "files": ["README.md"]},
        ) as list_mock:
            listed = v.list_project_directory_via_backend(
                ".",
                extension_filter="md",
                limit=50,
                backend_url="http://127.0.0.1:8081",
                token="user-jwt",
            )
        self.assertTrue(listed["ok"])
        self.assertEqual(listed["folders"], ["src"])
        self.assertEqual(list_mock.call_args[0][0], "/list-directory")

        with mock.patch.object(
            v,
            "_post_project_files_json",
            return_value={"ok": True, "relative_path": "README.md", "lines": [{"line": 1, "text": "# AIForge"}]},
        ) as read_mock:
            read_res = v.read_project_file_via_backend(
                "README.md",
                start_line=1,
                end_line=10,
                backend_url="http://127.0.0.1:8081",
                token="user-jwt",
            )
        self.assertTrue(read_res["ok"])
        self.assertEqual(read_res["lines"][0]["text"], "# AIForge")
        self.assertEqual(read_mock.call_args[0][0], "/read")

    def test_gemini_live_tool_dispatch_for_all_four_file_intelligence_tools(self):
        calls = [
            types.SimpleNamespace(id="c1", name="search_project_files", args={"query": "Sample", "search_mode": "symbol"}),
            types.SimpleNamespace(id="c2", name="list_project_directory", args={"relative_directory": "src"}),
            types.SimpleNamespace(id="c3", name="read_project_file", args={"relative_path": "src/Sample.java", "start_line": 1, "end_line": 5}),
            types.SimpleNamespace(id="c4", name="open_project_file", args={"relative_path": "src/Sample.java", "line_number": 3}),
        ]
        msg = types.SimpleNamespace(tool_call=types.SimpleNamespace(function_calls=calls))
        sent_responses = []

        class _FakeSession:
            async def send_tool_response(self, *, function_responses):
                sent_responses.extend(function_responses)

        with mock.patch.object(v, "search_project_files_via_backend", return_value={"ok": True, "matches": []}) as m_search, \
                mock.patch.object(v, "list_project_directory_via_backend", return_value={"ok": True, "folders": [], "files": []}) as m_list, \
                mock.patch.object(v, "read_project_file_via_backend", return_value={"ok": True, "lines": []}) as m_read, \
                mock.patch.object(v, "open_project_file_in_intellij", return_value={"ok": True, "status": "opened_in_intellij"}) as m_open:
            asyncio.run(v.handle_live_tool_calls(_FakeSession(), msg))

        m_search.assert_called_once()
        m_list.assert_called_once()
        m_read.assert_called_once()
        m_open.assert_called_once()
        self.assertEqual([r.name for r in sent_responses], [
            "search_project_files",
            "list_project_directory",
            "read_project_file",
            "open_project_file",
        ])

    def test_companion_intellij_open_rejects_untrusted_missing_token_and_mismatched_root(self):
        def _make_handler(trusted: bool, payload: dict):
            h = dc.CompanionHandler.__new__(dc.CompanionHandler)
            h.path = "/intellij/open"
            h.headers = {}
            h.is_trusted_relay_request = mock.Mock(return_value=trusted)
            h.read_json_body = mock.Mock(return_value=payload)
            h.send_json = mock.Mock()
            h.send_cors_json = mock.Mock()
            return h

        # Untrusted origin -> 403
        h_untrusted = _make_handler(False, {"filePath": r"C:\Repo\App.java"})
        h_untrusted.do_POST()
        h_untrusted.send_json.assert_called_once()
        self.assertEqual(h_untrusted.send_json.call_args[0][0], 403)

        # Missing IntelliJ token -> 503 ide_disconnected
        h_notoken = _make_handler(True, {"filePath": r"C:\Repo\App.java"})
        with mock.patch.object(dc, "read_intellij_token", return_value=""):
            h_notoken.do_POST()
        h_notoken.send_cors_json.assert_called_once()
        self.assertEqual(h_notoken.send_cors_json.call_args[0][0], 503)
        self.assertEqual(h_notoken.send_cors_json.call_args[0][1]["status"], "ide_disconnected")

        # Expected project root mismatch -> 409 stale_project_context
        h_mismatch = _make_handler(True, {
            "filePath": r"C:\Repo\App.java",
            "expected_project_root": r"C:\Repo",
        })

        class _CtxResp:
            def read(self):
                return json.dumps({"ok": True, "projectRoot": r"C:\OtherRepo"}).encode("utf-8")

            def __enter__(self):
                return self

            def __exit__(self, *args):
                return False

        with mock.patch.object(dc, "read_intellij_token", return_value="ij-token"), \
                mock.patch("urllib.request.urlopen", return_value=_CtxResp()):
            h_mismatch.do_POST()
        h_mismatch.send_cors_json.assert_called_once()
        self.assertEqual(h_mismatch.send_cors_json.call_args[0][0], 409)
        self.assertEqual(h_mismatch.send_cors_json.call_args[0][1]["status"], "stale_project_context")

    def test_system_instructions_enforce_file_intelligence_and_no_path_guessing(self):
        self.assertIn("search_project_files", v.SYSTEM_INSTRUCTIONS)
        self.assertIn("read_project_file", v.SYSTEM_INSTRUCTIONS)
        self.assertIn("open_project_file", v.SYSTEM_INSTRUCTIONS)
        self.assertIn("NEVER guess file paths", v.SYSTEM_INSTRUCTIONS)

    def test_companion_browser_status_uses_cors_json(self):
        h = dc.CompanionHandler.__new__(dc.CompanionHandler)
        h.path = "/browser/status"
        h.headers = {}
        h.send_json = mock.Mock()
        h.send_cors_json = mock.Mock()
        with mock.patch.object(dc.browser_bridge_manager, "status", return_value={"connectedBrowsers": 1}):
            h.do_GET()
        h.send_cors_json.assert_called_once_with(200, {"connectedBrowsers": 1})
        h.send_json.assert_not_called()


if __name__ == "__main__":
    unittest.main()
