
import { useNavigate } from "react-router-dom";

function WorkspaceSelect() {
    const navigate = useNavigate();

    return (
        <div style={{
            minHeight: "100vh",
            display: "flex",
            alignItems: "center",
            justifyContent: "center",
            flexDirection: "column",
            padding: "30px",
            background: "#0b1020",
            color: "#ffffff",
            fontFamily: "Arial, sans-serif"
        }}>

            <h1 style={{ fontSize: "36px" }}>
                AIForge Studio
            </h1>

            <p style={{ color: "#a1a1aa" }}>
                Choose how you want to work
            </p>

            <div style={{
                display: "flex",
                flexWrap: "wrap",
                gap: "24px",
                marginTop: "35px",
                justifyContent: "center"
            }}>

                <button
                    onClick={() => navigate("/chat")}
                    style={{
                        width: "280px",
                        minHeight: "220px",
                        padding: "25px",
                        borderRadius: "18px",
                        border: "1px solid #3b82f6",
                        background: "#172554",
                        color: "white",
                        cursor: "pointer",
                        textAlign: "left"
                    }}
                >
                    <div style={{ fontSize: "42px" }}>💬</div>

                    <h2>Text Chat</h2>

                    <p>
                        Chat with AIForge, write code,
                        analyze projects and use memory.
                    </p>
                </button>

                <button
                    onClick={() => navigate("/voice")}
                    style={{
                        width: "280px",
                        minHeight: "220px",
                        padding: "25px",
                        borderRadius: "18px",
                        border: "1px solid #10b981",
                        background: "#064e3b",
                        color: "white",
                        cursor: "pointer",
                        textAlign: "left"
                    }}
                >
                    <div style={{ fontSize: "42px" }}>🎙️</div>

                    <h2>Voice Workspace</h2>

                    <p>
                        Talk naturally, understand your screen,
                        inspect files and control desktop apps.
                    </p>
                </button>

                <button
    onClick={() => navigate("/ide-connections")}
    style={{
        width: "280px",
        minHeight: "220px",
        padding: "25px",
        borderRadius: "18px",
        border: "1px solid #8b5cf6",
        background: "#2e1065",
        color: "white",
        cursor: "pointer",
        textAlign: "left"
    }}
>
    <div style={{ fontSize: "42px" }}>IDE</div>

    <h2>IDE Connections</h2>

    <p>
        Connect IntelliJ, VS Code and other IDEs.
        Share live editor context with AIForge Chat
        and Voice Workspace.
    </p>
</button>

                <button
                    onClick={() => navigate("/discovery")}
                    style={{
                        width: "280px",
                        minHeight: "220px",
                        padding: "25px",
                        borderRadius: "18px",
                        border: "1px solid #38bdf8",
                        background: "#0c4a6e",
                        color: "white",
                        cursor: "pointer",
                        textAlign: "left"
                    }}
                >
                    <div style={{ fontSize: "42px" }}>🌐</div>

                    <h2>AI & App Discovery</h2>

                    <p>
                        Discover, evaluate, and connect AI providers,
                        web tools, and desktop applications safely.
                    </p>
                </button>

            </div>
        </div>
    );
}

export default WorkspaceSelect;
