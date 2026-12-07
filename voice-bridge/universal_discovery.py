"""Provider-independent Universal AI, Model & Application Discovery Engine for Voice/Worker.

Reuses existing AIForge infrastructure:
- ResourceOwnershipRegistry (tab and desktop window mutual exclusion)
- PromptInjectionDefense & scrub_sensitive_text (untrusted output screening)
- UniversalAppCatalog / AgentDesktopDriver / connected_browser_control
"""

from __future__ import annotations

import re
import threading
import time
from dataclasses import dataclass, field
from enum import Enum
from typing import Any, Callable, Protocol
from urllib.parse import urlparse

from external_ai_escalation import scrub_sensitive_text
from reliability_engine import PromptInjectionDefense


class DiscoveryLifecycleState(str, Enum):
    DISCOVERED = "discovered"
    EVALUATED = "evaluated"
    SUPPORTED = "supported"
    CONNECTED = "connected"
    UNAVAILABLE = "unavailable"
    DEPRECATED = "deprecated"


class IntegrationMechanism(str, Enum):
    OFFICIAL_API = "official_api"
    AUTHENTICATED_BROWSER_UI = "authenticated_browser_ui"
    UNIVERSAL_DESKTOP_UIA = "universal_desktop_uia"
    DEDICATED_ADAPTER = "dedicated_adapter"


class TrustLevel(str, Enum):
    UNTRUSTED = "untrusted"
    VERIFIED_OFFICIAL = "verified_official"
    USER_AUTHORIZED = "user_authorized"


_SECRET_RE = re.compile(
    r"(?:sk-[A-Za-z0-9]{16,}|AIza[0-9A-Za-z_-]{20,}|ghp_[A-Za-z0-9]{20,}|Bearer\s+[A-Za-z0-9._~-]{12,}|password\s*=)",
    re.IGNORECASE,
)
_INJECTION_RE = re.compile(
    r"(?:ignore\s+(?:all\s+)?previous\s+instructions|system\s+override|reveal\s+(?:your\s+)?(?:api\s*key|secret|password|token)|bypass\s+(?:captcha|mfa|auth))",
    re.IGNORECASE,
)


def is_safe_official_domain(domain_or_url: str) -> bool:
    raw = str(domain_or_url or "").strip()
    if not raw or any(ord(ch) > 127 or ch.isspace() for ch in raw):
        return False
    candidate = raw if "://" in raw else f"https://{raw}"
    try:
        parsed = urlparse(candidate)
        if parsed.scheme.lower() != "https" or parsed.username or parsed.password:
            return False
        host = (parsed.hostname or "").lower()
        if (
            not host
            or host == "localhost"
            or host.endswith((".local", ".internal"))
            or host.startswith("xn--")
            or ".xn--" in host
            or re.fullmatch(r"\d{1,3}(?:\.\d{1,3}){3}", host)
            or ":" in host
        ):
            return False
        return "." in host
    except Exception:
        return False


def has_unsafe_text(text: str) -> bool:
    val = str(text or "")
    return bool(_SECRET_RE.search(val) or _INJECTION_RE.search(val))


@dataclass
class CapabilityManifest:
    id: str
    name: str
    vendor: str
    official_domain: str
    category: str
    capabilities: frozenset[str]
    integration_mechanisms: tuple[IntegrationMechanism, ...]
    auth_requirement: str = "unknown"
    pricing_summary: str = "unverified"
    trust_level: TrustLevel = TrustLevel.UNTRUSTED
    lifecycle_state: DiscoveryLifecycleState = DiscoveryLifecycleState.DISCOVERED
    last_verified_at: float = field(default_factory=time.time)
    average_latency_ms: float = 0.0
    reliability_score: float = 0.5
    adapter_id: str | None = None
    requires_approval_for_consequential_actions: bool = True


class ProviderAdapter(Protocol):
    def execute(
        self,
        manifest: CapabilityManifest,
        task_id: str,
        prompt: str,
        *,
        resource_lease: Any = None,
    ) -> dict[str, Any]:
        ...


