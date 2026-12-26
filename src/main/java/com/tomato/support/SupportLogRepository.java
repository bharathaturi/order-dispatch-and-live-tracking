package com.tomato.support;

import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;
import java.util.UUID;

public interface SupportLogRepository extends JpaRepository<SupportLogEntity, UUID> {
    List<SupportLogEntity> findByOrderIdOrderByCreatedAtDesc(UUID orderId);
}
