package ru.growerhub.backend.automation.jpa;

import org.springframework.data.jpa.repository.JpaRepository;
import java.util.List;

public interface FarmExecutionTargetRepository extends JpaRepository<FarmExecutionTargetEntity, String> {
    List<FarmExecutionTargetEntity> findByFarmId(Integer farmId);
}
