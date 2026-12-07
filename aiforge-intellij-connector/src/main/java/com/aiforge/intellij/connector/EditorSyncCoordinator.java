package com.aiforge.intellij.connector;

import com.intellij.openapi.application.ApplicationManager;
import com.intellij.openapi.editor.Document;
import com.intellij.openapi.editor.Editor;
import com.intellij.openapi.fileEditor.FileDocumentManager;
import com.intellij.openapi.project.Project;
import com.intellij.openapi.util.Computable;
import com.intellij.openapi.vfs.VirtualFile;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Objects;

/**
 * Coordinates the EDT synchronization sequence for AIForge IntelliJ Connector.
 *
 * Enforces strict transactional verification on the Event Dispatch Thread:
 * 1. Synchronous VFS refresh outside write action.
 * 2. Pre-reload physical disk hash verification against authoritative backend appliedContentHash.
 * 3. Final validation (editor identity, clean buffer, modification stamp, base hash) inside supported
 *    IntelliJ write-action boundary immediately before reload.
 * 4. Supported IntelliJ Platform Document reload (never document.setText() or saveDocument()).
 * 5. Post-reload Document content hash verification inside write-action boundary.
 * 6. Post-reload physical disk hash re-verification while OS sidecar lock remains held.
 */
public final class EditorSyncCoordinator {

    private EditorSyncCoordinator() {}

    public record SyncRequest(
            String relativeFilePath,
            String appliedContentHash,
            Long expectedModificationStamp,
            String expectedBaseHash
    ) {
        public SyncRequest {
            Objects.requireNonNull(appliedContentHash, "appliedContentHash must not be null");
        }
    }

    public record SyncOutcome(
            boolean success,
            int httpStatusCode,
            String errorMessage,
            String filePath,
            String relativeFilePath,
            String appliedContentHash,
            long modificationStamp
    ) {
        public static SyncOutcome success(String filePath, String relativeFilePath, String appliedContentHash, long modificationStamp) {
            return new SyncOutcome(true, 200, null, filePath, relativeFilePath, appliedContentHash, modificationStamp);
        }

        public static SyncOutcome failure(int httpStatusCode, String errorMessage) {
            return new SyncOutcome(false, httpStatusCode, errorMessage, null, null, null, 0);
        }
    }

    public record EditorInfo(
            String filePath,
            String relativeFilePath,
            boolean isModified,
            long modificationStamp,
            String currentHash,
            String currentText
    ) {}

    /**
     * Testable abstraction over IntelliJ Platform editor operations.
     */
    public interface IEditorContextAdapter {
        boolean isProjectDisposed();
        EditorInfo getActiveEditorInfo();
        boolean isDocumentModified();
        long getDocumentModificationStamp();
        String getDocumentText();
        void refreshVfs(boolean async, boolean recursive);
        byte[] readDiskBytes(Path path) throws IOException;
        void reloadDocumentFromDisk();
        <T> T computeInWriteAction(Computable<T> action);
    }

    /**
     * Default IntelliJ Platform production adapter.
     */
    public static class IntelliJEditorContextAdapter implements IEditorContextAdapter {
        private final Project project;
        private final Editor editor;
        private final VirtualFile file;
        private final Document document;

        public IntelliJEditorContextAdapter(Project project, Editor editor, VirtualFile file, Document document) {
            this.project = project;
            this.editor = editor;
            this.file = file;
            this.document = document;
        }

        @Override
        public boolean isProjectDisposed() {
            return project.isDisposed();
        }

        @Override
        public EditorInfo getActiveEditorInfo() {
            if (project.isDisposed() || file == null || !file.isValid()) {
                return null;
            }
            String currentText = document.getText();
            boolean isModified = FileDocumentManager.getInstance().isFileModified(file);
            long modStamp = document.getModificationStamp();
            String currentHash = ActiveFileContextServer.computeSha256(currentText);
            String root = String.valueOf(project.getBasePath());
            String activeRelative = ActiveFileContextServer.computeRelativePath(root, file.getPath());
            return new EditorInfo(file.getPath(), activeRelative, isModified, modStamp, currentHash, currentText);
        }

        @Override
        public boolean isDocumentModified() {
            return FileDocumentManager.getInstance().isFileModified(file);
        }

        @Override
        public long getDocumentModificationStamp() {
            return document.getModificationStamp();
        }

        @Override
        public String getDocumentText() {
            return document.getText();
        }

        @Override
        public void refreshVfs(boolean async, boolean recursive) {
            file.refresh(async, recursive);
        }

        @Override
        public byte[] readDiskBytes(Path path) throws IOException {
            return Files.readAllBytes(path);
        }

        @Override
        public void reloadDocumentFromDisk() {
            // Supported platform API: reloads document from disk without saveDocument() or setText()
            FileDocumentManager.getInstance().reloadFromDisk(document);
        }

        @Override
        public <T> T computeInWriteAction(Computable<T> action) {
            return ApplicationManager.getApplication().runWriteAction(action);
        }
    }

