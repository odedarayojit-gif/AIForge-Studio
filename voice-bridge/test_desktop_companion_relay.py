import json
import os
import unittest
from unittest.mock import patch, MagicMock
from http.server import HTTPServer
import threading
import urllib.request
import urllib.error

import sys
sys.path.insert(0, os.path.dirname(__file__))

import desktop_companion


class TestDesktopCompanionRelay(unittest.TestCase):

    def test_allowed_origins_set(self):
        self.assertIn("http://localhost:5173", desktop_companion.ALLOWED_ORIGINS)
        self.assertIn("http://127.0.0.1:5173", desktop_companion.ALLOWED_ORIGINS)
        self.assertIn("http://localhost:8081", desktop_companion.ALLOWED_ORIGINS)
        self.assertNotIn("http://evil.com", desktop_companion.ALLOWED_ORIGINS)

    def test_sha256_regex(self):
        valid_hash = "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef"
        self.assertTrue(desktop_companion.SHA256_HEX_RE.match(valid_hash))
        self.assertFalse(desktop_companion.SHA256_HEX_RE.match("invalid_hash"))
        self.assertFalse(desktop_companion.SHA256_HEX_RE.match("12345"))

    def test_read_intellij_token_missing(self):
        with patch("os.path.exists", return_value=False):
            token = desktop_companion.read_intellij_token()
            self.assertNull if hasattr(self, "assertNull") else self.assertIsNone(token)

    def test_read_intellij_token_valid(self):
        with patch("os.path.exists", return_value=True), \
             patch("builtins.open", unittest.mock.mock_open(read_data="secret-token-xyz")):
            token = desktop_companion.read_intellij_token()
            self.assertEqual(token, "secret-token-xyz")

    def test_companion_server_relay(self):
        # Start a local test companion server on an ephemeral port
        test_port = 38488
        desktop_companion.LOCAL_PORT = test_port

        server = HTTPServer(("127.0.0.1", test_port), desktop_companion.CompanionHandler)
        server_thread = threading.Thread(target=server.serve_forever)
        server_thread.daemon = True
        server_thread.start()

        try:
            # 1. Untrusted origin rejection for GET /intellij/context
            req = urllib.request.Request(
                f"http://127.0.0.1:{test_port}/intellij/context",
                headers={"Origin": "http://evil.com"},
                method="GET"
            )
            with self.assertRaises(urllib.error.HTTPError) as ctx:
                urllib.request.urlopen(req)
            self.assertEqual(ctx.exception.code, 403)

            # 2. Untrusted origin rejection for POST /intellij/sync
            req_sync = urllib.request.Request(
                f"http://127.0.0.1:{test_port}/intellij/sync",
                data=json.dumps({"relativeFilePath": "test.txt", "appliedContentHash": "a"*64}).encode("utf-8"),
                headers={"Origin": "http://evil.com", "Content-Type": "application/json"},
                method="POST"
            )
            with self.assertRaises(urllib.error.HTTPError) as ctx:
                urllib.request.urlopen(req_sync)
            self.assertEqual(ctx.exception.code, 403)

            # 3. OPTIONS preflight for allowed origin
            req_opt = urllib.request.Request(
                f"http://127.0.0.1:{test_port}/intellij/context",
                headers={"Origin": "http://localhost:5173"},
                method="OPTIONS"
            )
            with urllib.request.urlopen(req_opt) as resp:
                self.assertEqual(resp.status, 204)
                self.assertEqual(resp.headers.get("Access-Control-Allow-Origin"), "http://localhost:5173")

            # 4. Valid origin, but missing token returns 503
            with patch("desktop_companion.read_intellij_token", return_value=None):
                req_get = urllib.request.Request(
                    f"http://127.0.0.1:{test_port}/intellij/context",
                    headers={"Origin": "http://localhost:5173"},
                    method="GET"
                )
                with self.assertRaises(urllib.error.HTTPError) as ctx:
                    urllib.request.urlopen(req_get)
                self.assertEqual(ctx.exception.code, 503)
                err_data = json.loads(ctx.exception.read().decode("utf-8"))
                self.assertFalse(err_data.get("ok"))
                self.assertIn("IntelliJ connector token not available", err_data.get("error"))

            # 5. Invalid sync payload (malformed hash) returns 400
            req_bad_sync = urllib.request.Request(
                f"http://127.0.0.1:{test_port}/intellij/sync",
                data=json.dumps({"relativeFilePath": "test.txt", "appliedContentHash": "short-hash"}).encode("utf-8"),
                headers={"Origin": "http://localhost:5173", "Content-Type": "application/json"},
                method="POST"
            )
            with self.assertRaises(urllib.error.HTTPError) as ctx:
                urllib.request.urlopen(req_bad_sync)
            self.assertEqual(ctx.exception.code, 400)
            err_data = json.loads(ctx.exception.read().decode("utf-8"))
            self.assertIn("64-character hex", err_data.get("error"))

            # 6. Successful relay forward when token and IntelliJ mock are present
            with patch("desktop_companion.read_intellij_token", return_value="mock-token-abc"), \
                 patch("urllib.request.urlopen") as mock_url_open:
                mock_resp = MagicMock()
                mock_resp.status = 200
                mock_resp.read.return_value = b'{"ok": true, "synchronized": true}'
                mock_url_open.return_value.__enter__.return_value = mock_resp

                sync_payload = {
                    "relativeFilePath": "src/App.java",
                    "appliedContentHash": "a" * 64,
                    "expectedModificationStamp": 100,
                    "expectedBaseHash": "b" * 64
                }
                req_good_sync = urllib.request.Request(
                    f"http://127.0.0.1:{test_port}/intellij/sync",
                    data=json.dumps(sync_payload).encode("utf-8"),
                    headers={"Origin": "http://localhost:5173", "Content-Type": "application/json"},
                    method="POST"
                )
                with urllib.request.urlopen(req_good_sync) as resp:
                    self.assertEqual(resp.status, 200)
                    resp_body = json.loads(resp.read().decode("utf-8"))
                    self.assertTrue(resp_body.get("ok"))
                    self.assertTrue(resp_body.get("synchronized"))

            # 7. Test /prepared-edit staging and clear lifecycle
            # Initially no staged edit
            req_get_edit = urllib.request.Request(
                f"http://127.0.0.1:{test_port}/prepared-edit",
                headers={"Origin": "http://localhost:5173"},
                method="GET"
            )
            with urllib.request.urlopen(req_get_edit) as resp:
                self.assertEqual(resp.status, 200)
                data = json.loads(resp.read().decode("utf-8"))
                self.assertTrue(data.get("ok"))
                self.assertFalse(data.get("staged"))

            # Stage an edit
            stage_payload = {
                "projectId": 1,
                "relativeFilePath": "src/App.java",
                "preparedEditId": "test-edit-123",
                "expectedCurrentHash": "a" * 64,
                "request": "Add greeting"
            }
            req_stage = urllib.request.Request(
                f"http://127.0.0.1:{test_port}/prepared-edit/stage",
                data=json.dumps(stage_payload).encode("utf-8"),
                headers={"Origin": "http://localhost:5173", "Content-Type": "application/json"},
                method="POST"
            )
            with urllib.request.urlopen(req_stage) as resp:
                self.assertEqual(resp.status, 200)
                data = json.loads(resp.read().decode("utf-8"))
                self.assertTrue(data.get("ok"))
                self.assertTrue(data.get("staged"))
                self.assertEqual(data.get("preparedEditId"), "test-edit-123")

            # Check /prepared-edit returns staged edit
            with urllib.request.urlopen(req_get_edit) as resp:
                self.assertEqual(resp.status, 200)
                data = json.loads(resp.read().decode("utf-8"))
                self.assertTrue(data.get("ok"))
                self.assertTrue(data.get("staged"))
                self.assertEqual(data.get("edit", {}).get("preparedEditId"), "test-edit-123")

            # Clear staged edit
            req_clear = urllib.request.Request(
                f"http://127.0.0.1:{test_port}/prepared-edit/clear",
                data=json.dumps({}).encode("utf-8"),
                headers={"Origin": "http://localhost:5173", "Content-Type": "application/json"},
                method="POST"
            )
            with urllib.request.urlopen(req_clear) as resp:
                self.assertEqual(resp.status, 200)
                data = json.loads(resp.read().decode("utf-8"))
                self.assertTrue(data.get("ok"))
                self.assertFalse(data.get("staged"))

            # Confirm staged edit is cleared
            with urllib.request.urlopen(req_get_edit) as resp:
                self.assertEqual(resp.status, 200)
                data = json.loads(resp.read().decode("utf-8"))
                self.assertFalse(data.get("staged"))

        finally:
            server.shutdown()
            server.server_close()

    def test_companion_staging_isolation_and_security(self):
        """Companion staging isolation: Edits are keyed by ID; missing ID rejected; tokens never returned."""
        desktop_companion._staged_prepared_edits.clear()

        # 1. Missing preparedEditId is rejected on staging
        bad_payload = {"projectId": 1, "relativeFilePath": "App.java"}
        res_bad = desktop_companion.set_staged_prepared_edit(bad_payload)
        self.assertFalse(res_bad.get("ok"))
        self.assertIn("preparedEditId is required", res_bad.get("error"))

        # 2. Stage edits for two different sessions
        sess_a_edit = {
            "preparedEditId": "edit-companion-A",
            "sessionId": "sess-A",
            "projectId": 1,
            "relativeFilePath": "src/A.java"
        }
        sess_b_edit = {
            "preparedEditId": "edit-companion-B",
            "sessionId": "sess-B",
            "projectId": 2,
            "relativeFilePath": "src/B.java"
        }
        desktop_companion.set_staged_prepared_edit(sess_a_edit)
        desktop_companion.set_staged_prepared_edit(sess_b_edit)

        # 3. Retrieve by editId
        res_get_a = desktop_companion.get_staged_prepared_edit(edit_id="edit-companion-A")
        self.assertTrue(res_get_a.get("ok"))
        self.assertTrue(res_get_a.get("staged"))
        self.assertEqual(res_get_a.get("edit", {}).get("preparedEditId"), "edit-companion-A")

        # 4. Cross-session editId retrieval with mismatched sessionId fails closed
        res_mismatch = desktop_companion.get_staged_prepared_edit(edit_id="edit-companion-A", session_id="sess-B")
        self.assertFalse(res_mismatch.get("ok"))
        self.assertIn("Session mismatch", res_mismatch.get("error"))

        # 5. Targeted clear: clearing edit-companion-A must NOT clear edit-companion-B
        desktop_companion.clear_staged_prepared_edit({"preparedEditId": "edit-companion-A"})
        self.assertFalse(desktop_companion.get_staged_prepared_edit(edit_id="edit-companion-A").get("staged"))

        # edit-companion-B must still exist
        res_get_b = desktop_companion.get_staged_prepared_edit(edit_id="edit-companion-B")
        self.assertTrue(res_get_b.get("staged"))
        self.assertEqual(res_get_b.get("edit", {}).get("preparedEditId"), "edit-companion-B")

        # 6. Verify connector tokens / JWTs are never in the staged payload or response
        for k, v in res_get_b.get("edit", {}).items():
            self.assertNotIn("token", k.lower())
            self.assertNotIn("jwt", k.lower())
            self.assertNotIn("bearer", str(v).lower())

    def test_pair_companion_missing_jwt_diagnostic(self):
        """When AIFORGE_JWT is missing, pair_companion raises clear diagnostic error pointing to backend /start."""
        with patch.dict(os.environ, {}, clear=True):
            with self.assertRaises(RuntimeError) as ctx:
                desktop_companion.pair_companion()
            err_msg = str(ctx.exception)
            self.assertIn("Authentication token is missing", err_msg)
            self.assertIn("POST /api/v1/desktop-companion/start", err_msg)

        # Also test with whitespace-only JWT
        with patch.dict(os.environ, {"AIFORGE_JWT": "   \t  "}, clear=True):
            with self.assertRaises(RuntimeError) as ctx:
                desktop_companion.pair_companion()
            err_msg = str(ctx.exception)
            self.assertIn("Authentication token is missing", err_msg)
            self.assertIn("POST /api/v1/desktop-companion/start", err_msg)

    def test_pair_companion_success_and_jwt_popped(self):
        """When AIFORGE_JWT is present, pairing succeeds and JWT is immediately purged from environment."""
        env_dict = {"AIFORGE_JWT": "mock-user-jwt-12345"}
        with patch.dict(os.environ, env_dict, clear=False):
            def mock_backend(path, payload, jwt=None):
                if path == "/api/v1/ide/pairing-code":
                    self.assertEqual(jwt, "mock-user-jwt-12345")
                    return 200, json.dumps({"code": "pairing-code-789"}).encode("utf-8")
                elif path == "/api/v1/ide/pair":
                    self.assertEqual(payload.get("code"), "pairing-code-789")
                    return 200, json.dumps({"token": "connector-token-999"}).encode("utf-8")
                return 404, b"{}"

            with patch("desktop_companion.backend_request", side_effect=mock_backend):
                desktop_companion.pair_companion()
                self.assertEqual(desktop_companion.connector_token, "connector-token-999")
                # AIFORGE_JWT must be purged from os.environ
                self.assertNotIn("AIFORGE_JWT", os.environ)


if __name__ == "__main__":
    unittest.main()
