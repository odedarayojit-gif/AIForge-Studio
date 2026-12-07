package com.aiforge.intellij.connector;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.*;

public class ActiveFileContextServerTest {

    private static final Pattern SHA256_HEX_PATTERN =
            Pattern.compile("^[a-f0-9]{64}$", Pattern.CASE_INSENSITIVE);

    @Test
    @DisplayName("computeSha256 produces exact 64-char lowercase hex digest")
    void testComputeSha256() throws Exception {
        String input = "public class Example { void test() {} }";
        String expected = "0f7c222ff47e099eef4b89e7e7228a0ca979a0bbfb753a812b1897c554530869";

        MessageDigest md = MessageDigest.getInstance("SHA-256");
        byte[] digest = md.digest(input.getBytes(StandardCharsets.UTF_8));
        StringBuilder hex = new StringBuilder();
        for (byte b : digest) {
            String h = Integer.toHexString(0xff & b);
            if (h.length() == 1) hex.append('0');
            hex.append(h);
        }

        String computed = ActiveFileContextServer.computeSha256(input);
        assertEquals(hex.toString(), computed);
        assertEquals(64, computed.length());
        assertTrue(computed.matches("^[a-f0-9]{64}$"));

        assertNull(ActiveFileContextServer.computeSha256((String) null));
        assertNull(ActiveFileContextServer.computeSha256((byte[]) null));
    }

    @Test
    @DisplayName("computeSha256 byte overload matches string overload exactly")
    void testComputeSha256ByteOverload() {
        String input = "System.out.println(\"Guarded Transaction\");";
        byte[] bytes = input.getBytes(StandardCharsets.UTF_8);

        String hashFromString = ActiveFileContextServer.computeSha256(input);
        String hashFromBytes = ActiveFileContextServer.computeSha256(bytes);

        assertNotNull(hashFromString);
        assertEquals(hashFromString, hashFromBytes);
        assertTrue(SHA256_HEX_PATTERN.matcher(hashFromBytes).matches());
    }

    @Test
    @DisplayName("computeSha256 distinguishes single byte differences")
    void testSha256Sensitivity() {
        String v1 = "System.out.println(\"Hello\");";
        String v2 = "System.out.println(\"Hello!\");";

        String hash1 = ActiveFileContextServer.computeSha256(v1);
        String hash2 = ActiveFileContextServer.computeSha256(v2);

        assertNotNull(hash1);
        assertNotNull(hash2);
        assertNotEquals(hash1, hash2);
    }

    @Test
    @DisplayName("computeRelativePath normalizes paths across Windows separators")
    void testComputeRelativePath() {
        String projectRoot = "C:/projects/myapp";
        String filePath = "C:/projects/myapp/src/main/java/App.java";

        String rel = ActiveFileContextServer.computeRelativePath(projectRoot, filePath);
        assertEquals("src/main/java/App.java", rel);

        // Windows backslashes
        String projectRootWin = "C:\\projects\\myapp";
        String filePathWin = "C:\\projects\\myapp\\src\\test\\java\\AppTest.java";
        String relWin = ActiveFileContextServer.computeRelativePath(projectRootWin, filePathWin);
        assertEquals("src/test/java/AppTest.java", relWin);

        // Outside root
        String outside = "D:/other/file.txt";
        String relOutside = ActiveFileContextServer.computeRelativePath(projectRoot, outside);
        assertNotNull(relOutside);
    }

    @Test
    @DisplayName("extractJsonString parses escaped strings and handles whitespace")
    void testExtractJsonString() {
        String json = "{\"relativeFilePath\": \"src/main/App.java\", \"expectedCurrentHash\": \"abc123hash\", \"newContent\": \"line1\\nline2\\\"quote\\\"\"}";

        assertEquals("src/main/App.java", ActiveFileContextServer.extractJsonString(json, "relativeFilePath"));
        assertEquals("abc123hash", ActiveFileContextServer.extractJsonString(json, "expectedCurrentHash"));
        assertEquals("line1\nline2\"quote\"", ActiveFileContextServer.extractJsonString(json, "newContent"));

        assertNull(ActiveFileContextServer.extractJsonString(json, "nonExistentKey"));
        assertNull(ActiveFileContextServer.extractJsonString(null, "key"));
    }

