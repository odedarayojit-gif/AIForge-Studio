package com.aiforge.backend.service;

import org.springframework.stereotype.Service;

import java.io.BufferedReader;
import java.io.File;
import java.io.InputStreamReader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;

@Service
public class ProjectBuildService {

    // =========================================================
    // BUILD COMPLETE PROJECT
    // =========================================================

    public BuildResult buildProject(
            String projectPath
    ) {

        Path root =
                Paths.get(projectPath)
                        .toAbsolutePath()
                        .normalize();


        if (!Files.exists(root)
                || !Files.isDirectory(root)) {

            return new BuildResult(
                    false,
                    "Project directory not found."
            );
        }


        /*
         * Prefer frontend first if this project
         * contains a Vite/React frontend.
         */
        Path frontend =
                root.resolve("frontend")
                        .normalize();


        if (
                Files.exists(
                        frontend.resolve("package.json")
                )
        ) {

            BuildResult frontendResult =
                    runFrontendBuild(
                            frontend
                    );


            if (!frontendResult.isSuccess()) {

                return frontendResult;
            }
        }

        /*
         * Gradle project support.
         */
        if (
                Files.exists(root.resolve("build.gradle"))
                        || Files.exists(root.resolve("build.gradle.kts"))
                        || Files.exists(root.resolve("gradlew.bat"))
                        || Files.exists(root.resolve("gradlew"))
        ) {

            BuildResult gradleResult =
                    runGradleBuild(root);

            if (!gradleResult.isSuccess()) {
                return gradleResult;
            }
        }

        /*
         * Then backend.
         */
        Path backend =
                root.resolve("backend/backend")
                        .normalize();


        if (
                Files.exists(
                        backend.resolve("pom.xml")
                )
        ) {

            BuildResult backendResult =
                    runMavenBuild(
                            backend
                    );


            if (!backendResult.isSuccess()) {

                return backendResult;
            }
        }


        return new BuildResult(
                true,
                "Project build completed successfully."
        );
    }


    // =========================================================
// TEST COMPLETE PROJECT
// =========================================================

    public BuildResult testProject(
            String projectPath
    ) {

        Path root =
                Paths.get(projectPath)
                        .toAbsolutePath()
                        .normalize();

        if (
                !Files.exists(root)
                        || !Files.isDirectory(root)
        ) {

            return new BuildResult(
                    false,
                    "Project directory not found."
            );
        }


        boolean testExecuted = false;


        // =====================================================
        // GRADLE PROJECT TESTS
        // =====================================================

        if (
                Files.exists(
                        root.resolve("build.gradle")
                )
                        || Files.exists(
                        root.resolve("build.gradle.kts")
                )
                        || Files.exists(
                        root.resolve("gradlew.bat")
                )
                        || Files.exists(
                        root.resolve("gradlew")
                )
        ) {

            testExecuted = true;

            BuildResult gradleTestResult =
                    runGradleTests(
                            root
                    );

            if (
                    !gradleTestResult.isSuccess()
            ) {

                return gradleTestResult;
            }
        }


        // =====================================================
        // MAVEN BACKEND TESTS
        // =====================================================

        Path backend =
                root.resolve(
                                "backend/backend"
                        )
                        .normalize();


        if (
                Files.exists(
                        backend.resolve("pom.xml")
                )
        ) {

            testExecuted = true;

            BuildResult mavenTestResult =
                    runMavenTests(
                            backend
                    );

            if (
                    !mavenTestResult.isSuccess()
            ) {

                return mavenTestResult;
            }
        }


        // =====================================================
        // NO TEST PROJECT DETECTED
        // =====================================================

        if (!testExecuted) {

            return new BuildResult(
                    true,
                    "No supported test project was detected."
            );
        }


        // =====================================================
        // SUCCESS
        // =====================================================

        return new BuildResult(
                true,
                "Project tests completed successfully."
        );
    }


    // =========================================================
    // FRONTEND BUILD
    // =========================================================

    public BuildResult runFrontendBuild(
            Path frontendPath
    ) {

        return runCommand(
                frontendPath,
                "npm",
                "run",
                "build"
        );
    }


    // =========================================================
    // MAVEN BUILD
    // =========================================================

