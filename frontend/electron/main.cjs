const {
    app,
    BrowserWindow,
    screen
} = require("electron");

const http = require("http");
const {
    execFile
} = require("child_process");

let overlayWindow = null;

let overlayState = {
    visible: false,
    annotations: [],
    sourceWindow: null
};

const OVERLAY_PORT = 38475;

let foregroundCheckRunning = false;


// =========================================================
// NORMALIZE WINDOW TITLE
// =========================================================

function normalizeWindowTitle(
    title
) {

    return String(title || "")
        .trim()
        .replace(/\s+/g, " ")
        .toLowerCase();
}


// =========================================================
// GET WINDOW INFO AT SCREEN POINT
// =========================================================

function getWindowInfoAtPoint(
    x,
    y
) {

    return new Promise(
        resolve => {

            const safeX =
                Math.round(
                    Number(x) || 0
                );

            const safeY =
                Math.round(
                    Number(y) || 0
                );

            const script = `
Add-Type @"
using System;
using System.Text;
using System.Runtime.InteropServices;

public static class AIForgeUser32
{
    [StructLayout(LayoutKind.Sequential)]
    public struct POINT
    {
        public int X;
        public int Y;
    }

    [DllImport("user32.dll")]
    public static extern IntPtr WindowFromPoint(
        POINT Point
    );

    [DllImport("user32.dll")]
    public static extern IntPtr GetAncestor(
        IntPtr hWnd,
        uint gaFlags
    );

    [DllImport(
        "user32.dll",
        CharSet = CharSet.Unicode
    )]
    public static extern int GetWindowText(
        IntPtr hWnd,
        StringBuilder text,
        int count
    );

    [DllImport("user32.dll")]
    public static extern uint GetWindowThreadProcessId(
        IntPtr hWnd,
        out uint processId
    );
}
"@

$point = New-Object AIForgeUser32+POINT
$point.X = ${safeX}
$point.Y = ${safeY}

$handle =
    [AIForgeUser32]::WindowFromPoint(
        $point
    )

$topLevel =
    [AIForgeUser32]::GetAncestor(
        $handle,
        2
    )

if (
    $topLevel -eq [IntPtr]::Zero
)
{
    $topLevel = $handle
}

$text =
    New-Object System.Text.StringBuilder 1024

[AIForgeUser32]::GetWindowText(
    $topLevel,
    $text,
    $text.Capacity
) | Out-Null

$processId = 0

[AIForgeUser32]::GetWindowThreadProcessId(
    $topLevel,
    [ref]$processId
) | Out-Null

$processName = ""

try
{
    $processName =
        (
            Get-Process
                -Id $processId
                -ErrorAction Stop
        ).ProcessName
}
catch
{
    $processName = ""
}

[pscustomobject]@{
    handle = $topLevel.ToInt64()
    title = $text.ToString()
    processName = $processName
} |
ConvertTo-Json -Compress
`;

            execFile(
                "powershell.exe",
                [
                    "-NoProfile",
                    "-ExecutionPolicy",
                    "Bypass",
                    "-Command",
                    script
                ],
                {
                    windowsHide: true,
                    timeout: 2000
                },
                (
                    error,
                    stdout
                ) => {

                    if (error) {

                        resolve(
                            null
                        );

                        return;
                    }

                    try {

                        const info =
                            JSON.parse(
                                String(
                                    stdout
                                ).trim()
                            );

                        resolve(
                            info
                        );

                    } catch (
                        parseError
                    ) {

                        resolve(
                            null
                        );
                    }
                }
            );
        }
    );
}


// =========================================================
// GET CURRENT FOREGROUND WINDOW
// =========================================================

