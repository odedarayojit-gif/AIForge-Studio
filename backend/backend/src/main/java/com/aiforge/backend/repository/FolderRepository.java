package com.aiforge.backend.repository;

import com.aiforge.backend.entity.Folder;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;
import java.util.Optional;

public interface FolderRepository extends JpaRepository<Folder, Long> {

    List<Folder> findByUserEmailOrderByCreatedAtDesc(String userEmail);

    Optional<Folder> findByIdAndUserEmail(
            Long id,
            String userEmail
    );

    void deleteByIdAndUserEmail(
            Long id,
            String userEmail
    );
}