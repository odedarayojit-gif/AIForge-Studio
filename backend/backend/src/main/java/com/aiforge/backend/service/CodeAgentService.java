package com.aiforge.backend.service;

import com.aiforge.backend.ai.Content;
import com.aiforge.backend.ai.Part;
import com.aiforge.backend.ai.provider.AIProviderManager;
import com.aiforge.backend.entity.User;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.security.MessageDigest;
import java.util.*;

import com.aiforge.backend.ai.router.AITaskType;

import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.Path;
import java.time.Instant;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;

@Service
public class CodeAgentService {

    private final ProjectFileService projectFileService;
    private final AIProviderManager aiProviderManager;
    private final ProjectFileEditService projectFileEditService;
    private final CodeValidationService codeValidationService;
    private final ProjectBuildService projectBuildService;

    private final ConcurrentMap<String, PreparedEditSession> preparedEdits =
            new ConcurrentHashMap<>();

    private static final long PREPARED_EDIT_TTL_SECONDS = 10 * 60;


    public CodeAgentService(
            ProjectFileService projectFileService,
            ProjectFileEditService projectFileEditService,
            AIProviderManager aiProviderManager,
            CodeValidationService codeValidationService,
            ProjectBuildService projectBuildService
    ) {

        this.projectFileService =
                projectFileService;

        this.projectFileEditService =
                projectFileEditService;

        this.aiProviderManager =
                aiProviderManager;

        this.codeValidationService =
                codeValidationService;

        this.projectBuildService =
                projectBuildService;
    }


    // =========================================================
    // ANALYZE PROJECT
    // =========================================================

    public String analyzeProject(
            String projectPath,
            String userRequest
    ) {

        List<String> projectFiles =
                projectFileService.listProjectFiles(
                        projectPath
                );


        System.out.println(
                "CODE AGENT PROJECT FILE COUNT = "
                        + projectFiles.size()
        );


        List<String> selectedFiles =
                selectRelevantFiles(
                        projectFiles,
                        userRequest
                );


        System.out.println(
                "CODE AGENT SELECTED FILES = "
                        + selectedFiles
        );


        String projectContext =
                projectFileService.readProjectFiles(
                        projectPath,
                        selectedFiles
                );


        String prompt = """

                You are AIForge Studio Code Agent.

                You are analyzing a local software project.

                USER REQUEST:

                %s


                SAFE PROJECT CODE:

                %s


                Rules:

                - Analyze only the code provided in SAFE PROJECT CODE.
                - The code has already passed through a secret-protection layer.
                - Never ask for API keys, passwords, tokens, private keys,
                  credentials, .env files, or secret configuration.
                - Do not guess secret values.
                - If a file or value is redacted, leave it redacted.
                - Understand relationships between files, imports, classes,
                  functions, services, controllers, repositories and components.
                - If the user asks about an error, identify the likely root cause.
                - If the user asks for a fix, explain which file and code area
                  should be changed.
                - Do NOT claim that you edited a file.
                  This mode is currently READ-ONLY.
                - If the provided files are not enough to determine the issue,
                  clearly say which additional safe source file is needed.
                - Keep the response practical and concise.
                - Preserve the language/script of the user's request.

                """.formatted(
                userRequest,
                projectContext
        );


        return aiProviderManager.generateResponse(
                List.of(
                        new Content(
                                "user",
                                List.of(
                                        new Part(
                                                prompt
                                        )
                                )
                        )
                ),
                AITaskType.SIMPLE
        );
    }


    // =========================================================
    // PREPARE SAFE EDIT
    // =========================================================

    // =========================================================
// PREPARE SAFE EDIT
// =========================================================
    public CodeEditPlan prepareEdit(
            String projectPath,
            String relativeFilePath,
            String userRequest
    ) {
        return prepareEdit(projectPath, relativeFilePath, userRequest, null);
    }

    public CodeEditPlan prepareEdit(
            String projectPath,
            String relativeFilePath,
            String userRequest,
            String expectedCurrentHash
    ) {

        String currentContent =
                projectFileService.readProjectFile(
                        projectPath,
                        relativeFilePath
                );

        String currentContentHash =
                PhysicalFileWriteTransactionExecutor.computeSha256Hex(
                        currentContent != null ? currentContent.getBytes(StandardCharsets.UTF_8) : new byte[0]
                );

        if (expectedCurrentHash != null && !expectedCurrentHash.isBlank()) {
            byte[] actualBytes = currentContentHash.toLowerCase(Locale.ROOT).getBytes(StandardCharsets.UTF_8);
            byte[] expectedBytes = expectedCurrentHash.toLowerCase(Locale.ROOT).getBytes(StandardCharsets.UTF_8);
            if (!MessageDigest.isEqual(actualBytes, expectedBytes)) {
                throw new ResponseStatusException(
                        HttpStatus.CONFLICT,
                        "Target file content on disk has changed from expected base hash. Expected: "
                                + expectedCurrentHash + ", but disk has: " + currentContentHash
                );
            }
        }

        String prompt =
                buildSingleFileEditPrompt(
                        relativeFilePath,
                        userRequest,
                        currentContent
                );

        String correctedContent =
                aiProviderManager.generateResponse(
                        List.of(
                                new Content(
                                        "user",
                                        List.of(
                                                new Part(prompt)
                                        )
                                )
                        ),
                        AITaskType.CODE_EDIT
                );

        correctedContent =
                cleanGeneratedCode(
                        correctedContent
                );

        String preparedEditId =
                UUID.randomUUID().toString();

        CodeEditPlan plan =
                new CodeEditPlan(
                        relativeFilePath,
                        currentContent,
                        correctedContent,
                        preparedEditId,
                        currentContentHash
                );

        preparedEdits.put(
                preparedEditId,
                new PreparedEditSession(
                        Path.of(projectPath)
                                .toAbsolutePath()
                                .normalize()
                                .toString(),
                        plan,
                        userRequest,
                        Instant.now()
                )
        );

        return plan;
    }

    // =========================================================
// APPLY PREPARED EDIT
//
// IMPORTANT:
// This method applies EXACTLY the content generated during
// prepareEdit().
// It does NOT call AI again.
// =========================================================
    public CodeEditResult applyPreparedEdit(
            String projectPath,
            String preparedEditId,
            String userRequest
    ) {
        return applyPreparedEdit(null, null, projectPath, preparedEditId, userRequest, null);
    }

    public CodeEditResult applyPreparedEdit(
            User user,
            Long projectId,
            String projectPath,
            String preparedEditId,
            String userRequest
    ) {
        return applyPreparedEdit(user, projectId, projectPath, preparedEditId, userRequest, null);
    }

    public CodeEditResult applyPreparedEdit(
            User user,
            Long projectId,
            String projectPath,
            String preparedEditId,
            String userRequest,
            String expectedCurrentHash
    ) {

        // =====================================================
        // 1. PREPARED EDIT ID VALIDATION
        // =====================================================

        if (preparedEditId == null ||
                preparedEditId.isBlank()) {

            return new CodeEditResult(
                    null,
                    "Prepared edit ID is missing.",
                    null,
                    false
            );
        }

        // =====================================================
        // 2. ATOMIC ONE-TIME CONSUMPTION OF PREPARED SESSION
        //
        // Atomic remove prevents concurrent apply requests from
        // both executing against the same prepared session.
        // =====================================================

        PreparedEditSession session =
                preparedEdits.remove(preparedEditId);

        if (session == null) {

            return new CodeEditResult(
                    null,
                    "Prepared edit was not found or has expired.",
                    null,
                    false
            );
        }

        // =====================================================
        // 3. PREPARED EDIT TTL
        // =====================================================

        if (
                session.createdAt()
                        .plusSeconds(PREPARED_EDIT_TTL_SECONDS)
                        .isBefore(Instant.now())
        ) {

            preparedEdits.remove(preparedEditId);

            return new CodeEditResult(
                    session.plan() != null
                            ? session.plan().getFilePath()
                            : null,
                    "Prepared edit has expired. Please prepare the change again.",
                    null,
                    false
            );
        }

        // =====================================================
        // 4. PROJECT OWNERSHIP VALIDATION
        // =====================================================

        if (projectPath == null || projectPath.isBlank()) {

            return new CodeEditResult(
                    null,
                    "Project path is required.",
                    null,
                    false
            );
        }

        String normalizedProjectPath =
                Path.of(projectPath)
                        .toAbsolutePath()
                        .normalize()
                        .toString();

        if (!normalizedProjectPath.equals(session.projectPath())) {

            return new CodeEditResult(
                    session.plan() != null
                            ? session.plan().getFilePath()
                            : null,
                    "Prepared edit does not belong to this project.",
                    null,
                    false
            );
        }

        // =====================================================
        // 5. GET SERVER-SIDE PREPARED PLAN
        // =====================================================

        CodeEditPlan plan =
                session.plan();

        if (plan == null) {

            return new CodeEditResult(
                    null,
                    "Prepared code edit plan is required.",
                    null,
                    false
            );
        }

        String relativeFilePath =
                plan.getFilePath();

        if (
                relativeFilePath == null ||
                        relativeFilePath.isBlank()
        ) {

            return new CodeEditResult(
                    null,
                    "Prepared code edit file path is empty.",
                    null,
                    false
            );
        }

        // =====================================================
        // 6. USE SERVER-STORED USER REQUEST
        //
        // Browser request is NOT trusted for safety decisions.
        // =====================================================

        String effectiveUserRequest =
                session.userRequest();

        if (effectiveUserRequest == null) {
            effectiveUserRequest = "";
        }

        // =====================================================
        // 7. TARGET PATH SAFETY
        // =====================================================

        Path projectRoot =
                Paths.get(projectPath)
                        .toAbsolutePath()
                        .normalize();

        Path targetFile =
                projectRoot
                        .resolve(relativeFilePath)
                        .normalize();

        if (!targetFile.startsWith(projectRoot)) {

            return new CodeEditResult(
                    relativeFilePath,
                    "Prepared edit was blocked because the target file is outside the project root.",
                    null,
                    false
            );
        }

        if (
                !Files.exists(targetFile) ||
                        !Files.isRegularFile(targetFile)
        ) {

            return new CodeEditResult(
                    relativeFilePath,
                    "Prepared edit target file no longer exists.",
                    null,
                    false
            );
        }

        // =====================================================
        // 8. READ CURRENT FILE
        // =====================================================

        String currentContent =
                projectFileService.readProjectFile(
                        projectPath,
                        relativeFilePath
                );

        if (currentContent == null) {

            return new CodeEditResult(
                    relativeFilePath,
                    "Could not read the current target file.",
                    null,
                    false
            );
        }

        // =====================================================
        // 9. STALE DIFF PROTECTION
        //
        // The file must still be exactly the same as when
        // prepareEdit() generated the diff.
        // =====================================================

        if (
                !Objects.equals(
                        currentContent,
                        plan.getOriginalContent()
                )
        ) {

            return new CodeEditResult(
                    relativeFilePath,
                    "Prepared edit was rejected because the file changed after the diff was generated. Please prepare the edit again.",
                    null,
                    false
            );
        }

        // =====================================================
        // 10. GET EXACT PREPARED CONTENT
        // =====================================================

        String correctedContent =
                plan.getCorrectedContent();

        // =====================================================
        // 11. CENTRAL SAFETY VALIDATION
        //
        // IMPORTANT:
        // Use effectiveUserRequest, NOT browser userRequest.
        // =====================================================

        String safetyIssue =
                validateProposedEditSafety(
                        currentContent,
                        correctedContent,
                        relativeFilePath,
                        effectiveUserRequest
                );

        // =====================================================
        // 12. NO-OP
        // =====================================================

        if ("NO_OP".equals(safetyIssue)) {

            return new CodeEditResult(
                    relativeFilePath,
                    "No edit was required. The prepared content matches the existing file.",
                    null,
                    true,
                    List.of()
            );
        }

        // =====================================================
        // 13. SAFETY FAILURE
        // =====================================================

        if (safetyIssue != null) {

            return new CodeEditResult(
                    relativeFilePath,
                    "Prepared edit was blocked by safety validation.\n\n"
                            + safetyIssue,
                    null,
                    false
            );
        }

        // =====================================================
        // 14. APPLY EXACT PREPARED CONTENT
        // =====================================================

        String effectiveExpectedHash = expectedCurrentHash;
        if (effectiveExpectedHash == null || effectiveExpectedHash.isBlank()) {
            if (plan.getContentHash() != null && !plan.getContentHash().isBlank()) {
                effectiveExpectedHash = plan.getContentHash();
            } else if (plan.getOriginalContent() != null) {
                effectiveExpectedHash = PhysicalFileWriteTransactionExecutor.computeSha256Hex(
                        plan.getOriginalContent().getBytes(StandardCharsets.UTF_8)
                );
            }
        }

        ProjectFileEditService.EditResult editResult;
        if (user != null && projectId != null) {
            editResult = projectFileEditService.updateFile(
                    user,
                    projectId,
                    projectPath,
                    relativeFilePath,
                    correctedContent,
                    effectiveExpectedHash
            );
        } else {
            editResult = projectFileEditService.updateFile(
                    projectPath,
                    relativeFilePath,
                    correctedContent
            );
        }

        System.out.println(
                "PREPARED AI EDIT APPLIED = "
                        + relativeFilePath
        );

        boolean frontendFile =
                isFrontendFile(relativeFilePath);

        // =====================================================
        // 15. FRONTEND VALIDATION
        // =====================================================

        if (frontendFile) {

            CodeValidationService.ValidationResult fileValidation =
                    codeValidationService.validateFrontendFile(
                            projectPath,
                            relativeFilePath
                    );

            if (!fileValidation.isSuccess()) {

                String rollbackFailure = performAutoRollback(
                        user,
                        projectId,
                        projectPath,
                        relativeFilePath,
                        editResult.getBackupId(),
                        editResult.getAppliedContentHash()
                );

                if (rollbackFailure != null) {
                    return new CodeEditResult(
                            editResult.getFilePath(),
                            "Approved edit failed syntax validation and automated rollback FAILED: " + rollbackFailure
                                    + "\n\n" + fileValidation.getOutput(),
                            editResult.getBackupId(),
                            false
                    );
                }

                return new CodeEditResult(
                        editResult.getFilePath(),
                        "Approved edit failed syntax validation, so the original file was restored.\n\n"
                                + fileValidation.getOutput(),
                        editResult.getBackupId(),
                        false
                    );
            }

            CodeValidationService.ValidationResult buildValidation =
                    codeValidationService.validateFrontend(
                            projectPath
                    );

            if (!buildValidation.isSuccess()) {

                String rollbackFailure = performAutoRollback(
                        user,
                        projectId,
                        projectPath,
                        relativeFilePath,
                        editResult.getBackupId(),
                        editResult.getAppliedContentHash()
                );

                if (rollbackFailure != null) {
                    return new CodeEditResult(
                            editResult.getFilePath(),
                            "Approved edit failed frontend build and automated rollback FAILED: " + rollbackFailure
                                    + "\n\n" + buildValidation.getOutput(),
                            editResult.getBackupId(),
                            false
                    );
                }

                return new CodeEditResult(
                        editResult.getFilePath(),
                        "Approved edit failed frontend build, so the original file was restored.\n\n"
                                + buildValidation.getOutput(),
                        editResult.getBackupId(),
                        false
                );
            }

        } else {

            // =================================================
            // 16. BACKEND / NON-FRONTEND VALIDATION
            // =================================================

            ProjectBuildService.BuildResult buildResult =
                    projectBuildService.buildProject(
                            projectPath
                    );

            if (!buildResult.isSuccess()) {

                String rollbackFailure = performAutoRollback(
                        user,
                        projectId,
                        projectPath,
                        relativeFilePath,
                        editResult.getBackupId(),
                        editResult.getAppliedContentHash()
                );

                if (rollbackFailure != null) {
                    return new CodeEditResult(
                            editResult.getFilePath(),
                            "Approved edit failed project build and automated rollback FAILED: " + rollbackFailure
                                    + "\n\n" + buildResult.getOutput(),
                            editResult.getBackupId(),
                            false
                    );
                }

                return new CodeEditResult(
                        editResult.getFilePath(),
                        "Approved edit failed project build, so the original file was restored.\n\n"
                                + buildResult.getOutput(),
                        editResult.getBackupId(),
                        false
                );
            }
        }

        // =====================================================
        // 17. SUCCESS
        //
        // Remove the prepared session ONLY after the file
        // was successfully applied and validation passed.
        // =====================================================

        preparedEdits.remove(preparedEditId);

        System.out.println(
                "PREPARED EDIT SESSION CONSUMED = "
                        + preparedEditId
        );

        return new CodeEditResult(
                editResult.getFilePath(),
                "Approved edit applied successfully and project validation passed.",
                editResult.getBackupId(),
                true,
                List.of(editResult.getFilePath()),
                editResult.getAppliedContentHash()
        );
    }

// =========================================================
// APPLY EDIT + OLLAMA -> GEMINI FALLBACK + VALIDATE + ROLLBACK
// =========================================================

    public CodeEditResult applyEdit(
            String projectPath,
            String relativeFilePath,
            String userRequest
    ) {
        return applyEdit(null, null, projectPath, relativeFilePath, userRequest, null);
    }

