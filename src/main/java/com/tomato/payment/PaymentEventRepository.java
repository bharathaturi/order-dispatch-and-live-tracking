package com.tomato.payment;

import org.springframework.data.jpa.repository.JpaRepository;

import java.util.Optional;
import java.util.UUID;

public interface PaymentEventRepository extends JpaRepository<PaymentEventEntity, UUID> {
    Optional<PaymentEventEntity> findByExternalEventId(String externalEventId);
    boolean existsByExternalEventId(String externalEventId);
}
