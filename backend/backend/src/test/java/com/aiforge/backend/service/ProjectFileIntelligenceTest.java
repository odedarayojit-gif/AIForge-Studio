package com.aiforge.backend.service;

import com.aiforge.backend.controller.ProjectFileIntelligenceController;
import com.aiforge.backend.entity.Project;
import com.aiforge.backend.entity.Role;
import com.aiforge.backend.entity.User;
import com.aiforge.backend.repository.ProjectRepository;
import com.aiforge.backend.repository.UserRepository;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.userdetails.UserDetails;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.web.server.ResponseStatusException;

import java.nio.charset.StandardCharsets;
import java.nio.file.FileSystemException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class ProjectFileIntelligenceTest {

    @TempDir
    Path tempRoot;

    @TempDir
    Path outsideDir;

    private ProjectRepository projectRepository;
    private UserRepository userRepository;
    private WorkspaceSessionService workspaceSessionService;
    private ProjectFileSearchService searchService;
    private ProjectRootResolverService rootResolver;
    private ProjectFileIntelligenceController controller;

    private User owner;
    private User otherUser;
    private Project ownedProject;
    private UserDetails ownerPrincipal;
    private UserDetails otherPrincipal;

    @BeforeEach
    void setUp() throws Exception {
        projectRepository = mock(ProjectRepository.class);
        userRepository = mock(UserRepository.class);
        workspaceSessionService = new WorkspaceSessionService();
        searchService = new ProjectFileSearchService();
        rootResolver = new ProjectRootResolverService(projectRepository);
        ReflectionTestUtils.setField(rootResolver, "projectFileSearchService", searchService);

        controller = new ProjectFileIntelligenceController(rootResolver, searchService, userRepository);
        ReflectionTestUtils.setField(controller, "workspaceSessionService", workspaceSessionService);

        owner = new User();
        owner.setId(1L);
        owner.setEmail("owner@aiforge.test");
        owner.setRole(Role.USER);

        otherUser = new User();
        otherUser.setId(2L);
        otherUser.setEmail("other@aiforge.test");
        otherUser.setRole(Role.USER);

        ownedProject = new Project();
        ownedProject.setId(100L);
        ownedProject.setName("IsolatedRepo");
        ownedProject.setProjectPath(tempRoot.toAbsolutePath().normalize().toString());
        ownedProject.setUserEmail(owner.getEmail());

        ownerPrincipal = new org.springframework.security.core.userdetails.User(owner.getEmail(), "pw", List.of());
        otherPrincipal = new org.springframework.security.core.userdetails.User(otherUser.getEmail(), "pw", List.of());

        when(userRepository.findByEmail(owner.getEmail())).thenReturn(Optional.of(owner));
        when(userRepository.findByEmail(otherUser.getEmail())).thenReturn(Optional.of(otherUser));
        when(projectRepository.findByIdAndUserEmail(100L, owner.getEmail())).thenReturn(Optional.of(ownedProject));
        when(projectRepository.findByUserEmailOrderByCreatedAtDesc(owner.getEmail())).thenReturn(List.of(ownedProject));
        when(projectRepository.findByUserEmailOrderByCreatedAtDesc(otherUser.getEmail())).thenReturn(List.of());

        // Populate isolated fixture tree
        Path javaDir = tempRoot.resolve("backend/src/main/java/com/example");
        Files.createDirectories(javaDir);
        Files.writeString(javaDir.resolve("VoiceBridgeProcessService.java"),
                "package com.example;\npublic class VoiceBridgeProcessService {\n    public void startWorker(String workspaceSessionId) {}\n}\n");
        Files.writeString(javaDir.resolve("CallerService.java"),
                "package com.example;\npublic class CallerService {\n    void run() { String x = \"workspaceSessionId\"; }\n}\n");

        Path pyDir = tempRoot.resolve("voice-bridge");
        Files.createDirectories(pyDir);
        Files.writeString(pyDir.resolve("desktop_control.py"),
                "def capture_desktop_frame():\n    token = 'Bearer secret_jwt_token_123456'\n    return True\n");

        // Excluded & sensitive & binary & oversized files
        Files.createDirectories(tempRoot.resolve("node_modules/pkg"));
        Files.writeString(tempRoot.resolve("node_modules/pkg/index.js"), "function capture_desktop_frame() {}\n");
        Files.createDirectories(tempRoot.resolve(".git"));
        Files.writeString(tempRoot.resolve(".git/config"), "capture_desktop_frame\n");
        Files.writeString(tempRoot.resolve(".env"), "GEMINI_API_KEY=AIzaSyDummySecretValue1234567890\n");
        Files.writeString(tempRoot.resolve("credentials.json"), "{\"secret\":\"topsecret123\"}\n");
        Files.write(tempRoot.resolve("logo.png"), new byte[]{0, 1, 2, 3, 4});
        Files.write(tempRoot.resolve("huge.txt"), ("x".repeat(1_100_000) + "\ncapture_desktop_frame\n").getBytes(StandardCharsets.UTF_8));
        Files.writeString(outsideDir.resolve("outside.txt"), "capture_desktop_frame outside\n");
    }

    @Test
    void rootResolutionRejectsMissingProjectAndWrongOwner() {
        ResponseStatusException noRoot = assertThrows(ResponseStatusException.class, () ->
                controller.searchFiles(otherPrincipal, new ProjectFileIntelligenceController.SearchFilesRequest(
                        "VoiceBridgeProcessService", "filename", null, null, 10, null, null, null, null))
        );
        assertEquals(HttpStatus.NOT_FOUND, noRoot.getStatusCode());

        ResponseStatusException wrongOwner = assertThrows(ResponseStatusException.class, () ->
                controller.searchFiles(otherPrincipal, new ProjectFileIntelligenceController.SearchFilesRequest(
                        "VoiceBridgeProcessService", "filename", null, null, 10, 100L, null, null, null))
        );
        assertEquals(HttpStatus.FORBIDDEN, wrongOwner.getStatusCode());
    }

    @Test
    void filenameContentAndSymbolSearchClassifyDeclarationsExcludeNoiseAndRedactSecrets() {
        // 1. Exact & case-insensitive nested filename search
        Map<String, Object> fnRes = controller.searchFiles(ownerPrincipal,
                new ProjectFileIntelligenceController.SearchFilesRequest(
                        "voicebridgeprocessservice.java", "filename", null, null, 10, 100L, null, null, null)).getBody();
        assertNotNull(fnRes);
        assertEquals(true, fnRes.get("ok"));
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> fnMatches = (List<Map<String, Object>>) fnRes.get("matches");
        assertEquals(1, fnMatches.size());
        assertEquals("backend/src/main/java/com/example/VoiceBridgeProcessService.java", fnMatches.get(0).get("relative_path"));

        // 2. Symbol search ranks declaration before usage
        Map<String, Object> symRes = controller.searchFiles(ownerPrincipal,
                new ProjectFileIntelligenceController.SearchFilesRequest(
                        "VoiceBridgeProcessService", "symbol", "java", null, 10, 100L, null, null, null)).getBody();
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> symMatches = (List<Map<String, Object>>) symRes.get("matches");
        assertFalse(symMatches.isEmpty());
        assertEquals("declaration", symMatches.get(0).get("classification"));
        assertEquals(2, symMatches.get(0).get("line_number"));

        // 3. Content search excludes node_modules/.git/.env/credentials/binary/oversized and redacts secrets
        Map<String, Object> contentRes = controller.searchFiles(ownerPrincipal,
                new ProjectFileIntelligenceController.SearchFilesRequest(
                        "capture_desktop_frame", "content", null, null, 20, 100L, null, null, null)).getBody();
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> contentMatches = (List<Map<String, Object>>) contentRes.get("matches");
        assertEquals(1, contentMatches.size());
        assertEquals("voice-bridge/desktop_control.py", contentMatches.get(0).get("relative_path"));

        Map<String, Object> readRes = controller.readFile(ownerPrincipal,
                new ProjectFileIntelligenceController.ReadFileRequest(
                        "voice-bridge/desktop_control.py", 1, 10, 100L, null, null)).getBody();
        assertEquals(true, readRes.get("ok"));
        String joined = readRes.get("lines").toString();
        assertFalse(joined.contains("secret_jwt_token_123456"));
        assertTrue(joined.contains("[REDACTED_SECRET]"));
    }

    @Test
    void securityRejectsTraversalAbsoluteEscapeSensitiveFilesAndStaleSessions() {
        var traversal = controller.readFile(ownerPrincipal,
                new ProjectFileIntelligenceController.ReadFileRequest(
                        "../../outside.txt", 1, 10, 100L, null, null));
        assertEquals(HttpStatus.BAD_REQUEST, traversal.getStatusCode());

        var absEscape = controller.readFile(ownerPrincipal,
                new ProjectFileIntelligenceController.ReadFileRequest(
                        outsideDir.resolve("outside.txt").toString(), 1, 10, 100L, null, null));
        assertEquals(HttpStatus.BAD_REQUEST, absEscape.getStatusCode());

        var envBlocked = controller.readFile(ownerPrincipal,
                new ProjectFileIntelligenceController.ReadFileRequest(
                        ".env", 1, 10, 100L, null, null));
        assertEquals(HttpStatus.FORBIDDEN, envBlocked.getStatusCode());

        ResponseStatusException staleSession = assertThrows(ResponseStatusException.class, () ->
                controller.searchFiles(ownerPrincipal, new ProjectFileIntelligenceController.SearchFilesRequest(
                        "capture_desktop_frame", "content", null, null, 10, 100L, null, "stale-ws-id", null))
        );
        assertEquals(HttpStatus.FORBIDDEN, staleSession.getStatusCode());
    }

    @Test
    void directoryListingAndCancellationWorkWithinAuthorizedRoot() {
        Map<String, Object> dirRes = controller.listDirectory(ownerPrincipal,
                new ProjectFileIntelligenceController.ListDirectoryRequest(".", null, 50, 100L, null, null)).getBody();
        assertNotNull(dirRes);
        assertEquals(true, dirRes.get("ok"));
        @SuppressWarnings("unchecked")
        List<String> folders = (List<String>) dirRes.get("folders");
        assertTrue(folders.contains("voice-bridge"));
        assertFalse(folders.contains("node_modules"));
        assertFalse(folders.contains(".git"));

        var cancelRes = controller.cancelSearch(ownerPrincipal, "srch-none").getBody();
        assertEquals(true, cancelRes.get("ok"));
        assertEquals(false, cancelRes.get("cancelled"));
    }

    @Test
    void crossUserCancellationRejectedAndCacheIsolatedAndInvalidatedOnRootChange() throws Exception {
        @SuppressWarnings("unchecked")
        ConcurrentHashMap<String, AtomicBoolean> activeSearches =
                (ConcurrentHashMap<String, AtomicBoolean>) ReflectionTestUtils.getField(searchService, "activeSearches");
        assertNotNull(activeSearches);
        AtomicBoolean ownerFlag = new AtomicBoolean(false);
        activeSearches.put(owner.getId() + ":srch-owner-1", ownerFlag);

        // Other user cannot cancel owner's active search
        Map<String, Object> crossCancel = controller.cancelSearch(otherPrincipal, "srch-owner-1").getBody();
        assertNotNull(crossCancel);
        assertEquals(false, crossCancel.get("cancelled"));
        assertFalse(ownerFlag.get());

        // Owner can cancel own active search
        Map<String, Object> ownerCancel = controller.cancelSearch(ownerPrincipal, "srch-owner-1").getBody();
        assertNotNull(ownerCancel);
        assertEquals(true, ownerCancel.get("cancelled"));
        assertTrue(ownerFlag.get());

        // Cache isolation across users even if both projects point to the same path
        Project otherSharedPathProject = new Project();
        otherSharedPathProject.setId(202L);
        otherSharedPathProject.setName("OtherUserRepo");
        otherSharedPathProject.setProjectPath(tempRoot.toAbsolutePath().normalize().toString());
        otherSharedPathProject.setUserEmail(otherUser.getEmail());
        when(projectRepository.findByIdAndUserEmail(202L, otherUser.getEmail())).thenReturn(Optional.of(otherSharedPathProject));

        Map<String, Object> ownerSearch = controller.searchFiles(ownerPrincipal,
                new ProjectFileIntelligenceController.SearchFilesRequest(
                        "capture_desktop_frame", "content", null, null, 10, 100L, null, null, null)).getBody();
        Map<String, Object> otherSearch = controller.searchFiles(otherPrincipal,
                new ProjectFileIntelligenceController.SearchFilesRequest(
                        "capture_desktop_frame", "content", null, null, 10, 202L, null, null, null)).getBody();
        assertNotNull(ownerSearch);
        assertNotNull(otherSearch);
        assertEquals(100L, ownerSearch.get("project_id"));
        assertEquals(202L, otherSearch.get("project_id"));

        // Root-change cache invalidation for owner without evicting otherUser's cache
        Path secondRoot = Files.createDirectories(outsideDir.resolve("second-repo"));
        Files.writeString(secondRoot.resolve("Second.java"), "class Second {}\n");
        Project secondOwned = new Project();
        secondOwned.setId(101L);
        secondOwned.setName("SecondRepo");
        secondOwned.setProjectPath(secondRoot.toAbsolutePath().normalize().toString());
        secondOwned.setUserEmail(owner.getEmail());
        when(projectRepository.findByIdAndUserEmail(101L, owner.getEmail())).thenReturn(Optional.of(secondOwned));

        @SuppressWarnings("unchecked")
        ConcurrentHashMap<String, ?> searchCache =
                (ConcurrentHashMap<String, ?>) ReflectionTestUtils.getField(searchService, "searchCache");
        assertNotNull(searchCache);
        int sizeBeforeSwitch = searchCache.size();
        assertTrue(sizeBeforeSwitch >= 2);

        controller.searchFiles(ownerPrincipal,
                new ProjectFileIntelligenceController.SearchFilesRequest(
                        "Second", "filename", null, null, 10, 101L, null, null, null));

        // Owner's old root entry (100L) is evicted while otherUser's entry (202L) remains
        assertTrue(searchCache.keySet().stream().noneMatch(k -> k.startsWith(owner.getId() + "|100|")));
        assertTrue(searchCache.keySet().stream().anyMatch(k -> k.startsWith(otherUser.getId() + "|202|")));
    }

    @Test
    void oversizedBinarySensitiveAndMultilineSecretsAreBlockedOrRedacted() throws Exception {
        // Oversized and binary files rejected by readFile
        Map<String, Object> hugeRes = controller.readFile(ownerPrincipal,
                new ProjectFileIntelligenceController.ReadFileRequest("huge.txt", 1, 10, 100L, null, null)).getBody();
        assertNotNull(hugeRes);
        assertEquals(false, hugeRes.get("ok"));
        assertEquals("unsupported_file", hugeRes.get("status"));

        Map<String, Object> binRes = controller.readFile(ownerPrincipal,
                new ProjectFileIntelligenceController.ReadFileRequest("logo.png", 1, 10, 100L, null, null)).getBody();
        assertNotNull(binRes);
        assertEquals(false, binRes.get("ok"));
        assertEquals("unsupported_file", binRes.get("status"));

        // Sensitive credentials.json blocked
        var credResp = controller.readFile(ownerPrincipal,
                new ProjectFileIntelligenceController.ReadFileRequest("credentials.json", 1, 10, 100L, null, null));
        assertEquals(HttpStatus.FORBIDDEN, credResp.getStatusCode());
        assertEquals("sensitive_file_blocked", credResp.getBody().get("status"));

        // Multiline PEM private key, multiline YAML secret, and URL credential redaction
        Files.writeString(tempRoot.resolve("config.yml"),
                "db_url: postgres://aiforge:super_db_pass_999@localhost:5432/aiforge\n"
                        + "password:\n"
                        + "  multiline_yaml_secret_888\n"
                        + "-----BEGIN RSA PRIVATE KEY-----\n"
                        + "MIIEowIBAAKCAQEAsecretpembody12345\n"
                        + "-----END RSA PRIVATE KEY-----\n"
                        + "safe_key: public_value\n");

        Map<String, Object> cfgRead = controller.readFile(ownerPrincipal,
                new ProjectFileIntelligenceController.ReadFileRequest("config.yml", 1, 20, 100L, null, null)).getBody();
        assertNotNull(cfgRead);
        assertEquals(true, cfgRead.get("ok"));
        String joined = cfgRead.get("lines").toString();
        assertFalse(joined.contains("super_db_pass_999"));
        assertFalse(joined.contains("multiline_yaml_secret_888"));
        assertFalse(joined.contains("MIIEowIBAAKCAQEAsecretpembody12345"));
        assertTrue(joined.contains("public_value"));
        assertTrue(joined.contains("[REDACTED_SECRET]"));
    }

    @Test
    void symlinkEscapeOutsideAuthorizedRootIsRejected() throws Exception {
        Path linkPath = tempRoot.resolve("escape-link.txt");
        try {
            Files.createSymbolicLink(linkPath, outsideDir.resolve("outside.txt"));
        } catch (FileSystemException | UnsupportedOperationException ex) {
            Assumptions.assumeTrue(false, "OS/user lacks symlink creation privilege in test environment: " + ex.getMessage());
        }

        var readEscape = controller.readFile(ownerPrincipal,
                new ProjectFileIntelligenceController.ReadFileRequest("escape-link.txt", 1, 10, 100L, null, null));
        assertEquals(HttpStatus.BAD_REQUEST, readEscape.getStatusCode());
        assertEquals("invalid_path", readEscape.getBody().get("status"));
    }
}
