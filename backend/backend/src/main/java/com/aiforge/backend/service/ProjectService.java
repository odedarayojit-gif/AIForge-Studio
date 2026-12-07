package com.aiforge.backend.service;

import com.aiforge.backend.entity.Project;
import com.aiforge.backend.exception.ResourceNotFoundException;
import com.aiforge.backend.repository.ProjectRepository;

import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Service;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;
import java.io.IOException;
import org.springframework.dao.DataIntegrityViolationException;

@Service
public class ProjectService {

    private final ProjectRepository projectRepository;
    private final ProjectIndexService projectIndexService;

    public ProjectService(
            ProjectRepository projectRepository,
            ProjectIndexService projectIndexService
    ) {

        this.projectRepository =
                projectRepository;

        this.projectIndexService =
                projectIndexService;
    }


    // =========================================================
    // ADD PROJECT
    // =========================================================

    public Project addProject(
            String name,
            String projectPath
    ) {

        String userEmail =
                getCurrentUserEmail();


        if (
                name == null
                        || name.isBlank()
        ) {

            throw new IllegalArgumentException(
                    "Project name is required."
            );
        }


        if (
                projectPath == null
                        || projectPath.isBlank()
        ) {

            throw new IllegalArgumentException(
                    "Project path is required."
            );
        }

        if (
                projectPath
                        .chars()
                        .anyMatch(
                                Character::isISOControl
                        )
        ) {

            throw new SecurityException(
                    "Invalid project path."
            );
        }


        Path normalizedPath =
                Paths.get(
                                projectPath
                        )
                        .toAbsolutePath()
                        .normalize();

        if (!Files.exists(normalizedPath)) {

            throw new IllegalArgumentException(
                    "Project folder does not exist."
            );
        }

        if (!Files.isDirectory(normalizedPath)) {

            throw new IllegalArgumentException(
                    "Project path must point to a directory."
            );
        }


        Path realProjectPath;

        try {

            realProjectPath =
                    normalizedPath.toRealPath();

        } catch (IOException e) {

            throw new RuntimeException(
                    "Failed to resolve real project path.",
                    e
            );
        }


        if (
                projectRepository
                        .existsByProjectPathAndUserEmail(
                                realProjectPath.toString(),
                                userEmail
                        )
        ) {

            throw new IllegalArgumentException(
                    "This project folder is already added."
            );
        }


        Project project =
                new Project();


        project.setName(
                name.trim()
        );


        project.setProjectPath(
                realProjectPath.toString()
        );


        project.setUserEmail(
                userEmail
        );


        project.setCreatedAt(
                LocalDateTime.now()
        );

        try {

            Project savedProject;

            try {

                savedProject =
                        projectRepository.save(
                                project
                        );

                projectIndexService.buildIndex(
                        realProjectPath.toString()
                );

                return savedProject;

            } catch (DataIntegrityViolationException e) {

                throw new IllegalArgumentException(
                        "This project folder is already added."
                );
            }
        } catch (DataIntegrityViolationException e) {

            throw new IllegalArgumentException(
                    "This project folder is already added."
            );
        }
    }


    // =========================================================
    // GET USER PROJECTS
    // =========================================================

    public List<Project> getProjects() {

        String userEmail =
                getCurrentUserEmail();


        return projectRepository
                .findByUserEmailOrderByCreatedAtDesc(
                        userEmail
                );
    }


    // =========================================================
    // GET ONE PROJECT
    // =========================================================

    public Project getProject(
            Long projectId
    ) {

        String userEmail =
                getCurrentUserEmail();


        return projectRepository
                .findByIdAndUserEmail(
                        projectId,
                        userEmail
                )
                .orElseThrow(
                        () ->
                                new ResourceNotFoundException(
                                        "Project not found"
                                )
                );
    }


    // =========================================================
    // RESOLVE SAFE PROJECT PATH
    // =========================================================

    public String resolveProjectPath(
            Long projectId
    ) {

        return getProject(
                projectId
        )
                .getProjectPath();
    }

    // =========================================================
    // FIND PROJECT BY PATH (Authoritative User Ownership)
    // =========================================================

    public Optional<Project> findProjectByPath(String path) {

        if (path == null || path.isBlank()) {
            return Optional.empty();
        }

        String userEmail = getCurrentUserEmail();

        try {
            Path normalized = Paths.get(path).toAbsolutePath().normalize();
            Optional<Project> direct = projectRepository.findByProjectPathAndUserEmail(
                    normalized.toString(),
                    userEmail
            );
            if (direct.isPresent()) {
                return direct;
            }

            if (Files.exists(normalized)) {
                Path real = normalized.toRealPath();
                return projectRepository.findByProjectPathAndUserEmail(
                        real.toString(),
                        userEmail
                );
            }
        } catch (Exception ignored) {
        }

        return Optional.empty();
    }


    // =========================================================
    // CURRENT USER
    // =========================================================

    private String getCurrentUserEmail() {

        Authentication authentication =
                SecurityContextHolder
                        .getContext()
                        .getAuthentication();


        if (
                authentication == null
                        || !authentication.isAuthenticated()
        ) {

            throw new SecurityException(
                    "User is not authenticated."
            );
        }


        return authentication.getName();
    }
}