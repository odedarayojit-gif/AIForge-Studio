"""Platform-independent communication controls for AIForge Voice V2.

This module operates on the persistent Playwright page managed by
playwright_browser.py. It uses semantic DOM metadata rather than hard-coded
platform selectors, so it can inspect many web-based messaging interfaces.

Safety model:
- It never logs message contents.
- It only operates on the currently open conversation; it does not guess or
  search for recipients.
- Sending requires an explicit send instruction in the latest transcript,
  the exact recipient to be visible as a conversation heading, exactly one
  identifiable message composer, and exactly one visible Send control.
- CAPTCHA/MFA challenges are handed to the user; they are never solved or
  bypassed.
- It does not click ads, sponsored content, downloads, payment controls,
  invitations, publishing controls, or destructive controls.

This is a generic web adapter, not a guarantee that every website exposes its
chat UI through accessible DOM semantics. Unsupported or ambiguous pages fail
closed and can receive a dedicated adapter later.
"""
from __future__ import annotations

import hashlib
import json
import os
import re
import unicodedata
from typing import Any
from urllib.parse import urlparse

# These shared helpers intentionally use the same managed browser context and
# lock as playwright_browser.py. Do not launch a second Chromium instance here.
from playwright_browser import (
    _captcha_detected,
    _ensure_page,
    _lock,
)

MAX_MESSAGE_LENGTH = 8_000
MAX_READ_LENGTH = 5_000

_SEND_INTENT_PATTERNS = (
    r"\bsend\b",
    r"\bsend\s+(?:it|this|the\s+message)\b",
    r"\bmessage\s+(?:bhej|bhejo|bhej\s+do)\b",
    r"\bhej\s+do\b",
    r"\bhej\b",
    r"\bsend\s+karo\b",
    r"\bsend\s+kar\s+do\b",
    r"\bdm\s+(?:bhej|bhejo|send)\b",
    r"\breply\s+(?:send|bhej|bhejo)\b",
    r"भेजो|भेज\s+दो|मैसेज\s+भेज|संदेश\s+भेज",
)

_NEGATIVE_SEND_PATTERNS = (
    r"\bdon't\s+send\b",
    r"\bdo\s+not\s+send\b",
    r"\bmat\s+bhej\b",
    r"\bmat\s+bhejo\b",
    r"\bmessage\s+mat\s+bhej\b",
    r"\bnot\s+send\b",
    r"\bdraft\s+only\b",
    r"\bsend\s+mat\b",
    r"मत\s+भेज|नहीं\s+भेज",
)

_SENSITIVE_FIELD = re.compile(
    r"password|passwd|passcode|otp|one.?time.?code|verification.?code|"
    r"security.?code|cvv|cvc|card.?number|credit.?card|debit.?card|"
    r"bank.?account|routing.?number|upi|payment|secret|recovery.?code",
    re.IGNORECASE,
)

_SEARCH_FIELD = re.compile(r"search|find|filter", re.IGNORECASE)
_COMPOSER_HINT = re.compile(
    r"message|chat|reply|write|type\s+(?:a\s+)?message|send\s+(?:a\s+)?message",
    re.IGNORECASE,
)
_BLOCKED_CONTROL = re.compile(
    r"advert|sponsored|promoted|download|install|purchase|checkout|pay|"
    r"payment|transfer|delete|remove|unsubscribe|publish|post|invite|"
    r"accept\s+offer|contract|place\s+order|confirm\s+order",
    re.IGNORECASE,
)


async def _page_and_guard() -> tuple[Any | None, dict[str, Any] | None]:
    """Return the shared Playwright page unless CAPTCHA is present."""
    page = await _ensure_page()
    if await _captcha_detected(page):
        return None, {
            "ok": False,
            "status": "waiting_user",
            "message": (
                "A CAPTCHA or human-verification challenge is present. "
                "Complete it manually in the browser before communication continues."
            ),
            "data": {"url": page.url, "captcha_detected": True},
        }
    return page, None


def _normalize(value: str) -> str:
    # Keep Unicode letters and combining marks so Hindi/other scripts work.
    chars = []
    for char in (value or "").casefold():
        category = unicodedata.category(char)
        chars.append(char if char.isalnum() or category.startswith("M") else " ")
    return " ".join("".join(chars).split())


