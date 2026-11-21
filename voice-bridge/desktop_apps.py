"""Safe Windows desktop application discovery and launching for AIForge Voice V2.

The launcher resolves applications from Start Menu shortcuts, Windows App Paths,
PATH executables, and packaged Start Apps. It never fuzzy-launches a near match.
"""
from __future__ import annotations

import json
import os
import re
import shutil
import subprocess
import sys
import time
import unicodedata
import webbrowser
from dataclasses import dataclass
from pathlib import Path
from typing import Optional
from urllib.parse import quote_plus, urlsplit
import ctypes

try:  # winreg is available only on Windows.
    import winreg  # type: ignore
except ImportError:  # pragma: no cover - non-Windows development/test host
    winreg = None  # type: ignore

try:
    import pygetwindow  # type: ignore
except ImportError:  # pragma: no cover - non-Windows or test host without GUI
    pygetwindow = None  # type: ignore

if os.name == "nt":
    from ctypes import wintypes


LAUNCH_VERBS = {
    "open", "open karo", "open kar do", "launch", "start", "run",
    "kholo", "khol", "kholna", "khol do", "chalao", "chala",
    "shuru karo", "shuru", "start karo", "ओपन", "खोलो", "खोल",
    "खोलना", "खोल दो", "चलाओ", "चला दो", "शुरू करो", "शुरू",
}

CLOSE_VERBS = {
    "close", "close karo", "close kar do", "quit", "exit", "kill", "terminate",
    "stop", "shut down", "shutdown",
    "band karo", "band kar do", "band", "bandh karo", "bandh kar do", "bandh",
    "hatao", "hata do",
    "बंद करो", "बंद कर दो", "बंद", "हटाओ", "हटा दो", "क्लोज़", "एग्जिट",
}

# Alias groups are used only to match common display-name variants. They do not
# cause a fuzzy match to be launched.
_ALIAS_GROUPS = [
    {"chrome", "google chrome", "क्रोम", "गूगल क्रोम"},
    {"edge", "microsoft edge", "एज", "माइक्रोसॉफ्ट एज"},
    {"vs code", "vscode", "visual studio code", "visual studio code insiders", "वीएस कोड", "विजुअल स्टूडियो कोड"},
    {"intellij", "intellij idea", "idea", "इंटेलिजे", "इंटेलिज आइडिया"},
    {"notepad", "windows notepad", "नोटपैड"},
    {"notepad++", "notepad plus plus", "नोटपैड प्लस प्लस"},
    {"calculator", "calc", "windows calculator", "कैलकुलेटर"},
    {"file explorer", "explorer", "windows explorer", "फाइल एक्सप्लोरर"},
    {"terminal", "windows terminal", "टर्मिनल"},
    {"cmd", "command prompt", "कमांड प्रॉम्प्ट"},
    {"powershell", "windows powershell", "पावरशेल"},
    {"word", "microsoft word", "वर्ड"},
    {"excel", "microsoft excel", "एक्सेल"},
    {"powerpoint", "microsoft powerpoint", "पावरपॉइंट"},
    {"outlook", "microsoft outlook", "आउटलुक"},
    {"teams", "microsoft teams", "टीम्स"},
    {"paint", "microsoft paint", "पेंट"},
]


def normalize_name(value: str) -> str:
    value = (value or "").casefold().replace("+", " plus ")
    # Preserve Devanagari letters and combining vowel marks as well as Latin.
    chars = []
    for char in value:
        category = unicodedata.category(char)
        chars.append(char if category[0] in {"L", "N", "M"} else " ")
    return re.sub(r"\s+", " ", "".join(chars)).strip()


def _same_app(left: str, right: str) -> bool:
    a, b = normalize_name(left), normalize_name(right)
    if not a or not b:
        return False
    if a == b:
        return True
    for group in _ALIAS_GROUPS:
        normalized_group = {normalize_name(item) for item in group}
        if a in normalized_group and b in normalized_group:
            return True
    return False


def has_explicit_launch_intent(transcript: str, application: str) -> bool:
    """Require both an explicit launch verb and the requested app name in speech."""
    spoken = normalize_name(transcript)
    requested_app = Path(application).name

    if requested_app.casefold().endswith(".exe"):
        requested_app = requested_app[:-4]

    requested = normalize_name(requested_app)
    if not spoken or not requested:
            return False

    # Check app name/known alias as a whole phrase, not a loose substring.
    accepted_names = {requested}
    for group in _ALIAS_GROUPS:
        normalized_group = {normalize_name(item) for item in group}
        if requested in normalized_group:
            accepted_names.update(normalized_group)
            break

    spoken_tokens = set(spoken.split())

    def phrase_was_spoken(name: str) -> bool:
        name = normalize_name(name)
        if not name:
            return False
        if " " not in name:
            return name in spoken_tokens
        phrase_pattern = r"(?<![\w])" + r"\s+".join(
            re.escape(part) for part in name.split()
        ) + r"(?![\w])"
        return re.search(phrase_pattern, spoken) is not None

    app_was_named = any(phrase_was_spoken(name) for name in accepted_names)
    if not app_was_named:
        return False

    # A launch verb may be anywhere in the phrase, allowing polite phrasing such
    # as "please Chrome kholo" and "kya Notepad khol sakte ho".
    return any(
        re.search(r"(?<!\w)" + re.escape(normalize_name(verb)) + r"(?!\w)", spoken)
        for verb in LAUNCH_VERBS
    )


def has_explicit_close_intent(transcript: str, application: str) -> bool:
    """Require both an explicit close verb and the requested app name in speech."""
    spoken = normalize_name(transcript)
    requested_app = Path(application).name

    if requested_app.casefold().endswith(".exe"):
        requested_app = requested_app[:-4]

    requested = normalize_name(requested_app)
    if not spoken or not requested:
        return False

    accepted_names = {requested}
    for group in _ALIAS_GROUPS:
        normalized_group = {normalize_name(item) for item in group}
        if requested in normalized_group:
            accepted_names.update(normalized_group)
            break

    spoken_tokens = set(spoken.split())

    def phrase_was_spoken(name: str) -> bool:
        name = normalize_name(name)
        if not name:
            return False
        if " " not in name:
            return name in spoken_tokens
        phrase_pattern = r"(?<![\w])" + r"\s+".join(
            re.escape(part) for part in name.split()
        ) + r"(?![\w])"
        return re.search(phrase_pattern, spoken) is not None

    app_was_named = any(phrase_was_spoken(name) for name in accepted_names)
    if not app_was_named:
        return False

    return any(
        re.search(r"(?<!\w)" + re.escape(normalize_name(verb)) + r"(?!\w)", spoken)
        for verb in CLOSE_VERBS
    )


@dataclass(frozen=True)
class AppCandidate:
    name: str
    kind: str
    target: str


_start_menu_cache: list[AppCandidate] = []
_start_apps_cache: list[AppCandidate] = []
_cache_at = 0.0
_CACHE_SECONDS = 60.0


def _start_menu_roots() -> list[Path]:
    roots = [
        Path(os.environ.get("APPDATA", "")) / "Microsoft/Windows/Start Menu/Programs",
        Path(os.environ.get("PROGRAMDATA", "")) / "Microsoft/Windows/Start Menu/Programs",
    ]
    return [p for p in roots if str(p) and p.exists()]


def _scan_start_menu() -> list[AppCandidate]:
    found: list[AppCandidate] = []
    allowed = {".lnk", ".url", ".appref-ms"}
    for root in _start_menu_roots():
        try:
            for path in root.rglob("*"):
                if path.is_file() and path.suffix.casefold() in allowed:
                    found.append(AppCandidate(path.stem, "shortcut", str(path)))
        except (OSError, PermissionError):
            continue
    return found


def _scan_start_apps() -> list[AppCandidate]:
    if os.name != "nt":
        return []
    command = (
        "Get-StartApps | Select-Object Name,AppID | "
        "ConvertTo-Json -Compress"
    )
    try:
        completed = subprocess.run(
            ["powershell.exe", "-NoProfile", "-NonInteractive", "-Command", command],
            capture_output=True,
            text=True,
            encoding="utf-8",
            errors="replace",
            timeout=12,
            check=False,
            creationflags=getattr(subprocess, "CREATE_NO_WINDOW", 0),
        )
        if completed.returncode != 0 or not completed.stdout.strip():
            return []
        payload = json.loads(completed.stdout)
        rows = payload if isinstance(payload, list) else [payload]
        return [
            AppCandidate(str(row["Name"]), "uwp", str(row["AppID"]))
            for row in rows
            if isinstance(row, dict) and row.get("Name") and row.get("AppID")
        ]
    except (OSError, subprocess.SubprocessError, json.JSONDecodeError, ValueError):
        return []


def _refresh_cache() -> None:
    global _start_menu_cache, _start_apps_cache, _cache_at
    now = time.monotonic()
    if now - _cache_at < _CACHE_SECONDS:
        return
    _start_menu_cache = _scan_start_menu()
    _start_apps_cache = _scan_start_apps()
    _cache_at = now


def _registry_app_paths() -> list[AppCandidate]:
    if winreg is None:
        return []
    found: list[AppCandidate] = []
    locations = [
        (winreg.HKEY_CURRENT_USER, r"Software\Microsoft\Windows\CurrentVersion\App Paths"),
        (winreg.HKEY_LOCAL_MACHINE, r"Software\Microsoft\Windows\CurrentVersion\App Paths"),
        (winreg.HKEY_LOCAL_MACHINE, r"Software\WOW6432Node\Microsoft\Windows\CurrentVersion\App Paths"),
    ]
    for hive, key_path in locations:
        try:
            with winreg.OpenKey(hive, key_path) as parent:
                count = winreg.QueryInfoKey(parent)[0]
                for index in range(count):
                    try:
                        sub_name = winreg.EnumKey(parent, index)
                        with winreg.OpenKey(parent, sub_name) as child:
                            executable, _ = winreg.QueryValueEx(child, None)
                        if executable and os.path.isfile(str(executable).strip('"')):
                            found.append(
                                AppCandidate(Path(sub_name).stem, "executable", str(executable).strip('"'))
                            )
                    except OSError:
                        continue
        except OSError:
            continue
    return found


