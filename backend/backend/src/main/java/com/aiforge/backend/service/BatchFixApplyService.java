package com.aiforge.backend.service;

import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.List;
import java.nio.file.Path;
import java.nio.file.Paths;

@Service
public class BatchFixApplyService {

    private final ProjectFileEditService projectFileEditService;
    private final CodeValidationService codeValidationService;
    private final ProjectBuildService projectBuildService;
    private final BatchFixSafetyValidatorService batchFixSafetyValidatorService;


    public BatchFixApplyService(
            ProjectFileEditService projectFileEditService,
            CodeValidationService codeValidationService,
            ProjectBuildService projectBuildService,
            BatchFixSafetyValidatorService batchFixSafetyValidatorService
    ) {

        this.projectFileEditService =
                projectFileEditService;

        this.codeValidationService =
                codeValidationService;

        this.projectBuildService =
                projectBuildService;

        this.batchFixSafetyValidatorService =
                batchFixSafetyValidatorService;
    }


    // =========================================================
    // APPLY MULTI-FILE PROPOSAL
    // =========================================================

    public BatchApplyResult applyProposal(
            String projectPath,
            BatchFixExecutorService.BatchFixProposal proposal
    ) {

        return applyProposal(
                projectPath,
                proposal,
                true
        );
    }

    private void validateProposalStructure(
            BatchFixExecutorService.BatchFixProposal proposal
    ) {
        if (proposal == null) {
            throw new RuntimeException(
                    "Batch fix proposal is required."
            );
        }

        if (proposal.getEdits() == null) {
            throw new RuntimeException(
                    "Batch fix proposal edits are required."
            );
        }

        for (
                int i = 0;
                i < proposal.getEdits().size();
                i++
        ) {

            BatchFixExecutorService.FileEditProposal edit =
                    proposal.getEdits().get(i);

            if (edit == null) {
                throw new RuntimeException(
                        "Batch fix proposal contains a null file edit at index "
                                + i
                );
            }

            if (
                    edit.getFilePath() == null
                            || edit.getFilePath().isBlank()
            ) {
                throw new RuntimeException(
                        "Batch fix proposal contains an empty file path at index "
                                + i
                );
            }

            if (
                    edit.getCorrectedContent() == null
                            || edit.getCorrectedContent().isBlank()
            ) {
                throw new RuntimeException(
                        "Batch fix proposal contains empty corrected content for "
                                + edit.getFilePath()
                );
            }
        }
    }