    public CodeEditResult applyEdit(
            User user,
            Long projectId,
            String projectPath,
            String relativeFilePath,
            String userRequest
    ) {
        return applyEdit(user, projectId, projectPath, relativeFilePath, userRequest, null);
    }

    public CodeEditResult applyDirectEdit(
            User user,
            Long projectId,
            String projectPath,
            String relativeFilePath,
            String newContent,
            String expectedCurrentHash
    ) {
        ProjectFileEditService.EditResult editResult;
        if (user != null && projectId != null) {
            editResult = projectFileEditService.updateFile(
                    user,
                    projectId,
                    projectPath,
                    relativeFilePath,
                    newContent,
                    expectedCurrentHash
            );
        } else {
            editResult = projectFileEditService.updateFile(
                    projectPath,
                    relativeFilePath,
                    newContent
            );
        }
        return new CodeEditResult(
                editResult.getFilePath(),
                "Guarded direct edit applied successfully.",
                editResult.getBackupId(),
                true,
                List.of(editResult.getFilePath()),
                editResult.getAppliedContentHash()
        );
    }

    public CodeEditResult applyEdit(
            User user,
            Long projectId,
            String projectPath,
            String relativeFilePath,
            String userRequest,
            String expectedCurrentHash
    ) {

        /*
         * STEP 1
         * First attempt -> normal AI routing
         * SIMPLE / CODE / PROJECT -> Ollama
         */
        CodeEditPlan plan =
                prepareEdit(
                        projectPath,
                        relativeFilePath,
                        userRequest
                );


        /*
         * CENTRAL SAFETY VALIDATION
         */
        String safetyIssue = validateProposedEditSafety(
                plan.getOriginalContent(),
                plan.getCorrectedContent(),
                relativeFilePath,
                userRequest
        );


        /*
         * =====================================================
         * OLLAMA OUTPUT FAILED SAFETY
         * -> FORCE GEMINI FALLBACK
         * =====================================================
         */
        if (safetyIssue != null) {

            /*
             * NO-OP means AI correctly returned same file.
             */
            if ("NO_OP".equals(safetyIssue)) {

                return new CodeEditResult(
                        relativeFilePath,
                        "No edit was required. The AI returned the existing file content unchanged.",
                        null
                );
            }


            System.out.println(
                    "===================================="
            );

            System.out.println(
                    "OLLAMA EDIT FAILED SAFETY CHECK"
            );

            System.out.println(
                    "SWITCHING TO GEMINI FALLBACK"
            );

            System.out.println(
                    "===================================="
            );


            /*
             * Read original safe file again.
             */
            String originalContent =
                    projectFileService.readProjectFile(
                            projectPath,
                            relativeFilePath
                    );


            /*
             * Build the same edit prompt,
             * but force Gemini instead of router.
             */
            String geminiPrompt = """

                You are AIForge Studio Code Agent.

                The previous local AI generated an unsafe or incomplete
                source-code edit.

                You are the FALLBACK CODE GENERATION MODEL.

                The user wants you to fix or modify ONE source file.

                USER REQUEST:

                %s


                TARGET FILE:

                %s


                CURRENT SAFE FILE CONTENT:

                %s


                IMPORTANT RULES:

                - Return the COMPLETE corrected content of the target file.
                - Preserve all existing functionality that is unrelated to the requested change.
                - Fix only what is required by the user request.
                - Do not remove imports, methods, components or logic unless necessary.
                - Preserve existing project architecture.
                - Do not rewrite the entire file unnecessarily.
                - Never insert API keys, passwords, tokens, private keys or credentials.
                - Any [REDACTED] value must remain [REDACTED].
                - Do not add markdown explanation.
                - Do not use ``` code fences.
                - Do not write text before or after the source code.
                - Output ONLY the complete corrected file content.

                """.formatted(
                    userRequest,
                    relativeFilePath,
                    originalContent
            );


            String geminiContent;

            try {

                /*
                 * FORCE GEMINI
                 *
                 * This bypasses Ollama and the normal router.
                 */
                geminiContent =
                        aiProviderManager.generateGeminiResponse(
                                List.of(
                                        new Content(
                                                "user",
                                                List.of(
                                                        new Part(
                                                                geminiPrompt
                                                        )
                                                )
                                        )
                                )
                        );


                geminiContent =
                        cleanGeneratedCode(
                                geminiContent
                        );


                System.out.println(
                        "GEMINI FALLBACK CODE GENERATED"
                );


            } catch (Exception e) {

                System.out.println(
                        "GEMINI FALLBACK FAILED"
                );

                System.out.println(
                        "Reason: " + e.getMessage()
                );


                return new CodeEditResult(
                        relativeFilePath,
                        "Ollama generated an unsafe edit and Gemini fallback was unavailable.\n\n"
                                + "Original safety issue:\n"
                                + safetyIssue,
                        null
                );
            }


            /*
             * =================================================
             * GEMINI OUTPUT ALSO GOES THROUGH SAME SAFETY CHECK
             * =================================================
             */
            String geminiSafetyIssue = validateProposedEditSafety(
                    originalContent,
                    geminiContent,
                    relativeFilePath,
                    userRequest
            );


            if (geminiSafetyIssue != null) {

                if ("NO_OP".equals(geminiSafetyIssue)) {

                    return new CodeEditResult(
                            relativeFilePath,
                            "No edit was required. Gemini returned the existing file content unchanged.",
                            null
                    );
                }


                System.out.println(
                        "GEMINI FALLBACK ALSO FAILED SAFETY CHECK"
                );


                return new CodeEditResult(
                        relativeFilePath,
                        "Both Ollama and Gemini generated edits that failed safety validation.\n\n"
                                + "Ollama safety issue:\n"
                                + safetyIssue
                                + "\n\nGemini safety issue:\n"
                                + geminiSafetyIssue,
                        null
                );
            }


            /*
             * Gemini passed safety.
             * Replace the original Ollama plan.
             */
            plan =
                    new CodeEditPlan(
                            relativeFilePath,
                            originalContent,
                            geminiContent
                    );


            System.out.println(
                    "GEMINI FALLBACK PASSED SAFETY CHECK"
            );
        }


        /*
         * =====================================================
         * STEP 2
         * Backup + actual update
         * =====================================================
         */
        ProjectFileEditService.EditResult editResult;
        if (user != null && projectId != null) {
            if (expectedCurrentHash != null) {
                editResult = projectFileEditService.updateFile(
                        user,
                        projectId,
                        projectPath,
                        relativeFilePath,
                        plan.getCorrectedContent(),
                        expectedCurrentHash
                );
            } else {
                editResult = projectFileEditService.updateFile(
                        user,
                        projectId,
                        projectPath,
                        relativeFilePath,
                        plan.getCorrectedContent()
                );
            }
        } else {
            editResult = projectFileEditService.updateFile(
                    projectPath,
                    relativeFilePath,
                    plan.getCorrectedContent()
            );
        }


        System.out.println(
                "AI EDIT APPLIED = "
                        + relativeFilePath
        );


        /*
         * =====================================================
         * STEP 3
         * Detect frontend file
         * =====================================================
         */
        boolean frontendFile =
                isFrontendFile(
                        relativeFilePath
                );


        /*
         * =====================================================
         * NON-FRONTEND VALIDATION
         * =====================================================
         */
        if (!frontendFile) {

            System.out.println(
                    "VALIDATING NON-FRONTEND EDIT = "
                            + relativeFilePath
            );


            ProjectBuildService.BuildResult buildResult =
                    projectBuildService.buildProject(
                            projectPath
                    );


            if (!buildResult.isSuccess()) {

                System.out.println(
                        "NON-FRONTEND EDIT VALIDATION FAILED"
                );


                System.out.println(
                        buildResult.getOutput()
                );


                /*
                 * AUTO ROLLBACK
                 */
                String rollbackFailure = performAutoRollback(
                        user,
                        projectId,
                        projectPath,
                        relativeFilePath,
                        editResult.getBackupId(),
                        editResult.getAppliedContentHash()
                );

                if (rollbackFailure != null) {
                    return new CodeEditResult(
                            editResult.getFilePath(),
                            "Edit failed project build and automated rollback FAILED: " + rollbackFailure
                                    + "\n\nBuild output:\n" + buildResult.getOutput(),
                            editResult.getBackupId()
                    );
                }

                return new CodeEditResult(
                        editResult.getFilePath(),
                        "Edit failed project build, so the original file was automatically restored.\n\nBuild output:\n"
                                + buildResult.getOutput(),
                        editResult.getBackupId()
                );
            }


            System.out.println(
                    "NON-FRONTEND EDIT VALIDATION PASSED"
            );


            return new CodeEditResult(
                    editResult.getFilePath(),
                    "Edit applied successfully and project build passed.",
                    editResult.getBackupId(),
                    user != null && projectId != null,
                    editResult.getAppliedContentHash()
            );
        }


        /*
         * =====================================================
         * FRONTEND FILE VALIDATION
         * =====================================================
         */
        CodeValidationService.ValidationResult fileValidation =
                codeValidationService.validateFrontendFile(
                        projectPath,
                        relativeFilePath
                );


        if (!fileValidation.isSuccess()) {

            System.out.println(
                    "EDITED FILE SYNTAX VALIDATION FAILED"
            );


            System.out.println(
                    fileValidation.getOutput()
            );


            /*
             * AUTO ROLLBACK
             */
            String rollbackFailure = performAutoRollback(
                    user,
                    projectId,
                    projectPath,
                    relativeFilePath,
                    editResult.getBackupId(),
                    editResult.getAppliedContentHash()
            );

            if (rollbackFailure != null) {
                return new CodeEditResult(
                        editResult.getFilePath(),
                        "Edited file failed syntax validation and automated rollback FAILED: " + rollbackFailure
                                + "\n\nValidation output:\n" + fileValidation.getOutput(),
                        editResult.getBackupId()
                );
            }

            return new CodeEditResult(
                    editResult.getFilePath(),
                    "Edited file failed syntax validation, so the original file was automatically restored.\n\nValidation output:\n"
                            + fileValidation.getOutput(),
                    editResult.getBackupId()
            );
        }


        /*
         * =====================================================
         * FULL FRONTEND BUILD
         * =====================================================
         */
        CodeValidationService.ValidationResult validation =
                codeValidationService.validateFrontend(
                        projectPath
                );


        if (validation.isSuccess()) {

            System.out.println(
                    "AI EDIT VALIDATION PASSED"
            );


            return new CodeEditResult(
                    editResult.getFilePath(),
                    "Edit applied successfully and frontend build passed.",
                    editResult.getBackupId(),
                    user != null && projectId != null,
                    editResult.getAppliedContentHash()
            );
        }


        /*
         * =====================================================
         * FRONTEND BUILD FAILED
         * =====================================================
         */
        System.out.println(
                "AI EDIT VALIDATION FAILED"
        );


        System.out.println(
                validation.getOutput()
        );


        /*
         * AUTO ROLLBACK
         */
        String rollbackFailure = performAutoRollback(
                user,
                projectId,
                projectPath,
                relativeFilePath,
                editResult.getBackupId(),
                editResult.getAppliedContentHash()
        );

        if (rollbackFailure != null) {
            return new CodeEditResult(
                    editResult.getFilePath(),
                    "Edit failed validation and automated rollback FAILED: " + rollbackFailure
                            + "\n\nBuild output:\n" + validation.getOutput(),
                    editResult.getBackupId()
            );
        }

        return new CodeEditResult(
                editResult.getFilePath(),
                "Edit failed validation, so the original file was automatically restored.\n\nBuild output:\n"
                        + validation.getOutput(),
                editResult.getBackupId()
        );
    }

    private String performAutoRollback(
            User user,
            Long projectId,
            String projectPath,
            String relativeFilePath,
            String backupId,
            String expectedCurrentHash
    ) {
        try {
            if (user != null && projectId != null) {
                projectFileEditService.restoreBackup(
                        user,
                        projectId,
                        projectPath,
                        relativeFilePath,
                        backupId,
                        expectedCurrentHash
                );
            } else {
                projectFileEditService.restoreBackup(
                        projectPath,
                        relativeFilePath,
                        backupId
                );
            }
            System.out.println("AUTO ROLLBACK COMPLETED = " + relativeFilePath);
            return null;
        } catch (Exception e) {
            System.err.println("AUTO ROLLBACK FAILED = " + e.getMessage());
            return e.getMessage();
        }
    }

    private List<MultiFileEditProposal> parseMultiFileEditResponse(
            String response,
            List<String> allowedFiles
    ) {

        if (
                response == null
                        || response.isBlank()
        ) {

            throw new RuntimeException(
                    "AI returned an empty multi-file edit response."
            );
        }

        List<MultiFileEditProposal> proposals =
                new ArrayList<>();

        String[] lines =
                response.split(
                        "\\R",
                        -1
                );

        for (
                int i = 0;
                i < lines.length;
                i++
        ) {

            String line =
                    lines[i].trim();

            boolean isEditFile =
                    line.startsWith(
                            "EDIT_FILE="
                    );

            boolean isCreateFile =
                    line.startsWith(
                            "CREATE_FILE="
                    );

            if (
                    !isEditFile
                            && !isCreateFile
            ) {

                continue;
            }

            boolean createFile =
                    isCreateFile;

            String requestedPath;

            if (isEditFile) {

                requestedPath =
                        line.substring(
                                "EDIT_FILE=".length()
                        ).trim();

            } else {

                requestedPath =
                        line.substring(
                                "CREATE_FILE=".length()
                        ).trim();
            }

            if (
                    requestedPath == null
                            || requestedPath.isBlank()
            ) {

                System.out.println(
                        "CODE AGENT INFO: Ignoring empty file directive = "
                                + line
                );

                continue;
            }

            if (
                    requestedPath.equalsIgnoreCase("N/A")
                            || requestedPath.equalsIgnoreCase("<N/A>")
                            || requestedPath.equalsIgnoreCase("NONE")
                            || requestedPath.equalsIgnoreCase("<NONE>")
                            || requestedPath.equalsIgnoreCase("NULL")
                            || requestedPath.equalsIgnoreCase("<NULL>")
            ) {

                System.out.println(
                        "CODE AGENT INFO: Ignoring placeholder file directive = "
                                + requestedPath
                );

                continue;
            }

            if (
                    requestedPath == null
                            || requestedPath.isBlank()
            ) {

                throw new RuntimeException(
                        "AI returned an empty target file path."
                );
            }

            String authorizedPath;

            if (createFile) {

                if (
                        !isSafeNewFilePath(
                                requestedPath
                        )
                ) {

                    throw new RuntimeException(
                            "AI attempted to create an unsafe file: "
                                    + requestedPath
                    );
                }

                authorizedPath =
                        normalizePath(
                                requestedPath
                        );

            } else {

                authorizedPath =
                        findAuthorizedFile(
                                requestedPath,
                                allowedFiles
                        );

                String resolvedAuthorizedPath =
                        resolveAuthorizedFilePath(
                                requestedPath,
                                allowedFiles
                        );

                if (resolvedAuthorizedPath == null) {
                    throw new RuntimeException(
                            "AI attempted to edit unauthorized file: "
                                    + requestedPath
                    );
                }

                requestedPath = resolvedAuthorizedPath;
            }

            for (
                    MultiFileEditProposal existing
                    : proposals
            ) {

                if (
                        normalizePath(
                                existing.getFilePath()
                        ).equals(
                                normalizePath(
                                        authorizedPath
                                )
                        )
                ) {

                    throw new RuntimeException(
                            "AI returned the same file more than once: "
                                    + authorizedPath
                    );
                }
            }


            /*
             * Find opening <<<CONTENT marker.
             */
            int contentStartIndex =
                    i + 1;

            while (
                    contentStartIndex < lines.length
                            && !isOpeningContentMarker(
                            lines[contentStartIndex]
                    )
            ) {

                contentStartIndex++;
            }

            if (
                    contentStartIndex >= lines.length
            ) {

                throw new RuntimeException(
                        "Missing <<<CONTENT marker for "
                                + authorizedPath
                );
            }

            StringBuilder content =
                    new StringBuilder();

            boolean closingMarkerFound =
                    false;

            int nextIndex =
                    contentStartIndex + 1;

            while (
                    nextIndex < lines.length
            ) {

                String currentLine =
                        lines[nextIndex];

                String trimmedLine =
                        currentLine.trim();

                /*
                 * Normal / tolerant closing marker.
                 */
                if (
                        isClosingContentMarker(
                                trimmedLine
                        )
                ) {

                    closingMarkerFound =
                            true;

                    break;
                }

                /*
                 * Missing closing marker:
                 * next file begins here.
                 */
                if (
                        trimmedLine.startsWith(
                                "EDIT_FILE="
                        )
                                || trimmedLine.startsWith(
                                "CREATE_FILE="
                        )
                ) {

                    break;
                }

                /*
                 * Response ended without closing marker.
                 */
                if (
                        "END".equals(
                                trimmedLine
                        )
                ) {

                    break;
                }

                content
                        .append(
                                currentLine
                        )
                        .append(
                                "\n"
                        );

                nextIndex++;
            }

            if (!closingMarkerFound) {

                System.out.println(
                        "CODE AGENT WARNING: Missing CONTENT>>> marker for "
                                + authorizedPath
                                + " - using implicit content boundary."
                );
            }

            String correctedContent =
                    cleanGeneratedCode(
                            content
                                    .toString()
                                    .trim()
                    );

            if (
                    correctedContent == null
                            || correctedContent.isBlank()
            ) {

                throw new RuntimeException(
                        "AI returned empty content for "
                                + authorizedPath
                );
            }

            correctedContent = cleanGeneratedContent(correctedContent);


            proposals.add(
                    new MultiFileEditProposal(
                            authorizedPath,
                            correctedContent,
                            createFile
                    )
            );

            if (
                    proposals.size() > 6
            ) {

                throw new RuntimeException(
                        "AI proposed more than 6 file edits."
                );
            }

            /*
             * If nextIndex is another file directive,
             * let the outer loop process it.
             */
            if (
                    nextIndex < lines.length
                            && (
                            lines[nextIndex]
                                    .trim()
                                    .startsWith(
                                            "EDIT_FILE="
                                    )
                                    || lines[nextIndex]
                                    .trim()
                                    .startsWith(
                                            "CREATE_FILE="
                                    )
                    )
            ) {

                i =
                        nextIndex - 1;

            } else {

                i =
                        nextIndex;
            }
        }

        return proposals;
    }