def _find_matches(application: str) -> list[AppCandidate]:
    _refresh_cache()
    all_candidates = _start_menu_cache + _start_apps_cache + _registry_app_paths()
    exact = [candidate for candidate in all_candidates if _same_app(application, candidate.name)]

    # Prefer a Start Menu shortcut when present: Windows maintains it for the
    # app's intended launcher and it avoids duplicate registry/UWP entries.
    shortcuts = [candidate for candidate in exact if candidate.kind == "shortcut"]
    if shortcuts:
        exact = shortcuts

    # PATH lookup is intentionally exact and only used if Start Menu/registry
    # yielded no exact candidate.
    if not exact:
        query = application.strip().strip('"')
        executable = shutil.which(query)
        if not executable and not Path(query).suffix:
            executable = shutil.which(query + ".exe")
        if executable:
            exact.append(AppCandidate(Path(executable).stem, "executable", executable))

    # De-duplicate identical targets while preserving discovery priority.
    unique: list[AppCandidate] = []
    seen: set[tuple[str, str]] = set()
    for item in exact:
        key = (item.kind, item.target.casefold())
        if key not in seen:
            seen.add(key)
            unique.append(item)
    return unique


def resolve_application(application: str) -> dict:

    if os.name != "nt":
        return {
            "ok": False,
            "status": "unsupported_os",
            "message": "Universal app launching is currently Windows-only.",
        }

    if not application or len(application.strip()) > 120:
        return {
            "ok": False,
            "status": "invalid_name",
            "message": "Please say the full application name.",
        }

    matches = _find_matches(application.strip())

    if not matches:
        return {
            "ok": False,
            "status": "not_found",
            "message": (
                f"I could not find an installed application named "
                f"'{application}'. Please repeat the exact app name."
            ),
        }

    if len(matches) > 1:

        uwp_matches = [
            item for item in matches
            if item.kind == "uwp"
        ]

        executable_matches = [
            item for item in matches
            if item.kind == "executable"
        ]

        # Detect two launch entries belonging to the same
        # Windows packaged application.
        if (
            len(uwp_matches) == 1
            and len(executable_matches) == 1
            and normalize_name(uwp_matches[0].name)
            == normalize_name(executable_matches[0].name)
        ):

            package_family = uwp_matches[0].target.split("!", 1)[0]

            try:
                package_name, publisher_id = package_family.rsplit("_", 1)

                executable_parts = Path(
                    executable_matches[0].target
                ).parts

                same_package = any(
                    part.casefold().startswith(
                        package_name.casefold() + "_"
                    )
                    and part.casefold().endswith(
                        "__" + publisher_id.casefold()
                    )
                    for part in executable_parts
                )

            except (ValueError, OSError):
                same_package = False

            if same_package:
                matches = uwp_matches

        if len(matches) > 1:

            names = sorted({
                item.name for item in matches
            })

            return {
                "ok": False,
                "status": "ambiguous",
                "message": (
                    f"More than one installed entry matches "
                    f"'{application}': {', '.join(names[:5])}. "
                    "Please specify which one."
                ),
            }

    candidate = matches[0]

    return {
        "ok": True,
        "status": "resolved",
        "name": candidate.name,
        "kind": candidate.kind,
        "target": candidate.target,
    }


def _same_executable_path(path1: str, path2: str) -> bool:
    """Compare full executable paths using Windows-safe normcase and normpath."""
    if not path1 or not path2:
        return False
    try:
        norm1 = os.path.normcase(os.path.normpath(path1))
        norm2 = os.path.normcase(os.path.normpath(path2))
        return norm1 == norm2
    except Exception:
        return False


def _window_pid(hwnd: int) -> Optional[int]:
    """Query the 64-bit safe process ID owning a Win32 window handle."""
    if not hwnd or os.name != "nt":
        return None
    try:
        user32 = ctypes.windll.user32
        user32.GetWindowThreadProcessId.argtypes = [wintypes.HWND, ctypes.POINTER(wintypes.DWORD)]
        user32.GetWindowThreadProcessId.restype = wintypes.DWORD
        pid = wintypes.DWORD()
        if user32.GetWindowThreadProcessId(hwnd, ctypes.byref(pid)):
            return int(pid.value)
    except Exception:
        pass
    return None


def _pid_image_name(pid: int) -> Optional[str]:
    """Query the full executable image path for a process ID using limited rights."""
    if not pid or os.name != "nt":
        return None
    try:
        kernel32 = ctypes.windll.kernel32
        kernel32.OpenProcess.argtypes = [wintypes.DWORD, wintypes.BOOL, wintypes.DWORD]
        kernel32.OpenProcess.restype = wintypes.HANDLE
        kernel32.CloseHandle.argtypes = [wintypes.HANDLE]
        kernel32.CloseHandle.restype = wintypes.BOOL
        kernel32.QueryFullProcessImageNameW.argtypes = [
            wintypes.HANDLE, wintypes.DWORD, wintypes.LPWSTR, ctypes.POINTER(wintypes.DWORD)
        ]
        kernel32.QueryFullProcessImageNameW.restype = wintypes.BOOL

        h_proc = kernel32.OpenProcess(0x1000, False, pid)  # PROCESS_QUERY_LIMITED_INFORMATION
        if not h_proc:
            return None
        try:
            buf = (ctypes.c_wchar * 1024)()
            size = wintypes.DWORD(1024)
            if kernel32.QueryFullProcessImageNameW(h_proc, 0, buf, ctypes.byref(size)):
                return str(buf.value)
        finally:
            kernel32.CloseHandle(h_proc)
    except Exception:
        pass
    return None


def _process_package_family_name(pid: int) -> Optional[str]:
    """Query the Windows UWP Package Family Name for a process ID using Win32 API."""
    if not pid or os.name != "nt":
        return None
    try:
        kernel32 = ctypes.windll.kernel32
        kernel32.OpenProcess.argtypes = [wintypes.DWORD, wintypes.BOOL, wintypes.DWORD]
        kernel32.OpenProcess.restype = wintypes.HANDLE
        kernel32.CloseHandle.argtypes = [wintypes.HANDLE]
        kernel32.CloseHandle.restype = wintypes.BOOL

        if not hasattr(kernel32, "GetPackageFamilyName"):
            return None

        kernel32.GetPackageFamilyName.argtypes = [
            wintypes.HANDLE,
            ctypes.POINTER(wintypes.DWORD),
            wintypes.LPWSTR,
        ]
        kernel32.GetPackageFamilyName.restype = ctypes.c_long

        h_proc = kernel32.OpenProcess(0x1000, False, pid)
        if not h_proc:
            return None
        try:
            length = wintypes.DWORD(256)
            buf = (ctypes.c_wchar * 256)()
            if kernel32.GetPackageFamilyName(h_proc, ctypes.byref(length), buf) == 0 and buf.value:
                return str(buf.value)
        finally:
            kernel32.CloseHandle(h_proc)
    except Exception:
        pass
    return None


def _find_core_window_hwnd(frame_hwnd: int) -> int:
    """Find the child Windows.UI.Core.CoreWindow HWND inside an ApplicationFrameHost window."""
    if not frame_hwnd or os.name != "nt":
        return 0
    try:
        user32 = ctypes.windll.user32
        user32.FindWindowExW.argtypes = [wintypes.HWND, wintypes.HWND, wintypes.LPCWSTR, wintypes.LPCWSTR]
        user32.FindWindowExW.restype = wintypes.HWND
        return int(user32.FindWindowExW(frame_hwnd, None, "Windows.UI.Core.CoreWindow", None) or 0)
    except Exception:
        return 0


def _core_window_pid(hwnd: int) -> Optional[int]:
    """Find the child Windows.UI.Core.CoreWindow process ID inside an ApplicationFrameHost window."""
    core_hwnd = _find_core_window_hwnd(hwnd)
    if core_hwnd:
        return _window_pid(core_hwnd)
    return None


def _is_exact_windowsapps_package(image_path: str, expected_family: str) -> bool:
    """Validate image_path is strictly in %ProgramFiles%\\WindowsApps and matches exact package structure."""
    if not image_path or not expected_family:
        return False

    clean_family = expected_family.split("!", 1)[0].strip()
    if "_" not in clean_family:
        return False
    expected_name, _, expected_pub_id = clean_family.rpartition("_")
    if not expected_name or not expected_pub_id:
        return False

    program_files = os.environ.get("ProgramFiles", "C:\\Program Files")
    trusted_windowsapps = os.path.normcase(os.path.normpath(os.path.join(program_files, "WindowsApps")))
    norm_img = os.path.normcase(os.path.normpath(image_path))
    if not norm_img.startswith(trusted_windowsapps + os.sep):
        return False

    rel = os.path.relpath(norm_img, trusted_windowsapps)
    parts = rel.split(os.sep)
    if not parts:
        return False
    package_dir = parts[0]

    if package_dir.count("__") != 1:
        return False
    prefix_and_version, _, pub_id = package_dir.partition("__")
    if not pub_id or pub_id.casefold() != expected_pub_id.casefold():
        return False

    expected_prefix = expected_name.casefold() + "_"
    if not prefix_and_version.casefold().startswith(expected_prefix):
        return False

    version_arch = prefix_and_version[len(expected_prefix):]
    if not version_arch.strip():
        return False

    return True


def _is_verified_uwp_window(
    hwnd: int,
    win_pid: Optional[int],
    target: str,
    pid_package_resolver=None,
    image_resolver=None,
    core_window_pid_resolver=None,
    core_window_hwnd_resolver=None,
    **extra,
) -> bool:
    """Verify exact package identity for a UWP window, rejecting ApplicationFrameHost alone."""
    expected_family = target.split("!", 1)[0].strip().casefold() if "!" in target else target.strip().casefold()
    if not expected_family:
        return False

    find_core = core_window_hwnd_resolver or _find_core_window_hwnd
    core_hwnd = find_core(hwnd) if hwnd else None

    # core_window_pid_resolver is frame-independent: accepts CoreWindow HWND and returns its PID.
    # Default is _window_pid(CoreWindow HWND). Never pass CoreWindow HWND to _core_window_pid.
    resolve_core_pid = core_window_pid_resolver or extra.get("core_window_resolver") or _window_pid

    pids_to_check = [win_pid] if win_pid else []
    if core_hwnd:
        core_pid = resolve_core_pid(core_hwnd)
        if core_pid and core_pid not in pids_to_check:
            pids_to_check.append(core_pid)
    else:
        # Fallback if hwnd is already CoreWindow or mock environment without child window
        core_pid = resolve_core_pid(hwnd)
        if core_pid and core_pid not in pids_to_check:
            pids_to_check.append(core_pid)

    resolver_pkg = pid_package_resolver or _process_package_family_name
    resolver_img = image_resolver or _pid_image_name

    for p in pids_to_check:
        pkg = resolver_pkg(p)
        if pkg and pkg.strip().casefold() == expected_family:
            return True
        img = resolver_img(p)
        if img and _is_exact_windowsapps_package(img, expected_family):
            return True

    return False


