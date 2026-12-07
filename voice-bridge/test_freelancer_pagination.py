from __future__ import annotations

import asyncio
import sys
import unittest
from pathlib import Path
from unittest import mock

VOICE_BRIDGE_DIR = Path(__file__).resolve().parent
if str(VOICE_BRIDGE_DIR) not in sys.path:
    sys.path.insert(0, str(VOICE_BRIDGE_DIR))

import browser_pagination as bp


class FreelancerPaginationTests(unittest.TestCase):
    def test_pagination_discovery_numbered_and_explicit_next(self):
        # Freelancer.com style numbered pagination buttons on page 1 (with ?page=1 or default 1)
        elements_numbered = [
            {"category": "button", "role": "button", "label": "Bookmark", "inPagination": False},
            {"category": "pagination", "role": "button", "label": "1", "ariaCurrent": "page", "disabled": False, "inPagination": True},
            {"category": "pagination", "role": "button", "label": "2", "disabled": False, "inPagination": True},
            {"category": "pagination", "role": "button", "label": "3", "disabled": False, "inPagination": True},
        ]
        res = bp.discover_pagination_controls(
            elements_numbered,
            current_url="https://www.freelancer.com/search/projects?q=react",
        )
        self.assertTrue(res["hasNext"])
        self.assertEqual(res["reason"], "numbered_next_page_found")
        self.assertEqual(res["currentPage"], 1)
        self.assertEqual(res["nextControl"]["label"], "2")

        # Explicit Next link with href and rel=next
        elements_explicit = [
            {"category": "pagination", "role": "link", "label": "Next", "href": "?q=react&page=2", "rel": "next", "disabled": False, "inPagination": True},
        ]
        res2 = bp.discover_pagination_controls(
            elements_explicit,
            current_url="https://www.freelancer.com/search/projects?q=react&page=1",
        )
        self.assertTrue(res2["hasNext"])
        self.assertEqual(res2["reason"], "next_control_found")
        self.assertEqual(res2["nextControl"]["label"], "Next")
        self.assertEqual(res2["nextControl"]["href"], "?q=react&page=2")

    def test_page_1_to_page_2_navigation_and_verification(self):
        calls = []

        def fake_browser(browser, operation, args, **kwargs):
            calls.append((browser, operation, args, kwargs))
            if operation == "DISCOVER_UI":
                return {
                    "ok": True,
                    "url": "https://www.freelancer.com/search/projects?q=react&page=1",
                    "elements": [
                        {"category": "pagination", "role": "button", "label": "1", "ariaCurrent": "page", "disabled": False, "inPagination": True},
                        {"category": "pagination", "role": "button", "label": "2", "disabled": False, "inPagination": True},
                    ],
                }
            if operation == "CLICK":
                self.assertEqual(args["text"], "2")
                self.assertEqual(args["tabId"], 688382569)
                return {"ok": True, "status": "click_dispatched"}
            if operation == "READ_PAGE_CONTENT":
                return {
                    "ok": True,
                    "url": "https://www.freelancer.com/search/projects?q=react&page=2",
                    "contentHash": "hash-page-2",
                    "unchanged": False,
                }
            raise AssertionError(f"Unexpected operation: {operation}")

        nav = bp.navigate_to_next_page(
            fake_browser,
            browser="chrome",
            tab_id=688382569,
            current_url="https://www.freelancer.com/search/projects?q=react&page=1",
            current_content_hash="hash-page-1",
            task_id="2c9f5a005ce641abab2367ca9c210b01",
        )
        self.assertTrue(nav["ok"])
        self.assertEqual(nav["status"], "paginated_to_next_page")
        self.assertEqual(nav["previousPage"], 1)
        self.assertEqual(nav["currentPage"], 2)
        self.assertTrue(nav["urlChanged"])
        self.assertTrue(nav["pageAdvanced"])
        self.assertTrue(nav["contentChanged"])
        self.assertEqual([c[1] for c in calls], ["DISCOVER_UI", "CLICK", "READ_PAGE_CONTENT"])

    def test_navigation_verification_fails_when_nothing_changes(self):
        def fake_browser(browser, operation, args, **kwargs):
            if operation == "DISCOVER_UI":
                return {
                    "ok": True,
                    "url": "https://www.freelancer.com/search/projects?q=react&page=1",
                    "elements": [
                        {"category": "pagination", "role": "button", "label": "Next", "disabled": False, "inPagination": True},
                    ],
                }
            if operation == "CLICK":
                return {"ok": True, "status": "click_dispatched"}
            if operation == "READ_PAGE_CONTENT":
                return {
                    "ok": True,
                    "url": "https://www.freelancer.com/search/projects?q=react&page=1",
                    "contentHash": "hash-page-1",
                    "unchanged": True,
                }
            return {"ok": False}

        nav = bp.navigate_to_next_page(
            fake_browser,
            tab_id=688382569,
            current_url="https://www.freelancer.com/search/projects?q=react&page=1",
            current_content_hash="hash-page-1",
        )
        self.assertFalse(nav["ok"])
        self.assertEqual(nav["status"], "pagination_not_verified")

    def test_missing_or_disabled_next_button_reports_limitation(self):
        # Disabled Next button
        disabled_res = bp.discover_pagination_controls(
            [
                {"category": "pagination", "role": "button", "label": "Next", "ariaDisabled": "true", "disabled": True, "inPagination": True},
            ],
            current_url="https://www.freelancer.com/search/projects?q=react&page=5",
        )
        self.assertFalse(disabled_res["hasNext"])
        self.assertEqual(disabled_res["reason"], "next_control_disabled")

        # Missing pagination controls via navigate_to_next_page
        nav = bp.navigate_to_next_page(
            lambda *a, **kw: {"ok": True, "url": "https://www.freelancer.com/search/projects?q=react", "elements": []},
            tab_id=688382569,
        )
        self.assertFalse(nav["ok"])
        self.assertEqual(nav["status"], "pagination_unavailable")
        self.assertIn("Pagination unavailable", nav["limitation"])

    def test_deduplicate_projects_across_pages_preserving_original_urls(self):
        page1 = [
            {"title": "React Dashboard", "url": "https://www.freelancer.com/projects/react/react-dashboard?ref=p1", "budget": "$500", "skills": ["React"]},
            {"title": "Next.js Store", "url": "https://www.freelancer.com/projects/nextjs/nextjs-store", "budget": "$800", "skills": ["Next.js"]},
        ]
        page2 = [
            {"title": "React Dashboard", "url": "https://www.freelancer.com/projects/react/react-dashboard/?ref=p2", "budget": "$500", "skills": ["React"]},
            {"title": "TypeScript API", "url": "https://www.freelancer.com/projects/typescript/ts-api", "budget": "$400", "skills": ["TypeScript"]},
            {"title": "Node Microservice", "url": "https://www.freelancer.com/projects/node/node-ms", "budget": "$600", "skills": ["Node.js"]},
            {"title": "UI Polish", "url": "https://www.freelancer.com/projects/ui/ui-polish", "budget": "$300", "skills": ["CSS"]},
        ]
        guard = bp.PaginationLoopGuard()
        self.assertEqual(guard.target_project_count, 5)
        added1 = guard.add_projects(page1, source_page=1)
        self.assertEqual(len(added1), 2)
        added2 = guard.add_projects(page2, source_page=2)
        self.assertEqual(len(added2), 3)
        self.assertEqual(
            guard.collected_projects[0]["url"],
            "https://www.freelancer.com/projects/react/react-dashboard?ref=p1",
        )
        stop, reason = guard.should_stop_collecting()
        self.assertTrue(stop)
        self.assertEqual(reason, "enough_suitable_projects")

    def test_structured_results_and_quality_ranking_do_not_fabricate_missing_data(self):
        incomplete = bp.normalize_project_record(
            {"title": "Mystery Gig", "url": "https://www.freelancer.com/projects/x/mystery"},
            source_page=1,
        )
        self.assertFalse(incomplete["verified"])
        self.assertEqual(incomplete["verificationStatus"], "unverified_incomplete")
        self.assertIsNone(incomplete["budget"])
        self.assertIsNone(incomplete["clientInfo"])
        self.assertIn("budget", incomplete["missingFields"])

        verified_match = bp.normalize_project_record(
            {
                "title": "Senior React + TypeScript Frontend",
                "url": "https://www.freelancer.com/projects/react/senior-fe",
                "budget": "$1200 USD",
                "skills": ["React", "TypeScript"],
                "clientInfo": {"paymentVerified": True, "rating": 4.9},
            },
            source_page=2,
        )
        self.assertTrue(verified_match["verified"])
        ranked = bp.score_and_rank_projects(
            [incomplete, verified_match],
            desired_skills=["React", "TypeScript"],
            required_keywords=["frontend"],
        )
        self.assertEqual(ranked[0]["url"], "https://www.freelancer.com/projects/react/senior-fe")
        self.assertGreater(ranked[0]["ranking"]["score"], ranked[1]["ranking"]["score"])
        self.assertFalse(ranked[1]["ranking"]["verified"])

    def test_self_recovery_stale_click_and_captcha_waiting_user(self):
        attempts = {"discover": 0, "click": 0}

        def stale_then_ok(browser, operation, args, **kwargs):
            if operation == "DISCOVER_UI":
                attempts["discover"] += 1
                return {
                    "ok": True,
                    "url": "https://www.freelancer.com/search/projects?q=react&page=1",
                    "elements": [
                        {"category": "pagination", "role": "button", "label": "Next", "disabled": False, "inPagination": True},
                    ],
                }
            if operation == "CLICK":
                attempts["click"] += 1
                if attempts["click"] == 1:
                    return {"ok": False, "status": "click_target_not_found"}
                return {"ok": True, "status": "click_dispatched"}
            if operation == "READ_PAGE_CONTENT":
                return {
                    "ok": True,
                    "url": "https://www.freelancer.com/search/projects?q=react&page=2",
                    "contentHash": "p2-hash",
                    "unchanged": False,
                }
            return {"ok": False}

        recovered = bp.navigate_to_next_page(stale_then_ok, tab_id=101, max_retries=1)
        self.assertTrue(recovered["ok"])
        self.assertEqual(attempts["discover"], 2)
        self.assertEqual(attempts["click"], 2)

        captcha_res = bp.navigate_to_next_page(
            lambda *a, **kw: {"ok": True, "captchaDetected": True, "url": "https://www.freelancer.com/"},
            tab_id=101,
        )
        self.assertFalse(captcha_res["ok"])
        self.assertEqual(captcha_res["status"], "waiting_user_verification")
        self.assertTrue(captcha_res["captchaDetected"])

    def test_task_completion_consistency_requires_backend_confirmation_and_blocks_post_terminal_heartbeat(self):
        import backend_task_state as bts
        import voice_bridge_v2 as vb
        from types import SimpleNamespace

        store = bts.BackendTaskStateStore(token="jwt-test")
        with mock.patch.object(store, "_request") as mocked_req:
            mocked_req.return_value = {"ok": True, "status": "completed", "task_id": "t-1"}
            fin = store.worker_finish_task("t-1", "w-1", "completed")
            self.assertTrue(fin["ok"])
            hb = store.worker_heartbeat("t-1", "w-1", 60)
            self.assertFalse(hb["ok"])
            self.assertEqual(hb["status"], "task_already_terminal")
            self.assertEqual(mocked_req.call_count, 1)

        # Unconfirmed backend finish must NOT set task_finished
        ctx = vb.WorkerRuntimeContext(
            task_id="t-unconfirmed",
            worker_id="w-1",
            goal="Search Freelancer",
            verification_evidence="Verified 5 results",
        )
        token = vb.WORKER_RUNTIME_CONTEXT.set(ctx)
        try:
            session = mock.MagicMock()
            session.is_worker_session = True
            session.session_type = "worker"
            session.send_tool_response = mock.AsyncMock()
            msg = SimpleNamespace(
                tool_call=SimpleNamespace(
                    function_calls=[
                        SimpleNamespace(
                            id="c-fin",
                            name="worker_complete_task",
                            args={"verification_note": "Collected 5 projects"},
                        )
                    ]
                )
            )
            fake_store = mock.MagicMock()
            fake_store.worker_save_checkpoint.return_value = {"ok": True}
            fake_store.worker_finish_task.return_value = {"ok": False, "status": "lease_not_owned"}
            import os
            with mock.patch.dict(os.environ, {"AIFORGE_WORKER_MODE": "1"}), mock.patch.object(vb, "TASK_STATE", fake_store):
                asyncio.run(vb.handle_live_tool_calls(session, msg))
            self.assertFalse(ctx.task_finished.is_set())
            resp = session.send_tool_response.call_args_list[-1].kwargs["function_responses"][0].response
            self.assertFalse(resp["ok"])
            self.assertEqual(resp["status"], "lease_not_owned")
        finally:
            vb.WORKER_RUNTIME_CONTEXT.reset(token)

    def test_scroll_limit_and_loop_prevention(self):
        guard = bp.PaginationLoopGuard(max_scrolls_per_page=3, max_no_move_scrolls=2)
        r1 = guard.record_scroll({"ok": True, "atBottom": False, "moved": True})
        self.assertTrue(r1["continueScrolling"])
        r2 = guard.record_scroll({"ok": True, "atBottom": True, "moved": True})
        self.assertFalse(r2["continueScrolling"])
        self.assertEqual(r2["reason"], "reached_page_bottom")

        # Subsequent scroll is blocked until page reset
        can, reason = guard.can_scroll()
        self.assertFalse(can)
        self.assertEqual(reason, "reached_page_bottom")

        guard.reset_for_new_page()
        can2, _ = guard.can_scroll()
        self.assertTrue(can2)

        # Max scroll limit guard
        guard2 = bp.PaginationLoopGuard(max_scrolls_per_page=2)
        guard2.record_scroll({"ok": True, "atBottom": False, "moved": True})
        r_limit = guard2.record_scroll({"ok": True, "atBottom": False, "moved": True})
        self.assertFalse(r_limit["continueScrolling"])
        self.assertEqual(r_limit["reason"], "scroll_limit_reached")

    def test_worker_scroll_guard_blocks_infinite_scroll_in_voice_bridge(self):
        import voice_bridge_v2 as vb

        ctx = vb.WorkerRuntimeContext(
            task_id="task-scroll-1",
            worker_id="worker-1",
            goal="Find react projects",
        )
        token = vb.WORKER_RUNTIME_CONTEXT.set(ctx)
        try:
            session = mock.MagicMock()
            session.is_worker_session = True
            session.session_type = "worker"
            session.send_tool_response = mock.AsyncMock()
            from types import SimpleNamespace
            msg1 = SimpleNamespace(
                tool_call=SimpleNamespace(
                    function_calls=[
                        SimpleNamespace(
                            id="c1",
                            name="control_connected_browser",
                            args={"browser": "Chrome", "operation": "SCROLL", "args": {"tabId": 101, "amount": 500}},
                        )
                    ]
                )
            )
            with mock.patch.object(
                vb,
                "run_worker_desktop_action",
                new=mock.AsyncMock(return_value={"ok": True, "status": "scroll_dispatched", "atBottom": True, "moved": True}),
            ) as mocked_run, mock.patch("presence_monitor.detect_user_presence") as mocked_presence:
                mocked_presence.return_value = mock.MagicMock(state=mock.MagicMock(value="USER_PRESENT"))
                asyncio.run(vb.handle_live_tool_calls(session, msg1))
                self.assertEqual(mocked_run.call_count, 1)

                # Second SCROLL after atBottom=True must be blocked without calling browser again
                msg2 = SimpleNamespace(
                    tool_call=SimpleNamespace(
                        function_calls=[
                            SimpleNamespace(
                                id="c2",
                                name="control_connected_browser",
                                args={"browser": "Chrome", "operation": "SCROLL", "args": {"tabId": 101, "amount": 500}},
                            )
                        ]
                    )
                )
                asyncio.run(vb.handle_live_tool_calls(session, msg2))
                self.assertEqual(mocked_run.call_count, 1)
                last_resp = session.send_tool_response.call_args_list[-1].kwargs["function_responses"][0].response
                self.assertFalse(last_resp["ok"])
                self.assertEqual(last_resp["status"], "scroll_limit_reached")
        finally:
            vb.WORKER_RUNTIME_CONTEXT.reset(token)


