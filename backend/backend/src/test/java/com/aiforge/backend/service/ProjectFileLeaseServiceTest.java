package com.aiforge.backend.service;

import com.aiforge.backend.dto.*;
import com.aiforge.backend.entity.AgentTask;
import com.aiforge.backend.entity.Project;
import com.aiforge.backend.entity.ProjectFileLease;
import com.aiforge.backend.entity.User;
import com.aiforge.backend.exception.FileLeaseConflictException;
import com.aiforge.backend.repository.AgentTaskRepository;
import com.aiforge.backend.repository.ProjectFileLeaseRepository;
import com.aiforge.backend.repository.ProjectRepository;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;
import com.aiforge.backend.repository.AgentTaskActionRepository;

import java.lang.reflect.Proxy;
import java.text.Normalizer;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

import static org.junit.jupiter.api.Assertions.*;

public class ProjectFileLeaseServiceTest {

    private ProjectFileLeaseService leaseService;
    private ProjectFileLeaseRepository leaseRepository;
    private ProjectRepository projectRepository;
    private AgentTaskRepository taskRepository;

    private final Map<String, ProjectFileLease> leaseStore = new ConcurrentHashMap<>();
    private final Map<String, Project> projectStore = new ConcurrentHashMap<>();
    private final Map<String, AgentTask> taskStore = new ConcurrentHashMap<>();
    private final java.util.concurrent.atomic.AtomicInteger scopedLookupCount = new java.util.concurrent.atomic.AtomicInteger();
    private final java.util.concurrent.atomic.AtomicInteger scopedLockLookupCount = new java.util.concurrent.atomic.AtomicInteger();
    private final java.util.concurrent.atomic.AtomicInteger fallbackLookupCount = new java.util.concurrent.atomic.AtomicInteger();
    private final List<String> executionOrder = Collections.synchronizedList(new ArrayList<>());
    private java.util.function.Supplier<Instant> clockSupplier = Instant::now;
    private Runnable lockTimeoutAction = () -> {};

    private User testUser;
    private Project testProject;
    private AgentTask testTask;

    private static final String TEST_USER_EMAIL = "developer@aiforge.com";
    private static final Long TEST_PROJECT_ID = 100L;
    private static final String TEST_TASK_ID = "task-alpha-1234";
    private static final String TEST_WORKER_ID = "worker-pool-node-1";

    @BeforeEach
    void setUp() {
        leaseStore.clear();
        projectStore.clear();
        taskStore.clear();
        scopedLookupCount.set(0);
        scopedLockLookupCount.set(0);
        fallbackLookupCount.set(0);
        executionOrder.clear();
        clockSupplier = Instant::now;
        lockTimeoutAction = () -> {};

        testUser = new User();
        testUser.setId(1L);
        testUser.setEmail(TEST_USER_EMAIL);

        testProject = new Project();
        testProject.setId(TEST_PROJECT_ID);
        testProject.setName("AIForge Core");
        testProject.setProjectPath("C:/workspace/aiforge");
        testProject.setUserEmail(TEST_USER_EMAIL);
        projectStore.put(TEST_PROJECT_ID + ":" + TEST_USER_EMAIL, testProject);

        testTask = new AgentTask();
        testTask.setTaskId(TEST_TASK_ID);
        testTask.setUser(testUser);
        testTask.setProject(testProject);
        testTask.setStatus("running");
        testTask.setWorkerId(TEST_WORKER_ID);
        testTask.setLeaseExpiresAt(Instant.now().plusSeconds(3600));
        taskStore.put(TEST_TASK_ID + ":" + testUser.getId(), testTask);

        // In-memory dynamic proxy for ProjectFileLeaseRepository
        leaseRepository = (ProjectFileLeaseRepository) Proxy.newProxyInstance(
                ProjectFileLeaseRepository.class.getClassLoader(),
                new Class<?>[]{ProjectFileLeaseRepository.class},
                (proxy, method, args) -> {
                    if (method.isDefault()) {
                        return java.lang.reflect.InvocationHandler.invokeDefault(proxy, method, args);
                    }
                    String name = method.getName();
                    if ("setLockTimeout".equals(name)) {
                        executionOrder.add("setLockTimeout");
                        lockTimeoutAction.run();
                        return null;
                    }
                    if ("getPostgresClockTimestamp".equals(name)) {
                        executionOrder.add("getPostgresClockTimestamp");
                        return clockSupplier.get();
                    }
                    if ("insertEmptyRowIfMissing".equals(name)) {
                        Long pId = (Long) args[0];
                        String path = (String) args[1];
                        String key = pId + ":" + path;
                        leaseStore.putIfAbsent(key, new ProjectFileLease(
                                testProject,
                                path,
                                "",
                                "",
                                0L,
                                ProjectFileLease.STATE_RELEASED,
                                Instant.now(),
                                Instant.now(),
                                Instant.now(),
                                Instant.now()
                        ));
                        return 1;
                    }
                    if ("findByProjectIdAndCanonicalPathForUpdate".equals(name) ||
                        "findByProjectIdAndCanonicalRelativePath".equals(name)) {
                        if ("findByProjectIdAndCanonicalPathForUpdate".equals(name)) {
                            executionOrder.add("fileRowLock:" + args[1]);
                        }
                        Long pId = (Long) args[0];
                        String path = (String) args[1];
                        String key = pId + ":" + path;
                        return Optional.ofNullable(leaseStore.get(key));
                    }
                    if ("findHeldByProjectIdAndTaskIdForUpdate".equals(name)) {
                        Long pId = (Long) args[0];
                        String tId = (String) args[1];
                        List<ProjectFileLease> matching = leaseStore.values().stream()
                                .filter(l -> l.getProject() != null && Objects.equals(l.getProject().getId(), pId))
                                .filter(l -> Objects.equals(l.getTaskId(), tId))
                                .filter(l -> ProjectFileLease.STATE_HELD.equals(l.getState()))
                                .sorted(Comparator.comparing(ProjectFileLease::getCanonicalRelativePath))
                                .toList();
                        for (ProjectFileLease l : matching) {
                            executionOrder.add("fileRowLock:" + l.getCanonicalRelativePath());
                        }
                        return matching;
                    }
                    if ("save".equals(name) || "saveAndFlush".equals(name)) {
                        ProjectFileLease lease = (ProjectFileLease) args[0];
                        String key = lease.getProject().getId() + ":" + lease.getCanonicalRelativePath();
                        leaseStore.put(key, lease);
                        return lease;
                    }
                    return null;
                }
        );

        // In-memory dynamic proxy for ProjectRepository
        projectRepository = (ProjectRepository) Proxy.newProxyInstance(
                ProjectRepository.class.getClassLoader(),
                new Class<?>[]{ProjectRepository.class},
                (proxy, method, args) -> {
                    if ("findByIdAndUserEmail".equals(method.getName())) {
                        Long pId = (Long) args[0];
                        String email = (String) args[1];
                        return Optional.ofNullable(projectStore.get(pId + ":" + email));
                    }
                    return null;
                }
        );

        // In-memory dynamic proxy for AgentTaskRepository
        taskRepository = (AgentTaskRepository) Proxy.newProxyInstance(
                AgentTaskRepository.class.getClassLoader(),
                new Class<?>[]{AgentTaskRepository.class},
                (proxy, method, args) -> {
                    if ("findByTaskIdAndUser_Id".equals(method.getName())) {
                        fallbackLookupCount.incrementAndGet();
                        String taskId = (String) args[0];
                        Long userId = (Long) args[1];
                        return Optional.ofNullable(taskStore.get(taskId + ":" + userId));
                    }
                    if ("findByTaskIdAndUser_IdAndProject_Id".equals(method.getName())) {
                        scopedLookupCount.incrementAndGet();
                        String taskId = (String) args[0];
                        Long userId = (Long) args[1];
                        Long pId = (Long) args[2];
                        AgentTask task = taskStore.get(taskId + ":" + userId);
                        if (task != null && task.getProject() != null && task.getProject().getId().equals(pId)) {
                            return Optional.of(task);
                        }
                        return Optional.empty();
                    }
                    if ("findByTaskIdAndUser_IdAndProject_IdForUpdate".equals(method.getName())) {
                        scopedLockLookupCount.incrementAndGet();
                        executionOrder.add("taskRowLock");
                        String taskId = (String) args[0];
                        Long userId = (Long) args[1];
                        Long pId = (Long) args[2];
                        AgentTask task = taskStore.get(taskId + ":" + userId);
                        if (task != null && task.getProject() != null && task.getProject().getId().equals(pId)) {
                            return Optional.of(task);
                        }
                        return Optional.empty();
                    }
                    if ("save".equals(method.getName())) {
                        AgentTask task = (AgentTask) args[0];
                        taskStore.put(task.getTaskId() + ":" + task.getUser().getId(), task);
                        return task;
                    }
                    if ("findAllByUser_IdAndStatusInOrderByCreatedAtDesc".equals(method.getName())) {
                        return new ArrayList<>();
                    }
                    return null;
                }
        );

        leaseService = new ProjectFileLeaseService(leaseRepository, projectRepository, taskRepository);
    }

    // =========================================================================
    // ACQUISITION TESTS
    // =========================================================================

