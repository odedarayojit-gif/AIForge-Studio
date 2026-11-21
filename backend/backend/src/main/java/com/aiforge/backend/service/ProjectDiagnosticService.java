package com.aiforge.backend.service;

import org.springframework.stereotype.Service;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

@Service
public class ProjectDiagnosticService {

    private final ProjectBuildService projectBuildService;
    private final BuildErrorParserService buildErrorParserService;
    private final CodeValidationService codeValidationService;

    public ProjectDiagnosticService(
            ProjectBuildService projectBuildService,
            BuildErrorParserService buildErrorParserService,
            CodeValidationService codeValidationService
    ) {

        this.projectBuildService =
                projectBuildService;

        this.buildErrorParserService =
                buildErrorParserService;
        this.codeValidationService =
                codeValidationService;
    }


    // =========================================================
    // DIAGNOSE COMPLETE PROJECT
    // =========================================================

    public DiagnosticResult diagnose(
            String projectPath
    ) {

        System.out.println(
                "===================================="
        );

        System.out.println(
                "PROJECT DIAGNOSTIC STARTED"
        );

        System.out.println(
                "===================================="
        );


        // =========================================
        // STEP 1 - BUILD PROJECT
        // =========================================

        ProjectBuildService.BuildResult buildResult =
                projectBuildService.buildProject(
                        projectPath
                );

        /*
         * Frontend validation is only relevant when
         * the project actually contains a frontend source directory.
         */
        Path frontendSource =
                java.nio.file.Paths
                        .get(projectPath)
                        .resolve("frontend")
                        .resolve("src")
                        .normalize();


        if (java.nio.file.Files.exists(frontendSource)
                && java.nio.file.Files.isDirectory(frontendSource)) {

            CodeValidationService.ValidationResult
                    frontendFileValidation =
                    codeValidationService
                            .validateAllFrontendFiles(
                                    projectPath
                            );


            if (!frontendFileValidation.isSuccess()) {

                System.out.println(
                        "FRONTEND SOURCE VALIDATION FAILED"
                );

                System.out.println(
                        frontendFileValidation.getOutput()
                );


                List<BuildErrorParserService.BuildError> errors =
                        buildErrorParserService.parseErrors(
                                frontendFileValidation.getOutput(),
                                projectPath
                        );


                Map<
                        String,
                        List<BuildErrorParserService.BuildError>
                        > errorsByFile =
                        new LinkedHashMap<>();


                for (
                        BuildErrorParserService.BuildError error
                        : errors
                ) {

                    errorsByFile
                            .computeIfAbsent(
                                    error.getFilePath(),
                                    key -> new ArrayList<>()
                            )
                            .add(error);
                }


                return new DiagnosticResult(
                        false,
                        errors.size(),
                        errors,
                        errorsByFile,
                        frontendFileValidation.getOutput()
                );
            }
        }

        System.out.println(
                "========== RAW GRADLE BUILD OUTPUT =========="
        );

        System.out.println(
                buildResult.getOutput()
        );

        System.out.println(
                "============================================="
        );


        /*
         * Build successful means currently
         * no compiler/build errors.
         */
        if (buildResult.isSuccess()) {

            System.out.println(
                    "PROJECT BUILD PASSED - NO BUILD ERRORS"
            );


            return new DiagnosticResult(
                    true,
                    0,
                    new ArrayList<>(),
                    new LinkedHashMap<>(),
                    buildResult.getOutput()
            );
        }


        // =========================================
        // STEP 2 - PARSE BUILD ERRORS
        // =========================================

        List<BuildErrorParserService.BuildError> errors =
                buildErrorParserService.parseErrors(
                        buildResult.getOutput(),
                        projectPath
                );


        // =========================================
        // STEP 3 - GROUP ERRORS BY FILE
        // =========================================

        Map<
                String,
                List<BuildErrorParserService.BuildError>
                > errorsByFile =
                new LinkedHashMap<>();


        for (
                BuildErrorParserService.BuildError error
                : errors
        ) {

            errorsByFile
                    .computeIfAbsent(
                            error.getFilePath(),
                            key -> new ArrayList<>()
                    )
                    .add(error);
        }


        // =========================================
        // DEBUG OUTPUT
        // =========================================

        System.out.println(
                "TOTAL BUILD ERRORS = "
                        + errors.size()
        );


        System.out.println(
                "AFFECTED FILE COUNT = "
                        + errorsByFile.size()
        );


        for (
                Map.Entry<
                        String,
                        List<BuildErrorParserService.BuildError>
                        > entry
                : errorsByFile.entrySet()
        ) {

            System.out.println(
                    "------------------------------------"
            );

            System.out.println(
                    "ERROR FILE = "
                            + entry.getKey()
            );

            System.out.println(
                    "ERROR COUNT = "
                            + entry.getValue().size()
            );


            for (
                    BuildErrorParserService.BuildError error
                    : entry.getValue()
            ) {

                System.out.println(
                        "LINE "
                                + error.getLine()
                                + " : "
                                + error.getMessage()
                );
            }
        }


        System.out.println(
                "===================================="
        );

        System.out.println(
                "PROJECT DIAGNOSTIC FINISHED"
        );

        System.out.println(
                "===================================="
        );


        return new DiagnosticResult(
                false,
                errors.size(),
                errors,
                errorsByFile,
                buildResult.getOutput()
        );
    }


    // =========================================================
    // RESULT
    // =========================================================

    public static class DiagnosticResult {

        private final boolean buildSuccessful;

        private final int totalErrors;

        private final List<
                BuildErrorParserService.BuildError
                > errors;

        private final Map<
                String,
                List<BuildErrorParserService.BuildError>
                > errorsByFile;

        private final String rawBuildOutput;


        public DiagnosticResult(
                boolean buildSuccessful,
                int totalErrors,
                List<
                        BuildErrorParserService.BuildError
                        > errors,
                Map<
                        String,
                        List<BuildErrorParserService.BuildError>
                        > errorsByFile,
                String rawBuildOutput
        ) {

            this.buildSuccessful =
                    buildSuccessful;

            this.totalErrors =
                    totalErrors;

            this.errors =
                    errors;

            this.errorsByFile =
                    errorsByFile;

            this.rawBuildOutput =
                    rawBuildOutput;
        }


        public boolean isBuildSuccessful() {
            return buildSuccessful;
        }


        public int getTotalErrors() {
            return totalErrors;
        }


        public List<
                BuildErrorParserService.BuildError
                > getErrors() {

            return errors;
        }


        public Map<
                String,
                List<BuildErrorParserService.BuildError>
                > getErrorsByFile() {

            return errorsByFile;
        }


        public String getRawBuildOutput() {
            return rawBuildOutput;
        }
    }
}