"use strict";

// Chrome MV3 loads the service worker as a single file.
// Firefox/Safari can load browser_api.js first through manifest background.scripts.
if (
    !globalThis.AIFORGE_BROWSER_API &&
    typeof importScripts === "function"
) {
    importScripts("browser_api.js");
}

const bridge = globalThis.AIFORGE_BROWSER_API;

if (!bridge) {
    throw new Error("AIForge browser compatibility layer failed to load.");
}

const webext = bridge.api;
const apiCall = bridge.call;

function isWebUrl(value) {
    try {
        const url = new URL(value);
        return url.protocol === "http:" || url.protocol === "https:";
    } catch {
        return false;
    }
}

function detectBrowserName() {

    const nav = globalThis.navigator;
    const userAgent = nav?.userAgent || "";

    if (
        nav?.brave &&
        typeof nav.brave.isBrave === "function"
    ) {
        return "Brave";
    }

    if (/Edg\//.test(userAgent)) {
        return "Microsoft Edge";
    }

    if (/OPR\//.test(userAgent)) {
        return "Opera";
    }

    if (/Firefox\//.test(userAgent)) {
        return "Firefox";
    }

    if (/Chrome\//.test(userAgent)) {
        return "Chrome";
    }

    if (/Safari\//.test(userAgent)) {
        return "Safari";
    }

    return "Unknown Browser";
}

async function getActiveTab(requestedTabId = null) {

    let tab = null;

    if (requestedTabId !== null && requestedTabId !== undefined) {

        if (
            !Number.isSafeInteger(requestedTabId) ||
            requestedTabId <= 0
        ) {
            return {
                ok: false,
                status: "invalid_tab_id"
            };
        }

        try {
            tab = await apiCall(
                webext.tabs,
                "get",
                requestedTabId
            );
        } catch {
            return {
                ok: false,
                status: "tab_not_found",
                tabId: requestedTabId
            };
        }

    } else {

        const tabs = await apiCall(
            webext.tabs,
            "query",
            {
                active: true,
                lastFocusedWindow: true
            }
        );

        tab = Array.isArray(tabs) ? tabs[0] : null;
    }

    if (!tab || typeof tab.id !== "number") {
        return {
            ok: false,
            status: "active_tab_not_found"
        };
    }

    if (!isWebUrl(tab.url || "")) {
        return {
            ok: false,
            status: "unsupported_page",
            message: "Only ordinary HTTP and HTTPS webpages are supported."
        };
    }

    return {
        ok: true,
        status: "active_tab_found",
        data: {
            tabId: tab.id,
            title: tab.title || "",
            url: tab.url,
            browserName: detectBrowserName()
        }
    };
}

async function inspectActiveTab(requestedTabId = null) {

    const active = await getActiveTab(requestedTabId);

    if (!active.ok) {
        return active;
    }

    try {

        const results = await apiCall(
            webext.scripting,
            "executeScript",
            {
                target: {
                    tabId: active.data.tabId
                },
                func: () => {

                    const clean = (value) =>
                        String(value || "")
                            .replace(/\s+/g, " ")
                            .trim();

                    const visible = (element) => {
                        const style = getComputedStyle(element);
                        const rect = element.getBoundingClientRect();

                        return (
                            style.display !== "none" &&
                            style.visibility !== "hidden" &&
                            Number(style.opacity) !== 0 &&
                            rect.width > 0 &&
                            rect.height > 0
                        );
                    };

                    const headings = Array.from(
                        document.querySelectorAll(
                            "h1, h2, h3, [role='heading']"
                        )
                    )
                        .filter(visible)
                        .map(element => clean(
                            element.innerText ||
                            element.getAttribute("aria-label")
                        ))
                        .filter(Boolean)
                        .slice(0, 12);

                    const buttons = Array.from(
                        document.querySelectorAll(
                            'button, [role="button"], input[type="submit"], input[type="button"]'
                        )
                    )
                        .filter(visible)
                        .map(element => clean(
                            element.innerText ||
                            element.value ||
                            element.getAttribute("aria-label")
                        ))
                        .filter(Boolean)
                        .slice(0, 40);

                    const links = Array.from(
                        document.querySelectorAll("a[href]")
                    )
                        .filter(visible)
                        .map(element => ({
                            text: clean(
                                element.innerText ||
                                element.getAttribute("aria-label")
                            ),
                            href: element.href
                        }))
                        .filter(item => item.text || item.href)
                        .slice(0, 40);

                    const inputs = Array.from(
                        document.querySelectorAll(
                            "input, textarea, [contenteditable='true']"
                        )
                    )
                        .filter(visible)
                        .map((element, index) => ({
                            index,
                            tag: element.tagName,
                            type: (
                                element.getAttribute("type") || ""
                            ).toLowerCase(),
                            placeholder:
                                element.getAttribute("placeholder") || "",
                            ariaLabel:
                                element.getAttribute("aria-label") || "",
                            name:
                                element.getAttribute("name") || "",
                            sensitive:
                                (
                                    element.getAttribute("type") || ""
                                ).toLowerCase() === "password"
                        }))
                        .slice(0, 40);

                    return {
                        title: document.title,
                        url: location.href,
                        headings,
                        visibleText: clean(
                            document.body?.innerText || ""
                        ).slice(0, 8000),
                        buttons,
                        links,
                        inputs
                    };
                }
            }
        );

        const page = results?.[0]?.result;

        if (!page) {
            return {
                ok: false,
                status: "inspection_empty"
            };
        }

        return {
            ok: true,
            status: "page_inspected",
            data: {
                tab: active.data,
                page
            }
        };

    } catch (error) {

        return {
            ok: false,
            status: "page_access_denied",
            error: String(error?.message || error)
        };
    }
}

function compactPageContext(result) {
    if (!result?.ok || !result.data?.page) {
        return result;
    }

    const { tab, page } = result.data;

    return {
        ...result,
        status: "page_context_ready",
        data: {
            tab,
            page: {
                title: String(page.title || "").slice(0, 200),
                url: String(page.url || tab?.url || "").slice(0, 1000),

                headings: (page.headings || [])
                    .slice(0, 12),

                visibleText: String(
                    page.visibleText || ""
                ).slice(0, 2500),

                buttons: (page.buttons || [])
                    .slice(0, 12)
                    .map(value => String(value).slice(0, 120)),

                links: (page.links || [])
                    .slice(0, 12)
                    .map(item => ({
                        text: String(item.text || "").slice(0, 120),
                        href: String(item.href || "").slice(0, 500)
                    })),

                inputs: (page.inputs || [])
                    .slice(0, 12)
                    .map(item => ({
                        index: item.index,
                        tag: item.tag,
                        type: item.type,
                        placeholder: item.placeholder,
                        ariaLabel: item.ariaLabel,
                        name: item.name,
                        sensitive: item.sensitive === true
                    }))
            }
        }
    };
}


async function inspectActivePageContext(requestedTabId = null) {
    const result = await inspectActiveTab(requestedTabId);
    return compactPageContext(result);
}


function requestNativeHost(payload, timeoutMs = 5000) {
    return new Promise((resolve, reject) => {
        let port = null;
        let timer = null;
        let settled = false;

        const finish = (error, response) => {
            if (settled) return;

            settled = true;

            if (timer !== null) {
                clearTimeout(timer);
            }

            try {
                port?.disconnect();
            } catch {
                // Port may already be disconnected.
            }

            if (error) {
                reject(error);
            } else {
                resolve(response);
            }
        };

        try {
            port = webext.runtime.connectNative(
                "com.aiforge.browser"
            );

            port.onMessage.addListener((response) => {
                finish(null, response);
            });

            port.onDisconnect.addListener(() => {
                let reason =
                    "Native host disconnected before responding.";

                try {
                    reason =
                        webext.runtime.lastError?.message || reason;
                } catch {
                    // Preserve fallback reason.
                }

                finish(new Error(reason));
            });

            timer = setTimeout(() => {
                finish(
                    new Error("Native host response timed out.")
                );
            }, timeoutMs);

            port.postMessage(payload);

        } catch (error) {
            finish(error);
        }
    });
}


