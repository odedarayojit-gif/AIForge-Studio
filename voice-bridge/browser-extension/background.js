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

            window.scrollBy({
                top: scrollAmount,
                behavior: "smooth"
            });

            return {
                ok: true,
                status: "scroll_dispatched",
                amount: scrollAmount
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

        if (!targetText || targetText.length > 200) {
            return {
                ok: false,
                status: "invalid_click_target"
            };
        }

        return await executeInActiveTab(
            (needle, approved, sensitivePattern, safePattern) => {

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
                        rect.height > 0 &&
                        !element.disabled
                    );
                };

                const candidates = Array.from(
                    document.querySelectorAll(
                        'a[href], button, [role="button"], input[type="button"], input[type="submit"]'
                    )
                ).filter(visible);

                const target = candidates.find((element) => {

                    const label = clean(
                        element.innerText ||
                        element.value ||
                        element.getAttribute("aria-label")
                    );

                    return label.toLowerCase() === needle.toLowerCase();
                });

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

                const needsApproval =
                    sensitive.test(label + " " + href) ||
                    (isButton && isSubmit) ||
                    (isButton && !safe.test(label));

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

                target.click();

                return {
                    ok: true,
                    status: "click_dispatched",
                    target: label
                };

                       }, [
                targetText,
                userApproved,
                SENSITIVE_ACTION_PATTERN.source,
                SAFE_BUTTON_PATTERN.source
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
            value.length > 5000
        ) {
            return {
                ok: false,
                status: "invalid_type_arguments"
            };
        }

        return await executeInActiveTab(
            (targetName, textValue) => {

                const normalize = (value) =>
                    String(value || "")
                        .trim()
                        .toLowerCase();

                const candidates = Array.from(
                    document.querySelectorAll(
                        "input:not([type='hidden']), textarea, [contenteditable='true']"
                    )
                );

                const element = candidates.find((item) => {

                    const identifiers = [
                        item.getAttribute("placeholder"),
                        item.getAttribute("aria-label"),
                        item.getAttribute("name"),
                        item.id
                    ];

                    return identifiers.some(
                        (identifier) =>
                            normalize(identifier) === normalize(targetName)
                    );
                });

                if (!element) {
                    return {
                        ok: false,
                        status: "type_target_not_found"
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

                if (element.isContentEditable) {

                    element.textContent = textValue;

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
                }

                element.dispatchEvent(
                    new Event("input", {
                        bubbles: true
                    })
                );

                element.dispatchEvent(
                    new Event("change", {
                        bubbles: true
                    })
                );

                return {
                    ok: true,
                    status: "text_entered",
                    target: targetName,
                    characters: textValue.length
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


let browserNativePort = null;
let browserNativeReconnectTimer = null;
let browserSessionConnected = false;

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

    if (browserNativeReconnectTimer !== null) {
        return;
    }

    browserNativeReconnectTimer = setTimeout(() => {

        browserNativeReconnectTimer = null;

        connectBrowserSession();

    }, 5000);
}


function connectBrowserSession() {

    if (browserNativePort !== null) {
        return;
    }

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

        console.warn(
            "AIForge browser registration failed:",
            message.message
        );

        try {
            port.disconnect();
        } catch {
            // Port may already be disconnected.
        }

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
                !["GET_ACTIVE_TAB", "NAVIGATE"].includes(operation)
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

// Start persistent Native Messaging connection.
connectBrowserSession();

console.info(
    "AIForge Browser Bridge background controller ready."
);
