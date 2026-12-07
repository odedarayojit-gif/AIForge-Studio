from __future__ import annotations

import re
import urllib.parse
from dataclasses import dataclass, field
from typing import Any, Callable


DEFAULT_MAX_SCROLLS_PER_PAGE = 8
DEFAULT_MAX_NO_MOVE_SCROLLS = 2
DEFAULT_MAX_PAGES = 5
DEFAULT_TARGET_PROJECT_COUNT = 5

_NEXT_LABEL_PATTERN = re.compile(
    r"^(next|next\s*page|go\s*to\s*next\s*page|›|»|>)$",
    re.IGNORECASE,
)
_PAGE_NUMBER_PATTERN = re.compile(r"^\d{1,4}$")


def parse_page_number_from_url(url: str) -> int | None:
    raw = str(url or "").strip()
    if not raw:
        return None
    try:
        parsed = urllib.parse.urlparse(raw)
        qs = urllib.parse.parse_qs(parsed.query)
        for key in ("page", "p", "pg"):
            if key in qs and qs[key]:
                val = str(qs[key][0]).strip()
                if val.isdigit() and int(val) > 0:
                    return int(val)
        path_match = re.search(r"/page/(\d{1,4})(?:/|$)", parsed.path, re.IGNORECASE)
        if path_match:
            return int(path_match.group(1))
    except Exception:
        return None
    return None


def _is_element_disabled(el: dict[str, Any]) -> bool:
    if el.get("disabled") is True:
        return True
    aria_disabled = str(el.get("ariaDisabled") or "").strip().lower()
    return aria_disabled == "true"


def _is_pagination_candidate(el: dict[str, Any]) -> bool:
    if el.get("inPagination") is True or el.get("category") == "pagination":
        return True
    rel = str(el.get("rel") or "").strip().lower()
    if rel in {"next", "prev", "previous"}:
        return True
    if str(el.get("ariaCurrent") or "").strip():
        return True
    href = str(el.get("href") or "").strip()
    if href and parse_page_number_from_url(href) is not None:
        return True
    label = str(el.get("label") or "").strip()
    if _NEXT_LABEL_PATTERN.match(label):
        return True
    return False


def discover_pagination_controls(
    elements: list[dict[str, Any]] | None,
    *,
    current_url: str = "",
) -> dict[str, Any]:
    """Identify semantic pagination controls (role, label, href, current-page) without guessing selectors/coords."""
    candidates = [
        el for el in (elements or [])
        if isinstance(el, dict) and _is_pagination_candidate(el)
    ]

    current_page = parse_page_number_from_url(current_url)
    page_controls: list[dict[str, Any]] = []
    explicit_next: list[dict[str, Any]] = []

    for el in candidates:
        label = str(el.get("label") or "").strip()
        href = str(el.get("href") or "").strip()
        rel = str(el.get("rel") or "").strip().lower()
        aria_current = str(el.get("ariaCurrent") or "").strip().lower()
        disabled = _is_element_disabled(el)
        is_current = aria_current in {"page", "true"}

        if rel == "next" or _NEXT_LABEL_PATTERN.match(label):
            explicit_next.append({
                "label": label or "Next",
                "role": str(el.get("role") or el.get("tag") or "button"),
                "href": href,
                "disabled": disabled,
                "inPagination": bool(el.get("inPagination")),
            })
            continue

        page_num: int | None = None
        if _PAGE_NUMBER_PATTERN.match(label):
            page_num = int(label)
        elif href:
            page_num = parse_page_number_from_url(href)

        if page_num is not None and page_num > 0:
            if is_current and current_page is None:
                current_page = page_num
            elif current_page is not None and page_num == current_page:
                is_current = True
            page_controls.append({
                "pageNumber": page_num,
                "label": label or str(page_num),
                "role": str(el.get("role") or el.get("tag") or "button"),
                "href": href,
                "disabled": disabled,
                "isCurrent": is_current,
                "inPagination": bool(el.get("inPagination")),
            })

    page_controls.sort(key=lambda item: item["pageNumber"])

    if current_page is None and page_controls:
        current_item = next((p for p in page_controls if p["isCurrent"]), None)
        if current_item is not None:
            current_page = current_item["pageNumber"]
        elif any(p["pageNumber"] == 1 for p in page_controls):
            current_page = 1

    enabled_next = next((c for c in explicit_next if not c["disabled"]), None)
    if enabled_next is not None:
        return {
            "hasNext": True,
            "reason": "next_control_found",
            "currentPage": current_page,
            "nextControl": enabled_next,
            "pageControls": page_controls,
        }

    if current_page is not None:
        target_page = current_page + 1
        numbered_next = next(
            (p for p in page_controls if p["pageNumber"] == target_page and not p["disabled"]),
            None,
        )
        if numbered_next is not None:
            return {
                "hasNext": True,
                "reason": "numbered_next_page_found",
                "currentPage": current_page,
                "nextControl": numbered_next,
                "pageControls": page_controls,
            }

    if explicit_next and all(c["disabled"] for c in explicit_next):
        return {
            "hasNext": False,
            "reason": "next_control_disabled",
            "currentPage": current_page,
            "nextControl": None,
            "pageControls": page_controls,
        }

    return {
        "hasNext": False,
        "reason": "no_pagination_controls" if not page_controls else "no_next_page_available",
        "currentPage": current_page,
        "nextControl": None,
        "pageControls": page_controls,
    }


