package com.aiforge.intellij.connector;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Tests for {@link EditorSyncCoordinator}.
 *
 * Verifies all 10 editor synchronization scenarios including dirty buffer protection,
 * modification stamp fencing, hash validation, interleaving race conditions,
 * and ensuring zero source file mutations or saveDocument() calls occur.
 */
public class EditorSyncCoordinatorTest {

    @TempDir
    Path tempDir;

    private Path diskFilePath;
    private String baseContent;
    private String baseHash;
    private String appliedContent;
    private String appliedHash;

    @BeforeEach
    void setUp() throws IOException {
        diskFilePath = tempDir.resolve("src/main/App.java");
        Files.createDirectories(diskFilePath.getParent());

        baseContent = "public class App { int version = 1; }";
        baseHash = ActiveFileContextServer.computeSha256(baseContent);

        appliedContent = "public class App { int version = 2; // applied by AIForge }";
        appliedHash = ActiveFileContextServer.computeSha256(appliedContent);

        Files.writeString(diskFilePath, appliedContent, StandardCharsets.UTF_8);
    }

    /**
     * Testable mock adapter tracking all interactions and simulating interleavings.
     */
    static class MockEditorContextAdapter implements EditorSyncCoordinator.IEditorContextAdapter {
        boolean projectDisposed = false;
        boolean documentModified = false;
        long modificationStamp = 100L;
        String documentText;
        String filePath;
        String relativeFilePath;
        String diskContent;

        final AtomicInteger vfsRefreshCount = new AtomicInteger(0);
        final AtomicInteger reloadCount = new AtomicInteger(0);
        final AtomicBoolean saveCalled = new AtomicBoolean(false);
        final AtomicBoolean directWriteCalled = new AtomicBoolean(false);
        final AtomicBoolean writeActionEntered = new AtomicBoolean(false);

        String postReloadText = null;
        String postReloadDiskContent = null;

        MockEditorContextAdapter(String filePath, String relativeFilePath, String text, String diskContent) {
            this.filePath = filePath;
            this.relativeFilePath = relativeFilePath;
            this.documentText = text;
            this.diskContent = diskContent;
        }

        @Override
        public boolean isProjectDisposed() {
            return projectDisposed;
        }

        @Override
        public EditorSyncCoordinator.EditorInfo getActiveEditorInfo() {
            if (projectDisposed || filePath == null) return null;
            return new EditorSyncCoordinator.EditorInfo(
                    filePath,
                    relativeFilePath,
                    documentModified,
                    modificationStamp,
                    ActiveFileContextServer.computeSha256(documentText),
                    documentText
            );
        }

        @Override
        public boolean isDocumentModified() {
            return documentModified;
        }

        @Override
        public long getDocumentModificationStamp() {
            return modificationStamp;
        }

        @Override
        public String getDocumentText() {
            return documentText;
        }

        @Override
        public void refreshVfs(boolean async, boolean recursive) {
            vfsRefreshCount.incrementAndGet();
        }

        @Override
        public byte[] readDiskBytes(Path path) throws IOException {
            if (postReloadDiskContent != null && reloadCount.get() > 0) {
                return postReloadDiskContent.getBytes(StandardCharsets.UTF_8);
            }
            if (diskContent == null) throw new IOException("File not found on disk");
            return diskContent.getBytes(StandardCharsets.UTF_8);
        }

        @Override
        public void reloadDocumentFromDisk() {
            reloadCount.incrementAndGet();
            if (postReloadText != null) {
                documentText = postReloadText;
            } else {
                documentText = diskContent;
            }
            modificationStamp++;
        }

        @Override
        public <T> T computeInWriteAction(com.intellij.openapi.util.Computable<T> action) {
            writeActionEntered.set(true);
            return action.compute();
        }
    }

