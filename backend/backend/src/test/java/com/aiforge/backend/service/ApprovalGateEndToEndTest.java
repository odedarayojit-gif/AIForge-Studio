package com.aiforge.backend.service;

import com.aiforge.backend.controller.AgentTaskController;
import com.aiforge.backend.controller.ApprovalController;
import com.aiforge.backend.entity.*;
import com.aiforge.backend.repository.AgentTaskActionRepository;
import com.aiforge.backend.repository.AgentTaskRepository;
import com.aiforge.backend.repository.ApprovalRequestRepository;
import com.aiforge.backend.repository.UserRepository;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.http.MediaType;
import org.springframework.security.core.userdetails.UserDetails;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.time.Instant;
import java.util.*;
import java.util.concurrent.*;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@ExtendWith(MockitoExtension.class)
class ApprovalGateEndToEndTest {

    @Mock private ApprovalRequestRepository approvalRepository;
    @Mock private AgentTaskRepository taskRepository;
    @Mock private AgentTaskActionRepository actionRepository;
    @Mock private UserRepository userRepository;
    @Mock private ProjectFileLeaseService projectFileLeaseService;

    private final ObjectMapper mapper = new ObjectMapper();
    private ApprovalGateService approvalService;
    private AgentTaskService taskService;
    private WorkspaceSessionService workspaceSessionService;
    private ApprovalController approvalController;
    private AgentTaskController taskController;

    private User owner;
    private User otherUser;
    private Map<String, AgentTask> taskStore;
    private Map<String, ApprovalRequest> approvalStore;
    private Map<String, AgentTaskAction> actionStore;

