package com.aiforge.backend.service;

import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.Comparator;

@Service
public class BatchFixPlannerService {

    private final DependencyGraphService dependencyGraphService;

    private static final Pattern MISSING_EXPORT_PRODUCER_PATTERN =
            Pattern.compile(
                    "is not exported by\\s+[\"']([^\"']+)[\"']",
                    Pattern.CASE_INSENSITIVE
            );

    private static final int MAX_EDITABLE_FILES = 6;


    public BatchFixPlannerService(
            DependencyGraphService dependencyGraphService
    ) {
        this.dependencyGraphService =
                dependencyGraphService;
    }


    // =========================================================
    // CREATE FIX BATCH
    // =========================================================

    public FixBatch createFixBatch(
            String projectPath,
            String errorFile,
            String errorMessage
    ) {

        System.out.println(
                "===================================="
        );

        System.out.println(
                "CREATING FIX BATCH"
        );

        System.out.println(
                "ERROR FILE = " + errorFile
        );


        // -----------------------------------------------------
        // STEP 1
        // Trace dependency graph around error file
        // -----------------------------------------------------

        DependencyGraphService.DependencyGraphResult graph =
                dependencyGraphService.traceAutonomous(
                        projectPath,
                        errorFile
                );


        // -----------------------------------------------------
        // STEP 2
        // Collect files that AI may inspect
        // -----------------------------------------------------

        List<String> contextFiles =
                new ArrayList<>();


        if (
                graph != null
                        && graph.getNodes() != null
        ) {

            for (
                    DependencyGraphService.DependencyNode node
                    : graph.getNodes()
            ) {

                if (node == null) {
                    continue;
                }


                String file =
                        node.getFile();


                if (
                        file != null
                                && !file.isBlank()
                                && !contextFiles.contains(file)
                ) {

                    contextFiles.add(file);
                }


                // Prevent huge AI context
                if (contextFiles.size() >= 8) {
                    break;
                }
            }
        }


        // -----------------------------------------------------
        // STEP 3
        // Error file must always be present
        // -----------------------------------------------------

        if (
                errorFile != null
                        && !errorFile.isBlank()
                        && !contextFiles.contains(errorFile)
        ) {

            contextFiles.add(
                    0,
                    errorFile
            );
        }

// -----------------------------------------------------
// STEP 4
// Define files that are actually allowed to be edited
// -----------------------------------------------------

        List<String> editableFiles =
                new ArrayList<>();


        if (
                errorFile != null
                        && !errorFile.isBlank()
        ) {

            editableFiles.add(
                    errorFile
            );
        }

// -----------------------------------------------------
// STEP 4A
// Add relevant source files from dependency graph
// -----------------------------------------------------

        if (
                graph != null
                        && graph.getNodes() != null
        ) {

            List<DependencyGraphService.DependencyNode> dependencyNodes =
                    new ArrayList<>(
                            graph.getNodes()
                    );


            dependencyNodes.sort(
                    Comparator
                            .comparingInt(
                                    this::runtimeDependencyPriority
                            )
                            .thenComparingInt(
                                    DependencyGraphService.DependencyNode::getDepth
                            )
                            .thenComparing(
                                    node ->
                                            node.getFile() == null
                                                    ? ""
                                                    : node.getFile()
                            )
            );


            for (
                    DependencyGraphService.DependencyNode node
                    : dependencyNodes
            ) {

                if (
                        node == null
                                || node.getFile() == null
                                || node.getFile().isBlank()
                ) {
                    continue;
                }


                String candidateFile =
                        node.getFile();


                if (
                        editableFiles.contains(
                                candidateFile
                        )
                ) {
                    continue;
                }


                if (
                        !isRuntimeEditableCandidate(
                                candidateFile
                        )
                ) {
                    continue;
                }


                if (
                        editableFiles.size()
                                >= MAX_EDITABLE_FILES
                ) {
                    break;
                }


                editableFiles.add(
                        candidateFile
                );


                System.out.println(
                        "RUNTIME EDITABLE DEPENDENCY = "
                                + candidateFile
                                + " | DEPTH = "
                                + node.getDepth()
                                + " | PRIORITY = "
                                + runtimeDependencyPriority(
                                node
                        )
                );
            }
        }


        // -----------------------------------------------------
        // STEP 5
        // Detect missing-export diagnostic
        // -----------------------------------------------------

        boolean missingExportError =
                errorMessage != null
                        &&
                        (
                                errorMessage.contains(
                                        "[MISSING_EXPORT]"
                                )
                                        ||
                                        errorMessage.toLowerCase()
                                                .contains(
                                                        "is not exported by"
                                                )
                        );


        System.out.println(
                "PLANNER ERROR MESSAGE = ["
                        + errorMessage
                        + "]"
        );

        System.out.println(
                "MISSING EXPORT DETECTED = "
                        + missingExportError
        );


        // -----------------------------------------------------
        // DEBUG GRAPH
        // -----------------------------------------------------

        if (
                graph != null
                        && graph.getNodes() != null
        ) {

            for (
                    DependencyGraphService.DependencyNode debugNode
                    : graph.getNodes()
            ) {

                if (debugNode == null) {
                    continue;
                }


                System.out.println(
                        "GRAPH NODE = "
                                + debugNode.getFile()
                                + " | DEPTH = "
                                + debugNode.getDepth()
                                + " | IMPORTS = "
                                + debugNode.getImports()
                );
            }
        }


        // -----------------------------------------------------
        // STEP 6
        // Extract exact producer from diagnostic
        // -----------------------------------------------------

        if (missingExportError) {

            String diagnosticProducer =
                    extractMissingExportProducer(
                            errorMessage
                    );


            System.out.println(
                    "DIAGNOSTIC PRODUCER = "
                            + diagnosticProducer
            );


            if (
                    diagnosticProducer != null
                            && !diagnosticProducer.isBlank()
            ) {

                String normalizedProducer =
                        normalizeDiagnosticPath(
                                diagnosticProducer,
                                errorFile
                        );


                System.out.println(
                        "NORMALIZED DIAGNOSTIC PRODUCER = "
                                + normalizedProducer
                );


                // -------------------------------------------------
                // STEP 7
                // Verify exact producer is a DIRECT dependency
                // -------------------------------------------------

                if (
                        graph != null
                                && graph.getNodes() != null
                ) {

                    for (
                            DependencyGraphService.DependencyNode node
                            : graph.getNodes()
                    ) {

                        if (
                                node == null
                                        || node.getDepth() != 0
                                        || node.getImports() == null
                        ) {
                            continue;
                        }


                        for (
                                String directImport
                                : node.getImports()
                        ) {

                            if (
                                    directImport == null
                                            || directImport.isBlank()
                            ) {
                                continue;
                            }


                            String normalizedDirectImport =
                                    normalizePath(
                                            directImport
                                    );


                            if (
                                    normalizedDirectImport.equals(
                                            normalizedProducer
                                    )
                                            &&
                                            contextFiles.contains(
                                                    directImport
                                            )
                                            &&
                                            !editableFiles.contains(
                                                    directImport
                                            )
                                            &&
                                            editableFiles.size()
                                                    < MAX_EDITABLE_FILES
                            ) {

                                editableFiles.add(
                                        directImport
                                );


                                System.out.println(
                                        "VERIFIED EDITABLE DEPENDENCY = "
                                                + directImport
                                );


                                // Exact producer found.
                                // Do not authorize any other import.
                                break;
                            }
                        }


                        // Depth 0 is the primary node.
                        // No reason to inspect further nodes.
                        break;
                    }
                }
            }
        }


        // -----------------------------------------------------
        // STEP 8
        // Create result
        // -----------------------------------------------------

        FixBatch batch =
                new FixBatch(
                        graph.getRootFile(),
                        errorMessage,
                        contextFiles,
                        editableFiles,
                        graph
                );


        System.out.println(
                "FIX BATCH FILES = "
                        + contextFiles
        );

        System.out.println(
                "EDITABLE FILES = "
                        + editableFiles
        );

        System.out.println(
                "===================================="
        );


        return batch;

    }