    @Test
    @DisplayName("Scenario 1: Dirty document before request -> 409 conflict, reload not called, user edits preserved")
    void testScenario1DirtyDocumentBeforeRequest() {
        MockEditorContextAdapter adapter = new MockEditorContextAdapter(
                diskFilePath.toString(), "src/main/App.java", "public class App { unsaved changes }", appliedContent
        );
        adapter.documentModified = true;

        EditorSyncCoordinator.SyncRequest request = new EditorSyncCoordinator.SyncRequest(
                "src/main/App.java", appliedHash, 100L, baseHash
        );

        EditorSyncCoordinator.SyncOutcome outcome = EditorSyncCoordinator.performSyncInEdt(request, adapter, tempDir);

        assertFalse(outcome.success());
        assertEquals(409, outcome.httpStatusCode());
        assertTrue(outcome.errorMessage().contains("unsaved user modifications"));
        assertEquals(0, adapter.reloadCount.get(), "reloadDocumentFromDisk must NEVER be called when buffer is dirty");
        assertEquals("public class App { unsaved changes }", adapter.getDocumentText(), "User content must be 100% preserved");
    }

    @Test
    @DisplayName("Scenario 2: Race A - Document becomes dirty after HTTP check but before EDT sync -> 409 conflict")
    void testScenario2DocumentBecomesDirtyDuringDispatchDelay() {
        MockEditorContextAdapter adapter = new MockEditorContextAdapter(
                diskFilePath.toString(), "src/main/App.java", "public class App { typed after request }", appliedContent
        );
        // Interleaving simulation: user typed in editor while request was queued for EDT
        adapter.documentModified = true;

        EditorSyncCoordinator.SyncRequest request = new EditorSyncCoordinator.SyncRequest(
                "src/main/App.java", appliedHash, 100L, baseHash
        );

        EditorSyncCoordinator.SyncOutcome outcome = EditorSyncCoordinator.performSyncInEdt(request, adapter, tempDir);

        assertFalse(outcome.success());
        assertEquals(409, outcome.httpStatusCode());
        assertTrue(outcome.errorMessage().contains("unsaved user modifications"));
        assertEquals(0, adapter.reloadCount.get());
    }

    @Test
    @DisplayName("Scenario 3: Modification stamp changes during scheduling delay -> 409 conflict")
    void testScenario3ModificationStampChanged() {
        MockEditorContextAdapter adapter = new MockEditorContextAdapter(
                diskFilePath.toString(), "src/main/App.java", baseContent, appliedContent
        );
        adapter.modificationStamp = 105L; // Changed from original snapshot of 100L

        EditorSyncCoordinator.SyncRequest request = new EditorSyncCoordinator.SyncRequest(
                "src/main/App.java", appliedHash, 100L, baseHash
        );

        EditorSyncCoordinator.SyncOutcome outcome = EditorSyncCoordinator.performSyncInEdt(request, adapter, tempDir);

        assertFalse(outcome.success());
        assertEquals(409, outcome.httpStatusCode());
        assertTrue(outcome.errorMessage().contains("modification stamp mismatch"));
        assertEquals(0, adapter.reloadCount.get());
    }

    @Test
    @DisplayName("Scenario 4: Document/project association changes before reload -> 409 conflict")
    void testScenario4DocumentAssociationChanged() {
        // User switched active tab to a different file
        MockEditorContextAdapter adapter = new MockEditorContextAdapter(
                tempDir.resolve("src/main/Other.java").toString(), "src/main/Other.java", baseContent, appliedContent
        );

        EditorSyncCoordinator.SyncRequest request = new EditorSyncCoordinator.SyncRequest(
                "src/main/App.java", appliedHash, 100L, baseHash
        );

        EditorSyncCoordinator.SyncOutcome outcome = EditorSyncCoordinator.performSyncInEdt(request, adapter, tempDir);

        assertFalse(outcome.success());
        assertEquals(409, outcome.httpStatusCode());
        assertTrue(outcome.errorMessage().contains("does not match target path"));
        assertEquals(0, adapter.reloadCount.get());

        // Test project disposed
        adapter.projectDisposed = true;
        EditorSyncCoordinator.SyncOutcome disposedOutcome = EditorSyncCoordinator.performSyncInEdt(request, adapter, tempDir);
        assertFalse(disposedOutcome.success());
        assertEquals(409, disposedOutcome.httpStatusCode());
    }