def _platform_from_url(url: str) -> str:
    host = (urlparse(url).hostname or "").casefold()
    if host == "linkedin.com" or host.endswith(".linkedin.com"):
        return "linkedin"
    if host == "upwork.com" or host.endswith(".upwork.com"):
        return "upwork"
    if host == "instagram.com" or host.endswith(".instagram.com"):
        return "instagram"
    if host == "whatsapp.com" or host.endswith(".whatsapp.com"):
        return "whatsapp"
    if host == "facebook.com" or host.endswith(".facebook.com") or host == "messenger.com" or host.endswith(".messenger.com"):
        return "meta_messaging"
    return "generic_web"


def _has_explicit_send_intent(transcript: str) -> bool:
    text = " ".join((transcript or "").casefold().split())
    if not text or any(re.search(pattern, text) for pattern in _NEGATIVE_SEND_PATTERNS):
        return False
    return any(re.search(pattern, text) for pattern in _SEND_INTENT_PATTERNS)


def _spoken_value_matches(transcript: str, value: str) -> bool:
    spoken = _normalize(transcript)
    wanted = _normalize(value)
    if not spoken or not wanted:
        return False
    return re.search(r"(?<!\w)" + re.escape(wanted) + r"(?!\w)", spoken) is not None


async def _inspect_dom(page: Any) -> dict[str, Any]:
    """Collect bounded, visible semantic metadata from the current page."""
    return await page.evaluate(
        """() => {
            const clean = (v) => (v || '').replace(/\\s+/g, ' ').trim();
            const visible = (el) => {
                const s = getComputedStyle(el);
                const r = el.getBoundingClientRect();
                return s.display !== 'none' && s.visibility !== 'hidden' &&
                    Number(s.opacity || 1) > 0 && r.width > 0 && r.height > 0;
            };
            const label = (el) => clean([
                el.innerText, el.value, el.getAttribute('aria-label'),
                el.getAttribute('title'), el.getAttribute('data-placeholder')
            ].filter(Boolean).join(' '));
            const headings = Array.from(document.querySelectorAll(
                'h1,h2,h3,h4,h5,h6,[role="heading"]'
            )).filter(visible).map(el => clean(el.innerText || el.getAttribute('aria-label')))
              .filter(Boolean).slice(0, 40);
            const editables = Array.from(document.querySelectorAll(
                'textarea,input:not([type]),input[type="text"],input[type="search"],[contenteditable="true"],[role="textbox"]'
            )).map((el, index) => {
                const labels = Array.from(el.labels || []).map(x => clean(x.innerText)).filter(Boolean);
                return {
                    index,
                    visible: visible(el),
                    tag: el.tagName.toLowerCase(),
                    type: (el.getAttribute('type') || '').toLowerCase(),
                    role: (el.getAttribute('role') || '').toLowerCase(),
                    placeholder: el.getAttribute('placeholder') || el.getAttribute('data-placeholder') || '',
                    aria_label: el.getAttribute('aria-label') || '',
                    name: el.getAttribute('name') || '',
                    labels,
                    contenteditable: el.getAttribute('contenteditable') || '',
                    disabled: !!el.disabled || el.getAttribute('aria-disabled') === 'true'
                };
            }).filter(x => x.visible).slice(0, 40);
            const buttons = Array.from(document.querySelectorAll(
                'button,[role="button"],input[type="submit"]'
            )).map((el, index) => ({
                index,
                visible: visible(el),
                text: label(el),
                disabled: !!el.disabled || el.getAttribute('aria-disabled') === 'true'
            })).filter(x => x.visible && x.text).slice(0, 80);
            const body = clean(document.body?.innerText || '');
            return {
                title: document.title || '',
                url: location.href,
                visible_text: body.slice(0, 5000),
                headings,
                editables,
                buttons
            };
        }"""
    )


def _recipient_matches(headings: list[str], recipient: str) -> list[str]:
    wanted = _normalize(recipient)
    if not wanted:
        return []
    matches = []
    for heading in headings:
        candidate = _normalize(heading)
        # Exact normalized heading only: no fuzzy match and no substring match.
        if candidate == wanted:
            matches.append(heading)
    return matches


