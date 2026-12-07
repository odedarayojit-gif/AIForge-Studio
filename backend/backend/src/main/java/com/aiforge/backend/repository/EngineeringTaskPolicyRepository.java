package com.aiforge.backend.repository;

import com.aiforge.backend.entity.EngineeringTaskPolicy;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.Optional;

public interface EngineeringTaskPolicyRepository extends JpaRepository<EngineeringTaskPolicy, String> {

    Optional<EngineeringTaskPolicy> findByTask_TaskId(String taskId);
}
