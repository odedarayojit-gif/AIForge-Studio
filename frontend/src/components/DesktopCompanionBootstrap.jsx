import { useEffect, useRef } from "react";
import { useLocation } from "react-router-dom";
import api from "../services/api";

function DesktopCompanionBootstrap() {

    const location = useLocation();

    const startupState = useRef("IDLE");

    useEffect(() => {

        const isPublicRoute =
            location.pathname === "/login" ||
            location.pathname === "/register";

        const accessToken =
            localStorage.getItem("token");

        const refreshToken =
            localStorage.getItem("refreshToken");

        const isAuthenticated =
            Boolean(accessToken || refreshToken);

        if (!isAuthenticated || isPublicRoute) {
            startupState.current = "IDLE";
            return;
        }

        if (
            startupState.current === "STARTING" ||
            startupState.current === "RUNNING"
        ) {
            return;
        }

        startupState.current = "STARTING";

        api.post("/api/v1/desktop-companion/start")
            .then((response) => {

                const result = response.data;

                if (result?.success && result?.running) {

                    startupState.current = "RUNNING";

                    console.info(
                        "AIForge Desktop Companion started."
                    );

                } else {

                    startupState.current = "IDLE";

                    console.warn(
                        "Desktop Companion startup failed:",
                        result?.message
                    );
                }
            })
            .catch((error) => {

                startupState.current = "IDLE";

                console.error(
                    "Desktop Companion connection failed:",
                    error
                );
            });

    }, [location.pathname]);

    return null;
}

export default DesktopCompanionBootstrap;