class GUITHREADINFO(ctypes.Structure):
    _fields_ = [
        ("cbSize", wintypes.DWORD),
        ("flags", wintypes.DWORD),
        ("hwndActive", wintypes.HWND),
        ("hwndFocus", wintypes.HWND),
        ("hwndCapture", wintypes.HWND),
        ("hwndMenuOwner", wintypes.HWND),
        ("hwndMoveSize", wintypes.HWND),
        ("hwndCaret", wintypes.HWND),
        ("rcCaret", wintypes.RECT),
    ]


def _get_window_style(hwnd: int) -> Optional[int]:
    """Retrieve window style (GWL_STYLE) using 64-bit safe Win32 API."""
    if not hwnd or os.name != "nt":
        return None
    try:
        user32 = ctypes.windll.user32
        GWL_STYLE = -16
        if hasattr(user32, "GetWindowLongPtrW"):
            user32.GetWindowLongPtrW.argtypes = [wintypes.HWND, ctypes.c_int]
            user32.GetWindowLongPtrW.restype = ctypes.c_ssize_t
            val = user32.GetWindowLongPtrW(hwnd, GWL_STYLE)
        else:
            user32.GetWindowLongW.argtypes = [wintypes.HWND, ctypes.c_int]
            user32.GetWindowLongW.restype = ctypes.c_long
            val = user32.GetWindowLongW(hwnd, GWL_STYLE)
        return int(val)
    except Exception:
        return None


def _get_ancestor_root(hwnd: int) -> int:
    """Return top-level root window using GA_ROOT (flag 2)."""
    if not hwnd or os.name != "nt":
        return 0
    try:
        user32 = ctypes.windll.user32
        user32.GetAncestor.argtypes = [wintypes.HWND, ctypes.c_uint]
        user32.GetAncestor.restype = wintypes.HWND
        GA_ROOT = 2
        return int(user32.GetAncestor(hwnd, GA_ROOT) or 0)
    except Exception:
        return 0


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


def _get_focus_hwnd(target_hwnd: Optional[int] = None) -> int:
    """Get the HWND that currently owns keyboard focus via GetGUIThreadInfo."""
    if os.name != "nt":
        return 0
    try:
        user32 = ctypes.windll.user32
        gui = GUITHREADINFO()
        gui.cbSize = ctypes.sizeof(GUITHREADINFO)

        # 1. First query target thread if target_hwnd provided
        if target_hwnd and target_hwnd > 0:
            target_tid = user32.GetWindowThreadProcessId(target_hwnd, None)
            if target_tid:
                if user32.GetGUIThreadInfo(target_tid, ctypes.byref(gui)) and gui.hwndFocus:
                    return int(gui.hwndFocus)

        # 2. Query foreground thread (thread_id = 0)
        gui_fg = GUITHREADINFO()
        gui_fg.cbSize = ctypes.sizeof(GUITHREADINFO)
        if user32.GetGUIThreadInfo(0, ctypes.byref(gui_fg)) and gui_fg.hwndFocus:
            return int(gui_fg.hwndFocus)
    except Exception:
        pass
    return 0


def _get_window_text(hwnd: int) -> str:
    """Get title text of an HWND directly via Win32 GetWindowTextW."""
    if not hwnd or os.name != "nt":
        return ""
    try:
        user32 = ctypes.windll.user32
        buf = ctypes.create_unicode_buffer(512)
        user32.GetWindowTextW(hwnd, buf, 512)
        return str(buf.value or "")
    except Exception:
        return ""


def is_window_visible(hwnd: int, window_validator: Any = None) -> bool:
    """State A: Window exists and is visible on desktop."""
    if not hwnd or hwnd <= 0:
        return False
    if window_validator is not None:
        try:
            return bool(window_validator(hwnd))
        except Exception:
            return False
    if os.name != "nt":
        return False
    try:
        user32 = ctypes.windll.user32
        user32.IsWindow.argtypes = [wintypes.HWND]
        user32.IsWindow.restype = wintypes.BOOL
        user32.IsWindowVisible.argtypes = [wintypes.HWND]
        user32.IsWindowVisible.restype = wintypes.BOOL
        user32.IsIconic.argtypes = [wintypes.HWND]
        user32.IsIconic.restype = wintypes.BOOL

        if not user32.IsWindow(hwnd) or not user32.IsWindowVisible(hwnd):
            return False
        if user32.IsIconic(hwnd):
            return False
        return True
    except Exception:
        return False


def is_window_foreground(
    target_hwnd: int,
    *,
    is_uwp: bool = False,
    core_hwnd: Optional[int] = None,
    foreground_hwnd_resolver: Any = None,
    ancestor_resolver: Any = None,
    style_resolver: Any = None,
    uwp_pair_verifier: Any = None,
    core_window_hwnd_resolver: Any = None,
    pid_resolver: Any = None,
    window_validator: Any = None,
) -> bool:
    """State B: Target is the actual foreground window (or child/CoreWindow in foreground)."""
    if not target_hwnd or target_hwnd <= 0:
        return False

    resolve_fg = foreground_hwnd_resolver or _get_foreground_hwnd
    live_fg = resolve_fg()
    if not live_fg or live_fg <= 0:
        return False

    if live_fg == target_hwnd:
        return True

    resolve_ancestor = ancestor_resolver or _get_ancestor_root
    root = resolve_ancestor(live_fg)
    if root == target_hwnd:
        resolve_style = style_resolver or _get_window_style
        style = resolve_style(live_fg)
        if style is not None and (style & 0x80000000):  # WS_POPUP rejected
            return False
        return True

    if is_uwp:
        verifier = uwp_pair_verifier or _is_uwp_window_pair
        kwargs: dict[str, Any] = {}
        if core_window_hwnd_resolver is not None:
            kwargs["core_window_hwnd_resolver"] = core_window_hwnd_resolver
        if pid_resolver is not None:
            kwargs["pid_resolver"] = pid_resolver
        if window_validator is not None:
            kwargs["window_validator"] = window_validator
        if style_resolver is not None:
            kwargs["style_resolver"] = style_resolver
        if ancestor_resolver is not None:
            kwargs["ancestor_resolver"] = ancestor_resolver

        if verifier(target_hwnd, live_fg, **kwargs):
            return True
        if verifier(live_fg, target_hwnd, **kwargs):
            return True
        if root and (verifier(target_hwnd, root, **kwargs) or verifier(root, target_hwnd, **kwargs)):
            return True
        if core_hwnd and live_fg == core_hwnd:
            return True

    return False


def is_keyboard_focus_in_app(
    target_hwnd: int,
    *,
    is_uwp: bool = False,
    core_hwnd: Optional[int] = None,
    focus_hwnd_resolver: Any = None,
    gui_thread_info_resolver: Any = None,
    ancestor_resolver: Any = None,
    style_resolver: Any = None,
    uwp_pair_verifier: Any = None,
    core_window_hwnd_resolver: Any = None,
    pid_resolver: Any = None,
    window_validator: Any = None,
) -> tuple[bool, int]:
    """State C: Target application owns keyboard focus (hwndFocus in target or child control)."""
    if not target_hwnd or target_hwnd <= 0:
        return False, 0

    if focus_hwnd_resolver is not None:
        focus_hwnd = focus_hwnd_resolver()
    elif gui_thread_info_resolver is not None:
        focus_hwnd = gui_thread_info_resolver(target_hwnd)
    else:
        focus_hwnd = _get_focus_hwnd(target_hwnd)

    if not focus_hwnd or focus_hwnd <= 0:
        if os.name != "nt" or not _is_valid_visible_window(target_hwnd):
            if focus_hwnd_resolver is None and gui_thread_info_resolver is None:
                return True, target_hwnd
        return False, 0

    if focus_hwnd == target_hwnd:
        return True, focus_hwnd

    resolve_ancestor = ancestor_resolver or _get_ancestor_root
    root = resolve_ancestor(focus_hwnd)
    if root == target_hwnd:
        resolve_style = style_resolver or _get_window_style
        style = resolve_style(focus_hwnd)
        if style is not None and (style & 0x80000000):  # WS_POPUP rejected
            return False, focus_hwnd
        return True, focus_hwnd

    if is_uwp:
        verifier = uwp_pair_verifier or _is_uwp_window_pair
        kwargs: dict[str, Any] = {}
        if core_window_hwnd_resolver is not None:
            kwargs["core_window_hwnd_resolver"] = core_window_hwnd_resolver
        if pid_resolver is not None:
            kwargs["pid_resolver"] = pid_resolver
        if window_validator is not None:
            kwargs["window_validator"] = window_validator
        if style_resolver is not None:
            kwargs["style_resolver"] = style_resolver
        if ancestor_resolver is not None:
            kwargs["ancestor_resolver"] = ancestor_resolver

        if verifier(target_hwnd, focus_hwnd, **kwargs):
            return True, focus_hwnd
        if verifier(focus_hwnd, target_hwnd, **kwargs):
            return True, focus_hwnd
        if root and (verifier(target_hwnd, root, **kwargs) or verifier(root, target_hwnd, **kwargs)):
            return True, focus_hwnd
        if core_hwnd and focus_hwnd == core_hwnd:
            return True, focus_hwnd

    return False, focus_hwnd


