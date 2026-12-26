package com.tomato.actor;

import org.springframework.data.jpa.repository.JpaRepository;

import java.util.Optional;
import java.util.UUID;

public interface RestaurantRepository extends JpaRepository<RestaurantEntity, UUID> {
    Optional<RestaurantEntity> findByUserId(UUID userId);
}
