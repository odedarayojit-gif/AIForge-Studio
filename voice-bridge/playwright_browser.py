"""Persistent, guarded Playwright browser for AIForge Voice V2.

This module is deliberately separate from browser_control.py:
- browser_control.py controls the user's foreground Windows browser by keyboard.
- this module manages AIForge's own persistent Chromium profile and inspects pages.

Only fixed, read-only DOM inspection scripts are used. User-provided JavaScript is
never evaluated. CAPTCHA challenges are detected and handed back to the user.
"""
from __future__ import annotations

import asyncio
import hashlib
import re
from pathlib import Path
from typing import Any
from urllib.parse import urlparse

from playwright.async_api import (
    BrowserContext,
    Error as PlaywrightError,
    Page,
    async_playwright,
)


SITE_ALIASES = {
    "google": "https://www.google.com",
    "youtube": "https://www.youtube.com",
    "gmail": "https://mail.google.com",
    "github": "https://github.com",
    "stackoverflow": "https://stackoverflow.com",
    "linkedin": "https://www.linkedin.com",
    "whatsapp": "https://web.whatsapp.com",
    "instagram": "https://www.instagram.com",
}

BROWSER_APPLICATION_NAMES = frozenset({
    "chrome", "google chrome", "google-chrome", "chromium",
    "edge", "microsoft edge", "msedge",
    "firefox", "mozilla firefox",
    "brave", "brave browser",
    "avast", "avast secure browser", "avastbrowser",
    "opera", "safari",
    "क्रोम", "गूगल क्रोम", "एज", "फायरफॉक्स", "ब्रेव", "अवास्ट",
})


def is_browser_application_name(target: str) -> bool:
    """Return True if target names a browser application rather than a website."""
    raw = (target or "").strip().casefold()
    if not raw:
        return False
    norm = re.sub(r"[^\w\u0900-\u097f]+", " ", raw).strip()
    if norm in BROWSER_APPLICATION_NAMES or raw in BROWSER_APPLICATION_NAMES:
        return True
    return any(
        norm == b or norm == f"open {b}" or norm == f"{b} kholo" or norm.endswith(f" {b}")
        for b in ("chrome", "google chrome", "edge", "firefox", "brave", "avast secure browser", "avast")
    )

PROFILE_DIR = Path.home() / ".aiforge" / "browser-profile"
MAX_VISIBLE_TEXT = 8_000
MAX_ITEMS_PER_CATEGORY = 50
MAX_ACTION_TEXT_LENGTH = 10_000

# Do not let generic page clicks perform consequential or deceptive actions.
_BLOCKED_CLICK_TERMS = re.compile(
    r"\b(?:ad|ads|advert|advertisement|sponsored|promoted|download|"
    r"install|buy|purchase|checkout|pay|payment|transfer|delete|remove|"
    r"unsubscribe|subscribe|submit|send|publish|post|sign|place order|"
    r"confirm order|accept offer|contract)\b",
    re.IGNORECASE,
)

_SENSITIVE_FIELD_TERMS = re.compile(
    r"password|passwd|passcode|otp|one.?time.?code|verification.?code|"
    r"security.?code|cvv|cvc|card.?number|credit.?card|debit.?card|"
    r"bank.?account|routing.?number|upi|payment|secret",
    re.IGNORECASE,
)

_ALLOWED_KEYS = {
    "TAB",
    "ESCAPE",
    "ARROWUP",
    "ARROWDOWN",
    "ARROWLEFT",
    "ARROWRIGHT",
    "HOME",
    "END",
    "PAGEUP",
    "PAGEDOWN",
    "ENTER",  # separately restricted to an identifiable search field
}

_playwright: Any | None = None
_context: BrowserContext | None = None
_page: Page | None = None
_browser_lock: asyncio.Lock | None = None
# Independent browser pages and locks for separate AIForge tasks.
_task_pages: dict[str, Page] = {}
_task_contexts: dict[str, BrowserContext] = {}
_task_context_closed: set[str] = set()
_TASK_PROFILE_ROOT = PROFILE_DIR / "tasks"

_task_locks: dict[str, asyncio.Lock] = {}

