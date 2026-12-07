
import { Routes, Route } from "react-router-dom";

import Login from "./pages/Login";
import Register from "./pages/Register";
import Dashboard from "./pages/Dashboard";
import WorkspaceSelect from "./pages/WorkspaceSelect";
import VoiceWorkspace from "./pages/VoiceWorkspace";
import DiscoveryWorkspace from "./pages/DiscoveryWorkspace";

import ProtectedRoute from "./components/ProtectedRoute";
import IDEConnections from "./pages/IDEConnections";
import DesktopCompanionBootstrap from "./components/DesktopCompanionBootstrap";

function App() {
    return (

         <>
            <DesktopCompanionBootstrap />

        <Routes>

            <Route
                path="/login"
                element={<Login />}
            />

            <Route
                path="/register"
                element={<Register />}
            />

            {/* Workspace selection */}
            <Route
                path="/"
                element={
                    <ProtectedRoute>
                        <WorkspaceSelect />
                    </ProtectedRoute>
                }
            />

            {/* Existing text chat */}
            <Route
                path="/chat"
                element={
                    <ProtectedRoute>
                        <Dashboard />
                    </ProtectedRoute>
                }
            />

            <Route
    path="/ide-connections"
    element={
        <ProtectedRoute>
            <IDEConnections />
        </ProtectedRoute>
    }
/>

            {/* Voice and live screen workspace */}
            <Route
                path="/voice"
                element={
                    <ProtectedRoute>
                        <VoiceWorkspace />
                    </ProtectedRoute>
                }
            />

            <Route
                path="/discovery"
                element={
                    <ProtectedRoute>
                        <DiscoveryWorkspace />
                    </ProtectedRoute>
                }
            />

        </Routes>
        </>
    );
}

export default App;
