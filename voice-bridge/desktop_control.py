"""Guarded Windows desktop observation and input controls for AIForge Voice V2.

This module provides local primitives only:
- Capture a JPEG screenshot and active-window metadata.
- Click, move, scroll, type, and press a restricted set of keys.
- Reject actions when the active window or screen geometry has changed.

It does not execute shell commands, solve CAPTCHAs, or click advertisements.
"""

from __future__ import annotations

import io
import os
import re
import time
import logging
import ctypes
import threading
import uuid
import hashlib
from ctypes import wintypes
from typing import Any, Optional

from ui_autonomy_engine import GLOBAL_DESKTOP_INPUT_LOCK

logger = logging.getLogger(__name__)

from desktop_apps import (
    _window_pid,
    _pid_image_name,
    _process_package_family_name,
    _find_core_window_hwnd,
    _is_uwp_window_pair,
    _same_executable_path,
    _is_valid_visible_window,
    _resolve_shortcut_target,
    extract_target_application,
    _get_window_style,
    _get_ancestor_root,
    _get_foreground_hwnd,
    _get_focus_hwnd,
    _get_window_text,
    is_window_visible,
    is_window_foreground,
    is_keyboard_focus_in_app,
    _activate_and_focus_window,
    find_application_window,
)

SAFE_KEYS = {
    "enter", "tab", "esc", "backspace", "delete",
    "home", "end", "pageup", "pagedown",
    "up", "down", "left", "right", "space",
    "f5", "f6",
}

SAFE_HOTKEYS = {
    "ctrl+a",
    "ctrl+c",
    "ctrl+v",
    "ctrl+x",
    "ctrl+z",
    "ctrl+y",
    "ctrl+s",
    "ctrl+f",
    "ctrl+l",
    "ctrl+t",
    "ctrl+w",
    "ctrl+tab",
    "ctrl+shift+tab",
    "alt+left",
    "alt+right",
    "shift+enter",
    "ctrl+enter",
}

SUPPORTED_ACTIONS = {
    "click",
    "double_click",
    "right_click",
    "move",
    "scroll",
    "type_text",
    "delete_text",
    "undo",
    "press_key",
    "hotkey",
}

_insertion_lock = threading.RLock()
_last_insertion_state: Optional[dict[str, Any]] = None
_insertion_seq = 0
_total_edit_count = 0
_editor_undo_adapters: dict[str, Any] = {}
_editor_document_resolvers: dict[str, Any] = {}


def register_editor_undo_adapter(identifier: str, adapter_fn: Any) -> None:
    """Register a demonstrated editor-specific undo stack verifier adapter."""
    with _insertion_lock:
        _editor_undo_adapters[str(identifier)] = adapter_fn


def unregister_editor_undo_adapter(identifier: str) -> None:
    """Unregister an editor-specific undo stack verifier adapter."""
    with _insertion_lock:
        _editor_undo_adapters.pop(str(identifier), None)


def register_editor_document_resolver(identifier: str, resolver_fn: Any) -> None:
    """Register an editor-specific document/tab identifier resolver."""
    with _insertion_lock:
        _editor_document_resolvers[str(identifier)] = resolver_fn


def unregister_editor_document_resolver(identifier: str) -> None:
    """Unregister an editor-specific document/tab identifier resolver."""
    with _insertion_lock:
        _editor_document_resolvers.pop(str(identifier), None)


def record_subsequent_editor_operation(doc_id: Optional[str] = None) -> None:
    """Record that an external or intervening operation has entered the editor undo stack."""
    with _insertion_lock:
        if _last_insertion_state is not None:
            _last_insertion_state["subsequent_undo_operations_count"] = (
                _last_insertion_state.get("subsequent_undo_operations_count", 0) + 1
            )


def _get_next_insertion_seq() -> int:
    global _insertion_seq
    with _insertion_lock:
        _insertion_seq += 1
        return _insertion_seq


def _record_editor_edit_event() -> None:
    """Record an intervening edit or keyboard event on the desktop."""
    global _total_edit_count
    with _insertion_lock:
        _total_edit_count += 1


def _get_total_edit_count() -> int:
    global _total_edit_count
    with _insertion_lock:
        return _total_edit_count


def _record_last_insertion(state: dict[str, Any]) -> None:
    """Record metadata of the most recent successful AIForge text insertion."""
    global _last_insertion_state
    with _insertion_lock:
        _last_insertion_state = dict(state)


def _get_last_insertion() -> Optional[dict[str, Any]]:
    """Retrieve metadata of the most recent AIForge text insertion."""
    global _last_insertion_state
    with _insertion_lock:
        if _last_insertion_state is None:
            return None
        return dict(_last_insertion_state)


def _clear_last_insertion() -> None:
    """Clear or invalidate the last insertion state and reset edit counter."""
    global _last_insertion_state, _total_edit_count
    with _insertion_lock:
        _last_insertion_state = None
        _total_edit_count = 0
        _editor_undo_adapters.clear()
        _editor_document_resolvers.clear()


def _mark_last_insertion_undone() -> None:
    """Mark the last insertion as having been undone."""
    global _last_insertion_state
    with _insertion_lock:
        if _last_insertion_state is not None:
            _last_insertion_state["undone"] = True


def _get_editor_fingerprint(
    focus_hwnd: int,
    top_hwnd: int,
    document_id: Optional[str] = None,
    document_identity_resolver: Any = None,
    editor_fingerprint_resolver: Any = None,
) -> dict[str, Any]:
    """Capture a snapshot of the current editor/document state as a revision fingerprint."""
    if editor_fingerprint_resolver is not None:
        try:
            custom_fp = editor_fingerprint_resolver(focus_hwnd, top_hwnd)
            if isinstance(custom_fp, dict):
                return dict(custom_fp)
            return {"custom": custom_fp}
        except Exception:
            return {}

    fp: dict[str, Any] = {
        "focus_hwnd": focus_hwnd,
        "top_hwnd": top_hwnd,
        "text_length": None,
        "caret_pos": None,
        "title": None,
        "doc_id": document_id,
    }

    if document_identity_resolver is not None:
        try:
            fp["doc_id"] = document_identity_resolver(focus_hwnd, top_hwnd)
        except Exception:
            fp["doc_id"] = document_id

    if os.name == "nt":
        try:
            user32 = ctypes.windll.user32
            if focus_hwnd:
                WM_GETTEXTLENGTH = 0x000E
                user32.SendMessageW.restype = wintypes.LPARAM
                user32.SendMessageW.argtypes = [wintypes.HWND, wintypes.UINT, wintypes.WPARAM, wintypes.LPARAM]
                length = user32.SendMessageW(focus_hwnd, WM_GETTEXTLENGTH, 0, 0)
                fp["text_length"] = length

                EM_GETSEL = 0x00B0
                start = wintypes.DWORD()
                end = wintypes.DWORD()
                user32.SendMessageW(focus_hwnd, EM_GETSEL, ctypes.byref(start), ctypes.byref(end))
                fp["caret_pos"] = (start.value, end.value)
        except Exception:
            pass

    if top_hwnd:
        try:
            fp["title"] = _get_window_text(top_hwnd)
        except Exception:
            pass

    return fp


def _get_last_input_tick() -> Optional[int]:
    """Retrieve Windows system last input tick count."""
    if os.name != "nt":
        return None
    try:
        class LASTINPUTINFO(ctypes.Structure):
            _fields_ = [("cbSize", wintypes.UINT), ("dwTime", wintypes.DWORD)]
        info = LASTINPUTINFO()
        info.cbSize = ctypes.sizeof(LASTINPUTINFO)
        if ctypes.windll.user32.GetLastInputInfo(ctypes.byref(info)):
            return int(info.dwTime)
        return None
    except Exception:
        return None


def production_document_identity_resolver(focus_hwnd: int, top_hwnd: int) -> Optional[str]:
    """Production document/tab identity resolver for Windows desktop applications.

    Verifies process, top-level HWND, focused control HWND, and document/tab identity.
    PID and window title alone are strictly insufficient.
    """
    if not top_hwnd or top_hwnd <= 0 or not focus_hwnd or focus_hwnd <= 0:
        return None
    try:
        top_pid = _window_pid(top_hwnd)
        focus_pid = _window_pid(focus_hwnd)
        if not top_pid or not focus_pid or top_pid <= 0 or focus_pid <= 0:
            return None
        if top_pid != focus_pid:
            return None

        # Hierarchy / membership check
        ancestor = _get_ancestor_root(focus_hwnd)
        if ancestor != top_hwnd and not _is_uwp_window_pair(top_hwnd, focus_hwnd):
            return None

        # Document / Tab title
        title = _get_window_text(top_hwnd).strip()
        if not title:
            return None

        # Control metadata
        ctrl_class = ""
        ctrl_id = 0
        if os.name == "nt":
            try:
                buf = ctypes.create_unicode_buffer(256)
                if ctypes.windll.user32.GetClassNameW(focus_hwnd, buf, 256) > 0:
                    ctrl_class = buf.value.strip()
                ctrl_id = int(ctypes.windll.user32.GetDlgCtrlID(focus_hwnd))
            except Exception:
                pass

        # Editor-specific document/tab identifier if registered
        editor_doc_spec = None
        top_key = str(top_hwnd)
        focus_key = str(focus_hwnd)
        with _insertion_lock:
            if top_key in _editor_document_resolvers:
                try:
                    editor_doc_spec = _editor_document_resolvers[top_key](focus_hwnd, top_hwnd)
                except Exception:
                    pass
            elif focus_key in _editor_document_resolvers:
                try:
                    editor_doc_spec = _editor_document_resolvers[focus_key](focus_hwnd, top_hwnd)
                except Exception:
                    pass

        # CRITICAL: Do NOT treat control class + control ID + window title as an exact document ID.
        # Window title and control classes are mutable and cannot distinguish multiple editor tabs.
        # If an authentic editor-specific document/tab identity resolver is unavailable, fail closed.
        if not editor_doc_spec:
            return None

        return f"doc_p{top_pid}_t{top_hwnd}_f{focus_hwnd}_{editor_doc_spec}"
    except Exception:
        return None


def production_editor_fingerprint_resolver(focus_hwnd: int, top_hwnd: int) -> Optional[dict[str, Any]]:
    """Production editor state fingerprint resolver.

    Captures text length, caret position, control modify flag, and an in-memory
    content verification marker so same-length content modifications cannot silently pass.
    Never logs document contents or hashes.
    """
    if os.name != "nt" or not focus_hwnd or focus_hwnd <= 0 or not top_hwnd or top_hwnd <= 0:
        return None
    try:
        user32 = ctypes.windll.user32
        if not user32.IsWindow(focus_hwnd) or not user32.IsWindow(top_hwnd):
            return None

        WM_GETTEXTLENGTH = 0x000E
        user32.SendMessageW.restype = wintypes.LPARAM
        user32.SendMessageW.argtypes = [wintypes.HWND, wintypes.UINT, ctypes.c_void_p, ctypes.c_void_p]
        length = user32.SendMessageW(focus_hwnd, WM_GETTEXTLENGTH, 0, 0)
        if length is None or length < 0:
            return None

        EM_GETSEL = 0x00B0
        start = wintypes.DWORD()
        end = wintypes.DWORD()
        user32.SendMessageW(focus_hwnd, EM_GETSEL, ctypes.byref(start), ctypes.byref(end))
        if start.value is None or end.value is None:
            return None

        # Content verification marker (in-memory only, never logged)
        WM_GETTEXT = 0x000D
        buf_len = int(length) + 1
        buf = ctypes.create_unicode_buffer(buf_len)
        copied = user32.SendMessageW(focus_hwnd, WM_GETTEXT, buf_len, ctypes.byref(buf))
        if copied is None:
            return None

        # Verify WM_GETTEXT returned the complete expected text length
        # Reject incomplete, truncated, or unsupported WM_GETTEXT results
        if int(copied) != int(length):
            return None

        # If non-empty length was reported but buffer value is empty/unreadable, reject
        if length > 0 and not buf.value:
            return None

        content_marker = hashlib.sha256(buf.value.encode("utf-8")).digest()
        if not content_marker:
            return None

        EM_GETMODIFY = 0x00B8
        modify_flag = bool(user32.SendMessageW(focus_hwnd, EM_GETMODIFY, 0, 0))

        return {
            "focus_hwnd": focus_hwnd,
            "top_hwnd": top_hwnd,
            "text_length": int(length),
            "caret_pos": (int(start.value), int(end.value)),
            "content_marker": content_marker,
            "modify_flag": modify_flag,
        }
    except Exception:
        return None


