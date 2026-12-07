package com.aiforge.backend.service;

import com.aiforge.backend.entity.AgentTask;
import com.aiforge.backend.entity.Project;
import com.aiforge.backend.entity.ProjectFileLease;
import com.aiforge.backend.entity.Role;
import com.aiforge.backend.entity.User;
import com.aiforge.backend.repository.AgentTaskRepository;
import com.aiforge.backend.repository.ProjectFileLeaseRepository;
import com.aiforge.backend.repository.ProjectRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * Unit Test Suite for PhysicalFileWriteTransactionExecutor.
 *
 * Verifies transactional branch execution and security invariants:
 * 1. Interactive write without task identity.
 * 2. Interactive rejection on active HELD file lease.
 * 3. Interactive write on RELEASED/expired lease advances fencing token.
 * 4. Autonomous write requires running task and exact token.
 * 5. Wrong task, worker, project, user or token is rejected.
 * 6. Expired task/file lease is rejected.
 * 7. Missing autonomous lease is rejected.
 * 8. All batch file leases validate before physical mutation.
 * 9. Blocked directory validation (.idea, .vscode, node_modules, target, build, dist, .aiforge_backup).
 * 10. Unsupported file extension rejection (.txt, .py, .exe, no extension).
 * 11. Trusted project root validation (matching, mismatched, null, outside root).
 * 12. Rollback failure surfacing with suppressed exceptions.
 */
public class PhysicalFileWriteTransactionExecutorTest {

    @TempDir
    Path tempDir;

    @TempDir
    Path foreignDir;

    private ProjectFileLeaseRepository leaseRepository;
    private AgentTaskRepository taskRepository;
    private ProjectRepository projectRepository;
    private ProjectFileLeaseService leaseService;
    private SecretProtectionService secretProtectionService;
    private PhysicalFileWriteTransactionExecutor executor;

    private User testUser;
    private Project testProject;
    private Long projectId = 200L;
    private Instant now;

    @BeforeEach
    void setUp() throws IOException {
        leaseRepository = mock(ProjectFileLeaseRepository.class);
        taskRepository = mock(AgentTaskRepository.class);
        projectRepository = mock(ProjectRepository.class);
        leaseService = mock(ProjectFileLeaseService.class);
        secretProtectionService = mock(SecretProtectionService.class);

        executor = new PhysicalFileWriteTransactionExecutor(
                leaseRepository,
                taskRepository,
                projectRepository,
                leaseService,
                secretProtectionService
        );

        testUser = new User(10L, "Bob Dev", "bob@example.com", "pass", Role.USER);
        testProject = new Project();
        testProject.setId(projectId);
        testProject.setUserEmail("bob@example.com");
        testProject.setProjectPath(tempDir.toString());

        now = Instant.parse("2026-11-21T14:30:00Z");
        when(leaseService.getCurrentTime()).thenReturn(now);
        when(projectRepository.findByIdAndUserEmail(eq(projectId), eq("bob@example.com")))
                .thenReturn(Optional.of(testProject));
        when(secretProtectionService.isFileAllowed(any())).thenReturn(true);
    }

    @Test
    void testInteractiveWriteWithoutTaskIdentity() throws Exception {
        Path targetFile = tempDir.resolve("interactive.java");
        Files.writeString(targetFile, "old content");

        ProjectFileLease lease = new ProjectFileLease();
        lease.setProject(testProject);
        lease.setCanonicalRelativePath("interactive.java");
        lease.setState(ProjectFileLease.STATE_RELEASED);
        lease.setFencingToken(5L);

        when(leaseRepository.findByProjectIdAndCanonicalPathForUpdate(projectId, "interactive.java"))
                .thenReturn(Optional.of(lease));

        PhysicalFileWriteTransactionExecutor.PhysicalWriteSpec spec =
                new PhysicalFileWriteTransactionExecutor.PhysicalWriteSpec(
                        testUser,
                        projectId,
                        tempDir,
                        null,
                        null,
                        List.of(new PhysicalFileWriteTransactionExecutor.CanonicalFileWriteItem(
                                "interactive.java",
                                PhysicalFileWriteTransactionExecutor.WriteAction.WRITE,
                                "new content".getBytes(),
                                null
                        ))
                );

        PhysicalFileWriteTransactionExecutor.BatchWriteResult result = executor.executeWriteInTransaction(spec);

        assertTrue(result.success());
        assertEquals(1, result.writtenFiles().size());
        assertEquals(6L, result.writtenFiles().get(0).resultingFencingToken());
        assertEquals("new content", Files.readString(targetFile));

        verify(leaseRepository).insertEmptyRowIfMissing(projectId, "interactive.java");
        assertEquals(6L, lease.getFencingToken());
        assertEquals(ProjectFileLease.STATE_RELEASED, lease.getState());
    }

    @Test
    void testInteractiveRejectionOnActiveHeldFileLease() throws Exception {
        Path targetFile = tempDir.resolve("held.java");
        Files.writeString(targetFile, "active file");

        ProjectFileLease heldLease = new ProjectFileLease();
        heldLease.setProject(testProject);
        heldLease.setCanonicalRelativePath("held.java");
        heldLease.setState(ProjectFileLease.STATE_HELD);
        heldLease.setTaskId("task-auto-99");
        heldLease.setWorkerId("worker-1");
        heldLease.setLeaseExpiresAt(now.plusSeconds(300));
        heldLease.setFencingToken(3L);

        when(leaseRepository.findByProjectIdAndCanonicalPathForUpdate(projectId, "held.java"))
                .thenReturn(Optional.of(heldLease));

        PhysicalFileWriteTransactionExecutor.PhysicalWriteSpec spec =
                new PhysicalFileWriteTransactionExecutor.PhysicalWriteSpec(
                        testUser,
                        projectId,
                        tempDir,
                        null,
                        null,
                        List.of(new PhysicalFileWriteTransactionExecutor.CanonicalFileWriteItem(
                                "held.java",
                                PhysicalFileWriteTransactionExecutor.WriteAction.WRITE,
                                "overwrite".getBytes(),
                                null
                        ))
                );

        ResponseStatusException ex = assertThrows(ResponseStatusException.class, () ->
                executor.executeWriteInTransaction(spec)
        );
        assertEquals(HttpStatus.CONFLICT, ex.getStatusCode());
        assertTrue(ex.getReason().contains("currently leased by autonomous task"));
        assertEquals("active file", Files.readString(targetFile)); // Disk untouched
    }

    @Test
    void testInteractiveWriteOnExpiredLeaseAdvancesFencingToken() throws Exception {
        Path targetFile = tempDir.resolve("expired.java");
        Files.writeString(targetFile, "original");

        ProjectFileLease expiredLease = new ProjectFileLease();
        expiredLease.setProject(testProject);
        expiredLease.setCanonicalRelativePath("expired.java");
        expiredLease.setState(ProjectFileLease.STATE_HELD);
        expiredLease.setTaskId("task-old");
        expiredLease.setWorkerId("worker-old");
        expiredLease.setLeaseExpiresAt(now.minusSeconds(10)); // EXPIRED
        expiredLease.setFencingToken(12L);

        when(leaseRepository.findByProjectIdAndCanonicalPathForUpdate(projectId, "expired.java"))
                .thenReturn(Optional.of(expiredLease));

        PhysicalFileWriteTransactionExecutor.PhysicalWriteSpec spec =
                new PhysicalFileWriteTransactionExecutor.PhysicalWriteSpec(
                        testUser,
                        projectId,
                        tempDir,
                        null,
                        null,
                        List.of(new PhysicalFileWriteTransactionExecutor.CanonicalFileWriteItem(
                                "expired.java",
                                PhysicalFileWriteTransactionExecutor.WriteAction.WRITE,
                                "updated".getBytes(),
                                null
                        ))
                );

        PhysicalFileWriteTransactionExecutor.BatchWriteResult result = executor.executeWriteInTransaction(spec);

        assertTrue(result.success());
        assertEquals(13L, expiredLease.getFencingToken());
        assertEquals(ProjectFileLease.STATE_RELEASED, expiredLease.getState());
        assertEquals("", expiredLease.getTaskId());
        assertEquals("updated", Files.readString(targetFile));
    }

    @Test
    void testAutonomousWriteRequiresRunningTaskAndExactToken() throws Exception {
        Path targetFile = tempDir.resolve("auto.java");
        Files.writeString(targetFile, "v1");

        AgentTask task = new AgentTask();
        task.setTaskId("task-10");
        task.setUser(testUser);
        task.setProject(testProject);
        task.setStatus("running");
        task.setWorkerId("worker-x");
        task.setLeaseExpiresAt(now.plusSeconds(120));

        when(taskRepository.findByTaskIdAndUser_IdAndProject_IdForUpdate("task-10", testUser.getId(), projectId))
                .thenReturn(Optional.of(task));

        ProjectFileLease lease = new ProjectFileLease();
        lease.setProject(testProject);
        lease.setCanonicalRelativePath("auto.java");
        lease.setState(ProjectFileLease.STATE_HELD);
        lease.setTaskId("task-10");
        lease.setWorkerId("worker-x");
        lease.setFencingToken(77L);
        lease.setLeaseExpiresAt(now.plusSeconds(60));

        when(leaseRepository.findByProjectIdAndCanonicalPathForUpdate(projectId, "auto.java"))
                .thenReturn(Optional.of(lease));

        PhysicalFileWriteTransactionExecutor.PhysicalWriteSpec spec =
                new PhysicalFileWriteTransactionExecutor.PhysicalWriteSpec(
                        testUser,
                        projectId,
                        tempDir,
                        "task-10",
                        "worker-x",
                        List.of(new PhysicalFileWriteTransactionExecutor.CanonicalFileWriteItem(
                                "auto.java",
                                PhysicalFileWriteTransactionExecutor.WriteAction.WRITE,
                                "v2".getBytes(),
                                77L
                        ))
                );

        PhysicalFileWriteTransactionExecutor.BatchWriteResult result = executor.executeWriteInTransaction(spec);

        assertTrue(result.success());
        assertEquals(77L, result.writtenFiles().get(0).resultingFencingToken());
        assertEquals("v2", Files.readString(targetFile));
    }

