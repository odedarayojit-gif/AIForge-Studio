"""Selective Microsoft UFO (UFO2 / UFO3) Adapter and Capability Router for AIForge Studio.

Adapted cleanly from Microsoft UFO (MIT License) to complement -- never replace or duplicate --
AIForge's existing drivers:
- Chrome Extension driver (primary for Chrome/Brave tabs & ChatGPT Web)
- Vercel Agent Desktop driver (primary Windows semantic UIA @ref discovery & execution)
- UniversalUIAInspector & DesktopControlDriver (built-in UIA & verified coordinate fallback)

Provided optional capabilities (graceful degradation when optional Windows COM/visual backends are absent):
1. CapabilityRouter with exclusive per-HWND driver leasing (prevents two drivers touching one HWND concurrently).
2. WinCOMAppAdapter for Office/Shell native COM automation (Word, Excel, PowerPoint, Explorer).
3. VisualHybridGroundingFallback merging UIA + visual detections via IoU only when semantic UIA misses controls.
4. UFOKnowledgeStore for privacy-scrubbed execution-trace adaptive knowledge and app-specific hints.
5. SpeculativeBatchValidator for bounded, fail-closed multi-action batching respecting user approvals.
"""

from __future__ import annotations

import json
import os
import threading
import time
from contextlib import contextmanager
from dataclasses import asdict, dataclass, field
from pathlib import Path
from typing import Any, Callable, Iterator

import ui_autonomy_engine
from ui_autonomy_engine import _sanitize_value


DRIVER_CHROME_EXTENSION = "chrome_extension"
DRIVER_AGENT_DESKTOP = "agent_desktop"
DRIVER_UFO_COM = "microsoft_ufo_com"
DRIVER_UFO_HYBRID = "microsoft_ufo_hybrid"
DRIVER_WINDOWS_UIA = "windows_uia_inspector"
DRIVER_DESKTOP_CONTROL = "desktop_control"

WINCOM_PROCESS_MAP: dict[str, str] = {
    "winword": "Word.Application",
    "winword.exe": "Word.Application",
    "word": "Word.Application",
    "excel": "Excel.Application",
    "excel.exe": "Excel.Application",
    "powerpnt": "PowerPoint.Application",
    "powerpnt.exe": "PowerPoint.Application",
    "powerpoint": "PowerPoint.Application",
    "explorer": "Shell.Application",
    "explorer.exe": "Shell.Application",
}

WINCOM_SUPPORTED_OPERATIONS: dict[str, frozenset[str]] = {
    "Word.Application": frozenset({"read_document_summary", "read_state", "save", "insert_table"}),
    "Excel.Application": frozenset({"read_sheet_preview", "read_state", "insert_table", "save"}),
    "PowerPoint.Application": frozenset({"read_slides_summary", "read_state", "save"}),
    "Shell.Application": frozenset({"read_explorer_path", "read_state"}),
}

APP_CAPABILITY_HINTS: dict[str, dict[str, Any]] = {
    "winword": {
        "framework": "win32_office_com",
        "supports_wincom": True,
        "notes": "Prefer WinCOM document APIs for structured read/save/table ops; UIA for ribbons.",
    },
    "excel": {
        "framework": "win32_office_com",
        "supports_wincom": True,
        "notes": "Prefer WinCOM workbook/cell APIs over simulated grid clicks.",
    },
    "powerpnt": {
        "framework": "win32_office_com",
        "supports_wincom": True,
        "notes": "Prefer WinCOM slide collection APIs for structured edits and state inspection.",
    },
    "chrome": {
        "framework": "chromium_extension",
        "supports_wincom": False,
        "notes": "Primary DOM control via Chrome Extension; fall back to Agent Desktop for browser chrome UI.",
    },
    "brave": {
        "framework": "chromium_extension",
        "supports_wincom": False,
        "notes": "Primary DOM control via Chrome Extension; fall back to Agent Desktop for browser chrome UI.",
    },
    "antigravity": {
        "framework": "electron_uia",
        "supports_wincom": False,
        "notes": "Semantic UIA @ref primary via AgentDesktopDriver; hybrid visual fallback only if canvas stripped.",
    },
    "code": {
        "framework": "electron_uia",
        "supports_wincom": False,
        "notes": "Semantic UIA @ref primary; editor panes often expose limited child UIA nodes.",
    },
    "idea64": {
        "framework": "jvm_swing_uia",
        "supports_wincom": False,
        "notes": "Prefer IntelliJ Connector / Agent Desktop UIA; hybrid visual fallback for custom Swing widgets.",
    },
}

DEFAULT_MAX_SPECULATIVE_BATCH = 5
SENSITIVE_BATCH_OPS = frozenset({"submit", "send", "delete", "remove", "save_as", "execute_shell", "overwrite"})


def default_ufo_knowledge_path() -> Path:
    base = os.environ.get("LOCALAPPDATA") or os.environ.get("APPDATA") or str(Path.home())
    return Path(base) / "AIForge" / "ufo_execution_traces.json"


def _normalize_app_key(application: str) -> str:
    raw = str(application or "").strip().casefold()
    if raw.endswith(".exe"):
        raw = raw[:-4]
    if "word" in raw or raw == "winword":
        return "winword"
    if "excel" in raw:
        return "excel"
    if "powerpoint" in raw or "powerpnt" in raw:
        return "powerpnt"
    if "explorer" in raw:
        return "explorer"
    if "chrome" in raw:
        return "chrome"
    if "brave" in raw:
        return "brave"
    if "antigravity" in raw:
        return "antigravity"
    if raw in ("vscode", "vs code", "code"):
        return "code"
    if "intellij" in raw or "idea" in raw:
        return "idea64"
    return raw or "unknown"