class SemanticPaginationAuthorizationTests(unittest.TestCase):
    def setUp(self):
        import threading
        import browser_bridge_manager as bbm

        self.bbm = bbm
        self.threading = threading
        self.manager = bbm.BrowserBridgeManager(lease_ttl_seconds=60.0, discovery_max_age_seconds=60.0)
        self.token = "b" * 40
        self.assertTrue(self.manager.register(self.token, "Chrome")["ok"])

    def _run_cmd(self, responder, fn):
        def _worker():
            cmd = self.manager.next_command(self.token, timeout_seconds=2)
            if cmd is not None:
                self.manager.complete(self.token, cmd["requestId"], responder(cmd))

        t = self.threading.Thread(target=_worker, daemon=True)
        t.start()
        res = fn()
        t.join(timeout=2)
        return res

    def _open_and_discover(self, task_id: str, url: str, elements: list[dict]):
        opened = self._run_cmd(
            lambda cmd: {"ok": True, "status": "tab_opened", "tabId": 501},
            lambda: self.manager.submit("OPEN_TAB", {"url": url}, browser_name="Chrome", task_id=task_id),
        )
        self.assertTrue(opened["ok"])
        disc = self._run_cmd(
            lambda cmd: {"ok": True, "status": "dom_ui_discovered", "url": url, "elements": elements},
            lambda: self.manager.submit(
                "DISCOVER_UI",
                {"tabId": 501, "roleFilter": "pagination", "maxItems": 150},
                browser_name="Chrome",
                task_id=task_id,
            ),
        )
        self.assertTrue(disc["ok"])

    def test_fresh_page_2_and_next_allowed_while_spoofed_generic_click_stripped(self):
        self._open_and_discover(
            "task-p",
            "https://www.freelancer.com/search/projects?q=react&page=1",
            [
                {"category": "pagination", "inPagination": True, "role": "button", "tag": "button", "label": "1", "ariaCurrent": "page", "disabled": False},
                {"category": "pagination", "inPagination": True, "role": "button", "tag": "button", "label": "2", "disabled": False},
                {"category": "pagination", "inPagination": True, "role": "link", "tag": "a", "label": "Next", "href": "/search/projects?q=react&page=2", "disabled": False},
            ],
        )

        seen_args = []
        click2 = self._run_cmd(
            lambda cmd: (seen_args.append(dict(cmd["args"])), {"ok": True, "status": "click_dispatched"})[1],
            lambda: self.manager.submit(
                "CLICK",
                {"tabId": 501, "text": "2", "paginationNavigation": True},
                browser_name="Chrome",
                task_id="task-p",
            ),
        )
        self.assertTrue(click2["ok"])
        self.assertTrue(seen_args[-1].get("paginationApproved"))

        # Re-discover after click (since click invalidates discovery snapshot) and test Next
        self._run_cmd(
            lambda cmd: {
                "ok": True,
                "status": "dom_ui_discovered",
                "url": "https://www.freelancer.com/search/projects?q=react&page=1",
                "elements": [
                    {"category": "pagination", "inPagination": True, "role": "link", "tag": "a", "label": "Next", "href": "/search/projects?q=react&page=2", "disabled": False},
                ],
            },
            lambda: self.manager.submit("DISCOVER_UI", {"tabId": 501}, browser_name="Chrome", task_id="task-p"),
        )
        click_next = self._run_cmd(
            lambda cmd: (seen_args.append(dict(cmd["args"])), {"ok": True, "status": "click_dispatched"})[1],
            lambda: self.manager.submit(
                "CLICK",
                {"tabId": 501, "text": "Next", "paginationNavigation": True},
                browser_name="Chrome",
                task_id="task-p",
            ),
        )
        self.assertTrue(click_next["ok"])
        self.assertTrue(seen_args[-1].get("paginationApproved"))

        # Generic CLICK without paginationNavigation must strip any spoofed paginationApproved
        generic = self._run_cmd(
            lambda cmd: (seen_args.append(dict(cmd["args"])), {"ok": True, "status": "click_dispatched"})[1],
            lambda: self.manager.submit(
                "CLICK",
                {"tabId": 501, "text": "Bid now", "paginationApproved": True},
                browser_name="Chrome",
                task_id="task-p",
            ),
        )
        self.assertTrue(generic["ok"])
        self.assertNotIn("paginationApproved", seen_args[-1])

    def test_rejections_for_disabled_current_arbitrary_stale_cross_origin_and_sensitive(self):
        import time

        self._open_and_discover(
            "task-sec",
            "https://www.freelancer.com/search/projects?q=react&page=2",
            [
                {"category": "pagination", "inPagination": True, "role": "button", "tag": "button", "label": "2", "ariaCurrent": "page", "disabled": False},
                {"category": "pagination", "inPagination": True, "role": "button", "tag": "button", "label": "3", "disabled": True},
                {"category": "button", "inPagination": False, "role": "button", "tag": "button", "label": "4", "disabled": False},
                {"category": "pagination", "inPagination": True, "role": "link", "tag": "a", "label": "5", "href": "https://evil.example/page=5", "disabled": False},
            ],
        )

        # Current page rejected
        r_curr = self.manager.submit("CLICK", {"tabId": 501, "text": "2", "paginationNavigation": True}, browser_name="Chrome", task_id="task-sec")
        self.assertEqual(r_curr["status"], "pagination_already_current_page")

        # Disabled pagination rejected
        r_dis = self.manager.submit("CLICK", {"tabId": 501, "text": "3", "paginationNavigation": True}, browser_name="Chrome", task_id="task-sec")
        self.assertEqual(r_dis["status"], "pagination_disabled")

        # Arbitrary button outside pagination rejected
        r_arb = self.manager.submit("CLICK", {"tabId": 501, "text": "4", "paginationNavigation": True}, browser_name="Chrome", task_id="task-sec")
        self.assertEqual(r_arb["status"], "not_a_pagination_control")

        # Cross-origin pagination link rejected
        r_xorig = self.manager.submit("CLICK", {"tabId": 501, "text": "5", "paginationNavigation": True}, browser_name="Chrome", task_id="task-sec")
        self.assertEqual(r_xorig["status"], "cross_origin_pagination_blocked")

        # Sensitive action (Bid/Apply/Submit/Message) rejected
        for bad_label in ("Bid", "Apply", "Submit", "Message"):
            r_sens = self.manager.submit("CLICK", {"tabId": 501, "text": bad_label, "paginationNavigation": True}, browser_name="Chrome", task_id="task-sec")
            self.assertFalse(r_sens["ok"])

        # Wrong task_id rejected
        r_wrong = self.manager.submit("CLICK", {"tabId": 501, "text": "2", "paginationNavigation": True}, browser_name="Chrome", task_id="other-task")
        self.assertEqual(r_wrong["status"], "tab_locked_by_other_task")

        # Stale discovery rejected
        self.manager._tab_discoveries[501]["discovered_at"] = time.monotonic() - 200.0
        r_stale = self.manager.submit("CLICK", {"tabId": 501, "text": "2", "paginationNavigation": True}, browser_name="Chrome", task_id="task-sec")
        self.assertEqual(r_stale["status"], "stale_pagination_discovery")

        # Expired lease rejected
        self.manager._tab_leases[501].expires_at = time.monotonic() - 1.0
        r_exp = self.manager.submit("CLICK", {"tabId": 501, "text": "2", "paginationNavigation": True}, browser_name="Chrome", task_id="task-sec")
        self.assertEqual(r_exp["status"], "tab_lease_expired")


if __name__ == "__main__":
    unittest.main()
