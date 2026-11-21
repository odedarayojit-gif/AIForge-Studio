package com.aiforge.backend.service;

import org.springframework.stereotype.Service;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.LocalDateTime;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

@Service
public class ProjectIndexService {

    private final ProjectFileService projectFileService;

    private final Map<String, ProjectIndex> indexes =
            new ConcurrentHashMap<>();

    public ProjectIndexService(
            ProjectFileService projectFileService
    ) {
        this.projectFileService =
                projectFileService;
    }

    public ProjectIndex buildIndex(
            String projectPath
    ) {

        ProjectIndex existingIndex =
                indexes.get(projectPath);

        List<String> projectFiles =
                projectFileService.listProjectFiles(
                        projectPath
                );

        if (existingIndex != null) {

            boolean unchanged = true;

            for (String relativePath :
                    projectFiles) {

                try {

                    Path filePath =
                            Path.of(projectPath)
                                    .resolve(relativePath)
                                    .normalize();

                    long currentModifiedTime =
                            Files.getLastModifiedTime(
                                    filePath
                            ).toMillis();

                    Long indexedModifiedTime =
                            existingIndex
                                    .getFileModifiedTimes()
                                    .get(relativePath);

                    if (
                            indexedModifiedTime == null
                                    || currentModifiedTime
                                    != indexedModifiedTime
                    ) {

                        unchanged = false;
                        break;
                    }

                } catch (IOException exception) {

                    unchanged = false;
                    break;
                }
            }

            if (
                    unchanged
                            && projectFiles.size()
                            == existingIndex.getFiles().size()
            ) {

                System.out.println(
                        "PROJECT INDEX CACHE HIT"
                );

                return existingIndex;
            }
        }

        Map<String, String> fileHashes =
                new HashMap<>();

        Map<String, Long> fileModifiedTimes =
                new HashMap<>();

        Set<String> files =
                new HashSet<>();

        for (String relativePath :
                projectFiles) {

            try {

                String content =
                        projectFileService.readProjectFile(
                                projectPath,
                                relativePath
                        );

                Path filePath =
                        Path.of(projectPath)
                                .resolve(relativePath)
                                .normalize();

                long modifiedTime;

                try {

                    modifiedTime =
                            Files.getLastModifiedTime(
                                    filePath
                            ).toMillis();

                } catch (IOException exception) {

                    modifiedTime = 0L;
                }

                fileModifiedTimes.put(
                        relativePath,
                        modifiedTime
                );

                String hash =
                        calculateHash(content);

                files.add(relativePath);

                fileHashes.put(
                        relativePath,
                        hash
                );

            } catch (RuntimeException exception) {

                System.out.println(
                        "INDEX FILE SKIPPED = "
                                + relativePath
                );
            }
        }

        /*
         * Dependency analysis is intentionally NOT performed here.
         *
         * Dependencies are calculated lazily by
         * ProjectContextService only when the user request
         * actually requires code/dependency analysis.
         */
        Map<String, Set<String>> dependencies =
                new HashMap<>();

        ProjectIndex index =
                new ProjectIndex(
                        projectPath,
                        LocalDateTime.now(),
                        fileHashes,
                        fileModifiedTimes,
                        files,
                        dependencies
                );

        indexes.put(
                projectPath,
                index
        );

        System.out.println(
                "PROJECT INDEX BUILT"
        );

        System.out.println(
                "PROJECT INDEX FILE COUNT = "
                        + files.size()
        );

        System.out.println(
                "PROJECT INDEX DEPENDENCY COUNT = 0"
        );

        System.out.println(
                "PROJECT INDEX DEPENDENCY ANALYSIS = LAZY"
        );

        System.out.println(
                "===================================="
        );

        return index;
    }

    public ProjectIndex rebuildIndex(
            String projectPath
    ) {

        indexes.remove(projectPath);

        return buildIndex(
                projectPath
        );
    }

    public ProjectIndex getIndex(
            String projectPath
    ) {

        ProjectIndex index =
                indexes.get(projectPath);

        if (index != null) {

            System.out.println(
                    "PROJECT INDEX CACHE HIT"
            );
        }

        return index;
    }

    private String calculateHash(
            String content
    ) {

        try {

            MessageDigest digest =
                    MessageDigest.getInstance(
                            "SHA-256"
                    );

            byte[] hash =
                    digest.digest(
                            content.getBytes(
                                    StandardCharsets.UTF_8
                            )
                    );

            StringBuilder result =
                    new StringBuilder();

            for (byte value : hash) {

                result.append(
                        String.format(
                                "%02x",
                                value
                        )
                );
            }

            return result.toString();

        } catch (Exception exception) {

            throw new RuntimeException(
                    "Failed to calculate file hash.",
                    exception
            );
        }
    }
}