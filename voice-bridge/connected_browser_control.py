
from __future__ import annotations

import json
import urllib.error
import urllib.request

from typing import Any


COMPANION_URL = "http://127.0.0.1:38476"

ALLOWED_BROWSERS = {
    "chrome": "Chrome",
    "brave": "Brave",
}

ALLOWED_OPERATIONS = {
    "GET_ACTIVE_TAB": {"tabId"},
    "INSPECT_ACTIVE_TAB": {"tabId"},
    "NAVIGATE": {"url", "tabId"},
    "CLICK": {"text", "userApproved", "tabId"},
    "TYPE": {"target", "text", "tabId"},
    "SCROLL": {"amount", "tabId"},
    "PRESS_KEY": {"key", "userApproved", "tabId"},
    "GO_BACK": {"tabId"},
    "GO_FORWARD": {"tabId"},
    "RELOAD": {"tabId"},
}

MAX_RESPONSE_BYTES = 1_000_000




def control_connected_browser(
    browser_name: str,
    operation: str,
    args: dict[str, Any] | None = None,
    timeout_seconds: int = 30,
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

    payload = {
        "browserName": selected_browser,
        "operation": operation,
        "args": args,
        "timeoutSeconds": timeout_seconds
    }

    encoded_payload = json.dumps(
        payload,
        ensure_ascii=False
    ).encode("utf-8")

    request = urllib.request.Request(
        COMPANION_URL + "/browser/command",
        data=encoded_payload,
        headers={
            "Content-Type": "application/json",
            "Accept": "application/json",
            "Connection": "close"
        },
        method="POST"
    )

    try:

        with urllib.request.urlopen(
            request,
            timeout=timeout_seconds + 5
        ) as response:

            raw_response = response.read(
                MAX_RESPONSE_BYTES
            )

            result = json.loads(
                raw_response.decode("utf-8")
            )

            if not isinstance(result, dict):
                raise ValueError(
                    "Companion returned an invalid response."
                )

            result.setdefault(
                "httpStatus",
                response.status
            )

            result.setdefault(
                "selectedBrowser",
                selected_browser
            )

            return result

    except urllib.error.HTTPError as error:

        try:
            raw_response = error.read(
                MAX_RESPONSE_BYTES
            )

            result = json.loads(
                raw_response.decode("utf-8")
            )

            if isinstance(result, dict):

                result.setdefault(
                    "httpStatus",
                    error.code
                )

                result.setdefault(
                    "selectedBrowser",
                    selected_browser
                )

                return result

        except Exception:
            pass

        return {
            "ok": False,
            "status": "browser_http_error",
            "httpStatus": error.code,
            "selectedBrowser": selected_browser
        }

    except urllib.error.URLError as error:

        return {
            "ok": False,
            "status": "companion_unavailable",
            "selectedBrowser": selected_browser,
            "message": str(error.reason)
        }

    except Exception as error:

        return {
            "ok": False,
            "status": "browser_command_failed",
            "selectedBrowser": selected_browser,
            "message": str(error)
        }