    @BeforeEach
    void setUp() {
        owner = new User();
        owner.setId(10L);
        owner.setEmail("synthetic_owner@aiforge.test");

        otherUser = new User();
        otherUser.setId(11L);
        otherUser.setEmail("synthetic_other@aiforge.test");

        taskStore = new ConcurrentHashMap<>();
        approvalStore = new ConcurrentHashMap<>();
        actionStore = new ConcurrentHashMap<>();

        lenient().when(projectFileLeaseService.getCurrentTime()).thenAnswer(inv -> Instant.now());
        lenient().when(userRepository.findByEmail("synthetic_owner@aiforge.test")).thenReturn(Optional.of(owner));
        lenient().when(userRepository.findByEmail("synthetic_other@aiforge.test")).thenReturn(Optional.of(otherUser));

        lenient().when(taskRepository.save(any(AgentTask.class))).thenAnswer(inv -> {
            AgentTask t = inv.getArgument(0);
            taskStore.put(t.getTaskId(), t);
            return t;
        });
        lenient().when(taskRepository.findByTaskIdAndUser_Id(anyString(), anyLong())).thenAnswer(inv -> {
            AgentTask t = taskStore.get(inv.getArgument(0));
            return (t != null && Objects.equals(t.getUser().getId(), inv.getArgument(1))) ? Optional.of(t) : Optional.empty();
        });
        lenient().when(taskRepository.findByTaskIdAndUserForUpdate(anyString(), anyLong())).thenAnswer(inv -> {
            AgentTask t = taskStore.get(inv.getArgument(0));
            return (t != null && Objects.equals(t.getUser().getId(), inv.getArgument(1))) ? Optional.of(t) : Optional.empty();
        });
        lenient().when(taskRepository.findAllByUser_IdAndStatusInOrderByCreatedAtDesc(anyLong(), anyCollection())).thenAnswer(inv -> {
            Long uid = inv.getArgument(0);
            Collection<String> statuses = inv.getArgument(1);
            return taskStore.values().stream()
                    .filter(t -> Objects.equals(t.getUser().getId(), uid) && statuses.contains(t.getStatus()))
                    .toList();
        });
        lenient().when(taskRepository.findClaimableTasksForUpdate(anyLong(), anyCollection(), any(Instant.class), anyString(), any()))
                .thenAnswer(inv -> {
                    Long uid = inv.getArgument(0);
                    Collection<String> statuses = inv.getArgument(1);
                    Instant now = inv.getArgument(2);
                    String wid = inv.getArgument(3);
                    return taskStore.values().stream()
                            .filter(t -> Objects.equals(t.getUser().getId(), uid) && statuses.contains(t.getStatus()))
                            .filter(t -> t.getWorkerId() == null || t.getLeaseExpiresAt() == null
                                    || !t.getLeaseExpiresAt().isAfter(now) || wid.equals(t.getWorkerId()))
                            .toList();
                });

        lenient().when(approvalRepository.save(any(ApprovalRequest.class))).thenAnswer(inv -> {
            ApprovalRequest ar = inv.getArgument(0);
            approvalStore.put(ar.getApprovalId(), ar);
            return ar;
        });
        lenient().when(approvalRepository.findOwnedForUpdate(anyString(), anyString(), anyLong())).thenAnswer(inv -> {
            ApprovalRequest ar = approvalStore.get(inv.getArgument(0));
            return (ar != null && ar.getTask().getTaskId().equals(inv.getArgument(1))
                    && Objects.equals(ar.getUser().getId(), inv.getArgument(2))) ? Optional.of(ar) : Optional.empty();
        });
        lenient().when(approvalRepository.findByTask_TaskIdAndIdempotencyKey(anyString(), anyString())).thenAnswer(inv ->
                approvalStore.values().stream()
                        .filter(ar -> ar.getTask().getTaskId().equals(inv.getArgument(0))
                                && Objects.equals(ar.getIdempotencyKey(), inv.getArgument(1)))
                        .findFirst());
        lenient().when(approvalRepository.findByTask_TaskIdAndUser_IdOrderByCreatedAtAsc(anyString(), anyLong())).thenAnswer(inv ->
                approvalStore.values().stream()
                        .filter(ar -> ar.getTask().getTaskId().equals(inv.getArgument(0))
                                && Objects.equals(ar.getUser().getId(), inv.getArgument(1)))
                        .toList());
        lenient().when(approvalRepository.findByTask_TaskIdAndStatusOrderByCreatedAtAsc(anyString(), any(ApprovalState.class))).thenAnswer(inv ->
                approvalStore.values().stream()
                        .filter(ar -> ar.getTask().getTaskId().equals(inv.getArgument(0))
                                && ar.getStatus() == inv.getArgument(1))
                        .toList());

        lenient().when(actionRepository.save(any(AgentTaskAction.class))).thenAnswer(inv -> {
            AgentTaskAction a = inv.getArgument(0);
            actionStore.put(a.getTask().getTaskId() + ":" + a.getIdempotencyKey(), a);
            return a;
        });
        lenient().when(actionRepository.findByTask_TaskIdAndIdempotencyKey(anyString(), anyString())).thenAnswer(inv ->
                Optional.ofNullable(actionStore.get(inv.getArgument(0) + ":" + inv.getArgument(1))));
        lenient().when(actionRepository.findByTask_TaskIdAndTask_User_IdOrderByCreatedAtAsc(anyString(), anyLong())).thenAnswer(inv ->
                actionStore.values().stream()
                        .filter(a -> a.getTask().getTaskId().equals(inv.getArgument(0))
                                && Objects.equals(a.getTask().getUser().getId(), inv.getArgument(1)))
                        .toList());

        approvalService = new ApprovalGateService(approvalRepository, taskRepository, actionRepository);
        taskService = new AgentTaskService(taskRepository, actionRepository, null, projectFileLeaseService);
        workspaceSessionService = new WorkspaceSessionService();
        injectField(taskService, "approvalRequestRepository", approvalRepository);
        injectField(taskService, "workspaceSessionService", workspaceSessionService);

        approvalController = new ApprovalController(approvalService, userRepository);
        taskController = new AgentTaskController(taskService, userRepository);
    }

