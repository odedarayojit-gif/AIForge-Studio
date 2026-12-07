"""Safe, non-destructive live Windows validation & driver comparison harness (NO Antigravity).

Executes ONLY inside an authentic logged-in WinSta0\\Default user session.
When run from an isolated sandbox desktop (e.g. WinSta0\\exebox-*) or Session 0,
fails closed immediately via desktop_apps.check_interactive_desktop_access() without
bypassing Windows security boundaries or switching sessions.

Usage inside WinSta0\\Default interactive terminal:
    .\\voice-bridge\\.venv\\Scripts\\python.exe voice-bridge\\live_ufo_validation.py --all
"""

from __future__ import annotations

import argparse
import ctypes
import json
import os
import re
import subprocess
import sys
import tempfile
import time
import tracemalloc
from pathlib import Path
from typing import Any, Callable

try:
    import psutil  # type: ignore
except Exception:
    psutil = None  # type: ignore

VOICE_BRIDGE_DIR = Path(__file__).resolve().parent
if str(VOICE_BRIDGE_DIR) not in sys.path:
    sys.path.insert(0, str(VOICE_BRIDGE_DIR))

import desktop_apps
from agent_desktop_driver import AgentDesktopDriver
from autonomous_engineering_delegation import ResourceOwnershipRegistry, UniversalUIController
from microsoft_ufo_adapter import (
    CapabilityRouter,
    DRIVER_AGENT_DESKTOP,
    DRIVER_UFO_COM,
    DRIVER_UFO_HYBRID,
    MicrosoftUFOAdapter,
)

_EDITOR_ROLES = frozenset({"textfield", "document", "edit", "textarea", "textbox"})
_SNAPSHOT_REF_RE = re.compile(r"^@([A-Za-z0-9_-]+):e(\d+)$")
_INACTIVE_ELEMENT_STATES = frozenset({
    "disabled",
    "unavailable",
    "hidden",
    "offscreen",
    "invisible",
    "collapsed",
    "readonly",
    "read-only",
})
MANDATORY_LIVE_SCENARIOS = ("notepad", "explorer", "multi_window_and_restart_recovery")


def _measure_process_snapshot() -> dict[str, Any]:
    rss_mb: float | None = None
    if psutil is not None:
        try:
            raw_rss = int(psutil.Process(os.getpid()).memory_info().rss)
            if raw_rss > 0:
                rss_mb = round(raw_rss / (1024.0 * 1024.0), 2)
        except Exception:
            rss_mb = None
    elif os.name == "nt":
        try:
            class _PMC(ctypes.Structure):
                _fields_ = [
                    ("cb", ctypes.c_uint32),
                    ("PageFaultCount", ctypes.c_uint32),
                    ("PeakWorkingSetSize", ctypes.c_size_t),
                    ("WorkingSetSize", ctypes.c_size_t),
                    ("QuotaPeakPagedPoolUsage", ctypes.c_size_t),
                    ("QuotaPagedPoolUsage", ctypes.c_size_t),
                    ("QuotaPeakNonPagedPoolUsage", ctypes.c_size_t),
                    ("QuotaNonPagedPoolUsage", ctypes.c_size_t),
                    ("PagefileUsage", ctypes.c_size_t),
                    ("PeakPagefileUsage", ctypes.c_size_t),
                ]
            pmc = _PMC()
            pmc.cb = ctypes.sizeof(_PMC)
            handle = ctypes.windll.kernel32.GetCurrentProcess()
            if ctypes.windll.psapi.GetProcessMemoryInfo(handle, ctypes.byref(pmc), pmc.cb) and pmc.WorkingSetSize > 0:
                rss_mb = round(pmc.WorkingSetSize / (1024.0 * 1024.0), 2)
        except Exception:
            rss_mb = None
    return {
        "rss_mb": rss_mb,
        "rss_status": "available" if rss_mb is not None else "unavailable",
        "cpu_time_s": round(time.process_time(), 4),
    }


_WIN32_W_HWND_RE = re.compile(r"^w-(\d+)$")
_HWND_PREFIX_RE = re.compile(r"^hwnd:(\d+)$")


def _default_is_live_hwnd(hwnd: int) -> bool:
    if hwnd <= 0:
        return False
    if os.name != "nt":
        return True
    try:
        return bool(ctypes.windll.user32.IsWindow(int(hwnd)))
    except Exception:
        return False


def _parse_candidate_hwnd(win: dict[str, Any]) -> int | None:
    """Parse OS HWND from AgentDesktop 'w-<hwnd>' / 'hwnd:<n>' / integer fields; reject synthetic IDs."""
    raw_hwnd = win.get("hwnd")
    if isinstance(raw_hwnd, int) and not isinstance(raw_hwnd, bool) and raw_hwnd > 0:
        return int(raw_hwnd)
    raw_id = win.get("id")
    if isinstance(raw_id, int) and not isinstance(raw_id, bool) and raw_id > 0:
        return int(raw_id)
    if isinstance(raw_id, str):
        token = raw_id.strip()
        for pat in (_WIN32_W_HWND_RE, _HWND_PREFIX_RE):
            m = pat.match(token)
            if m and int(m.group(1)) > 0:
                return int(m.group(1))
        if token.isdigit() and int(token) > 0:
            return int(token)
    return None


def _verify_hwnd_ownership(
    win: dict[str, Any],
    *,
    launched_pid: int,
    temp_filename: str = "",
    pid_resolver: Callable[[int], int | None] | None = None,
    window_validator: Callable[[int], bool] | None = None,
    image_resolver: Callable[[int], str | None] | None = None,
) -> tuple[int | None, int | None, str]:
    """Corroborate candidate HWND against live OS window + owning PID; never trust title alone."""
    candidate_hwnd = _parse_candidate_hwnd(win)
    if candidate_hwnd is None:
        return None, None, "missing_or_synthetic_hwnd"

    is_valid_win = window_validator or _default_is_live_hwnd
    if not is_valid_win(candidate_hwnd):
        return None, None, "invalid_or_closed_hwnd"

    resolve_pid = pid_resolver or desktop_apps._window_pid
    live_pid = resolve_pid(candidate_hwnd) if resolve_pid is not None else win.get("pid")
    if live_pid is None or isinstance(live_pid, bool) or int(live_pid) <= 0:
        return None, None, "unverified_hwnd_owner"
    live_pid_int = int(live_pid)

    reported_pid = win.get("pid")
    if reported_pid is not None and not isinstance(reported_pid, bool) and int(reported_pid) != live_pid_int:
        return None, None, "pid_hwnd_mismatch"

    if launched_pid > 0 and live_pid_int != int(launched_pid):
        # Single-instance Windows 11 Notepad may host a tab in an existing notepad.exe process:
        # allow only when BOTH executable image is notepad.exe AND title carries the unique temp filename/stem.
        resolve_img = image_resolver or desktop_apps._pid_image_name
        img = str(resolve_img(live_pid_int) or "").strip() if resolve_img is not None else ""
        img_base = os.path.basename(os.path.normcase(img))
        title_cf = str(win.get("title") or "").casefold()
        file_match = bool(
            temp_filename
            and (temp_filename.casefold() in title_cf or Path(temp_filename).stem.casefold() in title_cf)
        )
        if not (img_base == "notepad.exe" and file_match):
            return None, None, "pid_mismatch"

    return candidate_hwnd, live_pid_int, "hwnd_pid_verified"


