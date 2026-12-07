"""Zero-Training UI Intelligence, Pattern Memory, and Global Desktop Input Synchronization.

Shared by desktop_control, desktop_apps, and autonomous_engineering_delegation:
- GlobalDesktopInputLock: Thread + Windows named mutex serializing physical mouse/keyboard/foreground input.
- UIPatternMemory: Self-adaptive structural pattern store with strict PII/secret scrubbing and stale invalidation.
- UniversalUIAInspector: Windows UI Automation discovery across 11 semantic element categories with zero per-app hardcoding.
"""

from __future__ import annotations

import hashlib
import json
import logging
import os
import re
import subprocess
import tempfile
import threading
import time
from contextlib import contextmanager
from pathlib import Path
from typing import Any, Iterator, Optional

logger = logging.getLogger("aiforge.ui_autonomy")

_SENSITIVE_KEY_NAMES = frozenset({
    "password",
    "passwd",
    "secret",
    "token",
    "cookie",
    "cookies",
    "session",
    "sessionid",
    "auth",
    "authorization",
    "bearer",
    "api_key",
    "apikey",
    "private_text",
    "input_value",
    "typed_text",
    "value",
    "page_content",
    "body_text",
})

_SECRET_VALUE_PATTERNS = (
    re.compile(r"Bearer\s+[A-Za-z0-9\-._~+/]+=*", re.IGNORECASE),
    re.compile(r"sk-[A-Za-z0-9]{16,}"),
    re.compile(r"AIza[0-9A-Za-z\-_]{20,}"),
    re.compile(r"(?:cookie|password|token|secret)\s*[=:]\s*\S+", re.IGNORECASE),
)

ELEMENT_CATEGORIES = frozenset({
    "composer",
    "button",
    "menu",
    "tab",
    "dialog",
    "toggle",
    "dropdown",
    "file_picker",
    "search",
    "toolbar",
    "response_area",
})


def default_pattern_memory_path() -> Path:
    base = os.environ.get("LOCALAPPDATA") or os.environ.get("APPDATA") or str(Path.home())
    return Path(base) / "AIForge" / "ui_pattern_memory.json"


def _scrub_url(raw_url: str) -> str:
    """Keep only scheme + host + clean path prefix; never retain query/fragment tokens."""
    val = str(raw_url or "").strip()
    if not val:
        return ""
    val = val.split("#", 1)[0].split("?", 1)[0]
    return val[:200]


def _sanitize_value(val: Any) -> Any:
    """Remove sensitive fields/strings before persisting structural UI patterns."""
    if isinstance(val, dict):
        cleaned: dict[str, Any] = {}
        for k, v in val.items():
            key_s = str(k).strip().casefold()
            if key_s in _SENSITIVE_KEY_NAMES:
                continue
            cleaned[str(k)] = _sanitize_value(v)
        return cleaned
    if isinstance(val, (list, tuple)):
        return [_sanitize_value(x) for x in val[:24]]
    if isinstance(val, str):
        text = val
        for pat in _SECRET_VALUE_PATTERNS:
            text = pat.sub("[REDACTED]", text)
        return text[:240]
    return val