    @Test
    void testWrongTaskWorkerProjectUserOrTokenIsRejected() throws Exception {
        AgentTask task = new AgentTask();
        task.setTaskId("task-10");
        task.setUser(testUser);
        task.setProject(testProject);
        task.setStatus("running");
        task.setWorkerId("worker-x");
        task.setLeaseExpiresAt(now.plusSeconds(120));

        when(taskRepository.findByTaskIdAndUser_IdAndProject_IdForUpdate("task-10", testUser.getId(), projectId))
                .thenReturn(Optional.of(task));

        ProjectFileLease lease = new ProjectFileLease();
        lease.setProject(testProject);
        lease.setCanonicalRelativePath("auto.java");
        lease.setState(ProjectFileLease.STATE_HELD);
        lease.setTaskId("task-10");
        lease.setWorkerId("worker-x");
        lease.setFencingToken(77L);
        lease.setLeaseExpiresAt(now.plusSeconds(60));

        when(leaseRepository.findByProjectIdAndCanonicalPathForUpdate(projectId, "auto.java"))
                .thenReturn(Optional.of(lease));

        // 1. Wrong worker
        PhysicalFileWriteTransactionExecutor.PhysicalWriteSpec wrongWorkerSpec =
                new PhysicalFileWriteTransactionExecutor.PhysicalWriteSpec(
                        testUser,
                        projectId,
                        tempDir,
                        "task-10",
                        "wrong-worker",
                        List.of(new PhysicalFileWriteTransactionExecutor.CanonicalFileWriteItem("auto.java", PhysicalFileWriteTransactionExecutor.WriteAction.WRITE, "content".getBytes(), 77L))
                );
        ResponseStatusException ex1 = assertThrows(ResponseStatusException.class, () ->
                executor.executeWriteInTransaction(wrongWorkerSpec)
        );
        assertEquals(HttpStatus.FORBIDDEN, ex1.getStatusCode());

        // 2. Task not running (e.g. paused)
        task.setStatus("paused");
        PhysicalFileWriteTransactionExecutor.PhysicalWriteSpec pausedSpec =
                new PhysicalFileWriteTransactionExecutor.PhysicalWriteSpec(
                        testUser,
                        projectId,
                        tempDir,
                        "task-10",
                        "worker-x",
                        List.of(new PhysicalFileWriteTransactionExecutor.CanonicalFileWriteItem("auto.java", PhysicalFileWriteTransactionExecutor.WriteAction.WRITE, "content".getBytes(), 77L))
                );
        ResponseStatusException ex2 = assertThrows(ResponseStatusException.class, () ->
                executor.executeWriteInTransaction(pausedSpec)
        );
        assertEquals(HttpStatus.FORBIDDEN, ex2.getStatusCode());
        task.setStatus("running");

        // 3. Stale / wrong fencing token (expected 77, passed 76)
        PhysicalFileWriteTransactionExecutor.PhysicalWriteSpec wrongTokenSpec =
                new PhysicalFileWriteTransactionExecutor.PhysicalWriteSpec(
                        testUser,
                        projectId,
                        tempDir,
                        "task-10",
                        "worker-x",
                        List.of(new PhysicalFileWriteTransactionExecutor.CanonicalFileWriteItem("auto.java", PhysicalFileWriteTransactionExecutor.WriteAction.WRITE, "content".getBytes(), 76L))
                );
        ResponseStatusException ex3 = assertThrows(ResponseStatusException.class, () ->
                executor.executeWriteInTransaction(wrongTokenSpec)
        );
        assertEquals(HttpStatus.FORBIDDEN, ex3.getStatusCode());
        assertTrue(ex3.getReason().contains("fencing token"));
    }

    @Test
    void testExpiredTaskOrFileLeaseIsRejected() throws Exception {
        AgentTask task = new AgentTask();
        task.setTaskId("task-10");
        task.setUser(testUser);
        task.setProject(testProject);
        task.setStatus("running");
        task.setWorkerId("worker-x");
        task.setLeaseExpiresAt(now.minusSeconds(1)); // TASK EXPIRED

        when(taskRepository.findByTaskIdAndUser_IdAndProject_IdForUpdate("task-10", testUser.getId(), projectId))
                .thenReturn(Optional.of(task));

        PhysicalFileWriteTransactionExecutor.PhysicalWriteSpec spec =
                new PhysicalFileWriteTransactionExecutor.PhysicalWriteSpec(
                        testUser,
                        projectId,
                        tempDir,
                        "task-10",
                        "worker-x",
                        List.of(new PhysicalFileWriteTransactionExecutor.CanonicalFileWriteItem("auto.java", PhysicalFileWriteTransactionExecutor.WriteAction.WRITE, "content".getBytes(), 1L))
                );

        ResponseStatusException exTask = assertThrows(ResponseStatusException.class, () ->
                executor.executeWriteInTransaction(spec)
        );
        assertEquals(HttpStatus.FORBIDDEN, exTask.getStatusCode());

        // File lease expired
        task.setLeaseExpiresAt(now.plusSeconds(300));
        ProjectFileLease lease = new ProjectFileLease();
        lease.setProject(testProject);
        lease.setCanonicalRelativePath("auto.java");
        lease.setState(ProjectFileLease.STATE_HELD);
        lease.setTaskId("task-10");
        lease.setWorkerId("worker-x");
        lease.setFencingToken(1L);
        lease.setLeaseExpiresAt(now.minusSeconds(5)); // FILE LEASE EXPIRED

        when(leaseRepository.findByProjectIdAndCanonicalPathForUpdate(projectId, "auto.java"))
                .thenReturn(Optional.of(lease));

        ResponseStatusException exFile = assertThrows(ResponseStatusException.class, () ->
                executor.executeWriteInTransaction(spec)
        );
        assertEquals(HttpStatus.FORBIDDEN, exFile.getStatusCode());
    }

    @Test
    void testMissingAutonomousLeaseIsRejected() {
        AgentTask task = new AgentTask();
        task.setTaskId("task-10");
        task.setUser(testUser);
        task.setProject(testProject);
        task.setStatus("running");
        task.setWorkerId("worker-x");
        task.setLeaseExpiresAt(now.plusSeconds(120));

        when(taskRepository.findByTaskIdAndUser_IdAndProject_IdForUpdate("task-10", testUser.getId(), projectId))
                .thenReturn(Optional.of(task));

        when(leaseRepository.findByProjectIdAndCanonicalPathForUpdate(projectId, "Missing.java"))
                .thenReturn(Optional.empty()); // Missing lease!

        PhysicalFileWriteTransactionExecutor.PhysicalWriteSpec spec =
                new PhysicalFileWriteTransactionExecutor.PhysicalWriteSpec(
                        testUser,
                        projectId,
                        tempDir,
                        "task-10",
                        "worker-x",
                        List.of(new PhysicalFileWriteTransactionExecutor.CanonicalFileWriteItem("Missing.java", PhysicalFileWriteTransactionExecutor.WriteAction.CREATE, "data".getBytes(), 1L))
                );

        ResponseStatusException ex = assertThrows(ResponseStatusException.class, () ->
                executor.executeWriteInTransaction(spec)
        );
        assertEquals(HttpStatus.FORBIDDEN, ex.getStatusCode());
        assertTrue(ex.getReason().contains("Missing autonomous file lease"));

        verify(leaseRepository, never()).insertEmptyRowIfMissing(any(), any());
    }

    @Test
    void testAllBatchFileLeasesValidateBeforePhysicalMutation() throws Exception {
        Path fileA = tempDir.resolve("FileA.java");
        Files.writeString(fileA, "initialA");

        Path fileB = tempDir.resolve("FileB.java");
        Files.writeString(fileB, "initialB");

        AgentTask task = new AgentTask();
        task.setTaskId("task-batch");
        task.setUser(testUser);
        task.setProject(testProject);
        task.setStatus("running");
        task.setWorkerId("worker-b");
        task.setLeaseExpiresAt(now.plusSeconds(300));

        when(taskRepository.findByTaskIdAndUser_IdAndProject_IdForUpdate("task-batch", testUser.getId(), projectId))
                .thenReturn(Optional.of(task));

        // Lease A is valid
        ProjectFileLease leaseA = new ProjectFileLease();
        leaseA.setProject(testProject);
        leaseA.setCanonicalRelativePath("filea.java");
        leaseA.setState(ProjectFileLease.STATE_HELD);
        leaseA.setTaskId("task-batch");
        leaseA.setWorkerId("worker-b");
        leaseA.setFencingToken(10L);
        leaseA.setLeaseExpiresAt(now.plusSeconds(300));
        when(leaseRepository.findByProjectIdAndCanonicalPathForUpdate(projectId, "filea.java"))
                .thenReturn(Optional.of(leaseA));

        // Lease B has mismatched token
        ProjectFileLease leaseB = new ProjectFileLease();
        leaseB.setProject(testProject);
        leaseB.setCanonicalRelativePath("fileb.java");
        leaseB.setState(ProjectFileLease.STATE_HELD);
        leaseB.setTaskId("task-batch");
        leaseB.setWorkerId("worker-b");
        leaseB.setFencingToken(999L);
        leaseB.setLeaseExpiresAt(now.plusSeconds(300));
        when(leaseRepository.findByProjectIdAndCanonicalPathForUpdate(projectId, "fileb.java"))
                .thenReturn(Optional.of(leaseB));

        PhysicalFileWriteTransactionExecutor.PhysicalWriteSpec spec =
                new PhysicalFileWriteTransactionExecutor.PhysicalWriteSpec(
                        testUser,
                        projectId,
                        tempDir,
                        "task-batch",
                        "worker-b",
                        List.of(
                                new PhysicalFileWriteTransactionExecutor.CanonicalFileWriteItem("filea.java", PhysicalFileWriteTransactionExecutor.WriteAction.WRITE, "mutatedA".getBytes(), 10L),
                                new PhysicalFileWriteTransactionExecutor.CanonicalFileWriteItem("fileb.java", PhysicalFileWriteTransactionExecutor.WriteAction.WRITE, "mutatedB".getBytes(), 20L) // Wrong token
                        )
                );

        assertThrows(ResponseStatusException.class, () ->
                executor.executeWriteInTransaction(spec)
        );

        // Crucial verification: fileA on disk was NEVER modified!
        assertEquals("initialA", Files.readString(fileA));
        assertEquals("initialB", Files.readString(fileB));
    }

