"""Vercel Agent Desktop (v1.3.1, Apache-2.0) Windows UI Automation Driver for AIForge.

Upstream: https://github.com/vercel-labs/agent-desktop (commit ce2ddf07226346818de2a1c6bae9869cfad142df)
Also incorporates Apache-2.0 accessibility pruning & Win32 Job Object reaping helpers adapted from:
https://github.com/tbckdev/PersonalJarvis (commit bfc177ad3c8f3a79b4433671cf5f8c0ec12e7406).

Features:
- Prefers persistent stdio JSON-RPC MCP transport (`agent-desktop.exe mcp`) when available,
  falling back cleanly to structured CLI JSON (`agent-desktop.exe <cmd>`).
- Snapshot-scoped `@<snapshot_id>:eN` reference registry rejecting bare/stale refs (`STALE_REF`).
- Ambiguous target detection (`AMBIGUOUS_TARGET`) without guessing.
- Post-action fresh UI snapshot verification & text-entry read-back checks.
- Detailed micro-latency metrics (discovery, snapshot, resolve, click-to-verify, text-verify).
"""

from __future__ import annotations

import json
import logging
import os
import re
import shutil
import subprocess
import threading
import time
from pathlib import Path
from typing import Any, Callable, Optional

logger = logging.getLogger("aiforge.agent_desktop_driver")

_QUALIFIED_REF_RE = re.compile(r"^@([A-Za-z0-9_-]+):e(\d+)$")

_PRUNED_INTERESTING_ROLES = frozenset({
    "button", "textfield", "edit", "document", "checkbox", "radiobutton",
    "combobox", "listbox", "listitem", "option", "menuitem", "menu", "menubar",
    "tab", "tabitem", "hyperlink", "link", "searchbox", "slider", "switch",
    "dialog", "window", "alert", "text", "statusbar", "treeitem",
})


def default_agent_desktop_binary() -> Optional[Path]:
    """Locate verified agent-desktop executable from env, LocalAppData AIForge bin, third_party, or PATH."""
    env_bin = str(os.environ.get("AIFORGE_AGENT_DESKTOP_BIN") or "").strip()
    if env_bin and Path(env_bin).is_file():
        return Path(env_bin)

    local_app = os.environ.get("LOCALAPPDATA") or ""
    candidates = [
        Path(local_app) / "AIForge" / "bin" / "agent-desktop.exe" if local_app else None,
        Path(__file__).resolve().parent / "third_party" / "agent-desktop" / "bin" / "agent-desktop.exe",
    ]
    for cand in candidates:
        if cand is not None and cand.is_file():
            return cand

    which = shutil.which("agent-desktop") or shutil.which("agent-desktop.exe")
    return Path(which) if which else None