    @Test
    void testAcquire_FirstAcquisitionReturnsToken1() {
        FileLeaseAcquireRequest request = new FileLeaseAcquireRequest(
                TEST_TASK_ID,
                TEST_WORKER_ID,
                List.of("src/main/App.java"),
                60
        );

        FileLeaseResponse response = leaseService.acquireLeases(testUser, TEST_PROJECT_ID, request);

        assertTrue(response.success());
        assertEquals(1, response.leases().size());
        FileLeaseDto lease = response.leases().get(0);
        assertEquals("src/main/app.java", lease.path());
        assertEquals(1L, lease.fencingToken(), "First acquisition must start at fencing_token = 1");
        assertEquals(ProjectFileLease.STATE_HELD, lease.state());
        assertNotNull(lease.acquiredAt());
        assertNotNull(lease.leaseExpiresAt());
    }

    @Test
    void testAcquire_SameOwnerRetainsFencingToken() {
        FileLeaseAcquireRequest request1 = new FileLeaseAcquireRequest(
                TEST_TASK_ID,
                TEST_WORKER_ID,
                List.of("src/main/App.java"),
                60
        );
        FileLeaseResponse response1 = leaseService.acquireLeases(testUser, TEST_PROJECT_ID, request1);
        long initialToken = response1.leases().get(0).fencingToken();
        assertEquals(1L, initialToken);

        // Same active owner acquires again (idempotent reacquisition)
        FileLeaseAcquireRequest request2 = new FileLeaseAcquireRequest(
                TEST_TASK_ID,
                TEST_WORKER_ID,
                List.of("src/main/App.java"),
                120
        );
        FileLeaseResponse response2 = leaseService.acquireLeases(testUser, TEST_PROJECT_ID, request2);

        assertEquals(1, response2.leases().size());
        assertEquals(initialToken, response2.leases().get(0).fencingToken(),
                "Same active owner must retain existing fencing token on reacquisition");
        assertEquals(ProjectFileLease.STATE_HELD, response2.leases().get(0).state());
    }

    @Test
    void testAcquire_ConflictWithDifferentActiveWorker_ThrowsConflictException() {
        // First worker acquires
        FileLeaseAcquireRequest request1 = new FileLeaseAcquireRequest(
                TEST_TASK_ID,
                TEST_WORKER_ID,
                List.of("src/main/App.java"),
                60
        );
        leaseService.acquireLeases(testUser, TEST_PROJECT_ID, request1);

        // Register second task/worker
        String otherTaskId = "task-beta-5678";
        String otherWorkerId = "worker-pool-node-2";
        AgentTask otherTask = new AgentTask();
        otherTask.setTaskId(otherTaskId);
        otherTask.setUser(testUser);
        otherTask.setProject(testProject);
        otherTask.setStatus("running");
        otherTask.setWorkerId(otherWorkerId);
        otherTask.setLeaseExpiresAt(Instant.now().plusSeconds(3600));
        taskStore.put(otherTaskId + ":" + testUser.getId(), otherTask);

        // Second worker attempts acquisition of same file
        FileLeaseAcquireRequest conflictRequest = new FileLeaseAcquireRequest(
                otherTaskId,
                otherWorkerId,
                List.of("src/main/App.java"),
                60
        );

        FileLeaseConflictException ex = assertThrows(FileLeaseConflictException.class, () ->
                leaseService.acquireLeases(testUser, TEST_PROJECT_ID, conflictRequest)
        );

        assertEquals("src/main/app.java", ex.getConflictPath());
        assertEquals(TEST_TASK_ID, ex.getActiveTaskId());
        assertEquals(TEST_WORKER_ID, ex.getActiveWorkerId());
    }

    @Test
    void testAcquire_ExpiredLeaseIncrementsToken() {
        // Manually place an expired lease in store
        String path = "src/main/app.java";
        ProjectFileLease expiredLease = new ProjectFileLease(
                testProject,
                path,
                "old-task",
                "old-worker",
                5L,
                ProjectFileLease.STATE_HELD,
                Instant.now().minusSeconds(300),
                Instant.now().minusSeconds(100), // expired!
                Instant.now().minusSeconds(300),
                Instant.now().minusSeconds(100)
        );
        leaseStore.put(TEST_PROJECT_ID + ":" + path, expiredLease);

        // New worker acquires the expired lease
        FileLeaseAcquireRequest request = new FileLeaseAcquireRequest(
                TEST_TASK_ID,
                TEST_WORKER_ID,
                List.of(path),
                60
        );

        FileLeaseResponse response = leaseService.acquireLeases(testUser, TEST_PROJECT_ID, request);

        assertEquals(1, response.leases().size());
        assertEquals(6L, response.leases().get(0).fencingToken(),
                "Acquiring an expired lease must increment fencing token (from 5 to 6)");
        assertEquals(ProjectFileLease.STATE_HELD, response.leases().get(0).state());
        assertEquals(TEST_TASK_ID, leaseStore.get(TEST_PROJECT_ID + ":" + path).getTaskId());
    }

    @Test
    void testAcquire_ReleasedLeaseIncrementsToken() {
        // Manually place a released lease with token 3
        String path = "src/main/app.java";
        ProjectFileLease releasedLease = new ProjectFileLease(
                testProject,
                path,
                TEST_TASK_ID,
                TEST_WORKER_ID,
                3L,
                ProjectFileLease.STATE_RELEASED,
                Instant.now().minusSeconds(100),
                Instant.now().plusSeconds(500),
                Instant.now().minusSeconds(100),
                Instant.now().minusSeconds(10)
        );
        leaseStore.put(TEST_PROJECT_ID + ":" + path, releasedLease);

        FileLeaseAcquireRequest request = new FileLeaseAcquireRequest(
                TEST_TASK_ID,
                TEST_WORKER_ID,
                List.of(path),
                60
        );

        FileLeaseResponse response = leaseService.acquireLeases(testUser, TEST_PROJECT_ID, request);

        assertEquals(1, response.leases().size());
        assertEquals(4L, response.leases().get(0).fencingToken(),
                "Acquiring a released lease must increment fencing token (from 3 to 4)");
        assertEquals(ProjectFileLease.STATE_HELD, response.leases().get(0).state());
    }

    @Test
    void testAcquire_DeterministicOrdering() {
        FileLeaseAcquireRequest request = new FileLeaseAcquireRequest(
                TEST_TASK_ID,
                TEST_WORKER_ID,
                List.of("src/z.txt", "src/a.txt", "src/m.txt"),
                60
        );

        FileLeaseResponse response = leaseService.acquireLeases(testUser, TEST_PROJECT_ID, request);

        assertEquals(3, response.leases().size());
        assertEquals("src/a.txt", response.leases().get(0).path());
        assertEquals("src/m.txt", response.leases().get(1).path());
        assertEquals("src/z.txt", response.leases().get(2).path());
    }

    @Test
    void testAcquire_BatchConflictAbortsEntireBatch() {
        // Conflict on "src/m.txt" held by another active worker
        String otherTaskId = "task-beta";
        String otherWorkerId = "worker-beta";
        ProjectFileLease conflicting = new ProjectFileLease(
                testProject,
                "src/m.txt",
                otherTaskId,
                otherWorkerId,
                1L,
                ProjectFileLease.STATE_HELD,
                Instant.now(),
                Instant.now().plusSeconds(300),
                Instant.now(),
                Instant.now()
        );
        leaseStore.put(TEST_PROJECT_ID + ":src/m.txt", conflicting);

        FileLeaseAcquireRequest request = new FileLeaseAcquireRequest(
                TEST_TASK_ID,
                TEST_WORKER_ID,
                List.of("src/a.txt", "src/m.txt", "src/z.txt"),
                60
        );

        assertThrows(FileLeaseConflictException.class, () ->
                leaseService.acquireLeases(testUser, TEST_PROJECT_ID, request)
        );
    }

    // =========================================================================
    // RENEWAL TESTS
    // =========================================================================

    @Test
    void testRenew_SuccessPreservesFencingToken() {
        FileLeaseAcquireRequest acquireReq = new FileLeaseAcquireRequest(
                TEST_TASK_ID,
                TEST_WORKER_ID,
                List.of("src/main/App.java"),
                60
        );
        FileLeaseResponse acquireRes = leaseService.acquireLeases(testUser, TEST_PROJECT_ID, acquireReq);
        long token = acquireRes.leases().get(0).fencingToken();

        FileLeaseRenewRequest renewReq = new FileLeaseRenewRequest(
                TEST_TASK_ID,
                TEST_WORKER_ID,
                List.of(new FileLeaseTokenItem("src/main/App.java", token)),
                120
        );

        FileLeaseResponse renewRes = leaseService.renewLeases(testUser, TEST_PROJECT_ID, renewReq);

        assertTrue(renewRes.success());
        assertEquals(1, renewRes.leases().size());
        assertEquals(token, renewRes.leases().get(0).fencingToken(), "Renewal must preserve fencing token");
        assertEquals(ProjectFileLease.STATE_HELD, renewRes.leases().get(0).state());
    }

    @Test
    void testRenew_ExpiredLeaseFails() {
        String path = "src/main/app.java";
        ProjectFileLease expiredLease = new ProjectFileLease(
                testProject,
                path,
                TEST_TASK_ID,
                TEST_WORKER_ID,
                1L,
                ProjectFileLease.STATE_HELD,
                Instant.now().minusSeconds(200),
                Instant.now().minusSeconds(10), // expired
                Instant.now().minusSeconds(200),
                Instant.now().minusSeconds(10)
        );
        leaseStore.put(TEST_PROJECT_ID + ":" + path, expiredLease);

        FileLeaseRenewRequest renewReq = new FileLeaseRenewRequest(
                TEST_TASK_ID,
                TEST_WORKER_ID,
                List.of(new FileLeaseTokenItem(path, 1L)),
                60
        );

        assertThrows(FileLeaseConflictException.class, () ->
                leaseService.renewLeases(testUser, TEST_PROJECT_ID, renewReq)
        );
    }

