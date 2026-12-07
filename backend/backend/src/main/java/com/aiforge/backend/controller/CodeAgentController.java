package com.aiforge.backend.controller;

import com.aiforge.backend.dto.FileLeaseAcquireRequest;
import com.aiforge.backend.dto.FileLeaseDto;
import com.aiforge.backend.dto.FileLeaseResponse;
import com.aiforge.backend.entity.User;
import com.aiforge.backend.repository.ProjectRepository;
import com.aiforge.backend.repository.UserRepository;
import com.aiforge.backend.service.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;
import com.aiforge.backend.entity.Project;
import com.aiforge.backend.service.DependencyGraphService;
import com.aiforge.backend.service.BatchFixPlannerService;
import com.aiforge.backend.service.BatchFixContextService;
import com.aiforge.backend.service.BatchFixExecutorService;
import com.aiforge.backend.service.BatchFixApplyService;

@RestController
@RequestMapping("/api/v1/code-agent")
public class CodeAgentController {

    private final CodeAgentService codeAgentService;
    private final ProjectService projectService;
    private final ProjectDiagnosticService projectDiagnosticService;
    private final MultiErrorFixService multiErrorFixService;
    private final ImportDependencyService importDependencyService;
    private final DependencyGraphService dependencyGraphService;
    private final BatchFixPlannerService batchFixPlannerService;
    private final BatchFixContextService batchFixContextService;
    private final BatchFixExecutorService batchFixExecutorService;
    private final BatchFixApplyService batchFixApplyService;
    private final CodeAgentProgressService codeAgentProgressService;
    private final CodeAgentSessionService codeAgentSessionService;
    private final ChatService chatService;
    private final UniversalAgentService universalAgentService;
    private final DesktopCommandService desktopCommandService;
    private final UserRepository userRepository;
    private final ProjectRepository projectRepository;
    private final ProjectFileEditService projectFileEditService;

    @Autowired(required = false)
    private GuardedProjectFileWriterService guardedFileWriterService;

    @Autowired(required = false)
    private ProjectFileLeaseService projectFileLeaseService;

    @Autowired(required = false)
    private AgentTaskService agentTaskService;

    @Autowired(required = false)
    private EngineeringPolicyService engineeringPolicyService;

    @Autowired(required = false)
    private AutonomyClassificationService autonomyClassificationService;

    @Autowired(required = false)
    private com.aiforge.backend.repository.AgentTaskRepository agentTaskRepository;

    @Autowired(required = false)
    private com.aiforge.backend.repository.ApprovalRequestRepository approvalRequestRepository;

    @Autowired(required = false)
    private ProjectInventoryService projectInventoryService;

    @Autowired(required = false)
    private ProjectContextService projectContextService;

    @Autowired(required = false)
    private SecretProtectionService secretProtectionService;

    @Autowired
    public CodeAgentController(
            CodeAgentService codeAgentService,
            ProjectService projectService,
            ProjectDiagnosticService projectDiagnosticService,
            MultiErrorFixService multiErrorFixService,
            ImportDependencyService importDependencyService,
            DependencyGraphService dependencyGraphService,
            BatchFixPlannerService batchFixPlannerService,
            BatchFixContextService batchFixContextService,
            BatchFixExecutorService batchFixExecutorService,
            BatchFixApplyService batchFixApplyService,
            CodeAgentProgressService codeAgentProgressService,
            CodeAgentSessionService codeAgentSessionService,
            ChatService chatService,
            UniversalAgentService universalAgentService,
            DesktopCommandService desktopCommandService,
            UserRepository userRepository,
            ProjectRepository projectRepository,
            ProjectFileEditService projectFileEditService
    ) {
        this.codeAgentService = codeAgentService;
        this.projectService = projectService;
        this.projectDiagnosticService =
                projectDiagnosticService;
        this.multiErrorFixService =
                multiErrorFixService;
        this.importDependencyService = importDependencyService;
        this.dependencyGraphService = dependencyGraphService;
        this.batchFixPlannerService = batchFixPlannerService;
        this.batchFixContextService = batchFixContextService;
        this.batchFixExecutorService = batchFixExecutorService;
        this.batchFixApplyService = batchFixApplyService;
        this.codeAgentProgressService =
                codeAgentProgressService;
        this.codeAgentSessionService =
                codeAgentSessionService;
        this.chatService =
                chatService;
        this.universalAgentService =
                universalAgentService;
        this.desktopCommandService =
                desktopCommandService;
        this.userRepository = userRepository;
        this.projectRepository = projectRepository;
        this.projectFileEditService = projectFileEditService;
    }

    public CodeAgentController(
            CodeAgentService codeAgentService,
            ProjectService projectService,
            ProjectDiagnosticService projectDiagnosticService,
            MultiErrorFixService multiErrorFixService,
            ImportDependencyService importDependencyService,
            DependencyGraphService dependencyGraphService,
            BatchFixPlannerService batchFixPlannerService,
            BatchFixContextService batchFixContextService,
            BatchFixExecutorService batchFixExecutorService,
            BatchFixApplyService batchFixApplyService,
            CodeAgentProgressService codeAgentProgressService,
            CodeAgentSessionService codeAgentSessionService,
            ChatService chatService,
            UniversalAgentService universalAgentService,
            DesktopCommandService desktopCommandService,
            UserRepository userRepository,
            ProjectRepository projectRepository
    ) {
        this(
                codeAgentService,
                projectService,
                projectDiagnosticService,
                multiErrorFixService,
                importDependencyService,
                dependencyGraphService,
                batchFixPlannerService,
                batchFixContextService,
                batchFixExecutorService,
                batchFixApplyService,
                codeAgentProgressService,
                codeAgentSessionService,
                chatService,
                universalAgentService,
                desktopCommandService,
                userRepository,
                projectRepository,
                null
        );
    }

    public CodeAgentController(
            CodeAgentService codeAgentService,
            ProjectService projectService,
            ProjectDiagnosticService projectDiagnosticService,
            MultiErrorFixService multiErrorFixService,
            ImportDependencyService importDependencyService,
            DependencyGraphService dependencyGraphService,
            BatchFixPlannerService batchFixPlannerService,
            BatchFixContextService batchFixContextService,
            BatchFixExecutorService batchFixExecutorService,
            BatchFixApplyService batchFixApplyService,
            CodeAgentProgressService codeAgentProgressService,
            CodeAgentSessionService codeAgentSessionService,
            ChatService chatService,
            UniversalAgentService universalAgentService,
            DesktopCommandService desktopCommandService,
            UserRepository userRepository
    ) {
        this(
                codeAgentService,
                projectService,
                projectDiagnosticService,
                multiErrorFixService,
                importDependencyService,
                dependencyGraphService,
                batchFixPlannerService,
                batchFixContextService,
                batchFixExecutorService,
                batchFixApplyService,
                codeAgentProgressService,
                codeAgentSessionService,
                chatService,
                universalAgentService,
                desktopCommandService,
                userRepository,
                null
        );
    }

    public CodeAgentController(
            CodeAgentService codeAgentService,
            ProjectService projectService,
            ProjectDiagnosticService projectDiagnosticService,
            MultiErrorFixService multiErrorFixService,
            ImportDependencyService importDependencyService,
            DependencyGraphService dependencyGraphService,
            BatchFixPlannerService batchFixPlannerService,
            BatchFixContextService batchFixContextService,
            BatchFixExecutorService batchFixExecutorService,
            BatchFixApplyService batchFixApplyService,
            CodeAgentProgressService codeAgentProgressService,
            CodeAgentSessionService codeAgentSessionService,
            ChatService chatService,
            UniversalAgentService universalAgentService,
            DesktopCommandService desktopCommandService
    ) {
        this(
                codeAgentService,
                projectService,
                projectDiagnosticService,
                multiErrorFixService,
                importDependencyService,
                dependencyGraphService,
                batchFixPlannerService,
                batchFixContextService,
                batchFixExecutorService,
                batchFixApplyService,
                codeAgentProgressService,
                codeAgentSessionService,
                chatService,
                universalAgentService,
                desktopCommandService,
                null,
                null
        );
    }

