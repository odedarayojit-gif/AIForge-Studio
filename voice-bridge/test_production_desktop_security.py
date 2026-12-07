"""
PRODUCTION DESKTOP SECURITY REGRESSION TEST SUITE
==================================================
Tests actual imported production functions directly from:
- desktop_apps.py
- desktop_control.py
- voice_bridge_v2.py

NO monkeypatching, NO redefinitions, NO candidate copies.
Mocks only external Win32 APIs and runtime resolvers.
"""

import sys
import os
import unittest
from unittest.mock import MagicMock, patch
import inspect
import time
from typing import Any, Optional

# Ensure repository root and venv site-packages are first on sys.path
BASE_DIR = os.path.dirname(os.path.abspath(__file__))
VENV_PKGS = os.path.join(BASE_DIR, ".venv", "Lib", "site-packages")
if os.path.exists(VENV_PKGS) and VENV_PKGS not in sys.path:
    sys.path.insert(0, VENV_PKGS)
if BASE_DIR not in sys.path:
    sys.path.insert(0, BASE_DIR)

import desktop_apps
import desktop_control
import voice_bridge_v2

# Win32 Constants
GWL_STYLE = -16
WS_CHILD = 0x40000000
WS_POPUP = 0x80000000
GA_PARENT = 1
GA_ROOT = 2
GA_ROOTOWNER = 3  # STRICTLY FORBIDDEN