    private String resolveAuthorizedFilePath(
            String requestedPath,
            List<String> allowedFiles
    ) {

        if (requestedPath == null || requestedPath.isBlank()) {
            return null;
        }

        if (allowedFiles == null || allowedFiles.isEmpty()) {
            return null;
        }

        String normalizedRequested =
                normalizePath(requestedPath);

        // First: exact authorized path match.
        for (String allowedFile : allowedFiles) {

            if (allowedFile == null || allowedFile.isBlank()) {
                continue;
            }

            String normalizedAllowed =
                    normalizePath(allowedFile);

            if (normalizedAllowed.equals(normalizedRequested)) {
                return normalizedAllowed;
            }
        }

        // Second: resolve only when filename is unique.
        String requestedFileName =
                Paths.get(normalizedRequested)
                        .getFileName()
                        .toString();

        String matchedPath = null;
        int matchCount = 0;

        for (String allowedFile : allowedFiles) {

            if (allowedFile == null || allowedFile.isBlank()) {
                continue;
            }

            String normalizedAllowed =
                    normalizePath(allowedFile);

            String allowedFileName =
                    Paths.get(normalizedAllowed)
                            .getFileName()
                            .toString();

            if (allowedFileName.equalsIgnoreCase(
                    requestedFileName
            )) {
                matchedPath = normalizedAllowed;
                matchCount++;
            }
        }

        // Only resolve automatically when exactly one
        // authorized file has that filename.
        if (matchCount == 1) {
            System.out.println(
                    "CODE AGENT PATH RESOLVED = "
                            + requestedPath
                            + " -> "
                            + matchedPath
            );

            return matchedPath;
        }

        return null;
    }

    private String cleanGeneratedContent(String content) {

        if (content == null) {
            return "";
        }

        String cleaned =
                content
                        .replace("\r\n", "\n")
                        .replace("\r", "\n")
                        .trim();

        String[] lines = cleaned.split("\n", -1);

        int end = lines.length;

        while (end > 0) {

            String lastLine = lines[end - 1].trim();

            if (lastLine.equals("END")
                    || lastLine.equals("CONTENT>>>")
                    || lastLine.equals("CONTENT")) {

                end--;
                continue;
            }

            break;
        }

        StringBuilder result = new StringBuilder();

        for (int i = 0; i < end; i++) {
            if (i > 0) {
                result.append('\n');
            }
            result.append(lines[i]);
        }

        return result.toString().trim();
    }

    private boolean isSafeNewFilePath(
            String requestedPath
    ) {

        if (
                requestedPath == null
                        || requestedPath.isBlank()
        ) {

            return false;
        }

        String normalized =
                requestedPath
                        .replace(
                                "\\",
                                "/"
                        )
                        .trim();

        /*
         * Absolute Windows / Unix paths blocked.
         */
        if (
                normalized.startsWith("/")
                        || normalized.matches(
                        "^[A-Za-z]:/.*"
                )
        ) {

            return false;
        }

        /*
         * Path traversal blocked.
         */
        if (
                normalized.contains("../")
                        || normalized.equals("..")
                        || normalized.startsWith("../")
                        || normalized.contains("/..")
        ) {

            return false;
        }

        /*
         * Control characters blocked.
         */
        if (
                normalized
                        .chars()
                        .anyMatch(
                                Character::isISOControl
                        )
        ) {

            return false;
        }

        /*
         * Protected directories blocked.
         */
        String lower =
                normalized.toLowerCase();

        String[] blockedDirectories = {
                ".git",
                ".idea",
                ".vscode",
                "node_modules",
                "target",
                "build",
                "dist",
                "out",
                ".next",
                "coverage",
                ".aiforge-backups"
        };

        for (
                String blocked
                : blockedDirectories
        ) {

            if (
                    lower.equals(blocked)
                            || lower.startsWith(
                            blocked + "/"
                    )
                            || lower.contains(
                            "/" + blocked + "/"
                    )
            ) {

                return false;
            }
        }

        return true;
    }

    private boolean isOpeningContentMarker(
            String line
    ) {

        if (line == null) {
            return false;
        }

        return line.trim().matches(
                "(?i)^<{2,}CONTENT\\s*$"
        );
    }


    private boolean isClosingContentMarker(
            String line
    ) {

        if (line == null) {
            return false;
        }

        String trimmed =
                line.trim();

        return trimmed.matches(
                "(?i)^CONTENT>{2,}\\s*$"
        )
                || trimmed.matches(
                "(?i)^>{2,}CONTENT\\s*$"
        )
                || trimmed.matches(
                "(?i)^<{2,}CONTENT>{2,}\\s*$"
        )
                || trimmed.matches(
                "^>{3,}\\s*$"
        );

    }
    private String findAuthorizedFile(
            String requestedPath,
            List<String> allowedFiles
    ) {

        String normalizedRequestedPath =
                normalizePath(
                        requestedPath
                );

        for (String allowedFile : allowedFiles) {

            if (
                    normalizePath(
                            allowedFile
                    ).equals(
                            normalizedRequestedPath
                    )
            ) {

                return allowedFile;
            }
        }

        return null;
    }


    private String normalizePath(
            String path
    ) {

        if (path == null) {
            return "";
        }

        return path
                .replace(
                        "\\",
                        "/"
                )
                .trim();
    }

    // =========================================================
    // ROLLBACK EDIT
    // =========================================================

    public String rollbackEdit(
            User user,
            Long projectId,
            String projectPath,
            String relativeFilePath,
            String backupId,
            String expectedCurrentHash
    ) {
        projectFileEditService.restoreBackup(
                user,
                projectId,
                projectPath,
                relativeFilePath,
                backupId,
                expectedCurrentHash
        );

        return "Rollback successful";
    }

    public String rollbackEdit(
            String projectPath,
            String relativeFilePath,
            String backupId
    ) {

        projectFileEditService.restoreBackup(
                projectPath,
                relativeFilePath,
                backupId
        );

        return "Rollback successful";
    }


    // =========================================================
    // SMART AUTO FILE DETECTION
    // =========================================================

    public AutoFileSelectionResult detectRelevantFiles(
            String projectPath,
            String userRequest
    ) {

        /*
         * STEP 1
         * Safe project files
         */
        List<String> projectFiles =
                projectFileService.listProjectFiles(
                        projectPath
                );

        String detectedNewFilePath =
                detectRequestedNewFilePath(
                        userRequest,
                        projectFiles
                );

        if (
                detectedNewFilePath != null
        ) {

            System.out.println(
                    "CODE AGENT NEW FILE DETECTED = "
                            + detectedNewFilePath
            );

            List<String> relatedExistingFiles =
                    selectRelevantFiles(
                            projectFiles,
                            userRequest
                    );

            List<String> relatedFiles =
                    new ArrayList<>();

            relatedFiles.add(
                    detectedNewFilePath
            );

            for (
                    String file
                    : relatedExistingFiles
            ) {

                if (
                        file == null
                                || file.isBlank()
                ) {
                    continue;
                }

                String normalizedFile =
                        normalizePath(
                                file
                        );

                if (
                        !normalizedFile.equals(
                                detectedNewFilePath
                        )
                                &&
                                !relatedFiles.contains(
                                        normalizedFile
                                )
                ) {

                    relatedFiles.add(
                            normalizedFile
                    );
                }
            }

            if (relatedFiles.size() > 8) {

                relatedFiles =
                        new ArrayList<>(
                                relatedFiles.subList(
                                        0,
                                        8
                                )
                        );
            }

            return new AutoFileSelectionResult(
                    detectedNewFilePath,
                    relatedFiles,
                    "New DTO file request detected with related existing project files."
            );
        }


        // =====================================================
        // FAST LOCAL EXACT FILE DETECTION
        // =====================================================

        String normalizedRequest =
                userRequest == null
                        ? ""
                        : userRequest.toLowerCase();


        for (String file : projectFiles) {

            String normalizedFile =
                    file.replace(
                            "\\",
                            "/"
                    );


            String fileName =
                    normalizedFile.contains("/")
                            ? normalizedFile.substring(
                            normalizedFile.lastIndexOf("/") + 1
                    )
                            : normalizedFile;


            if (
                    !fileName.isBlank()
                            &&
                            normalizedRequest.contains(
                                    fileName.toLowerCase()
                            )
            ) {

                System.out.println(
                        "CODE AGENT EXACT FILE MATCH = "
                                + file
                );


                List<String> relatedFiles =
                        new ArrayList<>();


                relatedFiles.add(
                        file
                );


                return new AutoFileSelectionResult(
                        file,
                        relatedFiles,
                        "Exact filename mentioned in user request."
                );
            }
        }


        /*
         * STEP 2
         * Deterministic candidate restriction
         */
        List<String> candidateFiles =
                selectRelevantFiles(
                        projectFiles,
                        userRequest
                );


        if (candidateFiles.isEmpty()) {

            throw new RuntimeException(
                    "No safe candidate files were found for this request."
            );
        }


        System.out.println(
                "CODE AGENT AUTHORIZED CANDIDATE FILES = "
                        + candidateFiles
        );


        String fileList =
                String.join(
                        "\n",
                        candidateFiles
                );


        String prompt = """

                You are AIForge Studio Code Agent.

                Your job is to determine which source files are most relevant
                to the user's coding request.

                USER REQUEST:

                %s


                AVAILABLE SAFE PROJECT FILES:

                %s


                Rules:
                - Select only files from AVAILABLE SAFE PROJECT FILES.
                - Never request .env, credentials, keys, passwords,
                  certificates, tokens or secret files.
                - Prefer the smallest useful set of related source files.
                - Include directly related frontend/backend/service/controller files.
                - Maximum 8 files.
                - Choose one PRIMARY TARGET FILE that is most likely to require editing.
                - Do not invent file paths.
                - Do not return markdown.
                - Return exactly this format:

                PRIMARY_FILE=<path>

                RELATED_FILES=<path1>|<path2>|<path3>

                REASON=<short reason>

                """.formatted(
                userRequest,
                fileList
        );


        String response =
                aiProviderManager.generateResponse(
                        List.of(
                                new Content(
                                        "user",
                                        List.of(
                                                new Part(prompt)
                                        )
                                )
                        ),
                        AITaskType.SIMPLE
                );

        AutoFileSelectionResult selection =
                parseAutoFileSelection(
                        response,
                        candidateFiles
                );

        if (
                selection.getPrimaryFile() == null
                        || selection.getPrimaryFile().isBlank()
        ) {

            String normalizedUserRequest =
                    userRequest == null
                            ? ""
                            : userRequest
                            .replace("\\", "/")
                            .toLowerCase(Locale.ROOT);

            for (String candidate : candidateFiles) {

                if (
                        candidate == null
                                || candidate.isBlank()
                ) {
                    continue;
                }

                String normalizedCandidate =
                        candidate
                                .replace("\\", "/")
                                .toLowerCase(Locale.ROOT);

                String candidateFileName =
                        normalizedCandidate.contains("/")
                                ? normalizedCandidate.substring(
                                normalizedCandidate.lastIndexOf("/") + 1
                        )
                                : normalizedCandidate;

                String candidateClassName =
                        candidateFileName.endsWith(".java")
                                ? candidateFileName.substring(
                                0,
                                candidateFileName.length() - 5
                        )
                                : candidateFileName;

                if (
                        normalizedUserRequest.contains(
                                candidateFileName
                        )
                                || normalizedUserRequest.contains(
                                candidateClassName
                        )
                ) {

                    System.out.println(
                            "CODE AGENT DETERMINISTIC FILE FALLBACK = "
                                    + candidate
                    );

                    return new AutoFileSelectionResult(
                            candidate,
                            List.of(candidate),
                            "Deterministic filename/class-name match used because AI file selection returned no primary file."
                    );
                }
            }
        }

        return selection;
    }

    private String detectRequestedNewFilePath(
            String userRequest,
            List<String> projectFiles
    ) {

        if (
                userRequest == null
                        || userRequest.isBlank()
        ) {

            return null;
        }

        String normalizedRequest =
                userRequest
                        .toLowerCase();

        boolean creationIntent =
                normalizedRequest.contains("create")
                        || normalizedRequest.contains("make")
                        || normalizedRequest.contains("add")
                        || normalizedRequest.contains("generate")
                        || normalizedRequest.contains("build")
                        || normalizedRequest.contains("new")
                        || normalizedRequest.contains("banao")
                        || normalizedRequest.contains("bana");

        if (!creationIntent) {
            return null;
        }

        Matcher dtoMatcher =
                Pattern.compile(
                                "\\b([A-Z][A-Za-z0-9_]*DTO)\\b"
                        )
                        .matcher(
                                userRequest
                        );

        if (!dtoMatcher.find()) {
            return null;
        }

        String className =
                dtoMatcher.group(1);

        String sourceBasePath =
                inferJavaSourceBasePath(
                        projectFiles
                );

        if (
                sourceBasePath == null
                        || sourceBasePath.isBlank()
        ) {

            return null;
        }

        String requestedPath =
                normalizePath(
                        sourceBasePath
                                + "/dto/"
                                + className
                                + ".java"
                );

        boolean alreadyExists =
                projectFiles.stream()
                        .anyMatch(
                                file ->
                                        normalizePath(
                                                file
                                        )
                                                .equals(
                                                        requestedPath
                                                )
                        );

        if (alreadyExists) {

            return null;
        }

        if (
                !isSafeNewFilePath(
                        requestedPath
                )
        ) {

            return null;
        }

        return requestedPath;
    }

    private String inferJavaSourceBasePath(
            List<String> projectFiles
    ) {

        for (String file : projectFiles) {

            String normalized =
                    normalizePath(
                            file
                    );

            /*
             * Prefer the existing service package root.
             *
             * Example:
             * src/main/java/com/yojit/studentmanagement/service/StudentService.java
             *
             * becomes:
             * src/main/java/com/yojit/studentmanagement
             */
            String serviceMarker =
                    "/service/";

            int serviceIndex =
                    normalized.indexOf(
                            serviceMarker
                    );

            if (serviceIndex > 0) {

                return normalized.substring(
                        0,
                        serviceIndex
                );
            }
        }

        /*
         * Fallback for projects where the source
         * package structure is not discoverable.
         */
        for (String file : projectFiles) {

            String normalized =
                    normalizePath(
                            file
                    );

            if (
                    normalized.startsWith(
                            "src/main/java/"
                    )
            ) {

                return "src/main/java";
            }
        }

        return null;
    }



    // =========================================================
    // AUTO DETECT + FIX
    // =========================================================

    public CodeEditResult autoFix(
            String projectPath,
            String userRequest
    ) {
        return autoFix(null, null, projectPath, userRequest);
    }

