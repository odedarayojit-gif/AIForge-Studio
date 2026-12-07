
from __future__ import annotations

import json
import os
import secrets
import struct
import sys
import threading
import urllib.error
import urllib.request

from typing import Any


HOST_NAME = "com.aiforge.browser"
PROTOCOL_VERSION = 1

COMPANION_URL = "http://127.0.0.1:38476"

MAX_MESSAGE_BYTES = 1024 * 1024

_output_lock = threading.Lock()


def configure_binary_stdio() -> None:

    if os.name == "nt":

        import msvcrt

        msvcrt.setmode(
            sys.stdin.fileno(),
            os.O_BINARY
        )

        msvcrt.setmode(
            sys.stdout.fileno(),
            os.O_BINARY
        )


def log(message: str) -> None:

    print(
        f"AIFORGE_NATIVE_HOST | {message}",
        file=sys.stderr,
        flush=True
    )


def read_exact(size: int) -> bytes | None:

    chunks = []
    remaining = size

    while remaining > 0:

        chunk = sys.stdin.buffer.read(remaining)

        if not chunk:

            if remaining == size:
                return None

            raise EOFError(
                "Incomplete Native Messaging frame."
            )

        chunks.append(chunk)
        remaining -= len(chunk)

    return b"".join(chunks)


def read_message() -> dict[str, Any] | None:

    header = read_exact(4)

    if header is None:
        return None

    message_size = struct.unpack("<I", header)[0]

    if message_size <= 0 or message_size > MAX_MESSAGE_BYTES:

        raise ValueError(
            "Invalid Native Messaging message length."
        )

    raw_message = read_exact(message_size)

    if raw_message is None:

        raise EOFError(
            "Native Messaging message body is missing."
        )

    message = json.loads(
        raw_message.decode("utf-8")
    )

    if not isinstance(message, dict):

        raise ValueError(
            "Native Messaging message must be a JSON object."
        )

    return message


def send_message(payload: dict[str, Any]) -> None:

    encoded = json.dumps(
        payload,
        ensure_ascii=False,
        separators=(",", ":")
    ).encode("utf-8")

    if len(encoded) > MAX_MESSAGE_BYTES:

        raise ValueError(
            "Outgoing Native Messaging message is too large."
        )

    frame = struct.pack("<I", len(encoded)) + encoded

    with _output_lock:

        sys.stdout.buffer.write(frame)
        sys.stdout.buffer.flush()


def companion_request(
    path: str,
    payload: dict[str, Any] | None = None,
    timeout: float = 10
) -> tuple[int, dict[str, Any]]:

    url = COMPANION_URL + path

    headers = {
        "Accept": "application/json",
        "Connection": "close"
    }

    if payload is None:

        request = urllib.request.Request(
            url,
            headers=headers,
            method="GET"
        )

    else:

        body = json.dumps(
            payload,
            ensure_ascii=False
        ).encode("utf-8")

        headers["Content-Type"] = "application/json"

        request = urllib.request.Request(
            url,
            data=body,
            headers=headers,
            method="POST"
        )

    try:

        with urllib.request.urlopen(
            request,
            timeout=timeout
        ) as response:

            raw = response.read(65536)

            data = json.loads(
                raw.decode("utf-8")
            )

            if not isinstance(data, dict):
                raise ValueError(
                    "Companion returned an invalid response."
                )

            return response.status, data

    except urllib.error.HTTPError as error:

        raw = error.read(65536)

        try:
            data = json.loads(raw.decode("utf-8"))
        except Exception:
            data = {}

        if not isinstance(data, dict):
            data = {}

        return error.code, data