def _select_notepad_target_window(
    windows: list[dict[str, Any]],
    *,
    launched_pid: int,
    temp_filename: str,
    pid_resolver: Callable[[int], int | None] | None = None,
    window_validator: Callable[[int], bool] | None = None,
    image_resolver: Callable[[int], str | None] | None = None,
) -> dict[str, Any] | None:
    """Confirm target window ownership by corroborated HWND + owning PID before UI interaction."""
    file_name_cf = temp_filename.casefold()
    file_stem_cf = Path(temp_filename).stem.casefold()
    candidates: list[tuple[int, dict[str, Any]]] = []
    for win in windows:
        if not isinstance(win, dict):
            continue
        hwnd, verified_pid, status = _verify_hwnd_ownership(
            win,
            launched_pid=launched_pid,
            temp_filename=temp_filename,
            pid_resolver=pid_resolver,
            window_validator=window_validator,
            image_resolver=image_resolver,
        )
        if hwnd is None or verified_pid is None:
            continue
        title_cf = str(win.get("title") or "").casefold()
        title_match = bool(file_name_cf and (file_name_cf in title_cf or file_stem_cf in title_cf))
        score = 3 if (int(verified_pid) == int(launched_pid) and title_match) else (2 if title_match else 1)
        if score == 1 and ".txt" in title_cf and "untitled" not in title_cf:
            continue
        candidates.append((score, {**win, "_verified_hwnd": hwnd, "_verified_pid": verified_pid, "_ownership_status": status}))
    if not candidates:
        return None
    candidates.sort(key=lambda pair: pair[0], reverse=True)
    return candidates[0][1]


def _revalidate_notepad_window_ownership(
    driver: AgentDesktopDriver,
    *,
    win_id: str,
    expected_hwnd: int | None,
    expected_pid: int | None,
    launched_pid: int,
    temp_filename: str,
    pid_resolver: Callable[[int], int | None] | None = None,
    window_validator: Callable[[int], bool] | None = None,
    image_resolver: Callable[[int], str | None] | None = None,
) -> dict[str, Any]:
    """Revalidate HWND and PID ownership immediately prior to saving."""
    if not expected_hwnd or not expected_pid:
        return {"ok": False, "stage": "save_requires_verified_hwnd", "reason": "missing_verified_hwnd_or_pid"}
    wins = driver.list_windows(app="notepad")
    if not wins.get("ok") or not wins.get("windows"):
        return {"ok": False, "stage": "stale_window_identity_before_save", "reason": "window_listing_empty"}
    matched = None
    for w in wins["windows"]:
        if isinstance(w, dict) and str(w.get("id") or "") == str(win_id):
            matched = w
            break
    if matched is None:
        return {
            "ok": False,
            "stage": "stale_window_identity_before_save",
            "reason": "target_window_id_disappeared",
            "win_id": win_id,
        }
    live_hwnd, live_pid, status = _verify_hwnd_ownership(
        matched,
        launched_pid=launched_pid,
        temp_filename=temp_filename,
        pid_resolver=pid_resolver,
        window_validator=window_validator,
        image_resolver=image_resolver,
    )
    if live_hwnd is None or live_pid is None or int(live_hwnd) != int(expected_hwnd) or int(live_pid) != int(expected_pid):
        return {
            "ok": False,
            "stage": "stale_window_identity_before_save",
            "reason": status if live_hwnd is None else "hwnd_or_pid_changed",
            "expected_hwnd": expected_hwnd,
            "live_hwnd": live_hwnd,
            "expected_pid": expected_pid,
            "live_pid": live_pid,
        }
    return {"ok": True, "hwnd": live_hwnd, "pid": live_pid, "window": matched}


def _find_semantic_menu_item(snap: dict[str, Any], *, target_kind: str) -> dict[str, Any] | None:
    """Find enabled semantic File/Save UIA control scoped to current snapshot."""
    snap_id = str(snap.get("snapshot_id") or "").strip() or None
    elements = list(snap.get("elements") or [])
    raw_nodes = _collect_tree_nodes(snap.get("raw_tree")) if snap.get("raw_tree") else []
    for el in elements + raw_nodes:
        if not isinstance(el, dict):
            continue
        if not _is_editor_control_visible_and_enabled(el, expected_snapshot_id=snap_id):
            continue
        role = str(el.get("role") or "").strip().casefold()
        if role not in ("button", "menuitem", "menubutton"):
            continue
        name = str(el.get("name") or "").strip().casefold()
        actions = {str(a).strip().casefold() for a in (el.get("available_actions") or [])}
        if not (actions & {"click", "invoke", "press", "expand"}):
            continue
        if target_kind == "save":
            if (name == "save" or name.startswith("save\t") or name == "save file") and "save as" not in name and "save all" not in name:
                return el
        elif target_kind == "file":
            if name == "file" or name.startswith("file "):
                return el
    return None


def _classify_save_error_category(res: dict[str, Any], *, default_category: str = "accessibility_operation_failed") -> str:
    """Map AgentDesktop action failures to distinct diagnostic categories without flattening."""
    code = str(res.get("error_code") or "").strip().upper()
    status = str(res.get("status") or "").strip().casefold()
    msg = str(res.get("message") or "").strip().casefold()
    if code in ("STALE_REF", "SNAPSHOT_NOT_FOUND") or status == "stale_ref":
        return "stale_reference"
    if code == "ACTION_NOT_SUPPORTED" or status == "action_not_supported":
        return "action_not_supported"
    if code in ("POLICY_DENIED", "PERM_DENIED") or status == "user_intervention_required":
        return "policy_denied"
    if code == "ELEMENT_NOT_FOUND" or status == "control_not_found":
        return "menu_element_not_found"
    if "save dialog" in msg or status == "save_dialog_not_found":
        return "save_dialog_not_found"
    return default_category


