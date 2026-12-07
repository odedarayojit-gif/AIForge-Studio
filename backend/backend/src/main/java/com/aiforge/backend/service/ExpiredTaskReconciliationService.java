package com.aiforge.backend.service;

import com.aiforge.backend.entity.AgentTask;
import com.aiforge.backend.entity.AgentTaskAction;
import com.aiforge.backend.entity.ApprovalRequest;
import com.aiforge.backend.entity.ApprovalState;
import com.aiforge.backend.entity.Project;
import com.aiforge.backend.entity.ProjectFileLease;
import com.aiforge.backend.entity.User;
import com.aiforge.backend.repository.AgentTaskActionRepository;
import com.aiforge.backend.repository.AgentTaskRepository;
import com.aiforge.backend.repository.ApprovalRequestRepository;
import com.aiforge.backend.repository.EngineeringTaskPolicyRepository;
import com.aiforge.backend.repository.ProjectFileLeaseRepository;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Instant;
import java.util.*;

/**
 * Step 49G-R8: Guarded one-shot reconciliation for expired historical running tasks.
 * Revalidates all lease, action, approval, file-lease, policy, and relationship invariants
 * under a PESSIMISTIC_WRITE lock before transitioning eligible tasks to 'cancelled'.
 */
@Service
public class ExpiredTaskReconciliationService {

    private static final Set<String> UNRESOLVED_EXECUTION_STATES = Set.of("started", "outcome_unknown");

    private final AgentTaskRepository taskRepository;
    private final AgentTaskActionRepository actionRepository;
    private final ApprovalRequestRepository approvalRequestRepository;
    private final ProjectFileLeaseRepository fileLeaseRepository;
    private final EngineeringTaskPolicyRepository policyRepository;
    private final TransactionTemplate readOnlyTxTemplate;
    private final TransactionTemplate writeTxTemplate;