class GlobalDesktopInputLock:
    """Global synchronization guard for shared physical Windows keyboard/mouse/foreground input."""

    def __init__(self, mutex_name: str = "Local\\AIForgeGlobalDesktopInputLock") -> None:
        self._thread_lock = threading.RLock()
        self._mutex_name = mutex_name
        self._stats_lock = threading.Lock()
        self._acquisition_count = 0
        self._active_owners: list[str] = []
        self._max_concurrent_observed = 0

    def _acquire_os_mutex(self, timeout_seconds: float) -> Any:
        if os.name != "nt":
            return None
        try:
            import ctypes
            from ctypes import wintypes

            k32 = ctypes.windll.kernel32
            k32.CreateMutexW.argtypes = [ctypes.c_void_p, wintypes.BOOL, wintypes.LPCWSTR]
            k32.CreateMutexW.restype = wintypes.HANDLE
            k32.WaitForSingleObject.argtypes = [wintypes.HANDLE, wintypes.DWORD]
            k32.WaitForSingleObject.restype = wintypes.DWORD
            handle = k32.CreateMutexW(None, False, self._mutex_name)
            if not handle:
                return None
            wait_ms = max(0, int(float(timeout_seconds) * 1000))
            res = k32.WaitForSingleObject(handle, wait_ms)
            # WAIT_OBJECT_0 = 0x0, WAIT_ABANDONED = 0x80
            if res in (0x0, 0x80):
                return handle
            k32.CloseHandle(handle)
            return False
        except Exception:
            return None

    def _release_os_mutex(self, handle: Any) -> None:
        if not handle or os.name != "nt":
            return
        try:
            import ctypes
            from ctypes import wintypes

            k32 = ctypes.windll.kernel32
            k32.ReleaseMutex.argtypes = [wintypes.HANDLE]
            k32.CloseHandle.argtypes = [wintypes.HANDLE]
            k32.ReleaseMutex(handle)
            k32.CloseHandle(handle)
        except Exception:
            pass

    @contextmanager
    def acquire(self, owner: str = "worker", timeout_seconds: float = 15.0) -> Iterator[dict[str, Any]]:
        """Serialize physical desktop input across threads and processes."""
        t0 = time.perf_counter()
        acquired = self._thread_lock.acquire(timeout=max(0.1, float(timeout_seconds)))
        if not acquired:
            raise TimeoutError(f"Timed out waiting for global desktop input lock (owner={owner}).")
        os_handle = None
        try:
            os_handle = self._acquire_os_mutex(timeout_seconds)
            if os_handle is False:
                raise TimeoutError(f"Timed out waiting for OS desktop input mutex (owner={owner}).")
            wait_ms = round((time.perf_counter() - t0) * 1000.0, 3)
            with self._stats_lock:
                self._acquisition_count += 1
                self._active_owners.append(owner)
                self._max_concurrent_observed = max(self._max_concurrent_observed, len(set(self._active_owners)))
            yield {"ok": True, "owner": owner, "wait_ms": wait_ms}
        finally:
            with self._stats_lock:
                if owner in self._active_owners:
                    self._active_owners.remove(owner)
            if os_handle:
                self._release_os_mutex(os_handle)
            self._thread_lock.release()

    def snapshot_stats(self) -> dict[str, Any]:
        with self._stats_lock:
            return {
                "acquisitions": self._acquisition_count,
                "active_owners": list(self._active_owners),
                "max_concurrent_in_lock": self._max_concurrent_observed,
            }


GLOBAL_DESKTOP_INPUT_LOCK = GlobalDesktopInputLock()