def _save_failure_payload(
    *,
    stage: str,
    failure_category: str,
    action_result: dict[str, Any] | None = None,
    menu_element: dict[str, Any] | None = None,
    extra: dict[str, Any] | None = None,
) -> dict[str, Any]:
    res = dict(action_result or {})
    out: dict[str, Any] = {
        "ok": False,
        "stage": stage,
        "failure_category": failure_category,
        "error_code": res.get("error_code"),
        "agent_desktop_status": res.get("status"),
        "message": res.get("message"),
        "details": res.get("details"),
    }
    if menu_element is not None:
        out["menu_element"] = {
            "ref_id": menu_element.get("ref_id"),
            "role": menu_element.get("role"),
            "name": menu_element.get("name"),
            "available_actions": list(menu_element.get("available_actions") or []),
            "bounds": menu_element.get("bounds"),
        }
    if extra:
        out.update(extra)
    if action_result is not None:
        out["detail"] = action_result
    return out


def _perform_semantic_notepad_save(
    driver: AgentDesktopDriver,
    *,
    win_id: str,
    initial_snapshot: dict[str, Any] | None,
) -> dict[str, Any]:
    """Attempt semantic UIA Save / File->Save via AgentDesktop click_ref/expand_ref cleanly."""
    snap = initial_snapshot if (isinstance(initial_snapshot, dict) and initial_snapshot.get("ok")) else driver.snapshot(app="notepad", window_id=win_id)
    if not isinstance(snap, dict) or not snap.get("ok"):
        return _save_failure_payload(
            stage="save_semantic_action_unavailable",
            failure_category="accessibility_operation_failed",
            action_result=snap if isinstance(snap, dict) else {"message": "Snapshot unavailable before save."},
        )

    save_ctrl = _find_semantic_menu_item(snap, target_kind="save")
    if save_ctrl is None:
        file_ctrl = _find_semantic_menu_item(snap, target_kind="file")
        if file_ctrl is None:
            return _save_failure_payload(
                stage="menu_element_not_found",
                failure_category="menu_element_not_found",
                action_result={"message": "Neither Save nor File UIA menu element found in Notepad snapshot."},
                extra={"elements_inspected": len(snap.get("elements") or [])},
            )
        file_actions = {str(a).strip().casefold() for a in (file_ctrl.get("available_actions") or [])}
        use_expand_first = "expand" in file_actions and not (file_actions & {"click", "invoke", "press"})
        if use_expand_first:
            opened = driver.expand_ref(str(file_ctrl["ref_id"]), app="notepad", window_id=win_id)
        else:
            opened = driver.click_ref(str(file_ctrl["ref_id"]), app="notepad", window_id=win_id)
            if not opened.get("ok") and "expand" in file_actions and str(opened.get("error_code") or "").upper() == "ACTION_NOT_SUPPORTED":
                opened = driver.expand_ref(str(file_ctrl["ref_id"]), app="notepad", window_id=win_id)

        if not opened.get("ok"):
            cat = _classify_save_error_category(opened)
            return _save_failure_payload(
                stage=cat,
                failure_category=cat,
                action_result=opened,
                menu_element=file_ctrl,
                extra={"step": "open_file_menu"},
            )

        menu_snap = opened.get("fresh_snapshot")
        if isinstance(menu_snap, dict) and menu_snap.get("ok"):
            save_ctrl = _find_semantic_menu_item(menu_snap, target_kind="save")
        if save_ctrl is None:
            menu_popup_snap = driver.snapshot(app="notepad", window_id=win_id, surface="menu")
            if isinstance(menu_popup_snap, dict) and menu_popup_snap.get("ok"):
                save_ctrl = _find_semantic_menu_item(menu_popup_snap, target_kind="save")
        if save_ctrl is None:
            win_snap_retry = driver.snapshot(app="notepad", window_id=win_id)
            if isinstance(win_snap_retry, dict) and win_snap_retry.get("ok"):
                save_ctrl = _find_semantic_menu_item(win_snap_retry, target_kind="save")
        if save_ctrl is None:
            return _save_failure_payload(
                stage="menu_element_not_found",
                failure_category="menu_element_not_found",
                action_result={"message": "Save menu item not exposed after opening File menu."},
                menu_element=file_ctrl,
            )

    clicked = driver.click_ref(str(save_ctrl["ref_id"]), app="notepad", window_id=win_id)
    if not clicked.get("ok"):
        cat = _classify_save_error_category(clicked)
        return _save_failure_payload(
            stage=cat,
            failure_category=cat,
            action_result=clicked,
            menu_element=save_ctrl,
            extra={"step": "invoke_save_item"},
        )
    # Detect unexpected Save As dialog if triggered instead of direct temp file save
    post_snap = clicked.get("fresh_snapshot")
    if isinstance(post_snap, dict) and post_snap.get("ok"):
        for el in (post_snap.get("elements") or []):
            if isinstance(el, dict) and str(el.get("role") or "").casefold() == "dialog":
                dname = str(el.get("name") or "").casefold()
                if "save" in dname:
                    return _save_failure_payload(
                        stage="save_dialog_not_found",
                        failure_category="save_dialog_not_found",
                        action_result={"message": f"Unexpected Save modal dialog '{el.get('name')}' requires interactive file selection rather than direct temp-file save."},
                        menu_element=save_ctrl,
                    )
    return {"ok": True, "method": "semantic_uia_save", "ref_id": str(save_ctrl["ref_id"])}


def _is_editor_control_visible_and_enabled(node: dict[str, Any], *, expected_snapshot_id: str | None = None) -> bool:
    if not isinstance(node, dict):
        return False
    ref_id = str(node.get("ref_id") or "").strip()
    m = _SNAPSHOT_REF_RE.match(ref_id)
    if not m:
        return False
    if expected_snapshot_id and m.group(1) != str(expected_snapshot_id).strip():
        return False
    if node.get("enabled") is False or node.get("visible") is False or node.get("is_password") is True:
        return False
    states = {str(s).strip().casefold() for s in (node.get("states") or []) if s is not None}
    if states & _INACTIVE_ELEMENT_STATES:
        return False
    bounds = node.get("bounds")
    if isinstance(bounds, dict):
        w = bounds.get("width")
        h = bounds.get("height")
        if (isinstance(w, (int, float)) and w <= 0) or (isinstance(h, (int, float)) and h <= 0):
            return False
    return True


