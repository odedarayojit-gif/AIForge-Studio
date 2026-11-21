const vscode = require("vscode");
const http = require("http");
const fs = require("fs");
const path = require("path");

const COMPANION_HOST = "127.0.0.1";
const COMPANION_PORT = 38476;
const PUBLISH_INTERVAL_MS = 2000;
const MAX_CONTENT_LENGTH = 250000;

let timer = null;
let isPublishing = false;
let outputChannel;
let statusBar;
let lastStatus = "NOT_CONNECTED";
let lastStatusMessage = "";


function updateStatus(status, message) {

    lastStatus = status;
    lastStatusMessage = message || "";

    if (statusBar) {

        if (status === "CONNECTED") {
            statusBar.text = "$(check) AIForge: Connected";
            statusBar.backgroundColor = undefined;
            statusBar.tooltip = "Live IDE context is connected.";
        }

        else if (status === "PROJECT_ERROR") {
            statusBar.text = "$(warning) AIForge: Check Project";
            statusBar.tooltip = message;
        }

        else {
            statusBar.text = "$(sync~spin) AIForge: Connecting";
            statusBar.tooltip = message || "Connecting to Desktop Companion";
        }
    }

    if (message && outputChannel) {
        outputChannel.appendLine(message);
    }
}


function boundedContent(content, caretOffset) {

    if (content.length <= MAX_CONTENT_LENGTH) {
        return content;
    }

    const anchor = Math.max(
        0,
        Math.min(caretOffset, content.length)
    );

    const start = Math.max(
        0,
        Math.min(
            anchor - MAX_CONTENT_LENGTH / 2,
            content.length - MAX_CONTENT_LENGTH
        )
    );

    const end = Math.min(
        content.length,
        start + MAX_CONTENT_LENGTH
    );

    return (
        (start > 0 ? "[Earlier content truncated]\n" : "") +
        content.substring(start, end) +
        (end < content.length ? "\n[Remaining content truncated]" : "")
    );
}


function isInsideProject(root, filePath) {

    const relative = path.relative(root, filePath);

    return (
        relative !== "" &&
        !relative.startsWith(".." + path.sep) &&
        relative !== ".." &&
        !path.isAbsolute(relative)
    );
}


function buildContext(editor) {

    if (!editor) {
        return null;
    }

    const document = editor.document;

    if (document.uri.scheme !== "file") {
        return null;
    }

    const workspaceFolder =
        vscode.workspace.getWorkspaceFolder(document.uri);

   if (!workspaceFolder) {
    throw new Error(
        "Active file is not inside an opened workspace folder."
    );
}

    let projectRoot;
    let filePath;

    try {

        projectRoot = fs.realpathSync.native(
            workspaceFolder.uri.fsPath
        );

        filePath = fs.realpathSync.native(
            document.uri.fsPath
        );
} catch (error) {

    throw new Error(
        "Could not resolve workspace or active file path: "
        + error.message
    );
}

    if (!isInsideProject(projectRoot, filePath)) {
        return null;
    }

    const fullContent = document.getText();

    const selection = editor.selection;

    const caretOffset = document.offsetAt(
        selection.active
    );

    const hasSelection = !selection.isEmpty;

    const selectionStart = hasSelection
        ? document.offsetAt(selection.start)
        : null;

    const selectionEnd = hasSelection
        ? document.offsetAt(selection.end)
        : null;

    const selectedText = hasSelection
        ? document.getText(selection)
        : null;

    const content = boundedContent(
        fullContent,
        caretOffset
    );

    const diagnostics =
        vscode.languages.getDiagnostics(document.uri);

    const diagnosticText = JSON.stringify(
        diagnostics.map(item => ({
            severity: item.severity,
            message: item.message,
            startLine: item.range.start.line,
            startCharacter: item.range.start.character,
            endLine: item.range.end.line,
            endCharacter: item.range.end.character
        }))
    );

    return {

        projectRoot,

        ideType: "VS_CODE",

        filePath,

        fileName: path.basename(filePath),

        fileType: document.languageId,

        modified: document.isDirty,

        content,

        selectedText,

        caretOffset,

        selectionStart,

        selectionEnd,

        diagnostics: diagnosticText.length <= 50000
            ? diagnosticText
            : diagnosticText.substring(0, 50000),

        windowFocused: vscode.window.state.focused
    };
}