    public CodeEditResult autoFix(
            User user,
            Long projectId,
            String projectPath,
            String userRequest
    ) {

        /*
         * STEP 1
         * Detect relevant project files.
         *
         * Primary file = most likely file to change.
         * Related files = additional files that may need coordinated changes.
         */
        AutoFileSelectionResult selection =
                detectRelevantFiles(
                        projectPath,
                        userRequest
                );

        if (
                selection.getPrimaryFile() == null
                        || selection.getPrimaryFile().isBlank()
        ) {

            throw new RuntimeException(
                    "Code Agent could not determine which file should be edited."
            );
        }

        List<String> editableFiles =
                new ArrayList<>(
                        selection.getRelatedFiles()
                );

        /*
         * Primary file must always be editable.
         */
        if (
                !editableFiles.contains(
                        selection.getPrimaryFile()
                )
        ) {

            editableFiles.add(
                    0,
                    selection.getPrimaryFile()
            );
        }

        /*
         * Maximum number of files that the direct user-request
         * Code Agent may modify in one operation.
         */
        if (editableFiles.size() > 8) {

            editableFiles =
                    new ArrayList<>(
                            editableFiles.subList(
                                    0,
                                    8
                            )
                    );
        }

        /*
         * STEP 2
         * Read all safe related project files.
         */
        List<String> existingContextFiles =
                editableFiles.stream()
                        .filter(
                                filePath -> {
                                    Path root =
                                            Paths.get(
                                                            projectPath
                                                    )
                                                    .toAbsolutePath()
                                                    .normalize();

                                    Path target =
                                            root
                                                    .resolve(
                                                            filePath
                                                    )
                                                    .normalize();

                                    return target.startsWith(root)
                                            && Files.exists(
                                            target
                                    )
                                            && Files.isRegularFile(
                                            target
                                    );
                                }
                        )
                        .toList();

        String projectContext;

        if (existingContextFiles.isEmpty()) {

            projectContext =
                    "No existing project file content is available for the requested new file.";

        } else {

            projectContext =
                    projectFileService.readProjectFiles(
                            projectPath,
                            existingContextFiles
                    );
        }

        /*
         * STEP 3
         * Generate multi-file edit proposal.
         */
        String prompt = """

            You are AIForge Studio Code Agent.

            The user wants to modify an existing software project.

            USER REQUEST:

            %s


            EDITABLE FILES:

            %s


            SAFE PROJECT CONTEXT:

            %s


            IMPORTANT RULES:

            - Analyze the complete user request before editing.
            - Use the provided project context as the source of truth.
            - You may modify existing files from EDITABLE FILES when necessary.
            - You may create a new source file when the user explicitly requests a new file.
            - For a new file, use CREATE_FILE=<relative project path>.
            - CREATE_FILE is allowed only for a new safe source file required by the user request.
            - Never use EDIT_FILE for a file that is not listed in EDITABLE FILES.
            - CREATE_FILE may reference a new file path only when it passes the Code Agent new-file safety rules.
            - Maximum 6 files may be modified in one operation.
            - Do not modify unrelated files.
            - Prefer the smallest safe set of changes.
            - Preserve existing functionality unrelated to the request.
            - Preserve existing public APIs, method names, endpoint contracts,
              component interfaces and established project structure whenever possible.
            - Do not invent files, classes, methods, endpoints, dependencies,
              APIs or configuration.
            - Do not move business logic, repository operations, persistence,
              filtering, validation or database operations into the wrong layer
              when the project already has a corresponding layer.
            - For controller requests, delegate business operations to the
              existing service layer when that layer exists.
            - For service operations, prefer existing repository methods when
              they already provide the required operation.
            - If the user explicitly requests changes in multiple layers,
              evaluate every requested layer and modify every necessary layer.
            - Do not satisfy a multi-layer request by putting the entire
              implementation into only one layer.
            - Follow the actual call chain visible in the project.
            - Never introduce speculative code merely to satisfy the request.
            - Never expose, request, invent or insert API keys, passwords,
              tokens, credentials, private keys or secret values.
            - Preserve every [REDACTED] value exactly.
            - Do not remove working functionality unless the requested change
              requires it.
            - Return COMPLETE corrected content for every file you modify.
            - Do not return partial file content.
            - Do not return markdown.
            - Do not use ``` code fences.
            - Do not add explanation outside the required format.
            - Before finishing, verify that all modified files and their
              method-to-method call chain match the existing architecture.
            - Before finishing, verify that no requested layer was skipped.
            - Prefer NO EDIT over speculative edits.

                RETURN FORMAT:
              ROOT_CAUSE=<short reason>
              EDIT_FILE=<exact path from EDITABLE FILES>
              <<<CONTENT
              complete corrected file content
              CONTENT>>>
              CREATE_FILE=<new relative project path>
              <<<CONTENT
              complete new file content
              CONTENT>>>
              END

            RULES FOR RESPONSE FORMAT:

           - Return zero or more EDIT_FILE or CREATE_FILE blocks.
- Maximum 6 total file operations.
- EDIT_FILE must exactly match a path from EDITABLE FILES.
- CREATE_FILE must be a new relative project path.
- Never use CREATE_FILE to overwrite an existing file.
            ROOT_CAUSE=No code changes are required.
            END

            """.formatted(
                userRequest,
                editableFiles,
                projectContext
        );

        String response =
                aiProviderManager.generateResponse(
                        List.of(
                                new Content(
                                        "user",
                                        List.of(
                                                new Part(
                                                        prompt
                                                )
                                        )
                                )
                        ),
                        AITaskType.CODE_EDIT
                );

        System.out.println(
                "\n========== RAW MULTI-FILE AI RESPONSE ==========\n"
                        + response
                        + "\n========== END RAW MULTI-FILE AI RESPONSE ==========\n"
        );

        /*
         * STEP 4
         * Parse multi-file response.
         */
        List<MultiFileEditProposal> proposals =
                parseMultiFileEditResponse(
                        response,
                        editableFiles
                );

        /*
         * NO EDIT
         */
        if (proposals.isEmpty()) {

            return new CodeEditResult(
                    selection.getPrimaryFile(),
                    "No edit was required.",
                    null,
                    false
            );
        }

        /*
         * STEP 5
         * Validate every proposed file before modifying anything.
         */
        Map<String, String> originalContents = new HashMap<>();

        List<MultiFileEditProposal> normalizedProposals =
                new ArrayList<>();

        Path projectRoot =
                Paths.get(
                                projectPath
                        )
                        .toAbsolutePath()
                        .normalize();

        for (
                MultiFileEditProposal proposal
                : proposals
        ) {

            String filePath =
                    proposal.getFilePath();

            Path targetFile =
                    projectRoot
                            .resolve(
                                    filePath
                            )
                            .normalize();

            if (!targetFile.startsWith(projectRoot)) {

                throw new SecurityException(
                        "File path is outside project root: "
                                + filePath
                );
            }

            /*
             * IMPORTANT:
             *
             * AI kabhi-kabhi new file ke liye
             * CREATE_FILE ke bajay EDIT_FILE
             * return kar sakta hai.
             *
             * Agar target file exist nahi karti,
             * safe new-file path hone par usse
             * CREATE operation treat karo.
             */
            boolean createFile =
                    proposal.isCreateFile()
                            || !Files.exists(
                            targetFile
                    );

            MultiFileEditProposal normalizedProposal =
                    new MultiFileEditProposal(
                            filePath,
                            proposal.getCorrectedContent(),
                            createFile
                    );

            if (createFile) {

                String createSafetyIssue =
                        validateProposedNewFileSafety(
                                projectPath,
                                filePath,
                                proposal.getCorrectedContent()
                        );

                if (createSafetyIssue != null) {

                    return new CodeEditResult(
                            filePath,
                            createSafetyIssue,
                            null,
                            false
                    );
                }
                /*
                 * New file ka original content nahi hota.
                 */
                originalContents.put(
                        filePath,
                        ""
                );

            } else {
                String originalContent =
                        projectFileService.readProjectFile(projectPath, filePath);

                if (originalContent == null || originalContent.isBlank()) {
                    throw new RuntimeException(
                            "Could not read original content for " + filePath
                    );
                }

                originalContents.put(filePath, originalContent);

                String correctedContent =
                        preserveOriginalImports(
                                originalContent,
                                proposal.getCorrectedContent()
                        );

                proposal = new MultiFileEditProposal(
                        filePath,
                        correctedContent,
                        false
                );

                normalizedProposal = new MultiFileEditProposal(
                        filePath,
                        correctedContent,
                        false
                );

                String safetyIssue =
                        validateProposedEditSafety(
                                originalContent,
                                correctedContent,
                                filePath,
                                userRequest
                        );

                if ("NO_OP".equals(safetyIssue)) {
                    continue;
                }

                if (safetyIssue != null) {
                    System.out.println(
                            "CODE AGENT SAFETY CHECK FAILED = " + safetyIssue
                    );

                    return new CodeEditResult(
                            filePath,
                            safetyIssue,
                            null,
                            false
                    );
                }
            }

                normalizedProposals.add(normalizedProposal);
        }

        proposals =
                normalizedProposals;

        List<String> proposedFilePaths =
                proposals.stream()
                        .map(MultiFileEditProposal::getFilePath)
                        .toList();

        String fileScopeIssue =
                validateRequestedFileScope(
                        selection.getPrimaryFile(),
                        proposedFilePaths,
                        editableFiles,
                        userRequest
                );

        if (fileScopeIssue != null) {
            System.out.println(
                    "===================================="
            );
            System.out.println(
                    "CODE AGENT FILE SCOPE CHECK FAILED"
            );
            System.out.println(
                    fileScopeIssue
            );
            System.out.println(
                    "===================================="
            );

            return new CodeEditResult(
                    selection.getPrimaryFile(),
                    fileScopeIssue,
                    null,
                    false
            );
        }

        /*
         * STEP 6
         * Apply all edits with backup.
         *
         * If any later validation fails, every already-applied
         * file will be restored.
         */
        List<ProjectFileEditService.EditResult> appliedEdits =
                new ArrayList<>();

        boolean hasFrontendFiles = false;
        boolean hasBackendFiles = false;

        try {

            for (MultiFileEditProposal proposal : proposals) {

                String filePath = proposal.getFilePath();
                String originalContent = originalContents.get(filePath);

                String safetyIssue;

                if (proposal.isCreateFile()) {

                    safetyIssue = validateProposedNewFileSafety(
                            projectPath,
                            filePath,
                            proposal.getCorrectedContent()
                    );

                } else {

                    safetyIssue = validateProposedEditSafety(
                            originalContent,
                            proposal.getCorrectedContent(),
                            filePath,
                            userRequest
                    );
                }

                if ("NO_OP".equals(safetyIssue)) {
                    continue;
                }

                if (safetyIssue != null) {
                    throw new RuntimeException(safetyIssue);
                }

                ProjectFileEditService.EditResult editResult;

                if (proposal.isCreateFile()) {
                    if (user != null && projectId != null) {
                        editResult = projectFileEditService.createFile(
                                user,
                                projectId,
                                projectPath,
                                filePath,
                                proposal.getCorrectedContent()
                        );
                    } else {
                        editResult = projectFileEditService.createFile(
                                projectPath,
                                filePath,
                                proposal.getCorrectedContent()
                        );
                    }
                } else {
                    if (user != null && projectId != null) {
                        editResult = projectFileEditService.updateFile(
                                user,
                                projectId,
                                projectPath,
                                filePath,
                                proposal.getCorrectedContent()
                        );
                    } else {
                        editResult = projectFileEditService.updateFile(
                                projectPath,
                                filePath,
                                proposal.getCorrectedContent()
                        );
                    }
                }

                appliedEdits.add(editResult);

                if (isFrontendFile(filePath)) {
                    hasFrontendFiles = true;
                } else {
                    hasBackendFiles = true;
                }

                System.out.println(
                        "MULTI-FILE AI EDIT APPLIED = " + filePath
                );
            }

            if (appliedEdits.isEmpty()) {

                return new CodeEditResult(
                        selection.getPrimaryFile(),
                        "No edit was required.",
                        null,
                        false
                );
            }

            /*
             * STEP 7
             * Validate frontend files individually.
             */
            if (hasFrontendFiles) {

                for (
                        ProjectFileEditService.EditResult appliedEdit
                        : appliedEdits
                ) {

                    if (
                            !isFrontendFile(
                                    appliedEdit.getFilePath()
                            )
                    ) {
                        continue;
                    }

                    CodeValidationService.ValidationResult fileValidation =
                            codeValidationService.validateFrontendFile(
                                    projectPath,
                                    appliedEdit.getFilePath()
                            );

                    if (!fileValidation.isSuccess()) {

                        throw new RuntimeException(
                                "Frontend file validation failed for "
                                        + appliedEdit.getFilePath()
                                        + "\n\n"
                                        + fileValidation.getOutput()
                        );
                    }
                }

                /*
                 * Full frontend validation.
                 */
                CodeValidationService.ValidationResult frontendBuild =
                        codeValidationService.validateFrontend(
                                projectPath
                        );

                if (!frontendBuild.isSuccess()) {

                    throw new RuntimeException(
                            "Frontend build failed.\n\n"
                                    + frontendBuild.getOutput()
                    );
                }
            }

            /*
             * STEP 8
             * Backend / non-frontend validation.
             */
            if (hasBackendFiles) {

                ProjectBuildService.BuildResult buildResult =
                        projectBuildService.buildProject(
                                projectPath
                        );

                if (!buildResult.isSuccess()) {

                    throw new RuntimeException(
                            "Project build failed.\n\n"
                                    + buildResult.getOutput()
                    );
                }
            }

        } catch (Exception validationError) {

            /*
             * =====================================================
             * COMPLETE MULTI-FILE ROLLBACK
             * =====================================================
             */
            System.out.println(
                    "MULTI-FILE VALIDATION FAILED"
            );

            System.out.println(
                    validationError.getMessage()
            );

            for (
                    int i = appliedEdits.size() - 1;
                    i >= 0;
                    i--
            ) {

                ProjectFileEditService.EditResult appliedEdit =
                        appliedEdits.get(i);

                try {

                    if (appliedEdit.isCreatedFile()) {

                        if (user != null && projectId != null) {
                            projectFileEditService.deleteCreatedFile(
                                    user,
                                    projectId,
                                    projectPath,
                                    appliedEdit.getFilePath()
                            );
                        } else {
                            projectFileEditService.deleteCreatedFile(
                                    projectPath,
                                    appliedEdit.getFilePath()
                            );
                        }

                        System.out.println(
                                "MULTI-FILE CREATED FILE ROLLBACK SUCCESS = "
                                        + appliedEdit.getFilePath()
                        );

                    } else {

                        if (user != null && projectId != null) {
                            projectFileEditService.restoreBackup(
                                    user,
                                    projectId,
                                    projectPath,
                                    appliedEdit.getFilePath(),
                                    appliedEdit.getBackupId(),
                                    appliedEdit.getAppliedContentHash()
                            );
                        } else {
                            projectFileEditService.restoreBackup(
                                    projectPath,
                                    appliedEdit.getFilePath(),
                                    appliedEdit.getBackupId()
                            );
                        }

                        System.out.println(
                                "MULTI-FILE ROLLBACK SUCCESS = "
                                        + appliedEdit.getFilePath()
                        );
                    }

                    System.out.println(
                            "MULTI-FILE ROLLBACK SUCCESS = "
                                    + appliedEdit.getFilePath()
                    );

                } catch (Exception rollbackError) {

                    System.out.println(
                            "MULTI-FILE ROLLBACK FAILED = "
                                    + appliedEdit.getFilePath()
                                    + " | "
                                    + rollbackError.getMessage()
                    );
                }
            }

            return new CodeEditResult(
                    selection.getPrimaryFile(),
                    "Multi-file edit failed validation. All applied changes were rolled back.\n\n"
                            + validationError.getMessage(),
                    null,
                    false
            );
        }

        /*
         * STEP 9
         * Successful coordinated edit.
         */
        List<String> changedFiles =
                new ArrayList<>();

        for (
                ProjectFileEditService.EditResult appliedEdit
                : appliedEdits
        ) {

            changedFiles.add(
                    appliedEdit.getFilePath()
            );
        }

        String backupId =
                appliedEdits.get(0).getBackupId();

        return new CodeEditResult(
                selection.getPrimaryFile(),
                "Multi-file edit applied successfully and project validation passed. Files changed: "
                        + changedFiles,
                backupId,
                true,
                changedFiles
        );
    }


    // =========================================================
    // AUTO FIX SPECIFIC FILE WITH RELATED CONTEXT
    // =========================================================

    public CodeEditResult autoFixFile(
            String projectPath,
            String relativeFilePath,
            String userRequest,
            List<String> relatedFiles
    ) {
        return autoFixFile(null, null, projectPath, relativeFilePath, userRequest, relatedFiles);
    }

