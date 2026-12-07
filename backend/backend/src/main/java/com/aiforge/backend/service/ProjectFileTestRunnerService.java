package com.aiforge.backend.service;

import org.springframework.stereotype.Service;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

/**
 * Safe, allowlisted project test runner bound strictly to an authorized project root.
 * Executes only recognized build/test presets without arbitrary shell command evaluation.
 */
@Service
public class ProjectFileTestRunnerService {

    public static final int DEFAULT_TIMEOUT_SECONDS = 90;
    public static final int MIN_TIMEOUT_SECONDS = 10;
    public static final int MAX_TIMEOUT_SECONDS = 120;
    public static final int MAX_OUTPUT_CHARS = 65536;

    private static final Pattern SAFE_TEST_FILTER_PATTERN = Pattern.compile("^[A-Za-z0-9_.*,#+-]{1,160}$");

    public Map<String, Object> runTests(
            ProjectRootResolverService.ResolvedProjectRoot root,
            String requestedSuite,
            String testFilter,
            Integer timeoutSeconds
    ) {
        if (root == null || root.realRoot() == null) {
            return Map.of("ok", false, "status", "invalid_project_root", "message", "Authorized project root is required.");
        }
        String suite = normalizeSuite(requestedSuite);
        if (suite == null) {
            return Map.of(
                    "ok", false,
                    "status", "invalid_test_suite",
                    "message", "Supported suites are: auto, backend_maven, frontend_vitest, python_unittest."
            );
        }

        String cleanFilter = testFilter == null ? "" : testFilter.trim();
        if (!cleanFilter.isEmpty() && !SAFE_TEST_FILTER_PATTERN.matcher(cleanFilter).matches()) {
            return Map.of(
                    "ok", false,
                    "status", "invalid_test_filter",
                    "message", "Test filter contains disallowed characters."
            );
        }

        int boundedTimeout = timeoutSeconds == null
                ? DEFAULT_TIMEOUT_SECONDS
                : Math.max(MIN_TIMEOUT_SECONDS, Math.min(MAX_TIMEOUT_SECONDS, timeoutSeconds));

        ResolvedCommand resolved = resolveCommand(root.realRoot(), suite, cleanFilter);
        if (!resolved.valid()) {
            return Map.of(
                    "ok", false,
                    "status", "test_runner_unavailable",
                    "suite", resolved.suite(),
                    "message", resolved.errorMessage()
            );
        }

        long started = System.currentTimeMillis();
        Process process = null;
        try {
            ProcessBuilder pb = new ProcessBuilder(resolved.command());
            pb.directory(resolved.workingDirectory().toFile());
            pb.redirectErrorStream(true);
            process = pb.start();

            StringBuilder outputBuf = new StringBuilder();
            boolean truncated = false;
            try (BufferedReader reader = new BufferedReader(
                    new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8)
            )) {
                String line;
                while ((line = reader.readLine()) != null) {
                    if (outputBuf.length() < MAX_OUTPUT_CHARS) {
                        outputBuf.append(line).append('\n');
                    } else {
                        truncated = true;
                    }
                }
            }

            boolean finished = process.waitFor(boundedTimeout, TimeUnit.SECONDS);
            long durationMs = Math.max(1L, System.currentTimeMillis() - started);
            if (!finished) {
                process.destroy();
                process.waitFor(2, TimeUnit.SECONDS);
                Map<String, Object> timeoutOut = new LinkedHashMap<>();
                timeoutOut.put("ok", false);
                timeoutOut.put("status", "test_timeout");
                timeoutOut.put("suite", resolved.suite());
                timeoutOut.put("project_id", root.projectId());
                timeoutOut.put("project_name", root.projectName());
                timeoutOut.put("working_directory", resolved.workingDirectory().toString());
                timeoutOut.put("command", String.join(" ", resolved.command()));
                timeoutOut.put("exit_code", -1);
                timeoutOut.put("timed_out", true);
                timeoutOut.put("duration_ms", durationMs);
                timeoutOut.put("output", redactOutput(outputBuf.toString(), truncated));
                return timeoutOut;
            }

            int exitCode = process.exitValue();
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("ok", exitCode == 0);
            out.put("status", exitCode == 0 ? "tests_passed" : "tests_failed");
            out.put("suite", resolved.suite());
            out.put("project_id", root.projectId());
            out.put("project_name", root.projectName());
            out.put("project_root", root.realRoot().toString());
            out.put("working_directory", resolved.workingDirectory().toString());
            out.put("command", String.join(" ", resolved.command()));
            out.put("exit_code", exitCode);
            out.put("timed_out", false);
            out.put("duration_ms", durationMs);
            out.put("output", redactOutput(outputBuf.toString(), truncated));
            return out;
        } catch (Exception ex) {
            if (process != null && process.isAlive()) {
                process.destroy();
            }
            return Map.of(
                    "ok", false,
                    "status", "test_execution_error",
                    "suite", resolved.suite(),
                    "message", "Failed to run tests: " + ex.getMessage()
            );
        }
    }

    private static String normalizeSuite(String raw) {
        if (raw == null || raw.isBlank()) {
            return "auto";
        }
        String norm = raw.trim().toLowerCase(Locale.ROOT);
        return switch (norm) {
            case "auto", "backend_maven", "frontend_vitest", "python_unittest" -> norm;
            default -> null;
        };
    }

    private static ResolvedCommand resolveCommand(Path realRoot, String suite, String filter) {
        boolean isWindows = System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win");
        String effectiveSuite = suite;
        if ("auto".equals(suite)) {
            if (Files.exists(realRoot.resolve("backend/backend/pom.xml")) || Files.exists(realRoot.resolve("pom.xml"))) {
                effectiveSuite = "backend_maven";
            } else if (Files.exists(realRoot.resolve("frontend/package.json")) || Files.exists(realRoot.resolve("package.json"))) {
                effectiveSuite = "frontend_vitest";
            } else if (Files.exists(realRoot.resolve("voice-bridge")) || Files.exists(realRoot.resolve("pytest.ini"))) {
                effectiveSuite = "python_unittest";
            } else {
                return ResolvedCommand.invalid("auto", "No supported Maven, Node, or Python test project detected in root.");
            }
        }

        return switch (effectiveSuite) {
            case "backend_maven" -> {
                Path backendDir = Files.exists(realRoot.resolve("backend/backend/pom.xml"))
                        ? realRoot.resolve("backend/backend")
                        : (Files.exists(realRoot.resolve("pom.xml")) ? realRoot : null);
                if (backendDir == null) {
                    yield ResolvedCommand.invalid("backend_maven", "pom.xml not found in authorized project.");
                }
                List<String> cmd = new ArrayList<>();
                if (isWindows && Files.exists(backendDir.resolve("mvnw.cmd"))) {
                    cmd.add(backendDir.resolve("mvnw.cmd").toString());
                } else if (!isWindows && Files.exists(backendDir.resolve("mvnw"))) {
                    cmd.add(backendDir.resolve("mvnw").toString());
                } else {
                    cmd.add(isWindows ? "mvn.cmd" : "mvn");
                }
                if (!filter.isEmpty()) {
                    cmd.add("-Dtest=" + filter);
                }
                cmd.add("test");
                yield ResolvedCommand.ok("backend_maven", backendDir, cmd);
            }
            case "frontend_vitest" -> {
                Path feDir = Files.exists(realRoot.resolve("frontend/package.json"))
                        ? realRoot.resolve("frontend")
                        : (Files.exists(realRoot.resolve("package.json")) ? realRoot : null);
                if (feDir == null) {
                    yield ResolvedCommand.invalid("frontend_vitest", "package.json not found in authorized project.");
                }
                List<String> cmd = new ArrayList<>();
                cmd.add(isWindows ? "npm.cmd" : "npm");
                cmd.add("test");
                yield ResolvedCommand.ok("frontend_vitest", feDir, cmd);
            }
            case "python_unittest" -> {
                Path pyDir = Files.isDirectory(realRoot.resolve("voice-bridge"))
                        ? realRoot.resolve("voice-bridge")
                        : realRoot;
                Path venvPy = isWindows
                        ? pyDir.resolve(".venv/Scripts/python.exe")
                        : pyDir.resolve(".venv/bin/python");
                String pythonExe = Files.exists(venvPy) ? venvPy.toString() : "python";
                List<String> cmd = new ArrayList<>();
                cmd.add(pythonExe);
                cmd.add("-m");
                cmd.add("unittest");
                if (!filter.isEmpty()) {
                    cmd.add(filter);
                } else {
                    cmd.add("discover");
                }
                cmd.add("-v");
                yield ResolvedCommand.ok("python_unittest", pyDir, cmd);
            }
            default -> ResolvedCommand.invalid(effectiveSuite, "Unsupported test suite.");
        };
    }

    private static String redactOutput(String raw, boolean truncated) {
        List<String> lines = raw.lines().toList();
        List<String> redacted = ProjectFileSearchService.redactLines(lines);
        String joined = String.join("\n", redacted);
        return truncated ? joined + "\n... [output truncated]" : joined;
    }

    private record ResolvedCommand(boolean valid, String suite, Path workingDirectory, List<String> command, String errorMessage) {
        static ResolvedCommand ok(String suite, Path dir, List<String> cmd) {
            return new ResolvedCommand(true, suite, dir, cmd, "");
        }

        static ResolvedCommand invalid(String suite, String message) {
            return new ResolvedCommand(false, suite, null, List.of(), message);
        }
    }
}