    @Test
    void testRenew_StaleFencingTokenFails() {
        FileLeaseAcquireRequest acquireReq = new FileLeaseAcquireRequest(
                TEST_TASK_ID,
                TEST_WORKER_ID,
                List.of("src/main/App.java"),
                60
        );
        FileLeaseResponse acquireRes = leaseService.acquireLeases(testUser, TEST_PROJECT_ID, acquireReq);
        long validToken = acquireRes.leases().get(0).fencingToken();

        // Stale token 999
        FileLeaseRenewRequest renewReq = new FileLeaseRenewRequest(
                TEST_TASK_ID,
                TEST_WORKER_ID,
                List.of(new FileLeaseTokenItem("src/main/App.java", validToken + 999L)),
                60
        );

        assertThrows(FileLeaseConflictException.class, () ->
                leaseService.renewLeases(testUser, TEST_PROJECT_ID, renewReq)
        );
    }

    // =========================================================================
    // RELEASE TESTS
    // =========================================================================

    @Test
    void testRelease_SuccessMarksReleasedAndNeverDeletesRow() {
        FileLeaseAcquireRequest acquireReq = new FileLeaseAcquireRequest(
                TEST_TASK_ID,
                TEST_WORKER_ID,
                List.of("src/main/App.java"),
                60
        );
        FileLeaseResponse acquireRes = leaseService.acquireLeases(testUser, TEST_PROJECT_ID, acquireReq);
        long token = acquireRes.leases().get(0).fencingToken();

        FileLeaseReleaseRequest releaseReq = new FileLeaseReleaseRequest(
                TEST_TASK_ID,
                TEST_WORKER_ID,
                List.of(new FileLeaseTokenItem("src/main/App.java", token))
        );

        FileLeaseResponse releaseRes = leaseService.releaseLeases(testUser, TEST_PROJECT_ID, releaseReq);

        assertTrue(releaseRes.success());
        assertEquals(1, releaseRes.leases().size());
        assertEquals(ProjectFileLease.STATE_RELEASED, releaseRes.leases().get(0).state());

        // Verify row still exists in database/store and was NOT deleted
        ProjectFileLease stored = leaseStore.get(TEST_PROJECT_ID + ":src/main/app.java");
        assertNotNull(stored, "Lease row must never be deleted on release");
        assertEquals(ProjectFileLease.STATE_RELEASED, stored.getState());
        assertEquals(token, stored.getFencingToken(), "Fencing token must be preserved on release");
    }

    @Test
    void testRelease_StaleTokenFails() {
        FileLeaseAcquireRequest acquireReq = new FileLeaseAcquireRequest(
                TEST_TASK_ID,
                TEST_WORKER_ID,
                List.of("src/main/App.java"),
                60
        );
        FileLeaseResponse acquireRes = leaseService.acquireLeases(testUser, TEST_PROJECT_ID, acquireReq);
        long validToken = acquireRes.leases().get(0).fencingToken();

        FileLeaseReleaseRequest releaseReq = new FileLeaseReleaseRequest(
                TEST_TASK_ID,
                TEST_WORKER_ID,
                List.of(new FileLeaseTokenItem("src/main/App.java", validToken + 10L))
        );

        assertThrows(FileLeaseConflictException.class, () ->
                leaseService.releaseLeases(testUser, TEST_PROJECT_ID, releaseReq)
        );
    }

    // =========================================================================
    // SECURITY TESTS
    // =========================================================================

    @Test
    void testSecurity_ProjectNotOwnedThrowsNotFound() {
        FileLeaseAcquireRequest request = new FileLeaseAcquireRequest(
                TEST_TASK_ID,
                TEST_WORKER_ID,
                List.of("src/main/App.java"),
                60
        );

        assertThrows(ResponseStatusException.class, () ->
                leaseService.acquireLeases(testUser, 999999L, request) // wrong project id
        );
    }

    @Test
    void testSecurity_TaskNotOwnedThrowsNotFound() {
        FileLeaseAcquireRequest request = new FileLeaseAcquireRequest(
                "non-existent-task",
                TEST_WORKER_ID,
                List.of("src/main/App.java"),
                60
        );

        assertThrows(ResponseStatusException.class, () ->
                leaseService.acquireLeases(testUser, TEST_PROJECT_ID, request)
        );
    }

    @Test
    void testSecurity_WorkerMismatchThrowsForbidden() {
        FileLeaseAcquireRequest request = new FileLeaseAcquireRequest(
                TEST_TASK_ID,
                "imposter-worker-99", // does not match testTask's workerId
                List.of("src/main/App.java"),
                60
        );

        assertThrows(ResponseStatusException.class, () ->
                leaseService.acquireLeases(testUser, TEST_PROJECT_ID, request)
        );
    }

    @Test
    void testSecurity_ExpiredTaskLeaseThrowsForbidden() {
        testTask.setLeaseExpiresAt(Instant.now().minusSeconds(60)); // expired task lease

        FileLeaseAcquireRequest request = new FileLeaseAcquireRequest(
                TEST_TASK_ID,
                TEST_WORKER_ID,
                List.of("src/main/App.java"),
                60
        );

        assertThrows(ResponseStatusException.class, () ->
                leaseService.acquireLeases(testUser, TEST_PROJECT_ID, request)
        );
    }

    @Test
    void testSecurity_TaskStatusEligibility() {
        FileLeaseAcquireRequest request = new FileLeaseAcquireRequest(
                TEST_TASK_ID,
                TEST_WORKER_ID,
                List.of("src/main/App.java"),
                60
        );

        // Eligible status: strictly 'running'
        testTask.setStatus("running");
        assertDoesNotThrow(() -> leaseService.acquireLeases(testUser, TEST_PROJECT_ID, request));

        // Ineligible statuses: queued, paused, waiting_user, completed, failed, cancelled
        for (String ineligible : List.of("queued", "paused", "waiting_user", "completed", "failed", "cancelled")) {
            testTask.setStatus(ineligible);
            assertThrows(ResponseStatusException.class, () ->
                    leaseService.acquireLeases(testUser, TEST_PROJECT_ID, request),
                    "Status '" + ineligible + "' must be rejected with 403 Forbidden"
            );
        }
    }

    @Test
    void testRepositoryDeletionMethodsProhibited() {
        assertThrows(UnsupportedOperationException.class, () -> leaseRepository.delete(new ProjectFileLease()));
        assertThrows(UnsupportedOperationException.class, () -> leaseRepository.deleteById(1L));
        assertThrows(UnsupportedOperationException.class, () -> leaseRepository.deleteAll());
        assertThrows(UnsupportedOperationException.class, () -> leaseRepository.deleteAll(List.of()));
        assertThrows(UnsupportedOperationException.class, () -> leaseRepository.deleteAllById(List.of(1L)));
        assertThrows(UnsupportedOperationException.class, () -> leaseRepository.deleteAllInBatch());
        assertThrows(UnsupportedOperationException.class, () -> leaseRepository.deleteAllInBatch(List.of()));
        assertThrows(UnsupportedOperationException.class, () -> leaseRepository.deleteAllByIdInBatch(List.of(1L)));
        assertThrows(UnsupportedOperationException.class, () -> leaseRepository.deleteInBatch(List.of()));
    }

    // =========================================================================
    // PATH CANONICALIZATION TESTS
    // =========================================================================

    @Test
    void testPathCanonicalization_CaseSensitivityPolicy() {
        // On case-sensitive filesystems (Linux/POSIX), casing MUST be preserved to prevent collapsing distinct files
        assertEquals("src/Main/App.java", ProjectFileLeaseService.canonicalizePath("src\\Main\\App.java", false));
        assertEquals("src/main/app.java", ProjectFileLeaseService.canonicalizePath("src/main/app.java", false));
        assertNotEquals(
                ProjectFileLeaseService.canonicalizePath("src/Main/App.java", false),
                ProjectFileLeaseService.canonicalizePath("src/main/app.java", false),
                "Case-sensitive filesystems must NOT collapse distinct case paths"
        );

        // On case-insensitive filesystems (Windows, macOS), lowercasing ensures identical lease identity
        assertEquals("src/main/app.java", ProjectFileLeaseService.canonicalizePath("src\\Main\\App.java", true));
        assertEquals(
                ProjectFileLeaseService.canonicalizePath("src/Main/App.java", true),
                ProjectFileLeaseService.canonicalizePath("src/main/app.java", true),
                "Case-insensitive filesystems must collapse case variations to the same lease"
        );

        // Filesystem detection parity with ProjectFileSidecarLock
        assertEquals(
                ProjectFileSidecarLock.isCaseInsensitiveFileSystem(),
                ProjectFileLeaseService.isCaseInsensitiveFileSystem(),
                "Filesystem case sensitivity detection must match ProjectFileSidecarLock"
        );
    }

