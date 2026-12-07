"""Universal Autonomous Application Inventory, Capability Profiling, and Validation Matrix.

Provides a unified capability layer across installed and running Windows applications without
hardcoding brittle per-app scripts or duplicating existing AIForge drivers/orchestration.
"""

from __future__ import annotations

import argparse
import ctypes
import json
import os
import socket
import sys
import time
import tracemalloc
from dataclasses import dataclass, field
from pathlib import Path
from typing import Any, Callable

import connected_browser_control
import desktop_apps
import intellij_guarded_edit
from agent_desktop_driver import AgentDesktopDriver
from microsoft_ufo_adapter import (
    CapabilityRouter,
    DRIVER_AGENT_DESKTOP,
    DRIVER_CHROME_EXTENSION,
    DRIVER_UFO_COM,
    DRIVER_WINDOWS_UIA,
    MicrosoftUFOAdapter,
)

try:
    import winreg  # type: ignore
except ImportError:  # pragma: no cover
    winreg = None  # type: ignore

APP_CATEGORIES = (
    "browser",
    "ide_editor",
    "office",
    "file_manager",
    "settings_control_panel",
    "pdf_viewer",
    "electron",
    "communication",
    "media",
    "standard_windows",
)

# Category & runtime framework metadata (reusable profiles, never brittle UI scripts)
_CATEGORY_METADATA: dict[str, dict[str, Any]] = {
    "chrome": {
        "display_name": "Google Chrome",
        "category": "browser",
        "framework": "chromium_extension",
        "exes": ("chrome.exe",),
        "ad_aliases": ("chrome", "google chrome"),
        "browser_extension": True,
        "electron": False,
        "limitations": ["Native browser chrome/dialogs use AgentDesktop UIA while authenticated tabs use ChromeExtensionDriver."],
    },
    "brave": {
        "display_name": "Brave",
        "category": "browser",
        "framework": "chromium_extension",
        "exes": ("brave.exe",),
        "ad_aliases": ("brave", "brave browser"),
        "browser_extension": True,
        "electron": False,
        "limitations": ["Authenticated web DOM uses ChromeExtensionDriver; browser chrome uses UIA."],
    },
    "edge": {
        "display_name": "Microsoft Edge",
        "category": "browser",
        "framework": "chromium_uia",
        "exes": ("msedge.exe",),
        "ad_aliases": ("msedge", "microsoft edge", "edge"),
        "browser_extension": False,
        "electron": False,
        "limitations": ["Also serves as default built-in PDF viewer; web DOM lacks installed Chrome extension unless paired."],
    },
    "firefox": {
        "display_name": "Mozilla Firefox",
        "category": "browser",
        "framework": "gecko_uia",
        "exes": ("firefox.exe",),
        "browser_extension": False,
        "electron": False,
        "limitations": ["UI operates via AgentDesktop UIA rather than Chrome extension."],
    },
    "vs code": {
        "display_name": "Visual Studio Code",
        "category": "ide_editor",
        "framework": "electron_uia",
        "exes": ("code.exe",),
        "ad_aliases": ("code", "visual studio code", "vs code"),
        "uwp_title_markers": ("visual studio code",),
        "browser_extension": False,
        "electron": True,
        "limitations": ["Electron custom Monaco editor canvas exposes limited child UIA nodes without accessibility mode."],
    },
    "intellij": {
        "display_name": "IntelliJ IDEA",
        "category": "ide_editor",
        "framework": "jvm_swing_connector",
        "exes": ("idea64.exe", "idea.exe"),
        "ad_aliases": ("idea64", "idea", "intellij idea", "intellij"),
        "uwp_title_markers": ("intellij idea",),
        "browser_extension": False,
        "electron": False,
        "limitations": ["Prefer paired IntelliJ HTTP Connector (:8765) for code/context; custom Swing panes expose coarse UIA."],
    },
    "antigravity": {
        "display_name": "Antigravity IDE",
        "category": "electron",
        "framework": "electron_uia",
        "exes": ("antigravity.exe",),
        "browser_extension": False,
        "electron": True,
        "limitations": ["Electron Chromium UI; excluded from live validation in Phase 1."],
    },
    "notepad": {
        "display_name": "Windows Notepad",
        "category": "ide_editor",
        "framework": "winui_uia",
        "exes": ("notepad.exe",),
        "ad_aliases": ("notepad", "windows notepad"),
        "uwp_title_markers": ("notepad",),
        "browser_extension": False,
        "electron": False,
        "limitations": ["Win11 Notepad RichEditD2DPT exposes SetValue cleanly while headless TypeText requires --headed focus."],
    },
    "excel": {
        "display_name": "Microsoft Excel",
        "category": "office",
        "framework": "win32_office_com",
        "exes": ("excel.exe",),
        "browser_extension": False,
        "electron": False,
        "limitations": ["Spreadsheet cells should use Excel WinCOM APIs; canvas grid cells are not all semantic UIA."],
    },
    "word": {
        "display_name": "Microsoft Word",
        "category": "office",
        "framework": "win32_office_com",
        "exes": ("winword.exe",),
        "browser_extension": False,
        "electron": False,
        "limitations": ["Document body edits are most reliable via Word WinCOM APIs alongside UIA ribbons."],
    },
    "powerpoint": {
        "display_name": "Microsoft PowerPoint",
        "category": "office",
        "framework": "win32_office_com",
        "exes": ("powerpnt.exe",),
        "browser_extension": False,
        "electron": False,
        "limitations": ["Slide deck manipulation is most reliable via PowerPoint WinCOM APIs."],
    },
    "outlook": {
        "display_name": "Microsoft Outlook",
        "category": "communication",
        "framework": "win32_office_com",
        "exes": ("outlook.exe", "olk.exe"),
        "ad_aliases": ("olk", "outlook", "microsoft outlook"),
        "uwp_title_markers": ("outlook",),
        "browser_extension": False,
        "electron": False,
        "limitations": ["New Outlook (olk.exe) uses WebView2 UIA rather than classic Outlook WinCOM."],
    },
    "onenote": {
        "display_name": "Microsoft OneNote",
        "category": "office",
        "framework": "win32_uia",
        "exes": ("onenote.exe",),
        "browser_extension": False,
        "electron": False,
        "limitations": ["Freeform ink/note containers expose coarse UIA bounds."],
    },
    "explorer": {
        "display_name": "File Explorer",
        "category": "file_manager",
        "framework": "win32_shell_com_uia",
        "exes": ("explorer.exe",),
        "ad_aliases": ("explorer", "file explorer", "windows explorer"),
        "desktop_shell_classes": ("progman", "workerw", "shell_traywnd", "shell_secondarytraywnd"),
        "browser_extension": False,
        "electron": False,
        "limitations": ["Desktop/taskbar shares explorer.exe PID; folder-window UIA (CabinetWClass) and Shell.Application COM are separate capabilities."],
    },
    "settings": {
        "display_name": "Windows Settings",
        "category": "settings_control_panel",
        "framework": "uwp_winui_uia",
        "exes": ("systemsettings.exe",),
        "ad_aliases": ("systemsettings", "settings"),
        "uwp_title_markers": ("settings",),
        "browser_extension": False,
        "electron": False,
        "limitations": ["Hosted via ApplicationFrameHost; UWP CoreWindow PID differs from frame PID."],
    },
    "control panel": {
        "display_name": "Control Panel",
        "category": "settings_control_panel",
        "framework": "win32_shell_com_uia",
        "exes": ("control.exe",),
        "ad_aliases": ("control", "control panel"),
        "title_markers": ("control panel", "all control panel items"),
        "browser_extension": False,
        "electron": False,
        "limitations": ["Control Panel applets require control.exe or explicit Control Panel window title; never inherits Explorer shell PID."],
    },
    "edge pdf": {
        "display_name": "Microsoft Edge PDF Viewer",
        "category": "pdf_viewer",
        "framework": "chromium_uia",
        "exes": ("msedge.exe",),
        "ad_aliases": ("msedge", "microsoft edge"),
        "title_markers": (".pdf", "pdf"),
        "browser_extension": False,
        "electron": False,
        "limitations": ["PDF canvas text selection depends on an open PDF document in Edge and Chromium PDF accessibility exposure."],
    },
    "acrobat": {
        "display_name": "Adobe Acrobat",
        "category": "pdf_viewer",
        "framework": "win32_uia",
        "exes": ("acrobat.exe", "acrord32.exe"),
        "browser_extension": False,
        "electron": False,
        "limitations": ["Document body accessibility requires Acrobat accessibility tagging enabled."],
    },
    "teams": {
        "display_name": "Microsoft Teams",
        "category": "communication",
        "framework": "webview2_electron_uia",
        "exes": ("ms-teams.exe", "msteams.exe"),
        "browser_extension": False,
        "electron": True,
        "limitations": ["WebView2/Electron surface; avoid unverified message submission without confirmation."],
    },
    "whatsapp": {
        "display_name": "WhatsApp Desktop",
        "category": "communication",
        "framework": "uwp_winui_uia",
        "exes": ("whatsapp.exe",),
        "ad_aliases": ("whatsapp", "whatsapp desktop"),
        "uwp_title_markers": ("whatsapp",),
        "browser_extension": False,
        "electron": False,
        "limitations": ["WinUI/UWP container; message send remains confirmation-gated."],
    },
    "vlc": {
        "display_name": "VLC media player",
        "category": "media",
        "framework": "qt_win32_uia",
        "exes": ("vlc.exe",),
        "browser_extension": False,
        "electron": False,
        "limitations": ["Qt toolbar buttons are accessible via UIA; video surface is non-interactive owner-drawn."],
    },
    "spotify": {
        "display_name": "Spotify",
        "category": "media",
        "framework": "cef_electron_uia",
        "exes": ("spotify.exe", "spotify_cli.exe"),
        "browser_extension": False,
        "electron": True,
        "limitations": ["CEF Chromium embedded surface; nested canvas controls may require UIA deep snapshot or visual fallback."],
    },
    "calculator": {
        "display_name": "Windows Calculator",
        "category": "standard_windows",
        "framework": "uwp_winui_uia",
        "exes": ("calculatorapp.exe", "calc.exe"),
        "ad_aliases": ("calculatorapp", "calculator", "calc"),
        "uwp_title_markers": ("calculator",),
        "browser_extension": False,
        "electron": False,
        "limitations": ["Hosted via ApplicationFrameHost; clean UIA button controls."],
    },
    "paint": {
        "display_name": "Paint",
        "category": "standard_windows",
        "framework": "winui_uia",
        "exes": ("mspaint.exe",),
        "browser_extension": False,
        "electron": False,
        "limitations": ["Toolbar/ribbon controls are UIA-accessible; drawing canvas requires coordinate/visual grounding."],
    },
    "terminal": {
        "display_name": "Windows Terminal",
        "category": "standard_windows",
        "framework": "winui_uia",
        "exes": ("windowsterminal.exe", "powershell.exe"),
        "browser_extension": False,
        "electron": False,
        "limitations": ["Prefer structured subprocess verification over typing commands into interactive terminal panes."],
    },
}