def _choose_composer(editables: list[dict[str, Any]]) -> tuple[dict[str, Any] | None, str | None]:
    candidates = []
    for item in editables:
        if item.get("disabled"):
            continue
        identity = " ".join(str(item.get(key, "")) for key in ("type", "role", "placeholder", "aria_label", "name"))
        identity += " " + " ".join(item.get("labels") or [])
        if item.get("type") == "password" or _SENSITIVE_FIELD.search(identity):
            continue
        if _SEARCH_FIELD.search(identity):
            continue
        candidates.append((item, bool(_COMPOSER_HINT.search(identity))))

    hinted = [item for item, is_hinted in candidates if is_hinted]
    if len(hinted) == 1:
        return hinted[0], None
    if len(hinted) > 1:
        return None, "Multiple message-like input fields are visible. The composer is ambiguous."
    if len(candidates) == 1:
        return candidates[0][0], None
    if not candidates:
        return None, "No visible non-sensitive message composer was found."
    return None, "Multiple editable fields are visible and none is clearly a message composer."


async def inspect_conversation() -> dict[str, Any]:
    """Inspect current web page and identify possible chat/composer semantics."""
    try:
        async with _lock():
            page, blocked = await _page_and_guard()
            if blocked:
                return blocked
            data = await _inspect_dom(page)
            composer, composer_error = _choose_composer(data.get("editables", []))
            return {
                "ok": True,
                "status": "conversation_inspected",
                "message": "Current page inspected. Recipient and composer are not assumed; verify the returned evidence.",
                "data": {
                    "platform": _platform_from_url(data.get("url", "")),
                    "url": data.get("url", ""),
                    "title": data.get("title", ""),
                    "captcha_detected": False,
                    "headings": data.get("headings", []),
                    "composer_candidate": composer,
                    "composer_status": "unique_candidate" if composer else "not_identified",
                    "composer_message": composer_error,
                    "buttons": data.get("buttons", [])[:40],
                    "visible_text": data.get("visible_text", "")[:MAX_READ_LENGTH],
                },
            }
    except Exception as exc:
        return {
            "ok": False,
            "status": "communication_inspection_failed",
            "message": f"Could not inspect current communication page: {type(exc).__name__}: {exc}",
        }


async def read_visible_messages(max_chars: int = MAX_READ_LENGTH) -> dict[str, Any]:
    """Return bounded visible page text; it does not claim every line is a message."""
    if not isinstance(max_chars, int) or not 200 <= max_chars <= MAX_READ_LENGTH:
        return {"ok": False, "status": "invalid_limit", "message": "max_chars must be between 200 and 5000."}
    inspected = await inspect_conversation()
    if not inspected.get("ok"):
        return inspected
    data = inspected.get("data", {})
    return {
        "ok": True,
        "status": "visible_text_read",
        "message": "Read visible page text. This may include navigation or profile text, not only chat messages.",
        "data": {
            "platform": data.get("platform"),
            "url": data.get("url"),
            "title": data.get("title"),
            "visible_text": str(data.get("visible_text", ""))[:max_chars],
        },
    }


async def prepare_message(
    recipient: str,
    message: str,
) -> dict[str, Any]:
    """Fill a unique composer for an exactly verified current conversation; do not send."""
    recipient = (recipient or "").strip()
    message = message or ""
    if not recipient:
        return {"ok": False, "status": "missing_recipient", "message": "Recipient name is required."}
    if not message.strip():
        return {"ok": False, "status": "empty_message", "message": "Message text is required."}
    if len(message) > MAX_MESSAGE_LENGTH:
        return {"ok": False, "status": "message_too_long", "message": f"Message exceeds {MAX_MESSAGE_LENGTH} characters."}

    try:
        async with _lock():
            page, blocked = await _page_and_guard()
            if blocked:
                return blocked
            data = await _inspect_dom(page)
            matches = _recipient_matches(data.get("headings", []), recipient)
            if len(matches) == 0:
                return {
                    "ok": False,
                    "status": "recipient_not_verified",
                    "message": f"No exact visible conversation heading matched '{recipient}'. Open the correct conversation and retry.",
                    "data": {"platform": _platform_from_url(page.url), "headings": data.get("headings", [])},
                }
            if len(matches) > 1:
                return {"ok": False, "status": "ambiguous_recipient", "message": "Multiple exact recipient headings were found. No message was entered."}

            composer, error = _choose_composer(data.get("editables", []))
            if not composer:
                return {"ok": False, "status": "composer_not_verified", "message": error or "Message composer could not be identified."}

            selector = 'textarea,input:not([type]),input[type="text"],input[type="search"],[contenteditable="true"],[role="textbox"]'
            locator = page.locator(selector).nth(int(composer["index"]))
            await locator.fill(message, timeout=10_000)
            return {
                "ok": True,
                "status": "draft_prepared",
                "message": f"Draft prepared in the verified conversation with {recipient}. It has not been sent.",
                "data": {
                    "platform": _platform_from_url(page.url),
                    "recipient": recipient,
                    "url": page.url,
                    "character_count": len(message),
                    "sent": False,
                },
            }
    except Exception as exc:
        return {"ok": False, "status": "draft_prepare_failed", "message": f"Could not prepare message: {type(exc).__name__}: {exc}"}