def _collect_tree_nodes(node: Any) -> list[dict[str, Any]]:
    collected: list[dict[str, Any]] = []

    def _walk(cur: Any) -> None:
        if isinstance(cur, dict):
            collected.append(cur)
            for ch in (cur.get("children") or []):
                _walk(ch)
        elif isinstance(cur, list):
            for item in cur:
                _walk(item)

    _walk(node)
    return collected


def _score_editor_candidate(el: dict[str, Any]) -> tuple[int, int]:
    role = str(el.get("role") or "").strip().casefold()
    name = str(el.get("name") or "").strip().casefold()
    actions = {str(a).strip().casefold() for a in (el.get("available_actions") or [])}
    score = 0
    if role == "textfield":
        score += 20
    elif role in ("edit", "document", "textarea", "textbox"):
        score += 15
    if actions & {"typetext", "setvalue", "type"}:
        score += 10
    if any(tok in name for tok in ("text editor", "editor", "document", "richedit", "text")):
        score += 5
    if any(tok in name for tok in ("find", "replace", "search", "font size")):
        score -= 15
    bounds = el.get("bounds") if isinstance(el.get("bounds"), dict) else {}
    area = max(0, int(bounds.get("width", 0) or 0)) * max(0, int(bounds.get("height", 0) or 0))
    return (score, area)


def _select_notepad_editor_control(
    snap: dict[str, Any],
    *,
    driver: AgentDesktopDriver | None = None,
    app: str = "notepad",
    window_id: str = "",
) -> dict[str, Any]:
    """Identify the active, visible, enabled editor ref from UIA snapshot/tree evidence."""
    snap_id = str(snap.get("snapshot_id") or "").strip() or None
    elements = list(snap.get("elements") or [])
    raw_nodes = _collect_tree_nodes(snap.get("raw_tree")) if snap.get("raw_tree") else []

    all_nodes: list[dict[str, Any]] = []
    seen_refs: set[str] = set()
    seen_roles: set[str] = set()
    for node in elements + raw_nodes:
        if not isinstance(node, dict):
            continue
        r = str(node.get("role") or "").strip().casefold()
        if r:
            seen_roles.add(r)
        ref = str(node.get("ref_id") or "").strip()
        key = ref or f"anon:{id(node)}"
        if key not in seen_refs:
            seen_refs.add(key)
            all_nodes.append(node)

    if driver is not None:
        has_valid_candidate = any(
            str(n.get("role") or "").strip().casefold() in _EDITOR_ROLES
            and _is_editor_control_visible_and_enabled(n, expected_snapshot_id=snap_id)
            for n in all_nodes
        )
        if not has_valid_candidate:
            for query_role in ("textfield", "document"):
                found = driver.find_elements(app=app, window_id=window_id or None, role=query_role)
                if found.get("ok") and found.get("matches"):
                    find_snap_id = str(found.get("snapshot_id") or "").strip() or snap_id
                    for match in found["matches"]:
                        if isinstance(match, dict):
                            m_role = str(match.get("role") or "").strip().casefold()
                            if m_role:
                                seen_roles.add(m_role)
                            if _is_editor_control_visible_and_enabled(match, expected_snapshot_id=find_snap_id):
                                return {
                                    "ok": True,
                                    "element": match,
                                    "ref_id": str(match["ref_id"]),
                                    "snapshot_id": find_snap_id,
                                    "source": f"find_elements:{query_role}",
                                    "candidate_count": len(found["matches"]),
                                }

    candidates = [
        n
        for n in all_nodes
        if str(n.get("role") or "").strip().casefold() in _EDITOR_ROLES
        and _is_editor_control_visible_and_enabled(n, expected_snapshot_id=snap_id)
    ]
    if not candidates:
        return {
            "ok": False,
            "stage": "find_editor",
            "elements_count": len(elements),
            "inspected_roles": sorted(seen_roles),
            "snapshot_id": snap_id,
        }

    candidates.sort(key=_score_editor_candidate, reverse=True)
    chosen = candidates[0]
    return {
        "ok": True,
        "element": chosen,
        "ref_id": str(chosen["ref_id"]),
        "snapshot_id": snap_id,
        "source": "snapshot",
        "candidate_count": len(candidates),
    }