    // =========================================================
    // EXTRACT PRODUCER FROM MISSING EXPORT DIAGNOSTIC
    // =========================================================

    private String extractMissingExportProducer(
            String errorMessage
    ) {

        if (
                errorMessage == null
                        || errorMessage.isBlank()
        ) {
            return null;
        }


        Matcher matcher =
                MISSING_EXPORT_PRODUCER_PATTERN.matcher(
                        errorMessage
                );


        if (!matcher.find()) {
            return null;
        }


        String producer =
                matcher.group(1);


        if (
                producer == null
                        || producer.isBlank()
        ) {
            return null;
        }


        return producer.trim();
    }


    // =========================================================
    // NORMALIZE DIAGNOSTIC PRODUCER PATH
    // =========================================================

    private String normalizeDiagnosticPath(
            String diagnosticProducer,
            String errorFile
    ) {

        String producer =
                normalizePath(
                        diagnosticProducer
                );


        /*
         * Vite may report:
         *
         * src/components/AgentTest2.jsx
         *
         * while dependency graph stores:
         *
         * frontend/src/components/AgentTest2.jsx
         */

        if (
                producer.startsWith("src/")
                        &&
                        errorFile != null
        ) {

            String normalizedErrorFile =
                    normalizePath(
                            errorFile
                    );


            if (
                    normalizedErrorFile.startsWith(
                            "frontend/"
                    )
            ) {

                producer =
                        "frontend/" + producer;
            }
        }


        return producer;
    }