    private User resolveAuthenticatedUserAndVerifyOwnership(Long projectId) {
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        if (auth == null || !auth.isAuthenticated() || "anonymousUser".equals(auth.getName())) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "User must be authenticated");
        }

        if (userRepository == null) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "UserRepository is required");
        }

        User user = userRepository.findByEmail(auth.getName())
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.UNAUTHORIZED, "User not found"));

        if (projectId != null && projectRepository != null) {
            projectRepository.findByIdAndUserEmail(projectId, user.getEmail())
                    .orElseThrow(() -> new ResponseStatusException(HttpStatus.FORBIDDEN, "Project not owned by user: " + projectId));
        }

        return user;
    }

    private void verifyProjectOwnership(Long projectId, Object requestBody) {
        if (requestBody == null) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Request body cannot be null");
        }
        if (projectId == null) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Project ID cannot be null");
        }
        resolveAuthenticatedUserAndVerifyOwnership(projectId);
    }


    // =========================================
    // ANALYZE LOCAL PROJECT
    // =========================================

    @PostMapping("/analyze")
    public String analyzeProject(
            @RequestBody CodeAgentRequest request
    ) {
        verifyProjectOwnership(request == null ? null : request.getProjectId(), request);

        String projectPath =
                projectService.resolveProjectPath(
                        request.getProjectId()
                );

        return codeAgentService.analyzeProject(
                projectPath,
                request.getRequest()
        );
    }

    @PostMapping("/dependency-graph")
    public DependencyGraphService.DependencyGraphResult dependencyGraph(
            @RequestBody RollbackRequest.DependencyGraphRequest request
    ) {
        verifyProjectOwnership(request == null ? null : request.getProjectId(), request);

        String projectPath =
                projectService.resolveProjectPath(
                        request.getProjectId()
                );

        int depth =
                request.getDepth() == null
                        ? 2
                        : request.getDepth();

        return dependencyGraphService.trace(
                projectPath,
                request.getFilePath(),
                depth
        );
    }

    @PostMapping("/fix-batch-plan")
    public BatchFixPlannerService.FixBatch createFixBatch(
            @RequestBody FixBatchRequest request
    ) {
        verifyProjectOwnership(request == null ? null : request.getProjectId(), request);

        String projectPath =
                projectService.resolveProjectPath(
                        request.getProjectId()
                );

        return batchFixPlannerService.createFixBatch(
                projectPath,
                request.getErrorFile(),
                request.getErrorMessage()
        );
    }


    @PostMapping("/fix-batch-context")
    public BatchFixContextService.BatchContext buildFixBatchContext(
            @RequestBody FixBatchRequest request
    ) {
        verifyProjectOwnership(request == null ? null : request.getProjectId(), request);

        String projectPath =
                projectService.resolveProjectPath(
                        request.getProjectId()
                );


        BatchFixPlannerService.FixBatch batch =
                batchFixPlannerService.createFixBatch(
                        projectPath,
                        request.getErrorFile(),
                        request.getErrorMessage()
                );


        return batchFixContextService.buildContext(
                projectPath,
                batch
        );
    }


    // =========================================
// EXECUTE COMPLETE BATCH FIX
// =========================================

    @PostMapping("/execute-batch-fix")
    public BatchFixApplyService.BatchApplyResult executeBatchFix(
            @RequestBody FixBatchRequest request
    ) {
        if (request == null) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Request body cannot be null");
        }
        if (request.getProjectId() == null) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Project ID cannot be null");
        }

        User user = resolveAuthenticatedUserAndVerifyOwnership(request.getProjectId());

        String projectPath =
                projectService.resolveProjectPath(
                        request.getProjectId()
                );


        // STEP 1
        // Build related file batch
        BatchFixPlannerService.FixBatch batch =
                batchFixPlannerService.createFixBatch(
                        projectPath,
                        request.getErrorFile(),
                        request.getErrorMessage()
                );


        // STEP 2
        // Read safe related code
        BatchFixContextService.BatchContext context =
                batchFixContextService.buildContext(
                        projectPath,
                        batch
                );


        // STEP 3
        // Ask AI for multi-file proposal
        BatchFixExecutorService.BatchFixProposal proposal =
                batchFixExecutorService.createProposal(
                        context
                );


        // STEP 4
        // Safely apply + validate + rollback if required
        return batchFixApplyService.applyProposal(
                user,
                request.getProjectId(),
                projectPath,
                proposal
        );
    }

    @PostMapping("/test-backend-rollback")
    public BatchFixApplyService.BatchApplyResult testBackendRollback(
            @RequestBody CodeAgentRequest request
    ) {
        if (request == null) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Request body cannot be null");
        }
        if (request.getProjectId() == null) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Project ID cannot be null");
        }

        User user = resolveAuthenticatedUserAndVerifyOwnership(request.getProjectId());

        String projectPath =
                projectService.resolveProjectPath(
                        request.getProjectId()
                );


        String targetFile =
                "backend/backend/src/main/java/com/aiforge/backend/service/BatchBackendTestService.java";


        String intentionallyBrokenCode = """
                package com.aiforge.backend.service;
                
                import org.springframework.stereotype.Service;
                
                @Service
                public class BatchBackendTestService {
                
                    public String hello() {
                        return "Hello"
                    }
                }
                """;


        BatchFixExecutorService.FileEditProposal edit =
                new BatchFixExecutorService.FileEditProposal(
                        targetFile,
                        intentionallyBrokenCode
                );


        BatchFixExecutorService.BatchFixProposal proposal =
                new BatchFixExecutorService.BatchFixProposal(
                        "Intentional backend rollback test.",
                        java.util.List.of(edit)
                );


        return batchFixApplyService.applyProposal(
                user,
                request.getProjectId(),
                projectPath,
                proposal
        );
    }

    @PostMapping("/batch-fix-proposal")
    public BatchFixExecutorService.BatchFixProposal batchFixProposal(
            @RequestBody FixBatchRequest request
    ) {
        verifyProjectOwnership(request == null ? null : request.getProjectId(), request);

        String projectPath =
                projectService.resolveProjectPath(
                        request.getProjectId()
                );


        BatchFixPlannerService.FixBatch batch =
                batchFixPlannerService.createFixBatch(
                        projectPath,
                        request.getErrorFile(),
                        request.getErrorMessage()
                );


        BatchFixContextService.BatchContext context =
                batchFixContextService.buildContext(
                        projectPath,
                        batch
                );


        return batchFixExecutorService.createProposal(
                context
        );
    }

    @PostMapping("/dependencies")
    public ImportDependencyService.DependencyResult dependencies(
            @RequestBody RollbackRequest.DependencyRequest request
    ) {
        verifyProjectOwnership(request == null ? null : request.getProjectId(), request);

        String projectPath =
                projectService.resolveProjectPath(
                        request.getProjectId()
                );

        return importDependencyService.findDependencies(
                projectPath,
                request.getFilePath()
        );
    }


    // =========================================
    // PREPARE CODE EDIT
    // =========================================

    @PostMapping("/prepare-edit")
    public CodeAgentService.CodeEditPlan prepareEdit(
            @RequestBody CodeEditRequest request
    ) {
        if (request == null) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Request body cannot be null");
        }
        if (request.getProjectId() == null) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Project ID cannot be null");
        }
        if (request.getRelativeFilePath() == null || request.getRelativeFilePath().isBlank()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Relative file path cannot be empty");
        }
        if (request.getExpectedCurrentHash() != null && !request.getExpectedCurrentHash().isBlank()) {
            if (!SHA256_HEX_PATTERN.matcher(request.getExpectedCurrentHash()).matches()) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Invalid expectedCurrentHash format: must be 64 lowercase hex characters");
            }
        }

        User user = resolveAuthenticatedUserAndVerifyOwnership(request.getProjectId());

        String projectPath =
                projectService.resolveProjectPath(
                        request.getProjectId()
                );

        if (request.getExpectedCurrentHash() != null && !request.getExpectedCurrentHash().isBlank()) {
            return codeAgentService.prepareEdit(
                    projectPath,
                    request.getRelativeFilePath(),
                    request.getRequest(),
                    request.getExpectedCurrentHash()
            );
        }

        return codeAgentService.prepareEdit(
                projectPath,
                request.getRelativeFilePath(),
                request.getRequest()
        );
    }

    // =========================================
