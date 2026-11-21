package com.aiforge.backend.service;

import org.springframework.stereotype.Service;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.stream.Stream;

@Service
public class ProjectInventoryService {

    private static final int MAX_FILES = 2000;

    public ProjectInventory analyzeProject(
            String projectPath
    ) {

        if (
                projectPath == null
                        || projectPath.isBlank()
        ) {

            return ProjectInventory.empty(
                    "Project path is empty."
            );
        }


        Path root =
                Paths.get(
                        projectPath
                ).toAbsolutePath().normalize();


        if (!Files.exists(root)) {

            return ProjectInventory.empty(
                    "Project path does not exist: "
                            + root
            );
        }


        if (!Files.isDirectory(root)) {

            return ProjectInventory.empty(
                    "Project path is not a directory: "
                            + root
            );
        }


        List<String> files =
                new ArrayList<>();

        Map<String, Integer> extensionCounts =
                new LinkedHashMap<>();

        List<String> buildFiles =
                new ArrayList<>();

        List<String> sourceFiles =
                new ArrayList<>();


        try (
                Stream<Path> stream =
                        Files.walk(root)
        ) {

            stream
                    .filter(Files::isRegularFile)
                    .filter(
                            file ->
                                    !isExcluded(
                                            root,
                                            file
                                    )
                    )
                    .limit(MAX_FILES)
                    .forEach(
                            file -> {

                                String relative =
                                        normalizeRelativePath(
                                                root,
                                                file
                                        );

                                files.add(
                                        relative
                                );


                                String extension =
                                        getExtension(
                                                file.getFileName()
                                                        .toString()
                                        );


                                if (
                                        extension != null
                                                && !extension.isBlank()
                                ) {

                                    extensionCounts.merge(
                                            extension,
                                            1,
                                            Integer::sum
                                    );
                                }


                                if (
                                        isBuildFile(
                                                relative
                                        )
                                ) {

                                    buildFiles.add(
                                            relative
                                    );
                                }


                                if (
                                        isSourceFile(
                                                relative
                                        )
                                ) {

                                    sourceFiles.add(
                                            relative
                                    );
                                }
                            }
                    );

        } catch (IOException error) {

            return ProjectInventory.empty(
                    "Project inventory failed: "
                            + error.getMessage()
            );
        }


        String projectType =
                detectProjectType(
                        buildFiles,
                        extensionCounts
                );


        return new ProjectInventory(
                true,
                root.toString(),
                projectType,
                files,
                sourceFiles,
                buildFiles,
                extensionCounts,
                null
        );
    }


    private boolean isExcluded(
            Path root,
            Path file
    ) {

        String relative =
                normalizeRelativePath(
                        root,
                        file
                ).toLowerCase(
                        Locale.ROOT
                );


        String[] excludedDirectories = {
                ".git/",
                ".idea/",
                "node_modules/",
                "target/",
                "build/",
                "dist/",
                "out/",
                ".gradle/",
                ".mvn/wrapper/"
        };


        for (
                String excluded
                : excludedDirectories
        ) {

            if (
                    relative.startsWith(excluded)
                            || relative.contains(
                            "/" + excluded
                    )
            ) {

                return true;
            }
        }


        return false;
    }


    private String normalizeRelativePath(
            Path root,
            Path file
    ) {

        return root
                .relativize(file)
                .toString()
                .replace(
                        "\\",
                        "/"
                );
    }


    private String getExtension(
            String fileName
    ) {

        int index =
                fileName.lastIndexOf('.');


        if (
                index <= 0
                        || index == fileName.length() - 1
        ) {

            return "";
        }


        return fileName
                .substring(
                        index + 1
                )
                .toLowerCase(
                        Locale.ROOT
                );
    }


    private boolean isBuildFile(
            String file
    ) {

        String normalized =
                file.toLowerCase(
                        Locale.ROOT
                );


        return normalized.endsWith(
                "pom.xml"
        )
                || normalized.endsWith(
                "build.gradle"
        )
                || normalized.endsWith(
                "build.gradle.kts"
        )
                || normalized.endsWith(
                "settings.gradle"
        )
                || normalized.endsWith(
                "settings.gradle.kts"
        )
                || normalized.endsWith(
                "package.json"
        )
                || normalized.endsWith(
                "requirements.txt"
        )
                || normalized.endsWith(
                "pyproject.toml"
        )
                || normalized.endsWith(
                "go.mod"
        )
                || normalized.endsWith(
                "cargo.toml"
        )
                || normalized.endsWith(
                "composer.json"
        );
    }


    private boolean isSourceFile(
            String file
    ) {

        String normalized =
                file.toLowerCase(
                        Locale.ROOT
                );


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


    private String detectProjectType(
            List<String> buildFiles,
            Map<String, Integer> extensions
    ) {

        for (
                String file
                : buildFiles
        ) {

            String normalized =
                    file.toLowerCase(
                            Locale.ROOT
                    );


            if (
                    normalized.endsWith("pom.xml")
            ) {

                return "MAVEN";
            }


            if (
                    normalized.endsWith("build.gradle")
                            || normalized.endsWith("build.gradle.kts")
            ) {

                return "GRADLE";
            }


            if (
                    normalized.endsWith("package.json")
            ) {

                return "NODE";
            }


            if (
                    normalized.endsWith("requirements.txt")
                            || normalized.endsWith("pyproject.toml")
            ) {

                return "PYTHON";
            }


            if (
                    normalized.endsWith("go.mod")
            ) {

                return "GO";
            }


            if (
                    normalized.endsWith("cargo.toml")
            ) {

                return "RUST";
            }
        }


        if (
                extensions.containsKey("java")
        ) {

            return "JAVA";
        }


        if (
                extensions.containsKey("py")
        ) {

            return "PYTHON";
        }


        if (
                extensions.containsKey("js")
                        || extensions.containsKey("jsx")
                        || extensions.containsKey("ts")
                        || extensions.containsKey("tsx")
        ) {

            return "JAVASCRIPT";
        }


        return "UNKNOWN";
    }


    public static class ProjectInventory {

        private final boolean success;
        private final String projectPath;
        private final String projectType;

        private final List<String> files;
        private final List<String> sourceFiles;
        private final List<String> buildFiles;

        private final Map<String, Integer> extensionCounts;

        private final String error;


        public ProjectInventory(
                boolean success,
                String projectPath,
                String projectType,
                List<String> files,
                List<String> sourceFiles,
                List<String> buildFiles,
                Map<String, Integer> extensionCounts,
                String error
        ) {

            this.success =
                    success;

            this.projectPath =
                    projectPath;

            this.projectType =
                    projectType;

            this.files =
                    files;

            this.sourceFiles =
                    sourceFiles;

            this.buildFiles =
                    buildFiles;

            this.extensionCounts =
                    extensionCounts;

            this.error =
                    error;
        }


        public static ProjectInventory empty(
                String error
        ) {

            return new ProjectInventory(
                    false,
                    null,
                    "UNKNOWN",
                    new ArrayList<>(),
                    new ArrayList<>(),
                    new ArrayList<>(),
                    new LinkedHashMap<>(),
                    error
            );
        }


        public boolean isSuccess() {

            return success;
        }


        public String getProjectPath() {

            return projectPath;
        }


        public String getProjectType() {

            return projectType;
        }


        public List<String> getFiles() {

            return files;
        }


        public List<String> getSourceFiles() {

            return sourceFiles;
        }


        public List<String> getBuildFiles() {

            return buildFiles;
        }


        public Map<String, Integer> getExtensionCounts() {

            return extensionCounts;
        }


        public String getError() {

            return error;
        }
    }
}