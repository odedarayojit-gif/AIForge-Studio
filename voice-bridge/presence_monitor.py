from __future__ import annotations

import ctypes
import os
import time
from ctypes import wintypes
from dataclasses import dataclass
from enum import Enum
from typing import Any, Callable


DEFAULT_AWAY_THRESHOLD_SECONDS = 300.0
MIN_AWAY_THRESHOLD_SECONDS = 1.0

_DESKTOP_READOBJECTS = 0x0001
_WTS_CURRENT_SERVER_HANDLE = 0
_WTS_CURRENT_SESSION = -1
_WTS_SESSION_INFO_EX = 25

# Windows WTS_INFO_CLASS.WTSSessionInfoEx SessionFlags values.
# Note: On Windows 7/8/10/11, WTS_SESSIONSTATE_LOCK is 0, WTS_SESSIONSTATE_UNLOCK is 1,
# and WTS_SESSIONSTATE_UNKNOWN is 0xFFFFFFFF.
_WTS_SESSIONSTATE_LOCK = 0x00000000
_WTS_SESSIONSTATE_UNLOCK = 0x00000001


class PresenceState(str, Enum):
    USER_PRESENT = "USER_PRESENT"
    USER_AWAY = "USER_AWAY"
    USER_LOCKED = "USER_LOCKED"
    UNKNOWN = "UNKNOWN"


@dataclass(frozen=True)
class PresenceSnapshot:
    state: PresenceState
    observed_at: float
    idle_seconds: float | None
    away_threshold_seconds: float
    session_locked: bool | None
    input_desktop_accessible: bool | None
    evidence: tuple[str, ...]

    def to_dict(self) -> dict[str, Any]:
        return {
            "state": self.state.value,
            "observedAt": self.observed_at,
            "idleSeconds": self.idle_seconds,
            "awayThresholdSeconds": self.away_threshold_seconds,
            "sessionLocked": self.session_locked,
            "inputDesktopAccessible": self.input_desktop_accessible,
            "evidence": list(self.evidence),
        }


class _LASTINPUTINFO(ctypes.Structure):
    _fields_ = [
        ("cbSize", wintypes.UINT),
        ("dwTime", wintypes.DWORD),
    ]


class _WTSINFOEX_LEVEL1_W(ctypes.Structure):
    _fields_ = [
        ("SessionId", wintypes.ULONG),
        ("SessionState", ctypes.c_int),
        ("SessionFlags", wintypes.LONG),
        ("WinStationName", wintypes.WCHAR * 33),
        ("UserName", wintypes.WCHAR * 21),
        ("DomainName", wintypes.WCHAR * 18),
        ("LogonTime", ctypes.c_int64),
        ("ConnectTime", ctypes.c_int64),
        ("DisconnectTime", ctypes.c_int64),
        ("LastInputTime", ctypes.c_int64),
        ("CurrentTime", ctypes.c_int64),
        ("IncomingBytes", wintypes.DWORD),
        ("OutgoingBytes", wintypes.DWORD),
        ("IncomingFrames", wintypes.DWORD),
        ("OutgoingFrames", wintypes.DWORD),
        ("IncomingCompressedBytes", wintypes.DWORD),
        ("OutgoingCompressedBytes", wintypes.DWORD),
    ]


class _WTSINFOEX_W(ctypes.Structure):
    _fields_ = [
        ("Level", wintypes.DWORD),
        ("Data", _WTSINFOEX_LEVEL1_W),
    ]


def _default_idle_ms_resolver() -> int | None:
    if os.name != "nt":
        return None
    try:
        user32 = ctypes.windll.user32
        kernel32 = ctypes.windll.kernel32
        info = _LASTINPUTINFO()
        info.cbSize = ctypes.sizeof(_LASTINPUTINFO)
        if not user32.GetLastInputInfo(ctypes.byref(info)):
            return None
        tick_now = int(kernel32.GetTickCount()) & 0xFFFFFFFF
        last_input_tick = int(info.dwTime) & 0xFFFFFFFF
        elapsed_ms = (tick_now - last_input_tick) & 0xFFFFFFFF
        return int(elapsed_ms)
    except Exception:
        return None


def _default_lock_state_resolver() -> bool | None:
    if os.name != "nt":
        return None
    buffer = ctypes.c_void_p()
    bytes_returned = wintypes.DWORD(0)
    wtsapi32 = None
    try:
        wtsapi32 = ctypes.windll.wtsapi32
        ok = wtsapi32.WTSQuerySessionInformationW(
            wintypes.HANDLE(_WTS_CURRENT_SERVER_HANDLE),
            wintypes.DWORD(_WTS_CURRENT_SESSION),
            _WTS_SESSION_INFO_EX,
            ctypes.byref(buffer),
            ctypes.byref(bytes_returned),
        )
        if not ok or not buffer.value:
            return None
        if bytes_returned.value < ctypes.sizeof(_WTSINFOEX_W):
            return None
        info_ex = ctypes.cast(buffer, ctypes.POINTER(_WTSINFOEX_W)).contents
        if info_ex.Level != 1:
            return None
        flags = int(info_ex.Data.SessionFlags) & 0xFFFFFFFF
        if flags == _WTS_SESSIONSTATE_LOCK:
            return True
        if flags == _WTS_SESSIONSTATE_UNLOCK:
            return False
        return None
    except Exception:
        return None
    finally:
        if wtsapi32 is not None and buffer.value:
            try:
                wtsapi32.WTSFreeMemory(buffer)
            except Exception:
                pass