    public BatchApplyResult applyProposal(
            String projectPath,
            BatchFixExecutorService.BatchFixProposal proposal,
            boolean runFullBuild
    ) {

        if (proposal == null) {

            throw new RuntimeException(
                    "Batch fix proposal is required."
            );
        }


        if (
                proposal.getEdits() == null
                        || proposal.getEdits().isEmpty()
        ) {

            return new BatchApplyResult(
                    true,
                    false,
                    new ArrayList<>(),
                    proposal.getRootCause(),
                    "No file changes were required."
            );
        }


        List<AppliedFile> appliedFiles =
                new ArrayList<>();


        try {

            // =================================================
            // STEP 0
            // STRUCTURAL PREFLIGHT VALIDATION
            //
            // IMPORTANT:
            // Every proposed operation must be valid before
            // any filesystem write is attempted.
            // =================================================
            validateProposalStructure(proposal);

            // =================================================
            // STEP 1
            // SAFETY VALIDATION
            //
            // IMPORTANT:
            // No file has been modified yet.
            // =================================================
            BatchFixSafetyValidatorService.ValidationResult safety =
                    batchFixSafetyValidatorService.validateProposal(
                            projectPath,
                            proposal
                    );


            if (safety.isRejected()) {

                System.out.println(
                        "BATCH FIX SAFETY REJECTED"
                );

                System.out.println(
                        safety.getMessage()
                );


                return new BatchApplyResult(
                        false,
                        false,
                        new ArrayList<>(),
                        proposal.getRootCause(),
                        "Batch fix rejected by safety validator.\n"
                                + safety.getMessage()
                );
            }


            System.out.println(
                    "BATCH FIX SAFETY PASSED = "
                            + safety.getMessage()
            );

// =================================================
// STEP 2
// APPLY ALL PROPOSED FILE EDITS
// =================================================

            for (
                    BatchFixExecutorService.FileEditProposal edit
                    : proposal.getEdits()
            ) {

                if (edit == null) {

                    throw new RuntimeException(
                            "Batch fix proposal contains a null file edit."
                    );
                }


                ProjectFileEditService.EditResult result =
                        projectFileEditService.updateFile(
                                projectPath,
                                edit.getFilePath(),
                                edit.getCorrectedContent()
                        );


                appliedFiles.add(
                        new AppliedFile(
                                result.getFilePath(),
                                result.getBackupId()
                        )
                );


                System.out.println(
                        "BATCH FILE APPLIED = "
                                + result.getFilePath()
                );
            }

            // =================================================
            // STEP 3
            // FULL FRONTEND BUILD
            // =================================================

            boolean hasFrontendEdit =
                    appliedFiles.stream()
                            .anyMatch(
                                    file -> {

                                        String normalized =
                                                file.getFilePath()
                                                        .replace("\\", "/")
                                                        .toLowerCase();

                                        return normalized.startsWith("frontend/");
                                    }
                            );


            if (hasFrontendEdit && runFullBuild) {
                CodeValidationService.ValidationResult build =
                        codeValidationService.validateFrontend(
                                projectPath
                        );


                if (!build.isSuccess()) {

                    throw new RuntimeException(
                            "Frontend build failed after batch edit.\n"
                                    + build.getOutput()
                    );
                }
            }


            // =========================================================
// STEP 4
// FULL BACKEND BUILD
// =========================================================

            boolean hasBackendEdit =
                    appliedFiles.stream()
                            .anyMatch(
                                    file -> {

                                        String normalized =
                                                file.getFilePath()
                                                        .replace("\\", "/")
                                                        .toLowerCase();

                                        return normalized.startsWith("backend/")
                                                && normalized.endsWith(".java");
                                    }
                            );


            if (hasBackendEdit && runFullBuild) {

                Path backendPath =
                        Paths.get(projectPath)
                                .toAbsolutePath()
                                .normalize()
                                .resolve("backend/backend")
                                .normalize();


                ProjectBuildService.BuildResult backendBuild =
                        projectBuildService.runMavenBuild(
                                backendPath
                        );


                if (!backendBuild.isSuccess()) {

                    throw new RuntimeException(
                            "Backend build failed after batch edit.\n"
                                    + backendBuild.getOutput()
                    );
                }
            }


            // =================================================
            // SUCCESS
            // =================================================

            return new BatchApplyResult(
                    true,
                    true,
                    appliedFiles,
                    proposal.getRootCause(),
                    "Batch fix applied successfully."
            );


        } catch (Exception e) {

            System.out.println(
                    "BATCH FIX FAILED = "
                            + e.getMessage()
            );


            // =================================================
            // ROLLBACK EVERYTHING
            // =================================================

            for (
                    int i = appliedFiles.size() - 1;
                    i >= 0;
                    i--
            ) {

                AppliedFile appliedFile =
                        appliedFiles.get(i);


                try {

                    projectFileEditService.restoreBackup(
                            projectPath,
                            appliedFile.getFilePath(),
                            appliedFile.getBackupId()
                    );


                    System.out.println(
                            "BATCH ROLLBACK = "
                                    + appliedFile.getFilePath()
                    );

                } catch (Exception rollbackError) {

                    System.out.println(
                            "BATCH ROLLBACK FAILED = "
                                    + appliedFile.getFilePath()
                                    + " | "
                                    + rollbackError.getMessage()
                    );
                }
            }


            return new BatchApplyResult(
                    false,
                    !appliedFiles.isEmpty(),
                    appliedFiles,
                    proposal.getRootCause(),
                    "Batch fix failed and all possible edits were rolled back.\n"
                            + e.getMessage()
            );
        }
    }


    // =========================================================
    // APPLIED FILE
    // =========================================================

    public static class AppliedFile {

        private final String filePath;
        private final String backupId;


        public AppliedFile(
                String filePath,
                String backupId
        ) {

            this.filePath =
                    filePath;

            this.backupId =
                    backupId;
        }


        public String getFilePath() {
            return filePath;
        }


        public String getBackupId() {
            return backupId;
        }
    }


    // =========================================================
    // RESULT
    // =========================================================

    public static class BatchApplyResult {

        private final boolean success;

        private final boolean changesAttempted;

        private final List<AppliedFile> files;

        private final String rootCause;

        private final String message;


        public BatchApplyResult(
                boolean success,
                boolean changesAttempted,
                List<AppliedFile> files,
                String rootCause,
                String message
        ) {

            this.success =
                    success;

            this.changesAttempted =
                    changesAttempted;

            this.files =
                    files;

            this.rootCause =
                    rootCause;

            this.message =
                    message;
        }


        public boolean isSuccess() {
            return success;
        }


        public boolean isChangesAttempted() {
            return changesAttempted;
        }


        public List<AppliedFile> getFiles() {
            return files;
        }


        public String getRootCause() {
            return rootCause;
        }


        public String getMessage() {
            return message;
        }
    }
}