    @Test
    void testBlockedDirectoriesRejected() {
        List<String> blockedPaths = List.of(
                ".idea/workspace.xml",
                ".vscode/settings.json",
                "node_modules/pkg/index.js",
                "target/classes/App.class",
                "build/libs/app.jar",
                "dist/bundle.js",
                ".aiforge_backup/backup.java",
                ".aiforge-backups/backup.java",
                ".aiforge-locks/lock.lock",
                ".git/config"
        );

        for (String blockedPath : blockedPaths) {
            ProjectFileLease dummyLease = new ProjectFileLease();
            dummyLease.setProject(testProject);
            dummyLease.setCanonicalRelativePath(blockedPath);
            dummyLease.setState(ProjectFileLease.STATE_RELEASED);
            dummyLease.setFencingToken(1L);
            when(leaseRepository.findByProjectIdAndCanonicalPathForUpdate(projectId, blockedPath))
                    .thenReturn(Optional.of(dummyLease));

            PhysicalFileWriteTransactionExecutor.PhysicalWriteSpec spec =
                    new PhysicalFileWriteTransactionExecutor.PhysicalWriteSpec(
                            testUser,
                            projectId,
                            tempDir,
                            null,
                            null,
                            List.of(new PhysicalFileWriteTransactionExecutor.CanonicalFileWriteItem(
                                    blockedPath,
                                    PhysicalFileWriteTransactionExecutor.WriteAction.CREATE,
                                    "data".getBytes(),
                                    null
                            ))
                    );

            SecurityException ex = assertThrows(SecurityException.class, () ->
                    executor.executeWriteInTransaction(spec),
                    "Expected SecurityException for blocked path: " + blockedPath
            );
            assertTrue(ex.getMessage().contains("Modification inside generated or protected directory is blocked")
                            || ex.getMessage().contains("internal directory"),
                    "Unexpected message for " + blockedPath + ": " + ex.getMessage());
        }
    }

    @Test
    void testUnsupportedFileExtensionsRejected() {
        List<String> unsupportedPaths = List.of(
                "notes.txt",
                "script.ps1",
                "package-lock.json",
                "malicious.exe",
                "archive.zip",
                "binary.bin",
                "LICENSE"
        );

        for (String unsupportedPath : unsupportedPaths) {
            ProjectFileLease dummyLease = new ProjectFileLease();
            dummyLease.setProject(testProject);
            dummyLease.setCanonicalRelativePath(unsupportedPath);
            dummyLease.setState(ProjectFileLease.STATE_RELEASED);
            dummyLease.setFencingToken(1L);
            when(leaseRepository.findByProjectIdAndCanonicalPathForUpdate(projectId, unsupportedPath))
                    .thenReturn(Optional.of(dummyLease));

            PhysicalFileWriteTransactionExecutor.PhysicalWriteSpec spec =
                    new PhysicalFileWriteTransactionExecutor.PhysicalWriteSpec(
                            testUser,
                            projectId,
                            tempDir,
                            null,
                            null,
                            List.of(new PhysicalFileWriteTransactionExecutor.CanonicalFileWriteItem(
                                    unsupportedPath,
                                    PhysicalFileWriteTransactionExecutor.WriteAction.CREATE,
                                    "data".getBytes(),
                                    null
                            ))
                    );

            SecurityException ex = assertThrows(SecurityException.class, () ->
                    executor.executeWriteInTransaction(spec),
                    "Expected SecurityException for unsupported extension: " + unsupportedPath
            );
            assertTrue(ex.getMessage().contains("File extension is not permitted for editing"),
                    "Unexpected message for " + unsupportedPath + ": " + ex.getMessage());
        }
    }

    @Test
    void testTrustedProjectRootEnforcement() throws Exception {
        Path targetFile = tempDir.resolve("RootTest.java");
        Files.writeString(targetFile, "code");

        ProjectFileLease lease = new ProjectFileLease();
        lease.setProject(testProject);
        lease.setCanonicalRelativePath("RootTest.java");
        lease.setState(ProjectFileLease.STATE_RELEASED);
        lease.setFencingToken(1L);
        when(leaseRepository.findByProjectIdAndCanonicalPathForUpdate(projectId, "RootTest.java"))
                .thenReturn(Optional.of(lease));

        // 1. Matching authoritative root -> Succeeds
        PhysicalFileWriteTransactionExecutor.PhysicalWriteSpec matchingSpec =
                new PhysicalFileWriteTransactionExecutor.PhysicalWriteSpec(
                        testUser,
                        projectId,
                        tempDir,
                        null,
                        null,
                        List.of(new PhysicalFileWriteTransactionExecutor.CanonicalFileWriteItem(
                                "RootTest.java",
                                PhysicalFileWriteTransactionExecutor.WriteAction.WRITE,
                                "matched".getBytes(),
                                null
                        ))
                );
        PhysicalFileWriteTransactionExecutor.BatchWriteResult result = executor.executeWriteInTransaction(matchingSpec);
        assertTrue(result.success());
        assertEquals("matched", Files.readString(targetFile));

        // 2. Null spec root -> SecurityException
        PhysicalFileWriteTransactionExecutor.PhysicalWriteSpec nullRootSpec =
                new PhysicalFileWriteTransactionExecutor.PhysicalWriteSpec(
                        testUser,
                        projectId,
                        null,
                        null,
                        null,
                        List.of(new PhysicalFileWriteTransactionExecutor.CanonicalFileWriteItem(
                                "RootTest.java",
                                PhysicalFileWriteTransactionExecutor.WriteAction.WRITE,
                                "bad".getBytes(),
                                null
                        ))
                );
        SecurityException exNull = assertThrows(SecurityException.class, () ->
                executor.executeWriteInTransaction(nullRootSpec)
        );
        assertTrue(exNull.getMessage().contains("must not be null"));

        // 3. Mismatched spec root (different temp directory) -> SecurityException
        PhysicalFileWriteTransactionExecutor.PhysicalWriteSpec mismatchedSpec =
                new PhysicalFileWriteTransactionExecutor.PhysicalWriteSpec(
                        testUser,
                        projectId,
                        foreignDir,
                        null,
                        null,
                        List.of(new PhysicalFileWriteTransactionExecutor.CanonicalFileWriteItem(
                                "RootTest.java",
                                PhysicalFileWriteTransactionExecutor.WriteAction.WRITE,
                                "bad".getBytes(),
                                null
                        ))
                );
        SecurityException exMismatch = assertThrows(SecurityException.class, () ->
                executor.executeWriteInTransaction(mismatchedSpec)
        );
        assertTrue(exMismatch.getMessage().contains("does not match authoritative project root"));

        // 4. Outside-project parent directory root -> SecurityException
        Path outsideRoot = tempDir.getParent();
        PhysicalFileWriteTransactionExecutor.PhysicalWriteSpec outsideSpec =
                new PhysicalFileWriteTransactionExecutor.PhysicalWriteSpec(
                        testUser,
                        projectId,
                        outsideRoot,
                        null,
                        null,
                        List.of(new PhysicalFileWriteTransactionExecutor.CanonicalFileWriteItem(
                                "RootTest.java",
                                PhysicalFileWriteTransactionExecutor.WriteAction.WRITE,
                                "bad".getBytes(),
                                null
                        ))
                );
        SecurityException exOutside = assertThrows(SecurityException.class, () ->
                executor.executeWriteInTransaction(outsideSpec)
        );
        assertTrue(exOutside.getMessage().contains("does not match authoritative project root"));
    }

    @Test
    void testFilesystemRollbackFailureSurfacedWithSuppressedExceptions() throws Exception {
        // Create file1 and file2
        Path file1 = tempDir.resolve("Rollback1.java");
        Files.writeString(file1, "content1");

        Path file2 = tempDir.resolve("Rollback2.java");
        Files.writeString(file2, "content2");

        ProjectFileLease lease1 = new ProjectFileLease();
        lease1.setProject(testProject);
        lease1.setCanonicalRelativePath("rollback1.java");
        lease1.setState(ProjectFileLease.STATE_RELEASED);
        lease1.setFencingToken(1L);
        when(leaseRepository.findByProjectIdAndCanonicalPathForUpdate(projectId, "rollback1.java"))
                .thenReturn(Optional.of(lease1));

        ProjectFileLease lease2 = new ProjectFileLease();
        lease2.setProject(testProject);
        lease2.setCanonicalRelativePath("rollback2.java");
        lease2.setState(ProjectFileLease.STATE_RELEASED);
        lease2.setFencingToken(1L);
        when(leaseRepository.findByProjectIdAndCanonicalPathForUpdate(projectId, "rollback2.java"))
                .thenReturn(Optional.of(lease2));

        PhysicalFileWriteTransactionExecutor testExecutor = new PhysicalFileWriteTransactionExecutor(
                leaseRepository,
                taskRepository,
                projectRepository,
                leaseService,
                secretProtectionService
        ) {
            @Override
            protected long performAtomicWrite(Path realProjectRoot, Path targetPath, byte[] content) throws IOException {
                if (targetPath.toString().toLowerCase().endsWith("rollback2.java")) {
                    // Turn file1 into a directory so that rollback restoration of file1 fails immediately with IOException
                    Files.deleteIfExists(file1);
                    Files.createDirectories(file1);
                    throw new IOException("Simulated write failure on Rollback2.java");
                }
                return super.performAtomicWrite(realProjectRoot, targetPath, content);
            }
        };

        try {
            PhysicalFileWriteTransactionExecutor.PhysicalWriteSpec spec =
                    new PhysicalFileWriteTransactionExecutor.PhysicalWriteSpec(
                            testUser,
                            projectId,
                            tempDir,
                            null,
                            null,
                            List.of(
                                    new PhysicalFileWriteTransactionExecutor.CanonicalFileWriteItem(
                                            "rollback1.java",
                                            PhysicalFileWriteTransactionExecutor.WriteAction.WRITE,
                                            "new1".getBytes(),
                                            null
                                    ),
                                    new PhysicalFileWriteTransactionExecutor.CanonicalFileWriteItem(
                                            "rollback2.java",
                                            PhysicalFileWriteTransactionExecutor.WriteAction.WRITE,
                                            "new2".getBytes(),
                                            null
                                    )
                            )
                    );

            ResponseStatusException ex = assertThrows(ResponseStatusException.class, () ->
                    testExecutor.executeWriteInTransaction(spec)
            );

            // 1. Error message observes that rollback restoration failed
            assertTrue(ex.getReason().contains("Filesystem mutation failed and rollback restoration also failed"),
                    "Expected failure reason to observe rollback failure, got: " + ex.getReason());

            // 2. Primary cause is preserved
            assertNotNull(ex.getCause(), "Primary cause must be preserved");
            assertEquals("Simulated write failure on Rollback2.java", ex.getCause().getMessage());

            // 3. Rollback failure is attached via addSuppressed and distinguishable
            Throwable[] suppressed = ex.getCause().getSuppressed();
            assertTrue(suppressed.length >= 1, "Expected at least one suppressed rollback exception");
            boolean foundRollbackError = false;
            for (Throwable s : suppressed) {
                if (s instanceof IOException) {
                    foundRollbackError = true;
                    break;
                }
            }
            assertTrue(foundRollbackError, "Expected suppressed exception to be an IOException from rollback");
        } finally {
            if (Files.exists(file1)) {
                try {
                    Files.deleteIfExists(file1);
                } catch (Exception ignored) {}
            }
        }
    }

