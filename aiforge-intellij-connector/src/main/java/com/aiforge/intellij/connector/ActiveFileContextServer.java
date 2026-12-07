package com.aiforge.intellij.connector;

import com.intellij.openapi.Disposable;
import com.intellij.openapi.application.Application;
import com.intellij.openapi.application.ApplicationManager;
import com.intellij.openapi.application.ModalityState;
import com.intellij.openapi.command.WriteCommandAction;
import com.intellij.openapi.components.Service;
import com.intellij.openapi.editor.Document;
import com.intellij.openapi.editor.Editor;
import com.intellij.openapi.fileEditor.FileDocumentManager;
import com.intellij.openapi.fileEditor.FileEditorManager;
import com.intellij.openapi.project.Project;
import com.intellij.openapi.project.ProjectManager;
import com.intellij.openapi.vfs.VirtualFile;
import com.intellij.openapi.diagnostic.Logger;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import java.io.IOException;
import java.io.InputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Duration;
import java.util.Base64;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicReference;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

@Service(Service.Level.PROJECT)
public final class ActiveFileContextServer implements Disposable {

    private static final Logger LOG =
            Logger.getInstance(ActiveFileContextServer.class);

    private static final String HOST = "127.0.0.1";
    private static final int PORT = 8765;
    private static final String CONTEXT_ENDPOINT = "/context";
    private static final String EDIT_ENDPOINT = "/edit";

    private static final Object SERVER_LOCK = new Object();
    private static volatile ActiveFileContextServer activeServerInstance;
    private static volatile Path customTokenPath = null;
    private static volatile Integer customPortForTesting = null;

    private final Project project;
    private final ProjectFileSidecarLock sidecarLock = new ProjectFileSidecarLock();

    private HttpServer server;
    private ExecutorService executor;
    private String secretToken;
    private volatile String lastStartupError;

    public ActiveFileContextServer(Project project) {
        this.project = project;
    }

    public synchronized void start() {
        start(false);
    }

    public synchronized void start(boolean forceTakeover) {
        synchronized (SERVER_LOCK) {
            if (server != null) {
                return;
            }

            if (project != null && project.isDisposed()) {
                LOG.warn("Cannot start AIForge Context Server: project is disposed.");
                return;
            }

            if (activeServerInstance != null && activeServerInstance != this) {
                if (activeServerInstance.isRunning()
                        && (activeServerInstance.project == null || !activeServerInstance.project.isDisposed())) {
                    if (forceTakeover) {
                        String oldName = activeServerInstance.project != null
                                ? activeServerInstance.project.getName() : "previous";
                        String newName = project != null ? project.getName() : "new";
                        LOG.info("Transferring AIForge Context Server from project '"
                                + oldName + "' to '" + newName + "'.");
                        activeServerInstance.stopServer();
                    } else {
                        String existingName = activeServerInstance.project != null
                                ? activeServerInstance.project.getName() : "unknown";
                        String currentName = project != null ? project.getName() : "unknown";
                        LOG.info("AIForge Context Server is already running for project '"
                                + existingName + "'. Skipping duplicate startup for project '"
                                + currentName + "'.");
                        return;
                    }
                } else {
                    activeServerInstance = null;
                }
            }

            try {
                secretToken = loadOrCreateToken();
            } catch (IOException exception) {
                lastStartupError = "Failed to create or read context token: " + exception.getMessage();
                LOG.warn("Could not start AIForge Context Server: context token file failure at "
                        + resolveTokenFile(), exception);
                stopServer();
                return;
            }

            int port = getPort();
            try {
                server = HttpServer.create(
                        new InetSocketAddress(
                                InetAddress.getByName(HOST),
                                port
                        ),
                        0
                );
            } catch (java.net.BindException bindException) {
                lastStartupError = "Port " + port + " is already in use by another process";
                LOG.warn("Could not start AIForge Context Server: port "
                        + port + " is already in use by another process.", bindException);
                stopServer();
                return;
            } catch (Exception bindException) {
                lastStartupError = "Failed to bind to " + HOST + ":" + port + " - " + bindException.getMessage();
                LOG.warn("Could not start AIForge Context Server: bind failed", bindException);
                stopServer();
                return;
            }

            try {
                executor = Executors.newFixedThreadPool(2, runnable -> {
                    Thread thread = new Thread(
                            runnable,
                            "aiforge-context-http"
                    );
                    thread.setDaemon(true);
                    return thread;
                });

                server.setExecutor(executor);
                server.createContext(CONTEXT_ENDPOINT, this::handleContextOrEdit);
                server.createContext(EDIT_ENDPOINT, this::handleEdit);
                server.start();

                activeServerInstance = this;
                lastStartupError = null;

                LOG.info(
                        "AIForge Context Server started at http://"
                                + HOST + ":" + port + CONTEXT_ENDPOINT
                                + (project != null ? " for project '" + project.getName() + "'" : "")
                );

            } catch (Exception exception) {
                lastStartupError = "HTTP server startup failed: " + exception.getMessage();
                LOG.warn("Could not start AIForge Context Server: failed to start HTTP handler", exception);
                stopServer();
            }
        }
    }