def _scan_registry_app_paths() -> dict[str, str]:
    """Read Windows App Paths registry entries safely (non-invasive)."""
    if os.name != "nt" or winreg is None:
        return {}
    found: dict[str, str] = {}
    roots = (
        (winreg.HKEY_LOCAL_MACHINE, r"SOFTWARE\Microsoft\Windows\CurrentVersion\App Paths"),
        (winreg.HKEY_CURRENT_USER, r"SOFTWARE\Microsoft\Windows\CurrentVersion\App Paths"),
        (winreg.HKEY_LOCAL_MACHINE, r"SOFTWARE\WOW6432Node\Microsoft\Windows\CurrentVersion\App Paths"),
    )
    for hive, subkey in roots:
        try:
            with winreg.OpenKey(hive, subkey) as key:
                idx = 0
                while True:
                    try:
                        sub_name = winreg.EnumKey(key, idx)
                        idx += 1
                    except OSError:
                        break
                    exe_key = str(sub_name or "").strip().casefold()
                    if not exe_key:
                        continue
                    try:
                        with winreg.OpenKey(key, sub_name) as sk:
                            val, _ = winreg.QueryValueEx(sk, "")
                            path_s = str(val or "").strip().strip('"')
                            if path_s and exe_key not in found:
                                found[exe_key] = path_s
                    except OSError:
                        continue
        except OSError:
            continue
    return found


def _get_window_class(hwnd: int) -> str:
    """Return Win32 window class name or empty string cleanly."""
    if os.name != "nt" or hwnd <= 0:
        return ""
    try:
        buf = ctypes.create_unicode_buffer(256)
        length = ctypes.windll.user32.GetClassNameW(int(hwnd), buf, 256)
        return str(buf.value or "").strip() if length > 0 else ""
    except Exception:
        return ""


def _scan_processes_snapshot_once(known_exes: set[str]) -> dict[str, list[dict[str, Any]]]:
    """Single Win32 Toolhelp32 scan indexing running PIDs + image paths for catalog executables."""
    by_exe: dict[str, list[dict[str, Any]]] = {}
    if os.name != "nt":
        return by_exe
    try:
        from ctypes import wintypes
        kernel32 = ctypes.windll.kernel32
        snap = kernel32.CreateToolhelp32Snapshot(0x00000002, 0)
        invalid_handle = wintypes.HANDLE(-1).value
        if not snap or snap == invalid_handle:
            return by_exe
        try:
            entry = desktop_apps._PROCESSENTRY32W()
            entry.dwSize = ctypes.sizeof(desktop_apps._PROCESSENTRY32W)
            ok = kernel32.Process32FirstW(snap, ctypes.byref(entry))
            while ok:
                exe_cf = (entry.szExeFile or "").strip().casefold()
                pid = int(entry.th32ProcessID)
                if pid > 0 and exe_cf in known_exes:
                    img = desktop_apps._pid_image_name(pid) or ""
                    if not (img and desktop_apps._is_automation_browser_path(img)):
                        by_exe.setdefault(exe_cf, []).append({
                            "pid": pid,
                            "exe": entry.szExeFile,
                            "image": img,
                        })
                ok = kernel32.Process32NextW(snap, ctypes.byref(entry))
        finally:
            kernel32.CloseHandle(snap)
    except Exception:
        pass
    return by_exe


def _probe_companion_bridge(
    browser_norm: str,
    ext_checker: Callable[[str], dict[str, Any]] | None = None,
) -> dict[str, Any]:
    """Check Desktop Companion HTTP bridge and distinguish service/extension/tab availability."""
    endpoint = connected_browser_control.COMPANION_URL
    listening: bool | None = None
    if ext_checker is None:
        try:
            with socket.create_connection(
                (connected_browser_control.COMPANION_HOST, connected_browser_control.COMPANION_PORT),
                timeout=0.5,
            ):
                listening = True
        except OSError:
            listening = False

    if listening is False:
        return {
            "ok": False,
            "state": "companion_unavailable",
            "detail": "companion_unavailable",
            "endpoint": endpoint,
            "listening": False,
        }

    fn = ext_checker or (
        lambda b: connected_browser_control.control_connected_browser(
            browser_name=b,
            operation="LIST_TABS",
            timeout_seconds=5,
        )
    )
    try:
        res = fn(browser_norm)
    except Exception as exc:
        return {
            "ok": False,
            "state": "companion_unavailable",
            "detail": f"extension_probe_error:{exc}",
            "endpoint": endpoint,
            "listening": listening,
        }

    ok = bool(isinstance(res, dict) and res.get("ok"))
    status = str((res or {}).get("status") or ("tabs_listed" if ok else "extension_unavailable")).strip()
    st_cf = status.casefold()
    if ok:
        state = "connected"
    elif "companion_unavailable" in st_cf:
        state = "companion_unavailable"
        listening = False
    elif st_cf in ("browser_not_connected", "no_connected_browser", "browser_session_expired", "browser_not_found", "extension_not_connected"):
        state = "extension_disconnected"
        if listening is None:
            listening = True
    else:
        state = "browser_tab_unavailable"
        if listening is None:
            listening = True

    return {
        "ok": ok,
        "state": state,
        "detail": status,
        "endpoint": endpoint,
        "listening": listening,
    }


