package com.aiforge.backend.service;

import com.aiforge.backend.ai.Content;
import com.aiforge.backend.ai.Part;
import com.aiforge.backend.ai.provider.AIProviderManager;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.HashSet;
import java.util.Set;

import com.aiforge.backend.ai.router.AITaskType;


@Service
public class BatchFixExecutorService {

    private final AIProviderManager aiProviderManager;


    public BatchFixExecutorService(
            AIProviderManager aiProviderManager
    ) {

        this.aiProviderManager =
                aiProviderManager;
    }

    // =========================================================
    // CREATE MULTI FILE FIX PROPOSAL
    // =========================================================
    public BatchFixProposal createProposal(
            BatchFixContextService.BatchContext context
    ) {

        return createProposal(
                context,
                ""
        );
    }


// =========================================================
// CREATE MULTI FILE FIX PROPOSAL WITH VERIFIED DIAGNOSIS
// =========================================================

    public BatchFixProposal createProposal(
            BatchFixContextService.BatchContext context,
            String verifiedDiagnosisContext
    ) {

        if (context == null) {

            throw new RuntimeException(
                    "Batch context is required."
            );
        }


        String projectContext =
                buildProjectContext(
                        context
                );


        String projectInventoryContext =
                buildProjectInventoryContext(
                        context
                );


        String prompt = """
You are AIForge Studio Multi-File Code Agent.

A compiler/runtime issue has been detected.

PRIMARY ERROR FILE:

%s

ERROR:

%s

VERIFIED PROJECT DIAGNOSIS:

%s
        EDITABLE FILES:
                
             %s
           EDITABLE FILE RELEVANCE:
                
%s

DEPENDENCY RELATIONSHIPS:

%s

PROJECT INVENTORY:

%s

RELATED SAFE PROJECT FILES:

%s

Your job is to determine the ROOT CAUSE
and propose the smallest safe set of file edits.

IMPORTANT RULES:

- Analyze relationships between all provided files.
- Use the PROJECT INVENTORY to understand the overall project structure.
- The PROJECT INVENTORY is architectural/project-wide context.
- Do not edit unrelated files.
- Prefer fixing the root cause instead of symptoms.
- RELATED SAFE PROJECT FILES are diagnostic context only.
- Only files explicitly listed in EDITABLE FILES may be modified.
- Never return EDIT_FILE for a file that is not listed in EDITABLE FILES.
- If the root cause requires changing a file that is not in EDITABLE FILES,
  return NO edits instead of modifying an unauthorized file.
- You may modify multiple files when they are explicitly included in EDITABLE FILES. Never modify a file outside EDITABLE FILES.
- Never request, reveal, invent or insert API keys, passwords, tokens,
  credentials or private secrets.
- Preserve every [REDACTED] value exactly.
- Return COMPLETE corrected file content.
- Do not return markdown.
- Do not use ``` code fences.
- Do not add explanation outside the required format.
- VERIFIED PROJECT DIAGNOSIS is evidence that has already passed
  AIForge Studio's project-level evidence verification.
- Treat VERIFIED PROJECT DIAGNOSIS as the primary logical defect to inspect.
- Re-check the supplied source code before editing.
- Fix the verified root cause when it is still present.
- Do not create a different defect merely because the compiler/runtime
  error text suggests another change.
- If the verified defect is no longer present in the supplied source,
  return NO_EDITS.
- The reported error may be stale, incomplete or incorrect.
- First verify the reported error against the provided source code.
- Never invent a root cause merely to satisfy the error message.
- If the provided code already proves that the reported issue is resolved,
  propose NO edits.
- Do not replace valid named imports with namespace imports unless the
  provided code proves that the named export does not exist.
- Every proposed edit must be supported by concrete evidence in the
  provided source code.
- Prefer NO EDIT over a speculative edit.
- Preserve existing public APIs, exported function names, method names,
  endpoint contracts and component interfaces whenever possible.
- If one producer/exported API was accidentally renamed but existing
  consumers still expect the original established name, prefer restoring
  the producer's original public API instead of modifying every consumer.
- When deciding which file to edit, consider blast radius.
  Prefer the fix that changes the fewest existing callers.
- Do not adapt correct consumers to a newly broken producer API unless
  the user explicitly requested an API rename.
- For import/export mismatches, inspect both the importer and exporter
  and preserve the established contract whenever it can be determined
  from the provided code.

PROJECT ARCHITECTURE PRESERVATION:
- When modifying an existing project, follow the project's visible architecture
  and layer responsibilities.
- Do not move business logic, repository operations, filtering, persistence,
  validation, or database-related logic into another layer when the project
  already has a corresponding service/repository layer.
- For controller requests, prefer delegating business operations to the existing
  service layer.
- For service operations, prefer using existing repository methods when they
  already provide the required operation.
- If the user explicitly requests changes in multiple layers, every requested
  layer must be evaluated and modified when necessary.
- Do not satisfy a multi-layer request by implementing the entire operation
  inside only one layer.
- Before finishing, verify that the changed files and call chain match the
  existing project architecture.

Before proposing edits, determine:

1. Which file introduced the defect.
2. Which files are merely affected by that defect.
3. Prefer editing the file that introduced the defect.
                RETURN EXACTLY THIS FORMAT:
                
                   ROOT_CAUSE=<short reason>
                
                   EDIT_FILE=<exact path from EDITABLE FILES>
                   <<<CONTENT
                   complete corrected file content
                   CONTENT>>>
                
                   EDIT_FILE=<exact path from EDITABLE FILES>
                   <<<CONTENT
                   complete corrected file content
                   CONTENT>>>
                
                   END

RULES FOR RESPONSE FORMAT:

- If no change is required, return NO_EDITS and do not return any EDIT_FILE block.
- Return one or more EDIT_FILE blocks only for files that actually require changes.
- Return at most 6 EDIT_FILE blocks.
- Every EDIT_FILE must exactly match one path listed in EDITABLE FILES.
- Do not edit or return files that are not in EDITABLE FILES.
- Prefer the smallest correct set of files required to fix the root cause.
- If only one file requires modification, return only one EDIT_FILE block.
- The line immediately after EDIT_FILE must be exactly <<<CONTENT
- The closing marker must be exactly CONTENT>>>
- Each EDIT_FILE block must contain the complete corrected file content.
- Do not return partial file content.
- Do not merge multiple files into one EDIT_FILE block.
- Do not use markdown code fences.
- After the final EDIT_FILE block, return exactly:
END

IMPORTANT:

The error description is diagnostic evidence, not guaranteed truth.
Validate it against the provided source code before proposing any change.
""".formatted(
                context.getPrimaryFile(),
                context.getErrorMessage(),
                verifiedDiagnosisContext,
                context.getEditableFiles(),
                buildEditableFileRelevance(context),
                buildDependencyRelationshipContext(context),
                projectInventoryContext,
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
                        AITaskType.PROJECT_ERROR_FIX
                );


        System.out.println(
                "===================================="
        );

        System.out.println(
                "BATCH FIX AI RESPONSE"
        );

        System.out.println(
                response
        );

        System.out.println(
                "===================================="
        );


        return parseProposal(
                response,
                context
        );
    }