def _run_notepad_validation(
    driver: AgentDesktopDriver,
    temp_dir: Path,
    *,
    save_fn: Callable[[dict[str, Any], Path], dict[str, Any]] | None = None,
    pid_resolver: Callable[[int], int | None] | None = None,
    window_validator: Callable[[int], bool] | None = None,
    image_resolver: Callable[[int], str | None] | None = None,
    launcher: Callable[[list[str]], Any] | None = None,
    sleep_fn: Callable[[float], None] = time.sleep,
) -> dict[str, Any]:
    target_file = temp_dir / f"aiforge_live_notepad_{int(time.time_ns())}_{os.getpid()}.txt"
    if target_file.resolve().parent != temp_dir.resolve():
        return {"status": "LIVE_FAIL", "stage": "temp_file_isolation", "message": "Refused non-temporary file path."}

    payload = f"AIForge Microsoft UFO Live Validation {int(time.time_ns())}"
    target_file.write_text("", encoding="utf-8")
    t0 = time.perf_counter()
    proc = (launcher or subprocess.Popen)(["notepad.exe", str(target_file)])
    launched_pid = int(getattr(proc, "pid", 0) or 0)
    try:
        sleep_fn(1.2)
        wins = driver.list_windows(app="notepad")
        win_ms = round((time.perf_counter() - t0) * 1000.0, 2)
        if not wins.get("ok") or not wins.get("windows"):
            return {"status": "LIVE_FAIL", "stage": "list_windows", "win_ms": win_ms, "detail": wins}

        target_win = _select_notepad_target_window(
            list(wins["windows"]),
            launched_pid=launched_pid,
            temp_filename=target_file.name,
            pid_resolver=pid_resolver,
            window_validator=window_validator,
            image_resolver=image_resolver,
        )
        if target_win is None:
            return {
                "status": "LIVE_FAIL",
                "stage": "save_requires_verified_hwnd",
                "win_ms": win_ms,
                "launched_pid": launched_pid or None,
                "message": "Could not confirm corroborated Notepad HWND + PID window ownership.",
            }

        win_id = str(target_win.get("id") or f"w-{target_win['_verified_hwnd']}")
        verified_hwnd = int(target_win["_verified_hwnd"])
        verified_pid = int(target_win["_verified_pid"])

        t_snap0 = time.perf_counter()
        snap = driver.snapshot(app="notepad", window_id=win_id)
        snap_ms = round((time.perf_counter() - t_snap0) * 1000.0, 2)
        if not snap.get("ok"):
            return {"status": "LIVE_FAIL", "stage": "snapshot", "win_ms": win_ms, "snap_ms": snap_ms, "detail": snap}

        picked = _select_notepad_editor_control(snap, driver=driver, app="notepad", window_id=win_id)
        if not picked.get("ok"):
            # Retry once with full unpruned deep snapshot in case compact/depth=8 clipped Windows 11 RichEditD2DPT
            deep_snap = driver.snapshot(app="notepad", window_id=win_id, interactive_only=False, compact=False, max_depth=16)
            if deep_snap.get("ok"):
                snap = deep_snap
                picked = _select_notepad_editor_control(snap, driver=driver, app="notepad", window_id=win_id)

        if not picked.get("ok"):
            return {
                "status": "LIVE_FAIL",
                "stage": "find_editor",
                "win_ms": win_ms,
                "snap_ms": snap_ms,
                "elements": picked.get("elements_count", len(snap.get("elements") or [])),
                "inspected_roles": picked.get("inspected_roles", []),
                "hwnd": verified_hwnd,
                "pid": verified_pid,
            }

        ref_id = str(picked["ref_id"])
        chosen_el = dict(picked["element"])
        available_actions = [str(a) for a in (chosen_el.get("available_actions") or [])]
        actions_cf = {a.strip().casefold() for a in available_actions}

        # Use semantic ValuePattern.SetValue first when supported; never bypass actionability policy or force --headed.
        t_act0 = time.perf_counter()
        text_method = ""
        text_res: dict[str, Any]
        if "setvalue" in actions_cf or not actions_cf:
            text_method = "semantic_set_value"
            text_res = driver.set_value_ref(ref_id, payload, app="notepad", window_id=win_id)
            if not text_res.get("ok") and "typetext" in actions_cf:
                text_method = "semantic_type_text"
                text_res = driver.type_ref(ref_id, payload, app="notepad", window_id=win_id)
        elif "typetext" in actions_cf:
            text_method = "semantic_type_text"
            text_res = driver.type_ref(ref_id, payload, app="notepad", window_id=win_id)
        else:
            # Fail closed: preserve accurate POLICY_DENIED / ActionNotSupported when control exposes neither SetValue nor TypeText.
            text_method = "fail_closed_actionability_check"
            text_res = driver.type_ref(ref_id, payload, app="notepad", window_id=win_id)
        act_ms = round((time.perf_counter() - t_act0) * 1000.0, 2)

        if not text_res.get("ok"):
            return {
                "status": "LIVE_FAIL",
                "stage": "text_entry_policy_or_capability",
                "ref_id": ref_id,
                "hwnd": verified_hwnd,
                "pid": verified_pid,
                "editor_role": str(chosen_el.get("role") or ""),
                "editor_name": str(chosen_el.get("name") or ""),
                "available_actions": available_actions,
                "attempted_method": text_method,
                "error_code": text_res.get("error_code"),
                "limitation": (
                    "Element exposes no writable semantic ValuePattern.SetValue or headless TypeText capability; "
                    "fail-closed focus fallback policy retained without SendInput/pyautogui bypass."
                ),
                "detail": text_res,
            }

        # Revalidate PID and HWND ownership immediately before Save (blocks stale/restarted/synthetic identities).
        recheck = _revalidate_notepad_window_ownership(
            driver,
            win_id=win_id,
            expected_hwnd=verified_hwnd,
            expected_pid=verified_pid,
            launched_pid=launched_pid,
            temp_filename=target_file.name,
            pid_resolver=pid_resolver,
            window_validator=window_validator,
            image_resolver=image_resolver,
        )
        if not recheck.get("ok"):
            return {
                "status": "LIVE_FAIL",
                "stage": str(recheck.get("stage") or "stale_window_identity_before_save"),
                "hwnd": verified_hwnd,
                "pid": verified_pid,
                "win_id": win_id,
                "detail": recheck,
            }

        if save_fn is not None:
            save_res = dict(save_fn(target_win, target_file) or {})
        else:
            save_res = _perform_semantic_notepad_save(
                driver,
                win_id=win_id,
                initial_snapshot=text_res.get("fresh_snapshot"),
            )
        if not save_res.get("ok"):
            return {
                "status": "LIVE_FAIL",
                "stage": str(save_res.get("stage") or "save_temp_file"),
                "failure_category": save_res.get("failure_category"),
                "error_code": save_res.get("error_code"),
                "message": save_res.get("message"),
                "hwnd": verified_hwnd,
                "pid": verified_pid,
                "win_id": win_id,
                "temp_file": str(target_file),
                "detail": save_res,
            }

        saved_text = ""
        for _ in range(5):
            sleep_fn(0.25)
            saved_text = target_file.read_text(encoding="utf-8", errors="replace")
            if payload in saved_text:
                break
        if payload not in saved_text:
            return {
                "status": "LIVE_FAIL",
                "stage": "verify_saved_file",
                "failure_category": "saved_file_readback_mismatch",
                "temp_file": str(target_file),
                "observed_length": len(saved_text),
                "message": "Saved file contents did not match typed temporary payload.",
            }

        return {
            "status": "LIVE_PASS",
            "window_discovery_ms": win_ms,
            "uia_snapshot_ms": snap_ms,
            "type_action_ms": act_ms,
            "text_method": text_method,
            "hwnd": verified_hwnd,
            "pid": verified_pid,
            "editor_role": str(chosen_el.get("role") or ""),
            "available_actions": available_actions,
            "editor_source": picked.get("source"),
            "typed_verified": True,
            "saved_verified": True,
            "temp_file": str(target_file),
        }
    finally:
        try:
            proc.terminate()
            proc.wait(timeout=3)
        except Exception:
            pass