    @Test
    void testConstructorRejectsNullDependencies() {
        assertThrows(NullPointerException.class, () ->
                new PhysicalFileWriteTransactionExecutor(null, taskRepository, projectRepository, leaseService, secretProtectionService));
        assertThrows(NullPointerException.class, () ->
                new PhysicalFileWriteTransactionExecutor(leaseRepository, null, projectRepository, leaseService, secretProtectionService));
        assertThrows(NullPointerException.class, () ->
                new PhysicalFileWriteTransactionExecutor(leaseRepository, taskRepository, null, leaseService, secretProtectionService));
        assertThrows(NullPointerException.class, () ->
                new PhysicalFileWriteTransactionExecutor(leaseRepository, taskRepository, projectRepository, null, secretProtectionService));
        NullPointerException ex = assertThrows(NullPointerException.class, () ->
                new PhysicalFileWriteTransactionExecutor(leaseRepository, taskRepository, projectRepository, leaseService, null));
        assertTrue(ex.getMessage().contains("secretProtectionService must not be null"));
    }

    @Test
    void testDeniedSecretProtectionPathRejectedBeforeFilesystemMutation() throws Exception {
        Path targetFile = tempDir.resolve("config.properties");
        String originalContent = "server.port=8080\n";
        Files.writeString(targetFile, originalContent);

        ProjectFileLease lease = new ProjectFileLease();
        lease.setProject(testProject);
        lease.setCanonicalRelativePath("config.properties");
        lease.setState(ProjectFileLease.STATE_RELEASED);
        lease.setFencingToken(1L);

        when(leaseRepository.findByProjectIdAndCanonicalPathForUpdate(projectId, "config.properties"))
                .thenReturn(Optional.of(lease));

        // Configure SecretProtectionService mock to DENY this path
        when(secretProtectionService.isFileAllowed(eq(targetFile))).thenReturn(false);

        PhysicalFileWriteTransactionExecutor.PhysicalWriteSpec spec =
                new PhysicalFileWriteTransactionExecutor.PhysicalWriteSpec(
                        testUser,
                        projectId,
                        tempDir,
                        null,
                        null,
                        List.of(new PhysicalFileWriteTransactionExecutor.CanonicalFileWriteItem(
                                "config.properties",
                                PhysicalFileWriteTransactionExecutor.WriteAction.WRITE,
                                "server.port=9090\n".getBytes(),
                                null
                        ))
                );

        SecurityException ex = assertThrows(SecurityException.class, () ->
                executor.executeWriteInTransaction(spec)
        );

        assertTrue(ex.getMessage().contains("File path is blocked by secret protection policy"),
                "Expected secret protection policy rejection message, got: " + ex.getMessage());

        // Assert that the file on disk was NOT mutated
        assertEquals(originalContent, Files.readString(targetFile),
                "Filesystem mutation must not occur when secret protection rejects the path");

        // Verify SecretProtectionService was called
        verify(secretProtectionService, atLeastOnce()).isFileAllowed(eq(targetFile));
    }

    @Test
    void testDeniedSecretProtectionPathInBatchRejectsAllBeforeAnyMutation() throws Exception {
        Path file1 = tempDir.resolve("batch1.java");
        Path file2 = tempDir.resolve("batch2.java");
        Files.writeString(file1, "original 1");
        Files.writeString(file2, "original 2");

        ProjectFileLease lease1 = new ProjectFileLease();
        lease1.setProject(testProject);
        lease1.setCanonicalRelativePath("batch1.java");
        lease1.setState(ProjectFileLease.STATE_RELEASED);
        lease1.setFencingToken(1L);

        ProjectFileLease lease2 = new ProjectFileLease();
        lease2.setProject(testProject);
        lease2.setCanonicalRelativePath("batch2.java");
        lease2.setState(ProjectFileLease.STATE_RELEASED);
        lease2.setFencingToken(1L);

        when(leaseRepository.findByProjectIdAndCanonicalPathForUpdate(projectId, "batch1.java"))
                .thenReturn(Optional.of(lease1));
        when(leaseRepository.findByProjectIdAndCanonicalPathForUpdate(projectId, "batch2.java"))
                .thenReturn(Optional.of(lease2));

        // file1 is allowed, file2 is denied
        when(secretProtectionService.isFileAllowed(eq(file1))).thenReturn(true);
        when(secretProtectionService.isFileAllowed(eq(file2))).thenReturn(false);

        PhysicalFileWriteTransactionExecutor.PhysicalWriteSpec spec =
                new PhysicalFileWriteTransactionExecutor.PhysicalWriteSpec(
                        testUser,
                        projectId,
                        tempDir,
                        null,
                        null,
                        List.of(
                                new PhysicalFileWriteTransactionExecutor.CanonicalFileWriteItem(
                                        "batch1.java",
                                        PhysicalFileWriteTransactionExecutor.WriteAction.WRITE,
                                        "new 1".getBytes(),
                                        null
                                ),
                                new PhysicalFileWriteTransactionExecutor.CanonicalFileWriteItem(
                                        "batch2.java",
                                        PhysicalFileWriteTransactionExecutor.WriteAction.WRITE,
                                        "new 2".getBytes(),
                                        null
                                )
                        )
                );

        SecurityException ex = assertThrows(SecurityException.class, () ->
                executor.executeWriteInTransaction(spec)
        );

        assertTrue(ex.getMessage().contains("File path is blocked by secret protection policy: batch2.java"));
        assertEquals("original 1", Files.readString(file1), "First file must not be mutated if subsequent file fails secret check");
        assertEquals("original 2", Files.readString(file2), "Second file must not be mutated");
    }

    @Test
    void testDurableBackupContainsExactPreWriteBytesAndReturnsBackupId() throws Exception {
        Path targetFile = tempDir.resolve("durable.java");
        String originalContent = "public class Durable { int v = 1; }";
        Files.writeString(targetFile, originalContent);

        ProjectFileLease lease = new ProjectFileLease();
        lease.setProject(testProject);
        lease.setCanonicalRelativePath("durable.java");
        lease.setState(ProjectFileLease.STATE_RELEASED);
        lease.setFencingToken(1L);

        when(leaseRepository.findByProjectIdAndCanonicalPathForUpdate(projectId, "durable.java"))
                .thenReturn(Optional.of(lease));

        String newContent = "public class Durable { int v = 2; }";
        PhysicalFileWriteTransactionExecutor.PhysicalWriteSpec spec =
                new PhysicalFileWriteTransactionExecutor.PhysicalWriteSpec(
                        testUser,
                        projectId,
                        tempDir,
                        null,
                        null,
                        List.of(new PhysicalFileWriteTransactionExecutor.CanonicalFileWriteItem(
                                "durable.java",
                                PhysicalFileWriteTransactionExecutor.WriteAction.WRITE,
                                newContent.getBytes(),
                                null,
                                PhysicalFileWriteTransactionExecutor.BackupPolicy.DURABLE
                        ))
                );

        PhysicalFileWriteTransactionExecutor.BatchWriteResult result = executor.executeWriteInTransaction(spec);

        assertTrue(result.success());
        assertEquals(1, result.writtenFiles().size());
        PhysicalFileWriteTransactionExecutor.WriteResultItem itemResult = result.writtenFiles().get(0);
        assertNotNull(itemResult.backupId(), "backupId must not be null for DURABLE policy");
        assertTrue(itemResult.backupId().endsWith("__durable.java.bak"));

        // Verify target file was mutated
        assertEquals(newContent, Files.readString(targetFile));

        // Verify backup file exists and contains exact pre-write bytes
        Path backupPath = tempDir.resolve(".aiforge-backups").resolve(itemResult.backupId());
        assertTrue(Files.exists(backupPath), "Backup file must exist at " + backupPath);
        assertEquals(originalContent, Files.readString(backupPath), "Backup must contain exact pre-write bytes");
    }