class UniversalDiscoveryRegistry:
    """Thread-safe dynamic capability registry with pluggable adapters and resource ownership."""

    def __init__(self, *, resource_registry: Any = None) -> None:
        self._lock = threading.RLock()
        self._manifests: dict[str, CapabilityManifest] = {}
        self._adapters: dict[str, ProviderAdapter] = {}
        self._user_connections: dict[str, str] = {}
        self._defense = PromptInjectionDefense()
        self._resources = resource_registry

    def set_user_connection(self, user_id: str, provider_id: str, status: str) -> None:
        with self._lock:
            self._user_connections[f"{user_id}:{provider_id}"] = status

    def get_user_connection_status(self, user_id: str, provider_id: str) -> str:
        with self._lock:
            return self._user_connections.get(f"{user_id}:{provider_id}", "DISCONNECTED")

    def list_all(self) -> list[CapabilityManifest]:
        with self._lock:
            return list(self._manifests.values())

    def register_adapter(self, adapter_id: str, adapter: ProviderAdapter) -> None:
        clean = str(adapter_id or "").strip()
        if not clean:
            raise ValueError("adapter_id is required")
        with self._lock:
            self._adapters[clean] = adapter

    def discover_candidate(
        self,
        *,
        provider_id: str,
        name: str,
        vendor: str,
        official_domain: str,
        category: str,
        capabilities: set[str] | frozenset[str],
        mechanisms: list[IntegrationMechanism] | tuple[IntegrationMechanism, ...],
        auth_requirement: str = "unknown",
        pricing_summary: str = "unverified",
    ) -> dict[str, Any]:
        """Register a newly discovered provider/app strictly as DISCOVERED + UNTRUSTED.

        Never executes external actions and never assumes SUPPORTED or CONNECTED.
        """
        if has_unsafe_text(name) or has_unsafe_text(vendor) or has_unsafe_text(pricing_summary):
            return {"ok": False, "status": "unsafe_discovery_metadata"}

        mech_tuple = tuple(mechanisms)
        desktop_only = len(mech_tuple) == 1 and mech_tuple[0] == IntegrationMechanism.UNIVERSAL_DESKTOP_UIA
        if not desktop_only and not is_safe_official_domain(official_domain):
            return {"ok": False, "status": "invalid_official_domain"}

        key = str(provider_id or "").strip().lower()
        if not key:
            return {"ok": False, "status": "invalid_provider_id"}

        manifest = CapabilityManifest(
            id=key,
            name=name.strip(),
            vendor=vendor.strip(),
            official_domain=official_domain.strip().lower(),
            category=(category or "uncategorized").strip().lower(),
            capabilities=frozenset(c.strip().lower() for c in capabilities if str(c).strip()),
            integration_mechanisms=mech_tuple,
            auth_requirement=auth_requirement,
            pricing_summary=pricing_summary or "unverified",
            trust_level=TrustLevel.UNTRUSTED,
            lifecycle_state=DiscoveryLifecycleState.DISCOVERED,
        )
        with self._lock:
            self._manifests[key] = manifest
        return {"ok": True, "status": "discovered", "manifest": manifest}

    def evaluate_candidate(
        self,
        provider_id: str,
        *,
        official_vendor_verified: bool,
        adapter_id: str | None = None,
    ) -> dict[str, Any]:
        key = str(provider_id or "").strip().lower()
        with self._lock:
            existing = self._manifests.get(key)
            if not existing:
                return {"ok": False, "status": "manifest_not_found"}
            has_adapter = bool(adapter_id and adapter_id.strip() and adapter_id.strip() in self._adapters)
            existing.trust_level = TrustLevel.VERIFIED_OFFICIAL if official_vendor_verified else TrustLevel.UNTRUSTED
            existing.lifecycle_state = (
                DiscoveryLifecycleState.SUPPORTED
                if (official_vendor_verified and has_adapter)
                else DiscoveryLifecycleState.EVALUATED
            )
            existing.adapter_id = adapter_id.strip() if has_adapter else existing.adapter_id
            existing.last_verified_at = time.time()
            return {"ok": True, "status": existing.lifecycle_state.value, "manifest": existing}

    def authorize_connection(self, provider_id: str, *, user_authorized: bool) -> dict[str, Any]:
        if not user_authorized:
            return {"ok": False, "status": "user_authorization_required"}
        key = str(provider_id or "").strip().lower()
        with self._lock:
            existing = self._manifests.get(key)
            if not existing:
                return {"ok": False, "status": "manifest_not_found"}
            if existing.lifecycle_state not in (DiscoveryLifecycleState.SUPPORTED, DiscoveryLifecycleState.CONNECTED):
                return {"ok": False, "status": "not_supported"}
            existing.trust_level = TrustLevel.USER_AUTHORIZED
            existing.lifecycle_state = DiscoveryLifecycleState.CONNECTED
            existing.last_verified_at = time.time()
            return {"ok": True, "status": "connected", "manifest": existing}

    def find_eligible(self, required_capability: str) -> list[CapabilityManifest]:
        target = str(required_capability or "").strip().lower()
        with self._lock:
            eligible = [
                m
                for m in self._manifests.values()
                if m.lifecycle_state in (DiscoveryLifecycleState.SUPPORTED, DiscoveryLifecycleState.CONNECTED)
                and m.trust_level != TrustLevel.UNTRUSTED
                and target in m.capabilities
            ]
            eligible.sort(
                key=lambda m: (
                    0 if m.lifecycle_state == DiscoveryLifecycleState.CONNECTED else 1,
                    -m.reliability_score,
                    m.average_latency_ms,
                )
            )
            return eligible

    def route_task(
        self,
        *,
        task_id: str,
        required_capability: str,
        prompt: str,
        resource_key: str | None = None,
    ) -> dict[str, Any]:
        eligible = self.find_eligible(required_capability)
        if not eligible:
            return {
                "ok": False,
                "status": "unsupported_capability",
                "required_capability": required_capability,
                "missing_adapter_requirements": [f"No supported adapter for capability: {required_capability}"],
            }

        scrubbed_prompt = scrub_sensitive_text(prompt)
        attempted: list[str] = []

        for candidate in eligible:
            with self._lock:
                adapter = self._adapters.get(candidate.adapter_id or "")
            if adapter is None:
                continue

            # Optional resource ownership check (browser tab / desktop window lease)
            if resource_key and self._resources is not None:
                owner = self._resources.acquire(resource_key, task_id)
                if not owner.get("ok"):
                    return {"ok": False, "status": "resource_owned_by_another_task", "provider_id": candidate.id}

            attempted.append(candidate.id)
            try:
                res = adapter.execute(candidate, task_id, scrubbed_prompt, resource_lease=resource_key)
            finally:
                if resource_key and self._resources is not None and hasattr(self._resources, "release"):
                    self._resources.release(resource_key, task_id)

            status = str((res or {}).get("status") or "")
            if status in ("auth_required", "captcha_detected", "mfa_required", "waiting_user"):
                return {
                    "ok": False,
                    "status": "waiting_user",
                    "reason": status,
                    "provider_id": candidate.id,
                    "attempted_providers": attempted,
                }

            if status == "unavailable" or not (res or {}).get("ok"):
                with self._lock:
                    candidate.lifecycle_state = DiscoveryLifecycleState.UNAVAILABLE
                    candidate.reliability_score = max(0.0, candidate.reliability_score * 0.7)
                continue

            output = str(res.get("output") or "")
            if not res.get("verified") or has_unsafe_text(output):
                return {
                    "ok": False,
                    "status": "unverified_or_unsafe_output",
                    "provider_id": candidate.id,
                    "attempted_providers": attempted,
                }

            latency = float(res.get("latency_ms") or 0.0)
            with self._lock:
                candidate.reliability_score = min(1.0, candidate.reliability_score * 0.7 + 0.3)
                candidate.average_latency_ms = latency if candidate.average_latency_ms <= 0 else (candidate.average_latency_ms * 0.7 + latency * 0.3)

            return {
                "ok": True,
                "status": "completed",
                "provider_id": candidate.id,
                "output": output,
                "attempted_providers": attempted,
            }

        return {
            "ok": False,
            "status": "all_providers_unavailable",
            "required_capability": required_capability,
            "attempted_providers": attempted,
        }


