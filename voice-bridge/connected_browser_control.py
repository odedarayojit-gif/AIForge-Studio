
from __future__ import annotations

import http.client
import json
import logging
import queue
import time
import urllib.error
import urllib.request
import uuid

from typing import Any

logger = logging.getLogger(__name__)


COMPANION_URL = "http://127.0.0.1:38476"
COMPANION_HOST = "127.0.0.1"
COMPANION_PORT = 38476

_CONN_POOL: queue.LifoQueue[http.client.HTTPConnection] = queue.LifoQueue(maxsize=8)


def _post_companion_json(encoded_payload: bytes, timeout_seconds: int) -> tuple[int, dict[str, Any], int]:
    """Use a pooled HTTP keep-alive connection to 127.0.0.1:38476, retrying once on stale socket."""
    headers = {
        "Content-Type": "application/json",
        "Accept": "application/json",
        "Connection": "keep-alive",
    }
    for attempt in range(2):
        conn: http.client.HTTPConnection | None = None
        try:
            try:
                conn = _CONN_POOL.get_nowait()
                conn.timeout = timeout_seconds + 5
            except queue.Empty:
                conn = http.client.HTTPConnection(COMPANION_HOST, COMPANION_PORT, timeout=timeout_seconds + 5)
            conn.request("POST", "/browser/command", body=encoded_payload, headers=headers)
            resp = conn.getresponse()
            raw = resp.read(MAX_RESPONSE_BYTES)
            status_code = int(resp.status)
            parsed = json.loads(raw.decode("utf-8"))
            if not isinstance(parsed, dict):
                raise ValueError("Companion returned an invalid response.")
            try:
                _CONN_POOL.put_nowait(conn)
            except queue.Full:
                conn.close()
            return status_code, parsed, attempt
        except (http.client.HTTPException, ConnectionResetError, BrokenPipeError, OSError):
            if conn is not None:
                try:
                    conn.close()
                except Exception:
                    pass
            if attempt == 0:
                continue
            raise
    raise ConnectionError("Could not reach companion HTTP bridge.")

ALLOWED_BROWSERS = {
    "chrome": "Chrome",
    "brave": "Brave",
}

ALLOWED_OPERATIONS = {
    "GET_ACTIVE_TAB": {"tabId"},
    "INSPECT_ACTIVE_TAB": {"tabId"},
    "LIST_TABS": {"urlFilter"},
    "OPEN_TAB": {"url", "active"},
    "FOCUS_TAB": {"tabId"},
    "CLOSE_TAB": {"tabId"},
    "READ_PAGE_CONTENT": {"tabId", "maxLength", "selector", "changedSinceHash", "reattachLease"},
    "DISCOVER_UI": {"tabId", "roleFilter", "maxItems"},
    "SELECT_OPTION": {"tabId", "target", "value", "userApproved"},
    "NAVIGATE": {"url", "tabId"},
    "CLICK": {"text", "userApproved", "tabId", "ordinal", "accountIndex", "paginationNavigation"},
    "TYPE": {"target", "text", "tabId"},
    "SCROLL": {"amount", "tabId"},
    "PRESS_KEY": {"key", "userApproved", "tabId"},
    "GO_BACK": {"tabId"},
    "GO_FORWARD": {"tabId"},
    "RELOAD": {"tabId"},
}

MAX_RESPONSE_BYTES = 1_000_000




def _resolve_active_task_id(explicit_task_id: str | None) -> str | None:
    if explicit_task_id is not None:
        cleaned = str(explicit_task_id).strip()
        return cleaned or None
    try:
        from backend_task_state import get_current_task_id
        current = get_current_task_id()
        if current:
            cleaned = str(current).strip()
            return cleaned or None
    except Exception:
        pass
    return None


