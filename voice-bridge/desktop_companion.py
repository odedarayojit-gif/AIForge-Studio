
import json
import os
import sys
import urllib.error
import urllib.request

from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

from browser_bridge_manager import browser_bridge_manager


BACKEND_URL = os.getenv(
    "AIFORGE_BACKEND_URL",
    "http://127.0.0.1:8081"
).rstrip("/")

LOCAL_HOST = "127.0.0.1"
LOCAL_PORT = 38476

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

    jwt = os.getenv("AIFORGE_JWT")

    if not jwt:
        raise RuntimeError(
            "Authentication token is missing."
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

        if self.path == "/browser/status":

            self.send_json(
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

                result = browser_bridge_manager.next_command(
                    str(payload.get("token", "")),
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

                result = browser_bridge_manager.submit(
                    operation=operation,
                    args=arguments,
                    browser_name=payload.get("browserName"),
                    timeout_seconds=payload.get(
                        "timeoutSeconds",
                        30
                    )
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
