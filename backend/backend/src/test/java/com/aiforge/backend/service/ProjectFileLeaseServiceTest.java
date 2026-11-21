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
    private final java.util.concurrent.atomic.AtomicInteger fallbackLookupCount = new java.util.concurrent.atomic.AtomicInteger();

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
        fallbackLookupCount.set(0);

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
                        return null;
                    }
                    if ("getPostgresClockTimestamp".equals(name)) {
                        return Instant.now();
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
                        Long pId = (Long) args[0];
                        String path = (String) args[1];
                        String key = pId + ":" + path;
                        return Optional.ofNullable(leaseStore.get(key));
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

        // On case-insensitive filesystems (Windows), lowercasing ensures identical lease identity
        assertEquals("src/main/app.java", ProjectFileLeaseService.canonicalizePath("src\\Main\\App.java", true));
        assertEquals(
                ProjectFileLeaseService.canonicalizePath("src/Main/App.java", true),
                ProjectFileLeaseService.canonicalizePath("src/main/app.java", true),
                "Case-insensitive filesystems must collapse case variations to the same lease"
        );
    }

    @Test
    void testPathCanonicalization_TraversalsAndFormatting() {
        assertEquals("src/main/app.java", ProjectFileLeaseService.canonicalizePath("src\\main\\App.java"));
        assertEquals("src/main/app.java", ProjectFileLeaseService.canonicalizePath("/src/main/App.java/"));
        assertEquals("src/main/app.java", ProjectFileLeaseService.canonicalizePath("  src///main//App.java  "));

        assertThrows(IllegalArgumentException.class, () ->
                ProjectFileLeaseService.canonicalizePath("../secret.txt")
        );
        assertThrows(IllegalArgumentException.class, () ->
                ProjectFileLeaseService.canonicalizePath("src/../../secret.txt")
        );
        assertThrows(IllegalArgumentException.class, () ->
                ProjectFileLeaseService.canonicalizePath("C:/Windows/system32")
        );
        assertThrows(IllegalArgumentException.class, () ->
                ProjectFileLeaseService.canonicalizePath("")
        );
    }

    // =========================================================================
    // SECURITY REGRESSION TESTS: PROJECT-SCOPED TASK ASSOCIATION
    // =========================================================================

    @Test
    void testSecurityRegression_SameUserCorrectTaskAndProject_Allowed() {
        // Authenticated user owns project 100, task is associated with project 100 -> Allowed
        Project result = leaseService.verifyAccessAndTaskLease(testUser, TEST_PROJECT_ID, TEST_TASK_ID, TEST_WORKER_ID);
        assertNotNull(result);
        assertEquals(TEST_PROJECT_ID, result.getId());

        // Verify primary scoped authorization lookup was called and fallback was NOT called
        assertEquals(1, scopedLookupCount.get(), "Primary scoped lookup findByTaskIdAndUser_IdAndProject_Id must be invoked for authorization");
        assertEquals(0, fallbackLookupCount.get(), "Fallback lookup must NOT be invoked when primary scoped lookup succeeds");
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
        assertTrue(ex.getReason().contains("belongs to project '100', not requested project '200'"));
        assertEquals(1, scopedLookupCount.get(), "Primary scoped lookup was invoked first");
        assertEquals(1, fallbackLookupCount.get(), "Fallback lookup was used solely to diagnose wrong-project rejection");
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
        assertTrue(ex.getReason().contains("is not associated with any project. File lease operations require a project-scoped task."));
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
}