    @Test
    void testPathCanonicalization_OperatingSystemDetectionAndDefaultBehavior() {
        String originalOs = System.getProperty("os.name");
        try {
            // 1. Windows 11
            System.setProperty("os.name", "Windows 11");
            assertTrue(ProjectFileLeaseService.isCaseInsensitiveFileSystem(), "Windows 11 must be case-insensitive");
            assertEquals(
                    ProjectFileSidecarLock.isCaseInsensitiveFileSystem(),
                    ProjectFileLeaseService.isCaseInsensitiveFileSystem(),
                    "Parity with ProjectFileSidecarLock on Windows 11"
            );
            assertEquals("src/main/app.java", ProjectFileLeaseService.canonicalizePath("src/Main/App.java"));
            assertEquals("src/main/app.java", ProjectFileLeaseService.canonicalizePath("SRC/MAIN/APP.JAVA"));
            assertEquals(
                    ProjectFileLeaseService.canonicalizePath("src/Main/App.java"),
                    ProjectFileLeaseService.canonicalizePath("src/main/app.java"),
                    "Windows 11 default canonicalization must collapse case variations"
            );
            assertEquals(
                    ProjectFileSidecarLock.canonicalizePath("src/Main/App.java"),
                    ProjectFileLeaseService.canonicalizePath("src/Main/App.java"),
                    "Windows 11 default canonicalization must match ProjectFileSidecarLock"
            );

            // 2. Mac OS X
            System.setProperty("os.name", "Mac OS X");
            assertTrue(ProjectFileLeaseService.isCaseInsensitiveFileSystem(), "Mac OS X must be case-insensitive");
            assertEquals(
                    ProjectFileSidecarLock.isCaseInsensitiveFileSystem(),
                    ProjectFileLeaseService.isCaseInsensitiveFileSystem(),
                    "Parity with ProjectFileSidecarLock on Mac OS X"
            );
            assertEquals("src/main/app.java", ProjectFileLeaseService.canonicalizePath("src/Main/App.java"));
            assertEquals("src/main/app.java", ProjectFileLeaseService.canonicalizePath("SRC/MAIN/APP.JAVA"));
            assertEquals(
                    ProjectFileLeaseService.canonicalizePath("src/Main/App.java"),
                    ProjectFileLeaseService.canonicalizePath("src/main/app.java"),
                    "Mac OS X default canonicalization must collapse case variations"
            );
            assertEquals(
                    ProjectFileSidecarLock.canonicalizePath("src/Main/App.java"),
                    ProjectFileLeaseService.canonicalizePath("src/Main/App.java"),
                    "Mac OS X default canonicalization must match ProjectFileSidecarLock"
            );

            // 3. Linux
            System.setProperty("os.name", "Linux");
            assertFalse(ProjectFileLeaseService.isCaseInsensitiveFileSystem(), "Linux must be case-sensitive");
            assertEquals(
                    ProjectFileSidecarLock.isCaseInsensitiveFileSystem(),
                    ProjectFileLeaseService.isCaseInsensitiveFileSystem(),
                    "Parity with ProjectFileSidecarLock on Linux"
            );
            assertEquals("src/Main/App.java", ProjectFileLeaseService.canonicalizePath("src/Main/App.java"));
            assertEquals("SRC/MAIN/APP.JAVA", ProjectFileLeaseService.canonicalizePath("SRC/MAIN/APP.JAVA"));
            assertNotEquals(
                    ProjectFileLeaseService.canonicalizePath("src/Main/App.java"),
                    ProjectFileLeaseService.canonicalizePath("src/main/app.java"),
                    "Linux must preserve path casing under default canonicalization"
            );
            assertEquals(
                    ProjectFileSidecarLock.canonicalizePath("src/Main/App.java"),
                    ProjectFileLeaseService.canonicalizePath("src/Main/App.java"),
                    "Linux default canonicalization must match ProjectFileSidecarLock"
            );
        } finally {
            if (originalOs != null) {
                System.setProperty("os.name", originalOs);
            } else {
                System.clearProperty("os.name");
            }
        }
    }

    @Test
    void testPathCanonicalization_TraversalsAndFormatting() {
        String canonicalTarget = "src/main/app.java";
        String[] testCases = new String[]{
                "src/main/App.java",
                "SRC/MAIN/APP.JAVA",
                ".\\src\\main\\App.java",
                "src//main///App.java",
                "./src/./main/App.java",
                "src/main/App.java/",
                "src/main/App.java/.",
                "  src///main//App.java  "
        };

        for (String path : testCases) {
            String canonical = ProjectFileLeaseService.canonicalizePath(path, true);
            assertEquals(canonicalTarget, canonical, "Canonical path mismatch for: " + path);
            assertEquals(
                    ProjectFileSidecarLock.canonicalizePath(path, true),
                    canonical,
                    "ProjectFileLeaseService canonical path must match ProjectFileSidecarLock for: " + path
            );
        }

        // Unicode NFC parity test
        String cafeNfc = "src/main/caf\u00e9.txt";
        String cafeNfd = Normalizer.normalize(cafeNfc, Normalizer.Form.NFD);

        assertEquals("src/main/caf\u00e9.txt", ProjectFileLeaseService.canonicalizePath(cafeNfc, true));
        assertEquals("src/main/caf\u00e9.txt", ProjectFileLeaseService.canonicalizePath(cafeNfd, true));
        assertEquals("src/main/caf\u00e9.txt", ProjectFileLeaseService.canonicalizePath(cafeNfc, false));
        assertEquals("src/main/caf\u00e9.txt", ProjectFileLeaseService.canonicalizePath(cafeNfd, false));
        assertEquals(
                ProjectFileSidecarLock.canonicalizePath(cafeNfd, true),
                ProjectFileLeaseService.canonicalizePath(cafeNfd, true),
                "Unicode NFC normalization must match ProjectFileSidecarLock"
        );
    }

    @Test
    void testPathCanonicalization_RejectsAbsoluteRootedAndDevicePaths() {
        // Path traversal rejection
        assertThrows(IllegalArgumentException.class, () -> ProjectFileLeaseService.canonicalizePath("../secret.txt", true));
        assertThrows(IllegalArgumentException.class, () -> ProjectFileLeaseService.canonicalizePath("src/../../secret.txt", true));
        assertThrows(IllegalArgumentException.class, () -> ProjectFileLeaseService.canonicalizePath(null, true));
        assertThrows(IllegalArgumentException.class, () -> ProjectFileLeaseService.canonicalizePath("", true));
        assertThrows(IllegalArgumentException.class, () -> ProjectFileLeaseService.canonicalizePath("   ", true));

        // Absolute, rooted, UNC, drive-letter, and device namespace path rejections
        String[] prohibitedPaths = new String[]{
                // POSIX absolute
                "/etc/passwd",
                "/var/log/syslog",
                "/src/main/App.java/",
                // Windows root-relative
                "\\Windows\\win.ini",
                "\\boot.ini",
                // UNC
                "\\\\server\\share\\file.txt",
                "\\\\127.0.0.1\\c$\\secret.txt",
                // Forward-slash UNC/rooted
                "//server/share/file.txt",
                "//localhost/share/file.txt",
                // Windows drive absolute
                "C:\\Windows\\win.ini",
                "C:/Windows/win.ini",
                "C:/Windows/system32",
                "D:\\projects\\file.txt",
                "d:/projects/file.txt",
                // Windows device namespaces
                "\\\\?\\C:\\Windows\\win.ini",
                "\\\\?\\UNC\\server\\share\\file.txt",
                "\\\\.\\COM1",
                "\\\\.\\pipe\\test",
                "//?/C:/Windows/win.ini",
                "//./COM1",
                // Disguised absolute / rooted paths behind ./
                ".//etc/passwd",
                ".\\\\Windows\\win.ini",
                ".\\C:\\Windows\\win.ini",
                "./C:/Windows/win.ini",
                // Empty / root directory dot
                ".",
                "./",
                ".\\"
        };

        for (String path : prohibitedPaths) {
            assertThrows(IllegalArgumentException.class,
                    () -> ProjectFileLeaseService.canonicalizePath(path, true),
                    "Expected rejection for path (case-insensitive): " + path);
            assertThrows(IllegalArgumentException.class,
                    () -> ProjectFileLeaseService.canonicalizePath(path, false),
                    "Expected rejection for path (case-sensitive): " + path);
            assertThrows(IllegalArgumentException.class,
                    () -> ProjectFileSidecarLock.canonicalizePath(path, true),
                    "Expected parity rejection from ProjectFileSidecarLock for: " + path);
        }
    }

    // =========================================================================
    // SECURITY REGRESSION TESTS: PROJECT-SCOPED TASK ASSOCIATION
    // =========================================================================

    @Test
    void testSecurityRegression_SameUserCorrectTaskAndProject_Allowed() {
        // Authenticated user owns project 100, task is associated with project 100 -> Allowed
        AgentTask result = leaseService.verifyAccessAndTaskLease(testUser, TEST_PROJECT_ID, TEST_TASK_ID, TEST_WORKER_ID);
        assertNotNull(result);
        assertEquals(TEST_TASK_ID, result.getTaskId());
        assertEquals(TEST_PROJECT_ID, result.getProject().getId());

        // Verify primary scoped locking query was called and non-locking fallback was NOT called
        assertEquals(1, scopedLockLookupCount.get(), "Scoped locking query findByTaskIdAndUser_IdAndProject_IdForUpdate must be invoked for authorization");
        assertEquals(0, fallbackLookupCount.get(), "Fallback lookup must NOT be invoked when primary scoped lock query succeeds");
    }

