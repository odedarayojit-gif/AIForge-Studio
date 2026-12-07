package com.aiforge.backend.service;

import com.aiforge.backend.entity.Project;
import com.aiforge.backend.entity.User;
import com.aiforge.backend.repository.ProjectRepository;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Central, user-scoped project root resolver.
 * Priority:
 * 1. Explicitly selected AIForge projectId owned by user
 * 2. Explicitly authorized project directory owned by user
 * 3. Authenticated IntelliJ active project matching user-owned Project
 * 4. Most recent user-owned workspace project on disk
 *
 * Never falls back to scanning arbitrary filesystem roots or C:\.
 */
@Service
public class ProjectRootResolverService {

    public record ResolvedProjectRoot(
            Long projectId,
            String projectName,
            Path realRoot,
            String resolutionSource
    ) {}

    private final ProjectRepository projectRepository;

    @Autowired(required = false)
    private LiveIdeContextService liveIdeContextService;

    @Autowired(required = false)
    private ProjectFileSearchService projectFileSearchService;

    private final ConcurrentHashMap<Long, Path> lastObservedRootsByUser = new ConcurrentHashMap<>();

    public ProjectRootResolverService(ProjectRepository projectRepository) {
        this.projectRepository = projectRepository;
    }

    public ResolvedProjectRoot resolveActiveRoot(
            User user,
            Long requestedProjectId,
            String requestedDirectory
    ) {
        if (user == null || user.getEmail() == null || user.getEmail().isBlank()) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "Authentication required.");
        }
        String email = user.getEmail();

        // 1. Explicit projectId owned by user
        if (requestedProjectId != null) {
            Project explicitProj = projectRepository.findByIdAndUserEmail(requestedProjectId, email)
                    .orElseThrow(() -> new ResponseStatusException(
                            HttpStatus.FORBIDDEN,
                            "project_not_owned: Project is not owned by the authenticated user."
                    ));
            return validateAndTrack(user.getId(), explicitProj, "explicit_project");
        }

        // 2. Explicit directory that is already authorized as a user-owned Project
        if (requestedDirectory != null && !requestedDirectory.isBlank()) {
            Optional<Path> canonicalReq = tryCanonicalDir(requestedDirectory.trim());
            if (canonicalReq.isPresent()) {
                List<Project> owned = projectRepository.findByUserEmailOrderByCreatedAtDesc(email);
                for (Project p : owned) {
                    Optional<Path> pRoot = tryCanonicalDir(p.getProjectPath());
                    if (pRoot.isPresent() && pRoot.get().equals(canonicalReq.get())) {
                        return validateAndTrack(user.getId(), p, "explicit_authorized_directory");
                    }
                }
            }
            throw new ResponseStatusException(
                    HttpStatus.FORBIDDEN,
                    "project_root_unauthorized: Requested directory is not an authorized project root."
            );
        }

        // 3. Authenticated IntelliJ active project matching a user-owned Project
        if (liveIdeContextService != null) {
            Optional<LiveIdeContextService.LiveIdeContextSnapshot> ideSnap =
                    liveIdeContextService.findMostRecentActiveContextForUser(email);
            if (ideSnap.isPresent() && ideSnap.get().projectId() != null) {
                Optional<Project> ideProj = projectRepository.findByIdAndUserEmail(ideSnap.get().projectId(), email);
                if (ideProj.isPresent()) {
                    return validateAndTrack(user.getId(), ideProj.get(), "intellij_active_project");
                }
            }
        }

        // 4. Existing authenticated workspace project context (most recent valid directory)
        List<Project> userProjects = projectRepository.findByUserEmailOrderByCreatedAtDesc(email);
        for (Project p : userProjects) {
            if (tryCanonicalDir(p.getProjectPath()).isPresent()) {
                return validateAndTrack(user.getId(), p, "workspace_project");
            }
        }

        throw new ResponseStatusException(
                HttpStatus.NOT_FOUND,
                "project_root_required: No active authorized project root found. Select or connect a project first."
        );
    }

    private ResolvedProjectRoot validateAndTrack(Long userId, Project project, String source) {
        Path realRoot = tryCanonicalDir(project.getProjectPath())
                .orElseThrow(() -> new ResponseStatusException(
                        HttpStatus.BAD_REQUEST,
                        "project_root_invalid: Project root does not exist or is not a directory."
                ));

        if (userId != null) {
            Path prev = lastObservedRootsByUser.put(userId, realRoot);
            if (prev != null && !prev.equals(realRoot) && projectFileSearchService != null) {
                projectFileSearchService.invalidateCacheForRoot(userId, prev);
            }
        }

        return new ResolvedProjectRoot(
                project.getId(),
                project.getName(),
                realRoot,
                source
        );
    }

    private static Optional<Path> tryCanonicalDir(String rawPath) {
        if (rawPath == null || rawPath.isBlank()) {
            return Optional.empty();
        }
        try {
            Path p = Paths.get(rawPath.trim()).toAbsolutePath().normalize();
            if (!Files.exists(p) || !Files.isDirectory(p)) {
                return Optional.empty();
            }
            return Optional.of(p.toRealPath());
        } catch (Exception ignored) {
            return Optional.empty();
        }
    }
}