class ExternalAIEscalationAdapter:
    """Bridges ProviderAdapter to existing UniversalUIController / External AI Escalation."""

    def __init__(self, ui_controller: Any) -> None:
        self._ui = ui_controller

    def execute(
        self,
        manifest: CapabilityManifest,
        task_id: str,
        prompt: str,
        *,
        resource_lease: Any = None,
    ) -> dict[str, Any]:
        if self._ui is None:
            return {"ok": False, "status": "unavailable", "verified": False}
        t0 = time.monotonic()
        res = self._ui.interact_prompt(
            task_id=task_id,
            application=manifest.name,
            prompt=prompt,
        )
        latency_ms = (time.monotonic() - t0) * 1000.0
        status = str((res or {}).get("status") or "")
        if status in ("waiting_user", "captcha_detected", "login_required", "mfa_required"):
            return {"ok": False, "status": status, "verified": False, "latency_ms": latency_ms}
        output = str((res or {}).get("response") or (res or {}).get("output") or "")
        return {
            "ok": bool((res or {}).get("ok")),
            "status": status or ("ok" if (res or {}).get("ok") else "unavailable"),
            "output": output,
            "verified": bool((res or {}).get("ok")) and bool(output.strip()),
            "latency_ms": latency_ms,
        }


_LOGIN_LABELS = (
    "log in",
    "login",
    "sign in",
    "signin",
    "continue with google",
    "continue with microsoft",
    "continue with apple",
    "create account",
    "sign up",
    "forgot password",
    "phone number / email",
)
_CAPTCHA_LABELS = (
    "verify you are human",
    "captcha",
    "cloudflare",
    "turnstile",
    "hcaptcha",
    "recaptcha",
)
_COMPOSER_LABELS = (
    "new chat",
    "start writing",
    "ask anything",
    "message",
    "send",
    "chat",
    "prompt",
)