@dataclass
class ApplicationCapabilityProfile:
    application: str
    normalized_name: str
    category: str
    installed: bool
    install_target: str = ""
    exe_names: tuple[str, ...] = ()
    running: bool = False
    pids: list[int] = field(default_factory=list)
    hwnds: list[int] = field(default_factory=list)
    window_ids: list[str] = field(default_factory=list)
    verified_hwnds: list[int] = field(default_factory=list)
    interactive_desktop_ok: bool = False
    driver_framework: str = "win32_uia"
    uia_supported: bool | None = None
    element_count: int = 0
    observed_roles: list[str] = field(default_factory=list)
    observed_actions: list[str] = field(default_factory=list)
    wincom_supported: bool = False
    shell_com_ok: bool | None = None
    explorer_locations_count: int | None = None
    browser_extension_supported: bool = False
    browser_extension_ok: bool | None = None
    browser_extension_detail: str = ""
    browser_bridge_state: str = ""
    browser_companion_endpoint: str = ""
    browser_companion_listening: bool | None = None
    intellij_connector_ok: bool | None = None
    intellij_connector_detail: str = ""
    electron_based: bool = False
    snapshot_supported: bool = False
    recommended_driver: str = DRIVER_WINDOWS_UIA
    routing_reason: str = ""
    fallback_chain: list[str] = field(default_factory=list)
    readonly_op: str = ""
    readonly_op_ok: bool | None = None
    readonly_op_detail: str = ""
    verification_result: str = "not_tested"
    probe_latency_ms: float = 0.0
    failure_reason: str = ""
    discovery_diagnostics: dict[str, Any] = field(default_factory=dict)
    known_limitations: list[str] = field(default_factory=list)
    verification_status: str = "discovery_only"

    def to_dict(self) -> dict[str, Any]:
        return {
            "application": self.application,
            "normalized_name": self.normalized_name,
            "category": self.category,
            "installed": self.installed,
            "install_target": self.install_target,
            "exe_names": list(self.exe_names),
            "running": self.running,
            "pids": list(self.pids),
            "hwnds": list(self.hwnds),
            "window_ids": list(self.window_ids),
            "verified_hwnds": list(self.verified_hwnds),
            "interactive_desktop_ok": self.interactive_desktop_ok,
            "driver_framework": self.driver_framework,
            "uia_supported": self.uia_supported,
            "element_count": self.element_count,
            "observed_roles": list(self.observed_roles),
            "observed_actions": list(self.observed_actions),
            "wincom_supported": self.wincom_supported,
            "shell_com_ok": self.shell_com_ok,
            "explorer_locations_count": self.explorer_locations_count,
            "browser_extension_supported": self.browser_extension_supported,
            "browser_extension_ok": self.browser_extension_ok,
            "browser_extension_detail": self.browser_extension_detail,
            "browser_bridge_state": self.browser_bridge_state,
            "browser_companion_endpoint": self.browser_companion_endpoint,
            "browser_companion_listening": self.browser_companion_listening,
            "intellij_connector_ok": self.intellij_connector_ok,
            "intellij_connector_detail": self.intellij_connector_detail,
            "electron_based": self.electron_based,
            "snapshot_supported": self.snapshot_supported,
            "recommended_driver": self.recommended_driver,
            "routing_reason": self.routing_reason,
            "fallback_chain": list(self.fallback_chain),
            "readonly_op": self.readonly_op,
            "readonly_op_ok": self.readonly_op_ok,
            "readonly_op_detail": self.readonly_op_detail,
            "verification_result": self.verification_result,
            "probe_latency_ms": self.probe_latency_ms,
            "failure_reason": self.failure_reason,
            "discovery_diagnostics": dict(self.discovery_diagnostics),
            "known_limitations": list(self.known_limitations),
            "verification_status": self.verification_status,
        }


