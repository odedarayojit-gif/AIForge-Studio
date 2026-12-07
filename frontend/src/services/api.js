import axios from "axios";


const BASE_URL =
    "http://localhost:8081";


const api = axios.create({

    baseURL: BASE_URL

});


const parseJwtPayload = (token) => {
    if (typeof token !== "string") return null;
    const trimmed = token.trim();
    if (!trimmed || trimmed === "null" || trimmed === "undefined") {
        return null;
    }
    const parts = trimmed.split(".");
    if (parts.length !== 3 || parts.some((part) => !part)) {
        return null;
    }
    try {
        const part = parts[1];
        const base64 = part
            .replace(/-/g, "+")
            .replace(/_/g, "/")
            .padEnd(Math.ceil(part.length / 4) * 4, "=");
        const payload = JSON.parse(atob(base64));
        if (!payload || typeof payload !== "object" || Array.isArray(payload)) {
            return null;
        }
        if (!Number.isFinite(payload.exp)) {
            return null;
        }
        return payload;
    } catch {
        return null;
    }
};

const isValidJwtStructure = (token) => parseJwtPayload(token) !== null;


// ========================================
// REQUEST INTERCEPTOR
// ========================================

api.interceptors.request.use(

    (config) => {

        config.headers = config.headers || {};

        const explicitAuth =
            config.headers.Authorization || config.headers.authorization;

        if (!explicitAuth) {
            const token =
                localStorage.getItem("token");

            if (isValidJwtStructure(token)) {
                config.headers.Authorization =
                    `Bearer ${token.trim()}`;
            }
        }

        return config;
    },

    (error) => {

        return Promise.reject(error);
    }

);


// ========================================
// REFRESH TOKEN HANDLING
// ========================================

let refreshPromise = null;


const refreshAccessToken = async () => {

    const refreshToken =
        localStorage.getItem(
            "refreshToken"
        );


    if (!refreshToken) {

        throw new Error(
            "Refresh token is missing"
        );
    }


    // Important:
    // direct axios use kar rahe hain,
    // `api` nahi.
    //
    // Isse refresh request response
    // interceptor me recursively nahi jayegi.

    const response =
        await axios.post(
            `${BASE_URL}/api/v1/auth/refresh`,
            {
                refreshToken:
                    refreshToken
            }
        );


    const newAccessToken =
        response.data.accessToken;


    const newRefreshToken =
        response.data.refreshToken;


    if (!newAccessToken) {

        throw new Error(
            "New access token was not returned"
        );
    }


    if (!newRefreshToken) {

        throw new Error(
            "New refresh token was not returned"
        );
    }


    localStorage.setItem(
        "token",
        newAccessToken
    );


    localStorage.setItem(
        "refreshToken",
        newRefreshToken
    );

        try {
        await axios.post(
            `${BASE_URL}/api/v1/voice-bridge/token`,
            {},
            {
                headers: {
                    Authorization: `Bearer ${newAccessToken}`
                }
            }
        );
    } catch (error) {
        console.warn(
            "Voice token synchronization failed:",
            error.message
        );
    }

    return newAccessToken;
};


// ========================================
// LOGOUT LOCALLY
// ========================================

const clearAuthentication = () => {

    localStorage.removeItem(
        "token"
    );

    localStorage.removeItem(
        "refreshToken"
    );
};


// ========================================
// RESPONSE INTERCEPTOR
// ========================================

api.interceptors.response.use(

    (response) => {

        return response;
    },

    async (error) => {

        const originalRequest =
            error.config;


        const status =
            error.response?.status;


        if (
            !originalRequest
                || status !== 401
        ) {

            return Promise.reject(
                error
            );
        }


        const requestUrl =
            originalRequest.url || "";


        // Login/register/refresh request par
        // automatic refresh nahi karna.

        const isAuthRequest =
            requestUrl.includes(
                "/api/v1/auth/login"
            )
            ||
            requestUrl.includes(
                "/api/v1/auth/register"
            )
            ||
            requestUrl.includes(
                "/api/v1/auth/refresh"
            );


        if (isAuthRequest) {

            return Promise.reject(
                error
            );
        }


        // Infinite retry protection

        if (originalRequest._retry) {

            clearAuthentication();

            window.location.href =
                "/login";


            return Promise.reject(
                error
            );
        }


        originalRequest._retry =
            true;


        try {

            // Agar same time par 5 requests ko
            // 401 mile to refresh endpoint
            // 5 baar call nahi hoga.

            if (!refreshPromise) {

                refreshPromise =
                    refreshAccessToken()
                        .finally(
                            () => {

                                refreshPromise =
                                    null;
                            }
                        );
            }


            const newAccessToken =
                await refreshPromise;


            originalRequest.headers =
                originalRequest.headers || {};


            originalRequest
                    .headers
                    .Authorization =
                `Bearer ${newAccessToken}`;


            // Original failed request retry

            return api(
                originalRequest
            );


        } catch (refreshError) {

            clearAuthentication();


            window.location.href =
                "/login";


            return Promise.reject(
                refreshError
            );
        }
    }

);
const isAccessTokenExpiring = (candidateToken = localStorage.getItem("token")) => {
    const payload = parseJwtPayload(candidateToken);
    if (!payload) {
        return true;
    }
    return payload.exp * 1000 - Date.now() <= 120000;
};

export const ensureAccessToken = async () => {
    const token = localStorage.getItem("token");
    if (isValidJwtStructure(token) && !isAccessTokenExpiring(token)) {
        return token.trim();
    }

    const refreshToken = localStorage.getItem("refreshToken");
    if (!refreshToken || refreshToken === "null" || refreshToken === "undefined") {
        return null;
    }

    if (!refreshPromise) {
        refreshPromise = refreshAccessToken().finally(() => {
            refreshPromise = null;
        });
    }

    try {
        const refreshed = await refreshPromise;
        return isValidJwtStructure(refreshed) ? refreshed.trim() : null;
    } catch {
        return null;
    }
};

if (typeof window !== "undefined") {
    window.setInterval(() => {
        if (
            !localStorage.getItem("refreshToken") ||
            !isAccessTokenExpiring() ||
            refreshPromise
        ) return;

        refreshPromise = refreshAccessToken()
            .finally(() => {
                refreshPromise = null;
            });

        refreshPromise.catch(() => {
            clearAuthentication();
            window.location.href = "/login";
        });
    }, 30000);
}

export { refreshAccessToken, isAccessTokenExpiring, isValidJwtStructure, clearAuthentication };
export default api;
