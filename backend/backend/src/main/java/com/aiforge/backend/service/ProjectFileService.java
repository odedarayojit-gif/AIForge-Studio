package com.aiforge.backend.service;

import org.springframework.stereotype.Service;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.stream.Stream;

@Service
public class ProjectFileService {

    private final SecretProtectionService secretProtectionService;

    private static final Set<String> ALLOWED_EXTENSIONS =
            Set.of(
                    "java",
                    "js",
                    "jsx",
                    "ts",
                    "tsx",
                    "json",
                    "html",
                    "css",
                    "scss",
                    "xml",
                    "md",
                    "sql",
                    "properties",
                    "yml",
                    "yaml"
            );


    private static final Set<String> BLOCKED_DIRECTORIES =
            Set.of(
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
            );


    public ProjectFileService(
            SecretProtectionService secretProtectionService
    ) {

        this.secretProtectionService =
                secretProtectionService;
    }


    // =========================================================
    // LIST PROJECT FILES
    // =========================================================

    public List<String> listProjectFiles(
            String projectPath
    ) {

        Path root =
                normalizeProjectPath(
                        projectPath
                );


        List<String> files =
                new ArrayList<>();


        try (
                Stream<Path> paths =
                        Files.walk(root)
        ) {

            paths
                    .filter(
                            Files::isRegularFile
                    )

                    .filter(
                            path ->
                                    !isInsideBlockedDirectory(
                                            root,
                                            path
                                    )
                    )

                    .filter(
                            path -> {

                                try {

                                    Path realPath =
                                            path.toRealPath();

                                    return realPath.startsWith(root)
                                            && !isInsideBlockedDirectory(
                                            root,
                                            realPath
                                    );

                                } catch (IOException e) {

                                    return false;
                                }
                            }
                    )

                    .filter(
                            this::hasAllowedExtension
                    )
                    .filter(
                            secretProtectionService
                                    ::isFileAllowed
                    )
                    .forEach(
                            path -> {

                                files.add(
                                        root
                                                .relativize(path)
                                                .toString()
                                                .replace("\\", "/")
                                );
                            }
                    );

        } catch (IOException e) {

            throw new RuntimeException(
                    "Failed to scan project files: "
                            + e.getMessage(),
                    e
            );
        }


        return files;
    }


    // =========================================================
    // READ ONE PROJECT FILE
    // =========================================================

    public String readProjectFile(
            String projectPath,
            String relativeFilePath
    ) {

        Path root =
                normalizeProjectPath(
                        projectPath
                );

        if (
                relativeFilePath == null
                        || relativeFilePath.isBlank()
        ) {

            throw new IllegalArgumentException(
                    "File path cannot be empty."
            );
        }


        if (
                relativeFilePath
                        .chars()
                        .anyMatch(
                                Character::isISOControl
                        )
        ) {

            throw new SecurityException(
                    "Invalid file path."
            );
        }

        Path file =
                root
                        .resolve(
                                relativeFilePath
                        )
                        .normalize();


        /*
         * Security:
         * File project root ke bahar escape
         * nahi kar sakti.
         *
         * Example:
         *
         * ../../password.txt
         */
        if (!file.startsWith(root)) {

            throw new SecurityException(
                    "File access outside project root is blocked."
            );
        }

        if (
                isInsideBlockedDirectory(
                        root,
                        file
                )
        ) {

            throw new SecurityException(
                    "Access to this directory is blocked."
            );
        }

        if (!Files.exists(file)) {

            throw new RuntimeException(
                    "File not found: "
                            + relativeFilePath
            );
        }


        if (!Files.isRegularFile(file)) {

            throw new RuntimeException(
                    "Not a readable file: "
                            + relativeFilePath
            );
        }

        try {

            file =
                    file.toRealPath();

        } catch (IOException e) {

            throw new RuntimeException(
                    "Failed to resolve real file path.",
                    e
            );
        }


        if (!file.startsWith(root)) {

            throw new SecurityException(
                    "Symlink escape outside project root is blocked."
            );
        }


        if (
                isInsideBlockedDirectory(
                        root,
                        file
                )
        ) {

            throw new SecurityException(
                    "Access to this directory is blocked."
            );
        }


        if (!hasAllowedExtension(file)) {

            throw new SecurityException(
                    "Unsupported file type."
            );
        }


        if (
                !secretProtectionService
                        .isFileAllowed(file)
        ) {

            throw new SecurityException(
                    "Sensitive file access blocked."
            );
        }


        try {

            String content =
                    Files.readString(
                            file,
                            StandardCharsets.UTF_8
                    );


            /*
             * IMPORTANT:
             * AI ko raw content nahi dena.
             */
            return secretProtectionService
                    .redactSecrets(
                            content
                    );


        } catch (IOException e) {

            throw new RuntimeException(
                    "Failed to read file: "
                            + relativeFilePath,
                    e
            );
        }
    }

