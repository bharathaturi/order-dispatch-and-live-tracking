package com.tomato.location;

import org.springframework.data.jpa.repository.JpaRepository;

import java.util.Optional;
import java.util.UUID;

public interface RiderLocationHistoryRepository extends JpaRepository<RiderLocationHistoryEntity, UUID> {
    Optional<RiderLocationHistoryEntity> findTopByRiderIdOrderByRecordedAtDesc(UUID riderId);
}