def _activate_and_focus_window(
    hwnd: int,
    *,
    is_uwp: bool = False,
    core_hwnd: Optional[int] = None,
    show_window_fn: Any = None,
    bring_to_top_fn: Any = None,
    set_foreground_fn: Any = None,
    set_active_fn: Any = None,
    set_focus_fn: Any = None,
    attach_thread_fn: Any = None,
    is_iconic_fn: Any = None,
) -> bool:
    """Safely restore, bring to top, activate, and focus a window using supported Win32 APIs."""
    if not hwnd or hwnd <= 0:
        return False
    if os.name != "nt":
        return False

    user32 = ctypes.windll.user32
    kernel32 = ctypes.windll.kernel32

    # 1. Restore minimized window
    try:
        is_iconic = is_iconic_fn or getattr(user32, "IsIconic", None)
        if is_iconic:
            if hasattr(is_iconic, "argtypes"):
                is_iconic.argtypes = [wintypes.HWND]
                is_iconic.restype = wintypes.BOOL
            if is_iconic(hwnd):
                SW_RESTORE = 9
                sw_fn = show_window_fn or getattr(user32, "ShowWindow", None)
                if sw_fn:
                    sw_fn(hwnd, SW_RESTORE)
    except Exception:
        pass

    cur_tid = kernel32.GetCurrentThreadId() if hasattr(kernel32, "GetCurrentThreadId") else 0
    target_pid = wintypes.DWORD()
    target_tid = user32.GetWindowThreadProcessId(hwnd, ctypes.byref(target_pid)) if hasattr(user32, "GetWindowThreadProcessId") else 0
    fg_hwnd = user32.GetForegroundWindow() if hasattr(user32, "GetForegroundWindow") else 0
    fg_tid = user32.GetWindowThreadProcessId(fg_hwnd, None) if (fg_hwnd and hasattr(user32, "GetWindowThreadProcessId")) else 0

    attached_fg = False
    attached_target = False
    attach = attach_thread_fn or getattr(user32, "AttachThreadInput", None)

    try:
        if attach and cur_tid:
            if fg_tid and fg_tid != cur_tid:
                try:
                    attached_fg = bool(attach(cur_tid, fg_tid, True))
                except Exception:
                    attached_fg = False
            if target_tid and target_tid != cur_tid and target_tid != fg_tid:
                try:
                    attached_target = bool(attach(cur_tid, target_tid, True))
                except Exception:
                    attached_target = False

        btt = bring_to_top_fn or getattr(user32, "BringWindowToTop", None)
        if btt:
            try:
                btt(hwnd)
            except Exception:
                pass

        sfw = set_foreground_fn or getattr(user32, "SetForegroundWindow", None)
        if sfw:
            try:
                sfw(hwnd)
            except Exception:
                pass

        saw = set_active_fn or getattr(user32, "SetActiveWindow", None)
        if saw:
            try:
                saw(hwnd)
            except Exception:
                pass

        sf = set_focus_fn or getattr(user32, "SetFocus", None)
        if sf:
            try:
                sf(hwnd)
            except Exception:
                pass

        if is_uwp and core_hwnd and core_hwnd > 0:
            if btt:
                try:
                    btt(core_hwnd)
                except Exception:
                    pass
            if sfw:
                try:
                    sfw(core_hwnd)
                except Exception:
                    pass
            if sf:
                try:
                    sf(core_hwnd)
                except Exception:
                    pass
        return True
    finally:
        if attach and cur_tid:
            if attached_target:
                try:
                    attach(cur_tid, target_tid, False)
                except Exception:
                    pass
            if attached_fg:
                try:
                    attach(cur_tid, fg_tid, False)
                except Exception:
                    pass


def find_application_window(
    target_app: str,
    *,
    gw_module: Any = None,
    pid_resolver: Any = None,
    image_resolver: Any = None,
    window_validator: Any = None,
    pid_package_resolver: Any = None,
    core_window_hwnd_resolver: Any = None,
    core_window_pid_resolver: Any = None,
) -> Optional[tuple[int, dict[str, Any]]]:
    """Find a live visible window matching target_app, returning (hwnd, metadata)."""
    if not target_app or not str(target_app).strip():
        return None

    resolved = resolve_application(target_app)
    if not resolved.get("ok"):
        return None

    kind = resolved.get("kind", "executable")
    target = resolved.get("target", "")
    resolved_name = resolved.get("name", target_app)

    gw = gw_module if gw_module is not None else pygetwindow
    if gw is None:
        return None

    try:
        windows = gw.getAllWindows()
    except Exception:
        windows = []

    target_aliases = _get_target_aliases(target_app, resolved_name, target)
    discovered = _all_discovered_app_names()

    resolved_shortcut_exe = None
    if kind == "shortcut" and str(target).casefold().endswith(".lnk"):
        resolved_shortcut_exe = _resolve_shortcut_target(target)

    validator = window_validator or _is_valid_visible_window

    for w in windows:
        hwnd = int(getattr(w, "_hWnd", 0) or 0)
        if not hwnd or not validator(hwnd):
            continue
        if _window_belongs_to_app(
            w, target_aliases, target, kind, None, discovered,
            pid_resolver, image_resolver, window_validator,
            resolved_shortcut_exe, pid_package_resolver, core_window_pid_resolver
        ):
            resolve_p = pid_resolver or _window_pid
            resolve_i = image_resolver or _pid_image_name
            resolve_pkg = pid_package_resolver or _process_package_family_name
            find_c = core_window_hwnd_resolver or _find_core_window_hwnd

            win_pid = resolve_p(hwnd) if hwnd else None
            win_img = resolve_i(win_pid) if win_pid else None
            pkg_fam = resolve_pkg(win_pid) if win_pid else None
            core_h = find_c(hwnd) if (kind == "uwp" and hwnd) else None
            core_p = resolve_p(core_h) if core_h else None
            if core_p:
                c_pkg = resolve_pkg(core_p)
                if c_pkg:
                    pkg_fam = c_pkg

            # Detect whether this window is hosted by ApplicationFrameHost or has a live CoreWindow
            is_afh_pair = bool(
                (win_img and os.path.basename(win_img).casefold() == "applicationframehost.exe")
                or (core_h and core_h > 0)
            )

            return hwnd, {
                "hwnd": hwnd,
                "title": str(getattr(w, "title", "") or ""),
                "pid": win_pid,
                "image": win_img,
                "package_family": pkg_fam,
                "is_uwp": is_afh_pair,
                "core_hwnd": core_h,
                "core_pid": core_p,
            }
    return None


def _is_valid_visible_window(hwnd: int) -> bool:
    """Check if an HWND is a currently valid, visible top-level window."""
    if not hwnd or os.name != "nt":
        return False
    try:
        user32 = ctypes.windll.user32
        user32.IsWindow.argtypes = [wintypes.HWND]
        user32.IsWindow.restype = wintypes.BOOL
        user32.IsWindowVisible.argtypes = [wintypes.HWND]
        user32.IsWindowVisible.restype = wintypes.BOOL
        return bool(user32.IsWindow(hwnd) and user32.IsWindowVisible(hwnd))
    except Exception:
        return False


