package com.aiforge.backend.service;

import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.List;

@Service
public class ErrorDependencyService {

    private final ProjectFileService projectFileService;
    private final ImportDependencyService importDependencyService;

    public ErrorDependencyService(
            ProjectFileService projectFileService,
            ImportDependencyService importDependencyService
    ) {

        this.projectFileService =
                projectFileService;

        this.importDependencyService =
                importDependencyService;
    }


    // =========================================================
    // FIND RELATED FILES FOR ERROR
    // =========================================================

    public List<String> findRelatedFiles(
            String projectPath,
            String errorFile
    ) {

        List<String> projectFiles =
                projectFileService.listProjectFiles(
                        projectPath
                );


        List<String> related =
                new ArrayList<>();


        String normalizedErrorFile =
                normalize(
                        errorFile
                );


        String actualErrorFile = null;


        // =========================================================
        // STEP 1
        // Resolve actual project file
        // =========================================================

        for (String file : projectFiles) {

            String normalized =
                    normalize(file);


            if (
                    normalized.endsWith(
                            normalizedErrorFile
                    )
                            ||
                            normalizedErrorFile.endsWith(
                                    normalized
                            )
            ) {

                actualErrorFile =
                        file;

                break;
            }
        }


        /*
         * Filename fallback.
         *
         * SAFETY:
         * Use filename-only resolution only when exactly
         * one project file has that filename.
         *
         * If multiple files share the same filename,
         * we must not guess which one caused the error.
         */
        if (actualErrorFile == null) {

            String errorFileName =
                    getFileName(
                            normalizedErrorFile
                    );

            List<String> filenameMatches =
                    new ArrayList<>();


            for (String file : projectFiles) {

                if (
                        getFileName(
                                normalize(file)
                        )
                                .equalsIgnoreCase(
                                        errorFileName
                                )
                ) {

                    filenameMatches.add(
                            file
                    );
                }
            }


            if (filenameMatches.size() == 1) {

                actualErrorFile =
                        filenameMatches.get(0);

            } else if (filenameMatches.size() > 1) {

                System.out.println(
                        "AMBIGUOUS ERROR FILE NAME = "
                                + errorFileName
                                + " | MATCHES = "
                                + filenameMatches
                );

                return related;
            }
        }

        if (actualErrorFile == null) {

            System.out.println(
                    "ERROR FILE COULD NOT BE RESOLVED = "
                            + errorFile
            );

            return related;
        }


        /*
         * Primary file always first
         */
        addUnique(
                related,
                actualErrorFile
        );


        // =========================================================
        // STEP 2
        // REAL IMPORT DEPENDENCY GRAPH
        // =========================================================

        try {

            ImportDependencyService.DependencyResult
                    dependencyResult =
                    importDependencyService
                            .findDependencies(
                                    projectPath,
                                    actualErrorFile
                            );


            /*
             * Files imported BY primary file
             */
            for (
                    String dependency
                    : dependencyResult.getImports()
            ) {

                if (related.size() >= 8) {
                    break;
                }


                addUnique(
                        related,
                        dependency
                );
            }


            /*
             * Files which import/use primary file
             */
            for (
                    String parent
                    : dependencyResult.getImportedBy()
            ) {

                if (related.size() >= 8) {
                    break;
                }


                addUnique(
                        related,
                        parent
                );
            }

        } catch (Exception e) {

            System.out.println(
                    "IMPORT DEPENDENCY ANALYSIS FAILED = "
                            + e.getMessage()
            );
        }


        // =========================================================
        // STEP 3
        // FALLBACK TEXT SEARCH
        //
        // Only if graph ne enough context nahi diya.
        // =========================================================

        if (related.size() < 3) {

            String errorFileName =
                    getFileName(
                            actualErrorFile
                    );


            String baseName =
                    removeExtension(
                            errorFileName
                    );


            for (String candidate : projectFiles) {

                if (related.size() >= 8) {
                    break;
                }


                if (related.contains(candidate)) {
                    continue;
                }


                try {

                    String content =
                            projectFileService
                                    .readProjectFile(
                                            projectPath,
                                            candidate
                                    );


                    if (
                            content != null
                                    &&
                                    (
                                            content.toLowerCase()
                                                    .contains(
                                                            errorFileName
                                                                    .toLowerCase()
                                                    )
                                                    ||
                                                    content.toLowerCase()
                                                            .contains(
                                                                    baseName
                                                                            .toLowerCase()
                                                            )
                                    )
                    ) {

                        addUnique(
                                related,
                                candidate
                        );
                    }

                } catch (Exception ignored) {
                }
            }
        }


        // =========================================================
        // STEP 4
        // HARD LIMIT
        // =========================================================

        if (related.size() > 8) {

            related =
                    new ArrayList<>(
                            related.subList(
                                    0,
                                    8
                            )
                    );
        }


        System.out.println(
                "===================================="
        );

        System.out.println(
                "ERROR DEPENDENCY TARGET = "
                        + actualErrorFile
        );

        System.out.println(
                "ERROR DEPENDENCY FILES = "
                        + related
        );

        System.out.println(
                "===================================="
        );


        return related;
    }

    // =========================================================
    // REFERENCE DETECTION
    // =========================================================

    private boolean containsReference(
            String content,
            String fileName
    ) {

        if (
                content == null
                        || content.isBlank()
        ) {

            return false;
        }


        String baseName =
                removeExtension(
                        fileName
                );


        String lower =
                content.toLowerCase();


        return
                lower.contains(
                        fileName.toLowerCase()
                )
                        ||
                        lower.contains(
                                baseName.toLowerCase()
                        );
    }


    private String removeExtension(
            String fileName
    ) {

        int dot =
                fileName.lastIndexOf('.');


        if (dot <= 0) {
            return fileName;
        }


        return fileName.substring(
                0,
                dot
        );
    }


    private String getFileName(
            String path
    ) {

        String normalized =
                normalize(path);


        int slash =
                normalized.lastIndexOf('/');


        if (slash >= 0) {

            return normalized.substring(
                    slash + 1
            );
        }


        return normalized;
    }




    private String normalize(
            String path
    ) {

        if (path == null) {
            return "";
        }


        return path
                .replace("\\", "/")
                .trim();
    }


    private void addUnique(
            List<String> files,
            String file
    ) {

        if (
                file != null
                        && !files.contains(file)
        ) {

            files.add(file);
        }
    }

}