def assign_process_kill_on_close(pid: int) -> Any:
    """Attach a Windows child process to an anonymous KILL_ON_JOB_CLOSE Job Object (PersonalJarvis pattern)."""
    if os.name != "nt" or pid <= 0:
        return None
    try:
        import ctypes
        from ctypes import wintypes

        k32 = ctypes.windll.kernel32
        k32.CreateJobObjectW.argtypes = [ctypes.c_void_p, wintypes.LPCWSTR]
        k32.CreateJobObjectW.restype = wintypes.HANDLE
        k32.OpenProcess.argtypes = [wintypes.DWORD, wintypes.BOOL, wintypes.DWORD]
        k32.OpenProcess.restype = wintypes.HANDLE
        k32.AssignProcessToJobObject.argtypes = [wintypes.HANDLE, wintypes.HANDLE]
        k32.AssignProcessToJobObject.restype = wintypes.BOOL
        k32.CloseHandle.argtypes = [wintypes.HANDLE]

        class _IO_COUNTERS(ctypes.Structure):
            _fields_ = [("v", ctypes.c_uint64 * 6)]

        class _JOBOBJECT_BASIC_LIMIT_INFORMATION(ctypes.Structure):
            _fields_ = [
                ("PerProcessUserTimeLimit", ctypes.c_int64),
                ("PerJobUserTimeLimit", ctypes.c_int64),
                ("LimitFlags", wintypes.DWORD),
                ("MinimumWorkingSetSize", ctypes.c_size_t),
                ("MaximumWorkingSetSize", ctypes.c_size_t),
                ("ActiveProcessLimit", wintypes.DWORD),
                ("Affinity", ctypes.c_size_t),
                ("PriorityClass", wintypes.DWORD),
                ("SchedulingClass", wintypes.DWORD),
            ]

        class _JOBOBJECT_EXTENDED_LIMIT_INFORMATION(ctypes.Structure):
            _fields_ = [
                ("BasicLimitInformation", _JOBOBJECT_BASIC_LIMIT_INFORMATION),
                ("IoInfo", _IO_COUNTERS),
                ("ProcessMemoryLimit", ctypes.c_size_t),
                ("JobMemoryLimit", ctypes.c_size_t),
                ("PeakProcessMemoryUsed", ctypes.c_size_t),
                ("PeakJobMemoryUsed", ctypes.c_size_t),
            ]

        k32.SetInformationJobObject.argtypes = [wintypes.HANDLE, ctypes.c_int, ctypes.c_void_p, wintypes.DWORD]
        job = k32.CreateJobObjectW(None, None)
        if not job:
            return None
        info = _JOBOBJECT_EXTENDED_LIMIT_INFORMATION()
        # JOB_OBJECT_LIMIT_KILL_ON_JOB_CLOSE = 0x2000, JobObjectExtendedLimitInformation = 9
        info.BasicLimitInformation.LimitFlags = 0x2000
        k32.SetInformationJobObject(job, 9, ctypes.byref(info), ctypes.sizeof(info))
        proc = k32.OpenProcess(0x1F0FFF, False, int(pid))
        if proc:
            try:
                ok = bool(k32.AssignProcessToJobObject(job, proc))
            finally:
                k32.CloseHandle(proc)
            if ok:
                return job
        k32.CloseHandle(job)
    except Exception:
        return None
    return None


def prune_accessibility_tree(
    node: dict[str, Any] | list[dict[str, Any]],
    *,
    max_depth: int = 8,
    max_nodes: int = 150,
    viewport_bounds: tuple[int, int, int, int] | None = None,
) -> list[dict[str, Any]]:
    """Flatten & prune an accessibility tree cleanly (PersonalJarvis pruning.py pattern).

    Drops password fields, off-viewport/empty elements, and caps node count cleanly.
    """
    flattened: list[dict[str, Any]] = []

    def _walk(cur: dict[str, Any], depth: int) -> None:
        if len(flattened) >= max_nodes or depth > max_depth or not isinstance(cur, dict):
            return
        role = str(cur.get("role") or "").strip().casefold()
        name = str(cur.get("name") or "").strip()
        ref_id = str(cur.get("ref_id") or "").strip()
        aid = str(cur.get("native_id") or cur.get("automation_id") or "").strip()
        states = [str(s).casefold() for s in (cur.get("states") or [])]
        is_pw = bool(cur.get("is_password")) or role == "passwordfield" or "protected" in states

        # Never leak password values into UI context
        if is_pw:
            return

        keep = True
        if role and role not in _PRUNED_INTERESTING_ROLES and not ref_id:
            keep = False
        if keep and not (name or aid or ref_id):
            keep = False

        bounds = cur.get("bounds")
        if keep and viewport_bounds and isinstance(bounds, dict):
            mx, my, mw, mh = viewport_bounds
            bx = int(bounds.get("x", 0) or 0)
            by = int(bounds.get("y", 0) or 0)
            bw = int(bounds.get("width", 0) or 0)
            bh = int(bounds.get("height", 0) or 0)
            if bw > 0 and bh > 0 and mw > 0 and mh > 0:
                ix = max(0, min(bx + bw, mx + mw) - max(bx, mx))
                iy = max(0, min(by + bh, my + mh) - max(by, my))
                if (ix * iy) / float(bw * bh) < 0.5:
                    keep = False

        if keep:
            item = {
                "ref_id": ref_id,
                "role": role,
                "name": name[:120],
                "native_id": aid,
                "value": str(cur.get("value") or "")[:200],
                "available_actions": list(cur.get("available_actions") or []),
                "depth": depth,
            }
            if isinstance(bounds, dict):
                item["bounds"] = bounds
            flattened.append(item)

        for ch in (cur.get("children") or []):
            if len(flattened) >= max_nodes:
                break
            _walk(ch, depth + 1)

    roots = node if isinstance(node, list) else [node]
    for r in roots:
        _walk(r, 0)
    return flattened


