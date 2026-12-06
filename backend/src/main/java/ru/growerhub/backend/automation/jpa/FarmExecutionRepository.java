package ru.growerhub.backend.automation.jpa;

import jakarta.persistence.LockModeType;
import java.util.Optional;
import org.springframework.data.jpa.repository.*;
import org.springframework.data.repository.query.Param;

public interface FarmExecutionRepository extends JpaRepository<FarmExecutionEntity, Integer> {
    @Query(value="select cast(gh_standby_runtime(:id) as text)",nativeQuery=true)
    String standbyRuntime(@Param("id") int id);
    @Query(value="select gh_apply_standby(:id,cast(:book as jsonb))",nativeQuery=true)
    boolean acceptRuntime(@Param("id") int id,@Param("book") String book);
    @Modifying
    @Query("update FarmExecutionEntity f set f.standbyHeartbeat=:now where f.nodeToken is not null and f.authority='local'")
    int heartbeat(@Param("now") java.time.Instant now);
    @Modifying
    @Query(value="""
            insert into farm_water_intents(farm_id,generation,route,channel_key,start_at,payload)
            values(:id,:generation,:route,:channel,:started,cast(:payload as jsonb))
            on conflict(farm_id,generation,route,channel_key) do update set start_at=excluded.start_at,payload=excluded.payload
            """,nativeQuery=true)
    void saveWaterIntent(@Param("id") int id,@Param("generation") java.util.UUID generation,@Param("route") String route,
            @Param("channel") String channel,@Param("started") java.time.LocalDateTime started,@Param("payload") String payload);
    boolean existsByAuthorityNot(String authority);
    @Query("select count(f)>0 from FarmExecutionEntity f where f.authority <> 'cloud' and f.farmId in (select r.id from AutomationRoomEntity r where r.userId=:owner)")
    boolean hasDelegatedFarm(@Param("owner") Integer owner);
    boolean existsByFarmIdAndGenerationAndLinkHash(int farmId, java.util.UUID generation, String linkHash);
    java.util.List<FarmExecutionEntity> findByNodeTokenIsNotNull();
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select f from FarmExecutionEntity f where f.farmId = :id")
    Optional<FarmExecutionEntity> lock(@Param("id") Integer id);
    String TARGET_FARM="select f from FarmExecutionEntity f where f.farmId in " +
            "(select t.farmId from FarmExecutionTargetEntity t where :topic=t.topicBase or locate(concat(t.topicBase,'/'),:topic)=1)";
    @Query(TARGET_FARM)
    Optional<FarmExecutionEntity> findTarget(@Param("topic") String topic);
    @Lock(LockModeType.PESSIMISTIC_READ)
    @Query(TARGET_FARM)
    Optional<FarmExecutionEntity> lockTarget(@Param("topic") String topic);
}
