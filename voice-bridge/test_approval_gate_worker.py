import asyncio
import unittest
from unittest.mock import AsyncMock, MagicMock, patch

import communication_control as cc
import voice_bridge_v2 as vb
from backend_task_state import BackendTaskStateStore


class ApprovalGateWorkerTests(unittest.TestCase):
    def test_voice_tool_declaration_counts_preserved(self):
        self.assertEqual(len(vb.STANDARD_SESSION_TOOL_DECLARATIONS), 29)
        self.assertEqual(len(vb.WORKER_SESSION_TOOL_DECLARATIONS), 30)
        self.assertEqual(len(vb.CONFIGURED_TOOL_DECLARATIONS), 34)
        self.assertEqual(len(vb.REGISTERED_TOOL_HANDLERS), 34)

    def test_voice_approval_prompt_and_critical_protection(self):
        high_ap = {
            "approval_id": "ap-1",
            "risk_level": "HIGH",
            "action_type": "send_message",
            "resource_or_destination": "Alice",
            "action_preview": "Send invoice #42",
        }
        prompt = vb.format_approval_required_voice_prompt(high_ap)
        self.assertIn("HIGH risk", prompt)
        self.assertIn("send_message", prompt)
        self.assertIn("Alice", prompt)

        self.assertFalse(vb.is_explicit_voice_approval_allowed("maybe later", high_ap))
        self.assertFalse(vb.is_explicit_voice_approval_allowed("do not approve", high_ap))
        self.assertTrue(vb.is_explicit_voice_approval_allowed("approve", high_ap))

        critical_ap = dict(high_ap, risk_level="CRITICAL", action_type="live_order")
        self.assertFalse(vb.is_explicit_voice_approval_allowed("approve", critical_ap))

    def test_backend_task_state_approval_endpoints_and_duplicate_signals(self):
        store = BackendTaskStateStore(base_url="http://127.0.0.1:8081", token="jwt-secret")
        calls = []

        def fake_request(method, path, payload=None):
            calls.append((method, path, payload))
            if path.endswith("/approvals"):
                return {"ok": True, "status": "approval_required", "approval": {"approval_id": "ap-1"}}
            if path.endswith("/approve"):
                return {"ok": True, "status": "approved", "task_status": "queued"}
            if path.endswith("/reject"):
                return {"ok": True, "status": "rejected", "task_status": "cancelled"}
            return {"ok": True}

        with patch.object(store, "_request", side_effect=fake_request):
            prep = store.prepare_approval(
                "task-1",
                action_type="send_message",
                resource_or_destination="Bob",
                action_preview="Hi Bob",
                payload={"recipient": "Bob", "message": "Hi Bob"},
                idempotency_key="k1",
            )
            self.assertTrue(prep["ok"])
            self.assertEqual(prep["status"], "approval_required")

            app_res = store.approve_request("task-1", "ap-1", expected_payload_hash="abc")
            self.assertEqual(app_res["task_status"], "queued")

            rej_res = store.reject_request("task-1", "ap-1", note="no")
            self.assertEqual(rej_res["task_status"], "cancelled")

    def test_worker_mode_and_require_flag_fail_closed_without_browser_interaction(self):
        for env_vars in (
            {"AIFORGE_WORKER_MODE": "1"},
            {"AIFORGE_REQUIRE_BACKEND_APPROVAL": "1"},
        ):
            with (
                patch.dict("os.environ", env_vars, clear=False),
                patch.object(cc, "prepare_message", AsyncMock()) as mock_prepare,
                patch.object(cc, "_page_and_guard", AsyncMock()) as mock_page_guard,
            ):
                res = asyncio.run(cc.send_message("Alice", "Hello", "send Hello to Alice"))
                self.assertFalse(res["ok"])
                self.assertEqual(res["status"], "missing_approval")
                mock_prepare.assert_not_called()
                mock_page_guard.assert_not_called()

    def test_worker_mode_blocks_rejected_expired_mutated_and_lease_lost_without_clicks(self):
        for denied_status in ("approval_rejected", "approval_expired", "payload_mismatch", "lease_not_owned"):
            mock_store = MagicMock()
            mock_store.begin_approved_execution.return_value = {
                "ok": False,
                "status": denied_status,
                "message": f"Denied: {denied_status}",
            }
            with (
                patch.dict("os.environ", {"AIFORGE_WORKER_MODE": "1"}, clear=False),
                patch.object(cc, "prepare_message", AsyncMock()) as mock_prepare,
                patch.object(cc, "_page_and_guard", AsyncMock()) as mock_page_guard,
            ):
                res = asyncio.run(
                    cc.send_message(
                        "Alice",
                        "Hello",
                        "",
                        approval_context={
                            "task_store": mock_store,
                            "task_id": "t1",
                            "approval_id": "ap1",
                            "worker_id": "worker-1",
                        },
                    )
                )
                self.assertFalse(res["ok"])
                self.assertEqual(res["status"], denied_status)
                mock_prepare.assert_not_called()
                mock_page_guard.assert_not_called()

    def test_worker_mode_valid_approved_context_sends_and_marks_executed(self):
        mock_store = MagicMock()
        mock_store.begin_approved_execution.return_value = {"ok": True, "status": "execution_authorized"}

        fake_page = MagicMock()
        fake_page.url = "https://web.whatsapp.com/"
        fake_locator = MagicMock()
        fake_locator.input_value = AsyncMock(side_effect=["Hello", ""])
        fake_btn_locator = MagicMock()
        fake_btn_locator.is_disabled = AsyncMock(return_value=False)
        fake_btn_locator.click = AsyncMock()
        fake_page.locator.side_effect = [
            MagicMock(nth=MagicMock(return_value=fake_locator)),
            MagicMock(nth=MagicMock(return_value=fake_btn_locator)),
        ]
        fake_page.wait_for_timeout = AsyncMock()

        async def fake_inspect(_page):
            if fake_btn_locator.click.called:
                return {
                    "headings": ["Alice"],
                    "editables": [{"index": 0, "placeholder": "Message", "aria_label": "Message", "labels": []}],
                    "buttons": [{"index": 0, "text": "Send", "disabled": False}],
                    "visible_text": "Alice Hello",
                }
            return {
                "headings": ["Alice"],
                "editables": [{"index": 0, "placeholder": "Message", "aria_label": "Message", "labels": []}],
                "buttons": [{"index": 0, "text": "Send", "disabled": False}],
                "visible_text": "Alice",
            }

        with (
            patch.dict("os.environ", {"AIFORGE_WORKER_MODE": "1"}, clear=False),
            patch.object(cc, "prepare_message", AsyncMock(return_value={"ok": True})),
            patch.object(cc, "_page_and_guard", AsyncMock(return_value=(fake_page, None))),
            patch.object(cc, "_inspect_dom", side_effect=fake_inspect),
        ):
            res = asyncio.run(
                cc.send_message(
                    "Alice",
                    "Hello",
                    "",
                    approval_context={
                        "task_store": mock_store,
                        "task_id": "t1",
                        "approval_id": "ap1",
                        "worker_id": "worker-1",
                    },
                )
            )

        self.assertTrue(res["ok"])
        self.assertEqual(res["status"], "sent_visible")
        fake_btn_locator.click.assert_awaited_once()
        mock_store.complete_approved_execution.assert_called_once_with(
            "t1", "ap1", worker_id="worker-1", outcome="EXECUTED", detail="sent_visible"
        )

    def test_legacy_local_user_transcript_send_preserved_when_worker_mode_disabled(self):
        fake_page = MagicMock()
        fake_page.url = "https://web.whatsapp.com/"
        fake_locator = MagicMock()
        fake_locator.input_value = AsyncMock(side_effect=["Hello", ""])
        fake_btn_locator = MagicMock()
        fake_btn_locator.is_disabled = AsyncMock(return_value=False)
        fake_btn_locator.click = AsyncMock()
        fake_page.locator.side_effect = [
            MagicMock(nth=MagicMock(return_value=fake_locator)),
            MagicMock(nth=MagicMock(return_value=fake_btn_locator)),
        ]
        fake_page.wait_for_timeout = AsyncMock()

        async def fake_inspect(_page):
            if fake_btn_locator.click.called:
                return {
                    "headings": ["Alice"],
                    "editables": [{"index": 0, "placeholder": "Message", "aria_label": "Message", "labels": []}],
                    "buttons": [{"index": 0, "text": "Send", "disabled": False}],
                    "visible_text": "Alice Hello",
                }
            return {
                "headings": ["Alice"],
                "editables": [{"index": 0, "placeholder": "Message", "aria_label": "Message", "labels": []}],
                "buttons": [{"index": 0, "text": "Send", "disabled": False}],
                "visible_text": "Alice",
            }

        with (
            patch.dict("os.environ", {"AIFORGE_WORKER_MODE": "0", "AIFORGE_REQUIRE_BACKEND_APPROVAL": "0"}, clear=False),
            patch.object(cc, "prepare_message", AsyncMock(return_value={"ok": True})),
            patch.object(cc, "_page_and_guard", AsyncMock(return_value=(fake_page, None))),
            patch.object(cc, "_inspect_dom", side_effect=fake_inspect),
        ):
            res = asyncio.run(cc.send_message("Alice", "Hello", "send Hello to Alice"))

        self.assertTrue(res["ok"])
        self.assertEqual(res["status"], "sent_visible")

    def test_worker_mode_outcome_unknown_recorded_on_unverified_send(self):
        mock_store = MagicMock()
        mock_store.begin_approved_execution.return_value = {"ok": True, "status": "execution_authorized"}
        fake_page = MagicMock()
        fake_page.url = "https://web.whatsapp.com/"
        fake_locator = MagicMock()
        fake_locator.input_value = AsyncMock(return_value="Hello")
        fake_btn_locator = MagicMock()
        fake_btn_locator.is_disabled = AsyncMock(return_value=False)
        fake_btn_locator.click = AsyncMock()
        fake_page.locator.side_effect = [
            MagicMock(nth=MagicMock(return_value=fake_locator)),
            MagicMock(nth=MagicMock(return_value=fake_btn_locator)),
        ]
        fake_page.wait_for_timeout = AsyncMock()

        async def fake_inspect(_page):
            return {
                "headings": ["Alice"],
                "editables": [{"index": 0, "placeholder": "Message", "aria_label": "Message", "labels": []}],
                "buttons": [{"index": 0, "text": "Send", "disabled": False}],
                "visible_text": "nothing matching",
            }

        with (
            patch.dict("os.environ", {"AIFORGE_WORKER_MODE": "1"}, clear=False),
            patch.object(cc, "prepare_message", AsyncMock(return_value={"ok": True})),
            patch.object(cc, "_page_and_guard", AsyncMock(return_value=(fake_page, None))),
            patch.object(cc, "_inspect_dom", side_effect=fake_inspect),
        ):
            res_unknown = asyncio.run(
                cc.send_message(
                    "Alice",
                    "Hello",
                    "",
                    approval_context={
                        "task_store": mock_store,
                        "task_id": "t1",
                        "approval_id": "ap1",
                        "worker_id": "worker-1",
                    },
                )
            )
        self.assertFalse(res_unknown["ok"])
        self.assertEqual(res_unknown["status"], "send_unverified")
        mock_store.complete_approved_execution.assert_called_once_with(
            "t1", "ap1", worker_id="worker-1", outcome="OUTCOME_UNKNOWN", detail="send_unverified"
        )


if __name__ == "__main__":
    unittest.main()