    // =========================================================
// READ PROJECT FILE LINE RANGE
// =========================================================

    public String readProjectFileLines(
            String projectPath,
            String relativeFilePath,
            int startLine,
            int endLine
    ) {

        if (startLine < 1) {
            throw new IllegalArgumentException(
                    "Start line must be >= 1."
            );
        }

        if (endLine < startLine) {
            throw new IllegalArgumentException(
                    "End line must be >= start line."
            );
        }

        String content =
                readProjectFile(
                        projectPath,
                        relativeFilePath
                );

        if (content == null || content.isBlank()) {
            return "";
        }

        String[] lines =
                content.split(
                        "\\R",
                        -1
                );

        int safeStart =
                Math.min(
                        startLine,
                        lines.length
                );

        int safeEnd =
                Math.min(
                        endLine,
                        lines.length
                );

        StringBuilder result =
                new StringBuilder();

        for (
                int index = safeStart - 1;
                index < safeEnd;
                index++
        ) {

            result.append(
                    index + 1
            );

            result.append(
                    ": "
            );

            result.append(
                    lines[index]
            );

            result.append(
                    "\n"
            );
        }

        return result.toString();
    }


    // =========================================================
    // READ MULTIPLE FILES
    // =========================================================

    public String readProjectFiles(
            String projectPath,
            List<String> relativeFilePaths
    ) {

        if (
                relativeFilePaths == null
                        || relativeFilePaths.isEmpty()
        ) {

            return "";
        }


        StringBuilder context =
                new StringBuilder();


        for (String relativePath
                : relativeFilePaths) {

            try {

                String content =
                        readProjectFile(
                                projectPath,
                                relativePath
                        );


                context
                        .append("\n")
                        .append(
                                "====================================\n"
                        )
                        .append(
                                "FILE: "
                        )
                        .append(
                                relativePath
                        )
                        .append("\n")
                        .append(
                                "====================================\n\n"
                        )
                        .append(
                                content
                        )
                        .append("\n");


            } catch (Exception e) {

                context
                        .append("\n")
                        .append(
                                "FILE SKIPPED: "
                        )
                        .append(
                                relativePath
                        )
                        .append(
                                " | Reason: "
                        )
                        .append(
                                e.getMessage()
                        )
                        .append("\n");
            }
        }


        return context.toString();
    }


    // =========================================================
    // PROJECT PATH NORMALIZATION
    // =========================================================

    private Path normalizeProjectPath(
            String projectPath
    ) {

        if (
                projectPath == null
                        || projectPath.isBlank()
        ) {

            throw new IllegalArgumentException(
                    "Project path is required."
            );
        }


        Path root =
                Paths.get(
                                projectPath
                        )
                        .toAbsolutePath()
                        .normalize();


        if (!Files.exists(root)) {

            throw new RuntimeException(
                    "Project directory does not exist."
            );
        }


        if (!Files.isDirectory(root)) {

            throw new RuntimeException(
                    "Project path is not a directory."
            );
        }

        try {

            return root.toRealPath();

        } catch (IOException e) {

            throw new RuntimeException(
                    "Failed to resolve real project path.",
                    e
            );
        }
    }


    // =========================================================
    // EXTENSION CHECK
    // =========================================================

    private boolean hasAllowedExtension(
            Path path
    ) {

        String fileName =
                path
                        .getFileName()
                        .toString();


        int dotIndex =
                fileName
                        .lastIndexOf('.');


        if (
                dotIndex < 0
                        || dotIndex
                        == fileName.length() - 1
        ) {

            return false;
        }


        String extension =
                fileName
                        .substring(
                                dotIndex + 1
                        )
                        .toLowerCase();


        return ALLOWED_EXTENSIONS
                .contains(
                        extension
                );
    }


    // =========================================================
    // BLOCK LARGE GENERATED DIRECTORIES
    // =========================================================

    private boolean isInsideBlockedDirectory(
            Path root,
            Path path
    ) {

        Path relative =
                root
                        .relativize(
                                path
                        );


        for (Path part : relative) {

            String name =
                    part.toString();


            if (
                    BLOCKED_DIRECTORIES
                            .contains(
                                    name.toLowerCase()
                            )
            ) {

                return true;
            }
        }


        return false;
    }
}