_context_guard_lock: asyncio.Lock | None = None
_context_closed = False


def _lock() -> asyncio.Lock:
    global _browser_lock
    if _browser_lock is None:
        _browser_lock = asyncio.Lock()
    return _browser_lock

def _task_key(task_id: str | None) -> str:
    key = str(task_id or "default").strip()

    if not key:
        key = "default"

    if len(key) > 160:
        raise ValueError("Task ID exceeds the 160-character limit.")

    return key


def _task_lock(task_id: str | None) -> asyncio.Lock:
    key = _task_key(task_id)

    lock = _task_locks.get(key)

    if lock is None:
        lock = asyncio.Lock()
        _task_locks[key] = lock

    return lock


def _context_guard() -> asyncio.Lock:
    global _context_guard_lock

    if _context_guard_lock is None:
        _context_guard_lock = asyncio.Lock()

    return _context_guard_lock


def _mark_context_closed(context: BrowserContext) -> None:
    """Mark only the matching default persistent context as stale."""
    global _context_closed
    if _context is context:
        _context_closed = True


def _mark_task_context_closed(task_id: str, context: BrowserContext) -> None:
    """Mark a task context closed without affecting other task contexts."""
    if _task_contexts.get(task_id) is context:
        _task_context_closed.add(task_id)


async def _ensure_playwright_manager() -> Any:
    """Start one Playwright driver shared by independent persistent contexts."""
    global _playwright
    if _playwright is None:
        _playwright = await async_playwright().start()
    return _playwright


def _task_profile_directory(task_id: str) -> Path:
    """Return a stable, non-identifying profile path for one task ID."""
    digest = hashlib.sha256(task_id.encode("utf-8")).hexdigest()
    return _TASK_PROFILE_ROOT / digest


async def _reset_default_context() -> None:
    """Close only the legacy/default browser context."""
    global _context, _page, _context_closed
    context = _context
    _context = None
    _page = None
    _context_closed = False
    if context is not None:
        try:
            await context.close()
        except Exception:
            pass


async def _reset_task_context(task_id: str) -> None:
    """Close and forget only one task's context and page handles."""
    context = _task_contexts.pop(task_id, None)
    _task_pages.pop(task_id, None)
    _task_context_closed.discard(task_id)
    if context is not None:
        try:
            await context.close()
        except Exception:
            pass


async def _reset_browser_state() -> None:
    """Close every managed context and stop the shared Playwright driver."""
    global _playwright, _context, _page, _context_closed

    contexts: list[BrowserContext] = []
    if _context is not None:
        contexts.append(_context)
    contexts.extend(_task_contexts.values())
    playwright = _playwright

    # Clear references before closing so close events cannot mark new contexts stale.
    _context = None
    _page = None
    _context_closed = False
    _task_contexts.clear()
    _task_pages.clear()
    _task_context_closed.clear()
    _playwright = None

    seen: set[int] = set()
    for context in contexts:
        if id(context) in seen:
            continue
        seen.add(id(context))
        try:
            await context.close()
        except Exception:
            pass

    if playwright is not None:
        try:
            await playwright.stop()
        except Exception:
            pass