class UIPatternMemory:
    """Self-adaptive persistent UI pattern registry with privacy scrubbing and stale invalidation."""

    def __init__(self, storage_path: str | Path | None = None) -> None:
        self._path = Path(storage_path) if storage_path else default_pattern_memory_path()
        self._lock = threading.RLock()
        self._patterns: dict[str, dict[str, Any]] = {}
        self._load()

    @staticmethod
    def _key(app_identity: str, control_intent: str) -> str:
        app_norm = os.path.basename(str(app_identity or "").strip()).casefold() or str(app_identity or "").strip().casefold()
        intent_norm = str(control_intent or "").strip().casefold()
        return f"{app_norm}::{intent_norm}"

    def _load(self) -> None:
        with self._lock:
            if not self._path.exists():
                return
            try:
                raw = json.loads(self._path.read_text(encoding="utf-8"))
                if isinstance(raw, dict) and isinstance(raw.get("patterns"), dict):
                    self._patterns = dict(raw["patterns"])
            except Exception as exc:
                logger.warning("UI pattern memory load failed cleanly (%s): %s", self._path, exc)

    def _save(self) -> None:
        with self._lock:
            try:
                self._path.parent.mkdir(parents=True, exist_ok=True)
                payload = {"version": 1, "updated_at": time.time(), "patterns": self._patterns}
                fd, tmp_name = tempfile.mkstemp(dir=str(self._path.parent), prefix=".uipattern-", suffix=".tmp")
                try:
                    with os.fdopen(fd, "w", encoding="utf-8") as fh:
                        json.dump(payload, fh, ensure_ascii=False, indent=2)
                    os.replace(tmp_name, self._path)
                except Exception:
                    try:
                        os.unlink(tmp_name)
                    except OSError:
                        pass
                    raise
            except Exception as exc:
                logger.warning("UI pattern memory save failed cleanly (%s): %s", self._path, exc)

    def lookup(
        self,
        app_identity: str,
        control_intent: str,
        *,
        app_version: str = "",
    ) -> Optional[dict[str, Any]]:
        key = self._key(app_identity, control_intent)
        with self._lock:
            rec = self._patterns.get(key)
            if not rec or rec.get("stale"):
                return None
            if app_version and rec.get("app_version") and str(rec["app_version"]) != str(app_version):
                # Mark stale automatically across major UI version bumps
                rec = dict(rec)
                rec["version_mismatch"] = True
            return dict(rec)

    def mark_stale(self, app_identity: str, control_intent: str, *, reason: str = "ui_changed") -> bool:
        key = self._key(app_identity, control_intent)
        with self._lock:
            rec = self._patterns.get(key)
            if not rec:
                return False
            rec["stale"] = True
            rec["stale_reason"] = str(reason or "ui_changed")[:120]
            rec["stale_invalidations"] = int(rec.get("stale_invalidations", 0) or 0) + 1
            rec["invalidated_at"] = time.time()
            self._save()
            return True

    def record_success(
        self,
        *,
        app_identity: str,
        control_intent: str,
        interaction_method: str,
        verification_evidence: dict[str, Any] | str,
        app_version: str = "",
        window_hierarchy: dict[str, Any] | list[str] | None = None,
        accessibility_role: dict[str, Any] | None = None,
        dom_fingerprint: dict[str, Any] | None = None,
        last_observation: dict[str, Any] | None = None,
    ) -> dict[str, Any]:
        """Store or refresh a verified UI pattern strictly excluding sensitive user data."""
        key = self._key(app_identity, control_intent)
        sanitized_dom = _sanitize_value(dom_fingerprint or {})
        if isinstance(sanitized_dom, dict) and "url" in sanitized_dom:
            sanitized_dom["url"] = _scrub_url(sanitized_dom["url"])

        sanitized_obs = _sanitize_value(last_observation or {})
        if isinstance(sanitized_obs, dict) and "url" in sanitized_obs:
            sanitized_obs["url"] = _scrub_url(sanitized_obs["url"])

        with self._lock:
            prev = self._patterns.get(key) or {}
            record: dict[str, Any] = {
                "app_identity": os.path.basename(str(app_identity or "").strip()).casefold() or str(app_identity or "").strip().casefold(),
                "app_version": str(app_version or "").strip()[:64],
                "control_intent": str(control_intent or "").strip().casefold(),
                "window_hierarchy": _sanitize_value(window_hierarchy or []),
                "accessibility_role": _sanitize_value(accessibility_role or {}),
                "dom_fingerprint": sanitized_dom,
                "interaction_method": str(interaction_method or "uia").strip()[:64],
                "verification_evidence": _sanitize_value(verification_evidence),
                "last_observation": sanitized_obs,
                "last_verified_at": time.time(),
                "stale": False,
                "stale_reason": "",
                "hit_count": int(prev.get("hit_count", 0) or 0) + 1,
                "stale_invalidations": int(prev.get("stale_invalidations", 0) or 0),
                "pattern_hash": hashlib.sha256(
                    json.dumps(
                        {
                            "a": app_identity,
                            "i": control_intent,
                            "r": _sanitize_value(accessibility_role or {}),
                            "d": sanitized_dom,
                        },
                        sort_keys=True,
                    ).encode("utf-8")
                ).hexdigest()[:16],
            }
            self._patterns[key] = record
            self._save()
            return dict(record)

    def snapshot_all(self) -> dict[str, dict[str, Any]]:
        with self._lock:
            return {k: dict(v) for k, v in self._patterns.items()}