// DETECT RELEVANT FILES
// =========================================

    @PostMapping("/detect-files")
    public CodeAgentService.AutoFileSelectionResult detectFiles(
            @RequestBody CodeAgentRequest request
    ) {
        verifyProjectOwnership(request == null ? null : request.getProjectId(), request);

        String projectPath =
                projectService.resolveProjectPath(
                        request.getProjectId()
                );

        return codeAgentService.detectRelevantFiles(
                projectPath,
                request.getRequest()
        );
    }

    // =========================================
// DESKTOP APPLICATION LAUNCH
// =========================================

    @PostMapping("/desktop/launch")
    public DesktopCommandService.LaunchResult launchDesktopApplication(
            @RequestBody DesktopLaunchRequest request
    ) {

        return desktopCommandService.launchApplication(
                request.getCommand()
        );
    }

    // =========================================
// PROJECT DIAGNOSTIC
// =========================================

    @PostMapping("/diagnose")
    public ProjectDiagnosticService.DiagnosticResult diagnose(
            @RequestBody CodeAgentRequest request
    ) {
        verifyProjectOwnership(request == null ? null : request.getProjectId(), request);

        String projectPath =
                projectService.resolveProjectPath(
                        request.getProjectId()
                );

        return projectDiagnosticService.diagnose(
                projectPath
        );
    }

    // =========================================