def compute_bbox_iou(box_a: tuple[int, int, int, int], box_b: tuple[int, int, int, int]) -> float:
    """Compute Intersection-over-Union between two (left, top, right, bottom) boxes."""
    ax0, ay0, ax1, ay1 = box_a
    bx0, by0, bx1, by1 = box_b
    ix0 = max(ax0, bx0)
    iy0 = max(ay0, by0)
    ix1 = min(ax1, bx1)
    iy1 = min(ay1, by1)
    iw = max(0, ix1 - ix0)
    ih = max(0, iy1 - iy0)
    inter = iw * ih
    if inter <= 0:
        return 0.0
    area_a = max(0, ax1 - ax0) * max(0, ay1 - ay0)
    area_b = max(0, bx1 - bx0) * max(0, by1 - by0)
    denom = area_a + area_b - inter
    return float(inter) / float(denom) if denom > 0 else 0.0


@dataclass(frozen=True)
class CapabilityRouteDecision:
    selected_driver: str
    reason: str
    fallback_chain: tuple[str, ...]
    application: str
    operation: str
    hwnd: int | None = None
    tab_id: int | None = None
    exclusive_driver_lock: bool = True

    def to_dict(self) -> dict[str, Any]:
        return {
            "selected_driver": self.selected_driver,
            "reason": self.reason,
            "fallback_chain": list(self.fallback_chain),
            "application": self.application,
            "operation": self.operation,
            "hwnd": self.hwnd,
            "tab_id": self.tab_id,
            "exclusive_driver_lock": self.exclusive_driver_lock,
        }


class UFOKnowledgeStore:
    """Privacy-scrubbed execution-trace adaptive knowledge and app-hint retriever."""

    def __init__(self, path: str | Path | None = None) -> None:
        self._path = Path(path) if path is not None else default_ufo_knowledge_path()
        self._lock = threading.Lock()
        self._data: dict[str, Any] = {"traces": {}, "app_stats": {}}
        self._loaded = False

    def _ensure_loaded(self) -> None:
        if self._loaded:
            return
        self._loaded = True
        try:
            if self._path.exists():
                parsed = json.loads(self._path.read_text(encoding="utf-8"))
                if isinstance(parsed, dict):
                    self._data["traces"] = dict(parsed.get("traces") or {})
                    self._data["app_stats"] = dict(parsed.get("app_stats") or {})
        except Exception:
            self._data = {"traces": {}, "app_stats": {}}

    def _persist(self) -> None:
        try:
            self._path.parent.mkdir(parents=True, exist_ok=True)
            self._path.write_text(json.dumps(self._data, indent=2, sort_keys=True), encoding="utf-8")
        except Exception:
            pass

    def record_trace(
        self,
        *,
        application: str,
        operation: str,
        driver: str,
        ok: bool,
        verified: bool = True,
        latency_ms: float = 0.0,
        control_hint: str = "",
        detail: str = "",
        failure_reason: str = "",
        recovery_strategy: str = "",
    ) -> dict[str, Any]:
        app_key = _normalize_app_key(application)
        op_key = str(operation or "unknown").strip().casefold()
        drv_key = str(driver or "unknown").strip().casefold()
        trace_key = f"{app_key}::{op_key}::{drv_key}"

        with self._lock:
            self._ensure_loaded()
            entry = dict(self._data["traces"].get(trace_key) or {
                "application": app_key,
                "operation": op_key,
                "driver": drv_key,
                "success_count": 0,
                "verified_success_count": 0,
                "unverified_success_count": 0,
                "failure_count": 0,
                "failure_reasons": [],
                "recovery_strategies": [],
                "avg_latency_ms": 0.0,
                "last_control_hint": "",
                "last_detail": "",
                "verified_trusted": False,
                "updated_at": 0.0,
            })
            total_before = int(entry.get("success_count", 0)) + int(entry.get("failure_count", 0))
            if ok:
                entry["success_count"] = int(entry.get("success_count", 0)) + 1
                if verified:
                    entry["verified_success_count"] = int(entry.get("verified_success_count", 0)) + 1
                    entry["verified_trusted"] = True
                else:
                    entry["unverified_success_count"] = int(entry.get("unverified_success_count", 0)) + 1
            else:
                entry["failure_count"] = int(entry.get("failure_count", 0)) + 1
                if failure_reason:
                    reasons = list(entry.get("failure_reasons") or [])
                    clean_reason = str(_sanitize_value(failure_reason))[:80]
                    if clean_reason and clean_reason not in reasons:
                        reasons.append(clean_reason)
                    entry["failure_reasons"] = reasons[-8:]
            if recovery_strategy and ok and verified:
                recovs = list(entry.get("recovery_strategies") or [])
                clean_rec = str(_sanitize_value(recovery_strategy))[:80]
                if clean_rec and clean_rec not in recovs:
                    recovs.append(clean_rec)
                entry["recovery_strategies"] = recovs[-6:]

            prev_avg = float(entry.get("avg_latency_ms", 0.0))
            entry["avg_latency_ms"] = round(
                ((prev_avg * total_before) + max(0.0, float(latency_ms))) / float(total_before + 1),
                3,
            )
            if control_hint:
                entry["last_control_hint"] = str(_sanitize_value(control_hint))[:120]
            if detail:
                entry["last_detail"] = str(_sanitize_value(detail))[:180]
            entry["updated_at"] = round(time.time(), 3)
            self._data["traces"][trace_key] = entry

            app_stat = dict(self._data["app_stats"].get(app_key) or {"preferred_driver": None, "runs": 0})
            app_stat["runs"] = int(app_stat.get("runs", 0)) + 1
            # Never auto-trust an unverified action as preferred_driver
            if ok and verified:
                app_stat["preferred_driver"] = drv_key
            self._data["app_stats"][app_key] = app_stat
            self._persist()
            return dict(entry)

    def get_verified_guidance(self, application: str, operation: str = "") -> dict[str, Any]:
        """Return only execution traces backed by verified outcomes; never trust unverified actions."""
        raw = self.lookup_guidance(application, operation=operation)
        verified_traces = [
            t for t in raw.get("traces", [])
            if int(t.get("verified_success_count", 0)) > 0 and bool(t.get("verified_trusted", False))
        ]
        return {
            "application": raw.get("application"),
            "preferred_driver": raw.get("preferred_driver") if verified_traces else None,
            "verified_traces": verified_traces,
            "requires_verification": not bool(verified_traces),
        }

    def lookup_guidance(self, application: str, operation: str = "") -> dict[str, Any]:
        app_key = _normalize_app_key(application)
        op_key = str(operation or "").strip().casefold()
        static_hint = dict(APP_CAPABILITY_HINTS.get(app_key) or {
            "framework": "generic_windows_uia",
            "supports_wincom": app_key in WINCOM_PROCESS_MAP,
            "notes": "Use semantic UIA @ref discovery first; visual fallback only on missing/custom surfaces.",
        })
        with self._lock:
            self._ensure_loaded()
            matching_traces = [
                dict(v)
                for v in self._data["traces"].values()
                if v.get("application") == app_key and (not op_key or v.get("operation") == op_key)
            ]
            matching_traces.sort(
                key=lambda row: (int(row.get("success_count", 0)) - int(row.get("failure_count", 0)), -float(row.get("avg_latency_ms", 0.0))),
                reverse=True,
            )
            app_stat = dict(self._data["app_stats"].get(app_key) or {})
        return {
            "application": app_key,
            "hint": static_hint,
            "preferred_driver": app_stat.get("preferred_driver"),
            "traces": matching_traces[:5],
        }

    def snapshot_all(self) -> dict[str, Any]:
        with self._lock:
            self._ensure_loaded()
            return json.loads(json.dumps(self._data))