def _canonical_project_key(item: dict[str, Any]) -> str:
    raw_url = str(item.get("url") or item.get("href") or "").strip()
    if raw_url:
        try:
            parsed = urllib.parse.urlparse(raw_url)
            clean_path = parsed.path.rstrip("/").lower()
            return f"{parsed.scheme.lower()}://{parsed.netloc.lower()}{clean_path}"
        except Exception:
            return raw_url.lower()
    title = re.sub(r"\s+", " ", str(item.get("title") or "").strip().lower())
    return f"title:{title}"


def normalize_project_record(
    raw_item: dict[str, Any],
    *,
    source_page: int | None = None,
) -> dict[str, Any]:
    """Build a structured project record without fabricating missing fields."""
    title_val = str(raw_item.get("title") or "").strip() or None
    raw_url = str(raw_item.get("url") or raw_item.get("href") or "").strip() or None
    budget_val = str(raw_item.get("budget") or "").strip() or None

    raw_skills = raw_item.get("skills")
    skills: list[str] = []
    if isinstance(raw_skills, (list, tuple)):
        seen_skills: set[str] = set()
        for skill in raw_skills:
            cleaned = str(skill or "").strip()
            if cleaned and cleaned.lower() not in seen_skills:
                seen_skills.add(cleaned.lower())
                skills.append(cleaned)

    client_info = raw_item.get("clientInfo")
    if isinstance(client_info, str):
        client_info = client_info.strip() or None
    elif isinstance(client_info, dict):
        client_info = {k: v for k, v in client_info.items() if v not in (None, "")} or None
    else:
        client_info = None

    effective_page = raw_item.get("sourcePage")
    if effective_page is None:
        effective_page = source_page

    has_valid_url = bool(
        raw_url and raw_url.lower().startswith(("http://", "https://"))
    )
    missing_fields: list[str] = []
    if not title_val:
        missing_fields.append("title")
    if not has_valid_url:
        missing_fields.append("url")
    if not budget_val:
        missing_fields.append("budget")
    if not skills:
        missing_fields.append("skills")

    # Verified only when title, valid original URL, and at least budget or skills are observed.
    verified = bool(title_val and has_valid_url and (budget_val or skills))
    verification_status = "verified" if verified else "unverified_incomplete"

    return {
        "title": title_val,
        "url": raw_url,
        "budget": budget_val,
        "skills": skills,
        "clientInfo": client_info,
        "sourcePage": effective_page,
        "verified": verified,
        "verificationStatus": verification_status,
        "missingFields": missing_fields,
    }


def score_and_rank_projects(
    projects: list[dict[str, Any]] | None,
    *,
    desired_skills: list[str] | tuple[str, ...] | None = None,
    required_keywords: list[str] | tuple[str, ...] | None = None,
) -> list[dict[str, Any]]:
    """Transparently rank verified projects by skill/keyword fit; never score missing data as known."""
    desired_norm = [str(s).strip().lower() for s in (desired_skills or []) if str(s).strip()]
    keyword_norm = [str(k).strip().lower() for k in (required_keywords or []) if str(k).strip()]

    ranked: list[dict[str, Any]] = []
    for raw in projects or []:
        if not isinstance(raw, dict):
            continue
        record = (
            dict(raw)
            if "verificationStatus" in raw and "missingFields" in raw
            else normalize_project_record(raw)
        )
        proj_skills_lower = {s.lower(): s for s in (record.get("skills") or [])}
        title_text = str(record.get("title") or "").lower()

        matched_skills = [
            proj_skills_lower[s] if s in proj_skills_lower else s
            for s in desired_norm
            if s in proj_skills_lower or (title_text and s in title_text)
        ]
        matched_keywords = [
            k for k in keyword_norm
            if (title_text and k in title_text) or any(k in sk for sk in proj_skills_lower)
        ]

        verified = bool(record.get("verified"))
        base_score = (len(matched_skills) * 10) + (len(matched_keywords) * 5)
        if record.get("budget"):
            base_score += 2
        if record.get("clientInfo"):
            base_score += 2

        # Incomplete/unverified projects never outrank verified matches.
        final_score = base_score if verified else min(base_score, 1)

        record["ranking"] = {
            "score": final_score,
            "verified": verified,
            "skillMatchCount": len(matched_skills),
            "matchedSkills": matched_skills,
            "keywordMatchCount": len(matched_keywords),
            "matchedKeywords": matched_keywords,
            "missingFields": list(record.get("missingFields") or []),
        }
        ranked.append(record)

    ranked.sort(
        key=lambda item: (
            1 if item["ranking"]["verified"] else 0,
            item["ranking"]["score"],
            item["ranking"]["skillMatchCount"],
        ),
        reverse=True,
    )
    return ranked