    private Path resolveTokenFile() {
        if (customTokenPath != null) {
            return customTokenPath;
        }
        return Path.of(
                System.getProperty("user.home"),
                ".aiforge",
                "context-token.txt"
        );
    }

    private String loadOrCreateToken() throws IOException {

        Path tokenFile = resolveTokenFile();

        Files.createDirectories(tokenFile.getParent());

        if (Files.exists(tokenFile)) {
            String existing = Files.readString(
                    tokenFile,
                    StandardCharsets.UTF_8
            ).trim();

            if (!existing.isEmpty()) {
                return existing;
            }
        }

        byte[] randomBytes = new byte[32];
        new SecureRandom().nextBytes(randomBytes);

        String generated = Base64.getUrlEncoder()
                .withoutPadding()
                .encodeToString(randomBytes);

        Files.writeString(
                tokenFile,
                generated,
                StandardCharsets.UTF_8,
                StandardOpenOption.CREATE,
                StandardOpenOption.TRUNCATE_EXISTING
        );

        LOG.info(
                "AIForge context authentication token created at: "
                        + tokenFile
        );

        return generated;
    }

    private void handleContextOrEdit(HttpExchange exchange) throws IOException {
        String method = exchange.getRequestMethod();
        if ("GET".equalsIgnoreCase(method)) {
            handleGetContext(exchange);
        } else if ("POST".equalsIgnoreCase(method)) {
            handleEdit(exchange);
        } else {
            exchange.getResponseHeaders().set("Allow", "GET, POST");
            writeJson(exchange, 405, "{\"ok\":false,\"error\":\"Method not allowed\"}");
            exchange.close();
        }
    }

    private void handleGetContext(HttpExchange exchange) throws IOException {
        try {
            if (!isAuthorized(exchange)) {
                writeJson(exchange, 401, "{\"ok\":false,\"error\":\"Unauthorized\"}");
                return;
            }

            ContextSnapshot snapshot = readActiveFile();

            if (snapshot == null) {
                writeJson(exchange, 404, "{\"ok\":false,\"error\":\"No active editor file found\"}");
                return;
            }

            String response = "{"
                    + "\"ok\":true,"
                    + "\"projectName\":" + json(snapshot.projectName()) + ","
                    + "\"projectRoot\":" + json(snapshot.projectRoot()) + ","
                    + "\"fileName\":" + json(snapshot.fileName()) + ","
                    + "\"filePath\":" + json(snapshot.filePath()) + ","
                    + "\"relativeFilePath\":" + json(snapshot.relativeFilePath()) + ","
                    + "\"fileType\":" + json(snapshot.fileType()) + ","
                    + "\"isModified\":" + snapshot.isModified() + ","
                    + "\"modificationStamp\":" + snapshot.modificationStamp() + ","
                    + "\"contentHash\":" + json(snapshot.contentHash()) + ","
                    + "\"contentLength\":" + snapshot.content().length() + ","
                    + "\"content\":" + json(snapshot.content())
                    + "}";

            exchange.getResponseHeaders().set("Cache-Control", "no-store");
            writeJson(exchange, 200, response);

        } catch (Exception exception) {
            LOG.warn("AIForge context request failed", exception);
            writeJson(exchange, 500, "{\"ok\":false,\"error\":\"Internal context server error\"}");
        } finally {
            exchange.close();
        }
    }