def _run_explorer_validation(
    driver: AgentDesktopDriver,
    ufo: MicrosoftUFOAdapter,
    temp_dir: Path,
    *,
    enumerator: Callable[[str], Any] | None = None,
    launcher: Callable[[list[str]], Any] | None = None,
    sleep_fn: Callable[[float], None] = time.sleep,
) -> dict[str, Any]:
    wins_before = driver.list_windows(app="explorer")
    com_before = ufo.execute_com_operation(application="explorer.exe", operation="read_explorer_path")

    proc = (launcher or subprocess.Popen)(["explorer.exe", str(temp_dir)])
    try:
        # Poll post-launch so newly opened Explorer window exists before UIA enumeration.
        wins_after: dict[str, Any] = {"ok": False, "windows": []}
        t0 = time.perf_counter()
        for _ in range(5):
            sleep_fn(0.5)
            wins_after = driver.list_windows(app="explorer")
            if wins_after.get("ok") and wins_after.get("windows"):
                break
        win_ms = round((time.perf_counter() - t0) * 1000.0, 2)

        com_after = ufo.execute_com_operation(application="explorer.exe", operation="read_explorer_path")

        # Correlate actual explorer.exe PIDs + unfiltered UIA windows for precise diagnosis when filtered returns 0.
        raw_proc_info = (enumerator or desktop_apps.enumerate_processes_and_windows_parallel)("explorer.exe")
        norm_proc = _normalize_enumerated_processes(raw_proc_info)
        explorer_pids = {int(p["pid"]) for p in norm_proc.get("processes", [])} if norm_proc.get("ok") else set()
        explorer_hwnds = [h for p in norm_proc.get("processes", []) for h in p.get("hwnds", ())] if norm_proc.get("ok") else []

        uia_list = list(wins_after.get("windows") or []) if wins_after.get("ok") else []
        unfiltered_explorer_windows: list[dict[str, Any]] = []
        if not uia_list:
            all_wins = driver.list_windows()
            for w in (all_wins.get("windows") or []) if all_wins.get("ok") else []:
                if not isinstance(w, dict):
                    continue
                w_pid = w.get("pid")
                w_app = str(w.get("app") or "").casefold()
                w_title = str(w.get("title") or "").casefold()
                if (w_pid in explorer_pids) or ("explorer" in w_app) or (temp_dir.name.casefold() in w_title):
                    unfiltered_explorer_windows.append(w)

        uia_ok = bool(wins_after.get("ok") and uia_list)
        com_ok = bool(com_after.get("ok"))
        uia_status = "LIVE_PASS" if uia_ok else "LIVE_FAIL"
        com_status = "LIVE_PASS" if com_ok else "LIVE_FAIL"
        overall = "LIVE_PASS" if (uia_ok and com_ok) else ("PARTIAL_PASS" if (uia_ok or com_ok) else "LIVE_FAIL")
        return {
            "status": overall,
            "uia_status": uia_status,
            "com_status": com_status,
            "window_discovery_ms": win_ms,
            "uia_windows_before": len(wins_before.get("windows") or []) if wins_before.get("ok") else 0,
            "uia_windows": len(uia_list),
            "uia_windows_detail": [
                {"id": w.get("id"), "pid": w.get("pid"), "app": w.get("app"), "title": w.get("title")}
                for w in uia_list[:5]
                if isinstance(w, dict)
            ],
            "unfiltered_uia_explorer_matches": len(unfiltered_explorer_windows),
            "explorer_pids": sorted(explorer_pids),
            "win32_explorer_hwnds": explorer_hwnds,
            "shell_com_before": com_before.get("status"),
            "shell_com_after": com_after,
            "temp_dir": str(temp_dir),
        }
    finally:
        try:
            proc.terminate()
            proc.wait(timeout=2)
        except Exception:
            pass


def _normalize_enumerated_processes(
    raw_result: Any,
    *,
    window_pid_resolver: Callable[[int], int | None] | None = None,
) -> dict[str, Any]:
    """Normalize (procs, wins, elapsed_ms) tuples or dicts fail-closed for live checks."""
    if isinstance(raw_result, dict):
        if raw_result.get("ok") is False:
            return {
                "ok": False,
                "status": str(raw_result.get("status") or raw_result.get("error") or "enumeration_failed"),
                "processes": [],
                "windows": [],
            }
        raw_procs = raw_result.get("processes")
        raw_wins = raw_result.get("windows", [])
        if not isinstance(raw_procs, list):
            return {
                "ok": False,
                "status": "malformed_processes_field",
                "processes": [],
                "windows": [],
            }
        if not isinstance(raw_wins, list):
            return {
                "ok": False,
                "status": "malformed_windows_field",
                "processes": [],
                "windows": [],
            }
        elapsed_ms = float(raw_result.get("elapsed_ms") or 0.0)
    elif isinstance(raw_result, tuple):
        if len(raw_result) not in (2, 3):
            return {
                "ok": False,
                "status": "unexpected_tuple_shape",
                "processes": [],
                "windows": [],
            }
        first = raw_result[0]
        if first is False or first is None:
            return {
                "ok": False,
                "status": "unsuccessful_enumeration_tuple",
                "processes": [],
                "windows": [],
            }
        if not isinstance(first, list):
            return {
                "ok": False,
                "status": "malformed_tuple_processes",
                "processes": [],
                "windows": [],
            }
        raw_procs = first
        raw_wins = raw_result[1]
        if not isinstance(raw_wins, list):
            return {
                "ok": False,
                "status": "malformed_tuple_windows",
                "processes": [],
                "windows": [],
            }
        if len(raw_result) == 3:
            raw_elapsed = raw_result[2]
            if isinstance(raw_elapsed, bool) or not isinstance(raw_elapsed, (int, float)):
                return {
                    "ok": False,
                    "status": "malformed_tuple_elapsed",
                    "processes": [],
                    "windows": [],
                }
            elapsed_ms = float(raw_elapsed)
        else:
            elapsed_ms = 0.0
    else:
        return {
            "ok": False,
            "status": "malformed_enumeration_result",
            "processes": [],
            "windows": [],
        }

    normalized_procs: list[dict[str, Any]] = []
    procs_by_pid: dict[int, dict[str, Any]] = {}
    for entry in raw_procs:
        if not isinstance(entry, dict):
            return {
                "ok": False,
                "status": "malformed_process_entry",
                "processes": [],
                "windows": [],
            }
        pid = entry.get("pid")
        if isinstance(pid, bool) or not isinstance(pid, int) or pid <= 0:
            return {
                "ok": False,
                "status": "malformed_process_entry",
                "processes": [],
                "windows": [],
            }
        existing_hwnds: list[int] = []
        raw_hwnds = entry.get("hwnds")
        if raw_hwnds is not None:
            if not isinstance(raw_hwnds, list):
                return {
                    "ok": False,
                    "status": "malformed_process_hwnds",
                    "processes": [],
                    "windows": [],
                }
            for h in raw_hwnds:
                if isinstance(h, bool) or not isinstance(h, int) or h <= 0:
                    return {
                        "ok": False,
                        "status": "malformed_process_hwnds",
                        "processes": [],
                        "windows": [],
                    }
                if h not in existing_hwnds:
                    existing_hwnds.append(h)

        proc_copy = {
            "pid": pid,
            "exe": str(entry.get("exe") or ""),
            "image": str(entry.get("image") or ""),
            "hwnds": existing_hwnds,
        }
        normalized_procs.append(proc_copy)
        procs_by_pid[pid] = proc_copy

    resolve_pid = window_pid_resolver or desktop_apps._window_pid
    normalized_wins: list[dict[str, Any]] = []
    for win in raw_wins:
        if not isinstance(win, dict):
            return {
                "ok": False,
                "status": "malformed_window_entry",
                "processes": [],
                "windows": [],
            }
        hwnd = win.get("hwnd")
        if isinstance(hwnd, bool) or not isinstance(hwnd, int) or hwnd <= 0:
            return {
                "ok": False,
                "status": "malformed_window_entry",
                "processes": [],
                "windows": [],
            }
        owner_pid = win.get("pid")
        if owner_pid is None and resolve_pid is not None:
            owner_pid = resolve_pid(hwnd)
        win_copy = dict(win)
        if owner_pid is not None and not isinstance(owner_pid, bool):
            win_copy["pid"] = int(owner_pid)
            target_proc = procs_by_pid.get(int(owner_pid))
            if target_proc is not None and hwnd not in target_proc["hwnds"]:
                target_proc["hwnds"].append(hwnd)
        normalized_wins.append(win_copy)

    return {
        "ok": True,
        "status": "enumerated",
        "processes": normalized_procs,
        "windows": normalized_wins,
        "elapsed_ms": elapsed_ms,
    }