def extract_and_deduplicate_projects(
    items: list[dict[str, Any]] | None,
    seen_keys: set[str] | None = None,
    *,
    source_page: int | None = None,
) -> tuple[list[dict[str, Any]], set[str]]:
    """Preserve original project URLs verbatim while deduplicating across pages."""
    seen = set(seen_keys or set())
    unique_items: list[dict[str, Any]] = []
    for raw in items or []:
        if not isinstance(raw, dict):
            continue
        key = _canonical_project_key(raw)
        if not key or key == "title:" or key in seen:
            continue
        seen.add(key)
        preserved = normalize_project_record(raw, source_page=source_page)
        unique_items.append(preserved)
    return unique_items, seen


@dataclass
class PaginationLoopGuard:
    max_scrolls_per_page: int = DEFAULT_MAX_SCROLLS_PER_PAGE
    max_no_move_scrolls: int = DEFAULT_MAX_NO_MOVE_SCROLLS
    max_pages: int = DEFAULT_MAX_PAGES
    target_project_count: int = DEFAULT_TARGET_PROJECT_COUNT
    scroll_count_on_page: int = 0
    consecutive_no_move_scrolls: int = 0
    consecutive_empty_pages: int = 0
    hit_bottom_on_page: bool = False
    pages_visited: int = 1
    seen_urls: set[str] = field(default_factory=set)
    seen_content_hashes: set[str] = field(default_factory=set)
    collected_projects: list[dict[str, Any]] = field(default_factory=list)

    def reset_for_new_page(self) -> None:
        self.scroll_count_on_page = 0
        self.consecutive_no_move_scrolls = 0
        self.hit_bottom_on_page = False

    def can_scroll(self) -> tuple[bool, str]:
        if self.hit_bottom_on_page:
            return False, "reached_page_bottom"
        if self.scroll_count_on_page >= self.max_scrolls_per_page:
            return False, "scroll_limit_reached"
        if self.consecutive_no_move_scrolls >= self.max_no_move_scrolls:
            return False, "no_scroll_movement"
        return True, "ok"

    def record_scroll(self, scroll_result: dict[str, Any] | None) -> dict[str, Any]:
        self.scroll_count_on_page += 1
        res = scroll_result or {}
        if res.get("atBottom") is True:
            self.hit_bottom_on_page = True
        moved = res.get("moved")
        if moved is False:
            self.consecutive_no_move_scrolls += 1
        elif moved is True:
            self.consecutive_no_move_scrolls = 0
        allowed, reason = self.can_scroll()
        return {
            "continueScrolling": allowed,
            "reason": reason,
            "scrollCountOnPage": self.scroll_count_on_page,
            "atBottom": self.hit_bottom_on_page,
        }

    def record_page_hash(self, content_hash: str) -> bool:
        cleaned = str(content_hash or "").strip()
        if not cleaned:
            return False
        if cleaned in self.seen_content_hashes:
            return True
        self.seen_content_hashes.add(cleaned)
        return False

    def add_projects(
        self,
        items: list[dict[str, Any]] | None,
        *,
        source_page: int | None = None,
    ) -> list[dict[str, Any]]:
        new_items, self.seen_urls = extract_and_deduplicate_projects(
            items,
            self.seen_urls,
            source_page=source_page,
        )
        if not new_items:
            self.consecutive_empty_pages += 1
        else:
            self.consecutive_empty_pages = 0
        self.collected_projects.extend(new_items)
        return new_items

    def verified_project_count(self) -> int:
        return sum(1 for item in self.collected_projects if item.get("verified") is True)

    def should_stop_collecting(self) -> tuple[bool, str]:
        if self.verified_project_count() >= self.target_project_count:
            return True, "enough_suitable_projects"
        if self.pages_visited >= self.max_pages:
            return True, "max_pages_reached"
        if self.consecutive_empty_pages >= 2:
            return True, "repeated_results_no_new_projects"
        return False, "continue"


