
from __future__ import annotations

import queue
import re
import threading
import time
import urllib.parse
import uuid

from dataclasses import dataclass, field
from typing import Any


ALLOWED_OPERATIONS = {
    "GET_ACTIVE_TAB",
    "INSPECT_ACTIVE_TAB",
    "LIST_TABS",
    "OPEN_TAB",
    "FOCUS_TAB",
    "CLOSE_TAB",
    "READ_PAGE_CONTENT",
    "DISCOVER_UI",
    "SELECT_OPTION",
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
DEFAULT_TAB_LEASE_TTL_SECONDS = 300.0
DEFAULT_DISCOVERY_MAX_AGE_SECONDS = 120.0

_PAGINATION_NAV_LABEL_RE = re.compile(
    r"^(next|next\s*page|go\s*to\s*next\s*page|\d{1,4}|›|»|>)$",
    re.IGNORECASE,
)
_PAGINATION_SENSITIVE_RE = re.compile(
    r"\b(apply|bid|hire|pay|payment|checkout|buy|purchase|order|delete|remove|submit|send|message|chat|withdraw|transfer|settings|account|login|sign\s*in)\b",
    re.IGNORECASE,
)

READ_ONLY_OPERATIONS = frozenset({
    "LIST_TABS",
    "GET_ACTIVE_TAB",
    "INSPECT_ACTIVE_TAB",
})

TAB_TARGETED_OPERATIONS = frozenset({
    "FOCUS_TAB",
    "CLOSE_TAB",
    "NAVIGATE",
    "READ_PAGE_CONTENT",
    "DISCOVER_UI",
    "SELECT_OPTION",
    "CLICK",
    "TYPE",
    "SCROLL",
    "PRESS_KEY",
    "GO_BACK",
    "GO_FORWARD",
    "RELOAD",
})


@dataclass
class TabLease:
    tab_id: int
    task_id: str
    browser_name: str
    leased_at: float
    expires_at: float
    url: str = ""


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

    def __init__(
        self,
        lease_ttl_seconds: float = DEFAULT_TAB_LEASE_TTL_SECONDS,
        discovery_max_age_seconds: float = DEFAULT_DISCOVERY_MAX_AGE_SECONDS,
    ):
        self._lock = threading.RLock()

        self._sessions: dict[str, BrowserSession] = {}

        self._pending: dict[
            str, PendingBrowserRequest
        ] = {}

        self._tab_leases: dict[int, TabLease] = {}

        self._tab_discoveries: dict[int, dict[str, Any]] = {}

        self._lease_ttl_seconds = max(
            5.0,
            float(lease_ttl_seconds),
        )

        self._discovery_max_age_seconds = max(
            1.0,
            float(discovery_max_age_seconds),
        )

    @staticmethod
    def _normalize_task_id(task_id: str | None) -> str:
        return str(task_id or "").strip()

    @staticmethod
    def _extract_tab_id(args: dict[str, Any]) -> int | None:
        raw = args.get("tabId")
        if raw is None or isinstance(raw, bool):
            return None
        try:
            value = int(raw)
            return value if value > 0 else None
        except (TypeError, ValueError):
            return None

    @staticmethod
    def _extract_result_tab_id(result: dict[str, Any]) -> int | None:
        candidates = [result.get("tabId")]
        tab_obj = result.get("tab")
        if isinstance(tab_obj, dict):
            candidates.extend([tab_obj.get("id"), tab_obj.get("tabId")])
        for raw in candidates:
            if raw is None or isinstance(raw, bool):
                continue
            try:
                value = int(raw)
                if value > 0:
                    return value
            except (TypeError, ValueError):
                continue
        return None

    def release_tab_lease(
        self,
        task_id: str,
        tab_id: int | None = None,
    ) -> dict[str, Any]:
        normalized_task_id = self._normalize_task_id(task_id)
        if not normalized_task_id:
            return {
                "ok": False,
                "status": "invalid_task_id",
                "message": "A non-empty taskId is required to release a tab lease.",
            }

        with self._lock:
            if tab_id is not None:
                lease = self._tab_leases.get(int(tab_id))
                if lease is None:
                    return {
                        "ok": True,
                        "status": "no_lease_found",
                        "releasedTabIds": [],
                    }
                if lease.task_id != normalized_task_id:
                    return {
                        "ok": False,
                        "status": "tab_locked_by_other_task",
                        "tabId": int(tab_id),
                        "ownerTaskId": lease.task_id,
                    }
                self._tab_leases.pop(int(tab_id), None)
                self._tab_discoveries.pop(int(tab_id), None)
                return {
                    "ok": True,
                    "status": "tab_lease_released",
                    "releasedTabIds": [int(tab_id)],
                }

            released = [
                leased_tab_id
                for leased_tab_id, lease in list(self._tab_leases.items())
                if lease.task_id == normalized_task_id
            ]
            for leased_tab_id in released:
                self._tab_leases.pop(leased_tab_id, None)
                self._tab_discoveries.pop(leased_tab_id, None)
            return {
                "ok": True,
                "status": "tab_lease_released" if released else "no_lease_found",
                "releasedTabIds": released,
            }

    def reattach_tab_lease(
        self,
        task_id: str,
        tab_id: int,
        browser_name: str = "Chrome",
    ) -> dict[str, Any]:
        """Re-attach a task-owned tab lease after human intervention or restart if unowned by other tasks."""
        normalized_task_id = self._normalize_task_id(task_id)
        if not normalized_task_id or not isinstance(tab_id, int) or tab_id <= 0:
            return {"ok": False, "status": "invalid_tab_lease_reattach"}
        now = time.monotonic()
        with self._lock:
            existing = self._tab_leases.get(tab_id)
            if existing is not None and existing.task_id != normalized_task_id and existing.expires_at > now:
                return {
                    "ok": False,
                    "status": "tab_locked_by_other_task",
                    "tabId": tab_id,
                    "ownerTaskId": existing.task_id,
                }
            self._tab_leases[tab_id] = TabLease(
                tab_id=tab_id,
                task_id=normalized_task_id,
                browser_name=str(browser_name or "Chrome").strip() or "Chrome",
                leased_at=now,
                expires_at=now + self._lease_ttl_seconds,
                url=existing.url if existing is not None else "",
            )
        return {"ok": True, "status": "tab_lease_reattached", "tabId": tab_id}

    def get_tab_leases(self, task_id: str | None = None) -> list[dict[str, Any]]:
        now = time.monotonic()
        normalized_task_id = self._normalize_task_id(task_id)
        with self._lock:
            leases = []
            for lease in self._tab_leases.values():
                if normalized_task_id and lease.task_id != normalized_task_id:
                    continue
                leases.append(
                    {
                        "tabId": lease.tab_id,
                        "taskId": lease.task_id,
                        "browserName": lease.browser_name,
                        "expired": lease.expires_at <= now,
                        "ttlRemainingSeconds": max(0.0, round(lease.expires_at - now, 2)),
                        "url": lease.url,
                    }
                )
            return leases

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

    def has_session(
        self,
        token: str
    ) -> bool:
        """Return whether a browser session token is currently registered."""
        normalized_token = str(token or "").strip()
        if not normalized_token:
            return False
        with self._lock:
            return normalized_token in self._sessions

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
        timeout_seconds: float = 30,
        task_id: str | None = None,
        presence_state: str | None = None,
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

        normalized_task_id = self._normalize_task_id(task_id)
        normalized_presence = str(presence_state or "").strip().upper()
        command_args = dict(args)

        if operation == "OPEN_TAB" and normalized_task_id:
            if "active" not in command_args or command_args.get("active") is None:
                command_args["active"] = False
            elif normalized_presence in {"USER_AWAY", "USER_LOCKED"}:
                command_args["active"] = False

        timeout_seconds = max(
            1,
            min(
                float(timeout_seconds),
                MAX_COMMAND_WAIT_SECONDS
            )
        )

        now = time.monotonic()
        requested_tab_id: int | None = None

        with self._lock:

            if operation == "FOCUS_TAB" and normalized_presence in {
                "USER_AWAY",
                "USER_LOCKED",
                "UNKNOWN",
            }:
                return {
                    "ok": False,
                    "status": (
                        "focus_steal_disallowed_when_away"
                        if normalized_presence == "USER_AWAY"
                        else "desktop_focus_unavailable"
                    ),
                    "message": "FOCUS_TAB is blocked under current user presence policy.",
                }

            if operation == "CLOSE_TAB" and not normalized_task_id:
                return {
                    "ok": False,
                    "status": "task_id_required_for_close",
                    "message": "CLOSE_TAB requires an active owning taskId.",
                }

            if operation in TAB_TARGETED_OPERATIONS:
                requested_tab_id = self._extract_tab_id(command_args)
                if normalized_task_id:
                    if requested_tab_id is None:
                        return {
                            "ok": False,
                            "status": "tab_id_required_for_task",
                            "taskId": normalized_task_id,
                            "message": "Task-scoped browser operations require an explicit task-owned tabId.",
                        }
                    lease = self._tab_leases.get(requested_tab_id)
                    if lease is None:
                        return {
                            "ok": False,
                            "status": "tab_not_owned_by_task",
                            "tabId": requested_tab_id,
                            "taskId": normalized_task_id,
                            "message": "Requested tab is not leased to this task; pre-existing user tabs are protected.",
                        }
                    if lease.task_id != normalized_task_id:
                        return {
                            "ok": False,
                            "status": "tab_locked_by_other_task",
                            "tabId": requested_tab_id,
                            "taskId": normalized_task_id,
                            "ownerTaskId": lease.task_id,
                            "message": "Requested tab is leased to another task.",
                        }
                    if lease.expires_at <= now:
                        return {
                            "ok": False,
                            "status": "tab_lease_expired",
                            "tabId": requested_tab_id,
                            "taskId": normalized_task_id,
                            "message": "Task lease for this tab has expired.",
                        }
                    if operation != "CLOSE_TAB":
                        lease.expires_at = now + self._lease_ttl_seconds
                elif requested_tab_id is not None:
                    lease = self._tab_leases.get(requested_tab_id)
                    if lease is not None and lease.expires_at > now:
                        return {
                            "ok": False,
                            "status": "tab_locked_by_other_task",
                            "tabId": requested_tab_id,
                            "ownerTaskId": lease.task_id,
                            "message": "Requested tab is currently leased by an active task.",
                        }

            # Never allow callers to spoof internal paginationApproved flag.
            command_args.pop("paginationApproved", None)
            wants_pagination_nav = command_args.pop("paginationNavigation", False) is True
            if operation == "CLICK" and wants_pagination_nav:
                if not normalized_task_id or requested_tab_id is None:
                    return {
                        "ok": False,
                        "status": "pagination_authorization_denied",
                        "message": "Pagination authorization requires an active taskId and task-owned tabId.",
                    }
                auth = self._authorize_semantic_pagination_click(
                    task_id=normalized_task_id,
                    tab_id=requested_tab_id,
                    target_text=str(command_args.get("text") or ""),
                    now=now,
                )
                if not auth.get("ok"):
                    return auth
                command_args["paginationApproved"] = True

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
                "args": command_args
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

        if operation == "OPEN_TAB" and normalized_task_id and result.get("ok") is True:
            created_tab_id = self._extract_result_tab_id(result)
            if created_tab_id is None:
                return {
                    "ok": False,
                    "status": "tab_ownership_unverified",
                    "requestId": request_id,
                    "browserName": session.browser_name,
                    "message": "OPEN_TAB did not return a verifiable tabId for task ownership.",
                }
            lease_now = time.monotonic()
            with self._lock:
                self._tab_leases[created_tab_id] = TabLease(
                    tab_id=created_tab_id,
                    task_id=normalized_task_id,
                    browser_name=session.browser_name,
                    leased_at=lease_now,
                    expires_at=lease_now + self._lease_ttl_seconds,
                    url=str(command_args.get("url") or ""),
                )
            result["taskId"] = normalized_task_id
            result["tabOwned"] = True

        if (
            operation == "CLOSE_TAB"
            and normalized_task_id
            and requested_tab_id is not None
            and result.get("ok") is True
            and result.get("status") in ("tab_closed", "tab_already_closed")
        ):
            with self._lock:
                lease = self._tab_leases.get(requested_tab_id)
                if lease is not None and lease.task_id == normalized_task_id:
                    self._tab_leases.pop(requested_tab_id, None)
            result["taskId"] = normalized_task_id
            result["leaseReleased"] = True

        if result.get("ok") is True and requested_tab_id is not None:
            with self._lock:
                if operation == "DISCOVER_UI" and normalized_task_id:
                    self._tab_discoveries[requested_tab_id] = {
                        "task_id": normalized_task_id,
                        "tab_id": requested_tab_id,
                        "url": str(result.get("url") or ""),
                        "discovered_at": time.monotonic(),
                        "elements": list(result.get("elements") or []),
                    }
                elif operation in {"NAVIGATE", "CLICK"}:
                    self._tab_discoveries.pop(requested_tab_id, None)

        return result

    def _authorize_semantic_pagination_click(
        self,
        *,
        task_id: str,
        tab_id: int,
        target_text: str,
        now: float,
    ) -> dict[str, Any]:
        """Verify all 12 conditions before centrally authorizing a low-risk pagination CLICK."""
        needle = str(target_text or "").strip()
        if not needle or not _PAGINATION_NAV_LABEL_RE.match(needle):
            return {
                "ok": False,
                "status": "pagination_label_not_allowed",
                "target": needle,
                "message": "Target label is not a valid pagination navigation control.",
            }
        if _PAGINATION_SENSITIVE_RE.search(needle):
            return {
                "ok": False,
                "status": "pagination_sensitive_action_blocked",
                "target": needle,
            }

        discovery = self._tab_discoveries.get(tab_id)
        if not discovery or discovery.get("task_id") != task_id:
            return {
                "ok": False,
                "status": "pagination_discovery_required",
                "tabId": tab_id,
                "message": "Fresh DISCOVER_UI on the same task-owned tab is required before pagination click.",
            }

        if now - float(discovery.get("discovered_at") or 0.0) > self._discovery_max_age_seconds:
            return {
                "ok": False,
                "status": "stale_pagination_discovery",
                "tabId": tab_id,
                "message": "Pagination discovery snapshot is stale; re-run DISCOVER_UI.",
            }

        page_url = str(discovery.get("url") or "")
        current_page_from_url: int | None = None
        if page_url:
            try:
                parsed_page = urllib.parse.urlparse(page_url)
                qs = urllib.parse.parse_qs(parsed_page.query)
                for key in ("page", "p", "pg"):
                    if key in qs and qs[key] and str(qs[key][0]).strip().isdigit():
                        current_page_from_url = int(str(qs[key][0]).strip())
                        break
            except Exception:
                current_page_from_url = None

        matched = None
        for el in discovery.get("elements") or []:
            if not isinstance(el, dict):
                continue
            label = str(el.get("label") or "").strip()
            if label.lower() == needle.lower():
                matched = el
                break

        if matched is None:
            return {
                "ok": False,
                "status": "pagination_target_not_discovered",
                "target": needle,
                "message": "Target control was not found in the latest DISCOVER_UI snapshot.",
            }

        if matched.get("category") != "pagination" or matched.get("inPagination") is not True:
            return {
                "ok": False,
                "status": "not_a_pagination_control",
                "target": needle,
                "message": "Target is outside verified pagination controls.",
            }

        role = str(matched.get("role") or "").strip().lower()
        tag = str(matched.get("tag") or "").strip().lower()
        if role not in {"button", "link", "menuitem"} and tag not in {"button", "a"}:
            return {
                "ok": False,
                "status": "invalid_pagination_role",
                "target": needle,
            }

        if matched.get("disabled") is True or str(matched.get("ariaDisabled") or "").strip().lower() == "true":
            return {
                "ok": False,
                "status": "pagination_disabled",
                "target": needle,
            }

        aria_current = str(matched.get("ariaCurrent") or "").strip().lower()
        if aria_current in {"page", "true"} or (
            needle.isdigit() and current_page_from_url is not None and int(needle) == current_page_from_url
        ):
            return {
                "ok": False,
                "status": "pagination_already_current_page",
                "target": needle,
            }

        href = str(matched.get("href") or "").strip()
        if _PAGINATION_SENSITIVE_RE.search(href):
            return {
                "ok": False,
                "status": "pagination_sensitive_action_blocked",
                "target": needle,
            }

        if href and page_url:
            try:
                base_parsed = urllib.parse.urlparse(page_url)
                resolved_href = urllib.parse.urljoin(page_url, href)
                href_parsed = urllib.parse.urlparse(resolved_href)
                if href_parsed.scheme not in {"http", "https"} or (
                    href_parsed.scheme.lower() != base_parsed.scheme.lower()
                    or href_parsed.netloc.lower() != base_parsed.netloc.lower()
                ):
                    return {
                        "ok": False,
                        "status": "cross_origin_pagination_blocked",
                        "target": needle,
                        "href": href,
                    }
            except Exception:
                return {
                    "ok": False,
                    "status": "invalid_pagination_href",
                    "target": needle,
                }

        return {"ok": True, "status": "pagination_authorized"}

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
        requested_tab_id: int | None = None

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