    @Test
    void testExistingNonePolicyLeavesBackupIdNullAndCreatesNoBackup() throws Exception {
        Path targetFile = tempDir.resolve("none.java");
        String originalContent = "public class None { int v = 10; }";
        Files.writeString(targetFile, originalContent);

        ProjectFileLease lease = new ProjectFileLease();
        lease.setProject(testProject);
        lease.setCanonicalRelativePath("none.java");
        lease.setState(ProjectFileLease.STATE_RELEASED);
        lease.setFencingToken(1L);

        when(leaseRepository.findByProjectIdAndCanonicalPathForUpdate(projectId, "none.java"))
                .thenReturn(Optional.of(lease));

        String newContent = "public class None { int v = 20; }";
        PhysicalFileWriteTransactionExecutor.PhysicalWriteSpec spec =
                new PhysicalFileWriteTransactionExecutor.PhysicalWriteSpec(
                        testUser,
                        projectId,
                        tempDir,
                        null,
                        null,
                        List.of(new PhysicalFileWriteTransactionExecutor.CanonicalFileWriteItem(
                                "none.java",
                                PhysicalFileWriteTransactionExecutor.WriteAction.WRITE,
                                newContent.getBytes(),
                                null,
                                PhysicalFileWriteTransactionExecutor.BackupPolicy.NONE
                        ))
                );

        PhysicalFileWriteTransactionExecutor.BatchWriteResult result = executor.executeWriteInTransaction(spec);

        assertTrue(result.success());
        assertEquals(1, result.writtenFiles().size());
        assertNull(result.writtenFiles().get(0).backupId(), "backupId must be null for NONE policy");
        assertEquals(newContent, Files.readString(targetFile));

        Path backupDir = tempDir.resolve(".aiforge-backups");
        if (Files.exists(backupDir)) {
            try (var stream = Files.list(backupDir)) {
                boolean anyNone = stream.anyMatch(p -> p.getFileName().toString().contains("none.java"));
                assertFalse(anyNone, "No backup file should be created for NONE policy");
            }
        }
    }

    @Test
    void testDurableBackupCreationFailureLeavesTargetUnchanged() throws Exception {
        Path targetFile = tempDir.resolve("backupfail.java");
        String originalContent = "public class BackupFail { int v = 1; }";
        Files.writeString(targetFile, originalContent);

        ProjectFileLease lease = new ProjectFileLease();
        lease.setProject(testProject);
        lease.setCanonicalRelativePath("backupfail.java");
        lease.setState(ProjectFileLease.STATE_RELEASED);
        lease.setFencingToken(1L);

        when(leaseRepository.findByProjectIdAndCanonicalPathForUpdate(projectId, "backupfail.java"))
                .thenReturn(Optional.of(lease));

        PhysicalFileWriteTransactionExecutor failingExecutor = new PhysicalFileWriteTransactionExecutor(
                leaseRepository,
                taskRepository,
                projectRepository,
                leaseService,
                secretProtectionService
        ) {
            @Override
            protected String performDurableBackup(Path realProjectRoot, String canonicalPath, byte[] originalBytes) throws IOException {
                throw new IOException("Simulated disk full during durable backup");
            }
        };

        PhysicalFileWriteTransactionExecutor.PhysicalWriteSpec spec =
                new PhysicalFileWriteTransactionExecutor.PhysicalWriteSpec(
                        testUser,
                        projectId,
                        tempDir,
                        null,
                        null,
                        List.of(new PhysicalFileWriteTransactionExecutor.CanonicalFileWriteItem(
                                "backupfail.java",
                                PhysicalFileWriteTransactionExecutor.WriteAction.WRITE,
                                "mutated content".getBytes(),
                                null,
                                PhysicalFileWriteTransactionExecutor.BackupPolicy.DURABLE
                        ))
                );

        ResponseStatusException ex = assertThrows(ResponseStatusException.class, () ->
                failingExecutor.executeWriteInTransaction(spec)
        );

        assertTrue(ex.getReason().contains("Filesystem mutation failed: Simulated disk full during durable backup"));
        assertEquals(originalContent, Files.readString(targetFile), "Target file must remain unchanged when backup fails");
    }

    @Test
    void testSecretProtectionDenialCreatesNoBackupAndLeavesTargetUnchanged() throws Exception {
        Path targetFile = tempDir.resolve("secretbackup.java");
        String originalContent = "public class SecretBackup { String pass = \"secret\"; }";
        Files.writeString(targetFile, originalContent);

        ProjectFileLease lease = new ProjectFileLease();
        lease.setProject(testProject);
        lease.setCanonicalRelativePath("secretbackup.java");
        lease.setState(ProjectFileLease.STATE_RELEASED);
        lease.setFencingToken(1L);

        when(leaseRepository.findByProjectIdAndCanonicalPathForUpdate(projectId, "secretbackup.java"))
                .thenReturn(Optional.of(lease));

        when(secretProtectionService.isFileAllowed(eq(targetFile))).thenReturn(false);

        PhysicalFileWriteTransactionExecutor.PhysicalWriteSpec spec =
                new PhysicalFileWriteTransactionExecutor.PhysicalWriteSpec(
                        testUser,
                        projectId,
                        tempDir,
                        null,
                        null,
                        List.of(new PhysicalFileWriteTransactionExecutor.CanonicalFileWriteItem(
                                "secretbackup.java",
                                PhysicalFileWriteTransactionExecutor.WriteAction.WRITE,
                                "hacked".getBytes(),
                                null,
                                PhysicalFileWriteTransactionExecutor.BackupPolicy.DURABLE
                        ))
                );

        assertThrows(SecurityException.class, () ->
                executor.executeWriteInTransaction(spec)
        );

        assertEquals(originalContent, Files.readString(targetFile), "Target file must remain untouched");

        Path backupDir = tempDir.resolve(".aiforge-backups");
        if (Files.exists(backupDir)) {
            try (var stream = Files.list(backupDir)) {
                boolean any = stream.anyMatch(p -> p.getFileName().toString().contains("secretbackup.java"));
                assertFalse(any, "No backup must be created when secret protection denies path");
            }
        }
    }

    @Test
    void testBackupDirectorySymlinkEscapeRejected() throws Exception {
        Path targetFile = tempDir.resolve("symescape.java");
        String originalContent = "public class SymEscape {}";
        Files.writeString(targetFile, originalContent);

        ProjectFileLease lease = new ProjectFileLease();
        lease.setProject(testProject);
        lease.setCanonicalRelativePath("symescape.java");
        lease.setState(ProjectFileLease.STATE_RELEASED);
        lease.setFencingToken(1L);

        when(leaseRepository.findByProjectIdAndCanonicalPathForUpdate(projectId, "symescape.java"))
                .thenReturn(Optional.of(lease));

        PhysicalFileWriteTransactionExecutor symlinkEscapeExecutor = new PhysicalFileWriteTransactionExecutor(
                leaseRepository,
                taskRepository,
                projectRepository,
                leaseService,
                secretProtectionService
        ) {
            @Override
            protected Path getAndValidateBackupDirectory(Path realProjectRoot) throws IOException {
                throw new SecurityException("Backup directory symlink escape is blocked: " + foreignDir);
            }
        };

        PhysicalFileWriteTransactionExecutor.PhysicalWriteSpec spec =
                new PhysicalFileWriteTransactionExecutor.PhysicalWriteSpec(
                        testUser,
                        projectId,
                        tempDir,
                        null,
                        null,
                        List.of(new PhysicalFileWriteTransactionExecutor.CanonicalFileWriteItem(
                                "symescape.java",
                                PhysicalFileWriteTransactionExecutor.WriteAction.WRITE,
                                "mutated".getBytes(),
                                null,
                                PhysicalFileWriteTransactionExecutor.BackupPolicy.DURABLE
                        ))
                );

        SecurityException ex = assertThrows(SecurityException.class, () ->
                symlinkEscapeExecutor.executeWriteInTransaction(spec)
        );

        assertTrue(ex.getMessage().contains("Backup directory symlink escape is blocked"));
        assertEquals(originalContent, Files.readString(targetFile), "Target file must not be modified when backup escapes");
    }

    @Test
    void testPartialTargetWriteFailurePreservesDurableBackup() throws Exception {
        Path file1 = tempDir.resolve("part1.java");
        Path file2 = tempDir.resolve("part2.java");
        String original1 = "public class Part1 { int v = 1; }";
        String original2 = "public class Part2 { int v = 1; }";
        Files.writeString(file1, original1);
        Files.writeString(file2, original2);

        ProjectFileLease lease1 = new ProjectFileLease();
        lease1.setProject(testProject);
        lease1.setCanonicalRelativePath("part1.java");
        lease1.setState(ProjectFileLease.STATE_RELEASED);
        lease1.setFencingToken(1L);

        ProjectFileLease lease2 = new ProjectFileLease();
        lease2.setProject(testProject);
        lease2.setCanonicalRelativePath("part2.java");
        lease2.setState(ProjectFileLease.STATE_RELEASED);
        lease2.setFencingToken(1L);

        when(leaseRepository.findByProjectIdAndCanonicalPathForUpdate(projectId, "part1.java"))
                .thenReturn(Optional.of(lease1));
        when(leaseRepository.findByProjectIdAndCanonicalPathForUpdate(projectId, "part2.java"))
                .thenReturn(Optional.of(lease2));

        PhysicalFileWriteTransactionExecutor partialFailExecutor = new PhysicalFileWriteTransactionExecutor(
                leaseRepository,
                taskRepository,
                projectRepository,
                leaseService,
                secretProtectionService
        ) {
            @Override
            protected long performAtomicWrite(Path realProjectRoot, Path targetPath, byte[] content) throws IOException {
                if (targetPath.toString().toLowerCase().endsWith("part2.java")) {
                    throw new IOException("Simulated disk error on part2.java");
                }
                return super.performAtomicWrite(realProjectRoot, targetPath, content);
            }
        };

        PhysicalFileWriteTransactionExecutor.PhysicalWriteSpec spec =
                new PhysicalFileWriteTransactionExecutor.PhysicalWriteSpec(
                        testUser,
                        projectId,
                        tempDir,
                        null,
                        null,
                        List.of(
                                new PhysicalFileWriteTransactionExecutor.CanonicalFileWriteItem(
                                        "part1.java",
                                        PhysicalFileWriteTransactionExecutor.WriteAction.WRITE,
                                        "public class Part1 { int v = 999; }".getBytes(),
                                        null,
                                        PhysicalFileWriteTransactionExecutor.BackupPolicy.DURABLE
                                ),
                                new PhysicalFileWriteTransactionExecutor.CanonicalFileWriteItem(
                                        "part2.java",
                                        PhysicalFileWriteTransactionExecutor.WriteAction.WRITE,
                                        "public class Part2 { int v = 999; }".getBytes(),
                                        null,
                                        PhysicalFileWriteTransactionExecutor.BackupPolicy.NONE
                                )
                        )
                );

        ResponseStatusException ex = assertThrows(ResponseStatusException.class, () ->
                partialFailExecutor.executeWriteInTransaction(spec)
        );

        assertTrue(ex.getReason().contains("Filesystem mutation failed: Simulated disk error on part2.java"));

        // In-memory rollback must have restored part1.java
        assertEquals(original1, Files.readString(file1), "part1.java must be restored after failure");
        assertEquals(original2, Files.readString(file2), "part2.java was never mutated");

        // The durable backup for part1.java must be PRESERVED on disk as recovery evidence
        Path backupDir = tempDir.resolve(".aiforge-backups");
        assertTrue(Files.exists(backupDir));
        try (var stream = Files.list(backupDir)) {
            List<Path> part1Backups = stream.filter(p -> p.getFileName().toString().contains("part1.java")).toList();
            assertEquals(1, part1Backups.size(), "Durable backup for part1.java must be preserved on disk");
            assertEquals(original1, Files.readString(part1Backups.get(0)), "Preserved backup must contain original content");
        }
    }

