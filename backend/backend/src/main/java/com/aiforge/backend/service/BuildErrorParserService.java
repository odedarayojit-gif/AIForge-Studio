package com.aiforge.backend.service;

import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.nio.file.Path;
import java.nio.file.Paths;


@Service
public class BuildErrorParserService {

    /*
     * Frontend examples:
     *
     * src/components/ChatBox.jsx:214:18
     *
     * Backend Maven examples:
     *
     * [ERROR] C:/project/Test.java:[42,15] cannot find symbol
     */

    private static final Pattern FRONTEND_PATTERN =
            Pattern.compile(
                    "([^\\s:]+\\.(?:js|jsx|ts|tsx|css)):(\\d+):(\\d+)"
            );

    private static final Pattern MAVEN_PATTERN =
            Pattern.compile(
                    "\\[ERROR]\\s+(.+?\\.java):\\[(\\d+),(\\d+)]\\s*(.*)"
            );

    private static final Pattern GRADLE_JAVA_PATTERN =
            Pattern.compile(
                    "(.+?\\.java):(\\d+):\\s+(error|warning):\\s*(.*)"
            );

    private static final Pattern ANSI_ESCAPE_PATTERN =
            Pattern.compile(
                    "\\u001B\\[[;\\d]*m"
            );

    // =========================================================
    // PARSE BUILD OUTPUT
    // =========================================================
    public List<BuildError> parseErrors(

            String buildOutput,
            String projectRoot
    ) {

        Path rootPath =
                Paths.get(
                                projectRoot
                        )
                        .toAbsolutePath()
                        .normalize();

        List<BuildError> errors =
                new ArrayList<>();

        if (
                buildOutput == null
                        || buildOutput.isBlank()
        ) {
            return errors;
        }

        String[] lines =
                buildOutput.split("\\R");

        String lastFrontendDiagnostic =
                null;

        for (String line : lines) {

            String cleanLine =
                    stripAnsi(
                            line
                    );

            String trimmedLine =
                    cleanLine.trim();


            // -------------------------------------------------
            // Capture frontend diagnostic headline
            // -------------------------------------------------

            if (
                    trimmedLine.startsWith("[MISSING_EXPORT]")
                            ||
                            trimmedLine.startsWith("[UNRESOLVED_IMPORT]")
                            ||
                            trimmedLine.startsWith("[PARSE_ERROR]")
                            ||
                            trimmedLine.startsWith("[SYNTAX_ERROR]")
            ) {

                lastFrontendDiagnostic =
                        trimmedLine;

                System.out.println(
                        "FRONTEND DIAGNOSTIC CAPTURED = "
                                + lastFrontendDiagnostic
                );
            }


            // -------------------------------------------------
            // Try frontend location match
            // -------------------------------------------------

            boolean frontendErrorMatched =
                    parseFrontendError(
                            cleanLine,
                            lastFrontendDiagnostic,
                            errors
                    );


            /*
             * A captured diagnostic belongs only to the next
             * matching frontend source location.
             *
             * Once consumed, clear it so it cannot leak into
             * another unrelated frontend error.
             */
            if (frontendErrorMatched) {

                lastFrontendDiagnostic =
                        null;
            }


            // -------------------------------------------------
// Maven / Java errors
// -------------------------------------------------

            parseMavenError(
                    cleanLine,
                    errors
            );

// -------------------------------------------------
// Gradle / Java errors
// -------------------------------------------------

            parseGradleJavaError(
                    cleanLine,
                    rootPath,
                    errors
            );
        }
        System.out.println(
                "BUILD ERRORS FOUND = "
                        + errors.size()
        );

        for (BuildError error : errors) {

            System.out.println(
                    error
            );
        }


        return errors;
    }

    // =========================================================
    // FRONTEND
    // =========================================================

    private boolean parseFrontendError(
            String line,
            String frontendDiagnostic,
            List<BuildError> errors
    ) {

        Matcher matcher =
                FRONTEND_PATTERN.matcher(
                        line
                );

        if (!matcher.find()) {
            return false;
        }

        String file =
                normalizePath(
                        matcher.group(1)
                );

        String normalizedLowerFile =
                file.toLowerCase();

        if (
                normalizedLowerFile.contains("/node_modules/")
                        || normalizedLowerFile.contains("\\node_modules\\")
                        || normalizedLowerFile.contains("/dist/")
                        || normalizedLowerFile.contains("/target/")
                        || normalizedLowerFile.contains("/build/")
        ) {

            System.out.println(
                    "IGNORED BUILD TOOL / GENERATED FILE = "
                            + file
            );

            return false;
        }

        int lineNumber =
                Integer.parseInt(
                        matcher.group(2)
                );

        int column =
                Integer.parseInt(
                        matcher.group(3)
                );

        String message;

        if (
                frontendDiagnostic != null
                        && !frontendDiagnostic.isBlank()
        ) {

            message =
                    frontendDiagnostic
                            + " | "
                            + line.trim();

        } else {

            message =
                    line.trim();
        }
        addUnique(
                errors,
                new BuildError(
                        file,
                        lineNumber,
                        column,
                        message,
                        "FRONTEND"
                )
        );
        return true;
    }