function getForegroundWindowInfo() {

    return new Promise(
        resolve => {

            const script = `
Add-Type @"
using System;
using System.Text;
using System.Runtime.InteropServices;

public static class AIForgeForeground
{
    [DllImport("user32.dll")]
    public static extern IntPtr GetForegroundWindow();

    [DllImport(
        "user32.dll",
        CharSet = CharSet.Unicode
    )]
    public static extern int GetWindowText(
        IntPtr hWnd,
        StringBuilder text,
        int count
    );

    [DllImport("user32.dll")]
    public static extern uint GetWindowThreadProcessId(
        IntPtr hWnd,
        out uint processId
    );
}
"@

$handle =
    [AIForgeForeground]::GetForegroundWindow()

$text =
    New-Object System.Text.StringBuilder 1024

[AIForgeForeground]::GetWindowText(
    $handle,
    $text,
    $text.Capacity
) | Out-Null

$processId = 0

[AIForgeForeground]::GetWindowThreadProcessId(
    $handle,
    [ref]$processId
) | Out-Null

$processName = ""

try
{
    $processName =
        (
            Get-Process
                -Id $processId
                -ErrorAction Stop
        ).ProcessName
}
catch
{
    $processName = ""
}

[pscustomobject]@{
    handle = $handle.ToInt64()
    title = $text.ToString()
    processName = $processName
} |
ConvertTo-Json -Compress
`;

            execFile(
                "powershell.exe",
                [
                    "-NoProfile",
                    "-ExecutionPolicy",
                    "Bypass",
                    "-Command",
                    script
                ],
                {
                    windowsHide: true,
                    timeout: 2000
                },
                (
                    error,
                    stdout
                ) => {

                    if (error) {

                        resolve(
                            null
                        );

                        return;
                    }

                    try {

                        resolve(
                            JSON.parse(
                                String(
                                    stdout
                                ).trim()
                            )
                        );

                    } catch (
                        parseError
                    ) {

                        resolve(
                            null
                        );
                    }
                }
            );
        }
    );
}


// =========================================================
// CHECK TARGET WINDOW CONTEXT
// =========================================================

async function syncOverlayVisibility() {

    if (
        foregroundCheckRunning
    ) {
        return;
    }

    if (
        !overlayState.sourceWindow ||
        !overlayState.annotations.length
    ) {
        return;
    }

    foregroundCheckRunning =
        true;

    try {

        const foreground =
            await getForegroundWindowInfo();

        if (!foreground) {
            return;
        }

        const source =
            overlayState.sourceWindow;

        const foregroundTitle =
            normalizeWindowTitle(
                foreground.title
            );

        const sourceTitle =
            normalizeWindowTitle(
                source.title
            );

        const sameTitle =
            foregroundTitle ===
            sourceTitle;

        const sameProcess =
            normalizeWindowTitle(
                foreground.processName
            ) ===
            normalizeWindowTitle(
                source.processName
            );

        /*
         * Browser tabs normally keep the same top-level
         * window handle but their title changes.
         *
         * Isliye title comparison important hai.
         */
        const shouldShow =
            sameTitle &&
            sameProcess;

        if (
            overlayState.visible !==
            shouldShow
        ) {

            overlayState.visible =
                shouldShow;

            console.log(
                "OVERLAY CONTEXT VISIBILITY =",
                shouldShow
            );

            if (
                source.title
            ) {

                console.log(
                    "OVERLAY SOURCE WINDOW =",
                    source.title
                );
            }

            console.log(
                "CURRENT FOREGROUND WINDOW =",
                foreground.title
            );
        }

    } finally {

        foregroundCheckRunning =
            false;
    }
}


// =========================================================
// START OVERLAY CONTEXT MONITOR
// =========================================================

function startOverlayContextMonitor() {

    setInterval(
        () => {

            syncOverlayVisibility()
                .catch(error => {

                    console.log(
                        "OVERLAY CONTEXT CHECK ERROR =",
                        error
                    );

                });

        },
        500
    );
}


// =========================================================
// OVERLAY HTTP BRIDGE
// =========================================================