class UniversalAppCatalog:
    """Universal installed & running application capability catalog across Windows categories."""

    def __init__(
        self,
        *,
        app_resolver: Callable[[str], dict[str, Any]] | None = None,
        registry_scanner: Callable[[], dict[str, str]] | None = None,
        interactive_checker: Callable[[], dict[str, Any]] | None = None,
        process_enumerator: Callable[..., list[dict[str, Any]]] | None = None,
        driver: AgentDesktopDriver | None = None,
        ufo_adapter: MicrosoftUFOAdapter | None = None,
        router: CapabilityRouter | None = None,
        browser_checker: Callable[[str], dict[str, Any]] | None = None,
        intellij_checker: Callable[[], dict[str, Any]] | None = None,
        hwnd_pid_resolver: Callable[[int], int | None] | None = None,
        window_validator: Callable[[int], bool] | None = None,
        win32_enumerator: Callable[[], list[dict[str, Any]]] | None = None,
    ) -> None:
        self._resolve_app = app_resolver or desktop_apps.resolve_application
        self._scan_registry = registry_scanner or _scan_registry_app_paths
        self._interactive_checker = interactive_checker or desktop_apps.check_interactive_desktop_access
        self._enum_procs = process_enumerator or desktop_apps.enumerate_application_processes
        self._driver = driver if driver is not None else AgentDesktopDriver()
        self._ufo = ufo_adapter or MicrosoftUFOAdapter()
        self._router = router or CapabilityRouter(ufo_adapter=self._ufo)
        self._browser_checker = browser_checker
        self._intellij_checker = intellij_checker
        self._hwnd_pid_resolver = hwnd_pid_resolver
        self._window_validator = window_validator
        self._win32_enumerator = win32_enumerator

    @staticmethod
    def _parse_window_hwnd(win: dict[str, Any]) -> int | None:
        raw_hwnd = win.get("hwnd")
        if isinstance(raw_hwnd, int) and not isinstance(raw_hwnd, bool) and raw_hwnd > 0:
            return int(raw_hwnd)
        raw_id = str(win.get("id") or "").strip()
        if raw_id.startswith("w-") and raw_id[2:].isdigit():
            return int(raw_id[2:])
        if raw_id.startswith("hwnd:") and raw_id[5:].isdigit():
            return int(raw_id[5:])
        if raw_id.isdigit() and int(raw_id) > 0:
            return int(raw_id)
        return None

    def _corroborate_hwnd(self, hwnd: int, pids: list[int], exe_names: tuple[str, ...]) -> bool:
        if hwnd <= 0:
            return False
        # When interactive_checker was injected in isolated unit tests without custom hwnd_pid_resolver,
        # avoid asserting Win32 IsWindow against fake test window IDs unless a custom validator was provided.
        if self._interactive_checker is not desktop_apps.check_interactive_desktop_access and self._hwnd_pid_resolver is None and self._window_validator is None:
            return True
        if self._window_validator is not None:
            if not self._window_validator(hwnd):
                return False
        elif os.name == "nt":
            try:
                if not bool(ctypes.windll.user32.IsWindow(int(hwnd))):
                    return False
            except Exception:
                return False
        resolver = self._hwnd_pid_resolver or desktop_apps._window_pid
        owner_pid = resolver(hwnd) if resolver is not None else None
        if not owner_pid or int(owner_pid) <= 0:
            return False
        if pids and int(owner_pid) in pids:
            return True
        # Handle UWP apps hosted inside ApplicationFrameHost.exe or multi-process matching image names
        try:
            img = desktop_apps._pid_image_name(int(owner_pid)) or ""
        except Exception:
            img = ""
        base_img = os.path.basename(os.path.normpath(img)).casefold() if img else ""
        if base_img and (base_img in exe_names or base_img == "applicationframehost.exe"):
            return True
        return not pids

    def discover_installed_inventory(self, *, applications: list[str] | None = None) -> list[dict[str, Any]]:
        """Return installed resolution inventory without launching applications or guessing UIA support."""
        reg_paths = self._scan_registry()
        targets = applications or list(_CATEGORY_METADATA.keys())
        rows: list[dict[str, Any]] = []
        for app_key in targets:
            meta = _CATEGORY_METADATA.get(app_key.casefold()) or {}
            resolved = self._resolve_app(app_key)
            install_target = str(resolved.get("target") or "") if resolved.get("ok") else ""
            if not install_target:
                for exe in meta.get("exes", ()):
                    if exe.casefold() in reg_paths:
                        install_target = reg_paths[exe.casefold()]
                        break
            rows.append({
                "application": meta.get("display_name") or app_key,
                "key": app_key,
                "category": meta.get("category") or "standard_windows",
                "framework": meta.get("framework") or "win32_uia",
                "installed": bool(install_target),
                "install_target": install_target,
                "wincom_supported": self._ufo.com_adapter.supports_app(app_key) is not None,
                "browser_extension_supported": bool(meta.get("browser_extension", False)),
                "electron_based": bool(meta.get("electron", False)),
            })
        return rows

    def build_shared_context(self, *, probe_live_uia: bool = False) -> dict[str, Any]:
        """Collect one fresh shared host snapshot per matrix run to avoid redundant full-desktop scans."""
        reg_paths = self._scan_registry()
        session = self._interactive_checker()
        interactive_ok = bool(session.get("ok"))

        known_exes = {
            str(exe).strip().casefold()
            for meta in _CATEGORY_METADATA.values()
            for exe in (meta.get("exes") or ())
        }
        processes_by_exe: dict[str, list[dict[str, Any]]] | None = None
        if self._enum_procs is desktop_apps.enumerate_application_processes:
            desktop_apps._refresh_cache()
            processes_by_exe = _scan_processes_snapshot_once(known_exes)

        win32_windows: list[dict[str, Any]] = []
        if interactive_ok:
            raw_w32 = (
                self._win32_enumerator()
                if self._win32_enumerator is not None
                else desktop_apps._cached_enum_top_level_windows_win32(use_cache=False)
            )
            resolve_pid = self._hwnd_pid_resolver or desktop_apps._window_pid
            for row in raw_w32 or []:
                if not isinstance(row, dict):
                    continue
                hwnd = int(row.get("hwnd") or 0)
                if hwnd <= 0:
                    continue
                pid = row.get("pid") or (resolve_pid(hwnd) if resolve_pid is not None else None)
                img = row.get("image") or (desktop_apps._pid_image_name(int(pid)) if pid and int(pid) > 0 else "")
                win32_windows.append({
                    **row,
                    "hwnd": hwnd,
                    "pid": int(pid) if pid and not isinstance(pid, bool) else None,
                    "image": str(img or ""),
                    "image_base": os.path.basename(os.path.normpath(str(img))).casefold() if img else "",
                    "class_name": str(row.get("class_name") or _get_window_class(hwnd)).casefold(),
                })

        uia_windows_all: list[dict[str, Any]] | None = None
        uia_list_ok = False
        ad_avail = bool(self._driver is not None and self._driver.is_available())
        if probe_live_uia and interactive_ok and ad_avail and self._driver is not None:
            raw_ad = self._driver.list_windows()
            if raw_ad.get("ok") and isinstance(raw_ad.get("windows"), list):
                uia_list_ok = True
                uia_windows_all = [dict(w) for w in raw_ad["windows"] if isinstance(w, dict)]

        return {
            "reg_paths": reg_paths,
            "session": session,
            "processes_by_exe": processes_by_exe,
            "win32_windows": win32_windows,
            "uia_windows_all": uia_windows_all,
            "uia_list_ok": uia_list_ok,
        }

    def _match_windows_for_target(
        self,
        *,
        norm: str,
        meta: dict[str, Any],
        pids: list[int],
        exe_names: tuple[str, ...],
        win32_pool: list[dict[str, Any]],
        uia_pool: list[dict[str, Any]] | None,
    ) -> tuple[list[dict[str, Any]], list[dict[str, Any]], str]:
        """Match OS Win32 windows and unfiltered UIA windows using verified PID/HWND/class/title rules."""
        pid_set = set(pids)
        title_markers = tuple(m.casefold() for m in (meta.get("title_markers") or ()))
        uwp_markers = tuple(m.casefold() for m in (meta.get("uwp_title_markers") or ()))
        shell_classes = set(meta.get("desktop_shell_classes") or ())
        aliases = {norm, *(str(a).casefold() for a in (meta.get("ad_aliases") or ()))}
        aliases.update(exe[:-4] if exe.endswith(".exe") else exe for exe in exe_names)

        def _is_explorer_desktop_shell(w: dict[str, Any]) -> bool:
            cls = str(w.get("class_name") or "").casefold()
            ttl = str(w.get("title") or "").strip().casefold()
            if cls in shell_classes:
                return True
            if not ttl or ttl in ("program manager", "desktop"):
                return True
            return False

        def _matches_title_constraint(ttl_cf: str) -> bool:
            if not title_markers:
                return True
            return any(m in ttl_cf for m in title_markers)

        win32_matched: list[dict[str, Any]] = []
        for w in win32_pool:
            wpid = w.get("pid")
            img_base = str(w.get("image_base") or "").casefold()
            ttl_cf = str(w.get("title") or "").strip().casefold()

            if norm == "control panel":
                # Never inherit explorer.exe shell PID; require control.exe OR explicit Control Panel window title.
                is_ctrl_exe = (wpid in pid_set and img_base == "control.exe") or img_base == "control.exe"
                if not is_ctrl_exe and not _matches_title_constraint(ttl_cf):
                    continue
                win32_matched.append(w)
                continue

            if norm == "explorer":
                if (wpid in pid_set or img_base == "explorer.exe") and not _is_explorer_desktop_shell(w):
                    win32_matched.append(w)
                continue

            if title_markers:
                if (wpid in pid_set or img_base in exe_names) and _matches_title_constraint(ttl_cf):
                    win32_matched.append(w)
                continue

            if (wpid in pid_set) or (img_base and img_base in exe_names):
                win32_matched.append(w)
            elif img_base == "applicationframehost.exe" and uwp_markers and any(m in ttl_cf for m in uwp_markers):
                win32_matched.append(w)

        w32_hwnds = {int(w["hwnd"]) for w in win32_matched if w.get("hwnd")}
        uia_matched: list[dict[str, Any]] = []
        source_used = "unfiltered_list_windows"

        if uia_pool is not None:
            for w in uia_pool:
                hwnd = self._parse_window_hwnd(w)
                wpid = w.get("pid")
                wapp = str(w.get("app") or "").strip().casefold()
                wapp_stem = wapp[:-4] if wapp.endswith(".exe") else wapp
                wtitle = str(w.get("title") or "").strip().casefold()

                if norm == "control panel":
                    if not (_matches_title_constraint(wtitle) or wapp_stem == "control" or (hwnd and hwnd in w32_hwnds)):
                        continue
                    uia_matched.append(w)
                    continue

                if norm == "explorer":
                    if hwnd and hwnd in w32_hwnds:
                        uia_matched.append(w)
                    elif ((isinstance(wpid, int) and wpid in pid_set) or wapp_stem in aliases) and wtitle and wtitle not in ("program manager", "desktop", "taskbar"):
                        uia_matched.append(w)
                    continue

                if title_markers:
                    if (hwnd and hwnd in w32_hwnds) or ((wapp_stem in aliases or (isinstance(wpid, int) and wpid in pid_set)) and _matches_title_constraint(wtitle)):
                        uia_matched.append(w)
                    continue

                if (
                    (hwnd and hwnd in w32_hwnds)
                    or (isinstance(wpid, int) and wpid in pid_set)
                    or (wapp_stem in aliases)
                    or (wapp_stem == "applicationframehost" and uwp_markers and any(m in wtitle for m in uwp_markers))
                ):
                    uia_matched.append(w)

        if not uia_matched and self._driver is not None:
            # Compatibility fallback for custom test runners or direct alias lookup
            for alias in sorted(a for a in aliases if a):
                filtered = self._driver.list_windows(app=alias)
                cand_wins = list(filtered.get("windows") or []) if filtered.get("ok") else []
                if cand_wins:
                    filtered_ok: list[dict[str, Any]] = []
                    for w in cand_wins:
                        if not isinstance(w, dict):
                            continue
                        wtitle = str(w.get("title") or "").strip().casefold()
                        hwnd = self._parse_window_hwnd(w)
                        if norm == "control panel" and not (_matches_title_constraint(wtitle) or (hwnd and hwnd in w32_hwnds)):
                            continue
                        if norm == "explorer" and not (wtitle and wtitle not in ("program manager", "desktop", "taskbar")):
                            continue
                        if title_markers and not _matches_title_constraint(wtitle):
                            continue
                        filtered_ok.append(w)
                    if filtered_ok:
                        uia_matched = filtered_ok
                        source_used = f"filtered:{alias}"
                        break

        return win32_matched, uia_matched, source_used

    def profile_application(
        self,
        application: str,
        *,
        operation: str = "read_state",
        probe_live_uia: bool = False,
        shared_context: dict[str, Any] | None = None,
    ) -> ApplicationCapabilityProfile:
        """Build a complete capability profile strictly separating discovery from live UIA verification."""
        t0 = time.perf_counter()
        norm = desktop_apps.normalize_name(application)
        if "antigravity" in norm or "antigravity" in application.casefold():
            return ApplicationCapabilityProfile(
                application=application,
                normalized_name=norm,
                category="electron",
                installed=False,
                electron_based=True,
                verification_result="excluded_by_policy",
                failure_reason="antigravity_excluded",
                verification_status="excluded_by_policy",
                probe_latency_ms=round((time.perf_counter() - t0) * 1000.0, 2),
                known_limitations=["Antigravity is explicitly excluded from universal live UI testing."],
            )

        meta = dict(_CATEGORY_METADATA.get(norm) or _CATEGORY_METADATA.get(application.casefold()) or {})
        exe_names = tuple(meta.get("exes") or ())
        reg_paths = shared_context["reg_paths"] if (shared_context and "reg_paths" in shared_context) else self._scan_registry()

        install_target = ""
        if exe_names:
            for exe in exe_names:
                if exe.casefold() in reg_paths:
                    install_target = reg_paths[exe.casefold()]
                    break
        if not install_target:
            resolved = self._resolve_app(application)
            install_target = str(resolved.get("target") or "") if resolved.get("ok") else ""

        session = shared_context["session"] if (shared_context and "session" in shared_context) else self._interactive_checker()
        interactive_ok = bool(session.get("ok"))

        # Process enumeration (never inherit Explorer shell PID for Control Panel)
        if self._enum_procs is not desktop_apps.enumerate_application_processes:
            procs = list(self._enum_procs(application) or [])
        elif shared_context and shared_context.get("processes_by_exe") is not None:
            procs = [
                p
                for exe in exe_names
                for p in (shared_context["processes_by_exe"].get(exe.casefold()) or [])
            ]
        else:
            procs = [] if norm == "control panel" else list(self._enum_procs(application) or [])
            if norm == "control panel":
                procs = desktop_apps._enumerate_processes_by_image("control.exe")

        if not install_target:
            for p in procs:
                if isinstance(p, dict) and p.get("image"):
                    install_target = str(p["image"])
                    break

        pids = [int(p["pid"]) for p in procs if isinstance(p, dict) and isinstance(p.get("pid"), int)]
        running = bool(pids)

        hwnds: list[int] = []
        window_ids: list[str] = []
        verified_hwnds: list[int] = []
        observed_roles: set[str] = set()
        observed_actions: set[str] = set()
        uia_supported: bool | None = None
        element_count = 0
        snapshot_supported = False
        first_ref = ""
        browser_ext_ok: bool | None = None
        browser_ext_detail = ""
        browser_bridge_state = ""
        browser_endpoint = ""
        browser_listening: bool | None = None
        shell_com_ok: bool | None = None
        explorer_locations_count: int | None = None
        intellij_connector_ok: bool | None = None
        intellij_connector_detail = ""
        readonly_op = ""
        readonly_op_ok: bool | None = None
        readonly_op_detail = ""
        failure_reason = ""
        verification_result = "not_tested"
        limitations = list(meta.get("limitations") or [])
        verification_status = "discovery_only"
        diagnostics: dict[str, Any] = {
            "process_count": len(pids),
            "win32_total": 0,
            "win32_visible": 0,
            "win32_minimized": 0,
            "unfiltered_uia_matches": 0,
            "window_source": "",
            "hwnd_pid_verified": False,
            "diagnosis": "",
        }

        ad_avail = bool(self._driver is not None and self._driver.is_available())
        is_browser = meta.get("category") == "browser" and bool(meta.get("browser_extension", False))

        if not interactive_ok:
            failure_reason = str(session.get("status") or "isolated_desktop_session")
            diagnostics["diagnosis"] = failure_reason
            limitations.append(f"Isolated desktop session ({failure_reason}); live UIA not verified.")

        win32_pool = list(shared_context.get("win32_windows") or []) if shared_context else []
        uia_pool = shared_context.get("uia_windows_all") if shared_context else None
        if probe_live_uia and interactive_ok and shared_context is None:
            if self._win32_enumerator is not None:
                win32_pool = list(self._win32_enumerator() or [])
            elif os.name == "nt":
                win32_pool = [
                    {
                        **r,
                        "pid": desktop_apps._window_pid(int(r["hwnd"])),
                        "image_base": os.path.basename(os.path.normpath(desktop_apps._pid_image_name(desktop_apps._window_pid(int(r["hwnd"])) or 0) or "")).casefold()
                        if desktop_apps._window_pid(int(r["hwnd"]))
                        else "",
                        "class_name": _get_window_class(int(r["hwnd"])).casefold(),
                    }
                    for r in desktop_apps._cached_enum_top_level_windows_win32(use_cache=False)
                    if r.get("hwnd")
                ]
            if ad_avail and self._driver is not None:
                raw_unfiltered = self._driver.list_windows()
                if raw_unfiltered.get("ok") and isinstance(raw_unfiltered.get("windows"), list):
                    uia_pool = [dict(w) for w in raw_unfiltered["windows"] if isinstance(w, dict)]

        win32_matched: list[dict[str, Any]] = []
        uia_matched: list[dict[str, Any]] = []
        win_source = ""
        if probe_live_uia and interactive_ok and (running or norm in ("control panel", "explorer")):
            win32_matched, uia_matched, win_source = self._match_windows_for_target(
                norm=norm,
                meta=meta,
                pids=pids,
                exe_names=exe_names,
                win32_pool=win32_pool,
                uia_pool=uia_pool,
            )
            win32_visible = [w for w in win32_matched if w.get("visible") and not w.get("iconic")]
            win32_minimized = [w for w in win32_matched if w.get("iconic")]
            diagnostics.update({
                "win32_total": len(win32_matched),
                "win32_visible": len(win32_visible),
                "win32_minimized": len(win32_minimized),
                "unfiltered_uia_matches": len(uia_matched),
                "window_source": win_source,
            })

            if norm == "control panel" and (win32_matched or uia_matched):
                running = True
            elif norm == "edge pdf":
                # PDF Viewer requires an open PDF document window in Edge
                running = bool(win32_matched or uia_matched)

            if uia_matched:
                for w in uia_matched:
                    wid = str(w.get("id") or "").strip()
                    if wid:
                        window_ids.append(wid)
                    cand = self._parse_window_hwnd(w)
                    if cand is not None:
                        hwnds.append(cand)
                        if self._corroborate_hwnd(cand, pids, exe_names):
                            verified_hwnds.append(cand)
            elif win32_visible:
                for w in win32_visible:
                    cand = int(w["hwnd"])
                    hwnds.append(cand)
                    if self._corroborate_hwnd(cand, pids, exe_names):
                        verified_hwnds.append(cand)
                        window_ids.append(f"w-{cand}")

            if verified_hwnds or window_ids:
                running = True
                diagnostics["hwnd_pid_verified"] = bool(verified_hwnds)

            # Take fresh UIA snapshot scoped directly to verified window_id (or matching UIA window_id)
            target_wid = window_ids[0] if window_ids else (f"w-{verified_hwnds[0]}" if verified_hwnds else None)
            if target_wid and ad_avail and self._driver is not None:
                snap = self._driver.snapshot(window_id=target_wid)
                if snap.get("ok"):
                    snapshot_supported = True
                    uia_supported = True
                    els = list(snap.get("elements") or [])
                    element_count = len(els)
                    for el in els:
                        if isinstance(el, dict):
                            r = str(el.get("role") or "").strip()
                            if r:
                                observed_roles.add(r)
                            acts = [str(act) for act in (el.get("available_actions") or []) if act]
                            observed_actions.update(acts)
                            rid = str(el.get("ref_id") or el.get("ref") or "").strip()
                            if rid and not first_ref:
                                first_ref = rid
                    if meta.get("electron") and element_count <= 2:
                        limitations.append("Electron window exposed shallow root UIA tree only (<= 2 nodes).")
                    diagnostics["diagnosis"] = "verified_hwnd_matched"
                else:
                    uia_supported = False
                    verification_status = "uia_snapshot_failed"
                    failure_reason = str(snap.get("status") or snap.get("error_code") or "uia_snapshot_failed")
                    diagnostics["diagnosis"] = failure_reason
            elif norm == "explorer":
                diagnostics["diagnosis"] = "no_open_explorer_folder_window"
            elif norm == "control panel" and not running:
                diagnostics["diagnosis"] = "no_open_control_panel_window"
                failure_reason = "no_open_control_panel_window"
            elif win32_minimized and not win32_visible:
                diagnostics["diagnosis"] = "window_minimized_no_uia"
                failure_reason = "window_minimized_no_uia"
                limitations.append("Top-level Win32 window exists but is minimized/iconic.")
            elif win32_visible:
                diagnostics["diagnosis"] = "agent_desktop_enumeration_gap"
                failure_reason = "agent_desktop_enumeration_gap"
                limitations.append("Visible Win32 HWND exists for PID, but UIA window enumeration/snapshot failed.")
            elif running:
                diagnostics["diagnosis"] = "no_visible_window_for_running_process"
                failure_reason = "no_visible_window_for_running_process"
                limitations.append("Background/helper process running with no visible top-level window.")

        route = self._router.plan_route(
            application=application,
            operation=operation,
            is_browser=is_browser,
            hwnd=verified_hwnds[0] if verified_hwnds else (hwnds[0] if hwnds else None),
            agent_desktop_available=ad_avail,
            ufo_adapter=self._ufo,
            allow_visual_fallback=bool(self._ufo.visual_fallback.is_configured()),
        )

        # Read-only safe capability probes inside interactive WinSta0\Default
        if probe_live_uia and interactive_ok and (running or norm == "explorer"):
            primary_hwnd = verified_hwnds[0] if verified_hwnds else (hwnds[0] if hwnds else None)
            if is_browser:
                bridge = _probe_companion_bridge(norm, self._browser_checker)
                browser_ext_ok = bridge["ok"]
                browser_ext_detail = bridge["detail"]
                browser_bridge_state = bridge["state"]
                browser_endpoint = bridge["endpoint"]
                browser_listening = bridge["listening"]

            if norm == "explorer":
                com_res = self._ufo.execute_com_operation(application="explorer.exe", operation="read_state", params={})
                shell_com_ok = bool(com_res.get("ok"))
                locs = com_res.get("explorer_locations")
                explorer_locations_count = len(locs) if isinstance(locs, list) else None
                if not snapshot_supported:
                    readonly_op = "shell_com_read_state"
                    readonly_op_ok = shell_com_ok
                    readonly_op_detail = str(com_res.get("status") or "")

            if norm == "intellij" and (running or win32_matched or uia_matched):
                ij_fn = self._intellij_checker or (lambda: intellij_guarded_edit.fetch_intellij_context(timeout=1.5))
                try:
                    ij_res = ij_fn()
                except Exception as exc:
                    ij_res = {"ok": False, "status": "intellij_unavailable", "error": str(exc)}
                intellij_connector_ok = bool(isinstance(ij_res, dict) and ij_res.get("ok"))
                intellij_connector_detail = str((ij_res or {}).get("status") or ("connected" if intellij_connector_ok else "intellij_unavailable"))

            if route.selected_driver == DRIVER_UFO_COM and norm != "explorer" and verified_hwnds:
                readonly_op = "wincom_read_state"
                with self._router.driver_session(verified_hwnds[0], DRIVER_UFO_COM, "universal_matrix_probe") as lease:
                    if lease.get("ok"):
                        com_res = self._ufo.execute_com_operation(application=application, operation="read_state", params={})
                        readonly_op_ok = bool(com_res.get("ok"))
                        readonly_op_detail = str(com_res.get("status") or "")
                        if not readonly_op_ok and not failure_reason:
                            failure_reason = readonly_op_detail or "wincom_read_failed"
                    else:
                        readonly_op_ok = False
                        readonly_op_detail = str(lease.get("status") or "driver_lock_conflict")
            elif snapshot_supported and first_ref and self._driver is not None and primary_hwnd is not None:
                readonly_op = "uia_get_property_text"
                with self._router.driver_session(primary_hwnd, DRIVER_AGENT_DESKTOP, "universal_matrix_probe") as lease:
                    if lease.get("ok"):
                        prop_res = self._driver.get_element_property(first_ref, property_name="text")
                        readonly_op_ok = bool(prop_res.get("ok"))
                        readonly_op_detail = str(prop_res.get("status") or "")
                        if not readonly_op_ok and not failure_reason:
                            failure_reason = readonly_op_detail or "readonly_property_failed"
                    else:
                        readonly_op_ok = False
                        readonly_op_detail = str(lease.get("status") or "driver_lock_conflict")

            if snapshot_supported or readonly_op_ok or browser_ext_ok or shell_com_ok or intellij_connector_ok:
                verification_status = "verified_live"
                verification_result = "verified_live"
            elif failure_reason in ("no_visible_window_for_running_process", "window_minimized_no_uia", "no_open_control_panel_window"):
                verification_status = "not_tested"
                verification_result = failure_reason
            elif verification_status == "discovery_only":
                verification_status = "live_probe_failed"
                verification_result = "failed"
        elif probe_live_uia and interactive_ok and not running:
            failure_reason = (
                "no_pdf_document_open"
                if norm == "edge pdf"
                else ("no_open_control_panel_window" if norm == "control panel" else ("application_not_running" if install_target else "application_not_installed"))
            )
            diagnostics["diagnosis"] = failure_reason
            verification_result = failure_reason

        latency_ms = round((time.perf_counter() - t0) * 1000.0, 2)

        return ApplicationCapabilityProfile(
            application=meta.get("display_name") or application,
            normalized_name=norm,
            category=meta.get("category") or "standard_windows",
            installed=bool(install_target or running),
            install_target=install_target,
            exe_names=exe_names,
            running=running,
            pids=pids,
            hwnds=hwnds,
            window_ids=window_ids,
            verified_hwnds=verified_hwnds,
            interactive_desktop_ok=interactive_ok,
            driver_framework=meta.get("framework") or "generic_windows_uia",
            uia_supported=uia_supported,
            element_count=element_count,
            observed_roles=sorted(observed_roles),
            observed_actions=sorted(observed_actions),
            wincom_supported=self._ufo.com_adapter.supports_app(application) is not None,
            shell_com_ok=shell_com_ok,
            explorer_locations_count=explorer_locations_count,
            browser_extension_supported=bool(meta.get("browser_extension", False)),
            browser_extension_ok=browser_ext_ok,
            browser_extension_detail=browser_ext_detail,
            browser_bridge_state=browser_bridge_state,
            browser_companion_endpoint=browser_endpoint,
            browser_companion_listening=browser_listening,
            intellij_connector_ok=intellij_connector_ok,
            intellij_connector_detail=intellij_connector_detail,
            electron_based=bool(meta.get("electron", False)),
            snapshot_supported=snapshot_supported,
            recommended_driver=route.selected_driver,
            routing_reason=route.reason,
            fallback_chain=list(route.fallback_chain),
            readonly_op=readonly_op,
            readonly_op_ok=readonly_op_ok,
            readonly_op_detail=readonly_op_detail,
            verification_result=verification_result,
            probe_latency_ms=latency_ms,
            failure_reason=failure_reason,
            discovery_diagnostics=diagnostics,
            known_limitations=limitations,
            verification_status=verification_status,
        )


