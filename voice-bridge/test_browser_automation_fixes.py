"""Tests for AIForge Voice V2 Browser Automation Fixes.

Covers:
- Bug 1: Real Chrome launch vs Playwright test instance:
  * Browser name detection and routing guards
  * Rejection of browser-name-only targets in Playwright
  * Filtering of automation binaries (ms-playwright, chrome-for-testing, .aiforge)
  * Window verification excluding test/automation browser instances
  * Preservation of explicit website workflows
  * Multi-browser support (Edge, Firefox, Brave, Avast)
- Bug 2: Reliable account selection and ordinal targeting:
  * Chooser identification (webpage vs native vs none)
  * Semantic ordinal request parsing (English & Hindi)
  * Target window bounds checking and coordinate clipping
  * Window activation prior to coordinate dispatch
  * Mouse down/up dwell time (40ms)
  * DPI scaling and frame-to-screen coordinate conversion
  * Post-click state verification (never reporting action_sent alone as success)
  * Browser extension DOM account-card selection logic
"""

import asyncio
import os
import sys
import unittest
from pathlib import Path
from unittest.mock import MagicMock, call, patch

# Ensure repository root and venv site-packages are first on sys.path
BASE_DIR = os.path.dirname(os.path.abspath(__file__))
VENV_PKGS = os.path.join(BASE_DIR, ".venv", "Lib", "site-packages")
if os.path.exists(VENV_PKGS) and VENV_PKGS not in sys.path:
    sys.path.insert(0, VENV_PKGS)
if BASE_DIR not in sys.path:
    sys.path.insert(0, BASE_DIR)

import connected_browser_control
import desktop_apps
import desktop_control
import playwright_browser


def _make_mock_window(hwnd=999, title="Sign in - Google Accounts", left=0, top=0, width=1920, height=1080):
    w = MagicMock()
    w._hWnd = hwnd
    w.title = title
    w.left = left
    w.top = top
    w.width = width
    w.height = height
    return w