async def _ensure_task_page(
    task_id: str | None = None,
) -> Page:
    """Return a page in a browser context dedicated to this task.

    The default/non-worker browser keeps PROFILE_DIR. Each explicit task ID
    gets its own persistent Chromium context and profile directory, so cookies,
    localStorage, sessionStorage and browser permissions are not shared between
    independent tasks. Reconnecting the same task reuses its profile.
    """
    global _page, _context, _context_closed
    key = _task_key(task_id)

    async with _context_guard():
        # Preserve the existing default browser behavior for non-task calls.
        if key == "default":
            if _context_closed:
                await _reset_default_context()
            if _page is not None:
                try:
                    if not _page.is_closed() and _context is not None:
                        return _page
                except PlaywrightError:
                    await _reset_default_context()
            return await _ensure_page()

        context = _task_contexts.get(key)
        if key in _task_context_closed:
            await _reset_task_context(key)
            context = None

        if context is not None:
            try:
                page = _task_pages.get(key)
                if page is not None and not page.is_closed():
                    return page
                open_pages = [candidate for candidate in context.pages if not candidate.is_closed()]
                page = open_pages[-1] if open_pages else await context.new_page()
                _task_pages[key] = page
                return page
            except PlaywrightError:
                await _reset_task_context(key)

        last_error: Exception | None = None
        for attempt in range(2):
            try:
                manager = await _ensure_playwright_manager()
                profile_dir = _task_profile_directory(key)
                profile_dir.mkdir(parents=True, exist_ok=True)
                context = await manager.chromium.launch_persistent_context(
                    user_data_dir=str(profile_dir),
                    headless=False,
                    viewport={"width": 1440, "height": 900},
                )
                _task_contexts[key] = context
                context.on(
                    "close",
                    lambda *_args, task_key=key, owned_context=context: (
                        _mark_task_context_closed(task_key, owned_context)
                    ),
                )
                open_pages = [candidate for candidate in context.pages if not candidate.is_closed()]
                page = open_pages[-1] if open_pages else await context.new_page()
                _task_pages[key] = page
                return page
            except Exception as exc:
                last_error = exc
                await _reset_task_context(key)
                if attempt == 1:
                    raise RuntimeError(
                        f"Could not create an isolated browser context for task '{key}': "
                        f"{type(exc).__name__}: {exc}"
                    ) from exc

        raise RuntimeError("AIForge task browser context could not be initialized.") from last_error


def resolve_website(target: str) -> str:
    """Resolve a known alias or a valid HTTP(S) URL; reject other schemes."""
    value = (target or "").strip()
    if not value:
        raise ValueError("Website target is empty.")

    if is_browser_application_name(value):
        raise ValueError(
            f"'{value}' is a desktop browser application, not a website. "
            "Use open_windows_application to launch the installed browser."
        )

    alias = SITE_ALIASES.get(value.casefold())
    if alias:
        return alias

    if not re.match(r"^[a-zA-Z][a-zA-Z0-9+.-]*://", value):
        if any(char.isspace() for char in value):
            raise ValueError(
                "Use a known website name or a domain such as example.com."
            )
        value = "https://" + value

    parsed = urlparse(value)
    if parsed.scheme.casefold() not in {"http", "https"}:
        raise ValueError("Only HTTP and HTTPS websites are allowed.")
    if not parsed.hostname or parsed.username or parsed.password:
        raise ValueError("The website URL is invalid or contains user credentials.")

    return value


async def _ensure_page() -> Page:
    """Start or recover the legacy/default persistent browser context."""
    global _playwright, _context, _page, _context_closed

    if _context is not None and not _context_closed:
        try:
            if _page is not None and not _page.is_closed():
                return _page
            open_pages = [page for page in _context.pages if not page.is_closed()]
            _page = open_pages[-1] if open_pages else await _context.new_page()
            return _page
        except PlaywrightError:
            _context_closed = True

    if _context is not None or _context_closed:
        await _reset_default_context()

    manager = await _ensure_playwright_manager()
    PROFILE_DIR.mkdir(parents=True, exist_ok=True)
    try:
        context = await manager.chromium.launch_persistent_context(
            user_data_dir=str(PROFILE_DIR),
            headless=False,
            viewport={"width": 1440, "height": 900},
        )
        _context = context
        _context_closed = False
        context.on("close", lambda *_args, owned_context=context: _mark_context_closed(owned_context))
        open_pages = [page for page in context.pages if not page.is_closed()]
        _page = open_pages[0] if open_pages else await context.new_page()
        return _page
    except Exception:
        await _reset_default_context()
        raise


