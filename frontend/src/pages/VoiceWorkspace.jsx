
import { useRef, useState } from "react";
import { useNavigate } from "react-router-dom";
import api from "../services/api";
import AgentTasksPanel from "../components/AgentTasksPanel";

function VoiceWorkspace() {
    const navigate = useNavigate();

    const screenStreamRef = useRef(null);
    const stoppingRef = useRef(false);

    const [isStarting, setIsStarting] = useState(false);
    const [isRunning, setIsRunning] = useState(false);
    const [screenSelected, setScreenSelected] = useState(false);
    const [error, setError] = useState("");

    const startVoiceSession = async () => {
        if (isStarting || isRunning) return;

        setError("");
        setIsStarting(true);

        let stream = null;

        try {
            if (!navigator.mediaDevices?.getDisplayMedia) {
                throw new Error(
                    "Screen sharing is not supported in this browser."
                );
            }

            // Ask for screen access from this button click.
            stream = await navigator.mediaDevices.getDisplayMedia({
                video: true,
                audio: false
            });

            screenStreamRef.current = stream;

            // Start the existing Gemini Live Python bridge.
            const response = await api.post(
                "/api/v1/voice-bridge/start"
            );

            if (!response.data?.success) {
                throw new Error(
                    response.data?.message ||
                    "Voice assistant could not start."
                );
            }

            setScreenSelected(true);
            setIsRunning(true);

            const videoTrack = stream.getVideoTracks()[0];

            if (videoTrack) {
                videoTrack.addEventListener(
                    "ended",
                    () => {
                        setScreenSelected(false);
                        void stopVoiceSession();
                    },
                    { once: true }
                );
            }

            console.log(
                "AIForge VOICE SESSION STARTED",
                response.data
            );

        } catch (err) {
            console.error("VOICE START ERROR", err);

            if (stream) {
                stream.getTracks().forEach(track => track.stop());
            }

            screenStreamRef.current = null;
            setScreenSelected(false);
            setIsRunning(false);

            if (err.name === "NotAllowedError") {
                setError(
                    "Screen sharing was cancelled or permission was denied."
                );
            } else {
                setError(
                    err.response?.data?.message ||
                    err.message ||
                    "Could not start Voice Assistant."
                );
            }

        } finally {
            setIsStarting(false);
        }
    };

    const stopVoiceSession = async () => {
        if (stoppingRef.current) return true;

        if (!isRunning && !screenStreamRef.current) {
            return true;
        }

        stoppingRef.current = true;
        setError("");

        let stopped = false;

        try {
            const response = await api.post(
                "/api/v1/voice-bridge/stop"
            );

            if (!response.data?.success) {
                throw new Error(
                    response.data?.message ||
                    "Voice assistant could not stop."
                );
            }

            stopped = true;

        } catch (err) {
            console.error("VOICE STOP ERROR", err);

            setError(
                err.response?.data?.message ||
                err.message ||
                "Could not stop Voice Assistant."
            );

        } finally {
            const stream = screenStreamRef.current;

            if (stream) {
                stream.getTracks().forEach(
                    track => track.stop()
                );
            }

            screenStreamRef.current = null;

            setScreenSelected(false);
            setIsRunning(false);

            stoppingRef.current = false;
        }

        return stopped;
    };

    const handleBack = async () => {
        if (isRunning || screenStreamRef.current) {
            const stopped = await stopVoiceSession();

            if (!stopped) return;
        }

        navigate("/");
    };

    return (
        <div style={{
            minHeight: "100vh",
            background: "#0b1020",
            color: "white",
            display: "flex",
            flexDirection: "column",
            alignItems: "center",
            justifyContent: "center",
            fontFamily: "Arial, sans-serif",
            padding: "24px"
        }}>

            <h1>AIForge Voice Workspace</h1>

            <p style={{ color: "#a1a1aa" }}>
                Your voice-first AI workspace
            </p>

            <div style={{
                width: "min(600px, 100%)",
                marginTop: "30px",
                padding: "30px",
                border: "1px solid #374151",
                borderRadius: "20px",
                textAlign: "center"
            }}>

                <div style={{ fontSize: "55px" }}>
                    🎙️
                </div>

                <h2>AIForge Voice Assistant</h2>

                <p style={{ color: "#9ca3af" }}>
                    Gemini Live voice, screen access,
                    IntelliJ file intelligence and
                    desktop application control.
                </p>

                <p style={{
                    color: isRunning ? "#34d399" : "#fbbf24"
                }}>
                    {isRunning
                        ? "Voice Assistant is running"
                        : "Voice Assistant is stopped"}
                </p>

                <p style={{ color: "#9ca3af", fontSize: "14px" }}>
                    Screen: {screenSelected ? "Connected to browser session" : "Not shared"}
                </p>

                {!isRunning && (
                    <button
                        onClick={startVoiceSession}
                        disabled={isStarting}
                        style={{
                            padding: "14px 25px",
                            borderRadius: "10px",
                            border: "none",
                            background: "#269b82",
                            color: "white",
                            cursor: "pointer",
                            fontSize: "16px"
                        }}
                    >
                        {isStarting
                            ? "Starting..."
                            : "Start Voice + Share Screen"}
                    </button>
                )}

                {isRunning && (
                    <button
                        onClick={stopVoiceSession}
                        disabled={isStarting}
                        style={{
                            padding: "14px 25px",
                            borderRadius: "10px",
                            border: "none",
                            background: "#dc2626",
                            color: "white",
                            cursor: "pointer",
                            fontSize: "16px"
                        }}
                    >
                        End Voice Session
                    </button>
                )}

                {error && (
                    <p style={{
                        color: "#f87171",
                        marginTop: "20px"
                    }}>
                        {error}
                    </p>
                )}

                <br />
                <br />

                <button
                    onClick={handleBack}
                    style={{
                        padding: "12px 22px",
                        borderRadius: "10px",
                        border: "1px solid #475569",
                        background: "transparent",
                        color: "white",
                        cursor: "pointer"
                    }}
                >
                    Back to Workspaces
                </button>

            </div>

            <AgentTasksPanel />
        </div>
    );
}

export default VoiceWorkspace;
