package com.aiforge.backend.service;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class ProjectFileTestRunnerServiceTest {

    @Test
    void rejectsInvalidSuiteAndDisallowedTestFilter(@TempDir Path tmpDir) {
        ProjectFileTestRunnerService runner = new ProjectFileTestRunnerService();
        ProjectRootResolverService.ResolvedProjectRoot root =
                new ProjectRootResolverService.ResolvedProjectRoot(1L, "Disposable", tmpDir, "explicit_project");

        Map<String, Object> badSuite = runner.runTests(root, "rm -rf /", null, 30);
        assertEquals(false, badSuite.get("ok"));
        assertEquals("invalid_test_suite", badSuite.get("status"));

        Map<String, Object> badFilter = runner.runTests(root, "backend_maven", "FooTest; whoami", 30);
        assertEquals(false, badFilter.get("ok"));
        assertEquals("invalid_test_filter", badFilter.get("status"));
    }

    @Test
    void runsAllowlistedPythonUnitTestInsideDisposableRootAndRedactsSecrets(@TempDir Path tmpDir) throws Exception {
        Path testFile = tmpDir.resolve("test_sample_ok.py");
        Files.writeString(testFile, """
                import unittest
                class SampleOkTest(unittest.TestCase):
                    def test_ok(self):
                        print("Authorization: Bearer sk-secret-token-1234567890")
                        self.assertEqual(2 + 2, 4)
                if __name__ == "__main__":
                    unittest.main()
                """);

        ProjectFileTestRunnerService runner = new ProjectFileTestRunnerService();
        ProjectRootResolverService.ResolvedProjectRoot root =
                new ProjectRootResolverService.ResolvedProjectRoot(99L, "DisposablePy", tmpDir, "explicit_project");

        Map<String, Object> res = runner.runTests(root, "python_unittest", "test_sample_ok", 30);
        assertEquals(true, res.get("ok"));
        assertEquals("tests_passed", res.get("status"));
        assertEquals(0, res.get("exit_code"));
        String output = String.valueOf(res.get("output"));
        assertFalse(output.contains("sk-secret-token-1234567890"));
    }
}