    public BuildResult runMavenBuild(
            Path backendPath
    ) {

        boolean windows =
                isWindows();


        /*
         * Maven wrapper preferred.
         */
        Path mvnw =
                backendPath.resolve(
                        windows
                                ? "mvnw.cmd"
                                : "mvnw"
                );


        if (Files.exists(mvnw)) {

            if (windows) {

                return runCommand(
                        backendPath,
                        "mvnw.cmd",
                        "-DskipTests",
                        "compile"
                );

            } else {

                return runCommand(
                        backendPath,
                        "./mvnw",
                        "-DskipTests",
                        "compile"
                );
            }
        }


        /*
         * Fallback to globally installed Maven.
         */
        return runCommand(
                backendPath,
                "mvn",
                "-DskipTests",
                "compile"
        );
    }


    // =========================================================
// GRADLE BUILD
// =========================================================

    public BuildResult runGradleBuild(
            Path projectPath
    ) {

        boolean windows =
                isWindows();

        Path gradlew =
                projectPath.resolve(
                        windows
                                ? "gradlew.bat"
                                : "gradlew"
                );

        if (Files.exists(gradlew)) {

            if (windows) {

                return runCommand(
                        projectPath,
                        "gradlew.bat",
                        "compileJava"
                );

            } else {

                return runCommand(
                        projectPath,
                        "./gradlew",
                        "compileJava"
                );
            }
        }

        return runCommand(
                projectPath,
                "gradle",
                "compileJava"
        );
    }

    // =========================================================
    // GRADLE TEST
    // =========================================================

    public BuildResult runGradleTests(
            Path projectPath
    ) {

        boolean windows =
                isWindows();

        Path gradlew =
                projectPath.resolve(
                        windows
                                ? "gradlew.bat"
                                : "gradlew"
                );

        if (Files.exists(gradlew)) {

            if (windows) {

                return runCommand(
                        projectPath,
                        "gradlew.bat",
                        "test"
                );

            } else {

                return runCommand(
                        projectPath,
                        "./gradlew",
                        "test"
                );
            }
        }

        return runCommand(
                projectPath,
                "gradle",
                "test"
        );
    }


    // =========================================================
    // MAVEN TEST
    // =========================================================

    public BuildResult runMavenTests(
            Path backendPath
    ) {

        boolean windows =
                isWindows();

        Path mvnw =
                backendPath.resolve(
                        windows
                                ? "mvnw.cmd"
                                : "mvnw"
                );

        if (Files.exists(mvnw)) {

            if (windows) {

                return runCommand(
                        backendPath,
                        "mvnw.cmd",
                        "test"
                );

            } else {

                return runCommand(
                        backendPath,
                        "./mvnw",
                        "test"
                );
            }
        }

        return runCommand(
                backendPath,
                "mvn",
                "test"
        );
    }

    // =========================================================
    // SAFE COMMAND RUNNER
    // =========================================================

    private BuildResult runCommand(
            Path workingDirectory,
            String... command
    ) {

        try {

            ProcessBuilder processBuilder;


            if (isWindows()) {

                String[] windowsCommand =
                        new String[
                                command.length + 2
                                ];


                windowsCommand[0] =
                        "cmd.exe";

                windowsCommand[1] =
                        "/c";


                System.arraycopy(
                        command,
                        0,
                        windowsCommand,
                        2,
                        command.length
                );


                processBuilder =
                        new ProcessBuilder(
                                windowsCommand
                        );

            } else {

                processBuilder =
                        new ProcessBuilder(
                                command
                        );
            }


            processBuilder.directory(
                    new File(
                            workingDirectory.toString()
                    )
            );


            processBuilder.redirectErrorStream(
                    true
            );


            System.out.println(
                    "===================================="
            );

            System.out.println(
                    "PROJECT BUILD STARTED"
            );

            System.out.println(
                    "WORKING DIRECTORY = "
                            + workingDirectory
            );

            System.out.println(
                    "COMMAND = "
                            + String.join(
                            " ",
                            command
                    )
            );

            System.out.println(
                    "===================================="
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
                    "PROJECT BUILD EXIT CODE = "
                            + exitCode
            );


            return new BuildResult(
                    exitCode == 0,
                    output.toString()
            );


        } catch (Exception e) {

            return new BuildResult(
                    false,
                    "Build execution failed: "
                            + e.getMessage()
            );
        }
    }


    private boolean isWindows() {

        return System
                .getProperty("os.name")
                .toLowerCase()
                .contains("win");
    }


    // =========================================================
    // RESULT
    // =========================================================

    public static class BuildResult {

        private final boolean success;

        private final String output;


        public BuildResult(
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
}