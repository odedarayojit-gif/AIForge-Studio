
package com.aiforge.backend.service;

import com.aiforge.backend.dto.IdeContextUpdateRequest;
import com.aiforge.backend.entity.Project;
import com.aiforge.backend.repository.ProjectRepository;
import com.aiforge.backend.security.IdeConnectorPrincipal;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.Duration;
import java.time.Instant;
import java.util.Comparator;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;

@Service
public class LiveIdeContextService {

    private static final Logger log =
            LoggerFactory.getLogger(LiveIdeContextService.class);

    private static final Duration CONTEXT_RETENTION =
            Duration.ofHours(2);

    private static final Duration ACTIVE_CONTEXT_FRESHNESS =
            Duration.ofSeconds(10);

    private static final Duration LAST_EDITOR_VALIDITY =
            Duration.ofMinutes(30);

    private final ProjectRepository projectRepository;

    /*
     * Each IDE maintains its own context.
     *
     * Same connectorId can have:
     * INTELLIJ
     * VS_CODE
     */
    private final ConcurrentMap<ContextKey, LiveIdeContextSnapshot> contexts =
            new ConcurrentHashMap<>();

    public LiveIdeContextService(
            ProjectRepository projectRepository
    ) {
        this.projectRepository = projectRepository;
    }

    /*
     * Composite context identity.
     */
    private record ContextKey(
            Long connectorId,
            String ideType
    ) {
    }

    public void updateContext(
            IdeConnectorPrincipal principal,
            IdeContextUpdateRequest request
    ) {

        if (principal == null ||
                principal.getConnectorId() == null) {

            throw new SecurityException(
                    "Invalid IDE connector."
            );
        }

        if (request == null || request.content() == null) {

            throw new IllegalArgumentException(
                    "IDE context is invalid."
            );
        }

        if (!"INTELLIJ".equals(request.ideType()) &&
                !"VS_CODE".equals(request.ideType())) {

            throw new IllegalArgumentException(
                    "Unsupported IDE type."
            );
        }

        validateEditorPositions(request);

        // Resolve reported project root.

        Path reportedRoot;

        try {

            Path suppliedRoot =
                    Paths.get(request.projectRoot());

            if (!suppliedRoot.isAbsolute()) {

                throw new IllegalArgumentException(
                        "Project root must be an absolute path."
                );
            }

            reportedRoot = suppliedRoot.toRealPath();

        } catch (IOException | RuntimeException e) {

            throw new IllegalArgumentException(
                    "Unable to resolve project directory."
            );
        }

        // Verify project ownership.

        Project project =
                projectRepository.findByProjectPathAndUserEmail(
                        reportedRoot.toString(),
                        principal.getUsername()
                ).orElseThrow(
                        () -> new SecurityException(
                                "Project is not registered for this user."
                        )
                );

        Path registeredRoot;

        try {

            registeredRoot =
                    Paths.get(project.getProjectPath()).toRealPath();

        } catch (IOException | RuntimeException e) {

            throw new IllegalArgumentException(
                    "Unable to resolve registered project directory."
            );
        }

        if (!registeredRoot.equals(reportedRoot)) {

            throw new SecurityException(
                    "IDE project does not match the registered project."
            );
        }

        // Validate active file path.

        Path activeFile;

        try {

            Path suppliedFile =
                    Paths.get(request.filePath());

            if (!suppliedFile.isAbsolute()) {

                throw new IllegalArgumentException(
                        "Active file path must be absolute."
                );
            }

            activeFile = suppliedFile.normalize();

            if (!activeFile.startsWith(registeredRoot)) {

                throw new SecurityException(
                        "Active file is outside the registered project."
                );
            }

            Path parent = activeFile.getParent();

            if (parent == null || !Files.exists(parent)) {

                throw new IllegalArgumentException(
                        "Active file directory does not exist."
                );
            }

            Path realParent = parent.toRealPath();

            if (!realParent.startsWith(registeredRoot)) {

                throw new SecurityException(
                        "Active file is outside the registered project."
                );
            }

            if (Files.exists(activeFile)) {

                activeFile = activeFile.toRealPath();

                if (!activeFile.startsWith(registeredRoot)) {

                    throw new SecurityException(
                            "Active file resolves outside the project."
                    );
                }
            }

        } catch (IOException e) {

            throw new IllegalArgumentException(
                    "Unable to resolve active file."
            );
        }

        /*
         * Separate context for each IDE.
         */

        Long connectorId = principal.getConnectorId();

        ContextKey contextKey = new ContextKey(
                connectorId,
                request.ideType()
        );

        Instant now = Instant.now();

        LiveIdeContextSnapshot previous =
                contexts.get(contextKey);

        /*
         * Preserve the previous focus timestamp when
         * this IDE is currently in the background.
         */

        Instant lastFocusedAt =
                request.windowFocused()
                        ? now
                        : previous == null
                        ? null
                        : previous.lastFocusedAt();

        /*
         * Create new context snapshot.
         */

        LiveIdeContextSnapshot snapshot =
                new LiveIdeContextSnapshot(
                        principal.getUsername(),
                        connectorId,
                        request.ideType(),
                        project.getId(),
                        registeredRoot.toString(),
                        activeFile.toString(),
                        request.fileName(),
                        request.fileType(),
                        request.modified(),
                        request.content(),
                        request.selectedText(),
                        request.caretOffset(),
                        request.selectionStart(),
                        request.selectionEnd(),
                        request.diagnostics(),
                        request.windowFocused(),
                        lastFocusedAt,
                        now
                );

        // Store independently using composite key.

        contexts.put(contextKey, snapshot);

        cleanupExpiredContexts(now);

        log.debug(
                "IDE context updated: connectorId={}, ideType={}, file={}",
                connectorId,
                request.ideType(),
                request.fileName()
        );
    }