class _PersistentMCPTransport:
    """Thread-safe persistent stdio JSON-RPC client over `agent-desktop mcp`."""

    def __init__(self, binary_path: Path, *, session_id: str | None = None) -> None:
        self._bin = binary_path
        self._session_id = session_id
        self._lock = threading.RLock()
        self._proc: subprocess.Popen[str] | None = None
        self._job_handle: Any = None
        self._next_id = 1
        self._initialized = False

    def _ensure_started(self) -> None:
        if self._proc is not None and self._proc.poll() is None and self._initialized:
            return
        self.close()
        cmd = [str(self._bin), "mcp"]
        if self._session_id:
            cmd.extend(["--session", self._session_id])
        self._proc = subprocess.Popen(
            cmd,
            stdin=subprocess.PIPE,
            stdout=subprocess.PIPE,
            stderr=subprocess.PIPE,
            text=True,
            encoding="utf-8",
            errors="replace",
        )
        self._job_handle = assign_process_kill_on_close(self._proc.pid)
        init_res = self._rpc(
            "initialize",
            {
                "protocolVersion": "2025-11-25",
                "capabilities": {},
                "clientInfo": {"name": "aiforge-studio", "version": "2.0"},
            },
        )
        if not isinstance(init_res, dict) or "result" not in init_res:
            self.close()
            raise RuntimeError(f"agent-desktop MCP initialize failed: {init_res}")
        self._initialized = True

    def _rpc(self, method: str, params: dict[str, Any]) -> dict[str, Any]:
        if not self._proc or not self._proc.stdin or not self._proc.stdout:
            raise RuntimeError("MCP transport not started.")
        req_id = self._next_id
        self._next_id += 1
        line = json.dumps({"jsonrpc": "2.0", "id": req_id, "method": method, "params": params}, ensure_ascii=False)
        self._proc.stdin.write(line + "\n")
        self._proc.stdin.flush()
        raw = self._proc.stdout.readline()
        if not raw:
            raise RuntimeError("agent-desktop MCP server closed stdout unexpectedly.")
        return json.loads(raw)

    def call_tool(self, tool_name: str, arguments: dict[str, Any]) -> dict[str, Any]:
        mcp_args = {("ref_id" if k == "ref" and "ref_id" not in arguments else k): v for k, v in (arguments or {}).items()}
        with self._lock:
            self._ensure_started()
            resp = self._rpc("tools/call", {"name": tool_name, "arguments": mcp_args})
            result = resp.get("result") or {}
            if result.get("structuredContent") and isinstance(result["structuredContent"], dict):
                return dict(result["structuredContent"])
            content = result.get("content") or []
            for item in content:
                if isinstance(item, dict) and item.get("type") == "text":
                    txt = str(item.get("text") or "").strip()
                    try:
                        parsed = json.loads(txt)
                        if isinstance(parsed, dict):
                            return parsed
                    except json.JSONDecodeError:
                        is_err = bool(result.get("isError"))
                        if is_err:
                            txt_cf = txt.casefold()
                            inferred_code = (
                                "INVALID_ARGS"
                                if ("unknown argument" in txt_cf or "invalid" in txt_cf or "missing field" in txt_cf)
                                else "INTERNAL"
                            )
                            return {
                                "ok": False,
                                "status": "mcp_tool_error",
                                "error": {"code": inferred_code, "message": txt},
                                "text": txt,
                            }
                        return {"ok": True, "text": txt}
            if "error" in resp:
                return {"ok": False, "status": "mcp_rpc_error", "error": resp["error"]}
            return {"ok": False, "status": "mcp_empty_response"}

    def close(self) -> None:
        with self._lock:
            self._initialized = False
            proc = self._proc
            self._proc = None
            if proc is not None:
                try:
                    proc.terminate()
                    proc.wait(timeout=1.5)
                except Exception:
                    try:
                        proc.kill()
                        proc.wait(timeout=1.5)
                    except Exception:
                        pass
                finally:
                    for pipe in (getattr(proc, "stdin", None), getattr(proc, "stdout", None), getattr(proc, "stderr", None)):
                        if pipe is not None:
                            try:
                                pipe.close()
                            except Exception:
                                pass
            if self._job_handle is not None and os.name == "nt":
                try:
                    import ctypes
                    ctypes.windll.kernel32.CloseHandle(self._job_handle)
                except Exception:
                    pass
                self._job_handle = None

    def __del__(self) -> None:
        try:
            self.close()
        except Exception:
            pass


