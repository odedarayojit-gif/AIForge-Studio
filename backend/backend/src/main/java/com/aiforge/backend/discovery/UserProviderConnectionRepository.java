package com.aiforge.backend.discovery;

import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;
import java.util.Optional;

public interface UserProviderConnectionRepository extends JpaRepository<UserProviderConnection, String> {
    List<UserProviderConnection> findByUser_IdOrderByProviderIdAsc(Long userId);
    Optional<UserProviderConnection> findByUser_IdAndProviderId(Long userId, String providerId);
}