    // =========================================================
    // BUILD PROJECT INVENTORY CONTEXT
    // =========================================================

    private String buildProjectInventoryContext(
            BatchFixContextService.BatchContext context
    ) {

        if (
                context == null
                        || context.getProjectInventory() == null
        ) {

            return "Project inventory is not available.";
        }


        ProjectInventoryService.ProjectInventory inventory =
                context.getProjectInventory();


        StringBuilder builder =
                new StringBuilder();


        builder
                .append("PROJECT PATH: ")
                .append(
                        inventory.getProjectPath()
                                == null
                                ? ""
                                : inventory.getProjectPath()
                )
                .append("\n");


        builder
                .append("PROJECT TYPE: ")
                .append(
                        inventory.getProjectType()
                                == null
                                ? "UNKNOWN"
                                : inventory.getProjectType()
                )
                .append("\n");


        builder
                .append("INVENTORY SUCCESS: ")
                .append(
                        inventory.isSuccess()
                )
                .append("\n");


        builder
                .append("TOTAL PROJECT FILES: ")
                .append(
                        inventory.getFiles() == null
                                ? 0
                                : inventory.getFiles().size()
                )
                .append("\n");


        builder
                .append("TOTAL SOURCE FILES: ")
                .append(
                        inventory.getSourceFiles() == null
                                ? 0
                                : inventory.getSourceFiles().size()
                )
                .append("\n");


        builder
                .append("BUILD FILES: ")
                .append(
                        inventory.getBuildFiles() == null
                                ? List.of()
                                : inventory.getBuildFiles()
                )
                .append("\n");


        builder
                .append("FILE EXTENSIONS: ")
                .append(
                        inventory.getExtensionCounts() == null
                                ? Map.of()
                                : inventory.getExtensionCounts()
                )
                .append("\n");


        // =====================================================
        // SOURCE FILE MAP
        //
        // Keep prompt size controlled while giving the AI
        // project-wide source awareness.
        // =====================================================

        builder
                .append("\nPROJECT SOURCE FILES:\n");


        if (
                inventory.getSourceFiles() != null
                        && !inventory.getSourceFiles().isEmpty()
        ) {

            int maxSourceFilesForPrompt =
                    Math.min(
                            300,
                            inventory.getSourceFiles().size()
                    );


            for (
                    int i = 0;
                    i < maxSourceFilesForPrompt;
                    i++
            ) {

                String sourceFile =
                        inventory.getSourceFiles().get(i);


                if (
                        sourceFile == null
                                || sourceFile.isBlank()
                ) {

                    continue;
                }


                builder
                        .append("- ")
                        .append(
                                sourceFile
                        )
                        .append("\n");
            }


            if (
                    inventory.getSourceFiles().size()
                            > maxSourceFilesForPrompt
            ) {

                builder
                        .append(
                                "... "
                        )
                        .append(
                                inventory.getSourceFiles().size()
                                        - maxSourceFilesForPrompt
                        )
                        .append(
                                " additional source files are present but omitted from this prompt.\n"
                        );
            }

        } else {

            builder.append(
                    "No source files detected.\n"
            );
        }


        // =====================================================
        // BUILD FILE MAP
        // =====================================================

        builder
                .append("\nPROJECT BUILD FILES:\n");


        if (
                inventory.getBuildFiles() != null
                        && !inventory.getBuildFiles().isEmpty()
        ) {

            for (
                    String buildFile
                    : inventory.getBuildFiles()
            ) {

                if (
                        buildFile == null
                                || buildFile.isBlank()
                ) {

                    continue;
                }


                builder
                        .append("- ")
                        .append(
                                buildFile
                        )
                        .append("\n");
            }

        } else {

            builder.append(
                    "No build files detected.\n"
            );
        }


        return builder.toString();
    }