class WinCOMAppAdapter:
    """Optional Win32 COM automation adapter adapted selectively from Microsoft UFO2 app_apis."""

    def __init__(self, com_connector: Callable[[str], Any] | None = None) -> None:
        self._custom_connector = com_connector

    def supports_app(self, application: str) -> str | None:
        app_key = _normalize_app_key(application)
        return WINCOM_PROCESS_MAP.get(app_key)

    def supports_operation(self, application: str, operation: str) -> bool:
        clsid = self.supports_app(application)
        if not clsid:
            return False
        op = str(operation or "").strip().casefold()
        return op in WINCOM_SUPPORTED_OPERATIONS.get(clsid, frozenset())

    def is_com_runtime_available(self) -> bool:
        if self._custom_connector is not None:
            return True
        if os.name != "nt":
            return False
        try:
            import win32com.client  # noqa: F401
            return True
        except Exception:
            return False

    def _connect(self, clsid: str) -> Any:
        if self._custom_connector is not None:
            return self._custom_connector(clsid)
        if os.name != "nt":
            raise RuntimeError("win32com requires Windows")
        import win32com.client  # type: ignore

        try:
            return win32com.client.GetActiveObject(clsid)
        except Exception:
            return win32com.client.Dispatch(clsid)

    @staticmethod
    def _validate_target_path(path: str) -> tuple[bool, str]:
        raw = str(path or "").strip()
        if not raw:
            return False, "Empty file path"
        if ".." in Path(raw).parts:
            return False, "Parent traversal ('..') is blocked"
        resolved = str(Path(raw).resolve()).casefold()
        for blocked_prefix in ("c:\\windows", "c:\\program files"):
            if resolved.startswith(blocked_prefix):
                return False, f"Protected system path is blocked: {blocked_prefix}"
        return True, resolved

    def execute_operation(
        self,
        *,
        application: str,
        operation: str,
        params: dict[str, Any] | None = None,
    ) -> dict[str, Any]:
        started = time.perf_counter()
        clsid = self.supports_app(application)
        op = str(operation or "").strip().casefold()
        args = dict(params or {})

        if not clsid:
            return {"ok": False, "status": "wincom_unsupported_app", "driver": DRIVER_UFO_COM, "application": application}
        if op not in WINCOM_SUPPORTED_OPERATIONS.get(clsid, frozenset()):
            return {"ok": False, "status": "wincom_unsupported_operation", "driver": DRIVER_UFO_COM, "operation": op, "clsid": clsid}
        if not self.is_com_runtime_available():
            return {"ok": False, "status": "com_unavailable", "driver": DRIVER_UFO_COM, "clsid": clsid}

        try:
            app_obj = None
            last_connect_err: Exception | None = None
            for attempt in range(3):
                try:
                    app_obj = self._connect(clsid)
                    if app_obj is not None:
                        break
                except Exception as conn_exc:
                    last_connect_err = conn_exc
                if attempt < 2:
                    time.sleep(0.25)
            if app_obj is None:
                if last_connect_err is not None:
                    raise last_connect_err
                return {"ok": False, "status": "com_object_not_found", "driver": DRIVER_UFO_COM, "clsid": clsid}

            def _safe_app_meta() -> dict[str, Any]:
                meta: dict[str, Any] = {}
                for attr, key in (("Name", "application_name"), ("Version", "version")):
                    try:
                        val = getattr(app_obj, attr, None)
                        if val is not None:
                            meta[key] = str(val)
                    except Exception:
                        pass
                for hwnd_attr in ("Hwnd", "HWND"):
                    try:
                        hv = getattr(app_obj, hwnd_attr, None)
                        if isinstance(hv, int) and hv > 0:
                            meta["app_hwnd"] = hv
                            break
                    except Exception:
                        pass
                return meta

            def _safe_com_count(coll: Any) -> int:
                if coll is None:
                    return 0
                try:
                    val = getattr(coll, "Count", 0)
                    if isinstance(val, (int, float)) and not isinstance(val, bool):
                        return max(0, int(val))
                except Exception:
                    pass
                return 0

            if clsid == "Excel.Application":
                wbs = getattr(app_obj, "Workbooks", None)
                wb_count = _safe_com_count(wbs)
                if op == "read_state":
                    meta = _safe_app_meta()
                    wb_name = ""
                    if wb_count > 0:
                        try:
                            wb = getattr(app_obj, "ActiveWorkbook", None) or wbs(1)
                            wb_name = str(getattr(wb, "Name", "") or "")
                        except Exception:
                            wb_name = ""
                    return {
                        "ok": True,
                        "status": "wincom_executed",
                        "driver": DRIVER_UFO_COM,
                        "clsid": clsid,
                        **meta,
                        "open_workbooks": wb_count,
                        "workbook": wb_name or None,
                        "elapsed_ms": round((time.perf_counter() - started) * 1000.0, 2),
                    }
                wb = getattr(app_obj, "ActiveWorkbook", None)
                if wb is None and wb_count > 0 and wbs is not None:
                    try:
                        wb = wbs(1)
                    except Exception:
                        wb = None
                if wb is None:
                    return {"ok": False, "status": "com_object_not_found", "driver": DRIVER_UFO_COM, "clsid": clsid}
                if op == "read_sheet_preview":
                    sheet_ref = args.get("sheet_name", 1)
                    sheet = wb.Sheets(sheet_ref)
                    used = getattr(sheet, "UsedRange", None)
                    val = getattr(used, "Value", None) if used is not None else None
                    rows = []
                    if isinstance(val, tuple):
                        for r in val[:20]:
                            rows.append(list(r[:12]) if isinstance(r, tuple) else [r])
                    elif val is not None:
                        rows = [[val]]
                    return {
                        "ok": True,
                        "status": "wincom_executed",
                        "driver": DRIVER_UFO_COM,
                        "clsid": clsid,
                        "workbook": str(getattr(wb, "Name", "")),
                        "rows_preview": rows,
                        "elapsed_ms": round((time.perf_counter() - started) * 1000.0, 2),
                    }
                if op == "insert_table":
                    table = args.get("table") or []
                    sheet_ref = args.get("sheet_name", 1)
                    start_row = max(1, int(args.get("start_row", 1)))
                    start_col = max(1, int(args.get("start_col", 1)))
                    sheet = wb.Sheets(sheet_ref)
                    for i, row in enumerate(table):
                        for j, cell_val in enumerate(row):
                            sheet.Cells(start_row + i, start_col + j).Value = cell_val
                    return {
                        "ok": True,
                        "status": "wincom_executed",
                        "driver": DRIVER_UFO_COM,
                        "clsid": clsid,
                        "rows_written": len(table),
                        "elapsed_ms": round((time.perf_counter() - started) * 1000.0, 2),
                    }
                if op == "save":
                    wb.Save()
                    return {
                        "ok": True,
                        "status": "wincom_executed",
                        "driver": DRIVER_UFO_COM,
                        "clsid": clsid,
                        "elapsed_ms": round((time.perf_counter() - started) * 1000.0, 2),
                    }

            if clsid == "Word.Application":
                docs = getattr(app_obj, "Documents", None)
                doc_count = _safe_com_count(docs)
                if op == "read_state":
                    meta = _safe_app_meta()
                    doc_name = ""
                    if doc_count > 0:
                        try:
                            doc = getattr(app_obj, "ActiveDocument", None) or docs(1)
                            doc_name = str(getattr(doc, "Name", "") or "")
                        except Exception:
                            doc_name = ""
                    return {
                        "ok": True,
                        "status": "wincom_executed",
                        "driver": DRIVER_UFO_COM,
                        "clsid": clsid,
                        **meta,
                        "open_documents": doc_count,
                        "document": doc_name or None,
                        "elapsed_ms": round((time.perf_counter() - started) * 1000.0, 2),
                    }
                doc = getattr(app_obj, "ActiveDocument", None)
                if doc is None:
                    return {"ok": False, "status": "com_object_not_found", "driver": DRIVER_UFO_COM, "clsid": clsid}
                if op == "read_document_summary":
                    doc_range = doc.Range()
                    text = str(getattr(doc_range, "Text", "") or "")
                    return {
                        "ok": True,
                        "status": "wincom_executed",
                        "driver": DRIVER_UFO_COM,
                        "clsid": clsid,
                        "document": str(getattr(doc, "Name", "")),
                        "text_preview": text[:1000],
                        "char_count": len(text),
                        "elapsed_ms": round((time.perf_counter() - started) * 1000.0, 2),
                    }
                if op == "insert_table":
                    rows = max(1, int(args.get("rows", 2)))
                    cols = max(1, int(args.get("columns", 2)))
                    end_range = doc.Range()
                    end_range.Collapse(0)
                    doc.Tables.Add(end_range, rows, cols)
                    return {
                        "ok": True,
                        "status": "wincom_executed",
                        "driver": DRIVER_UFO_COM,
                        "clsid": clsid,
                        "rows": rows,
                        "columns": cols,
                        "elapsed_ms": round((time.perf_counter() - started) * 1000.0, 2),
                    }
                if op == "save":
                    doc.Save()
                    return {
                        "ok": True,
                        "status": "wincom_executed",
                        "driver": DRIVER_UFO_COM,
                        "clsid": clsid,
                        "elapsed_ms": round((time.perf_counter() - started) * 1000.0, 2),
                    }

            if clsid == "PowerPoint.Application":
                press = getattr(app_obj, "Presentations", None)
                pres_count = _safe_com_count(press)
                if op == "read_state":
                    meta = _safe_app_meta()
                    pres_name = ""
                    if pres_count > 0:
                        try:
                            pres = getattr(app_obj, "ActivePresentation", None) or press(1)
                            pres_name = str(getattr(pres, "Name", "") or "")
                        except Exception:
                            pres_name = ""
                    return {
                        "ok": True,
                        "status": "wincom_executed",
                        "driver": DRIVER_UFO_COM,
                        "clsid": clsid,
                        **meta,
                        "open_presentations": pres_count,
                        "presentation": pres_name or None,
                        "elapsed_ms": round((time.perf_counter() - started) * 1000.0, 2),
                    }
                pres = getattr(app_obj, "ActivePresentation", None)
                if pres is None:
                    return {"ok": False, "status": "com_object_not_found", "driver": DRIVER_UFO_COM, "clsid": clsid}
                if op == "read_slides_summary":
                    slides = getattr(pres, "Slides", None)
                    count = int(getattr(slides, "Count", 0)) if slides is not None else 0
                    return {
                        "ok": True,
                        "status": "wincom_executed",
                        "driver": DRIVER_UFO_COM,
                        "clsid": clsid,
                        "presentation": str(getattr(pres, "Name", "")),
                        "slide_count": count,
                        "elapsed_ms": round((time.perf_counter() - started) * 1000.0, 2),
                    }
                if op == "save":
                    pres.Save()
                    return {
                        "ok": True,
                        "status": "wincom_executed",
                        "driver": DRIVER_UFO_COM,
                        "clsid": clsid,
                        "elapsed_ms": round((time.perf_counter() - started) * 1000.0, 2),
                    }

            if clsid == "Shell.Application":
                wins = list(app_obj.Windows()) if hasattr(app_obj, "Windows") else []
                paths = [str(getattr(w, "LocationURL", "") or "") for w in wins[:10]]
                win_details = []
                for w in wins[:10]:
                    try:
                        wh = int(getattr(w, "HWND", 0) or 0)
                    except Exception:
                        wh = 0
                    win_details.append({
                        "hwnd": wh,
                        "location_url": str(getattr(w, "LocationURL", "") or ""),
                        "location_name": str(getattr(w, "LocationName", "") or ""),
                    })
                return {
                    "ok": True,
                    "status": "wincom_executed",
                    "driver": DRIVER_UFO_COM,
                    "clsid": clsid,
                    "explorer_locations": paths,
                    "explorer_windows": win_details,
                    "elapsed_ms": round((time.perf_counter() - started) * 1000.0, 2),
                }

            return {"ok": False, "status": "wincom_unhandled", "driver": DRIVER_UFO_COM, "clsid": clsid}
        except Exception as exc:
            return {
                "ok": False,
                "status": "wincom_error",
                "driver": DRIVER_UFO_COM,
                "clsid": clsid,
                "message": str(exc),
                "elapsed_ms": round((time.perf_counter() - started) * 1000.0, 2),
            }


