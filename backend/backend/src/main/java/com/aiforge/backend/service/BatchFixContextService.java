package com.aiforge.backend.service;

import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.List;
import java.util.HashSet;
import java.util.Set;

@Service
public class BatchFixContextService {

    private final ProjectFileService projectFileService;
    private final ProjectInventoryService projectInventoryService;
    private static final int MAX_SAFE_CONTEXT_FILES = 10;

    private static final int MAX_SAFE_CONTEXT_CHARS = 16000;

    public BatchFixContextService(
            ProjectFileService projectFileService,
            ProjectInventoryService projectInventoryService
    ) {

        this.projectFileService =
                projectFileService;

        this.projectInventoryService =
                projectInventoryService;
    }


    // =========================================================
    // BUILD CONTEXT
    // =========================================================

    public BatchContext buildContext(
            String projectPath,
            BatchFixPlannerService.FixBatch batch
    ) {

        System.out.println(
                "===================================="
        );

        System.out.println(
                "BUILDING BATCH FIX CONTEXT"
        );


        List<FileContext> files =
                new ArrayList<>();

        Set<String> loadedFiles =
                new HashSet<>();

        int safeContextFilesLoaded = 0;

        // =====================================================
        // PROJECT INVENTORY
        // =====================================================

        ProjectInventoryService.ProjectInventory
                projectInventory =
                projectInventoryService.analyzeProject(
                        projectPath
                );


        System.out.println(
                "===================================="
        );

        System.out.println(
                "PROJECT INVENTORY CONTEXT"
        );

        System.out.println(
                "INVENTORY SUCCESS = "
                        + projectInventory.isSuccess()
        );

        System.out.println(
                "PROJECT TYPE = "
                        + projectInventory.getProjectType()
        );

        System.out.println(
                "TOTAL PROJECT FILES = "
                        + projectInventory
                        .getFiles()
                        .size()
        );

        System.out.println(
                "TOTAL SOURCE FILES = "
                        + projectInventory
                        .getSourceFiles()
                        .size()
        );

        System.out.println(
                "BUILD FILES = "
                        + projectInventory
                        .getBuildFiles()
        );

        System.out.println(
                "FILE EXTENSIONS = "
                        + projectInventory
                        .getExtensionCounts()
        );

        if (
                !projectInventory.isSuccess()
        ) {

            System.out.println(
                    "PROJECT INVENTORY ERROR = "
                            + projectInventory.getError()
            );
        }

        System.out.println(
                "===================================="
        );

        System.out.println("====================================");
        System.out.println("BATCH DEPENDENCY GRAPH HANDOFF");
        System.out.println(
                "BATCH GRAPH = "
                        + (
                        batch.getDependencyGraph() == null
                                ? "NULL"
                                : "AVAILABLE"
                )
        );

        if (batch.getDependencyGraph() != null) {

            System.out.println(
                    "BATCH GRAPH ROOT = "
                            + batch.getDependencyGraph().getRootFile()
            );

            System.out.println(
                    "BATCH GRAPH DEPTH = "
                            + batch.getDependencyGraph().getDepth()
            );

            System.out.println(
                    "BATCH GRAPH NODES = "
                            + (
                            batch.getDependencyGraph().getNodes() == null
                                    ? 0
                                    : batch.getDependencyGraph().getNodes().size()
                    )
            );
        }

        System.out.println("====================================");


        // =====================================================
        // EMPTY / INVALID BATCH
        // =====================================================

        if (
                batch == null
                        || batch.getContextFiles() == null
        ) {

            return new BatchContext(
                    null,
                    null,
                    files,
                    new ArrayList<>(),
                    projectInventory,
                    null
            );
        }


        // =====================================================
        // READ EVERY CONTEXT FILE
        // =====================================================

        for (String filePath : batch.getContextFiles()) {

            if (
                    filePath == null
                            || filePath.isBlank()
            ) {
                continue;
            }


            boolean editableFile =
                    batch.getEditableFiles() != null
                            && batch.getEditableFiles().contains(
                            filePath
                    );


            if (
                    !editableFile
                            && safeContextFilesLoaded
                            >= MAX_SAFE_CONTEXT_FILES
            ) {

                System.out.println(
                        "SAFE CONTEXT FILE LIMIT REACHED = "
                                + MAX_SAFE_CONTEXT_FILES
                );

                continue;
            }


            try {

                String content =
                        projectFileService.readProjectFile(
                                projectPath,
                                filePath
                        );


                if (!editableFile) {

                    content =
                            limitSafeContextContent(
                                    content
                            );

                    safeContextFilesLoaded++;
                }


                files.add(
                        new FileContext(
                                filePath,
                                content
                        )
                );

                loadedFiles.add(
                        normalizeFileKey(
                                filePath
                        )
                );


                System.out.println(
                        editableFile
                                ? "EDITABLE CONTEXT FILE LOADED = "
                                + filePath
                                : "SAFE CONTEXT FILE LOADED = "
                                + filePath
                );

            } catch (Exception e) {

                System.out.println(
                        "FAILED TO LOAD CONTEXT FILE = "
                                + filePath
                                + " | "
                                + e.getMessage()
                );
            }
        }

        // =========================================================
// LOAD ALL AUTHORIZED EDITABLE FILES
// Every file the AI is allowed to modify must have
// its actual source content available in the context.
// =========================================================

        if (
                batch.getEditableFiles() != null
                        && !batch.getEditableFiles().isEmpty()
        ) {

            for (
                    String editableFile
                    : batch.getEditableFiles()
            ) {

                if (
                        editableFile == null
                                || editableFile.isBlank()
                ) {
                    continue;
                }


                if (
                        loadedFiles.contains(
                                normalizeFileKey(
                                        editableFile
                                )
                        )
                ) {
                    continue;
                }


                try {

                    String content =
                            projectFileService.readProjectFile(
                                    projectPath,
                                    editableFile
                            );


                    files.add(
                            new FileContext(
                                    editableFile,
                                    content
                            )
                    );


                    loadedFiles.add(
                            normalizeFileKey(
                                    editableFile
                            )
                    );


                    System.out.println(
                            "EDITABLE FILE CONTENT LOADED = "
                                    + editableFile
                    );

                } catch (Exception e) {

                    System.out.println(
                            "FAILED TO LOAD EDITABLE FILE = "
                                    + editableFile
                                    + " | "
                                    + e.getMessage()
                    );
                }
            }
        }


        System.out.println(
                "TOTAL CONTEXT FILES = "
                        + files.size()
        );

        System.out.println(
                "===================================="
        );


        // =====================================================
        // FINAL BATCH CONTEXT
        // =====================================================
        return new BatchContext(
                batch.getPrimaryFile(),
                batch.getErrorMessage(),
                files,
                batch.getEditableFiles() == null
                        ? new ArrayList<>()
                        : new ArrayList<>(batch.getEditableFiles()),
                projectInventory,
                batch.getDependencyGraph()
        );
    }