    // =========================================================
    // BUILD SAFE PROJECT CONTEXT
    // =========================================================

    private String buildProjectContext(
            BatchFixContextService.BatchContext context
    ) {

        StringBuilder builder =
                new StringBuilder();


        if (context.getFiles() == null) {

            return "";
        }


        for (
                BatchFixContextService.FileContext file
                : context.getFiles()
        ) {

            builder
                    .append(
                            "\n====================================\n"
                    )
                    .append(
                            "FILE: "
                    )
                    .append(
                            file.getFilePath()
                    )
                    .append(
                            "\n====================================\n"
                    )
                    .append(
                            file.getContent()
                    )
                    .append(
                            "\n"
                    );
        }


        return builder.toString();
    }


    // =========================================================
    // PARSE AI RESPONSE
    // =========================================================

    private BatchFixProposal parseProposal(
            String response,
            BatchFixContextService.BatchContext context
    ) {

        if (
                response == null
                        || response.isBlank()
        ) {

            throw new RuntimeException(
                    "AI returned empty batch fix proposal."
            );
        }


        // =====================================================
        // BUILD ALLOWED FILE MAP
        //
        // normalized path -> original path
        // =====================================================

        Map<String, String> allowedFiles =
                new java.util.LinkedHashMap<>();


        // =====================================================
        // STRICT EDIT PERMISSION
        //
        // Only files explicitly authorized by the planner
        // may be modified.
        // =====================================================

        List<String> editableFiles =
                context.getEditableFiles();


        if (
                editableFiles == null
                        || editableFiles.isEmpty()
        ) {

            throw new RuntimeException(
                    "No editable files were authorized for this fix."
            );
        }


        for (
                String editableFile
                : editableFiles
        ) {

            if (
                    editableFile == null
                            || editableFile.isBlank()
            ) {

                continue;
            }


            String normalizedEditableFile =
                    normalizePath(
                            editableFile
                    );


            allowedFiles.put(
                    normalizedEditableFile,
                    editableFile
            );
        }


        if (allowedFiles.isEmpty()) {

            throw new RuntimeException(
                    "No valid editable files were authorized for this fix."
            );
        }


        String rootCause =
                "";


        List<FileEditProposal> edits =
                new ArrayList<>();

        Set<String> proposedFilePaths =
                new HashSet<>();


        String[] lines =
                response.split("\\R");


        // =====================================================
        // PARSE RESPONSE
        // =====================================================

        for (
                int i = 0;
                i < lines.length;
                i++
        ) {

            String line =
                    lines[i].trim();


            // =================================================
            // ROOT CAUSE
            // =================================================

            if (
                    line.toUpperCase()
                            .startsWith(
                                    "ROOT_CAUSE="
                            )
            ) {

                rootCause =
                        line.substring(
                                "ROOT_CAUSE=".length()
                        ).trim();

                continue;
            }


            // =================================================
            // FILE EDIT
            // =================================================

            if (
                    line.startsWith(
                            "EDIT_FILE="
                    )
            ) {

                /*
                 * Path returned by AI.
                 */

                String requestedFilePath =
                        line.substring(
                                "EDIT_FILE=".length()
                        ).trim();


                if (
                        requestedFilePath.isBlank()
                ) {

                    throw new RuntimeException(
                            "AI returned empty EDIT_FILE path."
                    );
                }


                /*
                 * Normalize AI path.
                 */

                String normalizedRequestedPath =
                        normalizePath(
                                requestedFilePath
                        );

                if (isUnsafeFilePath(requestedFilePath)) {

                    throw new RuntimeException(
                            "AI attempted to use an unsafe file path: "
                                    + requestedFilePath
                    );
                }

                // =============================================
                // DEBUG AI FILE PATH
                // =============================================

                System.out.println(
                        "PARSED EDIT_FILE = ["
                                + requestedFilePath
                                + "]"
                );


                System.out.println(
                        "NORMALIZED EDIT_FILE = ["
                                + normalizedRequestedPath
                                + "]"
                );


                System.out.println(
                        "ALLOWED FILES = "
                                + allowedFiles.keySet()
                );


                // =============================================
                // SECURITY CHECK
                // =============================================

                if (
                        !allowedFiles.containsKey(
                                normalizedRequestedPath
                        )
                ) {

                    throw new RuntimeException(
                            "AI attempted to edit unauthorized file: "
                                    + requestedFilePath
                    );
                }


                /*
                 * IMPORTANT:
                 *
                 * AI path ko directly use nahi karenge.
                 * Context me jo original authorized path tha
                 * wahi use karenge.
                 */

                String filePath =
                        allowedFiles.get(
                                normalizedRequestedPath
                        );

                if (!proposedFilePaths.add(normalizedRequestedPath)) {

                    throw new RuntimeException(
                            "AI proposed duplicate edit for file: "
                                    + requestedFilePath
                    );
                }


                // =============================================
                // READ CONTENT BLOCK
                // =============================================

                StringBuilder content =
                        new StringBuilder();


                /*
                 * Move after EDIT_FILE line.
                 */

                i++;


                /*
                 * Find opening content marker.
                 *
                 * Supports:
                 * <<<CONTENT
                 * <<< CONTENT
                 * \<<<CONTENT
                 * and harmless spacing variations.
                 */

                while (
                        i < lines.length
                                &&
                                !isContentOpeningMarker(
                                        lines[i]
                                )
                ) {

                    i++;
                }


                if (i >= lines.length) {

                    throw new RuntimeException(
                            "Missing content block for "
                                    + filePath
                    );
                }


                /*
                 * Move to actual file content.
                 */

                i++;


                boolean closingMarkerFound =
                        false;


                /*
                 * Read until closing marker.
                 */

                while (
                        i < lines.length
                ) {

                    String currentLine =
                            lines[i];


                    if (
                            isContentClosingMarker(
                                    currentLine
                            )
                    ) {

                        closingMarkerFound =
                                true;

                        break;
                    }


                    content
                            .append(
                                    currentLine
                            )
                            .append(
                                    "\n"
                            );


                    i++;
                }


                if (!closingMarkerFound) {

                    throw new RuntimeException(
                            "Missing closing CONTENT>>> marker for "
                                    + filePath
                    );
                }


                // =============================================
                // CONTENT VALIDATION
                // =============================================

                if (
                        content.toString()
                                .isBlank()
                ) {

                    throw new RuntimeException(
                            "AI returned empty content for "
                                    + filePath
                    );
                }


                // =============================================
                // SAVE EDIT
                // =============================================

                edits.add(
                        new FileEditProposal(
                                filePath,
                                content.toString()
                                        .trim()
                        )
                );


                // =============================================
                // SAFETY LIMIT
                // =============================================

                int maxAllowedEdits =
                        Math.min(
                                6,
                                allowedFiles.size()
                        );


                if (
                        edits.size() > maxAllowedEdits
                ) {

                    throw new RuntimeException(
                            "AI proposed too many file edits. "
                                    + "Maximum allowed for this fix: "
                                    + maxAllowedEdits
                    );
                }
            }
        }


        return new BatchFixProposal(
                rootCause,
                edits
        );
    }