def _check_human_verification_blocker(response: dict[str, Any]) -> dict[str, Any] | None:
    if (
        response.get("captchaDetected")
        or response.get("loginRequired")
        or response.get("mfaRequired")
    ):
        return {
            "ok": False,
            "status": "waiting_user_verification",
            "captchaDetected": bool(response.get("captchaDetected")),
            "loginRequired": bool(response.get("loginRequired")),
            "mfaRequired": bool(response.get("mfaRequired")),
            "limitation": "Human verification (CAPTCHA/login/MFA) required via waiting_user flow.",
        }
    return None


def navigate_to_next_page(
    browser_fn: Callable[..., dict[str, Any]],
    *,
    browser: str = "chrome",
    tab_id: int,
    current_url: str = "",
    current_content_hash: str = "",
    task_id: str | None = None,
    max_items: int = 150,
    max_retries: int = 1,
) -> dict[str, Any]:
    """Discover, click, and verify next-page pagination on a task-owned Chrome tab with bounded recovery."""
    call_kwargs: dict[str, Any] = {}
    if task_id:
        call_kwargs["task_id"] = task_id

    attempts = max(1, min(int(max_retries) + 1, 3))
    last_error: dict[str, Any] | None = None

    for attempt in range(attempts):
        discover_res = browser_fn(
            browser,
            "DISCOVER_UI",
            {"tabId": tab_id, "maxItems": max_items},
            **call_kwargs,
        )
        if not discover_res.get("ok"):
            return {
                "ok": False,
                "status": discover_res.get("status", "discover_ui_failed"),
                "limitation": "Could not inspect page controls via Chrome bridge.",
            }
        blocker = _check_human_verification_blocker(discover_res)
        if blocker is not None:
            return blocker

        effective_url = str(discover_res.get("url") or current_url or "")
        discovery = discover_pagination_controls(
            discover_res.get("elements") or [],
            current_url=effective_url,
        )
        if not discovery["hasNext"] or not discovery["nextControl"]:
            return {
                "ok": False,
                "status": "pagination_unavailable",
                "reason": discovery["reason"],
                "currentPage": discovery["currentPage"],
                "limitation": f"Pagination unavailable ({discovery['reason']}); stopped scrolling.",
            }

        next_ctrl = discovery["nextControl"]
        click_res = browser_fn(
            browser,
            "CLICK",
            {"tabId": tab_id, "text": next_ctrl["label"], "paginationNavigation": True},
            **call_kwargs,
        )
        if not click_res.get("ok"):
            click_status = str(click_res.get("status") or "pagination_click_failed")
            last_error = {
                "ok": False,
                "status": click_status,
                "targetLabel": next_ctrl["label"],
                "limitation": f"Failed to click pagination control '{next_ctrl['label']}'.",
            }
            if click_status == "click_target_not_found" and attempt + 1 < attempts:
                continue
            return last_error

        read_res = browser_fn(
            browser,
            "READ_PAGE_CONTENT",
            {"tabId": tab_id, "changedSinceHash": current_content_hash} if current_content_hash else {"tabId": tab_id},
            **call_kwargs,
        )
        if not read_res.get("ok"):
            return {
                "ok": False,
                "status": read_res.get("status", "pagination_verify_failed"),
                "limitation": "Clicked pagination control, but could not read updated page content.",
            }
        blocker = _check_human_verification_blocker(read_res)
        if blocker is not None:
            return blocker

        new_url = str(read_res.get("url") or "")
        new_hash = str(read_res.get("contentHash") or "")
        prev_page = discovery["currentPage"]
        new_page = parse_page_number_from_url(new_url)

        url_changed = bool(new_url and effective_url and new_url != effective_url)
        page_advanced = (
            prev_page is not None and new_page is not None and new_page > prev_page
        )
        content_changed = (
            read_res.get("unchanged") is False
            or (bool(current_content_hash) and bool(new_hash) and new_hash != current_content_hash)
        )

        if not (url_changed or page_advanced or content_changed):
            return {
                "ok": False,
                "status": "pagination_not_verified",
                "previousUrl": effective_url,
                "url": new_url,
                "previousPage": prev_page,
                "currentPage": new_page,
                "limitation": "Pagination click did not change URL, page indicator, or page content.",
            }

        return {
            "ok": True,
            "status": "paginated_to_next_page",
            "clickedLabel": next_ctrl["label"],
            "previousUrl": effective_url,
            "url": new_url,
            "previousPage": prev_page,
            "currentPage": new_page or (prev_page + 1 if prev_page is not None else None),
            "contentHash": new_hash,
            "urlChanged": url_changed,
            "pageAdvanced": page_advanced,
            "contentChanged": content_changed,
        }

    return last_error or {
        "ok": False,
        "status": "pagination_click_failed",
        "limitation": "Pagination failed after bounded retry.",
    }
