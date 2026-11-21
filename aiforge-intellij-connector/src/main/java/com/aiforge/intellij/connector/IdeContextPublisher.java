package com.aiforge.intellij.connector;

import com.intellij.openapi.Disposable;
import com.intellij.openapi.application.Application;
import com.intellij.openapi.application.ApplicationManager;
import com.intellij.openapi.application.ModalityState;
import com.intellij.openapi.components.Service;
import com.intellij.openapi.diagnostic.Logger;
import com.intellij.openapi.editor.Document;
import com.intellij.openapi.editor.Editor;
import com.intellij.openapi.fileEditor.FileDocumentManager;
import com.intellij.openapi.fileEditor.FileEditorManager;
import com.intellij.openapi.project.Project;
import com.intellij.openapi.vfs.VirtualFile;

import java.awt.Window;
import javax.swing.SwingUtilities;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

@Service(Service.Level.PROJECT)
public final class IdeContextPublisher implements Disposable {

    private static final Logger LOG =
            Logger.getInstance(IdeContextPublisher.class);

    private static final String BACKEND_URL = "http://127.0.0.1:38476/context";

    private static final String TOKEN_HEADER =
            "X-AIForge-Connector-Token";

    private static final int MAX_CONTENT_LENGTH = 250000;

    private final Project project;

    private final ScheduledExecutorService scheduler =
            Executors.newSingleThreadScheduledExecutor(runnable -> {
                Thread thread = new Thread(
                        runnable,
                        "aiforge-live-context-publisher"
                );
                thread.setDaemon(true);
                return thread;
            });

    private final HttpClient httpClient =
            HttpClient.newBuilder()
                    .connectTimeout(Duration.ofSeconds(5))
                    .build();

    private final AtomicBoolean started =
            new AtomicBoolean(false);

    private final AtomicBoolean backendWarningLogged =
            new AtomicBoolean(false);

    public IdeContextPublisher(Project project) {
        this.project = project;
    }

    public void start() {

        if (project.isDisposed()
                || !started.compareAndSet(false, true)) {
            return;
        }

        scheduler.scheduleWithFixedDelay(
                this::publishSafely,
                0,
                2,
                TimeUnit.SECONDS
        );

        LOG.info("AIForge automatic context publishing started.");
    }

    private void publishSafely() {

        try {

            if (project.isDisposed()) {
                return;
            }

            ContextSnapshot snapshot = readActiveContext();

            if (snapshot == null) {
                return;
            }

            String requestBody = buildRequestBody(snapshot);

            HttpRequest request =
                    HttpRequest.newBuilder()
                            .uri(URI.create(BACKEND_URL))
                            .timeout(Duration.ofSeconds(10))
                            .header("Content-Type", "application/json")
                            .POST(
                                    HttpRequest.BodyPublishers.ofString(
                                            requestBody,
                                            StandardCharsets.UTF_8
                                    )
                            )
                            .build();

            HttpResponse<String> response =
                    httpClient.send(
                            request,
                            HttpResponse.BodyHandlers.ofString(
                                    StandardCharsets.UTF_8
                            )
                    );

            if (response.statusCode() == 202) {

                backendWarningLogged.set(false);
                return;
            }

            if (response.statusCode() == 401) {

                LOG.warn(
                        "AIForge Desktop Companion rejected the connector token. Re-pairing may be required."
                );

                return;
            }

            if (backendWarningLogged.compareAndSet(false, true)) {

                String responseBody = response.body();

                if (responseBody != null && responseBody.length() > 1000) {
                    responseBody = responseBody.substring(0, 1000);
                }

                LOG.warn(
                        "AIForge context publishing returned HTTP "
                                + response.statusCode()
                                + " | Backend response: "
                                + responseBody
                );
            }

        } catch (InterruptedException exception) {

            Thread.currentThread().interrupt();

        } catch (Exception exception) {

            if (backendWarningLogged.compareAndSet(false, true)) {

                LOG.warn(
                        "AIForge automatic context publishing failed.",
                        exception
                );
            }
        }
    }