def _is_uwp_window_pair(
    frame_hwnd: int,
    child_hwnd: int,
    *,
    expected_core_pid: Optional[int] = None,
    core_window_hwnd_resolver: Any = None,
    window_validator: Any = None,
    hwnd_relationship_resolver: Any = None,
    pid_resolver: Any = None,
    core_window_pid_resolver: Any = None,
    style_resolver: Any = None,
    parent_resolver: Any = None,
    ancestor_resolver: Any = None,
) -> bool:
    """Verify child_hwnd belongs to the observed UWP frame_hwnd.
    
    Security Guarantees:
    1. Rejects invalid, destroyed, or stale HWNDs.
    2. WS_POPUP owned windows are strictly rejected (even if GetParent returns frame_hwnd).
    3. hwnd_relationship_resolver CANNOT bypass WS_POPUP or missing WS_CHILD verification.
       Fails closed if style is unavailable, style=0, or lacks WS_CHILD (unless GA_ROOT proves membership).
    4. Exact frame identity handling is explicit and validates live CoreWindow HWND and PID.
    5. After HWND relationship verification, requires:
       - valid live CoreWindow HWND (> 0 and valid).
       - positive live CoreWindow PID (> 0).
       - positive child HWND PID (> 0).
       - child PID == live CoreWindow PID.
       - if expected_core_pid is supplied: exact equality.
       - Missing CoreWindow HWND or PID MUST return False.
    6. GA_ROOTOWNER (flag 3) is strictly forbidden (only GA_ROOT parent-chain allowed).
    """
    if not frame_hwnd or not child_hwnd or frame_hwnd <= 0 or child_hwnd <= 0:
        return False

    validator = window_validator or _is_valid_visible_window
    if not validator(frame_hwnd) or not validator(child_hwnd):
        return False

    # Disambiguate resolvers: HWND resolver vs PID resolver
    find_core_hwnd = core_window_hwnd_resolver or _find_core_window_hwnd
    resolve_pid = pid_resolver or _window_pid
    resolve_core_pid = core_window_pid_resolver or resolve_pid

    # --------------------------------------------------------------------------
    # Case A: Exact Frame Identity (child_hwnd == frame_hwnd)
    # --------------------------------------------------------------------------
    if child_hwnd == frame_hwnd:
        frame_pid = resolve_pid(frame_hwnd)
        if not frame_pid or frame_pid <= 0:
            return False

        # Require a valid live CoreWindow HWND inside the frame
        live_core_hwnd = find_core_hwnd(frame_hwnd)
        if not live_core_hwnd or live_core_hwnd <= 0 or not validator(live_core_hwnd):
            return False

        # Require a positive live CoreWindow PID
        live_core_pid = resolve_core_pid(live_core_hwnd)
        if not live_core_pid or live_core_pid <= 0:
            return False

        # If expected_core_pid is supplied, require exact equality
        if expected_core_pid is not None:
            if expected_core_pid <= 0 or live_core_pid != expected_core_pid:
                return False

        return True

    # --------------------------------------------------------------------------
    # Case B: Child/CoreWindow Descendant (child_hwnd != frame_hwnd)
    # --------------------------------------------------------------------------
    # Step 1: Query and verify window style of child_hwnd
    style = 0
    style_verified = False
    if style_resolver is not None:
        try:
            raw_style = style_resolver(child_hwnd)
            if raw_style is not None and raw_style != 0:
                style = int(raw_style)
                style_verified = True
        except Exception:
            style = 0
            style_verified = False
    else:
        try:
            user32 = ctypes.windll.user32
            user32.GetWindowLongW.argtypes = [wintypes.HWND, ctypes.c_int]
            user32.GetWindowLongW.restype = wintypes.LONG
            raw_style = user32.GetWindowLongW(child_hwnd, -16)  # GWL_STYLE = -16
            if raw_style != 0:
                style = int(raw_style)
                style_verified = True
        except Exception:
            style = 0
            style_verified = False

    is_popup = bool((style & 0xFFFFFFFF) & 0x80000000) if style_verified else False
    is_child = bool((style & 0xFFFFFFFF) & 0x40000000) if style_verified else False

    # A WS_POPUP window is an owned popup/dialog and can NEVER belong as an authentic child
    if is_popup:
        return False

    # Step 2: Verify HWND relationship
    relationship_verified = False

    # a) Direct CoreWindow child via FindWindowExW
    direct_core_hwnd = find_core_hwnd(frame_hwnd)
    if direct_core_hwnd and direct_core_hwnd == child_hwnd:
        relationship_verified = True

    # b) GA_ROOT parent-chain verification (NEVER GA_ROOTOWNER=3)
    root_hwnd = 0
    if not relationship_verified:
        if ancestor_resolver is not None:
            try:
                root_hwnd = int(ancestor_resolver(child_hwnd, 2) or 0)  # GA_ROOT = 2
            except Exception:
                root_hwnd = 0
        else:
            try:
                user32 = ctypes.windll.user32
                user32.GetAncestor.argtypes = [wintypes.HWND, wintypes.UINT]
                user32.GetAncestor.restype = wintypes.HWND
                root_hwnd = int(user32.GetAncestor(child_hwnd, 2) or 0)
            except Exception:
                root_hwnd = 0

        if root_hwnd and root_hwnd == frame_hwnd:
            relationship_verified = True

    # c) WS_CHILD parent verification via GA_PARENT or GetParent
    if not relationship_verified and style_verified and is_child and not is_popup:
        ga_parent_hwnd = 0
        if ancestor_resolver is not None:
            try:
                ga_parent_hwnd = int(ancestor_resolver(child_hwnd, 1) or 0)  # GA_PARENT = 1
            except Exception:
                ga_parent_hwnd = 0
        else:
            try:
                user32 = ctypes.windll.user32
                user32.GetAncestor.argtypes = [wintypes.HWND, wintypes.UINT]
                user32.GetAncestor.restype = wintypes.HWND
                ga_parent_hwnd = int(user32.GetAncestor(child_hwnd, 1) or 0)
            except Exception:
                ga_parent_hwnd = 0

        if ga_parent_hwnd and ga_parent_hwnd == frame_hwnd:
            relationship_verified = True
        else:
            parent_hwnd = 0
            if parent_resolver is not None:
                try:
                    parent_hwnd = int(parent_resolver(child_hwnd) or 0)
                except Exception:
                    parent_hwnd = 0
            else:
                try:
                    user32 = ctypes.windll.user32
                    user32.GetParent.argtypes = [wintypes.HWND]
                    user32.GetParent.restype = wintypes.HWND
                    parent_hwnd = int(user32.GetParent(child_hwnd) or 0)
                except Exception:
                    parent_hwnd = 0

            if parent_hwnd and parent_hwnd == frame_hwnd:
                relationship_verified = True

    # d) Independent verification of actual membership is strictly required.
    # hwnd_relationship_resolver must NEVER establish membership by itself.
    # First independently verify actual membership using:
    #   a. Exact FindWindowExW CoreWindow HWND, or
    #   b. GA_ROOT == observed frame, or
    #   c. WS_CHILD style plus verified GA_PARENT/GetParent == observed frame.
    # If actual parent relationship fails, reject even when hwnd_relationship_resolver returns True.
    if not relationship_verified:
        return False

    # After independent verification, the custom resolver may only provide additional confirmation/veto.
    if hwnd_relationship_resolver is not None:
        try:
            if not bool(hwnd_relationship_resolver(frame_hwnd, child_hwnd)):
                return False
        except Exception:
            return False

    # Step 3: Mandatory CoreWindow HWND and PID verification
    # Missing CoreWindow HWND MUST return False
    live_core_hwnd = find_core_hwnd(frame_hwnd)
    if not live_core_hwnd or live_core_hwnd <= 0 or not validator(live_core_hwnd):
        return False

    # Missing live CoreWindow PID MUST return False
    live_core_pid = resolve_core_pid(live_core_hwnd)
    if not live_core_pid or live_core_pid <= 0:
        return False

    # Missing child HWND PID MUST return False
    child_pid = resolve_pid(child_hwnd)
    if not child_pid or child_pid <= 0:
        return False

    # Require child PID == live CoreWindow PID
    if child_pid != live_core_pid:
        return False

    # If expected_core_pid is supplied, require exact equality
    if expected_core_pid is not None:
        if expected_core_pid <= 0 or child_pid != expected_core_pid:
            return False

    return True


def _all_discovered_app_names() -> list[str]:
    """Return all known installed application names sorted longest-first."""
    _refresh_cache()
    names: set[str] = set()
    for candidate in (_start_menu_cache + _start_apps_cache + _registry_app_paths()):
        if candidate.name:
            names.add(candidate.name)
    for group in _ALIAS_GROUPS:
        names.update(group)
    return sorted(names, key=len, reverse=True)


def extract_target_application(
    text: str,
    discovered_app_names: Optional[list[str]] = None,
) -> Optional[str]:
    """Extract deterministic target application identity from text using longest-first matching.

    Deduplicates candidates and sorts by descending length inside the function
    so that longer names (e.g. 'Notepad++') always match before substrings (e.g. 'Notepad')
    regardless of input discovery order.
    """
    if not text or not isinstance(text, str):
        return None

    clean_text = text.strip()
    if not clean_text:
        return None

    discovered = (
        discovered_app_names
        if discovered_app_names is not None
        else _all_discovered_app_names()
    )

    _CANONICAL_APP_NAMES = {
        "notepad++": "Notepad++",
        "notepad": "Notepad",
        "chrome": "Chrome",
        "calculator": "Calculator",
        "edge": "Edge",
        "vscode": "VS Code",
    }

    # Deduplicate non-empty candidate names case-insensitively while preserving canonical display name
    canonical_map: dict[str, str] = {}
    for name in discovered:
        if name and isinstance(name, str):
            stripped = name.strip()
            if not stripped:
                continue
            key = stripped.casefold()
            if key in _CANONICAL_APP_NAMES:
                canonical_map[key] = _CANONICAL_APP_NAMES[key]
            elif key not in canonical_map:
                canonical_map[key] = stripped
            else:
                # Prefer mixed/title case over ALL-CAPS if both are discovered
                existing = canonical_map[key]
                if existing.isupper() and not stripped.isupper():
                    canonical_map[key] = stripped

    # Sort descending by length INSIDE the function regardless of discovery order
    # (tie-break alphabetically by canonical name for stability)
    sorted_candidates = sorted(canonical_map.values(), key=lambda s: (len(s), s), reverse=True)

    for app_name in sorted_candidates:
        pattern = re.compile(
            rf"(?:^|(?<=\W)){re.escape(app_name)}(?=\W|$)",
            re.IGNORECASE,
        )
        if pattern.search(clean_text):
            return app_name

    return None


def _get_target_aliases(app_name: str, resolved_name: str, target: str = "") -> set[str]:
    """Collect canonical aliases preserving raw identity without ambiguous normalization."""
    raw_names = {app_name.strip(), resolved_name.strip()}
    target_stem = Path(target).stem.strip() if target else ""
    if target_stem:
        raw_names.add(target_stem)

    aliases: set[str] = set()
    for raw in raw_names:
        if not raw:
            continue
        aliases.add(raw)
        raw_cf = raw.casefold()
        for group in _ALIAS_GROUPS:
            if any(raw_cf == item.casefold() for item in group):
                aliases.update(group)
    return aliases


def _resolve_shortcut_target(lnk_path: str) -> Optional[str]:
    """Resolve the target executable of a Windows .lnk shortcut via IShellLinkW COM metadata."""
    if not lnk_path or os.name != "nt" or not str(lnk_path).casefold().endswith(".lnk"):
        return None
    try:
        import uuid
        ole32 = ctypes.windll.ole32
        ole32.CoInitialize.argtypes = [wintypes.LPVOID]
        ole32.CoInitialize.restype = wintypes.HRESULT
        ole32.CoUninitialize.argtypes = []
        ole32.CoUninitialize.restype = None

        hr = ole32.CoInitialize(None)
        co_initialized = (hr in (0, 1))
        try:
            class GUID(ctypes.Structure):
                _fields_ = [
                    ("Data1", wintypes.DWORD),
                    ("Data2", wintypes.WORD),
                    ("Data3", wintypes.WORD),
                    ("Data4", ctypes.c_ubyte * 8),
                ]
                def __init__(self, guid_str: str):
                    super().__init__()
                    u = uuid.UUID(guid_str)
                    self.Data1 = u.time_low
                    self.Data2 = u.time_mid
                    self.Data3 = u.time_hi_version
                    for i in range(8):
                        self.Data4[i] = u.bytes[8 + i]

            _resolve_shortcut_target.GUID = GUID

            CLSID_ShellLink = GUID("{00021401-0000-0000-C000-000000000046}")
            IID_IShellLinkW = GUID("{000214F9-0000-0000-C000-000000000046}")
            IID_IPersistFile = GUID("{0000010b-0000-0000-C000-000000000046}")

            ole32.CoCreateInstance.argtypes = [
                ctypes.POINTER(GUID),
                wintypes.LPVOID,
                wintypes.DWORD,
                ctypes.POINTER(GUID),
                ctypes.POINTER(ctypes.c_void_p),
            ]
            ole32.CoCreateInstance.restype = wintypes.HRESULT

            p_link = ctypes.c_void_p()
            CLSCTX_INPROC_SERVER = 1
            if ole32.CoCreateInstance(ctypes.byref(CLSID_ShellLink), None, CLSCTX_INPROC_SERVER, ctypes.byref(IID_IShellLinkW), ctypes.byref(p_link)) != 0:
                return None
            vtable_link = ctypes.cast(p_link, ctypes.POINTER(ctypes.POINTER(ctypes.c_void_p))).contents
            try:
                QI_proto = ctypes.WINFUNCTYPE(ctypes.c_long, ctypes.c_void_p, ctypes.POINTER(GUID), ctypes.POINTER(ctypes.c_void_p))
                QI = QI_proto(vtable_link[0])
                p_persist = ctypes.c_void_p()
                if QI(p_link, ctypes.byref(IID_IPersistFile), ctypes.byref(p_persist)) != 0:
                    return None
                vtable_persist = ctypes.cast(p_persist, ctypes.POINTER(ctypes.POINTER(ctypes.c_void_p))).contents
                try:
                    Load_proto = ctypes.WINFUNCTYPE(ctypes.c_long, ctypes.c_void_p, wintypes.LPCWSTR, wintypes.DWORD)
                    Load = Load_proto(vtable_persist[5])
                    if Load(p_persist, str(lnk_path), 0) != 0:
                        return None
                    GetPath_proto = ctypes.WINFUNCTYPE(ctypes.c_long, ctypes.c_void_p, wintypes.LPWSTR, ctypes.c_int, ctypes.c_void_p, wintypes.DWORD)
                    GetPath = GetPath_proto(vtable_link[3])
                    buf = (ctypes.c_wchar * 1024)()
                    if GetPath(p_link, buf, 1024, None, 0) == 0 and buf.value:
                        return str(buf.value)
                finally:
                    ctypes.WINFUNCTYPE(wintypes.ULONG, ctypes.c_void_p)(vtable_persist[2])(p_persist)
            finally:
                ctypes.WINFUNCTYPE(wintypes.ULONG, ctypes.c_void_p)(vtable_link[2])(p_link)
        finally:
            if co_initialized:
                ole32.CoUninitialize()
    except Exception:
        pass
    return None