    @Test
    void testInteractiveWriteRestoresSecretsUnderLockBeforeWrite() throws Exception {
        Path targetFile = tempDir.resolve("SecretApp.java");
        String originalContent = "public class SecretApp { String password = \"supersecret123\"; String message = \"Old\"; }";
        Files.writeString(targetFile, originalContent);

        ProjectFileLease lease = new ProjectFileLease();
        lease.setProject(testProject);
        lease.setCanonicalRelativePath("SecretApp.java");
        lease.setState(ProjectFileLease.STATE_RELEASED);
        lease.setFencingToken(1L);

        when(leaseRepository.findByProjectIdAndCanonicalPathForUpdate(projectId, "SecretApp.java"))
                .thenReturn(Optional.of(lease));

        SecretProtectionService realSecretService = new SecretProtectionService();
        when(secretProtectionService.restoreSecrets(any(), any()))
                .thenAnswer(inv -> realSecretService.restoreSecrets(inv.getArgument(0), inv.getArgument(1)));

        String redacted = realSecretService.redactSecrets(originalContent);
        String proposedWithEdit = redacted.replace("message = \"Old\"", "message = \"New\"");

        PhysicalFileWriteTransactionExecutor.PhysicalWriteSpec spec =
                new PhysicalFileWriteTransactionExecutor.PhysicalWriteSpec(
                        testUser,
                        projectId,
                        tempDir,
                        null,
                        null,
                        List.of(new PhysicalFileWriteTransactionExecutor.CanonicalFileWriteItem(
                                "SecretApp.java",
                                PhysicalFileWriteTransactionExecutor.WriteAction.WRITE,
                                proposedWithEdit.getBytes(StandardCharsets.UTF_8),
                                null,
                                PhysicalFileWriteTransactionExecutor.BackupPolicy.DURABLE,
                                PhysicalFileWriteTransactionExecutor.ContentPolicy.PRESERVE_EXISTING_SECRETS
                        ))
                );

        PhysicalFileWriteTransactionExecutor.BatchWriteResult result =
                executor.executeWriteInTransaction(spec);

        assertTrue(result.success());
        assertEquals(1, result.writtenFiles().size());
        assertNotNull(result.writtenFiles().get(0).backupId());

        String onDisk = Files.readString(targetFile);
        assertTrue(onDisk.contains("supersecret123"), "Original secret must be restored in target file");
        assertTrue(onDisk.contains("message = \"New\""), "New edit must be present in target file");

        // Verify durable backup preserves original secret
        Path backupDir = tempDir.resolve(".aiforge-backups");
        Path backupFile = backupDir.resolve(result.writtenFiles().get(0).backupId());
        assertTrue(Files.exists(backupFile));
        assertEquals(originalContent, Files.readString(backupFile), "Durable backup must have original unmodified content");
    }

    @Test
    void testInteractiveWriteFailsIfSecretPlaceholderTampered() throws Exception {
        Path targetFile = tempDir.resolve("TamperedSecret.java");
        String originalContent = "public class TamperedSecret { String password = \"supersecret123\"; }";
        Files.writeString(targetFile, originalContent);

        ProjectFileLease lease = new ProjectFileLease();
        lease.setProject(testProject);
        lease.setCanonicalRelativePath("TamperedSecret.java");
        lease.setState(ProjectFileLease.STATE_RELEASED);
        lease.setFencingToken(1L);

        when(leaseRepository.findByProjectIdAndCanonicalPathForUpdate(projectId, "TamperedSecret.java"))
                .thenReturn(Optional.of(lease));

        SecretProtectionService realSecretService = new SecretProtectionService();
        when(secretProtectionService.restoreSecrets(any(), any()))
                .thenAnswer(inv -> realSecretService.restoreSecrets(inv.getArgument(0), inv.getArgument(1)));

        // Proposed content removes placeholder completely
        String tamperedProposed = "public class TamperedSecret { String password = \"hacked\"; }";

        PhysicalFileWriteTransactionExecutor.PhysicalWriteSpec spec =
                new PhysicalFileWriteTransactionExecutor.PhysicalWriteSpec(
                        testUser,
                        projectId,
                        tempDir,
                        null,
                        null,
                        List.of(new PhysicalFileWriteTransactionExecutor.CanonicalFileWriteItem(
                                "TamperedSecret.java",
                                PhysicalFileWriteTransactionExecutor.WriteAction.WRITE,
                                tamperedProposed.getBytes(StandardCharsets.UTF_8),
                                null,
                                PhysicalFileWriteTransactionExecutor.BackupPolicy.DURABLE,
                                PhysicalFileWriteTransactionExecutor.ContentPolicy.PRESERVE_EXISTING_SECRETS
                        ))
                );

        assertThrows(SecurityException.class, () ->
                executor.executeWriteInTransaction(spec)
        );

        // Verify target file was never modified
        assertEquals(originalContent, Files.readString(targetFile), "Target file must remain untouched on secret integrity check failure");
    }

    // =========================================================
    // RESTORE_BACKUP TESTS
    // =========================================================

    @Test
    void testRestoreBackupRestoresExactOriginalBytesAndCreatesRecoveryBackup() throws Exception {
        Path targetFile = tempDir.resolve("RestoreTarget.java");
        String currentContent = "public class RestoreTarget { int count = 99; }";
        Files.writeString(targetFile, currentContent);

        Path backupDir = tempDir.resolve(".aiforge-backups");
        Files.createDirectories(backupDir);
        String backupId = "20261121-120000-001-uuid1234__RestoreTarget.java.bak";
        Path originalBackupFile = backupDir.resolve(backupId);
        String originalContent = "public class RestoreTarget { int count = 1; }";
        Files.writeString(originalBackupFile, originalContent);

        ProjectFileLease lease = new ProjectFileLease();
        lease.setProject(testProject);
        lease.setCanonicalRelativePath("RestoreTarget.java");
        lease.setState(ProjectFileLease.STATE_RELEASED);
        lease.setFencingToken(3L);

        when(leaseRepository.findByProjectIdAndCanonicalPathForUpdate(projectId, "RestoreTarget.java"))
                .thenReturn(Optional.of(lease));

        String expectedCurrentHash = PhysicalFileWriteTransactionExecutor.computeSha256Hex(currentContent.getBytes(StandardCharsets.UTF_8));

        PhysicalFileWriteTransactionExecutor.PhysicalWriteSpec spec =
                new PhysicalFileWriteTransactionExecutor.PhysicalWriteSpec(
                        testUser,
                        projectId,
                        tempDir,
                        null,
                        null,
                        List.of(new PhysicalFileWriteTransactionExecutor.CanonicalFileWriteItem(
                                "RestoreTarget.java",
                                PhysicalFileWriteTransactionExecutor.WriteAction.RESTORE_BACKUP,
                                null,
                                null,
                                PhysicalFileWriteTransactionExecutor.BackupPolicy.NONE,
                                PhysicalFileWriteTransactionExecutor.ContentPolicy.RAW,
                                backupId,
                                expectedCurrentHash
                        ))
                );

        PhysicalFileWriteTransactionExecutor.BatchWriteResult result =
                executor.executeWriteInTransaction(spec);

        assertTrue(result.success());
        assertEquals(1, result.writtenFiles().size());
        String recoveryBackupId = result.writtenFiles().get(0).backupId();
        assertNotNull(recoveryBackupId, "Recovery backup ID must be generated");
        assertTrue(recoveryBackupId.endsWith("__RestoreTarget.java.bak"));

        String expectedRestoredHash = PhysicalFileWriteTransactionExecutor.computeSha256Hex(originalContent.getBytes(StandardCharsets.UTF_8));
        assertEquals(expectedRestoredHash, result.writtenFiles().get(0).contentHash(), "Result item must return hash of restored content");

        // 1. Target file contains restored original content
        assertEquals(originalContent, Files.readString(targetFile), "Target file must be restored to original content");

        // 2. Original backup file is NEVER deleted
        assertTrue(Files.exists(originalBackupFile), "Original backup file must not be deleted");
        assertEquals(originalContent, Files.readString(originalBackupFile), "Original backup file must remain untouched");

        // 3. Durable recovery backup captured pre-rollback content
        Path recoveryBackupFile = backupDir.resolve(recoveryBackupId);
        assertTrue(Files.exists(recoveryBackupFile), "Recovery backup file must exist in .aiforge-backups");
        assertEquals(currentContent, Files.readString(recoveryBackupFile), "Recovery backup must capture pre-rollback target bytes");

        // 4. Fencing token advanced
        assertEquals(4L, lease.getFencingToken());
    }

