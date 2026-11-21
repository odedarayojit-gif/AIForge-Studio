
from __future__ import annotations

import queue
import threading
import time
import uuid

from dataclasses import dataclass, field
from typing import Any


ALLOWED_OPERATIONS = {
    "GET_ACTIVE_TAB",
    "INSPECT_ACTIVE_TAB",
    "NAVIGATE",
    "CLICK",
    "TYPE",
    "SCROLL",
    "PRESS_KEY",
    "GO_BACK",
    "GO_FORWARD",
    "RELOAD",
}

SESSION_MAX_AGE_SECONDS = 45
MAX_COMMAND_WAIT_SECONDS = 60
MAX_POLL_WAIT_SECONDS = 20


@dataclass
class BrowserSession:
    token: str
    browser_name: str

    commands: queue.Queue = field(
        default_factory=queue.Queue
    )

    connected_at: float = field(
        default_factory=time.monotonic
    )

    last_seen: float = field(
        default_factory=time.monotonic
    )

    last_focus: float = 0.0


@dataclass
class PendingBrowserRequest:
    session_token: str

    event: threading.Event = field(
        default_factory=threading.Event
    )

    response: dict[str, Any] | None = None


class BrowserBridgeManager:

    def __init__(self):
        self._lock = threading.RLock()

        self._sessions: dict[str, BrowserSession] = {}

        self._pending: dict[
            str, PendingBrowserRequest
        ] = {}

    def register(
        self,
        token: str,
        browser_name: str
    ) -> dict[str, Any]:

        token = str(token or "").strip()

        browser_name = (
            str(browser_name or "unknown").strip()[:80]
        )

        if len(token) < 32 or len(token) > 256:
            return {
                "ok": False,
                "status": "invalid_session_token"
            }

        with self._lock:

            existing = self._sessions.get(token)

            if existing:
                existing.browser_name = browser_name
                existing.last_seen = time.monotonic()

                return {
                    "ok": True,
                    "status": "browser_already_registered"
                }

            self._sessions[token] = BrowserSession(
                token=token,
                browser_name=browser_name or "unknown"
            )

        return {
            "ok": True,
            "status": "browser_registered",
            "browserName": browser_name
        }

    def next_command(
        self,
        token: str,
        timeout_seconds: float = 15
    ) -> dict[str, Any] | None:

        with self._lock:

            session = self._sessions.get(token)

            if not session:
                return None

            session.last_seen = time.monotonic()

        timeout_seconds = max(
            0,
            min(
                float(timeout_seconds),
                MAX_POLL_WAIT_SECONDS
            )
        )

        try:
            command = session.commands.get(
                timeout=timeout_seconds
            )

        except queue.Empty:
            return None

        with self._lock:

            current = self._sessions.get(token)

            if current:
                current.last_seen = time.monotonic()

        return command

    def mark_active(
        self,
        token: str
    ) -> bool:

        with self._lock:

            session = self._sessions.get(token)

            if not session:
                return False

            now = time.monotonic()

            session.last_seen = now
            session.last_focus = now

            return True

    def complete(
        self,
        token: str,
        request_id: str,
        response: dict[str, Any]
    ) -> bool:

        if not isinstance(response, dict):
            return False

        with self._lock:

            session = self._sessions.get(token)

            pending = self._pending.get(request_id)

            if not session or not pending:
                return False

            if pending.session_token != token:
                return False

            pending.response = response
            pending.event.set()

            session.last_seen = time.monotonic()

            return True

    def submit(
        self,
        operation: str,
        args: dict[str, Any] | None = None,
        browser_name: str | None = None,
        timeout_seconds: float = 30
    ) -> dict[str, Any]:

        operation = str(
            operation or ""
        ).strip().upper()

        if operation not in ALLOWED_OPERATIONS:
            return {
                "ok": False,
                "status": "unsupported_operation"
            }

        if args is None:
            args = {}

        if not isinstance(args, dict):
            return {
                "ok": False,
                "status": "invalid_arguments"
            }

        timeout_seconds = max(
            1,
            min(
                float(timeout_seconds),
                MAX_COMMAND_WAIT_SECONDS
            )
        )

        now = time.monotonic()

        with self._lock:

            candidates = [
                session
                for session in self._sessions.values()
                if now - session.last_seen
                <= SESSION_MAX_AGE_SECONDS
            ]

            if browser_name:

                requested_name = browser_name.strip().casefold()

                candidates = [
                    session
                    for session in candidates
                    if session.browser_name.casefold()
                    == requested_name
                ]

            if not candidates:
                return {
                    "ok": False,
                    "status": "browser_not_connected",
                    "message": "No connected authorized browser session was found."
                }

            session = max(
                candidates,
                key=lambda item: (
                    item.last_focus,
                    item.connected_at
                )
            )

            request_id = uuid.uuid4().hex

            pending = PendingBrowserRequest(
                session_token=session.token
            )

            self._pending[request_id] = pending

            command = {
                "type": "BROWSER_COMMAND",
                "requestId": request_id,
                "operation": operation,
                "args": args
            }

            session.commands.put(command)

        completed = pending.event.wait(
            timeout=timeout_seconds
        )

        with self._lock:

            self._pending.pop(request_id, None)

        if not completed or pending.response is None:

            return {
                "ok": False,
                "status": "browser_timeout",
                "requestId": request_id,
                "message": "The browser did not respond before the timeout."
            }

        result = dict(pending.response)

        result.setdefault(
            "requestId",
            request_id
        )

        result.setdefault(
            "browserName",
            session.browser_name
        )

        return result

    def unregister(
        self,
        token: str
    ) -> bool:

        with self._lock:

            session = self._sessions.pop(
                token,
                None
            )

            if not session:
                return False

            for pending in self._pending.values():

                if pending.session_token == token:

                    pending.response = {
                        "ok": False,
                        "status": "browser_disconnected"
                    }

                    pending.event.set()

            return True

    def status(self) -> dict[str, Any]:

        now = time.monotonic()

        with self._lock:

            sessions = [
                {
                    "browserName": session.browser_name,
                    "connected": (
                        now - session.last_seen
                        <= SESSION_MAX_AGE_SECONDS
                    )
                }
                for session in self._sessions.values()
            ]

        return {
            "connectedBrowsers": len(
                [
                    item
                    for item in sessions
                    if item["connected"]
                ]
            ),
            "sessions": sessions
        }


browser_bridge_manager = BrowserBridgeManager()