    private ContextSnapshot readActiveContext() {

        Application application =
                ApplicationManager.getApplication();

        AtomicReference<ContextSnapshot> result =
                new AtomicReference<>();

        Runnable readTask = () -> application.runReadAction(() -> {

            if (project.isDisposed()) {
                return;
            }

            Editor editor =
                    FileEditorManager.getInstance(project)
                            .getSelectedTextEditor();

            if (editor == null) {
                return;
            }

            Document document = editor.getDocument();

            VirtualFile file =
                    FileDocumentManager.getInstance()
                            .getFile(document);

            if (file == null
                    || !file.isValid()
                    || !file.isInLocalFileSystem()) {
                return;
            }

            String projectRoot = project.getBasePath();

            if (projectRoot == null
                    || file.getPath().length() > 2000
                    || projectRoot.length() > 1000) {
                return;
            }

            String content = document.getText();

            int caretOffset =
                    editor.getCaretModel().getOffset();

            content = boundedContent(
                    content,
                    caretOffset
            );

            var selectionModel =
                    editor.getSelectionModel();

            String selectedText =
                    selectionModel.hasSelection()
                            ? selectionModel.getSelectedText()
                            : null;

            if (selectedText != null
                    && selectedText.length() > 80000) {

                selectedText =
                        selectedText.substring(0, 80000);
            }

            Integer selectionStart =
                    selectionModel.hasSelection()
                            ? selectionModel.getSelectionStart()
                            : null;

            Integer selectionEnd =
                    selectionModel.hasSelection()
                            ? selectionModel.getSelectionEnd()
                            : null;

            Window window =
                    SwingUtilities.getWindowAncestor(
                            editor.getContentComponent()
                    );

            boolean windowFocused =
                    window != null && window.isFocused();

            result.set(
                    new ContextSnapshot(
                            projectRoot,
                            file.getPath(),
                            file.getName(),
                            file.getFileType().getName(),
                            FileDocumentManager.getInstance()
                                    .isFileModified(file),
                            content,
                            selectedText,
                            caretOffset,
                            selectionStart,
                            selectionEnd,
                            windowFocused
                    )
            );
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

    private static String boundedContent(
            String content,
            int caretOffset
    ) {

        if (content.length() <= MAX_CONTENT_LENGTH) {
            return content;
        }

        int anchor = Math.max(
                0,
                Math.min(caretOffset, content.length())
        );

        int start = Math.max(
                0,
                Math.min(
                        anchor - MAX_CONTENT_LENGTH / 2,
                        content.length() - MAX_CONTENT_LENGTH
                )
        );

        int end = Math.min(
                content.length(),
                start + MAX_CONTENT_LENGTH
        );

        return (start > 0
                ? "[Earlier content truncated]\n"
                : "")
                + content.substring(start, end)
                + (end < content.length()
                ? "\n[Remaining content truncated]"
                : "");
    }

    private String buildRequestBody(ContextSnapshot snapshot) {

        return "{"
                + "\"projectRoot\":" + json(snapshot.projectRoot()) + ","
                + "\"filePath\":" + json(snapshot.filePath()) + ","
                + "\"fileName\":" + json(snapshot.fileName()) + ","
                + "\"fileType\":" + json(snapshot.fileType()) + ","
                + "\"ideType\":\"INTELLIJ\","
                + "\"modified\":" + snapshot.modified() + ","
                + "\"content\":" + json(snapshot.content()) + ","
                + "\"selectedText\":" + json(snapshot.selectedText()) + ","
                + "\"caretOffset\":" + snapshot.caretOffset() + ","
                + "\"selectionStart\":" + nullableInteger(snapshot.selectionStart()) + ","
                + "\"selectionEnd\":" + nullableInteger(snapshot.selectionEnd()) + ","
                + "\"diagnostics\":null,"
                + "\"windowFocused\":" + snapshot.windowFocused()
                + "}";
    }

    private static String nullableInteger(Integer value) {
        return value == null ? "null" : value.toString();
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

                        result.append(
                                String.format(
                                        "\\u%04x",
                                        (int) character
                                )
                        );

                    } else {

                        result.append(character);
                    }
                }
            }
        }

        return result.append("\"").toString();
    }

    @Override
    public void dispose() {

        scheduler.shutdownNow();

        LOG.info(
                "AIForge automatic context publisher stopped."
        );
    }

    private record ContextSnapshot(
            String projectRoot,
            String filePath,
            String fileName,
            String fileType,
            boolean modified,
            String content,
            String selectedText,
            int caretOffset,
            Integer selectionStart,
            Integer selectionEnd,
            boolean windowFocused
    ) {
    }
}