import { useCallback, useEffect, useState } from "react";
import { useNavigate } from "react-router-dom";
import api from "../services/api";

const STATUS_BADGE_COLORS = {
    CONNECTED: "#10b981",
    AUTHENTICATION_VERIFIED: "#10b981",
    SUPPORTED: "#38bdf8",
    EVALUATED: "#a78bfa",
    DISCOVERED: "#94a3b8",
    AUTH_REQUIRED: "#fbbf24",
    STALE_SESSION: "#f59e0b",
    WAITING_USER: "#fb923c",
    UNAVAILABLE: "#f87171",
    DEPRECATED: "#64748b",
    DISCONNECTED: "#94a3b8"
};

function DiscoveryWorkspace() {
    const navigate = useNavigate();
    const [providers, setProviders] = useState([]);
    const [loading, setLoading] = useState(true);
    const [error, setError] = useState("");

    const loadRegistry = useCallback(async () => {
        setError("");
        try {
            const res = await api.get("/api/v1/discovery/registry");
            setProviders(Array.isArray(res.data) ? res.data : []);
        } catch (err) {
            setError(err.response?.data?.message || err.message || "Could not load autonomous provider status.");
        } finally {
            setLoading(false);
        }
    }, []);

    useEffect(() => {
        const timer = window.setTimeout(() => {
            void loadRegistry();
        }, 0);
        const pollTimer = window.setInterval(() => {
            void loadRegistry();
        }, 30000);
        return () => {
            window.clearTimeout(timer);
            window.clearInterval(pollTimer);
        };
    }, [loadRegistry]);

    return (
        <div style={{
            minHeight: "100vh",
            background: "#0b1020",
            color: "#e2e8f0",
            padding: "28px",
            fontFamily: "Arial, sans-serif"
        }}>
            <div style={{ maxWidth: "960px", margin: "0 auto", display: "grid", gap: "20px" }}>
                <div style={{ display: "flex", justifyContent: "space-between", alignItems: "center", flexWrap: "wrap", gap: "12px" }}>
                    <div>
                        <h1 style={{ margin: 0 }}>Autonomous Provider Status</h1>
                        <p style={{ color: "#94a3b8", margin: "6px 0 0" }}>
                            AIForge automatically discovers, verifies, connects, and monitors AI providers and desktop tools.
                        </p>
                    </div>
                    <button
                        type="button"
                        onClick={() => navigate("/")}
                        style={{
                            padding: "10px 16px",
                            borderRadius: "10px",
                            border: "1px solid #475569",
                            background: "transparent",
                            color: "#e2e8f0",
                            cursor: "pointer"
                        }}
                    >
                        Back to Workspaces
                    </button>
                </div>

                {error && <div style={{ color: "#f87171", fontSize: "13px" }}>{error}</div>}

                {loading ? (
                    <p style={{ color: "#94a3b8" }}>Loading autonomous provider status...</p>
                ) : providers.length === 0 ? (
                    <p style={{ color: "#94a3b8" }}>Autonomous discovery scan is initializing...</p>
                ) : (
                    <div style={{ display: "grid", gap: "12px" }}>
                        {providers.map((p) => {
                            const connStatus = p.user_connection_status || "DISCONNECTED";
                            const lifeState = p.lifecycle_state || "DISCOVERED";
                            const authStatus = p.auth_status || "UNVERIFIED";
                            const recoveryStatus = p.recovery_status || "MONITORING";
                            const lastCheck = p.last_health_check_at || p.last_verified_at || "—";
                            const isExecutable = lifeState === "SUPPORTED" && connStatus === "CONNECTED";
                            return (
                                <div key={p.id} data-testid={`provider-card-${p.id}`} style={{
                                    padding: "14px",
                                    border: "1px solid #334155",
                                    borderRadius: "12px",
                                    background: "#0f172a",
                                    display: "grid",
                                    gap: "8px"
                                }}>
                                    <div style={{ display: "flex", justifyContent: "space-between", alignItems: "center", gap: "8px", flexWrap: "wrap" }}>
                                        <strong>{p.name} ({p.id}) · {p.vendor}</strong>
                                        <div style={{ display: "flex", gap: "10px", fontSize: "11px", flexWrap: "wrap" }}>
                                            <span style={{ color: STATUS_BADGE_COLORS[lifeState] || "#94a3b8", fontWeight: 600 }}>
                                                Lifecycle: {lifeState}
                                            </span>
                                            <span style={{ color: STATUS_BADGE_COLORS[connStatus] || "#94a3b8", fontWeight: 600 }}>
                                                Connection: {connStatus}
                                            </span>
                                            <span style={{ color: STATUS_BADGE_COLORS[authStatus] || "#94a3b8", fontWeight: 600 }}>
                                                Auth: {authStatus}
                                            </span>
                                        </div>
                                    </div>
                                    <div style={{ color: "#cbd5e1", fontSize: "12px" }}>
                                        Verified Capabilities: {(p.capabilities || []).join(", ") || "—"}
                                        {isExecutable ? " · Executable" : ""}
                                    </div>
                                    <div style={{ color: "#94a3b8", fontSize: "12px" }}>
                                        Domain: {p.official_domain || "local"} · Auth Requirement: {p.auth_requirement || "unknown"} · Last Health Check: {lastCheck} · Recovery: {recoveryStatus}
                                    </div>
                                    {p.user_connection_error && (
                                        <div style={{ color: "#fbbf24", fontSize: "12px" }}>
                                            Current Blocker: {p.user_connection_error}
                                        </div>
                                    )}
                                </div>
                            );
                        })}
                    </div>
                )}
            </div>
        </div>
    );
}

export default DiscoveryWorkspace;