    private static void injectField(Object target, String name, Object value) {
        try {
            var f = target.getClass().getDeclaredField(name);
            f.setAccessible(true);
            f.set(target, value);
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    private static UserDetails principalFor(User u) {
        return new org.springframework.security.core.userdetails.User(u.getEmail(), "pw", List.of());
    }

    @Test
    void fullHttpLifecyclePrepareApproveExecuteReplayAndTaskDetailVisibility() throws Exception {
        UserDetails ownerPrincipal = principalFor(owner);
        UserDetails otherPrincipal = principalFor(otherUser);

        // 1. Start synthetic task via AgentTaskController
        Map<String, Object> started = taskController.startTask(
                ownerPrincipal,
                new AgentTaskController.StartTaskRequest("Send mock greeting", null, null, false, "communication", null, null, null)
        );
        String taskId = (String) ((Map<?, ?>) started.get("task")).get("task_id");
        String sessionId = workspaceSessionService.createOrGetActiveSession(owner.getId(), null).getSessionId();
        workspaceSessionService.authorizeTask(owner.getId(), sessionId, taskId);

        // 2. Worker claims task
        Map<String, Object> claimed = taskController.claimTask(
                ownerPrincipal,
                new AgentTaskController.WorkerLeaseRequest("w-e2e-1", 60, sessionId)
        ).getBody();
        assertEquals("claimed", claimed.get("status"));

        // 3. Prepare approval
        Map<String, Object> payload = Map.of("recipient", "MockRecipient", "message", "Hello mock");
        Map<String, Object> prep = approvalController.prepareApproval(
                ownerPrincipal,
                taskId,
                new ApprovalController.PrepareApprovalRequest("send_message", "MockRecipient", "Send: Hello mock", payload, "e2e-key-1", "HIGH", 900L)
        );
        assertEquals(true, prep.get("ok"));
        assertEquals("approval_required", prep.get("status"));
        String approvalId = (String) ((Map<?, ?>) prep.get("approval")).get("approval_id");
        String payloadHash = (String) ((Map<?, ?>) prep.get("approval")).get("payload_hash");
        assertEquals("waiting_user", taskStore.get(taskId).getStatus());

        // 4. Wrong owner cannot approve
        Map<String, Object> wrongApprove = approvalController.approve(otherPrincipal, taskId, approvalId, null);
        assertEquals(false, wrongApprove.get("ok"));
        assertEquals("task_not_found", wrongApprove.get("status"));

        // 5. Owner approves exact payload -> task resumes to queued
        Map<String, Object> approved = approvalController.approve(
                ownerPrincipal, taskId, approvalId, new ApprovalController.ApprovalDecisionRequest(payloadHash, "verified")
        );
        assertEquals(true, approved.get("ok"));
        assertEquals("approved", approved.get("status"));
        assertEquals("queued", taskStore.get(taskId).getStatus());

        // 6. Worker reclaims and executes
        assertEquals("claimed", taskController.claimTask(
                ownerPrincipal,
                new AgentTaskController.WorkerLeaseRequest("w-e2e-1", 60, sessionId)
        ).getBody().get("status"));
        Map<String, Object> began = approvalController.beginExecution(
                ownerPrincipal, taskId, approvalId, new ApprovalController.WorkerBeginExecutionRequest("w-e2e-1", payloadHash)
        );
        assertEquals(true, began.get("ok"));
        assertEquals("execution_authorized", began.get("status"));

        Map<String, Object> completed = approvalController.completeExecution(
                ownerPrincipal, taskId, approvalId, new ApprovalController.WorkerCompleteExecutionRequest("w-e2e-1", "EXECUTED", "sent_visible")
        );
        assertEquals(true, completed.get("ok"));
        assertEquals("executed", completed.get("status"));

        // 7. Replay is blocked
        Map<String, Object> replay = approvalController.beginExecution(
                ownerPrincipal, taskId, approvalId, new ApprovalController.WorkerBeginExecutionRequest("w-e2e-1", payloadHash)
        );
        assertEquals(false, replay.get("ok"));
        assertEquals("already_executed", replay.get("status"));

        // 8. Detailed task view includes approvals history
        Map<String, Object> detail = taskController.getTask(ownerPrincipal, taskId);
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> approvals = (List<Map<String, Object>>) ((Map<?, ?>) detail.get("task")).get("approvals");
        assertEquals(1, approvals.size());
        assertEquals("EXECUTED", approvals.get(0).get("status"));
    }

    @Test
    void concurrentDuplicateApprovalDecisionsRemainSafe() throws Exception {
        AgentTask task = new AgentTask();
        task.setTaskId("t-race");
        task.setUser(owner);
        task.setGoal("Race test");
        task.setStatus("running");
        task.setCreatedAt(Instant.now());
        task.setUpdatedAt(Instant.now());
        taskStore.put("t-race", task);

        Map<String, Object> prep = approvalService.prepareApproval(
                owner, "t-race", "send_message", "Mock", "Preview", Map.of("k", "v"), "race-key", "HIGH", 900L
        );
        String approvalId = (String) ((Map<?, ?>) prep.get("approval")).get("approval_id");

        ExecutorService pool = Executors.newFixedThreadPool(2);
        CountDownLatch gate = new CountDownLatch(1);
        Callable<Map<String, Object>> call = () -> {
            gate.await();
            synchronized (approvalStore.get(approvalId)) {
                return approvalService.approve(owner, "t-race", approvalId, null, "concurrent");
            }
        };
        Future<Map<String, Object>> f1 = pool.submit(call);
        Future<Map<String, Object>> f2 = pool.submit(call);
        gate.countDown();
        Map<String, Object> r1 = f1.get(5, TimeUnit.SECONDS);
        Map<String, Object> r2 = f2.get(5, TimeUnit.SECONDS);
        pool.shutdown();

        assertEquals(true, r1.get("ok"));
        assertEquals(true, r2.get("ok"));
        assertEquals(1, approvalStore.get(approvalId).getConfirmationStep());
        assertEquals(ApprovalState.APPROVED, approvalStore.get(approvalId).getStatus());
    }
}
