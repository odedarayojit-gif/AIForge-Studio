package com.aiforge.backend.service;

import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

@Service
public class ImportDependencyService {

    private final ProjectFileService projectFileService;


    public ImportDependencyService(
            ProjectFileService projectFileService
    ) {

        this.projectFileService =
                projectFileService;
    }


    // =========================================================
    // JS / JSX IMPORT PATTERNS
    // =========================================================

    private static final Pattern JS_IMPORT_PATTERN =
            Pattern.compile(
                    "import\\s*[\\s\\S]*?\\s+from\\s*[\"'](.+?)[\"']",
                    Pattern.MULTILINE
            );

    private static final Pattern JS_SIDE_EFFECT_IMPORT_PATTERN =
            Pattern.compile(
                    "import\\s+[\"'](.+?)[\"']"
            );


    // =========================================================
    // JAVA IMPORT PATTERN
    // =========================================================

    private static final Pattern JAVA_IMPORT_PATTERN =
            Pattern.compile(
                    "import\\s+([a-zA-Z0-9_\\.]+);"
            );


    // =========================================================
    // FIND DIRECT DEPENDENCIES
    // =========================================================

    public DependencyResult findDependencies(
            String projectPath,
            String targetFile
    ) {

        List<String> allFiles =
                projectFileService.listProjectFiles(
                        projectPath
                );


        List<String> imports =
                new ArrayList<>();


        List<String> importedBy =
                new ArrayList<>();


        String targetContent =
                projectFileService.readProjectFile(
                        projectPath,
                        targetFile
                );


        // =====================================================
        // FRONTEND
        // =====================================================

        if (isFrontendFile(targetFile)) {

            findFrontendImports(
                    targetFile,
                    targetContent,
                    allFiles,
                    imports
            );


            findFrontendReverseDependencies(
                    targetFile,
                    allFiles,
                    projectPath,
                    importedBy
            );
        }


        // =====================================================
        // JAVA
        // =====================================================

        if (targetFile.toLowerCase()
                .endsWith(".java")) {

            findJavaImports(
                    targetContent,
                    allFiles,
                    imports
            );


            findJavaReverseDependencies(
                    targetFile,
                    allFiles,
                    projectPath,
                    importedBy
            );
        }


        System.out.println(
                "===================================="
        );

        System.out.println(
                "DEPENDENCY TARGET = "
                        + targetFile
        );

        System.out.println(
                "IMPORTS = "
                        + imports
        );

        System.out.println(
                "IMPORTED BY = "
                        + importedBy
        );

        System.out.println(
                "===================================="
        );


        return new DependencyResult(
                targetFile,
                imports,
                importedBy
        );
    }


    // =========================================================
    // FRONTEND IMPORTS
    // =========================================================

    private void findFrontendImports(
            String targetFile,
            String content,
            List<String> allFiles,
            List<String> imports
    ) {

        Matcher matcher =
                JS_IMPORT_PATTERN.matcher(
                        content
                );


        while (matcher.find()) {

            resolveFrontendImport(
                    targetFile,
                    matcher.group(1),
                    allFiles,
                    imports
            );
        }


        Matcher sideEffectMatcher =
                JS_SIDE_EFFECT_IMPORT_PATTERN.matcher(
                        content
                );


        while (sideEffectMatcher.find()) {

            resolveFrontendImport(
                    targetFile,
                    sideEffectMatcher.group(1),
                    allFiles,
                    imports
            );
        }
    }


    private void resolveFrontendImport(
            String targetFile,
            String importPath,
            List<String> allFiles,
            List<String> imports
    ) {

        if (
                importPath == null
                        || importPath.isBlank()
        ) {

            return;
        }


        /*
         * npm package import:
         * react
         * axios
         * react-router-dom
         *
         * Inko local source dependency nahi maanenge.
         */
        if (!importPath.startsWith(".")) {

            return;
        }


        String normalizedTarget =
                normalize(
                        targetFile
                );


        int lastSlash =
                normalizedTarget.lastIndexOf('/');


        String directory =
                lastSlash >= 0
                        ? normalizedTarget.substring(
                        0,
                        lastSlash
                )
                        : "";


        String base =
                normalizePathSegments(
                        directory
                                + "/"
                                + importPath
                );


        List<String> candidates =
                List.of(
                        base,
                        base + ".js",
                        base + ".jsx",
                        base + ".ts",
                        base + ".tsx",
                        base + "/index.js",
                        base + "/index.jsx",
                        base + "/index.ts",
                        base + "/index.tsx"
                );


        for (String candidate : candidates) {

            for (String file : allFiles) {

                if (
                        normalize(file)
                                .equals(candidate)
                ) {

                    addUnique(
                            imports,
                            file
                    );

                    return;
                }
            }
        }
    }


    // =========================================================
    // FRONTEND REVERSE DEPENDENCIES
    // =========================================================