def production_intervening_edit_detector() -> bool:
    """Production intervening edit detector.

    Detects any user hardware keyboard/mouse activity, internal AIForge actions,
    or editor control modification flag changes. Fails closed on unavailable metadata.
    """
    with _insertion_lock:
        if _last_insertion_state is None:
            return True  # Missing insertion state fails closed!

        # 1. Check AIForge software actions
        edit_count_at_ins = _last_insertion_state.get("edit_count_at_insertion")
        if edit_count_at_ins is None or _total_edit_count > edit_count_at_ins:
            return True

        # 2. Check Windows OS-level hardware input tick
        recorded_tick = _last_insertion_state.get("last_input_tick")
        if recorded_tick is None:
            return True  # Missing tick metadata fails closed!
        cur_tick = _get_last_input_tick()
        if cur_tick is None or cur_tick > recorded_tick:
            return True  # Any uncertain intervening hardware input or unavailable telemetry fails closed!

        # 3. Check document/control modify flag if available
        focus_hwnd = _last_insertion_state.get("focus_hwnd")
        if os.name == "nt" and focus_hwnd and focus_hwnd > 0:
            try:
                EM_GETMODIFY = 0x00B8
                user32 = ctypes.windll.user32
                if user32.IsWindow(focus_hwnd):
                    is_modified = bool(user32.SendMessageW(focus_hwnd, EM_GETMODIFY, 0, 0))
                    recorded_mod = _last_insertion_state.get("modify_flag")
                    if recorded_mod is not None and is_modified != recorded_mod:
                        return True
            except Exception:
                pass

        return False


def production_undo_operation_verifier(tx_id: str) -> bool:
    """Production undo operation verifier.

    Validates that the given transaction ID is still the authentic, latest
    un-undone insertion on the system and verified by a demonstrated editor-specific
    undo adapter. A generic editor without reliable undo-stack ownership verification
    must be rejected (EM_CANUNDO alone is NOT proof of transaction ownership).
    """
    with _insertion_lock:
        if _last_insertion_state is None:
            return False
        if _last_insertion_state.get("undone", False):
            return False
        if _last_insertion_state.get("tx_id") != tx_id:
            return False
        if _total_edit_count > _last_insertion_state.get("edit_count_at_insertion", 0):
            return False

        # Any uncertain intervening hardware or software activity rejects
        recorded_tick = _last_insertion_state.get("last_input_tick")
        if recorded_tick is None:
            return False  # Missing input metadata fails closed
        cur_tick = _get_last_input_tick()
        if cur_tick is None or cur_tick > recorded_tick:
            return False  # Any uncertain intervening input or unavailable tick fails closed

        # Verify no later editor operation has entered the undo stack
        if _last_insertion_state.get("subsequent_undo_operations_count", 0) > 0:
            return False

        # Verify operation belongs to the same document/editor instance
        doc_id = _last_insertion_state.get("document_id")
        focus_hwnd = _last_insertion_state.get("focus_hwnd")
        top_hwnd = _last_insertion_state.get("expected_hwnd")
        pid = _last_insertion_state.get("pid")
        if not doc_id or not focus_hwnd or not top_hwnd or not pid:
            return False

        # Win32 EM_CANUNDO check if on Windows NT
        if os.name == "nt" and focus_hwnd and focus_hwnd > 0:
            try:
                user32 = ctypes.windll.user32
                if user32.IsWindow(focus_hwnd):
                    EM_CANUNDO = 0x00C6
                    can_undo = user32.SendMessageW(focus_hwnd, EM_CANUNDO, 0, 0)
                    if can_undo == 0:
                        return False
            except Exception:
                pass

        # CRITICAL: EM_CANUNDO alone is NOT proof that AIForge's exact insertion
        # transaction is at the top of the undo stack. A generic editor without
        # a demonstrated editor-specific undo stack adapter MUST reject Ctrl+Z.
        adapter = None
        if "undo_adapter" in _last_insertion_state and callable(_last_insertion_state["undo_adapter"]):
            adapter = _last_insertion_state["undo_adapter"]
        elif doc_id in _editor_undo_adapters:
            adapter = _editor_undo_adapters[doc_id]
        elif str(focus_hwnd) in _editor_undo_adapters:
            adapter = _editor_undo_adapters[str(focus_hwnd)]
        elif str(top_hwnd) in _editor_undo_adapters:
            adapter = _editor_undo_adapters[str(top_hwnd)]

        if adapter is None or not callable(adapter):
            # Generic editor without reliable undo-stack ownership verification: REJECT!
            return False

        try:
            return bool(adapter(tx_id, _last_insertion_state))
        except Exception:
            return False


def _dependencies():
    """Load desktop libraries only when a desktop operation is requested."""
    try:
        import pyautogui
        import pygetwindow
    except ImportError as exc:
        raise RuntimeError(
            "Desktop control dependency missing. "
            "Install pyautogui, pygetwindow and Pillow."
        ) from exc

    pyautogui.FAILSAFE = True
    pyautogui.PAUSE = 0.05

    return pyautogui, pygetwindow


def _get_foreground_hwnd() -> int:
    """Get the live foreground window handle configured with 64-bit HWND restype."""
    if os.name != "nt":
        return 0
    try:
        user32 = ctypes.windll.user32
        user32.GetForegroundWindow.restype = wintypes.HWND
        user32.GetForegroundWindow.argtypes = []
        return int(user32.GetForegroundWindow() or 0)
    except Exception:
        return 0


def _get_window_rect(hwnd: int) -> Optional[tuple[int, int, int, int]]:
    """Get screen bounds (left, top, right, bottom) for a Win32 window."""
    if not hwnd or os.name != "nt":
        return None
    try:
        user32 = ctypes.windll.user32
        rect = wintypes.RECT()
        user32.GetWindowRect.argtypes = [wintypes.HWND, ctypes.POINTER(wintypes.RECT)]
        user32.GetWindowRect.restype = wintypes.BOOL
        if user32.GetWindowRect(hwnd, ctypes.byref(rect)):
            return int(rect.left), int(rect.top), int(rect.right), int(rect.bottom)
    except Exception:
        pass
    return None


def identify_account_chooser(active_window_title: str = "", active_url: str = "") -> str:
    """Identify whether the active account chooser is a webpage or a native Chrome dialog.

    Returns:
        "webpage": Webpage account chooser (e.g. accounts.google.com).
        "native": Native Chrome profile/account picker dialog ("Who's using Chrome?").
        "none": Neither / regular window.
    """
    title_lower = (active_window_title or "").casefold()
    url_lower = (active_url or "").casefold()

    if "accounts.google.com" in url_lower:
        return "webpage"

    webpage_title_markers = (
        "sign in - google accounts",
        "choose an account",
        "sign in with google",
        "google accounts",
        "साइन इन करें - google खाते",
        "खाता चुनें",
    )
    if any(marker in title_lower for marker in webpage_title_markers):
        return "webpage"

    native_title_markers = (
        "who's using chrome",
        "who is using chrome",
        "chrome profile",
        "select a profile",
        "chrome कौन इस्तेमाल कर रहा है",
    )
    if any(marker in title_lower for marker in native_title_markers):
        return "native"

    return "none"


def parse_ordinal_request(text: str) -> Optional[int]:
    """Parse 0-based index from semantic ordinal requests like 'second account', 'doosra account'."""
    if not text:
        return None
    lower = text.casefold().strip()
    _b_start = r"(?:^|[^\w\u0900-\u097f])"
    _b_end = r"(?:$|[^\w\u0900-\u097f])"
    if re.search(_b_start + r"(first|1st|pehla|पहला|खाता\s*1|account\s*1)" + _b_end, lower):
        return 0
    if re.search(_b_start + r"(second|2nd|doosra|dusra|दूसरा|खाता\s*2|account\s*2)" + _b_end, lower):
        return 1
    if re.search(_b_start + r"(third|3rd|teesra|tisra|तीसरा|खाता\s*3|account\s*3)" + _b_end, lower):
        return 2
    if re.search(_b_start + r"(fourth|4th|chautha|चौथा|खाता\s*4|account\s*4)" + _b_end, lower):
        return 3
    if re.search(_b_start + r"(fifth|5th|paanchva|पांचवां|खाता\s*5|account\s*5)" + _b_end, lower):
        return 4
    return None


def _active_window_info(
    pygetwindow_module: Any = None,
    *,
    pid_resolver: Any = None,
    image_resolver: Any = None,
    package_resolver: Any = None,
    core_window_hwnd_resolver: Any = None,
) -> dict[str, Any]:
    """Capture rich active window metadata including PID, process image, and UWP identities."""
    try:
        if pygetwindow_module is not None:
            gw = pygetwindow_module
        else:
            _, gw = _dependencies()

        from window_compat import get_active_window_safe, safe_window_rect

        window = get_active_window_safe(gw)

        hwnd = 0
        title = ""
        left = 0
        top = 0
        width = 0
        height = 0

        if window is not None:
            hwnd = int(getattr(window, "_hWnd", 0) or 0)
            title = str(getattr(window, "title", "") or "")
            left, top, width, height = safe_window_rect(window)
        else:
            fg = _get_foreground_hwnd()
            if fg and fg > 0:
                hwnd = fg
                title = _get_window_text(fg)

        if not hwnd or hwnd <= 0:
            return {
                "ok": False,
                "status": "no_active_window",
                "message": "Could not identify the active desktop window.",
            }

        resolve_pid = pid_resolver or _window_pid
        resolve_img = image_resolver or _pid_image_name
        resolve_pkg = package_resolver or _process_package_family_name
        find_core = core_window_hwnd_resolver or _find_core_window_hwnd

        win_pid = resolve_pid(hwnd) if hwnd else None
        img_name = resolve_img(win_pid) if win_pid else None
        pkg_family = resolve_pkg(win_pid) if win_pid else None

        is_uwp = False
        frame_hwnd = None
        frame_pid = None
        frame_image = None
        core_hwnd = None
        core_pid = None

        if img_name and os.path.basename(img_name).casefold() == "applicationframehost.exe":
            is_uwp = True
            frame_hwnd = hwnd
            frame_pid = win_pid
            frame_image = img_name
            c_hwnd = find_core(hwnd)
            if c_hwnd:
                core_hwnd = c_hwnd
                core_pid = resolve_pid(c_hwnd)
                if core_pid:
                    c_pkg = resolve_pkg(core_pid)
                    if c_pkg:
                        pkg_family = c_pkg
        elif pkg_family or (img_name and "windowsapps" in img_name.casefold()):
            root_f = _get_ancestor_root(hwnd)
            root_pid = resolve_pid(root_f) if (root_f and root_f != hwnd) else None
            root_img = resolve_img(root_pid) if root_pid else None
            if root_f and root_f != hwnd and root_img and os.path.basename(root_img).casefold() == "applicationframehost.exe":
                is_uwp = True
                frame_hwnd = root_f
                frame_pid = root_pid
                frame_image = root_img
                core_hwnd = hwnd
                core_pid = win_pid
            else:
                # Direct packaged app (WinUI 3 / MSIX, e.g. Windows 11 Notepad, Terminal)
                # It is a direct executable without ApplicationFrameHost, so no separate frame/core pair exists.
                is_uwp = False
                frame_hwnd = None
                frame_pid = None
                frame_image = None
                core_hwnd = None
                core_pid = None

        # If child control has empty title, resolve title from top-level root
        if not title and hwnd:
            root_h = _get_ancestor_root(hwnd)
            if root_h and root_h != hwnd:
                title = _get_window_text(root_h)

        return {
            "ok": True,
            "title": title,
            "hwnd": hwnd,
            "left": left,
            "top": top,
            "width": width,
            "height": height,
            "pid": win_pid,
            "image_name": img_name,
            "package_family": pkg_family,
            "is_uwp": is_uwp,
            "observed_frame_hwnd": frame_hwnd,
            "observed_frame_pid": frame_pid,
            "observed_frame_image": frame_image,
            "core_hwnd": core_hwnd,
            "core_pid": core_pid,
        }
    except Exception as exc:
        return {
            "ok": False,
            "status": "no_active_window",
            "message": f"Could not identify the active desktop window: {type(exc).__name__}: {exc}",
        }


