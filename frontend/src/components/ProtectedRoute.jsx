import { Navigate } from "react-router-dom";


function ProtectedRoute({
    children
}) {

    const accessToken =
        localStorage.getItem(
            "token"
        );


    const refreshToken =
        localStorage.getItem(
            "refreshToken"
        );


    if (
        !accessToken
        &&
        !refreshToken
    ) {

        return (
            <Navigate
                to="/login"
                replace
            />
        );
    }


    return children;
}


export default ProtectedRoute;