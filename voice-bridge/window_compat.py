from __future__ import annotations

import ctypes
import os
from dataclasses import dataclass
from typing import Any


class WindowEnumerationError(RuntimeError):
    """Raised when both PyGetWindow and Win32 fallback window enumeration fail."""


@dataclass
class Win32WindowProxy:
    _hWnd: int
    title: str
    left: int
    top: int
    width: int
    height: int
    isMinimized: bool = False

    def restore(self) -> None:
        if os.name != "nt" or not self._hWnd:
            return
        try:
            ctypes.windll.user32.ShowWindow(self._hWnd, 9)  # SW_RESTORE
            self.isMinimized = False
        except Exception:
            pass

    def activate(self) -> None:
        if os.name != "nt" or not self._hWnd:
            return
        try:
            ctypes.windll.user32.SetForegroundWindow(self._hWnd)
        except Exception:
            pass


def _win32_rect_for_hwnd(hwnd: int) -> tuple[int, int, int, int]:
    if os.name != "nt" or not hwnd:
        return (0, 0, 0, 0)
    from ctypes import wintypes

    rect = wintypes.RECT()
    if ctypes.windll.user32.GetWindowRect(hwnd, ctypes.byref(rect)):
        return (int(rect.left), int(rect.top), int(rect.right - rect.left), int(rect.bottom - rect.top))
    return (0, 0, 0, 0)


def _win32_title_for_hwnd(hwnd: int) -> str:
    if os.name != "nt" or not hwnd:
        return ""
    user32 = ctypes.windll.user32
    length = int(user32.GetWindowTextLengthW(hwnd) or 0)
    if length <= 0:
        return ""
    buf = ctypes.create_unicode_buffer(length + 1)
    user32.GetWindowTextW(hwnd, buf, length + 1)
    return buf.value or ""


def _win32_make_proxy(hwnd: int) -> Win32WindowProxy | None:
    if not hwnd or hwnd <= 0:
        return None
    user32 = ctypes.windll.user32
    if not user32.IsWindow(hwnd):
        return None
    title = _win32_title_for_hwnd(hwnd)
    left, top, width, height = _win32_rect_for_hwnd(hwnd)
    is_min = bool(user32.IsIconic(hwnd))
    return Win32WindowProxy(
        _hWnd=int(hwnd),
        title=title,
        left=left,
        top=top,
        width=width,
        height=height,
        isMinimized=is_min,
    )


def get_active_window_safe(gw_module: Any) -> Any:
    """Safely fetch the active window, falling back on PyGetWindow RECT/LP_RECT ctypes.ArgumentError."""
    if gw_module is not None and hasattr(gw_module, "getActiveWindow"):
        try:
            return gw_module.getActiveWindow()
        except ctypes.ArgumentError:
            pass
        except Exception:
            pass
    if os.name == "nt":
        try:
            fg = int(ctypes.windll.user32.GetForegroundWindow() or 0)
            return _win32_make_proxy(fg)
        except Exception as exc:
            raise WindowEnumerationError(f"Win32 active window lookup failed: {exc}") from exc
    return None


def list_windows_safe(gw_module: Any) -> list[Any]:
    """Safely enumerate top-level windows, falling back on PyGetWindow RECT/LP_RECT ctypes.ArgumentError."""
    if gw_module is not None and hasattr(gw_module, "getAllWindows"):
        try:
            return list(gw_module.getAllWindows() or [])
        except ctypes.ArgumentError:
            pass
    if os.name != "nt":
        return []
    try:
        from ctypes import wintypes

        user32 = ctypes.windll.user32
        windows: list[Win32WindowProxy] = []
        WNDENUMPROC = ctypes.WINFUNCTYPE(wintypes.BOOL, wintypes.HWND, wintypes.LPARAM)

        def _enum_cb(hwnd: int, _lparam: int) -> bool:
            if user32.IsWindowVisible(hwnd):
                proxy = _win32_make_proxy(int(hwnd))
                if proxy is not None:
                    windows.append(proxy)
            return True

        cb = WNDENUMPROC(_enum_cb)
        if not user32.EnumWindows(cb, 0):
            raise WindowEnumerationError("Win32 EnumWindows returned false")
        return windows
    except WindowEnumerationError:
        raise
    except Exception as exc:
        raise WindowEnumerationError(f"Win32 window enumeration failed: {exc}") from exc


def safe_window_rect(window: Any) -> tuple[int, int, int, int]:
    """Read (left, top, width, height) safely without crashing on PyGetWindow RECT/LP_RECT errors."""
    if window is None:
        return (0, 0, 0, 0)
    try:
        return (int(window.left), int(window.top), int(window.width), int(window.height))
    except ctypes.ArgumentError:
        hwnd = int(getattr(window, "_hWnd", 0) or 0)
        return _win32_rect_for_hwnd(hwnd)
    except Exception:
        hwnd = int(getattr(window, "_hWnd", 0) or 0)
        return _win32_rect_for_hwnd(hwnd)
