package com.aiforge.backend.controller;

import com.aiforge.backend.entity.User;
import com.aiforge.backend.repository.UserRepository;
import com.aiforge.backend.service.DocumentDiscoveryService;
import com.aiforge.backend.service.ProjectFileSearchService;
import com.aiforge.backend.service.ProjectFileTestRunnerService;
import com.aiforge.backend.service.ProjectRootResolverService;
import com.aiforge.backend.service.ProjectService;
import com.aiforge.backend.service.WorkspaceSessionService;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.core.userdetails.UserDetails;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;

@RestController
@RequestMapping("/api/v1/project-files")
public class ProjectFileIntelligenceController {

    private final ProjectRootResolverService rootResolver;
    private final ProjectFileSearchService fileSearchService;
    private final UserRepository userRepository;

    @Autowired(required = false)
    private WorkspaceSessionService workspaceSessionService;

    @Autowired(required = false)
    private ProjectFileTestRunnerService projectFileTestRunnerService;

    @Autowired(required = false)
    private DocumentDiscoveryService documentDiscoveryService;

    @Autowired(required = false)
    private ProjectService projectService;

    public ProjectFileIntelligenceController(
            ProjectRootResolverService rootResolver,
            ProjectFileSearchService fileSearchService,
            UserRepository userRepository
    ) {
        this.rootResolver = rootResolver;
        this.fileSearchService = fileSearchService;
        this.userRepository = userRepository;
    }

    @PostMapping("/search")
    public ResponseEntity<Map<String, Object>> searchFiles(
            @AuthenticationPrincipal UserDetails principal,
            @RequestBody(required = false) SearchFilesRequest request
    ) {
        User user = getAuthenticatedUser(principal);
        if (request != null && request.workspaceSessionId() != null && !request.workspaceSessionId().isBlank()) {
            validateWorkspaceSession(user.getId(), request.workspaceSessionId());
        }
        ProjectRootResolverService.ResolvedProjectRoot root = rootResolver.resolveActiveRoot(
                user,
                request != null ? request.projectId() : null,
                request != null ? request.rootDirectory() : null
        );
        try {
            Map<String, Object> res = fileSearchService.search(
                    user.getId(),
                    root,
                    request != null ? request.query() : "",
                    request != null ? request.searchMode() : "content",
                    request != null ? request.extensionFilter() : null,
                    request != null ? request.relativeDirectory() : null,
                    request != null ? request.limit() : null,
                    request != null ? request.searchId() : null
            );
            return ResponseEntity.ok(res);
        } catch (IllegalArgumentException ex) {
            return ResponseEntity.badRequest().body(Map.of("ok", false, "status", "invalid_path", "message", ex.getMessage()));
        }
    }

    @PostMapping("/cancel/{searchId}")
    public ResponseEntity<Map<String, Object>> cancelSearch(
            @AuthenticationPrincipal UserDetails principal,
            @PathVariable String searchId
    ) {
        User user = getAuthenticatedUser(principal);
        boolean cancelled = fileSearchService.cancelSearch(user.getId(), searchId);
        return ResponseEntity.ok(Map.of("ok", true, "search_id", searchId, "cancelled", cancelled));
    }

    @PostMapping("/list-directory")
    public ResponseEntity<Map<String, Object>> listDirectory(
            @AuthenticationPrincipal UserDetails principal,
            @RequestBody(required = false) ListDirectoryRequest request
    ) {
        User user = getAuthenticatedUser(principal);
        if (request != null && request.workspaceSessionId() != null && !request.workspaceSessionId().isBlank()) {
            validateWorkspaceSession(user.getId(), request.workspaceSessionId());
        }
        ProjectRootResolverService.ResolvedProjectRoot root = rootResolver.resolveActiveRoot(
                user,
                request != null ? request.projectId() : null,
                request != null ? request.rootDirectory() : null
        );
        try {
            Map<String, Object> res = fileSearchService.listDirectory(
                    root,
                    request != null ? request.relativeDirectory() : ".",
                    request != null ? request.extensionFilter() : null,
                    request != null ? request.limit() : null
            );
            return ResponseEntity.ok(res);
        } catch (IllegalArgumentException ex) {
            return ResponseEntity.badRequest().body(Map.of("ok", false, "status", "invalid_path", "message", ex.getMessage()));
        }
    }