    @Test
    void testRestoreBackupRejectsInvalidBackupIdPathTraversal() throws Exception {
        Path targetFile = tempDir.resolve("TraversalTarget.java");
        String currentContent = "public class TraversalTarget {}";
        Files.writeString(targetFile, currentContent);

        ProjectFileLease lease = new ProjectFileLease();
        lease.setProject(testProject);
        lease.setCanonicalRelativePath("TraversalTarget.java");
        lease.setState(ProjectFileLease.STATE_RELEASED);
        lease.setFencingToken(1L);

        when(leaseRepository.findByProjectIdAndCanonicalPathForUpdate(projectId, "TraversalTarget.java"))
                .thenReturn(Optional.of(lease));

        String traversalBackupId = "../secret__TraversalTarget.java.bak";

        PhysicalFileWriteTransactionExecutor.PhysicalWriteSpec spec =
                new PhysicalFileWriteTransactionExecutor.PhysicalWriteSpec(
                        testUser,
                        projectId,
                        tempDir,
                        null,
                        null,
                        List.of(new PhysicalFileWriteTransactionExecutor.CanonicalFileWriteItem(
                                "TraversalTarget.java",
                                PhysicalFileWriteTransactionExecutor.WriteAction.RESTORE_BACKUP,
                                null,
                                null,
                                PhysicalFileWriteTransactionExecutor.BackupPolicy.NONE,
                                PhysicalFileWriteTransactionExecutor.ContentPolicy.RAW,
                                traversalBackupId
                        ))
                );

        SecurityException ex = assertThrows(SecurityException.class, () ->
                executor.executeWriteInTransaction(spec)
        );
        assertTrue(ex.getMessage().contains("directory traversal"));
        assertEquals(currentContent, Files.readString(targetFile), "Target file must remain untouched");
    }

    @Test
    void testRestoreBackupRejectsCrossFileBackupId() throws Exception {
        Path targetFile = tempDir.resolve("FileA.java");
        String currentContent = "public class FileA {}";
        Files.writeString(targetFile, currentContent);

        ProjectFileLease lease = new ProjectFileLease();
        lease.setProject(testProject);
        lease.setCanonicalRelativePath("FileA.java");
        lease.setState(ProjectFileLease.STATE_RELEASED);
        lease.setFencingToken(1L);

        when(leaseRepository.findByProjectIdAndCanonicalPathForUpdate(projectId, "FileA.java"))
                .thenReturn(Optional.of(lease));

        String crossFileBackupId = "20261121-120000-001-uuid__FileB.java.bak";

        PhysicalFileWriteTransactionExecutor.PhysicalWriteSpec spec =
                new PhysicalFileWriteTransactionExecutor.PhysicalWriteSpec(
                        testUser,
                        projectId,
                        tempDir,
                        null,
                        null,
                        List.of(new PhysicalFileWriteTransactionExecutor.CanonicalFileWriteItem(
                                "FileA.java",
                                PhysicalFileWriteTransactionExecutor.WriteAction.RESTORE_BACKUP,
                                null,
                                null,
                                PhysicalFileWriteTransactionExecutor.BackupPolicy.NONE,
                                PhysicalFileWriteTransactionExecutor.ContentPolicy.RAW,
                                crossFileBackupId
                        ))
                );

        SecurityException ex = assertThrows(SecurityException.class, () ->
                executor.executeWriteInTransaction(spec)
        );
        assertTrue(ex.getMessage().contains("does not belong"));
        assertEquals(currentContent, Files.readString(targetFile), "Target file must remain untouched");
    }

    @Test
    void testRestoreBackupRejectsMissingBackupFile() throws Exception {
        Path targetFile = tempDir.resolve("MissingBackup.java");
        String currentContent = "public class MissingBackup {}";
        Files.writeString(targetFile, currentContent);

        ProjectFileLease lease = new ProjectFileLease();
        lease.setProject(testProject);
        lease.setCanonicalRelativePath("MissingBackup.java");
        lease.setState(ProjectFileLease.STATE_RELEASED);
        lease.setFencingToken(1L);

        when(leaseRepository.findByProjectIdAndCanonicalPathForUpdate(projectId, "MissingBackup.java"))
                .thenReturn(Optional.of(lease));

        String missingBackupId = "20261121-120000-001-uuid__MissingBackup.java.bak";

        String expectedCurrentHash = PhysicalFileWriteTransactionExecutor.computeSha256Hex(currentContent.getBytes(StandardCharsets.UTF_8));

        PhysicalFileWriteTransactionExecutor.PhysicalWriteSpec spec =
                new PhysicalFileWriteTransactionExecutor.PhysicalWriteSpec(
                        testUser,
                        projectId,
                        tempDir,
                        null,
                        null,
                        List.of(new PhysicalFileWriteTransactionExecutor.CanonicalFileWriteItem(
                                "MissingBackup.java",
                                PhysicalFileWriteTransactionExecutor.WriteAction.RESTORE_BACKUP,
                                null,
                                null,
                                PhysicalFileWriteTransactionExecutor.BackupPolicy.NONE,
                                PhysicalFileWriteTransactionExecutor.ContentPolicy.RAW,
                                missingBackupId,
                                expectedCurrentHash
                        ))
                );

        ResponseStatusException ex = assertThrows(ResponseStatusException.class, () ->
                executor.executeWriteInTransaction(spec)
        );
        assertEquals(HttpStatus.NOT_FOUND, ex.getStatusCode());
        assertTrue(ex.getReason().contains("Backup file does not exist"));
        assertEquals(currentContent, Files.readString(targetFile), "Target file must remain untouched");
    }

    @Test
    void testRestoreBackupRejectsMissingExpectedHash() throws Exception {
        Path targetFile = tempDir.resolve("MissingHash.java");
        String currentContent = "public class MissingHash {}";
        Files.writeString(targetFile, currentContent);

        ProjectFileLease lease = new ProjectFileLease();
        lease.setProject(testProject);
        lease.setCanonicalRelativePath("MissingHash.java");
        lease.setState(ProjectFileLease.STATE_RELEASED);
        lease.setFencingToken(1L);

        when(leaseRepository.findByProjectIdAndCanonicalPathForUpdate(projectId, "MissingHash.java"))
                .thenReturn(Optional.of(lease));

        String backupId = "20261121-120000-001-uuid__MissingHash.java.bak";

        PhysicalFileWriteTransactionExecutor.PhysicalWriteSpec spec =
                new PhysicalFileWriteTransactionExecutor.PhysicalWriteSpec(
                        testUser,
                        projectId,
                        tempDir,
                        null,
                        null,
                        List.of(new PhysicalFileWriteTransactionExecutor.CanonicalFileWriteItem(
                                "MissingHash.java",
                                PhysicalFileWriteTransactionExecutor.WriteAction.RESTORE_BACKUP,
                                null,
                                null,
                                PhysicalFileWriteTransactionExecutor.BackupPolicy.NONE,
                                PhysicalFileWriteTransactionExecutor.ContentPolicy.RAW,
                                backupId,
                                null // Missing expectedCurrentHash
                        ))
                );

        IllegalArgumentException ex = assertThrows(IllegalArgumentException.class, () ->
                executor.executeWriteInTransaction(spec)
        );
        assertTrue(ex.getMessage().contains("expectedCurrentHash cannot be empty"));
        assertEquals(currentContent, Files.readString(targetFile), "Target file must remain untouched");
    }

    @Test
    void testRestoreBackupRejectsMalformedExpectedHash() throws Exception {
        Path targetFile = tempDir.resolve("MalformedHash.java");
        String currentContent = "public class MalformedHash {}";
        Files.writeString(targetFile, currentContent);

        ProjectFileLease lease = new ProjectFileLease();
        lease.setProject(testProject);
        lease.setCanonicalRelativePath("MalformedHash.java");
        lease.setState(ProjectFileLease.STATE_RELEASED);
        lease.setFencingToken(1L);

        when(leaseRepository.findByProjectIdAndCanonicalPathForUpdate(projectId, "MalformedHash.java"))
                .thenReturn(Optional.of(lease));

        String backupId = "20261121-120000-001-uuid__MalformedHash.java.bak";

        PhysicalFileWriteTransactionExecutor.PhysicalWriteSpec spec =
                new PhysicalFileWriteTransactionExecutor.PhysicalWriteSpec(
                        testUser,
                        projectId,
                        tempDir,
                        null,
                        null,
                        List.of(new PhysicalFileWriteTransactionExecutor.CanonicalFileWriteItem(
                                "MalformedHash.java",
                                PhysicalFileWriteTransactionExecutor.WriteAction.RESTORE_BACKUP,
                                null,
                                null,
                                PhysicalFileWriteTransactionExecutor.BackupPolicy.NONE,
                                PhysicalFileWriteTransactionExecutor.ContentPolicy.RAW,
                                backupId,
                                "not-a-valid-sha256-hash" // Malformed hash
                        ))
                );

        ResponseStatusException ex = assertThrows(ResponseStatusException.class, () ->
                executor.executeWriteInTransaction(spec)
        );
        assertEquals(HttpStatus.BAD_REQUEST, ex.getStatusCode());
        assertTrue(ex.getReason().contains("Malformed expectedCurrentHash"));
        assertEquals(currentContent, Files.readString(targetFile), "Target file must remain untouched");
    }