class VisualHybridGroundingFallback:
    """Visual/UIA hybrid control merger adapted selectively from Microsoft UFO2."""

    def __init__(
        self,
        visual_detector: Callable[[dict[str, Any], bytes, str], list[dict[str, Any]]] | None = None,
        *,
        iou_merge_threshold: float = 0.5,
    ) -> None:
        self._visual_detector = visual_detector
        self._iou_threshold = float(iou_merge_threshold)

    def is_configured(self) -> bool:
        return self._visual_detector is not None

    def merge_uia_and_visual(
        self,
        *,
        uia_elements: list[dict[str, Any]],
        visual_elements: list[dict[str, Any]],
        observation: dict[str, Any] | None = None,
        query: str = "",
        category: str = "",
    ) -> dict[str, Any]:
        """Merge semantic UIA controls with visual detections; UIA wins overlapping boxes."""
        merged: list[dict[str, Any]] = []
        uia_boxes: list[tuple[int, int, int, int]] = []
        for idx, item in enumerate(uia_elements or []):
            copy_item = dict(item)
            copy_item.setdefault("source", "uia")
            merged.append(copy_item)
            box = self._extract_box(copy_item)
            if box is not None:
                uia_boxes.append(box)

        added_visual = 0
        for v_idx, v_item in enumerate(visual_elements or [], start=1):
            vbox = self._extract_box(v_item)
            overlaps_uia = False
            if vbox is not None:
                for ubox in uia_boxes:
                    if compute_bbox_iou(vbox, ubox) >= self._iou_threshold:
                        overlaps_uia = True
                        break
            if overlaps_uia:
                continue
            added_visual += 1
            norm = dict(v_item)
            norm["source"] = "ufo_visual_grounding"
            norm["id"] = str(norm.get("id") or f"ufo_v{added_visual}")
            if vbox is not None and ("center_x" not in norm or "center_y" not in norm):
                norm["center_x"] = (vbox[0] + vbox[2]) // 2
                norm["center_y"] = (vbox[1] + vbox[3]) // 2
            merged.append(norm)

        best = self._select_best_match(merged, query=query, category=category)
        return {
            "ok": best is not None,
            "status": "hybrid_controls_discovered" if best is not None else "hybrid_control_not_found",
            "driver": DRIVER_UFO_HYBRID,
            "uia_count": len(uia_elements or []),
            "visual_added_count": added_visual,
            "elements": merged,
            "best": best,
            "observation": dict(observation or {}),
        }

    def discover_with_fallback(
        self,
        *,
        uia_elements: list[dict[str, Any]],
        observation: dict[str, Any],
        frame_bytes: bytes = b"",
        application: str = "",
        query: str = "",
        category: str = "",
        max_observation_age_seconds: float = 5.0,
    ) -> dict[str, Any]:
        captured_at = float(observation.get("captured_at") or 0.0)
        if captured_at > 0 and (time.time() - captured_at) > max_observation_age_seconds:
            return {
                "ok": False,
                "status": "stale_screenshot",
                "driver": DRIVER_UFO_HYBRID,
                "message": "Visual grounding refused because observation frame is stale.",
            }
        if self._visual_detector is None:
            return {
                "ok": False,
                "status": "visual_grounding_unavailable",
                "driver": DRIVER_UFO_HYBRID,
                "message": "Visual grounding detector is not configured; fail-closed.",
            }
        visual_raw = list(self._visual_detector(observation, frame_bytes, application) or [])
        return self.merge_uia_and_visual(
            uia_elements=uia_elements,
            visual_elements=visual_raw,
            observation=observation,
            query=query,
            category=category,
        )

    @staticmethod
    def _extract_box(item: dict[str, Any]) -> tuple[int, int, int, int] | None:
        bbox = item.get("bbox") or item.get("rect")
        if isinstance(bbox, dict):
            try:
                l = int(bbox.get("left", bbox.get("x", 0)))
                t = int(bbox.get("top", bbox.get("y", 0)))
                if "right" in bbox and "bottom" in bbox:
                    return (l, t, int(bbox["right"]), int(bbox["bottom"]))
                if "width" in bbox and "height" in bbox:
                    return (l, t, l + int(bbox["width"]), t + int(bbox["height"]))
            except (TypeError, ValueError):
                return None
        if isinstance(bbox, (list, tuple)) and len(bbox) == 4:
            try:
                return (int(bbox[0]), int(bbox[1]), int(bbox[2]), int(bbox[3]))
            except (TypeError, ValueError):
                return None
        if all(k in item for k in ("x0", "y0", "x1", "y1")):
            try:
                return (int(item["x0"]), int(item["y0"]), int(item["x1"]), int(item["y1"]))
            except (TypeError, ValueError):
                return None
        return None

    @staticmethod
    def _select_best_match(
        elements: list[dict[str, Any]],
        *,
        query: str,
        category: str,
    ) -> dict[str, Any] | None:
        q = str(query or "").strip().casefold()
        cat = str(category or "").strip().casefold()
        scored: list[tuple[int, dict[str, Any]]] = []
        for el in elements:
            text = " ".join([
                str(el.get("name") or ""),
                str(el.get("label") or ""),
                str(el.get("control_type") or ""),
                str(el.get("role") or ""),
                str(el.get("category") or ""),
            ]).casefold()
            score = 0
            if q and q in text:
                score += 6
            elif q:
                for tok in q.split():
                    if tok in text:
                        score += 2
            if cat and cat in text:
                score += 3
            if el.get("source") == "uia":
                score += 1  # Prefer structural UIA match on equal scores
            if score > 0 or (not q and not cat):
                scored.append((score, el))
        if not scored:
            return None
        scored.sort(key=lambda pair: pair[0], reverse=True)
        return scored[0][1]