    @Test
    void testSecurityRegression_SameUserTaskAWithProjectB_Rejected() {
        // User owns both projects (100 and 200). Task is associated with project 100.
        // Attempting file lease on project 200 with Task 100 must be rejected with 403 Forbidden.
        Project projectB = new Project();
        projectB.setId(200L);
        projectB.setName("Project Beta");
        projectB.setProjectPath("C:/workspace/beta");
        projectB.setUserEmail(TEST_USER_EMAIL);
        projectStore.put("200:" + TEST_USER_EMAIL, projectB);

        ResponseStatusException ex = assertThrows(ResponseStatusException.class, () ->
                leaseService.verifyAccessAndTaskLease(testUser, 200L, TEST_TASK_ID, TEST_WORKER_ID)
        );
        assertEquals(HttpStatus.FORBIDDEN, ex.getStatusCode());
        assertEquals(1, scopedLockLookupCount.get(), "Scoped locking lookup was invoked");
        assertEquals(0, fallbackLookupCount.get(), "Non-locking fallback lookup must NOT be used");
    }

    @Test
    void testSecurityRegression_DifferentUsersProject_Rejected() {
        // Project 300 belongs to a different user. Authenticated user attempting access is rejected.
        Project otherProject = new Project();
        otherProject.setId(300L);
        otherProject.setName("Other User Project");
        otherProject.setProjectPath("C:/workspace/other");
        otherProject.setUserEmail("other_user@aiforge.com");
        projectStore.put("300:other_user@aiforge.com", otherProject);

        ResponseStatusException ex = assertThrows(ResponseStatusException.class, () ->
                leaseService.verifyAccessAndTaskLease(testUser, 300L, TEST_TASK_ID, TEST_WORKER_ID)
        );
        assertEquals(HttpStatus.NOT_FOUND, ex.getStatusCode());
        assertTrue(ex.getReason().contains("Project not found or not owned by user: 300"));
    }

    @Test
    void testSecurityRegression_NonProjectTask_Rejected() {
        // Task created without project association (non-project task)
        AgentTask nonProjectTask = new AgentTask();
        nonProjectTask.setTaskId("task-no-proj-999");
        nonProjectTask.setUser(testUser);
        nonProjectTask.setProject(null);
        nonProjectTask.setStatus("running");
        nonProjectTask.setWorkerId(TEST_WORKER_ID);
        nonProjectTask.setLeaseExpiresAt(Instant.now().plusSeconds(3600));
        taskStore.put("task-no-proj-999:" + testUser.getId(), nonProjectTask);

        ResponseStatusException ex = assertThrows(ResponseStatusException.class, () ->
                leaseService.verifyAccessAndTaskLease(testUser, TEST_PROJECT_ID, "task-no-proj-999", TEST_WORKER_ID)
        );
        assertEquals(HttpStatus.FORBIDDEN, ex.getStatusCode());
        assertEquals(1, scopedLockLookupCount.get(), "Scoped locking lookup was invoked");
        assertEquals(0, fallbackLookupCount.get(), "Non-locking fallback lookup must NOT be used");
    }

    @Test
    void testSecurityRegression_TaskWithExpiredWorkerLease_Rejected() {
        // Task worker lease expired 10 seconds ago
        AgentTask expiredTask = new AgentTask();
        expiredTask.setTaskId("task-expired-lease");
        expiredTask.setUser(testUser);
        expiredTask.setProject(testProject);
        expiredTask.setStatus("running");
        expiredTask.setWorkerId(TEST_WORKER_ID);
        expiredTask.setLeaseExpiresAt(Instant.now().minusSeconds(10));
        taskStore.put("task-expired-lease:" + testUser.getId(), expiredTask);

        ResponseStatusException ex = assertThrows(ResponseStatusException.class, () ->
                leaseService.verifyAccessAndTaskLease(testUser, TEST_PROJECT_ID, "task-expired-lease", TEST_WORKER_ID)
        );
        assertEquals(HttpStatus.FORBIDDEN, ex.getStatusCode());
        assertTrue(ex.getReason().contains("Worker lease on task 'task-expired-lease' has expired or is inactive"));
    }

    @Test
    void testSecurityRegression_NonProjectTaskCreation_ContinuesToWork() {
        AgentTaskActionRepository actionRepo = (AgentTaskActionRepository) Proxy.newProxyInstance(
                AgentTaskActionRepository.class.getClassLoader(),
                new Class<?>[]{AgentTaskActionRepository.class},
                (proxy, method, args) -> null
        );

        AgentTaskService agentTaskService = new AgentTaskService(taskRepository, actionRepo, projectRepository);

        // 1. Non-project task creation: projectId is null
        Map<String, Object> nonProjectResult = agentTaskService.startTask(testUser, "Generic non-project system task");
        assertTrue((Boolean) nonProjectResult.get("ok"));
        assertEquals("queued", nonProjectResult.get("status"));
        @SuppressWarnings("unchecked")
        Map<String, Object> taskMap = (Map<String, Object>) nonProjectResult.get("task");
        assertNull(taskMap.get("project_id"), "Non-project tasks must have null project_id");

        // 2. Project-scoped task creation: valid projectId
        Map<String, Object> projectScopedResult = agentTaskService.startTask(testUser, "Project-scoped build task", TEST_PROJECT_ID);
        assertTrue((Boolean) projectScopedResult.get("ok"));
        assertEquals("queued", projectScopedResult.get("status"));
        @SuppressWarnings("unchecked")
        Map<String, Object> scopedTaskMap = (Map<String, Object>) projectScopedResult.get("task");
        assertEquals(TEST_PROJECT_ID, scopedTaskMap.get("project_id"));

        // 3. Project-scoped task creation: invalid/unowned project ID rejected
        Map<String, Object> invalidProjectResult = agentTaskService.startTask(testUser, "Project task on unowned project", 9999L);
        assertFalse((Boolean) invalidProjectResult.get("ok"));
        assertEquals("project_not_found", invalidProjectResult.get("status"));
    }

    @Test
    void testScopedTaskRepositoryQuery_TaskIdUserIdProjectId() {
        // Verify findByTaskIdAndUser_IdAndProject_Id behavior
        Optional<AgentTask> found = taskRepository.findByTaskIdAndUser_IdAndProject_Id(
                TEST_TASK_ID,
                testUser.getId(),
                TEST_PROJECT_ID
        );
        assertTrue(found.isPresent());
        assertEquals(TEST_TASK_ID, found.get().getTaskId());
        assertEquals(TEST_PROJECT_ID, found.get().getProject().getId());

        // Mismatched project ID returns empty
        Optional<AgentTask> notFound = taskRepository.findByTaskIdAndUser_IdAndProject_Id(
                TEST_TASK_ID,
                testUser.getId(),
                999L
        );
        assertTrue(notFound.isEmpty());
    }

    // =========================================================================
    // STAGE 3.5: FAIL-CLOSED POSTGRESQL CLOCK AND LOCK TIMEOUT TESTS
    // =========================================================================

    @Test
    void testGetCurrentTime_ReturnsPostgresClockTimestamp() {
        // 1. Successful PostgreSQL clock lookup returns the database timestamp
        Instant expectedTime = Instant.parse("2026-11-21T10:15:30.123456Z");
        clockSupplier = () -> expectedTime;

        Instant actualTime = leaseService.getCurrentTime();

        assertEquals(expectedTime, actualTime,
                "getCurrentTime must return the exact timestamp provided by PostgreSQL clock_timestamp()");
    }

    @Test
    void testClockLookupException_FailsLeaseOperations_NoJvmFallback() {
        // 2. Clock lookup exception fails the lease operation; no JVM fallback is used
        RuntimeException dbClockError = new RuntimeException("PostgreSQL connection timeout querying clock_timestamp()");
        clockSupplier = () -> { throw dbClockError; };

        // Direct clock query fails closed with SERVICE_UNAVAILABLE and preserved cause
        ResponseStatusException exDirect = assertThrows(ResponseStatusException.class, () ->
                leaseService.getCurrentTime()
        );
        assertEquals(HttpStatus.SERVICE_UNAVAILABLE, exDirect.getStatusCode());
        assertSame(dbClockError, exDirect.getCause());

        // Acquire operation fails closed with SERVICE_UNAVAILABLE and preserved cause
        FileLeaseAcquireRequest acquireReq = new FileLeaseAcquireRequest(
                TEST_TASK_ID,
                TEST_WORKER_ID,
                List.of("src/main/Service.java"),
                60
        );
        ResponseStatusException exAcquire = assertThrows(ResponseStatusException.class, () ->
                leaseService.acquireLeases(testUser, TEST_PROJECT_ID, acquireReq)
        );
        assertEquals(HttpStatus.SERVICE_UNAVAILABLE, exAcquire.getStatusCode());
        assertSame(dbClockError, exAcquire.getCause());
    }

    @Test
    void testNullClockResult_FailsLeaseOperations() {
        // 3. Null clock result fails the lease operation
        clockSupplier = () -> null;

        // Direct clock query fails closed with SERVICE_UNAVAILABLE
        ResponseStatusException exDirect = assertThrows(ResponseStatusException.class, () ->
                leaseService.getCurrentTime()
        );
        assertEquals(HttpStatus.SERVICE_UNAVAILABLE, exDirect.getStatusCode());
        assertTrue(exDirect.getReason().contains("returned null"));

        // Acquire operation fails closed with SERVICE_UNAVAILABLE
        FileLeaseAcquireRequest acquireReq = new FileLeaseAcquireRequest(
                TEST_TASK_ID,
                TEST_WORKER_ID,
                List.of("src/main/Service.java"),
                60
        );
        ResponseStatusException exAcquire = assertThrows(ResponseStatusException.class, () ->
                leaseService.acquireLeases(testUser, TEST_PROJECT_ID, acquireReq)
        );
        assertEquals(HttpStatus.SERVICE_UNAVAILABLE, exAcquire.getStatusCode());
        assertTrue(exAcquire.getReason().contains("returned null"));
    }

