package com.aiforge.backend.service;

import com.aiforge.backend.entity.Project;
import com.aiforge.backend.entity.Role;
import com.aiforge.backend.entity.User;
import com.aiforge.backend.repository.ProjectRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.InOrder;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.web.server.ResponseStatusException;

import java.io.IOException;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.TimeoutException;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * Unit Test Suite for GuardedProjectFileWriterService.
 *
 * Verifies non-transactional orchestration:
 * 1. Single-file sidecar acquisition and release.
 * 2. Multi-file sorted acquisition and reverse-order release.
 * 3. Duplicate paths acquired only once.
 * 4. Failure during partial acquisition releases already-acquired handles.
 * 5. Active outer Spring transaction is rejected before sidecar acquisition.
 * 6. Transactional executor is invoked only after sidecar locks are acquired.
 * 7. Executor failure still releases all sidecar locks.
 */
public class GuardedProjectFileWriterServiceTest {

    @TempDir
    Path tempDir;

    private ProjectFileSidecarLock sidecarLock;
    private PhysicalFileWriteTransactionExecutor executor;
    private ProjectRepository projectRepository;
    private GuardedProjectFileWriterService guardedWriterService;

    private User testUser;
    private Project testProject;
    private Long projectId = 100L;

    @BeforeEach
    void setUp() {
        sidecarLock = mock(ProjectFileSidecarLock.class);
        executor = mock(PhysicalFileWriteTransactionExecutor.class);
        projectRepository = mock(ProjectRepository.class);

        guardedWriterService = new GuardedProjectFileWriterService(
                sidecarLock,
                executor,
                projectRepository
        );

        testUser = new User(1L, "Alice Tester", "alice@example.com", "secret", Role.USER);
        testProject = new Project();
        testProject.setId(projectId);
        testProject.setUserEmail("alice@example.com");
        testProject.setProjectPath(tempDir.toString());

        when(projectRepository.findByIdAndUserEmail(eq(projectId), eq("alice@example.com")))
                .thenReturn(Optional.of(testProject));
    }

    @Test
    void testSingleFileSidecarAcquisitionAndRelease() throws Exception {
        ProjectFileSidecarLock.SidecarLockHandle mockHandle = mock(ProjectFileSidecarLock.SidecarLockHandle.class);
        when(sidecarLock.acquireLock(any(Path.class), eq("src/main.py"))).thenReturn(mockHandle);

        PhysicalFileWriteTransactionExecutor.BatchWriteResult batchResult =
                new PhysicalFileWriteTransactionExecutor.BatchWriteResult(true, List.of(
                        new PhysicalFileWriteTransactionExecutor.WriteResultItem(
                                "src/main.py",
                                PhysicalFileWriteTransactionExecutor.WriteAction.WRITE,
                                42,
                                10L,
                                Instant.now()
                        )
                ));
        when(executor.executeWriteInTransaction(any())).thenReturn(batchResult);

        GuardedProjectFileWriterService.SingleWriteRequest request = new GuardedProjectFileWriterService.SingleWriteRequest(
                testUser,
                projectId,
                null,
                null,
                GuardedProjectFileWriterService.FileWriteItem.ofInteractiveWrite("src/main.py", "print('hello')")
        );

        PhysicalFileWriteTransactionExecutor.WriteResultItem result = guardedWriterService.executeWrite(request);

        assertNotNull(result);
        assertEquals("src/main.py", result.canonicalPath());
        assertEquals(42, result.bytesWritten());

        verify(sidecarLock).acquireLock(eq(tempDir.toRealPath()), eq("src/main.py"));
        verify(mockHandle).close();
    }