@dataclass(frozen=True)
class SpeculativeActionStep:
    operation: str
    target: str = ""
    value: str = ""
    category: str = ""
    expected_snapshot_id: str | None = None
    expected_hwnd: int | None = None
    sensitive: bool = False


class SpeculativeBatchValidator:
    """Safe bounded multi-action speculative executor modeled on UFO2 safe_guard (disabled by default)."""

    def __init__(
        self,
        *,
        max_batch_size: int = DEFAULT_MAX_SPECULATIVE_BATCH,
        safe_guard: bool = True,
        enabled: bool = False,
    ) -> None:
        self.max_batch_size = max(1, int(max_batch_size))
        self.safe_guard = bool(safe_guard)
        self.enabled = bool(enabled)

    def validate_batch(
        self,
        steps: list[SpeculativeActionStep],
        *,
        user_approved: bool = False,
        current_hwnd: int | None = None,
        current_snapshot_id: str | None = None,
    ) -> dict[str, Any]:
        if not self.enabled:
            return {
                "ok": False,
                "status": "speculative_batches_disabled",
                "message": "Speculative batching stays disabled until live WinSta0\\Default validation proves safety.",
            }
        if not steps:
            return {"ok": False, "status": "empty_speculative_batch"}
        if len(steps) > self.max_batch_size:
            return {
                "ok": False,
                "status": "speculative_batch_limit_exceeded",
                "max_batch_size": self.max_batch_size,
                "requested": len(steps),
            }
        for idx, step in enumerate(steps):
            op = str(step.operation or "").strip().casefold()
            is_sensitive = bool(step.sensitive) or op in SENSITIVE_BATCH_OPS
            if self.safe_guard and is_sensitive and not user_approved:
                return {
                    "ok": False,
                    "status": "approval_required",
                    "blocked_step_index": idx,
                    "operation": op,
                    "message": "Speculative batch cannot bypass approval on sensitive step.",
                }
            if step.expected_hwnd is not None and current_hwnd is not None and int(step.expected_hwnd) != int(current_hwnd):
                return {
                    "ok": False,
                    "status": "window_identity_mismatch",
                    "blocked_step_index": idx,
                    "expected_hwnd": step.expected_hwnd,
                    "actual_hwnd": current_hwnd,
                }
            if (
                step.expected_snapshot_id is not None
                and current_snapshot_id is not None
                and str(step.expected_snapshot_id) != str(current_snapshot_id)
            ):
                return {
                    "ok": False,
                    "status": "stale_snapshot",
                    "blocked_step_index": idx,
                    "expected_snapshot_id": step.expected_snapshot_id,
                    "actual_snapshot_id": current_snapshot_id,
                }
        return {"ok": True, "status": "batch_validated", "count": len(steps)}

    def execute_batch(
        self,
        steps: list[SpeculativeActionStep],
        *,
        step_runner: Callable[[SpeculativeActionStep], dict[str, Any]],
        user_approved: bool = False,
        current_hwnd: int | None = None,
        current_snapshot_id: str | None = None,
    ) -> dict[str, Any]:
        check = self.validate_batch(
            steps,
            user_approved=user_approved,
            current_hwnd=current_hwnd,
            current_snapshot_id=current_snapshot_id,
        )
        if not check.get("ok"):
            return {**check, "executed_steps": 0, "results": []}

        results: list[dict[str, Any]] = []
        active_snapshot = current_snapshot_id
        for idx, step in enumerate(steps):
            if (
                step.expected_snapshot_id is not None
                and active_snapshot is not None
                and str(step.expected_snapshot_id) != str(active_snapshot)
            ):
                return {
                    "ok": False,
                    "status": "speculative_batch_aborted_stale_snapshot",
                    "aborted_at_step": idx,
                    "executed_steps": len(results),
                    "results": results,
                }
            res = dict(step_runner(step) or {})
            results.append(res)
            if not res.get("ok"):
                return {
                    "ok": False,
                    "status": res.get("status") or "speculative_batch_aborted_on_failure",
                    "aborted_at_step": idx,
                    "executed_steps": len(results),
                    "results": results,
                }
            if res.get("snapshot_id"):
                active_snapshot = str(res["snapshot_id"])

        return {
            "ok": True,
            "status": "speculative_batch_completed",
            "executed_steps": len(results),
            "results": results,
        }