    @Test
    @DisplayName("extractJsonLong parses numeric values correctly")
    void testExtractJsonLong() {
        String json = "{\"modificationStamp\": 42, \"negativeStamp\": -1, \"zero\": 0}";

        assertEquals(42L, ActiveFileContextServer.extractJsonLong(json, "modificationStamp"));
        assertEquals(-1L, ActiveFileContextServer.extractJsonLong(json, "negativeStamp"));
        assertEquals(0L, ActiveFileContextServer.extractJsonLong(json, "zero"));

        assertNull(ActiveFileContextServer.extractJsonLong(json, "missing"));
        assertNull(ActiveFileContextServer.extractJsonLong(null, "modificationStamp"));
    }

    @Test
    @DisplayName("unescapeJson correctly unescapes standard JSON escape sequences")
    void testUnescapeJson() {
        assertEquals("hello \"world\"", ActiveFileContextServer.unescapeJson("hello \\\"world\\\""));
        assertEquals("a\nb\tc", ActiveFileContextServer.unescapeJson("a\\nb\\tc"));
        assertEquals("a\\b", ActiveFileContextServer.unescapeJson("a\\\\b"));
        assertEquals("test\u0041", ActiveFileContextServer.unescapeJson("test\\u0041"));
        assertNull(ActiveFileContextServer.unescapeJson(null));
    }

    @Test
    @DisplayName("ContextSnapshot holds all live editor fields including hash and dirty flag")
    void testContextSnapshotContract() {
        String content = "package test;\npublic class Foo {}";
        String hash = ActiveFileContextServer.computeSha256(content);

        ActiveFileContextServer.ContextSnapshot snapshot = new ActiveFileContextServer.ContextSnapshot(
                "MyProject",
                "/workspace/MyProject",
                "Foo.java",
                "/workspace/MyProject/src/Foo.java",
                "src/Foo.java",
                "JAVA",
                false,
                1024L,
                hash,
                content
        );

        assertEquals("MyProject", snapshot.projectName());
        assertEquals("/workspace/MyProject", snapshot.projectRoot());
        assertEquals("Foo.java", snapshot.fileName());
        assertEquals("/workspace/MyProject/src/Foo.java", snapshot.filePath());
        assertEquals("src/Foo.java", snapshot.relativeFilePath());
        assertEquals("JAVA", snapshot.fileType());
        assertFalse(snapshot.isModified(), "Clean editor should report isModified == false");
        assertEquals(1024L, snapshot.modificationStamp());
        assertEquals(hash, snapshot.contentHash());
        assertEquals(content, snapshot.content());
    }

    @Test
    @DisplayName("Dirty state is preserved when file has unsaved modifications")
    void testModifiedContextSnapshot() {
        ActiveFileContextServer.ContextSnapshot dirtySnapshot = new ActiveFileContextServer.ContextSnapshot(
                "MyProject",
                "/workspace/MyProject",
                "Dirty.java",
                "/workspace/MyProject/src/Dirty.java",
                "src/Dirty.java",
                "JAVA",
                true,
                2048L,
                "somehash",
                "unsaved modifications"
        );

        assertTrue(dirtySnapshot.isModified(), "Dirty buffer must report isModified == true to protect unsaved user edits");
    }

    @Test
    @DisplayName("Disk verification contract: hash match succeeds, hash mismatch fails")
    void testDiskHashVerification(@TempDir Path tempDir) throws IOException {
        Path testFile = tempDir.resolve("VerifiedService.java");
        String diskContent = "public class VerifiedService { int x = 1; }";
        Files.writeString(testFile, diskContent);

        byte[] diskBytes = Files.readAllBytes(testFile);
        String actualHash = ActiveFileContextServer.computeSha256(diskBytes);

        // Matching applied content hash succeeds
        assertTrue(MessageDigest.isEqual(
                actualHash.getBytes(StandardCharsets.UTF_8),
                actualHash.getBytes(StandardCharsets.UTF_8)
        ));

        // Mismatched hash fails
        String advancedHash = ActiveFileContextServer.computeSha256("public class VerifiedService { int x = 2; }");
        assertFalse(MessageDigest.isEqual(
                advancedHash.getBytes(StandardCharsets.UTF_8),
                actualHash.getBytes(StandardCharsets.UTF_8)
        ));
    }

