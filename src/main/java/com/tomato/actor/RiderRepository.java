package com.tomato.actor;

import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

public interface RiderRepository extends JpaRepository<RiderEntity, UUID> {
    Optional<RiderEntity> findByUserId(UUID userId);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT r FROM RiderEntity r WHERE r.id = :id")
    Optional<RiderEntity> findByIdForUpdate(@Param("id") UUID id);

    @Query("""
            SELECT r FROM RiderEntity r
            WHERE r.online = true
              AND r.lastSeenAt >= :cutoff
              AND r.activeLoad < r.capacity
              AND r.lastLat BETWEEN :minLat AND :maxLat
              AND r.lastLng BETWEEN :minLng AND :maxLng
            """)
    List<RiderEntity> findOnlineCandidatesInBox(
            @Param("cutoff") Instant cutoff,
            @Param("minLat") double minLat,
            @Param("maxLat") double maxLat,
            @Param("minLng") double minLng,
            @Param("maxLng") double maxLng
    );

    @Query("SELECT r.id FROM RiderEntity r WHERE r.online = true AND (r.lastSeenAt IS NULL OR r.lastSeenAt < :cutoff)")
    List<UUID> findStaleOnlineRiderIds(@Param("cutoff") Instant cutoff);

    @Modifying
    @Query("UPDATE RiderEntity r SET r.online = false, r.updatedAt = :now WHERE r.online = true AND (r.lastSeenAt IS NULL OR r.lastSeenAt < :cutoff)")
    int markSilentRidersOffline(@Param("cutoff") Instant cutoff, @Param("now") Instant now);
}