def is_typing_authorized(
    text: str,
    target_app: str,
    active_window_title: str,
    transcript: str = "",
    task_context: Any = None,
    observed_pid: Optional[int] = None,
    observed_image: Optional[str] = None,
    observed_package_family: Optional[str] = None,
    current_hwnd: Optional[int] = None,
    expected_hwnd: Optional[int] = None,
    current_pid: Optional[int] = None,
    current_image: Optional[str] = None,
    current_package_family: Optional[str] = None,
    is_uwp: bool = False,
    observed_frame_hwnd: Optional[int] = None,
    observed_frame_pid: Optional[int] = None,
    observed_frame_image: Optional[str] = None,
    observed_core_pid: Optional[int] = None,
    server_auth_validator: Any = None,
    uwp_pair_verifier: Any = None,
    same_executable_verifier: Any = None,
    shortcut_target_resolver: Any = None,
    core_window_hwnd_resolver: Any = None,
    core_window_pid_resolver: Any = None,
    pid_resolver: Any = None,
    window_validator: Any = None,
    style_resolver: Any = None,
    parent_resolver: Any = None,
    ancestor_resolver: Any = None,
    focus_hwnd_resolver: Any = None,
    gui_thread_info_resolver: Any = None,
) -> tuple[bool, str]:
    """Fail-closed typing authorization bound to task, target application, and process identity.

    Security Guarantees:
    1. Text must be non-empty and <= 5000 characters.
    2. Missing or unresolved target_app MUST reject typing.
    3. Server/task-scoped authorization required; worker lease expiration verified at execution time.
    4. Exact executable identity required for Classic; exact package family for UWP.
    5. Shortcut targets must strictly resolve; failure rejects.
    6. Title-based matching alone is NEVER permitted.
    """
    if not text or not isinstance(text, str) or not text.strip():
        return False, "missing_text"

    if len(text) > 5000:
        return False, "text_too_long"

    if not target_app or not isinstance(target_app, str) or not target_app.strip():
        return False, "unresolved_target_application"

    # Worker lease & task-bound identity check at execution time
    if task_context is not None:
        if isinstance(task_context, dict):
            if task_context.get("lease_expired", False):
                return False, "expired_worker_lease"
            if "authorized_goal" in task_context and not task_context.get("authorized_goal"):
                return False, "unauthorized_worker_goal"
            bound_app = str(task_context.get("target_app", "") or "").strip()
            if bound_app and bound_app.casefold() != target_app.strip().casefold():
                return False, "task_target_app_mismatch"
            bound_hwnd = task_context.get("target_hwnd")
            if bound_hwnd is not None and expected_hwnd is not None and int(bound_hwnd) != int(expected_hwnd):
                return False, "task_hwnd_binding_mismatch"
            bound_pid = task_context.get("target_pid")
            if bound_pid is not None and current_pid is not None and int(bound_pid) != int(current_pid):
                return False, "task_pid_binding_mismatch"
        elif hasattr(task_context, "is_valid") and not task_context.is_valid():
            return False, "expired_worker_lease"

    # Server authorization check
    if server_auth_validator is not None:
        valid_auth, auth_err = server_auth_validator(task_context, target_app, text)
        if not valid_auth:
            return False, f"server_auth_rejected: {auth_err}"

    # Explicit typing intent check
    intents = [
        "type", "write", "enter", "compose", "input", "put", "draft",
        "likh", "likho", "likhna", "likhiye", "bharo", "daalo",
        "लिख", "लिखो", "लिखना", "लिखिए", "टाइप",
    ]
    transcript_lower = transcript.lower() if transcript else ""
    has_transcript_intent = any(w in transcript_lower for w in intents)
    has_context_intent = False
    if isinstance(task_context, dict):
        has_context_intent = bool(
            task_context.get("document_writing_authorized", False)
            or (
                task_context.get("engineering_delegation_authorized", False)
                and bool(task_context.get("authorized_goal"))
                and target_app.strip().casefold() == "antigravity"
            )
        )
    elif hasattr(task_context, "goal") and task_context.goal:
        has_context_intent = any(w in str(task_context.goal).lower() for w in intents)

    if not has_transcript_intent and not has_context_intent:
        return False, "unauthorized_typing_intent"

    # Classic UWP vs Direct Packaged Window detection
    is_afh_pair = bool(
        is_uwp and observed_frame_hwnd and (
            (observed_frame_image and os.path.basename(observed_frame_image).casefold() == "applicationframehost.exe")
            or observed_core_pid is not None
        )
    )

    # HWND identity check
    if expected_hwnd is not None:
        if current_hwnd is None or current_hwnd <= 0:
            return False, "invalid_current_hwnd"

        if is_afh_pair:
            kwargs: dict[str, Any] = {"expected_core_pid": observed_core_pid}
            if core_window_hwnd_resolver is not None:
                kwargs["core_window_hwnd_resolver"] = core_window_hwnd_resolver
            if core_window_pid_resolver is not None:
                kwargs["core_window_pid_resolver"] = core_window_pid_resolver
            if pid_resolver is not None:
                kwargs["pid_resolver"] = pid_resolver
            if window_validator is not None:
                kwargs["window_validator"] = window_validator
            if style_resolver is not None:
                kwargs["style_resolver"] = style_resolver
            if parent_resolver is not None:
                kwargs["parent_resolver"] = parent_resolver
            if ancestor_resolver is not None:
                kwargs["ancestor_resolver"] = ancestor_resolver

            # ALWAYS execute actual production _is_uwp_window_pair
            if not _is_uwp_window_pair(
                observed_frame_hwnd,
                current_hwnd,
                **kwargs,
            ):
                return False, "hwnd_mismatch_uwp"

            # Custom verifier may only veto AFTER production verification succeeds (never authorize independently)
            if uwp_pair_verifier is not None:
                try:
                    if not bool(uwp_pair_verifier(observed_frame_hwnd, current_hwnd, **kwargs)):
                        return False, "uwp_verifier_veto"
                except Exception:
                    return False, "uwp_verifier_veto"
        else:
            if current_hwnd != expected_hwnd:
                resolve_ancestor = ancestor_resolver or _get_ancestor_root
                is_child_match = False
                if resolve_ancestor(current_hwnd) == expected_hwnd:
                    resolve_style = style_resolver or _get_window_style
                    c_style = resolve_style(current_hwnd)
                    if not (c_style is not None and (c_style & 0x80000000)):
                        is_child_match = True
                elif resolve_ancestor(expected_hwnd) == current_hwnd:
                    resolve_style = style_resolver or _get_window_style
                    c_style = resolve_style(expected_hwnd)
                    if not (c_style is not None and (c_style & 0x80000000)):
                        is_child_match = True

                if not is_child_match:
                    return False, "hwnd_mismatch_win32"

                if not is_child_match:
                    return False, "hwnd_mismatch_win32"

    # Focus verification (State C)
    if focus_hwnd_resolver is not None or gui_thread_info_resolver is not None:
        target_check = expected_hwnd or current_hwnd
        if target_check:
            focus_ok, _ = is_keyboard_focus_in_app(
                target_check,
                is_uwp=is_uwp,
                core_hwnd=observed_core_pid if is_uwp else None,
                focus_hwnd_resolver=focus_hwnd_resolver,
                gui_thread_info_resolver=gui_thread_info_resolver,
                ancestor_resolver=ancestor_resolver,
                style_resolver=style_resolver,
                uwp_pair_verifier=uwp_pair_verifier,
                core_window_hwnd_resolver=core_window_hwnd_resolver,
                pid_resolver=pid_resolver,
                window_validator=window_validator,
            )
            if not focus_ok:
                return False, "focus_not_in_target_application"

    # Process identity validation
    if is_uwp and is_afh_pair:
        if not observed_package_family or not current_package_family:
            return False, "missing_uwp_package_family"
        if observed_package_family.casefold() != current_package_family.casefold():
            return False, "uwp_package_family_mismatch"
    else:
        if observed_pid and current_pid and observed_pid != current_pid:
            return False, "pid_mismatch"
        if observed_image and current_image:
            # Check shortcut resolution if target ends in .lnk
            resolver_lnk = shortcut_target_resolver or _resolve_shortcut_target
            if observed_image.casefold().endswith(".lnk"):
                try:
                    resolved_lnk = resolver_lnk(observed_image)
                except Exception:
                    resolved_lnk = None
                if not resolved_lnk:
                    return False, "unresolved_shortcut_target"
                observed_image = resolved_lnk

            if current_image.casefold().endswith(".lnk"):
                try:
                    resolved_lnk = resolver_lnk(current_image)
                except Exception:
                    resolved_lnk = None
                if not resolved_lnk:
                    return False, "unresolved_shortcut_target"
                current_image = resolved_lnk

            checker = same_executable_verifier or _same_executable_path
            if not checker(current_image, observed_image):
                return False, "executable_image_mismatch"

        # If package family is present (e.g. direct packaged WinUI 3 app), verify it matches
        if observed_package_family or current_package_family:
            if not observed_package_family or not current_package_family:
                return False, "missing_uwp_package_family"
            if observed_package_family.casefold() != current_package_family.casefold():
                return False, "uwp_package_family_mismatch"

    return True, "authorized"


def _get_window_dpi_scale(hwnd: int | None = None) -> float:
    """Return display scaling factor (e.g. 1.0, 1.25, 1.5) for hwnd or primary desktop."""
    if os.name != "nt":
        return 1.0
    try:
        u32 = ctypes.windll.user32
        if hwnd and hasattr(u32, "GetDpiForWindow"):
            dpi = int(u32.GetDpiForWindow(int(hwnd)) or 96)
            return round(dpi / 96.0, 3) if dpi > 0 else 1.0
        if hasattr(u32, "GetDpiForSystem"):
            dpi = int(u32.GetDpiForSystem() or 96)
            return round(dpi / 96.0, 3) if dpi > 0 else 1.0
    except Exception:
        pass
    return 1.0


