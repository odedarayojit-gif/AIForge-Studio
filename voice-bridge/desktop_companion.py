
import json
import os
import re
import sys
import threading
import time
from typing import Optional, Any
import urllib.error
import urllib.parse
import urllib.request

from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

from browser_bridge_manager import browser_bridge_manager


BACKEND_URL = os.getenv(
    "AIFORGE_BACKEND_URL",
    "http://127.0.0.1:8081"
).rstrip("/")

LOCAL_HOST = "127.0.0.1"
LOCAL_PORT = 38476

INTELLIJ_CONTEXT_URL = "http://127.0.0.1:8765/context"
INTELLIJ_EDIT_URL = "http://127.0.0.1:8765/edit"
SHA256_HEX_RE = re.compile(r"^[a-f0-9]{64}$", re.IGNORECASE)

ALLOWED_ORIGINS = {
    "http://localhost:5173",
    "http://127.0.0.1:5173",
    "http://localhost:3000",
    "http://127.0.0.1:3000",
    "http://localhost:8080",
    "http://127.0.0.1:8080",
    "http://localhost:8081",
    "http://127.0.0.1:8081",
}


def read_intellij_token():
    token_path = os.path.join(
        os.path.expanduser("~"),
        ".aiforge",
        "context-token.txt"
    )
    if not os.path.exists(token_path):
        return None
    try:
        with open(token_path, "r", encoding="utf-8") as f:
            token = f.read().strip()
            return token if token else None
    except Exception:
        return None

MAX_BODY_SIZE = 1_000_000

connector_token = None


def backend_request(path, payload, jwt=None, connector=None):

    url = BACKEND_URL + path

    headers = {
        "Content-Type": "application/json",
        "Accept": "application/json"
    }

    if jwt:
        headers["Authorization"] = "Bearer " + jwt

    if connector:
        headers["X-AIForge-Connector-Token"] = connector

    body = json.dumps(payload).encode("utf-8")

    request = urllib.request.Request(
        url,
        data=body,
        headers=headers,
        method="POST"
    )

    try:

        with urllib.request.urlopen(
            request,
            timeout=15
        ) as response:

            return (
                response.status,
                response.read()
            )

    except urllib.error.HTTPError as error:

        return (
            error.code,
            error.read()
        )


def pair_companion():

    global connector_token

    jwt = os.getenv("AIFORGE_JWT", "").strip()

    if not jwt:
        raise RuntimeError(
            "Authentication token is missing. Desktop Companion must be launched via the authenticated backend endpoint (POST /api/v1/desktop-companion/start) with a valid user session."
        )

    # Step 1: Generate pairing code using authenticated JWT.

    status, response = backend_request(
        "/api/v1/ide/pairing-code",
        {},
        jwt=jwt
    )

    if status != 200:
        raise RuntimeError(
            "Pairing code generation failed. HTTP "
            + str(status)
        )

    pairing_data = json.loads(
        response.decode("utf-8")
    )

    code = pairing_data.get("code")

    if not code:
        raise RuntimeError(
            "Backend did not return a pairing code."
        )

    # Step 2: Consume the one-time pairing code.

    status, response = backend_request(
        "/api/v1/ide/pair",
        {
            "code": code,
            "connectorName": "AIForge Desktop Companion",
            "ideType": "DESKTOP"
        }
    )

    if status != 200:
        raise RuntimeError(
            "Connector pairing failed. HTTP "
            + str(status)
        )

    paired_data = json.loads(
        response.decode("utf-8")
    )

    connector_token = paired_data.get("token")

    if not connector_token:
        raise RuntimeError(
            "Backend did not return a connector token."
        )

    # Do not keep user's JWT in the Companion environment.

    os.environ.pop("AIFORGE_JWT", None)

    print(
        "AIForge Desktop Companion paired successfully.",
        flush=True
    )


_staged_prepared_edits_lock = threading.RLock()
# Mapping: preparedEditId -> dict payload
_staged_prepared_edits: dict[str, dict[str, Any]] = {}


def cleanup_expired_companion_edits(ttl_seconds: float = 300.0) -> None:
    now = time.time()
    with _staged_prepared_edits_lock:
        expired_keys = [
            k for k, v in _staged_prepared_edits.items()
            if (now - float(v.get("timestamp") or v.get("created_at") or now)) > ttl_seconds
        ]
        for k in expired_keys:
            del _staged_prepared_edits[k]