    public CodeEditResult autoFixFile(
            User user,
            Long projectId,
            String projectPath,
            String relativeFilePath,
            String userRequest,
            List<String> relatedFiles
    ) {

        /*
         * STEP 1
         * Primary file
         */
        String primaryContent =
                projectFileService.readProjectFile(
                        projectPath,
                        relativeFilePath
                );


        /*
         * STEP 2
         * Related safe context
         */
        String relatedContext =
                projectFileService.readProjectFiles(
                        projectPath,
                        relatedFiles
                );


        /*
         * STEP 3
         * Ask AI
         */
        String prompt = """

                You are AIForge Studio Code Agent.

                The diagnostic system has already identified
                the file that most likely needs fixing.

                USER REQUEST:

                %s


                PRIMARY FILE:

                %s


                PRIMARY FILE CONTENT:

                %s


                RELATED SAFE PROJECT FILES:

                %s


                IMPORTANT RULES:

                - Fix the root cause of the supplied compiler/syntax errors.
                - Edit ONLY the PRIMARY FILE in this operation.
                - Use related files only for understanding dependencies.
                - Return the COMPLETE corrected content of the PRIMARY FILE.
                - Preserve unrelated functionality.
                - Do not invent APIs, methods, imports or dependencies unless necessary.
                - Never expose, request or insert API keys, passwords,
                  tokens, credentials or private secrets.
                - Keep [REDACTED] values redacted.
                - Do not return markdown.
                - Do not use ``` code fences.
                - Do not explain the fix.
                - Output ONLY valid complete source code.

                """.formatted(
                userRequest,
                relativeFilePath,
                primaryContent,
                relatedContext
        );


        String correctedContent =
                aiProviderManager.generateResponse(
                        List.of(
                                new Content(
                                        "user",
                                        List.of(
                                                new Part(
                                                        prompt
                                                )
                                        )
                                )
                        ),
                        AITaskType.CODE_EDIT
                );


        correctedContent =
                cleanGeneratedCode(
                        correctedContent
                );


        /*
         * =====================================================
         * CENTRAL SAFETY VALIDATION
         * =====================================================
         */
        String safetyIssue =
                validateProposedEditSafety(
                        primaryContent,
                        correctedContent,
                        relativeFilePath,
                        userRequest
                );


        /*
         * =====================================================
         * OLLAMA -> GEMINI FALLBACK
         * =====================================================
         */
        if (
                safetyIssue != null
                        && !"NO_OP".equals(safetyIssue)
        ) {

            System.out.println(
                    "OLLAMA AUTO-FIX FILE FAILED SAFETY CHECK"
            );

            System.out.println(
                    "SAFETY REASON = "
                            + safetyIssue
            );

            System.out.println(
                    "SWITCHING AUTO-FIX FILE GENERATION TO GEMINI..."
            );

            try {

                correctedContent =
                        generateGeminiForCodeEdit(
                                prompt
                        );


                /*
                 * GEMINI OUTPUT -> SAME CENTRAL SAFETY GATE
                 */
                String geminiSafetyIssue =
                        validateProposedEditSafety(
                                primaryContent,
                                correctedContent,
                                relativeFilePath,
                                userRequest
                        );


                if (geminiSafetyIssue != null) {

                    System.out.println(
                            "GEMINI AUTO-FIX FILE ALSO FAILED SAFETY CHECK"
                    );


                    if (
                            "NO_OP".equals(
                                    geminiSafetyIssue
                            )
                    ) {

                        return new CodeEditResult(
                                relativeFilePath,
                                "No edit was required. Gemini returned the existing file content unchanged.",
                                null
                        );
                    }


                    return new CodeEditResult(
                            relativeFilePath,
                            "Ollama auto-fix was blocked and Gemini fallback was also blocked.\n\n"
                                    + "Ollama safety result:\n"
                                    + safetyIssue
                                    + "\n\nGemini safety result:\n"
                                    + geminiSafetyIssue,
                            null
                    );
                }

                /*
                 * Gemini passed safety.
                 * correctedContent already contains Gemini result.
                 */

                System.out.println(
                        "GEMINI AUTO-FIX FILE PASSED SAFETY CHECK"
                );

            } catch (Exception e) {

                return new CodeEditResult(
                        relativeFilePath,
                        "Ollama auto-fix was blocked and Gemini fallback failed.\n\n"
                                + "Ollama safety result:\n"
                                + safetyIssue
                                + "\n\nGemini fallback error:\n"
                                + e.getMessage(),
                        null
                );
            }
        }


        /*
         * =====================================================
         * NO-OP
         * =====================================================
         */
        if ("NO_OP".equals(safetyIssue)) {

            return new CodeEditResult(
                    relativeFilePath,
                    "No edit was required. The AI returned the existing file content unchanged.",
                    null
            );
        }


        /*
         * =====================================================
         * FINAL SAFETY FAILURE
         * =====================================================
         */
        if (safetyIssue != null) {

            return new CodeEditResult(
                    relativeFilePath,
                    safetyIssue,
                    null
            );
        }


        /*
         * =====================================================
         * STEP 4
         * Backup + write
         * =====================================================
         */
        ProjectFileEditService.EditResult editResult;
        if (user != null && projectId != null) {
            editResult = projectFileEditService.updateFile(
                    user,
                    projectId,
                    projectPath,
                    relativeFilePath,
                    correctedContent
            );
        } else {
            editResult = projectFileEditService.updateFile(
                    projectPath,
                    relativeFilePath,
                    correctedContent
            );
        }


        boolean frontendFile =
                isFrontendFile(
                        relativeFilePath
                );
        /*
         * STEP 5
         * Frontend validation
         */
        if (frontendFile) {

            CodeValidationService.ValidationResult fileValidation =
                    codeValidationService.validateFrontendFile(
                            projectPath,
                            relativeFilePath
                    );


            if (!fileValidation.isSuccess()) {

                String rollbackFailure = performAutoRollback(
                        user,
                        projectId,
                        projectPath,
                        relativeFilePath,
                        editResult.getBackupId(),
                        editResult.getAppliedContentHash()
                );

                if (rollbackFailure != null) {
                    return new CodeEditResult(
                            editResult.getFilePath(),
                            "Fix failed syntax validation and automated rollback FAILED: " + rollbackFailure
                                    + "\n\n" + fileValidation.getOutput(),
                            editResult.getBackupId()
                    );
                }

                return new CodeEditResult(
                        editResult.getFilePath(),
                        "Fix failed syntax validation, so the original file was restored.\n\n"
                                + fileValidation.getOutput(),
                        editResult.getBackupId()
                );
            }


            CodeValidationService.ValidationResult buildValidation =
                    codeValidationService.validateFrontend(
                            projectPath
                    );


            if (!buildValidation.isSuccess()) {

                String rollbackFailure = performAutoRollback(
                        user,
                        projectId,
                        projectPath,
                        relativeFilePath,
                        editResult.getBackupId(),
                        editResult.getAppliedContentHash()
                );

                if (rollbackFailure != null) {
                    return new CodeEditResult(
                            editResult.getFilePath(),
                            "Fix failed frontend build and automated rollback FAILED: " + rollbackFailure
                                    + "\n\n" + buildValidation.getOutput(),
                            editResult.getBackupId()
                    );
                }

                return new CodeEditResult(
                        editResult.getFilePath(),
                        "Fix failed frontend build, so the original file was restored.\n\n"
                                + buildValidation.getOutput(),
                        editResult.getBackupId()
                );
            }
        }


        /*
         * STEP 5B
         * Non-frontend validation
         */
        if (!frontendFile) {

            System.out.println(
                    "VALIDATING NON-FRONTEND AUTO FIX FILE = "
                            + relativeFilePath
            );


            ProjectBuildService.BuildResult buildResult =
                    projectBuildService.buildProject(
                            projectPath
                    );


            if (!buildResult.isSuccess()) {

                System.out.println(
                        "NON-FRONTEND AUTO FIX FILE VALIDATION FAILED"
                );


                String rollbackFailure = performAutoRollback(
                        user,
                        projectId,
                        projectPath,
                        relativeFilePath,
                        editResult.getBackupId(),
                        editResult.getAppliedContentHash()
                );


                System.out.println(
                        "AUTO ROLLBACK COMPLETED = "
                                + relativeFilePath
                );

                if (rollbackFailure != null) {
                    return new CodeEditResult(
                            editResult.getFilePath(),
                            "Fix failed project build and automated rollback FAILED: " + rollbackFailure
                                    + "\n\n" + buildResult.getOutput(),
                            editResult.getBackupId()
                    );
                }

                return new CodeEditResult(
                        editResult.getFilePath(),
                        "Fix failed project build, so the original file was restored.\n\n"
                                + buildResult.getOutput(),
                        editResult.getBackupId()
                );
            }


            System.out.println(
                    "NON-FRONTEND AUTO FIX FILE VALIDATION PASSED"
            );
        }


        return new CodeEditResult(
                editResult.getFilePath(),
                "File fixed successfully.",
                editResult.getBackupId(),
                true,
                List.of(editResult.getFilePath()),
                editResult.getAppliedContentHash()
        );
    }


    // =========================================================
    // GEMINI CODE EDIT FALLBACK
    // =========================================================

    private String generateGeminiForCodeEdit(
            String prompt
    ) {

        System.out.println(
                "===================================="
        );

        System.out.println(
                "AI PROVIDER -> GEMINI CODE FALLBACK"
        );

        System.out.println(
                "===================================="
        );


        String response =
                aiProviderManager.generateGeminiResponse(
                        List.of(
                                new Content(
                                        "user",
                                        List.of(
                                                new Part(
                                                        prompt
                                                )
                                        )
                                )
                        )
                );


        String cleanedResponse =
                cleanGeneratedCode(
                        response
                );


        if (
                cleanedResponse == null
                        || cleanedResponse.isBlank()
        ) {

            throw new RuntimeException(
                    "Gemini returned empty corrected code."
            );
        }


        System.out.println(
                "GEMINI CODE FALLBACK RESPONSE RECEIVED"
        );


        return cleanedResponse;
    }


    // =========================================================
    // SINGLE FILE EDIT PROMPT
    // =========================================================

    private String buildSingleFileEditPrompt(
            String relativeFilePath,
            String userRequest,
            String currentContent
    ) {

        return """

                You are AIForge Studio Code Agent.

                The user wants you to fix or modify ONE source file.

                USER REQUEST:

                %s


                TARGET FILE:

                %s


                CURRENT SAFE FILE CONTENT:

                %s


                IMPORTANT RULES:

                - Return the COMPLETE corrected content of the target file.
                - Preserve all existing functionality that is unrelated to the requested change.
                - Fix only what is required.
                - Do not remove imports, methods, components or logic unless necessary.
                - Never insert API keys, passwords, tokens, private keys or credentials.
                - Any [REDACTED] value must remain [REDACTED].
                - Do not add markdown explanation.
                - Do not use ``` code fences.
                - Do not write text before or after the source code.
                - Output ONLY the complete corrected file content.

                """.formatted(
                userRequest,
                relativeFilePath,
                currentContent
        );
    }


    // =========================================================
    // SIMPLE FILE SELECTION
    // =========================================================

    private List<String> selectRelevantFiles(
            List<String> projectFiles,
            String userRequest
    ) {

        List<String> selected =
                new ArrayList<>();

        String request =
                userRequest == null
                        ? ""
                        : userRequest.toLowerCase();

        /*
         * =====================================================
         * 1. Exact filename priority
         * =====================================================
         */
        for (String file : projectFiles) {

            String normalizedFile =
                    file.replace(
                            "\\",
                            "/"
                    );

            String fileLower =
                    normalizedFile.toLowerCase();

            String fileName =
                    fileLower.contains("/")
                            ? fileLower.substring(
                            fileLower.lastIndexOf("/")
                                    + 1
                    )
                            : fileLower;

            if (
                    !fileName.isBlank()
                            && request.contains(
                            fileName
                    )
            ) {

                addIfRoom(
                        selected,
                        file
                );
            }
        }


        /*
         * =====================================================
         * 2. Controller priority
         * =====================================================
         */
        if (
                request.contains("controller")
                        || request.contains("endpoint")
                        || request.contains("route")
                        || request.contains("api")
        ) {

            for (String file : projectFiles) {

                String lower =
                        file.replace(
                                "\\",
                                "/"
                        ).toLowerCase();

                if (
                        lower.contains("/controller/")
                                || lower.endsWith("controller.java")
                                || lower.contains("controller")
                ) {

                    addIfRoom(
                            selected,
                            file
                    );
                }
            }
        }


        /*
         * =====================================================
         * 3. Service priority
         * =====================================================
         */
        if (
                request.contains("service")
                        || request.contains("business logic")
                        || request.contains("method")
        ) {

            for (String file : projectFiles) {

                String lower =
                        file.replace(
                                "\\",
                                "/"
                        ).toLowerCase();

                if (
                        lower.contains("/service/")
                                || lower.endsWith("service.java")
                                || lower.contains("service")
                ) {

                    addIfRoom(
                            selected,
                            file
                    );
                }
            }
        }


        /*
         * =====================================================
         * 4. Repository priority
         * =====================================================
         */
        if (
                request.contains("repository")
                        || request.contains("database")
                        || request.contains("query")
        ) {

            for (String file : projectFiles) {

                String lower =
                        file.replace(
                                "\\",
                                "/"
                        ).toLowerCase();

                if (
                        lower.contains("/repository/")
                                || lower.endsWith("repository.java")
                                || lower.contains("repository")
                ) {

                    addIfRoom(
                            selected,
                            file
                    );
                }
            }
        }


        /*
         * =====================================================
         * 5. DTO priority
         * =====================================================
         */
        if (
                request.contains("dto")
                        || request.contains("data transfer object")
        ) {

            for (String file : projectFiles) {

                String lower =
                        file.replace(
                                "\\",
                                "/"
                        ).toLowerCase();

                if (
                        lower.contains("/dto/")
                                || lower.endsWith("dto.java")
                                || lower.contains("dto")
                ) {

                    addIfRoom(
                            selected,
                            file
                    );
                }
            }
        }


        /*
         * =====================================================
         * 6. Entity / model priority
         * =====================================================
         */
        if (
                request.contains("entity")
                        || request.contains("model")
                        || request.contains("student")
        ) {

            for (String file : projectFiles) {

                String lower =
                        file.replace(
                                "\\",
                                "/"
                        ).toLowerCase();

                if (
                        lower.contains("/entity/")
                                || lower.contains("/model/")
                                || lower.endsWith("entity.java")
                ) {

                    addIfRoom(
                            selected,
                            file
                    );
                }
            }
        }


        /*
         * =====================================================
         * 7. Backend fallback
         * =====================================================
         */
        if (
                request.contains("backend")
                        || request.contains("spring")
                        || request.contains("java")
                        || request.contains("api")
                        || request.contains("controller")
                        || request.contains("service")
                        || request.contains("repository")
                        || request.contains("database")
                        || request.contains("error")
                        || request.contains("dto")
        ) {

            for (String file : projectFiles) {

                String lower =
                        file.toLowerCase();

                if (
                        lower.endsWith(".java")
                                || lower.endsWith(".properties")
                                || lower.endsWith(".yml")
                                || lower.endsWith(".yaml")
                ) {

                    addIfRoom(
                            selected,
                            file
                    );
                }
            }
        }


        /*
         * =====================================================
         * 8. Frontend
         * =====================================================
         */
        if (
                request.contains("frontend")
                        || request.contains("react")
                        || request.contains("jsx")
                        || request.contains("javascript")
                        || request.contains("vite")
                        || request.contains("ui")
                        || request.contains("button")
                        || request.contains("component")
        ) {

            for (String file : projectFiles) {

                String lower =
                        file.toLowerCase();

                if (
                        lower.endsWith(".js")
                                || lower.endsWith(".jsx")
                                || lower.endsWith(".ts")
                                || lower.endsWith(".tsx")
                                || lower.endsWith(".css")
                ) {

                    addIfRoom(
                            selected,
                            file
                    );
                }
            }
        }


        /*
         * =====================================================
         * 9. Final fallback
         * =====================================================
         */
        if (selected.isEmpty()) {

            for (String file : projectFiles) {

                addIfRoom(
                        selected,
                        file
                );

                if (
                        selected.size() >= 15
                ) {
                    break;
                }
            }
        }


        /*
         * =====================================================
         * Hard limit
         * =====================================================
         */
        if (selected.size() > 20) {

            return new ArrayList<>(
                    selected.subList(
                            0,
                            20
                    )
            );
        }

        return selected;
    }


    private void addIfRoom(
            List<String> selected,
            String file
    ) {

        if (selected.size() >= 20) {
            return;
        }


        if (!selected.contains(file)) {

            selected.add(
                    file
            );
        }
    }


    // =========================================================
    // FRONTEND FILE DETECTION
    // =========================================================

    private boolean isFrontendFile(
            String relativeFilePath
    ) {

        if (
                relativeFilePath == null
                        || relativeFilePath.isBlank()
        ) {
            return false;
        }


        String normalized =
                relativeFilePath
                        .replace(
                                "\\",
                                "/"
                        )
                        .toLowerCase();


        return normalized.startsWith("frontend/")
                && (
                normalized.endsWith(".js")
                        || normalized.endsWith(".jsx")
                        || normalized.endsWith(".ts")
                        || normalized.endsWith(".tsx")
                        || normalized.endsWith(".css")
        );
    }

    private String validateRequestedFileScope(
            String primaryFile,
            List<String> proposedFilePaths,
            List<String> editableFiles,
            String userRequest
    ) {
        if (proposedFilePaths == null || proposedFilePaths.isEmpty()) {
            return null;
        }

        Set<String> proposedFiles = new LinkedHashSet<>();

        for (String filePath : proposedFilePaths) {
            if (filePath != null && !filePath.isBlank()) {
                proposedFiles.add(normalizePath(filePath));
            }
        }

        if (proposedFiles.isEmpty()) {
            return null;
        }

        Set<String> explicitlyMentionedFiles =
                findExplicitlyMentionedFiles(
                        userRequest,
                        editableFiles
                );

        Set<String> requestedLayers =
                extractRequestedFileLayers(userRequest);

        boolean explicitMultiFileRequest =
                explicitlyMentionedFiles.size() > 1
                        || hasExplicitMultiFileIntent(userRequest)
                        || (
                        !explicitlyMentionedFiles.isEmpty()
                                && !requestedLayers.isEmpty()
                );

        Set<String> allowedFiles = new LinkedHashSet<>();

        if (!explicitlyMentionedFiles.isEmpty()) {
            allowedFiles.addAll(explicitlyMentionedFiles);
        }

        String normalizedPrimary = normalizePath(primaryFile);

        if (!explicitMultiFileRequest && !normalizedPrimary.isBlank()) {
            allowedFiles.add(normalizedPrimary);
        }

        if (explicitMultiFileRequest) {
            String primaryFamily =
                    extractFileScopeFamily(normalizedPrimary);

            for (String editableFile : editableFiles) {
                if (editableFile == null || editableFile.isBlank()) {
                    continue;
                }

                String normalizedEditable =
                        normalizePath(editableFile);

                if (normalizedEditable.isBlank()) {
                    continue;
                }

                if (!primaryFamily.isBlank()) {
                    String editableFamily =
                            extractFileScopeFamily(normalizedEditable);

                    if (!primaryFamily.equals(editableFamily)) {
                        continue;
                    }
                } else if (!explicitlyMentionedFiles.contains(normalizedEditable)) {
                    continue;
                }

                if (
                        requestedLayers.isEmpty()
                                || fileMatchesRequestedLayer(
                                normalizedEditable,
                                requestedLayers
                        )
                ) {
                    allowedFiles.add(normalizedEditable);
                }
            }
        }

        for (String proposedFile : proposedFiles) {
            if (!allowedFiles.contains(proposedFile)) {
                return "Edit was blocked because the Code Agent attempted to modify a file outside the user's requested scope. "
                        + "Primary file: " + normalizedPrimary
                        + " | Proposed file: " + proposedFile
                        + " | Allowed files: " + allowedFiles;
            }
        }

        return null;
    }