    private static final Pattern SHA256_HEX_PATTERN =
            Pattern.compile("^[a-f0-9]{64}$", Pattern.CASE_INSENSITIVE);

    private void handleEdit(HttpExchange exchange) throws IOException {
        try {
            if (!"POST".equalsIgnoreCase(exchange.getRequestMethod())) {
                exchange.getResponseHeaders().set("Allow", "POST");
                writeJson(exchange, 405, "{\"ok\":false,\"error\":\"Method not allowed\"}");
                return;
            }

            if (!isAuthorized(exchange)) {
                writeJson(exchange, 401, "{\"ok\":false,\"error\":\"Unauthorized\"}");
                return;
            }

            String body;
            try (InputStream is = exchange.getRequestBody()) {
                body = new String(is.readAllBytes(), StandardCharsets.UTF_8);
            }

            String relativeFilePath = extractJsonString(body, "relativeFilePath");
            String rawAppliedHash = extractJsonString(body, "appliedContentHash");
            if (rawAppliedHash == null || rawAppliedHash.isBlank()) {
                rawAppliedHash = extractJsonString(body, "expectedCurrentHash");
            }
            final String appliedContentHash = rawAppliedHash;
            Long expectedModificationStamp = extractJsonLong(body, "expectedModificationStamp");
            String expectedBaseHash = extractJsonString(body, "expectedBaseHash");

            if (appliedContentHash == null || !SHA256_HEX_PATTERN.matcher(appliedContentHash).matches()) {
                writeJson(exchange, 400, "{\"ok\":false,\"error\":\"appliedContentHash is required and must be a 64-character hex SHA-256 string\"}");
                return;
            }

            if (project.isDisposed()) {
                writeJson(exchange, 409, "{\"ok\":false,\"error\":\"Cannot synchronize: project is disposed\"}");
                return;
            }

            String basePath = project.getBasePath();
            if (basePath == null || basePath.isBlank()) {
                writeJson(exchange, 409, "{\"ok\":false,\"error\":\"Cannot synchronize: project base path is unavailable\"}");
                return;
            }
            Path projectRoot = Path.of(basePath);

            Application application = ApplicationManager.getApplication();

            // Determine target relative path outside EDT
            String targetRelative = relativeFilePath;
            if (targetRelative == null || targetRelative.isBlank()) {
                AtomicReference<String> relRef = new AtomicReference<>();
                application.runReadAction(() -> {
                    if (project.isDisposed()) return;
                    Editor editor = FileEditorManager.getInstance(project).getSelectedTextEditor();
                    if (editor == null) return;
                    Document doc = editor.getDocument();
                    VirtualFile file = FileDocumentManager.getInstance().getFile(doc);
                    if (file == null || !file.isValid()) return;
                    relRef.set(computeRelativePath(basePath, file.getPath()));
                });
                targetRelative = relRef.get();
                if (targetRelative == null || targetRelative.isBlank()) {
                    writeJson(exchange, 404, "{\"ok\":false,\"error\":\"No active editor file found\"}");
                    return;
                }
            }

            String canonicalRelative;
            try {
                canonicalRelative = ProjectFileSidecarLock.canonicalizePath(targetRelative);
            } catch (IllegalArgumentException iae) {
                writeJson(exchange, 400, "{\"ok\":false,\"error\":\"Invalid target file path: " + iae.getMessage() + "\"}");
                return;
            }

            // Step 3: Acquire OS-level sidecar lock OUTSIDE the EDT (Race B protection)
            ProjectFileSidecarLock.SidecarLockHandle lockHandle;
            try {
                lockHandle = sidecarLock.acquireLock(projectRoot, canonicalRelative, Duration.ofSeconds(3));
            } catch (TimeoutException te) {
                writeJson(exchange, 409, "{\"ok\":false,\"error\":\"File is locked by another write operation. Synchronization aborted.\"}");
                return;
            } catch (Exception e) {
                writeJson(exchange, 500, "{\"ok\":false,\"error\":\"Failed acquiring sidecar lock: " + e.getMessage() + "\"}");
                return;
            }

            // Steps 4-11: Enter EDT to perform final verification, VFS refresh, reload and post-reload verification
            AtomicReference<EditorSyncCoordinator.SyncOutcome> outcomeRef = new AtomicReference<>();
            try {
                application.invokeAndWait(() -> {
                    if (project.isDisposed()) {
                        outcomeRef.set(EditorSyncCoordinator.SyncOutcome.failure(409, "Cannot synchronize: project is disposed"));
                        return;
                    }

                    Editor editor = FileEditorManager.getInstance(project).getSelectedTextEditor();
                    if (editor == null) {
                        outcomeRef.set(EditorSyncCoordinator.SyncOutcome.failure(409, "Cannot synchronize: no active editor file found"));
                        return;
                    }

                    Document document = editor.getDocument();
                    VirtualFile file = FileDocumentManager.getInstance().getFile(document);
                    if (file == null || !file.isValid()) {
                        outcomeRef.set(EditorSyncCoordinator.SyncOutcome.failure(409, "Cannot synchronize: active editor file is invalid or closed"));
                        return;
                    }

                    EditorSyncCoordinator.IEditorContextAdapter adapter =
                            new EditorSyncCoordinator.IntelliJEditorContextAdapter(project, editor, file, document);
                    EditorSyncCoordinator.SyncRequest syncReq =
                            new EditorSyncCoordinator.SyncRequest(canonicalRelative, appliedContentHash, expectedModificationStamp, expectedBaseHash);

                    EditorSyncCoordinator.SyncOutcome outcome =
                            EditorSyncCoordinator.performSyncInEdt(syncReq, adapter, projectRoot);
                    outcomeRef.set(outcome);
                }, ModalityState.any());
            } finally {
                // Step 13: Release sidecar lock in all success and failure paths
                try {
                    lockHandle.close();
                } catch (Exception e) {
                    LOG.warn("Error releasing sidecar lock", e);
                }
            }

            EditorSyncCoordinator.SyncOutcome outcome = outcomeRef.get();
            if (outcome == null) {
                writeJson(exchange, 500, "{\"ok\":false,\"error\":\"Synchronization operation produced null outcome\"}");
                return;
            }

            if (!outcome.success()) {
                writeJson(exchange, outcome.httpStatusCode(), "{\"ok\":false,\"error\":" + json(outcome.errorMessage()) + "}");
                return;
            }

            // Step 12: Return success only after every required check passes
            String successResponse = "{"
                    + "\"ok\":true,"
                    + "\"filePath\":" + json(outcome.filePath()) + ","
                    + "\"relativeFilePath\":" + json(outcome.relativeFilePath()) + ","
                    + "\"appliedContentHash\":" + json(outcome.appliedContentHash().toLowerCase()) + ","
                    + "\"modificationStamp\":" + outcome.modificationStamp() + ","
                    + "\"synchronized\":true"
                    + "}";

            writeJson(exchange, 200, successResponse);

        } catch (Exception exception) {
            LOG.warn("AIForge synchronize edit failed", exception);
            writeJson(exchange, 500, "{\"ok\":false,\"error\":\"Internal context server error: " + exception.getMessage() + "\"}");
        } finally {
            exchange.close();
        }
    }