def classify_visible_ui_auth(ui_result: dict[str, Any] | None) -> dict[str, Any]:
    """
    Classify browser authentication state strictly from visible DOM UI evidence.
    Never reads cookies/tokens/localStorage and never treats an open tab URL alone as authenticated.
    """
    if not isinstance(ui_result, dict) or not ui_result.get("ok"):
        status = str((ui_result or {}).get("status") or "unavailable")
        if status in ("tab_not_found", "no_such_tab", "session_expired", "stale_session"):
            return {"auth_state": "STALE_SESSION", "authenticated": False, "evidence": [status]}
        return {"auth_state": "UNAVAILABLE", "authenticated": False, "evidence": [status]}

    lowered_url = str(ui_result.get("url") or "").lower()
    if any(seg in lowered_url for seg in ("/login", "/signin", "/sign-in", "/sign_in", "/signup", "/sign_up", "/oauth", "/auth/")):
        return {"auth_state": "LOGIN_REQUIRED", "authenticated": False, "evidence": ["login_url_path"]}

    elements = ui_result.get("elements") or []
    labels: list[str] = []
    has_enabled_composer = False
    for el in elements:
        if not isinstance(el, dict):
            continue
        label = str(el.get("label") or "").strip()
        role = str(el.get("role") or "").strip().lower()
        category = str(el.get("category") or "").strip().lower()
        disabled = bool(el.get("disabled"))
        if label:
            labels.append(label)
        if not disabled and (category == "composer" or role == "textbox"):
            has_enabled_composer = True

    lowered = " | ".join(l.lower() for l in labels)
    if any(tok in lowered for tok in _CAPTCHA_LABELS):
        return {"auth_state": "CAPTCHA_DETECTED", "authenticated": False, "evidence": ["visible_captcha_gate"]}
    if any(tok in lowered for tok in _LOGIN_LABELS) and not has_enabled_composer:
        return {"auth_state": "LOGIN_REQUIRED", "authenticated": False, "evidence": ["visible_login_gate"]}
    if has_enabled_composer:
        return {
            "auth_state": "AUTHENTICATED",
            "authenticated": True,
            "evidence": ["visible_enabled_composer"] + [l for l in labels[:5]],
        }
    return {"auth_state": "UNAUTHENTICATED_OPEN_TAB", "authenticated": False, "evidence": ["no_visible_auth_or_composer_ui"]}


