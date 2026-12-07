package com.aiforge.backend.service;

import com.aiforge.backend.entity.*;
import com.aiforge.backend.repository.AgentTaskActionRepository;
import com.aiforge.backend.repository.AgentTaskRepository;
import com.aiforge.backend.repository.ApprovalRequestRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.time.Instant;
import java.util.*;
import java.util.concurrent.*;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class ApprovalGateAndDependencyTest {

    @Mock
    private ApprovalRequestRepository approvalRepository;

    @Mock
    private AgentTaskRepository taskRepository;

    @Mock
    private AgentTaskActionRepository actionRepository;

    @Mock
    private ProjectFileLeaseService projectFileLeaseService;

    private ApprovalGateService approvalService;
    private AgentTaskService taskService;

    private User owner;
    private User otherUser;
    private Map<String, AgentTask> taskStore;
    private Map<String, ApprovalRequest> approvalStore;
    private Map<String, AgentTaskAction> actionStore;

    @BeforeEach
    void setUp() {
        owner = new User();
        owner.setId(1L);
        owner.setEmail("owner@aiforge.local");

        otherUser = new User();
        otherUser.setId(2L);
        otherUser.setEmail("other@aiforge.local");

        taskStore = new LinkedHashMap<>();
        approvalStore = new LinkedHashMap<>();
        actionStore = new LinkedHashMap<>();

        lenient().when(projectFileLeaseService.getCurrentTime()).thenAnswer(inv -> Instant.now());

        lenient().when(taskRepository.save(any(AgentTask.class))).thenAnswer(inv -> {
            AgentTask t = inv.getArgument(0);
            taskStore.put(t.getTaskId(), t);
            return t;
        });

        lenient().when(taskRepository.findByTaskIdAndUser_Id(anyString(), anyLong())).thenAnswer(inv -> {
            String tid = inv.getArgument(0);
            Long uid = inv.getArgument(1);
            AgentTask t = taskStore.get(tid);
            if (t != null && t.getUser() != null && Objects.equals(t.getUser().getId(), uid)) {
                return Optional.of(t);
            }
            return Optional.empty();
        });

        lenient().when(taskRepository.findByTaskIdAndUserForUpdate(anyString(), anyLong())).thenAnswer(inv -> {
            String tid = inv.getArgument(0);
            Long uid = inv.getArgument(1);
            AgentTask t = taskStore.get(tid);
            if (t != null && t.getUser() != null && Objects.equals(t.getUser().getId(), uid)) {
                return Optional.of(t);
            }
            return Optional.empty();
        });

        lenient().when(taskRepository.findAllByUser_IdAndStatusInOrderByCreatedAtDesc(anyLong(), anyCollection())).thenAnswer(inv -> {
            Long uid = inv.getArgument(0);
            Collection<String> statuses = inv.getArgument(1);
            return taskStore.values().stream()
                    .filter(t -> t.getUser() != null && Objects.equals(t.getUser().getId(), uid))
                    .filter(t -> statuses.contains(t.getStatus()))
                    .toList();
        });

        lenient().when(taskRepository.findClaimableTasksForUpdate(anyLong(), anyCollection(), any(Instant.class), anyString(), any()))
                .thenAnswer(inv -> {
                    Long uid = inv.getArgument(0);
                    Collection<String> statuses = inv.getArgument(1);
                    Instant now = inv.getArgument(2);
                    String workerId = inv.getArgument(3);
                    return taskStore.values().stream()
                            .filter(t -> t.getUser() != null && Objects.equals(t.getUser().getId(), uid))
                            .filter(t -> statuses.contains(t.getStatus()))
                            .filter(t -> t.getWorkerId() == null
                                    || t.getLeaseExpiresAt() == null
                                    || !t.getLeaseExpiresAt().isAfter(now)
                                    || workerId.equals(t.getWorkerId()))
                            .toList();
                });

        lenient().when(approvalRepository.save(any(ApprovalRequest.class))).thenAnswer(inv -> {
            ApprovalRequest ar = inv.getArgument(0);
            approvalStore.put(ar.getApprovalId(), ar);
            return ar;
        });

        lenient().when(approvalRepository.findOwnedForUpdate(anyString(), anyString(), anyLong())).thenAnswer(inv -> {
            String aid = inv.getArgument(0);
            String tid = inv.getArgument(1);
            Long uid = inv.getArgument(2);
            ApprovalRequest ar = approvalStore.get(aid);
            if (ar != null && ar.getTask().getTaskId().equals(tid) && Objects.equals(ar.getUser().getId(), uid)) {
                return Optional.of(ar);
            }
            return Optional.empty();
        });

        lenient().when(approvalRepository.findByTask_TaskIdAndIdempotencyKey(anyString(), anyString())).thenAnswer(inv -> {
            String tid = inv.getArgument(0);
            String key = inv.getArgument(1);
            return approvalStore.values().stream()
                    .filter(ar -> ar.getTask().getTaskId().equals(tid) && Objects.equals(ar.getIdempotencyKey(), key))
                    .findFirst();
        });

        lenient().when(approvalRepository.findByTask_TaskIdAndUser_IdOrderByCreatedAtAsc(anyString(), anyLong())).thenAnswer(inv -> {
            String tid = inv.getArgument(0);
            Long uid = inv.getArgument(1);
            return approvalStore.values().stream()
                    .filter(ar -> ar.getTask().getTaskId().equals(tid) && Objects.equals(ar.getUser().getId(), uid))
                    .toList();
        });

        lenient().when(approvalRepository.findByTask_TaskIdAndStatusOrderByCreatedAtAsc(anyString(), any(ApprovalState.class))).thenAnswer(inv -> {
            String tid = inv.getArgument(0);
            ApprovalState st = inv.getArgument(1);
            return approvalStore.values().stream()
                    .filter(ar -> ar.getTask().getTaskId().equals(tid) && ar.getStatus() == st)
                    .toList();
        });

        lenient().when(actionRepository.save(any(AgentTaskAction.class))).thenAnswer(inv -> {
            AgentTaskAction act = inv.getArgument(0);
            actionStore.put(act.getTask().getTaskId() + ":" + act.getIdempotencyKey(), act);
            return act;
        });

        lenient().when(actionRepository.findByTask_TaskIdAndIdempotencyKey(anyString(), anyString())).thenAnswer(inv -> {
            String tid = inv.getArgument(0);
            String key = inv.getArgument(1);
            return Optional.ofNullable(actionStore.get(tid + ":" + key));
        });

        approvalService = new ApprovalGateService(approvalRepository, taskRepository, actionRepository);
        taskService = new AgentTaskService(taskRepository, actionRepository, null, projectFileLeaseService);
    }

    private AgentTask createTask(User user, String id, String status) {
        AgentTask t = new AgentTask();
        t.setTaskId(id);
        t.setUser(user);
        t.setGoal("Goal " + id);
        t.setStatus(status);
        t.setCreatedAt(Instant.now());
        t.setUpdatedAt(Instant.now());
        t.setCurrentStep(1);
        t.setCurrentStepDescription("Running");
        taskStore.put(id, t);
        return t;
    }

    @Test
    void approvalOwnerAuthorizationAndWrongOwnerRejection() {
        AgentTask t = createTask(owner, "task-1", "running");
        Map<String, Object> prep = approvalService.prepareApproval(
                owner, "task-1", "send_message", "Alice", "Send proposal to Alice",
                Map.of("recipient", "Alice", "message", "Hello"), "key-1", "HIGH", 900L
        );
        assertEquals(true, prep.get("ok"));
        assertEquals("waiting_user", t.getStatus());

        String approvalId = (String) ((Map<?, ?>) prep.get("approval")).get("approval_id");
        Map<String, Object> wrongOwner = approvalService.approve(otherUser, "task-1", approvalId, null, "hack");
        assertEquals(false, wrongOwner.get("ok"));
        assertEquals("task_not_found", wrongOwner.get("status"));

        Map<String, Object> rightOwner = approvalService.approve(owner, "task-1", approvalId, null, "ok");
        assertEquals(true, rightOwner.get("ok"));
        assertEquals("approved", rightOwner.get("status"));
        assertEquals("queued", t.getStatus());
    }

    @Test
    void payloadMutationInvalidatesApprovalAndIdempotency() {
        createTask(owner, "task-2", "running");
        Map<String, Object> payload = Map.of("recipient", "Bob", "message", "Offer $100");
        Map<String, Object> prep = approvalService.prepareApproval(
                owner, "task-2", "send_message", "Bob", "Send offer", payload, "key-2", "HIGH", 900L
        );
        String approvalId = (String) ((Map<?, ?>) prep.get("approval")).get("approval_id");
        String hash = (String) ((Map<?, ?>) prep.get("approval")).get("payload_hash");

        // Same key with mutated payload is rejected
        Map<String, Object> mutatedPrep = approvalService.prepareApproval(
                owner, "task-2", "send_message", "Bob", "Send offer",
                Map.of("recipient", "Bob", "message", "Offer $9999"), "key-2", "HIGH", 900L
        );
        assertEquals(false, mutatedPrep.get("ok"));
        assertEquals("payload_mismatch", mutatedPrep.get("status"));

        // Approve with wrong expected hash fails
        Map<String, Object> badApprove = approvalService.approve(owner, "task-2", approvalId, "deadbeef", null);
        assertEquals(false, badApprove.get("ok"));
        assertEquals("payload_mismatch", badApprove.get("status"));

        // Approve with exact hash succeeds, then worker execution with mutated hash fails
        assertEquals(true, approvalService.approve(owner, "task-2", approvalId, hash, null).get("ok"));
        AgentTask t = taskStore.get("task-2");
        t.setStatus("running");
        t.setWorkerId("worker-1");
        t.setLeaseExpiresAt(Instant.now().plusSeconds(60));

        Map<String, Object> badExec = approvalService.beginApprovedExecution(
                owner, "task-2", approvalId, "worker-1",
                ApprovalGateService.computeCanonicalPayloadHash(Map.of("recipient", "Bob", "message", "Offer $9999"))
        );
        assertEquals(false, badExec.get("ok"));
        assertEquals("payload_mismatch", badExec.get("status"));
    }

    @Test
    void expiredApprovalAndTerminalTaskAreRejected() {
        AgentTask t = createTask(owner, "task-3", "running");
        Map<String, Object> prep = approvalService.prepareApproval(
                owner, "task-3", "social_publish", "YouTube", "Publish video",
                Map.of("title", "Demo"), "key-3", "HIGH", 1L
        );
        String approvalId = (String) ((Map<?, ?>) prep.get("approval")).get("approval_id");
        approvalStore.get(approvalId).setExpiresAt(Instant.now().minusSeconds(5));

        Map<String, Object> expired = approvalService.approve(owner, "task-3", approvalId, null, null);
        assertEquals(false, expired.get("ok"));
        assertEquals("approval_expired", expired.get("status"));

        t.setStatus("completed");
        Map<String, Object> onTerminal = approvalService.prepareApproval(
                owner, "task-3", "social_publish", "YouTube", "Publish again",
                Map.of("title", "Demo 2"), "key-3b", "HIGH", 60L
        );
        assertEquals(false, onTerminal.get("ok"));
        assertEquals("task_terminal", onTerminal.get("status"));
    }

    @Test
    void lostLeaseAndOutcomeUnknownBlockRetryAndConcurrentExecution() {
        AgentTask t = createTask(owner, "task-4", "running");
        Map<String, Object> prep = approvalService.prepareApproval(
                owner, "task-4", "send_message", "Client", "Send invoice",
                Map.of("amount", 500), "key-4", "HIGH", 900L
        );
        String approvalId = (String) ((Map<?, ?>) prep.get("approval")).get("approval_id");
        String hash = (String) ((Map<?, ?>) prep.get("approval")).get("payload_hash");

        assertEquals(true, approvalService.approve(owner, "task-4", approvalId, hash, null).get("ok"));

        // Duplicate approve is idempotent
        Map<String, Object> dupApprove = approvalService.approve(owner, "task-4", approvalId, hash, null);
        assertEquals(true, dupApprove.get("ok"));
        assertEquals(true, dupApprove.get("idempotent_replay"));

        // Lost lease rejected
        t.setStatus("running");
        t.setWorkerId("worker-1");
        t.setLeaseExpiresAt(Instant.now().minusSeconds(10));
        Map<String, Object> lostLease = approvalService.beginApprovedExecution(owner, "task-4", approvalId, "worker-1", hash);
        assertEquals(false, lostLease.get("ok"));
        assertEquals("lease_not_owned", lostLease.get("status"));

        // Valid lease -> worker-1 begins execution; worker-2 cannot execute concurrently
        t.setLeaseExpiresAt(Instant.now().plusSeconds(60));
        assertEquals(true, approvalService.beginApprovedExecution(owner, "task-4", approvalId, "worker-1", hash).get("ok"));
        t.setWorkerId("worker-2");
        Map<String, Object> concurrent = approvalService.beginApprovedExecution(owner, "task-4", approvalId, "worker-2", hash);
        assertEquals(false, concurrent.get("ok"));
        assertEquals("execution_in_progress", concurrent.get("status"));

        // Finalize as OUTCOME_UNKNOWN -> blind retry blocked
        assertEquals(true, approvalService.completeApprovedExecution(owner, "task-4", approvalId, "worker-1", "OUTCOME_UNKNOWN", "network timeout").get("ok"));
        Map<String, Object> retry = approvalService.beginApprovedExecution(owner, "task-4", approvalId, "worker-2", hash);
        assertEquals(false, retry.get("ok"));
        assertEquals("outcome_unknown", retry.get("status"));
    }

    @Test
    void multipleApprovalsAndCriticalTwoStepConfirmation() {
        AgentTask t = createTask(owner, "task-5", "running");
        Map<String, Object> p1 = approvalService.prepareApproval(
                owner, "task-5", "send_message", "Client", "Send msg",
                Map.of("msg", "Hi"), "k-a", "HIGH", 900L
        );
        Map<String, Object> p2 = approvalService.prepareApproval(
                owner, "task-5", "live_order", "Broker:AAPL", "Buy 10 AAPL",
                Map.of("symbol", "AAPL", "qty", 10), "k-b", "CRITICAL", 300L
        );
        String id1 = (String) ((Map<?, ?>) p1.get("approval")).get("approval_id");
        String id2 = (String) ((Map<?, ?>) p2.get("approval")).get("approval_id");

        // Approving first keeps task in waiting_user because second is still PENDING
        approvalService.approve(owner, "task-5", id1, null, null);
        assertEquals("waiting_user", t.getStatus());

        // CRITICAL requires two distinct confirmation steps
        Map<String, Object> step1 = approvalService.approve(owner, "task-5", id2, null, "step 1");
        assertEquals("confirmation_step_recorded", step1.get("status"));
        assertEquals("waiting_user", t.getStatus());

        Map<String, Object> step2 = approvalService.approve(owner, "task-5", id2, null, "step 2");
        assertEquals("approved", step2.get("status"));
        assertEquals("queued", t.getStatus());

        @SuppressWarnings("unchecked")
        List<Map<String, Object>> all = (List<Map<String, Object>>) approvalService.listApprovals(owner, "task-5").get("approvals");
        assertEquals(2, all.size());
    }

    @Test
    void taskDependencyValidationCyclesCrossOwnerAndClaimOrder() {
        Map<String, Object> parentRes = taskService.startTask(
                owner, "Step 1: Research", null, null, false, "research", null, null, "{\"stage\":1}"
        );
        String parentId = (String) ((Map<?, ?>) parentRes.get("task")).get("task_id");

        // Cross-owner dependency rejected
        Map<String, Object> crossOwner = taskService.startTask(
                otherUser, "Cross owner child", null, null, false, "publish", null, List.of(parentId), null
        );
        assertEquals(false, crossOwner.get("ok"));
        assertEquals("dependency_task_not_found", crossOwner.get("status"));

        // Valid child depending on parent
        Map<String, Object> childRes = taskService.startTask(
                owner, "Step 2: Publish", null, null, false, "publish", parentId, List.of(parentId), "{\"stage\":2}"
        );
        String childId = (String) ((Map<?, ?>) childRes.get("task")).get("task_id");

        // Cycle prevention: parent cannot depend on child
        Map<String, Object> cycle = taskService.updateTaskDependencies(owner, parentId, List.of(childId));
        assertEquals(false, cycle.get("ok"));
        assertEquals("dependency_cycle", cycle.get("status"));

        // Claiming while parent is queued claims parent, never child
        WorkspaceSessionService ws = new WorkspaceSessionService();
        org.springframework.test.util.ReflectionTestUtils.setField(taskService, "workspaceSessionService", ws);
        String sid = ws.createOrGetActiveSession(owner.getId(), null).getSessionId();
        ws.authorizeTask(owner.getId(), sid, parentId);
        ws.authorizeTask(owner.getId(), sid, childId);

        Map<String, Object> claim1 = taskService.claimNextTask(owner, "w-1", 60, sid);
        assertEquals("claimed", claim1.get("status"));
        assertEquals(parentId, ((Map<?, ?>) claim1.get("task")).get("task_id"));

        // Second claim while parent is running must NOT claim child
        Map<String, Object> claim2 = taskService.claimNextTask(owner, "w-2", 60, sid);
        assertEquals("no_task", claim2.get("status"));

        // Failed/cancelled parent must NOT release child
        taskStore.get(parentId).setStatus("failed");
        Map<String, Object> claimAfterFail = taskService.claimNextTask(owner, "w-2", 60, sid);
        assertEquals("no_task", claimAfterFail.get("status"));

        // Completed parent releases child
        taskStore.get(parentId).setStatus("completed");
        Map<String, Object> claim3 = taskService.claimNextTask(owner, "w-2", 60, sid);
        assertEquals("claimed", claim3.get("status"));
        assertEquals(childId, ((Map<?, ?>) claim3.get("task")).get("task_id"));
    }
}
