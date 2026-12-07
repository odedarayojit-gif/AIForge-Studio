package com.aiforge.backend.service;

import com.aiforge.backend.entity.AgentTask;
import com.aiforge.backend.entity.AgentTaskAction;
import com.aiforge.backend.entity.User;
import com.aiforge.backend.repository.AgentTaskActionRepository;
import com.aiforge.backend.repository.AgentTaskRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class AgentTaskActionIdempotencyTest {

    @Mock
    private AgentTaskRepository taskRepository;

    @Mock
    private AgentTaskActionRepository actionRepository;

    @Mock
    private ProjectFileLeaseService projectFileLeaseService;

    private AgentTaskService service;
    private User owner;
    private AgentTask task;
    private List<AgentTaskAction> storedActions;

    @BeforeEach
    void setUp() {
        lenient().when(projectFileLeaseService.getCurrentTime()).thenAnswer(inv -> Instant.now());
        service = new AgentTaskService(taskRepository, actionRepository, null, projectFileLeaseService);

        owner = new User();
        owner.setId(10L);
        owner.setEmail("owner@example.com");

        task = new AgentTask();
        task.setTaskId("task-idem-1");
        task.setUser(owner);
        task.setGoal("Submit form safely");
        task.setStatus("running");
        task.setWorkerId("worker-1");
        task.setCurrentStep(1);
        task.setCurrentStepDescription("Submit");
        task.setCreatedAt(Instant.now());
        task.setUpdatedAt(Instant.now());
        task.setLeaseExpiresAt(Instant.now().plusSeconds(60));

        storedActions = new ArrayList<>();

        lenient().when(actionRepository.findByTaskIdAndUserForUpdate("task-idem-1", 10L))
                .thenReturn(Optional.of(task));
        lenient().when(taskRepository.findByTaskIdAndUser_Id("task-idem-1", 10L))
                .thenReturn(Optional.of(task));
        lenient().when(actionRepository.findByTask_TaskIdAndTask_User_IdOrderByCreatedAtAsc("task-idem-1", 10L))
                .thenAnswer(inv -> new ArrayList<>(storedActions));
        lenient().when(actionRepository.findByTask_TaskIdAndIdempotencyKey(eq("task-idem-1"), anyString()))
                .thenAnswer(inv -> {
                    String key = inv.getArgument(1);
                    return storedActions.stream()
                            .filter(a -> key.equals(a.getIdempotencyKey()))
                            .findFirst();
                });
        lenient().when(actionRepository.save(any(AgentTaskAction.class)))
                .thenAnswer(inv -> {
                    AgentTaskAction a = inv.getArgument(0);
                    if (!storedActions.contains(a)) {
                        storedActions.add(a);
                    }
                    return a;
                });
        lenient().when(taskRepository.save(any(AgentTask.class))).thenAnswer(inv -> inv.getArgument(0));
    }

    @Test
    void newActionIntentIsPersistedAsStarted() {
        Map<String, Object> res = service.recordWorkerAction(
                owner, "task-idem-1", "worker-1",
                "perform_playwright_action", "click", Map.of("status", "started"),
                "key-1", "started", "submit-btn"
        );

        assertEquals(true, res.get("ok"));
        assertEquals("action_recorded", res.get("status"));
        assertEquals("started", res.get("execution_state"));
        assertEquals("key-1", res.get("idempotency_key"));
        assertEquals(false, res.get("completed"));
        assertEquals(1, storedActions.size());
        assertEquals("started", storedActions.get(0).getExecutionState());
    }

    @Test
    void repeatedStartWithIdenticalKeyDoesNotCreateAnotherRow() {
        service.recordWorkerAction(
                owner, "task-idem-1", "worker-1",
                "perform_playwright_action", "click", Map.of("status", "started"),
                "key-1", "started", "submit-btn"
        );
        Map<String, Object> replay = service.recordWorkerAction(
                owner, "task-idem-1", "worker-1",
                "perform_playwright_action", "click", Map.of("status", "started"),
                "key-1", "started", "submit-btn"
        );

        assertEquals(true, replay.get("ok"));
        assertEquals("action_intent_exists", replay.get("status"));
        assertEquals(true, replay.get("idempotent_replay"));
        assertEquals(1, storedActions.size());
    }

    @Test
    void differentKeysAfterCompletionCreateDistinctActionRecords() {
        service.recordWorkerAction(
                owner, "task-idem-1", "worker-1",
                "perform_playwright_action", "click", Map.of("status", "started"),
                "key-1", "started", "btn-1"
        );
        service.recordWorkerAction(
                owner, "task-idem-1", "worker-1",
                "perform_playwright_action", "click", Map.of("ok", true, "status", "ok"),
                "key-1", "succeeded", "btn-1"
        );
        Map<String, Object> second = service.recordWorkerAction(
                owner, "task-idem-1", "worker-1",
                "perform_playwright_action", "click", Map.of("status", "started"),
                "key-2", "started", "btn-2"
        );

        assertEquals(true, second.get("ok"));
        assertEquals(2, storedActions.size());
        assertEquals("key-1", storedActions.get(0).getIdempotencyKey());
        assertEquals("key-2", storedActions.get(1).getIdempotencyKey());
    }

    @Test
    void sameKeyWithConflictingActionContentIsRejected() {
        service.recordWorkerAction(
                owner, "task-idem-1", "worker-1",
                "perform_playwright_action", "click", Map.of("status", "started"),
                "key-1", "started", "btn-1"
        );
        Map<String, Object> conflict = service.recordWorkerAction(
                owner, "task-idem-1", "worker-1",
                "send_communication_message", "send", Map.of("status", "started"),
                "key-1", "started", "btn-2"
        );

        assertEquals(false, conflict.get("ok"));
        assertEquals("idempotency_conflict", conflict.get("status"));
        assertEquals(1, storedActions.size());
    }

    @Test
    void startedTransitionsToSucceededAndOutcomeUnknownUnderValidLease() {
        service.recordWorkerAction(
                owner, "task-idem-1", "worker-1",
                "send_communication_message", "send", Map.of("status", "started"),
                "key-send", "started", "chat-1"
        );
        Map<String, Object> unknown = service.recordWorkerAction(
                owner, "task-idem-1", "worker-1",
                "send_communication_message", "send", Map.of("status", "timeout"),
                "key-send", "outcome_unknown", "chat-1"
        );
        assertEquals(true, unknown.get("ok"));
        assertEquals("outcome_unknown", storedActions.get(0).getExecutionState());
        assertFalse(storedActions.get(0).isCompleted());

        Map<String, Object> succeeded = service.recordWorkerAction(
                owner, "task-idem-1", "worker-1",
                "send_communication_message", "send", Map.of("ok", true, "status", "reconciled"),
                "key-send", "succeeded", "chat-1"
        );
        assertEquals(true, succeeded.get("ok"));
        assertEquals("succeeded", storedActions.get(0).getExecutionState());
        assertTrue(storedActions.get(0).isCompleted());
        assertTrue(storedActions.get(0).isSuccessful());
    }

    @Test
    void staleWorkerCannotUpdateAfterLeaseReassignment() {
        service.recordWorkerAction(
                owner, "task-idem-1", "worker-1",
                "perform_playwright_action", "click", Map.of("status", "started"),
                "key-1", "started", "btn-1"
        );

        task.setWorkerId("worker-2");
        Map<String, Object> staleUpdate = service.recordWorkerAction(
                owner, "task-idem-1", "worker-1",
                "perform_playwright_action", "click", Map.of("ok", true, "status", "ok"),
                "key-1", "succeeded", "btn-1"
        );

        assertEquals(false, staleUpdate.get("ok"));
        assertEquals("lease_not_owned", staleUpdate.get("status"));
        assertEquals("started", storedActions.get(0).getExecutionState());
    }

    @Test
    void unresolvedActionBlocksStartingSecondConcurrentMutatingIntent() {
        service.recordWorkerAction(
                owner, "task-idem-1", "worker-1",
                "perform_playwright_action", "click", Map.of("status", "started"),
                "key-1", "started", "btn-1"
        );
        Map<String, Object> blocked = service.recordWorkerAction(
                owner, "task-idem-1", "worker-1",
                "send_communication_message", "send", Map.of("status", "started"),
                "key-2", "started", "chat-1"
        );

        assertEquals(false, blocked.get("ok"));
        assertEquals("unresolved_action_pending", blocked.get("status"));
        assertEquals(1, storedActions.size());
    }

    @Test
    void legacyActionRecordsWithoutIdempotencyFieldsRemainReadable() {
        AgentTaskAction legacy = new AgentTaskAction();
        legacy.setTask(task);
        legacy.setAttempt(1);
        legacy.setStep(1);
        legacy.setCompleted(true);
        legacy.setSuccessful(true);
        legacy.setTool("observe_desktop_screen");
        legacy.setAction("observe_desktop_screen");
        legacy.setResultStatus("screen_sent");
        legacy.setCreatedAt(Instant.now());
        storedActions.add(legacy);

        Map<String, Object> taskView = service.getTask(owner, "task-idem-1");
        assertNotNull(taskView);
        assertEquals(true, taskView.get("ok"));
        @SuppressWarnings("unchecked")
        Map<String, Object> taskMap = (Map<String, Object>) taskView.get("task");
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> actions = (List<Map<String, Object>>) taskMap.get("actions");
        assertEquals(1, actions.size());
        assertEquals("observe_desktop_screen", actions.get(0).get("tool"));
        assertFalse(actions.get(0).containsKey("idempotency_key"));
    }

    @Test
    void duplicateSucceededFinalizationReturnsIdempotentReplayWithoutSaving() {
        service.recordWorkerAction(
                owner, "task-idem-1", "worker-1",
                "perform_playwright_action", "click", Map.of("status", "started"),
                "key-dup-ok", "started", "btn-1"
        );
        service.recordWorkerAction(
                owner, "task-idem-1", "worker-1",
                "perform_playwright_action", "click", Map.of("ok", true, "status", "clicked"),
                "key-dup-ok", "succeeded", "btn-1"
        );
        clearInvocations(actionRepository, taskRepository);

        Map<String, Object> replay = service.recordWorkerAction(
                owner, "task-idem-1", "worker-1",
                "perform_playwright_action", "click", Map.of("ok", true, "status", "clicked_again"),
                "key-dup-ok", "succeeded", "btn-1"
        );

        assertEquals(true, replay.get("ok"));
        assertEquals("action_intent_exists", replay.get("status"));
        assertEquals(true, replay.get("idempotent_replay"));
        assertEquals("succeeded", replay.get("execution_state"));
        assertEquals("key-dup-ok", replay.get("idempotency_key"));
        assertEquals("clicked", storedActions.get(0).getResultStatus());
        verify(actionRepository, never()).save(any());
        verify(taskRepository, never()).save(any());
    }

    @Test
    void duplicateFailedFinalizationReturnsIdempotentReplayWithoutSaving() {
        service.recordWorkerAction(
                owner, "task-idem-1", "worker-1",
                "perform_playwright_action", "click", Map.of("status", "started"),
                "key-dup-fail", "started", "btn-1"
        );
        service.recordWorkerAction(
                owner, "task-idem-1", "worker-1",
                "perform_playwright_action", "click", Map.of("ok", false, "status", "element_not_found"),
                "key-dup-fail", "failed", "btn-1"
        );
        clearInvocations(actionRepository, taskRepository);

        Map<String, Object> replay = service.recordWorkerAction(
                owner, "task-idem-1", "worker-1",
                "perform_playwright_action", "click", Map.of("ok", false, "status", "other_error"),
                "key-dup-fail", "failed", "btn-1"
        );

        assertEquals(true, replay.get("ok"));
        assertEquals("action_intent_exists", replay.get("status"));
        assertEquals(true, replay.get("idempotent_replay"));
        assertEquals("failed", replay.get("execution_state"));
        assertEquals("key-dup-fail", replay.get("idempotency_key"));
        assertEquals("element_not_found", storedActions.get(0).getResultStatus());
        verify(actionRepository, never()).save(any());
        verify(taskRepository, never()).save(any());
    }

    @Test
    void conflictingTerminalTransitionsAreRejectedAndPreserveOriginalState() {
        service.recordWorkerAction(
                owner, "task-idem-1", "worker-1",
                "perform_playwright_action", "click", Map.of("status", "started"),
                "key-s", "started", "btn-1"
        );
        service.recordWorkerAction(
                owner, "task-idem-1", "worker-1",
                "perform_playwright_action", "click", Map.of("ok", true, "status", "ok"),
                "key-s", "succeeded", "btn-1"
        );
        service.recordWorkerAction(
                owner, "task-idem-1", "worker-1",
                "perform_playwright_action", "click", Map.of("status", "started"),
                "key-f", "started", "btn-2"
        );
        service.recordWorkerAction(
                owner, "task-idem-1", "worker-1",
                "perform_playwright_action", "click", Map.of("ok", false, "status", "element_not_found"),
                "key-f", "failed", "btn-2"
        );
        clearInvocations(actionRepository, taskRepository);

        Map<String, Object> succToFail = service.recordWorkerAction(
                owner, "task-idem-1", "worker-1",
                "perform_playwright_action", "click", Map.of("ok", false, "status", "err"),
                "key-s", "failed", "btn-1"
        );
        Map<String, Object> failToSucc = service.recordWorkerAction(
                owner, "task-idem-1", "worker-1",
                "perform_playwright_action", "click", Map.of("ok", true, "status", "ok"),
                "key-f", "succeeded", "btn-2"
        );
        Map<String, Object> succToUnknown = service.recordWorkerAction(
                owner, "task-idem-1", "worker-1",
                "perform_playwright_action", "click", Map.of("ok", false, "status", "timeout"),
                "key-s", "outcome_unknown", "btn-1"
        );
        Map<String, Object> failToUnknown = service.recordWorkerAction(
                owner, "task-idem-1", "worker-1",
                "perform_playwright_action", "click", Map.of("ok", false, "status", "timeout"),
                "key-f", "outcome_unknown", "btn-2"
        );

        for (Map<String, Object> res : List.of(succToFail, failToSucc, succToUnknown, failToUnknown)) {
            assertEquals(false, res.get("ok"));
            assertEquals("action_state_immutable", res.get("status"));
        }
        assertEquals("succeeded", storedActions.get(0).getExecutionState());
        assertTrue(storedActions.get(0).isSuccessful());
        assertEquals("failed", storedActions.get(1).getExecutionState());
        assertFalse(storedActions.get(1).isSuccessful());
        verify(actionRepository, never()).save(any());
        verify(taskRepository, never()).save(any());
    }

    @Test
    void outcomeUnknownCanStillFinalizeToFailedUnderValidLease() {
        service.recordWorkerAction(
                owner, "task-idem-1", "worker-1",
                "send_communication_message", "send", Map.of("status", "started"),
                "key-rec-fail", "started", "chat-1"
        );
        service.recordWorkerAction(
                owner, "task-idem-1", "worker-1",
                "send_communication_message", "send", Map.of("status", "bridge_disconnected"),
                "key-rec-fail", "outcome_unknown", "chat-1"
        );

        Map<String, Object> finalized = service.recordWorkerAction(
                owner, "task-idem-1", "worker-1",
                "send_communication_message", "send", Map.of("ok", false, "status", "not_sent"),
                "key-rec-fail", "failed", "chat-1"
        );

        assertEquals(true, finalized.get("ok"));
        assertEquals("failed", storedActions.get(0).getExecutionState());
        assertTrue(storedActions.get(0).isCompleted());
        assertFalse(storedActions.get(0).isSuccessful());
    }

    @Test
    void startedActionBlocksFinishWorkerTaskCompletedWithoutMutatingTask() {
        service.recordWorkerAction(
                owner, "task-idem-1", "worker-1",
                "perform_playwright_action", "click", Map.of("status", "started"),
                "key-fin-1", "started", "#submit"
        );
        clearInvocations(taskRepository);

        Map<String, Object> res = service.finishWorkerTask(owner, "task-idem-1", "worker-1", "completed");

        assertEquals(false, res.get("ok"));
        assertEquals("unresolved_action_pending", res.get("status"));
        assertEquals("running", task.getStatus());
        assertEquals("worker-1", task.getWorkerId());
        verify(taskRepository, never()).save(any());
    }

    @Test
    void outcomeUnknownActionBlocksFinishWorkerTaskCompletedWithoutMutatingTask() {
        service.recordWorkerAction(
                owner, "task-idem-1", "worker-1",
                "send_communication_message", "send", Map.of("status", "started"),
                "key-fin-2", "started", "Alice"
        );
        service.recordWorkerAction(
                owner, "task-idem-1", "worker-1",
                "send_communication_message", "send", Map.of("status", "bridge_disconnected"),
                "key-fin-2", "outcome_unknown", "Alice"
        );
        clearInvocations(taskRepository);

        Map<String, Object> res = service.finishWorkerTask(owner, "task-idem-1", "worker-1", "completed");

        assertEquals(false, res.get("ok"));
        assertEquals("unresolved_action_pending", res.get("status"));
        assertEquals("running", task.getStatus());
        assertEquals("worker-1", task.getWorkerId());
        verify(taskRepository, never()).save(any());
    }

    @Test
    void failedAndCancelledRemainPermittedWithUnresolvedActionHistory() {
        service.recordWorkerAction(
                owner, "task-idem-1", "worker-1",
                "send_communication_message", "send", Map.of("status", "started"),
                "key-fin-3", "started", "Alice"
        );

        Map<String, Object> failRes = service.finishWorkerTask(owner, "task-idem-1", "worker-1", "failed");
        assertEquals(true, failRes.get("ok"));
        assertEquals("failed", task.getStatus());

        task.setStatus("running");
        task.setWorkerId("worker-1");
        task.setLeaseExpiresAt(Instant.now().plusSeconds(60));

        Map<String, Object> cancelRes = service.finishWorkerTask(owner, "task-idem-1", "worker-1", "cancelled");
        assertEquals(true, cancelRes.get("ok"));
        assertEquals("cancelled", task.getStatus());
    }

    @Test
    void finishWorkerTaskCompletedSucceedsWhenAllActionsAreFinalized() {
        service.recordWorkerAction(
                owner, "task-idem-1", "worker-1",
                "perform_playwright_action", "click", Map.of("status", "started"),
                "key-fin-4", "started", "#submit"
        );
        service.recordWorkerAction(
                owner, "task-idem-1", "worker-1",
                "perform_playwright_action", "click", Map.of("ok", true, "status", "ok"),
                "key-fin-4", "succeeded", "#submit"
        );

        Map<String, Object> res = service.finishWorkerTask(owner, "task-idem-1", "worker-1", "completed");

        assertEquals(true, res.get("ok"));
        assertEquals("completed", res.get("status"));
        assertEquals("completed", task.getStatus());
        assertNull(task.getWorkerId());
    }

    @Test
    void normalFinishTaskCompletedBlockedByStartedAndOutcomeUnknownWithoutMutatingTask() {
        service.recordWorkerAction(
                owner, "task-idem-1", "worker-1",
                "perform_playwright_action", "click", Map.of("status", "started"),
                "key-norm-1", "started", "#submit"
        );
        // Simulate expired/released worker lease so normal finishTask is eligible to evaluate completion
        task.setWorkerId(null);
        task.setLeaseExpiresAt(null);
        clearInvocations(taskRepository);

        Map<String, Object> blockedStarted = service.finishTask(owner, "task-idem-1", "completed");
        assertEquals(false, blockedStarted.get("ok"));
        assertEquals("unresolved_action_pending", blockedStarted.get("status"));
        assertEquals("running", task.getStatus());
        verify(taskRepository, never()).save(any());

        task.setWorkerId("worker-1");
        task.setLeaseExpiresAt(Instant.now().plusSeconds(60));
        service.recordWorkerAction(
                owner, "task-idem-1", "worker-1",
                "perform_playwright_action", "click", Map.of("status", "bridge_disconnected"),
                "key-norm-1", "outcome_unknown", "#submit"
        );
        task.setWorkerId(null);
        task.setLeaseExpiresAt(null);
        clearInvocations(taskRepository);

        Map<String, Object> blockedUnknown = service.finishTask(owner, "task-idem-1", "completed");
        assertEquals(false, blockedUnknown.get("ok"));
        assertEquals("unresolved_action_pending", blockedUnknown.get("status"));
        assertEquals("running", task.getStatus());
        verify(taskRepository, never()).save(any());
    }

    @Test
    void normalFinishTaskAllowsFailedCancelledAndCompletedAfterFinalizationAndKeepsWorkerLeaseCheck() {
        service.recordWorkerAction(
                owner, "task-idem-1", "worker-1",
                "send_communication_message", "send", Map.of("status", "started"),
                "key-norm-2", "started", "Alice"
        );

        // Active worker lease still blocks normal completed/failed
        Map<String, Object> ownedBlock = service.finishTask(owner, "task-idem-1", "completed");
        assertEquals(false, ownedBlock.get("ok"));
        assertEquals("worker_owns_task", ownedBlock.get("status"));

        // Cancelled remains permitted even with active worker lease and unresolved action
        Map<String, Object> cancelled = service.finishTask(owner, "task-idem-1", "cancelled");
        assertEquals(true, cancelled.get("ok"));
        assertEquals("cancelled", task.getStatus());

        // Failed remains permitted when worker lease is released even with unresolved action
        task.setStatus("running");
        task.setWorkerId(null);
        task.setLeaseExpiresAt(null);
        Map<String, Object> failed = service.finishTask(owner, "task-idem-1", "failed");
        assertEquals(true, failed.get("ok"));
        assertEquals("failed", task.getStatus());

        // Completed succeeds once unresolved action is finalized
        task.setStatus("running");
        task.setWorkerId("worker-1");
        task.setLeaseExpiresAt(Instant.now().plusSeconds(60));
        service.recordWorkerAction(
                owner, "task-idem-1", "worker-1",
                "send_communication_message", "send", Map.of("ok", true, "status", "confirmed"),
                "key-norm-2", "succeeded", "Alice"
        );
        task.setWorkerId(null);
        task.setLeaseExpiresAt(null);

        Map<String, Object> completed = service.finishTask(owner, "task-idem-1", "completed");
        assertEquals(true, completed.get("ok"));
        assertEquals("completed", completed.get("status"));
        assertEquals("completed", task.getStatus());
    }
}