def _run_office_readonly_and_temp_check(
    ufo: MicrosoftUFOAdapter,
    *,
    enumerator: Callable[[str], Any] | None = None,
    window_pid_resolver: Callable[[int], int | None] | None = None,
) -> dict[str, Any]:
    results: dict[str, Any] = {}
    enumerate_fn = enumerator or desktop_apps.enumerate_processes_and_windows_parallel
    for app_exe, op in (
        ("EXCEL.EXE", "read_sheet_preview"),
        ("WINWORD.EXE", "read_document_summary"),
        ("POWERPNT.EXE", "read_slides_summary"),
    ):
        try:
            raw_running = enumerate_fn(app_exe)
        except Exception as exc:
            results[app_exe] = {"status": "LIVE_FAIL", "reason": "enumeration_exception", "detail": str(exc)}
            continue
        running = _normalize_enumerated_processes(raw_running, window_pid_resolver=window_pid_resolver)
        if not running.get("ok"):
            results[app_exe] = {
                "status": "LIVE_FAIL",
                "reason": str(running.get("status") or "enumeration_failed"),
                "detail": running,
            }
            continue
        matched_hwnds = [h for p in running["processes"] for h in p.get("hwnds", ())]
        if not matched_hwnds:
            results[app_exe] = {"status": "NOT_TESTED", "reason": "no_existing_live_instance"}
            continue
        res = ufo.execute_com_operation(application=app_exe, operation=op)
        results[app_exe] = {
            "status": "LIVE_PASS" if res.get("ok") else "LIVE_FAIL",
            "verified_hwnds": matched_hwnds,
            "result": res,
        }
    return results


def _run_electron_discovery_check(driver: AgentDesktopDriver) -> dict[str, Any]:
    # Explicitly exclude Antigravity per task constraints; inspect VS Code if open.
    wins = driver.list_windows(app="Code")
    if not wins.get("ok") or not wins.get("windows"):
        return {"status": "NOT_TESTED", "reason": "no_vscode_window_detected"}
    win_id = str(wins["windows"][0].get("id") or "")
    t0 = time.perf_counter()
    snap = driver.snapshot(app="Code", window_id=win_id)
    snap_ms = round((time.perf_counter() - t0) * 1000.0, 2)
    return {
        "status": "LIVE_PASS" if snap.get("ok") else "LIVE_FAIL",
        "uia_snapshot_ms": snap_ms,
        "elements_count": len(snap.get("elements") or []),
    }


def _run_multi_window_and_restart_recovery(driver: AgentDesktopDriver) -> dict[str, Any]:
    router = CapabilityRouter()
    lease_1 = router.acquire_hwnd_driver(1001, DRIVER_AGENT_DESKTOP, "live-check")
    conflict = router.acquire_hwnd_driver(1001, DRIVER_UFO_HYBRID, "live-check")
    lease_2 = router.acquire_hwnd_driver(1002, DRIVER_UFO_HYBRID, "live-check")
    router.release_hwnd_driver(1001, DRIVER_AGENT_DESKTOP, "live-check")
    router.release_hwnd_driver(1002, DRIVER_UFO_HYBRID, "live-check")

    p1 = subprocess.Popen(["notepad.exe"])
    time.sleep(1.0)
    w1 = driver.list_windows(app="notepad")
    snap1 = driver.snapshot(app="notepad", window_id=str(w1["windows"][0]["id"])) if w1.get("windows") else {"ok": False}
    stale_ref = str((snap1.get("elements") or [{}])[0].get("ref_id") or "") if snap1.get("ok") else ""
    p1.terminate()
    p1.wait(timeout=3)

    p2 = subprocess.Popen(["notepad.exe"])
    try:
        time.sleep(1.0)
        w2 = driver.list_windows(app="notepad")
        snap2 = driver.snapshot(app="notepad", window_id=str(w2["windows"][0]["id"])) if w2.get("windows") else {"ok": False}
        stale_click = driver.click_ref(stale_ref, app="notepad") if stale_ref else {"ok": False, "status": "no_ref"}
        return {
            "status": "LIVE_PASS" if (lease_1["ok"] and not conflict["ok"] and lease_2["ok"] and snap2.get("ok") and not stale_click.get("ok")) else "LIVE_FAIL",
            "exclusive_hwnd_conflict_status": conflict.get("status"),
            "fresh_snapshot_id": snap2.get("snapshot_id"),
            "stale_ref_rejected": not bool(stale_click.get("ok")),
            "stale_ref_error_code": stale_click.get("error_code") or stale_click.get("status"),
        }
    finally:
        try:
            p2.terminate()
            p2.wait(timeout=3)
        except Exception:
            pass


