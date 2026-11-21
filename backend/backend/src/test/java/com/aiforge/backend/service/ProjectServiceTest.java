package com.aiforge.backend.service;

import com.aiforge.backend.repository.ProjectRepository;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.mockito.Mock;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;

import static org.mockito.Mockito.when;
import com.aiforge.backend.entity.Project;
import org.springframework.dao.DataIntegrityViolationException;

import static org.mockito.ArgumentMatchers.any;

class ProjectServiceTest {

    @TempDir
    Path tempDir;

    @Mock
    private ProjectIndexService projectIndexService;

    @AfterEach
    void cleanupSecurityContext() {

        SecurityContextHolder.clearContext();
    }


    @Test
    void shouldRejectProjectPathWithControlCharacter() {

        ProjectRepository projectRepository =
                mock(ProjectRepository.class);


        ProjectService service =
                new ProjectService(
                        projectRepository,
                        projectIndexService
                );;


        UsernamePasswordAuthenticationToken authentication =
                new UsernamePasswordAuthenticationToken(
                        "test@example.com",
                        null,
                        List.of()
                );


        SecurityContextHolder
                .getContext()
                .setAuthentication(
                        authentication
                );


        String invalidProjectPath =
                "C:\\Projects\\AIForge\nTest";


        assertThrows(
                SecurityException.class,
                () ->
                        service.addProject(
                                "Test Project",
                                invalidProjectPath
                        )
        );
    }

    @Test
    void shouldHandleDatabaseDuplicateConstraintCleanly()
            throws Exception {

        ProjectRepository projectRepository =
                mock(ProjectRepository.class);


        ProjectService service =
                new ProjectService(
                        projectRepository,
                        projectIndexService
                );

        UsernamePasswordAuthenticationToken authentication =
                new UsernamePasswordAuthenticationToken(
                        "test@example.com",
                        null,
                        List.of()
                );


        SecurityContextHolder
                .getContext()
                .setAuthentication(
                        authentication
                );


        String realPath =
                tempDir
                        .toRealPath()
                        .toString();


        /*
         * Application-level duplicate check passes,
         * but database rejects save afterwards.
         */
        when(
                projectRepository
                        .existsByProjectPathAndUserEmail(
                                realPath,
                                "test@example.com"
                        )
        ).thenReturn(false);


        when(
                projectRepository.save(
                        any(Project.class)
                )
        ).thenThrow(
                new DataIntegrityViolationException(
                        "duplicate project"
                )
        );


        assertThrows(
                IllegalArgumentException.class,
                () ->
                        service.addProject(
                                "Race Condition Project",
                                tempDir.toString()
                        )
        );
    }

    @Test
    void shouldRejectDuplicateProjectPath() {

        ProjectRepository projectRepository =
                mock(ProjectRepository.class);

        ProjectService service =
                new ProjectService(
                        projectRepository,
                        projectIndexService
                );

        UsernamePasswordAuthenticationToken authentication =
                new UsernamePasswordAuthenticationToken(
                        "test@example.com",
                        null,
                        List.of()
                );

        SecurityContextHolder
                .getContext()
                .setAuthentication(
                        authentication
                );


        String realPath =
                tempDir
                        .toAbsolutePath()
                        .normalize()
                        .toString();


        when(
                projectRepository
                        .existsByProjectPathAndUserEmail(
                                realPath,
                                "test@example.com"
                        )
        ).thenReturn(true);


        assertThrows(
                IllegalArgumentException.class,
                () ->
                        service.addProject(
                                "Duplicate Project",
                                tempDir.toString()
                        )
        );
    }
}