
package com.aiforge.intellij.connector;

import com.intellij.openapi.Disposable;
import com.intellij.openapi.application.Application;
import com.intellij.openapi.application.ApplicationManager;
import com.intellij.openapi.application.ModalityState;
import com.intellij.openapi.components.Service;
import com.intellij.openapi.editor.Document;
import com.intellij.openapi.editor.Editor;
import com.intellij.openapi.fileEditor.FileDocumentManager;
import com.intellij.openapi.fileEditor.FileEditorManager;
import com.intellij.openapi.project.Project;
import com.intellij.openapi.vfs.VirtualFile;
import com.intellij.openapi.diagnostic.Logger;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicReference;

@Service(Service.Level.PROJECT)
public final class ActiveFileContextServer implements Disposable {

    private static final Logger LOG =
            Logger.getInstance(ActiveFileContextServer.class);

    private static final String HOST = "127.0.0.1";
    private static final int PORT = 8765;
    private static final String ENDPOINT = "/context";

    private final Project project;

    private HttpServer server;
    private ExecutorService executor;
    private String secretToken;

    public ActiveFileContextServer(Project project) {
        this.project = project;
    }

    public synchronized void start() {
        if (server != null) {
            return;
        }

        try {
            secretToken = loadOrCreateToken();

            server = HttpServer.create(
                    new InetSocketAddress(
                            InetAddress.getByName(HOST),
                            PORT
                    ),
                    0
            );

            executor = Executors.newFixedThreadPool(2, runnable -> {
                Thread thread = new Thread(
                        runnable,
                        "aiforge-context-http"
                );
                thread.setDaemon(true);
                return thread;
            });

            server.setExecutor(executor);
            server.createContext(ENDPOINT, this::handleContext);
            server.start();

            LOG.info(
                    "AIForge Context Server started at http://"
                            + HOST + ":" + PORT + ENDPOINT
            );

        } catch (Exception exception) {
            LOG.warn("Could not start AIForge Context Server", exception);
            stopServer();
        }
    }

    private String loadOrCreateToken() throws IOException {

        Path tokenFile = Path.of(
                System.getProperty("user.home"),
                ".aiforge",
                "context-token.txt"
        );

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

    private void handleContext(HttpExchange exchange)
            throws IOException {

        try {

            if (!"GET".equalsIgnoreCase(
                    exchange.getRequestMethod()
            )) {
                exchange.getResponseHeaders().set("Allow", "GET");

                writeJson(
                        exchange,
                        405,
                        "{\"ok\":false,\"error\":\"Method not allowed\"}"
                );
                return;
            }

            if (!isAuthorized(exchange)) {
                writeJson(
                        exchange,
                        401,
                        "{\"ok\":false,\"error\":\"Unauthorized\"}"
                );
                return;
            }

            ContextSnapshot snapshot = readActiveFile();

            if (snapshot == null) {
                writeJson(
                        exchange,
                        404,
                        "{\"ok\":false,\"error\":\"No active editor file found\"}"
                );
                return;
            }

            String response = "{"
                    + "\"ok\":true,"
                    + "\"projectName\":" + json(snapshot.projectName()) + ","
                    + "\"projectRoot\":" + json(snapshot.projectRoot()) + ","
                    + "\"fileName\":" + json(snapshot.fileName()) + ","
                    + "\"filePath\":" + json(snapshot.filePath()) + ","
                    + "\"fileType\":" + json(snapshot.fileType()) + ","
                    + "\"isModified\":" + snapshot.isModified() + ","
                    + "\"contentLength\":" + snapshot.content().length() + ","
                    + "\"content\":" + json(snapshot.content())
                    + "}";

            exchange.getResponseHeaders().set(
                    "Cache-Control",
                    "no-store"
            );

            writeJson(exchange, 200, response);

        } catch (Exception exception) {

            LOG.warn("AIForge context request failed", exception);

            writeJson(
                    exchange,
                    500,
                    "{\"ok\":false,\"error\":\"Internal context server error\"}"
            );

        } finally {
            exchange.close();
        }
    }

    private boolean isAuthorized(HttpExchange exchange) {

        String authorization = exchange.getRequestHeaders()
                .getFirst("Authorization");

        if (authorization == null
                || !authorization.startsWith("Bearer ")) {
            return false;
        }

        String suppliedToken =
                authorization.substring("Bearer ".length()).trim();

        return MessageDigest.isEqual(
                secretToken.getBytes(StandardCharsets.UTF_8),
                suppliedToken.getBytes(StandardCharsets.UTF_8)
        );
    }

    private ContextSnapshot readActiveFile() {

        Application application =
                ApplicationManager.getApplication();

        AtomicReference<ContextSnapshot> result =
                new AtomicReference<>();

        Runnable readTask = () -> application.runReadAction(() -> {

            if (project.isDisposed()) {
                return;
            }

            Editor editor = FileEditorManager
                    .getInstance(project)
                    .getSelectedTextEditor();

            if (editor == null) {
                return;
            }

            Document document = editor.getDocument();

            VirtualFile file = FileDocumentManager
                    .getInstance()
                    .getFile(document);

            if (file == null || !file.isValid()) {
                return;
            }

            String content = document.getText();

            ContextSnapshot snapshot = new ContextSnapshot(
                    project.getName(),
                    String.valueOf(project.getBasePath()),
                    file.getName(),
                    file.getPath(),
                    file.getFileType().getName(),
                    FileDocumentManager.getInstance()
                            .isFileModified(file),
                    content
            );

            result.set(snapshot);
        });

        if (application.isDispatchThread()) {
            readTask.run();
        } else {
            application.invokeAndWait(
                    readTask,
                    ModalityState.any()
            );
        }

        return result.get();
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
                        result.append(String.format(
                                "\\u%04x",
                                (int) character
                        ));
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

        exchange.getResponseHeaders().set(
                "Content-Type",
                "application/json; charset=UTF-8"
        );

        exchange.getResponseHeaders().set(
                "X-Content-Type-Options",
                "nosniff"
        );

        exchange.sendResponseHeaders(status, bytes.length);

        exchange.getResponseBody().write(bytes);
    }

    private synchronized void stopServer() {

        if (server != null) {
            server.stop(0);
            server = null;
        }

        if (executor != null) {
            executor.shutdownNow();
            executor = null;
        }
    }

    @Override
    public void dispose() {
        stopServer();
        LOG.info("AIForge Context Server stopped.");
    }

    private record ContextSnapshot(
            String projectName,
            String projectRoot,
            String fileName,
            String filePath,
            String fileType,
            boolean isModified,
            String content
    ) {
    }
}