    private String buildEditableFileRelevance(
            BatchFixContextService.BatchContext context
    ) {

        if (
                context == null
                        || context.getEditableFiles() == null
                        || context.getEditableFiles().isEmpty()
        ) {
            return "No editable files were authorized.";
        }


        StringBuilder builder =
                new StringBuilder();


        for (
                String file
                : context.getEditableFiles()
        ) {

            if (
                    file == null
                            || file.isBlank()
            ) {
                continue;
            }


            String normalized =
                    file.toLowerCase(
                            Locale.ROOT
                    );


            String role;


            if (
                    normalized.contains("/controller/")
                            || normalized.contains("/controllers/")
                            || normalized.endsWith("controller.java")
                            || normalized.endsWith("controller.kt")
                            || normalized.endsWith("controller.js")
                            || normalized.endsWith("controller.ts")
            ) {

                role =
                        "Controller/API layer";

            } else if (
                    normalized.contains("/service/")
                            || normalized.contains("/services/")
                            || normalized.endsWith("service.java")
                            || normalized.endsWith("service.kt")
            ) {

                role =
                        "Service/business layer";

            } else if (
                    normalized.contains("/repository/")
                            || normalized.contains("/repositories/")
                            || normalized.endsWith("repository.java")
                            || normalized.endsWith("repository.kt")
            ) {

                role =
                        "Repository/data-access layer";

            } else if (
                    normalized.contains("/config/")
                            || normalized.contains("/configuration/")
                            || normalized.endsWith("config.java")
                            || normalized.endsWith("configuration.java")
            ) {

                role =
                        "Configuration layer";

            } else if (
                    normalized.contains("/security/")
                            || normalized.contains("/auth/")
                            || normalized.contains("securityconfig")
            ) {

                role =
                        "Security/authentication layer";

            } else if (
                    normalized.contains("/dto/")
                            || normalized.contains("/model/")
                            || normalized.contains("/entity/")
                            || normalized.contains("/domain/")
            ) {

                role =
                        "Data/model/domain layer";

            } else {

                role =
                        "Application source file";
            }


            builder
                    .append("FILE = ")
                    .append(file)
                    .append(" | ROLE = ")
                    .append(role)
                    .append("\n");
        }


        return builder.toString();
    }