    @Test
    void testMultiFileSortedAcquisitionAndReverseOrderRelease() throws Exception {
        List<String> closeOrder = new ArrayList<>();

        ProjectFileSidecarLock.SidecarLockHandle handleA = mock(ProjectFileSidecarLock.SidecarLockHandle.class);
        doAnswer(inv -> {
            closeOrder.add("a.txt");
            return null;
        }).when(handleA).close();

        ProjectFileSidecarLock.SidecarLockHandle handleB = mock(ProjectFileSidecarLock.SidecarLockHandle.class);
        doAnswer(inv -> {
            closeOrder.add("b.txt");
            return null;
        }).when(handleB).close();

        ProjectFileSidecarLock.MultiSidecarLockHandle multiHandle =
                new ProjectFileSidecarLock.MultiSidecarLockHandle(List.of(handleA, handleB));

        when(sidecarLock.acquireMultiLocks(any(Path.class), anyList(), any(Duration.class)))
                .thenReturn(multiHandle);

        when(executor.executeWriteInTransaction(any())).thenReturn(
                new PhysicalFileWriteTransactionExecutor.BatchWriteResult(true, List.of())
        );

        // Pass in reverse order: b.txt then a.txt
        GuardedProjectFileWriterService.BatchWriteRequest request = new GuardedProjectFileWriterService.BatchWriteRequest(
                testUser,
                projectId,
                null,
                null,
                List.of(
                        GuardedProjectFileWriterService.FileWriteItem.ofInteractiveWrite("b.txt", "contentB"),
                        GuardedProjectFileWriterService.FileWriteItem.ofInteractiveWrite("a.txt", "contentA")
                )
        );

        guardedWriterService.executeBatchWrite(request);

        // Verify acquisition was called with sorted list: [a.txt, b.txt]
        verify(sidecarLock).acquireMultiLocks(eq(tempDir.toRealPath()), eq(List.of("a.txt", "b.txt")), any(Duration.class));

        // Verify reverse-order release occurred on handles: b.txt then a.txt
        assertEquals(List.of("b.txt", "a.txt"), closeOrder);
    }

    @Test
    void testDuplicatePathsAcquiredOnlyOnce() throws Exception {
        ProjectFileSidecarLock.MultiSidecarLockHandle multiHandle =
                new ProjectFileSidecarLock.MultiSidecarLockHandle(List.of());

        when(sidecarLock.acquireMultiLocks(any(Path.class), anyList(), any(Duration.class)))
                .thenReturn(multiHandle);

        when(executor.executeWriteInTransaction(any())).thenReturn(
                new PhysicalFileWriteTransactionExecutor.BatchWriteResult(true, List.of())
        );

        // Pass duplicates and relative forms of the same path
        GuardedProjectFileWriterService.BatchWriteRequest request = new GuardedProjectFileWriterService.BatchWriteRequest(
                testUser,
                projectId,
                null,
                null,
                List.of(
                        GuardedProjectFileWriterService.FileWriteItem.ofInteractiveWrite("file.txt", "first"),
                        GuardedProjectFileWriterService.FileWriteItem.ofInteractiveWrite("./file.txt", "second")
                )
        );

        guardedWriterService.executeBatchWrite(request);

        // Only single deduplicated path ["file.txt"] must be passed to sidecar acquisition
        verify(sidecarLock).acquireMultiLocks(eq(tempDir.toRealPath()), eq(List.of("file.txt")), any(Duration.class));
    }

    @Test
    void testFailureDuringPartialAcquisitionReleasesAlreadyAcquiredHandles() throws Exception {
        // Use real ProjectFileSidecarLock with real files
        ProjectFileSidecarLock realSidecarLock = new ProjectFileSidecarLock();

        // Lock a file in a separate thread so acquireMultiLocks times out on it
        Path blockedFile = tempDir.resolve("blocked.txt");
        java.nio.file.Files.writeString(blockedFile, "blocked");
        Path lockFile = ProjectFileSidecarLock.resolveLockFilePath(tempDir, "blocked.txt");

        java.nio.channels.FileChannel channel = java.nio.channels.FileChannel.open(
                lockFile,
                java.nio.file.StandardOpenOption.CREATE,
                java.nio.file.StandardOpenOption.WRITE
        );
        java.nio.channels.FileLock externalLock = channel.lock(0L, 1L, false);

        try {
            // Attempt to acquire batch with "free.txt" (sorts first) and "blocked.txt" (sorts second)
            assertThrows(TimeoutException.class, () ->
                    realSidecarLock.acquireMultiLocks(tempDir, List.of("free.txt", "blocked.txt"), Duration.ofMillis(300))
            );

            // After failure rollback, "free.txt" sidecar lock must be completely released and re-acquirable
            ProjectFileSidecarLock.SidecarLockHandle freeHandle =
                    realSidecarLock.acquireLock(tempDir, "free.txt", Duration.ofSeconds(1));
            assertNotNull(freeHandle);
            assertTrue(freeHandle.isValid());
            freeHandle.close();
        } finally {
            externalLock.release();
            channel.close();
        }
    }