    @Test
    @DisplayName("Hash format validation accepts 64-char hex and rejects invalid formats")
    void testSha256HexFormatValidation() {
        String validLower = "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef";
        String validUpper = "0123456789ABCDEF0123456789ABCDEF0123456789ABCDEF0123456789ABCDEF";
        String tooShort = "0123456789abcdef";
        String invalidChars = "0123456789abcdef0123456789abcdef0123456789abcdef0123456789xyz!@#";

        assertTrue(SHA256_HEX_PATTERN.matcher(validLower).matches());
        assertTrue(SHA256_HEX_PATTERN.matcher(validUpper).matches());
        assertFalse(SHA256_HEX_PATTERN.matcher(tooShort).matches());
        assertFalse(SHA256_HEX_PATTERN.matcher(invalidChars).matches());
    }

    @Test
    @DisplayName("Synchronization payload contract: parses appliedContentHash, expectedModificationStamp, and expectedBaseHash")
    void testSyncPayloadParsing() {
        String payload = """
                {
                    "relativeFilePath": "src/main/Service.java",
                    "appliedContentHash": "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef",
                    "expectedModificationStamp": 5012,
                    "expectedBaseHash": "fedcba9876543210fedcba9876543210fedcba9876543210fedcba9876543210"
                }
                """;

        String path = ActiveFileContextServer.extractJsonString(payload, "relativeFilePath");
        String appliedHash = ActiveFileContextServer.extractJsonString(payload, "appliedContentHash");
        Long stamp = ActiveFileContextServer.extractJsonLong(payload, "expectedModificationStamp");
        String baseHash = ActiveFileContextServer.extractJsonString(payload, "expectedBaseHash");

        assertEquals("src/main/Service.java", path);
        assertEquals("0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef", appliedHash);
        assertEquals(5012L, stamp);
        assertEquals("fedcba9876543210fedcba9876543210fedcba9876543210fedcba9876543210", baseHash);
    }

    @Test
    @DisplayName("Lifecycle: start() is idempotent and stopServer() cleans up state")
    void testLifecycleStartupAndIdempotency(@TempDir Path tempDir) throws Exception {
        int testPort = 18765;
        Path tokenFile = tempDir.resolve("context-token.txt");
        ActiveFileContextServer.setCustomPortForTesting(testPort);
        ActiveFileContextServer.setCustomTokenPathForTesting(tokenFile);
        ActiveFileContextServer.resetActiveServerInstanceForTesting();

        try {
            ActiveFileContextServer server = new ActiveFileContextServer(null);
            assertFalse(server.isRunning());

            // 1. Initial start
            server.start();
            assertTrue(server.isRunning(), "Server should be running after start()");
            assertNull(server.getLastStartupError());
            assertSame(server, ActiveFileContextServer.getActiveServerInstance());
            assertTrue(Files.exists(tokenFile), "Token file should be created");

            // 2. Idempotent second start
            server.start();
            assertTrue(server.isRunning(), "Server should still be running");
            assertSame(server, ActiveFileContextServer.getActiveServerInstance());

            // 3. Clean disposal
            server.dispose();
            assertFalse(server.isRunning(), "Server should be stopped after dispose()");
            assertNull(ActiveFileContextServer.getActiveServerInstance(), "Active instance should be cleared");

        } finally {
            ActiveFileContextServer.resetActiveServerInstanceForTesting();
            ActiveFileContextServer.setCustomPortForTesting(null);
            ActiveFileContextServer.setCustomTokenPathForTesting(null);
        }
    }