def compute_canonical_payload_hash(payload: dict[str, Any]) -> str:
    """Compute canonical SHA-256 hex digest matching backend ApprovalGateService."""
    canonical = json.dumps(payload or {}, sort_keys=True, separators=(",", ":"), ensure_ascii=False)
    return hashlib.sha256(canonical.encode("utf-8")).hexdigest()


def _finalize_approval(
    approval_context: dict[str, Any] | None,
    require_backend_approval: bool,
    outcome: str,
    detail: str,
) -> None:
    if not (require_backend_approval and isinstance(approval_context, dict)):
        return
    try:
        approval_context["task_store"].complete_approved_execution(
            str(approval_context["task_id"]),
            str(approval_context["approval_id"]),
            worker_id=str(approval_context["worker_id"]),
            outcome=outcome,
            detail=detail,
        )
    except Exception:
        pass


async def send_message(
    recipient: str,
    message: str,
    transcript: str,
    *,
    approval_context: dict[str, Any] | None = None,
) -> dict[str, Any]:
    """Send only with clear spoken authorization (or backend-verified approval) and verified DOM."""
    recipient = (recipient or "").strip()
    message = message or ""
    require_backend_approval = (
        approval_context is not None
        or os.environ.get("AIFORGE_WORKER_MODE", "").strip() == "1"
        or os.environ.get("AIFORGE_REQUIRE_BACKEND_APPROVAL", "").strip() == "1"
    )

    if require_backend_approval:
        if not isinstance(approval_context, dict):
            return {"ok": False, "status": "missing_approval", "message": "Backend approval context is required before sending external messages."}
        task_store = approval_context.get("task_store")
        task_id = str(approval_context.get("task_id") or "").strip()
        approval_id = str(approval_context.get("approval_id") or "").strip()
        worker_id = str(approval_context.get("worker_id") or "").strip()
        if task_store is None or not task_id or not approval_id or not worker_id:
            return {"ok": False, "status": "missing_approval", "message": "Incomplete backend approval context; message was not sent."}
        payload_hash = compute_canonical_payload_hash({"message": message, "recipient": recipient})
        auth = task_store.begin_approved_execution(
            task_id,
            approval_id,
            worker_id=worker_id,
            payload_hash=payload_hash,
        )
        if not isinstance(auth, dict) or not auth.get("ok"):
            return {
                "ok": False,
                "status": str((auth or {}).get("status") or "approval_rejected"),
                "message": str((auth or {}).get("message") or "Backend approval gate rejected external send."),
            }
    else:
        if not _has_explicit_send_intent(transcript):
            return {"ok": False, "status": "explicit_send_intent_required", "message": "The latest recognized speech does not clearly authorize sending. The message was not sent."}
        if not _spoken_value_matches(transcript, recipient):
            return {"ok": False, "status": "recipient_not_in_transcript", "message": "The recipient was not clearly present in the latest recognized speech. The message was not sent."}
        if not _spoken_value_matches(transcript, message):
            return {"ok": False, "status": "message_not_in_transcript", "message": "The exact message text was not clearly present in the latest recognized speech. Ask the user to repeat or confirm the exact message."}

    prepared = await prepare_message(recipient, message)
    if not prepared.get("ok"):
        if require_backend_approval and isinstance(approval_context, dict):
            approval_context["task_store"].complete_approved_execution(
                str(approval_context["task_id"]),
                str(approval_context["approval_id"]),
                worker_id=str(approval_context["worker_id"]),
                outcome="FAILED",
                detail=str(prepared.get("status") or "prepare_failed"),
            )
        return prepared

    click_dispatched = False
    try:
        async with _lock():
            page, blocked = await _page_and_guard()
            if blocked:
                _finalize_approval(approval_context, require_backend_approval, "FAILED", str(blocked.get("status") or "blocked"))
                return blocked
            data = await _inspect_dom(page)
            matches = _recipient_matches(data.get("headings", []), recipient)
            if len(matches) != 1:
                _finalize_approval(approval_context, require_backend_approval, "FAILED", "recipient_changed")
                return {"ok": False, "status": "recipient_changed", "message": "The active conversation changed after drafting. Nothing was sent."}

            composer, error = _choose_composer(data.get("editables", []))
            if not composer:
                _finalize_approval(approval_context, require_backend_approval, "FAILED", "composer_changed")
                return {"ok": False, "status": "composer_changed", "message": error or "The message composer is no longer identifiable."}

            selector = 'textarea,input:not([type]),input[type="text"],input[type="search"],[contenteditable="true"],[role="textbox"]'
            locator = page.locator(selector).nth(int(composer["index"]))
            try:
                current_value = await locator.input_value(timeout=2_000)
            except Exception:
                current_value = await locator.inner_text(timeout=2_000)
            if current_value != message:
                _finalize_approval(approval_context, require_backend_approval, "FAILED", "draft_changed")
                return {"ok": False, "status": "draft_changed", "message": "The composer contents differ from the requested message. Nothing was sent."}

            buttons = data.get("buttons", [])
            candidates = []
            for item in buttons:
                label = _normalize(str(item.get("text", "")))
                if not item.get("disabled") and label in {"send", "send message"}:
                    candidates.append(item)
            if len(candidates) != 1:
                _finalize_approval(approval_context, require_backend_approval, "FAILED", "send_control_not_verified")
                return {
                    "ok": False,
                    "status": "send_control_not_verified",
                    "message": "Could not identify exactly one enabled Send control. The draft remains unsent.",
                    "data": {"matching_send_controls": len(candidates)},
                }

            button_index = int(candidates[0]["index"])
            send_locator = page.locator('button,[role="button"],input[type="submit"]').nth(button_index)
            if await send_locator.is_disabled():
                _finalize_approval(approval_context, require_backend_approval, "FAILED", "send_control_disabled")
                return {"ok": False, "status": "send_control_disabled", "message": "The Send control is disabled. The draft remains unsent."}

            click_dispatched = True
            await send_locator.click(timeout=10_000)
            await page.wait_for_timeout(700)

            # Verify UI acknowledgement without storing or logging message text.
            after = await _inspect_dom(page)
            visible = _normalize(after.get("visible_text", ""))
            message_visible = _normalize(message) in visible
            try:
                remaining_value = await locator.input_value(timeout=1_500)
            except Exception:
                try:
                    remaining_value = await locator.inner_text(timeout=1_500)
                except Exception:
                    remaining_value = ""
            composer_cleared = not str(remaining_value).strip()

            if message_visible and composer_cleared:
                if require_backend_approval and isinstance(approval_context, dict):
                    approval_context["task_store"].complete_approved_execution(
                        str(approval_context["task_id"]),
                        str(approval_context["approval_id"]),
                        worker_id=str(approval_context["worker_id"]),
                        outcome="EXECUTED",
                        detail="sent_visible",
                    )
                return {
                    "ok": True,
                    "status": "sent_visible",
                    "message": "The message appears in the visible conversation and the composer is cleared. This confirms UI visibility, not recipient delivery/read status.",
                    "data": {
                        "platform": _platform_from_url(page.url),
                        "recipient": recipient,
                        "url": page.url,
                        "character_count": len(message),
                        "sent": True,
                        "delivery_confirmed": False,
                    },
                }

            if require_backend_approval and isinstance(approval_context, dict):
                approval_context["task_store"].complete_approved_execution(
                    str(approval_context["task_id"]),
                    str(approval_context["approval_id"]),
                    worker_id=str(approval_context["worker_id"]),
                    outcome="OUTCOME_UNKNOWN",
                    detail="send_unverified",
                )
            return {
                "ok": False,
                "status": "send_unverified",
                "message": "The Send control was clicked, but the outgoing message could not be reliably verified. Do not retry automatically; inspect the conversation first to avoid sending a duplicate.",
                "data": {
                    "platform": _platform_from_url(page.url),
                    "recipient": recipient,
                    "url": page.url,
                    "composer_cleared": composer_cleared,
                    "message_visible": message_visible,
                    "sent": "unknown",
                },
            }
    except Exception as exc:
        _finalize_approval(
            approval_context,
            require_backend_approval,
            "OUTCOME_UNKNOWN" if click_dispatched else "FAILED",
            type(exc).__name__,
        )
        return {"ok": False, "status": "send_failed", "message": f"Message sending failed: {type(exc).__name__}. Inspect the conversation before retrying to avoid duplicates."}


