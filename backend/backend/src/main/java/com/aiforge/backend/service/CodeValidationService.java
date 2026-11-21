package com.aiforge.backend.service;

import org.springframework.stereotype.Service;

import java.io.BufferedReader;
import java.io.File;
import java.io.InputStreamReader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.List;

@Service
public class CodeValidationService {

    public ValidationResult validateFrontendFile(
            String projectPath,
            String relativeFilePath
    ) {

        try {

            Path root =
                    Paths.get(projectPath)
                            .toAbsolutePath()
                            .normalize();

            if (
                    relativeFilePath == null
                            || relativeFilePath.isBlank()
            ) {

                return new ValidationResult(
                        false,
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

                return new ValidationResult(
                        false,
                        "Invalid file path."
                );
            }

            Path targetFile =
                    root.resolve(relativeFilePath)
                            .normalize();


            // Project ke bahar access block
            if (!targetFile.startsWith(root)) {

                return new ValidationResult(
                        false,
                        "File is outside project root."
                );
            }


            if (!Files.exists(targetFile)) {

                return new ValidationResult(
                        false,
                        "Edited file not found."
                );
            }

            if (!Files.isRegularFile(targetFile)) {

                return new ValidationResult(
                        false,
                        "Edited target is not a regular file."
                );
            }

            /*
             * Resolve real paths so a symlink inside the project
             * cannot point to a file outside the project.
             */
            root =
                    root.toRealPath();

            targetFile =
                    targetFile.toRealPath();


            if (!targetFile.startsWith(root)) {

                return new ValidationResult(
                        false,
                        "Symlink escape outside project root is blocked."
                );
            }

            String normalized =
                    relativeFilePath
                            .replace("\\", "/")
                            .toLowerCase();


            if (
                    !normalized.endsWith(".js")
                            && !normalized.endsWith(".jsx")
                            && !normalized.endsWith(".ts")
                            && !normalized.endsWith(".tsx")
            ) {

                return new ValidationResult(
                        true,
                        "Individual syntax validation not required."
                );
            }


            Path frontendPath =
                    root.resolve("frontend")
                            .normalize();


            /*
             * Temporary transformed file
             */
            Path tempOutput =
                    Files.createTempFile(
                            "aiforge-validation-",
                            ".js"
                    );


            ProcessBuilder processBuilder;


            if (
                    System.getProperty("os.name")
                            .toLowerCase()
                            .contains("win")
            ) {

                processBuilder =
                        new ProcessBuilder(
                                "cmd.exe",
                                "/c",
                                "npx",
                                "--no-install",
                                "esbuild",
                                targetFile.toString(),
                                "--loader:.jsx=jsx",
                                "--loader:.js=jsx",
                                "--loader:.tsx=tsx",
                                "--loader:.ts=ts",
                                "--outfile=" + tempOutput
                        );

            } else {

                processBuilder =
                        new ProcessBuilder(
                                "npx",
                                "--no-install",
                                "esbuild",
                                targetFile.toString(),
                                "--loader:.jsx=jsx",
                                "--loader:.js=jsx",
                                "--loader:.tsx=tsx",
                                "--loader:.ts=ts",
                                "--outfile=" + tempOutput
                        );
            }


            processBuilder.directory(
                    frontendPath.toFile()
            );

            processBuilder.redirectErrorStream(
                    true
            );


            System.out.println(
                    "VALIDATING EDITED FILE = "
                            + relativeFilePath
            );


            Process process =
                    processBuilder.start();


            StringBuilder output =
                    new StringBuilder();


            try (
                    BufferedReader reader =
                            new BufferedReader(
                                    new InputStreamReader(
                                            process.getInputStream()
                                    )
                            )
            ) {

                String line;

                while (
                        (line = reader.readLine())
                                != null
                ) {

                    output
                            .append(line)
                            .append("\n");
                }
            }


            int exitCode =
                    process.waitFor();


            Files.deleteIfExists(
                    tempOutput
            );


            System.out.println(
                    "FILE VALIDATION EXIT CODE = "
                            + exitCode
            );


            return new ValidationResult(
                    exitCode == 0,
                    output.toString()
            );


        } catch (Exception e) {

            return new ValidationResult(
                    false,
                    "File validation failed: "
                            + e.getMessage()
            );
        }
    }

    public ValidationResult validateFrontend(
            String projectPath
    ) {

        try {

            Path root =
                    Paths.get(projectPath)
                            .toAbsolutePath()
                            .normalize();

            Path frontendPath =
                    root.resolve("frontend")
                            .normalize();


            if (!frontendPath.startsWith(root)) {

                throw new SecurityException(
                        "Frontend path is outside project root."
                );
            }


            if (!Files.exists(frontendPath)
                    || !Files.isDirectory(frontendPath)) {

                return new ValidationResult(
                        false,
                        "Frontend directory not found."
                );
            }


            Path packageJson =
                    frontendPath.resolve(
                            "package.json"
                    );


            if (!Files.exists(packageJson)) {

                return new ValidationResult(
                        false,
                        "package.json not found in frontend."
                );
            }


            ProcessBuilder processBuilder;


            /*
             * Windows
             */
            if (
                    System.getProperty("os.name")
                            .toLowerCase()
                            .contains("win")
            ) {

                processBuilder =
                        new ProcessBuilder(
                                "cmd.exe",
                                "/c",
                                "npm",
                                "run",
                                "build"
                        );

            } else {

                processBuilder =
                        new ProcessBuilder(
                                "npm",
                                "run",
                                "build"
                        );
            }


            processBuilder.directory(
                    new File(
                            frontendPath.toString()
                    )
            );


            /*
             * stderr ko stdout me merge karo
             */
            processBuilder.redirectErrorStream(
                    true
            );


            System.out.println(
                    "CODE VALIDATION STARTED = npm run build"
            );


            Process process =
                    processBuilder.start();


            StringBuilder output =
                    new StringBuilder();


            try (
                    BufferedReader reader =
                            new BufferedReader(
                                    new InputStreamReader(
                                            process.getInputStream()
                                    )
                            )
            ) {

                String line;

                while (
                        (line = reader.readLine())
                                != null
                ) {

                    output
                            .append(line)
                            .append("\n");
                }
            }


            int exitCode =
                    process.waitFor();


            System.out.println(
                    "CODE VALIDATION EXIT CODE = "
                            + exitCode
            );


            if (exitCode == 0) {

                return new ValidationResult(
                        true,
                        output.toString()
                );
            }


            return new ValidationResult(
                    false,
                    output.toString()
            );


        } catch (Exception e) {

            return new ValidationResult(
                    false,
                    "Validation failed: "
                            + e.getMessage()
            );
        }
    }


    // =========================================
    // RESULT
    // =========================================

    public static class ValidationResult {

        private final boolean success;

        private final String output;


        public ValidationResult(
                boolean success,
                String output
        ) {

            this.success =
                    success;

            this.output =
                    output;
        }


        public boolean isSuccess() {
            return success;
        }


        public String getOutput() {
            return output;
        }
    }

    public ValidationResult validateAllFrontendFiles(
            String projectPath
    ) {

        try {

            Path root =
                    Paths.get(projectPath)
                            .toAbsolutePath()
                            .normalize();

            Path frontendSrc =
                    root.resolve("frontend/src")
                            .normalize();


            if (!Files.exists(frontendSrc)) {

                return new ValidationResult(
                        false,
                        "frontend/src directory not found."
                );
            }


            StringBuilder allErrors =
                    new StringBuilder();

            int checkedFiles = 0;
            int failedFiles = 0;


            try (
                    var paths =
                            Files.walk(frontendSrc)
            ) {

                List<Path> sourceFiles =
                        paths
                                .filter(Files::isRegularFile)
                                .filter(path -> {

                                    String name =
                                            path.toString()
                                                    .toLowerCase();

                                    return name.endsWith(".js")
                                            || name.endsWith(".jsx")
                                            || name.endsWith(".ts")
                                            || name.endsWith(".tsx");
                                })
                                .toList();


                for (Path file : sourceFiles) {

                    checkedFiles++;


                    String relativePath =
                            root.relativize(file)
                                    .toString()
                                    .replace("\\", "/");


                    ValidationResult result =
                            validateFrontendFile(
                                    projectPath,
                                    relativePath
                            );


                    if (!result.isSuccess()) {

                        failedFiles++;


                        allErrors
                                .append(
                                        "====================================\n"
                                )
                                .append(
                                        "FILE: "
                                )
                                .append(relativePath)
                                .append("\n")
                                .append(
                                        "====================================\n"
                                )
                                .append(
                                        result.getOutput()
                                )
                                .append("\n");
                    }
                }
            }


            System.out.println(
                    "FRONTEND FILES CHECKED = "
                            + checkedFiles
            );

            System.out.println(
                    "FRONTEND FILES FAILED = "
                            + failedFiles
            );


            if (failedFiles == 0) {

                return new ValidationResult(
                        true,
                        "All "
                                + checkedFiles
                                + " frontend source files passed syntax validation."
                );
            }


            return new ValidationResult(
                    false,
                    allErrors.toString()
            );


        } catch (Exception e) {

            return new ValidationResult(
                    false,
                    "Full frontend validation failed: "
                            + e.getMessage()
            );
        }
    }

}