// AUTO DETECT + FIX
// =========================================

    @PostMapping("/auto-fix")
    public DirectCodeEditResponse autoFix(
            @RequestBody CodeAgentRequest request
    ) {
        if (request == null) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Request body cannot be null");
        }
        if (request.getProjectId() == null) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Project ID cannot be null");
        }

        User user = resolveAuthenticatedUserAndVerifyOwnership(request.getProjectId());

        UniversalAgentService.AgentRequest agentRequest =
                new UniversalAgentService.AgentRequest(
                        user,
                        request.getRequest(),
                        request.getProjectId(),
                        request.getConversationId()
                );

        UniversalAgentService.AgentResult result =
                universalAgentService.execute(
                        agentRequest
                );

        String email =
                user.getEmail();

        String responseMessage =
                result.getMessage();

        Long conversationId =
                request.getConversationId();

        if (result.isSuccess()) {

            com.aiforge.backend.dto.ChatResponse savedChat =
                    chatService.saveCodeAgentResult(
                            request.getConversationId(),
                            request.getProjectId(),
                            email,
                            request.getRequest(),
                            responseMessage
                    );

            conversationId =
                    savedChat.getConversationId();

            System.out.println(
                    "===================================="
            );

            System.out.println(
                    "UNIVERSAL CODE AGENT CONVERSATION SAVED"
            );

            System.out.println(
                    "CONVERSATION ID = "
                            + conversationId
            );

            System.out.println(
                    "===================================="
            );

        } else {

            System.out.println(
                    "UNIVERSAL CODE AGENT FAILED"
            );

            System.out.println(
                    "REASON = "
                            + result.getMessage()
            );
        }

        return new DirectCodeEditResponse(
                conversationId,
                null,
                responseMessage,
                null
        );
    }


    // =========================================
    // APPLY CODE EDIT
    // =========================================
    @PostMapping("/apply-edit")
    public CodeAgentService.CodeEditResult applyEdit(
            @RequestBody CodeEditRequest request
    ) {
        if (request == null) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Request body cannot be null");
        }
        if (request.getProjectId() == null) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Project ID cannot be null");
        }
        if (request.getExpectedCurrentHash() != null && !request.getExpectedCurrentHash().isBlank()) {
            if (!SHA256_HEX_PATTERN.matcher(request.getExpectedCurrentHash()).matches()) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Invalid expectedCurrentHash format: must be 64 lowercase hex characters");
            }
        }

        User user = resolveAuthenticatedUserAndVerifyOwnership(request.getProjectId());

        String projectPath =
                projectService.resolveProjectPath(
                        request.getProjectId()
                );

        if (request.getNewContent() != null) {
            if (projectFileEditService != null) {
                ProjectFileEditService.EditResult editResult = projectFileEditService.updateFile(
                        user,
                        request.getProjectId(),
                        projectPath,
                        request.getRelativeFilePath(),
                        request.getNewContent(),
                        request.getExpectedCurrentHash()
                );
                return new CodeAgentService.CodeEditResult(
                        editResult.getFilePath(),
                        "Guarded edit applied successfully.",
                        editResult.getBackupId(),
                        true,
                        java.util.List.of(editResult.getFilePath()),
                        editResult.getAppliedContentHash()
                );
            } else {
                return codeAgentService.applyDirectEdit(
                        user,
                        request.getProjectId(),
                        projectPath,
                        request.getRelativeFilePath(),
                        request.getNewContent(),
                        request.getExpectedCurrentHash()
                );
            }
        }

        if (request.getExpectedCurrentHash() != null && !request.getExpectedCurrentHash().isBlank()) {
            return codeAgentService.applyEdit(
                    user,
                    request.getProjectId(),
                    projectPath,
                    request.getRelativeFilePath(),
                    request.getRequest(),
                    request.getExpectedCurrentHash()
            );
        }

        return codeAgentService.applyEdit(
                user,
                request.getProjectId(),
                projectPath,
                request.getRelativeFilePath(),
                request.getRequest()
        );
    }

    // =========================================
    // APPLY GUARDED MULTI-FILE BATCH EDIT
    // =========================================
    @PostMapping("/apply-guarded-batch")
    public GuardedBatchEditResponse applyGuardedBatch(
            @RequestBody GuardedBatchEditRequest request
    ) {
        if (request == null || request.getProjectId() == null) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Project ID cannot be null");
        }
        if (request.getEdits() == null || request.getEdits().isEmpty()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "At least one file edit is required");
        }
        if (request.getEdits().size() > 50) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Batch size exceeds maximum of 50 files");
        }
        if (guardedFileWriterService == null) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "GuardedProjectFileWriterService is unavailable");
        }

        User user = resolveAuthenticatedUserAndVerifyOwnership(request.getProjectId());

        java.util.List<String> canonicalPaths = new java.util.ArrayList<>();
        for (GuardedBatchEditItem item : request.getEdits()) {
            if (item == null || item.getRelativeFilePath() == null || item.getRelativeFilePath().isBlank()) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Relative file path cannot be empty");
            }
            if (item.getNewContent() == null) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "newContent cannot be null");
            }
            String hash = item.getExpectedCurrentHash() == null ? "" : item.getExpectedCurrentHash().trim();
            if (!SHA256_HEX_PATTERN.matcher(hash).matches()) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Mandatory 64-hex SHA-256 expectedCurrentHash is required for " + item.getRelativeFilePath());
            }
            canonicalPaths.add(ProjectFileSidecarLock.canonicalizePath(item.getRelativeFilePath()));
        }

        String taskId = request.getTaskId() == null ? null : request.getTaskId().trim();
        String workerId = request.getWorkerId() == null ? null : request.getWorkerId().trim();
        boolean isAutonomous = taskId != null && !taskId.isEmpty();
        String idempotencyKey = request.getIdempotencyKey() != null && !request.getIdempotencyKey().isBlank()
                ? request.getIdempotencyKey().trim()
                : (isAutonomous ? taskId + ":apply_guarded_batch:" + java.util.UUID.randomUUID().toString().replace("-", "").substring(0, 12) : null);

        java.util.Map<String, Long> fencingByPath = new java.util.HashMap<>();
        if (isAutonomous) {
            if (workerId == null || workerId.isEmpty()) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "workerId is required for autonomous guarded batch edits");
            }
            if (agentTaskService == null || projectFileLeaseService == null) {
                throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "Task/lease services are unavailable");
            }

            java.util.Map<String, Object> taskResp = agentTaskService.getTask(user, taskId);
            @SuppressWarnings("unchecked")
            java.util.Map<String, Object> taskObj = taskResp != null && taskResp.get("task") instanceof java.util.Map
                    ? (java.util.Map<String, Object>) taskResp.get("task")
                    : null;
            if (taskObj == null) {
                throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Task not found: " + taskId);
            }
            if (!"running".equals(taskObj.get("status"))) {
                throw new ResponseStatusException(HttpStatus.CONFLICT, "Task is not running: " + taskObj.get("status"));
            }
            if (!workerId.equals(taskObj.get("worker_id"))) {
                throw new ResponseStatusException(HttpStatus.CONFLICT, "lease_not_owned: worker does not own task");
            }
            if (Boolean.TRUE.equals(taskObj.get("requires_approval"))) {
                throw new ResponseStatusException(HttpStatus.CONFLICT, "approval_required: task has pending approvals");
            }
            if (engineeringPolicyService == null || agentTaskRepository == null) {
                throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "EngineeringPolicyService is unavailable");
            }
            Project boundProject = projectRepository.findById(request.getProjectId())
                    .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Project not found"));
            com.aiforge.backend.entity.AgentTask taskEntity = agentTaskRepository.findByTaskIdAndUser_Id(taskId, user.getId())
                    .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Task not found: " + taskId));
            com.aiforge.backend.entity.EngineeringTaskPolicy enforcedPolicy =
                    engineeringPolicyService.validateGuardedBatchAgainstPolicy(user, boundProject, taskEntity, workerId, canonicalPaths);
            AutonomyClassificationService.ActionTier actionTier = autonomyClassificationService != null
                    ? autonomyClassificationService.classifyAction(autonomyClassificationService.getDefaultMode(), "apply_guarded_batch", "batch_edit", enforcedPolicy)
                    : AutonomyClassificationService.ActionTier.APPROVAL_REQUIRED;
            if (enforcedPolicy.isRequiresApproval()
                    || actionTier != AutonomyClassificationService.ActionTier.AUTO_EXECUTE) {
                if (approvalRequestRepository == null) {
                    throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "ApprovalRequestRepository is unavailable");
                }
                java.util.List<com.aiforge.backend.entity.ApprovalRequest> taskApprovals =
                        approvalRequestRepository.findByTask_TaskIdAndUser_IdOrderByCreatedAtAsc(taskId, user.getId());
                boolean hasApproved = taskApprovals.stream().anyMatch(ar ->
                        ar.getStatus() == com.aiforge.backend.entity.ApprovalState.APPROVED
                                || ar.getStatus() == com.aiforge.backend.entity.ApprovalState.EXECUTING
                );
                if (!hasApproved) {
                    throw new ResponseStatusException(
                            HttpStatus.CONFLICT,
                            "approval_required: guarded batch requires an approved approval request"
                    );
                }
            }

            String targetSummary = String.join(",", canonicalPaths);
            if (targetSummary.length() > 255) {
                targetSummary = targetSummary.substring(0, 255);
            }

            java.util.Map<String, Object> intentResp = agentTaskService.recordWorkerAction(
                    user,
                    taskId,
                    workerId,
                    "apply_guarded_batch",
                    "batch_edit",
                    java.util.Map.of("status", "started", "file_count", request.getEdits().size()),
                    idempotencyKey,
                    "started",
                    targetSummary
            );
            if (!Boolean.TRUE.equals(intentResp.get("ok"))) {
                throw new ResponseStatusException(HttpStatus.CONFLICT, String.valueOf(intentResp.getOrDefault("status", "action_intent_rejected")));
            }
            if (Boolean.TRUE.equals(intentResp.get("idempotent_replay"))
                    && "succeeded".equals(intentResp.get("execution_state"))) {
                return new GuardedBatchEditResponse(
                        true,
                        "idempotent_replay",
                        "Guarded batch edit already applied for idempotency key.",
                        true,
                        java.util.List.of()
                );
            }

            FileLeaseResponse leaseResponse = projectFileLeaseService.acquireLeases(
                    user,
                    request.getProjectId(),
                    new FileLeaseAcquireRequest(taskId, workerId, canonicalPaths, 120)
            );
            if (leaseResponse == null || !leaseResponse.success() || leaseResponse.leases() == null) {
                throw new ResponseStatusException(HttpStatus.CONFLICT, "Could not acquire project file leases");
            }
            for (FileLeaseDto lease : leaseResponse.leases()) {
                fencingByPath.put(lease.path(), lease.fencingToken());
            }
        }

        java.util.List<GuardedProjectFileWriterService.FileWriteItem> writeItems = new java.util.ArrayList<>();
        for (int i = 0; i < request.getEdits().size(); i++) {
            GuardedBatchEditItem item = request.getEdits().get(i);
            String canonicalPath = canonicalPaths.get(i);
            Long fencingToken = isAutonomous ? fencingByPath.get(canonicalPath) : null;
            writeItems.add(new GuardedProjectFileWriterService.FileWriteItem(
                    canonicalPath,
                    PhysicalFileWriteTransactionExecutor.WriteAction.WRITE,
                    item.getNewContent().getBytes(java.nio.charset.StandardCharsets.UTF_8),
                    fencingToken,
                    PhysicalFileWriteTransactionExecutor.BackupPolicy.DURABLE,
                    PhysicalFileWriteTransactionExecutor.ContentPolicy.RAW,
                    null,
                    item.getExpectedCurrentHash().trim()
            ));
        }

        try {
            PhysicalFileWriteTransactionExecutor.BatchWriteResult batchResult =
                    guardedFileWriterService.executeBatchWrite(
                            new GuardedProjectFileWriterService.BatchWriteRequest(
                                    user,
                                    request.getProjectId(),
                                    isAutonomous ? taskId : null,
                                    isAutonomous ? workerId : null,
                                    writeItems
                            )
                    );

            java.util.List<AppliedGuardedFile> applied = new java.util.ArrayList<>();
            for (PhysicalFileWriteTransactionExecutor.WriteResultItem written : batchResult.writtenFiles()) {
                applied.add(new AppliedGuardedFile(
                        written.canonicalPath(),
                        written.backupId(),
                        written.contentHash(),
                        written.resultingFencingToken()
                ));
            }

            if (isAutonomous) {
                agentTaskService.recordWorkerAction(
                        user,
                        taskId,
                        workerId,
                        "apply_guarded_batch",
                        "batch_edit",
                        java.util.Map.of("ok", true, "status", "batch_applied", "file_count", applied.size()),
                        idempotencyKey,
                        "succeeded",
                        null
                );
            }

            return new GuardedBatchEditResponse(
                    true,
                    "batch_applied",
                    "Guarded batch edit applied atomically.",
                    false,
                    applied
            );
        } catch (RuntimeException ex) {
            if (isAutonomous && agentTaskService != null) {
                try {
                    agentTaskService.recordWorkerAction(
                            user,
                            taskId,
                            workerId,
                            "apply_guarded_batch",
                            "batch_edit",
                            java.util.Map.of("ok", false, "status", "batch_failed", "message", String.valueOf(ex.getMessage())),
                            idempotencyKey,
                            "failed",
                            null
                    );
                } catch (Exception ignored) {
                    // Preserve original exception when finalizing audit state.
                }
            }
            throw ex;
        }
    }

    // =========================================
    // UNIFIED PROJECT CONTEXT (STEP 49C)
    // =========================================
    @PostMapping("/unified-context")
    public UnifiedProjectContextResponse unifiedProjectContext(
            @RequestBody UnifiedProjectContextRequest request
    ) {
        if (request == null || request.getProjectId() == null) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Project ID cannot be null");
        }
        User user = resolveAuthenticatedUserAndVerifyOwnership(request.getProjectId());
        String projectPathStr = projectService.resolveProjectPath(request.getProjectId());
        java.nio.file.Path projectRoot = java.nio.file.Paths.get(projectPathStr).toAbsolutePath().normalize();
        if (!java.nio.file.Files.exists(projectRoot) || !java.nio.file.Files.isDirectory(projectRoot)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Project root does not exist");
        }
        java.nio.file.Path realRoot;
        try {
            realRoot = projectRoot.toRealPath();
        } catch (java.io.IOException e) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Cannot resolve canonical workspace root", e);
        }

        int maxFiles = request.getMaxFiles() == null ? 10 : Math.max(1, Math.min(request.getMaxFiles(), 15));

        ProjectInventoryService.ProjectInventory inventory = projectInventoryService != null
                ? projectInventoryService.analyzeProject(realRoot.toString())
                : ProjectInventoryService.ProjectInventory.empty(realRoot.toString());

        java.util.List<String> buildManifests = inventory.getBuildFiles() != null
                ? inventory.getBuildFiles().stream().limit(25).toList()
                : java.util.List.of();
        java.util.List<String> sourceSample = inventory.getSourceFiles() != null
                ? inventory.getSourceFiles().stream().limit(200).toList()
                : java.util.List.of();

        java.util.Set<String> buildSystems = new java.util.LinkedHashSet<>();
        for (String bf : buildManifests) {
            String lower = bf.toLowerCase(java.util.Locale.ROOT);
            if (lower.endsWith("pom.xml")) buildSystems.add("maven");
            else if (lower.endsWith("build.gradle") || lower.endsWith("build.gradle.kts")) buildSystems.add("gradle");
            else if (lower.endsWith("package.json")) buildSystems.add("npm");
            else if (lower.endsWith("requirements.txt") || lower.endsWith("pyproject.toml")) buildSystems.add("python");
        }
        java.util.Set<String> languages = new java.util.LinkedHashSet<>();
        if (inventory.getExtensionCounts() != null) {
            if (inventory.getExtensionCounts().containsKey("java")) languages.add("java");
            if (inventory.getExtensionCounts().containsKey("py")) languages.add("python");
            if (inventory.getExtensionCounts().containsKey("js")
                    || inventory.getExtensionCounts().containsKey("jsx")
                    || inventory.getExtensionCounts().containsKey("mjs")
                    || inventory.getExtensionCounts().containsKey("cjs")) languages.add("javascript");
            if (inventory.getExtensionCounts().containsKey("ts")
                    || inventory.getExtensionCounts().containsKey("tsx")) languages.add("typescript");
        }

        java.util.LinkedHashSet<String> candidatePaths = new java.util.LinkedHashSet<>();
        if (request.getTargetFiles() != null) {
            for (String tf : request.getTargetFiles()) {
                if (tf != null && !tf.isBlank()) {
                    candidatePaths.add(ProjectFileSidecarLock.canonicalizePath(tf));
                }
            }
        }
        for (String bf : buildManifests) {
            if (candidatePaths.size() >= maxFiles) break;
            candidatePaths.add(ProjectFileSidecarLock.canonicalizePath(bf));
        }
        for (String sf : sourceSample) {
            if (candidatePaths.size() >= maxFiles) break;
            candidatePaths.add(ProjectFileSidecarLock.canonicalizePath(sf));
        }

        java.util.List<ContextFileEntry> prioritizedFiles = new java.util.ArrayList<>();
        int totalPreviewChars = 0;
        final int maxTotalPreviewChars = 24000;
        for (String relPath : candidatePaths) {
            if (prioritizedFiles.size() >= maxFiles || totalPreviewChars >= maxTotalPreviewChars) {
                break;
            }
            java.nio.file.Path resolved = realRoot.resolve(relPath).normalize();
            if (!resolved.startsWith(realRoot)
                    || PhysicalFileWriteTransactionExecutor.isInsideBlockedDirectory(realRoot, resolved, relPath)
                    || isSecretContextFilename(relPath)
                    || !java.nio.file.Files.isRegularFile(resolved)) {
                continue;
            }
            try {
                java.nio.file.Path realFile = resolved.toRealPath();
                if (!realFile.startsWith(realRoot)) {
                    continue;
                }
                byte[] bytes = java.nio.file.Files.readAllBytes(realFile);
                if (bytes.length > 262144) {
                    continue;
                }
                String sha256 = PhysicalFileWriteTransactionExecutor.computeSha256Hex(bytes);
                String rawText = new String(bytes, java.nio.charset.StandardCharsets.UTF_8);
                String redacted = redactContextSecrets(rawText);
                int remaining = maxTotalPreviewChars - totalPreviewChars;
                int clip = Math.min(remaining, 4000);
                String preview = redacted.length() > clip ? redacted.substring(0, clip) : redacted;
                totalPreviewChars += preview.length();
                long mtime = java.nio.file.Files.getLastModifiedTime(realFile).toMillis();
                prioritizedFiles.add(new ContextFileEntry(relPath, sha256, bytes.length, mtime, preview));
            } catch (java.io.IOException ignored) {
                // Skip unreadable file safely
            }
        }

        java.util.Map<String, java.util.List<String>> confirmedDeps = new java.util.LinkedHashMap<>();
        if (importDependencyService != null && request.getTargetFiles() != null) {
            int traced = 0;
            for (String tf : request.getTargetFiles()) {
                if (traced >= 3 || tf == null || tf.isBlank()) break;
                try {
                    String canon = ProjectFileSidecarLock.canonicalizePath(tf);
                    ImportDependencyService.DependencyResult depRes =
                            importDependencyService.findDependencies(realRoot.toString(), canon);
                    if (depRes != null) {
                        java.util.List<String> combined = new java.util.ArrayList<>();
                        if (depRes.getImports() != null) combined.addAll(depRes.getImports());
                        if (depRes.getImportedBy() != null) combined.addAll(depRes.getImportedBy());
                        confirmedDeps.put(canon, combined.stream().distinct().limit(30).toList());
                    }
                    traced++;
                } catch (Exception ignored) {
                    // Best-effort bounded dependency trace
                }
            }
        }

        String contextSummary = "";
        if (projectContextService != null && request.getObjective() != null && !request.getObjective().isBlank()) {
            try {
                String built = projectContextService.buildProjectContext(realRoot.toString(), request.getObjective());
                if (built != null) {
                    String safeBuilt = redactContextSecrets(built);
                    contextSummary = safeBuilt.length() > 6000 ? safeBuilt.substring(0, 6000) : safeBuilt;
                }
            } catch (Exception ignored) {
                contextSummary = "";
            }
        }

        return new UnifiedProjectContextResponse(
                true,
                request.getProjectId(),
                user.getId(),
                realRoot.toString(),
                inventory.getProjectType() != null ? inventory.getProjectType() : "UNKNOWN",
                new java.util.ArrayList<>(languages),
                new java.util.ArrayList<>(buildSystems),
                buildManifests,
                inventory.getSourceFiles() != null ? inventory.getSourceFiles().size() : 0,
                sourceSample,
                prioritizedFiles,
                confirmedDeps,
                contextSummary,
                System.currentTimeMillis()
        );
    }

    private static boolean isSecretContextFilename(String relPath) {
        String lower = relPath == null ? "" : relPath.toLowerCase(java.util.Locale.ROOT);
        String name = lower.contains("/") ? lower.substring(lower.lastIndexOf('/') + 1) : lower;
        return name.equals(".env")
                || name.startsWith(".env.")
                || name.contains("secret")
                || name.contains("credential")
                || name.endsWith(".pem")
                || name.endsWith(".key")
                || name.endsWith(".p12");
    }

    private String redactContextSecrets(String input) {
        if (input == null || input.isEmpty()) return "";
        String cleaned = input
                .replaceAll("(?i)(api[_-]?key|client[_-]?secret|jwt\\.secret|password|access[_-]?token|refresh[_-]?token)\\s*[:=]\\s*[^\\s,;\"']+", "$1=[REDACTED]")
                .replaceAll("(?i)\\bBearer\\s+[A-Za-z0-9._~-]{12,}", "Bearer [REDACTED]")
                .replaceAll("\\bsk-[A-Za-z0-9_-]{15,}", "[REDACTED]")
                .replaceAll("\\bAIza[0-9A-Za-z_-]{20,}", "[REDACTED]");
        if (secretProtectionService != null) {
            return secretProtectionService.redactSecrets(cleaned);
        }
        return cleaned;
    }

    // =========================================
    // APPLY GUARDED EDIT (Direct Content Write)
    // =========================================
    @PostMapping("/apply-guarded-edit")
    public CodeAgentService.CodeEditResult applyGuardedEdit(
            @RequestBody GuardedCodeEditRequest request
    ) {
        if (request == null) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Request body cannot be null");
        }
        if (request.getProjectId() == null) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Project ID cannot be null");
        }
        if (request.getRelativeFilePath() == null || request.getRelativeFilePath().isBlank()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Relative file path cannot be empty");
        }
        if (request.getNewContent() == null) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "newContent cannot be null");
        }
        if (request.getExpectedCurrentHash() != null && !request.getExpectedCurrentHash().isBlank()) {
            if (!SHA256_HEX_PATTERN.matcher(request.getExpectedCurrentHash()).matches()) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Invalid expectedCurrentHash format: must be 64 lowercase hex characters");
            }
        }

        User user = resolveAuthenticatedUserAndVerifyOwnership(request.getProjectId());

        String projectPath = projectService.resolveProjectPath(request.getProjectId());

        if (projectFileEditService != null) {
            ProjectFileEditService.EditResult editResult = projectFileEditService.updateFile(
                    user,
                    request.getProjectId(),
                    projectPath,
                    request.getRelativeFilePath(),
                    request.getNewContent(),
                    request.getExpectedCurrentHash()
            );
            return new CodeAgentService.CodeEditResult(
                    editResult.getFilePath(),
                    "Guarded edit applied successfully.",
                    editResult.getBackupId(),
                    true,
                    java.util.List.of(editResult.getFilePath()),
                    editResult.getAppliedContentHash()
            );
        } else {
            return codeAgentService.applyDirectEdit(
                    user,
                    request.getProjectId(),
                    projectPath,
                    request.getRelativeFilePath(),
                    request.getNewContent(),
                    request.getExpectedCurrentHash()
            );
        }
    }

    // =========================================
