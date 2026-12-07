import asyncio
import hashlib
import json
import threading
import unittest
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from unittest.mock import AsyncMock, MagicMock, patch

import communication_control as cc
from backend_task_state import BackendTaskStateStore


class _InMemoryApprovalBackend:
    """Isolated in-memory HTTP backend matching Step 41/42B API contracts (zero production DB)."""

    def __init__(self):
        self.lock = threading.Lock()
        self.tasks = {}
        self.approvals = {}
        self.actions = {}

    @staticmethod
    def canonical_hash(payload):
        canonical = json.dumps(payload or {}, sort_keys=True, separators=(",", ":"), ensure_ascii=False)
        return hashlib.sha256(canonical.encode("utf-8")).hexdigest()


def _make_handler(state: _InMemoryApprovalBackend):
    class Handler(BaseHTTPRequestHandler):
        def log_message(self, format, *args):
            return

        def _send(self, code, body):
            raw = json.dumps(body).encode("utf-8")
            self.send_response(code)
            self.send_header("Content-Type", "application/json")
            self.send_header("Content-Length", str(len(raw)))
            self.end_headers()
            self.wfile.write(raw)

        def do_POST(self):
            if self.headers.get("Authorization") != "Bearer synthetic-jwt":
                return self._send(401, {"status": 401, "error": "Unauthorized", "message": "Authentication required"})
            length = int(self.headers.get("Content-Length") or "0")
            body = json.loads(self.rfile.read(length).decode("utf-8")) if length > 0 else {}

            with state.lock:
                if self.path == "/api/v1/agent-tasks":
                    tid = "e2e-task-1"
                    state.tasks[tid] = {"task_id": tid, "status": "queued", "worker_id": None}
                    return self._send(200, {"ok": True, "status": "queued", "task": state.tasks[tid]})

                if self.path == "/api/v1/agent-tasks/worker/claim":
                    t = state.tasks.get("e2e-task-1")
                    if t and t["status"] in ("queued", "running"):
                        t["status"] = "running"
                        t["worker_id"] = body.get("workerId")
                        return self._send(200, {"ok": True, "status": "claimed", "task": t})
                    return self._send(200, {"ok": True, "status": "no_task"})

                parts = self.path.strip("/").split("/")
                # /api/v1/agent-tasks/{tid}/approvals
                if len(parts) == 5 and parts[4] == "approvals":
                    tid = parts[3]
                    phash = state.canonical_hash(body.get("payload"))
                    apid = "ap-e2e-1"
                    state.approvals[apid] = {
                        "approval_id": apid,
                        "task_id": tid,
                        "status": "PENDING",
                        "payload_hash": phash,
                        "idempotency_key": body.get("idempotencyKey"),
                        "execution_state": None,
                    }
                    state.tasks[tid]["status"] = "waiting_user"
                    return self._send(200, {"ok": True, "status": "approval_required", "approval": state.approvals[apid]})

                # /api/v1/agent-tasks/{tid}/approvals/{apid}/approve
                if len(parts) == 7 and parts[6] == "approve":
                    tid, apid = parts[3], parts[5]
                    ap = state.approvals.get(apid)
                    if body.get("expectedPayloadHash") and body["expectedPayloadHash"] != ap["payload_hash"]:
                        return self._send(200, {"ok": False, "status": "payload_mismatch"})
                    ap["status"] = "APPROVED"
                    state.tasks[tid]["status"] = "queued"
                    return self._send(200, {"ok": True, "status": "approved", "task_status": "queued"})

                # /api/v1/agent-tasks/{tid}/approvals/{apid}/worker/begin
                if len(parts) == 8 and parts[6] == "worker" and parts[7] == "begin":
                    tid, apid = parts[3], parts[5]
                    ap = state.approvals.get(apid)
                    t = state.tasks.get(tid)
                    if not t or t["worker_id"] != body.get("workerId") or t["status"] != "running":
                        return self._send(200, {"ok": False, "status": "lease_not_owned"})
                    if ap["status"] == "EXECUTED":
                        return self._send(200, {"ok": False, "status": "already_executed"})
                    if ap["status"] == "OUTCOME_UNKNOWN":
                        return self._send(200, {"ok": False, "status": "outcome_unknown"})
                    if ap["status"] != "APPROVED":
                        return self._send(200, {"ok": False, "status": "missing_approval"})
                    if body.get("payloadHash") != ap["payload_hash"]:
                        return self._send(200, {"ok": False, "status": "payload_mismatch"})
                    ap["status"] = "EXECUTING"
                    ap["execution_state"] = "started"
                    state.actions[f"approval:{apid}"] = "started"
                    return self._send(200, {"ok": True, "status": "execution_authorized", "approval": ap})

                # /api/v1/agent-tasks/{tid}/approvals/{apid}/worker/complete
                if len(parts) == 8 and parts[6] == "worker" and parts[7] == "complete":
                    apid = parts[5]
                    ap = state.approvals.get(apid)
                    outcome = str(body.get("outcome") or "").upper()
                    ap["status"] = outcome
                    ap["execution_state"] = outcome.lower()
                    state.actions[f"approval:{apid}"] = outcome.lower()
                    return self._send(200, {"ok": True, "status": outcome.lower(), "approval": ap})

            return self._send(404, {"ok": False, "status": "not_found"})

    return Handler