async def _captcha_detected(page: Page) -> bool:
    """Detect common CAPTCHA/human-verification indicators without interacting."""
    try:
        signals = await page.evaluate(
            """() => {
                const body = (document.body?.innerText || '').slice(0, 12000).toLowerCase();
                const frames = Array.from(document.querySelectorAll('iframe')).map((el) =>
                    ((el.getAttribute('title') || '') + ' ' + (el.getAttribute('src') || '')).toLowerCase()
                );
                const textSignals = [
                    'verify you are human', 'prove you are human',
                    'i am not a robot', 'checking your browser',
                    'security challenge', 'complete the captcha',
                    'enter the captcha', 'human verification'
                ];
                const frameSignals = ['captcha', 'recaptcha', 'hcaptcha', 'challenge-platform'];
                return textSignals.some((s) => body.includes(s)) ||
                    frames.some((s) => frameSignals.some((needle) => s.includes(needle)));
            }"""
        )
        return bool(signals)
    except Exception as exc:
        raise RuntimeError(
            "CAPTCHA detection could not be verified."
        ) from exc


async def _page_summary(page: Page) -> dict[str, Any]:
    captcha = await _captcha_detected(page)
    try:
        title = await page.title()
    except Exception:
        title = ""

    return {
        "url": page.url,
        "title": title,
        "captcha_detected": captcha,
        "status": "waiting_user" if captcha else "ready",
        "message": (
            "A human-verification challenge was detected. Complete it in the browser; "
            "AIForge will not solve or bypass it."
            if captcha
            else "Browser page is ready."
        ),
    }


async def open_website(
    target: str,
    task_id: str | None = None
) -> dict[str, Any]:
    """Open a user-requested website in AIForge's persistent Chromium profile."""
    target_clean = (target or "").strip()
    if is_browser_application_name(target_clean):
        return {
            "ok": False,
            "status": "browser_is_not_website",
            "message": (
                f"The request names a browser application ('{target_clean}'), not a website. "
                "Open the browser application instead with open_windows_application."
            ),
        }
    try:
        url = resolve_website(target)
        async with _task_lock(task_id):
            page = await _ensure_task_page(task_id)
            await page.goto(
                url,
                wait_until="domcontentloaded",
                timeout=30_000,
            )
            summary = await _page_summary(page)
            return {
                "ok": True,
                "status": summary["status"],
                "message": summary["message"],
                "data": summary,
            }
    except Exception as exc:
        return {
            "ok": False,
            "status": "browser_open_failed",
            "message": f"Could not open the website: {type(exc).__name__}: {exc}",
        }


async def inspect_page(
    task_id: str | None = None
) -> dict[str, Any]:
    """Return visible page text and visible controls without clicking anything."""
    try:
        async with _task_lock(task_id):
            page = await _ensure_task_page(task_id)
            captcha = await _captcha_detected(page)

            page_data = await page.evaluate(
                """() => {
                    const visible = (el) => {
                        const style = window.getComputedStyle(el);
                        const rect = el.getBoundingClientRect();
                        return style.visibility !== 'hidden' && style.display !== 'none' &&
                            rect.width > 0 && rect.height > 0;
                    };
                    const clean = (value) => (value || '').replace(/\\s+/g, ' ').trim();
                    const buttons = Array.from(document.querySelectorAll(
                        'button, [role="button"], input[type="button"], input[type="submit"]'
                    )).filter(visible).map((el) => clean(el.innerText || el.value || el.getAttribute('aria-label')))
                     .filter(Boolean).slice(0, 50);
                    const links = Array.from(document.querySelectorAll('a[href]')).filter(visible).map((el) => ({
                        text: clean(el.innerText || el.getAttribute('aria-label')),
                        href: el.href
                    })).filter((item) => item.text || item.href).slice(0, 50);
                    const inputs = Array.from(document.querySelectorAll(
                        'input, textarea, [contenteditable="true"]'
                    )).filter(visible).map((el, index) => ({
                        index,
                        tag: el.tagName,
                        type: el.getAttribute('type') || '',
                        placeholder: el.getAttribute('placeholder') || '',
                        aria_label: el.getAttribute('aria-label') || '',
                        name: el.getAttribute('name') || '',
                        label: Array.from(el.labels || []).map((label) => clean(label.innerText)).join(' ')
                    })).slice(0, 50);
                    return {
                        visible_text: clean(document.body?.innerText).slice(0, 8000),
                        buttons,
                        links,
                        inputs
                    };
                }"""
            )
            summary = await _page_summary(page)
            return {
                "ok": True,
                "status": summary["status"],
                "message": summary["message"],
                "data": {**summary, **page_data},
            }
    except Exception as exc:
        return {
            "ok": False,
            "status": "browser_inspection_failed",
            "message": f"Could not inspect the browser page: {type(exc).__name__}: {exc}",
        }