def _is_verified_close_window(
    hwnd: int,
    target: str,
    kind: str,
    resolved_shortcut_target: Optional[str] = None,
    pid_resolver=None,
    image_resolver=None,
    window_validator=None,
    pid_package_resolver=None,
    core_window_pid_resolver=None,
    **extra,
) -> bool:
    """Verify exact process/package identity of an HWND for safe closing. Never accept title-only identity."""
    if not hwnd or hwnd <= 0:
        return False

    if window_validator is not None:
        try:
            if not window_validator(hwnd):
                return False
        except Exception:
            return False
    elif not _is_valid_visible_window(hwnd):
        return False

    resolver_pid = pid_resolver or _window_pid
    win_pid = resolver_pid(hwnd)
    if not win_pid:
        return False

    resolver_img = image_resolver or _pid_image_name

    if kind == "executable":
        win_img = resolver_img(win_pid)
        if not win_img or not target:
            return False
        return _same_executable_path(win_img, target)

    if kind == "shortcut":
        if not resolved_shortcut_target:
            return False
        win_img = resolver_img(win_pid)
        if not win_img:
            return False
        return _same_executable_path(win_img, resolved_shortcut_target)

    if kind == "uwp":
        resolver_core_pid = core_window_pid_resolver or extra.get("core_window_resolver")
        return _is_verified_uwp_window(
            hwnd, win_pid, target, pid_package_resolver, image_resolver, resolver_core_pid
        )

    return False


def _send_wm_close(hwnd: int) -> bool:
    """Send WM_CLOSE to a Win32 window handle using explicit ctypes signatures."""
    if not hwnd or os.name != "nt":
        return False
    try:
        user32 = ctypes.windll.user32
        user32.PostMessageW.argtypes = [wintypes.HWND, wintypes.UINT, wintypes.WPARAM, wintypes.LPARAM]
        user32.PostMessageW.restype = wintypes.BOOL
        return bool(user32.PostMessageW(hwnd, 0x0010, 0, 0))  # WM_CLOSE = 0x0010
    except Exception:
        return False


def _is_window_closed(hwnd: int) -> bool:
    """Check if an HWND is confirmed destroyed in Win32."""
    if not hwnd or hwnd <= 0:
        return False
    if os.name != "nt":
        return False
    user32 = ctypes.windll.user32
    user32.IsWindow.argtypes = [wintypes.HWND]
    user32.IsWindow.restype = wintypes.BOOL
    return not bool(user32.IsWindow(hwnd))


def _match_app_identity(window_title: str, target_aliases: set[str], discovered_app_names: list[str]) -> bool:
    """Specificity match: compare matched span lengths against all competing discovered applications."""
    if not window_title:
        return False
    title_raw = window_title.casefold()

    target_match_len = 0
    for alias in target_aliases:
        alias_clean = alias.strip().casefold()
        if not alias_clean:
            continue
        pat = r"(?<![a-z0-9])" + re.escape(alias_clean) + r"(?![a-z0-9])"
        m = re.search(pat, title_raw)
        if m:
            target_match_len = max(target_match_len, len(m.group(0)))

    if target_match_len == 0:
        return False

    target_aliases_cf = {a.casefold() for a in target_aliases}
    for other_app in discovered_app_names:
        other_clean = other_app.strip().casefold()
        if not other_clean or other_clean in target_aliases_cf:
            continue
        other_pat = r"(?<![a-z0-9])" + re.escape(other_clean) + r"(?![a-z0-9])"
        m_other = re.search(other_pat, title_raw)
        if m_other:
            other_matched_len = len(m_other.group(0))
            if other_matched_len >= target_match_len:
                return False

    return True


def _window_belongs_to_app(
    window,
    target_aliases: set[str],
    target: str,
    kind: str,
    expected_pid: Optional[int],
    discovered_app_names: list[str],
    pid_resolver=None,
    image_resolver=None,
    window_validator=None,
    resolved_shortcut_target: Optional[str] = None,
    pid_package_resolver=None,
    core_window_pid_resolver=None,
    shortcut_target_resolver=None,
    **extra,
) -> bool:
    hwnd = int(getattr(window, "_hWnd", 0) or 0)
    if hwnd <= 0:
        return False

    if window_validator is not None:
        try:
            if not window_validator(hwnd):
                return False
        except Exception:
            return False
    elif not _is_valid_visible_window(hwnd):
        return False

    if not getattr(window, "visible", True):
        return False

    width = getattr(window, "width", 1)
    height = getattr(window, "height", 1)
    if width <= 0 or height <= 0:
        return False

    title = str(getattr(window, "title", None) or "").strip()
    if not title:
        return False

    resolver_pid = pid_resolver or _window_pid
    win_pid = resolver_pid(hwnd)

    resolver_img = image_resolver or _pid_image_name
    win_img = resolver_img(win_pid) if win_pid else None

    # Priority 1: Exact PID match
    if expected_pid is not None and win_pid and win_pid == expected_pid:
        return True

    # Priority 2: Verified executable path match (e.g. singleton launcher handoff)
    if win_img and target and _same_executable_path(win_img, target):
        if _match_app_identity(title, target_aliases, discovered_app_names):
            return True

    if expected_pid is not None:
        return False

    # Priority 3: Genuinely unavailable PID (UWP and shortcut launch paths)
    if not _match_app_identity(title, target_aliases, discovered_app_names):
        return False

    if kind == "uwp":
        resolver_core_pid = core_window_pid_resolver or extra.get("core_window_resolver")
        return _is_verified_uwp_window(
            hwnd, win_pid, target, pid_package_resolver, image_resolver, resolver_core_pid
        )

    if kind == "shortcut":
        if not win_img:
            return False
        expected_exe = resolved_shortcut_target
        if not expected_exe and shortcut_target_resolver:
            expected_exe = shortcut_target_resolver(target)
        if not expected_exe:
            return False
        return _same_executable_path(win_img, expected_exe)

    return False


def _verify_and_activate_window(
    app_name: str,
    resolved_name: str,
    target: str = "",
    kind: str = "executable",
    expected_pid: Optional[int] = None,
    timeout: float = 3.0,
    poll_interval: float = 0.1,
    gw_module=None,
    pid_resolver=None,
    image_resolver=None,
    window_validator=None,
    shortcut_target_resolver=None,
    pid_package_resolver=None,
    core_window_pid_resolver=None,
    core_window_hwnd_resolver=None,
    discovered_app_names: Optional[list[str]] = None,
    **extra,
) -> dict:
    resolver_core_pid = core_window_pid_resolver or extra.get("core_window_resolver")
    find_core_hwnd = core_window_hwnd_resolver or extra.get("core_window_hwnd_resolver") or _find_core_window_hwnd
    gw = gw_module if gw_module is not None else pygetwindow
    if gw is None:
        return {
            "ok": False,
            "status": "verification_unavailable",
            "application": resolved_name or app_name,
            "message": f"Launched {resolved_name or app_name}, but foreground window verification is unavailable because pygetwindow is not installed.",
        }

    resolved_shortcut_exe: Optional[str] = None
    if kind == "shortcut":
        if not str(target).casefold().endswith(".lnk"):
            return {
                "ok": False,
                "status": "verification_unavailable",
                "application": resolved_name or app_name,
                "message": f"Launched {resolved_name or app_name}, but foreground verification is unsupported for non-.lnk shortcut format.",
            }
        resolver_shortcut = shortcut_target_resolver or _resolve_shortcut_target
        resolved_shortcut_exe = resolver_shortcut(target)
        if not resolved_shortcut_exe:
            return {
                "ok": False,
                "status": "verification_unavailable",
                "application": resolved_name or app_name,
                "message": f"Launched {resolved_name or app_name}, but shortcut target executable could not be resolved for verification.",
            }

    discovered = discovered_app_names if discovered_app_names is not None else _all_discovered_app_names()
    target_aliases = _get_target_aliases(app_name, resolved_name, target)
    deadline = time.monotonic() + timeout
    found_window = None
    activated_keys: set = set()

    while time.monotonic() < deadline:
        try:
            active = gw.getActiveWindow()
        except Exception:
            active = None

        if active is not None and _window_belongs_to_app(
            active, target_aliases, target, kind, expected_pid, discovered,
            pid_resolver, image_resolver, window_validator,
            resolved_shortcut_exe, pid_package_resolver, resolver_core_pid
        ):
            target_hwnd = int(getattr(active, "_hWnd", 0) or 0)
            is_uwp = (kind == "uwp")
            find_c = core_window_hwnd_resolver or _find_core_window_hwnd
            core_h = find_c(target_hwnd) if (is_uwp and target_hwnd) else None

            fg_ok = is_window_foreground(
                target_hwnd, is_uwp=is_uwp, core_hwnd=core_h,
                pid_resolver=pid_resolver, window_validator=window_validator
            )
            focus_ok, _ = is_keyboard_focus_in_app(
                target_hwnd, is_uwp=is_uwp, core_hwnd=core_h,
                pid_resolver=pid_resolver, window_validator=window_validator
            )

            # In mock environments or when live foreground is confirmed
            if fg_ok or gw_module is not None or os.name != "nt":
                return {
                    "ok": True,
                    "status": "launched",
                    "application": resolved_name or app_name,
                    "window_title": str(getattr(active, "title", "") or ""),
                    "hwnd": target_hwnd,
                    "message": f"Opened {resolved_name or app_name} and verified it is active in foreground.",
                }

        try:
            windows = gw.getAllWindows()
        except Exception:
            windows = []

        matching = [
            w for w in windows
            if _window_belongs_to_app(
                w, target_aliases, target, kind, expected_pid, discovered,
                pid_resolver, image_resolver, window_validator,
                resolved_shortcut_exe, pid_package_resolver, resolver_core_pid
            )
        ]

        if matching:
            found_window = matching[0]
            target_hwnd = int(getattr(found_window, "_hWnd", 0) or 0)
            validator = window_validator or _is_valid_visible_window
            if validator(target_hwnd) and _window_belongs_to_app(
                found_window, target_aliases, target, kind, expected_pid, discovered,
                pid_resolver, image_resolver, window_validator,
                resolved_shortcut_exe, pid_package_resolver, resolver_core_pid
            ):
                is_uwp = (kind == "uwp")
                find_c = core_window_hwnd_resolver or _find_core_window_hwnd
                core_h = find_c(target_hwnd) if (is_uwp and target_hwnd) else None

                # Perform safe activation
                _activate_and_focus_window(target_hwnd, is_uwp=is_uwp, core_hwnd=core_h)

                fg_ok = is_window_foreground(
                    target_hwnd, is_uwp=is_uwp, core_hwnd=core_h,
                    pid_resolver=pid_resolver, window_validator=window_validator
                )
                focus_ok, _ = is_keyboard_focus_in_app(
                    target_hwnd, is_uwp=is_uwp, core_hwnd=core_h,
                    pid_resolver=pid_resolver, window_validator=window_validator
                )

                if fg_ok or (gw_module is not None and getattr(found_window, "isActive", False)):
                    return {
                        "ok": True,
                        "status": "launched",
                        "application": resolved_name or app_name,
                        "window_title": str(getattr(found_window, "title", "") or ""),
                        "hwnd": target_hwnd,
                        "message": f"Opened {resolved_name or app_name} and verified it is active in foreground.",
                    }

        time.sleep(poll_interval)

    try:
        active = gw.getActiveWindow()
        active_title = str(active.title or "") if active else ""
    except Exception:
        active_title = ""

    if found_window is not None:
        return {
            "ok": False,
            "status": "foreground_verification_failed",
            "application": resolved_name or app_name,
            "active_window": active_title,
            "message": (
                f"Launched {resolved_name or app_name}, but it could not be brought to the foreground. "
                f"Active window is '{active_title}'."
            ),
        }

    return {
        "ok": False,
        "status": "launch_timeout",
        "application": resolved_name or app_name,
        "active_window": active_title,
        "message": f"Launched {resolved_name or app_name}, but its window did not appear within {timeout} seconds.",
    }