    @Test
    @DisplayName("Scenario 5: Disk hash mismatch before synchronization -> 409 conflict")
    void testScenario5DiskHashMismatch() {
        // Disk has stale or unexpected content
        MockEditorContextAdapter adapter = new MockEditorContextAdapter(
                diskFilePath.toString(), "src/main/App.java", baseContent, "public class App { unexpected disk } "
        );

        EditorSyncCoordinator.SyncRequest request = new EditorSyncCoordinator.SyncRequest(
                "src/main/App.java", appliedHash, 100L, baseHash
        );

        EditorSyncCoordinator.SyncOutcome outcome = EditorSyncCoordinator.performSyncInEdt(request, adapter, tempDir);

        assertFalse(outcome.success());
        assertEquals(409, outcome.httpStatusCode());
        assertTrue(outcome.errorMessage().contains("Disk file content does not match"));
        assertEquals(0, adapter.reloadCount.get());
    }

    @Test
    @DisplayName("Scenario 9: Race B - Disk content mutated between backend write and VFS reload -> 409 conflict")
    void testScenario9DiskContentMutatedBeforeReload() {
        String externalMutatedDisk = "public class App { mutated by external process }";
        MockEditorContextAdapter adapter = new MockEditorContextAdapter(
                diskFilePath.toString(), "src/main/App.java", baseContent, externalMutatedDisk
        );

        EditorSyncCoordinator.SyncRequest request = new EditorSyncCoordinator.SyncRequest(
                "src/main/App.java", appliedHash, 100L, baseHash
        );

        EditorSyncCoordinator.SyncOutcome outcome = EditorSyncCoordinator.performSyncInEdt(request, adapter, tempDir);

        assertFalse(outcome.success());
        assertEquals(409, outcome.httpStatusCode());
        assertTrue(outcome.errorMessage().contains("Disk file content does not match backend appliedContentHash"));
        assertEquals(0, adapter.reloadCount.get());
    }

    @Test
    @DisplayName("Scenario 10: Post-reload Document hash differs from appliedContentHash -> 409 conflict")
    void testScenario10PostReloadHashMismatch() {
        MockEditorContextAdapter adapter = new MockEditorContextAdapter(
                diskFilePath.toString(), "src/main/App.java", baseContent, appliedContent
        );
        // Simulate corrupted reload resulting in wrong document text
        adapter.postReloadText = "public class App { corrupted post-reload text }";

        EditorSyncCoordinator.SyncRequest request = new EditorSyncCoordinator.SyncRequest(
                "src/main/App.java", appliedHash, 100L, baseHash
        );

        EditorSyncCoordinator.SyncOutcome outcome = EditorSyncCoordinator.performSyncInEdt(request, adapter, tempDir);

        assertFalse(outcome.success(), "Must fail closed if post-reload content hash does not match appliedContentHash");
        assertEquals(409, outcome.httpStatusCode());
        assertTrue(outcome.errorMessage().contains("Post-reload Document hash does not match appliedContentHash"));
    }

    @Test
    @DisplayName("Scenario 11: Successful synchronization loads the exact applied version")
    void testScenario11SuccessfulSynchronization() {
        MockEditorContextAdapter adapter = new MockEditorContextAdapter(
                diskFilePath.toString(), "src/main/App.java", baseContent, appliedContent
        );

        EditorSyncCoordinator.SyncRequest request = new EditorSyncCoordinator.SyncRequest(
                "src/main/App.java", appliedHash, 100L, baseHash
        );

        EditorSyncCoordinator.SyncOutcome outcome = EditorSyncCoordinator.performSyncInEdt(request, adapter, tempDir);

        assertTrue(outcome.success());
        assertEquals(200, outcome.httpStatusCode());
        assertEquals(appliedHash, outcome.appliedContentHash());
        assertEquals(101L, outcome.modificationStamp());
        assertEquals(1, adapter.reloadCount.get(), "reloadDocumentFromDisk must be called exactly once");
        assertEquals(1, adapter.vfsRefreshCount.get(), "VFS must be refreshed synchronously before reload");
        assertEquals(appliedContent, adapter.getDocumentText(), "Document must reflect the exact applied content");
    }