class AgentDesktopDriver:
    """AIForge native accessibility driver powered by Vercel `agent-desktop` v1.3.1."""

    def __init__(
        self,
        *,
        binary_path: str | Path | None = None,
        prefer_mcp: bool = True,
        session_id: str | None = None,
        runner: Callable[[str, dict[str, Any]], dict[str, Any]] | None = None,
    ) -> None:
        self._bin = Path(binary_path) if binary_path else default_agent_desktop_binary()
        self._prefer_mcp = prefer_mcp
        self._session_id = session_id
        self._custom_runner = runner
        self._mcp: _PersistentMCPTransport | None = None
        if self._custom_runner is None and self._prefer_mcp and self._bin is not None:
            self._mcp = _PersistentMCPTransport(self._bin, session_id=session_id)

        self._lock = threading.RLock()
        self._active_snapshot_id: str | None = None
        self._snapshots: dict[str, dict[str, Any]] = {}
        self._metrics: dict[str, list[float]] = {
            "discovery_ms": [],
            "snapshot_ms": [],
            "resolve_ms": [],
            "click_verify_ms": [],
            "text_verify_ms": [],
        }

    def is_available(self) -> bool:
        return self._custom_runner is not None or (self._bin is not None and self._bin.is_file())

    def close(self) -> None:
        if self._mcp is not None:
            self._mcp.close()

    def _invoke(self, command: str, params: dict[str, Any] | None = None, *, stdin_text: str | None = None) -> dict[str, Any]:
        args = dict(params or {})
        if self._custom_runner is not None:
            return self._custom_runner(command, {**args, **({"_stdin": stdin_text} if stdin_text is not None else {})})

        if self._bin is None or not self._bin.is_file():
            return {"ok": False, "command": command, "error": {"code": "PLATFORM_NOT_SUPPORTED", "message": "agent-desktop binary not found."}}

        # Use persistent MCP when no stdin secret stream is needed; use CLI --stdin pipe for secrets/long text
        if self._mcp is not None and stdin_text is None:
            tool_name = f"desktop_{command.replace('-', '_')}"
            try:
                return self._mcp.call_tool(tool_name, args)
            except Exception as exc:
                logger.warning("agent-desktop MCP fallback to CLI (%s): %s", command, exc)
                self._mcp.close()

        cli_args = [str(self._bin), command]
        pos_args: list[str] = []
        for k, v in args.items():
            if v is None or v is False:
                continue
            if k in ("ref", "ref_id", "value", "text") and k in ("ref", "ref_id"):
                pos_args.insert(0, str(v))
                continue
            flag = f"--{k.replace('_', '-')}"
            if v is True:
                cli_args.append(flag)
            else:
                cli_args.extend([flag, str(v)])
        cli_args.extend(pos_args)
        if stdin_text is not None:
            cli_args.append("--stdin")

        proc = subprocess.run(
            cli_args,
            input=stdin_text,
            capture_output=True,
            text=True,
            timeout=15.0,
            encoding="utf-8",
            errors="replace",
        )
        out = (proc.stdout or "").strip()
        if not out:
            return {"ok": False, "command": command, "error": {"code": "INTERNAL", "message": (proc.stderr or "Empty CLI output").strip()}}
        return json.loads(out.splitlines()[-1].strip())

    def _normalize_error(self, raw: dict[str, Any], default_status: str = "agent_desktop_failed") -> dict[str, Any]:
        err = raw.get("error") if isinstance(raw.get("error"), dict) else {}
        code = str(err.get("code") or "").strip().upper()
        code_map = {
            "STALE_REF": "stale_ref",
            "SNAPSHOT_NOT_FOUND": "stale_ref",
            "AMBIGUOUS_TARGET": "ambiguous_target",
            "ELEMENT_NOT_FOUND": "control_not_found",
            "APP_NOT_FOUND": "application_not_found",
            "WINDOW_NOT_FOUND": "window_not_found",
            "APP_UNRESPONSIVE": "application_not_responding",
            "TIMEOUT": "generation_timeout",
            "PERM_DENIED": "user_intervention_required",
            "POLICY_DENIED": "user_intervention_required",
            "ACTION_NOT_SUPPORTED": "action_not_supported",
            "PLATFORM_NOT_SUPPORTED": "platform_not_supported",
            "INVALID_ARGS": "invalid_arguments",
            "ACTION_FAILED": "action_failed",
        }
        return {
            "ok": False,
            "status": code_map.get(code, default_status),
            "error_code": code or "INTERNAL",
            "message": str(err.get("message") or raw.get("message") or raw.get("text") or "Desktop accessibility operation failed."),
            "details": err.get("details"),
            "disposition": err.get("disposition"),
            "recovery": err.get("recovery"),
        }

    def _register_snapshot(self, data: dict[str, Any]) -> list[dict[str, Any]]:
        snap_id = str(data.get("snapshot_id") or "").strip()
        tree = data.get("tree")
        pruned = prune_accessibility_tree(tree) if tree else []
        refs = {item["ref_id"] for item in pruned if item.get("ref_id")}

        # Recursively collect all ref_ids present even outside pruned subset
        def _collect_refs(node: Any) -> None:
            if isinstance(node, dict):
                if node.get("ref_id"):
                    refs.add(str(node["ref_id"]))
                for ch in (node.get("children") or []):
                    _collect_refs(ch)
            elif isinstance(node, list):
                for x in node:
                    _collect_refs(x)

        _collect_refs(tree)
        if snap_id:
            with self._lock:
                # Supersede prior snapshot so stale refs cannot be reused silently
                for old_id, old_entry in self._snapshots.items():
                    if old_id != snap_id:
                        old_entry["valid"] = False
                self._snapshots[snap_id] = {
                    "snapshot_id": snap_id,
                    "app": data.get("app"),
                    "window_id": data.get("window_id"),
                    "refs": refs,
                    "pruned": pruned,
                    "valid": True,
                    "created_at": time.monotonic(),
                }
                self._active_snapshot_id = snap_id
        return pruned

    def _validate_ref(self, ref: str) -> dict[str, Any]:
        clean = str(ref or "").strip()
        m = _QUALIFIED_REF_RE.match(clean)
        if not m:
            return {"ok": False, "status": "invalid_arguments", "error_code": "INVALID_ARGS", "message": f"Expected snapshot-scoped ref @<snapshot_id>:eN, got '{clean}'."}
        snap_id = m.group(1)
        with self._lock:
            entry = self._snapshots.get(snap_id)
            if entry is None:
                return {"ok": False, "status": "stale_ref", "error_code": "STALE_REF", "message": f"Snapshot '{snap_id}' does not exist or expired."}
            if not entry.get("valid") or (self._active_snapshot_id and snap_id != self._active_snapshot_id):
                return {"ok": False, "status": "stale_ref", "error_code": "STALE_REF", "message": f"Snapshot '{snap_id}' is stale; take a fresh snapshot first."}
            if clean not in entry.get("refs", set()):
                return {"ok": False, "status": "control_not_found", "error_code": "ELEMENT_NOT_FOUND", "message": f"Ref '{clean}' is not in snapshot '{snap_id}'."}
        return {"ok": True, "snapshot_id": snap_id, "ref": clean}

    def invalidate_snapshot(self, snapshot_id: str | None = None) -> None:
        with self._lock:
            target = snapshot_id or self._active_snapshot_id
            if target and target in self._snapshots:
                self._snapshots[target]["valid"] = False
            if target == self._active_snapshot_id:
                self._active_snapshot_id = None

    def list_windows(self, *, app: str | None = None) -> dict[str, Any]:
        t0 = time.perf_counter()
        raw = self._invoke("list-windows", {"app": app} if app else {})
        self._metrics["discovery_ms"].append((time.perf_counter() - t0) * 1000.0)
        if not raw.get("ok"):
            return self._normalize_error(raw, "window_not_found")
        data = raw.get("data") or {}
        windows = data.get("windows") if isinstance(data, dict) else data
        return {"ok": True, "status": "windows_listed", "windows": windows or []}

    def snapshot(
        self,
        *,
        app: str | None = None,
        window_id: str | None = None,
        interactive_only: bool = True,
        compact: bool = True,
        max_depth: int = 8,
        surface: str = "window",
        wait_for: str | None = None,
    ) -> dict[str, Any]:
        t0 = time.perf_counter()
        params: dict[str, Any] = {
            "interactive_only": interactive_only,
            "compact": compact,
            "max_depth": max_depth,
            "surface": surface,
        }
        if app:
            params["app"] = app
        if window_id:
            params["window_id"] = window_id
        if wait_for:
            params["wait_for"] = wait_for
        raw = self._invoke("snapshot", params)
        self._metrics["snapshot_ms"].append((time.perf_counter() - t0) * 1000.0)
        if not raw.get("ok"):
            return self._normalize_error(raw, "window_not_found")
        data = raw.get("data") or {}
        pruned = self._register_snapshot(data)
        window_obj = data.get("window")
        nested_window_id = window_obj.get("id") if isinstance(window_obj, dict) else None
        resolved_window_id = data.get("window_id") or nested_window_id
        return {
            "ok": True,
            "status": "snapshot_captured",
            "snapshot_id": data.get("snapshot_id"),
            "app": data.get("app"),
            "window_id": resolved_window_id,
            "ref_count": data.get("ref_count", len(pruned)),
            "elements": pruned,
            "raw_tree": data.get("tree"),
        }

    def find_elements(
        self,
        *,
        app: str | None = None,
        window_id: str | None = None,
        role: str | None = None,
        name: str | None = None,
        native_id: str | None = None,
        exact: bool = False,
    ) -> dict[str, Any]:
        t0 = time.perf_counter()
        params: dict[str, Any] = {"exact": exact}
        if app:
            params["app"] = app
        if window_id:
            params["window_id"] = window_id
        if role:
            params["role"] = role
        if name:
            params["name"] = name
        if native_id:
            params["native_id"] = native_id
        raw = self._invoke("find", params)
        self._metrics["resolve_ms"].append((time.perf_counter() - t0) * 1000.0)
        if not raw.get("ok"):
            return self._normalize_error(raw, "control_not_found")
        data = raw.get("data") or {}
        matches = list(data.get("matches") or data.get("elements") or [])
        if data.get("snapshot_id"):
            self._register_snapshot({"snapshot_id": data.get("snapshot_id"), "app": app, "window_id": window_id, "tree": matches})
        if len(matches) > 1 and not data.get("selected"):
            return {
                "ok": False,
                "status": "ambiguous_target",
                "error_code": "AMBIGUOUS_TARGET",
                "matches": matches[:10],
                "message": f"Matched {len(matches)} elements for role={role} name={name}; refusing to guess.",
            }
        return {"ok": True, "status": "elements_found", "snapshot_id": data.get("snapshot_id"), "matches": matches}

    def focus_control(self, ref: str) -> dict[str, Any]:
        val = self._validate_ref(ref)
        if not val.get("ok"):
            return val
        raw = self._invoke("focus", {"ref": ref})
        if not raw.get("ok"):
            return self._normalize_error(raw, "focus_verification_failed")
        return {"ok": True, "status": "control_focused", "ref": ref, "data": raw.get("data")}

    def _execute_ref_action(
        self,
        command: str,
        ref: str,
        *,
        app: str | None = None,
        window_id: str | None = None,
        verify_fresh_snapshot: bool = True,
        success_status: str = "click_verified",
        extra_params: dict[str, Any] | None = None,
    ) -> dict[str, Any]:
        val = self._validate_ref(ref)
        if not val.get("ok"):
            return val
        t0 = time.perf_counter()
        params = {"ref": ref}
        if extra_params:
            params.update(extra_params)
        raw = self._invoke(command, params)
        if not raw.get("ok"):
            if str((raw.get("error") or {}).get("code", "")).upper() in ("STALE_REF", "SNAPSHOT_NOT_FOUND"):
                self.invalidate_snapshot(val["snapshot_id"])
            return self._normalize_error(raw, "action_failed")

        # UI state mutated -> supersede prior snapshot and capture fresh verification snapshot when requested
        self.invalidate_snapshot(val["snapshot_id"])
        fresh_snap = None
        if verify_fresh_snapshot:
            fresh_snap = self.snapshot(app=app, window_id=window_id)
        self._metrics["click_verify_ms"].append((time.perf_counter() - t0) * 1000.0)
        return {
            "ok": True,
            "status": success_status,
            "ref": ref,
            "action_data": raw.get("data"),
            "fresh_snapshot": fresh_snap,
        }

    def click_ref(
        self,
        ref: str,
        *,
        app: str | None = None,
        window_id: str | None = None,
        verify_fresh_snapshot: bool = True,
    ) -> dict[str, Any]:
        return self._execute_ref_action(
            "click",
            ref,
            app=app,
            window_id=window_id,
            verify_fresh_snapshot=verify_fresh_snapshot,
            success_status="click_verified",
        )

    def expand_ref(
        self,
        ref: str,
        *,
        app: str | None = None,
        window_id: str | None = None,
        verify_fresh_snapshot: bool = True,
    ) -> dict[str, Any]:
        """Expand a disclosure/menu UIA container semantically using ExpandCollapsePattern."""
        return self._execute_ref_action(
            "expand",
            ref,
            app=app,
            window_id=window_id,
            verify_fresh_snapshot=verify_fresh_snapshot,
            success_status="expand_verified",
        )

    def collapse_ref(
        self,
        ref: str,
        *,
        app: str | None = None,
        window_id: str | None = None,
        verify_fresh_snapshot: bool = True,
    ) -> dict[str, Any]:
        """Collapse an expanded disclosure/menu container semantically."""
        return self._execute_ref_action(
            "collapse",
            ref,
            app=app,
            window_id=window_id,
            verify_fresh_snapshot=verify_fresh_snapshot,
            success_status="collapse_verified",
        )

    def select_ref(
        self,
        ref: str,
        value: str,
        *,
        app: str | None = None,
        window_id: str | None = None,
        verify_fresh_snapshot: bool = True,
    ) -> dict[str, Any]:
        """Select a semantic option inside a combobox, listbox, or radio group."""
        return self._execute_ref_action(
            "select",
            ref,
            app=app,
            window_id=window_id,
            verify_fresh_snapshot=verify_fresh_snapshot,
            success_status="select_verified",
            extra_params={"value": str(value)},
        )

    def scroll_ref(
        self,
        ref: str,
        *,
        direction: str = "down",
        amount: int = 3,
        app: str | None = None,
        window_id: str | None = None,
        verify_fresh_snapshot: bool = True,
    ) -> dict[str, Any]:
        """Scroll an element semantically via ScrollPattern without cursor hijacking."""
        return self._execute_ref_action(
            "scroll",
            ref,
            app=app,
            window_id=window_id,
            verify_fresh_snapshot=verify_fresh_snapshot,
            success_status="scroll_verified",
            extra_params={"direction": str(direction or "down"), "amount": max(1, int(amount))},
        )

    _SUPPORTED_GET_PROPERTIES = frozenset({"text", "value", "title", "bounds", "role", "states"})

    def get_element_property(self, ref: str, *, property_name: str = "text") -> dict[str, Any]:
        """Read text, value, title, bounds, role, or states for a valid snapshot-scoped ref."""
        val = self._validate_ref(ref)
        if not val.get("ok"):
            return val
        requested_prop = str(property_name or "text").strip().casefold()
        # Agent Desktop CLI/MCP accepts text|value|title|bounds|role|states; "text" returns content or accessible name.
        normalized_prop = "text" if requested_prop == "name" else requested_prop
        if normalized_prop not in self._SUPPORTED_GET_PROPERTIES:
            return {
                "ok": False,
                "status": "invalid_arguments",
                "error_code": "INVALID_ARGS",
                "message": f"Unsupported property '{property_name}'. Allowed: {sorted(self._SUPPORTED_GET_PROPERTIES)}",
            }
        raw = self._invoke("get", {"ref": ref, "property": normalized_prop})
        if not raw.get("ok"):
            return self._normalize_error(raw, "property_read_failed")
        data = raw.get("data") or {}
        return {
            "ok": True,
            "status": "property_read",
            "ref": ref,
            "property": normalized_prop,
            "requested_property": requested_prop,
            "value": data.get(normalized_prop, data.get(requested_prop, data.get("value", data.get("text")))),
            "data": data,
        }

    def recover_stale_reference(
        self,
        *,
        app: str | None = None,
        window_id: str | None = None,
        role: str | None = None,
        name: str | None = None,
    ) -> dict[str, Any]:
        """Invalidate stale snapshots and resolve a fresh window + element reference."""
        self.invalidate_snapshot()
        wins = self.list_windows(app=app)
        if not wins.get("ok") or not wins.get("windows"):
            return wins if not wins.get("ok") else {"ok": False, "status": "window_not_found", "app": app}
        target_win = str(window_id or wins["windows"][0].get("id") or "")
        snap = self.snapshot(app=app, window_id=target_win or None)
        if not snap.get("ok"):
            return snap
        if role or name:
            found = self.find_elements(app=app, window_id=target_win or None, role=role, name=name)
            return {**found, "recovered_window_id": target_win, "fresh_snapshot": snap}
        return {"ok": True, "status": "snapshot_recovered", "recovered_window_id": target_win, "fresh_snapshot": snap}

    def _execute_text_mutation(
        self,
        command: str,
        ref: str,
        text: str,
        *,
        app: str | None = None,
        window_id: str | None = None,
        verify_readback: bool = True,
        verify_fresh_snapshot: bool = True,
        default_error_status: str = "typing_rejected",
        success_status: str = "type_verified",
    ) -> dict[str, Any]:
        val = self._validate_ref(ref)
        if not val.get("ok"):
            return val
        t0 = time.perf_counter()
        raw = self._invoke(command, {"ref": ref}, stdin_text=str(text))
        if not raw.get("ok"):
            if str((raw.get("error") or {}).get("code", "")).upper() in ("STALE_REF", "SNAPSHOT_NOT_FOUND"):
                self.invalidate_snapshot(val["snapshot_id"])
            return self._normalize_error(raw, default_error_status)

        readback_val = None
        if verify_readback:
            get_res = self._invoke("get", {"ref": ref, "property": "value"})
            if get_res.get("ok"):
                readback_val = str((get_res.get("data") or {}).get("value") or "")
                if str(text).strip() and str(text).strip()[:60] not in readback_val:
                    return {
                        "ok": False,
                        "status": "insertion_not_verified",
                        "ref": ref,
                        "observed_value": readback_val[:120],
                        "message": "Written text was not confirmed by accessibility value readback.",
                    }

        self.invalidate_snapshot(val["snapshot_id"])
        fresh_snap = self.snapshot(app=app, window_id=window_id) if verify_fresh_snapshot else None
        self._metrics["text_verify_ms"].append((time.perf_counter() - t0) * 1000.0)
        return {
            "ok": True,
            "status": success_status,
            "ref": ref,
            "verified_value": readback_val,
            "fresh_snapshot": fresh_snap,
        }

    def set_value_ref(
        self,
        ref: str,
        value: str,
        *,
        app: str | None = None,
        window_id: str | None = None,
        verify_readback: bool = True,
        verify_fresh_snapshot: bool = True,
    ) -> dict[str, Any]:
        """Set control value via headless semantic ValuePattern.SetValue without focus stealing."""
        return self._execute_text_mutation(
            "set-value",
            ref,
            value,
            app=app,
            window_id=window_id,
            verify_readback=verify_readback,
            verify_fresh_snapshot=verify_fresh_snapshot,
            default_error_status="set_value_rejected",
            success_status="value_set_verified",
        )

    def type_ref(
        self,
        ref: str,
        text: str,
        *,
        app: str | None = None,
        window_id: str | None = None,
        verify_readback: bool = True,
        verify_fresh_snapshot: bool = True,
    ) -> dict[str, Any]:
        return self._execute_text_mutation(
            "type",
            ref,
            text,
            app=app,
            window_id=window_id,
            verify_readback=verify_readback,
            verify_fresh_snapshot=verify_fresh_snapshot,
            default_error_status="typing_rejected",
            success_status="type_verified",
        )

    def get_metrics(self) -> dict[str, Any]:
        with self._lock:
            out: dict[str, Any] = {}
            for k, vals in self._metrics.items():
                out[k] = {
                    "count": len(vals),
                    "avg_ms": round(sum(vals) / len(vals), 3) if vals else 0.0,
                    "last_ms": round(vals[-1], 3) if vals else 0.0,
                }
            return out