def _classify_validation_results(results: dict[str, Any]) -> dict[str, Any]:
    """Aggregate individual live checks strictly; never count NOT_TESTED as LIVE_PASS."""
    counts = {"LIVE_PASS": 0, "PARTIAL_PASS": 0, "LIVE_FAIL": 0, "NOT_TESTED": 0}
    mandatory_statuses: dict[str, str] = {}

    def _tally(st: Any) -> None:
        key = str(st or "NOT_TESTED").upper()
        if key not in counts:
            key = "LIVE_FAIL"
        counts[key] += 1

    for name, value in results.items():
        if name == "office" and isinstance(value, dict):
            for _app, sub in value.items():
                if isinstance(sub, dict):
                    _tally(sub.get("status"))
        elif isinstance(value, dict):
            st = str(value.get("status") or "LIVE_FAIL")
            _tally(st)
            if name in MANDATORY_LIVE_SCENARIOS:
                mandatory_statuses[name] = st

    mandatory_passed = sum(1 for k in MANDATORY_LIVE_SCENARIOS if mandatory_statuses.get(k) == "LIVE_PASS")
    all_mandatory_pass = len(MANDATORY_LIVE_SCENARIOS) == mandatory_passed

    if counts["LIVE_FAIL"] > 0:
        if counts["LIVE_PASS"] == 0 and counts["PARTIAL_PASS"] == 0:
            classification = "LIVE_FAIL"
        else:
            classification = "PARTIAL_PASS"
        ok = False
    elif all_mandatory_pass and counts["PARTIAL_PASS"] == 0:
        classification = "LIVE_PASS"
        ok = True
    elif counts["LIVE_PASS"] > 0 or counts["PARTIAL_PASS"] > 0:
        classification = "PARTIAL_PASS"
        ok = False
    else:
        classification = "NOT_TESTED"
        ok = False

    return {
        "ok": ok,
        "classification": classification,
        "summary": {
            "live_pass": counts["LIVE_PASS"],
            "partial_pass": counts["PARTIAL_PASS"],
            "live_fail": counts["LIVE_FAIL"],
            "not_tested": counts["NOT_TESTED"],
            "mandatory_passed": mandatory_passed,
            "mandatory_total": len(MANDATORY_LIVE_SCENARIOS),
            "mandatory_statuses": mandatory_statuses,
        },
    }


def _build_driver_comparison(driver: AgentDesktopDriver, ufo: MicrosoftUFOAdapter) -> dict[str, Any]:
    ad = driver.get_metrics()
    um = ufo.get_metrics()
    click_count = int((ad.get("click_verify_ms") or {}).get("count", 0))
    return {
        "agent_desktop": {
            "window_discovery_count": int((ad.get("discovery_ms") or {}).get("count", 0)),
            "window_discovery_avg_ms": (ad.get("discovery_ms") or {}).get("avg_ms"),
            "uia_snapshot_count": int((ad.get("snapshot_ms") or {}).get("count", 0)),
            "uia_snapshot_avg_ms": (ad.get("snapshot_ms") or {}).get("avg_ms"),
            "text_verify_count": int((ad.get("text_verify_ms") or {}).get("count", 0)),
            "text_verify_avg_ms": (ad.get("text_verify_ms") or {}).get("avg_ms"),
            "click_verify_count": click_count,
            "click_verify_avg_ms": (ad.get("click_verify_ms") or {}).get("avg_ms") if click_count > 0 else None,
            "click_accuracy": None if click_count == 0 else "measured_see_scenario_results",
            "click_accuracy_status": "unmeasured" if click_count == 0 else "measured",
        },
        "microsoft_ufo": {
            "visual_discovery_count": int(um.get("discovery_calls", 0)),
            "visual_discovery_avg_ms": um.get("discovery_avg_ms") if int(um.get("discovery_calls", 0)) > 0 else None,
            "com_calls": int(um.get("com_calls", 0)),
            "com_avg_ms": um.get("com_avg_ms") if int(um.get("com_calls", 0)) > 0 else None,
            "visual_grounding_configured": bool(um.get("visual_grounding_configured")),
            "batch_calls": int(um.get("batch_calls", 0)),
        },
    }


def run_validation(*, allow_live: bool = False) -> dict[str, Any]:
    session = desktop_apps.check_interactive_desktop_access()
    if not session.get("ok"):
        return {
            "ok": False,
            "classification": "LIVE_FAIL",
            "reason": session.get("status", "isolated_desktop_session"),
            "session": session,
            "speculative_batches_enabled": False,
            "message": (
                "Fail-closed: current shell is NOT on WinSta0\\Default. "
                "Run this script directly inside the user's logged-in Windows Terminal / PowerShell session."
            ),
        }

    if not allow_live:
        return {
            "ok": False,
            "classification": "NOT_TESTED",
            "reason": "explicit_opt_in_required",
            "session": session,
            "message": "Pass --all to run non-destructive live WinSta0\\Default checks.",
        }

    driver = AgentDesktopDriver()
    ufo = MicrosoftUFOAdapter()
    tracemalloc.start()
    start_proc = _measure_process_snapshot()

    with tempfile.TemporaryDirectory(prefix="aiforge_ufo_live_") as tmp:
        temp_dir = Path(tmp)
        notepad = _run_notepad_validation(driver, temp_dir)
        explorer = _run_explorer_validation(driver, ufo, temp_dir)
        office = _run_office_readonly_and_temp_check(ufo)
        electron = _run_electron_discovery_check(driver)
        multi_restart = _run_multi_window_and_restart_recovery(driver)

    end_proc = _measure_process_snapshot()
    _, peak_traced = tracemalloc.get_traced_memory()
    tracemalloc.stop()

    results = {
        "notepad": notepad,
        "explorer": explorer,
        "office": office,
        "electron": electron,
        "multi_window_and_restart_recovery": multi_restart,
    }
    agg = _classify_validation_results(results)

    return {
        "ok": agg["ok"],
        "classification": agg["classification"],
        "summary": agg["summary"],
        "session": session,
        "speculative_batches_enabled": bool(ufo.batch_validator.enabled),
        "results": results,
        "driver_comparison": _build_driver_comparison(driver, ufo),
        "metrics": {
            "agent_desktop": driver.get_metrics(),
            "microsoft_ufo": ufo.get_metrics(),
            "process_before": start_proc,
            "process_after": end_proc,
            "peak_traced_kb": round(peak_traced / 1024.0, 2),
        },
    }


def main() -> int:
    parser = argparse.ArgumentParser(description="Safe AIForge Microsoft UFO live WinSta0\\Default validation (No Antigravity).")
    parser.add_argument("--all", action="store_true", help="Execute non-destructive live checks on temp files only.")
    args = parser.parse_args()
    report = run_validation(allow_live=args.all)
    print(json.dumps(report, indent=2))
    return 0 if report.get("ok") else 2


if __name__ == "__main__":
    raise SystemExit(main())