    // =========================================================
// CHECK RUNTIME EDITABLE SOURCE FILE
// =========================================================

    private boolean isRuntimeEditableCandidate(
            String file
    ) {

        if (
                file == null
                        || file.isBlank()
        ) {

            return false;
        }


        String normalized =
                normalizePath(
                        file
                ).toLowerCase();


        // Ignore tests and generated/build output
        if (
                normalized.contains(
                        "/test/"
                )
                        || normalized.startsWith(
                        "test/"
                )
                        || normalized.contains(
                        "/target/"
                )
                        || normalized.contains(
                        "/build/"
                )
                        || normalized.contains(
                        "/resources/"
                )
        ) {

            return false;
        }


        // Ignore common data-only layers
        if (
                normalized.contains(
                        "/dto/"
                )
                        || normalized.endsWith(
                        "dto.java"
                )
                        || normalized.contains(
                        "/entity/"
                )
                        || normalized.contains(
                        "/entities/"
                )
                        || normalized.contains(
                        "/model/"
                )
                        || normalized.contains(
                        "/models/"
                )
        ) {

            return false;
        }


        return normalized.endsWith(".java")
                || normalized.endsWith(".kt")
                || normalized.endsWith(".kts")
                || normalized.endsWith(".js")
                || normalized.endsWith(".jsx")
                || normalized.endsWith(".ts")
                || normalized.endsWith(".tsx")
                || normalized.endsWith(".py")
                || normalized.endsWith(".go")
                || normalized.endsWith(".cs")
                || normalized.endsWith(".rs")
                || normalized.endsWith(".php")
                || normalized.endsWith(".rb")
                || normalized.endsWith(".swift")
                || normalized.endsWith(".c")
                || normalized.endsWith(".cpp");
    }

    // =========================================================
    // NORMALIZE PATH
    // =========================================================

    private String normalizePath(
            String path
    ) {

        if (path == null) {
            return "";
        }


        String normalized =
                path.trim()
                        .replace(
                                "\\",
                                "/"
                        );


        while (
                normalized.startsWith("./")
        ) {

            normalized =
                    normalized.substring(2);
        }


        return normalized;
    }