    /*
     * Retrieve the most recently focused IDE context.
     */

    public Optional<LiveIdeContextSnapshot> getLatestContext(
            String userEmail,
            Long projectId
    ) {

        if (userEmail == null || userEmail.isBlank()) {

            log.warn(
                    "LIVE IDE RETRIEVAL: userEmail is blank."
            );

            return Optional.empty();
        }

        Instant now = Instant.now();

        cleanupExpiredContexts(now);

        Instant freshnessCutoff =
                now.minus(ACTIVE_CONTEXT_FRESHNESS);

        Instant editorValidityCutoff =
                now.minus(LAST_EDITOR_VALIDITY);

        log.info(
                "========== LIVE IDE RETRIEVAL DEBUG =========="
        );

        log.info(
                "REQUEST PROJECT ID = {}",
                projectId
        );

        log.info(
                "STORED CONTEXT COUNT = {}",
                contexts.size()
        );

        for (LiveIdeContextSnapshot context : contexts.values()) {

            boolean sameUser =
                    context.userEmail() != null &&
                            context.userEmail().equalsIgnoreCase(userEmail);

            boolean projectMatches =
                    projectId == null ||
                            projectId.equals(context.projectId());

            boolean editorValid =
                    context.lastFocusedAt() != null &&
                            context.lastFocusedAt().isAfter(
                                    editorValidityCutoff
                            );

            boolean contextFresh =
                    context.updatedAt() != null &&
                            context.updatedAt().isAfter(
                                    freshnessCutoff
                            );

            log.info(
                    "LIVE IDE CANDIDATE -> connectorId={}, " +
                            "ideType={}, sameUser={}, contextProjectId={}, " +
                            "projectMatches={}, fileName={}, windowFocused={}, " +
                            "lastFocusedAt={}, editorValid={}, " +
                            "updatedAt={}, contextFresh={}",

                    context.connectorId(),
                    context.ideType(),
                    sameUser,
                    context.projectId(),
                    projectMatches,
                    context.fileName(),
                    context.windowFocused(),
                    context.lastFocusedAt(),
                    editorValid,
                    context.updatedAt(),
                    contextFresh
            );
        }

        Optional<LiveIdeContextSnapshot> result =
                contexts.values()
                        .stream()

                        .filter(context ->
                                context.userEmail() != null &&
                                        context.userEmail().equalsIgnoreCase(userEmail)
                        )

                        .filter(context ->
                                projectId == null ||
                                        projectId.equals(context.projectId())
                        )

                        .filter(context ->
                                context.lastFocusedAt() != null &&
                                        context.lastFocusedAt().isAfter(
                                                editorValidityCutoff
                                        )
                        )

                        .filter(context ->
                                context.updatedAt() != null &&
                                        context.updatedAt().isAfter(
                                                freshnessCutoff
                                        )
                        )

                        .max(
                                Comparator
                                        .comparing(
                                                LiveIdeContextSnapshot::lastFocusedAt
                                        )
                                        .thenComparing(
                                                LiveIdeContextSnapshot::updatedAt
                                        )
                        );

        log.info(
                "LIVE IDE SELECTED IDE = {}",
                result.map(
                        LiveIdeContextSnapshot::ideType
                ).orElse("NONE")
        );

        log.info(
                "LIVE IDE SELECTED FILE = {}",
                result.map(
                        LiveIdeContextSnapshot::fileName
                ).orElse("NONE")
        );

        log.info(
                "========== LIVE IDE RETRIEVAL END =========="
        );

        return result;
    }

