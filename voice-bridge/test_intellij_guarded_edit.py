"""Unit and Integration Tests for IntelliJ Guarded Edit Voice Integration.

Verifies:
1. Context retrieval via Companion and direct plugin fallback.
2. Rejection of dirty editor before AI / backend call.
3. Target file mismatch detection and fail-closed handling.
4. Project resolution and ownership enforcement.
5. Edit preparation through backend Code Agent without disk writes.
6. Local and Companion staging of diff preview.
7. Rejection of unconfirmed edits and clean cancellation.
8. Guarded write execution on explicit approval with bound expectedCurrentHash.
9. Synchronous IntelliJ reload invocation via Desktop Companion relay.
10. Single-mutation invariant: no write retries on sync failure.
11. ZERO direct disk writes from Python source code under all paths.
"""
import io
import json
import os
import sys
import threading
import time
import unittest
import urllib
import urllib.error
import urllib.request
from unittest.mock import MagicMock, patch, call

sys.path.insert(0, os.path.dirname(__file__))

import intellij_guarded_edit


class TestIntelliJGuardedEdit(unittest.TestCase):

    def setUp(self):
        intellij_guarded_edit.clear_active_staged_edit()

    def tearDown(self):
        intellij_guarded_edit.clear_active_staged_edit()

    # -------------------------------------------------------------------------
    # 1. Context Retrieval Tests
    # -------------------------------------------------------------------------

    def test_fetch_context_companion_success(self):
        mock_context = {
            "ok": True,
            "projectName": "demo-project",
            "projectRoot": "C:/Projects/demo",
            "fileName": "App.java",
            "filePath": "C:/Projects/demo/src/App.java",
            "relativeFilePath": "src/App.java",
            "isModified": False,
            "modificationStamp": 42,
            "contentHash": "a" * 64,
            "content": "public class App {}"
        }

        mock_resp = MagicMock()
        mock_resp.status = 200
        mock_resp.read.return_value = json.dumps(mock_context).encode("utf-8")

        with patch("urllib.request.urlopen") as mock_urlopen:
            mock_urlopen.return_value.__enter__.return_value = mock_resp
            result = intellij_guarded_edit.fetch_intellij_context()
            self.assertTrue(result.get("ok"))
            self.assertEqual(result.get("relativeFilePath"), "src/App.java")
            self.assertEqual(result.get("contentHash"), "a" * 64)
            self.assertFalse(result.get("isModified"))

    def test_fetch_context_companion_fails_fallback_to_direct(self):
        mock_context = {
            "ok": True,
            "projectName": "demo-project",
            "projectRoot": "C:/Projects/demo",
            "fileName": "App.java",
            "relativeFilePath": "src/App.java",
            "isModified": False,
            "modificationStamp": 100,
            "contentHash": "b" * 64
        }

        def urlopen_side_effect(req, *args, **kwargs):
            url = getattr(req, "full_url", str(req))
            if "38476" in url:
                raise urllib.error.URLError("Companion down")
            mock_resp = MagicMock()
            mock_resp.status = 200
            mock_resp.read.return_value = json.dumps(mock_context).encode("utf-8")
            mock_resp.__enter__.return_value = mock_resp
            return mock_resp

        with patch("intellij_guarded_edit.read_local_intellij_token", return_value="test-token"), \
             patch("urllib.request.urlopen", side_effect=urlopen_side_effect):
            result = intellij_guarded_edit.fetch_intellij_context()
            self.assertTrue(result.get("ok"))
            self.assertEqual(result.get("contentHash"), "b" * 64)

    def test_fetch_context_all_unavailable_fails_closed(self):
        with patch("urllib.request.urlopen", side_effect=urllib.error.URLError("Connection refused")), \
             patch("intellij_guarded_edit.read_local_intellij_token", return_value="token"):
            result = intellij_guarded_edit.fetch_intellij_context()
            self.assertFalse(result.get("ok"))
            self.assertEqual(result.get("status"), "intellij_unavailable")

    def test_fetch_context_no_active_file(self):
        mock_resp = MagicMock()
        mock_resp.status = 200
        mock_resp.read.return_value = b'{"ok": false, "error": "No active editor file found"}'

        with patch("urllib.request.urlopen") as mock_urlopen:
            mock_urlopen.return_value.__enter__.return_value = mock_resp
            result = intellij_guarded_edit.fetch_intellij_context()
            self.assertFalse(result.get("ok"))
            self.assertEqual(result.get("status"), "no_active_file")

    # -------------------------------------------------------------------------
    # 2. Project Ownership & Resolution Tests
    # -------------------------------------------------------------------------

    def test_resolve_project_by_root_path(self):
        context = {
            "projectRoot": "C:/Projects/demo",
            "projectName": "demo-project"
        }
        projects_payload = [
            {"id": 101, "name": "other", "projectPath": "C:/Projects/other"},
            {"id": 102, "name": "demo-project", "projectPath": "C:/Projects/demo"}
        ]
        mock_resp = MagicMock()
        mock_resp.status = 200
        mock_resp.read.return_value = json.dumps(projects_payload).encode("utf-8")

        with patch("urllib.request.urlopen") as mock_urlopen:
            mock_urlopen.return_value.__enter__.return_value = mock_resp
            res = intellij_guarded_edit.resolve_project_for_context(context, jwt_token="valid-jwt")
            self.assertTrue(res.get("ok"))
            self.assertEqual(res.get("projectId"), 102)

    def test_resolve_project_unregistered_fails_closed(self):
        context = {
            "projectRoot": "C:/Projects/unregistered",
            "projectName": "unregistered-project"
        }
        projects_payload = [
            {"id": 1, "name": "different", "projectPath": "C:/Projects/different"}
        ]
        mock_resp = MagicMock()
        mock_resp.status = 200
        mock_resp.read.return_value = json.dumps(projects_payload).encode("utf-8")

        with patch("urllib.request.urlopen") as mock_urlopen:
            mock_urlopen.return_value.__enter__.return_value = mock_resp
            res = intellij_guarded_edit.resolve_project_for_context(context, jwt_token="valid-jwt")
            self.assertFalse(res.get("ok"))
            self.assertEqual(res.get("status"), "project_not_found")

    # -------------------------------------------------------------------------
    # 3. Preparation Tests & Fail-Closed Validations
    # -------------------------------------------------------------------------

    def test_prepare_edit_empty_request_rejected(self):
        res = intellij_guarded_edit.prepare_intellij_code_edit(request="")
        self.assertFalse(res.get("ok"))
        self.assertEqual(res.get("status"), "invalid_request")

    def test_prepare_edit_dirty_editor_rejected_immediately(self):
        dirty_context = {
            "ok": True,
            "projectName": "demo",
            "projectRoot": "C:/Projects/demo",
            "fileName": "App.java",
            "relativeFilePath": "src/App.java",
            "isModified": True,  # Dirty!
            "modificationStamp": 42,
            "contentHash": "c" * 64,
            "content": "modified text"
        }
        with patch("intellij_guarded_edit.fetch_intellij_context", return_value=dirty_context), \
             patch("urllib.request.urlopen") as mock_urlopen:
            res = intellij_guarded_edit.prepare_intellij_code_edit(
                request="Add method",
                jwt_token="valid-jwt"
            )
            self.assertFalse(res.get("ok"))
            self.assertEqual(res.get("status"), "editor_dirty")
            self.assertIn("unsaved modifications", res.get("message"))
            # Must NOT call backend prepare
            mock_urlopen.assert_not_called()
            # Staged edit must be None
            self.assertIsNone(intellij_guarded_edit.get_active_staged_edit())

    def test_prepare_edit_file_mismatch_rejected(self):
        context = {
            "ok": True,
            "projectName": "demo",
            "projectRoot": "C:/Projects/demo",
            "fileName": "App.java",
            "relativeFilePath": "src/App.java",
            "isModified": False,
            "modificationStamp": 42,
            "contentHash": "c" * 64,
            "content": "text"
        }
        with patch("intellij_guarded_edit.fetch_intellij_context", return_value=context), \
             patch("urllib.request.urlopen") as mock_urlopen:
            res = intellij_guarded_edit.prepare_intellij_code_edit(
                request="Add method",
                target_file="UserService.java",  # Mismatch!
                jwt_token="valid-jwt"
            )
            self.assertFalse(res.get("ok"))
            self.assertEqual(res.get("status"), "file_mismatch")
            self.assertIn("UserService.java", res.get("message"))
            mock_urlopen.assert_not_called()
            self.assertIsNone(intellij_guarded_edit.get_active_staged_edit())

    def test_prepare_edit_stages_diff_without_disk_writes(self):
        context = {
            "ok": True,
            "projectName": "demo",
            "projectRoot": "C:/Projects/demo",
            "fileName": "App.java",
            "relativeFilePath": "src/App.java",
            "isModified": False,
            "modificationStamp": 50,
            "contentHash": "d" * 64,
            "content": "class App {}"
        }

        backend_plan = {
            "filePath": "src/App.java",
            "originalContent": "class App {}",
            "correctedContent": "class App { void hello() {} }",
            "preparedEditId": "edit-uuid-999",
            "contentHash": "d" * 64
        }

        def urlopen_side_effect(req, *args, **kwargs):
            url = getattr(req, "full_url", str(req))
            mock_resp = MagicMock()
            mock_resp.status = 200
            if "prepare-edit" in url:
                # Verify expectedCurrentHash was bound to live snapshot hash
                body = json.loads(req.data.decode("utf-8"))
                self.assertEqual(body.get("expectedCurrentHash"), "d" * 64)
                self.assertEqual(body.get("relativeFilePath"), "src/App.java")
                mock_resp.read.return_value = json.dumps(backend_plan).encode("utf-8")
            elif "prepared-edit/stage" in url:
                mock_resp.read.return_value = b'{"ok": true, "staged": true}'
            mock_resp.__enter__.return_value = mock_resp
            return mock_resp

        with patch("intellij_guarded_edit.fetch_intellij_context", return_value=context), \
             patch("intellij_guarded_edit.resolve_project_for_context", return_value={"ok": True, "projectId": 77}), \
             patch("urllib.request.urlopen", side_effect=urlopen_side_effect):

            res = intellij_guarded_edit.prepare_intellij_code_edit(
                request="Add hello method",
                jwt_token="valid-jwt"
            )

            self.assertTrue(res.get("ok"))
            self.assertEqual(res.get("status"), "edit_prepared")
            self.assertEqual(res.get("prepared_edit_id"), "edit-uuid-999")
            self.assertIn("Please review", res.get("message"))

            # Staged edit must be present in memory
            staged = intellij_guarded_edit.get_active_staged_edit()
            self.assertIsNotNone(staged)
            self.assertEqual(staged.get("projectId"), 77)
            self.assertEqual(staged.get("expectedCurrentHash"), "d" * 64)
            self.assertEqual(staged.get("modificationStamp"), 50)

    # -------------------------------------------------------------------------
    # 4. Confirmation & Execution Tests
    # -------------------------------------------------------------------------

    def test_apply_without_staged_edit_fails_closed(self):
        # Missing ID fails closed
        res_missing = intellij_guarded_edit.apply_staged_intellij_edit(action="apply")
        self.assertFalse(res_missing.get("ok"))
        self.assertEqual(res_missing.get("status"), "missing_edit_id")

        # Non-existent ID fails closed
        res_nonexistent = intellij_guarded_edit.apply_staged_intellij_edit(action="apply", prepared_edit_id="non-existent-id")
        self.assertFalse(res_nonexistent.get("ok"))
        self.assertEqual(res_nonexistent.get("status"), "no_staged_edit")

    def test_apply_cancel_clears_staged_edit_cleanly(self):
        # Stage a dummy edit
        intellij_guarded_edit.set_active_staged_edit({
            "projectId": 1,
            "preparedEditId": "edit-1",
            "relativeFilePath": "App.java"
        })
        with patch("intellij_guarded_edit.notify_companion_clear_edit") as mock_clear:
            res = intellij_guarded_edit.apply_staged_intellij_edit(action="cancel", prepared_edit_id="edit-1")
            self.assertTrue(res.get("ok"))
            self.assertEqual(res.get("status"), "edit_cancelled")
            self.assertIsNone(intellij_guarded_edit.get_active_staged_edit("edit-1"))
            mock_clear.assert_called_once()

    def test_apply_success_flow_with_intellij_sync(self):
        # Stage a prepared edit
        staged = {
            "projectId": 88,
            "projectName": "demo",
            "relativeFilePath": "src/App.java",
            "fileName": "App.java",
            "preparedEditId": "uuid-approved-123",
            "expectedCurrentHash": "base" + "0" * 60,
            "modificationStamp": 105,
            "request": "Add feature"
        }
        intellij_guarded_edit.set_active_staged_edit(staged)

        backend_apply_response = {
            "filePath": "src/App.java",
            "appliedContentHash": "applied" + "1" * 57,
            "backupId": "backup-456",
            "bytesWritten": 128
        }

        companion_sync_response = {
            "ok": True,
            "synchronized": True
        }

        urls_called = []

        def urlopen_side_effect(req, *args, **kwargs):
            url = getattr(req, "full_url", str(req))
            urls_called.append(url)
            mock_resp = MagicMock()
            mock_resp.status = 200
            if "apply-prepared-edit" in url:
                payload = json.loads(req.data.decode("utf-8"))
                self.assertEqual(payload.get("expectedCurrentHash"), staged["expectedCurrentHash"])
                self.assertEqual(payload.get("preparedEditId"), staged["preparedEditId"])
                mock_resp.read.return_value = json.dumps(backend_apply_response).encode("utf-8")
            elif "intellij/sync" in url:
                sync_payload = json.loads(req.data.decode("utf-8"))
                self.assertEqual(sync_payload.get("appliedContentHash"), backend_apply_response["appliedContentHash"])
                self.assertEqual(sync_payload.get("expectedBaseHash"), staged["expectedCurrentHash"])
                self.assertEqual(sync_payload.get("expectedModificationStamp"), 105)
                mock_resp.read.return_value = json.dumps(companion_sync_response).encode("utf-8")
            elif "prepared-edit/clear" in url:
                mock_resp.read.return_value = b'{"ok": true, "staged": false}'
            mock_resp.__enter__.return_value = mock_resp
            return mock_resp

        with patch("urllib.request.urlopen", side_effect=urlopen_side_effect):
            res = intellij_guarded_edit.apply_staged_intellij_edit(
                action="apply",
                prepared_edit_id="uuid-approved-123",
                jwt_token="test-jwt"
            )

            self.assertTrue(res.get("ok"))
            self.assertEqual(res.get("status"), "edit_applied_and_synchronized")
            self.assertEqual(res.get("appliedContentHash"), backend_apply_response["appliedContentHash"])
            self.assertIn("successfully applied and synchronized", res.get("message"))

            # Staged edit must be cleared after application
            self.assertIsNone(intellij_guarded_edit.get_active_staged_edit())

            # Verify call sequence: apply-prepared-edit -> intellij/sync
            apply_urls = [u for u in urls_called if "apply-prepared-edit" in u]
            sync_urls = [u for u in urls_called if "intellij/sync" in u]
            self.assertEqual(len(apply_urls), 1)
            self.assertEqual(len(sync_urls), 1)

    def test_apply_backend_write_failure_aborts_sync(self):
        staged = {
            "projectId": 88,
            "projectName": "demo",
            "relativeFilePath": "src/App.java",
            "preparedEditId": "uuid-fail",
            "expectedCurrentHash": "f" * 64,
            "modificationStamp": 105,
            "request": "Add feature"
        }
        intellij_guarded_edit.set_active_staged_edit(staged)

        def urlopen_side_effect(req, *args, **kwargs):
            url = getattr(req, "full_url", str(req))
            if "apply-prepared-edit" in url:
                raise urllib.error.HTTPError(
                    url, 409, "Base hash conflict", {},
                    io.BytesIO(b'{"message": "Hash conflict on disk"}')
                )
            mock_resp = MagicMock()
            mock_resp.status = 200
            mock_resp.read.return_value = b'{"ok": true}'
            mock_resp.__enter__.return_value = mock_resp
            return mock_resp

        with patch("urllib.request.urlopen", side_effect=urlopen_side_effect):
            res = intellij_guarded_edit.apply_staged_intellij_edit(
                action="apply",
                prepared_edit_id="uuid-fail",
                jwt_token="test-jwt"
            )

            self.assertFalse(res.get("ok"))
            self.assertEqual(res.get("status"), "backend_write_failed")
            self.assertIn("Hash conflict", res.get("message"))
            # Staged edit must be cleared
            self.assertIsNone(intellij_guarded_edit.get_active_staged_edit("uuid-fail"))

    def test_apply_sync_failure_does_not_retry_write(self):
        staged = {
            "projectId": 88,
            "projectName": "demo",
            "relativeFilePath": "src/App.java",
            "fileName": "App.java",
            "preparedEditId": "uuid-sync-fail",
            "expectedCurrentHash": "e" * 64,
            "modificationStamp": 200,
            "request": "Add feature"
        }
        intellij_guarded_edit.set_active_staged_edit(staged)

        backend_apply_calls = []

        def urlopen_side_effect(req, *args, **kwargs):
            url = getattr(req, "full_url", str(req))
            mock_resp = MagicMock()
            mock_resp.status = 200
            if "apply-prepared-edit" in url:
                backend_apply_calls.append(url)
                mock_resp.read.return_value = b'{"appliedContentHash": "newhash123", "backupId": "b1"}'
            elif "intellij/sync" in url or "/edit" in url:
                # Sync fails (e.g. user was typing in IntelliJ)
                mock_resp.read.return_value = b'{"ok": false, "error": "Document modified in EDT"}'
            elif "prepared-edit/clear" in url:
                mock_resp.read.return_value = b'{"ok": true}'
            mock_resp.__enter__.return_value = mock_resp
            return mock_resp

        with patch("urllib.request.urlopen", side_effect=urlopen_side_effect):
            res = intellij_guarded_edit.apply_staged_intellij_edit(
                action="apply",
                prepared_edit_id="uuid-sync-fail",
                jwt_token="test-jwt"
            )

            # Failure reported cleanly
            self.assertFalse(res.get("ok"))
            self.assertEqual(res.get("status"), "sync_failed")
            self.assertEqual(res.get("appliedContentHash"), "newhash123")
            self.assertIn("IntelliJ could not reload", res.get("message"))

            # Single mutation: backend apply must be called EXACTLY once (no retry)
            self.assertEqual(len(backend_apply_calls), 1)

            # Staged edit cleared to prevent retries
            self.assertIsNone(intellij_guarded_edit.get_active_staged_edit("uuid-sync-fail"))

    # -------------------------------------------------------------------------
    # 5. Zero Direct Filesystem Writes Verification
    # -------------------------------------------------------------------------

    def test_zero_python_filesystem_writes(self):
        """Verify that Python source code never invokes built-in open in write mode to modify project files."""
        orig_open = open
        write_opens = []

        def guarded_open(file, mode="r", *args, **kwargs):
            if any(m in mode for m in ("w", "a", "x", "+")):
                write_opens.append((str(file), mode))
            return orig_open(file, mode, *args, **kwargs)

        with patch("builtins.open", side_effect=guarded_open):
            # Run preparation
            with patch("intellij_guarded_edit.fetch_intellij_context", return_value={"ok": False}):
                intellij_guarded_edit.prepare_intellij_code_edit(request="write test")

            # Run apply with cancel
            intellij_guarded_edit.apply_staged_intellij_edit(action="cancel", prepared_edit_id="dummy-id")

        # Must have zero write-mode file opens
        self.assertEqual(write_opens, [])

    # -------------------------------------------------------------------------
    # 6. Stage 5B.6B Approval Isolation & User Turn Security Tests
    # -------------------------------------------------------------------------

    def test_apply_missing_and_blank_edit_id_rejected(self):
        """Mandatory prepared_edit_id: Missing or blank IDs must be rejected independently."""
        for invalid_id in [None, "", "   "]:
            res = intellij_guarded_edit.apply_staged_intellij_edit(
                action="apply",
                prepared_edit_id=invalid_id
            )
            self.assertFalse(res.get("ok"))
            self.assertEqual(res.get("status"), "missing_edit_id")
            self.assertIn("mandatory", res.get("message"))

    def test_apply_same_turn_rejected(self):
        """User-turn security: Approval in the same user turn as preparation must be rejected."""
        staged = {
            "projectId": 99,
            "projectName": "turn_demo",
            "relativeFilePath": "src/Turn.java",
            "preparedEditId": "edit-turn-1",
            "expectedCurrentHash": "a" * 64,
            "user_turn": 1,
            "sessionId": "sess-turn-test"
        }
        intellij_guarded_edit.set_active_staged_edit(staged)

        res = intellij_guarded_edit.apply_staged_intellij_edit(
            action="apply",
            prepared_edit_id="edit-turn-1",
            session_id="sess-turn-test",
            user_turn=1  # Same turn!
        )
        self.assertFalse(res.get("ok"))
        self.assertEqual(res.get("status"), "same_turn_approval_rejected")
        self.assertIn("separate subsequent user turn", res.get("message"))

        # Edit must remain pending approval (not consumed or corrupted)
        entry = intellij_guarded_edit.get_staged_edit("edit-turn-1")
        self.assertIsNotNone(entry)
        self.assertEqual(entry.get("status"), "pending_approval")

    def test_apply_distinct_subsequent_turn_accepted(self):
        """User-turn security: Approval in a subsequent user turn (T > T_prep) is accepted."""
        staged = {
            "projectId": 99,
            "projectName": "turn_demo",
            "relativeFilePath": "src/Turn.java",
            "preparedEditId": "edit-turn-2",
            "expectedCurrentHash": "a" * 64,
            "user_turn": 1,
            "sessionId": "sess-turn-test"
        }
        intellij_guarded_edit.set_active_staged_edit(staged)

        mock_backend_resp = MagicMock()
        mock_backend_resp.status = 200
        mock_backend_resp.read.return_value = b'{"appliedContentHash": "new123", "backupId": "b1"}'
        mock_backend_resp.__enter__.return_value = mock_backend_resp

        mock_sync_resp = MagicMock()
        mock_sync_resp.status = 200
        mock_sync_resp.read.return_value = b'{"ok": true, "synchronized": true}'
        mock_sync_resp.__enter__.return_value = mock_sync_resp

        def urlopen_router(req, *args, **kwargs):
            url = getattr(req, "full_url", str(req))
            if "apply-prepared-edit" in url:
                return mock_backend_resp
            return mock_sync_resp

        with patch("urllib.request.urlopen", side_effect=urlopen_router):
            res = intellij_guarded_edit.apply_staged_intellij_edit(
                action="apply",
                prepared_edit_id="edit-turn-2",
                session_id="sess-turn-test",
                user_turn=2  # Subsequent turn!
            )
            self.assertTrue(res.get("ok"))
            self.assertEqual(res.get("status"), "edit_applied_and_synchronized")

    def test_apply_ambiguous_action_rejected(self):
        """Approval security: Ambiguous or unrecognized voice action words are rejected."""
        staged = {
            "projectId": 99,
            "preparedEditId": "edit-ambig-1",
            "relativeFilePath": "src/A.java"
        }
        intellij_guarded_edit.set_active_staged_edit(staged)

        for unclear_word in ["maybe", "later", "what", "surely", "run it"]:
            res = intellij_guarded_edit.apply_staged_intellij_edit(
                action=unclear_word,
                prepared_edit_id="edit-ambig-1"
            )
            self.assertFalse(res.get("ok"))
            self.assertEqual(res.get("status"), "unclear_action")

    def test_concurrent_sessions_isolated_no_overwrite(self):
        """Multi-session isolation: Session B preparing an edit does not overwrite Session A."""
        intellij_guarded_edit.clear_active_staged_edit()

        edit_a = {
            "projectId": 101,
            "preparedEditId": "edit-sess-A",
            "relativeFilePath": "src/FileA.java",
            "sessionId": "session-A",
            "request": "Change A"
        }
        edit_b = {
            "projectId": 102,
            "preparedEditId": "edit-sess-B",
            "relativeFilePath": "src/FileB.java",
            "sessionId": "session-B",
            "request": "Change B"
        }

        intellij_guarded_edit.set_active_staged_edit(edit_a)
        intellij_guarded_edit.set_active_staged_edit(edit_b)

        # Both edits must coexist
        stored_a = intellij_guarded_edit.get_staged_edit("edit-sess-A")
        stored_b = intellij_guarded_edit.get_staged_edit("edit-sess-B")

        self.assertIsNotNone(stored_a)
        self.assertIsNotNone(stored_b)
        self.assertEqual(stored_a.get("relative_file_path"), "src/FileA.java")
        self.assertEqual(stored_b.get("relative_file_path"), "src/FileB.java")
        self.assertEqual(stored_a.get("session_id"), "session-A")
        self.assertEqual(stored_b.get("session_id"), "session-B")

    def test_session_cannot_approve_other_session_edit(self):
        """Cross-session protection: Session A cannot approve Session B's pending edit."""
        edit_b = {
            "projectId": 102,
            "preparedEditId": "edit-target-B",
            "relativeFilePath": "src/FileB.java",
            "sessionId": "session-B",
            "user_turn": 1
        }
        intellij_guarded_edit.set_active_staged_edit(edit_b)

        # Session A attempts approval of Session B's edit
        res = intellij_guarded_edit.apply_staged_intellij_edit(
            action="apply",
            prepared_edit_id="edit-target-B",
            session_id="session-A",  # Wrong session!
            user_turn=2
        )
        self.assertFalse(res.get("ok"))
        self.assertEqual(res.get("status"), "session_mismatch")
        self.assertIn("does not belong to session", res.get("message"))

    def test_session_cannot_cancel_other_session_edit(self):
        """Cross-session protection: Session A cannot cancel Session B's pending edit."""
        edit_b = {
            "projectId": 102,
            "preparedEditId": "edit-target-B2",
            "relativeFilePath": "src/FileB.java",
            "sessionId": "session-B"
        }
        intellij_guarded_edit.set_active_staged_edit(edit_b)

        # Session A attempts cancellation of Session B's edit
        res = intellij_guarded_edit.apply_staged_intellij_edit(
            action="cancel",
            prepared_edit_id="edit-target-B2",
            session_id="session-A"  # Wrong session!
        )
        self.assertFalse(res.get("ok"))
        self.assertEqual(res.get("status"), "session_mismatch")

        # Edit B must remain in pending approval state
        entry_b = intellij_guarded_edit.get_staged_edit("edit-target-B2")
        self.assertIsNotNone(entry_b)
        self.assertEqual(entry_b.get("status"), "pending_approval")

    def test_concurrent_applies_consume_at_most_once(self):
        """One-time consumption: Two concurrent applies of one edit produce exactly one execution."""
        edit_c = {
            "projectId": 103,
            "preparedEditId": "edit-concurrent-1",
            "relativeFilePath": "src/Concurrent.java",
            "sessionId": "sess-c",
            "expectedCurrentHash": "c" * 64,
            "user_turn": 1
        }
        intellij_guarded_edit.set_active_staged_edit(edit_c)

        results = []

        mock_backend_resp = MagicMock()
        mock_backend_resp.status = 200
        mock_backend_resp.read.return_value = b'{"appliedContentHash": "concurrenthash", "backupId": "b1"}'
        mock_backend_resp.__enter__.return_value = mock_backend_resp

        mock_sync_resp = MagicMock()
        mock_sync_resp.status = 200
        mock_sync_resp.read.return_value = b'{"ok": true, "synchronized": true}'
        mock_sync_resp.__enter__.return_value = mock_sync_resp

        def urlopen_router(req, *args, **kwargs):
            url = getattr(req, "full_url", str(req))
            if "apply-prepared-edit" in url:
                return mock_backend_resp
            return mock_sync_resp

        def run_apply():
            with patch("urllib.request.urlopen", side_effect=urlopen_router):
                res = intellij_guarded_edit.apply_staged_intellij_edit(
                    action="apply",
                    prepared_edit_id="edit-concurrent-1",
                    session_id="sess-c",
                    user_turn=2
                )
                results.append(res)

        t1 = threading.Thread(target=run_apply)
        t2 = threading.Thread(target=run_apply)
        t1.start()
        t2.start()
        t1.join()
        t2.join()

        self.assertEqual(len(results), 2)
        successes = [r for r in results if r.get("ok") is True]
        failures = [r for r in results if r.get("ok") is False]

        self.assertEqual(len(successes), 1)
        self.assertEqual(len(failures), 1)
        self.assertIn(failures[0].get("status"), ("already_consumed", "no_staged_edit"))

    def test_same_batch_prepare_and_confirm_rejected_before_dispatch(self):
        """Batch validation: A batch containing both prepare and confirm is rejected before dispatch."""
        import voice_bridge_v2

        class MockCall:
            def __init__(self, name, call_id, args):
                self.name = name
                self.id = call_id
                self.args = args

        batch = [
            MockCall("prepare_intellij_code_edit", "c1", {"request": "edit code"}),
            MockCall("confirm_intellij_code_edit", "c2", {"action": "apply", "prepared_edit_id": "abc"})
        ]

        batch_ok, reason = voice_bridge_v2.validate_incoming_tool_calls_batch(batch, worker_mode=False)
        self.assertFalse(batch_ok)
        self.assertEqual(reason, "same_batch_prepare_and_confirm_rejected")

    def test_expired_staged_edit_cleaned_up(self):
        """TTL: Staged edits older than TTL (300s) are automatically expired and cleaned up."""
        old_edit = {
            "projectId": 105,
            "preparedEditId": "edit-expired-1",
            "relativeFilePath": "src/Old.java",
            "timestamp": time.time() - 350,  # 350s old (> 300s)
            "sessionId": "sess-old"
        }
        intellij_guarded_edit.set_active_staged_edit(old_edit)

        # Confirming expired edit fails closed
        res = intellij_guarded_edit.apply_staged_intellij_edit(
            action="apply",
            prepared_edit_id="edit-expired-1",
            session_id="sess-old",
            user_turn=2
        )
        self.assertFalse(res.get("ok"))
        self.assertEqual(res.get("status"), "no_staged_edit")


if __name__ == "__main__":
    unittest.main()
