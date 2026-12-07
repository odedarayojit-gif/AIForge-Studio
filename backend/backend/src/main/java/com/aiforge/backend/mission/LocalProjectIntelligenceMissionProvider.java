package com.aiforge.backend.mission;

import org.springframework.stereotype.Component;

import java.util.Set;

/**
 * Built-in read-only capability provider backed by ProjectRootResolverService & ProjectFileSearchService.
 */
@Component
public class LocalProjectIntelligenceMissionProvider implements MissionProviderPort {

    @Override
    public String providerId() {
        return "project_file_intelligence";
    }

    @Override
    public String providerName() {
        return "AIForge Project File Intelligence (Read-Only)";
    }

    @Override
    public String category() {
        return "project_intelligence";
    }

    @Override
    public Set<String> supportedOperations() {
        return Set.of("search_filename", "search_content", "search_symbol", "list_directory", "read_file", "open_check");
    }

    @Override
    public boolean requiresAuthentication() {
        return false;
    }

    @Override
    public boolean supportsSubmission() {
        return false;
    }

    @Override
    public String limitations() {
        return "Read-only within authenticated user-owned project roots; file edits require explicit ApprovalGate authorization.";
    }
}