    private Set<String> findExplicitlyMentionedFiles(
            String userRequest,
            List<String> editableFiles
    ) {
        Set<String> mentionedFiles = new LinkedHashSet<>();

        if (
                userRequest == null
                        || userRequest.isBlank()
                        || editableFiles == null
                        || editableFiles.isEmpty()
        ) {
            return mentionedFiles;
        }

        String request =
                userRequest
                        .replace("\\", "/")
                        .toLowerCase(Locale.ROOT);

        for (String editableFile : editableFiles) {
            if (editableFile == null || editableFile.isBlank()) {
                continue;
            }

            String normalizedFile =
                    normalizePath(editableFile);

            String lowerFile =
                    normalizedFile.toLowerCase(Locale.ROOT);

            String fileName =
                    Paths.get(normalizedFile)
                            .getFileName()
                            .toString()
                            .toLowerCase(Locale.ROOT);

            String fileStem = fileName;

            int dotIndex = fileStem.lastIndexOf('.');
            if (dotIndex > 0) {
                fileStem = fileStem.substring(0, dotIndex);
            }

            if (
                    request.contains(lowerFile)
                            || request.contains(fileName)
                            || (
                            !fileStem.isBlank()
                                    && request.contains(fileStem)
                    )
            ) {
                mentionedFiles.add(normalizedFile);
            }
        }

        return mentionedFiles;
    }

    private Set<String> extractRequestedFileLayers(String userRequest) {
        Set<String> layers = new LinkedHashSet<>();

        if (userRequest == null || userRequest.isBlank()) {
            return layers;
        }

        String request =
                userRequest.toLowerCase(Locale.ROOT);

        if (
                request.contains("controller")
                        || request.contains("controllers")
        ) {
            layers.add("controller");
        }

        if (
                request.contains("service")
                        || request.contains("services")
                        || request.contains("business logic")
        ) {
            layers.add("service");
        }

        if (
                request.contains("repository")
                        || request.contains("repositories")
                        || request.contains("dao")
        ) {
            layers.add("repository");
        }

        if (
                request.contains("dto")
                        || request.contains("data transfer object")
        ) {
            layers.add("dto");
        }

        if (
                request.contains("entity")
                        || request.contains("entities")
                        || request.contains("model")
                        || request.contains("models")
        ) {
            layers.add("entity");
        }

        if (
                request.contains("component")
                        || request.contains("components")
        ) {
            layers.add("component");
        }

        if (
                request.contains("frontend")
                        || request.contains("react")
        ) {
            layers.add("frontend");
        }

        return layers;
    }

    private boolean hasExplicitMultiFileIntent(String userRequest) {
        if (userRequest == null || userRequest.isBlank()) {
            return false;
        }

        String request =
                userRequest.toLowerCase(Locale.ROOT);

        String[] multiFilePatterns = {
                "multiple files",
                "multiple file",
                "more than one file",
                "two files",
                "both files",
                "related files",
                "other files",
                "and update the service",
                "and update service",
                "and update the controller",
                "and update controller",
                "and update the repository",
                "and update repository",
                "controller and service",
                "service and controller",
                "service and repository",
                "repository and service",
                "controller and repository",
                "repository and controller",
                "dto and controller",
                "controller and dto",
                "entity and repository",
                "repository and entity"
        };

        for (String pattern : multiFilePatterns) {
            if (request.contains(pattern)) {
                return true;
            }
        }

        return false;
    }

    private String extractFileScopeFamily(String filePath) {
        if (filePath == null || filePath.isBlank()) {
            return "";
        }

        String fileName =
                Paths.get(normalizePath(filePath))
                        .getFileName()
                        .toString();

        int dotIndex = fileName.lastIndexOf('.');
        if (dotIndex > 0) {
            fileName = fileName.substring(0, dotIndex);
        }

        String normalized =
                fileName.toLowerCase(Locale.ROOT);

        String[] suffixes = {
                "controller",
                "serviceimpl",
                "service",
                "repository",
                "repo",
                "dto",
                "entity",
                "model",
                "component",
                "mapper",
                "handler",
                "configuration",
                "config",
                "impl"
        };

        boolean changed;

        do {
            changed = false;

            for (String suffix : suffixes) {
                if (
                        normalized.endsWith(suffix)
                                && normalized.length() > suffix.length()
                ) {
                    normalized =
                            normalized.substring(
                                    0,
                                    normalized.length() - suffix.length()
                            );

                    changed = true;
                    break;
                }
            }
        } while (changed);

        return normalized.trim();
    }

    private boolean fileMatchesRequestedLayer(
            String filePath,
            Set<String> requestedLayers
    ) {
        if (
                filePath == null
                        || filePath.isBlank()
                        || requestedLayers == null
                        || requestedLayers.isEmpty()
        ) {
            return true;
        }

        String normalized =
                normalizePath(filePath)
                        .toLowerCase(Locale.ROOT);

        String fileName =
                Paths.get(normalized)
                        .getFileName()
                        .toString();

        for (String layer : requestedLayers) {
            switch (layer) {
                case "controller" -> {
                    if (
                            normalized.contains("/controller/")
                                    || fileName.endsWith("controller.java")
                                    || fileName.endsWith("controller.jsx")
                                    || fileName.endsWith("controller.js")
                    ) {
                        return true;
                    }
                }

                case "service" -> {
                    if (
                            normalized.contains("/service/")
                                    || fileName.endsWith("service.java")
                                    || fileName.endsWith("serviceimpl.java")
                    ) {
                        return true;
                    }
                }

                case "repository" -> {
                    if (
                            normalized.contains("/repository/")
                                    || normalized.contains("/repo/")
                                    || fileName.endsWith("repository.java")
                                    || fileName.endsWith("repo.java")
                    ) {
                        return true;
                    }
                }

                case "dto" -> {
                    if (
                            normalized.contains("/dto/")
                                    || fileName.endsWith("dto.java")
                    ) {
                        return true;
                    }
                }

                case "entity" -> {
                    if (
                            normalized.contains("/entity/")
                                    || normalized.contains("/model/")
                                    || fileName.endsWith("entity.java")
                                    || fileName.endsWith("model.java")
                    ) {
                        return true;
                    }
                }

                case "component" -> {
                    if (
                            normalized.contains("/component/")
                                    || fileName.endsWith("component.jsx")
                                    || fileName.endsWith("component.js")
                                    || fileName.endsWith("component.tsx")
                                    || fileName.endsWith("component.ts")
                    ) {
                        return true;
                    }
                }

                case "frontend" -> {
                    if (
                            normalized.startsWith("frontend/")
                                    || normalized.endsWith(".js")
                                    || normalized.endsWith(".jsx")
                                    || normalized.endsWith(".ts")
                                    || normalized.endsWith(".tsx")
                                    || normalized.endsWith(".css")
                    ) {
                        return true;
                    }
                }
            }
        }

        return false;
    }

    private String validateUnrequestedJavaMethodRenames(
            String originalContent,
            String correctedContent,
            String filePath,
            String userRequest
    ) {
        if (
                filePath == null
                        || !filePath.toLowerCase().endsWith(".java")
        ) {
            return null;
        }

        Set<String> originalMethods =
                extractJavaDeclarationNames(originalContent);

        Set<String> correctedMethods =
                extractJavaDeclarationNames(correctedContent);

        Set<String> removedNames =
                new HashSet<>(originalMethods);

        removedNames.removeAll(correctedMethods);

        Set<String> addedNames =
                new HashSet<>(correctedMethods);

        addedNames.removeAll(originalMethods);

        /*
         * No method rename detected.
         */
        if (
                removedNames.isEmpty()
                        || addedNames.isEmpty()
        ) {
            return null;
        }

        String normalizedRequest =
                userRequest == null
                        ? ""
                        : userRequest.toLowerCase(Locale.ROOT);

        boolean explicitRenameRequest =
                containsRenameVerb(normalizedRequest)
                        && (
                        containsAnyRequestedMethodName(
                                normalizedRequest,
                                removedNames
                        )
                                || containsAnyRequestedMethodName(
                                normalizedRequest,
                                addedNames
                        )
                );

        if (explicitRenameRequest) {
            return null;
        }

        return "Edit was blocked because an existing Java method name "
                + "was changed without an explicit method-rename request. "
                + "Existing method(s): "
                + removedNames
                + " | New method name(s): "
                + addedNames;
    }

    private String validateUnrequestedJavaMethodCallRenames(
            String originalContent,
            String correctedContent,
            String filePath,
            String userRequest
    ) {
        if (filePath == null || !filePath.toLowerCase(Locale.ROOT).endsWith(".java")) {
            return null;
        }

        Set<String> originalCalls = extractJavaMethodInvocationNames(originalContent);
        Set<String> correctedCalls = extractJavaMethodInvocationNames(correctedContent);

        Set<String> removedNames = new HashSet<>(originalCalls);
        removedNames.removeAll(correctedCalls);

        Set<String> addedNames = new HashSet<>(correctedCalls);
        addedNames.removeAll(originalCalls);

        if (removedNames.isEmpty() || addedNames.isEmpty()) {
            return null;
        }

        String normalizedRequest =
                userRequest == null
                        ? ""
                        : userRequest.toLowerCase(Locale.ROOT);

        boolean explicitRenameRequest =
                containsRenameVerb(normalizedRequest)
                        && (
                        containsAnyRequestedMethodName(
                                normalizedRequest,
                                removedNames
                        )
                                || containsAnyRequestedMethodName(
                                normalizedRequest,
                                addedNames
                        )
                );

        if (explicitRenameRequest) {
            return null;
        }

        return "Edit was blocked because an existing Java method call was changed without an explicit method-rename request. "
                + "Existing call(s): " + removedNames
                + " | New call name(s): " + addedNames;
    }

    private String validateUnrequestedSpringApiContractChanges(
            String originalContent,
            String correctedContent,
            String filePath,
            String userRequest
    ) {
        if (
                filePath == null
                        || !filePath
                        .toLowerCase(Locale.ROOT)
                        .endsWith(".java")
        ) {
            return null;
        }

        List<String> originalContract =
                extractSpringApiContractSignatures(
                        originalContent
                );

        List<String> correctedContract =
                extractSpringApiContractSignatures(
                        correctedContent
                );

        List<String> normalizedOriginal =
                new ArrayList<>(
                        originalContract
                );

        List<String> normalizedCorrected =
                new ArrayList<>(
                        correctedContract
                );

        normalizedOriginal.sort(String::compareTo);
        normalizedCorrected.sort(String::compareTo);

        if (
                normalizedOriginal.equals(
                        normalizedCorrected
                )
        ) {
            return null;
        }

        if (
                isExplicitSpringApiContractChangeRequest(
                        userRequest
                )
        ) {
            return null;
        }

        return "Edit was blocked because the Spring API contract changed "
                + "without an explicit API/endpoint/mapping change request. "
                + "Original contract: "
                + normalizedOriginal
                + " | Corrected contract: "
                + normalizedCorrected;
    }


    private List<String> extractSpringApiContractSignatures(
            String content
    ) {
        List<String> signatures =
                new ArrayList<>();

        if (
                content == null
                        || content.isBlank()
        ) {
            return signatures;
        }

        Pattern annotationPattern =
                Pattern.compile(
                        "@\\s*"
                                + "(RequestMapping"
                                + "|GetMapping"
                                + "|PostMapping"
                                + "|PutMapping"
                                + "|PatchMapping"
                                + "|DeleteMapping"
                                + "|PathVariable"
                                + "|RequestParam"
                                + "|RequestHeader"
                                + "|CookieValue"
                                + "|RequestBody)"
                                + "\\s*(\\([^)]*\\))?",
                        Pattern.CASE_INSENSITIVE
                                | Pattern.DOTALL
                );

        Matcher matcher =
                annotationPattern.matcher(
                        content
                );

        while (matcher.find()) {
            String annotation =
                    matcher.group();

            if (
                    annotation == null
                            || annotation.isBlank()
            ) {
                continue;
            }

            String normalized =
                    annotation
                            .replaceAll(
                                    "\\s+",
                                    " "
                            )
                            .trim()
                            .toLowerCase(
                                    Locale.ROOT
                            );

            signatures.add(
                    normalized
            );
        }

        return signatures;
    }


    private boolean isExplicitSpringApiContractChangeRequest(
            String userRequest
    ) {
        if (
                userRequest == null
                        || userRequest.isBlank()
        ) {
            return false;
        }

        String request =
                userRequest
                        .toLowerCase(
                                Locale.ROOT
                        )
                        .trim();

        boolean changeVerb =
                containsAnyText(
                        request,
                        "change",
                        "changed",
                        "update",
                        "updated",
                        "modify",
                        "modified",
                        "add",
                        "remove",
                        "delete",
                        "move",
                        "switch",
                        "rename",
                        "change karo",
                        "badlo",
                        "badal"
                );

        boolean contractTerm =
                containsAnyText(
                        request,
                        "endpoint",
                        "route",
                        "url",
                        "mapping",
                        "http method",
                        "request method",
                        "path variable",
                        "request param",
                        "request parameter",
                        "request header",
                        "api endpoint",
                        "api route",
                        "api contract"
                );

        if (
                changeVerb
                        && contractTerm
        ) {
            return true;
        }

        boolean explicitHttpMethodChange =
                (
                        containsAnyText(
                                request,
                                "get method",
                                "post method",
                                "put method",
                                "patch method",
                                "delete method"
                        )
                                || containsAnyText(
                                request,
                                "get endpoint",
                                "post endpoint",
                                "put endpoint",
                                "patch endpoint",
                                "delete endpoint"
                        )
                )
                        && changeVerb
                        && containsAnyText(
                        request,
                        "to",
                        "into",
                        "from",
                        "change",
                        "switch"
                );

        return explicitHttpMethodChange;
    }


    private boolean containsAnyText(
            String text,
            String... values
    ) {
        if (
                text == null
                        || values == null
        ) {
            return false;
        }

        for (String value : values) {
            if (
                    value != null
                            && text.contains(
                            value.toLowerCase(
                                    Locale.ROOT
                            )
                    )
            ) {
                return true;
            }
        }

        return false;
    }

    private Set<String> extractJavaMethodInvocationNames(String content) {
        Set<String> names = new HashSet<>();

        if (content == null || content.isBlank()) {
            return names;
        }

        Pattern pattern = Pattern.compile(
                "\\.\\s*([A-Za-z_$][A-Za-z0-9_$]*)\\s*\\("
        );

        Matcher matcher = pattern.matcher(content);

        while (matcher.find()) {
            String name = matcher.group(1);

            if (name == null || name.isBlank()) {
                continue;
            }

            names.add(name);
        }

        return names;
    }

    private Set<String> extractJavaDeclarationNames(
            String content
    ) {
        Set<String> names =
                new HashSet<>();

        if (
                content == null
                        || content.isBlank()
        ) {
            return names;
        }

        Pattern pattern =
                Pattern.compile(
                        "\\b([A-Za-z_$][A-Za-z0-9_$]*)\\s*\\(([^;{}]*)\\)\\s*\\{"
                );

        Matcher matcher =
                pattern.matcher(content);

        Set<String> controlKeywords =
                Set.of(
                        "if",
                        "for",
                        "while",
                        "switch",
                        "catch",
                        "synchronized",
                        "try"
                );

        while (matcher.find()) {

            String name =
                    matcher.group(1);

            if (!controlKeywords.contains(name)) {
                names.add(name);
            }
        }

        return names;
    }

    private boolean containsRenameVerb(
            String request
    ) {
        return request.contains("rename")
                || request.contains("renamed")
                || request.contains("change")
                || request.contains("changed")
                || request.contains("rename karo")
                || request.contains("naam badlo")
                || request.contains("naam badal")
                || request.contains("naam change");
    }

    private boolean containsAnyRequestedMethodName(
            String request,
            Set<String> methodNames
    ) {
        if (
                request == null
                        || methodNames == null
                        || methodNames.isEmpty()
        ) {
            return false;
        }

        for (String methodName : methodNames) {

            if (
                    methodName != null
                            && !methodName.isBlank()
                            && request.contains(
                            methodName.toLowerCase(Locale.ROOT)
                    )
            ) {
                return true;
            }
        }

        return false;
    }