def handle_message(
    message: dict[str, Any]
) -> dict[str, Any]:

    message_type = str(
        message.get("type", "")
    ).strip().upper()

    if message_type == "PING":

        return {
            "ok": True,
            "status": "native_host_ready",
            "host": HOST_NAME,
            "protocolVersion": PROTOCOL_VERSION
        }

    if message_type == "HELLO":

        browser_name = str(
            message.get("browserName", "")
        ).strip()[:80]

        return {
            "ok": True,
            "status": "browser_registered",
            "host": HOST_NAME,
            "protocolVersion": PROTOCOL_VERSION,
            "browserName": browser_name or "unknown"
        }

    if message_type == "COMPANION_STATUS":

        try:

            status, companion_data = companion_request(
                "/status",
                timeout=3
            )

            if (
                status != 200
                or companion_data.get("running") is not True
            ):

                return {
                    "ok": False,
                    "status": "companion_not_ready"
                }

            return {
                "ok": True,
                "status": "companion_connected",
                "companion": companion_data
            }

        except Exception as error:

            return {
                "ok": False,
                "status": "companion_unavailable",
                "message": str(error)
            }

    return {
        "ok": False,
        "status": "unsupported_message",
        "message": "Unsupported Native Messaging operation."
    }


class BrowserSessionRelay:

    def __init__(self):

        self._lock = threading.RLock()

        self._token: str | None = None

        self._browser_name = "unknown"

        self._stop_event: threading.Event | None = None

        self._poll_thread: threading.Thread | None = None

    def connect(
        self,
        browser_name: str
    ) -> dict[str, Any]:

        self.disconnect()

        browser_name = str(
            browser_name or "unknown"
        ).strip()[:80]

        # Generate a unique, high-entropy browser session token.

        token = secrets.token_urlsafe(32)

        try:

            status, response = companion_request(
                "/browser/register",
                {
                    "token": token,
                    "browserName": browser_name
                },
                timeout=5
            )

            if (
                status != 200
                or response.get("ok") is not True
            ):

                return {
                    "ok": False,
                    "status": "browser_registration_failed",
                    "message": response.get(
                        "error",
                        response.get("status", "Companion rejected registration.")
                    )
                }

            stop_event = threading.Event()

            with self._lock:

                self._token = token
                self._browser_name = browser_name
                self._stop_event = stop_event

            return {
                "ok": True,
                "status": "browser_connected",
                "browserName": browser_name,
                "host": HOST_NAME,
                "protocolVersion": PROTOCOL_VERSION
            }

        except Exception as error:

            return {
                "ok": False,
                "status": "browser_registration_failed",
                "message": str(error)
            }

    def start_polling(self) -> None:

        with self._lock:

            token = self._token
            stop_event = self._stop_event

            if not token or stop_event is None:
                return

            if (
                self._poll_thread is not None
                and self._poll_thread.is_alive()
            ):
                return

            thread = threading.Thread(
                target=self._poll_loop,
                args=(token, stop_event),
                name="AIForgeBrowserCommandPoller",
                daemon=True
            )

            self._poll_thread = thread

            thread.start()

        log("BROWSER_COMMAND_POLLER_STARTED")

    def _reregister_session(
        self,
        token: str,
        browser_name: str
    ) -> bool:
        """Re-register an existing native host token after a companion restart."""
        try:
            status, response = companion_request(
                "/browser/register",
                {
                    "token": token,
                    "browserName": browser_name
                },
                timeout=5
            )
            return status == 200 and response.get("ok") is True
        except Exception:
            return False

    def _poll_loop(
        self,
        token: str,
        stop_event: threading.Event
    ) -> None:

        while not stop_event.is_set():

            try:

                status, response = companion_request(
                    "/browser/next",
                    {
                        "token": token,
                        "waitSeconds": 15
                    },
                    timeout=20
                )

                if stop_event.is_set():
                    break

                if status == 404 or response.get("status") == "browser_session_not_found":

                    with self._lock:
                        browser_name = self._browser_name

                    if self._reregister_session(token, browser_name):
                        log("BROWSER_SESSION_REREGISTERED")
                        continue

                    stop_event.wait(1)
                    continue

                if status != 200:

                    log(
                        "BROWSER_POLL_HTTP_ERROR | "
                        + str(status)
                    )

                    stop_event.wait(1)
                    continue

                response_status = response.get("status")

                if response_status == "no_command":
                    continue

                if response_status != "command_available":
                    stop_event.wait(1)
                    continue

                command = response.get("command")

                if not isinstance(command, dict):
                    continue

                if command.get("type") != "BROWSER_COMMAND":
                    continue

                if not command.get("requestId"):
                    continue

                log(
                    "BROWSER_COMMAND_RECEIVED | "
                    + str(command.get("operation", "UNKNOWN"))
                )

                send_message(command)

            except Exception as error:

                if stop_event.is_set():
                    break

                log(
                    "BROWSER_POLL_ERROR | "
                    + type(error).__name__
                )

                stop_event.wait(1)

        log("BROWSER_COMMAND_POLLER_STOPPED")

    def forward_result(
        self,
        message: dict[str, Any]
    ) -> dict[str, Any]:

        with self._lock:

            token = self._token

        if not token:

            return {
                "ok": False,
                "status": "browser_not_connected"
            }

        request_id = str(
            message.get("requestId", "")
        ).strip()

        result = message.get("result")

        if (
            not request_id
            or not isinstance(result, dict)
        ):

            return {
                "ok": False,
                "status": "invalid_browser_result"
            }

        try:

            status, response = companion_request(
                "/browser/result",
                {
                    "token": token,
                    "requestId": request_id,
                    "result": result
                },
                timeout=5
            )

            if status != 200:

                return {
                    "ok": False,
                    "status": "browser_result_rejected",
                    "message": response.get("status", "Unknown error")
                }

            return response

        except Exception as error:

            return {
                "ok": False,
                "status": "browser_result_forward_failed",
                "message": str(error)
            }

    def mark_active(self) -> dict[str, Any]:

        with self._lock:

            token = self._token
            browser_name = self._browser_name

        if not token:

            return {
                "ok": False,
                "status": "browser_not_connected"
            }

        try:

            status, response = companion_request(
                "/browser/active",
                {
                    "token": token
                },
                timeout=5
            )

            if status == 404 or response.get("status") == "browser_session_not_found":
                if self._reregister_session(token, browser_name):
                    status, response = companion_request(
                        "/browser/active",
                        {
                            "token": token
                        },
                        timeout=5
                    )

            if status != 200:
                return {
                    "ok": False,
                    "status": "browser_active_update_failed"
                }

            return response

        except Exception as error:

            return {
                "ok": False,
                "status": "browser_active_update_failed",
                "message": str(error)
            }

    def disconnect(self) -> None:

        with self._lock:

            token = self._token
            stop_event = self._stop_event

            self._token = None
            self._stop_event = None
            self._poll_thread = None

            if stop_event is not None:
                stop_event.set()

        if not token:
            return

        try:

            companion_request(
                "/browser/unregister",
                {
                    "token": token
                },
                timeout=3
            )

        except Exception as error:

            log(
                "BROWSER_UNREGISTER_ERROR | "
                + type(error).__name__
            )

        log("BROWSER_SESSION_DISCONNECTED")