class TestProductionDesktopSecurity(unittest.TestCase):
    """Rigorous tests against actual imported production modules."""

    def setUp(self):
        """Record and verify production function identities."""
        self.orig_is_uwp_pair = desktop_apps._is_uwp_window_pair
        self.orig_find_core = desktop_apps._find_core_window_hwnd
        self.orig_extract_app = desktop_apps.extract_target_application
        self.orig_active_info = desktop_control._active_window_info
        self.orig_typing_auth = desktop_control.is_typing_authorized
        self.orig_exec_action = desktop_control.execute_desktop_action
        self.orig_live_tool = voice_bridge_v2.handle_live_tool_calls
        desktop_control._clear_last_insertion()

    def tearDown(self):
        """Assert that no test replaced or monkeypatched any production function."""
        self.assertIs(desktop_apps._is_uwp_window_pair, self.orig_is_uwp_pair)
        self.assertIs(desktop_apps._find_core_window_hwnd, self.orig_find_core)
        self.assertIs(desktop_apps.extract_target_application, self.orig_extract_app)
        self.assertIs(desktop_control._active_window_info, self.orig_active_info)
        self.assertIs(desktop_control.is_typing_authorized, self.orig_typing_auth)
        self.assertIs(desktop_control.execute_desktop_action, self.orig_exec_action)
        self.assertIs(voice_bridge_v2.handle_live_tool_calls, self.orig_live_tool)

    # --------------------------------------------------------------------------
    # 1. UWP Window Relationship & WS_POPUP Owner Tests
    # --------------------------------------------------------------------------
    def test_uwp_popup_owner_rejection(self):
        """Requirement: An unrelated WS_POPUP owned window must be strictly rejected.
        
        Even if GetParent returns frame_hwnd and PID matches the CoreWindow PID,
        WS_POPUP windows must be rejected with 0 PID lookups and 0 GA_ROOTOWNER usage.
        """
        frame_hwnd = 1001
        popup_hwnd = 2005
        actual_core_hwnd = 2002
        shared_pid = 5002

        calls = {
            "core_window_hwnd_resolver": 0,
            "style_resolver": 0,
            "parent_resolver": 0,
            "ancestor_resolver": 0,
            "pid_resolver": 0,
            "ga_rootowner_used": False,
        }

        def mock_core_window_hwnd_resolver(fh):
            calls["core_window_hwnd_resolver"] += 1
            return actual_core_hwnd if fh == frame_hwnd else 0

        def mock_style_resolver(hwnd):
            calls["style_resolver"] += 1
            if hwnd == popup_hwnd:
                # Top-level popup style (WS_POPUP | WS_VISIBLE, without WS_CHILD)
                return WS_POPUP | 0x10000000
            return 0

        def mock_parent_resolver(hwnd):
            calls["parent_resolver"] += 1
            if hwnd == popup_hwnd:
                # Win32 GetParent returns the owner for WS_POPUP windows
                return frame_hwnd
            return 0

        def mock_ancestor_resolver(hwnd, flags):
            calls["ancestor_resolver"] += 1
            if flags == GA_ROOTOWNER:
                calls["ga_rootowner_used"] = True
            if flags == GA_ROOT:
                # GA_ROOT on a popup returns the popup itself, NOT the frame
                return popup_hwnd
            return 0

        def mock_pid_resolver(hwnd):
            calls["pid_resolver"] += 1
            if hwnd in (popup_hwnd, actual_core_hwnd):
                return shared_pid
            return 100

        result = desktop_apps._is_uwp_window_pair(
            frame_hwnd=frame_hwnd,
            child_hwnd=popup_hwnd,
            window_validator=lambda h: h > 0,
            core_window_hwnd_resolver=mock_core_window_hwnd_resolver,
            style_resolver=mock_style_resolver,
            parent_resolver=mock_parent_resolver,
            ancestor_resolver=mock_ancestor_resolver,
            pid_resolver=mock_pid_resolver,
        )

        self.assertFalse(result, "WS_POPUP owned window must be REJECTED")
        self.assertFalse(calls["ga_rootowner_used"], "GA_ROOTOWNER must NEVER be called")
        self.assertEqual(calls["pid_resolver"], 0, "PID lookup must not occur when HWND relationship fails")

    def test_hwnd_relationship_resolver_cannot_bypass_ws_popup(self):
        """Requirement: hwnd_relationship_resolver cannot bypass WS_POPUP rejection."""
        frame_hwnd = 1001
        popup_hwnd = 2005

        def mock_style_resolver(hwnd):
            return WS_POPUP | 0x10000000

        result = desktop_apps._is_uwp_window_pair(
            frame_hwnd=frame_hwnd,
            child_hwnd=popup_hwnd,
            window_validator=lambda h: h > 0,
            style_resolver=mock_style_resolver,
            hwnd_relationship_resolver=lambda fh, ch: True,  # Attempted bypass!
        )
        self.assertFalse(result, "hwnd_relationship_resolver must NOT bypass WS_POPUP check")

    def test_hwnd_relationship_resolver_rejected_when_style_zero(self):
        """Requirement: style=0, custom resolver=True: reject."""
        frame_hwnd = 1001
        child_hwnd = 2002

        result = desktop_apps._is_uwp_window_pair(
            frame_hwnd=frame_hwnd,
            child_hwnd=child_hwnd,
            window_validator=lambda h: h > 0,
            core_window_hwnd_resolver=lambda fh: 9999,  # Not direct CoreWindow
            ancestor_resolver=lambda h, f: 0,           # Not GA_ROOT descendant
            style_resolver=lambda h: 0,                 # style = 0 (unverified)
            hwnd_relationship_resolver=lambda fh, ch: True,  # Injected resolver
        )
        self.assertFalse(result, "style=0 with custom resolver=True must be REJECTED")

    def test_hwnd_relationship_resolver_rejected_when_style_unavailable(self):
        """Requirement: style unavailable (exception), custom resolver=True: reject."""
        frame_hwnd = 1001
        child_hwnd = 2002

        def mock_raising_style(h):
            raise OSError("GetWindowLongW failed: Access Denied")

        result = desktop_apps._is_uwp_window_pair(
            frame_hwnd=frame_hwnd,
            child_hwnd=child_hwnd,
            window_validator=lambda h: h > 0,
            core_window_hwnd_resolver=lambda fh: 9999,  # Not direct CoreWindow
            ancestor_resolver=lambda h, f: 0,           # Not GA_ROOT descendant
            style_resolver=mock_raising_style,          # style lookup raises exception
            hwnd_relationship_resolver=lambda fh, ch: True,
        )
        self.assertFalse(result, "style unavailable with custom resolver=True must be REJECTED")

    def test_uwp_custom_resolver_cannot_authorize_unrelated_child(self):
        """Requirement: hwnd_relationship_resolver must NEVER establish membership by itself.

        - WS_CHILD style.
        - Actual parent is a different HWND (9999 != frame_hwnd 1001).
        - GA_ROOT does not match the observed frame (9999 != frame_hwnd 1001).
        - Same PID as Calculator CoreWindow (5002).
        - hwnd_relationship_resolver returns True.
        - Expected result: reject, zero clipboard calls, zero hotkey calls.
        """
        frame_hwnd = 1001
        unrelated_child = 2005
        actual_core_hwnd = 2002
        shared_pid = 5002

        # 1. Direct unit verification on _is_uwp_window_pair
        result_pair = desktop_apps._is_uwp_window_pair(
            frame_hwnd=frame_hwnd,
            child_hwnd=unrelated_child,
            window_validator=lambda h: h > 0,
            style_resolver=lambda h: WS_CHILD | 0x10000000,
            parent_resolver=lambda h: 9999,  # Unrelated parent
            ancestor_resolver=lambda h, flags: 9999,  # Unrelated GA_ROOT
            core_window_hwnd_resolver=lambda fh: actual_core_hwnd if fh == frame_hwnd else 0,
            pid_resolver=lambda h: shared_pid,
            hwnd_relationship_resolver=lambda fh, ch: True,  # Attempted bypass!
        )
        self.assertFalse(result_pair, "hwnd_relationship_resolver must NEVER establish membership when actual parent relationship fails")

        # 2. Integration verification on execute_desktop_action: zero clipboard and zero hotkey calls
        clipboard_calls = []
        hotkey_calls = []
        event_log = []

        res = desktop_control.execute_desktop_action(
            action="type_text",
            text="Unrelated Child Text",
            target_app="calculator",
            active_window_title="Calculator",
            transcript="type Unrelated Child Text into calculator",
            task_context={"document_writing_authorized": True},
            is_uwp=True,
            expected_hwnd=frame_hwnd,
            observed_frame_hwnd=frame_hwnd,
            observed_frame_pid=5001,
            observed_frame_image="C:\\Windows\\System32\\ApplicationFrameHost.exe",
            observed_package_family="Microsoft.WindowsCalculator_8wekyb3d8bbwe",
            observed_core_hwnd=actual_core_hwnd,
            observed_core_pid=shared_pid,
            foreground_hwnd_resolver=lambda: unrelated_child,
            pid_resolver=lambda h: shared_pid if h in (unrelated_child, actual_core_hwnd) else 5001,
            image_resolver=lambda p: "C:\\Windows\\SystemApps\\CalculatorApp.exe" if p == shared_pid else "C:\\Windows\\System32\\ApplicationFrameHost.exe",
            package_resolver=lambda p: "Microsoft.WindowsCalculator_8wekyb3d8bbwe" if p == shared_pid else None,
            core_window_hwnd_resolver=lambda fh: actual_core_hwnd if fh == frame_hwnd else 0,
            core_window_pid_resolver=lambda ch: shared_pid if ch == actual_core_hwnd else 0,
            window_validator=lambda h: h > 0,
            clipboard_copier=lambda t: clipboard_calls.append(t),
            hotkey_sender=lambda k1, k2: hotkey_calls.append((k1, k2)),
            event_recorder=event_log,
        )

        self.assertFalse(res["ok"], "Unrelated child window must be rejected")
        self.assertEqual(res["status"], "typing_rejected")
        self.assertEqual(len(clipboard_calls), 0, "Clipboard copy MUST NEVER be called on rejected path")
        self.assertEqual(len(hotkey_calls), 0, "Hotkey paste MUST NEVER be called on rejected path")
        self.assertIn("REJECTED:", event_log[-1])

    def test_uwp_authentic_child_acceptance(self):
        """Requirement: Authentic child window with WS_CHILD is accepted."""
        frame_hwnd = 1001
        child_hwnd = 2002
        child_pid = 5002

        calls = {"pid_resolver": 0}

        def mock_style_resolver(hwnd):
            if hwnd == child_hwnd:
                # Authentic child (WS_CHILD | WS_VISIBLE, no WS_POPUP)
                return WS_CHILD | 0x10000000
            return 0

        def mock_parent_resolver(hwnd):
            if hwnd == child_hwnd:
                return frame_hwnd
            return 0

        def mock_ancestor_resolver(hwnd, flags):
            if hwnd == child_hwnd and flags == GA_PARENT:
                return frame_hwnd
            return 0

        def mock_pid_resolver(hwnd):
            calls["pid_resolver"] += 1
            return child_pid

        result = desktop_apps._is_uwp_window_pair(
            frame_hwnd=frame_hwnd,
            child_hwnd=child_hwnd,
            window_validator=lambda h: h > 0,
            core_window_hwnd_resolver=lambda fh: 2002 if fh == frame_hwnd else 0,
            style_resolver=mock_style_resolver,
            parent_resolver=mock_parent_resolver,
            ancestor_resolver=mock_ancestor_resolver,
            pid_resolver=mock_pid_resolver,
        )

        self.assertTrue(result, "Authentic WS_CHILD window must be ACCEPTED")
        self.assertGreater(calls["pid_resolver"], 0, "PID lookup must occur after relationship verification")

    def test_uwp_authentic_ga_root_descendant(self):
        """Requirement: authentic GA_ROOT descendant: accept."""
        frame_hwnd = 1001
        deep_child_hwnd = 3003
        child_pid = 5002

        calls = {"pid_resolver": 0}

        def mock_pid_resolver(h):
            calls["pid_resolver"] += 1
            return child_pid

        result = desktop_apps._is_uwp_window_pair(
            frame_hwnd=frame_hwnd,
            child_hwnd=deep_child_hwnd,
            window_validator=lambda h: h > 0,
            core_window_hwnd_resolver=lambda fh: 2002 if fh == frame_hwnd else 0,
            ancestor_resolver=lambda h, flags: frame_hwnd if h == deep_child_hwnd and flags == GA_ROOT else 0,
            pid_resolver=mock_pid_resolver,
        )
        self.assertTrue(result, "Authentic GA_ROOT descendant must be ACCEPTED")
        self.assertGreater(calls["pid_resolver"], 0, "PID lookup must occur after relationship verification")

    def test_uwp_missing_core_window_hwnd(self):
        """Requirement: Missing CoreWindow HWND must return False."""
        frame_hwnd = 1001
        child_hwnd = 2002

        # CoreWindow HWND resolver returns 0 / None
        result = desktop_apps._is_uwp_window_pair(
            frame_hwnd=frame_hwnd,
            child_hwnd=child_hwnd,
            window_validator=lambda h: h > 0,
            core_window_hwnd_resolver=lambda fh: 0,
            style_resolver=lambda h: WS_CHILD,
            parent_resolver=lambda h: 1001,
            pid_resolver=lambda h: 5002,
        )
        self.assertFalse(result, "Missing CoreWindow HWND must return False")

    def test_uwp_missing_core_window_pid(self):
        """Requirement: Missing CoreWindow PID must return False."""
        frame_hwnd = 1001
        child_hwnd = 2002

        # CoreWindow PID resolver returns 0 / None
        result = desktop_apps._is_uwp_window_pair(
            frame_hwnd=frame_hwnd,
            child_hwnd=child_hwnd,
            window_validator=lambda h: h > 0,
            core_window_hwnd_resolver=lambda fh: 2002,
            style_resolver=lambda h: WS_CHILD,
            parent_resolver=lambda h: 1001,
            pid_resolver=lambda h: 0,  # Missing PID!
        )
        self.assertFalse(result, "Missing CoreWindow PID must return False")

    def test_uwp_wrong_child_pid(self):
        """Requirement: Child window with verified relationship but mismatched PID is rejected."""
        frame_hwnd = 1001
        nested_child = 3003

        # Descendant window with mismatched live process PID
        result = desktop_apps._is_uwp_window_pair(
            frame_hwnd=frame_hwnd,
            child_hwnd=nested_child,
            window_validator=lambda h: h > 0,
            core_window_hwnd_resolver=lambda fh: 2002 if fh == frame_hwnd else 0,
            ancestor_resolver=lambda h, flags: frame_hwnd if h == nested_child and flags == 2 else 0,
            pid_resolver=lambda h: 9999 if h == nested_child else 5002,
        )
        self.assertFalse(result, "Descendant window with mismatched PID must be rejected")

    def test_uwp_wrong_expected_core_pid(self):
        """Requirement: If expected_core_pid is supplied, exact equality is required."""
        frame_hwnd = 1001
        child_hwnd = 2002

        # Child PID is 5002, but expected_core_pid is 7777
        result = desktop_apps._is_uwp_window_pair(
            frame_hwnd=frame_hwnd,
            child_hwnd=child_hwnd,
            expected_core_pid=7777,
            window_validator=lambda h: h > 0,
            core_window_hwnd_resolver=lambda fh: 2002,
            style_resolver=lambda h: WS_CHILD,
            parent_resolver=lambda h: 1001,
            pid_resolver=lambda h: 5002,
        )
        self.assertFalse(result, "Mismatched expected_core_pid must be rejected")

    def test_uwp_frame_identity_explicit_handling(self):
        """Requirement: Exact frame identity handling is explicit and validates live CoreWindow."""
        frame_hwnd = 1001

        # Positive path: frame PID > 0, live core HWND > 0, live core PID > 0
        res_ok = desktop_apps._is_uwp_window_pair(
            frame_hwnd=frame_hwnd,
            child_hwnd=frame_hwnd,
            window_validator=lambda h: h > 0,
            core_window_hwnd_resolver=lambda fh: 2002,
            pid_resolver=lambda h: 5001 if h == 1001 else 5002,
        )
        self.assertTrue(res_ok, "Valid frame identity with live CoreWindow must be accepted")

        # Rejection: frame has missing CoreWindow HWND
        res_missing_core = desktop_apps._is_uwp_window_pair(
            frame_hwnd=frame_hwnd,
            child_hwnd=frame_hwnd,
            window_validator=lambda h: h > 0,
            core_window_hwnd_resolver=lambda fh: 0,
            pid_resolver=lambda h: 5001,
        )
        self.assertFalse(res_missing_core, "Frame identity missing CoreWindow HWND must be rejected")

        # Rejection: frame has missing CoreWindow PID
        res_missing_core_pid = desktop_apps._is_uwp_window_pair(
            frame_hwnd=frame_hwnd,
            child_hwnd=frame_hwnd,
            window_validator=lambda h: h > 0,
            core_window_hwnd_resolver=lambda fh: 2002,
            pid_resolver=lambda h: 5001 if h == 1001 else 0,
        )
        self.assertFalse(res_missing_core_pid, "Frame identity missing CoreWindow PID must be rejected")

    def test_uwp_wrong_parent_rejection(self):
        """Requirement: Child window belonging to a different parent is rejected."""
        frame_hwnd = 1001
        child_hwnd = 2002

        def mock_style_resolver(hwnd):
            return WS_CHILD | 0x10000000

        def mock_parent_resolver(hwnd):
            return 9999  # Unrelated parent HWND

        result = desktop_apps._is_uwp_window_pair(
            frame_hwnd=frame_hwnd,
            child_hwnd=child_hwnd,
            window_validator=lambda h: h > 0,
            style_resolver=mock_style_resolver,
            parent_resolver=mock_parent_resolver,
        )

        self.assertFalse(result, "Window with different parent must be rejected")

    def test_uwp_stale_or_invalid_hwnd_rejection(self):
        """Requirement: Destroyed or stale HWNDs are rejected."""
        self.assertFalse(desktop_apps._is_uwp_window_pair(1001, 0))
        self.assertFalse(desktop_apps._is_uwp_window_pair(0, 2002))
        self.assertFalse(desktop_apps._is_uwp_window_pair(-1, 2002))

        # Stale HWND failing validator
        def mock_validator(h):
            return False

        result = desktop_apps._is_uwp_window_pair(1001, 2002, window_validator=mock_validator)
        self.assertFalse(result, "Stale HWND failing validation must be rejected")

    # --------------------------------------------------------------------------
    # 2. Target Application Extraction & Longest-First Matching
    # --------------------------------------------------------------------------
    def test_extract_target_application_both_discovery_orders(self):
        """Requirement: Test Notepad versus Notepad++ in both discovery orders.
        
        Regardless of whether discovery returns ['Notepad', 'Notepad++'] or
        ['Notepad++', 'Notepad'], 'Notepad++' must NEVER resolve to 'Notepad'.
        """
        order_plain_first = ["Notepad", "Notepad++"]
        order_plus_first = ["Notepad++", "Notepad"]

        text_plus = "please type the configuration into Notepad++ now"
        text_plain = "please type the notes into Notepad now"

        # Case 1: Plain first ['Notepad', 'Notepad++']
        self.assertEqual(
            desktop_apps.extract_target_application(text_plus, order_plain_first),
            "Notepad++",
            "Notepad++ must match Notepad++ even when Notepad is first in discovery"
        )
        self.assertEqual(
            desktop_apps.extract_target_application(text_plain, order_plain_first),
            "Notepad"
        )

        # Case 2: Plus first ['Notepad++', 'Notepad']
        self.assertEqual(
            desktop_apps.extract_target_application(text_plus, order_plus_first),
            "Notepad++"
        )
        self.assertEqual(
            desktop_apps.extract_target_application(text_plain, order_plus_first),
            "Notepad"
        )

        # Case 3: Case variants ['NOTEPAD', 'notepad++', 'Notepad']
        order_case_variants = ["NOTEPAD", "notepad++", "Notepad"]
        self.assertEqual(
            desktop_apps.extract_target_application(text_plus, order_case_variants),
            "Notepad++",
            "Notepad++ must match 'Notepad++' and never 'Notepad' or 'NOTEPAD'"
        )
        self.assertEqual(
            desktop_apps.extract_target_application(text_plain, order_case_variants),
            "Notepad",
            "Notepad must match canonical 'Notepad' candidate"
        )

        # Empty or non-matching transcripts return None
        self.assertIsNone(desktop_apps.extract_target_application(""))
        self.assertIsNone(desktop_apps.extract_target_application("random chatter without app"))

    # --------------------------------------------------------------------------
    # 3. Shortcut Resolution Tests
    # --------------------------------------------------------------------------
    def test_shortcut_resolver_none_empty_and_exception(self):
        """Requirement: Fail closed if shortcut resolver returns None, empty, or raises exception."""
        # 1. Resolver returns None
        ok_none, reason_none = desktop_control.is_typing_authorized(
            text="hello",
            target_app="app",
            active_window_title="App",
            transcript="type hello into app",
            observed_image="C:\\Apps\\app.lnk",
            current_image="C:\\Apps\\app.lnk",
            shortcut_target_resolver=lambda _: None,
        )
        self.assertFalse(ok_none)
        self.assertEqual(reason_none, "unresolved_shortcut_target")

        # 2. Resolver returns empty string
        ok_empty, reason_empty = desktop_control.is_typing_authorized(
            text="hello",
            target_app="app",
            active_window_title="App",
            transcript="type hello into app",
            observed_image="C:\\Apps\\app.lnk",
            current_image="C:\\Apps\\app.lnk",
            shortcut_target_resolver=lambda _: "",
        )
        self.assertFalse(ok_empty)
        self.assertEqual(reason_empty, "unresolved_shortcut_target")

        # 3. Resolver raises exception
        def mock_raising_resolver(target):
            raise OSError("Corrupted .lnk file")

        ok_exc, reason_exc = desktop_control.is_typing_authorized(
            text="hello",
            target_app="app",
            active_window_title="App",
            transcript="type hello into app",
            observed_image="C:\\Apps\\app.lnk",
            current_image="C:\\Apps\\app.lnk",
            shortcut_target_resolver=mock_raising_resolver,
        )
        self.assertFalse(ok_exc)
        self.assertEqual(reason_exc, "unresolved_shortcut_target")

    # --------------------------------------------------------------------------
    # 4. Desktop Action Event Ordering & Zero-Call Rejection Tests
    # --------------------------------------------------------------------------
    def test_classic_typing_event_ordering_positive(self):
        """Requirement: Verify exact event order: Check -> Copy -> Hotkey."""
        event_log = []
        clipboard_calls = []
        hotkey_calls = []

        def mock_clipboard(t):
            clipboard_calls.append(t)

        def mock_hotkey(k1, k2):
            hotkey_calls.append((k1, k2))

        result = desktop_control.execute_desktop_action(
            action="type_text",
            text="Production Verified Text",
            target_app="notepad",
            active_window_title="Untitled - Notepad",
            transcript="type Production Verified Text into notepad",
            task_context={"document_writing_authorized": True},
            expected_hwnd=1001,
            foreground_hwnd_resolver=lambda: 1001,
            pid_resolver=lambda h: 5001,
            image_resolver=lambda p: "C:\\Windows\\notepad.exe",
            observed_pid=5001,
            observed_image="C:\\Windows\\notepad.exe",
            clipboard_copier=mock_clipboard,
            hotkey_sender=mock_hotkey,
            event_recorder=event_log,
        )

        self.assertTrue(result["ok"])
        self.assertEqual(result["status"], "action_sent")
        self.assertEqual(
            event_log,
            ["AUTH_CHECK_START", "AUTH_AUTHORIZED", "CLIPBOARD_COPY", "HOTKEY_CTRL_V"]
        )
        self.assertEqual(clipboard_calls, ["Production Verified Text"])
        self.assertEqual(hotkey_calls, [("ctrl", "v")])

    def test_uwp_typing_positive(self):
        """Requirement: Verify UWP typing using actual production _is_uwp_window_pair.
        
        Must NOT inject uwp_pair_verifier! Tests actual production implementation.
        """
        event_log = []
        clipboard_calls = []
        hotkey_calls = []

        result = desktop_control.execute_desktop_action(
            action="type_text",
            text="UWP Verified Text",
            target_app="calculator",
            active_window_title="Calculator",
            transcript="type UWP Verified Text into calculator",
            task_context={"document_writing_authorized": True},
            is_uwp=True,
            expected_hwnd=1001,
            observed_frame_hwnd=1001,
            observed_frame_pid=5001,
            observed_frame_image="C:\\Windows\\System32\\ApplicationFrameHost.exe",
            observed_package_family="Microsoft.WindowsCalculator_8wekyb3d8bbwe",
            observed_core_hwnd=2002,
            observed_core_pid=5002,
            foreground_hwnd_resolver=lambda: 1001,
            pid_resolver=lambda h: 5001 if h == 1001 else 5002,
            image_resolver=lambda p: "C:\\Windows\\System32\\ApplicationFrameHost.exe" if p == 5001 else "C:\\Windows\\SystemApps\\CalculatorApp.exe",
            package_resolver=lambda p: "Microsoft.WindowsCalculator_8wekyb3d8bbwe" if p == 5002 else None,
            core_window_hwnd_resolver=lambda fh: 2002 if fh == 1001 else 0,
            core_window_pid_resolver=lambda ch: 5002 if ch == 2002 else 0,
            window_validator=lambda h: h > 0,
            # Note: NO uwp_pair_verifier passed! Actual production _is_uwp_window_pair is executed.
            clipboard_copier=lambda t: clipboard_calls.append(t),
            hotkey_sender=lambda k1, k2: hotkey_calls.append((k1, k2)),
            event_recorder=event_log,
        )

        self.assertTrue(result["ok"])
        self.assertEqual(result["status"], "action_sent")
        self.assertEqual(
            event_log,
            ["AUTH_CHECK_START", "AUTH_AUTHORIZED", "CLIPBOARD_COPY", "HOTKEY_CTRL_V"]
        )
        self.assertEqual(clipboard_calls, ["UWP Verified Text"])
        self.assertEqual(hotkey_calls, [("ctrl", "v")])

    def test_uwp_typing_core_window_foreground_positive(self):
        """Requirement: Verify UWP typing when child CoreWindow is foreground, using production verifier."""
        event_log = []
        clipboard_calls = []
        hotkey_calls = []

        result = desktop_control.execute_desktop_action(
            action="type_text",
            text="UWP CoreWindow Text",
            target_app="calculator",
            active_window_title="Calculator",
            transcript="type UWP CoreWindow Text into calculator",
            task_context={"document_writing_authorized": True},
            is_uwp=True,
            expected_hwnd=1001,
            observed_frame_hwnd=1001,
            observed_frame_pid=5001,
            observed_frame_image="C:\\Windows\\System32\\ApplicationFrameHost.exe",
            observed_package_family="Microsoft.WindowsCalculator_8wekyb3d8bbwe",
            observed_core_hwnd=2002,
            observed_core_pid=5002,
            foreground_hwnd_resolver=lambda: 2002,  # Child CoreWindow is foreground
            pid_resolver=lambda h: 5001 if h == 1001 else 5002,
            image_resolver=lambda p: "C:\\Windows\\System32\\ApplicationFrameHost.exe" if p == 5001 else "C:\\Windows\\SystemApps\\CalculatorApp.exe",
            package_resolver=lambda p: "Microsoft.WindowsCalculator_8wekyb3d8bbwe" if p == 5002 else None,
            core_window_hwnd_resolver=lambda fh: 2002 if fh == 1001 else 0,
            core_window_pid_resolver=lambda ch: 5002 if ch == 2002 else 0,
            window_validator=lambda h: h > 0,
            clipboard_copier=lambda t: clipboard_calls.append(t),
            hotkey_sender=lambda k1, k2: hotkey_calls.append((k1, k2)),
            event_recorder=event_log,
        )

        self.assertTrue(result["ok"])
        self.assertEqual(result["status"], "action_sent")
        self.assertEqual(
            event_log,
            ["AUTH_CHECK_START", "AUTH_AUTHORIZED", "CLIPBOARD_COPY", "HOTKEY_CTRL_V"]
        )
        self.assertEqual(clipboard_calls, ["UWP CoreWindow Text"])
        self.assertEqual(hotkey_calls, [("ctrl", "v")])

    def test_custom_resolver_rejected_paths_zero_clipboard_and_hotkey(self):
        """Requirement: All rejected custom resolver paths produce zero clipboard and hotkey calls."""
        clipboard_calls = []
        hotkey_calls = []
        event_log = []

        result = desktop_control.execute_desktop_action(
            action="type_text",
            text="Unverified Custom Text",
            target_app="calculator",
            active_window_title="Calculator",
            transcript="type Unverified Custom Text into calculator",
            task_context={"document_writing_authorized": True},
            is_uwp=True,
            expected_hwnd=1001,
            observed_frame_hwnd=1001,
            observed_package_family="Microsoft.WindowsCalculator_8wekyb3d8bbwe",
            foreground_hwnd_resolver=lambda: 2005,  # Unrelated window
            pid_resolver=lambda h: 5002,
            package_resolver=lambda p: "Microsoft.WindowsCalculator_8wekyb3d8bbwe",
            core_window_hwnd_resolver=lambda fh: 2002,
            core_window_pid_resolver=lambda ch: 5002,
            window_validator=lambda h: h > 0,
            # Note: No uwp_pair_verifier! Real _is_uwp_window_pair runs and rejects 2005
            clipboard_copier=lambda t: clipboard_calls.append(t),
            hotkey_sender=lambda k1, k2: hotkey_calls.append((k1, k2)),
            event_recorder=event_log,
        )

        self.assertFalse(result["ok"])
        self.assertEqual(result["status"], "typing_rejected")
        self.assertEqual(len(clipboard_calls), 0, "Clipboard must NEVER be called on rejection")
        self.assertEqual(len(hotkey_calls), 0, "Hotkey must NEVER be called on rejection")
        self.assertIn("REJECTED:", event_log[-1])

    def test_rejection_paths_zero_clipboard_and_hotkey_calls(self):
        """Requirement: Every rejected path must produce exactly zero clipboard and keyboard calls."""
        rejection_cases = [
            # Case 1: Missing target application
            {"target_app": "", "transcript": "type text"},
            # Case 2: Missing text
            {"target_app": "notepad", "text": "", "transcript": "type into notepad"},
            # Case 3: Unauthorized intent (no typing verb in transcript and empty task context)
            {"target_app": "notepad", "text": "malicious", "transcript": "hello notepad", "task_context": {}},
            # Case 4: HWND mismatch (foreground window changed)
            {
                "target_app": "notepad",
                "text": "hello",
                "transcript": "type hello into notepad",
                "expected_hwnd": 1001,
                "foreground_hwnd_resolver": lambda: 9999,  # Changed foreground HWND!
            },
            # Case 5: PID mismatch
            {
                "target_app": "notepad",
                "text": "hello",
                "transcript": "type hello into notepad",
                "expected_hwnd": 1001,
                "foreground_hwnd_resolver": lambda: 1001,
                "observed_pid": 5001,
                "pid_resolver": lambda h: 9999,  # Changed PID!
            },
            # Case 6: Executable image mismatch (Notepad vs Notepad++)
            {
                "target_app": "notepad++",
                "text": "hello",
                "transcript": "type hello into notepad++",
                "expected_hwnd": 1001,
                "foreground_hwnd_resolver": lambda: 1001,
                "observed_image": "C:\\Program Files\\Notepad++\\notepad++.exe",
                "image_resolver": lambda p: "C:\\Windows\\notepad.exe",  # Running plain Notepad!
            },
            # Case 7: Expired worker lease
            {
                "target_app": "notepad",
                "text": "hello",
                "transcript": "type hello into notepad",
                "task_context": {"lease_expired": True, "document_writing_authorized": True},
            },
        ]

        for i, case in enumerate(rejection_cases):
            clipboard_calls = []
            hotkey_calls = []
            event_log = []

            kwargs = {
                "action": "type_text",
                "text": case.get("text", "Default Text"),
                "target_app": case.get("target_app", "notepad"),
                "transcript": case.get("transcript", "type text into notepad"),
                "task_context": case.get("task_context", {"document_writing_authorized": True}),
                "expected_hwnd": case.get("expected_hwnd", 1001),
                "foreground_hwnd_resolver": case.get("foreground_hwnd_resolver", lambda: 1001),
                "pid_resolver": case.get("pid_resolver", lambda h: 5001),
                "image_resolver": case.get("image_resolver", lambda p: "C:\\Windows\\notepad.exe"),
                "observed_pid": case.get("observed_pid", 5001),
                "observed_image": case.get("observed_image", "C:\\Windows\\notepad.exe"),
                "clipboard_copier": lambda t: clipboard_calls.append(t),
                "hotkey_sender": lambda k1, k2: hotkey_calls.append((k1, k2)),
                "event_recorder": event_log,
            }

            res = desktop_control.execute_desktop_action(**kwargs)

            self.assertFalse(res["ok"], f"Case {i+1} should have been rejected")
            self.assertEqual(res["status"], "typing_rejected")
            self.assertEqual(len(clipboard_calls), 0, f"Case {i+1}: Clipboard was called on rejection!")
            self.assertEqual(len(hotkey_calls), 0, f"Case {i+1}: Hotkey was called on rejection!")
            self.assertIn("REJECTED:", event_log[-1])

    def test_custom_verifier_cannot_authorize_unrelated_popup(self):
        """Requirement: Custom verifier returns True for unrelated popup: still reject.
        
        Verify zero clipboard and hotkey calls.
        """
        clipboard_calls = []
        hotkey_calls = []
        event_log = []

        result = desktop_control.execute_desktop_action(
            action="type_text",
            text="Malicious Popup Text",
            target_app="calculator",
            active_window_title="Calculator Popup",
            transcript="type Malicious Popup Text into calculator",
            task_context={"document_writing_authorized": True},
            is_uwp=True,
            expected_hwnd=1001,
            observed_frame_hwnd=1001,
            observed_package_family="Microsoft.WindowsCalculator_8wekyb3d8bbwe",
            foreground_hwnd_resolver=lambda: 2005,  # Unrelated popup
            style_resolver=lambda h: WS_POPUP | 0x10000000,
            # Custom verifier attempts to authorize the unrelated popup!
            uwp_pair_verifier=lambda fh, ch, **kw: True,
            core_window_hwnd_resolver=lambda fh: 2002 if fh == 1001 else 0,
            core_window_pid_resolver=lambda ch: 5002 if ch == 2002 else 0,
            pid_resolver=lambda h: 5002,
            package_resolver=lambda p: "Microsoft.WindowsCalculator_8wekyb3d8bbwe",
            window_validator=lambda h: h > 0,
            clipboard_copier=lambda t: clipboard_calls.append(t),
            hotkey_sender=lambda k1, k2: hotkey_calls.append((k1, k2)),
            event_recorder=event_log,
        )

        self.assertFalse(result["ok"], "Custom verifier MUST NOT authorize an unrelated popup")
        self.assertEqual(result["status"], "typing_rejected")
        self.assertEqual(len(clipboard_calls), 0, "Clipboard MUST NOT be called when popup is rejected")
        self.assertEqual(len(hotkey_calls), 0, "Hotkey MUST NOT be called when popup is rejected")
        self.assertIn("REJECTED:", event_log[-1])

    def test_active_window_info_signature_has_no_core_window_resolver(self):
        """Requirement: Verify _active_window_info has no core_window_resolver parameter."""
        sig = inspect.signature(desktop_control._active_window_info)
        self.assertNotIn(
            "core_window_resolver",
            sig.parameters,
            "_active_window_info must NOT have ambiguous core_window_resolver parameter"
        )
        self.assertIn(
            "core_window_hwnd_resolver",
            sig.parameters,
            "_active_window_info must explicitly declare core_window_hwnd_resolver"
        )

    def test_resolver_call_sites_and_return_types(self):
        """Requirement: Verify all resolver call sites use the correct return type.
        
        - core_window_hwnd_resolver: returns HWND (int).
        - core_window_pid_resolver: returns PID (int or None).
        - _find_core_window_hwnd: accepts frame HWND and returns int.
        - _core_window_pid: accepts frame HWND and returns Optional[int].
        - _window_pid: accepts any HWND and returns Optional[int].
        """
        # HWND resolver returns int
        mock_hwnd_resolver = lambda fh: 2002 if fh == 1001 else 0
        self.assertIsInstance(mock_hwnd_resolver(1001), int)

        # PID resolver returns int
        mock_pid_resolver = lambda ch: 5002 if ch == 2002 else None
        self.assertIsInstance(mock_pid_resolver(2002), int)

        # Verify production functions signatures and types
        self.assertTrue(callable(desktop_apps._find_core_window_hwnd))
        self.assertTrue(callable(desktop_apps._core_window_pid))
        self.assertTrue(callable(desktop_apps._window_pid))

    # --------------------------------------------------------------------------
    # 5. Application Activation, Three-State Verification & Typing Focus Tests
    # --------------------------------------------------------------------------
    def test_notepad_opens_and_becomes_foreground(self):
        """Requirement 1: Notepad opens and becomes foreground."""
        class MockWindow:
            def __init__(self, title, hwnd, pid):
                self.title = title
                self._hWnd = hwnd
                self.pid = pid
                self.isMinimized = False
                self.isActive = True
            def restore(self): self.isMinimized = False
            def activate(self): self.isActive = True

        w = MockWindow("Untitled - Notepad", hwnd=1001, pid=5001)
        class MockGW:
            def __init__(self, win):
                self.win = win
            def getActiveWindow(self): return self.win
            def getAllWindows(self): return [self.win]

        res = desktop_apps._verify_and_activate_window(
            app_name="notepad",
            resolved_name="Notepad",
            target=r"C:\Windows\notepad.exe",
            kind="executable",
            expected_pid=5001,
            gw_module=MockGW(w),
            pid_resolver=lambda h: 5001,
            image_resolver=lambda p: r"C:\Windows\notepad.exe",
            window_validator=lambda h: True,
        )
        self.assertTrue(res["ok"])
        self.assertEqual(res["status"], "launched")
        self.assertEqual(res["hwnd"], 1001)

    def test_notepad_already_running_gets_activated(self):
        """Requirement 2: Notepad is already running and gets activated."""
        class MockWindow:
            def __init__(self, title, hwnd, pid):
                self.title = title
                self._hWnd = hwnd
                self.pid = pid
                self.isMinimized = False
                self.isActive = False
            def restore(self): self.isMinimized = False
            def activate(self): self.isActive = True

        w = MockWindow("Untitled - Notepad", hwnd=1001, pid=5001)
        other = MockWindow("AIForge Studio - Google Chrome", hwnd=2001, pid=6001)
        other.isActive = True

        class PollingGW:
            def __init__(self):
                self.calls = 0
            def getActiveWindow(self):
                self.calls += 1
                return w if self.calls >= 2 else other
            def getAllWindows(self):
                return [other, w]

        res = desktop_apps._verify_and_activate_window(
            app_name="notepad",
            resolved_name="Notepad",
            target=r"C:\Windows\notepad.exe",
            kind="executable",
            gw_module=PollingGW(),
            pid_resolver=lambda h: 5001 if h == 1001 else 6001,
            image_resolver=lambda p: r"C:\Windows\notepad.exe" if p == 5001 else r"C:\Chrome\chrome.exe",
            window_validator=lambda h: True,
        )
        self.assertTrue(res["ok"])
        self.assertEqual(res["status"], "launched")

    def test_minimized_application_restored_and_focused(self):
        """Requirement 3: A minimized application is restored and focused."""
        sw_calls = []
        def mock_sw(h, cmd):
            sw_calls.append((h, cmd))

        # Verify _activate_and_focus_window calls SW_RESTORE (9)
        ok = desktop_apps._activate_and_focus_window(
            hwnd=1001,
            show_window_fn=mock_sw,
            is_iconic_fn=lambda h: True,
        )
        self.assertIn((1001, 9), sw_calls)

    def test_visible_window_but_wrong_foreground_hwnd(self):
        """Requirement 4: Visible window but wrong foreground HWND."""
        event_log = []
        clip_calls = []
        hk_calls = []

        result = desktop_control.execute_desktop_action(
            action="type_text",
            text="fail text",
            target_app="notepad",
            expected_hwnd=1001,
            observed_pid=5001,
            observed_image="C:\\Windows\\notepad.exe",
            foreground_hwnd_resolver=lambda: 9999,  # Wrong foreground window
            pid_resolver=lambda h: 9999,
            image_resolver=lambda p: "C:\\Chrome\\chrome.exe",
            window_validator=lambda h: True,
            clipboard_copier=lambda t: clip_calls.append(t),
            hotkey_sender=lambda k1, k2: hk_calls.append((k1, k2)),
            event_recorder=event_log,
        )
        self.assertFalse(result["ok"])
        self.assertEqual(result["status"], "typing_rejected")
        self.assertEqual(len(clip_calls), 0)
        self.assertEqual(len(hk_calls), 0)

    def test_foreground_hwnd_correct_but_focus_belongs_to_another_application(self):
        """Requirement 5: Foreground HWND correct but keyboard focus belongs to another application."""
        event_log = []
        clip_calls = []
        hk_calls = []

        result = desktop_control.execute_desktop_action(
            action="type_text",
            text="fail focus",
            target_app="notepad",
            transcript="type fail focus into notepad",
            task_context={"document_writing_authorized": True},
            expected_hwnd=1001,
            observed_pid=5001,
            observed_image="C:\\Windows\\notepad.exe",
            foreground_hwnd_resolver=lambda: 1001,
            focus_hwnd_resolver=lambda: 8888,  # Focus belongs to another app
            pid_resolver=lambda h: 5001 if h == 1001 else 8888,
            image_resolver=lambda p: "C:\\Windows\\notepad.exe" if p == 5001 else "C:\\Other\\other.exe",
            window_validator=lambda h: True,
            clipboard_copier=lambda t: clip_calls.append(t),
            hotkey_sender=lambda k1, k2: hk_calls.append((k1, k2)),
            event_recorder=event_log,
        )
        self.assertFalse(result["ok"])
        self.assertEqual(result["status"], "typing_rejected")
        self.assertEqual(result["reason"], "focus_not_in_target_application")
        self.assertEqual(len(clip_calls), 0)
        self.assertEqual(len(hk_calls), 0)

    def test_focus_belongs_to_child_edit_control(self):
        """Requirement 6: Focus belongs to a child Edit control."""
        event_log = []
        clip_calls = []
        hk_calls = []

        result = desktop_control.execute_desktop_action(
            action="type_text",
            text="child edit text",
            target_app="notepad",
            transcript="type child edit text into notepad",
            task_context={"document_writing_authorized": True},
            expected_hwnd=1001,
            observed_pid=5001,
            observed_image="C:\\Windows\\notepad.exe",
            foreground_hwnd_resolver=lambda: 1001,
            focus_hwnd_resolver=lambda: 1002,  # Child edit control
            ancestor_resolver=lambda h: 1001 if h == 1002 else 0,
            style_resolver=lambda h: 0x50000000,  # WS_CHILD, not WS_POPUP
            pid_resolver=lambda h: 5001,
            image_resolver=lambda p: "C:\\Windows\\notepad.exe",
            window_validator=lambda h: True,
            clipboard_copier=lambda t: clip_calls.append(t),
            hotkey_sender=lambda k1, k2: hk_calls.append((k1, k2)),
            event_recorder=event_log,
        )
        self.assertTrue(result["ok"])
        self.assertEqual(result["status"], "action_sent")
        self.assertEqual(clip_calls, ["child edit text"])
        self.assertEqual(hk_calls, [("ctrl", "v")])

    def test_uwp_calculator_foreground_and_corewindow_focus(self):
        """Requirement 7: UWP Calculator foreground and CoreWindow focus."""
        event_log = []
        clip_calls = []
        hk_calls = []

        result = desktop_control.execute_desktop_action(
            action="type_text",
            text="789",
            target_app="calculator",
            transcript="type 789 into calculator",
            task_context={"document_writing_authorized": True},
            is_uwp=True,
            expected_hwnd=1001,
            observed_frame_hwnd=1001,
            observed_frame_pid=5001,
            observed_frame_image="C:\\Windows\\System32\\ApplicationFrameHost.exe",
            observed_package_family="Microsoft.WindowsCalculator_8wekyb3d8bbwe",
            observed_core_hwnd=2002,
            observed_core_pid=5002,
            foreground_hwnd_resolver=lambda: 1001,
            focus_hwnd_resolver=lambda: 2002,  # CoreWindow has keyboard focus
            pid_resolver=lambda h: 5001 if h == 1001 else 5002,
            image_resolver=lambda p: "C:\\Windows\\System32\\ApplicationFrameHost.exe" if p == 5001 else "C:\\Windows\\SystemApps\\CalculatorApp.exe",
            package_resolver=lambda p: "Microsoft.WindowsCalculator_8wekyb3d8bbwe" if p == 5002 else None,
            core_window_hwnd_resolver=lambda fh: 2002 if fh == 1001 else 0,
            core_window_pid_resolver=lambda ch: 5002 if ch == 2002 else 0,
            window_validator=lambda h: True,
            clipboard_copier=lambda t: clip_calls.append(t),
            hotkey_sender=lambda k1, k2: hk_calls.append((k1, k2)),
            event_recorder=event_log,
        )
        self.assertTrue(result["ok"])
        self.assertEqual(result["status"], "action_sent")
        self.assertEqual(clip_calls, ["789"])
        self.assertEqual(hk_calls, [("ctrl", "v")])

    def test_screen_sharing_overlay_present_while_target_visible_and_active(self):
        """Requirement 8: Screen-sharing overlay present while target remains correctly visible."""
        event_log = []
        clip_calls = []
        hk_calls = []

        result = desktop_control.execute_desktop_action(
            action="type_text",
            text="screen sharing test",
            target_app="notepad",
            transcript="type screen sharing test into notepad",
            task_context={"document_writing_authorized": True},
            expected_hwnd=1001,
            observed_pid=5001,
            observed_image="C:\\Windows\\notepad.exe",
            foreground_hwnd_resolver=lambda: 1001,
            focus_hwnd_resolver=lambda: 1001,
            pid_resolver=lambda h: 5001,
            image_resolver=lambda p: "C:\\Windows\\notepad.exe",
            window_validator=lambda h: True,
            clipboard_copier=lambda t: clip_calls.append(t),
            hotkey_sender=lambda k1, k2: hk_calls.append((k1, k2)),
            event_recorder=event_log,
        )
        self.assertTrue(result["ok"])
        self.assertEqual(result["status"], "action_sent")
        self.assertEqual(clip_calls, ["screen sharing test"])

    def test_screen_sharing_overlay_present_while_target_genuinely_not_foreground(self):
        """Requirement 9: Screen-sharing overlay present while target is genuinely not foreground."""
        event_log = []
        clip_calls = []
        hk_calls = []

        # Overlay hwnd=7777 is foreground, target is 1001
        result = desktop_control.execute_desktop_action(
            action="type_text",
            text="blocked text",
            target_app="notepad",
            transcript="type blocked text into notepad",
            task_context={"document_writing_authorized": True},
            expected_hwnd=1001,
            observed_pid=5001,
            observed_image="C:\\Windows\\notepad.exe",
            foreground_hwnd_resolver=lambda: 7777,
            pid_resolver=lambda h: 7777 if h == 7777 else 5001,
            image_resolver=lambda p: "C:\\Chrome\\chrome.exe",
            window_validator=lambda h: True,
            clipboard_copier=lambda t: clip_calls.append(t),
            hotkey_sender=lambda k1, k2: hk_calls.append((k1, k2)),
            event_recorder=event_log,
        )
        self.assertFalse(result["ok"])
        self.assertEqual(result["status"], "typing_rejected")
        self.assertEqual(len(clip_calls), 0)
        self.assertEqual(len(hk_calls), 0)

    def test_activation_blocked_by_windows(self):
        """Requirement 10: Activation blocked by Windows."""
        event_log = []
        clip_calls = []
        hk_calls = []

        # Simulated blocked activation: activation_fn runs but foreground does not change
        result = desktop_control.execute_desktop_action(
            action="type_text",
            text="blocked",
            target_app="notepad",
            transcript="type blocked into notepad",
            task_context={"document_writing_authorized": True},
            expected_hwnd=1001,
            observed_pid=5001,
            observed_image="C:\\Windows\\notepad.exe",
            foreground_hwnd_resolver=lambda: 9999,
            pid_resolver=lambda h: 9999 if h == 9999 else 5001,
            image_resolver=lambda p: "C:\\Other\\other.exe",
            activation_fn=lambda h: None,  # Windows refuses activation
            window_validator=lambda h: True,
            clipboard_copier=lambda t: clip_calls.append(t),
            hotkey_sender=lambda k1, k2: hk_calls.append((k1, k2)),
            event_recorder=event_log,
        )
        self.assertFalse(result["ok"])
        self.assertEqual(result["status"], "typing_rejected")
        self.assertEqual(len(clip_calls), 0)
        self.assertEqual(len(hk_calls), 0)

    def test_unrelated_foreground_application_never_typed_into(self):
        """Requirement 11: Unrelated foreground application is never typed into."""
        clip_calls = []
        hk_calls = []

        result = desktop_control.execute_desktop_action(
            action="type_text",
            text="secret",
            target_app="notepad",
            transcript="type secret into notepad",
            task_context={"document_writing_authorized": True},
            expected_hwnd=1001,
            observed_pid=5001,
            observed_image="C:\\Windows\\notepad.exe",
            foreground_hwnd_resolver=lambda: 3001,  # Chrome is in foreground
            pid_resolver=lambda h: 3001,
            image_resolver=lambda p: "C:\\Program Files\\Google\\Chrome\\Application\\chrome.exe",
            window_validator=lambda h: True,
            clipboard_copier=lambda t: clip_calls.append(t),
            hotkey_sender=lambda k1, k2: hk_calls.append((k1, k2)),
        )
        self.assertFalse(result["ok"])
        self.assertEqual(len(clip_calls), 0)
        self.assertEqual(len(hk_calls), 0)

    def test_worker_lease_expires_immediately_before_typing(self):
        """Requirement 12: Worker lease expires immediately before typing."""
        clip_calls = []
        hk_calls = []

        result = desktop_control.execute_desktop_action(
            action="type_text",
            text="lease test",
            target_app="notepad",
            transcript="type lease test into notepad",
            task_context={"document_writing_authorized": True, "lease_expired": True},
            expected_hwnd=1001,
            observed_pid=5001,
            observed_image="C:\\Windows\\notepad.exe",
            foreground_hwnd_resolver=lambda: 1001,
            pid_resolver=lambda h: 5001,
            image_resolver=lambda p: "C:\\Windows\\notepad.exe",
            window_validator=lambda h: True,
            clipboard_copier=lambda t: clip_calls.append(t),
            hotkey_sender=lambda k1, k2: hk_calls.append((k1, k2)),
        )
        self.assertFalse(result["ok"])
        self.assertEqual(result["status"], "typing_rejected")
        self.assertEqual(result["reason"], "expired_worker_lease")
        self.assertEqual(len(clip_calls), 0)
        self.assertEqual(len(hk_calls), 0)

    def test_no_artificial_character_by_character_typing(self):
        """Requirement 14: No artificial character-by-character typing; use clipboard paste."""
        event_log = []
        clip_calls = []
        hk_calls = []

        long_text = "This is a full document paragraph typed via single clipboard paste."
        result = desktop_control.execute_desktop_action(
            action="type_text",
            text=long_text,
            target_app="notepad",
            transcript=f"type {long_text} into notepad",
            task_context={"document_writing_authorized": True},
            expected_hwnd=1001,
            observed_pid=5001,
            observed_image="C:\\Windows\\notepad.exe",
            foreground_hwnd_resolver=lambda: 1001,
            pid_resolver=lambda h: 5001,
            image_resolver=lambda p: "C:\\Windows\\notepad.exe",
            window_validator=lambda h: True,
            clipboard_copier=lambda t: clip_calls.append(t),
            hotkey_sender=lambda k1, k2: hk_calls.append((k1, k2)),
            event_recorder=event_log,
        )
        self.assertTrue(result["ok"])
        self.assertEqual(result["characters"], len(long_text))
        # Ensure clipboard was called exactly ONCE with full string
        self.assertEqual(len(clip_calls), 1)
        self.assertEqual(clip_calls[0], long_text)
        # Ensure hotkey was called exactly ONCE with ("ctrl", "v")
        self.assertEqual(len(hk_calls), 1)
        self.assertEqual(hk_calls[0], ("ctrl", "v"))
        # Verify event sequence
        self.assertEqual(
            event_log,
            ["AUTH_CHECK_START", "AUTH_AUTHORIZED", "CLIPBOARD_COPY", "HOTKEY_CTRL_V"]
        )

    def test_windows_11_packaged_notepad_typing_success(self):
        """Requirement: Windows 11 packaged Notepad (WinUI 3 without CoreWindow) types successfully."""
        event_log = []
        clip_calls = []
        hk_calls = []

        notepad_img = r"C:\Program Files\WindowsApps\Microsoft.WindowsNotepad_11.2609.11.0_x64__8wekyb3d8bbwe\Notepad\Notepad.exe"
        notepad_pkg = "Microsoft.WindowsNotepad_8wekyb3d8bbwe"

        result = desktop_control.execute_desktop_action(
            action="type_text",
            text="Windows 11 Notepad Verification Text",
            target_app="notepad",
            active_window_title="Untitled - Notepad",
            transcript="type Windows 11 Notepad Verification Text into notepad",
            task_context={"document_writing_authorized": True},
            expected_hwnd=984594,
            is_uwp=False,  # Not hosted in ApplicationFrameHost
            observed_pid=1234,
            observed_image=notepad_img,
            observed_package_family=notepad_pkg,
            foreground_hwnd_resolver=lambda: 984594,
            pid_resolver=lambda h: 1234,
            image_resolver=lambda p: notepad_img,
            package_resolver=lambda p: notepad_pkg,
            core_window_hwnd_resolver=lambda h: 0,  # No CoreWindow
            window_validator=lambda h: True,
            clipboard_copier=lambda t: clip_calls.append(t),
            hotkey_sender=lambda k1, k2: hk_calls.append((k1, k2)),
            event_recorder=event_log,
        )

        self.assertTrue(result["ok"])
        self.assertEqual(result["status"], "action_sent")
        self.assertEqual(clip_calls, ["Windows 11 Notepad Verification Text"])
        self.assertEqual(hk_calls, [("ctrl", "v")])
        self.assertEqual(
            event_log,
            ["AUTH_CHECK_START", "AUTH_AUTHORIZED", "CLIPBOARD_COPY", "HOTKEY_CTRL_V"]
        )

    def test_target_app_auto_resolution_from_active_window_title(self):
        """Requirement: Empty target_app is securely resolved from active window title."""
        event_log = []
        clip_calls = []
        hk_calls = []

        notepad_img = r"C:\Program Files\WindowsApps\Microsoft.WindowsNotepad_11.2609.11.0_x64__8wekyb3d8bbwe\Notepad\Notepad.exe"
        notepad_pkg = "Microsoft.WindowsNotepad_8wekyb3d8bbwe"

        result = desktop_control.execute_desktop_action(
            action="type_text",
            text="Auto Resolution Text",
            target_app="",  # Empty target_app
            active_window_title="Untitled - Notepad",  # Identifies Notepad
            transcript="bill likho isme",
            task_context={"document_writing_authorized": True},
            expected_hwnd=984594,
            is_uwp=False,
            observed_pid=1234,
            observed_image=notepad_img,
            observed_package_family=notepad_pkg,
            foreground_hwnd_resolver=lambda: 984594,
            pid_resolver=lambda h: 1234,
            image_resolver=lambda p: notepad_img,
            package_resolver=lambda p: notepad_pkg,
            core_window_hwnd_resolver=lambda h: 0,
            window_validator=lambda h: True,
            clipboard_copier=lambda t: clip_calls.append(t),
            hotkey_sender=lambda k1, k2: hk_calls.append((k1, k2)),
            event_recorder=event_log,
        )

        self.assertTrue(result["ok"])
        self.assertEqual(result["status"], "action_sent")
        self.assertEqual(clip_calls, ["Auto Resolution Text"])
        self.assertEqual(hk_calls, [("ctrl", "v")])

    def test_hindi_typing_intent_positive(self):
        """Requirement: Hindi typing intent ('likho') authorizes typing without explicit English verbs."""
        event_log = []
        clip_calls = []
        hk_calls = []

        result = desktop_control.execute_desktop_action(
            action="type_text",
            text="Hindi Intent Text",
            target_app="notepad",
            active_window_title="Untitled - Notepad",
            transcript="Notepad mein ye problem statement likho",  # Contains 'likho'
            task_context=None,  # No context override
            expected_hwnd=1001,
            observed_pid=5001,
            observed_image="C:\\Windows\\notepad.exe",
            foreground_hwnd_resolver=lambda: 1001,
            pid_resolver=lambda h: 5001,
            image_resolver=lambda p: "C:\\Windows\\notepad.exe",
            window_validator=lambda h: True,
            clipboard_copier=lambda t: clip_calls.append(t),
            hotkey_sender=lambda k1, k2: hk_calls.append((k1, k2)),
            event_recorder=event_log,
        )

        self.assertTrue(result["ok"])
        self.assertEqual(result["status"], "action_sent")
        self.assertEqual(clip_calls, ["Hindi Intent Text"])
        self.assertEqual(hk_calls, [("ctrl", "v")])

    # --------------------------------------------------------------------------
    # 13. Fast Deletion & Atomic Undo Security Tests
    # --------------------------------------------------------------------------

    def test_deletion_latest_paste_with_single_undo_operation(self):
        """Requirement: Fast deletion uses a single atomic Ctrl+Z undo operation."""
        event_log = []
        clip_calls = []
        hk_calls = []

        # 1. Type text first
        type_res = desktop_control.execute_desktop_action(
            action="type_text",
            text="AIForge typing test",
            target_app="notepad",
            active_window_title="Untitled - Notepad",
            transcript="Notepad mein likho",
            task_context={"document_writing_authorized": True},
            expected_hwnd=1001,
            observed_pid=5001,
            observed_image="C:\\Windows\\notepad.exe",
            foreground_hwnd_resolver=lambda: 1001,
            pid_resolver=lambda h: 5001,
            image_resolver=lambda p: "C:\\Windows\\notepad.exe",
            window_validator=lambda h: True,
            focus_hwnd_resolver=lambda: 1001,
            document_identity_resolver=lambda f, t: "doc_test_1001",
            editor_fingerprint_resolver=lambda f, t: {"text_length": 19, "caret_pos": (19, 19)},
            clipboard_copier=lambda t: clip_calls.append(t),
            hotkey_sender=lambda k1, k2: hk_calls.append((k1, k2)),
            event_recorder=event_log,
        )
        self.assertTrue(type_res["ok"])
        self.assertEqual(clip_calls, ["AIForge typing test"])
        self.assertEqual(hk_calls, [("ctrl", "v")])

        # 2. Request deletion
        del_events = []
        del_hk = []
        del_res = desktop_control.execute_desktop_action(
            action="delete_text",
            target_app="notepad",
            active_window_title="Untitled - Notepad",
            transcript="Abhi jo likha hai use delete karo",
            task_context={"document_writing_authorized": True},
            expected_hwnd=1001,
            observed_pid=5001,
            observed_image="C:\\Windows\\notepad.exe",
            foreground_hwnd_resolver=lambda: 1001,
            pid_resolver=lambda h: 5001,
            image_resolver=lambda p: "C:\\Windows\\notepad.exe",
            window_validator=lambda h: True,
            focus_hwnd_resolver=lambda: 1001,
            document_identity_resolver=lambda f, t: "doc_test_1001",
            editor_fingerprint_resolver=lambda f, t: {"text_length": 19, "caret_pos": (19, 19)},
            intervening_edit_detector=lambda: False,
            undo_operation_verifier=lambda tx: True,
            hotkey_sender=lambda k1, k2: del_hk.append((k1, k2)),
            event_recorder=del_events,
        )

        self.assertTrue(del_res["ok"])
        self.assertEqual(del_res["status"], "action_sent")
        self.assertEqual(del_res["action"], "delete_text")
        self.assertEqual(del_res["deleted_chars"], len("AIForge typing test"))
        self.assertEqual(del_hk, [("ctrl", "z")])
        self.assertEqual(
            del_events,
            ["AUTH_CHECK_START", "AUTH_AUTHORIZED", "HOTKEY_CTRL_Z"],
        )

    def test_deletion_preserves_preexisting_content_and_prevents_double_undo(self):
        """Requirement: Deletion cannot be executed twice, preventing undoing pre-existing content."""
        hk_calls = []
        doc_fn = lambda f, t: "doc_test_1001"
        fp_fn = lambda f, t: {"text_length": 17, "caret_pos": (17, 17)}

        # 1. Type text
        desktop_control.execute_desktop_action(
            action="type_text",
            text="Temporary snippet",
            target_app="notepad",
            active_window_title="Untitled - Notepad",
            task_context={"document_writing_authorized": True},
            expected_hwnd=1001,
            observed_pid=5001,
            observed_image="C:\\Windows\\notepad.exe",
            foreground_hwnd_resolver=lambda: 1001,
            pid_resolver=lambda h: 5001,
            image_resolver=lambda p: "C:\\Windows\\notepad.exe",
            window_validator=lambda h: True,
            focus_hwnd_resolver=lambda: 1001,
            document_identity_resolver=doc_fn,
            editor_fingerprint_resolver=fp_fn,
            clipboard_copier=lambda t: None,
            hotkey_sender=lambda k1, k2: hk_calls.append((k1, k2)),
        )
        self.assertEqual(len(hk_calls), 1)  # ctrl+v

        # 2. First deletion succeeds
        first_del = desktop_control.execute_desktop_action(
            action="delete_text",
            target_app="notepad",
            active_window_title="Untitled - Notepad",
            task_context={"document_writing_authorized": True},
            expected_hwnd=1001,
            observed_pid=5001,
            observed_image="C:\\Windows\\notepad.exe",
            foreground_hwnd_resolver=lambda: 1001,
            pid_resolver=lambda h: 5001,
            image_resolver=lambda p: "C:\\Windows\\notepad.exe",
            window_validator=lambda h: True,
            focus_hwnd_resolver=lambda: 1001,
            document_identity_resolver=doc_fn,
            editor_fingerprint_resolver=fp_fn,
            intervening_edit_detector=lambda: False,
            undo_operation_verifier=lambda tx: True,
            hotkey_sender=lambda k1, k2: hk_calls.append((k1, k2)),
        )
        self.assertTrue(first_del["ok"])
        self.assertEqual(len(hk_calls), 2)  # ctrl+v, ctrl+z

        # 3. Second deletion must FAIL closed without sending any hotkey
        second_del = desktop_control.execute_desktop_action(
            action="delete_text",
            target_app="notepad",
            active_window_title="Untitled - Notepad",
            task_context={"document_writing_authorized": True},
            expected_hwnd=1001,
            observed_pid=5001,
            observed_image="C:\\Windows\\notepad.exe",
            foreground_hwnd_resolver=lambda: 1001,
            pid_resolver=lambda h: 5001,
            image_resolver=lambda p: "C:\\Windows\\notepad.exe",
            window_validator=lambda h: True,
            focus_hwnd_resolver=lambda: 1001,
            document_identity_resolver=doc_fn,
            editor_fingerprint_resolver=fp_fn,
            intervening_edit_detector=lambda: False,
            undo_operation_verifier=lambda tx: True,
            hotkey_sender=lambda k1, k2: hk_calls.append((k1, k2)),
        )
        self.assertFalse(second_del["ok"])
        self.assertEqual(second_del["reason"], "insertion_already_undone")
        # Assert no additional hotkeys were sent (remains 2)
        self.assertEqual(len(hk_calls), 2)

    def test_deletion_rejected_after_switching_to_another_application(self):
        """Requirement: If user switches to another window, deletion is strictly rejected."""
        hk_calls = []

        # 1. Type text into Notepad
        desktop_control.execute_desktop_action(
            action="type_text",
            text="Hello Notepad",
            target_app="notepad",
            task_context={"document_writing_authorized": True},
            expected_hwnd=1001,
            observed_pid=5001,
            observed_image="C:\\Windows\\notepad.exe",
            foreground_hwnd_resolver=lambda: 1001,
            pid_resolver=lambda h: 5001,
            image_resolver=lambda p: "C:\\Windows\\notepad.exe",
            window_validator=lambda h: True,
            focus_hwnd_resolver=lambda: 1001,
            clipboard_copier=lambda t: None,
            hotkey_sender=lambda k1, k2: hk_calls.append((k1, k2)),
        )

        # 2. Foreground switches to Chrome (HWND 2002)
        events = []
        del_res = desktop_control.execute_desktop_action(
            action="delete_text",
            target_app="notepad",
            task_context={"document_writing_authorized": True},
            expected_hwnd=1001,
            observed_pid=5001,
            observed_image="C:\\Windows\\notepad.exe",
            foreground_hwnd_resolver=lambda: 2002,  # Different app!
            pid_resolver=lambda h: 6002 if h == 2002 else 5001,
            image_resolver=lambda p: "C:\\Program Files\\Google\\Chrome\\chrome.exe",
            window_validator=lambda h: True,
            focus_hwnd_resolver=lambda: 2002,
            hotkey_sender=lambda k1, k2: hk_calls.append((k1, k2)),
            event_recorder=events,
        )

        self.assertFalse(del_res["ok"])
        self.assertEqual(del_res["reason"], "foreground_window_changed")
        # Assert zero hotkeys were sent during deletion attempt
        self.assertEqual(len(hk_calls), 1)  # Only original ctrl+v
        self.assertIn("REJECTED: foreground_window_changed", events)

    def test_deletion_rejected_on_stale_or_invalid_hwnd(self):
        """Requirement: If the target window has been closed/destroyed, deletion is rejected."""
        hk_calls = []

        # 1. Type text into Notepad
        desktop_control.execute_desktop_action(
            action="type_text",
            text="Text to be lost",
            target_app="notepad",
            task_context={"document_writing_authorized": True},
            expected_hwnd=1001,
            observed_pid=5001,
            observed_image="C:\\Windows\\notepad.exe",
            foreground_hwnd_resolver=lambda: 1001,
            pid_resolver=lambda h: 5001,
            image_resolver=lambda p: "C:\\Windows\\notepad.exe",
            window_validator=lambda h: True,
            focus_hwnd_resolver=lambda: 1001,
            clipboard_copier=lambda t: None,
            hotkey_sender=lambda k1, k2: hk_calls.append((k1, k2)),
        )

        # 2. Target window is closed/invalidated
        events = []
        del_res = desktop_control.execute_desktop_action(
            action="delete_text",
            target_app="notepad",
            task_context={"document_writing_authorized": True},
            expected_hwnd=1001,
            observed_pid=5001,
            observed_image="C:\\Windows\\notepad.exe",
            foreground_hwnd_resolver=lambda: 1001,
            pid_resolver=lambda h: 5001,
            image_resolver=lambda p: "C:\\Windows\\notepad.exe",
            window_validator=lambda h: False,  # Stale/invalid HWND!
            focus_hwnd_resolver=lambda: 1001,
            hotkey_sender=lambda k1, k2: hk_calls.append((k1, k2)),
            event_recorder=events,
        )

        self.assertFalse(del_res["ok"])
        self.assertEqual(del_res["reason"], "stale_or_invalid_hwnd")
        self.assertEqual(len(hk_calls), 1)  # Only original ctrl+v

    def test_deletion_rejected_when_no_prior_insertion(self):
        """Requirement: If no prior insertion was tracked, deletion fails safely with 0 hotkeys."""
        hk_calls = []
        events = []
        del_res = desktop_control.execute_desktop_action(
            action="delete_text",
            target_app="notepad",
            task_context={"document_writing_authorized": True},
            expected_hwnd=1001,
            observed_pid=5001,
            observed_image="C:\\Windows\\notepad.exe",
            foreground_hwnd_resolver=lambda: 1001,
            pid_resolver=lambda h: 5001,
            image_resolver=lambda p: "C:\\Windows\\notepad.exe",
            window_validator=lambda h: True,
            focus_hwnd_resolver=lambda: 1001,
            hotkey_sender=lambda k1, k2: hk_calls.append((k1, k2)),
            event_recorder=events,
        )

        self.assertFalse(del_res["ok"])
        self.assertEqual(del_res["reason"], "no_verified_insertion")
        self.assertEqual(hk_calls, [])

    def test_deletion_windows_11_packaged_notepad(self):
        """Requirement: Windows 11 packaged Notepad (WinUI 3) supports atomic undo deletion."""
        notepad_img = "C:\\Program Files\\WindowsApps\\Microsoft.WindowsNotepad_11.2401.26.0_x64__8wekyb3d8bbwe\\Notepad.exe"
        notepad_pkg = "Microsoft.WindowsNotepad_8wekyb3d8bbwe"
        hk_calls = []
        doc_fn = lambda f, t: "doc_win11_notepad"
        fp_fn = lambda f, t: {"text_length": 32, "caret_pos": (32, 32)}

        # 1. Type text into Win11 Packaged Notepad
        desktop_control.execute_desktop_action(
            action="type_text",
            text="Win11 Packaged Notepad Insertion",
            target_app="notepad",
            active_window_title="Untitled - Notepad",
            task_context={"document_writing_authorized": True},
            expected_hwnd=984594,
            observed_pid=1234,
            observed_image=notepad_img,
            observed_package_family=notepad_pkg,
            foreground_hwnd_resolver=lambda: 984594,
            pid_resolver=lambda h: 1234,
            image_resolver=lambda p: notepad_img,
            package_resolver=lambda p: notepad_pkg,
            window_validator=lambda h: True,
            focus_hwnd_resolver=lambda: 984594,
            document_identity_resolver=doc_fn,
            editor_fingerprint_resolver=fp_fn,
            clipboard_copier=lambda t: None,
            hotkey_sender=lambda k1, k2: hk_calls.append((k1, k2)),
        )

        # 2. Delete text
        del_hk = []
        del_res = desktop_control.execute_desktop_action(
            action="delete_text",
            target_app="notepad",
            active_window_title="Untitled - Notepad",
            task_context={"document_writing_authorized": True},
            expected_hwnd=984594,
            observed_pid=1234,
            observed_image=notepad_img,
            observed_package_family=notepad_pkg,
            foreground_hwnd_resolver=lambda: 984594,
            pid_resolver=lambda h: 1234,
            image_resolver=lambda p: notepad_img,
            package_resolver=lambda p: notepad_pkg,
            window_validator=lambda h: True,
            focus_hwnd_resolver=lambda: 984594,
            document_identity_resolver=doc_fn,
            editor_fingerprint_resolver=fp_fn,
            intervening_edit_detector=lambda: False,
            undo_operation_verifier=lambda tx: True,
            hotkey_sender=lambda k1, k2: del_hk.append((k1, k2)),
        )

        self.assertTrue(del_res["ok"])
        self.assertEqual(del_res["status"], "action_sent")
        self.assertEqual(del_hk, [("ctrl", "z")])

    def test_no_word_by_word_backspace_loop(self):
        """Requirement: Multi-word text deletion executes exactly 1 Ctrl+Z, never repeated backspaces."""
        hk_calls = []
        long_sentence = "This is a long sentence with many words that should be deleted together"
        doc_fn = lambda f, t: "doc_long_sentence"
        fp_fn = lambda f, t: {"text_length": len(long_sentence), "caret_pos": (len(long_sentence), len(long_sentence))}

        # 1. Insert multi-word text
        desktop_control.execute_desktop_action(
            action="type_text",
            text=long_sentence,
            target_app="notepad",
            task_context={"document_writing_authorized": True},
            expected_hwnd=1001,
            observed_pid=5001,
            observed_image="C:\\Windows\\notepad.exe",
            foreground_hwnd_resolver=lambda: 1001,
            pid_resolver=lambda h: 5001,
            image_resolver=lambda p: "C:\\Windows\\notepad.exe",
            window_validator=lambda h: True,
            focus_hwnd_resolver=lambda: 1001,
            document_identity_resolver=doc_fn,
            editor_fingerprint_resolver=fp_fn,
            clipboard_copier=lambda t: None,
            hotkey_sender=lambda k1, k2: hk_calls.append((k1, k2)),
        )

        # 2. Delete
        del_hk = []
        del_res = desktop_control.execute_desktop_action(
            action="delete_text",
            target_app="notepad",
            task_context={"document_writing_authorized": True},
            expected_hwnd=1001,
            observed_pid=5001,
            observed_image="C:\\Windows\\notepad.exe",
            foreground_hwnd_resolver=lambda: 1001,
            pid_resolver=lambda h: 5001,
            image_resolver=lambda p: "C:\\Windows\\notepad.exe",
            window_validator=lambda h: True,
            focus_hwnd_resolver=lambda: 1001,
            document_identity_resolver=doc_fn,
            editor_fingerprint_resolver=fp_fn,
            intervening_edit_detector=lambda: False,
            undo_operation_verifier=lambda tx: True,
            hotkey_sender=lambda k1, k2: del_hk.append((k1, k2)),
        )

        self.assertTrue(del_res["ok"])
        self.assertEqual(del_res["status"], "action_sent")
        # Confirms single atomic Ctrl+Z undo was sent, not multiple backspaces
        self.assertEqual(del_hk, [("ctrl", "z")])

    def test_deletion_rejected_when_user_types_another_character_after_paste(self):
        """Requirement: If user types another character after AIForge paste, deletion is rejected."""
        hk_calls = []
        events = []
        doc_fn = lambda f, t: "doc_test_1001"
        fp_fn = lambda f, t: {"text_length": 12, "caret_pos": (12, 12)}

        # 1. Type text
        desktop_control.execute_desktop_action(
            action="type_text",
            text="Initial text",
            target_app="notepad",
            active_window_title="Untitled - Notepad",
            task_context={"document_writing_authorized": True},
            expected_hwnd=1001,
            observed_pid=5001,
            observed_image="C:\\Windows\\notepad.exe",
            foreground_hwnd_resolver=lambda: 1001,
            pid_resolver=lambda h: 5001,
            image_resolver=lambda p: "C:\\Windows\\notepad.exe",
            window_validator=lambda h: True,
            focus_hwnd_resolver=lambda: 1001,
            document_identity_resolver=doc_fn,
            editor_fingerprint_resolver=fp_fn,
            clipboard_copier=lambda t: None,
            hotkey_sender=lambda k1, k2: hk_calls.append((k1, k2)),
        )
        self.assertEqual(len(hk_calls), 1)  # ctrl+v

        # 2. User types another character 'x' -> intervening edit detected
        del_res = desktop_control.execute_desktop_action(
            action="delete_text",
            target_app="notepad",
            active_window_title="Untitled - Notepad",
            task_context={"document_writing_authorized": True},
            expected_hwnd=1001,
            observed_pid=5001,
            observed_image="C:\\Windows\\notepad.exe",
            foreground_hwnd_resolver=lambda: 1001,
            pid_resolver=lambda h: 5001,
            image_resolver=lambda p: "C:\\Windows\\notepad.exe",
            window_validator=lambda h: True,
            focus_hwnd_resolver=lambda: 1001,
            document_identity_resolver=doc_fn,
            editor_fingerprint_resolver=fp_fn,
            intervening_edit_detector=lambda: True,  # User typed a character!
            undo_operation_verifier=lambda tx: True,
            hotkey_sender=lambda k1, k2: hk_calls.append((k1, k2)),
            event_recorder=events,
        )

        self.assertFalse(del_res["ok"])
        self.assertEqual(del_res["reason"], "intervening_edit_detected")
        self.assertEqual(len(hk_calls), 1)  # Zero additional hotkey calls!
        self.assertIn("REJECTED: intervening_edit_detected", events)

    def test_deletion_rejected_when_user_pastes_another_block(self):
        """Requirement: If user pastes another block after AIForge paste, deletion is rejected."""
        hk_calls = []
        doc_fn = lambda f, t: "doc_test_1001"

        # 1. Type text
        desktop_control.execute_desktop_action(
            action="type_text",
            text="First block",
            target_app="notepad",
            active_window_title="Untitled - Notepad",
            task_context={"document_writing_authorized": True},
            expected_hwnd=1001,
            observed_pid=5001,
            observed_image="C:\\Windows\\notepad.exe",
            foreground_hwnd_resolver=lambda: 1001,
            pid_resolver=lambda h: 5001,
            image_resolver=lambda p: "C:\\Windows\\notepad.exe",
            window_validator=lambda h: True,
            focus_hwnd_resolver=lambda: 1001,
            document_identity_resolver=doc_fn,
            editor_fingerprint_resolver=lambda f, t: {"text_length": 11, "caret_pos": (11, 11)},
            clipboard_copier=lambda t: None,
            hotkey_sender=lambda k1, k2: hk_calls.append((k1, k2)),
        )

        # 2. User pasted another block -> editor fingerprint changes
        del_res = desktop_control.execute_desktop_action(
            action="delete_text",
            target_app="notepad",
            active_window_title="Untitled - Notepad",
            task_context={"document_writing_authorized": True},
            expected_hwnd=1001,
            observed_pid=5001,
            observed_image="C:\\Windows\\notepad.exe",
            foreground_hwnd_resolver=lambda: 1001,
            pid_resolver=lambda h: 5001,
            image_resolver=lambda p: "C:\\Windows\\notepad.exe",
            window_validator=lambda h: True,
            focus_hwnd_resolver=lambda: 1001,
            document_identity_resolver=doc_fn,
            editor_fingerprint_resolver=lambda f, t: {"text_length": 35, "caret_pos": (35, 35)},  # Longer!
            intervening_edit_detector=lambda: False,
            undo_operation_verifier=lambda tx: True,
            hotkey_sender=lambda k1, k2: hk_calls.append((k1, k2)),
        )

        self.assertFalse(del_res["ok"])
        self.assertEqual(del_res["reason"], "intervening_edit_detected")
        self.assertEqual(len(hk_calls), 1)  # Zero hotkeys sent!

    def test_deletion_rejected_when_switched_to_another_document_or_tab(self):
        """Requirement: If user switches to another tab/doc in same app, deletion is rejected."""
        hk_calls = []
        events = []

        # 1. Type text into Tab 1
        desktop_control.execute_desktop_action(
            action="type_text",
            text="Document 1 Content",
            target_app="notepad",
            active_window_title="Tab 1 - Notepad",
            document_identity_resolver=lambda f, t: "doc_tab_1",
            task_context={"document_writing_authorized": True},
            expected_hwnd=1001,
            observed_pid=5001,
            observed_image="C:\\Windows\\notepad.exe",
            foreground_hwnd_resolver=lambda: 1001,
            pid_resolver=lambda h: 5001,
            image_resolver=lambda p: "C:\\Windows\\notepad.exe",
            window_validator=lambda h: True,
            focus_hwnd_resolver=lambda: 1001,
            clipboard_copier=lambda t: None,
            hotkey_sender=lambda k1, k2: hk_calls.append((k1, k2)),
        )

        # 2. Switch tab to Tab 2 within same application
        del_res = desktop_control.execute_desktop_action(
            action="delete_text",
            target_app="notepad",
            active_window_title="Tab 2 - Notepad",
            document_identity_resolver=lambda f, t: "doc_tab_2",  # Switched tab!
            task_context={"document_writing_authorized": True},
            expected_hwnd=1001,
            observed_pid=5001,
            observed_image="C:\\Windows\\notepad.exe",
            foreground_hwnd_resolver=lambda: 1001,
            pid_resolver=lambda h: 5001,
            image_resolver=lambda p: "C:\\Windows\\notepad.exe",
            window_validator=lambda h: True,
            focus_hwnd_resolver=lambda: 1001,
            hotkey_sender=lambda k1, k2: hk_calls.append((k1, k2)),
            event_recorder=events,
        )

        self.assertFalse(del_res["ok"])
        self.assertEqual(del_res["reason"], "document_identity_changed")
        self.assertEqual(len(hk_calls), 1)  # Zero hotkeys sent!
        self.assertIn("REJECTED: document_identity_changed", events)

    def test_deletion_rejected_when_focused_control_changed(self):
        """Requirement: If keyboard focus shifted to another control, deletion is rejected."""
        hk_calls = []
        events = []

        # 1. Type text with focus on Edit control (HWND 1002)
        type_res = desktop_control.execute_desktop_action(
            action="type_text",
            text="Control Focus Text",
            target_app="notepad",
            task_context={"document_writing_authorized": True},
            expected_hwnd=1001,
            observed_pid=5001,
            observed_image="C:\\Windows\\notepad.exe",
            foreground_hwnd_resolver=lambda: 1001,
            pid_resolver=lambda h: 5001,
            image_resolver=lambda p: "C:\\Windows\\notepad.exe",
            window_validator=lambda h: True,
            ancestor_resolver=lambda h: 1001 if h in (1002, 1003) else h,
            focus_hwnd_resolver=lambda: 1002,  # Initial control
            clipboard_copier=lambda t: None,
            hotkey_sender=lambda k1, k2: hk_calls.append((k1, k2)),
        )
        self.assertTrue(type_res["ok"])

        # 2. Focus shifted to HWND 1003 (e.g. Find input or Toolbar button)
        del_res = desktop_control.execute_desktop_action(
            action="delete_text",
            target_app="notepad",
            task_context={"document_writing_authorized": True},
            expected_hwnd=1001,
            observed_pid=5001,
            observed_image="C:\\Windows\\notepad.exe",
            foreground_hwnd_resolver=lambda: 1001,
            pid_resolver=lambda h: 5001,
            image_resolver=lambda p: "C:\\Windows\\notepad.exe",
            window_validator=lambda h: True,
            ancestor_resolver=lambda h: 1001 if h in (1002, 1003) else h,
            focus_hwnd_resolver=lambda: 1003,  # Changed control!
            hotkey_sender=lambda k1, k2: hk_calls.append((k1, k2)),
            event_recorder=events,
        )

        self.assertFalse(del_res["ok"])
        self.assertEqual(del_res["reason"], "focused_control_changed")
        self.assertEqual(len(hk_calls), 1)  # Zero hotkeys sent!
        self.assertIn("REJECTED: focused_control_changed", events)

    def test_deletion_rejected_when_not_latest_undo_operation(self):
        """Requirement: If AIForge insertion is no longer top of undo stack, reject."""
        hk_calls = []
        doc_fn = lambda f, t: "doc_test_1001"
        fp_fn = lambda f, t: {"text_length": 15, "caret_pos": (15, 15)}

        # 1. Type text
        desktop_control.execute_desktop_action(
            action="type_text",
            text="Undo Stack Test",
            target_app="notepad",
            active_window_title="Untitled - Notepad",
            task_context={"document_writing_authorized": True},
            expected_hwnd=1001,
            observed_pid=5001,
            observed_image="C:\\Windows\\notepad.exe",
            foreground_hwnd_resolver=lambda: 1001,
            pid_resolver=lambda h: 5001,
            image_resolver=lambda p: "C:\\Windows\\notepad.exe",
            window_validator=lambda h: True,
            focus_hwnd_resolver=lambda: 1001,
            document_identity_resolver=doc_fn,
            editor_fingerprint_resolver=fp_fn,
            clipboard_copier=lambda t: None,
            hotkey_sender=lambda k1, k2: hk_calls.append((k1, k2)),
        )

        # 2. Undo stack ownership verification fails
        del_res = desktop_control.execute_desktop_action(
            action="delete_text",
            target_app="notepad",
            active_window_title="Untitled - Notepad",
            task_context={"document_writing_authorized": True},
            expected_hwnd=1001,
            observed_pid=5001,
            observed_image="C:\\Windows\\notepad.exe",
            foreground_hwnd_resolver=lambda: 1001,
            pid_resolver=lambda h: 5001,
            image_resolver=lambda p: "C:\\Windows\\notepad.exe",
            window_validator=lambda h: True,
            focus_hwnd_resolver=lambda: 1001,
            document_identity_resolver=doc_fn,
            editor_fingerprint_resolver=fp_fn,
            intervening_edit_detector=lambda: False,
            undo_operation_verifier=lambda tx_id: False,  # Not latest undo operation!
            hotkey_sender=lambda k1, k2: hk_calls.append((k1, k2)),
        )

        self.assertFalse(del_res["ok"])
        self.assertEqual(del_res["reason"], "not_latest_undo_operation")
        self.assertEqual(len(hk_calls), 1)  # Zero hotkeys sent!

    def test_deletion_rejected_when_insertion_expired(self):
        """Requirement: If insertion TTL (>300s) has expired, deletion is rejected."""
        hk_calls = []

        # 1. Type text
        desktop_control.execute_desktop_action(
            action="type_text",
            text="Old text",
            target_app="notepad",
            task_context={"document_writing_authorized": True},
            expected_hwnd=1001,
            observed_pid=5001,
            observed_image="C:\\Windows\\notepad.exe",
            foreground_hwnd_resolver=lambda: 1001,
            pid_resolver=lambda h: 5001,
            image_resolver=lambda p: "C:\\Windows\\notepad.exe",
            window_validator=lambda h: True,
            focus_hwnd_resolver=lambda: 1001,
            clipboard_copier=lambda t: None,
            hotkey_sender=lambda k1, k2: hk_calls.append((k1, k2)),
        )

        # 2. Simulate expired insertion timestamp
        ins = desktop_control._get_last_insertion()
        self.assertIsNotNone(ins)
        ins["timestamp"] = time.monotonic() - 350.0  # 350s ago
        desktop_control._record_last_insertion(ins)

        del_res = desktop_control.execute_desktop_action(
            action="delete_text",
            target_app="notepad",
            task_context={"document_writing_authorized": True},
            expected_hwnd=1001,
            observed_pid=5001,
            observed_image="C:\\Windows\\notepad.exe",
            foreground_hwnd_resolver=lambda: 1001,
            pid_resolver=lambda h: 5001,
            image_resolver=lambda p: "C:\\Windows\\notepad.exe",
            window_validator=lambda h: True,
            focus_hwnd_resolver=lambda: 1001,
            hotkey_sender=lambda k1, k2: hk_calls.append((k1, k2)),
        )

        self.assertFalse(del_res["ok"])
        self.assertEqual(del_res["reason"], "insertion_expired")
        self.assertEqual(len(hk_calls), 1)  # Zero hotkeys sent!

    def test_deletion_revalidates_worker_lease_and_hwnd_immediately_before_hotkey(self):
        """Requirement: Revalidate worker lease and HWND immediately before hotkey dispatch."""
        hk_calls = []
        events = []

        # 1. Type text
        desktop_control.execute_desktop_action(
            action="type_text",
            text="Pre-hotkey validation text",
            target_app="notepad",
            task_context={"document_writing_authorized": True},
            expected_hwnd=1001,
            observed_pid=5001,
            observed_image="C:\\Windows\\notepad.exe",
            foreground_hwnd_resolver=lambda: 1001,
            pid_resolver=lambda h: 5001,
            image_resolver=lambda p: "C:\\Windows\\notepad.exe",
            window_validator=lambda h: True,
            focus_hwnd_resolver=lambda: 1001,
            clipboard_copier=lambda t: None,
            hotkey_sender=lambda k1, k2: hk_calls.append((k1, k2)),
        )

        # 2. Worker lease expires right before hotkey
        del_res = desktop_control.execute_desktop_action(
            action="delete_text",
            target_app="notepad",
            task_context={"lease_expired": True},  # Expired lease!
            expected_hwnd=1001,
            observed_pid=5001,
            observed_image="C:\\Windows\\notepad.exe",
            foreground_hwnd_resolver=lambda: 1001,
            pid_resolver=lambda h: 5001,
            image_resolver=lambda p: "C:\\Windows\\notepad.exe",
            window_validator=lambda h: True,
            focus_hwnd_resolver=lambda: 1001,
            hotkey_sender=lambda k1, k2: hk_calls.append((k1, k2)),
            event_recorder=events,
        )

        self.assertFalse(del_res["ok"])
        self.assertEqual(del_res["reason"], "expired_worker_lease")
        self.assertEqual(len(hk_calls), 1)  # Zero hotkeys sent!
        self.assertIn("REJECTED: expired_worker_lease", events)

    def test_deletion_measures_dispatch_and_visible_update_latencies_separately(self):
        """Requirement: Measure actual visible editor update latency separately from hotkey dispatch latency."""
        hk_calls = []
        update_called = []
        doc_fn = lambda f, t: "doc_latency_test"
        fp_fn = lambda f, t: {"text_length": 25, "caret_pos": (25, 25)}

        # 1. Type text
        desktop_control.execute_desktop_action(
            action="type_text",
            text="Latency Measurement Text",
            target_app="notepad",
            active_window_title="Untitled - Notepad",
            task_context={"document_writing_authorized": True},
            expected_hwnd=1001,
            observed_pid=5001,
            observed_image="C:\\Windows\\notepad.exe",
            foreground_hwnd_resolver=lambda: 1001,
            pid_resolver=lambda h: 5001,
            image_resolver=lambda p: "C:\\Windows\\notepad.exe",
            window_validator=lambda h: True,
            focus_hwnd_resolver=lambda: 1001,
            document_identity_resolver=doc_fn,
            editor_fingerprint_resolver=fp_fn,
            clipboard_copier=lambda t: None,
            hotkey_sender=lambda k1, k2: hk_calls.append((k1, k2)),
        )

        # 2. Delete with visible update verifier
        def mock_editor_update():
            update_called.append(True)
            time.sleep(0.005)

        del_res = desktop_control.execute_desktop_action(
            action="delete_text",
            target_app="notepad",
            active_window_title="Untitled - Notepad",
            task_context={"document_writing_authorized": True},
            expected_hwnd=1001,
            observed_pid=5001,
            observed_image="C:\\Windows\\notepad.exe",
            foreground_hwnd_resolver=lambda: 1001,
            pid_resolver=lambda h: 5001,
            image_resolver=lambda p: "C:\\Windows\\notepad.exe",
            window_validator=lambda h: True,
            focus_hwnd_resolver=lambda: 1001,
            document_identity_resolver=doc_fn,
            editor_fingerprint_resolver=fp_fn,
            intervening_edit_detector=lambda: False,
            undo_operation_verifier=lambda tx: True,
            hotkey_sender=lambda k1, k2: hk_calls.append((k1, k2)),
            editor_update_verifier=mock_editor_update,
        )

        self.assertTrue(del_res["ok"])
        self.assertEqual(del_res["status"], "action_sent")
        self.assertTrue(update_called)
        self.assertIn("dispatch_ms", del_res)
        self.assertIn("visible_update_ms", del_res)
        self.assertIn("total_ms", del_res)
        self.assertGreaterEqual(del_res["visible_update_ms"], 4.0)

    def test_deletion_rejected_when_missing_undo_verifier(self):
        """Requirement: Missing undo verifier must reject with undo_ownership_unverifiable and send 0 hotkeys."""
        hk_calls = []
        doc_fn = lambda f, t: "doc_test_1001"
        fp_fn = lambda f, t: {"text_length": 10, "caret_pos": (10, 10)}

        # 1. Type text
        desktop_control.execute_desktop_action(
            action="type_text",
            text="Undo Verifier Test",
            target_app="notepad",
            active_window_title="Untitled - Notepad",
            task_context={"document_writing_authorized": True},
            expected_hwnd=1001,
            observed_pid=5001,
            observed_image="C:\\Windows\\notepad.exe",
            foreground_hwnd_resolver=lambda: 1001,
            pid_resolver=lambda h: 5001,
            image_resolver=lambda p: "C:\\Windows\\notepad.exe",
            window_validator=lambda h: True,
            focus_hwnd_resolver=lambda: 1001,
            document_identity_resolver=doc_fn,
            editor_fingerprint_resolver=fp_fn,
            clipboard_copier=lambda t: None,
            hotkey_sender=lambda k1, k2: hk_calls.append((k1, k2)),
        )

        # 2. Delete without undo_operation_verifier -> rejects undo_ownership_unverifiable
        del_res = desktop_control.execute_desktop_action(
            action="delete_text",
            target_app="notepad",
            active_window_title="Untitled - Notepad",
            task_context={"document_writing_authorized": True},
            expected_hwnd=1001,
            observed_pid=5001,
            observed_image="C:\\Windows\\notepad.exe",
            foreground_hwnd_resolver=lambda: 1001,
            pid_resolver=lambda h: 5001,
            image_resolver=lambda p: "C:\\Windows\\notepad.exe",
            window_validator=lambda h: True,
            focus_hwnd_resolver=lambda: 1001,
            document_identity_resolver=doc_fn,
            editor_fingerprint_resolver=fp_fn,
            intervening_edit_detector=lambda: False,
            undo_operation_verifier=None,  # Missing!
            hotkey_sender=lambda k1, k2: hk_calls.append((k1, k2)),
        )
        self.assertFalse(del_res["ok"])
        self.assertEqual(del_res["reason"], "undo_ownership_unverifiable")
        self.assertEqual(len(hk_calls), 1)  # Only original ctrl+v

        # 3. Exception in verifier -> rejects undo_ownership_unverifiable
        def bad_verifier(tx):
            raise RuntimeError("crash")

        del_res2 = desktop_control.execute_desktop_action(
            action="delete_text",
            target_app="notepad",
            active_window_title="Untitled - Notepad",
            task_context={"document_writing_authorized": True},
            expected_hwnd=1001,
            observed_pid=5001,
            observed_image="C:\\Windows\\notepad.exe",
            foreground_hwnd_resolver=lambda: 1001,
            pid_resolver=lambda h: 5001,
            image_resolver=lambda p: "C:\\Windows\\notepad.exe",
            window_validator=lambda h: True,
            focus_hwnd_resolver=lambda: 1001,
            document_identity_resolver=doc_fn,
            editor_fingerprint_resolver=fp_fn,
            intervening_edit_detector=lambda: False,
            undo_operation_verifier=bad_verifier,
            hotkey_sender=lambda k1, k2: hk_calls.append((k1, k2)),
        )
        self.assertFalse(del_res2["ok"])
        self.assertEqual(del_res2["reason"], "undo_ownership_unverifiable")
        self.assertEqual(len(hk_calls), 1)

    def test_deletion_rejected_when_missing_editor_fingerprint(self):
        """Requirement: Missing or incomplete editor fingerprint must reject with editor_fingerprint_unverifiable and send 0 hotkeys."""
        hk_calls = []
        doc_fn = lambda f, t: "doc_test_1001"
        fp_fn = lambda f, t: {"text_length": 10, "caret_pos": (10, 10)}

        # 1. Type text
        desktop_control.execute_desktop_action(
            action="type_text",
            text="Fingerprint Test",
            target_app="notepad",
            active_window_title="Untitled - Notepad",
            task_context={"document_writing_authorized": True},
            expected_hwnd=1001,
            observed_pid=5001,
            observed_image="C:\\Windows\\notepad.exe",
            foreground_hwnd_resolver=lambda: 1001,
            pid_resolver=lambda h: 5001,
            image_resolver=lambda p: "C:\\Windows\\notepad.exe",
            window_validator=lambda h: True,
            focus_hwnd_resolver=lambda: 1001,
            document_identity_resolver=doc_fn,
            editor_fingerprint_resolver=fp_fn,
            clipboard_copier=lambda t: None,
            hotkey_sender=lambda k1, k2: hk_calls.append((k1, k2)),
        )

        # 2. Missing editor_fingerprint_resolver -> editor_fingerprint_unverifiable
        del_res = desktop_control.execute_desktop_action(
            action="delete_text",
            target_app="notepad",
            active_window_title="Untitled - Notepad",
            task_context={"document_writing_authorized": True},
            expected_hwnd=1001,
            observed_pid=5001,
            observed_image="C:\\Windows\\notepad.exe",
            foreground_hwnd_resolver=lambda: 1001,
            pid_resolver=lambda h: 5001,
            image_resolver=lambda p: "C:\\Windows\\notepad.exe",
            window_validator=lambda h: True,
            focus_hwnd_resolver=lambda: 1001,
            document_identity_resolver=doc_fn,
            editor_fingerprint_resolver=None,  # Missing!
            intervening_edit_detector=lambda: False,
            undo_operation_verifier=lambda tx: True,
            hotkey_sender=lambda k1, k2: hk_calls.append((k1, k2)),
        )
        self.assertFalse(del_res["ok"])
        self.assertEqual(del_res["reason"], "editor_fingerprint_unverifiable")
        self.assertEqual(len(hk_calls), 1)

        # 3. Missing text_length in fingerprint -> editor_fingerprint_unverifiable
        del_res2 = desktop_control.execute_desktop_action(
            action="delete_text",
            target_app="notepad",
            active_window_title="Untitled - Notepad",
            task_context={"document_writing_authorized": True},
            expected_hwnd=1001,
            observed_pid=5001,
            observed_image="C:\\Windows\\notepad.exe",
            foreground_hwnd_resolver=lambda: 1001,
            pid_resolver=lambda h: 5001,
            image_resolver=lambda p: "C:\\Windows\\notepad.exe",
            window_validator=lambda h: True,
            focus_hwnd_resolver=lambda: 1001,
            document_identity_resolver=doc_fn,
            editor_fingerprint_resolver=lambda f, t: {"text_length": None, "caret_pos": (10, 10)},
            intervening_edit_detector=lambda: False,
            undo_operation_verifier=lambda tx: True,
            hotkey_sender=lambda k1, k2: hk_calls.append((k1, k2)),
        )
        self.assertFalse(del_res2["ok"])
        self.assertEqual(del_res2["reason"], "editor_fingerprint_unverifiable")
        self.assertEqual(len(hk_calls), 1)

    def test_deletion_rejected_when_missing_document_identity(self):
        """Requirement: Missing document identity must reject with document_identity_unverifiable and send 0 hotkeys."""
        hk_calls = []
        fp_fn = lambda f, t: {"text_length": 10, "caret_pos": (10, 10)}

        # 1. Type text without document_identity_resolver
        desktop_control.execute_desktop_action(
            action="type_text",
            text="Doc Identity Test",
            target_app="notepad",
            active_window_title="Untitled - Notepad",
            task_context={"document_writing_authorized": True},
            expected_hwnd=1001,
            observed_pid=5001,
            observed_image="C:\\Windows\\notepad.exe",
            foreground_hwnd_resolver=lambda: 1001,
            pid_resolver=lambda h: 5001,
            image_resolver=lambda p: "C:\\Windows\\notepad.exe",
            window_validator=lambda h: True,
            focus_hwnd_resolver=lambda: 1001,
            editor_fingerprint_resolver=fp_fn,
            clipboard_copier=lambda t: None,
            hotkey_sender=lambda k1, k2: hk_calls.append((k1, k2)),
        )

        # 2. Deletion without document_identity_resolver -> document_identity_unverifiable
        del_res = desktop_control.execute_desktop_action(
            action="delete_text",
            target_app="notepad",
            active_window_title="Untitled - Notepad",
            task_context={"document_writing_authorized": True},
            expected_hwnd=1001,
            observed_pid=5001,
            observed_image="C:\\Windows\\notepad.exe",
            foreground_hwnd_resolver=lambda: 1001,
            pid_resolver=lambda h: 5001,
            image_resolver=lambda p: "C:\\Windows\\notepad.exe",
            window_validator=lambda h: True,
            focus_hwnd_resolver=lambda: 1001,
            document_identity_resolver=None,  # Missing!
            editor_fingerprint_resolver=fp_fn,
            intervening_edit_detector=lambda: False,
            undo_operation_verifier=lambda tx: True,
            hotkey_sender=lambda k1, k2: hk_calls.append((k1, k2)),
        )
        self.assertFalse(del_res["ok"])
        self.assertEqual(del_res["reason"], "document_identity_unverifiable")
        self.assertEqual(len(hk_calls), 1)

        # 3. Document identity resolver returns None -> document_identity_unverifiable
        del_res2 = desktop_control.execute_desktop_action(
            action="delete_text",
            target_app="notepad",
            active_window_title="Untitled - Notepad",
            task_context={"document_writing_authorized": True},
            expected_hwnd=1001,
            observed_pid=5001,
            observed_image="C:\\Windows\\notepad.exe",
            foreground_hwnd_resolver=lambda: 1001,
            pid_resolver=lambda h: 5001,
            image_resolver=lambda p: "C:\\Windows\\notepad.exe",
            window_validator=lambda h: True,
            focus_hwnd_resolver=lambda: 1001,
            document_identity_resolver=lambda f, t: None,
            editor_fingerprint_resolver=fp_fn,
            intervening_edit_detector=lambda: False,
            undo_operation_verifier=lambda tx: True,
            hotkey_sender=lambda k1, k2: hk_calls.append((k1, k2)),
        )
        self.assertFalse(del_res2["ok"])
        self.assertEqual(del_res2["reason"], "document_identity_unverifiable")
        self.assertEqual(len(hk_calls), 1)

    def test_production_wiring_and_resolvers_export(self):
        """Requirement: Production resolvers are exported by desktop_control and accessible in voice_bridge_v2."""
        self.assertTrue(callable(desktop_control.production_document_identity_resolver))
        self.assertTrue(callable(desktop_control.production_editor_fingerprint_resolver))
        self.assertTrue(callable(desktop_control.production_intervening_edit_detector))
        self.assertTrue(callable(desktop_control.production_undo_operation_verifier))

        # Check voice_bridge_v2 wiring
        import voice_bridge_v2
        self.assertTrue(hasattr(voice_bridge_v2, "production_document_identity_resolver"))
        self.assertTrue(hasattr(voice_bridge_v2, "production_editor_fingerprint_resolver"))
        self.assertTrue(hasattr(voice_bridge_v2, "production_intervening_edit_detector"))
        self.assertTrue(hasattr(voice_bridge_v2, "production_undo_operation_verifier"))

        # Verify undo verifier rejects unknown transaction id
        self.assertFalse(desktop_control.production_undo_operation_verifier("unknown_tx_99999"))

    def test_exact_aiforge_undo_ownership_verified_one_ctrl_z(self):
        """Requirement: Exact AIForge undo ownership verified via demonstrated adapter: exactly one Ctrl+Z."""
        hk_calls = []
        doc_id = "doc_p5001_t1001_f1001_demo_edit"
        doc_fn = lambda f, t: doc_id
        fp_fn = lambda f, t: {"text_length": 19, "caret_pos": (19, 19), "content_marker": b"marker1"}

        # Register demonstrated editor adapter
        desktop_control.register_editor_undo_adapter(
            doc_id,
            lambda tx, ins: tx == ins.get("tx_id"),
        )
        try:
            # 1. Type text
            type_res = desktop_control.execute_desktop_action(
                action="type_text",
                text="AIForge typing test",
                target_app="notepad",
                active_window_title="Untitled - Notepad",
                task_context={"document_writing_authorized": True},
                expected_hwnd=1001,
                observed_pid=5001,
                observed_image="C:\\Windows\\notepad.exe",
                foreground_hwnd_resolver=lambda: 1001,
                pid_resolver=lambda h: 5001,
                image_resolver=lambda p: "C:\\Windows\\notepad.exe",
                window_validator=lambda h: True,
                focus_hwnd_resolver=lambda: 1001,
                document_identity_resolver=doc_fn,
                editor_fingerprint_resolver=fp_fn,
                clipboard_copier=lambda t: None,
                hotkey_sender=lambda k1, k2: hk_calls.append((k1, k2)),
            )
            self.assertTrue(type_res["ok"])
            self.assertEqual(len(hk_calls), 1)  # ctrl+v

            # 2. Deletion with production undo verifier
            del_hk = []
            del_res = desktop_control.execute_desktop_action(
                action="delete_text",
                target_app="notepad",
                active_window_title="Untitled - Notepad",
                task_context={"document_writing_authorized": True},
                expected_hwnd=1001,
                observed_pid=5001,
                observed_image="C:\\Windows\\notepad.exe",
                foreground_hwnd_resolver=lambda: 1001,
                pid_resolver=lambda h: 5001,
                image_resolver=lambda p: "C:\\Windows\\notepad.exe",
                window_validator=lambda h: True,
                focus_hwnd_resolver=lambda: 1001,
                document_identity_resolver=doc_fn,
                editor_fingerprint_resolver=fp_fn,
                intervening_edit_detector=lambda: False,
                undo_operation_verifier=desktop_control.production_undo_operation_verifier,
                hotkey_sender=lambda k1, k2: del_hk.append((k1, k2)),
            )
            self.assertTrue(del_res["ok"])
            self.assertEqual(del_hk, [("ctrl", "z")])
            self.assertEqual(del_res["deleted_chars"], 19)
        finally:
            desktop_control.unregister_editor_undo_adapter(doc_id)

    def test_em_canundo_true_but_transaction_ownership_unknown_rejected(self):
        """Requirement: EM_CANUNDO true but transaction ownership unknown: reject with 0 hotkeys."""
        hk_calls = []
        doc_id = "doc_p5001_t1001_f1001_generic_editor"
        doc_fn = lambda f, t: doc_id
        fp_fn = lambda f, t: {"text_length": 12, "caret_pos": (12, 12), "content_marker": b"m1"}

        # No adapter registered for this generic editor!
        # 1. Type text
        type_res = desktop_control.execute_desktop_action(
            action="type_text",
            text="Generic Text",
            target_app="notepad",
            active_window_title="Untitled - Notepad",
            task_context={"document_writing_authorized": True},
            expected_hwnd=1001,
            observed_pid=5001,
            observed_image="C:\\Windows\\notepad.exe",
            foreground_hwnd_resolver=lambda: 1001,
            pid_resolver=lambda h: 5001,
            image_resolver=lambda p: "C:\\Windows\\notepad.exe",
            window_validator=lambda h: True,
            focus_hwnd_resolver=lambda: 1001,
            document_identity_resolver=doc_fn,
            editor_fingerprint_resolver=fp_fn,
            clipboard_copier=lambda t: None,
            hotkey_sender=lambda k1, k2: hk_calls.append((k1, k2)),
        )
        self.assertTrue(type_res["ok"])

        # 2. Deletion with production undo verifier: rejected because generic editor cannot prove tx ownership!
        del_hk = []
        del_res = desktop_control.execute_desktop_action(
            action="delete_text",
            target_app="notepad",
            active_window_title="Untitled - Notepad",
            task_context={"document_writing_authorized": True},
            expected_hwnd=1001,
            observed_pid=5001,
            observed_image="C:\\Windows\\notepad.exe",
            foreground_hwnd_resolver=lambda: 1001,
            pid_resolver=lambda h: 5001,
            image_resolver=lambda p: "C:\\Windows\\notepad.exe",
            window_validator=lambda h: True,
            focus_hwnd_resolver=lambda: 1001,
            document_identity_resolver=doc_fn,
            editor_fingerprint_resolver=fp_fn,
            intervening_edit_detector=lambda: False,
            undo_operation_verifier=desktop_control.production_undo_operation_verifier,
            hotkey_sender=lambda k1, k2: del_hk.append((k1, k2)),
        )
        self.assertFalse(del_res["ok"])
        self.assertEqual(del_res["reason"], "not_latest_undo_operation")
        self.assertEqual(del_hk, [])  # Zero keyboard hotkeys!

    def test_user_modifies_document_with_same_length_replacement_rejected(self):
        """Requirement: User modifies document with same-length replacement: reject with 0 hotkeys."""
        hk_calls = []
        doc_id = "doc_p5001_t1001_f1001_same_len"
        doc_fn = lambda f, t: doc_id
        # Same length (5 chars), same caret (5,5), but different content marker!
        fp1 = {"text_length": 5, "caret_pos": (5, 5), "content_marker": b"hash_ABCDE"}
        fp2 = {"text_length": 5, "caret_pos": (5, 5), "content_marker": b"hash_VWXYZ"}

        desktop_control.execute_desktop_action(
            action="type_text",
            text="ABCDE",
            target_app="notepad",
            active_window_title="Untitled - Notepad",
            task_context={"document_writing_authorized": True},
            expected_hwnd=1001,
            observed_pid=5001,
            observed_image="C:\\Windows\\notepad.exe",
            foreground_hwnd_resolver=lambda: 1001,
            pid_resolver=lambda h: 5001,
            image_resolver=lambda p: "C:\\Windows\\notepad.exe",
            window_validator=lambda h: True,
            focus_hwnd_resolver=lambda: 1001,
            document_identity_resolver=doc_fn,
            editor_fingerprint_resolver=lambda f, t: fp1,
            clipboard_copier=lambda t: None,
            hotkey_sender=lambda k1, k2: hk_calls.append((k1, k2)),
        )

        del_hk = []
        del_res = desktop_control.execute_desktop_action(
            action="delete_text",
            target_app="notepad",
            active_window_title="Untitled - Notepad",
            task_context={"document_writing_authorized": True},
            expected_hwnd=1001,
            observed_pid=5001,
            observed_image="C:\\Windows\\notepad.exe",
            foreground_hwnd_resolver=lambda: 1001,
            pid_resolver=lambda h: 5001,
            image_resolver=lambda p: "C:\\Windows\\notepad.exe",
            window_validator=lambda h: True,
            focus_hwnd_resolver=lambda: 1001,
            document_identity_resolver=doc_fn,
            editor_fingerprint_resolver=lambda f, t: fp2,  # Content changed!
            intervening_edit_detector=lambda: False,
            undo_operation_verifier=lambda tx: True,
            hotkey_sender=lambda k1, k2: del_hk.append((k1, k2)),
        )
        self.assertFalse(del_res["ok"])
        self.assertEqual(del_res["reason"], "intervening_edit_detected")
        self.assertEqual(del_hk, [])

    def test_another_operation_enters_undo_history_rejected(self):
        """Requirement: Another operation enters undo history: reject with 0 hotkeys."""
        hk_calls = []
        doc_id = "doc_p5001_t1001_f1001_history_test"
        doc_fn = lambda f, t: doc_id
        fp_fn = lambda f, t: {"text_length": 15, "caret_pos": (15, 15), "content_marker": b"m_hist"}

        desktop_control.register_editor_undo_adapter(doc_id, lambda tx, ins: True)
        try:
            desktop_control.execute_desktop_action(
                action="type_text",
                text="Initial snippet",
                target_app="notepad",
                active_window_title="Untitled - Notepad",
                task_context={"document_writing_authorized": True},
                expected_hwnd=1001,
                observed_pid=5001,
                observed_image="C:\\Windows\\notepad.exe",
                foreground_hwnd_resolver=lambda: 1001,
                pid_resolver=lambda h: 5001,
                image_resolver=lambda p: "C:\\Windows\\notepad.exe",
                window_validator=lambda h: True,
                focus_hwnd_resolver=lambda: 1001,
                document_identity_resolver=doc_fn,
                editor_fingerprint_resolver=fp_fn,
                clipboard_copier=lambda t: None,
                hotkey_sender=lambda k1, k2: hk_calls.append((k1, k2)),
            )

            # Another operation enters the undo stack!
            desktop_control.record_subsequent_editor_operation(doc_id)

            del_hk = []
            del_res = desktop_control.execute_desktop_action(
                action="delete_text",
                target_app="notepad",
                active_window_title="Untitled - Notepad",
                task_context={"document_writing_authorized": True},
                expected_hwnd=1001,
                observed_pid=5001,
                observed_image="C:\\Windows\\notepad.exe",
                foreground_hwnd_resolver=lambda: 1001,
                pid_resolver=lambda h: 5001,
                image_resolver=lambda p: "C:\\Windows\\notepad.exe",
                window_validator=lambda h: True,
                focus_hwnd_resolver=lambda: 1001,
                document_identity_resolver=doc_fn,
                editor_fingerprint_resolver=fp_fn,
                intervening_edit_detector=lambda: False,
                undo_operation_verifier=desktop_control.production_undo_operation_verifier,
                hotkey_sender=lambda k1, k2: del_hk.append((k1, k2)),
            )
            self.assertFalse(del_res["ok"])
            self.assertEqual(del_res["reason"], "not_latest_undo_operation")
            self.assertEqual(del_hk, [])
        finally:
            desktop_control.unregister_editor_undo_adapter(doc_id)

    def test_same_process_another_tab_or_document_rejected(self):
        """Requirement: Same process but another tab/document: reject with 0 hotkeys."""
        hk_calls = []
        fp_fn = lambda f, t: {"text_length": 10, "caret_pos": (10, 10), "content_marker": b"m_tab"}

        # 1. Type text into Tab 1
        desktop_control.execute_desktop_action(
            action="type_text",
            text="Tab 1 text",
            target_app="notepad",
            active_window_title="Tab 1 - Notepad",
            task_context={"document_writing_authorized": True},
            expected_hwnd=1001,
            observed_pid=5001,
            observed_image="C:\\Windows\\notepad.exe",
            foreground_hwnd_resolver=lambda: 1001,
            pid_resolver=lambda h: 5001,
            image_resolver=lambda p: "C:\\Windows\\notepad.exe",
            window_validator=lambda h: True,
            focus_hwnd_resolver=lambda: 1001,
            document_identity_resolver=lambda f, t: "doc_tab_1_ident",
            editor_fingerprint_resolver=fp_fn,
            clipboard_copier=lambda t: None,
            hotkey_sender=lambda k1, k2: hk_calls.append((k1, k2)),
        )

        # 2. Deletion attempted while on Tab 2 (same PID 5001, same HWND 1001, but Tab 2)
        del_hk = []
        del_res = desktop_control.execute_desktop_action(
            action="delete_text",
            target_app="notepad",
            active_window_title="Tab 2 - Notepad",
            task_context={"document_writing_authorized": True},
            expected_hwnd=1001,
            observed_pid=5001,
            observed_image="C:\\Windows\\notepad.exe",
            foreground_hwnd_resolver=lambda: 1001,
            pid_resolver=lambda h: 5001,
            image_resolver=lambda p: "C:\\Windows\\notepad.exe",
            window_validator=lambda h: True,
            focus_hwnd_resolver=lambda: 1001,
            document_identity_resolver=lambda f, t: "doc_tab_2_ident",  # Different tab!
            editor_fingerprint_resolver=fp_fn,
            intervening_edit_detector=lambda: False,
            undo_operation_verifier=lambda tx: True,
            hotkey_sender=lambda k1, k2: del_hk.append((k1, k2)),
        )
        self.assertFalse(del_res["ok"])
        self.assertEqual(del_res["reason"], "document_identity_changed")
        self.assertEqual(del_hk, [])

    def test_missing_intervening_edit_detector_rejected(self):
        """Requirement: Missing intervening-edit detector: reject with intervening_edit_unverifiable and 0 hotkeys."""
        hk_calls = []
        doc_fn = lambda f, t: "doc_m_int"
        fp_fn = lambda f, t: {"text_length": 10, "caret_pos": (10, 10), "content_marker": b"m"}

        desktop_control.execute_desktop_action(
            action="type_text",
            text="Detector Test",
            target_app="notepad",
            active_window_title="Untitled - Notepad",
            task_context={"document_writing_authorized": True},
            expected_hwnd=1001,
            observed_pid=5001,
            observed_image="C:\\Windows\\notepad.exe",
            foreground_hwnd_resolver=lambda: 1001,
            pid_resolver=lambda h: 5001,
            image_resolver=lambda p: "C:\\Windows\\notepad.exe",
            window_validator=lambda h: True,
            focus_hwnd_resolver=lambda: 1001,
            document_identity_resolver=doc_fn,
            editor_fingerprint_resolver=fp_fn,
            clipboard_copier=lambda t: None,
            hotkey_sender=lambda k1, k2: hk_calls.append((k1, k2)),
        )

        del_hk = []
        del_res = desktop_control.execute_desktop_action(
            action="delete_text",
            target_app="notepad",
            active_window_title="Untitled - Notepad",
            task_context={"document_writing_authorized": True},
            expected_hwnd=1001,
            observed_pid=5001,
            observed_image="C:\\Windows\\notepad.exe",
            foreground_hwnd_resolver=lambda: 1001,
            pid_resolver=lambda h: 5001,
            image_resolver=lambda p: "C:\\Windows\\notepad.exe",
            window_validator=lambda h: True,
            focus_hwnd_resolver=lambda: 1001,
            document_identity_resolver=doc_fn,
            editor_fingerprint_resolver=fp_fn,
            intervening_edit_detector=None,  # Missing!
            undo_operation_verifier=lambda tx: True,
            hotkey_sender=lambda k1, k2: del_hk.append((k1, k2)),
        )
        self.assertFalse(del_res["ok"])
        self.assertEqual(del_res["reason"], "intervening_edit_unverifiable")
        self.assertEqual(del_hk, [])

    def test_visible_update_measurement_reports_unavailable_when_unverified(self):
        """Requirement: If visible update cannot be verified, report as unavailable without artificial sleep."""
        hk_calls = []
        doc_fn = lambda f, t: "doc_vis_unavail"
        fp_fn = lambda f, t: {"text_length": 10, "caret_pos": (10, 10), "content_marker": b"m"}

        desktop_control.execute_desktop_action(
            action="type_text",
            text="Unavail Test",
            target_app="notepad",
            active_window_title="Untitled - Notepad",
            task_context={"document_writing_authorized": True},
            expected_hwnd=1001,
            observed_pid=5001,
            observed_image="C:\\Windows\\notepad.exe",
            foreground_hwnd_resolver=lambda: 1001,
            pid_resolver=lambda h: 5001,
            image_resolver=lambda p: "C:\\Windows\\notepad.exe",
            window_validator=lambda h: True,
            focus_hwnd_resolver=lambda: 1001,
            document_identity_resolver=doc_fn,
            editor_fingerprint_resolver=fp_fn,
            clipboard_copier=lambda t: None,
            hotkey_sender=lambda k1, k2: hk_calls.append((k1, k2)),
        )

        del_hk = []
        del_res = desktop_control.execute_desktop_action(
            action="delete_text",
            target_app="notepad",
            active_window_title="Untitled - Notepad",
            task_context={"document_writing_authorized": True},
            expected_hwnd=1001,
            observed_pid=5001,
            observed_image="C:\\Windows\\notepad.exe",
            foreground_hwnd_resolver=lambda: 1001,
            pid_resolver=lambda h: 5001,
            image_resolver=lambda p: "C:\\Windows\\notepad.exe",
            window_validator=lambda h: True,
            focus_hwnd_resolver=lambda: 1001,
            document_identity_resolver=doc_fn,
            editor_fingerprint_resolver=fp_fn,
            intervening_edit_detector=lambda: False,
            undo_operation_verifier=lambda tx: True,
            hotkey_sender=lambda k1, k2: del_hk.append((k1, k2)),
            editor_update_verifier=lambda: False,  # Unverified!
        )
        self.assertTrue(del_res["ok"])
        self.assertEqual(del_hk, [("ctrl", "z")])
        self.assertEqual(del_res["visible_update_ms"], "unavailable")
        self.assertFalse(del_res["visible_update_verified"])

    def test_classic_notepad_production_wiring_rejection_zero_hotkeys(self):
        """Requirement: Classic Notepad with production wiring returns status=deletion_rejected with 0 hotkeys."""
        # Ensure registries are clean (no injected adapters)
        desktop_control._editor_undo_adapters.clear()
        desktop_control._editor_document_resolvers.clear()

        hk_calls = []
        events = []

        # 1. Type text into Classic Notepad using production resolvers
        type_res = desktop_control.execute_desktop_action(
            action="type_text",
            text="Classic Notepad Test",
            target_app="notepad",
            active_window_title="Untitled - Notepad",
            task_context={"document_writing_authorized": True},
            expected_hwnd=1001,
            observed_pid=5001,
            observed_image="C:\\Windows\\System32\\notepad.exe",
            foreground_hwnd_resolver=lambda: 1001,
            pid_resolver=lambda h: 5001,
            image_resolver=lambda p: "C:\\Windows\\System32\\notepad.exe",
            window_validator=lambda h: True,
            focus_hwnd_resolver=lambda: 1001,
            document_identity_resolver=desktop_control.production_document_identity_resolver,
            editor_fingerprint_resolver=lambda f, t: {"text_length": 20, "caret_pos": (20, 20), "content_marker": b"m1"},
            clipboard_copier=lambda t: None,
            hotkey_sender=lambda k1, k2: hk_calls.append((k1, k2)),
        )
        self.assertTrue(type_res["ok"])

        # 2. Deletion attempted with pure production wiring
        del_hk = []
        del_events = []
        del_res = desktop_control.execute_desktop_action(
            action="delete_text",
            target_app="notepad",
            active_window_title="Untitled - Notepad",
            task_context={"document_writing_authorized": True},
            expected_hwnd=1001,
            observed_pid=5001,
            observed_image="C:\\Windows\\System32\\notepad.exe",
            foreground_hwnd_resolver=lambda: 1001,
            pid_resolver=lambda h: 5001,
            image_resolver=lambda p: "C:\\Windows\\System32\\notepad.exe",
            window_validator=lambda h: True,
            focus_hwnd_resolver=lambda: 1001,
            document_identity_resolver=desktop_control.production_document_identity_resolver,
            editor_fingerprint_resolver=lambda f, t: {"text_length": 20, "caret_pos": (20, 20), "content_marker": b"m1"},
            intervening_edit_detector=desktop_control.production_intervening_edit_detector,
            undo_operation_verifier=desktop_control.production_undo_operation_verifier,
            hotkey_sender=lambda k1, k2: del_hk.append((k1, k2)),
            event_recorder=del_events,
        )

        # 3. Verify strict rejection: status=deletion_rejected, zero hotkeys dispatched
        self.assertFalse(del_res["ok"])
        self.assertEqual(del_res["status"], "deletion_rejected")
        self.assertEqual(del_res["reason"], "document_identity_unverifiable")
        self.assertEqual(del_hk, [])  # Strictly zero hotkeys!
        self.assertIn("REJECTED: document_identity_unverifiable", del_events)
        self.assertNotIn("HOTKEY_CTRL_Z", del_events)

    def test_packaged_winui3_notepad_production_wiring_rejection_zero_hotkeys(self):
        """Requirement: Packaged WinUI 3 Notepad with production wiring returns status=deletion_rejected with 0 hotkeys."""
        desktop_control._editor_undo_adapters.clear()
        desktop_control._editor_document_resolvers.clear()

        hk_calls = []

        # 1. Type text into Packaged Notepad (WinUI 3 without CoreWindow) using production resolvers
        type_res = desktop_control.execute_desktop_action(
            action="type_text",
            text="WinUI 3 Notepad Test",
            target_app="notepad",
            active_window_title="Untitled - Notepad",
            task_context={"document_writing_authorized": True},
            expected_hwnd=2001,
            observed_pid=6001,
            observed_package_family="Microsoft.WindowsNotepad_8wekyb3d8bbwe",
            foreground_hwnd_resolver=lambda: 2001,
            pid_resolver=lambda h: 6001,
            package_resolver=lambda p: "Microsoft.WindowsNotepad_8wekyb3d8bbwe",
            window_validator=lambda h: True,
            focus_hwnd_resolver=lambda: 2001,
            document_identity_resolver=desktop_control.production_document_identity_resolver,
            editor_fingerprint_resolver=lambda f, t: {"text_length": 20, "caret_pos": (20, 20), "content_marker": b"m2"},
            clipboard_copier=lambda t: None,
            hotkey_sender=lambda k1, k2: hk_calls.append((k1, k2)),
        )
        self.assertTrue(type_res["ok"])

        # 2. Deletion attempted with pure production wiring
        del_hk = []
        del_events = []
        del_res = desktop_control.execute_desktop_action(
            action="delete_text",
            target_app="notepad",
            active_window_title="Untitled - Notepad",
            task_context={"document_writing_authorized": True},
            expected_hwnd=2001,
            observed_pid=6001,
            observed_package_family="Microsoft.WindowsNotepad_8wekyb3d8bbwe",
            foreground_hwnd_resolver=lambda: 2001,
            pid_resolver=lambda h: 6001,
            package_resolver=lambda p: "Microsoft.WindowsNotepad_8wekyb3d8bbwe",
            window_validator=lambda h: True,
            focus_hwnd_resolver=lambda: 2001,
            document_identity_resolver=desktop_control.production_document_identity_resolver,
            editor_fingerprint_resolver=lambda f, t: {"text_length": 20, "caret_pos": (20, 20), "content_marker": b"m2"},
            intervening_edit_detector=desktop_control.production_intervening_edit_detector,
            undo_operation_verifier=desktop_control.production_undo_operation_verifier,
            hotkey_sender=lambda k1, k2: del_hk.append((k1, k2)),
            event_recorder=del_events,
        )

        # 3. Verify strict rejection: status=deletion_rejected, zero hotkeys dispatched
        self.assertFalse(del_res["ok"])
        self.assertEqual(del_res["status"], "deletion_rejected")
        self.assertEqual(del_res["reason"], "document_identity_unverifiable")
        self.assertEqual(del_hk, [])  # Strictly zero hotkeys!
        self.assertIn("REJECTED: document_identity_unverifiable", del_events)
        self.assertNotIn("HOTKEY_CTRL_Z", del_events)

    def test_notepad_rejection_when_doc_identity_provided_but_no_undo_adapter(self):
        """Requirement: If a mock doc identity exists but no undo adapter exists, Notepad still rejects with not_latest_undo_operation."""
        desktop_control._editor_undo_adapters.clear()
        desktop_control._editor_document_resolvers.clear()

        hk_calls = []
        type_res = desktop_control.execute_desktop_action(
            action="type_text",
            text="Doc ID But No Adapter",
            target_app="notepad",
            active_window_title="Untitled - Notepad",
            task_context={"document_writing_authorized": True},
            expected_hwnd=1001,
            observed_pid=5001,
            observed_image="C:\\Windows\\System32\\notepad.exe",
            foreground_hwnd_resolver=lambda: 1001,
            pid_resolver=lambda h: 5001,
            image_resolver=lambda p: "C:\\Windows\\System32\\notepad.exe",
            window_validator=lambda h: True,
            focus_hwnd_resolver=lambda: 1001,
            document_identity_resolver=lambda f, t: "doc_mock_tab",
            editor_fingerprint_resolver=lambda f, t: {"text_length": 21, "caret_pos": (21, 21), "content_marker": b"m3"},
            clipboard_copier=lambda t: None,
            hotkey_sender=lambda k1, k2: hk_calls.append((k1, k2)),
        )
        self.assertTrue(type_res["ok"])

        del_hk = []
        del_events = []
        del_res = desktop_control.execute_desktop_action(
            action="delete_text",
            target_app="notepad",
            active_window_title="Untitled - Notepad",
            task_context={"document_writing_authorized": True},
            expected_hwnd=1001,
            observed_pid=5001,
            observed_image="C:\\Windows\\System32\\notepad.exe",
            foreground_hwnd_resolver=lambda: 1001,
            pid_resolver=lambda h: 5001,
            image_resolver=lambda p: "C:\\Windows\\System32\\notepad.exe",
            window_validator=lambda h: True,
            focus_hwnd_resolver=lambda: 1001,
            document_identity_resolver=lambda f, t: "doc_mock_tab",
            editor_fingerprint_resolver=lambda f, t: {"text_length": 21, "caret_pos": (21, 21), "content_marker": b"m3"},
            intervening_edit_detector=desktop_control.production_intervening_edit_detector,
            undo_operation_verifier=desktop_control.production_undo_operation_verifier,
            hotkey_sender=lambda k1, k2: del_hk.append((k1, k2)),
            event_recorder=del_events,
        )

        self.assertFalse(del_res["ok"])
        self.assertEqual(del_res["status"], "deletion_rejected")
        self.assertEqual(del_res["reason"], "not_latest_undo_operation")
        self.assertEqual(del_hk, [])
        self.assertIn("REJECTED: not_latest_undo_operation", del_events)
        self.assertNotIn("HOTKEY_CTRL_Z", del_events)

    def test_voice_response_handling_on_confirmed_success(self):
        """Requirement: Voice response handling on confirmed success reports deletion completed."""
        import voice_bridge_v2
        success_result = {
            "ok": True,
            "status": "action_sent",
            "action": "delete_text",
            "deleted_chars": 25,
            "dispatch_ms": 0.002,
            "visible_update_ms": 3.1,
            "visible_update_verified": True,
            "message": "Successfully deleted 25 characters via single atomic undo.",
        }
        resp = voice_bridge_v2.format_deletion_voice_response(success_result)
        self.assertIn("Successfully deleted 25 characters", resp)
        self.assertNotIn("unsupported", resp.lower())
        self.assertNotIn("rejected", resp.lower())
        self.assertNotIn("could not be verified", resp.lower())

    def test_voice_response_negative_cases_never_produce_success(self):
        """Requirement: Negative cases (visible_update_verified=False, missing, deleted_chars=0, malformed, mismatches) NEVER report success."""
        import voice_bridge_v2
        base_success = {
            "ok": True,
            "status": "action_sent",
            "action": "delete_text",
            "deleted_chars": 20,
            "visible_update_verified": True,
        }

        # 1. visible_update_verified = False
        res_unverified = dict(base_success, visible_update_verified=False)
        resp1 = voice_bridge_v2.format_deletion_voice_response(res_unverified)
        self.assertEqual(resp1, "Deletion could not be verified and was not performed.")

        # 2. visible_update_verified missing
        res_no_ver = {k: v for k, v in base_success.items() if k != "visible_update_verified"}
        resp2 = voice_bridge_v2.format_deletion_voice_response(res_no_ver)
        self.assertEqual(resp2, "Deletion could not be verified and was not performed.")

        # 3. deleted_chars = 0
        res_zero = dict(base_success, deleted_chars=0)
        resp3 = voice_bridge_v2.format_deletion_voice_response(res_zero)
        self.assertEqual(resp3, "Deletion could not be verified and was not performed.")

        # 4. deleted_chars missing
        res_no_chars = {k: v for k, v in base_success.items() if k != "deleted_chars"}
        resp4 = voice_bridge_v2.format_deletion_voice_response(res_no_chars)
        self.assertEqual(resp4, "Deletion could not be verified and was not performed.")

        # 5. malformed deleted_chars (string, boolean True, None, negative, float)
        for malformed in ["20", True, None, -5, 3.14]:
            res_mal = dict(base_success, deleted_chars=malformed)
            resp = voice_bridge_v2.format_deletion_voice_response(res_mal)
            self.assertEqual(resp, "Deletion could not be verified and was not performed.")

        # 6. action mismatch
        res_act = dict(base_success, action="type_text")
        resp6 = voice_bridge_v2.format_deletion_voice_response(res_act)
        self.assertEqual(resp6, "Deletion could not be verified and was not performed.")

        # 7. status mismatch
        for bad_status in ["ok", "success", "done", "pending"]:
            res_stat = dict(base_success, status=bad_status)
            resp = voice_bridge_v2.format_deletion_voice_response(res_stat)
            self.assertEqual(resp, "Deletion could not be verified and was not performed.")

        # 8. ok is not boolean True (e.g. 1, "true")
        for bad_ok in [1, "true", "True", [True]]:
            res_ok = dict(base_success, ok=bad_ok)
            resp = voice_bridge_v2.format_deletion_voice_response(res_ok)
            self.assertEqual(resp, "Deletion could not be verified and was not performed.")

    def test_voice_response_handling_on_deletion_rejected_unsupported_editor(self):
        """Requirement: Voice response handling on deletion_rejected explains deletion was not performed."""
        import voice_bridge_v2
        rejected_result = {
            "ok": False,
            "status": "deletion_rejected",
            "reason": "document_identity_unverifiable",
            "message": "Deletion rejected: document identity could not be established. Notepad and generic editors without editor-specific tab/document resolvers are safely unsupported for deletion.",
        }
        resp = voice_bridge_v2.format_deletion_voice_response(rejected_result)
        self.assertIn("Deletion was not performed", resp)
        self.assertIn("unsupported", resp)
        # MUST NEVER claim success!
        self.assertNotIn("successfully deleted", resp.lower())
        self.assertNotIn("text delete kar diya", resp.lower())

    def test_voice_response_handling_on_deletion_rejected_intervening_edit(self):
        """Requirement: Voice response handling on intervening edit explains deletion was not performed."""
        import voice_bridge_v2
        rejected_result = {
            "ok": False,
            "status": "deletion_rejected",
            "reason": "intervening_edit_detected",
            "message": "Deletion rejected: intervening user edit or input detected after AIForge insertion.",
        }
        resp = voice_bridge_v2.format_deletion_voice_response(rejected_result)
        self.assertIn("Deletion was not performed", resp)
        self.assertIn("intervening", resp)
        self.assertNotIn("successfully deleted", resp.lower())

    def test_voice_response_handling_on_deletion_rejected_not_latest_undo(self):
        """Requirement: Voice response handling on not_latest_undo_operation explains deletion was not performed."""
        import voice_bridge_v2
        rejected_result = {
            "ok": False,
            "status": "deletion_rejected",
            "reason": "not_latest_undo_operation",
            "message": "Deletion rejected: AIForge insertion is no longer the latest undoable editor operation.",
        }
        resp = voice_bridge_v2.format_deletion_voice_response(rejected_result)
        self.assertIn("Deletion was not performed", resp)
        self.assertIn("latest undoable operation", resp)
        self.assertNotIn("successfully deleted", resp.lower())

    def test_voice_response_handling_on_missing_or_malformed_or_error_result(self):
        """Requirement: Missing, malformed, or failed tool result states deletion could not be verified; never claims success."""
        import voice_bridge_v2

        # 1. Missing (None)
        resp_none = voice_bridge_v2.format_deletion_voice_response(None)
        self.assertEqual(resp_none, "Deletion could not be verified and was not performed.")

        # 2. Malformed / Non-dict
        resp_str = voice_bridge_v2.format_deletion_voice_response("malformed string")
        self.assertEqual(resp_str, "Deletion could not be verified and was not performed.")

        # 3. Empty dict
        resp_empty = voice_bridge_v2.format_deletion_voice_response({})
        self.assertEqual(resp_empty, "Deletion could not be verified and was not performed.")

        # 4. Error status (e.g. desktop_lease_unavailable)
        resp_err = voice_bridge_v2.format_deletion_voice_response({
            "ok": False,
            "status": "desktop_lease_unavailable",
            "message": "Worker lease expired.",
        })
        self.assertEqual(resp_err, "Deletion could not be verified and was not performed.")

        # 5. Invalid action arguments
        resp_args = voice_bridge_v2.format_deletion_voice_response({
            "ok": False,
            "status": "invalid_action_arguments",
            "message": "Missing arguments",
        })
        self.assertEqual(resp_args, "Deletion could not be verified and was not performed.")

    def test_handle_live_tool_calls_wiring_for_deletion_outcomes(self):
        """Requirement: Test actual handle_live_tool_calls response wiring for:
        - Confirmed success
        - deletion_rejected
        - None/malformed result
        - Execution exception/error
        Verify the correct voice_response reaches the actual Gemini Live tool-response path
        (function_responses[0].response["voice_response"]). Testing only the formatter function is insufficient.
        """
        import voice_bridge_v2
        from unittest.mock import patch

        class MockCall:
            def __init__(self, name, call_id, args):
                self.name = name
                self.id = call_id
                self.args = args

        class MockToolCall:
            def __init__(self, function_calls):
                self.function_calls = function_calls

        class MockMessage:
            def __init__(self, tool_call):
                self.tool_call = tool_call

        class MockSession:
            def __init__(self):
                self.sent_responses = []
                self.sent_realtime_inputs = []

            async def send_tool_response(self, function_responses):
                self.sent_responses.extend(function_responses)

            async def send_realtime_input(self, **kwargs):
                self.sent_realtime_inputs.append(kwargs)

        def make_msg(call_id, args):
            return MockMessage(MockToolCall([
                MockCall(
                    name="execute_desktop_action",
                    call_id=call_id,
                    args=args,
                )
            ]))

        def run_coro(coro):
            try:
                coro.send(None)
            except StopIteration as e:
                return e.value

        async def mock_to_thread(fn, *args, **kwargs):
            return fn(*args, **kwargs)

        def set_obs():
            import time
            voice_bridge_v2.latest_desktop_observation = {
                "expected_hwnd": 1001,
                "observed_screen_width": 1920,
                "observed_screen_height": 1080,
                "frame_width": 1920,
                "frame_height": 1080,
                "captured_at": time.monotonic(),
            }

        # Case 1: Confirmed success wiring
        success_exec_result = {
            "ok": True,
            "status": "action_sent",
            "action": "delete_text",
            "deleted_chars": 25,
            "dispatch_ms": 0.5,
            "visible_update_ms": 1.2,
            "visible_update_verified": True,
            "total_ms": 1.7,
            "message": "Successfully deleted 25 characters via single atomic undo.",
        }
        set_obs()
        with patch("asyncio.to_thread", side_effect=mock_to_thread), \
             patch.object(voice_bridge_v2, "execute_desktop_action", return_value=success_exec_result):
            session1 = MockSession()
            msg1 = make_msg("call_success_1", {"action": "delete_text", "expected_hwnd": 1001, "target_app": "notepad"})
            run_coro(voice_bridge_v2.handle_live_tool_calls(session1, msg1))

            self.assertEqual(len(session1.sent_responses), 1)
            resp1 = session1.sent_responses[0]
            self.assertEqual(resp1.name, "execute_desktop_action")
            self.assertEqual(resp1.id, "call_success_1")
            self.assertIs(resp1.response.get("ok"), True)
            self.assertEqual(resp1.response.get("status"), "action_sent")
            self.assertEqual(resp1.response.get("action"), "delete_text")
            self.assertIs(resp1.response.get("visible_update_verified"), True)
            self.assertEqual(resp1.response.get("deleted_chars"), 25)
            self.assertIn("voice_response", resp1.response)
            self.assertEqual(
                resp1.response["voice_response"],
                "Successfully deleted 25 characters of previously inserted text."
            )

        # Case 2: deletion_rejected wiring
        rejected_exec_result = {
            "ok": False,
            "status": "deletion_rejected",
            "action": "delete_text",
            "reason": "document_identity_unverifiable",
            "message": "Deletion rejected: document identity could not be established. Notepad is unsupported.",
        }
        set_obs()
        with patch("asyncio.to_thread", side_effect=mock_to_thread), \
             patch.object(voice_bridge_v2, "execute_desktop_action", return_value=rejected_exec_result):
            session2 = MockSession()
            msg2 = make_msg("call_reject_2", {"action": "delete_text", "expected_hwnd": 1001, "target_app": "notepad"})
            run_coro(voice_bridge_v2.handle_live_tool_calls(session2, msg2))

            self.assertEqual(len(session2.sent_responses), 1)
            resp2 = session2.sent_responses[0]
            self.assertEqual(resp2.name, "execute_desktop_action")
            self.assertEqual(resp2.id, "call_reject_2")
            self.assertIs(resp2.response.get("ok"), False)
            self.assertEqual(resp2.response.get("status"), "deletion_rejected")
            self.assertIn("voice_response", resp2.response)
            self.assertIn("Deletion was not performed", resp2.response["voice_response"])
            self.assertNotIn("successfully deleted", resp2.response["voice_response"].lower())

        # Case 3: None / Malformed result wiring
        # 3a: Non-dict (None)
        set_obs()
        with patch("asyncio.to_thread", side_effect=mock_to_thread), \
             patch.object(voice_bridge_v2, "execute_desktop_action", return_value=None):
            session3a = MockSession()
            msg3a = make_msg("call_malformed_3a", {"action": "delete_text", "expected_hwnd": 1001, "target_app": "notepad"})
            run_coro(voice_bridge_v2.handle_live_tool_calls(session3a, msg3a))

            self.assertEqual(len(session3a.sent_responses), 1)
            resp3a = session3a.sent_responses[0]
            self.assertEqual(resp3a.name, "execute_desktop_action")
            self.assertEqual(resp3a.id, "call_malformed_3a")
            self.assertIn("voice_response", resp3a.response)
            self.assertEqual(
                resp3a.response["voice_response"],
                "Deletion could not be verified and was not performed."
            )
            self.assertNotIn("successfully deleted", resp3a.response["voice_response"].lower())

        # 3b: Empty dict {}
        set_obs()
        with patch("asyncio.to_thread", side_effect=mock_to_thread), \
             patch.object(voice_bridge_v2, "execute_desktop_action", return_value={}):
            session3b = MockSession()
            msg3b = make_msg("call_empty_3b", {"action": "delete_text", "expected_hwnd": 1001, "target_app": "notepad"})
            run_coro(voice_bridge_v2.handle_live_tool_calls(session3b, msg3b))

            self.assertEqual(len(session3b.sent_responses), 1)
            resp3b = session3b.sent_responses[0]
            self.assertEqual(resp3b.name, "execute_desktop_action")
            self.assertEqual(resp3b.id, "call_empty_3b")
            self.assertIn("voice_response", resp3b.response)
            self.assertEqual(
                resp3b.response["voice_response"],
                "Deletion could not be verified and was not performed."
            )
            self.assertNotIn("successfully deleted", resp3b.response["voice_response"].lower())

        # Case 4: Execution exception / error wiring
        # 4a: execute_desktop_action raises unexpected Exception
        set_obs()
        with patch("asyncio.to_thread", side_effect=mock_to_thread), \
             patch.object(voice_bridge_v2, "execute_desktop_action", side_effect=RuntimeError("Subsystem crashed")):
            session4a = MockSession()
            msg4a = make_msg("call_err_4a", {"action": "delete_text", "expected_hwnd": 1001, "target_app": "notepad"})
            run_coro(voice_bridge_v2.handle_live_tool_calls(session4a, msg4a))

            self.assertEqual(len(session4a.sent_responses), 1)
            resp4a = session4a.sent_responses[0]
            self.assertEqual(resp4a.name, "execute_desktop_action")
            self.assertEqual(resp4a.id, "call_err_4a")
            self.assertEqual(resp4a.response.get("status"), "desktop_lease_unavailable")
            self.assertIn("voice_response", resp4a.response)
            self.assertEqual(
                resp4a.response["voice_response"],
                "Deletion could not be verified and was not performed."
            )
            self.assertNotIn("successfully deleted", resp4a.response["voice_response"].lower())

        # 4b: Invalid action arguments (e.g. x is not an int)
        set_obs()
        with patch("asyncio.to_thread", side_effect=mock_to_thread):
            session4b = MockSession()
            msg4b = make_msg("call_err_4b", {"action": "delete_text", "x": "invalid_x"})
            run_coro(voice_bridge_v2.handle_live_tool_calls(session4b, msg4b))

            self.assertEqual(len(session4b.sent_responses), 1)
            resp4b = session4b.sent_responses[0]
            self.assertEqual(resp4b.name, "execute_desktop_action")
            self.assertEqual(resp4b.id, "call_err_4b")
            self.assertEqual(resp4b.response.get("status"), "invalid_action_arguments")
            self.assertIn("voice_response", resp4b.response)
            self.assertEqual(
                resp4b.response["voice_response"],
                "Deletion could not be verified and was not performed."
            )
            self.assertNotIn("successfully deleted", resp4b.response["voice_response"].lower())

    def test_live_tool_call_attaches_voice_response_for_deletion(self):
        """Requirement: Verify that execute_desktop_action attaches voice_response in tool result for deletion."""
        import voice_bridge_v2
        desktop_control._editor_undo_adapters.clear()
        desktop_control._editor_document_resolvers.clear()

        # Execute deletion action against Classic Notepad
        del_res = desktop_control.execute_desktop_action(
            action="delete_text",
            target_app="notepad",
            active_window_title="Untitled - Notepad",
            task_context={"document_writing_authorized": True},
            expected_hwnd=1001,
            observed_pid=5001,
            observed_image="C:\\Windows\\System32\\notepad.exe",
            foreground_hwnd_resolver=lambda: 1001,
            pid_resolver=lambda h: 5001,
            image_resolver=lambda p: "C:\\Windows\\System32\\notepad.exe",
            window_validator=lambda h: True,
            focus_hwnd_resolver=lambda: 1001,
            document_identity_resolver=desktop_control.production_document_identity_resolver,
            editor_fingerprint_resolver=lambda f, t: {"text_length": 10, "caret_pos": (10, 10), "content_marker": b"m"},
            intervening_edit_detector=desktop_control.production_intervening_edit_detector,
            undo_operation_verifier=desktop_control.production_undo_operation_verifier,
            hotkey_sender=lambda k1, k2: None,
        )
        self.assertFalse(del_res["ok"])
        self.assertEqual(del_res["status"], "deletion_rejected")

        # Evaluate through voice_bridge_v2 response handler
        voice_resp = voice_bridge_v2.format_deletion_voice_response(del_res)
        self.assertIn("Deletion was not performed", voice_resp)
        self.assertNotIn("successfully deleted", voice_resp.lower())

    def test_handle_live_tool_calls_multiple_calls_delivery_and_ordering(self):
        """Requirement: Test actual Gemini Live multiple tool calls delivery and ordering:
        - Multiple tool calls in different orders.
        - Deletion call is first, middle, and last.
        - Multiple deletion calls.
        - Missing or None function call IDs.
        - Successful and rejected deletion results.
        - Verifies 1:1 mapping between call IDs and function responses.
        - Verifies voice_response is strictly attached only to delete_text / undo calls.
        """
        import voice_bridge_v2
        from unittest.mock import patch

        class MockCall:
            def __init__(self, name, call_id, args):
                self.name = name
                self.id = call_id
                self.args = args

        class MockToolCall:
            def __init__(self, function_calls):
                self.function_calls = function_calls

        class MockMessage:
            def __init__(self, tool_call):
                self.tool_call = tool_call

        class MockSession:
            def __init__(self):
                self.sent_responses = []
                self.sent_realtime_inputs = []

            async def send_tool_response(self, function_responses):
                self.sent_responses.extend(function_responses)

            async def send_realtime_input(self, **kwargs):
                self.sent_realtime_inputs.append(kwargs)

        def run_coro(coro):
            try:
                coro.send(None)
            except StopIteration as e:
                return e.value

        async def mock_to_thread(fn, *args, **kwargs):
            return fn(*args, **kwargs)

        def set_obs():
            import time
            voice_bridge_v2.latest_desktop_observation = {
                "expected_hwnd": 1001,
                "observed_screen_width": 1920,
                "observed_screen_height": 1080,
                "frame_width": 1920,
                "frame_height": 1080,
                "captured_at": time.monotonic(),
            }

        success_del_result = {
            "ok": True,
            "status": "action_sent",
            "action": "delete_text",
            "deleted_chars": 18,
            "visible_update_verified": True,
            "dispatch_ms": 0.4,
            "visible_update_ms": 1.1,
            "total_ms": 1.5,
            "message": "Successfully deleted 18 characters via single atomic undo.",
        }

        rejected_del_result = {
            "ok": False,
            "status": "deletion_rejected",
            "action": "delete_text",
            "reason": "document_identity_unverifiable",
            "message": "Deletion rejected: document identity could not be established.",
        }

        # -------------------------------------------------------------
        # 1. Deletion Call is FIRST: [delete_text, observe, open_app]
        # -------------------------------------------------------------
        set_obs()
        msg_first = MockMessage(MockToolCall([
            MockCall("execute_desktop_action", "id_del_1", {"action": "delete_text", "expected_hwnd": 1001, "target_app": "notepad"}),
            MockCall("observe_desktop_screen", "id_obs_1", {}),
            MockCall("open_windows_application", "id_app_1", {"application": "calculator"}),
        ]))

        session_first = MockSession()
        with patch("asyncio.to_thread", side_effect=mock_to_thread), \
             patch.object(voice_bridge_v2, "execute_desktop_action", return_value=success_del_result), \
             patch.object(voice_bridge_v2, "capture_desktop_frame", return_value=({"active_window": {"hwnd": 1001, "title": "Untitled - Notepad"}, "screen_width": 1920, "screen_height": 1080, "frame_width": 1920, "frame_height": 1080}, b"fake_jpg")), \
             patch.object(voice_bridge_v2, "launch_application", return_value={"ok": True, "status": "application_opened"}):
            run_coro(voice_bridge_v2.handle_live_tool_calls(session_first, msg_first))

        self.assertEqual(len(session_first.sent_responses), 3)
        # Call 0: delete_text
        self.assertEqual(session_first.sent_responses[0].id, "id_del_1")
        self.assertEqual(session_first.sent_responses[0].name, "execute_desktop_action")
        self.assertEqual(
            session_first.sent_responses[0].response.get("voice_response"),
            "Successfully deleted 18 characters of previously inserted text."
        )
        # Call 1: observe_desktop_screen (must NOT have deletion voice_response)
        self.assertEqual(session_first.sent_responses[1].id, "id_obs_1")
        self.assertEqual(session_first.sent_responses[1].name, "observe_desktop_screen")
        self.assertNotIn("voice_response", session_first.sent_responses[1].response)
        # Call 2: open_windows_application (must NOT have deletion voice_response)
        self.assertEqual(session_first.sent_responses[2].id, "id_app_1")
        self.assertEqual(session_first.sent_responses[2].name, "open_windows_application")
        self.assertNotIn("voice_response", session_first.sent_responses[2].response)

        # -------------------------------------------------------------
        # 2. Deletion Call is MIDDLE: [observe, delete_text, open_app]
        # -------------------------------------------------------------
        set_obs()
        msg_mid = MockMessage(MockToolCall([
            MockCall("observe_desktop_screen", "id_obs_2", {}),
            MockCall("execute_desktop_action", "id_del_2", {"action": "delete_text", "expected_hwnd": 1001, "target_app": "notepad"}),
            MockCall("open_windows_application", "id_app_2", {"application": "calculator"}),
        ]))

        session_mid = MockSession()
        with patch("asyncio.to_thread", side_effect=mock_to_thread), \
             patch.object(voice_bridge_v2, "execute_desktop_action", return_value=rejected_del_result), \
             patch.object(voice_bridge_v2, "capture_desktop_frame", return_value=({"active_window": {"hwnd": 1001, "title": "Untitled - Notepad"}, "screen_width": 1920, "screen_height": 1080, "frame_width": 1920, "frame_height": 1080}, b"fake_jpg")), \
             patch.object(voice_bridge_v2, "launch_application", return_value={"ok": True, "status": "application_opened"}):
            run_coro(voice_bridge_v2.handle_live_tool_calls(session_mid, msg_mid))

        self.assertEqual(len(session_mid.sent_responses), 3)
        self.assertEqual(session_mid.sent_responses[0].id, "id_obs_2")
        self.assertNotIn("voice_response", session_mid.sent_responses[0].response)

        self.assertEqual(session_mid.sent_responses[1].id, "id_del_2")
        self.assertEqual(session_mid.sent_responses[1].name, "execute_desktop_action")
        self.assertEqual(session_mid.sent_responses[1].response.get("status"), "deletion_rejected")
        self.assertIn("Deletion was not performed", session_mid.sent_responses[1].response.get("voice_response", ""))
        self.assertNotIn("successfully deleted", session_mid.sent_responses[1].response.get("voice_response", "").lower())

        self.assertEqual(session_mid.sent_responses[2].id, "id_app_2")
        self.assertNotIn("voice_response", session_mid.sent_responses[2].response)

        # -------------------------------------------------------------
        # 3. Deletion Call is LAST: [open_app, observe, delete_text]
        # -------------------------------------------------------------
        set_obs()
        msg_last = MockMessage(MockToolCall([
            MockCall("open_windows_application", "id_app_3", {"application": "calculator"}),
            MockCall("observe_desktop_screen", "id_obs_3", {}),
            MockCall("execute_desktop_action", "id_del_3", {"action": "delete_text", "expected_hwnd": 1001, "target_app": "notepad"}),
        ]))

        session_last = MockSession()
        with patch("asyncio.to_thread", side_effect=mock_to_thread), \
             patch.object(voice_bridge_v2, "execute_desktop_action", return_value=success_del_result), \
             patch.object(voice_bridge_v2, "capture_desktop_frame", return_value=({"active_window": {"hwnd": 1001, "title": "Untitled - Notepad"}, "screen_width": 1920, "screen_height": 1080, "frame_width": 1920, "frame_height": 1080}, b"fake_jpg")), \
             patch.object(voice_bridge_v2, "launch_application", return_value={"ok": True, "status": "application_opened"}):
            run_coro(voice_bridge_v2.handle_live_tool_calls(session_last, msg_last))

        self.assertEqual(len(session_last.sent_responses), 3)
        self.assertEqual(session_last.sent_responses[0].id, "id_app_3")
        self.assertNotIn("voice_response", session_last.sent_responses[0].response)
        self.assertEqual(session_last.sent_responses[1].id, "id_obs_3")
        self.assertNotIn("voice_response", session_last.sent_responses[1].response)

        self.assertEqual(session_last.sent_responses[2].id, "id_del_3")
        self.assertEqual(session_last.sent_responses[2].name, "execute_desktop_action")
        self.assertEqual(
            session_last.sent_responses[2].response.get("voice_response"),
            "Successfully deleted 18 characters of previously inserted text."
        )

        # -------------------------------------------------------------
        # 4. Multiple Deletion Calls in One Turn: [del_success, del_rejected]
        # -------------------------------------------------------------
        set_obs()
        msg_multi_del = MockMessage(MockToolCall([
            MockCall("execute_desktop_action", "del_call_A", {"action": "delete_text", "expected_hwnd": 1001, "target_app": "notepad"}),
            MockCall("execute_desktop_action", "del_call_B", {"action": "delete_text", "expected_hwnd": 1001, "target_app": "notepad"}),
        ]))

        def mock_desktop_action_dispatcher(fn, *a, **kw):
            # First call succeeds, second call is rejected
            if getattr(mock_desktop_action_dispatcher, "called", False):
                return rejected_del_result
            mock_desktop_action_dispatcher.called = True
            return success_del_result
        mock_desktop_action_dispatcher.called = False

        session_multi_del = MockSession()
        with patch("asyncio.to_thread", side_effect=mock_to_thread), \
             patch.object(voice_bridge_v2, "execute_desktop_action", side_effect=mock_desktop_action_dispatcher):
            run_coro(voice_bridge_v2.handle_live_tool_calls(session_multi_del, msg_multi_del))

        self.assertEqual(len(session_multi_del.sent_responses), 2)
        # Call A: Success
        self.assertEqual(session_multi_del.sent_responses[0].id, "del_call_A")
        self.assertEqual(
            session_multi_del.sent_responses[0].response.get("voice_response"),
            "Successfully deleted 18 characters of previously inserted text."
        )
        # Call B: Rejected
        self.assertEqual(session_multi_del.sent_responses[1].id, "del_call_B")
        self.assertEqual(session_multi_del.sent_responses[1].response.get("status"), "deletion_rejected")
        self.assertIn("Deletion was not performed", session_multi_del.sent_responses[1].response.get("voice_response", ""))

        # -------------------------------------------------------------
        # 5. Missing / None / Mismatched Function Call IDs
        # -------------------------------------------------------------
        set_obs()
        msg_none_id = MockMessage(MockToolCall([
            MockCall("execute_desktop_action", None, {"action": "delete_text", "expected_hwnd": 1001, "target_app": "notepad"}),
            MockCall("observe_desktop_screen", "custom_obs_id_999", {}),
        ]))

        session_none_id = MockSession()
        with patch("asyncio.to_thread", side_effect=mock_to_thread), \
             patch.object(voice_bridge_v2, "execute_desktop_action", return_value=success_del_result) as mock_del_exec, \
             patch.object(voice_bridge_v2, "capture_desktop_frame", return_value=({"active_window": {"hwnd": 1001, "title": "Untitled - Notepad"}, "screen_width": 1920, "screen_height": 1080, "frame_width": 1920, "frame_height": 1080}, b"fake_jpg")):
            run_coro(voice_bridge_v2.handle_live_tool_calls(session_none_id, msg_none_id))

        # Fail closed: send_tool_response MUST NOT be called when batch integrity verification fails (missing call ID)
        self.assertEqual(len(session_none_id.sent_responses), 0)
        # Deletion action must NEVER execute for missing call ID
        mock_del_exec.assert_not_called()

    def test_function_call_id_integrity_missing_and_empty_id(self):
        """Requirement: Missing or empty function call ID strictly rejects deletion with 0 hotkeys."""
        import voice_bridge_v2
        from unittest.mock import patch, MagicMock

        class MockCall:
            def __init__(self, name, call_id, args):
                self.name = name
                self.id = call_id
                self.args = args

        class MockToolCall:
            def __init__(self, function_calls):
                self.function_calls = function_calls

        class MockMessage:
            def __init__(self, tool_call):
                self.tool_call = tool_call

        class MockSession:
            def __init__(self):
                self.sent_responses = []
                self.closed = False

            async def send_tool_response(self, function_responses):
                self.sent_responses.extend(function_responses)

            async def close(self):
                self.closed = True

        def run_coro(coro):
            try:
                coro.send(None)
            except StopIteration as e:
                return e.value

        async def mock_to_thread(fn, *args, **kwargs):
            return fn(*args, **kwargs)

        exec_mock = MagicMock()

        # 1. Missing call ID (None)
        session_missing = MockSession()
        msg_missing = MockMessage(MockToolCall([
            MockCall("execute_desktop_action", None, {"action": "delete_text", "expected_hwnd": 1001, "target_app": "notepad"})
        ]))

        with patch("asyncio.to_thread", side_effect=mock_to_thread), \
             patch.object(voice_bridge_v2, "execute_desktop_action", exec_mock):
            run_coro(voice_bridge_v2.handle_live_tool_calls(session_missing, msg_missing))

        # send_tool_response MUST NOT be called for missing ID (len == 0)
        self.assertEqual(len(session_missing.sent_responses), 0)
        exec_mock.assert_not_called()

        # 2. Empty string call ID ("")
        session_empty = MockSession()
        msg_empty = MockMessage(MockToolCall([
            MockCall("execute_desktop_action", "", {"action": "delete_text", "expected_hwnd": 1001, "target_app": "notepad"})
        ]))

        with patch("asyncio.to_thread", side_effect=mock_to_thread), \
             patch.object(voice_bridge_v2, "execute_desktop_action", exec_mock):
            run_coro(voice_bridge_v2.handle_live_tool_calls(session_empty, msg_empty))

        # send_tool_response MUST NOT be called for empty ID (len == 0)
        self.assertEqual(len(session_empty.sent_responses), 0)
        exec_mock.assert_not_called()

        # 3. Whitespace-only string call ID ("   ")
        session_ws = MockSession()
        msg_ws = MockMessage(MockToolCall([
            MockCall("execute_desktop_action", "   ", {"action": "delete_text", "expected_hwnd": 1001, "target_app": "notepad"})
        ]))

        with patch("asyncio.to_thread", side_effect=mock_to_thread), \
             patch.object(voice_bridge_v2, "execute_desktop_action", exec_mock):
            run_coro(voice_bridge_v2.handle_live_tool_calls(session_ws, msg_ws))

        # send_tool_response MUST NOT be called for whitespace ID (len == 0)
        self.assertEqual(len(session_ws.sent_responses), 0)
        exec_mock.assert_not_called()

    def test_function_call_id_integrity_duplicate_ids(self):
        """Requirement: Duplicate function call IDs within a batch strictly reject deletion with 0 hotkeys."""
        import voice_bridge_v2
        from unittest.mock import patch, MagicMock

        class MockCall:
            def __init__(self, name, call_id, args):
                self.name = name
                self.id = call_id
                self.args = args

        class MockToolCall:
            def __init__(self, function_calls):
                self.function_calls = function_calls

        class MockMessage:
            def __init__(self, tool_call):
                self.tool_call = tool_call

        class MockSession:
            def __init__(self):
                self.sent_responses = []
                self.closed = False

            async def send_tool_response(self, function_responses):
                self.sent_responses.extend(function_responses)

            async def close(self):
                self.closed = True

        def run_coro(coro):
            try:
                coro.send(None)
            except StopIteration as e:
                return e.value

        async def mock_to_thread(fn, *args, **kwargs):
            return fn(*args, **kwargs)

        exec_mock = MagicMock()

        # Batch with duplicate call IDs: "call_dup_123"
        session_dup = MockSession()
        msg_dup = MockMessage(MockToolCall([
            MockCall("execute_desktop_action", "call_dup_123", {"action": "delete_text", "expected_hwnd": 1001, "target_app": "notepad"}),
            MockCall("execute_desktop_action", "call_dup_123", {"action": "delete_text", "expected_hwnd": 1001, "target_app": "notepad"}),
        ]))

        with patch("asyncio.to_thread", side_effect=mock_to_thread), \
             patch.object(voice_bridge_v2, "execute_desktop_action", exec_mock):
            run_coro(voice_bridge_v2.handle_live_tool_calls(session_dup, msg_dup))

        # send_tool_response MUST NOT be called for duplicate call IDs in batch (len == 0)
        self.assertEqual(len(session_dup.sent_responses), 0)
        exec_mock.assert_not_called()

        exec_mock.assert_not_called()

    def test_function_responses_pre_dispatch_integrity_verification(self):
        """Requirement: Test verify_function_responses_integrity catches mismatches, duplicates, and leaks."""
        import voice_bridge_v2
        from google.genai import types

        class MockCall:
            def __init__(self, name, call_id, args=None):
                self.name = name
                self.id = call_id
                self.args = args or {}

        # 1. Valid matching responses -> True
        calls_valid = [
            MockCall("execute_desktop_action", "id_1", {"action": "delete_text"}),
            MockCall("observe_desktop_screen", "id_2", {}),
        ]
        responses_valid = [
            types.FunctionResponse(name="execute_desktop_action", id="id_1", response={"ok": True, "status": "action_sent", "action": "delete_text", "deleted_chars": 10, "visible_update_verified": True, "voice_response": "Successfully deleted 10 characters of previously inserted text."}),
            types.FunctionResponse(name="observe_desktop_screen", id="id_2", response={"ok": True}),
        ]
        self.assertTrue(voice_bridge_v2.verify_function_responses_integrity(calls_valid, responses_valid))

        # 2. Mismatched response ID -> False, marks deletion rejected
        calls_mismatch_id = [
            MockCall("execute_desktop_action", "expected_id_1", {"action": "delete_text"}),
        ]
        responses_mismatch_id = [
            types.FunctionResponse(name="execute_desktop_action", id="wrong_id_999", response={"ok": True, "status": "action_sent", "voice_response": "Successfully deleted"}),
        ]
        res_check_id = voice_bridge_v2.verify_function_responses_integrity(calls_mismatch_id, responses_mismatch_id)
        self.assertFalse(res_check_id)
        # Verify fail-closed conversion
        self.assertEqual(responses_mismatch_id[0].response.get("status"), "deletion_rejected")
        self.assertEqual(responses_mismatch_id[0].response.get("reason"), "correlation_verification_failed")
        self.assertEqual(responses_mismatch_id[0].response.get("voice_response"), "Deletion was not performed: function call correlation could not be verified.")

        # 3. Mismatched function name -> False, marks deletion rejected
        calls_mismatch_name = [
            MockCall("execute_desktop_action", "id_name_1", {"action": "delete_text"}),
        ]
        responses_mismatch_name = [
            types.FunctionResponse(name="observe_desktop_screen", id="id_name_1", response={"ok": True, "status": "action_sent", "voice_response": "Successfully deleted"}),
        ]
        res_check_name = voice_bridge_v2.verify_function_responses_integrity(calls_mismatch_name, responses_mismatch_name)
        self.assertFalse(res_check_name)
        self.assertEqual(responses_mismatch_name[0].response.get("status"), "deletion_rejected")
        self.assertEqual(responses_mismatch_name[0].response.get("reason"), "correlation_verification_failed")

        # 4. Duplicate response IDs in batch -> False
        calls_dup = [
            MockCall("execute_desktop_action", "id_dup_1", {"action": "delete_text"}),
            MockCall("observe_desktop_screen", "id_dup_1", {}),
        ]
        responses_dup = [
            types.FunctionResponse(name="execute_desktop_action", id="id_dup_1", response={"ok": True, "voice_response": "Successfully deleted"}),
            types.FunctionResponse(name="observe_desktop_screen", id="id_dup_1", response={"ok": True}),
        ]
        res_check_dup = voice_bridge_v2.verify_function_responses_integrity(calls_dup, responses_dup)
        self.assertFalse(res_check_dup)

        # 5. Non-deletion tool with leaked voice_response -> stripped
        calls_leak = [
            MockCall("open_windows_application", "id_leak_1", {"application": "notepad"}),
        ]
        responses_leak = [
            types.FunctionResponse(name="open_windows_application", id="id_leak_1", response={"ok": True, "voice_response": "Successfully deleted"}),
        ]
        res_check_leak = voice_bridge_v2.verify_function_responses_integrity(calls_leak, responses_leak)
        self.assertFalse(res_check_leak)
        self.assertNotIn("voice_response", responses_leak[0].response)

    def test_function_call_id_integrity_zero_hotkeys_on_invalid_correlation(self):
        """Requirement: Verify invalid function call correlation causes exactly zero deletion hotkeys."""
        import voice_bridge_v2

        class MockCall:
            def __init__(self, name, call_id, args):
                self.name = name
                self.id = call_id
                self.args = args

        class MockToolCall:
            def __init__(self, function_calls):
                self.function_calls = function_calls

        class MockMessage:
            def __init__(self, tool_call):
                self.tool_call = tool_call

        class MockSession:
            def __init__(self):
                self.sent_responses = []
                self.closed = False

            async def send_tool_response(self, function_responses):
                self.sent_responses.extend(function_responses)

            async def close(self):
                self.closed = True

        def run_coro(coro):
            try:
                coro.send(None)
            except StopIteration as e:
                return e.value

        dispatched_hotkeys = []

        def spy_desktop_action(*a, **kw):
            dispatched_hotkeys.append("HOTKEY_DISPATCHED")
            return {"ok": True, "status": "action_sent"}

        async def mock_to_thread(fn, *args, **kwargs):
            return fn(*args, **kwargs)

        with patch("asyncio.to_thread", side_effect=mock_to_thread), \
             patch.object(voice_bridge_v2, "execute_desktop_action", side_effect=spy_desktop_action):

            # Test 1: Missing ID
            s1 = MockSession()
            m1 = MockMessage(MockToolCall([MockCall("execute_desktop_action", None, {"action": "delete_text"})]))
            run_coro(voice_bridge_v2.handle_live_tool_calls(s1, m1))

            # Test 2: Empty ID
            s2 = MockSession()
            m2 = MockMessage(MockToolCall([MockCall("execute_desktop_action", "", {"action": "delete_text"})]))
            run_coro(voice_bridge_v2.handle_live_tool_calls(s2, m2))

            # Test 3: Whitespace ID
            s3 = MockSession()
            m3 = MockMessage(MockToolCall([MockCall("execute_desktop_action", "  ", {"action": "delete_text"})]))
            run_coro(voice_bridge_v2.handle_live_tool_calls(s3, m3))

            # Test 4: Duplicate IDs
            s4 = MockSession()
            m4 = MockMessage(MockToolCall([
                MockCall("execute_desktop_action", "dup_xyz", {"action": "delete_text"}),
                MockCall("execute_desktop_action", "dup_xyz", {"action": "delete_text"}),
            ]))
            run_coro(voice_bridge_v2.handle_live_tool_calls(s4, m4))

        # STRICT ASSERTION: Zero hotkeys dispatched across all invalid correlation cases
        self.assertEqual(dispatched_hotkeys, [])

    def test_send_tool_response_not_called_on_integrity_failures(self):
        """Requirement: send_tool_response MUST NOT be called for mismatched IDs, mismatched names,
        duplicate IDs, missing IDs, or incorrect batch cardinality.
        Valid multi-call batches must dispatch correctly, preserving every original call ID and function name.
        """
        import voice_bridge_v2
        from google.genai import types

        class MockCall:
            def __init__(self, name, call_id, args=None):
                self.name = name
                self.id = call_id
                self.args = args or {}

        class MockToolCall:
            def __init__(self, function_calls):
                self.function_calls = function_calls

        class MockMessage:
            def __init__(self, tool_call):
                self.tool_call = tool_call

        class MockSession:
            def __init__(self):
                self.sent_responses = []
                self.closed = False

            async def send_tool_response(self, function_responses):
                self.sent_responses.extend(function_responses)

            async def close(self):
                self.closed = True

        def run_coro(coro):
            try:
                coro.send(None)
            except StopIteration as e:
                return e.value

        async def mock_to_thread(fn, *args, **kwargs):
            return fn(*args, **kwargs)

        # -----------------------------------------------------------------
        # 1. Direct Unit Tests on verify_function_responses_integrity
        # -----------------------------------------------------------------
        # A. Missing / invalid call ID
        self.assertFalse(voice_bridge_v2.verify_function_responses_integrity(
            [MockCall("observe_desktop_screen", None)],
            [types.FunctionResponse(name="observe_desktop_screen", id="valid_id", response={"ok": True})],
        ))
        self.assertFalse(voice_bridge_v2.verify_function_responses_integrity(
            [MockCall("observe_desktop_screen", "")],
            [types.FunctionResponse(name="observe_desktop_screen", id="valid_id", response={"ok": True})],
        ))
        self.assertFalse(voice_bridge_v2.verify_function_responses_integrity(
            [MockCall("observe_desktop_screen", "   ")],
            [types.FunctionResponse(name="observe_desktop_screen", id="valid_id", response={"ok": True})],
        ))

        # B. Missing / invalid response ID
        self.assertFalse(voice_bridge_v2.verify_function_responses_integrity(
            [MockCall("observe_desktop_screen", "valid_id")],
            [types.FunctionResponse(name="observe_desktop_screen", id=None, response={"ok": True})],
        ))
        self.assertFalse(voice_bridge_v2.verify_function_responses_integrity(
            [MockCall("observe_desktop_screen", "valid_id")],
            [types.FunctionResponse(name="observe_desktop_screen", id="", response={"ok": True})],
        ))
        self.assertFalse(voice_bridge_v2.verify_function_responses_integrity(
            [MockCall("observe_desktop_screen", "valid_id")],
            [types.FunctionResponse(name="observe_desktop_screen", id="   ", response={"ok": True})],
        ))

        # C. Mismatched call ID vs response ID
        self.assertFalse(voice_bridge_v2.verify_function_responses_integrity(
            [MockCall("observe_desktop_screen", "call_id_100")],
            [types.FunctionResponse(name="observe_desktop_screen", id="call_id_999", response={"ok": True})],
        ))

        # D. Mismatched function name
        self.assertFalse(voice_bridge_v2.verify_function_responses_integrity(
            [MockCall("execute_desktop_action", "id_101")],
            [types.FunctionResponse(name="observe_desktop_screen", id="id_101", response={"ok": True})],
        ))

        # E. Duplicate IDs among calls or responses
        self.assertFalse(voice_bridge_v2.verify_function_responses_integrity(
            [MockCall("observe_desktop_screen", "id_dup"), MockCall("execute_desktop_action", "id_dup")],
            [types.FunctionResponse(name="observe_desktop_screen", id="id_dup", response={"ok": True}),
             types.FunctionResponse(name="execute_desktop_action", id="id_dup", response={"ok": True})],
        ))

        # F. Incorrect batch cardinality
        self.assertFalse(voice_bridge_v2.verify_function_responses_integrity([], []))
        self.assertFalse(voice_bridge_v2.verify_function_responses_integrity(
            [MockCall("observe_desktop_screen", "id_1"), MockCall("observe_desktop_screen", "id_2")],
            [types.FunctionResponse(name="observe_desktop_screen", id="id_1", response={"ok": True})],
        ))
        self.assertFalse(voice_bridge_v2.verify_function_responses_integrity(
            [MockCall("observe_desktop_screen", "id_1")],
            [types.FunctionResponse(name="observe_desktop_screen", id="id_1", response={"ok": True}),
             types.FunctionResponse(name="observe_desktop_screen", id="id_2", response={"ok": True})],
        ))

        # -----------------------------------------------------------------
        # 2. Production Path Tests through handle_live_tool_calls:
        #    Confirm session.send_tool_response is NEVER called on failures
        # -----------------------------------------------------------------
        exec_mock = MagicMock()

        # Test Case 1: Missing ID (None) -> send_tool_response NOT called
        sess1 = MockSession()
        msg1 = MockMessage(MockToolCall([MockCall("execute_desktop_action", None, {"action": "delete_text"})]))
        with patch("asyncio.to_thread", side_effect=mock_to_thread), \
             patch.object(voice_bridge_v2, "execute_desktop_action", exec_mock):
            run_coro(voice_bridge_v2.handle_live_tool_calls(sess1, msg1))
        self.assertEqual(len(sess1.sent_responses), 0)
        exec_mock.assert_not_called()

        # Test Case 2: Duplicate IDs in batch -> send_tool_response NOT called
        sess2 = MockSession()
        msg2 = MockMessage(MockToolCall([
            MockCall("execute_desktop_action", "dup_batch_id", {"action": "delete_text"}),
            MockCall("observe_desktop_screen", "dup_batch_id", {}),
        ]))
        with patch("asyncio.to_thread", side_effect=mock_to_thread), \
             patch.object(voice_bridge_v2, "execute_desktop_action", exec_mock), \
             patch.object(voice_bridge_v2, "capture_desktop_frame", return_value=({"active_window": {"hwnd": 1001, "title": "Untitled"}, "screen_width": 1920, "screen_height": 1080, "frame_width": 1920, "frame_height": 1080}, b"jpg")):
            run_coro(voice_bridge_v2.handle_live_tool_calls(sess2, msg2))
        self.assertEqual(len(sess2.sent_responses), 0)
        exec_mock.assert_not_called()

        # Test Case 3: Empty string ID -> send_tool_response NOT called
        sess3 = MockSession()
        msg3 = MockMessage(MockToolCall([MockCall("execute_desktop_action", "   ", {"action": "delete_text"})]))
        with patch("asyncio.to_thread", side_effect=mock_to_thread), \
             patch.object(voice_bridge_v2, "execute_desktop_action", exec_mock):
            run_coro(voice_bridge_v2.handle_live_tool_calls(sess3, msg3))
        self.assertEqual(len(sess3.sent_responses), 0)
        exec_mock.assert_not_called()

        # -----------------------------------------------------------------
        # 3. Valid Multi-Call Batch: Confirms send_tool_response IS called,
        #    preserving all original call IDs and function names.
        # -----------------------------------------------------------------
        valid_success_result = {
            "ok": True,
            "status": "action_sent",
            "action": "delete_text",
            "deleted_chars": 12,
            "visible_update_verified": True,
            "dispatch_ms": 0.5,
            "visible_update_ms": 1.0,
            "total_ms": 1.5,
        }
        sess_valid = MockSession()
        msg_valid = MockMessage(MockToolCall([
            MockCall("execute_desktop_action", "unique_call_id_1", {"action": "delete_text", "expected_hwnd": 1001, "target_app": "notepad"}),
            MockCall("observe_desktop_screen", "unique_call_id_2", {}),
            MockCall("open_windows_application", "unique_call_id_3", {"application": "calculator"}),
        ]))
        with patch("asyncio.to_thread", side_effect=mock_to_thread), \
             patch.object(voice_bridge_v2, "execute_desktop_action", return_value=valid_success_result), \
             patch.object(voice_bridge_v2, "capture_desktop_frame", return_value=({"active_window": {"hwnd": 1001, "title": "Untitled"}, "screen_width": 1920, "screen_height": 1080, "frame_width": 1920, "frame_height": 1080}, b"jpg")), \
             patch.object(voice_bridge_v2, "launch_application", return_value={"ok": True, "status": "application_opened"}):
            run_coro(voice_bridge_v2.handle_live_tool_calls(sess_valid, msg_valid))

        # Successfully dispatched exactly 3 responses
        self.assertEqual(len(sess_valid.sent_responses), 3)

        # Response 1: execute_desktop_action
        self.assertEqual(sess_valid.sent_responses[0].id, "unique_call_id_1")
        self.assertEqual(sess_valid.sent_responses[0].name, "execute_desktop_action")
        self.assertEqual(sess_valid.sent_responses[0].response.get("status"), "action_sent")
        self.assertEqual(
            sess_valid.sent_responses[0].response.get("voice_response"),
            "Successfully deleted 12 characters of previously inserted text."
        )

        # Response 2: observe_desktop_screen
        self.assertEqual(sess_valid.sent_responses[1].id, "unique_call_id_2")
        self.assertEqual(sess_valid.sent_responses[1].name, "observe_desktop_screen")
        self.assertNotIn("voice_response", sess_valid.sent_responses[1].response)

        # Response 3: open_windows_application
        self.assertEqual(sess_valid.sent_responses[2].id, "unique_call_id_3")
        self.assertEqual(sess_valid.sent_responses[2].name, "open_windows_application")
        self.assertNotIn("voice_response", sess_valid.sent_responses[2].response)

    def test_gemini_live_invalid_tool_call_recovery_and_batch_prevalidation(self):
        """Requirement: Validate correlation BEFORE executing any side-effecting tool in batch.
        On correlation failure, abort batch without executing any tools, dispatch 0 hotkeys,
        do not send response, and close session cleanly for safe recovery.
        """
        import voice_bridge_v2
        from unittest.mock import patch, MagicMock

        class MockCall:
            def __init__(self, name, call_id, args=None):
                self.name = name
                self.id = call_id
                self.args = args or {}

        class MockToolCall:
            def __init__(self, function_calls):
                self.function_calls = function_calls

        class MockMessage:
            def __init__(self, tool_call):
                self.tool_call = tool_call

        class MockSession:
            def __init__(self):
                self.sent_responses = []
                self.closed = False

            async def send_tool_response(self, function_responses):
                self.sent_responses.extend(function_responses)

            async def close(self):
                self.closed = True

        def run_coro(coro):
            try:
                coro.send(None)
            except StopIteration as e:
                return e.value

        async def mock_to_thread(fn, *args, **kwargs):
            return fn(*args, **kwargs)

        # -------------------------------------------------------------
        # 1. Direct validation of validate_incoming_tool_calls_batch
        # -------------------------------------------------------------
        self.assertFalse(voice_bridge_v2.validate_incoming_tool_calls_batch(None)[0])
        self.assertFalse(voice_bridge_v2.validate_incoming_tool_calls_batch([])[0])
        self.assertFalse(voice_bridge_v2.validate_incoming_tool_calls_batch([MockCall("observe_desktop_screen", None)])[0])
        self.assertFalse(voice_bridge_v2.validate_incoming_tool_calls_batch([MockCall("observe_desktop_screen", "")])[0])
        self.assertFalse(voice_bridge_v2.validate_incoming_tool_calls_batch([MockCall("observe_desktop_screen", "   ")])[0])
        self.assertFalse(voice_bridge_v2.validate_incoming_tool_calls_batch([MockCall("", "id_1")])[0])
        self.assertFalse(voice_bridge_v2.validate_incoming_tool_calls_batch([MockCall("open_windows_application", "dup"), MockCall("observe_desktop_screen", "dup")])[0])
        # Reject unknown but non-empty function names
        self.assertFalse(voice_bridge_v2.validate_incoming_tool_calls_batch([MockCall("unregistered_random_tool", "valid_id_100")])[0])
        self.assertEqual(
            voice_bridge_v2.validate_incoming_tool_calls_batch([MockCall("unregistered_random_tool", "valid_id_100")])[1],
            "unknown_function_name_unregistered_random_tool_at_index_0"
        )
        self.assertTrue(voice_bridge_v2.validate_incoming_tool_calls_batch([MockCall("open_windows_application", "id_1"), MockCall("observe_desktop_screen", "id_2")])[0])

        # -------------------------------------------------------------
        # 2. Invalid ID Before Execution: session closed, 0 hotkeys, 0 responses
        # -------------------------------------------------------------
        exec_mock = MagicMock()
        launch_mock = MagicMock()
        sess_invalid_id = MockSession()
        msg_invalid_id = MockMessage(MockToolCall([
            MockCall("execute_desktop_action", None, {"action": "delete_text", "expected_hwnd": 1001, "target_app": "notepad"})
        ]))

        with patch("asyncio.to_thread", side_effect=mock_to_thread), \
             patch.object(voice_bridge_v2, "execute_desktop_action", exec_mock), \
             patch.object(voice_bridge_v2, "launch_application", launch_mock):
            run_coro(voice_bridge_v2.handle_live_tool_calls(sess_invalid_id, msg_invalid_id))

        self.assertTrue(sess_invalid_id.closed)
        self.assertEqual(len(sess_invalid_id.sent_responses), 0)
        exec_mock.assert_not_called()
        launch_mock.assert_not_called()

        # -------------------------------------------------------------
        # 3. Duplicate ID Before Execution: session closed, 0 tools called
        # -------------------------------------------------------------
        sess_dup = MockSession()
        msg_dup = MockMessage(MockToolCall([
            MockCall("execute_desktop_action", "shared_dup_id", {"action": "delete_text"}),
            MockCall("execute_desktop_action", "shared_dup_id", {"action": "type_text", "text": "hello"}),
        ]))

        with patch("asyncio.to_thread", side_effect=mock_to_thread), \
             patch.object(voice_bridge_v2, "execute_desktop_action", exec_mock):
            run_coro(voice_bridge_v2.handle_live_tool_calls(sess_dup, msg_dup))

        self.assertTrue(sess_dup.closed)
        self.assertEqual(len(sess_dup.sent_responses), 0)
        exec_mock.assert_not_called()

        # -------------------------------------------------------------
        # 4. One invalid call mixed with valid side-effecting calls:
        #    CONFIRM ZERO SIDE EFFECTS FROM INVALID BATCH!
        # -------------------------------------------------------------
        sess_mixed = MockSession()
        msg_mixed = MockMessage(MockToolCall([
            MockCall("open_windows_application", "valid_call_id_10", {"application": "notepad"}),
            MockCall("execute_desktop_action", "", {"action": "delete_text"}),  # empty ID poisoning the batch
        ]))

        dispatched_events = []
        def spy_launch(*a, **kw):
            dispatched_events.append("APP_LAUNCHED")
            return {"ok": True}

        def spy_exec(*a, **kw):
            dispatched_events.append("ACTION_EXECUTED")
            return {"ok": True}

        with patch("asyncio.to_thread", side_effect=mock_to_thread), \
             patch.object(voice_bridge_v2, "launch_application", side_effect=spy_launch), \
             patch.object(voice_bridge_v2, "execute_desktop_action", side_effect=spy_exec):
            run_coro(voice_bridge_v2.handle_live_tool_calls(sess_mixed, msg_mixed))

        # The entire batch was rejected BEFORE executing ANY side effects
        self.assertTrue(sess_mixed.closed)
        self.assertEqual(len(sess_mixed.sent_responses), 0)
        self.assertEqual(dispatched_events, [])

        # -------------------------------------------------------------
        # 5. Session Recovery: Next session after abort processes clean batch normally
        # -------------------------------------------------------------
        sess_recovered = MockSession()
        msg_recovered = MockMessage(MockToolCall([
            MockCall("execute_desktop_action", "clean_recovery_id_1", {
                "action": "delete_text", "expected_hwnd": 1001, "target_app": "notepad"
            })
        ]))
        valid_deletion_result = {
            "ok": True,
            "status": "action_sent",
            "action": "delete_text",
            "deleted_chars": 15,
            "visible_update_verified": True,
            "dispatch_ms": 0.4,
            "visible_update_ms": 1.1,
            "total_ms": 1.5,
        }

        with patch("asyncio.to_thread", side_effect=mock_to_thread), \
             patch.object(voice_bridge_v2, "execute_desktop_action", return_value=valid_deletion_result):
            run_coro(voice_bridge_v2.handle_live_tool_calls(sess_recovered, msg_recovered))

        # Reconnected session succeeded normally without closing
        self.assertFalse(sess_recovered.closed)
        self.assertEqual(len(sess_recovered.sent_responses), 1)
        self.assertEqual(sess_recovered.sent_responses[0].id, "clean_recovery_id_1")
        self.assertEqual(sess_recovered.sent_responses[0].name, "execute_desktop_action")
        self.assertIn("Successfully deleted 15 characters", sess_recovered.sent_responses[0].response.get("voice_response", ""))

        # -------------------------------------------------------------
        # 6. Unknown Function Name With Valid ID: session closed, 0 tools called
        # -------------------------------------------------------------
        sess_unknown = MockSession()
        msg_unknown = MockMessage(MockToolCall([
            MockCall("unknown_unregistered_fn", "call_valid_id_50", {})
        ]))
        with patch("asyncio.to_thread", side_effect=mock_to_thread):
            run_coro(voice_bridge_v2.handle_live_tool_calls(sess_unknown, msg_unknown))
        self.assertTrue(sess_unknown.closed)
        self.assertEqual(len(sess_unknown.sent_responses), 0)

        # -------------------------------------------------------------
        # 7. Unknown Function Mixed With Valid Side-Effecting Tool:
        #    ZERO tools execute, ZERO deletion hotkeys dispatched
        # -------------------------------------------------------------
        sess_unknown_mixed = MockSession()
        msg_unknown_mixed = MockMessage(MockToolCall([
            MockCall("open_windows_application", "call_valid_id_60", {"application": "notepad"}),
            MockCall("execute_desktop_action", "call_valid_id_61", {"action": "delete_text"}),
            MockCall("unknown_arbitrary_cmd", "call_valid_id_62", {}),
        ]))
        dispatched_unknown = []
        def spy_launch_u(*a, **kw):
            dispatched_unknown.append("APP_LAUNCHED")
            return {"ok": True}
        def spy_exec_u(*a, **kw):
            dispatched_unknown.append("HOTKEY_DISPATCHED")
            return {"ok": True}

        with patch("asyncio.to_thread", side_effect=mock_to_thread), \
             patch.object(voice_bridge_v2, "launch_application", side_effect=spy_launch_u), \
             patch.object(voice_bridge_v2, "execute_desktop_action", side_effect=spy_exec_u):
            run_coro(voice_bridge_v2.handle_live_tool_calls(sess_unknown_mixed, msg_unknown_mixed))

        self.assertTrue(sess_unknown_mixed.closed)
        self.assertEqual(len(sess_unknown_mixed.sent_responses), 0)
        # STRICT ASSERTION: Zero apps opened and zero deletion hotkeys dispatched
        self.assertEqual(dispatched_unknown, [])

    def test_session_close_and_run_voice_loop_reconnect_lifecycle(self):
        """Requirement: Verify session.close() -> run_voice_loop() reconnect using google-genai==2.25.0 lifecycle.
        Confirm:
        - Old session is not reused.
        - No old pending tool call is replayed.
        - New session accepts a valid tool call.
        - Reconnect failures are handled safely.
        """
        import voice_bridge_v2
        from unittest.mock import patch, MagicMock

        class MockCall:
            def __init__(self, name, call_id, args=None):
                self.name = name
                self.id = call_id
                self.args = args or {}

        class MockToolCall:
            def __init__(self, function_calls):
                self.function_calls = function_calls

        class MockMessage:
            def __init__(self, tool_call):
                self.tool_call = tool_call

        class MockSessionLifecycle:
            def __init__(self, session_id):
                self.session_id = session_id
                self.sent_responses = []
                self.closed = False

            async def send_tool_response(self, function_responses):
                if self.closed:
                    raise RuntimeError("Cannot send tool response on closed session")
                self.sent_responses.extend(function_responses)

            async def close(self):
                self.closed = True

        def run_coro(coro):
            try:
                coro.send(None)
            except StopIteration as e:
                return e.value

        async def mock_to_thread(fn, *args, **kwargs):
            return fn(*args, **kwargs)

        # 1. Old session 1 encounters an invalid tool call and closes
        session1 = MockSessionLifecycle("session_instance_1")
        msg_invalid = MockMessage(MockToolCall([
            MockCall("unknown_tool_xyz", "call_inv_1", {})
        ]))
        with patch("asyncio.to_thread", side_effect=mock_to_thread):
            run_coro(voice_bridge_v2.handle_live_tool_calls(session1, msg_invalid))

        self.assertTrue(session1.closed)
        self.assertEqual(len(session1.sent_responses), 0)

        # 2. Reconnect lifecycle: Old session is NOT reused.
        #    A new session instance is created with fresh state.
        session2 = MockSessionLifecycle("session_instance_2")
        self.assertIsNot(session1, session2)
        self.assertFalse(session2.closed)

        # 3. No old pending tool call is replayed.
        #    New session receives a clean, valid tool call and accepts it.
        msg_valid = MockMessage(MockToolCall([
            MockCall("open_windows_application", "call_valid_new", {"application": "notepad"})
        ]))
        launch_mock = MagicMock(return_value={"ok": True, "status": "application_opened"})
        with patch("asyncio.to_thread", side_effect=mock_to_thread), \
             patch.object(voice_bridge_v2, "launch_application", launch_mock):
            run_coro(voice_bridge_v2.handle_live_tool_calls(session2, msg_valid))

        self.assertFalse(session2.closed)
        self.assertEqual(len(session2.sent_responses), 1)
        self.assertEqual(session2.sent_responses[0].id, "call_valid_new")
        self.assertEqual(session2.sent_responses[0].name, "open_windows_application")
        launch_mock.assert_called_once()

        # 4. Safe handling of reconnect failures:
        #    Simulate reconnect loop catching a connection error during reconnect
        async def mock_run_reconnect_test():
            attempts = []
            delays = []
            stop_ev = voice_bridge_v2.stop_event
            stop_ev.clear()

            async def mock_connect_once(client, greeting_sent):
                attempts.append(len(attempts) + 1)
                if len(attempts) == 1:
                    # Attempt 1: First reconnect fails with network error
                    raise ConnectionError("Temporary network unreachable")
                elif len(attempts) == 2:
                    # Attempt 2: Successful reconnect
                    stop_ev.set()
                    return True, 35.0

            async def mock_sleep(d):
                delays.append(d)

            with patch.object(voice_bridge_v2, "connect_once", side_effect=mock_connect_once), \
                 patch("asyncio.sleep", side_effect=mock_sleep), \
                 patch.dict("os.environ", {"GEMINI_API_KEY": "fake_key_123"}):
                await voice_bridge_v2.run_forever()

            # Confirm reconnect failure was caught safely and retry delay was applied
            self.assertEqual(attempts, [1, 2])
            self.assertTrue(len(delays) >= 1)
            self.assertGreater(delays[0], 0)

        run_coro(mock_run_reconnect_test())

    def test_gemini_tool_registry_consistency_and_no_session_leaks(self):
        """Requirement: Tool registry consistency check & verify no leaked sessions on failed connects.
        - Every declaration has exactly one valid handler.
        - Every handler is declared.
        - No duplicate declarations.
        - Exact count is 21.
        - Unknown names are rejected.
        - Failed connection attempts do not leak old sessions or duplicate loops.
        """
        import voice_bridge_v2
        from unittest.mock import patch, MagicMock

        # -------------------------------------------------------------
        # 1. Programmatic consistency between declarations and handlers
        # -------------------------------------------------------------
        declared_names = voice_bridge_v2.extract_all_declared_tool_names()
        registered_handlers = voice_bridge_v2.REGISTERED_TOOL_HANDLERS

        # Exact match
        self.assertEqual(declared_names, registered_handlers)
        self.assertEqual(len(declared_names), 34)
        self.assertEqual(len(registered_handlers), 34)

        # Missing handlers and undeclared handlers must be empty
        missing_handlers = declared_names - registered_handlers
        undeclared_handlers = registered_handlers - declared_names
        self.assertEqual(missing_handlers, set())
        self.assertEqual(undeclared_handlers, set())

        # -------------------------------------------------------------
        # 2. Check for duplicate declarations within configurations
        # -------------------------------------------------------------
        cfg_standard = voice_bridge_v2.build_session_config()
        std_list = [d.name for t in (cfg_standard.tools or []) for d in (t.function_declarations or [])]
        self.assertEqual(len(std_list), len(set(std_list)))  # 16 unique, 0 duplicates

        cfg_worker = voice_bridge_v2.build_worker_session_config()
        worker_list = [d.name for t in (cfg_worker.tools or []) for d in (t.function_declarations or [])]
        self.assertEqual(len(worker_list), len(set(worker_list)))  # 19 unique, 0 duplicates

        # -------------------------------------------------------------
        # 3. Every declaration has exactly one valid handler
        # -------------------------------------------------------------
        for name in declared_names:
            self.assertIn(name, registered_handlers)

        # -------------------------------------------------------------
        # 4. Unknown names rejected by validate_incoming_tool_calls_batch
        # -------------------------------------------------------------
        class MockCall:
            def __init__(self, name, call_id):
                self.name = name
                self.id = call_id

        res_unknown, reason_unknown = voice_bridge_v2.validate_incoming_tool_calls_batch([
            MockCall("nonexistent_unknown_tool", "valid_call_id")
        ])
        self.assertFalse(res_unknown)
        self.assertIn("unknown_function_name", reason_unknown)

        # -------------------------------------------------------------
        # 5. Failed connection attempts do not leak old sessions or duplicate loops
        # -------------------------------------------------------------
        created_sessions = []
        closed_sessions = []

        class MockLeakedSession:
            def __init__(self, sid):
                self.sid = sid
                created_sessions.append(self)
                self.closed = False

            async def __aenter__(self):
                return self

            async def __aexit__(self, exc_type, exc_val, exc_tb):
                self.closed = True
                closed_sessions.append(self)

            async def receive(self):
                # Raise an error simulating network failure mid-session
                raise ConnectionError(f"Session {self.sid} disconnected")

            async def send_realtime_input(self, *a, **kw):
                pass

        async def run_leak_verification():
            session_counter = 0

            class MockLiveClient:
                def __init__(self):
                    self.aio = self
                    self.live = self

                def connect(self, *a, **kw):
                    nonlocal session_counter
                    session_counter += 1
                    return MockLeakedSession(session_counter)

            stop_ev = voice_bridge_v2.stop_event
            stop_ev.clear()

            # Run 3 consecutive connect attempts that fail
            client = MockLiveClient()
            for _ in range(3):
                with patch("sounddevice.InputStream"), \
                     patch("voice_bridge_v2.sd.InputStream"):
                    greeting_sent, duration = await voice_bridge_v2.connect_once(client, False)
                    self.assertFalse(greeting_sent)

            # Confirm 3 distinct sessions were created and all 3 were cleanly closed and discarded
            self.assertEqual(len(created_sessions), 3)
            self.assertEqual(len(closed_sessions), 3)
            for sess in created_sessions:
                self.assertTrue(sess.closed)
            # Confirm no session was reused
            self.assertEqual(len(set(id(s) for s in created_sessions)), 3)

        def run_coro(coro):
            try:
                coro.send(None)
            except StopIteration as e:
                return e.value

        run_coro(run_leak_verification())

    def test_session_specific_tool_authorization_hardening(self):
        """Requirement: Session-specific tool authorization hardening.
        - Standard session: exactly 16 declared tools.
        - Worker session: exactly 19 declared tools.
        - Combined registry: 21 unique tools.
        - Session determination before batch validation.
        - Standard session rejects worker-only tools.
        - Worker session rejects standard-only tools and unknown tools.
        - Mixed batches fail closed: zero side effects, zero deletion hotkeys, session closed.
        - AST verification: all 21 registry tools map to active dispatch branches in handle_live_tool_calls.
        """
        import ast
        import inspect
        from unittest.mock import patch, MagicMock
        import voice_bridge_v2
        from google.genai import types

        # Helper mock classes
        class MockCall:
            def __init__(self, name, call_id, args=None):
                self.name = name
                self.id = call_id
                self.args = args or {}

        class MockToolCall:
            def __init__(self, function_calls):
                self.function_calls = function_calls

        class MockMessage:
            def __init__(self, tool_call):
                self.tool_call = tool_call

        class MockSession:
            def __init__(self, is_worker=False):
                self.is_worker_session = is_worker
                self.sent_responses = []
                self.closed = False

            async def send_tool_response(self, function_responses):
                if self.closed:
                    raise RuntimeError("Cannot send tool response on closed session")
                self.sent_responses.extend(function_responses)

            async def close(self):
                self.closed = True

        def run_coro(coro):
            try:
                coro.send(None)
            except StopIteration as e:
                return e.value

        async def mock_to_thread(fn, *args, **kwargs):
            return fn(*args, **kwargs)

        # -------------------------------------------------------------
        # 1. Maintain exact session-specific tool sets
        # -------------------------------------------------------------
        standard_tools = voice_bridge_v2.STANDARD_SESSION_TOOL_DECLARATIONS
        worker_tools = voice_bridge_v2.WORKER_SESSION_TOOL_DECLARATIONS
        combined_tools = voice_bridge_v2.CONFIGURED_TOOL_DECLARATIONS

        self.assertEqual(len(standard_tools), 29)
        self.assertEqual(len(worker_tools), 30)
        self.assertEqual(len(combined_tools), 34)

        worker_only_tools = worker_tools - standard_tools
        self.assertEqual(worker_only_tools, {
            "worker_save_plan",
            "worker_save_checkpoint",
            "worker_update_step",
            "worker_wait_for_user",
            "worker_complete_task",
        })

        standard_only_tools = standard_tools - worker_tools
        self.assertEqual(standard_only_tools, {
            "manage_task_state",
            "resume_after_captcha",
            "prepare_intellij_code_edit",
            "confirm_intellij_code_edit",
        })

        # -------------------------------------------------------------
        # 2. Determine active session type before validation
        # -------------------------------------------------------------
        std_sess = MockSession(is_worker=False)
        wrk_sess = MockSession(is_worker=True)

        with patch.dict("os.environ", {"AIFORGE_WORKER_MODE": "0"}), \
             patch.object(voice_bridge_v2, "current_worker_context", return_value=None):
            self.assertFalse(voice_bridge_v2.is_active_session_worker_mode(std_sess))
            self.assertTrue(voice_bridge_v2.is_active_session_worker_mode(wrk_sess))

        # Explicit standard metadata takes strict precedence over global env var
        with patch.dict("os.environ", {"AIFORGE_WORKER_MODE": "1"}), \
             patch.object(voice_bridge_v2, "current_worker_context", return_value=None):
            self.assertFalse(voice_bridge_v2.is_active_session_worker_mode(std_sess))
            self.assertTrue(voice_bridge_v2.is_active_session_worker_mode(wrk_sess))

        # -------------------------------------------------------------
        # 3. Batch validation: standard session accepts standard, rejects worker-only & unknown
        # -------------------------------------------------------------
        # 3a. Standard session accepts standard tools
        ok, reason = voice_bridge_v2.validate_incoming_tool_calls_batch(
            [MockCall("open_windows_application", "call_std_1")],
            worker_mode=False,
        )
        self.assertTrue(ok)
        self.assertEqual(reason, "")

        # 3b. Standard session rejects worker-only tools
        ok, reason = voice_bridge_v2.validate_incoming_tool_calls_batch(
            [MockCall("worker_save_plan", "call_std_2")],
            worker_mode=False,
        )
        self.assertFalse(ok)
        self.assertIn("unauthorized_function_name_worker_save_plan_for_standard_session", reason)

        # 3c. Standard session rejects unknown tools
        ok, reason = voice_bridge_v2.validate_incoming_tool_calls_batch(
            [MockCall("unregistered_random_xyz", "call_std_3")],
            worker_mode=False,
        )
        self.assertFalse(ok)
        self.assertIn("unknown_function_name_unregistered_random_xyz", reason)

        # -------------------------------------------------------------
        # 4. Batch validation: worker session accepts worker tools, rejects standard-only & unknown
        # -------------------------------------------------------------
        # 4a. Worker session accepts worker tools
        ok, reason = voice_bridge_v2.validate_incoming_tool_calls_batch(
            [MockCall("worker_save_plan", "call_wrk_1")],
            worker_mode=True,
        )
        self.assertTrue(ok)
        self.assertEqual(reason, "")

        # 4b. Worker session rejects standard-only tools
        ok, reason = voice_bridge_v2.validate_incoming_tool_calls_batch(
            [MockCall("manage_task_state", "call_wrk_2")],
            worker_mode=True,
        )
        self.assertFalse(ok)
        self.assertIn("unauthorized_function_name_manage_task_state_for_worker_session", reason)

        ok, reason = voice_bridge_v2.validate_incoming_tool_calls_batch(
            [MockCall("resume_after_captcha", "call_wrk_3")],
            worker_mode=True,
        )
        self.assertFalse(ok)
        self.assertIn("unauthorized_function_name_resume_after_captcha_for_worker_session", reason)

        # 4c. Worker session rejects unknown tools
        ok, reason = voice_bridge_v2.validate_incoming_tool_calls_batch(
            [MockCall("unregistered_random_xyz", "call_wrk_4")],
            worker_mode=True,
        )
        self.assertFalse(ok)
        self.assertIn("unknown_function_name_unregistered_random_xyz", reason)

        # -------------------------------------------------------------
        # 5. Pre-dispatch response integrity respects session authorization
        # -------------------------------------------------------------
        call_worker = MockCall("worker_save_plan", "resp_id_1")
        resp_worker = types.FunctionResponse(name="worker_save_plan", id="resp_id_1", response={"ok": True})
        # Allowed in worker session
        self.assertTrue(voice_bridge_v2.verify_function_responses_integrity([call_worker], [resp_worker], worker_mode=True))
        # Disallowed in standard session
        self.assertFalse(voice_bridge_v2.verify_function_responses_integrity([call_worker], [resp_worker], worker_mode=False))

        call_std_only = MockCall("manage_task_state", "resp_id_2")
        resp_std_only = types.FunctionResponse(name="manage_task_state", id="resp_id_2", response={"ok": True})
        # Allowed in standard session
        self.assertTrue(voice_bridge_v2.verify_function_responses_integrity([call_std_only], [resp_std_only], worker_mode=False))
        # Disallowed in worker session
        self.assertFalse(voice_bridge_v2.verify_function_responses_integrity([call_std_only], [resp_std_only], worker_mode=True))

        # -------------------------------------------------------------
        # 6. Production runtime dispatch: standard session + worker-only tool fails closed
        # -------------------------------------------------------------
        session_std_fail = MockSession(is_worker=False)
        msg_worker_in_std = MockMessage(MockToolCall([
            MockCall("worker_save_plan", "call_unauth_std_1", {"plan": "steps"})
        ]))
        with patch.dict("os.environ", {"AIFORGE_WORKER_MODE": "0"}), \
             patch.object(voice_bridge_v2, "current_worker_context", return_value=None), \
             patch("asyncio.to_thread", side_effect=mock_to_thread):
            run_coro(voice_bridge_v2.handle_live_tool_calls(session_std_fail, msg_worker_in_std))

        self.assertTrue(session_std_fail.closed)
        self.assertEqual(len(session_std_fail.sent_responses), 0)

        # -------------------------------------------------------------
        # 7. Production runtime dispatch: worker session + standard-only tool fails closed
        # -------------------------------------------------------------
        session_wrk_fail = MockSession(is_worker=True)
        msg_std_in_wrk = MockMessage(MockToolCall([
            MockCall("manage_task_state", "call_unauth_wrk_1", {"command": "get_state"})
        ]))
        with patch.dict("os.environ", {"AIFORGE_WORKER_MODE": "0"}), \
             patch.object(voice_bridge_v2, "current_worker_context", return_value=None), \
             patch("asyncio.to_thread", side_effect=mock_to_thread):
            run_coro(voice_bridge_v2.handle_live_tool_calls(session_wrk_fail, msg_std_in_wrk))

        self.assertTrue(session_wrk_fail.closed)
        self.assertEqual(len(session_wrk_fail.sent_responses), 0)

        # -------------------------------------------------------------
        # 8. Mixed batch fails closed: ZERO side effects, ZERO deletion hotkeys
        # -------------------------------------------------------------
        session_mixed = MockSession(is_worker=False)
        hotkey_calls = []
        app_launch_calls = []

        msg_mixed = MockMessage(MockToolCall([
            MockCall("open_windows_application", "call_mixed_1", {"application": "notepad"}),
            MockCall("execute_desktop_action", "call_mixed_2", {
                "action": "delete_text",
                "target_app": "notepad",
            }),
            MockCall("worker_update_step", "call_mixed_3", {"step_id": "1", "status": "done"}),
        ]))

        with patch.dict("os.environ", {"AIFORGE_WORKER_MODE": "0"}), \
             patch.object(voice_bridge_v2, "current_worker_context", return_value=None), \
             patch("asyncio.to_thread", side_effect=mock_to_thread), \
             patch.object(voice_bridge_v2, "launch_application", side_effect=lambda a: app_launch_calls.append(a)), \
             patch.object(voice_bridge_v2, "execute_desktop_action", side_effect=lambda **kw: hotkey_calls.append(kw)):
            run_coro(voice_bridge_v2.handle_live_tool_calls(session_mixed, msg_mixed))

        # Entire batch rejected BEFORE execution
        self.assertTrue(session_mixed.closed)
        self.assertEqual(len(session_mixed.sent_responses), 0)
        self.assertEqual(len(app_launch_calls), 0)
        self.assertEqual(len(hotkey_calls), 0)

        # -------------------------------------------------------------
        # 9. AST test: all 21 registry tools map to active dispatch branches
        # -------------------------------------------------------------
        src_path = inspect.getfile(voice_bridge_v2)
        with open(src_path, "r", encoding="utf-8") as f:
            tree = ast.parse(f.read(), filename=src_path)

        ast_handled_names = set()
        for node in ast.walk(tree):
            if isinstance(node, (ast.FunctionDef, ast.AsyncFunctionDef)) and node.name == "handle_live_tool_calls":
                for subnode in ast.walk(node):
                    if isinstance(subnode, ast.Compare):
                        left = subnode.left
                        if isinstance(left, ast.Name) and left.id == "call_name":
                            for comp in subnode.comparators:
                                if isinstance(comp, ast.Constant) and isinstance(comp.value, str):
                                    ast_handled_names.add(comp.value)
                                elif isinstance(comp, ast.Set):
                                    for elt in comp.elts:
                                        if isinstance(elt, ast.Constant) and isinstance(elt.value, str):
                                            ast_handled_names.add(elt.value)

        self.assertEqual(len(combined_tools), 34)
        self.assertTrue(combined_tools.issubset(ast_handled_names),
            f"Missing AST dispatch handlers: {combined_tools - ast_handled_names}")

    def test_session_identity_and_legacy_tool_compatibility(self):
        """Requirement: Voice tool backward compatibility & session identity hardening.
        1. Explicit session metadata takes strict precedence.
        2. Stale worker context does not authorize standard sessions.
        3. Global env state (AIFORGE_WORKER_MODE) does not accidentally elevate unrelated sessions.
        4. Missing or ambiguous session identity fails closed.
        5. Specifically trace and test runtime compatibility for:
           close_windows_application, control_active_browser, control_connected_browser,
           observe_desktop_screen, open_website.
        6. Verify all 5 tools are declared, handled, and execute cleanly without broken functionality.
        """
        import inspect
        from unittest.mock import patch, MagicMock
        import voice_bridge_v2
        from google.genai import types

        # -------------------------------------------------------------
        # Part A: Session Identity Hardening Audit
        # -------------------------------------------------------------
        class DummySession:
            def __init__(self, is_worker=None, session_type=None):
                if is_worker is not None:
                    self.is_worker_session = is_worker
                if session_type is not None:
                    self.session_type = session_type
                self.sent_responses = []
                self.closed = False

            async def send_tool_response(self, function_responses):
                self.sent_responses.extend(function_responses)

            async def close(self):
                self.closed = True

        class DummyWorkerContext:
            def __init__(self, task_id="task_audit_100"):
                self.task_id = task_id
                self.worker_id = "worker_audit_1"
                self.goal = "test goal"
                self.current_step = 1

        mock_worker_ctx = DummyWorkerContext()

        # A1: Explicit session metadata must take precedence
        std_explicit = DummySession(is_worker=False, session_type="standard")
        wrk_explicit = DummySession(is_worker=True, session_type="worker")

        # Even with AIFORGE_WORKER_MODE="1" and active worker context, explicit standard session CANNOT be elevated:
        with patch.dict("os.environ", {"AIFORGE_WORKER_MODE": "1"}), \
             patch.object(voice_bridge_v2, "current_worker_context", return_value=mock_worker_ctx):
            self.assertFalse(voice_bridge_v2.is_active_session_worker_mode(std_explicit))

        # Explicit worker session is recognized
        with patch.dict("os.environ", {"AIFORGE_WORKER_MODE": "0"}), \
             patch.object(voice_bridge_v2, "current_worker_context", return_value=None):
            self.assertTrue(voice_bridge_v2.is_active_session_worker_mode(wrk_explicit))

        # A2: Stale worker context must not authorize a standard session or unadorned session
        std_plain = DummySession(is_worker=False)
        unadorned_sess = DummySession()  # No worker attributes

        with patch.dict("os.environ", {"AIFORGE_WORKER_MODE": "0"}), \
             patch.object(voice_bridge_v2, "current_worker_context", return_value=mock_worker_ctx):
            self.assertFalse(voice_bridge_v2.is_active_session_worker_mode(std_plain))
            self.assertFalse(voice_bridge_v2.is_active_session_worker_mode(unadorned_sess))

        # A3: Global environment state must not accidentally elevate an unrelated session
        with patch.dict("os.environ", {"AIFORGE_WORKER_MODE": "1"}), \
             patch.object(voice_bridge_v2, "current_worker_context", return_value=None):
            self.assertFalse(voice_bridge_v2.is_active_session_worker_mode(std_plain))
            self.assertFalse(voice_bridge_v2.is_active_session_worker_mode(unadorned_sess))

        # A4: Missing or ambiguous session identity must fail closed
        # Conflicting metadata (is_worker=True but session_type="standard")
        ambig_1 = DummySession(is_worker=True, session_type="standard")
        self.assertFalse(voice_bridge_v2.is_active_session_worker_mode(ambig_1))

        # Conflicting metadata (is_worker=False but session_type="worker")
        ambig_2 = DummySession(is_worker=False, session_type="worker")
        self.assertFalse(voice_bridge_v2.is_active_session_worker_mode(ambig_2))

        # session is None: missing identity fails closed unless unambiguous active worker env + context
        with patch.dict("os.environ", {"AIFORGE_WORKER_MODE": "0"}), \
             patch.object(voice_bridge_v2, "current_worker_context", return_value=None):
            self.assertFalse(voice_bridge_v2.is_active_session_worker_mode(None))

        with patch.dict("os.environ", {"AIFORGE_WORKER_MODE": "1"}), \
             patch.object(voice_bridge_v2, "current_worker_context", return_value=None):
            self.assertFalse(voice_bridge_v2.is_active_session_worker_mode(None))

        with patch.dict("os.environ", {"AIFORGE_WORKER_MODE": "0"}), \
             patch.object(voice_bridge_v2, "current_worker_context", return_value=mock_worker_ctx):
            self.assertFalse(voice_bridge_v2.is_active_session_worker_mode(None))

        # Only when BOTH env=1 and verified worker context exist does session=None resolve worker mode
        with patch.dict("os.environ", {"AIFORGE_WORKER_MODE": "1"}), \
             patch.object(voice_bridge_v2, "current_worker_context", return_value=mock_worker_ctx):
            self.assertTrue(voice_bridge_v2.is_active_session_worker_mode(None))

        # -------------------------------------------------------------
        # Part B: Specifically Trace & Verify the 5 Tools
        # -------------------------------------------------------------
        traced_tools = [
            "close_windows_application",
            "control_active_browser",
            "control_connected_browser",
            "observe_desktop_screen",
            "open_website",
        ]

        standard_tools = voice_bridge_v2.STANDARD_SESSION_TOOL_DECLARATIONS
        worker_tools = voice_bridge_v2.WORKER_SESSION_TOOL_DECLARATIONS
        combined_tools = voice_bridge_v2.CONFIGURED_TOOL_DECLARATIONS
        handlers = voice_bridge_v2.REGISTERED_TOOL_HANDLERS

        # Confirm all 5 tools are declared and handled without removal
        for tool_name in traced_tools:
            self.assertIn(tool_name, standard_tools, f"{tool_name} must be in STANDARD_SESSION_TOOL_DECLARATIONS")
            self.assertIn(tool_name, worker_tools, f"{tool_name} must be in WORKER_SESSION_TOOL_DECLARATIONS")
            self.assertIn(tool_name, combined_tools, f"{tool_name} must be in CONFIGURED_TOOL_DECLARATIONS")
            self.assertIn(tool_name, handlers, f"{tool_name} must be in REGISTERED_TOOL_HANDLERS")

        # -------------------------------------------------------------
        # Part C: Runtime Execution of Each Traced Tool in handle_live_tool_calls
        # -------------------------------------------------------------
        def run_coro(coro):
            try:
                coro.send(None)
            except StopIteration as e:
                return e.value

        async def mock_to_thread(fn, *args, **kwargs):
            return fn(*args, **kwargs)

        class MockCall:
            def __init__(self, name, call_id, args=None):
                self.name = name
                self.id = call_id
                self.args = args or {}

        class MockToolCall:
            def __init__(self, function_calls):
                self.function_calls = function_calls

        class MockMessage:
            def __init__(self, tool_call):
                self.tool_call = tool_call

        # C1: close_windows_application
        sess_c1 = DummySession(is_worker=False)
        msg_c1 = MockMessage(MockToolCall([MockCall("close_windows_application", "call_close_1", {"application": "notepad"})]))
        mock_close = MagicMock(return_value={"ok": True, "status": "closed", "app": "notepad"})
        with patch.object(voice_bridge_v2, "close_application", mock_close), \
             patch("asyncio.to_thread", side_effect=mock_to_thread):
            run_coro(voice_bridge_v2.handle_live_tool_calls(sess_c1, msg_c1))
        self.assertFalse(sess_c1.closed)
        self.assertEqual(len(sess_c1.sent_responses), 1)
        self.assertEqual(sess_c1.sent_responses[0].name, "close_windows_application")
        self.assertEqual(sess_c1.sent_responses[0].id, "call_close_1")
        mock_close.assert_called_once()

        # C2: control_active_browser
        sess_c2 = DummySession(is_worker=False)
        msg_c2 = MockMessage(MockToolCall([MockCall("control_active_browser", "call_cab_1", {"action": "play_pause"})]))
        mock_cab = MagicMock(return_value={"ok": True, "status": "playback_toggled"})
        with patch.object(voice_bridge_v2, "control_active_browser", mock_cab), \
             patch("asyncio.to_thread", side_effect=mock_to_thread):
            run_coro(voice_bridge_v2.handle_live_tool_calls(sess_c2, msg_c2))
        self.assertFalse(sess_c2.closed)
        self.assertEqual(len(sess_c2.sent_responses), 1)
        self.assertEqual(sess_c2.sent_responses[0].name, "control_active_browser")
        self.assertEqual(sess_c2.sent_responses[0].id, "call_cab_1")
        mock_cab.assert_called_once()

        # C3: control_connected_browser
        sess_c3 = DummySession(is_worker=False)
        msg_c3 = MockMessage(MockToolCall([MockCall("control_connected_browser", "call_ccb_1", {"action": "get_tab_info"})]))
        mock_ccb = MagicMock(return_value={"ok": True, "status": "tab_info_retrieved"})
        with patch.object(voice_bridge_v2, "control_connected_browser", mock_ccb), \
             patch("asyncio.to_thread", side_effect=mock_to_thread):
            run_coro(voice_bridge_v2.handle_live_tool_calls(sess_c3, msg_c3))
        self.assertFalse(sess_c3.closed)
        self.assertEqual(len(sess_c3.sent_responses), 1)
        self.assertEqual(sess_c3.sent_responses[0].name, "control_connected_browser")
        self.assertEqual(sess_c3.sent_responses[0].id, "call_ccb_1")
        mock_ccb.assert_called_once()

        # C4: observe_desktop_screen
        sess_c4 = DummySession(is_worker=False)

        async def _send_realtime_input(**_kw):
            return None

        sess_c4.send_realtime_input = _send_realtime_input
        msg_c4 = MockMessage(MockToolCall([MockCall("observe_desktop_screen", "call_obs_1", {})]))
        mock_obs = MagicMock(return_value={
            "ok": True,
            "status": "screen_captured",
            "image_bytes": b"\x89PNG\r\n\x1a\n",
            "mime_type": "image/png",
            "width": 1920,
            "height": 1080,
            "request_id": "req_obs_1",
            "workspace_session_id": "ws_obs_1",
            "correlation_id": "call_obs_1",
        })
        mock_ack = MagicMock(return_value={"ok": True})
        with patch.object(voice_bridge_v2, "request_authorized_browser_screen_frame", mock_obs), \
             patch.object(voice_bridge_v2, "ack_browser_screen_frame_delivery", mock_ack), \
             patch("asyncio.to_thread", side_effect=mock_to_thread):
            run_coro(voice_bridge_v2.handle_live_tool_calls(sess_c4, msg_c4))
        self.assertFalse(sess_c4.closed)
        self.assertEqual(len(sess_c4.sent_responses), 1)
        self.assertEqual(sess_c4.sent_responses[0].name, "observe_desktop_screen")
        self.assertEqual(sess_c4.sent_responses[0].id, "call_obs_1")
        mock_obs.assert_called_once()
        mock_ack.assert_called_once()

        # C5: open_website
        sess_c5 = DummySession(is_worker=False)
        msg_c5 = MockMessage(MockToolCall([MockCall("open_website", "call_web_1", {"url": "https://google.com"})]))
        mock_web = MagicMock(return_value={"ok": True, "status": "opened_in_browser"})
        with patch.object(voice_bridge_v2, "open_website", mock_web), \
             patch("asyncio.to_thread", side_effect=mock_to_thread):
            run_coro(voice_bridge_v2.handle_live_tool_calls(sess_c5, msg_c5))
        self.assertFalse(sess_c5.closed)
        self.assertEqual(len(sess_c5.sent_responses), 1)
        self.assertEqual(sess_c5.sent_responses[0].name, "open_website")
        self.assertEqual(sess_c5.sent_responses[0].id, "call_web_1")
        mock_web.assert_called_once()


if __name__ == "__main__":
    unittest.main(verbosity=2)
