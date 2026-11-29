package ru.growerhub.backend.automation.jpa;

import java.util.List;
import java.util.Optional;
import org.springframework.data.jpa.repository.JpaRepository;

public interface AutomationRoomRepository extends JpaRepository<AutomationRoomEntity, Integer> {
    @org.springframework.data.jpa.repository.Lock(jakarta.persistence.LockModeType.PESSIMISTIC_WRITE)
    @org.springframework.data.jpa.repository.Query("select r from AutomationRoomEntity r where r.id=:id and r.userId=:owner")
    Optional<AutomationRoomEntity> lockOwned(@org.springframework.data.repository.query.Param("id") int id, @org.springframework.data.repository.query.Param("owner") int owner);
    long countByUserId(Integer userId);

    List<AutomationRoomEntity> findAllByOrderByNameAscIdAsc();

    List<AutomationRoomEntity> findAllByUserIdOrderByNameAscIdAsc(Integer userId);

    Optional<AutomationRoomEntity> findByIdAndUserId(Integer id, Integer userId);
}