function publishContext(payload) {

    return new Promise((resolve, reject) => {

        const body = JSON.stringify(payload);

        const request = http.request(
            {
                hostname: COMPANION_HOST,
                port: COMPANION_PORT,
                path: "/context",
                method: "POST",
                timeout: 10000,
                headers: {
                    "Content-Type": "application/json",
                    "Content-Length": Buffer.byteLength(body)
                }
            },
            response => {

                let responseBody = "";

                response.on("data", chunk => {
                    responseBody += chunk.toString();
                });

                response.on("end", () => {

                    resolve({
                        statusCode: response.statusCode,
                        body: responseBody
                    });
                });
            }
        );

        request.on("error", reject);

        request.on("timeout", () => {
            request.destroy(
                new Error("Desktop Companion connection timed out.")
            );
        });

        request.write(body);

        request.end();
    });
}



async function publishSafely() {

    if (isPublishing) {
        return;
    }

    const editor = vscode.window.activeTextEditor;

    if (!editor) {
        return;
    }

    let payload;

    try {

        payload = buildContext(editor);

        if (!payload) {
            return;
        }

    } catch (error) {

        updateStatus(
            "CONNECTING",
            "Could not read active editor context."
        );

        return;
    }


    isPublishing = true;

    try {

        const response = await publishContext(payload);

        if (response.statusCode === 202) {

            if (lastStatus !== "CONNECTED") {

                updateStatus(
                    "CONNECTED",
                    "Live IDE context publishing connected."
                );
            }

        } else {

            if (response.statusCode === 401) {

                updateStatus(
                    "PROJECT_ERROR",
                    "Desktop Companion rejected the connector token."
                );

            } else {

                updateStatus(
                    "PROJECT_ERROR",
                    "Context publishing returned HTTP "
                        + response.statusCode
                );
            }
        }

    } catch (error) {

        const detail =
            error?.message || String(error);

        const message =
            "Desktop Companion request failed: " + detail;

        if (
            lastStatusMessage !== message ||
            lastStatus !== "CONNECTING"
        ) {

            updateStatus(
                "CONNECTING",
                message
            );

            if (outputChannel) {
                outputChannel.appendLine(
                    error?.stack || detail
                );
            }
        }

    } finally {

        isPublishing = false;
    }
}



function activate(context) {

    outputChannel = vscode.window.createOutputChannel(
        "AIForge Live Context"
    );

    statusBar = vscode.window.createStatusBarItem(
        vscode.StatusBarAlignment.Right,
        100
    );

    statusBar.command = "aiforge.showStatus";
    statusBar.show();

    updateStatus(
        "CONNECTING",
        "AIForge VS Code Connector activated."
    );

    const statusCommand = vscode.commands.registerCommand(
        "aiforge.showStatus",
        async () => {

            const statusLabels = {
                CONNECTED: "Connected",
                CONNECTING: "Connecting",
                PROJECT_ERROR: "Connection issue",
                NOT_CONNECTED: "Not connected"
            };
            const statusLabel =
                statusLabels[lastStatus] || "Unknown";
            const detail = lastStatusMessage
                ? ` — ${lastStatusMessage}`
                : "";
            const message =
                `AIForge connection: ${statusLabel}${detail}`;

            outputChannel.appendLine(
                `Current connection status: ${statusLabel} (${lastStatus})`
            );

            const showOutputAction = "Show Output";
            const selectedAction = lastStatus === "PROJECT_ERROR"
                ? await vscode.window.showWarningMessage(
                    message,
                    showOutputAction
                )
                : await vscode.window.showInformationMessage(
                    message,
                    showOutputAction
                );

            if (selectedAction === showOutputAction) {
                outputChannel.show(true);
            }
        }
    );

const windowStateListener =
    vscode.window.onDidChangeWindowState(
        (windowState) => {

            outputChannel.appendLine(
                "VS Code window focus changed: "
                + windowState.focused
            );

            if (windowState.focused) {

                outputChannel.appendLine(
                    "VS Code focused. Publishing active editor context."
                );

                publishSafely();
            }
        }
    );

context.subscriptions.push(
    outputCommandDisposable(statusCommand),
    windowStateListener,
    statusBar,
    outputChannel
);
    timer = setInterval(
        publishSafely,
        PUBLISH_INTERVAL_MS
    );

    publishSafely();
}


function outputCommandDisposable(command) {
    return command;
}


function deactivate() {

    if (timer) {
        clearInterval(timer);
        timer = null;
    }

    isPublishing = false;
}


module.exports = {
    activate,
    deactivate
};