// APPLY PREPARED / APPROVED CODE EDIT
//
// Applies exactly the server-side prepared diff.
// Does NOT call AI again.
// Browser does NOT send source content.
// =========================================
    @PostMapping("/apply-prepared-edit")
    public CodeAgentService.CodeEditResult applyPreparedEdit(
            @RequestBody PreparedCodeEditRequest request
    ) {
        if (request == null) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Request body cannot be null");
        }
        if (request.getProjectId() == null) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Project ID cannot be null");
        }
        if (request.getPreparedEditId() == null || request.getPreparedEditId().isBlank()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "preparedEditId cannot be empty");
        }
        if (request.getExpectedCurrentHash() != null && !request.getExpectedCurrentHash().isBlank()) {
            if (!SHA256_HEX_PATTERN.matcher(request.getExpectedCurrentHash()).matches()) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Invalid expectedCurrentHash format: must be 64 lowercase hex characters");
            }
        }

        User user = resolveAuthenticatedUserAndVerifyOwnership(request.getProjectId());

        String projectPath =
                projectService.resolveProjectPath(
                        request.getProjectId()
                );

        if (request.getExpectedCurrentHash() != null && !request.getExpectedCurrentHash().isBlank()) {
            return codeAgentService.applyPreparedEdit(
                    user,
                    request.getProjectId(),
                    projectPath,
                    request.getPreparedEditId(),
                    request.getRequest(),
                    request.getExpectedCurrentHash()
            );
        }

        return codeAgentService.applyPreparedEdit(
                user,
                request.getProjectId(),
                projectPath,
                request.getPreparedEditId(),
                request.getRequest()
        );
    }

    // =========================================