    private String validateProposedNewFileSafety(
            String projectPath,
            String filePath,
            String content
    ) {

        if (
                filePath == null
                        || filePath.isBlank()
        ) {

            return "New file path cannot be empty.";
        }

        if (
                !isSafeNewFilePath(filePath)
        ) {

            return "Unsafe new file path: " + filePath;
        }

        if (
                content == null
                        || content.isBlank()
        ) {

            return "New file content cannot be empty.";
        }


        Path root =
                Paths.get(
                                projectPath
                        )
                        .toAbsolutePath()
                        .normalize();

        Path target =
                root
                        .resolve(filePath)
                        .normalize();

        if (!target.startsWith(root)) {

            return "New file is outside the project root.";
        }

        if (Files.exists(target)) {

            return "New file already exists: " + filePath;
        }

        String protocolIssue =
                validateEditProtocolMarkers(
                        content,
                        filePath
                );

        if (protocolIssue != null) {
            return protocolIssue;
        }

        return null;
    }

    // =========================================================
    // PROPOSED EDIT SAFETY CHECK
    // =========================================================

    private String validateProposedEditSafety(
            String originalContent,
            String correctedContent,
            String filePath,
            String userRequest
    ) {
        /*
         * =====================================================
         * 1. EMPTY OUTPUT
         * =====================================================
         */
        if (correctedContent == null || correctedContent.isBlank()) {
            return "AI returned empty corrected code.";
        }

        /*
         * =====================================================
         * 2. MULTI-FILE PROTOCOL MARKER CHECK
         * =====================================================
         */
        String protocolIssue =
                validateEditProtocolMarkers(correctedContent, filePath);

        if (protocolIssue != null) {
            System.out.println(
                    "CODE AGENT PROTOCOL MARKER CHECK FAILED = " + filePath
            );
            return protocolIssue;
        }

        /*
         * =====================================================
         * 3. JAVA IMPORT PROTECTION
         * =====================================================
         */
        String importIssue =
                validatePreservedJavaImports(
                        originalContent,
                        correctedContent,
                        filePath
                );

        if (importIssue != null) {
            System.out.println(
                    "CODE AGENT JAVA IMPORT CHECK FAILED = " + filePath
            );
            return importIssue;
        }

        /*
         * =====================================================
         * 4. JAVA SOURCE STRUCTURE PROTECTION
         * =====================================================
         */
        String structureIssue =
                validateSourceStructure(
                        originalContent,
                        correctedContent,
                        filePath
                );

        if (structureIssue != null) {
            System.out.println(
                    "CODE AGENT SOURCE STRUCTURE CHECK FAILED = " + filePath
            );
            return structureIssue;
        }

        /*
         * =====================================================
         * 5. NO-OP DETECTION
         * =====================================================
         */
        if (originalContent != null
                && correctedContent.equals(originalContent.trim())) {

            System.out.println(
                    "CODE AGENT NO-OP EDIT DETECTED = " + filePath
            );

            return "NO_OP";
        }

        /*
         * =====================================================
         * 6. REDACTED SECRET PRESERVATION
         * =====================================================
         */
        int originalRedactedCount =
                countOccurrences(originalContent, "[REDACTED]");

        int correctedRedactedCount =
                countOccurrences(correctedContent, "[REDACTED]");

        if (correctedRedactedCount < originalRedactedCount) {

            System.out.println(
                    "CODE AGENT REDACTED SECRET CHANGE BLOCKED = " + filePath
            );

            return "Edit was blocked because protected [REDACTED] values were removed or changed.";
        }

        /*
         * =====================================================
         * 7. LARGE REWRITE PROTECTION
         * =====================================================
         */
        int originalLength =
                originalContent == null ? 0 : originalContent.length();

        int correctedLength =
                correctedContent.length();

        if (originalLength > 0) {

            double sizeRatio =
                    (double) correctedLength / originalLength;

            if (sizeRatio < 0.50 || sizeRatio > 2.25) {

                System.out.println(
                        "CODE AGENT LARGE REWRITE BLOCKED = " + filePath
                );

                System.out.println(
                        "ORIGINAL LENGTH = " + originalLength
                );

                System.out.println(
                        "CORRECTED LENGTH = " + correctedLength
                );

                System.out.println(
                        "SIZE RATIO = " + sizeRatio
                );

                return "Edit was blocked because the proposed change rewrote an unusually large portion of the file.";
            }
        }

        /*
         * =====================================================
         * 8. JAVA DECLARATION / SIGNATURE PROTECTION
         * =====================================================
         */
        String declarationIssue =
                validatePreservedJavaDeclarations(
                        originalContent,
                        correctedContent,
                        filePath
                );

        if (declarationIssue != null) {
            System.out.println(
                    "CODE AGENT DECLARATION CHECK FAILED = " + filePath
            );
            return declarationIssue;
        }

        /*
         * =====================================================
         * 9. UNREQUESTED JAVA METHOD RENAME PROTECTION
         * =====================================================
         */
        String methodRenameIssue =
                validateUnrequestedJavaMethodRenames(
                        originalContent,
                        correctedContent,
                        filePath,
                        userRequest
                );

        if (methodRenameIssue != null) {
            System.out.println(
                    "CODE AGENT BLOCKED UNREQUESTED METHOD RENAME = "
                            + methodRenameIssue
            );
            return methodRenameIssue;
        }

        /*
         * =====================================================
         * 10. UNREQUESTED JAVA METHOD CALL RENAME PROTECTION
         * =====================================================
         */
        String methodCallRenameIssue =
                validateUnrequestedJavaMethodCallRenames(
                        originalContent,
                        correctedContent,
                        filePath,
                        userRequest
                );

        if (methodCallRenameIssue != null) {
            System.out.println(
                    "CODE AGENT BLOCKED UNREQUESTED METHOD CALL RENAME = "
                            + methodCallRenameIssue
            );
            return methodCallRenameIssue;
        }

        /*
         * =====================================================
         * 11. SPRING API CONTRACT PROTECTION
         * =====================================================
         */
        String apiContractIssue =
                validateUnrequestedSpringApiContractChanges(
                        originalContent,
                        correctedContent,
                        filePath,
                        userRequest
                );

        if (apiContractIssue != null) {
            System.out.println(
                    "CODE AGENT BLOCKED UNREQUESTED API CONTRACT CHANGE = "
                            + apiContractIssue
            );
            return apiContractIssue;
        }

        /*
         * =====================================================
         * ALL SAFETY CHECKS PASSED
         * =====================================================
         */
        return null;
    }

    private String validatePreservedJavaImports(
            String originalContent,
            String correctedContent,
            String filePath
    ) {

        if (
                filePath == null
                        || !filePath.toLowerCase().endsWith(".java")
        ) {
            return null;
        }

        List<String> originalImports =
                extractJavaImportLines(originalContent);

        List<String> correctedImports =
                extractJavaImportLines(correctedContent);

        /*
         * Existing imports must never disappear.
         */
        for (String originalImport : originalImports) {

            if (!correctedImports.contains(originalImport)) {

                return "Edit was blocked because an existing Java import was removed or changed: "
                        + originalImport;
            }
        }

        /*
         * Existing imported type must not silently switch
         * to another package.
         *
         * Example:
         *
         * org.springframework.beans.factory.annotation.Autowired
         *
         * must not become:
         *
         * org.springframework.beans.factory.Autowired
         */
        for (String correctedImport : correctedImports) {

            String correctedSimpleName =
                    extractImportedSimpleName(
                            correctedImport
                    );

            if (
                    correctedSimpleName == null
                            || correctedSimpleName.isBlank()
                            || "*".equals(correctedSimpleName)
            ) {
                continue;
            }

            for (String originalImport : originalImports) {

                String originalSimpleName =
                        extractImportedSimpleName(
                                originalImport
                        );

                if (
                        originalSimpleName != null
                                && originalSimpleName.equals(
                                correctedSimpleName
                        )
                                && !originalImport.equals(
                                correctedImport
                        )
                ) {

                    return "Edit was blocked because the existing Java import for "
                            + correctedSimpleName
                            + " was changed from "
                            + originalImport
                            + " to "
                            + correctedImport
                            + ".";
                }
            }
        }

        return null;
    }

    private List<String> extractJavaImportLines(
            String content
    ) {

        List<String> imports =
                new ArrayList<>();

        if (
                content == null
                        || content.isBlank()
        ) {
            return imports;
        }

        for (String line : content.split("\\R")) {

            String trimmed =
                    line.trim();

            if (
                    trimmed.startsWith("import ")
                            && trimmed.endsWith(";")
            ) {

                imports.add(trimmed);
            }
        }

        return imports;
    }

    private String extractImportedSimpleName(
            String importLine
    ) {

        if (
                importLine == null
                        || importLine.isBlank()
        ) {
            return "";
        }

        String value =
                importLine
                        .trim()
                        .replaceFirst(
                                "^import\\s+",
                                ""
                        )
                        .replace(
                                ";",
                                ""
                        )
                        .trim();

        if (value.startsWith("static ")) {
            value =
                    value.substring(
                            "static ".length()
                    ).trim();
        }

        int lastDot =
                value.lastIndexOf('.');

        if (lastDot < 0) {
            return value;
        }

        return value.substring(
                lastDot + 1
        );
    }

    private String validateEditProtocolMarkers(
            String correctedContent,
            String filePath
    ) {

        if (
                correctedContent == null
                        || correctedContent.isBlank()
        ) {
            return null;
        }

        String[] lines =
                correctedContent.split(
                        "\\R",
                        -1
                );

        for (String line : lines) {

            String trimmed =
                    line.trim();

            if (
                    isOpeningContentMarker(
                            trimmed
                    )
                            || isClosingContentMarker(
                            trimmed
                    )
                            || trimmed.startsWith(
                            "EDIT_FILE="
                    )
                            || "END".equals(
                            trimmed
                    )
            ) {

                return "Edit was blocked because a multi-file response control marker leaked into the source file: "
                        + filePath;
            }
        }

        return null;
    }

    private int countOccurrences(
            String text,
            String target
    ) {

        if (
                text == null
                        || text.isEmpty()
                        || target == null
                        || target.isEmpty()
        ) {
            return 0;
        }


        int count = 0;
        int index = 0;


        while (
                (
                        index = text.indexOf(
                                target,
                                index
                        )
                ) != -1
        ) {

            count++;

            index += target.length();
        }


        return count;
    }

    private String preserveOriginalImports(
            String originalContent,
            String correctedContent
    ) {

        if (originalContent == null
                || correctedContent == null) {
            return correctedContent;
        }

        List<String> originalImports =
                new ArrayList<>();

        for (String line :
                originalContent.split("\\R")) {

            String trimmed = line.trim();

            if (trimmed.startsWith("import ")
                    && trimmed.endsWith(";")) {

                if (!originalImports.contains(trimmed)) {
                    originalImports.add(trimmed);
                }
            }
        }

        if (originalImports.isEmpty()) {
            return correctedContent;
        }

        List<String> correctedLines =
                new ArrayList<>(
                        Arrays.asList(
                                correctedContent.split(
                                        "\\R",
                                        -1
                                )
                        )
                );

        List<String> correctedImports =
                new ArrayList<>();

        int importEndIndex = -1;
        int packageIndex = -1;

        for (int i = 0; i < correctedLines.size(); i++) {

            String trimmed =
                    correctedLines.get(i).trim();

            if (trimmed.startsWith("package ")
                    && trimmed.endsWith(";")) {

                packageIndex = i;
            }

            if (trimmed.startsWith("import ")
                    && trimmed.endsWith(";")) {

                correctedImports.add(trimmed);
                importEndIndex = i;
            }
        }

        List<String> missingImports =
                new ArrayList<>();

        for (String originalImport : originalImports) {

            if (!correctedImports.contains(originalImport)) {
                missingImports.add(originalImport);
            }
        }

        if (missingImports.isEmpty()) {
            return correctedContent;
        }

        int insertionIndex;

        if (importEndIndex >= 0) {
            insertionIndex = importEndIndex + 1;
        } else if (packageIndex >= 0) {
            insertionIndex = packageIndex + 1;
        } else {
            insertionIndex = 0;
        }

        correctedLines.addAll(
                insertionIndex,
                missingImports
        );

        return String.join(
                "\n",
                correctedLines
        );
    }

    private String validatePreservedJavaDeclarations(
            String originalContent,
            String correctedContent,
            String filePath
    ) {

        if (
                filePath == null
                        || !filePath.toLowerCase().endsWith(".java")
        ) {
            return null;
        }

        Set<String> originalDeclarations =
                extractJavaDeclarations(
                        originalContent
                );

        Set<String> correctedDeclarations =
                extractJavaDeclarations(
                        correctedContent
                );

        /*
         * Allow intentional method renames.
         *
         * Example:
         * getProductById(Long)
         * ->
         * getProductDetails(Long)
         *
         * The method name may change, but its parameter
         * signature must still exist in the corrected file.
         */
        Map<String, Integer> originalParameterSignatures =
                new HashMap<>();

        Map<String, Integer> correctedParameterSignatures =
                new HashMap<>();

        for (String declaration : originalDeclarations) {

            int openParen =
                    declaration.indexOf('(');

            if (openParen < 0) {
                continue;
            }

            String parameterSignature =
                    normalizeJavaParameterSignature(
                            declaration.substring(
                                    openParen
                            )
                    );
            originalParameterSignatures.merge(
                    parameterSignature,
                    1,
                    Integer::sum
            );
        }

        for (String declaration : correctedDeclarations) {

            int openParen =
                    declaration.indexOf('(');

            if (openParen < 0) {
                continue;
            }

            String parameterSignature =
                    normalizeJavaParameterSignature(
                            declaration.substring(
                                    openParen
                            )
                    );

            correctedParameterSignatures.merge(
                    parameterSignature,
                    1,
                    Integer::sum
            );
        }

        for (
                Map.Entry<String, Integer> entry
                : originalParameterSignatures.entrySet()
        ) {

            String parameterSignature =
                    entry.getKey();

            int originalCount =
                    entry.getValue();

            int correctedCount =
                    correctedParameterSignatures.getOrDefault(
                            parameterSignature,
                            0
                    );

            if (correctedCount < originalCount) {

                if (
                        isExceptionHandlerParameterChange(
                                originalContent,
                                correctedContent,
                                parameterSignature
                        )
                ) {
                    continue;
                }

                return "Edit was blocked because an existing Java method or constructor signature was removed or changed: "
                        + parameterSignature;
            }
        }

        return null;
    }

    private boolean isExceptionHandlerParameterChange(
            String originalContent,
            String correctedContent,
            String originalParameterSignature
    ) {

        if (
                originalContent == null
                        || correctedContent == null
                        || originalParameterSignature == null
        ) {
            return false;
        }

        Pattern originalHandlerPattern =
                Pattern.compile(
                        "(?s)@ExceptionHandler\\s*(?:\\([^)]*\\))?.*?"
                                + "(?:public|protected|private)?\\s*"
                                + "(?:static\\s+)?"
                                + "[A-Za-z_$][A-Za-z0-9_$<>\\[\\], ?.@]*\\s+"
                                + "([A-Za-z_$][A-Za-z0-9_$]*)\\s*"
                                + "\\(([^)]*)\\)\\s*\\{"
                );

        Matcher originalMatcher =
                originalHandlerPattern.matcher(
                        originalContent
                );

        while (originalMatcher.find()) {

            String methodName =
                    originalMatcher.group(1);

            String originalParameters =
                    normalizeJavaParameterSignature(
                            "(" + originalMatcher.group(2) + ")"
                    );

            if (
                    !originalParameters.equals(
                            originalParameterSignature
                    )
            ) {
                continue;
            }

            Pattern correctedHandlerPattern =
                    Pattern.compile(
                            "(?s)@ExceptionHandler\\s*(?:\\([^)]*\\))?.*?"
                                    + "(?:public|protected|private)?\\s*"
                                    + "(?:static\\s+)?"
                                    + "[A-Za-z_$][A-Za-z0-9_$<>\\[\\], ?.@]*\\s+"
                                    + Pattern.quote(methodName)
                                    + "\\s*"
                                    + "\\([^)]*\\)\\s*\\{"
                    );

            Matcher correctedMatcher =
                    correctedHandlerPattern.matcher(
                            correctedContent
                    );

            return correctedMatcher.find();
        }

        return false;
    }

    private String normalizeJavaParameterSignature(
            String parameterSignature
    ) {

        if (
                parameterSignature == null
                        || parameterSignature.isBlank()
        ) {
            return "";
        }

        String normalized =
                parameterSignature
                        .replaceAll(
                                "\\s+",
                                ""
                        );

        /*
         * Parameter variable names are implementation details.
         *
         * Examples:
         *
         * (Productproduct)
         * (ProductnewProduct)
         *
         * both become:
         *
         * (Product)
         *
         * Also:
         *
         * (Longid,Studentstudent)
         * ->
         * (Long,Student)
         */

        normalized =
                normalized.replaceAll(
                        "([A-Za-z_$][A-Za-z0-9_$<>\\[\\].?]*)\\)$",
                        "$1)"
                );

        /*
         * Remove the final parameter variable name before ')'.
         *
         * Example:
         * Productproduct)
         *           ^ variable name
         */
        normalized =
                normalized.replaceFirst(
                        "([A-Za-z0-9_$>\\]])([A-Za-z_$][A-Za-z0-9_$]*)\\)$",
                        "$1)"
                );

        /*
         * For multiple parameters, normalize each parameter
         * independently.
         */
        if (
                normalized.startsWith("(")
                        && normalized.endsWith(")")
        ) {

            String body =
                    normalized.substring(
                            1,
                            normalized.length() - 1
                    );

            StringBuilder result =
                    new StringBuilder();

            String[] parameters =
                    body.split(",");

            for (int i = 0; i < parameters.length; i++) {

                if (i > 0) {
                    result.append(",");
                }

                String parameter =
                        parameters[i];

                parameter =
                        parameter.replaceFirst(
                                "([A-Za-z0-9_$>\\]])([A-Za-z_$][A-Za-z0-9_$]*)$",
                                "$1"
                        );

                result.append(parameter);
            }

            return "(" + result + ")";
        }

        return normalized;
    }