    @Test
    void testLockTimeoutException_AbortsLeaseOperations() {
        // 4. Lock-timeout configuration exception aborts the operation
        RuntimeException timeoutError = new RuntimeException("SET LOCAL lock_timeout = '3000ms' failed: connection lost");
        lockTimeoutAction = () -> { throw timeoutError; };

        // Direct trySetLockTimeout fails closed with SERVICE_UNAVAILABLE and preserved cause
        ResponseStatusException exDirect = assertThrows(ResponseStatusException.class, () ->
                leaseService.trySetLockTimeout()
        );
        assertEquals(HttpStatus.SERVICE_UNAVAILABLE, exDirect.getStatusCode());
        assertSame(timeoutError, exDirect.getCause());

        // Acquire operation aborts immediately on lock-timeout failure
        FileLeaseAcquireRequest acquireReq = new FileLeaseAcquireRequest(
                TEST_TASK_ID,
                TEST_WORKER_ID,
                List.of("src/main/Service.java"),
                60
        );
        ResponseStatusException exAcquire = assertThrows(ResponseStatusException.class, () ->
                leaseService.acquireLeases(testUser, TEST_PROJECT_ID, acquireReq)
        );
        assertEquals(HttpStatus.SERVICE_UNAVAILABLE, exAcquire.getStatusCode());
        assertSame(timeoutError, exAcquire.getCause());
    }

    @Test
    void testNoLeaseRowMutated_AfterClockOrTimeoutFailure() {
        // 5. No lease row is acquired, renewed, or released after clock/timeout setup failure
        String testPath = "src/protected/Resource.java";
        String canonicalPath = ProjectFileLeaseService.canonicalizePath(testPath);
        String storeKey = TEST_PROJECT_ID + ":" + canonicalPath;

        FileLeaseAcquireRequest acquireReq = new FileLeaseAcquireRequest(
                TEST_TASK_ID,
                TEST_WORKER_ID,
                List.of(testPath),
                60
        );

        // --- A. Acquire fails on clock exception: no row in store ---
        clockSupplier = () -> { throw new RuntimeException("Clock unavailable on acquire"); };
        assertThrows(ResponseStatusException.class, () ->
                leaseService.acquireLeases(testUser, TEST_PROJECT_ID, acquireReq)
        );
        assertNull(leaseStore.get(storeKey), "No lease row must be stored when clock fails during acquire");

        // --- B. Acquire fails on null clock: no row in store ---
        clockSupplier = () -> null;
        assertThrows(ResponseStatusException.class, () ->
                leaseService.acquireLeases(testUser, TEST_PROJECT_ID, acquireReq)
        );
        assertNull(leaseStore.get(storeKey), "No lease row must be stored when clock returns null during acquire");

        // --- C. Acquire fails on lock timeout exception: no row in store ---
        clockSupplier = Instant::now;
        lockTimeoutAction = () -> { throw new RuntimeException("Lock timeout config failure on acquire"); };
        assertThrows(ResponseStatusException.class, () ->
                leaseService.acquireLeases(testUser, TEST_PROJECT_ID, acquireReq)
        );
        assertNull(leaseStore.get(storeKey), "No lease row must be stored when lock timeout fails during acquire");

        // Reset and successfully acquire initial lease
        lockTimeoutAction = () -> {};
        FileLeaseResponse acquireResp = leaseService.acquireLeases(testUser, TEST_PROJECT_ID, acquireReq);
        assertTrue(acquireResp.success());
        ProjectFileLease heldLease = leaseStore.get(storeKey);
        assertNotNull(heldLease);
        assertEquals(ProjectFileLease.STATE_HELD, heldLease.getState());
        Instant initialExpiry = heldLease.getLeaseExpiresAt();
        long initialToken = heldLease.getFencingToken();

        // --- D. Renew fails on clock exception: expiry timestamp NOT changed ---
        clockSupplier = () -> { throw new RuntimeException("Clock unavailable on renew"); };
        FileLeaseRenewRequest renewReq = new FileLeaseRenewRequest(
                TEST_TASK_ID,
                TEST_WORKER_ID,
                List.of(new FileLeaseTokenItem(testPath, initialToken)),
                120
        );
        assertThrows(ResponseStatusException.class, () ->
                leaseService.renewLeases(testUser, TEST_PROJECT_ID, renewReq)
        );
        assertEquals(initialExpiry, leaseStore.get(storeKey).getLeaseExpiresAt(),
                "Lease expiry must NOT be updated when clock fails during renew");

        // --- E. Renew fails on lock timeout exception: expiry timestamp NOT changed ---
        clockSupplier = Instant::now;
        lockTimeoutAction = () -> { throw new RuntimeException("Lock timeout config failure on renew"); };
        assertThrows(ResponseStatusException.class, () ->
                leaseService.renewLeases(testUser, TEST_PROJECT_ID, renewReq)
        );
        assertEquals(initialExpiry, leaseStore.get(storeKey).getLeaseExpiresAt(),
                "Lease expiry must NOT be updated when lock timeout fails during renew");

        // --- F. Release fails on clock exception: state NOT changed to RELEASED ---
        lockTimeoutAction = () -> {};
        clockSupplier = () -> { throw new RuntimeException("Clock unavailable on release"); };
        FileLeaseReleaseRequest releaseReq = new FileLeaseReleaseRequest(
                TEST_TASK_ID,
                TEST_WORKER_ID,
                List.of(new FileLeaseTokenItem(testPath, initialToken))
        );
        assertThrows(ResponseStatusException.class, () ->
                leaseService.releaseLeases(testUser, TEST_PROJECT_ID, releaseReq)
        );
        assertEquals(ProjectFileLease.STATE_HELD, leaseStore.get(storeKey).getState(),
                "Lease state must remain HELD when clock fails during release");

        // --- G. Release fails on lock timeout exception: state NOT changed to RELEASED ---
        clockSupplier = Instant::now;
        lockTimeoutAction = () -> { throw new RuntimeException("Lock timeout config failure on release"); };
        assertThrows(ResponseStatusException.class, () ->
                leaseService.releaseLeases(testUser, TEST_PROJECT_ID, releaseReq)
        );
        assertEquals(ProjectFileLease.STATE_HELD, leaseStore.get(storeKey).getState(),
                "Lease state must remain HELD when lock timeout fails during release");
    }

    // =========================================================================
    // STAGE 3.6: SCOPED AGENTTASK PESSIMISTIC LOCK AND LOCK-ORDER TESTS
    // =========================================================================

    @Test
    void testTaskRowLock_ActiveRunningTaskSucceeds() {
        AgentTask result = leaseService.verifyAccessAndTaskLease(
                testUser, TEST_PROJECT_ID, TEST_TASK_ID, TEST_WORKER_ID
        );
        assertNotNull(result);
        assertEquals(TEST_TASK_ID, result.getTaskId());
        assertEquals("running", result.getStatus());
        assertEquals(TEST_WORKER_ID, result.getWorkerId());
        assertTrue(scopedLockLookupCount.get() >= 1, "Scoped locking query must be used");
        assertEquals(0, fallbackLookupCount.get(), "Non-locking fallback query must never be used");
    }

    @Test
    void testTaskRowLock_DifferentWorkerRejected() {
        ResponseStatusException ex = assertThrows(ResponseStatusException.class, () ->
                leaseService.verifyAccessAndTaskLease(testUser, TEST_PROJECT_ID, TEST_TASK_ID, "different-worker-999")
        );
        assertEquals(HttpStatus.FORBIDDEN, ex.getStatusCode());
        assertTrue(ex.getReason().contains("does not match assigned worker"));
    }

    @Test
    void testTaskRowLock_NonRunningTaskRejected() {
        for (String invalidStatus : List.of("queued", "paused", "waiting_user", "completed", "failed", "cancelled")) {
            testTask.setStatus(invalidStatus);
            ResponseStatusException ex = assertThrows(ResponseStatusException.class, () ->
                    leaseService.verifyAccessAndTaskLease(testUser, TEST_PROJECT_ID, TEST_TASK_ID, TEST_WORKER_ID)
            );
            assertEquals(HttpStatus.FORBIDDEN, ex.getStatusCode());
            assertTrue(ex.getReason().contains("is not eligible for file lease operations"));
        }
    }

    @Test
    void testTaskRowLock_NullTaskExpiryRejected() {
        testTask.setLeaseExpiresAt(null);
        ResponseStatusException ex = assertThrows(ResponseStatusException.class, () ->
                leaseService.verifyAccessAndTaskLease(testUser, TEST_PROJECT_ID, TEST_TASK_ID, TEST_WORKER_ID)
        );
        assertEquals(HttpStatus.FORBIDDEN, ex.getStatusCode());
        assertTrue(ex.getReason().contains("has expired or is inactive"));
    }

    @Test
    void testTaskRowLock_ExpiredTaskAccordingToPostgresTimeRejected() {
        Instant dbClock = Instant.parse("2026-11-21T12:00:00Z");
        clockSupplier = () -> dbClock;
        testTask.setLeaseExpiresAt(dbClock.minusSeconds(1)); // 1 second in the past according to DB clock

        ResponseStatusException ex = assertThrows(ResponseStatusException.class, () ->
                leaseService.verifyAccessAndTaskLease(testUser, TEST_PROJECT_ID, TEST_TASK_ID, TEST_WORKER_ID)
        );
        assertEquals(HttpStatus.FORBIDDEN, ex.getStatusCode());
        assertTrue(ex.getReason().contains("has expired or is inactive"));
    }