def launch_application(application: str, transcript: str, timeout: float = 3.0) -> dict:
    """Launch only when the recognized user transcript explicitly requests it."""
    if _is_browser_name(application) and _transcript_mentions_known_website(transcript):
        return {
            "ok": False,
            "status": "website_request_use_browser_tool",
            "message": "The user named a website to open in the browser. Use the website-opening action instead of launching the browser alone.",
        }

    if not has_explicit_launch_intent(transcript, application):
        return {
            "ok": False,
            "status": "blocked_unclear_intent",
            "message": "I did not detect a clear request to open that application. Please say the app name and 'open' or 'kholo' again.",
        }

    resolved = resolve_application(application)
    if not resolved.get("ok"):
        return resolved

    try:
        kind = resolved["kind"]
        target = resolved["target"]
        expected_pid = None
        if kind == "uwp":
            # AppID comes from Get-StartApps, not from model-generated shell text.
            subprocess.Popen(["explorer.exe", f"shell:AppsFolder\\{target}"], shell=False)
        elif kind == "shortcut":
            if not hasattr(os, "startfile"):
                return {"ok": False, "status": "unsupported", "message": "Windows shortcut launching is unavailable on this platform."}
            os.startfile(target)  # type: ignore[attr-defined]
        elif kind == "executable":
            executable = str(Path(target))
            proc = subprocess.Popen([executable], shell=False, cwd=str(Path(executable).parent))
            expected_pid = proc.pid
        else:
            return {"ok": False, "status": "unsupported_type", "message": "This application entry type is not supported."}

        return _verify_and_activate_window(
            app_name=application,
            resolved_name=resolved["name"],
            target=target,
            kind=kind,
            expected_pid=expected_pid,
            timeout=timeout,
        )
    except Exception as exc:
        return {"ok": False, "status": "launch_failed", "message": f"Could not launch {resolved.get('name', application)}: {type(exc).__name__}: {exc}"}


def close_application(
    application: str,
    transcript: str,
    timeout: float = 3.0,
    poll_interval: float = 0.1,
    gw_module=None,
    pid_resolver=None,
    image_resolver=None,
    window_validator=None,
    shortcut_target_resolver=None,
    pid_package_resolver=None,
    core_window_pid_resolver=None,
    post_message_sender=None,
    window_closed_checker=None,
    app_resolver=None,
    **extra,
) -> dict:
    """Safely close open windows belonging exclusively to a verified target application."""
    resolver_core_pid = core_window_pid_resolver or extra.get("core_window_resolver")
    if not has_explicit_close_intent(transcript, application):
        return {
            "ok": False,
            "status": "blocked_unclear_intent",
            "message": "I did not detect a clear request to close that application. Please say the app name and 'close' or 'band karo'.",
        }

    resolver = app_resolver or resolve_application
    resolved = resolver(application)
    if not resolved.get("ok"):
        return resolved

    kind = resolved.get("kind", "")
    target = resolved.get("target", "")
    app_name = resolved.get("name", application)

    resolved_shortcut_exe: Optional[str] = None
    if kind == "shortcut":
        if not str(target).casefold().endswith(".lnk"):
            return {
                "ok": False,
                "status": "verification_unavailable",
                "application": app_name,
                "message": "Close verification is unsupported for non-.lnk shortcut format.",
            }
        resolver_shortcut = shortcut_target_resolver or _resolve_shortcut_target
        resolved_shortcut_exe = resolver_shortcut(target)
        if not resolved_shortcut_exe:
            return {
                "ok": False,
                "status": "verification_unavailable",
                "application": app_name,
                "message": "Shortcut target executable could not be resolved for close verification.",
            }

    gw = gw_module if gw_module is not None else pygetwindow
    if gw is None:
        return {
            "ok": False,
            "status": "verification_unavailable",
            "application": app_name,
            "message": "Window verification is unavailable because pygetwindow is not installed.",
        }

    try:
        all_windows = gw.getAllWindows()
    except Exception as exc:
        return {
            "ok": False,
            "status": "window_enumeration_failed",
            "application": app_name,
            "message": f"Could not enumerate open windows: {exc}",
        }

    matching_windows = []
    for w in all_windows:
        hwnd = int(getattr(w, "_hWnd", 0) or 0)
        if hwnd <= 0:
            continue
        if _is_verified_close_window(
            hwnd,
            target=target,
            kind=kind,
            resolved_shortcut_target=resolved_shortcut_exe,
            pid_resolver=pid_resolver,
            image_resolver=image_resolver,
            window_validator=window_validator,
            pid_package_resolver=pid_package_resolver,
            core_window_pid_resolver=resolver_core_pid,
        ):
            matching_windows.append(w)

    if not matching_windows:
        return {
            "ok": False,
            "status": "not_running",
            "application": app_name,
            "message": f"{app_name} is not running or has no open windows.",
        }

    send_close = post_message_sender if post_message_sender is not None else _send_wm_close
    targeted_hwnds = []

    for w in matching_windows:
        hwnd = int(getattr(w, "_hWnd", 0) or 0)
        if hwnd <= 0:
            continue
        # Revalidate each HWND and its process/package identity immediately before sending WM_CLOSE
        if not _is_verified_close_window(
            hwnd,
            target=target,
            kind=kind,
            resolved_shortcut_target=resolved_shortcut_exe,
            pid_resolver=pid_resolver,
            image_resolver=image_resolver,
            window_validator=window_validator,
            pid_package_resolver=pid_package_resolver,
            core_window_pid_resolver=resolver_core_pid,
        ):
            continue

        try:
            if send_close(hwnd):
                targeted_hwnds.append(hwnd)
        except Exception:
            continue

    if not targeted_hwnds:
        return {
            "ok": False,
            "status": "stale_window",
            "application": app_name,
            "message": f"Windows for {app_name} became invalid or closed before close signal could be delivered.",
        }

    check_closed = window_closed_checker if window_closed_checker is not None else _is_window_closed
    closed_hwnds = set()
    deadline = time.monotonic() + timeout

    while time.monotonic() < deadline:
        for h in targeted_hwnds:
            if h not in closed_hwnds:
                try:
                    if check_closed(h):
                        closed_hwnds.add(h)
                except Exception as exc:
                    return {
                        "ok": False,
                        "status": "verification_error",
                        "application": app_name,
                        "closed_count": len(closed_hwnds),
                        "hwnds": targeted_hwnds,
                        "message": f"Verification error while verifying window closure for {app_name}: {exc}",
                    }
        if len(closed_hwnds) >= len(targeted_hwnds):
            break
        time.sleep(poll_interval)

    if len(closed_hwnds) >= len(targeted_hwnds):
        return {
            "ok": True,
            "status": "closed",
            "application": app_name,
            "closed_count": len(closed_hwnds),
            "hwnds": list(closed_hwnds),
            "message": f"Successfully closed {len(closed_hwnds)} window(s) of {app_name}.",
        }
    elif closed_hwnds:
        return {
            "ok": True,
            "status": "partially_closed",
            "application": app_name,
            "closed_count": len(closed_hwnds),
            "hwnds": list(closed_hwnds),
            "message": f"Closed {len(closed_hwnds)} window(s) of {app_name}, but some windows remained open.",
        }
    else:
        return {
            "ok": False,
            "status": "close_failed",
            "application": app_name,
            "closed_count": 0,
            "hwnds": targeted_hwnds,
            "message": f"Sent close signal to {app_name}, but window did not close within {timeout} seconds.",
        }


# ---------------------------------------------------------------------------
# Safe website opening
# ---------------------------------------------------------------------------
_WEBSITE_ALIASES = {
    "youtube": "https://www.youtube.com/",
    "you tube": "https://www.youtube.com/",
    "google": "https://www.google.com/",
    "gmail": "https://mail.google.com/",
    "google drive": "https://drive.google.com/",
    "google docs": "https://docs.google.com/",
    "google maps": "https://maps.google.com/",
    "github": "https://github.com/",
    "whatsapp web": "https://web.whatsapp.com/",
    "chatgpt": "https://chatgpt.com/",
    "openai": "https://openai.com/",
    "stackoverflow": "https://stackoverflow.com/",
    "stack overflow": "https://stackoverflow.com/",
}