    @PostMapping("/read")
    public ResponseEntity<Map<String, Object>> readFile(
            @AuthenticationPrincipal UserDetails principal,
            @RequestBody(required = false) ReadFileRequest request
    ) {
        User user = getAuthenticatedUser(principal);
        if (request != null && request.workspaceSessionId() != null && !request.workspaceSessionId().isBlank()) {
            validateWorkspaceSession(user.getId(), request.workspaceSessionId());
        }
        ProjectRootResolverService.ResolvedProjectRoot root = rootResolver.resolveActiveRoot(
                user,
                request != null ? request.projectId() : null,
                request != null ? request.rootDirectory() : null
        );
        try {
            Map<String, Object> res = fileSearchService.readFile(
                    root,
                    request != null ? request.relativePath() : "",
                    request != null ? request.startLine() : null,
                    request != null ? request.endLine() : null
            );
            if (!Boolean.TRUE.equals(res.get("ok")) && "sensitive_file_blocked".equals(res.get("status"))) {
                return ResponseEntity.status(HttpStatus.FORBIDDEN).body(res);
            }
            return ResponseEntity.ok(res);
        } catch (IllegalArgumentException ex) {
            return ResponseEntity.badRequest().body(Map.of("ok", false, "status", "invalid_path", "message", ex.getMessage()));
        }
    }

    @PostMapping("/open-check")
    public ResponseEntity<Map<String, Object>> verifyOpenTarget(
            @AuthenticationPrincipal UserDetails principal,
            @RequestBody(required = false) OpenCheckRequest request
    ) {
        User user = getAuthenticatedUser(principal);
        if (request != null && request.workspaceSessionId() != null && !request.workspaceSessionId().isBlank()) {
            validateWorkspaceSession(user.getId(), request.workspaceSessionId());
        }
        ProjectRootResolverService.ResolvedProjectRoot root = rootResolver.resolveActiveRoot(
                user,
                request != null ? request.projectId() : null,
                request != null ? request.rootDirectory() : null
        );
        if (request == null || request.relativePath() == null || request.relativePath().isBlank()) {
            return ResponseEntity.badRequest().body(Map.of("ok", false, "status", "invalid_path", "message", "relativePath is required."));
        }
        try {
            Path verified = fileSearchService.resolveSafePath(root.realRoot(), request.relativePath().trim(), false);
            String rel = root.realRoot().relativize(verified).toString().replace('\\', '/');
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("ok", true);
            out.put("status", "verified");
            out.put("project_id", root.projectId());
            out.put("project_root", root.realRoot().toString());
            out.put("relative_path", rel);
            out.put("canonical_path", verified.toString());
            if (request.lineNumber() != null && request.lineNumber() > 0) {
                out.put("line_number", request.lineNumber());
            }
            return ResponseEntity.ok(out);
        } catch (IllegalArgumentException ex) {
            return ResponseEntity.badRequest().body(Map.of("ok", false, "status", "invalid_path", "message", ex.getMessage()));
        }
    }

    @PostMapping("/run-tests")
    public ResponseEntity<Map<String, Object>> runProjectTests(
            @AuthenticationPrincipal UserDetails principal,
            @RequestBody(required = false) RunTestsRequest request
    ) {
        User user = getAuthenticatedUser(principal);
        if (request != null && request.workspaceSessionId() != null && !request.workspaceSessionId().isBlank()) {
            validateWorkspaceSession(user.getId(), request.workspaceSessionId());
        }
        ProjectRootResolverService.ResolvedProjectRoot root = rootResolver.resolveActiveRoot(
                user,
                request != null ? request.projectId() : null,
                request != null ? request.rootDirectory() : null
        );
        ProjectFileTestRunnerService runner = projectFileTestRunnerService != null
                ? projectFileTestRunnerService
                : new ProjectFileTestRunnerService();
        Map<String, Object> result = runner.runTests(
                root,
                request != null ? request.suite() : "auto",
                request != null ? request.testFilter() : null,
                request != null ? request.timeoutSeconds() : null
        );
        String status = String.valueOf(result.getOrDefault("status", ""));
        if ("invalid_test_suite".equals(status) || "invalid_test_filter".equals(status) || "invalid_project_root".equals(status)) {
            return ResponseEntity.badRequest().body(result);
        }
        return ResponseEntity.ok(result);
    }

    @GetMapping("/authorized-folders")
    public ResponseEntity<Map<String, Object>> listAuthorizedFolders(
            @AuthenticationPrincipal UserDetails principal
    ) {
        User user = getAuthenticatedUser(principal);
        if (documentDiscoveryService == null) {
            return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
                    .body(Map.of("ok", false, "message", "DocumentDiscoveryService unavailable."));
        }
        return ResponseEntity.ok(documentDiscoveryService.listAuthorizedFolders(user));
    }

