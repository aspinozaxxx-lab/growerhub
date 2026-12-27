package ru.growerhub.backend.journal.jpa;

import java.util.Optional;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.data.jpa.repository.JpaRepository;
import ru.growerhub.backend.journal.jpa.PlantJournalWateringDetailsEntity;

public interface PlantJournalWateringDetailsRepository
        extends JpaRepository<PlantJournalWateringDetailsEntity, Integer> {
    Optional<PlantJournalWateringDetailsEntity> findByJournalEntry_Id(Integer journalEntryId);

    boolean existsByPumpSessionIdAndPlantId(Long pumpSessionId, Integer plantId);

    @Query("""
            select d from PlantJournalWateringDetailsEntity d join fetch d.journalEntry j
            where j.userId=:owner and j.plantId=d.plantId and d.plantId in :plants
              and d.pumpSessionId is null and d.mode is null and j.type='watering'
              and (d.historyGeneration is null or d.historyGeneration<>:generation)
            order by d.id desc
            """)
    List<PlantJournalWateringDetailsEntity> pendingDirect(@Param("owner") int owner, @Param("plants") Set<Integer> plants,
            @Param("generation") UUID generation, Pageable page);

    Optional<PlantJournalWateringDetailsEntity> findFirstByJournalEntry_UserIdAndPlantIdAndJournalEntry_EventAtAndPumpSessionIdIsNullAndModeIsNull(
            Integer owner,Integer plant,java.time.LocalDateTime eventAt);
}