def _is_visible_field_metadata(item: dict[str, Any], target: str) -> bool:
    wanted = target.strip().casefold()
    values = [
        item.get("placeholder", ""),
        item.get("aria_label", ""),
        item.get("name", ""),
        item.get("label", ""),
    ]
    return any(str(value).strip().casefold() == wanted for value in values if value)


async def _type_into_field(page: Page, target: str, text: str) -> dict[str, Any]:
    if not target:
        return {"ok": False, "status": "missing_field", "message": "Input field label is empty."}
    if not text:
        return {"ok": False, "status": "empty_text", "message": "Text to enter is empty."}
    if len(text) > MAX_ACTION_TEXT_LENGTH:
        return {"ok": False, "status": "text_too_long", "message": "Text exceeds the 10,000-character limit."}

    fields = await page.locator(
        'input, textarea, [contenteditable="true"]'
    ).evaluate_all(
        """elements => elements.map((el, index) => {
            const rect = el.getBoundingClientRect();
            const style = window.getComputedStyle(el);
            const labels = Array.from(el.labels || []).map((label) => (label.innerText || '').trim());
            return {
                index,
                type: (el.getAttribute('type') || '').toLowerCase(),
                placeholder: el.getAttribute('placeholder') || '',
                aria_label: el.getAttribute('aria-label') || '',
                name: el.getAttribute('name') || '',
                label: labels.join(' '),
                visible: style.visibility !== 'hidden' && style.display !== 'none' && rect.width > 0 && rect.height > 0,
                disabled: !!el.disabled || el.getAttribute('aria-disabled') === 'true'
            };
        })"""
    )

    matches = [
        item for item in fields
        if item.get("visible") and not item.get("disabled")
        and _is_visible_field_metadata(item, target)
    ]
    if not matches:
        return {"ok": False, "status": "field_not_found", "message": f"Could not find a visible input named '{target}'."}
    if len(matches) != 1:
        return {"ok": False, "status": "ambiguous_field", "message": f"More than one visible input matches '{target}'. Specify a more precise field label."}

    selected = matches[0]
    field_identity = " ".join(str(selected.get(key, "")) for key in ("type", "name", "placeholder", "aria_label", "label"))
    if selected.get("type") == "password" or _SENSITIVE_FIELD_TERMS.search(field_identity):
        return {"ok": False, "status": "sensitive_field_blocked", "message": "Typing into password, verification, payment, or other sensitive fields is blocked."}

    locator = page.locator('input, textarea, [contenteditable="true"]').nth(int(selected["index"]))
    await locator.fill(text, timeout=10_000)
    return {
        "ok": True,
        "status": "text_entered",
        "message": f"Entered text into '{target}'.",
        "data": {"field": target, "character_count": len(text)},
    }


async def _click_visible_control(page: Page, target: str) -> dict[str, Any]:
    if not target:
        return {"ok": False, "status": "missing_click_target", "message": "Click target is empty."}
    if _BLOCKED_CLICK_TERMS.search(target):
        return {"ok": False, "status": "sensitive_click_blocked", "message": "This generic browser tool cannot click ads, downloads, purchases, submissions, messages, or destructive controls."}
    if await _captcha_detected(page):
        return {"ok": False, "status": "captcha_waiting_user", "message": "A human-verification challenge is present. Complete it manually before continuing."}

    candidates = [
        page.get_by_role("button", name=target, exact=True),
        page.get_by_role("link", name=target, exact=True),
    ]
    for locator in candidates:
        count = await locator.count()
        visible = []
        for index in range(count):
            candidate = locator.nth(index)
            if await candidate.is_visible():
                visible.append(candidate)
        if len(visible) > 1:
            return {"ok": False, "status": "ambiguous_click_target", "message": f"Multiple visible controls match '{target}'. Specify a more precise target."}
        if len(visible) == 1:
            await visible[0].click(timeout=10_000)
            return {"ok": True, "status": "clicked", "message": f"Clicked '{target}'.", "data": {"target": target}}

    return {"ok": False, "status": "click_target_not_found", "message": f"Could not find a unique visible button or link named '{target}'."}