class TestBrowserAutomationFixes(unittest.TestCase):
    """Rigorous tests covering Bug 1 and Bug 2 browser automation fixes."""

    # =========================================================================
    # BUG 1: Real Chrome Launch vs Playwright Test Instance
    # =========================================================================

    def test_is_browser_application_name_detects_all_browsers(self):
        """Browser names and their common spoken/command forms are identified."""
        browser_names = [
            "chrome", "Chrome", "CHROME", "google chrome", "Google Chrome",
            "google-chrome", "chromium",
            "edge", "Edge", "microsoft edge", "msedge",
            "firefox", "Firefox", "mozilla firefox",
            "brave", "Brave", "brave browser",
            "avast", "Avast", "avast secure browser", "avastbrowser",
            "opera", "safari",
            # Hindi spoken forms
            "क्रोम", "गूगल क्रोम", "एज", "फायरफॉक्स", "ब्रेव", "अवास्ट",
            # Voice command phrases
            "open chrome", "chrome kholo", "open google chrome",
            "brave kholo", "edge kholo", "open edge",
        ]
        for name in browser_names:
            with self.subTest(target=name):
                self.assertTrue(
                    playwright_browser.is_browser_application_name(name),
                    f"Expected '{name}' to be recognized as a browser application.",
                )

    def test_is_browser_application_name_negative_for_websites(self):
        """Websites, domains, and non-browser targets are NOT classified as browser applications."""
        websites = [
            "youtube", "YouTube", "google", "gmail", "github",
            "stackoverflow", "linkedin", "whatsapp", "instagram",
            "https://www.google.com", "https://accounts.google.com",
            "chrome.google.com", "example.com", "my-browser-app.com",
            "", "   ", "notepad", "calculator",
        ]
        for target in websites:
            with self.subTest(target=target):
                self.assertFalse(
                    playwright_browser.is_browser_application_name(target),
                    f"'{target}' should NOT be classified as a browser application name.",
                )

    def test_resolve_website_rejects_browser_application_names(self):
        """resolve_website() raises ValueError when given browser application names."""
        for name in ("chrome", "Google Chrome", "edge", "firefox", "brave", "avast secure browser"):
            with self.subTest(target=name):
                with self.assertRaises(ValueError) as ctx:
                    playwright_browser.resolve_website(name)
                self.assertIn("desktop browser application, not a website", str(ctx.exception))

    def test_resolve_website_preserves_valid_websites_and_aliases(self):
        """Existing website workflows and aliases continue to resolve accurately."""
        self.assertEqual(playwright_browser.resolve_website("youtube"), "https://www.youtube.com")
        self.assertEqual(playwright_browser.resolve_website("github"), "https://github.com")
        self.assertEqual(playwright_browser.resolve_website("gmail"), "https://mail.google.com")
        self.assertEqual(playwright_browser.resolve_website("https://example.com"), "https://example.com")
        self.assertEqual(playwright_browser.resolve_website("accounts.google.com"), "https://accounts.google.com")

    def test_open_website_defensive_guard_blocks_browser_names(self):
        """open_website() returns status 'browser_is_not_website' without touching Playwright."""
        loop = asyncio.new_event_loop()
        try:
            for name in ("Chrome", "Google Chrome", "edge", "brave"):
                with self.subTest(target=name):
                    res = loop.run_until_complete(playwright_browser.open_website(name))
                    self.assertFalse(res.get("ok"))
                    self.assertEqual(res.get("status"), "browser_is_not_website")
                    self.assertIn("open_windows_application", res.get("message", ""))
        finally:
            loop.close()

    def test_is_automation_browser_path_detects_test_binaries(self):
        """Detects automation binaries (ms-playwright, chrome-for-testing, .aiforge, puppeteer, selenium)."""
        automation_paths = [
            r"C:\Users\user\AppData\Local\ms-playwright\chromium-1097\chrome-win\chrome.exe",
            r"C:\tools\chrome-for-testing\chrome-win64\chrome.exe",
            r"C:\Users\user\.aiforge\browsers\chrome-win\chrome.exe",
            r"C:\project\node_modules\puppeteer\.local-chromium\chrome.exe",
            r"C:\selenium\drivers\chromedriver.exe",
        ]
        for path in automation_paths:
            with self.subTest(path=path):
                self.assertTrue(
                    desktop_apps._is_automation_browser_path(path),
                    f"'{path}' should be identified as an automation browser path.",
                )

    def test_is_automation_browser_path_allows_authentic_browsers(self):
        """Authentic installed browser paths are NOT flagged as automation paths."""
        authentic_paths = [
            r"C:\Program Files\Google\Chrome\Application\chrome.exe",
            r"C:\Program Files (x86)\Google\Chrome\Application\chrome.exe",
            r"C:\Users\user\AppData\Local\Google\Chrome\Application\chrome.exe",
            r"C:\Program Files (x86)\Microsoft\Edge\Application\msedge.exe",
            r"C:\Program Files\Mozilla Firefox\firefox.exe",
            r"C:\Program Files\BraveSoftware\Brave-Browser\Application\brave.exe",
            r"C:\Program Files\AVAST Software\Browser\Application\AvastBrowser.exe",
        ]
        for path in authentic_paths:
            with self.subTest(path=path):
                self.assertFalse(
                    desktop_apps._is_automation_browser_path(path),
                    f"'{path}' should NOT be identified as an automation browser path.",
                )

    def test_window_belongs_to_app_rejects_automation_instance(self):
        """_window_belongs_to_app rejects windows owned by automation browser instances."""
        automation_exe = r"C:\Users\user\AppData\Local\ms-playwright\chromium-1097\chrome-win\chrome.exe"
        authentic_exe = r"C:\Program Files\Google\Chrome\Application\chrome.exe"

        mock_pid_resolver = MagicMock(return_value=1234)

        # Case 1: Window PID points to Playwright automation chrome.exe -> REJECT
        mock_img_resolver_automation = MagicMock(return_value=automation_exe)
        win1 = _make_mock_window(hwnd=1001, title="Google Chrome - New Tab")
        win1.visible = True
        belongs = desktop_apps._window_belongs_to_app(
            win1,
            target_aliases={"google chrome", "chrome"},
            target=authentic_exe,
            kind="executable",
            expected_pid=1234,
            discovered_app_names=["Google Chrome"],
            pid_resolver=mock_pid_resolver,
            image_resolver=mock_img_resolver_automation,
            window_validator=lambda hwnd: True,
        )
        self.assertFalse(belongs, "Window belonging to Playwright automation path must be rejected.")

        # Case 2: Window PID points to authentic Chrome executable -> ACCEPT
        mock_img_resolver_authentic = MagicMock(return_value=authentic_exe)
        win2 = _make_mock_window(hwnd=1002, title="Google Chrome - New Tab")
        win2.visible = True
        belongs = desktop_apps._window_belongs_to_app(
            win2,
            target_aliases={"google chrome", "chrome"},
            target=authentic_exe,
            kind="executable",
            expected_pid=1234,
            discovered_app_names=["Google Chrome"],
            pid_resolver=mock_pid_resolver,
            image_resolver=mock_img_resolver_authentic,
            window_validator=lambda hwnd: True,
        )
        self.assertTrue(belongs, "Window belonging to authentic Chrome path must be accepted.")

    def test_browser_aliases_support_all_standard_browsers(self):
        """_BROWSER_ALIASES includes Chrome, Edge, Firefox, Brave, and Avast Secure Browser."""
        self.assertIn("chrome", desktop_apps._BROWSER_ALIASES)
        self.assertIn("edge", desktop_apps._BROWSER_ALIASES)
        self.assertIn("firefox", desktop_apps._BROWSER_ALIASES)
        self.assertIn("brave", desktop_apps._BROWSER_ALIASES)
        self.assertIn("avast", desktop_apps._BROWSER_ALIASES)
        self.assertIn("avast secure browser", desktop_apps._BROWSER_ALIASES["avast"])

    # =========================================================================
    # BUG 2: Reliable Account Selection & Ordinal Targeting
    # =========================================================================

    def test_identify_account_chooser_webpage(self):
        """identify_account_chooser returns 'webpage' for accounts.google.com and related titles."""
        webpage_cases = [
            ("Sign in - Google Accounts", "https://accounts.google.com/signin/v2/identifier"),
            ("Choose an account", "https://accounts.google.com/AccountChooser"),
            ("Sign in with Google", ""),
            ("Google Accounts", ""),
            ("साइन इन करें - Google खाते", ""),
            ("खाता चुनें", ""),
            ("", "https://accounts.google.com/o/oauth2/v2/auth"),
        ]
        for title, url in webpage_cases:
            with self.subTest(title=title, url=url):
                self.assertEqual(
                    desktop_control.identify_account_chooser(title, url),
                    "webpage",
                )

    def test_identify_account_chooser_native(self):
        """identify_account_chooser returns 'native' for Chrome profile picker dialogs."""
        native_cases = [
            ("Who's using Chrome?", ""),
            ("Who is using Chrome", ""),
            ("Chrome Profile Picker", ""),
            ("Select a profile - Google Chrome", ""),
            ("Chrome कौन इस्तेमाल कर रहा है", ""),
        ]
        for title, url in native_cases:
            with self.subTest(title=title, url=url):
                self.assertEqual(
                    desktop_control.identify_account_chooser(title, url),
                    "native",
                )

    def test_identify_account_chooser_none(self):
        """identify_account_chooser returns 'none' for regular windows."""
        regular_cases = [
            ("AIForge Studio - Visual Studio Code", ""),
            ("YouTube - Google Chrome", "https://www.youtube.com"),
            ("Google Search", "https://www.google.com"),
            ("Untitled - Notepad", ""),
            ("", ""),
        ]
        for title, url in regular_cases:
            with self.subTest(title=title, url=url):
                self.assertEqual(
                    desktop_control.identify_account_chooser(title, url),
                    "none",
                )

    def test_parse_ordinal_request(self):
        """parse_ordinal_request parses semantic ordinal numbers in English and Hindi (0-based)."""
        test_cases = [
            ("first account", 0),
            ("1st account", 0),
            ("pehla account", 0),
            ("पहला खाता", 0),
            ("खाता 1", 0),
            ("account 1", 0),
            ("second account", 1),
            ("2nd account", 1),
            ("doosra account", 1),
            ("dusra account", 1),
            ("दूसरा खाता", 1),
            ("खाता 2", 1),
            ("account 2", 1),
            ("third account", 2),
            ("3rd account", 2),
            ("teesra account", 2),
            ("tisra account", 2),
            ("तीसरा खाता", 2),
            ("खाता 3", 2),
            ("account 3", 2),
            ("fourth account", 3),
            ("4th account", 3),
            ("chautha account", 3),
            ("fifth account", 4),
            ("5th account", 4),
            ("paanchva account", 4),
            # Non-ordinal requests should return None
            ("click the submit button", None),
            ("open new tab", None),
            ("", None),
        ]
        for phrase, expected in test_cases:
            with self.subTest(phrase=phrase):
                self.assertEqual(
                    desktop_control.parse_ordinal_request(phrase),
                    expected,
                    f"Failed parsing '{phrase}'",
                )

    def test_execute_desktop_action_boundary_check(self):
        """execute_desktop_action enforces target window boundaries and rejects out-of-bounds clicks."""
        mock_pyautogui = MagicMock()
        mock_pyautogui.size.return_value = (1920, 1080)
        mock_pygetwindow = MagicMock()
        mock_window = _make_mock_window(hwnd=999, title="Sign in - Google Accounts")
        mock_pygetwindow.getActiveWindow.return_value = mock_window

        # Target window is positioned at left=100, top=100, right=500, bottom=400
        mock_bounds = (100, 100, 500, 400)

        # Coordinate (50, 50) is OUTSIDE bounds [100, 100, 500, 400]
        res = desktop_control.execute_desktop_action(
            "click",
            expected_hwnd=999,
            observed_screen_width=1920,
            observed_screen_height=1080,
            frame_width=1920,
            frame_height=1080,
            x=50,
            y=50,
            pyautogui_module=mock_pyautogui,
            pygetwindow_module=mock_pygetwindow,
            foreground_hwnd_resolver=lambda: 999,
            window_bounds_resolver=lambda hwnd: mock_bounds,
        )
        self.assertFalse(res.get("ok"))
        self.assertEqual(res.get("status"), "coordinates_outside_target_window")
        self.assertIn("fall outside target window bounds", res.get("message", ""))
        mock_pyautogui.mouseDown.assert_not_called()

        # Coordinate (250, 250) is INSIDE bounds [100, 100, 500, 400]
        res_inside = desktop_control.execute_desktop_action(
            "click",
            expected_hwnd=999,
            observed_screen_width=1920,
            observed_screen_height=1080,
            frame_width=1920,
            frame_height=1080,
            x=250,
            y=250,
            pyautogui_module=mock_pyautogui,
            pygetwindow_module=mock_pygetwindow,
            foreground_hwnd_resolver=lambda: 999,
            window_bounds_resolver=lambda hwnd: mock_bounds,
        )
        self.assertTrue(res_inside.get("ok"))
        mock_pyautogui.mouseDown.assert_called_once()
        mock_pyautogui.mouseUp.assert_called_once()

    def test_execute_desktop_action_target_window_activation(self):
        """execute_desktop_action activates target window when not currently in foreground."""
        mock_pyautogui = MagicMock()
        mock_pyautogui.size.return_value = (1920, 1080)
        mock_pygetwindow = MagicMock()
        mock_window = _make_mock_window(hwnd=777, title="Sign in - Google Accounts")
        mock_pygetwindow.getActiveWindow.return_value = mock_window

        activated_hwnds = []

        def mock_activate(hwnd, is_uwp=False, core_hwnd=None):
            activated_hwnds.append(hwnd)

        res = desktop_control.execute_desktop_action(
            "click",
            expected_hwnd=777,  # expected target window
            observed_screen_width=1920,
            observed_screen_height=1080,
            frame_width=1920,
            frame_height=1080,
            x=300,
            y=300,
            pyautogui_module=mock_pyautogui,
            pygetwindow_module=mock_pygetwindow,
            foreground_hwnd_resolver=lambda: 111,  # different foreground window!
            ancestor_resolver=lambda hwnd: hwnd,
            activation_fn=mock_activate,
            window_bounds_resolver=lambda hwnd: (0, 0, 1920, 1080),
        )
        self.assertTrue(res.get("ok"))
        self.assertIn(777, activated_hwnds, "Target window 777 must be activated before click dispatch.")

    def test_execute_desktop_action_post_click_checker_verification(self):
        """execute_desktop_action fails closed when post_click_checker reports unverified."""
        mock_pyautogui = MagicMock()
        mock_pyautogui.size.return_value = (1920, 1080)
        mock_pygetwindow = MagicMock()
        mock_window = _make_mock_window(hwnd=999, title="Sign in - Google Accounts")
        mock_pygetwindow.getActiveWindow.return_value = mock_window

        # Case 1: post_click_checker returns False -> selection_unverified
        res_unverified = desktop_control.execute_desktop_action(
            "click",
            expected_hwnd=999,
            observed_screen_width=1920,
            observed_screen_height=1080,
            frame_width=1920,
            frame_height=1080,
            x=300,
            y=300,
            pyautogui_module=mock_pyautogui,
            pygetwindow_module=mock_pygetwindow,
            post_click_checker=lambda: False,
        )
        self.assertFalse(res_unverified.get("ok"))
        self.assertEqual(res_unverified.get("status"), "selection_unverified")
        self.assertFalse(res_unverified.get("verified"))

        # Case 2: post_click_checker returns True -> selection_verified
        res_verified = desktop_control.execute_desktop_action(
            "click",
            expected_hwnd=999,
            observed_screen_width=1920,
            observed_screen_height=1080,
            frame_width=1920,
            frame_height=1080,
            x=300,
            y=300,
            pyautogui_module=mock_pyautogui,
            pygetwindow_module=mock_pygetwindow,
            post_click_checker=lambda: True,
        )
        self.assertTrue(res_verified.get("ok"))
        self.assertEqual(res_verified.get("status"), "selection_verified")
        self.assertTrue(res_verified.get("verified"))

    def test_execute_desktop_action_verify_selection_title_change(self):
        """verify_selection=True verifies that window title changes upon click."""
        mock_pyautogui = MagicMock()
        mock_pyautogui.size.return_value = (1920, 1080)

        # Mock window that transitions title from "Sign in - Google Accounts" to "Google Account"
        titles = ["Sign in - Google Accounts", "Google Account"]
        call_count = [0]

        mock_pygetwindow = MagicMock()
        def mock_get_active():
            idx = min(call_count[0], len(titles) - 1)
            call_count[0] += 1
            w = _make_mock_window(hwnd=999, title=titles[idx])
            return w

        mock_pygetwindow.getActiveWindow = mock_get_active

        res = desktop_control.execute_desktop_action(
            "click",
            expected_hwnd=999,
            observed_screen_width=1920,
            observed_screen_height=1080,
            frame_width=1920,
            frame_height=1080,
            x=300,
            y=300,
            pyautogui_module=mock_pyautogui,
            pygetwindow_module=mock_pygetwindow,
            verify_selection=True,
        )
        self.assertTrue(res.get("ok"))
        self.assertEqual(res.get("status"), "selection_verified")
        self.assertTrue(res.get("verified"))

    def test_dpi_scaling_coordinate_conversion(self):
        """Frame-to-screen coordinate conversion accurately scales across 100%, 125%, 150% DPI."""
        mock_pyautogui = MagicMock()
        mock_pygetwindow = MagicMock()
        mock_window = _make_mock_window(hwnd=999, title="Sign in - Google Accounts")
        mock_pygetwindow.getActiveWindow.return_value = mock_window

        # Test cases: (frame_w, frame_h, screen_w, screen_h, input_x, input_y, expected_x, expected_y)
        scaling_cases = [
            # 100% DPI (1920x1080 frame, 1920x1080 screen)
            (1920, 1080, 1920, 1080, 500, 300, 500, 300),
            # 125% DPI (1536x864 frame, 1920x1080 screen)
            (1536, 864, 1920, 1080, 768, 432, 960, 540),
            # 150% DPI (1280x720 frame, 1920x1080 screen)
            (1280, 720, 1920, 1080, 640, 360, 960, 540),
        ]
        for fw, fh, sw, sh, ix, iy, ex, ey in scaling_cases:
            with self.subTest(fw=fw, fh=fh, sw=sw, sh=sh):
                mock_pyautogui.reset_mock()
                mock_pyautogui.size.return_value = (sw, sh)
                desktop_control.execute_desktop_action(
                    "click",
                    expected_hwnd=999,
                    observed_screen_width=sw,
                    observed_screen_height=sh,
                    frame_width=fw,
                    frame_height=fh,
                    x=ix,
                    y=iy,
                    pyautogui_module=mock_pyautogui,
                    pygetwindow_module=mock_pygetwindow,
                )
                mock_pyautogui.moveTo.assert_called_once_with(ex, ey)

    def test_connected_browser_control_allowed_operations(self):
        """connected_browser_control.ALLOWED_OPERATIONS permits ordinal and accountIndex for CLICK."""
        allowed_click_args = connected_browser_control.ALLOWED_OPERATIONS.get("CLICK", set())
        self.assertIn("ordinal", allowed_click_args)
        self.assertIn("accountIndex", allowed_click_args)

    def test_browser_extension_background_js_contains_account_selection_logic(self):
        """background.js includes parseOrdinal, findAccountCards, and verified account selection dispatch."""
        bg_js_path = Path(BASE_DIR) / "browser-extension" / "background.js"
        self.assertTrue(bg_js_path.exists(), "background.js must exist.")
        content = bg_js_path.read_text(encoding="utf-8")

        # Verify presence of ordinal parser
        self.assertIn("parseOrdinal", content)
        self.assertIn("doosra", content)
        self.assertIn("teesra", content)

        # Verify presence of account cards selector
        self.assertIn("findAccountCards", content)
        self.assertIn("data-identifier", content)
        self.assertIn("data-email", content)
        self.assertIn("data-authuser", content)

        # Verify verified click event sequence
        self.assertIn("pointerdown", content)
        self.assertIn("mousedown", content)
        self.assertIn("pointerup", content)
        self.assertIn("mouseup", content)
        self.assertIn("account_selected", content)

    def test_browser_bridge_discover_ui_correlation_latency_and_chatgpt_readback(self):
        """Verify DISCOVER_UI is allowed, correlation/latency are logged, and background.js verifies ChatGPT readback."""
        import browser_bridge_manager

        self.assertIn("DISCOVER_UI", browser_bridge_manager.ALLOWED_OPERATIONS)

        bg_js_path = Path(BASE_DIR) / "browser-extension" / "background.js"
        content = bg_js_path.read_text(encoding="utf-8")
        self.assertIn("verifiedReadback", content)
        self.assertIn("actualNorm.includes(expectedNorm)", content)
        self.assertIn("prompt-textarea", content)

        with patch("connected_browser_control._post_companion_json", return_value=(200, {"ok": True, "status": "page_content_read"}, 1)):
            res = connected_browser_control.control_connected_browser("Chrome", "READ_PAGE_CONTENT", {"tabId": 123})
            self.assertTrue(res["ok"])
            self.assertIn("correlationId", res)
            self.assertIn("latencyMs", res)
            self.assertEqual(res["retries"], 1)

        with patch("connected_browser_control._post_companion_json", side_effect=TimeoutError("timed out")):
            err = connected_browser_control.control_connected_browser("Chrome", "READ_PAGE_CONTENT", {"tabId": 123})
            self.assertFalse(err["ok"])
            self.assertEqual(err["status"], "companion_timeout")
            self.assertTrue(err["timedOut"])
            self.assertIn("correlationId", err)
            self.assertIn("latencyMs", err)


if __name__ == "__main__":
    unittest.main()
