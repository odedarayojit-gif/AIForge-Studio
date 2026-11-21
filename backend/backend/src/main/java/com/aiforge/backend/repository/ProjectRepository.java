package com.aiforge.backend.repository;

import com.aiforge.backend.entity.Project;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;
import java.util.Optional;

public interface ProjectRepository
        extends JpaRepository<Project, Long> {

    List<Project> findByUserEmailOrderByCreatedAtDesc(
            String userEmail
    );

    Optional<Project> findByIdAndUserEmail(
            Long id,
            String userEmail
    );

    boolean existsByProjectPathAndUserEmail(
            String projectPath,
            String userEmail
    );

    Optional<Project> findByProjectPathAndUserEmail(
            String projectPath,
            String userEmail
    );
}