    @PostMapping("/authorize-folder")
    public ResponseEntity<Map<String, Object>> authorizeFolder(
            @AuthenticationPrincipal UserDetails principal,
            @RequestBody(required = false) AuthorizeFolderRequest request
    ) {
        User user = getAuthenticatedUser(principal);
        if (documentDiscoveryService == null) {
            return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
                    .body(Map.of("ok", false, "message", "DocumentDiscoveryService unavailable."));
        }
        Map<String, Object> res = documentDiscoveryService.authorizeFolder(
                user,
                projectService,
                request != null ? request.preset() : null,
                request != null ? request.folderPath() : null,
                request != null ? request.name() : null
        );
        if (!Boolean.TRUE.equals(res.get("ok"))) {
            return ResponseEntity.badRequest().body(res);
        }
        return ResponseEntity.ok(res);
    }

    @PostMapping("/discover-documents")
    public ResponseEntity<Map<String, Object>> discoverDocuments(
            @AuthenticationPrincipal UserDetails principal,
            @RequestBody(required = false) DiscoverDocumentsRequest request
    ) {
        User user = getAuthenticatedUser(principal);
        if (request != null && request.workspaceSessionId() != null && !request.workspaceSessionId().isBlank()) {
            validateWorkspaceSession(user.getId(), request.workspaceSessionId());
        }
        if (documentDiscoveryService == null) {
            return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
                    .body(Map.of("ok", false, "message", "DocumentDiscoveryService unavailable."));
        }
        Map<String, Object> res = documentDiscoveryService.discoverDocuments(
                user,
                request != null ? request.query() : "",
                request != null ? request.projectId() : null,
                request != null ? request.limit() : null
        );
        return ResponseEntity.ok(res);
    }

    @PostMapping("/read-document")
    public ResponseEntity<Map<String, Object>> readDocument(
            @AuthenticationPrincipal UserDetails principal,
            @RequestBody(required = false) ReadDocumentRequest request
    ) {
        User user = getAuthenticatedUser(principal);
        if (request != null && request.workspaceSessionId() != null && !request.workspaceSessionId().isBlank()) {
            validateWorkspaceSession(user.getId(), request.workspaceSessionId());
        }
        if (documentDiscoveryService == null) {
            return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
                    .body(Map.of("ok", false, "message", "DocumentDiscoveryService unavailable."));
        }
        try {
            Map<String, Object> res = documentDiscoveryService.readDocument(
                    user,
                    request != null ? request.projectId() : null,
                    request != null ? request.relativePath() : ""
            );
            return ResponseEntity.ok(res);
        } catch (IllegalArgumentException ex) {
            return ResponseEntity.badRequest().body(Map.of("ok", false, "status", "invalid_path", "message", ex.getMessage()));
        }
    }

    private void validateWorkspaceSession(Long userId, String workspaceSessionId) {
        if (workspaceSessionService == null || !workspaceSessionService.isSessionActiveForUser(userId, workspaceSessionId)) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "workspace_session_required");
        }
    }

    private User getAuthenticatedUser(UserDetails principal) {
        if (principal == null || principal.getUsername() == null) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "Authentication required.");
        }
        return userRepository.findByEmail(principal.getUsername())
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.UNAUTHORIZED, "User not found."));
    }

    public record SearchFilesRequest(
            String query,
            String searchMode,
            String extensionFilter,
            String relativeDirectory,
            Integer limit,
            Long projectId,
            String rootDirectory,
            String workspaceSessionId,
            String searchId
    ) {}

    public record ListDirectoryRequest(
            String relativeDirectory,
            String extensionFilter,
            Integer limit,
            Long projectId,
            String rootDirectory,
            String workspaceSessionId
    ) {}

    public record ReadFileRequest(
            String relativePath,
            Integer startLine,
            Integer endLine,
            Long projectId,
            String rootDirectory,
            String workspaceSessionId
    ) {}

    public record OpenCheckRequest(
            String relativePath,
            Integer lineNumber,
            Long projectId,
            String rootDirectory,
            String workspaceSessionId
    ) {}

    public record RunTestsRequest(
            String suite,
            String testFilter,
            Integer timeoutSeconds,
            Long projectId,
            String rootDirectory,
            String workspaceSessionId
    ) {}

    public record AuthorizeFolderRequest(
            String preset,
            String folderPath,
            String name
    ) {}

    public record DiscoverDocumentsRequest(
            String query,
            Long projectId,
            Integer limit,
            String workspaceSessionId
    ) {}

    public record ReadDocumentRequest(
            Long projectId,
            String relativePath,
            String workspaceSessionId
    ) {}
}