class UniversalUIAInspector:
    """Zero-training Windows UI Automation discovery and interaction across all control categories."""

    def _run_ps_json(self, script: str, timeout: float = 8.0) -> dict[str, Any]:
        if os.name != "nt":
            return {"ok": False, "status": "unsupported_os", "message": "UI Automation requires Windows."}
        try:
            proc = subprocess.run(
                ["powershell", "-NoProfile", "-ExecutionPolicy", "Bypass", "-Command", script],
                capture_output=True,
                text=True,
                timeout=timeout,
                encoding="utf-8",
                errors="replace",
            )
            raw = (proc.stdout or "").strip()
            if not raw:
                return {"ok": False, "status": "uia_empty_output", "stderr": (proc.stderr or "").strip()[:400]}
            parsed = json.loads(raw.splitlines()[-1].strip())
            return parsed if isinstance(parsed, dict) else {"ok": False, "status": "uia_invalid_json"}
        except subprocess.TimeoutExpired:
            return {"ok": False, "status": "uia_timeout"}
        except Exception as exc:
            return {"ok": False, "status": "uia_error", "message": str(exc)}

    def discover_elements(
        self,
        hwnd: int,
        pid: int | None = None,
        *,
        category: str = "",
        query: str = "",
        max_elements: int = 80,
    ) -> dict[str, Any]:
        """Inspect UIA tree inside hwnd across standard accessibility roles."""
        limit = max(10, min(int(max_elements), 200))
        cat_filter = str(category or "").strip().casefold()
        q_filter = str(query or "").strip().casefold()
        pid_clause = f"$el.Current.ProcessId -eq {int(pid)}" if pid else "$true"

        script = f"""
Add-Type -AssemblyName UIAutomationClient,UIAutomationTypes
$root = [System.Windows.Automation.AutomationElement]::FromHandle([IntPtr]{int(hwnd)})
if ($null -eq $root) {{ Write-Output '{{"ok":false,"status":"window_not_found"}}'; exit }}
$condEnabled = New-Object System.Windows.Automation.PropertyCondition([System.Windows.Automation.AutomationElement]::IsEnabledProperty, $true)
$nodes = $root.FindAll([System.Windows.Automation.TreeScope]::Descendants, $condEnabled)
$items = @()
for ($i = 0; $i -lt $nodes.Count; $i++) {{
    if ($items.Count -ge {limit}) {{ break }}
    $el = $nodes.Item($i)
    if (-not ({pid_clause})) {{ continue }}
    $c = $el.Current
    $ct = [string]$c.ControlType.ProgrammaticName
    $role = ($ct -replace '^ControlType\\.','').ToLower()
    if ($role -in @('pane','group','thumb','separator','titlebar','scrollbar')) {{ continue }}
    $r = $c.BoundingRectangle
    if ([double]::IsInfinity($r.Width) -or [double]::IsInfinity($r.Height)) {{ continue }}
    $name = [string]$c.Name
    $aid = [string]$c.AutomationId
    $cat = 'other'
    if ($role -in @('edit','document')) {{
        if (($name + ' ' + $aid).ToLower() -match 'search|find|filter') {{ $cat = 'search' }}
        else {{ $cat = 'composer' }}
    }} elseif ($role -eq 'button') {{ $cat = 'button' }}
    elseif ($role -in @('menu','menubar','menuitem')) {{ $cat = 'menu' }}
    elseif ($role -in @('tab','tabitem')) {{ $cat = 'tab' }}
    elseif ($role -in @('checkbox','radiobutton')) {{ $cat = 'toggle' }}
    elseif ($role -in @('combobox','list','listitem')) {{ $cat = 'dropdown' }}
    elseif ($role -eq 'toolbar') {{ $cat = 'toolbar' }}
    elseif ($role -in @('statusbar','text')) {{ $cat = 'response_area' }}
    elseif ($role -eq 'window') {{ $cat = 'dialog' }}
    $items += @{{
        role = $role
        category = $cat
        name = $(if ($name.Length -gt 120) {{ $name.Substring(0, 120) }} else {{ $name }})
        automation_id = $aid
        class_name = [string]$c.ClassName
        focusable = [bool]$c.IsKeyboardFocusable
        left = [int]$r.Left
        top = [int]$r.Top
        width = [int]$r.Width
        height = [int]$r.Height
    }}
}}
Write-Output (@{{ ok = $true; status = 'uia_discovered'; elements = $items }} | ConvertTo-Json -Depth 4 -Compress)
"""
        raw = self._run_ps_json(script, timeout=7.0)
        if not raw.get("ok"):
            return raw

        elements = list(raw.get("elements") or [])
        filtered: list[dict[str, Any]] = []
        for el in elements:
            if cat_filter and str(el.get("category", "")).casefold() != cat_filter:
                continue
            if q_filter:
                hay = f"{el.get('name', '')} {el.get('automation_id', '')} {el.get('role', '')}".casefold()
                if q_filter not in hay:
                    continue
            filtered.append(el)

        return {
            "ok": True,
            "status": "uia_discovered",
            "elements": filtered if (cat_filter or q_filter) else elements,
            "total_scanned": len(elements),
        }

    def invoke_control(
        self,
        hwnd: int,
        *,
        name_or_id: str = "",
        category: str = "",
        set_value: str | None = None,
    ) -> dict[str, Any]:
        """Interact with a UIA control by name/automationId/category without hardcoded coordinates."""
        target_q = str(name_or_id or "").strip().replace("'", "''")
        cat_q = str(category or "").strip().casefold().replace("'", "''")
        val_q = str(set_value).replace("'", "''") if set_value is not None else ""
        has_val = "true" if set_value is not None else "false"

        script = f"""
Add-Type -AssemblyName UIAutomationClient,UIAutomationTypes
$root = [System.Windows.Automation.AutomationElement]::FromHandle([IntPtr]{int(hwnd)})
if ($null -eq $root) {{ Write-Output '{{"ok":false,"status":"window_not_found"}}'; exit }}
$condEnabled = New-Object System.Windows.Automation.PropertyCondition([System.Windows.Automation.AutomationElement]::IsEnabledProperty, $true)
$nodes = $root.FindAll([System.Windows.Automation.TreeScope]::Descendants, $condEnabled)
$best = $null
for ($i = 0; $i -lt $nodes.Count; $i++) {{
    $el = $nodes.Item($i)
    $c = $el.Current
    $role = ([string]$c.ControlType.ProgrammaticName -replace '^ControlType\\.','').ToLower()
    $hay = ($c.Name + ' ' + $c.AutomationId).ToLower()
    if ('{cat_q}' -eq 'composer' -and $role -notin @('edit','document','combobox')) {{ continue }}
    if ('{cat_q}' -eq 'button' -and $role -ne 'button') {{ continue }}
    if ('{cat_q}' -eq 'tab' -and $role -ne 'tabitem') {{ continue }}
    if ('{cat_q}' -eq 'menu' -and $role -notin @('menuitem','menu')) {{ continue }}
    if ('{cat_q}' -eq 'dropdown' -and $role -notin @('combobox','listitem','list')) {{ continue }}
    if ('{target_q}' -ne '' -and $hay -notlike ('*' + '{target_q}'.ToLower() + '*')) {{ continue }}
    $best = $el
    break
}}
if ($null -eq $best) {{ Write-Output '{{"ok":false,"status":"control_not_found"}}'; exit }}
$method = 'focus'
if (${has_val}) {{
    $vp = $null
    if ($best.TryGetCurrentPattern([System.Windows.Automation.ValuePattern]::Pattern, [ref]$vp)) {{
        $vp.SetValue('{val_q}')
        $method = 'uia_value_set'
    }} else {{
        try {{ $best.SetFocus() }} catch {{}}
        $method = 'uia_focus_needed'
    }}
}} else {{
    $inv = $null
    $tog = $null
    $sel = $null
    $exp = $null
    if ($best.TryGetCurrentPattern([System.Windows.Automation.InvokePattern]::Pattern, [ref]$inv)) {{
        $inv.Invoke(); $method = 'uia_invoke'
    }} elseif ($best.TryGetCurrentPattern([System.Windows.Automation.TogglePattern]::Pattern, [ref]$tog)) {{
        $tog.Toggle(); $method = 'uia_toggle'
    }} elseif ($best.TryGetCurrentPattern([System.Windows.Automation.SelectionItemPattern]::Pattern, [ref]$sel)) {{
        $sel.Select(); $method = 'uia_select'
    }} elseif ($best.TryGetCurrentPattern([System.Windows.Automation.ExpandCollapsePattern]::Pattern, [ref]$exp)) {{
        $exp.Expand(); $method = 'uia_expand'
    }} else {{
        try {{ $best.SetFocus() }} catch {{}}
        $method = 'uia_focus'
    }}
}}
$r = $best.Current.BoundingRectangle
Write-Output (@{{
    ok = ($method -ne 'uia_focus_needed')
    status = 'uia_interacted'
    method = $method
    name = [string]$best.Current.Name
    automation_id = [string]$best.Current.AutomationId
    left = [int]$r.Left
    top = [int]$r.Top
    width = [int]$r.Width
    height = [int]$r.Height
}} | ConvertTo-Json -Compress)
"""
        return self._run_ps_json(script, timeout=6.0)