// FIX ALL PROJECT ERRORS
// =========================================

    @PostMapping("/fix-all-errors")
    public CodeAgentFixResponse fixAllErrors(
            @RequestBody CodeAgentRequest request
    ) {
        if (request == null) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Request body cannot be null");
        }
        if (request.getProjectId() == null) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Project ID cannot be null");
        }

        User user = resolveAuthenticatedUserAndVerifyOwnership(request.getProjectId());

        String projectPath =
                projectService.resolveProjectPath(
                        request.getProjectId()
                );

        MultiErrorFixService.MultiFixResult result =
                multiErrorFixService.fixProject(
                        user,
                        request.getProjectId(),
                        projectPath,
                        request.getRequest()
                );

        System.out.println(
                "FIX ALL ERRORS RETURNED TO CONTROLLER"
        );

        System.out.println(
                "REQUEST CONVERSATION ID = "
                        + request.getConversationId()
        );

        System.out.println(
                "FIX RESULT MESSAGE = "
                        + result.getMessage()
        );

        String email =
                org.springframework.security.core.context.SecurityContextHolder
                        .getContext()
                        .getAuthentication()
                        .getName();

        String responseMessage =
                result.getMessage();

        if (
                result.getFixedFiles() != null &&
                        !result.getFixedFiles().isEmpty()
        ) {

            responseMessage =
                    responseMessage
                            + "\n\nFixed files:\n"
                            + String.join(
                            "\n",
                            result.getFixedFiles()
                    );
        }

        com.aiforge.backend.dto.ChatResponse savedChat =
                chatService.saveCodeAgentResult(
                        request.getConversationId(),
                        request.getProjectId(),
                        email,
                        request.getRequest(),
                        responseMessage
                );

        System.out.println(
                "CODE AGENT CHAT SAVE RETURNED"
        );

        System.out.println(
                "SAVED CONVERSATION ID = "
                        + savedChat.getConversationId()
        );

        return new CodeAgentFixResponse(
                savedChat.getConversationId(),
                result.isSuccess(),
                result.getRounds(),
                result.getRemainingErrors(),
                result.getFixedFiles(),
                result.getActivityLog(),
                result.getMessage()
        );
    }

    public static class DirectCodeEditResponse {

        private final Long conversationId;
        private final String filePath;
        private final String message;
        private final String backupId;

        public DirectCodeEditResponse(
                Long conversationId,
                String filePath,
                String message,
                String backupId
        ) {

            this.conversationId =
                    conversationId;

            this.filePath =
                    filePath;

            this.message =
                    message;

            this.backupId =
                    backupId;
        }

        public Long getConversationId() {
            return conversationId;
        }

        public String getFilePath() {
            return filePath;
        }

        public String getMessage() {
            return message;
        }

        public String getBackupId() {
            return backupId;
        }
    }

    @GetMapping("/progress/{projectId}")
    public CodeAgentProgressService.AgentProgress getProgress(
            @PathVariable Long projectId
    ) {
        if (projectId == null) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Project ID cannot be null");
        }
        resolveAuthenticatedUserAndVerifyOwnership(projectId);

        return codeAgentProgressService.getProgress(
                projectId
        );
    }

    @PostMapping("/cancel/{projectId}")
    public String cancelCodeAgent(
            @PathVariable Long projectId
    ) {
        if (projectId == null) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Project ID cannot be null");
        }
        resolveAuthenticatedUserAndVerifyOwnership(projectId);

        codeAgentSessionService.cancel(projectId);

        codeAgentProgressService.update(
                projectId,
                "CANCELLED",
                "Code Agent was cancelled by the user.",
                0
        );

        return "Code Agent cancelled.";
    }

    @GetMapping("/progress/{projectId}/history")
    public java.util.List<CodeAgentProgressService.AgentProgress> getProgressHistory(
            @PathVariable Long projectId
    ) {
        if (projectId == null) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Project ID cannot be null");
        }
        resolveAuthenticatedUserAndVerifyOwnership(projectId);

        return codeAgentProgressService.getHistory(
                projectId
        );
    }

    private static final java.util.regex.Pattern SHA256_HEX_PATTERN =
            java.util.regex.Pattern.compile("^[a-f0-9]{64}$");

    @PostMapping("/rollback")
    public String rollback(
            @RequestBody RollbackRequest request
    ) {
        if (request == null) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Request body cannot be null");
        }
        if (request.getProjectId() == null) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Project ID cannot be null");
        }
        if (request.getRelativeFilePath() == null || request.getRelativeFilePath().isBlank()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Relative file path cannot be empty");
        }
        if (request.getBackupId() == null || request.getBackupId().isBlank()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Backup ID cannot be empty");
        }
        String expectedHash = request.getExpectedCurrentHash();
        if (expectedHash == null || expectedHash.isBlank()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "expectedCurrentHash is required for rollback");
        }
        if (!SHA256_HEX_PATTERN.matcher(expectedHash).matches()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Invalid expectedCurrentHash format: must be 64 lowercase hex characters");
        }

        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        if (auth == null || !auth.isAuthenticated() || "anonymousUser".equals(auth.getName())) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "User must be authenticated");
        }

        if (userRepository == null) {
            throw new IllegalStateException("UserRepository is required for guarded interactive rollback");
        }

        User user = userRepository.findByEmail(auth.getName())
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.UNAUTHORIZED, "User not found"));

        String projectPath =
                projectService.resolveProjectPath(
                        request.getProjectId()
                );

        return codeAgentService.rollbackEdit(
                user,
                request.getProjectId(),
                projectPath,
                request.getRelativeFilePath(),
                request.getBackupId(),
                expectedHash
        );
    }

    public static class CodeAgentFixResponse {

        private final Long conversationId;
        private final boolean success;
        private final int rounds;
        private final int remainingErrors;
        private final java.util.List<String> fixedFiles;
        private final java.util.List<String> activityLog;
        private final String message;

        public CodeAgentFixResponse(
                Long conversationId,
                boolean success,
                int rounds,
                int remainingErrors,
                java.util.List<String> fixedFiles,
                java.util.List<String> activityLog,
                String message
        ) {

            this.conversationId =
                    conversationId;

            this.success =
                    success;

            this.rounds =
                    rounds;

            this.remainingErrors =
                    remainingErrors;

            this.fixedFiles =
                    fixedFiles;

            this.activityLog =
                    activityLog;

            this.message =
                    message;
        }

        public Long getConversationId() {
            return conversationId;
        }

        public boolean isSuccess() {
            return success;
        }

        public int getRounds() {
            return rounds;
        }

        public int getRemainingErrors() {
            return remainingErrors;
        }

        public java.util.List<String> getFixedFiles() {
            return fixedFiles;
        }

        public java.util.List<String> getActivityLog() {
            return activityLog;
        }

        public String getMessage() {
            return message;
        }
    }