def _is_window_responding(hwnd: int | None) -> bool:
    """Detect whether a Win32 window is responsive (not ghost/hung)."""
    if not hwnd or int(hwnd) <= 0 or os.name != "nt":
        return True
    try:
        u32 = ctypes.windll.user32
        if hasattr(u32, "IsHungAppWindow"):
            return not bool(u32.IsHungAppWindow(int(hwnd)))
    except Exception:
        pass
    return True


def capture_desktop_frame(
    max_width: int = 1600,
    max_height: int = 1000,
    jpeg_quality: int = 65,
    task_context: Any = None,
) -> tuple[dict[str, Any], bytes]:
    """Capture the desktop as JPEG and return its coordinate metadata."""
    if max_width < 320 or max_height < 240:
        raise ValueError("Screenshot dimensions are too small.")

    if not 35 <= jpeg_quality <= 90:
        raise ValueError("JPEG quality must be between 35 and 90.")

    pyautogui, pygetwindow = _dependencies()

    active = _active_window_info(pygetwindow)

    if not active.get("ok"):
        raise RuntimeError(active.get("message", "No active window."))

    screenshot = pyautogui.screenshot()

    captured_width, captured_height = screenshot.size
    screen_width, screen_height = pyautogui.size()

    if captured_width <= 0 or captured_height <= 0:
        raise RuntimeError("Desktop screenshot has invalid dimensions.")

    screenshot.thumbnail((max_width, max_height))

    frame_width, frame_height = screenshot.size

    buffer = io.BytesIO()
    screenshot.convert("RGB").save(
        buffer,
        format="JPEG",
        quality=jpeg_quality,
        optimize=False,
    )

    metadata = {
        "ok": True,
        "active_window": active,
        "active_hwnd": active.get("hwnd"),
        "active_pid": active.get("pid"),
        "active_image": active.get("image"),
        "active_window_title": active.get("title", ""),
        "screen_width": int(screen_width),
        "screen_height": int(screen_height),
        "captured_width": int(captured_width),
        "captured_height": int(captured_height),
        "frame_width": int(frame_width),
        "frame_height": int(frame_height),
        "dpi_scale": _get_window_dpi_scale(active.get("hwnd")),
        "captured_at": time.monotonic(),
        "mime_type": "image/jpeg",
    }

    return metadata, buffer.getvalue()


def _verify_observation(
    pygetwindow,
    expected_hwnd: int | None,
    observed_screen_width: int | None,
    observed_screen_height: int | None,
    pyautogui_module: Any = None,
) -> tuple[dict[str, Any], int, int]:
    """Reject actions when the observed window or screen has changed."""
    if not expected_hwnd:
        return {
            "ok": False,
            "status": "missing_observation",
            "message": "Capture the desktop before performing an action.",
        }, 0, 0

    active = _active_window_info(pygetwindow)

    if not active.get("ok"):
        return active, 0, 0

    if active["hwnd"] != int(expected_hwnd):
        is_child_or_pair = False
        resolve_ancestor = _get_ancestor_root
        if resolve_ancestor(active["hwnd"]) == int(expected_hwnd):
            is_child_or_pair = True
        elif active.get("is_uwp"):
            if active.get("observed_frame_hwnd") == int(expected_hwnd) or active.get("core_hwnd") == int(expected_hwnd):
                is_child_or_pair = True
            elif _is_uwp_window_pair(int(expected_hwnd), active["hwnd"]):
                is_child_or_pair = True

        if not is_child_or_pair:
            return {
                "ok": False,
                "status": "foreground_changed",
                "message": (
                    "The active window changed after the screenshot. "
                    "Capture the desktop again before continuing."
                ),
            }, 0, 0

    if pyautogui_module is not None:
        pyautogui = pyautogui_module
    else:
        pyautogui, _ = _dependencies()
    current_width, current_height = pyautogui.size()

    if (
        observed_screen_width != current_width
        or observed_screen_height != current_height
    ):
        return {
            "ok": False,
            "status": "screen_changed",
            "message": (
                "Screen dimensions changed after observation. "
                "Capture the desktop again."
            ),
        }, 0, 0

    return active, int(current_width), int(current_height)


def execute_desktop_action(
    action: str,
    *,
    expected_hwnd: int | None = None,
    observed_screen_width: int | None = None,
    observed_screen_height: int | None = None,
    frame_width: int | None = None,
    frame_height: int | None = None,
    x: int | None = None,
    y: int | None = None,
    text: str = "",
    key: str = "",
    scroll_amount: int = 3,
    transcript: str = "",
    task_context: Any = None,
    target_app: str = "",
    active_window_title: str = "",
    observed_pid: int | None = None,
    observed_image: str | None = None,
    observed_package_family: str | None = None,
    is_uwp: bool = False,
    observed_frame_hwnd: int | None = None,
    observed_frame_pid: int | None = None,
    observed_frame_image: str | None = None,
    observed_core_hwnd: int | None = None,
    observed_core_pid: int | None = None,
    pygetwindow_module: Any = None,
    pyautogui_module: Any = None,
    clipboard_copier: Any = None,
    hotkey_sender: Any = None,
    server_auth_validator: Any = None,
    uwp_pair_verifier: Any = None,
    same_executable_verifier: Any = None,
    shortcut_target_resolver: Any = None,
    foreground_hwnd_resolver: Any = None,
    pid_resolver: Any = None,
    image_resolver: Any = None,
    package_resolver: Any = None,
    core_window_hwnd_resolver: Any = None,
    core_window_pid_resolver: Any = None,
    window_validator: Any = None,
    style_resolver: Any = None,
    parent_resolver: Any = None,
    ancestor_resolver: Any = None,
    focus_hwnd_resolver: Any = None,
    gui_thread_info_resolver: Any = None,
    activation_fn: Any = None,
    document_identity_resolver: Any = None,
    editor_fingerprint_resolver: Any = None,
    intervening_edit_detector: Any = None,
    undo_operation_verifier: Any = None,
    undo_adapter: Any = None,
    editor_update_verifier: Any = None,
    last_insertion_state: Optional[dict[str, Any]] = None,
    event_recorder: Optional[list] = None,
    window_bounds_resolver: Any = None,
    post_click_checker: Any = None,
    verify_selection: bool = False,
    composer_focus_verifier: Any = None,
    insertion_verifier: Any = None,
    observed_dpi_scale: float | None = None,
    observed_at: float | None = None,
    max_observation_age_seconds: float | None = None,
    window_responding_checker: Any = None,
    dpi_scale_resolver: Any = None,
) -> dict[str, Any]:
    """Execute one bounded desktop input action against an observed window (serialized by GLOBAL_DESKTOP_INPUT_LOCK)."""
    if expected_hwnd and window_responding_checker is not None:
        if not window_responding_checker(expected_hwnd):
            return {
                "ok": False,
                "status": "application_not_responding",
                "message": "Target desktop application is not responding.",
            }
    elif expected_hwnd and foreground_hwnd_resolver is None and os.name == "nt":
        if not _is_window_responding(expected_hwnd):
            return {
                "ok": False,
                "status": "application_not_responding",
                "message": "Target desktop application is not responding.",
            }

    if observed_at is not None and max_observation_age_seconds is not None:
        if (time.monotonic() - float(observed_at)) > max(0.2, float(max_observation_age_seconds)):
            return {
                "ok": False,
                "status": "stale_screenshot",
                "message": "Desktop screenshot observation expired before action; capture a fresh observation.",
            }

    if observed_dpi_scale is not None:
        cur_scale = float(dpi_scale_resolver(expected_hwnd)) if dpi_scale_resolver else _get_window_dpi_scale(expected_hwnd)
        if abs(cur_scale - float(observed_dpi_scale)) > 0.05:
            return {
                "ok": False,
                "status": "display_scaling_changed",
                "expected_dpi_scale": observed_dpi_scale,
                "actual_dpi_scale": cur_scale,
                "message": "Display scaling changed after observation; capture a fresh frame before interacting.",
            }

    lock_owner = str(
        (task_context.get("task_id") if isinstance(task_context, dict) else getattr(task_context, "task_id", None))
        or target_app
        or action
    )
    with GLOBAL_DESKTOP_INPUT_LOCK.acquire(owner=lock_owner):
        return _execute_desktop_action_impl(
            action,
            expected_hwnd=expected_hwnd,
            observed_screen_width=observed_screen_width,
            observed_screen_height=observed_screen_height,
            frame_width=frame_width,
            frame_height=frame_height,
            x=x,
            y=y,
            text=text,
            key=key,
            scroll_amount=scroll_amount,
            transcript=transcript,
            task_context=task_context,
            target_app=target_app,
            active_window_title=active_window_title,
            observed_pid=observed_pid,
            observed_image=observed_image,
            observed_package_family=observed_package_family,
            is_uwp=is_uwp,
            observed_frame_hwnd=observed_frame_hwnd,
            observed_frame_pid=observed_frame_pid,
            observed_frame_image=observed_frame_image,
            observed_core_hwnd=observed_core_hwnd,
            observed_core_pid=observed_core_pid,
            pygetwindow_module=pygetwindow_module,
            pyautogui_module=pyautogui_module,
            clipboard_copier=clipboard_copier,
            hotkey_sender=hotkey_sender,
            server_auth_validator=server_auth_validator,
            uwp_pair_verifier=uwp_pair_verifier,
            same_executable_verifier=same_executable_verifier,
            shortcut_target_resolver=shortcut_target_resolver,
            foreground_hwnd_resolver=foreground_hwnd_resolver,
            pid_resolver=pid_resolver,
            image_resolver=image_resolver,
            package_resolver=package_resolver,
            core_window_hwnd_resolver=core_window_hwnd_resolver,
            core_window_pid_resolver=core_window_pid_resolver,
            window_validator=window_validator,
            style_resolver=style_resolver,
            parent_resolver=parent_resolver,
            ancestor_resolver=ancestor_resolver,
            focus_hwnd_resolver=focus_hwnd_resolver,
            gui_thread_info_resolver=gui_thread_info_resolver,
            activation_fn=activation_fn,
            document_identity_resolver=document_identity_resolver,
            editor_fingerprint_resolver=editor_fingerprint_resolver,
            intervening_edit_detector=intervening_edit_detector,
            undo_operation_verifier=undo_operation_verifier,
            undo_adapter=undo_adapter,
            editor_update_verifier=editor_update_verifier,
            last_insertion_state=last_insertion_state,
            event_recorder=event_recorder,
            window_bounds_resolver=window_bounds_resolver,
            post_click_checker=post_click_checker,
            verify_selection=verify_selection,
            composer_focus_verifier=composer_focus_verifier,
            insertion_verifier=insertion_verifier,
        )