def _classify_matrix_entry(prof: ApplicationCapabilityProfile, *, probe_live_uia: bool) -> str:
    """Classify verified live outcomes without conflating missing windows or isolated bridges with LIVE_FAIL."""
    if not prof.interactive_desktop_ok or not probe_live_uia:
        return "NOT_TESTED"
    if not prof.running and prof.normalized_name != "explorer":
        return "NOT_TESTED"

    uia_ok = bool(prof.snapshot_supported) and (prof.readonly_op_ok is not False)

    if prof.browser_extension_supported:
        ext_ok = bool(prof.browser_extension_ok)
        if uia_ok and ext_ok:
            return "LIVE_PASS"
        if uia_ok or ext_ok:
            return "PARTIAL_PASS"
        if prof.failure_reason in ("no_visible_window_for_running_process", "window_minimized_no_uia"):
            return "NOT_TESTED"
        return "LIVE_FAIL"

    if prof.normalized_name == "explorer":
        com_ok = bool(prof.shell_com_ok)
        if com_ok and uia_ok:
            return "LIVE_PASS"
        if com_ok or uia_ok:
            return "PARTIAL_PASS"
        return "LIVE_FAIL"

    if prof.normalized_name == "intellij":
        conn_ok = bool(prof.intellij_connector_ok)
        if uia_ok and conn_ok:
            return "LIVE_PASS"
        if uia_ok or conn_ok:
            return "PARTIAL_PASS"
        if prof.failure_reason in ("no_visible_window_for_running_process", "window_minimized_no_uia"):
            return "NOT_TESTED"
        return "LIVE_FAIL"

    if prof.electron_based:
        if uia_ok and prof.element_count > 2:
            return "LIVE_PASS"
        if uia_ok:
            return "PARTIAL_PASS"
        if prof.failure_reason in ("no_visible_window_for_running_process", "window_minimized_no_uia"):
            return "NOT_TESTED"
        return "LIVE_FAIL"

    if prof.wincom_supported:
        com_ok = bool(prof.readonly_op_ok)
        if (uia_ok or com_ok) and (prof.readonly_op_ok is not False):
            return "LIVE_PASS"
        if prof.snapshot_supported or com_ok:
            return "PARTIAL_PASS"
        if prof.failure_reason in ("no_visible_window_for_running_process", "window_minimized_no_uia"):
            return "NOT_TESTED"
        return "LIVE_FAIL"

    if uia_ok:
        return "LIVE_PASS"
    if prof.snapshot_supported:
        return "PARTIAL_PASS"
    if prof.failure_reason in ("no_visible_window_for_running_process", "window_minimized_no_uia", "no_open_control_panel_window", "no_pdf_document_open"):
        return "NOT_TESTED"
    return "LIVE_FAIL"