    /*
     * Validate caret and selection positions.
     */

    private void validateEditorPositions(
            IdeContextUpdateRequest request
    ) {

        int contentLength = request.content().length();

        Integer caret = request.caretOffset();
        Integer start = request.selectionStart();
        Integer end = request.selectionEnd();

        if (caret != null && caret > contentLength) {

            throw new IllegalArgumentException(
                    "Invalid caret position."
            );
        }

        if ((start == null) != (end == null)) {

            throw new IllegalArgumentException(
                    "Invalid selection range."
            );
        }

        if (start != null) {

            if (end < start || end > contentLength) {

                throw new IllegalArgumentException(
                        "Invalid selection range."
                );
            }
        }
    }

    /*
     * Remove all IDE contexts belonging to one connector.
     */

    public void removeConnectorContext(Long connectorId) {

        if (connectorId == null) {
            return;
        }

        contexts.keySet().removeIf(
                key -> connectorId.equals(key.connectorId())
        );
    }

    /*
     * Remove all IDE contexts belonging to one user.
     */

    public void removeUserContexts(String userEmail) {

        if (userEmail == null || userEmail.isBlank()) {
            return;
        }

        contexts.entrySet().removeIf(entry ->
                userEmail.equalsIgnoreCase(
                        entry.getValue().userEmail()
                )
        );
    }

    /*
     * Remove expired snapshots.
     */

    private void cleanupExpiredContexts(Instant now) {

        Instant cutoff =
                now.minus(CONTEXT_RETENTION);

        contexts.entrySet().removeIf(entry ->
                entry.getValue()
                        .updatedAt()
                        .isBefore(cutoff)
        );
    }

    public Optional<LiveIdeContextSnapshot> findMostRecentActiveContextForUser(String userEmail) {
        if (userEmail == null || userEmail.isBlank()) {
            return Optional.empty();
        }
        Instant cutoff = Instant.now().minus(CONTEXT_RETENTION);
        return contexts.values().stream()
                .filter(s -> userEmail.equalsIgnoreCase(s.userEmail())
                        && s.updatedAt() != null
                        && s.updatedAt().isAfter(cutoff))
                .max(Comparator.comparing((LiveIdeContextSnapshot s) -> "INTELLIJ".equals(s.ideType()) ? 1 : 0)
                        .thenComparing(LiveIdeContextSnapshot::updatedAt));
    }

    /*
     * Immutable live IDE context snapshot.
     */

    public record LiveIdeContextSnapshot(

            String userEmail,

            Long connectorId,

            String ideType,

            Long projectId,

            String projectRoot,

            String filePath,

            String fileName,

            String fileType,

            boolean modified,

            String content,

            String selectedText,

            Integer caretOffset,

            Integer selectionStart,

            Integer selectionEnd,

            String diagnostics,

            boolean windowFocused,

            Instant lastFocusedAt,

            Instant updatedAt

    ) {
    }
}
