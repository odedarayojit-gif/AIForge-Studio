import { useEffect, useState } from "react";

import {
    generateIdePairingCode,
    getIdeConnectors,
    disconnectIdeConnector
} from "../services/ideConnectorService";

function IDEConnections() {

    const [connectors, setConnectors] = useState([]);
    const [pairingCode, setPairingCode] = useState(null);

    const [loading, setLoading] = useState(true);
    const [generating, setGenerating] = useState(false);
    const [error, setError] = useState("");
    const [message, setMessage] = useState("");
    const [nowMs, setNowMs] = useState(0);

    const loadConnectors = async () => {

        try {

            setError("");

            const data = await getIdeConnectors();

            setConnectors(
                Array.isArray(data) ? data : []
            );

        } catch (err) {

            console.error("LOAD IDE CONNECTORS ERROR =", err);

            setError(
                err.response?.data?.message ||
                "Failed to load connected IDEs."
            );

        } finally {

            setLoading(false);
        }
    };

    useEffect(() => {
        let cancelled = false;

        getIdeConnectors()
            .then((data) => {
                if (!cancelled) {
                    setError("");
                    setConnectors(Array.isArray(data) ? data : []);
                }
            })
            .catch((err) => {
                if (!cancelled) {
                    console.error("LOAD IDE CONNECTORS ERROR =", err);
                    setError(
                        err.response?.data?.message ||
                        "Failed to load connected IDEs."
                    );
                }
            })
            .finally(() => {
                if (!cancelled) {
                    setLoading(false);
                }
            });

        return () => {
            cancelled = true;
        };
    }, []);

    const handleGenerateCode = async () => {

        try {

            setGenerating(true);
            setError("");
            setMessage("");
            setPairingCode(null);

            const result = await generateIdePairingCode();

            setPairingCode(result);

            setMessage("Pairing code generated successfully.");

        } catch (err) {

            console.error("PAIRING CODE ERROR =", err);

            setError(
                err.response?.data?.message ||
                "Unable to generate pairing code."
            );

        } finally {

            setGenerating(false);
        }
    };

    const handleCopyCode = async () => {

        if (!pairingCode?.code) {
            return;
        }

        try {

            await navigator.clipboard.writeText(
                pairingCode.code
            );

            setMessage("Pairing code copied.");

        } catch {

            setError("Unable to copy pairing code.");
        }
    };

    const handleDisconnect = async (connectorId) => {

        const confirmed = window.confirm(
            "Disconnect this IDE from AIForge?"
        );

        if (!confirmed) {
            return;
        }

        try {

            setError("");

            await disconnectIdeConnector(connectorId);

            setConnectors(previous =>
                previous.filter(
                    connector => connector.id !== connectorId
                )
            );

            setMessage("IDE disconnected successfully.");

        } catch (err) {

            console.error("DISCONNECT IDE ERROR =", err);

            setError(
                err.response?.data?.message ||
                "Failed to disconnect IDE."
            );
        }
    };

    const formatDate = (value) => {

        if (!value) {
            return "Never";
        }

        return new Date(value).toLocaleString();
    };

    useEffect(() => {
        if (!pairingCode?.expiresAt) {
            return;
        }

        const initialTimer = setTimeout(() => {
            setNowMs(Date.now());
        }, 0);
        const interval = setInterval(() => {
            setNowMs(Date.now());
        }, 1000);

        return () => {
            clearTimeout(initialTimer);
            clearInterval(interval);
        };
    }, [pairingCode?.expiresAt]);

    const isPairingExpired = pairingCode && nowMs > 0
        ? new Date(pairingCode.expiresAt).getTime() <= nowMs
        : false;

    return (

        <div style={{
            minHeight: "100vh",
            background: "#0b1020",
            color: "#ffffff",
            padding: "35px",
            boxSizing: "border-box",
            fontFamily: "Arial, sans-serif"
        }}>

            <div style={{
                maxWidth: "1000px",
                margin: "0 auto"
            }}>

                <button
                    onClick={() => window.location.href = "/"}
                    style={{
                        background: "transparent",
                        border: "1px solid #374151",
                        color: "#d1d5db",
                        borderRadius: "8px",
                        padding: "9px 14px",
                        cursor: "pointer"
                    }}
                >
                    ← Back to Workspace
                </button>

                <h1 style={{
                    marginTop: "30px",
                    fontSize: "30px"
                }}>
                    IDE Connections
                </h1>

                <p style={{
                    color: "#9ca3af",
                    lineHeight: "1.6"
                }}>
                    Connect your development environment with AIForge Studio.
                    Share active editor context securely with AIForge Chat
                    and Voice Workspace.
                </p>

                {error && (

                    <div style={{
                        background: "#7f1d1d",
                        padding: "12px",
                        borderRadius: "8px",
                        marginTop: "20px"
                    }}>
                        {error}
                    </div>
                )}

                {message && (

                    <div style={{
                        background: "#064e3b",
                        padding: "12px",
                        borderRadius: "8px",
                        marginTop: "20px"
                    }}>
                        {message}
                    </div>
                )}

                {/* PAIRING CARD */}

                <section style={{
                    background: "#172554",
                    border: "1px solid #3b82f6",
                    borderRadius: "14px",
                    padding: "25px",
                    marginTop: "30px"
                }}>

                    <h2>Connect a New IDE</h2>

                    <p style={{
                        color: "#cbd5e1",
                        lineHeight: "1.6"
                    }}>
                        Generate a temporary pairing code and enter it
                        inside your AIForge IntelliJ plugin.
                    </p>

                    <button
                        onClick={handleGenerateCode}
                        disabled={generating}
                        style={{
                            background: "#2563eb",
                            color: "white",
                            border: "none",
                            padding: "12px 18px",
                            borderRadius: "8px",
                            cursor: generating ? "not-allowed" : "pointer",
                            opacity: generating ? 0.6 : 1,
                            fontWeight: "600"
                        }}
                    >
                        {generating
                            ? "Generating..."
                            : "Generate Pairing Code"}
                    </button>

                    {pairingCode && (

                        <div style={{
                            marginTop: "25px",
                            padding: "20px",
                            background: "#0b1020",
                            borderRadius: "10px",
                            border: "1px solid #475569"
                        }}>

                            <p style={{ color: "#94a3b8" }}>
                                Your one-time pairing code
                            </p>

                            <h2 style={{
                                fontSize: "25px",
                                letterSpacing: "2px",
                                overflowWrap: "anywhere"
                            }}>
                                {pairingCode.code}
                            </h2>

                            <button
                                onClick={handleCopyCode}
                                disabled={isPairingExpired}
                                style={{
                                    background: "#374151",
                                    color: "white",
                                    padding: "9px 15px",
                                    border: "none",
                                    borderRadius: "7px",
                                    cursor: "pointer"
                                }}
                            >
                                Copy Code
                            </button>

                            <p style={{
                                marginTop: "15px",
                                color: isPairingExpired
                                    ? "#f87171"
                                    : "#fbbf24"
                            }}>
                                {isPairingExpired
                                    ? "Pairing code expired. Generate a new one."
                                    : `Valid until: ${formatDate(pairingCode.expiresAt)}`
                                }
                            </p>

                            <p style={{
                                color: "#94a3b8",
                                fontSize: "12px"
                            }}>
                                This code can only be used once.
                                Never share it with anyone else.
                            </p>

                        </div>
                    )}

                </section>

                {/* CONNECTED IDE LIST */}

                <section style={{
                    marginTop: "35px"
                }}>

                    <div style={{
                        display: "flex",
                        justifyContent: "space-between",
                        alignItems: "center",
                        flexWrap: "wrap",
                        gap: "12px"
                    }}>

                        <h2>Connected IDEs</h2>

                        <button
                            onClick={loadConnectors}
                            style={{
                                background: "#1f2937",
                                color: "white",
                                border: "1px solid #374151",
                                padding: "9px 14px",
                                borderRadius: "7px",
                                cursor: "pointer"
                            }}
                        >
                            Refresh
                        </button>

                    </div>

                    {loading && (
                        <p style={{ color: "#9ca3af" }}>
                            Loading connected IDEs...
                        </p>
                    )}

                    {!loading && connectors.length === 0 && (

                        <div style={{
                            padding: "25px",
                            background: "#111827",
                            border: "1px solid #374151",
                            borderRadius: "10px",
                            color: "#9ca3af"
                        }}>
                            No IDE connections found.
                        </div>
                    )}

                    <div style={{
                        display: "grid",
                        gridTemplateColumns: "repeat(auto-fit, minmax(260px, 1fr))",
                        gap: "15px",
                        marginTop: "15px"
                    }}>

                        {connectors.map(connector => (

                            <div
                                key={connector.id}
                                style={{
                                    background: "#111827",
                                    border: "1px solid #374151",
                                    borderRadius: "12px",
                                    padding: "20px"
                                }}
                            >

                                <h3>
                                    {connector.connectorName}
                                </h3>

                                <p style={{ color: "#9ca3af" }}>
                                    IDE: {connector.ideType}
                                </p>

                                <p style={{ color: "#9ca3af" }}>
                                    Connected: {formatDate(connector.createdAt)}
                                </p>

                                <p style={{ color: "#9ca3af" }}>
                                    Last active: {formatDate(connector.lastSeenAt)}
                                </p>

                                <p style={{ color: "#9ca3af" }}>
                                    Expires: {formatDate(connector.expiresAt)}
                                </p>

                                <p style={{
                                    color: connector.active
                                        ? "#34d399"
                                        : "#f87171",
                                    fontWeight: "600"
                                }}>
                                    {connector.active
                                        ? "● Active"
                                        : "● Disconnected / Expired"
                                    }
                                </p>

                                {!connector.revokedAt && (

                                    <button
                                        onClick={() =>
                                            handleDisconnect(connector.id)
                                        }
                                        style={{
                                            marginTop: "10px",
                                            background: "#7f1d1d",
                                            color: "white",
                                            border: "none",
                                            padding: "9px 14px",
                                            borderRadius: "7px",
                                            cursor: "pointer"
                                        }}
                                    >
                                        Disconnect
                                    </button>
                                )}

                            </div>
                        ))}

                    </div>

                </section>

            </div>

        </div>
    );
}

export default IDEConnections;