"""Guarded keyboard-based control of the active Windows browser for AIForge V2.

This module deliberately supports a small set of deterministic actions. It does
not scrape pages, , click ads, or execute arbitrary JavaScript.
"""
from __future__ import annotations

import os
import ctypes
import re
from ctypes import wintypes
from typing import Any
from urllib.parse import quote_plus

def _registered_browser_paths() -> set[str]:
    """Discover installed browsers registered with Windows."""

    try:
        import winreg
    except ImportError:
        return set()

    roots = (
        (winreg.HKEY_CURRENT_USER,
         r"Software\Clients\StartMenuInternet"),

        (winreg.HKEY_LOCAL_MACHINE,
         r"SOFTWARE\Clients\StartMenuInternet"),

        (winreg.HKEY_LOCAL_MACHINE,
         r"SOFTWARE\WOW6432Node\Clients\StartMenuInternet"),
    )

    registered = set()

    for hive, root in roots:
        try:
            with winreg.OpenKey(hive, root) as parent:

                count = winreg.QueryInfoKey(parent)[0]

                for index in range(count):

                    try:
                        client = winreg.EnumKey(parent, index)

                        command_key = (
                            root + "\\" + client
                            + r"\shell\open\command"
                        )

                        with winreg.OpenKey(
                            hive,
                            command_key,
                        ) as key:

                            command = winreg.QueryValueEx(
                                key,
                                None,
                            )[0]

                        command = os.path.expandvars(
                            str(command)
                        ).strip()

                        match = re.match(
                            r'^\s*(?:"([^"]+?\.exe)"|([^"]+?\.exe))(?=\s|$)',
                            command,
                            re.IGNORECASE,
                        )

                        if not match:
                            continue

                        executable = match.group(1) or match.group(2)

                        if os.path.isfile(executable):

                            registered.add(
                                os.path.normcase(
                                    os.path.abspath(executable)
                                )
                            )

                    except (OSError, ValueError):
                        continue

        except OSError:
            continue

    return registered


def _is_registered_browser(process_path: str) -> bool:

    if not process_path:
        return False

    normalized = os.path.normcase(
        os.path.abspath(process_path)
    )

    return normalized in _registered_browser_paths()

YOUTUBE_ACTIONS = {"toggle_playback", "fullscreen", "mute_toggle"}


def _normalize(value: str) -> str:
    value = (value or "").casefold()
    value = re.sub(r"[^\w\u0900-\u097f]+", " ", value, flags=re.UNICODE)
    return re.sub(r"\s+", " ", value).strip()


def _contains_phrase(text: str, phrases: tuple[str, ...]) -> bool:
    normalized = f" {_normalize(text)} "
    return any(f" {_normalize(phrase)} " in normalized for phrase in phrases)


def validate_browser_intent(action: str, transcript: str, text: str = "") -> bool:
    """Require a direct, relevant spoken instruction for every browser action."""
    spoken = _normalize(transcript)
    if not spoken:
        return False

    if action == "toggle_playback":
        return _contains_phrase(spoken, (
            "play", "pause", "stop", "video chalao", "video chala do",
            "video roko", "video rok do", "video band karo", "chalao",
            "रोक दो", "रोको", "चलाओ", "पॉज करो", "प्ले करो",
        ))

    if action == "fullscreen":
        return _contains_phrase(spoken, (
            "fullscreen", "full screen", "पूरी स्क्रीन", "फुल स्क्रीन",
        ))

    if action == "mute_toggle":
        return _contains_phrase(spoken, (
            "mute", "unmute", "आवाज बंद", "आवाज चालू", "म्यूट", "अनम्यूट",
        ))

    if action == "search_youtube":

        has_search_or_play_intent = _contains_phrase(spoken, (
            "search", "search karo", "search kar do",
            "find", "dhundo", "dhoondo", "khojo",
            "play karo", "play kar do", "play this",
            "watch", "watch karo",
            "episode play", "video play",
            "chalao", "chala do", "dikhao",
            "प्ले", "प्ले करो", "चलाओ",
            "चला दो", "दिखाओ", "देखो",
            "एपिसोड", "वीडियो चलाओ","search करो",
            "search कर दो",
            "सर्च करो",
            "सर्च कर दो",
            "सर्च करके दिखाओ",
            "video dikhao",
            "tutorial dikhao",
            "वीडियो दिखाओ",
            "ट्यूटोरियल दिखाओ",
            "वीडियो खोजो",
            "वीडियो ढूंढो",
            "वीडियो ढूँढो",
        ))



        query = str(text or "").strip()

        return bool(
            has_search_or_play_intent
            and query
            and len(query) <= 160
        )

    if action == "type_text":
        if not _contains_phrase(spoken, (
            "type", "type karo", "write", "likho", "likh do", "लिखो", "लिख दो", "टाइप करो",
        )):
            return False
        payload = _normalize(text)
        return bool(payload and payload in spoken)

    if action == "scroll_down":
        return _contains_phrase(spoken, (
            "scroll down", "neeche scroll", "neeche karo", "नीचे स्क्रॉल", "नीचे जाओ",
        ))

    if action == "scroll_up":
        return _contains_phrase(spoken, (
            "scroll up", "upar scroll", "upar karo", "ऊपर स्क्रॉल", "ऊपर जाओ",
        ))

    if action == "back":
        return _contains_phrase(spoken, (
            "go back", "back jao", "peeche jao", "वापस जाओ", "पीछे जाओ",
        ))

    if action == "forward":
        return _contains_phrase(spoken, (
            "go forward", "forward jao", "aage jao", "आगे जाओ",
        ))

    if action == "refresh":
        return _contains_phrase(spoken, (
            "refresh", "reload", "page refresh", "पेज रिफ्रेश", "रीलोड",
        ))

    return False