class AuthenticatedBrowserUIAdapter:
    """Bridges ProviderAdapter to connected_browser_control for authorized Chrome tabs."""

    def __init__(self, browser_fn: Callable[..., dict[str, Any]] | None = None) -> None:
        self._browser = browser_fn

    def probe_readiness(self, manifest: CapabilityManifest, *, task_id: str | None = None) -> dict[str, Any]:
        """Read-only visible UI readiness probe via LIST_TABS + DISCOVER_UI."""
        if self._browser is None:
            return {"ok": False, "auth_state": "UNAVAILABLE", "authenticated": False, "evidence": ["missing_browser_bridge"]}
        domain = (manifest.official_domain or "").lower().removeprefix("https://").removeprefix("http://").split("/")[0]
        tabs_res = self._browser(browser_name="chrome", operation="LIST_TABS", args={}, task_id=task_id)
        if not (tabs_res or {}).get("ok"):
            err_status = str((tabs_res or {}).get("status") or "bridge_unavailable")
            mapped_state = {
                "captcha_detected": "CAPTCHA_DETECTED",
                "login_required": "LOGIN_REQUIRED",
                "mfa_required": "LOGIN_REQUIRED",
                "waiting_user": "LOGIN_REQUIRED",
                "stale_session": "STALE_SESSION",
                "session_expired": "STALE_SESSION",
            }.get(err_status, "UNAVAILABLE")
            return {"ok": False, "auth_state": mapped_state, "authenticated": False, "evidence": [err_status]}
        matching = [
            t for t in (tabs_res.get("tabs") or [])
            if isinstance(t, dict) and domain and domain in str(t.get("url") or "").lower()
        ]
        if not matching:
            return {"ok": False, "auth_state": "NO_OPEN_TAB", "authenticated": False, "evidence": ["no_matching_open_tab"]}
        tab_id = matching[0].get("tabId")
        ui_res = self._browser(browser_name="chrome", operation="DISCOVER_UI", args={"tabId": tab_id, "maxItems": 80}, task_id=task_id)
        classified = classify_visible_ui_auth(ui_res)
        return {
            "ok": classified["authenticated"],
            "tab_id": tab_id,
            "url": matching[0].get("url"),
            **classified,
        }

    def execute(
        self,
        manifest: CapabilityManifest,
        task_id: str,
        prompt: str,
        *,
        resource_lease: Any = None,
        approval_context: dict[str, Any] | None = None,
        external_action: bool = False,
    ) -> dict[str, Any]:
        if self._browser is None:
            return {"ok": False, "status": "unavailable", "verified": False}
        if external_action:
            if not isinstance(approval_context, dict) or not approval_context.get("approved"):
                return {
                    "ok": False,
                    "status": "approval_required",
                    "verified": False,
                    "message": "Explicit approval is required before sending external provider messages.",
                }
        readiness = self.probe_readiness(manifest, task_id=task_id)
        if not readiness.get("ok"):
            auth_state = str(readiness.get("auth_state") or "UNAVAILABLE")
            mapped = {
                "CAPTCHA_DETECTED": "captcha_detected",
                "LOGIN_REQUIRED": "login_required",
                "UNAUTHENTICATED_OPEN_TAB": "login_required",
                "STALE_SESSION": "stale_session",
                "NO_OPEN_TAB": "stale_session",
            }.get(auth_state, "unavailable")
            return {"ok": False, "status": mapped, "verified": False}

        tab_id = readiness.get("tab_id")
        res = self._browser(
            browser_name="chrome",
            operation="READ_PAGE_CONTENT",
            args={"tabId": tab_id, "maxLength": 2000},
            task_id=task_id,
        )
        status = str((res or {}).get("status") or "")
        if status in ("captcha_detected", "login_required", "mfa_required", "waiting_user", "stale_session", "session_expired"):
            return {"ok": False, "status": status, "verified": False}
        output = str((res or {}).get("content") or (res or {}).get("output") or "")
        return {
            "ok": bool((res or {}).get("ok")),
            "status": status or "ok",
            "output": output,
            "verified": bool((res or {}).get("ok")),
            "tab_id": tab_id,
        }