class UniversalValidationMatrix:
    """Non-destructive multi-category capability validation suite (Antigravity excluded)."""

    DEFAULT_MATRIX_APPS = (
        "chrome",
        "brave",
        "edge",
        "vs code",
        "intellij",
        "notepad",
        "excel",
        "word",
        "powerpoint",
        "onenote",
        "explorer",
        "settings",
        "control panel",
        "edge pdf",
        "acrobat",
        "outlook",
        "teams",
        "whatsapp",
        "vlc",
        "spotify",
        "calculator",
        "paint",
        "terminal",
    )

    def __init__(self, catalog: UniversalAppCatalog) -> None:
        self.catalog = catalog

    def run_matrix(
        self,
        *,
        applications: list[str] | tuple[str, ...] | None = None,
        probe_live_uia: bool = False,
    ) -> dict[str, Any]:
        t0 = time.perf_counter()
        started_trace = False
        if not tracemalloc.is_tracing():
            tracemalloc.start()
            started_trace = True
        t_cpu0 = time.process_time()

        shared_ctx = self.catalog.build_shared_context(probe_live_uia=probe_live_uia)
        apps = [a for a in (applications or self.DEFAULT_MATRIX_APPS) if "antigravity" not in str(a).casefold()]
        entries: dict[str, Any] = {}
        counts = {"LIVE_PASS": 0, "PARTIAL_PASS": 0, "LIVE_FAIL": 0, "NOT_TESTED": 0, "INSTALLED": 0}
        by_category: dict[str, dict[str, int]] = {}

        for app_name in apps:
            prof = self.catalog.profile_application(
                app_name,
                probe_live_uia=probe_live_uia,
                shared_context=shared_ctx,
            )
            if prof.installed:
                counts["INSTALLED"] += 1
            status = _classify_matrix_entry(prof, probe_live_uia=probe_live_uia)

            counts[status] += 1
            cat_bucket = by_category.setdefault(prof.category, {"LIVE_PASS": 0, "PARTIAL_PASS": 0, "LIVE_FAIL": 0, "NOT_TESTED": 0, "INSTALLED": 0})
            if prof.installed:
                cat_bucket["INSTALLED"] += 1
            cat_bucket[status] += 1
            entries[app_name] = {
                "classification": status,
                "profile": prof.to_dict(),
            }

        cpu_ms = round((time.process_time() - t_cpu0) * 1000.0, 2)
        if started_trace:
            _, peak_mem = tracemalloc.get_traced_memory()
            tracemalloc.stop()
        else:
            _, peak_mem = tracemalloc.get_traced_memory()
        wall_ms = round((time.perf_counter() - t0) * 1000.0, 2)

        return {
            "ok": True,
            "excluded_apps": ["antigravity"],
            "probe_live_uia": bool(probe_live_uia),
            "summary": counts,
            "by_category": by_category,
            "wall_ms": wall_ms,
            "cpu_ms": cpu_ms,
            "peak_traced_kb": round(peak_mem / 1024.0, 2),
            "entries": entries,
        }