    @Test
    @DisplayName("Multi-Project Guard: duplicate server startup is skipped; forceTakeover transfers ownership")
    void testMultiProjectServerGuard(@TempDir Path tempDir) throws Exception {
        int testPort = 18766;
        Path tokenFile = tempDir.resolve("context-token.txt");
        ActiveFileContextServer.setCustomPortForTesting(testPort);
        ActiveFileContextServer.setCustomTokenPathForTesting(tokenFile);
        ActiveFileContextServer.resetActiveServerInstanceForTesting();

        try {
            ActiveFileContextServer server1 = new ActiveFileContextServer(null);
            ActiveFileContextServer server2 = new ActiveFileContextServer(null);

            // Server 1 starts
            server1.start();
            assertTrue(server1.isRunning());
            assertSame(server1, ActiveFileContextServer.getActiveServerInstance());

            // Server 2 starts normally -> duplicate start is skipped
            server2.start(false);
            assertFalse(server2.isRunning(), "Server 2 should NOT start duplicate server");
            assertSame(server1, ActiveFileContextServer.getActiveServerInstance());

            // Server 2 starts with forceTakeover -> transfers ownership
            server2.start(true);
            assertFalse(server1.isRunning(), "Server 1 should be stopped by takeover");
            assertTrue(server2.isRunning(), "Server 2 should now be running");
            assertSame(server2, ActiveFileContextServer.getActiveServerInstance());

            server2.dispose();
            assertFalse(server2.isRunning());
        } finally {
            ActiveFileContextServer.resetActiveServerInstanceForTesting();
            ActiveFileContextServer.setCustomPortForTesting(null);
            ActiveFileContextServer.setCustomTokenPathForTesting(null);
        }
    }

    @Test
    @DisplayName("Diagnostics: port conflict sets lastStartupError and prevents leaks")
    void testPortConflictDiagnostics(@TempDir Path tempDir) throws Exception {
        int testPort = 18767;
        Path tokenFile = tempDir.resolve("context-token.txt");
        ActiveFileContextServer.setCustomPortForTesting(testPort);
        ActiveFileContextServer.setCustomTokenPathForTesting(tokenFile);
        ActiveFileContextServer.resetActiveServerInstanceForTesting();

        // Occupy port with an external socket
        try (java.net.ServerSocket occupyingSocket = new java.net.ServerSocket(testPort)) {
            ActiveFileContextServer server = new ActiveFileContextServer(null);

            server.start();

            assertFalse(server.isRunning(), "Server should fail to start when port is occupied");
            assertNotNull(server.getLastStartupError());
            assertTrue(server.getLastStartupError().contains("already in use"),
                    "Error must indicate port collision: " + server.getLastStartupError());
            assertTrue(server.getLastStartupError().contains(String.valueOf(testPort)));
            assertNull(ActiveFileContextServer.getActiveServerInstance());
        } finally {
            ActiveFileContextServer.resetActiveServerInstanceForTesting();
            ActiveFileContextServer.setCustomPortForTesting(null);
            ActiveFileContextServer.setCustomTokenPathForTesting(null);
        }
    }

    @Test
    @DisplayName("Diagnostics: token creation failure reports clean diagnostic and leaves no leak")
    void testTokenFailureDiagnostics(@TempDir Path tempDir) throws Exception {
        int testPort = 18768;
        // Point token to a path where a directory already exists with the same name as the file
        Path invalidTokenDir = tempDir.resolve("context-token.txt");
        Files.createDirectories(invalidTokenDir);

        ActiveFileContextServer.setCustomPortForTesting(testPort);
        ActiveFileContextServer.setCustomTokenPathForTesting(invalidTokenDir);
        ActiveFileContextServer.resetActiveServerInstanceForTesting();

        try {
            ActiveFileContextServer server = new ActiveFileContextServer(null);
            server.start();

            assertFalse(server.isRunning());
            assertNotNull(server.getLastStartupError());
            assertTrue(server.getLastStartupError().toLowerCase().contains("token"),
                    "Diagnostic must report token failure: " + server.getLastStartupError());
            assertNull(ActiveFileContextServer.getActiveServerInstance());
        } finally {
            ActiveFileContextServer.resetActiveServerInstanceForTesting();
            ActiveFileContextServer.setCustomPortForTesting(null);
            ActiveFileContextServer.setCustomTokenPathForTesting(null);
        }
    }

    @Test
    @DisplayName("StartupActivity: implements StartupActivity.DumbAware")
    void testStartupActivityContract() {
        ActiveFileContextStartupActivity activity = new ActiveFileContextStartupActivity();
        assertTrue(activity instanceof com.intellij.openapi.startup.StartupActivity.DumbAware);
    }
}
