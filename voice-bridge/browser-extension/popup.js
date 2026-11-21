
"use strict";

const api = globalThis.browser || globalThis.chrome;

const HOST_ORIGINS = [
    "http://*/*",
    "https://*/*"
];

const statusElement = document.getElementById("status");
const inspectButton = document.getElementById("inspectButton");
const titleElement = document.getElementById("title");
const urlElement = document.getElementById("url");
const pageTextElement = document.getElementById("pageText");
const countsElement = document.getElementById("counts");
const errorElement = document.getElementById("error");

const companionStatusElement =
    document.getElementById("companionStatus");

const websiteAccessStatusElement =
    document.getElementById("websiteAccessStatus");

const grantWebsiteAccessButton =
    document.getElementById("grantWebsiteAccessButton");


function sendBridgeMessage(type) {
    const message = {
        channel: "AIFORGE_BROWSER_BRIDGE",
        type
    };

    if (globalThis.browser?.runtime?.sendMessage) {
        return globalThis.browser.runtime.sendMessage(message);
    }

    return new Promise((resolve, reject) => {
        api.runtime.sendMessage(message, (response) => {
            const error = api.runtime.lastError;

            if (error) {
                reject(new Error(error.message));
                return;
            }

            resolve(response);
        });
    });
}


function permissionCall(method, details) {

    if (
        globalThis.browser?.permissions &&
        typeof globalThis.browser.permissions[method] === "function"
    ) {
        return globalThis.browser.permissions[method](details);
    }

    return new Promise((resolve, reject) => {

        const permissionMethod = api.permissions?.[method];

        if (typeof permissionMethod !== "function") {
            reject(
                new Error("Browser permissions API unavailable.")
            );
            return;
        }

        permissionMethod.call(
            api.permissions,
            details,
            (result) => {

                const error = api.runtime.lastError;

                if (error) {
                    reject(new Error(error.message));
                    return;
                }

                resolve(result);
            }
        );
    });
}


async function refreshWebsiteAccess() {

    try {

        const granted = await permissionCall(
            "contains",
            {
                origins: HOST_ORIGINS
            }
        );

        if (granted) {

            websiteAccessStatusElement.textContent =
                "Website access enabled. AIForge can access HTTP/HTTPS pages when required.";

            grantWebsiteAccessButton.textContent =
                "Website access enabled";

            grantWebsiteAccessButton.disabled = true;

        } else {

            websiteAccessStatusElement.textContent =
                "Website access not yet granted.";

            grantWebsiteAccessButton.textContent =
                "Allow access to websites";

            grantWebsiteAccessButton.disabled = false;
        }

        return granted;

    } catch (error) {

        websiteAccessStatusElement.textContent =
            "Permission status unavailable: " +
            String(error.message || error);

        grantWebsiteAccessButton.disabled = true;

        return false;
    }
}


grantWebsiteAccessButton.addEventListener(
    "click",
    async () => {

        grantWebsiteAccessButton.disabled = true;

        websiteAccessStatusElement.textContent =
            "Requesting website permission...";

        try {

            const granted = await permissionCall(
                "request",
                {
                    origins: HOST_ORIGINS
                }
            );

            if (!granted) {

                websiteAccessStatusElement.textContent =
                    "Permission was not granted. You can try again.";

                grantWebsiteAccessButton.disabled = false;

                return;
            }

            websiteAccessStatusElement.textContent =
                "Website access successfully enabled.";

            grantWebsiteAccessButton.textContent =
                "Website access enabled";

            grantWebsiteAccessButton.disabled = true;

        } catch (error) {

            websiteAccessStatusElement.textContent =
                "Permission request failed: " +
                String(error.message || error);

            grantWebsiteAccessButton.disabled = false;
        }
    }
);


async function initialize() {

    // Check website permissions independently.
    await refreshWebsiteAccess();

    try {

        const result = await sendBridgeMessage("PING");

        if (!result?.ok) {
            throw new Error(
                result?.message || "Extension did not respond."
            );
        }

        statusElement.textContent = "Extension ready";
        inspectButton.disabled = false;

    } catch (error) {

        statusElement.textContent =
            "Extension connection failed";

        errorElement.textContent =
            String(error.message || error);

        companionStatusElement.textContent =
            "Unavailable";

        return;
    }

    try {

        const companion = await sendBridgeMessage(
            "COMPANION_STATUS"
        );

        const details = companion?.companion;

        if (
            companion?.ok &&
            companion.status === "companion_connected" &&
            details?.running === true
        ) {

            companionStatusElement.textContent =
                "Connected | Context Relay: " +
                (details.contextRelay || "Unknown");

        } else {

            companionStatusElement.textContent =
                "Disconnected | " +
                (companion?.status || "Unknown");
        }

    } catch (error) {

        companionStatusElement.textContent =
            "Connection failed | " +
            String(error.message || error);
    }
}


inspectButton.addEventListener("click", async () => {

    inspectButton.disabled = true;

    statusElement.textContent =
        "Inspecting current tab...";

    errorElement.textContent = "";

    try {

        const result = await sendBridgeMessage(
            "INSPECT_ACTIVE_TAB"
        );

        if (!result?.ok) {
            throw new Error(
                result?.message ||
                result?.status ||
                "Inspection failed."
            );
        }

        const { tab, page } = result.data;

        titleElement.textContent =
            page.title || tab.title || "Untitled page";

        urlElement.textContent =
            page.url || tab.url || "";

        pageTextElement.textContent =
            page.visibleText || "No visible text found.";

        countsElement.textContent =
            `Buttons: ${page.buttons?.length ?? 0} | ` +
            `Links: ${page.links?.length ?? 0} | ` +
            `Inputs: ${page.inputs?.length ?? 0}`;

        statusElement.textContent =
            "Page inspection successful";

    } catch (error) {

        statusElement.textContent =
            "Inspection unavailable";

        errorElement.textContent =
            String(error.message || error);

    } finally {

        inspectButton.disabled = false;
    }
});


initialize();