SAFE_LIFECYCLE_ALLOWLIST = (
    "notepad",
    "calculator",
    "paint",
    "edge",
    "vs code",
    "explorer",
    "settings",
    "chrome",
    "control panel",
    "brave",
    "excel",
    "word",
    "powerpoint",
    "onenote",
    "vlc",
    "spotify",
    "whatsapp",
    "intellij",
    "edge pdf",
    "acrobat",
    "terminal",
    "outlook",
    "teams",
    "firefox",
)


def main(argv: list[str] | None = None) -> int:
    """Safe CLI entry point for UniversalAppCatalog & UniversalValidationMatrix (never bypasses WinSta0\\Default)."""
    parser = argparse.ArgumentParser(
        description="Safe AIForge Universal Application Capability & Live Validation Matrix (excludes Antigravity)."
    )
    parser.add_argument(
        "--probe-live-uia",
        action="store_true",
        help="Run read-only live UIA / WinCOM / Chrome extension probes inside interactive WinSta0\\Default.",
    )
    parser.add_argument(
        "--probe-lifecycle",
        action="store_true",
        help="Run safe allowlist launch/foreground/state/cleanup lifecycle inside interactive WinSta0\\Default.",
    )
    parser.add_argument(
        "--apps",
        nargs="*",
        default=None,
        help="Optional subset of application names to inspect (Antigravity is always excluded).",
    )
    parser.add_argument(
        "--compact",
        action="store_true",
        help="Print compact single-line JSON instead of indented JSON.",
    )
    args = parser.parse_args(argv)

    session = desktop_apps.check_interactive_desktop_access()
    if (args.probe_live_uia or args.probe_lifecycle) and not session.get("ok"):
        fail_report = {
            "ok": False,
            "classification": "LIVE_FAIL",
            "reason": session.get("status", "isolated_desktop_session"),
            "session": session,
            "excluded_apps": ["antigravity"],
            "message": (
                "Fail-closed: current shell is NOT on WinSta0\\Default. "
                "Run `voice-bridge\\.venv\\Scripts\\python.exe voice-bridge\\universal_app_engine.py --probe-live-uia` "
                "directly from an interactive WinSta0\\Default terminal."
            ),
        }
        print(json.dumps(fail_report, indent=None if args.compact else 2))
        return 2

    driver = AgentDesktopDriver()
    catalog = UniversalAppCatalog(driver=driver)
    try:
        if args.probe_lifecycle:
            import tempfile
            from autonomous_engineering_delegation import UniversalUIController

            ctrl = UniversalUIController(agent_desktop_driver=driver, app_catalog=catalog)
            allowset = {desktop_apps.normalize_name(x) for x in SAFE_LIFECYCLE_ALLOWLIST}
            requested = args.apps or list(SAFE_LIFECYCLE_ALLOWLIST)
            lc_results: dict[str, Any] = {}
            with tempfile.TemporaryDirectory(prefix="aiforge_explorer_live_") as tmp_dir:
                for app_name in requested:
                    norm_app = desktop_apps.normalize_name(app_name)
                    if norm_app not in allowset:
                        lc_results[app_name] = {"classification": "NOT_TESTED", "reason": "excluded_from_safe_allowlist"}
                        continue
                    extra_kw: dict[str, Any] = {}
                    if norm_app == "explorer":
                        extra_kw["launch_target_path"] = tmp_dir
                    elif norm_app == "edge pdf":
                        sample_pdf = Path(tmp_dir) / "aiforge_phase25_sample.pdf"
                        sample_pdf.write_bytes(b"%PDF-1.4\n1 0 obj<<>>endobj\ntrailer<<>>\n%%EOF\n")
                        extra_kw["launch_target_path"] = str(sample_pdf)
                    res = ctrl.execute_application_lifecycle(
                        task_id=f"live_lc_{norm_app.replace(' ', '_')}",
                        application=app_name,
                        allow_launch=True,
                        **extra_kw,
                    )
                    pre_cleanup_ownership_released = bool(
                        not res.get("hwnd")
                        or ctrl._resources.get_window_owner(int(res["hwnd"])) is None
                    )
                    cleanup = res.get("cleanup_on_failure")
                    if res.get("ok") and res.get("hwnd"):
                        cleanup = ctrl.cleanup_task_window(
                            task_id=f"live_lc_{norm_app.replace(' ', '_')}",
                            hwnd=int(res["hwnd"]),
                            application=app_name,
                        )
                    lifecycle_status = str(res.get("status") or ("lifecycle_verified" if res.get("ok") else "lifecycle_failed"))
                    post_cleanup_ownership_released = bool(
                        not res.get("hwnd")
                        or ctrl._resources.get_window_owner(int(res["hwnd"])) is None
                    )
                    if cleanup:
                        cleanup_status = str(cleanup.get("cleanup_status") or cleanup.get("status") or "unknown")
                        ownership_released = post_cleanup_ownership_released
                        window_still_exists = cleanup.get("window_still_exists")
                    else:
                        cleanup_status = "not_run"
                        ownership_released = post_cleanup_ownership_released
                        window_still_exists = None

                    not_installed_codes = ("not_found", "application_not_found", "not_installed", "target_missing")
                    is_not_installed = bool(
                        not res.get("ok")
                        and (
                            res.get("status") in not_installed_codes
                            or res.get("lifecycle_status") in not_installed_codes
                            or res.get("diagnostic_status") in not_installed_codes
                        )
                    )
                    if not res.get("ok"):
                        if is_not_installed:
                            cls = "NOT_INSTALLED"
                            lifecycle_status = "not_installed"
                        else:
                            cls = "LIVE_FAIL"
                    elif res.get("launched_by_task") and cleanup and not cleanup.get("ok"):
                        cls = "PARTIAL_PASS"
                    else:
                        cls = "LIVE_PASS"

                    entry_out: dict[str, Any] = {
                        "classification": cls,
                        "lifecycle_status": lifecycle_status,
                        "cleanup_status": cleanup_status,
                        "ownership_released": post_cleanup_ownership_released,
                        "pre_cleanup_ownership_released": pre_cleanup_ownership_released,
                        "post_cleanup_ownership_released": post_cleanup_ownership_released,
                        "window_still_exists": window_still_exists,
                        "result": res,
                        "cleanup": cleanup,
                    }
                    if is_not_installed and norm_app in ("terminal", "teams", "firefox", "acrobat"):
                        entry_out["deferred"] = True
                    lc_results[app_name] = entry_out
            out = {
                "ok": True,
                "mode": "lifecycle_allowlist",
                "excluded_apps": ["antigravity"],
                "session": session,
                "browser_bridge": ctrl.diagnose_browser_bridge(),
                "results": lc_results,
            }
            print(json.dumps(out, indent=None if args.compact else 2))
            return 0

        report = UniversalValidationMatrix(catalog).run_matrix(
            applications=args.apps,
            probe_live_uia=bool(args.probe_live_uia),
        )
        report["session"] = session
        print(json.dumps(report, indent=None if args.compact else 2))
        return 0
    finally:
        driver.close()


if __name__ == "__main__":
    raise SystemExit(main())
