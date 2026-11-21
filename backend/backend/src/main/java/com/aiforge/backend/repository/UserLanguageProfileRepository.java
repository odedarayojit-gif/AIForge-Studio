package com.aiforge.backend.repository;

import com.aiforge.backend.entity.UserLanguageProfile;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.Optional;

public interface UserLanguageProfileRepository
        extends JpaRepository<UserLanguageProfile, Long> {

    Optional<UserLanguageProfile> findByUserEmail(
            String userEmail
    );
}