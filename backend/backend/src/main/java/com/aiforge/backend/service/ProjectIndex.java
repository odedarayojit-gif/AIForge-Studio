package com.aiforge.backend.service;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.Set;

public class ProjectIndex {

    private final String projectPath;

    private final LocalDateTime indexedAt;

    private final Map<String, String> fileHashes;

    private final Map<String, Long> fileModifiedTimes;

    private final Set<String> files;

    private final Map<String, Set<String>> dependencies;

    public ProjectIndex(
            String projectPath,
            LocalDateTime indexedAt,
            Map<String, String> fileHashes,
            Map<String, Long> fileModifiedTimes,
            Set<String> files,
            Map<String, Set<String>> dependencies
    ) {
        this.projectPath = projectPath;
        this.indexedAt = indexedAt;
        this.fileHashes = fileHashes;
        this.fileModifiedTimes = fileModifiedTimes;
        this.files = files;
        this.dependencies = dependencies;
    }

    public String getProjectPath() {
        return projectPath;
    }

    public LocalDateTime getIndexedAt() {
        return indexedAt;
    }

    public Map<String, String> getFileHashes() {
        return fileHashes;
    }

    public Map<String, Long> getFileModifiedTimes() {
        return fileModifiedTimes;
    }

    public Set<String> getFiles() {
        return files;
    }

    public Map<String, Set<String>> getDependencies() {
        return dependencies;
    }
}