    @Test
    void testActiveOuterSpringTransactionRejectedBeforeSidecarAcquisition() {
        TransactionSynchronizationManager.setActualTransactionActive(true);
        try {
            GuardedProjectFileWriterService.SingleWriteRequest singleReq = new GuardedProjectFileWriterService.SingleWriteRequest(
                    testUser,
                    projectId,
                    null,
                    null,
                    GuardedProjectFileWriterService.FileWriteItem.ofInteractiveWrite("test.txt", "content")
            );

            IllegalStateException ex = assertThrows(IllegalStateException.class, () ->
                    guardedWriterService.executeWrite(singleReq)
            );
            assertTrue(ex.getMessage().contains("Cannot acquire OS sidecar locks while a database transaction is active"));

            GuardedProjectFileWriterService.BatchWriteRequest batchReq = new GuardedProjectFileWriterService.BatchWriteRequest(
                    testUser,
                    projectId,
                    null,
                    null,
                    List.of(GuardedProjectFileWriterService.FileWriteItem.ofInteractiveWrite("test.txt", "content"))
            );

            IllegalStateException batchEx = assertThrows(IllegalStateException.class, () ->
                    guardedWriterService.executeBatchWrite(batchReq)
            );
            assertTrue(batchEx.getMessage().contains("Cannot acquire OS sidecar locks while a database transaction is active"));

            // Verify sidecar lock manager was NEVER touched
            verifyNoInteractions(sidecarLock);
            verifyNoInteractions(executor);
        } finally {
            TransactionSynchronizationManager.setActualTransactionActive(false);
        }
    }

    @Test
    void testTransactionalExecutorInvokedOnlyAfterSidecarLocksAcquired() throws Exception {
        ProjectFileSidecarLock.SidecarLockHandle mockHandle = mock(ProjectFileSidecarLock.SidecarLockHandle.class);
        when(sidecarLock.acquireLock(any(Path.class), anyString())).thenReturn(mockHandle);

        PhysicalFileWriteTransactionExecutor.BatchWriteResult batchResult =
                new PhysicalFileWriteTransactionExecutor.BatchWriteResult(true, List.of(
                        new PhysicalFileWriteTransactionExecutor.WriteResultItem(
                                "ordered.txt",
                                PhysicalFileWriteTransactionExecutor.WriteAction.WRITE,
                                10,
                                1L,
                                Instant.now()
                        )
                ));
        when(executor.executeWriteInTransaction(any())).thenReturn(batchResult);

        GuardedProjectFileWriterService.SingleWriteRequest request = new GuardedProjectFileWriterService.SingleWriteRequest(
                testUser,
                projectId,
                null,
                null,
                GuardedProjectFileWriterService.FileWriteItem.ofInteractiveWrite("ordered.txt", "data")
        );

        guardedWriterService.executeWrite(request);

        InOrder inOrder = inOrder(sidecarLock, executor, mockHandle);
        inOrder.verify(sidecarLock).acquireLock(eq(tempDir.toRealPath()), eq("ordered.txt"));
        inOrder.verify(executor).executeWriteInTransaction(any());
        inOrder.verify(mockHandle).close();
    }

