package ru.growerhub.backend.automation.jpa;

import jakarta.persistence.LockModeType;
import java.util.Optional;
import org.springframework.data.jpa.repository.*;
import org.springframework.data.repository.query.Param;

public interface FarmExecutionRepository extends JpaRepository<FarmExecutionEntity, Integer> {
    boolean existsByAuthorityNot(String authority);
    @Query("select count(f)>0 from FarmExecutionEntity f where f.authority <> 'cloud' and f.farmId in (select r.id from AutomationRoomEntity r where r.userId=:owner)")
    boolean hasDelegatedFarm(@Param("owner") Integer owner);
    boolean existsByFarmIdAndGenerationAndLinkHash(int farmId, java.util.UUID generation, String linkHash);
    java.util.List<FarmExecutionEntity> findByNodeTokenIsNotNull();
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select f from FarmExecutionEntity f where f.farmId = :id")
    Optional<FarmExecutionEntity> lock(@Param("id") Integer id);
    @Lock(LockModeType.PESSIMISTIC_READ)
    @Query("select f from FarmExecutionEntity f where f.farmId in (select t.farmId from FarmExecutionTargetEntity t where :topic = t.topicBase or locate(concat(t.topicBase, '/'), :topic) = 1)")
    Optional<FarmExecutionEntity> lockTarget(@Param("topic") String topic);
}