    // =========================================================
    // CONTENT MARKER HELPERS
    // =========================================================

    private boolean isContentOpeningMarker(String line) {
        String normalized = normalizeContentMarker(line);
        return normalized.equals("<<<CONTENT");
    }


    private boolean isContentClosingMarker(
            String line
    ) {

        String normalized =
                normalizeContentMarker(
                        line
                );


        return normalized.equals(
                "CONTENT>>>"
        )
                || normalized.equals(
                ">>>"
        )
                || normalized.equals(
                "CONTENT>>>END"
        )
                || normalized.equals(
                ">>>END"
        );
    }

    private String normalizeContentMarker(
            String line
    ) {

        if (line == null) {

            return "";
        }


        return line
                .replace("\\", "")
                .replace(
                        "\uFEFF",
                        ""
                )
                .replace(
                        "\u200B",
                        ""
                )
                .trim()
                .toUpperCase(
                        Locale.ROOT
                )
                .replaceAll(
                        "\\s+",
                        ""
                );
    }

    private String buildDependencyRelationshipContext(
            BatchFixContextService.BatchContext context
    ) {

        if (
                context == null
                        || context.getProjectInventory() == null
                        || context.getPrimaryFile() == null
                        || context.getPrimaryFile().isBlank()
        ) {
            return "Dependency relationship information is not available.";
        }

        DependencyGraphService.DependencyGraphResult graph =
                context.getDependencyGraph();


        if (
                graph == null
                        || graph.getNodes() == null
                        || graph.getNodes().isEmpty()
        ) {

            System.out.println("====================================");
            System.out.println("DEPENDENCY GRAPH CONTEXT RECEIVED");
            System.out.println("GRAPH NOT AVAILABLE");
            System.out.println("====================================");

            return "No dependency relationships were discovered.";
        }


        System.out.println("====================================");
        System.out.println("DEPENDENCY GRAPH CONTEXT RECEIVED");
        System.out.println(
                "GRAPH ROOT = "
                        + graph.getRootFile()
        );
        System.out.println(
                "GRAPH DEPTH = "
                        + graph.getDepth()
        );
        System.out.println(
                "GRAPH NODE COUNT = "
                        + graph.getNodes().size()
        );
        System.out.println("====================================");


        StringBuilder builder =
                new StringBuilder();


        for (
                DependencyGraphService.DependencyNode node
                : graph.getNodes()
        ) {

            if (
                    node == null
                            || node.getFile() == null
                            || node.getFile().isBlank()
            ) {
                continue;
            }


            boolean authorized =
                    context.getEditableFiles() != null
                            && context.getEditableFiles()
                            .contains(node.getFile());


            if (
                    !authorized
                            && !node.getFile().equals(
                            context.getPrimaryFile()
                    )
            ) {
                continue;
            }


            builder
                    .append("FILE = ")
                    .append(node.getFile())
                    .append(" | RELATIONSHIP = ")
                    .append(node.getRelationship())
                    .append(" | DEPTH = ")
                    .append(node.getDepth())
                    .append("\n");
        }


        if (builder.length() == 0) {

            return "No authorized dependency relationships were discovered.";
        }


        return builder.toString();
    }