    @Test
    void testExecutorFailureStillReleasesAllSidecarLocks() throws Exception {
        ProjectFileSidecarLock.SidecarLockHandle mockHandle = mock(ProjectFileSidecarLock.SidecarLockHandle.class);
        when(sidecarLock.acquireLock(any(Path.class), anyString())).thenReturn(mockHandle);

        when(executor.executeWriteInTransaction(any())).thenThrow(new RuntimeException("Database deadlock / rollback"));

        GuardedProjectFileWriterService.SingleWriteRequest request = new GuardedProjectFileWriterService.SingleWriteRequest(
                testUser,
                projectId,
                null,
                null,
                GuardedProjectFileWriterService.FileWriteItem.ofInteractiveWrite("crash.txt", "data")
        );

        RuntimeException ex = assertThrows(RuntimeException.class, () ->
                guardedWriterService.executeWrite(request)
        );
        assertEquals("Database deadlock / rollback", ex.getMessage());

        // Crucial verification: sidecar lock was closed despite executor failure
        verify(mockHandle).close();
    }

    @Test
    void testInteractiveDurableWritePropagatesBackupPolicyUnderSidecarLock() throws Exception {
        ProjectFileSidecarLock.SidecarLockHandle mockHandle = mock(ProjectFileSidecarLock.SidecarLockHandle.class);
        when(sidecarLock.acquireLock(any(Path.class), eq("src/app.java"))).thenReturn(mockHandle);

        PhysicalFileWriteTransactionExecutor.BatchWriteResult batchResult =
                new PhysicalFileWriteTransactionExecutor.BatchWriteResult(true, List.of(
                        new PhysicalFileWriteTransactionExecutor.WriteResultItem(
                                "src/app.java",
                                PhysicalFileWriteTransactionExecutor.WriteAction.WRITE,
                                50,
                                11L,
                                Instant.now(),
                                "20261121-123456-789-uuid__src__app.java.bak"
                        )
                ));

        when(executor.executeWriteInTransaction(any())).thenAnswer(inv -> {
            PhysicalFileWriteTransactionExecutor.PhysicalWriteSpec spec = inv.getArgument(0);
            assertEquals(1, spec.items().size());
            assertEquals(PhysicalFileWriteTransactionExecutor.BackupPolicy.DURABLE, spec.items().get(0).backupPolicy());
            return batchResult;
        });

        GuardedProjectFileWriterService.SingleWriteRequest request = new GuardedProjectFileWriterService.SingleWriteRequest(
                testUser,
                projectId,
                null,
                null,
                GuardedProjectFileWriterService.FileWriteItem.ofInteractiveDurableWrite("src/app.java", "class App {}")
        );

        PhysicalFileWriteTransactionExecutor.WriteResultItem result = guardedWriterService.executeWrite(request);

        assertNotNull(result);
        assertEquals("src/app.java", result.canonicalPath());
        assertEquals("20261121-123456-789-uuid__src__app.java.bak", result.backupId());

        InOrder inOrder = inOrder(sidecarLock, executor, mockHandle);
        inOrder.verify(sidecarLock).acquireLock(eq(tempDir.toRealPath()), eq("src/app.java"));
        inOrder.verify(executor).executeWriteInTransaction(any());
        inOrder.verify(mockHandle).close();
    }

    @Test
    void testExecuteWriteWithGuardedInteractiveUpdatePassesDurableAndPreserveSecrets() throws Exception {
        ProjectFileSidecarLock.SidecarLockHandle mockHandle = mock(ProjectFileSidecarLock.SidecarLockHandle.class);
        when(sidecarLock.acquireLock(any(Path.class), eq("src/service.java"))).thenReturn(mockHandle);

        PhysicalFileWriteTransactionExecutor.BatchWriteResult batchResult =
                new PhysicalFileWriteTransactionExecutor.BatchWriteResult(true, List.of(
                        new PhysicalFileWriteTransactionExecutor.WriteResultItem(
                                "src/service.java",
                                PhysicalFileWriteTransactionExecutor.WriteAction.WRITE,
                                120,
                                5L,
                                Instant.now(),
                                "backup_20261121_123456_789_abcdef12.bak"
                        )
                ));

        when(executor.executeWriteInTransaction(any())).thenAnswer(inv -> {
            PhysicalFileWriteTransactionExecutor.PhysicalWriteSpec spec = inv.getArgument(0);
            assertEquals(1, spec.items().size());
            assertEquals(PhysicalFileWriteTransactionExecutor.BackupPolicy.DURABLE, spec.items().get(0).backupPolicy());
            assertEquals(PhysicalFileWriteTransactionExecutor.ContentPolicy.PRESERVE_EXISTING_SECRETS, spec.items().get(0).contentPolicy());
            return batchResult;
        });

        GuardedProjectFileWriterService.SingleWriteRequest request = new GuardedProjectFileWriterService.SingleWriteRequest(
                testUser,
                projectId,
                null,
                null,
                GuardedProjectFileWriterService.FileWriteItem.ofInteractiveGuardedUpdate("src/service.java", "class Service {}")
        );

        PhysicalFileWriteTransactionExecutor.WriteResultItem result = guardedWriterService.executeWrite(request);

        assertNotNull(result);
        assertEquals("src/service.java", result.canonicalPath());
        assertEquals("backup_20261121_123456_789_abcdef12.bak", result.backupId());

        InOrder inOrder = inOrder(sidecarLock, executor, mockHandle);
        inOrder.verify(sidecarLock).acquireLock(eq(tempDir.toRealPath()), eq("src/service.java"));
        inOrder.verify(executor).executeWriteInTransaction(any());
        inOrder.verify(mockHandle).close();
    }