    @Test
    void testRestoreBackupRejectsHashMismatchWith409() throws Exception {
        Path targetFile = tempDir.resolve("MismatchTarget.java");
        String currentContent = "public class MismatchTarget { int v = 2; }";
        Files.writeString(targetFile, currentContent);

        Path backupDir = tempDir.resolve(".aiforge-backups");
        Files.createDirectories(backupDir);
        String backupId = "20261121-120000-001-uuid__MismatchTarget.java.bak";
        Path originalBackupFile = backupDir.resolve(backupId);
        String originalContent = "public class MismatchTarget { int v = 1; }";
        Files.writeString(originalBackupFile, originalContent);

        ProjectFileLease lease = new ProjectFileLease();
        lease.setProject(testProject);
        lease.setCanonicalRelativePath("MismatchTarget.java");
        lease.setState(ProjectFileLease.STATE_RELEASED);
        lease.setFencingToken(1L);

        when(leaseRepository.findByProjectIdAndCanonicalPathForUpdate(projectId, "MismatchTarget.java"))
                .thenReturn(Optional.of(lease));

        // Different expected hash (e.g., hash of "int v = 99")
        String wrongExpectedHash = PhysicalFileWriteTransactionExecutor.computeSha256Hex("different".getBytes(StandardCharsets.UTF_8));

        PhysicalFileWriteTransactionExecutor.PhysicalWriteSpec spec =
                new PhysicalFileWriteTransactionExecutor.PhysicalWriteSpec(
                        testUser,
                        projectId,
                        tempDir,
                        null,
                        null,
                        List.of(new PhysicalFileWriteTransactionExecutor.CanonicalFileWriteItem(
                                "MismatchTarget.java",
                                PhysicalFileWriteTransactionExecutor.WriteAction.RESTORE_BACKUP,
                                null,
                                null,
                                PhysicalFileWriteTransactionExecutor.BackupPolicy.NONE,
                                PhysicalFileWriteTransactionExecutor.ContentPolicy.RAW,
                                backupId,
                                wrongExpectedHash
                        ))
                );

        ResponseStatusException ex = assertThrows(ResponseStatusException.class, () ->
                executor.executeWriteInTransaction(spec)
        );

        assertEquals(HttpStatus.CONFLICT, ex.getStatusCode());
        assertTrue(ex.getReason().contains("Target file content has changed since the edit was applied"));

        // Target file must remain untouched
        assertEquals(currentContent, Files.readString(targetFile), "Target file must remain untouched on hash mismatch");

        // Original backup must remain intact
        assertTrue(Files.exists(originalBackupFile), "Original backup must not be deleted on mismatch");
        assertEquals(originalContent, Files.readString(originalBackupFile));

        // NO recovery backup should have been created (only the original backup file should be in the dir)
        try (var stream = Files.list(backupDir)) {
            List<Path> files = stream.toList();
            assertEquals(1, files.size(), "No recovery backup should be created on hash mismatch");
            assertEquals(originalBackupFile, files.get(0));
        }
    }

    @Test
    void testForwardWriteReturnsContentHashIncludingRestoredSecrets() throws Exception {
        Path targetFile = tempDir.resolve("SecretHashApp.java");
        String originalContent = "public class SecretHashApp { String secret = \"my_real_secret\"; int v = 1; }";
        Files.writeString(targetFile, originalContent);

        ProjectFileLease lease = new ProjectFileLease();
        lease.setProject(testProject);
        lease.setCanonicalRelativePath("SecretHashApp.java");
        lease.setState(ProjectFileLease.STATE_RELEASED);
        lease.setFencingToken(1L);

        when(leaseRepository.findByProjectIdAndCanonicalPathForUpdate(projectId, "SecretHashApp.java"))
                .thenReturn(Optional.of(lease));

        SecretProtectionService realSecretService = new SecretProtectionService();
        when(secretProtectionService.restoreSecrets(any(), any()))
                .thenAnswer(inv -> realSecretService.restoreSecrets(inv.getArgument(0), inv.getArgument(1)));

        String redacted = realSecretService.redactSecrets(originalContent);
        String proposedEdit = redacted.replace("int v = 1", "int v = 2");

        PhysicalFileWriteTransactionExecutor.PhysicalWriteSpec spec =
                new PhysicalFileWriteTransactionExecutor.PhysicalWriteSpec(
                        testUser,
                        projectId,
                        tempDir,
                        null,
                        null,
                        List.of(new PhysicalFileWriteTransactionExecutor.CanonicalFileWriteItem(
                                "SecretHashApp.java",
                                PhysicalFileWriteTransactionExecutor.WriteAction.WRITE,
                                proposedEdit.getBytes(StandardCharsets.UTF_8),
                                null,
                                PhysicalFileWriteTransactionExecutor.BackupPolicy.DURABLE,
                                PhysicalFileWriteTransactionExecutor.ContentPolicy.PRESERVE_EXISTING_SECRETS
                        ))
                );

        PhysicalFileWriteTransactionExecutor.BatchWriteResult result =
                executor.executeWriteInTransaction(spec);

        assertTrue(result.success());
        assertEquals(1, result.writtenFiles().size());
        String returnedHash = result.writtenFiles().get(0).contentHash();
        assertNotNull(returnedHash, "Content hash must be returned from forward write");

        byte[] writtenBytes = Files.readAllBytes(targetFile);
        String actualWrittenHash = PhysicalFileWriteTransactionExecutor.computeSha256Hex(writtenBytes);
        assertEquals(actualWrittenHash, returnedHash, "Returned hash must match exact final written bytes on disk");
        assertTrue(new String(writtenBytes, StandardCharsets.UTF_8).contains("my_real_secret"), "Restored secret must be in written bytes");
    }

    @Test
    void testForwardWriteWithMatchingExpectedHashSucceeds() throws Exception {
        Path targetFile = tempDir.resolve("ExpectedHashApp.java");
        String originalContent = "public class ExpectedHashApp { int version = 1; }";
        Files.writeString(targetFile, originalContent);

        ProjectFileLease lease = new ProjectFileLease();
        lease.setProject(testProject);
        lease.setCanonicalRelativePath("ExpectedHashApp.java");
        lease.setState(ProjectFileLease.STATE_RELEASED);
        lease.setFencingToken(2L);

        when(leaseRepository.findByProjectIdAndCanonicalPathForUpdate(projectId, "ExpectedHashApp.java"))
                .thenReturn(Optional.of(lease));

        String expectedHash = PhysicalFileWriteTransactionExecutor.computeSha256Hex(originalContent.getBytes(StandardCharsets.UTF_8));
        String newContent = "public class ExpectedHashApp { int version = 2; }";

        PhysicalFileWriteTransactionExecutor.PhysicalWriteSpec spec =
                new PhysicalFileWriteTransactionExecutor.PhysicalWriteSpec(
                        testUser,
                        projectId,
                        tempDir,
                        null,
                        null,
                        List.of(new PhysicalFileWriteTransactionExecutor.CanonicalFileWriteItem(
                                "ExpectedHashApp.java",
                                PhysicalFileWriteTransactionExecutor.WriteAction.WRITE,
                                newContent.getBytes(StandardCharsets.UTF_8),
                                null,
                                expectedHash
                        ))
                );

        PhysicalFileWriteTransactionExecutor.BatchWriteResult result =
                executor.executeWriteInTransaction(spec);

        assertTrue(result.success());
        assertEquals(1, result.writtenFiles().size());
        assertEquals(newContent, Files.readString(targetFile));
        String newHash = PhysicalFileWriteTransactionExecutor.computeSha256Hex(newContent.getBytes(StandardCharsets.UTF_8));
        assertEquals(newHash, result.writtenFiles().get(0).contentHash());
    }

    @Test
    void testForwardWriteWithMismatchedExpectedHashThrows409Conflict() throws Exception {
        Path targetFile = tempDir.resolve("ConflictHashApp.java");
        String originalContent = "public class ConflictHashApp { int version = 1; }";
        Files.writeString(targetFile, originalContent);

        ProjectFileLease lease = new ProjectFileLease();
        lease.setProject(testProject);
        lease.setCanonicalRelativePath("ConflictHashApp.java");
        lease.setState(ProjectFileLease.STATE_RELEASED);
        lease.setFencingToken(2L);

        when(leaseRepository.findByProjectIdAndCanonicalPathForUpdate(projectId, "ConflictHashApp.java"))
                .thenReturn(Optional.of(lease));

        String staleHash = "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef";
        String newContent = "public class ConflictHashApp { int version = 2; }";

        PhysicalFileWriteTransactionExecutor.PhysicalWriteSpec spec =
                new PhysicalFileWriteTransactionExecutor.PhysicalWriteSpec(
                        testUser,
                        projectId,
                        tempDir,
                        null,
                        null,
                        List.of(new PhysicalFileWriteTransactionExecutor.CanonicalFileWriteItem(
                                "ConflictHashApp.java",
                                PhysicalFileWriteTransactionExecutor.WriteAction.WRITE,
                                newContent.getBytes(StandardCharsets.UTF_8),
                                null,
                                staleHash
                        ))
                );

        ResponseStatusException ex = assertThrows(ResponseStatusException.class, () ->
                executor.executeWriteInTransaction(spec)
        );
        assertEquals(HttpStatus.CONFLICT, ex.getStatusCode());
        assertTrue(ex.getReason().contains("Target file content has changed"));
        assertEquals(originalContent, Files.readString(targetFile), "Disk file must remain untouched on conflict");
    }

    @Test
    void testForwardWriteWithInvalidExpectedHashThrows400BadRequest() throws Exception {
        Path targetFile = tempDir.resolve("BadHashApp.java");
        Files.writeString(targetFile, "public class BadHashApp {}");

        ProjectFileLease lease = new ProjectFileLease();
        lease.setProject(testProject);
        lease.setCanonicalRelativePath("BadHashApp.java");
        lease.setState(ProjectFileLease.STATE_RELEASED);
        lease.setFencingToken(2L);

        when(leaseRepository.findByProjectIdAndCanonicalPathForUpdate(projectId, "BadHashApp.java"))
                .thenReturn(Optional.of(lease));

        PhysicalFileWriteTransactionExecutor.PhysicalWriteSpec spec =
                new PhysicalFileWriteTransactionExecutor.PhysicalWriteSpec(
                        testUser,
                        projectId,
                        tempDir,
                        null,
                        null,
                        List.of(new PhysicalFileWriteTransactionExecutor.CanonicalFileWriteItem(
                                "BadHashApp.java",
                                PhysicalFileWriteTransactionExecutor.WriteAction.WRITE,
                                "new content".getBytes(StandardCharsets.UTF_8),
                                null,
                                "invalid-non-hex-hash"
                        ))
                );

        ResponseStatusException ex = assertThrows(ResponseStatusException.class, () ->
                executor.executeWriteInTransaction(spec)
        );
        assertEquals(HttpStatus.BAD_REQUEST, ex.getStatusCode());
        assertTrue(ex.getReason().contains("Malformed expectedCurrentHash"));
    }
}