def _process_path_for_hwnd(hwnd: int) -> str | None:

    if not hasattr(ctypes, "windll"):
        return None

    user32 = ctypes.windll.user32
    kernel32 = ctypes.windll.kernel32

    pid = wintypes.DWORD()
    user32.GetWindowThreadProcessId(hwnd, ctypes.byref(pid))

    if not pid.value:
        return None

    process = kernel32.OpenProcess(
        0x1000,
        False,
        pid.value,
    )

    if not process:
        return None

    try:
        buffer = ctypes.create_unicode_buffer(32768)
        size = wintypes.DWORD(len(buffer))

        if not kernel32.QueryFullProcessImageNameW(
            process, 0, buffer, ctypes.byref(size)
        ):
            return None

        return buffer.value

    finally:
        kernel32.CloseHandle(process)


def _foreground_window() -> dict[str, Any]:

    if not hasattr(ctypes, "windll"):
        return {
            "ok": False,
            "status": "unsupported_os",
            "message": "Browser control is Windows-only.",
        }

    user32 = ctypes.windll.user32
    hwnd = user32.GetForegroundWindow()

    if not hwnd:
        return {
            "ok": False,
            "status": "no_foreground_window",
            "message": "There is no active window.",
        }

    process_path = _process_path_for_hwnd(int(hwnd))

    if not process_path:
        return {
            "ok": False,
            "status": "process_unavailable",
            "message": "Could not identify the active window process.",
        }

    title_length = user32.GetWindowTextLengthW(hwnd)
    title_buffer = ctypes.create_unicode_buffer(
        max(1, title_length + 1)
    )

    user32.GetWindowTextW(
        hwnd,
        title_buffer,
        len(title_buffer),
    )

    return {
        "ok": True,
        "process": os.path.basename(process_path).casefold(),
        "process_path": process_path,
        "is_browser": _is_registered_browser(process_path),
        "title": title_buffer.value,
        "hwnd": int(hwnd),
    }


def _activate_browser_window(
    timeout_seconds: float = 6.0,
) -> dict[str, Any]:

    import time
    import pygetwindow

    registered = _registered_browser_paths()

    if not registered:
        return {
            "ok": False,
            "status": "no_registered_browsers",
            "message": "No registered Windows browsers were found.",
        }

    deadline = time.monotonic() + timeout_seconds

    while time.monotonic() < deadline:

        candidates = []

        try:
            from window_compat import get_active_window_safe, list_windows_safe

            current_window = get_active_window_safe(pygetwindow)
            current_hwnd = int(
                getattr(current_window, "_hWnd", 0) or 0
            )

            for window in list_windows_safe(pygetwindow):

                hwnd = int(getattr(window, "_hWnd", 0) or 0)

                if not hwnd:
                    continue

                process_path = _process_path_for_hwnd(hwnd)

                if not process_path:
                    continue

                normalized = os.path.normcase(
                    os.path.abspath(process_path)
                )

                if normalized in registered:
                    candidates.append(window)

            candidates.sort(
                key=lambda window: (
                    "youtube" not in (window.title or "").casefold(),
                    int(getattr(window, "_hWnd", 0) or 0) != current_hwnd,
                )
            )

            for candidate in candidates:

                try:
                    hwnd = int(
                        getattr(candidate, "_hWnd", 0) or 0
                    )

                    if candidate.isMinimized:
                        candidate.restore()

                    candidate.activate()
                    time.sleep(0.35)

                    actual_window = get_active_window_safe(pygetwindow)

                    actual_hwnd = int(
                        getattr(actual_window, "_hWnd", 0) or 0
                    )

                    # Verify the exact window we activated.
                    if actual_hwnd != hwnd:
                        continue

                    active = _foreground_window()

                    if active.get("ok") and active.get("is_browser"):
                        return active

                except Exception:
                    continue

        except Exception:
            print("Browser window discovery failed.")

        time.sleep(0.25)

    return {
        "ok": False,
        "status": "browser_activation_failed",
        "message": "Could not activate a registered browser window.",
    }