def get_staged_prepared_edit(
    edit_id: Optional[str] = None,
    session_id: Optional[str] = None
) -> dict[str, Any]:
    cleanup_expired_companion_edits()
    with _staged_prepared_edits_lock:
        if edit_id:
            edit = _staged_prepared_edits.get(edit_id)
            if edit:
                if session_id and edit.get("sessionId") and edit.get("sessionId") != session_id:
                    return {"ok": False, "staged": False, "error": "Session mismatch."}
                return {"ok": True, "staged": True, "edit": dict(edit)}
            return {"ok": True, "staged": False}

        if session_id:
            for edit in reversed(list(_staged_prepared_edits.values())):
                if edit.get("sessionId") == session_id:
                    return {"ok": True, "staged": True, "edit": dict(edit)}
            return {"ok": True, "staged": False}

        if not _staged_prepared_edits:
            return {"ok": True, "staged": False}

        latest_edit = list(_staged_prepared_edits.values())[-1]
        return {"ok": True, "staged": True, "edit": dict(latest_edit)}


def set_staged_prepared_edit(payload: dict[str, Any]) -> dict[str, Any]:
    edit_id = str(payload.get("preparedEditId", "")).strip()
    if not edit_id:
        return {"ok": False, "error": "preparedEditId is required."}

    cleanup_expired_companion_edits()
    with _staged_prepared_edits_lock:
        _staged_prepared_edits[edit_id] = dict(payload)
        return {
            "ok": True,
            "staged": True,
            "preparedEditId": edit_id,
            "relativeFilePath": payload.get("relativeFilePath"),
            "sessionId": payload.get("sessionId")
        }


def clear_staged_prepared_edit(payload: Optional[dict[str, Any]] = None) -> dict[str, Any]:
    edit_id = str(payload.get("preparedEditId", "")).strip() if payload else ""
    session_id = str(payload.get("sessionId", "")).strip() if payload else ""

    with _staged_prepared_edits_lock:
        if edit_id:
            edit = _staged_prepared_edits.get(edit_id)
            if edit:
                if session_id and edit.get("sessionId") and edit.get("sessionId") != session_id:
                    return {"ok": False, "error": "Session mismatch."}
                del _staged_prepared_edits[edit_id]
        elif session_id:
            keys_to_del = [k for k, v in _staged_prepared_edits.items() if v.get("sessionId") == session_id]
            for k in keys_to_del:
                del _staged_prepared_edits[k]
        else:
            _staged_prepared_edits.clear()
        return {"ok": True, "staged": False}


