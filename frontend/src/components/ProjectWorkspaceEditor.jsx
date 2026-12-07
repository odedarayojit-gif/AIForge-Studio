import { useMemo, useState } from "react";
import api from "../services/api";
import { computeLineDiff, parseNaturalWorkspaceCommand } from "../utils/workspaceCommandUtils";

function buildGroundedExplanation(lines, targetLine, relativePath) {
    if (!Array.isArray(lines) || lines.length === 0) {
        return "Open a file first so AIForge can inspect the exact source lines.";
    }
    const anchor = targetLine || lines[0].line;
    const windowLines = lines.filter((l) => Math.abs(l.line - anchor) <= 12);
    const slice = windowLines.length > 0 ? windowLines : lines.slice(0, 20);
    const signatures = slice
        .map((l) => l.text.trim())
        .filter((t) => /^(public|private|protected|def|function|export|class|return|if|throw)\b/.test(t))
        .slice(0, 6);
    const start = slice[0]?.line ?? anchor;
    const end = slice[slice.length - 1]?.line ?? anchor;
    return [
        `Inspecting verified source of ${relativePath} (lines ${start}-${end}, focused on line ${anchor}):`,
        signatures.length > 0
            ? `Observed declarations/control statements: ${signatures.join(" | ")}`
            : `Observed ${slice.length} source lines around line ${anchor}.`,
    ].join("\n");
}