function startOverlayBridge() {

    const server =
        http.createServer(
            (req, res) => {

                res.setHeader(
                    "Access-Control-Allow-Origin",
                    "*"
                );

                res.setHeader(
                    "Access-Control-Allow-Methods",
                    "GET, POST, OPTIONS"
                );

                res.setHeader(
                    "Access-Control-Allow-Headers",
                    "Content-Type"
                );

                if (
                    req.method ===
                    "OPTIONS"
                ) {

                    res.writeHead(
                        204
                    );

                    res.end();

                    return;
                }


                // =========================================
                // GET OVERLAY STATE
                // =========================================

                if (
                    req.method === "GET" &&
                    req.url === "/overlay/state"
                ) {

                    res.writeHead(
                        200,
                        {
                            "Content-Type":
                                "application/json"
                        }
                    );

                    res.end(
                        JSON.stringify(
                            overlayState
                        )
                    );

                    return;
                }


                // =========================================
                // UPDATE OVERLAY
                // =========================================

                if (
                    req.method === "POST" &&
                    req.url === "/overlay/update"
                ) {

                    let body = "";

                    req.on(
                        "data",
                        chunk => {

                            body +=
                                chunk.toString();

                        }
                    );

                    req.on(
                        "end",
                        async () => {

                            try {

                                const incoming =
                                    JSON.parse(
                                        body
                                    );

                                const annotations =
                                    Array.isArray(
                                        incoming.annotations
                                    )
                                        ? incoming.annotations
                                        : [];

                                const visible =
                                    incoming.visible ===
                                    true;

                                // =====================================
                                // CLEAR OVERLAY
                                // =====================================

                                if (
                                    !visible ||
                                    annotations.length === 0
                                ) {

                                    overlayState = {

                                        visible:
                                            false,

                                        annotations:
                                            [],

                                        sourceWindow:
                                            null
                                    };

                                    console.log(
                                        "OVERLAY CLEARED"
                                    );

                                    res.writeHead(
                                        200,
                                        {
                                            "Content-Type":
                                                "application/json"
                                        }
                                    );

                                    res.end(
                                        JSON.stringify({
                                            success:
                                                true
                                        })
                                    );

                                    return;
                                }


                                // =====================================
                                // FIND TARGET WINDOW
                                // =====================================

                                const firstAnnotation =
                                    annotations[0];

                                const centerX =
                                    Number(
                                        firstAnnotation.x || 0
                                    ) +
                                    Number(
                                        firstAnnotation.width || 0
                                    ) /
                                    2;

                                const centerY =
                                    Number(
                                        firstAnnotation.y || 0
                                    ) +
                                    Number(
                                        firstAnnotation.height || 0
                                    ) /
                                    2;

                                const sourceWindow =
                                    await getWindowInfoAtPoint(
                                        centerX,
                                        centerY
                                    );


                                overlayState = {

                                    visible:
                                        sourceWindow
                                            ? true
                                            : visible,

                                    annotations:
                                        annotations,

                                    sourceWindow:
                                        sourceWindow
                                };

                                console.log(
                                    "OVERLAY STATE UPDATED =",
                                    overlayState
                                );

                                res.writeHead(
                                    200,
                                    {
                                        "Content-Type":
                                            "application/json"
                                    }
                                );

                                res.end(
                                    JSON.stringify({
                                        success:
                                            true,

                                        sourceWindow:
                                            sourceWindow
                                    })
                                );

                            } catch (
                                error
                            ) {

                                console.log(
                                    "OVERLAY UPDATE ERROR =",
                                    error
                                );

                                res.writeHead(
                                    400,
                                    {
                                        "Content-Type":
                                            "application/json"
                                    }
                                );

                                res.end(
                                    JSON.stringify({
                                        success:
                                            false,

                                        message:
                                            "Invalid JSON."
                                    })
                                );
                            }
                        }
                    );

                    return;
                }


                res.writeHead(
                    404
                );

                res.end();
            }
        );


    server.listen(
        OVERLAY_PORT,
        "127.0.0.1",
        () => {

            console.log(
                `AIForge Overlay Bridge running on http://127.0.0.1:${OVERLAY_PORT}`
            );

        }
    );
}


// =========================================================
// CREATE OVERLAY WINDOW
// =========================================================

function createOverlayWindow() {

    const display =
        screen.getPrimaryDisplay();

    const {
        x,
        y,
        width,
        height
    } = display.bounds;


    overlayWindow =
        new BrowserWindow({

            x,
            y,
            width,
            height,

            frame: false,

            transparent: true,

            backgroundColor:
                "#00000000",

            resizable: false,

            movable: false,

            minimizable: false,

            maximizable: false,

            closable: false,

            focusable: false,

            skipTaskbar: true,

            hasShadow: false,

            alwaysOnTop: true,

            webPreferences: {

                contextIsolation: true,

                nodeIntegration: false
            }
        });


    overlayWindow.setAlwaysOnTop(
        true,
        "screen-saver"
    );


    overlayWindow.setContentProtection(
        true
    );


    overlayWindow.setIgnoreMouseEvents(
        true,
        {
            forward: true
        }
    );


    overlayWindow.loadFile(
        __dirname +
        "/overlay.html"
    );


    overlayWindow.on(
        "closed",
        () => {

            overlayWindow =
                null;

        }
    );
}


// =========================================================
// APP START
// =========================================================

app.whenReady().then(
    () => {

        startOverlayBridge();

        createOverlayWindow();

        startOverlayContextMonitor();


        app.on(
            "activate",
            () => {

                if (
                    BrowserWindow
                        .getAllWindows()
                        .length === 0
                ) {

                    createOverlayWindow();

                }

            }
        );
    }
);


// =========================================================
// APP CLOSE
// =========================================================

app.on(
    "window-all-closed",
    () => {

        if (
            process.platform !==
            "darwin"
        ) {

            app.quit();

        }
    }
);