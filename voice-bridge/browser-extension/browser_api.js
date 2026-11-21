(() => {
    "use strict";

    const api = globalThis.browser ?? globalThis.chrome;

    if (!api || !api.runtime) {
        throw new Error(
            "AIForge: WebExtension API is unavailable."
        );
    }

    const usesPromiseAPI = typeof globalThis.browser !== "undefined";

    function call(owner, method, ...args) {
        const fn = owner?.[method];

        if (typeof fn !== "function") {
            return Promise.reject(
                new Error(`Unsupported browser API: ${method}`)
            );
        }

        if (usesPromiseAPI) {
            try {
                return Promise.resolve(fn.apply(owner, args));
            } catch (error) {
                return Promise.reject(error);
            }
        }

        return new Promise((resolve, reject) => {
            try {
                fn.call(owner, ...args, (result) => {
                    const error = api.runtime.lastError;

                    if (error) {
                        reject(new Error(error.message));
                    } else {
                        resolve(result);
                    }
                });
            } catch (error) {
                reject(error);
            }
        });
    }

    globalThis.AIFORGE_BROWSER_API = Object.freeze({
        api,
        call,
        tabs: api.tabs,
        scripting: api.scripting,
        storage: api.storage,
        permissions: api.permissions,
        runtime: api.runtime,
        promiseApi: usesPromiseAPI
    });

})();