class MicrosoftUFOAdapter:
    """Optional, strictly subordinated Microsoft UFO2/UFO3 capability adapter."""

    def __init__(
        self,
        *,
        com_adapter: WinCOMAppAdapter | None = None,
        visual_fallback: VisualHybridGroundingFallback | None = None,
        knowledge_store: UFOKnowledgeStore | None = None,
        batch_validator: SpeculativeBatchValidator | None = None,
        knowledge_path: str | Path | None = None,
        speculative_batches_enabled: bool = False,
    ) -> None:
        self.com_adapter = com_adapter or WinCOMAppAdapter()
        self.visual_fallback = visual_fallback or VisualHybridGroundingFallback()
        self.knowledge_store = knowledge_store or UFOKnowledgeStore(path=knowledge_path)
        self.batch_validator = batch_validator or SpeculativeBatchValidator(enabled=speculative_batches_enabled)
        self._metrics_lock = threading.Lock()
        self._discovery_calls = 0
        self._discovery_ms_total = 0.0
        self._com_calls = 0
        self._com_ms_total = 0.0
        self._batch_calls = 0

    def is_available(self) -> bool:
        return True

    def get_capability_profile(self, application: str = "") -> dict[str, Any]:
        try:
            import pywinauto  # noqa: F401
            pywinauto_ok = True
        except Exception:
            pywinauto_ok = False
        app_key = _normalize_app_key(application) if application else ""
        return {
            "adapter": "MicrosoftUFOAdapter",
            "win32com_available": self.com_adapter.is_com_runtime_available(),
            "pywinauto_available": pywinauto_ok,
            "visual_grounding_configured": self.visual_fallback.is_configured(),
            "com_clsid": self.com_adapter.supports_app(application) if app_key else None,
            "guidance": self.knowledge_store.lookup_guidance(app_key) if app_key else {},
        }

    def supports_native_com(self, application: str, operation: str) -> bool:
        return self.com_adapter.supports_operation(application, operation) and self.com_adapter.is_com_runtime_available()

    def execute_com_operation(
        self,
        *,
        application: str,
        operation: str,
        params: dict[str, Any] | None = None,
    ) -> dict[str, Any]:
        started = time.perf_counter()
        res = self.com_adapter.execute_operation(application=application, operation=operation, params=params)
        elapsed_ms = (time.perf_counter() - started) * 1000.0
        with self._metrics_lock:
            self._com_calls += 1
            self._com_ms_total += elapsed_ms
        self.knowledge_store.record_trace(
            application=application,
            operation=operation,
            driver=DRIVER_UFO_COM,
            ok=bool(res.get("ok")),
            latency_ms=elapsed_ms,
            detail=str(res.get("status") or ""),
        )
        return res

    def discover_hybrid_controls(
        self,
        *,
        application: str,
        uia_elements: list[dict[str, Any]],
        observation: dict[str, Any],
        frame_bytes: bytes = b"",
        query: str = "",
        category: str = "",
        max_observation_age_seconds: float = 5.0,
    ) -> dict[str, Any]:
        started = time.perf_counter()
        res = self.visual_fallback.discover_with_fallback(
            uia_elements=uia_elements,
            observation=observation,
            frame_bytes=frame_bytes,
            application=application,
            query=query,
            category=category,
            max_observation_age_seconds=max_observation_age_seconds,
        )
        elapsed_ms = (time.perf_counter() - started) * 1000.0
        with self._metrics_lock:
            self._discovery_calls += 1
            self._discovery_ms_total += elapsed_ms
        self.knowledge_store.record_trace(
            application=application,
            operation=f"discover:{category or 'ui'}",
            driver=DRIVER_UFO_HYBRID,
            ok=bool(res.get("ok")),
            latency_ms=elapsed_ms,
            control_hint=query or category,
            detail=str(res.get("status") or ""),
        )
        return res

    def execute_speculative_batch(
        self,
        *,
        application: str,
        steps: list[SpeculativeActionStep],
        step_runner: Callable[[SpeculativeActionStep], dict[str, Any]],
        user_approved: bool = False,
        current_hwnd: int | None = None,
        current_snapshot_id: str | None = None,
    ) -> dict[str, Any]:
        started = time.perf_counter()
        res = self.batch_validator.execute_batch(
            steps,
            step_runner=step_runner,
            user_approved=user_approved,
            current_hwnd=current_hwnd,
            current_snapshot_id=current_snapshot_id,
        )
        elapsed_ms = (time.perf_counter() - started) * 1000.0
        with self._metrics_lock:
            self._batch_calls += 1
        self.knowledge_store.record_trace(
            application=application,
            operation="speculative_batch",
            driver=DRIVER_UFO_HYBRID,
            ok=bool(res.get("ok")),
            latency_ms=elapsed_ms,
            detail=str(res.get("status") or ""),
        )
        return res

    def get_metrics(self) -> dict[str, Any]:
        with self._metrics_lock:
            disc_avg = round(self._discovery_ms_total / self._discovery_calls, 3) if self._discovery_calls else 0.0
            com_avg = round(self._com_ms_total / self._com_calls, 3) if self._com_calls else 0.0
            return {
                "discovery_calls": self._discovery_calls,
                "discovery_avg_ms": disc_avg,
                "com_calls": self._com_calls,
                "com_avg_ms": com_avg,
                "batch_calls": self._batch_calls,
                "win32com_available": self.com_adapter.is_com_runtime_available(),
                "visual_grounding_configured": self.visual_fallback.is_configured(),
            }