function ProjectWorkspaceEditor({
    selectedFileProjectId,
    workspaceSessionId,
    fileSearchRoot,
    fileSearchProjectName,
    intellijStatus,
    filePreview,
    highlightLine,
    onOpenFile,
    onNavigateMatch,
    onSearchSymbolOrFile,
    onOpenInIntelliJ,
}) {
    const [mode, setMode] = useState("view"); // "view" | "edit" | "diff"
    const [baseContent, setBaseContent] = useState("");
    const [editContent, setEditContent] = useState("");
    const [loadedKey, setLoadedKey] = useState("");
    const [activeHash, setActiveHash] = useState("");
    const [editorMessage, setEditorMessage] = useState("");
    const [editorError, setEditorError] = useState("");
    const [staleWarning, setStaleWarning] = useState("");
    const [saving, setSaving] = useState(false);
    const [saveApprovalPending, setSaveApprovalPending] = useState(false);
    const [lastBackup, setLastBackup] = useState(null);
    const [rollingBack, setRollingBack] = useState(false);

    const [nlInput, setNlInput] = useState("");
    const [nlOutput, setNlOutput] = useState("");
    const [nlBusy, setNlBusy] = useState(false);

    const [testSuite, setTestSuite] = useState("auto");
    const [testFilter, setTestFilter] = useState("");
    const [runningTests, setRunningTests] = useState(false);
    const [testResult, setTestResult] = useState(null);

    const [docResults, setDocResults] = useState(null);
    const [authorizedFoldersInfo, setAuthorizedFoldersInfo] = useState(null);
    const [activeDoc, setActiveDoc] = useState(null);
    const [slideIdx, setSlideIdx] = useState(0);
    const [customFolderPath, setCustomFolderPath] = useState("");
    const [docBusy, setDocBusy] = useState(false);

    // Sync incoming filePreview when a new file or refreshed file loads
    const previewKey = filePreview
        ? `${filePreview.project_id}:${filePreview.relative_path}:${filePreview.content_hash}:${filePreview.start_line}-${filePreview.end_line}`
        : "";
    if (previewKey && previewKey !== loadedKey) {
        const text = (filePreview.lines || []).map((l) => l.text).join("\n");
        setLoadedKey(previewKey);
        setBaseContent(text);
        setEditContent(text);
        setActiveHash(filePreview.content_hash || "");
        setStaleWarning("");
        setEditorError("");
        setSaveApprovalPending(false);
    }

    const isDirty = Boolean(filePreview) && editContent !== baseContent;
    const diffRows = useMemo(() => computeLineDiff(baseContent, editContent), [baseContent, editContent]);
    const changedRowCount = useMemo(() => diffRows.filter((r) => r.type !== "equal").length, [diffRows]);

    const handleRefreshFile = async () => {
        if (!filePreview?.relative_path) return;
        setEditorError("");
        setStaleWarning("");
        await onOpenFile(filePreview.relative_path, highlightLine || filePreview.start_line || 1, true);
        setEditorMessage("Refreshed file content from disk.");
    };

    const executeGuardedSave = async () => {
        if (!filePreview?.relative_path) return;
        const pid = Number(filePreview.project_id || selectedFileProjectId);
        if (!pid) {
            setEditorError("Select an authorized project before saving.");
            return;
        }
        setSaving(true);
        setEditorError("");
        setEditorMessage("");
        setStaleWarning("");
        try {
            // Re-verify live hash first to detect external modifications before guarded write
            const latestRes = await api.post("/api/v1/project-files/read", {
                relativePath: filePreview.relative_path,
                startLine: 1,
                endLine: 250,
                projectId: pid,
                ...(workspaceSessionId ? { workspaceSessionId } : {}),
            });
            const latestHash = latestRes.data?.content_hash || "";
            if (activeHash && latestHash && latestHash !== activeHash) {
                setStaleWarning(
                    `External modification detected (${activeHash.slice(0, 8)} -> ${latestHash.slice(0, 8)}). Click Refresh File before applying edits.`
                );
                setSaveApprovalPending(false);
                return;
            }

            const res = await api.post("/api/v1/code-agent/apply-guarded-edit", {
                projectId: pid,
                relativeFilePath: filePreview.relative_path,
                newContent: editContent,
                ...(activeHash ? { expectedCurrentHash: activeHash } : {}),
            });
            const appliedHash = res.data?.appliedContentHash || "";
            setBaseContent(editContent);
            if (appliedHash) {
                setActiveHash(appliedHash);
            }
            if (res.data?.backupId) {
                setLastBackup({
                    projectId: pid,
                    relativePath: filePreview.relative_path,
                    backupId: res.data.backupId,
                });
            }
            setSaveApprovalPending(false);
            setMode("view");
            setEditorMessage(
                `Saved via Guarded Writer (hash: ${(appliedHash || activeHash).slice(0, 12)}, backup: ${res.data?.backupId || "created"}).`
            );
            await onOpenFile(filePreview.relative_path, highlightLine || 1, true);
        } catch (err) {
            const msg = err.response?.data?.message || err.message || "Guarded save failed.";
            if (err.response?.status === 409 || /hash|stale|mismatch/i.test(msg)) {
                setStaleWarning(`Stale-content protection blocked save: ${msg}`);
            } else {
                setEditorError(msg);
            }
        } finally {
            setSaving(false);
        }
    };

    const canRollbackCurrent =
        Boolean(lastBackup?.backupId) &&
        lastBackup.relativePath === filePreview?.relative_path &&
        Number(lastBackup.projectId) === Number(filePreview?.project_id || selectedFileProjectId) &&
        !isDirty;

    const handleRollbackLastSave = async () => {
        if (!canRollbackCurrent || !activeHash || rollingBack) return;
        setRollingBack(true);
        setEditorError("");
        setEditorMessage("");
        setStaleWarning("");
        try {
            const res = await api.post("/api/v1/code-agent/rollback", {
                projectId: lastBackup.projectId,
                relativeFilePath: lastBackup.relativePath,
                backupId: lastBackup.backupId,
                expectedCurrentHash: activeHash,
            });
            const msg = typeof res.data === "string" ? res.data : (res.data?.message || "Rollback applied.");
            setLastBackup(null);
            setEditorMessage(msg);
            await onOpenFile(lastBackup.relativePath, highlightLine || 1, true);
        } catch (err) {
            setEditorError(err.response?.data?.message || err.message || "Rollback failed.");
        } finally {
            setRollingBack(false);
        }
    };

    const handleRunTests = async (overrideSuite) => {
        const suiteToRun = overrideSuite || testSuite || "auto";
        setRunningTests(true);
        setTestResult(null);
        setEditorError("");
        try {
            const res = await api.post("/api/v1/project-files/run-tests", {
                suite: suiteToRun,
                ...(testFilter.trim() ? { testFilter: testFilter.trim() } : {}),
                ...(selectedFileProjectId ? { projectId: Number(selectedFileProjectId) } : {}),
                ...(workspaceSessionId ? { workspaceSessionId } : {}),
            });
            setTestResult(res.data || {});
        } catch (err) {
            setTestResult({
                ok: false,
                status: "request_failed",
                suite: suiteToRun,
                output: err.response?.data?.message || err.message || "Test run request failed.",
            });
        } finally {
            setRunningTests(false);
        }
    };

    const loadAuthorizedFolders = async () => {
        try {
            const res = await api.get("/api/v1/project-files/authorized-folders");
            if (res.data?.ok) {
                setAuthorizedFoldersInfo(res.data);
            }
        } catch {
            // keep current folder list
        }
    };

    const handleDiscoverDocuments = async (queryText) => {
        setDocBusy(true);
        setActiveDoc(null);
        try {
            const [res] = await Promise.all([
                api.post("/api/v1/project-files/discover-documents", {
                    query: queryText,
                    limit: 15,
                    ...(workspaceSessionId ? { workspaceSessionId } : {}),
                }),
                loadAuthorizedFolders(),
            ]);
            const data = res.data || {};
            setDocResults(data);
            const count = Array.isArray(data.matches) ? data.matches.length : 0;
            if (count > 0) {
                setNlOutput(`Found ${count} matching document(s) across ${(data.searched_folders || []).length} authorized folder(s).`);
            } else {
                const searchedNames = (data.searched_folders || []).map((f) => `${f.name} (${f.path})`).join(", ") || "None";
                setNlOutput(`${data.message || "No matching documents found."} Searched authorized folders: ${searchedNames}`);
            }
        } catch (err) {
            setNlOutput(err.response?.data?.message || err.message || "Document discovery failed.");
        } finally {
            setDocBusy(false);
        }
    };

    const handleOpenDocument = async (match) => {
        if (!match?.authorized_folder_id || !match?.relative_path) return;
        setDocBusy(true);
        try {
            const res = await api.post("/api/v1/project-files/read-document", {
                projectId: match.authorized_folder_id,
                relativePath: match.relative_path,
                ...(workspaceSessionId ? { workspaceSessionId } : {}),
            });
            if (res.data?.ok) {
                setActiveDoc(res.data);
                setSlideIdx(0);
            } else {
                setEditorError(res.data?.message || "Could not open document.");
            }
        } catch (err) {
            setEditorError(err.response?.data?.message || err.message || "Document open failed.");
        } finally {
            setDocBusy(false);
        }
    };

    const handleAuthorizeStudyFolder = async (preset, folderPath = "") => {
        setDocBusy(true);
        setEditorError("");
        try {
            const res = await api.post("/api/v1/project-files/authorize-folder", {
                ...(preset ? { preset } : {}),
                ...(folderPath ? { folderPath } : {}),
            });
            if (res.data?.ok) {
                await loadAuthorizedFolders();
                setCustomFolderPath("");
                if (nlInput.trim()) {
                    await handleDiscoverDocuments(nlInput.trim());
                }
            }
        } catch (err) {
            setEditorError(err.response?.data?.message || err.message || "Folder authorization failed.");
        } finally {
            setDocBusy(false);
        }
    };

    const handleNaturalCommand = async (e) => {
        if (e && typeof e.preventDefault === "function") e.preventDefault();
        const parsed = parseNaturalWorkspaceCommand(nlInput);
        if (!parsed) return;
        setNlBusy(true);
        setNlOutput("");
        try {
            if (parsed.action === "discover_documents") {
                await handleDiscoverDocuments(parsed.query);
            } else if (parsed.action === "run_tests") {
                setTestSuite(parsed.suite);
                setNlOutput(`Running ${parsed.suite} tests inside authorized project root...`);
                await handleRunTests(parsed.suite);
            } else if (parsed.action === "save_file") {
                if (!isDirty) {
                    setNlOutput("No unsaved modifications in the active file.");
                } else {
                    setSaveApprovalPending(true);
                    setNlOutput("Review diff and click Approve & Save Guarded Edit to apply changes.");
                }
            } else if (parsed.action === "explain_current") {
                setNlOutput(
                    buildGroundedExplanation(
                        filePreview?.lines || [],
                        parsed.lineNumber || highlightLine,
                        filePreview?.relative_path || "active file"
                    )
                );
            } else if (parsed.action === "goto_line") {
                if (filePreview?.relative_path) {
                    await onOpenFile(filePreview.relative_path, parsed.lineNumber, true);
                    setNlOutput(`Navigated to line ${parsed.lineNumber} in ${filePreview.relative_path}.`);
                } else {
                    setNlOutput("Open a file first to jump to a line number.");
                }
            } else if (parsed.action === "open_file") {
                const match = await onSearchSymbolOrFile(parsed.target, "filename");
                if (match) {
                    await onNavigateMatch(match);
                    setNlOutput(`Opened ${match.relative_path} in AIForge Native Editor.`);
                } else {
                    setNlOutput(`Could not find file "${parsed.target}" in authorized project.`);
                }
            } else if (parsed.action === "navigate_symbol") {
                const match = await onSearchSymbolOrFile(parsed.target, "symbol");
                if (match) {
                    await onNavigateMatch(match);
                    setNlOutput(`Navigated to ${match.relative_path}:${match.line_number || 1}.`);
                } else {
                    setNlOutput(`No verified symbol/file match found for "${parsed.target}".`);
                }
            }
        } finally {
            setNlBusy(false);
        }
    };

    return (
        <div style={{ marginTop: "14px", display: "flex", flexDirection: "column", gap: "12px" }}>
            {/* Natural-Language Workspace Command Bar */}
            <form
                onSubmit={handleNaturalCommand}
                style={{
                    display: "flex",
                    gap: "8px",
                    flexWrap: "wrap",
                    padding: "10px",
                    borderRadius: "10px",
                    background: "#0f172a",
                    border: "1px solid #1e293b",
                }}
            >
                <input
                    type="text"
                    data-testid="workspace-nl-command-input"
                    value={nlInput}
                    onChange={(e) => setNlInput(e.target.value)}
                    placeholder='Try: "Open MemoryService.java", "Go to searchTopMemory1536", "Explain this method", "Run backend tests"'
                    style={{
                        flex: "1 1 280px",
                        padding: "7px 10px",
                        borderRadius: "6px",
                        border: "1px solid #334155",
                        background: "#020617",
                        color: "#e2e8f0",
                        fontSize: "12px",
                    }}
                />
                <button
                    type="submit"
                    data-testid="workspace-nl-command-btn"
                    disabled={nlBusy}
                    style={{
                        padding: "7px 12px",
                        borderRadius: "6px",
                        border: "none",
                        background: "#0ea5e9",
                        color: "white",
                        cursor: nlBusy ? "not-allowed" : "pointer",
                        fontSize: "12px",
                        fontWeight: 600,
                    }}
                >
                    {nlBusy ? "Working..." : "Run Workspace Command"}
                </button>
            </form>

            {nlOutput && (
                <pre
                    data-testid="workspace-nl-response"
                    style={{
                        margin: 0,
                        padding: "8px 10px",
                        borderRadius: "8px",
                        background: "#0b1224",
                        border: "1px solid #1e3a5f",
                        color: "#7dd3fc",
                        fontSize: "12px",
                        whiteSpace: "pre-wrap",
                    }}
                >
                    {nlOutput}
                </pre>
            )}

            {/* Native Source Viewer / Editor */}
            {filePreview && (
                <div
                    data-testid="native-editor-box"
                    style={{
                        padding: "12px",
                        borderRadius: "10px",
                        background: "#020617",
                        border: "1px solid #334155",
                    }}
                >
                    <div
                        data-testid="native-editor-panel"
                        style={{
                            display: "flex",
                            justifyContent: "space-between",
                            alignItems: "center",
                            flexWrap: "wrap",
                            gap: "8px",
                            marginBottom: "8px",
                        }}
                    >
                        <div style={{ fontSize: "12px", color: "#38bdf8" }}>
                            <strong>{filePreview.relative_path}</strong> (lines {filePreview.start_line}-{filePreview.end_line}
                            {filePreview.total_lines ? ` of ${filePreview.total_lines}` : ""})
                            {fileSearchProjectName ? ` | ${fileSearchProjectName}` : ""}
                            {activeHash ? ` | sha256:${activeHash.slice(0, 8)}` : ""}
                            <span
                                data-testid="native-editor-dirty-badge"
                                style={{
                                    marginLeft: "8px",
                                    padding: "2px 6px",
                                    borderRadius: "4px",
                                    background: isDirty ? "#92400e" : "#065f46",
                                    color: "#fef3c7",
                                    fontSize: "11px",
                                }}
                            >
                                {isDirty ? `Unsaved (${changedRowCount} diff lines)` : "Saved"}
                            </span>
                            <span style={{ marginLeft: "8px", color: "#94a3b8", fontSize: "11px" }}>
                                IntelliJ: Optional ({intellijStatus})
                            </span>
                        </div>
                        <div style={{ display: "flex", gap: "6px", flexWrap: "wrap" }}>
                            <button
                                type="button"
                                onClick={() => setMode("view")}
                                style={{
                                    padding: "4px 8px",
                                    borderRadius: "5px",
                                    border: "none",
                                    background: mode === "view" ? "#2563eb" : "#1e293b",
                                    color: "white",
                                    fontSize: "11px",
                                    cursor: "pointer",
                                }}
                            >
                                Inspect
                            </button>
                            <button
                                type="button"
                                data-testid="native-editor-edit-btn"
                                onClick={() => setMode("edit")}
                                style={{
                                    padding: "4px 8px",
                                    borderRadius: "5px",
                                    border: "none",
                                    background: mode === "edit" ? "#2563eb" : "#1e293b",
                                    color: "white",
                                    fontSize: "11px",
                                    cursor: "pointer",
                                }}
                            >
                                Edit Source
                            </button>
                            <button
                                type="button"
                                data-testid="native-editor-diff-btn"
                                onClick={() => setMode("diff")}
                                style={{
                                    padding: "4px 8px",
                                    borderRadius: "5px",
                                    border: "none",
                                    background: mode === "diff" ? "#2563eb" : "#1e293b",
                                    color: "white",
                                    fontSize: "11px",
                                    cursor: "pointer",
                                }}
                            >
                                Compare Diff
                            </button>
                            <button
                                type="button"
                                data-testid="native-editor-refresh-btn"
                                onClick={handleRefreshFile}
                                style={{
                                    padding: "4px 8px",
                                    borderRadius: "5px",
                                    border: "none",
                                    background: "#334155",
                                    color: "white",
                                    fontSize: "11px",
                                    cursor: "pointer",
                                }}
                            >
                                Refresh File
                            </button>
                            <button
                                type="button"
                                data-testid="native-editor-save-btn"
                                disabled={!isDirty || saving}
                                onClick={() => setSaveApprovalPending(true)}
                                style={{
                                    padding: "4px 8px",
                                    borderRadius: "5px",
                                    border: "none",
                                    background: !isDirty || saving ? "#475569" : "#16a34a",
                                    color: "white",
                                    fontSize: "11px",
                                    cursor: !isDirty || saving ? "not-allowed" : "pointer",
                                }}
                            >
                                {saving ? "Saving..." : "Save (Guarded)"}
                            </button>
                            {canRollbackCurrent && (
                                <button
                                    type="button"
                                    data-testid="native-editor-rollback-btn"
                                    disabled={rollingBack}
                                    onClick={handleRollbackLastSave}
                                    style={{
                                        padding: "4px 8px",
                                        borderRadius: "5px",
                                        border: "none",
                                        background: rollingBack ? "#475569" : "#d97706",
                                        color: "white",
                                        fontSize: "11px",
                                        cursor: rollingBack ? "not-allowed" : "pointer",
                                    }}
                                >
                                    {rollingBack ? "Rolling back..." : "Rollback Last Save"}
                                </button>
                            )}
                            {onOpenInIntelliJ && (
                                <button
                                    type="button"
                                    onClick={() => onOpenInIntelliJ(filePreview.relative_path, highlightLine || 1)}
                                    style={{
                                        padding: "4px 8px",
                                        borderRadius: "5px",
                                        border: "none",
                                        background: "#1e293b",
                                        color: "#cbd5e1",
                                        fontSize: "11px",
                                        cursor: "pointer",
                                    }}
                                >
                                    Open in IntelliJ (Optional)
                                </button>
                            )}
                        </div>
                    </div>

                    {saveApprovalPending && (
                        <div
                            data-testid="native-editor-approval-bar"
                            style={{
                                marginBottom: "8px",
                                padding: "8px 10px",
                                borderRadius: "6px",
                                background: "#1e293b",
                                border: "1px solid #f59e0b",
                                display: "flex",
                                justifyContent: "space-between",
                                alignItems: "center",
                                gap: "8px",
                                fontSize: "12px",
                                color: "#fde68a",
                            }}
                        >
                            <span>
                                Guarded Write Approval: apply {changedRowCount} changed line(s) to {filePreview.relative_path} (SHA-256 fenced)?
                            </span>
                            <span style={{ display: "flex", gap: "6px" }}>
                                <button
                                    type="button"
                                    data-testid="native-editor-approve-save-btn"
                                    onClick={executeGuardedSave}
                                    disabled={saving}
                                    style={{
                                        padding: "4px 10px",
                                        borderRadius: "5px",
                                        border: "none",
                                        background: "#16a34a",
                                        color: "white",
                                        cursor: "pointer",
                                        fontSize: "11px",
                                    }}
                                >
                                    Approve & Save Guarded Edit
                                </button>
                                <button
                                    type="button"
                                    onClick={() => setSaveApprovalPending(false)}
                                    style={{
                                        padding: "4px 8px",
                                        borderRadius: "5px",
                                        border: "none",
                                        background: "#475569",
                                        color: "white",
                                        cursor: "pointer",
                                        fontSize: "11px",
                                    }}
                                >
                                    Cancel
                                </button>
                            </span>
                        </div>
                    )}

                    {staleWarning && (
                        <div
                            data-testid="native-editor-stale-warning"
                            style={{
                                marginBottom: "8px",
                                padding: "8px 10px",
                                borderRadius: "6px",
                                background: "#451a03",
                                border: "1px solid #f97316",
                                color: "#fed7aa",
                                fontSize: "12px",
                            }}
                        >
                            {staleWarning}
                        </div>
                    )}

                    {editorError && (
                        <div style={{ marginBottom: "8px", color: "#f87171", fontSize: "12px" }}>{editorError}</div>
                    )}
                    {editorMessage && (
                        <div data-testid="native-editor-status-msg" style={{ marginBottom: "8px", color: "#4ade80", fontSize: "12px" }}>
                            {editorMessage}
                        </div>
                    )}

                    {mode === "view" && (
                        <div
                            style={{
                                maxHeight: "280px",
                                overflowY: "auto",
                                fontFamily: "ui-monospace, SFMono-Regular, Menlo, Consolas, monospace",
                                fontSize: "11px",
                                lineHeight: 1.5,
                            }}
                        >
                            {(filePreview.lines || []).map((l) => {
                                const isFocused = highlightLine && Number(l.line) === Number(highlightLine);
                                return (
                                    <div
                                        key={l.line}
                                        data-testid={isFocused ? "native-editor-highlighted-line" : undefined}
                                        style={{
                                            display: "flex",
                                            gap: "10px",
                                            padding: "1px 6px",
                                            background: isFocused ? "rgba(56, 189, 248, 0.22)" : "transparent",
                                            borderLeft: isFocused ? "3px solid #38bdf8" : "3px solid transparent",
                                        }}
                                    >
                                        <span style={{ minWidth: "36px", textAlign: "right", color: "#64748b", userSelect: "none" }}>
                                            {l.line}
                                        </span>
                                        <span style={{ color: "#e2e8f0", whiteSpace: "pre" }}>{l.text}</span>
                                    </div>
                                );
                            })}
                        </div>
                    )}

                    {mode === "edit" && (
                        <textarea
                            data-testid="native-editor-textarea"
                            value={editContent}
                            onChange={(e) => setEditContent(e.target.value)}
                            rows={14}
                            spellCheck={false}
                            style={{
                                width: "100%",
                                boxSizing: "border-box",
                                padding: "8px",
                                borderRadius: "6px",
                                border: "1px solid #334155",
                                background: "#090f1d",
                                color: "#e2e8f0",
                                fontFamily: "ui-monospace, SFMono-Regular, Menlo, Consolas, monospace",
                                fontSize: "11px",
                                lineHeight: 1.5,
                            }}
                        />
                    )}

                    {mode === "diff" && (
                        <div
                            data-testid="native-editor-diff-view"
                            style={{
                                maxHeight: "280px",
                                overflowY: "auto",
                                fontFamily: "ui-monospace, SFMono-Regular, Menlo, Consolas, monospace",
                                fontSize: "11px",
                            }}
                        >
                            {diffRows.filter((r) => r.type !== "equal").length === 0 ? (
                                <div style={{ color: "#94a3b8", padding: "6px" }}>No local modifications.</div>
                            ) : (
                                diffRows
                                    .filter((r) => r.type !== "equal")
                                    .map((r, idx) => (
                                        <div
                                            key={`${r.type}:${r.line}:${idx}`}
                                            style={{
                                                padding: "1px 6px",
                                                background: r.type === "add" ? "rgba(22, 163, 74, 0.2)" : "rgba(220, 38, 38, 0.2)",
                                                color: r.type === "add" ? "#86efac" : "#fca5a5",
                                                whiteSpace: "pre",
                                            }}
                                        >
                                            {r.type === "add" ? "+" : "-"} L{r.line}: {r.text}
                                        </div>
                                    ))
                            )}
                        </div>
                    )}
                </div>
            )}

            {/* Authorized Document & Presentation Discovery Results */}
            {docResults && (
                <div
                    data-testid="doc-discovery-results"
                    style={{
                        padding: "10px",
                        borderRadius: "10px",
                        background: "#0b1224",
                        border: "1px solid #1e3a5f",
                        display: "flex",
                        flexDirection: "column",
                        gap: "8px",
                    }}
                >
                    <div style={{ display: "flex", justifyContent: "space-between", alignItems: "center", flexWrap: "wrap", gap: "8px" }}>
                        <strong style={{ fontSize: "12px", color: "#38bdf8" }}>
                            Authorized Document Discovery ({(docResults.matches || []).length} match(es) | {(docResults.searched_folders || []).length} folder(s))
                        </strong>
                        {authorizedFoldersInfo?.optional_presets && (
                            <span style={{ display: "flex", gap: "6px", flexWrap: "wrap", alignItems: "center", fontSize: "11px" }}>
                                <span style={{ color: "#94a3b8" }}>Authorize folder:</span>
                                {authorizedFoldersInfo.optional_presets
                                    .filter((p) => p.exists && !p.already_authorized)
                                    .map((p) => (
                                        <button
                                            key={p.preset}
                                            type="button"
                                            disabled={docBusy}
                                            onClick={() => handleAuthorizeStudyFolder(p.preset)}
                                            style={{ padding: "3px 8px", borderRadius: "5px", border: "1px solid #334155", background: "#1e293b", color: "#93c5fd", cursor: "pointer", fontSize: "11px" }}
                                        >
                                            + {p.name}
                                        </button>
                                    ))}
                            </span>
                        )}
                    </div>

                    <div style={{ display: "flex", gap: "6px", flexWrap: "wrap" }}>
                        <input
                            type="text"
                            data-testid="doc-authorize-path-input"
                            value={customFolderPath}
                            onChange={(e) => setCustomFolderPath(e.target.value)}
                            placeholder="Authorize a specific study folder path..."
                            style={{ flex: "1 1 220px", padding: "5px 8px", borderRadius: "6px", border: "1px solid #334155", background: "#020617", color: "#e2e8f0", fontSize: "11px" }}
                        />
                        <button
                            type="button"
                            data-testid="doc-authorize-path-btn"
                            disabled={docBusy || !customFolderPath.trim()}
                            onClick={() => handleAuthorizeStudyFolder(null, customFolderPath.trim())}
                            style={{ padding: "5px 10px", borderRadius: "6px", border: "none", background: "#0284c7", color: "white", cursor: "pointer", fontSize: "11px" }}
                        >
                            Authorize Folder
                        </button>
                    </div>

                    {(docResults.matches || []).map((m, idx) => (
                        <div
                            key={`${m.canonical_path}:${idx}`}
                            data-testid="doc-discovery-match"
                            style={{ padding: "8px", borderRadius: "8px", background: "#020617", border: "1px solid #334155", fontSize: "12px" }}
                        >
                            <div style={{ display: "flex", justifyContent: "space-between", alignItems: "center", gap: "8px", flexWrap: "wrap" }}>
                                <span style={{ color: "#e2e8f0" }}>
                                    <strong>{m.document_name}</strong> ({String(m.file_type || "").toUpperCase()}) — {m.authorized_folder_name}
                                    {" | "}confidence: {m.confidence}
                                </span>
                                <button
                                    type="button"
                                    data-testid="doc-open-btn"
                                    onClick={() => handleOpenDocument(m)}
                                    style={{ padding: "4px 10px", borderRadius: "5px", border: "none", background: "#2563eb", color: "white", cursor: "pointer", fontSize: "11px" }}
                                >
                                    Open Document
                                </button>
                            </div>
                            <div style={{ fontSize: "11px", color: "#94a3b8", marginTop: "3px" }}>
                                Path: <code>{m.canonical_path}</code> | Match: {m.match_reason} | Modified: {m.last_modified}
                            </div>
                            {m.snippet && (
                                <div style={{ fontSize: "11px", color: "#cbd5e1", marginTop: "4px" }}>{m.snippet}</div>
                            )}
                        </div>
                    ))}
                </div>
            )}

            {/* Native Presentation / PDF / Document Viewer */}
            {activeDoc && (
                <div
                    data-testid="native-document-viewer"
                    style={{
                        padding: "12px",
                        borderRadius: "10px",
                        background: "#020617",
                        border: "1px solid #38bdf8",
                    }}
                >
                    {(() => {
                        const isSlides = Array.isArray(activeDoc.slides) && activeDoc.slides.length > 0;
                        const items = isSlides ? activeDoc.slides : (activeDoc.pages || []);
                        const current = items[slideIdx] || null;
                        return (
                            <>
                                <div style={{ display: "flex", justifyContent: "space-between", alignItems: "center", flexWrap: "wrap", gap: "8px", marginBottom: "8px" }}>
                                    <div style={{ fontSize: "12px", color: "#38bdf8" }}>
                                        <strong>{activeDoc.document_name}</strong> ({String(activeDoc.file_type || "").toUpperCase()}) — {activeDoc.authorized_folder_name}
                                        <span style={{ marginLeft: "8px", color: "#94a3b8", fontSize: "11px" }}>
                                            {activeDoc.canonical_path}
                                        </span>
                                    </div>
                                    {items.length > 1 && (
                                        <div style={{ display: "flex", gap: "6px", alignItems: "center" }}>
                                            <button
                                                type="button"
                                                data-testid="doc-prev-slide-btn"
                                                disabled={slideIdx <= 0}
                                                onClick={() => setSlideIdx((i) => Math.max(0, i - 1))}
                                                style={{ padding: "4px 8px", borderRadius: "5px", border: "none", background: "#1e293b", color: "white", fontSize: "11px", cursor: "pointer" }}
                                            >
                                                Prev {isSlides ? "Slide" : "Page"}
                                            </button>
                                            <span data-testid="doc-slide-counter" style={{ fontSize: "11px", color: "#cbd5e1" }}>
                                                {isSlides ? "Slide" : "Page"} {slideIdx + 1} of {items.length}
                                            </span>
                                            <button
                                                type="button"
                                                data-testid="doc-next-slide-btn"
                                                disabled={slideIdx >= items.length - 1}
                                                onClick={() => setSlideIdx((i) => Math.min(items.length - 1, i + 1))}
                                                style={{ padding: "4px 8px", borderRadius: "5px", border: "none", background: "#1e293b", color: "white", fontSize: "11px", cursor: "pointer" }}
                                            >
                                                Next {isSlides ? "Slide" : "Page"}
                                            </button>
                                        </div>
                                    )}
                                </div>
                                {current ? (
                                    <div data-testid="doc-slide-content" style={{ padding: "10px", borderRadius: "8px", background: "#0f172a", color: "#e2e8f0", fontSize: "12px", whiteSpace: "pre-wrap", maxHeight: "260px", overflowY: "auto" }}>
                                        {current.title ? `${current.title}\n\n${current.text}` : current.text}
                                    </div>
                                ) : (
                                    <pre style={{ margin: 0, color: "#cbd5e1", fontSize: "12px", whiteSpace: "pre-wrap", maxHeight: "260px", overflowY: "auto" }}>
                                        {activeDoc.content_text || activeDoc.extraction_note || "No extractable text."}
                                    </pre>
                                )}
                            </>
                        );
                    })()}
                </div>
            )}

            {/* Integrated Terminal & Test Execution Panel */}
            <div
                data-testid="native-test-runner-panel"
                style={{
                    padding: "10px",
                    borderRadius: "10px",
                    background: "#0b1224",
                    border: "1px solid #1e293b",
                }}
            >
                <div style={{ display: "flex", gap: "8px", flexWrap: "wrap", alignItems: "center" }}>
                    <strong style={{ fontSize: "12px", color: "#e2e8f0" }}>Integrated Test Runner (No IDE Required):</strong>
                    <select
                        data-testid="native-test-suite-select"
                        value={testSuite}
                        onChange={(e) => setTestSuite(e.target.value)}
                        style={{
                            padding: "5px 8px",
                            borderRadius: "6px",
                            border: "1px solid #334155",
                            background: "#020617",
                            color: "#e2e8f0",
                            fontSize: "12px",
                        }}
                    >
                        <option value="auto">Auto-Detect Stack</option>
                        <option value="backend_maven">Backend Maven</option>
                        <option value="frontend_vitest">Frontend Tests</option>
                        <option value="python_unittest">Python Unittest</option>
                    </select>
                    <input
                        type="text"
                        data-testid="native-test-filter-input"
                        value={testFilter}
                        onChange={(e) => setTestFilter(e.target.value)}
                        placeholder="Optional test filter (e.g. MemoryFlowAndEndToEndAcceptanceTest)"
                        style={{
                            flex: "1 1 200px",
                            padding: "5px 8px",
                            borderRadius: "6px",
                            border: "1px solid #334155",
                            background: "#020617",
                            color: "#e2e8f0",
                            fontSize: "12px",
                        }}
                    />
                    <button
                        type="button"
                        data-testid="native-run-tests-btn"
                        disabled={runningTests}
                        onClick={() => handleRunTests(testSuite)}
                        style={{
                            padding: "6px 12px",
                            borderRadius: "6px",
                            border: "none",
                            background: runningTests ? "#475569" : "#2563eb",
                            color: "white",
                            cursor: runningTests ? "not-allowed" : "pointer",
                            fontSize: "12px",
                            fontWeight: 600,
                        }}
                    >
                        {runningTests ? "Running Tests..." : "Run Tests"}
                    </button>
                </div>
                {testResult && (
                    <div data-testid="native-test-output" style={{ marginTop: "8px" }}>
                        <div style={{ fontSize: "12px", color: testResult.ok ? "#4ade80" : "#f87171", marginBottom: "4px" }}>
                            Status: <strong>{testResult.status}</strong> | Exit: {testResult.exit_code ?? "N/A"} | Suite: {testResult.suite}
                            {testResult.duration_ms ? ` | ${testResult.duration_ms}ms` : ""}
                            {fileSearchRoot ? ` | Root: ${fileSearchRoot}` : ""}
                        </div>
                        <pre
                            style={{
                                margin: 0,
                                maxHeight: "180px",
                                overflowY: "auto",
                                padding: "8px",
                                borderRadius: "6px",
                                background: "#020617",
                                color: "#cbd5e1",
                                fontSize: "11px",
                                whiteSpace: "pre-wrap",
                            }}
                        >
                            {testResult.output || testResult.message || ""}
                        </pre>
                    </div>
                )}
            </div>
        </div>
    );
}

export default ProjectWorkspaceEditor;