def main() -> int:

    configure_binary_stdio()

    relay = BrowserSessionRelay()

    log("STARTED")

    try:

        while True:

            message = read_message()

            if message is None:
                break

            message_type = str(
                message.get("type", "")
            ).strip().upper()

            # Persistent browser session registration.

            if message_type == "BROWSER_CONNECT":

                response = relay.connect(
                    str(message.get("browserName", "unknown"))
                )

                send_message(response)

                if response.get("ok"):
                    relay.start_polling()

                continue

            # Update the active browser session.

            if message_type == "BROWSER_ACTIVE":

                response = relay.mark_active()

                send_message(response)

                continue

            # Forward browser execution result.

            if message_type == "BROWSER_RESULT":

                response = relay.forward_result(message)

                send_message(response)

                continue

            # Update active browser priority.

            if message_type == "BROWSER_ACTIVE":

                response = relay.mark_active()

                send_message(response)

                continue

            # Explicit browser session disconnect.

            if message_type == "BROWSER_DISCONNECT":

                relay.disconnect()

                send_message({
                    "ok": True,
                    "status": "browser_disconnected"
                })

                continue

            # Existing protocol operations.

            response = handle_message(message)

            send_message(response)

    except Exception as error:

        log(
            "PROTOCOL_ERROR | "
            + type(error).__name__
            + " | "
            + str(error)
        )

        return 1

    finally:

        relay.disconnect()

    log("STOPPED")

    return 0


if __name__ == "__main__":

    raise SystemExit(main())