class CapabilityRouter:
    """Explicit driver selection router with exclusive per-HWND locking across drivers."""

    def __init__(self, *, ufo_adapter: MicrosoftUFOAdapter | None = None) -> None:
        self._ufo = ufo_adapter
        self._lock = threading.Lock()
        self._active_hwnd_drivers: dict[int, tuple[str, str]] = {}
        self._route_counts: dict[str, int] = {}
        self._lock_conflicts = 0

    def plan_route(
        self,
        *,
        application: str,
        operation: str,
        is_browser: bool = False,
        hwnd: int | None = None,
        tab_id: int | None = None,
        agent_desktop_available: bool = False,
        ufo_adapter: MicrosoftUFOAdapter | None = None,
        allow_visual_fallback: bool = False,
    ) -> CapabilityRouteDecision:
        op = str(operation or "").strip().casefold()
        ufo = ufo_adapter or self._ufo

        if ufo is not None and ufo.supports_native_com(application, op):
            chain_list = [DRIVER_UFO_COM]
            if agent_desktop_available:
                chain_list.append(DRIVER_AGENT_DESKTOP)
            chain_list.append(DRIVER_WINDOWS_UIA)
            if allow_visual_fallback and ufo.visual_fallback.is_configured():
                chain_list.append(DRIVER_UFO_HYBRID)
            if allow_visual_fallback:
                chain_list.append(DRIVER_DESKTOP_CONTROL)
            decision = CapabilityRouteDecision(
                selected_driver=DRIVER_UFO_COM,
                reason="1. Verified native Windows COM API via MicrosoftUFOAdapter.",
                fallback_chain=tuple(chain_list),
                application=application,
                operation=op,
                hwnd=hwnd,
                tab_id=tab_id,
            )
            self._record_route(decision.selected_driver)
            return decision

        if is_browser:
            chain_list = [DRIVER_CHROME_EXTENSION]
            if agent_desktop_available:
                chain_list.append(DRIVER_AGENT_DESKTOP)
            chain_list.append(DRIVER_WINDOWS_UIA)
            if allow_visual_fallback and ufo is not None and ufo.visual_fallback.is_configured():
                chain_list.append(DRIVER_UFO_HYBRID)
            decision = CapabilityRouteDecision(
                selected_driver=DRIVER_CHROME_EXTENSION,
                reason="Real user-profile browser DOM target uses ChromeExtensionDriver with UIA fallback for browser chrome.",
                fallback_chain=tuple(chain_list),
                application=application,
                operation=op,
                hwnd=hwnd,
                tab_id=tab_id,
            )
            self._record_route(decision.selected_driver)
            return decision

        if agent_desktop_available:
            chain_list = [DRIVER_AGENT_DESKTOP, DRIVER_WINDOWS_UIA]
            if allow_visual_fallback and ufo is not None and ufo.visual_fallback.is_configured():
                chain_list.append(DRIVER_UFO_HYBRID)
            if allow_visual_fallback:
                chain_list.append(DRIVER_DESKTOP_CONTROL)
            decision = CapabilityRouteDecision(
                selected_driver=DRIVER_AGENT_DESKTOP,
                reason="2. Primary Windows semantic UIA @ref execution via AgentDesktopDriver.",
                fallback_chain=tuple(chain_list),
                application=application,
                operation=op,
                hwnd=hwnd,
                tab_id=tab_id,
            )
            self._record_route(decision.selected_driver)
            return decision

        chain_list = [DRIVER_WINDOWS_UIA]
        if allow_visual_fallback and ufo is not None and ufo.visual_fallback.is_configured():
            chain_list.append(DRIVER_UFO_HYBRID)
        if allow_visual_fallback:
            chain_list.append(DRIVER_DESKTOP_CONTROL)
        decision = CapabilityRouteDecision(
            selected_driver=DRIVER_WINDOWS_UIA,
            reason="AgentDesktopDriver unavailable; using built-in UniversalUIAInspector.",
            fallback_chain=tuple(chain_list),
            application=application,
            operation=op,
            hwnd=hwnd,
            tab_id=tab_id,
        )
        self._record_route(decision.selected_driver)
        return decision

    def _record_route(self, driver: str) -> None:
        with self._lock:
            self._route_counts[driver] = self._route_counts.get(driver, 0) + 1

    def acquire_hwnd_driver(self, hwnd: int | None, driver: str, task_id: str) -> dict[str, Any]:
        """Enforce single active UI driver per HWND so two drivers never control one window at once."""
        if hwnd is None:
            return {"ok": True, "status": "unbound_driver_ok", "driver": driver}
        handle = int(hwnd)
        with self._lock:
            existing = self._active_hwnd_drivers.get(handle)
            if existing is not None:
                ex_driver, ex_task = existing
                if not (ex_driver == driver and ex_task == task_id):
                    self._lock_conflicts += 1
                    return {
                        "ok": False,
                        "status": "driver_lock_conflict",
                        "hwnd": handle,
                        "requested_driver": driver,
                        "active_driver": ex_driver,
                        "active_task_id": ex_task,
                        "message": f"HWND {handle} is currently driven exclusively by {ex_driver} (task {ex_task}).",
                    }
            self._active_hwnd_drivers[handle] = (driver, task_id)
            return {"ok": True, "status": "driver_lease_acquired", "hwnd": handle, "driver": driver}

    def release_hwnd_driver(self, hwnd: int | None, driver: str, task_id: str) -> None:
        if hwnd is None:
            return
        handle = int(hwnd)
        with self._lock:
            existing = self._active_hwnd_drivers.get(handle)
            if existing == (driver, task_id):
                del self._active_hwnd_drivers[handle]

    @contextmanager
    def driver_session(self, hwnd: int | None, driver: str, task_id: str) -> Iterator[dict[str, Any]]:
        lease = self.acquire_hwnd_driver(hwnd, driver, task_id)
        if not lease.get("ok"):
            yield lease
            return
        try:
            yield lease
        finally:
            self.release_hwnd_driver(hwnd, driver, task_id)

    def get_metrics(self) -> dict[str, Any]:
        with self._lock:
            return {
                "route_counts": dict(self._route_counts),
                "active_hwnd_leases": {str(k): {"driver": v[0], "task_id": v[1]} for k, v in self._active_hwnd_drivers.items()},
                "exclusive_lock_conflicts": self._lock_conflicts,
            }