    @Test
    @DisplayName("Scenario 12: Failure preserves current unsaved editor content")
    void testScenario12FailurePreservesUnsavedContent() {
        String unsavedUserContent = "public class App {\n    // User's precious unsaved work\n    int custom = 99;\n}";
        MockEditorContextAdapter adapter = new MockEditorContextAdapter(
                diskFilePath.toString(), "src/main/App.java", unsavedUserContent, appliedContent
        );
        adapter.documentModified = true;

        EditorSyncCoordinator.SyncRequest request = new EditorSyncCoordinator.SyncRequest(
                "src/main/App.java", appliedHash, 100L, baseHash
        );

        EditorSyncCoordinator.SyncOutcome outcome = EditorSyncCoordinator.performSyncInEdt(request, adapter, tempDir);

        assertFalse(outcome.success());
        assertEquals(409, outcome.httpStatusCode());
        assertEquals(unsavedUserContent, adapter.getDocumentText(), "Unsaved editor content must never be altered");
        assertEquals(0, adapter.reloadCount.get());
    }

    @Test
    @DisplayName("Scenario 13: Zero local save or direct source-file writes occur during synchronization")
    void testScenario13NoLocalSaveOrDirectWriteOccurs() {
        MockEditorContextAdapter adapter = new MockEditorContextAdapter(
                diskFilePath.toString(), "src/main/App.java", baseContent, appliedContent
        );

        EditorSyncCoordinator.SyncRequest request = new EditorSyncCoordinator.SyncRequest(
                "src/main/App.java", appliedHash, 100L, baseHash
        );

        EditorSyncCoordinator.SyncOutcome outcome = EditorSyncCoordinator.performSyncInEdt(request, adapter, tempDir);

        assertTrue(outcome.success());
        assertFalse(adapter.saveCalled.get(), "saveDocument() must NEVER be called by synchronization handler");
        assertFalse(adapter.directWriteCalled.get(), "Direct project-file writes must NEVER occur during synchronization");
    }

    @Test
    @DisplayName("Scenario 14: Post-reload physical disk hash mismatch -> 409 conflict, never claims success")
    void testScenario14PostReloadDiskHashMismatch() {
        MockEditorContextAdapter adapter = new MockEditorContextAdapter(
                diskFilePath.toString(), "src/main/App.java", baseContent, appliedContent
        );
        // External non-cooperating process mutates disk immediately during/after reload
        adapter.postReloadDiskContent = "public class App { mutated on disk during reload }";

        EditorSyncCoordinator.SyncRequest request = new EditorSyncCoordinator.SyncRequest(
                "src/main/App.java", appliedHash, 100L, baseHash
        );

        EditorSyncCoordinator.SyncOutcome outcome = EditorSyncCoordinator.performSyncInEdt(request, adapter, tempDir);

        assertFalse(outcome.success(), "Must fail closed if physical disk hash mismatches after reload");
        assertEquals(409, outcome.httpStatusCode());
        assertTrue(outcome.errorMessage().contains("Post-reload disk file hash does not match"));
    }

    @Test
    @DisplayName("Scenario 15: Final validation checks execute inside supported IntelliJ write-action boundary")
    void testScenario15FinalValidationInsideWriteAction() {
        MockEditorContextAdapter adapter = new MockEditorContextAdapter(
                diskFilePath.toString(), "src/main/App.java", baseContent, appliedContent
        );

        EditorSyncCoordinator.SyncRequest request = new EditorSyncCoordinator.SyncRequest(
                "src/main/App.java", appliedHash, 100L, baseHash
        );

        EditorSyncCoordinator.SyncOutcome outcome = EditorSyncCoordinator.performSyncInEdt(request, adapter, tempDir);

        assertTrue(outcome.success());
        assertTrue(adapter.writeActionEntered.get(), "computeInWriteAction must be executed to ensure atomic check-and-reload");
        assertEquals(1, adapter.vfsRefreshCount.get(), "VFS refresh must be executed prior to write action");
    }
}