    public boolean isAuthorized(HttpExchange exchange) {
        String authorization = exchange.getRequestHeaders().getFirst("Authorization");
        if (authorization == null || !authorization.startsWith("Bearer ")) {
            return false;
        }
        String suppliedToken = authorization.substring("Bearer ".length()).trim();
        return MessageDigest.isEqual(
                secretToken.getBytes(StandardCharsets.UTF_8),
                suppliedToken.getBytes(StandardCharsets.UTF_8)
        );
    }

    public ContextSnapshot readActiveFile() {
        Application application = ApplicationManager.getApplication();
        AtomicReference<ContextSnapshot> result = new AtomicReference<>();

        Runnable readTask = () -> application.runReadAction(() -> {
            if (project.isDisposed()) {
                return;
            }

            Editor editor = FileEditorManager.getInstance(project).getSelectedTextEditor();
            if (editor == null) {
                return;
            }

            Document document = editor.getDocument();
            VirtualFile file = FileDocumentManager.getInstance().getFile(document);
            if (file == null || !file.isValid()) {
                return;
            }

            String content = document.getText();
            String root = String.valueOf(project.getBasePath());
            String relativePath = computeRelativePath(root, file.getPath());
            String hash = computeSha256(content);
            long modStamp = document.getModificationStamp();
            boolean isModified = FileDocumentManager.getInstance().isFileModified(file);

            ContextSnapshot snapshot = new ContextSnapshot(
                    project.getName(),
                    root,
                    file.getName(),
                    file.getPath(),
                    relativePath,
                    file.getFileType().getName(),
                    isModified,
                    modStamp,
                    hash,
                    content
            );

            result.set(snapshot);
        });

        if (application.isDispatchThread()) {
            readTask.run();
        } else {
            application.invokeAndWait(readTask, ModalityState.any());
        }

        return result.get();
    }

