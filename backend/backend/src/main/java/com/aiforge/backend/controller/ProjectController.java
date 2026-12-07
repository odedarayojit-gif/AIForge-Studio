package com.aiforge.backend.controller;

import com.aiforge.backend.entity.Project;
import com.aiforge.backend.service.ProjectService;

import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.http.HttpStatus;

import java.util.List;
import java.util.Map;

import com.aiforge.backend.dto.ProjectResponse;
import com.aiforge.backend.service.ProjectIndexService;

@RestController
@RequestMapping("/api/v1/projects")
public class ProjectController {

    private final ProjectService projectService;
    private final ProjectIndexService projectIndexService;

    public ProjectController(
            ProjectService projectService,
            ProjectIndexService projectIndexService
    ) {

        this.projectService =
                projectService;

        this.projectIndexService =
                projectIndexService;
    }
    // =========================================================
    // ADD PROJECT
    // =========================================================

    @PostMapping
    public ProjectResponse addProject(
            @RequestBody AddProjectRequest request
    ) {

        Project project =
                projectService.addProject(
                        request.getName(),
                        request.getProjectPath()
                );


        return new ProjectResponse(
                project.getId(),
                project.getName(),
                project.getCreatedAt()
        );
    }


    // =========================================================
    // GET ALL PROJECTS
    // =========================================================
    @GetMapping
    public List<ProjectResponse> getProjects() {

        return projectService
                .getProjects()
                .stream()
                .map(
                        project ->
                                new ProjectResponse(
                                        project.getId(),
                                        project.getName(),
                                        project.getProjectPath(),
                                        project.getCreatedAt()
                                )
                )
                .toList();
    }

    // =========================================================
    // RESOLVE PROJECT BY PATH
    // =========================================================
    @GetMapping("/resolve-by-path")
    public ProjectResponse resolveByPath(@RequestParam String path) {

        if (path == null || path.isBlank()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "path parameter is required");
        }

        Project project = projectService.findProjectByPath(path)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Project not found for path: " + path));

        return new ProjectResponse(
                project.getId(),
                project.getName(),
                project.getProjectPath(),
                project.getCreatedAt()
        );
    }

    // =========================================================
// REINDEX PROJECT
// =========================================================

    @PostMapping("/{projectId}/reindex")
    public Map<String, String> reindexProject(
            @PathVariable Long projectId
    ) {

        String projectPath =
                projectService.resolveProjectPath(
                        projectId
                );

        projectIndexService.rebuildIndex(
                projectPath
        );

        return Map.of(
                "message",
                "Project index rebuilt successfully."
        );
    }

    // =========================================================
    // GET ONE PROJECT
    // =========================================================
    @GetMapping("/{projectId}")
    public ProjectResponse getProject(
            @PathVariable Long projectId
    ) {

        Project project =
                projectService.getProject(
                        projectId
                );


        return new ProjectResponse(
                project.getId(),
                project.getName(),
                project.getCreatedAt()
        );
    }

    // =========================================================
    // REQUEST DTO
    // =========================================================

    public static class AddProjectRequest {

        private String name;
        private String projectPath;


        public String getName() {
            return name;
        }


        public void setName(
                String name
        ) {
            this.name = name;
        }


        public String getProjectPath() {
            return projectPath;
        }


        public void setProjectPath(
                String projectPath
        ) {
            this.projectPath = projectPath;
        }
    }
}