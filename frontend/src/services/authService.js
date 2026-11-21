import api from "./api";


export const login = async (
    email,
    password
) => {

    const response =
        await api.post(
            "/api/v1/auth/login",
            {
                email,
                password
            }
        );


    localStorage.setItem(
        "token",
        response.data.accessToken
    );


    localStorage.setItem(
        "refreshToken",
        response.data.refreshToken
    );


    return response.data;
};


export const register = async (
    name,
    email,
    password
) => {

    const response =
        await api.post(
            "/api/v1/auth/register",
            {
                name,
                email,
                password
            }
        );


    return response.data;
};


// ========================================
// LOGOUT
// ========================================

export const logout = async () => {

    try {

        await api.post(
            "/api/v1/auth/logout"
        );

    } catch (error) {

        console.log(
            "Logout API failed"
        );

    } finally {

        // Backend call fail ho tab bhi
        // browser session remove honi chahiye.

        localStorage.removeItem(
            "token"
        );

        localStorage.removeItem(
            "refreshToken"
        );
    }
};


// ========================================
// AUTH CHECK
// ========================================

export const isAuthenticated = () => {

    const token =
        localStorage.getItem(
            "token"
        );


    const refreshToken =
        localStorage.getItem(
            "refreshToken"
        );


    return Boolean(
        token || refreshToken
    );
};