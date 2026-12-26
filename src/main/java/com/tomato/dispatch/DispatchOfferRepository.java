package com.tomato.dispatch;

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

public interface DispatchOfferRepository extends JpaRepository<DispatchOfferEntity, UUID> {
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT o FROM DispatchOfferEntity o WHERE o.id = :id")
    Optional<DispatchOfferEntity> findByIdForUpdate(@Param("id") UUID id);

    @Query("""
            SELECT o FROM DispatchOfferEntity o
            WHERE o.riderId = :riderId AND o.status = 'PENDING' AND o.expiresAt > :now
            ORDER BY o.offeredAt ASC
            """)
    List<DispatchOfferEntity> findActiveOffersForRider(@Param("riderId") UUID riderId, @Param("now") Instant now);

    @Query("""
            SELECT COUNT(o) FROM DispatchOfferEntity o
            WHERE o.riderId = :riderId AND o.status = 'PENDING' AND o.expiresAt > :now
            """)
    long countActivePendingOffersForRider(@Param("riderId") UUID riderId, @Param("now") Instant now);

    @Query("""
            SELECT o.riderId, COUNT(o) FROM DispatchOfferEntity o
            WHERE o.riderId IN :riderIds AND o.status = 'PENDING' AND o.expiresAt > :now
            GROUP BY o.riderId
            """)
    List<Object[]> countActivePendingOffersByRiders(@Param("riderIds") List<UUID> riderIds, @Param("now") Instant now);

    @Query("""
            SELECT o FROM DispatchOfferEntity o
            WHERE o.orderId = :orderId AND o.status = 'PENDING'
            """)
    List<DispatchOfferEntity> findPendingOffersForOrder(@Param("orderId") UUID orderId);

    @Query("""
            SELECT o FROM DispatchOfferEntity o
            WHERE o.status = 'PENDING' AND o.expiresAt <= :now
            ORDER BY o.expiresAt ASC
            """)
    List<DispatchOfferEntity> findExpiredPendingOffers(@Param("now") Instant now);

    List<DispatchOfferEntity> findByOrderIdOrderByOfferedAtAsc(UUID orderId);

    boolean existsByOrderIdAndStatus(UUID orderId, DispatchOfferStatus status);

    @Query("""
            SELECT o.riderId FROM DispatchOfferEntity o
            WHERE o.orderId = :orderId AND o.roundNumber = :roundNumber
            """)
    List<UUID> findOfferedRiderIdsInRound(@Param("orderId") UUID orderId, @Param("roundNumber") int roundNumber);

    @Query("SELECT COALESCE(MAX(o.roundNumber), 1) FROM DispatchOfferEntity o WHERE o.orderId = :orderId")
    int findCurrentRoundForOrder(@Param("orderId") UUID orderId);

    @Modifying
    @Query("""
            UPDATE DispatchOfferEntity o
            SET o.status = 'CANCELLED', o.respondedAt = :now
            WHERE o.orderId = :orderId AND o.status = 'PENDING'
            """)
    int cancelPendingOffersForOrder(@Param("orderId") UUID orderId, @Param("now") Instant now);
}