def _default_input_desktop_resolver() -> bool | None:
    if os.name != "nt":
        return None
    try:
        user32 = ctypes.windll.user32
        handle = user32.OpenInputDesktop(0, False, _DESKTOP_READOBJECTS)
        if handle:
            try:
                user32.CloseDesktop(handle)
            except Exception:
                pass
            return True
        return False
    except Exception:
        return None


def normalize_away_threshold(away_threshold_seconds: float | None) -> float:
    if away_threshold_seconds is None:
        return DEFAULT_AWAY_THRESHOLD_SECONDS
    try:
        value = float(away_threshold_seconds)
    except (TypeError, ValueError):
        return DEFAULT_AWAY_THRESHOLD_SECONDS
    if value < MIN_AWAY_THRESHOLD_SECONDS:
        return MIN_AWAY_THRESHOLD_SECONDS
    return value


def detect_user_presence(
    *,
    away_threshold_seconds: float = DEFAULT_AWAY_THRESHOLD_SECONDS,
    idle_ms_resolver: Callable[[], int | None] | None = None,
    lock_state_resolver: Callable[[], bool | None] | None = None,
    input_desktop_resolver: Callable[[], bool | None] | None = None,
    now_fn: Callable[[], float] | None = None,
) -> PresenceSnapshot:
    """Safely detect user presence via OS session/input signals without focus stealing or surveillance."""
    threshold = normalize_away_threshold(away_threshold_seconds)
    observed_at = float((now_fn or time.time)())

    raw_idle_ms = (idle_ms_resolver or _default_idle_ms_resolver)()
    idle_seconds: float | None = None
    if raw_idle_ms is not None and raw_idle_ms >= 0:
        idle_seconds = round(float(raw_idle_ms) / 1000.0, 3)

    session_locked = (lock_state_resolver or _default_lock_state_resolver)()
    input_desktop_accessible = (
        input_desktop_resolver or _default_input_desktop_resolver
    )()

    evidence: list[str] = []
    if session_locked is True:
        evidence.append("wts_session_locked")
    elif session_locked is False:
        evidence.append("wts_session_unlocked")
    else:
        evidence.append("wts_session_unknown")

    if input_desktop_accessible is True:
        evidence.append("input_desktop_accessible")
    elif input_desktop_accessible is False:
        evidence.append("input_desktop_inaccessible")
    else:
        evidence.append("input_desktop_unknown")

    if idle_seconds is not None:
        evidence.append(
            "idle_at_or_above_threshold"
            if idle_seconds >= threshold
            else "idle_below_threshold"
        )
    else:
        evidence.append("idle_time_unavailable")

    if session_locked is True:
        state = PresenceState.USER_LOCKED
    elif input_desktop_accessible is False:
        # If WTS explicitly reports unlocked while OpenInputDesktop fails (e.g. UAC or
        # non-interactive service window station), treat conservatively as UNKNOWN.
        state = (
            PresenceState.UNKNOWN
            if session_locked is False
            else PresenceState.USER_LOCKED
        )
    elif idle_seconds is None or (
        session_locked is None and input_desktop_accessible is None
    ):
        state = PresenceState.UNKNOWN
    elif idle_seconds >= threshold:
        state = PresenceState.USER_AWAY
    else:
        state = PresenceState.USER_PRESENT

    return PresenceSnapshot(
        state=state,
        observed_at=observed_at,
        idle_seconds=idle_seconds,
        away_threshold_seconds=threshold,
        session_locked=session_locked,
        input_desktop_accessible=input_desktop_accessible,
        evidence=tuple(evidence),
    )


def evaluate_presence_policy(
    action_kind: str,
    snapshot: PresenceSnapshot | None = None,
    *,
    away_threshold_seconds: float = DEFAULT_AWAY_THRESHOLD_SECONDS,
) -> dict[str, Any]:
    """Evaluate foreground/background execution policy from current user presence."""
    snap = snapshot or detect_user_presence(
        away_threshold_seconds=away_threshold_seconds
    )
    kind = str(action_kind or "").strip().lower()

    if snap.state == PresenceState.USER_LOCKED:
        if kind in {"desktop_gui", "browser_focus_tab"}:
            return {
                "allowed": False,
                "status": "user_locked_desktop_unavailable",
                "message": "Workstation is locked; interactive desktop actions are paused while preserving leases and checkpoints.",
                "presence": snap.to_dict(),
            }

    if snap.state == PresenceState.USER_AWAY:
        if kind == "browser_focus_tab":
            return {
                "allowed": False,
                "status": "focus_steal_disallowed_when_away",
                "message": "User is away; background browser tasks must operate on inactive task-owned tabs without stealing focus.",
                "presence": snap.to_dict(),
            }

    if snap.state == PresenceState.UNKNOWN:
        if kind in {"desktop_gui", "browser_focus_tab"}:
            return {
                "allowed": False,
                "status": "presence_unknown_desktop_action_blocked",
                "message": "User presence could not be verified; interactive desktop action blocked conservatively.",
                "presence": snap.to_dict(),
            }

    return {
        "allowed": True,
        "status": "allowed",
        "message": "Action permitted under current presence policy.",
        "presence": snap.to_dict(),
    }