    // =========================================================
    // BATCH CONTEXT RESULT
    // =========================================================

    public static class BatchContext {

        private String primaryFile;

        private String errorMessage;

        private List<FileContext> files;

        private List<String> editableFiles;

        private ProjectInventoryService.ProjectInventory
                projectInventory;

        private DependencyGraphService.DependencyGraphResult dependencyGraph;


        public BatchContext(
                String primaryFile,
                String errorMessage,
                List<FileContext> files,
                List<String> editableFiles,
                ProjectInventoryService.ProjectInventory projectInventory,
                DependencyGraphService.DependencyGraphResult dependencyGraph
        ) {

            this.primaryFile =
                    primaryFile;

            this.errorMessage =
                    errorMessage;

            this.files =
                    files;

            this.editableFiles =
                    editableFiles;

            this.projectInventory =
                    projectInventory;

            this.dependencyGraph =
                    dependencyGraph;
        }

        public DependencyGraphService.DependencyGraphResult getDependencyGraph() {
            return dependencyGraph;
        }


        public String getPrimaryFile() {

            return primaryFile;
        }


        public String getErrorMessage() {

            return errorMessage;
        }


        public List<FileContext> getFiles() {

            return files;
        }


        public List<String> getEditableFiles() {

            return editableFiles;
        }


        public ProjectInventoryService.ProjectInventory
        getProjectInventory() {

            return projectInventory;
        }
    }


    // =========================================================
    // SINGLE FILE CONTEXT
    // =========================================================

    public static class FileContext {

        private String filePath;

        private String content;


        public FileContext(
                String filePath,
                String content
        ) {

            this.filePath =
                    filePath;

            this.content =
                    content;
        }


        public String getFilePath() {

            return filePath;
        }


        public String getContent() {

            return content;
        }
    }
    private String limitSafeContextContent(
            String content
    ) {

        if (
                content == null
                        || content.isBlank()
        ) {
            return content;
        }


        if (
                content.length()
                        <= MAX_SAFE_CONTEXT_CHARS
        ) {
            return content;
        }


        return content.substring(
                0,
                MAX_SAFE_CONTEXT_CHARS
        )
                + "\n\n[SAFE CONTEXT TRUNCATED BY AIForge]";
    }

    private String normalizeFileKey(
            String filePath
    ) {

        if (
                filePath == null
                        || filePath.isBlank()
        ) {
            return "";
        }

        return filePath
                .replace("\\", "/")
                .trim()
                .toLowerCase();
    }
}