    @Test
    void testExecuteWriteWithInteractiveRestoreBackup() throws Exception {
        ProjectFileSidecarLock.SidecarLockHandle mockHandle = mock(ProjectFileSidecarLock.SidecarLockHandle.class);
        when(sidecarLock.acquireLock(any(Path.class), eq("src/service.java"))).thenReturn(mockHandle);

        PhysicalFileWriteTransactionExecutor.BatchWriteResult batchResult =
                new PhysicalFileWriteTransactionExecutor.BatchWriteResult(true, List.of(
                        new PhysicalFileWriteTransactionExecutor.WriteResultItem(
                                "src/service.java",
                                PhysicalFileWriteTransactionExecutor.WriteAction.RESTORE_BACKUP,
                                95,
                                6L,
                                Instant.now(),
                                "recovery_20261121_999__src__service.java.bak"
                        )
                ));

        String backupToRestore = "20261121-120000-001-uuid__src__service.java.bak";
        String expectedCurrentHash = "a".repeat(64);

        when(executor.executeWriteInTransaction(any())).thenAnswer(inv -> {
            PhysicalFileWriteTransactionExecutor.PhysicalWriteSpec spec = inv.getArgument(0);
            assertEquals(1, spec.items().size());
            PhysicalFileWriteTransactionExecutor.CanonicalFileWriteItem item = spec.items().get(0);
            assertEquals(PhysicalFileWriteTransactionExecutor.WriteAction.RESTORE_BACKUP, item.action());
            assertEquals("src/service.java", item.canonicalPath());
            assertEquals(backupToRestore, item.backupId());
            assertEquals(expectedCurrentHash, item.expectedCurrentHash());
            assertEquals(PhysicalFileWriteTransactionExecutor.BackupPolicy.DURABLE, item.backupPolicy());
            assertEquals(PhysicalFileWriteTransactionExecutor.ContentPolicy.RAW, item.contentPolicy());
            return batchResult;
        });

        GuardedProjectFileWriterService.SingleWriteRequest request = new GuardedProjectFileWriterService.SingleWriteRequest(
                testUser,
                projectId,
                null,
                null,
                GuardedProjectFileWriterService.FileWriteItem.ofInteractiveRestoreBackup("src/service.java", backupToRestore, expectedCurrentHash)
        );

        PhysicalFileWriteTransactionExecutor.WriteResultItem result = guardedWriterService.executeWrite(request);

        assertNotNull(result);
        assertEquals("src/service.java", result.canonicalPath());
        assertEquals("recovery_20261121_999__src__service.java.bak", result.backupId());

        InOrder inOrder = inOrder(sidecarLock, executor, mockHandle);
        inOrder.verify(sidecarLock).acquireLock(eq(tempDir.toRealPath()), eq("src/service.java"));
        inOrder.verify(executor).executeWriteInTransaction(any());
        inOrder.verify(mockHandle).close();
    }
}