    private boolean isUnsafeFilePath(
            String path
    ) {

        if (
                path == null
                        || path.isBlank()
        ) {

            return true;
        }

        String normalized =
                path.replace("\\", "/")
                        .trim();


        /*
         * Absolute Windows path:
         *
         * C:/...
         */
        if (
                normalized.matches(
                        "^[A-Za-z]:/.*"
                )
        ) {

            return true;
        }


        /*
         * Unix/Linux absolute path.
         */
        if (normalized.startsWith("/")) {

            return true;
        }


        /*
         * Parent-directory traversal.
         *
         * Examples:
         * ../file.java
         * folder/../../file.java
         */
        String[] segments =
                normalized.split("/");

        for (String segment : segments) {

            if ("..".equals(segment)) {

                return true;
            }
        }


        return false;
    }


    // =========================================================
    // PATH NORMALIZATION
    // =========================================================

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
    // RESULT
    // =========================================================

    public static class BatchFixProposal {

        private final String rootCause;

        private final List<FileEditProposal> edits;


        public BatchFixProposal(
                String rootCause,
                List<FileEditProposal> edits
        ) {

            this.rootCause =
                    rootCause;

            this.edits =
                    edits;
        }


        public String getRootCause() {

            return rootCause;
        }


        public List<FileEditProposal> getEdits() {

            return edits;
        }
    }


    // =========================================================
    // SINGLE FILE EDIT
    // =========================================================

    public static class FileEditProposal {

        private final String filePath;

        private final String correctedContent;

        private final String expectedCurrentHash;


        public FileEditProposal(
                String filePath,
                String correctedContent
        ) {
            this(filePath, correctedContent, null);
        }

        public FileEditProposal(
                String filePath,
                String correctedContent,
                String expectedCurrentHash
        ) {

            this.filePath =
                    filePath;

            this.correctedContent =
                    correctedContent;

            this.expectedCurrentHash =
                    expectedCurrentHash;
        }


        public String getFilePath() {

            return filePath;
        }


        public String getCorrectedContent() {

            return correctedContent;
        }

        public String getExpectedCurrentHash() {

            return expectedCurrentHash;
        }
    }
}