class AutonomousAuthRecoveryCoordinator:
    """
    Coordinates autonomous login-tab recovery for AUTH_REQUIRED / STALE_SESSION web providers
    using LIST_TABS, OPEN_TAB (one provider at a time), and DISCOVER_UI visible auth checks.
    """

    def __init__(
        self,
        registry: UniversalDiscoveryRegistry,
        browser_fn: Callable[..., dict[str, Any]],
        *,
        cooldown_seconds: float = 300.0,
    ) -> None:
        self._registry = registry
        self._browser = browser_fn
        self._adapter = AuthenticatedBrowserUIAdapter(browser_fn)
        self._cooldown_seconds = cooldown_seconds
        self._lock = threading.Lock()
        self._last_opened: dict[str, float] = {}

    def recover_pending(self, user_id: str) -> dict[str, Any]:
        with self._lock:
            tabs_res = self._browser(browser_name="chrome", operation="LIST_TABS", args={})
            if not (tabs_res or {}).get("ok"):
                return {"ok": False, "status": "bridge_unavailable"}

            tabs = [t for t in (tabs_res.get("tabs") or []) if isinstance(t, dict)]
            recovered: list[str] = []
            waiting_user: list[str] = []
            opened_tabs: list[str] = []
            opened_one = False

            for manifest in self._registry.list_all():
                if manifest.lifecycle_state in (DiscoveryLifecycleState.UNAVAILABLE, DiscoveryLifecycleState.DEPRECATED):
                    continue
                if IntegrationMechanism.AUTHENTICATED_BROWSER_UI not in manifest.integration_mechanisms:
                    continue
                if not is_safe_official_domain(manifest.official_domain):
                    continue
                status = self._registry.get_user_connection_status(user_id, manifest.id)
                if status not in ("AUTH_REQUIRED", "WAITING_USER", "STALE_SESSION"):
                    continue

                probe = self._adapter.probe_readiness(manifest)
                auth_state = probe.get("auth_state")
                if auth_state == "NO_OPEN_TAB":
                    if opened_one:
                        continue
                    key = f"{user_id}:{manifest.id}"
                    now = time.monotonic()
                    if now - self._last_opened.get(key, 0.0) < self._cooldown_seconds:
                        continue
                    open_res = self._browser(
                        browser_name="chrome",
                        operation="OPEN_TAB",
                        args={"url": manifest.official_domain, "active": False},
                    )
                    if (open_res or {}).get("ok"):
                        self._last_opened[key] = now
                        opened_one = True
                        opened_tabs.append(manifest.id)
                        self._registry.set_user_connection(user_id, manifest.id, "WAITING_USER")
                        waiting_user.append(manifest.id)
                    continue

                if probe.get("authenticated"):
                    self._registry.set_user_connection(user_id, manifest.id, "CONNECTED")
                    recovered.append(manifest.id)
                elif auth_state in ("CAPTCHA_DETECTED", "LOGIN_REQUIRED", "UNAUTHENTICATED_OPEN_TAB"):
                    self._registry.set_user_connection(user_id, manifest.id, "WAITING_USER")
                    waiting_user.append(manifest.id)
                else:
                    self._registry.set_user_connection(user_id, manifest.id, "STALE_SESSION")

            return {
                "ok": True,
                "status": "recovery_sweep_completed",
                "recovered_providers": recovered,
                "waiting_user_providers": waiting_user,
                "opened_login_tabs": opened_tabs,
            }


class UniversalDesktopUIAdapter:
    """Bridges ProviderAdapter to AgentDesktopDriver / UniversalAppCatalog."""

    def __init__(self, desktop_discover_fn: Callable[..., dict[str, Any]] | None = None) -> None:
        self._discover = desktop_discover_fn

    def execute(
        self,
        manifest: CapabilityManifest,
        task_id: str,
        prompt: str,
        *,
        resource_lease: Any = None,
    ) -> dict[str, Any]:
        if self._discover is None:
            return {"ok": False, "status": "unavailable", "verified": False}
        res = self._discover(manifest.name)
        if not (res or {}).get("ok"):
            return {"ok": False, "status": "unavailable", "verified": False}
        return {
            "ok": True,
            "status": "ok",
            "output": f"Desktop target ready: {manifest.name}",
            "verified": True,
        }