async def _press_key(page: Page, target: str) -> dict[str, Any]:
    key = (target or "").strip().upper()
    aliases = {"ESC": "ESCAPE", "UP": "ARROWUP", "DOWN": "ARROWDOWN", "LEFT": "ARROWLEFT", "RIGHT": "ARROWRIGHT"}
    key = aliases.get(key, key)
    if key not in _ALLOWED_KEYS:
        return {"ok": False, "status": "key_blocked", "message": "This key is not allowed by the guarded browser keyboard tool."}

    if key == "ENTER":
        focused = await page.evaluate(
            """() => {
                const el = document.activeElement;
                if (!el) return null;
                return {
                    tag: el.tagName,
                    type: (el.getAttribute('type') || '').toLowerCase(),
                    role: (el.getAttribute('role') || '').toLowerCase(),
                    name: el.getAttribute('name') || '',
                    placeholder: el.getAttribute('placeholder') || '',
                    aria: el.getAttribute('aria-label') || ''
                };
            }"""
        )
        if not focused or not (
            focused.get("type") == "search"
            or focused.get("role") == "searchbox"
            or any("search" in str(focused.get(key, "")).casefold() for key in ("name", "placeholder", "aria"))
        ):
            return {"ok": False, "status": "enter_blocked", "message": "Enter is allowed only in a clearly identified search field; it is blocked for generic form submissions and message sending."}

    playwright_key_names = {
        "TAB": "Tab",
        "ESCAPE": "Escape",
        "ARROWUP": "ArrowUp",
        "ARROWDOWN": "ArrowDown",
        "ARROWLEFT": "ArrowLeft",
        "ARROWRIGHT": "ArrowRight",
        "HOME": "Home",
        "END": "End",
        "PAGEUP": "PageUp",
        "PAGEDOWN": "PageDown",
        "ENTER": "Enter",
    }
    await page.keyboard.press(playwright_key_names[key])
    return {"ok": True, "status": "key_pressed", "message": f"Pressed {key}.", "data": {"key": key}}


async def perform_action(
    action: str,
    target: str = "",
    text: str = "",
    task_id: str | None = None,
) -> dict[str, Any]:
    """Perform one guarded action: navigate, click, type, or press."""
    action = (action or "").strip().casefold()
    target = (target or "").strip()
    text = text or ""

    if action not in {"navigate", "click", "type", "press"}:
        return {"ok": False, "status": "unsupported_action", "message": "Supported actions are navigate, click, type, and press."}

    try:
        async with _task_lock(task_id):
            page = await _ensure_task_page(task_id)

            if action == "navigate":
                url = resolve_website(target)
                await page.goto(url, wait_until="domcontentloaded", timeout=30_000)
                summary = await _page_summary(page)
                return {"ok": True, "status": summary["status"], "message": summary["message"], "data": summary}

            if await _captcha_detected(page):
                return {"ok": False, "status": "captcha_waiting_user", "message": "A human-verification challenge is present. Complete it manually before continuing."}

            if action == "click":
                return await _click_visible_control(page, target)
            if action == "type":
                return await _type_into_field(page, target, text)
            return await _press_key(page, target)

    except Exception as exc:
        return {"ok": False, "status": "browser_action_failed", "message": f"Browser action failed: {type(exc).__name__}: {exc}"}


async def close_task_browser(task_id: str) -> None:
    """Close only one task's isolated Chromium context; leave other tasks running."""
    key = _task_key(task_id)
    if key == "default":
        raise ValueError("The default browser must be closed with close_browser().")
    async with _task_lock(key):
        async with _context_guard():
            await _reset_task_context(key)


async def close_browser() -> None:
    """Close the default and all task-isolated browsers cleanly.

    Per-task profile directories remain on disk so a resumed task can reuse
    its own storage. No task profile is shared with another task.
    """
    async with _context_guard():
        await _reset_browser_state()