    @Test
    void testTaskRowLock_ScopedLockQueryUsed_NoNonLockingLookup() {
        scopedLockLookupCount.set(0);
        fallbackLookupCount.set(0);
        scopedLookupCount.set(0);

        FileLeaseAcquireRequest request = new FileLeaseAcquireRequest(
                TEST_TASK_ID, TEST_WORKER_ID, List.of("src/App.java"), 60
        );
        FileLeaseResponse response = leaseService.acquireLeases(testUser, TEST_PROJECT_ID, request);
        assertTrue(response.success());

        assertEquals(1, scopedLockLookupCount.get(), "Scoped locking query findByTaskIdAndUser_IdAndProject_IdForUpdate must be invoked");
        assertEquals(0, scopedLookupCount.get(), "Non-locking findByTaskIdAndUser_IdAndProject_Id must NOT be used");
        assertEquals(0, fallbackLookupCount.get(), "Non-locking fallback findByTaskIdAndUser_Id must NOT be used");
    }

    // =========================================================================
    // LOCK ORDER VERIFICATION ACROSS ACQUIRE, RENEW, AND RELEASE
    // =========================================================================

    @Test
    void testLockOrder_AcquireLeases_LockTimeoutBeforeTaskRowLockBeforeFileRowLock() {
        executionOrder.clear();

        FileLeaseAcquireRequest request = new FileLeaseAcquireRequest(
                TEST_TASK_ID, TEST_WORKER_ID, List.of("src/App.java"), 60
        );
        FileLeaseResponse response = leaseService.acquireLeases(testUser, TEST_PROJECT_ID, request);
        assertTrue(response.success());

        int timeoutIdx = executionOrder.indexOf("setLockTimeout");
        int taskLockIdx = executionOrder.indexOf("taskRowLock");
        int fileLockIdx = executionOrder.indexOf("fileRowLock:src/app.java");

        assertTrue(timeoutIdx >= 0, "setLockTimeout must be recorded");
        assertTrue(taskLockIdx >= 0, "taskRowLock must be recorded");
        assertTrue(fileLockIdx >= 0, "fileRowLock must be recorded");

        assertTrue(timeoutIdx < taskLockIdx, "Lock timeout must execute before task row lock: " + executionOrder);
        assertTrue(taskLockIdx < fileLockIdx, "Task row lock must execute before file row lock: " + executionOrder);
    }

    @Test
    void testLockOrder_RenewLeases_LockTimeoutBeforeTaskRowLockBeforeFileRowLock() {
        String testPath = "src/RenewOrder.java";
        String canonicalPath = ProjectFileLeaseService.canonicalizePath(testPath);
        ProjectFileLease lease = new ProjectFileLease(
                testProject,
                canonicalPath,
                TEST_TASK_ID,
                TEST_WORKER_ID,
                10L,
                ProjectFileLease.STATE_HELD,
                Instant.now().minusSeconds(10),
                Instant.now().plusSeconds(60),
                Instant.now().minusSeconds(10),
                Instant.now().minusSeconds(10)
        );
        leaseStore.put(TEST_PROJECT_ID + ":" + canonicalPath, lease);

        executionOrder.clear();

        FileLeaseRenewRequest request = new FileLeaseRenewRequest(
                TEST_TASK_ID, TEST_WORKER_ID, List.of(new FileLeaseTokenItem(testPath, 10L)), 60
        );
        FileLeaseResponse response = leaseService.renewLeases(testUser, TEST_PROJECT_ID, request);
        assertTrue(response.success());

        int timeoutIdx = executionOrder.indexOf("setLockTimeout");
        int taskLockIdx = executionOrder.indexOf("taskRowLock");
        int fileLockIdx = executionOrder.indexOf("fileRowLock:" + canonicalPath);

        assertTrue(timeoutIdx >= 0, "setLockTimeout must be recorded");
        assertTrue(taskLockIdx >= 0, "taskRowLock must be recorded");
        assertTrue(fileLockIdx >= 0, "fileRowLock must be recorded");

        assertTrue(timeoutIdx < taskLockIdx, "Lock timeout must execute before task row lock: " + executionOrder);
        assertTrue(taskLockIdx < fileLockIdx, "Task row lock must execute before file row lock: " + executionOrder);
    }

    @Test
    void testLockOrder_ReleaseLeases_LockTimeoutBeforeTaskRowLockBeforeFileRowLock() {
        String testPath = "src/ReleaseOrder.java";
        String canonicalPath = ProjectFileLeaseService.canonicalizePath(testPath);
        ProjectFileLease lease = new ProjectFileLease(
                testProject,
                canonicalPath,
                TEST_TASK_ID,
                TEST_WORKER_ID,
                11L,
                ProjectFileLease.STATE_HELD,
                Instant.now().minusSeconds(10),
                Instant.now().plusSeconds(60),
                Instant.now().minusSeconds(10),
                Instant.now().minusSeconds(10)
        );
        leaseStore.put(TEST_PROJECT_ID + ":" + canonicalPath, lease);

        executionOrder.clear();

        FileLeaseReleaseRequest request = new FileLeaseReleaseRequest(
                TEST_TASK_ID, TEST_WORKER_ID, List.of(new FileLeaseTokenItem(testPath, 11L))
        );
        FileLeaseResponse response = leaseService.releaseLeases(testUser, TEST_PROJECT_ID, request);
        assertTrue(response.success());

        int timeoutIdx = executionOrder.indexOf("setLockTimeout");
        int taskLockIdx = executionOrder.indexOf("taskRowLock");
        int fileLockIdx = executionOrder.indexOf("fileRowLock:" + canonicalPath);

        assertTrue(timeoutIdx >= 0, "setLockTimeout must be recorded");
        assertTrue(taskLockIdx >= 0, "taskRowLock must be recorded");
        assertTrue(fileLockIdx >= 0, "fileRowLock must be recorded");

        assertTrue(timeoutIdx < taskLockIdx, "Lock timeout must execute before task row lock: " + executionOrder);
        assertTrue(taskLockIdx < fileLockIdx, "Task row lock must execute before file row lock: " + executionOrder);
    }

    // =========================================================================
    // TASK EXPIRY RE-CHECK AFTER FILE-LEASE ROW ACQUISITION
    // =========================================================================

    @Test
    void testTaskExpiryOccurringWhileWaitingForFileLeaseLocks_RecheckedBeforeMutation() {
        Instant t0 = Instant.parse("2026-11-21T12:00:00Z");
        testTask.setLeaseExpiresAt(t0.plusSeconds(30)); // Task lease expires at T0 + 30s

        java.util.concurrent.atomic.AtomicInteger clockCallCount = new java.util.concurrent.atomic.AtomicInteger(0);
        clockSupplier = () -> {
            int call = clockCallCount.incrementAndGet();
            if (call == 1) {
                // Call 1 in verifyAccessAndTaskLease: T0 (task is valid)
                return t0;
            } else {
                // Call 2 after acquiring file row lock: T0 + 45s (task has expired while waiting for file lock!)
                return t0.plusSeconds(45);
            }
        };

        String testPath = "src/concurrent/WaitExpiry.java";
        String canonicalPath = ProjectFileLeaseService.canonicalizePath(testPath);
        String storeKey = TEST_PROJECT_ID + ":" + canonicalPath;

        executionOrder.clear();

        FileLeaseAcquireRequest request = new FileLeaseAcquireRequest(
                TEST_TASK_ID, TEST_WORKER_ID, List.of(testPath), 60
        );

        ResponseStatusException ex = assertThrows(ResponseStatusException.class, () ->
                leaseService.acquireLeases(testUser, TEST_PROJECT_ID, request)
        );
        assertEquals(HttpStatus.FORBIDDEN, ex.getStatusCode());
        assertTrue(ex.getReason().contains("has expired or is inactive"));

        // 1. Verify the second PostgreSQL clock read occurs after file-lease row acquisition
        int fileLockIdx = executionOrder.indexOf("fileRowLock:" + canonicalPath);
        int lastClockIdx = executionOrder.lastIndexOf("getPostgresClockTimestamp");
        assertTrue(fileLockIdx >= 0, "File lock must be acquired");
        assertTrue(lastClockIdx >= 0, "Clock timestamp query must be invoked");
        assertTrue(lastClockIdx > fileLockIdx,
                "Second PostgreSQL clock read must occur after file-lease row acquisition: " + executionOrder);

        // 2. Assert no lease row was mutated to HELD or granted to task/worker
        ProjectFileLease leaseInStore = leaseStore.get(storeKey);
        if (leaseInStore != null) {
            assertNotEquals(ProjectFileLease.STATE_HELD, leaseInStore.getState(),
                    "File lease must not be mutated to HELD if task expires while waiting for file locks");
            assertEquals("", leaseInStore.getTaskId(), "Task ID must not be set");
            assertEquals("", leaseInStore.getWorkerId(), "Worker ID must not be set");
            assertEquals(0L, leaseInStore.getFencingToken(), "Fencing token must not be incremented");
        }
    }

