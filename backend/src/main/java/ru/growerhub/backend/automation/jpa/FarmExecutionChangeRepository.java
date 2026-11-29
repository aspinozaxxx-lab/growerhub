package ru.growerhub.backend.automation.jpa;

import java.util.*;
import org.springframework.data.jpa.repository.JpaRepository;

public interface FarmExecutionChangeRepository extends JpaRepository<FarmExecutionChangeEntity, UUID> {
    List<FarmExecutionChangeEntity> findByFarmIdAndGenerationAndStatusOrderByRequestedAtDesc(Integer farmId, UUID generation, String status);
}