def control_connected_browser(
    browser_name: str,
    operation: str,
    args: dict[str, Any] | None = None,
    timeout_seconds: int = 30,
    task_id: str | None = None,
    presence_state: str | None = None,
) -> dict[str, Any]:

    browser_key = str(
        browser_name or ""
    ).strip().casefold()

    if browser_key not in ALLOWED_BROWSERS:
        return {
            "ok": False,
            "status": "unsupported_browser",
            "message": "Supported browsers are Chrome and Brave."
        }

    selected_browser = ALLOWED_BROWSERS[browser_key]

    operation = str(
        operation or ""
    ).strip().upper()

    if operation not in ALLOWED_OPERATIONS:
        return {
            "ok": False,
            "status": "unsupported_operation",
            "operation": operation
        }

    if args is None:
        args = {}

    if not isinstance(args, dict):
        return {
            "ok": False,
            "status": "invalid_arguments"
        }

    allowed_keys = ALLOWED_OPERATIONS[operation]

    unexpected_keys = set(args.keys()) - allowed_keys

    if "tabId" in args:
        tab_id = args["tabId"]

        if (
            isinstance(tab_id, bool)
            or not isinstance(tab_id, int)
            or tab_id <= 0
        ):
            return {
                "ok": False,
                "status": "invalid_tab_id",
                "message": "tabId must be a positive integer."
            }
    if (
        "userApproved" in args
        and not isinstance(args["userApproved"], bool)
    ):
        return {
            "ok": False,
            "status": "invalid_approval_value"
        }

    if unexpected_keys:
        return {
            "ok": False,
            "status": "unexpected_arguments",
            "fields": sorted(
                str(key) for key in unexpected_keys
            )
            
        }
    

    try:
        timeout_seconds = max(
            5,
            min(int(timeout_seconds), 35)
        )
    except (ValueError, TypeError):
        timeout_seconds = 30

    correlation_id = uuid.uuid4().hex[:12]
    started = time.perf_counter()
    resolved_task_id = _resolve_active_task_id(task_id)

    if operation == "CLOSE_TAB":
        if "tabId" not in args:
            return {
                "ok": False,
                "status": "tab_id_required_for_close",
                "message": "CLOSE_TAB requires an explicit task-owned tabId.",
            }
        if not resolved_task_id:
            return {
                "ok": False,
                "status": "task_id_required_for_close",
                "message": "CLOSE_TAB requires an active owning taskId.",
            }

    payload = {
        "browserName": selected_browser,
        "operation": operation,
        "args": args,
        "timeoutSeconds": timeout_seconds,
        "correlationId": correlation_id,
    }
    if resolved_task_id:
        payload["taskId"] = resolved_task_id
    if presence_state:
        payload["presenceState"] = str(presence_state).strip().upper()

    encoded_payload = json.dumps(
        payload,
        ensure_ascii=False
    ).encode("utf-8")

    try:

        http_status, result, retries = _post_companion_json(encoded_payload, timeout_seconds)
        latency_ms = round((time.perf_counter() - started) * 1000.0, 2)
        result.setdefault("httpStatus", http_status)
        result.setdefault("selectedBrowser", selected_browser)
        result.setdefault("correlationId", correlation_id)
        result.setdefault("latencyMs", latency_ms)
        result.setdefault("retries", retries)
        logger.info(
            "CONNECTED_BROWSER_FETCH | correlation_id=%s | operation=%s | latency_ms=%.2f | retries=%d | timeout_s=%d | status=%s",
            correlation_id,
            operation,
            latency_ms,
            retries,
            timeout_seconds,
            result.get("status"),
        )
        return result

    except (urllib.error.URLError, ConnectionRefusedError, TimeoutError, OSError) as error:
        latency_ms = round((time.perf_counter() - started) * 1000.0, 2)
        timed_out = isinstance(error, TimeoutError) or "timed out" in str(error).casefold()
        logger.warning(
            "CONNECTED_BROWSER_FETCH_ERROR | correlation_id=%s | operation=%s | latency_ms=%.2f | timeout_s=%d | timed_out=%s | error=%s",
            correlation_id,
            operation,
            latency_ms,
            timeout_seconds,
            timed_out,
            error,
        )
        return {
            "ok": False,
            "status": "companion_timeout" if timed_out else "companion_unavailable",
            "selectedBrowser": selected_browser,
            "correlationId": correlation_id,
            "latencyMs": latency_ms,
            "timedOut": timed_out,
            "message": str(getattr(error, "reason", error))
        }

    except Exception as error:
        latency_ms = round((time.perf_counter() - started) * 1000.0, 2)
        logger.warning(
            "CONNECTED_BROWSER_FETCH_FAILED | correlation_id=%s | operation=%s | latency_ms=%.2f | error=%s",
            correlation_id,
            operation,
            latency_ms,
            error,
        )
        return {
            "ok": False,
            "status": "browser_command_failed",
            "selectedBrowser": selected_browser,
            "correlationId": correlation_id,
            "latencyMs": latency_ms,
            "message": str(error)
        }


def release_connected_browser_tab(
    task_id: str | None = None,
    tab_id: int | None = None,
    timeout_seconds: int = 10,
) -> dict[str, Any]:
    resolved_task_id = _resolve_active_task_id(task_id)
    if not resolved_task_id:
        return {
            "ok": False,
            "status": "invalid_task_id",
            "message": "A non-empty taskId is required to release a browser tab lease.",
        }

    payload: dict[str, Any] = {"taskId": resolved_task_id}
    if tab_id is not None:
        payload["tabId"] = int(tab_id)

    encoded_payload = json.dumps(payload, ensure_ascii=False).encode("utf-8")
    url = f"http://{COMPANION_HOST}:{COMPANION_PORT}/browser/tab-lease/release"
    headers = {"Content-Type": "application/json"}
    try:
        from desktop_companion_auth import get_companion_auth_headers
        headers.update(get_companion_auth_headers())
    except Exception:
        pass

    request = urllib.request.Request(
        url,
        data=encoded_payload,
        headers=headers,
        method="POST",
    )
    try:
        with urllib.request.urlopen(request, timeout=max(2, int(timeout_seconds))) as response:
            raw = response.read(MAX_RESPONSE_BYTES).decode("utf-8", errors="replace")
            return json.loads(raw)
    except urllib.error.HTTPError as error:
        try:
            raw = error.read(MAX_RESPONSE_BYTES).decode("utf-8", errors="replace")
            return json.loads(raw)
        except Exception:
            return {"ok": False, "status": "tab_lease_release_failed", "message": str(error)}
    except Exception as error:
        return {"ok": False, "status": "tab_lease_release_failed", "message": str(error)}