    @Test
    void testTaskExpiryOccurringWhileWaitingForFileLeaseLocks_ExistingLeaseNotMutated() {
        Instant t0 = Instant.parse("2026-11-21T12:00:00Z");
        testTask.setLeaseExpiresAt(t0.plusSeconds(30)); // Task lease expires at T0 + 30s

        java.util.concurrent.atomic.AtomicInteger clockCallCount = new java.util.concurrent.atomic.AtomicInteger(0);
        clockSupplier = () -> {
            int call = clockCallCount.incrementAndGet();
            if (call == 1) {
                return t0;
            } else {
                return t0.plusSeconds(45);
            }
        };

        String testPath = "src/concurrent/WaitExpiryExisting.java";
        String canonicalPath = ProjectFileLeaseService.canonicalizePath(testPath);
        String storeKey = TEST_PROJECT_ID + ":" + canonicalPath;

        ProjectFileLease existing = new ProjectFileLease(
                testProject,
                canonicalPath,
                "prior-task",
                "prior-worker",
                77L,
                ProjectFileLease.STATE_RELEASED,
                t0.minusSeconds(100),
                t0.minusSeconds(50),
                t0.minusSeconds(100),
                t0.minusSeconds(100)
        );
        leaseStore.put(storeKey, existing);
        int storeSizeBefore = leaseStore.size();

        executionOrder.clear();

        FileLeaseAcquireRequest request = new FileLeaseAcquireRequest(
                TEST_TASK_ID, TEST_WORKER_ID, List.of(testPath), 60
        );

        ResponseStatusException ex = assertThrows(ResponseStatusException.class, () ->
                leaseService.acquireLeases(testUser, TEST_PROJECT_ID, request)
        );
        assertEquals(HttpStatus.FORBIDDEN, ex.getStatusCode());
        assertTrue(ex.getReason().contains("has expired or is inactive"));

        // 1. Verify second PostgreSQL clock read occurs after file-lease row acquisition
        int fileLockIdx = executionOrder.indexOf("fileRowLock:" + canonicalPath);
        int lastClockIdx = executionOrder.lastIndexOf("getPostgresClockTimestamp");
        assertTrue(fileLockIdx >= 0, "File lock must be recorded");
        assertTrue(lastClockIdx > fileLockIdx,
                "Second PostgreSQL clock read must occur after file-lease row acquisition: " + executionOrder);

        // 2. Assert no new lease row was inserted and existing row was not mutated
        assertEquals(storeSizeBefore, leaseStore.size(), "No new lease row must be inserted into the store");
        ProjectFileLease stored = leaseStore.get(storeKey);
        assertNotNull(stored, "Existing row must still be present");
        assertEquals(ProjectFileLease.STATE_RELEASED, stored.getState(), "State must remain RELEASED");
        assertEquals("prior-task", stored.getTaskId(), "Owner task ID must not be overwritten");
        assertEquals("prior-worker", stored.getWorkerId(), "Owner worker ID must not be overwritten");
        assertEquals(77L, stored.getFencingToken(), "Fencing token must not be changed");
    }

    // =========================================================================
    // STEP 4A: DETERMINISTIC TASK FILE-LEASE CLEANUP PRIMITIVE (UNIT TESTS)
    // =========================================================================

    @Test
    void testReleaseHeldTaskLeases_ReleasesAllHeldRowsInCanonicalOrderAndPreservesFencingTokens() {
        // Pre-populate 3 leases for TEST_TASK_ID in deliberately unsorted order
        Instant now = Instant.parse("2026-11-21T12:00:00Z");
        clockSupplier = () -> now;

        ProjectFileLease zebra = new ProjectFileLease(
                testProject, "src/zebra.txt", TEST_TASK_ID, TEST_WORKER_ID, 103L,
                ProjectFileLease.STATE_HELD, now, now.plusSeconds(60), now, now
        );
        ProjectFileLease apple = new ProjectFileLease(
                testProject, "src/apple.txt", TEST_TASK_ID, TEST_WORKER_ID, 101L,
                ProjectFileLease.STATE_HELD, now, now.plusSeconds(60), now, now
        );
        ProjectFileLease mango = new ProjectFileLease(
                testProject, "src/mango.txt", TEST_TASK_ID, TEST_WORKER_ID, 102L,
                ProjectFileLease.STATE_HELD, now, now.plusSeconds(60), now, now
        );

        // Pre-populate 1 lease for a different task
        ProjectFileLease otherTask = new ProjectFileLease(
                testProject, "src/other.txt", "different-task", "other-worker", 200L,
                ProjectFileLease.STATE_HELD, now, now.plusSeconds(60), now, now
        );

        // Pre-populate 1 lease for same task that is already RELEASED
        ProjectFileLease alreadyReleased = new ProjectFileLease(
                testProject, "src/released.txt", TEST_TASK_ID, TEST_WORKER_ID, 50L,
                ProjectFileLease.STATE_RELEASED, now, now.plusSeconds(60), now, now
        );

        leaseStore.put(TEST_PROJECT_ID + ":src/zebra.txt", zebra);
        leaseStore.put(TEST_PROJECT_ID + ":src/apple.txt", apple);
        leaseStore.put(TEST_PROJECT_ID + ":src/mango.txt", mango);
        leaseStore.put(TEST_PROJECT_ID + ":src/other.txt", otherTask);
        leaseStore.put(TEST_PROJECT_ID + ":src/released.txt", alreadyReleased);

        executionOrder.clear();

        Instant cleanupTime = Instant.parse("2026-11-21T12:00:30Z");
        clockSupplier = () -> cleanupTime;

        int releasedCount = leaseService.releaseHeldTaskLeases(TEST_PROJECT_ID, TEST_TASK_ID);
        assertEquals(3, releasedCount, "Must release exactly the 3 HELD leases for this task");

        // Verify the 3 leases became RELEASED with preserved fencing tokens and updated timestamps
        ProjectFileLease storedApple = leaseStore.get(TEST_PROJECT_ID + ":src/apple.txt");
        assertEquals(ProjectFileLease.STATE_RELEASED, storedApple.getState());
        assertEquals(101L, storedApple.getFencingToken(), "Fencing token must be preserved");
        assertEquals(cleanupTime, storedApple.getUpdatedAt());

        ProjectFileLease storedMango = leaseStore.get(TEST_PROJECT_ID + ":src/mango.txt");
        assertEquals(ProjectFileLease.STATE_RELEASED, storedMango.getState());
        assertEquals(102L, storedMango.getFencingToken(), "Fencing token must be preserved");
        assertEquals(cleanupTime, storedMango.getUpdatedAt());

        ProjectFileLease storedZebra = leaseStore.get(TEST_PROJECT_ID + ":src/zebra.txt");
        assertEquals(ProjectFileLease.STATE_RELEASED, storedZebra.getState());
        assertEquals(103L, storedZebra.getFencingToken(), "Fencing token must be preserved");
        assertEquals(cleanupTime, storedZebra.getUpdatedAt());

        // Verify other task's lease remains HELD
        ProjectFileLease storedOther = leaseStore.get(TEST_PROJECT_ID + ":src/other.txt");
        assertEquals(ProjectFileLease.STATE_HELD, storedOther.getState(), "Other task lease must remain HELD");
        assertEquals(200L, storedOther.getFencingToken());

        // Verify already released lease remains untouched
        ProjectFileLease storedReleased = leaseStore.get(TEST_PROJECT_ID + ":src/released.txt");
        assertEquals(ProjectFileLease.STATE_RELEASED, storedReleased.getState());
        assertEquals(50L, storedReleased.getFencingToken());
        assertEquals(now, storedReleased.getUpdatedAt());

        // Verify row locking occurred in ascending canonical path order
        int appleIdx = executionOrder.indexOf("fileRowLock:src/apple.txt");
        int mangoIdx = executionOrder.indexOf("fileRowLock:src/mango.txt");
        int zebraIdx = executionOrder.indexOf("fileRowLock:src/zebra.txt");
        int clockIdx = executionOrder.indexOf("getPostgresClockTimestamp");

        assertTrue(appleIdx >= 0 && mangoIdx >= 0 && zebraIdx >= 0, "All three rows must be locked");
        assertTrue(appleIdx < mangoIdx, "src/apple.txt must be locked before src/mango.txt");
        assertTrue(mangoIdx < zebraIdx, "src/mango.txt must be locked before src/zebra.txt");
        assertTrue(zebraIdx < clockIdx, "PostgreSQL clock must be read after all file-lease rows are locked");
    }

    @Test
    void testReleaseHeldTaskLeases_DatabaseClockUnavailable_FailsClosed() {
        Instant now = Instant.parse("2026-11-21T12:00:00Z");
        ProjectFileLease lease = new ProjectFileLease(
                testProject, "src/fail_clock.txt", TEST_TASK_ID, TEST_WORKER_ID, 10L,
                ProjectFileLease.STATE_HELD, now, now.plusSeconds(60), now, now
        );
        leaseStore.put(TEST_PROJECT_ID + ":src/fail_clock.txt", lease);

        clockSupplier = () -> { throw new RuntimeException("PostgreSQL clock down"); };

        ResponseStatusException ex = assertThrows(ResponseStatusException.class, () ->
                leaseService.releaseHeldTaskLeases(TEST_PROJECT_ID, TEST_TASK_ID)
        );
        assertEquals(HttpStatus.SERVICE_UNAVAILABLE, ex.getStatusCode());

        // Verify lease state remains HELD because cleanup failed closed
        ProjectFileLease stored = leaseStore.get(TEST_PROJECT_ID + ":src/fail_clock.txt");
        assertEquals(ProjectFileLease.STATE_HELD, stored.getState());
    }

    @Test
    void testReleaseHeldTaskLeases_NullOrBlankParameters_ReturnsZero() {
        assertEquals(0, leaseService.releaseHeldTaskLeases(null, TEST_TASK_ID));
        assertEquals(0, leaseService.releaseHeldTaskLeases(TEST_PROJECT_ID, null));
        assertEquals(0, leaseService.releaseHeldTaskLeases(TEST_PROJECT_ID, "   "));
    }
}