class ApprovalGateE2EMockTests(unittest.TestCase):
    def setUp(self):
        self.backend_state = _InMemoryApprovalBackend()
        self.server = ThreadingHTTPServer(("127.0.0.1", 0), _make_handler(self.backend_state))
        self.port = self.server.server_address[1]
        self.thread = threading.Thread(target=self.server.serve_forever, daemon=True)
        self.thread.start()
        self.store = BackendTaskStateStore(base_url=f"http://127.0.0.1:{self.port}", token="synthetic-jwt")

    def tearDown(self):
        self.server.shutdown()
        self.server.server_close()

    def _mock_page(self, *, message_text="Hello mock", visible_after_click=True):
        page = MagicMock()
        page.url = "https://mock.local/chat"
        locator = MagicMock()
        locator.input_value = AsyncMock(side_effect=[message_text, "" if visible_after_click else message_text])
        btn = MagicMock()
        btn.is_disabled = AsyncMock(return_value=False)
        btn.click = AsyncMock()
        page.locator.side_effect = [
            MagicMock(nth=MagicMock(return_value=locator)),
            MagicMock(nth=MagicMock(return_value=btn)),
        ]
        page.wait_for_timeout = AsyncMock()

        async def inspect(_p):
            return {
                "headings": ["MockRecipient"],
                "editables": [{"index": 0, "placeholder": "Message", "aria_label": "Message", "labels": []}],
                "buttons": [{"index": 0, "text": "Send", "disabled": False}],
                "visible_text": "MockRecipient Hello mock" if (btn.click.called and visible_after_click) else "MockRecipient",
            }

        return page, btn, inspect

    def test_end_to_end_prepare_approve_execute_replay_mutation_and_outcome_unknown(self):
        # 1. Start task & claim lease
        started = self.store._request("POST", "", {"goal": "Mock E2E"})
        tid = started["task"]["task_id"]
        claimed = self.store.claim_next_task("w-e2e", 60, workspace_session_id="ws-e2e-mock")
        self.assertEqual(claimed["status"], "claimed")

        # 2. Worker mode without approval_context fails closed before browser DOM
        with (
            patch.dict("os.environ", {"AIFORGE_WORKER_MODE": "1"}, clear=False),
            patch.object(cc, "prepare_message", AsyncMock()) as mock_prep,
        ):
            missing = asyncio.run(cc.send_message("MockRecipient", "Hello mock", "send Hello mock to MockRecipient"))
            self.assertFalse(missing["ok"])
            self.assertEqual(missing["status"], "missing_approval")
            mock_prep.assert_not_called()

        # 3. Prepare approval -> PENDING + waiting_user
        prep = self.store.prepare_approval(
            tid,
            action_type="send_message",
            resource_or_destination="MockRecipient",
            action_preview="Send Hello mock",
            payload={"recipient": "MockRecipient", "message": "Hello mock"},
            idempotency_key="e2e-k1",
        )
        apid = prep["approval"]["approval_id"]
        phash = prep["approval"]["payload_hash"]
        self.assertEqual(self.backend_state.approvals[apid]["status"], "PENDING")
        self.assertEqual(self.backend_state.tasks[tid]["status"], "waiting_user")

        # 4. Approve exact payload -> task queued -> worker reclaims
        app = self.store.approve_request(tid, apid, expected_payload_hash=phash)
        self.assertEqual(app["status"], "approved")
        self.assertEqual(self.store.claim_next_task("w-e2e", 60, workspace_session_id="ws-e2e-mock")["status"], "claimed")

        # 5. Mutated payload is rejected before click
        with (
            patch.dict("os.environ", {"AIFORGE_WORKER_MODE": "1"}, clear=False),
            patch.object(cc, "prepare_message", AsyncMock()) as mock_prep,
        ):
            mutated = asyncio.run(
                cc.send_message(
                    "MockRecipient",
                    "TAMPERED",
                    "",
                    approval_context={"task_store": self.store, "task_id": tid, "approval_id": apid, "worker_id": "w-e2e"},
                )
            )
            self.assertFalse(mutated["ok"])
            self.assertEqual(mutated["status"], "payload_mismatch")
            mock_prep.assert_not_called()

        # 6. Exact payload executes via mock DOM -> EXECUTED
        page, btn, inspect = self._mock_page(visible_after_click=True)
        with (
            patch.dict("os.environ", {"AIFORGE_WORKER_MODE": "1"}, clear=False),
            patch.object(cc, "prepare_message", AsyncMock(return_value={"ok": True})),
            patch.object(cc, "_page_and_guard", AsyncMock(return_value=(page, None))),
            patch.object(cc, "_inspect_dom", side_effect=inspect),
        ):
            sent = asyncio.run(
                cc.send_message(
                    "MockRecipient",
                    "Hello mock",
                    "",
                    approval_context={"task_store": self.store, "task_id": tid, "approval_id": apid, "worker_id": "w-e2e"},
                )
            )
        self.assertTrue(sent["ok"])
        self.assertEqual(sent["status"], "sent_visible")
        btn.click.assert_awaited_once()
        self.assertEqual(self.backend_state.approvals[apid]["status"], "EXECUTED")

        # 7. Replay cannot execute twice
        with patch.dict("os.environ", {"AIFORGE_WORKER_MODE": "1"}, clear=False):
            replay = asyncio.run(
                cc.send_message(
                    "MockRecipient",
                    "Hello mock",
                    "",
                    approval_context={"task_store": self.store, "task_id": tid, "approval_id": apid, "worker_id": "w-e2e"},
                )
            )
        self.assertFalse(replay["ok"])
        self.assertEqual(replay["status"], "already_executed")

        # 8. Unverified send persists OUTCOME_UNKNOWN and blocks retry
        prep2 = self.store.prepare_approval(
            tid,
            action_type="send_message",
            resource_or_destination="MockRecipient",
            action_preview="Send 2",
            payload={"recipient": "MockRecipient", "message": "Hello mock 2"},
            idempotency_key="e2e-k2",
        )
        # Re-seed second approval under a fresh id in our mock helper
        self.backend_state.approvals["ap-e2e-2"] = {
            "approval_id": "ap-e2e-2",
            "task_id": tid,
            "status": "APPROVED",
            "payload_hash": self.backend_state.canonical_hash({"recipient": "MockRecipient", "message": "Hello mock 2"}),
            "idempotency_key": "e2e-k2",
            "execution_state": None,
        }
        self.backend_state.tasks[tid]["status"] = "running"
        page2, _btn2, inspect2 = self._mock_page(message_text="Hello mock 2", visible_after_click=False)
        with (
            patch.dict("os.environ", {"AIFORGE_WORKER_MODE": "1"}, clear=False),
            patch.object(cc, "prepare_message", AsyncMock(return_value={"ok": True})),
            patch.object(cc, "_page_and_guard", AsyncMock(return_value=(page2, None))),
            patch.object(cc, "_inspect_dom", side_effect=inspect2),
        ):
            unverified = asyncio.run(
                cc.send_message(
                    "MockRecipient",
                    "Hello mock 2",
                    "",
                    approval_context={"task_store": self.store, "task_id": tid, "approval_id": "ap-e2e-2", "worker_id": "w-e2e"},
                )
            )
        self.assertFalse(unverified["ok"])
        self.assertEqual(unverified["status"], "send_unverified")
        self.assertEqual(self.backend_state.approvals["ap-e2e-2"]["status"], "OUTCOME_UNKNOWN")

        with patch.dict("os.environ", {"AIFORGE_WORKER_MODE": "1"}, clear=False):
            retry_blocked = asyncio.run(
                cc.send_message(
                    "MockRecipient",
                    "Hello mock 2",
                    "",
                    approval_context={"task_store": self.store, "task_id": tid, "approval_id": "ap-e2e-2", "worker_id": "w-e2e"},
                )
            )
        self.assertFalse(retry_blocked["ok"])
        self.assertEqual(retry_blocked["status"], "outcome_unknown")


if __name__ == "__main__":
    unittest.main()