def _execute_desktop_action_impl(
    action: str,
    *,
    expected_hwnd: int | None = None,
    observed_screen_width: int | None = None,
    observed_screen_height: int | None = None,
    frame_width: int | None = None,
    frame_height: int | None = None,
    x: int | None = None,
    y: int | None = None,
    text: str = "",
    key: str = "",
    scroll_amount: int = 3,
    transcript: str = "",
    task_context: Any = None,
    target_app: str = "",
    active_window_title: str = "",
    observed_pid: int | None = None,
    observed_image: str | None = None,
    observed_package_family: str | None = None,
    is_uwp: bool = False,
    observed_frame_hwnd: int | None = None,
    observed_frame_pid: int | None = None,
    observed_frame_image: str | None = None,
    observed_core_hwnd: int | None = None,
    observed_core_pid: int | None = None,
    pygetwindow_module: Any = None,
    pyautogui_module: Any = None,
    clipboard_copier: Any = None,
    hotkey_sender: Any = None,
    server_auth_validator: Any = None,
    uwp_pair_verifier: Any = None,
    same_executable_verifier: Any = None,
    shortcut_target_resolver: Any = None,
    foreground_hwnd_resolver: Any = None,
    pid_resolver: Any = None,
    image_resolver: Any = None,
    package_resolver: Any = None,
    core_window_hwnd_resolver: Any = None,
    core_window_pid_resolver: Any = None,
    window_validator: Any = None,
    style_resolver: Any = None,
    parent_resolver: Any = None,
    ancestor_resolver: Any = None,
    focus_hwnd_resolver: Any = None,
    gui_thread_info_resolver: Any = None,
    activation_fn: Any = None,
    document_identity_resolver: Any = None,
    editor_fingerprint_resolver: Any = None,
    intervening_edit_detector: Any = None,
    undo_operation_verifier: Any = None,
    undo_adapter: Any = None,
    editor_update_verifier: Any = None,
    last_insertion_state: Optional[dict[str, Any]] = None,
    event_recorder: Optional[list] = None,
    window_bounds_resolver: Any = None,
    post_click_checker: Any = None,
    verify_selection: bool = False,
    composer_focus_verifier: Any = None,
    insertion_verifier: Any = None,
) -> dict[str, Any]:
    """Execute one bounded desktop input action against an observed window.

    For typing: enforces strict process/package identity and fails closed.
    Ensures clipboard copy happens before Ctrl+V.
    Rejected paths never touch clipboard or keyboard.
    """
    if action not in SUPPORTED_ACTIONS:
        return {
            "ok": False,
            "status": "unsupported_action",
            "message": "That desktop action is not supported.",
        }

    recorder = event_recorder if event_recorder is not None else []

    try:
        # -------------------------------------------------------------
        # Action: type_text (Strict Security Boundary)
        # -------------------------------------------------------------
        if action == "type_text":
            t_start = time.perf_counter()
            recorder.append("AUTH_CHECK_START")

            # 1. Window query resolvers
            resolve_fg = foreground_hwnd_resolver or _get_foreground_hwnd
            resolve_pid = pid_resolver or _window_pid
            resolve_img = image_resolver or _pid_image_name
            resolve_pkg = package_resolver or _process_package_family_name
            find_core = core_window_hwnd_resolver or _find_core_window_hwnd
            resolve_ancestor = ancestor_resolver or _get_ancestor_root
            resolve_style = style_resolver or _get_window_style

            current_hwnd = resolve_fg()

            # 2. Target application resolution
            t_res0 = time.perf_counter()
            resolved_target = target_app
            if not resolved_target and transcript:
                extracted = extract_target_application(transcript)
                if extracted:
                    resolved_target = extracted
            if not resolved_target and task_context and isinstance(task_context, dict):
                goal = str(task_context.get("authorized_goal", "") or task_context.get("goal", ""))
                if goal:
                    extracted = extract_target_application(goal)
                    if extracted:
                        resolved_target = extracted
            if not resolved_target and active_window_title:
                extracted = extract_target_application(active_window_title)
                if extracted:
                    resolved_target = extracted
            if not resolved_target and current_hwnd:
                cur_text = _get_window_text(current_hwnd)
                if cur_text:
                    extracted = extract_target_application(cur_text)
                    if extracted:
                        resolved_target = extracted
            t_resolve_ms = (time.perf_counter() - t_res0) * 1000

            # 3. Automatic foreground activation & focus (PART C)
            t_act0 = time.perf_counter()
            target_hwnd_candidate = expected_hwnd if (expected_hwnd and expected_hwnd > 0) else current_hwnd

            fg_matches = False
            if current_hwnd and target_hwnd_candidate:
                if current_hwnd == target_hwnd_candidate:
                    fg_matches = True
                elif resolve_ancestor(current_hwnd) == target_hwnd_candidate:
                    fg_matches = True
                elif is_uwp and observed_frame_hwnd:
                    if _is_uwp_window_pair(
                        observed_frame_hwnd, current_hwnd,
                        core_window_hwnd_resolver=find_core,
                        pid_resolver=resolve_pid,
                        window_validator=window_validator,
                    ):
                        fg_matches = True

            if not fg_matches and resolved_target:
                found = find_application_window(
                    resolved_target,
                    gw_module=pygetwindow_module,
                    pid_resolver=resolve_pid,
                    image_resolver=resolve_img,
                    window_validator=window_validator,
                    pid_package_resolver=resolve_pkg,
                    core_window_hwnd_resolver=find_core,
                    core_window_pid_resolver=core_window_pid_resolver,
                )
                if found:
                    found_hwnd, found_meta = found
                    target_hwnd_candidate = found_hwnd
                    if found_meta.get("is_uwp"):
                        is_uwp = True
                        observed_frame_hwnd = found_hwnd
                        observed_frame_pid = found_meta.get("pid")
                        observed_frame_image = found_meta.get("image")
                        observed_core_hwnd = found_meta.get("core_hwnd")
                        observed_core_pid = found_meta.get("core_pid")
                        observed_package_family = found_meta.get("package_family")
                    else:
                        is_uwp = False
                        observed_pid = found_meta.get("pid")
                        observed_image = found_meta.get("image")
                        observed_package_family = found_meta.get("package_family")
                        observed_frame_hwnd = None
                        observed_frame_pid = None
                        observed_frame_image = None
                        observed_core_hwnd = None
                        observed_core_pid = None
                    expected_hwnd = found_hwnd

            # Perform safe activation if needed
            if target_hwnd_candidate and target_hwnd_candidate > 0:
                if activation_fn is not None:
                    activation_fn(target_hwnd_candidate)
                    if not fg_matches:
                        current_hwnd = resolve_fg()
                elif not fg_matches:
                    _activate_and_focus_window(
                        target_hwnd_candidate,
                        is_uwp=is_uwp,
                        core_hwnd=observed_core_hwnd,
                    )
                # Bounded poll for foreground to become target
                if not fg_matches and foreground_hwnd_resolver is None:
                    deadline = time.monotonic() + 0.25
                    while time.monotonic() < deadline:
                        c_hwnd = resolve_fg()
                        if c_hwnd == target_hwnd_candidate:
                            current_hwnd = c_hwnd
                            break
                        if c_hwnd and resolve_ancestor(c_hwnd) == target_hwnd_candidate:
                            current_hwnd = c_hwnd
                            break
                        if is_uwp and observed_frame_hwnd and c_hwnd:
                            if _is_uwp_window_pair(
                                observed_frame_hwnd, c_hwnd,
                                core_window_hwnd_resolver=find_core,
                                pid_resolver=resolve_pid,
                                window_validator=window_validator,
                            ):
                                current_hwnd = c_hwnd
                                break
                        time.sleep(0.02)
                    else:
                        current_hwnd = resolve_fg()

            t_activate_ms = (time.perf_counter() - t_act0) * 1000

            # 4. Keyboard focus verification (State C)
            t_foc0 = time.perf_counter()
            target_root = target_hwnd_candidate or current_hwnd
            focus_ok = False
            focus_hwnd = 0
            if focus_hwnd_resolver is not None:
                focus_hwnd = focus_hwnd_resolver()
            elif gui_thread_info_resolver is not None:
                focus_hwnd = gui_thread_info_resolver(target_root)
            else:
                focus_hwnd = _get_focus_hwnd(target_root)

            if focus_hwnd and focus_hwnd > 0:
                if target_root and (focus_hwnd == target_root or resolve_ancestor(focus_hwnd) == target_root):
                    f_style = resolve_style(focus_hwnd)
                    if not (f_style is not None and (f_style & 0x80000000)):
                        focus_ok = True
                elif is_uwp and observed_frame_hwnd:
                    if _is_uwp_window_pair(
                        observed_frame_hwnd, focus_hwnd,
                        core_window_hwnd_resolver=find_core,
                        pid_resolver=resolve_pid,
                        window_validator=window_validator,
                    ):
                        focus_ok = True
            elif not focus_hwnd and target_root:
                # If Win32 focus info is unavailable and target is a mock HWND
                if os.name != "nt" or not _is_valid_visible_window(target_root):
                    if focus_hwnd_resolver is None and gui_thread_info_resolver is None:
                        focus_ok = True

            # If focus is not in target, try safe focus operation
            if not focus_ok and target_root and _is_valid_visible_window(target_root):
                _activate_and_focus_window(target_root, is_uwp=is_uwp, core_hwnd=observed_core_hwnd)
                focus_hwnd = _get_focus_hwnd(target_root)
                if focus_hwnd and (focus_hwnd == target_root or resolve_ancestor(focus_hwnd) == target_root):
                    focus_ok = True
                elif is_uwp and observed_frame_hwnd and focus_hwnd:
                    if _is_uwp_window_pair(
                        observed_frame_hwnd, focus_hwnd,
                        core_window_hwnd_resolver=find_core,
                        pid_resolver=resolve_pid,
                        window_validator=window_validator,
                    ):
                        focus_ok = True

            t_focus_ms = (time.perf_counter() - t_foc0) * 1000

            if not focus_ok and (focus_hwnd_resolver is not None or gui_thread_info_resolver is not None or _is_valid_visible_window(target_root)):
                recorder.append("REJECTED: focus_not_in_target_application")
                return {
                    "ok": False,
                    "status": "typing_rejected",
                    "reason": "focus_not_in_target_application",
                    "message": "Typing action rejected: target application does not own keyboard focus.",
                }

            # 5. Live Process/Package identity re-validation
            t_id0 = time.perf_counter()
            current_pid = resolve_pid(current_hwnd) if current_hwnd else None
            current_image = resolve_img(current_pid) if current_pid else None
            current_pkg = resolve_pkg(current_pid) if current_pid else None

            current_core_hwnd = None
            current_core_pid = None
            if is_uwp and observed_frame_hwnd:
                c_hwnd = find_core(observed_frame_hwnd)
                if c_hwnd:
                    current_core_hwnd = c_hwnd
                    resolve_core_pid = core_window_pid_resolver or resolve_pid
                    current_core_pid = resolve_core_pid(c_hwnd)
                    if current_core_pid:
                        live_core_pkg = resolve_pkg(current_core_pid)
                        if live_core_pkg:
                            current_pkg = live_core_pkg
            t_identity_ms = (time.perf_counter() - t_id0) * 1000

            # 6. Run fail-closed authorization checks
            t_auth0 = time.perf_counter()
            auth_ok, auth_reason = is_typing_authorized(
                text=text,
                target_app=resolved_target,
                active_window_title=active_window_title,
                transcript=transcript,
                task_context=task_context,
                observed_pid=observed_pid,
                observed_image=observed_image,
                observed_package_family=observed_package_family,
                current_hwnd=current_hwnd,
                expected_hwnd=expected_hwnd,
                current_pid=current_pid,
                current_image=current_image,
                current_package_family=current_pkg,
                is_uwp=is_uwp,
                observed_frame_hwnd=observed_frame_hwnd,
                observed_frame_pid=observed_frame_pid,
                observed_frame_image=observed_frame_image,
                observed_core_pid=observed_core_pid,
                server_auth_validator=server_auth_validator,
                uwp_pair_verifier=uwp_pair_verifier,
                same_executable_verifier=same_executable_verifier,
                shortcut_target_resolver=shortcut_target_resolver,
                core_window_hwnd_resolver=core_window_hwnd_resolver,
                core_window_pid_resolver=core_window_pid_resolver,
                pid_resolver=resolve_pid,
                window_validator=window_validator,
                style_resolver=style_resolver,
                parent_resolver=parent_resolver,
                ancestor_resolver=ancestor_resolver,
                focus_hwnd_resolver=focus_hwnd_resolver,
                gui_thread_info_resolver=gui_thread_info_resolver,
            )
            t_auth_ms = (time.perf_counter() - t_auth0) * 1000

            if not auth_ok:
                recorder.append(f"REJECTED: {auth_reason}")
                return {
                    "ok": False,
                    "status": "typing_rejected",
                    "reason": auth_reason,
                    "message": f"Typing action rejected: {auth_reason}.",
                }

            # 6b. Composer / UI element insertion ownership verification when supplied
            if composer_focus_verifier is not None:
                try:
                    comp_ok, comp_reason = composer_focus_verifier(target_root)
                except Exception as exc:
                    comp_ok, comp_reason = False, f"composer_focus_error: {exc}"
                if not comp_ok:
                    recorder.append(f"REJECTED: {comp_reason}")
                    return {
                        "ok": False,
                        "status": "typing_rejected",
                        "reason": comp_reason or "composer_not_focused",
                        "message": f"Typing action rejected: {comp_reason or 'composer does not own keyboard insertion'}.",
                    }

            recorder.append("AUTH_AUTHORIZED")

            # 7. Step 2: Clipboard copy happens BEFORE paste
            t_clip0 = time.perf_counter()
            recorder.append("CLIPBOARD_COPY")
            previous_clipboard = None
            clipboard_saved = False

            if clipboard_copier is not None:
                clipboard_copier(text)
            else:
                try:
                    import pyperclip
                    try:
                        previous_clipboard = pyperclip.paste()
                        clipboard_saved = True
                    except Exception:
                        pass
                    pyperclip.copy(text)
                except Exception as exc:
                    return {
                        "ok": False,
                        "status": "clipboard_error",
                        "message": f"Clipboard copy failed: {exc}",
                    }
            t_clip_ms = (time.perf_counter() - t_clip0) * 1000

            # 8. Step 3: Paste hotkey Ctrl+V happens AFTER clipboard copy
            t_paste0 = time.perf_counter()
            recorder.append("HOTKEY_CTRL_V")
            try:
                if hotkey_sender is not None:
                    hotkey_sender("ctrl", "v")
                else:
                    pyautogui_inst = pyautogui_module
                    if pyautogui_inst is None:
                        pyautogui_inst, _ = _dependencies()
                    pyautogui_inst.hotkey("ctrl", "v")
                    time.sleep(0.12)
            finally:
                if clipboard_saved and clipboard_copier is None:
                    try:
                        import pyperclip
                        pyperclip.copy(previous_clipboard)
                    except Exception:
                        pass
            t_paste_ms = (time.perf_counter() - t_paste0) * 1000

            # 8b. Post-paste insertion verification when UIA / editor verifier is available
            if insertion_verifier is not None:
                try:
                    ins_ok, ins_reason = insertion_verifier(text)
                except Exception as exc:
                    ins_ok, ins_reason = False, f"insertion_check_error: {exc}"
                if not ins_ok:
                    recorder.append(f"REJECTED: {ins_reason}")
                    return {
                        "ok": False,
                        "status": "insertion_not_verified",
                        "reason": ins_reason or "composer_text_mismatch",
                        "message": f"Text was dispatched, but insertion could not be verified: {ins_reason}.",
                    }
            t_total_ms = (time.perf_counter() - t_start) * 1000

            logger.info(
                "DESKTOP_TYPING_PERF | target=%r | chars=%d | target_res_ms=%.2f | act_ms=%.2f | focus_ms=%.2f | id_ms=%.2f | auth_ms=%.2f | clip_ms=%.2f | paste_ms=%.2f | total_ms=%.2f",
                resolved_target,
                len(text),
                t_resolve_ms,
                t_activate_ms,
                t_focus_ms,
                t_identity_ms,
                t_auth_ms,
                t_clip_ms,
                t_paste_ms,
                t_total_ms,
            )

            # Document and editor revision fingerprint tracking
            tx_id = f"tx_{uuid.uuid4().hex[:12]}_{_get_next_insertion_seq()}"
            doc_id = None
            if document_identity_resolver is not None:
                try:
                    doc_id = document_identity_resolver(focus_hwnd, target_root)
                except Exception:
                    doc_id = None

            editor_fp = _get_editor_fingerprint(
                focus_hwnd=focus_hwnd,
                top_hwnd=target_root,
                document_id=doc_id,
                document_identity_resolver=document_identity_resolver,
                editor_fingerprint_resolver=editor_fingerprint_resolver,
            )

            _record_last_insertion({
                "tx_id": tx_id,
                "text": text,
                "characters": len(text),
                "target_app": resolved_target,
                "expected_hwnd": target_root,
                "current_hwnd": current_hwnd,
                "focus_hwnd": focus_hwnd,
                "pid": current_pid,
                "image": current_image,
                "package_family": current_pkg,
                "is_uwp": is_uwp,
                "observed_frame_hwnd": observed_frame_hwnd,
                "observed_frame_pid": observed_frame_pid,
                "observed_frame_image": observed_frame_image,
                "observed_core_pid": observed_core_pid,
                "document_id": doc_id,
                "document_title": active_window_title or editor_fp.get("title", ""),
                "fingerprint": editor_fp,
                "content_marker": editor_fp.get("content_marker"),
                "modify_flag": editor_fp.get("modify_flag"),
                "last_input_tick": _get_last_input_tick(),
                "subsequent_undo_operations_count": 0,
                "undo_adapter": undo_adapter,
                "timestamp": time.monotonic(),
                "wall_time": time.time(),
                "undone": False,
                "edit_count_at_insertion": _get_total_edit_count(),
            })

            return {
                "ok": True,
                "status": "action_sent",
                "action": "type_text",
                "characters": len(text),
                "message": "Text typed successfully via clipboard paste.",
            }

        # -------------------------------------------------------------
        # Action: delete_text / undo (Fast Atomic Undo of AIForge Insertion)
        # -------------------------------------------------------------
        if action in ("delete_text", "undo"):
            t_start = time.perf_counter()
            recorder.append("AUTH_CHECK_START")

            insertion = last_insertion_state if last_insertion_state is not None else _get_last_insertion()
            if not insertion:
                recorder.append("REJECTED: no_verified_insertion")
                return {
                    "ok": False,
                    "status": "deletion_rejected",
                    "reason": "no_verified_insertion",
                    "message": "Deletion rejected: no previous AIForge text insertion was recorded.",
                }

            if insertion.get("undone", False):
                recorder.append("REJECTED: insertion_already_undone")
                return {
                    "ok": False,
                    "status": "deletion_rejected",
                    "reason": "insertion_already_undone",
                    "message": "Deletion rejected: the previous insertion has already been undone.",
                }

            insertion_time = insertion.get("timestamp", 0)
            if insertion_time and (time.monotonic() - insertion_time > 300.0):
                recorder.append("REJECTED: insertion_expired")
                return {
                    "ok": False,
                    "status": "deletion_rejected",
                    "reason": "insertion_expired",
                    "message": "Deletion rejected: the previous insertion state has expired.",
                }

            # Worker lease validation
            if task_context is not None:
                if isinstance(task_context, dict):
                    if task_context.get("lease_expired", False):
                        recorder.append("REJECTED: expired_worker_lease")
                        return {
                            "ok": False,
                            "status": "deletion_rejected",
                            "reason": "expired_worker_lease",
                            "message": "Deletion rejected: worker lease has expired.",
                        }
                    if "authorized_goal" in task_context and not task_context.get("authorized_goal"):
                        recorder.append("REJECTED: unauthorized_worker_goal")
                        return {
                            "ok": False,
                            "status": "deletion_rejected",
                            "reason": "unauthorized_worker_goal",
                            "message": "Deletion rejected: unauthorized worker goal.",
                        }
                elif hasattr(task_context, "is_valid") and not task_context.is_valid():
                    recorder.append("REJECTED: expired_worker_lease")
                    return {
                        "ok": False,
                        "status": "deletion_rejected",
                        "reason": "expired_worker_lease",
                        "message": "Deletion rejected: worker lease has expired.",
                    }

            # Resolvers
            resolve_fg = foreground_hwnd_resolver or _get_foreground_hwnd
            resolve_pid = pid_resolver or _window_pid
            resolve_img = image_resolver or _pid_image_name
            resolve_pkg = package_resolver or _process_package_family_name
            find_core = core_window_hwnd_resolver or _find_core_window_hwnd
            resolve_ancestor = ancestor_resolver or _get_ancestor_root
            resolve_style = style_resolver or _get_window_style
            validator = window_validator or _is_valid_visible_window

            # Target app validation
            if target_app and target_app.strip():
                ins_app = insertion.get("target_app", "").strip()
                if ins_app and target_app.strip().casefold() != ins_app.casefold():
                    recorder.append("REJECTED: target_app_mismatch")
                    return {
                        "ok": False,
                        "status": "deletion_rejected",
                        "reason": "target_app_mismatch",
                        "message": f"Deletion rejected: target app '{target_app}' does not match original app '{ins_app}'.",
                    }

            # Target HWND validation
            target_hwnd = expected_hwnd if (expected_hwnd and expected_hwnd > 0) else insertion.get("expected_hwnd")
            if not target_hwnd or target_hwnd <= 0 or not validator(target_hwnd):
                recorder.append("REJECTED: stale_or_invalid_hwnd")
                return {
                    "ok": False,
                    "status": "deletion_rejected",
                    "reason": "stale_or_invalid_hwnd",
                    "message": "Deletion rejected: target window handle is stale or destroyed.",
                }

            t_id0 = time.perf_counter()
            current_hwnd = resolve_fg()
            if not current_hwnd or current_hwnd <= 0 or not validator(current_hwnd):
                recorder.append("REJECTED: no_foreground_window")
                return {
                    "ok": False,
                    "status": "deletion_rejected",
                    "reason": "no_foreground_window",
                    "message": "Deletion rejected: no active foreground window found.",
                }

            fg_matches = False
            if current_hwnd == target_hwnd:
                fg_matches = True
            else:
                c_root = resolve_ancestor(current_hwnd)
                if c_root == target_hwnd:
                    c_style = resolve_style(current_hwnd)
                    if not (c_style is not None and (c_style & 0x80000000)):  # WS_POPUP rejected!
                        fg_matches = True
                elif insertion.get("is_uwp") and insertion.get("observed_frame_hwnd"):
                    frame_h = insertion["observed_frame_hwnd"]
                    if _is_uwp_window_pair(
                        frame_h, current_hwnd,
                        core_window_hwnd_resolver=find_core,
                        pid_resolver=resolve_pid,
                        window_validator=validator,
                    ):
                        fg_matches = True

            if not fg_matches:
                recorder.append("REJECTED: foreground_window_changed")
                return {
                    "ok": False,
                    "status": "deletion_rejected",
                    "reason": "foreground_window_changed",
                    "message": "Deletion rejected: active foreground window has changed to another application.",
                }

            current_pid = resolve_pid(current_hwnd)
            current_image = resolve_img(current_pid) if current_pid else None
            current_pkg = resolve_pkg(current_pid) if current_pid else None

            expected_pid = insertion.get("pid")
            if expected_pid and current_pid and current_pid != expected_pid:
                recorder.append("REJECTED: pid_mismatch")
                return {
                    "ok": False,
                    "status": "deletion_rejected",
                    "reason": "pid_mismatch",
                    "message": "Deletion rejected: process PID does not match original insertion process.",
                }

            if insertion.get("is_uwp"):
                expected_pkg = insertion.get("package_family")
                if expected_pkg and current_pkg:
                    if current_pkg.casefold() != expected_pkg.casefold():
                        recorder.append("REJECTED: package_family_mismatch")
                        return {
                            "ok": False,
                            "status": "deletion_rejected",
                            "reason": "package_family_mismatch",
                            "message": "Deletion rejected: UWP package family mismatch.",
                        }
            else:
                expected_img = insertion.get("image")
                if expected_img and current_image:
                    checker = same_executable_verifier or _same_executable_path
                    if not checker(current_image, expected_img):
                        recorder.append("REJECTED: executable_image_mismatch")
                        return {
                            "ok": False,
                            "status": "deletion_rejected",
                            "reason": "executable_image_mismatch",
                            "message": "Deletion rejected: executable image mismatch.",
                        }
                expected_pkg = insertion.get("package_family")
                if expected_pkg and current_pkg:
                    if current_pkg.casefold() != expected_pkg.casefold():
                        recorder.append("REJECTED: package_family_mismatch")
                        return {
                            "ok": False,
                            "status": "deletion_rejected",
                            "reason": "package_family_mismatch",
                            "message": "Deletion rejected: package family mismatch.",
                        }
            t_identity_ms = (time.perf_counter() - t_id0) * 1000

            # Focus verification
            t_foc0 = time.perf_counter()
            focus_ok = False
            focus_hwnd = 0
            if focus_hwnd_resolver is not None:
                focus_hwnd = focus_hwnd_resolver()
            elif gui_thread_info_resolver is not None:
                focus_hwnd = gui_thread_info_resolver(target_hwnd)
            else:
                focus_hwnd = _get_focus_hwnd(target_hwnd)

            if focus_hwnd and focus_hwnd > 0:
                if focus_hwnd == target_hwnd or resolve_ancestor(focus_hwnd) == target_hwnd:
                    f_style = resolve_style(focus_hwnd)
                    if not (f_style is not None and (f_style & 0x80000000)):
                        focus_ok = True
                elif insertion.get("is_uwp") and insertion.get("observed_frame_hwnd"):
                    frame_h = insertion["observed_frame_hwnd"]
                    if _is_uwp_window_pair(
                        frame_h, focus_hwnd,
                        core_window_hwnd_resolver=find_core,
                        pid_resolver=resolve_pid,
                        window_validator=validator,
                    ):
                        focus_ok = True
            elif not focus_hwnd and target_hwnd:
                if os.name != "nt" or not _is_valid_visible_window(target_hwnd):
                    if focus_hwnd_resolver is None and gui_thread_info_resolver is None:
                        focus_ok = True

            if not focus_ok and (focus_hwnd_resolver is not None or gui_thread_info_resolver is not None or _is_valid_visible_window(target_hwnd)):
                recorder.append("REJECTED: focus_not_in_target_application")
                return {
                    "ok": False,
                    "status": "deletion_rejected",
                    "reason": "focus_not_in_target_application",
                    "message": "Deletion rejected: keyboard focus is not in the target application.",
                }
            t_focus_ms = (time.perf_counter() - t_foc0) * 1000

            # Focused editor control consistency verification
            recorded_focus = insertion.get("focus_hwnd")
            if recorded_focus and focus_hwnd and focus_hwnd != recorded_focus:
                recorder.append("REJECTED: focused_control_changed")
                return {
                    "ok": False,
                    "status": "deletion_rejected",
                    "reason": "focused_control_changed",
                    "message": "Deletion rejected: focused editor control has changed since insertion.",
                }

            # Document / Tab identity verification (Mandatory & Fail-Closed)
            if document_identity_resolver is None:
                recorder.append("REJECTED: document_identity_unverifiable")
                return {
                    "ok": False,
                    "status": "deletion_rejected",
                    "reason": "document_identity_unverifiable",
                    "message": "Deletion rejected: document identity resolver is missing. Window title alone is not sufficient document identity.",
                }

            try:
                current_doc_id = document_identity_resolver(focus_hwnd, target_hwnd)
            except Exception as exc:
                recorder.append("REJECTED: document_identity_unverifiable")
                return {
                    "ok": False,
                    "status": "deletion_rejected",
                    "reason": "document_identity_unverifiable",
                    "message": f"Deletion rejected: document identity resolver failed: {exc}.",
                }

            recorded_doc_id = insertion.get("document_id")
            if not current_doc_id or not recorded_doc_id:
                recorder.append("REJECTED: document_identity_unverifiable")
                return {
                    "ok": False,
                    "status": "deletion_rejected",
                    "reason": "document_identity_unverifiable",
                    "message": "Deletion rejected: document identity could not be established.",
                }

            if current_doc_id != recorded_doc_id:
                recorder.append("REJECTED: document_identity_changed")
                return {
                    "ok": False,
                    "status": "deletion_rejected",
                    "reason": "document_identity_changed",
                    "message": f"Deletion rejected: active document or tab has changed (expected {recorded_doc_id!r}, got {current_doc_id!r}).",
                }

            recorded_doc_title = insertion.get("document_title")
            if recorded_doc_title and active_window_title and active_window_title != recorded_doc_title:
                recorder.append("REJECTED: document_identity_changed")
                return {
                    "ok": False,
                    "status": "deletion_rejected",
                    "reason": "document_identity_changed",
                    "message": f"Deletion rejected: active window title has changed (expected {recorded_doc_title!r}, got {active_window_title!r}).",
                }

            # Intervening edit detection: Mandatory & Fail-Closed
            if intervening_edit_detector is None:
                recorder.append("REJECTED: intervening_edit_unverifiable")
                return {
                    "ok": False,
                    "status": "deletion_rejected",
                    "reason": "intervening_edit_unverifiable",
                    "message": "Deletion rejected: intervening edit detector is missing. Cannot verify whether user edits occurred.",
                }

            try:
                if intervening_edit_detector():
                    recorder.append("REJECTED: intervening_edit_detected")
                    return {
                        "ok": False,
                        "status": "deletion_rejected",
                        "reason": "intervening_edit_detected",
                        "message": "Deletion rejected: intervening user edit or input detected after AIForge insertion.",
                    }
            except Exception as exc:
                recorder.append("REJECTED: intervening_edit_detected")
                return {
                    "ok": False,
                    "status": "deletion_rejected",
                    "reason": "intervening_edit_detected",
                    "message": f"Deletion rejected: error verifying intervening edits: {exc}",
                }

            if _get_total_edit_count() > insertion.get("edit_count_at_insertion", 0):
                recorder.append("REJECTED: intervening_edit_detected")
                return {
                    "ok": False,
                    "status": "deletion_rejected",
                    "reason": "intervening_edit_detected",
                    "message": "Deletion rejected: intervening desktop edit action was executed after insertion.",
                }

            # Editor state fingerprint & revision verification (Mandatory & Fail-Closed)
            if editor_fingerprint_resolver is None:
                recorder.append("REJECTED: editor_fingerprint_unverifiable")
                return {
                    "ok": False,
                    "status": "deletion_rejected",
                    "reason": "editor_fingerprint_unverifiable",
                    "message": "Deletion rejected: editor fingerprint resolver is missing. Cannot verify editor state.",
                }

            t_fp0 = time.perf_counter()
            try:
                current_fp = editor_fingerprint_resolver(focus_hwnd, target_hwnd)
                if not isinstance(current_fp, dict):
                    current_fp = {"custom": current_fp}
            except Exception as exc:
                recorder.append("REJECTED: editor_fingerprint_unverifiable")
                return {
                    "ok": False,
                    "status": "deletion_rejected",
                    "reason": "editor_fingerprint_unverifiable",
                    "message": f"Deletion rejected: editor fingerprint resolver failed: {exc}",
                }

            recorded_fp = insertion.get("fingerprint") or {}
            if not recorded_fp or not current_fp:
                recorder.append("REJECTED: editor_fingerprint_unverifiable")
                return {
                    "ok": False,
                    "status": "deletion_rejected",
                    "reason": "editor_fingerprint_unverifiable",
                    "message": "Deletion rejected: recorded or current editor fingerprint is missing.",
                }

            # Missing text_length or caret_pos must fail closed unless explicit custom fingerprint
            if "custom" not in recorded_fp and "custom" not in current_fp:
                if recorded_fp.get("text_length") is None or current_fp.get("text_length") is None:
                    recorder.append("REJECTED: editor_fingerprint_unverifiable")
                    return {
                        "ok": False,
                        "status": "deletion_rejected",
                        "reason": "editor_fingerprint_unverifiable",
                        "message": "Deletion rejected: missing text_length in editor fingerprint.",
                    }
                if recorded_fp.get("caret_pos") is None or current_fp.get("caret_pos") is None:
                    recorder.append("REJECTED: editor_fingerprint_unverifiable")
                    return {
                        "ok": False,
                        "status": "deletion_rejected",
                        "reason": "editor_fingerprint_unverifiable",
                        "message": "Deletion rejected: missing caret_pos in editor fingerprint.",
                    }
                if "content_marker" in recorded_fp and not recorded_fp.get("content_marker"):
                    recorder.append("REJECTED: editor_fingerprint_unverifiable")
                    return {
                        "ok": False,
                        "status": "deletion_rejected",
                        "reason": "editor_fingerprint_unverifiable",
                        "message": "Deletion rejected: empty or unreadable content marker in recorded editor fingerprint.",
                    }
                if "content_marker" in current_fp and not current_fp.get("content_marker"):
                    recorder.append("REJECTED: editor_fingerprint_unverifiable")
                    return {
                        "ok": False,
                        "status": "deletion_rejected",
                        "reason": "editor_fingerprint_unverifiable",
                        "message": "Deletion rejected: empty or unreadable content marker in current editor fingerprint.",
                    }

            if current_fp != recorded_fp:
                if current_fp.get("doc_id") != recorded_fp.get("doc_id"):
                    recorder.append("REJECTED: document_identity_changed")
                    return {
                        "ok": False,
                        "status": "deletion_rejected",
                        "reason": "document_identity_changed",
                        "message": "Deletion rejected: document identity changed according to editor fingerprint.",
                    }
                recorder.append("REJECTED: intervening_edit_detected")
                return {
                    "ok": False,
                    "status": "deletion_rejected",
                    "reason": "intervening_edit_detected",
                    "message": "Deletion rejected: editor state fingerprint mismatch (intervening edit detected).",
                }
            t_fingerprint_ms = (time.perf_counter() - t_fp0) * 1000

            # Undo operation ownership verification (Mandatory & Fail-Closed)
            if undo_operation_verifier is None:
                recorder.append("REJECTED: undo_ownership_unverifiable")
                return {
                    "ok": False,
                    "status": "deletion_rejected",
                    "reason": "undo_ownership_unverifiable",
                    "message": "Deletion rejected: undo operation ownership verifier is missing. Cannot verify undo stack ownership.",
                }

            try:
                if not undo_operation_verifier(insertion.get("tx_id")):
                    recorder.append("REJECTED: not_latest_undo_operation")
                    return {
                        "ok": False,
                        "status": "deletion_rejected",
                        "reason": "not_latest_undo_operation",
                        "message": "Deletion rejected: AIForge insertion is no longer the latest undoable editor operation.",
                    }
            except Exception as exc:
                recorder.append("REJECTED: undo_ownership_unverifiable")
                return {
                    "ok": False,
                    "status": "deletion_rejected",
                    "reason": "undo_ownership_unverifiable",
                    "message": f"Deletion rejected: error verifying undo operation ownership: {exc}",
                }

            # Immediate pre-hotkey revalidations: Worker lease
            if task_context is not None:
                if isinstance(task_context, dict):
                    if task_context.get("lease_expired", False):
                        recorder.append("REJECTED: expired_worker_lease")
                        return {
                            "ok": False,
                            "status": "deletion_rejected",
                            "reason": "expired_worker_lease",
                            "message": "Deletion rejected: worker lease expired immediately before hotkey dispatch.",
                        }
                elif hasattr(task_context, "is_valid") and not task_context.is_valid():
                    recorder.append("REJECTED: expired_worker_lease")
                    return {
                        "ok": False,
                        "status": "deletion_rejected",
                        "reason": "expired_worker_lease",
                        "message": "Deletion rejected: worker lease expired immediately before hotkey dispatch.",
                    }

            # Immediate pre-hotkey revalidations: Live HWND and foreground
            pre_hotkey_fg = resolve_fg()
            if not pre_hotkey_fg or not validator(pre_hotkey_fg):
                recorder.append("REJECTED: stale_or_invalid_hwnd")
                return {
                    "ok": False,
                    "status": "deletion_rejected",
                    "reason": "stale_or_invalid_hwnd",
                    "message": "Deletion rejected: target window became stale or invalid immediately before hotkey dispatch.",
                }
            if pre_hotkey_fg != target_hwnd and resolve_ancestor(pre_hotkey_fg) != target_hwnd:
                recorder.append("REJECTED: foreground_window_changed")
                return {
                    "ok": False,
                    "status": "deletion_rejected",
                    "reason": "foreground_window_changed",
                    "message": "Deletion rejected: foreground window changed immediately before hotkey dispatch.",
                }

            # Atomic Undo Execution
            recorder.append("AUTH_AUTHORIZED")
            t_del0 = time.perf_counter()
            recorder.append("HOTKEY_CTRL_Z")
            if hotkey_sender is not None:
                hotkey_sender("ctrl", "z")
            else:
                pyautogui_inst = pyautogui_module
                if pyautogui_inst is None:
                    pyautogui_inst, _ = _dependencies()
                pyautogui_inst.hotkey("ctrl", "z")
            t_dispatch_ms = (time.perf_counter() - t_del0) * 1000

            # Measure visible editor update latency separately
            t_up0 = time.perf_counter()
            t_visible_update_ms: Any = None
            visible_update_verified = False

            if editor_update_verifier is not None:
                try:
                    res = editor_update_verifier()
                    if res is False:
                        t_visible_update_ms = "unavailable"
                        visible_update_verified = False
                    else:
                        t_visible_update_ms = round((time.perf_counter() - t_up0) * 1000, 3)
                        visible_update_verified = True
                except Exception:
                    t_visible_update_ms = "unavailable"
                    visible_update_verified = False
            elif editor_fingerprint_resolver is not None:
                # Live production verification: poll editor state until content change is observed
                poll_deadline = time.perf_counter() + 0.100  # Up to 100ms
                while time.perf_counter() < poll_deadline:
                    try:
                        new_fp = editor_fingerprint_resolver(focus_hwnd, target_hwnd)
                        if new_fp is not None and new_fp != current_fp:
                            visible_update_verified = True
                            t_visible_update_ms = round((time.perf_counter() - t_up0) * 1000, 3)
                            break
                    except Exception:
                        pass
                    time.sleep(0.001)

                if not visible_update_verified:
                    t_visible_update_ms = "unavailable"
            else:
                t_visible_update_ms = "unavailable"

            # Invalidate/mark insertion undone
            _mark_last_insertion_undone()
            if last_insertion_state is not None:
                last_insertion_state["undone"] = True

            t_total_ms = (time.perf_counter() - t_start) * 1000
            chars_deleted = insertion.get("characters", len(insertion.get("text", "")))
            target_name = insertion.get("target_app", target_app)

            # Performance Logging: DELETE_PERF | target | chars | identity_ms | focus_ms | fingerprint_ms | dispatch_ms | update_ms | total_ms
            logger.info(
                "DELETE_PERF | target=%r | chars=%d | identity_ms=%.2f | focus_ms=%.2f | fingerprint_ms=%.2f | dispatch_ms=%.2f | update_ms=%s | total_ms=%.2f",
                target_name,
                chars_deleted,
                t_identity_ms,
                t_focus_ms,
                t_fingerprint_ms,
                t_dispatch_ms,
                str(t_visible_update_ms),
                t_total_ms,
            )

            return {
                "ok": True,
                "status": "action_sent",
                "action": "delete_text",
                "deleted_chars": chars_deleted,
                "dispatch_ms": round(t_dispatch_ms, 3),
                "visible_update_ms": t_visible_update_ms,
                "visible_update_verified": visible_update_verified,
                "total_ms": round(t_total_ms, 3),
                "message": f"Successfully deleted {chars_deleted} characters via single atomic undo.",
            }

        # -------------------------------------------------------------
        # Non-typing coordinate and key actions (Preserved)
        # -------------------------------------------------------------
        if pygetwindow_module is not None and pyautogui_module is not None:
            pyautogui, pygetwindow = pyautogui_module, pygetwindow_module
        else:
            pyautogui, pygetwindow = _dependencies()

        active, screen_width, screen_height = _verify_observation(
            pygetwindow,
            expected_hwnd,
            observed_screen_width,
            observed_screen_height,
            pyautogui_module=pyautogui,
        )

        if not active.get("ok"):
            return active

        native_x = None
        native_y = None

        coordinate_actions = {
            "click", "double_click", "right_click", "move", "scroll"
        }

        if action in coordinate_actions:
            if (
                x is None
                or y is None
                or not frame_width
                or not frame_height
            ):
                return {
                    "ok": False,
                    "status": "missing_coordinates",
                    "message": "Fresh screenshot coordinates are required.",
                }

            if not (0 <= x < frame_width and 0 <= y < frame_height):
                return {
                    "ok": False,
                    "status": "coordinates_out_of_bounds",
                    "message": "The requested position is outside the screenshot.",
                }

            # 1. Verified target window activation before dispatching coordinate input
            if expected_hwnd:
                resolve_fg = foreground_hwnd_resolver or _get_foreground_hwnd
                resolve_anc = ancestor_resolver or _get_ancestor_root
                cur_fg = resolve_fg()
                if cur_fg != expected_hwnd and resolve_anc(cur_fg) != expected_hwnd:
                    activate_call = activation_fn or _activate_and_focus_window
                    activate_call(expected_hwnd, is_uwp=is_uwp, core_hwnd=observed_core_hwnd)

            # 2. Convert from frame to native input coordinates using observed dimensions
            native_x = round(x * screen_width / frame_width)
            native_y = round(y * screen_height / frame_height)

            native_x = max(0, min(native_x, screen_width - 1))
            native_y = max(0, min(native_y, screen_height - 1))

            # 3. Target window boundary check when bounds are available
            if expected_hwnd and action in ("click", "double_click", "right_click"):
                get_bounds = window_bounds_resolver or _get_window_rect
                bounds = get_bounds(expected_hwnd)
                if bounds:
                    b_left, b_top, b_right, b_bottom = bounds
                    if b_right > b_left and b_bottom > b_top:
                        if not (b_left - 10 <= native_x <= b_right + 10 and b_top - 10 <= native_y <= b_bottom + 10):
                            return {
                                "ok": False,
                                "status": "coordinates_outside_target_window",
                                "message": (
                                    f"Requested coordinates ({native_x}, {native_y}) fall outside "
                                    f"target window bounds [{b_left}, {b_top}, {b_right}, {b_bottom}]."
                                ),
                            }

        if action == "click":
            pyautogui.moveTo(native_x, native_y)
            pyautogui.mouseDown()
            time.sleep(0.04)  # 40ms dwell ensures reliable window & WebContents event pipeline registration
            pyautogui.mouseUp()

        elif action == "double_click":
            pyautogui.moveTo(native_x, native_y)
            pyautogui.mouseDown()
            time.sleep(0.04)
            pyautogui.mouseUp()
            time.sleep(0.04)
            pyautogui.mouseDown()
            time.sleep(0.04)
            pyautogui.mouseUp()

        elif action == "right_click":
            pyautogui.moveTo(native_x, native_y)
            pyautogui.mouseDown(button="right")
            time.sleep(0.04)
            pyautogui.mouseUp(button="right")

        elif action == "move":
            pyautogui.moveTo(native_x, native_y, duration=0.15)

        elif action == "scroll":
            if not -10 <= scroll_amount <= 10 or scroll_amount == 0:
                return {
                    "ok": False,
                    "status": "invalid_scroll",
                    "message": "Scroll amount must be between -10 and 10.",
                }

            pyautogui.moveTo(native_x, native_y, duration=0.1)
            pyautogui.scroll(scroll_amount)

        elif action == "press_key":
            raw_key = key.strip().casefold()
            normalized_key = "enter" if raw_key == "return" else raw_key

            if normalized_key not in SAFE_KEYS:
                return {
                    "ok": False,
                    "status": "blocked_key",
                    "message": "That individual key is not on the safe-key allowlist.",
                }

            pyautogui.press(normalized_key)
            _record_editor_edit_event()

        elif action == "hotkey":
            normalized_hotkey = key.strip().casefold().replace(" ", "")

            if normalized_hotkey not in SAFE_HOTKEYS:
                return {
                    "ok": False,
                    "status": "blocked_hotkey",
                    "message": "That keyboard shortcut is not on the allowlist.",
                }

            keys = normalized_hotkey.split("+")
            pyautogui.hotkey(*keys)
            if normalized_hotkey == "ctrl+z":
                _mark_last_insertion_undone()
            else:
                _record_editor_edit_event()

        # Post-click state verification when caller or task explicitly requests verification
        if action in ("click", "double_click") and post_click_checker is not None:
            is_verified = bool(post_click_checker())
            if is_verified:
                return {
                    "ok": True,
                    "status": "selection_verified",
                    "verified": True,
                    "action": action,
                    "active_window": active.get("title", ""),
                    "message": "Click executed and state change verified.",
                }
            return {
                "ok": False,
                "status": "selection_unverified",
                "verified": False,
                "action": action,
                "active_window": active.get("title", ""),
                "message": "Click action was dispatched, but state change could not be verified.",
            }

        if action in ("click", "double_click") and verify_selection:
            active_after = _active_window_info(pygetwindow_module)
            new_title = active_after.get("title", "") if active_after.get("ok") else ""
            old_title = active.get("title", "")
            if new_title and old_title and new_title != old_title:
                return {
                    "ok": True,
                    "status": "selection_verified",
                    "verified": True,
                    "action": action,
                    "active_window": new_title,
                    "message": f"Selection verified (window changed to '{new_title}').",
                }
            return {
                "ok": False,
                "status": "selection_unverified",
                "verified": False,
                "action": action,
                "active_window": active.get("title", ""),
                "message": "Click action was dispatched, but state change could not be verified.",
            }

        return {
            "ok": True,
            "status": "action_sent",
            "action": action,
            "active_window": active.get("title", ""),
            "message": (
                "Input action was sent. Capture the desktop again "
                "to verify its visible result."
            ),
        }

    except Exception as exc:
        return {
            "ok": False,
            "status": "action_failed",
            "message": f"Desktop action failed: {type(exc).__name__}: {exc}",
        }