    private void findFrontendReverseDependencies(
            String targetFile,
            List<String> allFiles,
            String projectPath,
            List<String> importedBy
    ) {

        for (String candidate : allFiles) {

            if (
                    !isFrontendFile(candidate)
                            || candidate.equals(targetFile)
            ) {

                continue;
            }


            try {

                DependencyResult result =
                        findFrontendDependenciesOnly(
                                projectPath,
                                candidate,
                                allFiles
                        );


                if (
                        result.getImports()
                                .contains(targetFile)
                ) {

                    addUnique(
                            importedBy,
                            candidate
                    );
                }

            } catch (Exception ignored) {
            }
        }
    }


    private DependencyResult findFrontendDependenciesOnly(
            String projectPath,
            String targetFile,
            List<String> allFiles
    ) {

        String content =
                projectFileService.readProjectFile(
                        projectPath,
                        targetFile
                );


        List<String> imports =
                new ArrayList<>();


        findFrontendImports(
                targetFile,
                content,
                allFiles,
                imports
        );


        return new DependencyResult(
                targetFile,
                imports,
                new ArrayList<>()
        );
    }


    // =========================================================
    // JAVA IMPORTS
    // =========================================================

    private void findJavaImports(
            String content,
            List<String> allFiles,
            List<String> imports
    ) {

        Matcher matcher =
                JAVA_IMPORT_PATTERN.matcher(
                        content
                );


        while (matcher.find()) {

            String importName =
                    matcher.group(1);


            String expectedSuffix =
                    importName
                            .replace(".", "/")
                            + ".java";


            for (String file : allFiles) {

                if (
                        normalize(file)
                                .endsWith(
                                        expectedSuffix
                                )
                ) {

                    addUnique(
                            imports,
                            file
                    );

                    break;
                }
            }
        }
    }


    // =========================================================
    // JAVA REVERSE DEPENDENCIES
    // =========================================================

    private void findJavaReverseDependencies(
            String targetFile,
            List<String> allFiles,
            String projectPath,
            List<String> importedBy
    ) {

        String normalizedTarget =
                normalize(
                        targetFile
                );


        String className =
                fileNameWithoutExtension(
                        normalizedTarget
                );


        for (String candidate : allFiles) {

            if (
                    !candidate.toLowerCase()
                            .endsWith(".java")
                            || candidate.equals(targetFile)
            ) {

                continue;
            }


            try {

                String content =
                        projectFileService.readProjectFile(
                                projectPath,
                                candidate
                        );


                if (
                        content.contains(
                                className
                        )
                ) {

                    addUnique(
                            importedBy,
                            candidate
                    );
                }

            } catch (Exception ignored) {
            }
        }
    }


    // =========================================================
    // HELPERS
    // =========================================================

    private boolean isFrontendFile(
            String file
    ) {

        String lower =
                file.toLowerCase();


        return
                lower.endsWith(".js")
                        || lower.endsWith(".jsx")
                        || lower.endsWith(".ts")
                        || lower.endsWith(".tsx");
    }


    private String normalize(
            String path
    ) {

        return path
                .replace("\\", "/")
                .trim();
    }


    private String normalizePathSegments(
            String path
    ) {

        String[] parts =
                normalize(path)
                        .split("/");


        List<String> stack =
                new ArrayList<>();


        for (String part : parts) {

            if (
                    part.isBlank()
                            || part.equals(".")
            ) {

                continue;
            }


            if (part.equals("..")) {

                if (!stack.isEmpty()) {

                    stack.remove(
                            stack.size() - 1
                    );
                }

            } else {

                stack.add(part);
            }
        }


        return String.join(
                "/",
                stack
        );
    }


    private String fileNameWithoutExtension(
            String path
    ) {

        String normalized =
                normalize(path);


        int slash =
                normalized.lastIndexOf('/');


        String fileName =
                slash >= 0
                        ? normalized.substring(
                        slash + 1
                )
                        : normalized;


        int dot =
                fileName.lastIndexOf('.');


        if (dot > 0) {

            return fileName.substring(
                    0,
                    dot
            );
        }


        return fileName;
    }


    private void addUnique(
            List<String> list,
            String value
    ) {

        if (
                value != null
                        && !value.isBlank()
                        && !list.contains(value)
        ) {

            list.add(value);
        }
    }


    // =========================================================
    // RESULT
    // =========================================================

    public static class DependencyResult {

        private final String targetFile;

        private final List<String> imports;

        private final List<String> importedBy;


        public DependencyResult(
                String targetFile,
                List<String> imports,
                List<String> importedBy
        ) {

            this.targetFile =
                    targetFile;

            this.imports =
                    imports;

            this.importedBy =
                    importedBy;
        }


        public String getTargetFile() {
            return targetFile;
        }


        public List<String> getImports() {
            return imports;
        }


        public List<String> getImportedBy() {
            return importedBy;
        }
    }
}