class CompanionHandler(BaseHTTPRequestHandler):

    def send_json(self, status, data):

        response = json.dumps(
            data,
            ensure_ascii=False
        ).encode("utf-8")

        self.send_response(status)

        self.send_header(
            "Content-Type",
            "application/json; charset=utf-8"
        )

        self.send_header(
            "Content-Length",
            str(len(response))
        )

        self.end_headers()

        self.wfile.write(response)

    def is_trusted_relay_request(self):
        origin = self.headers.get("Origin")
        if not origin:
            host = str(self.headers.get("Host", "")).lower()
            allowed_hosts = {
                f"127.0.0.1:{LOCAL_PORT}",
                f"localhost:{LOCAL_PORT}"
            }
            return host in allowed_hosts
        return origin.lower() in ALLOWED_ORIGINS

    def add_cors_headers(self):
        origin = self.headers.get("Origin")
        if origin and origin.lower() in ALLOWED_ORIGINS:
            self.send_header("Access-Control-Allow-Origin", origin)
            self.send_header("Access-Control-Allow-Methods", "GET, POST, OPTIONS")
            self.send_header("Access-Control-Allow-Headers", "Content-Type, Authorization")
            self.send_header("Access-Control-Max-Age", "86400")

    def send_cors_json(self, status, data):
        response = json.dumps(data, ensure_ascii=False).encode("utf-8")
        self.send_response(status)
        self.send_header("Content-Type", "application/json; charset=utf-8")
        self.send_header("Content-Length", str(len(response)))
        self.add_cors_headers()
        self.end_headers()
        self.wfile.write(response)

    def send_cors_raw(self, status, raw_bytes):
        self.send_response(status)
        self.send_header("Content-Type", "application/json; charset=utf-8")
        self.send_header("Content-Length", str(len(raw_bytes)))
        self.add_cors_headers()
        self.end_headers()
        self.wfile.write(raw_bytes)

    def do_OPTIONS(self):
        if self.path.startswith("/intellij/") or self.path.startswith("/prepared-edit"):
            if not self.is_trusted_relay_request():
                self.send_json(403, {"error": "Untrusted origin."})
                return
            self.send_response(204)
            self.add_cors_headers()
            self.end_headers()
            return
        self.send_json(405, {"error": "Method not allowed"})

    def is_local_browser_request(self):

        # Browser Bridge endpoints are local-only.
        # Cross-origin browser requests are not accepted.

        host = str(
            self.headers.get("Host", "")
        ).lower()

        allowed_hosts = {
            f"127.0.0.1:{LOCAL_PORT}",
            f"localhost:{LOCAL_PORT}"
        }

        origin = self.headers.get("Origin")

        return (
            host in allowed_hosts
            and not origin
        )

    def read_json_body(self):

        content_length = int(
            self.headers.get("Content-Length", "0")
        )

        if content_length <= 0:
            raise ValueError("Request body is empty.")

        if content_length > MAX_BODY_SIZE:
            raise OverflowError("Request payload is too large.")

        raw_body = self.rfile.read(content_length)

        payload = json.loads(
            raw_body.decode("utf-8")
        )

        if not isinstance(payload, dict):
            raise ValueError("Request body must be a JSON object.")

        return payload

    def do_GET(self):

        parsed_url = urllib.parse.urlparse(self.path)
        if parsed_url.path == "/prepared-edit":

            if not self.is_trusted_relay_request():
                self.send_json(403, {"error": "Untrusted origin."})
                return

            query_params = urllib.parse.parse_qs(parsed_url.query)
            edit_id = query_params.get("editId", [None])[0]
            session_id = query_params.get("sessionId", [None])[0]

            self.send_cors_json(200, get_staged_prepared_edit(edit_id=edit_id, session_id=session_id))
            return

        if self.path == "/intellij/context":

            if not self.is_trusted_relay_request():
                self.send_json(403, {"error": "Untrusted origin."})
                return

            token = read_intellij_token()
            if not token:
                self.send_cors_json(
                    503,
                    {
                        "ok": False,
                        "error": "IntelliJ connector token not available. Ensure IntelliJ plugin is running."
                    }
                )
                return

            req = urllib.request.Request(
                INTELLIJ_CONTEXT_URL,
                headers={
                    "Authorization": f"Bearer {token}",
                    "Accept": "application/json"
                },
                method="GET"
            )
            try:
                with urllib.request.urlopen(req, timeout=5) as resp:
                    self.send_cors_raw(resp.status, resp.read())
            except urllib.error.HTTPError as err:
                self.send_cors_raw(err.code, err.read())
            except Exception as exc:
                self.send_cors_json(
                    502,
                    {
                        "ok": False,
                        "error": f"Failed to connect to IntelliJ context server: {str(exc)}"
                    }
                )
            return

        if self.path == "/browser/status":

            self.send_cors_json(
                200,
                browser_bridge_manager.status()
            )

            return

        if self.path != "/status":

            self.send_json(
                404,
                {"error": "Not found"}
            )

            return

        self.send_json(
            200,
            {
                "running": True,
                "status": "RUNNING",
                "companion": "AIForge Desktop Companion",
                "contextRelay": "READY",
                "browserBridge": browser_bridge_manager.status()
            }
        )

    def handle_browser_post(self):

        if not self.is_local_browser_request():

            self.send_json(
                403,
                {"error": "Browser Bridge accepts local requests only."}
            )

            return

        try:

            payload = self.read_json_body()

            # Register a browser session.

            if self.path == "/browser/register":

                result = browser_bridge_manager.register(
                    payload.get("token"),
                    payload.get("browserName")
                )

                self.send_json(
                    200 if result.get("ok") else 400,
                    result
                )

                return

            # Long-poll for a command from AIForge.

            if self.path == "/browser/next":

                token = str(payload.get("token", ""))

                if not browser_bridge_manager.has_session(token):

                    self.send_json(
                        404,
                        {
                            "ok": False,
                            "status": "browser_session_not_found"
                        }
                    )

                    return

                result = browser_bridge_manager.next_command(
                    token,
                    payload.get("waitSeconds", 15)
                )

                if result is None:

                    self.send_json(
                        200,
                        {
                            "ok": True,
                            "status": "no_command"
                        }
                    )

                    return

                self.send_json(
                    200,
                    {
                        "ok": True,
                        "status": "command_available",
                        "command": result
                    }
                )

                return

            # Return result from browser execution.

            if self.path == "/browser/result":

                browser_result = payload.get("result")

                if not isinstance(browser_result, dict):

                    self.send_json(
                        400,
                        {"error": "Invalid browser result."}
                    )

                    return

                accepted = browser_bridge_manager.complete(
                    str(payload.get("token", "")),
                    str(payload.get("requestId", "")),
                    browser_result
                )

                self.send_json(
                    200 if accepted else 404,
                    {
                        "ok": accepted,
                        "status": (
                            "result_accepted"
                            if accepted
                            else "result_rejected"
                        )
                    }
                )

                return

            # Mark the currently focused browser session.

            if self.path == "/browser/active":

                marked = browser_bridge_manager.mark_active(
                    str(payload.get("token", ""))
                )

                self.send_json(
                    200 if marked else 404,
                    {
                        "ok": marked,
                        "status": (
                            "browser_marked_active"
                            if marked
                            else "browser_session_not_found"
                        )
                    }
                )

                return

            # Unregister disconnected browser session.

            if self.path == "/browser/unregister":

                removed = browser_bridge_manager.unregister(
                    str(payload.get("token", ""))
                )

                self.send_json(
                    200,
                    {
                        "ok": True,
                        "status": (
                            "browser_unregistered"
                            if removed
                            else "browser_not_found"
                        )
                    }
                )

                return

            if self.path == "/browser/tab-lease/release":

                task_id = str(payload.get("taskId") or "").strip()
                raw_tab_id = payload.get("tabId")
                tab_id: int | None = None
                if raw_tab_id is not None:
                    try:
                        tab_id = int(raw_tab_id)
                    except (TypeError, ValueError):
                        self.send_json(
                            400,
                            {"ok": False, "status": "invalid_tab_id", "error": "tabId must be an integer."}
                        )
                        return

                result = browser_bridge_manager.release_tab_lease(
                    task_id=task_id,
                    tab_id=tab_id,
                )

                self.send_json(
                    200 if result.get("ok") else 409,
                    result
                )

                return

            # Submit a browser operation from AIForge.

            if self.path == "/browser/command":

                operation = payload.get("operation")
                arguments = payload.get("args", {})

                if not isinstance(arguments, dict):

                    self.send_json(
                        400,
                        {"error": "Invalid browser command arguments."}
                    )

                    return

                command_args = dict(arguments)
                wants_reattach = command_args.pop("reattachLease", False) is True
                if (
                    wants_reattach
                    and str(operation or "").strip().upper() == "READ_PAGE_CONTENT"
                    and payload.get("taskId")
                    and isinstance(command_args.get("tabId"), int)
                ):
                    reattach_res = browser_bridge_manager.reattach_tab_lease(
                        task_id=str(payload.get("taskId")),
                        tab_id=int(command_args["tabId"]),
                        browser_name=str(payload.get("browserName") or "Chrome"),
                    )
                    if not reattach_res.get("ok"):
                        self.send_json(409, reattach_res)
                        return

                result = browser_bridge_manager.submit(
                    operation=operation,
                    args=command_args,
                    browser_name=payload.get("browserName"),
                    timeout_seconds=payload.get(
                        "timeoutSeconds",
                        30
                    ),
                    task_id=payload.get("taskId"),
                    presence_state=payload.get("presenceState"),
                )

                self.send_json(
                    200 if result.get("ok") else 409,
                    result
                )

                return

            self.send_json(
                404,
                {"error": "Unknown Browser Bridge endpoint."}
            )

        except OverflowError as error:

            self.send_json(
                413,
                {"error": str(error)}
            )

        except (ValueError, TypeError, json.JSONDecodeError) as error:

            self.send_json(
                400,
                {"error": str(error)}
            )

        except Exception:

            self.send_json(
                500,
                {"error": "Browser Bridge request failed."}
            )

    def do_POST(self):

        if self.path == "/prepared-edit/stage":

            if not self.is_trusted_relay_request():
                self.send_json(403, {"error": "Untrusted origin."})
                return

            try:
                payload = self.read_json_body()
            except (ValueError, TypeError, OverflowError) as exc:
                self.send_cors_json(400, {"ok": False, "error": str(exc)})
                return

            result = set_staged_prepared_edit(payload)
            self.send_cors_json(200, result)
            return

        if self.path == "/prepared-edit/clear":

            if not self.is_trusted_relay_request():
                self.send_json(403, {"error": "Untrusted origin."})
                return

            payload = None
            try:
                payload = self.read_json_body()
            except Exception:
                pass

            result = clear_staged_prepared_edit(payload)
            self.send_cors_json(200, result)
            return

        if self.path == "/intellij/open":

            if not self.is_trusted_relay_request():
                self.send_json(403, {"error": "Untrusted origin."})
                return

            try:
                payload = self.read_json_body()
            except (ValueError, TypeError, OverflowError) as exc:
                self.send_cors_json(400, {"ok": False, "error": str(exc)})
                return

            file_path = payload.get("filePath")
            if not file_path or not isinstance(file_path, str) or not file_path.strip():
                self.send_cors_json(400, {"ok": False, "error": "filePath is required."})
                return

            token = read_intellij_token()
            if not token:
                self.send_cors_json(
                    503,
                    {"ok": False, "status": "ide_disconnected", "error": "IntelliJ connector token not available."}
                )
                return

            open_url = INTELLIJ_EDIT_URL.rsplit("/", 1)[0] + "/open"
            expected_root = str(
                payload.get("expected_project_root")
                or payload.get("expectedProjectRoot")
                or ""
            ).strip()
            if expected_root:
                ctx_req = urllib.request.Request(
                    INTELLIJ_CONTEXT_URL,
                    headers={
                        "Authorization": f"Bearer {token}",
                        "Accept": "application/json",
                    },
                    method="GET",
                )
                try:
                    with urllib.request.urlopen(ctx_req, timeout=3.0) as ctx_resp:
                        ctx_raw = ctx_resp.read().decode("utf-8", errors="replace")
                        ctx_data = json.loads(ctx_raw) if ctx_raw else {}
                except Exception as exc:
                    self.send_cors_json(
                        502,
                        {
                            "ok": False,
                            "status": "ide_disconnected",
                            "error": f"IntelliJ context unavailable: {type(exc).__name__}",
                        },
                    )
                    return

                active_root = str(
                    (ctx_data or {}).get("projectRoot")
                    or (ctx_data or {}).get("project_root")
                    or ""
                ).strip()
                if not active_root:
                    self.send_cors_json(
                        409,
                        {
                            "ok": False,
                            "status": "stale_project_context",
                            "error": "Active IntelliJ project root is unavailable.",
                        },
                    )
                    return
                if os.path.normcase(os.path.realpath(active_root)) != os.path.normcase(os.path.realpath(expected_root)):
                    self.send_cors_json(
                        409,
                        {
                            "ok": False,
                            "status": "stale_project_context",
                            "error": "Active IntelliJ project root does not match the authorized AIForge project.",
                        },
                    )
                    return

            req_body = {"filePath": file_path.strip()}
            if isinstance(payload.get("line"), int) and payload["line"] > 0:
                req_body["line"] = payload["line"]
            req = urllib.request.Request(
                open_url,
                data=json.dumps(req_body).encode("utf-8"),
                headers={
                    "Content-Type": "application/json",
                    "Accept": "application/json",
                    "X-AIForge-Token": token,
                },
                method="POST",
            )
            try:
                with urllib.request.urlopen(req, timeout=4.0) as resp:
                    raw = resp.read().decode("utf-8", errors="replace")
                    parsed = json.loads(raw) if raw else {"ok": True}
                    self.send_cors_json(200, parsed if isinstance(parsed, dict) else {"ok": True})
            except Exception as exc:
                self.send_cors_json(502, {"ok": False, "status": "ide_disconnected", "error": f"IntelliJ open failed: {type(exc).__name__}"})
            return

        if self.path == "/intellij/sync":

            if not self.is_trusted_relay_request():
                self.send_json(403, {"error": "Untrusted origin."})
                return

            try:
                payload = self.read_json_body()
            except (ValueError, TypeError, OverflowError) as exc:
                self.send_cors_json(400, {"ok": False, "error": str(exc)})
                return

            rel_path = payload.get("relativeFilePath")
            applied_hash = payload.get("appliedContentHash")
            if not rel_path or not isinstance(rel_path, str) or not rel_path.strip():
                self.send_cors_json(400, {"ok": False, "error": "relativeFilePath is required."})
                return

            if not applied_hash or not isinstance(applied_hash, str) or not SHA256_HEX_RE.match(applied_hash):
                self.send_cors_json(400, {"ok": False, "error": "appliedContentHash must be a 64-character hex SHA-256 string."})
                return

            token = read_intellij_token()
            if not token:
                self.send_cors_json(
                    503,
                    {
                        "ok": False,
                        "error": "IntelliJ connector token not available. Ensure IntelliJ plugin is running."
                    }
                )
                return

            forward_payload = {
                "relativeFilePath": rel_path.strip(),
                "appliedContentHash": applied_hash.strip().lower(),
                "expectedModificationStamp": payload.get("expectedModificationStamp"),
                "expectedBaseHash": payload.get("expectedBaseHash")
            }

            req = urllib.request.Request(
                INTELLIJ_EDIT_URL,
                data=json.dumps(forward_payload).encode("utf-8"),
                headers={
                    "Authorization": f"Bearer {token}",
                    "Content-Type": "application/json",
                    "Accept": "application/json"
                },
                method="POST"
            )
            try:
                with urllib.request.urlopen(req, timeout=5) as resp:
                    self.send_cors_raw(resp.status, resp.read())
            except urllib.error.HTTPError as err:
                self.send_cors_raw(err.code, err.read())
            except Exception as exc:
                self.send_cors_json(
                    502,
                    {
                        "ok": False,
                        "error": f"Failed to connect to IntelliJ synchronization handler: {str(exc)}"
                    }
                )
            return

        # Browser Bridge routes.

        if self.path.startswith("/browser/"):

            self.handle_browser_post()

            return

        # Preserve existing IDE context relay.

        if self.path != "/context":

            self.send_json(
                404,
                {"error": "Not found"}
            )

            return

        if not connector_token:

            self.send_json(
                503,
                {"error": "Connector is not authenticated."}
            )

            return

        try:

            payload = self.read_json_body()

            required_fields = (
                "projectRoot",
                "filePath",
                "fileName"
            )

            for field in required_fields:

                value = payload.get(field)

                if not isinstance(value, str) or not value.strip():

                    self.send_json(
                        400,
                        {
                            "error": "Missing or invalid field: "
                            + field
                        }
                    )

                    return

            # Forward the exact existing IDE context DTO.

            status, response = backend_request(
                "/api/v1/ide/connector/context",
                payload,
                connector=connector_token
            )

            self.send_response(status)

            self.send_header(
                "Content-Type",
                "application/json; charset=utf-8"
            )

            self.send_header(
                "Content-Length",
                str(len(response))
            )

            self.end_headers()

            self.wfile.write(response)

        except OverflowError as error:

            self.send_json(
                413,
                {"error": str(error)}
            )

        except (ValueError, TypeError, json.JSONDecodeError):

            self.send_json(
                400,
                {"error": "Invalid context request."}
            )

        except Exception:

            self.send_json(
                502,
                {"error": "Context forwarding failed."}
            )

    def log_message(self, format, *args):

        # Do not log source code, connector tokens or context payloads.

        return


def main():

    try:

        pair_companion()

        server = ThreadingHTTPServer(
            (LOCAL_HOST, LOCAL_PORT),
            CompanionHandler
        )

        print(
            "AIForge Desktop Companion listening on "
            + LOCAL_HOST
            + ":"
            + str(LOCAL_PORT),
            flush=True
        )

        server.serve_forever()

    except Exception as error:

        print(
            "Desktop Companion startup failed: "
            + str(error),
            flush=True
        )

        sys.exit(1)


if __name__ == "__main__":

    main()