// =========================================
// ANALYZE REQUEST DTO
// =========================================

    public static class CodeAgentRequest {

        private Long projectId;
        private String request;
        private Long conversationId;


        public Long getProjectId() {
            return projectId;
        }

        public void setProjectId(Long projectId) {
            this.projectId = projectId;
        }


        public String getRequest() {
            return request;
        }

        public void setRequest(String request) {
            this.request = request;
        }

        public Long getConversationId() {
            return conversationId;
        }

        public void setConversationId(Long conversationId) {
            this.conversationId = conversationId;
        }
    }

    // =========================================
// DESKTOP LAUNCH REQUEST
// =========================================

    public static class DesktopLaunchRequest {

        private String command;

        public String getCommand() {
            return command;
        }

        public void setCommand(
                String command
        ) {
            this.command = command;
        }
    }


// =========================================
// FIX BATCH REQUEST DTO
// =========================================

    public static class FixBatchRequest {

        private Long projectId;
        private String errorFile;
        private String errorMessage;


        public Long getProjectId() {
            return projectId;
        }

        public void setProjectId(Long projectId) {
            this.projectId = projectId;
        }


        public String getErrorFile() {
            return errorFile;
        }

        public void setErrorFile(String errorFile) {
            this.errorFile = errorFile;
        }


        public String getErrorMessage() {
            return errorMessage;
        }

        public void setErrorMessage(String errorMessage) {
            this.errorMessage = errorMessage;
        }
    }


// =========================================
// CODE EDIT REQUEST DTO
// =========================================

    public static class CodeEditRequest {

        private Long projectId;
        private String relativeFilePath;
        private String request;
        private String newContent;
        private String expectedCurrentHash;

        public Long getProjectId() {
            return projectId;
        }

        public void setProjectId(Long projectId) {
            this.projectId = projectId;
        }

        public String getRelativeFilePath() {
            return relativeFilePath;
        }

        public void setRelativeFilePath(
                String relativeFilePath
        ) {
            this.relativeFilePath = relativeFilePath;
        }

        public String getRequest() {
            return request;
        }

        public void setRequest(
                String request
        ) {
            this.request = request;
        }

        public String getNewContent() {
            return newContent;
        }

        public void setNewContent(String newContent) {
            this.newContent = newContent;
        }

        public String getExpectedCurrentHash() {
            return expectedCurrentHash;
        }

        public void setExpectedCurrentHash(String expectedCurrentHash) {
            this.expectedCurrentHash = expectedCurrentHash;
        }
    }

    // =========================================
    // GUARDED CODE EDIT REQUEST DTO
    // =========================================
    public static class GuardedCodeEditRequest {

        private Long projectId;
        private String relativeFilePath;
        private String newContent;
        private String expectedCurrentHash;

        public GuardedCodeEditRequest() {
        }

        public GuardedCodeEditRequest(Long projectId, String relativeFilePath, String newContent, String expectedCurrentHash) {
            this.projectId = projectId;
            this.relativeFilePath = relativeFilePath;
            this.newContent = newContent;
            this.expectedCurrentHash = expectedCurrentHash;
        }

        public Long getProjectId() {
            return projectId;
        }

        public void setProjectId(Long projectId) {
            this.projectId = projectId;
        }

        public String getRelativeFilePath() {
            return relativeFilePath;
        }

        public void setRelativeFilePath(String relativeFilePath) {
            this.relativeFilePath = relativeFilePath;
        }

        public String getNewContent() {
            return newContent;
        }

        public void setNewContent(String newContent) {
            this.newContent = newContent;
        }

        public String getExpectedCurrentHash() {
            return expectedCurrentHash;
        }

        public void setExpectedCurrentHash(String expectedCurrentHash) {
            this.expectedCurrentHash = expectedCurrentHash;
        }
    }

    // =========================================