def control_active_browser(action: str, transcript: str, text: str = "") -> dict[str, Any]:
    """Perform a validated keyboard action in the currently focused browser."""
    if action not in {
        "toggle_playback", "fullscreen", "mute_toggle", "search_youtube",
        "type_text", "scroll_down", "scroll_up", "back", "forward", "refresh",
    }:
        return {"ok": False, "status": "unsupported_action", "message": "That browser action is not supported."}

    if not validate_browser_intent(action, transcript, text):
        return {"ok": False, "status": "blocked_unclear_intent", "message": "I could not verify a clear matching command in the recognized speech. Please repeat it."}

    if action == "search_youtube":
        window = _activate_browser_window()
    else:
        window = _foreground_window()

    if not window.get("ok"):
        return window

    if not window.get("is_browser"):
        return {
            "ok": False,
            "status": "browser_not_foreground",
            "message": "Please bring the browser window to the front, then repeat the command."
        }
   
    title = str(window.get("title", ""))
    if action in YOUTUBE_ACTIONS and "youtube" not in title.casefold():
        return {"ok": False, "status": "not_youtube_page", "message": "Please open a YouTube page in the active browser first."}

    try:
        import pyautogui  # type: ignore
    except ImportError:
        return {"ok": False, "status": "dependency_missing", "message": "Browser keyboard controls need pyautogui. Install it in the voice bridge virtual environment."}

    try:
        pyautogui.PAUSE = 0.04
        pyautogui.FAILSAFE = True

        if action == "toggle_playback":
            # YouTube's K shortcut toggles playback. It does not seek to the start.
            pyautogui.press("k")
            message = "Sent YouTube play/pause toggle."
        elif action == "fullscreen":
            pyautogui.press("f")
            message = "Toggled YouTube fullscreen."
        elif action == "mute_toggle":
            pyautogui.press("m")
            message = "Toggled YouTube mute."
        elif action == "search_youtube":
            from pyperclip import copy  # type: ignore
            search_url = "https://www.youtube.com/results?search_query=" + quote_plus(text.strip())
            copy(search_url)
            pyautogui.hotkey("ctrl", "l")
            pyautogui.hotkey("ctrl", "v")
            pyautogui.press("enter")
            message = f"Searching YouTube for {text.strip()}."
        elif action == "type_text":
            from pyperclip import copy  # type: ignore
            if not text or len(text) > 2000:
                return {"ok": False, "status": "invalid_text", "message": "The text is empty or too long."}
            copy(text)
            pyautogui.hotkey("ctrl", "v")
            message = "Pasted the dictated text into the currently focused browser field."
        elif action == "scroll_down":
            pyautogui.scroll(-4)
            message = "Scrolled the active browser page down."
        elif action == "scroll_up":
            pyautogui.scroll(4)
            message = "Scrolled the active browser page up."
        elif action == "back":
            pyautogui.hotkey("alt", "left")
            message = "Went back one browser page."
        elif action == "forward":
            pyautogui.hotkey("alt", "right")
            message = "Went forward one browser page."
        else:  # refresh
            pyautogui.hotkey("ctrl", "r")
            message = "Refreshed the active browser page."

        return {
            "ok": True,
            "status": "action_sent",
            "action": action,
            "window_title": title,
            "message": message,
        }
    except Exception as exc:
        return {
            "ok": False,
            "status": "action_failed",
            "message": f"Browser action failed: {type(exc).__name__}: {exc}",
        }
