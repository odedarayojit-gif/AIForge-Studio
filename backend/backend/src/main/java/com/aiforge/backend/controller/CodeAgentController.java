package com.aiforge.backend.controller;

import com.aiforge.backend.service.*;
import org.springframework.web.bind.annotation.*;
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
    }


    // =========================================
    // ANALYZE LOCAL PROJECT
    // =========================================

    @PostMapping("/analyze")
    public String analyzeProject(
            @RequestBody CodeAgentRequest request
    ) {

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
                projectPath,
                proposal
        );
    }

    @PostMapping("/test-backend-rollback")
    public BatchFixApplyService.BatchApplyResult testBackendRollback(
            @RequestBody CodeAgentRequest request
    ) {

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
                projectPath,
                proposal
        );
    }

    @PostMapping("/batch-fix-proposal")
    public BatchFixExecutorService.BatchFixProposal batchFixProposal(
            @RequestBody FixBatchRequest request
    ) {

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

        String projectPath =
                projectService.resolveProjectPath(
                        request.getProjectId()
                );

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

        UniversalAgentService.AgentRequest agentRequest =
                new UniversalAgentService.AgentRequest(
                        request.getRequest(),
                        request.getProjectId(),
                        request.getConversationId()
                );

        UniversalAgentService.AgentResult result =
                universalAgentService.execute(
                        agentRequest
                );

        String email =
                org.springframework.security.core.context.SecurityContextHolder
                        .getContext()
                        .getAuthentication()
                        .getName();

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

        String projectPath =
                projectService.resolveProjectPath(
                        request.getProjectId()
                );

        return codeAgentService.applyEdit(
                projectPath,
                request.getRelativeFilePath(),
                request.getRequest()
        );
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

        String projectPath =
                projectService.resolveProjectPath(
                        request.getProjectId()
                );

        return codeAgentService.applyPreparedEdit(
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

        String projectPath =
                projectService.resolveProjectPath(
                        request.getProjectId()
                );

        MultiErrorFixService.MultiFixResult result =
                multiErrorFixService.fixProject(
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

        return codeAgentProgressService.getProgress(
                projectId
        );
    }

    @PostMapping("/cancel/{projectId}")
    public String cancelCodeAgent(
            @PathVariable Long projectId
    ) {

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

        return codeAgentProgressService.getHistory(
                projectId
        );
    }

    @PostMapping("/rollback")
    public String rollback(
            @RequestBody RollbackRequest request
    ) {

        String projectPath =
                projectService.resolveProjectPath(
                        request.getProjectId()
                );

        return codeAgentService.rollbackEdit(
                projectPath,
                request.getRelativeFilePath(),
                request.getBackupId()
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
    }

    // =========================================
// PREPARED CODE EDIT REQUEST
// =========================================
    public static class PreparedCodeEditRequest {

        private Long projectId;

        private String preparedEditId;

        private String request;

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
    }

// =========================================
// ROLLBACK REQUEST DTO
// =========================================

    public static class RollbackRequest {

        private Long projectId;
        private String relativeFilePath;
        private String backupId;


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

}