    // =========================================================
    // MAVEN / JAVA
    // =========================================================

    private void parseMavenError(
            String line,
            List<BuildError> errors
    ) {

        Matcher matcher =
                MAVEN_PATTERN.matcher(
                        line
                );

        if (!matcher.find()) {
            return;
        }

        String file =
                normalizePath(
                        matcher.group(1)
                );

        int lineNumber =
                Integer.parseInt(
                        matcher.group(2)
                );

        int column =
                Integer.parseInt(
                        matcher.group(3)
                );

        String message =
                matcher.group(4) == null
                        ? line.trim()
                        : matcher.group(4).trim();

        addUnique(
                errors,
                new BuildError(
                        file,
                        lineNumber,
                        column,
                        message,
                        "BACKEND"
                )
        );
    }

    // =========================================================
// GRADLE / JAVAC JAVA ERRORS
// =========================================================

    private void parseGradleJavaError(
            String line,
            Path projectRoot,
            List<BuildError> errors
    ) {

        Matcher matcher =
                GRADLE_JAVA_PATTERN.matcher(
                        line
                );

        if (!matcher.find()) {
            return;
        }

        Path absoluteFile =
                Paths.get(
                                matcher.group(1).trim()
                        )
                        .toAbsolutePath()
                        .normalize();
        String file;

        try {

            if (absoluteFile.startsWith(projectRoot)) {

                file =
                        normalizePath(
                                projectRoot
                                        .relativize(
                                                absoluteFile
                                        )
                                        .toString()
                        );

            } else {

                file =
                        normalizePath(
                                matcher.group(1)
                        );
            }

        } catch (Exception e) {

            file =
                    normalizePath(
                            matcher.group(1)
                    );
        }

        int lineNumber =
                Integer.parseInt(
                        matcher.group(2)
                );

        String severity =
                matcher.group(3);

        String message =
                matcher.group(4);

        addUnique(
                errors,
                new BuildError(
                        file,
                        lineNumber,
                        0,
                        message,
                        "BACKEND"
                )
        );

        System.out.println(
                "GRADLE JAVA ERROR FOUND = "
                        + file
                        + ":"
                        + lineNumber
                        + " | "
                        + severity
                        + " | "
                        + message
        );
    }

    // =========================================================
    // DUPLICATE PROTECTION
    // =========================================================

    private void addUnique(
            List<BuildError> errors,
            BuildError newError
    ) {

        boolean exists =
                errors.stream()
                        .anyMatch(
                                error ->
                                        error.getFilePath()
                                                .equals(
                                                        newError.getFilePath()
                                                )
                                                &&
                                                error.getLine()
                                                        == newError.getLine()
                                                &&
                                                error.getColumn()
                                                        == newError.getColumn()
                        );

        if (!exists) {
            errors.add(
                    newError
            );
        }
    }

    // =========================================================
// STRIP ANSI TERMINAL COLOR CODES
// =========================================================

    private String stripAnsi(
            String text
    ) {

        if (text == null) {
            return "";
        }

        return ANSI_ESCAPE_PATTERN
                .matcher(text)
                .replaceAll("");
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

        return path
                .replace("\\", "/")
                .trim();
    }

    // =========================================================
    // RESULT MODEL
    // =========================================================

    public static class BuildError {

        private final String filePath;
        private final int line;
        private final int column;
        private final String message;
        private final String source;

        public BuildError(
                String filePath,
                int line,
                int column,
                String message,
                String source
        ) {
            this.filePath =
                    filePath;

            this.line =
                    line;

            this.column =
                    column;

            this.message =
                    message;

            this.source =
                    source;
        }

        public String getFilePath() {
            return filePath;
        }

        public int getLine() {
            return line;
        }

        public int getColumn() {
            return column;
        }

        public String getMessage() {
            return message;
        }

        public String getSource() {
            return source;
        }

        @Override
        public String toString() {

            return source
                    + " ERROR | "
                    + filePath
                    + ":"
                    + line
                    + ":"
                    + column
                    + " | "
                    + message;
        }
    }
}