    /**
     * Executes the EDT synchronization verification and reload sequence.
     * Must be invoked on the Swing EDT while holding the OS sidecar lock.
     */
    public static SyncOutcome performSyncInEdt(
            SyncRequest request,
            IEditorContextAdapter adapter,
            Path projectRoot
    ) {
        if (adapter.isProjectDisposed()) {
            return SyncOutcome.failure(409, "Cannot synchronize: project is disposed");
        }

        EditorInfo info = adapter.getActiveEditorInfo();
        if (info == null) {
            return SyncOutcome.failure(409, "Cannot synchronize: no active editor file found");
        }

        // 1. Initial path verification before VFS refresh
        if (request.relativeFilePath() != null && !request.relativeFilePath().isBlank()) {
            try {
                String normTarget = ProjectFileSidecarLock.canonicalizePath(request.relativeFilePath());
                String normActive = info.relativeFilePath() != null
                        ? ProjectFileSidecarLock.canonicalizePath(info.relativeFilePath())
                        : "";
                if (!normTarget.equalsIgnoreCase(normActive)) {
                    return SyncOutcome.failure(409, "Active editor file does not match target path: "
                            + request.relativeFilePath() + " (active is: " + info.relativeFilePath() + ")");
                }
            } catch (IllegalArgumentException iae) {
                return SyncOutcome.failure(400, "Invalid target relative path: " + iae.getMessage());
            }
        }

        // 2. Refresh VFS synchronously OUTSIDE write action (refresh inside write action is forbidden by IntelliJ Platform)
        adapter.refreshVfs(false, false);

        Path diskPath = Path.of(info.filePath());
        byte[] preReloadDiskBytes;
        try {
            preReloadDiskBytes = adapter.readDiskBytes(diskPath);
        } catch (IOException ioe) {
            return SyncOutcome.failure(500, "Cannot read disk file for pre-reload hash verification: " + ioe.getMessage());
        }

        // 3. Pre-reload disk verification against authoritative backend appliedContentHash
        String actualPreReloadDiskHash = ActiveFileContextServer.computeSha256(preReloadDiskBytes);
        if (!actualPreReloadDiskHash.equalsIgnoreCase(request.appliedContentHash())) {
            return SyncOutcome.failure(409,
                    "Disk file content does not match backend appliedContentHash: expected "
                            + request.appliedContentHash() + " but disk has " + actualPreReloadDiskHash + ". Synchronization aborted.");
        }

        // 4. Enter supported IntelliJ Platform write-action boundary for final checks and reload
        SyncOutcome writeOutcome = adapter.computeInWriteAction(() -> {
            if (adapter.isProjectDisposed()) {
                return SyncOutcome.failure(409, "Cannot synchronize: project is disposed");
            }

            EditorInfo currentInfo = adapter.getActiveEditorInfo();
            if (currentInfo == null) {
                return SyncOutcome.failure(409, "Cannot synchronize: no active editor file found");
            }

            if (request.relativeFilePath() != null && !request.relativeFilePath().isBlank()) {
                String normTarget = ProjectFileSidecarLock.canonicalizePath(request.relativeFilePath());
                String normActive = currentInfo.relativeFilePath() != null
                        ? ProjectFileSidecarLock.canonicalizePath(currentInfo.relativeFilePath())
                        : "";
                if (!normTarget.equalsIgnoreCase(normActive)) {
                    return SyncOutcome.failure(409, "Active editor file does not match target path: "
                            + request.relativeFilePath() + " (active is: " + currentInfo.relativeFilePath() + ")");
                }
            }

            // Final dirty state check inside write-action boundary (Race A protection)
            if (adapter.isDocumentModified()) {
                return SyncOutcome.failure(409,
                        "Cannot synchronize: editor document has unsaved user modifications. User content preserved.");
            }

            // Final modification stamp check inside write-action boundary
            long currentModStamp = adapter.getDocumentModificationStamp();
            if (request.expectedModificationStamp() != null && request.expectedModificationStamp().longValue() != currentModStamp) {
                return SyncOutcome.failure(409,
                        "Stale editor document: modification stamp mismatch. Expected "
                                + request.expectedModificationStamp() + " but found " + currentModStamp);
            }

            // Final base hash check inside write-action boundary
            String currentText = adapter.getDocumentText();
            String currentHash = ActiveFileContextServer.computeSha256(currentText);
            if (request.expectedBaseHash() != null && !request.expectedBaseHash().isBlank()) {
                if (!request.expectedBaseHash().equalsIgnoreCase(currentHash)) {
                    return SyncOutcome.failure(409,
                            "Stale editor document: base content hash mismatch. Expected "
                                    + request.expectedBaseHash() + " but found " + currentHash);
                }
            }

            // Reload editor document from authoritative disk file using supported platform API
            // NEVER call document.setText() or saveDocument()
            adapter.reloadDocumentFromDisk();

            // Post-reload in-memory Document hash verification inside write-action boundary
            String postReloadText = adapter.getDocumentText();
            String postReloadHash = ActiveFileContextServer.computeSha256(postReloadText);
            if (!postReloadHash.equalsIgnoreCase(request.appliedContentHash())) {
                return SyncOutcome.failure(409,
                        "Post-reload Document hash does not match appliedContentHash: expected "
                                + request.appliedContentHash() + " but Document has " + postReloadHash + ". Synchronization aborted.");
            }

            long finalStamp = adapter.getDocumentModificationStamp();
            return SyncOutcome.success(currentInfo.filePath(), currentInfo.relativeFilePath(), request.appliedContentHash(), finalStamp);
        });

        if (!writeOutcome.success()) {
            return writeOutcome;
        }

        // 5. Post-reload physical disk re-verification while OS sidecar lock remains held
        byte[] postReloadDiskBytes;
        try {
            postReloadDiskBytes = adapter.readDiskBytes(diskPath);
        } catch (IOException ioe) {
            return SyncOutcome.failure(500, "Cannot read disk file for post-reload verification: " + ioe.getMessage());
        }

        String actualPostReloadDiskHash = ActiveFileContextServer.computeSha256(postReloadDiskBytes);
        if (!actualPostReloadDiskHash.equalsIgnoreCase(request.appliedContentHash())) {
            return SyncOutcome.failure(409,
                    "Post-reload disk file hash does not match backend appliedContentHash: expected "
                            + request.appliedContentHash() + " but disk has " + actualPostReloadDiskHash + ". Synchronization aborted.");
        }

        return writeOutcome;
    }
}