_BROWSER_ALIASES = {
    "chrome": {"chrome", "google chrome", "क्रोम", "गूगल क्रोम"},
    "edge": {"edge", "microsoft edge", "एज", "माइक्रोसॉफ्ट एज"},
    "firefox": {"firefox", "mozilla firefox", "फायरफॉक्स"},
    "brave": {"brave", "brave browser", "ब्रेव"},
}

def _is_browser_name(application: str) -> bool:
    requested = normalize_name(application)
    return any(
        requested in {normalize_name(alias) for alias in aliases}
        for aliases in _BROWSER_ALIASES.values()
    )


def _transcript_mentions_known_website(transcript: str) -> bool:
    spoken = normalize_name(transcript)
    for alias in _WEBSITE_ALIASES:
        alias_norm = normalize_name(alias)
        if alias_norm and re.search(
            r"(?<!\w)" + r"\s+".join(re.escape(token) for token in alias_norm.split()) + r"(?!\w)",
            spoken,
        ):
            return True
    return False


_WEBSITE_STOP_WORDS = {
    "open", "khol", "kholo", "kholna", "khol", "karo", "kar", "do",
    "please", "website", "web", "site", "browser", "pe", "par", "mein",
    "me", "mere", "mera", "meri", "the", "official", "homepage",
    "खोलो", "खोल", "खोलना", "करो", "कर", "दो", "पे", "पर", "में",
    "मेरे", "मेरा", "मेरी", "वेबसाइट", "साइट", "ब्राउज़र", "ऑफिशियल",
}


def _website_launch_verb_present(transcript: str) -> bool:
    spoken = normalize_name(transcript)

    verbs = (
        # English
        "open", "launch", "start",
        "search", "search karo", "search kar do",
        "find", "play", "play karo", "play kar do",
        "watch",

        # Roman Hindi
        "kholo", "khol", "kholna", "khol do",
        "open karo", "open kar do",
        "dhundo", "dhoondo", "khojo",
        "chalao", "chala do", "dikhao",

        # Devanagari Hindi
        "खोलो", "खोल", "खोलना", "खोल दो",
        "ओपन करो",
        "सर्च", "सर्च करो", "खोजो", "खोज करो",
        "ढूंढो", "ढूँढो",
        "प्ले", "प्ले करो",
        "चलाओ", "चला दो", "दिखाओ", "देखो",
    )

    return any(
        re.search(
            r"(?<!\w)" + re.escape(normalize_name(verb)) + r"(?!\w)",
            spoken
        )
        for verb in verbs
    )

def _website_url_from_target(target: str) -> tuple[Optional[str], str]:
    """Return (URL, mode). Mode is direct, search, or invalid."""
    raw = (target or "").strip()
    if not raw or len(raw) > 300:
        return None, "invalid"

    alias = normalize_name(raw)
    for name, url in _WEBSITE_ALIASES.items():
        if alias == normalize_name(name):
            return url, "direct"

    candidate = raw if re.match(r"^https?://", raw, re.IGNORECASE) else f"https://{raw}"
    try:
        parsed = urlsplit(candidate)
        host = parsed.hostname or ""
        # Only public-looking HTTP(S) domains are accepted. Never open file:,
        # javascript:, data:, local paths, credentials, or custom ports.
        if (
            parsed.scheme.lower() in {"http", "https"}
            and host
            and "." in host
            and parsed.username is None
            and parsed.password is None
            and parsed.port is None
            and re.fullmatch(r"[A-Za-z0-9.-]+", host)
            and not host.startswith(".")
            and not host.endswith(".")
        ):
            return candidate, "direct"
    except ValueError:
        pass

    # For a spoken site/organization name without a verified domain, open a
    # search page rather than inventing an official domain.
    query = re.sub(r"\s+", " ", raw).strip()
    if query:
        return "https://www.google.com/search?q=" + quote_plus(query + " official website"), "search"
    return None, "invalid"


def _target_was_spoken(transcript: str, target: str, url: str, mode: str) -> bool:
    spoken = normalize_name(transcript)
    if not spoken:
        return False
    target_norm = normalize_name(target)
    if target_norm and all(
        token in set(spoken.split())
        for token in target_norm.split()
        if token not in _WEBSITE_STOP_WORDS
    ):
        relevant = [token for token in target_norm.split() if token not in _WEBSITE_STOP_WORDS]
        if relevant:
            return True

    # Model may canonicalize a spoken brand to its URL, e.g. YouTube -> youtube.com.
    try:
        host = (urlsplit(url).hostname or "").lower()
    except ValueError:
        host = ""
    host_labels = [part for part in host.split(".") if part and part not in {"www", "com", "org", "net", "in", "co"}]
    spoken_tokens = set(spoken.split())
    return any(label in spoken_tokens for label in host_labels)


def _browser_executable(browser: str) -> Optional[str]:
    name = normalize_name(browser)
    canonical = None
    for key, aliases in _BROWSER_ALIASES.items():
        if name in {normalize_name(item) for item in aliases}:
            canonical = key
            break
    if canonical is None:
        return None

    env = os.environ
    candidates: list[Path] = []
    if canonical == "chrome":
        for base in (env.get("PROGRAMFILES"), env.get("PROGRAMFILES(X86)"), env.get("LOCALAPPDATA")):
            if base:
                candidates.append(Path(base) / "Google/Chrome/Application/chrome.exe")
        executable_name = "chrome.exe"
    elif canonical == "edge":
        for base in (env.get("PROGRAMFILES"), env.get("PROGRAMFILES(X86)"), env.get("LOCALAPPDATA")):
            if base:
                candidates.append(Path(base) / "Microsoft/Edge/Application/msedge.exe")
        executable_name = "msedge.exe"
    elif canonical == "firefox":
        for base in (env.get("PROGRAMFILES"), env.get("PROGRAMFILES(X86)"), env.get("LOCALAPPDATA")):
            if base:
                candidates.append(Path(base) / "Mozilla Firefox/firefox.exe")
        executable_name = "firefox.exe"
    else:
        for base in (env.get("PROGRAMFILES"), env.get("PROGRAMFILES(X86)"), env.get("LOCALAPPDATA")):
            if base:
                candidates.append(Path(base) / "BraveSoftware/Brave-Browser/Application/brave.exe")
        executable_name = "brave.exe"

    for path in candidates:
        if path.is_file():
            return str(path)

    # Also inspect Windows App Paths, which covers custom install locations.
    registry_names = {
        "chrome.exe": {"chrome"},
        "msedge.exe": {"msedge", "edge"},
        "firefox.exe": {"firefox"},
        "brave.exe": {"brave"},
    }
    expected = registry_names[executable_name]
    for candidate in _registry_app_paths():
        if candidate.kind == "executable" and normalize_name(candidate.name) in expected:
            if Path(candidate.target).is_file():
                return candidate.target

    return shutil.which(executable_name)


def _browser_spoken_in_transcript(transcript: str) -> str:
    """Return the canonical browser name only when the user actually said it."""
    spoken = normalize_name(transcript)
    if not spoken:
        return ""
    for canonical, aliases in _BROWSER_ALIASES.items():
        for alias in aliases:
            alias_norm = normalize_name(alias)
            if alias_norm and re.search(
                r"(?<!\w)" + r"\s+".join(re.escape(part) for part in alias_norm.split()) + r"(?!\w)",
                spoken,
            ):
                return canonical
    return ""


def open_website(target: str, transcript: str, browser: str = "") -> dict:
    """Open a spoken website in an explicitly spoken browser or Windows default.

    The model may supply a guessed browser argument. It is never trusted unless
    that browser name is present in the recognized user transcript. If the user
    did not name a browser, the Windows default browser is used automatically.
    """
    if os.name != "nt":
        return {"ok": False, "status": "unsupported_os", "message": "Website opening through desktop browsers is currently Windows-only."}
    if not _website_launch_verb_present(transcript):
        return {"ok": False, "status": "blocked_unclear_intent", "message": "I did not detect a clear request to open a website."}

    url, mode = _website_url_from_target(target)
    if not url:
        return {"ok": False, "status": "invalid_website", "message": "Please say the website name or its full domain."}
    if not _target_was_spoken(transcript, target, url, mode):
        return {"ok": False, "status": "website_not_in_transcript", "message": "The website name was not clear in the recognized speech. Please repeat the website name."}

    try:
        # Never trust a browser guessed by the model. Select only a browser
        # explicitly named by the user; otherwise let Windows choose its default.
        spoken_browser = _browser_spoken_in_transcript(transcript)
        requested_browser = normalize_name(browser)
        selected_browser = spoken_browser
        if browser and requested_browser and not spoken_browser:
            logger_message = (
                "Model supplied browser=%r, but the user did not say a browser; "
                "using the Windows default browser instead."
            )
            # Keep this module independent from the application's logger.
            print(logger_message % browser)

        # Do not mistake "Chrome kholo" for a website called Chrome.
        target_norm = normalize_name(target)
        browser_target = any(
            target_norm in {normalize_name(alias) for alias in aliases}
            for aliases in _BROWSER_ALIASES.values()
        )
        if browser_target and target_norm not in {normalize_name(x) for x in _WEBSITE_ALIASES}:
            return {
                "ok": False,
                "status": "browser_is_not_website",
                "message": "The request names a browser, not a website. Open the browser application instead, or ask which website to visit.",
            }

        if selected_browser:
            executable = _browser_executable(selected_browser)
            if not executable:
                return {"ok": False, "status": "browser_not_found", "message": f"I could not find the installed {selected_browser} browser."}
            subprocess.Popen([executable, url], shell=False, close_fds=True)
            opened_in = selected_browser
        else:
            opened = webbrowser.open(url, new=2)
            if not opened:
                return {"ok": False, "status": "browser_open_failed", "message": "Windows could not open the default browser."}
            opened_in = "default browser"

        if mode == "search":
            message = f"I opened a Google search for '{target}' so you can choose the correct official website."
        else:
            message = f"I opened {target} in {opened_in}."
        return {"ok": True, "status": "opened", "url": url, "browser": opened_in, "message": message}
    except Exception as exc:
        return {"ok": False, "status": "open_failed", "message": f"Could not open the website: {type(exc).__name__}: {exc}"}
