
import { useCallback, useEffect, useRef, useState } from "react";
import { useNavigate } from "react-router-dom";
import api from "../services/api";
import { addProject, getProjects } from "../services/projectService";
import AgentTasksPanel from "../components/AgentTasksPanel";
import ProjectWorkspaceEditor from "../components/ProjectWorkspaceEditor";
import { captureSingleFrameFromStream } from "../utils/screenCapture";

const R13_PILOT_NAME = "AIForge-R13-Pilot-af48c232";
const R13_PILOT_PATH = "C:\\Users\\odeda\\AppData\\Local\\Temp\\AIForge-R13-Pilot-af48c232";
const R13_PILOT_TASK_ID = "e322bf8d58274854af6374aea4c4a319";
const R13_PILOT_RESUME_RESPONSE =
    "Continue read-only engineering proposal generation for the existing R13 pilot. " +
    "Generate and validate the structured proposal, then create the approval request. " +
    "Do not approve or apply any file changes.";

function VoiceWorkspace() {
    const navigate = useNavigate();

    const screenStreamRef = useRef(null);
    const stoppingRef = useRef(false);

    const [isStarting, setIsStarting] = useState(false);
    const [isRunning, setIsRunning] = useState(false);
    const [screenSelected, setScreenSelected] = useState(false);
    const [screenStatus, setScreenStatus] = useState("NOT_SHARED");
    const [error, setError] = useState("");

    const [workerStatus, setWorkerStatus] = useState("stopped");
    const [workerBusy, setWorkerBusy] = useState(false);
    const [workerMessage, setWorkerMessage] = useState("");
    const [workerError, setWorkerError] = useState("");

    const [companionStatus, setCompanionStatus] = useState("stopped");
    const [companionBusy, setCompanionBusy] = useState(false);
    const [companionMessage, setCompanionMessage] = useState("");
    const [companionError, setCompanionError] = useState("");

    const [pilotBusy, setPilotBusy] = useState(false);
    const [pilotProjectId, setPilotProjectId] = useState(null);
    const [pilotTaskId, setPilotTaskId] = useState(null);
    const [pilotTaskStatus, setPilotTaskStatus] = useState("");
    const [pilotMessage, setPilotMessage] = useState("");
    const [pilotError, setPilotError] = useState("");
    const [pilotUnexpectedTask, setPilotUnexpectedTask] = useState(null);

    const workspaceOpGenRef = useRef(0);
    const [workspaceState, setWorkspaceState] = useState("STOPPED");
    const [workspaceOpBusy, setWorkspaceOpBusy] = useState(false);
    const [workspaceError, setWorkspaceError] = useState("");
    const [backendReady, setBackendReady] = useState(false);
    const [autonomyMode, setAutonomyMode] = useState("BALANCED_AUTONOMY");
    const [workspaceSessionId, setWorkspaceSessionId] = useState("");
    const [authorizedTaskCount, setAuthorizedTaskCount] = useState(0);
    const [pendingApprovalCount, setPendingApprovalCount] = useState(0);
    const [currentTaskSummary, setCurrentTaskSummary] = useState(null);

    // Project File Intelligence (read-only discovery & IntelliJ navigation)
    const [fileQuery, setFileQuery] = useState("");
    const [fileSearchMode, setFileSearchMode] = useState("symbol");
    const [fileSearching, setFileSearching] = useState(false);
    const [fileSearchId, setFileSearchId] = useState("");
    const [fileSearchError, setFileSearchError] = useState("");
    const [fileSearchResults, setFileSearchResults] = useState([]);
    const [fileDirectoryListing, setFileDirectoryListing] = useState(null);
    const [fileSearchRoot, setFileSearchRoot] = useState("");
    const [filePreview, setFilePreview] = useState(null);
    const [fileHighlightLine, setFileHighlightLine] = useState(null);
    const [fileIdeMessage, setFileIdeMessage] = useState("");
    const fileSearchAbortRef = useRef(null);
    const [authorizedProjects, setAuthorizedProjects] = useState([]);
    const [selectedFileProjectId, setSelectedFileProjectId] = useState("");
    const [fileSearchProjectName, setFileSearchProjectName] = useState("");
    const [fileSearchSource, setFileSearchSource] = useState("");
    const [chromeBridgeStatus, setChromeBridgeStatus] = useState("DISCONNECTED");
    const [intellijStatus, setIntellijStatus] = useState("DISCONNECTED");
    const micSupported = typeof navigator !== "undefined" && typeof navigator?.mediaDevices?.getUserMedia === "function";

    useEffect(() => {
        let cancelled = false;
        const loadDiagnostics = async () => {
            try {
                const projects = await getProjects();
                if (!cancelled && Array.isArray(projects)) {
                    setAuthorizedProjects(projects);
                }
            } catch {
                // keep existing authorizedProjects
            }
            try {
                const br = await fetch("http://127.0.0.1:38476/browser/status");
                const brData = await br.json().catch(() => ({}));
                if (!cancelled) {
                    setChromeBridgeStatus(br.ok && Number(brData.connectedBrowsers || 0) > 0 ? "CONNECTED" : "DISCONNECTED");
                }
            } catch {
                if (!cancelled) setChromeBridgeStatus("DISCONNECTED");
            }
            try {
                const ij = await fetch("http://127.0.0.1:38476/intellij/context");
                const ijData = await ij.json().catch(() => ({}));
                if (!cancelled) {
                    setIntellijStatus(ij.ok && ijData.ok !== false ? "CONNECTED" : "DISCONNECTED");
                }
            } catch {
                if (!cancelled) setIntellijStatus("DISCONNECTED");
            }
        };
        loadDiagnostics();
        return () => {
            cancelled = true;
        };
    }, []);

    // Persistent Missions & Needs-You Workspace (R13.18)
    const [missionGoalInput, setMissionGoalInput] = useState("");
    const [missionBusy, setMissionBusy] = useState(false);
    const [missionError, setMissionError] = useState("");
    const [activeMissions, setActiveMissions] = useState([]);
    const [missionHistory, setMissionHistory] = useState([]);
    const [needsYouBlockers, setNeedsYouBlockers] = useState([]);
    const [blockerInputs, setBlockerInputs] = useState({});

    const refreshMissions = async () => {
        try {
            const res = await api.get("/api/v1/missions");
            if (res.data?.ok) {
                setActiveMissions(Array.isArray(res.data.active_missions) ? res.data.active_missions : []);
                setMissionHistory(Array.isArray(res.data.mission_history) ? res.data.mission_history : []);
                setNeedsYouBlockers(Array.isArray(res.data.needs_you) ? res.data.needs_you : []);
            }
        } catch {
            // keep current UI state on transient poll error
        }
    };

    const handleStartMission = async (e) => {
        if (e && typeof e.preventDefault === "function") e.preventDefault();
        const trimmed = missionGoalInput.trim();
        if (!trimmed || missionBusy) return;
        setMissionBusy(true);
        setMissionError("");
        try {
            const res = await api.post("/api/v1/missions/start", {
                goal: trimmed,
                ...(selectedFileProjectId ? { projectId: Number(selectedFileProjectId) } : {}),
                ...(workspaceSessionId ? { workspaceSessionId } : {}),
                autoAdvance: true
            });
            if (!res.data?.ok) {
                throw new Error(res.data?.message || "Could not start mission.");
            }
            setMissionGoalInput("");
            await refreshMissions();
        } catch (err) {
            setMissionError(err.response?.data?.message || err.message || "Mission start failed.");
        } finally {
            setMissionBusy(false);
        }
    };

    const handleMissionAction = async (missionId, action) => {
        if (!missionId || missionBusy) return;
        setMissionBusy(true);
        setMissionError("");
        try {
            await api.post(`/api/v1/missions/${encodeURIComponent(missionId)}/${action}`);
            await refreshMissions();
        } catch (err) {
            setMissionError(err.response?.data?.message || err.message || `Mission ${action} failed.`);
        } finally {
            setMissionBusy(false);
        }
    };

    const handleRespondToBlocker = async (blocker, confirmedExternal) => {
        if (!blocker?.mission_id || missionBusy) return;
        setMissionBusy(true);
        setMissionError("");
        try {
            const rawInput = blockerInputs[blocker.mission_id] || "";
            const inputs = {};
            if (blocker.blocker_code === "MISSING_PROFILE_INFO" && rawInput.trim()) {
                if (Number.isFinite(Number(rawInput.trim()))) {
                    inputs.hourly_rate = Number(rawInput.trim());
                } else {
                    inputs.skills = rawInput.split(",").map((s) => s.trim()).filter(Boolean);
                }
            }
            await api.post(`/api/v1/missions/${encodeURIComponent(blocker.mission_id)}/respond`, {
                blockerCode: blocker.blocker_code,
                inputs,
                confirmedExternalAction: Boolean(confirmedExternal),
                maskedAccount: confirmedExternal && rawInput.trim() ? rawInput.trim() : "verified"
            });
            await refreshMissions();
        } catch (err) {
            setMissionError(err.response?.data?.message || err.message || "Could not resume mission.");
        } finally {
            setMissionBusy(false);
        }
    };

    const handleApproveMissionSubmission = async (mission) => {
        const approval = mission?.pending_approval;
        if (!mission?.mission_id || !approval?.approval_id || missionBusy) return;
        setMissionBusy(true);
        setMissionError("");
        try {
            await api.post(`/api/v1/missions/${encodeURIComponent(mission.mission_id)}/approve-submission`, {
                approvalId: approval.approval_id,
                expectedPayloadHash: approval.payload_hash,
                note: "Approved in Needs-You Workspace"
            });
            await refreshMissions();
        } catch (err) {
            setMissionError(err.response?.data?.message || err.message || "Submission approval failed.");
        } finally {
            setMissionBusy(false);
        }
    };

    const handleFileSearch = async (e) => {
        if (e && typeof e.preventDefault === "function") e.preventDefault();
        const trimmed = fileQuery.trim();
        if (!trimmed && fileSearchMode !== "directory") {
            setFileSearchError("Enter a filename, symbol, or code snippet to search.");
            return;
        }
        if (fileSearchAbortRef.current) {
            fileSearchAbortRef.current.abort();
        }
        const controller = new AbortController();
        fileSearchAbortRef.current = controller;
        const generatedId = "ui-" + Date.now();
        setFileSearchId(generatedId);
        setFileSearching(true);
        setFileSearchError("");
        setFileIdeMessage("");
        setFilePreview(null);
        try {
            if (fileSearchMode === "directory") {
                const res = await api.post(
                    "/api/v1/project-files/list-directory",
                    {
                        relativeDirectory: trimmed || ".",
                        ...(selectedFileProjectId ? { projectId: Number(selectedFileProjectId) } : {}),
                        ...(workspaceSessionId ? { workspaceSessionId } : {})
                    },
                    { signal: controller.signal }
                );
                const data = res.data || {};
                if (!data.ok) {
                    throw new Error(data.message || "Directory listing failed.");
                }
                setFileSearchRoot(data.project_root || "");
                setFileSearchProjectName(data.project_name || "");
                setFileSearchSource(data.resolution_source || "");
                setFileDirectoryListing(data);
                setFileSearchResults([]);
            } else {
                const res = await api.post(
                    "/api/v1/project-files/search",
                    {
                        query: trimmed,
                        searchMode: fileSearchMode,
                        limit: 25,
                        searchId: generatedId,
                        ...(selectedFileProjectId ? { projectId: Number(selectedFileProjectId) } : {}),
                        ...(workspaceSessionId ? { workspaceSessionId } : {})
                    },
                    { signal: controller.signal }
                );
                const data = res.data || {};
                if (!data.ok) {
                    throw new Error(data.message || "Project file search failed.");
                }
                setFileSearchRoot(data.project_root || "");
                setFileSearchProjectName(data.project_name || "");
                setFileSearchSource(data.resolution_source || "");
                setFileDirectoryListing(null);
                setFileSearchResults(Array.isArray(data.matches) ? data.matches : []);
            }
        } catch (err) {
            if (err?.name === "CanceledError" || err?.code === "ERR_CANCELED") {
                setFileSearchError("Search cancelled.");
            } else {
                setFileSearchError(err.response?.data?.message || err.message || "File search failed.");
            }
        } finally {
            if (fileSearchAbortRef.current === controller) {
                fileSearchAbortRef.current = null;
            }
            setFileSearching(false);
        }
    };

    const handleCancelFileSearch = async () => {
        if (fileSearchAbortRef.current) {
            fileSearchAbortRef.current.abort();
        }
        if (fileSearchId) {
            try {
                await api.post(`/api/v1/project-files/cancel/${encodeURIComponent(fileSearchId)}`);
            } catch {
                // ignore cancellation endpoint errors
            }
        }
        setFileSearching(false);
    };

    const handlePreviewProjectFile = async (relativePath, lineNumber) => {
        setFileSearchError("");
        setFileIdeMessage("");
        setFileHighlightLine(lineNumber ? Number(lineNumber) : null);
        try {
            const targetLine = lineNumber ? Number(lineNumber) : 1;
            const startLine = targetLine > 220 ? targetLine - 50 : 1;
            const res = await api.post("/api/v1/project-files/read", {
                relativePath,
                startLine,
                endLine: startLine + 249,
                ...(selectedFileProjectId ? { projectId: Number(selectedFileProjectId) } : {}),
                ...(workspaceSessionId ? { workspaceSessionId } : {})
            });
            if (!res.data?.ok) {
                throw new Error(res.data?.message || "Could not preview file.");
            }
            setFilePreview(res.data);
            if (!fileSearchRoot && res.data.project_id) {
                setFileSearchRoot(res.data.canonical_path ? res.data.canonical_path.replace(/[\\/][^\\/]+$/, "") : "");
            }
        } catch (err) {
            setFileSearchError(err.response?.data?.message || err.message || "File preview failed.");
        }
    };

    const handleQuickDirectoryOpen = async (relativeDirectory) => {
        setFileSearchMode("directory");
        setFileQuery(relativeDirectory || ".");
        setFileSearchError("");
        try {
            const res = await api.post("/api/v1/project-files/list-directory", {
                relativeDirectory: relativeDirectory || ".",
                ...(selectedFileProjectId ? { projectId: Number(selectedFileProjectId) } : {}),
                ...(workspaceSessionId ? { workspaceSessionId } : {})
            });
            const data = res.data || {};
            if (data.ok) {
                setFileSearchRoot(data.project_root || "");
                setFileSearchProjectName(data.project_name || "");
                setFileSearchSource(data.resolution_source || "");
                setFileDirectoryListing(data);
                setFileSearchResults([]);
            }
        } catch (err) {
            setFileSearchError(err.response?.data?.message || err.message || "Directory listing failed.");
        }
    };

    const handleQuickSearchMatch = async (query, searchMode = "filename") => {
        setFileSearchError("");
        try {
            const res = await api.post("/api/v1/project-files/search", {
                query,
                searchMode,
                limit: 10,
                ...(selectedFileProjectId ? { projectId: Number(selectedFileProjectId) } : {}),
                ...(workspaceSessionId ? { workspaceSessionId } : {})
            });
            const data = res.data || {};
            if (!data.ok) return null;
            setFileSearchRoot(data.project_root || "");
            setFileSearchProjectName(data.project_name || "");
            setFileSearchSource(data.resolution_source || "");
            setFileSearchResults(Array.isArray(data.matches) ? data.matches : []);
            return Array.isArray(data.matches) && data.matches.length > 0 ? data.matches[0] : null;
        } catch (err) {
            setFileSearchError(err.response?.data?.message || err.message || "File search failed.");
            return null;
        }
    };

    const handleOpenInIntelliJ = async (relativePath, lineNumber) => {
        setFileIdeMessage("");
        setFileSearchError("");
        try {
            const checkRes = await api.post("/api/v1/project-files/open-check", {
                relativePath,
                lineNumber,
                ...(selectedFileProjectId ? { projectId: Number(selectedFileProjectId) } : {}),
                ...(workspaceSessionId ? { workspaceSessionId } : {})
            });
            const verified = checkRes.data || {};
            if (!verified.ok || !verified.canonical_path) {
                throw new Error(verified.message || "File could not be verified inside project root.");
            }
            const openResp = await fetch("http://127.0.0.1:38476/intellij/open", {
                method: "POST",
                headers: { "Content-Type": "application/json" },
                body: JSON.stringify({
                    filePath: verified.canonical_path,
                    ...(verified.project_root ? { expected_project_root: verified.project_root } : {}),
                    ...(lineNumber ? { line: Number(lineNumber) } : {})
                })
            });
            const openData = await openResp.json().catch(() => ({}));
            if (!openResp.ok || openData.ok === false) {
                const fallbackMsg = openData.status === "stale_project_context"
                    ? "Active IntelliJ project root does not match the authorized AIForge project."
                    : "IntelliJ is disconnected; read-only preview remains available.";
                setFileIdeMessage(openData.error || openData.message || fallbackMsg);
                return;
            }
            setFileIdeMessage(`Opened ${verified.relative_path}${lineNumber ? ` at line ${lineNumber}` : ""} in IntelliJ.`);
        } catch (err) {
            setFileIdeMessage(err.response?.data?.message || "IntelliJ bridge is unavailable; use Preview for read-only inspection.");
        }
    };

    const handleOpenExistingPilot = async () => {
        if (pilotBusy) return;
        setPilotBusy(true);
        setPilotError("");
        setPilotMessage("");
        try {
            const projects = await getProjects();
            const existingProject = Array.isArray(projects)
                ? projects.find(
                    (p) =>
                        Number(p?.id) === 959 ||
                        String(p?.projectPath || "").toLowerCase() === R13_PILOT_PATH.toLowerCase() ||
                        p?.name === R13_PILOT_NAME
                )
                : null;
            if (!existingProject?.id) {
                throw new Error("Existing R13 pilot project was not found.");
            }
            setPilotProjectId(existingProject.id);

            const stateRes = await api.get("/api/v1/agent-tasks/state", { params: { historyLimit: 25 } });
            const candidates = [
                stateRes.data?.active_task,
                ...(Array.isArray(stateRes.data?.history) ? stateRes.data.history : [])
            ].filter(Boolean);
            const origTask = candidates.find((t) => t?.task_id === R13_PILOT_TASK_ID)
                || candidates.find((t) => Number(t?.project_id) === Number(existingProject.id) && t?.task_type === "engineering");
            const unexpected = candidates.find((t) => t?.task_id === "17238e523c1041d888318ff29c557a9a");
            setPilotUnexpectedTask(unexpected || null);
            if (origTask?.task_id) {
                setPilotTaskId(origTask.task_id);
                setPilotTaskStatus(origTask.status || "");
                setPilotMessage("Loaded existing R13 pilot state (read-only; no duplicate created).");
            } else {
                setPilotMessage("Loaded R13 project (no active task created).");
            }
        } catch (err) {
            setPilotError(err.response?.data?.message || err.message || "Could not inspect existing R13 pilot.");
        } finally {
            setPilotBusy(false);
        }
    };

    const handleRegisterPilot = async () => {
        if (pilotBusy || pilotTaskId) return;
        setPilotBusy(true);
        setPilotError("");
        setPilotMessage("");
        try {
            let resolvedProjectId = pilotProjectId;
            if (!resolvedProjectId) {
                const projects = await getProjects();
                const existingProject = Array.isArray(projects)
                    ? projects.find(
                        (p) =>
                            String(p?.projectPath || "").toLowerCase() === R13_PILOT_PATH.toLowerCase() ||
                            p?.name === R13_PILOT_NAME
                    )
                    : null;
                if (existingProject?.id) {
                    resolvedProjectId = existingProject.id;
                } else {
                    const createdProject = await addProject(R13_PILOT_NAME, R13_PILOT_PATH);
                    resolvedProjectId = createdProject?.id || null;
                }
                if (!resolvedProjectId) {
                    throw new Error("Could not resolve pilot project ID.");
                }
                setPilotProjectId(resolvedProjectId);
            }

            const stateRes = await api.get("/api/v1/agent-tasks/state", { params: { historyLimit: 25 } });
            const candidates = [
                stateRes.data?.active_task,
                ...(Array.isArray(stateRes.data?.history) ? stateRes.data.history : [])
            ].filter(Boolean);
            const existingTask = candidates.find(
                (t) => Number(t?.project_id) === Number(resolvedProjectId) && t?.task_type === "engineering"
            );
            if (existingTask?.task_id) {
                setPilotTaskId(existingTask.task_id);
                setPilotTaskStatus(existingTask.status || "");
                setPilotMessage("Existing pilot task found (duplicate creation blocked).");
                return;
            }
            if (Number(resolvedProjectId) === 959) {
                setPilotMessage("Existing R13 pilot project 959 detected; duplicate task creation is disabled.");
                return;
            }

            const taskRes = await api.post("/api/v1/agent-tasks", {
                goal: "Implement normalize_label(value: str) -> str in pilot_app.py. Expected behavior: Strip leading and trailing whitespace. Collapse consecutive whitespace characters into one ordinary space. Convert to lowercase. Return empty string for empty/whitespace-only input. Preserve ordinary characters. No external dependencies.",
                projectId: resolvedProjectId,
                taskType: "engineering",
                engineeringPolicy: {
                    allowedPaths: ["pilot_app.py"],
                    targetFiles: ["pilot_app.py"],
                    protectedPaths: ["tests/__init__.py", "tests/test_pilot_app.py"],
                    validationProfile: "PYTHON_UNITTEST",
                    validationCommand: "python -m unittest",
                    maxFixIterations: 1,
                    requiresApproval: true,
                    allowNetwork: false,
                    allowPackageInstall: false
                }
            });
            if (!taskRes.data?.ok || !taskRes.data?.task?.task_id) {
                throw new Error(taskRes.data?.message || "Could not create pilot engineering task.");
            }
            setPilotTaskId(taskRes.data.task.task_id);
            setPilotTaskStatus(taskRes.data.task.status || "queued");
            setPilotMessage("Pilot project and engineering task registered.");
        } catch (err) {
            setPilotError(
                err.response?.data?.message ||
                err.message ||
                "Pilot setup failed."
            );
        } finally {
            setPilotBusy(false);
        }
    };

    const handleResumePilotProposal = async () => {
        if (pilotBusy) return;
        setPilotBusy(true);
        setPilotError("");
        setPilotMessage("");
        try {
            const targetId = pilotTaskId || R13_PILOT_TASK_ID;
            const res = await api.post(
                `/api/v1/agent-tasks/${encodeURIComponent(targetId)}/user-response`,
                { response: R13_PILOT_RESUME_RESPONSE }
            );
            if (!res.data?.ok) {
                throw new Error(res.data?.message || "Could not resume pilot task.");
            }
            setPilotTaskId(targetId);
            setPilotTaskStatus(res.data?.status || "queued");
            setPilotMessage("Pilot user-response submitted; task queued for proposal generation.");
        } catch (err) {
            setPilotError(
                err.response?.data?.message ||
                err.message ||
                "Pilot resume failed."
            );
        } finally {
            setPilotBusy(false);
        }
    };

    const refreshCompanionStatus = useCallback(async () => {
        try {
            const response = await api.get("/api/v1/desktop-companion/status");
            const data = response.data || {};
            const normalized = data.running
                ? "running"
                : String(data.status || "stopped").toLowerCase();
            setCompanionStatus(normalized);
        } catch (err) {
            setCompanionStatus("failed");
            setCompanionError(
                err.response?.data?.message ||
                err.message ||
                "Could not fetch Desktop Companion status."
            );
        }
    }, []);

    const refreshWorkerStatus = useCallback(async () => {
        try {
            const response = await api.get("/api/v1/voice-bridge/worker/status");
            const data = response.data || {};
            setWorkerStatus(data.running ? "running" : (data.status || "stopped"));
        } catch (err) {
            setWorkerStatus("failed");
            setWorkerError(
                err.response?.data?.message ||
                err.message ||
                "Could not fetch Autonomous Worker status."
            );
        }
    }, []);

    const refreshWorkspaceTelemetry = useCallback(async () => {
        try {
            const stateRes = await api.get("/api/v1/agent-tasks/state", { params: { historyLimit: 10 } });
            setBackendReady(true);
            const activeTask = stateRes.data?.active_task || null;
            setCurrentTaskSummary(activeTask);
            const pendingCount = Array.isArray(activeTask?.pending_approvals) ? activeTask.pending_approvals.length : 0;
            setPendingApprovalCount(pendingCount);
            if (stateRes.data?.autonomy_mode) {
                setAutonomyMode(stateRes.data.autonomy_mode);
            }
        } catch {
            setBackendReady(false);
        }
        try {
            const autoRes = await api.get("/api/v1/workspace/autonomy");
            if (autoRes.data?.mode) {
                setAutonomyMode(autoRes.data.mode);
            }
        } catch {
            // Keep default BALANCED_AUTONOMY display if endpoint unavailable.
        }
    }, []);

    useEffect(() => {
        const timer = window.setTimeout(() => {
            void refreshCompanionStatus();
            void refreshWorkerStatus();
            void refreshWorkspaceTelemetry();
        }, 0);
        return () => window.clearTimeout(timer);
    }, [refreshCompanionStatus, refreshWorkerStatus, refreshWorkspaceTelemetry]);

    const handleStartVoiceWorkspace = async () => {
        if (workspaceOpBusy || workspaceState === "RUNNING") return;
        const gen = ++workspaceOpGenRef.current;
        setWorkspaceOpBusy(true);
        setWorkspaceState("STARTING");
        setWorkspaceError("");
        let startedCompanion = false;
        let startedVoice = false;
        let startedWorker = false;
        let startedSessionId = "";

        try {
            // 1. Verify Backend readiness
            await api.get("/api/v1/agent-tasks/state", { params: { historyLimit: 10 } });
            if (workspaceOpGenRef.current !== gen) return;
            setBackendReady(true);

            // 2-3. Start Desktop Companion and verify listener/bridge
            const compStart = await api.post("/api/v1/desktop-companion/start");
            if (!compStart.data?.success) {
                throw new Error(compStart.data?.message || "Desktop Companion failed to start.");
            }
            startedCompanion = true;
            const compCheck = await api.get("/api/v1/desktop-companion/status");
            if (!compCheck.data?.running) {
                throw new Error("Desktop Companion listener is not ready.");
            }
            setCompanionStatus("running");

            // 4-5. Start Gemini Live Voice and verify session
            await startVoiceSession();
            if (workspaceOpGenRef.current !== gen) return;
            const voiceCheck = await api.get("/api/v1/voice-bridge/status");
            if (!voiceCheck.data?.running) {
                throw new Error("Voice Bridge session failed readiness verification.");
            }
            startedVoice = true;

            // 6-7. Start Workspace Session & Autonomous Worker in restricted workspace mode
            const sessRes = await api.post("/api/v1/workspace/session/start");
            startedSessionId = sessRes.data?.session_id || "";
            setWorkspaceSessionId(startedSessionId);
            setAuthorizedTaskCount(Number(sessRes.data?.authorized_task_count || 0));

            const workStart = await api.post("/api/v1/voice-bridge/worker/start", {
                workspaceSessionId: startedSessionId
            });
            if (!workStart.data?.success) {
                throw new Error(workStart.data?.message || "Autonomous Worker failed to start.");
            }
            startedWorker = true;
            const workCheck = await api.get("/api/v1/voice-bridge/worker/status");
            if (!workCheck.data?.running) {
                throw new Error("Autonomous Worker is not running after startup.");
            }
            setWorkerStatus("running");

            if (workspaceOpGenRef.current === gen) {
                setWorkspaceState("RUNNING");
            }
        } catch (err) {
            if (startedSessionId) {
                try { await api.post("/api/v1/workspace/session/stop", { sessionId: startedSessionId }); } catch { /* ignore */ }
            }
            if (startedWorker) {
                try { await api.post("/api/v1/voice-bridge/worker/stop"); } catch { /* ignore */ }
                setWorkerStatus("stopped");
            }
            if (startedVoice) {
                try { await stopVoiceSession(); } catch { /* ignore */ }
            }
            if (startedCompanion) {
                try { await api.post("/api/v1/desktop-companion/stop"); } catch { /* ignore */ }
                setCompanionStatus("stopped");
            }
            setWorkspaceSessionId("");
            setWorkspaceState("DEGRADED");
            setWorkspaceError(err.response?.data?.message || err.message || "Unified Voice Workspace startup failed.");
        } finally {
            if (workspaceOpGenRef.current === gen) {
                setWorkspaceOpBusy(false);
            }
        }
    };

    const handleStopVoiceWorkspace = async () => {
        if (workspaceOpBusy || workspaceState === "STOPPED") return;
        const gen = ++workspaceOpGenRef.current;
        setWorkspaceOpBusy(true);
        setWorkspaceState("STOPPING");
        setWorkspaceError("");
        try {
            if (workspaceSessionId) {
                try { await api.post("/api/v1/workspace/session/stop", { sessionId: workspaceSessionId }); } catch { /* ignore */ }
            }
            setWorkspaceSessionId("");
            setAuthorizedTaskCount(0);
            try { await api.post("/api/v1/voice-bridge/worker/stop"); } catch { /* ignore */ }
            setWorkerStatus("stopped");
            try { await stopVoiceSession(); } catch { /* ignore */ }
            try { await api.post("/api/v1/desktop-companion/stop"); } catch { /* ignore */ }
            setCompanionStatus("stopped");
            if (workspaceOpGenRef.current === gen) {
                setWorkspaceState("STOPPED");
            }
        } finally {
            if (workspaceOpGenRef.current === gen) {
                setWorkspaceOpBusy(false);
            }
        }
    };

    const handleStartCompanion = async () => {
        if (companionBusy || companionStatus === "running") return;
        setCompanionBusy(true);
        setCompanionStatus("starting");
        setCompanionError("");
        setCompanionMessage("");
        try {
            const response = await api.post("/api/v1/desktop-companion/start");
            const data = response.data || {};
            if (!data.success) {
                throw new Error(data.message || "Desktop Companion could not start.");
            }
            setCompanionStatus(data.running ? "running" : "stopped");
            setCompanionMessage(data.message || "Desktop Companion started.");
        } catch (err) {
            setCompanionStatus("failed");
            setCompanionError(
                err.response?.data?.message ||
                err.message ||
                "Could not start Desktop Companion."
            );
        } finally {
            setCompanionBusy(false);
        }
    };

    const handleStopCompanion = async () => {
        if (companionBusy || companionStatus === "stopped") return;
        setCompanionBusy(true);
        setCompanionStatus("stopping");
        setCompanionError("");
        setCompanionMessage("");
        try {
            const response = await api.post("/api/v1/desktop-companion/stop");
            const data = response.data || {};
            if (!data.success) {
                throw new Error(data.message || "Desktop Companion could not stop.");
            }
            setCompanionStatus(data.running ? "running" : "stopped");
            setCompanionMessage(data.message || "Desktop Companion stopped.");
        } catch (err) {
            setCompanionStatus("failed");
            setCompanionError(
                err.response?.data?.message ||
                err.message ||
                "Could not stop Desktop Companion."
            );
        } finally {
            setCompanionBusy(false);
        }
    };

    const handleStartWorker = async () => {
        if (workerBusy || workerStatus === "running") return;
        if (!workspaceSessionId) {
            setWorkerStatus("failed");
            setWorkerError("Start Unified Voice Workspace first to authorize a workspace session.");
            return;
        }
        setWorkerBusy(true);
        setWorkerStatus("starting");
        setWorkerError("");
        setWorkerMessage("");
        try {
            const response = await api.post("/api/v1/voice-bridge/worker/start", {
                workspaceSessionId
            });
            const data = response.data || {};
            if (!data.success) {
                throw new Error(data.message || "Autonomous Worker could not start.");
            }
            try {
                window.sessionStorage?.removeItem("aiforge.worker.intentionalStop");
            } catch {
                // Ignore storage errors in restricted contexts.
            }
            setWorkerStatus(data.running ? "running" : (data.status || "running"));
            setWorkerMessage(data.message || "Autonomous Worker started.");
        } catch (err) {
            setWorkerStatus("failed");
            setWorkerError(
                err.response?.data?.message ||
                err.message ||
                "Could not start Autonomous Worker."
            );
        } finally {
            setWorkerBusy(false);
        }
    };

    const handleStopWorker = async () => {
        if (workerBusy || workerStatus === "stopped") return;
        setWorkerBusy(true);
        setWorkerStatus("stopping");
        setWorkerError("");
        setWorkerMessage("");
        try {
            const response = await api.post("/api/v1/voice-bridge/worker/stop");
            const data = response.data || {};
            if (!data.success) {
                throw new Error(data.message || "Autonomous Worker could not stop.");
            }
            try {
                if (!data.running) {
                    window.sessionStorage?.setItem("aiforge.worker.intentionalStop", "1");
                }
            } catch {
                // Ignore storage errors in restricted contexts.
            }
            setWorkerStatus(data.running ? "running" : (data.status || "stopped"));
            setWorkerMessage(data.message || "Autonomous Worker stopped.");
        } catch (err) {
            setWorkerStatus("failed");
            setWorkerError(
                err.response?.data?.message ||
                err.message ||
                "Could not stop Autonomous Worker."
            );
        } finally {
            setWorkerBusy(false);
        }
    };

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
            setScreenStatus(videoTrack && videoTrack.readyState === "live" ? "FRAME_CAPTURE_READY" : "SHARE_GRANTED");

            if (videoTrack) {
                videoTrack.addEventListener(
                    "ended",
                    () => {
                        setScreenSelected(false);
                        setScreenStatus("NOT_SHARED");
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
            setScreenStatus("NOT_SHARED");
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
            setScreenStatus("NOT_SHARED");
            setIsRunning(false);

            stoppingRef.current = false;
        }

        return stopped;
    };

    // On-demand authenticated frame bridge: only captures a single frame when Voice Bridge requests one.
    useEffect(() => {
        if (!isRunning || !screenSelected || !workspaceSessionId) {
            return undefined;
        }
        let cancelled = false;
        let inFlight = false;
        const timer = window.setInterval(async () => {
            if (cancelled || inFlight) return;
            inFlight = true;
            try {
                const pendingRes = await api.get("/api/v1/voice-bridge/screen-frame/pending", {
                    params: { workspaceSessionId }
                });
                const pData = pendingRes.data || {};
                if (pData.last_delivery_status === "FRAME_DELIVERED") {
                    setScreenStatus("FRAME_DELIVERED");
                }
                if (!pData.pending || !pData.request_id) {
                    return;
                }
                const frameRes = await captureSingleFrameFromStream(screenStreamRef.current);
                if (!frameRes.ok) {
                    setScreenStatus("SCREEN_OBSERVATION_FAILED");
                    await api.post("/api/v1/voice-bridge/screen-frame/submit", {
                        workspaceSessionId,
                        requestId: pData.request_id,
                        correlationId: pData.correlation_id,
                        ok: false,
                        errorStatus: frameRes.errorStatus,
                        errorMessage: frameRes.errorMessage
                    });
                    return;
                }
                await api.post("/api/v1/voice-bridge/screen-frame/submit", {
                    workspaceSessionId,
                    requestId: pData.request_id,
                    correlationId: pData.correlation_id,
                    ok: true,
                    mimeType: frameRes.mimeType,
                    width: frameRes.width,
                    height: frameRes.height,
                    frameBase64: frameRes.frameBase64
                });
            } catch {
                // Keep polling bounded while session is active; delivery errors surface via status.
            } finally {
                inFlight = false;
            }
        }, 500);
        return () => {
            cancelled = true;
            window.clearInterval(timer);
        };
    }, [isRunning, screenSelected, workspaceSessionId]);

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

            <div data-testid="unified-workspace-panel" style={{
                width: "min(600px, 100%)",
                marginTop: "18px",
                padding: "22px",
                border: "1px solid #334155",
                borderRadius: "16px",
                background: "#0f172a"
            }}>
                <div style={{ display: "flex", justifyContent: "space-between", alignItems: "center", flexWrap: "wrap", gap: "8px" }}>
                    <h2 style={{ margin: 0, fontSize: "18px" }}>Unified Voice Workspace</h2>
                    <span data-testid="autonomy-mode-badge" style={{
                        padding: "4px 10px",
                        borderRadius: "999px",
                        fontSize: "12px",
                        fontWeight: 700,
                        background: "rgba(16, 185, 129, 0.18)",
                        color: "#34d399",
                        border: "1px solid rgba(16, 185, 129, 0.45)"
                    }}>
                        {autonomyMode === "BALANCED_AUTONOMY" ? "BALANCED AUTONOMY" : autonomyMode}
                    </span>
                </div>
                <div style={{ display: "grid", gridTemplateColumns: "1fr 1fr", gap: "8px", marginTop: "12px", fontSize: "12px", color: "#cbd5e1" }}>
                    <div>Workspace: <strong data-testid="workspace-state-label">{workspaceState}</strong></div>
                    <div>Backend: <strong>{backendReady ? "READY" : "UNAVAILABLE"}</strong></div>
                    <div>Voice: <strong>{isRunning ? "RUNNING" : "STOPPED"}</strong></div>
                    <div>Companion: <strong>{companionStatus.toUpperCase()}</strong></div>
                    <div>Worker: <strong>{workerStatus.toUpperCase()}</strong></div>
                    <div>Screen Read: <strong data-testid="screen-status-label">{screenStatus}</strong></div>
                    <div>Session: <strong>{workspaceSessionId || "NONE"}</strong></div>
                    <div>Authorized / Approvals: <strong>{authorizedTaskCount} / {pendingApprovalCount}</strong></div>
                    <div>Chrome Bridge: <strong data-testid="chrome-bridge-status">{chromeBridgeStatus}</strong></div>
                    <div>IntelliJ (8765): <strong data-testid="intellij-bridge-status">{intellijStatus === "CONNECTED" ? "CONNECTED" : "DISCONNECTED — Open IntelliJ with AIForge plugin"}</strong></div>
                    <div>Voice Mic: <strong data-testid="voice-mic-status">{micSupported ? "READY_FOR_PERMISSION" : "UNSUPPORTED_IN_ENVIRONMENT"}</strong></div>
                </div>
                {currentTaskSummary && (
                    <div style={{ marginTop: "8px", fontSize: "12px", color: "#94a3b8" }}>
                        Current Task: {currentTaskSummary.task_id} ({currentTaskSummary.status}) — Next action: {pendingApprovalCount > 0 ? "Waiting for approval" : "Automatically permitted within policy"}
                    </div>
                )}
                <div style={{ display: "flex", gap: "10px", marginTop: "14px", flexWrap: "wrap" }}>
                    <button
                        type="button"
                        data-testid="start-voice-workspace-btn"
                        disabled={workspaceOpBusy || workspaceState === "RUNNING"}
                        onClick={handleStartVoiceWorkspace}
                        style={{ padding: "10px 18px", borderRadius: "10px", border: "none", background: workspaceOpBusy || workspaceState === "RUNNING" ? "#475569" : "#10b981", color: "white", cursor: workspaceOpBusy || workspaceState === "RUNNING" ? "not-allowed" : "pointer", fontSize: "14px" }}
                    >
                        {workspaceState === "STARTING" ? "Starting Workspace..." : "Start Voice Workspace"}
                    </button>
                    <button
                        type="button"
                        data-testid="stop-voice-workspace-btn"
                        disabled={workspaceOpBusy || workspaceState === "STOPPED"}
                        onClick={handleStopVoiceWorkspace}
                        style={{ padding: "10px 18px", borderRadius: "10px", border: "none", background: workspaceOpBusy || workspaceState === "STOPPED" ? "#475569" : "#dc2626", color: "white", cursor: workspaceOpBusy || workspaceState === "STOPPED" ? "not-allowed" : "pointer", fontSize: "14px" }}
                    >
                        {workspaceState === "STOPPING" ? "Stopping Workspace..." : "Stop Voice Workspace"}
                    </button>
                </div>
                {workspaceError && <p style={{ color: "#f87171", marginTop: "8px", fontSize: "12px" }}>{workspaceError}</p>}
            </div>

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

            <div style={{
                width: "min(600px, 100%)",
                marginTop: "20px",
                padding: "22px",
                border: "1px solid #374151",
                borderRadius: "16px",
                textAlign: "center"
            }}>
                <h3 style={{ marginTop: 0 }}>Desktop Companion Controls</h3>
                <p
                    data-testid="companion-status-label"
                    style={{
                        color: companionStatus === "running"
                            ? "#34d399"
                            : companionStatus === "failed"
                                ? "#f87171"
                                : "#fbbf24"
                    }}
                >
                    Companion Status: {companionStatus}
                </p>
                <div style={{ display: "flex", gap: "12px", justifyContent: "center", flexWrap: "wrap" }}>
                    <button
                        type="button"
                        data-testid="start-companion-btn"
                        onClick={handleStartCompanion}
                        disabled={companionBusy || companionStatus === "running"}
                        style={{
                            padding: "10px 18px",
                            borderRadius: "10px",
                            border: "none",
                            background: companionBusy || companionStatus === "running" ? "#475569" : "#269b82",
                            color: "white",
                            cursor: companionBusy || companionStatus === "running" ? "not-allowed" : "pointer",
                            fontSize: "14px"
                        }}
                    >
                        {companionStatus === "starting" ? "Starting Companion..." : "Start Companion"}
                    </button>
                    <button
                        type="button"
                        data-testid="stop-companion-btn"
                        onClick={handleStopCompanion}
                        disabled={companionBusy || companionStatus === "stopped"}
                        style={{
                            padding: "10px 18px",
                            borderRadius: "10px",
                            border: "none",
                            background: companionBusy || companionStatus === "stopped" ? "#475569" : "#dc2626",
                            color: "white",
                            cursor: companionBusy || companionStatus === "stopped" ? "not-allowed" : "pointer",
                            fontSize: "14px"
                        }}
                    >
                        {companionStatus === "stopping" ? "Stopping Companion..." : "Stop Companion"}
                    </button>
                </div>
                {companionMessage && (
                    <p style={{ color: "#34d399", marginTop: "12px", fontSize: "13px" }}>
                        {companionMessage}
                    </p>
                )}
                {companionError && (
                    <p style={{ color: "#f87171", marginTop: "12px", fontSize: "13px" }}>
                        {companionError}
                    </p>
                )}
            </div>

            <div style={{
                width: "min(600px, 100%)",
                marginTop: "20px",
                padding: "22px",
                border: "1px solid #374151",
                borderRadius: "16px",
                textAlign: "center"
            }}>
                <h3 style={{ marginTop: 0 }}>Autonomous Worker Controls</h3>
                <p
                    data-testid="worker-status-label"
                    style={{
                        color: workerStatus === "running"
                            ? "#34d399"
                            : workerStatus === "failed"
                                ? "#f87171"
                                : "#fbbf24"
                    }}
                >
                    Worker Status: {workerStatus}
                </p>
                <div style={{ display: "flex", gap: "12px", justifyContent: "center", flexWrap: "wrap" }}>
                    <button
                        type="button"
                        data-testid="start-worker-btn"
                        onClick={handleStartWorker}
                        disabled={workerBusy || workerStatus === "running"}
                        style={{
                            padding: "10px 18px",
                            borderRadius: "10px",
                            border: "none",
                            background: workerBusy || workerStatus === "running" ? "#475569" : "#269b82",
                            color: "white",
                            cursor: workerBusy || workerStatus === "running" ? "not-allowed" : "pointer",
                            fontSize: "14px"
                        }}
                    >
                        {workerStatus === "starting" ? "Starting Worker..." : "Start Worker"}
                    </button>
                    <button
                        type="button"
                        data-testid="stop-worker-btn"
                        onClick={handleStopWorker}
                        disabled={workerBusy || workerStatus === "stopped"}
                        style={{
                            padding: "10px 18px",
                            borderRadius: "10px",
                            border: "none",
                            background: workerBusy || workerStatus === "stopped" ? "#475569" : "#dc2626",
                            color: "white",
                            cursor: workerBusy || workerStatus === "stopped" ? "not-allowed" : "pointer",
                            fontSize: "14px"
                        }}
                    >
                        {workerStatus === "stopping" ? "Stopping Worker..." : "Stop Worker"}
                    </button>
                </div>
                {workerMessage && (
                    <p style={{ color: "#34d399", marginTop: "12px", fontSize: "13px" }}>
                        {workerMessage}
                    </p>
                )}
                {workerError && (
                    <p style={{ color: "#f87171", marginTop: "12px", fontSize: "13px" }}>
                        {workerError}
                    </p>
                )}
            </div>

            <div data-testid="file-intelligence-card" style={{
                maxWidth: "780px",
                margin: "20px auto 0",
                padding: "20px",
                borderRadius: "16px",
                background: "#111936",
                border: "1px solid #26335e"
            }}>
                <h2 style={{ margin: "0 0 8px", fontSize: "18px", color: "#e2e8f0" }}>
                    AIForge Native Code Workspace (IntelliJ Optional)
                </h2>
                <div style={{ display: "flex", gap: "8px", alignItems: "center", flexWrap: "wrap", marginBottom: "8px" }}>
                    <label style={{ fontSize: "12px", color: "#cbd5e1" }}>
                        Authorized Project:{" "}
                        <select
                            data-testid="file-project-select"
                            value={selectedFileProjectId}
                            onChange={(e) => {
                                setSelectedFileProjectId(e.target.value);
                                setFileSearchResults([]);
                                setFileDirectoryListing(null);
                                setFilePreview(null);
                                setFileSearchRoot("");
                                setFileSearchProjectName("");
                                setFileSearchSource("");
                            }}
                            style={{ padding: "5px 8px", borderRadius: "6px", border: "1px solid #334155", background: "#0f172a", color: "#e2e8f0", fontSize: "12px" }}
                        >
                            <option value="">Auto (Active / Most Recent)</option>
                            {authorizedProjects.map((p) => (
                                <option key={p.id} value={String(p.id)}>
                                    {p.name}{String(p.name || "").includes("Pilot") ? " (Pilot Sandbox)" : ""} — #{p.id}
                                </option>
                            ))}
                        </select>
                    </label>
                </div>
                <p data-testid="file-active-project-info" style={{ margin: "0 0 12px", fontSize: "13px", color: "#94a3b8" }}>
                    Search project files by symbol, content, filename, or directory without starting tasks or modifying files.
                    {fileSearchProjectName ? ` Active: ${fileSearchProjectName}${String(fileSearchProjectName).includes("Pilot") ? " (Pilot Sandbox)" : ""}` : ""}
                    {fileSearchRoot ? ` | Root: ${fileSearchRoot}` : ""}
                    {fileSearchSource ? ` | Authorized (${fileSearchSource})` : ""}
                </p>
                <form onSubmit={handleFileSearch} style={{ display: "flex", gap: "8px", flexWrap: "wrap" }}>
                    <input
                        type="text"
                        data-testid="file-search-input"
                        value={fileQuery}
                        onChange={(e) => setFileQuery(e.target.value)}
                        placeholder="e.g. capture_desktop_frame, VoiceBridgeProcessService.java, backend/backend"
                        style={{
                            flex: "1 1 260px",
                            padding: "8px 12px",
                            borderRadius: "8px",
                            border: "1px solid #334155",
                            background: "#0f172a",
                            color: "#e2e8f0",
                            fontSize: "13px"
                        }}
                    />
                    <select
                        data-testid="file-search-mode"
                        value={fileSearchMode}
                        onChange={(e) => setFileSearchMode(e.target.value)}
                        style={{
                            padding: "8px 10px",
                            borderRadius: "8px",
                            border: "1px solid #334155",
                            background: "#0f172a",
                            color: "#e2e8f0",
                            fontSize: "13px"
                        }}
                    >
                        <option value="symbol">Symbol</option>
                        <option value="content">Content</option>
                        <option value="filename">Filename</option>
                        <option value="directory">Directory</option>
                    </select>
                    <button
                        type="submit"
                        data-testid="file-search-btn"
                        disabled={fileSearching}
                        style={{
                            padding: "8px 14px",
                            borderRadius: "8px",
                            border: "none",
                            background: fileSearching ? "#475569" : "#3b82f6",
                            color: "white",
                            cursor: fileSearching ? "not-allowed" : "pointer",
                            fontSize: "13px"
                        }}
                    >
                        {fileSearching ? "Searching..." : "Search"}
                    </button>
                    {fileSearching && (
                        <button
                            type="button"
                            data-testid="file-search-cancel-btn"
                            onClick={handleCancelFileSearch}
                            style={{
                                padding: "8px 14px",
                                borderRadius: "8px",
                                border: "none",
                                background: "#dc2626",
                                color: "white",
                                cursor: "pointer",
                                fontSize: "13px"
                            }}
                        >
                            Cancel
                        </button>
                    )}
                </form>
                {fileSearchError && (
                    <p data-testid="file-search-error" style={{ color: "#f87171", marginTop: "10px", fontSize: "13px" }}>
                        {fileSearchError}
                    </p>
                )}
                {fileIdeMessage && (
                    <p data-testid="file-ide-message" style={{ color: "#38bdf8", marginTop: "10px", fontSize: "13px" }}>
                        {fileIdeMessage}
                    </p>
                )}
                {!fileSearching && fileDirectoryListing && (
                    <div data-testid="file-directory-results" style={{ marginTop: "12px", fontSize: "12px", color: "#cbd5e1" }}>
                        <div><strong>Directory:</strong> {fileDirectoryListing.relative_directory}</div>
                        <div style={{ marginTop: "4px", display: "flex", gap: "6px", flexWrap: "wrap", alignItems: "center" }}>
                            <strong>Folders:</strong>
                            {(fileDirectoryListing.folders || []).length === 0 ? "None" : (fileDirectoryListing.folders || []).map((f) => {
                                const nextDir = fileDirectoryListing.relative_directory === "." ? f : `${fileDirectoryListing.relative_directory}/${f}`;
                                return (
                                    <button
                                        key={f}
                                        type="button"
                                        onClick={() => handleQuickDirectoryOpen(nextDir)}
                                        style={{ padding: "2px 6px", borderRadius: "4px", border: "1px solid #334155", background: "#0f172a", color: "#93c5fd", cursor: "pointer", fontSize: "11px" }}
                                    >
                                        {f}/
                                    </button>
                                );
                            })}
                        </div>
                        <div style={{ marginTop: "6px", display: "flex", gap: "6px", flexWrap: "wrap", alignItems: "center" }}>
                            <strong>Files:</strong>
                            {(fileDirectoryListing.files || []).length === 0 ? "None" : (fileDirectoryListing.files || []).map((f) => {
                                const fileRel = fileDirectoryListing.relative_directory === "." ? f : `${fileDirectoryListing.relative_directory}/${f}`;
                                return (
                                    <button
                                        key={f}
                                        type="button"
                                        onClick={() => handlePreviewProjectFile(fileRel, 1)}
                                        style={{ padding: "2px 6px", borderRadius: "4px", border: "1px solid #334155", background: "#0f172a", color: "#e2e8f0", cursor: "pointer", fontSize: "11px" }}
                                    >
                                        {f}
                                    </button>
                                );
                            })}
                        </div>
                    </div>
                )}
                {!fileSearching && fileSearchResults.length === 0 && !fileDirectoryListing && fileQuery.trim() && !fileSearchError && (
                    <p data-testid="file-search-empty" style={{ color: "#94a3b8", marginTop: "10px", fontSize: "13px" }}>
                        No verified matches found.
                    </p>
                )}
                {fileSearchResults.length > 0 && (
                    <div data-testid="file-search-results" style={{ marginTop: "12px", display: "flex", flexDirection: "column", gap: "8px" }}>
                        {fileSearchResults.map((m, idx) => (
                            <div key={`${m.relative_path}:${m.line_number}:${idx}`} style={{
                                padding: "10px",
                                borderRadius: "8px",
                                background: "#0f172a",
                                border: "1px solid #1e293b",
                                fontSize: "12px"
                            }}>
                                <div style={{ display: "flex", justifyContent: "space-between", alignItems: "center", gap: "8px", flexWrap: "wrap" }}>
                                    <span style={{ color: "#e2e8f0", fontFamily: "monospace" }}>
                                        {m.relative_path}:{m.line_number} ({m.classification || m.match_type})
                                    </span>
                                    <span style={{ display: "flex", gap: "6px" }}>
                                        <button
                                            type="button"
                                            onClick={() => handlePreviewProjectFile(m.relative_path, m.line_number)}
                                            style={{ padding: "4px 8px", borderRadius: "6px", border: "1px solid #334155", background: "#1e293b", color: "#e2e8f0", cursor: "pointer", fontSize: "11px" }}
                                        >
                                            Preview
                                        </button>
                                        <button
                                            type="button"
                                            onClick={() => handleOpenInIntelliJ(m.relative_path, m.line_number)}
                                            style={{ padding: "4px 8px", borderRadius: "6px", border: "none", background: "#2563eb", color: "white", cursor: "pointer", fontSize: "11px" }}
                                        >
                                            Open in IntelliJ
                                        </button>
                                    </span>
                                </div>
                                {m.snippet && (
                                    <pre style={{ margin: "6px 0 0", color: "#94a3b8", whiteSpace: "pre-wrap", fontSize: "11px" }}>
                                        {m.snippet}
                                    </pre>
                                )}
                            </div>
                        ))}
                    </div>
                )}
                <div data-testid="file-preview-panel">
                    <ProjectWorkspaceEditor
                        selectedFileProjectId={selectedFileProjectId}
                    workspaceSessionId={workspaceSessionId}
                    fileSearchRoot={fileSearchRoot}
                    fileSearchProjectName={fileSearchProjectName}
                    intellijStatus={intellijStatus}
                    filePreview={filePreview}
                    highlightLine={fileHighlightLine}
                    onOpenFile={handlePreviewProjectFile}
                    onNavigateMatch={(match) => handlePreviewProjectFile(match.relative_path, match.line_number || 1)}
                    onSearchSymbolOrFile={handleQuickSearchMatch}
                    onOpenInIntelliJ={handleOpenInIntelliJ}
                    />
                </div>
            </div>

            <div data-testid="needs-you-workspace" style={{
                width: "min(600px, 100%)",
                margin: "20px auto 0",
                padding: "20px",
                borderRadius: "16px",
                background: "#111936",
                border: "1px solid #26335e"
            }}>
                <div style={{ display: "flex", justifyContent: "space-between", alignItems: "center", gap: "8px", marginBottom: "8px" }}>
                    <h2 style={{ margin: 0, fontSize: "18px", color: "#e2e8f0" }}>
                        Persistent Missions &amp; Needs-You Workspace
                    </h2>
                    <button
                        type="button"
                        data-testid="mission-refresh-btn"
                        onClick={refreshMissions}
                        style={{ padding: "5px 10px", borderRadius: "8px", border: "1px solid #334155", background: "#1e293b", color: "#e2e8f0", cursor: "pointer", fontSize: "12px" }}
                    >
                        Refresh
                    </button>
                </div>
                <form onSubmit={handleStartMission} style={{ display: "flex", gap: "8px", flexWrap: "wrap", marginBottom: "12px" }}>
                    <input
                        type="text"
                        data-testid="mission-goal-input"
                        value={missionGoalInput}
                        onChange={(e) => setMissionGoalInput(e.target.value)}
                        placeholder="e.g. Find suitable freelance work and prepare applications."
                        style={{ flex: "1 1 260px", padding: "8px 12px", borderRadius: "8px", border: "1px solid #334155", background: "#0f172a", color: "#e2e8f0", fontSize: "13px" }}
                    />
                    <button
                        type="submit"
                        data-testid="mission-start-btn"
                        disabled={missionBusy}
                        style={{ padding: "8px 14px", borderRadius: "8px", border: "none", background: "#2563eb", color: "white", cursor: "pointer", fontSize: "13px" }}
                    >
                        {missionBusy ? "Working..." : "Start Mission"}
                    </button>
                </form>
                {missionError && (
                    <p data-testid="mission-error" style={{ color: "#f87171", fontSize: "12px", marginBottom: "10px" }}>
                        {missionError}
                    </p>
                )}
                {needsYouBlockers.length > 0 && (
                    <div data-testid="needs-you-list" style={{ marginBottom: "14px", display: "flex", flexDirection: "column", gap: "8px" }}>
                        <div style={{ fontSize: "13px", fontWeight: 600, color: "#fbbf24" }}>Needs Your Action</div>
                        {needsYouBlockers.map((b, idx) => (
                            <div key={`${b.mission_id}:${b.blocker_code}:${idx}`} data-testid="needs-you-card" style={{ padding: "10px", borderRadius: "8px", background: "#1e1b2e", border: "1px solid #f59e0b" }}>
                                <div style={{ fontSize: "12px", color: "#fde68a" }}>
                                    <strong>{b.blocker_code}</strong> — Mission <code>{b.mission_id}</code> (Checkpoint: {b.checkpoint_stage})
                                </div>
                                <div style={{ fontSize: "12px", color: "#e2e8f0", marginTop: "4px" }}>{b.reason}</div>
                                <div style={{ fontSize: "12px", color: "#94a3b8", marginTop: "2px" }}>{b.needed_input}</div>
                                {b.secure_action_url && (
                                    <div style={{ marginTop: "6px" }}>
                                        <a href={b.secure_action_url} target="_blank" rel="noreferrer" style={{ color: "#38bdf8", fontSize: "12px" }}>
                                            Open Official Verification Page
                                        </a>
                                    </div>
                                )}
                                {b.blocker_code !== "APPROVAL_REQUIRED" && (
                                    <div style={{ display: "flex", gap: "6px", marginTop: "8px", flexWrap: "wrap" }}>
                                        <input
                                            type="text"
                                            value={blockerInputs[b.mission_id] || ""}
                                            onChange={(e) => setBlockerInputs((prev) => ({ ...prev, [b.mission_id]: e.target.value }))}
                                            placeholder={b.blocker_code === "MISSING_PROFILE_INFO" ? "Enter hourly rate or comma-separated skills" : "Optional masked ref (e.g. ****4821)"}
                                            style={{ flex: "1 1 180px", padding: "6px 8px", borderRadius: "6px", border: "1px solid #334155", background: "#0f172a", color: "#e2e8f0", fontSize: "12px" }}
                                        />
                                        <button
                                            type="button"
                                            data-testid="needs-you-resume-btn"
                                            onClick={() => handleRespondToBlocker(b, true)}
                                            style={{ padding: "6px 10px", borderRadius: "6px", border: "none", background: "#10b981", color: "white", cursor: "pointer", fontSize: "12px" }}
                                        >
                                            Confirm &amp; Resume Same Mission
                                        </button>
                                    </div>
                                )}
                            </div>
                        ))}
                    </div>
                )}
                {activeMissions.length > 0 && (
                    <div data-testid="active-missions-list" style={{ display: "flex", flexDirection: "column", gap: "8px", marginBottom: "12px" }}>
                        <div style={{ fontSize: "13px", fontWeight: 600, color: "#93c5fd" }}>Missions In Progress</div>
                        {activeMissions.map((m) => (
                            <div key={m.mission_id} data-testid="mission-card" style={{ padding: "10px", borderRadius: "8px", background: "#0f172a", border: "1px solid #1e293b", fontSize: "12px" }}>
                                <div style={{ display: "flex", justifyContent: "space-between", gap: "8px", flexWrap: "wrap" }}>
                                    <span style={{ color: "#e2e8f0", fontWeight: 600 }}>{m.goal}</span>
                                    <span style={{ color: "#38bdf8" }}>{m.status}</span>
                                </div>
                                <div style={{ color: "#94a3b8", marginTop: "4px" }}>{m.current_activity}</div>
                                <div style={{ color: "#64748b", marginTop: "2px" }}>
                                    Provider: {m.active_discovery_provider || "None"} | Websites: {(m.websites_searched || []).map((w) => w.domain || w.url).join(", ") || "None"} | Last progress: {m.last_progress_at || m.updated_at || "N/A"}
                                </div>
                                <div style={{ color: "#64748b", marginTop: "2px" }}>
                                    Completed: {(m.completed_steps || []).join(" -> ") || "None"} | Upcoming: {(m.upcoming_actions || []).join(", ") || "None"}
                                </div>
                                {m.evidence?.ide_status === "IDE_DISCONNECTED" && (
                                    <div data-testid="mission-ide-disconnected" style={{ color: "#fbbf24", marginTop: "4px" }}>
                                        IDE_DISCONNECTED — IntelliJ connector (127.0.0.1:8765) is offline; verified read-only search remains available.
                                    </div>
                                )}
                                {m.evidence?.verified_file && (
                                    <div data-testid="mission-verified-file" style={{ color: "#34d399", marginTop: "4px", fontFamily: "monospace" }}>
                                        Verified File: {m.evidence.canonical_path || m.evidence.verified_file}:{m.evidence.verified_line} (sha256: {String(m.evidence.content_hash || "").slice(0, 12)}...)
                                    </div>
                                )}
                                {Array.isArray(m.discovered_opportunities) && m.discovered_opportunities.length > 0 && (
                                    <div data-testid="mission-opportunities-list" style={{ marginTop: "6px", display: "flex", flexDirection: "column", gap: "4px" }}>
                                        {m.discovered_opportunities.slice(0, 5).map((opp, oIdx) => (
                                            <div key={opp.dedup_key || oIdx} style={{ padding: "6px", borderRadius: "6px", background: "#020617", border: "1px solid #1e293b" }}>
                                                <div style={{ color: "#e2e8f0" }}>
                                                    <a href={opp.source_url} target="_blank" rel="noreferrer" style={{ color: "#38bdf8" }}>{opp.job_title}</a> ({opp.platform || opp.website_domain}) — Score: {opp.match_score} {opp.budget ? `| ${opp.budget}` : ""}
                                                </div>
                                                {Array.isArray(opp.fraud_flags) && opp.fraud_flags.length > 0 && (
                                                    <div style={{ color: "#f87171", fontSize: "11px" }}>Flags: {opp.fraud_flags.join(", ")}</div>
                                                )}
                                            </div>
                                        ))}
                                    </div>
                                )}
                                {m.prepared_proposal && m.pending_approval && (
                                    <div data-testid="mission-approval-preview" style={{ marginTop: "8px", padding: "8px", borderRadius: "6px", background: "#020617", border: "1px solid #3b82f6" }}>
                                        <div style={{ color: "#93c5fd", fontWeight: 600 }}>Exact Submission Approval Preview</div>
                                        <div style={{ color: "#cbd5e1", marginTop: "4px" }}>
                                            {m.prepared_proposal.platform} | {m.prepared_proposal.job_title} | {m.prepared_proposal.pricing}
                                        </div>
                                        <pre style={{ margin: "6px 0", whiteSpace: "pre-wrap", color: "#94a3b8", fontSize: "11px" }}>{m.prepared_proposal.proposal_text}</pre>
                                        <button
                                            type="button"
                                            data-testid="mission-approve-submit-btn"
                                            onClick={() => handleApproveMissionSubmission(m)}
                                            style={{ padding: "6px 10px", borderRadius: "6px", border: "none", background: "#2563eb", color: "white", cursor: "pointer", fontSize: "12px" }}
                                        >
                                            Approve &amp; Submit Once
                                        </button>
                                    </div>
                                )}
                                <div style={{ display: "flex", gap: "6px", marginTop: "8px", flexWrap: "wrap" }}>
                                    <button type="button" onClick={() => handleMissionAction(m.mission_id, "advance")} style={{ padding: "4px 8px", borderRadius: "6px", border: "1px solid #334155", background: "#1e293b", color: "#e2e8f0", cursor: "pointer", fontSize: "11px" }}>Continue</button>
                                    <button type="button" onClick={() => handleMissionAction(m.mission_id, "pause")} style={{ padding: "4px 8px", borderRadius: "6px", border: "1px solid #334155", background: "#1e293b", color: "#e2e8f0", cursor: "pointer", fontSize: "11px" }}>Pause</button>
                                    <button type="button" onClick={() => handleMissionAction(m.mission_id, "resume")} style={{ padding: "4px 8px", borderRadius: "6px", border: "1px solid #334155", background: "#1e293b", color: "#e2e8f0", cursor: "pointer", fontSize: "11px" }}>Resume</button>
                                    <button type="button" onClick={() => handleMissionAction(m.mission_id, "cancel")} style={{ padding: "4px 8px", borderRadius: "6px", border: "none", background: "#dc2626", color: "white", cursor: "pointer", fontSize: "11px" }}>Stop</button>
                                </div>
                            </div>
                        ))}
                    </div>
                )}
                {missionHistory.length > 0 && (
                    <div data-testid="mission-history-list" style={{ fontSize: "12px", color: "#94a3b8" }}>
                        <div style={{ fontWeight: 600, color: "#cbd5e1", marginBottom: "4px" }}>Mission History</div>
                        {missionHistory.map((h) => (
                            <div key={h.mission_id}>{h.goal} — {h.status}</div>
                        ))}
                    </div>
                )}
            </div>

            <div style={{
                width: "min(600px, 100%)",
                marginTop: "20px",
                padding: "22px",
                border: "1px solid #374151",
                borderRadius: "16px",
                textAlign: "center"
            }}>
                <h3 style={{ marginTop: 0 }}>R13 Engineering Pilot (Read-Only Inspection)</h3>
                <div style={{ display: "flex", gap: "12px", justifyContent: "center", flexWrap: "wrap" }}>
                    <button
                        type="button"
                        data-testid="r13-open-existing-btn"
                        onClick={handleOpenExistingPilot}
                        disabled={pilotBusy}
                        style={{
                            padding: "10px 18px",
                            borderRadius: "10px",
                            border: "none",
                            background: pilotBusy ? "#475569" : "#0f766e",
                            color: "white",
                            cursor: pilotBusy ? "not-allowed" : "pointer",
                            fontSize: "14px"
                        }}
                    >
                        {pilotBusy ? "Loading..." : "Open Existing R13 Pilot"}
                    </button>
                    <button
                        type="button"
                        data-testid="r13-pilot-setup-btn"
                        onClick={handleRegisterPilot}
                        disabled={pilotBusy || Boolean(pilotTaskId) || Number(pilotProjectId) === 959}
                        style={{
                            padding: "10px 18px",
                            borderRadius: "10px",
                            border: "none",
                            background: pilotBusy || pilotTaskId || Number(pilotProjectId) === 959 ? "#475569" : "#2563eb",
                            color: "white",
                            cursor: pilotBusy || pilotTaskId || Number(pilotProjectId) === 959 ? "not-allowed" : "pointer",
                            fontSize: "14px"
                        }}
                    >
                        {pilotBusy
                            ? "Registering Pilot..."
                            : pilotTaskId || Number(pilotProjectId) === 959
                                ? "Existing R13 Pilot Locked"
                                : "Register R13 Pilot Project & Task"}
                    </button>
                    <button
                        type="button"
                        data-testid="r13-pilot-resume-btn"
                        onClick={handleResumePilotProposal}
                        disabled={pilotBusy}
                        style={{
                            padding: "10px 18px",
                            borderRadius: "10px",
                            border: "none",
                            background: pilotBusy ? "#475569" : "#0ea5e9",
                            color: "white",
                            cursor: pilotBusy ? "not-allowed" : "pointer",
                            fontSize: "14px"
                        }}
                    >
                        {pilotBusy ? "Submitting..." : "Resume R13 Pilot Proposal"}
                    </button>
                </div>
                {(pilotProjectId || pilotTaskId) && (
                    <p data-testid="r13-pilot-result" style={{ color: "#e2e8f0", marginTop: "12px", fontSize: "13px" }}>
                        Project ID: {pilotProjectId ?? "-"} | Original Task: {pilotTaskId ?? "-"} ({pilotTaskStatus || "-"})
                        {pilotUnexpectedTask ? ` | Completed Incident Task: ${pilotUnexpectedTask.task_id} (${pilotUnexpectedTask.status})` : ""}
                    </p>
                )}
                {pilotMessage && (
                    <p style={{ color: "#34d399", marginTop: "8px", fontSize: "13px" }}>
                        {pilotMessage}
                    </p>
                )}
                {pilotError && (
                    <p style={{ color: "#f87171", marginTop: "8px", fontSize: "13px" }}>
                        {pilotError}
                    </p>
                )}
            </div>

            <AgentTasksPanel />
        </div>
    );
}

export default VoiceWorkspace;
