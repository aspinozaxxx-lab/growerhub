package ru.growerhub.backend.auth.jpa;

import java.time.Instant;
import java.util.*;
import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.*;
import org.springframework.data.repository.query.Param;

public interface HomeLoginRequestRepository extends JpaRepository<HomeLoginRequestEntity, UUID> {
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select r from HomeLoginRequestEntity r where r.id = :id")
    Optional<HomeLoginRequestEntity> lock(@Param("id") UUID id);
    long countByFarmIdAndExpiresAtAfter(int farm, Instant now);
    @Modifying @Query("delete from HomeLoginRequestEntity r where r.expiresAt <= :now")
    void removeExpired(@Param("now") Instant now);
}