    public ExpiredTaskReconciliationService(
            AgentTaskRepository taskRepository,
            AgentTaskActionRepository actionRepository,
            ApprovalRequestRepository approvalRequestRepository,
            ProjectFileLeaseRepository fileLeaseRepository,
            EngineeringTaskPolicyRepository policyRepository,
            PlatformTransactionManager transactionManager
    ) {
        this.taskRepository = taskRepository;
        this.actionRepository = actionRepository;
        this.approvalRequestRepository = approvalRequestRepository;
        this.fileLeaseRepository = fileLeaseRepository;
        this.policyRepository = policyRepository;
        this.readOnlyTxTemplate = new TransactionTemplate(transactionManager);
        this.readOnlyTxTemplate.setReadOnly(true);
        this.writeTxTemplate = new TransactionTemplate(transactionManager);
        this.writeTxTemplate.setPropagationBehavior(org.springframework.transaction.TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    }

    public record CandidateCheck(boolean eligible, String reason) {}

    public record ReconciliationSummary(
            int eligibleFound,
            int reconciledCount,
            int idempotentCount,
            int skippedCount,
            Map<String, String> outcomesByTaskId
    ) {}

    public List<String> findEligibleCandidateTaskIds(Instant now) {
        Instant evalTime = now != null ? now : Instant.now();
        return readOnlyTxTemplate.execute(status -> {
            List<AgentTask> running = taskRepository.findAllByStatusOrderByCreatedAtAsc("running");
            List<String> eligible = new ArrayList<>();
            for (AgentTask t : running) {
                if (evaluateCandidate(t, evalTime).eligible()) {
                    eligible.add(t.getTaskId());
                }
            }
            return eligible;
        });
    }

    public String reconcileExpiredTask(String taskId, String batchId, Instant now) {
        return writeTxTemplate.execute(txStatus -> {
            Instant evalTime = now != null ? now : Instant.now();
            String cleanBatch = (batchId == null || batchId.isBlank()) ? "r8-reconcile" : batchId.trim();
            String idemKey = truncate("reconcile_expired:" + cleanBatch + ":" + taskId, 128);

            if (actionRepository.findByTask_TaskIdAndIdempotencyKey(taskId, idemKey).isPresent()) {
                return "RECONCILED_IDEMPOTENT";
            }

            Optional<AgentTask> lockedOpt = taskRepository.findByTaskIdForUpdate(taskId);
            if (lockedOpt.isEmpty()) {
                return "SKIPPED_TASK_NOT_FOUND";
            }
            AgentTask task = lockedOpt.get();

            CandidateCheck check = evaluateCandidate(task, evalTime);
            if (!check.eligible()) {
                return "SKIPPED_" + check.reason().toUpperCase(Locale.ROOT);
            }

            AgentTaskAction audit = new AgentTaskAction();
            audit.setTask(task);
            audit.setStep(Math.max(0, task.getCurrentStep()));
            audit.setTool("system_reconciliation");
            audit.setAction("reconcile_expired_running_task");
            audit.setAttempt(1);
            audit.setResultStatus("reconciled_cancelled");
            audit.setSuccessful(true);
            audit.setCompleted(true);
            audit.setExecutionState("succeeded");
            audit.setIdempotencyKey(idemKey);
            audit.setTarget(truncate("batch=" + cleanBatch, 255));
            audit.setCreatedAt(evalTime);
            actionRepository.save(audit);

            task.setStatus("cancelled");
            task.setWorkerId(null);
            task.setLeaseExpiresAt(null);
            task.setFinishedAt(evalTime);
            task.setUpdatedAt(evalTime);
            task.setCurrentStepDescription(truncate("Reconciled expired stale lease (" + cleanBatch + ") at " + evalTime, 500));
            taskRepository.save(task);

            return "RECONCILED";
        });
    }

    public ReconciliationSummary reconcileAllEligible(String batchId, Instant now) {
        Instant evalTime = now != null ? now : Instant.now();
        List<String> candidateIds = findEligibleCandidateTaskIds(evalTime);
        int reconciled = 0;
        int idempotent = 0;
        int skipped = 0;
        Map<String, String> outcomes = new LinkedHashMap<>();

        for (String taskId : candidateIds) {
            String outcome = reconcileExpiredTask(taskId, batchId, evalTime);
            outcomes.put(taskId, outcome);
            if ("RECONCILED".equals(outcome)) {
                reconciled++;
            } else if ("RECONCILED_IDEMPOTENT".equals(outcome)) {
                idempotent++;
            } else {
                skipped++;
            }
        }
        return new ReconciliationSummary(candidateIds.size(), reconciled, idempotent, skipped, outcomes);
    }

    public CandidateCheck evaluateCandidate(AgentTask task, Instant now) {
        if (task == null) {
            return new CandidateCheck(false, "task_null");
        }
        if (!"running".equals(task.getStatus())) {
            return new CandidateCheck(false, "status_not_running");
        }
        if (task.getLeaseExpiresAt() == null || task.getLeaseExpiresAt().isAfter(now)) {
            return new CandidateCheck(false, "lease_unexpired_or_missing");
        }
        User user = task.getUser();
        if (user == null || user.getId() == null || user.getEmail() == null || user.getEmail().isBlank()) {
            return new CandidateCheck(false, "invalid_user_relationship");
        }
        Project project = task.getProject();
        if (project != null) {
            if (project.getId() == null || project.getUserEmail() == null
                    || !project.getUserEmail().equalsIgnoreCase(user.getEmail())) {
                return new CandidateCheck(false, "invalid_project_relationship");
            }
        }
        if (EngineeringPolicyService.isEngineeringTaskType(task.getTaskType())
                || policyRepository.findByTask_TaskId(task.getTaskId()).isPresent()) {
            return new CandidateCheck(false, "engineering_task_excluded");
        }
        List<AgentTaskAction> actions = actionRepository.findByTask_TaskIdAndTask_User_IdOrderByCreatedAtAsc(
                task.getTaskId(), user.getId()
        );
        for (AgentTaskAction act : actions) {
            String st = act.getExecutionState() == null ? "" : act.getExecutionState().trim().toLowerCase(Locale.ROOT);
            if (UNRESOLVED_EXECUTION_STATES.contains(st)) {
                return new CandidateCheck(false, "unresolved_action_exists");
            }
        }
        List<ApprovalRequest> pending = approvalRequestRepository.findByTask_TaskIdAndStatusOrderByCreatedAtAsc(
                task.getTaskId(), ApprovalState.PENDING
        );
        if (!pending.isEmpty()) {
            return new CandidateCheck(false, "pending_approval_exists");
        }
        List<ProjectFileLease> leases = fileLeaseRepository.findByTaskId(task.getTaskId());
        for (ProjectFileLease lease : leases) {
            if (ProjectFileLease.STATE_HELD.equals(lease.getState())
                    && lease.getLeaseExpiresAt() != null
                    && lease.getLeaseExpiresAt().isAfter(now)) {
                return new CandidateCheck(false, "active_file_lease_exists");
            }
        }
        return new CandidateCheck(true, "eligible");
    }

    private static String truncate(String s, int max) {
        if (s == null) return null;
        return s.length() <= max ? s : s.substring(0, max);
    }
}