    private int runtimeDependencyPriority(
            DependencyGraphService.DependencyNode node
    ) {

        if (
                node == null
                        || node.getFile() == null
                        || node.getFile().isBlank()
        ) {
            return 10000;
        }


        String file =
                node.getFile().toLowerCase(
                        Locale.ROOT
                );


        String relationship =
                node.getRelationship() == null
                        ? ""
                        : node.getRelationship().toUpperCase(
                        Locale.ROOT
                );


        int priority = 0;


        // =====================================================
        // RELATIONSHIP PRIORITY
        // =====================================================

        if ("ROOT".equals(relationship)) {

            priority += 0;

        } else if ("IMPORT".equals(relationship)) {

            priority += 10;

        } else if ("IMPORTED_BY".equals(relationship)) {

            priority += 25;

        } else {

            priority += 50;
        }


        // =====================================================
        // ARCHITECTURE PRIORITY
        // =====================================================

        if (
                file.contains("/controller/")
                        || file.contains("/controllers/")
                        || file.endsWith("controller.java")
                        || file.endsWith("controller.kt")
                        || file.endsWith("controller.js")
                        || file.endsWith("controller.ts")
        ) {

            priority += 10;

        } else if (
                file.contains("/service/")
                        || file.contains("/services/")
                        || file.endsWith("service.java")
                        || file.endsWith("service.kt")
        ) {

            priority += 20;

        } else if (
                file.contains("/repository/")
                        || file.contains("/repositories/")
                        || file.endsWith("repository.java")
                        || file.endsWith("repository.kt")
        ) {

            priority += 30;

        } else if (
                file.contains("/config/")
                        || file.contains("/configuration/")
                        || file.endsWith("config.java")
                        || file.endsWith("configuration.java")
        ) {

            priority += 40;

        } else if (
                file.contains("/security/")
                        || file.contains("/auth/")
                        || file.endsWith("securityconfig.java")
        ) {

            priority += 50;

        } else if (
                file.contains("/dto/")
                        || file.contains("/model/")
                        || file.contains("/entity/")
                        || file.contains("/domain/")
        ) {

            priority += 70;

        } else {

            priority += 60;
        }


        // =====================================================
        // DEPTH PENALTY
        // Closer dependency = higher priority.
        // =====================================================

        int depth =
                Math.max(
                        0,
                        node.getDepth()
                );


        priority +=
                depth * 5;


        return priority;
    }

// =========================================================
// RESULT DTO
// =========================================================

    public static class FixBatch {

        private String primaryFile;

        private String errorMessage;

        private List<String> contextFiles;

        private List<String> editableFiles;

        private DependencyGraphService.DependencyGraphResult dependencyGraph;


        public FixBatch(
                String primaryFile,
                String errorMessage,
                List<String> contextFiles,
                List<String> editableFiles
        ) {

            this(
                    primaryFile,
                    errorMessage,
                    contextFiles,
                    editableFiles,
                    null
            );
        }


        public FixBatch(
                String primaryFile,
                String errorMessage,
                List<String> contextFiles,
                List<String> editableFiles,
                DependencyGraphService.DependencyGraphResult dependencyGraph
        ) {

            this.primaryFile =
                    primaryFile;

            this.errorMessage =
                    errorMessage;

            this.contextFiles =
                    contextFiles;

            this.editableFiles =
                    editableFiles;

            this.dependencyGraph =
                    dependencyGraph;
        }


        public String getPrimaryFile() {
            return primaryFile;
        }


        public String getErrorMessage() {
            return errorMessage;
        }


        public List<String> getContextFiles() {
            return contextFiles;
        }


        public List<String> getEditableFiles() {
            return editableFiles;
        }


        public DependencyGraphService.DependencyGraphResult getDependencyGraph() {
            return dependencyGraph;
        }
    }
}