const SENSITIVE_ACTION_PATTERN =
    /\b(pay|payment|checkout|buy|purchase|order|delete|remove|send|submit|confirm|book|reserve|subscribe|cancel|sign in|log in|login|register|create account|apply|upload|share|post|publish|transfer|withdraw)\b/i;

const SAFE_BUTTON_PATTERN =
    /^(menu|open menu|close menu|play|pause|next|previous|show more|load more|search|expand|collapse)$/i;


async function executeInActiveTab(
    func,
    args = [],
    requestedTabId = null
) {

    const active = await getActiveTab(requestedTabId);

    if (!active.ok) {
        return active;
    }

    const results = await apiCall(
        webext.scripting,
        "executeScript",
        {
            target: {
                tabId: active.data.tabId
            },
            func,
            args
        }
    );

    return results?.[0]?.result ?? {
        ok: false,
        status: "execution_empty"
    };
}


async function executeBrowserCommand(command) {

    const operation = String(
        command?.operation || ""
    ).trim().toUpperCase();

    const args = command?.args || {};

    if (!args || typeof args !== "object" || Array.isArray(args)) {
        return {
            ok: false,
            status: "invalid_arguments"
        };
    }

if (operation === "GET_ACTIVE_TAB") {
    return await getActiveTab(args.tabId ?? null);
}

if (operation === "INSPECT_ACTIVE_TAB") {
    return await inspectActivePageContext(args.tabId ?? null);
}

if (operation === "LIST_TABS") {
    const urlFilter = String(args.urlFilter || "").trim().toLowerCase();
    const tabs = await apiCall(webext.tabs, "query", {});
    const items = (Array.isArray(tabs) ? tabs : [])
        .filter((tab) => typeof tab?.id === "number" && isWebUrl(tab.url || ""))
        .map((tab) => ({
            tabId: tab.id,
            windowId: tab.windowId ?? null,
            title: tab.title || "",
            url: tab.url || "",
            active: Boolean(tab.active),
        }))
        .filter((item) => !urlFilter || item.url.toLowerCase().includes(urlFilter) || item.title.toLowerCase().includes(urlFilter));
    return {
        ok: true,
        status: "tabs_listed",
        browserName: detectBrowserName(),
        tabs: items,
    };
}

if (operation === "OPEN_TAB") {
    const url = String(args.url || "").trim();
    if (!isWebUrl(url)) {
        return {
            ok: false,
            status: "invalid_url",
            message: "Only ordinary HTTP and HTTPS URLs are allowed.",
        };
    }
    const makeActive = args.active !== false;
    const createdTab = await apiCall(webext.tabs, "create", { url, active: makeActive });
    if (!createdTab || typeof createdTab.id !== "number") {
        return { ok: false, status: "tab_creation_failed" };
    }
    return {
        ok: true,
        status: "tab_opened",
        tabId: createdTab.id,
        data: {
            tabId: createdTab.id,
            windowId: createdTab.windowId ?? null,
            title: createdTab.title || "",
            url: createdTab.url || url,
            browserName: detectBrowserName(),
        },
    };
}

if (operation === "FOCUS_TAB") {
    const requestedTabId = args.tabId ?? null;
    const target = await getActiveTab(requestedTabId);
    if (!target.ok) {
        return target;
    }
    await apiCall(webext.tabs, "update", target.data.tabId, { active: true });
    return {
        ok: true,
        status: "tab_focused",
        tabId: target.data.tabId,
        data: target.data,
    };
}

if (operation === "CLOSE_TAB") {
    const requestedTabId = args.tabId;
    if (typeof requestedTabId !== "number" || !Number.isInteger(requestedTabId) || requestedTabId <= 0) {
        return {
            ok: false,
            status: "invalid_tab_id",
            message: "CLOSE_TAB requires a valid positive integer tabId.",
        };
    }
    try {
        await apiCall(webext.tabs, "get", requestedTabId);
    } catch {
        return {
            ok: true,
            status: "tab_already_closed",
            tabId: requestedTabId,
        };
    }
    try {
        await apiCall(webext.tabs, "remove", requestedTabId);
        return {
            ok: true,
            status: "tab_closed",
            tabId: requestedTabId,
        };
    } catch (err) {
        const msg = String(err?.message || err || "");
        if (msg.toLowerCase().includes("no tab with id")) {
            return {
                ok: true,
                status: "tab_already_closed",
                tabId: requestedTabId,
            };
        }
        return {
            ok: false,
            status: "close_tab_failed",
            tabId: requestedTabId,
            message: msg || "Failed to close task-owned tab.",
        };
    }
}

if (operation === "READ_PAGE_CONTENT") {
    const maxLen = Math.max(1000, Math.min(Number(args.maxLength) || 24000, 60000));
    const selector = String(args.selector || "").trim().slice(0, 200);
    const changedSinceHash = String(args.changedSinceHash || "").trim().slice(0, 64);
    return await executeInActiveTab(
        (maxChars, cssSelector, prevHash) => {
            const clean = (value) => String(value || "").replace(/\s+/g, " ").trim();
            const preserveNewlines = (value) => String(value || "").replace(/\r\n/g, "\n").trim();
            const url = location.href || "";
            const title = document.title || "";
            const bodyText = preserveNewlines(document.body?.innerText || "");
            const bodyLower = bodyText.toLowerCase();

            const captchaDetected =
                bodyLower.includes("verify you are human") ||
                bodyLower.includes("i am not a robot") ||
                bodyLower.includes("checking your browser") ||
                bodyLower.includes("complete the captcha") ||
                Boolean(document.querySelector('iframe[src*="captcha"], iframe[src*="turnstile"], iframe[title*="challenge"]'));

            const mfaRequired =
                bodyLower.includes("two-factor") ||
                bodyLower.includes("2-step verification") ||
                bodyLower.includes("enter the code") ||
                bodyLower.includes("authenticator app") ||
                Boolean(document.querySelector('input[autocomplete="one-time-code"]'));

            const hasPasswordInput = Boolean(document.querySelector('input[type="password"]'));
            const loginButton = Array.from(document.querySelectorAll("button, a")).some((el) => {
                const txt = clean(el.innerText || el.getAttribute("aria-label") || "").toLowerCase();
                return txt === "log in" || txt === "sign in" || txt === "sign in to chatgpt";
            });
            const isChatGpt = /chatgpt\.com|chat\.openai\.com/i.test(location.hostname || "");
            const promptEl = document.querySelector(
                '#prompt-textarea, textarea[name="prompt-textarea"], [contenteditable="true"][aria-label*="ChatGPT"], [contenteditable="true"][aria-label*="Ask"], form [contenteditable="true"]'
            );
            const loginRequired = hasPasswordInput || (isChatGpt && loginButton && !promptEl);

            let selectedText = "";
            if (cssSelector) {
                try {
                    const matched = Array.from(document.querySelectorAll(cssSelector));
                    selectedText = matched.map((el) => preserveNewlines(el.innerText || "")).filter(Boolean).join("\n\n");
                } catch {
                    selectedText = "";
                }
            }

            let chatgpt = null;
            if (isChatGpt) {
                const stopBtn = document.querySelector('[data-testid="stop-button"], button[aria-label*="Stop streaming"], button[aria-label*="Stop generating"]');
                const sendBtn = document.querySelector('[data-testid="send-button"], [data-testid="composer-submit-button"], button[aria-label="Send"], button[aria-label*="Send prompt"], button[aria-label*="Send message"]');
                const assistantNodes = Array.from(document.querySelectorAll('[data-message-author-role="assistant"]'));
                const userNodes = Array.from(document.querySelectorAll('[data-message-author-role="user"]'));
                let assistantMessages = assistantNodes.map((n) => preserveNewlines(n.innerText || "")).filter(Boolean);
                let userCount = userNodes.length;
                if (assistantMessages.length === 0) {
                    const turnArticles = Array.from(document.querySelectorAll('article[data-testid^="conversation-turn-"], main article'));
                    for (const art of turnArticles) {
                        const txt = preserveNewlines(art.innerText || "");
                        if (/^You said:/i.test(txt)) {
                            userCount += 1;
                        } else if (/^ChatGPT said:/i.test(txt)) {
                            const cleaned = txt.replace(/^ChatGPT said:\s*/i, "").replace(/\n*Response complete\s*$/i, "").trim();
                            if (cleaned) assistantMessages.push(cleaned);
                        }
                    }
                }
                const currentPromptText = promptEl
                    ? preserveNewlines(promptEl.isContentEditable ? (promptEl.innerText || promptEl.textContent || "") : (promptEl.value || ""))
                    : "";
                const convMatch = (location.pathname || "").match(/\/c\/([A-Za-z0-9_-]+)/);
                const conversationId = convMatch ? convMatch[1] : "";
                const responseComplete = !stopBtn && bodyText.includes("Response complete");
                chatgpt = {
                    isGenerating: Boolean(stopBtn),
                    promptReady: Boolean(promptEl && !promptEl.disabled && !promptEl.readOnly),
                    sendButtonReady: Boolean(sendBtn && !sendBtn.disabled),
                    currentPromptText: currentPromptText.slice(0, maxChars),
                    conversationId,
                    responseComplete,
                    userMessageCount: userCount,
                    assistantMessageCount: assistantMessages.length,
                    latestAssistantMessage: assistantMessages.length ? assistantMessages[assistantMessages.length - 1].slice(0, maxChars) : "",
                };
            }

            const genericComposer = document.querySelector("textarea, [contenteditable='true'], input[type='text'], input[type='search']");
            const genericSend = document.querySelector('button[type="submit"], button[aria-label*="Send"], [data-testid="send-button"]');
            const genericStop = document.querySelector('[data-testid="stop-button"], button[aria-label*="Stop"]');
            const genericDialog = document.querySelector('[role="dialog"], [aria-modal="true"]');

            const rawText = (selectedText || bodyText).slice(0, maxChars);
            // Lightweight deterministic FNV-1a snapshot hash for incremental polling
            let h = 2166136261;
            const hashSample = `${url}|${rawText.length}|${rawText.slice(0, 256)}|${rawText.slice(-256)}`;
            for (let idx = 0; idx < hashSample.length; idx += 1) {
                h ^= hashSample.charCodeAt(idx);
                h = Math.imul(h, 16777619);
            }
            const contentHash = (h >>> 0).toString(16);
            if (prevHash && prevHash === contentHash && !(chatgpt && chatgpt.isGenerating)) {
                return {
                    ok: true,
                    status: "page_unchanged",
                    unchanged: true,
                    contentHash,
                    title,
                    url,
                    chatgpt,
                };
            }

            return {
                ok: true,
                status: "page_content_read",
                unchanged: false,
                contentHash,
                title,
                url,
                captchaDetected,
                loginRequired,
                mfaRequired,
                controls: {
                    composerDetected: Boolean(genericComposer),
                    composerLabel: clean(genericComposer?.getAttribute("aria-label") || genericComposer?.getAttribute("placeholder") || genericComposer?.id || ""),
                    sendButtonDetected: Boolean(genericSend && !genericSend.disabled),
                    sendButtonLabel: clean(genericSend?.innerText || genericSend?.getAttribute("aria-label") || ""),
                    stopButtonDetected: Boolean(genericStop),
                    dialogDetected: Boolean(genericDialog),
                },
                visibleText: rawText,
                chatgpt,
            };
        },
        [maxLen, selector, changedSinceHash],
        args.tabId ?? null
    );
}

if (operation === "DISCOVER_UI") {
    const roleFilter = String(args.roleFilter || "").trim().toLowerCase().slice(0, 64);
    const maxItems = Math.max(10, Math.min(Number(args.maxItems) || 60, 150));
    return await executeInActiveTab(
        (catFilter, limit) => {
            const clean = (value) => String(value || "").replace(/\s+/g, " ").trim().slice(0, 100);
            const paginationContainerSelector =
                'fl-pagination, nav, [role="navigation"], [aria-label*="pagination" i], [class*="pagination" i], [class*="Pagination"]';
            const candidates = Array.from(document.querySelectorAll(
                'textarea, input, select, button, a[href], a[role="button"], [role="button"], [role="textbox"], [contenteditable="true"], [role="menuitem"], [role="menu"], [role="tab"], [role="dialog"], [aria-modal="true"], [role="checkbox"], [role="radio"], [role="combobox"], [role="listbox"], [role="searchbox"], [role="toolbar"], [role="status"], [data-message-author-role], fl-pagination button, fl-pagination a, [rel="next"], [rel="prev"], [aria-current]'
            ));
            const items = [];
            const seenElements = new Set();
            const buildItem = (el) => {
                const rect = el.getBoundingClientRect();
                if (!rect || (rect.width <= 0 && rect.height <= 0)) return null;
                const tag = (el.tagName || "").toLowerCase();
                const typeAttr = (el.getAttribute("type") || "").toLowerCase();
                if (typeAttr === "password" || typeAttr === "hidden") return null;
                const roleAttr = (el.getAttribute("role") || "").toLowerCase();
                const ariaLabel = clean(el.getAttribute("aria-label") || "");
                const ariaCurrent = clean(el.getAttribute("aria-current") || "");
                const ariaDisabled = clean(el.getAttribute("aria-disabled") || "");
                const relAttr = clean(el.getAttribute("rel") || "");
                const hrefAttr = el instanceof HTMLAnchorElement ? clean(el.getAttribute("href") || el.href || "") : "";
                const inPagination = Boolean(el.closest(paginationContainerSelector));
                const label = clean(ariaLabel || el.getAttribute("placeholder") || el.innerText || el.getAttribute("title") || el.id || el.name || "");
                let category = "other";
                if (typeAttr === "file") category = "file_picker";
                else if (typeAttr === "search" || roleAttr === "searchbox" || /search|find|filter/i.test(label)) category = "search";
                else if (tag === "textarea" || el.isContentEditable || roleAttr === "textbox" || (tag === "input" && !["button","submit","checkbox","radio","file","reset"].includes(typeAttr))) category = "composer";
                else if (tag === "select" || roleAttr === "combobox" || roleAttr === "listbox") category = "dropdown";
                else if (typeAttr === "checkbox" || typeAttr === "radio" || roleAttr === "checkbox" || roleAttr === "radio") category = "toggle";
                else if (roleAttr === "tab") category = "tab";
                else if (roleAttr === "menuitem" || roleAttr === "menu") category = "menu";
                else if (roleAttr === "dialog" || el.getAttribute("aria-modal") === "true") category = "dialog";
                else if (roleAttr === "toolbar") category = "toolbar";
                else if (roleAttr === "status" || el.hasAttribute("data-message-author-role")) category = "response_area";
                else if (inPagination) category = "pagination";
                else if (tag === "button" || roleAttr === "button" || typeAttr === "submit") category = "button";
                else if (tag === "a" && hrefAttr) category = "link";
                if (catFilter && category !== catFilter && !(catFilter === "pagination" && inPagination)) return null;
                return {
                    category,
                    tag,
                    role: roleAttr || (tag === "a" ? "link" : tag),
                    label,
                    href: hrefAttr,
                    ariaCurrent,
                    ariaDisabled,
                    rel: relAttr,
                    inPagination,
                    id: clean(el.id || ""),
                    testId: clean(el.getAttribute("data-testid") || ""),
                    disabled: Boolean(el.disabled || ariaDisabled.toLowerCase() === "true"),
                    visibleInViewport: rect.bottom > 0 && rect.top < (window.innerHeight || 0),
                    left: Math.round(rect.left),
                    top: Math.round(rect.top),
                    width: Math.round(rect.width),
                    height: Math.round(rect.height),
                };
            };

            for (const el of candidates) {
                if (items.length >= limit) break;
                if (seenElements.has(el)) continue;
                const item = buildItem(el);
                if (item) {
                    seenElements.add(el);
                    items.push(item);
                }
            }

            // Ensure pagination controls at the bottom of long pages are never silently truncated.
            let extraPagination = 0;
            for (const el of candidates) {
                if (extraPagination >= 20) break;
                if (seenElements.has(el)) continue;
                if (!el.closest(paginationContainerSelector) && !el.hasAttribute("aria-current") && !/^(next|prev)/i.test(el.getAttribute("rel") || "")) {
                    continue;
                }
                const item = buildItem(el);
                if (item) {
                    seenElements.add(el);
                    items.push(item);
                    extraPagination += 1;
                }
            }
            return { ok: true, status: "dom_ui_discovered", url: location.href, elements: items };
        },
        [roleFilter, maxItems],
        args.tabId ?? null
    );
}

if (operation === "SELECT_OPTION") {
    const targetLabel = String(args.target || "").trim();
    const desiredVal = String(args.value || "").trim();
    return await executeInActiveTab(
        (targetName, optionVal) => {
            const clean = (v) => String(v || "").replace(/\s+/g, " ").trim().toLowerCase();
            const qTarget = clean(targetName);
            const qVal = clean(optionVal);
            const selects = Array.from(document.querySelectorAll('select, [role="combobox"], [role="listbox"]'));
            for (const sel of selects) {
                const hay = clean(sel.getAttribute("aria-label") || sel.id || sel.name || "");
                if (qTarget && !hay.includes(qTarget)) continue;
                if (sel.tagName.toLowerCase() === "select") {
                    const opts = Array.from(sel.options || []);
                    const hit = opts.find((o) => clean(o.text) === qVal || clean(o.value) === qVal || clean(o.text).includes(qVal));
                    if (hit) {
                        sel.value = hit.value;
                        sel.dispatchEvent(new Event("change", { bubbles: true }));
                        return { ok: true, status: "option_selected", selectedText: hit.text };
                    }
                }
            }
            return { ok: false, status: "dropdown_option_not_found" };
        },
        [targetLabel, desiredVal],
        args.tabId ?? null
    );
}

    
    
    
    if (operation === "NAVIGATE") {
        const url = String(args.url || "").trim();

        if (!isWebUrl(url)) {
            return {
                ok: false,
                status: "invalid_url"
            };
        }

        const requestedTabId = args.tabId ?? null;
        let tabId = null;
        let navigationTimer = null;
        let navigationListener = null;

        try {
            if (requestedTabId !== null) {
                const target = await getActiveTab(requestedTabId);

                if (!target.ok) {
                    return target;
                }

                tabId = requestedTabId;

            } else {
                const createdTab = await apiCall(
                    webext.tabs,
                    "create",
                    {
                        url: "about:blank",
                        active: true
                    }
                );

                tabId = createdTab?.id;

                if (typeof tabId !== "number") {
                    return {
                        ok: false,
                        status: "tab_creation_failed"
                    };
                }
            }

            const navigationComplete = new Promise((resolve) => {
                let settled = false;

                const finish = (status) => {
                    if (settled) return;
                    settled = true;

                    if (navigationTimer !== null) {
                        clearTimeout(navigationTimer);
                    }

                    if (navigationListener) {
                        webext.tabs.onUpdated.removeListener(
                            navigationListener
                        );
                    }

                    resolve(status);
                };

                navigationListener = (
                    updatedTabId,
                    changeInfo
                ) => {
                    if (
                        updatedTabId === tabId &&
                        changeInfo.status === "complete"
                    ) {
                        finish("complete");
                    }
                };

                webext.tabs.onUpdated.addListener(
                    navigationListener
                );

                navigationTimer = setTimeout(
                    () => finish("timeout"),
                    20000
                );
            });

            await apiCall(
                webext.tabs,
                "update",
                tabId,
                { url }
            );

            const completion = await navigationComplete;

            const finalTab = await apiCall(
                webext.tabs,
                "get",
                tabId
            );

            const finalUrl = finalTab?.url || "";

            if (completion !== "complete") {
                return {
                    ok: false,
                    status: "navigation_unconfirmed",
                    tabId,
                    openedInNewTab: requestedTabId === null,
                    requestedUrl: url,
                    actualUrl: finalUrl
                };
            }

            let sameOrigin = false;

            try {
                sameOrigin =
                    new URL(finalUrl).origin ===
                    new URL(url).origin;
            } catch {
                sameOrigin = false;
            }

            return {
                ok: true,
                status: sameOrigin
                    ? "navigation_verified"
                    : "navigation_completed_redirected",
                tabId,
                openedInNewTab: requestedTabId === null,
                requestedUrl: url,
                actualUrl: finalUrl,
                title: finalTab?.title || ""
            };

        } catch (error) {
            return {
                ok: false,
                status: "navigation_failed",
                tabId,
                message: String(error?.message || error)
            };

        } finally {
            if (navigationTimer !== null) {
                clearTimeout(navigationTimer);
            }

            if (navigationListener) {
                webext.tabs.onUpdated.removeListener(
                    navigationListener
                );
            }
        }
    }


    if (operation === "RELOAD") {
    const active = await getActiveTab(
        args.tabId ?? null
    );

    if (!active.ok) {
        return active;
    }

    await apiCall(
        webext.tabs,
        "reload",
        active.data.tabId
    );

    return {
        ok: true,
        status: "reload_started",
        tabId: active.data.tabId
    };
}

    if (
    operation === "GO_BACK" ||
    operation === "GO_FORWARD"
) {
    return await executeInActiveTab(
        (direction) => {

            if (direction === "GO_BACK") {
                history.back();
            } else {
                history.forward();
            }

            return {
                ok: true,
                status: "history_action_dispatched",
                direction
            };
        },
        [operation],
        args.tabId ?? null
    );
}

    if (operation === "SCROLL") {

    const amount = Number(args.amount ?? 500);

    if (
        !Number.isFinite(amount) ||
        amount === 0 ||
        Math.abs(amount) > 3000
    ) {
        return {
            ok: false,
            status: "invalid_scroll_amount"
        };
    }

    return await executeInActiveTab(
        (scrollAmount) => {
            const beforeY = Math.round(window.scrollY || 0);
            window.scrollBy({
                top: scrollAmount,
                behavior: "instant"
            });
            const afterY = Math.round(window.scrollY || 0);
            const innerHeight = Math.round(window.innerHeight || 0);
            const scrollHeight = Math.round(
                document.documentElement?.scrollHeight || document.body?.scrollHeight || 0
            );
            const atBottom = afterY + innerHeight >= scrollHeight - 4;
            const atTop = afterY <= 0;
            const moved = afterY !== beforeY;

            return {
                ok: true,
                status: "scroll_dispatched",
                amount: scrollAmount,
                beforeScrollY: beforeY,
                scrollY: afterY,
                innerHeight,
                scrollHeight,
                atBottom,
                atTop,
                moved
            };
        },
        [amount],
        args.tabId ?? null
    );
}

    if (operation === "CLICK") {

        const targetText = String(
            args.text || ""
        ).trim();

        const userApproved = args.userApproved === true;
        const paginationApproved = args.paginationApproved === true;

        if (!targetText || targetText.length > 200) {
            return {
                ok: false,
                status: "invalid_click_target"
            };
        }

        return await executeInActiveTab(
            (needle, approved, sensitivePattern, safePattern, allowPagination) => {

                const clean = (value) =>
                    String(value || "")
                        .replace(/\s+/g, " ")
                        .trim();

                const visible = (element) => {

                    const style = getComputedStyle(element);
                    const rect = element.getBoundingClientRect();
                    const ariaDisabled = String(element.getAttribute("aria-disabled") || "").toLowerCase() === "true";

                    return (
                        style.display !== "none" &&
                        style.visibility !== "hidden" &&
                        Number(style.opacity) !== 0 &&
                        rect.width > 0 &&
                        rect.height > 0 &&
                        !element.disabled &&
                        !ariaDisabled
                    );
                };

                const candidates = Array.from(
                    document.querySelectorAll(
                        'a[href], button, [role="button"], input[type="button"], input[type="submit"]'
                    )
                ).filter(visible);

                const emailRegex = /\b[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+\.[A-Za-z]{2,}\b/;

                // Parse semantic ordinal requests, e.g. "second account", "2nd account", "doosra account", "account 2"
                const parseOrdinal = (text) => {
                    if (!text) return null;
                    const lower = String(text).toLowerCase().trim();
                    if (/\b(first|1st|pehla|पहला|खाता\s*1|account\s*1)\b/i.test(lower)) return 0;
                    if (/\b(second|2nd|doosra|dusra|दूसरा|खाता\s*2|account\s*2)\b/i.test(lower)) return 1;
                    if (/\b(third|3rd|teesra|tisra|तीसरा|खाता\s*3|account\s*3)\b/i.test(lower)) return 2;
                    if (/\b(fourth|4th|chautha|चौथा|खाता\s*4|account\s*4)\b/i.test(lower)) return 3;
                    if (/\b(fifth|5th|paanchva|पांचवां|खाता\s*5|account\s*5)\b/i.test(lower)) return 4;
                    return null;
                };

                // Discover account cards on Google Sign-in or account selection pages
                const findAccountCards = () => {
                    const selectors = [
                        '[data-identifier]',
                        '[data-email]',
                        '[data-authuser]',
                        'li[data-profile-index]',
                        'div[data-profile-identifier]',
                        'ul > li [role="link"]',
                        '[role="link"]',
                        'li'
                    ];
                    const elements = Array.from(document.querySelectorAll(selectors.join(','))).filter(visible);
                    const cards = [];
                    const seen = new Set();
                    for (const el of elements) {
                        const idAttr = el.getAttribute('data-identifier') || el.getAttribute('data-email') || '';
                        const text = (el.innerText || '') + ' ' + (el.getAttribute('aria-label') || '');
                        const hasEmail = emailRegex.test(idAttr) || emailRegex.test(text);
                        const isActionLink = /use another account|remove an account|add account|sign out|खाता जोड़ें/i.test(text);
                        if (hasEmail && !isActionLink) {
                            let topCard = el;
                            if (el.closest('[data-identifier]')) {
                                topCard = el.closest('[data-identifier]');
                            } else if (el.closest('li')) {
                                topCard = el.closest('li');
                            }
                            if (!seen.has(topCard) && visible(topCard)) {
                                seen.add(topCard);
                                cards.push(topCard);
                            }
                        }
                    }
                    return cards;
                };

                let target = null;
                const ordinal = parseOrdinal(needle);
                const isAccountSelectionQuery = ordinal !== null || /account|खाता/i.test(needle) || emailRegex.test(needle);

                if (isAccountSelectionQuery) {
                    const cards = findAccountCards();
                    if (cards.length > 0) {
                        if (ordinal !== null) {
                            if (ordinal < cards.length) {
                                target = cards[ordinal];
                            } else {
                                return {
                                    ok: false,
                                    status: "ordinal_out_of_range",
                                    message: `Requested account index ${ordinal + 1}, but only ${cards.length} account(s) are visible.`
                                };
                            }
                        } else {
                            target = cards.find(c => {
                                const idAttr = c.getAttribute('data-identifier') || c.getAttribute('data-email') || '';
                                const text = (c.innerText || '') + ' ' + (c.getAttribute('aria-label') || '');
                                return idAttr.toLowerCase().includes(needle.toLowerCase()) || text.toLowerCase().includes(needle.toLowerCase());
                            });
                        }
                    }
                }

                if (!target) {
                    target = candidates.find((element) => {
                        const label = clean(
                            element.innerText ||
                            element.value ||
                            element.getAttribute("aria-label")
                        );
                        return label.toLowerCase() === needle.toLowerCase();
                    });
                }

                if (!target) {
                    const lowerNeedle = needle.toLowerCase();
                    const isSendAlias = /^(send|send prompt|send message|submit|send button)$/.test(lowerNeedle);
                    target = candidates.find((element) => {
                        const testId = clean(element.getAttribute("data-testid") || "").toLowerCase();
                        const label = clean(
                            element.innerText ||
                            element.value ||
                            element.getAttribute("aria-label")
                        ).toLowerCase();
                        if (isSendAlias && (testId === "send-button" || testId === "composer-submit-button" || label === "send" || label === "send prompt" || label === "send message")) {
                            return true;
                        }
                        return testId === lowerNeedle;
                    });
                }

                if (!target) {
                    return {
                        ok: false,
                        status: "click_target_not_found"
                    };
                }

                const label = clean(
                    target.innerText ||
                    target.value ||
                    target.getAttribute("aria-label")
                );

                const href = target instanceof HTMLAnchorElement
                    ? target.href
                    : "";

                const isButton =
                    target.tagName === "BUTTON" ||
                    target.getAttribute("role") === "button" ||
                    target.tagName === "INPUT";

                const isSubmit =
                    target.type === "submit" ||
                    target.form != null;

                const sensitive =
                    new RegExp(sensitivePattern, "i");

                const safe =
                    new RegExp(safePattern, "i");

                const inPaginationContainer = Boolean(
                    target.closest(
                        'fl-pagination, nav, [role="navigation"], [aria-label*="pagination" i], [class*="pagination" i], [class*="Pagination"]'
                    )
                );
                const ariaCurrent = String(target.getAttribute("aria-current") || "").trim().toLowerCase();
                const isPaginationNavLabel = /^(next|next\s*page|go\s*to\s*next\s*page|\d{1,4}|›|»|>)$/i.test(label);
                let sameOriginHref = true;
                if (href) {
                    try {
                        sameOriginHref = new URL(href, location.href).origin === location.origin;
                    } catch {
                        sameOriginHref = false;
                    }
                }
                const verifiedPaginationTarget = Boolean(
                    allowPagination &&
                    inPaginationContainer &&
                    !isSubmit &&
                    ariaCurrent !== "page" &&
                    ariaCurrent !== "true" &&
                    isPaginationNavLabel &&
                    sameOriginHref &&
                    !sensitive.test(label + " " + href)
                );

                const needsApproval =
                    sensitive.test(label + " " + href) ||
                    (isButton && isSubmit) ||
                    (isButton && !safe.test(label) && !verifiedPaginationTarget);

                if (needsApproval && !approved) {
                    return {
                        ok: false,
                        status: "approval_required",
                        target: label,
                        message: "This action requires explicit user approval."
                    };
                }

                if (href) {

                    try {
                        const url = new URL(href);

                        if (
                            url.protocol !== "http:" &&
                            url.protocol !== "https:"
                        ) {
                            return {
                                ok: false,
                                status: "unsupported_link_protocol"
                            };
                        }

                    } catch {
                        return {
                            ok: false,
                            status: "invalid_link"
                        };
                    }
                }

                // Ensure element is visible in view
                if (typeof target.scrollIntoView === "function") {
                    target.scrollIntoView({ behavior: "instant", block: "center" });
                }

                // Style-noise-filtered DOM MutationObserver adapted from browser-use/browser-use (MIT, ax.py PROBE_JS)
                const ensureDomProbe = () => {
                    if (!window.__aiforgeProbeInstalled) {
                        window.__aiforgeProbeInstalled = true;
                        window.__aiforgeDomN = 0;
                        const styled = new WeakMap();
                        try {
                            new MutationObserver((records) => {
                                const tNow = performance.now();
                                let real = false;
                                for (const rec of records) {
                                    if (rec.attributeName !== "style") {
                                        real = true;
                                    } else if (tNow - (styled.get(rec.target) ?? -1e9) > 200) {
                                        real = true;
                                    }
                                    if (rec.attributeName === "style") styled.set(rec.target, tNow);
                                }
                                if (real) window.__aiforgeDomN += 1;
                            }).observe(document.documentElement || document.body, {
                                subtree: true, childList: true, attributes: true, characterData: true
                            });
                        } catch {}
                    }
                    return Number(window.__aiforgeDomN || 0);
                };
                const domBefore = ensureDomProbe();

                // Dispatch full pointer and mouse event sequence for modern UI frameworks
                const rect = target.getBoundingClientRect();
                const clientX = rect.left + rect.width / 2;
                const clientY = rect.top + rect.height / 2;
                const eventInit = { bubbles: true, cancelable: true, view: window, clientX, clientY };
                if (typeof PointerEvent === "function") {
                    target.dispatchEvent(new PointerEvent("pointerdown", eventInit));
                }
                target.dispatchEvent(new MouseEvent("mousedown", eventInit));
                if (typeof PointerEvent === "function") {
                    target.dispatchEvent(new PointerEvent("pointerup", eventInit));
                }
                target.dispatchEvent(new MouseEvent("mouseup", eventInit));
                target.click();
                const domDelta = Math.max(0, Number(window.__aiforgeDomN || 0) - domBefore);

                if (isAccountSelectionQuery) {
                    return {
                        ok: true,
                        status: "account_selected",
                        verified: true,
                        domChanged: domDelta > 0,
                        domMutationDelta: domDelta,
                        target: label,
                        message: `Selected account: ${label}.`
                    };
                }

                return {
                    ok: true,
                    status: "click_dispatched",
                    domChanged: domDelta > 0,
                    domMutationDelta: domDelta,
                    target: label
                };

                       }, [
                targetText,
                userApproved,
                SENSITIVE_ACTION_PATTERN.source,
                SAFE_BUTTON_PATTERN.source,
                paginationApproved
            ],
            args.tabId ?? null
        );
    }

    if (operation === "TYPE") {

        const target = String(
            args.target || ""
        ).trim();

        const value = String(
            args.text || ""
        );

        if (
            !target ||
            target.length > 200 ||
            !value ||
            value.length > 30000
        ) {
            return {
                ok: false,
                status: "invalid_type_arguments"
            };
        }

        return await executeInActiveTab(
            (targetName, textValue) => {

                const normalize = (val) =>
                    String(val || "")
                        .trim()
                        .toLowerCase();

                const normalizeWs = (val) =>
                    String(val || "")
                        .replace(/\s+/g, " ")
                        .trim();

                const isVisible = (el) => {
                    try {
                        const style = getComputedStyle(el);
                        const rect = el.getBoundingClientRect();
                        return (
                            style.display !== "none" &&
                            style.visibility !== "hidden" &&
                            Number(style.opacity) !== 0 &&
                            rect.width > 0 &&
                            rect.height > 0
                        );
                    } catch {
                        return true;
                    }
                };

                const allCandidates = Array.from(
                    document.querySelectorAll(
                        "input:not([type='hidden']), textarea, [contenteditable='true']"
                    )
                );
                const visibleCandidates = allCandidates.filter(isVisible);
                const candidates = visibleCandidates.length > 0 ? visibleCandidates : allCandidates;

                const isChatGptHost = /chatgpt\.com|chat\.openai\.com/i.test(location.hostname || "");

                const getIdentifiers = (item) => {
                    const childPlaceholder = item.querySelector?.("[data-placeholder]")?.getAttribute?.("data-placeholder") || "";
                    const ids = [
                        item.getAttribute("placeholder"),
                        item.getAttribute("data-placeholder"),
                        childPlaceholder,
                        item.getAttribute("aria-label"),
                        item.getAttribute("name"),
                        item.id
                    ];
                    if (isChatGptHost && (item.id === "prompt-textarea" || /ask chatgpt/i.test(item.getAttribute("aria-label") || ""))) {
                        ids.push("composer", "message", "chat", "prompt", "ask anything", "ask chatgpt", "prompt-textarea");
                    }
                    return ids;
                };

                let element = candidates.find((item) =>
                    getIdentifiers(item).some(
                        (identifier) =>
                            normalize(identifier) === normalize(targetName)
                    )
                );

                if (!element) {
                    const needle = normalize(targetName);
                    element = candidates.find((item) =>
                        getIdentifiers(item).some((identifier) => {
                            const norm = normalize(identifier);
                            return norm && (norm.includes(needle) || needle.includes(norm));
                        })
                    );
                }

                if (!element && isChatGptHost && /^(composer|prompt|message|chat|input|textbox|ask.*)$/i.test(targetName)) {
                    element = document.querySelector('#prompt-textarea, [contenteditable="true"][aria-label*="Ask ChatGPT"], [contenteditable="true"][aria-label*="Ask"], form [contenteditable="true"]');
                }

                if (!element) {
                    return {
                        ok: false,
                        status: "type_target_not_found",
                        target: targetName,
                        url: location.href,
                        visibleCandidateCount: visibleCandidates.length
                    };
                }

                const type = normalize(
                    element.getAttribute("type")
                );

                const sensitiveFields =
                    /password|passwd|otp|one.time|cvv|cvc|card.number|security.code|secret|current-password|new-password/i;

                const identifiers = [
                    element.getAttribute("name"),
                    element.getAttribute("autocomplete"),
                    element.getAttribute("aria-label"),
                    element.getAttribute("placeholder"),
                    element.getAttribute("data-placeholder"),
                    element.id
                ].join(" ");

                if (
                    type === "password" ||
                    sensitiveFields.test(identifiers)
                ) {
                    return {
                        ok: false,
                        status: "sensitive_field_blocked",
                        message: "AIForge does not automatically type into password or sensitive security fields."
                    };
                }

                if (element.readOnly || element.disabled) {
                    return {
                        ok: false,
                        status: "field_not_editable"
                    };
                }

                element.focus();

                const readDomValue = () => element.isContentEditable
                    ? String(element.innerText || element.textContent || "")
                    : String(element.value || "");

                if (element.isContentEditable) {
                    try {
                        const selection = window.getSelection();
                        const range = document.createRange();
                        range.selectNodeContents(element);
                        selection?.removeAllRanges();
                        selection?.addRange(range);
                        const inserted = typeof document.execCommand === "function"
                            ? document.execCommand("insertText", false, textValue)
                            : false;
                        if (!inserted || !normalizeWs(readDomValue()).includes(normalizeWs(textValue))) {
                            const firstP = element.querySelector?.("p");
                            if (firstP) {
                                firstP.textContent = textValue;
                            } else {
                                element.textContent = textValue;
                            }
                        }
                    } catch {
                        element.textContent = textValue;
                    }
                    element.dispatchEvent(
                        new InputEvent("input", {
                            bubbles: true,
                            cancelable: true,
                            inputType: "insertText",
                            data: textValue.slice(0, 500)
                        })
                    );
                } else {

                    const prototype =
                        element instanceof HTMLTextAreaElement
                            ? HTMLTextAreaElement.prototype
                            : HTMLInputElement.prototype;

                    const descriptor = Object.getOwnPropertyDescriptor(
                        prototype,
                        "value"
                    );

                    descriptor?.set?.call(
                        element,
                        textValue
                    );

                    element.dispatchEvent(
                        new Event("input", {
                            bubbles: true
                        })
                    );
                }

                element.dispatchEvent(
                    new Event("change", {
                        bubbles: true
                    })
                );

                const actualValue = readDomValue();
                const expectedNorm = normalizeWs(textValue);
                const actualNorm = normalizeWs(actualValue);
                const verifiedMatch = Boolean(expectedNorm) && actualNorm.includes(expectedNorm);

                if (!verifiedMatch) {
                    return {
                        ok: false,
                        status: "text_entry_unverified",
                        target: targetName,
                        url: location.href,
                        verifiedReadback: false,
                        actualTextLength: actualValue.length,
                        message: "Text was dispatched to the input, but DOM readback did not match the expected text."
                    };
                }

                return {
                    ok: true,
                    status: "text_entered",
                    target: targetName,
                    matchedTag: element.tagName,
                    matchedId: element.id || "",
                    matchedAriaLabel: element.getAttribute("aria-label") || "",
                    url: location.href,
                    verifiedReadback: true,
                    characters: textValue.length,
                    verifiedCharacters: actualValue.length,
                    textPreview: actualValue.slice(0, 120)
                };

                  },
        [target, value],
        args.tabId ?? null
    );
    }

    if (operation === "PRESS_KEY") {

        const key = String(
            args.key || ""
        ).trim();

        const allowedKeys = new Set([
            "Enter",
            "Escape",
            "Tab",
            "ArrowUp",
            "ArrowDown",
            "ArrowLeft",
            "ArrowRight"
        ]);

        if (!allowedKeys.has(key)) {
            return {
                ok: false,
                status: "unsupported_key"
            };
        }

        if (key === "Enter" && args.userApproved !== true) {
            return {
                ok: false,
                status: "approval_required",
                message: "Enter can submit a form; explicit approval is required."
            };
        }

        return await executeInActiveTab((pressedKey) => {

            const element = document.activeElement;

            if (!element) {
                return {
                    ok: false,
                    status: "no_focused_element"
                };
            }

            const event = new KeyboardEvent("keydown", {
                key: pressedKey,
                bubbles: true,
                cancelable: true
            });

            element.dispatchEvent(event);

            element.dispatchEvent(
                new KeyboardEvent("keyup", {
                    key: pressedKey,
                    bubbles: true
                })
            );

            return {
                ok: true,
                status: "key_event_dispatched",
                key: pressedKey
            };

              },
        [key],
        args.tabId ?? null
    );
    }

    return {
        ok: false,
        status: "unsupported_operation",
        operation
    };
}


const NATIVE_RECONNECT_ALARM_NAME = "aiforge-native-reconnect";
const NATIVE_RECONNECT_STORAGE_KEY = "aiforgeNativeReconnectState";
const NATIVE_RECONNECT_MIN_DELAY_MS = 5000;
const NATIVE_RECONNECT_MAX_DELAY_MS = 30000;
const NATIVE_RECONNECT_ALARM_MINUTES = 1;

let browserNativePort = null;
let browserNativeReconnectTimer = null;
let browserSessionConnected = false;
let browserConnectInFlight = false;
let browserReconnectAttempts = 0;

function persistNativeReconnectState(reconnectNeeded, attempts = browserReconnectAttempts) {
    const storageLocal = webext.storage?.local;
    if (!storageLocal) {
        return Promise.resolve();
    }
    return apiCall(storageLocal, "set", {
        [NATIVE_RECONNECT_STORAGE_KEY]: {
            reconnectNeeded: Boolean(reconnectNeeded),
            attempts: Math.max(0, Number(attempts) || 0),
            updatedAt: Date.now()
        }
    }).catch(() => {});
}

function readNativeReconnectState() {
    const storageLocal = webext.storage?.local;
    if (!storageLocal) {
        return Promise.resolve({ reconnectNeeded: false, attempts: 0 });
    }
    return apiCall(storageLocal, "get", NATIVE_RECONNECT_STORAGE_KEY)
        .then((data) => {
            const state = data?.[NATIVE_RECONNECT_STORAGE_KEY];
            return {
                reconnectNeeded: state?.reconnectNeeded === true,
                attempts: Math.max(0, Number(state?.attempts) || 0)
            };
        })
        .catch(() => ({ reconnectNeeded: false, attempts: 0 }));
}

function clearNativeReconnectAlarm() {
    if (!webext.alarms?.clear) {
        return Promise.resolve(false);
    }
    return apiCall(webext.alarms, "clear", NATIVE_RECONNECT_ALARM_NAME).catch(() => false);
}

function ensureNativeReconnectAlarm() {
    if (!webext.alarms?.create) {
        return Promise.resolve();
    }
    const getExisting = webext.alarms.get
        ? apiCall(webext.alarms, "get", NATIVE_RECONNECT_ALARM_NAME).catch(() => null)
        : Promise.resolve(null);

    return getExisting.then((existing) => {
        if (existing) {
            return;
        }
        webext.alarms.create(NATIVE_RECONNECT_ALARM_NAME, {
            delayInMinutes: NATIVE_RECONNECT_ALARM_MINUTES,
            periodInMinutes: NATIVE_RECONNECT_ALARM_MINUTES
        });
    });
}

function reconcileMissingReconnectAlarm() {
    return readNativeReconnectState().then((state) => {
        if (state.attempts > browserReconnectAttempts) {
            browserReconnectAttempts = state.attempts;
        }
        if (state.reconnectNeeded && !browserSessionConnected) {
            return ensureNativeReconnectAlarm();
        }
        return undefined;
    });
}

function notifyBrowserSessionActive() {

    if (
        !browserNativePort ||
        !browserSessionConnected
    ) {
        return;
    }

    try {

        browserNativePort.postMessage({
            type: "BROWSER_ACTIVE"
        });

    } catch (error) {

        console.warn(
            "AIForge browser active-session update failed:",
            error
        );
    }
}


function scheduleBrowserNativeReconnect() {

    browserReconnectAttempts = Math.min(browserReconnectAttempts + 1, 6);
    const delayMs = Math.min(
        NATIVE_RECONNECT_MIN_DELAY_MS * Math.pow(2, Math.max(0, browserReconnectAttempts - 1)),
        NATIVE_RECONNECT_MAX_DELAY_MS
    );

    persistNativeReconnectState(true, browserReconnectAttempts);
    ensureNativeReconnectAlarm();

    if (browserNativeReconnectTimer !== null) {
        return;
    }

    browserNativeReconnectTimer = setTimeout(() => {

        browserNativeReconnectTimer = null;

        connectBrowserSession();

    }, delayMs);
}


function connectBrowserSession() {

    if (browserNativePort !== null || browserConnectInFlight) {
        return;
    }

    browserConnectInFlight = true;

    try {

        const port = webext.runtime.connectNative(
            "com.aiforge.browser"
        );

        browserNativePort = port;
        browserSessionConnected = false;

        
port.onMessage.addListener((message) => {

    if (!message || typeof message !== "object") {
        return;
    }

    if (
        message.status === "browser_connected" &&
        message.ok === true
    ) {

        browserSessionConnected = true;
        browserConnectInFlight = false;
        browserReconnectAttempts = 0;

        if (browserNativeReconnectTimer !== null) {
            clearTimeout(browserNativeReconnectTimer);
            browserNativeReconnectTimer = null;
        }

        clearNativeReconnectAlarm();
        persistNativeReconnectState(false, 0);

        console.info(
            "AIForge Browser Native Session Connected:",
            message.browserName
        );

        notifyBrowserSessionActive();

        return;
    }

    if (
        message.status === "browser_registration_failed"
    ) {

        browserSessionConnected = false;
        browserConnectInFlight = false;
        if (browserNativePort === port) {
            browserNativePort = null;
        }

        console.warn(
            "AIForge browser registration failed:",
            message.message
        );

        try {
            port.disconnect();
        } catch {
            // Port may already be disconnected.
        }

        scheduleBrowserNativeReconnect();

        return;
    }

    if (message.type === "BROWSER_COMMAND") {

        if (!message.requestId) {
            return;
        }

        
executeBrowserCommand(message)
    .then(async (result) => {

        if (browserNativePort !== port) {
            return;
        }

        let finalResult = result;

        const operation = String(
            message.operation || ""
        ).trim().toUpperCase();

        const contextOperations = new Set([
            "GET_ACTIVE_TAB",
            "OPEN_TAB",
            "FOCUS_TAB",
            "NAVIGATE",
            "CLICK",
            "TYPE",
            "SCROLL",
            "PRESS_KEY",
            "GO_BACK",
            "GO_FORWARD",
            "RELOAD"
        ]);

        if (
            result?.ok &&
            contextOperations.has(operation)
        ) {

            // Allow dynamic page changes to settle.
            if (
                !["GET_ACTIVE_TAB", "OPEN_TAB", "FOCUS_TAB", "NAVIGATE"].includes(operation)
            ) {
                await new Promise(resolve =>
                    setTimeout(resolve, 500)
                );
            }

            const contextTabId =
    result?.tabId ??
    result?.data?.tabId ??
    message?.args?.tabId ??
    null;

const contextResult =
    await inspectActivePageContext(contextTabId);

            if (contextResult.ok) {

                finalResult = {
                    ...result,
                    pageContext: contextResult.data.page
                };

            } else {

                finalResult = {
                    ...result,
                    pageContextStatus: contextResult.status
                };
            }
        }

        if (browserNativePort !== port) {
            return;
        }

        port.postMessage({
            type: "BROWSER_RESULT",
            requestId: message.requestId,
            result: finalResult
        });
    })

            .catch((error) => {

                if (browserNativePort !== port) {
                    return;
                }

                port.postMessage({
                    type: "BROWSER_RESULT",
                    requestId: message.requestId,
                    result: {
                        ok: false,
                        status: "browser_execution_failed",
                        message: String(
                            error?.message || error
                        )
                    }
                });

            });
    }

});


        port.onDisconnect.addListener(() => {

            const reason =
                webext.runtime.lastError?.message ||
                "Native host disconnected.";

            if (browserNativePort !== port) {
                return;
            }

            browserNativePort = null;
            browserSessionConnected = false;
            browserConnectInFlight = false;

            console.warn(
                "AIForge Browser Native Session Disconnected:",
                reason
            );

            scheduleBrowserNativeReconnect();

        });


port.postMessage({
    type: "BROWSER_CONNECT",
    browserName: detectBrowserName()
});

    } catch (error) {

        browserNativePort = null;
        browserSessionConnected = false;
        browserConnectInFlight = false;

        console.warn(
            "AIForge Native Host connection failed:",
            error
        );

        scheduleBrowserNativeReconnect();
    }
}



async function handleMessage(message) {
    if (!message || message.channel !== "AIFORGE_BROWSER_BRIDGE") {
        return {
            ok: false,
            status: "invalid_message",
            message: "Invalid AIForge browser message."
        };
    }

    switch (message.type) {
       
case "PING":
    return await requestNativeHost({
        type: "PING",
        browserName: webext.runtime.getManifest().name
    });

            case "COMPANION_STATUS":
            return await requestNativeHost({
                type: "COMPANION_STATUS",
                browserName: webext.runtime.getManifest().name
            });


        case "GET_ACTIVE_TAB":
            return await getActiveTab();

        case "INSPECT_ACTIVE_TAB":
    return await inspectActivePageContext();

        default:
            return {
                ok: false,
                status: "unsupported_message",
                message: "This browser operation is not supported."
            };
    }
}

// Callback response style works across Chrome, Firefox and Safari.
webext.runtime.onMessage.addListener(
    (message, sender, sendResponse) => {
        if (message?.channel !== "AIFORGE_BROWSER_BRIDGE") {
            return false;
        }

        handleMessage(message)
            .then(sendResponse)
            .catch((error) => {
                sendResponse({
                    ok: false,
                    status: "bridge_error",
                    message: String(error?.message || error)
                });
            });

        return true;
    }
);


// Clicking the extension grants temporary activeTab access.
// It does not automatically read or transmit page content.

const actionApi = webext.action || webext.browserAction;

if (actionApi?.onClicked) {

    actionApi.onClicked.addListener(async (tab) => {

        if (!tab?.id || !isWebUrl(tab.url || "")) {
            return;
        }

        try {

            await apiCall(actionApi, "setBadgeText", {
                tabId: tab.id,
                text: "ON"
            });

            await apiCall(actionApi, "setBadgeBackgroundColor", {
                tabId: tab.id,
                color: "#15803d"
            });

        } catch {
            // Badge support is optional.
        }

        notifyBrowserSessionActive();
    });
}

if (webext.tabs?.onActivated) {

    webext.tabs.onActivated.addListener(() => {
        notifyBrowserSessionActive();
    });
}

if (webext.windows?.onFocusChanged) {

    webext.windows.onFocusChanged.addListener((windowId) => {

        if (windowId !== webext.windows.WINDOW_ID_NONE) {
            notifyBrowserSessionActive();
        }

    });
}

// Track which browser window currently has OS focus.
// This allows AIForge to select the correct browser
// even when the user switches windows without changing tabs.

if (webext.windows?.onFocusChanged) {

    webext.windows.onFocusChanged.addListener((windowId) => {

        if (
            typeof windowId === "number" &&
            windowId !== webext.windows.WINDOW_ID_NONE
        ) {
            notifyBrowserSessionActive();
        }
    });
}

// Register top-level MV3 lifecycle & alarm listeners so Chrome wakes the
// service worker reliably after idle suspension.
if (webext.alarms?.onAlarm) {
    webext.alarms.onAlarm.addListener((alarm) => {
        if (alarm?.name !== NATIVE_RECONNECT_ALARM_NAME) {
            return;
        }
        if (browserSessionConnected && browserNativePort !== null) {
            clearNativeReconnectAlarm();
            persistNativeReconnectState(false, 0);
            return;
        }
        connectBrowserSession();
    });
}

if (webext.runtime?.onStartup) {
    webext.runtime.onStartup.addListener(() => {
        reconcileMissingReconnectAlarm();
        connectBrowserSession();
    });
}

if (webext.runtime?.onInstalled) {
    webext.runtime.onInstalled.addListener(() => {
        reconcileMissingReconnectAlarm();
        connectBrowserSession();
    });
}

// Recreate any missing reconnect alarm if the worker restarted after suspension,
// and start the immediate Native Messaging connection attempt.
reconcileMissingReconnectAlarm();
connectBrowserSession();

console.info(
    "AIForge Browser Bridge background controller ready."
);