// PREPARED CODE EDIT REQUEST
// =========================================
    public static class PreparedCodeEditRequest {

        private Long projectId;

        private String preparedEditId;

        private String request;

        private String expectedCurrentHash;

        public Long getProjectId() {
            return projectId;
        }

        public void setProjectId(Long projectId) {
            this.projectId = projectId;
        }

        public String getPreparedEditId() {
            return preparedEditId;
        }

        public void setPreparedEditId(
                String preparedEditId
        ) {
            this.preparedEditId =
                    preparedEditId;
        }

        public String getRequest() {
            return request;
        }

        public void setRequest(
                String request
        ) {
            this.request =
                    request;
        }

        public String getExpectedCurrentHash() {
            return expectedCurrentHash;
        }

        public void setExpectedCurrentHash(String expectedCurrentHash) {
            this.expectedCurrentHash = expectedCurrentHash;
        }
    }

// =========================================
// ROLLBACK REQUEST DTO
// =========================================

    public static class RollbackRequest {

        private Long projectId;
        private String relativeFilePath;
        private String backupId;
        private String expectedCurrentHash;

        public RollbackRequest() {
        }

        public RollbackRequest(Long projectId, String relativeFilePath, String backupId) {
            this.projectId = projectId;
            this.relativeFilePath = relativeFilePath;
            this.backupId = backupId;
        }

        public RollbackRequest(Long projectId, String relativeFilePath, String backupId, String expectedCurrentHash) {
            this.projectId = projectId;
            this.relativeFilePath = relativeFilePath;
            this.backupId = backupId;
            this.expectedCurrentHash = expectedCurrentHash;
        }

        public Long getProjectId() {
            return projectId;
        }

        public void setProjectId(Long projectId) {
            this.projectId = projectId;
        }

        public String getRelativeFilePath() {
            return relativeFilePath;
        }

        public void setRelativeFilePath(String relativeFilePath) {
            this.relativeFilePath = relativeFilePath;
        }

        public String getBackupId() {
            return backupId;
        }
        public void setBackupId(String backupId) {
            this.backupId = backupId;
        }

        public String getExpectedCurrentHash() {
            return expectedCurrentHash;
        }

        public void setExpectedCurrentHash(String expectedCurrentHash) {
            this.expectedCurrentHash = expectedCurrentHash;
        }

        // =========================================
        // DEPENDENCY GRAPH REQUEST
        // =========================================

        public static class DependencyGraphRequest {

            private Long projectId;
            private String filePath;
            private Integer depth;


            public Long getProjectId() {
                return projectId;
            }

            public void setProjectId(Long projectId) {
                this.projectId = projectId;
            }


            public String getFilePath() {
                return filePath;
            }

            public void setFilePath(String filePath) {
                this.filePath = filePath;
            }


            public Integer getDepth() {
                return depth;
            }

            public void setDepth(Integer depth) {
                this.depth = depth;
            }
        }


        // =========================================
        // DEPENDENCY REQUEST
        // =========================================

        public static class DependencyRequest {

            private Long projectId;
            private String filePath;


            public Long getProjectId() {
                return projectId;
            }

            public void setProjectId(Long projectId) {
                this.projectId = projectId;
            }


            public String getFilePath() {
                return filePath;
            }

            public void setFilePath(String filePath) {
                this.filePath = filePath;
            }
        }
    }

    public static class GuardedBatchEditItem {
        private String relativeFilePath;
        private String newContent;
        private String expectedCurrentHash;

        public String getRelativeFilePath() { return relativeFilePath; }
        public void setRelativeFilePath(String relativeFilePath) { this.relativeFilePath = relativeFilePath; }
        public String getNewContent() { return newContent; }
        public void setNewContent(String newContent) { this.newContent = newContent; }
        public String getExpectedCurrentHash() { return expectedCurrentHash; }
        public void setExpectedCurrentHash(String expectedCurrentHash) { this.expectedCurrentHash = expectedCurrentHash; }
    }

    public static class GuardedBatchEditRequest {
        private Long projectId;
        private String taskId;
        private String workerId;
        private String idempotencyKey;
        private java.util.List<GuardedBatchEditItem> edits;

        public Long getProjectId() { return projectId; }
        public void setProjectId(Long projectId) { this.projectId = projectId; }
        public String getTaskId() { return taskId; }
        public void setTaskId(String taskId) { this.taskId = taskId; }
        public String getWorkerId() { return workerId; }
        public void setWorkerId(String workerId) { this.workerId = workerId; }
        public String getIdempotencyKey() { return idempotencyKey; }
        public void setIdempotencyKey(String idempotencyKey) { this.idempotencyKey = idempotencyKey; }
        public java.util.List<GuardedBatchEditItem> getEdits() { return edits; }
        public void setEdits(java.util.List<GuardedBatchEditItem> edits) { this.edits = edits; }
    }

    public record AppliedGuardedFile(
            String canonicalPath,
            String backupId,
            String appliedContentHash,
            Long fencingToken
    ) {}

    public record GuardedBatchEditResponse(
            boolean ok,
            String status,
            String message,
            boolean idempotentReplay,
            java.util.List<AppliedGuardedFile> files
    ) {}

    public static class UnifiedProjectContextRequest {
        private Long projectId;
        private String taskId;
        private String objective;
        private java.util.List<String> targetFiles;
        private Integer maxFiles;

        public Long getProjectId() { return projectId; }
        public void setProjectId(Long projectId) { this.projectId = projectId; }
        public String getTaskId() { return taskId; }
        public void setTaskId(String taskId) { this.taskId = taskId; }
        public String getObjective() { return objective; }
        public void setObjective(String objective) { this.objective = objective; }
        public java.util.List<String> getTargetFiles() { return targetFiles; }
        public void setTargetFiles(java.util.List<String> targetFiles) { this.targetFiles = targetFiles; }
        public Integer getMaxFiles() { return maxFiles; }
        public void setMaxFiles(Integer maxFiles) { this.maxFiles = maxFiles; }
    }

    public record ContextFileEntry(
            String relativePath,
            String sha256,
            long sizeBytes,
            long lastModifiedEpochMs,
            String redactedPreview
    ) {}

    public record UnifiedProjectContextResponse(
            boolean ok,
            Long projectId,
            Long ownerUserId,
            String canonicalWorkspaceRoot,
            String projectType,
            java.util.List<String> languages,
            java.util.List<String> buildSystems,
            java.util.List<String> buildManifests,
            int sourceInventoryCount,
            java.util.List<String> sourceInventorySample,
            java.util.List<ContextFileEntry> prioritizedFiles,
            java.util.Map<String, java.util.List<String>> confirmedDependencies,
            String contextSummary,
            long generatedAtEpochMs
    ) {}

}