    public static String computeSha256(byte[] bytes) {
        if (bytes == null) {
            return null;
        }
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] hash = digest.digest(bytes);
            StringBuilder hexString = new StringBuilder();
            for (byte b : hash) {
                String hex = Integer.toHexString(0xff & b);
                if (hex.length() == 1) {
                    hexString.append('0');
                }
                hexString.append(hex);
            }
            return hexString.toString();
        } catch (Exception e) {
            throw new RuntimeException("SHA-256 not available", e);
        }
    }

    public static String computeSha256(String text) {
        if (text == null) {
            return null;
        }
        return computeSha256(text.getBytes(StandardCharsets.UTF_8));
    }

    public static Long extractJsonLong(String json, String field) {
        if (json == null || field == null) {
            return null;
        }
        Pattern pattern = Pattern.compile("\"" + Pattern.quote(field) + "\"\\s*:\\s*(-?\\d+)");
        Matcher matcher = pattern.matcher(json);
        if (matcher.find()) {
            try {
                return Long.parseLong(matcher.group(1));
            } catch (NumberFormatException ignored) {
            }
        }
        return null;
    }

    public static String computeRelativePath(String projectRoot, String filePath) {
        if (projectRoot == null || filePath == null) {
            return null;
        }
        try {
            Path root = Path.of(projectRoot).toAbsolutePath().normalize();
            Path file = Path.of(filePath).toAbsolutePath().normalize();
            if (file.startsWith(root)) {
                return root.relativize(file).toString().replace('\\', '/');
            }
        } catch (Exception ignored) {
        }
        return filePath.replace('\\', '/');
    }

    public static String extractJsonString(String json, String field) {
        if (json == null || field == null) {
            return null;
        }
        Pattern pattern = Pattern.compile("\"" + Pattern.quote(field) + "\"\\s*:\\s*\"((?:\\\\\"|[^\"])*)\"");
        Matcher matcher = pattern.matcher(json);
        if (matcher.find()) {
            return unescapeJson(matcher.group(1));
        }
        return null;
    }

    public static String unescapeJson(String input) {
        if (input == null) {
            return null;
        }
        StringBuilder sb = new StringBuilder(input.length());
        boolean escaping = false;
        for (int i = 0; i < input.length(); i++) {
            char c = input.charAt(i);
            if (escaping) {
                switch (c) {
                    case '"' -> sb.append('"');
                    case '\\' -> sb.append('\\');
                    case '/' -> sb.append('/');
                    case 'b' -> sb.append('\b');
                    case 'f' -> sb.append('\f');
                    case 'n' -> sb.append('\n');
                    case 'r' -> sb.append('\r');
                    case 't' -> sb.append('\t');
                    case 'u' -> {
                        if (i + 4 < input.length()) {
                            String hex = input.substring(i + 1, i + 5);
                            try {
                                sb.append((char) Integer.parseInt(hex, 16));
                                i += 4;
                            } catch (NumberFormatException ignored) {
                                sb.append(c);
                            }
                        }
                    }
                    default -> sb.append(c);
                }
                escaping = false;
            } else if (c == '\\') {
                escaping = true;
            } else {
                sb.append(c);
            }
        }
        return sb.toString();
    }

    private static String json(String value) {
        if (value == null) {
            return "null";
        }
        StringBuilder result = new StringBuilder("\"");
        for (int i = 0; i < value.length(); i++) {
            char character = value.charAt(i);
            switch (character) {
                case '"' -> result.append("\\\"");
                case '\\' -> result.append("\\\\");
                case '\b' -> result.append("\\b");
                case '\f' -> result.append("\\f");
                case '\n' -> result.append("\\n");
                case '\r' -> result.append("\\r");
                case '\t' -> result.append("\\t");
                default -> {
                    if (character < 0x20) {
                        result.append(String.format("\\u%04x", (int) character));
                    } else {
                        result.append(character);
                    }
                }
            }
        }
        return result.append("\"").toString();
    }

    private static void writeJson(
            HttpExchange exchange,
            int status,
            String body
    ) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "application/json; charset=UTF-8");
        exchange.getResponseHeaders().set("X-Content-Type-Options", "nosniff");
        exchange.sendResponseHeaders(status, bytes.length);
        exchange.getResponseBody().write(bytes);
    }

    public synchronized void stopServer() {
        synchronized (SERVER_LOCK) {
            if (activeServerInstance == this) {
                activeServerInstance = null;
            }
            if (server != null) {
                try {
                    server.stop(0);
                } catch (Exception ignored) {
                }
                server = null;
            }
            if (executor != null) {
                try {
                    executor.shutdownNow();
                } catch (Exception ignored) {
                }
                executor = null;
            }
        }
    }

    @Override
    public void dispose() {
        stopServer();
        LOG.info("AIForge Context Server stopped" + (project != null ? " for project: " + project.getName() : ""));

        // If another project is open in this IDE, hand over server to it
        Application application = ApplicationManager.getApplication();
        if (application != null) {
            try {
                ProjectManager projectManager = ProjectManager.getInstance();
                if (projectManager != null) {
                    Project[] openProjects = projectManager.getOpenProjects();
                    for (Project openProject : openProjects) {
                        if (openProject != null && !openProject.isDisposed() && !openProject.equals(this.project)) {
                            ActiveFileContextServer other = openProject.getService(ActiveFileContextServer.class);
                            if (other != null && !other.isRunning()) {
                                application.executeOnPooledThread(() -> other.start());
                                break;
                            }
                        }
                    }
                }
            } catch (Exception ignored) {
            }
        }
    }

    public synchronized boolean isRunning() {
        return server != null;
    }

    public String getLastStartupError() {
        return lastStartupError;
    }

    public static int getPort() {
        return customPortForTesting != null ? customPortForTesting : PORT;
    }

    public static void setCustomPortForTesting(Integer port) {
        customPortForTesting = port;
    }

    public static void setCustomTokenPathForTesting(Path path) {
        customTokenPath = path;
    }

    public static ActiveFileContextServer getActiveServerInstance() {
        return activeServerInstance;
    }

    public static void resetActiveServerInstanceForTesting() {
        synchronized (SERVER_LOCK) {
            if (activeServerInstance != null) {
                activeServerInstance.stopServer();
                activeServerInstance = null;
            }
        }
    }

    public record ContextSnapshot(
            String projectName,
            String projectRoot,
            String fileName,
            String filePath,
            String relativeFilePath,
            String fileType,
            boolean isModified,
            long modificationStamp,
            String contentHash,
            String content
    ) {
    }

    private record ActiveEditorHandle(
            Editor editor,
            Document document,
            VirtualFile file,
            String relativeFilePath,
            boolean isModified,
            long modificationStamp,
            String currentHash,
            String content
    ) {
    }
}