    private Set<String> extractJavaDeclarations(
            String content
    ) {

        Set<String> declarations =
                new HashSet<>();

        if (
                content == null
                        || content.isBlank()
        ) {
            return declarations;
        }

        Pattern pattern =
                Pattern.compile(
                        "(?m)^\\s*(?!@)" +
                                "(?:(?:public|protected|private|static|final|synchronized|abstract|default|native|strictfp)\\s+)*" +
                                "(?:<[^>{};]+>\\s+)?" +
                                "(?:[A-Za-z_$][A-Za-z0-9_$.<>\\[\\],?\\s]*\\s+)?" +
                                "([A-Za-z_$][A-Za-z0-9_$]*)\\s*" +
                                "\\(([^;{}]*)\\)\\s*\\{"
                );

        Matcher matcher =
                pattern.matcher(
                        content
                );

        Set<String> controlKeywords =
                Set.of(
                        "if",
                        "for",
                        "while",
                        "switch",
                        "catch",
                        "synchronized",
                        "try",
                        "else"
                );

        while (matcher.find()) {

            String name =
                    matcher.group(1);

            if (
                    controlKeywords.contains(
                            name
                    )
            ) {
                continue;
            }

            String parameters =
                    matcher.group(2)
                            .replaceAll(
                                    "\\s+",
                                    ""
                            );

            declarations.add(
                    name
                            + "("
                            + parameters
                            + ")"
            );
        }

        return declarations;
    }

    private String validateSourceStructure(
            String originalContent,
            String correctedContent,
            String filePath
    ) {

        if (
                filePath == null
                        || !filePath.toLowerCase().endsWith(".java")
        ) {
            return null;
        }

        if (
                originalContent == null
                        || correctedContent == null
        ) {
            return "Java source structure could not be validated.";
        }

        /*
         * ---------------------------------------------------------
         * PACKAGE VALIDATION
         * ---------------------------------------------------------
         */

        String originalPackage =
                extractJavaPackage(originalContent);

        String correctedPackage =
                extractJavaPackage(correctedContent);

        if (
                originalPackage != null
                        && !originalPackage.equals(correctedPackage)
        ) {

            return "Edit was blocked because the Java package declaration was removed or changed.";
        }

        /*
         * ---------------------------------------------------------
         * TOP-LEVEL TYPE VALIDATION
         * ---------------------------------------------------------
         */

        String originalType =
                extractTopLevelJavaType(originalContent);

        if (
                originalType != null
                        && !correctedContent.contains(
                        originalType
                )
        ) {

            return "Edit was blocked because the original Java class/interface/enum/record declaration was removed or changed.";
        }

        /*
         * ---------------------------------------------------------
         * PACKAGE / IMPORT / TYPE ORDER
         * ---------------------------------------------------------
         */

        if (originalPackage != null) {

            int packageIndex =
                    correctedContent.indexOf(
                            "package "
                    );

            int firstTypeIndex =
                    findFirstJavaTypeIndex(
                            correctedContent
                    );

            if (
                    packageIndex < 0
                            || (
                            firstTypeIndex >= 0
                                    && packageIndex > firstTypeIndex
                    )
            ) {

                return "Edit was blocked because the Java package declaration is in an invalid position.";
            }
        }

        /*
         * ---------------------------------------------------------
         * BASIC BRACE BALANCE
         * ---------------------------------------------------------
         */

        int braceBalance =
                calculateBraceBalance(
                        correctedContent
                );

        if (braceBalance != 0) {

            return "Edit was blocked because the Java source has unbalanced braces.";
        }

        return null;
    }


    private String extractJavaPackage(
            String content
    ) {

        if (
                content == null
                        || content.isBlank()
        ) {
            return null;
        }

        String[] lines =
                content.split(
                        "\\R",
                        -1
                );

        for (String line : lines) {

            String trimmed =
                    line.trim();

            if (
                    trimmed.startsWith("package ")
                            && trimmed.endsWith(";")
            ) {

                return trimmed;
            }
        }

        return null;
    }


    private String extractTopLevelJavaType(
            String content
    ) {

        if (
                content == null
                        || content.isBlank()
        ) {
            return null;
        }

        String[] lines =
                content.split(
                        "\\R",
                        -1
                );

        for (String line : lines) {

            String trimmed =
                    line.trim();

            if (
                    trimmed.startsWith("public class ")
                            || trimmed.startsWith("class ")
                            || trimmed.startsWith("public interface ")
                            || trimmed.startsWith("interface ")
                            || trimmed.startsWith("public enum ")
                            || trimmed.startsWith("enum ")
                            || trimmed.startsWith("public record ")
                            || trimmed.startsWith("record ")
            ) {

                String declaration =
                        trimmed;

                int braceIndex =
                        declaration.indexOf("{");

                if (braceIndex >= 0) {

                    declaration =
                            declaration.substring(
                                    0,
                                    braceIndex
                            ).trim();
                }

                return declaration;
            }
        }

        return null;
    }


    private int findFirstJavaTypeIndex(
            String content
    ) {

        int index = Integer.MAX_VALUE;

        String[] typeMarkers = {
                "public class ",
                "class ",
                "public interface ",
                "interface ",
                "public enum ",
                "enum ",
                "public record ",
                "record "
        };

        for (String marker : typeMarkers) {

            int markerIndex =
                    content.indexOf(
                            marker
                    );

            if (
                    markerIndex >= 0
                            && markerIndex < index
            ) {

                index =
                        markerIndex;
            }
        }

        return index == Integer.MAX_VALUE
                ? -1
                : index;
    }


    private int calculateBraceBalance(
            String content
    ) {

        int balance = 0;

        boolean insideString = false;
        boolean insideChar = false;
        boolean escaped = false;

        for (int i = 0; i < content.length(); i++) {

            char c =
                    content.charAt(i);

            if (escaped) {

                escaped = false;
                continue;
            }

            if (
                    (insideString || insideChar)
                            && c == '\\'
            ) {

                escaped = true;
                continue;
            }

            if (!insideChar && c == '"') {

                insideString =
                        !insideString;

                continue;
            }

            if (!insideString && c == '\'') {

                insideChar =
                        !insideChar;

                continue;
            }

            if (insideString || insideChar) {
                continue;
            }

            if (c == '{') {
                balance++;
            }

            if (c == '}') {
                balance--;
            }
        }

        return balance;
    }


    // =========================================================
    // LINE CHANGE RATIO
    // =========================================================

    private double calculateChangedLineRatio(
            String originalContent,
            String correctedContent
    ) {

        if (
                originalContent == null
                        || originalContent.isBlank()
        ) {

            return 0.0;
        }


        String[] originalLines =
                originalContent.split(
                        "\\R",
                        -1
                );


        String[] correctedLines =
                correctedContent == null
                        ? new String[0]
                        : correctedContent.split(
                        "\\R",
                        -1
                );


        Map<String, Integer> correctedLineCounts =
                new HashMap<>();


        for (String line : correctedLines) {

            correctedLineCounts.merge(
                    line,
                    1,
                    Integer::sum
            );
        }


        int preservedLines = 0;


        for (String line : originalLines) {

            Integer remaining =
                    correctedLineCounts.get(
                            line
                    );


            if (
                    remaining != null
                            && remaining > 0
            ) {

                preservedLines++;


                if (remaining == 1) {

                    correctedLineCounts.remove(
                            line
                    );

                } else {

                    correctedLineCounts.put(
                            line,
                            remaining - 1
                    );
                }
            }
        }


        int changedOrRemovedLines =
                originalLines.length
                        - preservedLines;


        return (double) changedOrRemovedLines
                / originalLines.length;
    }


    // =========================================================
    // CLEAN AI GENERATED SOURCE CODE
    // =========================================================

    private String cleanGeneratedCode(
            String content
    ) {

        if (content == null) {
            return "";
        }


        String cleaned =
                content.trim();


        if (cleaned.startsWith("```")) {

            int firstNewLine =
                    cleaned.indexOf('\n');


            if (firstNewLine >= 0) {

                cleaned =
                        cleaned.substring(
                                firstNewLine + 1
                        );
            }
        }


        if (cleaned.endsWith("```")) {

            cleaned =
                    cleaned.substring(
                            0,
                            cleaned.length() - 3
                    );
        }


        return cleaned.trim();
    }

    private static class MultiFileEditProposal {

        private final String filePath;

        private final String correctedContent;

        private final boolean createFile;

        public MultiFileEditProposal(
                String filePath,
                String correctedContent
        ) {

            this(
                    filePath,
                    correctedContent,
                    false
            );
        }

        public MultiFileEditProposal(
                String filePath,
                String correctedContent,
                boolean createFile
        ) {

            this.filePath =
                    filePath;

            this.correctedContent =
                    correctedContent;

            this.createFile =
                    createFile;
        }

        public String getFilePath() {
            return filePath;
        }

        public String getCorrectedContent() {
            return correctedContent;
        }

        public boolean isCreateFile() {
            return createFile;
        }
    }
    // =========================================================
    // PARSE AUTO FILE SELECTION
    // =========================================================

    private AutoFileSelectionResult parseAutoFileSelection(
            String response,
            List<String> allowedFiles
    ) {

        String primaryFile =
                null;

        List<String> relatedFiles =
                new ArrayList<>();

        String reason =
                "";

        if (response == null) {

            return new AutoFileSelectionResult(
                    null,
                    relatedFiles,
                    "AI returned no file selection."
            );
        }

        String[] lines =
                response.split(
                        "\\R"
                );

        for (String line : lines) {

            String trimmed =
                    line.trim();

            if (
                    trimmed.startsWith(
                            "PRIMARY_FILE="
                    )
            ) {

                String value =
                        trimmed.substring(
                                "PRIMARY_FILE=".length()
                        ).trim();

                String normalizedValue =
                        normalizePath(
                                value
                        );

                if (
                        allowedFiles.stream()
                                .anyMatch(
                                        file ->
                                                normalizePath(file)
                                                        .equals(
                                                                normalizedValue
                                                        )
                                )
                ) {

                    primaryFile =
                            value;

                } else if (
                        isSafeNewFilePath(
                                value
                        )
                ) {

                    /*
                     * New file requested by AI.
                     * It does not need to exist yet.
                     */
                    primaryFile =
                            normalizedValue;
                }

                System.out.println(
                        "CODE AGENT AI PRIMARY RAW = ["
                                + value
                                + "]"
                );

                System.out.println(
                        "CODE AGENT PRIMARY RESOLVED = ["
                                + primaryFile
                                + "]"
                );

                System.out.println(
                        "CODE AGENT ALLOWED FILES = "
                                + allowedFiles
                );

            } else if (
                    trimmed.startsWith(
                            "RELATED_FILES="
                    )
            ) {

                String value =
                        trimmed.substring(
                                "RELATED_FILES=".length()
                        ).trim();

                if (!value.isBlank()) {

                    String[] paths =
                            value.split(
                                    "\\|"
                            );

                    for (String path : paths) {

                        String cleanPath =
                                path.trim();

                        if (cleanPath.isBlank()) {
                            continue;
                        }

                        String normalizedPath =
                                normalizePath(
                                        cleanPath
                                );

                        boolean existingAllowedFile =
                                allowedFiles.stream()
                                        .anyMatch(
                                                file ->
                                                        normalizePath(file)
                                                                .equals(
                                                                        normalizedPath
                                                                )
                                        );

                        boolean safeNewFile =
                                isSafeNewFilePath(
                                        normalizedPath
                                );

                        if (
                                (
                                        existingAllowedFile
                                                || safeNewFile
                                )
                                        &&
                                        !relatedFiles.contains(
                                                normalizedPath
                                        )
                        ) {

                            relatedFiles.add(
                                    normalizedPath
                            );
                        }
                    }
                }

            } else if (
                    trimmed.startsWith(
                            "REASON="
                    )
            ) {

                reason =
                        trimmed.substring(
                                "REASON=".length()
                        ).trim();
            }
        }

        /*
         * Primary file ko related list me rakho.
         */
        if (
                primaryFile != null
                        &&
                        !relatedFiles.contains(
                                primaryFile
                        )
        ) {

            relatedFiles.add(
                    0,
                    primaryFile
            );
        }

        /*
         * Hard limit.
         */
        if (relatedFiles.size() > 8) {

            relatedFiles =
                    new ArrayList<>(
                            relatedFiles.subList(
                                    0,
                                    8
                            )
                    );
        }

        return new AutoFileSelectionResult(
                primaryFile,
                relatedFiles,
                reason
        );
    }

    private record PreparedEditSession(
            String projectPath,
            CodeEditPlan plan,
            String userRequest,
            Instant createdAt
    ) {
    }

    // =========================================================
    // CODE EDIT PLAN
    // =========================================================

    // =========================================================
// CODE EDIT PLAN
// =========================================================
    public static class CodeEditPlan {

        private final String filePath;
        private final String originalContent;
        private final String correctedContent;
        private String preparedEditId;
        private final String contentHash;

        // Existing applyEdit() ke liye compatibility constructor
        public CodeEditPlan(
                String filePath,
                String originalContent,
                String correctedContent
        ) {
            this(
                    filePath,
                    originalContent,
                    correctedContent,
                    null,
                    null
            );
        }

        // Prepared diff workflow ke liye constructor
        public CodeEditPlan(
                String filePath,
                String originalContent,
                String correctedContent,
                String preparedEditId
        ) {
            this(
                    filePath,
                    originalContent,
                    correctedContent,
                    preparedEditId,
                    null
            );
        }

        public CodeEditPlan(
                String filePath,
                String originalContent,
                String correctedContent,
                String preparedEditId,
                String contentHash
        ) {
            this.filePath = filePath;
            this.originalContent = originalContent;
            this.correctedContent = correctedContent;
            this.preparedEditId = preparedEditId;
            this.contentHash = contentHash;
        }

        public String getFilePath() {
            return filePath;
        }

        public String getOriginalContent() {
            return originalContent;
        }

        public String getCorrectedContent() {
            return correctedContent;
        }

        public String getPreparedEditId() {
            return preparedEditId;
        }

        public String getContentHash() {
            return contentHash;
        }

        public void setPreparedEditId(
                String preparedEditId
        ) {
            this.preparedEditId = preparedEditId;
        }
    }


    // =========================================================
    // CODE EDIT RESULT
    // =========================================================

    public static class CodeEditResult {

        private final String filePath;
        private final String message;
        private final String backupId;
        private final boolean success;
        private final List<String> changedFiles;
        private final String appliedContentHash;

        public CodeEditResult(
                String filePath,
                String message,
                String backupId
        ) {
            this(
                    filePath,
                    message,
                    backupId,
                    false,
                    List.of(),
                    null
            );
        }

        public CodeEditResult(
                String filePath,
                String message,
                String backupId,
                String appliedContentHash
        ) {
            this(
                    filePath,
                    message,
                    backupId,
                    false,
                    List.of(),
                    appliedContentHash
            );
        }

        public CodeEditResult(
                String filePath,
                String message,
                String backupId,
                boolean success
        ) {
            this(
                    filePath,
                    message,
                    backupId,
                    success,
                    List.of(),
                    null
            );
        }

        public CodeEditResult(
                String filePath,
                String message,
                String backupId,
                boolean success,
                String appliedContentHash
        ) {
            this(
                    filePath,
                    message,
                    backupId,
                    success,
                    List.of(),
                    appliedContentHash
            );
        }

        public CodeEditResult(
                String filePath,
                String message,
                String backupId,
                boolean success,
                List<String> changedFiles
        ) {
            this(
                    filePath,
                    message,
                    backupId,
                    success,
                    changedFiles,
                    null
            );
        }

        public CodeEditResult(
                String filePath,
                String message,
                String backupId,
                boolean success,
                List<String> changedFiles,
                String appliedContentHash
        ) {
            this.filePath = filePath;
            this.message = message;
            this.backupId = backupId;
            this.success = success;
            this.changedFiles = changedFiles == null
                    ? List.of()
                    : List.copyOf(changedFiles);
            this.appliedContentHash = appliedContentHash;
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

        public boolean isSuccess() {
            return success;
        }

        public List<String> getChangedFiles() {
            return changedFiles;
        }

        public String getAppliedContentHash() {
            return appliedContentHash;
        }
    }


    // =========================================================
    // AUTO FILE SELECTION RESULT
    // =========================================================

    public static class AutoFileSelectionResult {

        private final String primaryFile;
        private final List<String> relatedFiles;
        private final String reason;


        public AutoFileSelectionResult(
                String primaryFile,
                List<String> relatedFiles,
                String reason
        ) {

            this.primaryFile =
                    primaryFile;

            this.relatedFiles =
                    relatedFiles;

            this.reason =
                    reason;
        }


        public String getPrimaryFile() {
            return primaryFile;
        }


        public List<String> getRelatedFiles() {
            return relatedFiles;
        }


        public String getReason() {
            return reason;
        }
    }
}
